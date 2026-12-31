// Thousands of socket cycles against the real daemon: run_daemon, server, dispatch and the production
// sysexec, driven by real clients. The daemon outlives every app update, so whatever one cycle leaves
// behind adds up for as long as the panel stays on.
//
// After every round the daemon's open files, threads, children, heap, anonymous memory, free slots and
// fixture files are read. The median of the last quarter of rounds may not exceed that of the first:
// levels are compared, never elapsed time. HELPER_CHURN_FACTOR multiplies the rounds for a long run.
//
// Nothing here reaches the host: every execve is answered inside the forked child, and every device or
// sysfs node opens a fixture file. The daemon's clock runs FAST times real time and crosses 2^32
// milliseconds (49.7 days of uptime) during the first rounds.
#define _GNU_SOURCE
#include "test_tmp.h"
#include <ftw.h>
#include <linux/i2c-dev.h>
#include <linux/i2c.h>
#include <linux/input.h>
#include <malloc.h>
#include <stdarg.h>
#include <sys/ioctl.h>
#include <sys/resource.h>
#include <sys/time.h>
#include "stk_i2c.h"
#include "sysctl.h"
#ifdef __SANITIZE_ADDRESS__
#include <sanitizer/lsan_interface.h>
#endif

#define main helper_main
#include "../src/main.c"
#undef main

#define ROOT HAPANELD_TEST_TMP
#define FAST 40
#define SOCKET_FAST 20 // less, so that a busy machine does not look like an idle client
#define WRAP_MS (1LL << 32)
#define APP_UID 12345
#define WARM_UP 4
#ifdef __SANITIZE_ADDRESS__
#define ROUNDS 8
#else
#define ROUNDS 16
#endif
#define KEY_NODE "/dev/input/event70"

// How a child started by the daemon behaves; shared so that it can change while the daemon runs.
enum child_mode { NORMAL, FAILS, HANGS, FLOODS, CLOSES_OUTPUT };
static struct { _Atomic int mode, stop, sensors_steady, requests; _Atomic long heap; } *shared;
static int in_daemon;
static struct timespec daemon_start;
static pid_t daemon_pid;
static uid_t test_uid;
static int failures;
#define FAIL(...) do { fprintf(stderr, "FAIL: " __VA_ARGS__); fputc('\n', stderr); failures++; } while (0)

// --- the daemon's clock --------------------------------------------------------------------------
int __real_clock_gettime(clockid_t clock, struct timespec *now);
int __wrap_clock_gettime(clockid_t clock, struct timespec *now) {
    int result = __real_clock_gettime(clock, now);
    if (result || !in_daemon || clock != CLOCK_MONOTONIC) return result;
    long long ns = (now->tv_sec - daemon_start.tv_sec) * 1000000000LL + now->tv_nsec - daemon_start.tv_nsec;
    ns = ns * FAST + (WRAP_MS - 60000) * 1000000LL;
    *now = (struct timespec){ .tv_sec = ns / 1000000000LL, .tv_nsec = ns % 1000000000LL };
    return 0;
}
int __real_nanosleep(const struct timespec *wanted, struct timespec *left);
int __wrap_nanosleep(const struct timespec *wanted, struct timespec *left) {
    long long ns = (wanted->tv_sec * 1000000000LL + wanted->tv_nsec) / FAST;
    struct timespec shorter = { .tv_sec = ns / 1000000000LL, .tv_nsec = ns % 1000000000LL };
    return __real_nanosleep(in_daemon ? &shorter : wanted, left);
}
int __real_poll(struct pollfd *fds, nfds_t count, int timeout);
int __wrap_poll(struct pollfd *fds, nfds_t count, int timeout) {
    if (in_daemon && timeout > 20) timeout = timeout / FAST < 20 ? 20 : timeout / FAST;
    return __real_poll(fds, count, timeout);
}
int __real_setsockopt(int fd, int level, int name, const void *value, socklen_t size);
int __wrap_setsockopt(int fd, int level, int name, const void *value, socklen_t size) {
    if (!in_daemon || level != SOL_SOCKET || (name != SO_RCVTIMEO && name != SO_SNDTIMEO))
        return __real_setsockopt(fd, level, name, value, size);
    const struct timeval *wanted = value;
    long long us = (wanted->tv_sec * 1000000LL + wanted->tv_usec) / SOCKET_FAST;
    struct timeval shorter = { .tv_sec = us / 1000000, .tv_usec = us % 1000000 + 1 };
    return __real_setsockopt(fd, level, name, &shorter, sizeof shorter);
}

