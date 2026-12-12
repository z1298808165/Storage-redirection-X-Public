#!/bin/sh
# 由 build-local-module.ps1 在 WSL 内调用：解析 Linux 侧 SDK/NDK 后执行 cargo。
# 独立成脚本是为了避免长内联命令经 wsl.exe/PowerShell 多层转义后被截断。
set -eu

ndk_version="$1"
clang_prefix="$2"
linker_env="$3"
shift 3

sdk="${ANDROID_SDK_ROOT:-${ANDROID_HOME:-}}"
if [ -z "$sdk" ] && [ -d /opt/android-sdk ]; then
  sdk=/opt/android-sdk
fi
if [ -z "$sdk" ]; then
  echo "ANDROID_HOME/ANDROID_SDK_ROOT not set in WSL" >&2
  exit 1
fi

ndk="$sdk/ndk/$ndk_version"
clang="$ndk/toolchains/llvm/prebuilt/linux-x86_64/bin/$clang_prefix"
if [ ! -x "$clang" ]; then
  echo "Android NDK $ndk_version not found in WSL SDK: $clang" >&2
  exit 1
fi

# `wsl.exe --exec` 不走登录 shell，cargo 通常只在 ~/.cargo/bin 里。
# 同时补齐系统工具目录：cmake/ninja/java 在非登录 shell 下可能不在默认 PATH。
PATH="$HOME/.cargo/bin:/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin"
# LSPlant 的 CMakeLists 固定要求 4.5.1；本机工具链常装在 /opt 下。
if [ -d /opt/cmake-4.5.1/bin ]; then
  PATH="/opt/cmake-4.5.1/bin:$PATH"
fi
export PATH
exec env ANDROID_HOME="$sdk" ANDROID_SDK_ROOT="$sdk" \
  ANDROID_NDK_HOME="$ndk" ANDROID_NDK_ROOT="$ndk" \
  "$linker_env=$clang" "$@"
