import importlib.util
import unittest
from pathlib import Path


ROOT = Path(__file__).resolve().parents[2]
SCRIPT_PATH = ROOT / ".github" / "scripts" / "merge_release_notes.py"
SPEC = importlib.util.spec_from_file_location("merge_release_notes", SCRIPT_PATH)
MERGE_RELEASE_NOTES = importlib.util.module_from_spec(SPEC)
assert SPEC.loader is not None
SPEC.loader.exec_module(MERGE_RELEASE_NOTES)


PREVIOUS = """## CI 构建更新日志

- 当前版本：`2.3.2-ci.19`

## 模块更新

### 修复了什么问题
- 旧模块说明。

## App 更新

### 增加了什么功能
- 旧 App 说明。
"""

CURRENT_MODULE_ONLY = """## CI 构建更新日志

- 当前版本：`2.3.2-ci.20`

## 模块更新

### 修复了什么问题
- 新模块说明。

**完整变更对比**: https://github.com/example/repo/compare/a...b
"""

CURRENT_APP_ONLY = """## CI 构建更新日志

- 当前版本：`2.3.2-ci.20`

## App 更新

### 修复了什么问题
- 新 App 说明。
"""


class MergeReleaseNotesTest(unittest.TestCase):
    def test_module_only_release_inherits_app_section(self) -> None:
        merged = MERGE_RELEASE_NOTES.carry_release_notes(
            PREVIOUS,
            CURRENT_MODULE_ONLY,
            app_changed=False,
            module_changed=True,
        )
        self.assertIn("## 模块更新", merged)
        self.assertIn("新模块说明", merged)
        self.assertIn("## App 更新", merged)
        self.assertIn("旧 App 说明", merged)
        self.assertNotIn("旧模块说明", merged)
        self.assertIn("compare/a...b", merged)

    def test_app_only_release_inherits_module_section(self) -> None:
        merged = MERGE_RELEASE_NOTES.carry_release_notes(
            PREVIOUS,
            CURRENT_APP_ONLY,
            app_changed=True,
            module_changed=False,
        )
        self.assertIn("新 App 说明", merged)
        self.assertIn("## 模块更新", merged)
        self.assertIn("旧模块说明", merged)
        self.assertNotIn("旧 App 说明", merged)

    def test_both_components_changed_do_not_inherit(self) -> None:
        merged = MERGE_RELEASE_NOTES.carry_release_notes(
            PREVIOUS,
            CURRENT_MODULE_ONLY,
            app_changed=True,
            module_changed=True,
        )
        self.assertIn("新模块说明", merged)
        self.assertNotIn("旧 App 说明", merged)
        self.assertNotIn("旧模块说明", merged)

    def test_ci_workflow_wires_carry_before_release_publish(self) -> None:
        workflow = (ROOT / ".github" / "workflows" / "ci.yml").read_text(encoding="utf-8")
        carry = workflow.index("merge_release_notes.py")
        publish = workflow.index("Publish CI build release")
        self.assertLess(carry, publish)
        self.assertIn("--app-changed \"$APP_CHANGED\"", workflow)
        self.assertIn("--module-changed \"$MODULE_CHANGED\"", workflow)


if __name__ == "__main__":
    unittest.main()
