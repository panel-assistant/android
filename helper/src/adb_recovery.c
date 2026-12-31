#define _GNU_SOURCE
#include "adb_recovery.h"
#include "guard_maintenance.h"
#include "identity.h"
#include "props.h"
#include "util.h"
#include "version.h"
#include <errno.h>
#include <dirent.h>
#include <fcntl.h>
#include <limits.h>
#include <poll.h>
#include <signal.h>
#include <stddef.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/socket.h>
#include <sys/file.h>
#include <sys/prctl.h>
#include <sys/mman.h>
#include <stdatomic.h>
#include <stdint.h>
#include <inttypes.h>
#include <pthread.h>
#include <sys/stat.h>
#include <sys/syscall.h>
#include <sys/vfs.h>
#include <sys/un.h>
#include <sys/wait.h>
#include <sys/resource.h>
#include <time.h>
#include <unistd.h>
#ifdef __ANDROID__
#include <android/log.h>
#endif

#ifndef ADB_RECOVERY_SOCKET
#define ADB_RECOVERY_SOCKET "hapaneld-adb-recovery"
#endif
#ifndef ADB_RECOVERY_LEASE_MS
#define ADB_RECOVERY_LEASE_MS 300000
#endif
#ifndef ADB_RECOVERY_SETPROP
#define ADB_RECOVERY_SETPROP "/system/bin/setprop"
#endif
#ifndef ADB_RECOVERY_SHELL
#define ADB_RECOVERY_SHELL "/system/bin/sh"
#endif
#define OUTPUT_LIMIT 32768
#define COMMAND_LIMIT 65536
#define MAX_EXECUTORS 4
static long long read_deadline;
typedef struct { _Atomic unsigned renewed; _Atomic int armed, recovering, recovered, ever_armed, actuator, security_unverified, expiry_logged, reopen_cause; _Atomic int groups[MAX_EXECUTORS]; } recovery_lease;
static recovery_lease *lease;
static int executing_slot = -1;
static int custody_lock = -1;
static char recovery_boot_id[65] = "unknown";
static long long recovery_owner_started_ms;
static long long now_ms(void) {
    struct timespec ts;
    if (clock_gettime(CLOCK_MONOTONIC, &ts)) return -1;
    return (long long)ts.tv_sec * 1000 + ts.tv_nsec / 1000000;
}
static void recovery_log_identity(void) {
    recovery_owner_started_ms = now_ms();
    int input = open("/proc/sys/kernel/random/boot_id", O_RDONLY | O_CLOEXEC);
    if (input < 0) return;
    char boot[65]; ssize_t count = read(input, boot, sizeof boot - 1);
    close(input);
    if (count <= 0) return;
    boot[count] = 0;
    boot[strcspn(boot, "\r\n")] = 0;
    if (strlen(boot) == 36 && strspn(boot, "0123456789abcdef-") == 36)
        memcpy(recovery_boot_id, boot, 37);
}
/* Diagnostic custody is separate from the actuator: a best-effort log never gates recovery.
 * The unsigned subtraction matches the guardian's wrap-safe lease observation. Record that
 * observation, rather than inflating the gap with time spent proving/retrying network recovery. */
static void note_recovery_cause(int cause) {
    int expected = 0;
    (void)atomic_compare_exchange_strong(&lease->reopen_cause, &expected, cause); /* 1=lease, 2=other */
}
static void log_lease_reopen(unsigned renewed_at, long long triggered_at, pid_t owner, const char *actor) {
    if (atomic_load(&lease->reopen_cause) != 1) return;
    if (atomic_exchange(&lease->expiry_logged, 1)) return;
    unsigned gap = (unsigned)((unsigned)triggered_at - renewed_at);
    char line[512];
    snprintf(line, sizeof line,
        "adb_lease event=reopen cause=lease gap_ms=%u lease_ms=%u renewed_ms=%lld triggered_ms=%lld reopened_ms=%lld helper_build=%s boot_id=%s owner_pid=%ld owner_started_ms=%lld pid=%ld actor=%s",
        gap, (unsigned)ADB_RECOVERY_LEASE_MS, triggered_at - gap, triggered_at, now_ms(),
        helper_build_id(), recovery_boot_id, (long)owner, recovery_owner_started_ms, (long)getpid(), actor);
#ifdef __ANDROID__
    /* liblog writes directly to logd, including for detached owners whose stderr is /dev/null. */
    (void)__android_log_write(ANDROID_LOG_WARN, "AdbLease", line);
#else
    fprintf(stderr, "%s\n", line);
#endif
}
static int write_all(int fd, const void *bytes, size_t count) {
    const char *p = bytes;
    while (count) {
        ssize_t n = send(fd, p, count, MSG_NOSIGNAL);
        if (n < 0 && errno == EINTR) continue;
        if (n <= 0) return -1;
        p += n; count -= (size_t)n;
    }
    return 0;
}
static int exact_read(int fd, void *bytes, size_t count) {
    char *p = bytes;
    while (count) {
        long long remaining = read_deadline - now_ms();
        if (remaining <= 0) return -1;
        struct pollfd ready = { .fd = fd, .events = POLLIN };
        int polled = poll(&ready, 1, remaining > INT_MAX ? INT_MAX : (int)remaining);
        if (polled < 0 && errno == EINTR) continue;
        if (polled <= 0) return -1;
        ssize_t n = recv(fd, p, count, MSG_DONTWAIT);
        if (n < 0 && (errno == EINTR || errno == EAGAIN || errno == EWOULDBLOCK)) continue;
        if (n <= 0) return -1;
        p += n; count -= (size_t)n;
    }
    return 0;
}
static int read_line(int fd, char *out, size_t capacity) {
    size_t used = 0;
    while (used + 1 < capacity) {
        char ch;
        if (exact_read(fd, &ch, 1)) return -1;
        if (ch == '\n') { out[used] = 0; return 0; }
        if (ch < 32 || ch > 126) return -1;
        out[used++] = ch;
    }
    return -1;
}
static int peer_allowed(int fd) {
    struct ucred peer; socklen_t size = sizeof peer;
    if (getsockopt(fd, SOL_SOCKET, SO_PEERCRED, &peer, &size)) return 0;
    return helper_resolve_caller(peer.uid) != HELPER_CALLER_NONE;
}
/* The lifecycle owner forks executors, so it must never create a reaper thread.
 * A stuck killed child occupies a bounded slot until a later tick reaps it. */
#define REAP_LIMIT 8
static pid_t pending_reaps[REAP_LIMIT];
static int reap_capacity(void) {
    int free_slot = -1;
    for (int i = 0; i < REAP_LIMIT; i++) {
        if (pending_reaps[i]) {
            pid_t done = waitpid(pending_reaps[i], NULL, WNOHANG);
            if (done == pending_reaps[i] || (done < 0 && errno == ECHILD)) pending_reaps[i] = 0;
        }
        if (!pending_reaps[i]) free_slot = i;
    }
    return free_slot;
}
static int bounded_reap(pid_t child, int *status) {
    long long until = now_ms() + 500;
    while (now_ms() < until) {
        pid_t done = waitpid(child, status, WNOHANG);
        if (done == child || (done < 0 && errno != EINTR)) return 0;
        usleep(1000);
    }
    int slot = reap_capacity();
    if (slot < 0) return -1;
    pending_reaps[slot] = child;
    return 1;
}
/* Every child has a separate process group; timeout also kills descendants holding a pipe open. */
static int capture(const char *path, char *const argv[], unsigned timeout, unsigned char *output,
                   size_t capacity, size_t *used, int *timed_out, int *truncated) {
    *used = 0; *timed_out = 0; *truncated = 0;
    if (reap_capacity() < 0) return -1;
    int pipes[2];
    if (pipe2(pipes, O_CLOEXEC)) return -1;
    pid_t parent = getpid();
    pid_t child = fork();
    if (!child) {
        if (prctl(PR_SET_PDEATHSIG, SIGKILL) || getppid() != parent) _exit(127);
        (void)setpgid(0, 0);
        if (executing_slot >= 0) atomic_store(&lease->groups[executing_slot], getpid());
        int null = open("/dev/null", O_RDONLY);
        if (null < 0 || dup2(null, 0) < 0 || dup2(pipes[1], 1) < 0 || dup2(pipes[1], 2) < 0) _exit(127);
        close(pipes[0]); close(pipes[1]); if (null > 2) close(null);
        char *const environment[] = {
            "PATH=/system/bin:/system/xbin:/usr/bin:/bin",
            "ANDROID_ROOT=/system", "ANDROID_DATA=/data", NULL
        };
        execve(path, argv, environment);
        _exit(127);
    }
    close(pipes[1]);
    if (child < 0) { close(pipes[0]); return -1; }
    (void)setpgid(child, child);
    if (executing_slot >= 0) atomic_store(&lease->groups[executing_slot], child);
    int flags = fcntl(pipes[0], F_GETFL, 0);
    if (flags >= 0) (void)fcntl(pipes[0], F_SETFL, flags | O_NONBLOCK);
    long long deadline = now_ms() + timeout;
    int status = 0, reaped = 0, eof = 0;
    while (!reaped || !eof) {
        unsigned char buffer[4096]; ssize_t n = -1;
        int drains = 0;
        while (drains++ < 16 && now_ms() < deadline && (n = read(pipes[0], buffer, sizeof buffer)) > 0) {
            size_t keep = (size_t)n;
            if (keep > capacity - *used) { keep = capacity - *used; *truncated = 1; }
            if (keep) memcpy(output + *used, buffer, keep);
            *used += keep;
        }
        if (!n) eof = 1;
        if (!reaped) {
            pid_t done = waitpid(child, &status, WNOHANG);
            if (done == child) reaped = 1;
            else if (done < 0 && errno != EINTR) { close(pipes[0]); return -1; }
        }
        if (reaped && eof) break;
        if (now_ms() >= deadline) {
            *timed_out = 1; (void)kill(-child, SIGKILL);
            if (!reaped) bounded_reap(child, &status);
            break;
        }
        struct pollfd pfd = { .fd = pipes[0], .events = POLLIN };
        (void)poll(&pfd, 1, 10);
    }
    /* A command that returns with detached descendants never owns processes past this request. */
    (void)kill(-child, SIGKILL);
    close(pipes[0]);
    if (executing_slot >= 0) atomic_store(&lease->groups[executing_slot], 0);
    return !*timed_out && WIFEXITED(status) ? WEXITSTATUS(status) : -1;
}
/* Reads come from the property area in process: a memory read that waits on init only while init
 * writes that same property, so it holds the actuator no longer than the old getprop child did. */
static int property(const char *name, char *out, size_t capacity) {
    return props_get(name, out, capacity);
}
/* Writes stay a setprop child the 2 s capture can kill, so a stalled init never holds the actuator. */
static int set_property(const char *name, const char *value) {
    char *const argv[] = { (char *)ADB_RECOVERY_SETPROP, (char *)name, (char *)value, NULL };
    unsigned char ignored[128]; size_t used; int timeout, truncated;
    return capture(ADB_RECOVERY_SETPROP, argv, 2000, ignored, sizeof ignored, &used, &timeout, &truncated) == 0 ? 0 : -1;
}
#define RECOVERY_FENCE "network-adb-recovery.fence"
#define AUTHORITY_PUBLICATION ".remote-debug-security-authority.v1.publish"
/* Root never edits SQLite or the authority record. Both old and new app authority loaders reject
 * the existing publication fence; the separate recovery fence also prevents concurrent resealing. */
static int fence_directory(void) {
#ifdef ADB_RECOVERY_FENCE_PARENT
    return open(ADB_RECOVERY_FENCE_PARENT, O_RDONLY | O_DIRECTORY | O_NOFOLLOW | O_CLOEXEC);
#else
    int absent = 0;
    for (size_t i = 0; i < HELPER_APP_PACKAGE_COUNT; i++) {
        const char *paths[] = { HELPER_APP_PACKAGES[i].data_dir, HELPER_APP_PACKAGES[i].user_dir };
        for (size_t j = 0; j < 2; j++) {
            int app = open(paths[j], O_RDONLY | O_DIRECTORY | O_NOFOLLOW | O_CLOEXEC);
            if (app < 0) { if (errno == ENOENT) { absent++; continue; } return -1; }
            int directory = openat(app, "no_backup", O_RDONLY | O_DIRECTORY | O_NOFOLLOW | O_CLOEXEC);
            if (directory < 0 && errno == ENOENT) {
                struct stat metadata;
                if (fstat(app, &metadata) || mkdirat(app, "no_backup", 0700)) { close(app); return -1; }
                directory = openat(app, "no_backup", O_RDONLY | O_DIRECTORY | O_NOFOLLOW | O_CLOEXEC);
                if (directory >= 0 && fchown(directory, metadata.st_uid, metadata.st_gid)) { close(directory); directory = -1; }
            }
            close(app); return directory;
        }
    }
    return absent == (int)(HELPER_APP_PACKAGE_COUNT * 2) ? -2 : -1;
#endif
}
static int recovery_fence(int create) {
    int directory = fence_directory();
    if (directory == -2) return 0; /* uninstall removed every possible authority with the app */
    if (directory < 0) return -1;
    int result = 0;
    if (create) {
        const char *names[] = { RECOVERY_FENCE, AUTHORITY_PUBLICATION };
        for (size_t i = 0; i < (create == 1 ? 2U : 1U); i++) {
            int file = openat(directory, names[i], O_WRONLY | O_CREAT | O_NOFOLLOW | O_NONBLOCK | O_CLOEXEC, 0600);
            struct stat metadata;
            if (file < 0 || fstat(file, &metadata) || !S_ISREG(metadata.st_mode) || fsync(file)) result = -1;
            if (file >= 0) close(file);
            if (result) break;
        }
    } else if (unlinkat(directory, RECOVERY_FENCE, 0) && errno != ENOENT) result = -1;
    if (fsync(directory)) result = -1;
    close(directory); return result;
}
/* Runtime-only stop closes every adbd listener, including alternate TCP/TLS ports. Persistent ON
 * remains the independent reboot fallback. Never call the app's durable explicit-OFF transition. */
