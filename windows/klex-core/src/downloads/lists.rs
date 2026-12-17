//! The Downloads screen: statistics, grouping, bulk deletes and the storage limit (Android
//! `DownloadLists.kt`).

use super::format::{DownloadStatus, size};
use super::record::DownloadRecord;

/// A download as listed: its record, where it stands and how much of it is on disk.
#[derive(Debug, Clone, PartialEq)]
pub struct DownloadEntry {
    pub record: DownloadRecord,
    pub status: DownloadStatus,
    pub bytes_downloaded: i64,
}

impl DownloadEntry {
    pub fn id(&self) -> &str {
        &self.record.id
    }
    /// Space it takes now (what deleting it frees).
    pub fn on_disk_bytes(&self) -> i64 {
        if self.status == DownloadStatus::Done {
            self.record.size_bytes.max(self.bytes_downloaded)
        } else {
            self.bytes_downloaded
        }
    }
    /// Bytes still to fetch.
    pub fn remaining_bytes(&self) -> i64 {
        if self.status == DownloadStatus::Done {
            0
        } else {
            (self.record.size_bytes - self.bytes_downloaded).max(0)
        }
    }
}

#[derive(Debug, Clone, PartialEq, Eq, Default)]
pub struct DownloadStats {
    pub movies: usize,
    pub episodes: usize,
    pub shows: usize,
    pub total_bytes: i64,
    pub on_disk_bytes: i64,
    pub completed: usize,
    pub downloading: usize,
    pub queued: usize,
    pub paused: usize,
    pub failed: usize,
    pub watched: usize,
    pub unwatched: usize,
    pub lifetime_bytes: i64,
}

impl DownloadStats {
    pub fn of(entries: &[DownloadEntry], lifetime_bytes: i64) -> DownloadStats {
        let recs: Vec<&DownloadRecord> = entries.iter().map(|e| &e.record).collect();
        let shows: std::collections::HashSet<String> =
            recs.iter().filter_map(|r| r.show_key()).collect();
        let n = |f: &dyn Fn(&DownloadEntry) -> bool| entries.iter().filter(|e| f(e)).count();
        DownloadStats {
            movies: recs.iter().filter(|r| !r.is_episode()).count(),
            episodes: recs.iter().filter(|r| r.is_episode()).count(),
            shows: shows.len(),
            total_bytes: recs.iter().map(|r| r.size_bytes).sum(),
            on_disk_bytes: entries.iter().map(|e| e.on_disk_bytes()).sum(),
            completed: n(&|e| e.status == DownloadStatus::Done),
            downloading: n(&|e| matches!(e.status, DownloadStatus::Downloading { .. })),
            queued: n(&|e| {
                matches!(
                    e.status,
                    DownloadStatus::Queued | DownloadStatus::Waiting(_)
                )
            }),
            paused: n(&|e| matches!(e.status, DownloadStatus::Paused(_))),
            failed: n(&|e| matches!(e.status, DownloadStatus::Failed(_))),
            watched: recs.iter().filter(|r| r.watched).count(),
            unwatched: recs.iter().filter(|r| !r.watched).count(),
            lifetime_bytes,
        }
    }
}

/// One line of the Downloads list.
#[derive(Debug, Clone, PartialEq)]
pub enum DownloadRow {
    Heading(String),
    Show {
        show_key: String,
        title: String,
        episodes: usize,
        bytes: i64,
        seasons: Vec<Option<i32>>,
    },
    Season {
        show_key: String,
        number: Option<i32>,
    },
    Item(Box<DownloadEntry>),
}

impl DownloadRow {
    pub fn key(&self) -> String {
        match self {
            Self::Heading(t) => format!("h:{t}"),
            Self::Show { show_key, .. } => format!("s:{show_key}"),
            Self::Season { show_key, number } => format!("n:{show_key}:{number:?}"),
            Self::Item(e) => format!("i:{}", e.id()),
        }
    }
}

pub fn season_label(number: Option<i32>) -> String {
    match number {
        Some(0) => "Specials".into(),
        Some(n) => format!("Season {n}"),
        None => "Other episodes".into(),
    }
}

pub fn sort_key(title: Option<&str>) -> String {
    let t = title.unwrap_or("").trim().to_lowercase();
    if let Some(r) = t.strip_prefix("the ") {
        r.to_string()
    } else if let Some(r) = t.strip_prefix("a ") {
        r.to_string()
    } else {
        t
    }
}

