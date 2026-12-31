"""
TEST / DOCS ONLY: mock plex.tv + Plex Media Server + Seerr + Tautulli + TMDB images, as a mitmproxy addon, for the
README and site screenshots (tools/screenshots/README.md). The hosts below are answered here (the sync WebSocket is
sent to the mock sync stack, service/test/compose.mock.yaml, on the same compose network); everything else passes
through untouched, because the TV's proxy setting is device-wide while the shots are taken.

  mitmdump -s mockplex.py --listen-port 8080 --set connection_strategy=lazy

Hosts it answers:
  plex.tv                    sign-in check, the server list (one server, the mock sync stack's ...0a01)
  *.plex.direct              the Plex server: hubs, libraries, details, seasons/episodes, search, images, files
  seerr.example.com          Seerr (API key "goodkey")
  tautulli.example.com       Tautulli (API key "goodkey")
  image.tmdb.org             Seerr's posters, backdrops and headshots
  sync.example.com           -> the mock stack's web service (WebSocket proxy to sync)
The library is catalog.py; artwork is art/ plus service/test/readme-shots/art/.
"""
import json
import os
import sys
import urllib.parse
from xml.sax.saxutils import quoteattr

from mitmproxy import http

HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, HERE)
import catalog as C  # noqa: E402

ART_DIRS = [os.path.join(HERE, "art"), os.environ.get("README_ART", os.path.join(HERE, "../../service/test/readme-shots/art"))]
MEDIA_DIR = os.environ.get("SHOTS_MEDIA", os.path.join(HERE, "media"))
SERVER_HOST = "192-0-2-10.%s.plex.direct" % ("0" * 32)
REMOTE_HOST = "198-51-100-20.%s.plex.direct" % ("0" * 32)
RELAY_HOST = "198-51-100-30.%s.plex.direct" % ("0" * 32)
# TEST ONLY: "host:port" of a real Plex Media Server. When set, every *.plex.direct request goes there (plain http,
# token removed: the throwaway server is unclaimed) instead of the mock library; plex.tv stays mocked.
PMS_UPSTREAM = os.environ.get("KLEX_MOCK_PMS_UPSTREAM", "").strip()
# TEST ONLY, with PMS_UPSTREAM: "ratingKey:ms" adds a resume point to that item in the server's replies (an unclaimed
# server has no user, so it keeps none), to start a real stream partway in.
PMS_RESUME = os.environ.get("KLEX_MOCK_PMS_RESUME", "").strip()
# Rating keys whose 4K HDR10 file is served as 1080p H.264: an emulator has no 10-bit decoder and the mock no transcoder.
SDR = set(filter(None, os.environ.get("KLEX_MOCK_SDR", "").replace(" ", "").split(",")))
SYNC_UPSTREAM = (os.environ.get("SYNC_UPSTREAM_HOST", "web"), int(os.environ.get("SYNC_UPSTREAM_PORT", "8080")))
API_KEY = "goodkey"

# ----------------------------------------------------------------------------------------------------------------
# artwork
# ----------------------------------------------------------------------------------------------------------------
_files = {}


def read(path):
    if path not in _files:
        with open(path, "rb") as f:
            _files[path] = f.read()
    return _files[path]


def art(*names):
    for n in names:
        for d in ART_DIRS:
            p = os.path.join(d, n + ".jpg")
            if os.path.exists(p):
                return read(p)
    return None


def poster_of(slug):
    return art("poster-" + slug, slug)


def backdrop_of(slug):
    return art("backdrop-" + slug, "still-" + slug, "poster-" + slug, slug)


def jpeg(data):
    if data is None:
        return http.Response.make(404, b"", {})
    return http.Response.make(200, data, {"Content-Type": "image/jpeg", "Cache-Control": "max-age=86400"})


# ----------------------------------------------------------------------------------------------------------------
# ids and lookups
# ----------------------------------------------------------------------------------------------------------------
def season_key(show, s):
    return f"{show['ratingKey']}{s}"


def episode_key(show, s, e):
    return f"{show['ratingKey']}{s}{e:02d}"


EPISODES = {}   # rk -> (show, season, episode, (title, summary, still))
SEASONS = {}    # rk -> (show, season)
for _sh in C.SHOWS:
    for _si, _eps in enumerate(_sh["seasons"], start=1):
        SEASONS[season_key(_sh, _si)] = (_sh, _si)
        for _ei, _ep in enumerate(_eps, start=1):
            EPISODES[episode_key(_sh, _si, _ei)] = (_sh, _si, _ei, _ep)

EXTRAS = {}     # rk -> (parent rk, kind, title)
for _m in C.MOVIES:
    EXTRAS[_m["ratingKey"] + "01"] = (_m["ratingKey"], "trailer", "Official Trailer")
    EXTRAS[_m["ratingKey"] + "02"] = (_m["ratingKey"], "behindTheScenes", "Making " + _m["title"])
for _sh in C.SHOWS:
    EXTRAS[_sh["ratingKey"] + "01"] = (_sh["ratingKey"], "trailer", "Season 1 Trailer")


def title_sort(t):
    return t[4:] if t.startswith("The ") else t


def ep_watched(show, s, e):
    w = show.get("watched_through")
    return bool(w) and (s, e) <= w


def ep_offset(show, s, e, dur):
    o = show.get("offset")
    return int(dur * o[2]) if o and (o[0], o[1]) == (s, e) else 0


def genre_id(name):
    return str(abs(hash_str(name)) % 9000 + 100)


def hash_str(s):
    h = 0
    for ch in s:
        h = (h * 31 + ord(ch)) & 0xFFFFFFFF
    return h


def a(**kw):
    return " ".join(f"{k}={quoteattr(str(v))}" for k, v in kw.items() if v is not None and v != "")


