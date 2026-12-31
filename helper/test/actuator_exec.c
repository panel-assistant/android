// Exercise ordinary socket callers with production dispatch, deadlines and child supervision.
// Android execve destinations are mapped to real host shell fixtures. Their two-second
// self-completion bounds the broken-base proof even if the caller selects an unbounded primitive.
#define _GNU_SOURCE
#include "test_tmp.h"
#include "guard_maintenance.h"
#include "guard_maintenance_internal.h"
#include "server.h"
#include "sysexec.h"

#include <errno.h>
#include <fcntl.h>
#include <poll.h>
#include <pthread.h>
#include <signal.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/file.h>
#include <sys/mman.h>
#include <sys/socket.h>
#include <sys/stat.h>
#include <sys/time.h>
#include <sys/statvfs.h>
#include <sys/wait.h>
#include <time.h>
#include <unistd.h>

static int failures, checks;
#define CHECK(condition, message) do { checks++; if (!(condition)) { \
    fprintf(stderr, "FAIL: %s\n", message); failures++; } } while (0)

enum fixture { FAST, WEDGE_FIRST, WEDGE_SECOND, SHARED_RELOAD,
    SHARED_BOOTCHIME, SHARED_ACCESSIBILITY, BATTERY_FALLBACK, BATTERY_TIMEOUT,
    SLOW_INSTALL, FAILED_INSTALL, SCRIPTED_INSTALL, INSTALL_NO_SPACE, INSTALL_STALE_STAGE_NO_SPACE,
    INSTALL_SYNC_NO_SPACE,
    INSTALL_EARLY_EOF, INSTALL_INTERRUPTED, INSTALL_WRITE_NO_SPACE, INSTALL_WRITE_IO_ERROR,
    VERIFY_REJECTED, VERIFY_UNAVAILABLE, VERIFY_MISSING_VERDICT, VERIFY_WRONG_VERDICT,
    VERIFY_COMPANION_MISSING_VERDICT, VERIFY_STAGE_SLOW, VERIFY_REQUIRE_ROOTS,
    PLATFORM_TOOL_ROOTS };
enum tool_mask {
    TOOL_DPM = 1u << 0,
    TOOL_MONKEY = 1u << 1,
    TOOL_UIAUTOMATOR = 1u << 2,
    TOOL_SVC = 1u << 3,
    TOOL_INPUT = 1u << 4,
};
static enum fixture mode;
static const char *pm_program;
static char *verifier_java, *verifier_classpath;
static const char *expected_verifier_roots[7];
static int signed_companion;
static unsigned eof_polls;
static size_t install_stage_remaining;
static unsigned long interrupt_until_ms;
static char directory[256];
struct observations {
    unsigned calls, invalid, admin_active, home_tapped, tool_ran_mask;
    char commands[32][384];
};
static struct observations *observed;

int __real_statvfs(const char *path, struct statvfs *space);
int __wrap_statvfs(const char *path, struct statvfs *space) {
    int rc = __real_statvfs(path, space);
    if (rc == 0 && (mode == INSTALL_NO_SPACE ||
        (mode == INSTALL_STALE_STAGE_NO_SPACE &&
         access(HAPANELD_TEST_TMP "/.hapaneld-helper-test/hapaneld-install.apk", F_OK) == 0)))
        space->f_bavail = 0;
    return rc;
}

int __real_fsync(int fd);
int __wrap_fsync(int fd) {
    if (mode == VERIFY_STAGE_SLOW) {
        struct stat output, verifier;
        if (fstat(fd, &output) == 0 &&
            stat(HAPANELD_TEST_TMP "/.hapaneld-helper-test/apk-verifier.jar", &verifier) == 0 &&
            output.st_dev == verifier.st_dev && output.st_ino == verifier.st_ino)
            usleep(1000000);
    }
    if (mode != INSTALL_SYNC_NO_SPACE) return __real_fsync(fd);
    errno = ENOSPC;
    return -1;
}

ssize_t __real_write(int fd, const void *buf, size_t count);
ssize_t __wrap_write(int fd, const void *buf, size_t count) {
    if (mode != INSTALL_WRITE_NO_SPACE && mode != INSTALL_WRITE_IO_ERROR)
        return __real_write(fd, buf, count);
    struct stat output, stage;
    if (fstat(fd, &output) != 0 || !S_ISREG(output.st_mode) ||
        stat(HAPANELD_TEST_TMP "/.hapaneld-helper-test/hapaneld-install.apk", &stage) != 0 ||
        output.st_dev != stage.st_dev || output.st_ino != stage.st_ino)
        return __real_write(fd, buf, count);
    if (!install_stage_remaining) {
        errno = mode == INSTALL_WRITE_NO_SPACE ? ENOSPC : EIO;
        return -1;
    }
    if (count > install_stage_remaining) count = install_stage_remaining;
    ssize_t written = __real_write(fd, buf, count);
    if (written > 0) install_stage_remaining -= (size_t)written;
    return written;
}

static unsigned long now_ms(void) {
    struct timespec now;
    if (clock_gettime(CLOCK_MONOTONIC, &now) != 0) exit(2);
    return (unsigned long)now.tv_sec * 1000UL + (unsigned long)now.tv_nsec / 1000000UL;
}

int __real_poll(struct pollfd *fds, nfds_t count, int timeout);
int __wrap_poll(struct pollfd *fds, nfds_t count, int timeout) {
    // Only the bounded capture uses these small poll intervals in this request fixture.
    if (timeout <= 20 && mode == INSTALL_INTERRUPTED && now_ms() < interrupt_until_ms) {
        const struct timespec brief = { .tv_nsec = 1000000 };
        (void)nanosleep(&brief, NULL);
        errno = EINTR;
        return -1;
    }
    int rc = __real_poll(fds, count, timeout);
    if (timeout <= 20 && mode == INSTALL_EARLY_EOF && observed && observed->calls > 0 &&
        rc > 0 && count == 1 && (fds[0].revents & POLLHUP))
        eof_polls++;
    return rc;
}

static int exact_clean_env(char *const envp[]) {
    static const char *const clean[] = {
        "PATH=/system/bin:/vendor/bin",
        "ANDROID_ROOT=/system",
        "ANDROID_DATA=/data",
        "LANG=C",
        "LC_ALL=C",
        NULL,
    };
    size_t count = 0;
    while (envp[count]) {
        if (count >= 5u) return 0;
        size_t found = 0;
        for (size_t i = 0; i < 5u; i++) found += strcmp(envp[count], clean[i]) == 0;
        if (found != 1u) return 0;
        for (size_t i = 0; i < count; i++) if (!strcmp(envp[count], envp[i])) return 0;
        count++;
    }
    return count == 5u;
}

static int exact_env_with_roots(char *const envp[], const char *extra,
                                const char *const extra_roots[]) {
    static const char *const base[] = {
        "PATH=/system/bin:/vendor/bin",
        "ANDROID_ROOT=/system",
        "ANDROID_DATA=/data",
        "LANG=C",
        "LC_ALL=C",
    };
    const char *want[14];
    size_t total = 0;
    for (size_t i = 0; i < 5u; i++) want[total++] = base[i];
    if (extra) want[total++] = extra;
    if (extra_roots) {
        for (size_t i = 0; extra_roots[i] && total < 14u; i++) want[total++] = extra_roots[i];
    }
    size_t count = 0;
    while (envp[count]) {
        if (count >= total) return 0;
        size_t found = 0;
        for (size_t i = 0; i < total; i++) found += strcmp(envp[count], want[i]) == 0;
        if (found != 1u) return 0;
        for (size_t i = 0; i < count; i++) if (!strcmp(envp[count], envp[i])) return 0;
        count++;
    }
    return count == total;
}

static int exact_verifier_env(char *const envp[], const char *const extra_roots[]) {
    return exact_env_with_roots(envp,
        "CLASSPATH=" HAPANELD_TEST_TMP "/.hapaneld-helper-test/apk-verifier.jar",
        extra_roots);
}

static int app_process_wrapper_path(const char *path) {
    return !strcmp(path, "/system/bin/dpm") || !strcmp(path, "/system/bin/monkey") ||
           !strcmp(path, "/system/bin/uiautomator") || !strcmp(path, "/system/bin/svc") ||
           !strcmp(path, "/system/bin/input");
}

