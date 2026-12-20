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

        ensure_fts_integrity(&conn)?;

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
        let parsed = parse_search_query(search_query);
        let fts_expr = parsed.fts_query.clone();

        let mut where_parts: Vec<String> = Vec::new();
        let mut bound_vals: Vec<String> = Vec::new();
        append_filter_where(filter, &mut where_parts, &mut bound_vals);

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

        let snippet_expr = if fts_expr.is_some() {
            "CASE
                WHEN TRIM(n.content_text) = '' THEN ''
                ELSE snippet(notes_fts, 1, '', '', '…', 22)
             END"
        } else {
            "substr(n.content_text, 1, 180)"
        };

        let order_clause = match (filter, sort) {
            (NoteFilter::Recent, _) if fts_expr.is_none() => "n.updated_at DESC".to_string(),
            (_, SortOrder::Relevance) if fts_expr.is_some() => {
                let rank_expr = build_title_rank_sql(&parsed, &mut bound_vals);
                format!("{rank_expr} ASC, bm25(notes_fts, 10.0, 1.0) ASC, n.updated_at DESC")
            }
            (_, SortOrder::Relevance | SortOrder::UpdatedDesc) => "n.updated_at DESC".to_string(),
            (_, SortOrder::UpdatedAsc) => "n.updated_at ASC".to_string(),
            (_, SortOrder::CreatedDesc) => "n.created_at DESC".to_string(),
            (_, SortOrder::TitleAsc) => "n.title COLLATE NOCASE ASC".to_string(),
        };

        let limit_clause = if matches!(filter, NoteFilter::Recent) && fts_expr.is_none() {
            format!("LIMIT {}", recent_limit.max(1))
        } else {
            String::new()
        };

        let sql = format!(
            "SELECT n.id, n.notebook_id, nb.name, st.name, n.title,
                    {snippet_expr}, n.created_at, n.updated_at, n.is_deleted,
                    (SELECT COUNT(*) FROM attachments a WHERE a.note_id = n.id)
             {from_clause}
             WHERE {}
             ORDER BY {order_clause}
             {limit_clause}",
            where_parts.join(" AND ")
        );

        let mut out = self.query_note_summaries(&sql, &bound_vals)?;

        // Supplement with mid-word title substring matches that FTS5 prefix tokens cannot match
        // (e.g. searching "163574" for a note titled "Booking - ADMR163574").
        if fts_expr.is_some() && !parsed.clean_terms.is_empty() {
            let title_sub = self.list_notes_substring(filter, &parsed, true, sort)?;
            if !title_sub.is_empty() {
                let mut seen: std::collections::HashSet<String> =
                    out.iter().map(|n| n.id.clone()).collect();
                let mut extras: Vec<NoteSummary> = title_sub
                    .into_iter()
                    .filter(|n| seen.insert(n.id.clone()))
                    .collect();
                if !extras.is_empty() {
                    if sort == SortOrder::Relevance {
                        // Insert mid-word title matches right after FTS title matches, ahead of body-only matches
                        let norm_terms = &parsed.clean_terms;
                        let insert_at = out
                            .iter()
                            .position(|n| {
                                let nt = normalize_for_match(&n.title);
                                !norm_terms.iter().any(|t| nt.contains(t.as_str()))
                            })
                            .unwrap_or(out.len());
                        out.splice(insert_at..insert_at, extras);
                    } else {
                        out.append(&mut extras);
                        sort_note_summaries(&mut out, sort);
                    }
                }
            }

            // If FTS + title-substring found nothing, fall back to full title+body substring search
            // so mid-word body substrings (e.g. inside URLs, codes, or formulas) still match.
            if out.is_empty() {
                out = self.list_notes_substring(filter, &parsed, false, sort)?;
            }
        }

        Ok(out)
    }

    fn query_note_summaries(
        &self,
        sql: &str,
        bound_vals: &[String],
    ) -> Result<Vec<NoteSummary>, String> {
        let mut stmt = self.conn.prepare(sql).map_err(|e| e.to_string())?;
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

    fn list_notes_substring(
        &self,
        filter: &NoteFilter,
        parsed: &ParsedSearch,
        title_only: bool,
        sort: SortOrder,
    ) -> Result<Vec<NoteSummary>, String> {
        if parsed.clean_terms.is_empty() {
            return Ok(Vec::new());
        }
        let mut where_parts: Vec<String> = Vec::new();
        let mut bound_vals: Vec<String> = Vec::new();
        append_filter_where(filter, &mut where_parts, &mut bound_vals);

        let haystack = if title_only {
            SQL_NORM_TITLE.to_string()
        } else {
            format!("({SQL_NORM_TITLE} || ' ' || {SQL_NORM_BODY})")
        };

        for term in &parsed.clean_terms {
            bound_vals.push(format!("%{term}%"));
            where_parts.push(format!("{haystack} LIKE ?{}", bound_vals.len()));
        }

        let order_clause = match sort {
            SortOrder::Relevance => {
                let rank_expr = build_title_rank_sql(parsed, &mut bound_vals);
                format!("{rank_expr} ASC, LENGTH(n.content_text) ASC, n.updated_at DESC")
            }
            SortOrder::UpdatedDesc => "n.updated_at DESC".to_string(),
            SortOrder::UpdatedAsc => "n.updated_at ASC".to_string(),
            SortOrder::CreatedDesc => "n.created_at DESC".to_string(),
            SortOrder::TitleAsc => "n.title COLLATE NOCASE ASC".to_string(),
        };

        let sql = format!(
            "SELECT n.id, n.notebook_id, nb.name, st.name, n.title,
                    substr(n.content_text, 1, 180), n.created_at, n.updated_at, n.is_deleted,
                    (SELECT COUNT(*) FROM attachments a WHERE a.note_id = n.id)
             FROM notes n
             JOIN notebooks nb ON nb.id = n.notebook_id
             LEFT JOIN stacks st ON st.id = nb.stack_id
             WHERE {}
             ORDER BY {order_clause}",
            where_parts.join(" AND ")
        );

        let mut rows = self.query_note_summaries(&sql, &bound_vals)?;
        if !title_only {
            // Refine snippet around first matching term in content_text when matched via body fallback
            for item in &mut rows {
                if let Ok(Some(full_text)) = self
                    .conn
                    .query_row(
                        "SELECT content_text FROM notes WHERE id = ?1",
                        params![item.id],
                        |r| r.get::<_, String>(0),
                    )
                    .optional()
                {
                    if let Some(snip) = extract_substring_snippet(&full_text, &parsed.clean_terms) {
                        item.snippet = snip;
                    }
                }
            }
        }
        Ok(rows)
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

/// Verifies that the external-content `notes_fts` virtual table is completely in sync
/// with `notes` (important after `VACUUM` / backup restore, which can renumber implicit `rowid`s),
/// automatically rebuilding the FTS5 index if needed.
pub fn ensure_fts_integrity(conn: &Connection) -> Result<(), String> {
    if conn
        .execute("INSERT INTO notes_fts(notes_fts) VALUES('integrity-check')", [])
        .is_err()
    {
        conn.execute("INSERT INTO notes_fts(notes_fts) VALUES('rebuild')", [])
            .map_err(|e| format!("Failed to rebuild FTS5 search index: {e}"))?;
    }
    Ok(())
}

const SQL_NORM_TITLE: &str =
    "LOWER(REPLACE(REPLACE(REPLACE(REPLACE(REPLACE(n.title, '''', ''), '’', ''), '‘', ''), 'ʼ', ''), '′', ''))";
const SQL_NORM_BODY: &str =
    "LOWER(REPLACE(REPLACE(REPLACE(REPLACE(REPLACE(n.content_text, '''', ''), '’', ''), '‘', ''), 'ʼ', ''), '′', ''))";

fn append_filter_where(
    filter: &NoteFilter,
    where_parts: &mut Vec<String>,
    bound_vals: &mut Vec<String>,
) {
    match filter {
        NoteFilter::Trash => where_parts.push("n.is_deleted = 1".to_string()),
        NoteFilter::All | NoteFilter::Recent => where_parts.push("n.is_deleted = 0".to_string()),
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
}

fn build_title_rank_sql(parsed: &ParsedSearch, bound_vals: &mut Vec<String>) -> String {
    if parsed.clean_query.is_empty() {
        return "4".to_string();
    }
    bound_vals.push(parsed.clean_query.clone());
    let exact_idx = bound_vals.len();

    bound_vals.push(format!("{}%", parsed.clean_query));
    let prefix_idx = bound_vals.len();

    bound_vals.push(format!("%{}%", parsed.clean_query));
    let phrase_idx = bound_vals.len();

    let mut term_checks = Vec::with_capacity(parsed.clean_terms.len());
    for term in &parsed.clean_terms {
        bound_vals.push(format!("%{term}%"));
        term_checks.push(format!("{SQL_NORM_TITLE} LIKE ?{}", bound_vals.len()));
    }

    let all_terms_cond = if term_checks.is_empty() {
        "0".to_string()
    } else {
        term_checks.join(" AND ")
    };
    let any_term_cond = if term_checks.is_empty() {
        "0".to_string()
    } else {
        term_checks.join(" OR ")
    };

    format!(
        "CASE
            WHEN {SQL_NORM_TITLE} = ?{exact_idx} THEN 0
            WHEN {SQL_NORM_TITLE} LIKE ?{prefix_idx} THEN 1
            WHEN {SQL_NORM_TITLE} LIKE ?{phrase_idx} THEN 2
            WHEN ({all_terms_cond}) THEN 3
            WHEN ({any_term_cond}) THEN 4
            ELSE 5
         END"
    )
}

fn sort_note_summaries(notes: &mut [NoteSummary], sort: SortOrder) {
    match sort {
        SortOrder::UpdatedDesc | SortOrder::Relevance => {
            notes.sort_by(|a, b| b.updated_at.cmp(&a.updated_at));
        }
        SortOrder::UpdatedAsc => {
            notes.sort_by(|a, b| a.updated_at.cmp(&b.updated_at));
        }
        SortOrder::CreatedDesc => {
            notes.sort_by(|a, b| b.created_at.cmp(&a.created_at));
        }
        SortOrder::TitleAsc => {
            notes.sort_by(|a, b| {
                a.title
                    .to_lowercase()
                    .cmp(&b.title.to_lowercase())
                    .then_with(|| b.updated_at.cmp(&a.updated_at))
            });
        }
    }
}

fn normalize_for_match(s: &str) -> String {
    let mut out = String::with_capacity(s.len());
    let mut prev_space = false;
    for ch in s.chars() {
        if is_apostrophe_char(ch) {
            continue;
        }
        if ch.is_whitespace() {
            if !prev_space && !out.is_empty() {
                out.push(' ');
            }
            prev_space = true;
        } else {
            for lc in ch.to_lowercase() {
                out.push(lc);
            }
            prev_space = false;
        }
    }
    out.trim().to_string()
}

fn extract_substring_snippet(full_text: &str, clean_terms: &[String]) -> Option<String> {
    if full_text.trim().is_empty() || clean_terms.is_empty() {
        return None;
    }
    let lower = full_text.to_lowercase();
    let hit_byte = clean_terms
        .iter()
        .filter_map(|t| lower.find(t.as_str()))
        .min()?;

    // Walk back ~45 chars and forward ~120 chars safely on UTF-8 char boundaries
    let mut char_indices: Vec<usize> = full_text.char_indices().map(|(i, _)| i).collect();
    char_indices.push(full_text.len());

    let center_pos = char_indices.partition_point(|&b| b <= hit_byte).saturating_sub(1);
    let start_pos = center_pos.saturating_sub(45);
    let end_pos = (center_pos + 110).min(char_indices.len().saturating_sub(1));

    let slice = &full_text[char_indices[start_pos]..char_indices[end_pos]];
    let mut cleaned = clean_snippet(slice);
    if start_pos > 0 && !cleaned.starts_with('…') {
        cleaned = format!("…{cleaned}");
    }
    Some(cleaned)
}

fn is_quote_delim(c: char) -> bool {
    matches!(c, '"' | '“' | '”')
}

fn is_apostrophe_char(c: char) -> bool {
    matches!(c, '\'' | '’' | '‘' | 'ʼ' | '′' | '`')
}

#[derive(Debug, Clone, Default)]
struct ParsedSearch {
    fts_query: Option<String>,
    clean_query: String,
    clean_terms: Vec<String>,
}

/// Converts a user search string into a safe FTS5 query supporting:
/// - Prefix matching across title & body (`birthday money` -> `"birthday"* AND "money"*`)
/// - Straight and curly apostrophes (`Kid's`, `Kid’s`, `don't`, `Mark's`), cross-matching
///   both tokenized possessives (`"Kid" + "s" *`) and plural/collapsed forms (`"Kids"*`)
/// - Plural-to-possessive cross-matching (`Kids` -> `("Kids"* OR "Kid" + "s")`)
/// - Quoted exact phrases (`"birthday money"`, `"Kid's birthday money"`) with live prefix
///   matching while an opening quote is still unclosed
/// - Safe stripping of standalone punctuation/dashes (`-`, `/`, `£`, `?`, `+`) so they never
///   cause FTS5 syntax errors or empty `"-"*` token matches.
pub fn build_fts_query(raw: &str) -> Option<String> {
    parse_search_query(raw).fts_query
}

fn parse_search_query(raw: &str) -> ParsedSearch {
    let trimmed = raw.trim();
    if trimmed.is_empty() {
        return ParsedSearch::default();
    }

    let mut fts_terms: Vec<String> = Vec::new();
    let mut clean_terms: Vec<String> = Vec::new();
    let mut chars = trimmed.chars().peekable();

    while let Some(&c) = chars.peek() {
        if c.is_whitespace() {
            chars.next();
            continue;
        }
        if is_quote_delim(c) {
            chars.next();
            let mut phrase = String::new();
            let mut closed = false;
            for ch in chars.by_ref() {
                if is_quote_delim(ch) {
                    closed = true;
                    break;
                }
                phrase.push(ch);
            }
            let raw_words = split_alnum_apostrophe_words(&phrase);
            if raw_words.is_empty() {
                continue;
            }

            // Build clean apostrophe-free phrase for ranking & fallback
            let clean_phrase_words: Vec<String> = raw_words
                .iter()
                .map(|w| {
                    w.chars()
                        .filter(|ch| ch.is_alphanumeric())
                        .flat_map(char::to_lowercase)
                        .collect::<String>()
                })
                .filter(|w| !w.is_empty())
                .collect();
            if !clean_phrase_words.is_empty() {
                clean_terms.push(clean_phrase_words.join(" "));
            }

            if let Some(expr) = build_fts_phrase_expr(&raw_words, !closed) {
                fts_terms.push(expr);
            }
        } else {
            let mut chunk = String::new();
            while let Some(&ch) = chars.peek() {
                if ch.is_whitespace() || is_quote_delim(ch) {
                    break;
                }
                chunk.push(ch);
                chars.next();
            }

            for word in split_alnum_apostrophe_words(&chunk) {
                let collapsed: String = word.chars().filter(|ch| ch.is_alphanumeric()).collect();
                if collapsed.is_empty() {
                    continue;
                }
                let lower_collapsed: String = collapsed.chars().flat_map(char::to_lowercase).collect();
                clean_terms.push(lower_collapsed);

                let parts: Vec<String> = word
                    .split(is_apostrophe_char)
                    .filter(|p| !p.is_empty())
                    .map(str::to_string)
                    .collect();

                if parts.len() > 1 {
                    // Internal apostrophe (e.g. "Kid's", "Kid’s", "don't"):
                    // Match BOTH FTS5's split tokens ("Kid" + "s" *) AND collapsed ("Kids"*)
                    let split_seq = parts
                        .iter()
                        .map(|p| format!("\"{p}\""))
                        .collect::<Vec<_>>()
                        .join(" + ");
                    fts_terms.push(format!("({split_seq} * OR \"{collapsed}\"*)"));
                } else if let Some(stem) = strip_possessive_candidate(&collapsed) {
                    // Plural/possessive without apostrophe (e.g. "Kids" -> match "Kids"* OR "Kid" + "s")
                    fts_terms.push(format!("(\"{collapsed}\"* OR \"{stem}\" + \"s\")"));
                } else {
                    fts_terms.push(format!("\"{collapsed}\"*"));
                }
            }
        }
    }

    let clean_query = clean_terms.join(" ");
    let fts_query = if fts_terms.is_empty() {
        None
    } else {
        Some(fts_terms.join(" AND "))
    };

    ParsedSearch {
        fts_query,
        clean_query,
        clean_terms,
    }
}

/// Splits text on any non-alphanumeric, non-apostrophe character and trims leading/trailing apostrophes.
fn split_alnum_apostrophe_words(s: &str) -> Vec<String> {
    let mut out = Vec::new();
    let mut cur = String::new();
    for ch in s.chars() {
        if ch.is_alphanumeric() || is_apostrophe_char(ch) {
            cur.push(ch);
        } else if !cur.is_empty() {
            let trimmed = cur.trim_matches(is_apostrophe_char);
            if trimmed.chars().any(char::is_alphanumeric) {
                out.push(trimmed.to_string());
            }
            cur.clear();
        }
    }
    if !cur.is_empty() {
        let trimmed = cur.trim_matches(is_apostrophe_char);
        if trimmed.chars().any(char::is_alphanumeric) {
            out.push(trimmed.to_string());
        }
    }
    out
}

/// Returns `Some(stem)` if `word` looks like a plural/possessive ending in `s`/`S` (length >= 3,
/// not ending in `ss`) so searching `Kids` also matches `Kid's` / `Kid’s`.
fn strip_possessive_candidate(word: &str) -> Option<String> {
    if word.chars().count() < 3 {
        return None;
    }
    let lower = word.to_lowercase();
    if lower.ends_with("ss") || !lower.ends_with('s') {
        return None;
    }
    let mut chars = word.chars();
    chars.next_back();
    let stem: String = chars.collect();
    if stem.is_empty() {
        None
    } else {
        Some(stem)
    }
}

fn build_fts_phrase_expr(raw_words: &[String], prefix_last: bool) -> Option<String> {
    // Each word can expand into 1 or 2 token sequences (e.g. "Kid's" -> ["Kid", "s"] or ["Kids"])
    let mut variants: Vec<Vec<String>> = vec![Vec::new()];

    for w in raw_words {
        let collapsed: String = w.chars().filter(|ch| ch.is_alphanumeric()).collect();
        if collapsed.is_empty() {
            continue;
        }
        let parts: Vec<String> = w
            .split(is_apostrophe_char)
            .filter(|p| !p.is_empty())
            .map(str::to_string)
            .collect();

        let word_alts: Vec<Vec<String>> = if parts.len() > 1 && variants.len() <= 2 {
            vec![parts, vec![collapsed]]
        } else if parts.len() == 1 && variants.len() <= 2 {
            if let Some(stem) = strip_possessive_candidate(&collapsed) {
                vec![vec![collapsed], vec![stem, "s".to_string()]]
            } else {
                vec![vec![collapsed]]
            }
        } else {
            vec![parts]
        };

        let mut next_variants = Vec::with_capacity(variants.len() * word_alts.len());
        for base in &variants {
            for alt in &word_alts {
                let mut combined = base.clone();
                combined.extend(alt.iter().cloned());
                next_variants.push(combined);
            }
        }
        variants = next_variants;
    }

    let rendered: Vec<String> = variants
        .into_iter()
        .filter(|seq| !seq.is_empty())
        .map(|seq| {
            let joined = seq
                .iter()
                .map(|tok| format!("\"{tok}\""))
                .collect::<Vec<_>>()
                .join(" + ");
            if prefix_last {
                format!("{joined} *")
            } else {
                joined
            }
        })
        .collect();

    match rendered.len() {
        0 => None,
        1 => Some(rendered.into_iter().next().unwrap()),
        _ => Some(format!("({})", rendered.join(" OR "))),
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
    use pulldown_cmark::{Event, Options, Parser, Tag};
    let mut opts = Options::empty();
    opts.insert(Options::ENABLE_TABLES);
    opts.insert(Options::ENABLE_TASKLISTS);
    opts.insert(Options::ENABLE_STRIKETHROUGH);

    let parser = Parser::new_ext(md, opts);
    let mut out = String::with_capacity(md.len());
    for ev in parser {
        match ev {
            Event::Text(t) | Event::Code(t) => {
                out.push_str(&t);
            }
            Event::Start(Tag::Link { dest_url, .. }) => {
                if !dest_url.starts_with("attachment://") && !dest_url.starts_with('#') {
                    out.push(' ');
                    out.push_str(&dest_url);
                    out.push(' ');
                }
            }
            Event::Html(h) | Event::InlineHtml(h) => {
                // Strip raw HTML tags while keeping any inline text searchable
                let mut in_tag = false;
                for ch in h.chars() {
                    if ch == '<' {
                        in_tag = true;
                        out.push(' ');
                    } else if ch == '>' {
                        in_tag = false;
                        out.push(' ');
                    } else if !in_tag {
                        out.push(ch);
                    }
                }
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
