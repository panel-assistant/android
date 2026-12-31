#define _GNU_SOURCE
#include "zigbee_vendor.h"
#include "sha256.h"

#include <arpa/inet.h>
#include <dirent.h>
#include <errno.h>
#include <fcntl.h>
#include <limits.h>
#include <netinet/in.h>
#include <poll.h>
#include <signal.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <strings.h>
#include <sys/file.h>
#include <sys/socket.h>
#include <sys/stat.h>
#include <sys/statfs.h>
#include <linux/magic.h>
#include <sys/statvfs.h>
#include <sys/syscall.h>
#include <sys/wait.h>
#include <time.h>
#include <unistd.h>

#if defined(ZB_VENDOR_FIXTURE_ROOT) && (!defined(HAPANELD_TEST) || defined(__ANDROID__))
#error Zigbee fixture layouts may only be built into native tests
#endif

#define SONOFF_DIR "/vendor/bin/siliconlabs_host"
#define SONOFF_SH "/system/bin/sh"
#define ROLE_COUNT 3
#define ALL_ROLES ((1u << ROLE_COUNT) - 1u)
#define PROC_SCAN_LIMIT 8192u
#define SCRIPT_LIMIT (64u * 1024u)
#define IMAGE_LIMIT (2u * 1024u * 1024u)
#define LIBRARY_LIMIT (4u * 1024u * 1024u)
#define ROLE_ARGV_SIZE 4
#define OPERATION_MS 1000
#define STOCK_BROKER_READY_MS 2500
#define QUIESCE_TERM_GRACE_MS 1500
#define QUIESCE_KILL_WAIT_MS 500
#define PAUSE_SLEEP_MAX_MS 55000

struct footprint_file {
    const char *name;
    const char *sha256;
};

// Sonoff firmware 1.11.0: the launch scripts and their sourced inputs.
static const struct footprint_file sonoff_111_footprint[] = {
    { "run_guard_process.sh", "3d3b8df868b01938a7f0043bf5b0460bdfebbbf77e1a27d92bd6a4346722e78e" },
    { "guard_process.sh", "63a3a1cbb126ec8ae11226d3a5149a362c94e48af20b2643a056b4344f8a266e" },
    { "pm_config.sh", "a6345ea958262882ef9bbf013740f174fbfb065055f87cfe1381c04ae2e89b09" },
    { "pm_utils.sh", "9a546418a7abf7e6721363cab52b055a03ab78d2f0ed7029f281422e2487d488" },
    { "run_zgateway.sh", "2d2b72574f9cf6b4aefe549defbfb6bb7bbf28fc32b70e6d8ba934c2cba1f461" },
    { "run_mosquitto.sh", "7216ec53a9792c9e8d0bcaa5cbd12287dcea0316f68cfc6831c5622a81b20877" },
    { "run.sh", "4a2507aaac3c682d72ce218685e05d73b4b16a37e4faedbfdcfefec7f14e3d70" },
    { "package_version", "79f1808be98e70e44dfaaeede8a4826bf31114457834c465b8554d3427f5f75b" },
    { NULL, NULL },
};

// Sonoff firmware 2.3.0: run.sh invokes the guard without an intermediate wrapper.
static const struct footprint_file sonoff_230_footprint[] = {
    { "run.sh", "405ddb99df69dab0cbeace2b1672a160cc6a58bec0e634e00eeac67bad3ad6e0" },
    { "guard_process.sh", "3ae322c999b46738e11765713aee153ed513205b88dcf82bc0b69c928f05f76e" },
    { "mosquitto.conf", "4ac0c39853d047efd5a8f4e0e3ddb5b0540e42abe498be88e60e6f86ffa9aa88" },
    { NULL, NULL },
};

struct stock_launch {
    const char *argv[ROLE_COUNT][ROLE_ARGV_SIZE];
    const char *image_sha256[ROLE_COUNT];
    const char *const *env;
    const struct footprint_file *libraries;
};

static const struct footprint_file sonoff_230_libraries[] = {
    { "libcrypto.so.1.1", "a32738ae14bb9ed5f0f51c6cc9c680cb92881a7e9b72d4319be87c676b351c40" },
    { "libssl.so.1.1", "988ed252da92e317844e62f3db12e579cf0b709ca77244e8b8795ad9f4a1a005" },
    { "libfreezgb.so", "a8dbba0dbfd5a69cc89b5861cd6464f1c3cede1fadd0f6a69f1f8316241bcf54" },
    { "libmosquitto.so.1", "13975e3b0190127b2525fc590eed3f580042dc900aff419c0362223581d2f9ee" },
    { NULL, NULL },
};

static const char *const sonoff_230_env[] = {
    "PATH=/sbin:/system/sbin:/system/bin:/system/xbin:/vendor/bin:/vendor/xbin:/opt/ember-host/bin:/lgw/sbin",
    "LD_LIBRARY_PATH=" SONOFF_DIR "/:",
    NULL,
};

static const struct stock_launch sonoff_230_launch = {
    .argv = {
        [ZB_VENDOR_GUARD] = { "sh", SONOFF_DIR "/guard_process.sh" },
        [ZB_VENDOR_GATEWAY] = { SONOFF_DIR "/zgateway" },
        [ZB_VENDOR_BROKER] = { SONOFF_DIR "/mosquitto", "-c", SONOFF_DIR "/mosquitto.conf" },
    },
    .image_sha256 = {
        [ZB_VENDOR_GUARD] = "8f9f2b49824a68b04fee7df3013de3e6806a68869d21d536b57db4c08e031e5c",
        [ZB_VENDOR_GATEWAY] = "26887292e7eac79c2e1a73a127d44312999a816ed487e8c039ecd1cf85c9914a",
        [ZB_VENDOR_BROKER] = "7903334b483ab88a4da8a126dc18a49345b8576ad9e9b08bf784f32c59665ef9",
    },
    .env = sonoff_230_env,
    .libraries = sonoff_230_libraries,
};

struct profile {
    enum zb_vendor_layout layout;
    const char *directory;
    const char *executables[ROLE_COUNT];
    const char *guard_script;
    const struct footprint_file *footprint;
    const struct stock_launch *stock_launch;
    unsigned observation_roles;
    int guard_exit_ms;
    const char *global_pid_config;
    bool qualified;
    bool legacy_pipe_signals;
    bool pause_guard;
};

static const struct profile sonoff_111 = {
    .layout = ZB_VENDOR_SONOFF_111,
    .directory = SONOFF_DIR,
    .executables = { SONOFF_SH, SONOFF_DIR "/zgateway", SONOFF_DIR "/mosquitto" },
    .guard_script = SONOFF_DIR "/guard_process.sh",
    .footprint = sonoff_111_footprint,
    .observation_roles = ALL_ROLES & ~(1u << ZB_VENDOR_BROKER),
};

static const struct profile sonoff_230 = {
    .layout = ZB_VENDOR_SONOFF_230,
    .directory = SONOFF_DIR,
    .executables = { SONOFF_SH, SONOFF_DIR "/zgateway", SONOFF_DIR "/mosquitto" },
    .guard_script = SONOFF_DIR "/guard_process.sh",
    .footprint = sonoff_230_footprint,
    .stock_launch = &sonoff_230_launch,
    .observation_roles = ALL_ROLES,
    // mksh defers SIGTERM while the verified guard waits on a foreground sleep.
    .guard_exit_ms = 65000,
    .global_pid_config = "6d104e9d763258221830a59b602b2e30578ce27f2b822dd1b234eb9fda6d498e",
    .qualified = true,
    .pause_guard = true,
    .legacy_pipe_signals = true,
};