int __real_execve(const char *path, char *const argv[], char *const envp[]);
int __wrap_execve(const char *path, char *const argv[], char *const envp[]) {
    if (!strcmp(path, "/system/bin/app_process") && argv[0] && !strcmp(argv[0], "app_process") &&
        argv[1] && !strcmp(argv[1], "/system/bin") && argv[2] &&
        !strcmp(argv[2], "io.panelassistant.android.helper.VerifyApk") &&
        argv[3] && argv[4] && !argv[5]) {
        // Existing deadline and PackageManager cases select an admitted upload. Signed-fixture
        // cases run the real verifier with the SDK and staged file passed by the dispatcher.
        if (mode == VERIFY_REJECTED) _exit(10);
        if (mode == VERIFY_UNAVAILABLE) _exit(20);
        if (mode == VERIFY_MISSING_VERDICT) _exit(0);
        if (mode == VERIFY_WRONG_VERDICT) {
            static const char bogus[] = "OK\n";
            if (write(STDOUT_FILENO, bogus, sizeof bogus - 1) != (ssize_t)(sizeof bogus - 1)) _exit(20);
            _exit(0);
        }
        if (mode == VERIFY_COMPANION_MISSING_VERDICT) _exit(11);
        if (mode == VERIFY_REQUIRE_ROOTS) {
            // Emulate Android 10+ app_process: without the exact platform runtime roots, exit 0
            // silently with no verdict (measured on Android 11, 2026-12-20).
            if (!exact_verifier_env(envp, expected_verifier_roots)) _exit(0);
            static const char allow[] = "HAPANELD_APK_VERIFIED ALLOW\n";
            if (write(STDOUT_FILENO, allow, sizeof allow - 1) != (ssize_t)(sizeof allow - 1)) _exit(20);
            _exit(0);
        }
        if (!verifier_java) {
            if (!exact_verifier_env(envp, NULL)) _exit(0);
            static const char allow[] = "HAPANELD_APK_VERIFIED ALLOW\n";
            if (write(STDOUT_FILENO, allow, sizeof allow - 1) != (ssize_t)(sizeof allow - 1)) _exit(20);
            _exit(0);
        }
        if (!exact_verifier_env(envp, NULL)) _exit(20);
        char *mapped[] = { "java", "-cp", verifier_classpath, "io.panelassistant.android.helper.VerifyApk",
                           argv[3], argv[4], NULL };
        return __real_execve(verifier_java, mapped, envp);
    }
    static const char *const permitted[] = { "/system/bin/am", "/system/bin/monkey",
        "/system/bin/wm", "/system/bin/settings", "/system/bin/pm", "/system/bin/appops",
        "/system/bin/cmd", "/system/bin/dumpsys", "/system/bin/pidof", "/system/bin/screencap",
        "/system/bin/getprop", "/system/bin/dpm", "/system/bin/uiautomator", "/system/bin/svc",
        "/system/bin/input" };
    int allowed = 0;
    for (unsigned i = 0; i < sizeof permitted / sizeof permitted[0]; i++)
        allowed |= strcmp(path, permitted[i]) == 0;
    int env_ok = 0;
    if (mode == PLATFORM_TOOL_ROOTS && app_process_wrapper_path(path)) {
        const char *extra = !strcmp(path, "/system/bin/uiautomator") ? "EXTERNAL_STORAGE=/sdcard" : NULL;
        env_ok = exact_env_with_roots(envp, extra, expected_verifier_roots);
        // Emulate Android 10+ app_process wrappers: missing/wrong platform runtime roots cause
        // silent exit 0 with no output and no side effect (measured on Android 11 and 14).
        if (!allowed) { observed->invalid++; errno = ENOENT; return -1; }
        unsigned call = __atomic_fetch_add(&observed->calls, 1, __ATOMIC_SEQ_CST);
        if (call >= 32) _exit(126);
        size_t used = 0;
        for (unsigned i = 0; argv[i]; i++) {
            int n = snprintf(observed->commands[call] + used,
                sizeof observed->commands[call] - used, "%s%s", i ? " " : "", argv[i]);
            if (n < 0 || (size_t)n >= sizeof observed->commands[call] - used) _exit(126);
            used += (size_t)n;
        }
        if (!env_ok) _exit(0);
        if (!strcmp(path, "/system/bin/dpm") && argv[1] && !strcmp(argv[1], "set-active-admin") &&
            argv[2] && !strcmp(argv[2], "io.panelassistant.android/io.panelassistant.android.platform.PanelDeviceAdminReceiver") &&
            !argv[3]) {
            __atomic_fetch_or(&observed->tool_ran_mask, TOOL_DPM, __ATOMIC_SEQ_CST);
            __atomic_store_n(&observed->admin_active, 1u, __ATOMIC_SEQ_CST);
            static const char ok_msg[] =
                "Success: Active admin set to component {io.panelassistant.android/io.panelassistant.android.platform.PanelDeviceAdminReceiver}\n";
            if (write(STDOUT_FILENO, ok_msg, sizeof ok_msg - 1) != (ssize_t)(sizeof ok_msg - 1)) _exit(20);
            _exit(0);
        }
        if (!strcmp(path, "/system/bin/monkey")) {
            __atomic_fetch_or(&observed->tool_ran_mask, TOOL_MONKEY, __ATOMIC_SEQ_CST);
            _exit(0);
        }
        if (!strcmp(path, "/system/bin/svc")) {
            __atomic_fetch_or(&observed->tool_ran_mask, TOOL_SVC, __ATOMIC_SEQ_CST);
            _exit(0);
        }
        if (!strcmp(path, "/system/bin/input")) {
            __atomic_fetch_or(&observed->tool_ran_mask, TOOL_INPUT, __ATOMIC_SEQ_CST);
            if (argv[1] && !strcmp(argv[1], "tap"))
                __atomic_store_n(&observed->home_tapped, 1u, __ATOMIC_SEQ_CST);
            _exit(0);
        }
        if (!strcmp(path, "/system/bin/uiautomator") && argv[1] && !strcmp(argv[1], "dump") && argv[2]) {
            __atomic_fetch_or(&observed->tool_ran_mask, TOOL_UIAUTOMATOR, __ATOMIC_SEQ_CST);
            int fd = open(argv[2], O_WRONLY | O_CREAT | O_TRUNC | O_NOFOLLOW, 0600);
            if (fd < 0) _exit(20);
            static const char xml[] =
                "<?xml version='1.0' encoding='UTF-8' standalone='yes' ?>"
                "<hierarchy><node package=\"android\" resource-id=\"android:id/title\" text=\"Panel Assistant\" />"
                "<node package=\"android\" resource-id=\"android:id/button_always\" enabled=\"true\" bounds=\"[100,200][300,400]\" /></hierarchy>\n";
            if (write(fd, xml, sizeof xml - 1) != (ssize_t)(sizeof xml - 1) || close(fd) != 0) _exit(20);
            _exit(0);
        }
        _exit(0);
    }
    if (!allowed || !exact_clean_env(envp)) { observed->invalid++; errno = ENOENT; return -1; }
    unsigned call = __atomic_fetch_add(&observed->calls, 1, __ATOMIC_SEQ_CST);
    if (call >= 32) _exit(126);
    size_t used = 0;
    for (unsigned i = 0; argv[i]; i++) {
        int n = snprintf(observed->commands[call] + used,
            sizeof observed->commands[call] - used, "%s%s", i ? " " : "", argv[i]);
        if (n < 0 || (size_t)n >= sizeof observed->commands[call] - used) _exit(126);
        used += (size_t)n;
    }
    if ((mode == SCRIPTED_INSTALL || mode == INSTALL_EARLY_EOF || mode == INSTALL_INTERRUPTED)
        && !strcmp(path, "/system/bin/pm")) {
        char *mapped[] = { "sh", "-c", (char *)pm_program, NULL };
        return __real_execve("/bin/sh", mapped, envp);
    }
    unsigned delay = mode == SLOW_INSTALL ? 400 :
        mode == SHARED_RELOAD ? 420 :
        mode == SHARED_BOOTCHIME || mode == SHARED_ACCESSIBILITY ? 330 : 0;
    int wedge = (mode == WEDGE_FIRST && call == 0) ||
        (mode == WEDGE_SECOND && call == 1) || mode == BATTERY_TIMEOUT;
    const char *output = "";
    if (!strcmp(path, "/system/bin/wm")) output = "Physical density: 320\\n";
    if (!strcmp(path, "/system/bin/settings") && argv[1] && !strcmp(argv[1], "get"))
        output = "null\\n";
    if (!strcmp(path, "/system/bin/pidof")) output = "123\\n";
    if (!strcmp(path, "/system/bin/dumpsys") && argv[1] && !strcmp(argv[1], "window"))
        output = "mCurrentFocus=Window{ com.example.app/.Main }\\n";
    if (!strcmp(path, "/system/bin/dumpsys") && argv[1] && !strcmp(argv[1], "device_policy")) {
        output = __atomic_load_n(&observed->admin_active, __ATOMIC_SEQ_CST)
            ? "Enabled Device Admins (User 0, provisioningState: 0):\\n  io.panelassistant.android/.platform.PanelDeviceAdminReceiver:\\n"
            : "Enabled Device Admins (User 0, provisioningState: 0):\\n";
    }
    if (!strcmp(path, "/system/bin/getprop") && argv[1]) {
        if (!strcmp(argv[1], "ro.product.model")) output = "TPA10\\n";
        else if (!strcmp(argv[1], "ro.serialno")) output = "TEST123\\n";
        else if (!strcmp(argv[1], "ro.product.cpu.abi")) output = "armeabi-v7a\\n";
        else if (!strcmp(argv[1], "ro.build.version.sdk")) output = "30\\n";
        else if (!strcmp(argv[1], "ro.secure")) output = "1\\n";
        else if (!strcmp(argv[1], "ro.debuggable")) output = "0\\n";
    }
    if (!strcmp(path, "/system/bin/am") && argv[1] && !strcmp(argv[1], "broadcast")) {
        for (unsigned i = 2; argv[i]; i++) {
            if (!strcmp(argv[i], "dashboard_home_policy"))
                output = "Broadcast completed: result=1, data=\"panel-assistant-home-builtin\"\\n";
            else if (!strcmp(argv[i], "setup_eligibility"))
                output = "Broadcast completed: result=1, data=\"panel-assistant-setup-eligible\"\\n";
        }
    }
    if (!strcmp(path, "/system/bin/cmd") && argv[1] && !strcmp(argv[1], "package") && argv[2]) {
        if (!strcmp(argv[2], "resolve-activity")) {
            output = (mode == PLATFORM_TOOL_ROOTS && !__atomic_load_n(&observed->home_tapped, __ATOMIC_SEQ_CST))
                ? "android/com.android.internal.app.ResolverActivity\\n"
                : "io.panelassistant.android/.DashboardActivity\\n";
        } else if (!strcmp(argv[2], "query-activities")) {
            output = "  io.panelassistant.android/.DashboardActivity\\n";
        }
    }
    if (!strcmp(path, "/system/bin/screencap"))
        output = "PNG-DATA";
    if (!strcmp(path, "/system/bin/pm") && argv[1] && !strcmp(argv[1], "path"))
        output = "pkg\\n";
    char script[1024];
    if (wedge) {
        snprintf(script, sizeof script,
            "printf '%s'; /bin/sleep 2 & descendant=$!; "
            "printf '%%s %%s\\n' \"$$\" \"$descendant\" > '%s/child-%u'; wait",
            output, directory, call);
    } else {
        snprintf(script, sizeof script, "/bin/sleep %u.%03u; printf '%s'; exit %d",
            delay / 1000, delay % 1000, output,
            mode == FAILED_INSTALL ? 7 : mode == BATTERY_FALLBACK && call == 0 ? 1 : 0);
    }
    char *mapped[] = { "sh", "-c", script, NULL };
    return __real_execve("/bin/sh", mapped, envp);
}

static void *serve(void *arg) {
    int fd = *(int *)arg;
    server_serve(fd, HELPER_CALLER_SUCCESSOR);
    close(fd);
    conn_release();
    return NULL;
}

static int start_request(int *server_fd, pthread_t *worker) {
    int pair[2];
    if (socketpair(AF_UNIX, SOCK_STREAM, 0, pair) != 0 || !conn_admit()) exit(2);
    *server_fd = pair[0];
    if (pthread_create(worker, NULL, serve, server_fd) != 0) exit(2);
    return pair[1];
}

