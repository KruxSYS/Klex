//! Plex Media Server and plex.tv resources (port of `PlexApi.kt`). Async; every call names the
//! server by base URL and token, as on Android, so one client serves every server.

use std::collections::HashMap;
use std::time::Duration;

use futures_util::StreamExt;
use futures_util::stream::FuturesUnordered;
use roxmltree::Node;

use crate::error::{KlexError, Result};
use crate::http::{Http, platform_name};
use crate::letter_search;
use crate::model::{
    Backend, LibraryQuery, Page, PlexConnection, PlexDetails, PlexEpisode, PlexExtra, PlexGenre,
    PlexHub, PlexItem, PlexPlaybackMeta, PlexSeason, PlexSection, PlexServer,
};
use crate::plex::connections::{self, ConnectionPolicy, Race};
use crate::plex::details;
use crate::plex::parse::{child_items, parse_hubs};
use crate::plex::pin::enc;
use crate::plex::playback_parser;
use crate::xml::{self, NodeExt};

const SEARCHABLE_TYPES: [&str; 4] = ["movie", "show", "season", "episode"];
const ITEM_TAGS: [&str; 3] = ["Video", "Directory", "Track"];

#[derive(Clone)]
pub struct PlexApi {
    http: Http,
    /// The account token (plex.tv calls; a server call without its own token).
    token: String,
    client_id: String,
    plex_tv: String,
}

/// Result of [`PlexApi::fetch_servers`].
#[derive(Debug, Clone, Default)]
pub struct ServerList {
    pub servers: Vec<PlexServer>,
    /// Servers left out because they only have http connections under Secure connections only.
    pub blocked: Vec<String>,
}

/// Paging params, plus each item's `<Guid>` ids so copies on other servers can be merged.
pub(crate) fn container(start: usize, size: usize) -> String {
    format!("X-Plex-Container-Start={start}&X-Plex-Container-Size={size}&includeGuids=1")
}

impl PlexApi {
    pub fn new(http: Http, token: &str, client_id: &str) -> PlexApi {
        PlexApi {
            http,
            token: token.into(),
            client_id: client_id.into(),
            plex_tv: "https://plex.tv".into(),
        }
    }

    /// Points plex.tv calls elsewhere (tests).
    pub fn with_plex_tv(mut self, base: &str) -> PlexApi {
        self.plex_tv = base.trim_end_matches('/').into();
        self
    }

    pub fn token(&self) -> &str {
        &self.token
    }

    pub fn client_id(&self) -> &str {
        &self.client_id
    }

    /// The headers every Plex request carries (token + identity).
    pub fn headers(&self, token: &str) -> Vec<(&'static str, String)> {
        vec![
            ("X-Plex-Token", token.to_string()),
            ("Accept", "application/xml".into()),
            ("X-Plex-Client-Identifier", self.client_id.clone()),
            ("X-Plex-Product", "Klex".into()),
            ("X-Plex-Version", env!("CARGO_PKG_VERSION").into()),
            ("X-Plex-Platform", platform_name().into()),
            ("X-Plex-Device", platform_name().into()),
        ]
    }

    fn request(
        &self,
        method: reqwest::Method,
        url: &str,
        token: Option<&str>,
    ) -> reqwest::RequestBuilder {
        let mut r = self.http.client.request(method, url);
        for (k, v) in self.headers(token.unwrap_or(&self.token)) {
            r = r.header(k, v);
        }
        r
    }

    /// GET returning the body text; a non-2xx status is an error.
    pub async fn get_text(&self, url: &str, token: Option<&str>) -> Result<String> {
        let resp = self
            .request(reqwest::Method::GET, url, token)
            .send()
            .await?;
        let status = resp.status();
        if !status.is_success() {
            return Err(KlexError::status(status.as_u16(), url));
        }
        Ok(resp.text().await?)
    }

    /// plex.tv's base (overridable for tests).
    pub fn plex_tv_base(&self) -> &str {
        &self.plex_tv
    }

    /// POST with an empty body, returning the reply text; a non-2xx status is an error.
    pub async fn post_text(&self, url: &str, token: &str) -> Result<String> {
        let resp = self
            .request(reqwest::Method::POST, url, Some(token))
            .send()
            .await?;
        let status = resp.status();
        if !status.is_success() {
            return Err(KlexError::status(status.as_u16(), url));
        }
        Ok(resp.text().await?)
    }

