import shutil
import tempfile
import unittest
from pathlib import Path

import pwsh_case_driver


ROOT = Path(__file__).resolve().parents[2]
PWSH = shutil.which("pwsh")


@unittest.skipUnless(PWSH, "需要 pwsh 验证本地冷启动策略")
class LocalFreshAppPolicyTest(unittest.TestCase):
    def test_policy_matches_ci_matrix_and_keeps_explicit_overrides(self):
        source = (ROOT / ".github/tests/run-storage-redirect-scenarios.ps1").read_text(
            encoding="utf-8-sig"
        )
        start = "function Resolve-LocalFreshAppPolicy {"
        end = "function Test-FreshAppEnabled {"
        policy = source[source.index(start) : source.index(end, source.index(start))]
        base = r'''
$ErrorActionPreference = 'Stop'
$script:DefaultFreshAppScenarios = @("1", "2", "29", "32", "33")
$script:FreshAppPerCase = $false
$script:FreshAppScenarios = @()
''' + policy

        cases = (
            ("sdk35-default", 35, None, None, False, (), False),
            ("sdk36-default", 36, None, None, False, (), False),
            ("sdk37-default", 37, None, None, True, ("1", "2", "29", "32", "33"), False),
            ("sdk36-full-fresh-env", 36, "1", None, True, (), False),
            ("sdk37-scenario-override", 37, None, "9,17", True, ("9", "17"), False),
            ("sdk37-reuse-override", 37, "0", "1", False, ("1",), False),
            ("sdk35-parameter-full-fresh", 35, None, None, True, (), True),
        )

        with tempfile.TemporaryDirectory(prefix="srx-fresh-policy-") as directory:
            entries = []
            for (
                name,
                sdk,
                fresh_env,
                scenarios_env,
                expected_case,
                expected_scenarios,
                parameter_fresh,
            ) in cases:
                env_lines = [
                    "Remove-Item Env:SRT_FRESH_APP_PER_CASE -ErrorAction SilentlyContinue",
                    "Remove-Item Env:SRT_FRESH_APP_SCENARIOS -ErrorAction SilentlyContinue",
                ]
                if fresh_env is not None:
                    env_lines.append(f"$env:SRT_FRESH_APP_PER_CASE = '{fresh_env}'")
                if scenarios_env is not None:
                    env_lines.append(f"$env:SRT_FRESH_APP_SCENARIOS = '{scenarios_env}'")
                parameter_text = "$true" if parameter_fresh else "$false"
                expected_list = ", ".join(repr(value) for value in expected_scenarios)
                tail = "\n".join(
                    env_lines
                    + [
                        f"Resolve-LocalFreshAppPolicy -Sdk {sdk} -ForceFreshAppPerCase {parameter_text}",
                        f"if ($script:FreshAppPerCase -ne ${str(expected_case).lower()}) {{ throw 'per_case mismatch' }}",
                        f"$expectedScenarios = @({expected_list})",
                        "if (($script:FreshAppScenarios -join ',') -ne ($expectedScenarios -join ',')) { throw 'scenarios mismatch' }",
                    ]
                )
                script = pwsh_case_driver.write_case_script(
                    directory, f"{name}.ps1", base + "\n" + tail + "\n"
                )
                entries.append({"name": name, "script": script})

            results = pwsh_case_driver.run_pwsh_cases(entries, PWSH)
            for name, result in results.items():
                with self.subTest(name=name):
                    self.assertEqual(0, result.returncode, result.stderr)


if __name__ == "__main__":
    unittest.main()
