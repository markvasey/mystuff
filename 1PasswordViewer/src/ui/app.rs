use crate::settings::AppSettings;
use crate::ui::item_detail::render_item_detail;
use crate::ui::item_list::{render_item_list, sort_indices, SortOrder};
use crate::ui::platform::{pick_vault_folder_async, ClipboardManager, FolderPickResult};
use crate::ui::sidebar::render_sidebar;
use crate::ui::vault_picker::render_vault_picker;
use crate::vault::{
    filter_item_indices, open_and_decrypt_vault, validate_vault_dir, CategoryFilter, OpenedVault,
    VaultError,
};
use eframe::egui;
use std::collections::HashSet;
use std::path::PathBuf;
use std::sync::mpsc::{self, Receiver};
use std::time::Duration;
use zeroize::{Zeroize, Zeroizing};

pub struct OnePasswordViewerApp {
    settings: AppSettings,
    settings_path: PathBuf,

    // Picker / Unlock state
    selected_vault_path: Option<String>,
    password_input: String,
    show_password: bool,
    manual_path_input: String,
    show_manual_add: bool,
    focus_password: bool,
    error_message: Option<String>,
    unlock_rx: Option<Receiver<Result<OpenedVault, VaultError>>>,
    folder_pick_rx: Option<Receiver<FolderPickResult>>,

    // Opened vault (Home view) state
    opened_vault: Option<OpenedVault>,
    selected_category: CategoryFilter,
    search_query: String,
    sort_order: SortOrder,
    include_trash_in_categories: bool,
    show_raw_json: bool,
    selected_item_uuid: Option<String>,
    revealed_fields: HashSet<String>,
    focus_search: bool,

    // Clipboard manager
    clipboard: ClipboardManager,
}

impl OnePasswordViewerApp {
    pub fn new(cc: &eframe::CreationContext<'_>) -> Self {
        let (settings, settings_path, load_err) = AppSettings::load_default();
        let selected_vault_path = settings
            .last_vault_path
            .clone()
            .or_else(|| settings.vaults.first().map(|v| v.path.clone()));

        apply_theme(&cc.egui_ctx, settings.dark_mode);

        Self {
            settings,
            settings_path,
            selected_vault_path,
            password_input: String::new(),
            show_password: false,
            manual_path_input: String::new(),
            show_manual_add: false,
            focus_password: true,
            error_message: load_err,
            unlock_rx: None,
            folder_pick_rx: None,
            opened_vault: None,
            selected_category: CategoryFilter::All,
            search_query: String::new(),
            sort_order: SortOrder::FavoritesThenTitle,
            include_trash_in_categories: false,
            show_raw_json: false,
            selected_item_uuid: None,
            revealed_fields: HashSet::new(),
            focus_search: false,
            clipboard: ClipboardManager::new(),
        }
    }

    fn save_settings(&mut self) {
        if let Err(e) = self.settings.save_to_path(&self.settings_path) {
            self.error_message = Some(e);
        }
    }

    fn add_vault_path(&mut self, path: PathBuf) {
        match validate_vault_dir(&path) {
            Ok(_) => {
                let added = self.settings.add_or_update_vault(&path, None);
                self.selected_vault_path = Some(added);
                self.manual_path_input.clear();
                self.show_manual_add = false;
                self.error_message = None;
                self.focus_password = true;
                self.save_settings();
            }
            Err(e) => {
                self.error_message = Some(format!(
                    "Selected folder is not a valid .opvault directory: {e}"
                ));
            }
        }
    }

    fn start_unlock(&mut self, vault_path: PathBuf) {
        self.error_message = None;
        // Move password into a Zeroizing buffer and immediately wipe the UI input field
        let pw = Zeroizing::new(std::mem::take(&mut self.password_input));
        self.show_password = false;

        let (tx, rx) = mpsc::channel();
        self.unlock_rx = Some(rx);

        std::thread::spawn(move || {
            let res = open_and_decrypt_vault(&vault_path, &pw);
            // `pw` is automatically zeroized on drop here
            let _ = tx.send(res);
        });
    }

    fn lock_vault(&mut self) {
        // Dropping OpenedVault zeroizes all decrypted item secrets via Drop
        self.opened_vault = None;
        self.password_input.zeroize();
        self.search_query.zeroize();
        self.selected_item_uuid = None;
        self.revealed_fields.clear();
        self.selected_category = CategoryFilter::All;
        self.error_message = None;
        self.focus_password = true;
        self.clipboard.clear_secret_if_matching();
    }

