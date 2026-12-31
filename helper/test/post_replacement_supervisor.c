#define _GNU_SOURCE
#include <dirent.h>
#include <inttypes.h>
#include <poll.h>
#include <sys/un.h>

/* Exercise the real --supervise-app-lease entry point in main.c with the real Guard replacement
 * and supervision state machine. Proves both post-adoption Guard tick progression and
 * clean worker respawn once Guard artifacts exist. */
#define SOCK_NAME "hapaneld-post-replacement-supervisor-test"
#define main helper_main
#include "../src/main.c"
#undef main
#include "guard_boundary_harness.h"

static const char OLD_HELPER[] = "post-replacement-old-helper";
static const char NEW_HELPER[] = "post-replacement-new-helper";
static const char A_PAYLOAD[] = "post-replacement-installed-a";
static const char B_PAYLOAD[] = "post-replacement-candidate-b";

static int connect_helper(int timeout_ms) {
    struct sockaddr_un addr;
    memset(&addr, 0, sizeof addr);
    addr.sun_family = AF_UNIX;
    size_t nlen = strlen(SOCK_NAME);
    memcpy(addr.sun_path + 1, SOCK_NAME, nlen);
    socklen_t alen = (socklen_t)(offsetof(struct sockaddr_un, sun_path) + 1 + nlen);
    long long deadline = monotonic_millis() + timeout_ms;
    while (monotonic_millis() < deadline) {
        int fd = socket(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC, 0);
        if (fd < 0) return -1;
        if (connect(fd, (struct sockaddr *)&addr, alen) == 0) return fd;
        close(fd);
        usleep(20000);
    }
    return -1;
}

static int read_reply_timeout(int fd, char *reply, size_t cap, int timeout_ms) {
    size_t used = 0;
    long long deadline = monotonic_millis() + timeout_ms;
    while (used + 1 < cap) {
        long long rem = deadline - monotonic_millis();
        if (rem <= 0) break;
        struct pollfd pfd = { .fd = fd, .events = POLLIN };
        int pr = poll(&pfd, 1, (int)(rem > 200 ? 200 : rem));
        if (pr < 0 && errno == EINTR) continue;
        if (pr == 0) continue;
        if (pr < 0) return -1;
        ssize_t n = read(fd, reply + used, 1);
        if (n < 0 && errno == EINTR) continue;
        if (n <= 0) break;
        if (reply[used++] == '\n') break;
    }
    reply[used] = '\0';
    return used > 0 && reply[used - 1] == '\n' ? 0 : -1;
}

static int send_cmd(const char *cmd, char *reply, size_t cap, int timeout_ms) {
    reply[0] = '\0';
    int fd = connect_helper(timeout_ms);
    if (fd < 0) return -1;
    char line[MAX_LINE + 2];
    int len = snprintf(line, sizeof line, "%s\n", cmd);
    int ok = len > 0 && (size_t)len < sizeof line &&
        write_all(fd, line, (size_t)len) == 0 &&
        read_reply_timeout(fd, reply, cap, timeout_ms) == 0;
    close(fd);
    return ok ? 0 : -1;
}

static int send_stream_cmd(const char *cmd, const void *body, size_t body_len,
                           char *reply, size_t cap, int timeout_ms) {
    reply[0] = '\0';
    int fd = connect_helper(timeout_ms);
    if (fd < 0) return -1;
    char line[MAX_LINE + 2], ready[128] = {0};
    int len = snprintf(line, sizeof line, "%s\n", cmd);
    int ok = len > 0 && (size_t)len < sizeof line &&
        write_all(fd, line, (size_t)len) == 0 &&
        read_reply_timeout(fd, ready, sizeof ready, timeout_ms) == 0 &&
        strcmp(ready, "READY\n") == 0 &&
        write_all(fd, body, body_len) == 0 &&
        shutdown(fd, SHUT_WR) == 0 &&
        read_reply_timeout(fd, reply, cap, timeout_ms) == 0;
    if (!ok && reply[0] == '\0' && ready[0] != '\0')
        snprintf(reply, cap, "ready=%s", ready);
    close(fd);
    return ok ? 0 : -1;
}

