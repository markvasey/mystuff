package backup

import (
	"context"
	"errors"
	"fmt"
	"io"
	"time"

	"nasexplorer/internal/config"
	"nasexplorer/internal/nas"
)

var errDriveLost = errors.New("NAS drive connection lost after reconnect attempts")

var defaultReconnectBackoffs = []time.Duration{
	1 * time.Second,
	2 * time.Second,
	4 * time.Second,
	8 * time.Second,
	15 * time.Second,
	20 * time.Second,
}

// resilientSession wraps a nas.Session and automatically reconnects with exponential backoff
// if the NAS resets or drops the underlying SMB/SFTP/FTP TCP connection during long transfers.
type resilientSession struct {
	opener   nas.Opener
	cfg      config.DriveConfig
	backoffs []time.Duration
	onStatus func(msg string)

	sess    nas.Session
	lost    bool
	lastErr error
}

func newResilientSession(ctx context.Context, opener nas.Opener, cfg config.DriveConfig, backoffs []time.Duration, onStatus func(msg string)) (*resilientSession, error) {
	if len(backoffs) == 0 {
		backoffs = defaultReconnectBackoffs
	}
	rs := &resilientSession{
		opener:   opener,
		cfg:      cfg,
		backoffs: backoffs,
		onStatus: onStatus,
	}
	sess, err := opener(ctx, cfg)
	if err != nil {
		return nil, err
	}
	rs.sess = sess
	return rs, nil
}

func (r *resilientSession) closeInner() {
	if r.sess != nil {
		_ = r.sess.Close()
		r.sess = nil
	}
}

func (r *resilientSession) Close() error {
	r.closeInner()
	return nil
}

func (r *resilientSession) do(ctx context.Context, op func(sess nas.Session) error) error {
	if r.lost {
		return fmt.Errorf("%w: %v", errDriveLost, r.lastErr)
	}
	if err := ctx.Err(); err != nil {
		return err
	}

	if r.sess != nil {
		err := op(r.sess)
		if err == nil {
			return nil
		}
		if ctx.Err() != nil {
			return ctx.Err()
		}
		if !nas.IsTransportError(err) {
			return err
		}
		r.lastErr = err
		r.closeInner()
	}

	for attempt, wait := range r.backoffs {
		if err := ctx.Err(); err != nil {
			return err
		}
		if r.onStatus != nil {
			r.onStatus(fmt.Sprintf("%s connection reset; reconnecting (%d/%d)...", r.cfg.Name, attempt+1, len(r.backoffs)))
		}
		timer := time.NewTimer(wait)
		select {
		case <-ctx.Done():
			timer.Stop()
			return ctx.Err()
		case <-timer.C:
		}

		newSess, dialErr := r.opener(ctx, r.cfg)
		if dialErr != nil {
			if ctx.Err() != nil {
				return ctx.Err()
			}
			r.lastErr = dialErr
			if !nas.IsTransportError(dialErr) {
				// Non-transport dial error (e.g. credentials revoked)
				r.lost = true
				return fmt.Errorf("%w: %v", errDriveLost, dialErr)
			}
			continue
		}

		r.sess = newSess
		retryErr := op(r.sess)
		if retryErr == nil {
			return nil
		}
		if ctx.Err() != nil {
			return ctx.Err()
		}
		if !nas.IsTransportError(retryErr) {
			// Connection is healthy again; error is specific to this file/path.
			return retryErr
		}
		r.lastErr = retryErr
		r.closeInner()
	}

	r.lost = true
	return fmt.Errorf("%w: %v", errDriveLost, r.lastErr)
}

func (r *resilientSession) ListShares(ctx context.Context) ([]nas.ShareInfo, error) {
	var out []nas.ShareInfo
	err := r.do(ctx, func(s nas.Session) error {
		var e error
		out, e = s.ListShares(ctx)
		return e
	})
	return out, err
}

func (r *resilientSession) DiskUsage(ctx context.Context, share string) (*nas.DiskUsage, error) {
	var out *nas.DiskUsage
	err := r.do(ctx, func(s nas.Session) error {
		var e error
		out, e = s.DiskUsage(ctx, share)
		return e
	})
	return out, err
}

func (r *resilientSession) ListDir(ctx context.Context, share, relPath string) ([]nas.Entry, error) {
	var out []nas.Entry
	err := r.do(ctx, func(s nas.Session) error {
		var e error
		out, e = s.ListDir(ctx, share, relPath)
		return e
	})
	return out, err
}

func (r *resilientSession) Stat(ctx context.Context, share, relPath string) (*nas.Entry, error) {
	var out *nas.Entry
	err := r.do(ctx, func(s nas.Session) error {
		var e error
		out, e = s.Stat(ctx, share, relPath)
		return e
	})
	return out, err
}

func (r *resilientSession) MkdirAll(ctx context.Context, share, relPath string) error {
	return r.do(ctx, func(s nas.Session) error {
		return s.MkdirAll(ctx, share, relPath)
	})
}

func (r *resilientSession) OpenRead(ctx context.Context, share, relPath string) (io.ReadCloser, *nas.Entry, error) {
	var rc io.ReadCloser
	var ent *nas.Entry
	err := r.do(ctx, func(s nas.Session) error {
		var e error
		rc, ent, e = s.OpenRead(ctx, share, relPath)
		return e
	})
	return rc, ent, err
}

func (r *resilientSession) WriteFile(ctx context.Context, share, relPath string, rd io.Reader, modTime time.Time, onProgress func(written int64)) (int64, error) {
	var written int64
	calls := 0
	err := r.do(ctx, func(s nas.Session) error {
		if calls > 0 {
			seeker, ok := rd.(io.Seeker)
			if !ok {
				return errors.New("cannot retry stream after connection reset: reader is not seekable")
			}
			if _, serr := seeker.Seek(0, io.SeekStart); serr != nil {
				return fmt.Errorf("rewinding local file for retry: %w", serr)
			}
			if onProgress != nil {
				onProgress(0)
			}
		}
		calls++
		var e error
		written, e = s.WriteFile(ctx, share, relPath, rd, modTime, onProgress)
		return e
	})
	return written, err
}

func (r *resilientSession) Remove(ctx context.Context, share, relPath string, recursive bool) error {
	return r.do(ctx, func(s nas.Session) error {
		return s.Remove(ctx, share, relPath, recursive)
	})
}

func (r *resilientSession) Rename(ctx context.Context, share, oldRelPath, newRelPath string) error {
	return r.do(ctx, func(s nas.Session) error {
		return s.Rename(ctx, share, oldRelPath, newRelPath)
	})
}