    /// GET returning bytes with the Plex headers (preview thumbnails).
    pub async fn get_bytes(&self, url: &str, token: &str) -> Result<Vec<u8>> {
        let resp = self
            .request(reqwest::Method::GET, url, Some(token))
            .timeout(Duration::from_secs(120))
            .send()
            .await?;
        if !resp.status().is_success() {
            return Err(KlexError::status(resp.status().as_u16(), url));
        }
        Ok(resp.bytes().await?.to_vec())
    }

    async fn send_ok(&self, method: reqwest::Method, url: &str, token: &str) -> Result<()> {
        let resp = self.request(method, url, Some(token)).send().await?;
        if !resp.status().is_success() {
            return Err(KlexError::status(resp.status().as_u16(), url));
        }
        Ok(())
    }

    /// Fetches `url` and runs `f` on the parsed root.
    pub(crate) async fn xml<T>(
        &self,
        url: &str,
        token: &str,
        f: impl FnOnce(Node) -> Result<T>,
    ) -> Result<T> {
        let text = self.get_text(url, Some(token)).await?;
        let doc =
            xml::parse(&text).map_err(|e| KlexError::Parse(format!("bad XML from server: {e}")))?;
        f(doc.root_element())
    }

    // ---- servers and sections ---------------------------------------------------------------

    async fn reachable(&self, base: &str, token: &str) -> bool {
        let url = format!("{}/identity", base.trim_end_matches('/'));
        matches!(
            self.http.probe.get(&url).header("X-Plex-Token", token).send().await,
            Ok(r) if r.status().is_success()
        )
    }

    fn ranked(uris: &[String], conns: &[PlexConnection]) -> Vec<(String, i32)> {
        uris.iter()
            .map(|u| {
                (
                    u.clone(),
                    connections::find(conns, Some(u))
                        .map(connections::rank)
                        .unwrap_or(0),
                )
            })
            .collect()
    }

    /// Races `/identity` across the candidates (5 s): the first to answer among the best-ranked
    /// wins; at the deadline the best that answered, else the first candidate.
    pub async fn select_best_candidate(
        &self,
        candidates: &[String],
        conns: &[PlexConnection],
        token: &str,
    ) -> Option<String> {
        match candidates {
            [] => return None,
            [one] => return Some(one.clone()),
            _ => {}
        }
        let mut race = Race::new(&Self::ranked(candidates, conns));
        let mut probes: FuturesUnordered<_> = candidates
            .iter()
            .map(|c| async move { (c.clone(), self.reachable(c, token).await) })
            .collect();
        let deadline = tokio::time::Instant::now() + Duration::from_secs(5);
        while let Ok(Some((uri, ok))) = tokio::time::timeout_at(deadline, probes.next()).await {
            if let Some(w) = race.result(&uri, ok) {
                return Some(w);
            }
        }
        race.finish().or_else(|| candidates.first().cloned())
    }

    /// Servers from plex.tv's resources (account token). Every server is probed at once; `policy`
    /// decides which connections are tried.
    pub async fn fetch_servers(&self, policy: &ConnectionPolicy) -> Result<ServerList> {
        struct Found {
            name: String,
            cid: String,
            token: String,
            owned: bool,
            all: Vec<PlexConnection>,
            candidates: Vec<String>,
        }
        let url = format!(
            "{}/api/resources?includeHttps=1&includeRelay=1",
            self.plex_tv
        );
        let account = self.token.clone();
        let (found, blocked) = self
            .xml(&url, &account, |root| {
                let mut found = Vec::new();
                let mut blocked = Vec::new();
                for d in root.all("Device") {
                    if !d.attribute("provides").unwrap_or("").contains("server") {
                        continue;
                    }
                    let name = d.attribute("name").unwrap_or("").to_string();
                    let cid = d.attribute("clientIdentifier").unwrap_or("").to_string();
                    // ✅ Per-server token: shared servers need it.
                    let token = d.attr("accessToken").unwrap_or_else(|| account.clone());
                    let all: Vec<PlexConnection> = d
                        .all("Connection")
                        .iter()
                        .filter_map(|c| connections::parse(|k| c.attribute(k).map(str::to_string)))
                        .collect();
                    let candidates: Vec<String> = connections::candidates(&cid, &all, policy)
                        .into_iter()
                        .map(|c| c.uri)
                        .collect();
                    if candidates.is_empty() {
                        if connections::blocked_by_secure_only(&all, policy) {
                            blocked.push(name);
                        }
                        continue;
                    }
                    found.push(Found {
                        name,
                        cid,
                        token,
                        owned: d.attr_bool("owned"),
                        all,
                        candidates,
                    });
                }
                Ok((found, blocked))
            })
            .await?;

        // ✅ Every server at once, each racing its own candidates (8 s cap per server).
        let probes = found.into_iter().map(|f| async move {
            let best = tokio::time::timeout(
                Duration::from_secs(8),
                self.select_best_candidate(&f.candidates, &f.all, &f.token),
            )
            .await
            .ok()
            .flatten()?;
            Some(PlexServer {
                name: f.name,
                client_identifier: f.cid,
                base_url: best,
                candidates: f.candidates,
                access_token: f.token,
                connections: f.all,
                kind: Backend::Plex,
                owned: f.owned,
            })
        });
        let servers = futures_util::future::join_all(probes)
            .await
            .into_iter()
            .flatten()
            .collect();
        Ok(ServerList { servers, blocked })
    }