// --- device and sysfs nodes ----------------------------------------------------------------------
int __real_open(const char *path, int flags, ...);
int __wrap_open(const char *path, int flags, ...) {
    mode_t mode = 0;
    if (flags & O_CREAT) { va_list ap; va_start(ap, flags); mode = (mode_t)va_arg(ap, int); va_end(ap); }
    static const char gpio[] = "/sys/class/gpio/";
    char fixture[PATH_MAX];
    if (in_daemon) {
        if (!strcmp(path, KEY_NODE)) path = ROOT "/keys";
        else if (!strcmp(path, STK_I2C_BUS_PATH) || !strcmp(path, "/dev/vi530x")) path = ROOT "/device";
        else if (!strncmp(path, gpio, sizeof gpio - 1)) {
            snprintf(fixture, sizeof fixture, ROOT "/class/gpio/%s", path + sizeof gpio - 1);
            path = fixture;
        } else if (!strncmp(path, "/dev/", 5) && strcmp(path, "/dev/null")) { errno = ENOENT; return -1; }
        else if (!strncmp(path, "/sys/", 5) && (flags & O_ACCMODE) != O_RDONLY) { errno = EACCES; return -1; }
    }
    return __real_open(path, flags, mode);
}
// Sensor requests fail one time in seven, so the close-and-start-again path runs too.
int __real_ioctl(int fd, unsigned long request, ...);
int __wrap_ioctl(int fd, unsigned long request, ...) {
    va_list ap; va_start(ap, request); void *argument = va_arg(ap, void *); va_end(ap);
    if (!in_daemon) return __real_ioctl(fd, request, argument);
    if (request == EVIOCGRAB) return 0;
    if (!atomic_load(&shared->sensors_steady) && atomic_fetch_add(&shared->requests, 1) % 7 == 6) { errno = EIO; return -1; }
    if (request == I2C_RDWR) {
        struct i2c_rdwr_ioctl_data *transfer = argument;
        for (unsigned i = 0; i < transfer->nmsgs; i++)
            if (transfer->msgs[i].flags & I2C_M_RD) memset(transfer->msgs[i].buf, 0x51, transfer->msgs[i].len);
        return (int)transfer->nmsgs;
    }
    return 0;
}

// --- children ------------------------------------------------------------------------------------
static void say(const char *text) {
    size_t left = strlen(text);
    while (left) {
        ssize_t n = write(STDOUT_FILENO, text, left);
        if (n <= 0) _exit(1);
        text += n; left -= (size_t)n;
    }
}
static int has(char *const argv[], const char *word) {
    for (int i = 0; argv[i]; i++) if (!strcmp(argv[i], word)) return 1;
    return 0;
}
// Runs in the forked child in place of the Android program, so only write, pause and _exit.
int __wrap_execve(const char *path, char *const argv[], char *const envp[]) {
    (void)envp;
    for (int fd = 3; fd < 256; fd++) close(fd); // as close-on-exec does; the daemon waits for it
    alarm(60); // never outlives an interrupted run
    static char block[1024];
    memset(block, 'A', sizeof block - 1);
    const char *name = strrchr(path, '/') + 1;
    switch (atomic_load(&shared->mode)) {
        case FAILS: _exit(1);
        case CLOSES_OUTPUT: close(STDOUT_FILENO); close(STDERR_FILENO); /* fall through */
        case HANGS: if (fork() == 0) alarm(60); for (;;) pause(); // a wrapper and the worker it started
        case FLOODS: for (;;) say(block);
        default: break;
    }
    if (!strcmp(name, "logcat")) {
        char header[64];
        snprintf(header, sizeof header, "[ %lld.000 12: 13 I/Churn ]\n", (long long)time(NULL) + 1);
        for (int i = 0; i < (has(argv, "-d") ? 20 : 400); i++) { say(header); say(block); say("\n\n"); }
        if (!has(argv, "-d")) for (;;) pause();
    } else if (!strcmp(name, "screencap")) for (int i = 0; i < 400; i++) say(block);
    else if (!strcmp(name, "app_process")) say("HAPANELD_APK_VERIFIED ALLOW\n");
    else if (!strcmp(name, "getprop")) say(has(argv, "ro.build.version.sdk") ? "30\n" : "0\n");
    else if (!strcmp(name, "mosquitto_sub")) say("role\n");
    else if (!strcmp(name, "wm")) say("Physical density: 160\n");
    else if (!strcmp(name, "settings")) say("1.0\n");
    else if (!strcmp(name, "appops")) say("SYSTEM_ALERT_WINDOW: allow\n");
    else if (!strcmp(name, "pidof")) say("4321\n");
    else if (!strcmp(name, "pm")) say(has(argv, "install") ? "Success\n" : "package:/data/app/base.apk\n");
    else if (has(argv, "wifi")) say("WifiInfo: SSID: \"panel\", BSSID: 02:00:00:00:00:00, RSSI: -50\n");
    else if (has(argv, "window")) say("mCurrentFocus=Window{1 u0 com.example.app/com.example.app.Main}\n");
    else if (has(argv, "dropbox")) say("Drop box contents: 3 entries\nMax entries: 1000\n");
    else if (has(argv, "gfxinfo"))
        say("** Graphics info for pid 4321 [io.panelassistant.android] **\nStats since: 1000ns\n"
            "Total frames rendered: 10\nJanky frames: 1 (10.00%)\n");
    else if (has(argv, "resolve-activity")) say("com.example.app/.Main\n");
    _exit(0);
}

