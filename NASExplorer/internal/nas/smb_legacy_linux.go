//go:build linux

package nas

/*
#cgo LDFLAGS: -ldl
#include <dlfcn.h>
#include <errno.h>
#include <fcntl.h>
#include <stdint.h>
#include <stdlib.h>
#include <string.h>
#include <sys/stat.h>
#include <sys/statvfs.h>
#include <sys/time.h>

typedef void SMBCCTX;

struct smbc_dirent_c {
    unsigned int smbc_type;
    unsigned int dirlen;
    unsigned int commentlen;
    char *comment;
    unsigned int namelen;
    char name[1];
};

struct libsmb_file_info_c {
    uint64_t size;
    uint16_t attrs;
    uint32_t uid;
    uint32_t gid;
    struct timespec btime_ts;
    struct timespec mtime_ts;
    struct timespec atime_ts;
    struct timespec ctime_ts;
    char *name;
    char *short_name;
};

typedef struct {
    char domain[128];
    char username[256];
    char password[256];
} smbc_creds_t;

typedef void (*auth_fn_t)(
    SMBCCTX *c,
    const char *srv,
    const char *shr,
    char *wg, int wglen,
    char *un, int unlen,
    char *pw, int pwlen
);

static void *lib_handle = NULL;

static SMBCCTX* (*fn_new_context)(void) = NULL;
static SMBCCTX* (*fn_init_context)(SMBCCTX *c) = NULL;
static int      (*fn_free_context)(SMBCCTX *c, int shutdown_ctx) = NULL;
static SMBCCTX* (*fn_set_context)(SMBCCTX *c) = NULL;
static void     (*fn_setTimeout)(SMBCCTX *c, int msec) = NULL;
static int      (*fn_setOptionProtocols)(SMBCCTX *c, const char *min_proto, const char *max_proto) = NULL;
static void     (*fn_setOptionUserData)(SMBCCTX *c, void *data) = NULL;
static void*    (*fn_getOptionUserData)(SMBCCTX *c) = NULL;
static void     (*fn_setOptionNoAutoAnonymousLogin)(SMBCCTX *c, int val) = NULL;
static void     (*fn_setFunctionAuthDataWithContext)(SMBCCTX *c, auth_fn_t fn) = NULL;

static int      (*fn_opendir)(const char *durl) = NULL;
static struct smbc_dirent_c* (*fn_readdir)(unsigned int dh) = NULL;
static struct libsmb_file_info_c* (*fn_readdirplus)(unsigned int dh) = NULL;
static int      (*fn_closedir)(int dh) = NULL;
static int      (*fn_stat)(const char *url, struct stat *st) = NULL;
static int      (*fn_statvfs)(char *url, struct statvfs *st) = NULL;
static int      (*fn_mkdir)(const char *durl, mode_t mode) = NULL;
static int      (*fn_rmdir)(const char *durl) = NULL;
static int      (*fn_unlink)(const char *furl) = NULL;
static int      (*fn_rename)(const char *ourl, const char *nurl) = NULL;
static int      (*fn_open)(const char *furl, int flags, mode_t mode) = NULL;
static ssize_t  (*fn_read)(int fd, void *buf, size_t bufsize) = NULL;
static ssize_t  (*fn_write)(int fd, const void *buf, size_t bufsize) = NULL;
static int      (*fn_close)(int fd) = NULL;
static int      (*fn_utimes)(const char *url, struct timeval *tbuf) = NULL;

static void smbc_c_auth_cb(
    SMBCCTX *c,
    const char *srv,
    const char *shr,
    char *wg, int wglen,
    char *un, int unlen,
    char *pw, int pwlen
) {
    if (!c || !fn_getOptionUserData) return;
    smbc_creds_t *creds = (smbc_creds_t*)fn_getOptionUserData(c);
    if (!creds) return;
    if (creds->domain[0] != '\0' && wg && wglen > 1) {
        strncpy(wg, creds->domain, (size_t)(wglen - 1));
        wg[wglen - 1] = '\0';
    }
    if (un && unlen > 1) {
        strncpy(un, creds->username, (size_t)(unlen - 1));
        un[unlen - 1] = '\0';
    }
    if (pw && pwlen > 1) {
        strncpy(pw, creds->password, (size_t)(pwlen - 1));
        pw[pwlen - 1] = '\0';
    }
}

static int load_libsmbclient(void) {
    if (lib_handle != NULL) return 0;
    const char *candidates[] = {
        "/usr/lib/x86_64-linux-gnu/libsmbclient.so.0",
        "libsmbclient.so.0",
        "libsmbclient.so",
        NULL
    };
    for (int i = 0; candidates[i] != NULL; i++) {
        lib_handle = dlopen(candidates[i], RTLD_LAZY);
        if (lib_handle != NULL) break;
    }
    if (lib_handle == NULL) return -1;

    fn_new_context = dlsym(lib_handle, "smbc_new_context");
    fn_init_context = dlsym(lib_handle, "smbc_init_context");
    fn_free_context = dlsym(lib_handle, "smbc_free_context");
    fn_set_context = dlsym(lib_handle, "smbc_set_context");
    fn_setTimeout = dlsym(lib_handle, "smbc_setTimeout");
    fn_setOptionProtocols = dlsym(lib_handle, "smbc_setOptionProtocols");
    fn_setOptionUserData = dlsym(lib_handle, "smbc_setOptionUserData");
    fn_getOptionUserData = dlsym(lib_handle, "smbc_getOptionUserData");
    fn_setOptionNoAutoAnonymousLogin = dlsym(lib_handle, "smbc_setOptionNoAutoAnonymousLogin");
    fn_setFunctionAuthDataWithContext = dlsym(lib_handle, "smbc_setFunctionAuthDataWithContext");

    fn_opendir = dlsym(lib_handle, "smbc_opendir");
    fn_readdir = dlsym(lib_handle, "smbc_readdir");
    fn_readdirplus = dlsym(lib_handle, "smbc_readdirplus");
    fn_closedir = dlsym(lib_handle, "smbc_closedir");
    fn_stat = dlsym(lib_handle, "smbc_stat");
    fn_statvfs = dlsym(lib_handle, "smbc_statvfs");
    fn_mkdir = dlsym(lib_handle, "smbc_mkdir");
    fn_rmdir = dlsym(lib_handle, "smbc_rmdir");
    fn_unlink = dlsym(lib_handle, "smbc_unlink");
    fn_rename = dlsym(lib_handle, "smbc_rename");
    fn_open = dlsym(lib_handle, "smbc_open");
    fn_read = dlsym(lib_handle, "smbc_read");
    fn_write = dlsym(lib_handle, "smbc_write");
    fn_close = dlsym(lib_handle, "smbc_close");
    fn_utimes = dlsym(lib_handle, "smbc_utimes");

    if (!fn_new_context || !fn_init_context || !fn_free_context || !fn_set_context ||
        !fn_opendir || !fn_readdir || !fn_readdirplus || !fn_closedir ||
        !fn_stat || !fn_statvfs || !fn_mkdir || !fn_rmdir || !fn_unlink ||
        !fn_rename || !fn_open || !fn_read || !fn_write || !fn_close) {
        return -2;
    }
    return 0;
}

static SMBCCTX* create_smbc_ctx(const char *domain, const char *user, const char *pass, smbc_creds_t **out_creds) {
    if (load_libsmbclient() != 0) return NULL;
    SMBCCTX *ctx = fn_new_context();
    if (!ctx) return NULL;

    smbc_creds_t *creds = (smbc_creds_t*)calloc(1, sizeof(smbc_creds_t));
    if (!creds) {
        fn_free_context(ctx, 1);
        return NULL;
    }
    if (domain) strncpy(creds->domain, domain, sizeof(creds->domain) - 1);
    if (user && user[0] != '\0') {
        strncpy(creds->username, user, sizeof(creds->username) - 1);
    } else {
        strncpy(creds->username, "guest", sizeof(creds->username) - 1);
    }
    if (pass) strncpy(creds->password, pass, sizeof(creds->password) - 1);

    if (fn_setTimeout) fn_setTimeout(ctx, 15000);
    if (fn_setOptionProtocols) fn_setOptionProtocols(ctx, "NT1", "SMB3");
    if (fn_setOptionUserData) fn_setOptionUserData(ctx, creds);
    if (fn_setOptionNoAutoAnonymousLogin) {
        fn_setOptionNoAutoAnonymousLogin(ctx, 0);
    }
    if (fn_setFunctionAuthDataWithContext) {
        fn_setFunctionAuthDataWithContext(ctx, smbc_c_auth_cb);
    }

    SMBCCTX *inited = fn_init_context(ctx);
    if (!inited) {
        free(creds);
        fn_free_context(ctx, 1);
        return NULL;
    }
    *out_creds = creds;
    return inited;
}

static void destroy_smbc_ctx(SMBCCTX *ctx, smbc_creds_t *creds) {
    if (ctx && fn_free_context) {
        fn_free_context(ctx, 1);
    }
    if (creds) {
        memset(creds, 0, sizeof(smbc_creds_t));
        free(creds);
    }
}

static int c_smbc_opendir(SMBCCTX *ctx, const char *url, int *err_out) {
    fn_set_context(ctx);
    errno = 0;
    int dh = fn_opendir(url);
    *err_out = errno;
    return dh;
}

static struct smbc_dirent_c* c_smbc_readdir(SMBCCTX *ctx, int dh) {
    fn_set_context(ctx);
    return fn_readdir((unsigned int)dh);
}

static const char* c_dirent_name_ptr(struct smbc_dirent_c *de) {
    return de->name;
}

static struct libsmb_file_info_c* c_smbc_readdirplus(SMBCCTX *ctx, int dh) {
    fn_set_context(ctx);
    return fn_readdirplus((unsigned int)dh);
}

static int c_smbc_closedir(SMBCCTX *ctx, int dh) {
    fn_set_context(ctx);
    return fn_closedir(dh);
}

static int c_smbc_stat(SMBCCTX *ctx, const char *url, struct stat *st, int *err_out) {
    fn_set_context(ctx);
    errno = 0;
    int rc = fn_stat(url, st);
    *err_out = errno;
    return rc;
}

static int c_smbc_statvfs(SMBCCTX *ctx, char *url, struct statvfs *st, int *err_out) {
    fn_set_context(ctx);
    errno = 0;
    int rc = fn_statvfs(url, st);
    *err_out = errno;
    return rc;
}

static int c_smbc_mkdir(SMBCCTX *ctx, const char *url, int *err_out) {
    fn_set_context(ctx);
    errno = 0;
    int rc = fn_mkdir(url, 0755);
    *err_out = errno;
    return rc;
}

static int c_smbc_rmdir(SMBCCTX *ctx, const char *url, int *err_out) {
    fn_set_context(ctx);
    errno = 0;
    int rc = fn_rmdir(url);
    *err_out = errno;
    return rc;
}

static int c_smbc_unlink(SMBCCTX *ctx, const char *url, int *err_out) {
    fn_set_context(ctx);
    errno = 0;
    int rc = fn_unlink(url);
    *err_out = errno;
    return rc;
}

static int c_smbc_rename(SMBCCTX *ctx, const char *ourl, const char *nurl, int *err_out) {
    fn_set_context(ctx);
    errno = 0;
    int rc = fn_rename(ourl, nurl);
    *err_out = errno;
    return rc;
}

static int c_smbc_open_read(SMBCCTX *ctx, const char *url, int *err_out) {
    fn_set_context(ctx);
    errno = 0;
    int fd = fn_open(url, O_RDONLY, 0);
    *err_out = errno;
    return fd;
}

static int c_smbc_open_write(SMBCCTX *ctx, const char *url, int *err_out) {
    fn_set_context(ctx);
    errno = 0;
    int fd = fn_open(url, O_WRONLY | O_CREAT | O_TRUNC, 0644);
    *err_out = errno;
    return fd;
}

static ssize_t c_smbc_read(SMBCCTX *ctx, int fd, void *buf, size_t count, int *err_out) {
    fn_set_context(ctx);
    errno = 0;
    ssize_t n = fn_read(fd, buf, count);
    *err_out = errno;
    return n;
}

static ssize_t c_smbc_write(SMBCCTX *ctx, int fd, const void *buf, size_t count, int *err_out) {
    fn_set_context(ctx);
    errno = 0;
    ssize_t n = fn_write(fd, buf, count);
    *err_out = errno;
    return n;
}

static int c_smbc_close(SMBCCTX *ctx, int fd, int *err_out) {
    fn_set_context(ctx);
    errno = 0;
    int rc = fn_close(fd);
    *err_out = errno;
    return rc;
}

static int c_smbc_utimes(SMBCCTX *ctx, const char *url, time_t sec) {
    if (!fn_utimes) return -1;
    fn_set_context(ctx);
    struct timeval tv[2];
    tv[0].tv_sec = sec;
    tv[0].tv_usec = 0;
    tv[1].tv_sec = sec;
    tv[1].tv_usec = 0;
    return fn_utimes(url, tv);
}
*/
import "C"

