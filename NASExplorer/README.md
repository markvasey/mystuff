# NAS Explorer

A lightweight, single-binary Go utility for browsing local LAN NAS drives (`MyCloud`, `WD My Cloud`, `Seagate Central`) and running fast incremental backups from read-only local folders such as `~/Dropbox`.

## Features
- **Fast Single-Batch Directory Browsing:** Speaks native **SMB2/SMB3** (`github.com/cloudsoda/go-smb2`), **SFTP** (`github.com/pkg/sftp`, including legacy `OpenSSH_5.6` compatibility for Seagate Central), and **FTP** without GNOME Files' MIME-probing/thumbnail lag.
- **Encrypted Local Credential Vault:** Stores drive usernames and passwords encrypted with **AES-256-GCM** in `~/.config/nasexplorer/` (`0600` permissions) — never inside this Git repository.
- **Read-Only Incremental Backup Engine:**
  - Compares local source folders (e.g. `~/Dropbox/Backups` or `~/Dropbox`) strictly read-only against destination NAS shares using batch remote tree indexing.
  - Supports **Dry-Run Preview** (counts new, updated, and unchanged files before writing), exclude globs (`.dropbox`, `.dropbox.cache`, `*.tmp`), live progress & transfer speed, cancellation, and timestamp preservation.
- **Single Embedded Binary:** The entire HTML/CSS/JS UI is compiled directly into `./nasexplorer` via `embed.FS` and binds strictly to `127.0.0.1:8095`.

## Quick Start

```bash
cd ~/Dev/mystuff/NASExplorer
./run.sh
```

### Optional flags
- `./run.sh -no-open` — Start the server at `http://127.0.0.1:8095` without auto-opening a browser window.
- `./run.sh -addr 127.0.0.1:9000` — Listen on a custom local port.
- `./run.sh --install-desktop` — Add **NAS Explorer** to your Pop!_OS Applications launcher.

## Running Tests

```bash
go test -v ./...
```