#ifndef ADB_RECOVERY_TCP
#define ADB_RECOVERY_TCP "/proc/net/tcp"
#endif
#ifndef ADB_RECOVERY_TCP6
#define ADB_RECOVERY_TCP6 "/proc/net/tcp6"
#endif
static int tcp_listener(int network) {
    const char *paths[] = { ADB_RECOVERY_TCP, ADB_RECOVERY_TCP6 };
    for (size_t i = 0; i < 2; i++) {
        FILE *input = fopen(paths[i], "r");
        if (!input) return -1;
        char line[1024];
        while (fgets(line, sizeof line, input)) {
            unsigned port, state; char local[33];
            if (sscanf(line, "%*u: %32[0123456789abcdefABCDEF]:%x %*s %x", local, &port, &state) == 3 && port == 5555 && state == 10 &&
                (!network || strspn(local, "0") == strlen(local))) {
                fclose(input); return 1;
            }
        }
        int failed = ferror(input); fclose(input);
        if (failed) return -1;
    }
    return 0;
}
static int retire_security_authority(void) {
    int directory = fence_directory();
    if (directory == -2) return 0;
    if (directory < 0) return -1;
    int result = unlinkat(directory, "remote-debug-security-authority.v1", 0);
    if (result && errno == ENOENT) result = 0;
    if (fsync(directory)) result = -1;
    close(directory); return result;
}
static int set_network(int on) {
    if (on && recovery_fence(1)) {
        if (retire_security_authority()) {
            atomic_store(&lease->security_unverified, 1);
            fprintf(stderr, "hapaneld-adb-recovery: emergency network recovery; durable security authority invalidation unavailable\n");
        }
    }
    if (on) {
        char state[32];
        if (!property("init.svc.adbd", state, sizeof state) && !strcmp(state, "running") &&
            tcp_listener(1) == 1) return 0;
    } else {
        /* Every BEAT closes again: when adbd is already stopped with its runtime port off and no
         * listener, the writes would change nothing, so none is made. */
        char state[32], port[32];
        if (!property("init.svc.adbd", state, sizeof state) && !strcmp(state, "stopped") &&
            !property("service.adb.tcp.port", port, sizeof port) && !strcmp(port, "-1") &&
            tcp_listener(0) == 0) return 0;
    }
    if ((on && set_property("service.adb.listen_addrs", "")) ||
        set_property("service.adb.tcp.port", on ? "5555" : "-1") ||
        set_property(on ? "ctl.restart" : "ctl.stop", "adbd")) return -1;
    long long deadline = now_ms() + 3000;
    while (now_ms() < deadline) {
        char state[32];
        if (!property("init.svc.adbd", state, sizeof state) &&
            !strcmp(state, on ? "running" : "stopped") && tcp_listener(on) == on) return 0;
        usleep(50000);
    }
    return -1;
}
static int establish_boot_fallback(void) {
    char port[32];
    return !set_property("persist.adb.tcp.port", "5555") &&
        !property("persist.adb.tcp.port", port, sizeof port) && !strcmp(port, "5555") ? 0 : -1;
}
static int nonce_valid(const char *nonce) {
    if (strlen(nonce) != 64) return 0;
    for (size_t i = 0; i < 64; i++) if (!((nonce[i] >= '0' && nonce[i] <= '9') || (nonce[i] >= 'a' && nonce[i] <= 'f'))) return 0;
    return 1;
}
/* SHELL runs the caller's bytes as a root shell program. It is the one place in the helper where
 * request bytes reach a shell: admission is only the kernel peer uid (root or the app), not a fixed
 * command grammar. Returns 0 on success, 2 on client framing/socket I/O failure (not an executor
 * fault), and 1 on internal failure. */
static int execute_shell(int fd, unsigned timeout, size_t bytes, const unsigned char *prefix, size_t prefix_len) {
    char *command = malloc(bytes + 1);
    if (!command) return 1;
    if (prefix_len > bytes) prefix_len = bytes;
    if (prefix_len) memcpy(command, prefix, prefix_len);
    if (exact_read(fd, command + prefix_len, bytes - prefix_len) || memchr(command, 0, bytes)) { free(command); return 2; }
    command[bytes] = 0;
    unsigned char output[OUTPUT_LIMIT]; size_t used; int timed_out, truncated;
    char *const argv[] = { (char *)ADB_RECOVERY_SHELL, "-c", command, NULL };
    int exit_code = capture(ADB_RECOVERY_SHELL, argv, timeout, output, sizeof output, &used, &timed_out, &truncated);
    free(command);
    char header[128];
    int n = snprintf(header, sizeof header, "RESULT %d %d %d %zu\n", exit_code, timed_out, truncated, used);
    if (n <= 0 || (size_t)n >= sizeof header) return 1;
    return !write_all(fd, header, (size_t)n) && !write_all(fd, output, used) ? 0 : 2;
}
static void close_child_descriptors(int keep) {
    DIR *directory = opendir("/proc/self/fd");
    if (!directory) _exit(1);
    struct dirent *entry;
    while ((entry = readdir(directory))) {
        uint64_t fd = 0;
        if (parse_u64(entry->d_name, 3, INT_MAX, &fd) == 0 && (int)fd != keep && (int)fd != dirfd(directory))
            close((int)fd);
    }
    closedir(directory);
}
/* Two independent owners: guardian loss makes the socket owner reopen, and socket-owner loss
 * makes the guardian reopen. Neither relies on the app, the old helper, or app-data cleanup. */
static pid_t start_guardian(int server) {
    pid_t owner = getpid();
    pid_t guardian = fork();
    if (!guardian) {
        (void)server;
        close_child_descriptors(custody_lock);
        for (;;) {
            int owner_dead = getppid() != owner;
            int expired = atomic_load(&lease->armed);
            unsigned expiry_renewed_at = atomic_load(&lease->renewed);
            long long expiry_observed_at = now_ms();
            expired = expired &&
                (unsigned)((unsigned)expiry_observed_at - expiry_renewed_at) >= ADB_RECOVERY_LEASE_MS;
            if (owner_dead && !atomic_load(&lease->ever_armed)) _exit(0);
            if (owner_dead || expired) {
                int expected = 0;
                if (!owner_dead && !atomic_compare_exchange_strong(&lease->actuator, &expected, 2)) { usleep(20000); continue; }
                if (owner_dead) atomic_store(&lease->actuator, 2);
                else {
                    // A renewal can complete after the expiry sample and before the actuator is acquired.
                    expiry_renewed_at = atomic_load(&lease->renewed);
                    expiry_observed_at = now_ms();
                    if (!atomic_load(&lease->armed) ||
                        (unsigned)((unsigned)expiry_observed_at - expiry_renewed_at) < ADB_RECOVERY_LEASE_MS) {
                        atomic_store(&lease->actuator, 0);
                        usleep(20000);
                        continue;
                    }
                }
                note_recovery_cause(owner_dead ? 2 : 1);
                atomic_store(&lease->recovering, 1);
                atomic_store(&lease->recovered, 1);
                atomic_store(&lease->armed, 0);
                if (owner_dead) {
                    for (int i = 0; i < MAX_EXECUTORS; i++) {
                        int group = atomic_load(&lease->groups[i]);
                        if (group > 1) (void)kill(-group, SIGKILL);
                    }
                    usleep(200000);
                }
                while (set_network(1)) usleep(100000);
                if (expired && !owner_dead) log_lease_reopen(expiry_renewed_at, expiry_observed_at, owner, "guardian");
                atomic_store(&lease->recovering, 0);
                atomic_store(&lease->actuator, 0);
                if (owner_dead) _exit(0);
            }
            usleep(20000);
        }
    }
    return guardian;
}
#ifndef ADB_RECOVERY_DIRECTORY
#define ADB_RECOVERY_DIRECTORY "/data/local/panel-assistant-adb-recovery"
#endif
/* Capture the pathname before inspecting its inode. A bootstrap may replace "helper" at
 * any time; only the privately named captured inode belongs to this retirement. */
static int restore_custody(int directory, const char *custody) {
    /* linkat cannot replace a newer bootstrap's canonical executable. The source is
     * already inside our exclusive private directory, not the live pathname. */
    if (linkat(directory, custody, directory, "helper", 0)) return -1;
    return unlinkat(directory, custody, 0);
}
static int restore_executable(int directory, int executable, const char *custody) {
    if (!restore_custody(directory, custody) || errno == EEXIST) return 0;
    if (errno != ENOENT) return -1;
    int output = openat(directory, "helper", O_WRONLY | O_CREAT | O_EXCL | O_NOFOLLOW | O_CLOEXEC, 0700);
    if (output < 0) return errno == EEXIST ? 0 : -1;
    int result = 0;
    char bytes[8192]; ssize_t count;
    if (lseek(executable, 0, SEEK_SET) < 0) result = -1;
    while (!result && (count = read(executable, bytes, sizeof bytes)) != 0) {
        if (count < 0) { if (errno == EINTR) continue; result = -1; break; }
        ssize_t used = 0;
        while (used < count) {
            ssize_t written = write(output, bytes + used, (size_t)(count - used));
            if (written < 0 && errno == EINTR) continue;
            if (written <= 0) { result = -1; break; }
            used += written;
        }
    }
    if (fsync(output)) result = -1;
    close(output);
    if (result) (void)unlinkat(directory, "helper", 0);
    return result;
}
/* A cancelled retirement may have restored a byte-identical copy with a new inode. */
static int same_executable(int executable, int directory, const char *name, off_t size) {
    int file = openat(directory, name, O_RDONLY | O_NOFOLLOW | O_CLOEXEC);
    if (file < 0) return 0;
    struct stat metadata;
    int same = !fstat(file, &metadata) && S_ISREG(metadata.st_mode) && metadata.st_size == size;
    for (off_t offset = 0; same && offset < size;) {
        unsigned char a[8192], b[8192];
        size_t bytes = size - offset > (off_t)sizeof a ? sizeof a : (size_t)(size - offset);
        ssize_t first = pread(executable, a, bytes, offset);
        if (first < 0 && errno == EINTR) continue;
        ssize_t second = pread(file, b, bytes, offset);
        if (second < 0 && errno == EINTR) continue;
        if (first != (ssize_t)bytes || second != first || memcmp(a, b, bytes)) same = 0;
        offset += (off_t)bytes;
    }
    close(file); return same;
}
static void sweep_abandoned_stages(int directory);
static int acquire_custody_lock(int directory, long long limit);
static int retire_files(void) {
    int directory = open(ADB_RECOVERY_DIRECTORY, O_RDONLY | O_DIRECTORY | O_NOFOLLOW | O_CLOEXEC);
    if (directory < 0) return errno == ENOENT ? 0 : -1;
    int executable = open("/proc/self/exe", O_RDONLY | O_CLOEXEC);
    if (executable < 0) { close(directory); return -1; }
    char holder[64], custody[80];
    snprintf(holder, sizeof holder, ".retiring-%ld-%lld", (long)getpid(), now_ms());
    snprintf(custody, sizeof custody, "%s/helper", holder);
    int result = -1, captured = 0, removed = 0, foreign = 0, lock_unlinked = 0;
    struct stat self, installed;
    if (!helper_app_data_absent() || mkdirat(directory, holder, 0700)) goto done;
    /* The newly created root-only directory gives renameat an unoccupied target
     * on Android kernels predating renameat2. Capture precedes the inode check. */
    if (renameat(directory, "helper", directory, custody)) {
        if (errno != ENOENT || !helper_app_data_absent()) goto done;
    } else {
        captured = 1;
        if (fstat(executable, &self) || fstatat(directory, custody, &installed, AT_SYMLINK_NOFOLLOW) ||
            !helper_app_data_absent()) goto done;
        if (!S_ISREG(installed.st_mode) ||
            ((installed.st_dev != self.st_dev || installed.st_ino != self.st_ino) &&
             !same_executable(executable, directory, custody, self.st_size))) {
            /* A newer/foreign executable belongs to its bootstrap, not this obsolete owner. */
            foreign = 1;
            if (!restore_custody(directory, custody) || errno == EEXIST) {
                captured = 0;
                if (helper_app_data_absent()) result = 0;
            }
            goto done;
        }
        if (unlinkat(directory, custody, 0)) goto done;
        removed = 1;
    }
    if (unlinkat(directory, holder, AT_REMOVEDIR)) goto done;
    if (!helper_app_data_absent()) goto done;
    sweep_abandoned_stages(directory);
    if (custody_lock >= 0) {
        struct stat held_st, named_st;
        if (!fstat(custody_lock, &held_st) &&
            !fstatat(directory, ".lease-owner.lock", &named_st, AT_SYMLINK_NOFOLLOW) &&
            held_st.st_dev == named_st.st_dev && held_st.st_ino == named_st.st_ino) {
            if (unlinkat(directory, ".lease-owner.lock", 0) == 0) {
                lock_unlinked = 1;
                (void)fsync(directory);
            }
        }
    } else {
        int lfd = openat(directory, ".lease-owner.lock", O_RDWR | O_NOFOLLOW | O_CLOEXEC);
        if (lfd >= 0) {
            struct stat lst;
            if (!fstat(lfd, &lst) && S_ISREG(lst.st_mode) && lst.st_uid == 0 &&
                lst.st_nlink == 1 && flock(lfd, LOCK_EX | LOCK_NB) == 0) {
                (void)unlinkat(directory, ".lease-owner.lock", 0);
                (void)fsync(directory);
            }
            close(lfd);
        }
    }
    if (rmdir(ADB_RECOVERY_DIRECTORY) && errno != ENOENT && errno != ENOTEMPTY) goto done;
    if (helper_app_data_absent()) result = 0;
    else {
        if (mkdir(ADB_RECOVERY_DIRECTORY, 0700) && errno != EEXIST) goto done;
        close(directory);
        directory = open(ADB_RECOVERY_DIRECTORY, O_RDONLY | O_DIRECTORY | O_NOFOLLOW | O_CLOEXEC);
        if (directory < 0) { close(executable); return -1; }
    }
 done:
    if (result && captured) {
        if (removed) (void)restore_executable(directory, executable, custody);
        else (void)restore_custody(directory, custody);
    }
    if (result == 0 && !foreign && custody_lock >= 0) {
        close(custody_lock);
        custody_lock = -1;
    } else if (result != 0 && lock_unlinked && custody_lock >= 0) {
        close(custody_lock);
        custody_lock = -1;
        (void)acquire_custody_lock(directory, 0);
    }
    (void)unlinkat(directory, holder, AT_REMOVEDIR);
    close(executable); close(directory); return result;
}
int adb_recovery_owner_retire_files(void) { return retire_files(); }
static int owner_actuator(void) {
    int expected = 0;
    return atomic_compare_exchange_strong(&lease->actuator, &expected, 1);
}
/* Serialize launchers on the existing root-owned directory, leaving no retirement artifact. */
static int replacement_directory(void) {
    int fd = open(ADB_RECOVERY_DIRECTORY, O_RDONLY | O_DIRECTORY | O_NOFOLLOW | O_CLOEXEC);
    struct stat st;
    if (fd < 0) return -1;
    if (fstat(fd, &st) || st.st_uid || st.st_gid || (st.st_mode & 07777) != 0700) {
        close(fd); return -1;
    }
    long long until = now_ms() + 2000;
    while (flock(fd, LOCK_EX | LOCK_NB)) {
        if ((errno != EWOULDBLOCK && errno != EINTR) || now_ms() >= until) { close(fd); return -1; }
        usleep(20000);
    }
    return fd;
}
static int process_state(int process, char *state, unsigned long long *started) {
    int fd = openat(process, "stat", O_RDONLY | O_CLOEXEC);
    char line[4096];
    ssize_t n = fd < 0 ? -1 : read(fd, line, sizeof line - 1);
    if (fd >= 0) close(fd);
    if (n <= 0) return -1;
    line[n] = 0;
    char *at = strrchr(line, ')');
    if (!at || at[1] != ' ') return -1;
    at += 2; *state = *at;
    for (int field = 3; field < 22; field++) {
        at = strchr(at, ' ');
        if (!at) return -1;
        at++;
    }
    char *end;
    *started = strtoull(at, &end, 10);
    return end == at || (*end != ' ' && *end != '\n') ? -1 : 0;
}
/* Waiting on the stale executable, rather than a pre-signal child snapshot, also covers
 * a guardian or worker forked immediately before its owner dies. Never signal these children. */
