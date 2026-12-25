package backup

import (
	"context"
	"errors"
	"io"
	"os"
	"path/filepath"
	"sync/atomic"
	"testing"
	"time"

	"nasexplorer/internal/config"
	"nasexplorer/internal/nas"
)

func TestMultiDriveAdditivePreviewAndBackupRun(t *testing.T) {
	cfgDir := t.TempDir()
	srcDir := t.TempDir()

	// Create 3 distinct simulated NAS drives (each with its own default share)
	nasRoots := map[string]string{
		"mycloud":   t.TempDir(),
		"wdmycloud": t.TempDir(),
		"seagate":   t.TempDir(),
	}
	if err := os.MkdirAll(filepath.Join(nasRoots["mycloud"], "Public"), 0o755); err != nil {
		t.Fatal(err)
	}
	if err := os.MkdirAll(filepath.Join(nasRoots["wdmycloud"], "Public"), 0o755); err != nil {
		t.Fatal(err)
	}
	if err := os.MkdirAll(filepath.Join(nasRoots["seagate"], "Data", "Public"), 0o755); err != nil {
		t.Fatal(err)
	}

	// Pre-place an older extra historical file on mycloud to prove strictly additive behavior (never deleted!)
	extraPath := filepath.Join(nasRoots["mycloud"], "Public", "MyBook", "Data", "Dropbox", "Backups", "old-windows-archive.zip")
	if err := os.MkdirAll(filepath.Dir(extraPath), 0o755); err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(extraPath, []byte("keep-me-safe"), 0o644); err != nil {
		t.Fatal(err)
	}

	// Create sample local source tree (including excluded .dropbox.cache)
	if err := os.MkdirAll(filepath.Join(srcDir, "Docs"), 0o755); err != nil {
		t.Fatal(err)
	}
	if err := os.MkdirAll(filepath.Join(srcDir, ".dropbox.cache"), 0o755); err != nil {
		t.Fatal(err)
	}
	t1 := time.Date(2026, 5, 10, 12, 0, 0, 0, time.UTC)
	writeLocalFile(t, filepath.Join(srcDir, "notes.txt"), "first note", t1)
	writeLocalFile(t, filepath.Join(srcDir, "Docs", "report.md"), "# Report v1", t1)
	writeLocalFile(t, filepath.Join(srcDir, ".dropbox.cache", "junk.tmp"), "ignore me", t1)

	store, err := config.NewStore(cfgDir)
	if err != nil {
		t.Fatal(err)
	}
	job, err := store.UpsertJob(config.BackupJob{
		ID:        "test-multi",
		Name:      "Test Multi-Drive Additive Backup",
		SourceDir: srcDir,
		DriveIDs:  []string{"mycloud", "wdmycloud", "seagate"},
		Share:     "", // each drive uses its DefaultShare (Public vs Data/Public)
		DestDir:   "MyBook/Data/Dropbox/Backups",
		Excludes:  []string{".dropbox.cache", "*.tmp"},
	})
	if err != nil {
		t.Fatal(err)
	}

	opener := func(_ context.Context, drv config.DriveConfig) (nas.Session, error) {
		return &nas.LocalDirSession{Root: nasRoots[drv.ID]}, nil
	}
	engine := NewEngine(store, opener)

	// 1. Initial dry-run preview across all 3 drives: 2 new files * 3 drives = 6 total files to copy
	plan, err := engine.Preview(context.Background(), job.ID)
	if err != nil {
		t.Fatalf("Preview failed: %v", err)
	}
	if len(plan.Drives) != 3 || plan.NewCount != 6 || plan.UpdateCount != 0 {
		t.Fatalf("unexpected multi-drive initial plan: %+v", plan)
	}

	// 2. Run multi-drive additive backup job and wait for completion
	if err := engine.StartJob(job.ID); err != nil {
		t.Fatalf("StartJob failed: %v", err)
	}
	waitForIdle(t, engine)

	snap := engine.GetProgress()
	if snap.Phase != "completed" || snap.FilesDone != 6 || snap.ErrorCount != 0 {
		t.Fatalf("unexpected progress after run 1: %+v", snap)
	}

	// Verify files copied onto ALL 3 drives (including Seagate's Data/Public share)
	for _, p := range []string{
		filepath.Join(nasRoots["mycloud"], "Public", "MyBook", "Data", "Dropbox", "Backups", "Docs", "report.md"),
		filepath.Join(nasRoots["wdmycloud"], "Public", "MyBook", "Data", "Dropbox", "Backups", "Docs", "report.md"),
		filepath.Join(nasRoots["seagate"], "Data", "Public", "MyBook", "Data", "Dropbox", "Backups", "Docs", "report.md"),
	} {
		if _, err := os.Stat(p); err != nil {
			t.Fatalf("expected file copied to %s: %v", p, err)
		}
	}

	// Verify extra remote archive file on mycloud was NOT deleted (strictly additive!)
	if _, err := os.Stat(extraPath); err != nil {
		t.Fatalf("additive backup must never delete existing remote files: %v", err)
	}

	// 3. Re-running preview with no local changes should report 0 to copy across all 3 drives (6 unchanged)
	plan2, err := engine.Preview(context.Background(), job.ID)
	if err != nil {
		t.Fatalf("Preview 2 failed: %v", err)
	}
	if plan2.TotalFilesToCopy != 0 || plan2.UnchangedCount != 6 {
		t.Fatalf("expected 0 files to copy on unchanged re-run, got %+v", plan2)
	}

	// 4. Modify one local file and verify all 3 drives report 1 update each (3 total updates)
	t2 := t1.Add(10 * time.Minute)
	writeLocalFile(t, filepath.Join(srcDir, "Docs", "report.md"), "# Report v2 updated!", t2)

	plan3, err := engine.Preview(context.Background(), job.ID)
	if err != nil {
		t.Fatalf("Preview 3 failed: %v", err)
	}
	if plan3.UpdateCount != 3 || plan3.NewCount != 0 || plan3.UnchangedCount != 3 {
		t.Fatalf("expected 3 updates (1 per drive) and 3 unchanged, got %+v", plan3)
	}
}

