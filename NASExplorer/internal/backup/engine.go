package backup

import (
	"context"
	"errors"
	"fmt"
	"io/fs"
	"os"
	"path"
	"path/filepath"
	"strings"
	"sync"
	"time"

	"nasexplorer/internal/config"
	"nasexplorer/internal/nas"
)

const maxPreviewItems = 250
const mtimeTolerance = 2 * time.Second

// PlanItem represents one new or modified file scheduled to be copied.
type PlanItem struct {
	RelPath string    `json:"relPath"`
	Action  string    `json:"action"` // "new" or "update"
	Size    int64     `json:"size"`
	ModTime time.Time `json:"modTime"`
}

// PlanResult summarizes a dry-run comparison between local source and NAS destination.
type PlanResult struct {
	JobID            string     `json:"jobId"`
	JobName          string     `json:"jobName"`
	SourceDir        string     `json:"sourceDir"`
	DriveName        string     `json:"driveName"`
	Share            string     `json:"share"`
	DestDir          string     `json:"destDir"`
	NewCount         int        `json:"newCount"`
	UpdateCount      int        `json:"updateCount"`
	UnchangedCount   int        `json:"unchangedCount"`
	TotalFilesToCopy int        `json:"totalFilesToCopy"`
	TotalBytesToCopy int64      `json:"totalBytesToCopy"`
	TotalSourceBytes int64      `json:"totalSourceBytes"`
	DurationMs       int64      `json:"durationMs"`
	Items            []PlanItem `json:"items"` // capped at maxPreviewItems for UI responsiveness
	ItemsTruncated   bool       `json:"itemsTruncated"`
}

// ProgressSnapshot describes the live or most recent backup execution state.
type ProgressSnapshot struct {
	Running          bool      `json:"running"`
	JobID            string    `json:"jobId,omitempty"`
	JobName          string    `json:"jobName,omitempty"`
	DriveID          string    `json:"driveId,omitempty"`
	DriveName        string    `json:"driveName,omitempty"`
	Phase            string    `json:"phase"` // "idle", "scanning", "copying", "completed", "cancelled", "error"
	CurrentFile      string    `json:"currentFile,omitempty"`
	FilesTotal       int       `json:"filesTotal"`
	FilesDone        int       `json:"filesDone"`
	FilesSkipped     int       `json:"filesSkipped"`
	ErrorCount       int       `json:"errorCount"`
	BytesTotal       int64     `json:"bytesTotal"`
	BytesDone        int64     `json:"bytesDone"`
	SpeedBytesPerSec float64   `json:"speedBytesPerSec"`
	StartedAt        time.Time `json:"startedAt,omitempty"`
	ElapsedSec       float64   `json:"elapsedSec"`
	Message          string    `json:"message,omitempty"`
	RecentErrors     []string  `json:"recentErrors,omitempty"`
}

// Engine coordinates dry-run planning and live incremental backups.
type Engine struct {
	store  *config.Store
	opener nas.Opener

	mu       sync.Mutex
	cancelFn context.CancelFunc
	progress ProgressSnapshot
}

// NewEngine creates a Backup Engine backed by store and opener (defaults to nas.Connect).
func NewEngine(store *config.Store, opener nas.Opener) *Engine {
	if opener == nil {
		opener = nas.Connect
	}
	return &Engine{
		store:    store,
		opener:   opener,
		progress: ProgressSnapshot{Phase: "idle"},
	}
}

// GetProgress returns a thread-safe snapshot of current or most recent job progress.
func (e *Engine) GetProgress() ProgressSnapshot {
	e.mu.Lock()
	defer e.mu.Unlock()
	snap := e.progress
	if snap.Running && !snap.StartedAt.IsZero() {
		snap.ElapsedSec = time.Since(snap.StartedAt).Seconds()
		if snap.ElapsedSec > 0.1 {
			snap.SpeedBytesPerSec = float64(snap.BytesDone) / snap.ElapsedSec
		}
	}
	if len(e.progress.RecentErrors) > 0 {
		snap.RecentErrors = append([]string(nil), e.progress.RecentErrors...)
	}
	return snap
}

// Cancel requests cancellation of the active backup job, if any.
func (e *Engine) Cancel() bool {
	e.mu.Lock()
	defer e.mu.Unlock()
	if e.cancelFn != nil && e.progress.Running {
		e.cancelFn()
		return true
	}
	return false
}