#if defined(ZB_VENDOR_FIXTURE_PAUSE) && !defined(ZB_VENDOR_FIXTURE_ROOT)
#error The pause fixture requires the isolated native fixture root
#endif

#ifdef ZB_VENDOR_FIXTURE_ROOT
static const struct profile fixture = {
    .layout = ZB_VENDOR_FIXTURE,
    .directory = ZB_VENDOR_FIXTURE_ROOT,
    .executables = {
        ZB_VENDOR_FIXTURE_ROOT "/guard",
        ZB_VENDOR_FIXTURE_ROOT "/gateway",
        ZB_VENDOR_FIXTURE_ROOT "/broker",
    },
    .observation_roles = ALL_ROLES,
    .guard_exit_ms = 4500,
#ifdef ZB_VENDOR_FIXTURE_PAUSE
    .pause_guard = true,
#endif
    .qualified = true,
    .legacy_pipe_signals = true,
};
#endif

static const struct profile *const profiles[] = {
#ifdef ZB_VENDOR_FIXTURE_ROOT
    &fixture,
#endif
    &sonoff_111,
    &sonoff_230,
};

static const struct profile *find_profile(enum zb_vendor_layout layout) {
    for (size_t i = 0; i < sizeof profiles / sizeof profiles[0]; i++)
        if (layout == profiles[i]->layout) return profiles[i];
    return NULL;
}

static int fail(int error) {
    errno = error;
    return -1;
}

static bool vanished(int error) {
    return error == ENOENT || error == ESRCH;
}

static int64_t monotonic_ms(void) {
    struct timespec now;
    if (clock_gettime(CLOCK_MONOTONIC, &now)) return -1;
    return (int64_t)now.tv_sec * 1000 + now.tv_nsec / 1000000;
}

static int remaining_ms(int64_t deadline) {
    int64_t now = monotonic_ms();
    return now >= 0 && now < deadline ? (int)(deadline - now) : 0;
}

static bool same_inode(const struct stat *a, const struct stat *b) {
    return a->st_dev == b->st_dev && a->st_ino == b->st_ino;
}

static bool same_process(const struct zb_vendor_process *a, const struct zb_vendor_process *b) {
    return a->pid == b->pid && a->start == b->start && a->device == b->device && a->inode == b->inode;
}

static bool read_only_mount(int fd) {
    struct statvfs mount;
    return !fstatvfs(fd, &mount) && (mount.f_flag & ST_RDONLY);
}

static bool match_digest(int fd, const struct stat *file, off_t limit, const char *digest) {
    char actual[65];
    return S_ISREG(file->st_mode) && file->st_uid == 0 && !(file->st_mode & 022) &&
        file->st_size > 0 && file->st_size <= limit &&
        !hapaneld_sha256_fd(fd, (uint64_t)file->st_size, actual) && !strcmp(actual, digest);
}

static bool match_footprint_file(int directory, const char *name, const char *digest,
                                 off_t limit, bool require_read_only) {
    int fd = openat(directory, name, O_RDONLY | O_CLOEXEC | O_NOFOLLOW | O_NONBLOCK);
    if (fd < 0) return false;
    struct stat file;
    bool matches = (!require_read_only || read_only_mount(fd)) &&
        !fstat(fd, &file) && match_digest(fd, &file, limit, digest);
    close(fd);
    return matches;
}

static const char *basename_of(const char *path) {
    return strrchr(path, '/') + 1;
}

/* Hold the trusted directory and collect executable identities without following vendor symlinks.
 * The fixed Android shell path is a platform symlink and is the sole exception. */
static int open_profile(const struct profile *profile, struct stat executables[ROLE_COUNT]) {
    int directory = open(profile->directory, O_DIRECTORY | O_RDONLY | O_CLOEXEC | O_NOFOLLOW);
    if (directory < 0) return -1;
    if (directory <= STDERR_FILENO) {
        int moved = fcntl(directory, F_DUPFD_CLOEXEC, STDERR_FILENO + 1);
        int error = errno;
        close(directory);
        if (moved < 0) return fail(error);
        directory = moved;
    }
    struct stat st;
    bool stock = profile->stock_launch != NULL;
    uid_t owner = stock ? 0 : geteuid();
    if (fstat(directory, &st) ||
        ((stock || profile->qualified) && (st.st_uid != owner || (st.st_mode & 022))) ||
        (stock && !read_only_mount(directory))) goto invalid;
    for (const struct footprint_file *file = profile->footprint; file && file->name; file++)
        if (!match_footprint_file(directory, file->name, file->sha256, SCRIPT_LIMIT, stock)) goto invalid;
    for (unsigned i = 0; i < ROLE_COUNT; i++) {
        bool shell = i == ZB_VENDOR_GUARD && profile->guard_script;
        int result = shell ? stat(profile->executables[i], &executables[i]) :
            fstatat(directory, basename_of(profile->executables[i]), &executables[i], AT_SYMLINK_NOFOLLOW);
        const struct stat *file = &executables[i];
        if (result || !S_ISREG(file->st_mode) || !(file->st_mode & 0111) ||
            ((stock || profile->qualified) && (file->st_uid != owner || (file->st_mode & 022))))
            goto invalid;
        for (unsigned j = 0; j < i; j++)
            if (same_inode(file, &executables[j])) goto invalid;
    }
    return directory;

invalid:
    close(directory);
    return fail(EINVAL);
}

static int open_launch_image(const struct profile *profile, enum zb_vendor_role role, int directory,
                             const struct stat *expected) {
    const char *path = profile->executables[role];
    const struct stock_launch *stock = profile->stock_launch;
    int flags = O_RDONLY | O_CLOEXEC | O_NONBLOCK;
    int image = stock && role == ZB_VENDOR_GUARD ? open(path, flags) :
        openat(directory, basename_of(path), flags | O_NOFOLLOW);
    if (image < 0) return -1;

    struct stat actual, pinned_directory, visible_directory;
    if (image <= STDERR_FILENO || fstat(image, &actual) || !same_inode(&actual, expected) ||
        (stock && (!read_only_mount(image) ||
            !match_digest(image, &actual, IMAGE_LIMIT, stock->image_sha256[role]) ||
            fstat(directory, &pinned_directory) || stat(profile->directory, &visible_directory) ||
            !same_inode(&pinned_directory, &visible_directory)))) {
        close(image);
        return fail(EAGAIN);
    }
    return image;
}

static ssize_t read_prefix(int process, const char *name, char *buffer, size_t capacity) {
    int fd = openat(process, name, O_RDONLY | O_CLOEXEC | O_NOFOLLOW | O_NONBLOCK);
    if (fd < 0) return -1;
    size_t used = 0;
    while (used < capacity) {
        ssize_t n = read(fd, buffer + used, capacity - used);
        if (!n) break;
        if (n < 0) {
            if (errno == EINTR) continue;
            int error = errno;
            close(fd);
            return fail(error);
        }
        used += (size_t)n;
    }
    close(fd);
    return (ssize_t)used;
}

