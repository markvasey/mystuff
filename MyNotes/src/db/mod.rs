pub mod blobs;
pub mod models;

use chrono::Utc;
use rusqlite::{params, Connection, OptionalExtension};
use std::path::Path;
use uuid::Uuid;

pub use blobs::{hex_lower, BlobStore};
pub use models::{
    Attachment, DbStats, NoteDetail, NoteFilter, NoteSummary, NotebookSummary, SortOrder, Stack,
};

pub struct NotesDb {
    conn: Connection,
}

impl NotesDb {
    pub fn open(path: impl AsRef<Path>) -> Result<Self, String> {
        let path = path.as_ref();
        if let Some(parent) = path.parent() {
            std::fs::create_dir_all(parent)
                .map_err(|e| format!("Failed to create DB dir {}: {e}", parent.display()))?;
        }
        let conn = Connection::open(path)
            .map_err(|e| format!("Failed to open SQLite DB {}: {e}", path.display()))?;
        Self::init_conn(conn)
    }

    pub fn open_in_memory() -> Result<Self, String> {
        let conn = Connection::open_in_memory()
            .map_err(|e| format!("Failed to open in-memory SQLite DB: {e}"))?;
        Self::init_conn(conn)
    }

    fn init_conn(conn: Connection) -> Result<Self, String> {
        conn.execute_batch(
            "
            PRAGMA foreign_keys = ON;
            PRAGMA journal_mode = WAL;
            PRAGMA synchronous = NORMAL;
            PRAGMA busy_timeout = 5000;
            ",
        )
        .map_err(|e| format!("Failed to configure SQLite pragmas: {e}"))?;

        conn.execute_batch(SCHEMA_SQL)
            .map_err(|e| format!("Failed to initialize database schema: {e}"))?;

        // Idempotent migration for existing DBs created before export_synced_at was added
        let _ = conn.execute("ALTER TABLE notes ADD COLUMN export_synced_at TEXT", []);

        Ok(Self { conn })
    }

    pub fn conn(&self) -> &Connection {
        &self.conn
    }

    pub fn conn_mut(&mut self) -> &mut Connection {
        &mut self.conn
    }

    pub fn now_iso() -> String {
        Utc::now().format("%Y-%m-%dT%H:%M:%SZ").to_string()
    }

    // -------------------------------------------------------------------------
    // Meta & stats
    // -------------------------------------------------------------------------

    pub fn get_meta(&self, key: &str) -> Result<Option<String>, String> {
        self.conn
            .query_row("SELECT value FROM meta WHERE key = ?1", params![key], |r| {
                r.get(0)
            })
            .optional()
            .map_err(|e| format!("Failed to read meta {key}: {e}"))
    }

    pub fn set_meta(&self, key: &str, value: &str) -> Result<(), String> {
        self.conn
            .execute(
                "INSERT INTO meta (key, value) VALUES (?1, ?2)
                 ON CONFLICT(key) DO UPDATE SET value = excluded.value",
                params![key, value],
            )
            .map_err(|e| format!("Failed to write meta {key}: {e}"))?;
        Ok(())
    }

    pub fn stats(&self) -> Result<DbStats, String> {
        let active_notes: i64 = self
            .conn
            .query_row(
                "SELECT COUNT(*) FROM notes WHERE is_deleted = 0",
                [],
                |r| r.get(0),
            )
            .map_err(|e| e.to_string())?;
        let trashed_notes: i64 = self
            .conn
            .query_row(
                "SELECT COUNT(*) FROM notes WHERE is_deleted = 1",
                [],
                |r| r.get(0),
            )
            .map_err(|e| e.to_string())?;
        let notebooks: i64 = self
            .conn
            .query_row("SELECT COUNT(*) FROM notebooks", [], |r| r.get(0))
            .map_err(|e| e.to_string())?;
        let attachments: i64 = self
            .conn
            .query_row("SELECT COUNT(*) FROM attachments", [], |r| r.get(0))
            .map_err(|e| e.to_string())?;

        Ok(DbStats {
            active_notes: active_notes as usize,
            trashed_notes: trashed_notes as usize,
            notebooks: notebooks as usize,
            attachments: attachments as usize,
        })
    }

    // -------------------------------------------------------------------------
    // Stacks & Notebooks
    // -------------------------------------------------------------------------

    pub fn list_stacks(&self) -> Result<Vec<Stack>, String> {
        let mut stmt = self
            .conn
            .prepare("SELECT id, name FROM stacks ORDER BY name COLLATE NOCASE ASC")
            .map_err(|e| e.to_string())?;
        let rows = stmt
            .query_map([], |r| {
                Ok(Stack {
                    id: r.get(0)?,
                    name: r.get(1)?,
                })
            })
            .map_err(|e| e.to_string())?;
        let mut out = Vec::new();
        for r in rows {
            out.push(r.map_err(|e| e.to_string())?);
        }
        Ok(out)
    }

