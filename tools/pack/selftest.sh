#!/usr/bin/env bash
# TideBox 打包链本地自测：造一个真实 ext4 镜像 + 迷你 APEX，跑通全链路。
# 证明"识别 → 导出 → 清单 → 打包 → APEX 展开"不是空谈，无需 root、无需真机。
set -euo pipefail

HERE="$(cd "$(dirname "$0")" && pwd)"
WORK="$(mktemp -d /tmp/tidebox-packtest.XXXXXX)"
trap 'rm -rf "$WORK"' EXIT

echo "== [1/7] 构造模拟 Android 系统树 =="
SEED="$WORK/seed"
mkdir -p "$SEED"/{system/bin,system/framework,system/app,system/lib64}
echo 'ro.build.version.release=17' > "$SEED/system/build.prop"
echo '#!/system/bin/sh' > "$SEED/system/bin/app_process64"; chmod +x "$SEED/system/bin/app_process64"
head -c 4096 /dev/zero > "$SEED/system/framework/framework.jar"
head -c 2048 /dev/zero > "$SEED/system/app/TestApp.apk"
head -c 1024 /dev/zero > "$SEED/system/lib64/libc.so"

echo "== [2/7] 制作真实 ext4 镜像 =="
# mke2fs -d 把目录树直接写入 ext4 文件系统
mkfs.ext4 -q -F -b 4096 -d "$SEED" "$WORK/system.img" 64M
echo "   镜像已生成：$(du -h "$WORK/system.img" | cut -f1)"

echo "== [3/7] 识别镜像格式 =="
KIND=$(python3 "$HERE/inspect_image.py" "$WORK/system.img" "$WORK/kind.txt" | grep -o 'kind=[a-z0-9]*' | cut -d= -f2)
echo "   识别结果：$KIND"
test "$KIND" = "ext4"

echo "== [4/7] 导出系统树（无需 root/mount）=="
mkdir -p "$WORK/export"
python3 "$HERE/export_tree.py" "$WORK/system.img" ext4 "$WORK/export" >/dev/null
test -f "$WORK/export/system/build.prop"
echo "   导出成功：$(find "$WORK/export" -type f | wc -l) 个文件"

echo "== [5/7] 生成 SHA-256 清单 =="
python3 "$HERE/build_manifest.py" "$WORK/export" "$WORK/manifest.json" \
  --name "SelfTest Android 17" --api 37 >/dev/null
python3 -c "import json;m=json.load(open('$WORK/manifest.json'));assert m['checks']['bin'] and m['checks']['framework'];print('   体检：',m['checks'])"

echo "== [6/7] 打包 ROM 并回读验证 =="
python3 "$HERE/pack_rom.py" "$WORK/export" "$WORK/manifest.json" "$WORK/rom.zip" >/dev/null
unzip -l "$WORK/rom.zip" | grep -q 'tidebox_manifest.json'
unzip -l "$WORK/rom.zip" | grep -q 'system/app/TestApp.apk'
echo "   包内文件数：$(unzip -Z1 "$WORK/rom.zip" | wc -l)"

echo "== [7/7] APEX 解包单测（造迷你 ext4 payload → 封装成 apex → 展开验证）=="
# 造一个含 linker64 的 ext4 payload
mkdir -p "$WORK/apexseed/bin"
head -c 2048 /dev/zero > "$WORK/apexseed/bin/linker64"
mkfs.ext4 -q -F -b 4096 -d "$WORK/apexseed" "$WORK/apex_payload.img" 16M
# 封装成标准 .apex（zip 容器，内含 apex_payload.img）
python3 - "$WORK/apex_payload.img" "$WORK/com.test.runtime.apex" <<'PY'
import sys, zipfile
payload, out = sys.argv[1], sys.argv[2]
with zipfile.ZipFile(out, "w") as zf:
    zf.write(payload, "apex_payload.img")
PY
python3 "$HERE/unpack_apex.py" "$WORK/com.test.runtime.apex" "$WORK/apexout" >/dev/null
test -f "$WORK/apexout/com.test.runtime/bin/linker64"
echo "   APEX 展开成功：$(find "$WORK/apexout" -type f | wc -l) 个文件"
echo "   linker64 就位：$(ls -lh "$WORK/apexout/com.test.runtime/bin/linker64" | awk '{print $5}')"

echo ""
echo "✅ 全链路自测通过：ext4 镜像 → 系统树 → SHA-256 清单 → 可导入 ROM zip → APEX 展开"
