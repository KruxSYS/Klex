//! The Jellyfin/Emby client (port of `JellyfinHttp` + `JellyfinApi`). Calls take `(base, token,
//! …)` like `PlexApi`, so the source router can treat both alike.

use std::collections::HashMap;
use std::sync::{Arc, Mutex};
use std::time::Duration;

use serde_json::Value;

use super::core::{MbDialect, enc};
use super::parse::{self, DETAIL_FIELDS, ITEM_FIELDS};
use super::playback::{self, ReportKind};
use super::query::{self, HUB_NEXT_UP, HUB_RESUME};
use crate::error::{KlexError, Result};
use crate::http::{Http, platform_name};
use crate::model::{
    LibraryQuery, Page, PlexDetails, PlexEpisode, PlexGenre, PlexHub, PlexItem, PlexPlaybackMeta,
    PlexSeason, PlexSection,
};

/// Transport + identity for one dialect.
#[derive(Clone, Debug)]
pub struct MbClient {
    pub http: Http,
    pub dialect: MbDialect,
    pub device: String,
    pub device_id: String,
}

impl MbClient {
    pub fn new(http: Http, dialect: MbDialect, device: &str, device_id: &str) -> MbClient {
        MbClient {
            http,
            dialect,
            device: device.into(),
            device_id: device_id.into(),
        }
    }

    pub fn headers(&self, token: Option<&str>) -> Vec<(&'static str, String)> {
        let _ = platform_name();
        self.dialect.headers(
            &self.device,
            &self.device_id,
            env!("CARGO_PKG_VERSION"),
            token,
        )
    }

    async fn send(
        &self,
        method: reqwest::Method,
        base: &str,
        path: &str,
        token: Option<&str>,
        body: Option<Value>,
    ) -> Result<String> {
        let url = self.dialect.url(base, path);
        let mut r = self
            .http
            .client
            .request(method, &url)
            .header("Accept", "application/json");
        for (k, v) in self.headers(token) {
            r = r.header(k, v);
        }
        if let Some(b) = body {
            r = r.json(&b);
        }
        let resp = r.send().await?;
        let status = resp.status();
        if !status.is_success() {
            return Err(KlexError::status(status.as_u16(), &url));
        }
        Ok(resp.text().await?)
    }

    pub async fn get_json(&self, base: &str, path: &str, token: Option<&str>) -> Result<Value> {
        let t = self
            .send(reqwest::Method::GET, base, path, token, None)
            .await?;
        json(&t)
    }

    pub async fn post_json(
        &self,
        base: &str,
        path: &str,
        token: Option<&str>,
        body: Option<Value>,
    ) -> Result<Value> {
        let t = self
            .send(
                reqwest::Method::POST,
                base,
                path,
                token,
                Some(body.unwrap_or(Value::Object(Default::default()))),
            )
            .await?;
        if t.trim().is_empty() {
            Ok(Value::Null)
        } else {
            json(&t)
        }
    }

    pub async fn delete(&self, base: &str, path: &str, token: Option<&str>) -> Result<()> {
        self.send(reqwest::Method::DELETE, base, path, token, None)
            .await
            .map(|_| ())
    }
}

fn json(t: &str) -> Result<Value> {
    serde_json::from_str(t).map_err(|e| KlexError::Parse(format!("bad JSON from server: {e}")))
}

/// One signed-in user on one Jellyfin/Emby server.
#[derive(Clone, Debug)]
pub struct MbApi {
    pub client: MbClient,
    pub user_id: String,
    section_types: Arc<Mutex<HashMap<String, String>>>,
}

impl MbApi {
    pub fn new(client: MbClient, user_id: &str) -> MbApi {
        MbApi {
            client,
            user_id: user_id.into(),
            section_types: Arc::default(),
        }
    }

    pub fn dialect(&self) -> MbDialect {
        self.client.dialect
    }

    fn uid(&self) -> String {
        enc(&self.user_id)
    }

    async fn get(&self, base: &str, path: &str, token: &str) -> Result<Value> {
        self.client.get_json(base, path, Some(token)).await
    }

    pub async fn fetch_sections(&self, base: &str, token: &str) -> Result<Vec<PlexSection>> {
        let s = parse::sections(
            &self
                .get(base, &self.dialect().views(&self.uid()), token)
                .await?,
        );
        if let Ok(mut m) = self.section_types.lock() {
            for x in &s {
                m.insert(x.key.clone(), x.kind.clone());
            }
        }
        Ok(s)
    }