static int send_bytes(int fd, const char *text, size_t remaining) {
    while (remaining) {
        ssize_t n = write(fd, text, remaining);
        if (n < 0 && errno == EINTR) continue;
        if (n <= 0) return -1;
        text += n;
        remaining -= (size_t)n;
    }
    return 0;
}

static void send_all(int fd, const char *text) {
    if (send_bytes(fd, text, strlen(text)) != 0) exit(2);
}

static int receive_to_eof(int fd, char *output, size_t capacity, int timeout_ms) {
    size_t used = 0;
    while (used + 1 < capacity) {
        struct pollfd event = { .fd = fd, .events = POLLIN | POLLHUP };
        int ready;
        do { ready = poll(&event, 1, timeout_ms); } while (ready < 0 && errno == EINTR);
        if (ready <= 0) break;
        ssize_t n = read(fd, output + used, capacity - used - 1);
        if (n < 0 && errno == EINTR) continue;
        if (n <= 0) {
            output[used] = '\0';
            return n == 0;
        }
        used += (size_t)n;
    }
    output[used] = '\0';
    return 0;
}

static void receive(int fd, char *output, size_t capacity) {
    if (!receive_to_eof(fd, output, capacity, 15000)) {
        fputs("FAIL: fixture did not complete within its watchdog\n", stderr);
        exit(1);
    }
}

static int process_inactive(pid_t pid) {
    char path[64], line[512];
    snprintf(path, sizeof path, "/proc/%ld/stat", (long)pid);
    FILE *stream = fopen(path, "r");
    if (!stream) return errno == ENOENT;
    int inactive = 0;
    if (fgets(line, sizeof line, stream)) {
        char *end = strrchr(line, ')');
        inactive = end && (end[2] == 'Z' || end[2] == 'X');
    }
    fclose(stream);
    return inactive;
}

static void check_cleanup(void) {
    unsigned announced = 0;
    for (unsigned call = 0; call < observed->calls && call < 32; call++) {
        char path[320];
        snprintf(path, sizeof path, "%s/child-%u", directory, call);
        FILE *stream = fopen(path, "r");
        if (!stream) continue;
        announced++;
        long leader = -1, descendant = -1;
        int parsed = fscanf(stream, "%ld %ld", &leader, &descendant);
        fclose(stream);
        int stopped = 0;
        for (unsigned i = 0; parsed == 2 && i < 25; i++) {
            if (process_inactive((pid_t)leader) && process_inactive((pid_t)descendant)) {
                stopped = 1; break;
            }
            usleep(20000);
        }
        CHECK(parsed == 2 && leader > 1 && descendant > 1 && stopped,
            "timed-out wrapper and its announced descendant both stop acting");
        // A failed kill assertion still lets this fixture's two-second fallback finish before
        // teardown. This later observation cannot turn the failed deadline assertion green.
        for (unsigned i = 0; parsed == 2 && !stopped && i < 150; i++) {
            if (process_inactive((pid_t)descendant)) break;
            usleep(20000);
        }
        unlink(path);
    }
    unsigned expected = mode == BATTERY_TIMEOUT ? observed->calls :
        mode == WEDGE_FIRST || mode == WEDGE_SECOND ? 1 : 0;
    CHECK(announced == expected,
        "every wedged wrapper announces a real descendant before its deadline");
    // WNOWAIT observes production reaping without consuming the zombie we are trying to detect.
    siginfo_t info;
    int reaped = 0;
    for (unsigned i = 0; i < 150; i++) {
        memset(&info, 0, sizeof info);
        if (waitid(P_ALL, 0, &info, WEXITED | WNOHANG | WNOWAIT) < 0 && errno == ECHILD) {
            reaped = 1; break;
        }
        usleep(20000);
    }
    CHECK(reaped, "actuator caller reaps its real child without a test-side wait sweep");
    CHECK(observed->invalid == 0, "caller executes only expected Android framework destinations");
}

static unsigned long request(const char *command, char *out, size_t capacity) {
    int server_fd;
    pthread_t worker;
    int client = start_request(&server_fd, &worker);
    unsigned long began = now_ms();
    send_all(client, command);
    shutdown(client, SHUT_WR);
    receive(client, out, capacity);
    close(client);
    pthread_join(worker, NULL);
    CHECK(conn_active() == MAX_CONN - 1, "completed actuator returns its reserved connection slot");
    return now_ms() - began;
}

static void reset(enum fixture next) {
    mode = next;
    eof_polls = 0;
    install_stage_remaining = 4096;
    interrupt_until_ms = next == INSTALL_INTERRUPTED ? now_ms() + 2200 : 0;
    memset(observed, 0, sizeof *observed);
}

static void control(const char *command, const char *expected, unsigned calls) {
    char out[128];
    reset(FAST);
    request(command, out, sizeof out);
    CHECK(!strcmp(out, expected) && observed->calls == calls,
        "healthy retry after timeout executes the actuator and answers the following PING");
    check_cleanup();
}

static void timed_case(enum fixture next, const char *command, const char *expected,
    unsigned calls, const char *label) {
    char out[128];
    reset(next);
    unsigned long elapsed = request(command, out, sizeof out);
    CHECK(!strcmp(out, expected) && observed->calls == calls, label);
    CHECK(elapsed >= 150 && elapsed < 1200,
        "framework caller and following PING finish inside one bounded operation window");
    check_cleanup();
}

static void read_install_admission(int client, char ready[32]) {
    size_t used = 0;
    while (used + 1 < 32) {
        struct pollfd event = { .fd = client, .events = POLLIN | POLLHUP };
        if (poll(&event, 1, 15000) <= 0) {
            fputs("FAIL: stream install upload admission exceeded its watchdog\n", stderr);
            exit(1);
        }
        ssize_t n = read(client, ready + used, 1);
        if (n <= 0) exit(2);
        used += (size_t)n;
        if (ready[used - 1] == '\n') break;
    }
    ready[used] = '\0';
}

static unsigned long install_payload(enum fixture next, const char *command, const char *payload, size_t size,
                                     const char *expected, unsigned calls, const char *label) {
    reset(next);
    int server_fd;
    pthread_t worker;
    int client = start_request(&server_fd, &worker);
    send_all(client, command);
    char ready[32];
    read_install_admission(client, ready);
    unsigned long began = now_ms();
    char out[128];
    if (strcmp(ready, "READY\n")) {
        snprintf(out, sizeof out, "%s", ready);
        CHECK(!payload, "stream install reaches the real upload gate");
    } else {
        CHECK(payload, "stream install blocks before accepting payload");
        if (payload && send_bytes(client, payload, size) != 0) exit(2);
        shutdown(client, SHUT_WR);
        receive(client, out, sizeof out);
    }
    close(client);
    pthread_join(worker, NULL);
    if (verifier_java && (strcmp(out, expected) || observed->calls != calls))
        fprintf(stderr, "signed upload got '%s' with %u pm calls; expected '%s' with %u\n",
                out, observed->calls, expected, calls);
    CHECK(!strcmp(out, expected) && observed->calls == calls, label);
    if (calls == 1) {
        const char *argv_start = signed_companion && strncmp(command, "INSTALLSTREAMUPGRADE", 20)
            ? "pm install -r -d " HAPANELD_TEST_TMP "/.hapaneld-helper-test/hapaneld-install.apk"
            : "pm install -r " HAPANELD_TEST_TMP "/.hapaneld-helper-test/hapaneld-install.apk";
        CHECK(!strcmp(observed->commands[0], argv_start),
            "stream install invokes PackageManager once with the selected upgrade policy");
    }
    CHECK(conn_active() == MAX_CONN - 1, "stream install returns its reserved connection slot");
    CHECK(access(HAPANELD_TEST_TMP "/.hapaneld-helper-test/hapaneld-install.apk", F_OK) != 0 && errno == ENOENT,
        "stream install removes its staged APK after success or timeout");
    CHECK(access(HAPANELD_TEST_TMP "/.hapaneld-helper-test/apk-verifier.jar", F_OK) != 0 && errno == ENOENT,
        "stream install removes its staged verifier after completion");
    check_cleanup();
    return now_ms() - began;
}

static unsigned long install_request(enum fixture next, const char *command, const char *payload,
                                     const char *expected, unsigned calls, const char *label) {
    return install_payload(next, command, payload, payload ? strlen(payload) : 0, expected, calls, label);
}

static unsigned long install(enum fixture next, const char *expected) {
    return install_request(next, "INSTALLSTREAM 4\n", "APK!", expected, 1,
        "stream install reports only its adjudicated result after invoking PackageManager once");
}

static void failed_install_upload(enum fixture next, const char *command, int finish_upload,
                                  const char *expected, const char *label) {
    static const char filler[65536];
    reset(next);
    int server_fd;
    pthread_t worker;
    int client = start_request(&server_fd, &worker);
    struct timeval send_timeout = { .tv_sec = 2 };
    int send_buffer = 4096;
    if (setsockopt(client, SOL_SOCKET, SO_SNDTIMEO, &send_timeout, sizeof send_timeout) != 0 ||
        setsockopt(client, SOL_SOCKET, SO_SNDBUF, &send_buffer, sizeof send_buffer) != 0) exit(2);
    send_all(client, command);
    char ready[32], out[128];
    read_install_admission(client, ready);
    CHECK(!strcmp(ready, "READY\n"), "staging write failure fixture enters the real upload gate");
    unsigned long began = now_ms();
    CHECK(send_bytes(client, filler, 8192) == 0, "upload sends bytes through the forced stage failure");
    if (finish_upload) {
        struct pollfd event = { .fd = client, .events = POLLIN };
        CHECK(poll(&event, 1, 50) == 0, "failed install drains the complete upload before replying");
        size_t remaining = 2 * 1024 * 1024 - 8192;
        while (remaining) {
            size_t count = remaining < sizeof filler ? remaining : sizeof filler;
            if (send_bytes(client, filler, count) != 0) break;
            remaining -= count;
        }
        CHECK(!remaining, "client can finish writing the whole upload after a staging error");
        shutdown(client, SHUT_WR);
    } else {
        // Make progress during the drain, then leave the write half open. This must
        // not renew the original deadline.
        usleep(700000);
        CHECK(send_bytes(client, filler, 1) == 0, "client can make progress during the bounded drain");
    }
    int eof = receive_to_eof(client, out, sizeof out, 1200);
    unsigned long elapsed = now_ms() - began;
    close(client);
    pthread_join(worker, NULL);
    CHECK(!strcmp(out, expected) && observed->calls == 0, label);
    CHECK(eof, "failed install sends only its terminal reply and closes");
    if (!finish_upload) {
        CHECK(elapsed >= 900 && elapsed < 1500,
            "failed install enforces its drain deadline while the client write side stays open");
    }
    CHECK(conn_active() == MAX_CONN - 1, "failed install returns its connection slot");
    CHECK(access(HAPANELD_TEST_TMP "/.hapaneld-helper-test/hapaneld-install.apk", F_OK) != 0 && errno == ENOENT,
        "failed mid-upload install removes the staged APK");
}