/* The command name may contain both spaces and right parentheses. */
static int process_details(int process, uint64_t *start, char *state, pid_t *parent) {
    char stat_line[2048];
    ssize_t n = read_prefix(process, "stat", stat_line, sizeof stat_line - 1);
    if (n < 0) return -1;
    if (!n || n == sizeof stat_line - 1) return fail(EINVAL);
    stat_line[n] = '\0';
    const char *p = strrchr(stat_line, ')');
    if (!p || !p[1] || !p[2] || p[1] != ' ' || p[3] != ' ') return fail(EINVAL);
    if (state) *state = p[2];
    if (start && (p[2] == 'Z' || p[2] == 'X' || p[2] == 'x')) return fail(ESRCH);
    p += 4;
    if (parent) {
        char *end;
        errno = 0;
        long value = strtol(p, &end, 10);
        if (errno || end == p || *end != ' ' || value < 0 || value > INT_MAX)
            return fail(EINVAL);
        *parent = (pid_t)value;
    }
    if (!start) return 0;
    for (unsigned field = 4; field < 22; field++) {
        p = strchr(p, ' ');
        if (!p) return fail(EINVAL);
        p++;
    }
    if (*p < '0' || *p > '9') return fail(EINVAL);
    char *end;
    errno = 0;
    unsigned long long value = strtoull(p, &end, 10);
    if (errno || *end != ' ') return fail(EINVAL);
    *start = value;
    return 0;
}

static int process_start(int process, uint64_t *start) {
    return process_details(process, start, NULL, NULL);
}

static bool match_argv(const char *args, size_t length, const char *const *expected) {
    for (; *expected; expected++) {
        size_t size = strlen(*expected) + 1;
        if (length < size || memcmp(args, *expected, size)) return false;
        args += size;
        length -= size;
    }
    return length == 0;
}

/* Only argv0 and the guard's script operand can name a candidate. Long unrelated commands
 * cannot invalidate the walk. A matching guard with extra operands remains ambiguous. */
static int role_from_args(int process, const struct profile *profile, bool *exact) {
    char args[1024];
    ssize_t n = read_prefix(process, "cmdline", args, sizeof args);
    if (n < 0) return vanished(errno) ? ROLE_COUNT : -1;
    const char *first_end = memchr(args, '\0', (size_t)n);
    if (!first_end) return ROLE_COUNT;
    const char *second = first_end + 1;
    if (profile->guard_script && second < args + n &&
        (!strcmp(args, "sh") || !strcmp(args, profile->executables[ZB_VENDOR_GUARD]))) {
        const char *second_end = memchr(second, '\0', (size_t)(args + n - second));
        if (second_end && !strcmp(second, profile->guard_script)) {
            *exact = profile->stock_launch ?
                match_argv(args, (size_t)n, profile->stock_launch->argv[ZB_VENDOR_GUARD]) :
                second_end + 1 == args + n;
            return ZB_VENDOR_GUARD;
        }
    }
    for (unsigned i = profile->guard_script ? 1u : 0u; i < ROLE_COUNT; i++) {
        const char *path = profile->executables[i];
        if (!strcmp(args, path) || (profile->guard_script && !strcmp(args, basename_of(path)))) {
            *exact = !profile->stock_launch ||
                match_argv(args, (size_t)n, profile->stock_launch->argv[i]);
            return (int)i;
        }
    }
    return ROLE_COUNT;
}

static int observe_process(int process, pid_t pid, const struct profile *profile,
                           const struct stat executables[ROLE_COUNT], unsigned scope,
                           struct zb_vendor_process *slots[ROLE_COUNT]) {
    struct stat exe;
    int exe_result = fstatat(process, "exe", &exe, 0);
    int exe_error = errno;
    int inode_role = ROLE_COUNT;
    if (!exe_result) {
        for (unsigned i = 0; i < ROLE_COUNT; i++)
            if (same_inode(&exe, &executables[i])) inode_role = (int)i;
    }

    bool exact = false;
    int role = role_from_args(process, profile, &exact);
    if (role < 0) return -1;
    if (role == ROLE_COUNT && (inode_role == ROLE_COUNT ||
        (inode_role == ZB_VENDOR_GUARD && profile->guard_script))) return 0;
    if (role == ROLE_COUNT) {
        role = inode_role;
        exact = !profile->stock_launch;
    }
    if (!(scope & (1u << role))) return 0;

    uint64_t start, checked;
    if (process_start(process, &start)) return vanished(errno) ? 0 : -1;
    if (exe_result) return fail(vanished(exe_error) ? EAGAIN : exe_error);
    struct stat checked_exe;
    if (fstatat(process, "exe", &checked_exe, 0) || process_start(process, &checked))
        return vanished(errno) ? 0 : -1;
    if (start != checked || !same_inode(&exe, &checked_exe)) return fail(EAGAIN);
    if (inode_role != role || !exact) return fail(EINVAL);
    if (slots[role]->pid) return fail(EEXIST);
    *slots[role] = (struct zb_vendor_process){ pid, start, exe.st_dev, exe.st_ino };
    return 0;
}

static int scan(const struct profile *profile, const struct stat executables[ROLE_COUNT],
                unsigned scope, int64_t deadline, struct zb_vendor_snapshot *out) {
    struct zb_vendor_snapshot result = { .layout = profile->layout };
    struct zb_vendor_process *slots[] = { &result.guard, &result.gateway, &result.broker };
    DIR *proc = opendir("/proc");
    if (!proc) return -1;
    unsigned count = 0;
    int error = 0;
    while (remaining_ms(deadline)) {
        errno = 0;
        struct dirent *entry = readdir(proc);
        if (!entry) {
            error = errno;
            if (!error) *out = result;
            closedir(proc);
            return error ? fail(error) : 0;
        }
        const char *name = entry->d_name;
        if (*name < '1' || *name > '9') continue;
        char *end;
        unsigned long pid = strtoul(name, &end, 10);
        if (*end || pid > INT_MAX) continue;
        if (++count > PROC_SCAN_LIMIT) {
            error = EOVERFLOW;
            break;
        }
        int process = openat(dirfd(proc), name, O_DIRECTORY | O_RDONLY | O_CLOEXEC | O_NOFOLLOW);
        if (process < 0) {
            if (vanished(errno)) continue;
            error = errno;
            break;
        }
        int observed = observe_process(process, (pid_t)pid, profile, executables, scope, slots);
        error = errno;
        close(process);
        if (observed) break;
        error = 0;
    }
    closedir(proc);
    return fail(error ? error : ETIMEDOUT);
}

int zb_vendor_sample(struct zb_vendor_snapshot *out) {
    *out = (struct zb_vendor_snapshot){0};
#ifdef ZB_VENDOR_FIXTURE_ROOT
    const size_t count = 1;
#else
    const size_t count = sizeof profiles / sizeof profiles[0];
#endif
    for (size_t i = 0; i < count; i++) {
        const struct profile *profile = profiles[i];
        struct stat executables[ROLE_COUNT];
        int directory = open_profile(profile, executables);
        if (directory < 0) {
            if (errno == EINVAL || vanished(errno)) continue;
            return -1;
        }
        close(directory);
        out->layout = profile->layout;
        int64_t now = monotonic_ms();
        return now < 0 ? -1 :
            scan(profile, executables, profile->observation_roles, now + OPERATION_MS, out);
    }
    return 0;
}

