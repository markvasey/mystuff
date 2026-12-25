package nas

import (
	"context"
	"errors"
	"fmt"
	"io"
	"net"
	"os"
	"path"
	"strconv"
	"strings"
	"time"

	"github.com/cloudsoda/go-smb2"
	"nasexplorer/internal/config"
)

type smbSession struct {
	cfg       config.DriveConfig
	session   *smb2.Session
	shares    map[string]*smb2.Share
	knownDirs map[string]bool
}

func dialSMBWithInitiator(ctx context.Context, addr string, init smb2.Initiator) (*smb2.Session, error) {
	nd := &net.Dialer{
		Timeout:   12 * time.Second,
		KeepAlive: 20 * time.Second,
	}
	tcpConn, err := nd.DialContext(ctx, "tcp", addr)
	if err != nil {
		return nil, err
	}
	d := &smb2.Dialer{Initiator: init}
	sess, err := d.DialConn(ctx, tcpConn, addr)
	if err != nil {
		_ = tcpConn.Close()
		return nil, err
	}
	return sess, nil
}

func dialSMB(ctx context.Context, cfg config.DriveConfig) (Session, error) {
	port := cfg.Port
	if port <= 0 {
		port = 445
	}
	addr := net.JoinHostPort(cfg.Host, strconv.Itoa(port))

	user := strings.TrimSpace(cfg.Username)
	pwd := cfg.Password
	// On Samba NAS drives (WD My Cloud, etc.), guest access works with "guest" or empty username.
	if user == "" && pwd == "" {
		user = "guest"
	}

	sess, err := dialSMBWithInitiator(ctx, addr, &smb2.NTLMInitiator{
		User:     user,
		Password: pwd,
		Domain:   strings.TrimSpace(cfg.Domain),
	})
	if err != nil && cfg.Username == "" && user == "guest" {
		// Retry with empty anonymous username if server prefers anonymous over "guest"
		if sess2, err2 := dialSMBWithInitiator(ctx, addr, &smb2.NTLMInitiator{}); err2 == nil {
			sess = sess2
			err = nil
		}
	}
	if err != nil {
		// If the server rejected SMB2/3 negotiation (e.g. legacy SMBv1-only NAS), fall back to libsmbclient SMBv1.
		if !looksLikeAuthError(err) {
			if legacySess, lerr := dialSMBLegacy(ctx, cfg); lerr == nil {
				return legacySess, nil
			}
		}
		return nil, fmt.Errorf("SMB connect to %s failed: %w", addr, err)
	}
	return &smbSession{
		cfg:       cfg,
		session:   sess,
		shares:    make(map[string]*smb2.Share),
		knownDirs: make(map[string]bool),
	}, nil
}

func (s *smbSession) Close() error {
	for k, sh := range s.shares {
		_ = sh.Umount()
		delete(s.shares, k)
	}
	if s.session != nil {
		return s.session.Logoff()
	}
	return nil
}

func (s *smbSession) mountShare(ctx context.Context, share string) (*smb2.Share, error) {
	share = strings.Trim(strings.TrimSpace(share), "/\\")
	if share == "" {
		share = strings.Trim(strings.TrimSpace(s.cfg.DefaultShare), "/\\")
	}
	if share == "" {
		return nil, errors.New("SMB share name is required")
	}
	key := strings.ToLower(share)
	if existing, ok := s.shares[key]; ok {
		return existing.WithContext(ctx), nil
	}
	// Pass clean UNC \\host\share without :port and enable POSIX character mapping (mapposix)
	// so Linux filenames containing <, >, |, :, ?, *, ", or trailing spaces/dots work seamlessly over SMB.
	unc := fmt.Sprintf(`\\%s\%s`, s.cfg.Host, share)
	sh, err := s.session.WithContext(ctx).Mount(unc, smb2.WithMapPosix())
	if err != nil {
		return nil, fmt.Errorf("mounting share %q: %w", share, err)
	}
	s.shares[key] = sh
	return sh.WithContext(ctx), nil
}

