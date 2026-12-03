# TideBox 架构总纲（v2：独立进程 + 自建 bionic 路线）

> **本文件是项目基线**。任何会话开始前先读这份。
> v1「进程内 dlopen 客体 ART」路线已证伪并废弃，不要再回头。

## 0. 结论先行：v1 为什么失败

v1 试图在宿主 App 进程内 `dlopen` 客体 `libart.so` 再 `JNI_CreateJavaVM`。
从 tidebox-8 到 tidebox-16 逐层排查，最终撞到**两道 App 层无解的墙**：

1. **execve 限制**：`targetSdk>=29` 的 `untrusted_app` 禁止 execve `app_data_file`（errno 13）。
   降到 28 后 execve 成功，但客体 system_server 起不来（缺 Binder/zygote/property）。
2. **ART 单例**：宿主 App 进程由 zygote 孵化时已有一个 ART VM。`JNI_CreateJavaVM`
   创建第二个必然失败——VM 全局是进程级符号，与 namespace 无关。
   代码 `tide_inprocess.c:245-249` 已实测预判到这一点。

**这两道墙不是 bug，是设计约束。补丁修不好，必须换架构。**

## 1. VerseBox 真实原理（clean-room 参考，源码不得复制）

参考仓库（均已 clone 到 /tmp 做研究，**仅学原理，不复制源码**）：
- `Tryonbot/versebox-ce` —— 宿主 App（Kotlin 43760 行 / Java 11595 / C++ 3083 / Python 9371）
- `Tryonbot/VerseBox-guest-runtime-a15` —— 客体运行时（Java 9131 / C++ 300240 大部分是生成 AIDL 头 / Python 6249）

用户最初给出的 `www.github.com/tryonbot/versebox` 是错的（404），真实名字是上面两个。
注意账号下还有 `GeometryOS/versebox-ce` 和 `GeometryOS/VerseBox-guest-runtime-a15`。

### 核心：不需要 root，不需要 KVM/QEMU，不需要容器

guest-runtime-a15 README 原文：
> 不用 root，不用 Docker，不用容器的情况下，让 Android 15（API 35，arm64-only）运行

CE 版 Android 10 运行时 README：
> 普通应用 UID 下运行 SystemServer、SurfaceFlinger、Launcher3、SystemUI 与设置...不要求 root

### 四根支柱

| 支柱 | 机制 | 解决的约束 |
|---|---|---|
| **自建 bionic** | 从 AOSP 编译 linker/libc/libdl/libm，打补丁：①`get_ld_config_file_path()` 只读私有 `A10VM_LD_CONFIG`；②客体绝对路径 `/system` `/data` 映射到 App 私有目录；③namespace 按客体坐标解析 | 不用 root 就给客体一棵"看起来是根"的文件系统（替代 chroot） |
| **宿主 App 当 init** | `ProcessBuilder` fork 每个客体服务为**独立进程**，普通 UID（`A10VM_GUEST_UID=1000`） | 每个进程各自一个 ART VM，绕过单例死结 |
| **自建 linker 当可执行入口** | `execve(/data/...)` 被拒（errno 13），但 APK `lib/`（`apk_data_file`）可执行。把自建 linker 编成 `ld-android.so` 放 APK lib/，用 `<linker> <dalvikvm64> <args>` 启动 | 绕过 execve 限制（tidebox-8 撞的墙） |
| **三座用户态桥** | Binder/hwbinder 走 socket 转发；属性走私有属性区；图形走 goldfish EGL + GPU socket 交宿主合成；设备（传感器/音频/WiFi/相机/电池）用宿主公开 API 桥接 | 客体系统服务无需内核特权即可互通 |

### 关键启动命令（GuestRuntime.java:433 / FrameworkSession.java:838）

```
<自建linker ld-android.so> <客体dalvikvm64> -Xbootclasspath:... -cp <dex> <主类> <nonce>
```
system_server 用 `dalvikvm64`（API 35+）而非 `app_process64`，因为 A15 的 app_process
只用 boot loader 解析主类，找不到 CLASSPATH 里的入口类。

### 关键环境变量（GuestRuntime.java:389-420）

```
PATH=/system/bin, ANDROID_ROOT=/system, ANDROID_DATA=/data
ANDROID_RUNTIME_ROOT=/apex/com.android.runtime, ANDROID_ART_ROOT=/apex/com.android.art
A10VM_ROOTFS=<客体根>, A10VM_HOST_ROOT=<客体.so物理根>, A10VM_STATE_ROOT=<属性/状态根>
A10VM_PROPERTIES=<属性区>, A10VM_LD_CONFIG=<私有linker配置>
A10VM_EXEC_LINKER=<linker路径>, A10VM_GUEST_UID/GID, A10VM_BINDER_PATH=<socket>
A10VM_PROPERTY_SOCKET, A10VM_HWBINDER_PATH, A10VM_GPU_SOCKET
LD_PRELOAD=<客体库>:...
```

