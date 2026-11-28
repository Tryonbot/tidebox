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
| 5 | 私有 Binder | 骨架 | 实例内 Binder 域，不碰宿主 servicemanager |
| 6 | SystemServer | 骨架 | fork+exec `app_process64` |
| 7 | 合成与桌面 | 骨架 | SurfaceFlinger -> gpu.sock -> SurfaceView |
| 8 | 设备桥 | 骨架 | 网络/音频/传感器/电池代理 |

阶段 5-8 的通信协议与生命周期在 `native/` 里有真实 C 实现，**但完整 Android 用户在真机跑通需要接入 AOSP 编译的 bionic/ART/framework 产物**。没有这些产物时，App 会明确停在阶段 4 并报告 native 未编译，不会伪造"已启动"。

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

## 本地工具链自测

```bash
bash tools/pack/selftest.sh
```

会造一个真实 ext4 镜像，跑通 识别 → 导出 → SHA-256 清单 → 打包 → 回读验证，全程无需 root/真机。

## 从 GSI 生成 ROM（本地）

```bash
sudo apt-get install android-sdk-libsparse-utils e2fsprogs erofs-utils
python3 tools/pack/inspect_image.py system.img kind.txt
python3 tools/pack/export_tree.py system.img "$(cat kind.txt)" out/system
python3 tools/pack/build_manifest.py out/system out/tidebox_manifest.json \
  --id android17-arm64 --name "Android 17 GSI" --api 37
python3 tools/pack/pack_rom.py out/system out/tidebox_manifest.json tidebox-rom.zip
```

把 `tidebox-rom.zip` 传到手机，在 App 内选择导入。

## 目录

```
app/            Kotlin/Compose 层（ROM 管理、解包校验、属性/linker 生成、UI）
native/         私有运行时 native 骨架（C，JNI 契约 + Binder/property/socket 桥）
tools/pack/     GSI -> 系统树 -> ROM 打包链（Python，本地可自测）
.github/workflows/  CI：APK 构建发布 + ROM 打包发布
```

## 说明

- 客体 Android 17 用户空间可由用户自行移植（例如基于 redroid 产物）；本项目提供运行时框架与打包链，不内置任何厂商/Google 系统镜像。
- Android 是 Google 的商标；本项目与 Google 无关联。
