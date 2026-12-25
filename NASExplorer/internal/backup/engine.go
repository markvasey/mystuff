package backup

import (
	"context"
	"errors"
	"fmt"
	"io/fs"
	"os"
	"path"
	"path/filepath"
	"sort"
	"strings"
	"sync"
	"time"

	"nasexplorer/internal/config"
	"nasexplorer/internal/nas"
)

const maxPreviewItems = 200
const mtimeTolerance = 2 * time.Second

// PlanItem represents one file scheduled to be copied ("new" / "update") or removed ("delete" in mirror mode).
type PlanItem struct {
	RelPath string    `json:"relPath"`
	Action  string    `json:"action"` // "new", "update", or "delete"
	Size    int64     `json:"size"`
	ModTime time.Time `json:"modTime"`
}

// TargetDriveStatus reports whether a job's destination folder already exists on a configured NAS drive.
type TargetDriveStatus struct {
	DriveID   string `json:"driveId"`
	DriveName string `json:"driveName"`
	Share     string `json:"share"`
	DestDir   string `json:"destDir"`
	Online    bool   `json:"online"`
	Exists    bool   `json:"exists"`
	Error     string `json:"error,omitempty"`
}

// DrivePlanResult summarizes the dry-run comparison for one target NAS drive.
type DrivePlanResult struct {
	DriveID            string     `json:"driveId"`
	DriveName          string     `json:"driveName"`
	Share              string     `json:"share"`
	DestDir            string     `json:"destDir"`
	DestExists         bool       `json:"destExists"`
	NewCount           int        `json:"newCount"`
	UpdateCount        int        `json:"updateCount"`
	DeleteCount        int        `json:"deleteCount"`
	DeleteDirCount     int        `json:"deleteDirCount"`
	NewDirCount        int        `json:"newDirCount"`
	UnchangedCount     int        `json:"unchangedCount"`
	TotalFilesToCopy   int        `json:"totalFilesToCopy"`
	TotalBytesToCopy   int64      `json:"totalBytesToCopy"`
	TotalBytesToDelete int64      `json:"totalBytesToDelete"`
	TotalActions       int        `json:"totalActions"`
	Items              []PlanItem `json:"items"`
	ItemsTruncated     bool       `json:"itemsTruncated"`
	Error              string     `json:"error,omitempty"`
}

// PlanResult summarizes a dry-run comparison across all selected target NAS drives.
type PlanResult struct {
	JobID              string            `json:"jobId"`
	JobName            string            `json:"jobName"`
	Mode               string            `json:"mode"` // "additive" or "mirror"
	SourceDir          string            `json:"sourceDir"`
	DriveName          string            `json:"driveName"`
	Share              string            `json:"share"`
	DestDir            string            `json:"destDir"`
	Drives             []DrivePlanResult `json:"drives"`
	NewCount           int               `json:"newCount"`
	UpdateCount        int               `json:"updateCount"`
	DeleteCount        int               `json:"deleteCount"`
	DeleteDirCount     int               `json:"deleteDirCount"`
	NewDirCount        int               `json:"newDirCount"`
	UnchangedCount     int               `json:"unchangedCount"`
	TotalFilesToCopy   int               `json:"totalFilesToCopy"`
	TotalBytesToCopy   int64             `json:"totalBytesToCopy"`
	TotalBytesToDelete int64             `json:"totalBytesToDelete"`
	TotalActions       int               `json:"totalActions"`
	TotalSourceFiles   int               `json:"totalSourceFiles"`
	TotalSourceBytes   int64             `json:"totalSourceBytes"`
	DurationMs         int64             `json:"durationMs"`
	Items              []PlanItem        `json:"items"` // combined/first-drive sample for convenience
	ItemsTruncated     bool              `json:"itemsTruncated"`
}

// DriveProgress tracks per-drive status within a multi-drive backup run.
type DriveProgress struct {
	DriveID      string `json:"driveId"`
	DriveName    string `json:"driveName"`
	Share        string `json:"share"`
	Phase        string `json:"phase"` // "pending", "scanning", "deleting", "copying", "completed", "cancelled", "error"
	FilesTotal   int    `json:"filesTotal"`
	FilesDone    int    `json:"filesDone"`
	DeleteTotal  int    `json:"deleteTotal"`
	FilesDeleted int    `json:"filesDeleted"`
	FilesSkipped int    `json:"filesSkipped"`
	BytesTotal   int64  `json:"bytesTotal"`
	BytesDone    int64  `json:"bytesDone"`
	ErrorCount   int    `json:"errorCount"`
	Message      string `json:"message,omitempty"`
}

// ProgressSnapshot describes the live or most recent backup execution state.
type ProgressSnapshot struct {
	Running          bool            `json:"running"`
	JobID            string          `json:"jobId,omitempty"`
	JobName          string          `json:"jobName,omitempty"`
	Mode             string          `json:"mode,omitempty"` // "additive" or "mirror"
	DriveID          string          `json:"driveId,omitempty"`
	DriveName        string          `json:"driveName,omitempty"`
	Phase            string          `json:"phase"` // "idle", "scanning", "deleting", "copying", "completed", "cancelled", "error"
	CurrentFile      string          `json:"currentFile,omitempty"`
	FilesTotal       int             `json:"filesTotal"`
	FilesDone        int             `json:"filesDone"`
	DeleteTotal      int             `json:"deleteTotal"`
	FilesDeleted     int             `json:"filesDeleted"`
	FilesSkipped     int             `json:"filesSkipped"`
	ErrorCount       int             `json:"errorCount"`
	BytesTotal       int64           `json:"bytesTotal"`
	BytesDone        int64           `json:"bytesDone"`
	SpeedBytesPerSec float64         `json:"speedBytesPerSec"`
	StartedAt        time.Time       `json:"startedAt,omitempty"`
	ElapsedSec       float64         `json:"elapsedSec"`
	Message          string          `json:"message,omitempty"`
	Drives           []DriveProgress `json:"drives,omitempty"`
	RecentErrors     []string        `json:"recentErrors,omitempty"`
}

