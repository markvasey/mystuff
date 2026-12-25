package server

import (
	"context"
	"embed"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"io/fs"
	"mime"
	"net/http"
	"os"
	"path"
	"path/filepath"
	"sort"
	"strconv"
	"strings"
	"sync"
	"time"

	"nasexplorer/internal/backup"
	"nasexplorer/internal/config"
	"nasexplorer/internal/nas"
)

//go:embed web/*
var embeddedWeb embed.FS

// Server exposes the embedded web UI and JSON REST API.
type Server struct {
	store  *config.Store
	opener nas.Opener
	pool   *sessionPool
	backup *backup.Engine
	mux    *http.ServeMux
	webFS  fs.FS
}

// New creates a new NASExplorer HTTP server.
func New(store *config.Store, opener nas.Opener) (*Server, error) {
	if opener == nil {
		opener = nas.Connect
	}
	sub, err := fs.Sub(embeddedWeb, "web")
	if err != nil {
		return nil, err
	}
	s := &Server{
		store:  store,
		opener: opener,
		pool:   newSessionPool(opener),
		backup: backup.NewEngine(store, opener),
		mux:    http.NewServeMux(),
		webFS:  sub,
	}
	s.registerRoutes()
	return s, nil
}

// Close releases any cached interactive NAS sessions.
func (s *Server) Close() {
	s.backup.Cancel()
	s.pool.CloseAll()
}

// Handler returns an http.Handler with case-insensitive API path normalization.
func (s *Server) Handler() http.Handler {
	return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if strings.HasPrefix(strings.ToLower(r.URL.Path), "/api/") {
			r2 := r.Clone(r.Context())
			r2.URL.Path = strings.ToLower(r.URL.Path)
			s.mux.ServeHTTP(w, r2)
			return
		}
		s.mux.ServeHTTP(w, r)
	})
}

func (s *Server) registerRoutes() {
	s.mux.HandleFunc("/api/health", s.handleHealth)
	s.mux.HandleFunc("/api/drives", s.handleDrives)
	s.mux.HandleFunc("/api/drives/delete", s.handleDriveDelete)
	s.mux.HandleFunc("/api/drives/status", s.handleDrivesStatus)
	s.mux.HandleFunc("/api/drives/test", s.handleDriveTest)

	s.mux.HandleFunc("/api/browse", s.handleBrowse)
	s.mux.HandleFunc("/api/browse/mkdir", s.handleMkdir)
	s.mux.HandleFunc("/api/browse/delete", s.handleDeleteEntry)
	s.mux.HandleFunc("/api/browse/rename", s.handleRenameEntry)
	s.mux.HandleFunc("/api/browse/download", s.handleDownload)
	s.mux.HandleFunc("/api/browse/upload", s.handleUpload)

	s.mux.HandleFunc("/api/local/dirs", s.handleLocalDirs)

	s.mux.HandleFunc("/api/jobs", s.handleJobs)
	s.mux.HandleFunc("/api/jobs/delete", s.handleJobDelete)
	s.mux.HandleFunc("/api/jobs/targets", s.handleJobTargets)
	s.mux.HandleFunc("/api/jobs/preview", s.handleJobPreview)
	s.mux.HandleFunc("/api/jobs/run", s.handleJobRun)
	s.mux.HandleFunc("/api/jobs/progress", s.handleJobProgress)
	s.mux.HandleFunc("/api/jobs/cancel", s.handleJobCancel)

	fileServer := http.FileServer(http.FS(s.webFS))
	s.mux.Handle("/", http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		w.Header().Set("Cache-Control", "no-store, max-age=0")
		fileServer.ServeHTTP(w, r)
	}))
}

func writeJSON(w http.ResponseWriter, status int, payload any) {
	w.Header().Set("Content-Type", "application/json; charset=utf-8")
	w.Header().Set("Cache-Control", "no-store")
	w.WriteHeader(status)
	_ = json.NewEncoder(w).Encode(payload)
}

func writeErr(w http.ResponseWriter, status int, err error) {
	msg := "unknown error"
	if err != nil {
		msg = err.Error()
	}
	writeJSON(w, status, map[string]any{"error": msg})
}

