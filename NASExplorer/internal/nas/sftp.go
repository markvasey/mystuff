package nas

import (
	"bytes"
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

	"github.com/pkg/sftp"
	"golang.org/x/crypto/ssh"
	"nasexplorer/internal/config"
)

type sftpSession struct {
	cfg       config.DriveConfig
	sshConn   *ssh.Client
	client    *sftp.Client
	knownDirs map[string]bool
}

func dialSFTP(ctx context.Context, cfg config.DriveConfig) (Session, error) {
	port := cfg.Port
	if port <= 0 {
		port = 22
	}
	addr := net.JoinHostPort(cfg.Host, strconv.Itoa(port))

	user := strings.TrimSpace(cfg.Username)
	if user == "" {
		return nil, errors.New("SFTP requires a username (enter your NAS username in Drive Settings, or switch protocol to FTP for anonymous guest shares)")
	}
	pwd := cfg.Password

	// Combine modern + legacy SSH algorithms so older NAS devices (e.g. Seagate Central OpenSSH 5.6) handshake cleanly.
	sup := ssh.SupportedAlgorithms()
	ins := ssh.InsecureAlgorithms()

	sshCfg := &ssh.ClientConfig{
		User: user,
		Config: ssh.Config{
			KeyExchanges: append(append([]string{}, sup.KeyExchanges...), ins.KeyExchanges...),
			Ciphers:      append(append([]string{}, sup.Ciphers...), ins.Ciphers...),
			MACs:         append(append([]string{}, sup.MACs...), ins.MACs...),
		},
		HostKeyAlgorithms: append(append([]string{}, sup.HostKeys...), ins.HostKeys...),
		Auth: []ssh.AuthMethod{
			ssh.Password(pwd),
			ssh.KeyboardInteractive(func(_, _ string, questions []string, _ []bool) ([]string, error) {
				ans := make([]string, len(questions))
				for i := range questions {
					ans[i] = pwd
				}
				return ans, nil
			}),
		},
		// Local LAN NAS utility: accept LAN device host keys.
		HostKeyCallback: ssh.InsecureIgnoreHostKey(),
		Timeout:         6 * time.Second,
	}

	d := net.Dialer{
		Timeout:   12 * time.Second,
		KeepAlive: 20 * time.Second,
	}
	rawConn, err := d.DialContext(ctx, "tcp", addr)
	if err != nil {
		return nil, fmt.Errorf("SFTP TCP connect to %s failed: %w", addr, err)
	}

	// Respect context cancellation during SSH handshake
	done := make(chan struct{})
	defer close(done)
	go func() {
		select {
		case <-ctx.Done():
			_ = rawConn.Close()
		case <-done:
		}
	}()

	c, chans, reqs, err := ssh.NewClientConn(rawConn, addr, sshCfg)
	if err != nil {
		_ = rawConn.Close()
		return nil, fmt.Errorf("SFTP SSH handshake/login to %s failed: %w", addr, err)
	}
	sshClient := ssh.NewClient(c, chans, reqs)

	sftpClient, err := sftp.NewClient(
		sshClient,
		sftp.UseConcurrentWrites(true),
		sftp.MaxPacket(32768),
	)
	if err != nil {
		_ = sshClient.Close()
		return nil, fmt.Errorf("starting SFTP subsystem on %s: %w", addr, err)
	}

	return &sftpSession{
		cfg:       cfg,
		sshConn:   sshClient,
		client:    sftpClient,
		knownDirs: make(map[string]bool),
	}, nil
}

func (s *sftpSession) Close() error {
	var err error
	if s.client != nil {
		err = s.client.Close()
	}
	if s.sshConn != nil {
		if cerr := s.sshConn.Close(); err == nil {
			err = cerr
		}
	}
	return err
}

func (s *sftpSession) resolveShare(share string) string {
	share = strings.Trim(strings.TrimSpace(share), "/\\")
	def := strings.Trim(strings.TrimSpace(s.cfg.DefaultShare), "/\\")
	if share == "" {
		return def
	}
	if strings.EqualFold(share, "Public") && strings.EqualFold(def, "Data/Public") {
		return "Data/Public"
	}
	return share
}

func toSFTPPath(share, relPath string) (string, string, error) {
	cleanRel, err := CleanRelPath(relPath)
	if err != nil {
		return "", "", err
	}
	cleanShare, err := CleanRelPath(share)
	if err != nil {
		return "", "", err
	}
	base := "/"
	if cleanShare != "" {
		base = "/" + cleanShare
	}
	if cleanRel == "" {
		return base, "", nil
	}
	return path.Join(base, cleanRel), cleanRel, nil
}