static void rejected_install_closes(const char *request, size_t size, const char *label) {
    reset(FAST);
    int server_fd;
    pthread_t worker;
    int client = start_request(&server_fd, &worker);
    if (send_bytes(client, request, size) != 0) exit(2);
    char out[128];
    int eof = receive_to_eof(client, out, sizeof out, 250);
    close(client);
    pthread_join(worker, NULL);
    CHECK(eof && !strcmp(out, "STREAMERR\n") && observed->calls == 0, label);
}

static void reasoned_install_replies(void) {
    static const struct { const char *program, *expected, *label; } cases[] = {
        { "printf 'Failure [INSTALL_FAILED_INSUFFICIENT_STORAGE: details]\n' >&2; exit 1",
          "FAIL NO_SPACE\n", "reasoned install reports PackageManager storage failure on stderr" },
        { "printf 'Error: android.os.ParcelableException: java.io.IOException: Not enough space on existing volume null for io.panelassistant.android upgrade\n' >&2; exit 1",
          "FAIL NO_SPACE\n", "reasoned install recognizes the Android 8.1 existing-volume exception" },
        { "printf '\nException occurred while executing:\njava.io.IOException: Requested internal only, but not enough space\n\tat com.android.server.pm.PackageInstallerService.createSession\n' >&2; exit 255",
          "FAIL NO_SPACE\n", "reasoned install recognizes the package shell storage stack trace" },
        { "printf \"\nException occurred while executing 'install':\nandroid.os.ParcelableException: java.io.IOException: Requested internal only, but not enough space\n\tat com.android.server.pm.PackageInstallerService.createSession\n\" >&2; exit 255",
          "FAIL NO_SPACE\n", "reasoned install recognizes the Android 11 quoted install storage exception" },
        { "printf 'Error: failed to write; Failed to allocate 96481234 because only 1204389 allocatable\n' >&2; exit 1",
          "FAIL NO_SPACE\n", "reasoned install identifies the Android package session write allocation failure" },
        { "printf 'Error: failed to write; Failed to allocate 96481234 because only 1204389 allocatable after retry\n' >&2; exit 1",
          "FAIL PM_FAILED\n", "reasoned install rejects extra text in the storage allocation diagnostic" },
        { "printf 'Error: failed to write; Failed to allocate unknown because only 1204389 allocatable\n' >&2; exit 1",
          "FAIL PM_FAILED\n", "reasoned install rejects nonnumeric storage allocation details" },
        { "printf \"\nException occurred while executing 'uninstall':\njava.io.IOException: Requested internal only, but not enough space\n\" >&2; exit 255",
          "", "reasoned install cannot adjudicate using an exception from another package command" },
        { "printf 'cmd: Failure calling service package: Failed transaction (2147483646)\n' >&2; exit 254",
          "", "reasoned install closes on an Android 11 Binder transaction error without a package result" },
        { "printf 'cmd: Failure calling service package: Broken pipe (32)\n' >&2; exit 224",
          "", "reasoned install closes on other Binder transport errors without a package result" },
        { "exit 127",
          "", "reasoned install closes when the wrapper exits without a package result" },
        { "printf 'android.os.DeadObjectException\n' >&2; exit 1",
          "", "reasoned install closes on an unwrapped Binder exception without a package result" },
        { "printf 'Error: java.io.IOException: No special requests, but no room on allowed volumes.  allow3rdPartyOnInternal? true\n' >&2; exit 1",
          "FAIL NO_SPACE\n", "reasoned install recognizes storage allocation failure for automatic volume selection" },
        { "printf 'Failure [INSTALL_FAILED_UPDATE_INCOMPATIBLE: private package details]\n'; exit 1",
          "FAIL SIGNATURE_MISMATCH\n", "reasoned install emits only the signer code for a proven signer conflict" },
        { "printf 'Failure [INSTALL_FAILED_SHARED_USER_INCOMPATIBLE]\n'; exit 1",
          "FAIL SIGNATURE_MISMATCH\n", "reasoned install emits the signer code for a conflicting shared-user signature" },
        { "printf 'Failure [INSTALL_FAILED_VERSION_DOWNGRADE]\n'; exit 1",
          "FAIL VERSION_DOWNGRADE\n", "reasoned upgrade retains PackageManager downgrade evidence" },
        { "printf 'Failure [INSTALL_FAILED_INVALID_APK]\n'; exit 1",
          "FAIL INVALID_APK\n", "reasoned install reports an explicitly invalid APK" },
        { "printf 'Failure [INSTALL_PARSE_FAILED_NO_CERTIFICATES]\n'; exit 1",
          "FAIL INVALID_APK\n", "reasoned install reports an unsigned APK as invalid" },
        { "printf 'Vendor text about INSTALL_FAILED_UPDATE_INCOMPATIBLE\n'; exit 1",
          "", "reasoned install requires the PackageManager failure record before classifying a code" },
        { "printf 'Failure [INSTALL_FAILED_UPDATE_INCOMPATIBLE_SUFFIX]\n'; exit 1",
          "FAIL PM_FAILED\n", "reasoned install rejects a code with a near-miss suffix" },
        { "printf 'Failure [INSTALL_FAILED_UPDATE_INCOMPATIBLE] appended]\n'; exit 1",
          "FAIL PM_FAILED\n", "reasoned install rejects a code outside the final record delimiter" },
        { "printf 'Failure [INSTALL_FAILED_UPDATE_INCOMPATIBLE]\n\\000line\n'; exit 1",
          "", "reasoned install rejects embedded NUL instead of accepting a known prefix" },
        { "printf 'Error: java.io.IOException: Requested internal only, but not enough space so ask vendor\n'; exit 1",
          "", "reasoned install rejects a near-match for the Android 8.1 storage exception" },
        { "printf 'Failure [INSTALL_FAILED_INTERNAL_ERROR]\n'; exit 1",
          "FAIL PM_FAILED\n", "reasoned install returns only a retryable code for an opaque PackageManager failure" },
        { "printf 'Failure [INSTALL_FAILED_UPDATE_INCOMPATIBLE: %04049d]\n' 0; printf 'extra output\n'; exit 1",
          "", "reasoned install rejects an overflowed PackageManager capture containing a known prefix" },
        { "/bin/dd if=/dev/zero bs=4096 count=64 2>/dev/null; exit 0",
          "OK\n", "reasoned install drains oversized output and preserves the successful child result" },
        { "printf 'Failure [INSTALL_FAILED_UPDATE_INCOMPATIBLE]\n'; kill -TERM $$",
          "", "reasoned install shuts down on a lost wrapper even after a complete-looking rejection" },
    };
    for (size_t i = 0; i < sizeof cases / sizeof cases[0]; i++) {
        pm_program = cases[i].program;
        install_request(SCRIPTED_INSTALL, "INSTALLSTREAMUPGRADE2 4\n", "APK!",
            cases[i].expected, 1, cases[i].label);
    }
    pm_program = "printf 'cmd: Failure calling service package: Failed transaction (2147483646)\n' >&2; exit 254";
    install(SCRIPTED_INSTALL, "ERR\n");
    pm_program = "exec 1>&- 2>&-; /bin/sleep 0.2; exit 0";
    install_request(INSTALL_EARLY_EOF, "INSTALLSTREAM2 4\n", "APK!", "OK\n", 1,
        "reasoned install waits for successful PackageManager exit after its output closes");
    CHECK(eof_polls <= 1, "reasoned install waits for child status without polling an already-closed output");
    pm_program = "/bin/sleep 2; exit 0";
    unsigned long interrupted = install_request(INSTALL_INTERRUPTED, "INSTALLSTREAM2 4\n", "APK!", "", 1,
        "reasoned install deadline closes under repeatedly interrupted pipe waits");
    CHECK(interrupted < 1700, "reasoned install recomputes its deadline after interrupted pipe waits");
    install_request(WEDGE_FIRST, "INSTALLSTREAM2 4\n", "APK!", "", 1,
        "reasoned install deadline closes without a false PackageManager result");
    install_request(INSTALL_NO_SPACE, "INSTALLSTREAM2 4\n", NULL, "FAIL NO_SPACE\n", 0,
        "reasoned install identifies insufficient staging headroom before upload");
    {
        /* Funnel 1b: a leftover hapaneld-install.apk must be unlinked before statvfs headroom check. */
        (void)mkdir(HAPANELD_TEST_TMP "/.hapaneld-helper-test", 0700);
        int sfd = open(HAPANELD_TEST_TMP "/.hapaneld-helper-test/hapaneld-install.apk",
            O_WRONLY | O_CREAT | O_TRUNC | O_NOFOLLOW | O_CLOEXEC, 0644);
        CHECK(sfd >= 0 && write(sfd, "stale", 5) == 5 && close(sfd) == 0,
            "preplant stale install stage APK before free-space check");
        install_request(INSTALL_STALE_STAGE_NO_SPACE, "INSTALLSTREAM2 4\n", "APK!", "OK\n", 1,
            "install unlinks previous hapaneld-install.apk before statvfs free-space check");
    }
    install_request(INSTALL_SYNC_NO_SPACE, "INSTALLSTREAM2 4\n", "APK!", "FAIL NO_SPACE\n", 0,
        "reasoned install identifies staging sync ENOSPC before invoking PackageManager");
    install_request(FAST, "INSTALLSTREAM2 4\n", "APK", "FAIL UPLOAD_FAILED\n", 0,
        "reasoned install identifies an incomplete upload without invoking PackageManager");
    failed_install_upload(INSTALL_WRITE_NO_SPACE, "INSTALLSTREAM2 2097152\n", 1,
        "FAIL NO_SPACE\n", "reasoned install preserves mid-upload ENOSPC");
    failed_install_upload(INSTALL_WRITE_IO_ERROR, "INSTALLSTREAMUPGRADE2 2097152\n", 1,
        "FAIL STAGING_FAILED\n", "reasoned install preserves other mid-upload staging failures");
    failed_install_upload(INSTALL_WRITE_NO_SPACE, "INSTALLSTREAM 2097152\n", 1,
        "ERR\n", "legacy install keeps its generic mid-upload failure");
    failed_install_upload(INSTALL_WRITE_NO_SPACE, "INSTALLSTREAM2 2097152\n", 0,
        "FAIL NO_SPACE\n", "staging failure keeps its typed result when draining times out");
    static const char empty_size[] = "INSTALLSTREAM2 0\n";
    rejected_install_closes(empty_size, sizeof empty_size - 1,
        "rejected install declaration also terminates its dedicated connection");
    static const char prefetched[] = "INSTALLSTREAM2 4\n\0\0\0\0";
    rejected_install_closes(prefetched, sizeof prefetched - 1,
        "install refuses prefetched binary data and closes before announcing READY");
}

