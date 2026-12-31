#include <errno.h>
#include <fcntl.h>
#include <stdarg.h>
#include <signal.h>
#include <stddef.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/socket.h>
#include <sys/stat.h>
#include <sys/un.h>
#include <unistd.h>

#include "input.h"
#include "gpio.h"
#include "guard_maintenance.h"
#include "led.h"
#include "screen.h"
#include "server.h"
#include "sysexec_stub.h"
#include "test_tmp.h"

// Host-only redirection keeps production GOVREAD paths fixed while socket clients supply files.
int __real_open(const char *path, int flags, ...);
int __wrap_open(const char *path, int flags, ...) {
    // Host tests must never change any real CPU's governor, even when sysfs is writable.
    const char suffix[] = "/cpufreq/scaling_governor";
    size_t path_size = strlen(path);
    if ((flags & O_ACCMODE) != O_RDONLY &&
        strncmp(path, "/sys/devices/system/cpu/", 24) == 0 &&
        path_size >= sizeof suffix - 1 && strcmp(path + path_size - (sizeof suffix - 1), suffix) == 0) {
        errno = EACCES;
        return -1;
    }
    const char *fixture = NULL;
    int governor = 0;
    if (strcmp(path, "/sys/devices/system/cpu/cpu0/cpufreq/scaling_governor") == 0) {
        governor = 1;
        fixture = getenv("HAPANELD_TEST_GOV_CURRENT");
    } else if (strcmp(path, "/sys/devices/system/cpu/cpu0/cpufreq/scaling_available_governors") == 0) {
        governor = 1;
        fixture = getenv("HAPANELD_TEST_GOV_AVAILABLE");
    }
    if (!strcmp(path, "/proc/net/tcp") || !strcmp(path, "/proc/net/tcp6")) {
        fixture = getenv(!strcmp(path, "/proc/net/tcp") ? "HAPANELD_TEST_ADB_TCP" : "HAPANELD_TEST_ADB_TCP6");
        if (!fixture || !*fixture || (flags & O_ACCMODE) != O_RDONLY) { errno = EACCES; return -1; }
        return __real_open(fixture, flags);
    }
    if (governor) {
        if (!fixture || !*fixture || (flags & O_ACCMODE) != O_RDONLY) { errno = EACCES; return -1; }
        return __real_open(fixture, flags);
    }
    int needs_mode = (flags & O_CREAT) != 0;
#ifdef O_TMPFILE
    needs_mode = needs_mode || (flags & O_TMPFILE) == O_TMPFILE;
#endif
    if (!needs_mode) return __real_open(path, flags);
    va_list ap;
    va_start(ap, flags);
    mode_t mode = (mode_t)va_arg(ap, int);
    va_end(ap);
    return __real_open(path, flags, mode);
}

// Inject ENOSPC into only the first staged APK write after the configured byte count.
static _Thread_local int install_stage_fault;
static _Thread_local size_t install_stage_remaining;

ssize_t __real_write(int fd, const void *buf, size_t count);
ssize_t __wrap_write(int fd, const void *buf, size_t count) {
    if (!install_stage_fault) return __real_write(fd, buf, count);
    struct stat output, stage;
    if (fstat(fd, &output) != 0 || !S_ISREG(output.st_mode) ||
        stat(HAPANELD_TEST_TMP "/.hapaneld-helper-test/hapaneld-install.apk", &stage) != 0 ||
        output.st_dev != stage.st_dev || output.st_ino != stage.st_ino)
        return __real_write(fd, buf, count);
    if (!install_stage_remaining) {
        install_stage_fault = 0;
        errno = ENOSPC;
        return -1;
    }
    if (count > install_stage_remaining) count = install_stage_remaining;
    ssize_t written = __real_write(fd, buf, count);
    if (written > 0) install_stage_remaining -= (size_t)written;
    return written;
}

static volatile sig_atomic_t running = 1;
static int listener = -1;

static void stop_server(int signal_number) {
    (void)signal_number;
    running = 0;
    if (listener >= 0) close(listener);
}

