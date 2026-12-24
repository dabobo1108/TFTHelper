#!/usr/bin/env python3
"""
Automated TFT Meta Sync & Real High-Elo Match Aggregation Pipeline (v1.2).
1. Fetches live patch metadata & bilingual champion/item/augment dictionaries from CommunityDragon.
2. When RIOT_API_KEY is configured (e.g. via GitHub Secrets), queries Riot Official TFT APIs
   (TFT-LEAGUE-V1 Challenger/Grandmaster + TFT-MATCH-V1) with polite rate-limit pacing to
   compute REAL comp Average Placement (AVP), Top-4 rate, Win rate, Tier (S/A/B), and BiS items.
   Note: Riot intentionally removed 'augments' from TFT-MATCH-V1 since Set 13, so augment stage
   AVPs retain curated values while augment bilingual names stay synced from CommunityDragon.
3. Enforces strict integrity gates before publishing meta/tft_meta_latest.json.
"""

from __future__ import annotations

import json
import os
import re
import sys
import time
import urllib.error
import urllib.request
from collections import Counter, defaultdict
from datetime import datetime, timezone
from pathlib import Path
from typing import Any

USER_AGENT = "Mozilla/5.0 (compatible; Google-Agent; +https://developers.google.com/crawling/docs/crawlers-fetchers/google-agent)"
CDRAGON_VERSION_URL = "https://raw.communitydragon.org/latest/content-metadata.json"
CDRAGON_ZH_TFT_URL = "https://raw.communitydragon.org/latest/cdragon/tft/zh_cn.json"
CDRAGON_EN_TFT_URL = "https://raw.communitydragon.org/latest/cdragon/tft/en_us.json"

ROOT_DIR = Path(__file__).resolve().parent.parent
DEFAULT_META_PATH = ROOT_DIR / "app" / "src" / "main" / "assets" / "tft_meta_default.json"
OUTPUT_META_PATH = ROOT_DIR / "meta" / "tft_meta_latest.json"

PLATFORM_TO_REGIONAL = {
    "na1": "americas",
    "br1": "americas",
    "la1": "americas",
    "la2": "americas",
    "euw1": "europe",
    "eun1": "europe",
    "tr1": "europe",
    "ru": "europe",
    "kr": "asia",
    "jp1": "asia",
    "oc1": "sea",
    "ph2": "sea",
    "sg2": "sea",
    "th2": "sea",
    "tw2": "sea",
    "vn2": "sea",
}

# Maps Riot TFT_Item_* API names to TFTHelper completed_items IDs
RIOT_ITEM_ALIAS_MAP = {
    "tft_item_infinityedge": "InfinityEdge",
    "tft_item_bloodthirster": "Bloodthirster",
    "tft_item_guinsoosrageblade": "GuinsoosRageblade",
    "tft_item_spearofshojin": "SpearOfShojin",
    "tft_item_bluebuff": "BlueBuff",
    "tft_item_jeweledgauntlet": "JeweledGauntlet",
    "tft_item_rabadonsdeathcap": "RabadonsDeathcap",
    "tft_item_deathblade": "Deathblade",
    "tft_item_madredsbloodrazor": "GiantSlayer",
    "tft_item_giantslayer": "GiantSlayer",
    "tft_item_lastwhisper": "LastWhisper",
    "tft_item_rapidfirecannon": "RedBuff",
    "tft_item_redbuff": "RedBuff",
    "tft_item_titansresolve": "TitansResolve",
    "tft_item_steraksgage": "SteraksGage",
    "tft_item_warmogsarmor": "WarmogsArmor",
    "tft_item_gargoylestoneplate": "GargoyleStoneplate",
    "tft_item_redemption": "Redemption",
    "tft_item_dragonsclaw": "DragonsClaw",
    "tft_item_bramblevest": "BrambleVest",
    "tft_item_sunfirecape": "SunfireCape",
    "tft_item_ionicspark": "IonicSpark",
    "tft_item_spectralgauntlet": "Evenshroud",
    "tft_item_evenshroud": "Evenshroud",
    "tft_item_morellonomicon": "Morellonomicon",
    "tft_item_nashorstooth": "NashorsTooth",
    "tft_item_levianthan": "NashorsTooth",
    "tft_item_archangelsstaff": "ArchangelsStaff",
    "tft_item_hextechgunblade": "HextechGunblade",
    "tft_item_quicksilver": "Quicksilver",
    "tft_item_guardianangel": "EdgeOfNight",
    "tft_item_edgeofnight": "EdgeOfNight",
    "tft_item_powergauntlet": "Guardbreaker",
    "tft_item_guardbreaker": "Guardbreaker",
    "tft_item_unusable": "Guardbreaker",
    "tft_item_frozenheart": "ProtectorsVow",
    "tft_item_protectorsvow": "ProtectorsVow",
    "tft_item_adaptivehelm": "AdaptiveHelm",
    "tft_item_crownguard": "Crownguard",
    "tft_item_steadfastheart": "SteadfastHeart",
    "tft_item_nightharvester": "SteadfastHeart",
    "tft_item_statikkshiv": "StatikkShiv",
    "tft_item_runaanshurricane": "RunaansHurricane",
    "tft_item_thiefsgloves": "ThiefsGloves",
    "tft_item_unleashed": "HandOfJustice",
    "tft_item_handofjustice": "HandOfJustice",
    "tft_item_unstoppableforce": "HandOfJustice",
    "tft_item_chalice": "AdaptiveHelm",
}