# ----------------------------------------------------------------------------------------------------------------
# Plex XML
# ----------------------------------------------------------------------------------------------------------------
def media_xml(rk, dur, uhd=False, part_file="clip.mp4"):
    w, h = (3840, 2160) if uhd else (1920, 1080)
    size = media_size(part_file)
    vid = (f'<Stream {a(id="1" + rk, streamType=1, default=1, codec="hevc" if uhd else "h264", index=0, width=w, height=h, bitDepth=10 if uhd else 8, colorTrc="smpte2084" if uhd else None, colorPrimaries="bt2020" if uhd else None, displayTitle="4K HDR10" if uhd else "1080p", extendedDisplayTitle="4K HDR10 (HEVC Main 10)" if uhd else "1080p (H.264)")}/>')
    aud = (f'<Stream {a(id="2" + rk, streamType=2, selected=1, default=1, codec="aac", index=1, channels=6, audioChannelLayout="5.1(side)", language="English", languageTag="en", languageCode="eng", displayTitle="English (AAC 5.1)", extendedDisplayTitle="English (AAC 5.1)")}/>'
           f'<Stream {a(id="4" + rk, streamType=2, codec="aac", index=2, channels=2, language="English", languageTag="en", languageCode="eng", title="Commentary", displayTitle="English (AAC Stereo)", extendedDisplayTitle="Commentary (English AAC Stereo)")}/>')
    subs = (f'<Stream {a(id="3" + rk, streamType=3, codec="srt", key="/library/streams/3" + rk, language="English", languageTag="en", languageCode="eng", displayTitle="English (SRT External)", extendedDisplayTitle="English (SRT External)")}/>'
            f'<Stream {a(id="5" + rk, streamType=3, codec="srt", key="/library/streams/5" + rk, language="Español", languageTag="es", languageCode="spa", displayTitle="Español (SRT External)", extendedDisplayTitle="Español (SRT External)")}/>')
    return (f'<Media {a(id=rk, duration=dur, bitrate=24000 if uhd else 9000, width=w, height=h, aspectRatio="1.78", audioChannels=6, audioCodec="aac", videoCodec="hevc" if uhd else "h264", videoResolution="4k" if uhd else "1080", container="mp4", videoFrameRate="24p", videoProfile="main 10" if uhd else "high")}>'
            f'<Part {a(id=rk, key=f"/library/parts/{rk}/{part_file}", duration=dur, container="mp4", size=size, file=f"/media/{rk}.mp4", indexes="sd" if os.path.exists(os.path.join(MEDIA_DIR, "preview.bif")) else None)}>'
            + vid + aud + subs + "</Part></Media>")


def av_media_xml(rk, dur):
    """TEST ONLY (KLEX_MOCK_AV_TESTS=1): a Dolby Vision / Atmos test title, streams as PMS 1.43 reports them."""
    title, part_file, container, video, audio = C.AV_TESTS[rk]
    w, h = (1920, 1080) if part_file.startswith("truehd") else (1280, 720)
    vid = f'<Stream {a(id="1" + rk, streamType=1, default=1, codec="hevc", index=0, width=w, height=h, bitDepth=10, colorTrc="smpte2084", colorPrimaries="bt2020", profile="main 10", displayTitle="720p DoVi/HDR10", **video)}/>'
    aud = f'<Stream {a(id="2" + rk, streamType=2, selected=1, default=1, index=1, language="English", languageTag="en", languageCode="eng", **audio)}/>'
    return (f'<Media {a(id=rk, duration=dur, bitrate=3000, width=w, height=h, audioChannels=audio["channels"], audioCodec=audio["codec"], videoCodec="hevc", videoResolution="720", container=container, videoProfile="main 10")}>'
            f'<Part {a(id=rk, key=f"/library/parts/{rk}/{part_file}", duration=dur, container=container, size=media_size(part_file), file=f"/media/{part_file}")}>'
            + vid + aud + "</Part></Media>")


def media_size(name):
    p = os.path.join(MEDIA_DIR, name)
    return os.path.getsize(p) if os.path.exists(p) else 1


def people_xml(cast, director):
    out = [f'<Director {a(id=900 + C.DIRECTORS.index(director) if director in C.DIRECTORS else 900, filter="director=900", tag=director)}/>',
           f'<Writer {a(id=950, filter="writer=950", tag=director)}/>']
    for pid, role in cast:
        name, img = C.PEOPLE[pid]
        out.append(f'<Role {a(id=pid, filter=f"actor={pid}", tag=name, role=role, thumb=f"https://people.example.com/{img}.jpg")}/>')
    return "".join(out)


def ratings_xml(r):
    aud = min(10.0, round(r + 0.3, 1))
    return (f'<Rating image="rottentomatoes://image.rating.ripe" value="{r}" type="critic"/>'
            f'<Rating image="rottentomatoes://image.rating.upright" value="{aud}" type="audience"/>'
            f'<Rating image="imdb://image.rating" value="{round(r - 0.6, 1)}" type="audience"/>')


def markers_xml(dur):
    return (f'<Marker type="intro" startTimeOffset="15000" endTimeOffset="95000"/>'
            f'<Marker type="credits" startTimeOffset="{max(dur - 240000, dur * 9 // 10)}" endTimeOffset="{dur}" final="1"/>'
            + "".join(f'<Chapter {a(id=i + 1, tag=t, index=i + 1, startTimeOffset=int(dur * f), endTimeOffset=int(dur * g))}/>'
                      for i, (t, f, g) in enumerate([("Opening", 0, .12), ("The Signal", .12, .38), ("Crossing", .38, .63),
                                                     ("The Storm", .63, .86), ("Home", .86, 1)])))


def movie_xml(m, full=False, playable=False):
    rk = m["ratingKey"]
    attrs = a(ratingKey=rk, key=f"/library/metadata/{rk}", guid=f"plex://movie/mock{rk}", type="movie", title=m["title"],
              titleSort=title_sort(m["title"]), librarySectionID=1, librarySectionTitle="Movies", studio="Harbourlight Pictures",
              contentRating=m["contentRating"], summary=m["summary"], rating=m["rating"],
              audienceRating=min(10.0, round(m["rating"] + 0.3, 1)), viewOffset=m["viewOffset"] or None,
              viewCount=m["viewCount"] or None, lastViewedAt=(C.NOW - 86400) if (m["viewOffset"] or m["viewCount"]) else None,
              year=m["year"], tagline=m["tagline"], thumb=f"/library/metadata/{rk}/thumb/1", art=f"/library/metadata/{rk}/art/1",
              duration=m["duration"], originallyAvailableAt=f'{m["year"]}-06-12', addedAt=m["addedAt"],
              audienceRatingImage="rottentomatoes://image.rating.upright", ratingImage="rottentomatoes://image.rating.ripe")
    body = (av_media_xml(rk, m["duration"]) if m.get("av") else
            media_xml(rk, m["duration"], m["uhd"] and rk not in SDR, "big.mp4" if rk == "122" else "clip.mp4"))
    body += "".join(f'<Genre {a(id=genre_id(g), filter="genre=" + genre_id(g), tag=g)}/>' for g in m["genres"])
    if full or playable:
        body += ratings_xml(m["rating"]) + people_xml(m["cast"], C.DIRECTORS[m["director"]])
        body += markers_xml(m["duration"])
    if m.get("collection"):
        body += f'<Collection {a(id=700, filter="collection=700", tag=m["collection"])}/>'
    # TEST ONLY: the merge titles carry an IMDb id (the Jellyfin rig's copy gets the same one), so
    # Klex can match them by id as well as by title + year.
    if rk == "951":
        body += '<Guid id="imdb://tt9510001"/>'
    return f"<Video {attrs}>{body}</Video>"


