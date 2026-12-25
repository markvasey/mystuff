package config

import (
	"os"
	"path/filepath"
	"strings"
	"testing"
	"time"
)

func TestStoreEncryptionAndPersistence(t *testing.T) {
	dir := t.TempDir()
	store, err := NewStore(dir)
	if err != nil {
		t.Fatalf("NewStore failed: %v", err)
	}

	// Default seed should include the 3 NAS drives
	drives := store.ListDrivesPublic()
	if len(drives) != 3 {
		t.Fatalf("expected 3 seeded drives, got %d", len(drives))
	}

	// Save a password for wdmycloud
	updated, err := store.UpsertDrive(DriveUpdateInput{
		ID:           "wdmycloud",
		Name:         "WD My Cloud",
		Host:         "192.168.1.222",
		Port:         445,
		Protocol:     ProtocolSMB,
		Username:     "mark",
		Password:     "SuperSecret123!",
		DefaultShare: "Public",
	})
	if err != nil {
		t.Fatalf("UpsertDrive failed: %v", err)
	}
	if !updated.HasPassword || updated.Password != "" {
		t.Fatalf("expected HasPassword=true and redacted Password on public return, got %+v", updated)
	}

	// Verify plaintext password is NOT written to config.json on disk
	raw, err := os.ReadFile(filepath.Join(dir, "config.json"))
	if err != nil {
		t.Fatalf("reading config.json: %v", err)
	}
	if strings.Contains(string(raw), "SuperSecret123!") {
		t.Fatalf("plaintext password leaked into config.json!")
	}
	if !strings.Contains(string(raw), encPrefix) {
		t.Fatalf("expected encrypted prefix in config.json")
	}

	// Reload store from disk and verify password decrypts cleanly
	reloaded, err := NewStore(dir)
	if err != nil {
		t.Fatalf("reloading store: %v", err)
	}
	full, ok := reloaded.GetDriveFull("wdmycloud")
	if !ok {
		t.Fatalf("expected wdmycloud to exist")
	}
	if full.Password != "SuperSecret123!" || full.Username != "mark" {
		t.Fatalf("decrypted credentials mismatch: user=%q pwd=%q", full.Username, full.Password)
	}

	// Updating without providing a new password preserves existing password
	_, err = reloaded.UpsertDrive(DriveUpdateInput{
		ID:           "wdmycloud",
		Name:         "WD My Cloud Renamed",
		Host:         "192.168.1.222",
		Protocol:     ProtocolSMB,
		Username:     "mark",
		DefaultShare: "Backups",
	})
	if err != nil {
		t.Fatalf("UpsertDrive preserve pwd failed: %v", err)
	}
	full2, _ := reloaded.GetDriveFull("wdmycloud")
	if full2.Password != "SuperSecret123!" || full2.DefaultShare != "Backups" {
		t.Fatalf("expected password preserved and share updated, got %+v", full2)
	}

	// Record a backup run
	now := time.Now()
	err = reloaded.RecordBackupRun(BackupRunRecord{
		ID:          "run-1",
		JobID:       "dropbox-backups",
		JobName:     "Dropbox — Backups Folder",
		DriveID:     "wdmycloud",
		DriveName:   "WD My Cloud",
		StartedAt:   now.Add(-5 * time.Second),
		FinishedAt:  now,
		Status:      "success",
		FilesCopied: 12,
		BytesCopied: 4096,
		Message:     "Copied 12 files",
	})
	if err != nil {
		t.Fatalf("RecordBackupRun failed: %v", err)
	}
	job, ok := reloaded.GetJob("dropbox-backups")
	if !ok || job.LastStatus != "success" {
		t.Fatalf("expected job status updated, got %+v", job)
	}

	// Verify ProtocolSMB1 defaults port to 445
	sg, err := reloaded.UpsertDrive(DriveUpdateInput{
		ID:           "seagate",
		Name:         "Seagate Central",
		Host:         "192.168.1.188",
		Protocol:     ProtocolSMB1,
		Username:     "admin",
		Password:     "SeagatePwd",
		DefaultShare: "Public",
	})
	if err != nil || sg.Port != 445 || sg.Protocol != ProtocolSMB1 || !sg.HasPassword {
		t.Fatalf("expected ProtocolSMB1 on port 445 with saved password, got %+v err=%v", sg, err)
	}

	// Verify multi-drive BackupJob defaults and TargetDriveIDs normalization
	multiJob, err := reloaded.UpsertJob(BackupJob{
		ID:        "multi-test",
		Name:      "Multi-Drive Dropbox Backup",
		SourceDir: "/home/markvasey/Dropbox/Backups",
		DriveIDs:  []string{"mycloud", "wdmycloud", "seagate", "mycloud"},
		DestDir:   "MyBook/Data/Dropbox/Backups",
	})
	if err != nil {
		t.Fatalf("UpsertJob multi-drive failed: %v", err)
	}
	if len(multiJob.DriveIDs) != 3 || multiJob.Mode != JobModeAdditive {
		t.Fatalf("expected 3 deduplicated DriveIDs and additive default mode, got %+v", multiJob)
	}

	// Verify default mirror profile is seeded with empty DriveIDs and MyBook/Data/DropboxMirror
	mirrorJob, ok := reloaded.GetJob("dropbox-mirror")
	if !ok {
		t.Fatalf("expected seeded dropbox-mirror job")
	}
	if mirrorJob.Mode != JobModeMirror || mirrorJob.DestDir != "MyBook/Data/DropboxMirror" || len(mirrorJob.DriveIDs) != 0 {
		t.Fatalf("unexpected seeded mirror job: %+v", mirrorJob)
	}

	// Mirror jobs allow 0 selected drives when saved, but reject empty DestDir (share root protection)
	if _, err := reloaded.UpsertJob(BackupJob{
		ID:        "mirror-root-reject",
		Name:      "Unsafe Root Mirror",
		Mode:      JobModeMirror,
		SourceDir: "/home/markvasey/Dropbox",
		DriveIDs:  []string{"mycloud"},
		DestDir:   "",
	}); err == nil {
		t.Fatalf("expected mirror job with empty DestDir to be rejected")
	}
}