func decodeJSON(r *http.Request, dst any) error {
	defer r.Body.Close()
	dec := json.NewDecoder(io.LimitReader(r.Body, 2<<20))
	return dec.Decode(dst)
}

func (s *Server) handleHealth(w http.ResponseWriter, _ *http.Request) {
	writeJSON(w, http.StatusOK, map[string]any{"ok": true, "app": "NASExplorer"})
}

func (s *Server) handleDrives(w http.ResponseWriter, r *http.Request) {
	switch r.Method {
	case http.MethodGet:
		writeJSON(w, http.StatusOK, map[string]any{
			"drives": s.store.ListDrivesPublic(),
		})
	case http.MethodPost:
		var in config.DriveUpdateInput
		if err := decodeJSON(r, &in); err != nil {
			writeErr(w, http.StatusBadRequest, err)
			return
		}
		saved, err := s.store.UpsertDrive(in)
		if err != nil {
			writeErr(w, http.StatusBadRequest, err)
			return
		}
		s.pool.Invalidate(saved.ID)
		writeJSON(w, http.StatusOK, map[string]any{"drive": saved})
	default:
		writeErr(w, http.StatusMethodNotAllowed, errors.New("method not allowed"))
	}
}

func (s *Server) handleDriveDelete(w http.ResponseWriter, r *http.Request) {
	if r.Method != http.MethodPost {
		writeErr(w, http.StatusMethodNotAllowed, errors.New("method not allowed"))
		return
	}
	var req struct {
		ID string `json:"id"`
	}
	if err := decodeJSON(r, &req); err != nil {
		writeErr(w, http.StatusBadRequest, err)
		return
	}
	s.pool.Invalidate(req.ID)
	if err := s.store.DeleteDrive(req.ID); err != nil {
		writeErr(w, http.StatusNotFound, err)
		return
	}
	writeJSON(w, http.StatusOK, map[string]any{"deleted": req.ID})
}

func (s *Server) handleDrivesStatus(w http.ResponseWriter, r *http.Request) {
	if r.Method != http.MethodGet {
		writeErr(w, http.StatusMethodNotAllowed, errors.New("method not allowed"))
		return
	}
	onlyID := strings.TrimSpace(r.URL.Query().Get("id"))
	pubDrives := s.store.ListDrivesPublic()

	var targets []config.DriveConfig
	for _, pub := range pubDrives {
		if onlyID != "" && !strings.EqualFold(pub.ID, onlyID) {
			continue
		}
		if full, ok := s.store.GetDriveFull(pub.ID); ok {
			targets = append(targets, full)
		}
	}

	statuses := make([]nas.DriveStatus, len(targets))
	var wg sync.WaitGroup
	for i, drv := range targets {
		wg.Add(1)
		go func(idx int, d config.DriveConfig) {
			defer wg.Done()
			statuses[idx] = nas.ProbeDrive(r.Context(), s.opener, d)
		}(i, drv)
	}
	wg.Wait()

	writeJSON(w, http.StatusOK, map[string]any{"statuses": statuses})
}

func (s *Server) handleDriveTest(w http.ResponseWriter, r *http.Request) {
	if r.Method != http.MethodPost {
		writeErr(w, http.StatusMethodNotAllowed, errors.New("method not allowed"))
		return
	}
	var in config.DriveUpdateInput
	if err := decodeJSON(r, &in); err != nil {
		writeErr(w, http.StatusBadRequest, err)
		return
	}
	pwd := in.Password
	if pwd == "" && !in.ClearPassword && in.ID != "" {
		if existing, ok := s.store.GetDriveFull(in.ID); ok {
			pwd = existing.Password
		}
	}
	proto := strings.ToLower(strings.TrimSpace(in.Protocol))
	if proto == "" {
		proto = config.ProtocolSMB
	}
	cfg := config.DriveConfig{
		ID:           in.ID,
		Name:         in.Name,
		Host:         strings.TrimSpace(in.Host),
		Port:         in.Port,
		Protocol:     proto,
		Username:     strings.TrimSpace(in.Username),
		Domain:       strings.TrimSpace(in.Domain),
		Password:     pwd,
		DefaultShare: strings.Trim(strings.TrimSpace(in.DefaultShare), "/\\"),
	}
	st := nas.ProbeDrive(r.Context(), s.opener, cfg)
	writeJSON(w, http.StatusOK, st)
}