// Preview performs a read-only dry-run comparison between job.SourceDir and the NAS destination.
func (e *Engine) Preview(ctx context.Context, jobID string) (*PlanResult, error) {
	job, ok := e.store.GetJob(jobID)
	if !ok {
		return nil, fmt.Errorf("backup job %q not found", jobID)
	}
	drive, ok := e.store.GetDriveFull(job.DriveID)
	if !ok {
		return nil, fmt.Errorf("target drive %q not found", job.DriveID)
	}
	info, err := os.Stat(job.SourceDir)
	if err != nil {
		return nil, fmt.Errorf("local source folder %q not accessible: %w", job.SourceDir, err)
	}
	if !info.IsDir() {
		return nil, fmt.Errorf("local source %q is not a directory", job.SourceDir)
	}

	start := time.Now()
	sess, err := e.opener(ctx, drive)
	if err != nil {
		return nil, err
	}
	defer sess.Close()

	plan, _, err := computePlan(ctx, sess, job, drive)
	if err != nil {
		return nil, err
	}
	plan.DurationMs = time.Since(start).Milliseconds()
	return plan, nil
}

// StartJob launches an asynchronous incremental backup run for jobID.
func (e *Engine) StartJob(jobID string) error {
	job, ok := e.store.GetJob(jobID)
	if !ok {
		return fmt.Errorf("backup job %q not found", jobID)
	}
	drive, ok := e.store.GetDriveFull(job.DriveID)
	if !ok {
		return fmt.Errorf("target drive %q not found", job.DriveID)
	}
	info, err := os.Stat(job.SourceDir)
	if err != nil {
		return fmt.Errorf("local source folder %q not accessible: %w", job.SourceDir, err)
	}
	if !info.IsDir() {
		return fmt.Errorf("local source %q is not a directory", job.SourceDir)
	}

	e.mu.Lock()
	if e.progress.Running {
		runningName := e.progress.JobName
		e.mu.Unlock()
		return fmt.Errorf("another backup job (%s) is already running", runningName)
	}
	ctx, cancel := context.WithCancel(context.Background())
	e.cancelFn = cancel
	e.progress = ProgressSnapshot{
		Running:   true,
		JobID:     job.ID,
		JobName:   job.Name,
		DriveID:   drive.ID,
		DriveName: drive.Name,
		Phase:     "scanning",
		StartedAt: time.Now(),
		Message:   "Connecting and scanning for changed files...",
	}
	e.mu.Unlock()

	go e.runJob(ctx, job, drive)
	return nil
}