// --- the daemon ----------------------------------------------------------------------------------
int __real_accept(int fd, struct sockaddr *address, socklen_t *size);
int __wrap_accept(int fd, struct sockaddr *address, socklen_t *size) {
    int client = __real_accept(fd, address, size);
    struct mallinfo2 heap = mallinfo2();
    atomic_store(&shared->heap, (long)(heap.uordblks + heap.hblkhd));
    if (!atomic_load(&shared->stop)) return client;
    if (client >= 0) close(client);
    errno = EINVAL; // ends the accept loop
    return -1;
}
static void start_daemon(void) {
    daemon_pid = fork();
    if (daemon_pid) return;
    prctl(PR_SET_PDEATHSIG, SIGKILL);
    struct rlimit files = { 256, 256 };
    setrlimit(RLIMIT_NOFILE, &files); // each child closes every possible descriptor
    mallopt(M_ARENA_MAX, 1);          // otherwise a new thread may open a new arena at any round
    __real_clock_gettime(CLOCK_MONOTONIC, &daemon_start);
    in_daemon = 1;
    int quiet = __real_open("/dev/null", O_WRONLY);
#ifndef __SANITIZE_ADDRESS__
    dup2(quiet, STDERR_FILENO);
#endif
    close(quiet);
    sysexec_set_lifecycle_owner(0);
    int listener = open_main_listener(0);
    char name[] = "churn", *argv[] = { name, NULL };
    int result = listener < 0 ? 2 : run_daemon(1, argv, NULL, listener);
#ifdef __SANITIZE_ADDRESS__
    if (__lsan_do_recoverable_leak_check()) result = 3;
#endif
    _exit(result);
}

// --- clients -------------------------------------------------------------------------------------
static int dial(void) {
    struct sockaddr_un address = { .sun_family = AF_UNIX };
    memcpy(address.sun_path + 1, SOCK_NAME, sizeof SOCK_NAME - 1);
    int fd = socket(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC, 0);
    struct timeval patience = { .tv_sec = 3 };
    setsockopt(fd, SOL_SOCKET, SO_RCVTIMEO, &patience, sizeof patience);
    setsockopt(fd, SOL_SOCKET, SO_SNDTIMEO, &patience, sizeof patience);
    // Typed commands answer only the app, which the daemon knows by the uid of its data directory.
    if (test_uid == 0 && seteuid(APP_UID)) abort();
    int refused = connect(fd, (struct sockaddr *)&address, offsetof(struct sockaddr_un, sun_path) + sizeof SOCK_NAME);
    if (test_uid == 0 && seteuid(0)) abort();
    if (!refused) return fd;
    fprintf(stderr, "FAIL: the daemon is gone\n");
    exit(1);
}
static void put(int fd, const char *text) { (void)!send(fd, text, strlen(text), MSG_NOSIGNAL); }
static size_t get(int fd, char *out, size_t capacity) { // one reply line
    size_t used = 0;
    while (used + 1 < capacity && read(fd, out + used, 1) == 1) if (out[used++] == '\n') break;
    out[used] = '\0';
    return used;
}
static int ask(int fd, const char *request, const char *expected) {
    char line[MAX_LINE];
    put(fd, request);
    get(fd, line, sizeof line);
    return !strncmp(line, expected, strlen(expected));
}
static size_t drain(int fd) {
    static char bytes[65536];
    size_t total = 0;
    for (ssize_t n; (n = read(fd, bytes, sizeof bytes)) > 0; ) total += (size_t)n;
    close(fd);
    return total;
}

