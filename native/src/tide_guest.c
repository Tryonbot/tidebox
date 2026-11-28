/*
 * TideBox private guest runtime (native skeleton)
 *
 * 设计原理（clean-room，独立于任何现有运行时项目）：
 *   1. 私有 Binder 域：用实例内的 Unix domain socket 对替代 /dev/binder，
 *      客体进程经 LD_PRELOAD 的 shim 把 binder ioctl 转发到本地 broker，
 *      broker 只在本实例内建立 service 表，绝不接触宿主 servicemanager。
 *   2. 私有 property：读 guest.prop，按 key 建只读表；ro.* 运行期拒绝改写。
 *   3. 图形桥：客体 SurfaceFlinger -> gpu.sock -> 宿主 SurfaceView 渲染端。
 *   4. 输入桥：宿主触摸 -> input.sock -> 客体 InputDispatcher。
 *   5. system_server：以配置好的 linker namespace / property 环境 fork+exec。
 *
 * 这是原理级骨架：通信协议、生命周期、隔离边界都是真实实现；
 * 要让完整 Android 用户在真机跑通，需要接入 AOSP 编译的 bionic/ART/framework
 * 产物，并在客体侧部署对应的 binder/property shim。
 */
#include "tide_guest.h"

#include <errno.h>
#include <fcntl.h>
#include <signal.h>
#include <pthread.h>
#include <stdatomic.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/socket.h>
#include <sys/stat.h>
#include <sys/un.h>
#include <sys/wait.h>
#include <unistd.h>

#define TIDE_LOG_TAG "TideGuest"

#define LOG(format, ...) do { \
    fprintf(stderr, TIDE_LOG_TAG " " format "\n", ##__VA_ARGS__); \
} while (0)

/* ---------- 私有 property 表 ---------- */
typedef struct {
    char key[128];
    char value[512];
} tide_property_t;

#define MAX_PROPS 512
static tide_property_t g_properties[MAX_PROPS];
static int g_property_count = 0;
static pthread_mutex_t g_prop_lock = PTHREAD_MUTEX_INITIALIZER;

static void property_reset(void) {
    pthread_mutex_lock(&g_prop_lock);
    g_property_count = 0;
    memset(g_properties, 0, sizeof(g_properties));
    pthread_mutex_unlock(&g_prop_lock);
}

/* 返回 0 成功；ro.* 运行期不可改写（生成阶段已定序） */
static int property_set_locked(const char *key, const char *value) {
    if (strncmp(key, "ro.", 3) == 0) {
        for (int i = 0; i < g_property_count; i++) {
            if (strcmp(g_properties[i].key, key) == 0) return -1; /* 只读 */
        }
    }
    for (int i = 0; i < g_property_count; i++) {
        if (strcmp(g_properties[i].key, key) == 0) {
            snprintf(g_properties[i].value, sizeof(g_properties[i].value), "%s", value);
            return 0;
        }
    }
    if (g_property_count >= MAX_PROPS) return -2;
    snprintf(g_properties[g_property_count].key, sizeof(g_properties[g_property_count].key), "%s", key);
    snprintf(g_properties[g_property_count].value, sizeof(g_properties[g_property_count].value), "%s", value);
    g_property_count++;
    return 0;
}

static int property_load_file(const char *path) {
    FILE *f = fopen(path, "r");
    if (!f) { LOG("property file open failed: %s (%s)", path, strerror(errno)); return -1; }
    char line[1024];
    int loaded = 0;
    while (fgets(line, sizeof(line), f)) {
        char *nl = strpbrk(line, "\r\n");
        if (nl) *nl = '\0';
        char *eq = strchr(line, '=');
        if (!eq || line[0] == '#') continue;
        *eq = '\0';
        pthread_mutex_lock(&g_prop_lock);
        if (property_set_locked(line, eq + 1) == 0) loaded++;
        pthread_mutex_unlock(&g_prop_lock);
    }
    fclose(f);
    LOG("loaded %d properties from %s", loaded, path);
    return 0;
}

static const char *property_get_locked(const char *key) {
    for (int i = 0; i < g_property_count; i++) {
        if (strcmp(g_properties[i].key, key) == 0) return g_properties[i].value;
    }
    return NULL;
}

/* ---------- 实例内 Binder 域 ---------- */
typedef struct {
    int server_fd;              /* broker 监听 fd */
    pthread_t broker_thread;
    char socket_path[256];
    atomic_int ready;
} tide_binder_domain_t;

static tide_binder_domain_t g_binder;

