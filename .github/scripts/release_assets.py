#!/usr/bin/env python3
"""让每个 CI 发布页都同时带 App 与模块两个构件。

单侧发布的轮次只产出被改动那一侧的构件（另一侧的构建 job 直接跳过），于是发布页上
会缺一个文件：用户升级完 App、隔一轮才发模块时，点「查看更新」只会看到一侧。这里在
发布前把上一版发布里未重编那一侧的构件复制到本轮发布，使「一个发布页两个资产」始终
成立——清单里该侧仍然沿用上一版的版本号，指向的却是本轮发布里的这份拷贝。

未重编且上一版也没有该构件（首次发布）时留空，不伪造资产。
"""

from __future__ import annotations

import argparse
import json
import subprocess
import sys
import tempfile
from pathlib import Path

COMPONENTS = ("app", "module")


def component_asset_name(component: str, version: str) -> str:
    """本轮重编时该组件的资产名；与各构建 job 的上传命名保持一致。"""
    if component == "app":
        return f"storage-redirect-x-manager-v{version}.apk"
    return f"storage.redirect.x-v{version}.zip"


def asset_name_from_url(url: str) -> str:
    return url.strip().rsplit("/", 1)[-1] if url.strip() else ""


def release_tag_from_url(url: str) -> str:
    """从 `https://github.com/<owner>/<repo>/releases/download/<tag>/<name>` 取 tag。"""
    parts = url.strip().split("/")
    if "download" in parts:
        index = parts.index("download")
        if index + 1 < len(parts):
            return parts[index + 1]
    return ""


def previous_asset_url(entry: dict | None, component: str) -> str:
    if not isinstance(entry, dict):
        return ""
    nested = entry.get(component)
    if not isinstance(nested, dict):
        return ""
    return str(nested.get("url", "")).strip()


def plan_component(
    component: str,
    changed: bool,
    version: str,
    previous_url: str,
    available: set[str],
) -> dict[str, str]:
    """决定某个组件在本轮发布里的资产。

    返回 ``{"name": ..., "action": ...}``；``action`` 取值：

    - ``keep``：资产已在发布里，无需处理（本轮重编产出，或上一轮已带过）；
    - ``carry``：需要从上一版发布复制过来；
    - ``absent``：没有可用资产（首次发布且该侧未重编），清单里留空。
    """
    if changed:
        name = component_asset_name(component, version)
        return {"name": name, "action": "keep" if name in available else "missing"}
    previous_name = asset_name_from_url(previous_url)
    if not previous_name:
        return {"name": "", "action": "absent"}
    if previous_name in available:
        return {"name": previous_name, "action": "keep"}
    return {"name": previous_name, "action": "carry"}


def run_gh(arguments: list[str]) -> str:
    result = subprocess.run(
        ["gh", *arguments],
        check=False,
        stdout=subprocess.PIPE,
        stderr=subprocess.PIPE,
        text=True,
    )
    if result.returncode != 0:
        raise SystemExit(f"gh {' '.join(arguments)} 失败：{result.stderr.strip()}")
    return result.stdout


def release_assets(repository: str, tag: str) -> set[str]:
    output = run_gh(
        [
            "release",
            "view",
            tag,
            "--repo",
            repository,
            "--json",
            "assets",
            "--jq",
            ".assets[].name",
        ]
    )
    return {line.strip() for line in output.splitlines() if line.strip()}


def carry_asset(repository: str, source_tag: str, target_tag: str, name: str) -> None:
    with tempfile.TemporaryDirectory() as directory:
        run_gh(
            [
                "release",
                "download",
                source_tag,
                "--repo",
                repository,
                "--pattern",
                name,
                "--dir",
                directory,
                "--clobber",
            ]
        )
        path = Path(directory) / name
        if not path.is_file():
            raise SystemExit(f"上一版发布 {source_tag} 里没有资产 {name}，无法复制到 {target_tag}")
        run_gh(
            [
                "release",
                "upload",
                target_tag,
                str(path),
                "--repo",
                repository,
                "--clobber",
            ]
        )


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--repository", required=True)
    parser.add_argument("--release", required=True, help="本轮发布的 tag")
    parser.add_argument("--manifest", default="update.json")
    parser.add_argument("--channel", default="beta")
    parser.add_argument("--app-version", default="")
    parser.add_argument("--module-version", default="")
    parser.add_argument("--app-changed", default="false")
    parser.add_argument("--module-changed", default="false")
    parser.add_argument("--format", choices=("text", "github"), default="text")
    args = parser.parse_args()

    manifest_path = Path(args.manifest)
    previous = None
    if manifest_path.exists():
        manifest = json.loads(manifest_path.read_text(encoding="utf-8"))
        if isinstance(manifest, dict):
            previous = manifest.get(args.channel)

    available = release_assets(args.repository, args.release)
    versions = {"app": args.app_version, "module": args.module_version}
    changed = {"app": args.app_changed == "true", "module": args.module_changed == "true"}

    resolved: dict[str, str] = {}
    for component in COMPONENTS:
        url = previous_asset_url(previous, component)
        decision = plan_component(
            component,
            changed[component],
            versions[component],
            url,
            available,
        )
        if decision["action"] == "missing":
            raise SystemExit(
                f"{component} 构建成功却没有上传 {decision['name']}，本轮发布不完整"
            )
        if decision["action"] == "carry":
            source_tag = release_tag_from_url(url)
            # 同一轮重跑时目标就是来源，资产本来就在，不必再下载一遍。
            if source_tag and source_tag != args.release:
                print(
                    f"::notice::从 {source_tag} 复制 {decision['name']} 到 {args.release}",
                    file=sys.stderr,
                )
                try:
                    carry_asset(args.repository, source_tag, args.release, decision["name"])
                except SystemExit as error:
                    # 复制失败不该把整轮发布卡死：发布页少一个构件的观感问题，
                    # 比「构建全绿却发不出去」轻得多。用 warning 留在 Actions 里可追踪。
                    print(f"::warning::未能复制 {decision['name']}：{error}", file=sys.stderr)
                    resolved[component] = ""
                    continue
        if decision["action"] == "absent":
            print(
                f"::notice::{component} 本轮未重编且没有可沿用的构件，发布页只会有已构建的一侧",
                file=sys.stderr,
            )
        resolved[component] = decision["name"]

    lines = "".join(f"{name}_asset={value}\n" for name, value in resolved.items())
    if args.format == "github":
        sys.stdout.write(lines)
    else:
        for name, value in resolved.items():
            print(f"{name}: {value or '<无>'}")


if __name__ == "__main__":
    main()
