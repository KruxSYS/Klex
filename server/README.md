# Tautulli status proxy (optional)

Klex's Activity screen normally talks to Tautulli directly. You link it in **Settings › Connected services › Tautulli** with your Tautulli address and its API key, and the key is stored encrypted on the TV.

If you'd rather not put the Tautulli API key on every TV, use `tautulli-status.php` instead. It's a small PHP script for your own web server: it holds the key, and the app sends only the viewer's Plex token. Link it in the app with the **Proxy script** method and the script's URL.

## What it does

- It answers `GET tautulli-status.php?sections=activity,history,stats` with what the Activity screen shows: what's playing, recent plays and the most watched titles.
- With `REQUIRE_PLEX_USER = true` (the default), the caller must send a Plex token (`X-Plex-Token` header). The script checks that token with plex.tv and only answers Plex accounts that are users of this server. That check is cached for a few minutes.
- Replies are cached briefly, so several TVs polling at once hit Tautulli only once.

## Set up

1. Copy `tautulli-status.php` to your web server as **`tautulli-status.local.php`**. Files named `*.local.php` are git-ignored, so your real values never end up in a commit.
2. Edit the constants at the top:
   - `TAUTULLI_URL`: the Tautulli address the web server can reach, for example `http://127.0.0.1:8181` (no trailing slash).
   - `TAUTULLI_API_KEY`: from Tautulli › Settings › Web Interface › API key.
   - Optional: `REQUIRE_PLEX_USER`, `HISTORY_LENGTH`, `STATS_DAYS`, the cache times, and `CORS_ORIGIN` (only needed if a browser page on another origin reads it).
3. Serve it over **https**, because the app sends the viewer's Plex token to it. Requirements: PHP 7.4+ with the curl extension.
4. In Klex, open Settings › Connected services › Tautulli, choose **Proxy script** and enter the script's full URL. On Android TV you can also use **Link from phone**.

The copy in this repository keeps placeholder values (`TAUTULLI_URL_HERE`, `TAUTULLI_API_KEY_HERE`), and the script refuses to run until they're replaced. Never commit a copy with real values.