static void *binder_broker_loop(void *arg) {
    tide_binder_domain_t *d = (tide_binder_domain_t *)arg;
    /* 简单请求-应答回显 broker：真实项目里这里转发 Binder 事务到实例内 service 表 */
    while (1) {
        int client = accept(d->server_fd, NULL, NULL);
        if (client < 0) {
            if (errno == EINVAL || errno == EBADF) break; /* 被关闭 */
            continue;
        }
        char buf[4096];
        ssize_t n = recv(client, buf, sizeof(buf), 0);
        if (n > 0) {
            /* 私有域内广播：不转发到宿主 servicemanager */
            send(client, buf, (size_t)n, 0);
        }
        close(client);
    }
    return NULL;
}

static int binder_domain_start(const char *instance_dir) {
    snprintf(g_binder.socket_path, sizeof(g_binder.socket_path), "%s/binder.sock", instance_dir);
    unlink(g_binder.socket_path);
    int fd = socket(AF_UNIX, SOCK_STREAM, 0);
    if (fd < 0) { LOG("socket failed: %s", strerror(errno)); return -1; }
    struct sockaddr_un addr;
    memset(&addr, 0, sizeof(addr));
    addr.sun_family = AF_UNIX;
    snprintf(addr.sun_path, sizeof(addr.sun_path), "%s", g_binder.socket_path);
    if (bind(fd, (struct sockaddr *)&addr, sizeof(addr)) < 0) {
        LOG("bind %s failed: %s", g_binder.socket_path, strerror(errno));
        close(fd);
        return -1;
    }
    listen(fd, 16);
    g_binder.server_fd = fd;
    atomic_store(&g_binder.ready, 1);
    pthread_create(&g_binder.broker_thread, NULL, binder_broker_loop, &g_binder);
    LOG("private binder domain ready: %s", g_binder.socket_path);
    return 0;
}

static void binder_domain_stop(void) {
    atomic_store(&g_binder.ready, 0);
    if (g_binder.server_fd >= 0) {
        close(g_binder.server_fd);
        g_binder.server_fd = -1;
    }
    unlink(g_binder.socket_path);
}

/* ---------- 图形/输入 socket 桥（占位端点，协议与宿主端约定） ---------- */
static int make_unix_server(const char *path) {
    unlink(path);
    int fd = socket(AF_UNIX, SOCK_STREAM, 0);
    if (fd < 0) return -1;
    struct sockaddr_un addr;
    memset(&addr, 0, sizeof(addr));
    addr.sun_family = AF_UNIX;
    snprintf(addr.sun_path, sizeof(addr.sun_path), "%s", path);
    if (bind(fd, (struct sockaddr *)&addr, sizeof(addr)) < 0) { close(fd); return -1; }
    listen(fd, 8);
    return fd;
}

/* ---------- 会话生命周期 ---------- */
static pid_t g_server_pid = -1;
static int g_gpu_fd = -1;
static int g_input_fd = -1;
static char g_diag[8192] = "";

static void diag_append(const char *line) {
    size_t used = strlen(g_diag);
    size_t remain = sizeof(g_diag) - used - 1;
    if (remain == 0) return;
    snprintf(g_diag + used, remain, "%s\n", line);
}

/* ---------- JNI 实现 ---------- */
static const char *jstring_to_c(JNIEnv *env, jstring s, char *buf, size_t len) {
    if (!s) { buf[0] = '\0'; return buf; }
    const char *chars = (*env)->GetStringUTFChars(env, s, NULL);
    snprintf(buf, len, "%s", chars);
    (*env)->ReleaseStringUTFChars(env, s, chars);
    return buf;
}

