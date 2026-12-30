// Production sysexec: real exec / pipe / thread / reboot. See sysexec.h for why this is isolated.
#include "sysexec.h"

#include <errno.h>
#include <fcntl.h>
#include <limits.h>
#include <pthread.h>
#include <poll.h>
#include <signal.h>
#include <stdint.h>
#include <stdlib.h>
#include <string.h>
#include <sys/prctl.h>
#include <sys/socket.h>
#include <sys/stat.h>
#include <sys/wait.h>
#include <time.h>
#include <unistd.h>

/* The lifecycle parent forks C executors after Guard work, so no delayed reap
 * may add a thread there. Reserve custody before each fork, including children
 * still owned by their caller, and poll only explicitly deferred children. */
#define OWNER_CHILD_LIMIT 8
static pid_t lifecycle_owner;
static struct { pid_t pid; int deferred; } owner_children[OWNER_CHILD_LIMIT];

void sysexec_set_lifecycle_owner(int enabled) {
    pid_t owner = enabled ? getpid() : 0;
    if (lifecycle_owner == owner) return;
    lifecycle_owner = owner;
    memset(owner_children, 0, sizeof owner_children);
}
static int in_lifecycle_owner(void) {
    return lifecycle_owner != 0 && lifecycle_owner == getpid();
}
int sysexec_reap_pending(void) {
    if (!in_lifecycle_owner()) return 0;
    int pending = 0;
    for (int i = 0; i < OWNER_CHILD_LIMIT; i++) {
        if (!owner_children[i].deferred) continue;
        pid_t done = waitpid(owner_children[i].pid, NULL, WNOHANG);
        if (done == owner_children[i].pid || (done < 0 && errno == ECHILD)) {
            owner_children[i].pid = 0;
            owner_children[i].deferred = 0;
        } else pending++;
    }
    return pending;
}
static pid_t wait_owned_child(pid_t pid, int *status, int options) {
    pid_t done = waitpid(pid, status, options);
    if (in_lifecycle_owner() && (done == pid || (done < 0 && errno == ECHILD))) {
        for (int i = 0; i < OWNER_CHILD_LIMIT; i++) if (owner_children[i].pid == pid) {
            owner_children[i].pid = 0;
            owner_children[i].deferred = 0;
            break;
        }
    }
    return done;
}
static pid_t fork_owned_child(void) {
    int slot = -1;
    if (in_lifecycle_owner()) {
        (void)sysexec_reap_pending();
        for (int i = 0; i < OWNER_CHILD_LIMIT; i++) if (!owner_children[i].pid) { slot = i; break; }
        if (slot < 0) { errno = EAGAIN; return -1; }
        owner_children[slot].pid = -1;
    }
    pid_t child = fork();
    if (slot >= 0) {
        if (child == 0) sysexec_set_lifecycle_owner(0);
        else owner_children[slot].pid = child > 0 ? child : 0;
    }
    return child;
}
static int defer_owner_child(pid_t pid) {
    for (int i = 0; i < OWNER_CHILD_LIMIT; i++) if (owner_children[i].pid == pid) {
        owner_children[i].deferred = 1;
        return 1;
    }
    /* Only start APIs reserve owner custody. An unknown PID cannot consume a
     * hidden extra slot or cause the fork-owning parent to create a thread. */
    return -1;
}

int sysexec_run_constant(const char *program) {
    if (!program) return -1;
    const char *const argv[] = { "sh", "-c", program, NULL };
    return sysexec_run_argv("/system/bin/sh", argv, 0);
}

int sysexec_run_constant_deadline(const char *program, unsigned deadline_ms, unsigned *elapsed_ms) {
    if (!program) return -1;
    const char *const argv[] = { "sh", "-c", program, NULL };
    return sysexec_run_argv_deadline("/system/bin/sh", argv, 0, deadline_ms, elapsed_ms);
}

// Several /system/bin actuators — pm, am, appops, settings — are shell wrappers whose real body is
// `exec app_process … com.android.commands.…`, and app_process aborts outright without ANDROID_ROOT
// and ANDROID_DATA. A daemon launched from init inherits neither, so every one of those actuators
// died with SIGABRT here while the same command succeeded from a root shell that had them. Measured
// on an Android 8.1 device, 2026-09-20: `env -i PATH=/system/bin:/vendor/bin pm path android`
// returns 134, and adding exactly these two returns 0. Keep the environment otherwise minimal:
// these name the platform's own fixed roots, not anything a caller can influence.
static char *const clean_env[] = {
    "PATH=/system/bin:/vendor/bin",
    "ANDROID_ROOT=/system",
    "ANDROID_DATA=/data",
    "LANG=C",
    "LC_ALL=C",
    NULL
};

#define PLATFORM_ROOT_COUNT 6u

struct platform_exec_env {
    char *roots[PLATFORM_ROOT_COUNT];
    char *env[sizeof clean_env / sizeof clean_env[0] + 1u + PLATFORM_ROOT_COUNT];
};

static char *const *prepare_platform_exec_env(const char *path, struct platform_exec_env *built);
static void free_platform_exec_env(struct platform_exec_env *built);

// Some vendor builds ship these fixed platform wrappers without a shebang. Raw execve then
// returns ENOEXEC even though an interactive shell runs them. Interpret only that format failure,
// only for these trusted paths, and keep every argument separate (never shell command text).
static void exec_platform_argv(const char *path, const char *const argv[], char *const env[]) {
    execve(path, (char *const *)argv, env);
    if (errno != ENOEXEC ||
        (strcmp(path, "/system/bin/pm") != 0 && strcmp(path, "/system/bin/am") != 0 &&
         strcmp(path, "/system/bin/appops") != 0 && strcmp(path, "/system/bin/settings") != 0 &&
         strcmp(path, "/system/bin/dpm") != 0 && strcmp(path, "/system/bin/monkey") != 0)) return;

    // All callers have small fixed vectors. Bound the fallback without allocating after fork.
    const char *shell_argv[66] = { "sh", path };
    size_t i = 1;
    for (; argv[i]; i++) {
        if (i >= 64) { errno = E2BIG; return; }
        shell_argv[i + 1] = argv[i];
    }
    shell_argv[i + 1] = NULL;
    execve("/system/bin/sh", (char *const *)shell_argv, env);
}

static void close_inherited_fds(int keep_a, int keep_b) {
    long limit = sysconf(_SC_OPEN_MAX);
    if (limit < 0 || limit > 65536) limit = 65536;
    for (int fd = STDERR_FILENO + 1; fd < limit; fd++)
        if (fd != keep_a && fd != keep_b) close(fd);
}

static void child_exec_env(const char *path, const char *const argv[], int input, int output, int error, char *const env[]) {
    if (dup2(input, STDIN_FILENO) < 0 || dup2(output, STDOUT_FILENO) < 0 ||
        dup2(error, STDERR_FILENO) < 0) _exit(127);
    close_inherited_fds(-1, -1);
    exec_platform_argv(path, argv, env);
    _exit(127);
}

