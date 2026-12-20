use crate::backup::{run_backup, BackupProgress};
use crate::db::{
    Attachment, BlobStore, DbStats, NoteDetail, NoteFilter, NoteSummary, NotebookSummary, NotesDb,
    SortOrder, Stack,
};
use crate::html_sync::{
    refresh_root_index, remove_notebook_dir, sync_all_notes, sync_single_note, SyncProgress,
};
use crate::importer::{import_evernote_directory, ImportProgress};
use crate::settings::{AppSettings, EditorMode};
use crate::ui::dialogs::{render_active_dialog, ActiveDialog};
use crate::ui::editor_panel::render_editor_panel;
use crate::ui::image_cache::ImageCache;
use crate::ui::notebooks_panel::render_notebooks_panel;
use crate::ui::notes_panel::render_notes_panel;
use crate::ui::platform::{
    guess_mime_from_path, open_with_system, pick_file_async, pick_folder_async, save_file_async,
    PickerResult,
};
use eframe::egui;
use std::collections::HashSet;
use std::fs;
use std::path::PathBuf;
use std::sync::mpsc::{self, Receiver};
use std::time::{Duration, Instant};

#[derive(Debug, Clone, Copy)]
enum PendingPicker {
    AttachFile,
    ImportDir,
    HtmlSyncDir,
    BackupDir,
}

pub struct MyNotesApp {
    settings: AppSettings,
    settings_path: PathBuf,
    db: NotesDb,
    blobs: BlobStore,

    // Cached sidebar & note list state
    stacks: Vec<Stack>,
    notebooks: Vec<NotebookSummary>,
    notes: Vec<NoteSummary>,
    stats: DbStats,
    collapsed_stacks: HashSet<String>,

    // Selection & search
    selected_filter: NoteFilter,
    search_query: String,
    sort_order: SortOrder,
    search_sort_order: SortOrder,
    focus_search: bool,
    reset_notes_scroll: bool,

    // Active note editor state
    active_note: Option<NoteDetail>,
    draft_title: String,
    draft_body: String,
    draft_notebook_id: String,
    draft_body_edited: bool,
    is_dirty: bool,
    last_edit_time: Option<Instant>,

    // Dialogs & feedback
    active_dialog: Option<ActiveDialog>,
    status_message: Option<String>,
    error_message: Option<String>,

    // Async workers
    import_rx: Option<Receiver<ImportProgress>>,
    import_progress: Option<ImportProgress>,
    sync_rx: Option<Receiver<SyncProgress>>,
    sync_progress: Option<SyncProgress>,
    backup_rx: Option<Receiver<BackupProgress>>,
    backup_status: Option<String>,
    backup_rerun_needed: bool,
    picker_rx: Option<(PendingPicker, Receiver<PickerResult>)>,
    save_att_rx: Option<(Attachment, Receiver<PickerResult>)>,

    // GPU image preview cache
    image_cache: ImageCache,
}

impl MyNotesApp {
    pub fn new(cc: &eframe::CreationContext<'_>) -> Self {
        let (mut settings, settings_path, load_err) = AppSettings::load_default();
        // Always open in Preview mode by default on launch
        settings.editor_mode = EditorMode::Preview;
        apply_theme(&cc.egui_ctx, settings.dark_mode);

        let db = NotesDb::open(settings.db_path()).expect("Failed to open MyNotes SQLite database");
        let blobs = BlobStore::open(settings.blobs_path()).expect("Failed to open blob store");

        let mut app = Self {
            settings,
            settings_path,
            db,
            blobs,
            stacks: Vec::new(),
            notebooks: Vec::new(),
            notes: Vec::new(),
            stats: DbStats::default(),
            collapsed_stacks: HashSet::new(),
            selected_filter: NoteFilter::All,
            search_query: String::new(),
            sort_order: SortOrder::UpdatedDesc,
            search_sort_order: SortOrder::Relevance,
            focus_search: false,
            reset_notes_scroll: false,
            active_note: None,
            draft_title: String::new(),
            draft_body: String::new(),
            draft_notebook_id: String::new(),
            draft_body_edited: false,
            is_dirty: false,
            last_edit_time: None,
            active_dialog: None,
            status_message: None,
            error_message: load_err,
            import_rx: None,
            import_progress: None,
            sync_rx: None,
            sync_progress: None,
            backup_rx: None,
            backup_status: None,
            backup_rerun_needed: false,
            picker_rx: None,
            save_att_rx: None,
            image_cache: ImageCache::new(),
        };

        app.refresh_all_lists();
        if let Some(first_id) = app.notes.first().map(|n| n.id.clone()) {
            app.load_note_into_editor(&first_id);
        }
        // Automatically perform initial Dropbox backup on startup if enabled and not yet backed up
        if app.settings.auto_backup
            && (app.stats.active_notes > 0 || app.stats.trashed_notes > 0)
            && !app.settings.backup_path().join("mynotes.db").is_file()
        {
            app.start_backup();
        }
        app
    }

    fn save_settings(&mut self) {
        if let Err(e) = self.settings.save_to_path(&self.settings_path) {
            self.error_message = Some(e);
        }
    }

    fn refresh_all_lists(&mut self) {
        match self.db.list_stacks() {
            Ok(s) => self.stacks = s,
            Err(e) => self.error_message = Some(e),
        }
        match self.db.list_notebooks() {
            Ok(n) => self.notebooks = n,
            Err(e) => self.error_message = Some(e),
        }
        match self.db.stats() {
            Ok(st) => self.stats = st,
            Err(e) => self.error_message = Some(e),
        }
        self.refresh_notes_list();
    }

