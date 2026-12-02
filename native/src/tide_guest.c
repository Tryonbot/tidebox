/*
 * TideBox native guest runtime —— JNI 会话实现（clean-room）
 *
 * 把 property / binder / transport 三个模块串成一次真实会话：
 *   - property：按序装载宿主种子 + 客体覆盖，ro.* 只读保护；
 *   - binder：实例内 service 注册表（不碰宿主 servicemanager）；
 *   - 图形：gpu.sock 监听真实帧头，按 seq 计数，不自造帧；
 *   - 输入：injectTouch 经 input.sock 写事件回灌客体；
 *   - 设备桥：网络/音频/传感器/电池/相机 socket 端点由宿主代理；
 *   - system_server：校验客体产物存在后 fork+exec，缺产物明确失败。
 *
 * 边界：本层实现协议与生命周期。完整 Android 用户空间仍需 AOSP 产物
 * (bionic/ART/framework) 与客体侧 shim，这部分由集成方决定，本层不伪造。
 */
#define _POSIX_C_SOURCE 200809L

#include "tide_guest.h"
#include "tide_property.h"
#include "tide_binder.h"
#include "tide_transport.h"

#include <errno.h>
#include <fcntl.h>
#include <pthread.h>
#include <signal.h>
#include <stdatomic.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/socket.h>
#include <sys/stat.h>
#include <sys/un.h>
#include <sys/wait.h>
#include <time.h>
#include <unistd.h>

#define TIDE_LOG_TAG "TideGuest"
#define LOG(fmt, ...) do { \
    fprintf(stderr, TIDE_LOG_TAG " " fmt "\n", ##__VA_ARGS__); \
} while (0)

/* ---------- 会话全局状态 ---------- */
typedef struct {
    tide_prop_store_t *props;
    tide_binder_t *binder;
    pid_t server_pid;
    int gpu_listen_fd;
    int input_listen_fd;
    int input_client_fd;              /* 客体 InputDispatcher 连入的对端 */
    pthread_mutex_t input_lock;
    int device_listen_fd[TIDE_DEV_COUNT];
    atomic_int gpu_thread_run;
    atomic_int input_thread_run;
    pthread_t gpu_thread;
    pthread_t input_thread;
    _Atomic uint64_t frame_seq;
    _Atomic uint64_t frame_count;
    char diag[16384];
    pthread_mutex_t diag_lock;
    pthread_mutex_t state_lock;
    int initialized;
} tide_session_t;

static tide_session_t g_session;

static void diag_append(const char *line) {
    pthread_mutex_lock(&g_session.diag_lock);
    size_t used = strlen(g_session.diag);
    size_t remain = sizeof(g_session.diag) - used - 1;
    if (remain > 0) snprintf(g_session.diag + used, remain, "%s\n", line);
    pthread_mutex_unlock(&g_session.diag_lock);
    LOG("%s", line);
}

static void session_ensure(void) {
    if (g_session.initialized) return;
    memset(&g_session, 0, sizeof(g_session));
    pthread_mutex_init(&g_session.diag_lock, NULL);
    pthread_mutex_init(&g_session.state_lock, NULL);
    pthread_mutex_init(&g_session.input_lock, NULL);
    g_session.server_pid = -1;
    g_session.gpu_listen_fd = -1;
    g_session.input_listen_fd = -1;
    g_session.input_client_fd = -1;
    for (int i = 0; i < TIDE_DEV_COUNT; i++) g_session.device_listen_fd[i] = -1;
    atomic_init(&g_session.gpu_thread_run, 0);
    atomic_init(&g_session.input_thread_run, 0);
    atomic_init(&g_session.frame_seq, 0);
    atomic_init(&g_session.frame_count, 0);
    g_session.initialized = 1;
}