    pub async fn fetch_sections(&self, base: &str, token: &str) -> Result<Vec<PlexSection>> {
        self.xml(&format!("{base}/library/sections"), token, |root| {
            Ok(root
                .all("Directory")
                .iter()
                // ✅ Music libraries (artist) are left out.
                .filter(|e| e.attribute("type") != Some("artist"))
                .map(|e| PlexSection {
                    key: e.attribute("key").unwrap_or("").into(),
                    title: e.attribute("title").unwrap_or("").into(),
                    kind: e.attribute("type").unwrap_or("").into(),
                    server_id: None,
                })
                .collect())
        })
        .await
    }

    /// `/library/sections` raced across the server's candidates (10 s; the address in use first
    /// while it is still a candidate). Returns the server with the winning base URL.
    pub async fn fetch_sections_with_fallback(
        &self,
        server: &PlexServer,
    ) -> Result<(PlexServer, Vec<PlexSection>)> {
        let mut candidates: Vec<String> = Vec::new();
        if server.candidates.is_empty() || server.candidates.contains(&server.base_url) {
            candidates.push(server.base_url.clone());
        }
        for c in &server.candidates {
            if !c.trim().is_empty() && !candidates.contains(c) {
                candidates.push(c.clone());
            }
        }
        candidates.retain(|c| !c.trim().is_empty());
        if candidates.is_empty() {
            return Err(KlexError::Other(format!(
                "No candidates on server {}",
                server.name
            )));
        }
        let mut race = Race::new(&Self::ranked(&candidates, &server.connections));
        let mut results: HashMap<String, Vec<PlexSection>> = HashMap::new();
        let mut last_err = None;
        let mut calls: FuturesUnordered<_> = candidates
            .iter()
            .map(|b| async move {
                (
                    b.clone(),
                    self.fetch_sections(b, &server.access_token).await,
                )
            })
            .collect();
        let deadline = tokio::time::Instant::now() + Duration::from_secs(10);
        let with = |base: String, sections: Vec<PlexSection>| {
            (
                PlexServer {
                    base_url: base,
                    ..server.clone()
                },
                sections,
            )
        };
        while let Ok(Some((base, r))) = tokio::time::timeout_at(deadline, calls.next()).await {
            let winner = match r {
                Ok(sections) => {
                    results.insert(base.clone(), sections);
                    race.result(&base, true)
                }
                Err(e) => {
                    last_err = Some(e);
                    race.result(&base, false)
                }
            };
            if let Some(w) = winner {
                let s = results.remove(&w).unwrap_or_default();
                return Ok(with(w, s));
            }
        }
        if let Some(w) = race.finish() {
            let s = results.remove(&w).unwrap_or_default();
            return Ok(with(w, s));
        }
        Err(last_err.unwrap_or_else(|| KlexError::Other("No candidates worked".into())))
    }

    // ---- browsing ------------------------------------------------------------------------

    pub async fn fetch_section_items_paged(
        &self,
        base: &str,
        token: &str,
        section: &str,
        start: usize,
        size: usize,
        query: &LibraryQuery,
    ) -> Result<Page<PlexItem>> {
        let url = format!(
            "{base}/library/sections/{section}/all?{}&includeCollections=0&{}",
            container(start, size),
            query.to_query_string()
        );
        self.xml(&url, token, |root| {
            Ok(Page {
                total: root.attr_i64("totalSize").unwrap_or(0).max(0) as usize,
                items: child_items(root),
            })
        })
        .await
    }