    fn refresh_notes_list(&mut self) {
        let effective_sort = if self.search_query.trim().is_empty() {
            self.sort_order
        } else {
            self.search_sort_order
        };
        match self.db.list_notes(
            &self.selected_filter,
            &self.search_query,
            effective_sort,
            self.settings.recent_limit,
        ) {
            Ok(list) => self.notes = list,
            Err(e) => self.error_message = Some(e),
        }
    }

    fn load_note_into_editor(&mut self, note_id: &str) {
        if self.is_dirty {
            self.save_current_note();
        }
        match self.db.get_note(note_id) {
            Ok(Some(note)) => {
                self.draft_title = note.title.clone();
                self.draft_body = note.content_md.clone();
                self.draft_notebook_id = note.notebook_id.clone();
                self.active_note = Some(note);
                self.is_dirty = false;
                self.draft_body_edited = false;
                self.last_edit_time = None;
            }
            Ok(None) => {
                self.active_note = None;
                self.is_dirty = false;
            }
            Err(e) => self.error_message = Some(e),
        }
    }

    fn save_current_note(&mut self) {
        let Some(prev_note) = self.active_note.clone() else {
            return;
        };
        if prev_note.is_deleted {
            return;
        }
        let body_changed = self.draft_body != prev_note.content_md || self.draft_body_edited;
        let prev_loc = Some((
            prev_note.stack_name.clone(),
            prev_note.notebook_name.clone(),
            prev_note.export_filename.clone(),
        ));

        match self.db.update_note(
            &prev_note.id,
            &self.draft_notebook_id,
            &self.draft_title,
            &self.draft_body,
            body_changed,
        ) {
            Ok(updated) => {
                self.active_note = Some(updated.clone());
                self.draft_title = updated.title.clone();
                self.is_dirty = false;
                self.draft_body_edited = false;
                self.last_edit_time = None;
                self.error_message = None;

                if self.settings.auto_sync_html {
                    if let Err(e) = sync_single_note(
                        &self.db,
                        &self.blobs,
                        &self.settings.html_sync_path(),
                        &updated.id,
                        prev_loc,
                        self.settings.max_html_image_width,
                    ) {
                        self.error_message = Some(format!("Saved, but HTML sync failed: {e}"));
                    } else {
                        let _ = refresh_root_index(&self.db, &self.settings.html_sync_path());
                        self.status_message = Some("Saved & synced HTML".to_string());
                    }
                } else {
                    self.status_message = Some("Saved".to_string());
                }
                self.refresh_all_lists();
                self.trigger_auto_backup();
            }
            Err(e) => self.error_message = Some(e),
        }
    }

    fn create_new_note(&mut self) {
        if self.is_dirty {
            self.save_current_note();
        }
        let target_nb_id = match &self.selected_filter {
            NoteFilter::Notebook(id) => Some(id.clone()),
            NoteFilter::Stack(st_id) => self
                .notebooks
                .iter()
                .find(|n| n.stack_id.as_deref() == Some(st_id.as_str()))
                .map(|n| n.id.clone()),
            _ => self.notebooks.first().map(|n| n.id.clone()),
        };

        let nb_id = match target_nb_id {
            Some(id) => id,
            None => match self.db.create_notebook("General", None) {
                Ok(nb) => nb.id,
                Err(e) => {
                    self.error_message = Some(e);
                    return;
                }
            },
        };

        match self.db.create_note(&nb_id, "Untitled Note", "") {
            Ok(note) => {
                if self.settings.auto_sync_html {
                    let _ = sync_single_note(
                        &self.db,
                        &self.blobs,
                        &self.settings.html_sync_path(),
                        &note.id,
                        None,
                        self.settings.max_html_image_width,
                    );
                    let _ = refresh_root_index(&self.db, &self.settings.html_sync_path());
                }
                if matches!(self.selected_filter, NoteFilter::Trash) {
                    self.selected_filter = NoteFilter::Notebook(nb_id);
                }
                self.refresh_all_lists();
                self.load_note_into_editor(&note.id);
                self.status_message = Some("Created new note".to_string());
                self.trigger_auto_backup();
            }
            Err(e) => self.error_message = Some(e),
        }
    }

    fn attach_local_file(&mut self, path: PathBuf) {
        let Some(note) = self.active_note.clone() else {
            return;
        };
        let bytes = match fs::read(&path) {
            Ok(b) => b,
            Err(e) => {
                self.error_message = Some(format!("Failed to read {}: {e}", path.display()));
                return;
            }
        };
        let sha256 = match self.blobs.put_bytes(&bytes) {
            Ok(s) => s,
            Err(e) => {
                self.error_message = Some(e);
                return;
            }
        };
        let filename = path
            .file_name()
            .and_then(|n| n.to_str())
            .unwrap_or("attachment")
            .to_string();
        let mime = guess_mime_from_path(&path);
        let is_img = mime.starts_with("image/");

        match self.db.add_attachment(
            &note.id,
            &sha256,
            None,
            &filename,
            mime,
            bytes.len() as i64,
            None,
            None,
        ) {
            Ok(_) => {
                if is_img {
                    self.draft_body
                        .push_str(&format!("\n\n![{filename}](attachment://{sha256})\n"));
                } else {
                    self.draft_body
                        .push_str(&format!("\n\n[📎 {filename}](attachment://{sha256})\n"));
                }
                self.draft_body_edited = true;
                self.is_dirty = true;
                self.save_current_note();
                self.status_message = Some(format!("Attached {filename}"));
            }
            Err(e) => self.error_message = Some(e),
        }
    }

