# 1PasswordViewer

A lightweight, read-only Linux desktop viewer for local 1Password `.opvault` vaults written in Rust (`eframe`/`egui`).

Ports the OpVault decryption, band merging, folder resolution, and field formatting algorithms from `1PasswordCLI`.

## Features

- **Vault Picker & Local JSON Settings:** Remembers vault paths in `~/.config/1PasswordViewer/settings.json` (respecting `$XDG_CONFIG_HOME`, stored with `0600` permissions). Passwords and derived keys are **never** written to disk.
- **Native Folder Browser:** Browse for `.opvault` directories via `zenity` (or `kdialog`) or enter a path manually.
- **Read-Only Local Decryption:** Implements PBKDF2-HMAC-SHA512 key derivation, `opdata01` AES-256-CBC + constant-time HMAC-SHA256 verification, SHA-512 vault key hashing, per-item `k`+`d` decryption, Dropbox conflicted-copy merging, and hierarchical folder resolution.
- **3-Pane Home View:**
  - **Categories Sidebar:** `All Items`, standard 1Password categories with live item counts, and `Archive` (trashed items).
  - **Full-Text AND Search:** Instant live search scoped to the selected category across all decrypted fields (titles, URLs, tags, folders, usernames, notes, section fields, passwords, and password history), supporting `"quoted phrases"`.
  - **Detail Inspector:** Masked passwords/concealed fields with per-field `Show`/`Hide` and `Copy` (with 30-second clipboard auto-clear), clickable URLs, formatted dates and `MM/YYYY` expiries, collapsible Password History, and an optional `Raw JSON` view.
- **Memory Hygiene:** Derived keys (`VaultKeys`) and password buffers are zeroized immediately using `zeroize`; clicking **Lock / Switch Vault** (`Ctrl+L`) wipes decrypted items and clears any active secret from the clipboard.

## Build & Run

Ensure Rust (`$HOME/.cargo/bin`) is on your `PATH`:

```bash
# Run tests
cargo test

# Build & run (release)
./run.sh --release
```

## Keyboard Shortcuts

- `Ctrl+F` — Focus search bar
- `↑` / `↓` — Navigate matching items
- `Ctrl+L` — Lock vault and wipe decrypted data from memory
