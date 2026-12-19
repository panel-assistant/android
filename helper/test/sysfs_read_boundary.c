// Exercise real dispatch with a private sysfs-shaped tree and targeted syscall failures. This source
// also compiles with the pre-feature core: new positive replies fail without requiring a new API.
#define _GNU_SOURCE
#include <dirent.h>
#include <errno.h>
#include <fcntl.h>
#include <ftw.h>
#include <stdarg.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/socket.h>
#include <sys/stat.h>
#include <unistd.h>
#include "dispatch.h"
#include "sysexec_stub.h"

#ifndef SYSFS_READ_CLASS_ROOT
#error "SYSFS_READ_CLASS_ROOT must name the private fixture"
#endif

static int failures, scan_error, scan_seen, access_error, access_calls, access_bad, write_opens;
static const char *scan_error_after;
static int dm_slaves_opens;
static const char *read_error_suffix;
static const char *read_short_suffix, *read_interrupt_suffix;
static int read_after_data, read_seen, read_interrupted;
static size_t read_short_size = 1;
static int gpio_open_error;
#define CHECK(c, text) do { if (!(c)) { printf("FAIL: %s (%s:%d)\n", text, __FILE__, __LINE__); failures++; } } while (0)

static int own_fd(int fd, const char *suffix) {
    char link[64], path[1024];
    snprintf(link, sizeof link, "/proc/self/fd/%d", fd);
    ssize_t n = readlink(link, path, sizeof path - 1);
    if (n < 0) return 0;
    path[n] = 0;
    size_t root = strlen(SYSFS_READ_CLASS_ROOT), tail = strlen(suffix);
    return !strncmp(path, SYSFS_READ_CLASS_ROOT, root) && path[root] == '/' &&
        (size_t)n >= tail && !strcmp(path + n - tail, suffix);
}

ssize_t __real_read(int fd, void *buffer, size_t size);
ssize_t __wrap_read(int fd, void *buffer, size_t size) {
    if (read_interrupt_suffix && !read_interrupted && own_fd(fd, read_interrupt_suffix)) {
        read_interrupted = 1; errno = EINTR; return -1;
    }
    if (read_error_suffix && own_fd(fd, read_error_suffix) && (!read_after_data || read_seen++)) {
        errno = EIO; return -1;
    }
    if (read_short_suffix && own_fd(fd, read_short_suffix) && size > read_short_size) size = read_short_size;
    return __real_read(fd, buffer, size);
}
ssize_t __wrap___read_chk(int fd, void *buffer, size_t size, size_t capacity) {
    if (size > capacity) abort();
    return __wrap_read(fd, buffer, size);
}

struct dirent *__real_readdir(DIR *dir);
struct dirent *__wrap_readdir(DIR *dir) {
    if (scan_error && scan_seen) { scan_error = 0; errno = EIO; return NULL; }
    struct dirent *entry = __real_readdir(dir);
    const char *trigger = scan_error_after ? scan_error_after : "relay1";
    if (scan_error && entry && !strcmp(entry->d_name, trigger)) scan_seen = 1;
    return entry;
}

int __real_faccessat(int dirfd, const char *path, int mode, int flags);
int __wrap_faccessat(int dirfd, const char *path, int mode, int flags) {
    access_calls++;
    if (strcmp(path, "value") || mode != W_OK || flags != 0) access_bad++;
    if (access_error) { errno = access_error; return -1; }
    return __real_faccessat(dirfd, path, mode, flags);
}

int __real_openat(int dirfd, const char *path, int flags, ...);
int __wrap_openat(int dirfd, const char *path, int flags, ...) {
    mode_t mode = 0;
    if ((flags & O_CREAT) || (flags & O_TMPFILE) == O_TMPFILE) {
        va_list ap; va_start(ap, flags); mode = (mode_t)va_arg(ap, int); va_end(ap);
    }
    if (flags & (O_WRONLY | O_RDWR)) { write_opens++; errno = EPERM; return -1; }
    return __real_openat(dirfd, path, flags, mode);
}
int __real_open(const char *path, int flags, ...);
int __wrap_open(const char *path, int flags, ...) {
    mode_t mode = 0;
    if ((flags & O_CREAT) || (flags & O_TMPFILE) == O_TMPFILE) {
        va_list ap; va_start(ap, flags); mode = (mode_t)va_arg(ap, int); va_end(ap);
    }
    if (gpio_open_error && !strcmp(path, SYSFS_READ_CLASS_ROOT "/gpio/gpio147")) {
        errno = gpio_open_error; return -1;
    }
    size_t blen = strlen(SYSFS_READ_BLOCK_ROOT);
    if (!strncmp(path, SYSFS_READ_BLOCK_ROOT "/", blen + 1) && strstr(path + blen + 1, "/slaves")) {
        dm_slaves_opens++;
    }
    return __real_open(path, flags, mode);
}

static int remove_entry(const char *path, const struct stat *st, int type, struct FTW *f) {
    (void)st; (void)type; (void)f; return remove(path);
}
static void clean(void) { (void)nftw(SYSFS_READ_CLASS_ROOT, remove_entry, 32, FTW_DEPTH | FTW_PHYS); }
static void bytes(const char *path, const void *data, size_t length) {
    int fd = open(path, O_CREAT | O_TRUNC | O_WRONLY | O_CLOEXEC, 0600);
    CHECK(fd >= 0, "Sysfs read fixture file opens");
    if (fd >= 0) {
        CHECK(write(fd, data, length) == (ssize_t)length, "Sysfs read fixture file writes");
        CHECK(close(fd) == 0, "Sysfs read fixture file closes");
    }
}
static void text(const char *path, const char *value) { bytes(path, value, strlen(value)); }
static void directory(const char *path) { CHECK(mkdir(path, 0700) == 0, "Sysfs read fixture directory opens"); }
static void setup(void) {
    scan_error = scan_seen = access_error = access_calls = access_bad = write_opens = 0;
    scan_error_after = NULL;
    dm_slaves_opens = 0;
    read_error_suffix = read_short_suffix = read_interrupt_suffix = NULL;
    read_after_data = read_seen = read_interrupted = 0;
    read_short_size = 1; gpio_open_error = 0;
    clean(); directory(SYSFS_READ_CLASS_ROOT); directory(SYSFS_READ_CLASS_ROOT "/gpio");
    text(SYSFS_READ_CLASS_ROOT "/gpio/export", "not-exported\n");
    sysexec_stub_reset();
}
static void command_sized(const char *line, char *out, size_t cap) {
    int pair[2]; CHECK(socketpair(AF_UNIX, SOCK_STREAM, 0, pair) == 0, "Sysfs read dispatch socket opens");
    conn_ctx ctx = { .fd = pair[0] }; char input[256]; snprintf(input, sizeof input, "%s", line);
    dispatch(&ctx, input); shutdown(pair[0], SHUT_WR);
    size_t used = 0;
    while (used + 1 < cap) {
        ssize_t n = read(pair[1], out + used, cap - 1 - used);
        if (n <= 0) break;
        used += (size_t)n;
    }
    out[used] = 0; close(pair[0]); close(pair[1]);
}
static void command(const char *line, char out[128]) { command_sized(line, out, 128); }
static void expect(const char *request, const char *response, const char *assertion) {
    char out[128]; command(request, out); CHECK(!strcmp(out, response), assertion);
    CHECK(strlen(out) <= 64, "Sysfs read frames stay inside the exact wire bound");
}
static void expect_emmc(const char *request, const char *response, const char *assertion) {
    char out[512]; command_sized(request, out, sizeof out);
    if (strcmp(out, response) != 0) {
        printf("EMMCSTAT MISMATCH: expected '%s' got '%s'\n", response, out);
    }
    CHECK(!strcmp(out, response), assertion);
    CHECK(strlen(out) < 384, "EMMCSTAT frames stay inside the exact wire bound");
}
static void gpio(void) {
    directory(SYSFS_READ_CLASS_ROOT "/gpio/gpio147");
    text(SYSFS_READ_CLASS_ROOT "/gpio/gpio147/value", "0\n");
    text(SYSFS_READ_CLASS_ROOT "/gpio/gpio147/direction", "out\n");
    text(SYSFS_READ_CLASS_ROOT "/gpio/gpio147/edge", "rising\n");
}

static void admission(void) {
    setup();
    expect("PING", "OK\n", "Sysfs read pre-feature PING control stays green");
    const char *bad[] = { "RELAYREAD", "RELAYREAD RELAY", "RELAYREAD relay COUNT",
        "RELAYREAD OTHER COUNT", "RELAYREAD RELAY count", "RELAYREAD RELAY 0",
        "RELAYREAD RELAY 17", "RELAYREAD RELAY 01", "RELAYREAD RELAY +1",
        "RELAYREAD RELAY  1", "RELAYREAD RELAY 1 extra", "RELAYREAD RELAY COUNT ",
        "RELAYREAD RELAY /proc", "GPIOREAD", "GPIOREAD -1", "GPIOREAD +1", "GPIOREAD 00",
        "GPIOREAD 65536", "GPIOREAD 99999999999999999999", "GPIOREAD 1 extra", "GPIOREAD 1 ",
        "GPIOREAD ../1", "GPIOREAD 1\nPING" };
    for (size_t i = 0; i < sizeof bad / sizeof bad[0]; i++)
        expect(bad[i], "ERR\n", "Sysfs read rejects unsupported selectors and noncanonical arguments");
    CHECK(access_calls == 0 && !write_opens && sysexec_stub_count_run("") == 0 &&
        sysexec_stub_count_argv_calls() == 0, "Sysfs read invalid requests have no hardware effects");
}