    /// A library's Recently Played row: watched (or started) titles, newest first.
    pub async fn fetch_recently_played(
        &self,
        base: &str,
        token: &str,
        section: &str,
        count: usize,
    ) -> Result<Vec<PlexItem>> {
        let q = LibraryQuery {
            sort: LibraryQuery::SORT_VIEWED.into(),
            ..LibraryQuery::default()
        };
        let p = self
            .fetch_section_items_paged(base, token, section, 0, count, &q)
            .await?;
        Ok(crate::model::recently_played(p.items))
    }

    pub async fn fetch_genres(
        &self,
        base: &str,
        token: &str,
        section: &str,
    ) -> Result<Vec<PlexGenre>> {
        self.xml(
            &format!("{base}/library/sections/{section}/genre"),
            token,
            |root| {
                Ok(root
                    .all("Directory")
                    .iter()
                    .filter_map(|d| {
                        let raw = d.attr("key")?;
                        let title = d.attr("title")?;
                        Some(PlexGenre {
                            id: genre_id(&raw),
                            title,
                        })
                    })
                    .collect())
            },
        )
        .await
    }

    pub async fn fetch_home_hubs(
        &self,
        base: &str,
        token: &str,
        count: usize,
    ) -> Result<Vec<PlexHub>> {
        let url = format!(
            "{base}/hubs?count={count}&includeLibraryPlaylists=0&includeStations=0&includeRecentChannels=0&includeGuids=1"
        );
        self.xml(&url, token, |root| Ok(parse_hubs(root))).await
    }

    pub async fn fetch_section_hubs(
        &self,
        base: &str,
        token: &str,
        section: &str,
        count: usize,
    ) -> Result<Vec<PlexHub>> {
        let url = format!(
            "{base}/hubs/sections/{}?count={count}&includeLibraryPlaylists=0&includeGuids=1",
            enc(section)
        );
        self.xml(&url, token, |root| Ok(parse_hubs(root))).await
    }

    /// Continue Watching across every library: current servers, then the older endpoints.
    pub async fn fetch_continue_watching(
        &self,
        base: &str,
        token: &str,
        size: usize,
    ) -> Result<Vec<PlexItem>> {
        for path in [
            "/hubs/continueWatching/items",
            "/hubs/home/continueWatching",
            "/library/onDeck",
        ] {
            let url = format!("{base}{path}?{}", container(0, size));
            if let Ok(items) = self
                .xml(&url, token, |root| Ok(items_or_first_hub(root)))
                .await
                && !items.is_empty()
            {
                return Ok(items);
            }
        }
        Ok(Vec::new())
    }

    /// Items behind a hub's key, paged. Some hubs omit totalSize: keep paging while pages are full.
    pub async fn fetch_hub_items(
        &self,
        base: &str,
        token: &str,
        key: &str,
        start: usize,
        size: usize,
    ) -> Result<Page<PlexItem>> {
        let sep = if key.contains('?') { '&' } else { '?' };
        let url = format!("{base}{key}{sep}{}", container(start, size));
        self.xml(&url, token, |root| {
            let items = items_or_first_hub(root);
            let total = match root.attr_i64("totalSize") {
                Some(t) => t.max(0) as usize,
                None if items.len() >= size => start + items.len() + 1,
                None => start + items.len(),
            };
            Ok(Page { total, items })
        })
        .await
    }

    /// Whole-library search: `/library/search`, else the legacy `/search` (400/404).
    pub async fn search(
        &self,
        base: &str,
        token: &str,
        query: &str,
        limit: usize,
    ) -> Result<Vec<PlexItem>> {
        let q = query.trim();
        if q.is_empty() {
            return Ok(Vec::new());
        }
        let parse = |root: Node| {
            let results = root.all("SearchResult");
            let items: Vec<PlexItem> = if results.is_empty() {
                child_items(root)
            } else {
                results
                    .iter()
                    .filter_map(|r| child_items(*r).into_iter().next())
                    .collect()
            };
            let mut seen = std::collections::HashSet::new();
            Ok(items
                .into_iter()
                .filter(|i| SEARCHABLE_TYPES.contains(&i.kind.as_str()))
                .filter(|i| seen.insert(i.rating_key.clone()))
                .collect())
        };
        let url = format!(
            "{base}/library/search?query={}&searchTypes=movies,tv&limit={limit}&includeCollections=0&includeGuids=1",
            enc(q)
        );
        match self.xml(&url, token, parse).await {
            Err(e) if matches!(e.http_status(), Some(400 | 404)) => {
                self.xml(
                    &format!("{base}/search?query={}&limit={limit}", enc(q)),
                    token,
                    parse,
                )
                .await
            }
            r => r,
        }
    }

