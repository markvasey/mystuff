package nas

import (
	"context"
	"errors"
	"fmt"
	"io"
	"net"
	"os"
	"path"
	"path/filepath"
	"sort"
	"strings"
	"syscall"
	"time"

	"nasexplorer/internal/config"
)

const copyBufSize = 1024 * 1024 // 1 MiB streaming buffer

// ShareInfo describes an available top-level share or root folder on a NAS drive.
type ShareInfo struct {
	Name    string `json:"name"`
	Comment string `json:"comment,omitempty"`
}

// DiskUsage reports storage capacity in bytes.
type DiskUsage struct {
	TotalBytes uint64 `json:"totalBytes"`
	FreeBytes  uint64 `json:"freeBytes"`
	UsedBytes  uint64 `json:"usedBytes"`
}

// DriveStatus summarizes a connectivity check against a drive.
type DriveStatus struct {
	DriveID   string      `json:"driveId"`
	Online    bool        `json:"online"`
	LatencyMs int64       `json:"latencyMs"`
	Protocol  string      `json:"protocol"`
	Shares    []ShareInfo `json:"shares,omitempty"`
	Usage     *DiskUsage  `json:"usage,omitempty"`
	AuthError bool        `json:"authError,omitempty"`
	Error     string      `json:"error,omitempty"`
}

// Entry represents a file or directory on a NAS share.
type Entry struct {
	Name    string    `json:"name"`
	Path    string    `json:"path"` // slash-separated path relative to share
	IsDir   bool      `json:"isDir"`
	Size    int64     `json:"size"`
	ModTime time.Time `json:"modTime"`
}

// Session represents an open authenticated connection to a NAS drive.
// A single Session is not safe for concurrent calls without external locking.
type Session interface {
	Close() error
	ListShares(ctx context.Context) ([]ShareInfo, error)
	DiskUsage(ctx context.Context, share string) (*DiskUsage, error)
	ListDir(ctx context.Context, share, relPath string) ([]Entry, error)
	Stat(ctx context.Context, share, relPath string) (*Entry, error)
	MkdirAll(ctx context.Context, share, relPath string) error
	OpenRead(ctx context.Context, share, relPath string) (io.ReadCloser, *Entry, error)
	WriteFile(ctx context.Context, share, relPath string, r io.Reader, modTime time.Time, onProgress func(written int64)) (int64, error)
	Remove(ctx context.Context, share, relPath string, recursive bool) error
	Rename(ctx context.Context, share, oldRelPath, newRelPath string) error
}

// Opener creates a Session for a DriveConfig (replaceable in tests).
type Opener func(ctx context.Context, cfg config.DriveConfig) (Session, error)

// Connect opens a new NAS Session using the protocol configured on cfg.
func Connect(ctx context.Context, cfg config.DriveConfig) (Session, error) {
	switch strings.ToLower(strings.TrimSpace(cfg.Protocol)) {
	case "", config.ProtocolSMB:
		return dialSMB(ctx, cfg)
	case config.ProtocolSMB1:
		return dialSMBLegacy(ctx, cfg)
	case config.ProtocolSFTP:
		return dialSFTP(ctx, cfg)
	case config.ProtocolFTP:
		return dialFTP(ctx, cfg)
	default:
		return nil, fmt.Errorf("unsupported NAS protocol %q", cfg.Protocol)
	}
}

// CleanRelPath normalizes a user-supplied share-relative path to clean forward-slash form
// with no leading or trailing slashes ("" for share root), rejecting ".." traversal.
func CleanRelPath(p string) (string, error) {
	p = strings.ReplaceAll(strings.TrimSpace(p), "\\", "/")
	p = strings.Trim(p, "/")
	if p == "" || p == "." {
		return "", nil
	}
	cleaned := path.Clean(p)
	if cleaned == "." {
		return "", nil
	}
	if cleaned == ".." || strings.HasPrefix(cleaned, "../") {
		return "", errors.New("invalid relative path traversal")
	}
	return cleaned, nil
}

// SortEntries orders directories first, then case-insensitive alphabetical by name.
func SortEntries(entries []Entry) {
	sort.Slice(entries, func(i, j int) bool {
		if entries[i].IsDir != entries[j].IsDir {
			return entries[i].IsDir
		}
		li := strings.ToLower(entries[i].Name)
		lj := strings.ToLower(entries[j].Name)
		if li != lj {
			return li < lj
		}
		return entries[i].Name < entries[j].Name
	})
}

