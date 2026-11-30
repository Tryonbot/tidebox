/*
 * TideBox 图形 / 输入 / 设备桥协议实现（clean-room）
 */
#include "tide_transport.h"

#include <stdio.h>
#include <string.h>
#include <sys/socket.h>
#include <sys/types.h>
#include <time.h>
#include <unistd.h>

int tide_frame_header_valid(const tide_frame_header_t *h) {
    if (!h) return 0;
    if (h->magic != TIDE_FRAME_MAGIC) return 0;
    if (h->version != TIDE_FRAME_VERSION) return 0;
    if (h->header_size != (uint16_t)sizeof(tide_frame_header_t)) return 0;
    if (h->width <= 0 || h->height <= 0 || h->stride <= 0) return 0;
    if (h->fd_count > 8) return 0; /* 一帧最多 8 个 fd（dmabuf planes） */
    return 1;
}

int tide_input_event_valid(const tide_input_event_t *e) {
    if (!e) return 0;
    if (e->magic != TIDE_INPUT_MAGIC) return 0;
    if (e->type > TIDE_KEY) return 0;
    return 1;
}

/* SCM_RIGHTS：把一个 fd 的所有权副本发给对端 */
int tide_send_fd(int sock, int fd) {
    if (sock < 0 || fd < 0) return -1;
    char byte = 'F';
    struct iovec io = { .iov_base = &byte, .iov_len = 1 };
    union {
        struct cmsghdr align;
        char buf[CMSG_SPACE(sizeof(int))];
    } u;
    memset(&u, 0, sizeof(u));
    struct msghdr msg;
    memset(&msg, 0, sizeof(msg));
    msg.msg_iov = &io;
    msg.msg_iovlen = 1;
    msg.msg_control = u.buf;
    msg.msg_controllen = sizeof(u.buf);
    struct cmsghdr *cmsg = CMSG_FIRSTHDR(&msg);
    cmsg->cmsg_level = SOL_SOCKET;
    cmsg->cmsg_type = SCM_RIGHTS;
    cmsg->cmsg_len = CMSG_LEN(sizeof(int));
    memcpy(CMSG_DATA(cmsg), &fd, sizeof(int));
    ssize_t n = sendmsg(sock, &msg, 0);
    return n == 1 ? 0 : -1;
}

int tide_recv_fd(int sock) {
    if (sock < 0) return -1;
    char byte;
    struct iovec io = { .iov_base = &byte, .iov_len = 1 };
    union {
        struct cmsghdr align;
        char buf[CMSG_SPACE(sizeof(int))];
    } u;
    memset(&u, 0, sizeof(u));
    struct msghdr msg;
    memset(&msg, 0, sizeof(msg));
    msg.msg_iov = &io;
    msg.msg_iovlen = 1;
    msg.msg_control = u.buf;
    msg.msg_controllen = sizeof(u.buf);
    ssize_t n = recvmsg(sock, &msg, 0);
    if (n != 1) return -1;
    struct cmsghdr *cmsg = CMSG_FIRSTHDR(&msg);
    if (!cmsg || cmsg->cmsg_level != SOL_SOCKET || cmsg->cmsg_type != SCM_RIGHTS) return -1;
    int fd = -1;
    memcpy(&fd, CMSG_DATA(cmsg), sizeof(int));
    return fd;
}

static const char *kDeviceNames[TIDE_DEV_COUNT] = {
    "network", "audio", "sensor", "battery", "camera"
};

const char *tide_device_name(int kind) {
    if (kind < 0 || kind >= TIDE_DEV_COUNT) return "unknown";
    return kDeviceNames[kind];
}

int tide_device_socket(const char *instance_dir, int kind, char *buf, size_t len) {
    if (!instance_dir || !buf || kind < 0 || kind >= TIDE_DEV_COUNT) return -1;
    int n = snprintf(buf, len, "%s/dev-%s.sock", instance_dir, kDeviceNames[kind]);
    return (n > 0 && (size_t)n < len) ? 0 : -1;
}