static int stale_processes(const struct stat *old) {
    DIR *proc = opendir("/proc");
    if (!proc) return -1;
    pid_t self = getpid();
    struct dirent *entry; int found = 0;
    for (;;) {
        errno = 0;
        entry = readdir(proc);
        if (!entry) { if (errno) found = -1; break; }
        uint64_t pid = 0;
        if (parse_u64(entry->d_name, 1, INT_MAX, &pid) != 0 || (pid_t)pid == self) continue;
        int process = openat(dirfd(proc), entry->d_name, O_RDONLY | O_DIRECTORY | O_CLOEXEC);
        if (process < 0) {
            if (errno == ENOENT || errno == ESRCH || errno == ENOTDIR) continue;
            found = -1; break;
        }
        struct stat st; char state; unsigned long long started;
        if (fstat(process, &st)) { close(process); found = -1; break; }
        /* Native guardians and workers retain root; unrelated unprivileged processes
         * may legitimately deny /proc/exe inspection (e.g. dropped-privilege daemons). */
        if (st.st_uid) { close(process); continue; }
        if (fstatat(process, "exe", &st, 0)) {
            int vanished = errno == ENOENT || errno == ESRCH;
            close(process);
            if (vanished) continue; /* exited processes and kernel threads have no executable */
            found = -1; break;
        }
        if (st.st_dev == old->st_dev && st.st_ino == old->st_ino) {
            if (process_state(process, &state, &started)) { close(process); found = -1; break; }
            if (state != 'Z') found++;
        }
        close(process);
    }
    closedir(proc); return found;
}
#define REPLACEMENT_RETIRING ".replacement-retiring"
#define REPLACEMENT_RETIRING_TMP ".replacement-retiring.tmp"
#ifndef ADB_RECOVERY_BOOT_ID
#define ADB_RECOVERY_BOOT_ID "/proc/sys/kernel/random/boot_id"
#endif
#ifndef ADB_RECOVERY_STAGE_STALE_SECONDS
#define ADB_RECOVERY_STAGE_STALE_SECONDS 60
#endif
static int valid_boot_uuid(const char *s, size_t len) {
    if (len != 36) return 0;
    for (size_t i = 0; i < 36; i++) {
        int hyphen = i == 8 || i == 13 || i == 18 || i == 23;
        if (hyphen ? s[i] != '-'
                   : !((s[i] >= '0' && s[i] <= '9') || (s[i] >= 'a' && s[i] <= 'f')))
            return 0;
    }
    return 1;
}
static int current_recovery_boot_id(char out[37]) {
    int fd = open(ADB_RECOVERY_BOOT_ID, O_RDONLY | O_NOFOLLOW | O_CLOEXEC);
    if (fd < 0) return -1;
    char raw[64];
    ssize_t n;
    do n = read(fd, raw, sizeof raw); while (n < 0 && errno == EINTR);
    close(fd);
    if (n <= 0 || n == (ssize_t)sizeof raw) return -1;
    while (n > 0 && (raw[n - 1] == '\n' || raw[n - 1] == '\r')) n--;
    if (!valid_boot_uuid(raw, (size_t)n)) return -1;
    memcpy(out, raw, 36);
    out[36] = '\0';
    return 0;
}
static int hex32_exact(const char *s) {
    for (size_t i = 0; i < 32; i++) {
        char c = s[i];
        if (!((c >= '0' && c <= '9') || (c >= 'a' && c <= 'f'))) return 0;
    }
    return s[32] == '\0';
}
/* Sweep abandoned stage artifacts under the recovery directory lock without touching foreign
 * names (such as .stage-foreign) or any inode still executed by a live process. */
static void sweep_abandoned_stages(int directory) {
    int dupfd = openat(directory, ".", O_RDONLY | O_DIRECTORY | O_NOFOLLOW | O_CLOEXEC);
    if (dupfd < 0) return;
    DIR *stream = fdopendir(dupfd);
    if (!stream) { close(dupfd); return; }
    struct timespec wall;
    int have_wall = clock_gettime(CLOCK_REALTIME, &wall) == 0;
    int unlinked = 0;
    pid_t self = getpid();
    struct dirent *entry;
    while ((entry = readdir(stream)) != NULL) {
        const char *name = entry->d_name;
        struct stat st;
        if (!strncmp(name, ".ensure-", 8)) {
            const char *p = name + 8;
            const char *dash = strchr(p, '-');
            uint64_t pid = 0, seq = 0;
            char pid_buf[24];
            if (!dash || dash == p || (size_t)(dash - p) >= sizeof pid_buf) continue;
            memcpy(pid_buf, p, (size_t)(dash - p));
            pid_buf[dash - p] = '\0';
            if (parse_u64(pid_buf, 1, INT_MAX, &pid) != 0 ||
                parse_u64(dash + 1, 0, UINT64_MAX, &seq) != 0) continue;
            if (fstatat(directory, name, &st, AT_SYMLINK_NOFOLLOW) != 0 ||
                !S_ISREG(st.st_mode) || st.st_uid != 0 || st.st_nlink != 1) continue;
            if (stale_processes(&st) == 0 && unlinkat(directory, name, 0) == 0) unlinked = 1;
        } else if (!strncmp(name, ".retiring-", 10)) {
            const char *p = name + 10;
            const char *dash = strchr(p, '-');
            uint64_t pid = 0, stamp = 0;
            char pid_buf[24];
            if (!dash || dash == p || (size_t)(dash - p) >= sizeof pid_buf) continue;
            memcpy(pid_buf, p, (size_t)(dash - p));
            pid_buf[dash - p] = '\0';
            if (parse_u64(pid_buf, 1, INT_MAX, &pid) != 0 ||
                parse_u64(dash + 1, 0, UINT64_MAX, &stamp) != 0) continue;
            if ((pid_t)pid == self || (kill((pid_t)pid, 0) == 0 || errno != ESRCH)) continue;
            if (fstatat(directory, name, &st, AT_SYMLINK_NOFOLLOW) != 0 ||
                !S_ISDIR(st.st_mode) || st.st_uid != 0) continue;
            int sub = openat(directory, name, O_RDONLY | O_DIRECTORY | O_NOFOLLOW | O_CLOEXEC);
            if (sub < 0) continue;
            struct stat hst;
            int ok = 1;
            if (fstatat(sub, "helper", &hst, AT_SYMLINK_NOFOLLOW) == 0) {
                ok = S_ISREG(hst.st_mode) && hst.st_uid == 0 && hst.st_nlink == 1 &&
                     stale_processes(&hst) == 0 && unlinkat(sub, "helper", 0) == 0;
            } else if (errno != ENOENT) {
                ok = 0;
            }
            close(sub);
            if (ok && unlinkat(directory, name, AT_REMOVEDIR) == 0) unlinked = 1;
        } else if (!strncmp(name, ".stage-", 7) && hex32_exact(name + 7)) {
            if (!have_wall || fstatat(directory, name, &st, AT_SYMLINK_NOFOLLOW) != 0 ||
                !S_ISDIR(st.st_mode) || st.st_uid != 0) continue;
            if (wall.tv_sec - st.st_mtim.tv_sec < ADB_RECOVERY_STAGE_STALE_SECONDS) continue;
            int sub = openat(directory, name, O_RDONLY | O_DIRECTORY | O_NOFOLLOW | O_CLOEXEC);
            if (sub < 0) continue;
            struct stat hst;
            int ok = 1;
            if (fstatat(sub, "helper", &hst, AT_SYMLINK_NOFOLLOW) == 0) {
                ok = S_ISREG(hst.st_mode) && hst.st_uid == 0 && hst.st_nlink == 1 &&
                     stale_processes(&hst) == 0 && unlinkat(sub, "helper", 0) == 0;
            } else if (errno != ENOENT) {
                ok = 0;
            }
            close(sub);
            if (ok && unlinkat(directory, name, AT_REMOVEDIR) == 0) unlinked = 1;
        }
    }
    closedir(stream);
    if (unlinked) (void)fsync(directory);
}
#ifndef RENAME_NOREPLACE
#define RENAME_NOREPLACE 1U
#endif
static int rename_retiring_noreplace(int directory, const char *tmp) {
#if defined(__GLIBC__) && (__GLIBC__ > 2 || (__GLIBC__ == 2 && __GLIBC_MINOR__ >= 28))
    return renameat2(directory, tmp, directory, REPLACEMENT_RETIRING, RENAME_NOREPLACE);
#elif defined(SYS_renameat2)
    return (int)syscall(SYS_renameat2, directory, tmp, directory, REPLACEMENT_RETIRING, RENAME_NOREPLACE);
#else
    (void)directory; (void)tmp;
    errno = ENOSYS;
    return -1;
#endif
}
static int publish_retiring_tmp(int directory, const char *tmp) {
    if (!rename_retiring_noreplace(directory, tmp)) return 0;
    if (errno != ENOSYS && errno != EINVAL) return -1;
    if (linkat(directory, tmp, directory, REPLACEMENT_RETIRING, 0)) return -1;
    (void)unlinkat(directory, tmp, 0);
    return 0;
}
/* Finish an interrupted fallback linkat(tmp, .replacement-retiring) before unlinkat(tmp).
 * Only unlinks a sibling matching our own temp name and exact (dev, ino); any foreign link
 * leaves st_nlink != 1 so retiring_inode still fails closed. */
static void reap_retiring_tmp_link(int directory, const struct stat *metadata) {
    int duplicate = openat(directory, ".", O_RDONLY | O_DIRECTORY | O_NOFOLLOW | O_CLOEXEC);
    if (duplicate < 0) return;
    DIR *stream = fdopendir(duplicate);
    if (!stream) { close(duplicate); return; }
    static const char prefix[] = REPLACEMENT_RETIRING_TMP ".";
    int unlinked = 0;
    struct dirent *entry;
    while ((entry = readdir(stream)) != NULL) {
        if (strncmp(entry->d_name, prefix, sizeof prefix - 1) != 0) continue;
        uint64_t pid = 0;
        if (parse_u64(entry->d_name + sizeof prefix - 1, 1, INT_MAX, &pid) != 0) continue;
        struct stat st;
        if (fstatat(directory, entry->d_name, &st, AT_SYMLINK_NOFOLLOW) == 0 &&
            st.st_dev == metadata->st_dev && st.st_ino == metadata->st_ino &&
            unlinkat(directory, entry->d_name, 0) == 0)
            unlinked = 1;
    }
    closedir(stream);
    if (unlinked) (void)fsync(directory);
}
/* This is only the inode still owed a drain, not a process id or permission to signal.
 * A durable receipt prevents a failed launcher from losing custody after its owner exits. */
static int retiring_inode(int directory, struct stat *old, struct stat *receipt) {
    int fd = openat(directory, REPLACEMENT_RETIRING, O_RDONLY | O_NONBLOCK | O_NOFOLLOW | O_CLOEXEC);
    if (fd < 0) return errno == ENOENT ? 0 : -1;
    struct stat metadata;
    char text[128], expected[128]; uintmax_t device, inode; char extra;
    if (fstat(fd, &metadata) || !S_ISREG(metadata.st_mode) || metadata.st_uid || metadata.st_gid ||
        (metadata.st_mode & 07777) != 0600) { close(fd); return -1; }
    if (metadata.st_nlink == 2) {
        reap_retiring_tmp_link(directory, &metadata);
        if (fstat(fd, &metadata)) { close(fd); return -1; }
    }
    if (metadata.st_nlink != 1) { close(fd); return -1; }
    ssize_t n = read(fd, text, sizeof text - 1);
    close(fd);
    if (n <= 0 || metadata.st_size != n) return -1;
    text[n] = 0;
    char boot[37];
    int v2 = sscanf(text, "RETIRING 2 %36s %ju %ju%c", boot, &device, &inode, &extra) == 4 &&
             extra == '\n' && valid_boot_uuid(boot, strlen(boot)) && inode != 0;
    if (v2) {
        int count = snprintf(expected, sizeof expected, "RETIRING 2 %s %ju %ju\n", boot, device, inode);
        if (count != n || memcmp(text, expected, (size_t)n) ||
            (uintmax_t)(dev_t)device != device || (uintmax_t)(ino_t)inode != inode) return -1;
        char cur_boot[37];
        if (current_recovery_boot_id(cur_boot) != 0) return -1;
        struct stat named;
        if (fstatat(directory, REPLACEMENT_RETIRING, &named, AT_SYMLINK_NOFOLLOW) ||
            named.st_dev != metadata.st_dev || named.st_ino != metadata.st_ino) return -1;
        if (strcmp(boot, cur_boot) != 0) {
            if (unlinkat(directory, REPLACEMENT_RETIRING, 0) || fsync(directory)) return -1;
            return 0;
        }
    } else {
        if (sscanf(text, "RETIRING 1 %ju %ju%c", &device, &inode, &extra) != 3 || extra != '\n' || !inode) return -1;
        int count = snprintf(expected, sizeof expected, "RETIRING 1 %ju %ju\n", device, inode);
        if (count != n || memcmp(text, expected, (size_t)n) ||
            (uintmax_t)(dev_t)device != device || (uintmax_t)(ino_t)inode != inode) return -1;
        struct stat named;
        if (fstatat(directory, REPLACEMENT_RETIRING, &named, AT_SYMLINK_NOFOLLOW) ||
            named.st_dev != metadata.st_dev || named.st_ino != metadata.st_ino) return -1;
    }
    memset(old, 0, sizeof *old); old->st_dev = (dev_t)device; old->st_ino = (ino_t)inode;
    if (receipt) *receipt = metadata;
    return 1;
}
static int record_retiring_inode(int directory, const struct stat *old) {
    struct stat recorded, receipt;
    int existing = retiring_inode(directory, &recorded, &receipt);
    if (existing < 0 || (existing && (recorded.st_dev != old->st_dev || recorded.st_ino != old->st_ino))) return -1;
    if (existing) {
        int fd = openat(directory, REPLACEMENT_RETIRING, O_RDONLY | O_NONBLOCK | O_NOFOLLOW | O_CLOEXEC);
        struct stat metadata;
        int failed = fd < 0 || fstat(fd, &metadata) || metadata.st_dev != receipt.st_dev ||
            metadata.st_ino != receipt.st_ino || fsync(fd);
        if (fd >= 0 && close(fd)) failed = 1;
        return failed || fsync(directory) ? -1 : 0;
    }
    char cur_boot[37];
    if (current_recovery_boot_id(cur_boot) != 0) return -1;
    char tmp[64];
    snprintf(tmp, sizeof tmp, REPLACEMENT_RETIRING_TMP ".%ld", (long)getpid());
    (void)unlinkat(directory, tmp, 0);
    int fd = openat(directory, tmp, O_WRONLY | O_CREAT | O_EXCL | O_NOFOLLOW | O_CLOEXEC, 0600);
    if (fd < 0) return -1;
    struct stat metadata;
    char text[128];
    int count = snprintf(text, sizeof text, "RETIRING 2 %s %ju %ju\n", cur_boot, (uintmax_t)old->st_dev, (uintmax_t)old->st_ino);
    int failed = count <= 0 || (size_t)count >= sizeof text ||
        fstat(fd, &metadata) || !S_ISREG(metadata.st_mode) || metadata.st_uid || metadata.st_gid ||
        metadata.st_nlink != 1 || (metadata.st_mode & 07777) != 0600 ||
        write(fd, text, (size_t)count) != count || fsync(fd);
    if (close(fd)) failed = 1;
    if (failed || publish_retiring_tmp(directory, tmp)) {
        (void)unlinkat(directory, tmp, 0);
        return -1;
    }
    return fsync(directory) ? -1 : 0;
}
static int drain_retiring_inode(int directory, const struct stat *old, long long deadline) {
    struct stat recorded, receipt, current;
    if (retiring_inode(directory, &recorded, &receipt) != 1 ||
        recorded.st_dev != old->st_dev || recorded.st_ino != old->st_ino) return -1;
    int result = -1;
    long long until = deadline > 0 ? deadline : now_ms() + 6000;
    while (now_ms() < until) {
        int remaining = stale_processes(old);
        if (!remaining) { result = 0; break; }
        if (remaining < 0) break;
        usleep(20000);
    }
    if (!result && (retiring_inode(directory, &recorded, &current) != 1 ||
        current.st_dev != receipt.st_dev || current.st_ino != receipt.st_ino ||
        recorded.st_dev != old->st_dev || recorded.st_ino != old->st_ino ||
        unlinkat(directory, REPLACEMENT_RETIRING, 0) || fsync(directory))) result = -1;
    return result;
}
static int digits(const char **text, size_t limit) {
    size_t count = 0;
    while (count < limit && (*text)[count] >= '0' && (*text)[count] <= '9') count++;
    *text += count;
    return count > 0 && (**text < '0' || **text > '9');
}
/* The canonical image, or one a launcher's rename-over displaced. Pre-3.18 kernels swap
 * names on rename, so the displaced owner reports the publisher's exclusive stage name:
 * Panel Assistant's .stage-<32 hex>/helper or this helper's .ensure-<pid>-<sequence>. */