    pub async fn fetch_seasons(
        &self,
        base: &str,
        token: &str,
        show: &str,
    ) -> Result<Vec<PlexSeason>> {
        self.xml(
            &format!("{base}/library/metadata/{show}/children"),
            token,
            |root| Ok(parse_seasons(root)),
        )
        .await
    }

    pub async fn fetch_episodes(
        &self,
        base: &str,
        token: &str,
        season: &str,
    ) -> Result<Vec<PlexEpisode>> {
        self.xml(
            &format!("{base}/library/metadata/{season}/children"),
            token,
            |root| Ok(parse_episodes(root)),
        )
        .await
    }

    /// Every episode of a show in one call (`/allLeaves`).
    pub async fn fetch_show_episodes(
        &self,
        base: &str,
        token: &str,
        show: &str,
    ) -> Result<Vec<PlexItem>> {
        self.xml(
            &format!("{base}/library/metadata/{show}/allLeaves"),
            token,
            |root| {
                Ok(child_items(root)
                    .into_iter()
                    .filter(|i| i.kind == "episode")
                    .collect())
            },
        )
        .await
    }

    async fn title_window(
        &self,
        base: &str,
        token: &str,
        section: &str,
        start: usize,
        size: usize,
        query: &LibraryQuery,
    ) -> Result<(usize, Vec<String>)> {
        // ✅ Same filters and collection exclusion as the grid, or the offsets wouldn't line up.
        let url = format!(
            "{base}/library/sections/{section}/all?{}&includeCollections=0&{}",
            container(start, size),
            query.to_query_string()
        );
        self.xml(&url, token, |root| {
            let titles = root
                .kids(None)
                .iter()
                .filter(|e| ITEM_TAGS.contains(&e.tag()))
                // Blank titles stay in (as '#') so positions keep matching container offsets.
                .map(|e| {
                    e.attr("titleSort")
                        .or_else(|| e.attr("title"))
                        .unwrap_or_default()
                })
                .collect();
            Ok((
                root.attr_i64("totalSize").unwrap_or(0).max(0) as usize,
                titles,
            ))
        })
        .await
    }

    /// The container offset where `letter` ("A".."Z" or "#") starts in a title-sorted query.
    pub async fn find_start_for_letter(
        &self,
        base: &str,
        token: &str,
        section: &str,
        letter: &str,
        page_size: usize,
        query: &LibraryQuery,
    ) -> Result<usize> {
        let target = match letter {
            "#" => '#',
            l => match l.chars().next() {
                Some(c) => c.to_ascii_uppercase(),
                None => return Ok(0),
            },
        };
        let (total, _) = self.title_window(base, token, section, 0, 1, query).await?;
        letter_search::find_start(total, page_size, target, |start, size| async move {
            self.title_window(base, token, section, start, size, query)
                .await
                .map(|w| w.1)
        })
        .await
    }

    // ---- playback and details ------------------------------------------------------------

    pub fn playback_meta_url(base: &str, rating_key: &str) -> String {
        format!("{base}/library/metadata/{rating_key}?includeMarkers=1&includeChapters=1")
    }

    pub async fn fetch_playback_meta(
        &self,
        base: &str,
        token: &str,
        rating_key: &str,
    ) -> Result<PlexPlaybackMeta> {
        let text = self
            .fetch_playback_meta_xml(base, token, rating_key)
            .await?;
        playback_parser::parse_xml(&text, rating_key).map_err(|e| KlexError::Parse(e.to_string()))
    }

    /// The same reply as text (a download keeps it as `meta.xml`).
    pub async fn fetch_playback_meta_xml(
        &self,
        base: &str,
        token: &str,
        rating_key: &str,
    ) -> Result<String> {
        self.get_text(&Self::playback_meta_url(base, rating_key), Some(token))
            .await
    }

