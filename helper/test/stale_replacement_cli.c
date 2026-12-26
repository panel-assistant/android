#define _GNU_SOURCE
#include <inttypes.h>
#include <poll.h>

/* Keep the real command-line admission and the real existing startup reconciler. The fixture
 * substitutes only the shared test paths; it never calls the new reconciliation API directly,
 * so the same file compiles against the old helper and fails on observable missing behavior. */
#ifndef SOCK_NAME
#define SOCK_NAME "hapaneld-stale-replacement-cli-test"
#endif
#define main helper_main
#include "../src/main.c"
#undef main
#include "guard_boundary_harness.h"

static const char old_bytes[] = "prior-boot-old-helper";
static const char new_bytes[] = "prior-boot-new-helper";

static void reset_case(void) {
    guard_test_drop_runtime();
    (void)unlink(CUSTODY "/replacement.v1");
    (void)unlink(CUSTODY "/.replacement.v1.tmp");
    setup();
    guard_test_drop_runtime();
}

static void retained_replacement(const char *phase) {
    reset_case();
    write_file_mode(HELPER_LIVE, old_bytes, sizeof old_bytes - 1, 0700);
    write_file_mode(HELPER_STAGE, new_bytes, sizeof new_bytes - 1, 0700);
    struct stat old_st, new_st;
    if (lstat(HELPER_LIVE, &old_st) != 0 || lstat(HELPER_STAGE, &new_st) != 0) abort();
    char old_sha[65], new_sha[65], checksum[65], body[2048], record[2200];
    hash_bytes(old_bytes, sizeof old_bytes - 1, old_sha);
    hash_bytes(new_bytes, sizeof new_bytes - 1, new_sha);
    int length = snprintf(body, sizeof body,
        "R1 %s %s APP %s %u %zu %s %" PRIu64 " %" PRIu64
        " %zu %s %" PRIu64 " %" PRIu64 " %s\n",
        boot_nonce, REPLACEMENT_NONCE, phase, !strcmp(phase, "REQUESTED") ? 1U : 2U,
        sizeof old_bytes - 1, old_sha, (uint64_t)old_st.st_dev, (uint64_t)old_st.st_ino,
        sizeof new_bytes - 1, new_sha, (uint64_t)new_st.st_dev, (uint64_t)new_st.st_ino,
        REPLACEMENT_BUILD);
    if (length <= 0 || (size_t)length >= sizeof body) abort();
    hash_bytes(body, (size_t)length, checksum);
    length = snprintf(record, sizeof record, "%sSHA256 %s\n", body, checksum);
    if (length <= 0 || (size_t)length >= sizeof record) abort();
    write_file_mode(CUSTODY "/replacement.v1", record, (size_t)length, 0600);
    static const char next_boot[] = "123e4567-e89b-12d3-a456-426614174001";
    write_file_mode(BOOT_FILE, next_boot, sizeof next_boot - 1, 0600);
}

/* Bound even an old binary that interprets the unknown flag as a daemon launch. Each invocation
 * owns a fresh process group; cleanup never selects a host process by name or scans /proc. */