bool zb_vendor_qualified(enum zb_vendor_layout layout) {
    const struct profile *profile = find_profile(layout);
    return profile && profile->qualified;
}

bool zb_vendor_eligible(const struct zb_vendor_snapshot *snapshot) {
    const struct profile *profile = find_profile(snapshot->layout);
    if (!profile || !profile->qualified || snapshot->guard.pid <= 1 || snapshot->gateway.pid <= 1)
        return false;
    // Sonoff 2.3.0's stock guard leaves broker restart commented out; once custody starts,
    // maintain_services restores a missing broker through the verified native launcher.
    return snapshot->broker.pid > 1 || (profile->pause_guard && profile->stock_launch != NULL);
}

bool zb_vendor_mqtt_auth(enum zb_vendor_layout layout, char username[64], char password[128]) {
    // No recognized layout has a qualified credential provider yet.
    (void)layout;
    memset(username, 0, 64);
    memset(password, 0, 128);
    return false;
}

#if defined(ZB_TEST_NO_PIDFD) && !defined(ZB_VENDOR_FIXTURE_ROOT)
#error Forcing pidfd failures is only supported in the native Zigbee fixture
#endif

static int pidfd_open_for(pid_t pid) {
#if defined(SYS_pidfd_open) && !defined(ZB_TEST_NO_PIDFD)
    return (int)syscall(SYS_pidfd_open, pid, 0);
#else
    (void)pid;
    return fail(ENOSYS);
#endif
}

static int pidfd_signal(int fd, int signal) {
#ifdef SYS_pidfd_send_signal
    return (int)syscall(SYS_pidfd_send_signal, fd, signal, NULL, 0);
#else
    (void)fd;
    (void)signal;
    return fail(ENOSYS);
#endif
}

static int verify_guard(int process, const struct profile *profile,
                        const struct stat executables[ROLE_COUNT],
                        const struct zb_vendor_process *expected) {
    struct zb_vendor_process current = {0};
    struct zb_vendor_process *slots[ROLE_COUNT] = { &current, NULL, NULL };
    int result = observe_process(process, expected->pid, profile, executables,
                                 1u << ZB_VENDOR_GUARD, slots);
    if (result) return -1;
    return same_process(expected, &current) ? 0 : fail(EAGAIN);
}

static bool proc_namespace_matches(const struct profile *profile) {
    struct stat self, init;
    int self_result = stat("/proc/self/ns/pid", &self);
    int self_error = errno;
    int init_result = stat("/proc/1/ns/pid", &init);
    if (!self_result && !init_result) return same_inode(&self, &init);
    if (!profile->global_pid_config || !self_result || self_error != ENOENT ||
        !init_result || errno != ENOENT) return false;

    /* The verified kernel configuration disables PID namespaces completely.
     * Trust that fallback only on procfs that also uses our own visible PID. */
    char observed[32], expected[32];
    int length = snprintf(expected, sizeof expected, "%ld", (long)getpid());
    if (length <= 0 || readlink("/proc/self", observed, sizeof observed) != length ||
        memcmp(observed, expected, (size_t)length)) return false;
    int config = open("/proc/config.gz", O_RDONLY | O_CLOEXEC | O_NOFOLLOW | O_NONBLOCK);
    if (config < 0) return false;
    struct statfs filesystem;
    struct stat file;
    bool matches = !fstatfs(config, &filesystem) && filesystem.f_type == PROC_SUPER_MAGIC &&
        !fstat(config, &file) && match_digest(config, &file, SCRIPT_LIMIT, profile->global_pid_config);
    close(config);
    return matches;
}

static bool guard_signal_allowed(const struct zb_vendor_guard_control *control) {
    return !control || !control->authorize || control->authorize(control->context);
}

static void guard_wait_progress(const struct zb_vendor_guard_control *control) {
    if (control && control->progress) control->progress(control->context);
}

static int open_process(pid_t pid) {
    if (pid <= 1) return fail(EINVAL);
    char name[32];
    snprintf(name, sizeof name, "/proc/%ld", (long)pid);
    return open(name, O_RDONLY | O_CLOEXEC | O_NOFOLLOW | O_DIRECTORY);
}

bool zb_vendor_pause_layout(enum zb_vendor_layout layout) {
    const struct profile *profile = find_profile(layout);
    return profile && profile->pause_guard;
}

static bool live_guard_state(const struct zb_vendor_process *expected, char *state) {
    int guard = open_process(expected->pid);
    if (guard < 0) return false;
    uint64_t start;
    struct stat image;
    bool matches = !fstatat(guard, "exe", &image, 0) &&
        image.st_dev == expected->device && image.st_ino == expected->inode &&
        !process_details(guard, &start, state, NULL) && start == expected->start;
    close(guard);
    return matches;
}

bool zb_vendor_guard_paused(const struct zb_vendor_process *expected,
                            const struct zb_vendor_process *observed) {
    char state;
    return same_process(expected, observed) && live_guard_state(expected, &state) && state == 'T';
}

/* Find the guard's sole non-gateway child. When the stock guard restarts zgateway,
 * zgateway stays a direct child of the guard alongside the idle sleep 60, so skip the
 * already-verified running gateway and still reject any second child or truncated walk. */
static int open_idle_sleep_child(pid_t parent, const struct zb_vendor_process *gateway,
                                 int64_t deadline) {
    DIR *proc = opendir("/proc");
    if (!proc) return -1;
    int child = -1, error = EAGAIN;
    unsigned count = 0;
    for (;;) {
        errno = 0;
        struct dirent *entry = readdir(proc);
        if (!entry) {
            error = errno ? errno : child < 0 ? EAGAIN : 0;
            break;
        }
        char *end;
        long pid = strtol(entry->d_name, &end, 10);
        if (*end || pid <= 1 || pid > INT_MAX) continue;
        if (++count > PROC_SCAN_LIMIT || !remaining_ms(deadline)) break;
        int process = openat(dirfd(proc), entry->d_name,
                             O_RDONLY | O_CLOEXEC | O_NOFOLLOW | O_DIRECTORY);
        if (process < 0) {
            if (!vanished(errno)) break;
            continue;
        }
        pid_t ppid;
        uint64_t start;
        int result = process_details(process, &start, NULL, &ppid);
        if (!result && ppid == parent) {
            struct stat image;
            if (gateway && (pid_t)pid == gateway->pid && start == gateway->start &&
                !fstatat(process, "exe", &image, 0) &&
                image.st_dev == gateway->device && image.st_ino == gateway->inode) {
                close(process);
                continue;
            }
            if (child < 0) {
                child = process;
                continue;
            }
        }
        bool unsettled = !result ? ppid == parent : !vanished(errno);
        close(process);
        if (unsettled) break;
    }
    closedir(proc);
    if (!error) return child;
    if (child >= 0) close(child);
    return fail(error);
}