// The signed APK is on stdin. The caller supplies the host JVM and compiled test-pinned verifier.
static void signed_install(char **args) {
    verifier_java = args[1];
    verifier_classpath = args[2];
    signed_companion = args[5] != NULL;
    struct stat file;
    if (fstat(STDIN_FILENO, &file) != 0 || !S_ISREG(file.st_mode) || file.st_size <= 0) exit(2);
    size_t size = (size_t)file.st_size;
    char *payload = mmap(NULL, size, PROT_READ, MAP_PRIVATE, STDIN_FILENO, 0);
    if (payload == MAP_FAILED) exit(2);
    char command[80];
    snprintf(command, sizeof command, "%s %zu\n", args[3], size);
    unsigned pm_calls = !strcmp(args[4], "OK\n") ? 1 : 0;
    install_payload(FAST, command, payload, size, args[4], pm_calls,
        "signed APK dispatcher returns the expected verdict and PackageManager call count");
    munmap(payload, size);
}

static void write_fixture_bytes(const char *path, const void *bytes, size_t len, mode_t perm) {
    unlink(path);
    int fd = open(path, O_WRONLY | O_CREAT | O_EXCL | O_NOFOLLOW, perm);
    if (fd < 0) exit(2);
    const unsigned char *p = bytes;
    while (len) {
        ssize_t n = write(fd, p, len);
        if (n < 0 && errno == EINTR) continue;
        if (n <= 0) exit(2);
        p += (size_t)n;
        len -= (size_t)n;
    }
    if (fchmod(fd, perm) != 0 || close(fd) != 0) exit(2);
}

static void write_fixture_text(const char *path, const char *text, mode_t perm) {
    write_fixture_bytes(path, text, strlen(text), perm);
}

static void clear_platform_root_fixtures(void) {
    unlink(HAPANELD_INIT_ENVIRON_RC);
    unlink(HAPANELD_INIT_ENVIRON_RC_FALLBACK);
    unlink(HAPANELD_DERIVED_CLASSPATH_RC);
    unlink(HAPANELD_TEST_TMP "/.hapaneld-derived-symlink-target");
    rmdir(HAPANELD_TEST_TMP "/derived");
    memset(expected_verifier_roots, 0, sizeof expected_verifier_roots);
}

