/*
 * TideBox native 核心逻辑自测（不依赖 JNI / Android，gcc 直接编译运行）
 *
 * 验证：
 *   T1 property 按序装载 + 客体覆盖 + ro.* 只读保护 + 变更监听
 *   T2 Binder service 注册表 + handle 分配 + transact 事务路由
 *   T3 帧头/输入事件校验
 *   T4 SCM_RIGHTS 文件描述符传递（socketpair）
 *   T5 设备桥端点路径生成
 *
 * 编译：gcc -std=gnu11 -Wall -Iinclude \
 *       src/tide_property.c src/tide_binder.c src/tide_transport.c src/tide_selftest.c \
 *       -o /tmp/tide_selftest && /tmp/tide_selftest
 */
#include "tide_property.h"
#include "tide_binder.h"
#include "tide_transport.h"
#include "tide_inprocess.h"

#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/socket.h>
#include <sys/stat.h>
#include <fcntl.h>
#include <unistd.h>

static int g_pass = 0, g_fail = 0;
#define CHECK(cond, name) do { \
    if (cond) { printf("  [PASS] %s\n", name); g_pass++; } \
    else { printf("  [FAIL] %s\n", name); g_fail++; } \
} while (0)

static void tide_selftest_diag(const char *line, void *opaque) {
    (void)line;
    int *n = (int *)opaque;
    if (n) (*n)++;
}

static int g_listen_events = 0;
static void on_prop_change(const char *key, const char *value, void *opaque) {
    (void)key; (void)value; (void)opaque;
    g_listen_events++;
}

/* T2 用的事务 handler */
static int echo_handler(uint32_t code, const void *data, size_t len, void *opaque) {
    (void)data;
    int *called = (int *)opaque;
    (*called)++;
    return (int)code + (int)len;
}

static void write_tmp(const char *path, const char *content) {
    FILE *f = fopen(path, "w");
    if (f) { fputs(content, f); fclose(f); }
}