    fn open_attachment_in_system(&mut self, sha256: &str) {
        let att_name = self
            .active_note
            .as_ref()
            .and_then(|n| n.attachments.iter().find(|a| a.sha256 == sha256))
            .map(|a| a.filename.clone())
            .unwrap_or_else(|| "attachment".to_string());

        let bytes = match self.blobs.get_bytes(sha256) {
            Ok(b) => b,
            Err(e) => {
                self.error_message = Some(e);
                return;
            }
        };

        // Write to a user-private temp preview path with original filename/extension so xdg-open chooses the right viewer
        let preview_dir = std::env::temp_dir().join("mynotes_preview");
        let _ = fs::create_dir_all(&preview_dir);
        let safe_name = crate::html_sync::paths::sanitize_attachment_filename(&att_name);
        let target = preview_dir.join(format!("{}_{safe_name}", &sha256[..8]));
        if let Err(e) = fs::write(&target, &bytes) {
            self.error_message = Some(format!("Failed to write temp preview: {e}"));
            return;
        }
        if let Err(e) = open_with_system(&target.to_string_lossy()) {
            self.error_message = Some(e);
        }
    }

    fn open_current_note_html(&mut self) {
        if self.is_dirty {
            self.save_current_note();
        }
        let Some(ref note) = self.active_note else {
            return;
        };
        match sync_single_note(
            &self.db,
            &self.blobs,
            &self.settings.html_sync_path(),
            &note.id,
            None,
            self.settings.max_html_image_width,
        ) {
            Ok(Some(path)) => {
                if let Err(e) = open_with_system(&path.to_string_lossy()) {
                    self.error_message = Some(e);
                }
            }
            Ok(None) => self.error_message = Some("Note is in Trash and not exported.".to_string()),
            Err(e) => self.error_message = Some(e),
        }
    }

    fn start_import(&mut self, clean_first: bool) {
        if self.import_rx.is_some() || self.sync_rx.is_some() {
            return;
        }
        if self.is_dirty {
            self.save_current_note();
        }

        let import_dir = self.settings.import_path();
        let db_path = self.settings.db_path();
        let blobs_path = self.settings.blobs_path();
        let (tx, rx) = mpsc::channel();
        self.import_rx = Some(rx);
        self.import_progress = Some(ImportProgress {
            files_done: 0,
            total_files: 0,
            notes_imported: 0,
            attachments_imported: 0,
            current_notebook: "Starting import...".to_string(),
            finished: false,
            error: None,
        });
        self.error_message = None;

        std::thread::spawn(move || {
            let run = (|| -> Result<crate::importer::ImportSummary, String> {
                let mut db = NotesDb::open(&db_path)?;
                let blobs = BlobStore::open(&blobs_path)?;
                if clean_first {
                    db.clear_all_content()?;
                }
                import_evernote_directory(&import_dir, &mut db, &blobs, Some(&tx))
            })();
            if let Err(e) = run {
                let _ = tx.send(ImportProgress {
                    files_done: 0,
                    total_files: 0,
                    notes_imported: 0,
                    attachments_imported: 0,
                    current_notebook: String::new(),
                    finished: true,
                    error: Some(e),
                });
            }
        });
    }

    fn trigger_auto_backup(&mut self) {
        if self.settings.auto_backup {
            self.start_backup();
        }
    }

    fn start_backup(&mut self) {
        if self.backup_rx.is_some() {
            self.backup_rerun_needed = true;
            return;
        }
        if self.import_rx.is_some() {
            return;
        }

        let db_path = self.settings.db_path();
        let blobs_path = self.settings.blobs_path();
        let settings_path = self.settings_path.clone();
        let backup_dir = self.settings.backup_path();
        let (tx, rx) = mpsc::channel();
        self.backup_rx = Some(rx);
        self.backup_status = Some("Backing up to Dropbox...".to_string());

        std::thread::spawn(move || {
            if let Err(e) = run_backup(&db_path, &blobs_path, &settings_path, &backup_dir, Some(&tx))
            {
                let _ = tx.send(BackupProgress {
                    message: String::new(),
                    finished: true,
                    summary: None,
                    error: Some(e),
                });
            }
        });
    }

    fn start_html_sync(&mut self, force_full: bool) {
        if self.import_rx.is_some() || self.sync_rx.is_some() {
            return;
        }
        if self.is_dirty {
            self.save_current_note();
        }

        let db_path = self.settings.db_path();
        let blobs_path = self.settings.blobs_path();
        let sync_dir = self.settings.html_sync_path();
        let max_img_w = self.settings.max_html_image_width;

        let (tx, rx) = mpsc::channel();
        self.sync_rx = Some(rx);
        self.sync_progress = Some(SyncProgress {
            notes_done: 0,
            total_notes: 0,
            notes_written: 0,
            notes_skipped: 0,
            current_note: if force_full {
                "Rebuilding all HTML...".to_string()
            } else {
                "Checking for changes...".to_string()
            },
            finished: false,
            error: None,
        });
        self.error_message = None;

        std::thread::spawn(move || {
            let run = (|| -> Result<crate::html_sync::SyncSummary, String> {
                let db = NotesDb::open(&db_path)?;
                let blobs = BlobStore::open(&blobs_path)?;
                sync_all_notes(&db, &blobs, &sync_dir, max_img_w, force_full, Some(&tx))
            })();
            if let Err(e) = run {
                let _ = tx.send(SyncProgress {
                    notes_done: 0,
                    total_notes: 0,
                    notes_written: 0,
                    notes_skipped: 0,
                    current_note: String::new(),
                    finished: true,
                    error: Some(e),
                });
            }
        });
    }