    pub fn get_or_create_stack(&self, name: &str) -> Result<Stack, String> {
        let trimmed = name.trim();
        if trimmed.is_empty() {
            return Err("Stack name cannot be empty".to_string());
        }
        if let Some(existing) = self
            .conn
            .query_row(
                "SELECT id, name FROM stacks WHERE LOWER(name) = LOWER(?1)",
                params![trimmed],
                |r| {
                    Ok(Stack {
                        id: r.get(0)?,
                        name: r.get(1)?,
                    })
                },
            )
            .optional()
            .map_err(|e| e.to_string())?
        {
            return Ok(existing);
        }

        let id = Uuid::new_v4().to_string();
        let now = Self::now_iso();
        self.conn
            .execute(
                "INSERT INTO stacks (id, name, created_at, updated_at) VALUES (?1, ?2, ?3, ?4)",
                params![id, trimmed, now, now],
            )
            .map_err(|e| format!("Failed to create stack '{trimmed}': {e}"))?;
        Ok(Stack {
            id,
            name: trimmed.to_string(),
        })
    }

    pub fn cleanup_empty_stacks(&self) -> Result<(), String> {
        self.conn
            .execute(
                "DELETE FROM stacks WHERE id NOT IN (SELECT DISTINCT stack_id FROM notebooks WHERE stack_id IS NOT NULL)",
                [],
            )
            .map_err(|e| e.to_string())?;
        Ok(())
    }

    pub fn list_notebooks(&self) -> Result<Vec<NotebookSummary>, String> {
        let mut stmt = self
            .conn
            .prepare(
                "SELECT nb.id, nb.stack_id, st.name, nb.name, nb.slug,
                        COUNT(n.id) AS note_count, nb.created_at, nb.updated_at
                 FROM notebooks nb
                 LEFT JOIN stacks st ON st.id = nb.stack_id
                 LEFT JOIN notes n ON n.notebook_id = nb.id AND n.is_deleted = 0
                 GROUP BY nb.id
                 ORDER BY COALESCE(st.name, '') COLLATE NOCASE ASC, nb.name COLLATE NOCASE ASC",
            )
            .map_err(|e| e.to_string())?;

        let rows = stmt
            .query_map([], |r| {
                let count: i64 = r.get(5)?;
                Ok(NotebookSummary {
                    id: r.get(0)?,
                    stack_id: r.get(1)?,
                    stack_name: r.get(2)?,
                    name: r.get(3)?,
                    slug: r.get(4)?,
                    note_count: count as usize,
                    created_at: r.get(6)?,
                    updated_at: r.get(7)?,
                })
            })
            .map_err(|e| e.to_string())?;

        let mut out = Vec::new();
        for r in rows {
            out.push(r.map_err(|e| e.to_string())?);
        }
        Ok(out)
    }

    pub fn get_notebook(&self, notebook_id: &str) -> Result<Option<NotebookSummary>, String> {
        self.conn
            .query_row(
                "SELECT nb.id, nb.stack_id, st.name, nb.name, nb.slug,
                        COUNT(n.id) AS note_count, nb.created_at, nb.updated_at
                 FROM notebooks nb
                 LEFT JOIN stacks st ON st.id = nb.stack_id
                 LEFT JOIN notes n ON n.notebook_id = nb.id AND n.is_deleted = 0
                 WHERE nb.id = ?1
                 GROUP BY nb.id",
                params![notebook_id],
                |r| {
                    let count: i64 = r.get(5)?;
                    Ok(NotebookSummary {
                        id: r.get(0)?,
                        stack_id: r.get(1)?,
                        stack_name: r.get(2)?,
                        name: r.get(3)?,
                        slug: r.get(4)?,
                        note_count: count as usize,
                        created_at: r.get(6)?,
                        updated_at: r.get(7)?,
                    })
                },
            )
            .optional()
            .map_err(|e| e.to_string())
    }

    pub fn create_notebook(
        &self,
        name: &str,
        stack_name: Option<&str>,
    ) -> Result<NotebookSummary, String> {
        let trimmed = name.trim();
        if trimmed.is_empty() {
            return Err("Notebook name cannot be empty".to_string());
        }
        let stack = match stack_name.map(str::trim).filter(|s| !s.is_empty()) {
            Some(sn) => Some(self.get_or_create_stack(sn)?),
            None => None,
        };
        let stack_id = stack.as_ref().map(|s| s.id.as_str());

        // Check duplicate name in same stack
        let exists: bool = self
            .conn
            .query_row(
                "SELECT EXISTS(
                    SELECT 1 FROM notebooks
                    WHERE LOWER(name) = LOWER(?1)
                      AND ((stack_id IS NULL AND ?2 IS NULL) OR stack_id = ?2)
                 )",
                params![trimmed, stack_id],
                |r| r.get(0),
            )
            .map_err(|e| e.to_string())?;
        if exists {
            return Err(format!("A notebook named '{trimmed}' already exists in that stack."));
        }