static void verifier_platform_roots_cases(void) {
    static const char android11_rc[] =
        "# set up the global environment\r\n"
        "on early-init\r\n"
        "    export ANDROID_BOOTLOGO 1\r\n"
        "    export ANDROID_ROOT /system\r\n"
        "    export ANDROID_DATA /data\r\n"
        "    export EXTERNAL_STORAGE /sdcard\r\n"
        "    export LD_PRELOAD /tmp/evil.so\r\n"
        "    export ANDROID_ART_ROOT /apex/com.android.art\r\n"
        "    export ANDROID_I18N_ROOT /apex/com.android.i18n\r\n"
        "    export ANDROID_TZDATA_ROOT \"/apex/com.android.tzdata\" # platform tzdata\r\n"
        "    export DEX2OATBOOTCLASSPATH /apex/com.android.art/javalib/core-oj.jar\r\n"
        "    export BOOTCLASSPATH /apex/com.android.art/javalib/core-oj.jar:/system/framework/framework.jar\r\n";

    // Poison the helper's own environment to prove verifier roots come strictly from platform files.
    if (setenv("BOOTCLASSPATH", "/caller/poison.jar", 1) != 0 ||
        setenv("DEX2OATBOOTCLASSPATH", "/caller/poison-dex2oat.jar", 1) != 0 ||
        setenv("ANDROID_ART_ROOT", "/caller/poison-art", 1) != 0 ||
        setenv("ANDROID_I18N_ROOT", "/caller/poison-i18n", 1) != 0 ||
        setenv("ANDROID_TZDATA_ROOT", "/caller/poison-tzdata", 1) != 0 ||
        setenv("ANDROID_RUNTIME_ROOT", "/caller/poison-runtime", 1) != 0 ||
        setenv("EXTERNAL_STORAGE", "/caller/poison-sdcard", 1) != 0 ||
        setenv("LD_PRELOAD", "/caller/evil.so", 1) != 0 ||
        setenv("HAPANELD_CALLER_POISON", "1", 1) != 0) exit(2);

    // 1. Android 11 missing roots: silent app_process exit fails closed without invoking pm.
    clear_platform_root_fixtures();
    expected_verifier_roots[0] = "BOOTCLASSPATH=/apex/com.android.art/javalib/core-oj.jar:/system/framework/framework.jar";
    expected_verifier_roots[1] = "DEX2OATBOOTCLASSPATH=/apex/com.android.art/javalib/core-oj.jar";
    expected_verifier_roots[2] = "ANDROID_ART_ROOT=/apex/com.android.art";
    expected_verifier_roots[3] = "ANDROID_I18N_ROOT=/apex/com.android.i18n";
    expected_verifier_roots[4] = "ANDROID_TZDATA_ROOT=/apex/com.android.tzdata";
    install_request(VERIFY_REQUIRE_ROOTS, "INSTALLSTREAM2 4\n", "APK!", "FAIL VERIFY_UNAVAILABLE\n", 0,
        "Android 11 verifier fails closed when platform runtime roots are absent despite poisoned caller env");

    // Partial roots (missing ANDROID_TZDATA_ROOT) still fail closed.
    write_fixture_text(HAPANELD_INIT_ENVIRON_RC,
        "on early-init\n"
        "    export BOOTCLASSPATH /apex/com.android.art/javalib/core-oj.jar:/system/framework/framework.jar\n"
        "    export DEX2OATBOOTCLASSPATH /apex/com.android.art/javalib/core-oj.jar\n"
        "    export ANDROID_ART_ROOT /apex/com.android.art\n"
        "    export ANDROID_I18N_ROOT /apex/com.android.i18n\n", 0644);
    install_request(VERIFY_REQUIRE_ROOTS, "INSTALLSTREAM2 4\n", "APK!", "FAIL VERIFY_UNAVAILABLE\n", 0,
        "Android 11 verifier fails closed when ANDROID_TZDATA_ROOT is missing");

    // 2. Android 11 full platform roots from /init.environ.rc succeed and keep pm on clean_env.
    write_fixture_text(HAPANELD_INIT_ENVIRON_RC, android11_rc, 0644);
    install_request(VERIFY_REQUIRE_ROOTS, "INSTALLSTREAM2 4\n", "APK!", "OK\n", 1,
        "Android 11 verifier receives all four platform runtime roots from /init.environ.rc and ignores caller env");
    install_request(VERIFY_REQUIRE_ROOTS, "INSTALLSTREAM 4\n", "APK!", "OK\n", 1,
        "legacy INSTALLSTREAM verifier also receives Android 11 platform runtime roots");
    CHECK(!strcmp(getenv("BOOTCLASSPATH"), "/caller/poison.jar") &&
          !strcmp(getenv("ANDROID_ART_ROOT"), "/caller/poison-art"),
        "verifier root loading never mutates the helper process environment");

    // 2b. PA_ADMIN and every other app_process-based tool receive the same validated platform roots
    // while getprop/dumpsys/cmd/am/wm stay on minimal clean_env.
    {
        char out[1024];
        reset(PLATFORM_TOOL_ROOTS);
        request("PA_ADMIN\n", out, sizeof out);
        CHECK(strstr(out, "admin=active\n") != NULL &&
              strstr(out, "dpm_status=0\n") != NULL &&
              strstr(out, "dpm_output=Success: Active admin set to component {io.panelassistant.android/io.panelassistant.android.platform.PanelDeviceAdminReceiver}") != NULL &&
              strstr(out, "readback_status=0\n") != NULL &&
              (observed->tool_ran_mask & TOOL_DPM) != 0,
            "PA_ADMIN runs dpm with validated Android 11 platform runtime roots and confirms active admin");
        check_cleanup();

        // RELOAD: am stays on clean_env while monkey receives platform runtime roots.
        reset(PLATFORM_TOOL_ROOTS);
        request("RELOAD com.example.app\nPING\n", out, sizeof out);
        CHECK(!strcmp(out, "OK\nOK\n") && observed->calls == 2 &&
              (observed->tool_ran_mask & TOOL_MONKEY) != 0,
            "RELOAD runs monkey with validated platform runtime roots while am keeps clean_env");
        check_cleanup();

        // Guard launch path (sysexec_start_argv for /system/bin/monkey) receives platform roots.
        reset(PLATFORM_TOOL_ROOTS);
        pid_t mpid = -1;
        const char *const launch[] = { "monkey", "-p", "io.panelassistant.android", "-c",
            "android.intent.category.LAUNCHER", "1", NULL };
        int mstarted = sysexec_start_argv("/system/bin/monkey", launch, 1, &mpid);
        int mstatus = -1;
        for (int i = 0; mstarted == 0 && i < 200; i++) {
            int st = sysexec_poll_argv(mpid, &mstatus);
            if (st == 1) break;
            if (st < 0) break;
            sysexec_sleep_ms(10);
        }
        CHECK(mstarted == 0 && mstatus == 0 && (observed->tool_ran_mask & TOOL_MONKEY) != 0,
            "sysexec_start_argv runs monkey with validated platform runtime roots");
        check_cleanup();

        // KEYEVENT SLEEP: input receives platform runtime roots.
        reset(PLATFORM_TOOL_ROOTS);
        request("KEYEVENT SLEEP\nPING\n", out, sizeof out);
        CHECK(!strcmp(out, "OK\nOK\n") && observed->calls == 1 &&
              (observed->tool_ran_mask & TOOL_INPUT) != 0,
            "KEYEVENT runs input with validated platform runtime roots");
        check_cleanup();

        // REBOOT svc mechanism: svc receives platform runtime roots.
        reset(PLATFORM_TOOL_ROOTS);
        const char *const svc_argv[] = { "svc", "power", "reboot", NULL };
        int svc_rc = sysexec_run_argv_deadline("/system/bin/svc", svc_argv, 1, 1000, NULL);
        CHECK(svc_rc == 0 && observed->calls == 1 && (observed->tool_ran_mask & TOOL_SVC) != 0,
            "REBOOT svc mechanism runs with validated platform runtime roots");
        check_cleanup();

        // PA_HOME chooser: uiautomator receives platform runtime roots + EXTERNAL_STORAGE=/sdcard,
        // input receives platform runtime roots without EXTERNAL_STORAGE, and am/cmd/getprop keep clean_env.
        reset(PLATFORM_TOOL_ROOTS);
        request("PA_HOME 1 repair\n", out, sizeof out);
        CHECK(strstr(out, "chooser=tapped\n") != NULL &&
              strstr(out, "home=io.panelassistant.android/.DashboardActivity\n") != NULL &&
              (observed->tool_ran_mask & (TOOL_UIAUTOMATOR | TOOL_INPUT)) == (TOOL_UIAUTOMATOR | TOOL_INPUT),
            "PA_HOME chooser runs uiautomator with platform roots plus EXTERNAL_STORAGE and input with platform roots");
        check_cleanup();
        unlink("/tmp/.hapaneld-pa-test-chooser/chooser.xml");
        rmdir("/tmp/.hapaneld-pa-test-chooser");
    }

    // Ordinary actuators still run under minimal clean_env even while init.environ.rc is present.
    control("DENSITY\nPING\n", "PHYS=320 OVER=-\nOK\n", 1);

    // 3. Fallback /system/etc/init/hw/init.environ.rc when primary /init.environ.rc is ENOENT.
    clear_platform_root_fixtures();
    expected_verifier_roots[0] = "BOOTCLASSPATH=/apex/com.android.art/javalib/core-oj.jar:/system/framework/framework.jar";
    expected_verifier_roots[1] = "DEX2OATBOOTCLASSPATH=/apex/com.android.art/javalib/core-oj.jar";
    expected_verifier_roots[2] = "ANDROID_ART_ROOT=/apex/com.android.art";
    expected_verifier_roots[3] = "ANDROID_I18N_ROOT=/apex/com.android.i18n";
    expected_verifier_roots[4] = "ANDROID_TZDATA_ROOT=/apex/com.android.tzdata";
    write_fixture_text(HAPANELD_INIT_ENVIRON_RC_FALLBACK, android11_rc, 0644);
    install_request(VERIFY_REQUIRE_ROOTS, "INSTALLSTREAM2 4\n", "APK!", "OK\n", 1,
        "verifier falls back to /system/etc/init/hw/init.environ.rc when /init.environ.rc is absent");

    // 4. Android 12+/14 split: APEX roots in init.environ.rc and BOOTCLASSPATH + DEX2OATBOOTCLASSPATH
    // in 0700 derived/classpath.
    clear_platform_root_fixtures();
    write_fixture_text(HAPANELD_INIT_ENVIRON_RC,
        "on early-init\n"
        "    export ANDROID_ART_ROOT /apex/com.android.art\n"
        "    export ANDROID_I18N_ROOT /apex/com.android.i18n\n"
        "    export ANDROID_TZDATA_ROOT /apex/com.android.tzdata\n"
        "    export BOOTCLASSPATH /stale/from-init.jar\n"
        "    export DEX2OATBOOTCLASSPATH /stale/dex2oat.jar\n", 0644);
    if (mkdir(HAPANELD_TEST_TMP "/derived", 0700) != 0 || chmod(HAPANELD_TEST_TMP "/derived", 0700) != 0) exit(2);
    // Real derive_classpath runs under init umask inside 0700 /data/system/environ, so 0666 file mode is allowed there.
    write_fixture_text(HAPANELD_DERIVED_CLASSPATH_RC,
        "export BOOTCLASSPATH /apex/com.android.art/javalib/core-oj.jar:/apex/com.android.sdkext/javalib/service-sdkext.jar\n"
        "export DEX2OATBOOTCLASSPATH /apex/com.android.art/javalib/core-oj.jar:/system/framework/framework.jar\n"
        "export SYSTEMSERVERCLASSPATH /system/framework/services.jar\n", 0666);
    expected_verifier_roots[0] = "BOOTCLASSPATH=/apex/com.android.art/javalib/core-oj.jar:/apex/com.android.sdkext/javalib/service-sdkext.jar";
    expected_verifier_roots[1] = "DEX2OATBOOTCLASSPATH=/apex/com.android.art/javalib/core-oj.jar:/system/framework/framework.jar";
    expected_verifier_roots[2] = "ANDROID_ART_ROOT=/apex/com.android.art";
    expected_verifier_roots[3] = "ANDROID_I18N_ROOT=/apex/com.android.i18n";
    expected_verifier_roots[4] = "ANDROID_TZDATA_ROOT=/apex/com.android.tzdata";
    install_request(VERIFY_REQUIRE_ROOTS, "INSTALLSTREAM2 4\n", "APK!", "OK\n", 1,
        "Android 12+ verifier merges /data/system/environ/classpath BOOTCLASSPATH over /init.environ.rc");
    {
        char out[1024];
        reset(PLATFORM_TOOL_ROOTS);
        request("PA_ADMIN\n", out, sizeof out);
        CHECK(strstr(out, "admin=active\n") != NULL &&
              (observed->tool_ran_mask & TOOL_DPM) != 0,
            "Android 14 PA_ADMIN merges BOOTCLASSPATH and DEX2OATBOOTCLASSPATH from /data/system/environ/classpath");
        check_cleanup();
    }

    // 5. Android 10 shape: BOOTCLASSPATH + ANDROID_RUNTIME_ROOT + ANDROID_TZDATA_ROOT.
    clear_platform_root_fixtures();
    write_fixture_text(HAPANELD_INIT_ENVIRON_RC,
        "on early-init\n"
        "    export ANDROID_RUNTIME_ROOT /apex/com.android.runtime\n"
        "    export ANDROID_TZDATA_ROOT /apex/com.android.tzdata\n"
        "    export BOOTCLASSPATH /apex/com.android.runtime/javalib/core-oj.jar:/system/framework/framework.jar\n", 0644);
    expected_verifier_roots[0] = "BOOTCLASSPATH=/apex/com.android.runtime/javalib/core-oj.jar:/system/framework/framework.jar";
    expected_verifier_roots[1] = "ANDROID_TZDATA_ROOT=/apex/com.android.tzdata";
    expected_verifier_roots[2] = "ANDROID_RUNTIME_ROOT=/apex/com.android.runtime";
    install_request(VERIFY_REQUIRE_ROOTS, "INSTALLSTREAM2 4\n", "APK!", "OK\n", 1,
        "Android 10 verifier receives BOOTCLASSPATH, ANDROID_RUNTIME_ROOT, and ANDROID_TZDATA_ROOT");
    {
        char out[1024];
        reset(PLATFORM_TOOL_ROOTS);
        request("PA_ADMIN\n", out, sizeof out);
        CHECK(strstr(out, "admin=active\n") != NULL &&
              (observed->tool_ran_mask & TOOL_DPM) != 0,
            "Android 10 PA_ADMIN receives BOOTCLASSPATH, ANDROID_RUNTIME_ROOT, and ANDROID_TZDATA_ROOT");
        check_cleanup();
    }

    // 6. Android 8.1 behaviour preserved: no platform files (clean_env only), and BOOTCLASSPATH-only rc.
    clear_platform_root_fixtures();
    install_request(VERIFY_REQUIRE_ROOTS, "INSTALLSTREAM2 4\n", "APK!", "OK\n", 1,
        "Android 8.1 verifier runs with clean_env plus CLASSPATH when platform files are absent");
    {
        char out[1024];
        reset(PLATFORM_TOOL_ROOTS);
        request("PA_ADMIN\n", out, sizeof out);
        CHECK(strstr(out, "admin=active\n") != NULL &&
              (observed->tool_ran_mask & TOOL_DPM) != 0,
            "Android 8.1 PA_ADMIN runs dpm with clean_env when platform files are absent");
        check_cleanup();
    }
    write_fixture_text(HAPANELD_INIT_ENVIRON_RC,
        "on init\n"
        "    export ANDROID_ROOT /system\n"
        "    export BOOTCLASSPATH /system/framework/core-oj.jar:/system/framework/framework.jar\n", 0644);
    expected_verifier_roots[0] = "BOOTCLASSPATH=/system/framework/core-oj.jar:/system/framework/framework.jar";
    install_request(VERIFY_REQUIRE_ROOTS, "INSTALLSTREAM2 4\n", "APK!", "OK\n", 1,
        "Android 8.1 verifier accepts BOOTCLASSPATH-only /init.environ.rc without APEX roots");

    // 7. Security boundaries: untrusted permissions, symlinks, NUL bytes, and malformed values are rejected.
    clear_platform_root_fixtures();
    expected_verifier_roots[0] = "BOOTCLASSPATH=/apex/com.android.art/javalib/core-oj.jar:/system/framework/framework.jar";
    expected_verifier_roots[1] = "DEX2OATBOOTCLASSPATH=/apex/com.android.art/javalib/core-oj.jar";
    expected_verifier_roots[2] = "ANDROID_ART_ROOT=/apex/com.android.art";
    expected_verifier_roots[3] = "ANDROID_I18N_ROOT=/apex/com.android.i18n";
    expected_verifier_roots[4] = "ANDROID_TZDATA_ROOT=/apex/com.android.tzdata";

    write_fixture_text(HAPANELD_INIT_ENVIRON_RC, android11_rc, 0666);
    write_fixture_text(HAPANELD_INIT_ENVIRON_RC_FALLBACK, android11_rc, 0644);
    install_request(VERIFY_REQUIRE_ROOTS, "INSTALLSTREAM2 4\n", "APK!", "FAIL VERIFY_UNAVAILABLE\n", 0,
        "world-writable /init.environ.rc is refused without falling back to the secondary path");
    {
        char out[1024];
        reset(PLATFORM_TOOL_ROOTS);
        request("PA_ADMIN\n", out, sizeof out);
        CHECK(strstr(out, "admin=unknown\n") != NULL &&
              strstr(out, "dpm_status=0\n") != NULL &&
              strstr(out, "dpm_output=\n") != NULL &&
              (observed->tool_ran_mask & TOOL_DPM) == 0,
            "PA_ADMIN refuses untrusted world-writable /init.environ.rc and fails closed");
        check_cleanup();
    }

    unlink(HAPANELD_INIT_ENVIRON_RC_FALLBACK);
    write_fixture_text(HAPANELD_INIT_ENVIRON_RC, android11_rc, 0664);
    install_request(VERIFY_REQUIRE_ROOTS, "INSTALLSTREAM2 4\n", "APK!", "FAIL VERIFY_UNAVAILABLE\n", 0,
        "group-writable /init.environ.rc is refused");

    static const char nul_rc[] =
        "export ANDROID_ART_ROOT /apex/com.android.art\n"
        "export ANDROID_I18N_ROOT /apex/com.android.i18n\n"
        "export ANDROID_TZDATA_ROOT /apex/com.android.tzdata\n"
        "export DEX2OATBOOTCLASSPATH /apex/com.android.art/javalib/core-oj.jar\n"
        "export BOOTCLASSPATH /apex/com.android.art/javalib/core-oj.jar:/system/framework/framework.jar\n\0trailing";
    write_fixture_bytes(HAPANELD_INIT_ENVIRON_RC, nul_rc, sizeof nul_rc - 1u, 0644);
    install_request(VERIFY_REQUIRE_ROOTS, "INSTALLSTREAM2 4\n", "APK!", "FAIL VERIFY_UNAVAILABLE\n", 0,
        "init.environ.rc containing an embedded NUL byte is rejected");

    // Malformed values (traversal, relative path, colon in root, empty BOOTCLASSPATH/DEX2OAT segment, extra token).
    write_fixture_text(HAPANELD_INIT_ENVIRON_RC,
        "export ANDROID_ART_ROOT /apex/../com.android.art\n"
        "export ANDROID_I18N_ROOT apex/com.android.i18n\n"
        "export ANDROID_TZDATA_ROOT /apex/com.android.tzdata:/tmp/x\n"
        "export DEX2OATBOOTCLASSPATH /apex/com.android.art/javalib/core-oj.jar::/system/framework/framework.jar\n"
        "export BOOTCLASSPATH /apex/com.android.art/javalib/core-oj.jar::/system/framework/framework.jar\n", 0644);
    install_request(VERIFY_REQUIRE_ROOTS, "INSTALLSTREAM2 4\n", "APK!", "FAIL VERIFY_UNAVAILABLE\n", 0,
        "malformed traversal, relative, colon-injected, and empty-segment root values are rejected");

    write_fixture_text(HAPANELD_INIT_ENVIRON_RC,
        "export ANDROID_ART_ROOT /apex/com.android.art extra\n"
        "export ANDROID_I18N_ROOT /apex/com.android.i18n\n"
        "export ANDROID_TZDATA_ROOT /apex/com.android.tzdata\n"
        "export DEX2OATBOOTCLASSPATH /apex/com.android.art/javalib/core-oj.jar:\n"
        "export BOOTCLASSPATH /apex/com.android.art/javalib/core-oj.jar:\n", 0644);
    install_request(VERIFY_REQUIRE_ROOTS, "INSTALLSTREAM2 4\n", "APK!", "FAIL VERIFY_UNAVAILABLE\n", 0,
        "trailing tokens and trailing BOOTCLASSPATH colon are rejected");

    // Each individual malformed override after valid exports must be ignored rather than replacing a valid root.
    static const struct { const char *bad_line, *label; } bad_overrides[] = {
        { "export ANDROID_ART_ROOT /apex/../com.android.art\n",
          "traversal segment in platform root override is ignored" },
        { "export ANDROID_I18N_ROOT apex/com.android.i18n\n",
          "relative platform root override is ignored" },
        { "export ANDROID_TZDATA_ROOT /apex/com.android.tzdata:/tmp/x\n",
          "colon-delimited single platform root override is ignored" },
        { "export BOOTCLASSPATH /apex/com.android.art/javalib/core-oj.jar::/system/framework/framework.jar\n",
          "empty BOOTCLASSPATH segment override is ignored" },
        { "export BOOTCLASSPATH /apex/com.android.art/javalib/core-oj.jar:\n",
          "trailing BOOTCLASSPATH colon override is ignored" },
        { "export DEX2OATBOOTCLASSPATH /apex/com.android.art/javalib/core-oj.jar::/system/framework/framework.jar\n",
          "empty DEX2OATBOOTCLASSPATH segment override is ignored" },
        { "export ANDROID_ART_ROOT /apex/com.android.art.mutated extra\n",
          "export line with unexpected trailing token is ignored" },
    };
    for (size_t i = 0; i < sizeof bad_overrides / sizeof bad_overrides[0]; i++) {
        char combined[sizeof android11_rc + 256];
        snprintf(combined, sizeof combined, "%s%s", android11_rc, bad_overrides[i].bad_line);
        write_fixture_text(HAPANELD_INIT_ENVIRON_RC, combined, 0644);
        install_request(VERIFY_REQUIRE_ROOTS, "INSTALLSTREAM2 4\n", "APK!", "OK\n", 1,
            bad_overrides[i].label);
    }

    // Symlink at derived/classpath is rejected by O_NOFOLLOW.
    clear_platform_root_fixtures();
    expected_verifier_roots[0] = "BOOTCLASSPATH=/apex/com.android.art/javalib/core-oj.jar:/apex/com.android.sdkext/javalib/service-sdkext.jar";
    expected_verifier_roots[1] = "ANDROID_ART_ROOT=/apex/com.android.art";
    expected_verifier_roots[2] = "ANDROID_I18N_ROOT=/apex/com.android.i18n";
    expected_verifier_roots[3] = "ANDROID_TZDATA_ROOT=/apex/com.android.tzdata";
    write_fixture_text(HAPANELD_INIT_ENVIRON_RC,
        "export ANDROID_ART_ROOT /apex/com.android.art\n"
        "export ANDROID_I18N_ROOT /apex/com.android.i18n\n"
        "export ANDROID_TZDATA_ROOT /apex/com.android.tzdata\n", 0644);
    if (mkdir(HAPANELD_TEST_TMP "/derived", 0700) != 0 || chmod(HAPANELD_TEST_TMP "/derived", 0700) != 0) exit(2);
    write_fixture_text(HAPANELD_TEST_TMP "/.hapaneld-derived-symlink-target",
        "export BOOTCLASSPATH /apex/com.android.art/javalib/core-oj.jar:/apex/com.android.sdkext/javalib/service-sdkext.jar\n", 0644);
    if (symlink(HAPANELD_TEST_TMP "/.hapaneld-derived-symlink-target", HAPANELD_DERIVED_CLASSPATH_RC) != 0) exit(2);
    install_request(VERIFY_REQUIRE_ROOTS, "INSTALLSTREAM2 4\n", "APK!", "FAIL VERIFY_UNAVAILABLE\n", 0,
        "symlink at /data/system/environ/classpath is refused");

    // World-writable derived directory (0777) and world-writable file in non-private 0755 dir are refused.
    unlink(HAPANELD_DERIVED_CLASSPATH_RC);
    write_fixture_text(HAPANELD_DERIVED_CLASSPATH_RC,
        "export BOOTCLASSPATH /apex/com.android.art/javalib/core-oj.jar:/apex/com.android.sdkext/javalib/service-sdkext.jar\n", 0644);
    if (chmod(HAPANELD_TEST_TMP "/derived", 0777) != 0) exit(2);
    install_request(VERIFY_REQUIRE_ROOTS, "INSTALLSTREAM2 4\n", "APK!", "FAIL VERIFY_UNAVAILABLE\n", 0,
        "world-writable /data/system/environ directory is refused");

    if (chmod(HAPANELD_TEST_TMP "/derived", 0755) != 0 || chmod(HAPANELD_DERIVED_CLASSPATH_RC, 0666) != 0) exit(2);
    install_request(VERIFY_REQUIRE_ROOTS, "INSTALLSTREAM2 4\n", "APK!", "FAIL VERIFY_UNAVAILABLE\n", 0,
        "world-writable /data/system/environ/classpath in a non-0700 directory is refused");

    clear_platform_root_fixtures();
    (void)unsetenv("BOOTCLASSPATH");
    (void)unsetenv("DEX2OATBOOTCLASSPATH");
    (void)unsetenv("ANDROID_ART_ROOT");
    (void)unsetenv("ANDROID_I18N_ROOT");
    (void)unsetenv("ANDROID_TZDATA_ROOT");
    (void)unsetenv("ANDROID_RUNTIME_ROOT");
    (void)unsetenv("EXTERNAL_STORAGE");
    (void)unsetenv("LD_PRELOAD");
    (void)unsetenv("HAPANELD_CALLER_POISON");
}