func (s *sftpSession) ListShares(_ context.Context) ([]ShareInfo, error) {
	var shares []ShareInfo
	// On Seagate Central SFTP, shares live either directly at / or under /Data.
	if infos, err := s.client.ReadDir("/Data"); err == nil {
		var primary, others []ShareInfo
		for _, fi := range infos {
			if fi.IsDir() && !strings.HasPrefix(fi.Name(), ".") {
				n := fi.Name()
				item := ShareInfo{Name: "Data/" + n, Comment: "Seagate share"}
				if n == "Public" || n == s.cfg.Username || n == "admin" {
					primary = append(primary, item)
				} else {
					others = append(others, item)
				}
			}
		}
		shares = append(shares, primary...)
		shares = append(shares, ShareInfo{Name: "Data", Comment: "All Seagate folders (/Data)"})
		shares = append(shares, others...)
		shares = append(shares, ShareInfo{Name: "/", Comment: "Root filesystem (/)"})
		return shares, nil
	}

	infos, err := s.client.ReadDir("/")
	if err != nil {
		if wd, werr := s.client.Getwd(); werr == nil && wd != "" {
			return []ShareInfo{{Name: strings.TrimPrefix(wd, "/"), Comment: "Home directory"}}, nil
		}
		return nil, err
	}
	shares = append(shares, ShareInfo{Name: "/", Comment: "Root directory (/)"})
	for _, fi := range infos {
		if fi.IsDir() && !strings.HasPrefix(fi.Name(), ".") {
			shares = append(shares, ShareInfo{Name: fi.Name()})
		}
	}
	return shares, nil
}

