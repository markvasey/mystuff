package scanner

import (
	"context"
	"errors"
	"io/fs"
	"os"
	"path/filepath"
	"runtime"
	"sort"
	"strings"
	"sync"
	"sync/atomic"
	"syscall"
	"time"
)

// Sort field constants for folder ordering.
const (
	SortRecSize  = "recSize"
	SortRecFiles = "recFiles"
	SortImmFiles = "immFiles"
	SortImmSize  = "immSize"
	SortName     = "name"
)

// DirNode holds immediate and recursive file statistics for a single directory.
type DirNode struct {
	Name           string     `json:"name"`
	Path           string     `json:"path"`
	HasChildren    bool       `json:"hasChildren"`
	SubdirCount    int        `json:"subdirCount"`
	ImmediateFiles int64      `json:"immediateFiles"`
	RecursiveFiles int64      `json:"recursiveFiles"`
	ImmediateBytes int64      `json:"immediateBytes"`
	RecursiveBytes int64      `json:"recursiveBytes"`
	RecursiveDirs  int64      `json:"recursiveDirs"`
	AccessDenied   bool       `json:"accessDenied,omitempty"`
	DeniedSubdirs  int64      `json:"deniedSubdirs,omitempty"`
	Children       []*DirNode `json:"-"`
}

// TreeIndex holds the completed in-memory directory tree for one mounted filesystem.
type TreeIndex struct {
	MountPoint   string
	Root         *DirNode
	ByPath       map[string]*DirNode
	ScannedAt    time.Time
	DurationMs   int64
	DeniedDirs   int64
}

// ScanProgress reports live or completed scan status for a mount point.
type ScanProgress struct {
	MountPoint         string    `json:"mountPoint"`
	Phase              string    `json:"phase"` // "idle", "scanning", "ready", "error"
	Running            bool      `json:"running"`
	ScannedFiles       int64     `json:"scannedFiles"`
	ScannedDirs        int64     `json:"scannedDirs"`
	ScannedBytes       int64     `json:"scannedBytes"`
	DeniedDirs         int64     `json:"deniedDirs"`
	ImmediateRootFiles int64     `json:"immediateRootFiles"`
	ImmediateRootBytes int64     `json:"immediateRootBytes"`
	ElapsedMs          int64     `json:"elapsedMs"`
	ScannedAt          time.Time `json:"scannedAt,omitempty"`
	Error              string    `json:"error,omitempty"`
}

type inodeShard struct {
	mu   sync.Mutex
	seen map[uint64]struct{}
}

type scanState struct {
	rootPath     string
	rootDev      uint64
	hasRootDev   bool
	sem          chan struct{}
	wg           sync.WaitGroup
	ctx          context.Context
	inodes       [64]inodeShard
	scannedFiles atomic.Int64
	scannedDirs  atomic.Int64
	scannedBytes atomic.Int64
	deniedDirs   atomic.Int64
}

func (s *scanState) claimInode(ino uint64) bool {
	shard := &s.inodes[ino%64]
	shard.mu.Lock()
	if shard.seen == nil {
		shard.seen = make(map[uint64]struct{})
	}
	_, exists := shard.seen[ino]
	if !exists {
		shard.seen[ino] = struct{}{}
	}
	shard.mu.Unlock()
	return !exists
}

var skipRootPseudoDirs = map[string]bool{
	"/proc": true,
	"/sys":  true,
	"/dev":  true,
	"/run":  true,
}

