#!/usr/bin/env python3
"""把系统树 + 清单打包成 TideBox 可导入的 ROM zip。

TideBox 的 ROM 格式（clean-room 自定，独立于任何现有项目）：
    <rom>.zip
      ├── tidebox_manifest.json   清单（schema=tidebox-rom/1）
      └── system/                 Android 系统文件树（system-as-root 的根内容）

不下载、不内置任何 ROM；只负责把用户提供的 GSI 解包产物封装成 App 能校验的格式。

注意：debugfs/fsck.erofs 从 APEX 导出的文件常带 1970 时间戳，ZIP 不支持
1980 前的时间。这里统一用规范化 ZipInfo（时间戳 clamp 到 1980-01-01），
以 writestr 写入原始字节，保证任何来源的系统树都能打包。
"""
import argparse
import os
import sys
import zipfile

MIN_DATE = (1980, 1, 1, 0, 0, 0)


def norm_info(arcname: str, mode: int) -> zipfile.ZipInfo:
    zi = zipfile.ZipInfo(arcname, date_time=MIN_DATE)
    zi.compress_type = zipfile.ZIP_DEFLATED
    zi.external_attr = (mode & 0xFFFF) << 16
    return zi


def add_manifest(zf, path: str) -> None:
    with open(path, "rb") as fh:
        zf.writestr(norm_info("tidebox_manifest.json", 0o100644), fh.read())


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
    with zipfile.ZipFile(args.out, "w", compression=zipfile.ZIP_DEFLATED,
                         compresslevel=6, allowZip64=True) as zf:
        add_manifest(zf, args.manifest)
        for dirpath, dirnames, filenames in os.walk(args.tree):
            dirnames.sort()
            filenames.sort()
            for name in filenames:
                full = os.path.join(dirpath, name)
                rel = os.path.relpath(full, args.tree).replace(os.sep, "/")
                arc = "system/" + rel
                if os.path.islink(full):
                    # zip 里用文件存符号链接目标，清单的 k=link 标记让 App 侧还原
                    zf.writestr(norm_info(arc, 0o120777), os.readlink(full))
                elif os.path.isfile(full):
                    # 保留源文件执行位：bin/xbin/sbin/apex 下的 ELF（app_process64、
                    # linker64 等）必须是 0755，否则解包后 native access(X_OK) 失败。
                    st = os.stat(full)
                    mode = 0o100755 if (st.st_mode & 0o111) else 0o100644
                    with open(full, "rb") as fh:
                        zf.writestr(norm_info(arc, mode), fh.read())
                    count += 1
    size = os.path.getsize(args.out)
    print("ROM 打包完成：%d 个文件 / %.1f MB" % (count, size / 1048576.0))
    print("输出：" + args.out)
    return 0


if __name__ == "__main__":
    sys.exit(main())