// PA_OBSERVE runs a long chain of children, so it keeps its full time and is left out of the bad rounds.
static struct { const char *request, *reply; int runs_child, hits; } commands[] = {
    { "PING", "OK", 0, 0 }, { "VERSION", "HELPER ", 0, 0 }, { "BUILDID", "BUILDID ", 0, 0 },
    { "LEDPROBE", "none", 0, 0 }, { "SCREEN ON", "OK", 0, 0 }, { "BLPOWER", "0", 0, 0 },
    { "BLREAD", "7 255", 0, 0 }, { "BLSET 9", "OK", 0, 0 }, { "GOVREAD CURRENT", "", 0, 0 },
    { "INPUTV3", "OK", 0, 0 }, { "GPIOV1", "OK", 0, 0 }, { "COMPANIONCAPS", "COMPANIONCAPS ", 0, 0 },
    { "COMPANIONSTATUS", "IDLE", 0, 0 }, { "GUARDCAPS", "OK GUARDCAPS ", 0, 0 }, { "GUARDSTATUS", "OK GUARDSTATUS ", 0, 0 },
    { "GUARDSELF", "ERR HOLD", 0, 0 }, { "GUARDEVIDENCE 0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef", "ERR ", 0, 0 }, { "LOGCATCAPS", "LOGCATCAPS 1", 0, 0 },
    { "RELAYREAD RELAY COUNT", "RELAYREAD RELAY COUNT=1", 0, 0 }, { "RELAYREAD RELAY 1", "RELAYREAD RELAY RELAY=1 VALUE=1", 0, 0 },
    { "GPIOREAD 5", "GPIOREAD 5 VALUE=", 0, 0 }, { "EMMCSTAT", "EMMCSTAT mmc=mmcblk0 ", 0, 0 }, { "CDPSTATE", "CDPSTATE ", 0, 0 },
    { "CHT8305", "", 0, 0 }, { "STKI2C", "ADDR=0x46 ", 0, 0 }, { "VI530X", "D=", 0, 0 }, { "PERFDUMP BRIDGE 1", "@STAT", 0, 0 },
    { "ZIGBEESTATE", "ZIGBEESTATE 1", 0, 0 }, { "ZIGBEEHEALTH", "ZIGBEEHEALTH 1", 0, 0 }, { "EZSPSTATUS", "EZSPSTATUS ", 0, 0 },
    { "STATUS", "UNAVAILABLE ", 0, 0 }, { "ADBSTATE", "PROPS=", 1, 0 }, { "ZIGBEEROLE", "ZIGBEEROLE ", 1, 0 },
    { "ZIGBEECRASHES", "ZIGBEECRASHES 0 3 1000", 1, 0 }, { "WIFISTATUS", "SSID=70616e656c RSSI=-50", 1, 0 },
    { "GFXINFO SELF", "GFXINFO SINCE=1000", 1, 0 }, { "DENSITY", "PHYS=160", 1, 0 }, { "FONTSCALE", "SCALE=1.0", 1, 0 },
    { "OVERLAY com.example.app", "MODE=allow", 1, 0 }, { "APPSTATE com.example.app", "FG", 1, 0 },
    { "PA_IDENTITY", "OK ", 1, 0 }, { "PA_OBSERVE recovery", "OK ", 0, 0 }, { "LOGCATDUMP 20", "OK", 1, 0 },
    { "RELOAD com.example.app", "OK", 1, 0 }, { "KEYEVENT WAKEUP", "OK", 1, 0 }, { "SCREENCAP", "AAAA", 1, 0 },
};
#define COMMAND_COUNT (sizeof commands / sizeof commands[0])