// ProbeDrive tests connectivity, lists shares, and queries disk usage for a drive.
func ProbeDrive(ctx context.Context, opener Opener, cfg config.DriveConfig) DriveStatus {
	if opener == nil {
		opener = Connect
	}
	start := time.Now()
	st := DriveStatus{
		DriveID:  cfg.ID,
		Protocol: cfg.Protocol,
	}
	cctx, cancel := context.WithTimeout(ctx, 15*time.Second)
	defer cancel()

	sess, err := opener(cctx, cfg)
	st.LatencyMs = time.Since(start).Milliseconds()
	if err != nil {
		st.Error = err.Error()
		st.AuthError = looksLikeAuthError(err)
		return st
	}
	defer sess.Close()
	st.Online = true

	shares, serr := sess.ListShares(cctx)
	if serr == nil {
		st.Shares = shares
	}

	targetShare := strings.TrimSpace(cfg.DefaultShare)
	if targetShare == "" && len(st.Shares) > 0 {
		targetShare = st.Shares[0].Name
	}
	if targetShare != "" {
		if usage, uerr := sess.DiskUsage(cctx, targetShare); uerr == nil && usage != nil {
			st.Usage = usage
		}
	}
	return st
}

func looksLikeAuthError(err error) bool {
	if err == nil {
		return false
	}
	msg := strings.ToLower(err.Error())
	return strings.Contains(msg, "logon failure") ||
		strings.Contains(msg, "access denied") ||
		strings.Contains(msg, "unable to authenticate") ||
		strings.Contains(msg, "login incorrect") ||
		strings.Contains(msg, "530 ") ||
		strings.Contains(msg, "permission denied")
}

// IsTransportError reports whether err indicates a dropped, reset, or timed-out network/session connection
// that can be recovered by closing the dead session and dialling a fresh NAS connection.
func IsTransportError(err error) bool {
	if err == nil {
		return false
	}
	if errors.Is(err, context.Canceled) ||
		errors.Is(err, os.ErrNotExist) ||
		errors.Is(err, os.ErrExist) ||
		errors.Is(err, os.ErrPermission) {
		return false
	}
	if looksLikeAuthError(err) {
		return false
	}
	if errors.Is(err, io.EOF) ||
		errors.Is(err, io.ErrUnexpectedEOF) ||
		errors.Is(err, net.ErrClosed) ||
		errors.Is(err, syscall.ECONNRESET) ||
		errors.Is(err, syscall.EPIPE) ||
		errors.Is(err, syscall.ECONNABORTED) ||
		errors.Is(err, syscall.ECONNREFUSED) ||
		errors.Is(err, syscall.ETIMEDOUT) ||
		errors.Is(err, syscall.ENETUNREACH) ||
		errors.Is(err, syscall.EHOSTUNREACH) {
		return true
	}
	msg := strings.ToLower(err.Error())
	if strings.Contains(msg, "550 ") ||
		strings.Contains(msg, "no such file") ||
		strings.Contains(msg, "file does not exist") {
		return false
	}
	for _, sub := range []string{
		"connection error",
		"connection reset",
		"broken pipe",
		"unexpected eof",
		"use of closed network connection",
		"i/o timeout",
		"timed out",
		"transport error",
		"software caused connection abort",
		"connection aborted",
		"connection lost",
		"connection refused",
		"network is unreachable",
		"no route to host",
		"server closed",
		"session closed",
		"connection closed",
		"bad file descriptor",
	} {
		if strings.Contains(msg, sub) {
			return true
		}
	}
	if msg == "eof" || strings.HasSuffix(msg, ": eof") {
		return true
	}
	return false
}

func streamCopyWithContext(ctx context.Context, dst io.Writer, src io.Reader, onProgress func(written int64)) (int64, error) {
	buf := make([]byte, copyBufSize)
	var total int64
	for {
		if err := ctx.Err(); err != nil {
			return total, err
		}
		nr, rerr := src.Read(buf)
		if nr > 0 {
			nw, werr := dst.Write(buf[:nr])
			if nw > 0 {
				total += int64(nw)
				if onProgress != nil {
					onProgress(total)
				}
			}
			if werr != nil {
				return total, werr
			}
			if nw != nr {
				return total, io.ErrShortWrite
			}
		}
		if rerr != nil {
			if rerr == io.EOF {
				return total, nil
			}
			return total, rerr
		}
	}
}

// LocalDirSession adapts a local directory into a Session (used by automated tests).
type LocalDirSession struct {
	Root string
}

func (l *LocalDirSession) Close() error { return nil }

func (l *LocalDirSession) resolve(share, relPath string) (string, string, error) {
	if strings.TrimSpace(l.Root) == "" {
		return "", "", errors.New("local session root is not configured")
	}
	rootAbs, err := filepath.Abs(l.Root)
	if err != nil {
		return "", "", err
	}
	cleanShare, err := CleanRelPath(share)
	if err != nil {
		return "", "", err
	}
	cleanRel, err := CleanRelPath(relPath)
	if err != nil {
		return "", "", err
	}
	target := rootAbs
	if cleanShare != "" {
		target = filepath.Join(target, filepath.FromSlash(cleanShare))
	}
	if cleanRel != "" {
		target = filepath.Join(target, filepath.FromSlash(cleanRel))
	}
	fullAbs, err := filepath.Abs(target)
	if err != nil {
		return "", "", err
	}
	fullAbs = filepath.Clean(fullAbs)
	if fullAbs == rootAbs {
		return rootAbs, cleanRel, nil
	}
	rootPrefix := rootAbs
	if !strings.HasSuffix(rootPrefix, string(filepath.Separator)) {
		rootPrefix += string(filepath.Separator)
	}
	if !strings.HasPrefix(fullAbs, rootPrefix) {
		return "", "", errors.New("resolved path escapes local session root")
	}
	return fullAbs, cleanRel, nil
}