/* ---------- Unix socket 端点 ---------- */
static int make_unix_server(const char *path) {
    if (!path || !*path) return -1;
    unlink(path);
    int fd = socket(AF_UNIX, SOCK_STREAM, 0);
    if (fd < 0) return -1;
    struct sockaddr_un addr;
    memset(&addr, 0, sizeof(addr));
    addr.sun_family = AF_UNIX;
    size_t n = strlen(path);
    if (n >= sizeof(addr.sun_path)) { close(fd); return -1; }
    memcpy(addr.sun_path, path, n + 1);
    if (bind(fd, (struct sockaddr *)&addr, sizeof(addr)) < 0) { close(fd); return -1; }
    if (listen(fd, 8) < 0) { close(fd); return -1; }
    return fd;
}

/* ---------- GPU 帧监听线程：真实读取帧头并按 seq 计数 ---------- */
static void *gpu_frame_loop(void *unused) {
    (void)unused;
    char buf[64];
    while (atomic_load(&g_session.gpu_thread_run)) {
        int fd = accept(g_session.gpu_listen_fd, NULL, NULL);
        if (fd < 0) {
            if (errno == EINVAL || errno == EBADF) break;
            continue;
        }
        /* 尽力读满一个帧头；短读视为无效帧，不计入 */
        size_t got = 0;
        while (got < sizeof(tide_frame_header_t)) {
            ssize_t r = recv(fd, buf + got, sizeof(tide_frame_header_t) - got, 0);
            if (r <= 0) break;
            got += (size_t)r;
        }
        if (got == sizeof(tide_frame_header_t)) {
            tide_frame_header_t h;
            memcpy(&h, buf, sizeof(h));
            if (tide_frame_header_valid(&h)) {
                atomic_store(&g_session.frame_seq, h.seq);
                atomic_fetch_add(&g_session.frame_count, 1);
            }
        }
        close(fd);
    }
    return NULL;
}

/* ---------- 输入通道：接受客体 InputDispatcher 连接，保存对端 fd ---------- */
static void *input_accept_loop(void *unused) {
    (void)unused;
    while (atomic_load(&g_session.input_thread_run)) {
        int fd = accept(g_session.input_listen_fd, NULL, NULL);
        if (fd < 0) {
            if (errno == EINVAL || errno == EBADF) break;
            continue;
        }
        pthread_mutex_lock(&g_session.input_lock);
        if (g_session.input_client_fd >= 0) close(g_session.input_client_fd);
        g_session.input_client_fd = fd; /* 新连接替换旧连接 */
        pthread_mutex_unlock(&g_session.input_lock);
    }
    return NULL;
}

/* ---------- JNI 工具 ---------- */
static void jstr(JNIEnv *env, jstring s, char *buf, size_t len) {
    if (!s) { buf[0] = '\0'; return; }
    const char *c = (*env)->GetStringUTFChars(env, s, NULL);
    snprintf(buf, len, "%s", c ? c : "");
    if (c) (*env)->ReleaseStringUTFChars(env, s, c);
}

/* ---------- JNI: 阶段 5 私有 Binder ---------- */
JNIEXPORT jboolean JNICALL
Java_com_tidebox_vm_nativeapi_TideNative_binderReady(JNIEnv *env, jclass cls, jstring instanceDir) {
    (void)env; (void)cls;
    session_ensure();
    char dir[512];
    jstr(env, instanceDir, dir, sizeof(dir));
    pthread_mutex_lock(&g_session.state_lock);
    if (!g_session.binder) g_session.binder = tide_binder_new();
    pthread_mutex_unlock(&g_session.state_lock);
    if (!g_session.binder) { diag_append("binder registry alloc failed"); return JNI_FALSE; }

    /* 预置几个私有服务（实例内，不注册到宿主 servicemanager） */
    tide_binder_add_service(g_session.binder, "tide.private.property", 0);
    tide_binder_add_service(g_session.binder, "tide.private.graphics", 0);
    tide_binder_add_service(g_session.binder, "tide.private.input", 0);
    tide_binder_add_service(g_session.binder, "tide.private.device", 0);
    char msg[256];
    snprintf(msg, sizeof(msg), "private binder domain ready: %d services, dir=%s",
             tide_binder_count(g_session.binder), dir);
    diag_append(msg);
    return JNI_TRUE;
}

