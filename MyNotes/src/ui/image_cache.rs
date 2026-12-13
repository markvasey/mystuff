use crate::db::BlobStore;
use eframe::egui;
use image::ImageReader;
use std::collections::{HashMap, HashSet, VecDeque};
use std::io::Cursor;
use std::sync::mpsc::{self, Receiver, Sender};

const MAX_CACHED_TEXTURES: usize = 48;
const MAX_PREVIEW_DIM: u32 = 1200;

struct DecodedImage {
    sha256: String,
    color_image: Option<egui::ColorImage>,
}

/// Bounded LRU GPU texture cache with background image decoding so viewing
/// photo-heavy notes never blocks the UI thread or leaks VRAM.
pub struct ImageCache {
    textures: HashMap<String, egui::TextureHandle>,
    failed: HashSet<String>,
    pending: HashSet<String>,
    lru_order: VecDeque<String>,
    tx: Sender<DecodedImage>,
    rx: Receiver<DecodedImage>,
}

impl ImageCache {
    pub fn new() -> Self {
        let (tx, rx) = mpsc::channel();
        Self {
            textures: HashMap::new(),
            failed: HashSet::new(),
            pending: HashSet::new(),
            lru_order: VecDeque::new(),
            tx,
            rx,
        }
    }

    /// Drains any images decoded on background threads and uploads them to egui textures.
    pub fn poll(&mut self, ctx: &egui::Context) {
        let mut received_any = false;
        while let Ok(decoded) = self.rx.try_recv() {
            received_any = true;
            self.pending.remove(&decoded.sha256);
            if let Some(color_img) = decoded.color_image {
                let handle = ctx.load_texture(
                    format!("att_{}", decoded.sha256),
                    color_img,
                    egui::TextureOptions::LINEAR,
                );
                self.insert_texture(decoded.sha256, handle);
            } else {
                self.failed.insert(decoded.sha256);
            }
        }
        if !self.pending.is_empty() || received_any {
            ctx.request_repaint_after(std::time::Duration::from_millis(50));
        }
    }

    fn insert_texture(&mut self, sha256: String, handle: egui::TextureHandle) {
        self.lru_order.retain(|k| k != &sha256);
        self.lru_order.push_back(sha256.clone());
        self.textures.insert(sha256, handle);
        while self.lru_order.len() > MAX_CACHED_TEXTURES {
            if let Some(oldest) = self.lru_order.pop_front() {
                self.textures.remove(&oldest);
            }
        }
    }

    pub fn get_or_load(
        &mut self,
        ctx: &egui::Context,
        blobs: &BlobStore,
        sha256: &str,
    ) -> ImageState<'_> {
        if self.textures.contains_key(sha256) {
            // Bump LRU recency
            self.lru_order.retain(|k| k != sha256);
            self.lru_order.push_back(sha256.to_string());
            return ImageState::Ready(self.textures.get(sha256).unwrap());
        }
        if self.failed.contains(sha256) {
            return ImageState::Unsupported;
        }
        if !self.pending.contains(sha256) {
            self.pending.insert(sha256.to_string());
            let sha = sha256.to_string();
            let store = blobs.clone();
            let tx = self.tx.clone();
            let ctx_clone = ctx.clone();
            std::thread::spawn(move || {
                let color_image = decode_blob_image(&store, &sha);
                let _ = tx.send(DecodedImage {
                    sha256: sha,
                    color_image,
                });
                ctx_clone.request_repaint();
            });
        }
        ImageState::Loading
    }
}

pub enum ImageState<'a> {
    Ready(&'a egui::TextureHandle),
    Loading,
    Unsupported,
}

fn decode_blob_image(blobs: &BlobStore, sha256: &str) -> Option<egui::ColorImage> {
    let bytes = blobs.get_bytes(sha256).ok()?;
    let reader = ImageReader::new(Cursor::new(&bytes))
        .with_guessed_format()
        .ok()?;
    let img = reader.decode().ok()?;
    let resized = if img.width() > MAX_PREVIEW_DIM || img.height() > MAX_PREVIEW_DIM {
        img.thumbnail(MAX_PREVIEW_DIM, MAX_PREVIEW_DIM)
    } else {
        img
    };
    let rgba = resized.to_rgba8();
    let size = [rgba.width() as usize, rgba.height() as usize];
    Some(egui::ColorImage::from_rgba_unmultiplied(size, rgba.as_raw()))
}