// Engine coordinates dry-run planning and live additive/mirror multi-drive backups.
type Engine struct {
	store             *config.Store
	opener            nas.Opener
	reconnectBackoffs []time.Duration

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
	if len(e.progress.Drives) > 0 {
		snap.Drives = append([]DriveProgress(nil), e.progress.Drives...)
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

func (e *Engine) resolveJobDrives(job config.BackupJob) ([]config.DriveConfig, error) {
	ids := job.TargetDriveIDs()
	if len(ids) == 0 {
		return nil, errors.New("no target drives selected for this backup profile")
	}
	var drives []config.DriveConfig
	for _, id := range ids {
		d, ok := e.store.GetDriveFull(id)
		if !ok {
			return nil, fmt.Errorf("target drive %q not found", id)
		}
		drives = append(drives, d)
	}
	return drives, nil
}

func effectiveJobShare(job config.BackupJob, drive config.DriveConfig) string {
	sh := strings.Trim(strings.TrimSpace(job.Share), "/\\")
	if sh == "" {
		return strings.Trim(strings.TrimSpace(drive.DefaultShare), "/\\")
	}
	// Transparently map "Public" -> "Data/Public" on Seagate SFTP if DefaultShare is Data/Public
	if drive.Protocol == config.ProtocolSFTP && strings.EqualFold(sh, "Public") &&
		strings.EqualFold(strings.Trim(drive.DefaultShare, "/\\"), "Data/Public") {
		return "Data/Public"
	}
	return sh
}

// ProbeJobTargets checks all configured NAS drives in parallel to report whether job.DestDir exists on each drive.
func (e *Engine) ProbeJobTargets(ctx context.Context, jobID string) ([]TargetDriveStatus, error) {
	job, ok := e.store.GetJob(jobID)
	if !ok {
		return nil, fmt.Errorf("backup job %q not found", jobID)
	}
	destRoot, err := nas.CleanRelPath(job.DestDir)
	if err != nil {
		return nil, err
	}

	pubDrives := e.store.ListDrivesPublic()
	fullDrives := make([]config.DriveConfig, 0, len(pubDrives))
	for _, pub := range pubDrives {
		if full, ok := e.store.GetDriveFull(pub.ID); ok {
			fullDrives = append(fullDrives, full)
		}
	}

	results := make([]TargetDriveStatus, len(fullDrives))
	var wg sync.WaitGroup
	for i, drv := range fullDrives {
		wg.Add(1)
		go func(idx int, d config.DriveConfig) {
			defer wg.Done()
			sh := effectiveJobShare(job, d)
			st := TargetDriveStatus{
				DriveID:   d.ID,
				DriveName: d.Name,
				Share:     sh,
				DestDir:   destRoot,
			}
			dctx, cancel := context.WithTimeout(ctx, 8*time.Second)
			defer cancel()

			sess, oerr := e.opener(dctx, d)
			if oerr != nil {
				st.Error = oerr.Error()
				results[idx] = st
				return
			}
			defer sess.Close()
			st.Online = true

			if destRoot == "" {
				st.Exists = true
				results[idx] = st
				return
			}
			if ent, serr := sess.Stat(dctx, sh, destRoot); serr == nil && ent != nil && ent.IsDir {
				st.Exists = true
			}
			results[idx] = st
		}(i, drv)
	}
	wg.Wait()
	return results, nil
}

// Preview performs a read-only dry-run comparison (additive or mirror) between job.SourceDir and all selected NAS drives in parallel.
func (e *Engine) Preview(ctx context.Context, jobID string) (*PlanResult, error) {
	job, ok := e.store.GetJob(jobID)
	if !ok {
		return nil, fmt.Errorf("backup job %q not found", jobID)
	}
	mode := job.EffectiveMode()
	isMirror := mode == config.JobModeMirror

	drives, err := e.resolveJobDrives(job)
	if err != nil {
		return nil, err
	}
	info, err := os.Stat(job.SourceDir)
	if err != nil {
		return nil, fmt.Errorf("local source folder %q not accessible: %w", job.SourceDir, err)
	}
	if !info.IsDir() {
		return nil, fmt.Errorf("local source %q is not a directory", job.SourceDir)
	}
	destRoot, err := nas.CleanRelPath(job.DestDir)
	if err != nil {
		return nil, err
	}
	if isMirror && destRoot == "" {
		return nil, errors.New("mirror destination path inside share cannot be empty (refusing to mirror onto share root)")
	}

	start := time.Now()
	localFiles, localDirs, totalSourceBytes, err := scanLocalTreeWithDirs(ctx, job.SourceDir, job.Excludes, nil)
	if err != nil {
		return nil, err
	}

	drivePlans := make([]DrivePlanResult, len(drives))
	var wg sync.WaitGroup
	for i, drv := range drives {
		wg.Add(1)
		go func(idx int, d config.DriveConfig) {
			defer wg.Done()
			sh := effectiveJobShare(job, d)
			dp := DrivePlanResult{
				DriveID:   d.ID,
				DriveName: d.Name,
				Share:     sh,
				DestDir:   destRoot,
				Items:     []PlanItem{},
			}
			sess, oerr := newResilientSession(ctx, e.opener, d, e.reconnectBackoffs, nil)
			if oerr != nil {
				dp.Error = oerr.Error()
				drivePlans[idx] = dp
				return
			}
			defer sess.Close()

			planned, derr := diffAgainstRemote(ctx, sess, sh, destRoot, isMirror, job.Excludes, localFiles, localDirs)
			if derr != nil {
				dp.Error = derr.Error()
				drivePlans[idx] = dp
				return
			}
			planned.plan.DriveID = d.ID
			planned.plan.DriveName = d.Name
			drivePlans[idx] = planned.plan
		}(i, drv)
	}
	wg.Wait()

	var driveNames []string
	res := &PlanResult{
		JobID:            job.ID,
		JobName:          job.Name,
		Mode:             mode,
		SourceDir:        job.SourceDir,
		DestDir:          destRoot,
		Drives:           drivePlans,
		TotalSourceFiles: len(localFiles),
		TotalSourceBytes: totalSourceBytes,
		Items:            []PlanItem{},
	}
	allErrored := true
	for _, dp := range drivePlans {
		driveNames = append(driveNames, dp.DriveName)
		if dp.Error == "" {
			allErrored = false
		}
		res.NewCount += dp.NewCount
		res.UpdateCount += dp.UpdateCount
		res.DeleteCount += dp.DeleteCount
		res.DeleteDirCount += dp.DeleteDirCount
		res.NewDirCount += dp.NewDirCount
		res.UnchangedCount += dp.UnchangedCount
		res.TotalFilesToCopy += dp.TotalFilesToCopy
		res.TotalBytesToCopy += dp.TotalBytesToCopy
		res.TotalBytesToDelete += dp.TotalBytesToDelete
		res.TotalActions += dp.TotalActions
		if len(res.Items) == 0 && len(dp.Items) > 0 {
			res.Items = dp.Items
			res.ItemsTruncated = dp.ItemsTruncated
		}
	}
	if allErrored && len(drivePlans) > 0 {
		return nil, fmt.Errorf("could not preview target drive(s): %s", drivePlans[0].Error)
	}
	res.DriveName = strings.Join(driveNames, ", ")
	if len(drivePlans) == 1 {
		res.Share = drivePlans[0].Share
	}
	res.DurationMs = time.Since(start).Milliseconds()
	return res, nil
}

// StartJob launches an asynchronous backup run (additive or mirror) across all selected drives for jobID.
func (e *Engine) StartJob(jobID string) error {
	job, ok := e.store.GetJob(jobID)
	if !ok {
		return fmt.Errorf("backup job %q not found", jobID)
	}
	mode := job.EffectiveMode()
	drives, err := e.resolveJobDrives(job)
	if err != nil {
		return err
	}
	info, err := os.Stat(job.SourceDir)
	if err != nil {
		return fmt.Errorf("local source folder %q not accessible: %w", job.SourceDir, err)
	}
	if !info.IsDir() {
		return fmt.Errorf("local source %q is not a directory", job.SourceDir)
	}
	destRoot, err := nas.CleanRelPath(job.DestDir)
	if err != nil {
		return err
	}
	if mode == config.JobModeMirror && destRoot == "" {
		return errors.New("mirror destination path inside share cannot be empty (refusing to mirror onto share root)")
	}

	e.mu.Lock()
	if e.progress.Running {
		runningName := e.progress.JobName
		e.mu.Unlock()
		return fmt.Errorf("another backup job (%s) is already running", runningName)
	}
	ctx, cancel := context.WithCancel(context.Background())
	e.cancelFn = cancel

	drvProg := make([]DriveProgress, len(drives))
	drvNames := make([]string, len(drives))
	for i, d := range drives {
		drvNames[i] = d.Name
		drvProg[i] = DriveProgress{
			DriveID:   d.ID,
			DriveName: d.Name,
			Share:     effectiveJobShare(job, d),
			Phase:     "pending",
		}
	}

	e.progress = ProgressSnapshot{
		Running:   true,
		JobID:     job.ID,
		JobName:   job.Name,
		Mode:      mode,
		DriveID:   drives[0].ID,
		DriveName: strings.Join(drvNames, ", "),
		Phase:     "scanning",
		StartedAt: time.Now(),
		Message:   "Scanning local source and target drives...",
		Drives:    drvProg,
	}
	e.mu.Unlock()

	go e.runJob(ctx, job, drives)
	return nil
}

type diffWorkResult struct {
	plan        DrivePlanResult
	toCopy      []PlanItem
	toDelete    []PlanItem
	staleDirs   []string
	missingDirs []string
}

type perDriveWork struct {
	drive        config.DriveConfig
	share        string
	destExists   bool
	items        []PlanItem
	toDelete     []PlanItem
	staleDirs    []string
	missingDirs  []string
	bytes        int64
	skip         int
	totalActions int
	err          error
}

func (e *Engine) runJob(ctx context.Context, job config.BackupJob, drives []config.DriveConfig) {
	started := time.Now()
	mode := job.EffectiveMode()
	isMirror := mode == config.JobModeMirror
	var finalStatus = "success"
	var finalMsg string

	drvNames := make([]string, len(drives))
	for i, d := range drives {
		drvNames[i] = d.Name
	}

	finish := func(filesCopied, filesDeleted, filesSkipped int, bytesCopied int64, errCount int) {
		finished := time.Now()
		e.mu.Lock()
		e.progress.Running = false
		e.progress.CurrentFile = ""
		e.progress.DriveName = strings.Join(drvNames, ", ")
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
			Mode:         mode,
			DriveID:      strings.Join(job.TargetDriveIDs(), ","),
			DriveName:    strings.Join(drvNames, ", "),
			StartedAt:    started,
			FinishedAt:   finished,
			Status:       finalStatus,
			FilesCopied:  filesCopied,
			FilesDeleted: filesDeleted,
			FilesSkipped: filesSkipped,
			BytesCopied:  bytesCopied,
			ErrorCount:   errCount,
			Message:      finalMsg,
		})
	}

	destRoot, err := nas.CleanRelPath(job.DestDir)
	if err != nil {
		finalStatus = "error"
		finalMsg = err.Error()
		e.appendErr(finalMsg)
		finish(0, 0, 0, 0, 1)
		return
	}
	if isMirror && destRoot == "" {
		finalStatus = "error"
		finalMsg = "mirror destination path inside share cannot be empty"
		e.appendErr(finalMsg)
		finish(0, 0, 0, 0, 1)
		return
	}

	// 1. Scan local source directory once (strictly read-only), reporting live scan counts.
	localFiles, localDirs, _, err := scanLocalTreeWithDirs(ctx, job.SourceDir, job.Excludes, func(count int, bytes int64) {
		e.mu.Lock()
		e.progress.Message = fmt.Sprintf("Scanning local source... %d files found (%s)", count, humanBytes(bytes))
		e.mu.Unlock()
	})
	if err != nil {
		if errors.Is(ctx.Err(), context.Canceled) {
			finalStatus = "cancelled"
			finalMsg = "Backup cancelled during local folder scan"
		} else {
			finalStatus = "error"
			finalMsg = fmt.Sprintf("Local scan failed: %v", err)
			e.appendErr(finalMsg)
		}
		finish(0, 0, 0, 0, 1)
		return
	}

	// 2. Compare against all selected target drives in parallel so total progress bar knows exact work upfront.
	e.mu.Lock()
	e.progress.Message = fmt.Sprintf("Scanned %d local files; comparing against %d NAS drive(s)...", len(localFiles), len(drives))
	e.mu.Unlock()

	works := make([]perDriveWork, len(drives))
	var wg sync.WaitGroup
	for i, drv := range drives {
		e.updateDrivePhase(i, "scanning", "Comparing remote files...")
		wg.Add(1)
		go func(idx int, d config.DriveConfig) {
			defer wg.Done()
			sh := effectiveJobShare(job, d)
			w := perDriveWork{drive: d, share: sh}
			sess, oerr := newResilientSession(ctx, e.opener, d, e.reconnectBackoffs, func(msg string) {
				e.updateDrivePhase(idx, "scanning", msg)
			})
			if oerr != nil {
				w.err = oerr
				works[idx] = w
				return
			}
			defer sess.Close()
			planned, derr := diffAgainstRemote(ctx, sess, sh, destRoot, isMirror, job.Excludes, localFiles, localDirs)
			if derr != nil {
				w.err = derr
				works[idx] = w
				return
			}
			w.destExists = planned.plan.DestExists
			w.items = planned.toCopy
			w.toDelete = planned.toDelete
			w.staleDirs = planned.staleDirs
			w.missingDirs = planned.missingDirs
			w.bytes = planned.plan.TotalBytesToCopy
			w.skip = planned.plan.UnchangedCount
			w.totalActions = planned.plan.TotalActions
			works[idx] = w
		}(i, drv)
	}
	wg.Wait()

	if errors.Is(ctx.Err(), context.Canceled) {
		finalStatus = "cancelled"
		finalMsg = "Backup cancelled during remote drive scan"
		finish(0, 0, 0, 0, 0)
		return
	}

	var totalFilesAll int
	var totalDeletesAll int
	var totalActionsAll int
	var totalBytesAll int64
	var totalSkippedAll int
	var errCount int

	for i, w := range works {
		if w.err != nil {
			errCount++
			msg := fmt.Sprintf("%s: %v", w.drive.Name, w.err)
			e.appendErr(msg)
			e.mu.Lock()
			e.progress.Drives[i].Phase = "error"
			e.progress.Drives[i].ErrorCount = 1
			e.progress.Drives[i].Message = w.err.Error()
			e.mu.Unlock()
			continue
		}
		totalFilesAll += len(w.items)
		totalDeletesAll += len(w.toDelete)
		totalActionsAll += w.totalActions
		totalBytesAll += w.bytes
		totalSkippedAll += w.skip
		e.mu.Lock()
		e.progress.Drives[i].FilesTotal = len(w.items)
		e.progress.Drives[i].DeleteTotal = len(w.toDelete)
		e.progress.Drives[i].FilesSkipped = w.skip
		e.progress.Drives[i].BytesTotal = w.bytes
		if w.totalActions == 0 {
			e.progress.Drives[i].Phase = "completed"
			e.progress.Drives[i].Message = fmt.Sprintf("Up to date (%d unchanged)", w.skip)
		} else {
			e.progress.Drives[i].Phase = "pending"
			if isMirror && len(w.toDelete) > 0 {
				e.progress.Drives[i].Message = fmt.Sprintf("%d to copy (%s), %d to delete", len(w.items), humanBytes(w.bytes), len(w.toDelete))
			} else {
				e.progress.Drives[i].Message = fmt.Sprintf("%d files queued (%s)", len(w.items), humanBytes(w.bytes))
			}
		}
		e.mu.Unlock()
	}

	e.mu.Lock()
	e.progress.FilesTotal = totalFilesAll
	e.progress.DeleteTotal = totalDeletesAll
	e.progress.FilesSkipped = totalSkippedAll
	e.progress.BytesTotal = totalBytesAll
	if isMirror && totalDeletesAll > 0 {
		e.progress.Phase = "deleting"
	} else {
		e.progress.Phase = "copying"
	}
	e.mu.Unlock()

	if totalActionsAll == 0 && errCount == 0 {
		finalStatus = "success"
		if isMirror {
			finalMsg = fmt.Sprintf("All %d drive(s) already mirrored & in sync (%d files checked per drive)", len(drives), len(localFiles))
		} else {
			finalMsg = fmt.Sprintf("All %d drive(s) already up to date (%d files checked per drive)", len(drives), len(localFiles))
		}
		finish(0, 0, totalSkippedAll, 0, 0)
		return
	}

	// 3. Execute drive-by-drive (in Mirror mode: deletes obsolete files/dirs first, then creates/updates files & dirs).
	var filesCopiedOverall int
	var filesDeletedOverall int
	var bytesCopiedOverall int64
	var perDriveSummary []string

	for i, w := range works {
		if w.err != nil {
			perDriveSummary = append(perDriveSummary, fmt.Sprintf("%s: offline/error", w.drive.Name))
			continue
		}
		if w.totalActions == 0 {
			perDriveSummary = append(perDriveSummary, fmt.Sprintf("%s: up to date", w.drive.Name))
			continue
		}
		if errors.Is(ctx.Err(), context.Canceled) {
			e.updateDrivePhase(i, "cancelled", "Cancelled")
			finalStatus = "cancelled"
			finalMsg = fmt.Sprintf("Cancelled after copying %d of %d files", filesCopiedOverall, totalFilesAll)
			finish(filesCopiedOverall, filesDeletedOverall, totalSkippedAll, bytesCopiedOverall, errCount)
			return
		}

		e.mu.Lock()
		e.progress.DriveID = w.drive.ID
		e.progress.DriveName = fmt.Sprintf("%s (%d/%d)", w.drive.Name, i+1, len(drives))
		e.mu.Unlock()

		sess, oerr := newResilientSession(ctx, e.opener, w.drive, e.reconnectBackoffs, func(msg string) {
			e.mu.Lock()
			e.progress.Message = msg
			if i >= 0 && i < len(e.progress.Drives) {
				e.progress.Drives[i].Message = msg
			}
			e.mu.Unlock()
		})
		if oerr != nil {
			errCount++
			e.appendErr(fmt.Sprintf("%s: %v", w.drive.Name, oerr))
			e.updateDrivePhase(i, "error", oerr.Error())
			perDriveSummary = append(perDriveSummary, fmt.Sprintf("%s: failed", w.drive.Name))
			continue
		}

		var driveFilesCopied int
		var driveFilesDeleted int
		var driveBytesCopied int64
		var driveErrs int
		var driveDisconnected bool

		// Step 3a (Mirror mode): Remove obsolete remote files and stale directories BEFORE copying new/updated files.
		if isMirror && w.destExists && (len(w.toDelete) > 0 || len(w.staleDirs) > 0) {
			e.mu.Lock()
			e.progress.Phase = "deleting"
			e.progress.Drives[i].Phase = "deleting"
			e.progress.Message = fmt.Sprintf("Removing %d obsolete item(s) from %s...", len(w.toDelete)+len(w.staleDirs), w.drive.Name)
			e.mu.Unlock()

			failedDirPrefixes := make(map[string]bool)
			for idx, delItem := range w.toDelete {
				if err := ctx.Err(); err != nil {
					_ = sess.Close()
					e.updateDrivePhase(i, "cancelled", "Cancelled")
					finalStatus = "cancelled"
					finalMsg = fmt.Sprintf("Cancelled after deleting %d of %d obsolete files", filesDeletedOverall, totalDeletesAll)
					finish(filesCopiedOverall, filesDeletedOverall, totalSkippedAll, bytesCopiedOverall, errCount)
					return
				}

				e.mu.Lock()
				e.progress.CurrentFile = fmt.Sprintf("[%s] Deleting %s", w.drive.Name, delItem.RelPath)
				e.mu.Unlock()

				remoteRel := delItem.RelPath
				if destRoot != "" {
					remoteRel = destRoot + "/" + delItem.RelPath
				}
				if rerr := sess.Remove(ctx, w.share, remoteRel, false); rerr != nil {
					if errors.Is(ctx.Err(), context.Canceled) || errors.Is(rerr, context.Canceled) {
						_ = sess.Close()
						e.updateDrivePhase(i, "cancelled", "Cancelled")
						finalStatus = "cancelled"
						finalMsg = fmt.Sprintf("Cancelled after deleting %d of %d obsolete files", filesDeletedOverall, totalDeletesAll)
						finish(filesCopiedOverall, filesDeletedOverall, totalSkippedAll, bytesCopiedOverall, errCount)
						return
					}
					errCount++
					driveErrs++
					if errors.Is(rerr, errDriveLost) {
						remaining := len(w.toDelete) - idx
						e.appendErr(fmt.Sprintf("[%s] drive unreachable (%v); stopped deleting with %d obsolete file(s) remaining — re-run to resume", w.drive.Name, rerr, remaining))
						driveDisconnected = true
						break
					}
					markAncestorDirs(failedDirPrefixes, path.Dir(delItem.RelPath))
					e.appendErr(fmt.Sprintf("[%s] delete %s: %v", w.drive.Name, delItem.RelPath, rerr))
					continue
				}

				filesDeletedOverall++
				driveFilesDeleted++
				e.mu.Lock()
				e.progress.FilesDeleted = filesDeletedOverall
				e.progress.Drives[i].FilesDeleted = driveFilesDeleted
				e.mu.Unlock()
			}

			// Remove obsolete directories deepest-first (using recursive=true to clear any NAS firmware metadata like .AppleDouble).
			if !driveDisconnected {
				for _, staleDir := range w.staleDirs {
					if err := ctx.Err(); err != nil {
						_ = sess.Close()
						e.updateDrivePhase(i, "cancelled", "Cancelled")
						finalStatus = "cancelled"
						finalMsg = "Cancelled during remote folder cleanup"
						finish(filesCopiedOverall, filesDeletedOverall, totalSkippedAll, bytesCopiedOverall, errCount)
						return
					}
					if failedDirPrefixes[staleDir] {
						continue
					}
					remoteDir := staleDir
					if destRoot != "" {
						remoteDir = destRoot + "/" + staleDir
					}
					if rerr := sess.Remove(ctx, w.share, remoteDir, true); rerr != nil {
						errCount++
						driveErrs++
						e.appendErr(fmt.Sprintf("[%s] rmdir %s: %v", w.drive.Name, staleDir, rerr))
						if errors.Is(rerr, errDriveLost) {
							driveDisconnected = true
							break
						}
					}
				}
			}
		}

		if driveDisconnected {
			_ = sess.Close()
			e.mu.Lock()
			e.progress.Drives[i].ErrorCount = driveErrs
			e.mu.Unlock()
			e.updateDrivePhase(i, "error", "Connection lost — re-run to resume")
			perDriveSummary = append(perDriveSummary, fmt.Sprintf("%s: disconnected (+%d / -%d)", w.drive.Name, driveFilesCopied, driveFilesDeleted))
			continue
		}

		// Step 3b: Ensure destination root directory exists (creates Public/MyBook/Data/DropboxMirror on first mirror run).
		if destRoot != "" {
			if mkErr := sess.MkdirAll(ctx, w.share, destRoot); mkErr != nil {
				_ = sess.Close()
				errCount++
				e.appendErr(fmt.Sprintf("%s: creating %s: %v", w.drive.Name, destRoot, mkErr))
				e.updateDrivePhase(i, "error", mkErr.Error())
				perDriveSummary = append(perDriveSummary, fmt.Sprintf("%s: mkdir failed", w.drive.Name))
				continue
			}
		}

		// Step 3c: Stream new & updated files from read-only local source.
		e.mu.Lock()
		e.progress.Phase = "copying"
		e.progress.Drives[i].Phase = "copying"
		e.progress.Message = fmt.Sprintf("Copying %d files to %s...", len(w.items), w.drive.Name)
		e.mu.Unlock()

		createdDirs := map[string]bool{destRoot: true}
		for idx, item := range w.items {
			if err := ctx.Err(); err != nil {
				_ = sess.Close()
				e.updateDrivePhase(i, "cancelled", "Cancelled")
				finalStatus = "cancelled"
				finalMsg = fmt.Sprintf("Cancelled after copying %d of %d files", filesCopiedOverall, totalFilesAll)
				finish(filesCopiedOverall, filesDeletedOverall, totalSkippedAll, bytesCopiedOverall, errCount)
				return
			}

			e.mu.Lock()
			e.progress.CurrentFile = fmt.Sprintf("[%s] %s", w.drive.Name, item.RelPath)
			e.mu.Unlock()

			localPath := filepath.Join(job.SourceDir, filepath.FromSlash(item.RelPath))
			remoteRel := item.RelPath
			if destRoot != "" {
				remoteRel = destRoot + "/" + item.RelPath
			}
			remoteDir := path.Dir(remoteRel)
			if remoteDir != "." && remoteDir != "" && !createdDirs[remoteDir] {
				if mkErr := sess.MkdirAll(ctx, w.share, remoteDir); mkErr == nil {
					markAncestorDirs(createdDirs, remoteDir)
				} else if errors.Is(mkErr, errDriveLost) {
					remaining := len(w.items) - idx
					errCount++
					driveErrs++
					e.appendErr(fmt.Sprintf("[%s] drive unreachable (%v); stopped with %d file(s) remaining — re-run to resume", w.drive.Name, mkErr, remaining))
					driveDisconnected = true
					break
				}
			}

			lf, lerr := os.Open(localPath)
			if lerr != nil {
				errCount++
				driveErrs++
				e.appendErr(fmt.Sprintf("[%s] %s: %v", w.drive.Name, item.RelPath, lerr))
				continue
			}

			baseOverall := bytesCopiedOverall
			baseDrive := driveBytesCopied
			written, werr := sess.WriteFile(ctx, w.share, remoteRel, lf, item.ModTime, func(fileWritten int64) {
				e.mu.Lock()
				e.progress.BytesDone = baseOverall + fileWritten
				e.progress.Drives[i].BytesDone = baseDrive + fileWritten
				e.mu.Unlock()
			})
			_ = lf.Close()

			if werr != nil {
				if errors.Is(ctx.Err(), context.Canceled) || errors.Is(werr, context.Canceled) {
					_ = sess.Close()
					e.updateDrivePhase(i, "cancelled", "Cancelled")
					finalStatus = "cancelled"
					finalMsg = fmt.Sprintf("Cancelled after copying %d of %d files", filesCopiedOverall, totalFilesAll)
					finish(filesCopiedOverall, filesDeletedOverall, totalSkippedAll, bytesCopiedOverall, errCount)
					return
				}
				errCount++
				driveErrs++
				if errors.Is(werr, errDriveLost) {
					remaining := len(w.items) - idx
					e.appendErr(fmt.Sprintf("[%s] drive unreachable (%v); stopped after %d copied with %d file(s) remaining — re-run to resume", w.drive.Name, werr, driveFilesCopied, remaining))
					driveDisconnected = true
					break
				}
				e.appendErr(fmt.Sprintf("[%s] %s: %v", w.drive.Name, item.RelPath, werr))
				continue
			}

			bytesCopiedOverall += written
			driveBytesCopied += written
			filesCopiedOverall++
			driveFilesCopied++

			e.mu.Lock()
			e.progress.FilesDone = filesCopiedOverall
			e.progress.BytesDone = bytesCopiedOverall
			e.progress.Drives[i].FilesDone = driveFilesCopied
			e.progress.Drives[i].BytesDone = driveBytesCopied
			e.progress.Drives[i].ErrorCount = driveErrs
			e.mu.Unlock()
		}

		// Step 3d (Mirror mode): Ensure any empty local directories also exist on the target mirror.
		if isMirror && !driveDisconnected && len(w.missingDirs) > 0 {
			for _, relDir := range w.missingDirs {
				if err := ctx.Err(); err != nil {
					break
				}
				remoteDir := relDir
				if destRoot != "" {
					remoteDir = destRoot + "/" + relDir
				}
				if !createdDirs[remoteDir] {
					if mkErr := sess.MkdirAll(ctx, w.share, remoteDir); mkErr == nil {
						markAncestorDirs(createdDirs, remoteDir)
					}
				}
			}
		}

		_ = sess.Close()

		if driveErrs > 0 {
			e.mu.Lock()
			e.progress.Drives[i].ErrorCount = driveErrs
			e.mu.Unlock()
			if isMirror {
				e.updateDrivePhase(i, "error", fmt.Sprintf("Copied %d, deleted %d (%d errors)", driveFilesCopied, driveFilesDeleted, driveErrs))
				perDriveSummary = append(perDriveSummary, fmt.Sprintf("%s: +%d / -%d (%d err)", w.drive.Name, driveFilesCopied, driveFilesDeleted, driveErrs))
			} else {
				e.updateDrivePhase(i, "error", fmt.Sprintf("Copied %d files (%d errors)", driveFilesCopied, driveErrs))
				perDriveSummary = append(perDriveSummary, fmt.Sprintf("%s: %d copied (%d err)", w.drive.Name, driveFilesCopied, driveErrs))
			}
		} else {
			if isMirror {
				e.updateDrivePhase(i, "completed", fmt.Sprintf("Copied %d (%s), deleted %d", driveFilesCopied, humanBytes(driveBytesCopied), driveFilesDeleted))
				perDriveSummary = append(perDriveSummary, fmt.Sprintf("%s: +%d / -%d", w.drive.Name, driveFilesCopied, driveFilesDeleted))
			} else {
				e.updateDrivePhase(i, "completed", fmt.Sprintf("Copied %d files (%s)", driveFilesCopied, humanBytes(driveBytesCopied)))
				perDriveSummary = append(perDriveSummary, fmt.Sprintf("%s: %d copied", w.drive.Name, driveFilesCopied))
			}
		}
	}

	if errCount > 0 {
		finalStatus = "error"
	} else {
		finalStatus = "success"
	}
	if isMirror {
		finalMsg = fmt.Sprintf("Total %d copied (%s), %d deleted — %s", filesCopiedOverall, humanBytes(bytesCopiedOverall), filesDeletedOverall, strings.Join(perDriveSummary, " · "))
	} else {
		finalMsg = fmt.Sprintf("Total %d copied (%s) — %s", filesCopiedOverall, humanBytes(bytesCopiedOverall), strings.Join(perDriveSummary, " · "))
	}
	finish(filesCopiedOverall, filesDeletedOverall, totalSkippedAll, bytesCopiedOverall, errCount)
}