    fn poll_background_tasks(&mut self, ctx: &egui::Context) {
        // Poll folder picker
        if let Some(ref rx) = self.folder_pick_rx {
            if let Ok(res) = rx.try_recv() {
                self.folder_pick_rx = None;
                match res {
                    FolderPickResult::Selected(path) => self.add_vault_path(path),
                    FolderPickResult::Cancelled => {}
                    FolderPickResult::Error(e) => {
                        self.error_message = Some(e);
                        self.show_manual_add = true;
                    }
                }
            } else {
                ctx.request_repaint_after(Duration::from_millis(100));
            }
        }

        // Poll unlock worker
        if let Some(ref rx) = self.unlock_rx {
            if let Ok(res) = rx.try_recv() {
                self.unlock_rx = None;
                match res {
                    Ok(vault) => {
                        self.settings.mark_vault_opened(&vault.path);
                        self.save_settings();
                        self.selected_item_uuid = vault.items.first().map(|i| i.uuid.clone());
                        self.opened_vault = Some(vault);
                        self.selected_category = CategoryFilter::All;
                        self.search_query.clear();
                        self.revealed_fields.clear();
                        self.error_message = None;
                        self.focus_search = true;
                    }
                    Err(e) => {
                        self.error_message = Some(match e {
                            VaultError::Crypto(_) => {
                                "Incorrect master password (or vault data could not be verified)."
                                    .to_string()
                            }
                            other => other.to_string(),
                        });
                        self.focus_password = true;
                    }
                }
            } else {
                ctx.request_repaint_after(Duration::from_millis(50));
            }
        }
    }
}

impl Drop for OnePasswordViewerApp {
    fn drop(&mut self) {
        self.password_input.zeroize();
        self.search_query.zeroize();
        self.opened_vault = None;
        self.clipboard.clear_secret_if_matching();
    }
}

fn apply_theme(ctx: &egui::Context, dark_mode: bool) {
    if dark_mode {
        ctx.set_visuals(egui::Visuals::dark());
    } else {
        ctx.set_visuals(egui::Visuals::light());
    }
}