    async fn section_type(&self, base: &str, token: &str, key: &str) -> String {
        if let Some(t) = self
            .section_types
            .lock()
            .ok()
            .and_then(|m| m.get(key).cloned())
        {
            return t;
        }
        let _ = self.fetch_sections(base, token).await;
        self.section_types
            .lock()
            .ok()
            .and_then(|m| m.get(key).cloned())
            .unwrap_or_else(|| "movie".into())
    }

    pub async fn fetch_section_items_paged(
        &self,
        base: &str,
        token: &str,
        section: &str,
        start: usize,
        size: usize,
        q: &LibraryQuery,
    ) -> Result<Page<PlexItem>> {
        let t = self.section_type(base, token, section).await;
        let r = self
            .get(
                base,
                &query::library_page(&self.user_id, section, &t, start, size, q, self.dialect()),
                token,
            )
            .await?;
        Ok(Page {
            total: parse::total(&r),
            items: parse::items(&r),
        })
    }

    /// A library's Recently Played row: watched (or started) titles, newest first. A TV library
    /// lists episodes (a series' own play date isn't kept).
    pub async fn fetch_recently_played(
        &self,
        base: &str,
        token: &str,
        section: &str,
        count: usize,
    ) -> Result<Vec<PlexItem>> {
        let t = self.section_type(base, token, section).await;
        let t = if t == "show" {
            "episode".to_string()
        } else {
            t
        };
        let q = LibraryQuery {
            sort: LibraryQuery::SORT_VIEWED.into(),
            ..LibraryQuery::default()
        };
        let r = self
            .get(
                base,
                &query::library_page(&self.user_id, section, &t, 0, count, &q, self.dialect()),
                token,
            )
            .await?;
        Ok(crate::model::recently_played(parse::items(&r)))
    }

    pub async fn fetch_genres(
        &self,
        base: &str,
        token: &str,
        section: &str,
    ) -> Result<Vec<PlexGenre>> {
        Ok(parse::genres(
            &self
                .get(
                    base,
                    &format!(
                        "/Genres?userId={}&ParentId={}&SortBy=SortName",
                        self.uid(),
                        enc(section)
                    ),
                    token,
                )
                .await?,
        ))
    }

    pub async fn find_start_for_letter(
        &self,
        base: &str,
        token: &str,
        section: &str,
        letter: &str,
        _page: usize,
        q: &LibraryQuery,
    ) -> Result<usize> {
        let t = self.section_type(base, token, section).await;
        match query::letter_count(&self.user_id, section, &t, letter, q, self.dialect()) {
            Some(p) => Ok(parse::total(&self.get(base, &p, token).await?)),
            None => Ok(0),
        }
    }

    pub async fn fetch_hub_items(
        &self,
        base: &str,
        token: &str,
        key: &str,
        start: usize,
        size: usize,
    ) -> Result<Page<PlexItem>> {
        match query::hub_request(&self.user_id, key, start, size, self.dialect()) {
            Some(p) => {
                let r = self.get(base, &p, token).await?;
                Ok(Page {
                    total: parse::total(&r),
                    items: parse::items(&r),
                })
            }
            None => Ok(Page {
                total: 0,
                items: vec![],
            }),
        }
    }

    async fn hub(
        &self,
        base: &str,
        token: &str,
        ident: &str,
        key: &str,
        title: &str,
        count: usize,
    ) -> Option<PlexHub> {
        let page = self
            .fetch_hub_items(base, token, key, 0, count)
            .await
            .ok()?;
        let kind = page.items.first()?.kind.clone();
        Some(PlexHub {
            identifier: ident.into(),
            key: Some(key.into()),
            title: title.into(),
            kind,
            more: page.total > page.items.len(),
            items: page.items,
        })
    }

    async fn latest(
        &self,
        base: &str,
        token: &str,
        s: &PlexSection,
        count: usize,
        title: Option<&str>,
    ) -> Option<PlexHub> {
        let p = format!(
            "{}&ParentId={}&Limit={count}&Fields={ITEM_FIELDS}",
            self.dialect().latest(&self.uid()),
            enc(&s.key)
        );
        let items = parse::items(&self.get(base, &p, token).await.ok()?);
        let kind = items.first()?.kind.clone();
        Some(PlexHub {
            identifier: format!("jf.recentlyadded.{}", s.key),
            key: Some(query::latest_hub(s)),
            title: title
                .map(str::to_string)
                .unwrap_or_else(|| format!("Recently Added in {}", s.title)),
            kind,
            more: items.len() >= count,
            items,
        })
    }