def show_counts(sh):
    total = sum(len(s) for s in sh["seasons"])
    w = sh.get("watched_through")
    watched = 0
    if w:
        for si, eps in enumerate(sh["seasons"], start=1):
            for ei in range(1, len(eps) + 1):
                watched += (si, ei) <= w
    return total, watched


def show_xml(sh, full=False):
    rk = sh["ratingKey"]
    total, watched = show_counts(sh)
    attrs = a(ratingKey=rk, key=f"/library/metadata/{rk}/children", guid=f"plex://show/mock{rk}", type="show", title=sh["title"],
              titleSort=title_sort(sh["title"]), librarySectionID=2, librarySectionTitle="TV Shows", studio="Harbourlight Television",
              contentRating=sh["contentRating"], summary=sh["summary"], rating=sh["rating"],
              audienceRating=min(10.0, round(sh["rating"] + 0.2, 1)), year=sh["year"], tagline=sh["tagline"],
              thumb=f"/library/metadata/{rk}/thumb/1", art=f"/library/metadata/{rk}/art/1", duration=sh["epMins"] * 60000,
              leafCount=total, viewedLeafCount=watched, childCount=len(sh["seasons"]), addedAt=sh["addedAt"],
              originallyAvailableAt=f'{sh["year"]}-09-01', lastViewedAt=(C.NOW - 3600) if watched else None)
    body = "".join(f'<Genre {a(id=genre_id(g), filter="genre=" + genre_id(g), tag=g)}/>' for g in sh["genres"])
    if full:
        body += ratings_xml(sh["rating"])
        for pid, role in sh["cast"]:
            name, img = C.PEOPLE[pid]
            body += f'<Role {a(id=pid, filter=f"actor={pid}", tag=name, role=role, thumb=f"https://people.example.com/{img}.jpg")}/>'
    return f"<Directory {attrs}>{body}</Directory>"


def season_xml(sh, si):
    rk = season_key(sh, si)
    eps = sh["seasons"][si - 1]
    watched = sum(ep_watched(sh, si, e) for e in range(1, len(eps) + 1))
    return (f'<Directory {a(ratingKey=rk, key=f"/library/metadata/{rk}/children", parentRatingKey=sh["ratingKey"], type="season", title=f"Season {si}", parentTitle=sh["title"], index=si, parentIndex=si, summary="", thumb=f"/library/metadata/{sh["ratingKey"]}/thumb/1", art=f"/library/metadata/{sh["ratingKey"]}/art/1", parentThumb=f"/library/metadata/{sh["ratingKey"]}/thumb/1", leafCount=len(eps), viewedLeafCount=watched, librarySectionID=2, addedAt=sh["addedAt"])}/>')


def episode_xml(rk, full=False):
    sh, si, ei, (title, summary, _still) = EPISODES[rk]
    dur = sh["epMins"] * 60000 + (ei * 37000) % 300000
    off = ep_offset(sh, si, ei, dur)
    srk = sh["ratingKey"]
    attrs = a(ratingKey=rk, key=f"/library/metadata/{rk}", parentRatingKey=season_key(sh, si), grandparentRatingKey=srk,
              guid=f"plex://episode/mock{rk}", type="episode", title=title, grandparentTitle=sh["title"], parentTitle=f"Season {si}",
              contentRating=sh["contentRating"], summary=summary, index=ei, parentIndex=si, year=sh["year"] + si - 1,
              thumb=f"/library/metadata/{rk}/thumb/1", art=f"/library/metadata/{srk}/art/1",
              parentThumb=f"/library/metadata/{srk}/thumb/1", grandparentThumb=f"/library/metadata/{srk}/thumb/1",
              grandparentArt=f"/library/metadata/{srk}/art/1", duration=dur, viewOffset=off or None,
              viewCount=1 if ep_watched(sh, si, ei) else None, librarySectionID=2, librarySectionTitle="TV Shows",
              originallyAvailableAt=f"{sh['year'] + si - 1}-{9 + (ei > 4):02d}-{(ei * 7) % 28 + 1:02d}",
              addedAt=sh["addedAt"] - (len(EPISODES) - ei) * 60, rating=sh["rating"])
    body = media_xml(rk, dur)
    if full:
        body += people_xml(sh["cast"][:4], sh["director"] if sh["director"] in C.DIRECTORS else C.DIRECTORS[0])
        body += markers_xml(dur)
    return f"<Video {attrs}>{body}</Video>"


def extra_xml(rk):
    parent, kind, title = EXTRAS[rk]
    dur = 150000 if kind == "trailer" else 540000
    return (f'<Video {a(ratingKey=rk, key=f"/library/metadata/{rk}", type="clip", title=title, subtype=kind, extraType=1 if kind == "trailer" else 5, index=1, thumb=f"/library/metadata/{parent}/art/1", art=f"/library/metadata/{parent}/art/1", duration=dur, year=2025, addedAt=C.NOW - 86400)}>'
            + media_xml(rk, dur) + "</Video>")


def item_xml(rk, full=False):
    if rk in C.MOVIE_BY_KEY:
        return movie_xml(C.MOVIE_BY_KEY[rk], full=full)
    if rk in C.SHOW_BY_KEY:
        return show_xml(C.SHOW_BY_KEY[rk], full=full)
    if rk in SEASONS:
        return season_xml(*SEASONS[rk])
    if rk in EPISODES:
        return episode_xml(rk, full=full)
    if rk in EXTRAS:
        return extra_xml(rk)
    return ""


def container(body, **attrs):
    attrs.setdefault("size", body.count("<Video ") + body.count("<Directory ") + body.count("<Hub "))
    return http.Response.make(200, f'<?xml version="1.0" encoding="UTF-8"?>\n<MediaContainer {a(**attrs)}>{body}</MediaContainer>',
                              {"Content-Type": "text/xml;charset=utf-8"})


def hub(ident, title, typ, keys, key=None, more=0, context=None):
    items = "".join(item_xml(k) for k in keys)
    return (f'<Hub {a(hubIdentifier=ident, key=key or "/hubs/items/" + ident, title=title, type=typ, size=len(keys), more=more, context=context, style="shelf")}>'
            + items + "</Hub>")