## 2. 我们的目标版本与差异

- 目标 GSI：`Android/generic_system/generic:17/CP3A.260905.010/16176746`，API 37.1，2026-08-26 构建。
  **官方 AOSP GSI，不是 Redroid**。
- VerseBox 验证过的是 Redroid 15 和 Android 10。**官方 GSI 的 HAL/APEX 布局与 Redroid 不同**，
  不能照搬其镜像假设，补丁和桥接要按 GSI 重新适配。

### AOSP tag 现状（重要）

- GitHub `aosp-mirror` 最新只到 `android-16.0.0_r3`（BP3A.250905.014，2025-11），**无 Android 17**，
  且镜像已停更。
- Android 17 bionic 源码只能从 `android.googlesource.com` 拉，且 tag 名需现场探测。
- **沙箱环境连不上 googlesource（超时），也没有 NDK**。所有 AOSP 源码拉取 + NDK 编译
  必须走 GitHub Actions（`ubuntu-24.04` runner 自带 Android SDK/NDK，能访问 googlesource）。

## 3. 分阶段计划

| 阶段 | 内容 | 状态 |
|---|---|---|
| 0 | 确认 GSI 版本 / AOSP tag / 环境约束 | 完成（本文档） |
| 1 | ~~自编 bionic linker~~ → **发现捷径：GSI 原生 linker64 已支持 LD_CONFIG_FILE，阶段 1 取消** | 完成（跳过） |
| 2 | 最小闭环：loader 模式独立进程跑 hello dex | tidebox-17+（等真机日志） |
| 3 | Binder/hwbinder socket 桥 + 私有属性服务 | 待办 |
| 4 | device HAL 桥（传感器/音频/WiFi/相机/电池/网络） | 待办 |
| 5 | goldfish EGL 图形桥 + GPU socket + 输入通道 | 待办 |
| 6 | FrameworkSession 进程编排 + 集成到 App（ROM 打包/导入/启动） | 待办 |

## 3.1 2026-12-03 沙箱静态验证结论（无真机，readelf/strings/反汇编取证）

1. **GSI linker64 原生支持 `LD_CONFIG_FILE`**：二进制含该字符串；`#ifdef USE_LD_CONFIG_FILE`
   裁剪会连带剔除字符串，字符串存在即代码存在。无需自编 bionic。
2. **加载器模式存在**：`linker64 <绝对路径程序> [args...]`。证据字符串：
   `error: expected absolute path: "%s"`（loader 模式 argv 校验）、
   `error: linker cannot load itself`（防自加载守卫）、
   `library "%s" not found: needed by main executable`（主程序加载路径）。
3. **依赖闭包验证**：按 LoaderConfigBuilder 生成的 26 条 search paths，
   dalvikvm64 → libart.so 全依赖闭包 13/13 命中，0 缺失。
4. **ART 环境变量**：libartbase.so 查 `ANDROID_ART_ROOT`/`ANDROID_APEX_ROOT`/`ANDROID_DATA`，
   由 App 以私有目录等价设置（替代 init 的 /apex 布局）。
5. **boot classpath**：`com.android.art/javalib/`（core-oj/core-libart/okhttp/bouncycastle/
   apache-xml）+ `com.android.i18n/javalib/core-icu4j.jar`；ICU 数据 `com.android.i18n/etc/icu/icudt78l.dat`。
6. **CI 地基**：AOSP tag `android-17.0.0_r2` 存在；runner NDK 30 clang 21 支持
   `aarch64-linux-android37` 目标；probe workflow 一次 23s。

## 4. 红线（避免重蹈覆辙）

1. **不再碰进程内 dlopen 路线**。ART 单例是死结，v1 所有 native 代码（`tide_inprocess.c` 等）作为历史保留，不作为新架构基础。
2. **绝不伪造"已启动"**。诊断必须显示真实卡点。
3. **源码不得复制 VerseBox**。只学原理，clean-room 自己实现。
4. **构建走 CI**。沙箱无 NDK、无 googlesource 访问。
5. **版本号不由 AI 改**（借鉴 VerseBox 红线），用 sha256 + 字节数 + 时间戳区分产物。
6. **不写死 codec / 不静默降级**。

## 5. 待验证的关键假设

- [x] Android 17 的 AOSP bionic tag 名 → `android-17.0.0_r2`（CI 探测确认）
- [x] Android 17 linker 的 LD_CONFIG_FILE 可用性 → GSI 二进制原生支持，无需补丁
- [x] 官方 AOSP GSI 的 dalvikvm64 在 APEX 内可直接用 → 依赖闭包 13/13 命中
- [ ] loader 模式真机 exec 是否成功（等 tidebox-17+ 日志）
- [ ] hello dex 是否跑通（ICU/tzdata 路径、ART init 的 property 依赖）