func (e *Engine) runJob(ctx context.Context, job config.BackupJob, drive config.DriveConfig) {
	started := time.Now()
	var finalStatus = "success"
	var finalMsg string

	finish := func(filesCopied, filesSkipped int, bytesCopied int64, errCount int) {
		finished := time.Now()
		e.mu.Lock()
		e.progress.Running = false
		e.progress.CurrentFile = ""
		e.progress.ElapsedSec = finished.Sub(started).Seconds()
		if e.progress.ElapsedSec > 0.05 {
			e.progress.SpeedBytesPerSec = float64(bytesCopied) / e.progress.ElapsedSec
		}
		switch finalStatus {
		case "cancelled":
			e.progress.Phase = "cancelled"
		case "error":
			e.progress.Phase = "error"
		default:
			e.progress.Phase = "completed"
		}
		e.progress.Message = finalMsg
		e.cancelFn = nil
		e.mu.Unlock()

		_ = e.store.RecordBackupRun(config.BackupRunRecord{
			ID:           fmt.Sprintf("run-%d", finished.UnixMilli()),
			JobID:        job.ID,
			JobName:      job.Name,
			DriveID:      drive.ID,
			DriveName:    drive.Name,
			StartedAt:    started,
			FinishedAt:   finished,
			Status:       finalStatus,
			FilesCopied:  filesCopied,
			FilesSkipped: filesSkipped,
			BytesCopied:  bytesCopied,
			ErrorCount:   errCount,
			Message:      finalMsg,
		})
	}

	sess, err := e.opener(ctx, drive)
	if err != nil {
		if errors.Is(ctx.Err(), context.Canceled) {
			finalStatus = "cancelled"
			finalMsg = "Backup cancelled during connection"
		} else {
			finalStatus = "error"
			finalMsg = fmt.Sprintf("Connection failed: %v", err)
			e.appendErr(finalMsg)
		}
		finish(0, 0, 0, 1)
		return
	}
	defer sess.Close()

	plan, allToCopy, err := computePlan(ctx, sess, job, drive)
	if err != nil {
		if errors.Is(ctx.Err(), context.Canceled) {
			finalStatus = "cancelled"
			finalMsg = "Backup cancelled during folder scan"
		} else {
			finalStatus = "error"
			finalMsg = fmt.Sprintf("Scan failed: %v", err)
			e.appendErr(finalMsg)
		}
		finish(0, 0, 0, 1)
		return
	}

	e.mu.Lock()
	e.progress.Phase = "copying"
	e.progress.FilesTotal = len(allToCopy)
	e.progress.FilesSkipped = plan.UnchangedCount
	e.progress.BytesTotal = plan.TotalBytesToCopy
	if len(allToCopy) == 0 {
		e.progress.Message = fmt.Sprintf("All %d files are already up to date.", plan.UnchangedCount)
	} else {
		e.progress.Message = fmt.Sprintf("Copying %d new/updated files...", len(allToCopy))
	}
	e.mu.Unlock()

	if len(allToCopy) == 0 {
		finalStatus = "success"
		finalMsg = fmt.Sprintf("Up to date (%d unchanged files)", plan.UnchangedCount)
		finish(0, plan.UnchangedCount, 0, 0)
		return
	}

	share := job.Share
	if share == "" {
		share = drive.DefaultShare
	}
	destRoot, _ := nas.CleanRelPath(job.DestDir)
	if destRoot != "" {
		if err := sess.MkdirAll(ctx, share, destRoot); err != nil {
			finalStatus = "error"
			finalMsg = fmt.Sprintf("Failed creating destination folder %q: %v", destRoot, err)
			e.appendErr(finalMsg)
			finish(0, plan.UnchangedCount, 0, 1)
			return
		}
	}

	createdDirs := map[string]bool{destRoot: true}
	var filesCopied int
	var bytesCopiedOverall int64
	var errCount int

	for _, item := range allToCopy {
		if err := ctx.Err(); err != nil {
			finalStatus = "cancelled"
			finalMsg = fmt.Sprintf("Cancelled after copying %d of %d files", filesCopied, len(allToCopy))
			finish(filesCopied, plan.UnchangedCount, bytesCopiedOverall, errCount)
			return
		}

		e.mu.Lock()
		e.progress.CurrentFile = item.RelPath
		e.mu.Unlock()

		localPath := filepath.Join(job.SourceDir, filepath.FromSlash(item.RelPath))
		remoteRel := item.RelPath
		if destRoot != "" {
			remoteRel = destRoot + "/" + item.RelPath
		}
		remoteDir := path.Dir(remoteRel)
		if remoteDir != "." && remoteDir != "" && !createdDirs[remoteDir] {
			if mkErr := sess.MkdirAll(ctx, share, remoteDir); mkErr == nil {
				createdDirs[remoteDir] = true
			}
		}

		lf, oerr := os.Open(localPath)
		if oerr != nil {
			errCount++
			e.appendErr(fmt.Sprintf("%s: %v", item.RelPath, oerr))
			continue
		}

		baseBytes := bytesCopiedOverall
		written, werr := sess.WriteFile(ctx, share, remoteRel, lf, item.ModTime, func(fileWritten int64) {
			e.mu.Lock()
			e.progress.BytesDone = baseBytes + fileWritten
			e.mu.Unlock()
		})
		_ = lf.Close()

		if werr != nil {
			if errors.Is(ctx.Err(), context.Canceled) || errors.Is(werr, context.Canceled) {
				finalStatus = "cancelled"
				finalMsg = fmt.Sprintf("Cancelled after copying %d of %d files", filesCopied, len(allToCopy))
				finish(filesCopied, plan.UnchangedCount, bytesCopiedOverall, errCount)
				return
			}
			errCount++
			e.appendErr(fmt.Sprintf("%s: %v", item.RelPath, werr))
			continue
		}

		bytesCopiedOverall += written
		filesCopied++
		e.mu.Lock()
		e.progress.FilesDone = filesCopied
		e.progress.BytesDone = bytesCopiedOverall
		e.mu.Unlock()
	}

	if errCount > 0 && filesCopied == 0 {
		finalStatus = "error"
		finalMsg = fmt.Sprintf("Failed with %d errors (0 files copied)", errCount)
	} else if errCount > 0 {
		finalStatus = "error"
		finalMsg = fmt.Sprintf("Copied %d files with %d errors (%d unchanged)", filesCopied, errCount, plan.UnchangedCount)
	} else {
		finalStatus = "success"
		finalMsg = fmt.Sprintf("Copied %d files (%s), %d unchanged", filesCopied, humanBytes(bytesCopiedOverall), plan.UnchangedCount)
	}
	finish(filesCopied, plan.UnchangedCount, bytesCopiedOverall, errCount)
}

func (e *Engine) appendErr(msg string) {
	e.mu.Lock()
	defer e.mu.Unlock()
	e.progress.ErrorCount++
	e.progress.RecentErrors = append(e.progress.RecentErrors, msg)
	if len(e.progress.RecentErrors) > 10 {
		e.progress.RecentErrors = e.progress.RecentErrors[len(e.progress.RecentErrors)-10:]
	}
}