// ScanFilesystem walks rootPath concurrently without crossing filesystem device boundaries
// or following symlinks, returning a full aggregated TreeIndex.
func ScanFilesystem(ctx context.Context, rootPath string, onProgress func(files, dirs, bytes, denied int64)) (*TreeIndex, error) {
	rootPath = filepath.Clean(rootPath)
	rootInfo, err := os.Lstat(rootPath)
	if err != nil {
		return nil, err
	}
	if !rootInfo.IsDir() {
		return nil, errors.New("target mount path is not a directory")
	}

	workers := runtime.NumCPU() * 2
	if workers < 4 {
		workers = 4
	}
	if workers > 24 {
		workers = 24
	}

	dev, hasDev := statDevice(rootInfo)
	st := &scanState{
		rootPath:   rootPath,
		rootDev:    dev,
		hasRootDev: hasDev,
		sem:        make(chan struct{}, workers),
		ctx:        ctx,
	}

	start := time.Now()
	var stopTicker chan struct{}
	if onProgress != nil {
		stopTicker = make(chan struct{})
		go func() {
			t := time.NewTicker(250 * time.Millisecond)
			defer t.Stop()
			for {
				select {
				case <-t.C:
					onProgress(
						st.scannedFiles.Load(),
						st.scannedDirs.Load(),
						st.scannedBytes.Load(),
						st.deniedDirs.Load(),
					)
				case <-stopTicker:
					return
				}
			}
		}()
	}

	rootName := filepath.Base(rootPath)
	if rootPath == "/" {
		rootName = "/"
	}
	rootNode := &DirNode{
		Name: rootName,
		Path: rootPath,
	}

	st.scannedDirs.Add(1)
	st.walkDir(rootNode)
	st.wg.Wait()

	if stopTicker != nil {
		close(stopTicker)
	}
	if err := ctx.Err(); err != nil {
		return nil, err
	}

	byPath := make(map[string]*DirNode, int(st.scannedDirs.Load())+1)
	aggregateTree(rootNode, byPath)

	return &TreeIndex{
		MountPoint: rootPath,
		Root:       rootNode,
		ByPath:     byPath,
		ScannedAt:  time.Now(),
		DurationMs: time.Since(start).Milliseconds(),
		DeniedDirs: st.deniedDirs.Load(),
	}, nil
}

func (s *scanState) walkDir(node *DirNode) {
	if s.ctx.Err() != nil {
		return
	}
	entries, err := os.ReadDir(node.Path)
	if err != nil {
		node.AccessDenied = true
		s.deniedDirs.Add(1)
		return
	}

	var immFiles int64
	var immBytes int64
	var subdirs []*DirNode

	for _, d := range entries {
		typ := d.Type()
		// Never follow symlinks
		if typ&os.ModeSymlink != 0 {
			continue
		}

		name := d.Name()
		var childPath string
		if node.Path == "/" {
			childPath = "/" + name
			if skipRootPseudoDirs[childPath] {
				continue
			}
		} else {
			childPath = node.Path + "/" + name
		}

		if d.IsDir() {
			info, ierr := d.Info()
			if ierr != nil {
				continue
			}
			// Stay strictly on the same underlying filesystem device (like du -x / ncdu -x)
			if s.hasRootDev {
				if cdev, ok := statDevice(info); ok && cdev != s.rootDev {
					continue
				}
			}
			child := &DirNode{
				Name: name,
				Path: childPath,
			}
			subdirs = append(subdirs, child)
			continue
		}

		// Count all non-directory, non-symlink files (regular files, etc.)
		info, ierr := d.Info()
		if ierr != nil {
			continue
		}
		immFiles++
		sz := allocatedBytes(info)
		if nlink, ino, ok := statHardlink(info); ok && nlink > 1 && ino > 0 {
			if !s.claimInode(ino) {
				sz = 0
			}
		}
		immBytes += sz
	}

	node.ImmediateFiles = immFiles
	node.ImmediateBytes = immBytes
	node.Children = subdirs

	if immFiles > 0 {
		s.scannedFiles.Add(immFiles)
	}
	if immBytes > 0 {
		s.scannedBytes.Add(immBytes)
	}
	if len(subdirs) > 0 {
		s.scannedDirs.Add(int64(len(subdirs)))
	}

	for _, child := range subdirs {
		if s.ctx.Err() != nil {
			return
		}
		c := child
		select {
		case s.sem <- struct{}{}:
			s.wg.Add(1)
			go func() {
				defer func() {
					<-s.sem
					s.wg.Done()
				}()
				s.walkDir(c)
			}()
		default:
			// All worker slots busy: process synchronously in current goroutine (100% deadlock-free).
			s.walkDir(c)
		}
	}
}