static bool sonoff_idle_sleep(int child, pid_t guard) {
    struct stat expected, actual;
    char state, args[32];
    pid_t parent;
    uint64_t start;
    const char *const argv[] = { "sleep", "60", NULL };
    if (process_details(child, &start, &state, &parent) || parent != guard || state != 'S' ||
        stat("/system/bin/sleep", &expected) || fstatat(child, "exe", &actual, 0) ||
        !same_inode(&expected, &actual)) return false;
    ssize_t length = read_prefix(child, "cmdline", args, sizeof args);
    struct timespec time;
    long ticks = sysconf(_SC_CLK_TCK);
    if (length <= 0 || !match_argv(args, (size_t)length, argv) || ticks <= 0 ||
        clock_gettime(CLOCK_BOOTTIME, &time) || start > INT64_MAX / 1000) return false;
    int64_t age = (int64_t)time.tv_sec * 1000 + time.tv_nsec / 1000000 -
        (int64_t)start * 1000 / ticks;
    return age >= 0 && age <= PAUSE_SLEEP_MAX_MS;
}

static bool pause_boundary(const struct profile *profile, int directory, int guard, int child,
                           pid_t pid, char want) {
    char state;
    pid_t parent;
    if (process_details(guard, NULL, &state, &parent) || state != want) return false;
#ifdef ZB_VENDOR_FIXTURE_PAUSE
    if (profile->layout == ZB_VENDOR_FIXTURE) return true;
#endif
    if (profile->layout != ZB_VENDOR_SONOFF_230 || parent != 1 || child < 0) return false;
    struct stat cwd, stock;
    char label[64] = {0}, status[2049] = {0}, wait_channel[32];
    if (fstat(directory, &stock) || fstatat(guard, "cwd", &cwd, 0) || !same_inode(&cwd, &stock) ||
        read_prefix(guard, "attr/current", label, sizeof label - 1) <= 0 ||
        (strcmp(label, "u:r:init:s0") && strcmp(label, "u:r:toolbox:s0")) ||
        read_prefix(guard, "status", status, sizeof status - 1) <= 0 ||
        !strstr(status, "\nUid:\t0\t0\t0\t0\n") ||
        !strstr(status, "\nGid:\t0\t0\t0\t0\n")) return false;
    if (want == 'S' &&
        (read_prefix(guard, "wchan", wait_channel, sizeof wait_channel) != 10 ||
         memcmp(wait_channel, "sigsuspend", 10))) return false;
    return sonoff_idle_sleep(child, pid);
}

static int bind_notice(int fd, pid_t pid, int signal) {
    struct f_owner_ex owner = { .type = F_OWNER_PID, .pid = pid };
    if (fcntl(fd, F_SETOWN_EX, &owner)) return -1;
    return fcntl(fd, F_SETSIG, signal);
}

static int arm_notice(int fd) {
    if (fcntl(fd, F_SETFL, O_NONBLOCK | O_ASYNC)) return -1;
    int flags = fcntl(fd, F_GETFL);
    return flags < 0 || !(flags & O_ASYNC) ? fail(ENOTSUP) : 0;
}

static bool sonoff_holder_authority(void) {
    if (getuid() || geteuid()) return false;
    int process = open_process(getpid());
    if (process < 0) return false;
    char label[64] = {0};
    ssize_t count = read_prefix(process, "attr/current", label, sizeof label - 1);
    close(process);
    struct stat own, init;
    return count > 0 && !strcmp(label, "u:r:init:s0") &&
        !stat("/proc/self/ns/mnt", &own) && !stat("/proc/1/ns/mnt", &init) && same_inode(&own, &init);
}

static int park_guard(const struct profile *profile, const struct stat images[ROLE_COUNT],
                      int directory, const struct zb_vendor_process *expected,
                      const struct zb_vendor_process *gateway,
                      const struct zb_vendor_guard_control *control, int wake[2]) {
    int64_t now = monotonic_ms();
    if (now < 0 || !proc_namespace_matches(profile) ||
        (profile->layout == ZB_VENDOR_SONOFF_230 && !sonoff_holder_authority())) return fail(ENOTSUP);
    int64_t deadline = now + OPERATION_MS;
    int guard = open_process(expected->pid);
    if (guard < 0) return -1;
    int child = profile->layout == ZB_VENDOR_SONOFF_230
        ? open_idle_sleep_child(expected->pid, gateway, deadline) : -1;
    int stop[2] = { -1, -1 };
    int result = -1;
    if (!pause_boundary(profile, directory, guard, child, expected->pid, 'S')) {
        errno = EAGAIN;
        goto done;
    }
    if (pipe2(wake, O_CLOEXEC) || socketpair(AF_UNIX, SOCK_DGRAM | SOCK_CLOEXEC, 0, stop) ||
        bind_notice(wake[0], expected->pid, SIGCONT) || bind_notice(wake[1], expected->pid, SIGCONT) ||
        bind_notice(stop[0], expected->pid, SIGSTOP) ||
        verify_guard(guard, profile, images, expected) ||
        arm_notice(wake[0]) || arm_notice(wake[1]) || arm_notice(stop[0])) goto done;
    if (!remaining_ms(deadline) || !guard_signal_allowed(control) ||
        !pause_boundary(profile, directory, guard, child, expected->pid, 'S')) {
        errno = EAGAIN;
        goto done;
    }
    if (send(stop[1], "S", 1, MSG_DONTWAIT | MSG_NOSIGNAL) != 1) goto done;
    while (remaining_ms(deadline)) {
        if (pause_boundary(profile, directory, guard, child, expected->pid, 'T') &&
            !verify_guard(guard, profile, images, expected)) {
            result = 0;
            break;
        }
        (void)poll(NULL, 0, 10);
    }
    if (result) errno = ETIMEDOUT;

done:
    if (child >= 0) close(child);
    if (stop[0] >= 0) close(stop[0]);
    if (stop[1] >= 0) close(stop[1]);
    close(guard);
    if (result) {
        if (wake[0] >= 0) close(wake[0]);
        if (wake[1] >= 0) close(wake[1]);
    }
    return result;
}

int zb_vendor_pause_guard(const struct zb_vendor_snapshot *expected,
                          const struct zb_vendor_guard_control *control, int wake[2]) {
    wake[0] = wake[1] = -1;
    if (!zb_vendor_eligible(expected) || !zb_vendor_pause_layout(expected->layout)) return fail(ENOTSUP);
    const struct profile *profile = find_profile(expected->layout);
    struct stat images[ROLE_COUNT];
    int directory = open_profile(profile, images);
    if (directory < 0) return -1;
    int result = -1;
    if (flock(directory, LOCK_EX | LOCK_NB)) goto done;
    if (profile->stock_launch) {
        int image = open_launch_image(profile, ZB_VENDOR_GUARD, directory, &images[ZB_VENDOR_GUARD]);
        if (image < 0) goto done;
        close(image);
    }
    int64_t now = monotonic_ms();
    struct zb_vendor_snapshot live;
    if (now >= 0 && !scan(profile, images, ALL_ROLES, now + OPERATION_MS, &live)) {
        if (same_process(&expected->guard, &live.guard) && same_process(&expected->broker, &live.broker) &&
            same_process(&expected->gateway, &live.gateway))
            result = park_guard(profile, images, directory, &live.guard, &live.gateway, control, wake);
        else
            errno = EAGAIN;
    }

done:
    close(directory);
    return result;
}

