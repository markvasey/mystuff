# MyNotes

A secure, pure-Rust native Linux desktop notes application (`eframe`/`egui` + embedded SQLite FTS5) for managing notes imported from Evernote `.enex` backups and syncing a mobile-friendly HTML mirror to Dropbox.

## Features

- **3-Pane Native Desktop Layout:**
  - **Collapsible Notebooks Panel (Left):** Virtual **All Notes**, **Recent**, and **Trash** views at the top, followed by collapsible Evernote **Stacks** and unstacked notebooks with live note counts.
  - **Collapsible Notes Panel (Middle):** Instant SQLite FTS5 full-text search (`Ctrl+F`), sort controls, and virtualized 60 FPS scrolling across thousands of notes.
  - **Built-in Editor & Rich Preview (Right):** `Preview`, `Split`, and `Edit` modes with a formatting toolbar (`H1`, `H2`, `Bold`, `Italic`, `Code`, `List`, `Todo`, `Table`, `Link`, `Attach File`), interactive checkboxes, native tables, inline image rendering (bounded LRU cache), attachment management, and auto-save.
- **Full CRUD with Extra Delete Confirmations:**
  - Create, edit, rename, move, and delete notebooks and notes.
  - **Delete Note:** Confirmation modal with soft-delete to Trash (permanent delete requires typing `DELETE`).
  - **Delete Notebook:** High-friction confirmation showing exact note count, offering to move notes to another notebook first or requiring typing the **exact notebook name** to confirm permanent deletion.
  - **Delete Attachment / Empty Trash:** Explicit confirmation modals.
- **Safe Streaming ENEX Importer:**
  - Streams `.enex` exports from `~/Dropbox/MyNotes/enex/` with bounded memory (`quick-xml`), never deserializing Python pickle blobs from `en_backup.db` (reads only the plain `notebooks` SQL table read-only to recover original unsanitized names containing `/` characters).
  - Skips trashed notes and stores original attachments losslessly in `~/.local/share/mynotes/blobs/` (SHA-256 deduplicated).
- **Dropbox Mobile HTML Mirror (`~/Dropbox/MyNotes/Notes/`):**
  - Incrementally syncs self-contained HTML5 files preserving stack/notebook subfolders (`Notes/<Stack>/<Notebook>/<Note>.html`) plus a root `Notes/index.html`.
  - Downscales oversized photos and embeds images inline as `data:` URIs so Dropbox's iPhone HTML preview renders them reliably without external asset failures.
  - Writes PDFs, Office docs, and other files to `_attachments/<note>/` so Dropbox indexes their text and iPhone previews them natively.
- **Automatic Dropbox Data Backup (`~/Dropbox/MyNotes/Backup/`):**
  - Keeps the live SQLite database and blobs fast and lock-free in `~/.local/share/mynotes/`, while automatically backing up a consistent WAL-free SQLite snapshot (`VACUUM INTO`), incremental SHA-256 `blobs/`, and `settings.json` to `~/Dropbox/MyNotes/Backup/` on first launch and after every change.
  - To restore on a new machine, copy `Backup/mynotes.db` and `Backup/blobs/` into `~/.local/share/mynotes/` and `Backup/settings.json` into `~/.config/MyNotes/`.
- **Security-First Design:**
  - `#![forbid(unsafe_code)]` across the crate.
  - Zero network listeners or localhost HTTP ports; 100% offline.
  - Server-grade HTML sanitization (`ammonia`) stripping `<script>`, `<iframe>`, event handlers, and `javascript:` URLs.
  - Strict filename sanitization, SHA-256 blob validation, path-containment checks, atomic file writes, and `0600` settings permissions (`~/.config/MyNotes/settings.json`).

## Build & Run

```bash
# Run test suite
cargo test

# Build & launch GUI (release)
./run.sh --release

# Install desktop / application launcher shortcut
./install-desktop.sh

# Optional CLI operations
./run.sh --import      # Import .enex files into ~/.local/share/mynotes
./run.sh --sync-html   # Full sync HTML mirror to ~/Dropbox/MyNotes/Notes
./run.sh --stats       # Print local DB stats
```

## Keyboard Shortcuts

- `Ctrl+F` — Focus search bar
- `Ctrl+N` — Create new note
- `Ctrl+S` — Save & sync current note immediately
- `Ctrl+1` — Collapse / expand Notebooks panel
- `Ctrl+2` — Collapse / expand Notes list panel
