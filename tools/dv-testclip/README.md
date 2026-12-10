# Dolby Vision / TrueHD test clips (TEST ONLY)

`make-clips.py` makes short synthetic clips (an ffmpeg test pattern, no real footage) for checking how Klex plays
Dolby Vision Profile 7 and how Plex/Jellyfin handle TrueHD:

```
python3 -I tools/dv-testclip/make-clips.py ../analysis/dv-clips     # outside src/: the clips are not committed
```

| File | What it is |
|---|---|
| `hdr10.mp4` | HEVC Main 10, PQ / BT.2020, 720p, 20 s + AAC |
| `dv7.mp4`, `dv7.mkv` | the same with a DV configuration record: Profile 7, BL compatibility 6 (HDR10), EL + RPU flags |
| `dv8.mp4`, `dv8.mkv` | Profile 8.1, the control (Media3 already plays it on the HEVC decoder) |
| `truehd.mkv` | HEVC Main 10 SDR 1080p + TrueHD 5.1(side) |
| `dv7-truehd.mkv` | the DV7 video + the TrueHD track |

ffmpeg 6.1 can't write a DV record, so the script inserts `dvcC`/`dvvC` into the MP4's `hvc1` sample entry (moov
after mdat, so no sample moves). ffmpeg then carries it into MKV (`BlockAdditionMapping`). `ffprobe -show_streams`
shows the record as `DOVI configuration record` side data.

**What these clips can't do:** the video has no RPU or enhancement-layer NAL units. They exercise the *signalling*:
what Plex/Jellyfin report, Media3's extractors, Klex's decoder choice (`DolbyVision.p7Path`, the renderer hook in
`PlaybackController`). A real DV decoder would have no metadata to apply, so real P7 remuxes still need a hand test.

The screenshot rig serves them as test titles: copy them into `tools/screenshots/media/` and start the rig with
`KLEX_MOCK_AV_TESTS=1` (`tools/screenshots/catalog.py` › `AV_TESTS`).