// Every command, or every one that starts a child, as many at once as fit beside the stalled log viewer.
static void every_command(enum child_mode mode) {
    int fds[MAX_CONN];
    size_t sent[MAX_CONN], count = 0;
    atomic_store(&shared->mode, mode);
    for (size_t i = 0; i < COMMAND_COUNT; i++) {
        if (mode == NORMAL || commands[i].runs_child) {
            sent[count] = i;
            put(fds[count] = dial(), commands[i].request);
            put(fds[count++], "\n");
        }
        if (count < MAX_CONN - 2 && i < COMMAND_COUNT - 1) continue;
        while (count) {
            int fd = fds[--count];
            const char *wanted = commands[sent[count]].reply;
            char head[MAX_LINE];
            shutdown(fd, SHUT_WR);
            if (get(fd, head, sizeof head) && !strncmp(head, wanted, strlen(wanted)) && mode == NORMAL) commands[sent[count]].hits++;
            drain(fd);
        }
    }
    atomic_store(&shared->mode, NORMAL);
}
// Several requests on one connection, as the app sends them.
static void one_long_connection(void) {
    int fd = dial();
    for (int i = 0; i < 60; i++)
        if (!ask(fd, i % 2 ? "PING\n" : "NOSUCHVERB\r\n", i % 2 ? "OK" : "ERR")) { FAIL("request %d on one connection", i); break; }
    close(fd);
}
static void broken_requests(void) {
    static const char *const text[] = { "PI", "VERSION", "\n\r\n\n", "WATCH\n", "WATCH /etc/passwd 1\n", "GPIOWATCH 99999999\n",
        "STATU", "SHELL 10", "SHELL 10 20\r", "RELAYREAD RELAY 99\n", "PA_IDENTITY extra\n", "GUARDPREPARE x\n",
        "COMPANIONRESTORE io.homeassistant.companion.android 5 - -\n", "INSTALLSTREAM2 x\n", "LOGCATDUMP 0\n", "\x01\xff\xfe\n" };
    for (size_t i = 0; i < sizeof text / sizeof text[0]; i++) {
        int fd = dial();
        put(fd, text[i]);
        if (i % 2) shutdown(fd, SHUT_WR), drain(fd); else close(fd);
    }
    char longest[MAX_LINE * 3];
    memset(longest, 'X', sizeof longest);
    longest[sizeof longest - 1] = '\0';
    int fd = dial();
    put(fd, longest);
    if (!ask(fd, "\nPING\n", "OK")) FAIL("no answer after an overlong line");
    close(fd);
}
static int installed;
static void uploads(void) {
    static const char apk[3000];
    for (int whole = 0; whole < 2; whole++) {
        int fd = dial();
        struct timeval patience = { .tv_sec = 30 }; // the daemon syncs the file to a possibly busy disk
        setsockopt(fd, SOL_SOCKET, SO_RCVTIMEO, &patience, sizeof patience);
        if (!ask(fd, "INSTALLSTREAM2 3000\n", "READY")) FAIL("upload not admitted");
        (void)!send(fd, apk, whole ? sizeof apk : 1000, MSG_NOSIGNAL);
        shutdown(fd, SHUT_WR);
        char line[64];
        get(fd, line, sizeof line);
        if (whole) installed += !strcmp(line, "OK\n");
        else if (strcmp(line, "FAIL UPLOAD_FAILED\n")) FAIL("half an upload answered %s", line);
        close(fd);
    }
}
// A client that sends half a request and then nothing is dropped after the idle limit.
static void silent_client(void) {
    int fd = dial();
    put(fd, "PI");
    char byte;
    if (read(fd, &byte, 1) != 0) FAIL("a silent client was not dropped");
    close(fd);
}
// Clients that leave in the middle of a reply, and one that reads it slowly to the end.
static void vanishing_clients(void) {
    static const char *const text[] = { "SCREENCAP\n", "LOGCATDUMP 20\n", "PERFDUMP\n", "LOGCAT\n", "PA_IDENTITY\n", "PERFDUMP\nPING\n" };
    for (size_t i = 0; i < sizeof text / sizeof text[0]; i++) {
        int fd = dial();
        put(fd, text[i]);
        char some[10];
        if (i != 5) (void)!read(fd, some, sizeof some);
        close(fd);
    }
    int fd = dial();
    put(fd, "SCREENCAP\n");
    shutdown(fd, SHUT_WR);
    char some[16384];
    size_t total = 0;
    for (ssize_t n; (n = read(fd, some, sizeof some)) > 0; usleep(500)) total += (size_t)n;
    if (total < sizeof some) FAIL("slow reader got %zu bytes", total);
    close(fd);
}
static void key_event(int writer, int value) {
    struct input_event event = { .type = EV_KEY, .code = 116, .value = value };
    (void)!write(writer, &event, sizeof event);
}
static void retry(int fd, const char *request) { // a reset waits for the last subscriber to be noticed
    for (int i = 0; i < 2000; i++) { if (ask(fd, request, "OK")) return; usleep(1000); }
    FAIL("never accepted: %s", request);
}
static int gpio_value;
static int subscribers(void) { // returns the subscriber slots that are missing
    int control = dial(), keys[INPUT_MAX_SUBSCRIBERS], pins[4], missing = 0;
    int writer = open(ROOT "/keys", O_RDWR | O_CLOEXEC);
    retry(control, "WATCHRESET\n");
    retry(control, "WATCH " KEY_NODE " 1\n");
    retry(control, "GPIORESET\n");
    retry(control, "GPIOWATCH 5\n"); // edge-capable
    retry(control, "GPIOWATCH 6\n"); // sampled
    for (int i = 0; i < INPUT_MAX_SUBSCRIBERS; i++) missing += !ask(keys[i] = dial(), "SUBSCRIBE\n", "OK");
    // Four clients of their own and four that also hold a key slot fill the GPIO table.
    for (int i = 0; i < 4; i++) missing += !ask(pins[i] = dial(), "GPIOSUBSCRIBE\n", "OK");
    for (int i = 4; i < GPIO_MAX_SUBSCRIBERS; i++) missing += !ask(keys[i], "GPIOSUBSCRIBE\n", "OK");
    if (ask(control, "SUBSCRIBE\n", "OK")) FAIL("a ninth subscriber was accepted");
    key_event(writer, 1);
    char line[64];
    if (!get(keys[0], line, sizeof line) || strcmp(line, "KEY 116 1\n")) FAIL("key event reached a subscriber as %s", line);
    gpio_value = !gpio_value;
    int pin = open(ROOT "/class/gpio/gpio6/value", O_WRONLY | O_CLOEXEC);
    (void)!write(pin, gpio_value ? "1" : "0", 1);
    close(pin);
    snprintf(line, sizeof line, "GPIO 6 %d\n", gpio_value);
    char got[64] = "";
    while (get(pins[0], got, sizeof got) && strcmp(got, line)) { }
    if (strcmp(got, line)) FAIL("GPIO change never reached a subscriber");
    // Two leave; the rest stop reading until the daemon drops them; then the device is unplugged.
    close(keys[0]); close(keys[1]);
    for (int i = 0; i < 400; i++) key_event(writer, i % 2);
    close(writer);
    for (int i = 2; i < INPUT_MAX_SUBSCRIBERS; i++) close(keys[i]);
    for (int i = 0; i < 4; i++) close(pins[i]);
    retry(control, "WATCHRESET\n");
    retry(control, "GPIORESET\n");
    close(control);
    return missing;
}
static int full_house(void) { // returns the connection slots that are missing
    int fds[MAX_CONN + 8], missing = 0;
    for (int i = 0; i < MAX_CONN; i++) missing += !ask(fds[i] = dial(), "PING\n", "OK");
    for (int i = MAX_CONN; i < MAX_CONN + 8; i++)
        if (ask(fds[i] = dial(), "PING\n", "OK") && !missing) FAIL("connection %d was accepted", i + 1);
    for (int i = 0; i < MAX_CONN + 8; i++) close(fds[i]);
    return missing;
}