        let id = Uuid::new_v4().to_string();
        let slug = sanitize_slug(trimmed);
        let now = Self::now_iso();
        self.conn
            .execute(
                "INSERT INTO notebooks (id, stack_id, name, slug, created_at, updated_at)
                 VALUES (?1, ?2, ?3, ?4, ?5, ?6)",
                params![id, stack_id, trimmed, slug, now, now],
            )
            .map_err(|e| format!("Failed to create notebook '{trimmed}': {e}"))?;

        Ok(NotebookSummary {
            id,
            stack_id: stack.as_ref().map(|s| s.id.clone()),
            stack_name: stack.map(|s| s.name),
            name: trimmed.to_string(),
            slug,
            note_count: 0,
            created_at: now.clone(),
            updated_at: now,
        })
    }

    pub fn get_or_create_notebook(
        &self,
        name: &str,
        stack_name: Option<&str>,
    ) -> Result<NotebookSummary, String> {
        let trimmed = name.trim();
        let stack = match stack_name.map(str::trim).filter(|s| !s.is_empty()) {
            Some(sn) => Some(self.get_or_create_stack(sn)?),
            None => None,
        };
        let stack_id = stack.as_ref().map(|s| s.id.as_str());
        if let Some(id) = self
            .conn
            .query_row(
                "SELECT id FROM notebooks
                 WHERE LOWER(name) = LOWER(?1)
                   AND ((stack_id IS NULL AND ?2 IS NULL) OR stack_id = ?2)",
                params![trimmed, stack_id],
                |r| r.get::<_, String>(0),
            )
            .optional()
            .map_err(|e| e.to_string())?
        {
            if let Some(nb) = self.get_notebook(&id)? {
                return Ok(nb);
            }
        }
        self.create_notebook(trimmed, stack_name)
    }

    pub fn update_notebook(
        &self,
        notebook_id: &str,
        new_name: &str,
        new_stack_name: Option<&str>,
    ) -> Result<NotebookSummary, String> {
        let trimmed = new_name.trim();
        if trimmed.is_empty() {
            return Err("Notebook name cannot be empty".to_string());
        }
        let stack = match new_stack_name.map(str::trim).filter(|s| !s.is_empty()) {
            Some(sn) => Some(self.get_or_create_stack(sn)?),
            None => None,
        };
        let stack_id = stack.as_ref().map(|s| s.id.as_str());

        let dup: bool = self
            .conn
            .query_row(
                "SELECT EXISTS(
                    SELECT 1 FROM notebooks
                    WHERE id != ?1 AND LOWER(name) = LOWER(?2)
                      AND ((stack_id IS NULL AND ?3 IS NULL) OR stack_id = ?3)
                 )",
                params![notebook_id, trimmed, stack_id],
                |r| r.get(0),
            )
            .map_err(|e| e.to_string())?;
        if dup {
            return Err(format!("Another notebook named '{trimmed}' already exists in that stack."));
        }

        let slug = sanitize_slug(trimmed);
        let now = Self::now_iso();
        self.conn
            .execute(
                "UPDATE notebooks SET name = ?1, stack_id = ?2, slug = ?3, updated_at = ?4 WHERE id = ?5",
                params![trimmed, stack_id, slug, now, notebook_id],
            )
            .map_err(|e| format!("Failed to update notebook: {e}"))?;
        self.cleanup_empty_stacks()?;
        self.get_notebook(notebook_id)?
            .ok_or_else(|| "Notebook not found after update".to_string())
    }

    /// Deletes a notebook. If `move_notes_to` is `Some(target_nb_id)`, moves all
    /// notes in this notebook to `target_nb_id` first; otherwise deletes the
    /// notebook and cascades deletion of all its notes and attachment links.
    pub fn delete_notebook(
        &mut self,
        notebook_id: &str,
        move_notes_to: Option<&str>,
    ) -> Result<usize, String> {
        if let Some(target_id) = move_notes_to {
            if target_id == notebook_id {
                return Err("Cannot move notes to the same notebook being deleted.".to_string());
            }
        }

        let tx = self.conn.transaction().map_err(|e| e.to_string())?;
        let affected = if let Some(target_id) = move_notes_to {
            let now = Self::now_iso();
            tx.execute(
                "UPDATE notes SET notebook_id = ?1, export_filename = NULL, updated_at = ?2 WHERE notebook_id = ?3",
                params![target_id, now, notebook_id],
            )
            .map_err(|e| e.to_string())?
        } else {
            tx.query_row(
                "SELECT COUNT(*) FROM notes WHERE notebook_id = ?1",
                params![notebook_id],
                |r| r.get::<_, i64>(0),
            )
            .map_err(|e| e.to_string())? as usize
        };

        tx.execute("DELETE FROM notebooks WHERE id = ?1", params![notebook_id])
            .map_err(|e| format!("Failed to delete notebook: {e}"))?;
        tx.execute(
            "DELETE FROM stacks WHERE id NOT IN (SELECT DISTINCT stack_id FROM notebooks WHERE stack_id IS NOT NULL)",
            [],
        )
        .map_err(|e| e.to_string())?;
        tx.commit().map_err(|e| e.to_string())?;
        Ok(affected)
    }

    // -------------------------------------------------------------------------
    // Notes CRUD & FTS5 Search
    // -------------------------------------------------------------------------

    pub fn list_notes(
        &self,
        filter: &NoteFilter,
        search_query: &str,
        sort: SortOrder,
        recent_limit: usize,
    ) -> Result<Vec<NoteSummary>, String> {
        let fts_expr = build_fts_query(search_query);
        let order_clause = match (filter, sort) {
            (NoteFilter::Recent, _) if fts_expr.is_none() => "n.updated_at DESC",
            (_, SortOrder::UpdatedDesc) => "n.updated_at DESC",
            (_, SortOrder::UpdatedAsc) => "n.updated_at ASC",
            (_, SortOrder::CreatedDesc) => "n.created_at DESC",
            (_, SortOrder::TitleAsc) => "n.title COLLATE NOCASE ASC",
        };

        let mut where_parts: Vec<String> = Vec::new();
        let mut bound_vals: Vec<String> = Vec::new();

        match filter {
            NoteFilter::Trash => where_parts.push("n.is_deleted = 1".to_string()),
            NoteFilter::All | NoteFilter::Recent => {
                where_parts.push("n.is_deleted = 0".to_string())
            }
            NoteFilter::Notebook(nb_id) => {
                where_parts.push("n.is_deleted = 0".to_string());
                bound_vals.push(nb_id.clone());
                where_parts.push(format!("n.notebook_id = ?{}", bound_vals.len()));
            }
            NoteFilter::Stack(st_id) => {
                where_parts.push("n.is_deleted = 0".to_string());
                bound_vals.push(st_id.clone());
                where_parts.push(format!("nb.stack_id = ?{}", bound_vals.len()));
            }
        }

        let from_clause = if let Some(ref fts) = fts_expr {
            bound_vals.push(fts.clone());
            where_parts.push(format!("notes_fts MATCH ?{}", bound_vals.len()));
            "FROM notes n
             JOIN notes_fts ON notes_fts.rowid = n.rowid
             JOIN notebooks nb ON nb.id = n.notebook_id
             LEFT JOIN stacks st ON st.id = nb.stack_id"
        } else {
            "FROM notes n
             JOIN notebooks nb ON nb.id = n.notebook_id
             LEFT JOIN stacks st ON st.id = nb.stack_id"
        };

        let limit_clause = if matches!(filter, NoteFilter::Recent) && fts_expr.is_none() {
            format!("LIMIT {}", recent_limit.max(1))
        } else {
            String::new()
        };

        let sql = format!(
            "SELECT n.id, n.notebook_id, nb.name, st.name, n.title,
                    substr(n.content_text, 1, 180), n.created_at, n.updated_at, n.is_deleted,
                    (SELECT COUNT(*) FROM attachments a WHERE a.note_id = n.id)
             {from_clause}
             WHERE {}
             ORDER BY {order_clause}
             {limit_clause}",
            where_parts.join(" AND ")
        );

        let mut stmt = self.conn.prepare(&sql).map_err(|e| e.to_string())?;
        let params_iter = rusqlite::params_from_iter(bound_vals.iter());
        let rows = stmt
            .query_map(params_iter, |r| {
                let raw_snip: String = r.get(5)?;
                let is_del: i64 = r.get(8)?;
                let att_cnt: i64 = r.get(9)?;
                Ok(NoteSummary {
                    id: r.get(0)?,
                    notebook_id: r.get(1)?,
                    notebook_name: r.get(2)?,
                    stack_name: r.get(3)?,
                    title: r.get(4)?,
                    snippet: clean_snippet(&raw_snip),
                    created_at: r.get(6)?,
                    updated_at: r.get(7)?,
                    is_deleted: is_del != 0,
                    attachment_count: att_cnt as usize,
                })
            })
            .map_err(|e| e.to_string())?;

        let mut out = Vec::new();
        for r in rows {
            out.push(r.map_err(|e| e.to_string())?);
        }
        Ok(out)
    }

    pub fn list_active_note_ids(&self) -> Result<Vec<String>, String> {
        let mut stmt = self
            .conn
            .prepare("SELECT id FROM notes WHERE is_deleted = 0 ORDER BY notebook_id, title COLLATE NOCASE, created_at ASC, id")
            .map_err(|e| e.to_string())?;
        let rows = stmt
            .query_map([], |r| r.get::<_, String>(0))
            .map_err(|e| e.to_string())?;
        let mut out = Vec::new();
        for r in rows {
            out.push(r.map_err(|e| e.to_string())?);
        }
        Ok(out)
    }

    pub fn list_active_note_ids_in_notebook(&self, notebook_id: &str) -> Result<Vec<String>, String> {
        let mut stmt = self
            .conn
            .prepare("SELECT id FROM notes WHERE is_deleted = 0 AND notebook_id = ?1 ORDER BY title COLLATE NOCASE, created_at ASC, id")
            .map_err(|e| e.to_string())?;
        let rows = stmt
            .query_map(params![notebook_id], |r| r.get::<_, String>(0))
            .map_err(|e| e.to_string())?;
        let mut out = Vec::new();
        for r in rows {
            out.push(r.map_err(|e| e.to_string())?);
        }
        Ok(out)
    }

    pub fn get_note(&self, note_id: &str) -> Result<Option<NoteDetail>, String> {
        let mut note = match self
            .conn
            .query_row(
                "SELECT n.id, n.notebook_id, nb.name, st.name, n.title, n.content_md,
                        n.legacy_html, n.content_text, n.author, n.source_url,
                        n.export_filename, n.export_synced_at, n.created_at, n.updated_at,
                        n.is_deleted, n.deleted_at
                 FROM notes n
                 JOIN notebooks nb ON nb.id = n.notebook_id
                 LEFT JOIN stacks st ON st.id = nb.stack_id
                 WHERE n.id = ?1",
                params![note_id],
                |r| {
                    let is_del: i64 = r.get(14)?;
                    Ok(NoteDetail {
                        id: r.get(0)?,
                        notebook_id: r.get(1)?,
                        notebook_name: r.get(2)?,
                        stack_name: r.get(3)?,
                        title: r.get(4)?,
                        content_md: r.get(5)?,
                        legacy_html: r.get(6)?,
                        content_text: r.get(7)?,
                        author: r.get(8)?,
                        source_url: r.get(9)?,
                        export_filename: r.get(10)?,
                        export_synced_at: r.get(11)?,
                        created_at: r.get(12)?,
                        updated_at: r.get(13)?,
                        is_deleted: is_del != 0,
                        deleted_at: r.get(15)?,
                        attachments: Vec::new(),
                    })
                },
            )
            .optional()
            .map_err(|e| e.to_string())?
        {
            Some(n) => n,
            None => return Ok(None),
        };

        note.attachments = self.list_attachments(&note.id)?;
        Ok(Some(note))
    }

    pub fn create_note(
        &self,
        notebook_id: &str,
        title: &str,
        content_md: &str,
    ) -> Result<NoteDetail, String> {
        let id = Uuid::new_v4().to_string();
        let now = Self::now_iso();
        let clean_title = if title.trim().is_empty() {
            "Untitled Note"
        } else {
            title.trim()
        };
        let plain = markdown_to_plain_text(content_md);
        self.conn
            .execute(
                "INSERT INTO notes (
                    id, notebook_id, title, content_md, legacy_html, content_text,
                    created_at, updated_at, is_deleted
                 ) VALUES (?1, ?2, ?3, ?4, NULL, ?5, ?6, ?7, 0)",
                params![id, notebook_id, clean_title, content_md, plain, now, now],
            )
            .map_err(|e| format!("Failed to create note: {e}"))?;

        self.get_note(&id)?
            .ok_or_else(|| "Created note not found".to_string())
    }

    #[allow(clippy::too_many_arguments)]
    pub fn insert_imported_note(
        &self,
        notebook_id: &str,
        title: &str,
        content_md: &str,
        legacy_html: Option<&str>,
        content_text: &str,
        author: Option<&str>,
        source_url: Option<&str>,
        created_at: &str,
        updated_at: &str,
    ) -> Result<String, String> {
        let id = Uuid::new_v4().to_string();
        let clean_title = if title.trim().is_empty() {
            "Untitled Note"
        } else {
            title.trim()
        };
        self.conn
            .execute(
                "INSERT INTO notes (
                    id, notebook_id, title, content_md, legacy_html, content_text,
                    author, source_url, created_at, updated_at, is_deleted
                 ) VALUES (?1, ?2, ?3, ?4, ?5, ?6, ?7, ?8, ?9, ?10, 0)",
                params![
                    id,
                    notebook_id,
                    clean_title,
                    content_md,
                    legacy_html,
                    content_text,
                    author,
                    source_url,
                    created_at,
                    updated_at
                ],
            )
            .map_err(|e| format!("Failed to insert imported note '{clean_title}': {e}"))?;
        Ok(id)
    }

    /// Updates a note's title, notebook, and markdown body. Editing the note clears
    /// `legacy_html` so the user's Markdown becomes the canonical source for HTML export.
    pub fn update_note(
        &self,
        note_id: &str,
        notebook_id: &str,
        title: &str,
        content_md: &str,
        clear_legacy_html: bool,
    ) -> Result<NoteDetail, String> {
        let now = Self::now_iso();
        let clean_title = if title.trim().is_empty() {
            "Untitled Note"
        } else {
            title.trim()
        };
        let plain = markdown_to_plain_text(content_md);

        if clear_legacy_html {
            self.conn
                .execute(
                    "UPDATE notes
                     SET notebook_id = ?1, title = ?2, content_md = ?3,
                         legacy_html = NULL, content_text = ?4, updated_at = ?5
                     WHERE id = ?6",
                    params![notebook_id, clean_title, content_md, plain, now, note_id],
                )
                .map_err(|e| format!("Failed to update note: {e}"))?;
        } else {
            self.conn
                .execute(
                    "UPDATE notes
                     SET notebook_id = ?1, title = ?2, content_md = ?3,
                         content_text = ?4, updated_at = ?5
                     WHERE id = ?6",
                    params![notebook_id, clean_title, content_md, plain, now, note_id],
                )
                .map_err(|e| format!("Failed to update note: {e}"))?;
        }

        self.get_note(note_id)?
            .ok_or_else(|| "Updated note not found".to_string())
    }

    pub fn set_note_export_state(
        &self,
        note_id: &str,
        export_filename: Option<&str>,
        export_synced_at: Option<&str>,
    ) -> Result<(), String> {
        self.conn
            .execute(
                "UPDATE notes SET export_filename = ?1, export_synced_at = ?2 WHERE id = ?3",
                params![export_filename, export_synced_at, note_id],
            )
            .map_err(|e| e.to_string())?;
        Ok(())
    }

    pub fn list_export_filenames_in_notebook(
        &self,
        notebook_id: &str,
        exclude_note_id: &str,
    ) -> Result<Vec<String>, String> {
        let mut stmt = self
            .conn
            .prepare(
                "SELECT export_filename FROM notes
                 WHERE notebook_id = ?1 AND id != ?2 AND is_deleted = 0 AND export_filename IS NOT NULL",
            )
            .map_err(|e| e.to_string())?;
        let rows = stmt
            .query_map(params![notebook_id, exclude_note_id], |r| {
                r.get::<_, String>(0)
            })
            .map_err(|e| e.to_string())?;
        let mut out = Vec::new();
        for r in rows {
            out.push(r.map_err(|e| e.to_string())?);
        }
        Ok(out)
    }

    pub fn soft_delete_note(&self, note_id: &str) -> Result<(), String> {
        let now = Self::now_iso();
        self.conn
            .execute(
                "UPDATE notes SET is_deleted = 1, deleted_at = ?1, updated_at = ?1 WHERE id = ?2",
                params![now, note_id],
            )
            .map_err(|e| format!("Failed to move note to trash: {e}"))?;
        Ok(())
    }

    pub fn restore_note(&self, note_id: &str) -> Result<(), String> {
        let now = Self::now_iso();
        self.conn
            .execute(
                "UPDATE notes SET is_deleted = 0, deleted_at = NULL, updated_at = ?1 WHERE id = ?2",
                params![now, note_id],
            )
            .map_err(|e| format!("Failed to restore note: {e}"))?;
        Ok(())
    }

    pub fn permanently_delete_note(&self, note_id: &str) -> Result<(), String> {
        self.conn
            .execute("DELETE FROM notes WHERE id = ?1", params![note_id])
            .map_err(|e| format!("Failed to permanently delete note: {e}"))?;
        Ok(())
    }

    pub fn empty_trash(&self) -> Result<usize, String> {
        let n = self
            .conn
            .execute("DELETE FROM notes WHERE is_deleted = 1", [])
            .map_err(|e| format!("Failed to empty trash: {e}"))?;
        Ok(n)
    }

    // -------------------------------------------------------------------------
    // Attachments
    // -------------------------------------------------------------------------

    pub fn list_attachments(&self, note_id: &str) -> Result<Vec<Attachment>, String> {
        let mut stmt = self
            .conn
            .prepare(
                "SELECT id, note_id, sha256, md5_legacy, filename, mime_type,
                        byte_size, width, height, created_at
                 FROM attachments
                 WHERE note_id = ?1
                 ORDER BY created_at ASC, filename COLLATE NOCASE ASC",
            )
            .map_err(|e| e.to_string())?;
        let rows = stmt
            .query_map(params![note_id], |r| {
                Ok(Attachment {
                    id: r.get(0)?,
                    note_id: r.get(1)?,
                    sha256: r.get(2)?,
                    md5_legacy: r.get(3)?,
                    filename: r.get(4)?,
                    mime_type: r.get(5)?,
                    byte_size: r.get(6)?,
                    width: r.get(7)?,
                    height: r.get(8)?,
                    created_at: r.get(9)?,
                })
            })
            .map_err(|e| e.to_string())?;
        let mut out = Vec::new();
        for r in rows {
            out.push(r.map_err(|e| e.to_string())?);
        }
        Ok(out)
    }

    #[allow(clippy::too_many_arguments)]
    pub fn add_attachment(
        &self,
        note_id: &str,
        sha256: &str,
        md5_legacy: Option<&str>,
        filename: &str,
        mime_type: &str,
        byte_size: i64,
        width: Option<i64>,
        height: Option<i64>,
    ) -> Result<Attachment, String> {
        BlobStore::validate_sha256(sha256)?;
        let id = Uuid::new_v4().to_string();
        let now = Self::now_iso();
        self.conn
            .execute(
                "INSERT INTO attachments (
                    id, note_id, sha256, md5_legacy, filename, mime_type,
                    byte_size, width, height, created_at
                 ) VALUES (?1, ?2, ?3, ?4, ?5, ?6, ?7, ?8, ?9, ?10)",
                params![
                    id, note_id, sha256, md5_legacy, filename, mime_type, byte_size, width, height,
                    now
                ],
            )
            .map_err(|e| format!("Failed to add attachment '{filename}': {e}"))?;

        Ok(Attachment {
            id,
            note_id: note_id.to_string(),
            sha256: sha256.to_string(),
            md5_legacy: md5_legacy.map(str::to_string),
            filename: filename.to_string(),
            mime_type: mime_type.to_string(),
            byte_size,
            width,
            height,
            created_at: now,
        })
    }

    pub fn delete_attachment(&self, attachment_id: &str) -> Result<(), String> {
        self.conn
            .execute("DELETE FROM attachments WHERE id = ?1", params![attachment_id])
            .map_err(|e| format!("Failed to delete attachment: {e}"))?;
        Ok(())
    }

    /// Clears all stacks, notebooks, notes, and attachments (used before a fresh full re-import).
    pub fn clear_all_content(&mut self) -> Result<(), String> {
        let tx = self.conn.transaction().map_err(|e| e.to_string())?;
        tx.execute_batch(
            "DELETE FROM attachments;
             DELETE FROM notes;
             DELETE FROM notebooks;
             DELETE FROM stacks;
             DELETE FROM meta WHERE key = 'import_completed';",
        )
        .map_err(|e| format!("Failed to clear database: {e}"))?;
        tx.commit().map_err(|e| e.to_string())?;
        Ok(())
    }
}

