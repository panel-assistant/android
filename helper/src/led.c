#include "led.h"
#include "util.h"

#include <errno.h>
#include <fcntl.h>
#include <limits.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <strings.h>
#include <sys/ioctl.h>
#include <sys/stat.h>
#include <unistd.h>

#define LED_CLASS_PREFIX "/sys/class/leds/"
#define LED_CLASS_PREFIX_LEN 16u
#define LED_SEG_MAX 64u
#define LED_PAYLOAD_MAX 16u

static const char *led_class_root = "/sys/class/leds";

#ifdef HAPANELD_TEST
void led_set_class_root_for_test(const char *root) {
    led_class_root = (root && *root) ? root : "/sys/class/leds";
}
#endif

// --- sysfs backend (e.g. Tuya TPA10): write "<hold_ms>:RRGGBB" to the avsux animation node --------
#define NODE_ANIM  "/sys/class/leds/avs-pwm-led/avsux_animation"
#define NODE_BTN   "/sys/class/leds/button-backlight/brightness"
// avsux reverts to the idle animation after <duration_ms>; use ~24h so a set colour holds until the
// next command re-issues it.
#define HOLD_MS    86400000L
//
// CAUTION: never write avs-pwm-led/avsux_select or custom_animation — those are firmware-backed and
// reliably reboot the TPA10 (verified 2026-06-03).

// --- ioctl backend (e.g. ZHICAI SMT1019 rk3576): per-channel ioctl on /dev/ledjni, value 0..15 ----
// The node is system:system 0664 with the SELinux-generic `device` label, so an untrusted_app is
// denied the ioctl (EACCES) — but this daemon runs as root. Clean-room protocol, the same one the
// app's led_jni.c uses app-direct on panels that allow it.
#define DEV_LEDJNI  "/dev/ledjni"
#define LEDJNI_R    0xa1
#define LEDJNI_G    0xa2
#define LEDJNI_B    0xa3
#define LEDJNI_OFF  0x99

enum { LED_NONE, LED_SYSFS, LED_LEDJNI };
static int led_backend = LED_NONE;

static int set_rgb_sysfs(int r, int g, int b) {
    char buf[48];
    snprintf(buf, sizeof buf, "%ld:%02X%02X%02X\n", HOLD_MS, clamp(r), clamp(g), clamp(b));
    return write_node(NODE_ANIM, buf);
}

static int set_off_sysfs(void) {
    char buf[48];
    snprintf(buf, sizeof buf, "%ld:000000\n", HOLD_MS);
    return write_node(NODE_ANIM, buf);
}

// 0..255 (HA range) -> 0..15 (the rk3576 ledjni per-channel range), matching led_jni.c's scaler.
int led15(int v) { return (clamp(v) * 15) / 255; }

// Emit the per-channel ioctls on an already-open fd. Split from the open() so unit tests can drive it
// with their own fd (and a wrapped ioctl) — the SMT1019 hardware isn't available to test against.
int led_ledjni_rgb(int fd, int r, int g, int b) {
    int rc = 0;
    if (ioctl(fd, LEDJNI_R, led15(r)) < 0 && rc == 0) rc = -1;
    if (ioctl(fd, LEDJNI_G, led15(g)) < 0 && rc == 0) rc = -1;
    if (ioctl(fd, LEDJNI_B, led15(b)) < 0 && rc == 0) rc = -1;
    return rc;
}

int led_ledjni_off(int fd) {
    return ioctl(fd, LEDJNI_OFF, 0) < 0 ? -1 : 0;
}

static int set_rgb_ledjni(int r, int g, int b) {
    int fd = open(DEV_LEDJNI, O_RDONLY | O_NOCTTY | O_CLOEXEC); // vendor flags plus exec hygiene
    if (fd < 0) return -1;
    int rc = led_ledjni_rgb(fd, r, g, b);
    close(fd);
    return rc;
}

static int set_off_ledjni(void) {
    int fd = open(DEV_LEDJNI, O_RDONLY | O_NOCTTY | O_CLOEXEC);
    if (fd < 0) return -1;
    int rc = led_ledjni_off(fd);
    close(fd);
    return rc;
}

// Pick the backend once: the rk3576 ioctl char-dev if present (app-denied, so it needs us), else the
// sysfs animation node, else none. The two node types don't coexist on a panel.
void led_init(void) {
    int fd = open(DEV_LEDJNI, O_RDONLY | O_NOCTTY | O_CLOEXEC);
    if (fd >= 0) { close(fd); led_backend = LED_LEDJNI; return; }
    if (access(NODE_ANIM, F_OK) == 0) { led_backend = LED_SYSFS; return; }
    led_backend = LED_NONE;
}