func TestMirrorCUDTargetProbingAndEmptySourceSafety(t *testing.T) {
	cfgDir := t.TempDir()
	srcDir := t.TempDir()

	nasRoots := map[string]string{
		"mycloud":   t.TempDir(),
		"wdmycloud": t.TempDir(),
		"seagate":   t.TempDir(),
	}
	if err := os.MkdirAll(filepath.Join(nasRoots["mycloud"], "Public"), 0o755); err != nil {
		t.Fatal(err)
	}
	if err := os.MkdirAll(filepath.Join(nasRoots["wdmycloud"], "Public"), 0o755); err != nil {
		t.Fatal(err)
	}
	if err := os.MkdirAll(filepath.Join(nasRoots["seagate"], "Data", "Public"), 0o755); err != nil {
		t.Fatal(err)
	}

	// Pre-create DropboxMirror ONLY on mycloud (with a stale file + stale folder containing .AppleDouble)
	mcMirror := filepath.Join(nasRoots["mycloud"], "Public", "MyBook", "Data", "DropboxMirror")
	if err := os.MkdirAll(filepath.Join(mcMirror, "OldStaleFolder", ".AppleDouble"), 0o755); err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(filepath.Join(mcMirror, "obsolete.txt"), []byte("remove-me"), 0o644); err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(filepath.Join(mcMirror, "OldStaleFolder", "gone.txt"), []byte("also-remove-me"), 0o644); err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(filepath.Join(mcMirror, "OldStaleFolder", ".AppleDouble", "meta"), []byte("apple-fork"), 0o644); err != nil {
		t.Fatal(err)
	}

	// Local read-only source tree
	t1 := time.Date(2026, 6, 15, 10, 0, 0, 0, time.UTC)
	if err := os.MkdirAll(filepath.Join(srcDir, "KeepDir"), 0o755); err != nil {
		t.Fatal(err)
	}
	if err := os.MkdirAll(filepath.Join(srcDir, "EmptyDir"), 0o755); err != nil {
		t.Fatal(err)
	}
	writeLocalFile(t, filepath.Join(srcDir, "alpha.txt"), "alpha-v1", t1)
	writeLocalFile(t, filepath.Join(srcDir, "KeepDir", "beta.txt"), "beta-v1", t1)

	store, err := config.NewStore(cfgDir)
	if err != nil {
		t.Fatal(err)
	}
	job, err := store.UpsertJob(config.BackupJob{
		ID:        "dropbox-mirror",
		Name:      "Dropbox — Full Copy (Mirror)",
		Mode:      config.JobModeMirror,
		SourceDir: srcDir,
		DriveIDs:  []string{"mycloud", "seagate"}, // mycloud has existing mirror; seagate does not yet
		DestDir:   "MyBook/Data/DropboxMirror",
		Excludes:  []string{".dropbox", ".dropbox.cache", "*.tmp"},
	})
	if err != nil {
		t.Fatal(err)
	}

	opener := func(_ context.Context, drv config.DriveConfig) (nas.Session, error) {
		return &nas.LocalDirSession{Root: nasRoots[drv.ID]}, nil
	}
	engine := NewEngine(store, opener)

	// 1. ProbeJobTargets: mycloud = Exists:true (Blue), wdmycloud & seagate = Exists:false (Grey)
	targets, err := engine.ProbeJobTargets(context.Background(), job.ID)
	if err != nil {
		t.Fatalf("ProbeJobTargets failed: %v", err)
	}
	existsByDrive := map[string]bool{}
	for _, ts := range targets {
		existsByDrive[ts.DriveID] = ts.Exists
	}
	if !existsByDrive["mycloud"] || existsByDrive["wdmycloud"] || existsByDrive["seagate"] {
		t.Fatalf("unexpected initial target existence map: %+v", existsByDrive)
	}

	// 2. Preview Mirror: mycloud should plan 2 new + 2 deletes + 1 stale dir; seagate should plan 2 new + 0 deletes
	plan, err := engine.Preview(context.Background(), job.ID)
	if err != nil {
		t.Fatalf("Mirror Preview failed: %v", err)
	}
	if plan.Mode != config.JobModeMirror || plan.NewCount != 4 || plan.DeleteCount != 2 {
		t.Fatalf("unexpected mirror preview counts: %+v", plan)
	}

	// 3. Run Mirror Now across mycloud + seagate
	if err := engine.StartJob(job.ID); err != nil {
		t.Fatalf("Mirror StartJob failed: %v", err)
	}
	waitForIdle(t, engine)
	snap := engine.GetProgress()
	if snap.Phase != "completed" || snap.FilesDone != 4 || snap.FilesDeleted != 2 || snap.ErrorCount != 0 {
		t.Fatalf("unexpected mirror run snapshot: %+v", snap)
	}

	// Verify obsolete file & OldStaleFolder were deleted from mycloud
	if _, err := os.Stat(filepath.Join(mcMirror, "obsolete.txt")); !os.IsNotExist(err) {
		t.Fatalf("expected obsolete.txt deleted from mycloud mirror")
	}
	if _, err := os.Stat(filepath.Join(mcMirror, "OldStaleFolder")); !os.IsNotExist(err) {
		t.Fatalf("expected OldStaleFolder removed from mycloud mirror")
	}

	// Verify new files + EmptyDir exist on both mycloud and seagate (and seagate target status is now Exists:true!)
	sgMirror := filepath.Join(nasRoots["seagate"], "Data", "Public", "MyBook", "Data", "DropboxMirror")
	for _, p := range []string{
		filepath.Join(mcMirror, "alpha.txt"),
		filepath.Join(mcMirror, "KeepDir", "beta.txt"),
		filepath.Join(mcMirror, "EmptyDir"),
		filepath.Join(sgMirror, "alpha.txt"),
		filepath.Join(sgMirror, "KeepDir", "beta.txt"),
		filepath.Join(sgMirror, "EmptyDir"),
	} {
		if _, err := os.Stat(p); err != nil {
			t.Fatalf("expected mirrored path %s to exist: %v", p, err)
		}
	}

	targetsAfter, err := engine.ProbeJobTargets(context.Background(), job.ID)
	if err != nil {
		t.Fatal(err)
	}
	for _, ts := range targetsAfter {
		if (ts.DriveID == "mycloud" || ts.DriveID == "seagate") && !ts.Exists {
			t.Fatalf("expected %s Exists=true after mirror run, got %+v", ts.DriveID, ts)
		}
		if ts.DriveID == "wdmycloud" && ts.Exists {
			t.Fatalf("expected unselected wdmycloud to still have Exists=false")
		}
	}

	// 4. Roll back alpha.txt timestamp to an OLDER time (same byte size) -> Mirror must detect bidirectional mtime change!
	tOlder := t1.Add(-15 * time.Minute)
	writeLocalFile(t, filepath.Join(srcDir, "alpha.txt"), "alpha-v0", tOlder)
	planRollback, err := engine.Preview(context.Background(), job.ID)
	if err != nil {
		t.Fatalf("Preview after timestamp rollback failed: %v", err)
	}
	if planRollback.UpdateCount != 2 {
		t.Fatalf("expected 2 updates (1 per selected drive) on rolled-back timestamp, got %+v", planRollback)
	}

	// 5. Empty-source safety guard: if local source becomes completely empty while remote mirror has files, Preview/Run must abort!
	emptySrc := t.TempDir()
	_, err = store.UpsertJob(config.BackupJob{
		ID:        job.ID,
		Name:      job.Name,
		Mode:      config.JobModeMirror,
		SourceDir: emptySrc,
		DriveIDs:  []string{"mycloud"},
		DestDir:   "MyBook/Data/DropboxMirror",
	})
	if err != nil {
		t.Fatal(err)
	}
	if _, err := engine.Preview(context.Background(), job.ID); err == nil {
		t.Fatalf("expected empty-source safety stop error when local has 0 files and remote mirror is populated")
	}
}