    fn poll_background_tasks(&mut self, ctx: &egui::Context) {
        self.image_cache.poll(ctx);

        // Auto-save debounce (1.5s after last keystroke)
        if self.is_dirty {
            if let Some(t) = self.last_edit_time {
                if t.elapsed() >= Duration::from_millis(1500) {
                    self.save_current_note();
                } else {
                    ctx.request_repaint_after(Duration::from_millis(250));
                }
            }
        }

        // Poll import worker
        if let Some(ref rx) = self.import_rx {
            let mut latest = None;
            while let Ok(p) = rx.try_recv() {
                latest = Some(p);
            }
            if let Some(p) = latest {
                let finished = p.finished;
                if let Some(ref err) = p.error {
                    self.error_message = Some(format!("Import failed: {err}"));
                } else if finished {
                    self.status_message = Some(format!(
                        "Imported {} notes and {} attachments across {} notebooks",
                        p.notes_imported, p.attachments_imported, p.total_files
                    ));
                }
                self.import_progress = Some(p);
                if finished {
                    self.import_rx = None;
                    self.import_progress = None;
                    self.refresh_all_lists();
                    if self.active_note.is_none() {
                        if let Some(first) = self.notes.first().map(|n| n.id.clone()) {
                            self.load_note_into_editor(&first);
                        }
                    }
                    self.trigger_auto_backup();
                }
            }
            if self.import_rx.is_some() {
                ctx.request_repaint_after(Duration::from_millis(100));
            }
        }

        // Poll full sync worker
        if let Some(ref rx) = self.sync_rx {
            let mut latest = None;
            while let Ok(p) = rx.try_recv() {
                latest = Some(p);
            }
            if let Some(p) = latest {
                let finished = p.finished;
                if let Some(ref err) = p.error {
                    self.error_message = Some(format!("HTML sync failed: {err}"));
                } else if finished {
                    self.status_message = Some(format!(
                        "HTML sync complete: {} updated, {} unchanged skipped",
                        p.notes_written, p.notes_skipped
                    ));
                }
                self.sync_progress = Some(p);
                if finished {
                    let had_writes = self
                        .sync_progress
                        .as_ref()
                        .is_some_and(|sp| sp.notes_written > 0 && sp.error.is_none());
                    self.sync_rx = None;
                    self.sync_progress = None;
                    self.refresh_all_lists();
                    if had_writes {
                        self.trigger_auto_backup();
                    }
                }
            }
            if self.sync_rx.is_some() {
                ctx.request_repaint_after(Duration::from_millis(100));
            }
        }

        // Poll backup worker
        if let Some(ref rx) = self.backup_rx {
            let mut latest = None;
            while let Ok(p) = rx.try_recv() {
                latest = Some(p);
            }
            if let Some(p) = latest {
                if p.finished {
                    self.backup_rx = None;
                    self.backup_status = None;
                    if let Some(err) = p.error {
                        self.error_message = Some(format!("Dropbox backup failed: {err}"));
                    } else if let Some(sum) = p.summary {
                        self.status_message = Some(if sum.blobs_copied > 0 {
                            format!(
                                "Backed up DB & {} new attachment(s) ({} unchanged) to Dropbox",
                                sum.blobs_copied, sum.blobs_skipped
                            )
                        } else {
                            "Backed up DB & settings to Dropbox".to_string()
                        });
                    }
                    if self.backup_rerun_needed {
                        self.backup_rerun_needed = false;
                        self.start_backup();
                    }
                } else {
                    self.backup_status = Some(p.message);
                }
            }
            if self.backup_rx.is_some() {
                ctx.request_repaint_after(Duration::from_millis(120));
            }
        }

        // Poll file/folder picker
        if let Some((kind, ref rx)) = self.picker_rx {
            if let Ok(res) = rx.try_recv() {
                let kind = kind;
                self.picker_rx = None;
                match res {
                    PickerResult::Selected(path) => match kind {
                        PendingPicker::AttachFile => self.attach_local_file(path),
                        PendingPicker::ImportDir => {
                            if let Some(ActiveDialog::Settings {
                                ref mut import_dir, ..
                            }) = self.active_dialog
                            {
                                *import_dir = path.to_string_lossy().to_string();
                            }
                        }
                        PendingPicker::HtmlSyncDir => {
                            if let Some(ActiveDialog::Settings {
                                ref mut html_sync_dir,
                                ..
                            }) = self.active_dialog
                            {
                                *html_sync_dir = path.to_string_lossy().to_string();
                            }
                        }
                        PendingPicker::BackupDir => {
                            if let Some(ActiveDialog::Settings {
                                ref mut backup_dir,
                                ..
                            }) = self.active_dialog
                            {
                                *backup_dir = path.to_string_lossy().to_string();
                            }
                        }
                    },
                    PickerResult::Cancelled => {}
                    PickerResult::Error(e) => self.error_message = Some(e),
                }
            } else {
                ctx.request_repaint_after(Duration::from_millis(100));
            }
        }

        // Poll save-attachment-copy picker
        if let Some((ref att, ref rx)) = self.save_att_rx {
            if let Ok(res) = rx.try_recv() {
                let att = att.clone();
                self.save_att_rx = None;
                match res {
                    PickerResult::Selected(dest) => match self.blobs.get_bytes(&att.sha256) {
                        Ok(bytes) => match fs::write(&dest, bytes) {
                            Ok(()) => {
                                self.status_message =
                                    Some(format!("Saved attachment to {}", dest.display()));
                            }
                            Err(e) => {
                                self.error_message = Some(format!("Failed to save file: {e}"));
                            }
                        },
                        Err(e) => self.error_message = Some(e),
                    },
                    PickerResult::Cancelled => {}
                    PickerResult::Error(e) => self.error_message = Some(e),
                }
            } else {
                ctx.request_repaint_after(Duration::from_millis(100));
            }
        }
    }