int main(int argc, char **argv) {
    if (argc != 3 || argv[1][0] == '\0' || argv[2][0] == '\0' ||
        strlen(argv[1]) >= sizeof(((struct sockaddr_un *)0)->sun_path)) {
        fprintf(stderr, "usage: socket-test-server <socket-path> <guard-test-parent>\n");
        return 2;
    }
    if (setenv("HAPANELD_GUARD_TEST_PARENT", argv[2], 1) != 0) return 2;
    if (setenv("HAPANELD_TEST_WEBVIEW_DIR", argv[2], 1) != 0) return 2;

    sysexec_stub_reset();
    sysexec_stub_add_popen("screencap -p", "PNG\nfixture\n", 0);
    const char *verify_mode = getenv("HAPANELD_TEST_VERIFY_APK");
    if (!verify_mode || strcmp(verify_mode, "allow") == 0)
        sysexec_stub_add_popen("io.panelassistant.android.helper.VerifyApk", "HAPANELD_APK_VERIFIED ALLOW\n", 0);
    else if (strcmp(verify_mode, "companion") == 0)
        sysexec_stub_add_popen("io.panelassistant.android.helper.VerifyApk", "HAPANELD_APK_VERIFIED COMPANION\n", 11 << 8);
    else if (strcmp(verify_mode, "rejected") == 0)
        sysexec_stub_add_popen("io.panelassistant.android.helper.VerifyApk", "", 10 << 8);
    else if (strcmp(verify_mode, "silent") == 0)
        sysexec_stub_add_popen("io.panelassistant.android.helper.VerifyApk", "", 0);
    else if (strcmp(verify_mode, "unavailable") == 0)
        sysexec_stub_add_popen("io.panelassistant.android.helper.VerifyApk", "", 20 << 8);
    else
        return 2;
    const char *role = getenv("HAPANELD_TEST_ZIGBEE_ROLE");
    if (role) sysexec_stub_add_popen("mosquitto_sub", role, 0);
    const char *gfx = getenv("HAPANELD_TEST_GFXINFO");
    if (gfx) sysexec_stub_add_popen("dumpsys gfxinfo io.panelassistant.android", gfx, 0);
    const char *wifi = getenv("HAPANELD_TEST_WIFI_STATUS");
    if (wifi) sysexec_stub_add_popen("cmd wifi status", wifi, 0);
    const char *stage_bytes = getenv("HAPANELD_TEST_STREAM_STAGE_ENOSPC_AFTER");
    if (stage_bytes) {
        char *end;
        errno = 0;
        unsigned long bytes = strtoul(stage_bytes, &end, 10);
        if (errno != 0 || end == stage_bytes || *end || bytes == 0 || bytes > 256UL * 1024 * 1024)
            return 2;
        install_stage_remaining = bytes;
        install_stage_fault = 1;
    }
    const char *pm_failure = getenv("HAPANELD_TEST_PM_FIRST_FAILURE");
    if (pm_failure) sysexec_stub_add_popen_times("pm install", pm_failure, 1 << 8, 1);
    static const char *const adb_names[] = { "service.adb.listen_addrs", "service.adb.tcp.port",
        "persist.adb.tcp.port", "service.adb.tls.port", "persist.adb.tls_server.enable" };
    for (unsigned i = 0; i < 5; i++) {
        char key[40], command[100];
        snprintf(key, sizeof key, "HAPANELD_TEST_ADB_PROP_%u", i);
        const char *value = getenv(key);
        if (value) {
            snprintf(command, sizeof command, "getprop %s", adb_names[i]);
            sysexec_stub_add_popen(command, value, 0);
        }
    }
    if (guard_maintenance_init() != 0) return 5;
    input_init();
    gpio_init();
    screen_init();
    led_init();

    signal(SIGPIPE, SIG_IGN);
    signal(SIGTERM, stop_server);
    signal(SIGINT, stop_server);

    listener = socket(AF_UNIX, SOCK_STREAM, 0);
    if (listener < 0) return 3;

    struct sockaddr_un address;
    memset(&address, 0, sizeof address);
    address.sun_family = AF_UNIX;
    snprintf(address.sun_path, sizeof address.sun_path, "%s", argv[1]);
    unlink(address.sun_path);
    socklen_t length = offsetof(struct sockaddr_un, sun_path) + strlen(address.sun_path) + 1;
    if (bind(listener, (struct sockaddr *)&address, length) < 0 || listen(listener, MAX_CONN) < 0) {
        unlink(address.sun_path);
        close(listener);
        return 4;
    }

    puts("READY");
    fflush(stdout);
    while (running) {
        int client = accept(listener, NULL, NULL);
        if (client < 0) {
            if (errno == EINTR) continue;
            break;
        }
        server_serve(client, HELPER_CALLER_SUCCESSOR);
        input_unsubscribe(client);
        gpio_unsubscribe(client);
        close(client);
    }

    unlink(address.sun_path);
    return 0;
}
