#!/bin/sh
# 阶段 0/1 探测：在 CI（能访问 googlesource + 有 NDK）上确认 Android 17 的自建 bionic 地基可行性。
# 只读探测，不产出 ROM/APK，不推送。结果写入 $GITHUB_STEP_SUMMARY 和 stdout。
set -u

BASE="https://android.googlesource.com/platform"
SUMMARY="${GITHUB_STEP_SUMMARY:-/dev/stdout}"

say() { printf '%s\n' "$*" | tee -a "$SUMMARY"; }

say "## Android 17 自建 bionic 地基探测"

# 1) 探测 bionic 的 android-17 tag
say ""
say "### 1. bionic android-17 tags"
TAGS=$(git ls-remote --tags "$BASE/bionic" 2>/dev/null \
    | grep -oE 'refs/tags/android-1[67]\.[0-9.]+_r[0-9]+' \
    | grep -oE 'android-1[67][^/]*$' | sort -V | tail -20)
if [ -z "$TAGS" ]; then
    say "!! git ls-remote 未返回 tag（可能网络或协议问题），改用 +refs JSON"
    TAGS=$(curl -sS --retry 3 --max-time 120 "$BASE/bionic/+refs?format=JSON" 2>/dev/null \
        | grep -oE 'refs/tags/android-1[67]\.[0-9.]+_r[0-9]+' | sort -V | tail -20)
fi
if [ -n "$TAGS" ]; then
    say '```'
    say "$TAGS"
    say '```'
    A17TAG=$(printf '%s\n' "$TAGS" | grep '^android-17' | tail -1)
    say "选中 Android 17 tag: **${A17TAG:-<无>}**"
else
    A17TAG=""
    say "!! 仍拿不到 tag 列表"
fi

# 2) 抓 linker.cpp 看 Android 17 的 get_ld_config_file_path / do_dlopen 结构
say ""
say "### 2. Android 17 linker.cpp 补丁锚点"
if [ -n "$A17TAG" ]; then
    curl -sS --retry 3 --max-time 180 "$BASE/bionic/+/$A17TAG/linker/linker.cpp?format=TEXT" \
        -o /tmp/a17_linker_b64 2>/dev/null
    if [ -s /tmp/a17_linker_b64 ]; then
        base64 -d /tmp/a17_linker_b64 > /tmp/a17_linker.cpp 2>/dev/null
        say "linker.cpp 字节数: $(wc -c < /tmp/a17_linker.cpp)"
        say ""
        say "get_ld_config_file_path 片段:"
        say '```cpp'
        grep -n -A28 'get_ld_config_file_path' /tmp/a17_linker.cpp | head -40 | tee -a "$SUMMARY"
        say '```'
        say ""
        say "命名空间/FD 相关符号:"
        say '```'
        grep -nE 'find_loaded_library_by_soname|get_caller_namespace|USE_LIBRARY_FD|g_anonymous_namespace|anonymous_namespace' /tmp/a17_linker.cpp | head -20 | tee -a "$SUMMARY"
        say '```'
    else
        say "!! linker.cpp 下载失败"
    fi
else
    say "!! 无 A17 tag，跳过"
fi

# 3) NDK 环境与编译目标
say ""
say "### 3. NDK 环境"
say "ANDROID_HOME=$ANDROID_HOME"
say "ANDROID_NDK_LATEST_HOME=$ANDROID_NDK_LATEST_HOME"
NDKDIR=$(find "$ANDROID_HOME/ndk" "$ANDROID_NDK_LATEST_HOME" -maxdepth 1 -type d -name '[0-9]*' 2>/dev/null | sort -V | tail -1)
say "选中 NDK: ${NDKDIR:-<无>}"
if [ -n "$NDKDIR" ]; then
    CLANG="$NDKDIR/toolchains/llvm/prebuilt/linux-x86_64/bin/clang"
    if [ -x "$CLANG" ]; then
        "$CLANG" --version | head -1 | tee -a "$SUMMARY"
        say "android37 目标可达性:"
        "$CLANG" --target=aarch64-linux-android37 --print-libgcc-file-name 2>&1 | tee -a "$SUMMARY"
        say "libc++_static:"
        ls -la "$NDKDIR/toolchains/llvm/prebuilt/linux-x86_64/sysroot/usr/lib/aarch64-linux-android/libc++_static.a" 2>&1 | tee -a "$SUMMARY"
    else
        say "!! clang 不可执行: $CLANG"
    fi
fi

say ""
say "### 结论"
if [ -n "$A17TAG" ] && [ -n "$NDKDIR" ]; then
    say "Android 17 tag 与 NDK 均具备，阶段 1 编译链可行。"
else
    say "关键前提缺失，见上方 !! 标记。"
fi