    fn current_filter_label(&self) -> String {
        match &self.selected_filter {
            NoteFilter::All => "All Notes".to_string(),
            NoteFilter::Recent => "Recent".to_string(),
            NoteFilter::Trash => "Trash".to_string(),
            NoteFilter::Stack(st_id) => self
                .stacks
                .iter()
                .find(|s| s.id == *st_id)
                .map(|s| s.name.clone())
                .unwrap_or_else(|| "Stack".to_string()),
            NoteFilter::Notebook(nb_id) => self
                .notebooks
                .iter()
                .find(|n| n.id == *nb_id)
                .map(|n| n.name.clone())
                .unwrap_or_else(|| "Notebook".to_string()),
        }
    }
}

impl Drop for MyNotesApp {
    fn drop(&mut self) {
        if self.is_dirty {
            self.save_current_note();
        }
        if self.settings.auto_backup && self.backup_rerun_needed {
            let _ = run_backup(
                &self.settings.db_path(),
                &self.settings.blobs_path(),
                &self.settings_path,
                &self.settings.backup_path(),
                None,
            );
        }
    }
}

fn apply_theme(ctx: &egui::Context, dark_mode: bool) {
    if dark_mode {
        ctx.set_visuals(egui::Visuals::dark());
    } else {
        ctx.set_visuals(egui::Visuals::light());
    }
}

