#!/usr/bin/env python3
"""把系统树 + 清单打包成 TideBox 可导入的 ROM zip。

TideBox 的 ROM 格式（clean-room 自定，独立于任何现有项目）：
    <rom>.zip
      ├── tidebox_manifest.json   清单（schema=tidebox-rom/1）
      └── system/                 Android 系统文件树（system-as-root 的根内容）

不下载、不内置任何 ROM；只负责把用户提供的 GSI 解包产物封装成 App 能校验的格式。
"""
import argparse
import os
import sys
import zipfile


def main() -> int:
    ap = argparse.ArgumentParser(description="打包 TideBox ROM")
    ap.add_argument("tree", help="系统树根目录（其内容将作为 system/）")
    ap.add_argument("manifest", help="build_manifest.py 生成的清单")
    ap.add_argument("out", help="输出 zip 路径")
    args = ap.parse_args()

    if not os.path.isdir(args.tree):
        print("系统树目录不存在：" + args.tree, file=sys.stderr)
        return 2
    if not os.path.isfile(args.manifest):
        print("清单不存在：" + args.manifest, file=sys.stderr)
        return 2

    os.makedirs(os.path.dirname(os.path.abspath(args.out)) or ".", exist_ok=True)
    count = 0
    with zipfile.ZipFile(args.out, "w", compression=zipfile.ZIP_DEFLATED, compresslevel=6,
                         allowZip64=True) as zf:
        zf.write(args.manifest, "tidebox_manifest.json")
        for dirpath, dirnames, filenames in os.walk(args.tree):
            dirnames.sort()
            filenames.sort()
            for name in filenames:
                full = os.path.join(dirpath, name)
                rel = os.path.relpath(full, args.tree).replace(os.sep, "/")
                arc = "system/" + rel
                if os.path.islink(full):
                    # zip 里用文件存符号链接目标，清单的 k=link 标记让 App 侧还原
                    zf.writestr(arc, os.readlink(full))
                elif os.path.isfile(full):
                    zf.write(full, arc)
                    count += 1
    size = os.path.getsize(args.out)
    print("ROM 打包完成：%d 个文件 / %.1f MB" % (count, size / 1048576.0))
    print("输出：" + args.out)
    return 0


if __name__ == "__main__":
    sys.exit(main())
