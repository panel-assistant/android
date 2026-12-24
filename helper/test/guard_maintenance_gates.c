/* Guard DB phase, identity and custody gates, one arrangement per gate (split from
 * guard_maintenance_boundary.c, which keeps the full capture-to-retirement flows). */
#include "guard_boundary_harness.h"

static int fail_guard_upload_write_active;
static size_t fail_guard_upload_write_remaining;
static int idle_io_probe_active;
static int fail_next_fchmod;
static int fail_custody_dir_fsync;
static int pause_after_custody_dir_fsync;
static int allow_one_custody_dir_fsync;
static const char *fail_custody_dir_fsync_when_absent;
static unsigned idle_fchmod_calls;
static unsigned idle_chmod_calls;
static unsigned idle_fsync_calls;
static unsigned idle_fdatasync_calls;
static unsigned idle_mkdir_calls;
static unsigned idle_mkdirat_calls;

static void reset_idle_io_probe(int active) {
    idle_io_probe_active = 0;
    idle_fchmod_calls = 0;
    idle_chmod_calls = 0;
    idle_fsync_calls = 0;
    idle_fdatasync_calls = 0;
    idle_mkdir_calls = 0;
    idle_mkdirat_calls = 0;
    idle_io_probe_active = active;
}

int __real_fchmod(int fd, mode_t mode);
int __wrap_fchmod(int fd, mode_t mode) {
    if (idle_io_probe_active) idle_fchmod_calls++;
    if (fail_next_fchmod) {
        fail_next_fchmod = 0;
        errno = EPERM;
        return -1;
    }
    return __real_fchmod(fd, mode);
}

int __real_chmod(const char *path, mode_t mode);
int __wrap_chmod(const char *path, mode_t mode) {
    if (idle_io_probe_active) idle_chmod_calls++;
    return __real_chmod(path, mode);
}

int __real_fsync(int fd);
int __wrap_fsync(int fd) {
    if (idle_io_probe_active) idle_fsync_calls++;
    if (pause_after_custody_dir_fsync || allow_one_custody_dir_fsync ||
        fail_custody_dir_fsync || fail_custody_dir_fsync_when_absent) {
        struct stat fd_st, dir_st;
        if (fstat(fd, &fd_st) == 0 && stat(CUSTODY, &dir_st) == 0 &&
            fd_st.st_dev == dir_st.st_dev && fd_st.st_ino == dir_st.st_ino) {
            if (pause_after_custody_dir_fsync) {
                pause_after_custody_dir_fsync = 0;
                int rc = __real_fsync(fd);
                if (rc != 0) _exit(3);
                raise(SIGSTOP);
                fail_custody_dir_fsync = 1;
                return rc;
            }
            if (allow_one_custody_dir_fsync) {
                allow_one_custody_dir_fsync = 0;
                return __real_fsync(fd);
            }
            if (fail_custody_dir_fsync ||
                access(fail_custody_dir_fsync_when_absent, F_OK) != 0) {
                errno = EIO;
                return -1;
            }
        }
    }
    return __real_fsync(fd);
}

int __real_fdatasync(int fd);
int __wrap_fdatasync(int fd) {
    if (idle_io_probe_active) idle_fdatasync_calls++;
    return __real_fdatasync(fd);
}

int __real_mkdir(const char *path, mode_t mode);
int __wrap_mkdir(const char *path, mode_t mode) {
    if (idle_io_probe_active) idle_mkdir_calls++;
    return __real_mkdir(path, mode);
}

int __real_mkdirat(int dirfd, const char *path, mode_t mode);
int __wrap_mkdirat(int dirfd, const char *path, mode_t mode) {
    if (idle_io_probe_active) idle_mkdirat_calls++;
    return __real_mkdirat(dirfd, path, mode);
}

ssize_t __real_write(int fd, const void *buf, size_t count);
ssize_t __wrap_write(int fd, const void *buf, size_t count) {
    if (!fail_guard_upload_write_active) return __real_write(fd, buf, count);
    struct stat out_st, up_st;
    char upload_path[320];
    snprintf(upload_path, sizeof upload_path, "%s/.a.apk.upload", CUSTODY);
    if (fstat(fd, &out_st) != 0 || !S_ISREG(out_st.st_mode) ||
        stat(upload_path, &up_st) != 0 ||
        out_st.st_dev != up_st.st_dev || out_st.st_ino != up_st.st_ino)
        return __real_write(fd, buf, count);
    if (fail_guard_upload_write_remaining == 0) {
        errno = ENOSPC;
        return -1;
    }
    if (count > fail_guard_upload_write_remaining) count = fail_guard_upload_write_remaining;
    ssize_t written = __real_write(fd, buf, count);
    if (written > 0) fail_guard_upload_write_remaining -= (size_t)written;
    return written;
}

static void *guard_serve_worker(void *arg) {
    int fd = *(int *)arg;
    server_serve(fd, HELPER_CALLER_SUCCESSOR);
    close(fd);
    return NULL;
}

static size_t guard_read_all_to_eof(int fd, char *out, size_t capacity) {
    size_t used = 0;
    while (used + 1 < capacity) {
        ssize_t n = read(fd, out + used, capacity - 1 - used);
        if (n < 0 && errno == EINTR) continue;
        if (n <= 0) break;
        used += (size_t)n;
    }
    out[used] = '\0';
    return used;
}

/* ---------------------------------------------------------------------------------------------
 * Phase, identity and custody gates.  Each arrangement below makes every other independent check
 * pass, so the reply and the durable status can only come from the gate under test.
 * ------------------------------------------------------------------------------------------- */

static const char FLOW_A_PAYLOAD[] = "flow-installed-a";
static const char FLOW_B_PAYLOAD[] = "flow-candidate-b";
#define FLOW_ROWS \
    "636F6E666967|616C706861|74657874|V6F6E65|1\n" \
    "6F74686572|62657461|74657874|N|2\n"

static void flow_database(unsigned char database[128], unsigned schema) {
    memset(database, 0, 128);
    memcpy(database, "SQLite format 3", 15);
    database[63] = (unsigned char)schema;
}

static void flow_sqlite_answer(unsigned schema, int premigrate_probe) {
    char answer[256];
    snprintf(answer, sizeof answer, "%u\nok\n%d\n2\n" FLOW_ROWS, schema, premigrate_probe);
    sysexec_stub_clear_popen_rules();
    sysexec_stub_add_popen("PRAGMA query_only=ON", answer, 0);
}

/* WAIT_B_HEALTH at generation 9: exact B installed, B's checkpointed v15 database live and the
 * sqlite proof answering v15, so an exact B health report would succeed. */
static void reach_wait_b_health(char a_sha[65], char b_sha[65]) {
    setup();
    unsigned char database[128];
    flow_database(database, 14);
    char db_sha[65];
    write_file_mode(DB_PATH, database, sizeof database, 0600);
    prepare_exact_baseline(database, sizeof database, db_sha);
    hash_bytes(FLOW_A_PAYLOAD, sizeof FLOW_A_PAYLOAD - 1, a_sha);
    hash_bytes(FLOW_B_PAYLOAD, sizeof FLOW_B_PAYLOAD - 1, b_sha);
    define_role("A", 1, a_sha, 568, 11, 14, 14, sizeof FLOW_A_PAYLOAD - 1, 2);
    define_role("B", 2, b_sha, 569, 11, 15, 15, sizeof FLOW_B_PAYLOAD - 1, 3);
    stream_role("A", 3, a_sha, FLOW_A_PAYLOAD, sizeof FLOW_A_PAYLOAD - 1, 4);
    stream_role("B", 4, b_sha, FLOW_B_PAYLOAD, sizeof FLOW_B_PAYLOAD - 1, 5);
    stream_role("SETTINGS", 5, SETTINGS_AUTHORITY_SHA, SETTINGS_AUTHORITY,
        sizeof SETTINGS_AUTHORITY - 1, 6);
    write_file_mode(INSTALLED_APK, FLOW_A_PAYLOAD, sizeof FLOW_A_PAYLOAD - 1, 0600);
    guard_test_set_supervised(1);
    char command[1024], reply[1024];
    snprintf(command, sizeof command, "GUARDACTION %s 6 CAPTURE_BASELINE", SESSION);
    dispatch_once(command, reply, sizeof reply);
    CHECK(strcmp(reply, "OK GUARDACTION 7 PREPARED\n") == 0,
        "gate fixture captures baseline (got %s)\n", reply);
    guard_maintenance_set_supervisor_owner();
    int work = guard_maintenance_supervisor_tick();
    pid_t executor = -1;
    CHECK(work == GUARD_WORK_INSTALL_B &&
          guard_maintenance_supervisor_start_work((enum guard_supervisor_work)work, &executor) == 0,
        "gate fixture starts exact B\n");
    write_file_mode(INSTALLED_APK, FLOW_B_PAYLOAD, sizeof FLOW_B_PAYLOAD - 1, 0600);
    work = guard_maintenance_supervisor_complete(GUARD_WORK_INSTALL_B, GUARD_EXEC_REAPED, 0);
    CHECK(work == GUARD_WORK_LAUNCH_B &&
          guard_maintenance_supervisor_start_work((enum guard_supervisor_work)work, &executor) == 0 &&
          guard_maintenance_supervisor_complete(GUARD_WORK_LAUNCH_B, GUARD_EXEC_REAPED, 0) == 0,
        "gate fixture launches B\n");
    flow_database(database, 15);
    write_file_mode(DB_PATH, database, sizeof database, 0600);
    flow_sqlite_answer(15, 1);
    guard_test_set_supervised(1);
    dispatch_once("GUARDSTATUS", reply, sizeof reply);
    CHECK(strstr(reply, " 9 WAIT_B_HEALTH ") != NULL,
        "gate fixture reaches WAIT_B_HEALTH (got %s)\n", reply);
}

