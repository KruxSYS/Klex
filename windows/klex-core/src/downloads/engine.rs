//! The download engine (Android's Media3 DownloadManager + `KlexDownloads`): one folder per
//! download (`items/<id>/`: record.json, state.json, meta.xml, media.part → media.<ext>), a set
//! number running at once, HTTP Range resume after a dropped connection, a pause or a restart,
//! and no token at rest — the server's current address and token are asked for per request
//! (`Resolver`) and the token goes in the `X-Plex-Token` header only.

use std::collections::HashMap;
use std::path::{Path, PathBuf};
use std::sync::atomic::{AtomicBool, AtomicUsize, Ordering};
use std::sync::{Arc, Mutex};
use std::time::{Duration, Instant};

use futures_util::StreamExt;
use tokio::io::AsyncWriteExt;

use super::format::{DownloadStatus, EngineState, status_of};
use super::lists::DownloadEntry;
use super::record::DownloadRecord;
use super::*;

/// Server id → (its current base URL, its current token). None = no sign-in or unknown server.
pub type Resolver = Arc<dyn Fn(&str) -> Option<(String, String)> + Send + Sync>;
pub type Wake = Arc<dyn Fn() + Send + Sync>;

/// Transport errors retried (with Range) before a download fails.
pub const MAX_RETRIES: u32 = 3;

#[derive(serde::Serialize, serde::Deserialize)]
struct StateFile {
    state: EngineState,
}

struct Item {
    record: DownloadRecord,
    state: EngineState,
    bytes: i64,
    bps: Option<i64>,
    cancel: Option<Arc<AtomicBool>>,
}

struct Inner {
    root: PathBuf,
    http: reqwest::Client,
    resolver: Resolver,
    wake: Wake,
    items: Mutex<HashMap<String, Item>>,
    parallel: AtomicUsize,
    /// Held: nothing new starts (metered connection, Settings).
    waiting: Mutex<Option<String>>,
    kick: tokio::sync::Notify,
}

#[derive(Clone)]
pub struct Engine {
    inner: Arc<Inner>,
}

impl Engine {
    /// Reads every download under `root` (a download that was running is queued again and
    /// resumes from its `.part` file) and starts the scheduler on `rt`.
    pub fn open(
        rt: &tokio::runtime::Handle,
        root: PathBuf,
        http: reqwest::Client,
        resolver: Resolver,
        parallel: usize,
        wake: Wake,
    ) -> Engine {
        let mut items = HashMap::new();
        if let Ok(dirs) = std::fs::read_dir(root.join(ITEMS_DIR)) {
            for d in dirs.flatten() {
                let dir = d.path();
                let Some(record) = std::fs::read_to_string(dir.join(RECORD_FILE))
                    .ok()
                    .and_then(|t| DownloadRecord::from_json_text(&t))
                else {
                    continue;
                };
                let state = std::fs::read_to_string(dir.join(STATE_FILE))
                    .ok()
                    .and_then(|t| serde_json::from_str::<StateFile>(&t).ok())
                    .map(|s| s.state)
                    .unwrap_or(EngineState::Failed);
                let state = match state {
                    EngineState::Downloading => EngineState::Queued,
                    EngineState::Removing => {
                        let _ = std::fs::remove_dir_all(&dir);
                        continue;
                    }
                    s => s,
                };
                let bytes = on_disk(&dir, &record);
                items.insert(
                    record.id.clone(),
                    Item {
                        record,
                        state,
                        bytes,
                        bps: None,
                        cancel: None,
                    },
                );
            }
        }
        let inner = Arc::new(Inner {
            root,
            http,
            resolver,
            wake,
            items: Mutex::new(items),
            parallel: AtomicUsize::new(parallel.clamp(1, 3)),
            waiting: Mutex::new(None),
            kick: tokio::sync::Notify::new(),
        });
        rt.spawn(scheduler(inner.clone()));
        Engine { inner }
    }

    pub fn root(&self) -> &Path {
        &self.inner.root
    }