static int find_listener_socket_inode(char *target, size_t cap) {
    FILE *fp = fopen("/proc/net/unix", "r");
    if (!fp) return -1;
    char line[512];
    char wanted[256];
    snprintf(wanted, sizeof wanted, "@%s", SOCK_NAME);
    int found = 0;
    while (fgets(line, sizeof line, fp) != NULL) {
        unsigned long long num, refcount, protocol, flags, type, st, inode;
        char path[256] = {0};
        int fields = sscanf(line, "%llx: %llx %llx %llx %llx %llx %llu %255s",
            &num, &refcount, &protocol, &flags, &type, &st, &inode, path);
        /* Listening stream socket bound to @SOCK_NAME: flag 0x10000 (__SO_ACCEPTCON). */
        if (fields == 8 && strcmp(path, wanted) == 0 && (flags & 0x10000ULL) != 0 && inode > 0) {
            snprintf(target, cap, "socket:[%llu]", inode);
            found = 1;
            break;
        }
    }
    fclose(fp);
    return found ? 0 : -1;
}

static int pid_holds_fd_target(pid_t pid, const char *target) {
    char fd_dir_path[64];
    snprintf(fd_dir_path, sizeof fd_dir_path, "/proc/%ld/fd", (long)pid);
    DIR *dir = opendir(fd_dir_path);
    if (!dir) return 0;
    struct dirent *entry;
    int matched = 0;
    while ((entry = readdir(dir)) != NULL) {
        if (entry->d_name[0] < '0' || entry->d_name[0] > '9') continue;
        char link_path[128], link_target[128];
        snprintf(link_path, sizeof link_path, "/proc/%ld/fd/%s", (long)pid, entry->d_name);
        ssize_t n = readlink(link_path, link_target, sizeof link_target - 1);
        if (n > 0) {
            link_target[n] = '\0';
            if (strcmp(link_target, target) == 0) {
                matched = 1;
                break;
            }
        }
    }
    closedir(dir);
    return matched;
}

static pid_t find_socket_worker_pid(pid_t supervisor) {
    char socket_target[64];
    if (find_listener_socket_inode(socket_target, sizeof socket_target) != 0) return -1;
    DIR *proc = opendir("/proc");
    if (!proc) return -1;
    struct dirent *entry;
    pid_t found = -1;
    int matches = 0;
    while ((entry = readdir(proc)) != NULL) {
        if (entry->d_name[0] < '1' || entry->d_name[0] > '9') continue;
        char path[64], buf[512];
        snprintf(path, sizeof path, "/proc/%s/status", entry->d_name);
        int fd = open(path, O_RDONLY | O_CLOEXEC);
        if (fd < 0) continue;
        ssize_t n = read(fd, buf, sizeof buf - 1);
        close(fd);
        if (n <= 0) continue;
        buf[n] = '\0';
        const char *ppid_line = strstr(buf, "\nPPid:");
        if (!ppid_line || strtol(ppid_line + 6, NULL, 10) != (long)supervisor) continue;
        pid_t candidate = (pid_t)strtol(entry->d_name, NULL, 10);
        if (candidate > 1 && pid_holds_fd_target(candidate, socket_target)) {
            found = candidate;
            matches++;
        }
    }
    closedir(proc);
    return matches == 1 ? found : -1;
}

static int wait_for_pid_exit(pid_t pid, int timeout_ms) {
    long long deadline = monotonic_millis() + timeout_ms;
    while (monotonic_millis() < deadline) {
        if (kill(pid, 0) != 0 && errno == ESRCH) return 0;
        usleep(20000);
    }
    return (kill(pid, 0) != 0 && errno == ESRCH) ? 0 : -1;
}