/* WAIT_A_REFUSAL at generation 12: B proven healthy, premigrate withheld, exact B still installed. */
static void reach_wait_a_refusal(char a_sha[65], char b_sha[65]) {
    reach_wait_b_health(a_sha, b_sha);
    char command[1024], reply[1024];
    snprintf(command, sizeof command,
        "GUARDHEALTH %s 9 %s B %s 569 15 OK 2 %s %s PRESENT NA",
        SESSION, boot_nonce, b_sha, STATE_SHA, SETTINGS_SHA);
    dispatch_once(command, reply, sizeof reply);
    CHECK(strcmp(reply, "OK GUARDHEALTH 10 B_HEALTHY\n") == 0,
        "gate fixture proves B healthy (got %s)\n", reply);
    unsigned char premigrate[128];
    flow_database(premigrate, 14);
    write_file_mode(DB_PATH ".v14.premigrate", premigrate, sizeof premigrate, 0600);
    guard_test_set_supervised(1);
    snprintf(command, sizeof command, "GUARDACTION %s 10 WITHHOLD_PREMIGRATE", SESSION);
    dispatch_once(command, reply, sizeof reply);
    CHECK(strcmp(reply, "OK GUARDACTION 11 RECOVERY_WITHHELD\n") == 0,
        "gate fixture withholds premigrate (got %s)\n", reply);
    guard_maintenance_set_supervisor_owner();
    int work = guard_maintenance_supervisor_tick();
    pid_t executor = -1;
    CHECK(work == GUARD_WORK_LAUNCH_B &&
          guard_maintenance_supervisor_start_work((enum guard_supervisor_work)work, &executor) == 0 &&
          guard_maintenance_supervisor_complete(GUARD_WORK_LAUNCH_B, GUARD_EXEC_REAPED, 0) == 0,
        "gate fixture relaunches B for the refusal attempt\n");
    guard_test_set_supervised(1);
    dispatch_once("GUARDSTATUS", reply, sizeof reply);
    CHECK(strstr(reply, " 12 WAIT_A_REFUSAL ") != NULL,
        "gate fixture reaches WAIT_A_REFUSAL (got %s)\n", reply);
}

/* WAIT_A_HEALTH at generation 16, with A's durable RESTORED result in place and the sqlite proof
 * answering v14, so everything FINALIZE checks after the phase would already hold. */
static void reach_wait_a_health(char a_sha[65], char b_sha[65]) {
    reach_wait_a_refusal(a_sha, b_sha);
    char command[1024], reply[1024];
    snprintf(command, sizeof command,
        "GUARDREFUSAL %s 12 %s A %s 568 PRIMARY_ABOVE_MAXIMUM_WITHOUT_PREMIGRATE",
        SESSION, boot_nonce, a_sha);
    dispatch_once(command, reply, sizeof reply);
    CHECK(strcmp(reply, "OK GUARDREFUSAL 13 A_REFUSED\n") == 0,
        "gate fixture records the A refusal (got %s)\n", reply);
    guard_test_set_supervised(1);
    snprintf(command, sizeof command, "GUARDACTION %s 13 RESTORE_PREMIGRATE", SESSION);
    dispatch_once(command, reply, sizeof reply);
    CHECK(strcmp(reply, "OK GUARDACTION 14 RECOVERY_RESTORED\n") == 0,
        "gate fixture restores premigrate (got %s)\n", reply);
    guard_maintenance_set_supervisor_owner();
    int work = guard_maintenance_supervisor_tick();
    pid_t executor = -1;
    CHECK(work == GUARD_WORK_INSTALL_A &&
          guard_maintenance_supervisor_start_work((enum guard_supervisor_work)work, &executor) == 0,
        "gate fixture starts exact A\n");
    write_file_mode(INSTALLED_APK, FLOW_A_PAYLOAD, sizeof FLOW_A_PAYLOAD - 1, 0600);
    work = guard_maintenance_supervisor_complete(GUARD_WORK_INSTALL_A, GUARD_EXEC_REAPED, 0);
    CHECK(work == GUARD_WORK_LAUNCH_A &&
          guard_maintenance_supervisor_start_work((enum guard_supervisor_work)work, &executor) == 0 &&
          guard_maintenance_supervisor_complete(GUARD_WORK_LAUNCH_A, GUARD_EXEC_REAPED, 0) == 0,
        "gate fixture launches A\n");
    unsigned char premigrate[128], b_primary[128];
    flow_database(premigrate, 14);
    flow_database(b_primary, 15);
    write_file_mode(DB_PATH, premigrate, sizeof premigrate, 0600);
    write_file_mode(DB_PATH ".v15.superseded", b_primary, sizeof b_primary, 0600);
    char b_primary_sha[65], premigrate_sha[65];
    hash_bytes(b_primary, sizeof b_primary, b_primary_sha);
    hash_bytes(premigrate, sizeof premigrate, premigrate_sha);
    write_restore_receipt("RESTORED", 15, sizeof b_primary, b_primary_sha,
        14, sizeof premigrate, premigrate_sha, 16);
    flow_sqlite_answer(14, 0);
    guard_test_set_supervised(1);
    dispatch_once("GUARDSTATUS", reply, sizeof reply);
    CHECK(strstr(reply, " 16 WAIT_A_HEALTH ") != NULL,
        "gate fixture reaches WAIT_A_HEALTH (got %s)\n", reply);
}

/* ROLLBACK_DB_PREPARED at generation 10, reached by a determinate PM rejection of B with exact A
 * still installed: the next tick restores the baseline over the live primary. */
static void reach_rollback_db_prepared(char a_sha[65], char b_sha[65]) {
    const char *b_payload;
    size_t b_bytes;
    pid_t executor = -1;
    reach_submitted_b_for_pm_result(a_sha, b_sha, &b_payload, &b_bytes, &executor);
    CHECK(guard_maintenance_supervisor_complete(
            GUARD_WORK_INSTALL_B, GUARD_EXEC_REAPED, 1 << 8) == GUARD_WORK_NONE,
        "restore fixture records the PM rejection\n");
    guard_maintenance_set_supervisor_owner();
    CHECK(guard_maintenance_supervisor_tick() == GUARD_WORK_NONE,
        "restore fixture consumes rollback with exact A installed\n");
    char reply[1024];
    dispatch_once("GUARDSTATUS", reply, sizeof reply);
    CHECK(strstr(reply, " 10 ROLLBACK_DB_PREPARED ") != NULL,
        "restore fixture reaches ROLLBACK_DB_PREPARED (got %s)\n", reply);
}

static void test_health_rejects_stale_and_foreign_reports(void) {
    char a_sha[65], b_sha[65], command[1024], stale[256], foreign[256], status[1024];
    reach_wait_b_health(a_sha, b_sha);
    snprintf(command, sizeof command,
        "GUARDHEALTH %s 8 %s B %s 569 15 OK 2 %s %s PRESENT NA",
        SESSION, boot_nonce, b_sha, STATE_SHA, SETTINGS_SHA);
    dispatch_once(command, stale, sizeof stale);
    snprintf(command, sizeof command,
        "GUARDHEALTH %s 9 %s B %s 569 15 OK 2 %s %s PRESENT NA",
        SIGNER, boot_nonce, b_sha, STATE_SHA, SETTINGS_SHA);
    dispatch_once(command, foreign, sizeof foreign);
    dispatch_once("GUARDSTATUS", status, sizeof status);
    CHECK(strcmp(stale, "ERR STALE health\n") == 0 &&
          strcmp(foreign, "ERR MISMATCH health\n") == 0 &&
          strstr(status, " 9 WAIT_B_HEALTH ") != NULL,
        "stale or foreign health reports leave WAIT_B_HEALTH untouched (got %s / %s / %s)\n",
        stale, foreign, status);
}

static void test_b_health_claiming_another_schema_is_mismatch(void) {
    char a_sha[65], b_sha[65], command[1024], reply[256], status[1024];
    reach_wait_b_health(a_sha, b_sha);
    unsigned char database[128];
    flow_database(database, 16);
    write_file_mode(DB_PATH, database, sizeof database, 0600);
    flow_sqlite_answer(16, 1);
    snprintf(command, sizeof command,
        "GUARDHEALTH %s 9 %s B %s 569 16 OK 2 %s %s PRESENT NA",
        SESSION, boot_nonce, b_sha, STATE_SHA, SETTINGS_SHA);
    dispatch_once(command, reply, sizeof reply);
    dispatch_once("GUARDSTATUS", status, sizeof status);
    CHECK(strcmp(reply, "ERR MISMATCH health\n") == 0 &&
          strstr(status, " 9 WAIT_B_HEALTH ") != NULL,
        "B health at a schema other than B's signed schema is a mismatch (got %s / %s)\n",
        reply, status);
}

static void test_refusal_before_wait_a_refusal_is_stale(void) {
    char a_sha[65], b_sha[65], command[1024], reply[256], status[1024];
    reach_wait_b_health(a_sha, b_sha);
    snprintf(command, sizeof command,
        "GUARDREFUSAL %s 9 %s A %s 568 PRIMARY_ABOVE_MAXIMUM_WITHOUT_PREMIGRATE",
        SESSION, boot_nonce, a_sha);
    dispatch_once(command, reply, sizeof reply);
    dispatch_once("GUARDSTATUS", status, sizeof status);
    CHECK(strcmp(reply, "ERR STALE refusal\n") == 0 &&
          strstr(status, " 9 WAIT_B_HEALTH ") != NULL,
        "an A refusal while B health is pending is stale (got %s / %s)\n", reply, status);
}

static void test_refusal_holds_when_b_is_not_installed(void) {
    char a_sha[65], b_sha[65], command[1024], reply[256], status[1024];
    reach_wait_a_refusal(a_sha, b_sha);
    write_file_mode(INSTALLED_APK, FLOW_A_PAYLOAD, sizeof FLOW_A_PAYLOAD - 1, 0600);
    snprintf(command, sizeof command,
        "GUARDREFUSAL %s 12 %s A %s 568 PRIMARY_ABOVE_MAXIMUM_WITHOUT_PREMIGRATE",
        SESSION, boot_nonce, a_sha);
    dispatch_once(command, reply, sizeof reply);
    dispatch_once("GUARDSTATUS", status, sizeof status);
    CHECK(strcmp(reply, "ERR HOLD refusal\n") == 0 &&
          strstr(status, " 12 WAIT_A_REFUSAL ") != NULL,
        "an A refusal is held while exact B is no longer installed (got %s / %s)\n",
        reply, status);
    write_file_mode(INSTALLED_APK, FLOW_B_PAYLOAD, sizeof FLOW_B_PAYLOAD - 1, 0600);
    dispatch_once(command, reply, sizeof reply);
    CHECK(strcmp(reply, "OK GUARDREFUSAL 13 A_REFUSED\n") == 0,
        "the same refusal is accepted once exact B is installed again (got %s)\n", reply);
}

