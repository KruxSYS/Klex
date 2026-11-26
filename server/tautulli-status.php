<?php
/**
 * Klex (KruxSYS) — optional Tautulli status proxy (see server/README.md).
 *
 * The app never sees the Tautulli API key: it calls this script, which asks Tautulli and returns only
 * what the status screen needs, as JSON.
 *
 *   GET tautulli-status.php                      activity + history + stats + users
 *   GET tautulli-status.php?sections=activity    only what's playing now (cheap; for polling)
 *   GET tautulli-status.php?sections=activity,history,stats,users
 *
 * Access: by default the caller must send its Plex token (header X-Plex-Token, or ?X-Plex-Token=). The
 * token is checked with plex.tv and the Plex account must be one of this server's Tautulli users, so
 * only people who use the server can see who is watching what. The check is cached for a few minutes.
 *
 * Requires PHP 7.4+ with the curl extension.
 */

// ============================== CONFIGURE ==============================

// Tautulli base URL, as you'd open it in a browser (no trailing slash), e.g. "http://127.0.0.1:8181".
const TAUTULLI_URL = 'https://TAUTULLI_URL_HERE';

// Tautulli > Settings > Web Interface > API key.
const TAUTULLI_API_KEY = 'TAUTULLI_API_KEY_HERE';

// Require a valid Plex token from a user of this server (recommended). false = anyone with the URL.
const REQUIRE_PLEX_USER = true;

// How many recent plays to include, and the window (days) for the top lists.
const HISTORY_LENGTH = 25;
const STATS_DAYS = 30;
const STATS_COUNT = 5;

// Seconds to cache replies (several TVs polling at once hit Tautulli once).
const ACTIVITY_CACHE_SEC = 2;
const STATS_CACHE_SEC = 300;
const AUTH_CACHE_SEC = 600;

// Allow a browser page on another origin to read this (e.g. the web player). '' = don't send CORS headers.
const CORS_ORIGIN = '';

// ========================================================================

header('Content-Type: application/json; charset=utf-8');
header('Cache-Control: no-store');
if (CORS_ORIGIN !== '') {
    header('Access-Control-Allow-Origin: ' . CORS_ORIGIN);
    header('Access-Control-Allow-Headers: X-Plex-Token');
    if (($_SERVER['REQUEST_METHOD'] ?? '') === 'OPTIONS') exit;
}

function fail(int $code, string $message): void
{
    http_response_code($code);
    echo json_encode(['ok' => false, 'error' => $message], JSON_UNESCAPED_SLASHES);
    exit;
}

if (strpos(TAUTULLI_URL, '_HERE') !== false || strpos(TAUTULLI_API_KEY, '_HERE') !== false) {
    fail(500, 'Script not configured: set TAUTULLI_URL and TAUTULLI_API_KEY');
}
if (!function_exists('curl_init')) fail(500, 'PHP curl extension missing');

$cacheDir = sys_get_temp_dir() . '/plexsync-tautulli-' . substr(sha1(TAUTULLI_URL . TAUTULLI_API_KEY), 0, 12);
if (!is_dir($cacheDir)) @mkdir($cacheDir, 0700, true);

function cache_get(string $key, int $maxAge)
{
    global $cacheDir;
    $f = "$cacheDir/" . sha1($key) . '.json';
    if (!is_file($f) || time() - filemtime($f) > $maxAge) return null;
    $v = json_decode((string)@file_get_contents($f), true);
    return is_array($v) ? $v : null;
}

function cache_put(string $key, array $value): void
{
    global $cacheDir;
    $f = "$cacheDir/" . sha1($key) . '.json';
    $tmp = $f . '.' . getmypid();
    if (@file_put_contents($tmp, json_encode($value)) !== false) @rename($tmp, $f);
}

/**
 * Several Tautulli commands in parallel: ['name' => ['cmd' => ..., params...]] => ['name' => data|null].
 */
