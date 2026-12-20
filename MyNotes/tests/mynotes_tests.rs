use base64::Engine;
use mynotes::db::{BlobStore, NoteFilter, NotesDb, SortOrder};
use mynotes::html_sync::paths::{choose_unique_html_filename, safe_join_under, sanitize_filename_segment};
use mynotes::html_sync::{sync_all_notes, sync_single_note};
use mynotes::importer::{convert_enml, import_evernote_directory, sanitize_html};
use mynotes::ui::rich_view::toggle_markdown_checkbox;
use std::collections::HashMap;
use std::fs;
use std::path::Path;
use tempfile::tempdir;

#[test]
fn db_crud_fts_search_and_notebook_deletion() {
    let mut db = NotesDb::open_in_memory().unwrap();
    let nb1 = db.create_notebook("Home Admin", Some("Home")).unwrap();
    let nb2 = db.create_notebook("Archive", None).unwrap();

    let n1 = db
        .create_note(&nb1.id, "Boiler Service", "Annual gas boiler inspection passed.")
        .unwrap();
    let n2 = db
        .create_note(&nb1.id, "Roof Repair", "Replaced loose tiles on south slope.")
        .unwrap();

    // FTS5 search including punctuation safety
    let res = db
        .list_notes(&NoteFilter::All, "boiler", SortOrder::UpdatedDesc, 50)
        .unwrap();
    assert_eq!(res.len(), 1);
    assert_eq!(res[0].id, n1.id);

    // Search with tricky punctuation should never error
    let res_punct = db
        .list_notes(
            &NoteFilter::All,
            "\"gas boiler\" C++ / roof?",
            SortOrder::UpdatedDesc,
            50,
        )
        .unwrap();
    assert!(res_punct.is_empty());

    // Soft delete -> Trash -> Restore
    db.soft_delete_note(&n2.id).unwrap();
    assert_eq!(db.stats().unwrap().active_notes, 1);
    assert_eq!(db.stats().unwrap().trashed_notes, 1);

    let trashed = db
        .list_notes(&NoteFilter::Trash, "", SortOrder::UpdatedDesc, 50)
        .unwrap();
    assert_eq!(trashed.len(), 1);
    assert_eq!(trashed[0].id, n2.id);

    db.restore_note(&n2.id).unwrap();
    assert_eq!(db.stats().unwrap().active_notes, 2);

    // Delete notebook with move-notes-first
    let moved = db.delete_notebook(&nb1.id, Some(&nb2.id)).unwrap();
    assert_eq!(moved, 2);
    assert_eq!(db.list_notebooks().unwrap().len(), 1);
    assert_eq!(db.stats().unwrap().active_notes, 2);
}

#[test]
fn security_xss_sanitization_and_path_traversal_guards() {
    // 1. Ammonia strips script, iframe, event handlers, and javascript: hrefs
    let malicious = r#"
        <div>Hello <b onclick="alert(1)">world</b></div>
        <script>alert('xss')</script>
        <iframe src="https://evil.example"></iframe>
        <a href="javascript:alert(2)">Click</a>
        <img src="x" onerror="alert(3)"/>
        <a href="attachment://0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef">Safe</a>
    "#;
    let clean = sanitize_html(malicious);
    assert!(!clean.contains("<script"));
    assert!(!clean.contains("alert("));
    assert!(!clean.contains("<iframe"));
    assert!(!clean.contains("onerror"));
    assert!(!clean.contains("onclick"));
    assert!(!clean.contains("javascript:"));
    assert!(clean.contains("attachment://0123456789abcdef"));

    // 2. BlobStore rejects path traversal or non-hex hashes
    assert!(BlobStore::validate_sha256("../etc/passwd").is_err());
    assert!(BlobStore::validate_sha256("ZZZZ").is_err());

    // 3. HTML sync rejects parent-directory traversal
    let root = Path::new("/tmp/mynotes_root");
    assert!(safe_join_under(root, Path::new("../outside.html")).is_err());
    assert!(safe_join_under(root, Path::new("/etc/passwd")).is_err());
    assert!(safe_join_under(root, Path::new("Stack/Notebook/Note.html")).is_ok());

    // 4. Filename sanitizer strips forbidden chars and Windows reserved names
    assert_eq!(
        sanitize_filename_segment("Free / Public: data?", 100),
        "Free _ Public_ data_"
    );
    assert_eq!(sanitize_filename_segment("CON", 100), "CON_");
}