static void test_restore_before_a_refused_is_stale(void) {
    char a_sha[65], b_sha[65], command[1024], reply[256], status[1024], expected[1024];
    reach_wait_a_refusal(a_sha, b_sha);
    guard_test_set_supervised(1);
    snprintf(command, sizeof command, "GUARDACTION %s 12 RESTORE_PREMIGRATE", SESSION);
    dispatch_once(command, reply, sizeof reply);
    dispatch_once("GUARDSTATUS", status, sizeof status);
    snprintf(expected, sizeof expected,
        "OK GUARDSTATUS 12 WAIT_A_REFUSAL %s %s B %s 569 15 2 NONE NONE ",
        SESSION, boot_nonce, b_sha);
    CHECK(strcmp(reply, "ERR STALE restore\n") == 0 &&
          strncmp(status, expected, strlen(expected)) == 0,
        "a premigrate restore before the A refusal is stale and records nothing (got %s / %s)\n",
        reply, status);
}

static void test_finalize_before_a_healthy_is_stale(void) {
    char a_sha[65], b_sha[65], command[1024], reply[256], status[1024];
    reach_wait_a_health(a_sha, b_sha);
    snprintf(command, sizeof command, "GUARDACTION %s 16 FINALIZE", SESSION);
    dispatch_once(command, reply, sizeof reply);
    dispatch_once("GUARDSTATUS", status, sizeof status);
    CHECK(strcmp(reply, "ERR STALE finalize\n") == 0 &&
          strstr(status, " 16 WAIT_A_HEALTH ") != NULL && strstr(status, "CANARY_PASSED") == NULL,
        "FINALIZE before A health is proven is stale (got %s / %s)\n", reply, status);
    snprintf(command, sizeof command,
        "GUARDHEALTH %s 16 %s A %s 568 14 OK 2 %s %s ABSENT RESTORED",
        SESSION, boot_nonce, a_sha, STATE_SHA, SETTINGS_SHA);
    dispatch_once(command, reply, sizeof reply);
    snprintf(command, sizeof command, "GUARDACTION %s 17 FINALIZE", SESSION);
    dispatch_once(command, status, sizeof status);
    CHECK(strcmp(reply, "OK GUARDHEALTH 17 A_HEALTHY\n") == 0 &&
          strcmp(status, "OK GUARDACTION 18 FINALIZED\n") == 0,
        "the same arrangement finalizes once A health is proven (got %s / %s)\n", reply, status);
}

static void test_finalize_holds_when_installed_apk_is_not_exact_a(void) {
    char a_sha[65], b_sha[65], command[1024], reply[256], status[1024];
    reach_rollback_db_prepared(a_sha, b_sha);
    int work = guard_maintenance_supervisor_tick();
    pid_t executor = -1;
    CHECK(work == GUARD_WORK_LAUNCH_A &&
          guard_maintenance_supervisor_start_work((enum guard_supervisor_work)work, &executor) == 0 &&
          guard_maintenance_supervisor_complete(GUARD_WORK_LAUNCH_A, GUARD_EXEC_REAPED, 0) == 0,
        "finalize fixture restores baseline and relaunches A\n");
    flow_sqlite_answer(14, 0);
    guard_test_set_supervised(1);
    snprintf(command, sizeof command,
        "GUARDHEALTH %s 11 %s A %s 568 14 OK 2 %s %s ABSENT BASELINE",
        SESSION, boot_nonce, a_sha, STATE_SHA, SETTINGS_SHA);
    dispatch_once(command, reply, sizeof reply);
    CHECK(strcmp(reply, "OK GUARDHEALTH 12 A_HEALTHY\n") == 0,
        "finalize fixture reaches A_HEALTHY (got %s)\n", reply);
    write_file_mode(INSTALLED_APK, "replaced-behind-guard", 21, 0600);
    snprintf(command, sizeof command, "GUARDACTION %s 12 FINALIZE", SESSION);
    dispatch_once(command, reply, sizeof reply);
    dispatch_once("GUARDSTATUS", status, sizeof status);
    CHECK(strcmp(reply, "ERR HOLD finalize\n") == 0 &&
          strstr(status, " 12 A_HEALTHY ") != NULL && strstr(status, " PM_REJECTED NONE ") != NULL,
        "FINALIZE holds when the installed package is no longer exact A (got %s / %s)\n",
        reply, status);
}

static void test_rollback_with_unknown_installed_package_is_ambiguous(void) {
    char a_sha[65], b_sha[65], reply[1024];
    const char *b_payload;
    size_t b_bytes;
    pid_t executor = -1;
    reach_submitted_b_for_pm_result(a_sha, b_sha, &b_payload, &b_bytes, &executor);
    CHECK(guard_maintenance_supervisor_complete(
            GUARD_WORK_INSTALL_B, GUARD_EXEC_REAPED, 1 << 8) == GUARD_WORK_NONE,
        "unknown-package fixture records the PM rejection\n");
    write_file_mode(INSTALLED_APK, "unknown-installed-package", 25, 0600);
    guard_maintenance_set_supervisor_owner();
    int work = guard_maintenance_supervisor_tick();
    dispatch_once("GUARDSTATUS", reply, sizeof reply);
    const char *const install_a[] = {
        "pm", "install", "-r", "-d", CUSTODY "/a.apk", NULL,
    };
    CHECK(work == GUARD_WORK_NONE && strstr(reply, " 10 AMBIGUOUS ") != NULL &&
          strstr(reply, " PACKAGE_UNKNOWN AMBIGUOUS ") != NULL &&
          sysexec_stub_count_argv("/system/bin/pm", install_a, 1) == 0,
        "rollback over an unknown installed package settles ambiguous without installing A "
        "(got %d / %s)\n", work, reply);
}

static void test_rollback_restore_refuses_unrecognised_primary(void) {
    char a_sha[65], b_sha[65], reply[1024];
    reach_rollback_db_prepared(a_sha, b_sha);
    unsigned char foreign[128];
    flow_database(foreign, 14);
    foreign[100] = 0x5a;
    write_file_mode(DB_PATH, foreign, sizeof foreign, 0600);
    int work = guard_maintenance_supervisor_tick();
    dispatch_once("GUARDSTATUS", reply, sizeof reply);
    CHECK(work == -1 && file_equals(DB_PATH, foreign, sizeof foreign) &&
          strstr(reply, " 10 ROLLBACK_DB_PREPARED ") != NULL,
        "rollback never overwrites an unrecognised live primary (got %d / %s)\n", work, reply);
}

static void test_rollback_restore_never_promotes_non_durable_copy(void) {
    char a_sha[65], b_sha[65], reply[1024];
    reach_rollback_db_prepared(a_sha, b_sha);
    unsigned char b_primary[128];
    flow_database(b_primary, 15);
    write_file_mode(DB_PATH, b_primary, sizeof b_primary, 0600);
    guard_test_set_fault(GUARD_TEST_FAULT_DB_AFTER_ASIDE);
    int work = guard_maintenance_supervisor_tick();
    guard_test_set_fault(GUARD_TEST_FAULT_NONE);
    dispatch_once("GUARDSTATUS", reply, sizeof reply);
    CHECK(work == -1 && file_equals(DB_PATH, b_primary, sizeof b_primary) &&
          access(DB_DIR "/.guard.rollback.tmp", F_OK) != 0 &&
          strstr(reply, " 10 ROLLBACK_DB_PREPARED ") != NULL,
        "a non-durable baseline copy never replaces the live primary (got %d / %s)\n",
        work, reply);
    CHECK(guard_maintenance_supervisor_tick() == GUARD_WORK_LAUNCH_A,
        "a durable retry of the same restore relaunches A\n");
}

static void test_cancel_refuses_armed_plan_and_keeps_custody(void) {
    char a_sha[65], b_sha[65], command[256], reply[256], status[1024];
    reach_prepared_at(0, a_sha, b_sha);
    snprintf(command, sizeof command, "GUARDCANCEL %s 7", SESSION);
    dispatch_once(command, reply, sizeof reply);
    dispatch_once("GUARDSTATUS", status, sizeof status);
    static const char a_payload[] = "boundary-installed-a";
    static const char b_payload[] = "boundary-candidate-b";
    CHECK(strcmp(reply, "ERR ARMED cancel\n") == 0 &&
          file_equals(CUSTODY "/a.apk", a_payload, sizeof a_payload - 1) &&
          file_equals(CUSTODY "/b.apk", b_payload, sizeof b_payload - 1) &&
          strstr(status, " 7 PREPARED ") != NULL,
        "cancel refuses an armed plan and keeps its custody (got %s / %s)\n", reply, status);
}

static void test_manifest_load_holds_on_tampered_custody(void) {
    static const char *const files[] = { "a.apk", "b.apk", "baseline.db", "settings.v2" };
    for (size_t i = 0; i < sizeof files / sizeof files[0]; i++) {
        char a_sha[65], b_sha[65], path[512], status[1024];
        reach_prepared_at(0, a_sha, b_sha);
        snprintf(path, sizeof path, CUSTODY "/%s", files[i]);
        if (strcmp(files[i], "settings.v2") == 0) {
            /* Same size and mode, different content; the fixture may not run as root. */
            CHECK(chmod(path, 0600) == 0, "make %s writable\n", files[i]);
            int fd = open(path, O_WRONLY | O_CLOEXEC);
            CHECK(fd >= 0 && pwrite(fd, "X", 1, 0) == 1, "tamper %s fixture\n", files[i]);
            if (fd >= 0) close(fd);
            CHECK(chmod(path, 0400) == 0, "restore %s mode\n", files[i]);
        } else {
            CHECK(chmod(path, 0600) == 0, "tamper %s fixture\n", files[i]);
        }
        dispatch_once("GUARDSTATUS", status, sizeof status);
        CHECK(strcmp(status, "ERR HOLD record\n") == 0,
            "manifest load holds on tampered %s (got %s)\n", files[i], status);
    }
}