static int recovery_image(const char *executable) {
    size_t length = strlen(ADB_RECOVERY_DIRECTORY);
    if (strncmp(executable, ADB_RECOVERY_DIRECTORY, length)) return 0;
    const char *rest = executable + length;
    if (!strcmp(rest, "/helper") || !strcmp(rest, "/helper (deleted)")) return 1;
    if (!strncmp(rest, "/.stage-", 8)) {
        rest += 8;
        for (int i = 0; i < 32; i++, rest++)
            if (!((*rest >= '0' && *rest <= '9') || (*rest >= 'a' && *rest <= 'f'))) return 0;
        return !strcmp(rest, "/helper (deleted)");
    }
    if (strncmp(rest, "/.ensure-", 9)) return 0;
    rest += 9;
    if (!digits(&rest, 10) || *rest++ != '-' || !digits(&rest, 10)) return 0;
    return !strcmp(rest, " (deleted)");
}
static int ensure_startup_current(int directory);
static int ensure_wait(int fd, short events, long long deadline);
static int connect_bounded(int fd, const struct sockaddr *address, socklen_t length, long long deadline) {
    if (deadline <= 0) deadline = now_ms() + 5000;
    if (!connect(fd, address, length)) return 0;
    if (errno != EINPROGRESS || ensure_wait(fd, POLLOUT, deadline)) return -1;
    int error = 0; socklen_t size = sizeof error;
    return getsockopt(fd, SOL_SOCKET, SO_ERROR, &error, &size) || error ? -1 : 0;
}
/* 1: already current; 0: safely retired; -1: refuse. RECOVER is supported by shipped daemons. */
static int replace_incumbent(const struct sockaddr_un *address, socklen_t length, int directory,
                             pid_t expected_owner, long long deadline) {
    long long io_deadline = deadline > 0 ? deadline : now_ms() + 5000;
    int flags = SOCK_STREAM | SOCK_CLOEXEC | SOCK_NONBLOCK;
    int fd = socket(AF_UNIX, flags, 0), process = -1, result = -1;
    if (fd < 0) return -1;
    if (connect_bounded(fd, (const struct sockaddr *)address, length, io_deadline)) goto done;
    struct timeval timeout = { .tv_sec = deadline > 0 ? 2 : 5 };
    (void)setsockopt(fd, SOL_SOCKET, SO_SNDTIMEO, &timeout, sizeof timeout);
    struct ucred peer; socklen_t size = sizeof peer;
    if (getsockopt(fd, SOL_SOCKET, SO_PEERCRED, &peer, &size) || peer.uid || peer.pid <= 1 ||
        (expected_owner > 1 && peer.pid != expected_owner)) goto done;
    pid_t owner = peer.pid;
    char path[64], executable[PATH_MAX];
    snprintf(path, sizeof path, "/proc/%ld", (long)owner);
    process = open(path, O_RDONLY | O_DIRECTORY | O_CLOEXEC);
    if (process < 0) goto done;
    ssize_t n = readlinkat(process, "exe", executable, sizeof executable - 1);
    if (n <= 0 || n == (ssize_t)sizeof executable - 1) goto done;
    executable[n] = 0;
    if (!recovery_image(executable)) goto done;
    struct stat old, current; char state; unsigned long long started, checked;
    if (fstatat(process, "exe", &old, 0) || !S_ISREG(old.st_mode) || old.st_uid || old.st_gid ||
        (old.st_mode & 07777) != 0700 || old.st_nlink > 1 ||
        process_state(process, &state, &started) || state == 'Z') goto done;
    char response[160], build[65], extra; int managed, hold, security;
    read_deadline = io_deadline;
    if (write_all(fd, "STATUS\n", 7) || read_line(fd, response, sizeof response) ||
        sscanf(response, "READY 1 %64s %d %d %d %c", build, &managed, &hold, &security, &extra) != 4 ||
        !nonce_valid(build) || managed < 0 || managed > 1 || hold < 0 || hold > 1 || security < 0 || security > 1) goto done;
    if (!strcmp(build, helper_build_id())) { result = 1; goto done; }
    /* Prove this launch is still current and custody is clean before RECOVER mutates incumbent state. */
    struct stat recorded;
    int existing = retiring_inode(directory, &recorded, NULL);
    if ((expected_owner > 1 && !ensure_startup_current(directory)) ||
        existing < 0 || (existing && (recorded.st_dev != old.st_dev || recorded.st_ino != old.st_ino))) goto done;
    close(fd); fd = socket(AF_UNIX, flags, 0);
    if (fd < 0 || connect_bounded(fd, (const struct sockaddr *)address, length, io_deadline) ||
        getsockopt(fd, SOL_SOCKET, SO_PEERCRED, &peer, &size) || peer.uid || peer.pid != owner) goto done;
    (void)setsockopt(fd, SOL_SOCKET, SO_SNDTIMEO, &timeout, sizeof timeout);
    read_deadline = io_deadline;
    const char *recover = "RECOVER 0000000000000000000000000000000000000000000000000000000000000000\n";
    if (write_all(fd, recover, strlen(recover)) || read_line(fd, response, sizeof response) || strcmp(response, "OK")) goto done;
    char service[32];
    if (property("init.svc.adbd", service, sizeof service) || strcmp(service, "running") || tcp_listener(1) != 1) goto done;
    /* Older Android kernels lack pidfd. Recheck retained /proc identity and executable
     * immediately before signalling, as in the ordinary helper replacement discipline. */
    if (expected_owner > 1 && !ensure_startup_current(directory)) goto done;
    if (record_retiring_inode(directory, &old)) goto done;
    struct stat pinned, reached;
    if (fstat(process, &pinned) || stat(path, &reached) || pinned.st_dev != reached.st_dev || pinned.st_ino != reached.st_ino ||
        fstatat(process, "exe", &current, 0) || current.st_dev != old.st_dev || current.st_ino != old.st_ino ||
        process_state(process, &state, &checked) || checked != started || state == 'Z' || kill(owner, SIGTERM)) goto done;
    result = drain_retiring_inode(directory, &old, deadline);
 done:
    if (process >= 0) close(process);
    if (fd >= 0) close(fd);
    return result;
}
#define ENSURE_TOTAL_MS 25000
#define ENSURE_PROBE_MS 500
#define ENSURE_SOURCE_LIMIT (8u * 1024u * 1024u)
#define ENSURE_CHILD_LIMIT 2
static _Atomic unsigned ensure_children, ensure_sequence;

static int ensure_live(long long deadline) { long long now = now_ms(); return now >= 0 && now < deadline; }
static int ensure_metadata(const struct stat *st) {
    return S_ISREG(st->st_mode) && !st->st_uid && !st->st_gid &&
        (st->st_mode & 07777) == 0700 && st->st_nlink == 1;
}
static int ensure_same(const struct stat *a, const struct stat *b) {
    return a->st_dev == b->st_dev && a->st_ino == b->st_ino;
}
static int ensure_directory_current(int fd) {
    struct stat held, named;
    return !fstat(fd, &held) && !lstat(ADB_RECOVERY_DIRECTORY, &named) &&
        S_ISDIR(named.st_mode) && !named.st_uid && !named.st_gid &&
        (named.st_mode & 07777) == 0700 && ensure_same(&held, &named);
}
/* A superseded publication must never acquire or mutate incumbent custody. */
static int ensure_startup_current(int directory) {
    int fd = open("/proc/self/exe", O_RDONLY | O_CLOEXEC);
    struct stat self, installed;
    int valid = fd >= 0 && ensure_directory_current(directory) && !fstat(fd, &self) &&
        ensure_metadata(&self) && !fstatat(directory, "helper", &installed, AT_SYMLINK_NOFOLLOW) &&
        ensure_metadata(&installed) && ensure_same(&self, &installed);
    if (fd >= 0) close(fd);
    return valid;
}
static int ensure_wait(int fd, short events, long long deadline) {
    for (;;) {
        long long now = now_ms();
        if (now < 0 || now >= deadline) return -1;
        struct pollfd ready = { .fd = fd, .events = events };
        int n = poll(&ready, 1, (int)(deadline - now));
        if (n < 0 && errno == EINTR) continue;
        return n > 0 && ensure_live(deadline) && !(ready.revents & POLLNVAL) ? 0 : -1;
    }
}
/* Ordinary connections use only their own absolute deadline, never read_deadline. */
static int ensure_status(long long deadline) {
    int fd = socket(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC | SOCK_NONBLOCK, 0), process = -1, result = 0;
    if (fd < 0 || !ensure_live(deadline)) goto done;
    struct sockaddr_un address = { .sun_family = AF_UNIX };
    size_t length = strlen(ADB_RECOVERY_SOCKET);
    if (length + 1 > sizeof address.sun_path) goto done;
    memcpy(address.sun_path + 1, ADB_RECOVERY_SOCKET, length);
    if (connect(fd, (struct sockaddr *)&address, offsetof(struct sockaddr_un, sun_path) + 1 + length)) {
        if (errno != EINPROGRESS || ensure_wait(fd, POLLOUT, deadline)) goto done;
        int error; socklen_t size = sizeof error;
        if (getsockopt(fd, SOL_SOCKET, SO_ERROR, &error, &size) || error) goto done;
    }
    struct ucred peer; socklen_t size = sizeof peer;
    if (getsockopt(fd, SOL_SOCKET, SO_PEERCRED, &peer, &size) || peer.uid || peer.pid <= 1) goto done;
    char path[64], executable[PATH_MAX];
    snprintf(path, sizeof path, "/proc/%ld", (long)peer.pid);
    process = open(path, O_RDONLY | O_DIRECTORY | O_CLOEXEC);
    if (process < 0) goto done;
    ssize_t n = readlinkat(process, "exe", executable, sizeof executable - 1);
    if (n < 0 || n == (ssize_t)sizeof executable - 1) goto done;
    executable[n] = 0;
    struct stat self_image, peer_image;
    int own_image = !stat("/proc/self/exe", &self_image) && !fstatat(process, "exe", &peer_image, 0) &&
        ensure_same(&self_image, &peer_image);
    if (!own_image && !recovery_image(executable)) goto done;
    struct stat image, pinned, reached; char state; unsigned long long started, checked;
    if (fstatat(process, "exe", &image, 0) || !S_ISREG(image.st_mode) || image.st_uid || image.st_gid ||
        (!own_image && (image.st_mode & 07777) != 0700) || (image.st_mode & 0022) || image.st_nlink > 1 ||
        fstat(process, &pinned) || process_state(process, &state, &started) || state == 'Z') goto done;
    const char request[] = "STATUS\n"; size_t sent = 0;
    while (sent < sizeof request - 1) {
        if (ensure_wait(fd, POLLOUT, deadline)) goto done;
        n = send(fd, request + sent, sizeof request - 1 - sent, MSG_NOSIGNAL | MSG_DONTWAIT);
        if (n < 0 && (errno == EINTR || errno == EAGAIN || errno == EWOULDBLOCK)) continue;
        if (n <= 0) goto done;
        sent += (size_t)n;
    }
    char response[160]; size_t used = 0;
    for (;;) {
        if (used + 1 >= sizeof response || ensure_wait(fd, POLLIN, deadline)) goto done;
        char ch; n = recv(fd, &ch, 1, MSG_DONTWAIT);
        if (n < 0 && (errno == EINTR || errno == EAGAIN || errno == EWOULDBLOCK)) continue;
        if (n != 1) goto done;
        if (ch == '\n') { response[used] = 0; break; }
        if (ch < 32 || ch > 126) goto done;
        response[used++] = ch;
    }
    char build[65];
    if (used != 78 || memcmp(response, "READY 1 ", 8) || response[72] != ' ' ||
        response[74] != ' ' || response[76] != ' ' ||
        (response[73] != '0' && response[73] != '1') ||
        (response[75] != '0' && response[75] != '1') ||
        (response[77] != '0' && response[77] != '1')) goto done;
    memcpy(build, response + 8, 64); build[64] = 0;
    if (!nonce_valid(build) || strcmp(build, helper_build_id()) || stat(path, &reached) || !ensure_same(&pinned, &reached) ||
        process_state(process, &state, &checked) || state == 'Z' || checked != started ||
        fstatat(process, "exe", &reached, 0) || !ensure_same(&image, &reached) || !ensure_live(deadline)) goto done;
    result = 1;
 done:
    if (process >= 0) close(process);
    if (fd >= 0) close(fd);
    return result;
}