impl eframe::App for MyNotesApp {
    fn update(&mut self, ctx: &egui::Context, _frame: &mut eframe::Frame) {
        self.poll_background_tasks(ctx);

        // Global keyboard shortcuts (when no modal dialog is open)
        if self.active_dialog.is_none() {
            if ctx.input(|i| i.modifiers.command && i.key_pressed(egui::Key::F)) {
                self.settings.show_notes_panel = true;
                self.focus_search = true;
            }
            if ctx.input(|i| i.modifiers.command && i.key_pressed(egui::Key::S)) && self.is_dirty {
                self.save_current_note();
            }
            if ctx.input(|i| i.modifiers.command && i.key_pressed(egui::Key::N)) {
                self.create_new_note();
            }
            if ctx.input(|i| i.modifiers.command && i.key_pressed(egui::Key::Num1)) {
                self.settings.show_notebooks_panel = !self.settings.show_notebooks_panel;
                self.save_settings();
            }
            if ctx.input(|i| i.modifiers.command && i.key_pressed(egui::Key::Num2)) {
                self.settings.show_notes_panel = !self.settings.show_notes_panel;
                self.save_settings();
            }
        }

        let busy = self.import_rx.is_some() || self.sync_rx.is_some();

        // Top Toolbar
        egui::TopBottomPanel::top("top_toolbar").show(ctx, |ui| {
            ui.add_space(4.0);
            ui.horizontal(|ui| {
                ui.strong("MyNotes");
                ui.separator();

                let nb_toggle_lbl = if self.settings.show_notebooks_panel {
                    "◧ Notebooks"
                } else {
                    "▸ Notebooks"
                };
                if ui
                    .selectable_label(self.settings.show_notebooks_panel, nb_toggle_lbl)
                    .on_hover_text("Toggle Notebooks panel (Ctrl+1)")
                    .clicked()
                {
                    self.settings.show_notebooks_panel = !self.settings.show_notebooks_panel;
                    self.save_settings();
                }

                let notes_toggle_lbl = if self.settings.show_notes_panel {
                    "◧ Notes"
                } else {
                    "▸ Notes"
                };
                if ui
                    .selectable_label(self.settings.show_notes_panel, notes_toggle_lbl)
                    .on_hover_text("Toggle Notes list panel (Ctrl+2)")
                    .clicked()
                {
                    self.settings.show_notes_panel = !self.settings.show_notes_panel;
                    self.save_settings();
                }

                ui.separator();

                if ui
                    .button("+ New Note")
                    .on_hover_text("Create a new note (Ctrl+N)")
                    .clicked()
                {
                    self.create_new_note();
                }

                ui.with_layout(egui::Layout::right_to_left(egui::Align::Center), |ui| {
                    let theme_label = if self.settings.dark_mode {
                        "☀ Light"
                    } else {
                        "🌙 Dark"
                    };
                    if ui.button(theme_label).clicked() {
                        self.settings.dark_mode = !self.settings.dark_mode;
                        apply_theme(ctx, self.settings.dark_mode);
                        self.save_settings();
                    }

                    if ui.button("⚙ Settings / Import").clicked() {
                        self.active_dialog = Some(ActiveDialog::settings_from(&self.settings));
                    }

                    if ui
                        .add_enabled(!busy, egui::Button::new("🔄 Sync HTML"))
                        .on_hover_text(format!(
                            "Incremental HTML sync to {} (skips unchanged notes)",
                            self.settings.html_sync_dir
                        ))
                        .clicked()
                    {
                        self.start_html_sync(false);
                    }
                });
            });
            ui.add_space(4.0);
        });

        // Bottom Status Bar (with progress bars during import or full sync)
        egui::TopBottomPanel::bottom("status_bar").show(ctx, |ui| {
            ui.horizontal(|ui| {
                ui.label(
                    egui::RichText::new(format!(
                        "{} notes · {} notebooks · {} attachments",
                        self.stats.active_notes, self.stats.notebooks, self.stats.attachments
                    ))
                    .small()
                    .weak(),
                );

                if let Some(ref prog) = self.import_progress {
                    ui.separator();
                    let frac = if prog.total_files > 0 {
                        prog.files_done as f32 / prog.total_files as f32
                    } else {
                        0.0
                    };
                    ui.add(
                        egui::ProgressBar::new(frac)
                            .desired_width(180.0)
                            .text(format!(
                                "Importing {}/{} ({} notes)",
                                prog.files_done, prog.total_files, prog.notes_imported
                            )),
                    );
                    ui.label(egui::RichText::new(&prog.current_notebook).small().weak());
                } else if let Some(ref prog) = self.sync_progress {
                    ui.separator();
                    let frac = if prog.total_notes > 0 {
                        prog.notes_done as f32 / prog.total_notes as f32
                    } else {
                        0.0
                    };
                    ui.add(
                        egui::ProgressBar::new(frac)
                            .desired_width(180.0)
                            .text(format!("Syncing HTML {}/{}", prog.notes_done, prog.total_notes)),
                    );
                    ui.label(egui::RichText::new(&prog.current_note).small().weak());
                } else if let Some(ref bmsg) = self.backup_status {
                    ui.separator();
                    ui.spinner();
                    ui.label(egui::RichText::new(bmsg).small());
                } else if let Some(ref err) = self.error_message {
                    ui.separator();
                    ui.colored_label(egui::Color32::from_rgb(225, 90, 90), err);
                    if ui.small_button("✕").clicked() {
                        self.error_message = None;
                    }
                } else if let Some(ref msg) = self.status_message {
                    ui.separator();
                    ui.label(egui::RichText::new(msg).small());
                }
            });
        });

        // Panel 1 (Left, Collapsible): Notebooks
        if self.settings.show_notebooks_panel {
            let nb_act = render_notebooks_panel(
                ctx,
                &self.notebooks,
                &self.stats,
                self.settings.recent_limit,
                &self.selected_filter,
                &mut self.collapsed_stacks,
            );
            if nb_act.collapse_requested {
                self.settings.show_notebooks_panel = false;
                self.save_settings();
            }
            if let Some(new_filter) = nb_act.filter_changed {
                self.selected_filter = new_filter;
                self.reset_notes_scroll = true;
                self.refresh_notes_list();
                if let Some(first) = self.notes.first().map(|n| n.id.clone()) {
                    self.load_note_into_editor(&first);
                } else {
                    if self.is_dirty {
                        self.save_current_note();
                    }
                    self.active_note = None;
                }
            }
            if nb_act.create_notebook_requested {
                self.active_dialog = Some(ActiveDialog::CreateNotebook {
                    name: String::new(),
                    stack: String::new(),
                    error: None,
                });
            }
            if let Some(nb_id) = nb_act.edit_notebook_requested {
                if let Some(nb) = self.notebooks.iter().find(|n| n.id == nb_id) {
                    self.active_dialog = Some(ActiveDialog::EditNotebook {
                        notebook_id: nb.id.clone(),
                        old_name: nb.name.clone(),
                        old_stack: nb.stack_name.clone(),
                        name: nb.name.clone(),
                        stack: nb.stack_name.clone().unwrap_or_default(),
                        error: None,
                    });
                }
            }
            if let Some(nb_id) = nb_act.delete_notebook_requested {
                if let Some(nb) = self.notebooks.iter().find(|n| n.id == nb_id) {
                    self.active_dialog = Some(ActiveDialog::DeleteNotebookConfirm {
                        notebook_id: nb.id.clone(),
                        notebook_name: nb.name.clone(),
                        stack_name: nb.stack_name.clone(),
                        note_count: nb.note_count,
                        move_instead_of_delete: nb.note_count > 0 && self.notebooks.len() > 1,
                        move_target_id: None,
                        typed_name: String::new(),
                    });
                }
            }
            if nb_act.empty_trash_requested && self.stats.trashed_notes > 0 {
                self.active_dialog = Some(ActiveDialog::EmptyTrashConfirm {
                    trashed_count: self.stats.trashed_notes,
                    typed_confirm: String::new(),
                });
            }
        }

        // Panel 2 (Middle, Collapsible): Notes List
        if self.settings.show_notes_panel {
            let header = self.current_filter_label();
            let active_id = self.active_note.as_ref().map(|n| n.id.clone());
            let list_act = render_notes_panel(
                ctx,
                &header,
                &self.notes,
                &self.selected_filter,
                active_id.as_deref(),
                &mut self.search_query,
                &mut self.sort_order,
                &mut self.search_sort_order,
                &mut self.focus_search,
                &mut self.reset_notes_scroll,
            );
            if list_act.collapse_requested {
                self.settings.show_notes_panel = false;
                self.save_settings();
            }
            if list_act.search_changed || list_act.sort_changed {
                self.reset_notes_scroll = true;
                self.refresh_notes_list();
                if self.active_note.is_none() {
                    if let Some(first) = self.notes.first().map(|n| n.id.clone()) {
                        self.load_note_into_editor(&first);
                    }
                }
                ctx.request_repaint();
            }
            if list_act.create_note_requested {
                self.create_new_note();
            }
            if let Some(note_id) = list_act.select_note_id {
                self.load_note_into_editor(&note_id);
            }
        }

        // Panel 3 (Right, Larger): Built-in Editor & Rich Viewer
        let db_is_empty = self.stats.active_notes == 0 && self.stats.trashed_notes == 0;
        let import_dir_exists = self.settings.import_path().join("enex").is_dir()
            || self.settings.import_path().is_dir();

        let ed_act = render_editor_panel(
            ctx,
            self.active_note.as_ref(),
            &mut self.draft_title,
            &mut self.draft_body,
            &mut self.draft_notebook_id,
            self.is_dirty,
            self.settings.editor_mode,
            &self.notebooks,
            &self.blobs,
            &mut self.image_cache,
            db_is_empty,
            import_dir_exists,
        );

        if ed_act.dirty_marked {
            self.is_dirty = true;
            self.draft_body_edited = true;
            self.last_edit_time = Some(Instant::now());
        }
        if ed_act.notebook_changed.is_some() {
            self.is_dirty = true;
            self.save_current_note();
        }
        if ed_act.save_requested {
            self.save_current_note();
        }
        if let Some(mode) = ed_act.editor_mode_changed {
            self.settings.editor_mode = mode;
            self.save_settings();
        }
        if ed_act.delete_note_requested {
            if let Some(ref note) = self.active_note {
                self.active_dialog = Some(ActiveDialog::DeleteNoteConfirm {
                    note_id: note.id.clone(),
                    title: note.title.clone(),
                    notebook_name: note.notebook_name.clone(),
                    attachment_count: note.attachments.len(),
                    permanent: false,
                    typed_confirm: String::new(),
                });
            }
        }
        if ed_act.permanent_delete_requested {
            if let Some(ref note) = self.active_note {
                self.active_dialog = Some(ActiveDialog::DeleteNoteConfirm {
                    note_id: note.id.clone(),
                    title: note.title.clone(),
                    notebook_name: note.notebook_name.clone(),
                    attachment_count: note.attachments.len(),
                    permanent: true,
                    typed_confirm: String::new(),
                });
            }
        }
        if ed_act.restore_note_requested {
            if let Some(note_id) = self.active_note.as_ref().map(|n| n.id.clone()) {
                match self.db.restore_note(&note_id) {
                    Ok(()) => {
                        if self.settings.auto_sync_html {
                            let _ = sync_single_note(
                                &self.db,
                                &self.blobs,
                                &self.settings.html_sync_path(),
                                &note_id,
                                None,
                                self.settings.max_html_image_width,
                            );
                            let _ = refresh_root_index(&self.db, &self.settings.html_sync_path());
                        }
                        self.refresh_all_lists();
                        self.load_note_into_editor(&note_id);
                        self.status_message = Some("Note restored from Trash".to_string());
                        self.trigger_auto_backup();
                    }
                    Err(e) => self.error_message = Some(e),
                }
            }
        }
        if ed_act.attach_file_requested {
            self.picker_rx = Some((
                PendingPicker::AttachFile,
                pick_file_async("Select File to Attach".to_string(), None),
            ));
        }
        if let Some(sha) = ed_act.open_attachment_sha {
            self.open_attachment_in_system(&sha);
        }
        if let Some(att) = ed_act.save_attachment_copy {
            let rx = save_file_async("Save Attachment Copy".to_string(), att.filename.clone());
            self.save_att_rx = Some((att, rx));
        }
        if let Some(att) = ed_act.delete_attachment_requested {
            self.active_dialog = Some(ActiveDialog::DeleteAttachmentConfirm { attachment: att });
        }
        if ed_act.open_html_requested {
            self.open_current_note_html();
        }
        if let Some(url) = ed_act.open_url {
            if let Err(e) = open_with_system(&url) {
                self.error_message = Some(e);
            }
        }
        if ed_act.create_note_requested {
            self.create_new_note();
        }
        if ed_act.import_requested {
            self.start_import(false);
        }

        // Modal Dialogs
        if let Some(mut dlg) = self.active_dialog.take() {
            let outcome =
                render_active_dialog(ctx, &mut dlg, &self.stacks, &self.notebooks, busy);
            let mut keep_open = !outcome.close_dialog;

            if let Some((name, stack)) = outcome.create_notebook {
                match self.db.create_notebook(&name, stack.as_deref()) {
                    Ok(nb) => {
                        self.refresh_all_lists();
                        self.selected_filter = NoteFilter::Notebook(nb.id);
                        self.refresh_notes_list();
                        self.status_message = Some(format!("Created notebook '{}'", nb.name));
                        self.trigger_auto_backup();
                        keep_open = false;
                    }
                    Err(e) => {
                        if let ActiveDialog::CreateNotebook { ref mut error, .. } = dlg {
                            *error = Some(e);
                        }
                        keep_open = true;
                    }
                }
            }

            if let Some((id, old_stack, old_name, new_name, new_stack)) = outcome.update_notebook {
                match self.db.update_notebook(&id, &new_name, new_stack.as_deref()) {
                    Ok(updated_nb) => {
                        if self.settings.auto_sync_html {
                            let _ = remove_notebook_dir(
                                &self.settings.html_sync_path(),
                                old_stack.as_deref(),
                                &old_name,
                            );
                            if let Ok(nids) = self.db.list_active_note_ids_in_notebook(&updated_nb.id)
                            {
                                for nid in nids {
                                    let _ = sync_single_note(
                                        &self.db,
                                        &self.blobs,
                                        &self.settings.html_sync_path(),
                                        &nid,
                                        None,
                                        self.settings.max_html_image_width,
                                    );
                                }
                            }
                            let _ = refresh_root_index(&self.db, &self.settings.html_sync_path());
                        }
                        self.refresh_all_lists();
                        if let Some(ref cur) = self.active_note {
                            let cur_id = cur.id.clone();
                            self.load_note_into_editor(&cur_id);
                        }
                        self.status_message =
                            Some(format!("Updated notebook '{}'", updated_nb.name));
                        self.trigger_auto_backup();
                        keep_open = false;
                    }
                    Err(e) => {
                        if let ActiveDialog::EditNotebook { ref mut error, .. } = dlg {
                            *error = Some(e);
                        }
                        keep_open = true;
                    }
                }
            }

            if let Some(note_id) = outcome.confirm_soft_delete_note {
                let prev = self.db.get_note(&note_id).ok().flatten();
                match self.db.soft_delete_note(&note_id) {
                    Ok(()) => {
                        if self.settings.auto_sync_html {
                            if let Some(n) = prev {
                                let _ = sync_single_note(
                                    &self.db,
                                    &self.blobs,
                                    &self.settings.html_sync_path(),
                                    &note_id,
                                    Some((n.stack_name, n.notebook_name, n.export_filename)),
                                    self.settings.max_html_image_width,
                                );
                                let _ =
                                    refresh_root_index(&self.db, &self.settings.html_sync_path());
                            }
                        }
                        self.is_dirty = false;
                        self.active_note = None;
                        self.refresh_all_lists();
                        if let Some(first) = self.notes.first().map(|n| n.id.clone()) {
                            self.load_note_into_editor(&first);
                        }
                        self.status_message = Some("Moved note to Trash".to_string());
                        self.trigger_auto_backup();
                    }
                    Err(e) => self.error_message = Some(e),
                }
            }

            if let Some(note_id) = outcome.confirm_permanent_delete_note {
                match self.db.permanently_delete_note(&note_id) {
                    Ok(()) => {
                        self.is_dirty = false;
                        self.active_note = None;
                        self.refresh_all_lists();
                        if let Some(first) = self.notes.first().map(|n| n.id.clone()) {
                            self.load_note_into_editor(&first);
                        }
                        self.status_message = Some("Note permanently deleted".to_string());
                        self.trigger_auto_backup();
                    }
                    Err(e) => self.error_message = Some(e),
                }
            }

            if let Some((nb_id, move_target)) = outcome.confirm_delete_notebook {
                let old_nb = self.db.get_notebook(&nb_id).ok().flatten();
                match self.db.delete_notebook(&nb_id, move_target.as_deref()) {
                    Ok(count) => {
                        if self.settings.auto_sync_html {
                            if let Some(ref nb) = old_nb {
                                let _ = remove_notebook_dir(
                                    &self.settings.html_sync_path(),
                                    nb.stack_name.as_deref(),
                                    &nb.name,
                                );
                            }
                            if let Some(ref target_id) = move_target {
                                if let Ok(nids) = self.db.list_active_note_ids_in_notebook(target_id)
                                {
                                    for nid in nids {
                                        let _ = sync_single_note(
                                            &self.db,
                                            &self.blobs,
                                            &self.settings.html_sync_path(),
                                            &nid,
                                            None,
                                            self.settings.max_html_image_width,
                                        );
                                    }
                                }
                            }
                            let _ = refresh_root_index(&self.db, &self.settings.html_sync_path());
                        }
                        if matches!(&self.selected_filter, NoteFilter::Notebook(id) if id == &nb_id)
                        {
                            self.selected_filter = NoteFilter::All;
                        }
                        self.active_note = None;
                        self.is_dirty = false;
                        self.refresh_all_lists();
                        if let Some(first) = self.notes.first().map(|n| n.id.clone()) {
                            self.load_note_into_editor(&first);
                        }
                        self.status_message = Some(if move_target.is_some() {
                            format!("Moved {count} note(s) and deleted notebook")
                        } else {
                            format!("Deleted notebook and {count} note(s)")
                        });
                        self.trigger_auto_backup();
                    }
                    Err(e) => self.error_message = Some(e),
                }
            }

            if let Some(att) = outcome.confirm_delete_attachment {
                match self.db.delete_attachment(&att.id) {
                    Ok(()) => {
                        let ref_needle = format!("attachment://{}", att.sha256);
                        if self.draft_body.contains(&ref_needle) {
                            let filtered: Vec<&str> = self
                                .draft_body
                                .lines()
                                .filter(|line| !line.contains(&ref_needle))
                                .collect();
                            self.draft_body = filtered.join("\n");
                            self.draft_body_edited = true;
                            self.is_dirty = true;
                        }
                        self.save_current_note();
                        if let Some(ref cur) = self.active_note {
                            let cur_id = cur.id.clone();
                            self.load_note_into_editor(&cur_id);
                        }
                        self.status_message = Some(format!("Removed attachment '{}'", att.filename));
                    }
                    Err(e) => self.error_message = Some(e),
                }
            }

            if outcome.confirm_empty_trash {
                match self.db.empty_trash() {
                    Ok(n) => {
                        self.active_note = None;
                        self.refresh_all_lists();
                        self.status_message = Some(format!("Permanently deleted {n} trashed note(s)"));
                        self.trigger_auto_backup();
                    }
                    Err(e) => self.error_message = Some(e),
                }
            }

            if let Some((imp, sync, bkp, auto_html, auto_bkp, rec, max_w)) = outcome.save_settings {
                self.settings.import_dir = imp;
                self.settings.html_sync_dir = sync;
                self.settings.backup_dir = bkp;
                self.settings.auto_sync_html = auto_html;
                self.settings.auto_backup = auto_bkp;
                self.settings.recent_limit = rec;
                self.settings.max_html_image_width = max_w;
                self.save_settings();
                self.refresh_notes_list();
                self.status_message = Some("Settings saved".to_string());
                self.trigger_auto_backup();
            }

            if outcome.browse_import_dir {
                self.picker_rx = Some((
                    PendingPicker::ImportDir,
                    pick_folder_async(
                        "Select Evernote Backup Directory".to_string(),
                        Some(self.settings.import_path()),
                    ),
                ));
            }
            if outcome.browse_html_sync_dir {
                self.picker_rx = Some((
                    PendingPicker::HtmlSyncDir,
                    pick_folder_async(
                        "Select Dropbox HTML Notes Folder".to_string(),
                        Some(self.settings.html_sync_path()),
                    ),
                ));
            }
            if outcome.browse_backup_dir {
                self.picker_rx = Some((
                    PendingPicker::BackupDir,
                    pick_folder_async(
                        "Select Dropbox Data Backup Folder".to_string(),
                        Some(self.settings.backup_path()),
                    ),
                ));
            }
            if outcome.start_import {
                self.start_import(false);
            }
            if outcome.start_clean_reimport {
                self.start_import(true);
            }
            if outcome.start_incremental_sync {
                self.start_html_sync(false);
            }
            if outcome.start_force_full_sync {
                self.start_html_sync(true);
            }
            if outcome.start_backup {
                self.start_backup();
            }

            if keep_open {
                self.active_dialog = Some(dlg);
            }
        }
    }
}