static void test_cancel_refuses_inflight_capture(void) {
    setup();
    unsigned char database[128];
    flow_database(database, 14);
    char db_sha[65], a_sha[65], b_sha[65];
    write_file_mode(DB_PATH, database, sizeof database, 0600);
    prepare_exact_baseline(database, sizeof database, db_sha);
    hash_bytes(FLOW_A_PAYLOAD, sizeof FLOW_A_PAYLOAD - 1, a_sha);
    hash_bytes(FLOW_B_PAYLOAD, sizeof FLOW_B_PAYLOAD - 1, b_sha);
    define_role("A", 1, a_sha, 568, 11, 14, 14, sizeof FLOW_A_PAYLOAD - 1, 2);
    define_role("B", 2, b_sha, 569, 11, 15, 15, sizeof FLOW_B_PAYLOAD - 1, 3);
    stream_role("A", 3, a_sha, FLOW_A_PAYLOAD, sizeof FLOW_A_PAYLOAD - 1, 4);
    stream_role("B", 4, b_sha, FLOW_B_PAYLOAD, sizeof FLOW_B_PAYLOAD - 1, 5);
    stream_role("SETTINGS", 5, SETTINGS_AUTHORITY_SHA, SETTINGS_AUTHORITY,
        sizeof SETTINGS_AUTHORITY - 1, 6);
    write_file_mode(INSTALLED_APK, FLOW_A_PAYLOAD, sizeof FLOW_A_PAYLOAD - 1, 0600);
    guard_test_set_supervised(1);
    guard_test_set_fault(GUARD_TEST_FAULT_MANIFEST_FILE_SYNC);
    char command[256], cut[256], reply[256];
    snprintf(command, sizeof command, "GUARDACTION %s 6 CAPTURE_BASELINE", SESSION);
    dispatch_once(command, cut, sizeof cut);
    guard_test_set_fault(GUARD_TEST_FAULT_NONE);
    snprintf(command, sizeof command, "GUARDCANCEL %s 6", SESSION);
    dispatch_once(command, reply, sizeof reply);
    CHECK(strcmp(cut, "ERR INDETERMINATE capture\n") == 0 &&
          strcmp(reply, "ERR ARMED cancel\n") == 0 &&
          access(CUSTODY "/draft.v1", F_OK) == 0 &&
          access(CUSTODY "/a.apk", F_OK) == 0 &&
          access(CUSTODY "/capture.v1", F_OK) == 0,
        "cancel refuses a draft whose capture is in flight (got %s / %s)\n", cut, reply);
}

static void test_forward_deadline_tick_enters_rollback(void) {
    char a_sha[65], b_sha[65], reply[1024];
    reach_prepared_at(100000, a_sha, b_sha);
    guard_maintenance_set_supervisor_owner();
    guard_test_set_now_ms(520000);
    int work = guard_maintenance_supervisor_tick();
    dispatch_once("GUARDSTATUS", reply, sizeof reply);
    const char *const install_b[] = {
        "pm", "install", "-r", "-d", CUSTODY "/b.apk", NULL,
    };
    CHECK(work == GUARD_WORK_NONE && strstr(reply, " 8 ROLLBACK_REQUIRED ") != NULL &&
          strstr(reply, " FORWARD_TIMEOUT NONE ") != NULL &&
          sysexec_stub_count_argv("/system/bin/pm", install_b, 1) == 0,
        "the forward deadline turns a forward phase into rollback (got %d / %s)\n", work, reply);
    guard_test_set_now_ms(0);
}

// The first reply to an INSTALLSTREAM, from a worker thread: an admitted upload answers READY and then
// blocks on its payload, so the client end is shut afterwards and the worker ends on the short body.
static void installstream_first_reply(char *reply, size_t capacity) {
    dispatch_job job;
    pthread_t thread;
    int peer[2];
    start_dispatch(&job, &thread, peer, "INSTALLSTREAM 5");
    read_line(peer[1], reply, capacity);
    shutdown(peer[1], SHUT_WR);
    finish_dispatch(thread, peer[1]);
}

static void test_package_mutation_refused_while_guard_draft_exists(void) {
    setup();
    prepare();
    char reply[256], command[256];
    installstream_first_reply(reply, sizeof reply);
    CHECK(strcmp(reply, "BUSY\n") == 0,
        "package mutation is refused while a Guard draft exists (got %s)\n", reply);
    snprintf(command, sizeof command, "GUARDCANCEL %s 1", SESSION);
    dispatch_once(command, reply, sizeof reply);
    installstream_first_reply(reply, sizeof reply);
    CHECK(strcmp(reply, "READY\n") == 0,
        "package mutation is admitted once Guard is empty again (got %s)\n", reply);
}

static void test_health_rejects_extra_config_rows_past_declared_count(void) {
    char a_sha[65], b_sha[65], command[1024], reply[256], status[1024];
    reach_wait_b_health(a_sha, b_sha);
    sysexec_stub_clear_popen_rules();
    sysexec_stub_add_popen(
        "PRAGMA query_only=ON",
        "15\nok\n1\n2\n"
        "636F6E666967|616C706861|74657874|V6F6E65|1\n"
        "636F6E666967|62657461|74657874|V74776F|2\n"
        "636F6E666967|67616D6D61|74657874|V7468726565|3\n"
        "636F6E666967|64656C7461|74657874|V666F7572|4\n",
        0);
    snprintf(command, sizeof command,
        "GUARDHEALTH %s 9 %s B %s 569 15 OK 2 %s %s PRESENT NA",
        SESSION, boot_nonce, b_sha, STATE_SHA, SETTINGS_SHA);
    dispatch_once(command, reply, sizeof reply);
    dispatch_once("GUARDSTATUS", status, sizeof status);
    CHECK(strcmp(reply, "OK GUARDHEALTH 10 ROLLBACK_REQUIRED\n") == 0 &&
          strstr(status, " HEALTH_UNVERIFIED ") != NULL,
        "extra semantic proof rows past declared_count are rejected without overflow (got %s / %s)\n",
        reply, status);
}

static void test_health_sqlite_query_gates_non_integer_updated_at(void) {
    char a_sha[65], b_sha[65], command[1024], reply[256], status[1024];
    reach_wait_b_health(a_sha, b_sha);
    sysexec_stub_clear_popen_rules();
    sysexec_stub_add_popen(
        "CASE WHEN typeof(updated_at)='integer' THEN CAST(updated_at AS TEXT) ELSE 'X' END",
        "15\nok\n1\n2\n"
        "636F6E666967|616C706861|74657874|V6F6E65|X\n"
        "6F74686572|62657461|74657874|N|2\n",
        0);
    snprintf(command, sizeof command,
        "GUARDHEALTH %s 9 %s B %s 569 15 OK 2 %s %s PRESENT NA",
        SESSION, boot_nonce, b_sha, STATE_SHA, SETTINGS_SHA);
    dispatch_once(command, reply, sizeof reply);
    dispatch_once("GUARDSTATUS", status, sizeof status);
    CHECK(strcmp(reply, "OK GUARDHEALTH 10 ROLLBACK_REQUIRED\n") == 0 &&
          strstr(status, " HEALTH_UNVERIFIED ") != NULL,
        "non-integer updated_at sentinel is rejected by semantic proof (got %s / %s)\n",
        reply, status);

    reach_wait_b_health(a_sha, b_sha);
    sysexec_stub_clear_popen_rules();
    sysexec_stub_add_popen(
        "CASE WHEN typeof(updated_at)='integer' THEN CAST(updated_at AS TEXT) ELSE 'X' END",
        "15\nok\n1\n2\n" FLOW_ROWS,
        0);
    snprintf(command, sizeof command,
        "GUARDHEALTH %s 9 %s B %s 569 15 OK 2 %s %s PRESENT NA",
        SESSION, boot_nonce, b_sha, STATE_SHA, SETTINGS_SHA);
    dispatch_once(command, reply, sizeof reply);
    CHECK(strcmp(reply, "OK GUARDHEALTH 10 B_HEALTHY\n") == 0,
        "live_db_semantic_exact gates updated_at with typeof='integer' (got %s)\n", reply);
}