/* Publication owns only its exclusive stage. Canonical state is never rolled back on failure. */
static int ensure_publish(long long deadline) {
    int source = -1, parent = -1, directory = -1, writer = -1, pin = -1, result = -1, staged = 0;
    struct stat original, stage = {0}, st, before = {0}; int existed = 0;
    char parent_path[PATH_MAX], stage_name[80];
    size_t path_size = strlen(ADB_RECOVERY_DIRECTORY);
    if (path_size >= sizeof parent_path) goto done;
    memcpy(parent_path, ADB_RECOVERY_DIRECTORY, path_size + 1);
    char *leaf = strrchr(parent_path, '/');
    if (!leaf || leaf == parent_path || !leaf[1]) goto done;
    *leaf++ = 0;
    source = open("/proc/self/exe", O_RDONLY | O_CLOEXEC);
    if (source < 0 || fstat(source, &original) || !S_ISREG(original.st_mode) || original.st_uid || original.st_gid ||
        !(original.st_mode & 0111) || original.st_size <= 0 || original.st_size > ENSURE_SOURCE_LIMIT) goto done;
    parent = open(parent_path, O_RDONLY | O_DIRECTORY | O_NOFOLLOW | O_CLOEXEC);
    if (parent < 0 || fstat(parent, &st) || st.st_uid || (st.st_mode & 0022)) goto done;
    if (mkdirat(parent, leaf, 0700) && errno != EEXIST) goto done;
    directory = openat(parent, leaf, O_RDONLY | O_DIRECTORY | O_NOFOLLOW | O_CLOEXEC);
    if (directory < 0 || !ensure_directory_current(directory)) goto done;
    long long lock_until = now_ms() + 2000;
    if (lock_until > deadline) lock_until = deadline;
    while (flock(directory, LOCK_EX | LOCK_NB)) {
        if ((errno != EWOULDBLOCK && errno != EINTR) || !ensure_live(lock_until)) goto done;
        usleep(20000);
    }
    if (!ensure_live(deadline) || !ensure_directory_current(directory) || fsync(directory) || fsync(parent)) goto done;
    if (!fstatat(directory, "helper", &before, AT_SYMLINK_NOFOLLOW)) { if (!ensure_metadata(&before)) goto done; existed = 1; }
    else if (errno != ENOENT) goto done;
    for (unsigned attempt = 0; attempt < 8; attempt++) {
        snprintf(stage_name, sizeof stage_name, ".ensure-%ld-%u", (long)getpid(), atomic_fetch_add(&ensure_sequence, 1));
        writer = openat(directory, stage_name, O_WRONLY | O_CREAT | O_EXCL | O_NOFOLLOW | O_CLOEXEC, 0700);
        if (writer >= 0) break;
        if (errno != EEXIST) goto done;
    }
    if (writer < 0 || fstat(writer, &stage)) goto done;
    staged = 1;
    if (fchown(writer, 0, 0) || fchmod(writer, 0700) || fstat(writer, &stage) || !ensure_metadata(&stage)) goto done;
    off_t copied = 0;
    while (copied < original.st_size) {
        char bytes[16384]; size_t amount = (size_t)(original.st_size - copied);
        if (amount > sizeof bytes) amount = sizeof bytes;
        if (!ensure_live(deadline)) goto done;
        ssize_t n = read(source, bytes, amount);
        if (n < 0 && errno == EINTR) continue;
        if (n <= 0) goto done;
        size_t written = 0;
        while (written < (size_t)n) {
            if (!ensure_live(deadline)) goto done;
            ssize_t w = write(writer, bytes + written, (size_t)n - written);
            if (w < 0 && errno == EINTR) continue;
            if (w <= 0) goto done;
            written += (size_t)w;
        }
        copied += n;
    }
    char excess;
    if (read(source, &excess, 1) != 0 || fstat(source, &st) || !ensure_same(&original, &st) ||
        original.st_size != st.st_size || original.st_mtim.tv_sec != st.st_mtim.tv_sec ||
        original.st_mtim.tv_nsec != st.st_mtim.tv_nsec || original.st_ctim.tv_sec != st.st_ctim.tv_sec ||
        original.st_ctim.tv_nsec != st.st_ctim.tv_nsec || fsync(writer)) goto done;
    /* No writable alias may survive actual exec (ETXTBSY), even if its pin is read-only. */
    if (close(writer)) { writer = -1; goto done; }
    writer = -1;
    pin = openat(directory, stage_name, O_RDONLY | O_NOFOLLOW | O_CLOEXEC);
    if (pin < 0 || fstat(pin, &st) || !ensure_metadata(&st) || !ensure_same(&stage, &st) || st.st_size != original.st_size) goto done;
    if (!ensure_live(deadline) || !ensure_directory_current(directory)) goto done;
    if (!fstatat(directory, "helper", &st, AT_SYMLINK_NOFOLLOW)) {
        if (!existed || !ensure_metadata(&st) || !ensure_same(&before, &st)) goto done;
    } else if (errno != ENOENT || existed) goto done;
    if (renameat(directory, stage_name, directory, "helper")) goto done;
    staged = 0;
    if (fsync(directory) || !ensure_directory_current(directory) ||
        fstatat(directory, "helper", &st, AT_SYMLINK_NOFOLLOW) || !ensure_metadata(&st) ||
        !ensure_same(&stage, &st) || !ensure_live(deadline)) goto done;
    result = pin; pin = -1;
 done:
    if (writer >= 0) close(writer);
    if (staged && directory >= 0 && !fstatat(directory, stage_name, &st, AT_SYMLINK_NOFOLLOW) && ensure_same(&stage, &st))
        (void)unlinkat(directory, stage_name, 0);
    if (pin >= 0) close(pin);
    if (source >= 0) close(source);
    if (directory >= 0) close(directory); /* Release publication flock before the child starts. */
    if (parent >= 0) close(parent);
    return result;
}

typedef struct { pthread_mutex_t mutex; pthread_cond_t ready; int assigned; pid_t pid; } ensure_reaper;
static void *ensure_reap(void *argument) {
    ensure_reaper *job = argument;
    pthread_mutex_lock(&job->mutex);
    while (!job->assigned) pthread_cond_wait(&job->ready, &job->mutex);
    pid_t pid = job->pid;
    pthread_mutex_unlock(&job->mutex);
    if (pid > 0) while (waitpid(pid, NULL, 0) < 0 && errno == EINTR) {}
    pthread_cond_destroy(&job->ready); pthread_mutex_destroy(&job->mutex); free(job);
    atomic_fetch_sub(&ensure_children, 1);
    return NULL;
}
static ensure_reaper *ensure_reserve(void) {
    if (atomic_fetch_add(&ensure_children, 1) >= ENSURE_CHILD_LIMIT) { atomic_fetch_sub(&ensure_children, 1); return NULL; }
    ensure_reaper *job = calloc(1, sizeof *job);
    if (!job) goto failed;
    if (pthread_mutex_init(&job->mutex, NULL)) goto free_job;
    if (pthread_cond_init(&job->ready, NULL)) goto destroy_mutex;
    pthread_attr_t attr;
    if (pthread_attr_init(&attr)) goto destroy_cond;
    pthread_t thread;
    int error = pthread_attr_setdetachstate(&attr, PTHREAD_CREATE_DETACHED);
    if (!error) error = pthread_create(&thread, &attr, ensure_reap, job);
    pthread_attr_destroy(&attr);
    if (!error) return job;
 destroy_cond: pthread_cond_destroy(&job->ready);
 destroy_mutex: pthread_mutex_destroy(&job->mutex);
 free_job: free(job);
 failed: atomic_fetch_sub(&ensure_children, 1); return NULL;
}
static void ensure_assign(ensure_reaper *job, pid_t pid) {
    pthread_mutex_lock(&job->mutex); job->pid = pid; job->assigned = 1;
    pthread_cond_signal(&job->ready); pthread_mutex_unlock(&job->mutex);
}
/* Existing descriptors may exceed a limit lowered before helper startup. New descriptors
 * opened concurrently cannot exceed the current limit; scan existing ones before fork. */
static int ensure_close_bound(long long deadline) {
    struct rlimit limit;
    if (getrlimit(RLIMIT_NOFILE, &limit) || limit.rlim_cur == RLIM_INFINITY ||
        limit.rlim_cur > 1048576) return -1;
    int bound = (int)limit.rlim_cur, valid = 1;
    DIR *fds = opendir("/proc/self/fd");
    if (!fds) return -1;
    size_t entries = 0;
    for (;;) {
        if (!ensure_live(deadline)) { valid = 0; break; }
        errno = 0;
        struct dirent *entry = readdir(fds);
        if (!entry) { if (errno) valid = 0; break; }
        if (++entries > 1048578) { valid = 0; break; }
        if (!strcmp(entry->d_name, ".") || !strcmp(entry->d_name, "..")) continue;
        unsigned fd = 0;
        for (const char *p = entry->d_name; *p; p++) {
            if (*p < '0' || *p > '9' || fd > (1048575u - (unsigned)(*p - '0')) / 10u) { valid = 0; break; }
            fd = fd * 10u + (unsigned)(*p - '0');
        }
        if (!valid) break;
        if (fd + 1 > (unsigned)bound) bound = (int)fd + 1;
    }
    if (closedir(fds)) valid = 0;
    return valid ? bound : -1;
}
static int ensure_spawn(int executable, ensure_reaper *job, long long deadline) {
    int errors[2] = {-1,-1}, null = -1, result = -1;
    int close_bound = ensure_close_bound(deadline);
    char path[64]; snprintf(path, sizeof path, "/proc/self/fd/%d", executable);
    char *const argv[] = { "hapaneld-helper", "--adb-recovery", NULL };
    char *const environment[] = { "PATH=/system/bin:/vendor/bin", "ANDROID_ROOT=/system", "ANDROID_DATA=/data", "LANG=C", "LC_ALL=C", NULL };
    if (executable < 3 || close_bound <= executable ||
        !ensure_live(deadline) || pipe2(errors, O_CLOEXEC | O_NONBLOCK)) goto cancel;
    null = open("/dev/null", O_RDWR | O_CLOEXEC);
    if (null < 3 || errors[0] < 3 || errors[1] < 3) goto cancel;
    pid_t child = fork();
    if (!child) {
        int failure = 0;
        if (setsid() < 0 || dup2(null, 0) < 0 || dup2(null, 1) < 0 || dup2(null, 2) < 0) failure = errno ? errno : EIO;
        if (!failure) {
            for (int fd = 3; fd < close_bound; fd++) if (fd != executable && fd != errors[1]) close(fd);
            execve(path, argv, environment); failure = errno ? errno : EIO;
        }
        const char *bytes = (const char *)&failure; size_t sent = 0;
        while (sent < sizeof failure) {
            ssize_t n = write(errors[1], bytes + sent, sizeof failure - sent);
            if (n < 0 && errno == EINTR) continue;
            if (n <= 0) break;
            sent += (size_t)n;
        }
        _exit(127);
    }
    ensure_assign(job, child > 0 ? child : 0); job = NULL;
    close(errors[1]); errors[1] = -1;
    close(null); null = -1;
    if (child < 0) goto done;
    /* Exec EOF is only permission to probe readiness; it never implies READY. */
    for (;;) {
        if (ensure_wait(errors[0], POLLIN, deadline)) goto done;
        int failure; ssize_t n = read(errors[0], &failure, sizeof failure);
        if (n < 0 && (errno == EINTR || errno == EAGAIN)) continue;
        if (!n && ensure_live(deadline)) result = 0;
        break;
    }
    goto done;
 cancel:
    ensure_assign(job, 0);
 done:
    if (null >= 0) close(null);
    if (errors[0] >= 0) close(errors[0]);
    if (errors[1] >= 0) close(errors[1]);
    return result;
}
int adb_recovery_ensure(void) {
    long long start = now_ms();
    if (geteuid() || start < 0) return 0;
    long long deadline = start + ENSURE_TOTAL_MS;
    if (ensure_status(start + ENSURE_PROBE_MS)) return 1;
    if (!ensure_live(deadline)) return 0;
    ensure_reaper *job = ensure_reserve();
    if (!job) return 0;
    int executable = ensure_publish(deadline);
    if (executable < 0) { ensure_assign(job, 0); return 0; }
    int spawned = ensure_spawn(executable, job, deadline);
    close(executable);
    if (spawned) return 0;
    while (ensure_live(deadline)) {
        long long until = now_ms() + ENSURE_PROBE_MS;
        if (until > deadline) until = deadline;
        if (ensure_status(until)) return 1;
        if (ensure_live(deadline)) usleep(20000);
    }
    return 0;
}

/* Android init kills a service's uid_N/pid_N cgroup, including detached sessions.
 * Establish custody before replacing an incumbent or forking the guardian. Only the
 * recovery process moves; boot helpers, adbd and launchers retain their own custody.
 * libprocessgroup creates and kills these groups in cgroup v2, the memory hierarchy or,
 * without a per-app memcg (Android 8.1 without CONFIG_MEMCG, Android 11 boards that are
 * not low-RAM), cpuacct at /acct. Unknown layouts refuse startup rather than advertising
 * a guardian that will die with adbd. */
typedef struct { char unified[256], memory[256], cpuacct[256]; } recovery_cgroups;
/* -1: unreadable or malformed; -2: a service domain in an unknown hierarchy; -3: none of
 * the unified, memory or cpuacct hierarchies. */
static int custody_groups(const char *path, recovery_cgroups *groups) {
    int fd = open(path, O_RDONLY | O_CLOEXEC | O_NOFOLLOW);
    if (fd < 0) return -1;
    char text[8192]; size_t used = 0; int result = -1;
    while (used + 1 < sizeof text) {
        ssize_t n = read(fd, text + used, sizeof text - used - 1);
        if (n < 0 && errno == EINTR) continue;
        if (n < 0) goto done;
        if (!n) break;
        used += (size_t)n;
    }
    if (!used || used + 1 == sizeof text || text[used - 1] != '\n') goto done;
    text[used] = 0; memset(groups, 0, sizeof *groups);
    char *next = text;
    while (*next) {
        char *line = next, *end = strchr(line, '\n');
        if (!end) goto done;
        *end = 0; next = end + 1;
        char *controllers = strchr(line, ':'), *group;
        if (!controllers || controllers == line || strspn(line, "0123456789") != (size_t)(controllers - line)) goto done;
        *controllers++ = 0; group = strchr(controllers, ':');
        if (!group || group[1] != '/') goto done;
        *group++ = 0;
        char *target = NULL;
        if (!strcmp(line, "0") && !*controllers) target = groups->unified;
        else {
            for (char *controller = controllers; *controller;) {
                char *comma = strchr(controller, ',');
                size_t length = comma ? (size_t)(comma - controller) : strlen(controller);
                if (length == 6 && !strncmp(controller, "memory", 6)) target = groups->memory;
                if (length == 7 && !strncmp(controller, "cpuacct", 7) && !target) target = groups->cpuacct;
                if (!comma) break;
                controller = comma + 1;
            }
        }
        /* libprocessgroup kills only through the three hierarchies above. Do not accept a
         * service domain in another hierarchy, whose root and killer we cannot establish. */
        if (!target && (strstr(group, "/uid_") || strstr(group, "/pid_"))) { result = -2; goto done; }
        if (target) {
            if (*target || strlen(group) >= sizeof groups->unified) goto done;
            strcpy(target, group);
        }
    }
    result = *groups->unified || *groups->memory || *groups->cpuacct ? 0 : -3;
 done: close(fd); return result;
}
enum { CUSTODY_UNIFIED, CUSTODY_MEMORY, CUSTODY_CPUACCT };
/* The groups libprocessgroup creates and kills: uid_U/pid_P under the hierarchy root, under
 * memcg's /apps, or (cgroup v2 with system/app isolation, Android 15 and later) under /system
 * for uids below 10000 and /apps for apps. Anything else is a group we do not understand. */