/// Converts a user search string into a safe FTS5 query (each token quoted as prefix search,
/// supporting `"exact phrases"` without ever letting punctuation cause an FTS5 syntax error).
pub fn build_fts_query(raw: &str) -> Option<String> {
    let trimmed = raw.trim();
    if trimmed.is_empty() {
        return None;
    }
    let mut terms = Vec::new();
    let mut chars = trimmed.chars().peekable();
    while let Some(&c) = chars.peek() {
        if c.is_whitespace() {
            chars.next();
            continue;
        }
        if c == '"' {
            chars.next();
            let mut phrase = String::new();
            for ch in chars.by_ref() {
                if ch == '"' {
                    break;
                }
                phrase.push(ch);
            }
            let cleaned = phrase.trim().replace('"', "");
            if !cleaned.is_empty() {
                terms.push(format!("\"{cleaned}\""));
            }
        } else {
            let mut word = String::new();
            while let Some(&ch) = chars.peek() {
                if ch.is_whitespace() || ch == '"' {
                    break;
                }
                word.push(ch);
                chars.next();
            }
            // Strip FTS special characters inside bare token and quote it safely as prefix match
            let cleaned: String = word
                .chars()
                .filter(|ch| ch.is_alphanumeric() || *ch == '_' || *ch == '-')
                .collect();
            if !cleaned.is_empty() {
                terms.push(format!("\"{cleaned}\"*"));
            }
        }
    }
    if terms.is_empty() {
        None
    } else {
        Some(terms.join(" AND "))
    }
}

