"""按本轮发布里两个构件的实际版本拼发布标题。

背景：CI 的检测版本（`2.3.2-ci.N`）走的是模块线，单侧发布时未重编的一侧沿用上一版构件，
标题若直接写 `CI Build <检测版本>`，就会出现「标题说 ci.11、模块资产其实是 ci.10」这种错位。
所以标题一律从**已解析出的资产名**取两侧真实版本，括号只说明本轮动了哪一侧。

用法（workflow 内）：

    python .github/scripts/release_title.py \
        --app-asset storage-redirect-x-manager-v20261130020148.apk \
        --module-asset storage.redirect.x-v2.3.2-ci.10.zip \
        --app-changed true --module-changed false --format github
"""

from __future__ import annotations

import argparse
import re
import sys

BRAND = "Storage Redirect X"
APP_ASSET_PATTERN = re.compile(r"^storage-redirect-x-manager-v(?P<version>.+)\.apk$")
MODULE_ASSET_PATTERN = re.compile(r"^storage\.redirect\.x-v(?P<version>.+)\.zip$")


def version_from_asset(name: str, component: str) -> str:
    """从资产名取该构件自己的版本；名字不合规范时返回空串（标题里就不写这一侧）。"""

    pattern = APP_ASSET_PATTERN if component == "app" else MODULE_ASSET_PATTERN
    match = pattern.match((name or "").strip())
    return match.group("version") if match else ""


def build_release_title(
    app_version: str,
    module_version: str,
    app_changed: bool,
    module_changed: bool,
) -> str:
    """拼标题：两侧版本写实际值，括号写本轮动了哪一侧。"""

    parts = [BRAND]
    if app_version:
        parts.append(f"App {app_version}")
    if module_version:
        parts.append(f"模块 v{module_version}")

    # 只有构件确实存在的一侧才写进「本次」括号，避免出现「模块更新」却看不到模块版本。
    updated: list[str] = []
    if app_changed and app_version:
        updated.append("App")
    if module_changed and module_version:
        updated.append("模块")

    title = " · ".join(parts)
    if len(updated) == 2:
        label = "App 与模块更新"
    elif updated == ["App"]:
        label = "App 更新"
    elif updated == ["模块"]:
        label = "模块更新"
    else:
        label = ""
    return f"{title}（本次：{label}）" if label else title


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--app-asset", default="", help="本轮发布里的 APK 资产名")
    parser.add_argument("--module-asset", default="", help="本轮发布里的模块 ZIP 资产名")
    parser.add_argument("--app-changed", default="false")
    parser.add_argument("--module-changed", default="false")
    parser.add_argument(
        "--app-version",
        default="",
        help="资产名缺省时直接给版本（两边都不用解析资产名时使用）",
    )
    parser.add_argument("--module-version", default="")
    parser.add_argument("--format", choices=("text", "github"), default="text")
    args = parser.parse_args()

    app_version = args.app_version.strip() or version_from_asset(args.app_asset, "app")
    module_version = args.module_version.strip() or version_from_asset(args.module_asset, "module")
    title = build_release_title(
        app_version,
        module_version,
        app_changed=args.app_changed == "true",
        module_changed=args.module_changed == "true",
    )
    if not title:
        raise SystemExit("无法确定发布标题：两侧都没有可用的版本信息")
    if args.format == "github":
        sys.stdout.write(f"release_title={title}\n")
    else:
        print(title)


if __name__ == "__main__":
    main()
