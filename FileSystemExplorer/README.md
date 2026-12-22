# File System Explorer

A fast, zero-dependency Go application for analyzing local Linux disk capacity, file counts, and directory sizes in an expandable tree starting from `/`.

## Features
- **Drive Selector (Defaults to Main Disk `/`):** Automatically detects mounted local block filesystems from `/proc/mounts` while filtering out virtual/pseudo filesystems (`proc`, `sysfs`, `tmpfs`, `squashfs`).
- **Top Drive Summary Tile:** Displays Total Space, Used Space (`%`), Free Space, Total Scanned Files, Total Folders, Scanned File Size, and filesystem inode usage.
- **Expandable `+` / `−` Folder Tree:**
  - Top-level folders start collapsed (`+`) and expand instantaneously from an in-memory tree index.
  - Every folder row shows **Immediate Files**, **Recursive Files**, **Immediate Size**, and **Recursive Size** with visual share bars.
  - One-click sorting by **Recursive Size ↓**, **Recursive Files ↓** *(great for finding folders packed with thousands of small files)*, **Immediate Files ↓**, **Immediate Size ↓**, or **Name A–Z**.
- **Top 30 Hotspots & Folder Search:** Jump straight to deeply nested large-size or high-file-count folders anywhere on the disk, auto-expanding their parent chain in the tree.
- **Safe Single-Filesystem Traversal:** Stays strictly on the selected filesystem's device ID (`st_dev`, like `du -x`), deduplicates hardlinks (`st_nlink > 1`), never follows symlinks, and skips unreadable root-only folders gracefully without needing `sudo`.

## Quick Start

```bash
cd ~/Dev/mystuff/FileSystemExplorer
./run.sh
```

Listens on `http://127.0.0.1:8096` (so it runs alongside `NASExplorer` on `:8095` without port conflicts).

### Optional flags
- `./run.sh -no-open` — Start server without auto-opening a window.
- `./run.sh -addr 127.0.0.1:9096` — Custom port.
- `./run.sh --install-desktop` — Add **File System Explorer** to your Desktop and Pop!_OS Applications menu.

## Running Tests

```bash
go test -v ./...
```