function tautulli_many(array $calls): array
{
    $mh = curl_multi_init();
    $handles = [];
    foreach ($calls as $name => $params) {
        $url = rtrim(TAUTULLI_URL, '/') . '/api/v2?' . http_build_query(['apikey' => TAUTULLI_API_KEY] + $params);
        $ch = curl_init($url);
        curl_setopt_array($ch, [
            CURLOPT_RETURNTRANSFER => true,
            CURLOPT_CONNECTTIMEOUT => 4,
            CURLOPT_TIMEOUT => 10,
            CURLOPT_HTTPHEADER => ['Accept: application/json'],
        ]);
        curl_multi_add_handle($mh, $ch);
        $handles[$name] = $ch;
    }
    do {
        $status = curl_multi_exec($mh, $running);
        if ($running) curl_multi_select($mh, 1.0);
    } while ($running && $status === CURLM_OK);

    $out = [];
    foreach ($handles as $name => $ch) {
        $body = curl_multi_getcontent($ch);
        $code = curl_getinfo($ch, CURLINFO_HTTP_CODE);
        curl_multi_remove_handle($mh, $ch);
        curl_close($ch);
        $json = $code === 200 ? json_decode((string)$body, true) : null;
        $ok = is_array($json) && (($json['response']['result'] ?? '') === 'success');
        $out[$name] = $ok ? ($json['response']['data'] ?? null) : null;
    }
    curl_multi_close($mh);
    return $out;
}

function int_or_null($v): ?int
{
    return ($v === null || $v === '') ? null : (int)$v;
}

function str_or_null($v): ?string
{
    return ($v === null || $v === '') ? null : (string)$v;
}

// ----------------------------------------------------------------------
// Access check: a Plex token belonging to one of this server's users.
// ----------------------------------------------------------------------

/** Tautulli's user list, cached; each user's username / email / id, lower-cased for matching. */
function server_users(): array
{
    $cached = cache_get('users', STATS_CACHE_SEC);
    if ($cached !== null) return $cached;
    $data = tautulli_many(['users' => ['cmd' => 'get_users']])['users'];
    if (!is_array($data)) fail(502, 'Tautulli did not answer (get_users)');
    $users = [];
    foreach ($data as $u) {
        $users[] = [
            'user_id' => int_or_null($u['user_id'] ?? null),
            'username' => strtolower((string)($u['username'] ?? '')),
            'email' => strtolower((string)($u['email'] ?? '')),
            'friendly_name' => str_or_null($u['friendly_name'] ?? null),
            'thumb' => str_or_null($u['user_thumb'] ?? ($u['thumb'] ?? null)),
            'is_active' => !empty($u['is_active']),
        ];
    }
    cache_put('users', $users);
    return $users;
}

/** The caller's Plex account (id, username), or a 401/403. */
function require_plex_user(): array
{
    $token = $_SERVER['HTTP_X_PLEX_TOKEN'] ?? ($_GET['X-Plex-Token'] ?? '');
    if (!is_string($token) || $token === '') fail(401, 'Missing X-Plex-Token');

    $key = 'auth:' . $token;
    $cached = cache_get($key, AUTH_CACHE_SEC);
    if ($cached !== null) {
        if (empty($cached['allowed'])) fail(403, 'This Plex account is not a user of this server');
        return $cached;
    }

    $ch = curl_init('https://plex.tv/api/v2/user');
    curl_setopt_array($ch, [
        CURLOPT_RETURNTRANSFER => true,
        CURLOPT_CONNECTTIMEOUT => 4,
        CURLOPT_TIMEOUT => 8,
        CURLOPT_HTTPHEADER => [
            'Accept: application/json',
            'X-Plex-Token: ' . $token,
            'X-Plex-Client-Identifier: plexsync-tautulli-proxy',
            'X-Plex-Product: Klex',
        ],
    ]);
    $body = curl_exec($ch);
    $code = curl_getinfo($ch, CURLINFO_HTTP_CODE);
    curl_close($ch);
    if ($code === 401) fail(401, 'Plex token not valid');
    $me = json_decode((string)$body, true);
    if ($code !== 200 || !is_array($me)) fail(502, 'plex.tv did not answer');

    $id = (int)($me['id'] ?? 0);
    $username = strtolower((string)($me['username'] ?? ''));
    $email = strtolower((string)($me['email'] ?? ''));
    $allowed = false;
    foreach (server_users() as $u) {
        if (($id && $u['user_id'] === $id) || ($username !== '' && $u['username'] === $username) || ($email !== '' && $u['email'] === $email)) {
            $allowed = true;
            break;
        }
    }
    $result = ['allowed' => $allowed, 'id' => $id, 'username' => $me['username'] ?? null, 'title' => $me['title'] ?? null];
    cache_put($key, $result);
    if (!$allowed) fail(403, 'This Plex account is not a user of this server');
    return $result;
}

