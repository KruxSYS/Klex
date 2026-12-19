//! Several sources at once (ports of `Source`, `SourceRouter`): one Plex account plus any number
//! of Jellyfin/Emby servers. `Lib` gives every source the same calls; items come back stamped
//! with their server id so cards open and play on their own server.

use serde::{Deserialize, Serialize};

use crate::error::Result;
use crate::mb::MbDialect;
use crate::mb::api::MbApi;
use crate::model::{
    Backend, LibraryQuery, Page, PlexDetails, PlexEpisode, PlexExtra, PlexGenre, PlexHub, PlexItem,
    PlexPlaybackMeta, PlexSeason,
};
use crate::plex::api::PlexApi;

/// A signed-in source as saved in settings.json (never its token: that is in the OS store under
/// `secrets::source_token_key(id)`).
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct Source {
    /// `plex`, `jf:<ServerId>`, `emby:<ServerId>`.
    pub id: String,
    pub kind: Backend,
    pub url: String,
    pub user_id: String,
    pub user_name: String,
    pub server_id: String,
    pub server_name: String,
}

pub const PLEX_ID: &str = "plex";

impl Source {
    pub fn is_plex(&self) -> bool {
        self.kind == Backend::Plex
    }
    pub fn dialect(&self) -> Option<MbDialect> {
        match self.kind {
            Backend::Jellyfin => Some(MbDialect::Jellyfin),
            Backend::Emby => Some(MbDialect::Emby),
            Backend::Plex => None,
        }
    }
    /// "PLEX" / "JF" / "EMBY" (the rail's tag).
    pub fn tag(&self) -> &'static str {
        match self.kind {
            Backend::Plex => "PLEX",
            Backend::Jellyfin => "JF",
            Backend::Emby => "EMBY",
        }
    }
}

/// Adds or replaces (one sign-in per server); Plex stays first.
pub fn upsert(list: &mut Vec<Source>, s: Source) {
    list.retain(|x| x.id != s.id);
    if s.is_plex() {
        list.insert(0, s);
    } else {
        list.push(s);
    }
}

#[derive(Clone)]
pub enum LibKind {
    Plex(PlexApi),
    Mb(MbApi),
}

/// One source's client, stamping its server id on what it returns.
#[derive(Clone)]
pub struct Lib {
    pub kind: LibKind,
    pub server_id: String,
}

fn stamp(mut items: Vec<PlexItem>, id: &str) -> Vec<PlexItem> {
    for i in &mut items {
        if i.server_id.is_none() {
            i.server_id = Some(id.to_string());
        }
    }
    items
}

fn stamp_hubs(mut hubs: Vec<PlexHub>, id: &str) -> Vec<PlexHub> {
    for h in &mut hubs {
        h.items = stamp(std::mem::take(&mut h.items), id);
    }
    hubs
}

macro_rules! both {
    ($self:ident, $api:ident => $call:expr) => {
        match &$self.kind {
            LibKind::Plex($api) => $call,
            LibKind::Mb($api) => $call,
        }
    };
}