static void test_guardstream_terminal_and_drains_on_mid_upload_failure(void) {
    setup();
    prepare();
    const size_t body_len = 70000;
    char *payload = malloc(body_len);
    CHECK(payload != NULL, "allocate guardstream payload\n");
    memset(payload, 'X', body_len);
    memcpy(payload + 65536, "\nPING\nPING\nPING\n", 16);
    char a_sha[65];
    hash_bytes(payload, body_len, a_sha);
    define_role("A", 1, a_sha, 100, 14, 14, 14, body_len, 2);

    // 1. Unexpected prefetched bytes before READY are refused and close the connection.
    int peer[2];
    pthread_t thread;
    char cmd[512], reply[512];
    CHECK(socketpair(AF_UNIX, SOCK_STREAM, 0, peer) == 0, "create guardstream prefix socket\n");
    CHECK(pthread_create(&thread, NULL, guard_serve_worker, &peer[0]) == 0, "start guardstream prefix worker\n");
    snprintf(cmd, sizeof cmd, "GUARDSTREAM %s 2 A %zu %s\nPING\n", SESSION, body_len, a_sha);
    CHECK(write_all(peer[1], cmd, strlen(cmd)) == 0, "send coalesced GUARDSTREAM+PING\n");
    shutdown(peer[1], SHUT_WR);
    guard_read_all_to_eof(peer[1], reply, sizeof reply);
    pthread_join(thread, NULL);
    close(peer[1]);
    CHECK(strcmp(reply, "ERR ARGS stream\n") == 0,
          "GUARDSTREAM rejects unexpected prefetched bytes before READY and stays terminal (got '%s')\n",
          reply);

    // 2. Mid-upload ENOSPC drains remaining payload bytes and never dispatches payload verbs.
    CHECK(socketpair(AF_UNIX, SOCK_STREAM, 0, peer) == 0, "create guardstream fault socket\n");
    fail_guard_upload_write_active = 1;
    fail_guard_upload_write_remaining = 4;
    CHECK(pthread_create(&thread, NULL, guard_serve_worker, &peer[0]) == 0, "start guardstream fault worker\n");
    snprintf(cmd, sizeof cmd, "GUARDSTREAM %s 2 A %zu %s\n", SESSION, body_len, a_sha);
    CHECK(write_all(peer[1], cmd, strlen(cmd)) == 0, "send GUARDSTREAM header\n");
    read_line(peer[1], reply, sizeof reply);
    CHECK(strcmp(reply, "READY\n") == 0, "GUARDSTREAM replies READY before body (got '%s')\n", reply);
    CHECK(write_all(peer[1], payload, body_len) == 0, "send >64 KiB verb-like GUARDSTREAM payload\n");
    free(payload);
    shutdown(peer[1], SHUT_WR);
    guard_read_all_to_eof(peer[1], reply, sizeof reply);
    pthread_join(thread, NULL);
    close(peer[1]);
    fail_guard_upload_write_active = 0;
    CHECK(strcmp(reply, "ERR STREAM custody\n") == 0,
          "mid-upload GUARDSTREAM failure replies only ERR STREAM custody and never dispatches payload verbs (got '%s')\n",
          reply);

    // 3. Mid-upload ENOSPC on a 512 KiB upload drains so the client finishes writing without EPIPE.
    setup();
    prepare();
    const size_t large_len = 524288;
    char *large = malloc(large_len);
    CHECK(large != NULL, "allocate 512 KiB guardstream payload\n");
    memset(large, 'Y', large_len);
    hash_bytes(large, large_len, a_sha);
    define_role("A", 1, a_sha, 100, 14, 14, 14, large_len, 2);
    CHECK(socketpair(AF_UNIX, SOCK_STREAM, 0, peer) == 0, "create large guardstream socket\n");
    fail_guard_upload_write_active = 1;
    fail_guard_upload_write_remaining = 4;
    CHECK(pthread_create(&thread, NULL, guard_serve_worker, &peer[0]) == 0, "start large guardstream worker\n");
    snprintf(cmd, sizeof cmd, "GUARDSTREAM %s 2 A %zu %s\n", SESSION, large_len, a_sha);
    CHECK(write_all(peer[1], cmd, strlen(cmd)) == 0, "send large GUARDSTREAM header\n");
    read_line(peer[1], reply, sizeof reply);
    CHECK(strcmp(reply, "READY\n") == 0, "large GUARDSTREAM replies READY (got '%s')\n", reply);
    int wrote_all = write_all(peer[1], large, large_len) == 0;
    free(large);
    shutdown(peer[1], SHUT_WR);
    guard_read_all_to_eof(peer[1], reply, sizeof reply);
    pthread_join(thread, NULL);
    close(peer[1]);
    fail_guard_upload_write_active = 0;
    CHECK(wrote_all && strcmp(reply, "ERR STREAM custody\n") == 0,
          "mid-upload GUARDSTREAM drains 512 KiB payload so client finishes writing and reads ERR STREAM custody (wrote=%d got='%s')\n",
          wrote_all, reply);
}

static void test_idle_supervisor_tick_performs_no_storage_writes(void) {
    setup();
    guard_maintenance_set_supervisor_owner();
    struct stat st;
    CHECK(stat(CUSTODY, &st) == 0 && S_ISDIR(st.st_mode) && (st.st_mode & 07777) == 0700,
          "initialized Guard custody directory starts at mode 0700\n");

    // 1. Repeated idle supervisor ticks and GUARDSTATUS polls do no fchmod, fsync, or mkdir.
    reset_idle_io_probe(1);
    for (int i = 0; i < 3; i++) {
        CHECK(guard_maintenance_supervisor_tick() == GUARD_WORK_NONE,
              "idle supervisor tick %d returns GUARD_WORK_NONE\n", i);
    }
    idle_io_probe_active = 0;
    CHECK(idle_fchmod_calls == 0 && idle_chmod_calls == 0 &&
          idle_fsync_calls == 0 && idle_fdatasync_calls == 0 &&
          idle_mkdir_calls == 0 && idle_mkdirat_calls == 0,
          "idle supervisor ticks make no storage mutations (fchmod=%u chmod=%u fsync=%u fdatasync=%u mkdir=%u mkdirat=%u)\n",
          idle_fchmod_calls, idle_chmod_calls, idle_fsync_calls,
          idle_fdatasync_calls, idle_mkdir_calls, idle_mkdirat_calls);

    char reply[256];
    reset_idle_io_probe(1);
    dispatch_once("GUARDSTATUS", reply, sizeof reply);
    idle_io_probe_active = 0;
    CHECK(strcmp(reply,
          "OK GUARDSTATUS 0 EMPTY NONE NONE NONE NONE 0 0 0 NONE NONE 0 0\n") == 0 &&
          idle_fchmod_calls == 0 && idle_chmod_calls == 0 &&
          idle_fsync_calls == 0 && idle_fdatasync_calls == 0 &&
          idle_mkdir_calls == 0 && idle_mkdirat_calls == 0,
          "idle GUARDSTATUS reports EMPTY with no storage mutations (got '%s', fchmod=%u fsync=%u mkdirat=%u)\n",
          reply, idle_fchmod_calls, idle_fsync_calls, idle_mkdirat_calls);

    // 2. A drifted directory mode (ordinary or special bits) is still corrected and synced once,
    // and the following idle tick is quiet again.
    const mode_t bad_modes[] = { 0755, 02700 };
    for (size_t i = 0; i < sizeof bad_modes / sizeof bad_modes[0]; i++) {
        CHECK(chmod(CUSTODY, bad_modes[i]) == 0, "set wrong custody mode %04o\n",
              (unsigned)bad_modes[i]);
        reset_idle_io_probe(1);
        CHECK(guard_maintenance_supervisor_tick() == GUARD_WORK_NONE,
              "tick with drifted mode %04o still succeeds\n", (unsigned)bad_modes[i]);
        idle_io_probe_active = 0;
        CHECK(stat(CUSTODY, &st) == 0 && (st.st_mode & 07777) == 0700 &&
              idle_fchmod_calls == 1 && idle_fsync_calls == 1 &&
              idle_mkdir_calls == 0 && idle_mkdirat_calls == 0,
              "drifted mode %04o is corrected to 0700 once (mode=%04o fchmod=%u fsync=%u mkdir=%u mkdirat=%u)\n",
              (unsigned)bad_modes[i], (unsigned)(st.st_mode & 07777),
              idle_fchmod_calls, idle_fsync_calls, idle_mkdir_calls, idle_mkdirat_calls);

        reset_idle_io_probe(1);
        CHECK(guard_maintenance_supervisor_tick() == GUARD_WORK_NONE,
              "post-repair idle tick returns GUARD_WORK_NONE\n");
        idle_io_probe_active = 0;
        CHECK(idle_fchmod_calls == 0 && idle_chmod_calls == 0 &&
              idle_fsync_calls == 0 && idle_fdatasync_calls == 0 &&
              idle_mkdir_calls == 0 && idle_mkdirat_calls == 0,
              "post-repair idle tick stays quiet (fchmod=%u fsync=%u mkdirat=%u)\n",
              idle_fchmod_calls, idle_fsync_calls, idle_mkdirat_calls);
    }

    // 2b. If fchmod fails while repairing a drifted directory mode, fail closed.
    CHECK(chmod(CUSTODY, 0755) == 0, "set drifted mode for fchmod-failure check\n");
    fail_next_fchmod = 1;
    CHECK(guard_maintenance_supervisor_tick() == -1,
          "drifted mode refuses tick when fchmod fails\n");
    fail_next_fchmod = 0;
    CHECK(guard_maintenance_supervisor_tick() == GUARD_WORK_NONE &&
          stat(CUSTODY, &st) == 0 && (st.st_mode & 07777) == 0700,
          "subsequent tick repairs drifted mode once fchmod succeeds\n");

    // 3. Missing custody directory is still created with 0700, while symlink and non-directory
    // substitutions are still refused without calling mkdirat, fchmod, or fsync.
    guard_test_reset();
    CHECK(unlink(CUSTODY "/.owner.lock") == 0 && rmdir(CUSTODY) == 0,
          "remove custody directory for missing-dir check\n");
    reset_idle_io_probe(1);
    CHECK(guard_maintenance_init() == 0, "init creates missing custody directory\n");
    idle_io_probe_active = 0;
    CHECK(stat(CUSTODY, &st) == 0 && S_ISDIR(st.st_mode) && (st.st_mode & 07777) == 0700 &&
          idle_mkdirat_calls == 1 && idle_fsync_calls >= 1,
          "missing custody dir created at 0700 and synced (mode=%04o mkdirat=%u fsync=%u)\n",
          (unsigned)(st.st_mode & 07777), idle_mkdirat_calls, idle_fsync_calls);

    guard_test_reset();
    CHECK(unlink(CUSTODY "/.owner.lock") == 0 && rmdir(CUSTODY) == 0 &&
          symlink(HAPANELD_TEST_TMP, CUSTODY) == 0,
          "replace custody directory with symlink\n");
    reset_idle_io_probe(1);
    CHECK(guard_maintenance_init() != 0, "symlink custody path is refused\n");
    idle_io_probe_active = 0;
    CHECK(idle_mkdir_calls == 0 && idle_mkdirat_calls == 0 &&
          idle_fchmod_calls == 0 && idle_fsync_calls == 0,
          "symlink refusal makes no mutations (mkdirat=%u fchmod=%u fsync=%u)\n",
          idle_mkdirat_calls, idle_fchmod_calls, idle_fsync_calls);
    CHECK(unlink(CUSTODY) == 0, "remove symlink custody fixture\n");

    write_file_mode(CUSTODY, "x", 1, 0600);
    reset_idle_io_probe(1);
    CHECK(guard_maintenance_init() != 0, "regular-file custody path is refused\n");
    idle_io_probe_active = 0;
    CHECK(idle_mkdir_calls == 0 && idle_mkdirat_calls == 0 &&
          idle_fchmod_calls == 0 && idle_fsync_calls == 0,
          "non-directory refusal makes no mutations (mkdirat=%u fchmod=%u fsync=%u)\n",
          idle_mkdirat_calls, idle_fchmod_calls, idle_fsync_calls);
    CHECK(unlink(CUSTODY) == 0, "remove regular-file custody fixture\n");
}

