package nas

import (
	"bytes"
	"context"
	"errors"
	"fmt"
	"io"
	"os"
	"os/exec"
	"path/filepath"
	"strings"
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

func TestToSFTPPathAndFastListPerlCmd(t *testing.T) {
	cases := []struct {
		share    string
		rel      string
		wantFull string
		wantRel  string
		wantErr  bool
	}{
		{"", "", "/", "", false},
		{"/", "", "/", "", false},
		{"Data/Public", "Photos/2026", "/Data/Public/Photos/2026", "Photos/2026", false},
		{"/Data/Public/", "/Docs/", "/Data/Public/Docs", "Docs", false},
		{"../etc", "passwd", "", "", true},
		{"Data/../../etc", "", "", "", true},
		{"Data/Public", "../../etc/passwd", "", "", true},
	}
	for _, tc := range cases {
		full, cleanRel, err := toSFTPPath(tc.share, tc.rel)
		if tc.wantErr && err == nil {
			t.Fatalf("toSFTPPath(%q, %q) expected error, got full=%q", tc.share, tc.rel, full)
		}
		if !tc.wantErr && (err != nil || full != tc.wantFull || cleanRel != tc.wantRel) {
			t.Fatalf("toSFTPPath(%q, %q) = (%q, %q, %v), want (%q, %q, nil)",
				tc.share, tc.rel, full, cleanRel, err, tc.wantFull, tc.wantRel)
		}
	}

	if _, err := exec.LookPath("/usr/bin/perl"); err == nil {
		dir := filepath.Join(t.TempDir(), "Mark's Folder")
		if err := os.MkdirAll(filepath.Join(dir, "SubDir"), 0o755); err != nil {
			t.Fatal(err)
		}
		if err := os.MkdirAll(filepath.Join(dir, ".AppleDouble"), 0o755); err != nil {
			t.Fatal(err)
		}
		if err := os.WriteFile(filepath.Join(dir, "note.txt"), []byte("hello"), 0o644); err != nil {
			t.Fatal(err)
		}

		cmd := exec.Command("/bin/sh", "-c", fastListPerlCmd)
		cmd.Stdin = strings.NewReader(dir)
		out, err := cmd.Output()
		if err != nil {
			t.Fatalf("fastListPerlCmd failed: %v", err)
		}
		text := string(out)
		if !strings.Contains(text, "\tSubDir\x00") || !strings.Contains(text, "\tnote.txt\x00") {
			t.Fatalf("fastListPerlCmd output missing expected entries: %q", text)
		}
		if strings.Contains(text, ".AppleDouble") {
			t.Fatalf("fastListPerlCmd failed to filter .AppleDouble: %q", text)
		}
	}
}

func TestLocalDirSessionRejectsShareAndPathTraversal(t *testing.T) {
	root := t.TempDir()
	sess := &LocalDirSession{Root: root}
	ctx := context.Background()

	if _, err := sess.ListDir(ctx, "../outside", ""); err == nil {
		t.Fatal("expected ListDir to reject share traversal")
	}
	if _, err := sess.ListDir(ctx, "Public/../../outside", ""); err == nil {
		t.Fatal("expected ListDir to reject nested share traversal")
	}
	if _, _, err := sess.OpenRead(ctx, "Public", "../../etc/passwd"); err == nil {
		t.Fatal("expected OpenRead to reject relPath traversal")
	}
	if _, err := sess.WriteFile(ctx, "../outside", "pwn.txt", strings.NewReader("x"), time.Time{}, nil); err == nil {
		t.Fatal("expected WriteFile to reject share traversal")
	}
	if err := sess.Remove(ctx, "../outside", "file.txt", false); err == nil {
		t.Fatal("expected Remove to reject share traversal")
	}
	if err := sess.Rename(ctx, "../outside", "a.txt", "b.txt"); err == nil {
		t.Fatal("expected Rename to reject share traversal")
	}
}

func TestIsTransportErrorClassification(t *testing.T) {
	resetErr := errors.New("mkdir MyBook: connection error: read tcp 192.168.1.78:57862->192.168.1.220:445: read: connection reset by peer")
	if !IsTransportError(resetErr) {
		t.Fatalf("expected SMB connection reset to be classified as transport error")
	}
	if !IsTransportError(io.ErrUnexpectedEOF) {
		t.Fatalf("expected ErrUnexpectedEOF to be classified as transport error")
	}
	// Missing file whose name happens to contain "connection reset" must NOT trigger a transport reconnect
	missingErr := fmt.Errorf("stat connection reset notes.txt: %w", os.ErrNotExist)
	if IsTransportError(missingErr) {
		t.Fatalf("expected os.ErrNotExist never to be classified as transport error")
	}
	if IsTransportError(context.Canceled) {
		t.Fatalf("expected context.Canceled never to be classified as transport error")
	}
}