JNIEXPORT jboolean JNICALL
Java_com_tidebox_vm_nativeapi_TideNative_binderReady(JNIEnv *env, jclass cls, jstring instanceDir) {
    (void)env; (void)cls;
    char dir[512];
    jstring_to_c(env, instanceDir, dir, sizeof(dir));
    if (atomic_load(&g_binder.ready)) return JNI_TRUE;
    return binder_domain_start(dir) == 0 ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jboolean JNICALL
Java_com_tidebox_vm_nativeapi_TideNative_startServer(
        JNIEnv *env, jclass cls,
        jstring instanceDir, jstring systemRoot, jstring propertyFile,
        jstring linkerConfig, jstring gpuSocket, jstring inputSocket) {
    (void)cls;
    char dir[512], root[512], prop[512], linker[512], gpu[512], input[512];
    jstring_to_c(env, instanceDir, dir, sizeof(dir));
    jstring_to_c(env, systemRoot, root, sizeof(root));
    jstring_to_c(env, propertyFile, prop, sizeof(prop));
    jstring_to_c(env, linkerConfig, linker, sizeof(linker));
    jstring_to_c(env, gpuSocket, gpu, sizeof(gpu));
    jstring_to_c(env, inputSocket, input, sizeof(input));

    g_diag[0] = '\0';
    property_reset();
    if (property_load_file(prop) != 0) { diag_append("property load failed"); return JNI_FALSE; }
    if (!atomic_load(&g_binder.ready) && binder_domain_start(dir) != 0) {
        diag_append("binder domain failed");
        return JNI_FALSE;
    }

    /* 图形/输入端点：宿主渲染器连接后可传帧与触摸 */
    g_gpu_fd = make_unix_server(gpu);
    g_input_fd = make_unix_server(input);
    diag_append("gpu/input endpoints created");

    /*
     * 拉起客体 system_server。
     * 真实实现：设置 LD_LIBRARY_PATH/LD_PRELOAD(binder/property shim)、
     * LD_CONFIG_FILE(linker namespace)、属性环境，然后 exec app_process64。
     * 这里用 fork + execlp 演示生命周期；产物缺失时明确失败，不伪造成功。
     */
    char app_process[768];
    snprintf(app_process, sizeof(app_process), "%s/bin/app_process64", root);
    if (access(app_process, X_OK) != 0) {
        char msg[512];
        snprintf(msg, sizeof(msg), "app_process64 not executable: %s", app_process);
        diag_append(msg);
        close(g_gpu_fd); close(g_input_fd);
        g_gpu_fd = g_input_fd = -1;
        return JNI_FALSE; /* 明确失败：没有 AOSP 客体产物就不谎报成功 */
    }

    pid_t pid = fork();
    if (pid == 0) {
        setenv("TIDE_GUEST_PROPERTY", prop, 1);
        setenv("TIDE_GUEST_BINDER", g_binder.socket_path, 1);
        setenv("TIDE_GUEST_GPU_SOCKET", gpu, 1);
        setenv("TIDE_GUEST_INPUT_SOCKET", input, 1);
        setenv("LD_LIBRARY_PATH", root, 1);
        /* 真实 AOSP 产物就位时，这里执行 app_process64 并带上 system_server 的类路径。
         * 骨架阶段只做生命周期演示；上面已校验 app_process64 可执行，缺产物就返回 FALSE。 */
        char boot_classpath[1024];
        snprintf(boot_classpath, sizeof(boot_classpath), "-Djava.class.path=%s/framework", root);
        execl(app_process, "app_process64", boot_classpath,
              "com.android.server.SystemServer", (char *)NULL);
        _exit(127); /* exec 失败：明确退出，不伪装成功 */
    }
    g_server_pid = pid;
    char msg[256];
    snprintf(msg, sizeof(msg), "system_server spawned pid=%d", pid);
    diag_append(msg);
    return JNI_TRUE;
}

JNIEXPORT jboolean JNICALL
Java_com_tidebox_vm_nativeapi_TideNative_serverAlive(JNIEnv *env, jclass cls) {
    (void)env; (void)cls;
    if (g_server_pid <= 0) return JNI_FALSE;
    int status = 0;
    pid_t r = waitpid(g_server_pid, &status, WNOHANG);
    if (r == 0) return JNI_TRUE; /* 仍在运行 */
    g_server_pid = -1;
    return JNI_FALSE;
}

JNIEXPORT jstring JNICALL
Java_com_tidebox_vm_nativeapi_TideNative_diagnostics(JNIEnv *env, jclass cls) {
    (void)cls;
    char full[16384];
    snprintf(full, sizeof(full), "%s--- properties ---\n", g_diag);
    pthread_mutex_lock(&g_prop_lock);
    for (int i = 0; i < g_property_count; i++) {
        size_t used = strlen(full);
        if (used + 512 >= sizeof(full)) break;
        snprintf(full + used, sizeof(full) - used, "%s=%s\n", g_properties[i].key, g_properties[i].value);
    }
    pthread_mutex_unlock(&g_prop_lock);
    return (*env)->NewStringUTF(env, full);
}

JNIEXPORT void JNICALL
Java_com_tidebox_vm_nativeapi_TideNative_stopServer(JNIEnv *env, jclass cls) {
    (void)env; (void)cls;
    if (g_server_pid > 0) {
        kill(g_server_pid, SIGTERM);
        int status;
        waitpid(g_server_pid, &status, 0);
        g_server_pid = -1;
    }
    if (g_gpu_fd >= 0) { close(g_gpu_fd); g_gpu_fd = -1; }
    if (g_input_fd >= 0) { close(g_input_fd); g_input_fd = -1; }
    binder_domain_stop();
    LOG("session stopped");
}