static int custody_android_group(const char *path, int hierarchy) {
    int memory = hierarchy == CUSTODY_MEMORY;
    /* /dev/memcg/apps is only the parent of init's per-app groups; init never kills it.
     * Magisk's daemon joins it on purpose, so every su child it forks starts there. */
    if (memory && !strcmp(path, "/apps")) return 1;
    if ((memory || hierarchy == CUSTODY_UNIFIED) && !strncmp(path, "/apps/", 6)) path += 5;
    else if (hierarchy == CUSTODY_UNIFIED && !strncmp(path, "/system/", 8)) path += 7;
    if (strncmp(path, "/uid_", 5)) return 0;
    path += 5;
    size_t digits = strspn(path, "0123456789");
    if (!digits || digits > 10 || strncmp(path + digits, "/pid_", 5)) return 0;
    path += digits + 5;
    digits = strspn(path, "0123456789");
    return digits && digits <= 10 && !path[digits];
}
static int custody_root(const char *path, long magic) {
    int directory = open(path, O_RDONLY | O_DIRECTORY | O_NOFOLLOW | O_CLOEXEC);
    if (directory < 0) return -1;
    struct stat st; struct statfs fs;
    int result = -1, fd = -1;
    if (fstat(directory, &st) || (st.st_uid != 0 && st.st_uid != 1000) || (st.st_mode & 0002) ||
        fstatfs(directory, &fs) || (long)fs.f_type != magic) goto done;
    fd = openat(directory, "cgroup.procs", O_RDWR | O_NOFOLLOW | O_CLOEXEC);
    if (fd < 0 || fstat(fd, &st) || !S_ISREG(st.st_mode) ||
        (st.st_uid != 0 && st.st_uid != 1000) || (st.st_mode & 0002)) goto done;
    /* PID1 in the target proves this is the hierarchy root, not a delegated bind mount. */
    char text[65536]; size_t used = 0; int init = 0;
    while (used + 1 < sizeof text) {
        ssize_t n = read(fd, text + used, sizeof text - used - 1);
        if (n < 0 && errno == EINTR) continue;
        if (n < 0) goto done;
        if (!n) break;
        used += (size_t)n;
    }
    text[used] = 0;
    for (char *line = text; *line;) {
        char *end = strchr(line, '\n');
        if (!end) break;
        if (end - line == 1 && *line == '1') { init = 1; break; }
        line = end + 1;
    }
    if (!init || lseek(fd, 0, SEEK_SET) < 0) goto done;
    char pid[32]; int length = snprintf(pid, sizeof pid, "%ld\n", (long)getpid());
    ssize_t written;
    do { written = write(fd, pid, (size_t)length); } while (written < 0 && errno == EINTR);
    if (written == length) result = 0;
 done:
    if (fd >= 0) close(fd);
    close(directory); return result;
}
/* Why recovery custody is unavailable: one fixed code per refusal site, so STATUS and the
 * app's diagnostics can say which check refused (stderr is /dev/null on a panel). */
static const char *unavailable_reason = "starting";
/* The lifecycle forks its socket worker without exec, so a code (a string literal) has the same
 * address in both; a shared slot lets a later retry's code reach the running worker without
 * replacing it and dropping its clients. Without the slot the worker keeps the code it forked with. */
static _Atomic(const char *) *shared_reason;
static void share_reason(void) {
    if (shared_reason) return;
    void *slot = mmap(NULL, sizeof *shared_reason, PROT_READ | PROT_WRITE, MAP_SHARED | MAP_ANONYMOUS, -1, 0);
    if (slot == MAP_FAILED) return;
    shared_reason = slot;
    atomic_store(shared_reason, unavailable_reason);
}
static void set_reason(const char *code) {
    share_reason();
    unavailable_reason = code;
    if (shared_reason) atomic_store(shared_reason, code);
}
static int refuse(const char *code) { set_reason(code); return -1; }
const char *adb_recovery_unavailable_reason(void) {
    return shared_reason ? atomic_load(shared_reason) : unavailable_reason;
}
static int custody_groups_refused(int result) {
    return refuse(result == -2 ? "cgroup_unknown_domain" : result == -3 ? "cgroup_absent" : "cgroup_unreadable");
}
static int recovery_custody(void) {
    recovery_cgroups before, init, after;
    int read = custody_groups("/proc/self/cgroup", &before);
    if (!read) read = custody_groups("/proc/1/cgroup", &init);
    if (read) return custody_groups_refused(read);
    if (*before.unified && strcmp(before.unified, "/")) {
        if (strcmp(init.unified, "/")) return refuse("init_unified_not_root");
        if (!custody_android_group(before.unified, CUSTODY_UNIFIED)) return refuse("unified_group_foreign");
        if (custody_root("/sys/fs/cgroup", 0x63677270)) return refuse("unified_root_refused");
    }
    if (*before.memory && strcmp(before.memory, "/")) {
        if (strcmp(init.memory, "/")) return refuse("init_memory_not_root");
        if (!custody_android_group(before.memory, CUSTODY_MEMORY)) return refuse("memory_group_foreign");
        if (custody_root("/dev/memcg", 0x27e0eb)) return refuse("memory_root_refused");
    }
    /* As in 1.0.9, a cpuacct group without uid_/pid_ is no process group libprocessgroup kills. */
    int cpuacct_domain = strstr(before.cpuacct, "/uid_") || strstr(before.cpuacct, "/pid_");
    if (cpuacct_domain) {
        if (strcmp(init.cpuacct, "/")) return refuse("init_cpuacct_not_root");
        if (!custody_android_group(before.cpuacct, CUSTODY_CPUACCT)) return refuse("cpuacct_group_foreign");
        if (custody_root("/acct", 0x27e0eb)) return refuse("cpuacct_root_refused");
    }
    if ((read = custody_groups("/proc/self/cgroup", &after))) return custody_groups_refused(read);
    if ((*before.unified && strcmp(after.unified, "/")) || (*before.memory && strcmp(after.memory, "/")) ||
        (cpuacct_domain && strcmp(after.cpuacct, "/")))
        return refuse("cgroup_move_ineffective");
    /* Session separation also removes init's service process-group kill target. setsid()
     * fails only for a process-group leader, which no other process's group kill reaches
     * either; it keeps its session, so ignore the hangup a controlling terminal could send. */
    if (getsid(0) == getpid() || setsid() >= 0) return 0;
    if (getpgrp() == getpid() && signal(SIGHUP, SIG_IGN) != SIG_ERR) return 0;
    return refuse("session_refused");
}

static int server = -1, owner_channel = -1, worker_channel = -1;
static pid_t guardian = -1;
static char nonce[65] = ""; long long renewed = 0;
static int managed = 0, hold = 0, recovery_pending = 0, owner_draining = 0;
static long long retirement_after_ms = 0;
static long long expiry_triggered_at = 0;
static unsigned expiry_renewed_at = 0;
static pid_t workers[MAX_EXECUTORS] = {0};
/* The guardian retains this independent lock after abrupt parent death. Socket names
 * can become free before it has proved network recovery; a successor must not ARM yet.
 * Retain the lock inode so old/new open descriptions agree. */
static int acquire_custody_lock(int directory, long long limit) {
    int fd = openat(directory, ".lease-owner.lock", O_RDWR | O_CREAT | O_NOFOLLOW | O_CLOEXEC, 0600);
    struct stat status;
    if (fd < 0) return -1;
    if (fstat(fd, &status) || !S_ISREG(status.st_mode) || status.st_uid != 0 ||
        (status.st_mode & 0777) != 0600 || status.st_nlink != 1) { close(fd); return -1; }
    long long deadline = limit > 0 ? limit : now_ms() + 6000;
    while (flock(fd, LOCK_EX | LOCK_NB)) {
        if ((errno != EWOULDBLOCK && errno != EINTR) || now_ms() >= deadline) { close(fd); errno = EBUSY; return -1; }
        usleep(20000);
    }
    custody_lock = fd;
    return 0;
}
static int owner_init(int standalone) {
    if (geteuid()) { refuse("not_root"); return 1; }
    if (recovery_custody()) return 1;
    signal(SIGPIPE, SIG_IGN);
    struct sockaddr_un address = { .sun_family = AF_UNIX };
    size_t socket_length = strlen(ADB_RECOVERY_SOCKET);
    if (socket_length + 1 > sizeof address.sun_path) { refuse("socket_failed"); return 1; }
    server = socket(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC, 0);
    memcpy(address.sun_path + 1, ADB_RECOVERY_SOCKET, socket_length);
    socklen_t address_length = offsetof(struct sockaddr_un, sun_path) + 1 + socket_length;
    if (server < 0) { refuse("socket_failed"); return 1; }
    if (!standalone && mkdir(ADB_RECOVERY_DIRECTORY, 0700) && errno != EEXIST) { refuse("directory_unavailable"); close(server); return 1; }
    int directory = replacement_directory();
    if (directory < 0 || (standalone && !ensure_startup_current(directory))) {
        refuse(directory < 0 ? "directory_refused" : "startup_stale");
        if (directory >= 0) close(directory);
        close(server); return 1;
    }
    struct stat retiring;
    int pending = retiring_inode(directory, &retiring, NULL);
    if (pending < 0) { refuse("retiring_unreadable"); close(directory); close(server); return 1; }
    if (pending) {
        /* A previous launcher may have died before signalling its owner, or while its
         * guardian drained. Resume either case before even trying an uncontended bind. */
        (void)replace_incumbent(&address, address_length, directory, 0, 0);
        pending = retiring_inode(directory, &retiring, NULL);
        if (pending < 0 || (pending && drain_retiring_inode(directory, &retiring, 0))) {
            refuse(pending < 0 ? "retiring_unreadable" : "retiring_undrained");
            close(directory); close(server); return 1;
        }
    }
    if (bind(server, (struct sockaddr *)&address, address_length)) {
        if (errno != EADDRINUSE) { refuse("bind_failed"); close(directory); close(server); return 1; }
        int replaced = replace_incumbent(&address, address_length, directory, 0, 0);
        if (replaced || bind(server, (struct sockaddr *)&address, address_length)) {
            refuse(replaced == 1 ? "incumbent_current" : replaced ? "incumbent_refused" : "bind_failed");
            close(directory); close(server); return replaced == 1 ? 2 : 1;
        }
    }
    sweep_abandoned_stages(directory);
    /* Every launcher, including a currently free bind, retains custody through publication. */
    if ((!standalone && acquire_custody_lock(directory, 0)) || listen(server, 8)) {
        refuse(custody_lock < 0 && !standalone ? (errno == EBUSY ? "custody_lock_held" : "custody_lock_refused") : "listen_failed");
        if (custody_lock >= 0) close(custody_lock);
        custody_lock = -1; close(directory); close(server); return -2;
    }
    close(directory);
    /* A retried init reuses a mapping left by a failed guardian start rather than leak it. */
    if (!lease || lease == MAP_FAILED)
        lease = mmap(NULL, sizeof *lease, PROT_READ | PROT_WRITE, MAP_SHARED | MAP_ANONYMOUS, -1, 0);
    if (lease == MAP_FAILED) { refuse("lease_map_failed"); close(custody_lock); custody_lock = -1; close(server); return 1; }
    memset(lease, 0, sizeof *lease);
    recovery_log_identity();
    guardian = start_guardian(server);
    if (guardian < 0) { refuse("guardian_failed"); close(custody_lock); custody_lock = -1; close(server); return 1; }
    set_reason("none");
    return 0;
}


static void complete_owner_recovery(void) {
    managed = 0; recovery_pending = 0; atomic_store(&lease->armed, 0);
    if (guardian < 0) atomic_store(&lease->recovering, 0);
}

