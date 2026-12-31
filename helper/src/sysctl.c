#include "sysctl.h"
#include "zigbee_supervisor.h"
#include "companion.h"
#include "guard_maintenance.h"
#include "identity.h"
#include "pa_commands.h"
#include "props.h"
#include "server.h"
#include "sysexec.h"
#include "util.h"

#include <errno.h>
#include <dirent.h>
#include <fcntl.h>
#include <poll.h>
#include <pthread.h>
#include <stdatomic.h>
#include <stdint.h>
#ifdef HAPANELD_TEST
#include "test_tmp.h"
#endif
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/socket.h>
#include <sys/stat.h>
#include <sys/statvfs.h>
#include <sys/wait.h>
#include <time.h>
#include <unistd.h>

// Framework wrappers can wait indefinitely on Binder. Execution budgets leave cleanup headroom
// below the app's 30-second control / 180-second install timeouts (install upload is separate).
// Compound controls share one clock.
#ifndef HAPANELD_FRAMEWORK_TIMEOUT_MS
#define HAPANELD_FRAMEWORK_TIMEOUT_MS 25000U
#endif
#ifndef HAPANELD_INSTALL_TIMEOUT_MS
#define HAPANELD_INSTALL_TIMEOUT_MS 150000U
#endif

static uint64_t deadline_after(unsigned timeout_ms) {
    struct timespec now;
    if (clock_gettime(CLOCK_MONOTONIC, &now) != 0) return 0;
    return (uint64_t)now.tv_sec * 1000U + (uint64_t)now.tv_nsec / 1000000U +
        timeout_ms;
}

static uint64_t framework_deadline(void) {
    return deadline_after(HAPANELD_FRAMEWORK_TIMEOUT_MS);
}

static unsigned framework_remaining(uint64_t deadline) {
    struct timespec now;
    if (!deadline || clock_gettime(CLOCK_MONOTONIC, &now) != 0) return 0;
    uint64_t current = (uint64_t)now.tv_sec * 1000U + (uint64_t)now.tv_nsec / 1000000U;
    return current < deadline ? (unsigned)(deadline - current) : 0;
}

static int command_ok(int status) {
    return status == 0;
}

static int command_exited_with(int status, int code) {
    return status >= 0 && WIFEXITED(status) && WEXITSTATUS(status) == code;
}

// Force-stop + relaunch a dashboard app (root via this daemon's su domain).
static int reload_pkg(const char *pkg) {
    if (!valid_pkg(pkg) || is_critical_pkg(pkg)) return -1;
    uint64_t deadline = framework_deadline();
    const char *const stop[] = { "am", "force-stop", pkg, NULL };
    if (!command_ok(sysexec_run_argv_timeout("/system/bin/am", stop, 1, framework_remaining(deadline), NULL))) return -1;
    const char *const launch[] = {
        "monkey", "-p", pkg, "-c", "android.intent.category.LAUNCHER", "1", NULL
    };
    return command_ok(sysexec_run_argv_timeout("/system/bin/monkey", launch, 1, framework_remaining(deadline), NULL)) ? 0 : -1;
}

// Launch an activity by component (pkg/cls) via `am start` — root, so it's not subject to the
// Android 10+ background-activity-launch limits that block an app's own startActivity from a service.
static int start_component(const char *comp) {
    // A component is pkg/cls. A bare package would reach `am start -n` naming only the package,
    // which can be the app itself or a critical system package; refuse it before any exec.
    if (!valid_component_shape(comp)) return -1;
    const char *const argv[] = { "am", "start", "-n", comp, NULL };
    return command_ok(sysexec_run_argv_timeout("/system/bin/am", argv, 1, HAPANELD_FRAMEWORK_TIMEOUT_MS, NULL)) ? 0 : -1;
}

// Forced display density (dpi) via `wm density`; arg = 80..640, or "reset" for the physical default.
static int set_density(const char *arg) {
    if (strcmp(arg, "reset") == 0) {
        const char *const argv[] = { "wm", "density", "reset", NULL };
        return command_ok(sysexec_run_argv_timeout("/system/bin/wm", argv, 1, HAPANELD_FRAMEWORK_TIMEOUT_MS, NULL)) ? 0 : -1;
    }
    uint32_t dpi = 0;
    if (parse_u32(arg, 80, 640, &dpi) != 0) return -1;
    const char *const argv[] = { "wm", "density", arg, NULL };
    return command_ok(sysexec_run_argv_timeout("/system/bin/wm", argv, 1, HAPANELD_FRAMEWORK_TIMEOUT_MS, NULL)) ? 0 : -1;
}

// Read the current density as "PHYS=<n> OVER=<n|->" parsed from `wm density` (one line).
static int get_density(char *out, size_t outsz) {
    const char *const argv[] = { "wm", "density", NULL };
    char phys[16] = "", over[16] = "-", output[512];
    if (!command_ok(sysexec_capture_argv_timeout("/system/bin/wm", argv, output, sizeof output, HAPANELD_FRAMEWORK_TIMEOUT_MS, NULL))) return -1;
    char *save = NULL;
    for (char *buf = strtok_r(output, "\r\n", &save); buf; buf = strtok_r(NULL, "\r\n", &save)) {
        char *c;
        if ((c = strstr(buf, "Physical density:"))) sscanf(c + 17, "%15s", phys);
        else if ((c = strstr(buf, "Override density:"))) sscanf(c + 17, "%15s", over);
    }
    if (phys[0] == '\0') return -1;
    snprintf(out, outsz, "PHYS=%s OVER=%s\n", phys, over);
    return 0;
}

// Pure-integer canonical decimal check for font_scale in [0.5, 1.5] (matches DensityController):
// single whole digit '0' or '1', optional '.' followed by one or more digits (MAX_LINE bounds total
// length, so every IEEE-754 Float.toString() value in [0.5, 1.5] such as 0.50000006 is accepted).
static int valid_font_scale(const char *s) {
    if (!s || (s[0] != '0' && s[0] != '1')) return 0;
    if (s[1] == '\0') return s[0] == '1';
    if (s[1] != '.') return 0;
    const char *frac = s + 2;
    size_t len = strlen(frac);
    if (len < 1) return 0;
    for (size_t i = 0; i < len; i++) {
        if (frac[i] < '0' || frac[i] > '9') return 0;
    }
    if (s[0] == '0') return frac[0] >= '5';
    if (frac[0] < '5') return 1;
    if (frac[0] > '5') return 0;
    for (size_t i = 1; i < len; i++) {
        if (frac[i] != '0') return 0;
    }
    return 1;
}

// System font scale (text size) via `settings system font_scale`; arg = 0.5..1.5, or "reset" to
// clear the override. Root-only on sandbox-walled panels (the app can't put a system setting there),
// so it's routed here — the daemon counterpart of the su-direct `settings put system font_scale`.
static int set_fontscale(const char *arg) {
    if (strcmp(arg, "reset") == 0) {
        const char *const argv[] = { "settings", "delete", "system", "font_scale", NULL };
        return command_ok(sysexec_run_argv_timeout("/system/bin/settings", argv, 1, HAPANELD_FRAMEWORK_TIMEOUT_MS, NULL)) ? 0 : -1;
    }
    if (!valid_font_scale(arg)) return -1;
    const char *const argv[] = { "settings", "put", "system", "font_scale", arg, NULL };
    return command_ok(sysexec_run_argv_timeout("/system/bin/settings", argv, 1, HAPANELD_FRAMEWORK_TIMEOUT_MS, NULL)) ? 0 : -1;
}

#define BOOTCHIME_MAX_VALUE 100U

static int valid_bootchime_value(const char *value) {
    uint32_t parsed = 0;
    return parse_u32(value, 0, BOOTCHIME_MAX_VALUE, &parsed) == 0;
}

static int valid_bootchime_setting(const char *value) {
    return strcmp(value, "-") == 0 || valid_bootchime_value(value);
}

static int write_bootchime_setting(const char *key, const char *value, uint64_t deadline) {
    if (strcmp(value, "-") == 0) {
        const char *const argv[] = { "settings", "delete", "system", key, NULL };
        return command_ok(sysexec_run_argv_timeout("/system/bin/settings", argv, 1, framework_remaining(deadline), NULL)) ? 0 : -1;
    }
    const char *const argv[] = { "settings", "put", "system", key, value, NULL };
    return command_ok(sysexec_run_argv_timeout("/system/bin/settings", argv, 1, framework_remaining(deadline), NULL)) ? 0 : -1;
}

static int write_bootchime_stream(const char *stream, const char *value, uint64_t deadline) {
    const char *const argv[] = {
        "cmd", "media_session", "volume", "--stream", stream, "--set", value, NULL
    };
    return command_ok(sysexec_run_argv_timeout("/system/bin/cmd", argv, 1, framework_remaining(deadline), NULL)) ? 0 : -1;
}

static int apply_bootchime(
    const char *ring_speaker,
    const char *ring,
    const char *notification,
    const char *ring_stream,
    const char *notification_stream
) {
    uint64_t deadline = framework_deadline();
    int applied = 0;
    if (write_bootchime_setting("volume_ring_speaker", ring_speaker, deadline) != 0) return -1;
    applied++;
    if (write_bootchime_setting("volume_ring", ring, deadline) != 0) return applied;
    applied++;
    if (write_bootchime_setting("volume_notification", notification, deadline) != 0) return applied;
    applied++;
    if (write_bootchime_stream("2", ring_stream, deadline) != 0) return applied;
    applied++;
    if (write_bootchime_stream("5", notification_stream, deadline) != 0) return applied;
    return 0;
}

