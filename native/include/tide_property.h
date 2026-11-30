/*
 * TideBox 私有 property 服务 —— 独立实现（clean-room）
 *
 * 语义（学自 Android property 的公开行为，不用其源码）：
 *   - 多个来源按序装载，后装载的非 ro 键覆盖先前值；
 *   - ro.* 键一旦设定即不可改写（生成阶段保证顺序：平台种子先、客体覆盖后）；
 *   - 支持变更监听，便于客体属性服务把变更广播给订阅者。
 */
#ifndef TIDE_PROPERTY_H
#define TIDE_PROPERTY_H

#include <stddef.h>

#ifdef __cplusplus
extern "C" {
#endif

typedef struct tide_prop_store tide_prop_store_t;
typedef void (*tide_prop_listener)(const char *key, const char *value, void *opaque);

tide_prop_store_t *tide_prop_new(void);
void tide_prop_free(tide_prop_store_t *s);

/* 返回 0 成功；ro.* 已存在返回 -1；内存不足返回 -2 */
int tide_prop_set(tide_prop_store_t *s, const char *key, const char *value);
const char *tide_prop_get(const tide_prop_store_t *s, const char *key);
int tide_prop_count(const tide_prop_store_t *s);

/* 按行装载 key=value；忽略空行与 # 注释；返回成功装载行数 */
int tide_prop_load_file(tide_prop_store_t *s, const char *path);

void tide_prop_add_listener(tide_prop_store_t *s, tide_prop_listener cb, void *opaque);

/* 快照写入 buf，返回写入的条目数 */
int tide_prop_snapshot(const tide_prop_store_t *s, char *buf, size_t len);

#ifdef __cplusplus
}
#endif
#endif /* TIDE_PROPERTY_H */
