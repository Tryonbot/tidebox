"""识别 Android 镜像格式：sparse / ext4 / erofs。"""
import struct
import sys

path = sys.argv[1]
with open(path, "rb") as f:
    head = f.read(4096)

magic = struct.unpack("<I", head[0:4])[0]
sparse = magic == 0x3AFF26ED
ext4 = struct.unpack("<H", head[0x438:0x43A])[0] == 0xEF53
erofs = struct.unpack("<I", head[1024:1028])[0] == 0xE0F5E1E2

if sparse:
    kind = "sparse"
elif ext4:
    kind = "ext4"
elif erofs:
    kind = "erofs"
else:
    kind = "unknown"

print("magic=%08x kind=%s ext4=%s erofs=%s" % (magic, kind, ext4, erofs))
if kind == "unknown":
    sys.exit(1)
if len(sys.argv) > 2:
    with open(sys.argv[2], "w") as f:
        f.write(kind)