    /// Queues a download: its record and the (scrubbed) metadata reply are written first.
    pub fn add(
        &self,
        mut record: DownloadRecord,
        meta_xml: Option<&str>,
        token: Option<&str>,
    ) -> std::io::Result<()> {
        let dir = item_dir(&self.inner.root, &record.id);
        std::fs::create_dir_all(&dir)?;
        if let Some(xml) = meta_xml {
            write_atomic(&dir.join(META_FILE), scrub(xml, token).as_bytes())?;
        }
        record.failure = None;
        save_record(&dir, &record)?;
        save_state(&dir, EngineState::Queued)?;
        let bytes = on_disk(&dir, &record);
        self.inner.items.lock().unwrap().insert(
            record.id.clone(),
            Item {
                record,
                state: EngineState::Queued,
                bytes,
                bps: None,
                cancel: None,
            },
        );
        self.inner.kick.notify_one();
        Ok(())
    }

    pub fn has(&self, id: &str) -> bool {
        self.inner.items.lock().unwrap().contains_key(id)
    }

    pub fn pause(&self, id: &str) {
        self.set_state(id, EngineState::Paused, true);
    }

    /// Resume a paused download, or retry a failed one (continues from its `.part`).
    pub fn resume(&self, id: &str) {
        self.set_state(id, EngineState::Queued, false);
        self.inner.kick.notify_one();
    }

    pub fn delete(&self, id: &str) {
        let removed = self.inner.items.lock().unwrap().remove(id);
        if let Some(it) = removed
            && let Some(c) = it.cancel
        {
            c.store(true, Ordering::SeqCst);
        }
        let dir = item_dir(&self.inner.root, id);
        let _ = save_state(&dir, EngineState::Removing);
        let _ = std::fs::remove_dir_all(&dir);
        (self.inner.wake)();
    }

    pub fn set_parallel(&self, n: usize) {
        self.inner.parallel.store(n.clamp(1, 3), Ordering::SeqCst);
        self.inner.kick.notify_one();
    }

    /// Hold queued downloads (e.g. "Waiting for Wi-Fi or Ethernet"); None lets them run.
    pub fn set_waiting(&self, reason: Option<String>) {
        *self.inner.waiting.lock().unwrap() = reason;
        self.inner.kick.notify_one();
    }

    /// Replace a record (progress, watched, pending report) and save it.
    pub fn update_record(&self, record: DownloadRecord) {
        let dir = item_dir(&self.inner.root, &record.id);
        let _ = save_record(&dir, &record);
        if let Some(it) = self.inner.items.lock().unwrap().get_mut(&record.id) {
            it.record = record;
        }
    }

    /// The finished file of a download.
    pub fn media_path(&self, id: &str) -> Option<PathBuf> {
        let items = self.inner.items.lock().unwrap();
        let it = items.get(id).filter(|i| i.state == EngineState::Done)?;
        let p = item_dir(&self.inner.root, id).join(media_file_name(&it.record.part_key));
        p.exists().then_some(p)
    }

    pub fn entries(&self) -> Vec<DownloadEntry> {
        let waiting = self.inner.waiting.lock().unwrap().clone();
        let items = self.inner.items.lock().unwrap();
        let mut v: Vec<DownloadEntry> = items
            .values()
            .map(|it| {
                let pct = (it.record.size_bytes > 0)
                    .then(|| it.bytes as f32 * 100.0 / it.record.size_bytes as f32);
                DownloadEntry {
                    record: it.record.clone(),
                    status: status_of(
                        Some(it.state),
                        pct,
                        waiting.as_deref(),
                        it.bps,
                        it.record.failure.as_deref(),
                    ),
                    bytes_downloaded: it.bytes,
                }
            })
            .collect();
        v.sort_by_key(|e| (e.record.added_at, e.record.id.clone()));
        v
    }

    pub fn status(&self, id: &str) -> Option<DownloadStatus> {
        self.entries()
            .into_iter()
            .find(|e| e.record.id == id)
            .map(|e| e.status)
    }

    fn set_state(&self, id: &str, state: EngineState, cancel: bool) {
        let mut items = self.inner.items.lock().unwrap();
        if let Some(it) = items.get_mut(id) {
            if it.state == EngineState::Done {
                return;
            }
            if cancel && let Some(c) = it.cancel.take() {
                c.store(true, Ordering::SeqCst);
            }
            it.state = state;
            it.bps = None;
            if state == EngineState::Queued {
                it.record.failure = None;
            }
            let dir = item_dir(&self.inner.root, id);
            let _ = save_state(&dir, state);
            let _ = save_record(&dir, &it.record);
        }
        drop(items);
        (self.inner.wake)();
    }
}

fn on_disk(dir: &Path, r: &DownloadRecord) -> i64 {
    let len = |p: PathBuf| std::fs::metadata(p).map(|m| m.len() as i64).ok();
    len(dir.join(media_file_name(&r.part_key)))
        .or_else(|| len(dir.join(PART_FILE)))
        .unwrap_or(0)
}