static void ordinary_actuators(void) {
    timed_case(WEDGE_FIRST, "RELOAD com.example.app\nPING\n", "ERR\nOK\n", 1,
        "RELOAD expires its wedged force-stop without launching a replacement");
    control("RELOAD com.example.app\nPING\n", "OK\nOK\n", 2);
    timed_case(WEDGE_SECOND, "RELOAD com.example.app\nPING\n", "ERR\nOK\n", 2,
        "RELOAD expires its wedged launcher after a successful force-stop");
    timed_case(WEDGE_FIRST, "DENSITY\nPING\n", "ERR\nOK\n", 1,
        "DENSITY rejects valid partial stdout when its framework query times out");
    control("DENSITY\nPING\n", "PHYS=320 OVER=-\nOK\n", 1);
    timed_case(SHARED_RELOAD, "RELOAD com.example.app\nPING\n", "ERR\nOK\n", 2,
        "RELOAD shares its deadline across force-stop and launch");
    timed_case(WEDGE_SECOND, "BOOTCHIME SILENCE\nPING\n", "PARTIAL\nOK\n", 2,
        "BOOTCHIME reports PARTIAL when a later setting times out after a completed write");
    timed_case(SHARED_BOOTCHIME, "BOOTCHIME SILENCE\nPING\n", "PARTIAL\nOK\n", 2,
        "BOOTCHIME stops its five-step sequence at the shared operation deadline");
    control("BOOTCHIME SILENCE\nPING\n", "OK\nOK\n", 5);
    timed_case(SHARED_ACCESSIBILITY, "GRANT io.panelassistant.android ACCESSIBILITY\nPING\n",
        "ERR\nOK\n", 2, "ACCESSIBILITY read-modify-write shares one operation deadline");
    control("GRANT io.panelassistant.android ACCESSIBILITY\nPING\n", "OK\nOK\n", 3);
    timed_case(BATTERY_TIMEOUT, "GRANT io.panelassistant.android BATTERY\nPING\n", "ERR\nOK\n", 1,
        "BATTERY cannot start its legacy fallback after the shared deadline expires");
    reset(BATTERY_FALLBACK);
    char out[128];
    request("GRANT io.panelassistant.android BATTERY\nPING\n", out, sizeof out);
    CHECK(!strcmp(out, "OK\nOK\n") && observed->calls == 2 &&
        !strncmp(observed->commands[1], "dumpsys deviceidle whitelist ", 29),
        "BATTERY retains its successful fallback after ordinary nonzero actuator exit");
    check_cleanup();

    unsigned long elapsed = install(WEDGE_FIRST, "");
    CHECK(elapsed >= 800 && elapsed < 1800,
        "timed-out PackageManager closes without a false definite installation result");
    elapsed = install(SLOW_INSTALL, "OK\n");
    CHECK(elapsed >= 350 && elapsed < 900,
        "successful slow PackageManager keeps its longer install budget and released install custody");
    install(FAILED_INSTALL, "ERR\n");
    install_request(VERIFY_REJECTED, "INSTALLSTREAM2 4\n", "APK!", "FAIL APK_REJECTED\n", 0,
        "helper refuses the staged upload without invoking PackageManager on verifier rejection");
    install_request(VERIFY_UNAVAILABLE, "INSTALLSTREAM 4\n", "APK!", "FAIL VERIFY_UNAVAILABLE\n", 0,
        "legacy stream refuses the staged upload without invoking PackageManager on verifier failure");
    install_request(VERIFY_MISSING_VERDICT, "INSTALLSTREAM2 4\n", "APK!", "FAIL VERIFY_UNAVAILABLE\n", 0,
        "helper refuses silent launcher exit without an explicit verifier verdict");
    install_request(VERIFY_WRONG_VERDICT, "INSTALLSTREAM2 4\n", "APK!", "FAIL VERIFY_UNAVAILABLE\n", 0,
        "helper refuses launcher exit with unexpected stdout instead of an explicit verifier verdict");
    install_request(VERIFY_COMPANION_MISSING_VERDICT, "INSTALLSTREAM2 4\n", "APK!", "FAIL VERIFY_UNAVAILABLE\n", 0,
        "helper refuses Companion exit status without an explicit Companion verifier verdict");
    install_request(VERIFY_STAGE_SLOW, "INSTALLSTREAM2 4\n", "APK!", "FAIL VERIFY_UNAVAILABLE\n", 0,
        "verifier staging that consumes install budget never invokes PackageManager");
    verifier_platform_roots_cases();
    reasoned_install_replies();

    // Companion force_stop (am) and relaunch (monkey) must respect framework timeout.
    {
        char cdir[384];
        snprintf(cdir, sizeof cdir, "%s/.hapaneld-companion-test", HAPANELD_TEST_TMP);
        mkdir(cdir, 0700);
        snprintf(cdir, sizeof cdir, "%s/.hapaneld-companion-test/data", HAPANELD_TEST_TMP);
        mkdir(cdir, 0700);
        snprintf(cdir, sizeof cdir, "%s/.hapaneld-companion-test/data/user", HAPANELD_TEST_TMP);
        mkdir(cdir, 0700);
        snprintf(cdir, sizeof cdir, "%s/.hapaneld-companion-test/data/user/0", HAPANELD_TEST_TMP);
        mkdir(cdir, 0700);
        snprintf(cdir, sizeof cdir, "%s/.hapaneld-companion-test/data/user/0/io.homeassistant.companion.android.minimal", HAPANELD_TEST_TMP);
        mkdir(cdir, 0700);
        snprintf(cdir, sizeof cdir, "%s/.hapaneld-companion-test/data/user/0/io.homeassistant.companion.android.minimal/databases", HAPANELD_TEST_TMP);
        mkdir(cdir, 0700);
        snprintf(cdir, sizeof cdir, "%s/.hapaneld-companion-test/data/user/0/io.homeassistant.companion.android.minimal/shared_prefs", HAPANELD_TEST_TMP);
        mkdir(cdir, 0700);
        snprintf(cdir, sizeof cdir, "%s/.hapaneld-companion-test/data/user/0/io.homeassistant.companion.android.minimal/databases/HomeAssistantDB", HAPANELD_TEST_TMP);
        int db = open(cdir, O_WRONLY | O_CREAT | O_TRUNC, 0600);
        CHECK(db >= 0 && write(db, "db", 2) == 2 && close(db) == 0,
            "COMPANIONBACKUP fixture creates its isolated database");

        timed_case(WEDGE_FIRST, "COMPANIONBACKUP io.homeassistant.companion.android.minimal\nPING\n",
            "ERR RELAUNCH_ERR\nOK\n", 1,
            "COMPANIONBACKUP expires a wedged am force-stop and releases companion_lock");
        reset(FAST);
        char second_out[256];
        request("COMPANIONBACKUP io.homeassistant.companion.android.minimal\nPING\n",
            second_out, sizeof second_out);
        CHECK(strstr(second_out, "DONE\nOK\n") != NULL && observed->calls == 2,
            "a follow-up COMPANIONBACKUP succeeds after force-stop timeout, proving companion_lock was released");
        check_cleanup();

        reset(WEDGE_SECOND);
        char cout[256];
        unsigned long celapsed = request("COMPANIONBACKUP io.homeassistant.companion.android.minimal\nPING\n",
            cout, sizeof cout);
        CHECK(strstr(cout, "DONE RELAUNCH_ERR\nOK\n") != NULL && observed->calls == 2,
            "COMPANIONBACKUP expires a wedged monkey relaunch and reports DONE RELAUNCH_ERR");
        CHECK(celapsed >= 150 && celapsed < 1200,
            "COMPANIONBACKUP wedged relaunch finishes inside one bounded framework window");
        check_cleanup();
    }

    // SCREENCAP bounds a stalled child by deadline and aborts promptly on client disconnect.
    {
        char sout[128];
        reset(WEDGE_FIRST);
        unsigned long selapsed = request("SCREENCAP\n", sout, sizeof sout);
        CHECK(observed->calls == 1, "SCREENCAP executes /system/bin/screencap");
        CHECK(selapsed >= 180 && selapsed < 1200,
            "SCREENCAP expires a wedged child at its stream deadline and releases MAX_CONN");
        check_cleanup();

        reset(FAST);
        request("SCREENCAP\n", sout, sizeof sout);
        CHECK(!strcmp(sout, "PNG-DATA") && observed->calls == 1,
            "SCREENCAP streams complete bytes when the client half-closes write");
        check_cleanup();

        reset(WEDGE_FIRST);
        int sfd;
        pthread_t sworker;
        int sclient = start_request(&sfd, &sworker);
        unsigned long dbegan = now_ms();
        send_all(sclient, "SCREENCAP\n");
        usleep(60000);
        close(sclient);
        pthread_join(sworker, NULL);
        unsigned long delapsed = now_ms() - dbegan;
        CHECK(conn_active() == MAX_CONN - 1,
            "SCREENCAP peer disconnect returns its reserved connection slot");
        CHECK(delapsed < 1200,
            "SCREENCAP aborts a wedged child promptly when the client disconnects");
        check_cleanup();
    }

    // installed_apk_exact bounds pm path waits and validates the package: prefix before output + 8.
    {
        static const char zero_sha[65] = "0000000000000000000000000000000000000000000000000000000000000000";
        guard_test_use_real_pm_path = 1;
        reset(WEDGE_FIRST);
        unsigned long pm_began = now_ms();
        int pm_rc = guard_test_installed_apk_exact("io.panelassistant.android", 16, zero_sha);
        unsigned long pm_elapsed = now_ms() - pm_began;
        CHECK(pm_rc != 0 && observed->calls == 1,
            "installed_apk_exact fails closed when pm path times out");
        CHECK(pm_elapsed >= 150 && pm_elapsed < 1200,
            "installed_apk_exact expires a wedged pm path inside GUARD_PM_PATH_TIMEOUT_MS");
        check_cleanup();

        reset(FAST);
        pm_rc = guard_test_installed_apk_exact("io.panelassistant.android", 16, zero_sha);
        CHECK(pm_rc != 0 && observed->calls == 1,
            "installed_apk_exact rejects short pm path output without reading past prefix");
        check_cleanup();
        guard_test_use_real_pm_path = 0;
    }

    control("PING\n", "OK\n", 0);

}

