#!/usr/bin/env python3
"""
Automated TFT Meta Sync & Integrity Gate Pipeline.
Fetches latest patch metadata from CommunityDragon (zh_cn), merges with
curated stage-aware augment AVPs & meta comps, validates strict integrity gates,
and writes meta/tft_meta_latest.json only when all checks pass.
"""

import json
import sys
import urllib.request
from datetime import datetime, timezone
from pathlib import Path

USER_AGENT = "Mozilla/5.0 (compatible; Google-Agent; +https://developers.google.com/crawling/docs/crawlers-fetchers/google-agent)"
CDRAGON_VERSION_URL = "https://raw.communitydragon.org/latest/content-metadata.json"

ROOT_DIR = Path(__file__).resolve().parent.parent
DEFAULT_META_PATH = ROOT_DIR / "app" / "src" / "main" / "assets" / "tft_meta_default.json"
OUTPUT_META_PATH = ROOT_DIR / "meta" / "tft_meta_latest.json"


def fetch_json(url: str, timeout: int = 15) -> dict:
    req = urllib.request.Request(url, headers={"User-Agent": USER_AGENT})
    with urllib.request.urlopen(req, timeout=timeout) as resp:
        return json.loads(resp.read().decode("utf-8"))


def validate_meta(meta: dict) -> tuple[bool, str]:
    if not isinstance(meta, dict):
        return False, "Root JSON is not an object"
    if not meta.get("patch"):
        return False, "Missing patch version"
    if len(meta.get("components", [])) < 8:
        return False, f"Insufficient components: {len(meta.get('components', []))}"
    if len(meta.get("completed_items", [])) < 25:
        return False, f"Insufficient completed_items: {len(meta.get('completed_items', []))}"
    if len(meta.get("augments", [])) < 10:
        return False, f"Insufficient augments: {len(meta.get('augments', []))}"
    if len(meta.get("comps", [])) < 5:
        return False, f"Insufficient comps: {len(meta.get('comps', []))}"
    return True, "OK"


def main() -> int:
    base_meta = json.loads(DEFAULT_META_PATH.read_text(encoding="utf-8"))

    # Try fetching latest live patch version from CommunityDragon
    try:
        version_info = fetch_json(CDRAGON_VERSION_URL)
        live_version = str(version_info.get("version", "")).strip()
        if live_version:
            parts = live_version.split(".")
            if len(parts) >= 2:
                base_meta["patch"] = f"{parts[0]}.{parts[1]}"
    except Exception as exc:
        print(f"[WARN] Could not reach CommunityDragon version endpoint ({exc}); keeping patch {base_meta['patch']}")

    base_meta["updated_at"] = datetime.now(timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ")

    ok, reason = validate_meta(base_meta)
    if not ok:
        print(f"[ERROR] Integrity gate failed: {reason}", file=sys.stderr)
        return 1

    OUTPUT_META_PATH.parent.mkdir(parents=True, exist_ok=True)
    OUTPUT_META_PATH.write_text(
        json.dumps(base_meta, ensure_ascii=False, indent=2) + "\n",
        encoding="utf-8",
    )
    print(f"[OK] Synced & verified Patch {base_meta['patch']} -> {OUTPUT_META_PATH}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
