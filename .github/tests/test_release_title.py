"""发布标题拼接规则：两侧版本写实际值，括号只说明本轮动了哪一侧。"""

import subprocess
import sys
import unittest
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parents[1] / "scripts"))

from release_title import build_release_title, version_from_asset  # noqa: E402

APP_ASSET = "storage-redirect-x-manager-v20261130020148.apk"
MODULE_ASSET = "storage.redirect.x-v2.3.2-ci.10.zip"
SCRIPT = Path(__file__).resolve().parents[1] / "scripts" / "release_title.py"


class ReleaseTitleTest(unittest.TestCase):
    def test_app_only_keeps_carried_module_version(self) -> None:
        # 只改 App：模块写它沿用的版本，标题不再声称模块是新一轮的 ci.N。
        title = build_release_title("20261130020148", "2.3.2-ci.10", True, False)
        self.assertEqual(
            "Storage Redirect X · App 20261130020148 · 模块 v2.3.2-ci.10（本次：App 更新）",
            title,
        )

    def test_module_only_keeps_carried_app_version(self) -> None:
        title = build_release_title("20261129161346", "2.3.2-ci.11", False, True)
        self.assertEqual(
            "Storage Redirect X · App 20261129161346 · 模块 v2.3.2-ci.11（本次：模块更新）",
            title,
        )

    def test_both_sides_changed(self) -> None:
        title = build_release_title("20261130020148", "2.3.2-ci.11", True, True)
        self.assertEqual(
            "Storage Redirect X · App 20261130020148 · 模块 v2.3.2-ci.11（本次：App 与模块更新）",
            title,
        )

    def test_missing_side_is_omitted_without_claiming_it(self) -> None:
        # 构件复制失败时该侧没有资产：标题不写这一侧，也不能声称「模块更新」。
        title = build_release_title("20261130020148", "", True, True)
        self.assertEqual("Storage Redirect X · App 20261130020148（本次：App 更新）", title)

    def test_version_parsed_from_asset_names(self) -> None:
        self.assertEqual("20261130020148", version_from_asset(APP_ASSET, "app"))
        self.assertEqual("2.3.2-ci.10", version_from_asset(MODULE_ASSET, "module"))
        self.assertEqual("", version_from_asset("something-else.apk", "app"))

    def test_cli_emits_github_output(self) -> None:
        result = subprocess.run(
            [
                sys.executable,
                str(SCRIPT),
                "--app-asset",
                APP_ASSET,
                "--module-asset",
                MODULE_ASSET,
                "--app-changed",
                "true",
                "--module-changed",
                "false",
                "--format",
                "github",
            ],
            check=True,
            capture_output=True,
            text=True,
        )
        self.assertEqual(
            "release_title=Storage Redirect X · App 20261130020148 · "
            "模块 v2.3.2-ci.10（本次：App 更新）\n",
            result.stdout,
        )


if __name__ == "__main__":
    unittest.main()
