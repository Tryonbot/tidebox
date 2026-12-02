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
#include <jni.h>
#include <stdarg.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/types.h>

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

/* AOSP android_namespace_type_t: REGULAR=0, ISOLATED=1, SHARED=2 */
#define TIDE_NS_ISOLATED 1u
/* ANDROID_DLEXT_USE_NAMESPACE = 1 << 6 */
#define TIDE_DLEXT_USE_NAMESPACE (1u << 6)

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
static const char *kGuestArtLibs[] = {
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
     * 标准 dlopen 只在宿主 namespace 的搜索路径里找这些名字，而客体专属库在 APEX
     * 内、不在宿主路径上 —— 这正是上次 "libartbase.so not found" 的根因。
     *
     * 两条可行路径：
     *  A) 独立 linker namespace：把 default_library_path 指向客体 ART 的 lib64 目录，
     *     让裸名 DT_NEEDED 从客体库解析；bionic 基础库与 liblog/libz 仍走宿主公共库。
     *  B) 兜底预加载：namespace API 拿不到时，按依赖顺序用绝对路径 RTLD_GLOBAL
     *     预加载客体专属库，使其 SONAME 进入全局表，再 dlopen libart.so 即可解析。
     *
     * namespace API 是 bionic 导出符号，优先从 libdl.so 句柄取，RTLD_DEFAULT 兜底。 */
    void *handle = NULL;
    const char *dlerr = NULL;
    char artdir[1200];
    snprintf(artdir, sizeof(artdir), "%s/com.android.art/lib64", apex_root);
#ifdef __ANDROID__
    /* 先从 libdl.so 句柄取（bionic 的 dl 族符号都在这里），再试 RTLD_DEFAULT */
    void *dlh = dlopen("libdl.so", RTLD_NOW | RTLD_LOCAL);
    create_namespace_fn p_create_ns = dlh
        ? (create_namespace_fn)dlsym(dlh, "android_create_namespace") : NULL;
    android_dlopen_ext_fn p_dlopen_ext = dlh
        ? (android_dlopen_ext_fn)dlsym(dlh, "android_dlopen_ext") : NULL;
    if (!p_create_ns) p_create_ns =
        (create_namespace_fn)dlsym(RTLD_DEFAULT, "android_create_namespace");
    if (!p_dlopen_ext) p_dlopen_ext =
        (android_dlopen_ext_fn)dlsym(RTLD_DEFAULT, "android_dlopen_ext");
    diagf(diag, opaque, "inproc: namespace API create_ns=%s dlopen_ext=%s",
          p_create_ns ? "ok" : "null", p_dlopen_ext ? "ok" : "null");

    if (p_create_ns && p_dlopen_ext) {
        /* REGULAR namespace（非 ISOLATED）：default_library_path 指向客体 ART 库目录，
         * 同时继承宿主公共库（liblog/libz/bionic），避免客体专属库找不到宿主依赖。 */
        android_namespace_t *ns = p_create_ns(
                "tide_guest_art",
                artdir,                     /* ld_library_path: 客体 ART 库目录 */
                artdir,                     /* default_library_path: 同上 */
                0u,                         /* REGULAR：可见宿主公共库 */
                NULL, NULL);
        if (ns) {
            android_dlextinfo_t info;
            memset(&info, 0, sizeof(info));
            info.flags = TIDE_DLEXT_USE_NAMESPACE;
            info.library_namespace = ns;
            handle = p_dlopen_ext(artpath, RTLD_NOW | RTLD_LOCAL, &info);
            if (!handle) dlerr = dlerror();
            diagf(diag, opaque, "inproc: android_dlopen_ext(ns, path=%s) %s",
                  artdir, handle ? "成功" : (dlerr ? dlerr : "失败"));
        } else {
            D("inproc: android_create_namespace 返回空，改走预加载兜底");
        }
    } else {
        D("inproc: namespace API 不可用，改走预加载兜底");
    }
#endif
    /* 兜底 B：绝对路径 RTLD_GLOBAL 预加载客体专属库。
     * 跳过 bionic 基础库（libc/libm/libdl/libdl_android）与宿主公共库，
     * 只加载 ART 专属库，让它们的 SONAME 进入全局解析表。 */
    if (!handle) {
        int preloaded = 0;
        for (unsigned i = 0; i < sizeof(kGuestArtLibs) / sizeof(kGuestArtLibs[0]); i++) {
            char p[1400];
            snprintf(p, sizeof(p), "%s/%s", artdir, kGuestArtLibs[i]);
            FILE *fp = fopen(p, "rb");
            if (!fp) {
                diagf(diag, opaque, "inproc: 预加载跳过（不存在）%s", kGuestArtLibs[i]);
                continue;
            }
            fclose(fp);
            void *h = dlopen(p, RTLD_NOW | RTLD_GLOBAL);
            if (h) preloaded++;
            else {
                const char *e = dlerror();
                diagf(diag, opaque, "inproc: 预加载 %s 失败: %s",
                      kGuestArtLibs[i], e ? e : "未知");
            }
        }
        diagf(diag, opaque, "inproc: 客体库预加载 %d/%u",
              preloaded, (unsigned)(sizeof(kGuestArtLibs) / sizeof(kGuestArtLibs[0])));
        handle = dlopen(artpath, RTLD_NOW | RTLD_LOCAL);
        if (!handle) {
            dlerr = dlerror();
            diagf(diag, opaque, "inproc: dlopen(预加载后) 失败: %s", dlerr ? dlerr : "未知");
            return 0;
        }
        D("inproc: libart.so 经预加载兜底载入（客体库与宿主 bionic 混用，仍有 ABI 风险）");
    } else {
        D("inproc: 客体 libart.so 已载入独立 namespace");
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