func (s *Server) getQueryParamCI(r *http.Request, key string) string {
	for k, vals := range r.URL.Query() {
		if strings.EqualFold(k, key) && len(vals) > 0 {
			return vals[0]
		}
	}
	return ""
}

func (s *Server) handleBrowse(w http.ResponseWriter, r *http.Request) {
	if r.Method != http.MethodGet {
		writeErr(w, http.StatusMethodNotAllowed, errors.New("method not allowed"))
		return
	}
	driveID := strings.TrimSpace(s.getQueryParamCI(r, "driveId"))
	share := strings.TrimSpace(s.getQueryParamCI(r, "share"))
	relPath := s.getQueryParamCI(r, "path")
	wantShares := s.getQueryParamCI(r, "includeShares") == "1"

	drv, ok := s.store.GetDriveFull(driveID)
	if !ok {
		writeErr(w, http.StatusNotFound, fmt.Errorf("drive %q not found", driveID))
		return
	}
	cleanRel, err := nas.CleanRelPath(relPath)
	if err != nil {
		writeErr(w, http.StatusBadRequest, err)
		return
	}

	ctx, cancel := context.WithTimeout(r.Context(), 12*time.Second)
	defer cancel()

	var shares []nas.ShareInfo
	var entries []nas.Entry
	var usage *nas.DiskUsage
	effectiveShare := share
	if effectiveShare == "" {
		effectiveShare = drv.DefaultShare
	}

	err = s.pool.Do(ctx, drv, func(sess nas.Session) error {
		if wantShares || effectiveShare == "" {
			if list, serr := sess.ListShares(ctx); serr == nil {
				shares = list
				if effectiveShare == "" && len(list) > 0 {
					effectiveShare = list[0].Name
				}
			} else if effectiveShare == "" {
				return serr
			}
		}
		var lerr error
		entries, lerr = sess.ListDir(ctx, effectiveShare, cleanRel)
		if lerr != nil {
			return lerr
		}
		if wantShares {
			usage, _ = sess.DiskUsage(ctx, effectiveShare)
		}
		return nil
	})
	if err != nil {
		writeErr(w, http.StatusBadGateway, err)
		return
	}
	if entries == nil {
		entries = []nas.Entry{}
	}
	writeJSON(w, http.StatusOK, map[string]any{
		"driveId": drv.ID,
		"share":   effectiveShare,
		"path":    cleanRel,
		"shares":  shares,
		"usage":   usage,
		"entries": entries,
	})
}

func (s *Server) handleMkdir(w http.ResponseWriter, r *http.Request) {
	if r.Method != http.MethodPost {
		writeErr(w, http.StatusMethodNotAllowed, errors.New("method not allowed"))
		return
	}
	var req struct {
		DriveID string `json:"driveId"`
		Share   string `json:"share"`
		Path    string `json:"path"`
	}
	if err := decodeJSON(r, &req); err != nil {
		writeErr(w, http.StatusBadRequest, err)
		return
	}
	drv, ok := s.store.GetDriveFull(req.DriveID)
	if !ok {
		writeErr(w, http.StatusNotFound, fmt.Errorf("drive %q not found", req.DriveID))
		return
	}
	cleanRel, err := nas.CleanRelPath(req.Path)
	if err != nil || cleanRel == "" {
		writeErr(w, http.StatusBadRequest, errors.New("valid folder path is required"))
		return
	}
	ctx, cancel := context.WithTimeout(r.Context(), 10*time.Second)
	defer cancel()

	if err := s.pool.Do(ctx, drv, func(sess nas.Session) error {
		return sess.MkdirAll(ctx, req.Share, cleanRel)
	}); err != nil {
		writeErr(w, http.StatusBadGateway, err)
		return
	}
	writeJSON(w, http.StatusOK, map[string]any{"created": cleanRel})
}

