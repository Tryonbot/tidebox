/*
 * TideBox 实例内 Binder 域实现（clean-room）
 * service 注册表 + handle -> handler 事务路由，全部状态仅在本实例内。
 */
#include "tide_binder.h"

#include <stdio.h>
#include <stdlib.h>
#include <string.h>

typedef struct {
    char name[128];
    uint64_t handle;
} tide_service_entry_t;

typedef struct {
    uint64_t handle;
    tide_binder_handler cb;
    void *opaque;
} tide_handler_entry_t;

struct tide_binder {
    tide_service_entry_t *services;
    int service_count;
    int service_cap;
    tide_handler_entry_t *handlers;
    int handler_count;
    int handler_cap;
    uint64_t next_handle;
};

tide_binder_t *tide_binder_new(void) {
    tide_binder_t *b = (tide_binder_t *)calloc(1, sizeof(tide_binder_t));
    if (!b) return NULL;
    b->service_cap = 32;
    b->handler_cap = 32;
    b->next_handle = 1;
    b->services = (tide_service_entry_t *)calloc((size_t)b->service_cap, sizeof(tide_service_entry_t));
    b->handlers = (tide_handler_entry_t *)calloc((size_t)b->handler_cap, sizeof(tide_handler_entry_t));
    if (!b->services || !b->handlers) {
        free(b->services); free(b->handlers); free(b);
        return NULL;
    }
    return b;
}

void tide_binder_free(tide_binder_t *b) {
    if (!b) return;
    free(b->services);
    free(b->handlers);
    free(b);
}

uint64_t tide_binder_add_service(tide_binder_t *b, const char *name, uint64_t handle) {
    if (!b || !name) return 0;
    uint64_t existing = tide_binder_get_service(b, name);
    if (existing != 0) return existing;
    if (b->service_count >= b->service_cap) {
        int nc = b->service_cap * 2;
        tide_service_entry_t *ne = (tide_service_entry_t *)realloc(
            b->services, (size_t)nc * sizeof(tide_service_entry_t));
        if (!ne) return 0;
        b->services = ne;
        b->service_cap = nc;
    }
    uint64_t h = handle ? handle : b->next_handle++;
    snprintf(b->services[b->service_count].name, sizeof(b->services[b->service_count].name), "%s", name);
    b->services[b->service_count].handle = h;
    b->service_count++;
    if (h >= b->next_handle) b->next_handle = h + 1;
    return h;
}

uint64_t tide_binder_get_service(const tide_binder_t *b, const char *name) {
    if (!b || !name) return 0;
    for (int i = 0; i < b->service_count; i++) {
        if (strcmp(b->services[i].name, name) == 0) return b->services[i].handle;
    }
    return 0;
}

int tide_binder_count(const tide_binder_t *b) {
    return b ? b->service_count : 0;
}

int tide_binder_register_handler(tide_binder_t *b, uint64_t handle,
                                 tide_binder_handler cb, void *opaque) {
    if (!b || !cb || handle == 0) return -1;
    for (int i = 0; i < b->handler_count; i++) {
        if (b->handlers[i].handle == handle) {
            b->handlers[i].cb = cb;
            b->handlers[i].opaque = opaque;
            return 0;
        }
    }
    if (b->handler_count >= b->handler_cap) {
        int nc = b->handler_cap * 2;
        tide_handler_entry_t *ne = (tide_handler_entry_t *)realloc(
            b->handlers, (size_t)nc * sizeof(tide_handler_entry_t));
        if (!ne) return -2;
        b->handlers = ne;
        b->handler_cap = nc;
    }
    b->handlers[b->handler_count].handle = handle;
    b->handlers[b->handler_count].cb = cb;
    b->handlers[b->handler_count].opaque = opaque;
    b->handler_count++;
    return 0;
}

int tide_binder_transact(tide_binder_t *b, uint64_t handle, uint32_t code,
                         const void *data, size_t len) {
    if (!b) return -1;
    for (int i = 0; i < b->handler_count; i++) {
        if (b->handlers[i].handle == handle) {
            return b->handlers[i].cb(code, data, len, b->handlers[i].opaque);
        }
    }
    return -1; /* 无 handler：明确失败 */
}

int tide_binder_list(const tide_binder_t *b, char *buf, size_t len) {
    if (!b || !buf || len == 0) return 0;
    size_t used = 0;
    int written = 0;
    for (int i = 0; i < b->service_count; i++) {
        int n = snprintf(buf + used, len - used, "%s [handle=%llu]\n",
                         b->services[i].name, (unsigned long long)b->services[i].handle);
        if (n <= 0 || (size_t)n >= len - used) break;
        used += (size_t)n;
        written++;
    }
    buf[used] = '\0';
    return written;
}
