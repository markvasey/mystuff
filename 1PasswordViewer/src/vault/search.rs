use crate::vault::categories::CategoryFilter;
use crate::vault::formatter::{format_json_value, format_section_field_value};
use crate::vault::models::{DecryptedItem, ItemDetails, ItemOverview};

/// Parses a search query into individual lowercase terms, preserving `"quoted phrases"`.
pub fn parse_search_terms(query: &str) -> Vec<String> {
    let mut terms = Vec::new();
    let mut chars = query.chars().peekable();

    while let Some(&ch) = chars.peek() {
        if ch.is_whitespace() {
            chars.next();
            continue;
        }
        if ch == '"' {
            chars.next(); // consume opening quote
            let mut phrase = String::new();
            for c in chars.by_ref() {
                if c == '"' {
                    break;
                }
                phrase.push(c);
            }
            let trimmed = phrase.trim();
            if !trimmed.is_empty() {
                terms.push(trimmed.to_lowercase());
            }
        } else {
            let mut word = String::new();
            while let Some(&c) = chars.peek() {
                if c.is_whitespace() || c == '"' {
                    break;
                }
                word.push(c);
                chars.next();
            }
            if !word.is_empty() {
                terms.push(word.to_lowercase());
            }
        }
    }

    terms
}

fn append_searchable(buf: &mut String, text: &str) {
    if !text.is_empty() {
        buf.push_str(text);
        buf.push(' ');
    }
}

/// Builds a lowercase full-text search haystack covering overview, folder path, tags, URLs,
/// fields, sections, notes, passwords, password history, and catch-all properties.
pub fn build_searchable_haystack(
    title: &str,
    category_name: &str,
    folder_path: Option<&str>,
    overview: &ItemOverview,
    details: Option<&ItemDetails>,
) -> String {
    let mut buf = String::new();

    append_searchable(&mut buf, title);
    append_searchable(&mut buf, category_name);
    if let Some(fp) = folder_path {
        append_searchable(&mut buf, fp);
    }
    if let Some(ref url) = overview.url {
        append_searchable(&mut buf, url);
    }
    if let Some(ref ainfo) = overview.ainfo {
        append_searchable(&mut buf, ainfo);
    }
    if let Some(ref tags) = overview.tags {
        for tag in tags {
            append_searchable(&mut buf, tag);
        }
    }
    if let Some(ref urls) = overview.urls {
        for u in urls {
            if let Some(ref l) = u.label {
                append_searchable(&mut buf, l);
            }
            if let Some(ref url) = u.url {
                append_searchable(&mut buf, url);
            }
        }
    }
    for (k, v) in &overview.extra {
        append_searchable(&mut buf, &format_json_value(k, v));
    }

    if let Some(d) = details {
        if let Some(ref fields) = d.fields {
            for f in fields {
                if let Some(ref n) = f.name {
                    append_searchable(&mut buf, n);
                }
                if let Some(ref v) = f.value {
                    append_searchable(&mut buf, v);
                }
            }
        }
        if let Some(ref sections) = d.sections {
            for s in sections {
                if let Some(ref t) = s.title {
                    append_searchable(&mut buf, t);
                }
                if let Some(ref n) = s.name {
                    append_searchable(&mut buf, n);
                }
                if let Some(ref sfields) = s.fields {
                    for sf in sfields {
                        if let Some(ref t) = sf.title {
                            append_searchable(&mut buf, t);
                        }
                        if let Some(ref n) = sf.name {
                            append_searchable(&mut buf, n);
                        }
                        let formatted = format_section_field_value(sf);
                        append_searchable(&mut buf, &formatted);
                    }
                }
            }
        }
        if let Some(ref p) = d.password {
            append_searchable(&mut buf, p);
        }
        if let Some(ref num) = d.number {
            append_searchable(&mut buf, num);
        }
        if let Some(ref mem) = d.membership_no {
            append_searchable(&mut buf, mem);
        }
        if let Some(ref notes) = d.notes_plain {
            append_searchable(&mut buf, notes);
        }
        for (k, v) in &d.extra {
            append_searchable(&mut buf, k);
            append_searchable(&mut buf, &format_json_value(k, v));
        }
        if let Some(ref hist) = d.password_history {
            for h in hist {
                if let Some(ref v) = h.value {
                    append_searchable(&mut buf, v);
                }
            }
        }
    }

    buf.to_lowercase()
}

/// Checks if a single item matches the selected category and AND-logic search terms.
pub fn item_matches(
    item: &DecryptedItem,
    category: &CategoryFilter,
    terms: &[String],
    include_trash: bool,
) -> bool {
    match category {
        CategoryFilter::Archive => {
            if !item.trashed {
                return false;
            }
        }
        CategoryFilter::Favourites => {
            if !include_trash && item.trashed {
                return false;
            }
            if !item.is_favorite {
                return false;
            }
        }
        CategoryFilter::All => {
            if !include_trash && item.trashed {
                return false;
            }
        }
        CategoryFilter::Code(code) => {
            if !include_trash && item.trashed {
                return false;
            }
            if item.category_code != *code {
                return false;
            }
        }
    }

    // AND logic: every parsed search term must match somewhere in the full decrypted haystack
    terms.iter().all(|term| item.searchable_haystack.contains(term))
}

/// Returns indices of items matching the selected category and search query (AND semantics).
pub fn filter_item_indices(
    items: &[DecryptedItem],
    category: &CategoryFilter,
    query: &str,
    include_trash: bool,
) -> Vec<usize> {
    let terms = parse_search_terms(query);
    items
        .iter()
        .enumerate()
        .filter(|(_, item)| item_matches(item, category, &terms, include_trash))
        .map(|(idx, _)| idx)
        .collect()
}