static void relay_topology(void) {
    setup();
    expect("RELAYREAD RELAY COUNT", "RELAYREAD RELAY COUNT=0\n", "Relay read known missing class is zero topology");
    directory(SYSFS_READ_CLASS_ROOT "/relay");
    text(SYSFS_READ_CLASS_ROOT "/relay/relay2", "1\n");
    expect("RELAYREAD RELAY COUNT", "RELAYREAD RELAY COUNT=0\n", "Relay read count starts at relay1 rather than counting arbitrary names");
    text(SYSFS_READ_CLASS_ROOT "/relay/relay1", "broken\n");
    text(SYSFS_READ_CLASS_ROOT "/relay/relay4", "1\n");
    expect("RELAYREAD RELAY COUNT", "RELAYREAD RELAY COUNT=2\n", "Relay read contiguous topology does not depend on scalar readability");
    CHECK(symlink("relay", SYSFS_READ_CLASS_ROOT "/st_relay") == 0, "Relay class alias fixture links");
    CHECK(symlink("st_relay", SYSFS_READ_CLASS_ROOT "/strelay") == 0, "Relay class second alias fixture links");
    expect("RELAYREAD ST_RELAY COUNT", "RELAYREAD ST_RELAY COUNT=2\n", "Relay read supports vendor class directory symlinks");
    expect("RELAYREAD STRELAY 2", "RELAYREAD STRELAY RELAY=2 VALUE=1\n", "Relay read echoes the exact class and relay selector");
    scan_error = 1; scan_seen = 0;
    expect("RELAYREAD RELAY COUNT", "RELAYREAD RELAY COUNT=?\n", "Relay read incomplete directory scan never proves a partial count");
    scan_error = scan_seen = 0;
    unlink(SYSFS_READ_CLASS_ROOT "/strelay");
    CHECK(symlink("missing-target", SYSFS_READ_CLASS_ROOT "/strelay") == 0, "Relay dangling class fixture links");
    expect("RELAYREAD STRELAY COUNT", "RELAYREAD STRELAY COUNT=?\n", "Relay read dangling class alias remains unknown rather than absent");
    unlink(SYSFS_READ_CLASS_ROOT "/strelay"); text(SYSFS_READ_CLASS_ROOT "/strelay", "not-directory\n");
    expect("RELAYREAD STRELAY COUNT", "RELAYREAD STRELAY COUNT=?\n", "Relay read non-directory class remains unknown rather than absent");
    for (unsigned i = 1; i <= 16; i++) {
        char path[1024]; snprintf(path, sizeof path, "%s/relay/relay%u", SYSFS_READ_CLASS_ROOT, i); text(path, "0\n");
    }
    expect("RELAYREAD RELAY COUNT", "RELAYREAD RELAY COUNT=16\n", "Relay read accepts exactly sixteen contiguous names");
    text(SYSFS_READ_CLASS_ROOT "/relay/relay17", "0\n");
    expect("RELAYREAD RELAY COUNT", "RELAYREAD RELAY COUNT=?\n", "Relay read unsupported seventeenth contiguous name cannot be clamped");
}

static void relay_scan_bound(void) {
    setup(); directory(SYSFS_READ_CLASS_ROOT "/relay");
    text(SYSFS_READ_CLASS_ROOT "/relay/relay1", "1\n");
    for (unsigned i = 0; i < 253; i++) {
        char path[1024]; snprintf(path, sizeof path, "%s/relay/other%u", SYSFS_READ_CLASS_ROOT, i); text(path, "");
    }
    expect("RELAYREAD RELAY COUNT", "RELAYREAD RELAY COUNT=1\n", "Relay read exact directory entry bound remains authoritative");
    text(SYSFS_READ_CLASS_ROOT "/relay/overflow", "");
    expect("RELAYREAD RELAY COUNT", "RELAYREAD RELAY COUNT=?\n", "Relay read directory entry overflow remains unknown");
}

static void relay_values(void) {
    setup(); directory(SYSFS_READ_CLASS_ROOT "/relay");
    text(SYSFS_READ_CLASS_ROOT "/relay/relay1", " \t\v\f1\r\n");
    expect("RELAYREAD RELAY 1", "RELAYREAD RELAY RELAY=1 VALUE=1\n", "Relay read normalizes only a complete binary scalar");
    read_short_suffix = read_interrupt_suffix = "/relay1";
    expect("RELAYREAD RELAY 1", "RELAYREAD RELAY RELAY=1 VALUE=1\n", "Relay read retries interruption and assembles short reads before accepting a scalar");
    read_short_suffix = read_interrupt_suffix = NULL;
    text(SYSFS_READ_CLASS_ROOT "/relay/relay1", "0\n");
    expect("RELAYREAD RELAY 1", "RELAYREAD RELAY RELAY=1 VALUE=0\n", "Relay read preserves a measured zero");
    char raw[65]; memset(raw, ' ', sizeof raw); raw[0] = '1'; bytes(SYSFS_READ_CLASS_ROOT "/relay/relay1", raw, 64);
    expect("RELAYREAD RELAY 1", "RELAYREAD RELAY RELAY=1 VALUE=1\n", "Relay read accepts the exact sixty-four-byte scalar bound");
    bytes(SYSFS_READ_CLASS_ROOT "/relay/relay1", raw, 65);
    expect("RELAYREAD RELAY 1", "RELAYREAD RELAY RELAY=1 VALUE=?\n", "Relay read scalar overflow cannot expose a valid prefix");
    const char *bad[] = { "", "11\n", "2\n", "1 junk\n" };
    for (size_t i = 0; i < sizeof bad / sizeof bad[0]; i++) {
        text(SYSFS_READ_CLASS_ROOT "/relay/relay1", bad[i]);
        expect("RELAYREAD RELAY 1", "RELAYREAD RELAY RELAY=1 VALUE=?\n", "Relay read malformed scalar remains unknown");
    }
    const char nul[] = "1\0hidden"; bytes(SYSFS_READ_CLASS_ROOT "/relay/relay1", nul, sizeof nul - 1);
    expect("RELAYREAD RELAY 1", "RELAYREAD RELAY RELAY=1 VALUE=?\n", "Relay read embedded NUL invalidates a valid prefix");
    text(SYSFS_READ_CLASS_ROOT "/relay/relay1", "1\n"); read_error_suffix = "/relay1";
    expect("RELAYREAD RELAY 1", "RELAYREAD RELAY RELAY=1 VALUE=?\n", "Relay read I/O failure never fabricates OFF");
    read_after_data = 1; read_seen = 0;
    read_short_suffix = "/relay1";
    expect("RELAYREAD RELAY 1", "RELAYREAD RELAY RELAY=1 VALUE=?\n", "Relay read later I/O failure invalidates an otherwise valid prefix");
    read_error_suffix = read_short_suffix = NULL; read_after_data = 0;
    expect("RELAYREAD RELAY 16", "RELAYREAD RELAY RELAY=16 VALUE=?\n", "Relay read missing scalar remains unknown");
    unlink(SYSFS_READ_CLASS_ROOT "/relay/relay1");
    CHECK(mkfifo(SYSFS_READ_CLASS_ROOT "/relay/relay1", 0600) == 0, "Relay nonregular scalar fixture opens");
    expect("RELAYREAD RELAY 1", "RELAYREAD RELAY RELAY=1 VALUE=?\n", "Relay read nonregular scalar remains unknown without blocking");
}

