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
     * Android 上优先用 android_dlopen_ext + 独立 namespace 隔离宿主同名库。
     * 这两个符号是 hidden API，通过 dlsym 从 libdl.so 运行时解析（NDK 头不声明）。
     * 解析不到或失败时回退标准 dlopen，并如实标注冲突风险。 */
    void *handle = NULL;
    const char *dlerr = NULL;
#ifdef __ANDROID__
    create_namespace_fn p_create_ns =
        (create_namespace_fn)dlsym(RTLD_DEFAULT, "android_create_namespace");
    android_dlopen_ext_fn p_dlopen_ext =
        (android_dlopen_ext_fn)dlsym(RTLD_DEFAULT, "android_dlopen_ext");
    if (p_create_ns && p_dlopen_ext) {
        android_namespace_t *ns = p_create_ns(
                "tide_guest_art",
                NULL,                       /* ld_library_path: 用默认 */
                apex_root,                  /* default_library_path: 客体 APEX 根 */
                TIDE_NS_ISOLATED,
                NULL, NULL);
        if (ns) {
            android_dlextinfo_t info;
            memset(&info, 0, sizeof(info));
            info.flags = TIDE_DLEXT_USE_NAMESPACE;
            info.library_namespace = ns;
            handle = p_dlopen_ext(artpath, RTLD_NOW | RTLD_LOCAL, &info);
            if (!handle) dlerr = dlerror();
            diagf(diag, opaque, "inproc: android_dlopen_ext(isolated ns) %s",
                  handle ? "成功" : (dlerr ? dlerr : "失败"));
        } else {
            D("inproc: android_create_namespace 返回空，回退标准 dlopen");
        }
    } else {
        D("inproc: hidden API 不可解析，回退标准 dlopen（可能与宿主同名库冲突）");
    }
#endif
    if (!handle) {
        handle = dlopen(artpath, RTLD_NOW | RTLD_LOCAL);
        if (!handle) {
            dlerr = dlerror();
            diagf(diag, opaque, "inproc: dlopen 失败: %s", dlerr ? dlerr : "未知");
            return 0;
        }
        D("inproc: 标准 dlopen 成功（注意：可能与宿主同名库冲突）");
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