static void owner_tick(void) {
    (void)reap_capacity();
        if (atomic_load(&lease->recovered)) managed = 0;
        if (guardian > 0) {
            pid_t done = waitpid(guardian, NULL, WNOHANG);
            if (done == guardian || (done < 0 && errno != EINTR)) {
                guardian = -1; atomic_store(&lease->actuator, 0);
                if (atomic_load(&lease->ever_armed)) { note_recovery_cause(2); recovery_pending = 1; }
            }
        }
        if (guardian < 0 && !managed && !recovery_pending && !owner_draining) guardian = start_guardian(server);
        for (int i = 0; i < MAX_EXECUTORS; i++) if (workers[i] > 0) {
            int status; pid_t done = waitpid(workers[i], &status, WNOHANG);
            if (done == workers[i] || (done < 0 && errno != EINTR)) {
                workers[i] = 0;
                int group = atomic_exchange(&lease->groups[i], 0);
                if (group > 1) (void)kill(-group, SIGKILL);
                if (done < 0 || !WIFEXITED(status) || (WEXITSTATUS(status) != 0 && WEXITSTATUS(status) != 2)) {
                    note_recovery_cause(2); recovery_pending = 1;
                }
            }
        }
        int absent = helper_app_data_absent();
        if (!absent) retirement_after_ms = 0;
        long long expiry_observed_at = now_ms();
        if (managed && (expiry_observed_at - renewed >= ADB_RECOVERY_LEASE_MS || absent)) {
            note_recovery_cause(absent ? 2 : 1);
            if (!expiry_triggered_at && expiry_observed_at - renewed >= ADB_RECOVERY_LEASE_MS) {
                expiry_triggered_at = expiry_observed_at; expiry_renewed_at = (unsigned)renewed;
            }
            recovery_pending = 1;
        }
        if (recovery_pending && (!absent || now_ms() >= retirement_after_ms)) {
            if (!set_network(1)) {
                if (expiry_triggered_at) log_lease_reopen(expiry_renewed_at, expiry_triggered_at, getpid(), "owner");
                expiry_triggered_at = 0;
                complete_owner_recovery();
            }
            else if (absent) retirement_after_ms = now_ms() + 1000;
        }
}
static int effective_managed(void) {
    char service[32];
    return managed && !hold && atomic_load(&lease->armed) &&
        !atomic_load(&lease->recovering) && !atomic_load(&lease->recovered) &&
        (unsigned)((unsigned)now_ms() - atomic_load(&lease->renewed)) < ADB_RECOVERY_LEASE_MS &&
        !property("init.svc.adbd", service, sizeof service) && !strcmp(service, "stopped") && tcp_listener(0) == 0;
}
static int parse_shell_header(const char *line, unsigned *timeout, size_t *bytes) {
    if (strncmp(line, "SHELL ", 6) != 0) return 0;
    const char *p = line + 6;
    const char *sp = strchr(p, ' ');
    if (!sp || sp == p || (size_t)(sp - p) >= 16 || strchr(sp + 1, ' ') != NULL) return 0;
    char tbuf[16];
    memcpy(tbuf, p, (size_t)(sp - p));
    tbuf[sp - p] = '\0';
    uint32_t t = 0, b = 0;
    if (parse_u32(tbuf, 1, 180000u, &t) != 0 || parse_u32(sp + 1, 1, COMMAND_LIMIT, &b) != 0) return 0;
    *timeout = t;
    *bytes = b;
    return 1;
}
static void owner_request(int fd, const char *line, const unsigned char *prefix, size_t prefix_len) {
    struct timeval wait = { .tv_sec = 2 };
    (void)setsockopt(fd, SOL_SOCKET, SO_SNDTIMEO, &wait, sizeof wait);
    if (!peer_allowed(fd)) { close(fd); return; }
    if (owner_draining && strcmp(line, "STATUS")) { (void)write_all(fd, "ERR\n", 4); close(fd); return; }
        char candidate[65], extra;
        unsigned timeout; size_t bytes;
        const char *reply = "ERR\n";
        if (!strcmp(line, "STATUS")) {
            char response[160];
            int n = snprintf(response, sizeof response, "READY 1 %s %d %d %d\n", helper_build_id(), effective_managed(), hold, atomic_load(&lease->security_unverified));
            (void)write_all(fd, response, (size_t)n);
        } else if (sscanf(line, "ARM %64s %c", candidate, &extra) == 1 && nonce_valid(candidate)) {
            if (strcmp(candidate, nonce)) {
                /* A later session releases a removal hold; retries within that session do not. */
                memcpy(nonce, candidate, sizeof nonce); hold = 0;
            }
            if (hold) reply = "HELD\n";
            else if (guardian > 0 && !atomic_load(&lease->recovering) && owner_actuator()) {
                if (establish_boot_fallback() || recovery_fence(2)) {
                    atomic_store(&lease->actuator, 0);
                    (void)write_all(fd, reply, strlen(reply)); close(fd); return;
                }
                renewed = now_ms(); managed = 1; /* recovery armed BEFORE any close attempt */
                expiry_triggered_at = 0;
                atomic_store(&lease->expiry_logged, 0);
                atomic_store(&lease->reopen_cause, 0);
                atomic_store(&lease->recovered, 0);
                atomic_store(&lease->renewed, (unsigned)renewed);
                atomic_store(&lease->ever_armed, 1);
                atomic_store(&lease->armed, 1);
                if (!set_network(0) && !atomic_load(&lease->recovered) && !recovery_fence(0)) { recovery_pending = 0; atomic_store(&lease->security_unverified, 0); reply = "OK\n"; }
                else { note_recovery_cause(2); recovery_pending = 1; }
                atomic_store(&lease->actuator, 0);
            }
            (void)write_all(fd, reply, strlen(reply));
        } else if (sscanf(line, "BEAT %64s %c", candidate, &extra) == 1 && nonce_valid(candidate) && !strcmp(candidate, nonce)) {
            if (managed && !hold && !recovery_pending && !atomic_load(&lease->recovering) && owner_actuator()) {
                renewed = now_ms(); atomic_store(&lease->renewed, (unsigned)renewed);
                if (!set_network(0) && !atomic_load(&lease->recovered)) reply = "OK\n";
                else { note_recovery_cause(2); recovery_pending = 1; }
                atomic_store(&lease->actuator, 0);
            }
            else if (hold) reply = "HELD\n";
            (void)write_all(fd, reply, strlen(reply));
        } else if (sscanf(line, "RENEW %64s %c", candidate, &extra) == 1 && nonce_valid(candidate) && !strcmp(candidate, nonce)) {
            // An existing owner-OFF lease can extend its deadline without taking control of adbd.
            if (owner_actuator()) {
                if (!recovery_pending && !atomic_load(&lease->security_unverified) && effective_managed()) {
                    long long now = now_ms();
                    if (now - renewed < ADB_RECOVERY_LEASE_MS) {
                        renewed = now;
                        atomic_store(&lease->renewed, (unsigned)renewed);
                        reply = "OK\n";
                    }
                }
                atomic_store(&lease->actuator, 0);
            }
            (void)write_all(fd, reply, strlen(reply));
        } else if (sscanf(line, "RECOVER %64s %c", candidate, &extra) == 1 && nonce_valid(candidate)) {
            /* Recovery may also precede the first ARM, e.g. removal immediately after bootstrap. */
            {
                memcpy(nonce, candidate, sizeof nonce); hold = 1;
                note_recovery_cause(2);
                if (!set_network(1)) { complete_owner_recovery(); reply = "OK\n"; }
                else { note_recovery_cause(2); recovery_pending = 1; }
            }
            (void)write_all(fd, reply, strlen(reply));
        } else if (parse_shell_header(line, &timeout, &bytes)) {
            int slot = 0; while (slot < MAX_EXECUTORS && workers[slot] > 0) slot++;
            if (slot == MAX_EXECUTORS) (void)write_all(fd, "BUSY\n", 5);
            else {
                pid_t owner_pid = getpid();
                pid_t worker = fork();
                if (!worker) {
                    if (prctl(PR_SET_PDEATHSIG, SIGKILL) || getppid() != owner_pid) _exit(1);
                    close_child_descriptors(fd); executing_slot = slot;
                    _exit(execute_shell(fd, timeout, bytes, prefix, prefix_len));
                }
                if (worker > 0) workers[slot] = worker;
                else (void)write_all(fd, "ERR\n", 4);
            }
        } else (void)write_all(fd, reply, strlen(reply));
    close(fd);
}

/* One bounded record and exactly one descriptor; this channel is private to the
 * pre-thread lifecycle parent and its socket worker. It carries no authority. */
typedef struct {
    uint32_t operation, header_len, prefix_len;
    int64_t deadline;
    char header[160];
    unsigned char prefix[256];
} recovery_request;
static unsigned recovery_operation(const char *line, size_t length) {
    const char *verbs[] = {"ARM", "BEAT", "RECOVER", "STATUS", "SHELL", "RENEW"};
    for (unsigned i = 0; i < sizeof verbs / sizeof *verbs; i++) {
        size_t n = strlen(verbs[i]);
        if (length >= n && !memcmp(line, verbs[i], n) && (length == n || line[n] == ' ')) return i + 1;
    }
    return 0;
}
static int valid_header(const char *header, size_t length) {
    if (!length || length >= 160) return 0;
    for (size_t i = 0; i < length; i++) if ((unsigned char)header[i] < 32 || (unsigned char)header[i] > 126) return 0;
    return recovery_operation(header, length) != 0;
}
void cmd_adb_recovery(conn_ctx *ctx, const char *args) {
    (void)args;
    ctx->terminal = 1;
    recovery_request request = {0};
    if (!ctx->request || ctx->request_terminator != '\n' ||
        !valid_header(ctx->request, ctx->request_len) || ctx->body_prefix_len > sizeof request.prefix ||
        (ctx->body_prefix_len && !ctx->body_prefix)) return;
    if (worker_channel < 0) {
        /* No owner in this lifecycle: say which check refused it, on STATUS only. */
        if (ctx->request_len == 6 && !memcmp(ctx->request, "STATUS", 6)) {
            char reply[64];
            int n = snprintf(reply, sizeof reply, "UNAVAILABLE %s\n", adb_recovery_unavailable_reason());
            if (n > 0 && (size_t)n < sizeof reply) { (void)write_all(ctx->fd, reply, (size_t)n); return; }
        }
        goto refused;
    }
    request.operation = recovery_operation(ctx->request, ctx->request_len);
    request.header_len = (uint32_t)ctx->request_len;
    request.prefix_len = (uint32_t)ctx->body_prefix_len;
    long long received_at = now_ms();
    if (ctx->request_started_ms <= 0 || ctx->request_started_ms > received_at ||
        received_at - ctx->request_started_ms >= 2000) return;
    request.deadline = ctx->request_started_ms + 2000;
    memcpy(request.header, ctx->request, ctx->request_len);
    if (ctx->body_prefix_len) memcpy(request.prefix, ctx->body_prefix, ctx->body_prefix_len);
    struct iovec vector = { .iov_base = &request, .iov_len = sizeof request };
    union { struct cmsghdr align; unsigned char bytes[CMSG_SPACE(sizeof(int))]; } control = {0};
    struct msghdr message = { .msg_iov = &vector, .msg_iovlen = 1, .msg_control = control.bytes, .msg_controllen = sizeof control.bytes };
    struct cmsghdr *rights = CMSG_FIRSTHDR(&message);
    rights->cmsg_level = SOL_SOCKET; rights->cmsg_type = SCM_RIGHTS; rights->cmsg_len = CMSG_LEN(sizeof(int));
    memcpy(CMSG_DATA(rights), &ctx->fd, sizeof ctx->fd);
    if (sendmsg(worker_channel, &message, MSG_NOSIGNAL | MSG_DONTWAIT) == sizeof request) return;
 refused:
    (void)write_all(ctx->fd, "ERR\n", 4);
}
static void owner_receive(void) {
    recovery_request request;
    struct iovec vector = { .iov_base = &request, .iov_len = sizeof request };
    union { struct cmsghdr align; unsigned char bytes[CMSG_SPACE(8 * sizeof(int))]; } control;
    struct msghdr message = { .msg_iov = &vector, .msg_iovlen = 1, .msg_control = control.bytes, .msg_controllen = sizeof control.bytes };
    ssize_t count = recvmsg(owner_channel, &message, MSG_DONTWAIT | MSG_CMSG_CLOEXEC);
    if (count < 0) return;
    int fd = -1, descriptors = 0, invalid = 0;
    for (struct cmsghdr *c = CMSG_FIRSTHDR(&message); c; c = CMSG_NXTHDR(&message, c)) {
        if (c->cmsg_level != SOL_SOCKET || c->cmsg_type != SCM_RIGHTS || c->cmsg_len < CMSG_LEN(0)) { invalid = 1; continue; }
        size_t bytes = c->cmsg_len - CMSG_LEN(0);
        if (bytes % sizeof(int)) invalid = 1;
        for (size_t offset = 0; offset + sizeof(int) <= bytes; offset += sizeof(int)) {
            int received; memcpy(&received, CMSG_DATA(c) + offset, sizeof received);
            if (descriptors++) close(received); else fd = received;
        }
    }
    if (count != sizeof request || invalid || descriptors != 1 ||
        (message.msg_flags & (MSG_TRUNC | MSG_CTRUNC)) || request.prefix_len > sizeof request.prefix ||
        !valid_header(request.header, request.header_len) || request.header[request.header_len] ||
        request.operation != recovery_operation(request.header, request.header_len) ||
        request.deadline <= now_ms() || request.deadline > now_ms() + 2000) {
        if (fd >= 0) close(fd);
        return;
    }
    read_deadline = request.deadline;
    owner_request(fd, request.header, request.prefix, request.prefix_len);
}
static int owner_channel_open(void) {
    int channel[2];
    if (socketpair(AF_UNIX, SOCK_SEQPACKET | SOCK_CLOEXEC | SOCK_NONBLOCK, 0, channel)) return -1;
    owner_channel = channel[0]; worker_channel = channel[1];
    return 0;
}
int adb_recovery_owner_init(void) {
    share_reason(); /* before the first worker forks, whichever way init returns */
    if (owner_channel_open()) { refuse("channel_failed"); return -1; }
    int initialized = owner_init(0);
    if (initialized) {
        close(owner_channel); close(worker_channel); server = owner_channel = worker_channel = -1;
        return initialized == -2 ? -2 : -1;
    }
    return 0;
}
void adb_recovery_owner_worker(void) {
    if (custody_lock >= 0) close(custody_lock);
    custody_lock = -1;
    if (server >= 0) close(server);
    if (owner_channel >= 0) close(owner_channel);
    server = owner_channel = -1;
}
int adb_recovery_worker_replacement_blocked(void) {
    /* The supervisor rechecks its local recovery state under the actuator before exec. */
    return worker_channel < 0 || atomic_load(&lease->actuator) ||
        atomic_load(&lease->armed) || atomic_load(&lease->recovering);
}
static int recover_with_actuator(void) {
    int result = set_network(1);
    if (!result) {
        managed = 0; recovery_pending = 0;
        atomic_store(&lease->armed, 0); atomic_store(&lease->recovered, 1);
        atomic_store(&lease->recovering, 0);
    }
    return result;
}
int adb_recovery_owner_reset_worker(int worker_lost, int preserve_lease) {
    if (!preserve_lease) {
        if (!owner_actuator()) return -1;
        int result = 0;
        if (atomic_load(&lease->armed) || atomic_load(&lease->recovering) ||
            (worker_lost && atomic_load(&lease->ever_armed))) {
            note_recovery_cause(2);
            recovery_pending = 1;
            result = recover_with_actuator();
        }
        atomic_store(&lease->actuator, 0);
        if (result) return -1;
    }
    if (owner_channel >= 0) close(owner_channel);
    if (worker_channel >= 0) close(worker_channel);
    owner_channel = worker_channel = -1;
    owner_draining = 0;
    return owner_channel_open();
}
static int owner_work_pending(void) {
    for (int i = 0; i < MAX_EXECUTORS; i++) {
        if (workers[i] > 0 || atomic_load(&lease->groups[i]) > 1) return 1;
    }
    for (int i = 0; i < REAP_LIMIT; i++) if (pending_reaps[i]) return 1;
    return 0;
}
static int owner_drain_preserving(void) {
    if (atomic_load(&lease->recovered)) managed = 0;
    if (managed || recovery_pending || owner_work_pending() || !owner_actuator()) return -1;
    int result = -1;
    if (!atomic_load(&lease->armed) && !atomic_load(&lease->recovering)) {
        if (guardian > 0 && kill(guardian, SIGKILL) == 0) {
            /* The guardian is idle and the actuator is ours. Its intentional shutdown
             * must never become unexpected-loss recovery, even when reaping is delayed. */
            pid_t retiring = guardian;
            guardian = -1;
            result = bounded_reap(retiring, NULL) == 0 ? 0 : -1;
        } else if (guardian < 0) {
            result = 0;
        }
        owner_draining = result == 0;
    }
    atomic_store(&lease->actuator, 0);
    return result;
}
int adb_recovery_owner_drain(enum adb_recovery_drain mode) {
    if (mode == ADB_RECOVERY_DRAIN_PRESERVING_REPLACEMENT) return owner_drain_preserving();
    owner_draining = 1;
    /* The guardian clears armed before it reopens ADB. Own the actuator across the
     * decision and the guardian's retirement, or expiry can still be in flight. */
    long long until = now_ms() + 6000;
    while (!owner_actuator()) {
        if (now_ms() >= until) { owner_draining = 0; return -1; }
        usleep(20000);
    }
    int failed = 0;
    if (mode == ADB_RECOVERY_DRAIN_UNINSTALL || atomic_load(&lease->armed) || atomic_load(&lease->recovering)) {
        note_recovery_cause(2);
        recovery_pending = 1;
        failed = recover_with_actuator();
    }
    if (!failed && guardian > 0) {
        (void)kill(guardian, SIGKILL);
        if (bounded_reap(guardian, NULL) < 0) failed = 1;
        else guardian = -1;
    }
    atomic_store(&lease->actuator, 0);
    if (failed) {
        if (mode == ADB_RECOVERY_DRAIN_UNINSTALL) retirement_after_ms = now_ms() + 1000;
        owner_draining = 0;
        return -1;
    }
    for (int i = 0; i < MAX_EXECUTORS; i++) {
        int group = atomic_exchange(&lease->groups[i], 0);
        if (group > 1) (void)kill(-group, SIGKILL);
        if (workers[i] > 0) {
            (void)kill(workers[i], SIGKILL);
            if (bounded_reap(workers[i], NULL) < 0) { owner_draining = 0; return -1; }
            workers[i] = 0;
        }
    }
    (void)reap_capacity();
    for (int i = 0; i < REAP_LIMIT; i++) if (pending_reaps[i]) { owner_draining = 0; return -1; }
    return 0;
}
void adb_recovery_owner_cancel_drain(void) { owner_draining = 0; }
void adb_recovery_owner_poll(int timeout_ms) {
    owner_tick();
    struct pollfd descriptors[] = {{ .fd = owner_channel, .events = POLLIN }, { .fd = server, .events = POLLIN }};
    if (poll(descriptors, 2, timeout_ms) <= 0) return;
    if (descriptors[0].revents & POLLIN) owner_receive();
    if (descriptors[1].revents & POLLIN) {
        int fd = accept4(server, NULL, NULL, SOCK_CLOEXEC);
        if (fd < 0) return;
        char line[160];
        read_deadline = now_ms() + 2000;
        if (!peer_allowed(fd) || read_line(fd, line, sizeof line)) { close(fd); return; }
        owner_request(fd, line, NULL, 0);
    }
}
/* Standalone engine retained for the upgrade/retirement process fixtures. Production
 * --adb-recovery enters the main lifecycle through adb_recovery_bootstrap instead. */
