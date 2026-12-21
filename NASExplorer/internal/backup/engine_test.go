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

func TestIncrementalPreviewAndBackupRun(t *testing.T) {
	cfgDir := t.TempDir()
	srcDir := t.TempDir()
	nasRoot := t.TempDir()

	if err := os.MkdirAll(filepath.Join(nasRoot, "Public"), 0o755); err != nil {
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
		ID:        "test-job",
		Name:      "Test Backup",
		SourceDir: srcDir,
		DriveID:   "wdmycloud",
		Share:     "Public",
		DestDir:   "Backups/Test",
		Excludes:  []string{".dropbox.cache", "*.tmp"},
	})
	if err != nil {
		t.Fatal(err)
	}

	opener := func(_ context.Context, _ config.DriveConfig) (nas.Session, error) {
		return &nas.LocalDirSession{Root: nasRoot}, nil
	}
	engine := NewEngine(store, opener)

	// 1. Initial dry-run preview should find 2 new files (excluding .dropbox.cache)
	plan, err := engine.Preview(context.Background(), job.ID)
	if err != nil {
		t.Fatalf("Preview failed: %v", err)
	}
	if plan.NewCount != 2 || plan.UpdateCount != 0 || plan.UnchangedCount != 0 {
		t.Fatalf("unexpected initial plan: %+v", plan)
	}

	// 2. Run backup job and wait for completion
	if err := engine.StartJob(job.ID); err != nil {
		t.Fatalf("StartJob failed: %v", err)
	}
	waitForIdle(t, engine)

	snap := engine.GetProgress()
	if snap.Phase != "completed" || snap.FilesDone != 2 || snap.ErrorCount != 0 {
		t.Fatalf("unexpected progress after run 1: %+v", snap)
	}

	// Verify destination files exist and excluded directory does not
	if _, err := os.Stat(filepath.Join(nasRoot, "Public", "Backups", "Test", "Docs", "report.md")); err != nil {
		t.Fatalf("expected report.md copied: %v", err)
	}
	if _, err := os.Stat(filepath.Join(nasRoot, "Public", "Backups", "Test", ".dropbox.cache")); !os.IsNotExist(err) {
		t.Fatalf("expected .dropbox.cache to be excluded")
	}

	// 3. Re-running preview with no changes should report 2 unchanged, 0 to copy
	plan2, err := engine.Preview(context.Background(), job.ID)
	if err != nil {
		t.Fatalf("Preview 2 failed: %v", err)
	}
	if plan2.TotalFilesToCopy != 0 || plan2.UnchangedCount != 2 {
		t.Fatalf("expected 0 files to copy on unchanged re-run, got %+v", plan2)
	}

	// 4. Modify one file (newer timestamp + content) and verify incremental preview detects 1 update + 1 unchanged
	t2 := t1.Add(10 * time.Minute)
	writeLocalFile(t, filepath.Join(srcDir, "Docs", "report.md"), "# Report v2 updated!", t2)

	plan3, err := engine.Preview(context.Background(), job.ID)
	if err != nil {
		t.Fatalf("Preview 3 failed: %v", err)
	}
	if plan3.UpdateCount != 1 || plan3.NewCount != 0 || plan3.UnchangedCount != 1 {
		t.Fatalf("expected 1 update and 1 unchanged, got %+v", plan3)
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