import (
	"context"
	"errors"
	"fmt"
	"io"
	"net/url"
	"path"
	"strings"
	"sync"
	"syscall"
	"time"
	"unsafe"

	"nasexplorer/internal/config"
)

const smbcTypeFileShare = 3
const dosAttrDirectory = 0x10

// libsmbclient is not thread-safe across global calls; serialize C calls while releasing between I/O chunks.
var libsmbMu sync.Mutex

type smbLegacySession struct {
	cfg    config.DriveConfig
	ctx    unsafe.Pointer
	creds  *C.smbc_creds_t
	closed bool
}

func dialSMBLegacy(ctx context.Context, cfg config.DriveConfig) (Session, error) {
	if err := ctx.Err(); err != nil {
		return nil, err
	}
	libsmbMu.Lock()
	cDom := C.CString(strings.TrimSpace(cfg.Domain))
	cUser := C.CString(strings.TrimSpace(cfg.Username))
	cPass := C.CString(cfg.Password)

	var creds *C.smbc_creds_t
	smbcCtx := C.create_smbc_ctx(cDom, cUser, cPass, &creds)
	C.free(unsafe.Pointer(cDom))
	C.free(unsafe.Pointer(cUser))
	C.free(unsafe.Pointer(cPass))
	libsmbMu.Unlock()

	if smbcCtx == nil {
		return nil, errors.New("failed to initialize libsmbclient (libsmbclient.so.0 not available)")
	}

	s := &smbLegacySession{
		cfg:   cfg,
		ctx:   smbcCtx,
		creds: creds,
	}

	// Verify connectivity & credentials immediately (either via root share enum or default share open)
	rootURL := s.buildURL("", "")
	cURL := C.CString(rootURL)
	var cerr C.int
	libsmbMu.Lock()
	dh := C.c_smbc_opendir(s.ctx, cURL, &cerr)
	if dh >= 0 {
		C.c_smbc_closedir(s.ctx, dh)
	}
	libsmbMu.Unlock()
	C.free(unsafe.Pointer(cURL))

	if dh < 0 {
		defShare := strings.Trim(strings.TrimSpace(cfg.DefaultShare), "/\\")
		if defShare == "" {
			defShare = "Public"
		}
		shURL := C.CString(s.buildURL(defShare, ""))
		var serr C.int
		libsmbMu.Lock()
		dh2 := C.c_smbc_opendir(s.ctx, shURL, &serr)
		if dh2 >= 0 {
			C.c_smbc_closedir(s.ctx, dh2)
		}
		libsmbMu.Unlock()
		C.free(unsafe.Pointer(shURL))
		if dh2 < 0 {
			_ = s.Close()
			return nil, fmt.Errorf("SMB1 connect to %s failed: %v", cfg.Host, smbcErrno(cerr))
		}
	}
	return s, nil
}

