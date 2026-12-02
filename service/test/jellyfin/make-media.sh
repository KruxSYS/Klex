#!/bin/sh
# TEST ONLY: generates the Jellyfin test library (no downloaded media). Runs inside the Jellyfin image,
# which ships jellyfin-ffmpeg, against the media volume mounted at /media. Idempotent: a finished
# library (marker file) is left alone.
set -eu
FF=/usr/lib/jellyfin-ffmpeg/ffmpeg
OUT=/media
MARK="$OUT/.klex-media-v3"
[ -f "$MARK" ] && { echo "media already generated"; exit 0; }

mkdir -p "$OUT/movies" "$OUT/shows"

# Local .nfo metadata (read by Jellyfin's NFO reader with every internet fetcher off): titles, years,
# plots, genres, ratings and cast, so Details has something to show. All names are made up.
movie_nfo() { # movie_nfo <file> <title> <year> <genre> <rating> <plot>
  cat > "$1" <<NFO
<?xml version="1.0" encoding="UTF-8"?>
<movie>
  <title>$2</title>
  <year>$3</year>
  <plot>$6</plot>
  <tagline>Generated for the Klex test rig</tagline>
  <genre>$4</genre>
  <genre>Test</genre>
  <rating>$5</rating>
  <criticrating>81</criticrating>
  <mpaa>PG</mpaa>
  <director>Dana Example</director>
  <actor><name>Sam Placeholder</name><role>Lead</role><type>Actor</type></actor>
  <actor><name>Alex Fixture</name><role>Support</role><type>Actor</type></actor>
</movie>
NFO
}

# Local artwork (poster.jpg / fanart.jpg beside the video, <name>-thumb.jpg for an episode), a test
# pattern hue-shifted by $3 so cards tell apart.
art() { # art <dir> <hue> [<episode-base>]
  if [ -n "${3:-}" ]; then
    $FF -hide_banner -loglevel error -y -f lavfi -i "testsrc2=size=640x360" -vf "hue=h=$2" -frames:v 1 "$3-thumb.jpg"
    return
  fi
  $FF -hide_banner -loglevel error -y -f lavfi -i "mandelbrot=size=400x600" -vf "hue=h=$2" -frames:v 1 "$1/poster.jpg"
  $FF -hide_banner -loglevel error -y -f lavfi -i "smptehdbars=size=1280x720" -vf "hue=h=$2" -frames:v 1 "$1/fanart.jpg"
}
HUE=0

srt() { # srt <file> <label>
  cat > "$1" <<SRT
1
00:00:01,000 --> 00:00:05,000
$2 – subtitle line one

2
00:00:06,000 --> 00:00:10,000
$2 – subtitle line two
SRT
}

# Two "real" movies: H.264/AAC in mp4 (direct plays everywhere) and HEVC/AC3 + embedded subrip in mkv.
d="$OUT/movies/Test Pattern One (2021)"; mkdir -p "$d"
$FF -hide_banner -loglevel error -y \
  -f lavfi -i "testsrc2=size=1280x720:rate=24" -f lavfi -i "sine=frequency=440:sample_rate=48000" \
  -t 90 -c:v libx264 -preset veryfast -pix_fmt yuv420p -c:a aac -ac 2 -b:a 128k \
  -metadata title="Test Pattern One" "$d/Test Pattern One (2021).mp4"
srt "$d/Test Pattern One (2021).en.srt" "Test Pattern One"
art "$d" 200
movie_nfo "$d/Test Pattern One (2021).nfo" "Test Pattern One" 2021 Documentary 7.4 \
  "Colour bars and a steady 440 Hz tone, ninety seconds of it."

d="$OUT/movies/Test Pattern Two (2022)"; mkdir -p "$d"
srt /tmp/embedded.srt "Embedded"
$FF -hide_banner -loglevel error -y \
  -f lavfi -i "smptehdbars=size=1920x1080:rate=24" -f lavfi -i "sine=frequency=330:sample_rate=48000" -i /tmp/embedded.srt \
  -t 90 -map 0:v -map 1:a -map 2:s -c:v libx265 -preset ultrafast -x265-params log-level=error -pix_fmt yuv420p \
  -c:a ac3 -ac 6 -b:a 384k -c:s srt -metadata:s:s:0 language=eng -metadata:s:a:0 language=eng \
  "$d/Test Pattern Two (2022).mkv"
art "$d" 300
movie_nfo "$d/Test Pattern Two (2022).nfo" "Test Pattern Two" 2022 "Science Fiction" 6.8 \
  "HEVC bars with AC3 5.1 sound and an embedded subtitle track."

# Many tiny movies across the alphabet, so the grid pages and the A–Z strip has letters to jump to.
for name in Alpha Bravo Charlie Delta Echo Foxtrot Golf Hotel India Juliett Kilo Lima Mike November \
            Oscar Papa Quebec Romeo Sierra Tango Uniform Victor Whiskey Xray Yankee Zulu; do
  for n in 1 2; do
    t="$name Signal $n"
    [ "$name" = "Mike" ] && [ "$n" = 2 ] && t="The Mike Signal"   # sorts under M (SortName drops "The")
    d="$OUT/movies/$t (2020)"; mkdir -p "$d"
    $FF -hide_banner -loglevel error -y \
      -f lavfi -i "testsrc=size=320x180:rate=24" -f lavfi -i "sine=frequency=220:sample_rate=48000" \
      -t 4 -c:v libx264 -preset ultrafast -pix_fmt yuv420p -c:a aac -ac 2 -b:a 64k "$d/$t (2020).mp4"
    movie_nfo "$d/$t (2020).nfo" "$t" 2020 Drama 5.5 "A short test signal."
    HUE=$(( (HUE + 13) % 360 )); art "$d" "$HUE"
  done
done

# A two-season show with .srt sidecars.
mkdir -p "$OUT/shows/Test Show (2024)"
art "$OUT/shows/Test Show (2024)" 120
cat > "$OUT/shows/Test Show (2024)/tvshow.nfo" <<NFO
<?xml version="1.0" encoding="UTF-8"?>
<tvshow>
  <title>Test Show</title>
  <year>2024</year>
  <plot>Two seasons of generated test patterns, each episode with an English subtitle file.</plot>
  <genre>Comedy</genre>
  <rating>8.1</rating>
  <mpaa>TV-PG</mpaa>
  <actor><name>Robin Sample</name><role>Host</role><type>Actor</type></actor>
</tvshow>
NFO
for s in 1 2; do
  sd="$OUT/shows/Test Show (2024)/Season 0$s"; mkdir -p "$sd"
  for e in 1 2 3; do
    f="$sd/Test Show S0${s}E0${e}"
    $FF -hide_banner -loglevel error -y \
      -f lavfi -i "testsrc2=size=1280x720:rate=24" -f lavfi -i "sine=frequency=$((300 + s * 100 + e * 10)):sample_rate=48000" \
      -t 60 -c:v libx264 -preset veryfast -pix_fmt yuv420p -c:a aac -ac 2 -b:a 128k \
      -metadata title="Episode $e" "$f.mkv"
    srt "$f.en.srt" "S0${s}E0${e}"
    art "$sd" $((s * 90 + e * 20)) "$f"
    cat > "$f.nfo" <<NFO
<?xml version="1.0" encoding="UTF-8"?>
<episodedetails>
  <title>Episode $e</title>
  <season>$s</season>
  <episode>$e</episode>
  <plot>Season $s, episode $e of the test show.</plot>
</episodedetails>
NFO
  done
done

touch "$MARK"
echo "media generated"
