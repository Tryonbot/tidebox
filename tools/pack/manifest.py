"""为导出的系统树生成清单。"""
import json
import os
import sys

root = sys.argv[1]
out = sys.argv[2]

files = 0
apks = 0
total = 0
has_framework = False
has_bin = False
has_art = False

for dp, _dns, fns in os.walk(root):
    for f in fns:
        p = os.path.join(dp, f)
        rel = os.path.relpath(p, root).replace(os.sep, "/")
        files += 1
        try:
            total += os.path.getsize(p)
        except OSError:
            pass
        low = rel.lower()
        if low.endswith(".apk"):
            apks += 1
        if low.endswith("framework.jar") or low.endswith("framework-res.apk"):
            has_framework = True
        if low.startswith("bin/"):
            has_bin = True
        if "boot.art" in low or low.endswith("core-oj.jar") or low.endswith("dalvikvm64"):
            has_art = True

manifest = {
    "schema": 1,
    "romId": "android17-arm64",
    "name": "Android 17 (Cinnamon Bun) GSI · aosp_arm64 · 无 GMS",
    "abi": "arm64-v8a",
    "layout": "system 内容作为根（system-as-root）",
    "files": files,
    "apks": apks,
    "bytes": total,
    "hasFramework": has_framework,
    "hasBin": has_bin,
    "hasArt": has_art,
}
os.makedirs(os.path.dirname(out) or ".", exist_ok=True)
with open(out, "w") as f:
    f.write(json.dumps(manifest, ensure_ascii=False, indent=2))
print(json.dumps(manifest, ensure_ascii=False, indent=2))