CW = ["101", "201104", "102"]
RECENT_MOVIES = [m["ratingKey"] for m in sorted(C.MOVIES, key=lambda m: -m["addedAt"])][:14]
TOP_MOVIES = [m["ratingKey"] for m in sorted(C.MOVIES, key=lambda m: -m["rating"])][:14]
NEW_RELEASES = [m["ratingKey"] for m in sorted(C.MOVIES, key=lambda m: (-m["year"], -m["rating"]))][:14]
RECENT_EPISODES = ["202106", "202105", "201204", "201203", "203105", "202104", "201202", "203104"]
SHOW_KEYS = [s["ratingKey"] for s in C.SHOWS]


def home_hubs():
    return (hub("home.continue", "Continue Watching", "mixed", CW, key="/hubs/continueWatching/items")
            + hub("home.movies.recent", "Recently Added Movies", "movie", RECENT_MOVIES, more=1)
            + hub("home.television.recent", "Recently Added TV", "episode", RECENT_EPISODES)
            + hub("home.movies.toprated", "Top Rated Movies", "movie", TOP_MOVIES)
            + hub("home.movies.new", "New Releases", "movie", NEW_RELEASES))


def section_hubs(sec):
    if sec == "1":
        return (hub("movie.inprogress.1", "Continue Watching", "movie", ["101", "102"])
                + hub("movie.recentlyadded.1", "Recently Added in Movies", "movie", RECENT_MOVIES, more=1)
                + hub("movie.toprated.1", "Top Rated", "movie", TOP_MOVIES))
    return (hub("tv.inprogress.2", "Continue Watching", "episode", ["201104"])
            + hub("tv.recentlyaired.2", "Recently Added Episodes", "episode", RECENT_EPISODES)
            + hub("tv.shows.2", "Shows", "show", SHOW_KEYS))


def section_items(sec, q):
    if sec == "1":
        items = list(C.MOVIES)
        if q.get("unwatched") == "1":
            items = [m for m in items if not m["viewCount"]]
        if q.get("inProgress") == "1":
            items = [m for m in items if m["viewOffset"]]
        if q.get("genre"):
            items = [m for m in items if any(genre_id(g) == q["genre"] for g in m["genres"])]
        if q.get("actor"):
            items = [m for m in items if any(str(p) == q["actor"] for p, _ in m["cast"])]
        sort = q.get("sort", "titleSort:asc")
        key = {"addedAt": lambda m: -m["addedAt"], "year": lambda m: (-m["year"], title_sort(m["title"])),
               "rating": lambda m: -m["rating"]}.get(sort.split(":")[0], lambda m: title_sort(m["title"]).lower())
        return [m["ratingKey"] for m in sorted(items, key=key)]
    items = list(C.SHOWS)
    if q.get("actor"):
        items = [s for s in items if any(str(p) == q["actor"] for p, _ in s["cast"])]
    return [s["ratingKey"] for s in sorted(items, key=lambda s: title_sort(s["title"]).lower())]


def search(query):
    ql = query.lower()
    hits = [m["ratingKey"] for m in C.MOVIES if ql in m["title"].lower()]
    hits += [s["ratingKey"] for s in C.SHOWS if ql in s["title"].lower()]
    hits += [rk for rk, (sh, si, ei, ep) in EPISODES.items() if ql in ep[0].lower()]
    return hits


def related(rk):
    if rk in C.SHOW_BY_KEY:
        others = [k for k in SHOW_KEYS if k != rk]
        return hub("tv.related", "Related Shows", "show", others, context="hub.tv.related")
    m = C.MOVIE_BY_KEY.get(rk)
    if not m:
        return ""
    out = ""
    if m.get("collection"):
        keys = [x["ratingKey"] for x in C.MOVIES if x.get("collection") == m["collection"]]
        out += hub("collection.related.1.1", f'The {m["collection"].replace("The ", "")} Collection', "movie", keys,
                   context="hub.collection.related")
    lead = m["cast"][0][0]
    more = [x["ratingKey"] for x in C.MOVIES if x is not m and any(p == lead for p, _ in x["cast"])]
    if more:
        out += hub("movie.related.actor", f"More with {C.PEOPLE[lead][0]}", "movie", more[:12], context="hub.movie.actor")
    sim = [x["ratingKey"] for x in C.MOVIES if x is not m and set(x["genres"]) & set(m["genres"])]
    out += hub("movie.similar", "Similar Movies", "movie", sim[:12], context="hub.movie.similar")
    return out


def photo(url_path):
    if "people.example.com/" in url_path or "/person-" in url_path:
        name = url_path.rsplit("/", 1)[-1].split(".")[0].split("?")[0]
        return jpeg(art(name))
    parts = url_path.split("?")[0].split("/")
    if len(parts) < 5 or parts[1] != "library" or parts[2] != "metadata":
        return jpeg(None)
    rk, kind = parts[3], parts[4]
    if rk in C.MOVIE_BY_KEY or rk in C.SHOW_BY_KEY:
        slug = (C.MOVIE_BY_KEY.get(rk) or C.SHOW_BY_KEY.get(rk))["slug"]
        return jpeg(backdrop_of(slug) if kind == "art" else poster_of(slug))
    if rk in SEASONS:
        sh = SEASONS[rk][0]
        return jpeg(backdrop_of(sh["slug"]) if kind == "art" else poster_of(sh["slug"]))
    if rk in EPISODES:
        sh, _, _, ep = EPISODES[rk]
        return jpeg(backdrop_of(sh["slug"]) if kind == "art" else (art(ep[2]) if ep[2] else backdrop_of(sh["slug"])))
    if rk in EXTRAS:
        return photo(f"/library/metadata/{EXTRAS[rk][0]}/art/1")
    return jpeg(None)


def ranged(flow, name):
    path = os.path.join(MEDIA_DIR, name)
    total = os.path.getsize(path)
    rng = flow.request.headers.get("Range", "")
    start, end = 0, total - 1
    status = 200
    if rng.startswith("bytes="):
        lo, _, hi = rng[6:].split(",")[0].partition("-")
        start = int(lo) if lo else max(0, total - int(hi))
        end = min(int(hi), total - 1) if (lo and hi) else total - 1
        status = 206
    # At most 8 MB per reply: ExoPlayer and the download manager ask again for the rest.
    end = min(end, start + 8 * 1024 * 1024 - 1)
    with open(path, "rb") as f:
        f.seek(start)
        data = f.read(end - start + 1)
    headers = {"Content-Type": "video/mp4", "Accept-Ranges": "bytes"}
    if status == 206 or end < total - 1:
        status = 206
        headers["Content-Range"] = f"bytes {start}-{end}/{total}"
    return http.Response.make(status, data, headers)