// flakyDropSession simulates a NAS SMB session whose TCP socket drops permanently mid-transfer
// with "connection reset by peer", requiring Engine to close it, reconnect a fresh Session, rewind, and retry.
type flakyDropSession struct {
	nas.Session
	dead      bool
	writesHit *atomic.Int32
	dropOnHit int32
}

const simulatedSMBReset = "mkdir MyBook: connection error: read tcp 192.168.1.78:57862->192.168.1.220:445: read: connection reset by peer"

func (f *flakyDropSession) MkdirAll(ctx context.Context, share, relPath string) error {
	if f.dead {
		return errors.New(simulatedSMBReset)
	}
	return f.Session.MkdirAll(ctx, share, relPath)
}

func (f *flakyDropSession) WriteFile(ctx context.Context, share, relPath string, r io.Reader, modTime time.Time, onProgress func(written int64)) (int64, error) {
	if f.dead {
		return 0, errors.New(simulatedSMBReset)
	}
	hit := f.writesHit.Add(1)
	if hit == f.dropOnHit {
		// Consume a few bytes from r first to verify retry rewinds local file via Seek(0, SeekStart)!
		var partial [5]byte
		_, _ = r.Read(partial[:])
		if onProgress != nil {
			onProgress(5)
		}
		f.dead = true
		return 5, errors.New(simulatedSMBReset)
	}
	return f.Session.WriteFile(ctx, share, relPath, r, modTime, onProgress)
}