func smbcErrno(e C.int) error {
	if e == 0 {
		return errors.New("SMB operation failed")
	}
	errno := syscall.Errno(e)
	if errno == syscall.EACCES || errno == syscall.EPERM {
		return fmt.Errorf("permission denied / login incorrect (%w)", errno)
	}
	return errno
}

func (s *smbLegacySession) Close() error {
	libsmbMu.Lock()
	defer libsmbMu.Unlock()
	if !s.closed && s.ctx != nil {
		C.destroy_smbc_ctx(s.ctx, s.creds)
		s.ctx = nil
		s.creds = nil
		s.closed = true
	}
	return nil
}

func (s *smbLegacySession) buildURL(share, relPath string) string {
	hostPart := s.cfg.Host
	if s.cfg.Port > 0 && s.cfg.Port != 445 && s.cfg.Port != 139 {
		hostPart = fmt.Sprintf("%s:%d", s.cfg.Host, s.cfg.Port)
	}
	share = strings.Trim(strings.TrimSpace(share), "/\\")
	if share == "" {
		return "smb://" + hostPart + "/"
	}
	var segs []string
	segs = append(segs, url.PathEscape(share))
	if relPath != "" {
		for _, p := range strings.Split(relPath, "/") {
			if p != "" && p != "." {
				segs = append(segs, url.PathEscape(p))
			}
		}
	}
	return "smb://" + hostPart + "/" + strings.Join(segs, "/")
}