/* ---------- JNI: 阶段 6-8 启动 ---------- */
JNIEXPORT jboolean JNICALL
Java_com_tidebox_vm_nativeapi_TideNative_startServer(
        JNIEnv *env, jclass cls, jstring instanceDir, jstring systemRoot,
        jstring propertyFile, jstring linkerConfig, jstring gpuSocket, jstring inputSocket) {
    (void)cls;
    session_ensure();
    char dir[512], root[512], prop[512], linker[512], gpu[512], input[512];
    jstr(env, instanceDir, dir, sizeof(dir));
    jstr(env, systemRoot, root, sizeof(root));
    jstr(env, propertyFile, prop, sizeof(prop));
    jstr(env, linkerConfig, linker, sizeof(linker));
    jstr(env, gpuSocket, gpu, sizeof(gpu));
    jstr(env, inputSocket, input, sizeof(input));

    pthread_mutex_lock(&g_session.state_lock);
    pthread_mutex_lock(&g_session.diag_lock);
    g_session.diag[0] = '\0';
    pthread_mutex_unlock(&g_session.diag_lock);

    /* property：按序装载（调用方已保证 宿主种子文件先写、客体覆盖后写） */
    g_session.props = tide_prop_new();
    if (!g_session.props) { diag_append("property store alloc failed"); goto fail; }
    int n = tide_prop_load_file(g_session.props, prop);
    if (n < 0) { diag_append("property file load failed"); goto fail; }
    char msg[512];
    snprintf(msg, sizeof(msg), "loaded %d properties", n);
    diag_append(msg);

    /* binder（阶段 5 若未单独调用也在此兜底建立） */
    if (!g_session.binder) {
        g_session.binder = tide_binder_new();
        if (!g_session.binder) { diag_append("binder alloc failed"); goto fail; }
        tide_binder_add_service(g_session.binder, "tide.private.property", 0);
        tide_binder_add_service(g_session.binder, "tide.private.graphics", 0);
        tide_binder_add_service(g_session.binder, "tide.private.input", 0);
        tide_binder_add_service(g_session.binder, "tide.private.device", 0);
    }

    /* 阶段 7：gpu/input socket 端点 + 帧监听线程 */
    g_session.gpu_listen_fd = make_unix_server(gpu);
    g_session.input_listen_fd = make_unix_server(input);
    if (g_session.gpu_listen_fd < 0 || g_session.input_listen_fd < 0) {
        diag_append("gpu/input socket bind failed"); goto fail;
    }
    atomic_store(&g_session.gpu_thread_run, 1);
    atomic_store(&g_session.input_thread_run, 1);
    pthread_create(&g_session.gpu_thread, NULL, gpu_frame_loop, NULL);
    pthread_create(&g_session.input_thread, NULL, input_accept_loop, NULL);
    diag_append("gpu/input channels ready; frame listener + input acceptor started");

    /* 阶段 8：设备桥端点 */
    for (int i = 0; i < TIDE_DEV_COUNT; i++) {
        char path[600];
        if (tide_device_socket(dir, i, path, sizeof(path)) == 0)
            g_session.device_listen_fd[i] = make_unix_server(path);
    }
    diag_append("device bridges: network/audio/sensor/battery/camera endpoints bound");

    /* 阶段 6：system_server。校验客体产物，缺产物明确失败，不伪造成功。
     * 兼容两种系统树布局：
     *   - 传统：systemRoot/bin/app_process64
     *   - system-as-root（标准 GSI）：systemRoot/system/bin/app_process64
     *
     * 关键修复：ROM zip 由 tools/pack 打包时统一按 0644 写入，解包落到
     * app 私有目录后可执行文件不带 +x。这里用 F_OK 判断"文件是否存在"，
     * 存在即就地 chmod 0755 补齐执行位（app 对自己的 filesDir 有所有权），
     * 避免把"权限位丢失"误判成"客体产物缺失"。只有文件真的不存在才报错。
     */
    char app_process[800];
    snprintf(app_process, sizeof(app_process), "%s/bin/app_process64", root);
    if (access(app_process, F_OK) != 0) {
        snprintf(app_process, sizeof(app_process), "%s/system/bin/app_process64", root);
    }
    if (access(app_process, F_OK) != 0) {
        char m[600];
        snprintf(m, sizeof(m), "guest artifact missing: %s (need AOSP app_process64)", app_process);
        diag_append(m);
        diag_append("session ready through stage 8 endpoints; system_server requires guest AOSP build");
        pthread_mutex_unlock(&g_session.state_lock);
        return JNI_FALSE; /* 明确失败：阶段 6 未完成 */
    }
    if (access(app_process, X_OK) != 0) {
        if (chmod(app_process, 0755) == 0) {
            diag_append("app_process64: restored exec bit (0644 -> 0755) from unpacked ROM");
        } else {
            char m[600];
            snprintf(m, sizeof(m), "app_process64: chmod failed: %s", strerror(errno));
            diag_append(m);
        }
    }

    /* APEX 运行时体检：GSI 把 bionic/ART 放进 APEX，展开后应位于
     * <root>/apex/com.android.runtime 与 <root>/apex/com.android.art（system-as-root
     * 下即 <root>/system/apex/...）。逐项检查关键库，如实记录，缺什么报什么。*/
    char apex_root[600];
    snprintf(apex_root, sizeof(apex_root), "%s/apex", root);
    if (access(apex_root, X_OK) != 0) {
        snprintf(apex_root, sizeof(apex_root), "%s/system/apex", root);
    }
    const char *rt_libs[] = {
        "com.android.runtime/bin/linker64",
        "com.android.runtime/lib64/bionic/libc.so",
        "com.android.art/lib64/libart.so",
    };
    int apex_ok = 0;
    for (unsigned i = 0; i < sizeof(rt_libs) / sizeof(rt_libs[0]); i++) {
        char p[900];
        snprintf(p, sizeof(p), "%s/%s", apex_root, rt_libs[i]);
        if (access(p, F_OK) == 0) {
            apex_ok++;
            /* linker64 是 ELF 解释器，同样需要执行位；解包丢 +x 时补齐 */
            if (access(p, X_OK) != 0) (void)chmod(p, 0755);
        } else {
            char m[960]; snprintf(m, sizeof(m), "apex runtime missing: %s", rt_libs[i]); diag_append(m);
        }
    }
    char am[600];
    snprintf(am, sizeof(am), "APEX runtime: %d/3 core libs present at %s", apex_ok, apex_root);
    diag_append(am);

    /* 用 CLOEXEC pipe 回传子进程 exec 的真实结果：
     * 父进程读不到字节（EOF，写端随 exec 成功自动关闭）= exec 成功；
     * 读到 4 字节 errno = exec 失败。彻底消除"fork 成功就报已启动"的伪成功。 */
    int exec_pipe[2];
    if (pipe(exec_pipe) != 0) {
        diag_append("exec status pipe failed");
        pthread_mutex_unlock(&g_session.state_lock);
        return JNI_FALSE;
    }
    fcntl(exec_pipe[1], F_SETFD, FD_CLOEXEC);

    pid_t pid = fork();
    if (pid == 0) {
        close(exec_pipe[0]);
        setenv("TIDE_GUEST_PROPERTY", prop, 1);
        setenv("TIDE_GUEST_LINKER", linker, 1);
        setenv("TIDE_GUEST_GPU_SOCKET", gpu, 1);
        setenv("TIDE_GUEST_INPUT_SOCKET", input, 1);
        setenv("TIDE_GUEST_APEX_ROOT", apex_root, 1);  /* 客体 shim 据此重映射 /apex */
        /* 把 APEX 运行时库目录前置到 LD_LIBRARY_PATH，bionic 优先于宿主库 */
        char ldpath[1400];
        snprintf(ldpath, sizeof(ldpath),
                 "%s/com.android.runtime/lib64/bionic:%s/com.android.art/lib64:%s/lib64:%s",
                 apex_root, apex_root, root, root);
        setenv("LD_LIBRARY_PATH", ldpath, 1);
        /* framework 路径同样兼容两种布局 */
        char fwdir[800];
        snprintf(fwdir, sizeof(fwdir), "%s/framework", root);
        if (access(fwdir, X_OK) != 0) snprintf(fwdir, sizeof(fwdir), "%s/system/framework", root);
        char classpath[1200];
        snprintf(classpath, sizeof(classpath), "-Djava.class.path=%s:%s/oat/arm64", fwdir, fwdir);
        execl(app_process, "app_process64", classpath,
              "com.android.server.SystemServer", (char *)NULL);
        int e = errno;
        ssize_t ignored = write(exec_pipe[1], &e, sizeof(e));
        (void)ignored;
        _exit(127);
    }
    close(exec_pipe[1]);
    int exec_errno = 0;
    ssize_t got = read(exec_pipe[0], &exec_errno, sizeof(exec_errno));
    close(exec_pipe[0]);
    if (got > 0) {
        int st; waitpid(pid, &st, 0);
        char m[600];
        snprintf(m, sizeof(m), "system_server exec failed (errno=%d: %s): %s",
                 exec_errno, strerror(exec_errno), app_process);
        diag_append(m);
        pthread_mutex_unlock(&g_session.state_lock);
        return JNI_FALSE; /* exec 真实失败，明确回报，不伪造 */
    }
    g_session.server_pid = pid;
    snprintf(msg, sizeof(msg), "system_server spawned pid=%d (exec confirmed)", pid);
    diag_append(msg);
    pthread_mutex_unlock(&g_session.state_lock);
    return JNI_TRUE;

fail:
    pthread_mutex_unlock(&g_session.state_lock);
    return JNI_FALSE;
}