static void gpio_values_and_preparation(void) {
    setup(); gpio();
    expect("GPIOREAD 147", "GPIOREAD 147 VALUE=0 PREPARED=1\n", "GPIO read value and already prepared output are independent observations");
    gpio_open_error = EACCES;
    expect("GPIOREAD 147", "GPIOREAD 147 VALUE=? PREPARED=?\n", "GPIO read directory denial cannot prove the value is not writable");
    gpio_open_error = 0;
    CHECK(symlink("gpio147", SYSFS_READ_CLASS_ROOT "/gpio/gpio148") == 0, "GPIO directory alias fixture links");
    expect("GPIOREAD 148", "GPIOREAD 148 VALUE=0 PREPARED=1\n", "GPIO read supports kernel GPIO directory symlinks");
    expect("GPIOREAD 0", "GPIOREAD 0 VALUE=? PREPARED=0\n", "GPIO read unexported zero pin remains a read-only negative preparation");
    expect("GPIOREAD 65535", "GPIOREAD 65535 VALUE=? PREPARED=0\n", "GPIO read accepts its maximum pin without exporting it");
    read_error_suffix = "/value";
    expect("GPIOREAD 147", "GPIOREAD 147 VALUE=? PREPARED=1\n", "GPIO read unavailable value does not erase proven output preparation");
    read_error_suffix = NULL; access_error = EIO;
    expect("GPIOREAD 147", "GPIOREAD 147 VALUE=0 PREPARED=?\n", "GPIO read unexpected access I/O preserves measured value and unknown preparation");
    text(SYSFS_READ_CLASS_ROOT "/gpio/gpio147/direction", "in\n");
    expect("GPIOREAD 147", "GPIOREAD 147 VALUE=0 PREPARED=0\n", "GPIO read known input proves unprepared despite unknown access");
    text(SYSFS_READ_CLASS_ROOT "/gpio/gpio147/direction", "sideways\n");
    access_error = EACCES;
    expect("GPIOREAD 147", "GPIOREAD 147 VALUE=0 PREPARED=0\n", "GPIO read known access denial proves unprepared despite malformed direction");
    const int denied[] = { ENOENT, ENOTDIR, EACCES, EPERM, EROFS };
    text(SYSFS_READ_CLASS_ROOT "/gpio/gpio147/direction", "out\n");
    for (size_t i = 0; i < sizeof denied / sizeof denied[0]; i++) {
        access_error = denied[i];
        expect("GPIOREAD 147", "GPIOREAD 147 VALUE=0 PREPARED=0\n", "GPIO read expected access negatives never claim prepared output");
    }
    access_error = 0; read_error_suffix = "/direction";
    expect("GPIOREAD 147", "GPIOREAD 147 VALUE=0 PREPARED=?\n", "GPIO read direction I/O never fabricates prepared output");
    read_after_data = 1; read_seen = 0; read_short_suffix = "/direction"; read_short_size = 3;
    expect("GPIOREAD 147", "GPIOREAD 147 VALUE=0 PREPARED=?\n", "GPIO read later direction I/O failure invalidates an otherwise valid output prefix");
    read_error_suffix = read_short_suffix = NULL; read_after_data = 0; read_short_size = 1;
    const char *bad[] = { "", "sideways\n", "out junk\n" };
    for (size_t i = 0; i < sizeof bad / sizeof bad[0]; i++) {
        text(SYSFS_READ_CLASS_ROOT "/gpio/gpio147/direction", bad[i]);
        expect("GPIOREAD 147", "GPIOREAD 147 VALUE=0 PREPARED=?\n", "GPIO read malformed direction remains unknown");
    }
    char raw[65]; memset(raw, ' ', sizeof raw); memcpy(raw, "out", 3);
    bytes(SYSFS_READ_CLASS_ROOT "/gpio/gpio147/direction", raw, 64);
    expect("GPIOREAD 147", "GPIOREAD 147 VALUE=0 PREPARED=1\n", "GPIO read accepts the exact direction byte bound");
    bytes(SYSFS_READ_CLASS_ROOT "/gpio/gpio147/direction", raw, 65);
    expect("GPIOREAD 147", "GPIOREAD 147 VALUE=0 PREPARED=?\n", "GPIO read direction overflow cannot prove prepared output");
    const char nul[] = "out\0hidden"; bytes(SYSFS_READ_CLASS_ROOT "/gpio/gpio147/direction", nul, sizeof nul - 1);
    expect("GPIOREAD 147", "GPIOREAD 147 VALUE=0 PREPARED=?\n", "GPIO read direction NUL cannot prove prepared output");
    text(SYSFS_READ_CLASS_ROOT "/gpio/gpio147/direction", "out\n");
    bytes(SYSFS_READ_CLASS_ROOT "/gpio/gpio147/value", nul, sizeof nul - 1);
    expect("GPIOREAD 147", "GPIOREAD 147 VALUE=? PREPARED=1\n", "GPIO read malformed value remains independent from output preparation");
    CHECK(access_calls > 0 && !access_bad && !write_opens && sysexec_stub_count_run("") == 0 &&
        sysexec_stub_count_argv_calls() == 0, "Sysfs read uses only fixed read and writable checks without command or mutation");
}

static void emmcstat_contract(void) {
    setup();
    expect_emmc("EMMCSTAT extra", "ERR\n", "EMMCSTAT rejects unexpected arguments");
    expect_emmc("EMMCSTAT 0", "ERR\n", "EMMCSTAT rejects numeric arguments");
    expect_emmc("EMMCSTAT",
        "EMMCSTAT mmc=? name=? manfid=? life_time=? pre_eol=? data_dev=? fstype=? dirsync=? ext4_life_kb=? ext4_sess_kb=? mmc_wr_sec=?\n",
        "EMMCSTAT reports all unknown when sysfs and mounts are absent");

    // Populate boot0/boot1/rpmb pseudo-devices ahead of mmcblk1 ("mmcblk0boot0" < "mmcblk1")
    // and Android 14 dm-42 ext4 mount.
    directory(SYSFS_READ_BLOCK_ROOT);
    directory(SYSFS_READ_BLOCK_ROOT "/mmcblk0boot0");
    directory(SYSFS_READ_BLOCK_ROOT "/mmcblk0boot0/device");
    text(SYSFS_READ_BLOCK_ROOT "/mmcblk0boot0/device/name", "FAKEBOOT\n");
    text(SYSFS_READ_BLOCK_ROOT "/mmcblk0boot0/device/life_time", "0x01 0x01\n");
    directory(SYSFS_READ_BLOCK_ROOT "/mmcblk0rpmb");
    directory(SYSFS_READ_BLOCK_ROOT "/mmcblk0rpmb/device");
    text(SYSFS_READ_BLOCK_ROOT "/mmcblk0rpmb/device/name", "FAKERPMB\n");
    directory(SYSFS_READ_BLOCK_ROOT "/mmcblk1");
    directory(SYSFS_READ_BLOCK_ROOT "/mmcblk1/device");
    text(SYSFS_READ_BLOCK_ROOT "/mmcblk1/device/name", "CJNB4R\n");
    text(SYSFS_READ_BLOCK_ROOT "/mmcblk1/device/manfid", "0x000015\n");
    text(SYSFS_READ_BLOCK_ROOT "/mmcblk1/device/life_time", "0x01 0x02\n");
    text(SYSFS_READ_BLOCK_ROOT "/mmcblk1/device/pre_eol_info", "0x01\n");
    text(SYSFS_READ_BLOCK_ROOT "/mmcblk1/stat", " 100 20 300 40 50 60 987654 80 0 90 100\n");

    directory(SYSFS_READ_EXT4_ROOT);
    directory(SYSFS_READ_EXT4_ROOT "/dm-42");
    text(SYSFS_READ_EXT4_ROOT "/dm-42/lifetime_write_kbytes", "12345678\n");
    text(SYSFS_READ_EXT4_ROOT "/dm-42/session_write_kbytes", "23456\n");
    text(SYSFS_READ_PROC_MOUNTS,
        "/dev/block/dm-0 / ext4 ro,relatime 0 0\n"
        "/dev/block/dm-42 /data ext4 rw,seclabel,nosuid,nodev,noatime,dirsync,inlinecrypt 0 0\n");

    expect_emmc("EMMCSTAT",
        "EMMCSTAT mmc=mmcblk1 name=CJNB4R manfid=0x000015 life_time=0x01,0x02 pre_eol=0x01 data_dev=dm-42 fstype=ext4 dirsync=1 ext4_life_kb=12345678 ext4_sess_kb=23456 mmc_wr_sec=987654\n",
        "EMMCSTAT reads mmcblk1 (skipping boot0/rpmb) and resolves dm-42 ext4 with dirsync");

    // Kernel 4.4 bare hex pre_eol_info + symlinked by-name/userdata -> mmcblk1p20 + nodirsync.
    text(SYSFS_READ_BLOCK_ROOT "/mmcblk1/device/life_time", "02 03\n");
    text(SYSFS_READ_BLOCK_ROOT "/mmcblk1/device/pre_eol_info", "02\n");
    directory(SYSFS_READ_DEV_BLOCK_ROOT);
    directory(SYSFS_READ_DEV_BLOCK_ROOT "/by-name");
    text(SYSFS_READ_DEV_BLOCK_ROOT "/mmcblk1p20", "");
    CHECK(symlink("../mmcblk1p20", SYSFS_READ_DEV_BLOCK_ROOT "/by-name/userdata") == 0, "userdata symlink fixture links");
    directory(SYSFS_READ_EXT4_ROOT "/mmcblk1p20");
    text(SYSFS_READ_EXT4_ROOT "/mmcblk1p20/lifetime_write_kbytes", "55555\n");
    text(SYSFS_READ_EXT4_ROOT "/mmcblk1p20/session_write_kbytes", "1111\n");
    text(SYSFS_READ_PROC_MOUNTS,
        "/dev/block/by-name/userdata /data ext4 rw,noatime,nodirsync,discard 0 0\n");

    expect_emmc("EMMCSTAT",
        "EMMCSTAT mmc=mmcblk1 name=CJNB4R manfid=0x000015 life_time=02,03 pre_eol=02 data_dev=mmcblk1p20 fstype=ext4 dirsync=0 ext4_life_kb=55555 ext4_sess_kb=1111 mmc_wr_sec=987654\n",
        "EMMCSTAT supports bare hex, symlinked by-name userdata, and exact dirsync option match");

    // f2fs skips /sys/fs/ext4 while preserving JEDEC and block stat sector writes.
    text(SYSFS_READ_PROC_MOUNTS,
        "/dev/block/mmcblk1p20 /data f2fs rw,noatime,discard 0 0\n");
    expect_emmc("EMMCSTAT",
        "EMMCSTAT mmc=mmcblk1 name=CJNB4R manfid=0x000015 life_time=02,03 pre_eol=02 data_dev=mmcblk1p20 fstype=f2fs dirsync=0 ext4_life_kb=? ext4_sess_kb=? mmc_wr_sec=987654\n",
        "EMMCSTAT skips ext4 counters on f2fs while keeping JEDEC and sector write count");

    // Path traversal in /proc/mounts (even targeting a valid block basename) is rejected without resolving ..
    text(SYSFS_READ_DEV_BLOCK_ROOT "/dm-42", "");
    text(SYSFS_READ_PROC_MOUNTS,
        "/dev/block/by-name/../dm-42 /data ext4 rw,noatime 0 0\n");
    expect_emmc("EMMCSTAT",
        "EMMCSTAT mmc=mmcblk1 name=CJNB4R manfid=0x000015 life_time=02,03 pre_eol=02 data_dev=? fstype=ext4 dirsync=0 ext4_life_kb=? ext4_sess_kb=? mmc_wr_sec=987654\n",
        "EMMCSTAT rejects path traversal in /proc/mounts");

    // Missing device/name (or even missing device/ dir) must still report independent stat sectors (e.g. f2fs write-volume fallback).
    CHECK(unlink(SYSFS_READ_BLOCK_ROOT "/mmcblk1/device/name") == 0, "remove device/name fixture");
    text(SYSFS_READ_PROC_MOUNTS,
        "/dev/block/mmcblk1p20 /data f2fs rw,noatime,discard 0 0\n");
    expect_emmc("EMMCSTAT",
        "EMMCSTAT mmc=mmcblk1 name=? manfid=0x000015 life_time=02,03 pre_eol=02 data_dev=mmcblk1p20 fstype=f2fs dirsync=0 ext4_life_kb=? ext4_sess_kb=? mmc_wr_sec=987654\n",
        "EMMCSTAT keeps JEDEC and stat sectors when device/name is absent");

    CHECK(unlink(SYSFS_READ_BLOCK_ROOT "/mmcblk1/device/manfid") == 0, "remove device/manfid fixture");
    CHECK(unlink(SYSFS_READ_BLOCK_ROOT "/mmcblk1/device/life_time") == 0, "remove device/life_time fixture");
    CHECK(unlink(SYSFS_READ_BLOCK_ROOT "/mmcblk1/device/pre_eol_info") == 0, "remove device/pre_eol_info fixture");
    CHECK(rmdir(SYSFS_READ_BLOCK_ROOT "/mmcblk1/device") == 0, "remove device dir fixture");
    expect_emmc("EMMCSTAT",
        "EMMCSTAT mmc=mmcblk1 name=? manfid=? life_time=? pre_eol=? data_dev=mmcblk1p20 fstype=f2fs dirsync=0 ext4_life_kb=? ext4_sess_kb=? mmc_wr_sec=987654\n",
        "EMMCSTAT keeps stat sectors even when device/ directory is absent");

    CHECK(!write_opens && sysexec_stub_count_run("") == 0 && sysexec_stub_count_argv_calls() == 0,
        "EMMCSTAT performs zero write opens and zero command executions");
}

