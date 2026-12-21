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
	if len(multiJob.DriveIDs) != 3 {
		t.Fatalf("expected 3 deduplicated DriveIDs, got %+v", multiJob.DriveIDs)
	}
}