fn write_atomic(path: &Path, bytes: &[u8]) -> std::io::Result<()> {
    let tmp = path.with_extension("tmp");
    std::fs::write(&tmp, bytes)?;
    std::fs::rename(&tmp, path)
}

fn save_record(dir: &Path, r: &DownloadRecord) -> std::io::Result<()> {
    std::fs::create_dir_all(dir)?;
    write_atomic(&dir.join(RECORD_FILE), r.to_json().to_string().as_bytes())
}

fn save_state(dir: &Path, s: EngineState) -> std::io::Result<()> {
    if !dir.exists() {
        return Ok(());
    }
    write_atomic(
        &dir.join(STATE_FILE),
        serde_json::to_string(&StateFile { state: s })
            .unwrap_or_default()
            .as_bytes(),
    )
}

async fn scheduler(inner: Arc<Inner>) {
    loop {
        // Weak: stop when the engine is gone.
        if Arc::strong_count(&inner) <= 1 {
            return;
        }
        let start: Vec<(String, Arc<AtomicBool>)> = {
            let held = inner.waiting.lock().unwrap().is_some();
            let mut items = inner.items.lock().unwrap();
            let running = items
                .values()
                .filter(|i| i.state == EngineState::Downloading)
                .count();
            let room = inner
                .parallel
                .load(Ordering::SeqCst)
                .saturating_sub(running);
            let mut queued: Vec<&mut Item> = items
                .values_mut()
                .filter(|i| i.state == EngineState::Queued && !held)
                .collect();
            queued.sort_by_key(|i| (i.record.added_at, i.record.id.clone()));
            queued
                .into_iter()
                .take(room)
                .map(|it| {
                    let c = Arc::new(AtomicBool::new(false));
                    it.state = EngineState::Downloading;
                    it.cancel = Some(c.clone());
                    let _ = save_state(
                        &item_dir(&inner.root, &it.record.id),
                        EngineState::Downloading,
                    );
                    (it.record.id.clone(), c)
                })
                .collect()
        };
        for (id, cancel) in start {
            tokio::spawn(run(inner.clone(), id, cancel));
        }
        let _ = tokio::time::timeout(Duration::from_millis(500), inner.kick.notified()).await;
    }
}

enum Outcome {
    Done,
    Cancelled,
    /// Worth another try with Range (a dropped connection).
    Retry(String),
    /// The server sent one range of the file (206): ask for the next one at once.
    More,
    Failed(String),
}

async fn run(inner: Arc<Inner>, id: String, cancel: Arc<AtomicBool>) {
    let mut tries = 0;
    let outcome = loop {
        match fetch(&inner, &id, &cancel).await {
            Outcome::More => tries = 0,
            Outcome::Retry(why) if tries < MAX_RETRIES && !cancel.load(Ordering::SeqCst) => {
                tries += 1;
                tokio::time::sleep(Duration::from_millis(500 * tries as u64)).await;
                let _ = why;
            }
            Outcome::Retry(why) => break Outcome::Failed(why),
            o => break o,
        }
    };
    let dir = item_dir(&inner.root, &id);
    let mut items = inner.items.lock().unwrap();
    if let Some(it) = items.get_mut(&id) {
        it.bps = None;
        match outcome {
            Outcome::Done => {
                it.state = EngineState::Done;
                it.record.failure = None;
                it.bytes = on_disk(&dir, &it.record).max(it.bytes);
            }
            Outcome::Failed(why) => {
                it.state = EngineState::Failed;
                it.record.failure = Some(why);
            }
            Outcome::Cancelled | Outcome::Retry(_) | Outcome::More => {}
        }
        if it.cancel.as_ref().is_some_and(|c| Arc::ptr_eq(c, &cancel)) {
            it.cancel = None;
        }
        let _ = save_state(&dir, it.state);
        let _ = save_record(&dir, &it.record);
    }
    drop(items);
    inner.kick.notify_one();
    (inner.wake)();
}