static void reach_retiring_orphan_journal(void) {
    char a_sha[65], b_sha[65], command[1024], reply[4096], evidence_sha[65];
    reach_wait_a_health(a_sha, b_sha);
    snprintf(command, sizeof command,
        "GUARDHEALTH %s 16 %s A %s 568 14 OK 2 %s %s ABSENT RESTORED",
        SESSION, boot_nonce, a_sha, STATE_SHA, SETTINGS_SHA);
    dispatch_once(command, reply, sizeof reply);
    CHECK(strcmp(reply, "OK GUARDHEALTH 17 A_HEALTHY\n") == 0,
        "retire fixture proves A healthy (got %s)\n", reply);
    snprintf(command, sizeof command, "GUARDACTION %s 17 FINALIZE", SESSION);
    dispatch_once(command, reply, sizeof reply);
    CHECK(strcmp(reply, "OK GUARDACTION 18 FINALIZED\n") == 0,
        "retire fixture finalizes (got %s)\n", reply);
    snprintf(command, sizeof command, "GUARDEVIDENCE %s", SESSION);
    dispatch_once(command, reply, sizeof reply);
    CHECK(strncmp(reply, "OK GUARDEVIDENCE 1\n", 19) == 0,
        "retire fixture reads evidence (got %s)\n", reply);
    hash_bytes(reply, strlen(reply), evidence_sha);
    guard_test_set_fault(GUARD_TEST_FAULT_RETIRE_AFTER_MANIFEST);
    snprintf(command, sizeof command, "GUARDRETIRE TERMINAL %s 18 %s", SESSION, evidence_sha);
    dispatch_once(command, reply, sizeof reply);
    guard_test_set_fault(GUARD_TEST_FAULT_NONE);
    CHECK(strcmp(reply, "ERR INDETERMINATE retirement\n") == 0 &&
          access(CUSTODY "/manifest.v1", F_OK) != 0 &&
          access(CUSTODY "/journal.v1", F_OK) == 0,
        "retire fixture leaves retiring orphan journal (got %s)\n", reply);
}

static void run_forked_worker_status(int fail_sync, char *reply_out, size_t capacity) {
    int pipe_fd[2];
    CHECK(pipe(pipe_fd) == 0, "create worker status pipe\n");
    pid_t child = fork();
    CHECK(child >= 0, "fork worker for GUARDSTATUS\n");
    if (child == 0) {
        close(pipe_fd[0]);
        fail_custody_dir_fsync = fail_sync;
        fail_custody_dir_fsync_when_absent = NULL;
        char local_reply[256];
        dispatch_once("GUARDSTATUS", local_reply, sizeof local_reply);
        (void)write_all(pipe_fd[1], local_reply, strlen(local_reply));
        close(pipe_fd[1]);
        _exit(0);
    }
    close(pipe_fd[1]);
    guard_read_all_to_eof(pipe_fd[0], reply_out, capacity);
    close(pipe_fd[0]);
    int status = 0;
    CHECK(waitpid(child, &status, 0) == child && WIFEXITED(status) && WEXITSTATUS(status) == 0,
        "forked worker GUARDSTATUS exited cleanly\n");
}

