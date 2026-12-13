#![forbid(unsafe_code)]

use eframe::egui;
use mynotes::backup::run_backup;
use mynotes::db::{BlobStore, NotesDb};
use mynotes::html_sync::sync_all_notes;
use mynotes::importer::import_evernote_directory;
use mynotes::settings::AppSettings;
use mynotes::ui::MyNotesApp;

fn main() -> eframe::Result<()> {
    let args: Vec<String> = std::env::args().collect();

    if args.iter().any(|a| a == "--help" || a == "-h") {
        println!(
            "MyNotes — Secure local desktop notes manager & Evernote backup editor\n\n\
             Usage:\n  \
               mynotes                    Launch the desktop application\n  \
               mynotes --import           Import .enex files from configured import_dir into local DB\n  \
               mynotes --sync-html        Incremental sync active notes to Dropbox Notes/ HTML folder\n  \
               mynotes --sync-html-full   Force rebuild all HTML files in Dropbox Notes/ folder\n  \
               mynotes --backup           Back up local DB, blobs & settings.json to Dropbox Backup/\n  \
               mynotes --stats            Print local database statistics\n"
        );
        return Ok(());
    }

    if args.iter().any(|a| {
        a == "--import"
            || a == "--sync-html"
            || a == "--sync-html-full"
            || a == "--backup"
            || a == "--stats"
    }) {
        let (settings, settings_path, load_err) = AppSettings::load_default();
        if let Some(err) = load_err {
            eprintln!("Warning: {err}");
        }
        let mut db = NotesDb::open(settings.db_path()).expect("Failed to open local SQLite DB");
        let blobs = BlobStore::open(settings.blobs_path()).expect("Failed to open blob store");

        if args.iter().any(|a| a == "--import") {
            println!("Importing ENEX files from {} ...", settings.import_dir);
            match import_evernote_directory(&settings.import_path(), &mut db, &blobs, None) {
                Ok(sum) => {
                    println!(
                        "Imported {} notebooks, {} notes, {} attachments ({} warnings).",
                        sum.notebooks_imported,
                        sum.notes_imported,
                        sum.attachments_imported,
                        sum.warnings.len()
                    );
                    for w in &sum.warnings {
                        eprintln!("  Warning: {w}");
                    }
                }
                Err(e) => {
                    eprintln!("Import failed: {e}");
                    std::process::exit(1);
                }
            }
        }

        let force_full = args.iter().any(|a| a == "--sync-html-full");
        if args.iter().any(|a| a == "--sync-html") || force_full {
            println!(
                "{} HTML mirror to {} ...",
                if force_full { "Rebuilding" } else { "Syncing (incremental)" },
                settings.html_sync_dir
            );
            match sync_all_notes(
                &db,
                &blobs,
                &settings.html_sync_path(),
                settings.max_html_image_width,
                force_full,
                None,
            ) {
                Ok(sum) => {
                    println!(
                        "Synced {} updated HTML notes ({} unchanged skipped), {} external attachments, removed {} stale files.",
                        sum.notes_synced, sum.notes_skipped, sum.attachments_written, sum.stale_files_removed
                    );
                }
                Err(e) => {
                    eprintln!("HTML sync failed: {e}");
                    std::process::exit(1);
                }
            }
        }

        if args.iter().any(|a| a == "--backup") {
            println!("Backing up local data to {} ...", settings.backup_dir);
            match run_backup(
                &settings.db_path(),
                &settings.blobs_path(),
                &settings_path,
                &settings.backup_path(),
                None,
            ) {
                Ok(sum) => {
                    println!(
                        "Backup complete: db={}, settings={}, blobs_copied={}, blobs_skipped={}.",
                        sum.db_backed_up, sum.settings_backed_up, sum.blobs_copied, sum.blobs_skipped
                    );
                }
                Err(e) => {
                    eprintln!("Backup failed: {e}");
                    std::process::exit(1);
                }
            }
        }

        if args.iter().any(|a| a == "--stats") {
            let st = db.stats().expect("Failed to query stats");
            println!(
                "DB: {}\nBlobs: {}\nHTML Mirror: {}\nBackup Dir: {}\nActive Notes: {}\nTrashed Notes: {}\nNotebooks: {}\nAttachments: {}",
                settings.db_path().display(),
                settings.blobs_path().display(),
                settings.html_sync_dir,
                settings.backup_dir,
                st.active_notes,
                st.trashed_notes,
                st.notebooks,
                st.attachments
            );
        }

        return Ok(());
    }

    let options = eframe::NativeOptions {
        viewport: egui::ViewportBuilder::default()
            .with_title("MyNotes")
            .with_app_id("MyNotes")
            .with_inner_size([1360.0, 840.0])
            .with_min_inner_size([860.0, 560.0]),
        ..Default::default()
    };

    eframe::run_native(
        "MyNotes",
        options,
        Box::new(|cc| Ok(Box::new(MyNotesApp::new(cc)))),
    )
}
