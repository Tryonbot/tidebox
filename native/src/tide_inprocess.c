/*
 * TideBox 进程内兼容层（clean-room 实现）
 *
 * 目标：在同一个进程内加载客体 APEX 的 ART，创建客体 VM，加载客体 framework，
 * 复用已就绪的 property / Binder / 图形 / 输入 / 设备桥。不经 execve，规避 W^X。
 *
 * 关键技术与真实边界（全部如实记入 diag）：
 *  1. 客体 libart.so 依赖 libc.so/libbase.so 等 20 个同名库，宿主进程已加载
 *     自己的一套。必须用独立 linker namespace（android_dlopen_ext）隔离，
 *     让客体依赖从 APEX 目录解析，否则会拿到宿主版本导致 ABI 错配。
 *  2. ART 在单个进程内通常只允许一个 JavaVM。若客体 libart 与宿主共享了
 *     全局 VM 状态，JNI_CreateJavaVM 会返回 JNI_ERR（已有 VM）——这是真实
 *     结果，如实上报，不伪造"已启动"。
 *  3. 即便 VM 创建成功，framework 的完整启动仍需客体 Binder 驱动 / zygote /
 *     property service。本层提供的是"进程内加载 + 受控 classloader"通道，
 *     能走到哪一步就如实报到哪一步。
 */
#define _POSIX_C_SOURCE 200809L

#include "tide_inprocess.h"

#include <dlfcn.h>
#include <fcntl.h>
#include <jni.h>
#include <stdarg.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/types.h>
#include <unistd.h>   /* close() — NDK/Clang 严格 C11 下必须显式声明 */

/* 注意：android_create_namespace / android_dlopen_ext 的 namespace 参数是
 * hidden API，NDK 头文件 <android/dlext.h> 并不声明它们。为让 NDK 顺利编译，
 * 这里全部通过 dlsym 从 libdl.so 运行时解析，自带类型定义，不依赖私有头。 */

/* JNI 函数指针类型（从客体 libart.so 动态解析，避免链接到宿主 ART 符号） */
typedef jint (*create_vm_fn)(JavaVM **, void **, void *);
typedef jint (*get_vms_fn)(JavaVM **, jsize, jsize *);

/* bionic 扩展 dlopen 的签名（与 AOSP bionic/dlfcn.h 一致） */
typedef void *android_namespace_t;
typedef struct {
    uint64_t flags;
    void *reserved_addr;
    size_t reserved_size;
    int relro_fd;
    int library_fd;
    int64_t library_fd_offset;   /* off64_t 在 LP64 下即 int64_t */
    android_namespace_t *library_namespace;
} android_dlextinfo_t;
typedef android_namespace_t *(*create_namespace_fn)(
        const char *, const char *, const char *, uint64_t, const char *, void *);
typedef void *(*android_dlopen_ext_fn)(const char *, int, const android_dlextinfo_t *);

/* android_dlextinfo.flags —— 按 AOSP bionic/android/dlext.h 的权威数值。
 * 之前误把 USE_NAMESPACE 写成 1<<6(0x40)，那实际是 FORCE_LOAD；
 * USE_NAMESPACE 正确值是 0x200。修正以免 flag 错位触发不可预期行为。 */
#define TIDE_DLEXT_USE_NAMESPACE      (0x200u)
#define TIDE_DLEXT_USE_LIBRARY_FD     (0x10u)
#define TIDE_DLEXT_USE_LIBRARY_FD_OFF (0x20u)

#define D(msg) do { if (diag) diag(msg, opaque); } while (0)

/* 客体 ART 实际需要的关键依赖，逐项探测是否就位 */
static const char *kArtDeps[] = {
    "com.android.art/lib64/libart.so",
    "com.android.art/lib64/libartbase.so",
    "com.android.art/lib64/libdexfile.so",
    "com.android.art/lib64/libbase.so",
    "com.android.runtime/lib64/bionic/libc.so",
    "com.android.runtime/lib64/bionic/libdl.so",
    "com.android.runtime/lib64/bionic/libm.so",
};