int main(int argc, char **argv) {
    if (argc != 1 && argc != 5 && (argc != 6 || strcmp(argv[5], "companion"))) return 2;
    char parent[] = "/tmp/hapaneld-actuator-exec-XXXXXX";
    if (!mkdtemp(parent)) return 2;
    snprintf(directory, sizeof directory, "%s", parent);
    int lock = open("/tmp/hapaneld-helper-socket-composition.lock", O_RDWR | O_CREAT, 0600);
    if (lock < 0 || flock(lock, LOCK_EX) != 0) return 2;
    if (setenv("HAPANELD_GUARD_TEST_PARENT", directory, 1) != 0 || guard_maintenance_init() != 0) return 2;
    observed = mmap(NULL, sizeof *observed, PROT_READ | PROT_WRITE,
        MAP_SHARED | MAP_ANONYMOUS, -1, 0);
    if (observed == MAP_FAILED) return 2;
    signal(SIGPIPE, SIG_IGN);
    for (unsigned i = 0; i < MAX_CONN - 1; i++) if (!conn_admit()) return 2;

    if (argc != 1) signed_install(argv);
    else ordinary_actuators();

    for (unsigned i = 0; i < MAX_CONN - 1; i++) conn_release();
    CHECK(conn_active() == 0, "actuator fixture leaves the connection admission gate empty");
    munmap(observed, sizeof *observed);
    char owner[384], guard[320];
    snprintf(guard, sizeof guard, "%s/.hapaneld-guard-db-test", directory);
    snprintf(owner, sizeof owner, "%s/.owner.lock", guard);
    unlink(owner);
    rmdir(guard);
    CHECK(rmdir(directory) == 0, "actuator fixture removes its isolated guard state");
    close(lock);
    printf("actuator execution: %d checks, %d failures\n", checks, failures);
    return failures ? 1 : 0;
}