func (s *smbLegacySession) effectiveShare(share string) (string, error) {
	sh := strings.Trim(strings.TrimSpace(share), "/\\")
	if sh == "" {
		sh = strings.Trim(strings.TrimSpace(s.cfg.DefaultShare), "/\\")
	}
	if sh == "" {
		return "", errors.New("SMB share name is required")
	}
	return sh, nil
}

func (s *smbLegacySession) ListShares(_ context.Context) ([]ShareInfo, error) {
	cURL := C.CString(s.buildURL("", ""))
	defer C.free(unsafe.Pointer(cURL))

	libsmbMu.Lock()
	defer libsmbMu.Unlock()

	var cerr C.int
	dh := C.c_smbc_opendir(s.ctx, cURL, &cerr)
	if dh < 0 {
		return nil, smbcErrno(cerr)
	}
	defer C.c_smbc_closedir(s.ctx, dh)

	var out []ShareInfo
	for {
		de := C.c_smbc_readdir(s.ctx, dh)
		if de == nil {
			break
		}
		if uint32(de.smbc_type) != smbcTypeFileShare {
			continue
		}
		name := C.GoStringN(C.c_dirent_name_ptr(de), C.int(de.namelen))
		name = strings.TrimRight(name, "\x00")
		if name == "" || strings.HasSuffix(name, "$") {
			continue
		}
		comment := ""
		if de.comment != nil {
			comment = C.GoString(de.comment)
		}
		out = append(out, ShareInfo{Name: name, Comment: comment})
	}
	return out, nil
}