static int wait_child(pid_t pid) {
    int status;
    while (wait_owned_child(pid, &status, 0) < 0) {
        if (errno != EINTR) return -1;
    }
    return status;
}

static pid_t spawn_argv(const char *path, const char *const argv[], int quiet, int parent_death) {
    if (!path || path[0] != '/' || !argv || !argv[0]) return -1;

    int null_fd = -1;
    if (quiet) {
        null_fd = open("/dev/null", O_RDWR | O_CLOEXEC);
        if (null_fd < 0) return -1;
    }

    struct platform_exec_env built;
    char *const *env = prepare_platform_exec_env(path, &built);
    pid_t parent = getpid();
    pid_t pid = fork_owned_child();
    if (pid == 0) {
        if (parent_death &&
            (prctl(PR_SET_PDEATHSIG, SIGKILL) != 0 || getppid() != parent)) _exit(127);
        // Own process group, so that killing an expired actuator kills everything it forked: several
        // /system/bin actuators are wrappers that spawn their real worker, and signalling only the
        // direct child would leave that worker running unowned past its deadline.
        (void)setpgid(0, 0);
        if (quiet) child_exec_env(path, argv, null_fd, null_fd, null_fd, env);
        close_inherited_fds(-1, -1);
        exec_platform_argv(path, argv, env);
        _exit(127);
    }
    free_platform_exec_env(&built);
    if (pid < 0) {
        if (null_fd >= 0) close(null_fd);
        return -1;
    }

    // Both sides create the group so neither can observe a window where it does not exist yet: this
    // one fails harmlessly (EACCES) once the child has passed exec, by which point the child's own
    // setpgid has long since succeeded.
    (void)setpgid(pid, pid);
    if (null_fd >= 0) close(null_fd);
    return pid;
}

int sysexec_run_argv(const char *path, const char *const argv[], int quiet) {
    pid_t pid = spawn_argv(path, argv, quiet, 0);
    if (pid < 0) return -1;
    return wait_child(pid);
}

// Poll rather than install a SIGCHLD handler: this daemon is thread-per-connection, and a process-wide
// handler to bound one actuator would reach every other thread's children.
#define WAIT_POLL_MS 20u
// After SIGKILL the child normally becomes reapable within milliseconds, so a short inline grace
// completes the common case without spawning anything. A child wedged in uninterruptible sleep can
// outlast any grace, and it must neither become a second unbounded wait on the connection thread nor
// be abandoned as a permanent zombie. The lifecycle parent tracks it for later nonblocking ticks;
// an ordinary socket worker hands it to a detached reaper until the kernel releases the child.
#define REAP_GRACE_MS 500u

static void *reap_child_thread(void *arg) {
    pid_t pid = (pid_t)(intptr_t)arg;
    int status;
    while (wait_owned_child(pid, &status, 0) < 0 && errno == EINTR) continue;
    return NULL;
}

// Wait up to [deadline_ms] for [pid]. Returns its wait status, or -1 if the deadline passed first.
// [waited_out] always receives the elapsed portion of the deadline, including on the -1 paths.
static int wait_child_deadline(pid_t pid, unsigned deadline_ms, unsigned *waited_out) {
    unsigned waited = 0;
    for (;;) {
        int status;
        pid_t done = wait_owned_child(pid, &status, WNOHANG);
        if (done == pid) {
            *waited_out = waited;
            return status;
        }
        if (done < 0 && errno != EINTR) {
            *waited_out = waited;
            return -1;
        }
        if (waited >= deadline_ms) {
            *waited_out = waited;
            return -1;
        }
        unsigned remaining = deadline_ms - waited;
        unsigned slice = remaining < WAIT_POLL_MS ? remaining : WAIT_POLL_MS;
        sysexec_sleep_ms(slice);
        waited += slice;
    }
}

static int signal_process_group(pid_t pid) {
    if (kill(-pid, SIGKILL) == 0) return 0;
    // The child creates its own group before exec and the parent races to create the same group. A
    // direct-child fallback retains the prior fail-safe for a kernel that reports the group missing.
    if (kill(pid, SIGKILL) == 0 || errno == ESRCH) return 0;
    return -1;
}

// Reap for at most the RC1 inline grace. The caller receives the exact wait status only when this
// thread performed the reap; 1 means deferred custody owns the eventual reap, and -1 means wait
// ownership was lost. This keeps every post-SIGKILL path bounded without inventing a wait status.
static int reap_child_bounded(pid_t pid, int *status) {
    unsigned waited = 0;
    int result = wait_child_deadline(pid, REAP_GRACE_MS, &waited);
    if (result >= 0) {
        if (status) *status = result;
        return 0;
    }
    if (waited < REAP_GRACE_MS) return -1;
    if (in_lifecycle_owner()) return defer_owner_child(pid);
    return sysexec_spawn(reap_child_thread, (void *)(intptr_t)pid) == 0 ? 1 : -1;
}

static int terminate_child_bounded(pid_t pid, int *status) {
    if (signal_process_group(pid) != 0) return -1;
    return reap_child_bounded(pid, status);
}

int sysexec_run_argv_deadline(const char *path, const char *const argv[], int quiet,
                              unsigned deadline_ms, unsigned *elapsed_ms) {
    unsigned elapsed = 0;
    pid_t pid = spawn_argv(path, argv, quiet, 0);
    if (pid < 0) {
        if (elapsed_ms) *elapsed_ms = 0;
        return -1;
    }
    int status = wait_child_deadline(pid, deadline_ms, &elapsed);
    if (status < 0 && elapsed >= deadline_ms) {
        // Kill the whole process group, not just the direct child: a wrapper's forked worker would
        // otherwise keep acting past the deadline, unowned. The direct kill is the fallback for the
        // (should-be-impossible) case where the group was never created.
        (void)signal_process_group(pid);
        unsigned reaped = 0;
        int reap_status = wait_child_deadline(pid, REAP_GRACE_MS, &reaped);
        if (reap_status < 0 && reaped >= REAP_GRACE_MS) {
            if (in_lifecycle_owner()) (void)defer_owner_child(pid);
            else (void)sysexec_spawn(reap_child_thread, (void *)(intptr_t)pid);
        }
        elapsed += reaped;
    }
    if (elapsed_ms) *elapsed_ms = elapsed;
    return status;
}

static int monotonic_millis(unsigned long long *value) {
    struct timespec now;
    if (clock_gettime(CLOCK_MONOTONIC, &now) != 0 || now.tv_sec < 0) return -1;
    unsigned long long seconds = (unsigned long long)now.tv_sec;
    if (seconds > (~0ULL) / 1000ULL) return -1;
    *value = seconds * 1000ULL + (unsigned long long)now.tv_nsec / 1000000ULL;
    return 0;
}