#[test]
fn enex_import_enml_conversion_and_dropbox_html_sync() {
    let tmp = tempdir().unwrap();
    let import_root = tmp.path().join("import_src");
    let stack_dir = import_root.join("enex").join("Work Stuff");
    fs::create_dir_all(&stack_dir).unwrap();

    // Create a real 2x2 PNG image and a fake PDF attachment
    let mut png_bytes = Vec::new();
    {
        let img = image::RgbaImage::from_pixel(2, 2, image::Rgba([45, 122, 79, 255]));
        let mut cur = std::io::Cursor::new(&mut png_bytes);
        img.write_to(&mut cur, image::ImageFormat::Png).unwrap();
    }
    let pdf_bytes = b"%PDF-1.4\n%Mock PDF content\n".to_vec();

    use md5::{Digest as _, Md5};
    let png_md5 = mynotes::db::hex_lower(&Md5::digest(&png_bytes));
    let pdf_md5 = mynotes::db::hex_lower(&Md5::digest(&pdf_bytes));

    let png_b64 = base64::engine::general_purpose::STANDARD.encode(&png_bytes);
    let pdf_b64 = base64::engine::general_purpose::STANDARD.encode(&pdf_bytes);

    let enex_xml = format!(
        r#"<?xml version="1.0" encoding="UTF-8"?>
<en-export export-date="20261213T112208Z">
  <note>
    <title>Architecture Plan</title>
    <created>20240121T192443Z</created>
    <updated>20240201T202410Z</updated>
    <note-attributes><author>Test Author</author></note-attributes>
    <content><![CDATA[<?xml version="1.0" encoding="UTF-8"?>
<en-note>
  <h1>System Overview</h1>
  <div><en-todo checked="true"/>Done item</div>
  <div><en-todo checked="false"/>Pending item</div>
  <table><tr><th>Key</th><th>Val</th></tr><tr><td>Lang</td><td>Rust</td></tr></table>
  <en-media type="image/png" hash="{png_md5}"/>
  <en-media type="application/pdf" hash="{pdf_md5}"/>
  <script>alert('bad')</script>
</en-note>]]></content>
    <task><title>Review design</title><taskStatus>open</taskStatus></task>
    <resource>
      <data encoding="base64">{png_b64}</data>
      <mime>image/png</mime>
      <resource-attributes><file-name>diagram.png</file-name></resource-attributes>
    </resource>
    <resource>
      <data encoding="base64">{pdf_b64}</data>
      <mime>application/pdf</mime>
      <resource-attributes><file-name>spec.pdf</file-name></resource-attributes>
    </resource>
  </note>
  <note>
    <title>Architecture Plan</title>
    <created>20240301T100000Z</created>
    <updated>20240302T100000Z</updated>
    <content><![CDATA[<en-note><div>Duplicate title test</div></en-note>]]></content>
  </note>
</en-export>"#
    );

    fs::write(stack_dir.join("Architecture.enex"), enex_xml).unwrap();

    let mut db = NotesDb::open(tmp.path().join("mynotes.db")).unwrap();
    let blobs = BlobStore::open(tmp.path().join("blobs")).unwrap();

    let summary = import_evernote_directory(&import_root, &mut db, &blobs, None).unwrap();
    assert_eq!(summary.notebooks_imported, 1);
    assert_eq!(summary.notes_imported, 2);
    assert_eq!(summary.attachments_imported, 2);

    // Verify incremental HTML sync with stack folder, duplicate-title disambiguation,
    // inline PNG data URI, and external PDF under _attachments/
    let sync_root = tmp.path().join("Notes");
    let sync_sum = sync_all_notes(&db, &blobs, &sync_root, 1400, false, None).unwrap();
    assert_eq!(sync_sum.notes_synced, 2);
    assert_eq!(sync_sum.notes_skipped, 0);
    assert_eq!(sync_sum.attachments_written, 1); // Only the PDF is external; PNG is inlined

    // Second incremental sync should skip both unchanged notes
    let sync_sum2 = sync_all_notes(&db, &blobs, &sync_root, 1400, false, None).unwrap();
    assert_eq!(sync_sum2.notes_synced, 0);
    assert_eq!(sync_sum2.notes_skipped, 2);
    assert_eq!(sync_sum2.stale_files_removed, 0);

    let nb_dir = sync_root.join("Work Stuff").join("Architecture");
    let html1 = nb_dir.join("Architecture Plan.html");
    let html2 = nb_dir.join("Architecture Plan (2).html");
    assert!(html1.is_file(), "First HTML file missing");
    assert!(html2.is_file(), "Disambiguated duplicate HTML file missing");
    assert!(sync_root.join("index.html").is_file(), "Root index.html missing");

    let content1 = fs::read_to_string(&html1).unwrap();
    assert!(content1.contains("data:image/png;base64,"));
    assert!(content1.contains("spec.pdf"));
    assert!(!content1.contains("<script"));

    let att_pdf = nb_dir
        .join("_attachments")
        .join("Architecture Plan")
        .join("spec.pdf");
    assert!(att_pdf.is_file(), "External PDF attachment missing");

    // Verify incremental sync cleans up old file when a note is renamed
    let notes = db
        .list_notes(&NoteFilter::All, "Duplicate title", SortOrder::UpdatedDesc, 50)
        .unwrap();
    assert_eq!(notes.len(), 1);
    let dup_note = db.get_note(&notes[0].id).unwrap().unwrap();
    let prev_loc = Some((
        dup_note.stack_name.clone(),
        dup_note.notebook_name.clone(),
        dup_note.export_filename.clone(),
    ));
    db.update_note(&dup_note.id, &dup_note.notebook_id, "Renamed Plan", "Updated body", true)
        .unwrap();
    sync_single_note(&db, &blobs, &sync_root, &dup_note.id, prev_loc, 1400).unwrap();
    assert!(!html2.exists(), "Old renamed HTML file should be removed");
    assert!(nb_dir.join("Renamed Plan.html").is_file());
}