/* ---------- JNI: 存活 / 诊断 / 停止 ---------- */
JNIEXPORT jboolean JNICALL
Java_com_tidebox_vm_nativeapi_TideNative_serverAlive(JNIEnv *env, jclass cls) {
    (void)env; (void)cls;
    if (g_session.server_pid <= 0) return JNI_FALSE;
    int status = 0;
    pid_t r = waitpid(g_session.server_pid, &status, WNOHANG);
    if (r == 0) return JNI_TRUE;
    g_session.server_pid = -1;
    return JNI_FALSE;
}

JNIEXPORT jstring JNICALL
Java_com_tidebox_vm_nativeapi_TideNative_diagnostics(JNIEnv *env, jclass cls) {
    (void)cls;
    char full[20000];
    pthread_mutex_lock(&g_session.diag_lock);
    snprintf(full, sizeof(full), "%s--- property snapshot ---\n", g_session.diag);
    pthread_mutex_unlock(&g_session.diag_lock);
    if (g_session.props) {
        char snap[12000];
        int n = tide_prop_snapshot(g_session.props, snap, sizeof(snap));
        size_t used = strlen(full);
        if (used + strlen(snap) < sizeof(full)) strcat(full, snap);
        char tail[256];
        snprintf(tail, sizeof(tail), "(total %d properties)\n", n);
        used = strlen(full);
        if (used + strlen(tail) < sizeof(full)) strcat(full, tail);
    }
    return (*env)->NewStringUTF(env, full);
}

