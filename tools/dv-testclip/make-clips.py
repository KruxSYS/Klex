#!/usr/bin/env python3
"""TEST ONLY: short synthetic clips for Klex's Dolby Vision Profile 7 / TrueHD checks. Nothing here is real footage.

    python3 -I tools/dv-testclip/make-clips.py <out-dir>

Writes (720p, 20 s, an ffmpeg test pattern):
  hdr10.mp4         HEVC Main 10 PQ / BT.2020 + AAC: the base every DV clip is made from
  dv7.mp4, dv7.mkv  the same video with a Dolby Vision configuration record saying Profile 7 (dual layer,
                    BL compatibility id 6 = HDR10, EL + RPU flags set)
  dv8.mp4, dv8.mkv  the same with Profile 8.1 (single layer, HDR10 compatible): the control, which Media3 already
                    plays on the HEVC decoder
  truehd.mkv        HEVC Main 10 SDR 1080p + TrueHD 5.1(side) (ffmpeg's experimental encoder; Atmos can't be made)
  dv7-truehd.mkv    dv7 video + the TrueHD track
  h264-truehd.mkv   H.264 8-bit 720p, 120 s with a running counter (testsrc) + TrueHD 5.1: a stream any emulator
                    decodes, for playing Plex's TrueHD (DASH) stream, seeking and resuming

The DV record is inserted by hand: ffmpeg 6.1 can't make one, but it carries one from MP4 (dvcC/dvvC in the sample
entry) to MKV (BlockAdditionMapping) when remuxing. The video has no RPU or enhancement-layer NAL units, so a real
Dolby Vision decoder would have no metadata to work with: these clips test the *signalling* path (Plex/Jellyfin
probing, Media3's extractors and decoder choice), not DV picture processing.
"""
import os
import struct
import subprocess
import sys

DUR = "20"


def run(*args):
    subprocess.run(["ffmpeg", "-hide_banner", "-loglevel", "error", "-y", *args], check=True)


def boxes(buf, start, end):
    """(type, offset, size, header) for each box in buf[start:end]."""
    out = []
    pos = start
    while pos + 8 <= end:
        size, kind = struct.unpack(">I4s", buf[pos:pos + 8])
        header = 8
        if size == 1:
            size = struct.unpack(">Q", buf[pos + 8:pos + 16])[0]
            header = 16
        elif size == 0:
            size = end - pos
        out.append((kind.decode("latin-1"), pos, size, header))
        pos += size
    return out


def dv_record(profile, level, compat, el):
    """The 24-byte DOVIDecoderConfigurationRecord."""
    bits = (profile << 9) | (level << 3) | (1 << 2) | ((1 if el else 0) << 1) | 1  # rpu, el, bl present
    return struct.pack(">BBHB", 1, 0, bits, compat << 4) + bytes(19)


def add_dv_config(src, dst, profile, level=6, compat=6, el=False):
    """Copy src (an MP4 whose moov comes after mdat) to dst with a dvcC/dvvC box in the video sample entry."""
    buf = bytearray(open(src, "rb").read())
    top = boxes(buf, 0, len(buf))
    kinds = [b[0] for b in top]
    if kinds.index("moov") < kinds.index("mdat"):
        sys.exit("moov must follow mdat (no +faststart): inserting a box would move the samples")
    moov = next(b for b in top if b[0] == "moov")
    chain = [moov]
    for trak in [b for b in boxes(buf, moov[1] + 8, moov[1] + moov[2]) if b[0] == "trak"]:
        mdia = next(b for b in boxes(buf, trak[1] + 8, trak[1] + trak[2]) if b[0] == "mdia")
        hdlr = next(b for b in boxes(buf, mdia[1] + 8, mdia[1] + mdia[2]) if b[0] == "hdlr")
        if buf[hdlr[1] + 16:hdlr[1] + 20] != b"vide":
            continue
        minf = next(b for b in boxes(buf, mdia[1] + 8, mdia[1] + mdia[2]) if b[0] == "minf")
        stbl = next(b for b in boxes(buf, minf[1] + 8, minf[1] + minf[2]) if b[0] == "stbl")
        stsd = next(b for b in boxes(buf, stbl[1] + 8, stbl[1] + stbl[2]) if b[0] == "stsd")
        entry = boxes(buf, stsd[1] + 16, stsd[1] + stsd[2])[0]
        if entry[0] not in ("hvc1", "hev1"):
            sys.exit(f"video sample entry is {entry[0]}, expected hvc1/hev1")
        chain += [trak, mdia, minf, stbl, stsd, entry]
        break
    else:
        sys.exit("no video track")
    kind = b"dvcC" if profile <= 7 else b"dvvC"
    box = struct.pack(">I4s", 32, kind) + dv_record(profile, level, compat, el)
    entry = chain[-1]
    insert_at = entry[1] + entry[2]
    for name, off, size, header in chain:
        if header != 8:
            sys.exit(f"{name} uses a 64-bit size")
        struct.pack_into(">I", buf, off, size + len(box))
    buf[insert_at:insert_at] = box
    open(dst, "wb").write(buf)