func (s *Server) handleDeleteEntry(w http.ResponseWriter, r *http.Request) {
	if r.Method != http.MethodPost {
		writeErr(w, http.StatusMethodNotAllowed, errors.New("method not allowed"))
		return
	}
	var req struct {
		DriveID   string `json:"driveId"`
		Share     string `json:"share"`
		Path      string `json:"path"`
		Recursive bool   `json:"recursive"`
	}
	if err := decodeJSON(r, &req); err != nil {
		writeErr(w, http.StatusBadRequest, err)
		return
	}
	drv, ok := s.store.GetDriveFull(req.DriveID)
	if !ok {
		writeErr(w, http.StatusNotFound, fmt.Errorf("drive %q not found", req.DriveID))
		return
	}
	cleanRel, err := nas.CleanRelPath(req.Path)
	if err != nil || cleanRel == "" {
		writeErr(w, http.StatusBadRequest, errors.New("valid target path is required"))
		return
	}
	ctx, cancel := context.WithTimeout(r.Context(), 30*time.Second)
	defer cancel()

	if err := s.pool.Do(ctx, drv, func(sess nas.Session) error {
		return sess.Remove(ctx, req.Share, cleanRel, req.Recursive)
	}); err != nil {
		writeErr(w, http.StatusBadGateway, err)
		return
	}
	writeJSON(w, http.StatusOK, map[string]any{"deleted": cleanRel})
}

func (s *Server) handleRenameEntry(w http.ResponseWriter, r *http.Request) {
	if r.Method != http.MethodPost {
		writeErr(w, http.StatusMethodNotAllowed, errors.New("method not allowed"))
		return
	}
	var req struct {
		DriveID string `json:"driveId"`
		Share   string `json:"share"`
		OldPath string `json:"oldPath"`
		NewPath string `json:"newPath"`
	}
	if err := decodeJSON(r, &req); err != nil {
		writeErr(w, http.StatusBadRequest, err)
		return
	}
	drv, ok := s.store.GetDriveFull(req.DriveID)
	if !ok {
		writeErr(w, http.StatusNotFound, fmt.Errorf("drive %q not found", req.DriveID))
		return
	}
	oldClean, err1 := nas.CleanRelPath(req.OldPath)
	newClean, err2 := nas.CleanRelPath(req.NewPath)
	if err1 != nil || err2 != nil || oldClean == "" || newClean == "" {
		writeErr(w, http.StatusBadRequest, errors.New("valid oldPath and newPath are required"))
		return
	}
	ctx, cancel := context.WithTimeout(r.Context(), 10*time.Second)
	defer cancel()

	if err := s.pool.Do(ctx, drv, func(sess nas.Session) error {
		return sess.Rename(ctx, req.Share, oldClean, newClean)
	}); err != nil {
		writeErr(w, http.StatusBadGateway, err)
		return
	}
	writeJSON(w, http.StatusOK, map[string]any{"renamed": newClean})
}

func (s *Server) handleDownload(w http.ResponseWriter, r *http.Request) {
	if r.Method != http.MethodGet {
		writeErr(w, http.StatusMethodNotAllowed, errors.New("method not allowed"))
		return
	}
	driveID := strings.TrimSpace(s.getQueryParamCI(r, "driveId"))
	share := strings.TrimSpace(s.getQueryParamCI(r, "share"))
	relPath := s.getQueryParamCI(r, "path")

	drv, ok := s.store.GetDriveFull(driveID)
	if !ok {
		writeErr(w, http.StatusNotFound, fmt.Errorf("drive %q not found", driveID))
		return
	}
	cleanRel, err := nas.CleanRelPath(relPath)
	if err != nil || cleanRel == "" {
		writeErr(w, http.StatusBadRequest, errors.New("valid file path is required"))
		return
	}

	// Use a dedicated session for downloads so large streaming downloads don't block directory browsing.
	sess, err := s.opener(r.Context(), drv)
	if err != nil {
		writeErr(w, http.StatusBadGateway, err)
		return
	}
	defer sess.Close()

	rc, ent, err := sess.OpenRead(r.Context(), share, cleanRel)
	if err != nil {
		writeErr(w, http.StatusBadGateway, err)
		return
	}
	defer rc.Close()

	fileName := path.Base(cleanRel)
	ctype := mime.TypeByExtension(path.Ext(fileName))
	if ctype == "" {
		ctype = "application/octet-stream"
	}
	w.Header().Set("Content-Type", ctype)
	w.Header().Set("Content-Disposition", fmt.Sprintf("attachment; filename=%q", fileName))
	if ent != nil && ent.Size > 0 {
		w.Header().Set("Content-Length", strconv.FormatInt(ent.Size, 10))
	}
	_, _ = io.Copy(w, rc)
}