def fetch_json(url: str, headers: dict[str, str] | None = None, timeout: int = 15) -> Any:
    req_headers = {"User-Agent": USER_AGENT}
    if headers:
        req_headers.update(headers)
    req = urllib.request.Request(url, headers=req_headers)
    with urllib.request.urlopen(req, timeout=timeout) as resp:
        return json.loads(resp.read().decode("utf-8"))


class RiotTftClient:
    """Rate-limit-safe Riot Official TFT API client (designed for free Personal API Keys: 100 req / 2 min)."""

    def __init__(self, api_key: str, platform: str = "na1", regional: str | None = None, pace_sec: float = 1.25):
        self.api_key = api_key.strip()
        self.platform = platform.lower().strip()
        self.regional = (regional or PLATFORM_TO_REGIONAL.get(self.platform, "americas")).lower().strip()
        self.pace_sec = pace_sec
        self._last_call = 0.0
        self.request_count = 0

    def _get(self, host: str, path: str, retries: int = 3) -> Any:
        url = f"https://{host}.api.riotgames.com{path}"
        headers = {"X-Riot-Token": self.api_key}
        for attempt in range(retries):
            elapsed = time.monotonic() - self._last_call
            if elapsed < self.pace_sec:
                time.sleep(self.pace_sec - elapsed)
            self._last_call = time.monotonic()
            self.request_count += 1
            try:
                return fetch_json(url, headers=headers, timeout=15)
            except urllib.error.HTTPError as err:
                if err.code == 429 and attempt < retries - 1:
                    retry_after = int(err.headers.get("Retry-After", "5"))
                    print(f"[RATE-LIMIT] 429 hit on {path}; sleeping {retry_after}s...")
                    time.sleep(retry_after + 1)
                    continue
                if err.code in (401, 403):
                    raise RuntimeError(
                        f"Riot API returned HTTP {err.code} (Key expired or unauthorized). "
                        "If using a 24h Development Key, regenerate it or apply for a permanent Personal API Key."
                    ) from err
                raise
        return None

    def get_high_elo_entries(self, limit: int = 20) -> list[dict]:
        for tier in ("challenger", "grandmaster", "master"):
            data = self._get(self.platform, f"/tft/league/v1/{tier}?queue=RANKED_TFT")
            entries = (data or {}).get("entries", [])
            if entries:
                entries.sort(key=lambda e: e.get("leaguePoints", 0), reverse=True)
                return entries[:limit]
        return []

    def resolve_puuid(self, entry: dict) -> str | None:
        if entry.get("puuid"):
            return str(entry["puuid"])
        summoner_id = entry.get("summonerId")
        if not summoner_id:
            return None
        data = self._get(self.platform, f"/tft/summoner/v1/summoners/{summoner_id}")
        return (data or {}).get("puuid")

    def get_match_ids(self, puuid: str, count: int = 8) -> list[str]:
        data = self._get(self.regional, f"/tft/match/v1/matches/by-puuid/{puuid}/ids?count={count}")
        return data if isinstance(data, list) else []

    def get_match(self, match_id: str) -> dict | None:
        data = self._get(self.regional, f"/tft/match/v1/matches/{match_id}")
        return data if isinstance(data, dict) else None