func TestReconnectAndRewindOnMidTransferConnectionReset(t *testing.T) {
	cfgDir := t.TempDir()
	srcDir := t.TempDir()
	wdRoot := t.TempDir()
	if err := os.MkdirAll(filepath.Join(wdRoot, "Public"), 0o755); err != nil {
		t.Fatal(err)
	}

	t1 := time.Date(2026, 7, 1, 9, 0, 0, 0, time.UTC)
	expectedPayloads := map[string]string{
		"a.txt": "alpha-full-payload-12345",
		"b.txt": "bravo-full-payload-67890-must-not-lose-first-5-bytes",
		"c.txt": "charlie-full-payload-final",
	}
	for name, body := range expectedPayloads {
		writeLocalFile(t, filepath.Join(srcDir, name), body, t1)
	}

	store, err := config.NewStore(cfgDir)
	if err != nil {
		t.Fatal(err)
	}
	job, err := store.UpsertJob(config.BackupJob{
		ID:        "mirror-reset-test",
		Name:      "Mirror Reset Recovery Test",
		Mode:      config.JobModeMirror,
		SourceDir: srcDir,
		DriveIDs:  []string{"wdmycloud"},
		DestDir:   "MyBook/Data/DropboxMirror",
	})
	if err != nil {
		t.Fatal(err)
	}

	var writesHit atomic.Int32
	var dials atomic.Int32
	opener := func(_ context.Context, _ config.DriveConfig) (nas.Session, error) {
		dials.Add(1)
		return &flakyDropSession{
			Session:   &nas.LocalDirSession{Root: wdRoot},
			writesHit: &writesHit,
			dropOnHit: 2, // drop TCP socket partway through writing the 2nd file!
		}, nil
	}

	engine := NewEngine(store, opener)
	engine.reconnectBackoffs = []time.Duration{5 * time.Millisecond, 10 * time.Millisecond}

	if err := engine.StartJob(job.ID); err != nil {
		t.Fatalf("StartJob failed: %v", err)
	}
	waitForIdle(t, engine)

	snap := engine.GetProgress()
	if snap.Phase != "completed" || snap.FilesDone != 3 || snap.ErrorCount != 0 {
		t.Fatalf("expected seamless recovery with 3 copied and 0 errors, got %+v", snap)
	}

	// Verify every file (especially b.txt which dropped mid-stream!) was written completely from byte 0
	for name, want := range expectedPayloads {
		got, rerr := os.ReadFile(filepath.Join(wdRoot, "Public", "MyBook", "Data", "DropboxMirror", name))
		if rerr != nil {
			t.Fatalf("missing mirrored file %s: %v", name, rerr)
		}
		if string(got) != want {
			t.Fatalf("file %s corrupted after reconnect retry: got %q, want %q", name, string(got), want)
		}
	}
}

