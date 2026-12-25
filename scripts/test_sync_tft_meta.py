#!/usr/bin/env python3
"""
Unit tests for scripts/sync_tft_meta.py verifying:
1. Riot TFT_Item_* -> app completed_items ID mapping
2. High-elo Riot Match-v1 aggregation math on curated comps (AVP, Top-4 rate, Win rate, Tier, BiS items)
3. Cross-Set automatic live meta comp discovery + Set 19 suffix/variant normalization & _UniqueTrait filtering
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

    def test_clean_api_token_strips_set19_suffixes_and_variants(self):
        self.assertEqual(sync.clean_api_token("TFT19_Yorick19"), "Yorick")
        self.assertEqual(sync.clean_api_token("TFTSet19_Yorick19"), "Yorick")
        self.assertEqual(sync.clean_api_token("TFTSet19_Seraphine19_Indie"), "Seraphine")
        self.assertEqual(sync.clean_api_token("TFTSet19_19_Ahri"), "Ahri")
        self.assertEqual(sync.clean_api_token("TFTSet19_Swiftstriker19"), "Swiftstriker")
        self.assertEqual(sync.clean_api_token("TFT_Set19_Olaf19"), "Olaf")
        self.assertEqual(sync.clean_api_token("TFT19_Seraphine19_Indie"), "Seraphine")
        self.assertEqual(sync.clean_api_token("TFT_19_Ahri"), "Ahri")
        self.assertEqual(sync.clean_api_token("Set19_Swiftstriker19"), "Swiftstriker")
        self.assertTrue(sync.is_unique_solo_trait("Set19_Garen19_UniqueTrait"))
        self.assertFalse(sync.is_unique_solo_trait("Set19_Swiftstriker19"))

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
                                {"character_id": "TFT19_Mordekaiser19", "rarity": 3, "tier": 2,
                                 "itemNames": ["TFT_Item_Bloodthirster", "TFT_Item_TitansResolve", "TFT_Item_WarmogsArmor"]},
                                {"character_id": "TFT19_Viego19", "rarity": 3, "tier": 2,
                                 "itemNames": ["TFT_Item_SteraksGage"]},
                                {"character_id": "TFT19_Karthus19", "rarity": 3, "tier": 2,
                                 "itemNames": ["TFT_Item_SpearOfShojin"]},
                            ],
                            "traits": [{"name": "Set19_Pentakill19", "style": 3, "num_units": 5}],
                        },
                        {
                            "placement": placements_ahri[idx],
                            "level": 8,
                            "units": [
                                {"character_id": "TFT_19_Ahri", "rarity": 3, "tier": 2,
                                 "itemNames": ["TFT_Item_BlueBuff", "TFT_Item_JeweledGauntlet", "TFT_Item_RabadonsDeathcap"]},
                                {"character_id": "TFT19_Neeko19", "rarity": 2, "tier": 2,
                                 "itemNames": ["TFT_Item_IonicSpark"]},
                            ],
                            "traits": [{"name": "Set19_Choreographer19", "style": 2, "num_units": 4}],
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

    def test_set19_auto_discovery_resolves_chinese_ignores_unique_traits_and_emits_traits_zh(self):
        archetypes = [
            ("Set19_Swiftstriker19", "Set19_Garen19_UniqueTrait", "TFT19_Yorick19", "TFT19_Olaf19",
             ["TFT_Item_Bloodthirster", "TFT_Item_TitansResolve", "TFT_Item_WarmogsArmor"], [1, 2, 2, 3, 4]),
            ("Set19_SeaSong19", "Set19_TwistedFate19_UniqueTrait", "TFT19_Seraphine19_Indie", "TFT19_Sona19",
             ["TFT_Item_SpearOfShojin", "TFT_Item_JeweledGauntlet", "TFT_Item_IonicSpark"], [1, 1, 3, 4, 2]),
            ("Set19_Jazz19", None, "TFT19_Lucian19", "TFT19_Bard19",
             ["TFT_Item_InfinityEdge", "TFT_Item_LastWhisper", "TFT_Item_GargoyleStoneplate"], [2, 3, 3, 4, 5]),
            ("Set19_Heartsteel19", None, "TFT19_Ezreal19", "TFT19_Sett19",
             ["TFT_Item_BlueBuff", "TFT_Item_InfinityEdge", "TFT_Item_RedBuff"], [3, 4, 4, 5, 6]),
            ("Set19_Virtuosos19", None, "TFT19_Caitlyn19", "TFT19_Taric19",
             ["TFT_Item_GuinsoosRageblade", "TFT_Item_EdgeOfNight", "TFT_Item_Bloodthirster"], [2, 2, 4, 6, 5]),
        ]
        # Note: CDragon keys use clean lowercase names without "19" suffixes
        champ_map = {
            "yorick": {"name_zh": "约里克", "name_en": "Yorick", "cost": 5},
            "olaf": {"name_zh": "奥拉夫", "name_en": "Olaf", "cost": 1},
            "seraphine": {"name_zh": "萨勒芬妮", "name_en": "Seraphine", "cost": 3},
            "sona": {"name_zh": "娑娜", "name_en": "Sona", "cost": 5},
            "lucian": {"name_zh": "卢锡安", "name_en": "Lucian", "cost": 5},
            "bard": {"name_zh": "巴德", "name_en": "Bard", "cost": 3},
            "ezreal": {"name_zh": "伊泽瑞尔", "name_en": "Ezreal", "cost": 4},
            "sett": {"name_zh": "瑟提", "name_en": "Sett", "cost": 3},
            "caitlyn": {"name_zh": "凯特琳", "name_en": "Caitlyn", "cost": 4},
            "taric": {"name_zh": "塔里克", "name_en": "Taric", "cost": 4},
        }
        trait_map = {
            "swiftstriker": "迅击鼓手",
            "seasong": "海之歌",
            "jazz": "爵士乐",
            "heartsteel": "心之钢",
            "virtuosos": "主唱",
        }

        # Clear curated comps to force auto-discovery path
        self.meta["comps"] = []
        mock_matches = []
        for match_idx in range(5):
            participants = []
            for trait_api, unique_api, carry_api, tank_api, items, pls in archetypes:
                tr_list = [{"name": trait_api, "style": 3, "num_units": 5}]
                if unique_api:
                    # Give unique trait style=4 to verify it is still ignored as primary cluster trait!
                    tr_list.append({"name": unique_api, "style": 4, "num_units": 1})
                participants.append({
                    "placement": pls[match_idx],
                    "level": 8,
                    "units": [
                        {"character_id": carry_api, "rarity": 3, "tier": 2, "itemNames": items[:2]},
                        {"character_id": tank_api, "rarity": 2, "tier": 2, "itemNames": items[2:]},
                    ],
                    "traits": tr_list,
                })
            mock_matches.append({"info": {"queue_id": 1100, "tft_set_number": 19, "participants": participants}})

        stats = sync.aggregate_riot_matches(self.meta, mock_matches, champ_map=champ_map, trait_map=trait_map)
        self.assertEqual(stats["total_ranked_boards"], 25)
        self.assertEqual(stats["discovered_comps"], 5)

        names = [c["name_zh"] for c in self.meta["comps"]]
        self.assertTrue(any("迅击鼓手约里克" in nm for nm in names), f"Unexpected names: {names}")
        self.assertTrue(any("海之歌萨勒芬妮" in nm for nm in names), f"Unexpected names: {names}")
        self.assertFalse(any("UniqueTrait" in nm or "19" in nm for nm in names), f"Dirty suffix leaked: {names}")
        for comp in self.meta["comps"]:
            self.assertTrue(len(comp.get("traits_zh", [])) >= 1, f"Missing traits_zh on {comp['id']}")

        ok, reason = sync.validate_meta(self.meta)
        self.assertTrue(ok, reason)


if __name__ == "__main__":
    unittest.main()