func (l *LocalDirSession) ListShares(_ context.Context) ([]ShareInfo, error) {
	ents, err := os.ReadDir(l.Root)
	if err != nil {
		return nil, err
	}
	var out []ShareInfo
	for _, e := range ents {
		if e.IsDir() {
			out = append(out, ShareInfo{Name: e.Name()})
		}
	}
	return out, nil
}

func (l *LocalDirSession) DiskUsage(_ context.Context, _ string) (*DiskUsage, error) {
	return &DiskUsage{TotalBytes: 1000 * 1024 * 1024, FreeBytes: 600 * 1024 * 1024, UsedBytes: 400 * 1024 * 1024}, nil
}

func (l *LocalDirSession) ListDir(_ context.Context, share, relPath string) ([]Entry, error) {
	full, cleanRel, err := l.resolve(share, relPath)
	if err != nil {
		return nil, err
	}
	ents, err := os.ReadDir(full)
	if err != nil {
		return nil, err
	}
	out := make([]Entry, 0, len(ents))
	for _, e := range ents {
		info, ierr := e.Info()
		if ierr != nil {
			continue
		}
		ep := e.Name()
		if cleanRel != "" {
			ep = cleanRel + "/" + e.Name()
		}
		out = append(out, Entry{
			Name:    e.Name(),
			Path:    ep,
			IsDir:   info.IsDir(),
			Size:    info.Size(),
			ModTime: info.ModTime(),
		})
	}
	SortEntries(out)
	return out, nil
}

func (l *LocalDirSession) Stat(_ context.Context, share, relPath string) (*Entry, error) {
	full, cleanRel, err := l.resolve(share, relPath)
	if err != nil {
		return nil, err
	}
	info, err := os.Stat(full)
	if err != nil {
		return nil, err
	}
	return &Entry{
		Name:    info.Name(),
		Path:    cleanRel,
		IsDir:   info.IsDir(),
		Size:    info.Size(),
		ModTime: info.ModTime(),
	}, nil
}

func (l *LocalDirSession) MkdirAll(_ context.Context, share, relPath string) error {
	full, _, err := l.resolve(share, relPath)
	if err != nil {
		return err
	}
	return os.MkdirAll(full, 0o755)
}

func (l *LocalDirSession) OpenRead(_ context.Context, share, relPath string) (io.ReadCloser, *Entry, error) {
	full, cleanRel, err := l.resolve(share, relPath)
	if err != nil {
		return nil, nil, err
	}
	f, err := os.Open(full)
	if err != nil {
		return nil, nil, err
	}
	info, err := f.Stat()
	if err != nil {
		f.Close()
		return nil, nil, err
	}
	return f, &Entry{
		Name:    info.Name(),
		Path:    cleanRel,
		IsDir:   info.IsDir(),
		Size:    info.Size(),
		ModTime: info.ModTime(),
	}, nil
}

func (l *LocalDirSession) WriteFile(ctx context.Context, share, relPath string, r io.Reader, modTime time.Time, onProgress func(written int64)) (int64, error) {
	full, _, err := l.resolve(share, relPath)
	if err != nil {
		return 0, err
	}
	if err := os.MkdirAll(filepath.Dir(full), 0o755); err != nil {
		return 0, err
	}
	f, err := os.Create(full)
	if err != nil {
		return 0, err
	}
	n, cerr := streamCopyWithContext(ctx, f, r, onProgress)
	closeErr := f.Close()
	if cerr != nil {
		return n, cerr
	}
	if closeErr != nil {
		return n, closeErr
	}
	if !modTime.IsZero() {
		_ = os.Chtimes(full, modTime, modTime)
	}
	return n, nil
}

func (l *LocalDirSession) Remove(_ context.Context, share, relPath string, recursive bool) error {
	full, cleanRel, err := l.resolve(share, relPath)
	if err != nil {
		return err
	}
	if cleanRel == "" {
		return errors.New("refusing to remove share root")
	}
	if recursive {
		return os.RemoveAll(full)
	}
	return os.Remove(full)
}

func (l *LocalDirSession) Rename(_ context.Context, share, oldRelPath, newRelPath string) error {
	oldFull, oldClean, err := l.resolve(share, oldRelPath)
	if err != nil {
		return err
	}
	newFull, newClean, err := l.resolve(share, newRelPath)
	if err != nil {
		return err
	}
	if oldClean == "" || newClean == "" {
		return errors.New("cannot rename share root")
	}
	return os.Rename(oldFull, newFull)
}
