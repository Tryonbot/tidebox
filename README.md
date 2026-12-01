# Tide Box

Android 17 私有运行时（clean-room 实现）。**不使用 QEMU，不使用 KVM。**

## 这是什么

Tide Box 在一台 Android 设备上，用**进程内私有运行时**的方式跑起一套 Android 17 用户空间：把 Android 系统文件树解包到应用私有目录，建立私有的属性系统、linker 命名空间、Binder 域，再拉起客体 `system_server`，画面投到宿主 SurfaceView。

它是"私有运行时"而不是"硬件虚拟机"：不模拟 CPU、不启动客户内核。这条路线能以普通应用权限运行，不需要 root、不需要 `/dev/kvm`。

> 本项目是 **clean-room 重写**：阅读其它运行时的原理后，用完全独立的命名、清单格式、目录布局与实现重新编写。包名 `com.tidebox.vm`、native 库 `libtide_guest.so`、清单 `tidebox-rom/1` 均为本项目自有约定；不复用任何现有项目的源码。

## 启动链路（8 阶段，独立可验收）

| # | 阶段 | 状态 | 说明 |
|---|------|------|------|
| 1 | ROM 入库 | 已实现 | 校验 `tidebox_manifest.json` 与关键系统文件 |
| 2 | 恢复系统树 | 已实现 | 解包到私有目录，逐文件回读 SHA-256 |
| 3 | 私有属性 | 已实现 | 按序装载属性，客体覆盖值最后写 |
| 4 | linker 命名空间 | 已实现 | 客体库优先，Bionic/图形/媒体兼容库前置 |
| 5 | 私有 Binder | 已实现 | service 注册表 + handle 事务路由，不碰宿主 servicemanager |
| 6 | SystemServer | 协议就绪 | 校验客体产物后 fork+exec `app_process64`；缺产物明确失败 |
| 7 | 合成与桌面 | 协议就绪 | gpu.sock 帧监听（校验帧头 + 按 seq 计数）、input.sock 输入回灌 |
| 8 | 设备桥 | 已实现 | 网络/音频/传感器/电池/相机 5 路 socket 端点 |

阶段 5-8 的协议实现在 `native/`（`libtide_guest.so`，CI 用 NDK 编译并打进 APK），本地自测 34 项断言全绿。

**关于 APEX 运行时**：Android 10+ 把 bionic/ART 放进 APEX（`.apex`/`.capex` 容器），而 GSI 的 `system.img` 里 APEX 容器位于 `system/apex/`（根目录的 `apex/` 只是空挂载点）。`tools/pack/unpack_apex.py` 会把容器展开成 `system/apex/com.android.*/` 目录树，其中 `linker64`/`libc.so`/`libart.so` 都是真实的 AOSP ARM64 二进制。打包链已集成该步骤，阶段 6 会逐项体检这些库（诊断里报 `APEX runtime: N/3 core libs present`），linker 命名空间的 search path 也指向展开目录。

**诚实边界**：APEX 展开只解决了"运行时库物理就位"。客体 ELF 依赖 `/apex/com.android.runtime/...` 这类**绝对路径**，私有运行时（无 root、无真正挂载）要正确解析它们，仍需客体侧 shim 依据 `TIDE_GUEST_APEX_ROOT` 环境变量做路径重映射，或由集成方提供 linker namespace `/apex` 挂载——这部分由集成方决定。缺产物时 App 明确报"guest artifact missing"并停在阶段 6，绝不伪造"已启动"。阶段 7 的帧序号在未收到真实帧时显示 0，不编造帧数。

## ROM 格式（tidebox-rom/1）

```
rom.zip
├── tidebox_manifest.json     # schema=tidebox-rom/1，逐文件 SHA-256
└── system/                   # Android 系统文件树（system-as-root 内容）
```

Tide Box 不下载、不内置任何 ROM。用户用 `tools/pack` 把自己的 Android 17 GSI 打包后导入。

## 构建与下载

- **APK**：push 到 `main` 触发 `.github/workflows/build-apk.yml`，在 Releases 下载 `tidebox-<run>` 的 APK。
- **ROM**：在 Actions 手动触发 `pack-rom`，填入 GSI 直链，产物发布为 Release。

## 本地自测

```bash
# GSI 打包链：造真实 ext4 镜像 + 迷你 APEX，跑通 识别->导出->清单->打包->APEX 展开->回读
bash tools/pack/selftest.sh

# native 协议层：34 项断言（property 合并/ro 保护、Binder 路由、帧校验、SCM_RIGHTS fd 传递、设备桥）
gcc -std=gnu11 -Wall -I native/include \
  native/src/tide_property.c native/src/tide_binder.c \
  native/src/tide_transport.c native/src/tide_selftest.c -o /tmp/tide_selftest && /tmp/tide_selftest
```

两者全程无需 root/真机。CI 每次构建都会跑 native 自测。

## 从 GSI 生成 ROM（本地）

```bash
sudo apt-get install android-sdk-libsparse-utils e2fsprogs erofs-utils
python3 tools/pack/inspect_image.py system.img kind.txt
python3 tools/pack/export_tree.py system.img "$(cat kind.txt)" out/system
# 展开 APEX/CAPEX -> system/apex/com.android.*/（含 bionic/ART 运行时库）
APEX_DIR=$(find out/system -type d -path '*/system/apex' | head -1)
python3 tools/pack/unpack_apex.py --dir "$APEX_DIR" "$APEX_DIR" --index out/apex_index.json
python3 tools/pack/build_manifest.py out/system out/tidebox_manifest.json \
  --id android17-arm64 --name "Android 17 GSI" --api 37
python3 tools/pack/pack_rom.py out/system out/tidebox_manifest.json tidebox-rom.zip
```

把 `tidebox-rom.zip` 传到手机，在 App 内选择导入。

## 目录

```
app/            Kotlin/Compose 层（ROM 管理、解包校验、属性/linker 生成、UI）
native/
  include/      tide_property.h / tide_binder.h / tide_transport.h / tide_guest.h
  src/          tide_property.c / tide_binder.c / tide_transport.c / tide_guest.c（JNI 会话）
                tide_selftest.c（本地自测，34 项断言）
tools/pack/     GSI -> 系统树 -> APEX 展开 -> SHA-256 清单 -> ROM 打包链（Python，本地可自测）
.github/workflows/  CI：native 自测 + NDK 编译 so + APK 构建发布 + ROM 打包发布
```

## 说明

- 客体 Android 17 用户空间可由用户自行移植（例如基于 redroid 产物）；本项目提供运行时框架与打包链，不内置任何厂商/Google 系统镜像。
- Android 是 Google 的商标；本项目与 Google 无关联。