/// Movies A–Z, then shows A–Z with their seasons and episodes in order (nulls last).
pub fn rows(entries: &[DownloadEntry]) -> Vec<DownloadRow> {
    let mut out = Vec::new();
    let mut movies: Vec<&DownloadEntry> =
        entries.iter().filter(|e| !e.record.is_episode()).collect();
    movies.sort_by(|a, b| {
        (
            sort_key(Some(&a.record.title)),
            a.record.year.unwrap_or(0),
            a.id(),
        )
            .cmp(&(
                sort_key(Some(&b.record.title)),
                b.record.year.unwrap_or(0),
                b.id(),
            ))
    });
    if !movies.is_empty() {
        out.push(DownloadRow::Heading("Movies".into()));
        out.extend(
            movies
                .into_iter()
                .map(|e| DownloadRow::Item(Box::new(e.clone()))),
        );
    }
    let eps: Vec<&DownloadEntry> = entries.iter().filter(|e| e.record.is_episode()).collect();
    if eps.is_empty() {
        return out;
    }
    out.push(DownloadRow::Heading("TV shows".into()));
    let mut groups: Vec<(String, Vec<&DownloadEntry>)> = Vec::new();
    for e in eps {
        let k = e.record.show_key().unwrap_or_default();
        match groups.iter_mut().find(|(g, _)| *g == k) {
            Some((_, v)) => v.push(e),
            None => groups.push((k, vec![e])),
        }
    }
    groups.sort_by(|a, b| {
        (sort_key(a.1[0].record.show_title.as_deref()), &a.0)
            .cmp(&(sort_key(b.1[0].record.show_title.as_deref()), &b.0))
    });
    let nulls_last = |x: Option<i32>| (x.is_none(), x.unwrap_or(0));
    for (show_key, eps) in groups {
        let mut seasons: Vec<Option<i32>> = Vec::new();
        for e in &eps {
            if !seasons.contains(&e.record.season_number) {
                seasons.push(e.record.season_number);
            }
        }
        seasons.sort_by_key(|s| nulls_last(*s));
        out.push(DownloadRow::Show {
            show_key: show_key.clone(),
            title: eps[0]
                .record
                .show_title
                .clone()
                .unwrap_or_else(|| "Unknown show".into()),
            episodes: eps.len(),
            bytes: eps.iter().map(|e| e.record.size_bytes).sum(),
            seasons: seasons.clone(),
        });
        for season in seasons {
            out.push(DownloadRow::Season {
                show_key: show_key.clone(),
                number: season,
            });
            let mut in_season: Vec<&&DownloadEntry> = eps
                .iter()
                .filter(|e| e.record.season_number == season)
                .collect();
            in_season.sort_by(|a, b| {
                (nulls_last(a.record.episode_number), a.id())
                    .cmp(&(nulls_last(b.record.episode_number), b.id()))
            });
            out.extend(
                in_season
                    .into_iter()
                    .map(|e| DownloadRow::Item(Box::new((*e).clone()))),
            );
        }
    }
    out
}

// ------------------------------------------------------------------ selection

pub fn select_watched(entries: &[DownloadEntry]) -> Vec<DownloadEntry> {
    entries
        .iter()
        .filter(|e| e.record.watched)
        .cloned()
        .collect()
}

pub fn select_show(entries: &[DownloadEntry], show_key: &str) -> Vec<DownloadEntry> {
    entries
        .iter()
        .filter(|e| e.record.show_key().as_deref() == Some(show_key))
        .cloned()
        .collect()
}

pub fn select_season(
    entries: &[DownloadEntry],
    show_key: &str,
    season: Option<i32>,
) -> Vec<DownloadEntry> {
    entries
        .iter()
        .filter(|e| {
            e.record.show_key().as_deref() == Some(show_key) && e.record.season_number == season
        })
        .cloned()
        .collect()
}

pub fn bytes_freed(entries: &[DownloadEntry]) -> i64 {
    entries.iter().map(|e| e.on_disk_bytes()).sum()
}

/// "Delete 4 watched downloads? Frees 9.1 GB".
pub fn confirm_title(what: &str, entries: &[DownloadEntry]) -> String {
    format!("Delete {what}? Frees {}", size(bytes_freed(entries)))
}

// ------------------------------------------------------------------ storage limit

pub const LIMIT_OPTIONS_GB: [i64; 6] = [0, 5, 10, 25, 50, 100];
pub const GB: i64 = 1_000_000_000;
/// Free space always left on the disk.
pub const SPACE_MARGIN: i64 = 500_000_000;

pub fn limit_label(gb: i64) -> String {
    if gb <= 0 {
        "No limit".into()
    } else {
        format!("{gb} GB")
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum LimitCheck {
    Ok,
    OverLimit {
        limit_bytes: i64,
        would_use_bytes: i64,
    },
    NoSpace {
        needed_bytes: i64,
        free_bytes: i64,
    },
}

/// Can `new_bytes` more be downloaded? `committed` = full size of every existing download,
/// `remaining` = what those still have to fetch, `free` = the disk's free space now.
pub fn check_limit(
    new_bytes: i64,
    committed: i64,
    remaining: i64,
    limit_gb: i64,
    free: i64,
) -> LimitCheck {
    if limit_gb > 0 {
        let limit = limit_gb * GB;
        let would = committed + new_bytes;
        if would > limit {
            return LimitCheck::OverLimit {
                limit_bytes: limit,
                would_use_bytes: would,
            };
        }
    }
    let needed = new_bytes + remaining;
    if needed > free - SPACE_MARGIN {
        return LimitCheck::NoSpace {
            needed_bytes: needed,
            free_bytes: free,
        };
    }
    LimitCheck::Ok
}

pub fn limit_message(r: LimitCheck) -> Option<String> {
    match r {
        LimitCheck::Ok => None,
        LimitCheck::OverLimit {
            limit_bytes,
            would_use_bytes,
        } => Some(format!(
            "Over your {} download limit (this would use {}). Raise it in Settings › Downloads or delete some.",
            size(limit_bytes),
            size(would_use_bytes)
        )),
        LimitCheck::NoSpace {
            needed_bytes,
            free_bytes,
        } => Some(format!(
            "Not enough free space on this device (needs {}, {} free).",
            size(needed_bytes),
            size(free_bytes.max(0))
        )),
    }
}
