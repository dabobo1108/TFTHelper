#!/usr/bin/env python3
"""
Automated TFT Meta Sync & Real High-Elo Match Aggregation Pipeline (v1.5).
1. Fetches live patch metadata & bilingual champion/trait/item/augment dictionaries from CommunityDragon.
2. Normalizes Set 19+ Riot API suffixes (e.g. Olaf19, Yorick19, Seraphine19_Indie, Swiftstriker19)
   and filters out solo _UniqueTrait tags when clustering boards.
3. When RIOT_API_KEY is configured, queries Riot Official TFT APIs (TFT-LEAGUE-V1 + TFT-MATCH-V1)
   with polite rate-limit pacing to compute REAL comp Average Placement (AVP), Top-4 rate, Win rate,
   Tier (S/A/B), Core Units, active Chinese traits_zh, and BiS items.
4. Enforces strict integrity gates before publishing meta/tft_meta_latest.json.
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
    """Rate-limit-safe Riot Official TFT API client (100 req / 2 min for Personal/Dev keys)."""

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
    stripped = re.sub(r"^tft\d*_item_", "", low)
    for vid in valid_item_ids:
        if vid.lower() == stripped:
            return vid
    return None


def strip_prefix(api_name: str) -> str:
    """Converts 'TFT19_Mordekaiser' or 'Set19_Swiftstriker19' -> 'Mordekaiser' / 'Swiftstriker19'."""
    if "_" in api_name:
        return api_name.split("_", 1)[1]
    return api_name


def clean_api_token(api_name: str) -> str:
    """
    Normalizes Set 19+ Riot API identifiers into clean lookup/display tokens:
    - 'TFT19_Yorick19' -> 'Yorick'
    - 'TFT19_Seraphine19_Indie' -> 'Seraphine'
    - 'TFT_19_Ahri' -> 'Ahri'
    - 'Set19_Swiftstriker19' -> 'Swiftstriker'
    - 'Set19_Garen19_UniqueTrait' -> 'Garen'
    """
    s = api_name.strip()
    s = re.sub(r"^(?:TFT_?Set|TFT|Set)\d*_", "", s, flags=re.IGNORECASE)
    s = re.sub(r"^\d+_", "", s)
    if "_" in s:
        s = s.split("_", 1)[0]
    s = re.sub(r"\d+$", "", s)
    return s or strip_prefix(api_name)


def is_unique_solo_trait(trait_api: str) -> bool:
    low = trait_api.lower()
    return "uniquetrait" in low or low.endswith("_unique")


def lookup_champ(api_name: str, champ_map: dict[str, dict[str, Any]]) -> dict[str, Any] | None:
    short = strip_prefix(api_name)
    clean = clean_api_token(api_name)
    for key in (api_name.lower(), short.lower(), clean.lower()):
        if key in champ_map:
            return champ_map[key]
    return None


def lookup_trait(api_name: str, trait_map: dict[str, str]) -> str:
    short = strip_prefix(api_name)
    clean = clean_api_token(api_name)
    for key in (api_name.lower(), short.lower(), clean.lower()):
        if key in trait_map:
            return trait_map[key]
    return clean


def build_cdragon_dictionaries(zh_tft: dict | None) -> tuple[dict[str, dict[str, Any]], dict[str, str], str | None]:
    """
    Extracts from CommunityDragon zh_cn.json:
    - champ_map: lowercase apiName, shortName & cleanToken -> {name_zh, name_en, cost}
    - trait_map: lowercase apiName, shortName & cleanToken -> name_zh
    - latest_set_name: Chinese name of the latest numeric set (if available)
    """
    champ_map: dict[str, dict[str, Any]] = {}
    trait_map: dict[str, str] = {}
    latest_set_name: str | None = None

    if not isinstance(zh_tft, dict):
        return champ_map, trait_map, latest_set_name

    set_entries: list[dict] = []
    if isinstance(zh_tft.get("setData"), list):
        set_entries.extend([s for s in zh_tft["setData"] if isinstance(s, dict)])
    if isinstance(zh_tft.get("sets"), dict):
        for k, v in zh_tft["sets"].items():
            if isinstance(v, dict):
                v_copy = dict(v)
                if "number" not in v_copy and str(k).isdigit():
                    v_copy["number"] = int(k)
                set_entries.append(v_copy)

    # Sort by set number ascending so latest set wins on short-name collisions
    set_entries.sort(key=lambda s: int(s.get("number", 0) or 0))
    for s in set_entries:
        if s.get("name"):
            latest_set_name = str(s["name"])
        for ch in s.get("champions", []):
            if not isinstance(ch, dict):
                continue
            api_name = str(ch.get("apiName", "")).strip()
            zh_name = str(ch.get("name", "")).strip()
            cost = int(ch.get("cost", 1) or 1)
            if not api_name or not zh_name or cost > 7:
                continue
            en_short = clean_api_token(api_name)
            info = {"name_zh": zh_name, "name_en": en_short, "cost": cost}
            champ_map[api_name.lower()] = info
            champ_map[strip_prefix(api_name).lower()] = info
            champ_map[en_short.lower()] = info

        for tr in s.get("traits", []):
            if not isinstance(tr, dict):
                continue
            api_name = str(tr.get("apiName", "")).strip()
            zh_name = str(tr.get("name", "")).strip()
            if api_name and zh_name:
                trait_map[api_name.lower()] = zh_name
                trait_map[strip_prefix(api_name).lower()] = zh_name
                trait_map[clean_api_token(api_name).lower()] = zh_name

    return champ_map, trait_map, latest_set_name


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


def _synthesize_live_comps(
    clusters: dict[str, dict[str, Any]],
    champ_map: dict[str, dict[str, Any]],
    trait_map: dict[str, str],
    min_boards: int = 4,
    max_comps: int = 12,
) -> list[dict[str, Any]]:
    """Builds complete, schema-compliant CompInfo dicts directly from real Challenger/GM board clusters."""
    eligible = [b for b in clusters.values() if len(b["placements"]) >= min_boards]
    eligible.sort(key=lambda b: (len(b["placements"]), -sum(b["placements"]) / len(b["placements"])), reverse=True)

    synthesized: list[dict[str, Any]] = []
    for bucket in eligible[:max_comps]:
        pls = bucket["placements"]
        n = len(pls)
        avp = round(sum(pls) / n, 2)
        top4 = round(sum(1 for x in pls if x <= 4) / n * 100, 1)
        win = round(sum(1 for x in pls if x == 1) / n * 100, 1)
        tier = "S" if avp <= 4.15 else ("A" if avp <= 4.55 else "B")

        trait_api = bucket["trait_api"]
        trait_en = clean_api_token(trait_api)
        trait_zh = lookup_trait(trait_api, trait_map)

        carry_api = bucket["carry_api"]
        carry_en = clean_api_token(carry_api)
        carry_info = lookup_champ(carry_api, champ_map)
        carry_zh = carry_info["name_zh"] if carry_info else carry_en

        # Collect top 4 active Chinese traits on boards in this cluster for live sidebar matching
        traits_zh: list[str] = []
        if trait_zh and trait_zh not in traits_zh:
            traits_zh.append(trait_zh)
        for tr_api, _cnt in bucket["traits"].most_common(6):
            if is_unique_solo_trait(tr_api):
                continue
            tz = lookup_trait(tr_api, trait_map)
            if tz and tz not in traits_zh:
                traits_zh.append(tz)
            if len(traits_zh) >= 4:
                break

        # Infer playstyle from average board level & 3-star low-cost carry ratio
        avg_level = sum(bucket["levels"]) / len(bucket["levels"]) if bucket["levels"] else 8.0
        reroll_ratio = bucket["reroll_hits"] / n
        if reroll_ratio >= 0.45:
            playstyle = "REROLL_6" if avg_level < 7.3 else "REROLL_7"
        elif avg_level >= 8.7:
            playstyle = "FAST_9"
        else:
            playstyle = "FAST_8"

        # Build top 6 most-frequent core units on this board
        core_units = []
        seen_unit_zh: set[str] = set()
        for unit_api, _cnt in bucket["units"].most_common(10):
            u_en = clean_api_token(unit_api)
            u_info = lookup_champ(unit_api, champ_map)
            u_zh = u_info["name_zh"] if u_info else u_en
            if u_zh in seen_unit_zh:
                continue
            seen_unit_zh.add(u_zh)
            u_cost = int(u_info["cost"]) if u_info else int(bucket["unit_costs"].get(unit_api, 3))
            core_units.append({
                "name_zh": u_zh,
                "name_en": u_en,
                "cost": max(1, min(5, u_cost)),
                "aliases": [u_en],
            })
            if len(core_units) >= 6:
                break

        priority_items = [it for it, _ in bucket["items"].most_common(6)]
        if len(priority_items) < 3:
            for fallback_it in ("GuinsoosRageblade", "WarmogsArmor", "InfinityEdge", "BlueBuff"):
                if fallback_it not in priority_items:
                    priority_items.append(fallback_it)
                if len(priority_items) >= 4:
                    break

        low_cost_units = [u["name_zh"] for u in core_units if u["cost"] <= 3][:3]
        early_board = (
            f"前期围绕「{trait_zh}」+ {'/'.join(low_cost_units)} 过渡保血，优先给打工卡穿戴主C成装"
            if low_cost_units
            else f"前期凑「{trait_zh}」低费羁绊+2前排打工稳血，留核心装备给 {carry_zh}"
        )
        positioning_tip = f"高费前排顶第一排吸收伤害，核心主C {carry_zh} 沉底对角位输出，防刺客与群体控制。"

        tempo_rules = (
            {
                "2-1": "前期不按F升人口，优先吃满50金币利息",
                "3-2": "拉6人口卡50利息慢D核心三星",
                "4-2": "三星成型后拉人口补高费羁绊",
            }
            if playstyle.startswith("REROLL")
            else {
                "2-1": "连胜拉人口合通用过渡装，连败控血吃满利息",
                "3-2": "拉6人口补羁绊稳血，血量低于60可小搜",
                "4-2": "拉8人口大搜二星核心锁血，血量健康再考虑上9",
            }
        )

        comp_id = re.sub(r"[^a-z0-9_]+", "_", f"live_{trait_en}_{carry_en}".lower()).strip("_")
        synthesized.append({
            "id": comp_id,
            "name_zh": f"{trait_zh}{carry_zh} ({trait_en} {carry_en})",
            "tier": tier,
            "playstyle": playstyle,
            "traits_zh": traits_zh,
            "core_units": core_units,
            "priority_items": priority_items,
            "early_board": early_board,
            "positioning_tip": positioning_tip,
            "tempo_rules": tempo_rules,
            "live_stats": {
                "sample_boards": n,
                "avg_placement": avp,
                "top4_rate_pct": top4,
                "win_rate_pct": win,
            },
        })

    tier_rank = {"S": 0, "A": 1, "B": 2}
    synthesized.sort(key=lambda c: (tier_rank.get(c["tier"], 1), c["live_stats"]["avg_placement"]))
    return synthesized


def aggregate_riot_matches(
    base_meta: dict,
    matches: list[dict],
    champ_map: dict[str, dict[str, Any]] | None = None,
    trait_map: dict[str, str] | None = None,
    min_boards_to_update: int = 3,
) -> dict[str, Any]:
    """
    Aggregates real Riot TFT-MATCH-V1 match objects into live comp placement stats,
    tier (S/A/B), active Chinese traits_zh, and real BiS priority_items.
    """
    champ_map = champ_map or {}
    trait_map = trait_map or {}
    valid_item_ids = {it["id"] for it in base_meta.get("completed_items", [])}
    comps = base_meta.get("comps", [])

    comp_unit_matchers: dict[str, list[set[str]]] = {}
    for comp in comps:
        unit_groups: list[set[str]] = []
        for u in comp.get("core_units", []):
            g = {u.get("name_en", "").lower(), u.get("name_zh", "").lower()}
            for al in u.get("aliases", []):
                g.add(al.lower())
            g.discard("")
            if g:
                unit_groups.append(g)
        comp_unit_matchers[comp["id"]] = unit_groups

    comp_placements: dict[str, list[int]] = defaultdict(list)
    comp_items: dict[str, Counter] = defaultdict(Counter)
    live_clusters: dict[str, dict[str, Any]] = {}

    total_ranked_boards = 0
    detected_set_numbers: Counter = Counter()

    for match in matches:
        info = match.get("info", {})
        queue_id = info.get("queue_id")
        if queue_id is not None and queue_id != 1100:
            continue
        if info.get("tft_set_number"):
            detected_set_numbers[int(info["tft_set_number"])] += 1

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
            carry_candidates: list[tuple[int, int, str, int, int]] = []

            for u in units:
                cid = str(u.get("character_id", "")).strip()
                clean_en = clean_api_token(cid)
                board_unit_keys.add(clean_en.lower())
                board_unit_keys.add(strip_prefix(cid).lower())
                cinfo = lookup_champ(cid, champ_map)
                if cinfo:
                    board_unit_keys.add(cinfo["name_zh"].lower())

                raw_items = u.get("itemNames") or []
                norm_items = [
                    nid for raw in raw_items
                    if (nid := normalize_riot_item_id(str(raw), valid_item_ids)) is not None
                ]
                board_items.extend(norm_items)

                rarity = int(u.get("rarity", 0) or 0)
                tier_star = int(u.get("tier", 1) or 1)
                cost_est = rarity + 1 if rarity < 4 else (4 if rarity == 4 else 5)
                carry_candidates.append((len(norm_items), cost_est * 10 + tier_star, cid, cost_est, tier_star))

            # 1) Try matching curated comps (count distinct core units, never double-counting EN+ZH aliases)
            best_comp_id = None
            best_overlap = 0
            for cid_key, unit_groups in comp_unit_matchers.items():
                overlap = sum(1 for g in unit_groups if (board_unit_keys & g))
                if overlap > best_overlap:
                    best_overlap = overlap
                    best_comp_id = cid_key

            if best_comp_id is not None and best_overlap >= 2:
                comp_placements[best_comp_id].append(placement)
                for it_id in board_items:
                    comp_items[best_comp_id][it_id] += 1

            # 2) Always build live set clusters (ignore _UniqueTrait solo traits when picking primary cluster trait)
            active_traits = [t for t in p.get("traits", []) if int(t.get("style", 0) or 0) >= 1]
            non_unique_traits = [t for t in active_traits if not is_unique_solo_trait(str(t.get("name", "")))]
            rank_traits = non_unique_traits if non_unique_traits else active_traits
            rank_traits.sort(key=lambda t: (int(t.get("style", 0)), int(t.get("num_units", 0))), reverse=True)
            top_trait_api = str(rank_traits[0]["name"]) if rank_traits else "Flex"

            carry_candidates.sort(reverse=True)
            top_carry_api = carry_candidates[0][2] if carry_candidates else "Carry"
            top_carry_cost = carry_candidates[0][3] if carry_candidates else 4
            top_carry_star = carry_candidates[0][4] if carry_candidates else 2

            cluster_key = f"{clean_api_token(top_trait_api)}_{clean_api_token(top_carry_api)}".lower()
            bucket = live_clusters.setdefault(
                cluster_key,
                {
                    "trait_api": top_trait_api,
                    "carry_api": top_carry_api,
                    "placements": [],
                    "levels": [],
                    "reroll_hits": 0,
                    "units": Counter(),
                    "unit_costs": {},
                    "items": Counter(),
                    "traits": Counter(),
                },
            )
            bucket["placements"].append(placement)
            if p.get("level"):
                bucket["levels"].append(int(p["level"]))
            if top_carry_star >= 3 and top_carry_cost <= 3:
                bucket["reroll_hits"] += 1
            for t in non_unique_traits:
                t_name = str(t.get("name", "")).strip()
                if t_name:
                    bucket["traits"][t_name] += 1
            for u in units:
                u_api = str(u.get("character_id", "")).strip()
                if u_api:
                    bucket["units"][u_api] += 1
                    r = int(u.get("rarity", 0) or 0)
                    bucket["unit_costs"][u_api] = r + 1 if r < 4 else (4 if r == 4 else 5)
            for it_id in board_items:
                bucket["items"][it_id] += 1

    # Update matched curated comps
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

    discovered_comps = 0
    if updated_comps < 3 and total_ranked_boards >= 20:
        synthesized = _synthesize_live_comps(
            live_clusters,
            champ_map=champ_map,
            trait_map=trait_map,
            min_boards=max(3, min_boards_to_update),
            max_comps=12,
        )
        if len(synthesized) >= 5:
            base_meta["comps"] = synthesized
            discovered_comps = len(synthesized)
            if detected_set_numbers:
                live_set_num = detected_set_numbers.most_common(1)[0][0]
                base_meta["set_name"] = f"Set {live_set_num} (Live Challenger Meta)"
    else:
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
        "discovered_comps": discovered_comps,
        "total_clusters": len(live_clusters),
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
    trait_map: dict[str, str] = {}
    try:
        zh_tft = fetch_json(CDRAGON_ZH_TFT_URL, timeout=15)
        champ_map, trait_map, _ = build_cdragon_dictionaries(zh_tft)
        enriched = enrich_aliases_from_cdragon(base_meta, zh_tft)
        print(f"[INFO] CommunityDragon zh_cn loaded ({len(champ_map)} champ keys, {len(trait_map)} trait keys, +{enriched} augment aliases)")
    except Exception as exc:
        print(f"[INFO] Skipped CommunityDragon zh_cn sync ({exc}); using bundled bilingual aliases")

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

            stats = aggregate_riot_matches(
                base_meta,
                fetched_matches,
                champ_map=champ_map,
                trait_map=trait_map,
            )
            print(
                f"[OK] Riot API aggregated {len(fetched_matches)} matches "
                f"({stats['total_ranked_boards']} Challenger/GM boards, "
                f"updated={stats['updated_comps']}, auto_discovered={stats['discovered_comps']}, "
                f"{client.request_count} API calls)"
            )
        except Exception as exc:
            print(f"[WARN] Riot API aggregation skipped due to error ({exc}); keeping curated comp stats")
    else:
        print("[INFO] RIOT_API_KEY not set -> running CommunityDragon + curated meta mode")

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
    print(f"[OK] Synced & verified Patch {base_meta['patch']} ({base_meta.get('set_name')}) -> {OUTPUT_META_PATH}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