def main():
    if len(sys.argv) != 2:
        sys.exit(__doc__)
    out = sys.argv[1]
    os.makedirs(out, exist_ok=True)
    p = lambda name: os.path.join(out, name)
    x265 = ("colorprim=bt2020:transfer=smpte2084:colormatrix=bt2020nc:hdr10=1:hdr10-opt=1:repeat-headers=1:"
            "master-display=G(13250,34500)B(7500,3000)R(34000,16000)WP(15635,16450)L(10000000,1):max-cll=1000,400:"
            "keyint=48:log-level=error")
    run("-f", "lavfi", "-i", "testsrc2=size=1280x720:rate=24", "-f", "lavfi", "-i", "sine=frequency=440:sample_rate=48000",
        "-t", DUR, "-c:v", "libx265", "-preset", "fast", "-crf", "26", "-pix_fmt", "yuv420p10le", "-profile:v", "main10",
        "-x265-params", x265, "-tag:v", "hvc1", "-color_primaries", "bt2020", "-color_trc", "smpte2084", "-colorspace", "bt2020nc",
        "-c:a", "aac", "-b:a", "128k", p("hdr10.mp4"))
    add_dv_config(p("hdr10.mp4"), p("dv7.mp4"), profile=7, compat=6, el=True)
    add_dv_config(p("hdr10.mp4"), p("dv8.mp4"), profile=8, compat=1)
    for n in ("dv7", "dv8"):
        run("-i", p(n + ".mp4"), "-map", "0", "-c", "copy", p(n + ".mkv"))
    run("-f", "lavfi", "-i", "testsrc2=size=1920x1080:rate=24", "-f", "lavfi", "-i", "sine=frequency=330:sample_rate=48000",
        "-t", DUR, "-c:v", "libx265", "-preset", "fast", "-crf", "28", "-pix_fmt", "yuv420p10le", "-profile:v", "main10",
        "-x265-params", "keyint=48:log-level=error",
        "-filter:a", "pan=5.1(side)|FL=c0|FR=c0|FC=c0|LFE=c0|SL=c0|SR=c0", "-c:a", "truehd", "-strict", "-2", p("truehd.mkv"))
    run("-i", p("dv7.mp4"), "-i", p("truehd.mkv"), "-map", "0:v", "-map", "1:a", "-c", "copy", "-strict", "-2", p("dv7-truehd.mkv"))
    run("-f", "lavfi", "-i", "testsrc=size=1280x720:rate=24", "-f", "lavfi", "-i", "sine=frequency=550:sample_rate=48000",
        "-t", "120", "-c:v", "libx264", "-preset", "veryfast", "-crf", "28", "-pix_fmt", "yuv420p", "-g", "48",
        "-filter:a", "pan=5.1(side)|FL=c0|FR=c0|FC=c0|LFE=c0|SL=c0|SR=c0", "-c:a", "truehd", "-strict", "-2", p("h264-truehd.mkv"))
    for n in sorted(os.listdir(out)):
        print(f"{os.path.getsize(p(n)):>10}  {n}")


if __name__ == "__main__":
    main()