const char *led_backend_name(void) {
    return led_backend == LED_LEDJNI ? "ledjni" : led_backend == LED_SYSFS ? "sysfs" : "none";
}

static int set_rgb(int r, int g, int b) {
    return led_backend == LED_LEDJNI ? set_rgb_ledjni(r, g, b) : set_rgb_sysfs(r, g, b);
}
static int set_off(void) {
    return led_backend == LED_LEDJNI ? set_off_ledjni() : set_off_sysfs();
}
static int set_btn(int level) {
    char buf[16];
    snprintf(buf, sizeof buf, "%d\n", clamp(level));
    return write_node(NODE_BTN, buf);
}

void cmd_rgb(conn_ctx *ctx, const char *args) {
    char rs[16] = "", gs[16] = "", bs[16] = "", extra[2] = "";
    uint32_t r = 0, g = 0, b = 0;
    if (sscanf(args, "%15s %15s %15s %1s", rs, gs, bs, extra) == 3 &&
        parse_u32(rs, 0, 255, &r) == 0 &&
        parse_u32(gs, 0, 255, &g) == 0 &&
        parse_u32(bs, 0, 255, &b) == 0)
        reply(ctx->fd, set_rgb((int)r, (int)g, (int)b) == 0 ? "OK\n" : "ERR\n");
    else
        reply(ctx->fd, "ERR\n");
}

void cmd_off(conn_ctx *ctx, const char *args) {
    (void)args;
    reply(ctx->fd, set_off() == 0 ? "OK\n" : "ERR\n");
}

void cmd_btn(conn_ctx *ctx, const char *args) {
    uint32_t level = 0;
    if (parse_u32(args, 0, 255, &level) == 0)
        reply(ctx->fd, set_btn((int)level) == 0 ? "OK\n" : "ERR\n");
    else
        reply(ctx->fd, "ERR\n");
}

// Which RGB-LED backend this panel actually has — lets the app gate the LED entity on a *reachable*
// node, not merely "a daemon is up". (An old daemon doesn't know this verb and replies "ERR", which
// the app reads as "assume present", preserving its prior behaviour.)
void cmd_ledprobe(conn_ctx *ctx, const char *args) {
    (void)args;
    char out[16];
    snprintf(out, sizeof out, "%s\n", led_backend_name());
    reply(ctx->fd, out);
}