func markAncestorDirs(m map[string]bool, relDir string) {
	cur := strings.Trim(relDir, "/")
	for cur != "" && cur != "." {
		m[cur] = true
		parent := path.Dir(cur)
		if parent == cur {
			break
		}
		cur = parent
	}
}

func (e *Engine) updateDrivePhase(idx int, phase, msg string) {
	e.mu.Lock()
	defer e.mu.Unlock()
	if idx >= 0 && idx < len(e.progress.Drives) {
		e.progress.Drives[idx].Phase = phase
		if msg != "" {
			e.progress.Drives[idx].Message = msg
		}
	}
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

type localFileEntry struct {
	relSlash string
	size     int64
	modTime  time.Time
}

type remoteMeta struct {
	size    int64
	modTime time.Time
}

func scanLocalTreeWithDirs(ctx context.Context, sourceDir string, excludes []string, onScanProgress func(count int, bytes int64)) ([]localFileEntry, map[string]bool, int64, error) {
	var files []localFileEntry
	dirs := make(map[string]bool)
	var totalBytes int64

	err := filepath.WalkDir(sourceDir, func(fullPath string, d fs.DirEntry, walkErr error) error {
		if err := ctx.Err(); err != nil {
			return err
		}
		if walkErr != nil {
			return nil
		}
		if fullPath == sourceDir {
			return nil
		}
		relOS, rerr := filepath.Rel(sourceDir, fullPath)
		if rerr != nil {
			return nil
		}
		relSlash := filepath.ToSlash(relOS)

		if isNASFirmwareEntry(d.Name()) || shouldExclude(relSlash, d.Name(), excludes) {
			if d.IsDir() {
				return fs.SkipDir
			}
			return nil
		}
		if d.Type()&os.ModeSymlink != 0 {
			return nil
		}
		if d.IsDir() {
			dirs[relSlash] = true
			return nil
		}
		if !d.Type().IsRegular() {
			return nil
		}
		fi, ierr := d.Info()
		if ierr != nil {
			return nil
		}
		files = append(files, localFileEntry{
			relSlash: relSlash,
			size:     fi.Size(),
			modTime:  fi.ModTime(),
		})
		totalBytes += fi.Size()
		if onScanProgress != nil && len(files)%400 == 0 {
			onScanProgress(len(files), totalBytes)
		}
		return nil
	})
	return files, dirs, totalBytes, err
}

func absDuration(d time.Duration) time.Duration {
	if d < 0 {
		return -d
	}
	return d
}

func diffAgainstRemote(
	ctx context.Context,
	sess nas.Session,
	share, destRoot string,
	isMirror bool,
	excludes []string,
	localFiles []localFileEntry,
	localDirs map[string]bool,
) (diffWorkResult, error) {
	remoteFiles := make(map[string]remoteMeta)
	remoteDirs := make(map[string]bool)
	destExists, err := indexRemoteTreeFull(ctx, sess, share, destRoot, isMirror, excludes, remoteFiles, remoteDirs)
	if err != nil {
		return diffWorkResult{}, err
	}

	// Safety guard: never wipe an existing populated remote mirror if the local source scanned as 0 files.
	if isMirror && len(localFiles) == 0 && (len(remoteFiles) > 0 || len(remoteDirs) > 0) {
		return diffWorkResult{}, fmt.Errorf("safety stop: local source folder contains 0 files while remote mirror has %d file(s); aborting to prevent accidental wipe", len(remoteFiles))
	}

	res := DrivePlanResult{
		Share:      share,
		DestDir:    destRoot,
		DestExists: destExists,
		Items:      []PlanItem{},
	}

	var toCopy []PlanItem
	localSet := make(map[string]bool, len(localFiles))
	coveredDirs := make(map[string]bool)

	for _, lf := range localFiles {
		localSet[lf.relSlash] = true
		rem, exists := remoteFiles[lf.relSlash]
		var action string
		if !exists {
			action = "new"
			res.NewCount++
		} else {
			var modChanged bool
			if !rem.modTime.IsZero() {
				if isMirror {
					modChanged = absDuration(lf.modTime.Sub(rem.modTime)) > mtimeTolerance
				} else {
					modChanged = lf.modTime.Sub(rem.modTime) > mtimeTolerance
				}
			}
			if lf.size != rem.size || modChanged {
				action = "update"
				res.UpdateCount++
			} else {
				res.UnchangedCount++
				continue
			}
		}

		item := PlanItem{
			RelPath: lf.relSlash,
			Action:  action,
			Size:    lf.size,
			ModTime: lf.modTime,
		}
		toCopy = append(toCopy, item)
		res.TotalBytesToCopy += lf.size
		if d := path.Dir(lf.relSlash); d != "." && d != "" {
			markAncestorDirs(coveredDirs, d)
		}
	}

	var toDelete []PlanItem
	var staleDirs []string
	var missingDirs []string

	if isMirror {
		var delPaths []string
		for remRel := range remoteFiles {
			if !localSet[remRel] {
				delPaths = append(delPaths, remRel)
			}
		}
		sort.Strings(delPaths)
		for _, remRel := range delPaths {
			rem := remoteFiles[remRel]
			toDelete = append(toDelete, PlanItem{
				RelPath: remRel,
				Action:  "delete",
				Size:    rem.size,
				ModTime: rem.modTime,
			})
			res.DeleteCount++
			res.TotalBytesToDelete += rem.size
		}

		for remDir := range remoteDirs {
			if !localDirs[remDir] {
				staleDirs = append(staleDirs, remDir)
			}
		}
		// Sort stale directories deepest-first so nested children are removed before parents.
		sort.Slice(staleDirs, func(i, j int) bool {
			di := strings.Count(staleDirs[i], "/")
			dj := strings.Count(staleDirs[j], "/")
			if di != dj {
				return di > dj
			}
			return staleDirs[i] > staleDirs[j]
		})
		res.DeleteDirCount = len(staleDirs)

		for locDir := range localDirs {
			if !remoteDirs[locDir] {
				missingDirs = append(missingDirs, locDir)
				if !coveredDirs[locDir] {
					res.NewDirCount++
				}
			}
		}
		sort.Strings(missingDirs)
	}

	// Put delete items first in the preview sample so planned deletions are never hidden by truncation.
	for _, it := range toDelete {
		if len(res.Items) < maxPreviewItems {
			res.Items = append(res.Items, it)
		} else {
			res.ItemsTruncated = true
		}
	}
	for _, it := range toCopy {
		if len(res.Items) < maxPreviewItems {
			res.Items = append(res.Items, it)
		} else {
			res.ItemsTruncated = true
		}
	}

	res.TotalFilesToCopy = len(toCopy)
	res.TotalActions = res.TotalFilesToCopy + res.DeleteCount + res.DeleteDirCount + res.NewDirCount
	if isMirror && !destExists && res.TotalActions == 0 {
		// Even if local source is empty, creating the mirror folder itself is 1 action.
		res.TotalActions = 1
	}

	return diffWorkResult{
		plan:        res,
		toCopy:      toCopy,
		toDelete:    toDelete,
		staleDirs:   staleDirs,
		missingDirs: missingDirs,
	}, nil
}

func indexRemoteTreeFull(
	ctx context.Context,
	sess nas.Session,
	share, destRoot string,
	isMirror bool,
	excludes []string,
	outFiles map[string]remoteMeta,
	outDirs map[string]bool,
) (bool, error) {
	if err := ctx.Err(); err != nil {
		return false, err
	}
	if destRoot != "" {
		ent, err := sess.Stat(ctx, share, destRoot)
		if err != nil {
			// Verify the share root itself is reachable so share/auth errors aren't mistaken for a missing folder.
			if _, rootErr := sess.ListDir(ctx, share, ""); rootErr != nil {
				return false, rootErr
			}
			return false, nil
		}
		if !ent.IsDir {
			return false, fmt.Errorf("remote destination %q exists as a file, not a directory", destRoot)
		}
	}
	if err := walkRemoteTree(ctx, sess, share, destRoot, "", isMirror, excludes, outFiles, outDirs); err != nil {
		return true, err
	}
	return true, nil
}

func walkRemoteTree(
	ctx context.Context,
	sess nas.Session,
	share, destRoot, subRel string,
	isMirror bool,
	excludes []string,
	outFiles map[string]remoteMeta,
	outDirs map[string]bool,
) error {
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
		if isMirror {
			return err
		}
		return nil
	}
	for _, ent := range entries {
		if isNASFirmwareEntry(ent.Name) {
			continue
		}
		childRel := ent.Name
		if subRel != "" {
			childRel = subRel + "/" + ent.Name
		}
		if isMirror && shouldExclude(childRel, ent.Name, excludes) {
			continue
		}
		if ent.IsDir {
			outDirs[childRel] = true
			if err := walkRemoteTree(ctx, sess, share, destRoot, childRel, isMirror, excludes, outFiles, outDirs); err != nil {
				return err
			}
		} else {
			outFiles[childRel] = remoteMeta{
				size:    ent.Size,
				modTime: ent.ModTime,
			}
		}
	}
	return nil
}

// isNASFirmwareEntry returns true for hidden crawler/metadata directories created by WD My Cloud or Seagate Central firmware.
func isNASFirmwareEntry(name string) bool {
	switch name {
	case ".wdmc", ".AppleDouble", ".AppleDesktop", "Temporary Items":
		return true
	default:
		return false
	}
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