static void emmcstat_device_selection(void) {
    setup();
    directory(SYSFS_READ_BLOCK_ROOT);
    directory(SYSFS_READ_BLOCK_ROOT "/mmcblk0");
    directory(SYSFS_READ_BLOCK_ROOT "/mmcblk0/device");
    text(SYSFS_READ_BLOCK_ROOT "/mmcblk0/device/name", "SD32G\n");
    text(SYSFS_READ_BLOCK_ROOT "/mmcblk0/device/manfid", "0x000003\n");
    text(SYSFS_READ_BLOCK_ROOT "/mmcblk0/stat", "1 2 3 4 5 6 11111 8 0 9 10\n");

    directory(SYSFS_READ_BLOCK_ROOT "/mmcblk1");
    directory(SYSFS_READ_BLOCK_ROOT "/mmcblk1/device");
    text(SYSFS_READ_BLOCK_ROOT "/mmcblk1/device/name", "CJNB4R\n");
    text(SYSFS_READ_BLOCK_ROOT "/mmcblk1/device/manfid", "0x000015\n");
    text(SYSFS_READ_BLOCK_ROOT "/mmcblk1/device/life_time", "0x01 0x02\n");
    text(SYSFS_READ_BLOCK_ROOT "/mmcblk1/device/pre_eol_info", "0x01\n");
    text(SYSFS_READ_BLOCK_ROOT "/mmcblk1/stat", "1 2 3 4 5 6 987654 8 0 9 10\n");

    // 1. Direct /data partition on mmcblk1p20 beats lower-numbered SD card mmcblk0.
    text(SYSFS_READ_PROC_MOUNTS, "/dev/block/mmcblk1p20 /data f2fs rw,noatime 0 0\n");
    expect_emmc("EMMCSTAT",
        "EMMCSTAT mmc=mmcblk1 name=CJNB4R manfid=0x000015 life_time=0x01,0x02 pre_eol=0x01 data_dev=mmcblk1p20 fstype=f2fs dirsync=0 ext4_life_kb=? ext4_sess_kb=? mmc_wr_sec=987654\n",
        "EMMCSTAT picks /data backing mmcblk1 over lower-numbered SD card mmcblk0");

    // 2. Stacked device-mapper slaves (dm-42 -> dm-10 -> mmcblk1p20) resolve /data's backing mmcblk1.
    directory(SYSFS_READ_BLOCK_ROOT "/dm-42");
    directory(SYSFS_READ_BLOCK_ROOT "/dm-42/slaves");
    directory(SYSFS_READ_BLOCK_ROOT "/dm-10");
    directory(SYSFS_READ_BLOCK_ROOT "/dm-10/slaves");
    CHECK(symlink("../../dm-10", SYSFS_READ_BLOCK_ROOT "/dm-42/slaves/dm-10") == 0, "dm-42 -> dm-10 slave links");
    CHECK(symlink("../../mmcblk1", SYSFS_READ_BLOCK_ROOT "/dm-10/slaves/mmcblk1p20") == 0, "dm-10 -> mmcblk1p20 slave links");
    text(SYSFS_READ_PROC_MOUNTS, "/dev/block/dm-42 /data ext4 rw,noatime,dirsync 0 0\n");
    expect_emmc("EMMCSTAT",
        "EMMCSTAT mmc=mmcblk1 name=CJNB4R manfid=0x000015 life_time=0x01,0x02 pre_eol=0x01 data_dev=dm-42 fstype=ext4 dirsync=1 ext4_life_kb=? ext4_sess_kb=? mmc_wr_sec=987654\n",
        "EMMCSTAT resolves stacked dm slaves to pick /data backing mmcblk1 over SD card mmcblk0");

    // 3. /data backing device still wins even when mmcblk0 has life_time and mmcblk1 lacks life_time.
    text(SYSFS_READ_BLOCK_ROOT "/mmcblk0/device/life_time", "0x04 0x05\n");
    CHECK(unlink(SYSFS_READ_BLOCK_ROOT "/mmcblk1/device/life_time") == 0, "remove mmcblk1 life_time fixture");
    expect_emmc("EMMCSTAT",
        "EMMCSTAT mmc=mmcblk1 name=CJNB4R manfid=0x000015 life_time=? pre_eol=0x01 data_dev=dm-42 fstype=ext4 dirsync=1 ext4_life_kb=? ext4_sess_kb=? mmc_wr_sec=987654\n",
        "EMMCSTAT prefers /data backing device even when a lower-numbered device has life_time");

    // 4. Cyclic dm slaves fail soft to life_time preference without reopening already-visited slaves.
    CHECK(unlink(SYSFS_READ_BLOCK_ROOT "/mmcblk0/device/life_time") == 0, "remove mmcblk0 life_time fixture");
    text(SYSFS_READ_BLOCK_ROOT "/mmcblk1/device/life_time", "0x01 0x02\n");
    CHECK(unlink(SYSFS_READ_BLOCK_ROOT "/dm-10/slaves/mmcblk1p20") == 0, "remove dm-10 mmc slave");
    CHECK(symlink("../../dm-42", SYSFS_READ_BLOCK_ROOT "/dm-10/slaves/dm-42") == 0, "create cyclic dm slave");
    dm_slaves_opens = 0;
    expect_emmc("EMMCSTAT",
        "EMMCSTAT mmc=mmcblk1 name=CJNB4R manfid=0x000015 life_time=0x01,0x02 pre_eol=0x01 data_dev=dm-42 fstype=ext4 dirsync=1 ext4_life_kb=? ext4_sess_kb=? mmc_wr_sec=987654\n",
        "EMMCSTAT breaks cyclic dm slaves and falls back to device with life_time");
    CHECK(dm_slaves_opens == 2,
        "EMMCSTAT stops cyclic dm walk on visited check without reopening slaves");

    // 5. Missing /proc/mounts still prefers mmcblk1 with life_time over SD card mmcblk0.
    CHECK(unlink(SYSFS_READ_PROC_MOUNTS) == 0, "remove mounts fixture");
    expect_emmc("EMMCSTAT",
        "EMMCSTAT mmc=mmcblk1 name=CJNB4R manfid=0x000015 life_time=0x01,0x02 pre_eol=0x01 data_dev=? fstype=? dirsync=? ext4_life_kb=? ext4_sess_kb=? mmc_wr_sec=987654\n",
        "EMMCSTAT prefers mmcblk with life_time when /proc/mounts is absent");

    // 5b. Out-of-range JEDEC life_time (0x0c > 0x0b in either byte) on mmcblk0 is rejected; exact 0x0b is accepted.
    text(SYSFS_READ_BLOCK_ROOT "/mmcblk0/device/life_time", "0x0c 0x01\n");
    expect_emmc("EMMCSTAT",
        "EMMCSTAT mmc=mmcblk1 name=CJNB4R manfid=0x000015 life_time=0x01,0x02 pre_eol=0x01 data_dev=? fstype=? dirsync=? ext4_life_kb=? ext4_sess_kb=? mmc_wr_sec=987654\n",
        "EMMCSTAT rejects out-of-range life_time above 0x0b so it cannot outrank valid eMMC");
    text(SYSFS_READ_BLOCK_ROOT "/mmcblk0/device/life_time", "0x01 0x0c\n");
    expect_emmc("EMMCSTAT",
        "EMMCSTAT mmc=mmcblk1 name=CJNB4R manfid=0x000015 life_time=0x01,0x02 pre_eol=0x01 data_dev=? fstype=? dirsync=? ext4_life_kb=? ext4_sess_kb=? mmc_wr_sec=987654\n",
        "EMMCSTAT rejects out-of-range life_time in second byte above 0x0b");
    text(SYSFS_READ_BLOCK_ROOT "/mmcblk0/device/life_time", "0x0b 0x0b\n");
    expect_emmc("EMMCSTAT",
        "EMMCSTAT mmc=mmcblk0 name=SD32G manfid=0x000003 life_time=0x0b,0x0b pre_eol=? data_dev=? fstype=? dirsync=? ext4_life_kb=? ext4_sess_kb=? mmc_wr_sec=11111\n",
        "EMMCSTAT accepts inclusive 0x0b JEDEC life_time upper bound");
    CHECK(unlink(SYSFS_READ_BLOCK_ROOT "/mmcblk0/device/life_time") == 0, "remove mmcblk0 life_time fixture");

    // 6. Ambiguous dm slaves across two physical mmcblk devices fail soft to life_time preference.
    CHECK(unlink(SYSFS_READ_BLOCK_ROOT "/dm-10/slaves/dm-42") == 0, "remove cyclic dm slave");
    CHECK(symlink("../../mmcblk0", SYSFS_READ_BLOCK_ROOT "/dm-10/slaves/mmcblk0p1") == 0, "add mmcblk0 slave");
    CHECK(symlink("../../mmcblk2", SYSFS_READ_BLOCK_ROOT "/dm-10/slaves/mmcblk2p1") == 0, "add mmcblk2 slave");
    text(SYSFS_READ_PROC_MOUNTS, "/dev/block/dm-42 /data ext4 rw,noatime 0 0\n");
    expect_emmc("EMMCSTAT",
        "EMMCSTAT mmc=mmcblk1 name=CJNB4R manfid=0x000015 life_time=0x01,0x02 pre_eol=0x01 data_dev=dm-42 fstype=ext4 dirsync=0 ext4_life_kb=? ext4_sess_kb=? mmc_wr_sec=987654\n",
        "EMMCSTAT falls back to life_time when dm slaves span multiple mmcblk devices");

    // 7. Known /data backing mmcblk that has no readable sysfs fails closed instead of substituting SD card mmcblk0.
    text(SYSFS_READ_PROC_MOUNTS, "/dev/block/mmcblk2p1 /data f2fs rw,noatime 0 0\n");
    expect_emmc("EMMCSTAT",
        "EMMCSTAT mmc=? name=? manfid=? life_time=? pre_eol=? data_dev=mmcblk2p1 fstype=f2fs dirsync=0 ext4_life_kb=? ext4_sess_kb=? mmc_wr_sec=?\n",
        "EMMCSTAT never substitutes an unrelated SD card when /data backing mmcblk is unreadable");

    CHECK(!write_opens && sysexec_stub_count_run("") == 0 && sysexec_stub_count_argv_calls() == 0,
        "EMMCSTAT device selection performs zero write opens and zero command executions");
}