JNIEXPORT void JNICALL
Java_com_tidebox_vm_nativeapi_TideNative_stopServer(JNIEnv *env, jclass cls) {
    (void)env; (void)cls;
    atomic_store(&g_session.gpu_thread_run, 0);
    atomic_store(&g_session.input_thread_run, 0);
    if (g_session.gpu_listen_fd >= 0) {
        shutdown(g_session.gpu_listen_fd, SHUT_RDWR);
        close(g_session.gpu_listen_fd);
        g_session.gpu_listen_fd = -1;
    }
    if (g_session.input_listen_fd >= 0) {
        shutdown(g_session.input_listen_fd, SHUT_RDWR);
        pthread_mutex_lock(&g_session.input_lock);
        if (g_session.input_client_fd >= 0) { close(g_session.input_client_fd); g_session.input_client_fd = -1; }
        pthread_mutex_unlock(&g_session.input_lock);
    }
    pthread_join(g_session.gpu_thread, NULL);
    pthread_join(g_session.input_thread, NULL);
    if (g_session.server_pid > 0) {
        kill(g_session.server_pid, SIGTERM);
        int st; waitpid(g_session.server_pid, &st, 0);
        g_session.server_pid = -1;
    }
    if (g_session.input_listen_fd >= 0) { close(g_session.input_listen_fd); g_session.input_listen_fd = -1; }
    for (int i = 0; i < TIDE_DEV_COUNT; i++) {
        if (g_session.device_listen_fd[i] >= 0) { close(g_session.device_listen_fd[i]); g_session.device_listen_fd[i] = -1; }
    }
    tide_prop_free(g_session.props); g_session.props = NULL;
    tide_binder_free(g_session.binder); g_session.binder = NULL;
    diag_append("session stopped");
}