int main(void) {
    char tmpdir[256];
    snprintf(tmpdir, sizeof(tmpdir), "/tmp/tide_selftest_%d", (int)getpid());
    mkdir(tmpdir, 0700);

    printf("\n== T1 property 服务 ==\n");
    {
        tide_prop_store_t *s = tide_prop_new();
        CHECK(s != NULL, "属性存储创建");
        char seed[300], guest[300];
        snprintf(seed, sizeof(seed), "%s/seed.prop", tmpdir);
        snprintf(guest, sizeof(guest), "%s/guest.prop", tmpdir);
        write_tmp(seed, "ro.product.name=seed_device\nro.build.version=17\npersist.sys.theme=dark\n");
        write_tmp(guest, "persist.sys.theme=light\nro.build.version=99\nro.product.name=guest_device\ncustom.key=hello\n");
        tide_prop_add_listener(s, on_prop_change, NULL);
        int n1 = tide_prop_load_file(s, seed);
        int n2 = tide_prop_load_file(s, guest);
        CHECK(n1 == 3, "种子文件装载 3 项");
        /* 客体 4 行里 2 个 ro.* 被只读保护拒绝 -> 实际装载 2 行 */
        CHECK(n2 == 2, "客体文件装载 2 行（2 个 ro 键被拒）");
        CHECK(strcmp(tide_prop_get(s, "persist.sys.theme"), "light") == 0, "非 ro 键被客体覆盖");
        CHECK(strcmp(tide_prop_get(s, "ro.build.version"), "17") == 0, "ro 键保持首次值");
        CHECK(strcmp(tide_prop_get(s, "ro.product.name"), "seed_device") == 0, "ro 键不被客体覆盖");
        CHECK(strcmp(tide_prop_get(s, "custom.key"), "hello") == 0, "客体新增键生效");
        CHECK(tide_prop_count(s) == 4, "最终 4 个唯一键");
        CHECK(tide_prop_set(s, "ro.build.version", "88") == -1, "ro.* 运行期改写被拒");
        CHECK(tide_prop_set(s, "persist.sys.theme", "blue") == 0, "普通键运行期可改");
        CHECK(g_listen_events >= 6, "变更监听器被触发（3 种子 + 2 客体 + 1 运行期）");
        char snap[1024];
        int sc = tide_prop_snapshot(s, snap, sizeof(snap));
        CHECK(sc == 4 && strstr(snap, "custom.key=hello") != NULL, "快照输出完整");
        tide_prop_free(s);
    }

    printf("\n== T2 Binder 域 ==\n");
    {
        tide_binder_t *b = tide_binder_new();
        CHECK(b != NULL, "Binder 域创建");
        uint64_t h1 = tide_binder_add_service(b, "tide.private.property", 0);
        uint64_t h2 = tide_binder_add_service(b, "tide.private.graphics", 0);
        CHECK(h1 == 1 && h2 == 2, "handle 顺序分配");
        CHECK(tide_binder_add_service(b, "tide.private.property", 0) == h1, "同名服务返回既有 handle");
        CHECK(tide_binder_count(b) == 2, "服务数正确");
        CHECK(tide_binder_get_service(b, "tide.private.graphics") == h2, "按名查询 handle");
        CHECK(tide_binder_get_service(b, "not.exist") == 0, "未注册服务返回 0");
        int called = 0;
        tide_binder_register_handler(b, h2, echo_handler, &called);
        int r = tide_binder_transact(b, h2, 7, "abc", 3);
        CHECK(r == 10 && called == 1, "事务按 handle 路由到 handler");
        CHECK(tide_binder_transact(b, h1, 1, "x", 1) == -1, "无 handler 明确失败");
        char list[512];
        tide_binder_list(b, list, sizeof(list));
        CHECK(strstr(list, "tide.private.property") && strstr(list, "tide.private.graphics"), "服务列表输出");
        tide_binder_free(b);
    }

    printf("\n== T3 帧头 / 输入事件校验 ==\n");
    {
        tide_frame_header_t h;
        memset(&h, 0, sizeof(h));
        h.magic = TIDE_FRAME_MAGIC; h.version = TIDE_FRAME_VERSION;
        h.header_size = (uint16_t)sizeof(h);
        h.width = 1080; h.height = 2400; h.stride = 1080; h.fd_count = 1; h.seq = 42;
        CHECK(tide_frame_header_valid(&h) == 1, "合法帧头通过");
        h.magic = 0xDEADBEEF;
        CHECK(tide_frame_header_valid(&h) == 0, "错误 magic 被拒");
        h.magic = TIDE_FRAME_MAGIC; h.width = -1;
        CHECK(tide_frame_header_valid(&h) == 0, "非法尺寸被拒");
        tide_input_event_t e;
        memset(&e, 0, sizeof(e));
        e.magic = TIDE_INPUT_MAGIC; e.type = TIDE_TOUCH_DOWN; e.x = 100; e.y = 200;
        CHECK(tide_input_event_valid(&e) == 1, "合法输入事件通过");
        e.type = 99;
        CHECK(tide_input_event_valid(&e) == 0, "非法事件类型被拒");
    }

    printf("\n== T4 SCM_RIGHTS fd 传递 ==\n");
    {
        int sv[2];
        CHECK(socketpair(AF_UNIX, SOCK_STREAM, 0, sv) == 0, "socketpair 创建");
        int target = open("/dev/null", O_RDONLY);
        CHECK(target >= 0, "打开测试 fd");
        CHECK(tide_send_fd(sv[0], target) == 0, "send_fd 发送");
        int got = tide_recv_fd(sv[1]);
        CHECK(got >= 0, "recv_fd 接收");
        if (got >= 0) {
            char probe;
            CHECK(read(got, &probe, 1) >= 0, "接收的 fd 可用");
            close(got);
        }
        close(target); close(sv[0]); close(sv[1]);
    }

    printf("\n== T5 设备桥端点 ==\n");
    {
        CHECK(strcmp(tide_device_name(TIDE_DEV_NETWORK), "network") == 0, "设备名正确");
        char path[256];
        tide_device_socket("/data/tide/inst1", TIDE_DEV_AUDIO, path, sizeof(path));
        CHECK(strcmp(path, "/data/tide/inst1/dev-audio.sock") == 0, "设备 socket 路径正确");
        CHECK(tide_device_socket("/x", TIDE_DEV_COUNT, path, sizeof(path)) == -1, "非法设备类型被拒");
    }

    printf("\n== T6 进程内兼容层诊断链（不崩溃 / 不伪造）==\n");
    {
        static int diag_lines = 0;
        /* 空 APEX：必须如实失败，且回调拿到诊断行 */
        int r = tide_inprocess_boot("/tmp/tide_nonexistent_apex_for_selftest", "/tmp/fw",
                                    tide_selftest_diag, &diag_lines);
        CHECK(r == 0, "空 APEX 如实失败（不伪造成功）");
        CHECK(diag_lines > 0, "诊断回调收到输出行");
    }

    printf("\n========== 结果: %d PASS / %d FAIL ==========\n", g_pass, g_fail);
    return g_fail == 0 ? 0 : 1;
}