static void emmcstat_ufs_and_dm_rules(void) {
    setup();
    directory(SYSFS_READ_BLOCK_ROOT);
    directory(SYSFS_READ_BLOCK_ROOT "/mmcblk0");
    directory(SYSFS_READ_BLOCK_ROOT "/mmcblk0/device");
    text(SYSFS_READ_BLOCK_ROOT "/mmcblk0/device/name", "SD32G\n");
    text(SYSFS_READ_BLOCK_ROOT "/mmcblk0/device/manfid", "0x000003\n");
    text(SYSFS_READ_BLOCK_ROOT "/mmcblk0/stat", "1 2 3 4 5 6 11111 8 0 9 10\n");

    directory(SYSFS_READ_BLOCK_ROOT "/mmcblk1");
    directory(SYSFS_READ_BLOCK_ROOT "/mmcblk1/device");
    text(SYSFS_READ_BLOCK_ROOT "/mmcblk1/device/name", "CJNB4R\n");
    text(SYSFS_READ_BLOCK_ROOT "/mmcblk1/device/manfid", "0x000015\n");
    text(SYSFS_READ_BLOCK_ROOT "/mmcblk1/device/life_time", "0x01 0x02\n");
    text(SYSFS_READ_BLOCK_ROOT "/mmcblk1/device/pre_eol_info", "0x01\n");
    text(SYSFS_READ_BLOCK_ROOT "/mmcblk1/stat", "1 2 3 4 5 6 987654 8 0 9 10\n");

    // 1. Mixed mmc + dm slaves in one dm directory fail soft to life_time preference instead of accepting mmcblk0.
    directory(SYSFS_READ_BLOCK_ROOT "/dm-42");
    directory(SYSFS_READ_BLOCK_ROOT "/dm-42/slaves");
    directory(SYSFS_READ_BLOCK_ROOT "/dm-10");
    directory(SYSFS_READ_BLOCK_ROOT "/dm-10/slaves");
    CHECK(symlink("../../mmcblk0", SYSFS_READ_BLOCK_ROOT "/dm-42/slaves/mmcblk0p1") == 0, "mixed mmc slave");
    CHECK(symlink("../../dm-10", SYSFS_READ_BLOCK_ROOT "/dm-42/slaves/dm-10") == 0, "mixed dm slave");
    text(SYSFS_READ_PROC_MOUNTS, "/dev/block/dm-42 /data ext4 rw,noatime 0 0\n");
    expect_emmc("EMMCSTAT",
        "EMMCSTAT mmc=mmcblk1 name=CJNB4R manfid=0x000015 life_time=0x01,0x02 pre_eol=0x01 data_dev=dm-42 fstype=ext4 dirsync=0 ext4_life_kb=? ext4_sess_kb=? mmc_wr_sec=987654\n",
        "EMMCSTAT rejects mixed mmc and dm slaves and falls back to life_time preference");

    // 2. Two distinct dm slaves in one directory fail soft regardless of readdir order.
    CHECK(unlink(SYSFS_READ_BLOCK_ROOT "/dm-42/slaves/mmcblk0p1") == 0, "remove mixed mmc slave");
    directory(SYSFS_READ_BLOCK_ROOT "/dm-11");
    directory(SYSFS_READ_BLOCK_ROOT "/dm-11/slaves");
    CHECK(symlink("../../dm-11", SYSFS_READ_BLOCK_ROOT "/dm-42/slaves/dm-11") == 0, "second dm slave");
    CHECK(symlink("../../mmcblk0", SYSFS_READ_BLOCK_ROOT "/dm-10/slaves/mmcblk0p1") == 0, "dm-10 -> mmcblk0p1");
    CHECK(symlink("../../mmcblk0", SYSFS_READ_BLOCK_ROOT "/dm-11/slaves/mmcblk0p1") == 0, "dm-11 -> mmcblk0p1");
    expect_emmc("EMMCSTAT",
        "EMMCSTAT mmc=mmcblk1 name=CJNB4R manfid=0x000015 life_time=0x01,0x02 pre_eol=0x01 data_dev=dm-42 fstype=ext4 dirsync=0 ext4_life_kb=? ext4_sess_kb=? mmc_wr_sec=987654\n",
        "EMMCSTAT rejects two dm slaves and falls back to life_time preference");

    // 3a. Mid-scan readdir EIO inside dm slaves discards partial mmcblk0 and falls back to life_time preference.
    CHECK(unlink(SYSFS_READ_BLOCK_ROOT "/dm-42/slaves/dm-10") == 0, "remove dm-10");
    CHECK(unlink(SYSFS_READ_BLOCK_ROOT "/dm-42/slaves/dm-11") == 0, "remove dm-11");
    CHECK(symlink("../../mmcblk0", SYSFS_READ_BLOCK_ROOT "/dm-42/slaves/mmcblk0p1") == 0, "add mmcblk0p1 for scan error");
    scan_error = 1; scan_seen = 0; scan_error_after = "mmcblk0p1";
    expect_emmc("EMMCSTAT",
        "EMMCSTAT mmc=mmcblk1 name=CJNB4R manfid=0x000015 life_time=0x01,0x02 pre_eol=0x01 data_dev=dm-42 fstype=ext4 dirsync=0 ext4_life_kb=? ext4_sess_kb=? mmc_wr_sec=987654\n",
        "EMMCSTAT discards partial dm slave scan on readdir error");
    scan_error = scan_seen = 0; scan_error_after = NULL;

    // 3b. Exact 256-entry dm slave directory succeeds (254 partitions + . + ..); 257th entry overflows and fails soft.
    for (unsigned i = 2; i <= 254; i++) {
        char link_path[1024];
        snprintf(link_path, sizeof link_path, "%s/dm-42/slaves/mmcblk0p%u", SYSFS_READ_BLOCK_ROOT, i);
        CHECK(symlink("../../mmcblk0", link_path) == 0, "populate dm slave cap fixture");
    }
    expect_emmc("EMMCSTAT",
        "EMMCSTAT mmc=mmcblk0 name=SD32G manfid=0x000003 life_time=? pre_eol=? data_dev=dm-42 fstype=ext4 dirsync=0 ext4_life_kb=? ext4_sess_kb=? mmc_wr_sec=11111\n",
        "EMMCSTAT accepts dm slave directory at exact 256-entry bound");
    CHECK(symlink("../../mmcblk0", SYSFS_READ_BLOCK_ROOT "/dm-42/slaves/mmcblk0p255") == 0, "add 257th dm slave entry");
    expect_emmc("EMMCSTAT",
        "EMMCSTAT mmc=mmcblk1 name=CJNB4R manfid=0x000015 life_time=0x01,0x02 pre_eol=0x01 data_dev=dm-42 fstype=ext4 dirsync=0 ext4_life_kb=? ext4_sess_kb=? mmc_wr_sec=987654\n",
        "EMMCSTAT discards dm slave directory over 256-entry bound");

    // 4. Depth boundary: 4-hop chain (dm-20 -> dm-21 -> dm-22 -> dm-23 -> mmcblk0p1) resolves; 5-hop exceeds cap.
    const char *hops[] = { "dm-19", "dm-20", "dm-21", "dm-22", "dm-23" };
    for (size_t i = 0; i < 5; i++) {
        char dpath[1024], spath[1024];
        snprintf(dpath, sizeof dpath, "%s/%s", SYSFS_READ_BLOCK_ROOT, hops[i]);
        snprintf(spath, sizeof spath, "%s/%s/slaves", SYSFS_READ_BLOCK_ROOT, hops[i]);
        directory(dpath); directory(spath);
    }
    for (size_t i = 0; i < 4; i++) {
        char target[64], lpath[1024];
        snprintf(target, sizeof target, "../../%s", hops[i + 1]);
        snprintf(lpath, sizeof lpath, "%s/%s/slaves/%s", SYSFS_READ_BLOCK_ROOT, hops[i], hops[i + 1]);
        CHECK(symlink(target, lpath) == 0, "link dm depth chain hop");
    }
    CHECK(symlink("../../mmcblk0", SYSFS_READ_BLOCK_ROOT "/dm-23/slaves/mmcblk0p1") == 0, "link depth chain leaf");
    text(SYSFS_READ_PROC_MOUNTS, "/dev/block/dm-20 /data ext4 rw,noatime 0 0\n");
    expect_emmc("EMMCSTAT",
        "EMMCSTAT mmc=mmcblk0 name=SD32G manfid=0x000003 life_time=? pre_eol=? data_dev=dm-20 fstype=ext4 dirsync=0 ext4_life_kb=? ext4_sess_kb=? mmc_wr_sec=11111\n",
        "EMMCSTAT resolves a 4-hop dm slave chain");
    text(SYSFS_READ_PROC_MOUNTS, "/dev/block/dm-19 /data ext4 rw,noatime 0 0\n");
    expect_emmc("EMMCSTAT",
        "EMMCSTAT mmc=mmcblk1 name=CJNB4R manfid=0x000015 life_time=0x01,0x02 pre_eol=0x01 data_dev=dm-19 fstype=ext4 dirsync=0 ext4_life_kb=? ext4_sess_kb=? mmc_wr_sec=987654\n",
        "EMMCSTAT stops dm slave walk past 4 hops and falls back to life_time preference");

    // 5. UFS/sda /data with an SD card present (and even an mmcblk with life_time) never reports the SD card.
    directory(SYSFS_READ_EXT4_ROOT);
    directory(SYSFS_READ_EXT4_ROOT "/sda20");
    text(SYSFS_READ_EXT4_ROOT "/sda20/lifetime_write_kbytes", "777777\n");
    text(SYSFS_READ_EXT4_ROOT "/sda20/session_write_kbytes", "8888\n");
    text(SYSFS_READ_PROC_MOUNTS, "/dev/block/sda20 /data ext4 rw,noatime,dirsync 0 0\n");
    expect_emmc("EMMCSTAT",
        "EMMCSTAT mmc=? name=? manfid=? life_time=? pre_eol=? data_dev=sda20 fstype=ext4 dirsync=1 ext4_life_kb=777777 ext4_sess_kb=8888 mmc_wr_sec=?\n",
        "EMMCSTAT follows direct sda /data ext4 counters without reporting SD card");

    // 5b. Symlinked UFS userdata (by-name/userdata -> sde38) and whole LUN (/dev/block/sda) on f2fs never report SD card.
    directory(SYSFS_READ_DEV_BLOCK_ROOT);
    directory(SYSFS_READ_DEV_BLOCK_ROOT "/by-name");
    text(SYSFS_READ_DEV_BLOCK_ROOT "/sde38", "");
    CHECK(symlink("../sde38", SYSFS_READ_DEV_BLOCK_ROOT "/by-name/userdata") == 0, "UFS userdata symlink fixture");
    text(SYSFS_READ_PROC_MOUNTS, "/dev/block/by-name/userdata /data f2fs rw,noatime 0 0\n");
    expect_emmc("EMMCSTAT",
        "EMMCSTAT mmc=? name=? manfid=? life_time=? pre_eol=? data_dev=sde38 fstype=f2fs dirsync=0 ext4_life_kb=? ext4_sess_kb=? mmc_wr_sec=?\n",
        "EMMCSTAT follows symlinked UFS sde38 /data without reporting SD card");
    text(SYSFS_READ_PROC_MOUNTS, "/dev/block/sda /data f2fs rw,noatime 0 0\n");
    expect_emmc("EMMCSTAT",
        "EMMCSTAT mmc=? name=? manfid=? life_time=? pre_eol=? data_dev=sda fstype=f2fs dirsync=0 ext4_life_kb=? ext4_sess_kb=? mmc_wr_sec=?\n",
        "EMMCSTAT follows whole-disk UFS sda /data without reporting SD card");

    // 5c. Stacked dm over UFS (dm-30 -> dm-31 -> sda20) and multi-LUN UFS dm ({sda20, sdb1}) never report SD card.
    directory(SYSFS_READ_BLOCK_ROOT "/dm-30");
    directory(SYSFS_READ_BLOCK_ROOT "/dm-30/slaves");
    directory(SYSFS_READ_BLOCK_ROOT "/dm-31");
    directory(SYSFS_READ_BLOCK_ROOT "/dm-31/slaves");
    CHECK(symlink("../../dm-31", SYSFS_READ_BLOCK_ROOT "/dm-30/slaves/dm-31") == 0, "dm-30 -> dm-31");
    CHECK(symlink("../../sda", SYSFS_READ_BLOCK_ROOT "/dm-31/slaves/sda20") == 0, "dm-31 -> sda20");
    directory(SYSFS_READ_EXT4_ROOT "/dm-30");
    text(SYSFS_READ_EXT4_ROOT "/dm-30/lifetime_write_kbytes", "444444\n");
    text(SYSFS_READ_EXT4_ROOT "/dm-30/session_write_kbytes", "5555\n");
    text(SYSFS_READ_PROC_MOUNTS, "/dev/block/dm-30 /data ext4 rw,noatime,dirsync 0 0\n");
    expect_emmc("EMMCSTAT",
        "EMMCSTAT mmc=? name=? manfid=? life_time=? pre_eol=? data_dev=dm-30 fstype=ext4 dirsync=1 ext4_life_kb=444444 ext4_sess_kb=5555 mmc_wr_sec=?\n",
        "EMMCSTAT follows stacked dm over UFS sda20 without reporting SD card");
    CHECK(symlink("../../sdb", SYSFS_READ_BLOCK_ROOT "/dm-31/slaves/sdb1") == 0, "dm-31 -> sdb1");
    expect_emmc("EMMCSTAT",
        "EMMCSTAT mmc=? name=? manfid=? life_time=? pre_eol=? data_dev=dm-30 fstype=ext4 dirsync=1 ext4_life_kb=444444 ext4_sess_kb=5555 mmc_wr_sec=?\n",
        "EMMCSTAT treats multi-partition UFS dm slaves as non-MMC without reporting SD card");

    // 5d. Mixed UFS + dm or mixed mmc + UFS slaves fail soft to life_time preference.
    CHECK(unlink(SYSFS_READ_BLOCK_ROOT "/dm-31/slaves/sdb1") == 0, "remove sdb1");
    CHECK(symlink("../../dm-10", SYSFS_READ_BLOCK_ROOT "/dm-31/slaves/dm-10") == 0, "add mixed dm alongside sda20");
    text(SYSFS_READ_PROC_MOUNTS, "/dev/block/dm-31 /data f2fs rw,noatime 0 0\n");
    expect_emmc("EMMCSTAT",
        "EMMCSTAT mmc=mmcblk1 name=CJNB4R manfid=0x000015 life_time=0x01,0x02 pre_eol=0x01 data_dev=dm-31 fstype=f2fs dirsync=0 ext4_life_kb=? ext4_sess_kb=? mmc_wr_sec=987654\n",
        "EMMCSTAT rejects mixed UFS and dm slaves and falls back to life_time preference");
    CHECK(unlink(SYSFS_READ_BLOCK_ROOT "/dm-31/slaves/dm-10") == 0, "remove mixed dm");
    CHECK(symlink("../../mmcblk0", SYSFS_READ_BLOCK_ROOT "/dm-31/slaves/mmcblk0p1") == 0, "add mixed mmc alongside sda20");
    expect_emmc("EMMCSTAT",
        "EMMCSTAT mmc=mmcblk1 name=CJNB4R manfid=0x000015 life_time=0x01,0x02 pre_eol=0x01 data_dev=dm-31 fstype=f2fs dirsync=0 ext4_life_kb=? ext4_sess_kb=? mmc_wr_sec=987654\n",
        "EMMCSTAT rejects mixed mmc and UFS slaves and falls back to life_time preference");

    // 5e. Non-SCSI sd-like tokens (sdcard, sd1, sda12345) are rejected as data_dev.
    const char *bad_sd[] = { "/dev/block/sd /data f2fs rw 0 0\n",
        "/dev/block/sd1 /data f2fs rw 0 0\n",
        "/dev/block/sdcard /data f2fs rw 0 0\n",
        "/dev/block/sda12345 /data f2fs rw 0 0\n" };
    for (size_t i = 0; i < sizeof bad_sd / sizeof bad_sd[0]; i++) {
        text(SYSFS_READ_PROC_MOUNTS, bad_sd[i]);
        expect_emmc("EMMCSTAT",
            "EMMCSTAT mmc=mmcblk1 name=CJNB4R manfid=0x000015 life_time=0x01,0x02 pre_eol=0x01 data_dev=? fstype=f2fs dirsync=0 ext4_life_kb=? ext4_sess_kb=? mmc_wr_sec=987654\n",
            "EMMCSTAT rejects invalid sd-like data_dev tokens");
    }

    CHECK(!write_opens && sysexec_stub_count_run("") == 0 && sysexec_stub_count_argv_calls() == 0,
        "EMMCSTAT UFS and dm rules perform zero write opens and zero command executions");
}