func TestLegacyConfigAutoSeedsMirrorOnce(t *testing.T) {
	dir := t.TempDir()
	legacyJSON := `{
  "drives": [
    {"id": "mycloud", "name": "MyCloud", "host": "MyCloud.local", "port": 445, "protocol": "smb", "defaultShare": "Public"}
  ],
  "jobs": [
    {"id": "dropbox-full", "name": "Dropbox — Full Copy (Additive)", "sourceDir": "/home/markvasey/Dropbox", "driveIds": ["mycloud"], "destDir": "MyBook/Data/Dropbox"}
  ],
  "history": []
}`
	if err := os.WriteFile(filepath.Join(dir, "config.json"), []byte(legacyJSON), 0o600); err != nil {
		t.Fatal(err)
	}

	s1, err := NewStore(dir)
	if err != nil {
		t.Fatalf("NewStore on legacy config failed: %v", err)
	}
	mj, ok := s1.GetJob("dropbox-mirror")
	if !ok || mj.Mode != JobModeMirror || mj.Name != "Dropbox — Full Copy (Mirror)" {
		t.Fatalf("expected legacy config upgrade to auto-seed dropbox-mirror, got ok=%v job=%+v", ok, mj)
	}

	// Deleting dropbox-mirror after seeding must persist across reloads (must not resurrect)
	if err := s1.DeleteJob("dropbox-mirror"); err != nil {
		t.Fatal(err)
	}
	s2, err := NewStore(dir)
	if err != nil {
		t.Fatal(err)
	}
	if _, exists := s2.GetJob("dropbox-mirror"); exists {
		t.Fatalf("deleted mirror job should not be re-seeded after mirrorSeeded=true")
	}
}
