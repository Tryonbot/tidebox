#!/usr/bin/env python3
"""把 Android system.img 导出为系统文件树（无需 root、无需 mount）。

支持三种格式：
    sparse  -> 先用 simg2img 转成 raw，再按 raw 内容类型导出
    ext4    -> 用 debugfs 的 rdump（目标目录需预先存在）
    erofs   -> 用 dump.erofs --extract

用法:
    python3 export_tree.py <image> <kind> <out_dir>

依赖（CI 里 apt 安装）：
    android-sdk-libsparse-utils (simg2img)
    e2fsprogs                   (debugfs)
    erofs-utils                 (dump.erofs)
"""
import os
import shutil
import subprocess
import sys
import tempfile

from inspect_image import detect


def run(cmd, **kw):
    print("  $ " + " ".join(cmd), flush=True)
    return subprocess.run(cmd, check=True, **kw)


def export_ext4(image: str, out_dir: str) -> None:
    os.makedirs(out_dir, exist_ok=True)
    run(["debugfs", "-R", "rdump / \"%s\"" % out_dir, image],
        stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)


def export_erofs(image: str, out_dir: str) -> None:
    os.makedirs(out_dir, exist_ok=True)
    # erofs-utils >= 1.6: dump.erofs --extract --dir=<out_dir> <image>
    run(["dump.erofs", "--extract", "--dir=" + out_dir, image],
        stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)


def main() -> int:
    if len(sys.argv) < 4:
        print("usage: export_tree.py <image> <kind> <out_dir>", file=sys.stderr)
        return 2
    image = os.path.abspath(sys.argv[1])
    kind = sys.argv[2]
    out_dir = os.path.abspath(sys.argv[3])
    os.makedirs(out_dir, exist_ok=True)

    if kind == "sparse":
        tmp = tempfile.mkdtemp(prefix="tide-sparse-")
        raw = os.path.join(tmp, "system.raw")
        try:
            run(["simg2img", image, raw])
            kind = detect(raw)
            print("  sparse 转换后实际格式：" + kind)
            if kind == "ext4":
                export_ext4(raw, out_dir)
            elif kind == "erofs":
                export_erofs(raw, out_dir)
            else:
                print("sparse 解出的格式无法处理：" + kind, file=sys.stderr)
                return 1
        finally:
            shutil.rmtree(tmp, ignore_errors=True)
    elif kind == "ext4":
        export_ext4(image, out_dir)
    elif kind == "erofs":
        export_erofs(image, out_dir)
    else:
        print("不支持的镜像格式：" + kind, file=sys.stderr)
        return 1

    count = sum(len(f) for _, _, f in os.walk(out_dir))
    print("导出完成：%d 个文件 -> %s" % (count, out_dir))
    return 0


if __name__ == "__main__":
    sys.exit(main())
