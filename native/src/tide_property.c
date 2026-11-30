/*
 * TideBox 私有 property 服务实现（clean-room）
 * 只读键 ro.* 一旦落定不可改写；新增键走追加；变更时通知监听者。
 */
#include "tide_property.h"

#include <stdio.h>
#include <stdlib.h>
#include <string.h>

typedef struct {
    char key[128];
    char value[512];
} tide_prop_entry_t;

typedef struct {
    tide_prop_listener cb;
    void *opaque;
} tide_prop_listener_entry_t;

struct tide_prop_store {
    tide_prop_entry_t *entries;
    int count;
    int capacity;
    tide_prop_listener_entry_t listeners[16];
    int listener_count;
};

static char *tide_strdup(const char *s) {
    size_t n = strlen(s) + 1;
    char *p = (char *)malloc(n);
    if (p) memcpy(p, s, n);
    return p;
}

tide_prop_store_t *tide_prop_new(void) {
    tide_prop_store_t *s = (tide_prop_store_t *)calloc(1, sizeof(tide_prop_store_t));
    if (!s) return NULL;
    s->capacity = 32;
    s->entries = (tide_prop_entry_t *)calloc((size_t)s->capacity, sizeof(tide_prop_entry_t));
    if (!s->entries) { free(s); return NULL; }
    return s;
}

void tide_prop_free(tide_prop_store_t *s) {
    if (!s) return;
    free(s->entries);
    free(s);
}

static int find_index(const tide_prop_store_t *s, const char *key) {
    for (int i = 0; i < s->count; i++) {
        if (strcmp(s->entries[i].key, key) == 0) return i;
    }
    return -1;
}

int tide_prop_set(tide_prop_store_t *s, const char *key, const char *value) {
    if (!s || !key || !value) return -3;
    int idx = find_index(s, key);
    if (idx >= 0) {
        if (strncmp(key, "ro.", 3) == 0) return -1; /* 只读键拒绝改写 */
        snprintf(s->entries[idx].value, sizeof(s->entries[idx].value), "%s", value);
    } else {
        if (s->count >= s->capacity) {
            int nc = s->capacity * 2;
            tide_prop_entry_t *ne = (tide_prop_entry_t *)realloc(
                s->entries, (size_t)nc * sizeof(tide_prop_entry_t));
            if (!ne) return -2;
            s->entries = ne;
            s->capacity = nc;
        }
        snprintf(s->entries[s->count].key, sizeof(s->entries[s->count].key), "%s", key);
        snprintf(s->entries[s->count].value, sizeof(s->entries[s->count].value), "%s", value);
        s->count++;
    }
    for (int i = 0; i < s->listener_count; i++) {
        s->listeners[i].cb(key, value, s->listeners[i].opaque);
    }
    return 0;
}

const char *tide_prop_get(const tide_prop_store_t *s, const char *key) {
    if (!s || !key) return NULL;
    int idx = find_index(s, key);
    return idx >= 0 ? s->entries[idx].value : NULL;
}

int tide_prop_count(const tide_prop_store_t *s) {
    return s ? s->count : 0;
}

int tide_prop_load_file(tide_prop_store_t *s, const char *path) {
    if (!s || !path) return -1;
    FILE *f = fopen(path, "r");
    if (!f) return -1;
    char line[1200];
    int loaded = 0;
    while (fgets(line, sizeof(line), f)) {
        char *nl = strpbrk(line, "\r\n");
        if (nl) *nl = '\0';
        char *eq = strchr(line, '=');
        if (!eq || line[0] == '#') continue;
        *eq = '\0';
        /* 去掉 key 两端空白 */
        char *k = line;
        while (*k == ' ' || *k == '\t') k++;
        char *v = eq + 1;
        while (*v == ' ' || *v == '\t') v++;
        if (*k && tide_prop_set(s, k, v) == 0) loaded++;
    }
    fclose(f);
    (void)tide_strdup; /* 保留工具函数以防后续扩展 */
    return loaded;
}

void tide_prop_add_listener(tide_prop_store_t *s, tide_prop_listener cb, void *opaque) {
    if (!s || !cb || s->listener_count >= 16) return;
    s->listeners[s->listener_count].cb = cb;
    s->listeners[s->listener_count].opaque = opaque;
    s->listener_count++;
}

int tide_prop_snapshot(const tide_prop_store_t *s, char *buf, size_t len) {
    if (!s || !buf || len == 0) return 0;
    size_t used = 0;
    int written = 0;
    for (int i = 0; i < s->count; i++) {
        int n = snprintf(buf + used, len - used, "%s=%s\n",
                         s->entries[i].key, s->entries[i].value);
        if (n <= 0 || (size_t)n >= len - used) break;
        used += (size_t)n;
        written++;
    }
    buf[used] = '\0';
    return written;
}
