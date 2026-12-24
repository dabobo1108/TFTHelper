#!/usr/bin/env python3
"""
Unit tests for scripts/sync_tft_meta.py verifying:
1. Riot TFT_Item_* -> app completed_items ID mapping
2. High-elo Riot Match-v1 aggregation math on curated comps (AVP, Top-4 rate, Win rate, Tier, BiS items)
3. Cross-Set automatic live meta comp discovery (e.g. Set 16 live boards auto-synthesizing Top comps)
4. Strict integrity gate pass on all outputs
"""

import json
import unittest
from pathlib import Path
import sys

SCRIPT_DIR = Path(__file__).resolve().parent
sys.path.insert(0, str(SCRIPT_DIR))

import sync_tft_meta as sync  # noqa: E402


class SyncTftMetaTest(unittest.TestCase):
    def setUp(self):
        self.meta = json.loads(sync.DEFAULT_META_PATH.read_text(encoding="utf-8"))

    def test_riot_item_normalization(self):
        valid = {it["id"] for it in self.meta["completed_items"]}
        self.assertEqual(sync.normalize_riot_item_id("TFT_Item_Bloodthirster", valid), "Bloodthirster")
        self.assertEqual(sync.normalize_riot_item_id("TFT_Item_MadredsBloodrazor", valid), "GiantSlayer")
        self.assertEqual(sync.normalize_riot_item_id("TFT_Item_SpectralGauntlet", valid), "Evenshroud")
        self.assertEqual(sync.normalize_riot_item_id("TFT_Item_BlueBuff", valid), "BlueBuff")
        self.assertIsNone(sync.normalize_riot_item_id("TFT_Item_UnknownRadiant", valid))

    def test_aggregate_riot_matches_updates_avp_tier_and_items(self):
        mock_matches = []
        placements_morde = [1, 2, 1, 4]
        placements_ahri = [6, 7, 5, 6]

        for idx in range(4):
            mock_matches.append({
                "info": {
                    "queue_id": 1100,
                    "participants": [
                        {
                            "placement": placements_morde[idx],
                            "level": 8,
                            "units": [
                                {"character_id": "TFT19_Mordekaiser", "rarity": 3, "tier": 2,
                                 "itemNames": ["TFT_Item_Bloodthirster", "TFT_Item_TitansResolve", "TFT_Item_WarmogsArmor"]},
                                {"character_id": "TFT19_Viego", "rarity": 3, "tier": 2,
                                 "itemNames": ["TFT_Item_SteraksGage"]},
                                {"character_id": "TFT19_Karthus", "rarity": 3, "tier": 2,
                                 "itemNames": ["TFT_Item_SpearOfShojin"]},
                            ],
                            "traits": [{"name": "Set19_Pentakill", "style": 3, "num_units": 5}],
                        },
                        {
                            "placement": placements_ahri[idx],
                            "level": 8,
                            "units": [
                                {"character_id": "TFT19_Ahri", "rarity": 3, "tier": 2,
                                 "itemNames": ["TFT_Item_BlueBuff", "TFT_Item_JeweledGauntlet", "TFT_Item_RabadonsDeathcap"]},
                                {"character_id": "TFT19_Neeko", "rarity": 2, "tier": 2,
                                 "itemNames": ["TFT_Item_IonicSpark"]},
                            ],
                            "traits": [{"name": "Set19_Choreographer", "style": 2, "num_units": 4}],
                        },
                    ],
                }
            })

        stats = sync.aggregate_riot_matches(self.meta, mock_matches, min_boards_to_update=3)
        self.assertEqual(stats["total_ranked_boards"], 8)
        self.assertEqual(stats["updated_comps"], 2)

        by_id = {c["id"]: c for c in self.meta["comps"]}
        morde = by_id["pentakill_mordekaiser"]
        self.assertEqual(morde["tier"], "S")
        self.assertEqual(morde["live_stats"]["avg_placement"], 2.0)
        self.assertEqual(morde["live_stats"]["top4_rate_pct"], 100.0)
        self.assertEqual(morde["live_stats"]["win_rate_pct"], 50.0)
        self.assertIn("Bloodthirster", morde["priority_items"])

        ahri = by_id["choreographer_ahri"]
        self.assertEqual(ahri["tier"], "B")
        self.assertEqual(ahri["live_stats"]["avg_placement"], 6.0)

        ok, reason = sync.validate_meta(self.meta)
        self.assertTrue(ok, reason)

    def test_cross_set_auto_discovery_builds_live_comps(self):
        # Simulate 5 different live Set 16 archetypes (5 boards each = 25 boards) with zero overlap with Set 19 curated comps
        archetypes = [
            ("Set16_Arcanist", "TFT16_Lux", "TFT16_Swain", ["TFT_Item_BlueBuff", "TFT_Item_JeweledGauntlet", "TFT_Item_WarmogsArmor"], [1, 2, 2, 3, 4]),
            ("Set16_Sniper", "TFT16_Caitlyn", "TFT16_Braum", ["TFT_Item_InfinityEdge", "TFT_Item_LastWhisper", "TFT_Item_GargoyleStoneplate"], [2, 3, 3, 4, 5]),
            ("Set16_Bruiser", "TFT16_Vi", "TFT16_Sett", ["TFT_Item_Bloodthirster", "TFT_Item_SteraksGage", "TFT_Item_TitansResolve"], [1, 1, 3, 5, 4]),
            ("Set16_Invoker", "TFT16_Orianna", "TFT16_Taric", ["TFT_Item_SpearOfShojin", "TFT_Item_RabadonsDeathcap", "TFT_Item_Redemption"], [3, 4, 4, 5, 6]),
            ("Set16_Duelist", "TFT16_Yasuo", "TFT16_Shen", ["TFT_Item_GuinsoosRageblade", "TFT_Item_EdgeOfNight", "TFT_Item_Bloodthirster"], [2, 2, 4, 6, 5]),
        ]
        champ_map = {
            "tft16_lux": {"name_zh": "拉克丝", "name_en": "Lux", "cost": 4},
            "tft16_swain": {"name_zh": "斯维因", "name_en": "Swain", "cost": 4},
            "tft16_caitlyn": {"name_zh": "凯特琳", "name_en": "Caitlyn", "cost": 4},
            "tft16_braum": {"name_zh": "布隆", "name_en": "Braum", "cost": 4},
            "tft16_vi": {"name_zh": "蔚", "name_en": "Vi", "cost": 4},
            "tft16_sett": {"name_zh": "瑟提", "name_en": "Sett", "cost": 5},
            "tft16_orianna": {"name_zh": "奥莉安娜", "name_en": "Orianna", "cost": 4},
            "tft16_taric": {"name_zh": "塔里克", "name_en": "Taric", "cost": 4},
            "tft16_yasuo": {"name_zh": "亚索", "name_en": "Yasuo", "cost": 3},
            "tft16_shen": {"name_zh": "慎", "name_en": "Shen", "cost": 3},
        }
        trait_map = {
            "set16_arcanist": "法师",
            "set16_sniper": "狙神",
            "set16_bruiser": "格斗家",
            "set16_invoker": "神谕者",
            "set16_duelist": "决斗大师",
        }

        mock_matches = []
        for match_idx in range(5):
            participants = []
            for trait_api, carry_api, tank_api, items, pls in archetypes:
                participants.append({
                    "placement": pls[match_idx],
                    "level": 8,
                    "units": [
                        {"character_id": carry_api, "rarity": 3, "tier": 2, "itemNames": items[:2]},
                        {"character_id": tank_api, "rarity": 3, "tier": 2, "itemNames": items[2:]},
                    ],
                    "traits": [{"name": trait_api, "style": 3, "num_units": 6}],
                })
            mock_matches.append({"info": {"queue_id": 1100, "tft_set_number": 16, "participants": participants}})

        stats = sync.aggregate_riot_matches(self.meta, mock_matches, champ_map=champ_map, trait_map=trait_map)
        self.assertEqual(stats["total_ranked_boards"], 25)
        self.assertEqual(stats["discovered_comps"], 5)
        self.assertIn("Set 16", self.meta["set_name"])
        self.assertTrue(any("拉克丝" in c["name_zh"] for c in self.meta["comps"]))

        ok, reason = sync.validate_meta(self.meta)
        self.assertTrue(ok, reason)


if __name__ == "__main__":
    unittest.main()