static void prepare_swapped_state(void) {
    guard_test_drop_runtime();
    (void)unlink(CUSTODY "/replacement.v1");
    (void)unlink(CUSTODY "/.replacement.v1.tmp");
    (void)unlink(HELPER_PREVIOUS);
    setup();
    guard_test_drop_runtime();

    write_file_mode(HELPER_LIVE, NEW_HELPER, sizeof NEW_HELPER - 1, 0700);
    write_file_mode(HELPER_PREVIOUS, OLD_HELPER, sizeof OLD_HELPER - 1, 0700);
    struct stat live_st, prev_st;
    if (lstat(HELPER_LIVE, &live_st) != 0 || lstat(HELPER_PREVIOUS, &prev_st) != 0) abort();

    char old_sha[65], new_sha[65], checksum[65], body[2048], record[2200];
    hash_bytes(OLD_HELPER, sizeof OLD_HELPER - 1, old_sha);
    hash_bytes(NEW_HELPER, sizeof NEW_HELPER - 1, new_sha);
    int length = snprintf(body, sizeof body,
        "R1 %s %s APP SWAPPED 4 %zu %s %" PRIu64 " %" PRIu64
        " %zu %s %" PRIu64 " %" PRIu64 " %s\n",
        boot_nonce, REPLACEMENT_NONCE,
        sizeof OLD_HELPER - 1, old_sha, (uint64_t)prev_st.st_dev, (uint64_t)prev_st.st_ino,
        sizeof NEW_HELPER - 1, new_sha, (uint64_t)live_st.st_dev, (uint64_t)live_st.st_ino,
        REPLACEMENT_BUILD);
    if (length <= 0 || (size_t)length >= sizeof body) abort();
    hash_bytes(body, (size_t)length, checksum);
    length = snprintf(record, sizeof record, "%sSHA256 %s\n", body, checksum);
    if (length <= 0 || (size_t)length >= sizeof record) abort();
    write_file_mode(CUSTODY "/replacement.v1", record, (size_t)length, 0600);
}

static pid_t spawn_adopted_supervisor(void) {
    fflush(NULL);
    pid_t pid = fork();
    if (pid < 0) abort();
    if (pid == 0) {
        (void)setpgid(0, 0);
        int owner = open(CUSTODY "/.owner.lock", O_RDWR | O_CREAT | O_NOFOLLOW, 0600);
        if (owner < 0 || fchmod(owner, 0600) != 0 || flock(owner, LOCK_EX | LOCK_NB) != 0)
            _exit(91);
        if (owner != 3) {
            if (dup2(owner, 3) < 0) _exit(92);
            close(owner);
        }
        int flags = fcntl(3, F_GETFD, 0);
        if (flags < 0 || fcntl(3, F_SETFD, flags & ~FD_CLOEXEC) != 0) _exit(93);
        char *argv[] = {
            (char *)"hapaneld-helper", (char *)"--supervise-app-lease",
            (char *)REPLACEMENT_NONCE, NULL,
        };
        _exit(helper_main(3, argv));
    }
    (void)setpgid(pid, pid);
    return pid;
}

static void stop_supervisor(pid_t supervisor) {
    if (supervisor <= 1) return;
    (void)kill(-supervisor, SIGKILL);
    int status = 0;
    while (waitpid(supervisor, &status, 0) < 0 && errno == EINTR) { }
    /* The socket worker dies with the group but is the supervisor's child, not ours: this process
     * is child subreaper, so the orphan is reparented here. Until it has exited it still holds the
     * inherited owner lock and listener, and the next setup()'s non-blocking reconciliation and
     * supervisor flock fail on them. Reap every descendant, within the same bound
     * wait_for_pid_exit gives a killed worker. */
    long long deadline = monotonic_millis() + 2000;
    for (;;) {
        pid_t reaped = waitpid(-1, &status, WNOHANG);
        if (reaped < 0 && errno == ECHILD) return;
        if (reaped > 0 || (reaped < 0 && errno == EINTR)) continue;
        if (monotonic_millis() >= deadline) break;
        usleep(10000);
    }
    CHECK(0, "every adopted supervisor descendant is reaped within 2 s of SIGKILL\n");
}

static int wait_for_pong(int timeout_ms) {
    long long deadline = monotonic_millis() + timeout_ms;
    while (monotonic_millis() < deadline) {
        char reply[128] = {0};
        if (send_cmd("PING", reply, sizeof reply, 400) == 0 && strcmp(reply, "OK\n") == 0)
            return 0;
        usleep(50000);
    }
    return -1;
}