static const char *bootchime_reply(int result) {
    if (result == 0) return "OK\n";
    return result > 0 ? "PARTIAL\n" : "ERR\n";
}

// Read the current font scale as "SCALE=<v>" parsed from `settings get system font_scale`
// (v="null" when unset → the app reads that as the 1.0 default).
static int get_fontscale(char *out, size_t outsz) {
    const char *const argv[] = { "settings", "get", "system", "font_scale", NULL };
    char val[32] = "";
    if (!command_ok(sysexec_capture_argv_timeout("/system/bin/settings", argv, val, sizeof val, HAPANELD_FRAMEWORK_TIMEOUT_MS, NULL))) return -1;
    char *nl = strpbrk(val, "\r\n");
    if (nl) *nl = '\0';
    if (val[0] == '\0') strcpy(val, "null");
    snprintf(out, outsz, "SCALE=%s\n", val);
    return 0;
}

// Fixed cpu0 read-back; reserve the final raw byte as an overflow probe, never a valid prefix.
#define GOVREAD_RAW_LIMIT 4096u
#define GOVREAD_TOKEN_LIMIT 63u

static int governor_read_byte(unsigned char c) {
    return (c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z') ||
        (c >= '0' && c <= '9') || c == '_' || c == '.' || c == '-';
}

static int read_governors(int current, char *output) {
    const char *path = current
        ? "/sys/devices/system/cpu/cpu0/cpufreq/scaling_governor"
        : "/sys/devices/system/cpu/cpu0/cpufreq/scaling_available_governors";
    int fd = open(path, O_RDONLY | O_CLOEXEC | O_NOFOLLOW);
    if (fd < 0) return -1;
    unsigned char raw[GOVREAD_RAW_LIMIT];
    size_t used = 0;
    while (used < sizeof raw) {
        ssize_t n = read(fd, raw + used, sizeof raw - used);
        if (n < 0 && errno == EINTR) continue;
        if (n < 0) { close(fd); return -1; }
        if (n == 0) break;
        used += (size_t)n;
    }
    if (close(fd) != 0) return -1;
    if (used == sizeof raw) return -1;

    size_t out_used = 7, token_size = 0, tokens = 0;
    memcpy(output, "GOVREAD", out_used);
    for (size_t i = 0; i < used; i++) {
        unsigned char c = raw[i];
        if (c == ' ' || c == '\t' || c == '\r' || c == '\n') {
            token_size = 0;
            continue;
        }
        if (!governor_read_byte(c)) return -1;
        if (token_size == 0) { output[out_used++] = ' '; tokens++; }
        if (++token_size > GOVREAD_TOKEN_LIMIT) return -1;
        output[out_used++] = (char)c;
    }
    if (tokens == 0 || (current && tokens != 1)) return -1;
    output[out_used++] = '\n';
    output[out_used] = '\0';
    return 0;
}

// CPU scaling governor on all cores (cpufreq sysfs is root-writable; the app can read it itself).
static int set_governor(const char *gov) {
    if (!valid_gov(gov)) return -1;
    DIR *cpus = opendir("/sys/devices/system/cpu");
    if (!cpus) return -1;
    int found = 0, failed = 0;
    struct dirent *entry;
    while ((entry = readdir(cpus)) != NULL) {
        if (strncmp(entry->d_name, "cpu", 3) != 0 || entry->d_name[3] < '0' || entry->d_name[3] > '9')
            continue;
        size_t i = 4;
        while (entry->d_name[i] >= '0' && entry->d_name[i] <= '9') i++;
        if (entry->d_name[i] != '\0') continue;
        char path[256];
        int n = snprintf(path, sizeof path, "/sys/devices/system/cpu/%s/cpufreq/scaling_governor",
                         entry->d_name);
        if (n <= 0 || (size_t)n >= sizeof path) { failed = 1; continue; }
        int fd = open(path, O_WRONLY | O_CLOEXEC | O_NOFOLLOW);
        if (fd < 0) {
            if (errno != ENOENT) failed = 1;
            continue;
        }
        found = 1;
        size_t size = strlen(gov);
        int written = write(fd, gov, size) == (ssize_t)size;
        if (close(fd) != 0 || !written) failed = 1;
    }
    closedir(cpus);
    return found && !failed ? 0 : -1;
}

// Force-stop a package WITHOUT relaunching it — the "tame" kill (RELOAD's force-stop+monkey is the
// dashboard reload). Refused for critical system packages.
static int stop_pkg(const char *pkg) {
    if (!valid_pkg(pkg) || is_critical_pkg(pkg)) return -1;
    const char *const argv[] = { "am", "force-stop", pkg, NULL };
    return command_ok(sysexec_run_argv_timeout("/system/bin/am", argv, 1, HAPANELD_FRAMEWORK_TIMEOUT_MS, NULL)) ? 0 : -1;
}

// Enable/disable a package for the primary user. Disable (`pm disable-user --user 0`) stops a vendor
// app relaunching on boot and is reversible via ENABLE (`pm enable`); disabling a critical package
// would brick the panel, so that's refused while enabling is always allowed.
static int set_pkg_enabled(const char *pkg, int enabled) {
    if (!valid_pkg(pkg)) return -1;
    if (!enabled && is_critical_pkg(pkg)) return -1;
    const char *const argv[] = { "pm", enabled ? "enable" : "disable-user", "--user", "0", pkg, NULL };
    return command_ok(sysexec_run_argv_timeout("/system/bin/pm", argv, 1, HAPANELD_FRAMEWORK_TIMEOUT_MS, NULL)) ? 0 : -1;
}

// Read or set a package's SYSTEM_ALERT_WINDOW (floating-overlay) app-op. Taming records the exact
// prior mode before denying it, so undo can restore default/ignore/foreground rather than blindly
// granting a permission the package did not have. Restrictive modes remain refused for critical apps.
static int valid_overlay_mode(const char *mode) {
    return strcmp(mode, "allow") == 0 || strcmp(mode, "deny") == 0 ||
           strcmp(mode, "ignore") == 0 || strcmp(mode, "default") == 0 ||
           strcmp(mode, "foreground") == 0;
}

static int set_overlay(const char *pkg, const char *mode) {
    if (!valid_pkg(pkg) || !valid_overlay_mode(mode)) return -1;
    if (is_critical_pkg(pkg) && strcmp(mode, "allow") != 0 && strcmp(mode, "default") != 0) return -1;
    const char *const argv[] = { "appops", "set", pkg, "SYSTEM_ALERT_WINDOW", mode, NULL };
    return command_ok(sysexec_run_argv_timeout("/system/bin/appops", argv, 1, HAPANELD_FRAMEWORK_TIMEOUT_MS, NULL)) ? 0 : -1;
}

static int get_overlay(const char *pkg, char *out, size_t outsz) {
    if (!valid_pkg(pkg)) return -1;
    const char *const argv[] = { "appops", "get", pkg, "SYSTEM_ALERT_WINDOW", NULL };
    char output[2048];
    if (!command_ok(sysexec_capture_argv_timeout("/system/bin/appops", argv, output, sizeof output, HAPANELD_FRAMEWORK_TIMEOUT_MS, NULL))) return -1;
    char mode[16] = "";
    char *save = NULL;
    for (char *cursor = strtok_r(output, "\r\n", &save); cursor; cursor = strtok_r(NULL, "\r\n", &save)) {
        char *op = strstr(cursor, "SYSTEM_ALERT_WINDOW");
        if (!op) continue;
        char *colon = strchr(op, ':');
        if (!colon) continue;
        colon++;
        while (*colon == ' ' || *colon == '\t') colon++;
        size_t n = strcspn(colon, " ;\t\r\n");
        if (n == 0 || n >= sizeof mode) continue;
        memcpy(mode, colon, n);
        mode[n] = '\0';
        if (!valid_overlay_mode(mode)) mode[0] = '\0';
        else break;
    }
    // A successful query with no explicit entry means the package is using the platform default.
    if (mode[0] == '\0') strcpy(mode, "default");
    snprintf(out, outsz, "MODE=%s\n", mode);
    return 0;
}

// Set the default HOME (launcher) to [comp] (pkg/cls). ha-paneld re-asserts the dashboard app as the
// default home after a package change clears the association (declaring a new HOME activity resets it).
// Bounded to a valid component; the target package's own manifest still governs whether it can be home.
static int set_home(const char *comp) {
    if (!valid_component(comp)) return -1;
    const char *const argv[] = { "cmd", "package", "set-home-activity", comp, NULL };
    return command_ok(sysexec_run_argv_timeout("/system/bin/cmd", argv, 1, HAPANELD_FRAMEWORK_TIMEOUT_MS, NULL)) ? 0 : -1;
}

// Report a package's state for the app watchdog: "DEAD" (no live process), "FG" (alive and the
// focused window), or "BG" (alive but not focused). Read-only: `pidof` for liveness, then a scan of
// `dumpsys window` for the "<pkg>/" component on the mCurrentFocus line. The pkg is validated.
static int app_state(const char *pkg, char *out, size_t outsz) {
    if (!valid_pkg(pkg)) return -1;
    const char *const pid_argv[] = { "pidof", pkg, NULL };
    char b[64];
    int status = sysexec_capture_argv_timeout("/system/bin/pidof", pid_argv, b, sizeof b, HAPANELD_FRAMEWORK_TIMEOUT_MS, NULL);
    int alive = b[0] != '\0' && b[0] != '\n';
    // pidof exits 1 when there is no matching process; that is a truthful DEAD result, not a probe
    // failure. Any other non-zero status means the liveness probe itself failed.
    if (!command_ok(status) && !(command_exited_with(status, 1) && !alive)) return -1;
    if (!alive) { snprintf(out, outsz, "DEAD"); return 0; }
    int fg = 0;
    const char *const window_argv[] = { "dumpsys", "window", NULL };
    char output[128 * 1024];
    if (!command_ok(sysexec_capture_argv_timeout("/system/bin/dumpsys", window_argv, output, sizeof output, HAPANELD_FRAMEWORK_TIMEOUT_MS, NULL))) return -1;
    char needle[160];
    snprintf(needle, sizeof needle, "%s/", pkg);
    char *save = NULL;
    for (char *cursor = strtok_r(output, "\r\n", &save); cursor; cursor = strtok_r(NULL, "\r\n", &save)) {
        if (strstr(cursor, "mCurrentFocus") && strstr(cursor, needle)) { fg = 1; break; }
    }
    snprintf(out, outsz, "%s", fg ? "FG" : "BG");
    return 0;
}

// Write a complete stream chunk, retrying only interrupted calls. A zero return cannot make progress
// and any other error means the peer is terminally unavailable.
// Capture the screen as PNG and stream the raw bytes to [fd]. Client half-closes then reads to EOF.
static void screencap_to(int fd) {
    const char *const argv[] = { "screencap", "-p", NULL };
    (void)sysexec_stream_argv("/system/bin/screencap", argv, fd);
}

void cmd_reload(conn_ctx *ctx, const char *args) {
    char pkg[128] = "", extra[2] = "";
    if (sscanf(args, "%127s %1s", pkg, extra) != 1) {
        reply(ctx->fd, "ERR\n");
        return;
    }
    int guard = companion_guard_package_launch(pkg);
    if (guard == COMPANION_GUARD_BUSY) {
        reply(ctx->fd, "BUSY\n");
        return;
    }
    int result = reload_pkg(pkg);
    companion_guard_release(guard);
    reply(ctx->fd, result == 0 ? "OK\n" : "ERR\n");
}

void cmd_start(conn_ctx *ctx, const char *args) {
    char comp[160] = "", extra[2] = "";
    if (sscanf(args, "%159s %1s", comp, extra) != 1) {
        reply(ctx->fd, "ERR\n");
        return;
    }
    int guard = companion_guard_component_launch(comp);
    if (guard == COMPANION_GUARD_BUSY) {
        reply(ctx->fd, "BUSY\n");
        return;
    }
    int result = start_component(comp);
    companion_guard_release(guard);
    reply(ctx->fd, result == 0 ? "OK\n" : "ERR\n");
}

void cmd_sethome(conn_ctx *ctx, const char *args) {
    char comp[160] = "";
    sscanf(args, "%159s", comp);
    reply(ctx->fd, set_home(comp) == 0 ? "OK\n" : "ERR\n");
}

// Compile the calling app's own code from the use Android has recorded. It took 37 s on a PX30.
#define COMPILE_TIMEOUT_MS 180000u

void cmd_compile(conn_ctx *ctx, const char *args) {
    const helper_app_package *entry = helper_app_package_for(ctx->caller);
    if (strcmp(args, "SELF") || !entry) { reply(ctx->fd, "ERR\n"); return; }
    const char *const argv[] = { "cmd", "package", "compile", "-m", "speed-profile", entry->package, NULL };
    int status = sysexec_run_argv_timeout("/system/bin/cmd", argv, 1, COMPILE_TIMEOUT_MS, NULL);
    reply(ctx->fd, command_ok(status) ? "OK\n" : "ERR\n");
}

#ifdef HAPANELD_TEST
static const char *webviewflags_dir(void) {
    const char *override = getenv("HAPANELD_TEST_WEBVIEW_DIR");
    return (override && *override) ? override : HAPANELD_TEST_TMP;
}
#else
static const char *webviewflags_dir(void) { return "/data/local/tmp"; }
#endif
#define WEBVIEW_FLAGS_FILE "webview-command-line"

static int webviewflags_target_safe(int dirfd) {
    struct stat st;
    if (fstatat(dirfd, WEBVIEW_FLAGS_FILE, &st, AT_SYMLINK_NOFOLLOW) == 0) {
        return S_ISREG(st.st_mode) ? 0 : -1;
    }
    return errno == ENOENT ? 0 : -1;
}

static int webviewflags_clear(int dirfd) {
    if (webviewflags_target_safe(dirfd) != 0) return -1;
    if (unlinkat(dirfd, WEBVIEW_FLAGS_FILE, 0) != 0 && errno != ENOENT) return -1;
    (void)fsync(dirfd);
    return 0;
}

// Strict typed writer for /data/local/tmp/webview-command-line (protocol 1.25).
// Never accepts raw flag strings: every Chromium switch is constructed from compile-time
// literals and bounded canonical integers validated in C.
void cmd_webviewflags(conn_ctx *ctx, const char *args) {
    if (!helper_app_package_for(ctx->caller) || !args || !*args) {
        reply(ctx->fd, "ERR\n");
        return;
    }

    int clear_only = (strcmp(args, "CLEAR") == 0);
    unsigned seen = 0;
    uint32_t gpu_mem = 0, gpu_cache = 0, raster_threads = 1;
    int raster_cpu = 0;

    if (!clear_only) {
        const char *p = args;
        int tokens = 0;
        while (*p) {
            if (tokens >= 4) { reply(ctx->fd, "ERR\n"); return; }
            const char *end = strchr(p, ' ');
            size_t len = end ? (size_t)(end - p) : strlen(p);
            if (len == 0 || len >= 64) { reply(ctx->fd, "ERR\n"); return; }
            char tok[64];
            memcpy(tok, p, len);
            tok[len] = '\0';
            if (strncmp(tok, "gpu_memory_mb=", 14) == 0) {
                if ((seen & 1u) || parse_u32(tok + 14, 64u, 256u, &gpu_mem) != 0) {
                    reply(ctx->fd, "ERR\n"); return;
                }
                seen |= 1u;
            } else if (strncmp(tok, "gpu_program_cache_kb=", 21) == 0) {
                if ((seen & 2u) || parse_u32(tok + 21, 4096u, 32768u, &gpu_cache) != 0) {
                    reply(ctx->fd, "ERR\n"); return;
                }
                seen |= 2u;
            } else if (strncmp(tok, "raster_mode=", 12) == 0) {
                if (seen & 4u) { reply(ctx->fd, "ERR\n"); return; }
                if (strcmp(tok + 12, "cpu") == 0) raster_cpu = 1;
                else if (strcmp(tok + 12, "auto") == 0) raster_cpu = 0;
                else { reply(ctx->fd, "ERR\n"); return; }
                seen |= 4u;
            } else if (strncmp(tok, "raster_threads=", 15) == 0) {
                if ((seen & 8u) || parse_u32(tok + 15, 1u, 2u, &raster_threads) != 0) {
                    reply(ctx->fd, "ERR\n"); return;
                }
                seen |= 8u;
            } else {
                reply(ctx->fd, "ERR\n");
                return;
            }
            tokens++;
            if (!end) break;
            p = end + 1;
            if (!*p) { reply(ctx->fd, "ERR\n"); return; } // reject trailing space
        }
        if (tokens == 0) { reply(ctx->fd, "ERR\n"); return; }
    }

    int dirfd = open(webviewflags_dir(), O_RDONLY | O_DIRECTORY | O_CLOEXEC | O_NOFOLLOW);
    if (dirfd < 0) { reply(ctx->fd, "ERR\n"); return; }

    char buf[256];
    size_t pos = 0;
    int any = 0;
    if (!clear_only) {
        int n = snprintf(buf, sizeof buf, "_");
        if (n < 0 || (size_t)n >= sizeof buf) { close(dirfd); reply(ctx->fd, "ERR\n"); return; }
        pos = (size_t)n;
        if (seen & 1u) {
            n = snprintf(buf + pos, sizeof buf - pos, " --force-gpu-mem-available-mb=%u", gpu_mem);
            if (n < 0 || (size_t)n >= sizeof buf - pos) { close(dirfd); reply(ctx->fd, "ERR\n"); return; }
            pos += (size_t)n;
            any = 1;
        }
        if (seen & 2u) {
            n = snprintf(buf + pos, sizeof buf - pos, " --gpu-program-cache-size-kb=%u", gpu_cache);
            if (n < 0 || (size_t)n >= sizeof buf - pos) { close(dirfd); reply(ctx->fd, "ERR\n"); return; }
            pos += (size_t)n;
            any = 1;
        }
        if (raster_cpu) {
            n = snprintf(buf + pos, sizeof buf - pos, " --disable-gpu-rasterization");
            if (n < 0 || (size_t)n >= sizeof buf - pos) { close(dirfd); reply(ctx->fd, "ERR\n"); return; }
            pos += (size_t)n;
            any = 1;
        }
        if ((seen & 8u) && raster_threads == 2u) {
            n = snprintf(buf + pos, sizeof buf - pos, " --num-raster-threads=2");
            if (n < 0 || (size_t)n >= sizeof buf - pos) { close(dirfd); reply(ctx->fd, "ERR\n"); return; }
            pos += (size_t)n;
            any = 1;
        }
        if (pos + 1 >= sizeof buf) { close(dirfd); reply(ctx->fd, "ERR\n"); return; }
        buf[pos++] = '\n';
    }

    if (clear_only || !any) {
        int ok = (webviewflags_clear(dirfd) == 0);
        close(dirfd);
        reply(ctx->fd, ok ? "OK\n" : "ERR\n");
        return;
    }

    if (webviewflags_target_safe(dirfd) != 0) {
        close(dirfd);
        reply(ctx->fd, "ERR\n");
        return;
    }

    static _Atomic unsigned seq = 0;
    unsigned id = atomic_fetch_add(&seq, 1u) + 1u;
    char tmp[96];
    snprintf(tmp, sizeof tmp, ".webview-command-line.tmp.%ld.%u", (long)getpid(), id);
    int fd = openat(dirfd, tmp, O_WRONLY | O_CREAT | O_EXCL | O_NOFOLLOW | O_CLOEXEC, 0644);
    if (fd < 0) {
        close(dirfd);
        reply(ctx->fd, "ERR\n");
        return;
    }
    int ok = (fchmod(fd, 0644) == 0 &&
              write_complete(fd, buf, pos) == 0 &&
              fsync(fd) == 0);
    if (close(fd) != 0) ok = 0;
    if (ok) {
        if (webviewflags_target_safe(dirfd) != 0) ok = 0;
        else if (renameat(dirfd, tmp, dirfd, WEBVIEW_FLAGS_FILE) != 0) ok = 0;
        else (void)fsync(dirfd);
    }
    if (!ok) (void)unlinkat(dirfd, tmp, 0);
    close(dirfd);
    reply(ctx->fd, ok ? "OK\n" : "ERR\n");
}

/*
 * Reboot mechanisms, tried in order.
 *
 * A privileged actuator's exit status is not proof that the panel is going down. `/system/bin/svc`
 * is an app_process wrapper, and on some builds it exits 0 under this daemon's sanitized environment
 * without rebooting at all (reported on KonstaKANG LineageOS for the Raspberry Pi 4, where the same
 * command reboots correctly from an ordinary root shell). That lie used to suppress the fallback
 * below, so a panel simply never rebooted and nothing said so.
 *
 * Completion is therefore observed rather than reported: after each request we wait a bounded
 * interval, and reaching the next statement at all is the proof that the panel did not go down.
 * There is no positive "shutdown started" signal here on purpose — the portable ones are property
 * reads whose behaviour varies by init version, and absence of a hint would never be safe to act on
 * anyway. Escalating during a slow but genuine shutdown re-requests the same orderly reboot init is
 * already performing, which is why the first interval is the generous one.
 */
#define REBOOT_ESCALATE_MS 6000u   // window for a request before the next mechanism is tried
#define REBOOT_SETTLE_MS   4000u   // window for the last mechanism before reporting failure

static const char *const REBOOT_SVC_ARGV[] = { "svc", "power", "reboot", NULL };
static const char *const REBOOT_DIRECT_ARGV[] = { "reboot", NULL };

static const struct { const char *path; const char *const *argv; } REBOOT_MECHANISMS[] = {
    { "/system/bin/svc", REBOOT_SVC_ARGV },
    { "/system/bin/reboot", REBOOT_DIRECT_ARGV },
};

// Request a reboot through every mechanism in turn. Returns only when none of them took the panel
// down; a reboot that actually happens never comes back from here.
//
// What each mechanism is given is a WINDOW, not a call: the actuator's own exit tells us nothing (that
// is the whole premise here), so what the window buys is time for the host-level effect to appear.
// Running under a deadline and then sleeping the unused remainder makes the window the same length in
// all three cases — the actuator returned quickly, returned slowly, or never returned at all — which
// is what keeps the total inside the client's own budget. Without the deadline a wedged app_process
// wrapper simply never yields, and no later mechanism is ever tried.
static void request_reboot_bounded(void) {
    const size_t count = sizeof REBOOT_MECHANISMS / sizeof REBOOT_MECHANISMS[0];
    for (size_t i = 0; i < count; i++) {
        const unsigned window = i + 1 < count ? REBOOT_ESCALATE_MS : REBOOT_SETTLE_MS;
        unsigned elapsed = 0;
        (void)sysexec_run_argv_deadline(REBOOT_MECHANISMS[i].path, REBOOT_MECHANISMS[i].argv, 1, window, &elapsed);
        if (elapsed < window) sysexec_sleep_ms(window - elapsed);
    }
}

void cmd_reboot(conn_ctx *ctx, const char *args) {
    char mode[8] = "", extra[2] = "";
    int fields = sscanf(args, "%7s %1s", mode, extra);
    if (fields == 1 && strcmp(mode, "AWAIT") == 0) {
        // AWAIT holds the reply until the outcome is known. A reboot that happens never answers, so
        // the client's EOF is the success signal; ERR means every mechanism ran and the panel is
        // still up, which is the only reliable cue for the client to try its own root route (whose
        // environment differs from this daemon's, and can therefore succeed where these did not).
        request_reboot_bounded();
        reply(ctx->fd, "ERR\n");
        return;
    }
    if (fields > 0) {
        reply(ctx->fd, "ERR\n");
        return;
    }
    reply(ctx->fd, "OK\n");   // bare REBOOT keeps the legacy accept-then-go-down contract
    request_reboot_bounded();
}

void cmd_appstate(conn_ctx *ctx, const char *args) {
    char pkg[128] = "";
    sscanf(args, "%127s", pkg);
    char st[16];
    if (app_state(pkg, st, sizeof st) != 0) { reply(ctx->fd, "ERR\n"); return; }
    char line[24];
    snprintf(line, sizeof line, "%s\n", st);
    reply(ctx->fd, line);
}

void cmd_density(conn_ctx *ctx, const char *args) {
    if (*args == '\0') {
        char out[48];
        reply(ctx->fd, get_density(out, sizeof out) == 0 ? out : "ERR\n");    // get -> "PHYS=.. OVER=.."
    } else reply(ctx->fd, set_density(args) == 0 ? "OK\n" : "ERR\n");       // set <80..640>|reset
}

void cmd_fontscale(conn_ctx *ctx, const char *args) {
    if (*args == '\0') {
        char out[48];
        reply(ctx->fd, get_fontscale(out, sizeof out) == 0 ? out : "ERR\n");  // get -> "SCALE=.."
    } else reply(ctx->fd, set_fontscale(args) == 0 ? "OK\n" : "ERR\n");     // set <0.5..1.5>|reset
}

void cmd_bootchime(conn_ctx *ctx, const char *args) {
    char action[16] = "", ring_speaker[16] = "", ring[16] = "", notification[16] = "";
    char ring_stream[16] = "", notification_stream[16] = "", extra[2] = "";
    int fields = sscanf(
        args,
        "%15s %15s %15s %15s %15s %15s %1s",
        action,
        ring_speaker,
        ring,
        notification,
        ring_stream,
        notification_stream,
        extra
    );

    if (fields == 1 && strcmp(action, "SILENCE") == 0) {
        reply(ctx->fd, bootchime_reply(apply_bootchime("0", "0", "0", "0", "0")));
        return;
    }
    if (fields != 6 || strcmp(action, "RESTORE") != 0 ||
        !valid_bootchime_setting(ring_speaker) ||
        !valid_bootchime_setting(ring) ||
        !valid_bootchime_setting(notification) ||
        !valid_bootchime_value(ring_stream) ||
        !valid_bootchime_value(notification_stream)) {
        reply(ctx->fd, "ERR\n");
        return;
    }
    reply(ctx->fd, bootchime_reply(
        apply_bootchime(ring_speaker, ring, notification, ring_stream, notification_stream)
    ));
}

void cmd_govread(conn_ctx *ctx, const char *args) {
    int current = strcmp(args, "CURRENT") == 0;
    if (!current && strcmp(args, "AVAILABLE") != 0) { reply(ctx->fd, "ERR\n"); return; }
    char output[GOVREAD_RAW_LIMIT + 9];
    reply(ctx->fd, read_governors(current, output) == 0 ? output : "ERR\n");
}

void cmd_gov(conn_ctx *ctx, const char *args) {
    char gov[32] = "";
    sscanf(args, "%31s", gov);
    reply(ctx->fd, set_governor(gov) == 0 ? "OK\n" : "ERR\n");
}

#ifndef ZIGBEE_TERMUX_BACKUP
#define ZIGBEE_TERMUX_BACKUP "/vendor/termux_backup.tar.gz"
#endif
#ifndef ZIGBEE_TERMUX_BRIDGE
#define ZIGBEE_TERMUX_BRIDGE "/data/data/com.termux/files/usr/z2m/bridge-cube/dist/index.js"
#endif
#ifndef ZIGBEE_TPA10_RST
#define ZIGBEE_TPA10_RST "/sys/class/gpio/zigbee_rst/value"
#endif
/* Shared ceiling across the whole ZIGBEECONTAIN sequence (vendor package force-stops plus the
 * /proc scan and SIGTERM/SIGKILL shell pass), strictly below the app's 10 s ZIGBEECONTAIN timeout. */
#define ZIGBEE_CONTAIN_BUDGET_MS 8500U

static int zigbee_stock_termux_present(void) {
    struct stat tb, bc;
    return lstat(ZIGBEE_TERMUX_BACKUP, &tb) == 0 && S_ISREG(tb.st_mode) &&
           lstat(ZIGBEE_TERMUX_BRIDGE, &bc) == 0 && S_ISREG(bc.st_mode);
}

static int zigbee_tpa10_present(void) {
    struct stat rst;
    return lstat(ZIGBEE_TPA10_RST, &rst) == 0 && S_ISREG(rst.st_mode);
}

static int zigbee_stop_pkgs(const char *const *pkgs, size_t count, unsigned *remaining) {
    for (size_t i = 0; i < count; i++) {
        if (*remaining == 0) return -1;
        const char *const stop_argv[] = { "am", "force-stop", pkgs[i], NULL };
        unsigned elapsed = 0;
        int st = sysexec_run_argv_deadline("/system/bin/am", stop_argv, 1, *remaining, &elapsed);
        if (!command_ok(st)) return -1;
        *remaining = (elapsed < *remaining) ? (*remaining - elapsed) : 0;
    }
    return 0;
}

void cmd_zigbeecontain(conn_ctx *ctx, const char *args) {
    if (args[0] != '\0') {
        reply(ctx->fd, "ERR\n");
        return;
    }
    unsigned remaining = ZIGBEE_CONTAIN_BUDGET_MS;
    if (!zigbee_supervisor_containment_begin(&remaining)) {
        reply(ctx->fd, "ERR\n");
        return;
    }
    const char *resp = "ERR\n";
    /*
     * Argument-free by design. Admit either:
     *   (a) Tuya TPA10 (/sys/class/gpio/zigbee_rst/value regular non-symlink; sole vendor UART
     *       holders are com.smartos.xinch.hardware and com.tuya.devicetest, zero GPIO toggle),
     *   (b) a captured native, managed, or guardless 4.x Sonoff /vendor/bin/siliconlabs_host layout,
     *   (c) stock Sonoff 4.x / Gen 2 Termux bridge-cube (/vendor/termux_backup.tar.gz plus regular
     *       /data/data/com.termux/files/usr/z2m/bridge-cube/dist/index.js — never a third-party Termux).
     * The entire sequence shares ZIGBEE_CONTAIN_BUDGET_MS below the app's 10 s timeout, failing
     * closed with ERR on failure, timeout, or exhaustion.
     */
    if (zigbee_tpa10_present()) {
        static const char *const tpa10_pkgs[] = {
            "com.smartos.xinch.hardware",
            "com.tuya.devicetest",
        };
        if (zigbee_stop_pkgs(tpa10_pkgs, sizeof tpa10_pkgs / sizeof tpa10_pkgs[0], &remaining) == 0)
            resp = "OK\n";
        goto done;
    }
    if (zigbee_stock_termux_present()) {
        static const char *const termux_pkgs[] = {
            "com.eWeLinkControlPanel",
            "com.termux.boot",
            "com.termux",
        };
        if (zigbee_stop_pkgs(termux_pkgs, sizeof termux_pkgs / sizeof termux_pkgs[0], &remaining) != 0)
            goto done;
    }
    if (remaining == 0) goto done;
    const char *cmd =
        "d=/vendor/bin/siliconlabs_host; "
        "tb=/vendor/termux_backup.tar.gz; "
        "tu=/data/data/com.termux/files/usr; "
        "bc=\"$tu/z2m/bridge-cube/dist/index.js\"; "
        "has_legacy=0; guard=0; "
        "if [ -x \"$d/zgateway\" ] && [ ! -L \"$d/zgateway\" ]; then "
          "if [ -f \"$d/guard_process.sh\" ] && [ ! -L \"$d/guard_process.sh\" ]; then "
            "if [ -f \"$d/run_guard_process.sh\" ] && [ ! -L \"$d/run_guard_process.sh\" ] && "
               "[ -f \"$d/package_version\" ] && [ ! -L \"$d/package_version\" ]; then "
              "has_legacy=1; guard=1; "
            "elif [ ! -e \"$d/run_guard_process.sh\" ] && [ ! -L \"$d/run_guard_process.sh\" ] && "
                 "[ ! -e \"$d/package_version\" ] && [ ! -L \"$d/package_version\" ]; then "
              "has_legacy=1; guard=1; "
            "fi; "
          "elif [ -f \"$d/run.sh\" ] && [ ! -L \"$d/run.sh\" ] && "
               "[ ! -L \"$d/guard_process.sh\" ] && [ ! -e \"$d/guard_process.sh\" ] && "
               "[ ! -e \"$d/run_guard_process.sh\" ] && [ ! -L \"$d/run_guard_process.sh\" ] && "
               "[ ! -e \"$d/package_version\" ] && [ ! -L \"$d/package_version\" ] && "
               "[ -x \"$d/mosquitto\" ] && [ ! -L \"$d/mosquitto\" ]; then "
            "has_legacy=1; "
          "fi; "
        "fi; "
        "has_termux=0; "
        "if [ -f \"$tb\" ] && [ ! -L \"$tb\" ] && [ -f \"$bc\" ] && [ ! -L \"$bc\" ]; then "
          "has_termux=1; "
        "fi; "
        "[ \"$has_legacy\" -eq 1 ] || [ \"$has_termux\" -eq 1 ] || exit 3; "
        "scan() { "
          "guards=''; rest=''; gateways=''; "
          "for p in $(ls -l /proc/[0-9]*/exe 2>/dev/null | sed -n "
            "-e \"s|.* \\([^ ]*\\)/exe -> $d/zgateway\\$|\\1|p\" "
            "-e \"s|.* \\([^ ]*\\)/exe -> /system/bin/sh\\$|\\1|p\" "
            "-e \"s|.* \\([^ ]*\\)/exe -> $d/mosquitto\\$|\\1|p\" "
            "-e \"s|.* \\([^ ]*\\)/exe -> $tu/bin/node\\$|\\1|p\" "
            "-e \"s|.* \\([^ ]*\\)/exe -> $tu/bin/mosquitto\\$|\\1|p\"); do "
            "[ -d \"$p\" ] || continue; "
            "pid=${p#/proc/}; exe=$(readlink \"$p/exe\" 2>/dev/null || true); "
            "args=$(tr '\\000' ' ' < \"$p/cmdline\" 2>/dev/null | sed 's/ $//'); "
            "case \"$exe|$args\" in "
              "\"$d/zgateway|$d/zgateway\"|\"$d/zgateway|$d/zgateway \"*|"
              "\"$d/zgateway|zgateway\"|\"$d/zgateway|zgateway \"*) "
                "[ \"$has_legacy\" -eq 0 ] || { rest=\"$rest $pid\"; gateways=\"$gateways $pid\"; } ;; "
              "\"/system/bin/sh|sh $d/guard_process.sh\"|"
              "\"/system/bin/sh|/system/bin/sh $d/guard_process.sh\") "
                "[ \"$guard\" -eq 0 ] || guards=\"$guards $pid\" ;; "
              "\"$d/mosquitto|$d/mosquitto -c $d/mosquitto.conf\"|"
              "\"$d/mosquitto|$d/mosquitto -c $d/mosquitto.conf \"*) "
                "[ \"$has_legacy\" -eq 0 ] || rest=\"$rest $pid\" ;; "
              "\"$tu/bin/node|$tu/bin/node $bc\"|\"$tu/bin/node|$tu/bin/node $bc \"*|"
              "\"$tu/bin/node|node $bc\"|\"$tu/bin/node|node $bc \"*) "
                "[ \"$has_termux\" -eq 0 ] || { rest=\"$rest $pid\"; gateways=\"$gateways $pid\"; } ;; "
              "\"$tu/bin/mosquitto|$tu/bin/mosquitto \"*|\"$tu/bin/mosquitto|mosquitto \"*) "
                "[ \"$has_termux\" -eq 0 ] || rest=\"$rest $pid\" ;; "
            "esac; "
          "done; "
        "}; "
        "stop() { "
          "kill -TERM \"$@\" 2>/dev/null || true; sleep 1; "
          "alive=''; for pid in \"$@\"; do [ -d /proc/$pid ] && alive=\"$alive $pid\"; done; "
          "[ -z \"$alive\" ] || { kill -KILL $alive 2>/dev/null || true; sleep 1; }; "
          "alive=''; for pid in \"$@\"; do [ -d /proc/$pid ] && alive=\"$alive $pid\"; done; "
        "}; "
        "demote() { "
          "for pid in $gateways; do if [ -d /proc/$pid ]; then "
            "renice 19 -p $pid >/dev/null 2>&1 || true; "
            "[ -w /dev/cpuset/background/tasks ] && echo $pid > /dev/cpuset/background/tasks 2>/dev/null || true; "
          "fi; done; "
          "exit 2; "
        "}; "
        "scan; "
        "if [ -n \"$guards\" ]; then "
          "stop $guards; "
          "scan; "
          "[ -z \"$guards\" ] || demote; "
        "fi; "
        "[ -n \"$rest\" ] || exit 0; "
        "stop $rest; "
        "scan; "
        "[ -z \"$guards$rest\" ] && exit 0; "
        "demote";
    int status = sysexec_run_constant_deadline(cmd, remaining, NULL);
    if (command_ok(status)) resp = "OK\n";
    else if (command_exited_with(status, 2)) resp = "PARTIAL\n";
done:
    zigbee_supervisor_containment_end();
    reply(ctx->fd, resp);
}

void cmd_screencap(conn_ctx *ctx, const char *args) {
    (void)args;
    screencap_to(ctx->fd);   // raw PNG bytes; server closes on the client half-close → client gets EOF
}

void cmd_stop(conn_ctx *ctx, const char *args) {
    char pkg[128] = "";
    sscanf(args, "%127s", pkg);
    reply(ctx->fd, stop_pkg(pkg) == 0 ? "OK\n" : "ERR\n");
}

void cmd_disable(conn_ctx *ctx, const char *args) {
    char pkg[128] = "";
    sscanf(args, "%127s", pkg);
    reply(ctx->fd, set_pkg_enabled(pkg, 0) == 0 ? "OK\n" : "ERR\n");
}

void cmd_enable(conn_ctx *ctx, const char *args) {
    char pkg[128] = "";
    sscanf(args, "%127s", pkg);
    reply(ctx->fd, set_pkg_enabled(pkg, 1) == 0 ? "OK\n" : "ERR\n");
}

void cmd_overlay(conn_ctx *ctx, const char *args) {
    char pkg[128] = "", mode[16] = "", extra[2] = "";
    int fields = sscanf(args, "%127s %15s %1s", pkg, mode, extra);
    if (fields == 1) {
        char out[32];
        reply(ctx->fd, get_overlay(pkg, out, sizeof out) == 0 ? out : "ERR\n");
    } else if (fields == 2) {
        reply(ctx->fd, set_overlay(pkg, mode) == 0 ? "OK\n" : "ERR\n");
    } else {
        reply(ctx->fd, "ERR\n");
    }
}

// --- GRANT ----------------------------------------------------------------------------------------
// GRANT exists so the app never needs `su`. On the SuperSU panels root is granted per uid behind a
// prompt nobody can answer remotely, so this authenticated socket is the app's only root channel for
// the grants it repairs at startup.
//
// It refuses any package that is not the app's own id. That is not a convenience check: it is why
// the verb is safe to expose at all. It does not take a free-form permission, appop or setting name
// either — the capability argument selects from a fixed table, so the request can choose WHICH of a
// known set of grants to apply and nothing else.
//
// The app sends it at every service start for each grant Android reports missing, so it must never
// undo the owner's choice. A runtime permission or app op goes through Panel Assistant's own repair
// rules (pa_commands.h): a denial the owner or a device policy recorded, or an app op anyone set, is
// kept and answered ERR, so the app logs it as not repaired; an unreadable state is never a reason to
// grant.

// The grants the provisioner applies over ADB, which the app must instead obtain for itself.
// Each entry names the exact actuator and arguments; nothing about a request reaches the command line
// except the already-validated package id.
enum grant_kind { GRANT_PERMISSION, GRANT_APPOP, GRANT_BATTERY, GRANT_ACCESSIBILITY };

static const struct {
    const char *capability;
    enum grant_kind kind;
    const char *name;     // permission or appop name; unused by BATTERY/ACCESSIBILITY
} GRANTS[] = {
    { "NOTIFICATIONS",  GRANT_PERMISSION,    "android.permission.POST_NOTIFICATIONS" },
    { "MICROPHONE",     GRANT_PERMISSION,    "android.permission.RECORD_AUDIO" },
    { "CAMERA",         GRANT_PERMISSION,    "android.permission.CAMERA" },
    { "WRITESETTINGS",  GRANT_APPOP,         "WRITE_SETTINGS" },
    { "OVERLAY",        GRANT_APPOP,         "SYSTEM_ALERT_WINDOW" },
    { "BATTERY",        GRANT_BATTERY,       NULL },
    { "ACCESSIBILITY",  GRANT_ACCESSIBILITY, NULL },
};

// `cmd deviceidle` is the modern path and `dumpsys deviceidle` the fallback some vendor builds still
// need; the app probes the same pair. Whitelisting an already-whitelisted package is a no-op, so the
// verb stays idempotent.
static int grant_battery(const char *pkg) {
    uint64_t deadline = framework_deadline();
    char argument[160];
    if (snprintf(argument, sizeof argument, "+%s", pkg) >= (int)sizeof argument) return -1;
    const char *const modern[] = { "cmd", "deviceidle", "whitelist", argument, NULL };
    if (command_ok(sysexec_run_argv_timeout("/system/bin/cmd", modern, 1, framework_remaining(deadline), NULL))) return 0;
    const char *const legacy[] = { "dumpsys", "deviceidle", "whitelist", argument, NULL };
    return command_ok(sysexec_run_argv_timeout("/system/bin/dumpsys", legacy, 1, framework_remaining(deadline), NULL)) ? 0 : -1;
}

// enabled_accessibility_services is a colon-separated list that other services share, so this is a
// read-modify-write and never a blind overwrite. The value read back is written out again as a single
// argv field, never through a shell, but it is still rejected unless it looks like a component list:
// a setting this daemon cannot account for is not something root should hand back to the framework.
static int accessibility_list_plausible(const char *value) {
    for (const char *p = value; *p; p++) {
        if ((*p >= 'A' && *p <= 'Z') || (*p >= 'a' && *p <= 'z') || (*p >= '0' && *p <= '9')) continue;
        if (*p == '.' || *p == '_' || *p == '/' || *p == ':' || *p == '-') continue;
        return 0;
    }
    return 1;
}

static int grant_accessibility(const char *pkg) {
    uint64_t deadline = framework_deadline();
    // A component is the id plus the service class. The `.input.…` shorthand resolves against the id
    // and names the same class; an entry naming any other class is left for the framework.
    char component[256], shorthand[160];
    if (snprintf(component, sizeof component, "%s/%s", pkg, APP_ACCESSIBILITY_CLASS) >= (int)sizeof component)
        return -1;
    if (snprintf(shorthand, sizeof shorthand, "%s/.input.PanelAccessibilityService", pkg) >= (int)sizeof shorthand)
        return -1;

    char existing[1024];
    const char *const get[] = { "settings", "get", "secure", "enabled_accessibility_services", NULL };
    if (!command_ok(sysexec_capture_argv_timeout("/system/bin/settings", get, existing, sizeof existing, framework_remaining(deadline), NULL))) return -1;
    size_t length = strlen(existing);
    while (length > 0 && (existing[length - 1] == '\n' || existing[length - 1] == '\r' ||
                          existing[length - 1] == ' ')) existing[--length] = '\0';
    // `settings get` prints "null" for an unset secure setting; it is not a list containing "null".
    if (strcmp(existing, "null") == 0) existing[0] = '\0', length = 0;
    if (!accessibility_list_plausible(existing)) return -1;

    // Either spelling counts as present. A retry of an interrupted grant must converge rather than
    // append the component a second time.
    int present = 0;
    char scan[sizeof existing];
    memcpy(scan, existing, length + 1);
    char *save = NULL;
    for (char *entry = strtok_r(scan, ":", &save); entry && !present; entry = strtok_r(NULL, ":", &save))
        present = strcmp(entry, component) == 0 || strcmp(entry, shorthand) == 0;

    if (!present) {
        char updated[sizeof existing + sizeof component];
        int written = length > 0
            ? snprintf(updated, sizeof updated, "%s:%s", existing, component)
            : snprintf(updated, sizeof updated, "%s", component);
        if (written < 0 || (size_t)written >= sizeof updated) return -1;
        const char *const put[] = {
            "settings", "put", "secure", "enabled_accessibility_services", updated, NULL
        };
        if (!command_ok(sysexec_run_argv_timeout("/system/bin/settings", put, 1, framework_remaining(deadline), NULL))) return -1;
    }

    const char *const enable[] = { "settings", "put", "secure", "accessibility_enabled", "1", NULL };
    return command_ok(sysexec_run_argv_timeout("/system/bin/settings", enable, 1, framework_remaining(deadline), NULL)) ? 0 : -1;
}

static int apply_grant(const char *pkg, const char *capability) {
    if (!valid_pkg(pkg) || !helper_known_package(pkg)) return -1;
    for (size_t i = 0; i < sizeof GRANTS / sizeof GRANTS[0]; i++) {
        if (strcmp(capability, GRANTS[i].capability) != 0) continue;
        switch (GRANTS[i].kind) {
            case GRANT_PERMISSION:
                return pa_grant_runtime_permission(pkg, GRANTS[i].name);
            case GRANT_APPOP:
                return pa_grant_app_op(pkg, GRANTS[i].name);
            case GRANT_BATTERY:
                return grant_battery(pkg);
            case GRANT_ACCESSIBILITY:
                return grant_accessibility(pkg);
        }
    }
    return -1;      // an unknown capability is refused, never passed through
}

void cmd_grant(conn_ctx *ctx, const char *args) {
    char pkg[128] = "", capability[32] = "", extra[2] = "";
    if (sscanf(args, "%127s %31s %1s", pkg, capability, extra) != 2) {
        reply(ctx->fd, "ERR\n");
        return;
    }
    reply(ctx->fd, apply_grant(pkg, capability) == 0 ? "OK\n" : "ERR\n");
}

// APK installation is streamed over the authenticated socket. The former pathname INSTALL accepted
// an app-private pathname which root then reopened; even with lexical validation that API cannot bind
// the checked inode to the copied inode and creates avoidable symlink/FIFO/TOCTOU risk. Keep the verb
// as a fail-closed compatibility response, but never open a caller-selected pathname.
static pthread_mutex_t install_lock = PTHREAD_MUTEX_INITIALIZER;

#ifdef HAPANELD_TEST
#include "test_tmp.h"
#define INSTALL_STAGE_PARENT HAPANELD_TEST_TMP
#define INSTALL_STAGE_NAME   ".hapaneld-helper-test"
#else
#define INSTALL_STAGE_PARENT "/data/local"
#define INSTALL_STAGE_NAME   ".hapaneld-helper"
#endif
#define INSTALL_STAGE_DIR INSTALL_STAGE_PARENT "/" INSTALL_STAGE_NAME
#define INSTALL_APK_NAME "hapaneld-install.apk"
#define INSTALL_STREAM_STAGE INSTALL_STAGE_DIR "/" INSTALL_APK_NAME
#define INSTALL_VERIFIER_NAME "apk-verifier.jar"
#define INSTALL_VERIFIER_PATH INSTALL_STAGE_DIR "/" INSTALL_VERIFIER_NAME
#define MAX_INSTALL_STREAM_BYTES (256ULL * 1024ULL * 1024ULL)
#define INSTALL_HEADROOM_BYTES   (32ULL * 1024ULL * 1024ULL)
#ifndef HAPANELD_INSTALL_DRAIN_TIMEOUT_MS
#define HAPANELD_INSTALL_DRAIN_TIMEOUT_MS (IDLE_SEC * 1000U)
#endif

static const char *install_stage_error(int error) {
    return error == ENOSPC ? "FAIL NO_SPACE\n" : "FAIL STAGING_FAILED\n";
}

/* Build a root-owned 0700 compartment below root-controlled /data/local (production). Opening the
 * directory itself with O_NOFOLLOW rejects a preplanted link. Do not put this below /data/local/tmp:
 * Android's shell user owns that parent and could rename even a root-owned child. Both streaming and
 * legacy cp may safely reopen the stage pathname inside this protected directory. */
static int open_install_dir(void) {
    int parent = open(INSTALL_STAGE_PARENT, O_RDONLY | O_DIRECTORY | O_NOFOLLOW | O_CLOEXEC);
    if (parent < 0) return -1;
    struct stat parent_st;
    if (fstat(parent, &parent_st) != 0 || !S_ISDIR(parent_st.st_mode) ||
        (parent_st.st_uid != 0 && parent_st.st_uid != geteuid()) ||
        ((parent_st.st_mode & (S_IWGRP | S_IWOTH)) != 0 && (parent_st.st_mode & S_ISVTX) == 0)) {
        close(parent);
        errno = EACCES;
        return -1;
    }
    if (mkdirat(parent, INSTALL_STAGE_NAME, 0700) != 0 && errno != EEXIST) {
        int error = errno;
        close(parent);
        errno = error;
        return -1;
    }
    int fd = openat(parent, INSTALL_STAGE_NAME, O_RDONLY | O_DIRECTORY | O_NOFOLLOW | O_CLOEXEC);
    int error = errno;
    close(parent);
    if (fd < 0) { errno = error; return -1; }
    struct stat st;
    if (fstat(fd, &st) != 0 || !S_ISDIR(st.st_mode) || st.st_uid != geteuid()) {
        close(fd);
        errno = EACCES;
        return -1;
    }
    if (fchmod(fd, 0700) != 0) {
        error = errno;
        close(fd);
        errno = error;
        return -1;
    }
    return fd;
}

static int open_install_stage(void) {
    int dir = open_install_dir();
    if (dir < 0) return -1;
    if (unlinkat(dir, INSTALL_APK_NAME, 0) != 0 && errno != ENOENT) {
        int error = errno;
        close(dir);
        errno = error;
        return -1;
    }
    int fd = openat(
        dir,
        INSTALL_APK_NAME,
        O_WRONLY | O_CREAT | O_EXCL | O_NOFOLLOW | O_CLOEXEC,
        0644
    );
    int error = errno;
    close(dir);
    if (fd < 0) { errno = error; return -1; }
    struct stat st;
    if (fstat(fd, &st) != 0 || !S_ISREG(st.st_mode) || st.st_uid != geteuid() || st.st_nlink != 1) {
        close(fd);
        unlink(INSTALL_STREAM_STAGE);
        errno = EACCES;
        return -1;
    }
    return fd;
}

#if !defined(__ANDROID__) && !defined(HAPANELD_TEST)
// The host compile check has no Android verifier. Refuse installation.
static const char *verify_install_stage(uint64_t install_deadline, int *companion_downgrade) {
    (void)install_deadline;
    (void)companion_downgrade;
    return "FAIL VERIFY_UNAVAILABLE\n";
}
#else
// The verifier DEX travels inside the helper ELF, so an app process cannot replace its code or
// policy. Materialize it only in the helper's existing root-owned staging compartment.
#ifndef HAPANELD_VERIFIER_BLOB
#error HAPANELD_VERIFIER_BLOB must name the built verifier DEX container
#endif
__asm__(".pushsection .rodata\n"
        ".global hapaneld_verifier_start\n"
        "hapaneld_verifier_start:\n"
        ".incbin \"" HAPANELD_VERIFIER_BLOB "\"\n"
        ".global hapaneld_verifier_end\n"
        "hapaneld_verifier_end:\n"
        ".popsection\n");
extern const unsigned char hapaneld_verifier_start[], hapaneld_verifier_end[];

static int stage_install_verifier(void) {
    int dir = open_install_dir();
    if (dir < 0) return -1;
    if (unlinkat(dir, INSTALL_VERIFIER_NAME, 0) != 0 && errno != ENOENT) {
        close(dir);
        return -1;
    }
    int fd = openat(dir, INSTALL_VERIFIER_NAME,
                    O_WRONLY | O_CREAT | O_EXCL | O_NOFOLLOW | O_CLOEXEC, 0600);
    if (fd < 0) { close(dir); return -1; }
    const unsigned char *cursor = hapaneld_verifier_start;
    while (cursor < hapaneld_verifier_end) {
        ssize_t n = write(fd, cursor, (size_t)(hapaneld_verifier_end - cursor));
        if (n < 0 && errno == EINTR) continue;
        if (n <= 0) break;
        cursor += n;
    }
    int ok = cursor == hapaneld_verifier_end;
    if (ok && fsync(fd) != 0) ok = 0;
    if (close(fd) != 0) ok = 0;
    if (!ok) {
        unlinkat(dir, INSTALL_VERIFIER_NAME, 0);
    }
    close(dir);
    return ok ? 0 : -1;
}

static const char VERIFY_ALLOW_VERDICT[] = "HAPANELD_APK_VERIFIED ALLOW\n";
static const char VERIFY_COMPANION_VERDICT[] = "HAPANELD_APK_VERIFIED COMPANION\n";

static int verifier_verdict_matches(const char *output, size_t used, const char *expected) {
    size_t expected_len = strlen(expected);
    return used == expected_len && memcmp(output, expected, expected_len) == 0;
}

static const char *verify_install_stage(uint64_t install_deadline, int *companion_downgrade) {
    char sdk[8] = "";
#ifdef HAPANELD_TEST
    strcpy(sdk, "26"); // Host fixtures have no Android property area.
#else
    if (props_get("ro.build.version.sdk", sdk, sizeof sdk) != 0) return "FAIL VERIFY_UNAVAILABLE\n";
    uint32_t value = 0;
    if (parse_u32(sdk, 26, 99, &value) != 0) return "FAIL VERIFY_UNAVAILABLE\n";
#endif
    if (!framework_remaining(install_deadline) || stage_install_verifier() != 0)
        return "FAIL VERIFY_UNAVAILABLE\n";
    char verdict[64];
    size_t verdict_len = 0;
    unsigned remaining = framework_remaining(install_deadline);
    int status = remaining ? sysexec_capture_apk_verifier(INSTALL_VERIFIER_PATH, sdk,
                                                          INSTALL_STREAM_STAGE, verdict,
                                                          sizeof verdict, remaining, &verdict_len) : -2;
    unlink(INSTALL_VERIFIER_PATH);
    if (framework_remaining(install_deadline)) {
        if (status == 0 && verifier_verdict_matches(verdict, verdict_len, VERIFY_ALLOW_VERDICT)) {
            *companion_downgrade = 0;
            return NULL;
        }
        if (command_exited_with(status, 11) &&
            verifier_verdict_matches(verdict, verdict_len, VERIFY_COMPANION_VERDICT)) {
            *companion_downgrade = 1;
            return NULL;
        }
    }
    return command_exited_with(status, 10) ? "FAIL APK_REJECTED\n" : "FAIL VERIFY_UNAVAILABLE\n";
}

#endif

void cmd_install(conn_ctx *ctx, const char *args) {
    (void)args;
    reply(ctx->fd, "ERR\n");
}

static int parse_install_stream_size(const char *args, uint64_t *size) {
    return parse_u64(args, 1, MAX_INSTALL_STREAM_BYTES, size);
}

static const char *write_install_chunk(int fd, const char *buf, size_t count) {
    while (count > 0) {
        ssize_t written = write(fd, buf, count);
        if (written < 0) {
            if (errno == EINTR) continue;
            return install_stage_error(errno);
        }
        if (written == 0) return "FAIL STAGING_FAILED\n";
        buf += written;
        count -= (size_t)written;
    }
    return NULL;
}

static const char *copy_install_payload(int input, int output, uint64_t remaining) {
    char buf[65536];
    const char *stage_failure = NULL;
    uint64_t drain_deadline = 0;
    for (;;) {
        if (stage_failure) {
            // The client reads its reply after writing and half-closing. Discard only the
            // admitted body within a fixed budget so a stalled sender cannot extend cleanup.
            unsigned timeout = framework_remaining(drain_deadline);
            if (!timeout) return stage_failure;
            struct pollfd event = { .fd = input, .events = POLLIN };
            int ready = poll(&event, 1, (int)timeout);
            if (ready < 0 && errno == EINTR) continue;
            if (ready <= 0) return stage_failure;
        }

        // EOF after exactly the declared bytes is part of the frame.
        size_t wanted = remaining == 0 ? 1 : remaining < sizeof buf ? (size_t)remaining : sizeof buf;
        ssize_t n = stage_failure ? recv(input, buf, wanted, MSG_DONTWAIT) : read(input, buf, wanted);
        if (n < 0 && (errno == EINTR || (stage_failure && (errno == EAGAIN || errno == EWOULDBLOCK))))
            continue;
        if (stage_failure && (n <= 0 || remaining == 0)) return stage_failure;
        if (n == 0 && remaining == 0) return NULL;
        if (n <= 0 || remaining == 0) return "FAIL UPLOAD_FAILED\n";
        remaining -= (uint64_t)n;
        if (!stage_failure && (stage_failure = write_install_chunk(output, buf, (size_t)n)))
            drain_deadline = deadline_after(HAPANELD_INSTALL_DRAIN_TIMEOUT_MS);
    }
}

static int starts_with(const char *text, const char *prefix) {
    return strncmp(text, prefix, strlen(prefix)) == 0;
}

static int pm_storage_exception(const char *output) {
    // Older Java pm prints the session-creation exception as a single Error line. The
    // package shell command prints the same exception first, followed by its stack trace.
    if (starts_with(output, "Error: ")) output += strlen("Error: ");
    else if (starts_with(output, "\nException occurred while executing 'install':\n"))
        output += strlen("\nException occurred while executing 'install':\n");
    else if (starts_with(output, "\nException occurred while executing:\n"))
        output += strlen("\nException occurred while executing:\n");
    else return 0;
    if (starts_with(output, "android.os.ParcelableException: "))
        output += strlen("android.os.ParcelableException: ");
    const char *prefix = "java.io.IOException: ";
    if (!starts_with(output, prefix)) return 0;
    output += strlen(prefix);
    size_t len = strcspn(output, "\r\n");
    const char *internal = "Requested internal only, but not enough space";
    const char *existing = "Not enough space on existing volume ";
    const char *upgrade = " upgrade";
    const char *automatic = "No special requests, but no room on allowed volumes. ";
    return (len == strlen(internal) && starts_with(output, internal)) ||
        (len > strlen(existing) + strlen(upgrade) && starts_with(output, existing) &&
         memcmp(output + len - strlen(upgrade), upgrade, strlen(upgrade)) == 0) ||
        (len >= strlen(automatic) && starts_with(output, automatic));
}

static int pm_write_no_space(const char *message, const char *end) {
    // StorageManagerService reports both byte counts in the session write IOException.
    const char *prefix = "Failed to allocate ";
    const char *separator = " because only ";
    const char *suffix = " allocatable";
    if (!starts_with(message, prefix)) return 0;
    message += strlen(prefix);
    size_t digits = strspn(message, "0123456789");
    if (!digits || !starts_with(message + digits, separator)) return 0;
    message += digits + strlen(separator);
    digits = strspn(message, "0123456789");
    return digits && starts_with(message + digits, suffix) && message + digits + strlen(suffix) == end;
}

static const char *pm_install_failure(const char *output, size_t used) {
    // Only a PackageManager result or a known pre-commit failure can resolve this request.
    // An empty capture (including overflow) or a wrapper/Binder error leaves it uncertain.
    if (!used || memchr(output, '\0', used)) return NULL;
    if (pm_storage_exception(output)) return "FAIL NO_SPACE\n";

    if (used > 0 && output[used - 1] == '\n') used--;
    if (used > 0 && output[used - 1] == '\r') used--;
    if (memchr(output, '\n', used) || memchr(output, '\r', used)) return NULL;

    const char *write_prefix = "Error: failed to write; ";
    if (used > strlen(write_prefix) && starts_with(output, write_prefix)) {
        return pm_write_no_space(output + strlen(write_prefix), output + used)
            ? "FAIL NO_SPACE\n" : "FAIL PM_FAILED\n";
    }

    const char *prefix = "Failure [";
    if (used <= strlen(prefix) + 1 || output[used - 1] != ']' || !starts_with(output, prefix))
        return NULL;
    const char *code = output + strlen(prefix);
    static const struct { const char *code; const char *reply; } reasons[] = {
        { "INSTALL_FAILED_INSUFFICIENT_STORAGE", "FAIL NO_SPACE\n" },
        { "INSTALL_FAILED_UPDATE_INCOMPATIBLE", "FAIL SIGNATURE_MISMATCH\n" },
        { "INSTALL_FAILED_SHARED_USER_INCOMPATIBLE", "FAIL SIGNATURE_MISMATCH\n" },
        { "INSTALL_FAILED_VERSION_DOWNGRADE", "FAIL VERSION_DOWNGRADE\n" },
        { "INSTALL_FAILED_INVALID_APK", "FAIL INVALID_APK\n" },
        { "INSTALL_PARSE_FAILED_NO_CERTIFICATES", "FAIL INVALID_APK\n" },
    };
    for (size_t i = 0; i < sizeof reasons / sizeof reasons[0]; i++) {
        size_t len = strlen(reasons[i].code);
        const char *end = output + used - 1;
        if (starts_with(code, reasons[i].code) && (code + len == end ||
            (end - (code + len) > 2 && code[len] == ':' && code[len + 1] == ' ')))
            return reasons[i].reply;
    }
    return "FAIL PM_FAILED\n";
}

// Two-phase upload keeps binary bytes out of server.c's line accumulator: the client sends only this
// command, waits for READY, then writes exactly <bytes>. The app opened its own private file, while
// this SELinux domain reads only the authenticated socket and writes the root staging path.
static void install_stream(conn_ctx *ctx, const char *args, int upgrade_only, int reasoned) {
    ctx->terminal = 1;
    uint64_t size;
    // Preserve a CRLF delimiter already read in full. Any other prefetched bytes arrived
    // before admission and cannot be a valid body.
    size_t delimiter_tail = ctx->request_terminator == '\r' && ctx->body_prefix_len &&
        ctx->body_prefix[0] == '\n' ? 1 : 0;
    if (ctx->body_prefix_len > delimiter_tail || parse_install_stream_size(args, &size) != 0) {
        reply(ctx->fd, "STREAMERR\n");
        return;
    }
    if (guard_maintenance_install_begin() != 0) {
        reply(ctx->fd, "BUSY\n");
        return;
    }
    if (pthread_mutex_trylock(&install_lock) != 0) {
        guard_maintenance_install_end();
        reply(ctx->fd, "BUSY\n");
        return;
    }

    int stale_dir = open_install_dir();
    if (stale_dir >= 0) {
        (void)unlinkat(stale_dir, INSTALL_APK_NAME, 0);
        close(stale_dir);
    }

    struct statvfs space;
    const char *result = NULL;
    if (statvfs(INSTALL_STAGE_PARENT, &space) != 0 || space.f_frsize == 0) {
        result = "FAIL STAGING_FAILED\n";
    } else if ((uint64_t)space.f_bavail < (size + INSTALL_HEADROOM_BYTES - 1) / space.f_frsize + 1) {
        result = "FAIL NO_SPACE\n";
    }

    int output = -1;
    if (!result) {
        output = open_install_stage();
        if (output < 0 || fchmod(output, 0644) != 0) {
            result = install_stage_error(errno);
            if (output >= 0) close(output);
            unlink(INSTALL_STREAM_STAGE);
        }
    }
    if (result) {
        pthread_mutex_unlock(&install_lock);
        guard_maintenance_install_end();
        reply(ctx->fd, reasoned ? result : "STREAMERR\n");
        return;
    }

    if (reply(ctx->fd, "READY\n") == 0) result = copy_install_payload(ctx->fd, output, size);
    else result = "FAIL UPLOAD_FAILED\n";
    if (!result && fsync(output) != 0) result = install_stage_error(errno);
    if (close(output) != 0 && !result) result = install_stage_error(errno);
    uint64_t install_deadline = deadline_after(HAPANELD_INSTALL_TIMEOUT_MS);
    int companion_downgrade = 0;
    if (!result) result = verify_install_stage(install_deadline, &companion_downgrade);
    if (!result) {
        const char *const upgrade_argv[] = { "pm", "install", "-r", INSTALL_STREAM_STAGE, NULL };
        const char *const replace_argv[] = { "pm", "install", "-r", "-d", INSTALL_STREAM_STAGE, NULL };
        const char *const *argv = !upgrade_only && companion_downgrade ? replace_argv : upgrade_argv;
        char pm_output[4096];
        size_t used = 0;
        unsigned remaining = framework_remaining(install_deadline);
        int status = remaining ? (reasoned
            ? sysexec_capture_argv_result("/system/bin/pm", argv, pm_output, sizeof pm_output,
                                          &used, remaining)
            : sysexec_run_argv_timeout("/system/bin/pm", argv, 1, remaining, NULL)) : -2;
        // A lost wrapper cannot adjudicate PackageManager's work: Binder may already have committed.
        // Final EOF keeps the app's existing may-have-committed recovery rather than a false rejection.
        if (status == 0) result = "OK\n";
        else if (status >= 0 && (!reasoned || WIFEXITED(status)))
            result = reasoned ? pm_install_failure(pm_output, used) : "ERR\n";
    } else if (!reasoned && strcmp(result, "FAIL APK_REJECTED\n") != 0 &&
               strcmp(result, "FAIL VERIFY_UNAVAILABLE\n") != 0) result = "ERR\n";
    unlink(INSTALL_STREAM_STAGE);
    pthread_mutex_unlock(&install_lock);
    guard_maintenance_install_end();
    if (result) reply(ctx->fd, result);
    else shutdown(ctx->fd, SHUT_RDWR);
}

void cmd_installstream(conn_ctx *ctx, const char *args) {
    install_stream(ctx, args, 0, 0);
}

// A provider update must preserve PackageManager's downgrade rejection even if another installer
// advances the package after the app's last observation. Older helpers refuse this distinct verb.
void cmd_installstreamupgrade(conn_ctx *ctx, const char *args) {
    install_stream(ctx, args, 1, 0);
}

void cmd_installstream2(conn_ctx *ctx, const char *args) {
    install_stream(ctx, args, 0, 1);
}

void cmd_installstreamupgrade2(conn_ctx *ctx, const char *args) {
    install_stream(ctx, args, 1, 1);
}

// Compatibility acknowledgement for clients which clean retained inputs from the removed pathname
// installer. No pathname is opened and the streamed installer has no app-private retained input.
void cmd_installgc(conn_ctx *ctx, const char *args) {
    char path[256] = "";
    sscanf(args, "%255s", path);
    if (!valid_apk_path(path)) {
        reply(ctx->fd, "ERR\n");
        return;
    }
    if (pthread_mutex_trylock(&install_lock) != 0) {
        reply(ctx->fd, "BUSY\n");
        return;
    }
    pthread_mutex_unlock(&install_lock);
    reply(ctx->fd, "OK\n");
}