pub fn sanitize_slug(name: &str) -> String {
    let mut out = String::new();
    for ch in name.trim().chars() {
        if matches!(
            ch,
            '/' | '\\' | ':' | '*' | '?' | '"' | '<' | '>' | '|' | '\0'..='\x1f'
        ) {
            out.push('_');
        } else {
            out.push(ch);
        }
    }
    let trimmed = out.trim().trim_end_matches(['.', ' ']).to_string();
    if trimmed.is_empty() {
        "Untitled".to_string()
    } else {
        trimmed
    }
}

pub fn clean_snippet(raw: &str) -> String {
    let mut out = String::with_capacity(raw.len().min(140));
    let mut prev_ws = false;
    for ch in raw.chars() {
        if ch.is_whitespace() {
            if !prev_ws && !out.is_empty() {
                out.push(' ');
            }
            prev_ws = true;
        } else {
            out.push(ch);
            prev_ws = false;
        }
        if out.len() >= 130 {
            out.push('…');
            break;
        }
    }
    out.trim().to_string()
}

pub fn markdown_to_plain_text(md: &str) -> String {
    use pulldown_cmark::{Event, Parser};
    let parser = Parser::new(md);
    let mut out = String::with_capacity(md.len());
    for ev in parser {
        match ev {
            Event::Text(t) | Event::Code(t) => {
                out.push_str(&t);
            }
            Event::SoftBreak | Event::HardBreak => out.push('\n'),
            Event::End(_) => out.push(' '),
            _ => {}
        }
    }
    out
}