$caller = REQUIRE_PLEX_USER ? require_plex_user() : null;

// ----------------------------------------------------------------------
// What to return
// ----------------------------------------------------------------------

$all = ['activity', 'history', 'stats', 'users'];
$sections = isset($_GET['sections'])
    ? array_values(array_intersect($all, array_map('trim', explode(',', (string)$_GET['sections']))))
    : $all;
if (!$sections) fail(400, 'Unknown sections; use ' . implode(',', $all));

$out = [
    'ok' => true,
    // Wall clock (ms) when this was built: a playing session's position is view_offset_ms + (now - this).
    'server_time_ms' => (int)round(microtime(true) * 1000),
    'caller' => $caller ? ['id' => $caller['id'], 'username' => $caller['username'], 'title' => $caller['title']] : null,
];

// The Plex server Tautulli watches: the app matches machine_identifier to its own server list.
$server = cache_get('server', STATS_CACHE_SEC);
$want = [];
if ($server === null) {
    $want['identity'] = ['cmd' => 'get_server_identity'];
    $want['name'] = ['cmd' => 'get_server_friendly_name'];
}
$activity = in_array('activity', $sections, true) ? cache_get('activity', ACTIVITY_CACHE_SEC) : null;
if (in_array('activity', $sections, true) && $activity === null) $want['activity'] = ['cmd' => 'get_activity'];
$history = in_array('history', $sections, true) ? cache_get('history', STATS_CACHE_SEC) : null;
if (in_array('history', $sections, true) && $history === null) {
    $want['history'] = ['cmd' => 'get_history', 'length' => HISTORY_LENGTH, 'order_column' => 'date', 'order_dir' => 'desc'];
}
$stats = in_array('stats', $sections, true) ? cache_get('stats', STATS_CACHE_SEC) : null;
if (in_array('stats', $sections, true) && $stats === null) {
    $want['stats'] = ['cmd' => 'get_home_stats', 'time_range' => STATS_DAYS, 'stats_count' => STATS_COUNT];
}

$got = $want ? tautulli_many($want) : [];

if ($server === null) {
    $identity = $got['identity'] ?? null;
    $server = [
        'machine_identifier' => str_or_null($identity['machine_identifier'] ?? null),
        'version' => str_or_null($identity['version'] ?? null),
        'name' => is_string($got['name'] ?? null) ? $got['name'] : null,
    ];
    if ($server['machine_identifier'] !== null) cache_put('server', $server);
}
$out['server'] = $server;

