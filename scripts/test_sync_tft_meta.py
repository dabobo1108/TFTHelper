#!/usr/bin/env python3
"""
Unit tests for scripts/sync_tft_meta.py verifying:
1. Riot TFT_Item_* -> app completed_items ID mapping
2. High-elo Riot Match-v1 aggregation math (AVP, Top-4 rate, Win rate, Tier, BiS items)
3. Strict integrity gate pass on aggregated output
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
        # Simulate 4 Challenger ranked matches where Pentakill Mordekaiser places 1, 2, 1, 4 (AVP=2.0, Top4=100%, Win=50%)
        # and Choreographer Ahri places 6, 7, 5, 6 (AVP=6.0 -> Tier B)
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
        self.assertIn("TitansResolve", morde["priority_items"])

        ahri = by_id["choreographer_ahri"]
        self.assertEqual(ahri["tier"], "B")
        self.assertEqual(ahri["live_stats"]["avg_placement"], 6.0)
        self.assertEqual(ahri["live_stats"]["top4_rate_pct"], 0.0)

        # Verify integrity gate still passes cleanly
        ok, reason = sync.validate_meta(self.meta)
        self.assertTrue(ok, reason)


if __name__ == "__main__":
    unittest.main()