int sysexec_run_argv_timeout(const char *path, const char *const argv[], int quiet,
                             unsigned timeout_ms, int *timed_out) {
    if (timed_out) *timed_out = 0;
    if (!path || path[0] != '/' || !argv || !argv[0] || timeout_ms == 0) return -1;
    pid_t pid = spawn_argv(path, argv, quiet, 1);
    if (pid < 0) return -1;
    unsigned long long start;
    if (monotonic_millis(&start) != 0 || start > (~0ULL) - timeout_ms) {
        (void)terminate_child_bounded(pid, NULL);
        return -1;
    }
    const unsigned long long deadline = start + timeout_ms;
    for (;;) {
        int status;
        pid_t waited = wait_owned_child(pid, &status, WNOHANG);
        if (waited == pid) return status;
        if (waited < 0 && errno != EINTR) return -1;
        unsigned long long now;
        if (monotonic_millis(&now) != 0) {
            (void)terminate_child_bounded(pid, NULL);
            return -1;
        }
        if (now >= deadline) {
            (void)terminate_child_bounded(pid, NULL);
            if (timed_out) *timed_out = 1;
            return -2;
        }
        unsigned long long remaining = deadline - now;
        unsigned long long sleep_ms = remaining < 20ULL ? remaining : 20ULL;
        struct timespec pause = {
            .tv_sec = (time_t)(sleep_ms / 1000ULL),
            .tv_nsec = (long)(sleep_ms % 1000ULL) * 1000000L,
        };
        while (nanosleep(&pause, &pause) != 0 && errno == EINTR) { }
    }
}

int sysexec_start_argv(const char *path, const char *const argv[], int quiet, pid_t *pid_out) {
    if (!path || path[0] != '/' || !argv || !argv[0] || !pid_out) return -1;
    int errors[2];
    if (pipe(errors) != 0) return -1;
    (void)fcntl(errors[0], F_SETFD, FD_CLOEXEC);
    (void)fcntl(errors[1], F_SETFD, FD_CLOEXEC);
    int null_fd = quiet ? open("/dev/null", O_RDWR | O_CLOEXEC) : -1;
    if (quiet && null_fd < 0) { close(errors[0]); close(errors[1]); return -1; }
    struct platform_exec_env built;
    char *const *env = prepare_platform_exec_env(path, &built);
    pid_t parent = getpid();
    pid_t pid = fork_owned_child();
    if (pid == 0) {
        close(errors[0]);
        int failure = 0;
        if (prctl(PR_SET_PDEATHSIG, SIGKILL) != 0 || getppid() != parent ||
            setpgid(0, 0) != 0) failure = errno ? errno : EIO;
        if (!failure && quiet &&
            (dup2(null_fd, STDIN_FILENO) < 0 || dup2(null_fd, STDOUT_FILENO) < 0 ||
             dup2(null_fd, STDERR_FILENO) < 0)) failure = errno ? errno : EIO;
        if (!failure) {
            close_inherited_fds(errors[1], -1);
            exec_platform_argv(path, argv, env);
            failure = errno ? errno : EIO;
        }
        const unsigned char *error_bytes = (const unsigned char *)&failure;
        size_t error_used = 0;
        while (error_used < sizeof failure) {
            ssize_t written = write(errors[1], error_bytes + error_used,
                                    sizeof failure - error_used);
            if (written < 0 && errno == EINTR) continue;
            if (written <= 0) break;
            error_used += (size_t)written;
        }
        _exit(127);
    }
    free_platform_exec_env(&built);
    if (pid < 0) {
        if (null_fd >= 0) close(null_fd);
        close(errors[0]); close(errors[1]);
        return -1;
    }
    (void)setpgid(pid, pid);
    if (null_fd >= 0) close(null_fd);
    close(errors[1]);
    int child_error = 0;
    ssize_t count;
    do count = read(errors[0], &child_error, sizeof child_error); while (count < 0 && errno == EINTR);
    close(errors[0]);
    if (count != 0) {
        (void)wait_child(pid);
        return -1;
    }
    *pid_out = pid;
    return 0;
}

int sysexec_start_stdout_argv(const char *path, const char *const argv[], pid_t *pid_out,
                              int *stdout_fd) {
    if (!path || path[0] != '/' || !argv || !argv[0] || !pid_out || !stdout_fd) return -1;
    int output[2], errors[2];
    if (pipe(output) != 0) return -1;
    if (pipe(errors) != 0) { close(output[0]); close(output[1]); return -1; }
    (void)fcntl(output[0], F_SETFD, FD_CLOEXEC);
    (void)fcntl(output[1], F_SETFD, FD_CLOEXEC);
    (void)fcntl(errors[0], F_SETFD, FD_CLOEXEC);
    (void)fcntl(errors[1], F_SETFD, FD_CLOEXEC);
    int null_fd = open("/dev/null", O_RDWR | O_CLOEXEC);
    if (null_fd < 0) {
        close(output[0]); close(output[1]); close(errors[0]); close(errors[1]);
        return -1;
    }
    struct platform_exec_env built;
    char *const *env = prepare_platform_exec_env(path, &built);
    pid_t parent = getpid();
    pid_t pid = fork_owned_child();
    if (pid == 0) {
        close(output[0]); close(errors[0]);
        int failure = 0;
        if (prctl(PR_SET_PDEATHSIG, SIGKILL) != 0 || getppid() != parent ||
            setpgid(0, 0) != 0 || dup2(null_fd, STDIN_FILENO) < 0 ||
            dup2(output[1], STDOUT_FILENO) < 0 || dup2(null_fd, STDERR_FILENO) < 0)
            failure = errno ? errno : EIO;
        if (!failure) {
            close_inherited_fds(errors[1], -1);
            exec_platform_argv(path, argv, env);
            failure = errno ? errno : EIO;
        }
        const unsigned char *bytes = (const unsigned char *)&failure;
        size_t used = 0;
        while (used < sizeof failure) {
            ssize_t written = write(errors[1], bytes + used, sizeof failure - used);
            if (written < 0 && errno == EINTR) continue;
            if (written <= 0) break;
            used += (size_t)written;
        }
        _exit(127);
    }
    free_platform_exec_env(&built);
    if (pid < 0) {
        close(null_fd); close(output[0]); close(output[1]); close(errors[0]); close(errors[1]);
        return -1;
    }
    (void)setpgid(pid, pid);
    close(null_fd); close(output[1]); close(errors[1]);
    int child_error = 0;
    ssize_t count;
    do count = read(errors[0], &child_error, sizeof child_error); while (count < 0 && errno == EINTR);
    close(errors[0]);
    if (count != 0) {
        close(output[0]);
        (void)wait_child(pid);
        return -1;
    }
    *pid_out = pid;
    *stdout_fd = output[0];
    return 0;
}

int sysexec_poll_argv(pid_t pid, int *status) {
    if (pid <= 1 || !status) return -1;
    pid_t result;
    do result = wait_owned_child(pid, status, WNOHANG); while (result < 0 && errno == EINTR);
    return result == 0 ? 0 : (result == pid ? 1 : -1);
}

