import importlib.util
import sys
import unittest
from pathlib import Path


SCRIPTS_DIR = Path(__file__).parents[1] / "scripts"
sys.path.insert(0, str(SCRIPTS_DIR))


def load_script(name: str):
    path = SCRIPTS_DIR / f"{name}.py"
    spec = importlib.util.spec_from_file_location(name, path)
    module = importlib.util.module_from_spec(spec)
    assert spec.loader is not None
    sys.modules[spec.name] = module
    spec.loader.exec_module(module)
    return module


CHANGELOG = load_script("generate_changelog")
RELEASE_NOTES = load_script("validate_release_notes")


class GenerateChangelogTest(unittest.TestCase):
    def test_summary_input_removes_machine_review_trailers(self) -> None:
        text = CHANGELOG.summary_input(
            "修复：隔离 pending 状态",
            "变更：只处理被重定向的调用方。\n"
            "AI-Review-Summary: 机器审核内容\n"
            "验证：通过构建。",
        )
        self.assertIn("只处理被重定向的调用方", text)
        self.assertIn("通过构建", text)
        self.assertNotIn("机器审核内容", text)

    def test_commit_body_fields_are_used_as_user_facing_summary(self) -> None:
        body = """变更：仅对启用重定向的调用方登记 pending 目标。
范围：MediaStore 重定向写入；系统调用保持原始提交语义。
限制：不改变查询路径过滤。
验证：已完成构建检查。"""
        fields = CHANGELOG.parse_body_fields(body)
        commit = CHANGELOG.CommitInfo(
            sha="abc123456789",
            subject="修复(MediaProvider)：隔离 pending 状态",
            body=body,
            fields=fields,
        )
        self.assertEqual(fields["变更"], "仅对启用重定向的调用方登记 pending 目标。")
        self.assertIn("系统调用保持原始提交语义", CHANGELOG.user_summary(commit))
        self.assertIn("不改变查询路径过滤", CHANGELOG.user_summary(commit))
        self.assertNotIn("已完成构建检查", CHANGELOG.user_summary(commit))

    def test_release_scope_trailer_is_not_part_of_the_user_summary(self) -> None:
        # `Release-Scope:` 紧跟字段行时会被当成字段续行吞进用户说明（ci.10 实测：
        # 「更新弹窗不再出现多余的下载按钮 Release-Scope: both。」），必须按机器字段过滤。
        body = """用户影响：更新弹窗不再出现多余的下载按钮
范围：更新弹窗界面
Release-Scope: both

验证：gradlew spotlessCheck 通过。"""
        fields = CHANGELOG.parse_body_fields(body)
        self.assertEqual("更新弹窗不再出现多余的下载按钮", fields["用户影响"])
        self.assertNotIn("Release-Scope", " ".join(fields.values()))

    def test_collect_analysis_binds_entries_to_commit_files(self) -> None:
        commit = CHANGELOG.CommitInfo(
            sha="abc123456789",
            subject="修复：隔离 pending 状态",
            body="变更：仅对重定向调用方登记目标。",
            fields={"变更": "仅对重定向调用方登记目标。"},
        )
        original = CHANGELOG.commit_changed_files
        CHANGELOG.commit_changed_files = lambda _commit: ["src/daemon.rs"]
        try:
            analysis = CHANGELOG.collect_analysis("release", ["src/daemon.rs"], [commit])
        finally:
            CHANGELOG.commit_changed_files = original
        item = analysis["module"]["fixed"][0]
        self.assertEqual(item["text"], "仅对重定向调用方登记目标")
        self.assertEqual(item["files"], ["src/daemon.rs"])

    def test_collect_analysis_deduplicates_same_summary_across_components(self) -> None:
        commit = CHANGELOG.CommitInfo(
            sha="abc123456789",
            subject="修复：固定共享宿主挂载顺序",
            body="用户影响：避免应用先打开重定向沙盒中的旧文件。",
            fields={"用户影响": "避免应用先打开重定向沙盒中的旧文件。"},
        )
        original = CHANGELOG.commit_changed_files
        CHANGELOG.commit_changed_files = lambda _commit: [
            "src/daemon_mount.rs",
            ".github/tests/test_scenario_consistency.py",
        ]
        try:
            analysis = CHANGELOG.collect_analysis(
                "ci",
                ["src/daemon_mount.rs", ".github/tests/test_scenario_consistency.py"],
                [commit],
            )
        finally:
            CHANGELOG.commit_changed_files = original
        self.assertEqual(len(analysis["module"]["fixed"]), 1)
        # CI/测试/文档类路径不再进入任何组件的日志。
        self.assertNotIn("other", analysis)

    def test_summary_key_ignores_spacing_and_terminal_punctuation(self) -> None:
        self.assertEqual(
            CHANGELOG.summary_key("固定共享宿主挂载顺序。"),
            CHANGELOG.summary_key("固定 共享宿主挂载顺序；"),
        )

    def test_ci_summary_omits_scope_and_limit_metadata(self) -> None:
        # CI 构建日志面向测试用户：范围与限制是排查用的提交元数据，拼进条目
        # 会把每条拉长一倍（2.2.0-ci.1 实测 5491 字符，大半是这类内容）。
        body = """变更：仅对启用重定向的调用方登记 pending 目标。
范围：MediaStore 重定向写入。
限制：不改变查询路径过滤。"""
        commit = CHANGELOG.CommitInfo(
            sha="abc123456789",
            subject="修复(MediaProvider)：隔离 pending 状态",
            body=body,
            fields=CHANGELOG.parse_body_fields(body),
        )
        ci_summary = CHANGELOG.user_summary(commit, "ci")
        self.assertEqual(ci_summary, "仅对启用重定向的调用方登记 pending 目标")
        release_summary = CHANGELOG.user_summary(commit, "release")
        self.assertIn("适用范围：MediaStore 重定向写入", release_summary)
        self.assertIn("限制：不改变查询路径过滤", release_summary)

    def test_ci_mode_omits_process_commits(self) -> None:
        commit = CHANGELOG.CommitInfo(
            sha="abc123456789",
            subject="测试：场景38判据改为拓扑无关",
            body="变更：只调整测试判据。",
            fields={"变更": "只调整测试判据。"},
        )
        original = CHANGELOG.commit_changed_files
        CHANGELOG.commit_changed_files = lambda _commit: [".github/tests/x.sh"]
        try:
            analysis = CHANGELOG.collect_analysis("ci", [".github/tests/x.sh"], [commit])
        finally:
            CHANGELOG.commit_changed_files = original
        self.assertFalse(any(items for sections in analysis.values() for items in sections.values()))

    def test_ci_mode_enforces_global_item_cap(self) -> None:
        analysis = {
            "module": {section: [{"text": f"m{i}{section}", "files": ["src/a.rs"]} for i in range(12)] for section in CHANGELOG.SECTIONS},
            "app": {section: [{"text": f"a{i}{section}", "files": ["app/b.kt"]} for i in range(12)] for section in CHANGELOG.SECTIONS},
            "other": {section: [{"text": f"o{i}{section}", "files": ["docs/c.md"]} for i in range(12)] for section in CHANGELOG.SECTIONS},
        }
        CHANGELOG.limit_analysis(analysis, "ci")
        total = sum(len(items) for sections in analysis.values() for items in sections.values())
        self.assertEqual(total, CHANGELOG.MAX_CI_TOTAL_ITEMS)
        # 全局截断按组件优先级：模块条目全部保留，其它组件先被裁掉。
        self.assertEqual(len(analysis["other"]["notes"]), 0)
        self.assertGreater(len(analysis["module"]["fixed"]), 0)

    def test_process_only_commit_is_omitted_from_release(self) -> None:
        commit = CHANGELOG.CommitInfo(
            sha="abc123456789",
            subject="CI：统一 workflow 条件",
            body="变更：只调整测试工作流条件。",
            fields={"变更": "只调整测试工作流条件。"},
        )
        original = CHANGELOG.commit_changed_files
        CHANGELOG.commit_changed_files = lambda _commit: [".github/workflows/ci.yml"]
        try:
            analysis = CHANGELOG.collect_analysis("release", [".github/workflows/ci.yml"], [commit])
        finally:
            CHANGELOG.commit_changed_files = original
        self.assertFalse(any(analysis[component][section] for component in analysis for section in CHANGELOG.SECTIONS))

    def test_workflows_consume_commit_descriptions_without_model_calls(self) -> None:
        ci = (Path(__file__).parents[2] / ".github/workflows/ci.yml").read_text(encoding="utf-8")
        release = (Path(__file__).parents[2] / ".github/workflows/release.yml").read_text(encoding="utf-8")
        for workflow in (ci, release):
            self.assertIn("generate_changelog.py", workflow)
            self.assertNotIn("actions/ai-inference", workflow)
            self.assertNotIn("COPILOT_PAT", workflow)
            self.assertNotIn("prompt-output", workflow)
            self.assertNotIn("analysis-file", workflow)
        # 正式 Release 优先采用 AI Agent 审查后的 docs/release-notes 覆盖正文，
        # 并必须经过 validate_release_notes.py 校验；CI 构建正文不得使用覆盖。
        self.assertIn('RELEASE_NOTES="docs/release-notes/v${VERSION}.md"', release)
        self.assertIn("validate_release_notes.py", release)
        self.assertNotIn('RELEASE_NOTES="docs/release-notes', ci)

    def test_credit_fields_are_parsed_separately_from_verification(self) -> None:
        body = """变更：开机守卫改为连续两次失败才停用。
验证：三个脚本 sh -n 通过。
思路来源：上游 PR Kindness-Kismet/Storage-redirection-X-Public#66
贡献者：People-11（https://github.com/People-11）"""
        fields = CHANGELOG.parse_body_fields(body)
        self.assertEqual(fields["贡献者"], "People-11（https://github.com/People-11）")
        self.assertIn("Kindness-Kismet/Storage-redirection-X-Public#66", fields["思路来源"])
        # 致谢字段是独立条目，不能被上一个字段吞掉。
        self.assertNotIn("People-11", fields["验证"])
        self.assertNotIn("思路来源", fields["验证"])

    def test_credits_are_rendered_as_dedicated_section(self) -> None:
        commit = CHANGELOG.CommitInfo(
            sha="abc123456789",
            subject="修复(守护)：开机守卫连续两次失败才停用",
            body="贡献者：People-11\n思路来源：上游 PR #66",
            fields={"贡献者": "People-11", "思路来源": "上游 PR #66"},
        )
        credits = CHANGELOG.collect_credits([commit, commit], "ci")
        self.assertEqual(len(credits), 1)
        self.assertEqual(credits[0], "感谢 People-11，来源：上游 PR #66")
        analysis = {component: {section: [] for section in CHANGELOG.SECTIONS} for component in ("module", "app")}
        analysis["module"]["fixed"] = [{"text": "修复保存问题", "files": ["src/a.rs"]}]
        markdown = CHANGELOG.render_analysis("release", "1.2.58", "v1.2.57", "abc123456789", analysis, credits)
        self.assertIn("### 致谢", markdown)
        self.assertIn("感谢 People-11，来源：上游 PR #66", markdown)
        self.assertEqual(RELEASE_NOTES.validation_errors(markdown, "1.2.58"), [])

    def test_ensure_credits_keeps_handwritten_section(self) -> None:
        import tempfile

        markdown = "# Storage Redirect X v1.2.58\n\n## 模块更新\n\n### 修复了什么问题\n\n- 修复保存问题。\n\n### 致谢\n\n- 感谢 People-11。\n"
        with tempfile.TemporaryDirectory() as directory:
            path = Path(directory) / "changelog.md"
            path.write_text(markdown, encoding="utf-8")
            CHANGELOG.ensure_credits(path, "release")
            self.assertEqual(path.read_text(encoding="utf-8"), markdown)

    def test_credit_links_become_markdown_links(self) -> None:
        # `名称（URL）` 写法会让 GitHub 自动链接把后面的全角标点并进 URL，点开跳错地址。
        commit = CHANGELOG.CommitInfo(
            sha="abc123456789",
            subject="修复(守护)：开机守卫连续两次失败才停用",
            body="贡献者：People-11（https://github.com/People-11）\n思路来源：上游",
            fields={"贡献者": "People-11（https://github.com/People-11）", "思路来源": "上游"},
        )
        credits = CHANGELOG.collect_credits([commit], "release")
        self.assertEqual(credits, ["感谢 [People-11](https://github.com/People-11)，来源：上游"])

    def test_credit_links_keep_markdown_links_and_wrap_bare_urls(self) -> None:
        self.assertEqual(
            CHANGELOG.markdown_credit_links("感谢 [People-11](https://github.com/People-11)"),
            "感谢 [People-11](https://github.com/People-11)",
        )
        self.assertEqual(
            CHANGELOG.markdown_credit_links("来源：https://github.com/LSPosed/LSPosed"),
            "来源：[https://github.com/LSPosed/LSPosed](https://github.com/LSPosed/LSPosed)",
        )
        # 没有贡献者、只有裸 URL 来源时同样要生成链接，不能留成裸地址；
        # `仓库.git@<sha>` 这种锁依赖写法本身点不开，要指向提交页。
        credits = CHANGELOG.collect_credits(
            [
                CHANGELOG.CommitInfo(
                    sha="abc123456789",
                    subject="修复：同步上游判据",
                    body="",
                    fields={"上游来源": "https://github.com/LSPosed/LSPlant.git@6ac2280d8d88e14f0864c26ac97c1dc96713bde1"},
                )
            ],
            "ci",
        )
        self.assertEqual(
            credits,
            [
                "来源：[https://github.com/LSPosed/LSPlant.git@6ac2280d8d88e14f0864c26ac97c1dc96713bde1]"
                "(https://github.com/LSPosed/LSPlant/commit/6ac2280d8d88e14f0864c26ac97c1dc96713bde1)"
            ],
        )

    def test_release_notes_validator_accepts_final_result_sections(self) -> None:
        markdown = """# Storage Redirect X v1.2.58

## 模块更新

### 修复了什么问题

- 修复文件保存和路径映射问题。

### 功能变化

- 调整配置默认行为。
"""
        self.assertEqual(RELEASE_NOTES.validation_errors(markdown, "1.2.58"), [])

    def test_release_notes_validator_rejects_process_details(self) -> None:
        markdown = """# Storage Redirect X v1.2.58

## 其它更新

### 其它

- 消除 warnings。
- 移除文件跟踪。
- CI 第三次尝试修复失败后回退。

### 提交列表

- `abc1234` 第一次尝试修复。
"""
        errors = RELEASE_NOTES.validation_errors(markdown, "1.2.58")
        self.assertTrue(any("warning" in error for error in errors))
        self.assertTrue(any("文件跟踪" in error for error in errors))
        self.assertTrue(any("尝试" in error for error in errors))
        self.assertTrue(any("CI" in error for error in errors))
        self.assertTrue(any("提交列表" in error for error in errors))


if __name__ == "__main__":
    unittest.main()
