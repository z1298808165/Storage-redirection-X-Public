#!/usr/bin/env python3
"""把上一版未重编组件的日志分区带入本轮 CI Release 正文。"""

from __future__ import annotations

import argparse
import json
import sys
from pathlib import Path

# 脚本可能通过绝对路径加载，显式把同目录加入模块搜索路径。
sys.path.insert(0, str(Path(__file__).resolve().parent))
from update_manifest import compose_release_notes


def parse_bool(value: str) -> bool:
    normalized = value.strip().lower()
    if normalized in ("1", "true", "yes", "on"):
        return True
    if normalized in ("0", "false", "no", "off"):
        return False
    raise argparse.ArgumentTypeError(f"无法解析布尔值：{value}")


def carry_release_notes(
    previous_notes: str,
    current_notes: str,
    *,
    app_changed: bool,
    module_changed: bool,
) -> str:
    carried: set[str] = set()
    if not app_changed:
        carried.add("App 更新")
    if not module_changed:
        carried.add("模块更新")
    return compose_release_notes(previous_notes, current_notes, carried)


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--manifest", default="update.json")
    parser.add_argument("--channel", default="beta")
    parser.add_argument("--current", required=True, type=Path)
    parser.add_argument("--output", type=Path)
    parser.add_argument("--app-changed", required=True, type=parse_bool)
    parser.add_argument("--module-changed", required=True, type=parse_bool)
    args = parser.parse_args()

    manifest_path = Path(args.manifest)
    manifest_data = json.loads(manifest_path.read_text(encoding="utf-8"))
    previous = manifest_data.get(args.channel)
    previous_notes = ""
    if isinstance(previous, dict):
        previous_notes = str(previous.get("releaseNotes", "")).strip()

    current_notes = args.current.read_text(encoding="utf-8")
    merged = carry_release_notes(
        previous_notes,
        current_notes,
        app_changed=args.app_changed,
        module_changed=args.module_changed,
    )
    (args.output or args.current).write_text(merged, encoding="utf-8")


if __name__ == "__main__":
    main()