static void test_cross_process_empty_sync_durability(void) {
    // 1. Supervisor unlinks orphan journal.v1 and fails fsync(dir); an already-forked socket
    // worker must still refuse EMPTY until fsync(dir) succeeds, after which idle ticks stay quiet.
    reach_retiring_orphan_journal();
    guard_maintenance_set_supervisor_owner();
    int p2c[2], c2p[2];
    CHECK(pipe(p2c) == 0 && pipe(c2p) == 0, "create supervisor/worker sync pipes\n");
    pid_t worker = fork();
    CHECK(worker >= 0, "fork persistent worker before supervisor journal unlink\n");
    if (worker == 0) {
        close(p2c[1]);
        close(c2p[0]);
        char go = 0;
        if (read(p2c[0], &go, 1) != 1) _exit(2);
        char first[256], second[256];
        fail_custody_dir_fsync = 1;
        dispatch_once("GUARDSTATUS", first, sizeof first);
        fail_custody_dir_fsync = 0;
        dispatch_once("GUARDSTATUS", second, sizeof second);
        (void)write_all(c2p[1], first, strlen(first));
        (void)write_all(c2p[1], "\x1e", 1);
        (void)write_all(c2p[1], second, strlen(second));
        close(p2c[0]);
        close(c2p[1]);
        _exit(0);
    }
    close(p2c[0]);
    close(c2p[1]);
    fail_custody_dir_fsync = 1;
    CHECK(guard_maintenance_supervisor_tick() == -1 &&
          access(CUSTODY "/journal.v1", F_OK) != 0,
        "supervisor tick fails closed when fsync fails after unlinking orphan journal\n");
    fail_custody_dir_fsync = 0;
    CHECK(write_all(p2c[1], "G", 1) == 0, "signal forked worker to check GUARDSTATUS\n");
    close(p2c[1]);
    char combined[512];
    guard_read_all_to_eof(c2p[0], combined, sizeof combined);
    close(c2p[0]);
    int status = 0;
    CHECK(waitpid(worker, &status, 0) == worker && WIFEXITED(status) && WEXITSTATUS(status) == 0,
        "persistent worker completed cross-process GUARDSTATUS checks\n");
    char *sep = strchr(combined, '\x1e');
    CHECK(sep != NULL, "worker returned both GUARDSTATUS replies\n");
    if (sep) {
        *sep = '\0';
        CHECK(strcmp(combined, "ERR HOLD retirement\n") == 0,
            "forked worker refuses false EMPTY while supervisor unlink fsync fails (got '%s')\n",
            combined);
        CHECK(strcmp(sep + 1,
              "OK GUARDSTATUS 0 EMPTY NONE NONE NONE NONE 0 0 0 NONE NONE 0 0\n") == 0,
            "forked worker reports EMPTY once fsync recovers (got '%s')\n", sep + 1);
    }
    reset_idle_io_probe(1);
    CHECK(guard_maintenance_supervisor_tick() == GUARD_WORK_NONE,
        "idle supervisor tick after cross-process recovery returns GUARD_WORK_NONE\n");
    idle_io_probe_active = 0;
    CHECK(idle_fchmod_calls == 0 && idle_fsync_calls == 0 && idle_mkdirat_calls == 0,
        "idle supervisor tick stays quiet after cross-process sync recovery (fchmod=%u fsync=%u mkdirat=%u)\n",
        idle_fchmod_calls, idle_fsync_calls, idle_mkdirat_calls);

    // 2. Worker dies right after unlinking journal.v1 before fsync(dir); respawned worker
    // inheriting guard_initialized=1 via fork must still fsync(dir) in guard_maintenance_init().
    reach_retiring_orphan_journal();
    guard_maintenance_set_supervisor_owner();
    pid_t doomed = fork();
    CHECK(doomed >= 0, "fork doomed worker for unlink crash\n");
    if (doomed == 0) {
        guard_test_set_fault(GUARD_TEST_FAULT_RETIRE_JOURNAL_UNLINKED);
        char ignored[256];
        dispatch_once("GUARDSTATUS", ignored, sizeof ignored);
        _exit(0);
    }
    CHECK(waitpid(doomed, &status, 0) == doomed && WIFEXITED(status) && WEXITSTATUS(status) == 0 &&
          access(CUSTODY "/journal.v1", F_OK) != 0,
        "doomed worker exited after unlinking journal.v1 without fsync\n");
    pid_t respawn = fork();
    CHECK(respawn >= 0, "fork respawned worker inheriting initialized state\n");
    if (respawn == 0) {
        fail_custody_dir_fsync = 1;
        int failed_init = guard_maintenance_init();
        fail_custody_dir_fsync = 0;
        int ok_init = guard_maintenance_init();
        _exit(failed_init != 0 && ok_init == 0 ? 0 : 1);
    }
    CHECK(waitpid(respawn, &status, 0) == respawn && WIFEXITED(status) && WEXITSTATUS(status) == 0,
        "respawned worker refuses init while dir fsync fails and succeeds once durable\n");

    // 3a. Final cancel marker unlink in finish_cancel_locked: if fsync(dir) fails after
    // unlinking capture.v1, a forked worker must refuse EMPTY until fsync(dir) succeeds.
    setup();
    prepare();
    guard_maintenance_set_supervisor_owner();
    char cmd[256], reply[256];
    snprintf(cmd, sizeof cmd, "GUARDCANCEL %s 1", SESSION);
    fail_custody_dir_fsync_when_absent = CUSTODY "/capture.v1";
    dispatch_once(cmd, reply, sizeof reply);
    fail_custody_dir_fsync_when_absent = NULL;
    CHECK(strcmp(reply, "ERR INDETERMINATE cancel\n") == 0 &&
          access(CUSTODY "/capture.v1", F_OK) != 0,
        "GUARDCANCEL reports INDETERMINATE when final capture.v1 fsync fails (got '%s')\n", reply);
    run_forked_worker_status(1, reply, sizeof reply);
    CHECK(strcmp(reply, "ERR HOLD retirement\n") == 0,
        "forked worker refuses false EMPTY after unsynced finish_cancel_locked unlink (got '%s')\n",
        reply);
    run_forked_worker_status(0, reply, sizeof reply);
    CHECK(strcmp(reply,
          "OK GUARDSTATUS 0 EMPTY NONE NONE NONE NONE 0 0 0 NONE NONE 0 0\n") == 0,
        "forked worker reports EMPTY once cancel fsync recovers (got '%s')\n", reply);

    // 3b. Final cancel marker unlink in reconcile_orphaned_cancel_at: if fsync(dir) fails after
    // unlinking an orphaned capture.v1, a forked worker must refuse EMPTY until fsync succeeds.
    setup();
    prepare();
    guard_maintenance_set_supervisor_owner();
    guard_test_set_fault(GUARD_TEST_FAULT_CANCEL_AFTER_DRAFT);
    snprintf(cmd, sizeof cmd, "GUARDCANCEL %s 1", SESSION);
    dispatch_once(cmd, reply, sizeof reply);
    guard_test_set_fault(GUARD_TEST_FAULT_NONE);
    CHECK(strcmp(reply, "ERR INDETERMINATE cancel\n") == 0 &&
          access(CUSTODY "/draft.v1", F_OK) != 0 &&
          access(CUSTODY "/capture.v1", F_OK) == 0,
        "cancel after draft cut leaves orphaned capture.v1 (got '%s')\n", reply);
    fail_custody_dir_fsync = 1;
    CHECK(guard_maintenance_supervisor_tick() == -1 &&
          access(CUSTODY "/capture.v1", F_OK) != 0,
        "reconcile_orphaned_cancel_at fails closed when fsync fails after capture.v1 unlink\n");
    fail_custody_dir_fsync = 0;
    run_forked_worker_status(1, reply, sizeof reply);
    CHECK(strcmp(reply, "ERR HOLD retirement\n") == 0,
        "forked worker refuses false EMPTY after unsynced orphaned cancel unlink (got '%s')\n",
        reply);
    run_forked_worker_status(0, reply, sizeof reply);
    CHECK(strcmp(reply,
          "OK GUARDSTATUS 0 EMPTY NONE NONE NONE NONE 0 0 0 NONE NONE 0 0\n") == 0,
        "forked worker reports EMPTY once orphaned cancel fsync recovers (got '%s')\n", reply);
    reset_idle_io_probe(1);
    CHECK(guard_maintenance_supervisor_tick() == GUARD_WORK_NONE,
        "idle supervisor tick after cancel recovery returns GUARD_WORK_NONE\n");
    idle_io_probe_active = 0;
    CHECK(idle_fchmod_calls == 0 && idle_fsync_calls == 0 && idle_mkdirat_calls == 0,
        "idle supervisor tick stays quiet after cancel recovery (fchmod=%u fsync=%u mkdirat=%u)\n",
        idle_fchmod_calls, idle_fsync_calls, idle_mkdirat_calls);

    // 4. Restart with EIO after journal unlink cut: init refuses, and GUARDSTATUS must keep
    // holding (syncing dir) until fsync succeeds, then subsequent GUARDSTATUS stays quiet.
    reach_retiring_orphan_journal();
    guard_test_set_fault(GUARD_TEST_FAULT_RETIRE_JOURNAL_UNLINKED);
    dispatch_once("GUARDSTATUS", reply, sizeof reply);
    guard_test_set_fault(GUARD_TEST_FAULT_NONE);
    CHECK(access(CUSTODY "/journal.v1", F_OK) != 0,
        "journal absent after unlink cut before restart EIO\n");
    guard_test_drop_runtime();
    guard_maintenance_set_supervised(0);
    fail_custody_dir_fsync = 1;
    reset_idle_io_probe(1);
    int init_rc = guard_maintenance_init();
    idle_io_probe_active = 0;
    CHECK(init_rc != 0 && idle_fsync_calls == 1,
        "startup init refuses when dir fsync fails (rc=%d fsync=%u)\n", init_rc, idle_fsync_calls);
    reset_idle_io_probe(1);
    dispatch_once("GUARDSTATUS", reply, sizeof reply);
    idle_io_probe_active = 0;
    CHECK(strcmp(reply, "ERR HOLD retirement\n") == 0 && idle_fsync_calls == 1,
        "GUARDSTATUS holds while startup fsync still fails (fsync=%u got '%s')\n",
        idle_fsync_calls, reply);
    fail_custody_dir_fsync = 0;
    reset_idle_io_probe(1);
    dispatch_once("GUARDSTATUS", reply, sizeof reply);
    idle_io_probe_active = 0;
    CHECK(strcmp(reply,
          "OK GUARDSTATUS 0 EMPTY NONE NONE NONE NONE 0 0 0 NONE NONE 0 0\n") == 0 &&
          idle_fsync_calls == 1,
        "GUARDSTATUS syncs once and reports EMPTY when startup EIO lifts (fsync=%u got '%s')\n",
        idle_fsync_calls, reply);
    reset_idle_io_probe(1);
    dispatch_once("GUARDSTATUS", reply, sizeof reply);
    idle_io_probe_active = 0;
    CHECK(idle_fsync_calls == 0,
        "post-startup-recovery GUARDSTATUS stays quiet (fsync=%u)\n", idle_fsync_calls);

    // 5. Mode repair under EIO: fchmod mutates in-memory mode to 0700 then fsync(dir) fails;
    // subsequent GUARDSTATUS (including in a forked worker) must still sync and hold until EIO clears.
    setup();
    guard_maintenance_set_supervisor_owner();
    CHECK(chmod(CUSTODY, 0755) == 0, "set drifted mode before repair EIO check\n");
    fail_custody_dir_fsync = 1;
    reset_idle_io_probe(1);
    int tick_rc = guard_maintenance_supervisor_tick();
    idle_io_probe_active = 0;
    CHECK(tick_rc == -1 && idle_fchmod_calls == 1 && idle_fsync_calls == 1,
        "mode repair under EIO fails closed after fchmod (rc=%d fchmod=%u fsync=%u)\n",
        tick_rc, idle_fchmod_calls, idle_fsync_calls);
    reset_idle_io_probe(1);
    dispatch_once("GUARDSTATUS", reply, sizeof reply);
    idle_io_probe_active = 0;
    CHECK(strcmp(reply, "ERR HOLD retirement\n") == 0 && idle_fsync_calls == 1,
        "GUARDSTATUS holds while mode-repair fsync still fails (fsync=%u got '%s')\n",
        idle_fsync_calls, reply);
    run_forked_worker_status(1, reply, sizeof reply);
    CHECK(strcmp(reply, "ERR HOLD retirement\n") == 0,
        "forked worker holds while mode-repair fsync still fails (got '%s')\n", reply);
    fail_custody_dir_fsync = 0;
    run_forked_worker_status(0, reply, sizeof reply);
    CHECK(strcmp(reply,
          "OK GUARDSTATUS 0 EMPTY NONE NONE NONE NONE 0 0 0 NONE NONE 0 0\n") == 0,
        "forked worker reports EMPTY once mode-repair EIO lifts (got '%s')\n", reply);
    reset_idle_io_probe(1);
    CHECK(guard_maintenance_supervisor_tick() == GUARD_WORK_NONE,
        "idle tick after mode-repair EIO recovery returns GUARD_WORK_NONE\n");
    idle_io_probe_active = 0;
    CHECK(idle_fchmod_calls == 0 && idle_fsync_calls == 0 && idle_mkdirat_calls == 0,
        "idle tick stays quiet after mode-repair EIO recovery (fchmod=%u fsync=%u mkdirat=%u)\n",
        idle_fchmod_calls, idle_fsync_calls, idle_mkdirat_calls);

    // 6. Replacement abort unlink under EIO: parent_abort unlinks replacement.v1 and fails
    // fsync(dir); forked worker GUARDSTATUS must hold until fsync succeeds, then stay quiet.
    setup();
    static const char old_helper[] = "old-app-helper-binary";
    static const char new_helper[] = "new-app-helper-binary";
    char new_sha[65];
    write_file_mode(HELPER_LIVE, old_helper, sizeof old_helper - 1, 0700);
    write_file_mode(HELPER_STAGE, new_helper, sizeof new_helper - 1, 0700);
    hash_bytes(new_helper, sizeof new_helper - 1, new_sha);
    guard_maintenance_set_supervisor_owner();
    int rpeer[2];
    CHECK(socketpair(AF_UNIX, SOCK_STREAM, 0, rpeer) == 0, "create replacement abort socket\n");
    pid_t rworker = fork();
    CHECK(rworker >= 0, "fork worker for GUARDRETIRE APP fixture\n");
    if (rworker == 0) {
        close(rpeer[1]);
        char rcmd[512];
        snprintf(rcmd, sizeof rcmd, "GUARDRETIRE APP %s %s %s",
            REPLACEMENT_NONCE, new_sha, REPLACEMENT_BUILD);
        conn_ctx ctx = { .fd = rpeer[0], .subscribed = 0, .caller = test_caller };
        dispatch(&ctx, rcmd);
        _exit(99);
    }
    close(rpeer[0]);
    read_line(rpeer[1], reply, sizeof reply);
    close(rpeer[1]);
    CHECK(waitpid(rworker, &status, 0) == rworker && WIFEXITED(status) &&
          WEXITSTATUS(status) == GUARD_REPLACEMENT_EXIT &&
          strcmp(reply, "OK GUARDRETIRE 1 REQUESTED\n") == 0,
        "replacement abort fixture records REQUESTED journal (got '%s')\n", reply);
    fail_custody_dir_fsync = 1;
    CHECK(guard_maintenance_replacement_parent_abort(REPLACEMENT_NONCE) != 0 &&
          access(CUSTODY "/replacement.v1", F_OK) != 0,
        "parent_abort fails closed when fsync fails after unlinking replacement.v1\n");
    fail_custody_dir_fsync = 0;
    run_forked_worker_status(1, reply, sizeof reply);
    CHECK(strcmp(reply, "ERR HOLD retirement\n") == 0,
        "forked worker holds after unsynced replacement parent_abort unlink (got '%s')\n", reply);
    run_forked_worker_status(0, reply, sizeof reply);
    CHECK(strcmp(reply,
          "OK GUARDSTATUS 0 EMPTY NONE NONE NONE NONE 0 0 0 NONE NONE 0 0\n") == 0,
        "forked worker reports EMPTY once replacement abort EIO lifts (got '%s')\n", reply);
    reset_idle_io_probe(1);
    CHECK(guard_maintenance_supervisor_tick() == GUARD_WORK_NONE,
        "idle tick after replacement abort recovery returns GUARD_WORK_NONE\n");
    idle_io_probe_active = 0;
    CHECK(idle_fchmod_calls == 0 && idle_fsync_calls == 0 && idle_mkdirat_calls == 0,
        "idle tick stays quiet after replacement abort recovery (fchmod=%u fsync=%u mkdirat=%u)\n",
        idle_fchmod_calls, idle_fsync_calls, idle_mkdirat_calls);

    // 7. Mode repair in open_guard_dir() must hold flock(dir, LOCK_EX) before syncing and
    // touching the shared pending flag, so the supervisor cannot unlink journal.v1 and fail
    // fsync while a worker is paused between repair fsync and clearing pending.
    reach_retiring_orphan_journal();
    guard_maintenance_set_supervisor_owner();
    CHECK(chmod(CUSTODY, 0755) == 0, "set drifted mode before concurrent repair race check\n");
    int race_pipe[2];
    CHECK(pipe(race_pipe) == 0, "create repair race reply pipe\n");
    pid_t repair_worker = fork();
    CHECK(repair_worker >= 0, "fork worker for mode-repair lock ordering check\n");
    if (repair_worker == 0) {
        close(race_pipe[0]);
        char local_reply[256];
        pause_after_custody_dir_fsync = 1;
        dispatch_once("GUARDSTATUS", local_reply, sizeof local_reply);
        (void)write_all(race_pipe[1], local_reply, strlen(local_reply));
        close(race_pipe[1]);
        _exit(0);
    }
    close(race_pipe[1]);
    CHECK(waitpid(repair_worker, &status, WUNTRACED) == repair_worker && WIFSTOPPED(status),
        "repair worker stopped right after repair fsync(dir)\n");
    int probe_dir = open(CUSTODY, O_RDONLY | O_DIRECTORY | O_NOFOLLOW | O_CLOEXEC);
    CHECK(probe_dir >= 0, "open custody dir to probe flock during repair\n");
    errno = 0;
    int probe_locked = probe_dir >= 0 ? flock(probe_dir, LOCK_EX | LOCK_NB) : -1;
    int probe_err = errno;
    if (probe_dir >= 0) close(probe_dir);
    CHECK(probe_locked != 0 && (probe_err == EWOULDBLOCK || probe_err == EAGAIN),
        "open_guard_dir holds flock(LOCK_EX) during mode repair (flock_rc=%d errno=%d)\n",
        probe_locked, probe_err);
    if (probe_locked == 0) {
        /* Reproduces the unlocked repair window: supervisor unlinks journal under EIO
         * while worker is paused before clearing pending. */
        fail_custody_dir_fsync = 1;
        (void)guard_maintenance_supervisor_tick();
        fail_custody_dir_fsync = 0;
    }
    CHECK(kill(repair_worker, SIGCONT) == 0, "resume repair worker\n");
    guard_read_all_to_eof(race_pipe[0], reply, sizeof reply);
    close(race_pipe[0]);
    CHECK(waitpid(repair_worker, &status, 0) == repair_worker &&
          WIFEXITED(status) && WEXITSTATUS(status) == 0,
        "repair worker finished cleanly\n");
    CHECK(strcmp(reply, "ERR HOLD retirement\n") == 0,
        "worker refuses false EMPTY when EIO hits after mode repair (got '%s')\n", reply);
    fail_custody_dir_fsync = 1;
    CHECK(guard_maintenance_supervisor_tick() == -1,
        "supervisor still holds while EIO persists after repair race check\n");
    fail_custody_dir_fsync = 0;
    run_forked_worker_status(0, reply, sizeof reply);
    CHECK(strcmp(reply,
          "OK GUARDSTATUS 0 EMPTY NONE NONE NONE NONE 0 0 0 NONE NONE 0 0\n") == 0,
        "worker reports EMPTY once EIO lifts after repair race check (got '%s')\n", reply);
    reset_idle_io_probe(1);
    CHECK(guard_maintenance_supervisor_tick() == GUARD_WORK_NONE,
        "idle tick after repair race recovery returns GUARD_WORK_NONE\n");
    idle_io_probe_active = 0;
    CHECK(idle_fchmod_calls == 0 && idle_fsync_calls == 0 && idle_mkdirat_calls == 0,
        "idle tick stays quiet after repair race recovery (fchmod=%u fsync=%u mkdirat=%u)\n",
        idle_fchmod_calls, idle_fsync_calls, idle_mkdirat_calls);

    // 8. Reverse ordering: supervisor unlinks journal.v1 and fails fsync(dir) first (pending=1),
    // mode drifts to 0755, worker's mode-repair fsync succeeds once then EIO resumes before
    // retirement check; worker must preserve pending=1 and still refuse EMPTY.
    reach_retiring_orphan_journal();
    guard_maintenance_set_supervisor_owner();
    fail_custody_dir_fsync = 1;
    CHECK(guard_maintenance_supervisor_tick() == -1 &&
          access(CUSTODY "/journal.v1", F_OK) != 0,
        "supervisor unlinks orphan journal and fails fsync before drifted-mode worker check\n");
    fail_custody_dir_fsync = 0;
    CHECK(chmod(CUSTODY, 0755) == 0, "drift mode after supervisor failed journal fsync\n");
    int rev_pipe[2];
    CHECK(pipe(rev_pipe) == 0, "create reverse-order worker pipe\n");
    pid_t rev_worker = fork();
    CHECK(rev_worker >= 0, "fork worker for preserved-pending mode repair check\n");
    if (rev_worker == 0) {
        close(rev_pipe[0]);
        char local_reply[256];
        allow_one_custody_dir_fsync = 1;
        fail_custody_dir_fsync = 1;
        dispatch_once("GUARDSTATUS", local_reply, sizeof local_reply);
        (void)write_all(rev_pipe[1], local_reply, strlen(local_reply));
        close(rev_pipe[1]);
        _exit(0);
    }
    close(rev_pipe[1]);
    guard_read_all_to_eof(rev_pipe[0], reply, sizeof reply);
    close(rev_pipe[0]);
    CHECK(waitpid(rev_worker, &status, 0) == rev_worker &&
          WIFEXITED(status) && WEXITSTATUS(status) == 0 &&
          strcmp(reply, "ERR HOLD retirement\n") == 0,
        "worker preserves pending sync across mode repair when prior unlink failed (got '%s')\n",
        reply);
    run_forked_worker_status(0, reply, sizeof reply);
    CHECK(strcmp(reply,
          "OK GUARDSTATUS 0 EMPTY NONE NONE NONE NONE 0 0 0 NONE NONE 0 0\n") == 0,
        "worker recovers EMPTY after reverse-order repair check (got '%s')\n", reply);

    // 9. Failed atomic_write_at() on an empty directory (creates and unlinks .draft.v1.tmp
    // without fsync(dir)) must leave empty-dir sync pending so GUARDSTATUS refuses false EMPTY.
    setup();
    guard_maintenance_set_supervisor_owner();
    int prep_pipe[2];
    CHECK(pipe(prep_pipe) == 0, "create failed-prepare reply pipe\n");
    pid_t prep_worker = fork();
    CHECK(prep_worker >= 0, "fork worker for failed GUARDPREPARE check\n");
    if (prep_worker == 0) {
        close(prep_pipe[0]);
        char prep_cmd[512], local_reply[256];
        guard_test_set_supervised(1);
        prepare_command(prep_cmd);
        guard_test_set_fault(GUARD_TEST_FAULT_DRAFT_FILE_SYNC);
        dispatch_once(prep_cmd, local_reply, sizeof local_reply);
        guard_test_set_fault(GUARD_TEST_FAULT_NONE);
        (void)write_all(prep_pipe[1], local_reply, strlen(local_reply));
        close(prep_pipe[1]);
        _exit(0);
    }
    close(prep_pipe[1]);
    guard_read_all_to_eof(prep_pipe[0], reply, sizeof reply);
    close(prep_pipe[0]);
    CHECK(waitpid(prep_worker, &status, 0) == prep_worker &&
          WIFEXITED(status) && WEXITSTATUS(status) == 0 &&
          strcmp(reply, "ERR IO draft\n") == 0 &&
          access(CUSTODY "/.draft.v1.tmp", F_OK) != 0 &&
          access(CUSTODY "/draft.v1", F_OK) != 0,
        "failed GUARDPREPARE unlinks temp draft without leaving draft.v1 (got '%s')\n", reply);
    fail_custody_dir_fsync = 1;
    CHECK(guard_maintenance_supervisor_tick() == -1,
        "supervisor refuses idle EMPTY after worker's unsynced failed atomic_write_at\n");
    fail_custody_dir_fsync = 0;
    run_forked_worker_status(1, reply, sizeof reply);
    CHECK(strcmp(reply, "ERR HOLD retirement\n") == 0,
        "forked worker refuses false EMPTY after unsynced failed atomic_write_at (got '%s')\n",
        reply);
    run_forked_worker_status(0, reply, sizeof reply);
    CHECK(strcmp(reply,
          "OK GUARDSTATUS 0 EMPTY NONE NONE NONE NONE 0 0 0 NONE NONE 0 0\n") == 0,
        "forked worker reports EMPTY once failed atomic_write_at dir sync succeeds (got '%s')\n",
        reply);
    reset_idle_io_probe(1);
    CHECK(guard_maintenance_supervisor_tick() == GUARD_WORK_NONE,
        "idle tick after failed atomic_write_at recovery returns GUARD_WORK_NONE\n");
    idle_io_probe_active = 0;
    CHECK(idle_fchmod_calls == 0 && idle_fsync_calls == 0 && idle_mkdirat_calls == 0,
        "idle tick stays quiet after failed atomic_write_at recovery (fchmod=%u fsync=%u mkdirat=%u)\n",
        idle_fchmod_calls, idle_fsync_calls, idle_mkdirat_calls);
}

