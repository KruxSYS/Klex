//! Signing in to Jellyfin (Quick Connect or password) and Emby (password).

use serde_json::{Value, json};

use super::api::MbClient;
use super::core::{MbDialect, enc, version_problem};
use super::parse::{b, s};
use crate::error::{KlexError, Result};

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct ServerInfo {
    pub id: String,
    pub name: String,
    pub version: String,
    pub product: Option<String>,
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct SignIn {
    pub token: String,
    pub user_id: String,
    pub user_name: String,
    pub server_id: Option<String>,
}

pub fn parse_server_info(o: &Value) -> Result<ServerInfo> {
    Ok(ServerInfo {
        id: s(o, "Id")
            .ok_or_else(|| KlexError::Other("This doesn't look like a media server.".into()))?
            .into(),
        name: s(o, "ServerName").unwrap_or("Server").into(),
        version: s(o, "Version").unwrap_or("").into(),
        product: s(o, "ProductName").map(str::to_string),
    })
}

pub fn parse_sign_in(o: &Value) -> Result<SignIn> {
    let bad = |m: &str| KlexError::Other(m.to_string());
    let user = o
        .get("User")
        .ok_or_else(|| bad("No user in the sign-in reply"))?;
    Ok(SignIn {
        token: s(o, "AccessToken")
            .ok_or_else(|| bad("No token in the sign-in reply"))?
            .into(),
        user_id: s(user, "Id")
            .ok_or_else(|| bad("No user id in the sign-in reply"))?
            .into(),
        user_name: s(user, "Name").unwrap_or("User").into(),
        server_id: s(o, "ServerId").or(s(user, "ServerId")).map(str::to_string),
    })
}

/// `/System/Info/Public` plus the version check, in the TV's words.
pub async fn check_server(c: &MbClient, base: &str) -> Result<ServerInfo> {
    let info = parse_server_info(&c.get_json(base, "/System/Info/Public", None).await?)?;
    if let Some(p) = version_problem(c.dialect, &info.version, info.product.as_deref()) {
        return Err(KlexError::Other(p));
    }
    Ok(info)
}

pub async fn by_name(c: &MbClient, base: &str, user: &str, password: &str) -> Result<SignIn> {
    match c
        .post_json(
            base,
            "/Users/AuthenticateByName",
            None,
            Some(json!({"Username": user, "Pw": password})),
        )
        .await
    {
        Err(e) if matches!(e.http_status(), Some(401)) => {
            Err(KlexError::Other("Wrong user name or password.".into()))
        }
        r => parse_sign_in(&r?),
    }
}

/// Jellyfin Quick Connect: (secret, code), or `None` when it is off on the server.
pub async fn quick_connect_initiate(c: &MbClient, base: &str) -> Result<Option<(String, String)>> {
    match c
        .post_json(base, "/QuickConnect/Initiate", None, None)
        .await
    {
        Ok(o) => Ok(match (s(&o, "Secret"), s(&o, "Code")) {
            (Some(sec), Some(code)) => Some((sec.into(), code.into())),
            _ => None,
        }),
        Err(e) if matches!(e.http_status(), Some(401 | 403 | 404)) => Ok(None),
        Err(e) => Err(e),
    }
}

pub async fn quick_connect_approved(c: &MbClient, base: &str, secret: &str) -> bool {
    c.get_json(
        base,
        &format!("/QuickConnect/Connect?secret={}", enc(secret)),
        None,
    )
    .await
    .is_ok_and(|o| b(&o, "Authenticated"))
}

pub async fn with_quick_connect(c: &MbClient, base: &str, secret: &str) -> Result<SignIn> {
    parse_sign_in(
        &c.post_json(
            base,
            "/Users/AuthenticateWithQuickConnect",
            None,
            Some(json!({"Secret": secret})),
        )
        .await?,
    )
}

/// Is the token still good? Only a 401 means no (a network failure keeps it).
pub async fn token_valid(c: &MbClient, base: &str, token: &str, user_id: &str) -> Option<bool> {
    let path = match c.dialect {
        MbDialect::Jellyfin => "/Users/Me".to_string(),
        MbDialect::Emby => format!("/Users/{}", enc(user_id)),
    };
    match c.get_json(base, &path, Some(token)).await {
        Ok(_) => Some(true),
        Err(e) if e.http_status() == Some(401) => Some(false),
        Err(_) => None,
    }
}

pub async fn logout(c: &MbClient, base: &str, token: &str) {
    let _ = c
        .post_json(base, "/Sessions/Logout", Some(token), None)
        .await;
}
