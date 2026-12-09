#!/usr/bin/env python3
"""
Mengumpulkan logo/thumbnail stasiun untuk katalog bawaan.

Sumber (berurutan, kualitas menurun):
  1. Radio Browser  -> field "favicon" (logo stasiun asli, sering 300-2000 px).
     Cocok persis (set token) dulu, lalu cocok longgar subset-unik — pencocokan
     persis saja melewatkan mis. "MNC Trijaya Jakarta" vs "MNC Trijaya FM".
     Favicon placeholder (ui-avatars, t2.gstatic faviconV2) ditolak.
  2. og:image situs resmi stasiun (sering 300-1000 px).
  3. Google favicon service (s2) -> ikon situs resmi (kecil: 16-128 px, karena
     s2 mengembalikan favicon asli situs — sz=256 pun tetap 32 px bila
     favicon situsnya 32 px). Dipakai terakhir.
  4. Tidak ada -> aplikasi memakai tile gradien + inisial (fallback di kode).

  Berbeda dengan versi lama, SEMUA kandidat dievaluasi dan yang TERBESAR yang
  dipasang (dulu kandidat pertama yang berhasil langsung menang, sehingga
  favicon 32 px bisa mengalahkan logo asli 512 px).

Hasil:
  app/src/main/assets/logos/<station_id>.<ext>   (maks 512x512)
  app/src/main/assets/stations.json               (+ field logo_asset & logo_source)

Pemakaian:
  python3 tools/fetch_logos.py            # unduh yang belum ada
  python3 tools/fetch_logos.py --refetch  # paksa unduh ulang
"""
import argparse
import concurrent.futures as cf
import io
import json
import pathlib
import re
import unicodedata
import urllib.parse
import urllib.request

from PIL import Image

ROOT = pathlib.Path(__file__).resolve().parent.parent
ASSETS = ROOT / "app" / "src" / "main" / "assets"
LOGO_DIR = ASSETS / "logos"
CATALOG = ASSETS / "stations.json"
UA = {"User-Agent": "Mozilla/5.0 (Linux; Android 14) OtoRadio-logo/1.0"}
MAX_PX = 512
MIN_BYTES = 900          # buang ikon kosong / 1x1
RB_URL = ("https://de1.api.radio-browser.info/json/stations/search"
          "?limit=4000&countrycode=ID&hidebroken=true")


def norm_tokens(name: str) -> frozenset:
    s = unicodedata.normalize("NFKD", name).lower()
    s = re.sub(r"[,.;:_/\\-]", " ", s)
    s = re.sub(r"\b(fm|am|streaming|online|dot|com)\b", " ", s)
    s = re.sub(r"[^a-z0-9]+", " ", s)
    tokens = [t for t in s.split() if t]
    return frozenset(tokens)


def http_get(url: str, timeout: int = 20) -> bytes | None:
    try:
        req = urllib.request.Request(url, headers=UA)
        with urllib.request.urlopen(req, timeout=timeout) as r:
            if r.status != 200:
                return None
            return r.read(3_000_000)
    except Exception:
        return None


def fetch_radio_browser_map() -> dict:
    raw = http_get(RB_URL, timeout=90)
    if not raw:
        print("! Radio Browser tidak dapat dihubungi, lanjut ke favicon situs saja")
        return {}
    arr = json.loads(raw.decode("utf-8"))
    mapping = {}
    for st in arr:
        fav = (st.get("favicon") or "").strip()
        name = (st.get("name") or "").strip()
        if not fav or not name:
            continue
        if not fav.lower().startswith(("http://", "https://")):
            continue
        mapping.setdefault(norm_tokens(name), []).append(fav)
    print(f"Radio Browser: {len(arr)} stasiun ID, {len(mapping)} nama unik punya favicon")
    return mapping


def domain_of(url: str | None) -> str | None:
    if not url:
        return None
    try:
        host = urllib.parse.urlparse(url).netloc.lower()
    except Exception:
        return None
    if host.startswith("www."):
        host = host[4:]
    return host or None


def process_image(data: bytes) -> tuple[bytes, str, int, int] | None:
    try:
        im = Image.open(io.BytesIO(data))
        im.load()
    except Exception:
        return None
    if im.width < 16 or im.height < 16:
        return None
    im = im.convert("RGBA")
    im.thumbnail((MAX_PX, MAX_PX), Image.LANCZOS)
    out = io.BytesIO()
    im.save(out, format="PNG", optimize=True)
    blob = out.getvalue()
    if len(blob) < MIN_BYTES:
        return None
    return blob, "png", im.width, im.height


JUNK_FAVICON_HOSTS = ("ui-avatars.com", "t2.gstatic.com/faviconV2")


def is_junk_favicon(url: str) -> bool:
    """Favicon placeholder/generik — bukan logo stasiun (avatar huruf ui-avatars,
    ikon kecil Google faviconV2)."""
    return any(j in url for j in JUNK_FAVICON_HOSTS)