    /// Continue Watching, Next Up, then each library's newest.
    pub async fn fetch_home_hubs(
        &self,
        base: &str,
        token: &str,
        count: usize,
    ) -> Result<Vec<PlexHub>> {
        let mut hubs: Vec<PlexHub> = vec![];
        hubs.extend(
            self.hub(
                base,
                token,
                "jf.continue",
                HUB_RESUME,
                "Continue Watching",
                count,
            )
            .await,
        );
        hubs.extend(
            self.hub(base, token, "jf.nextup", HUB_NEXT_UP, "Next Up", count)
                .await,
        );
        for s in self.fetch_sections(base, token).await? {
            hubs.extend(self.latest(base, token, &s, count, None).await);
        }
        Ok(hubs)
    }

    pub async fn fetch_section_hubs(
        &self,
        base: &str,
        token: &str,
        section: &str,
        count: usize,
    ) -> Result<Vec<PlexHub>> {
        let s = PlexSection {
            key: section.into(),
            title: String::new(),
            kind: self.section_type(base, token, section).await,
            server_id: None,
        };
        let mut out = vec![];
        out.extend(
            self.hub(
                base,
                token,
                &format!("jf.continue.{section}"),
                &query::resume_hub(&s),
                "Continue Watching",
                count,
            )
            .await,
        );
        out.extend(
            self.latest(base, token, &s, count, Some("Recently Added"))
                .await,
        );
        Ok(out)
    }

    pub async fn fetch_continue_watching(
        &self,
        base: &str,
        token: &str,
        size: usize,
    ) -> Result<Vec<PlexItem>> {
        Ok(self
            .fetch_hub_items(base, token, HUB_RESUME, 0, size)
            .await?
            .items)
    }

    pub async fn fetch_next_up(
        &self,
        base: &str,
        token: &str,
        size: usize,
    ) -> Result<Vec<PlexItem>> {
        Ok(self
            .fetch_hub_items(base, token, HUB_NEXT_UP, 0, size)
            .await?
            .items)
    }

    pub async fn search(
        &self,
        base: &str,
        token: &str,
        q: &str,
        limit: usize,
    ) -> Result<Vec<PlexItem>> {
        let q = q.trim();
        if q.is_empty() {
            return Ok(vec![]);
        }
        let p = format!(
            "{}&searchTerm={}&Recursive=true&IncludeItemTypes=Movie,Series,Episode&Limit={limit}&Fields={ITEM_FIELDS}",
            self.dialect().items(&self.uid()),
            enc(q)
        );
        let mut seen = std::collections::HashSet::new();
        Ok(parse::items(&self.get(base, &p, token).await?)
            .into_iter()
            .filter(|i| seen.insert(i.rating_key.clone()))
            .collect())
    }

    pub async fn fetch_seasons(
        &self,
        base: &str,
        token: &str,
        show: &str,
    ) -> Result<Vec<PlexSeason>> {
        Ok(parse::seasons(
            &self
                .get(
                    base,
                    &format!(
                        "/Shows/{}/Seasons?userId={}&Fields=ChildCount,RecursiveItemCount",
                        enc(show),
                        self.uid()
                    ),
                    token,
                )
                .await?,
        ))
    }

    pub async fn fetch_episodes(
        &self,
        base: &str,
        token: &str,
        season: &str,
    ) -> Result<Vec<PlexEpisode>> {
        let s = self
            .get(base, &self.dialect().item(&self.uid(), &enc(season)), token)
            .await?;
        let Some(show) = parse::s(&s, "SeriesId").or(parse::s(&s, "ParentId")) else {
            return Ok(vec![]);
        };
        Ok(parse::episodes(
            &self
                .get(
                    base,
                    &format!(
                        "/Shows/{}/Episodes?userId={}&seasonId={}&Fields=Overview,ProviderIds",
                        enc(show),
                        self.uid(),
                        enc(season)
                    ),
                    token,
                )
                .await?,
        ))
    }

    pub async fn fetch_show_episodes(
        &self,
        base: &str,
        token: &str,
        show: &str,
    ) -> Result<Vec<PlexItem>> {
        let r = self
            .get(
                base,
                &format!(
                    "/Shows/{}/Episodes?userId={}&Fields=Overview,ProviderIds",
                    enc(show),
                    self.uid()
                ),
                token,
            )
            .await?;
        Ok(parse::items(&r)
            .into_iter()
            .filter(|i| i.kind == "episode")
            .collect())
    }