static int invoke(int extra_argument, int unprivileged, char output[128]) {
    fflush(NULL);
    int channel[2];
    if (pipe2(channel, O_CLOEXEC | O_NONBLOCK) != 0) abort();
    pid_t child = fork();
    if (child == 0) {
        (void)setpgid(0, 0);
        close(channel[0]);
        if (dup2(channel[1], STDOUT_FILENO) < 0) _exit(98);
        close(channel[1]);
        if (unprivileged && (setresgid(65534, 65534, 65534) != 0 ||
                            setresuid(65534, 65534, 65534) != 0)) _exit(97);
        char *command[] = { (char *)"hapaneld-helper",
            (char *)"--reconcile-stale-replacement", (char *)"extra", NULL };
        int result = helper_main(extra_argument ? 3 : 2, command);
        fflush(NULL);
        _exit(result);
    }
    if (child < 0) abort();
    close(channel[1]);
    (void)setpgid(child, child);
    long long deadline = monotonic_millis() + 2000;
    size_t used = 0;
    int status = 0, reaped = 0;
    while (monotonic_millis() < deadline) {
        ssize_t count = read(channel[0], output + used, 127 - used);
        if (count > 0) used += (size_t)count;
        if (!reaped) reaped = waitpid(child, &status, WNOHANG) == child;
        if (reaped && count == 0) break;
        if (used == 127) break;
        struct pollfd descriptor = { .fd = channel[0], .events = POLLIN };
        (void)poll(&descriptor, 1, 10);
    }
    output[used] = '\0';
    (void)kill(-child, SIGKILL);
    if (!reaped) {
        while (waitpid(child, &status, 0) < 0 && errno == EINTR) { }
        close(channel[0]);
        return -1;
    }
    close(channel[0]);
    return WIFEXITED(status) ? WEXITSTATUS(status) : -1;
}

static void test_prior_boot(const char *phase) {
    retained_replacement(phase);
    char nonce[65], reply[128];
    CHECK(guard_maintenance_replacement_startup_reconcile_app(nonce) < 0 &&
          access(CUSTODY "/replacement.v1", F_OK) == 0,
        "existing startup holds prior-boot replacement before explicit recovery (%s)\n", phase);
    guard_test_drop_runtime();
    int result = invoke(0, 0, reply);
    CHECK(result == 0 && !strcmp(reply, "STALE_REPLACEMENT RECONCILED\n"),
        "fixed CLI reconciles prior-boot pre-swap replacement before startup (%s, rc=%d, reply=%s)\n",
        phase, result, reply);
    CHECK(file_equals(HELPER_LIVE, old_bytes, sizeof old_bytes - 1) &&
          file_equals(HELPER_STAGE, new_bytes, sizeof new_bytes - 1) &&
          access(HELPER_PREVIOUS, F_OK) != 0,
        "explicit stale recovery preserves both recorded helper binaries (%s)\n", phase);
    CHECK(access(CUSTODY "/replacement.v1", F_OK) != 0 &&
          guard_maintenance_replacement_startup_reconcile_app(nonce) == 0 && nonce[0] == '\0',
        "production startup accepts exact old helper after explicit stale recovery (%s)\n", phase);
    guard_test_drop_runtime();
}

static void test_same_boot(const char *phase) {
    retained_replacement(phase);
    static const char same_boot[] = "123e4567-e89b-12d3-a456-426614174000";
    write_file_mode(BOOT_FILE, same_boot, sizeof same_boot - 1, 0600);
    char reply[128];
    int result = invoke(0, 0, reply);
    CHECK(result == 0 && !strcmp(reply, "STALE_REPLACEMENT RECONCILED\n") &&
          access(CUSTODY "/replacement.v1", F_OK) != 0 &&
          file_equals(HELPER_LIVE, old_bytes, sizeof old_bytes - 1) &&
          file_equals(HELPER_STAGE, new_bytes, sizeof new_bytes - 1),
        "app recovery CLI reconciles exact same-boot orphan phase=%s rc=%d reply=%s\n",
        phase, result, reply);
}

static void copy_self_with_suffix(const char *target) {
    int input = open("/proc/self/exe", O_RDONLY | O_CLOEXEC);
    int output = open(target, O_WRONLY | O_CREAT | O_TRUNC | O_NOFOLLOW | O_CLOEXEC, 0700);
    if (input < 0 || output < 0) abort();
    unsigned char buffer[65536];
    ssize_t n;
    while ((n = read(input, buffer, sizeof buffer)) > 0) {
        size_t done = 0;
        while (done < (size_t)n) {
            ssize_t w = write(output, buffer + done, (size_t)n - done);
            if (w <= 0) abort();
            done += (size_t)w;
        }
    }
    if (n < 0 || write(output, "\0", 1) != 1 || fchmod(output, 0700) != 0 ||
        close(output) != 0 || close(input) != 0) abort();
}

