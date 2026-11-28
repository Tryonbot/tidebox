#!/usr/bin/env python3
"""为导出的 Android 系统树生成清单（manifest）。

清单是 TideBox 与 ROM 之间的契约：它记录每个文件的相对路径、字节数和
SHA-256，让 App 侧在解包后能逐文件回读校验——不靠"文件存在"冒充"系统就位"。

用法:
    python3 build_manifest.py <tree_root> <out_manifest.json> \
        [--id rom-id] [--name "显示名"] [--api 37] [--abi arm64-v8a]
"""
import argparse
import hashlib
import json
import os
import posixpath
import sys


CHUNK = 1 << 20  # 1 MiB


def sha256_file(path: str) -> str:
    h = hashlib.sha256()
    with open(path, "rb") as f:
        while True:
            block = f.read(CHUNK)
            if not block:
                break
            h.update(block)
    return h.hexdigest()


def is_symlink_security_safe(rel: str) -> bool:
    """拒绝路径穿越与绝对路径，避免构造出逃逸私有目录的清单。"""
    if not rel or rel.startswith("/") or rel.endswith("/"):
        return False
    parts = rel.split("/")
    return all(p not in ("", ".", "..") for p in parts)


def scan(tree: str) -> dict:
    entries = []
    files = apks = links = 0
    total = 0
    has_framework = has_bin = has_art = False

    for dirpath, _dirnames, filenames in os.walk(tree):
        for name in filenames:
            full = os.path.join(dirpath, name)
            rel = os.path.relpath(full, tree).replace(os.sep, "/")
            if not is_symlink_security_safe(rel):
                continue
            low = rel.lower()
            if os.path.islink(full):
                links += 1
                entries.append({"p": rel, "l": os.readlink(full), "k": "link"})
                continue
            if not os.path.isfile(full):
                continue
            size = os.path.getsize(full)
            files += 1
            total += size
            if low.endswith(".apk"):
                apks += 1
            if low.endswith("framework.jar") or low.endswith("framework-res.apk"):
                has_framework = True
            if low.startswith("bin/") or "/bin/" in low:
                has_bin = True
            if ("boot.art" in low or low.endswith("core-oj.jar")
                    or low.endswith("dalvikvm64") or low.endswith("app_process64")):
                has_art = True
            entries.append({"p": rel, "s": size, "h": sha256_file(full), "k": "file"})

    entries.sort(key=lambda e: e["p"])
    return {
        "entries": entries,
        "stats": {"files": files, "apks": apks, "links": links, "bytes": total,
                  "framework": has_framework, "bin": has_bin, "art": has_art},
    }


def main() -> int:
    ap = argparse.ArgumentParser(description="生成 TideBox ROM 清单")
    ap.add_argument("tree")
    ap.add_argument("out")
    ap.add_argument("--id", default="android17-arm64")
    ap.add_argument("--name", default="Android 17 GSI (arm64)")
    ap.add_argument("--api", type=int, default=37)
    ap.add_argument("--abi", default="arm64-v8a")
    ap.add_argument("--source", default="Google GSI (system.img)")
    args = ap.parse_args()

    if not os.path.isdir(args.tree):
        print("系统树目录不存在：" + args.tree, file=sys.stderr)
        return 2

    result = scan(args.tree)
    s = result["stats"]
    manifest = {
        "schema": "tidebox-rom/1",
        "id": args.id,
        "name": args.name,
        "apiLevel": args.api,
        "abi": args.abi,
        "source": args.source,
        "stats": {k: s[k] for k in ("files", "apks", "links", "bytes")},
        "checks": {"framework": s["framework"], "bin": s["bin"], "art": s["art"]},
        "files": result["entries"],
    }
    os.makedirs(os.path.dirname(os.path.abspath(args.out)) or ".", exist_ok=True)
    with open(args.out, "w", encoding="utf-8") as f:
        json.dump(manifest, f, ensure_ascii=False, separators=(",", ":"))

    print("清单生成：%d 文件 / %d APK / %d 链接 / %.1f MB" % (
        s["files"], s["apks"], s["links"], s["bytes"] / 1048576.0))
    print("体检：framework=%s bin=%s art=%s" % (s["framework"], s["bin"], s["art"]))
    print("输出：" + args.out)
    return 0


if __name__ == "__main__":
    sys.exit(main())
