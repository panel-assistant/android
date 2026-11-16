/* Host stand-in for src/props.c in the Python recovery drivers: one file per property under
 * PROPS_FIXTURE_DIR, the directory their setprop script writes. */
#include "props.h"

#include <stdio.h>
#include <string.h>

#ifndef PROPS_FIXTURE_DIR
#error "PROPS_FIXTURE_DIR must name the per-run property directory"
#endif

static const char *path_of(const char *name) {
    static char paths[4][1024]; static unsigned next;
    char *path = paths[next++ % 4];
    snprintf(path, 1024, "%s/%s", PROPS_FIXTURE_DIR, name);
    return path;
}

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