// --- gauges --------------------------------------------------------------------------------------
enum gauge { FILES, THREADS, CHILDREN, HEAP, MEMORY, SLOTS, SUBSCRIBER_SLOTS, DISK_ENTRIES, DISK_BYTES, GAUGES };
// The C library keeps a few hundred bytes for each cached thread stack; that is the heap allowance.
static const struct { const char *name; long allowance; } gauges[GAUGES] = {
    { "open files", 0 }, { "threads", 0 }, { "children", 0 }, { "heap bytes", 4096 }, { "anonymous KiB", 192 },
    { "missing connection slots", 0 }, { "missing subscriber slots", 0 }, { "fixture entries", 0 }, { "fixture bytes", 0 },
};
static long entries_in(const char *format) {
    char path[64];
    snprintf(path, sizeof path, format, (int)daemon_pid);
    DIR *directory = opendir(path);
    long count = 0;
    while (directory && readdir(directory)) count++;
    if (directory) closedir(directory);
    return count - 2;
}
// Zombies count. An orphan of the daemon's child becomes ours (subreaper): reap it, or count it if it still runs.
static long children(void) {
    DIR *proc = opendir("/proc");
    long count = 0;
    for (struct dirent *entry; (entry = readdir(proc)); ) {
        int pid = atoi(entry->d_name), parent = 0;
        char path[64], text[512];
        if (pid <= 1 || pid == daemon_pid) continue;
        snprintf(path, sizeof path, "/proc/%d/stat", pid);
        first_line(path, text, sizeof text);
        const char *end = strrchr(text, ')');
        if (!end || sscanf(end, ") %*c %d", &parent) != 1) continue;
        if (parent == daemon_pid) count++;
        else if (parent == getpid() && waitpid(pid, NULL, WNOHANG) != pid) count++;
    }
    closedir(proc);
    return count;
}
static long disk_entries, disk_bytes;
static int measure(const char *path, const struct stat *st, int type, struct FTW *walk) {
    (void)path; (void)walk;
    disk_entries++;
    if (type == FTW_F && S_ISREG(st->st_mode)) disk_bytes += st->st_size;
    return 0;
}
static long anonymous_kib(void) {
    char path[64], line[256];
    long kib = 0;
    snprintf(path, sizeof path, "/proc/%d/status", (int)daemon_pid);
    FILE *status = fopen(path, "re");
    while (status && fgets(line, sizeof line, status)) if (sscanf(line, "RssAnon: %ld", &kib) == 1) break;
    if (status) fclose(status);
    return kib;
}
// Threads and children end shortly after their client. Wait for them, but not for long: one that never
// ends must show as a climb.
static void settle(long *level) {
    // Both sensors keep one descriptor open while they work, so read the level with both working.
    atomic_store(&shared->sensors_steady, 1);
    for (int i = 0, working = 0; i < 100 && !working; i++) { // refused while the last clients still hold every slot
        int fd = dial();
        working = ask(fd, "STKI2C\n", "ADDR=") && ask(fd, "VI530X\n", "D=");
        close(fd);
        if (!working) usleep(5000);
    }
    atomic_store(&shared->sensors_steady, 0);
    static long quiet[3] = { 1L << 30, 1L << 30, 1L << 30 };
    for (int i = 0; i < 100; i++) {
        level[FILES] = entries_in("/proc/%d/fd");
        level[THREADS] = entries_in("/proc/%d/task");
        int settled = level[FILES] <= quiet[FILES] && level[THREADS] <= quiet[THREADS];
        if (settled || i == 99) level[CHILDREN] = children();
        if (settled && i && level[CHILDREN] <= quiet[CHILDREN]) break;
        usleep(5000);
    }
    for (int i = 0; i < 3; i++) if (level[i] < quiet[i]) quiet[i] = level[i];
}
static void sample(long *level) {
    settle(level);
    int fd = dial(); // the accept wrapper reads the heap just before this client is served
    if (!ask(fd, "PING\n", "OK") && !level[SLOTS]) FAIL("no answer between rounds");
    close(fd);
    level[HEAP] = atomic_load(&shared->heap);
    level[MEMORY] = anonymous_kib();
    disk_entries = disk_bytes = 0;
    nftw(ROOT, measure, 16, FTW_PHYS);
    level[DISK_ENTRIES] = disk_entries;
    level[DISK_BYTES] = disk_bytes;
}
static int ascending(const void *a, const void *b) {
    long x = *(const long *)a, y = *(const long *)b;
    return (x > y) - (x < y);
}
static long median(long (*levels)[GAUGES], int gauge, int first, int count) {
    long sorted[count];
    for (int i = 0; i < count; i++) sorted[i] = levels[first + i][gauge];
    qsort(sorted, (size_t)count, sizeof sorted[0], ascending);
    return sorted[count / 2];
}

