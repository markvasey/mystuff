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

const maxPreviewItems = 200
const mtimeTolerance = 2 * time.Second

// PlanItem represents one new or modified file scheduled to be copied (strictly additive; never deletes).
type PlanItem struct {
	RelPath string    `json:"relPath"`
	Action  string    `json:"action"` // "new" or "update"
	Size    int64     `json:"size"`
	ModTime time.Time `json:"modTime"`
}

// DrivePlanResult summarizes the additive dry-run comparison for one target NAS drive.
type DrivePlanResult struct {
	DriveID          string     `json:"driveId"`
	DriveName        string     `json:"driveName"`
	Share            string     `json:"share"`
	DestDir          string     `json:"destDir"`
	NewCount         int        `json:"newCount"`
	UpdateCount      int        `json:"updateCount"`
	UnchangedCount   int        `json:"unchangedCount"`
	TotalFilesToCopy int        `json:"totalFilesToCopy"`
	TotalBytesToCopy int64      `json:"totalBytesToCopy"`
	Items            []PlanItem `json:"items"`
	ItemsTruncated   bool       `json:"itemsTruncated"`
	Error            string     `json:"error,omitempty"`
}

// PlanResult summarizes an additive dry-run comparison across all selected target NAS drives.
type PlanResult struct {
	JobID            string            `json:"jobId"`
	JobName          string            `json:"jobName"`
	Mode             string            `json:"mode"` // "additive"
	SourceDir        string            `json:"sourceDir"`
	DriveName        string            `json:"driveName"`
	Share            string            `json:"share"`
	DestDir          string            `json:"destDir"`
	Drives           []DrivePlanResult `json:"drives"`
	NewCount         int               `json:"newCount"`
	UpdateCount      int               `json:"updateCount"`
	UnchangedCount   int               `json:"unchangedCount"`
	TotalFilesToCopy int               `json:"totalFilesToCopy"`
	TotalBytesToCopy int64             `json:"totalBytesToCopy"`
	TotalSourceFiles int               `json:"totalSourceFiles"`
	TotalSourceBytes int64             `json:"totalSourceBytes"`
	DurationMs       int64             `json:"durationMs"`
	Items            []PlanItem        `json:"items"` // combined/first-drive sample for convenience
	ItemsTruncated   bool              `json:"itemsTruncated"`
}

// DriveProgress tracks per-drive status within a multi-drive backup run.
type DriveProgress struct {
	DriveID      string `json:"driveId"`
	DriveName    string `json:"driveName"`
	Share        string `json:"share"`
	Phase        string `json:"phase"` // "pending", "scanning", "copying", "completed", "cancelled", "error"
	FilesTotal   int    `json:"filesTotal"`
	FilesDone    int    `json:"filesDone"`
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
	DriveID          string          `json:"driveId,omitempty"`
	DriveName        string          `json:"driveName,omitempty"`
	Phase            string          `json:"phase"` // "idle", "scanning", "copying", "completed", "cancelled", "error"
	CurrentFile      string          `json:"currentFile,omitempty"`
	FilesTotal       int             `json:"filesTotal"`
	FilesDone        int             `json:"filesDone"`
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

// Engine coordinates dry-run planning and live additive multi-drive backups.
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

// Preview performs a read-only additive dry-run comparison between job.SourceDir and all selected NAS drives in parallel.
func (e *Engine) Preview(ctx context.Context, jobID string) (*PlanResult, error) {
	job, ok := e.store.GetJob(jobID)
	if !ok {
		return nil, fmt.Errorf("backup job %q not found", jobID)
	}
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

	start := time.Now()
	localFiles, totalSourceBytes, err := scanLocalTree(ctx, job.SourceDir, job.Excludes, nil)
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
			sess, oerr := e.opener(ctx, d)
			if oerr != nil {
				dp.Error = oerr.Error()
				drivePlans[idx] = dp
				return
			}
			defer sess.Close()

			planned, _ := diffAgainstRemote(ctx, sess, sh, destRoot, localFiles)
			dp.NewCount = planned.NewCount
			dp.UpdateCount = planned.UpdateCount
			dp.UnchangedCount = planned.UnchangedCount
			dp.TotalFilesToCopy = planned.TotalFilesToCopy
			dp.TotalBytesToCopy = planned.TotalBytesToCopy
			dp.Items = planned.Items
			dp.ItemsTruncated = planned.ItemsTruncated
			drivePlans[idx] = dp
		}(i, drv)
	}
	wg.Wait()

	var driveNames []string
	res := &PlanResult{
		JobID:            job.ID,
		JobName:          job.Name,
		Mode:             "additive",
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
		res.UnchangedCount += dp.UnchangedCount
		res.TotalFilesToCopy += dp.TotalFilesToCopy
		res.TotalBytesToCopy += dp.TotalBytesToCopy
		if len(res.Items) == 0 && len(dp.Items) > 0 {
			res.Items = dp.Items
			res.ItemsTruncated = dp.ItemsTruncated
		}
	}
	if allErrored && len(drivePlans) > 0 {
		return nil, fmt.Errorf("could not connect to target drive(s): %s", drivePlans[0].Error)
	}
	res.DriveName = strings.Join(driveNames, ", ")
	if len(drivePlans) == 1 {
		res.Share = drivePlans[0].Share
	}
	res.DurationMs = time.Since(start).Milliseconds()
	return res, nil
}

