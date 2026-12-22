package nas

import (
	"context"
	"errors"
	"fmt"
	"io"
	"os"
	"path"
	"strconv"
	"strings"
	"time"

	"github.com/cloudsoda/go-smb2"
	"nasexplorer/internal/config"
)

type smbSession struct {
	cfg     config.DriveConfig
	session *smb2.Session
	shares  map[string]*smb2.Share
}

func dialSMB(ctx context.Context, cfg config.DriveConfig) (Session, error) {
	port := cfg.Port
	if port <= 0 {
		port = 445
	}
	addr := cfg.Host + ":" + strconv.Itoa(port)

	user := strings.TrimSpace(cfg.Username)
	pwd := cfg.Password
	// On Samba NAS drives (WD My Cloud, etc.), guest access works with "guest" or empty username.
	if user == "" && pwd == "" {
		user = "guest"
	}

	d := &smb2.Dialer{
		Initiator: &smb2.NTLMInitiator{
			User:     user,
			Password: pwd,
			Domain:   strings.TrimSpace(cfg.Domain),
		},
	}
	sess, err := d.Dial(ctx, addr)
	if err != nil && cfg.Username == "" && user == "guest" {
		// Retry with empty anonymous username if server prefers anonymous over "guest"
		d.Initiator = &smb2.NTLMInitiator{}
		if sess2, err2 := d.Dial(ctx, addr); err2 == nil {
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
		cfg:     cfg,
		session: sess,
		shares:  make(map[string]*smb2.Share),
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
	return sh.MkdirAll(smbPath, 0o755)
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
	if parent != "." && parent != "" {
		if err := sh.MkdirAll(strings.ReplaceAll(parent, "/", `\`), 0o755); err != nil {
			return 0, err
		}
	}

	f, err := sh.OpenFile(smbPath, os.O_WRONLY|os.O_CREATE|os.O_TRUNC, 0o644)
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
	return sh.Rename(oldSMB, newSMB)
}