static void test_adopted_supervisor_worker_respawn_with_guard_draft(void) {
    prepare_swapped_state();

    unsigned char database[128];
    memset(database, 0, sizeof database);
    memcpy(database, "SQLite format 3", 15);
    database[63] = 14;
    write_file_mode(DB_PATH, database, sizeof database, 0600);
    write_file_mode(INSTALLED_APK, A_PAYLOAD, sizeof A_PAYLOAD - 1, 0600);

    char db_sha[65];
    hash_bytes(database, sizeof database, db_sha);

    pid_t supervisor = spawn_adopted_supervisor();
    CHECK(wait_for_pong(2500) == 0,
        "adopted supervisor starts serving @%s after --supervise-app-lease\n", SOCK_NAME);
    CHECK(access(HELPER_PREVIOUS, F_OK) != 0 && access(CUSTODY "/replacement.v1", F_OK) != 0,
        "adopted supervisor commits replacement and removes .previous and replacement.v1\n");

    char cmd[1024], reply[1024];
    snprintf(cmd, sizeof cmd,
        "GUARDPREPARE %s %s %s %zu %s 14 2 %s %s 900000 2 %zu %s",
        SESSION, boot_nonce, SIGNER, sizeof database, db_sha, STATE_SHA, SETTINGS_SHA,
        sizeof SETTINGS_AUTHORITY - 1, SETTINGS_AUTHORITY_SHA);
    CHECK(send_cmd(cmd, reply, sizeof reply, 1500) == 0 &&
          strcmp(reply, "OK GUARDPREPARE 1 STAGING\n") == 0,
        "adopted supervisor accepts GUARDPREPARE (got %s)\n", reply);

    /* kill the socket worker while draft.v1 exists in Guard custody. The original worker
     * must actually exit and a distinct respawned worker must reconcile normal Guard state instead
     * of replaying the consumed replacement nonce. */
    pid_t worker_before = find_socket_worker_pid(supervisor);
    CHECK(worker_before > 1,
        "located unique adopted supervisor socket worker (pid=%ld)\n", (long)worker_before);
    CHECK(worker_before > 1 && kill(worker_before, SIGKILL) == 0,
        "SIGKILL adopted supervisor socket worker pid=%ld (errno=%d)\n",
        (long)worker_before, errno);
    CHECK(worker_before > 1 && wait_for_pid_exit(worker_before, 2000) == 0,
        "original socket worker pid=%ld exits and is reaped by supervisor\n", (long)worker_before);
    CHECK(wait_for_pong(3500) == 0,
        "respawned worker serves after replacement commit even while Guard files exist\n");
    pid_t worker_after = find_socket_worker_pid(supervisor);
    CHECK(worker_after > 1 && worker_after != worker_before,
        "a different socket worker serves after respawn (before=%ld after=%ld)\n",
        (long)worker_before, (long)worker_after);
    CHECK(send_cmd("GUARDSTATUS", reply, sizeof reply, 1500) == 0 &&
          strstr(reply, " 1 STAGING ") != NULL,
        "respawned worker preserves Guard STAGING draft after replacement commit (got %s)\n",
        reply);
    stop_supervisor(supervisor);
}

