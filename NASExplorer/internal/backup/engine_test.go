package backup

import (
	"context"
	"os"
	"path/filepath"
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
