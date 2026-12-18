"""核对关闭重定向时的原图 fd 兜底链路。"""

import re
import sys
from pathlib import Path


def verified(result: str, log: str, provider: str) -> bool:
    callers = re.findall(
        r"^PASS \[mediastore_open_typed_collection\][^\n]* caller_uid=(\d+) caller_pid=(\d+)\b",
        result,
        re.M,
    )
    if len(callers) != 1:
        return False
    uid, pid = callers[0]
    thread_re = re.compile(
        rf"^\S+\s+\S+\s+{int(provider)}\s+(\d+)\s+[IW]\s+SRX\s*: (.*)$", re.M
    )
    target_re = re.compile(
        r"^java open target=\S+#openTypedAssetFile\([^)]*\) "
        rf"caller_uid={uid} caller_pid={pid} redirect_enabled=false "
        r"args=\[uri=content://media/external/file,"
    )
    pending: set[str] = set()
    fallback = False
    backup_failure = False
    for thread, message in thread_re.findall(log):
        if message.startswith("java open target="):
            pending.discard(thread)
            if target_re.match(message):
                pending.add(thread)
            continue
        if thread not in pending:
            continue
        if message.startswith("java open fallback reason=original_fd_fallback"):
            fallback = True
        elif message.startswith("java open result source=original_fd_fallback"):
            fallback = True
        elif message.startswith("java open backup failure ") and "Failed to fetch original file descriptor" in message:
            backup_failure = True
    return fallback and not backup_failure


if __name__ == "__main__":
    result_path, log_path, provider_pid = sys.argv[1:]
    sys.exit(
        0
        if verified(
            Path(result_path).read_text(encoding="utf-8-sig"),
            Path(log_path).read_text(encoding="utf-8-sig"),
            provider_pid,
        )
        else "Missing redirect-disabled original fd fallback for the fixture caller"
    )