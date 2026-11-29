import importlib.util
import unittest
from pathlib import Path


SCRIPT_PATH = Path(__file__).parents[1] / "scripts" / "release_assets.py"
SPEC = importlib.util.spec_from_file_location("release_assets", SCRIPT_PATH)
RELEASE_ASSETS = importlib.util.module_from_spec(SPEC)
assert SPEC.loader is not None
SPEC.loader.exec_module(RELEASE_ASSETS)


class ReleaseAssetsTest(unittest.TestCase):
    def test_changed_component_uses_expected_name(self) -> None:
        decision = RELEASE_ASSETS.plan_component(
            "app",
            True,
            "20261128094503",
            "",
            {"storage-redirect-x-manager-v20261128094503.apk"},
        )

        self.assertEqual("storage-redirect-x-manager-v20261128094503.apk", decision["name"])
        self.assertEqual("keep", decision["action"])

    def test_changed_component_missing_from_release_is_an_error(self) -> None:
        decision = RELEASE_ASSETS.plan_component("module", True, "2.3.2-ci.9", "", set())

        self.assertEqual("missing", decision["action"])

    def test_unchanged_component_carries_previous_asset(self) -> None:
        url = "https://github.com/o/r/releases/download/ci-build-1/storage.redirect.x-v2.3.2-ci.8.zip"
        decision = RELEASE_ASSETS.plan_component("module", False, "2.3.2-ci.9", url, set())

        self.assertEqual("storage.redirect.x-v2.3.2-ci.8.zip", decision["name"])
        self.assertEqual("carry", decision["action"])

    def test_unchanged_component_already_present_is_kept(self) -> None:
        url = "https://github.com/o/r/releases/download/ci-build-1/storage.redirect.x-v2.3.2-ci.8.zip"
        decision = RELEASE_ASSETS.plan_component(
            "module", False, "2.3.2-ci.9", url, {"storage.redirect.x-v2.3.2-ci.8.zip"}
        )

        self.assertEqual("keep", decision["action"])

    def test_unchanged_component_without_previous_asset_is_absent(self) -> None:
        decision = RELEASE_ASSETS.plan_component("app", False, "2.3.2-ci.9", "", set())

        self.assertEqual("", decision["name"])
        self.assertEqual("absent", decision["action"])

    def test_previous_asset_url_is_read_from_nested_component(self) -> None:
        entry = {
            "app": {"version": "20261128094503", "url": "https://example/download/ci-1/a.apk"},
            "module": {"version": "2.3.2-ci.8"},
        }

        self.assertEqual(
            "https://example/download/ci-1/a.apk",
            RELEASE_ASSETS.previous_asset_url(entry, "app"),
        )
        self.assertEqual("", RELEASE_ASSETS.previous_asset_url(entry, "module"))
        self.assertEqual("", RELEASE_ASSETS.previous_asset_url(None, "app"))

    def test_url_helpers_split_tag_and_name(self) -> None:
        url = "https://github.com/o/r/releases/download/ci-build-42/storage.redirect.x-v2.3.2.zip"

        self.assertEqual("ci-build-42", RELEASE_ASSETS.release_tag_from_url(url))
        self.assertEqual("storage.redirect.x-v2.3.2.zip", RELEASE_ASSETS.asset_name_from_url(url))
        self.assertEqual("", RELEASE_ASSETS.release_tag_from_url(""))
        self.assertEqual("", RELEASE_ASSETS.asset_name_from_url(""))


if __name__ == "__main__":
    unittest.main()
