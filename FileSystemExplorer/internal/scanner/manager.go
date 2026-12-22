package scanner

import (
	"context"
	"path/filepath"
	"sync"
	"time"
)

type mountJob struct {
	cancel   context.CancelFunc
	started  time.Time
	progress ScanProgress
	index    *TreeIndex
}

// Manager coordinates asynchronous scans and caches TreeIndex instances per mount point.
type Manager struct {
	mu   sync.RWMutex
	jobs map[string]*mountJob
}

// NewManager creates an empty scan manager.
func NewManager() *Manager {
	return &Manager{
		jobs: make(map[string]*mountJob),
	}
}

// Close cancels any in-flight scans.
func (m *Manager) Close() {
	m.mu.Lock()
	defer m.mu.Unlock()
	for _, j := range m.jobs {
		if j.cancel != nil {
			j.cancel()
		}
	}
}

// StartScan starts (or restarts if force=true) a background scan for mountPoint.
func (m *Manager) StartScan(mountPoint string, force bool) ScanProgress {
	mp := filepath.Clean(mountPoint)

	m.mu.Lock()
	existing, ok := m.jobs[mp]
	if ok {
		if existing.progress.Running && !force {
			snap := existing.progress
			snap.ElapsedMs = time.Since(existing.started).Milliseconds()
			m.mu.Unlock()
			return snap
		}
		if existing.index != nil && !force {
			snap := existing.progress
			m.mu.Unlock()
			return snap
		}
		if existing.cancel != nil {
			existing.cancel()
		}
	}

	ctx, cancel := context.WithCancel(context.Background())
	now := time.Now()
	job := &mountJob{
		cancel:  cancel,
		started: now,
		progress: ScanProgress{
			MountPoint: mp,
			Phase:      "scanning",
			Running:    true,
		},
	}
	if ok && existing.index != nil {
		// Keep previous index browsable until replacement finishes if desired, or clear
		job.index = existing.index
	}
	m.jobs[mp] = job
	snap := job.progress
	m.mu.Unlock()

	go m.runScan(ctx, mp, job)
	return snap
}

func (m *Manager) runScan(ctx context.Context, mp string, job *mountJob) {
	idx, err := ScanFilesystem(ctx, mp, func(files, dirs, bytes, denied int64) {
		m.mu.Lock()
		if m.jobs[mp] == job {
			job.progress.ScannedFiles = files
			job.progress.ScannedDirs = dirs
			job.progress.ScannedBytes = bytes
			job.progress.DeniedDirs = denied
			job.progress.ElapsedMs = time.Since(job.started).Milliseconds()
		}
		m.mu.Unlock()
	})

	m.mu.Lock()
	defer m.mu.Unlock()
	if m.jobs[mp] != job {
		return
	}
	job.cancel = nil
	if err != nil {
		job.progress.Running = false
		job.progress.Phase = "error"
		job.progress.Error = err.Error()
		job.progress.ElapsedMs = time.Since(job.started).Milliseconds()
		return
	}

	job.index = idx
	job.progress = ScanProgress{
		MountPoint:         mp,
		Phase:              "ready",
		Running:            false,
		ScannedFiles:       idx.Root.RecursiveFiles,
		ScannedDirs:        idx.Root.RecursiveDirs + 1,
		ScannedBytes:       idx.Root.RecursiveBytes,
		DeniedDirs:         idx.DeniedDirs,
		ImmediateRootFiles: idx.Root.ImmediateFiles,
		ImmediateRootBytes: idx.Root.ImmediateBytes,
		ElapsedMs:          idx.DurationMs,
		ScannedAt:          idx.ScannedAt,
	}
}

// GetStatus returns current ScanProgress (automatically kicking off an initial scan if idle).
func (m *Manager) GetStatus(mountPoint string, autoStart bool) (ScanProgress, *TreeIndex) {
	mp := filepath.Clean(mountPoint)
	m.mu.RLock()
	job, ok := m.jobs[mp]
	if ok {
		snap := job.progress
		if snap.Running {
			snap.ElapsedMs = time.Since(job.started).Milliseconds()
		}
		idx := job.index
		m.mu.RUnlock()
		return snap, idx
	}
	m.mu.RUnlock()

	if autoStart {
		snap := m.StartScan(mp, false)
		return snap, nil
	}
	return ScanProgress{MountPoint: mp, Phase: "idle"}, nil
}
