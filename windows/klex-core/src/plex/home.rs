//! Plex Home (Android `PlexHome`): the household's users and switching to one (with its PIN).
//! The owner's token stays the account token; the switched user's token is the active one.

use crate::error::{KlexError, Result};
use crate::plex::api::PlexApi;

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct HomeUser {
    pub id: String,
    pub title: String,
    pub admin: bool,
    /// Needs a PIN to switch to.
    pub protected: bool,
}

impl HomeUser {
    /// "owner", "PIN", "owner · PIN".
    pub fn badge(&self) -> Option<String> {
        let v: Vec<&str> = [
            self.admin.then_some("owner"),
            self.protected.then_some("PIN"),
        ]
        .into_iter()
        .flatten()
        .collect();
        (!v.is_empty()).then(|| v.join(" · "))
    }
}

/// `plex.tv/api/home/users`.
pub fn parse_users(xml: &str) -> Vec<HomeUser> {
    let Ok(doc) = roxmltree::Document::parse(xml) else {
        return vec![];
    };
    doc.descendants()
        .filter(|n| n.has_tag_name("User"))
        .filter_map(|n| {
            let id = n.attribute("id").filter(|s| !s.is_empty())?;
            let title = n
                .attribute("title")
                .filter(|s| !s.is_empty())
                .or(n.attribute("username").filter(|s| !s.is_empty()))
                .unwrap_or("User");
            Some(HomeUser {
                id: id.into(),
                title: title.into(),
                admin: n.attribute("admin") == Some("1"),
                protected: n.attribute("protected") == Some("1"),
            })
        })
        .collect()
}

/// The token in a switch reply (`authenticationToken`, else `authToken`).
pub fn parse_switch(xml: &str) -> Option<String> {
    let doc = roxmltree::Document::parse(xml).ok()?;
    let r = doc.root_element();
    r.attribute("authenticationToken")
        .or(r.attribute("authToken"))
        .filter(|t| !t.is_empty())
        .map(str::to_string)
}

pub const WRONG_PIN: &str = "Wrong PIN";

impl PlexApi {
    pub async fn home_users(&self, account_token: &str) -> Result<Vec<HomeUser>> {
        let xml = self
            .get_text(
                &format!("{}/api/home/users", self.plex_tv_base()),
                Some(account_token),
            )
            .await?;
        Ok(parse_users(&xml))
    }

    /// The user's token; `Err(WRONG_PIN)` when plex.tv refuses the PIN.
    pub async fn switch_home_user(
        &self,
        account_token: &str,
        user: &HomeUser,
        pin: Option<&str>,
    ) -> Result<String> {
        let mut url = format!("{}/api/home/users/{}/switch", self.plex_tv_base(), user.id);
        if let Some(p) = pin {
            url.push_str(&format!(
                "?pin={}",
                url::form_urlencoded::byte_serialize(p.as_bytes()).collect::<String>()
            ));
        }
        match self.post_text(&url, account_token).await {
            Ok(xml) => {
                parse_switch(&xml).ok_or_else(|| KlexError::Other("no token in the reply".into()))
            }
            Err(e) if pin.is_some() && matches!(e.http_status(), Some(401 | 403)) => {
                Err(KlexError::Other(WRONG_PIN.into()))
            }
            Err(e) => Err(e),
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn users_and_switch_replies() {
        let xml = r#"<MediaContainer size="3"><User id="1" title="Alice" admin="1" protected="0"/>
            <User id="2" username="kid" protected="1"/><User title="no id"/></MediaContainer>"#;
        let u = parse_users(xml);
        assert_eq!(u.len(), 2);
        assert_eq!(u[0].badge().as_deref(), Some("owner"));
        assert_eq!(u[1].title, "kid");
        assert_eq!(u[1].badge().as_deref(), Some("PIN"));
        assert!(parse_users("not xml").is_empty());
        assert_eq!(
            parse_switch(r#"<user id="2" authenticationToken="tok"/>"#).as_deref(),
            Some("tok")
        );
        assert_eq!(
            parse_switch(r#"<user authToken="t2"/>"#).as_deref(),
            Some("t2")
        );
        assert_eq!(parse_switch(r#"<user/>"#), None);
    }
}
