package server

import (
	"embed"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"io/fs"
	"net/http"
	"path/filepath"
	"strconv"
	"strings"

	"filesystemexplorer/internal/mounts"
	"filesystemexplorer/internal/scanner"
)

//go:embed web/*
var embeddedWeb embed.FS

// DiscoverFunc allows overriding mount discovery in tests.
type DiscoverFunc func() ([]mounts.DriveInfo, error)

// Server exposes the embedded web UI and JSON REST API for FileSystemExplorer.
type Server struct {
	discover DiscoverFunc
	manager  *scanner.Manager
	mux      *http.ServeMux
	webFS    fs.FS
}

// New creates a new FileSystemExplorer HTTP server.
func New(discover DiscoverFunc) (*Server, error) {
	if discover == nil {
		discover = mounts.Discover
	}
	sub, err := fs.Sub(embeddedWeb, "web")
	if err != nil {
		return nil, err
	}
	s := &Server{
		discover: discover,
		manager:  scanner.NewManager(),
		mux:      http.NewServeMux(),
		webFS:    sub,
	}
	s.registerRoutes()
	return s, nil
}

// Close cancels any active scans.
func (s *Server) Close() {
	s.manager.Close()
}

// Handler returns an http.Handler with case-insensitive /api/ URL routing.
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
	s.mux.HandleFunc("/api/scan/status", s.handleScanStatus)
	s.mux.HandleFunc("/api/scan/start", s.handleScanStart)
	s.mux.HandleFunc("/api/tree", s.handleTree)
	s.mux.HandleFunc("/api/hotspots", s.handleHotspots)
	s.mux.HandleFunc("/api/search", s.handleSearch)

	s.mux.Handle("/", http.FileServer(http.FS(s.webFS)))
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

func (s *Server) getQueryCI(r *http.Request, key string) string {
	for k, vals := range r.URL.Query() {
		if strings.EqualFold(k, key) && len(vals) > 0 {
			return vals[0]
		}
	}
	return ""
}

func (s *Server) matchDiscoveredDrive(mount string) (mounts.DriveInfo, error) {
	mount = strings.TrimSpace(mount)
	if mount == "" {
		mount = "/"
	}
	mount = filepath.Clean(mount)

	drives, err := s.discover()
	if err != nil {
		return mounts.DriveInfo{}, err
	}
	for _, d := range drives {
		cleanMP := filepath.Clean(d.MountPoint)
		if cleanMP == mount {
			d.MountPoint = cleanMP
			return d, nil
		}
	}
	return mounts.DriveInfo{}, fmt.Errorf("mount point %q is not a discovered drive", mount)
}

func (s *Server) resolveDrive(mount string) (mounts.DriveInfo, error) {
	d, err := s.matchDiscoveredDrive(mount)
	if err != nil {
		return mounts.DriveInfo{}, err
	}
	// Refresh live block free/used stats using the untainted discovered mount point
	if live, serr := mounts.StatMount(d.MountPoint, d.Device, d.FSType); serr == nil {
		return live, nil
	}
	return d, nil
}

func (s *Server) handleHealth(w http.ResponseWriter, _ *http.Request) {
	writeJSON(w, http.StatusOK, map[string]any{"ok": true, "app": "FileSystemExplorer"})
}

func (s *Server) handleDrives(w http.ResponseWriter, r *http.Request) {
	if r.Method != http.MethodGet {
		writeErr(w, http.StatusMethodNotAllowed, errors.New("method not allowed"))
		return
	}
	drives, err := s.discover()
	if err != nil {
		writeErr(w, http.StatusInternalServerError, err)
		return
	}
	writeJSON(w, http.StatusOK, map[string]any{"drives": drives})
}

func (s *Server) handleScanStatus(w http.ResponseWriter, r *http.Request) {
	if r.Method != http.MethodGet {
		writeErr(w, http.StatusMethodNotAllowed, errors.New("method not allowed"))
		return
	}
	drv, err := s.resolveDrive(s.getQueryCI(r, "mount"))
	if err != nil {
		writeErr(w, http.StatusBadRequest, err)
		return
	}
	prog, _ := s.manager.GetStatus(drv.MountPoint, true)
	writeJSON(w, http.StatusOK, map[string]any{
		"drive": drv,
		"scan":  prog,
	})
}

func (s *Server) handleScanStart(w http.ResponseWriter, r *http.Request) {
	if r.Method != http.MethodPost {
		writeErr(w, http.StatusMethodNotAllowed, errors.New("method not allowed"))
		return
	}
	defer r.Body.Close()
	var req struct {
		Mount string `json:"mount"`
	}
	_ = json.NewDecoder(io.LimitReader(r.Body, 64*1024)).Decode(&req)
	drv, err := s.resolveDrive(req.Mount)
	if err != nil {
		writeErr(w, http.StatusBadRequest, err)
		return
	}
	prog := s.manager.StartScan(drv.MountPoint, true)
	writeJSON(w, http.StatusOK, map[string]any{
		"drive": drv,
		"scan":  prog,
	})
}

