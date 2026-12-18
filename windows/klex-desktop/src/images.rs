//! Artwork: fetched and decoded in the background, uploaded as textures, cached by server id +
//! path + size (never by URL, which carries the winning address), least recently used dropped.

use std::collections::HashMap;
use std::sync::Arc;
use std::sync::mpsc::{Receiver, Sender, channel};

use egui::{ColorImage, TextureHandle, TextureOptions};
use klex_core::http::Http;
use tokio::sync::Semaphore;

use crate::rt;

enum Slot {
    Loading,
    /// The texture, the frame it was last used, and when it arrived (for the fade-in).
    Ready(TextureHandle, u64, std::time::Instant),
    Failed,
}

pub struct Images {
    http: Http,
    slots: HashMap<String, Slot>,
    tx: Sender<(String, Option<ColorImage>)>,
    rx: Receiver<(String, Option<ColorImage>)>,
    limit: Arc<Semaphore>,
    frame: u64,
}

const MAX_TEXTURES: usize = 600;

/// A loaded image and its fade-in opacity.
#[derive(Clone)]
pub struct Art {
    pub tex: TextureHandle,
    pub alpha: f32,
}

impl Images {
    pub fn new(http: Http) -> Images {
        let (tx, rx) = channel();
        Images {
            http,
            slots: HashMap::new(),
            tx,
            rx,
            limit: Arc::new(Semaphore::new(8)),
            frame: 0,
        }
    }

    /// Call once per frame: uploads finished images and drops old ones.
    pub fn pump(&mut self, ctx: &egui::Context) {
        self.frame += 1;
        while let Ok((key, img)) = self.rx.try_recv() {
            let slot = match img {
                Some(img) => Slot::Ready(
                    ctx.load_texture(&key, img, TextureOptions::LINEAR),
                    self.frame,
                    std::time::Instant::now(),
                ),
                None => Slot::Failed,
            };
            self.slots.insert(key, slot);
        }
        if self.slots.len() > MAX_TEXTURES {
            let mut ready: Vec<(String, u64)> = self
                .slots
                .iter()
                .filter_map(|(k, s)| {
                    if let Slot::Ready(_, f, _) = s {
                        Some((k.clone(), *f))
                    } else {
                        None
                    }
                })
                .collect();
            ready.sort_by_key(|r| r.1);
            for (k, _) in ready.into_iter().take(self.slots.len() - MAX_TEXTURES) {
                self.slots.remove(&k);
            }
        }
    }

    /// The texture for `key` when loaded; starts loading `url` (with `headers`) otherwise.
    pub fn get(
        &mut self,
        ctx: &egui::Context,
        key: &str,
        url: Option<String>,
        headers: Vec<(&'static str, String)>,
    ) -> Option<TextureHandle> {
        self.get_art(ctx, key, url, headers).map(|a| a.tex)
    }

    /// Like [`Images::get`], with the fade-in opacity (0→1 over `theme::BASE` after it arrived;
    /// asks for frames only during the fade, and is 1 at once under Reduce motion).
    pub fn get_art(
        &mut self,
        ctx: &egui::Context,
        key: &str,
        url: Option<String>,
        headers: Vec<(&'static str, String)>,
    ) -> Option<Art> {
        match self.slots.get_mut(key) {
            Some(Slot::Ready(t, used, at)) => {
                *used = self.frame;
                let alpha = if crate::ui::motion::reduced() {
                    1.0
                } else {
                    crate::ui::motion::progress(ctx, *at, crate::theme::BASE)
                };
                return Some(Art {
                    tex: t.clone(),
                    alpha,
                });
            }
            Some(_) => return None,
            None => {}
        }
        let url = url?;
        self.slots.insert(key.to_string(), Slot::Loading);
        let (http, tx, key, limit, ctx) = (
            self.http.clone(),
            self.tx.clone(),
            key.to_string(),
            self.limit.clone(),
            ctx.clone(),
        );
        rt::fire(async move {
            let _permit = limit.acquire_owned().await;
            let hdrs: Vec<(&str, &str)> = headers.iter().map(|(k, v)| (*k, v.as_str())).collect();
            let img = match http.get_bytes(&url, &hdrs).await {
                Ok(bytes) => tokio::task::spawn_blocking(move || decode(&bytes))
                    .await
                    .ok()
                    .flatten(),
                Err(_) => None,
            };
            let _ = tx.send((key, img));
            ctx.request_repaint();
        });
        None
    }
}

fn decode(bytes: &[u8]) -> Option<ColorImage> {
    let img = image::load_from_memory(bytes).ok()?.to_rgba8();
    let (w, h) = img.dimensions();
    Some(ColorImage::from_rgba_unmultiplied(
        [w as usize, h as usize],
        img.as_raw(),
    ))
}
