package scanner

import (
	"bytes"
	"context"
	"os"
	"path/filepath"
	"testing"
)

func TestScanFilesystemImmediateAndRecursiveCountsAndSparseFiles(t *testing.T) {
	root := t.TempDir()

	// Root direct file: 1 block (4096 bytes)
	mustWrite(t, filepath.Join(root, "root.txt"), 4096)

	// Folder A: 2 immediate files (8192 B each = 16384 B), subfolder A/Sub with 3 files (4096 B each = 12288 B)
	mustMkdir(t, filepath.Join(root, "FolderA", "Sub"))
	mustWrite(t, filepath.Join(root, "FolderA", "a1.bin"), 8192)
	mustWrite(t, filepath.Join(root, "FolderA", "a2.bin"), 8192)
	mustWrite(t, filepath.Join(root, "FolderA", "Sub", "s1.bin"), 4096)
	mustWrite(t, filepath.Join(root, "FolderA", "Sub", "s2.bin"), 4096)
	mustWrite(t, filepath.Join(root, "FolderA", "Sub", "s3.bin"), 4096)

	// Folder B: lots of small files (10 files)
	mustMkdir(t, filepath.Join(root, "FolderB"))
	for i := range 10 {
		mustWrite(t, filepath.Join(root, "FolderB", "tiny_"+string(rune('a'+i))+".txt"), 64)
	}

	// Sparse file (100 MiB apparent size, 0 allocated blocks!) inside FolderB must NOT inflate disk usage by 100 MiB
	sparsePath := filepath.Join(root, "FolderB", "sparse_vm.raw")
	sf, err := os.Create(sparsePath)
	if err != nil {
		t.Fatal(err)
	}
	if err := sf.Truncate(100 * 1024 * 1024); err != nil {
		t.Fatal(err)
	}
	sf.Close()

	// Symlink pointing back to root must NEVER be followed (prevents infinite loops & double counting)
	if err := os.Symlink(root, filepath.Join(root, "FolderB", "loop_link")); err != nil {
		t.Fatal(err)
	}

	// Hardlink inside FolderA should not inflate byte size twice
	if err := os.Link(filepath.Join(root, "FolderA", "a1.bin"), filepath.Join(root, "FolderA", "a1_hardlink.bin")); err != nil {
		t.Fatal(err)
	}

	idx, err := ScanFilesystem(context.Background(), root, nil)
	if err != nil {
		t.Fatalf("ScanFilesystem failed: %v", err)
	}

	// Root totals: 1 (root) + 3 (FolderA incl hardlink) + 3 (Sub) + 11 (FolderB incl sparse) = 18 files
	if idx.Root.ImmediateFiles != 1 || idx.Root.RecursiveFiles != 18 {
		t.Fatalf("unexpected file counts: imm=%d rec=%d (want 1, 18)", idx.Root.ImmediateFiles, idx.Root.RecursiveFiles)
	}

	// Ensure 100 MiB sparse file did NOT inflate RecursiveBytes
	if idx.Root.RecursiveBytes > 1024*1024 {
		t.Fatalf("sparse file inflated RecursiveBytes to %d (expected < 1 MiB)", idx.Root.RecursiveBytes)
	}

	nodeA := idx.ByPath[filepath.Join(root, "FolderA")]
	nodeB := idx.ByPath[filepath.Join(root, "FolderB")]
	if nodeA == nil || nodeB == nil {
		t.Fatal("FolderA or FolderB missing from index")
	}
	if nodeA.ImmediateFiles != 3 || nodeA.RecursiveFiles != 6 {
		t.Fatalf("FolderA files mismatch: imm=%d rec=%d", nodeA.ImmediateFiles, nodeA.RecursiveFiles)
	}

	// Exact additive invariant: Root.RecursiveBytes == Root.ImmediateBytes + FolderA.RecursiveBytes + FolderB.RecursiveBytes
	if idx.Root.RecursiveBytes != idx.Root.ImmediateBytes+nodeA.RecursiveBytes+nodeB.RecursiveBytes {
		t.Fatalf("tree byte sum invariant violated: root=%d != %d + %d + %d",
			idx.Root.RecursiveBytes, idx.Root.ImmediateBytes, nodeA.RecursiveBytes, nodeB.RecursiveBytes)
	}

	// Sorting by Recursive File Count puts FolderB (11 files) before FolderA (6 files)
	byCount := SortNodes(idx.Root.Children, SortRecFiles)
	if byCount[0].Name != "FolderB" || byCount[1].Name != "FolderA" {
		t.Fatalf("SortRecFiles unexpected order: %+v", byCount)
	}
}

func mustMkdir(t *testing.T, p string) {
	t.Helper()
	if err := os.MkdirAll(p, 0o755); err != nil {
		t.Fatal(err)
	}
}

func mustWrite(t *testing.T, p string, size int) {
	t.Helper()
	if err := os.WriteFile(p, bytes.Repeat([]byte("x"), size), 0o644); err != nil {
		t.Fatal(err)
	}
}
