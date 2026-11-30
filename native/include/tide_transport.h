/*
 * TideBox 图形 / 输入 / 设备桥协议 —— 独立实现（clean-room）
 *
 * 图形：客体 SurfaceFlinger 经 gpu.sock 送帧，帧头带序号/尺寸/格式/stride，
 *       像素缓冲经 SCM_RIGHTS 传 fd（ashmem/dmabuf），宿主渲染端按 seq 呈现。
 * 输入：宿主触摸事件经 input.sock 回灌客体 InputDispatcher。
 * 设备：网络/音频/传感器/电池/相机各有独立 socket 端点，由宿主代理。
 */
#ifndef TIDE_TRANSPORT_H
#define TIDE_TRANSPORT_H

#include <stddef.h>
#include <stdint.h>

#ifdef __cplusplus
extern "C" {
#endif

#define TIDE_FRAME_MAGIC   0x54494445u  /* "TIDE" */
#define TIDE_FRAME_VERSION 1u
#define TIDE_INPUT_MAGIC   0x54494E50u  /* "TINP" */

typedef struct {
    uint32_t magic;
    uint16_t version;
    uint16_t header_size;
    uint64_t seq;
    int32_t width;
    int32_t height;
    int32_t format;
    int32_t stride;
    uint32_t fd_count;
    uint64_t timestamp_ns;
} tide_frame_header_t;

typedef enum {
    TIDE_TOUCH_DOWN = 0,
    TIDE_TOUCH_MOVE = 1,
    TIDE_TOUCH_UP   = 2,
    TIDE_KEY        = 3,
} tide_input_type_t;

typedef struct {
    uint32_t magic;
    uint32_t type;
    int32_t x;
    int32_t y;
    int32_t pointer_id;
    uint32_t flags;
    uint64_t down_time_ns;
} tide_input_event_t;

int tide_frame_header_valid(const tide_frame_header_t *h);
int tide_input_event_valid(const tide_input_event_t *e);

/* 通过 Unix socket 传递/接收文件描述符（SCM_RIGHTS） */
int tide_send_fd(int sock, int fd);
int tide_recv_fd(int sock);

enum {
    TIDE_DEV_NETWORK = 0,
    TIDE_DEV_AUDIO,
    TIDE_DEV_SENSOR,
    TIDE_DEV_BATTERY,
    TIDE_DEV_CAMERA,
    TIDE_DEV_COUNT
};
const char *tide_device_name(int kind);
int tide_device_socket(const char *instance_dir, int kind, char *buf, size_t len);

#ifdef __cplusplus
}
#endif
#endif /* TIDE_TRANSPORT_H */