int sysexec_terminate_argv(pid_t pid, int *status) {
    if (pid <= 1 || !status) return -1;
    // Preserve the API's exact-status contract: deferred custody safely owns the reap but returns
    // -1 because this caller cannot truthfully supply the eventual raw wait status.
    return terminate_child_bounded(pid, status) == 0 ? 0 : -1;
}

static int pipe_argv(const char *path, const char *const argv[], int output_fd,
                     char *capture, size_t capacity) {
    if (!path || path[0] != '/' || !argv || !argv[0] || (capture && capacity == 0)) return -1;
    int pipefd[2];
    if (pipe(pipefd) != 0) return -1;
    (void)fcntl(pipefd[0], F_SETFD, FD_CLOEXEC);
    (void)fcntl(pipefd[1], F_SETFD, FD_CLOEXEC);
    int null_fd = open("/dev/null", O_RDWR | O_CLOEXEC);
    if (null_fd < 0) { close(pipefd[0]); close(pipefd[1]); return -1; }
    struct platform_exec_env built;
    char *const *env = prepare_platform_exec_env(path, &built);
    pid_t pid = fork_owned_child();
    if (pid == 0) {
        close(pipefd[0]);
        child_exec_env(path, argv, null_fd, pipefd[1], null_fd, env);
    }
    free_platform_exec_env(&built);
    if (pid < 0) { close(null_fd); close(pipefd[0]); close(pipefd[1]); return -1; }
    close(null_fd);
    close(pipefd[1]);
    size_t used = 0;
    int io_ok = 1;
    char buf[8192];
    for (;;) {
        ssize_t n = read(pipefd[0], buf, sizeof buf);
        if (n < 0 && errno == EINTR) continue;
        if (n < 0) { io_ok = 0; break; }
        if (n == 0) break;
        if (capture) {
            size_t available = capacity - 1 - used;
            size_t take = (size_t)n < available ? (size_t)n : available;
            if (take) memcpy(capture + used, buf, take);
            used += take;
            if (take != (size_t)n) io_ok = 0;
        } else {
            size_t offset = 0;
            while (offset < (size_t)n) {
                ssize_t written = write(output_fd, buf + offset, (size_t)n - offset);
                if (written < 0 && errno == EINTR) continue;
                if (written <= 0) { io_ok = 0; break; }
                offset += (size_t)written;
            }
        }
        if (!io_ok) break;
    }
    close(pipefd[0]);
    if (capture) capture[used] = '\0';
    if (!io_ok) {
        kill(pid, SIGKILL);
        (void)wait_child(pid);
        return -1;
    }
    return wait_child(pid);
}

int sysexec_capture_argv(const char *path, const char *const argv[], char *output, size_t capacity) {
    if (!output || capacity == 0) return -1;
    output[0] = '\0';
    return pipe_argv(path, argv, -1, output, capacity);
}

static int capture_argv_io(const char *path, const char *const argv[], char *output,
                           size_t capacity, unsigned timeout_ms, int *timed_out,
                           char *const env[], size_t *output_size, int stdin_fd, int merge_stderr,
                           int drain_overflow);

static int capture_argv_timeout_env(const char *path, const char *const argv[], char *output,
                                 size_t capacity, unsigned timeout_ms, int *timed_out,
                                 char *const env[], size_t *output_size) {
    return capture_argv_io(path, argv, output, capacity, timeout_ms, timed_out, env, output_size, -1, 0, 0);
}

int sysexec_capture_argv_io(const char *path, const char *const argv[], char *output,
                            size_t capacity, unsigned timeout_ms, int *timed_out,
                            int stdin_fd, int merge_stderr) {
    return capture_argv_io(path, argv, output, capacity, timeout_ms, timed_out, clean_env, NULL,
                           stdin_fd, merge_stderr, 0);
}

int sysexec_capture_argv_io_len(const char *path, const char *const argv[], char *output,
                                size_t capacity, unsigned timeout_ms, int *timed_out,
                                int stdin_fd, int merge_stderr, size_t *used) {
    return capture_argv_io(path, argv, output, capacity, timeout_ms, timed_out, clean_env, used,
                           stdin_fd, merge_stderr, 0);
}

#ifndef HAPANELD_INIT_ENVIRON_RC
#define HAPANELD_INIT_ENVIRON_RC "/init.environ.rc"
#endif
#ifndef HAPANELD_INIT_ENVIRON_RC_FALLBACK
#define HAPANELD_INIT_ENVIRON_RC_FALLBACK "/system/etc/init/hw/init.environ.rc"
#endif
#ifndef HAPANELD_DERIVED_CLASSPATH_RC
#define HAPANELD_DERIVED_CLASSPATH_RC "/data/system/environ/classpath"
#endif

#define PLATFORM_ROOT_FILE_MAX 131072u
#define PLATFORM_ROOT_VALUE_MAX 16384u

static const char *const platform_root_names[PLATFORM_ROOT_COUNT] = {
    "BOOTCLASSPATH",
    "DEX2OATBOOTCLASSPATH",
    "ANDROID_ART_ROOT",
    "ANDROID_I18N_ROOT",
    "ANDROID_TZDATA_ROOT",
    "ANDROID_RUNTIME_ROOT",
};

static int platform_uid_trusted(uid_t uid, int allow_system_uid) {
#ifdef HAPANELD_TEST
    if (uid == geteuid()) return 1;
#endif
    return uid == 0 || (allow_system_uid && uid == 1000);
}

static int valid_platform_path_slice(const char *path, size_t len) {
    if (len == 0 || path[0] != '/') return 0;
    size_t i = 0;
    while (i < len) {
        unsigned char c = (unsigned char)path[i];
        if (c < 0x21u || c > 0x7eu || c == ':') return 0;
        if (c == '/') {
            i++;
            continue;
        }
        size_t start = i;
        while (i < len && path[i] != '/') {
            unsigned char ch = (unsigned char)path[i];
            if (ch < 0x21u || ch > 0x7eu || ch == ':') return 0;
            i++;
        }
        if (i - start == 2u && path[start] == '.' && path[start + 1u] == '.') return 0;
    }
    return 1;
}

static int valid_platform_root_value(size_t index, const char *value, size_t len) {
    if (len == 0 || len > PLATFORM_ROOT_VALUE_MAX) return 0;
    if (index > 1u) return valid_platform_path_slice(value, len);
    // BOOTCLASSPATH and DEX2OATBOOTCLASSPATH are colon-separated lists of non-empty absolute paths.
    size_t start = 0;
    for (size_t i = 0; i <= len; i++) {
        if (i < len && value[i] != ':') continue;
        if (!valid_platform_path_slice(value + start, i - start)) return 0;
        start = i + 1u;
    }
    return 1;
}