static void test_adopted_supervisor_ticks_guard_after_adoption(void) {
    prepare_swapped_state();

    unsigned char database[128];
    memset(database, 0, sizeof database);
    memcpy(database, "SQLite format 3", 15);
    database[63] = 14;
    write_file_mode(DB_PATH, database, sizeof database, 0600);
    write_file_mode(INSTALLED_APK, A_PAYLOAD, sizeof A_PAYLOAD - 1, 0600);

    char db_sha[65], a_sha[65], b_sha[65];
    hash_bytes(database, sizeof database, db_sha);
    hash_bytes(A_PAYLOAD, sizeof A_PAYLOAD - 1, a_sha);
    hash_bytes(B_PAYLOAD, sizeof B_PAYLOAD - 1, b_sha);

    pid_t supervisor = spawn_adopted_supervisor();
    CHECK(wait_for_pong(2500) == 0,
        "adopted supervisor serves for Guard tick check\n");

    char cmd[1024], reply[1024];
    snprintf(cmd, sizeof cmd,
        "GUARDPREPARE %s %s %s %zu %s 14 2 %s %s 900000 2 %zu %s",
        SESSION, boot_nonce, SIGNER, sizeof database, db_sha, STATE_SHA, SETTINGS_SHA,
        sizeof SETTINGS_AUTHORITY - 1, SETTINGS_AUTHORITY_SHA);
    CHECK(send_cmd(cmd, reply, sizeof reply, 1500) == 0 &&
          strcmp(reply, "OK GUARDPREPARE 1 STAGING\n") == 0,
        "prepare Guard draft on adopted supervisor (got %s)\n", reply);
    snprintf(cmd, sizeof cmd, "GUARDDEFINE %s 1 A %zu %s 568 11 14 14",
        SESSION, sizeof A_PAYLOAD - 1, a_sha);
    CHECK(send_cmd(cmd, reply, sizeof reply, 1500) == 0 &&
          strcmp(reply, "OK GUARDDEFINE 2 STAGING\n") == 0,
        "define A on adopted supervisor (got %s)\n", reply);
    snprintf(cmd, sizeof cmd, "GUARDDEFINE %s 2 B %zu %s 569 11 15 15",
        SESSION, sizeof B_PAYLOAD - 1, b_sha);
    CHECK(send_cmd(cmd, reply, sizeof reply, 1500) == 0 &&
          strcmp(reply, "OK GUARDDEFINE 3 STAGING\n") == 0,
        "define B on adopted supervisor (got %s)\n", reply);
    snprintf(cmd, sizeof cmd, "GUARDSTREAM %s 3 A %zu %s",
        SESSION, sizeof A_PAYLOAD - 1, a_sha);
    CHECK(send_stream_cmd(cmd, A_PAYLOAD, sizeof A_PAYLOAD - 1, reply, sizeof reply, 1500) == 0 &&
          strcmp(reply, "OK GUARDSTREAM 4 STAGING\n") == 0,
        "stream A on adopted supervisor (got %s)\n", reply);
    snprintf(cmd, sizeof cmd, "GUARDSTREAM %s 4 B %zu %s",
        SESSION, sizeof B_PAYLOAD - 1, b_sha);
    CHECK(send_stream_cmd(cmd, B_PAYLOAD, sizeof B_PAYLOAD - 1, reply, sizeof reply, 1500) == 0 &&
          strcmp(reply, "OK GUARDSTREAM 5 STAGING\n") == 0,
        "stream B on adopted supervisor (got %s)\n", reply);
    snprintf(cmd, sizeof cmd, "GUARDSTREAM %s 5 SETTINGS %zu %s",
        SESSION, sizeof SETTINGS_AUTHORITY - 1, SETTINGS_AUTHORITY_SHA);
    CHECK(send_stream_cmd(cmd, SETTINGS_AUTHORITY, sizeof SETTINGS_AUTHORITY - 1,
            reply, sizeof reply, 1500) == 0 &&
          strcmp(reply, "OK GUARDSTREAM 6 STAGING\n") == 0,
        "stream SETTINGS on adopted supervisor (got %s)\n", reply);
    snprintf(cmd, sizeof cmd, "GUARDACTION %s 6 CAPTURE_BASELINE", SESSION);
    CHECK(send_cmd(cmd, reply, sizeof reply, 1500) == 0 &&
          strcmp(reply, "OK GUARDACTION 7 PREPARED\n") == 0,
        "arm Guard baseline on adopted supervisor (got %s)\n", reply);

    /* the adopted supervisor must have guard_initialized == 1 so
     * guard_maintenance_supervisor_tick() advances past PREPARED. */
    int advanced = 0;
    long long deadline = monotonic_millis() + 2000;
    reply[0] = '\0';
    while (monotonic_millis() < deadline) {
        if (send_cmd("GUARDSTATUS", reply, sizeof reply, 400) == 0 &&
            strncmp(reply, "OK GUARDSTATUS ", 15) == 0 &&
            strstr(reply, " 7 PREPARED ") == NULL) {
            advanced = 1;
            break;
        }
        usleep(50000);
    }
    CHECK(advanced,
        "adopted supervisor ticks Guard past PREPARED after --supervise-app-lease (last=%s)\n",
        reply);

    stop_supervisor(supervisor);
}

static pid_t spawn_supervisor(int drop_runtime_in_child) {
    fflush(NULL);
    pid_t pid = fork();
    if (pid < 0) abort();
    if (pid == 0) {
        (void)setpgid(0, 0);
        if (drop_runtime_in_child) guard_test_drop_runtime();
        char *argv[] = { (char *)"hapaneld-helper", (char *)"--supervise", NULL };
        _exit(helper_main(2, argv));
    }
    (void)setpgid(pid, pid);
    return pid;
}