SRT = ("1\n00:00:16,000 --> 00:00:20,000\nThe tide's turning. We should go.\n\n"
       "2\n00:00:21,500 --> 00:00:25,000\nNot yet. Listen.\n\n").encode()


def pms(flow, path, q):
    start = int(q.get("X-Plex-Container-Start", "0"))
    size = int(q.get("X-Plex-Container-Size", "60"))
    parts = path.split("/")
    if path == "/identity":
        return container("", machineIdentifier=C.MACHINE, version="1.42.2.10156", size=0)
    if path == "/library/sections":
        return container(f'<Directory {a(key=1, type="movie", title="Movies", agent="tv.plex.agents.movie", art="/library/metadata/105/art/1")}/>'
                         f'<Directory {a(key=2, type="show", title="TV Shows", agent="tv.plex.agents.series", art="/library/metadata/201/art/1")}/>')
    if len(parts) >= 5 and parts[1:3] == ["library", "sections"]:
        sec, what = parts[3], parts[4]
        if what == "all":
            keys = section_items(sec, q)
            page = keys[start:start + size]
            return container("".join(item_xml(k) for k in page), size=len(page), totalSize=len(keys), offset=start,
                             librarySectionID=sec, librarySectionTitle="Movies" if sec == "1" else "TV Shows")
        if what == "genre":
            src = C.MOVIES if sec == "1" else C.SHOWS
            names = sorted({g for x in src for g in x["genres"]})
            return container("".join(f'<Directory {a(key=genre_id(g), title=g)}/>' for g in names))
    if path == "/hubs":
        return container(home_hubs())
    if path.startswith("/hubs/sections/"):
        return container(section_hubs(parts[3]))
    if path in ("/hubs/continueWatching/items", "/hubs/home/continueWatching", "/library/onDeck"):
        return container("".join(item_xml(k) for k in CW))
    if path.startswith("/hubs/items/") or path == "/hubs/home/recentlyAdded":
        keys = RECENT_MOVIES
        page = keys[start:start + size]
        return container("".join(item_xml(k) for k in page), totalSize=len(keys))
    if path in ("/library/search", "/search", "/hubs/search"):
        hits = search(q.get("query", ""))
        return container("".join(f'<SearchResult score="1">{item_xml(k)}</SearchResult>' for k in hits), size=len(hits))
    if path.startswith("/photo/:/transcode"):
        return photo(urllib.parse.unquote(q.get("url", "")))
    if len(parts) >= 4 and parts[1:3] == ["library", "metadata"]:
        rk = parts[3]
        sub = parts[4] if len(parts) > 4 else ""
        if sub in ("thumb", "art"):
            return photo(path)
        if sub == "":
            return container(item_xml(rk, full=True), size=1, librarySectionID=1 if rk in C.MOVIE_BY_KEY else 2)
        if sub == "children":
            if rk in C.SHOW_BY_KEY:
                sh = C.SHOW_BY_KEY[rk]
                return container("".join(season_xml(sh, i) for i in range(1, len(sh["seasons"]) + 1)),
                                 parentTitle=sh["title"], art=f"/library/metadata/{rk}/art/1")
            if rk in SEASONS:
                sh, si = SEASONS[rk]
                return container("".join(episode_xml(episode_key(sh, si, e)) for e in range(1, len(sh["seasons"][si - 1]) + 1)),
                                 grandparentTitle=sh["title"], parentIndex=si)
        if sub == "allLeaves" and rk in C.SHOW_BY_KEY:
            return container("".join(episode_xml(k) for k in EPISODES if k.startswith(rk)))
        if sub == "extras":
            return container("".join(extra_xml(k) for k, v in EXTRAS.items() if v[0] == rk))
        if sub == "related":
            return container(related(rk))
        if sub == "similar":
            return container("")
    if len(parts) >= 4 and parts[1:3] == ["library", "parts"]:
        if path.endswith("/indexes/sd"):
            bif = os.path.join(MEDIA_DIR, "preview.bif")  # make-bif.sh
            if os.path.exists(bif):
                with open(bif, "rb") as f:
                    return http.Response.make(200, f.read(), {"Content-Type": "application/octet-stream"})
            return http.Response.make(404, b"", {})
        served = ("clip.mp4", "big.mp4") + tuple(v[1] for v in C.AV_TESTS.values())
        return ranged(flow, parts[-1] if parts[-1] in served else "clip.mp4")
    if path.startswith("/library/streams/"):
        return http.Response.make(200, SRT, {"Content-Type": "text/plain;charset=utf-8"})
    if path.startswith("/:/") or path.startswith("/video/:/transcode/universal/stop") or path.startswith("/library/parts"):
        return http.Response.make(200, b"", {})
    return container("", size=0)


