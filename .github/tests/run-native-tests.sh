#!/usr/bin/env bash
set -euo pipefail

artifacts="${1:?missing native artifacts directory}"
abi="${2:?missing module ABI}"
case "$abi" in arm64-v8a|x86_64) ;; *) echo "Unsupported ABI: $abi" >&2; exit 1 ;; esac
export MSYS_NO_PATHCONV=1 MSYS2_ARG_CONV_EXCL="*"
if command -v cygpath >/dev/null 2>&1; then artifacts=$(cygpath -am "$artifacts"); fi
exec python3 .github/tests/run-zn-stage.py "$artifacts" "$abi" --output "${SRT_ARTIFACT_DIR:-$artifacts/../zn-results}"