static void parse_platform_roots_buffer(const char *buf, size_t len,
                                        char *entries[PLATFORM_ROOT_COUNT]) {
    if (memchr(buf, '\0', len) != NULL) return;
    size_t pos = 0;
    while (pos < len) {
        size_t line_end = pos;
        while (line_end < len && buf[line_end] != '\n') line_end++;
        size_t end = line_end;
        if (end > pos && buf[end - 1u] == '\r') end--;
        size_t p = pos;
        pos = line_end < len ? line_end + 1u : len;

        while (p < end && (buf[p] == ' ' || buf[p] == '\t')) p++;
        if (end - p < 7u || memcmp(buf + p, "export", 6u) != 0 ||
            (buf[p + 6u] != ' ' && buf[p + 6u] != '\t')) continue;
        p += 6u;
        while (p < end && (buf[p] == ' ' || buf[p] == '\t')) p++;
        size_t name_start = p;
        while (p < end && buf[p] != ' ' && buf[p] != '\t') p++;
        size_t name_len = p - name_start;
        if (name_len == 0 || p >= end) continue;

        size_t match = PLATFORM_ROOT_COUNT;
        for (size_t i = 0; i < PLATFORM_ROOT_COUNT; i++) {
            size_t want_len = strlen(platform_root_names[i]);
            if (name_len == want_len &&
                memcmp(buf + name_start, platform_root_names[i], want_len) == 0) {
                match = i;
                break;
            }
        }
        if (match == PLATFORM_ROOT_COUNT) continue;

        while (p < end && (buf[p] == ' ' || buf[p] == '\t')) p++;
        size_t val_start = p;
        while (p < end && buf[p] != ' ' && buf[p] != '\t') p++;
        size_t val_len = p - val_start;
        while (p < end && (buf[p] == ' ' || buf[p] == '\t')) p++;
        if (p < end && buf[p] != '#') continue;

        if (val_len >= 2u && buf[val_start] == '"' && buf[val_start + val_len - 1u] == '"') {
            val_start++;
            val_len -= 2u;
        }
        if (!valid_platform_root_value(match, buf + val_start, val_len)) continue;

        char *entry = malloc(name_len + 1u + val_len + 1u);
        if (!entry) continue;
        memcpy(entry, platform_root_names[match], name_len);
        entry[name_len] = '=';
        memcpy(entry + name_len + 1u, buf + val_start, val_len);
        entry[name_len + 1u + val_len] = '\0';
        free(entries[match]);
        entries[match] = entry;
    }
}

static int open_platform_roots_file(const char *path, int follow_symlink, int allow_system_uid) {
    if (!path || path[0] != '/') { errno = EINVAL; return -1; }
    int fd = -1;
    int dir_private = 0;
    if (follow_symlink) {
        fd = open(path, O_RDONLY | O_NONBLOCK | O_CLOEXEC);
    } else {
        const char *slash = strrchr(path, '/');
        if (!slash || slash == path || slash[1] == '\0') { errno = EINVAL; return -1; }
        size_t dir_len = (size_t)(slash - path);
        if (dir_len >= PATH_MAX) { errno = ENAMETOOLONG; return -1; }
        char dir_path[PATH_MAX];
        memcpy(dir_path, path, dir_len);
        dir_path[dir_len] = '\0';
        int dir_fd = open(dir_path, O_RDONLY | O_DIRECTORY | O_NOFOLLOW | O_CLOEXEC);
        if (dir_fd < 0) return -1;
        struct stat dir_st;
        if (fstat(dir_fd, &dir_st) != 0 || !S_ISDIR(dir_st.st_mode) ||
            !platform_uid_trusted(dir_st.st_uid, allow_system_uid) ||
            (dir_st.st_mode & 0022u) != 0) {
            close(dir_fd);
            errno = EACCES;
            return -1;
        }
        // Android 12+ derive_classpath writes /data/system/environ/classpath inside a 0700
        // system:system directory using default open mode (which may be 0666 under init's umask).
        dir_private = (dir_st.st_mode & 0077u) == 0;
        fd = openat(dir_fd, slash + 1, O_RDONLY | O_NOFOLLOW | O_NONBLOCK | O_CLOEXEC);
        int saved = errno;
        close(dir_fd);
        if (fd < 0) { errno = saved; return -1; }
    }
    if (fd < 0) return -1;
    struct stat st;
    if (fstat(fd, &st) != 0 || !S_ISREG(st.st_mode) ||
        !platform_uid_trusted(st.st_uid, allow_system_uid) ||
        (!dir_private && (st.st_mode & 0022u) != 0) ||
        st.st_size < 0 || (uint64_t)st.st_size > PLATFORM_ROOT_FILE_MAX) {
        close(fd);
        errno = EACCES;
        return -1;
    }
    return fd;
}

static int load_platform_roots_file(const char *path, int follow_symlink, int allow_system_uid,
                                    char *entries[PLATFORM_ROOT_COUNT]) {
    int fd = open_platform_roots_file(path, follow_symlink, allow_system_uid);
    if (fd < 0) return -1;
    char *buf = malloc(PLATFORM_ROOT_FILE_MAX + 1u);
    if (!buf) { close(fd); errno = ENOMEM; return -1; }
    size_t used = 0;
    int overflow = 0;
    int io_err = 0;
    for (;;) {
        ssize_t n = read(fd, buf + used, PLATFORM_ROOT_FILE_MAX + 1u - used);
        if (n < 0) {
            if (errno == EINTR) continue;
            io_err = 1;
            break;
        }
        if (n == 0) break;
        used += (size_t)n;
        if (used > PLATFORM_ROOT_FILE_MAX) { overflow = 1; break; }
    }
    close(fd);
    if (!io_err && !overflow && used > 0) parse_platform_roots_buffer(buf, used, entries);
    free(buf);
    return 0;
}

// Fixed /system/bin actuators that invoke app_process on Android 10+ (dpm on Android 10-11,
// input on Android 10 and some vendor 11 builds, monkey/uiautomator/svc across Android 10-14+).
// Every other command (am, pm, appops, settings, wm, cmd, dumpsys, etc.) keeps minimal clean_env.
static int path_needs_platform_runtime_roots(const char *path) {
    return strcmp(path, "/system/bin/dpm") == 0 ||
           strcmp(path, "/system/bin/monkey") == 0 ||
           strcmp(path, "/system/bin/uiautomator") == 0 ||
           strcmp(path, "/system/bin/svc") == 0 ||
           strcmp(path, "/system/bin/input") == 0;
}

static void load_platform_runtime_roots(char *roots[PLATFORM_ROOT_COUNT]) {
    if (load_platform_roots_file(HAPANELD_INIT_ENVIRON_RC, 1, 0, roots) != 0 &&
        errno == ENOENT) {
        (void)load_platform_roots_file(HAPANELD_INIT_ENVIRON_RC_FALLBACK, 1, 0, roots);
    }
    (void)load_platform_roots_file(HAPANELD_DERIVED_CLASSPATH_RC, 0, 1, roots);
}