def plex_tv(path, q):
    if path.startswith("/api/v2/user"):
        return http.Response.make(200, json.dumps(dict(C.USER, email="alice@example.com", authToken=C.TOKEN)),
                                  {"Content-Type": "application/json"})
    if path.startswith("/api/resources") or path.startswith("/api/v2/resources"):
        dev = (f'<Device {a(name=C.SERVER_NAME, product="Plex Media Server", productVersion="1.42.2", platform="Linux", provides="server", clientIdentifier=C.MACHINE, accessToken=C.TOKEN, owned=1, presence=1, httpsRequired=1, publicAddressMatches=1)}>'
               f'<Connection {a(protocol="https", address="192.0.2.10", port=32400, uri=f"https://{SERVER_HOST}:32400", local=1)}/>'
               # More addresses for Settings › Server connection: remote and relay answer like the local one; the
               # plain-http one (TEST-NET, never answers) only shows with Secure connections only off.
               f'<Connection {a(protocol="https", address="198.51.100.20", port=32400, uri=f"https://{REMOTE_HOST}:32400", local=0)}/>'
               f'<Connection {a(protocol="https", address="198.51.100.30", port=8443, uri=f"https://{RELAY_HOST}:8443", local=0, relay=1)}/>'
               f'<Connection {a(protocol="http", address="192.0.2.10", port=32400, uri="http://192.0.2.10:32400", local=1)}/></Device>')
        return http.Response.make(200, f'<?xml version="1.0" encoding="UTF-8"?>\n<MediaContainer size="1">{dev}</MediaContainer>',
                                  {"Content-Type": "text/xml;charset=utf-8"})
    if path.startswith("/api/v2/pins"):
        # TEST ONLY: PIN sign-in that never gets approved (screenshots of the waiting step).
        strong = q.get("strong") == "true"
        pin = {"id": 4242 if strong else 4243, "code": "x7k2m9q4w8e1r5t3y6u0" if strong else "K7Q4", "authToken": None}
        return http.Response.make(201 if path == "/api/v2/pins" else 200, json.dumps(pin), {"Content-Type": "application/json"})
    if path.startswith("/api/home/users") and path.endswith("/switch"):
        # TEST ONLY: the kid's PIN is 1234; a switch answers with the same mock token (one library).
        pin = q.get("pin")
        if "/1099/" in path and pin != "1234":
            return http.Response.make(401, b"", {})
        return http.Response.make(201, f'<?xml version="1.0" encoding="UTF-8"?>\n<user {a(id=1099 if "/1099/" in path else C.USER["id"], authenticationToken=C.TOKEN)}/>',
                                  {"Content-Type": "text/xml;charset=utf-8"})
    if path.startswith("/api/home/users"):
        return http.Response.make(200, f'<?xml version="1.0" encoding="UTF-8"?>\n<MediaContainer size="2"><User {a(id=C.USER["id"], title="Alice", admin=1, protected=0, restricted=0, home=1)}/>'
                                  f'<User {a(id=1099, title="Robin", admin=0, protected=1, restricted=1, home=1)}/></MediaContainer>',
                                  {"Content-Type": "text/xml;charset=utf-8"})
    return http.Response.make(404, b"", {})


# ----------------------------------------------------------------------------------------------------------------
# Seerr
# ----------------------------------------------------------------------------------------------------------------
def tmdb_id(rk):
    return 7000 + int(rk)


def seerr_titles():
    out = []
    for m in C.MOVIES:
        out.append(dict(id=tmdb_id(m["ratingKey"]), mediaType="movie", title=m["title"], releaseDate=f'{m["year"]}-06-12',
                        voteAverage=m["rating"], overview=m["summary"], posterPath=f'/poster-{m["slug"]}.jpg',
                        backdropPath=f'/backdrop-{m["slug"]}.jpg', mediaInfo=dict(status=5, ratingKey=m["ratingKey"]),
                        genres=m["genres"], runtime=m["duration"] // 60000, tagline=m["tagline"], cast=m["cast"],
                        cert=m["contentRating"], slug=m["slug"]))
    for s in C.SHOWS:
        out.append(dict(id=tmdb_id(s["ratingKey"]), mediaType="tv", name=s["title"], firstAirDate=f'{s["year"]}-09-01',
                        voteAverage=s["rating"], overview=s["summary"], posterPath=f'/poster-{s["slug"]}.jpg',
                        backdropPath=f'/backdrop-{s["slug"]}.jpg', mediaInfo=dict(status=5, ratingKey=s["ratingKey"]),
                        genres=s["genres"], runtime=s["epMins"], tagline=s["tagline"], cast=s["cast"],
                        cert=s["contentRating"], slug=s["slug"], seasons=len(s["seasons"])))
    for x in C.SEERR_EXTRA:
        t = dict(id=x["id"], mediaType=x["mediaType"], voteAverage=x["vote"], overview=x["overview"],
                 posterPath=f'/poster-{x["slug"]}.jpg', backdropPath=f'/backdrop-{x["slug"]}.jpg',
                 mediaInfo=dict(status=x["status"]) if x["status"] > 1 else None, genres=x["genres"],
                 runtime=x["runtime"], tagline=x["tagline"], cast=x["cast"], cert=x["cert"], slug=x["slug"])
        if x["mediaType"] == "movie":
            t.update(title=x["title"], releaseDate=x["date"])
        else:
            t.update(name=x["title"], firstAirDate=x["date"], seasons=2)
        out.append(t)
    return out


SEERR = {t["id"]: t for t in seerr_titles()}
LISTS = {
    "trending": [9001, 7101, 9005, 9002, 7201, 7112, 9006, 7104, 7105, 9004, 7120, 7107],
    "movies": [7101, 9002, 7112, 7105, 7104, 9001, 7103, 7117, 9004, 7102, 7119, 7116],
    "tv": [7201, 9005, 7202, 7203],
    "movies/upcoming": [9003, 9006, 9001, 9002],
    "tv/upcoming": [9005, 7201],
}
REQUESTS = [  # id, tmdb id, request status (1 pending, 2 approved), requested by
    (31, 9001, 1, (12, "Carol")), (32, 9006, 1, (14, "Dev")), (33, 9002, 2, (1, "Alice")), (34, 9005, 2, (1, "Alice")),
]


def seerr_media(t):
    info = t.get("mediaInfo")
    if not info:
        return None
    m = dict(id=t["id"], tmdbId=t["id"], mediaType=t["mediaType"], status=info["status"])
    if info.get("ratingKey"):
        m["ratingKey"] = info["ratingKey"]
    return m


def seerr_list_item(t):
    keep = {k: v for k, v in t.items() if k in ("id", "mediaType", "title", "name", "releaseDate", "firstAirDate",
                                                   "voteAverage", "overview", "posterPath", "backdropPath")}
    keep["mediaInfo"] = seerr_media(t)
    return keep


def seerr_request(rid, tid, status, by):
    t = SEERR[tid]
    seasons = [dict(seasonNumber=1)] if t["mediaType"] == "tv" else []
    return dict(id=rid, status=status, type=t["mediaType"], createdAt="2026-11-2%dT18:00:00.000Z" % (rid % 10),
                media=seerr_media(t) or dict(tmdbId=tid, mediaType=t["mediaType"], status=2),
                requestedBy=dict(id=by[0], displayName=by[1]), seasons=seasons)