func (s *Server) handleUpload(w http.ResponseWriter, r *http.Request) {
	if r.Method != http.MethodPost {
		writeErr(w, http.StatusMethodNotAllowed, errors.New("method not allowed"))
		return
	}
	driveID := strings.TrimSpace(s.getQueryParamCI(r, "driveId"))
	share := strings.TrimSpace(s.getQueryParamCI(r, "share"))
	dirRel := s.getQueryParamCI(r, "dir")

	drv, ok := s.store.GetDriveFull(driveID)
	if !ok {
		writeErr(w, http.StatusNotFound, fmt.Errorf("drive %q not found", driveID))
		return
	}
	cleanDir, err := nas.CleanRelPath(dirRel)
	if err != nil {
		writeErr(w, http.StatusBadRequest, err)
		return
	}

	mr, err := r.MultipartReader()
	if err != nil {
		writeErr(w, http.StatusBadRequest, fmt.Errorf("reading multipart upload: %w", err))
		return
	}

	sess, err := s.opener(r.Context(), drv)
	if err != nil {
		writeErr(w, http.StatusBadGateway, err)
		return
	}
	defer sess.Close()

	var uploaded []string
	var totalBytes int64
	for {
		part, perr := mr.NextPart()
		if perr == io.EOF {
			break
		}
		if perr != nil {
			writeErr(w, http.StatusBadRequest, perr)
			return
		}
		fname := filepath.Base(strings.TrimSpace(part.FileName()))
		if fname == "" || fname == "." || fname == "/" {
			_ = part.Close()
			continue
		}
		targetRel := fname
		if cleanDir != "" {
			targetRel = cleanDir + "/" + fname
		}
		n, werr := sess.WriteFile(r.Context(), share, targetRel, part, time.Now(), nil)
		_ = part.Close()
		if werr != nil {
			writeErr(w, http.StatusBadGateway, fmt.Errorf("uploading %s: %w", fname, werr))
			return
		}
		uploaded = append(uploaded, fname)
		totalBytes += n
	}
	writeJSON(w, http.StatusOK, map[string]any{
		"uploaded":   uploaded,
		"totalBytes": totalBytes,
	})
}

func (s *Server) handleLocalDirs(w http.ResponseWriter, r *http.Request) {
	if r.Method != http.MethodGet {
		writeErr(w, http.StatusMethodNotAllowed, errors.New("method not allowed"))
		return
	}
	home, _ := os.UserHomeDir()
	if home == "" {
		home = "/home/markvasey"
	}
	dir := strings.TrimSpace(s.getQueryParamCI(r, "path"))
	if dir == "" {
		dir = home
	}
	dir = filepath.Clean(dir)
	ents, err := os.ReadDir(dir)
	if err != nil {
		writeErr(w, http.StatusBadRequest, err)
		return
	}
	var dirs []string
	for _, e := range ents {
		if e.IsDir() {
			dirs = append(dirs, e.Name())
		}
	}
	sort.Slice(dirs, func(i, j int) bool {
		return strings.ToLower(dirs[i]) < strings.ToLower(dirs[j])
	})
	parent := filepath.Dir(dir)
	writeJSON(w, http.StatusOK, map[string]any{
		"path":   dir,
		"parent": parent,
		"home":   home,
		"dirs":   dirs,
	})
}

func (s *Server) handleJobs(w http.ResponseWriter, r *http.Request) {
	switch r.Method {
	case http.MethodGet:
		writeJSON(w, http.StatusOK, map[string]any{
			"jobs":     s.store.ListJobs(),
			"history":  s.store.ListHistory(),
			"progress": s.backup.GetProgress(),
		})
	case http.MethodPost:
		var job config.BackupJob
		if err := decodeJSON(r, &job); err != nil {
			writeErr(w, http.StatusBadRequest, err)
			return
		}
		saved, err := s.store.UpsertJob(job)
		if err != nil {
			writeErr(w, http.StatusBadRequest, err)
			return
		}
		writeJSON(w, http.StatusOK, map[string]any{"job": saved})
	default:
		writeErr(w, http.StatusMethodNotAllowed, errors.New("method not allowed"))
	}
}