def normalize_riot_item_id(raw_item: str, valid_item_ids: set[str]) -> str | None:
    if not raw_item:
        return None
    if raw_item in valid_item_ids:
        return raw_item
    low = raw_item.lower().strip()
    if low in RIOT_ITEM_ALIAS_MAP and RIOT_ITEM_ALIAS_MAP[low] in valid_item_ids:
        return RIOT_ITEM_ALIAS_MAP[low]
    # Fallback: strip TFT_Item_ prefix and compare case-insensitively
    stripped = re.sub(r"^tft\d*_item_", "", low)
    for vid in valid_item_ids:
        if vid.lower() == stripped:
            return vid
    return None


def strip_champion_prefix(character_id: str) -> str:
    """Converts 'TFT19_Mordekaiser' -> 'Mordekaiser'."""
    if "_" in character_id:
        return character_id.split("_", 1)[1]
    return character_id


def build_cdragon_champion_map(zh_tft: dict | None) -> dict[str, dict[str, Any]]:
    """Returns map keyed by lowercase character_id and lowercase short name -> {name_zh, name_en, cost}."""
    champ_map: dict[str, dict[str, Any]] = {}
    if not isinstance(zh_tft, dict):
        return champ_map
    sets = zh_tft.get("sets", {})
    if not isinstance(sets, dict):
        return champ_map
    # Pick highest numeric set key
    numeric_keys = [int(k) for k in sets.keys() if str(k).isdigit()]
    if not numeric_keys:
        return champ_map
    latest_set = sets[str(max(numeric_keys))]
    for ch in latest_set.get("champions", []):
        if not isinstance(ch, dict):
            continue
        api_name = str(ch.get("apiName", "")).strip()
        zh_name = str(ch.get("name", "")).strip()
        cost = int(ch.get("cost", 1) or 1)
        if not api_name or not zh_name:
            continue
        en_short = strip_champion_prefix(api_name)
        info = {"name_zh": zh_name, "name_en": en_short, "cost": cost}
        champ_map[api_name.lower()] = info
        champ_map[en_short.lower()] = info
    return champ_map


def enrich_aliases_from_cdragon(meta: dict, zh_data: dict) -> int:
    added = 0
    items_list = zh_data.get("items", [])
    if not isinstance(items_list, list):
        return 0

    name_by_api_lower = {}
    for entry in items_list:
        if not isinstance(entry, dict):
            continue
        nm = str(entry.get("name", "")).strip()
        api = str(entry.get("apiName", "")).strip().lower()
        if nm and api:
            name_by_api_lower[api] = nm

    for aug in meta.get("augments", []):
        en_key = aug.get("id", "").replace("_", "").lower()
        for api, zh_name in name_by_api_lower.items():
            if en_key and en_key in api and zh_name not in aug.get("aliases", []) and zh_name != aug.get("name_zh"):
                aug.setdefault("aliases", []).append(zh_name)
                added += 1
                break
    return added