impl Lib {
    pub fn plex(api: PlexApi, server_id: &str) -> Lib {
        Lib {
            kind: LibKind::Plex(api),
            server_id: server_id.into(),
        }
    }
    pub fn mb(api: MbApi, server_id: &str) -> Lib {
        Lib {
            kind: LibKind::Mb(api),
            server_id: server_id.into(),
        }
    }
    pub fn as_plex(&self) -> Option<&PlexApi> {
        match &self.kind {
            LibKind::Plex(p) => Some(p),
            LibKind::Mb(_) => None,
        }
    }
    pub fn as_mb(&self) -> Option<&MbApi> {
        match &self.kind {
            LibKind::Mb(m) => Some(m),
            LibKind::Plex(_) => None,
        }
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
        let p = both!(self, a => a.fetch_section_items_paged(base, token, section, start, size, q).await)?;
        Ok(Page {
            total: p.total,
            items: stamp(p.items, &self.server_id),
        })
    }
    pub async fn fetch_recently_played(
        &self,
        base: &str,
        token: &str,
        section: &str,
        count: usize,
    ) -> Result<Vec<PlexItem>> {
        Ok(stamp(
            both!(self, a => a.fetch_recently_played(base, token, section, count).await)?,
            &self.server_id,
        ))
    }
    pub async fn fetch_section_hubs(
        &self,
        base: &str,
        token: &str,
        section: &str,
        count: usize,
    ) -> Result<Vec<PlexHub>> {
        Ok(stamp_hubs(
            both!(self, a => a.fetch_section_hubs(base, token, section, count).await)?,
            &self.server_id,
        ))
    }
    pub async fn fetch_genres(
        &self,
        base: &str,
        token: &str,
        section: &str,
    ) -> Result<Vec<PlexGenre>> {
        both!(self, a => a.fetch_genres(base, token, section).await)
    }
    pub async fn find_start_for_letter(
        &self,
        base: &str,
        token: &str,
        section: &str,
        letter: &str,
        page: usize,
        q: &LibraryQuery,
    ) -> Result<usize> {
        both!(self, a => a.find_start_for_letter(base, token, section, letter, page, q).await)
    }
    pub async fn fetch_home_hubs(
        &self,
        base: &str,
        token: &str,
        count: usize,
    ) -> Result<Vec<PlexHub>> {
        Ok(stamp_hubs(
            both!(self, a => a.fetch_home_hubs(base, token, count).await)?,
            &self.server_id,
        ))
    }
    pub async fn fetch_continue_watching(
        &self,
        base: &str,
        token: &str,
        size: usize,
    ) -> Result<Vec<PlexItem>> {
        Ok(stamp(
            both!(self, a => a.fetch_continue_watching(base, token, size).await)?,
            &self.server_id,
        ))
    }
    pub async fn fetch_hub_items(
        &self,
        base: &str,
        token: &str,
        key: &str,
        start: usize,
        size: usize,
    ) -> Result<Page<PlexItem>> {
        let p = both!(self, a => a.fetch_hub_items(base, token, key, start, size).await)?;
        Ok(Page {
            total: p.total,
            items: stamp(p.items, &self.server_id),
        })
    }
    pub async fn search(
        &self,
        base: &str,
        token: &str,
        q: &str,
        limit: usize,
    ) -> Result<Vec<PlexItem>> {
        Ok(stamp(
            both!(self, a => a.search(base, token, q, limit).await)?,
            &self.server_id,
        ))
    }
    pub async fn fetch_seasons(
        &self,
        base: &str,
        token: &str,
        show: &str,
    ) -> Result<Vec<PlexSeason>> {
        both!(self, a => a.fetch_seasons(base, token, show).await)
    }
    pub async fn fetch_episodes(
        &self,
        base: &str,
        token: &str,
        season: &str,
    ) -> Result<Vec<PlexEpisode>> {
        both!(self, a => a.fetch_episodes(base, token, season).await)
    }
    pub async fn fetch_show_episodes(
        &self,
        base: &str,
        token: &str,
        show: &str,
    ) -> Result<Vec<PlexItem>> {
        Ok(stamp(
            both!(self, a => a.fetch_show_episodes(base, token, show).await)?,
            &self.server_id,
        ))
    }
    pub async fn fetch_details(&self, base: &str, token: &str, key: &str) -> Result<PlexDetails> {
        both!(self, a => a.fetch_details(base, token, key).await)
    }
    /// Extras are Plex's (Jellyfin/Emby have none here).
    pub async fn fetch_extras(&self, base: &str, token: &str, key: &str) -> Result<Vec<PlexExtra>> {
        match &self.kind {
            LibKind::Plex(p) => p.fetch_extras(base, token, key).await,
            LibKind::Mb(_) => Ok(vec![]),
        }
    }
    pub async fn fetch_related(&self, base: &str, token: &str, key: &str) -> Result<Vec<PlexHub>> {
        Ok(stamp_hubs(
            both!(self, a => a.fetch_related(base, token, key).await)?,
            &self.server_id,
        ))
    }
    pub async fn fetch_actor_items(
        &self,
        base: &str,
        token: &str,
        section: &str,
        actor: &str,
        size: usize,
    ) -> Result<Vec<PlexItem>> {
        Ok(stamp(
            both!(self, a => a.fetch_actor_items(base, token, section, actor, size).await)?,
            &self.server_id,
        ))
    }
    pub async fn set_watched(
        &self,
        base: &str,
        token: &str,
        key: &str,
        watched: bool,
    ) -> Result<()> {
        both!(self, a => a.set_watched(base, token, key, watched).await)
    }
    pub async fn fetch_playback_meta(
        &self,
        base: &str,
        token: &str,
        key: &str,
    ) -> Result<PlexPlaybackMeta> {
        both!(self, a => a.fetch_playback_meta(base, token, key).await)
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::settings::Settings;

    fn src(id: &str, kind: Backend) -> Source {
        Source {
            id: id.into(),
            kind,
            url: "http://h".into(),
            user_id: "u".into(),
            user_name: "n".into(),
            server_id: "s".into(),
            server_name: "S".into(),
        }
    }

    #[test]
    fn plex_first_one_per_server() {
        let mut l = vec![];
        upsert(&mut l, src("jf:a", Backend::Jellyfin));
        upsert(&mut l, src("plex", Backend::Plex));
        upsert(&mut l, src("jf:a", Backend::Jellyfin));
        assert_eq!(
            l.iter().map(|s| s.id.as_str()).collect::<Vec<_>>(),
            ["plex", "jf:a"]
        );
        assert_eq!(l[1].tag(), "JF");
    }

    /// Tokens live in the OS credential store only: settings.json never holds one.
    #[test]
    fn settings_json_holds_no_token() {
        let s = Settings {
            sources: vec![src("jf:a", Backend::Jellyfin), src("emby:b", Backend::Emby)],
            ..Default::default()
        };
        let text = serde_json::to_string(&s).unwrap().to_lowercase();
        assert!(!text.contains("token"), "{text}");
        assert!(!text.contains("password"));
        assert!(!text.contains("apikey") && !text.contains("api_key"));
    }
}