def seerr_details(t):
    d = dict(seerr_list_item(t))
    d["genres"] = [dict(id=i, name=g) for i, g in enumerate(t["genres"])]
    d["tagline"] = t["tagline"]
    if t["mediaType"] == "movie":
        d["runtime"] = t["runtime"]
        if t["cert"]:
            d["releases"] = {"results": [{"iso_3166_1": "US", "release_dates": [{"certification": t["cert"], "type": 3}]}]}
    else:
        d["episodeRunTime"] = [t["runtime"]]
        d["seasons"] = [dict(seasonNumber=n, name=f"Season {n}", episodeCount=6, airDate=f"202{4 + n}-09-12")
                        for n in range(1, t.get("seasons", 1) + 1)]
        if t["cert"]:
            d["contentRatings"] = {"results": [{"iso_3166_1": "US", "rating": t["cert"]}]}
        d["createdBy"] = [dict(id=950, name="Ines Calder")]
    d["credits"] = dict(cast=[dict(id=pid, name=C.PEOPLE[pid][0], character=role, profilePath=f"/{C.PEOPLE[pid][1]}.jpg", order=i)
                              for i, (pid, role) in enumerate(t["cast"])],
                        crew=[dict(id=950, name="Ines Calder", job="Director")])
    d["relatedVideos"] = [dict(site="YouTube", key="mockTrailer01", type="Trailer", name="Official Trailer")]
    if d["mediaInfo"]:
        reqs = [seerr_request(*r) for r in REQUESTS if r[1] == t["id"]]
        d["mediaInfo"] = dict(d["mediaInfo"], requests=[{k: v for k, v in r.items() if k != "media"} for r in reqs])
        if t["mediaType"] == "tv":
            d["mediaInfo"]["seasons"] = [dict(seasonNumber=n, status=5 if (t["mediaInfo"]["status"] == 5 or n == 1) else 1)
                                         for n in range(1, t.get("seasons", 1) + 1)]
    return d


def jresp(obj, code=200, headers=None):
    h = {"Content-Type": "application/json"}
    h.update(headers or {})
    return http.Response.make(code, json.dumps(obj), h)


def seerr(flow, path, q):
    if not path.startswith("/api/v1"):
        return jresp({"message": "not found"}, 404)
    p = path[len("/api/v1"):]
    if p == "/settings/public":
        return jresp(dict(hideAvailable=False, partialRequestsEnabled=True, enableSpecialEpisodes=False, applicationTitle="Seerr"))
    authed = flow.request.headers.get("X-Api-Key") == API_KEY or "connect.sid=mock" in flow.request.headers.get("Cookie", "")
    if p == "/auth/plex" and flow.request.method == "POST":
        # TEST ONLY: the mock's Plex token is a Seerr user; any other token is refused (403).
        body = flow.request.get_text() or ""
        if C.TOKEN in body:
            return jresp(dict(id=1, displayName="Alice", permissions=2), headers={"Set-Cookie": "connect.sid=mock; Path=/"})
        return jresp({"message": "Access denied."}, 403)
    if p == "/auth/local" and flow.request.method == "POST":
        return jresp(dict(id=1, displayName="Alice", permissions=2), headers={"Set-Cookie": "connect.sid=mock; Path=/"})
    if not authed:
        return jresp({"message": "Unauthorized"}, 401)
    if p == "/auth/me":
        return jresp(dict(id=1, displayName="Alice", email="alice@example.com", permissions=2, requestCount=4))
    if p.startswith("/user/") and p.endswith("/quota"):
        return jresp(dict(movie=dict(limit=10, used=2, remaining=8, days=7, restricted=False),
                          tv=dict(limit=5, used=1, remaining=4, days=7, restricted=False)))
    if p.startswith("/discover/"):
        name = p[len("/discover/"):]
        ids = LISTS.get(name, LISTS["trending"])
        page = int(q.get("page", "1"))
        return jresp(dict(page=page, totalPages=1, totalResults=len(ids),
                          results=[seerr_list_item(SEERR[i]) for i in ids] if page == 1 else []))
    if p == "/search":
        ql = q.get("query", "").lower()
        res = [seerr_list_item(t) for t in SEERR.values() if ql in (t.get("title") or t.get("name", "")).lower()]
        return jresp(dict(page=1, totalPages=1, totalResults=len(res), results=res))
    if p.startswith("/request"):
        if flow.request.method != "GET":
            return jresp(seerr_request(35, 9004, 1, (1, "Alice")), 201)
        filt = q.get("filter", "all")
        rows = [r for r in REQUESTS if filt != "pending" or r[2] == 1]
        if q.get("requestedBy"):
            rows = [r for r in rows if str(r[3][0]) == q["requestedBy"]] or rows[:2]
        return jresp(dict(pageInfo=dict(pages=1, page=1, results=len(rows)), results=[seerr_request(*r) for r in rows]))
    bits = p.strip("/").split("/")
    if len(bits) >= 2 and bits[0] in ("movie", "tv") and bits[1].isdigit():
        t = SEERR.get(int(bits[1]))
        if not t:
            return jresp({"message": "not found"}, 404)
        if len(bits) == 2:
            return jresp(seerr_details(t))
        if bits[2] in ("ratingscombined", "ratings"):
            r = t["voteAverage"] or 7.0
            rt = dict(title=t.get("title") or t.get("name"), criticsScore=int(r * 10 + 4), criticsRating="Certified Fresh",
                      audienceScore=int(r * 10 + 1), audienceRating="Upright", url="https://example.com/rt")
            return jresp(dict(rt=rt, imdb=dict(criticsScore=round(r - 0.4, 1), url="https://example.com/imdb"))
                         if bits[2] == "ratingscombined" else rt)
        if bits[2] == "season":
            n = int(bits[3])
            return jresp(dict(seasonNumber=n, episodes=[dict(episodeNumber=e, seasonNumber=n, name=f"Episode {e}",
                                                             airDate=f"202{4 + n}-09-{e + 10}", overview="")
                                                        for e in range(1, 7)]))
    return jresp({"message": "not found"}, 404)