#[test]
fn checkbox_toggle_and_duplicate_filename_collision() {
    let md = "# Todo\n- [ ] First\n- [x] Second\n- [ ] Third";
    let t0 = toggle_markdown_checkbox(md, 0);
    assert!(t0.contains("- [x] First"));
    assert!(t0.contains("- [x] Second"));
    let t1 = toggle_markdown_checkbox(&t0, 1);
    assert!(t1.contains("- [ ] Second"));

    let used = vec!["meeting.html".to_string(), "Meeting (2).html".to_string()];
    assert_eq!(
        choose_unique_html_filename("Meeting", &used),
        "Meeting (3).html"
    );

    // Quick sanity check on convert_enml with empty resources
    let c = convert_enml("<en-note><div>Hello</div></en-note>", &HashMap::new(), &[]);
    assert_eq!(c.markdown, "Hello");
}

#[test]
fn backup_db_notebook_name_recovery_and_image_downscale() {
    let tmp = tempdir().unwrap();

    // Create a minimal mock en_backup.db containing ONLY the notebooks table
    let backup_db_path = tmp.path().join("en_backup.db");
    {
        let conn = rusqlite::Connection::open(&backup_db_path).unwrap();
        conn.execute(
            "CREATE TABLE notebooks (guid TEXT PRIMARY KEY, name TEXT, stack TEXT)",
            [],
        )
        .unwrap();
        conn.execute(
            "INSERT INTO notebooks VALUES ('g1', 'Public / Reference data', NULL)",
            [],
        )
        .unwrap();
        conn.execute(
            "INSERT INTO notebooks VALUES ('g2', 'Internet / Utilities', 'Admin')",
            [],
        )
        .unwrap();
    }

    let names = mynotes::importer::backup_db::load_original_notebook_names(&backup_db_path);
    assert_eq!(
        names.get(&("".to_string(), "public _ reference data".to_string())),
        Some(&(None, "Public / Reference data".to_string()))
    );
    assert_eq!(
        names.get(&("admin".to_string(), "internet _ utilities".to_string())),
        Some(&(Some("Admin".to_string()), "Internet / Utilities".to_string()))
    );

    // Verify oversized noisy PNG (>220 KB, 2000px wide) is downscaled to a smaller JPEG data URI
    let mut big_png = Vec::new();
    {
        let mut img = image::RgbImage::new(2000, 1200);
        for (x, y, px) in img.enumerate_pixels_mut() {
            let r = ((x * 37 + y * 13) % 256) as u8;
            let g = ((x * 17 + y * 53) % 256) as u8;
            let b = ((x * 73 + y * 29) % 256) as u8;
            *px = image::Rgb([r, g, b]);
        }
        let mut cur = std::io::Cursor::new(&mut big_png);
        img.write_to(&mut cur, image::ImageFormat::Png).unwrap();
    }
    assert!(big_png.len() > 250 * 1024);

    let data_uri = mynotes::html_sync::renderer::encode_image_data_uri(&big_png, "image/png", 1400);
    assert!(data_uri.starts_with("data:image/jpeg;base64,"));
    assert!(data_uri.len() < big_png.len());
}

