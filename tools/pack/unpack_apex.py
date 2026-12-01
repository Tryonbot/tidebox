#!/usr/bin/env python3
"""TideBox APEX 展开器 —— 把 Android APEX/CAPEX 解成普通目录树。

背景（原理，clean-room 独立实现）：
    Android 10+ 把 bionic/ART 等运行时库放进 APEX。APEX 本质是 zip 容器：
      - 普通 .apex   : zip 内含 apex_payload.img（ext4 或 erofs 文件系统镜像）
      - 压缩 .capex  : zip 内含 original_apex（又是一个 .apex），再套一层
    私有运行时不挂载 APEX，因此要把它展开成 <root>/apex/<name>/ 目录树，
    这样客体里指向 /apex/com.android.runtime/bin/linker64 的符号链接才能命中。

用法:
    # 单个 APEX
    python3 unpack_apex.py <apex-file> <out_dir>
    # 批量：把一个目录下所有 .apex/.capex 全展开到 <out_dir>/<name>/
    python3 unpack_apex.py --dir <apex_dir> <out_dir>
    # 展开产物追加写进一个 JSON 索引（供清单/核验使用）
    python3 unpack_apex.py --dir <apex_dir> <out_dir> --index <index.json>

依赖（CI 里 apt 安装）：e2fsprogs(debugfs)、erofs-utils(dump.erofs)
标准 APEX 格式参考：AOSP system/apex —— 仅依格式原理，无源码引用。
"""
import argparse
import json
import os
import shutil
import subprocess
import sys
import tempfile
import zipfile

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
from inspect_image import detect


def run(cmd, **kw):
    print("  $ " + " ".join(cmd), flush=True)
    return subprocess.run(cmd, check=True, **kw)


def apex_name(path: str) -> str:
    """com.android.runtime.apex -> com.android.runtime"""
    base = os.path.basename(path)
    for suffix in (".capex", ".apex"):
        if base.endswith(suffix):
            return base[:-len(suffix)]
    return base


def find_payload(apex_zip: str, work: str):
    """从一个 .apex(zip) 里定位 apex_payload 镜像，返回 (payload_path, kind)。

    payload 在标准 APEX 里名为 apex_payload.img；部分为 apex_payload.erofs。
    若 zip 内是 original_apex（capex 的情形），调用方先解出再递归。
    """
    with zipfile.ZipFile(apex_zip) as zf:
        names = zf.namelist()
        payload_member = None
        for cand in ("apex_payload.img", "apex_payload.erofs", "apex_payload"):
            if cand in names:
                payload_member = cand
                break
        if payload_member is None:
            return None, None
        payload = os.path.join(work, "payload.bin")
        with zf.open(payload_member) as src, open(payload, "wb") as dst:
            shutil.copyfileobj(src, dst)
        return payload, detect(payload)


def unwrap_capex(capex: str, work: str):
    """capex(zip) -> 解出 original_apex，返回内层 apex 路径；非 capex 返回原路径。"""
    with zipfile.ZipFile(capex) as zf:
        names = zf.namelist()
        if "original_apex" not in names:
            return capex
        inner = os.path.join(work, "original_apex")
        with zf.open("original_apex") as src, open(inner, "wb") as dst:
            shutil.copyfileobj(src, dst)
        return inner


def export_payload(payload: str, kind: str, out_dir: str) -> None:
    os.makedirs(out_dir, exist_ok=True)
    if kind == "ext4":
        run(["debugfs", "-R", 'rdump / "%s"' % out_dir, payload],
            stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
    elif kind == "erofs":
        # erofs-utils 1.x 用 fsck.erofs --extract=DIR（dump.erofs 无 --extract）
        run(["fsck.erofs", "--extract=" + out_dir, payload],
            stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
    elif kind == "sparse":
        raw = payload + ".raw"
        run(["simg2img", payload, raw])
        export_payload(raw, detect(raw), out_dir)
    else:
        raise RuntimeError("未知 APEX payload 格式: %s" % kind)


def unpack_one(src: str, out_dir: str) -> dict:
    name = apex_name(src)
    dst = os.path.join(out_dir, name)
    work = tempfile.mkdtemp(prefix="tide-apex-")
    info = {"name": name, "source": os.path.basename(src), "out": name}
    try:
        apex = unwrap_capex(src, work)
        info["compressed"] = (apex != src)
        payload, kind = find_payload(apex, work)
        if payload is None:
            info["error"] = "no apex_payload found"
            info["files"] = 0
            return info
        info["payload_kind"] = kind
        export_payload(payload, kind, dst)
        n = sum(len(f) for _, _, f in os.walk(dst))
        info["files"] = n
        return info
    except Exception as exc:  # 单个 APEX 失败不影响其余
        info["error"] = "%s: %s" % (type(exc).__name__, exc)
        info["files"] = 0
        return info
    finally:
        shutil.rmtree(work, ignore_errors=True)


def main() -> int:
    ap = argparse.ArgumentParser(description="TideBox APEX 展开器")
    ap.add_argument("src", help="单个 .apex/.capex 文件，或与 --dir 配合时的输出目录")
    ap.add_argument("out", nargs="?", help="输出目录（单文件模式必填）")
    ap.add_argument("--dir", action="store_true", help="批量模式：src 是 APEX 所在目录")
    ap.add_argument("--index", help="把展开结果索引写入该 JSON")
    args = ap.parse_args()

    results = []
    if args.dir:
        if args.out is None:
            print("批量模式需要 <out> 目录参数", file=sys.stderr)
            return 2
        apex_dir = os.path.abspath(args.src)
        out_dir = os.path.abspath(args.out)
        files = sorted(
            os.path.join(apex_dir, f) for f in os.listdir(apex_dir)
            if f.endswith((".apex", ".capex"))
        )
        print("批量展开 %d 个 APEX -> %s" % (len(files), out_dir))
        for f in files:
            r = unpack_one(f, out_dir)
            results.append(r)
            print("  [%s] %-40s %s" % (
                "OK" if r.get("files", 0) > 0 else "--",
                r["name"], r.get("payload_kind", r.get("error", ""))))
    else:
        if not args.out:
            print("单文件模式需要 <out> 参数", file=sys.stderr)
            return 2
        results.append(unpack_one(os.path.abspath(args.src), os.path.abspath(args.out)))

    total = sum(r.get("files", 0) for r in results)
    print("完成：%d 个 APEX，展开 %d 个文件" % (len(results), total))
    if args.index:
        with open(args.index, "w") as fh:
            json.dump({"schema": "tidebox-apex-index/1", "apex": results,
                       "total_files": total}, fh, indent=2)
        print("索引已写入：" + args.index)
    return 0


if __name__ == "__main__":
    sys.exit(main())