    pub async fn fetch_details(&self, base: &str, token: &str, key: &str) -> Result<PlexDetails> {
        let o = self
            .get(
                base,
                &format!(
                    "{}&Fields={DETAIL_FIELDS}",
                    self.dialect().item(&self.uid(), &enc(key))
                ),
                token,
            )
            .await?;
        parse::details(&o).ok_or_else(|| KlexError::Other("Not a movie or show".into()))
    }

    pub async fn fetch_related(&self, base: &str, token: &str, key: &str) -> Result<Vec<PlexHub>> {
        let items = parse::items(
            &self
                .get(
                    base,
                    &format!(
                        "/Items/{}/Similar?userId={}&Limit=20&Fields={ITEM_FIELDS}",
                        enc(key),
                        self.uid()
                    ),
                    token,
                )
                .await?,
        );
        Ok(match items.first() {
            Some(f) => vec![PlexHub {
                identifier: "jf:similar".into(),
                key: None,
                title: "More like this".into(),
                kind: f.kind.clone(),
                more: false,
                items,
            }],
            None => vec![],
        })
    }

    pub async fn fetch_actor_items(
        &self,
        base: &str,
        token: &str,
        section: &str,
        actor: &str,
        size: usize,
    ) -> Result<Vec<PlexItem>> {
        let p = format!(
            "{}&ParentId={}&Recursive=true&PersonIds={}&IncludeItemTypes=Movie,Series&SortBy=ProductionYear,SortName&SortOrder=Descending&Limit={size}&Fields={ITEM_FIELDS}",
            self.dialect().items(&self.uid()),
            enc(section),
            enc(actor)
        );
        Ok(parse::items(&self.get(base, &p, token).await?))
    }

    pub async fn set_watched(
        &self,
        base: &str,
        token: &str,
        key: &str,
        watched: bool,
    ) -> Result<()> {
        let p = self.dialect().played(&self.uid(), &enc(key));
        if watched {
            self.client
                .post_json(base, &p, Some(token), None)
                .await
                .map(|_| ())
        } else {
            self.client.delete(base, &p, Some(token)).await
        }
    }

    /// The item with streams, chapters and (Jellyfin) media segments for Skip Intro.
    pub async fn fetch_playback_meta(
        &self,
        base: &str,
        token: &str,
        key: &str,
    ) -> Result<PlexPlaybackMeta> {
        let o = self
            .get(
                base,
                &format!(
                    "{}&Fields={DETAIL_FIELDS}",
                    self.dialect().item(&self.uid(), &enc(key))
                ),
                token,
            )
            .await?;
        let segments = if self.dialect() == MbDialect::Jellyfin {
            self.get(
                base,
                &format!(
                    "/MediaSegments/{}?includeSegmentTypes=Intro&includeSegmentTypes=Outro",
                    enc(key)
                ),
                token,
            )
            .await
            .ok()
        } else {
            None
        };
        parse::playback_meta(&o, segments.as_ref(), self.dialect())
            .ok_or_else(|| KlexError::Other("Not a playable item".into()))
    }

    pub async fn playback_info(
        &self,
        base: &str,
        token: &str,
        item: &str,
        body: Value,
    ) -> Result<Value> {
        self.client
            .post_json(
                base,
                &format!("/Items/{}/PlaybackInfo?userId={}", enc(item), self.uid()),
                Some(token),
                Some(body),
            )
            .await
    }

    pub async fn report(
        &self,
        base: &str,
        token: &str,
        kind: ReportKind,
        body: Value,
    ) -> Result<()> {
        let c = self.client.clone();
        tokio::time::timeout(
            Duration::from_secs(5),
            c.post_json(base, kind.path(), Some(token), Some(body)),
        )
        .await
        .map_err(|_| KlexError::Network(crate::error::NetKind::Timeout))?
        .map(|_| ())
    }

    /// Ends the server's conversion for a play session.
    pub async fn stop_encoding(&self, base: &str, token: &str, session: &str) {
        let p = format!(
            "/Videos/ActiveEncodings?deviceId={}&playSessionId={}",
            enc(&self.client.device_id),
            enc(session)
        );
        let _ = self.client.delete(base, &p, Some(token)).await;
    }
}

pub use playback::Decision;
