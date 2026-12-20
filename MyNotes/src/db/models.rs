use serde::{Deserialize, Serialize};

#[derive(Debug, Clone, PartialEq, Eq)]
pub enum NoteFilter {
    All,
    Recent,
    Trash,
    Stack(String),
    Notebook(String),
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
pub enum SortOrder {
    Relevance,
    UpdatedDesc,
    UpdatedAsc,
    CreatedDesc,
    TitleAsc,
}

impl SortOrder {
    pub fn label(self) -> &'static str {
        match self {
            Self::Relevance => "Best Match",
            Self::UpdatedDesc => "Updated (Newest)",
            Self::UpdatedAsc => "Updated (Oldest)",
            Self::CreatedDesc => "Created (Newest)",
            Self::TitleAsc => "Title (A–Z)",
        }
    }

    pub const BROWSE_ALL: [SortOrder; 4] = [
        SortOrder::UpdatedDesc,
        SortOrder::UpdatedAsc,
        SortOrder::CreatedDesc,
        SortOrder::TitleAsc,
    ];

    pub const SEARCH_ALL: [SortOrder; 5] = [
        SortOrder::Relevance,
        SortOrder::UpdatedDesc,
        SortOrder::UpdatedAsc,
        SortOrder::CreatedDesc,
        SortOrder::TitleAsc,
    ];
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct Stack {
    pub id: String,
    pub name: String,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct NotebookSummary {
    pub id: String,
    pub stack_id: Option<String>,
    pub stack_name: Option<String>,
    pub name: String,
    pub slug: String,
    pub note_count: usize,
    pub created_at: String,
    pub updated_at: String,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct NoteSummary {
    pub id: String,
    pub notebook_id: String,
    pub notebook_name: String,
    pub stack_name: Option<String>,
    pub title: String,
    pub snippet: String,
    pub created_at: String,
    pub updated_at: String,
    pub is_deleted: bool,
    pub attachment_count: usize,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct NoteDetail {
    pub id: String,
    pub notebook_id: String,
    pub notebook_name: String,
    pub stack_name: Option<String>,
    pub title: String,
    pub content_md: String,
    pub legacy_html: Option<String>,
    pub content_text: String,
    pub author: Option<String>,
    pub source_url: Option<String>,
    pub export_filename: Option<String>,
    pub export_synced_at: Option<String>,
    pub created_at: String,
    pub updated_at: String,
    pub is_deleted: bool,
    pub deleted_at: Option<String>,
    pub attachments: Vec<Attachment>,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct Attachment {
    pub id: String,
    pub note_id: String,
    pub sha256: String,
    pub md5_legacy: Option<String>,
    pub filename: String,
    pub mime_type: String,
    pub byte_size: i64,
    pub width: Option<i64>,
    pub height: Option<i64>,
    pub created_at: String,
}

impl Attachment {
    pub fn is_image(&self) -> bool {
        self.mime_type.to_ascii_lowercase().starts_with("image/")
    }

    pub fn human_size(&self) -> String {
        let bytes = self.byte_size.max(0) as f64;
        if bytes < 1024.0 {
            format!("{} B", self.byte_size.max(0))
        } else if bytes < 1024.0 * 1024.0 {
            format!("{:.1} KB", bytes / 1024.0)
        } else {
            format!("{:.1} MB", bytes / (1024.0 * 1024.0))
        }
    }
}

#[derive(Debug, Clone, Default)]
pub struct DbStats {
    pub active_notes: usize,
    pub trashed_notes: usize,
    pub notebooks: usize,
    pub attachments: usize,
}