static void free_platform_exec_env(struct platform_exec_env *built) {
    int saved = errno;
    for (size_t i = 0; i < PLATFORM_ROOT_COUNT; i++) {
        free(built->roots[i]);
        built->roots[i] = NULL;
    }
    errno = saved;
}

// Android 10+ app_process needs the platform's APEX runtime roots, BOOTCLASSPATH, and (Android
// 12+/14+) DEX2OATBOOTCLASSPATH to start ART (measured on Android 11, 2026-12-20, and Android 14,
// 2026-12-30: under clean_env alone it exits 0 with no output, and without DEX2OATBOOTCLASSPATH
// Android 14 ART aborts). Read only the allowlisted keys from the platform's own init export files,
// never from a caller or environ, and pass them only to app_process-based execs while keeping
// clean_env minimal for every other command.
static char *const *build_platform_exec_env(struct platform_exec_env *built, char *extra) {
    memset(built, 0, sizeof *built);
    load_platform_runtime_roots(built->roots);

    size_t n = 0;
    for (size_t i = 0; clean_env[i]; i++) built->env[n++] = clean_env[i];
    if (extra) built->env[n++] = extra;
    for (size_t i = 0; i < PLATFORM_ROOT_COUNT; i++) {
        if (built->roots[i]) built->env[n++] = built->roots[i];
    }
    built->env[n] = NULL;
    return built->env;
}

static char *const *prepare_platform_exec_env(const char *path, struct platform_exec_env *built) {
    memset(built, 0, sizeof *built);
    if (!path || !path_needs_platform_runtime_roots(path)) return clean_env;
    // Android 11+ uiautomator's DumpCommand.<clinit> dereferences getenv("EXTERNAL_STORAGE") even
    // when given an explicit dump path, crashing with NPE/SIGKILL when absent.
    static char uiautomator_storage[] = "EXTERNAL_STORAGE=/sdcard";
    char *extra = strcmp(path, "/system/bin/uiautomator") == 0 ? uiautomator_storage : NULL;
    return build_platform_exec_env(built, extra);
}

int sysexec_capture_apk_verifier(const char *verifier_path, const char *sdk,
                                 const char *apk_path, char *output, size_t capacity,
                                 unsigned timeout_ms, size_t *used) {
    if (used) *used = 0;
    if (!verifier_path || verifier_path[0] != '/' || !sdk || !sdk[0] ||
        !apk_path || apk_path[0] != '/' || !output || capacity == 0 || timeout_ms == 0)
        return -1;
    size_t verifier_len = strlen(verifier_path);
    if (verifier_len >= PATH_MAX || !valid_platform_path_slice(verifier_path, verifier_len))
        return -1;
    static const char cp_prefix[] = "CLASSPATH=";
    char classpath[PATH_MAX + sizeof cp_prefix];
    memcpy(classpath, cp_prefix, sizeof cp_prefix - 1u);
    memcpy(classpath + sizeof cp_prefix - 1u, verifier_path, verifier_len + 1u);

    struct platform_exec_env built;
    char *const *env = build_platform_exec_env(&built, classpath);
    const char *const argv[] = {
        "app_process", "/system/bin",
        "io.panelassistant.android.helper.VerifyApk", sdk, apk_path, NULL
    };
    int status = capture_argv_io("/system/bin/app_process", argv, output, capacity,
                                 timeout_ms, NULL, env, used, -1, 0, 0);
    free_platform_exec_env(&built);
    return status;
}

int sysexec_capture_argv_result(const char *path, const char *const argv[], char *output,
                               size_t capacity, size_t *used, unsigned timeout_ms) {
    return capture_argv_io(path, argv, output, capacity, timeout_ms, NULL, clean_env, used, -1, 1, 1);
}

static int capture_argv_io(const char *path, const char *const argv[], char *output,
                           size_t capacity, unsigned timeout_ms, int *timed_out,
                           char *const env[], size_t *output_size, int stdin_fd, int merge_stderr,
                           int drain_overflow) {
    if (output_size) *output_size = 0;
    if (timed_out) *timed_out = 0;
    if (!path || path[0] != '/' || !argv || !argv[0] || !output || capacity == 0 ||
        timeout_ms == 0) return -1;
    output[0] = '\0';
    int pipefd[2];
    if (pipe(pipefd) != 0) return -1;
    (void)fcntl(pipefd[0], F_SETFD, FD_CLOEXEC);
    (void)fcntl(pipefd[1], F_SETFD, FD_CLOEXEC);
    int null_fd = open("/dev/null", O_RDWR | O_CLOEXEC);
    if (null_fd < 0) { close(pipefd[0]); close(pipefd[1]); return -1; }
    struct platform_exec_env built;
    memset(&built, 0, sizeof built);
    if (env == clean_env) env = prepare_platform_exec_env(path, &built);
    pid_t parent = getpid();
    pid_t pid = fork_owned_child();
    if (pid == 0) {
        close(pipefd[0]);
        if (prctl(PR_SET_PDEATHSIG, SIGKILL) != 0 || getppid() != parent ||
            setpgid(0, 0) != 0) _exit(127);
        child_exec_env(path, argv, stdin_fd >= 0 ? stdin_fd : null_fd, pipefd[1],
                       merge_stderr ? pipefd[1] : null_fd, env);
    }
    free_platform_exec_env(&built);
    if (pid < 0) {
        close(null_fd); close(pipefd[0]); close(pipefd[1]);
        return -1;
    }
    (void)setpgid(pid, pid);
    close(null_fd);
    close(pipefd[1]);
    int flags = fcntl(pipefd[0], F_GETFL, 0);
    if (flags < 0 || fcntl(pipefd[0], F_SETFL, flags | O_NONBLOCK) != 0) {
        (void)terminate_child_bounded(pid, NULL); close(pipefd[0]); return -1;
    }
    unsigned long long start;
    if (monotonic_millis(&start) != 0 || start > (~0ULL) - timeout_ms) {
        (void)terminate_child_bounded(pid, NULL); close(pipefd[0]); return -1;
    }
    unsigned long long deadline = start + timeout_ms;
    size_t used = 0;
    int status = 0, reaped = 0, eof = 0, failed = 0, overflow = 0;
    while (!reaped || !eof) {
        while (!eof) {
            if (used == capacity - 1) {
                char extra[4096];
                ssize_t more = read(pipefd[0], extra, drain_overflow ? sizeof extra : 1);
                if (more > 0) {
                    overflow = 1;
                    if (!drain_overflow) failed = 1;
                }
                else if (more == 0) eof = 1;
                else if (errno != EAGAIN && errno != EWOULDBLOCK && errno != EINTR) failed = 1;
                break;
            }
            ssize_t count = read(pipefd[0], output + used, capacity - 1 - used);
            if (count > 0) {
                used += (size_t)count;
                continue;
            }
            if (count == 0) eof = 1;
            else if (errno != EAGAIN && errno != EWOULDBLOCK && errno != EINTR) failed = 1;
            break;
        }
        /* Keep the group leader unreaped until pipe EOF so its PID remains pinned in our child
         * table and cannot be reused before timeout/error cancellation signals -pid. */
        if (eof && !reaped) {
            pid_t waited = wait_owned_child(pid, &status, WNOHANG);
            if (waited == pid) reaped = 1;
            else if (waited < 0 && errno != EINTR) {
                if (errno == ECHILD) reaped = 1;
                failed = 1;
            }
        }
        if (failed) break;
        if (reaped && eof) break;
        unsigned long long now;
        if (monotonic_millis(&now) != 0) { failed = 1; break; }
        if (now >= deadline) {
            if (!reaped) (void)terminate_child_bounded(pid, NULL);
            close(pipefd[0]);
            output[used] = '\0';
            if (timed_out) *timed_out = 1;
            return -2;
        }
        unsigned long long remaining = deadline - now;
        int wait_ms = (int)(remaining < 20ULL ? remaining : 20ULL);
        struct pollfd event = { .fd = pipefd[0], .events = POLLIN | POLLHUP };
        // After pipe EOF only the owning child's status matters. Returning to the outer loop
        // on EINTR recomputes the remaining time instead of starting a fresh wait.
        int polled = poll(&event, eof ? 0 : 1, wait_ms);
        if (polled < 0 && errno != EINTR) { failed = 1; break; }
    }
    if (failed) {
        if (!reaped) (void)terminate_child_bounded(pid, NULL);
        close(pipefd[0]);
        output[used] = '\0';
        return -1;
    }
    close(pipefd[0]);
    output[used] = '\0';
    if (overflow) output[0] = '\0';
    else if (output_size) *output_size = used;
    return status;
}

