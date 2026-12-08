"""Renders the demo boards (docs/storming-demo/*.html) to PNG for the bot's session opening.

usage: python -I render.py <msedge.exe> <out_dir> <scratch_dir>
  out_dir      where the PNGs go, normally src/main/resources/storming/demo
  scratch_dir  a temporary folder for Edge profiles
Needs Pillow. Each page is shot at 2x and trimmed to its frame.
"""
import pathlib
import subprocess
import sys
import time

from PIL import Image, ImageChops


def trim(path, margin=32):
    im = Image.open(path).convert("RGB")
    box = ImageChops.difference(im, Image.new("RGB", im.size, (255, 255, 255))).getbbox()
    if box:
        left, top, right, bottom = box
        im = im.crop((max(0, left - margin), max(0, top - margin),
                      min(im.width, right + margin), min(im.height, bottom + margin)))
    im.save(path, optimize=True)


def render(edge, html, out, scratch):
    for attempt in range(3):
        if out.exists():
            out.unlink()
        profile = scratch / f"{html.stem}-{attempt}"
        cmd = [edge, "--headless", "--disable-gpu", "--hide-scrollbars", "--force-device-scale-factor=2",
               "--window-size=800,1000", f"--user-data-dir={profile}", f"--screenshot={out}", html.resolve().as_uri()]
        subprocess.run(cmd, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL, timeout=90)
        # msedge.exe hands off to a browser process and returns before the file is written
        for _ in range(60):
            if out.exists() and out.stat().st_size > 0:
                time.sleep(0.5)
                trim(out)
                return True
            time.sleep(0.5)
    return False


def main():
    edge, out_dir, scratch = sys.argv[1], pathlib.Path(sys.argv[2]), pathlib.Path(sys.argv[3])
    out_dir.mkdir(parents=True, exist_ok=True)
    scratch.mkdir(parents=True, exist_ok=True)
    pages = sorted(pathlib.Path(__file__).resolve().parent.glob("*.html"))
    failed = []
    for html in pages:
        out = (out_dir / (html.stem + ".png")).resolve()
        ok = render(edge, html, out, scratch.resolve())
        print(("ok    " if ok else "FAIL  ") + out.name + (f"  {Image.open(out).size}" if ok else ""))
        if not ok:
            failed.append(html.name)
    sys.exit(1 if failed else 0)


if __name__ == "__main__":
    main()