static int is_ascii_alnum(unsigned char c) {
    return (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9');
}

static int is_device_char(unsigned char c) {
    return is_ascii_alnum(c) || c == '.' || c == '_' || c == ':' || c == '-';
}

static int is_attr_char(unsigned char c) {
    return is_ascii_alnum(c) || c == '_' || c == '.' || c == '-';
}

static int is_forbidden_led_attr(const char *attr) {
    static const char *const forbidden[] = {
        "uevent",
        "trigger",
        "max_brightness",
        "subsystem",
        "device",
        "power",
        "of_node",
        "driver",
        "modalias",
        "waiting_supplier",
        "avsux_select",
        "custom_animation",
    };
    for (size_t i = 0; i < sizeof forbidden / sizeof forbidden[0]; i++) {
        if (strcasecmp(attr, forbidden[i]) == 0) return 1;
    }
    return 0;
}

static int parse_led_class_path(const char *path, char *device, size_t dev_sz, char *attr, size_t attr_sz) {
    if (!path || strncmp(path, LED_CLASS_PREFIX, LED_CLASS_PREFIX_LEN) != 0) return -1;
    const char *rest = path + LED_CLASS_PREFIX_LEN;
    if (!*rest || strchr(rest, '\\') != NULL) return -1;
    const char *slash = strchr(rest, '/');
    if (!slash || slash == rest) return -1;
    const char *attr_start = slash + 1;
    if (!*attr_start || strchr(attr_start, '/') != NULL) return -1;

    size_t dev_len = (size_t)(slash - rest);
    size_t attr_len = strlen(attr_start);
    if (dev_len == 0 || dev_len > LED_SEG_MAX || dev_len >= dev_sz) return -1;
    if (attr_len == 0 || attr_len > LED_SEG_MAX || attr_len >= attr_sz) return -1;

    if (!is_ascii_alnum((unsigned char)rest[0])) return -1;
    for (size_t i = 1; i < dev_len; i++) {
        if (!is_device_char((unsigned char)rest[i])) return -1;
    }
    if (!is_ascii_alnum((unsigned char)attr_start[0])) return -1;
    for (size_t i = 1; i < attr_len; i++) {
        if (!is_attr_char((unsigned char)attr_start[i])) return -1;
    }

    memcpy(device, rest, dev_len);
    device[dev_len] = '\0';
    memcpy(attr, attr_start, attr_len);
    attr[attr_len] = '\0';
    if (is_forbidden_led_attr(attr)) return -1;
    return 0;
}

static int valid_led_payload(const char *payload) {
    if (!payload || !*payload) return 0;
    size_t len = 0;
    for (const unsigned char *p = (const unsigned char *)payload; *p; p++) {
        if (*p < 0x21u || *p > 0x7eu) return 0;
        if (++len > LED_PAYLOAD_MAX) return 0;
    }
    return len > 0;
}

static int path_is_contained_in(const char *child, const char *parent) {
    size_t plen = strlen(parent);
    while (plen > 1 && parent[plen - 1] == '/') plen--;
    if (strncmp(child, parent, plen) != 0) return 0;
    return child[plen] == '/';
}

static int open_led_class_node(const char *path, int for_write) {
    char device[LED_SEG_MAX + 1];
    char attr[LED_SEG_MAX + 1];
    if (parse_led_class_path(path, device, sizeof device, attr, sizeof attr) != 0) return -1;

    char root_real[PATH_MAX];
    if (!realpath(led_class_root, root_real)) return -1;

    char dev_path[PATH_MAX];
    int n = snprintf(dev_path, sizeof dev_path, "%s/%s", led_class_root, device);
    if (n <= 0 || (size_t)n >= sizeof dev_path) return -1;
    char dev_real[PATH_MAX];
    if (!realpath(dev_path, dev_real)) return -1;

    int allow_sys_devices = (strcmp(led_class_root, "/sys/class/leds") == 0);
    if (!path_is_contained_in(dev_real, root_real) &&
        !(allow_sys_devices && path_is_contained_in(dev_real, "/sys/devices"))) {
        return -1;
    }

    int dev_fd = open(dev_real, O_RDONLY | O_DIRECTORY | O_CLOEXEC);
    if (dev_fd < 0) return -1;
    int flags = (for_write ? (O_WRONLY | O_TRUNC) : O_RDONLY) | O_NOFOLLOW | O_CLOEXEC;
    int fd = openat(dev_fd, attr, flags);
    close(dev_fd);
    if (fd < 0) return -1;

    struct stat st;
    if (fstat(fd, &st) != 0 || !S_ISREG(st.st_mode)) {
        close(fd);
        return -1;
    }
    return fd;
}

static int split_exact_tokens(const char *args, char *t1, size_t t1_sz, char *t2, size_t t2_sz) {
    if (!args || !*args || *args == ' ' || *args == '\t') return -1;
    const char *p = args;
    size_t i = 0;
    while (*p && *p != ' ' && *p != '\t') {
        if ((unsigned char)*p < 0x21u || (unsigned char)*p > 0x7eu) return -1;
        if (i + 1 >= t1_sz) return -1;
        t1[i++] = *p++;
    }
    t1[i] = '\0';
    if (i == 0) return -1;

    if (!t2) {
        return *p == '\0' ? 0 : -1;
    }
    if (*p != ' ') return -1;
    p++;
    if (!*p || *p == ' ' || *p == '\t') return -1;
    size_t j = 0;
    while (*p && *p != ' ' && *p != '\t') {
        if ((unsigned char)*p < 0x21u || (unsigned char)*p > 0x7eu) return -1;
        if (j + 1 >= t2_sz) return -1;
        t2[j++] = *p++;
    }
    t2[j] = '\0';
    return (j > 0 && *p == '\0') ? 0 : -1;
}

void cmd_led(conn_ctx *ctx, const char *args) {
    char node[160];
    char payload[LED_PAYLOAD_MAX + 2];
    if (split_exact_tokens(args, node, sizeof node, payload, sizeof payload) != 0 ||
        !valid_led_payload(payload)) {
        reply(ctx->fd, "ERR\n");
        return;
    }
    int fd = open_led_class_node(node, 1);
    if (fd < 0) {
        reply(ctx->fd, "ERR\n");
        return;
    }
    char out[LED_PAYLOAD_MAX + 2];
    size_t len = strlen(payload);
    memcpy(out, payload, len);
    out[len] = '\n';
    int rc = write_complete(fd, out, len + 1);
    close(fd);
    reply(ctx->fd, rc == 0 ? "OK\n" : "ERR\n");
}

void cmd_ledcheck(conn_ctx *ctx, const char *args) {
    char node[160];
    if (split_exact_tokens(args, node, sizeof node, NULL, 0) != 0) {
        reply(ctx->fd, "ERR\n");
        return;
    }
    int fd = open_led_class_node(node, 0);
    if (fd < 0) {
        reply(ctx->fd, "ERR\n");
        return;
    }
    close(fd);
    reply(ctx->fd, "OK\n");
}