static int read_socket_line(int fd, char *out, size_t cap) {
    size_t used = 0;
    while (used + 1 < cap) {
        char c;
        ssize_t n = read(fd, &c, 1);
        if (n < 0 && errno == EINTR) continue;
        if (n <= 0) return -1;
        if (c == '\n') { out[used] = '\0'; return 0; }
        out[used++] = c;
    }
    return -1;
}

static void write_socket_str(int fd, const char *s) {
    size_t len = strlen(s), done = 0;
    while (done < len) {
        ssize_t n = send(fd, s + done, len - done, MSG_NOSIGNAL);
        if (n < 0 && errno == EINTR) continue;
        if (n <= 0) break;
        done += (size_t)n;
    }
}

#define FAKE_READY HAPANELD_TEST_TMP "/.fake-incumbent-ready"
#define FAKE_RETIRED HAPANELD_TEST_TMP "/.fake-incumbent-retired"
#define FAKE_OLD_BUILD "eeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeee"
#define FAKE_TICKET "ffffffffffffffffffffffffffffffffffffffffffffffffffffffffffffffff"

static int run_fake_incumbent(const char *mode) {
    signal(SIGPIPE, SIG_IGN);
    int owner_fd = open(CUSTODY "/.owner.lock", O_RDWR | O_CREAT | O_NOFOLLOW | O_CLOEXEC, 0600);
    if (owner_fd < 0 || flock(owner_fd, LOCK_EX) != 0) return 90;
    struct stat live_st;
    char live_sha[65];
    int live_fd = open(HELPER_LIVE, O_RDONLY | O_NOFOLLOW | O_CLOEXEC);
    if (live_fd < 0 || fstat(live_fd, &live_st) != 0 ||
        hapaneld_sha256_fd(live_fd, (uint64_t)live_st.st_size, live_sha) != 0) return 91;
    close(live_fd);
    int listener = socket(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC, 0);
    struct sockaddr_un addr = { .sun_family = AF_UNIX };
    memcpy(addr.sun_path + 1, SOCK_NAME, sizeof SOCK_NAME - 1);
    socklen_t alen = (socklen_t)(offsetof(struct sockaddr_un, sun_path) + sizeof SOCK_NAME);
    if (listener < 0 || bind(listener, (struct sockaddr *)&addr, alen) != 0 ||
        listen(listener, 16) != 0) return 92;
    write_file_mode(FAKE_READY, "ready\n", 6, 0600);
    int settled = 0;
    char ticket_nonce[65] = "";
    for (;;) {
        int cfd = accept(listener, NULL, NULL);
        if (cfd < 0) { if (errno == EINTR) continue; break; }
        struct timeval tv = { .tv_sec = 2 };
        (void)setsockopt(cfd, SOL_SOCKET, SO_RCVTIMEO, &tv, sizeof tv);
        char line[320];
        while (read_socket_line(cfd, line, sizeof line) == 0) {
            char reply[320];
            if (settled) {
                if (strcmp(line, "VERSION") == 0) {
                    write_socket_str(cfd, "HELPER version=1.26.0 proto=1.26\n");
                } else if (strcmp(line, "BUILDID") == 0) {
                    snprintf(reply, sizeof reply, "BUILDID %s\n", helper_build_id());
                    write_socket_str(cfd, reply);
                } else if (strcmp(line, "STATUS") == 0) {
                    snprintf(reply, sizeof reply, "READY 1 %s 0 0 0\n", helper_build_id());
                    write_socket_str(cfd, reply);
                } else {
                    write_socket_str(cfd, "ERR\n");
                }
                continue;
            }
            if (strcmp(line, "GUARDSELF") == 0) {
                snprintf(reply, sizeof reply, "OK GUARDSELF 1 %" PRIu64 " %s %s\n",
                    (uint64_t)live_st.st_size, live_sha, FAKE_OLD_BUILD);
                write_socket_str(cfd, reply);
            } else if (strcmp(line, "GUARDSTATUS") == 0) {
                if (strcmp(mode, "armed") == 0) {
                    snprintf(reply, sizeof reply,
                        "OK GUARDSTATUS 1 STAGING %s %s NONE NONE 0 0 0 NONE NONE 0 0\n",
                        REPLACEMENT_NONCE, boot_nonce);
                } else {
                    snprintf(reply, sizeof reply,
                        "OK GUARDSTATUS 0 EMPTY NONE NONE NONE NONE 0 0 0 NONE NONE 0 0\n");
                }
                write_socket_str(cfd, reply);
            } else if (strcmp(line, "GUARDRETIRE APP_CAPS") == 0) {
                write_socket_str(cfd, "OK GUARDRETIRE 3 APP_PRESERVE\n");
            } else if (strncmp(line, "GUARDRETIRE APP_TICKET ", 23) == 0) {
                char nonce[65], inc[65];
                if (sscanf(line + 23, "%64s %64s", nonce, inc) == 2 &&
                    strcmp(inc, FAKE_OLD_BUILD) == 0) {
                    snprintf(ticket_nonce, sizeof ticket_nonce, "%s", nonce);
                    snprintf(reply, sizeof reply, "OK GUARDRETIRE 3 TICKET %s %s\n",
                        nonce, FAKE_TICKET);
                    write_socket_str(cfd, reply);
                } else {
                    write_socket_str(cfd, "ERR STALE replacement\n");
                }
            } else if (strncmp(line, "GUARDRETIRE APP_PRESERVE ", 25) == 0) {
                char nonce[65], sha[65], build[65], permit[65];
                if (sscanf(line + 25, "%64s %64s %64s %64s", nonce, sha, build, permit) == 4 &&
                    strcmp(nonce, ticket_nonce) == 0 &&
                    strcmp(permit, FAKE_TICKET) == 0 &&
                    strcmp(build, helper_build_id()) == 0) {
                    write_file_mode(FAKE_RETIRED, "retired\n", 8, 0600);
                    settled = 1;
                    write_socket_str(cfd, "OK GUARDRETIRE 1 REQUESTED\n");
                    break;
                }
                write_socket_str(cfd, "ERR HOLD replacement\n");
            } else {
                write_socket_str(cfd, "ERR\n");
            }
        }
        close(cfd);
    }
    return 0;
}