func (s *Server) handleTree(w http.ResponseWriter, r *http.Request) {
	if r.Method != http.MethodGet {
		writeErr(w, http.StatusMethodNotAllowed, errors.New("method not allowed"))
		return
	}
	drv, err := s.matchDiscoveredDrive(s.getQueryCI(r, "mount"))
	if err != nil {
		writeErr(w, http.StatusBadRequest, err)
		return
	}

	target := strings.TrimSpace(s.getQueryCI(r, "path"))
	if target == "" {
		target = drv.MountPoint
	} else {
		target = filepath.Clean(target)
	}

	sortBy := strings.TrimSpace(s.getQueryCI(r, "sort"))
	if sortBy == "" {
		sortBy = scanner.SortRecSize
	}

	prog, idx := s.manager.GetStatus(drv.MountPoint, true)
	if idx == nil {
		writeJSON(w, http.StatusAccepted, map[string]any{
			"ready": false,
			"scan":  prog,
		})
		return
	}

	node, ok := idx.ByPath[target]
	if !ok {
		writeErr(w, http.StatusNotFound, fmt.Errorf("folder %q not found in scanned tree", target))
		return
	}

	parentCopy := *node
	parentCopy.Children = nil
	children := scanner.SortNodes(node.Children, sortBy)

	writeJSON(w, http.StatusOK, map[string]any{
		"ready":     true,
		"rootBytes": idx.Root.RecursiveBytes,
		"rootFiles": idx.Root.RecursiveFiles,
		"node":      parentCopy,
		"children":  children,
	})
}

func (s *Server) handleHotspots(w http.ResponseWriter, r *http.Request) {
	if r.Method != http.MethodGet {
		writeErr(w, http.StatusMethodNotAllowed, errors.New("method not allowed"))
		return
	}
	drv, err := s.matchDiscoveredDrive(s.getQueryCI(r, "mount"))
	if err != nil {
		writeErr(w, http.StatusBadRequest, err)
		return
	}
	sortBy := strings.TrimSpace(s.getQueryCI(r, "sort"))
	if sortBy == "" {
		sortBy = scanner.SortRecSize
	}
	limit, _ := strconv.Atoi(s.getQueryCI(r, "limit"))
	if limit <= 0 || limit > 100 {
		limit = 30
	}

	prog, idx := s.manager.GetStatus(drv.MountPoint, true)
	if idx == nil {
		writeJSON(w, http.StatusAccepted, map[string]any{"ready": false, "scan": prog})
		return
	}
	writeJSON(w, http.StatusOK, map[string]any{
		"ready":     true,
		"rootBytes": idx.Root.RecursiveBytes,
		"rootFiles": idx.Root.RecursiveFiles,
		"items":     idx.TopHotspots(sortBy, limit),
	})
}

func (s *Server) handleSearch(w http.ResponseWriter, r *http.Request) {
	if r.Method != http.MethodGet {
		writeErr(w, http.StatusMethodNotAllowed, errors.New("method not allowed"))
		return
	}
	drv, err := s.matchDiscoveredDrive(s.getQueryCI(r, "mount"))
	if err != nil {
		writeErr(w, http.StatusBadRequest, err)
		return
	}
	q := strings.ToLower(strings.TrimSpace(s.getQueryCI(r, "q")))
	sortBy := strings.TrimSpace(s.getQueryCI(r, "sort"))
	if sortBy == "" {
		sortBy = scanner.SortRecSize
	}
	limit, _ := strconv.Atoi(s.getQueryCI(r, "limit"))
	if limit <= 0 || limit > 100 {
		limit = 40
	}

	prog, idx := s.manager.GetStatus(drv.MountPoint, true)
	if idx == nil {
		writeJSON(w, http.StatusAccepted, map[string]any{"ready": false, "scan": prog})
		return
	}
	if q == "" {
		writeJSON(w, http.StatusOK, map[string]any{"ready": true, "items": []scanner.DirNode{}})
		return
	}

	var matched []*scanner.DirNode
	for _, n := range idx.ByPath {
		if n == idx.Root {
			continue
		}
		if strings.Contains(strings.ToLower(n.Name), q) || strings.Contains(strings.ToLower(n.Path), q) {
			matched = append(matched, n)
		}
	}
	sorted := scanner.SortNodes(matched, sortBy)
	if len(sorted) > limit {
		sorted = sorted[:limit]
	}
	writeJSON(w, http.StatusOK, map[string]any{
		"ready":     true,
		"rootBytes": idx.Root.RecursiveBytes,
		"rootFiles": idx.Root.RecursiveFiles,
		"items":     sorted,
	})
}