func (s *smbSession) ListShares(ctx context.Context) ([]ShareInfo, error) {
	raw, err := s.session.WithContext(ctx).ListShares()
	if err != nil {
		// Some NAS devices block anonymous IPC$ srvsvc enumeration even when Public is mountable.
		fallback := strings.TrimSpace(s.cfg.DefaultShare)
		if fallback == "" {
			fallback = "Public"
		}
		if _, merr := s.mountShare(ctx, fallback); merr == nil {
			return []ShareInfo{{Name: fallback, Comment: "Default share"}}, nil
		}
		return nil, err
	}
	out := make([]ShareInfo, 0, len(raw))
	for _, info := range raw {
		if info.IsSpecial() || info.Type() != smb2.ShareTypeDiskTree {
			continue
		}
		if strings.HasSuffix(info.Name, "$") {
			continue
		}
		out = append(out, ShareInfo{
			Name:    info.Name,
			Comment: info.Comment,
		})
	}
	return out, nil
}

func (s *smbSession) DiskUsage(ctx context.Context, share string) (*DiskUsage, error) {
	sh, err := s.mountShare(ctx, share)
	if err != nil {
		return nil, err
	}
	fsInfo, err := sh.Statfs(".")
	if err != nil {
		return nil, err
	}
	blockSize := fsInfo.BlockSize()
	total := fsInfo.TotalBlockCount() * blockSize
	free := fsInfo.AvailableBlockCount() * blockSize
	var used uint64
	if total >= free {
		used = total - free
	}
	return &DiskUsage{
		TotalBytes: total,
		FreeBytes:  free,
		UsedBytes:  used,
	}, nil
}