impl eframe::App for OnePasswordViewerApp {
    fn update(&mut self, ctx: &egui::Context, _frame: &mut eframe::Frame) {
        self.poll_background_tasks(ctx);
        self.clipboard.tick();
        if self.clipboard.remaining_clear_seconds().is_some() {
            ctx.request_repaint_after(Duration::from_millis(500));
        }

        if self.opened_vault.is_none() {
            let actions = render_vault_picker(
                ctx,
                &mut self.settings,
                &self.settings_path,
                &mut self.selected_vault_path,
                &mut self.password_input,
                &mut self.show_password,
                &mut self.manual_path_input,
                &mut self.show_manual_add,
                self.unlock_rx.is_some(),
                self.folder_pick_rx.is_some(),
                &self.error_message,
                &mut self.focus_password,
            );

            if actions.settings_changed {
                apply_theme(ctx, self.settings.dark_mode);
                self.save_settings();
            }
            if actions.browse_clicked {
                let start_dir = self
                    .selected_vault_path
                    .as_deref()
                    .map(PathBuf::from)
                    .and_then(|p| p.parent().map(|pp| pp.to_path_buf()));
                self.folder_pick_rx = Some(pick_vault_folder_async(start_dir));
            }
            if let Some(manual_path) = actions.add_manual_path {
                self.add_vault_path(manual_path);
            }
            if let Some(remove_path) = actions.remove_vault_path {
                self.settings.remove_vault(&remove_path);
                if self.selected_vault_path.as_deref() == Some(remove_path.as_str()) {
                    self.selected_vault_path = self.settings.last_vault_path.clone();
                }
                self.save_settings();
            }
            if let Some(unlock_path) = actions.unlock_requested {
                self.start_unlock(unlock_path);
            }
            return;
        }

        // Keyboard shortcuts in Home view: Ctrl+F focuses search, Ctrl+L locks vault
        if ctx.input(|i| i.modifiers.command && i.key_pressed(egui::Key::F)) {
            self.focus_search = true;
        }
        if ctx.input(|i| i.modifiers.command && i.key_pressed(egui::Key::L)) {
            self.lock_vault();
            return;
        }

        let mut lock_clicked = false;
        let mut theme_toggled = false;

        // Top Toolbar
        egui::TopBottomPanel::top("home_toolbar").show(ctx, |ui| {
            ui.add_space(4.0);
            ui.horizontal(|ui| {
                if ui
                    .button("Lock / Switch Vault")
                    .on_hover_text("Wipes decrypted data from memory (Ctrl+L)")
                    .clicked()
                {
                    lock_clicked = true;
                }

                ui.separator();

                if let Some(ref vault) = self.opened_vault {
                    let vault_label = self
                        .settings
                        .vaults
                        .iter()
                        .find(|v| std::path::Path::new(&v.path) == vault.path)
                        .map(|v| v.name.as_str())
                        .or(vault.profile.profile_name.as_deref())
                        .unwrap_or("Vault");
                    ui.strong(vault_label);
                    ui.label(
                        egui::RichText::new(format!("({} total items)", vault.items.len()))
                            .small()
                            .weak(),
                    );
                }

                ui.with_layout(egui::Layout::right_to_left(egui::Align::Center), |ui| {
                    let theme_label = if self.settings.dark_mode {
                        "Light"
                    } else {
                        "Dark"
                    };
                    if ui.button(theme_label).clicked() {
                        self.settings.dark_mode = !self.settings.dark_mode;
                        theme_toggled = true;
                    }

                    ui.checkbox(&mut self.show_raw_json, "Raw JSON");
                    ui.checkbox(&mut self.include_trash_in_categories, "Show Trash");
                });
            });
            ui.add_space(4.0);
        });

        if theme_toggled {
            apply_theme(ctx, self.settings.dark_mode);
            self.save_settings();
        }
        if lock_clicked {
            self.lock_vault();
            return;
        }

        // Bottom Status Bar
        egui::TopBottomPanel::bottom("status_bar").show(ctx, |ui| {
            ui.horizontal(|ui| {
                ui.label(egui::RichText::new("Unlocked").small().weak());

                if let Some(secs) = self.clipboard.remaining_clear_seconds() {
                    ui.separator();
                    ui.colored_label(
                        egui::Color32::from_rgb(230, 180, 60),
                        format!("Secret in clipboard — auto-clears in {secs}s"),
                    );
                    if ui.small_button("Clear Now").clicked() {
                        self.clipboard.clear_secret_if_matching();
                    }
                } else if let Some(msg) = self.clipboard.recent_status() {
                    ui.separator();
                    ui.label(egui::RichText::new(msg).small());
                }

                if let Some(ref err) = self.error_message {
                    ui.separator();
                    ui.colored_label(egui::Color32::from_rgb(220, 90, 90), err);
                }

                if let Some(ref vault) = self.opened_vault {
                    if !vault.load_warnings.is_empty() {
                        ui.with_layout(egui::Layout::right_to_left(egui::Align::Center), |ui| {
                            ui.label(
                                egui::RichText::new(format!(
                                    "{} load warning(s)",
                                    vault.load_warnings.len()
                                ))
                                .small()
                                .weak(),
                            )
                            .on_hover_text(vault.load_warnings.join("\n"));
                        });
                    }
                }
            });
        });

        // Compute filtered + sorted item indices
        let (sidebar_res, mut filtered_indices) = {
            let vault = self.opened_vault.as_ref().unwrap();
            let sres = render_sidebar(
                ctx,
                &vault.items,
                &mut self.selected_category,
                self.include_trash_in_categories,
                &mut self.settings.show_empty_categories,
            );
            let mut indices = filter_item_indices(
                &vault.items,
                &self.selected_category,
                &self.search_query,
                self.include_trash_in_categories,
            );
            sort_indices(&vault.items, &mut indices, self.sort_order);
            (sres, indices)
        };

        if sidebar_res.show_empty_toggled {
            self.save_settings();
        }
        if sidebar_res.category_changed {
            self.revealed_fields.clear();
        }

        // Keep selected_item_uuid pointing to an item in the current filtered list if possible
        {
            let vault = self.opened_vault.as_ref().unwrap();
            let current_in_list = self.selected_item_uuid.as_deref().is_some_and(|u| {
                filtered_indices
                    .iter()
                    .any(|&idx| vault.items[idx].uuid == u)
            });
            if !current_in_list {
                self.selected_item_uuid = filtered_indices
                    .first()
                    .map(|&idx| vault.items[idx].uuid.clone());
                self.revealed_fields.clear();
            }

            let list_sel_changed = render_item_list(
                ctx,
                &vault.items,
                &filtered_indices,
                &self.selected_category,
                &mut self.search_query,
                &mut self.sort_order,
                &mut self.selected_item_uuid,
                &mut self.focus_search,
            );
            if list_sel_changed {
                self.revealed_fields.clear();
            }

            // Re-sort if user changed sort_order combo (handled next frame cleanly too)
            let _ = &mut filtered_indices;

            let selected_item = self
                .selected_item_uuid
                .as_deref()
                .and_then(|u| vault.items.iter().find(|i| i.uuid == u));

            render_item_detail(
                ctx,
                selected_item,
                self.show_raw_json,
                &mut self.revealed_fields,
                &mut self.clipboard,
                self.settings.clipboard_clear_seconds,
                &mut self.error_message,
            );
        }
    }
}