static void test_supervisor_starts_in_guard_hold_after_reboot_with_draft(void) {
    static const char changed_boot[] = "223e4567-e89b-12d3-a456-426614174000";
    setup();
    prepare();
    write_file_mode(BOOT_FILE, changed_boot, sizeof changed_boot - 1, 0600);
    guard_test_drop_runtime();

    pid_t supervisor = spawn_supervisor(0);
    int alive = wait_for_pong(2500) == 0;
    CHECK(alive,
        "rebooted --supervise helper serves @%s despite prior-boot Guard draft\n", SOCK_NAME);
    if (alive) {
        char cmd[512], reply[512];
        CHECK(send_cmd("GUARDSTATUS", reply, sizeof reply, 1500) == 0 &&
              strcmp(reply, "ERR HOLD record\n") == 0,
            "rebooted --supervise reports Guard HOLD for prior-boot draft (got %s)\n", reply);
        prepare_command(cmd);
        CHECK(send_cmd(cmd, reply, sizeof reply, 1500) == 0 &&
              strcmp(reply, "ERR HOLD startup\n") == 0,
            "rebooted --supervise refuses Guard mutations while in hold (got %s)\n", reply);

        pid_t worker_before = find_socket_worker_pid(supervisor);
        CHECK(worker_before > 1 && kill(worker_before, SIGKILL) == 0 &&
              wait_for_pid_exit(worker_before, 2000) == 0,
            "socket worker killed during Guard hold exits cleanly (pid=%ld)\n",
            (long)worker_before);
        CHECK(wait_for_pong(3500) == 0,
            "supervisor respawns socket worker while Guard stays in hold\n");
        pid_t worker_after = find_socket_worker_pid(supervisor);
        CHECK(worker_after > 1 && worker_after != worker_before,
            "distinct socket worker serves after respawn in Guard hold (before=%ld after=%ld)\n",
            (long)worker_before, (long)worker_after);
        CHECK(send_cmd("GUARDSTATUS", reply, sizeof reply, 1500) == 0 &&
              strcmp(reply, "ERR HOLD record\n") == 0,
            "respawned worker keeps prior-boot draft in HOLD (got %s)\n", reply);
    }
    stop_supervisor(supervisor);
}

static void test_supervisor_starts_in_guard_hold_after_reboot_with_armed_manifest(void) {
    static const char changed_boot[] = "323e4567-e89b-12d3-a456-426614174000";
    char a_sha[65], b_sha[65];
    reach_prepared_at(100000, a_sha, b_sha);
    guard_test_set_now_ms(0);
    write_file_mode(BOOT_FILE, changed_boot, sizeof changed_boot - 1, 0600);
    guard_test_drop_runtime();

    pid_t supervisor = spawn_supervisor(0);
    int alive = wait_for_pong(2500) == 0;
    CHECK(alive,
        "rebooted --supervise helper serves @%s despite prior-boot armed Guard manifest\n",
        SOCK_NAME);
    if (alive) {
        char cmd[512], reply[512];
        CHECK(send_cmd("GUARDSTATUS", reply, sizeof reply, 1500) == 0 &&
              strcmp(reply, "ERR HOLD record\n") == 0,
            "rebooted --supervise reports Guard HOLD for prior-boot manifest (got %s)\n", reply);
        snprintf(cmd, sizeof cmd, "GUARDACTION %s 7 FINALIZE", SESSION);
        CHECK(send_cmd(cmd, reply, sizeof reply, 1500) == 0 &&
              strcmp(reply, "ERR HOLD startup\n") == 0,
            "rebooted --supervise refuses Guard actions while in hold (got %s)\n", reply);
        /* Let several 50 ms supervisor ticks pass: prior-boot manifest must remain untouched. */
        usleep(300000);
        CHECK(send_cmd("GUARDSTATUS", reply, sizeof reply, 1500) == 0 &&
              strcmp(reply, "ERR HOLD record\n") == 0 &&
              access(CUSTODY "/manifest.v1", F_OK) == 0 &&
              access(CUSTODY "/journal.v1", F_OK) == 0 &&
              access(CUSTODY "/baseline.db", F_OK) == 0 &&
              access(CUSTODY "/a.apk", F_OK) != 0 &&
              access(CUSTODY "/b.apk", F_OK) != 0,
            "prior-boot armed Guard custody preserves baseline.db/records and reclaims resumeless APKs (got %s)\n",
            reply);
    }
    stop_supervisor(supervisor);
}