static pid_t start_fake_incumbent(const char *mode) {
    (void)unlink(FAKE_READY);
    (void)unlink(FAKE_RETIRED);
    (void)unlink(HELPER_STAGE);
    copy_self_with_suffix(HELPER_LIVE);
    fflush(NULL);
    pid_t child = fork();
    if (child == 0) {
        char *argv[] = { (char *)HELPER_LIVE, (char *)"--fake-incumbent", (char *)mode, NULL };
        execv(HELPER_LIVE, argv);
        _exit(99);
    }
    if (child < 0) abort();
    long long deadline = monotonic_millis() + 3000;
    while (access(FAKE_READY, F_OK) != 0) {
        if (monotonic_millis() >= deadline) abort();
        usleep(10000);
    }
    return child;
}

static void stop_fake_incumbent(pid_t child) {
    if (child > 1) {
        (void)kill(child, SIGKILL);
        while (waitpid(child, NULL, 0) < 0 && errno == EINTR) { }
    }
    (void)unlink(FAKE_READY);
    (void)unlink(FAKE_RETIRED);
    (void)unlink(HELPER_STAGE);
    (void)unlink(HELPER_LIVE);
}

static void test_stale_mount_namespace_incumbent(void) {
    const char *ns_init = HAPANELD_TEST_TMP "/ns-init";
    const char *ns_peer = HAPANELD_TEST_TMP "/ns-peer";
    const char *app_live = HAPANELD_TEST_TMP "/app-live";
    const char *app_stale = HAPANELD_TEST_TMP "/app-stale";
    const char *app_missing = HAPANELD_TEST_TMP "/app-missing";
    write_file_mode(ns_init, "init\n", 5, 0600);
    write_file_mode(ns_peer, "peer\n", 5, 0600);
    (void)mkdir(app_live, 0700);
    (void)mkdir(app_stale, 0700);
    if (chown(app_live, 10220, 10220) != 0 || chown(app_stale, 10219, 10219) != 0) abort();
    (void)rmdir(app_missing);

    char reply[128];
    reset_case();
    pid_t inc = start_fake_incumbent("preserve");

    /* 0. Root-owned app dir must never trigger stale-mount handoff (HOLD). */
    const char *app_root = HAPANELD_TEST_TMP "/app-root";
    (void)mkdir(app_root, 0700);
    setenv("HAPANELD_TEST_SELF_MNT_NS", ns_init, 1);
    setenv("HAPANELD_TEST_PEER_MNT_NS", ns_peer, 1);
    setenv("HAPANELD_TEST_APP_DATA", app_root, 1);
    setenv("HAPANELD_TEST_PEER_APP_DATA", app_stale, 1);
    int result = invoke(0, 0, reply);
    CHECK(result != 0 && !strcmp(reply, "STALE_REPLACEMENT HOLD\n") &&
          access(FAKE_RETIRED, F_OK) != 0,
        "root-owned app data dir never triggers stale-mount handoff (rc=%d reply=%s)\n", result, reply);
    (void)rmdir(app_root);

    /* 1. Same mount namespace: healthy incumbent must stay untouched (HOLD). */
    setenv("HAPANELD_TEST_SELF_MNT_NS", ns_init, 1);
    setenv("HAPANELD_TEST_PEER_MNT_NS", ns_init, 1);
    setenv("HAPANELD_TEST_APP_DATA", app_live, 1);
    setenv("HAPANELD_TEST_PEER_APP_DATA", app_stale, 1);
    result = invoke(0, 0, reply);
    CHECK(result != 0 && !strcmp(reply, "STALE_REPLACEMENT HOLD\n") &&
          access(FAKE_RETIRED, F_OK) != 0,
        "live incumbent in the same mount namespace stays held (rc=%d reply=%s)\n", result, reply);

    /* 2. Different mount namespace, same app data dir: not stale, must stay untouched (HOLD). */
    setenv("HAPANELD_TEST_PEER_MNT_NS", ns_peer, 1);
    setenv("HAPANELD_TEST_PEER_APP_DATA", app_live, 1);
    result = invoke(0, 0, reply);
    CHECK(result != 0 && !strcmp(reply, "STALE_REPLACEMENT HOLD\n") &&
          access(FAKE_RETIRED, F_OK) != 0,
        "live incumbent seeing the same app data dir stays held (rc=%d reply=%s)\n", result, reply);

    /* 3. Different mount namespace, missing live app dir: app not installed, must stay held. */
    setenv("HAPANELD_TEST_APP_DATA", app_missing, 1);
    setenv("HAPANELD_TEST_PEER_APP_DATA", app_stale, 1);
    result = invoke(0, 0, reply);
    CHECK(result != 0 && !strcmp(reply, "STALE_REPLACEMENT HOLD\n") &&
          access(FAKE_RETIRED, F_OK) != 0,
        "absent live app data dir never triggers stale-mount upgrade (rc=%d reply=%s)\n", result, reply);

    /* 4. Different mount namespace, stale app data dir (reinstalled app): upgrades cleanly. */
    setenv("HAPANELD_TEST_APP_DATA", app_live, 1);
    setenv("HAPANELD_TEST_PEER_APP_DATA", app_stale, 1);
    result = invoke(0, 0, reply);
    CHECK(result == 0 && !strcmp(reply, "STALE_REPLACEMENT RECONCILED\n") &&
          access(FAKE_RETIRED, F_OK) == 0 && access(HELPER_STAGE, F_OK) == 0,
        "reinstalled app upgrades incumbent trapped in stale mount namespace (rc=%d reply=%s)\n",
        result, reply);
    stop_fake_incumbent(inc);

    /* 5. Different mount namespace, peer cannot see app dir (ENOENT): upgrades cleanly. */
    reset_case();
    inc = start_fake_incumbent("preserve");
    setenv("HAPANELD_TEST_SELF_MNT_NS", ns_init, 1);
    setenv("HAPANELD_TEST_PEER_MNT_NS", ns_peer, 1);
    setenv("HAPANELD_TEST_APP_DATA", app_live, 1);
    setenv("HAPANELD_TEST_PEER_APP_DATA", app_missing, 1);
    result = invoke(0, 0, reply);
    CHECK(result == 0 && !strcmp(reply, "STALE_REPLACEMENT RECONCILED\n") &&
          access(FAKE_RETIRED, F_OK) == 0,
        "incumbent missing app dir in stale mount namespace upgrades cleanly (rc=%d reply=%s)\n",
        result, reply);
    stop_fake_incumbent(inc);

    /* 6. Active Guard maintenance plan in trapped incumbent must still be refused (HOLD). */
    reset_case();
    inc = start_fake_incumbent("armed");
    setenv("HAPANELD_TEST_PEER_APP_DATA", app_stale, 1);
    result = invoke(0, 0, reply);
    CHECK(result != 0 && !strcmp(reply, "STALE_REPLACEMENT HOLD\n") &&
          access(FAKE_RETIRED, F_OK) != 0,
        "active Guard plan blocks stale-mount-namespace handoff (rc=%d reply=%s)\n", result, reply);
    stop_fake_incumbent(inc);

    unsetenv("HAPANELD_TEST_SELF_MNT_NS");
    unsetenv("HAPANELD_TEST_PEER_MNT_NS");
    unsetenv("HAPANELD_TEST_APP_DATA");
    unsetenv("HAPANELD_TEST_PEER_APP_DATA");
    (void)unlink(ns_init);
    (void)unlink(ns_peer);
    (void)rmdir(app_live);
    (void)rmdir(app_stale);
}