func TestPermanentDisconnectCircuitBreakerAvoidsErrorFlood(t *testing.T) {
	cfgDir := t.TempDir()
	srcDir := t.TempDir()
	wdRoot := t.TempDir()
	if err := os.MkdirAll(filepath.Join(wdRoot, "Public"), 0o755); err != nil {
		t.Fatal(err)
	}

	t1 := time.Date(2026, 7, 1, 9, 0, 0, 0, time.UTC)
	for _, name := range []string{"f1.txt", "f2.txt", "f3.txt", "f4.txt", "f5.txt"} {
		writeLocalFile(t, filepath.Join(srcDir, name), "payload-"+name, t1)
	}

	store, err := config.NewStore(cfgDir)
	if err != nil {
		t.Fatal(err)
	}
	job, err := store.UpsertJob(config.BackupJob{
		ID:        "mirror-offline-cb",
		Name:      "Mirror Circuit Breaker Test",
		Mode:      config.JobModeMirror,
		SourceDir: srcDir,
		DriveIDs:  []string{"wdmycloud"},
		DestDir:   "MyBook/Data/DropboxMirror",
	})
	if err != nil {
		t.Fatal(err)
	}

	var writesHit atomic.Int32
	var permanentlyOffline atomic.Bool
	opener := func(_ context.Context, _ config.DriveConfig) (nas.Session, error) {
		if permanentlyOffline.Load() {
			return nil, errors.New("dial tcp 192.168.1.220:445: connect: connection refused")
		}
		return &flakyDropSession{
			Session:   &nas.LocalDirSession{Root: wdRoot},
			writesHit: &writesHit,
			dropOnHit: 2,
		}, nil
	}

	// Flip permanentlyOffline as soon as the 1st write succeeds so the drop on file #2 cannot reconnect
	origOpener := opener
	openerWrapped := func(ctx context.Context, d config.DriveConfig) (nas.Session, error) {
		if writesHit.Load() >= 2 {
			permanentlyOffline.Store(true)
		}
		return origOpener(ctx, d)
	}

	engine := NewEngine(store, openerWrapped)
	engine.reconnectBackoffs = []time.Duration{5 * time.Millisecond, 5 * time.Millisecond}

	if err := engine.StartJob(job.ID); err != nil {
		t.Fatal(err)
	}
	waitForIdle(t, engine)

	snap := engine.GetProgress()
	if snap.Phase != "error" || snap.FilesDone != 1 {
		t.Fatalf("expected error phase after 1 file copied, got %+v", snap)
	}
	// Circuit breaker must stop after file #2 disconnects instead of recording 4 separate errors for f2..f5
	if snap.ErrorCount != 1 {
		t.Fatalf("expected circuit-breaker to record 1 disconnect error instead of flooding, got ErrorCount=%d (%v)", snap.ErrorCount, snap.RecentErrors)
	}
}

func writeLocalFile(t *testing.T, path, content string, mtime time.Time) {
	t.Helper()
	if err := os.WriteFile(path, []byte(content), 0o644); err != nil {
		t.Fatal(err)
	}
	if err := os.Chtimes(path, mtime, mtime); err != nil {
		t.Fatal(err)
	}
}

func waitForIdle(t *testing.T, engine *Engine) {
	t.Helper()
	deadline := time.Now().Add(5 * time.Second)
	for time.Now().Before(deadline) {
		if !engine.GetProgress().Running {
			return
		}
		time.Sleep(15 * time.Millisecond)
	}
	t.Fatal("timed out waiting for backup job to complete")
}
