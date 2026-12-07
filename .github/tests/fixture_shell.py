"""Select a shell that shares the fixture's working directory and arguments."""

import os
from pathlib import Path
import shutil


def fixture_bash():
    if os.name == "nt":
        git = shutil.which("git")
        if git:
        # Windows 的 Git 从 cmd 或 bin 暴露入口，选择配套的 Bash 和工具。
            candidate = Path(git).resolve().parent.parent / "bin" / "bash.exe"
            if candidate.is_file():
                return str(candidate)
    return shutil.which("bash")