const SCHEMA_SQL: &str = "
CREATE TABLE IF NOT EXISTS stacks (
    id TEXT PRIMARY KEY,
    name TEXT NOT NULL UNIQUE,
    created_at TEXT NOT NULL,
    updated_at TEXT NOT NULL
);

CREATE TABLE IF NOT EXISTS notebooks (
    id TEXT PRIMARY KEY,
    stack_id TEXT REFERENCES stacks(id) ON DELETE SET NULL,
    name TEXT NOT NULL,
    slug TEXT NOT NULL,
    created_at TEXT NOT NULL,
    updated_at TEXT NOT NULL
);

CREATE INDEX IF NOT EXISTS idx_notebooks_stack ON notebooks(stack_id);

CREATE TABLE IF NOT EXISTS notes (
    id TEXT PRIMARY KEY,
    notebook_id TEXT NOT NULL REFERENCES notebooks(id) ON DELETE CASCADE,
    title TEXT NOT NULL,
    content_md TEXT NOT NULL,
    legacy_html TEXT,
    content_text TEXT NOT NULL,
    author TEXT,
    source_url TEXT,
    export_filename TEXT,
    export_synced_at TEXT,
    created_at TEXT NOT NULL,
    updated_at TEXT NOT NULL,
    is_deleted INTEGER NOT NULL DEFAULT 0,
    deleted_at TEXT
);