/* ---------- JNI: 阶段 5-8 真实数据回报 ---------- */
JNIEXPORT jint JNICALL
Java_com_tidebox_vm_nativeapi_TideNative_serviceCount(JNIEnv *env, jclass cls) {
    (void)env; (void)cls;
    return g_session.binder ? (jint)tide_binder_count(g_session.binder) : 0;
}

JNIEXPORT jstring JNICALL
Java_com_tidebox_vm_nativeapi_TideNative_serviceList(JNIEnv *env, jclass cls) {
    (void)cls;
    char buf[4096];
    if (g_session.binder) tide_binder_list(g_session.binder, buf, sizeof(buf));
    else buf[0] = '\0';
    return (*env)->NewStringUTF(env, buf);
}

JNIEXPORT jlong JNICALL
Java_com_tidebox_vm_nativeapi_TideNative_frameSeq(JNIEnv *env, jclass cls) {
    (void)env; (void)cls;
    return (jlong)atomic_load(&g_session.frame_seq);
}

JNIEXPORT jboolean JNICALL
Java_com_tidebox_vm_nativeapi_TideNative_injectTouch(
        JNIEnv *env, jclass cls, jint type, jint x, jint y, jint pointerId) {
    (void)env; (void)cls;
    pthread_mutex_lock(&g_session.input_lock);
    int fd = g_session.input_client_fd;
    if (fd < 0) { pthread_mutex_unlock(&g_session.input_lock); return JNI_FALSE; }
    tide_input_event_t ev;
    memset(&ev, 0, sizeof(ev));
    ev.magic = TIDE_INPUT_MAGIC;
    ev.type = (uint32_t)type;
    ev.x = x; ev.y = y;
    ev.pointer_id = pointerId;
    struct timespec ts;
    clock_gettime(CLOCK_MONOTONIC, &ts);
    ev.down_time_ns = (uint64_t)ts.tv_sec * 1000000000ULL + (uint64_t)ts.tv_nsec;
    ssize_t n = send(fd, &ev, sizeof(ev), MSG_NOSIGNAL);
    pthread_mutex_unlock(&g_session.input_lock);
    return n == (ssize_t)sizeof(ev) ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jstring JNICALL
Java_com_tidebox_vm_nativeapi_TideNative_deviceBridges(JNIEnv *env, jclass cls) {
    (void)cls;
    char buf[2048];
    buf[0] = '\0';
    size_t used = 0;
    for (int i = 0; i < TIDE_DEV_COUNT; i++) {
        int n = snprintf(buf + used, sizeof(buf) - used, "%s=%s\n",
                         tide_device_name(i), g_session.device_listen_fd[i] >= 0 ? "bound" : "off");
        if (n <= 0 || (size_t)n >= sizeof(buf) - used) break;
        used += (size_t)n;
    }
    return (*env)->NewStringUTF(env, buf);
}