static int wait_guard_exit(int process, int pidfd, int64_t deadline,
                           const struct zb_vendor_guard_control *control) {
    int remaining;
    while ((remaining = remaining_ms(deadline)) != 0) {
        guard_wait_progress(control);
        int interval = remaining < 50 ? remaining : 50;
        if (pidfd >= 0) {
            struct pollfd target = { .fd = pidfd, .events = POLLIN };
            int waited = poll(&target, 1, interval);
            if (waited > 0) return (target.revents & POLLIN) ? 0 : fail(EIO);
            if (waited < 0 && errno != EINTR) return -1;
        } else {
            uint64_t start;
            if (process_start(process, &start)) return vanished(errno) ? 0 : -1;
            (void)poll(NULL, 0, interval);
        }
    }
    return fail(ETIMEDOUT);
}

/* The private pipe owns a reference to a kernel PID object. The proc directory
 * opened before binding must still identify the guard when rechecked after
 * binding. Enabling O_ASYNC commits the signal because writer teardown can
 * also notify the owner. Delivery can fail silently, so check actual exit. */
static int signal_guard_legacy_once(int process, const struct profile *profile,
                                    const struct stat executables[ROLE_COUNT],
                                    const struct zb_vendor_process *guard, int sig,
                                    int64_t deadline, const struct zb_vendor_guard_control *control) {
    int channel[2];
    if (pipe2(channel, O_NONBLOCK | O_CLOEXEC)) return -1;
    struct f_owner_ex owner = { .type = F_OWNER_PID, .pid = guard->pid };
    int result = fcntl(channel[0], F_SETOWN_EX, &owner);
    if (!result) result = fcntl(channel[0], F_SETSIG, sig);
    if (!result) result = verify_guard(process, profile, executables, guard);
    if (!result && !remaining_ms(deadline)) result = fail(ETIMEDOUT);
    if (!result && !guard_signal_allowed(control)) result = fail(ECANCELED);
    if (!result) result = fcntl(channel[0], F_SETFL, O_NONBLOCK | O_ASYNC);
    if (!result) {
        int flags = fcntl(channel[0], F_GETFL);
        if (flags < 0 || !(flags & O_ASYNC)) result = fail(ENOTSUP);
    }
    if (!result) {
        ssize_t sent = write(channel[1], "x", 1);
        int write_error = sent < 0 ? errno : sent == 1 ? 0 : EIO;
        result = wait_guard_exit(process, -1, deadline, control);
        if (result && errno == ETIMEDOUT && write_error) result = fail(write_error);
    }
    int error = errno;
    close(channel[0]); // Remove the notification before closing the writer.
    close(channel[1]);
    return result ? fail(error) : 0;
}

static int stop_guard_legacy(int process, const struct profile *profile,
                             const struct stat executables[ROLE_COUNT],
                             const struct zb_vendor_process *guard, int64_t deadline,
                             bool force_kill, const struct zb_vendor_guard_control *control) {
    if (!proc_namespace_matches(profile)) return fail(ENOTSUP);

    int64_t term_deadline = deadline;
    if (force_kill) {
        int64_t now = monotonic_ms();
        if (now < 0) return -1;
        if (now + QUIESCE_TERM_GRACE_MS < term_deadline) term_deadline = now + QUIESCE_TERM_GRACE_MS;
    }
    int result = signal_guard_legacy_once(process, profile, executables, guard, SIGTERM,
                                          term_deadline, control);
    if (!result || !force_kill || errno != ETIMEDOUT) return result;

    int64_t now = monotonic_ms();
    if (now < 0) return -1;
    int64_t kill_deadline = now + QUIESCE_KILL_WAIT_MS;
    result = signal_guard_legacy_once(process, profile, executables, guard, SIGKILL,
                                      kill_deadline, control);
    return result && vanished(errno) ? 0 : result;
}

static int stop_guard(const struct profile *profile, const struct stat executables[ROLE_COUNT],
                      const struct zb_vendor_process *guard, bool force_kill,
                      const struct zb_vendor_guard_control *control) {
    int64_t now = monotonic_ms();
    if (now < 0) return -1;
    int64_t deadline = now + (profile->guard_exit_ms ? profile->guard_exit_ms : OPERATION_MS);
    int process = open_process(guard->pid);
    if (process < 0) return -1;
    int pidfd = pidfd_open_for(guard->pid);
    int result = -1;
    if (pidfd < 0 && errno == ENOSYS && profile->legacy_pipe_signals) {
        result = stop_guard_legacy(process, profile, executables, guard, deadline, force_kill, control);
    } else if (pidfd >= 0) {
        int64_t term_deadline = force_kill && now + QUIESCE_TERM_GRACE_MS < deadline
            ? now + QUIESCE_TERM_GRACE_MS : deadline;
        result = verify_guard(process, profile, executables, guard);
        if (!result && !remaining_ms(term_deadline)) result = fail(ETIMEDOUT);
        if (!result && !guard_signal_allowed(control)) result = fail(ECANCELED);
        if (!result) result = pidfd_signal(pidfd, SIGTERM);
        if (!result) result = wait_guard_exit(process, pidfd, term_deadline, control);
        if (result && force_kill && errno == ETIMEDOUT) {
            int64_t kill_now = monotonic_ms();
            if (kill_now >= 0) {
                int64_t kill_deadline = kill_now + QUIESCE_KILL_WAIT_MS;
                result = verify_guard(process, profile, executables, guard);
                if (!result && !guard_signal_allowed(control)) result = fail(ECANCELED);
                if (!result) result = pidfd_signal(pidfd, SIGKILL);
                if (!result) result = wait_guard_exit(process, pidfd, kill_deadline, control);
                if (result && vanished(errno)) result = 0;
            }
        }
    }
    int error = errno;
    if (pidfd >= 0) close(pidfd);
    close(process);
    return result ? fail(error) : 0;
}

static int scan_roles(const struct profile *profile, const struct stat executables[ROLE_COUNT],
                      unsigned scope, struct zb_vendor_snapshot *out) {
    int64_t now = monotonic_ms();
    return now < 0 ? -1 : scan(profile, executables, scope, now + OPERATION_MS, out);
}

static int retire_guard(const struct profile *profile, const struct zb_vendor_snapshot *expected,
                        bool force_kill, const struct zb_vendor_guard_control *control) {
    const unsigned scope = expected ? ALL_ROLES : 1u << ZB_VENDOR_GUARD;
    struct stat executables[ROLE_COUNT];
    int directory = open_profile(profile, executables);
    if (directory < 0) return -1;
    int result = -1;
    if (flock(directory, LOCK_EX | LOCK_NB)) goto done;

    if (expected && profile->stock_launch) {
        int image = open_launch_image(profile, ZB_VENDOR_GUARD, directory, &executables[ZB_VENDOR_GUARD]);
        if (image < 0) goto done;
        close(image);
    }
    struct zb_vendor_snapshot current;
    if (scan_roles(profile, executables, scope, &current)) goto done;
    if (expected && (!same_process(&expected->guard, &current.guard) ||
        !same_process(&expected->gateway, &current.gateway) ||
        !same_process(&expected->broker, &current.broker))) {
        errno = EAGAIN;
        goto done;
    }
    if (current.guard.pid && (stop_guard(profile, executables, &current.guard, force_kill, control) ||
        scan_roles(profile, executables, scope, &current))) goto done;
    if (current.guard.pid || (expected &&
        (!same_process(&expected->gateway, &current.gateway) ||
         !same_process(&expected->broker, &current.broker)))) {
        errno = EAGAIN;
        goto done;
    }
    result = 0;

done:
    close(directory);
    return result;
}