static void emmcstat_hostile_inputs(void) {
    setup();
    directory(SYSFS_READ_BLOCK_ROOT);
    directory(SYSFS_READ_BLOCK_ROOT "/mmcblk1");
    directory(SYSFS_READ_BLOCK_ROOT "/mmcblk1/device");
    text(SYSFS_READ_BLOCK_ROOT "/mmcblk1/device/name", "CJNB4R\n");
    text(SYSFS_READ_BLOCK_ROOT "/mmcblk1/device/manfid", "0x000015\n");
    text(SYSFS_READ_BLOCK_ROOT "/mmcblk1/device/life_time", "0x01 0x02\n");
    text(SYSFS_READ_BLOCK_ROOT "/mmcblk1/device/pre_eol_info", "0x01\n");
    text(SYSFS_READ_BLOCK_ROOT "/mmcblk1/stat", "1 2 3 4 5 6 500 8 0 9 10\n");
    directory(SYSFS_READ_EXT4_ROOT);
    directory(SYSFS_READ_EXT4_ROOT "/dm-42");
    text(SYSFS_READ_EXT4_ROOT "/dm-42/lifetime_write_kbytes", "1000\n");
    text(SYSFS_READ_EXT4_ROOT "/dm-42/session_write_kbytes", "200\n");
    text(SYSFS_READ_PROC_MOUNTS, "/dev/block/dm-42 /data ext4 rw,dirsync 0 0\n");

    // 1. FIFOs at sysfs scalar, stat, ext4 counter, and /proc/mounts fail closed without blocking.
    CHECK(unlink(SYSFS_READ_BLOCK_ROOT "/mmcblk1/device/life_time") == 0, "unlink life_time for fifo");
    CHECK(mkfifo(SYSFS_READ_BLOCK_ROOT "/mmcblk1/device/life_time", 0600) == 0, "mkfifo life_time");
    CHECK(unlink(SYSFS_READ_BLOCK_ROOT "/mmcblk1/stat") == 0, "unlink stat for fifo");
    CHECK(mkfifo(SYSFS_READ_BLOCK_ROOT "/mmcblk1/stat", 0600) == 0, "mkfifo stat");
    CHECK(unlink(SYSFS_READ_EXT4_ROOT "/dm-42/lifetime_write_kbytes") == 0, "unlink ext4 life for fifo");
    CHECK(mkfifo(SYSFS_READ_EXT4_ROOT "/dm-42/lifetime_write_kbytes", 0600) == 0, "mkfifo ext4 life");
    expect_emmc("EMMCSTAT",
        "EMMCSTAT mmc=mmcblk1 name=CJNB4R manfid=0x000015 life_time=? pre_eol=0x01 data_dev=dm-42 fstype=ext4 dirsync=1 ext4_life_kb=? ext4_sess_kb=200 mmc_wr_sec=?\n",
        "EMMCSTAT rejects sysfs and ext4 FIFOs without blocking");

    CHECK(unlink(SYSFS_READ_BLOCK_ROOT "/mmcblk1/device/life_time") == 0, "remove life_time fifo");
    text(SYSFS_READ_BLOCK_ROOT "/mmcblk1/device/life_time", "0x01 0x02\n");
    CHECK(unlink(SYSFS_READ_BLOCK_ROOT "/mmcblk1/stat") == 0, "remove stat fifo");
    text(SYSFS_READ_BLOCK_ROOT "/mmcblk1/stat", "1 2 3 4 5 6 500 8 0 9 10\n");
    CHECK(unlink(SYSFS_READ_EXT4_ROOT "/dm-42/lifetime_write_kbytes") == 0, "remove ext4 life fifo");
    text(SYSFS_READ_EXT4_ROOT "/dm-42/lifetime_write_kbytes", "1000\n");
    CHECK(unlink(SYSFS_READ_PROC_MOUNTS) == 0, "unlink mounts for fifo");
    CHECK(mkfifo(SYSFS_READ_PROC_MOUNTS, 0600) == 0, "mkfifo mounts");
    expect_emmc("EMMCSTAT",
        "EMMCSTAT mmc=mmcblk1 name=CJNB4R manfid=0x000015 life_time=0x01,0x02 pre_eol=0x01 data_dev=? fstype=? dirsync=? ext4_life_kb=? ext4_sess_kb=? mmc_wr_sec=500\n",
        "EMMCSTAT rejects /proc/mounts FIFO without blocking");
    CHECK(unlink(SYSFS_READ_PROC_MOUNTS) == 0, "remove mounts fifo");
    text(SYSFS_READ_PROC_MOUNTS, "/dev/block/dm-42 /data ext4 rw,dirsync 0 0\n");

    // 2. Oversized files: exact 64 B scalar and 256 B stat succeed; +1 byte fails closed.
    char scalar_raw[65];
    memset(scalar_raw, ' ', sizeof scalar_raw);
    memcpy(scalar_raw, "0x01 0x02", 9);
    bytes(SYSFS_READ_BLOCK_ROOT "/mmcblk1/device/life_time", scalar_raw, 64);
    char stat_raw[257];
    memset(stat_raw, ' ', sizeof stat_raw);
    memcpy(stat_raw, "1 2 3 4 5 6 500 8 0 9 10", 24);
    bytes(SYSFS_READ_BLOCK_ROOT "/mmcblk1/stat", stat_raw, 256);
    expect_emmc("EMMCSTAT",
        "EMMCSTAT mmc=mmcblk1 name=CJNB4R manfid=0x000015 life_time=0x01,0x02 pre_eol=0x01 data_dev=dm-42 fstype=ext4 dirsync=1 ext4_life_kb=1000 ext4_sess_kb=200 mmc_wr_sec=500\n",
        "EMMCSTAT accepts exact 64-byte scalar and 256-byte stat bounds");

    bytes(SYSFS_READ_BLOCK_ROOT "/mmcblk1/device/life_time", scalar_raw, 65);
    bytes(SYSFS_READ_BLOCK_ROOT "/mmcblk1/stat", stat_raw, 257);
    memset(scalar_raw, ' ', sizeof scalar_raw);
    memcpy(scalar_raw, "1000", 4);
    bytes(SYSFS_READ_EXT4_ROOT "/dm-42/lifetime_write_kbytes", scalar_raw, 65);
    expect_emmc("EMMCSTAT",
        "EMMCSTAT mmc=mmcblk1 name=CJNB4R manfid=0x000015 life_time=? pre_eol=0x01 data_dev=dm-42 fstype=ext4 dirsync=1 ext4_life_kb=? ext4_sess_kb=200 mmc_wr_sec=?\n",
        "EMMCSTAT rejects oversized sysfs scalar, stat, and ext4 files");

    text(SYSFS_READ_BLOCK_ROOT "/mmcblk1/device/life_time", "0x01 0x02\n");
    text(SYSFS_READ_BLOCK_ROOT "/mmcblk1/stat", "1 2 3 4 5 6 500 8 0 9 10\n");
    text(SYSFS_READ_EXT4_ROOT "/dm-42/lifetime_write_kbytes", "1000\n");

    // 3. Embedded NUL bytes invalidate valid prefixes in sysfs, stat, ext4, and /proc/mounts.
    const char nul_life[] = "0x01 0x02\0hidden";
    const char nul_stat[] = "1 2 3 4 5 6 500\0hidden";
    const char nul_sess[] = "200\0hidden";
    bytes(SYSFS_READ_BLOCK_ROOT "/mmcblk1/device/life_time", nul_life, sizeof nul_life - 1);
    bytes(SYSFS_READ_BLOCK_ROOT "/mmcblk1/stat", nul_stat, sizeof nul_stat - 1);
    bytes(SYSFS_READ_EXT4_ROOT "/dm-42/session_write_kbytes", nul_sess, sizeof nul_sess - 1);
    expect_emmc("EMMCSTAT",
        "EMMCSTAT mmc=mmcblk1 name=CJNB4R manfid=0x000015 life_time=? pre_eol=0x01 data_dev=dm-42 fstype=ext4 dirsync=1 ext4_life_kb=1000 ext4_sess_kb=? mmc_wr_sec=?\n",
        "EMMCSTAT rejects embedded NUL bytes in sysfs, stat, and ext4 files");

    text(SYSFS_READ_BLOCK_ROOT "/mmcblk1/device/life_time", "0x01 0x02\n");
    text(SYSFS_READ_BLOCK_ROOT "/mmcblk1/stat", "1 2 3 4 5 6 500 8 0 9 10\n");
    text(SYSFS_READ_EXT4_ROOT "/dm-42/session_write_kbytes", "200\n");
    const char nul_mounts[] = "/dev/block/dm-42 /data ext4 rw,dirsync 0 0\n\0hidden";
    bytes(SYSFS_READ_PROC_MOUNTS, nul_mounts, sizeof nul_mounts - 1);
    expect_emmc("EMMCSTAT",
        "EMMCSTAT mmc=mmcblk1 name=CJNB4R manfid=0x000015 life_time=0x01,0x02 pre_eol=0x01 data_dev=? fstype=? dirsync=? ext4_life_kb=? ext4_sess_kb=? mmc_wr_sec=500\n",
        "EMMCSTAT rejects embedded NUL bytes in /proc/mounts");
    text(SYSFS_READ_PROC_MOUNTS, "/dev/block/dm-42 /data ext4 rw,dirsync 0 0\n");

    // 4. Counters at exact UINT64_MAX succeed; 2^64 (UINT64_MAX + 1) and wider overflows fail closed.
    text(SYSFS_READ_BLOCK_ROOT "/mmcblk1/stat", "1 2 3 4 5 6 18446744073709551615 8 0 9 10\n");
    text(SYSFS_READ_EXT4_ROOT "/dm-42/lifetime_write_kbytes", "18446744073709551615\n");
    text(SYSFS_READ_EXT4_ROOT "/dm-42/session_write_kbytes", "18446744073709551615\n");
    expect_emmc("EMMCSTAT",
        "EMMCSTAT mmc=mmcblk1 name=CJNB4R manfid=0x000015 life_time=0x01,0x02 pre_eol=0x01 data_dev=dm-42 fstype=ext4 dirsync=1 ext4_life_kb=18446744073709551615 ext4_sess_kb=18446744073709551615 mmc_wr_sec=18446744073709551615\n",
        "EMMCSTAT accepts counters at exact UINT64_MAX");

    text(SYSFS_READ_BLOCK_ROOT "/mmcblk1/stat", "1 2 3 4 5 6 18446744073709551616 8 0 9 10\n");
    text(SYSFS_READ_EXT4_ROOT "/dm-42/lifetime_write_kbytes", "18446744073709551616\n");
    text(SYSFS_READ_EXT4_ROOT "/dm-42/session_write_kbytes", "99999999999999999999\n");
    expect_emmc("EMMCSTAT",
        "EMMCSTAT mmc=mmcblk1 name=CJNB4R manfid=0x000015 life_time=0x01,0x02 pre_eol=0x01 data_dev=dm-42 fstype=ext4 dirsync=1 ext4_life_kb=? ext4_sess_kb=? mmc_wr_sec=?\n",
        "EMMCSTAT rejects counters at or past 2^64");

    text(SYSFS_READ_BLOCK_ROOT "/mmcblk1/stat", "1 2 3 4 5 6 500 8 0 9 10\n");
    text(SYSFS_READ_EXT4_ROOT "/dm-42/lifetime_write_kbytes", "1000\n");
    text(SYSFS_READ_EXT4_ROOT "/dm-42/session_write_kbytes", "200\n");

    // 5. /proc/mounts at exact 64 KiB succeeds; 64 KiB + 1 byte fails closed.
    const char head[] = "/dev/block/dm-42 /data ext4 rw,dirsync 0 0\n";
    char *big_mounts = malloc(65537u);
    CHECK(big_mounts != NULL, "allocate 64 KiB + 1 mounts fixture");
    if (big_mounts) {
        size_t hlen = strlen(head);
        memcpy(big_mounts, head, hlen);
        memset(big_mounts + hlen, ' ', 65537u - hlen);
        big_mounts[65535] = '\n';
        bytes(SYSFS_READ_PROC_MOUNTS, big_mounts, 65536u);
        expect_emmc("EMMCSTAT",
            "EMMCSTAT mmc=mmcblk1 name=CJNB4R manfid=0x000015 life_time=0x01,0x02 pre_eol=0x01 data_dev=dm-42 fstype=ext4 dirsync=1 ext4_life_kb=1000 ext4_sess_kb=200 mmc_wr_sec=500\n",
            "EMMCSTAT accepts /proc/mounts at exact 64 KiB bound");

        big_mounts[65536] = '\n';
        bytes(SYSFS_READ_PROC_MOUNTS, big_mounts, 65537u);
        expect_emmc("EMMCSTAT",
            "EMMCSTAT mmc=mmcblk1 name=CJNB4R manfid=0x000015 life_time=0x01,0x02 pre_eol=0x01 data_dev=? fstype=? dirsync=? ext4_life_kb=? ext4_sess_kb=? mmc_wr_sec=500\n",
            "EMMCSTAT rejects /proc/mounts over 64 KiB");
        free(big_mounts);
    }

    CHECK(!write_opens && sysexec_stub_count_run("") == 0 && sysexec_stub_count_argv_calls() == 0,
        "EMMCSTAT hostile inputs perform zero write opens and zero command executions");
}

int main(void) {
    admission(); relay_topology(); relay_scan_bound(); relay_values(); gpio_values_and_preparation();
    emmcstat_contract(); emmcstat_device_selection(); emmcstat_ufs_and_dm_rules(); emmcstat_hostile_inputs();
    clean();
    if (failures) return 1;
    puts("SYSFS READ BOUNDARY OK"); return 0;
}