static void test_unreadable_boot_id_preserves_apks_and_worker_hold(void) {
    static const char same_boot[] = "123e4567-e89b-12d3-a456-426614174000";
    /* Part A: an unreadable boot_id during startup hold must NOT delete same-boot APKs. */
    char a_sha[65], b_sha[65];
    reach_prepared_at(100000, a_sha, b_sha);
    guard_test_set_now_ms(0);
    (void)unlink(BOOT_FILE);
    guard_test_drop_runtime();

    pid_t supervisor = spawn_supervisor(0);
    int alive = wait_for_pong(2500) == 0;
    CHECK(alive,
        "supervised helper starts in hold when boot_id is unreadable\n");
    if (alive) {
        char cmd[512], reply[512];
        CHECK(send_cmd("GUARDSTATUS", reply, sizeof reply, 1500) == 0 &&
              strcmp(reply, "ERR HOLD record\n") == 0,
            "unreadable boot_id reports Guard HOLD record (got %s)\n", reply);
        CHECK(access(CUSTODY "/a.apk", F_OK) == 0 && access(CUSTODY "/b.apk", F_OK) == 0,
            "failed boot_id read does not delete same-boot Guard APKs\n");
        /* Restore original same-boot ID and respawn worker: inherited parent hold must stay. */
        write_file_mode(BOOT_FILE, same_boot, sizeof same_boot - 1, 0600);
        pid_t worker_before = find_socket_worker_pid(supervisor);
        CHECK(worker_before > 1 && kill(worker_before, SIGKILL) == 0 &&
              wait_for_pid_exit(worker_before, 2000) == 0,
            "worker killed before boot_id recovery exits cleanly (pid=%ld)\n",
            (long)worker_before);
        CHECK(wait_for_pong(3500) == 0,
            "supervisor respawns worker after boot_id becomes readable\n");
        snprintf(cmd, sizeof cmd, "GUARDACTION %s 7 FINALIZE", SESSION);
        CHECK(send_cmd(cmd, reply, sizeof reply, 1500) == 0 &&
              strcmp(reply, "ERR HOLD startup\n") == 0,
            "respawned worker preserves parent Guard hold on manifest after boot_id recovery (got %s)\n",
            reply);
    }
    stop_supervisor(supervisor);

    /* Part B: same-boot draft where boot_id recovers before worker respawn must stay held. */
    setup();
    prepare();
    (void)unlink(BOOT_FILE);
    guard_test_drop_runtime();

    supervisor = spawn_supervisor(0);
    alive = wait_for_pong(2500) == 0;
    CHECK(alive, "supervised helper starts in hold for draft with unreadable boot_id\n");
    if (alive) {
        char cmd[512], reply[512];
        write_file_mode(BOOT_FILE, same_boot, sizeof same_boot - 1, 0600);
        pid_t worker_before = find_socket_worker_pid(supervisor);
        CHECK(worker_before > 1 && kill(worker_before, SIGKILL) == 0 &&
              wait_for_pid_exit(worker_before, 2000) == 0,
            "draft worker killed before boot_id recovery exits cleanly (pid=%ld)\n",
            (long)worker_before);
        CHECK(wait_for_pong(3500) == 0,
            "supervisor respawns draft worker after boot_id becomes readable\n");
        snprintf(cmd, sizeof cmd, "GUARDCANCEL %s 1", SESSION);
        CHECK(send_cmd(cmd, reply, sizeof reply, 1500) == 0 &&
              strcmp(reply, "ERR HOLD startup\n") == 0,
            "respawned worker preserves parent Guard hold on draft after boot_id recovery (got %s)\n",
            reply);
    }
    stop_supervisor(supervisor);
}

static void test_supervisor_still_exits_on_owner_lock_contention(void) {
    setup();
    pid_t contender = spawn_supervisor(1);
    int status = 0;
    long long deadline = monotonic_millis() + 2000;
    pid_t reaped = 0;
    while (monotonic_millis() < deadline) {
        reaped = waitpid(contender, &status, WNOHANG);
        if (reaped == contender) break;
        usleep(20000);
    }
    if (reaped != contender) stop_supervisor(contender);
    CHECK(reaped == contender && WIFEXITED(status) && WEXITSTATUS(status) == 1,
        "contended --supervise exits 1 when .owner.lock is already held (reaped=%ld status=%d)\n",
        (long)reaped, status);
    char reply[128] = {0};
    CHECK(send_cmd("PING", reply, sizeof reply, 200) != 0,
        "contended --supervise does not bind @%s\n", SOCK_NAME);
}