int zb_vendor_retire(const struct zb_vendor_snapshot *expected,
                     const struct zb_vendor_guard_control *control) {
    if (!zb_vendor_eligible(expected)) return fail(ENOTSUP);
    return retire_guard(find_profile(expected->layout), expected, false, control);
}

int zb_vendor_quiesce_guard(enum zb_vendor_layout layout,
                            const struct zb_vendor_guard_control *control) {
    const struct profile *profile = find_profile(layout);
    return profile && profile->qualified
        ? retire_guard(profile, NULL, profile->pause_guard && profile->stock_launch != NULL, control)
        : fail(ENOTSUP);
}

static void close_launch_fds(int directory, int image, long limit) {
#ifdef SYS_close_range
    unsigned first = (unsigned)(directory < image ? directory : image);
    unsigned second = (unsigned)(directory < image ? image : directory);
    if ((first == 3 || !syscall(SYS_close_range, 3u, first - 1, 0)) &&
        (second == first + 1 || !syscall(SYS_close_range, first + 1, second - 1, 0)) &&
        !syscall(SYS_close_range, second + 1, UINT_MAX, 0)) return;
#endif
    for (long fd = 3; fd < limit; fd++)
        if (fd != directory && fd != image) close((int)fd);
}

/* The custodian is single-threaded and is the sole reaper of this child.
 * WNOWAIT confirms parentage and retains the PID even if the child exits
 * before we can signal it. Starting our own child does not require pidfd. */
static int child_running(pid_t child) {
    siginfo_t status = {0};
    int result;
    do result = waitid(P_PID, (id_t)child, &status, WEXITED | WNOHANG | WNOWAIT);
    while (result < 0 && errno == EINTR);
    if (result < 0) return -1;
    return status.si_pid == 0 ? 1 : 0;
}

static void fail_launch(pid_t child) {
    if (child_running(child) == 1) (void)kill(child, SIGKILL);
    (void)waitpid(child, NULL, WNOHANG);
}

/* A retained directory flock crosses fork until exec. A new custodian can then
 * see the in-flight launch without creating files in the vendor directory. */
static int execute(const struct profile *profile, enum zb_vendor_role role, int directory,
                   const struct stat *expected, const struct zb_vendor_guard_control *control,
                   pid_t *out) {
    const char *path = profile->executables[role];
    const struct stock_launch *stock = profile->stock_launch;
    if (stock && role != ZB_VENDOR_GUARD)
        for (const struct footprint_file *file = stock->libraries; file->name; file++)
            if (!match_footprint_file(directory, file->name, file->sha256, LIBRARY_LIMIT, true))
                return fail(EINVAL);
    int image = open_launch_image(profile, role, directory, expected);
    if (image < 0) return -1;
    int null_fd = open("/dev/null", O_RDWR | O_CLOEXEC);
    int permit[2];
    if (null_fd < 0 || socketpair(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC, 0, permit)) {
        int error = errno;
        if (null_fd >= 0) close(null_fd);
        close(image);
        return fail(error);
    }
    long limit = sysconf(_SC_OPEN_MAX);
    if (limit < 0 || limit > 65536) limit = 65536;
    const char *const default_argv[] = { path, NULL };
    const char *const empty_env[] = { NULL };
    const char *const *argv = stock ? stock->argv[role] : default_argv;
    const char *const *env = stock ? stock->env : empty_env;
    sigset_t empty;
    sigemptyset(&empty);
    struct sigaction default_pipe = { .sa_handler = SIG_DFL, .sa_mask = empty };
    pid_t child = fork();
    if (!child) {
        close(permit[0]);
        char byte;
        ssize_t got;
        do got = read(permit[1], &byte, 1); while (got < 0 && errno == EINTR);
        if (got != 1 || fchdir(directory) || sigprocmask(SIG_SETMASK, &empty, NULL) ||
            (stock && role == ZB_VENDOR_GUARD && sigaction(SIGPIPE, &default_pipe, NULL)) ||
            dup2(null_fd, STDIN_FILENO) < 0 || dup2(null_fd, STDOUT_FILENO) < 0 ||
            dup2(null_fd, STDERR_FILENO) < 0) _exit(127);
        close_launch_fds(directory, image, limit);
#ifdef SYS_execveat
        // Run the verified binary descriptor while preserving the fixed absolute argv.
        syscall(SYS_execveat, image, "", argv, env, AT_EMPTY_PATH);
#else
        (void)argv;
        (void)env;
#endif
        _exit(127);
    }
    int error = errno;
    close(permit[1]);
    close(null_fd);
    close(image);
    if (child < 0) {
        close(permit[0]);
        return fail(error);
    }
    if (control && control->authorize_launch && !control->authorize_launch(control->context)) {
        close(permit[0]);
        fail_launch(child);
        return fail(ECANCELED);
    }
    ssize_t sent;
    do sent = send(permit[0], "x", 1, MSG_NOSIGNAL); while (sent < 0 && errno == EINTR);
    error = errno;
    close(permit[0]);
    if (sent != 1) {
        fail_launch(child);
        return fail(error ? error : EIO);
    }
    *out = child;
    return 0;
}

static struct zb_vendor_process *role_process(struct zb_vendor_snapshot *snapshot, enum zb_vendor_role role) {
    if (role == ZB_VENDOR_GUARD) return &snapshot->guard;
    return role == ZB_VENDOR_BROKER ? &snapshot->broker : &snapshot->gateway;
}

static bool broker_owns_listener(pid_t child) {
    int fd = open("/proc/net/tcp", O_RDONLY | O_CLOEXEC | O_NOFOLLOW);
    if (fd < 0) return false;
    FILE *table = fdopen(fd, "r");
    if (!table) { close(fd); return false; }
    unsigned long long listener_inode = 0;
    char line[512];
    if (fgets(line, sizeof line, table)) {
        while (fgets(line, sizeof line, table)) {
            char local_ip[9], local_port[5], state[3];
            unsigned long long inode = 0;
            if (sscanf(line, " %*u: %8[0-9A-Fa-f]:%4[0-9A-Fa-f] %*8[0-9A-Fa-f]:%*4[0-9A-Fa-f] %2[0-9A-Fa-f] %*s %*s %*s %*u %*u %llu",
                       local_ip, local_port, state, &inode) == 4 &&
                !strcasecmp(local_ip, "0100007F") && !strcasecmp(local_port, "075B") &&
                !strcasecmp(state, "0A") && inode > 0) {
                listener_inode = inode;
                break;
            }
        }
    }
    fclose(table);
    if (!listener_inode) return false;

    char want[64];
    int want_len = snprintf(want, sizeof want, "socket:[%llu]", listener_inode);
    if (want_len <= 0 || (size_t)want_len >= sizeof want) return false;

    int proc = open_process(child);
    if (proc < 0) return false;
    int fd_dir = openat(proc, "fd", O_RDONLY | O_DIRECTORY | O_CLOEXEC | O_NOFOLLOW);
    close(proc);
    if (fd_dir < 0) return false;
    DIR *fds = fdopendir(fd_dir);
    if (!fds) { close(fd_dir); return false; }
    bool owned = false;
    struct dirent *entry;
    while ((entry = readdir(fds)) != NULL) {
        char target[128];
        ssize_t n = readlinkat(dirfd(fds), entry->d_name, target, sizeof target - 1);
        if (n == want_len && !memcmp(target, want, (size_t)want_len)) {
            owned = true;
            break;
        }
    }
    closedir(fds);
    return owned;
}