type remoteMeta struct {
	size    int64
	modTime time.Time
}

func computePlan(ctx context.Context, sess nas.Session, job config.BackupJob, drive config.DriveConfig) (*PlanResult, []PlanItem, error) {
	share := job.Share
	if share == "" {
		share = drive.DefaultShare
	}
	destRoot, err := nas.CleanRelPath(job.DestDir)
	if err != nil {
		return nil, nil, err
	}

	// Build remote snapshot using batch ListDir calls across existing directories.
	remoteFiles := make(map[string]remoteMeta)
	_ = indexRemoteTree(ctx, sess, share, destRoot, "", remoteFiles)

	res := &PlanResult{
		JobID:     job.ID,
		JobName:   job.Name,
		SourceDir: job.SourceDir,
		DriveName: drive.Name,
		Share:     share,
		DestDir:   destRoot,
		Items:     []PlanItem{},
	}
	var allToCopy []PlanItem

	walkErr := filepath.WalkDir(job.SourceDir, func(fullPath string, d fs.DirEntry, walkErr error) error {
		if err := ctx.Err(); err != nil {
			return err
		}
		if walkErr != nil {
			// Skip unreadable transient files rather than aborting entire scan
			return nil
		}
		if fullPath == job.SourceDir {
			return nil
		}
		relOS, rerr := filepath.Rel(job.SourceDir, fullPath)
		if rerr != nil {
			return nil
		}
		relSlash := filepath.ToSlash(relOS)

		if shouldExclude(relSlash, d.Name(), job.Excludes) {
			if d.IsDir() {
				return fs.SkipDir
			}
			return nil
		}

		// Skip symlinks and special device/socket files
		if d.Type()&os.ModeSymlink != 0 {
			return nil
		}
		if d.IsDir() {
			return nil
		}
		if !d.Type().IsRegular() {
			return nil
		}

		fi, ierr := d.Info()
		if ierr != nil {
			return nil
		}
		size := fi.Size()
		mtime := fi.ModTime()
		res.TotalSourceBytes += size

		rem, exists := remoteFiles[relSlash]
		var action string
		if !exists {
			action = "new"
			res.NewCount++
		} else if size != rem.size || (!rem.modTime.IsZero() && mtime.Sub(rem.modTime) > mtimeTolerance) {
			action = "update"
			res.UpdateCount++
		} else {
			res.UnchangedCount++
			return nil
		}

		item := PlanItem{
			RelPath: relSlash,
			Action:  action,
			Size:    size,
			ModTime: mtime,
		}
		allToCopy = append(allToCopy, item)
		res.TotalBytesToCopy += size
		if len(res.Items) < maxPreviewItems {
			res.Items = append(res.Items, item)
		} else {
			res.ItemsTruncated = true
		}
		return nil
	})
	if walkErr != nil {
		return nil, nil, walkErr
	}
	res.TotalFilesToCopy = len(allToCopy)
	return res, allToCopy, nil
}

func indexRemoteTree(ctx context.Context, sess nas.Session, share, destRoot, subRel string, out map[string]remoteMeta) error {
	if err := ctx.Err(); err != nil {
		return err
	}
	queryPath := destRoot
	if subRel != "" {
		if destRoot != "" {
			queryPath = destRoot + "/" + subRel
		} else {
			queryPath = subRel
		}
	}
	entries, err := sess.ListDir(ctx, share, queryPath)
	if err != nil {
		// Destination folder likely does not exist yet
		return nil
	}
	for _, ent := range entries {
		childRel := ent.Name
		if subRel != "" {
			childRel = subRel + "/" + ent.Name
		}
		if ent.IsDir {
			if err := indexRemoteTree(ctx, sess, share, destRoot, childRel, out); err != nil {
				return err
			}
		} else {
			out[childRel] = remoteMeta{
				size:    ent.Size,
				modTime: ent.ModTime,
			}
		}
	}
	return nil
}

func shouldExclude(relSlash, baseName string, patterns []string) bool {
	for _, pat := range patterns {
		pat = strings.TrimSpace(pat)
		if pat == "" {
			continue
		}
		if matched, _ := path.Match(pat, baseName); matched {
			return true
		}
		if matched, _ := path.Match(pat, relSlash); matched {
			return true
		}
	}
	return false
}

func humanBytes(b int64) string {
	const unit = 1024
	if b < unit {
		return fmt.Sprintf("%d B", b)
	}
	div, exp := int64(unit), 0
	for n := b / unit; n >= unit; n /= unit {
		div *= unit
		exp++
	}
	return fmt.Sprintf("%.1f %cB", float64(b)/float64(div), "KMGTPE"[exp])
}