func (s *sftpSession) DiskUsage(_ context.Context, share string) (*DiskUsage, error) {
	full, _, err := toSFTPPath(s.resolveShare(share), "")
	if err != nil {
		return nil, err
	}
	vfs, err := s.client.StatVFS(full)
	if err != nil {
		// Fallback to root if default share folder isn't created yet
		vfs, err = s.client.StatVFS("/")
		if err != nil {
			return nil, err
		}
	}
	unit := vfs.Frsize
	if unit == 0 {
		unit = vfs.Bsize
	}
	total := vfs.Blocks * unit
	free := vfs.Bavail * unit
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

const fastListPerlCmd = `/usr/bin/perl -e '
my $d = do { local $/; <STDIN> };
exit 2 unless defined $d && length($d);
opendir(my $dh, $d) or exit 2;
my %seen;
while (defined(my $n = readdir($dh))) {
  next if $n eq "." || $n eq ".." || $seen{$n}++;
  next if $n eq ".AppleDouble" || $n eq ".AppleDesktop" || $n eq "Temporary Items";
  next if $n =~ /^(bootstrapdb(_\d|$)|media_server_daemon\.txt(\.\d+)?(_\d|$)|messages(_\d|$))/;
  my @s = lstat("$d/$n");
  next unless @s;
  my $isdir = (-d _) ? 1 : 0;
  print "$isdir\t$s[7]\t$s[9]\t$n\0";
}
'`

func shellQuoteSingle(s string) string {
	return "'" + strings.ReplaceAll(s, "'", `'\''`) + "'"
}

func (s *sftpSession) listDirFastSSH(full, cleanRel string) ([]Entry, bool) {
	if s.sshConn == nil {
		return nil, false
	}
	sess, err := s.sshConn.NewSession()
	if err != nil {
		return nil, false
	}
	defer sess.Close()

	// Pass the target directory path over STDIN rather than interpolating it into the remote shell command.
	sess.Stdin = strings.NewReader(full)
	out, err := sess.Output(fastListPerlCmd)
	if err != nil {
		return nil, false
	}

	records := bytes.Split(out, []byte{0})
	entries := make([]Entry, 0, len(records))
	for _, rec := range records {
		if len(rec) == 0 {
			continue
		}
		parts := strings.SplitN(string(rec), "\t", 4)
		if len(parts) != 4 {
			continue
		}
		name := parts[3]
		if name == "" {
			continue
		}
		isDir := parts[0] == "1"
		size, _ := strconv.ParseInt(parts[1], 10, 64)
		mtimeSec, _ := strconv.ParseInt(parts[2], 10, 64)
		ep := name
		if cleanRel != "" {
			ep = cleanRel + "/" + name
		}
		entries = append(entries, Entry{
			Name:    name,
			Path:    ep,
			IsDir:   isDir,
			Size:    size,
			ModTime: time.Unix(mtimeSec, 0),
		})
	}
	SortEntries(entries)
	return entries, true
}

func (s *sftpSession) ListDir(_ context.Context, share, relPath string) ([]Entry, error) {
	full, cleanRel, err := toSFTPPath(s.resolveShare(share), relPath)
	if err != nil {
		return nil, err
	}
	if fastEntries, ok := s.listDirFastSSH(full, cleanRel); ok {
		return fastEntries, nil
	}
	infos, err := s.client.ReadDir(full)
	if err != nil {
		return nil, err
	}
	entries := make([]Entry, 0, len(infos))
	seen := make(map[string]bool)
	for _, fi := range infos {
		name := fi.Name()
		if name == "." || name == ".." || seen[name] {
			continue
		}
		seen[name] = true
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

func (s *sftpSession) Stat(_ context.Context, share, relPath string) (*Entry, error) {
	full, cleanRel, err := toSFTPPath(s.resolveShare(share), relPath)
	if err != nil {
		return nil, err
	}
	fi, err := s.client.Stat(full)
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

func (s *sftpSession) cacheKnownDir(fullDir string) {
	if s.knownDirs == nil {
		s.knownDirs = make(map[string]bool)
	}
	cur := path.Clean(fullDir)
	for cur != "" && cur != "/" && cur != "." {
		s.knownDirs[cur] = true
		parent := path.Dir(cur)
		if parent == cur {
			break
		}
		cur = parent
	}
}

func (s *sftpSession) MkdirAll(_ context.Context, share, relPath string) error {
	full, cleanRel, err := toSFTPPath(s.resolveShare(share), relPath)
	if err != nil {
		return err
	}
	if cleanRel == "" && full == "/" {
		return nil
	}
	if s.knownDirs[full] {
		return nil
	}
	if err := s.client.MkdirAll(full); err != nil {
		return err
	}
	s.cacheKnownDir(full)
	return nil
}

func (s *sftpSession) OpenRead(_ context.Context, share, relPath string) (io.ReadCloser, *Entry, error) {
	full, cleanRel, err := toSFTPPath(s.resolveShare(share), relPath)
	if err != nil {
		return nil, nil, err
	}
	f, err := s.client.Open(full)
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

func (s *sftpSession) WriteFile(ctx context.Context, share, relPath string, r io.Reader, modTime time.Time, onProgress func(written int64)) (int64, error) {
	full, cleanRel, err := toSFTPPath(s.resolveShare(share), relPath)
	if err != nil {
		return 0, err
	}
	if cleanRel == "" {
		return 0, errors.New("target file path cannot be empty")
	}
	parent := path.Dir(full)
	if parent != "/" && parent != "." && !s.knownDirs[parent] {
		if err := s.client.MkdirAll(parent); err != nil {
			return 0, err
		}
		s.cacheKnownDir(parent)
	}
	f, err := s.client.OpenFile(full, os.O_WRONLY|os.O_CREATE|os.O_TRUNC)
	if err != nil && !IsTransportError(err) && parent != "/" && parent != "." {
		delete(s.knownDirs, parent)
		if mkErr := s.client.MkdirAll(parent); mkErr == nil {
			s.cacheKnownDir(parent)
			f, err = s.client.OpenFile(full, os.O_WRONLY|os.O_CREATE|os.O_TRUNC)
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
		_ = s.client.Chtimes(full, modTime, modTime)
	}
	return n, nil
}

func (s *sftpSession) Remove(ctx context.Context, share, relPath string, recursive bool) error {
	full, cleanRel, err := toSFTPPath(s.resolveShare(share), relPath)
	if err != nil {
		return err
	}
	if cleanRel == "" {
		return errors.New("refusing to delete share root")
	}
	clear(s.knownDirs)
	if !recursive {
		return s.client.Remove(full)
	}
	return s.removeRecursive(ctx, full)
}

func (s *sftpSession) removeRecursive(ctx context.Context, full string) error {
	if err := ctx.Err(); err != nil {
		return err
	}
	fi, err := s.client.Lstat(full)
	if err != nil {
		if errors.Is(err, os.ErrNotExist) {
			return nil
		}
		return err
	}
	if !fi.IsDir() {
		return s.client.Remove(full)
	}
	children, err := s.client.ReadDir(full)
	if err != nil {
		return err
	}
	for _, child := range children {
		if child.Name() == "." || child.Name() == ".." {
			continue
		}
		if err := s.removeRecursive(ctx, path.Join(full, child.Name())); err != nil {
			return err
		}
	}
	return s.client.RemoveDirectory(full)
}

func (s *sftpSession) Rename(_ context.Context, share, oldRelPath, newRelPath string) error {
	resolved := s.resolveShare(share)
	oldFull, oldClean, err := toSFTPPath(resolved, oldRelPath)
	if err != nil {
		return err
	}
	newFull, newClean, err := toSFTPPath(resolved, newRelPath)
	if err != nil {
		return err
	}
	if oldClean == "" || newClean == "" {
		return errors.New("cannot rename share root")
	}
	clear(s.knownDirs)
	_ = s.client.Remove(newFull)
	return s.client.Rename(oldFull, newFull)
}