static bool mqtt_loopback_connack(void) {
    static const unsigned char hello[] = {
        0x10, 0x16, 0, 4, 'M', 'Q', 'T', 'T', 4, 2, 0, 3,
        0, 10, 'h', 'a', 'p', 'a', 'n', 'e', 'l', 'd', 'z', 'b'
    };
    static const unsigned char good[] = { 0x20, 2, 0, 0 };
    static const unsigned char goodbye[] = { 0xe0, 0 };
    const struct sockaddr_in addr = {
        .sin_family = AF_INET,
        .sin_port = htons(1883),
        .sin_addr = { htonl(INADDR_LOOPBACK) },
    };
    int fd = socket(AF_INET, SOCK_STREAM | SOCK_NONBLOCK | SOCK_CLOEXEC, 0);
    if (fd < 0) return false;
    bool ok = false;
    int connected = connect(fd, (const struct sockaddr *)&addr, sizeof addr);
    if (connected < 0 && errno == EINPROGRESS) {
        struct pollfd out = { .fd = fd, .events = POLLOUT };
        int err = 0;
        socklen_t err_len = sizeof err;
        if (poll(&out, 1, 200) == 1 && !(out.revents & (POLLERR | POLLHUP)) &&
            !getsockopt(fd, SOL_SOCKET, SO_ERROR, &err, &err_len) && err == 0)
            connected = 0;
    }
    if (connected == 0 && send(fd, hello, sizeof hello, MSG_NOSIGNAL) == sizeof hello) {
        unsigned char reply[sizeof good];
        size_t got = 0;
        int64_t end = monotonic_ms() + 200;
        while (got < sizeof reply && remaining_ms(end)) {
            struct pollfd in = { .fd = fd, .events = POLLIN };
            int ready = poll(&in, 1, remaining_ms(end));
            if (ready < 0 && errno == EINTR) continue;
            if (ready <= 0) break;
            ssize_t n = recv(fd, reply + got, sizeof reply - got, MSG_DONTWAIT);
            if (n <= 0) {
                if (n < 0 && (errno == EINTR || errno == EAGAIN || errno == EWOULDBLOCK)) continue;
                break;
            }
            got += (size_t)n;
        }
        if (got == sizeof reply && !memcmp(reply, good, sizeof good)) {
            (void)send(fd, goodbye, sizeof goodbye, MSG_NOSIGNAL);
            ok = true;
        }
    }
    close(fd);
    return ok;
}

static bool stock_broker_ready(pid_t child) {
    return broker_owns_listener(child) && mqtt_loopback_connack();
}

static int launch(const struct profile *profile, enum zb_vendor_role role,
                  const struct zb_vendor_process *pending, const struct zb_vendor_process *held,
                  const struct zb_vendor_guard_control *control) {
    int64_t now = monotonic_ms();
    if (now < 0) return -1;
    bool check_broker_ready = role == ZB_VENDOR_BROKER && profile->stock_launch != NULL;
    int64_t deadline = now + (check_broker_ready ? STOCK_BROKER_READY_MS : OPERATION_MS);
    struct stat executables[ROLE_COUNT];
    int directory = open_profile(profile, executables);
    if (directory < 0) return -1;
    int result = -1;
    pid_t child = -1;
    if (flock(directory, LOCK_EX | LOCK_NB)) goto done;

    /* Handback can recover the stock guard even when a service has failed or is ambiguous. */
    unsigned scope = role == ZB_VENDOR_GUARD ? 1u << ZB_VENDOR_GUARD : ALL_ROLES;
    struct zb_vendor_snapshot current;
    if (scan(profile, executables, scope, deadline, &current)) goto done;
    if (pending && same_process(&current.guard, pending)) {
        // A deferred signal may still end the old guard after we find it alive.
        if (stop_guard(profile, executables, &current.guard, false, control)) goto done;
        now = monotonic_ms();
        if (now < 0) goto done;
        deadline = now + OPERATION_MS;
        if (scan(profile, executables, scope, deadline, &current)) goto done;
    }
    if (role_process(&current, role)->pid) {
        if (role == ZB_VENDOR_GUARD && profile->pause_guard) {
            char state;
            if (!live_guard_state(&current.guard, &state) || state == 'T' || state == 't') {
                errno = EAGAIN;
                goto done;
            }
        }
        result = 0;
        goto done;
    }
    /* The 2.3.0 stock guard can launch a gateway as soon as the holder
     * disappears. Leave that role to stock. Its broker restart is disabled. */
    bool broker_with_held_guard = profile->pause_guard && role == ZB_VENDOR_BROKER && held &&
        zb_vendor_guard_paused(held, &current.guard);
    if (role != ZB_VENDOR_GUARD && ((current.guard.pid && !broker_with_held_guard) ||
        (role == ZB_VENDOR_GATEWAY && !current.broker.pid))) {
        errno = EBUSY;
        goto done;
    }
    if (!remaining_ms(deadline)) {
        errno = ETIMEDOUT;
        goto done;
    }

    if (execute(profile, role, directory, &executables[role], control, &child)) goto done;
    while (remaining_ms(deadline)) {
        guard_wait_progress(control);
        int running = child_running(child);
        if (running <= 0) {
            if (!running) errno = EIO;
            goto done;
        }
        if (!scan(profile, executables, scope, deadline, &current)) {
            pid_t found = role_process(&current, role)->pid;
            if (found) {
                if (found != child) {
                    result = fail(EEXIST);
                    goto done;
                }
                if (!check_broker_ready || stock_broker_ready(child)) {
                    result = 0;
                    goto done;
                }
            }
        } else if (errno != EAGAIN) {
            goto done;
        }
        if (remaining_ms(deadline)) usleep(20000);
    }
    errno = ETIMEDOUT;

done:
    if (child > 0 && result) {
        int error = errno;
        fail_launch(child);
        errno = error;
    }
    close(directory);
    return result;
}

int zb_vendor_restore(enum zb_vendor_layout layout, const struct zb_vendor_process *pending,
                      const struct zb_vendor_guard_control *control) {
    const struct profile *profile = find_profile(layout);
    return profile && profile->qualified ? launch(profile, ZB_VENDOR_GUARD, pending, NULL, control)
                                        : fail(ENOTSUP);
}

int zb_vendor_start(enum zb_vendor_layout layout, enum zb_vendor_role role,
                    const struct zb_vendor_process *held, const struct zb_vendor_guard_control *control) {
    const struct profile *profile = find_profile(layout);
    if (!profile || !profile->qualified) return fail(ENOTSUP);
    if (role != ZB_VENDOR_BROKER && role != ZB_VENDOR_GATEWAY) return fail(EINVAL);
    return launch(profile, role, NULL, held, control);
}