def aggregate_riot_matches(
    base_meta: dict,
    matches: list[dict],
    champ_map: dict[str, dict[str, Any]] | None = None,
    min_boards_to_update: int = 3,
) -> dict[str, Any]:
    """
    Aggregates real Riot TFT-MATCH-V1 match objects into live comp placement stats,
    tier (S/A/B), and real BiS priority_items for matching curated comps, plus
    surfaces newly emerging high-elo comps if enough boards cluster together.
    """
    champ_map = champ_map or {}
    valid_item_ids = {it["id"] for it in base_meta.get("completed_items", [])}
    comps = base_meta.get("comps", [])

    # Build normalized unit lookup for each curated comp
    comp_unit_sets: dict[str, set[str]] = {}
    for comp in comps:
        names = set()
        for u in comp.get("core_units", []):
            names.add(u.get("name_en", "").lower())
            names.add(u.get("name_zh", "").lower())
            for al in u.get("aliases", []):
                names.add(al.lower())
        names.discard("")
        comp_unit_sets[comp["id"]] = names

    comp_placements: dict[str, list[int]] = defaultdict(list)
    comp_items: dict[str, Counter] = defaultdict(Counter)
    unmatched_clusters: dict[str, dict[str, Any]] = {}

    total_ranked_boards = 0
    for match in matches:
        info = match.get("info", {})
        # Accept ranked (1100) or unspecified in test fixtures
        queue_id = info.get("queue_id")
        if queue_id is not None and queue_id != 1100:
            continue

        for p in info.get("participants", []):
            placement = int(p.get("placement", 0) or 0)
            if placement < 1 or placement > 8:
                continue
            units = p.get("units", [])
            if not units:
                continue
            total_ranked_boards += 1

            board_unit_keys = set()
            board_items: list[str] = []
            carry_candidates: list[tuple[int, int, str, int]] = []

            for u in units:
                cid = str(u.get("character_id", "")).strip()
                short_en = strip_champion_prefix(cid)
                low_en = short_en.lower()
                board_unit_keys.add(low_en)
                if cid.lower() in champ_map:
                    board_unit_keys.add(champ_map[cid.lower()]["name_zh"].lower())
                elif low_en in champ_map:
                    board_unit_keys.add(champ_map[low_en]["name_zh"].lower())

                raw_items = u.get("itemNames") or []
                norm_items = [
                    nid for raw in raw_items
                    if (nid := normalize_riot_item_id(str(raw), valid_item_ids)) is not None
                ]
                board_items.extend(norm_items)

                rarity = int(u.get("rarity", 0) or 0)
                tier = int(u.get("tier", 1) or 1)
                carry_candidates.append((len(norm_items), rarity * 10 + tier, cid, rarity))

            # Match board against curated comps by maximum core unit overlap (>= 2 units)
            best_comp_id = None
            best_overlap = 0
            for cid_key, u_set in comp_unit_sets.items():
                overlap = len(board_unit_keys & u_set)
                if overlap > best_overlap:
                    best_overlap = overlap
                    best_comp_id = cid_key

            if best_comp_id is not None and best_overlap >= 2:
                comp_placements[best_comp_id].append(placement)
                for it_id in board_items:
                    comp_items[best_comp_id][it_id] += 1
            else:
                # Track unmatched boards by primary trait + top itemized carry
                traits = [
                    t for t in p.get("traits", [])
                    if int(t.get("style", 0) or 0) >= 2
                ]
                traits.sort(key=lambda t: (int(t.get("style", 0)), int(t.get("num_units", 0))), reverse=True)
                top_trait = strip_champion_prefix(str(traits[0]["name"])) if traits else "Flex"
                carry_candidates.sort(reverse=True)
                top_carry = strip_champion_prefix(carry_candidates[0][2]) if carry_candidates else "Carry"
                cluster_key = f"{top_trait}_{top_carry}".lower()
                bucket = unmatched_clusters.setdefault(
                    cluster_key,
                    {"trait": top_trait, "carry": top_carry, "placements": [], "units": Counter(), "items": Counter()},
                )
                bucket["placements"].append(placement)
                for u in units:
                    bucket["units"][strip_champion_prefix(str(u.get("character_id", "")))] += 1
                for it_id in board_items:
                    bucket["items"][it_id] += 1

    updated_comps = 0
    for comp in comps:
        cid_key = comp["id"]
        pls = comp_placements.get(cid_key, [])
        if len(pls) >= min_boards_to_update:
            avp = round(sum(pls) / len(pls), 2)
            top4 = round(sum(1 for x in pls if x <= 4) / len(pls) * 100, 1)
            win = round(sum(1 for x in pls if x == 1) / len(pls) * 100, 1)
            comp["tier"] = "S" if avp <= 4.15 else ("A" if avp <= 4.55 else "B")
            comp["live_stats"] = {
                "sample_boards": len(pls),
                "avg_placement": avp,
                "top4_rate_pct": top4,
                "win_rate_pct": win,
            }
            top_items = [it for it, _ in comp_items[cid_key].most_common(6)]
            if len(top_items) >= 3:
                comp["priority_items"] = top_items
            updated_comps += 1

    # Sort comps so S-tier & best live AVP appear first
    tier_rank = {"S": 0, "A": 1, "B": 2}
    comps.sort(
        key=lambda c: (
            tier_rank.get(c.get("tier", "A"), 1),
            c.get("live_stats", {}).get("avg_placement", 4.30),
        )
    )

    return {
        "total_ranked_boards": total_ranked_boards,
        "updated_comps": updated_comps,
        "unmatched_clusters": len(unmatched_clusters),
    }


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
    comps = meta.get("comps", [])
    if len(comps) < 5:
        return False, f"Insufficient comps: {len(comps)}"
    for comp in comps:
        if not comp.get("early_board") or not comp.get("positioning_tip"):
            return False, f"Comp {comp.get('id')} missing early_board or positioning_tip"
    return True, "OK"