int adb_recovery_main(void) {
    int initialized = owner_init(1);
    if (initialized) return initialized == 2 ? 0 : 1;
    for (;;) {
        if (!helper_app_data_absent()) owner_draining = 0;
        adb_recovery_owner_poll(100);
        if (helper_app_data_absent() && now_ms() >= retirement_after_ms) {
            retirement_after_ms = now_ms() + 1000;
            if (!adb_recovery_owner_drain(ADB_RECOVERY_DRAIN_UNINSTALL) && !retire_files()) return 0;
        }
    }
}
#ifndef ADB_RECOVERY_MAIN_SOCKET
#define ADB_RECOVERY_MAIN_SOCKET "hapaneld-helper"
#endif
/* True while /proc/<pid> is still the process pinned as [process], at the same start time. */
static int same_process(int process, const char *path, unsigned long long started) {
    struct stat pinned, reached; char state; unsigned long long checked;
    return !fstat(process, &pinned) && !stat(path, &reached) && pinned.st_dev == reached.st_dev &&
        pinned.st_ino == reached.st_ino && !process_state(process, &state, &checked) && checked == started && state != 'Z';
}
static int parse_ready_status(const char *response, char build[65]) {
    if (strlen(response) != 78 || memcmp(response, "READY 1 ", 8) || response[72] != ' ' ||
        response[74] != ' ' || response[76] != ' ' ||
        (response[73] != '0' && response[73] != '1') ||
        (response[75] != '0' && response[75] != '1') ||
        (response[77] != '0' && response[77] != '1')) return 0;
    memcpy(build, response + 8, 64);
    build[64] = 0;
    return nonce_valid(build);
}
static int replace_bootstrap_incumbent(int directory, pid_t expected_owner, long long deadline) {
    struct sockaddr_un address = { .sun_family = AF_UNIX };
    size_t length = strlen(ADB_RECOVERY_SOCKET);
    if (length + 1 > sizeof address.sun_path) return -1;
    memcpy(address.sun_path + 1, ADB_RECOVERY_SOCKET, length);
    return replace_incumbent(&address, offsetof(struct sockaddr_un, sun_path) + 1 + length,
                             directory, expected_owner, deadline);
}
/* A setup launch of another build, left running without custody (1.0.9 kept every refused
 * launch; pre-1.0.9 answered ERR to STATUS), would otherwise refuse each later launch until
 * the panel restarts. Custody is the lease-owner lock, held by an owner and inherited by its
 * guardian: holding it here proves the launch has none and fences its own custody retry for
 * the whole retirement, so no guardian can exist to be ended. Only the proved owner is
 * signalled; its socket worker follows it by PR_SET_PDEATHSIG, and the drain waits for every
 * process of that image or refuses. Only the canonical launch image qualifies; the app's
 * installed helper is replaced only by the app. */
static int retire_stale_launch(pid_t incumbent, int directory, long long deadline) {
    char path[64], executable[PATH_MAX];
    snprintf(path, sizeof path, "/proc/%ld", (long)incumbent);
    int process = open(path, O_RDONLY | O_DIRECTORY | O_CLOEXEC), result = -1;
    if (process < 0) return -1;
    ssize_t n = readlinkat(process, "exe", executable, sizeof executable - 1);
    struct stat old, current, retiring; char state; unsigned long long started;
    if (n <= 0 || n == (ssize_t)sizeof executable - 1) goto done;
    executable[n] = 0;
    if (!ensure_startup_current(directory) || !recovery_image(executable) ||
        fstatat(process, "exe", &old, 0) || !S_ISREG(old.st_mode) || old.st_uid || old.st_gid ||
        (old.st_mode & 07777) != 0700 || old.st_nlink > 1 ||
        process_state(process, &state, &started) || state == 'Z' ||
        retiring_inode(directory, &retiring, NULL) != 0) goto done;
    if (acquire_custody_lock(directory, deadline)) goto done;
    for (int signal_number = SIGTERM;; signal_number = SIGKILL) {
        if (same_process(process, path, started)) {
            if (!ensure_startup_current(directory) ||
                fstatat(process, "exe", &current, 0) || current.st_dev != old.st_dev ||
                current.st_ino != old.st_ino || kill(incumbent, signal_number)) goto done;
        }
        long long step_deadline = now_ms() + 2000;
        if (deadline > 0 && step_deadline > deadline) step_deadline = deadline;
        for (; now_ms() < step_deadline; usleep(20000)) {
            int left = stale_processes(&old);
            if (left < 0) goto done;
            if (!left) { result = 0; goto done; }
        }
        if (signal_number == SIGKILL || (deadline > 0 && now_ms() >= deadline)) goto done;
    }
 done:
    if (custody_lock >= 0) close(custody_lock);
    custody_lock = -1;
    close(process);
    return result;
}
int adb_recovery_network_listener_open(void) {
    char service[32];
    return !property("init.svc.adbd", service, sizeof service) &&
        !strcmp(service, "running") && tcp_listener(1) == 1;
}

#define BOOTSTRAP_BUDGET_MS 6000
/* 0: exact merged main already serves; 2: safe secondary bootstrap; 1: refuse.
 * An occupied main socket is never a licence to replace or kill an installed helper outside
 * the recovery directory. Another build executing the recovery launch image is replaced either
 * through replace_incumbent (after proving this successor can hold cgroup custody, then RECOVER
 * + network-ADB proof + retiring-inode drain) when it holds custody, or through
 * retire_stale_launch (.lease-owner.lock fence) when it holds none. All refusal waits share
 * BOOTSTRAP_BUDGET_MS (6 s < PA's 8 s settle). The exact build without custody is reused. */
int adb_recovery_bootstrap(void) {
    if (geteuid()) return 1;
    long long started = now_ms();
    if (started < 0) return 1;
    long long deadline = started + BOOTSTRAP_BUDGET_MS;
    int directory = replacement_directory();
    if (directory < 0) return 1;
    if (!ensure_startup_current(directory)) { close(directory); return 1; }
    int fd = socket(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC | SOCK_NONBLOCK, 0);
    if (fd < 0) { close(directory); return 1; }
    struct sockaddr_un address = { .sun_family = AF_UNIX };
    const char *name = ADB_RECOVERY_MAIN_SOCKET;
    size_t length = strlen(name);
    if (length + 1 > sizeof address.sun_path) { close(fd); close(directory); return 1; }
    memcpy(address.sun_path + 1, name, length);
    if (connect(fd, (struct sockaddr *)&address, offsetof(struct sockaddr_un, sun_path) + 1 + length)) {
        int absent = errno == ECONNREFUSED || errno == ENOENT;
        long long connect_until = now_ms() + 2000;
        if (connect_until > deadline) connect_until = deadline;
        if (errno != EINPROGRESS || ensure_wait(fd, POLLOUT, connect_until)) {
            close(fd); close(directory); return absent ? 2 : 1;
        }
        int error = 0; socklen_t error_size = sizeof error;
        if (getsockopt(fd, SOL_SOCKET, SO_ERROR, &error, &error_size) || error) {
            close(fd); close(directory); return 1;
        }
    }
    struct ucred peer; socklen_t size = sizeof peer;
    if (getsockopt(fd, SOL_SOCKET, SO_PEERCRED, &peer, &size) || peer.uid || peer.pid <= 1) {
        close(fd); close(directory); return 1;
    }
    struct timeval timeout = { .tv_sec = 2 };
    (void)setsockopt(fd, SOL_SOCKET, SO_SNDTIMEO, &timeout, sizeof timeout);
    read_deadline = now_ms() + 2000;
    if (read_deadline > deadline) read_deadline = deadline;
    char response[160], expected[160];
    unsigned major = 0, minor = 0; char version[32], extra;
    int version_ok = !write_all(fd, "VERSION\n", 8) && !read_line(fd, response, sizeof response) &&
        sscanf(response, "HELPER version=%31s proto=%u.%u %c", version, &major, &minor, &extra) == 3 && major == 1;
    int identified = version_ok && minor >= 16;
    int build_ok = version_ok && !write_all(fd, "BUILDID\n", 8) && !read_line(fd, response, sizeof response);
    snprintf(expected, sizeof expected, "BUILDID %s", helper_build_id());
    /* Ordinary BUILDID carries the exact build identity. */
    int matched = build_ok && !strcmp(response, expected);
    if (build_ok && !matched && ensure_startup_current(directory)) {
        long long remaining = deadline - now_ms();
        if (remaining > 0) {
            /* Release recovery-directory flock before triggering the canonical helper's
             * self-replacement so the upgraded helper can acquire custody immediately. */
            close(directory);
            directory = -1;
            /* Canonical /data/local/hapaneld-helper upgrades only via its own Guard replacement. */
            if (!guard_maintenance_bootstrap_upgrade_app(
                    peer.pid, name, adb_recovery_network_listener_open, (unsigned)remaining)) {
                close(fd); return 0;
            }
            directory = replacement_directory();
            if (directory < 0 || !ensure_startup_current(directory)) {
                if (directory >= 0) close(directory);
                close(fd); return 1;
            }
        }
    }
    identified = identified && build_ok && !write_all(fd, "STATUS\n", 7) && !read_line(fd, response, sizeof response);
    if (identified && (!strncmp(response, "UNAVAILABLE ", 12) || !strcmp(response, "ERR"))) {
        close(fd);
        int result = matched ? (!strncmp(response, "UNAVAILABLE ", 12) ? 0 : 1)
                             : (retire_stale_launch(peer.pid, directory, deadline) ? 1 : 2);
        close(directory);
        return result;
    }
    char ready_build[65];
    int ready = identified && parse_ready_status(response, ready_build);
    close(fd);
    if (ready && matched && !strcmp(ready_build, helper_build_id())) { close(directory); return 0; }
    if (ready && !matched) {
        /* Never retire a READY incumbent unless this successor proves its own cgroup custody first. */
        if (recovery_custody()) { close(directory); return 1; }
        int replaced = replace_bootstrap_incumbent(directory, peer.pid, deadline);
        close(directory);
        return replaced == 1 ? 0 : replaced == 0 ? 2 : 1;
    }
    close(directory);
    return 1;
}
/* The historical inode/comm retirement path applies only to a proved legacy
 * protocol. A merged incumbent owns an independent guardian even when its socket
 * worker is temporarily absent, and must use the explicit Guard replacement. */
int adb_recovery_legacy_main(const char *name) {
    int fd = socket(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC | SOCK_NONBLOCK, 0);
    if (fd < 0) return 0;
    struct sockaddr_un address = { .sun_family = AF_UNIX };
    size_t length = strlen(name);
    if (length + 1 > sizeof address.sun_path) { close(fd); return 0; }
    memcpy(address.sun_path + 1, name, length);
    if (connect(fd, (struct sockaddr *)&address, offsetof(struct sockaddr_un, sun_path) + 1 + length)) {
        if (errno != EINPROGRESS || ensure_wait(fd, POLLOUT, now_ms() + 2000)) { close(fd); return 0; }
        int error = 0; socklen_t error_size = sizeof error;
        if (getsockopt(fd, SOL_SOCKET, SO_ERROR, &error, &error_size) || error) { close(fd); return 0; }
    }
    struct ucred peer; socklen_t size = sizeof peer;
    if (getsockopt(fd, SOL_SOCKET, SO_PEERCRED, &peer, &size) || peer.uid || peer.pid <= 1) { close(fd); return 0; }
    struct timeval timeout = { .tv_sec = 2 };
    (void)setsockopt(fd, SOL_SOCKET, SO_SNDTIMEO, &timeout, sizeof timeout);
    read_deadline = now_ms() + 2000;
    char response[160], version[32], extra; unsigned major = 0, minor = 0;
    int legacy = !write_all(fd, "VERSION\n", 8) && !read_line(fd, response, sizeof response) &&
        sscanf(response, "HELPER version=%31s proto=%u.%u %c", version, &major, &minor, &extra) == 3 && major == 1 && minor < 16;
    close(fd); return legacy;
}