int sysexec_capture_argv_timeout(const char *path, const char *const argv[], char *output,
                                 size_t capacity, unsigned timeout_ms, int *timed_out) {
    return capture_argv_timeout_env(path, argv, output, capacity, timeout_ms, timed_out, clean_env, NULL);
}

int sysexec_capture_zigbee_role(char *output, size_t capacity, size_t *used) {
    // No generic environment input: only this fixed vendor client receives its fixed library root.
    static char *const role_env[] = {
        "PATH=/system/bin:/vendor/bin", "ANDROID_ROOT=/system", "ANDROID_DATA=/data",
        "LANG=C", "LC_ALL=C", "LD_LIBRARY_PATH=/vendor/bin/siliconlabs_host", NULL
    };
    const char *const argv[] = { "/vendor/bin/siliconlabs_host/mosquitto_sub", "-h", "127.0.0.1",
        "-p", "1883", "-i", "hapaneld_zr", "-t", "zigbee/system/network-role/information",
        "-C", "1", "-W", "3", NULL };
    return capture_argv_timeout_env(argv[0], argv, output, capacity, 3500u, NULL, role_env, used);
}

int sysexec_capture_gfxinfo(const char *package, char *output, size_t capacity, size_t *used) {
    if (used) *used = 0;
    if (!package || !*package || !used) return -1;
    // Package comes only from the authenticated SELF handler's fixed identity table.
    const char *const argv[] = { "/system/bin/dumpsys", "gfxinfo", package, NULL };
    return capture_argv_timeout_env(argv[0], argv, output, capacity, 2000u, NULL, clean_env, used);
}

int sysexec_capture_wifi_status(char *output, size_t capacity, size_t *used) {
    if (!used) return -1;
    *used = 0;
    unsigned long long start, now;
    if (monotonic_millis(&start) != 0) return -1;
    const char *const primary[] = { "/system/bin/cmd", "wifi", "status", NULL };
    int status = capture_argv_timeout_env(primary[0], primary, output, capacity, 2000u,
                                          NULL, clean_env, used);
    if (status >= 0 && memchr(output, 0, *used)) return -1;
    if (status <= 0 || !WIFEXITED(status) || WEXITSTATUS(status) == 0) return status;
    if (monotonic_millis(&now) != 0 || now < start || now - start >= 2000u) return -2;
    const char *const fallback[] = { "/system/bin/dumpsys", "wifi", NULL };
    return capture_argv_timeout_env(fallback[0], fallback, output, capacity,
                                    2000u - (unsigned)(now - start), NULL, clean_env, used);
}

void sysexec_capture_adb_properties(struct adb_property_capture *capture) {
    if (!capture) return;
    memset(capture, 0, sizeof *capture);
    for (size_t i = 0; i < ADB_PROPERTY_COUNT; i++) capture->status[i] = -1;
    static const char *const names[ADB_PROPERTY_COUNT] = {
        "service.adb.listen_addrs", "service.adb.tcp.port", "persist.adb.tcp.port",
        "service.adb.tls.port", "persist.adb.tls_server.enable"
    };
    unsigned long long start, now;
    if (monotonic_millis(&start) != 0) return;
    for (size_t i = 0; i < ADB_PROPERTY_COUNT; i++) {
        if (monotonic_millis(&now) != 0 || now < start || now - start >= 2000u) break;
        const char *const argv[] = { "/system/bin/getprop", names[i], NULL };
        capture->status[i] = capture_argv_timeout_env(argv[0], argv, capture->output[i],
            sizeof capture->output[i], 2000u - (unsigned)(now - start), NULL, clean_env,
            &capture->used[i]);
        if (capture->status[i] == -2) break;
    }
}

#ifndef HAPANELD_STREAM_TIMEOUT_MS
#define HAPANELD_STREAM_TIMEOUT_MS 15000U
#endif

static int write_stream_chunk(int output_fd, const char *buf, size_t n,
                              int is_socket, int watch_output,
                              unsigned long long deadline, int *timed_out) {
    size_t offset = 0;
    while (offset < n) {
        if (watch_output) {
            unsigned long long now;
            if (monotonic_millis(&now) != 0) return -1;
            if (now >= deadline) {
                *timed_out = 1;
                return -1;
            }
            unsigned long long remaining = deadline - now;
            int wait_ms = remaining > (unsigned long long)INT_MAX ? INT_MAX : (int)remaining;
            struct pollfd pfd = { .fd = output_fd, .events = POLLOUT };
            int pr = poll(&pfd, 1, wait_ms);
            if (pr < 0) {
                if (errno == EINTR) continue;
                return -1;
            }
            if (pr == 0) {
                *timed_out = 1;
                return -1;
            }
            if (pfd.revents & (POLLERR | POLLHUP | POLLNVAL)) return -1;
            if (!(pfd.revents & POLLOUT)) continue;
        }
        size_t step = n - offset;
        ssize_t written = is_socket
            ? send(output_fd, buf + offset, step, MSG_DONTWAIT | MSG_NOSIGNAL)
            : write(output_fd, buf + offset, step);
        if (written < 0) {
            if (errno == EINTR) continue;
            if (watch_output && (errno == EAGAIN || errno == EWOULDBLOCK)) continue;
            return -1;
        }
        if (written == 0) return -1;
        offset += (size_t)written;
    }
    return 0;
}

