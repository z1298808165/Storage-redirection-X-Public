#!/usr/bin/env bash
# 重新生成全部 eBPF 指令块（18 条程序 × 2 个架构）。
#
# 为什么要用脚本：每个程序要取哪些寄存器、是否读 dirfd，全靠编译期宏；
# 手敲 36 条命令必然会错（历史上就错过多：arm64 的 path-only 变体套用过
# x86_64 下标、renameat 漏传第二路径）。改 events.c 后只跑这一个脚本即可。
#
# 用法：ANDROID_NDK=/path/to/ndk ./build.sh
set -euo pipefail

: "${ANDROID_NDK:?请先设置 ANDROID_NDK（NDK 根目录）}"
# prebuilt 目录按宿主平台选择（Windows 上重新生成时用 windows-x86_64）。
case "$(uname -s)" in
    Linux) PREBUILT=linux-x86_64 ;;
    Darwin) PREBUILT=darwin-x86_64 ;;
    MINGW*|MSYS*|CYGWIN*) PREBUILT=windows-x86_64 ;;
    *) echo "无法识别的宿主平台: $(uname -s)" >&2; exit 1 ;;
esac
CLANG="$ANDROID_NDK/toolchains/llvm/prebuilt/$PREBUILT/bin/clang"
OBJCOPY="$ANDROID_NDK/toolchains/llvm/prebuilt/$PREBUILT/bin/llvm-objcopy"

cd "$(dirname "$0")"

build() { # arch name kind + 额外宏
    arch=$1; name=$2; kind=$3; shift 3
    "$CLANG" -target bpf -O2 "$@" -DKIND="$kind" -c events.c -o "ev_${name}_${arch}.o"
    "$OBJCOPY" -O binary --only-section=.text "ev_${name}_${arch}.o" "ev_${name}_${arch}.bin"
    rm -f "ev_${name}_${arch}.o"
}

for arch in arm64 x86_64; do
    if [ "$arch" = arm64 ]; then
        # pt_regs 指针在 x0；openat=(x0 dfd, x1 name, x2 flags)；renameat2=(x3 新名, x2 新 dfd)
        P=(-DPTREGS_ARG=0 -DDFD_ARG=0 -DFNAME_ARG=1 -DFLAGS_ARG=2)
        R=(-DPTREGS_ARG=0 -DDFD_ARG=0 -DFNAME_ARG=1 -DFLAGS_ARG=2 -DPATH2_ARG=3 -DDFD2_ARG=2)
        # path-only syscall：路径直接在第 0 个寄存器，没有 dirfd
        D=(-DPTREGS_ARG=0 -DFNAME_ARG=0 -DDFD_NONE)
        D2=(-DPTREGS_ARG=0 -DFNAME_ARG=0 -DDFD_NONE -DPATH2_ARG=1)
        L=(-DPTREGS_ARG=0 -DFNAME_ARG=3 -DDFD_ARG=2)   # linkat: newname=x3, newdfd=x2
        S=(-DPTREGS_ARG=0 -DFNAME_ARG=2 -DDFD_ARG=1)   # symlinkat: linkpath=x2, newdfd=x1
        RT=(-DRET_ARG=0)   # kretprobe 返回值在 x0
    else
        P=(-DPTREGS_ARG=14 -DDFD_ARG=14 -DFNAME_ARG=13 -DFLAGS_ARG=12)
        R=(-DPTREGS_ARG=14 -DDFD_ARG=14 -DFNAME_ARG=13 -DFLAGS_ARG=12 -DPATH2_ARG=7 -DDFD2_ARG=12)
        D=(-DPTREGS_ARG=14 -DFNAME_ARG=14 -DDFD_NONE)
        D2=(-DPTREGS_ARG=14 -DFNAME_ARG=14 -DDFD_NONE -DPATH2_ARG=13)
        L=(-DPTREGS_ARG=14 -DFNAME_ARG=7 -DDFD_ARG=12)
        S=(-DPTREGS_ARG=14 -DFNAME_ARG=12 -DDFD_ARG=13)
        RT=(-DRET_ARG=10)  # kretprobe 返回值在 rax（r15..di 布局第 10 项）
    fi

    build "$arch" openat    1  "${P[@]}"
    build "$arch" openat2   3  "${P[@]}"
    build "$arch" unlinkat  2  "${P[@]}"
    build "$arch" renameat2 4  "${R[@]}"
    build "$arch" renameat  10 "${R[@]}"
    build "$arch" fchmodat  12 "${P[@]}"
    build "$arch" fchownat  13 "${P[@]}"
    build "$arch" utimensat 14 "${P[@]}"
    build "$arch" unlink    7  "${D[@]}"
    build "$arch" rmdir     8  "${D[@]}"
    build "$arch" truncate  15 "${D[@]}"
    build "$arch" rename    11 "${D2[@]}"
    build "$arch" linkat    16 "${L[@]}"
    build "$arch" symlinkat 17 "${S[@]}"
    # mkdir/mkdirat 用入口+返回配对探针（见 events.c 头注释）：
    # KENTRY 暂存事件到 inflight map，KRET 读真实返回值后上送。
    build "$arch" mkdirat_kentry 6 "${P[@]}" -DKENTRY
    build "$arch" mkdirat_kret   6 "${RT[@]}" -DKRET
    build "$arch" mkdir_kentry   9 "${D[@]}" -DKENTRY
    build "$arch" mkdir_kret     9 "${RT[@]}" -DKRET
done

echo "已生成 $(( $(ls ev_*_arm64.bin | wc -l) + $(ls ev_*_x86_64.bin | wc -l) )) 个指令块"
