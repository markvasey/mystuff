package nas

import (
	"context"
	"errors"
	"fmt"
	"io"
	"net"
	"path"
	"strconv"
	"strings"
	"time"

	"github.com/jlaffaye/ftp"
	"nasexplorer/internal/config"
)

type ftpSession struct {
	cfg  config.DriveConfig
	conn *ftp.ServerConn
}

func dialFTP(ctx context.Context, cfg config.DriveConfig) (Session, error) {
	port := cfg.Port
	if port <= 0 {
		port = 21
	}
	addr := net.JoinHostPort(cfg.Host, strconv.Itoa(port))

	conn, err := ftp.Dial(addr, ftp.DialWithContext(ctx), ftp.DialWithTimeout(6*time.Second))
	if err != nil {
		return nil, fmt.Errorf("FTP connect to %s failed: %w", addr, err)
	}
	user := strings.TrimSpace(cfg.Username)
	pwd := cfg.Password
	if user == "" {
		user = "anonymous"
		if pwd == "" {
			pwd = "anonymous"
		}
	}
	if err := conn.Login(user, pwd); err != nil {
		_ = conn.Quit()
		return nil, fmt.Errorf("FTP login to %s failed: %w", addr, err)
	}
	return &ftpSession{cfg: cfg, conn: conn}, nil
}

func (f *ftpSession) Close() error {
	if f.conn != nil {
		return f.conn.Quit()
	}
	return nil
}

func toFTPPath(share, relPath string) (string, string, error) {
	cleanRel, err := CleanRelPath(relPath)
	if err != nil {
		return "", "", err
	}
	share = strings.Trim(strings.TrimSpace(share), "/\\")
	base := "/"
	if share != "" && share != "." {
		base = "/" + share
	}
	if cleanRel == "" {
		return base, "", nil
	}
	return path.Join(base, cleanRel), cleanRel, nil
}

func (f *ftpSession) ListShares(_ context.Context) ([]ShareInfo, error) {
	ents, err := f.conn.List("/")
	if err != nil {
		return nil, err
	}
	var out []ShareInfo
	for _, e := range ents {
		if e.Name == "." || e.Name == ".." {
			continue
		}
		if e.Type == ftp.EntryTypeFolder {
			out = append(out, ShareInfo{Name: e.Name})
		}
	}
	out = append(out, ShareInfo{Name: "/", Comment: "FTP Root (/)"})
	return out, nil
}

func (f *ftpSession) DiskUsage(_ context.Context, _ string) (*DiskUsage, error) {
	return nil, nil
}

func (f *ftpSession) ListDir(_ context.Context, share, relPath string) ([]Entry, error) {
	full, cleanRel, err := toFTPPath(share, relPath)
	if err != nil {
		return nil, err
	}
	ents, err := f.conn.List(full)
	if err != nil {
		return nil, err
	}
	out := make([]Entry, 0, len(ents))
	for _, e := range ents {
		if e.Name == "." || e.Name == ".." {
			continue
		}
		ep := e.Name
		if cleanRel != "" {
			ep = cleanRel + "/" + e.Name
		}
		out = append(out, Entry{
			Name:    e.Name,
			Path:    ep,
			IsDir:   e.Type == ftp.EntryTypeFolder,
			Size:    int64(e.Size),
			ModTime: e.Time,
		})
	}
	SortEntries(out)
	return out, nil
}

func (f *ftpSession) Stat(_ context.Context, share, relPath string) (*Entry, error) {
	full, cleanRel, err := toFTPPath(share, relPath)
	if err != nil {
		return nil, err
	}
	e, err := f.conn.GetEntry(full)
	if err != nil {
		return nil, err
	}
	return &Entry{
		Name:    e.Name,
		Path:    cleanRel,
		IsDir:   e.Type == ftp.EntryTypeFolder,
		Size:    int64(e.Size),
		ModTime: e.Time,
	}, nil
}

func (f *ftpSession) MkdirAll(_ context.Context, share, relPath string) error {
	full, _, err := toFTPPath(share, relPath)
	if err != nil {
		return err
	}
	parts := strings.Split(strings.Trim(full, "/"), "/")
	cur := ""
	for _, p := range parts {
		if p == "" {
			continue
		}
		cur += "/" + p
		_ = f.conn.MakeDir(cur)
	}
	return nil
}

func (f *ftpSession) OpenRead(_ context.Context, share, relPath string) (io.ReadCloser, *Entry, error) {
	full, cleanRel, err := toFTPPath(share, relPath)
	if err != nil {
		return nil, nil, err
	}
	var size int64
	var mod time.Time
	if e, gerr := f.conn.GetEntry(full); gerr == nil && e != nil {
		size = int64(e.Size)
		mod = e.Time
	}
	resp, err := f.conn.Retr(full)
	if err != nil {
		return nil, nil, err
	}
	return resp, &Entry{
		Name:    path.Base(cleanRel),
		Path:    cleanRel,
		IsDir:   false,
		Size:    size,
		ModTime: mod,
	}, nil
}

type progressReader struct {
	ctx        context.Context
	r          io.Reader
	readBytes  int64
	onProgress func(written int64)
}

func (pr *progressReader) Read(p []byte) (int, error) {
	if err := pr.ctx.Err(); err != nil {
		return 0, err
	}
	n, err := pr.r.Read(p)
	if n > 0 {
		pr.readBytes += int64(n)
		if pr.onProgress != nil {
			pr.onProgress(pr.readBytes)
		}
	}
	return n, err
}

func (f *ftpSession) WriteFile(ctx context.Context, share, relPath string, r io.Reader, modTime time.Time, onProgress func(written int64)) (int64, error) {
	full, cleanRel, err := toFTPPath(share, relPath)
	if err != nil {
		return 0, err
	}
	if cleanRel == "" {
		return 0, errors.New("target file path cannot be empty")
	}
	if err := f.MkdirAll(ctx, share, path.Dir(cleanRel)); err != nil {
		return 0, err
	}
	pr := &progressReader{ctx: ctx, r: r, onProgress: onProgress}
	if err := f.conn.Stor(full, pr); err != nil {
		return pr.readBytes, err
	}
	if !modTime.IsZero() && f.conn.IsSetTimeSupported() {
		_ = f.conn.SetTime(full, modTime)
	}
	return pr.readBytes, nil
}

func (f *ftpSession) Remove(_ context.Context, share, relPath string, recursive bool) error {
	full, cleanRel, err := toFTPPath(share, relPath)
	if err != nil {
		return err
	}
	if cleanRel == "" {
		return errors.New("refusing to delete share root")
	}
	if recursive {
		if err := f.conn.Delete(full); err == nil {
			return nil
		}
		return f.conn.RemoveDirRecur(full)
	}
	if err := f.conn.Delete(full); err == nil {
		return nil
	}
	return f.conn.RemoveDir(full)
}

func (f *ftpSession) Rename(_ context.Context, share, oldRelPath, newRelPath string) error {
	oldFull, oldClean, err := toFTPPath(share, oldRelPath)
	if err != nil {
		return err
	}
	newFull, newClean, err := toFTPPath(share, newRelPath)
	if err != nil {
		return err
	}
	if oldClean == "" || newClean == "" {
		return errors.New("cannot rename share root")
	}
	return f.conn.Rename(oldFull, newFull)
}