    /// Which audio/subtitle streams are selected for a part; the transcoder uses them.
    /// A subtitle id of "0" turns subtitles off.
    pub async fn set_part_streams(
        &self,
        base: &str,
        token: &str,
        part_id: &str,
        audio: Option<&str>,
        subtitle: Option<&str>,
    ) -> Result<()> {
        let mut params = String::from("allParts=1");
        if let Some(a) = audio {
            params.push_str(&format!("&audioStreamID={}", enc(a)));
        }
        if let Some(s) = subtitle {
            params.push_str(&format!("&subtitleStreamID={}", enc(s)));
        }
        let url = format!("{base}/library/parts/{}?{params}", enc(part_id));
        self.send_ok(reqwest::Method::PUT, &url, token).await
    }

    /// Mark watched or unwatched (a show or season marks every episode).
    pub async fn set_watched(
        &self,
        base: &str,
        token: &str,
        rating_key: &str,
        watched: bool,
    ) -> Result<()> {
        let action = if watched { "scrobble" } else { "unscrobble" };
        let url = format!(
            "{base}/:/{action}?key={}&identifier=com.plexapp.plugins.library",
            enc(rating_key)
        );
        self.send_ok(reqwest::Method::GET, &url, token).await
    }

    pub async fn fetch_details(
        &self,
        base: &str,
        token: &str,
        rating_key: &str,
    ) -> Result<PlexDetails> {
        let url = format!("{base}/library/metadata/{}", enc(rating_key));
        self.xml(&url, token, |root| {
            details::parse_details(root)
                .ok_or_else(|| KlexError::Other(format!("No item for ratingKey={rating_key}")))
        })
        .await
    }

    pub async fn fetch_extras(
        &self,
        base: &str,
        token: &str,
        rating_key: &str,
    ) -> Result<Vec<PlexExtra>> {
        let url = format!("{base}/library/metadata/{}/extras", enc(rating_key));
        self.xml(&url, token, |root| Ok(details::parse_extras(root)))
            .await
    }

    /// Plex's related hubs; when there are none, `/similar` (paged) as one row.
    pub async fn fetch_related(
        &self,
        base: &str,
        token: &str,
        rating_key: &str,
    ) -> Result<Vec<PlexHub>> {
        let url = format!("{base}/library/metadata/{}/related", enc(rating_key));
        let hubs = self
            .xml(&url, token, |root| Ok(details::parse_hubs(root)))
            .await?;
        if !hubs.is_empty() {
            return Ok(hubs);
        }
        let url = format!(
            "{base}/library/metadata/{}/similar?{}",
            enc(rating_key),
            container(0, details::MAX_HUB_ITEMS)
        );
        self.xml(&url, token, |root| {
            Ok(details::parse_similar(root, "More Like This")
                .into_iter()
                .collect())
        })
        .await
    }

    /// One timeline report (the caller throttles; `stopped` saves the resume point).
    pub async fn send_timeline(
        &self,
        base: &str,
        token: &str,
        rating_key: &str,
        state: crate::plex::playback::TimelineState,
        time_ms: i64,
        duration_ms: Option<i64>,
        session_id: &str,
    ) -> Result<()> {
        let url = crate::plex::playback::timeline_url(
            base,
            rating_key,
            state,
            time_ms,
            duration_ms,
            &self.client_id,
            session_id,
        );
        let resp = self
            .request(reqwest::Method::GET, &url, Some(token))
            .header("X-Plex-Session-Identifier", session_id)
            .timeout(Duration::from_millis(2500))
            .send()
            .await?;
        if !resp.status().is_success() {
            return Err(KlexError::status(resp.status().as_u16(), &url));
        }
        Ok(())
    }

    /// Ping (keepalive while paused) or stop a transcode session. Best effort.
    pub async fn transcode_action(&self, base: &str, token: &str, action: &str, session_id: &str) {
        let url =
            crate::plex::playback::transcode_action_url(base, action, session_id, &self.client_id);
        let _ = self
            .request(reqwest::Method::GET, &url, Some(token))
            .timeout(Duration::from_millis(2500))
            .send()
            .await;
    }