async fn fetch(inner: &Arc<Inner>, id: &str, cancel: &AtomicBool) -> Outcome {
    let record = match inner.items.lock().unwrap().get(id) {
        Some(it) => it.record.clone(),
        None => return Outcome::Cancelled,
    };
    let dir = item_dir(&inner.root, id);
    let part = dir.join(PART_FILE);
    let Some((base, token)) = (inner.resolver)(&record.server_id) else {
        return Outcome::Failed(SIGN_IN.into());
    };
    let Some(url) = resolve(&request_uri(&record.server_id, &record.part_key), &base) else {
        return Outcome::Failed("Download failed".into());
    };
    let have = tokio::fs::metadata(&part)
        .await
        .map(|m| m.len())
        .unwrap_or(0);
    let mut req = inner
        .http
        .get(&url)
        .header("X-Plex-Token", token)
        .header("Accept", "*/*");
    if have > 0 {
        req = req.header("Range", format!("bytes={have}-"));
    }
    let resp = match req.send().await {
        Ok(r) => r,
        Err(e) => return Outcome::Retry(io_reason(&format!("{e:?}"))),
    };
    let status = resp.status().as_u16();
    if status == 416 && have > 0 {
        // Everything is already here.
        return finish(inner, id, &dir, &part, &record).await;
    }
    if !(200..300).contains(&status) {
        let why = http_reason(status);
        return if status >= 500 {
            Outcome::Retry(why)
        } else {
            Outcome::Failed(why)
        };
    }
    let resumed = status == 206 && have > 0;
    // ✅ "bytes a-b/total": a server may answer in pieces (the screenshot mock caps each reply at
    // 8 MiB); the file is done only at `total`, never at the end of one reply.
    let range_total = resp
        .headers()
        .get("content-range")
        .and_then(|v| v.to_str().ok())
        .and_then(|v| v.rsplit('/').next())
        .and_then(|t| t.trim().parse::<i64>().ok());
    let total = range_total.unwrap_or_else(|| {
        resp.content_length()
            .map(|l| l as i64 + if resumed { have as i64 } else { 0 })
            .unwrap_or(record.size_bytes)
    });
    let mut file = match if resumed {
        tokio::fs::OpenOptions::new().append(true).open(&part).await
    } else {
        tokio::fs::File::create(&part).await
    } {
        Ok(f) => f,
        Err(e) => return Outcome::Failed(io_reason(&e.to_string())),
    };
    let mut written = if resumed { have as i64 } else { 0 };
    let (mut window_at, mut window_bytes) = (Instant::now(), 0i64);
    let mut stream = resp.bytes_stream();
    while let Some(chunk) = stream.next().await {
        if cancel.load(Ordering::SeqCst) {
            let _ = file.flush().await;
            return Outcome::Cancelled;
        }
        let chunk = match chunk {
            Ok(c) => c,
            Err(e) => {
                let _ = file.flush().await;
                return Outcome::Retry(io_reason(&format!("{e:?}")));
            }
        };
        if let Err(e) = file.write_all(&chunk).await {
            return Outcome::Failed(io_reason(&e.to_string()));
        }
        written += chunk.len() as i64;
        window_bytes += chunk.len() as i64;
        let dt = window_at.elapsed();
        let bps =
            (dt >= Duration::from_secs(1)).then(|| (window_bytes as f64 / dt.as_secs_f64()) as i64);
        if let Some(it) = inner.items.lock().unwrap().get_mut(id) {
            it.bytes = written;
            if bps.is_some() {
                it.bps = bps;
            }
        }
        if bps.is_some() {
            window_at = Instant::now();
            window_bytes = 0;
            (inner.wake)();
        }
    }
    if let Err(e) = file.flush().await {
        return Outcome::Failed(io_reason(&e.to_string()));
    }
    drop(file);
    if total > 0 && written < total {
        let piece_ended = status == 206 && range_total.is_some();
        return if piece_ended {
            Outcome::More
        } else {
            Outcome::Retry("Network or storage error".into())
        };
    }
    finish(inner, id, &dir, &part, &record).await
}

async fn finish(
    inner: &Arc<Inner>,
    id: &str,
    dir: &Path,
    part: &Path,
    record: &DownloadRecord,
) -> Outcome {
    let dest = dir.join(media_file_name(&record.part_key));
    if let Err(e) = tokio::fs::rename(part, &dest).await {
        return Outcome::Failed(io_reason(&e.to_string()));
    }
    let len = tokio::fs::metadata(&dest)
        .await
        .map(|m| m.len() as i64)
        .unwrap_or(0);
    if let Some(it) = inner.items.lock().unwrap().get_mut(id) {
        it.bytes = len;
        if it.record.size_bytes <= 0 {
            it.record.size_bytes = len;
        }
    }
    Outcome::Done
}