// ---- Now playing ----
if (in_array('activity', $sections, true)) {
    if ($activity === null) {
        $a = $got['activity'] ?? null;
        if (!is_array($a)) fail(502, 'Tautulli did not answer (get_activity)');
        $sessions = [];
        foreach (($a['sessions'] ?? []) as $s) {
            $sessions[] = [
                'session_id' => str_or_null($s['session_id'] ?? ($s['session_key'] ?? null)),
                'user_id' => int_or_null($s['user_id'] ?? null),
                'user' => str_or_null($s['friendly_name'] ?? ($s['user'] ?? null)),
                'username' => str_or_null($s['username'] ?? ($s['user'] ?? null)),
                'user_thumb' => str_or_null($s['user_thumb'] ?? null),
                // The playing device's Plex client id (the app spots its own stream by it).
                'machine_id' => str_or_null($s['machine_id'] ?? null),
                'state' => str_or_null($s['state'] ?? null),            // playing / paused / buffering
                // What's playing: rating_key is the item on this server (join / "sync to" plays it).
                'media_type' => str_or_null($s['media_type'] ?? null),  // movie / episode / track / clip
                'rating_key' => str_or_null($s['rating_key'] ?? null),
                'parent_rating_key' => str_or_null($s['parent_rating_key'] ?? null),
                'grandparent_rating_key' => str_or_null($s['grandparent_rating_key'] ?? null),
                'title' => str_or_null($s['title'] ?? null),
                'full_title' => str_or_null($s['full_title'] ?? null),
                'grandparent_title' => str_or_null($s['grandparent_title'] ?? null),
                'parent_title' => str_or_null($s['parent_title'] ?? null),
                'season' => int_or_null($s['parent_media_index'] ?? null),
                'episode' => int_or_null($s['media_index'] ?? null),
                'year' => int_or_null($s['year'] ?? null),
                'thumb' => str_or_null($s['thumb'] ?? null),
                'grandparent_thumb' => str_or_null($s['grandparent_thumb'] ?? null),
                'art' => str_or_null($s['art'] ?? null),
                'live' => !empty($s['live']),
                // Where they are (ms) as of server_time_ms.
                'view_offset_ms' => int_or_null($s['view_offset'] ?? null),
                'duration_ms' => int_or_null($s['duration'] ?? ($s['stream_duration'] ?? null)),
                'progress_percent' => int_or_null($s['progress_percent'] ?? null),
                // How they're watching.
                'player' => str_or_null($s['player'] ?? null),
                'product' => str_or_null($s['product'] ?? null),
                'platform' => str_or_null($s['platform'] ?? null),
                'local' => isset($s['local']) ? (bool)(int)$s['local'] : null,
                'transcode_decision' => str_or_null($s['transcode_decision'] ?? null), // direct play / copy / transcode
                'video_decision' => str_or_null($s['video_decision'] ?? null),
                'audio_decision' => str_or_null($s['audio_decision'] ?? null),
                'quality_profile' => str_or_null($s['quality_profile'] ?? null),
                'stream_video_resolution' => str_or_null($s['stream_video_full_resolution'] ?? ($s['stream_video_resolution'] ?? null)),
                'bandwidth_kbps' => int_or_null($s['bandwidth'] ?? null),
            ];
        }
        $activity = [
            'fetched_at_ms' => (int)round(microtime(true) * 1000),
            'stream_count' => (int)($a['stream_count'] ?? count($sessions)),
            'direct_play' => (int)($a['stream_count_direct_play'] ?? 0),
            'direct_stream' => (int)($a['stream_count_direct_stream'] ?? 0),
            'transcode' => (int)($a['stream_count_transcode'] ?? 0),
            'total_bandwidth_kbps' => (int)($a['total_bandwidth'] ?? 0),
            'lan_bandwidth_kbps' => (int)($a['lan_bandwidth'] ?? 0),
            'wan_bandwidth_kbps' => (int)($a['wan_bandwidth'] ?? 0),
            'sessions' => $sessions,
        ];
        cache_put('activity', $activity);
    }
    $out['activity'] = $activity;
}

// ---- Recently watched ----
if (in_array('history', $sections, true)) {
    if ($history === null) {
        $h = $got['history'] ?? null;
        $rows = [];
        foreach ((is_array($h) ? ($h['data'] ?? []) : []) as $r) {
            $rows[] = [
                'user_id' => int_or_null($r['user_id'] ?? null),
                'user' => str_or_null($r['friendly_name'] ?? ($r['user'] ?? null)),
                'media_type' => str_or_null($r['media_type'] ?? null),
                'rating_key' => str_or_null($r['rating_key'] ?? null),
                'grandparent_rating_key' => str_or_null($r['grandparent_rating_key'] ?? null),
                'title' => str_or_null($r['title'] ?? null),
                'full_title' => str_or_null($r['full_title'] ?? null),
                'grandparent_title' => str_or_null($r['grandparent_title'] ?? null),
                'season' => int_or_null($r['parent_media_index'] ?? null),
                'episode' => int_or_null($r['media_index'] ?? null),
                'year' => int_or_null($r['year'] ?? null),
                'thumb' => str_or_null($r['thumb'] ?? null),
                'started' => int_or_null($r['started'] ?? ($r['date'] ?? null)), // unix seconds
                'stopped' => int_or_null($r['stopped'] ?? null),
                'play_duration_sec' => int_or_null($r['play_duration'] ?? ($r['duration'] ?? null)),
                'percent_complete' => int_or_null($r['percent_complete'] ?? null),
                'watched' => isset($r['watched_status']) ? ((float)$r['watched_status'] >= 1) : null,
                'player' => str_or_null($r['player'] ?? null),
                'platform' => str_or_null($r['platform'] ?? null),
            ];
        }
        $history = ['rows' => $rows];
        if (is_array($h)) cache_put('history', $history);
    }
    $out['history'] = $history['rows'];
}

