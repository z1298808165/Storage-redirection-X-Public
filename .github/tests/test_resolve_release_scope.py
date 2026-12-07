import importlib.util
import unittest
from pathlib import Path


SCRIPT_PATH = Path(__file__).parents[1] / "scripts" / "resolve_release_scope.py"
SPEC = importlib.util.spec_from_file_location("resolve_release_scope", SCRIPT_PATH)
RESOLVE = importlib.util.module_from_spec(SPEC)
assert SPEC.loader is not None
SPEC.loader.exec_module(RESOLVE)


class ChangeComponentTest(unittest.TestCase):
    def test_restore_resources_have_two_consumers(self):
        for paths in (["assets/zygisk_module/restore/srx-restore.sh"], ["assets/zygisk_module/restore/new.sh", "docs/old.md"]):
            self.assertEqual("both", RESOLVE.resolve_scope(paths))
            self.assertEqual({"validate_app":"true","validate_flow":"true","device_smoke":"false"}, RESOLVE.validation_outputs(paths, "both"))

    def test_app_paths(self) -> None:
        for path in (
            "app/src/main/java/org/srx/manager/MainActivity.kt",
            "gradle/libs.versions.toml",
            "build.gradle.kts",
        ):
            self.assertEqual("app", RESOLVE.change_component(path), path)

    def test_module_paths(self) -> None:
        for path in (
            "src/daemon.rs",
            "native/CMakeLists.txt",
            "vendor/lsplant/src/hook.cc",
            "Cargo.toml",
            "assets/zygisk_module/service.sh",
        ):
            self.assertEqual("module", RESOLVE.change_component(path), path)

    def test_pipeline_and_docs_do_not_trigger_builds(self) -> None:
        for path in (
            ".github/workflows/ci.yml",
            "docs/build-process.md",
            "scripts/build-local-app.ps1",
            "README.md",
            "update.json",
        ):
            self.assertIn(RESOLVE.change_component(path), ("other", "ignore"), path)

    def test_unknown_path_falls_back_to_both(self) -> None:
        self.assertEqual("both", RESOLVE.resolve_scope(["something-new/file.xyz"]))


class ResolveScopeTest(unittest.TestCase):
    def test_single_component_changes(self) -> None:
        self.assertEqual("app", RESOLVE.resolve_scope(["app/foo.kt"]))
        self.assertEqual("module", RESOLVE.resolve_scope(["src/daemon.rs"]))

    def test_both_components_changed(self) -> None:
        self.assertEqual("both", RESOLVE.resolve_scope(["app/foo.kt", "src/daemon.rs"]))

    def test_docs_only_needs_no_build(self) -> None:
        self.assertEqual("none", RESOLVE.resolve_scope(["docs/a.md", ".github/workflows/ci.yml"]))

    def test_update_manifest_is_ignored(self) -> None:
        self.assertEqual("none", RESOLVE.resolve_scope(["update.json"]))

    def test_empty_diff_is_none(self) -> None:
        self.assertEqual("none", RESOLVE.resolve_scope([]))


class TrailerTest(unittest.TestCase):
    def test_trailer_overrides_paths(self) -> None:
        message = "修复(CI)：调整\n\n变更：x\nRelease-Scope: module\n"
        self.assertEqual("module", RESOLVE.parse_trailer(message))

    def test_invalid_trailer_is_ignored(self) -> None:
        self.assertIsNone(RESOLVE.parse_trailer("变更：x\nRelease-Scope: everything\n"))

    def test_missing_trailer(self) -> None:
        self.assertIsNone(RESOLVE.parse_trailer("修复：只改文档\n"))

    def test_docs_and_memory_only_change_does_not_build(self) -> None:
        self.assertEqual(
            "none", RESOLVE.resolve_scope(["docs/build-process.md", ".vscode/settings.json"])
        )
        self.assertEqual("none", RESOLVE.resolve_scope(["README.md", "assets/logo.png"]))

    def test_root_tooling_files_do_not_trigger_a_build(self) -> None:
        self.assertEqual("none", RESOLVE.resolve_scope([".gitignore", ".githooks/pre-commit"]))
        self.assertEqual("none", RESOLVE.resolve_scope(["state.json", "NOTES.md"]))

    def test_gradle_wrapper_belongs_to_app_and_cargo_config_to_module(self) -> None:
        self.assertEqual("app", RESOLVE.resolve_scope(["gradlew", "keystore.properties.example"]))
        self.assertEqual("module", RESOLVE.resolve_scope([".cargo/config.toml"]))

    def test_validation_is_independent_of_publication(self) -> None:
        for path, expected in (
            ("tests/native-unit/cursor_dir_snapshot.rs", ("none", "false", "true")),
            ("tests/storage-redirect-test/app/src/androidTest/Preview.kt", ("none", "false", "true")),
            ("app/src/androidTest/ExportTest.kt", ("none", "true", "true")),
            ("patches/aosp/provider.patch", ("none", "false", "false")),
            (".github/scripts/package_module.sh", ("module", "false", "true")),
            ("java_src/org/srx/hook/Hooker.java", ("module", "true", "true")),
        ):
            scope = RESOLVE.resolve_scope([path])
            checks = RESOLVE.validation_outputs([path], scope)
            self.assertEqual(expected, (scope, checks["validate_app"], checks["validate_flow"]), path)
        self.assertEqual("true", RESOLVE.validation_outputs(["src/daemon.rs"], "none")["validate_flow"])

    def test_zero_before_sha_falls_back_to_single_commit(self) -> None:
        self.assertTrue(RESOLVE.is_zero_ref("0" * 40))
        self.assertFalse(RESOLVE.is_zero_ref("86f078f3aaaa"))

    def test_scope_outputs_map_to_booleans(self) -> None:
        self.assertEqual(
            {"scope": "both", "app_changed": "true", "module_changed": "true"},
            RESOLVE.scope_outputs("both"),
        )
        self.assertEqual(
            {"scope": "app", "app_changed": "true", "module_changed": "false"},
            RESOLVE.scope_outputs("app"),
        )
        self.assertEqual(
            {"scope": "none", "app_changed": "false", "module_changed": "false"},
            RESOLVE.scope_outputs("none"),
        )


if __name__ == "__main__":
    unittest.main()