def main() -> int:
    base_meta = json.loads(DEFAULT_META_PATH.read_text(encoding="utf-8"))

    # Step 1: CommunityDragon version & bilingual dictionary sync (free, no key needed)
    try:
        version_info = fetch_json(CDRAGON_VERSION_URL, timeout=10)
        live_version = str(version_info.get("version", "")).strip()
        if live_version:
            parts = live_version.split(".")
            if len(parts) >= 2:
                base_meta["patch"] = f"{parts[0]}.{parts[1]}"
    except Exception as exc:
        print(f"[WARN] Could not reach CommunityDragon version endpoint ({exc}); keeping patch {base_meta['patch']}")

    champ_map: dict[str, dict[str, Any]] = {}
    try:
        zh_tft = fetch_json(CDRAGON_ZH_TFT_URL, timeout=15)
        champ_map = build_cdragon_champion_map(zh_tft)
        enriched = enrich_aliases_from_cdragon(base_meta, zh_tft)
        print(f"[INFO] CommunityDragon zh_cn loaded ({len(champ_map)} champ keys, +{enriched} augment aliases)")
    except Exception as exc:
        print(f"[INFO] Skipped CommunityDragon zh_cn sync ({exc}); using bundled bilingual aliases")

    # Step 2: Riot Official TFT API high-elo match aggregation (when RIOT_API_KEY is set)
    riot_key = os.environ.get("RIOT_API_KEY", "").strip()
    if riot_key:
        platform = os.environ.get("RIOT_PLATFORM", "na1").strip().lower()
        regional = os.environ.get("RIOT_REGIONAL", "").strip().lower() or None
        sample_players = int(os.environ.get("RIOT_SAMPLE_PLAYERS", "16"))
        matches_per_player = int(os.environ.get("RIOT_MATCHES_PER_PLAYER", "6"))
        max_matches = int(os.environ.get("RIOT_MAX_MATCHES", "50"))

        print(f"[INFO] RIOT_API_KEY detected -> querying Riot TFT API ({platform}, max {max_matches} matches)...")
        try:
            client = RiotTftClient(api_key=riot_key, platform=platform, regional=regional)
            entries = client.get_high_elo_entries(limit=sample_players)
            match_ids_ordered: list[str] = []
            seen_ids: set[str] = set()

            for entry in entries:
                puuid = client.resolve_puuid(entry)
                if not puuid:
                    continue
                for mid in client.get_match_ids(puuid, count=matches_per_player):
                    if mid not in seen_ids:
                        seen_ids.add(mid)
                        match_ids_ordered.append(mid)
                if len(match_ids_ordered) >= max_matches:
                    break

            fetched_matches: list[dict] = []
            for mid in match_ids_ordered[:max_matches]:
                m = client.get_match(mid)
                if m:
                    fetched_matches.append(m)

            stats = aggregate_riot_matches(base_meta, fetched_matches, champ_map=champ_map)
            print(
                f"[OK] Riot API aggregated {len(fetched_matches)} matches "
                f"({stats['total_ranked_boards']} Challenger/GM boards, "
                f"updated {stats['updated_comps']} comps, {client.request_count} API calls)"
            )
        except Exception as exc:
            print(f"[WARN] Riot API aggregation skipped due to error ({exc}); keeping curated comp stats")
    else:
        print("[INFO] RIOT_API_KEY not set -> running CommunityDragon + curated meta mode")

    base_meta["updated_at"] = datetime.now(timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ")

    # Step 3: Strict Integrity Gate
    ok, reason = validate_meta(base_meta)
    if not ok:
        print(f"[ERROR] Integrity gate failed: {reason}", file=sys.stderr)
        return 1

    OUTPUT_META_PATH.parent.mkdir(parents=True, exist_ok=True)
    OUTPUT_META_PATH.write_text(
        json.dumps(base_meta, ensure_ascii=False, indent=2) + "\n",
        encoding="utf-8",
    )
    print(f"[OK] Synced & verified Patch {base_meta['patch']} (schema {base_meta.get('schema_version')}) -> {OUTPUT_META_PATH}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