// ---- Top lists (most watched, most active users, ...) ----
if (in_array('stats', $sections, true)) {
    if ($stats === null) {
        $st = $got['stats'] ?? null;
        $lists = [];
        foreach ((is_array($st) ? $st : []) as $block) {
            $rows = [];
            $statId = (string)($block['stat_id'] ?? '');
            foreach (($block['rows'] ?? []) as $r) {
                // Each list names its rows differently: libraries and platforms aren't titles.
                if ($statId === 'top_libraries') $name = $r['section_name'] ?? null;
                elseif ($statId === 'top_platforms') $name = $r['platform_name'] ?? ($r['platform'] ?? null);
                elseif ($statId === 'top_users') $name = $r['friendly_name'] ?? ($r['user'] ?? null);
                else $name = $r['title'] ?? null;
                $rows[] = array_filter([
                    'title' => str_or_null($name),
                    // top_users / top_libraries / top_platforms: what was played there last.
                    'last_played' => in_array($statId, ['top_libraries', 'top_platforms', 'top_users'], true) ? str_or_null($r['last_play_title'] ?? ($r['title'] ?? null)) : null,
                    'section_type' => str_or_null($r['section_type'] ?? null),
                    'rating_key' => str_or_null($r['rating_key'] ?? null),
                    'grandparent_rating_key' => str_or_null($r['grandparent_rating_key'] ?? null),
                    'media_type' => str_or_null($r['media_type'] ?? null),
                    'year' => int_or_null($r['year'] ?? null),
                    'thumb' => str_or_null($r['thumb'] ?? ($r['grandparent_thumb'] ?? null)),
                    'user' => str_or_null($r['friendly_name'] ?? null),
                    'user_id' => int_or_null($r['user_id'] ?? null),
                    'user_thumb' => str_or_null($r['user_thumb'] ?? null),
                    'total_plays' => int_or_null($r['total_plays'] ?? null),
                    'total_duration_sec' => int_or_null($r['total_duration'] ?? null),
                    'users_watched' => int_or_null($r['users_watched'] ?? null),
                    'last_play' => int_or_null($r['last_play'] ?? null),
                    'count' => int_or_null($r['count'] ?? null),  // most_concurrent
                    'started' => int_or_null($r['started'] ?? null),
                ], function ($v) { return $v !== null; });
            }
            $lists[] = [
                'id' => str_or_null($block['stat_id'] ?? null),          // top_movies, top_tv, top_users, ...
                'title' => str_or_null($block['stat_title'] ?? null),
                'type' => str_or_null($block['stat_type'] ?? null),      // total_plays / total_duration
                'rows' => $rows,
            ];
        }
        $stats = ['days' => STATS_DAYS, 'lists' => $lists];
        if (is_array($st)) cache_put('stats', $stats);
    }
    $out['stats'] = $stats;
}

// ---- The server's users (for "sync to" pickers and avatars); no emails ----
if (in_array('users', $sections, true)) {
    $out['users'] = array_values(array_map(function ($u) {
        return ['user_id' => $u['user_id'], 'name' => $u['friendly_name'], 'thumb' => $u['thumb']];
    }, array_filter(server_users(), function ($u) { return $u['is_active'] && $u['user_id']; })));  // 0 is Tautulli's "Local"
}

echo json_encode($out, JSON_UNESCAPED_SLASHES | JSON_UNESCAPED_UNICODE);