def relaxed_rb_favicons(name: str, rb_map: dict) -> list[str]:
    """Cocok longgar Radio Browser: token nama kita subset dari token RB atau
    sebaliknya, dengan >= 2 token sama — tapi hanya bila hasilnya UNIK (satu
    kelompok token). Contoh yang tadinya lolos: 'MNC Trijaya Jakarta'
    vs 'MNC Trijaya FM' (favicon resmi 1953x1113)."""
    toks = norm_tokens(name)
    if len(toks) < 2:
        return []
    hits = []
    for rt, favs in rb_map.items():
        shared = toks & rt
        if len(shared) >= 2 and (toks <= rt or rt <= toks
                                  or len(shared) >= max(2, min(len(toks), len(rt)))):
            hits.append(favs)
    if len(hits) != 1:
        return []
    return [f for f in hits[0] if not is_junk_favicon(f)]


def fetch_og_image(host: str) -> str | None:
    """Logo dari situs resmi stasiun (meta og:image) — sering 300-1000 px,
    jauh di atas favicon 16-128 px."""
    html = http_get(f"https://{host}/", timeout=15)
    if not html:
        return None
    m = re.search(rb'<meta[^>]+property=["\']og:image["\'][^>]+content=["\']([^"\']+)["\']', html)
    if not m:
        m = re.search(rb'<meta[^>]+content=["\']([^"\']+)["\'][^>]+property=["\']og:image["\']', html)
    if not m:
        return None
    url = m.group(1).decode("utf-8", "ignore").strip()
    return url if url.startswith("http") else None


def resolve_one(station: dict, rb_map: dict, refetch: bool) -> dict:
    sid = str(station["id"])
    existing = station.get("logo_asset")
    if existing and not refetch and (ASSETS / existing).exists():
        return station

    # 0) override manual: taruh file app/src/main/assets/logos/<id>.webp atau <id>.png
    for manual in (LOGO_DIR / f"{sid}.webp", LOGO_DIR / f"{sid}.png"):
        if manual.exists() and not refetch:
            station = dict(station)
            station["logo_asset"] = f"logos/{manual.name}"
            station["logo_source"] = "manual"
            return station

    candidates: list[tuple[str, str]] = []          # (url, source)
    for fav in rb_map.get(norm_tokens(station["name"]), []):
        if not is_junk_favicon(fav):
            candidates.append((fav, "radio-browser"))
    if not candidates:
        for fav in relaxed_rb_favicons(station["name"], rb_map):
            candidates.append((fav, "radio-browser-relaxed"))
    host = domain_of(station.get("website"))
    if host:
        og = fetch_og_image(host)
        if og:
            candidates.append((og, "site-og-image"))
        candidates.append(
            (f"https://www.google.com/s2/favicons?domain={host}&sz=128", "site-favicon")
        )

    # Evaluasi SEMUA kandidat, pasang yang terbesar (sisi terpanjang).
    best: tuple[int, bytes, str, str, str] | None = None  # (px, blob, ext, url, source)
    for url, source in candidates:
        raw = http_get(url)
        if not raw:
            continue
        processed = process_image(raw)
        if not processed:
            continue
        blob, ext, w, h = processed
        px = max(w, h)
        if best is None or px > best[0]:
            best = (px, blob, ext, url, source)
    if best is None or best[0] < 32:
        return station
    _, blob, ext, url, source = best
    rel = pathlib.Path("logos") / f"{sid}.{ext}"
    (ASSETS / rel).parent.mkdir(parents=True, exist_ok=True)
    (ASSETS / rel).write_bytes(blob)
    station = dict(station)
    station["logo_asset"] = str(rel)
    station["logo_url"] = url.split("?")[0] if source.startswith("radio-browser") else url
    station["logo_source"] = source
    return station


def main() -> None:
    ap = argparse.ArgumentParser()
    ap.add_argument("--refetch", action="store_true")
    ap.add_argument("--workers", type=int, default=10)
    args = ap.parse_args()

    LOGO_DIR.mkdir(parents=True, exist_ok=True)
    doc = json.loads(CATALOG.read_text(encoding="utf-8"))
    rb_map = fetch_radio_browser_map()

    stations = doc["stations"]
    with cf.ThreadPoolExecutor(max_workers=args.workers) as ex:
        resolved = list(ex.map(lambda s: resolve_one(s, rb_map, args.refetch), stations))

    have = [s for s in resolved if s.get("logo_asset")]
    by_src: dict[str, int] = {}
    for s in have:
        by_src[s.get("logo_source", "?")] = by_src.get(s.get("logo_source", "?"), 0) + 1

    doc["stations"] = resolved
    doc.setdefault("_meta", {})["logos"] = {
        "total": len(stations),
        "with_logo": len(have),
        "by_source": by_src,
        "note": "logo_asset menunjuk file di assets/logos/; logo_url = sumber asli. Override manual: taruh logos/<id>.webp lalu jalankan skrip ini.",
    }
    CATALOG.write_text(json.dumps(doc, ensure_ascii=False, indent=1), encoding="utf-8")
    print(f"logo terpasang: {len(have)}/{len(stations)}  {by_src}")
    total_kb = sum(p.stat().st_size for p in LOGO_DIR.glob("*.*")) // 1024
    print(f"ukuran folder logos: {total_kb} KB")


if __name__ == "__main__":
    main()