# ----------------------------------------------------------------------------------------------------------------
# Tautulli
# ----------------------------------------------------------------------------------------------------------------
def tautulli(path, q):
    if q.get("apikey") != API_KEY:
        return jresp(dict(response=dict(result="error", message="Invalid apikey", data={})))
    cmd = q.get("cmd")
    if cmd == "get_server_info":
        data = dict(pms_identifier=C.MACHINE, pms_name=C.SERVER_NAME, pms_version="1.42.2", pms_platform="Linux")
    elif cmd == "get_activity":
        sessions = []
        for i, s in enumerate(C.STREAMS):
            if s.get("season"):
                sh = C.SHOW_BY_KEY[s["key"]]
                rk = episode_key(sh, s["season"], s["episode"])
                _, _, _, ep = EPISODES[rk]
                dur = sh["epMins"] * 60000
                extra = dict(media_type="episode", rating_key=rk, parent_rating_key=season_key(sh, s["season"]),
                             grandparent_rating_key=sh["ratingKey"], title=ep[0], grandparent_title=sh["title"],
                             parent_media_index=str(s["season"]), media_index=str(s["episode"]), year=sh["year"],
                             thumb=f"/library/metadata/{rk}/thumb/1", art=f"/library/metadata/{sh['ratingKey']}/art/1")
            else:
                m = C.MOVIE_BY_KEY[s["key"]]
                dur = m["duration"]
                extra = dict(media_type="movie", rating_key=m["ratingKey"], title=m["title"], year=m["year"],
                             thumb=f"/library/metadata/{m['ratingKey']}/thumb/1", art=f"/library/metadata/{m['ratingKey']}/art/1")
            sessions.append(dict(extra, session_key=str(40 + i), session_id=f"mock-session-{i}", user_id=2000 + i,
                                 user=s["user"].lower(), friendly_name=s["user"], machine_id=f"mock-client-{i}",
                                 state=s["state"], live=0, view_offset=str(int(dur * s["pct"])), duration=str(dur),
                                 player=s["player"], platform=s["platform"], transcode_decision=s["decision"],
                                 stream_video_full_resolution=s["res"], bandwidth=str(s["bw"])))
        data = dict(stream_count=str(len(sessions)), stream_count_direct_play=2, stream_count_direct_stream=0,
                    stream_count_transcode=1, total_bandwidth=sum(s["bw"] for s in C.STREAMS), sessions=sessions)
    elif cmd == "get_history":
        rows = []
        picks = ["103", "201103", "106", "202102", "109", "201102", "118", "203103"]
        for i, (rk, user) in enumerate(zip(picks, C.HISTORY_USERS)):
            if rk in EPISODES:
                sh, si, ei, ep = EPISODES[rk]
                r = dict(media_type="episode", rating_key=rk, grandparent_rating_key=sh["ratingKey"], title=ep[0],
                         grandparent_title=sh["title"], parent_media_index=si, media_index=ei, year=sh["year"],
                         thumb=f"/library/metadata/{rk}/thumb/1")
            else:
                m = C.MOVIE_BY_KEY[rk]
                r = dict(media_type="movie", rating_key=rk, title=m["title"], year=m["year"],
                         thumb=f"/library/metadata/{rk}/thumb/1")
            rows.append(dict(r, user_id=2000 + i, user=user.lower(), friendly_name=user, started=C.NOW - 3600 * (3 + i * 5),
                             percent_complete=100 if i % 3 else 64, watched_status=1 if i % 3 else 0.5))
        data = dict(recordsFiltered=len(rows), recordsTotal=len(rows), data=rows)
    elif cmd == "get_home_stats":
        movies = [dict(title=C.MOVIE_BY_KEY[k]["title"], rating_key=k, year=C.MOVIE_BY_KEY[k]["year"],
                       thumb=f"/library/metadata/{k}/thumb/1", total_plays=40 - i * 4, users_watched=6 - i // 2)
                  for i, k in enumerate(["103", "101", "107", "105", "112", "106"])]
        tv = [dict(title=s["title"], grandparent_rating_key=s["ratingKey"], rating_key=s["ratingKey"], year=s["year"],
                   grandparent_thumb=f"/library/metadata/{s['ratingKey']}/thumb/1", total_plays=60 - i * 15, users_watched=5 - i)
              for i, s in enumerate(C.SHOWS)]
        data = [dict(stat_id="top_movies", stat_title="Most Watched Movies", rows=movies),
                dict(stat_id="top_tv", stat_title="Most Watched TV Shows", rows=tv)]
    else:
        return jresp(dict(response=dict(result="error", message="Unknown command", data={})))
    return jresp(dict(response=dict(result="success", message=None, data=data)))


# ----------------------------------------------------------------------------------------------------------------
# routing
# ----------------------------------------------------------------------------------------------------------------
def request(flow: http.HTTPFlow):
    host = flow.request.pretty_host
    u = urllib.parse.urlparse(flow.request.path)
    q = dict(urllib.parse.parse_qsl(u.query))
    print("REQ", flow.request.method, host, u.path, flush=True)
    if host == "sync.example.com":
        # The watch-party WebSocket: the mock stack's web service (nginx -> sync), on the compose network.
        flow.request.host, flow.request.port = SYNC_UPSTREAM
        flow.request.scheme = "http"
        return
    if host == "plex.tv" or host.endswith(".plex.tv"):
        flow.response = plex_tv(u.path, q)
    elif host.endswith(".plex.direct") and PMS_UPSTREAM:
        up_host, _, up_port = PMS_UPSTREAM.rpartition(":")
        flow.request.scheme, flow.request.host, flow.request.port = "http", up_host, int(up_port)
        flow.request.query = [(k, v) for k, v in flow.request.query.items(multi=True) if k != "X-Plex-Token"]
        flow.request.headers.pop("X-Plex-Token", None)
        # PMS refuses (401) a loopback request whose Host isn't its own address (DNS rebinding guard).
        flow.request.headers["Host"] = "127.0.0.1:32400"
        return
    elif host.endswith(".plex.direct"):
        flow.response = pms(flow, u.path, q)
    elif host == "seerr.example.com":
        flow.response = seerr(flow, u.path, q)
    elif host == "tautulli.example.com":
        flow.response = tautulli(u.path, q)
    elif host == "image.tmdb.org":
        name = u.path.rsplit("/", 1)[-1].rsplit(".", 1)[0]
        bare = name.split("-", 1)[1] if name.startswith(("poster-", "backdrop-")) else name
        flow.response = jpeg(art(name, bare) if name.startswith("poster-") else art(name, "still-" + bare, "poster-" + bare, bare))
    # Anything else goes upstream untouched: the TV's proxy is device-wide while the shots are taken, so other apps
    # and Android's connectivity check keep working. HTTPS to other hosts isn't even decrypted (allow_hosts in
    # compose.shots.yaml).


def response(flow: http.HTTPFlow):
    """TEST ONLY: KLEX_MOCK_PMS_RESUME on replies from the real server (see PMS_UPSTREAM)."""
    if not (PMS_UPSTREAM and PMS_RESUME and flow.response and f"{flow.request.host}:{flow.request.port}" == PMS_UPSTREAM):
        return
    rk, _, ms = PMS_RESUME.partition(":")
    body = flow.response.get_text(strict=False) or ""
    tag = f'<Video ratingKey="{rk}" '
    if tag in body and "viewOffset" not in body.split(tag, 1)[1].split(">", 1)[0]:
        flow.response.set_text(body.replace(tag, f'{tag}viewOffset="{int(ms)}" '))