// --- fixture and main ----------------------------------------------------------------------------
static void fixture(const char *path, const char *text) {
    char full[PATH_MAX];
    snprintf(full, sizeof full, ROOT "/%s", path);
    for (char *slash = full + sizeof ROOT; (slash = strchr(slash, '/')); slash++) {
        *slash = '\0'; mkdir(full, 0755); *slash = '/';
    }
    if (!text) { mkdir(full, 0755); return; }
    int fd = open(full, O_WRONLY | O_CREAT | O_TRUNC | O_CLOEXEC, 0755);
    if (fd < 0 || write(fd, text, strlen(text)) != (ssize_t)strlen(text)) abort();
    close(fd);
}
static void prepare(void) {
    static const char *const files[][2] = {
        { "app", NULL }, { "guard", NULL }, { "device", "" },
        { "class/gpio/gpio5/value", "0" }, { "class/gpio/gpio5/direction", "in" }, { "class/gpio/gpio5/edge", "none\n" },
        { "class/gpio/gpio6/value", "0" }, { "class/relay/relay1", "1" },
        { "backlight/panel/bl_power", "0\n" }, { "backlight/panel/brightness", "9\n" },
        { "backlight/panel/actual_brightness", "7\n" }, { "backlight/panel/max_brightness", "255\n" },
        { "block/mmcblk0/device/name", "CHURN" }, { "block/mmcblk0/device/life_time", "0x01 0x02" },
        { "block/mmcblk0/stat", "1 2 3 4 5 6 7 8 9 10 11" }, { "block/dm-1/slaves/mmcblk0p3", "" },
        { "ext4/dm-1/lifetime_write_kbytes", "100" }, { "mounts", "/dev/block/dm-1 /data ext4 rw,dirsync 0 0\n" },
        { "zigbee/vendor/zgateway", "" }, { "zigbee/vendor/mosquitto_sub", "" }, { "zigbee/tombstones/tombstone_01", "none" },
        { "zigbee/data/zgateway.log", "netinfo {}\n" }, { "zigbee/proc/stat", "cpu 1 2 3 4 5\n" }, { "zigbee/sh", "" }, { "proc", NULL },
    };
    for (size_t i = 0; i < sizeof files / sizeof files[0]; i++) fixture(files[i][0], files[i][1]);
    if (mkfifo(ROOT "/keys", 0600)) abort();
    if (test_uid == 0 && chown(ROOT "/app", APP_UID, APP_UID)) abort();
    setenv("HAPANELD_GUARD_TEST_PARENT", ROOT "/guard", 1);
    setenv("HAPANELD_BACKLIGHT_DIR", ROOT "/backlight", 1);
}