// StartJob launches an asynchronous additive backup run across all selected drives for jobID.
func (e *Engine) StartJob(jobID string) error {
	job, ok := e.store.GetJob(jobID)
	if !ok {
		return fmt.Errorf("backup job %q not found", jobID)
	}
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

type perDriveWork struct {
	drive config.DriveConfig
	share string
	items []PlanItem
	bytes int64
	skip  int
	err   error
}

func (e *Engine) runJob(ctx context.Context, job config.BackupJob, drives []config.DriveConfig) {
	started := time.Now()
	var finalStatus = "success"
	var finalMsg string

	drvNames := make([]string, len(drives))
	for i, d := range drives {
		drvNames[i] = d.Name
	}

	finish := func(filesCopied, filesSkipped int, bytesCopied int64, errCount int) {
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
			DriveID:      strings.Join(job.TargetDriveIDs(), ","),
			DriveName:    strings.Join(drvNames, ", "),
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

	destRoot, err := nas.CleanRelPath(job.DestDir)
	if err != nil {
		finalStatus = "error"
		finalMsg = err.Error()
		e.appendErr(finalMsg)
		finish(0, 0, 0, 1)
		return
	}

	// 1. Scan local source directory once (strictly read-only), reporting live scan counts.
	localFiles, _, err := scanLocalTree(ctx, job.SourceDir, job.Excludes, func(count int, bytes int64) {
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
		finish(0, 0, 0, 1)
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
			sess, oerr := e.opener(ctx, d)
			if oerr != nil {
				w.err = oerr
				works[idx] = w
				return
			}
			defer sess.Close()
			dp, items := diffAgainstRemote(ctx, sess, sh, destRoot, localFiles)
			w.items = items
			w.bytes = dp.TotalBytesToCopy
			w.skip = dp.UnchangedCount
			works[idx] = w
		}(i, drv)
	}
	wg.Wait()

	if errors.Is(ctx.Err(), context.Canceled) {
		finalStatus = "cancelled"
		finalMsg = "Backup cancelled during remote drive scan"
		finish(0, 0, 0, 0)
		return
	}

	var totalFilesAll int
	var totalBytesAll int64
	var totalSkippedAll int
	var errCount int

	for i, w := range works {
		if w.err != nil {
			errCount++
			msg := fmt.Sprintf("%s: connection failed (%v)", w.drive.Name, w.err)
			e.appendErr(msg)
			e.mu.Lock()
			e.progress.Drives[i].Phase = "error"
			e.progress.Drives[i].ErrorCount = 1
			e.progress.Drives[i].Message = w.err.Error()
			e.mu.Unlock()
			continue
		}
		totalFilesAll += len(w.items)
		totalBytesAll += w.bytes
		totalSkippedAll += w.skip
		e.mu.Lock()
		e.progress.Drives[i].FilesTotal = len(w.items)
		e.progress.Drives[i].FilesSkipped = w.skip
		e.progress.Drives[i].BytesTotal = w.bytes
		if len(w.items) == 0 {
			e.progress.Drives[i].Phase = "completed"
			e.progress.Drives[i].Message = fmt.Sprintf("Up to date (%d unchanged)", w.skip)
		} else {
			e.progress.Drives[i].Phase = "pending"
			e.progress.Drives[i].Message = fmt.Sprintf("%d files queued (%s)", len(w.items), humanBytes(w.bytes))
		}
		e.mu.Unlock()
	}

	e.mu.Lock()
	e.progress.FilesTotal = totalFilesAll
	e.progress.FilesSkipped = totalSkippedAll
	e.progress.BytesTotal = totalBytesAll
	e.progress.Phase = "copying"
	e.mu.Unlock()

	if totalFilesAll == 0 && errCount == 0 {
		finalStatus = "success"
		finalMsg = fmt.Sprintf("All %d drive(s) already up to date (%d files checked per drive)", len(drives), len(localFiles))
		finish(0, totalSkippedAll, 0, 0)
		return
	}

	// 3. Stream additive updates drive-by-drive (keeps LAN & source reads smooth, and OS page cache accelerates drives 2..N).
	var filesCopiedOverall int
	var bytesCopiedOverall int64
	var perDriveSummary []string

	for i, w := range works {
		if w.err != nil {
			perDriveSummary = append(perDriveSummary, fmt.Sprintf("%s: offline/error", w.drive.Name))
			continue
		}
		if len(w.items) == 0 {
			perDriveSummary = append(perDriveSummary, fmt.Sprintf("%s: up to date", w.drive.Name))
			continue
		}
		if errors.Is(ctx.Err(), context.Canceled) {
			e.updateDrivePhase(i, "cancelled", "Cancelled")
			finalStatus = "cancelled"
			finalMsg = fmt.Sprintf("Cancelled after copying %d of %d files", filesCopiedOverall, totalFilesAll)
			finish(filesCopiedOverall, totalSkippedAll, bytesCopiedOverall, errCount)
			return
		}

		e.mu.Lock()
		e.progress.DriveID = w.drive.ID
		e.progress.DriveName = fmt.Sprintf("%s (%d/%d)", w.drive.Name, i+1, len(drives))
		e.progress.Drives[i].Phase = "copying"
		e.progress.Message = fmt.Sprintf("Copying %d files to %s...", len(w.items), w.drive.Name)
		e.mu.Unlock()

		sess, oerr := e.opener(ctx, w.drive)
		if oerr != nil {
			errCount++
			e.appendErr(fmt.Sprintf("%s: %v", w.drive.Name, oerr))
			e.updateDrivePhase(i, "error", oerr.Error())
			perDriveSummary = append(perDriveSummary, fmt.Sprintf("%s: failed", w.drive.Name))
			continue
		}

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

		createdDirs := map[string]bool{destRoot: true}
		var driveFilesCopied int
		var driveBytesCopied int64
		var driveErrs int

		for _, item := range w.items {
			if err := ctx.Err(); err != nil {
				_ = sess.Close()
				e.updateDrivePhase(i, "cancelled", "Cancelled")
				finalStatus = "cancelled"
				finalMsg = fmt.Sprintf("Cancelled after copying %d of %d files", filesCopiedOverall, totalFilesAll)
				finish(filesCopiedOverall, totalSkippedAll, bytesCopiedOverall, errCount)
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
					createdDirs[remoteDir] = true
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
					finish(filesCopiedOverall, totalSkippedAll, bytesCopiedOverall, errCount)
					return
				}
				errCount++
				driveErrs++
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

		_ = sess.Close()

		if driveErrs > 0 {
			e.updateDrivePhase(i, "error", fmt.Sprintf("Copied %d files (%d errors)", driveFilesCopied, driveErrs))
			perDriveSummary = append(perDriveSummary, fmt.Sprintf("%s: %d copied (%d err)", w.drive.Name, driveFilesCopied, driveErrs))
		} else {
			e.updateDrivePhase(i, "completed", fmt.Sprintf("Copied %d files (%s)", driveFilesCopied, humanBytes(driveBytesCopied)))
			perDriveSummary = append(perDriveSummary, fmt.Sprintf("%s: %d copied", w.drive.Name, driveFilesCopied))
		}
	}

	if errCount > 0 {
		finalStatus = "error"
	} else {
		finalStatus = "success"
	}
	finalMsg = fmt.Sprintf("Total %d copied (%s) — %s", filesCopiedOverall, humanBytes(bytesCopiedOverall), strings.Join(perDriveSummary, " · "))
	finish(filesCopiedOverall, totalSkippedAll, bytesCopiedOverall, errCount)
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

func scanLocalTree(ctx context.Context, sourceDir string, excludes []string, onScanProgress func(count int, bytes int64)) ([]localFileEntry, int64, error) {
	var files []localFileEntry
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

		if shouldExclude(relSlash, d.Name(), excludes) {
			if d.IsDir() {
				return fs.SkipDir
			}
			return nil
		}
		if d.Type()&os.ModeSymlink != 0 {
			return nil
		}
		if d.IsDir() || !d.Type().IsRegular() {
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
	return files, totalBytes, err
}

func diffAgainstRemote(ctx context.Context, sess nas.Session, share, destRoot string, localFiles []localFileEntry) (DrivePlanResult, []PlanItem) {
	remoteFiles := make(map[string]remoteMeta)
	_ = indexRemoteTree(ctx, sess, share, destRoot, "", remoteFiles)

	res := DrivePlanResult{
		Share:   share,
		DestDir: destRoot,
		Items:   []PlanItem{},
	}
	var allToCopy []PlanItem

	for _, lf := range localFiles {
		rem, exists := remoteFiles[lf.relSlash]
		var action string
		if !exists {
			action = "new"
			res.NewCount++
		} else if lf.size != rem.size || (!rem.modTime.IsZero() && lf.modTime.Sub(rem.modTime) > mtimeTolerance) {
			action = "update"
			res.UpdateCount++
		} else {
			res.UnchangedCount++
			continue
		}

		item := PlanItem{
			RelPath: lf.relSlash,
			Action:  action,
			Size:    lf.size,
			ModTime: lf.modTime,
		}
		allToCopy = append(allToCopy, item)
		res.TotalBytesToCopy += lf.size
		if len(res.Items) < maxPreviewItems {
			res.Items = append(res.Items, item)
		} else {
			res.ItemsTruncated = true
		}
	}
	res.TotalFilesToCopy = len(allToCopy)
	return res, allToCopy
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