func toSMBRel(relPath string) (string, string, error) {
	clean, err := CleanRelPath(relPath)
	if err != nil {
		return "", "", err
	}
	if clean == "" {
		return ".", "", nil
	}
	return strings.ReplaceAll(clean, "/", `\`), clean, nil
}

func (s *smbSession) ListDir(ctx context.Context, share, relPath string) ([]Entry, error) {
	sh, err := s.mountShare(ctx, share)
	if err != nil {
		return nil, err
	}
	smbPath, cleanRel, err := toSMBRel(relPath)
	if err != nil {
		return nil, err
	}
	infos, err := sh.ReadDir(smbPath)
	if err != nil {
		return nil, err
	}
	entries := make([]Entry, 0, len(infos))
	for _, fi := range infos {
		name := fi.Name()
		if name == "." || name == ".." {
			continue
		}
		ep := name
		if cleanRel != "" {
			ep = cleanRel + "/" + name
		}
		entries = append(entries, Entry{
			Name:    name,
			Path:    ep,
			IsDir:   fi.IsDir(),
			Size:    fi.Size(),
			ModTime: fi.ModTime(),
		})
	}
	SortEntries(entries)
	return entries, nil
}

func (s *smbSession) Stat(ctx context.Context, share, relPath string) (*Entry, error) {
	sh, err := s.mountShare(ctx, share)
	if err != nil {
		return nil, err
	}
	smbPath, cleanRel, err := toSMBRel(relPath)
	if err != nil {
		return nil, err
	}
	fi, err := sh.Stat(smbPath)
	if err != nil {
		return nil, err
	}
	return &Entry{
		Name:    fi.Name(),
		Path:    cleanRel,
		IsDir:   fi.IsDir(),
		Size:    fi.Size(),
		ModTime: fi.ModTime(),
	}, nil
}

func (s *smbSession) dirKey(share, cleanDir string) string {
	sh := strings.ToLower(strings.Trim(strings.TrimSpace(share), "/\\"))
	if sh == "" {
		sh = strings.ToLower(strings.Trim(strings.TrimSpace(s.cfg.DefaultShare), "/\\"))
	}
	return sh + ":" + cleanDir
}

func (s *smbSession) cacheKnownDir(share, cleanDir string) {
	if s.knownDirs == nil {
		s.knownDirs = make(map[string]bool)
	}
	cur := strings.Trim(cleanDir, "/")
	for cur != "" && cur != "." {
		s.knownDirs[s.dirKey(share, cur)] = true
		parent := path.Dir(cur)
		if parent == cur {
			break
		}
		cur = parent
	}
}

func (s *smbSession) MkdirAll(ctx context.Context, share, relPath string) error {
	sh, err := s.mountShare(ctx, share)
	if err != nil {
		return err
	}
	smbPath, cleanRel, err := toSMBRel(relPath)
	if err != nil {
		return err
	}
	if cleanRel == "" {
		return nil
	}
	if s.knownDirs[s.dirKey(share, cleanRel)] {
		return nil
	}
	if err := sh.MkdirAll(smbPath, 0o755); err != nil {
		return err
	}
	s.cacheKnownDir(share, cleanRel)
	return nil
}

func (s *smbSession) OpenRead(ctx context.Context, share, relPath string) (io.ReadCloser, *Entry, error) {
	sh, err := s.mountShare(ctx, share)
	if err != nil {
		return nil, nil, err
	}
	smbPath, cleanRel, err := toSMBRel(relPath)
	if err != nil {
		return nil, nil, err
	}
	f, err := sh.Open(smbPath)
	if err != nil {
		return nil, nil, err
	}
	fi, err := f.Stat()
	if err != nil {
		f.Close()
		return nil, nil, err
	}
	return f, &Entry{
		Name:    path.Base(cleanRel),
		Path:    cleanRel,
		IsDir:   fi.IsDir(),
		Size:    fi.Size(),
		ModTime: fi.ModTime(),
	}, nil
}

func (s *smbSession) WriteFile(ctx context.Context, share, relPath string, r io.Reader, modTime time.Time, onProgress func(written int64)) (int64, error) {
	sh, err := s.mountShare(ctx, share)
	if err != nil {
		return 0, err
	}
	smbPath, cleanRel, err := toSMBRel(relPath)
	if err != nil {
		return 0, err
	}
	if cleanRel == "" {
		return 0, errors.New("target file path cannot be empty")
	}
	parent := path.Dir(cleanRel)
	if parent != "." && parent != "" && !s.knownDirs[s.dirKey(share, parent)] {
		if err := sh.MkdirAll(strings.ReplaceAll(parent, "/", `\`), 0o755); err != nil {
			return 0, err
		}
		s.cacheKnownDir(share, parent)
	}

	f, err := sh.OpenFile(smbPath, os.O_WRONLY|os.O_CREATE|os.O_TRUNC, 0o644)
	if err != nil && !IsTransportError(err) && parent != "." && parent != "" {
		// In case a cached directory was removed externally mid-session, ensure parent exists once.
		delete(s.knownDirs, s.dirKey(share, parent))
		if mkErr := sh.MkdirAll(strings.ReplaceAll(parent, "/", `\`), 0o755); mkErr == nil {
			s.cacheKnownDir(share, parent)
			f, err = sh.OpenFile(smbPath, os.O_WRONLY|os.O_CREATE|os.O_TRUNC, 0o644)
		}
	}
	if err != nil {
		return 0, err
	}
	n, copyErr := streamCopyWithContext(ctx, f, r, onProgress)
	closeErr := f.Close()
	if copyErr != nil {
		return n, copyErr
	}
	if closeErr != nil {
		return n, closeErr
	}
	if !modTime.IsZero() {
		_ = sh.Chtimes(smbPath, modTime, modTime)
	}
	return n, nil
}

func (s *smbSession) Remove(ctx context.Context, share, relPath string, recursive bool) error {
	sh, err := s.mountShare(ctx, share)
	if err != nil {
		return err
	}
	smbPath, cleanRel, err := toSMBRel(relPath)
	if err != nil {
		return err
	}
	if cleanRel == "" {
		return errors.New("refusing to delete share root")
	}
	// Clear directory cache entries if removing a directory path
	clear(s.knownDirs)
	if recursive {
		return sh.RemoveAll(smbPath)
	}
	return sh.Remove(smbPath)
}

func (s *smbSession) Rename(ctx context.Context, share, oldRelPath, newRelPath string) error {
	sh, err := s.mountShare(ctx, share)
	if err != nil {
		return err
	}
	oldSMB, oldClean, err := toSMBRel(oldRelPath)
	if err != nil {
		return err
	}
	newSMB, newClean, err := toSMBRel(newRelPath)
	if err != nil {
		return err
	}
	if oldClean == "" || newClean == "" {
		return errors.New("cannot rename share root")
	}
	clear(s.knownDirs)
	return sh.Rename(oldSMB, newSMB)
}