int main(int argc, char **argv) {
    if (argc == 3 && strcmp(argv[1], "--fake-incumbent") == 0)
        return run_fake_incumbent(argv[2]);
    if (geteuid() != 0) {
        fprintf(stderr, "stale-replacement-cli requires root for explicit identity controls\n");
        return 2;
    }
    test_same_boot("REQUESTED");
    test_same_boot("GRANTED");
    test_prior_boot("REQUESTED");
    test_prior_boot("GRANTED");
    reset_case();
    char reply[128];
    int result = invoke(0, 0, reply);
    CHECK(result == 0 && !strcmp(reply, "STALE_REPLACEMENT NONE\n"),
        "fixed CLI reports only exact empty replacement custody as NONE\n");
    retained_replacement("GRANTED");
    result = invoke(1, 0, reply);
    CHECK(result != 0 && !strcmp(reply, "STALE_REPLACEMENT HOLD\n") &&
          access(CUSTODY "/replacement.v1", F_OK) == 0,
        "fixed CLI rejects every argument without changing replacement custody\n");
    result = invoke(0, 1, reply);
    CHECK(result != 0 && !strcmp(reply, "STALE_REPLACEMENT HOLD\n") &&
          access(CUSTODY "/replacement.v1", F_OK) == 0,
        "fixed CLI rejects nonroot identity without changing replacement custody\n");
    test_stale_mount_namespace_incumbent();
    reset_case();
    guard_test_drop_runtime();
    puts(failures ? "stale replacement CLI FAILED" : "stale replacement CLI PASS");
    return failures ? 1 : 0;
}