func aggregateTree(n *DirNode, byPath map[string]*DirNode) {
	byPath[n.Path] = n
	recFiles := n.ImmediateFiles
	recBytes := n.ImmediateBytes
	recDirs := int64(len(n.Children))
	var denied int64
	if n.AccessDenied {
		denied = 1
	}

	for _, ch := range n.Children {
		aggregateTree(ch, byPath)
		recFiles += ch.RecursiveFiles
		recBytes += ch.RecursiveBytes
		recDirs += ch.RecursiveDirs
		denied += ch.DeniedSubdirs
	}

	n.SubdirCount = len(n.Children)
	n.HasChildren = len(n.Children) > 0
	n.RecursiveFiles = recFiles
	n.RecursiveBytes = recBytes
	n.RecursiveDirs = recDirs
	n.DeniedSubdirs = denied
}

// SortNodes returns a new slice of DirNode copies sorted according to sortBy.
func SortNodes(nodes []*DirNode, sortBy string) []DirNode {
	out := make([]DirNode, len(nodes))
	for i, n := range nodes {
		cp := *n
		cp.Children = nil
		out[i] = cp
	}
	sort.Slice(out, func(i, j int) bool {
		a, b := out[i], out[j]
		switch sortBy {
		case SortRecFiles:
			if a.RecursiveFiles != b.RecursiveFiles {
				return a.RecursiveFiles > b.RecursiveFiles
			}
			if a.RecursiveBytes != b.RecursiveBytes {
				return a.RecursiveBytes > b.RecursiveBytes
			}
		case SortImmFiles:
			if a.ImmediateFiles != b.ImmediateFiles {
				return a.ImmediateFiles > b.ImmediateFiles
			}
			if a.RecursiveFiles != b.RecursiveFiles {
				return a.RecursiveFiles > b.RecursiveFiles
			}
		case SortImmSize:
			if a.ImmediateBytes != b.ImmediateBytes {
				return a.ImmediateBytes > b.ImmediateBytes
			}
			if a.RecursiveBytes != b.RecursiveBytes {
				return a.RecursiveBytes > b.RecursiveBytes
			}
		case SortName:
			la, lb := strings.ToLower(a.Name), strings.ToLower(b.Name)
			if la != lb {
				return la < lb
			}
			return a.Name < b.Name
		default: // SortRecSize
			if a.RecursiveBytes != b.RecursiveBytes {
				return a.RecursiveBytes > b.RecursiveBytes
			}
			if a.RecursiveFiles != b.RecursiveFiles {
				return a.RecursiveFiles > b.RecursiveFiles
			}
		}
		return strings.ToLower(a.Name) < strings.ToLower(b.Name)
	})
	return out
}

// TopHotspots returns the top `limit` directories anywhere under idx.Root ordered by sortBy.
func (idx *TreeIndex) TopHotspots(sortBy string, limit int) []DirNode {
	if idx == nil || idx.Root == nil {
		return nil
	}
	if limit <= 0 {
		limit = 25
	}
	all := make([]*DirNode, 0, len(idx.ByPath))
	for _, n := range idx.ByPath {
		if n == idx.Root {
			continue
		}
		all = append(all, n)
	}
	sorted := SortNodes(all, sortBy)
	if len(sorted) > limit {
		sorted = sorted[:limit]
	}
	return sorted
}

func allocatedBytes(fi fs.FileInfo) int64 {
	if st, ok := fi.Sys().(*syscall.Stat_t); ok && st != nil {
		// Linux stat_t.Blocks is always reported in 512-byte sectors.
		// Using allocated blocks accurately reflects real disk space (preventing sparse files like 1 TiB Docker.raw
		// from inflating folder totals, while capturing true 4 KiB block consumption of millions of tiny files).
		return st.Blocks * 512
	}
	return fi.Size()
}

func statDevice(fi fs.FileInfo) (uint64, bool) {
	if st, ok := fi.Sys().(*syscall.Stat_t); ok && st != nil {
		return uint64(st.Dev), true
	}
	return 0, false
}

func statHardlink(fi fs.FileInfo) (uint64, uint64, bool) {
	if st, ok := fi.Sys().(*syscall.Stat_t); ok && st != nil {
		return uint64(st.Nlink), uint64(st.Ino), true
	}
	return 0, 0, false
}