    /// An actor's titles in one section (a Role's `id`).
    pub async fn fetch_actor_items(
        &self,
        base: &str,
        token: &str,
        section: &str,
        actor_id: &str,
        size: usize,
    ) -> Result<Vec<PlexItem>> {
        let url = format!(
            "{base}/library/sections/{}/all?actor={}&sort=year:desc&{}",
            enc(section),
            enc(actor_id),
            container(0, size)
        );
        self.xml(&url, token, |root| Ok(child_items(root))).await
    }
}

fn items_or_first_hub(root: Node) -> Vec<PlexItem> {
    let items = child_items(root);
    if !items.is_empty() {
        return items;
    }
    parse_hubs(root)
        .into_iter()
        .next()
        .map(|h| h.items)
        .unwrap_or_default()
}

/// Older servers give a bare id, newer ones a filter path (`…?genre=12`).
pub fn genre_id(raw: &str) -> String {
    let after = raw.split(['?', '&']).find_map(|p| p.strip_prefix("genre="));
    match after {
        Some(v) => url::form_urlencoded::parse(format!("x={v}").as_bytes())
            .next()
            .map(|(_, v)| v.into_owned())
            .unwrap_or_else(|| v.to_string()),
        None => raw.to_string(),
    }
}

pub fn parse_seasons(root: Node) -> Vec<PlexSeason> {
    let mut out: Vec<PlexSeason> = root
        .all("Directory")
        .iter()
        .filter(|e| e.attribute("type") == Some("season"))
        .filter_map(|e| {
            Some(PlexSeason {
                rating_key: e.attr("ratingKey")?,
                title: e.attr("title").unwrap_or_else(|| "Season".into()),
                index: e.attr_i32("index"),
                thumb: e.attr("thumb"),
                leaf_count: e.attr_i32("leafCount"),
                viewed_leaf_count: e.attr_i32("viewedLeafCount"),
            })
        })
        .collect();
    out.sort_by(|a, b| {
        (a.index.unwrap_or(i32::MAX), &a.title).cmp(&(b.index.unwrap_or(i32::MAX), &b.title))
    });
    out
}

pub fn parse_episodes(root: Node) -> Vec<PlexEpisode> {
    let mut out: Vec<PlexEpisode> = root
        .all("Video")
        .iter()
        .filter(|e| e.attribute("type") == Some("episode"))
        .filter_map(|e| {
            Some(PlexEpisode {
                rating_key: e.attr("ratingKey")?,
                title: e.attr("title").unwrap_or_else(|| "Episode".into()),
                season_index: e.attr_i32("parentIndex"),
                episode_index: e.attr_i32("index"),
                thumb: e.attr("thumb"),
                is_watched: e.attr_i32("viewCount").unwrap_or(0) > 0
                    || e.attr_i64("viewedAt").unwrap_or(0) > 0,
                duration_ms: e.attr_i64("duration"),
                view_offset_ms: e.attr_i64("viewOffset").unwrap_or(0),
                summary: e.attr("summary"),
                last_viewed_at: e.attr_i64("lastViewedAt"),
            })
        })
        .collect();
    out.sort_by(|a, b| {
        (a.episode_index.unwrap_or(i32::MAX), &a.title)
            .cmp(&(b.episode_index.unwrap_or(i32::MAX), &b.title))
    });
    out
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn genre_ids() {
        assert_eq!(genre_id("12"), "12");
        assert_eq!(genre_id("/library/sections/1/all?genre=34"), "34");
        assert_eq!(
            genre_id("/library/sections/1/all?type=1&genre=a%20b"),
            "a b"
        );
    }

    #[test]
    fn seasons_and_episodes_sorted() {
        let doc = xml::parse(
            r#"<MediaContainer><Directory ratingKey="s2" type="season" title="Season 2" index="2"/>
            <Directory ratingKey="all" type="show" title="All"/><Directory ratingKey="s0" type="season" title="Specials" index="0"/>
            <Video ratingKey="e2" type="episode" index="2" viewCount="1"/><Video ratingKey="e1" type="episode" index="1" viewOffset="5" duration="10"/></MediaContainer>"#,
        )
        .unwrap();
        let s = parse_seasons(doc.root_element());
        assert_eq!(
            s.iter().map(|x| x.rating_key.as_str()).collect::<Vec<_>>(),
            ["s0", "s2"]
        );
        let e = parse_episodes(doc.root_element());
        assert_eq!(e[0].rating_key, "e1");
        assert_eq!(e[0].progress(), Some(0.5));
        assert!(e[1].is_watched);
        assert_eq!(e[0].title, "Episode");
    }
}
