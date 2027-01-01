#!/usr/bin/env python3
"""
TEST / DOCS ONLY: turn the raw captures in out/raw/ into the published screenshots.

  python3 -I tools/screenshots/finish.py            # docs/screenshots/*.png and service/web/site/img/*.webp
  python3 -I tools/screenshots/finish.py player     # only these

* BLUR: boxes (x, y, w, h on the 1920x1080 capture) blurred beyond reading: QR codes, one-time codes, addresses.
* README: raw name -> docs/screenshots/<name>.png (pngquant, then optipng when they're installed).
* SITE: raw name -> service/web/site/img/<name>.webp, 960x540 (the hero and the gallery).
* FROM_DOCS: site images made from published screenshots that don't come from this rig: the web player's
  (service/test/readme-shots.mjs) without the page header, and the Windows app's (1280x720 captures of the
  Linux build against this rig's mock library, plus the Jellyfin and Emby rigs).
"""
import os
import shutil
import subprocess
import sys
from concurrent.futures import ThreadPoolExecutor

from PIL import Image, ImageFilter

HERE = os.path.dirname(os.path.abspath(__file__))
SRC = os.path.abspath(os.path.join(HERE, "../.."))
RAW = os.path.join(HERE, "out", "raw")
DOCS = os.path.join(SRC, "docs", "screenshots")
SITE = os.path.join(SRC, "service", "web", "site", "img")

# Filled in from the actual captures (see README.md, "Blurring").
BLUR = {
    # QR code, its address and the one-time code (1920x1080 capture)
    "link-phone-qr": [(1256, 146, 456, 456), (1180, 612, 560, 58), (1260, 680, 440, 100)],
}

README = [
    "home", "library", "library-grid", "details-movie", "details-rows", "details-show", "details-episodes", "player",
    "player-settings", "sync-rooms", "sync-room", "search", "discover", "seerr-title", "activity", "link-seerr",
    "link-phone-qr", "settings-connected", "downloads", "phone-home", "phone-details", "phone-link-seerr",
]
SITE_SET = ["home", "seerr-title", "library-grid", "details-movie", "details-show", "player", "sync-room", "discover", "activity", "downloads"]
# name in docs/screenshots -> the 16:9 part of it to show (x0, y0, x1, y1), None for all of it
FROM_DOCS = {
    "web-watch-host": (0, 62, 1440, 872),
    "web-watch-channel": (0, 62, 1440, 872),
    "windows-home": None,
    "windows-player": None,
}


def site_image(im, name):
    im.resize((960, 540), Image.LANCZOS).save(os.path.join(SITE, name + ".webp"), "WEBP", quality=80, method=6)


def from_docs(name):
    im = Image.open(os.path.join(DOCS, name + ".png")).convert("RGB")
    site_image(im.crop(FROM_DOCS[name]) if FROM_DOCS[name] else im, name)


def blur(im, boxes):
    for x, y, w, h in boxes:
        region = im.crop((x, y, x + w, y + h))
        # Pixelate, then blur: nothing of a QR code or a code survives.
        small = region.resize((max(1, w // 48), max(1, h // 48)), Image.BILINEAR)
        region = small.resize((w, h), Image.NEAREST).filter(ImageFilter.GaussianBlur(12))
        im.paste(region, (x, y))
    return im


def finish(name):
    """One capture -> its published files; None when there is no capture."""
    p = os.path.join(RAW, name + ".png")
    if not os.path.exists(p):
        return None
    im = blur(Image.open(p).convert("RGB"), BLUR.get(name, []))
    out = os.path.join(DOCS, name + ".png")
    im.save(out, optimize=True)
    if shutil.which("pngquant"):
        subprocess.run(["pngquant", "--force", "--skip-if-larger", "--quality", "80-95", "--speed", "1",
                        "--output", out, out], check=False)
    if shutil.which("optipng"):
        subprocess.run(["optipng", "-quiet", "-o2", out], check=False)
    if name in SITE_SET:
        site_image(im, name)
    return os.path.getsize(out)


def main():
    os.makedirs(DOCS, exist_ok=True)
    os.makedirs(SITE, exist_ok=True)
    names = sys.argv[1:] or README + list(FROM_DOCS)
    for name in [n for n in names if n in FROM_DOCS]:
        from_docs(name)
        print(f"{name}: site image")
    names = [n for n in names if n not in FROM_DOCS]
    with ThreadPoolExecutor(4) as pool:
        sizes = dict(zip(names, pool.map(finish, names)))
    for name, size in sizes.items():
        if size is not None:
            print(f"{name}: {size // 1024} KB")
    missing = [n for n, size in sizes.items() if size is None]
    if missing:
        print("missing captures:", ", ".join(missing), file=sys.stderr)


if __name__ == "__main__":
    main()
