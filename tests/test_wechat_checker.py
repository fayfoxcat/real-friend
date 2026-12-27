import json
import logging
import tempfile
import unittest
from pathlib import Path

import check_wechat_friends as cwf


class TestWeChatFriendChecker(unittest.TestCase):
    def test_validate_transfer_amount(self) -> None:
        self.assertEqual(cwf.validate_transfer_amount(" 0.01 "), "0.01")
        self.assertEqual(cwf.validate_transfer_amount("1"), "1")
        self.assertEqual(cwf.validate_transfer_amount("12.34"), "12.34")
        for bad in ("0", "0.00", "-0.01", "0.001", "abc", "", "1.2.3"):
            with self.assertRaises(ValueError, msg=f"Should reject {bad!r}"):
                cwf.validate_transfer_amount(bad)

    def test_parse_bounds_and_xml(self) -> None:
        r = cwf.parse_bounds("[10,20][110,220]")
        self.assertIsNotNone(r)
        self.assertEqual((r.width, r.height, r.center), (100, 200, (60, 120)))
        self.assertIsNone(cwf.parse_bounds("invalid"))

        xml = (
            '<hierarchy rotation="0">'
            '<node text="通讯录" content-desc="" resource-id="" class="android.widget.TextView" '
            'package="com.tencent.mm" clickable="true" enabled="true" selected="false" bounds="[400,100][600,180]" />'
            "</hierarchy>"
        )
        els = cwf.parse_ui_xml(xml)
        self.assertEqual(len(els), 1)
        self.assertEqual(els[0].text, "通讯录")

    def test_result_store_atomic_persistence_and_dirty_recovery(self) -> None:
        logger = logging.getLogger("test_store")
        with tempfile.TemporaryDirectory() as td:
            paths_cfg = {
                "output_dir": td,
                "deleted_list_file": str(Path(td) / "del.txt"),
                "results_csv_file": str(Path(td) / "res.csv"),
                "results_json_file": str(Path(td) / "res.json"),
                "checkpoint_file": str(Path(td) / "ckpt.json"),
                "debug_xml_dir": str(Path(td) / "debug"),
            }
            # Dirty checkpoint must not crash load_checkpoint
            Path(paths_cfg["checkpoint_file"]).write_text("{broken json", encoding="utf-8")
            store = cwf.ResultStore(paths_cfg, device_info={"model": "unit"}, config_snapshot={})
            store.load_checkpoint(logger)
            self.assertEqual(len(store.records), 0)

            ident = cwf.FriendIdentity(display_name="张三", wechat_id="wxid_z3")
            # Error record replaced by subsequent DELETED record
            store.add_record(
                ident,
                cwf.CheckRecord(
                    friend_id=ident.friend_id,
                    display_name=ident.display_name,
                    wechat_id=ident.wechat_id,
                    status=cwf.CheckStatus.ERROR.value,
                    evidence="timeout",
                    checked_at="2026-12-27 18:00:00",
                    attempts=3,
                    error_detail="err",
                ),
            )
            self.assertEqual(store.summary_counts()[cwf.CheckStatus.ERROR.value], 1)

            store.add_record(
                ident,
                cwf.CheckRecord(
                    friend_id=ident.friend_id,
                    display_name=ident.display_name,
                    wechat_id=ident.wechat_id,
                    status=cwf.CheckStatus.DELETED.value,
                    evidence="你不是收款方好友",
                    checked_at="2026-12-27 18:01:00",
                    attempts=1,
                ),
            )
            counts = store.summary_counts()
            self.assertEqual(counts[cwf.CheckStatus.ERROR.value], 0)
            self.assertEqual(counts[cwf.CheckStatus.DELETED.value], 1)
            self.assertEqual(counts["总计"], 1)

            # Verify no lingering .tmp files
            tmp_files = list(Path(td).glob("*.tmp"))
            self.assertEqual(tmp_files, [])

            # Reload from disk
            store2 = cwf.ResultStore(paths_cfg, device_info={"model": "unit"}, config_snapshot={})
            store2.load_checkpoint(logger)
            self.assertEqual(len(store2.records), 1)
            self.assertIn(ident.unique_key, store2.processed_keys)
            data = json.loads(Path(paths_cfg["results_json_file"]).read_text(encoding="utf-8"))
            self.assertEqual(len(data["deleted_friends"]), 1)


if __name__ == "__main__":
    unittest.main()