static void test_guardstream_does_not_hold_custody_flock_during_upload(void) {
    setup();
    guard_test_drop_runtime();

    pid_t supervisor = spawn_supervisor(0);
    CHECK(wait_for_pong(2500) == 0, "supervisor starts for GUARDSTREAM flock check\n");

    char cmd[512], reply[512], a_sha[65];
    hash_bytes(A_PAYLOAD, sizeof A_PAYLOAD - 1, a_sha);
    prepare_command(cmd);
    CHECK(send_cmd(cmd, reply, sizeof reply, 1500) == 0 &&
          strcmp(reply, "OK GUARDPREPARE 1 STAGING\n") == 0,
        "GUARDPREPARE succeeds before GUARDSTREAM check (got %s)\n", reply);
    snprintf(cmd, sizeof cmd, "GUARDDEFINE %s 1 A %zu %s 568 11 14 14",
        SESSION, sizeof A_PAYLOAD - 1, a_sha);
    CHECK(send_cmd(cmd, reply, sizeof reply, 1500) == 0 &&
          strcmp(reply, "OK GUARDDEFINE 2 STAGING\n") == 0,
        "GUARDDEFINE A succeeds before GUARDSTREAM check (got %s)\n", reply);

    int sfd = connect_helper(1500);
    CHECK(sfd >= 0, "connect for open GUARDSTREAM\n");
    if (sfd >= 0) {
        char line[512], ready[128] = {0};
        snprintf(line, sizeof line, "GUARDSTREAM %s 2 A %zu %s\n",
            SESSION, sizeof A_PAYLOAD - 1, a_sha);
        CHECK(write_all(sfd, line, strlen(line)) == 0 &&
              read_reply_timeout(sfd, ready, sizeof ready, 1500) == 0 &&
              strcmp(ready, "READY\n") == 0,
            "GUARDSTREAM replies READY before payload (got %s)\n", ready);
        /* Send partial payload and keep the upload open: custody dir flock must NOT be held,
         * so run_lifecycle's supervisor tick never freezes during a slow upload. */
        CHECK(write_all(sfd, A_PAYLOAD, 4) == 0, "send partial GUARDSTREAM payload\n");
        usleep(100000);
        int dir = open(CUSTODY, O_RDONLY | O_DIRECTORY | O_CLOEXEC);
        int unlocked = dir >= 0 && flock(dir, LOCK_EX | LOCK_NB) == 0;
        if (dir >= 0) close(dir);
        CHECK(unlocked,
            "open GUARDSTREAM upload does not hold custody directory flock across streaming\n");
        /* Finish streaming the remaining bytes and confirm normal completion. */
        CHECK(write_all(sfd, A_PAYLOAD + 4, (sizeof A_PAYLOAD - 1) - 4) == 0 &&
              shutdown(sfd, SHUT_WR) == 0 &&
              read_reply_timeout(sfd, reply, sizeof reply, 1500) == 0 &&
              strcmp(reply, "OK GUARDSTREAM 3 STAGING\n") == 0,
            "GUARDSTREAM finishes cleanly after releasing custody dir flock (got %s)\n", reply);
        close(sfd);
    }
    stop_supervisor(supervisor);
}

int main(void) {
    if (geteuid() != 0) {
        fprintf(stderr, "post-replacement-supervisor requires root\n");
        return 2;
    }
    signal(SIGPIPE, SIG_IGN);
    if (prctl(PR_SET_CHILD_SUBREAPER, 1) != 0) abort();
    test_adopted_supervisor_worker_respawn_with_guard_draft();
    test_adopted_supervisor_ticks_guard_after_adoption();
    test_supervisor_starts_in_guard_hold_after_reboot_with_draft();
    test_supervisor_starts_in_guard_hold_after_reboot_with_armed_manifest();
    test_unreadable_boot_id_preserves_apks_and_worker_hold();
    test_supervisor_still_exits_on_owner_lock_contention();
    test_guardstream_does_not_hold_custody_flock_during_upload();
    guard_test_reset();
    (void)unlink(BOOT_FILE);
    puts(failures ? "post replacement supervisor FAILED" : "post replacement supervisor PASS");
    return failures ? 1 : 0;
}
