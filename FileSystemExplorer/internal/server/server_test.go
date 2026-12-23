package server

import (
	"bytes"
	"encoding/json"
	"net/http"
	"net/http/httptest"
	"net/url"
	"os"
	"path/filepath"
	"strings"
	"testing"
	"time"

	"filesystemexplorer/internal/mounts"
)

func TestServerExactAndCaseInsensitiveEndpoints(t *testing.T) {
	root := t.TempDir()
	if err := os.MkdirAll(filepath.Join(root, "BigSize", "Nested"), 0o755); err != nil {
		t.Fatal(err)
	}
	if err := os.MkdirAll(filepath.Join(root, "ManyFiles"), 0o755); err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(filepath.Join(root, "BigSize", "Nested", "huge.bin"), bytes.Repeat([]byte("A"), 65536), 0o644); err != nil {
		t.Fatal(err)
	}
	for i := range 8 {
		p := filepath.Join(root, "ManyFiles", "f"+string(rune('0'+i))+".txt")
		if err := os.WriteFile(p, []byte("x"), 0o644); err != nil {
			t.Fatal(err)
		}
	}

	fakeDiscover := func() ([]mounts.DriveInfo, error) {
		info, err := mounts.StatMount(root, "/dev/fake0", "ext4")
		if err != nil {
			return nil, err
		}
		info.IsPrimary = true
		return []mounts.DriveInfo{info}, nil
	}

	srv, err := New(fakeDiscover)
	if err != nil {
		t.Fatal(err)
	}
	defer srv.Close()
	ts := httptest.NewServer(srv.Handler())
	defer ts.Close()

	// 1. Verify exact & case-insensitive /api/health and /API/DRIVES
	for _, p := range []string{"/api/health", "/API/Health", "/api/drives", "/API/DRIVES"} {
		resp, err := http.Get(ts.URL + p)
		if err != nil {
			t.Fatalf("GET %s: %v", p, err)
		}
		resp.Body.Close()
		if resp.StatusCode != http.StatusOK {
			t.Fatalf("GET %s status=%d, want 200", p, resp.StatusCode)
		}
	}

	// 2. Poll /API/Scan/Status until scan is ready
	deadline := time.Now().Add(5 * time.Second)
	for time.Now().Before(deadline) {
		resp, err := http.Get(ts.URL + "/API/Scan/Status?Mount=" + root)
		if err != nil {
			t.Fatal(err)
		}
		var out struct {
			Scan struct {
				Phase        string `json:"phase"`
				ScannedFiles int64  `json:"scannedFiles"`
			} `json:"scan"`
		}
		_ = json.NewDecoder(resp.Body).Decode(&out)
		resp.Body.Close()
		if out.Scan.Phase == "ready" {
			if out.Scan.ScannedFiles != 9 {
				t.Fatalf("expected 9 total files, got %d", out.Scan.ScannedFiles)
			}
			break
		}
		time.Sleep(15 * time.Millisecond)
	}

	// 3. Query /api/tree sorted by recSize vs /API/Tree sorted by recFiles
	respSize, err := http.Get(ts.URL + "/api/tree?mount=" + root + "&sort=recSize")
	if err != nil {
		t.Fatal(err)
	}
	var treeSize struct {
		Ready    bool `json:"ready"`
		Children []struct {
			Name           string `json:"name"`
			ImmediateFiles int64  `json:"immediateFiles"`
			RecursiveFiles int64  `json:"recursiveFiles"`
			ImmediateBytes int64  `json:"immediateBytes"`
			RecursiveBytes int64  `json:"recursiveBytes"`
		} `json:"children"`
	}
	_ = json.NewDecoder(respSize.Body).Decode(&treeSize)
	respSize.Body.Close()
	if !treeSize.Ready || len(treeSize.Children) != 2 || treeSize.Children[0].Name != "BigSize" {
		t.Fatalf("unexpected treeSize: %+v", treeSize)
	}
	if treeSize.Children[0].ImmediateFiles != 0 || treeSize.Children[0].RecursiveFiles != 1 || treeSize.Children[0].RecursiveBytes != 65536 {
		t.Fatalf("unexpected BigSize stats: %+v", treeSize.Children[0])
	}

	respFiles, err := http.Get(ts.URL + "/API/Tree?Mount=" + root + "&Sort=recFiles")
	if err != nil {
		t.Fatal(err)
	}
	var treeFiles struct {
		Children []struct {
			Name           string `json:"name"`
			ImmediateFiles int64  `json:"immediateFiles"`
			RecursiveFiles int64  `json:"recursiveFiles"`
		} `json:"children"`
	}
	_ = json.NewDecoder(respFiles.Body).Decode(&treeFiles)
	respFiles.Body.Close()
	if len(treeFiles.Children) != 2 || treeFiles.Children[0].Name != "ManyFiles" || treeFiles.Children[0].ImmediateFiles != 8 {
		t.Fatalf("unexpected treeFiles: %+v", treeFiles)
	}

	// 4. Reject arbitrary unmounted/undiscovered paths across exact and case-insensitive endpoints
	unmounted := t.TempDir()
	q := url.QueryEscape(unmounted)
	for _, ep := range []string{
		"/api/scan/status?mount=" + q,
		"/API/Scan/Status?Mount=" + q,
		"/api/tree?mount=" + q,
		"/API/Tree?Mount=" + q,
		"/api/hotspots?mount=" + q,
		"/API/Hotspots?Mount=" + q,
		"/api/search?mount=" + q + "&q=test",
		"/API/Search?Mount=" + q + "&Q=test",
	} {
		resp, err := http.Get(ts.URL + ep)
		if err != nil {
			t.Fatalf("GET %s: %v", ep, err)
		}
		resp.Body.Close()
		if resp.StatusCode != http.StatusBadRequest {
			t.Fatalf("GET %s status=%d, want 400 Bad Request", ep, resp.StatusCode)
		}
	}

	for _, ep := range []string{"/api/scan/start", "/API/Scan/Start"} {
		body := strings.NewReader(`{"mount":` + mustJSONString(t, unmounted) + `}`)
		resp, err := http.Post(ts.URL+ep, "application/json", body)
		if err != nil {
			t.Fatalf("POST %s: %v", ep, err)
		}
		resp.Body.Close()
		if resp.StatusCode != http.StatusBadRequest {
			t.Fatalf("POST %s status=%d, want 400 Bad Request", ep, resp.StatusCode)
		}
	}
}

func mustJSONString(t *testing.T, s string) string {
	t.Helper()
	b, err := json.Marshal(s)
	if err != nil {
		t.Fatal(err)
	}
	return string(b)
}