int sysexec_stream_argv_timeout(const char *path, const char *const argv[], int output_fd,
                                unsigned timeout_ms) {
    if (!path || path[0] != '/' || !argv || !argv[0] || output_fd < 0 || timeout_ms == 0)
        return -1;
    int pipefd[2];
    if (pipe(pipefd) != 0) return -1;
    (void)fcntl(pipefd[0], F_SETFD, FD_CLOEXEC);
    (void)fcntl(pipefd[1], F_SETFD, FD_CLOEXEC);
    int null_fd = open("/dev/null", O_RDWR | O_CLOEXEC);
    if (null_fd < 0) { close(pipefd[0]); close(pipefd[1]); return -1; }
    struct platform_exec_env built;
    char *const *env = prepare_platform_exec_env(path, &built);
    pid_t parent = getpid();
    pid_t pid = fork_owned_child();
    if (pid == 0) {
        close(pipefd[0]);
        if (prctl(PR_SET_PDEATHSIG, SIGKILL) != 0 || getppid() != parent ||
            setpgid(0, 0) != 0) _exit(127);
        child_exec_env(path, argv, null_fd, pipefd[1], null_fd, env);
    }
    free_platform_exec_env(&built);
    if (pid < 0) { close(null_fd); close(pipefd[0]); close(pipefd[1]); return -1; }
    (void)setpgid(pid, pid);
    close(null_fd);
    close(pipefd[1]);
    int flags = fcntl(pipefd[0], F_GETFL, 0);
    if (flags < 0 || fcntl(pipefd[0], F_SETFL, flags | O_NONBLOCK) != 0) {
        (void)terminate_child_bounded(pid, NULL); close(pipefd[0]); return -1;
    }
    unsigned long long start;
    if (monotonic_millis(&start) != 0 || start > (~0ULL) - timeout_ms) {
        (void)terminate_child_bounded(pid, NULL); close(pipefd[0]); return -1;
    }
    unsigned long long deadline = start + timeout_ms;
    struct stat out_st;
    int have_stat = fstat(output_fd, &out_st) == 0;
    int is_socket = have_stat && S_ISSOCK(out_st.st_mode);
    int watch_output = have_stat && (is_socket || S_ISFIFO(out_st.st_mode));
    int restore_out_flags = -1;
    if (watch_output && !is_socket) {
        int out_flags = fcntl(output_fd, F_GETFL, 0);
        if (out_flags < 0) {
            (void)terminate_child_bounded(pid, NULL); close(pipefd[0]); return -1;
        }
        if (!(out_flags & O_NONBLOCK)) {
            if (fcntl(output_fd, F_SETFL, out_flags | O_NONBLOCK) != 0) {
                (void)terminate_child_bounded(pid, NULL); close(pipefd[0]); return -1;
            }
            restore_out_flags = out_flags;
        }
    }
    int status = 0, reaped = 0, eof = 0, failed = 0, timed_out = 0;
    char buf[8192];
    while (!reaped || !eof) {
        if (watch_output) {
            struct pollfd peer = { .fd = output_fd, .events = 0 };
            int peer_rc = poll(&peer, 1, 0);
            if ((peer_rc < 0 && errno != EINTR) ||
                (peer_rc > 0 && (peer.revents & (POLLHUP | POLLERR)))) {
                failed = 1;
                break;
            }
        }
        while (!eof) {
            ssize_t n = read(pipefd[0], buf, sizeof buf);
            if (n > 0) {
                if (write_stream_chunk(output_fd, buf, (size_t)n, is_socket, watch_output,
                        deadline, &timed_out) != 0) {
                    if (!timed_out) failed = 1;
                    break;
                }
                unsigned long long chunk_now;
                if (monotonic_millis(&chunk_now) != 0) { failed = 1; break; }
                if (chunk_now >= deadline) { timed_out = 1; break; }
                continue;
            }
            if (n == 0) eof = 1;
            else if (errno == EINTR) continue;
            else if (errno != EAGAIN && errno != EWOULDBLOCK) failed = 1;
            break;
        }
        /* Keep the group leader unreaped until the stream reaches EOF so its PID remains
         * pinned in our child table and cannot be reused before cancellation signals -pid. */
        if (eof && !reaped) {
            pid_t waited = wait_owned_child(pid, &status, WNOHANG);
            if (waited == pid) reaped = 1;
            else if (waited < 0 && errno != EINTR) {
                if (errno == ECHILD) reaped = 1;
                failed = 1;
            }
        }
        if (failed || timed_out) break;
        if (reaped && eof) break;
        unsigned long long now;
        if (monotonic_millis(&now) != 0) { failed = 1; break; }
        if (now >= deadline) { timed_out = 1; break; }
        unsigned long long remaining = deadline - now;
        int wait_ms = (int)(remaining < 20ULL ? remaining : 20ULL);
        struct pollfd fds[2];
        nfds_t nfds = 0;
        int out_idx = -1;
        if (!eof) {
            fds[nfds].fd = pipefd[0];
            fds[nfds].events = POLLIN | POLLHUP;
            fds[nfds].revents = 0;
            nfds++;
        }
        if (watch_output) {
            out_idx = (int)nfds;
            fds[nfds].fd = output_fd;
            fds[nfds].events = 0;
            fds[nfds].revents = 0;
            nfds++;
        }
        int polled = poll(fds, nfds, wait_ms);
        if (polled < 0 && errno != EINTR) { failed = 1; break; }
        if (polled > 0 && out_idx >= 0 && (fds[out_idx].revents & (POLLHUP | POLLERR))) {
            failed = 1;
            break;
        }
    }
    if (restore_out_flags >= 0) (void)fcntl(output_fd, F_SETFL, restore_out_flags);
    if (failed || timed_out) {
        if (!reaped) (void)terminate_child_bounded(pid, NULL);
        close(pipefd[0]);
        return timed_out ? -2 : -1;
    }
    close(pipefd[0]);
    return status;
}

int sysexec_stream_argv(const char *path, const char *const argv[], int output_fd) {
    return sysexec_stream_argv_timeout(path, argv, output_fd, HAPANELD_STREAM_TIMEOUT_MS);
}

int sysexec_spawn(void *(*fn)(void *), void *arg) {
    if (in_lifecycle_owner()) { errno = EAGAIN; return -1; }
    pthread_t t;
    if (pthread_create(&t, NULL, fn, arg) != 0) return -1;
    pthread_detach(t);
    return 0;
}

void sysexec_sleep_ms(unsigned ms) {
    struct timespec remaining = {
        .tv_sec = (time_t)(ms / 1000u),
        .tv_nsec = (long)(ms % 1000u) * 1000000L,
    };
    // A signal must not shorten a bounded wait: nanosleep reports the unslept remainder, so resume
    // from it rather than returning early with the interval only partly elapsed.
    while (nanosleep(&remaining, &remaining) != 0 && errno == EINTR) continue;
}
