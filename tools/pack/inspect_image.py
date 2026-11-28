#!/usr/bin/env python3
"""识别 Android 系统镜像格式：sparse / ext4 / erofs。

用法:
    python3 inspect_image.py <image> [out_file]

输出: 人类可读的判断，并（可选）把格式名写入 out_file。
这是 TideBox 打包链的第一步：先搞清楚手上的 GSI 是什么格式。
"""
import struct
import sys


SPARSE_MAGIC = 0x3AFF26ED      # Android sparse image " wor Weapon"? see header
EROFS_MAGIC = 0xE0F5E1E2
EXT4_MAGIC = 0xEF53


def detect(path: str) -> str:
    with open(path, "rb") as f:
        head = f.read(4096)
    if len(head) < 4096:
        return "unknown"
    sparse = struct.unpack_from("<I", head, 0)[0] == SPARSE_MAGIC
    ext4 = struct.unpack_from("<H", head, 0x438)[0] == EXT4_MAGIC
    erofs = struct.unpack_from("<I", head, 1024)[0] == EROFS_MAGIC
    if sparse:
        return "sparse"
    if erofs:
        return "erofs"
    if ext4:
        return "ext4"
    return "unknown"


def main() -> int:
    if len(sys.argv) < 2:
        print("usage: inspect_image.py <image> [out_file]", file=sys.stderr)
        return 2
    kind = detect(sys.argv[1])
    print("TideBox image inspector: kind=%s" % kind)
    if kind == "unknown":
        print("无法识别：不是 sparse / ext4 / erofs。GSI 打包请以 system.img 为准。", file=sys.stderr)
    if len(sys.argv) > 2:
        with open(sys.argv[2], "w") as f:
            f.write(kind)
    return 0 if kind != "unknown" else 1


if __name__ == "__main__":
    sys.exit(main())
