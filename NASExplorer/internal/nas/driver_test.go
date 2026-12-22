package nas

import (
	"bytes"
	"context"
	"io"
	"os"
	"path/filepath"
	"testing"
	"time"
)

func TestCleanRelPath(t *testing.T) {
	cases := []struct {
		in      string
		want    string
		wantErr bool
	}{
		{"", "", false},
		{"/", "", false},
		{".", "", false},
		{`\Backups\Dropbox\`, "Backups/Dropbox", false},
		{"/a/b/../c", "a/c", false},
		{"../secret", "", true},
		{"a/../../secret", "", true},
	}
	for _, tc := range cases {
		got, err := CleanRelPath(tc.in)
		if tc.wantErr && err == nil {
			t.Fatalf("CleanRelPath(%q) expected error, got %q", tc.in, got)
		}
		if !tc.wantErr && (err != nil || got != tc.want) {
			t.Fatalf("CleanRelPath(%q) = %q, %v; want %q", tc.in, got, err, tc.want)
		}
	}
}

func TestLocalDirSessionLifecycle(t *testing.T) {
	root := t.TempDir()
	if err := os.MkdirAll(filepath.Join(root, "Public"), 0o755); err != nil {
		t.Fatal(err)
	}
	sess := &LocalDirSession{Root: root}
	ctx := context.Background()

	shares, err := sess.ListShares(ctx)
	if err != nil || len(shares) != 1 || shares[0].Name != "Public" {
		t.Fatalf("unexpected shares: %+v, err=%v", shares, err)
	}

	mtime := time.Date(2026, 6, 1, 10, 30, 0, 0, time.UTC)
	payload := []byte("hello nas explorer")
	written, err := sess.WriteFile(ctx, "Public", "Backups/test.txt", bytes.NewReader(payload), mtime, nil)
	if err != nil || written != int64(len(payload)) {
		t.Fatalf("WriteFile failed: n=%d err=%v", written, err)
	}

	if err := sess.MkdirAll(ctx, "Public", "Backups/AlphaFolder"); err != nil {
		t.Fatalf("MkdirAll: %v", err)
	}

	list, err := sess.ListDir(ctx, "Public", "Backups")
	if err != nil || len(list) != 2 {
		t.Fatalf("ListDir got %+v, err=%v", list, err)
	}
	// Directories must sort before files
	if !list[0].IsDir || list[0].Name != "AlphaFolder" || list[1].Name != "test.txt" {
		t.Fatalf("SortEntries order unexpected: %+v", list)
	}

	rc, ent, err := sess.OpenRead(ctx, "Public", "Backups/test.txt")
	if err != nil {
		t.Fatalf("OpenRead: %v", err)
	}
	got, _ := io.ReadAll(rc)
	rc.Close()
	if !bytes.Equal(got, payload) || !ent.ModTime.Equal(mtime) {
		t.Fatalf("read content or mtime mismatch: got=%q mtime=%v wantMtime=%v", got, ent.ModTime, mtime)
	}
}

func TestSMBLegacyBuildURL(t *testing.T) {
	s := &smbLegacySession{}
	s.cfg.Host = "192.168.1.188"
	s.cfg.Port = 445

	if got := s.buildURL("", ""); got != "smb://192.168.1.188/" {
		t.Fatalf("root buildURL = %q", got)
	}
	if got := s.buildURL("Public", "Shared Pictures/My Photo 1.jpg"); got != "smb://192.168.1.188/Public/Shared%20Pictures/My%20Photo%201.jpg" {
		t.Fatalf("encoded buildURL = %q", got)
	}
}

func TestShellQuoteSingle(t *testing.T) {
	got := shellQuoteSingle(`/Data/Public/Mark's Folder`)
	want := `'/Data/Public/Mark'\''s Folder'`
	if got != want {
		t.Fatalf("shellQuoteSingle = %q, want %q", got, want)
	}
}

func TestToSMBRelPreservesPosixSpecialChars(t *testing.T) {
	in := `Ross House/Order <noreply@boxt.co.uk> | Receipt: 1.eml`
	smbPath, cleanRel, err := toSMBRel(in)
	if err != nil {
		t.Fatalf("toSMBRel returned unexpected error: %v", err)
	}
	if cleanRel != in {
		t.Fatalf("cleanRel = %q, want %q", cleanRel, in)
	}
	wantSMB := `Ross House\Order <noreply@boxt.co.uk> | Receipt: 1.eml`
	if smbPath != wantSMB {
		t.Fatalf("smbPath = %q, want %q", smbPath, wantSMB)
	}
}



