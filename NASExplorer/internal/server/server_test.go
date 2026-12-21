package server

import (
	"bytes"
	"context"
	"encoding/json"
	"mime/multipart"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"testing"

	"nasexplorer/internal/config"
	"nasexplorer/internal/nas"
)

func TestServerEndpointsExactAndCaseInsensitive(t *testing.T) {
	cfgDir := t.TempDir()
	nasRoot := t.TempDir()
	srcDir := t.TempDir()

	if err := os.MkdirAll(filepath.Join(nasRoot, "Public", "Docs"), 0o755); err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(filepath.Join(nasRoot, "Public", "Docs", "hello.txt"), []byte("nas-content"), 0o644); err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(filepath.Join(srcDir, "backup-me.txt"), []byte("backup-payload"), 0o644); err != nil {
		t.Fatal(err)
	}

	store, err := config.NewStore(cfgDir)
	if err != nil {
		t.Fatal(err)
	}
	opener := func(_ context.Context, _ config.DriveConfig) (nas.Session, error) {
		return &nas.LocalDirSession{Root: nasRoot}, nil
	}

	srv, err := New(store, opener)
	if err != nil {
		t.Fatal(err)
	}
	defer srv.Close()
	ts := httptest.NewServer(srv.Handler())
	defer ts.Close()

	// 1. Verify exact & case-insensitive /api/health and /API/DRIVES
	for _, path := range []string{"/api/health", "/API/Health", "/api/drives", "/API/DRIVES"} {
		resp, err := http.Get(ts.URL + path)
		if err != nil {
			t.Fatalf("GET %s failed: %v", path, err)
		}
		resp.Body.Close()
		if resp.StatusCode != http.StatusOK {
			t.Fatalf("GET %s status = %d, want 200", path, resp.StatusCode)
		}
	}

	// 2. Browse folder (both exact and mixed-case endpoint)
	for _, url := range []string{
		ts.URL + "/api/browse?driveId=wdmycloud&share=Public&path=Docs",
		ts.URL + "/API/Browse?DriveID=wdmycloud&Share=Public&Path=Docs",
	} {
		resp, err := http.Get(url)
		if err != nil {
			t.Fatal(err)
		}
		var out struct {
			Entries []nas.Entry `json:"entries"`
		}
		if err := json.NewDecoder(resp.Body).Decode(&out); err != nil {
			t.Fatal(err)
		}
		resp.Body.Close()
		if len(out.Entries) != 1 || out.Entries[0].Name != "hello.txt" {
			t.Fatalf("browse %s unexpected entries: %+v", url, out.Entries)
		}
	}

	// 3. Multipart upload
	var body bytes.Buffer
	mw := multipart.NewWriter(&body)
	fw, err := mw.CreateFormFile("files", "uploaded.txt")
	if err != nil {
		t.Fatal(err)
	}
	_, _ = fw.Write([]byte("uploaded-via-api"))
	_ = mw.Close()

	upResp, err := http.Post(ts.URL+"/API/Browse/Upload?driveId=wdmycloud&share=Public&dir=Docs", mw.FormDataContentType(), &body)
	if err != nil {
		t.Fatal(err)
	}
	upResp.Body.Close()
	if upResp.StatusCode != http.StatusOK {
		t.Fatalf("upload returned status %d", upResp.StatusCode)
	}
	gotUploaded, err := os.ReadFile(filepath.Join(nasRoot, "Public", "Docs", "uploaded.txt"))
	if err != nil || string(gotUploaded) != "uploaded-via-api" {
		t.Fatalf("uploaded file mismatch: %q, err=%v", gotUploaded, err)
	}

	// 4. Create multi-drive backup job and run preview via mixed-case URL
	jobPayload, _ := json.Marshal(config.BackupJob{
		ID:        "ci-job",
		Name:      "CI Multi-Drive Additive Backup",
		SourceDir: srcDir,
		DriveIDs:  []string{"mycloud", "wdmycloud"},
		Share:     "Public",
		DestDir:   "MyBook/Data/Dropbox",
	})
	jResp, err := http.Post(ts.URL+"/api/jobs", "application/json", bytes.NewReader(jobPayload))
	if err != nil || jResp.StatusCode != http.StatusOK {
		t.Fatalf("POST /api/jobs failed: status=%v err=%v", jResp.StatusCode, err)
	}
	jResp.Body.Close()

	pReq, _ := json.Marshal(map[string]string{"id": "ci-job"})
	pResp, err := http.Post(ts.URL+"/API/Jobs/Preview", "application/json", bytes.NewReader(pReq))
	if err != nil || pResp.StatusCode != http.StatusOK {
		t.Fatalf("POST /API/Jobs/Preview failed: status=%v err=%v", pResp.StatusCode, err)
	}
	var plan struct {
		NewCount int `json:"newCount"`
		Drives   []struct {
			DriveID  string `json:"driveId"`
			NewCount int    `json:"newCount"`
		} `json:"drives"`
	}
	_ = json.NewDecoder(pResp.Body).Decode(&plan)
	pResp.Body.Close()
	if plan.NewCount != 2 || len(plan.Drives) != 2 {
		t.Fatalf("expected 1 new file per drive across 2 drives (total 2), got %+v", plan)
	}
}
