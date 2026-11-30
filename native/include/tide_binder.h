/*
 * TideBox 实例内 Binder 域 —— 独立实现（clean-room）
 *
 * 语义（学自 Binder 的公开模型）：
 *   - service 名 -> handle 注册表（addService / getService / listServices）；
 *   - handle -> 事务处理函数，transact(code, data) 按 handle 路由；
 *   - 所有状态仅在本实例内，绝不接触宿主 servicemanager 或 /dev/binder。
 */
#ifndef TIDE_BINDER_H
#define TIDE_BINDER_H

#include <stddef.h>
#include <stdint.h>

#ifdef __cplusplus
extern "C" {
#endif

typedef struct tide_binder tide_binder_t;
typedef int (*tide_binder_handler)(uint32_t code, const void *data, size_t len, void *opaque);

tide_binder_t *tide_binder_new(void);
void tide_binder_free(tide_binder_t *b);

/* 返回一个正数 handle；同名重复注册返回已有 handle 的负值取反？这里返回已有 handle */
uint64_t tide_binder_add_service(tide_binder_t *b, const char *name, uint64_t handle);
uint64_t tide_binder_get_service(const tide_binder_t *b, const char *name); /* 0 = 未注册 */
int tide_binder_count(const tide_binder_t *b);

int tide_binder_register_handler(tide_binder_t *b, uint64_t handle,
                                 tide_binder_handler cb, void *opaque);
/* 返回 handler 返回值；handle/无 handler 返回 -1 */
int tide_binder_transact(tide_binder_t *b, uint64_t handle, uint32_t code,
                         const void *data, size_t len);
int tide_binder_list(const tide_binder_t *b, char *buf, size_t len);

#ifdef __cplusplus
}
#endif
#endif /* TIDE_BINDER_H */