int main(void) {
    exec_from_canonical_helper();
    signal(SIGPIPE, SIG_IGN);
    test_idle_supervisor_tick_performs_no_storage_writes();
    test_cross_process_empty_sync_durability();
    test_health_rejects_stale_and_foreign_reports();
    test_b_health_claiming_another_schema_is_mismatch();
    test_refusal_before_wait_a_refusal_is_stale();
    test_refusal_holds_when_b_is_not_installed();
    test_restore_before_a_refused_is_stale();
    test_finalize_before_a_healthy_is_stale();
    test_finalize_holds_when_installed_apk_is_not_exact_a();
    test_rollback_with_unknown_installed_package_is_ambiguous();
    test_rollback_restore_refuses_unrecognised_primary();
    test_rollback_restore_never_promotes_non_durable_copy();
    test_cancel_refuses_armed_plan_and_keeps_custody();
    test_manifest_load_holds_on_tampered_custody();
    test_cancel_refuses_inflight_capture();
    test_forward_deadline_tick_enters_rollback();
    test_package_mutation_refused_while_guard_draft_exists();
    test_health_rejects_extra_config_rows_past_declared_count();
    test_health_sqlite_query_gates_non_integer_updated_at();
    test_guardstream_terminal_and_drains_on_mid_upload_failure();
    guard_test_reset();
    (void)unlink(BOOT_FILE);
    if (failures) {
        printf("%d guard maintenance gate test(s) failed\n", failures);
        return 1;
    }
    puts("guard maintenance gate tests passed");
    return 0;
}