#[test]
fn dropbox_backup_snapshot_and_incremental_blobs() {
    let tmp = tempdir().unwrap();
    let db_path = tmp.path().join("mynotes.db");
    let blobs_dir = tmp.path().join("blobs");
    let settings_path = tmp.path().join("settings.json");
    let backup_dir = tmp.path().join("DropboxBackup");

    // Keep live DB open in WAL mode while backing up
    let live_db = NotesDb::open(&db_path).unwrap();
    let blobs = BlobStore::open(&blobs_dir).unwrap();
    let nb = live_db.create_notebook("Personal", None).unwrap();
    let note = live_db
        .create_note(&nb.id, "Backup Test", "Important content")
        .unwrap();
    let sha = blobs.put_bytes(b"hello attachment bytes").unwrap();
    live_db
        .add_attachment(&note.id, &sha, None, "file.txt", "text/plain", 22, None, None)
        .unwrap();
    fs::write(&settings_path, r#"{"dark_mode":true}"#).unwrap();

    // First backup: copies DB snapshot, 1 blob, and settings.json
    let sum1 = mynotes::backup::run_backup(&db_path, &blobs_dir, &settings_path, &backup_dir, None)
        .unwrap();
    assert!(sum1.db_backed_up);
    assert!(sum1.settings_backed_up);
    assert_eq!(sum1.blobs_copied, 1);
    assert_eq!(sum1.blobs_skipped, 0);

    // Verify backed-up SQLite DB is readable and intact
    let restored_db = NotesDb::open(backup_dir.join("mynotes.db")).unwrap();
    assert_eq!(restored_db.stats().unwrap().active_notes, 1);
    assert!(backup_dir.join("settings.json").is_file());

    // Second backup: skips unchanged blob (incremental)
    let sum2 = mynotes::backup::run_backup(&db_path, &blobs_dir, &settings_path, &backup_dir, None)
        .unwrap();
    assert_eq!(sum2.blobs_copied, 0);
    assert_eq!(sum2.blobs_skipped, 1);

    // Create a second note, permanently delete the first note (creating an implicit rowid gap),
    // back up via VACUUM INTO, and verify FTS5 search works accurately on the restored snapshot.
    let note2 = live_db
        .create_note(&nb.id, "Kid’s birthday money", "£250 for birthdays")
        .unwrap();
    live_db.permanently_delete_note(&note.id).unwrap();
    mynotes::backup::run_backup(&db_path, &blobs_dir, &settings_path, &backup_dir, None).unwrap();

    let restored_after_gap = NotesDb::open(backup_dir.join("mynotes.db")).unwrap();
    let hits = restored_after_gap
        .list_notes(&NoteFilter::All, "Kid's 250", SortOrder::Relevance, 50)
        .unwrap();
    assert_eq!(hits.len(), 1);
    assert_eq!(hits[0].id, note2.id);
}

#[test]
fn search_apostrophes_title_ranking_body_currency_and_substrings() {
    let db = NotesDb::open_in_memory().unwrap();
    let nb = db.create_notebook("Finances", Some("My Admin")).unwrap();

    // Target note with curly apostrophe in title, £250 in body, and older updated_at
    let target_id = db
        .insert_imported_note(
            &nb.id,
            "Kid’s birthday money",
            "£250 for birthdays",
            Some("<div>£250 for birthdays</div>"),
            "£250 for birthdays",
            None,
            None,
            "2022-06-10T17:21:46Z",
            "2024-02-01T20:29:54Z",
        )
        .unwrap();

    // Newer web-clip distractors mentioning "birthday", "money", "kids", and "250" in body
    let _clip1 = db
        .insert_imported_note(
            &nb.id,
            "Legal ways to avoid Inheritance tax",
            "Long article mentioning a birthday gift, kids trust money, and a £250 allowance.",
            None,
            "Long article mentioning a birthday gift, kids trust money, and a £250 allowance.",
            None,
            None,
            "2024-11-28T09:39:00Z",
            "2024-11-28T09:39:00Z",
        )
        .unwrap();

    let _clip2 = db
        .insert_imported_note(
            &nb.id,
            "Ultimate Adventure Centre, Abbotsham",
            "Great for kids birthday party bookings; bring pocket money for snacks.",
            None,
            "Great for kids birthday party bookings; bring pocket money for snacks.",
            None,
            None,
            "2024-02-01T20:38:56Z",
            "2024-02-01T20:38:56Z",
        )
        .unwrap();

    let kids_tablets = db
        .create_note(&nb.id, "Kids Tablets", "Samsung PIN: 5972")
        .unwrap();
    let kidney = db
        .create_note(&nb.id, "Kidney", "Renal artery condition. It's serious.")
        .unwrap();
    let camp = db
        .create_note(&nb.id, "Camp Bestival - todo", "Don’t forget tent & pegs")
        .unwrap();
    let booking = db
        .create_note(
            &nb.id,
            "Hartlepool Premier Inn booking - ADMR163574",
            "Details at [Guide](http://mylittlenomads.com/paris-for-kids)",
        )
        .unwrap();

    // 1. Searching "birthday money" ranks "Kid’s birthday money" #1 ahead of newer web clips
    let res = db
        .list_notes(&NoteFilter::All, "birthday money", SortOrder::Relevance, 50)
        .unwrap();
    assert!(!res.is_empty());
    assert_eq!(res[0].id, target_id);
    assert!(res[0].snippet.contains("£250"));

    // 2. Quoted phrase ("birthday money") and live unclosed quote ("birthday mon)
    for q in ["\"birthday money\"", "\"birthday mon", "“birthday money”"] {
        let r = db
            .list_notes(&NoteFilter::All, q, SortOrder::Relevance, 50)
            .unwrap();
        assert_eq!(r.first().map(|n| n.id.as_str()), Some(target_id.as_str()), "failed query: {q}");
    }

    // 3. Apostrophe variants: straight "'", curly "’", omitted apostrophe "Kids", and quoted phrases
    for q in [
        "Kid's birthday money",
        "Kid’s birthday money",
        "Kids birthday money",
        "\"Kid's birthday money\"",
        "\"Kids birthday money\"",
        "Kid's 250",
        "Kid’s £250",
        "birthday 250",
        "birthday £250",
    ] {
        let r = db
            .list_notes(&NoteFilter::All, q, SortOrder::Relevance, 50)
            .unwrap();
        assert_eq!(
            r.first().map(|n| n.id.as_str()),
            Some(target_id.as_str()),
            "expected target #1 for query: {q}"
        );
    }

    // 4. "Kid's", "Kid’s", and "Kids" all find BOTH "Kid’s birthday money" AND "Kids Tablets",
    //    without matching unrelated "Kidney"
    for q in ["Kid's", "Kid’s", "Kids"] {
        let r = db
            .list_notes(&NoteFilter::All, q, SortOrder::Relevance, 50)
            .unwrap();
        let ids: Vec<&str> = r.iter().map(|n| n.id.as_str()).collect();
        assert!(ids.contains(&target_id.as_str()), "{q} missed Kid’s birthday money");
        assert!(ids.contains(&kids_tablets.id.as_str()), "{q} missed Kids Tablets");
        assert!(!ids.contains(&kidney.id.as_str()), "{q} falsely matched Kidney");
    }

    // 5. Standalone dash separator (" - ") and contractions ("don't" / "don’t" / "dont")
    let dash_res = db
        .list_notes(&NoteFilter::All, "camp bestival - todo", SortOrder::Relevance, 50)
        .unwrap();
    assert_eq!(dash_res.len(), 1);
    assert_eq!(dash_res[0].id, camp.id);

    for q in ["don't", "don’t", "dont"] {
        let r = db
            .list_notes(&NoteFilter::All, q, SortOrder::Relevance, 50)
            .unwrap();
        assert_eq!(r.len(), 1, "contraction query failed: {q}");
        assert_eq!(r[0].id, camp.id);
    }

    // 6. Mid-word alphanumeric suffix in title ("163574" in "ADMR163574") & URL body substring ("littlenomads")
    let code_res = db
        .list_notes(&NoteFilter::All, "163574", SortOrder::Relevance, 50)
        .unwrap();
    assert_eq!(code_res.len(), 1);
    assert_eq!(code_res[0].id, booking.id);

    let url_res = db
        .list_notes(&NoteFilter::All, "littlenomads", SortOrder::Relevance, 50)
        .unwrap();
    assert_eq!(url_res.len(), 1);
    assert_eq!(url_res[0].id, booking.id);
}

#[test]
fn enml_named_html_entities_preserved_and_searchable() {
    let enml = "<en-note>\
        <div>Salary:&nbsp;&nbsp;&pound;15,093 &ndash; Mark&rsquo;s bonus</div>\
        <div>Went to a&e after spin bike</div>\
    </en-note>";
    let converted = convert_enml(enml, &HashMap::new(), &[]);
    assert!(
        converted.plain_text.contains("Salary: £15,093 – Mark’s bonus"),
        "plain_text dropped HTML entities: {}",
        converted.plain_text
    );
    assert!(
        converted.markdown.contains("£15,093"),
        "markdown dropped HTML entities: {}",
        converted.markdown
    );
    assert!(
        converted.plain_text.contains("Went to a&e"),
        "lenient unescape dropped bare ampersand node: {}",
        converted.plain_text
    );
}