func (s *Server) handleJobDelete(w http.ResponseWriter, r *http.Request) {
	if r.Method != http.MethodPost {
		writeErr(w, http.StatusMethodNotAllowed, errors.New("method not allowed"))
		return
	}
	var req struct {
		ID string `json:"id"`
	}
	if err := decodeJSON(r, &req); err != nil {
		writeErr(w, http.StatusBadRequest, err)
		return
	}
	if err := s.store.DeleteJob(req.ID); err != nil {
		writeErr(w, http.StatusNotFound, err)
		return
	}
	writeJSON(w, http.StatusOK, map[string]any{"deleted": req.ID})
}

func (s *Server) handleJobTargets(w http.ResponseWriter, r *http.Request) {
	if r.Method != http.MethodGet {
		writeErr(w, http.StatusMethodNotAllowed, errors.New("method not allowed"))
		return
	}
	jobID := strings.TrimSpace(s.getQueryParamCI(r, "id"))
	if jobID == "" {
		jobID = strings.TrimSpace(s.getQueryParamCI(r, "jobId"))
	}
	if jobID == "" {
		writeErr(w, http.StatusBadRequest, errors.New("job id is required"))
		return
	}
	if _, ok := s.store.GetJob(jobID); !ok {
		writeErr(w, http.StatusNotFound, fmt.Errorf("backup job %q not found", jobID))
		return
	}
	ctx, cancel := context.WithTimeout(r.Context(), 20*time.Second)
	defer cancel()

	targets, err := s.backup.ProbeJobTargets(ctx, jobID)
	if err != nil {
		writeErr(w, http.StatusBadRequest, err)
		return
	}
	writeJSON(w, http.StatusOK, map[string]any{
		"jobId":   jobID,
		"targets": targets,
	})
}

func (s *Server) handleJobPreview(w http.ResponseWriter, r *http.Request) {
	if r.Method != http.MethodPost {
		writeErr(w, http.StatusMethodNotAllowed, errors.New("method not allowed"))
		return
	}
	var req struct {
		ID string `json:"id"`
	}
	if err := decodeJSON(r, &req); err != nil {
		writeErr(w, http.StatusBadRequest, err)
		return
	}
	ctx, cancel := context.WithTimeout(r.Context(), 2*time.Minute)
	defer cancel()

	plan, err := s.backup.Preview(ctx, req.ID)
	if err != nil {
		writeErr(w, http.StatusBadGateway, err)
		return
	}
	writeJSON(w, http.StatusOK, plan)
}

func (s *Server) handleJobRun(w http.ResponseWriter, r *http.Request) {
	if r.Method != http.MethodPost {
		writeErr(w, http.StatusMethodNotAllowed, errors.New("method not allowed"))
		return
	}
	var req struct {
		ID string `json:"id"`
	}
	if err := decodeJSON(r, &req); err != nil {
		writeErr(w, http.StatusBadRequest, err)
		return
	}
	if err := s.backup.StartJob(req.ID); err != nil {
		writeErr(w, http.StatusConflict, err)
		return
	}
	writeJSON(w, http.StatusOK, s.backup.GetProgress())
}

func (s *Server) handleJobProgress(w http.ResponseWriter, r *http.Request) {
	if r.Method != http.MethodGet {
		writeErr(w, http.StatusMethodNotAllowed, errors.New("method not allowed"))
		return
	}
	writeJSON(w, http.StatusOK, s.backup.GetProgress())
}

func (s *Server) handleJobCancel(w http.ResponseWriter, r *http.Request) {
	if r.Method != http.MethodPost {
		writeErr(w, http.StatusMethodNotAllowed, errors.New("method not allowed"))
		return
	}
	cancelled := s.backup.Cancel()
	writeJSON(w, http.StatusOK, map[string]any{"cancelled": cancelled})
}