int main(void) {
    const char *factor = getenv("HELPER_CHURN_FACTOR");
    int rounds = ROUNDS * (factor ? atoi(factor) : 1);
    if (rounds < 4) return 2;
    shared = mmap(NULL, sizeof *shared, PROT_READ | PROT_WRITE, MAP_SHARED | MAP_ANONYMOUS, -1, 0);
    static long (*levels)[GAUGES]; // static, so the leak check in the forked daemon still sees it in use
    levels = calloc((size_t)rounds + WARM_UP, sizeof *levels);
    if (shared == MAP_FAILED || !levels) return 2;
    test_uid = geteuid();
    signal(SIGPIPE, SIG_IGN);
    prctl(PR_SET_CHILD_SUBREAPER, 1);
    prepare();
    int ready[2];
    if (pipe2(ready, O_CLOEXEC)) return 2;
    start_daemon();
    for (int i = 0; i < 1000 && entries_in("/proc/%d/fd") >= 0; i++) { // until the listener is bound
        char table[1 << 16];
        int unix_table = open("/proc/net/unix", O_RDONLY | O_CLOEXEC);
        size_t used = 0;
        int bound = 0;
        for (ssize_t n; !bound && (n = read(unix_table, table + used, sizeof table - 1 - used)) > 0; ) {
            table[used + (size_t)n] = '\0';
            bound = strstr(table, "@" SOCK_NAME) != NULL;
        }
        close(unix_table);
        if (bound) break;
        usleep(5000);
    }
    silent_client();
    int round = 0;
    for (; round < rounds + WARM_UP && failures < 10; round++) {
        long *level = levels[round];
        int stalled = dial(); // a log viewer that never reads
        put(stalled, "LOGCAT\n");
        every_command(NORMAL);
        one_long_connection();
        broken_requests();
        uploads();
        vanishing_clients();
        every_command(FAILS + round % 4);
        close(stalled);
        settle(level);
        level[SUBSCRIBER_SLOTS] = subscribers();
        settle(level);
        level[SLOTS] = full_house();
        sample(level);
    }
    if (round < rounds + WARM_UP) rounds = round - WARM_UP < 4 ? 4 : round - WARM_UP; // stopped early
    for (size_t i = 0; i < COMMAND_COUNT; i++)
        if (!commands[i].hits) FAIL("%s never answered '%s'", commands[i].request, commands[i].reply);
    if (!installed) FAIL("no upload was installed");
    for (int gauge = 0; gauge < GAUGES; gauge++) {
#ifdef __SANITIZE_ADDRESS__
        if (gauge == HEAP || gauge == MEMORY) continue; // the sanitizer owns the heap and reports leaks itself
#endif
        long first = median(levels, gauge, WARM_UP, rounds / 4);
        long last = median(levels, gauge, WARM_UP + rounds - rounds / 4, rounds / 4);
        printf("churn %s: climb=%ld over %d rounds [%ld -> %ld]\n", gauges[gauge].name, last - first, rounds, first, last);
        if (last - first > gauges[gauge].allowance) FAIL("%s climb by %ld", gauges[gauge].name, last - first);
    }
    atomic_store(&shared->stop, 1);
    close(dial());
    int status = -1;
    if (waitpid(daemon_pid, &status, 0) != daemon_pid || status) FAIL("the daemon ended with status %d", status);
    if (failures) return 1;
    puts("HELPER CHURN OK");
    return 0;
}
