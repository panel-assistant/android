/* Host stand-in for src/props.c in the Python recovery drivers: one file per property under
 * PROPS_FIXTURE_DIR, and init's adbd side of ctl.stop and ctl.restart. Flag files the drivers
 * create change ctl.restart: `block` holds it, as a slow init would, `fail` and `fail-open` refuse it, `restarts` logs it, `reopening` marks it. */
#include "props.h"

#include <errno.h>
#include <stdio.h>
#include <string.h>
#include <unistd.h>

#ifndef PROPS_FIXTURE_DIR
#error "PROPS_FIXTURE_DIR must name the per-run property directory"
#endif

static const char *path_of(const char *name) {
    static char paths[4][1024]; static unsigned next;
    char *path = paths[next++ % 4];
    snprintf(path, 1024, "%s/%s", PROPS_FIXTURE_DIR, name);
    return path;
}

static int put(const char *name, const char *value) {
    FILE *file = fopen(path_of(name), "w");
    if (!file) return -1;
    int failed = fputs(value, file) < 0;
    return fclose(file) || failed ? -1 : 0;
}

static int exists(const char *name) { return access(path_of(name), F_OK) == 0; }

int props_get(const char *name, char *out, size_t capacity) {
    char text[1024] = "";
    FILE *file = fopen(path_of(name), "r");
    if (file) {
        size_t used = fread(text, 1, sizeof text - 1, file);
        text[used] = 0;
        fclose(file);
    }
    text[strcspn(text, "\r\n")] = 0;
    if (strlen(text) >= capacity) return -1;
    memcpy(out, text, strlen(text) + 1);
    return 0;
}

int props_set(const char *name, const char *value) {
    if (put(name, value)) return -1;
    if (!strcmp(name, "ctl.restart")) {
        FILE *log = fopen(path_of("restarts"), "a");
        if (!log || fputs("restart\n", log) < 0 || fclose(log)) return -1;
        if (put("reopening", "")) return -1;
        while (exists("block")) usleep(10000);
        if (exists("fail") || exists("fail-open")) return -1;
        return put("init.svc.adbd", "running") || put("tcp", "0: 00000000:15B3 00000000:0000 0A\n") ? -1 : 0;
    }
    if (!strcmp(name, "ctl.stop"))
        return put("init.svc.adbd", "stopped") || put("tcp", "") ? -1 : 0;
    return 0;
}