CREATE INDEX IF NOT EXISTS idx_notes_notebook_active ON notes(notebook_id, is_deleted, updated_at DESC);
CREATE INDEX IF NOT EXISTS idx_notes_updated ON notes(is_deleted, updated_at DESC);

CREATE TABLE IF NOT EXISTS attachments (
    id TEXT PRIMARY KEY,
    note_id TEXT NOT NULL REFERENCES notes(id) ON DELETE CASCADE,
    sha256 TEXT NOT NULL,
    md5_legacy TEXT,
    filename TEXT NOT NULL,
    mime_type TEXT NOT NULL,
    byte_size INTEGER NOT NULL,
    width INTEGER,
    height INTEGER,
    created_at TEXT NOT NULL
);

CREATE INDEX IF NOT EXISTS idx_attachments_note ON attachments(note_id);
CREATE INDEX IF NOT EXISTS idx_attachments_sha256 ON attachments(sha256);

CREATE TABLE IF NOT EXISTS meta (
    key TEXT PRIMARY KEY,
    value TEXT NOT NULL
);

CREATE VIRTUAL TABLE IF NOT EXISTS notes_fts USING fts5(
    title,
    content_text,
    content='notes',
    content_rowid='rowid',
    tokenize='unicode61'
);

CREATE TRIGGER IF NOT EXISTS notes_ai AFTER INSERT ON notes BEGIN
    INSERT INTO notes_fts(rowid, title, content_text)
    VALUES (new.rowid, new.title, new.content_text);
END;

CREATE TRIGGER IF NOT EXISTS notes_ad AFTER DELETE ON notes BEGIN
    INSERT INTO notes_fts(notes_fts, rowid, title, content_text)
    VALUES ('delete', old.rowid, old.title, old.content_text);
END;

CREATE TRIGGER IF NOT EXISTS notes_au AFTER UPDATE OF title, content_text ON notes BEGIN
    INSERT INTO notes_fts(notes_fts, rowid, title, content_text)
    VALUES ('delete', old.rowid, old.title, old.content_text);
    INSERT INTO notes_fts(rowid, title, content_text)
    VALUES (new.rowid, new.title, new.content_text);
END;
";