/* libart.so 的 DT_NEEDED 里属于客体 APEX 的库（相对 com.android.art/lib64/）。
 * 顺序按依赖拓扑：底层通用库在前，ART 核心在后。
 * 注意：libc/libm/libdl/libdl_android 由 runtime APEX 的 bionic 提供，绝不能加载
 * 客体版本（会与宿主 bionic 双实例冲突）；liblog/libz/heapprofd 由宿主提供。
 * 这里只列 ART 专属库，bionic 基础库和宿主公共库都留给已加载的宿主 namespace。 */
static const char *kGuestArtLibs[] __attribute__((unused)) = {
    "libartpalette.so", "libbase.so", "libc++.so", "liblz4.so", "liblzma.so",
    "libsigchain.so", "libunwindstack.so", "libartbase.so", "libprofile.so",
    "libnativebridge.so", "libnativeloader.so", "libdexfile.so",
};

static void diagf(void (*diag)(const char *, void *), void *opaque, const char *fmt, ...) {
    char buf[1024];
    va_list ap;
    va_start(ap, fmt);
    vsnprintf(buf, sizeof(buf), fmt, ap);
    va_end(ap);
    if (diag) diag(buf, opaque);
}

int tide_inprocess_boot(
        const char *apex_root,
        const char *framework,
        void (*diag)(const char *line, void *opaque),
        void *opaque) {
    char artpath[1200];
    snprintf(artpath, sizeof(artpath), "%s/com.android.art/lib64/libart.so", apex_root);

    D("inproc: 进程内兼容层启动（无 fork / 无 execve）");
    diagf(diag, opaque, "inproc: ART 路径 %s", artpath);

    /* 1) APEX 依赖体检：缺关键库则明确失败 */
    int present = 0;
    for (unsigned i = 0; i < sizeof(kArtDeps) / sizeof(kArtDeps[0]); i++) {
        char p[1200];
        snprintf(p, sizeof(p), "%s/%s", apex_root, kArtDeps[i]);
        FILE *fp = fopen(p, "rb");
        if (fp) { present++; fclose(fp); }
        else diagf(diag, opaque, "inproc: 缺少依赖 %s", kArtDeps[i]);
    }
    diagf(diag, opaque, "inproc: ART 依赖体检 %d/%u",
          present, (unsigned)(sizeof(kArtDeps) / sizeof(kArtDeps[0])));
    if (present < 3) {
        D("inproc: 关键运行时库不足，终止");
        return 0;
    }

    /* 2) dlopen 客体 libart.so。
     *
     * 客体 libart.so 的 DT_NEEDED 全是 SONAME 裸名（libartbase.so / libc++.so...）。
     * 标准 dlopen(绝对路径) 在 bionic 上会为含 '/' 的路径创建独立 limbo namespace
     * （上次日志里的 "namespace clns-9" 就是它），裸名依赖在那个 namespace 里找不到，
     * 于是 "libc++.so not found"。
     *
     * 权威事实：AOSP android/dlext.h 明确 "there is no NDK API for namespaces"，
     * android_create_namespace 是 internal/hidden 符号，普通 App 拿不到（create_ns=null
     * 是必然）。可用的公开 API 只有 android_dlopen_ext + ANDROID_DLEXT_USE_LIBRARY_FD。
     *
     * 正确解法：用 android_dlopen_ext 逐个加载客体库，
     *   - filename 传**裸 SONAME**（不含 '/'），使库进入默认 namespace 而非 limbo；
     *   - flags 用 USE_LIBRARY_FD，从客体 APEX 的实际文件 open() 出 fd 传入，
     *     绕过默认 namespace 的搜索路径；
     *   - 按依赖拓扑顺序 + RTLD_GLOBAL 加载，先加载的库 SONAME 进入全局表，
     *     后续库的裸名 DT_NEEDED 即可解析到它们。
     * bionic 基础库(libc/libm/libdl/libdl_android)与 liblog/libz 刻意不加载客体版，
     * 沿用宿主已加载的，避免双 bionic 实例冲突。 */
    void *handle = NULL;
    const char *dlerr = NULL;
    char artdir[1200];
    snprintf(artdir, sizeof(artdir), "%s/com.android.art/lib64", apex_root);

#ifdef __ANDROID__
    /* android_dlopen_ext 是公开 NDK API，从 libdl.so 句柄或 RTLD_DEFAULT 取 */
    void *dlh = dlopen("libdl.so", RTLD_NOW | RTLD_LOCAL);
    android_dlopen_ext_fn p_dlopen_ext = dlh
        ? (android_dlopen_ext_fn)dlsym(dlh, "android_dlopen_ext") : NULL;
    if (!p_dlopen_ext) p_dlopen_ext =
        (android_dlopen_ext_fn)dlsym(RTLD_DEFAULT, "android_dlopen_ext");
    diagf(diag, opaque, "inproc: android_dlopen_ext=%s",
          p_dlopen_ext ? "ok" : "null");

    if (p_dlopen_ext) {
        /* create_ns 取不到是预期行为（无 NDK API），如实记录，不再当失败分支 */
        diagf(diag, opaque, "inproc: android_create_namespace 不提供（无 NDK API），"
              "走 USE_LIBRARY_FD 逐库加载");

        int loaded = 0;
        for (unsigned i = 0; i < sizeof(kGuestArtLibs) / sizeof(kGuestArtLibs[0]); i++) {
            const char *soname = kGuestArtLibs[i];
            char full[1400];
            snprintf(full, sizeof(full), "%s/%s", artdir, soname);
            FILE *fp = fopen(full, "rb");
            if (!fp) {
                diagf(diag, opaque, "inproc: 加载跳过（不存在）%s", soname);
                continue;
            }
            fclose(fp);
            int fd = open(full, O_RDONLY | O_CLOEXEC);
            if (fd < 0) {
                diagf(diag, opaque, "inproc: open 失败 %s", soname);
                continue;
            }
            android_dlextinfo_t info;
            memset(&info, 0, sizeof(info));
            info.flags = TIDE_DLEXT_USE_LIBRARY_FD;
            info.library_fd = fd;
            /* filename 用裸 SONAME（不是绝对路径），让库进默认 namespace */
            void *h = p_dlopen_ext(soname, RTLD_NOW | RTLD_GLOBAL, &info);
            close(fd);  /* dlopen 已 dup fd，可安全关闭 */
            if (h) loaded++;
            else {
                const char *e = dlerror();
                diagf(diag, opaque, "inproc: 加载 %s 失败: %s", soname, e ? e : "未知");
            }
        }
        diagf(diag, opaque, "inproc: 客体库逐库加载 %d/%u",
              loaded, (unsigned)(sizeof(kGuestArtLibs) / sizeof(kGuestArtLibs[0])));

        /* 最后同样用 fd 方式加载 libart.so 本身，filename 用裸名 libart.so */
        int artfd = open(artpath, O_RDONLY | O_CLOEXEC);
        if (artfd >= 0) {
            android_dlextinfo_t ai;
            memset(&ai, 0, sizeof(ai));
            ai.flags = TIDE_DLEXT_USE_LIBRARY_FD;
            ai.library_fd = artfd;
            handle = p_dlopen_ext("libart.so", RTLD_NOW | RTLD_LOCAL, &ai);
            if (!handle) dlerr = dlerror();
            close(artfd);
            diagf(diag, opaque, "inproc: dlopen_ext(libart.so, fd) %s",
                  handle ? "成功" : (dlerr ? dlerr : "失败"));
        } else {
            diagf(diag, opaque, "inproc: open libart.so 失败");
        }
    }
#endif
    /* NDK 兜底（host 编译 / dlopen_ext 完全不可用）：标准 dlopen 绝对路径 */
    if (!handle) {
        handle = dlopen(artpath, RTLD_NOW | RTLD_LOCAL);
        if (!handle) {
            dlerr = dlerror();
            diagf(diag, opaque, "inproc: dlopen 兜底失败: %s", dlerr ? dlerr : "未知");
            return 0;
        }
        D("inproc: libart.so 经标准 dlopen 兜底载入");
    } else {
        D("inproc: 客体 libart.so 已载入（USE_LIBRARY_FD）");
    }

    /* 3) 解析 JNI 入口（dlsym 用 dlerror 判定，避免 NULL 符号误判） */
    dlerror();
    create_vm_fn create_vm = (create_vm_fn)dlsym(handle, "JNI_CreateJavaVM");
    const char *e1 = dlerror();
    get_vms_fn get_vms = (get_vms_fn)dlsym(handle, "JNI_GetCreatedJavaVMs");
    const char *e2 = dlerror();
    if (!create_vm || e1) {
        diagf(diag, opaque, "inproc: 符号 JNI_CreateJavaVM 解析失败: %s", e1 ? e1 : "空");
        return 0;
    }
    if (!get_vms || e2) D("inproc: JNI_GetCreatedJavaVMs 不可用，跳过 VM 单例探测");
    D("inproc: JNI_CreateJavaVM 符号已解析");

    /* 4) 探测客体 libart 视角下的 VM 数量。
     * 若 namespace 真正隔离，这里看到的是客体自己的全局（应为 0）；
     * 若共享宿主全局，会看到 >=1，说明 ART 单例冲突，创建必失败。 */
    if (get_vms) {
        JavaVM *vms[8];
        jsize n = 0;
        jint rc = get_vms(vms, 8, &n);
        diagf(diag, opaque, "inproc: 客体 JNI_GetCreatedJavaVMs rc=%d 可见VM=%d", rc, n);
        if (rc == JNI_OK && n > 0) {
            D("inproc: 客体 ART 与宿主共享 VM 全局（单例冲突），无法创建第二个 JavaVM");
            D("inproc: 结论：进程内双 ART 受单例限制；需独立进程 + 路径重定向（proot 式）");
            return 0;
        }
    }

    /* 5) 尝试创建客体 VM，classpath 指向客体 framework */
    char cp[2048];
    snprintf(cp, sizeof(cp),
             "-Djava.class.path=%s/framework.jar:%s/oat/arm64",
             framework, framework);
    JavaVMOption opts[3];
    opts[0].optionString = cp;
    opts[1].optionString = (char *)"-Xrs";
    char ld[1200];
    snprintf(ld, sizeof(ld), "-Djava.library.path=%s", apex_root);
    opts[2].optionString = ld;

    JavaVMInitArgs args;
    memset(&args, 0, sizeof(args));
    args.version = JNI_VERSION_1_6;
    args.nOptions = 3;
    args.options = opts;
    args.ignoreUnrecognized = JNI_TRUE;

    JavaVM *vm = NULL;
    void *env = NULL;
    jint rc = create_vm(&vm, &env, &args);
    diagf(diag, opaque, "inproc: JNI_CreateJavaVM 返回 %d", rc);
    if (rc != JNI_OK || !vm) {
        D("inproc: 客体 VM 创建失败（见上方返回码）");
        return 0;
    }
    D("inproc: 客体 JavaVM 创建成功");

    /* 6) 用客体 classloader 加载 SystemServer 类。
     * FindClass 在"当前线程"的上下文类加载器里查；JNI_CreateJavaVM 创建的主
     * 线程 context classloader 默认能读到 -Djava.class.path 的 framework.jar。 */
    JNIEnv *jenv = (JNIEnv *)env;
    jclass cls = (*jenv)->FindClass(jenv, "com/android/server/SystemServer");
    if (!cls) {
        D("inproc: FindClass(com.android.server.SystemServer) 失败");
        diagf(diag, opaque, "inproc: 客体 framework.jar 未能加载 SystemServer 类");
        return 0;
    }
    D("inproc: SystemServer 类已由客体 classloader 载入");
    D("inproc: 进程内兼容层就绪（VM + framework 已加载）");
    return 1;
}