func (s *smbLegacySession) DiskUsage(_ context.Context, share string) (*DiskUsage, error) {
	sh, err := s.effectiveShare(share)
	if err != nil {
		return nil, err
	}
	cURL := C.CString(s.buildURL(sh, ""))
	defer C.free(unsafe.Pointer(cURL))

	var vfs C.struct_statvfs
	var cerr C.int
	libsmbMu.Lock()
	rc := C.c_smbc_statvfs(s.ctx, cURL, &vfs, &cerr)
	libsmbMu.Unlock()
	if rc < 0 {
		return nil, smbcErrno(cerr)
	}

	unit := uint64(vfs.f_frsize)
	if unit == 0 {
		unit = uint64(vfs.f_bsize)
	}
	total := uint64(vfs.f_blocks) * unit
	free := uint64(vfs.f_bavail) * unit
	if free == 0 && vfs.f_bfree > 0 {
		free = uint64(vfs.f_bfree) * unit
	}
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

func (s *smbLegacySession) ListDir(_ context.Context, share, relPath string) ([]Entry, error) {
	sh, err := s.effectiveShare(share)
	if err != nil {
		return nil, err
	}
	cleanRel, err := CleanRelPath(relPath)
	if err != nil {
		return nil, err
	}
	cURL := C.CString(s.buildURL(sh, cleanRel))
	defer C.free(unsafe.Pointer(cURL))

	libsmbMu.Lock()
	defer libsmbMu.Unlock()

	var cerr C.int
	dh := C.c_smbc_opendir(s.ctx, cURL, &cerr)
	if dh < 0 {
		return nil, smbcErrno(cerr)
	}
	defer C.c_smbc_closedir(s.ctx, dh)

	var entries []Entry
	seen := make(map[string]bool)
	for {
		fi := C.c_smbc_readdirplus(s.ctx, dh)
		if fi == nil {
			break
		}
		if fi.name == nil {
			continue
		}
		name := C.GoString(fi.name)
		if name == "" || name == "." || name == ".." || seen[name] {
			continue
		}
		seen[name] = true
		isDir := (uint16(fi.attrs) & dosAttrDirectory) != 0
		ep := name
		if cleanRel != "" {
			ep = cleanRel + "/" + name
		}
		entries = append(entries, Entry{
			Name:    name,
			Path:    ep,
			IsDir:   isDir,
			Size:    int64(fi.size),
			ModTime: time.Unix(int64(fi.mtime_ts.tv_sec), int64(fi.mtime_ts.tv_nsec)),
		})
	}
	SortEntries(entries)
	return entries, nil
}

func (s *smbLegacySession) Stat(_ context.Context, share, relPath string) (*Entry, error) {
	sh, err := s.effectiveShare(share)
	if err != nil {
		return nil, err
	}
	cleanRel, err := CleanRelPath(relPath)
	if err != nil {
		return nil, err
	}
	cURL := C.CString(s.buildURL(sh, cleanRel))
	defer C.free(unsafe.Pointer(cURL))

	var st C.struct_stat
	var cerr C.int
	libsmbMu.Lock()
	rc := C.c_smbc_stat(s.ctx, cURL, &st, &cerr)
	libsmbMu.Unlock()
	if rc < 0 {
		return nil, smbcErrno(cerr)
	}
	isDir := (st.st_mode & C.S_IFMT) == C.S_IFDIR
	name := sh
	if cleanRel != "" {
		name = path.Base(cleanRel)
	}
	return &Entry{
		Name:    name,
		Path:    cleanRel,
		IsDir:   isDir,
		Size:    int64(st.st_size),
		ModTime: time.Unix(int64(st.st_mtim.tv_sec), int64(st.st_mtim.tv_nsec)),
	}, nil
}

func (s *smbLegacySession) MkdirAll(_ context.Context, share, relPath string) error {
	sh, err := s.effectiveShare(share)
	if err != nil {
		return err
	}
	cleanRel, err := CleanRelPath(relPath)
	if err != nil {
		return err
	}
	if cleanRel == "" {
		return nil
	}
	parts := strings.Split(cleanRel, "/")
	cur := ""
	for _, p := range parts {
		if p == "" {
			continue
		}
		if cur == "" {
			cur = p
		} else {
			cur = cur + "/" + p
		}
		cURL := C.CString(s.buildURL(sh, cur))
		var cerr C.int
		libsmbMu.Lock()
		rc := C.c_smbc_mkdir(s.ctx, cURL, &cerr)
		libsmbMu.Unlock()
		C.free(unsafe.Pointer(cURL))
		if rc < 0 && syscall.Errno(cerr) != syscall.EEXIST {
			// Double-check if it already exists as a directory
			if st, serr := s.Stat(context.Background(), sh, cur); serr != nil || !st.IsDir {
				return smbcErrno(cerr)
			}
		}
	}
	return nil
}

type smbcReadCloser struct {
	s      *smbLegacySession
	fd     C.int
	closed bool
}

func (r *smbcReadCloser) Read(p []byte) (int, error) {
	if len(p) == 0 {
		return 0, nil
	}
	var cerr C.int
	libsmbMu.Lock()
	if r.closed || r.s.closed {
		libsmbMu.Unlock()
		return 0, io.EOF
	}
	n := C.c_smbc_read(r.s.ctx, r.fd, unsafe.Pointer(&p[0]), C.size_t(len(p)), &cerr)
	libsmbMu.Unlock()
	if n < 0 {
		return 0, smbcErrno(cerr)
	}
	if n == 0 {
		return 0, io.EOF
	}
	return int(n), nil
}

func (r *smbcReadCloser) Close() error {
	libsmbMu.Lock()
	defer libsmbMu.Unlock()
	if r.closed || r.s.closed {
		return nil
	}
	r.closed = true
	var cerr C.int
	rc := C.c_smbc_close(r.s.ctx, r.fd, &cerr)
	if rc < 0 {
		return smbcErrno(cerr)
	}
	return nil
}

func (s *smbLegacySession) OpenRead(ctx context.Context, share, relPath string) (io.ReadCloser, *Entry, error) {
	sh, err := s.effectiveShare(share)
	if err != nil {
		return nil, nil, err
	}
	cleanRel, err := CleanRelPath(relPath)
	if err != nil || cleanRel == "" {
		return nil, nil, errors.New("valid file path is required")
	}
	ent, err := s.Stat(ctx, sh, cleanRel)
	if err != nil {
		return nil, nil, err
	}
	cURL := C.CString(s.buildURL(sh, cleanRel))
	defer C.free(unsafe.Pointer(cURL))

	var cerr C.int
	libsmbMu.Lock()
	fd := C.c_smbc_open_read(s.ctx, cURL, &cerr)
	libsmbMu.Unlock()
	if fd < 0 {
		return nil, nil, smbcErrno(cerr)
	}
	return &smbcReadCloser{s: s, fd: fd}, ent, nil
}

func (s *smbLegacySession) WriteFile(ctx context.Context, share, relPath string, r io.Reader, modTime time.Time, onProgress func(written int64)) (int64, error) {
	sh, err := s.effectiveShare(share)
	if err != nil {
		return 0, err
	}
	cleanRel, err := CleanRelPath(relPath)
	if err != nil || cleanRel == "" {
		return 0, errors.New("target file path cannot be empty")
	}
	parent := path.Dir(cleanRel)
	if parent != "." && parent != "" {
		if err := s.MkdirAll(ctx, sh, parent); err != nil {
			return 0, err
		}
	}

	cURL := C.CString(s.buildURL(sh, cleanRel))
	defer C.free(unsafe.Pointer(cURL))

	var cerr C.int
	libsmbMu.Lock()
	fd := C.c_smbc_open_write(s.ctx, cURL, &cerr)
	libsmbMu.Unlock()
	if fd < 0 {
		return 0, smbcErrno(cerr)
	}

	buf := make([]byte, 256*1024) // 256 KiB chunk for smooth SMB1 lock sharing & cancellation
	var total int64
	var writeErr error
	for {
		if err := ctx.Err(); err != nil {
			writeErr = err
			break
		}
		nr, rerr := r.Read(buf)
		if nr > 0 {
			off := 0
			for off < nr {
				var werr C.int
				libsmbMu.Lock()
				nw := C.c_smbc_write(s.ctx, fd, unsafe.Pointer(&buf[off]), C.size_t(nr-off), &werr)
				libsmbMu.Unlock()
				if nw <= 0 {
					writeErr = smbcErrno(werr)
					break
				}
				off += int(nw)
				total += int64(nw)
				if onProgress != nil {
					onProgress(total)
				}
			}
			if writeErr != nil {
				break
			}
		}
		if rerr != nil {
			if rerr != io.EOF {
				writeErr = rerr
			}
			break
		}
	}

	var closeErrno C.int
	libsmbMu.Lock()
	closeRc := C.c_smbc_close(s.ctx, fd, &closeErrno)
	if writeErr == nil && closeRc == 0 && !modTime.IsZero() {
		C.c_smbc_utimes(s.ctx, cURL, C.time_t(modTime.Unix()))
	}
	libsmbMu.Unlock()

	if writeErr != nil {
		return total, writeErr
	}
	if closeRc < 0 {
		return total, smbcErrno(closeErrno)
	}
	return total, nil
}

func (s *smbLegacySession) Remove(ctx context.Context, share, relPath string, recursive bool) error {
	sh, err := s.effectiveShare(share)
	if err != nil {
		return err
	}
	cleanRel, err := CleanRelPath(relPath)
	if err != nil || cleanRel == "" {
		return errors.New("refusing to delete share root")
	}
	return s.removePath(ctx, sh, cleanRel, recursive)
}

func (s *smbLegacySession) removePath(ctx context.Context, share, cleanRel string, recursive bool) error {
	if err := ctx.Err(); err != nil {
		return err
	}
	ent, err := s.Stat(ctx, share, cleanRel)
	if err != nil {
		if errors.Is(err, syscall.ENOENT) {
			return nil
		}
		return err
	}
	cURL := C.CString(s.buildURL(share, cleanRel))
	defer C.free(unsafe.Pointer(cURL))

	if !ent.IsDir {
		var cerr C.int
		libsmbMu.Lock()
		rc := C.c_smbc_unlink(s.ctx, cURL, &cerr)
		libsmbMu.Unlock()
		if rc < 0 && syscall.Errno(cerr) != syscall.ENOENT {
			return smbcErrno(cerr)
		}
		return nil
	}

	if recursive {
		children, err := s.ListDir(ctx, share, cleanRel)
		if err != nil {
			return err
		}
		for _, child := range children {
			if err := s.removePath(ctx, share, child.Path, true); err != nil {
				return err
			}
		}
	}
	var cerr C.int
	libsmbMu.Lock()
	rc := C.c_smbc_rmdir(s.ctx, cURL, &cerr)
	libsmbMu.Unlock()
	if rc < 0 && syscall.Errno(cerr) != syscall.ENOENT {
		return smbcErrno(cerr)
	}
	return nil
}

func (s *smbLegacySession) Rename(_ context.Context, share, oldRelPath, newRelPath string) error {
	sh, err := s.effectiveShare(share)
	if err != nil {
		return err
	}
	oldClean, err1 := CleanRelPath(oldRelPath)
	newClean, err2 := CleanRelPath(newRelPath)
	if err1 != nil || err2 != nil || oldClean == "" || newClean == "" {
		return errors.New("cannot rename share root")
	}
	cOld := C.CString(s.buildURL(sh, oldClean))
	cNew := C.CString(s.buildURL(sh, newClean))
	defer C.free(unsafe.Pointer(cOld))
	defer C.free(unsafe.Pointer(cNew))

	var cerr C.int
	libsmbMu.Lock()
	rc := C.c_smbc_rename(s.ctx, cOld, cNew, &cerr)
	libsmbMu.Unlock()
	if rc < 0 {
		return smbcErrno(cerr)
	}
	return nil
}
