#define _GNU_SOURCE
#include "guard_maintenance_internal.h"
#include "adb_recovery.h"
#include <stddef.h>
#include <sys/socket.h>
#include <sys/un.h>
#ifndef SOCK_NAME
#define SOCK_NAME "hapaneld-helper"
#endif


static pthread_mutex_t package_gate = PTHREAD_MUTEX_INITIALIZER;
/* The socket worker owns one unsubmitted permit. The supervisor never inherits it. */
static char replacement_ticket_nonce[65];
static char replacement_ticket[65];


#ifdef HAPANELD_TEST
static int test_pm_process_state, test_app_autonomous_profile;
int guard_test_use_real_pm_path;
#endif

static int split_tokens(const char *args, char storage[513], char *tokens[], size_t capacity) {
    if (!args || strlen(args) > 512) return -1;
    size_t length = strlen(args);
    memcpy(storage, args, length + 1);
    size_t count = 0;
    char *p = storage;
    while (*p) {
        while (*p == ' ' || *p == '\t') p++;
        if (!*p) break;
        if (count == capacity) return -1;
        tokens[count++] = p;
        while (*p && *p != ' ' && *p != '\t') {
            unsigned char c = (unsigned char)*p;
            if (c < 0x21 || c > 0x7e) return -1;
            p++;
        }
        if (*p) *p++ = '\0';
    }
    return (int)count;
}

static void error_reply(conn_ctx *ctx, const char *code, const char *token) {
    char line[160];
    snprintf(line, sizeof line, "ERR %s %s\n", code, token);
    reply(ctx->fd, line);
}

static void ok_reply(conn_ctx *ctx, const char *verb, uint64_t generation, enum guard_phase phase) {
    char line[160];
    snprintf(line, sizeof line, "OK %s %" PRIu64 " %s\n", verb, generation, guard_phase_name(phase));
    reply(ctx->fd, line);
}

static void publish_reply(conn_ctx *ctx, int result, const char *detail, const char *verb,
                          uint64_t generation, enum guard_phase phase) {
    if (result == GUARD_PUBLISH_INDETERMINATE)
        error_reply(ctx, "INDETERMINATE", detail);
    else if (result != GUARD_PUBLISH_COMMITTED)
        error_reply(ctx, "IO", detail);
    else
        ok_reply(ctx, verb, generation, phase);
}

static int guard_admission_ready(conn_ctx *ctx) {
    if (guard_initialized) {
        pthread_mutex_lock(&guard_lock);
        int dir = open_guard_dir();
        guard_replacement replacement;
        int fenced = dir < 0 || load_replacement_reconciled(dir, &replacement) != 0;
        if (dir >= 0) close(dir);
        if (fenced) guard_initialized = 0;
        pthread_mutex_unlock(&guard_lock);
        if (!fenced) return 1;
    }
    error_reply(ctx, "HOLD", "startup");
    return 0;
}

static int stream_into_artifact(
    conn_ctx *ctx, int dir, const char *upload, const char *final,
    uint64_t bytes, const char *expected_sha
) {
    guard_empty_sync_mark_pending();
    if (check_space(bytes) != 0 || remove_fixed_nondir(dir, upload) != 0) return -1;
    int output = openat(dir, upload, O_WRONLY | O_CREAT | O_EXCL | O_NOFOLLOW | O_CLOEXEC, 0600);
    if (output < 0) return -1;
    struct stat st;
    if (fstat(output, &st) != 0 || !S_ISREG(st.st_mode) || st.st_uid != geteuid() || st.st_nlink != 1) {
        close(output); (void)unlinkat(dir, upload, 0); return -1;
    }
    if (reply(ctx->fd, "READY\n") != 0) {
        close(output); (void)unlinkat(dir, upload, 0); return -1;
    }
    hapaneld_sha256 hash;
    hapaneld_sha256_init(&hash);
    uint64_t remaining = bytes;
    unsigned char buffer[65536];
    int copied = 1;
    while (remaining > 0) {
        size_t wanted = remaining < sizeof buffer ? (size_t)remaining : sizeof buffer;
        ssize_t count = read(ctx->fd, buffer, wanted);
        if (count < 0 && errno == EINTR) continue;
        if (count <= 0) { copied = 0; break; }
        remaining -= (uint64_t)count;
        if (write_complete(output, buffer, (size_t)count) != 0) { drain_stream_bounded(ctx->fd, remaining, HAPANELD_STREAM_DRAIN_TIMEOUT_MS); copied = 0; break; }
        hapaneld_sha256_update(&hash, buffer, (size_t)count);
    }
    unsigned char extra;
    if (copied) {
        ssize_t count;
        do count = read(ctx->fd, &extra, 1); while (count < 0 && errno == EINTR);
        copied = count == 0;
    }
    unsigned char digest[32];
    char actual_sha[65];
    hapaneld_sha256_final(&hash, digest);
    hapaneld_sha256_hex(digest, actual_sha);
    int durable = copied && strcmp(actual_sha, expected_sha) == 0 && fchmod(output, 0400) == 0 &&
        !TEST_FAULT(GUARD_TEST_FAULT_ARTIFACT_FILE_SYNC) && fsync(output) == 0;
    if (close(output) != 0) durable = 0;
    if (!durable) { (void)unlinkat(dir, upload, 0); return -1; }
    if (TEST_FAULT(GUARD_TEST_FAULT_ARTIFACT_RENAME) || renameat(dir, upload, dir, final) != 0)
        return -1;
    if (TEST_FAULT(GUARD_TEST_FAULT_ARTIFACT_DIR_SYNC) || fsync(dir) != 0)
        return GUARD_PUBLISH_INDETERMINATE;
    return hash_regular_at(dir, final, bytes, expected_sha);
}

static int guard_app_dir_present(const char *package) {
    char path[GUARD_APP_PATH_BYTES];
    int length = snprintf(path, sizeof path, GUARD_APP_USER_ROOT "/%s", package);
    if (length <= 0 || (size_t)length >= sizeof path) return 0;
    struct stat st;
    return stat(path, &st) == 0 && S_ISDIR(st.st_mode);
}

// Which package this connection acts on.  An app caller acts on its own package and on nothing else:
// the answer comes from the SO_PEERCRED identity resolved once in the accept loop, never from a
// request token, which is why no Guard verb has or needs a package argument.  Root owns no package,
// so it resolves to the app package when that package's data directory is present, and to NULL when
// it is not.
static const char *guard_caller_package(const conn_ctx *ctx) {
    if (!ctx) return NULL;
    const helper_app_package *entry = helper_app_package_for(ctx->caller);
    if (entry) return entry->package;
    if (ctx->caller != HELPER_CALLER_ROOT) return NULL;
    const char *package = HELPER_APP_PACKAGES[0].package;
    return guard_app_dir_present(package) ? package : NULL;
}

// A caller may only drive the session its own package prepared.  Startup reconcile, the supervisor
// tick and the deadline worker have no caller at all, which is precisely why the identity lives in
// the durable plan rather than being looked up per call.
//
// Root is the exception, and only once a plan exists: a bound plan says which app the session is
// for, and it is a durable record this daemon wrote, not a name the caller supplied.  So an ADB
// operator keeps the ability to cancel, drive or retire a Guard session by hand without any verb
// gaining a package argument.
static int guard_caller_owns_plan(const conn_ctx *ctx, const guard_plan *plan) {
    if (ctx && ctx->caller == HELPER_CALLER_ROOT) return helper_known_package(plan->package);
    const char *package = guard_caller_package(ctx);
    return package && strcmp(package, plan->package) == 0;
}

int installed_apk_exact(const char *package, const guard_artifact *artifact) {
    int fd = -1;
#ifdef HAPANELD_TEST
    if (!guard_test_use_real_pm_path) { (void)package; fd = open(GUARD_INSTALLED_APK, O_RDONLY | O_NOFOLLOW | O_CLOEXEC); } else
#endif
    {   char output[512]; int timed_out = 0;
        const char *const argv[] = { "pm", "path", package, NULL };
        if (!helper_known_package(package) || sysexec_capture_argv_timeout("/system/bin/pm", argv, output, sizeof output, GUARD_PM_PATH_TIMEOUT_MS, &timed_out) != 0 || timed_out) return -1;
        size_t length = strlen(output);
        while (length > 0 && (output[length - 1] == '\n' || output[length - 1] == '\r')) output[--length] = 0;
        static const char prefix[] = "package:";
        if (length < sizeof prefix - 1 || strncmp(output, prefix, sizeof prefix - 1) != 0) return -1;
        const char *path = output + sizeof prefix - 1; size_t path_length = length - (sizeof prefix - 1);
        if (strncmp(path, "/data/app/", 10) != 0 || strstr(path, "..") || path_length < 9 || strcmp(path + path_length - 9, "/base.apk") != 0) return -1;
        fd = open(path, O_RDONLY | O_NOFOLLOW | O_CLOEXEC);
    }
    if (fd < 0) return -1;
    struct stat st; char hash[65];
    int exact = fstat(fd, &st) == 0 && S_ISREG(st.st_mode) && st.st_nlink == 1 && (uint64_t)st.st_size == artifact->bytes &&
        hapaneld_sha256_fd(fd, artifact->bytes, hash) == 0 && strcmp(hash, artifact->sha) == 0;
    close(fd); return exact ? 0 : -1;
}
#ifdef HAPANELD_TEST
int guard_test_installed_apk_exact(const char *pkg, uint64_t bytes, const char *sha) { guard_artifact a = { .bytes = bytes }; snprintf(a.sha, sizeof a.sha, "%s", sha); return installed_apk_exact(pkg, &a); }
#endif

int force_stop_guard_app(const char *package) {
    if (!helper_known_package(package)) return -1;
    const char *const argv[] = { "am", "force-stop", package, NULL };
    int timed_out = 0;
    int status = sysexec_run_argv_timeout(
        "/system/bin/am", argv, 0, GUARD_AM_TIMEOUT_MS, &timed_out);
    return !timed_out && status >= 0 && WIFEXITED(status) && WEXITSTATUS(status) == 0 ? 0 : -1;
}

static int process_start_ticks(pid_t pid, uint64_t *ticks) {
#ifdef HAPANELD_TEST
    if (pid <= 1 || !ticks) return -1;
    *ticks = (uint64_t)pid * 100ULL + 7ULL;
    return 1;
#else
    char path[64], record[1024];
    int length = snprintf(path, sizeof path, "/proc/%ld/stat", (long)pid);
    if (length <= 0 || (size_t)length >= sizeof path) return -1;
    int fd = open(path, O_RDONLY | O_NOFOLLOW | O_CLOEXEC);
    if (fd < 0) return errno == ENOENT ? 0 : -1;
    ssize_t used;
    do used = read(fd, record, sizeof record - 1); while (used < 0 && errno == EINTR);
    close(fd);
    if (used <= 0 || used >= (ssize_t)sizeof record) return -1;
    record[used] = '\0';
    char *cursor = strrchr(record, ')');
    if (!cursor || cursor[1] != ' ') return -1;
    cursor += 2;
    char *save = NULL;
    for (unsigned field = 3; field <= 22; field++) {
        char *token = strtok_r(field == 3 ? cursor : NULL, " ", &save);
        if (!token) return -1;
        if (field == 22) return parse_u64(token, 1, UINT64_MAX, ticks) == 0 ? 1 : -1;
    }
    return -1;
#endif
}

static int pm_process_active(const guard_journal *journal) {
    if (!journal->pm_spawned || journal->pm_pid <= 1 || journal->pm_pid > INT_MAX ||
        journal->pm_start_ticks == 0) return -1;
#ifdef HAPANELD_TEST
    return test_pm_process_state;
#else
    uint64_t ticks = 0;
    int observed = process_start_ticks((pid_t)journal->pm_pid, &ticks);
    /* CLI disappearance is not PackageInstaller terminality.  Until a durable installer
     * session is correlated, it is unknown rather than inactive and must fail closed. */
    /* A missing/reused client PID is not PackageInstaller terminality.  Only the original
     * supervisor may consume its owned child's normal wait result; restart remains HOLD. */
    if (observed == 0) return -1;
    if (observed < 0) return -1;
    if (ticks != journal->pm_start_ticks) return -1;
    if (kill((pid_t)journal->pm_pid, 0) == 0 || errno == EPERM) return 1;
    return -1;
#endif
}

int installed_apk_stable_exact(const char *package, const guard_artifact *artifact) {
    for (int observation = 0; observation < 3; observation++) {
        if (installed_apk_exact(package, artifact) != 0) return -1;
#ifndef HAPANELD_TEST
        if (observation != 2) {
            struct timespec pause = { .tv_sec = 0, .tv_nsec = 200000000L };
            while (nanosleep(&pause, &pause) != 0 && errno == EINTR) { }
        }
#endif
    }
    return 0;
}

static int settle_submitted_locked(int dir, const guard_plan *plan, guard_journal *journal,
                                   const char *failure) {
    const char *role = journal->phase == GUARD_PHASE_SUBMITTED_A ? "A" : "B";
    const guard_artifact *artifact = strcmp(role, "A") == 0 ? &plan->a : &plan->b;
    int exact = installed_apk_stable_exact(plan->package, artifact) == 0;
    journal->generation++;
    journal->deadline_ms = 0;
    journal->pm_settled = 1;
    if (exact) {
        uint64_t now = guard_monotonic_ms();
        if (now == 0 || now > UINT64_MAX - GUARD_HEALTH_TIMEOUT_MS) exact = 0;
        else {
            journal->phase = strcmp(role, "A") == 0
                ? GUARD_PHASE_WAIT_A_HEALTH : GUARD_PHASE_WAIT_B_HEALTH;
            journal_set_role(journal, role, artifact);
            uint64_t phase_deadline = now + GUARD_HEALTH_TIMEOUT_MS;
            uint64_t phase_limit = strcmp(role, "A") == 0
                ? plan->overall_deadline_ms : plan->forward_deadline_ms;
            journal->deadline_ms = phase_deadline < phase_limit ? phase_deadline : phase_limit;
            snprintf(journal->error, sizeof journal->error, "NONE");
        }
    }
    if (!exact) {
        journal->phase = GUARD_PHASE_AMBIGUOUS;
        journal_clear_role(journal);
        snprintf(journal->error, sizeof journal->error, "%s", failure);
        snprintf(journal->outcome, sizeof journal->outcome, "AMBIGUOUS");
    }
    return store_journal_at(dir, journal) == 0 ? (exact ? 1 : 0) : -1;
}

/* The capture record is the durable authority boundary before force-stop.  It is bound to the
 * exact last staging draft, so a restarted supervisor can neither mix a newer draft nor guess
 * whether package mutation was allowed. */
static int complete_capture_locked(int dir, guard_plan *plan, guard_capture *capture) {
    uint64_t now = guard_monotonic_ms();
    if ((!guard_maintenance_supervised() && !guard_maintenance_supervisor_authoritative()) ||
        !capture_matches_draft(capture, plan) || now == 0 ||
        now >= plan->forward_deadline_ms || installed_apk_stable_exact(plan->package, &plan->a) != 0)
        return -1;

    if (capture->state == GUARD_CAPTURE_INTENT) {
        capture->state = GUARD_CAPTURE_STOP_ATTEMPTED;
        int stop_publish = store_capture_at(dir, capture);
        if (stop_publish != GUARD_PUBLISH_COMMITTED) return stop_publish;
    }
    if (capture->state != GUARD_CAPTURE_STOP_ATTEMPTED || force_stop_guard_app(plan->package) != 0)
        return GUARD_PUBLISH_FAILED;
    int baseline_publish = capture_baseline(dir, plan);
    if (baseline_publish != GUARD_PUBLISH_COMMITTED) return baseline_publish;

    plan->generation++;
    int manifest_publish = store_plan_at(dir, GUARD_MANIFEST, GUARD_MANIFEST_TMP, plan);
    if (manifest_publish != GUARD_PUBLISH_COMMITTED) return manifest_publish;
    guard_journal journal;
    if (initialize_journal(plan, &journal) != 0) return GUARD_PUBLISH_FAILED;
    int journal_publish = store_journal_at(dir, &journal);
    if (journal_publish != GUARD_PUBLISH_COMMITTED) return journal_publish;
    /* Compatibility fault reproduces the former draft-first cut so startup reconciliation
     * continues to prove that already-published manifest+journal authority. */
    if (TEST_FAULT(GUARD_TEST_FAULT_CAPTURE_LEGACY_DRAFT_REMOVED)) {
        if (unlinkat(dir, GUARD_DRAFT, 0) != 0 || fsync(dir) != 0)
            return GUARD_PUBLISH_FAILED;
        return GUARD_PUBLISH_INDETERMINATE;
    }
    return cleanup_committed_capture_at(dir, 1, 1);
}

static int start_capture_locked(int dir, const guard_plan *plan, guard_capture *capture) {
    if (initialize_capture(plan, capture) != 0) return GUARD_PUBLISH_FAILED;
    return store_capture_at(dir, capture);
}

static const char *rollback_outcome_for_error(const char *error) {
    if (strcmp(error, "PM_REJECTED") == 0 || strcmp(error, "PM_NOT_STARTED") == 0)
        return "ROLLED_BACK_PM_REJECTED";
    if (strcmp(error, "HEALTH_TIMEOUT") == 0) return "ROLLED_BACK_HEALTH_TIMEOUT";
    if (strcmp(error, "REFUSAL_TIMEOUT") == 0) return "ROLLED_BACK_REFUSAL_TIMEOUT";
    if (strcmp(error, "FORWARD_TIMEOUT") == 0 || strcmp(error, "OVERALL_TIMEOUT") == 0)
        return "ROLLED_BACK_OVERALL_TIMEOUT";
    if (strcmp(error, "HEALTH_FAILED") == 0 || strcmp(error, "HEALTH_MISMATCH") == 0 ||
        strcmp(error, "HEALTH_UNVERIFIED") == 0)
        return "ROLLED_BACK_HEALTH_FAILED";
    return "ROLLED_BACK_OPERATOR";
}

static int advance_recovery_withheld_locked(int dir, const guard_plan *plan,
                                            guard_journal *journal) {
    if (journal->phase != GUARD_PHASE_RECOVERY_WITHHELD ||
        installed_apk_stable_exact(plan->package, &plan->b) != 0 ||
        hash_regular_at(dir, GUARD_PREMIGRATE, journal->premigrate_bytes,
                        journal->premigrate_sha) != 0 ||
        hash_regular_at(dir, GUARD_B_PRIMARY, journal->b_primary_bytes,
                        journal->b_primary_sha) != 0 ||
        remove_live_premigrate(plan) != 0)
        return -1;
    uint64_t now = guard_monotonic_ms();
    if (now == 0 || now >= plan->forward_deadline_ms ||
        now > UINT64_MAX - GUARD_HEALTH_TIMEOUT_MS) return -1;
    journal->generation++;
    journal->phase = GUARD_PHASE_WAIT_A_REFUSAL;
    journal_set_role(journal, "B", &plan->b);
    uint64_t phase_deadline = now + GUARD_HEALTH_TIMEOUT_MS;
    journal->deadline_ms = phase_deadline < plan->forward_deadline_ms
        ? phase_deadline : plan->forward_deadline_ms;
    snprintf(journal->error, sizeof journal->error, "NONE");
    return store_journal_at(dir, journal);
}

static int guard_app_autonomous_files_exact(void) {
#ifndef HAPANELD_TEST
    if (geteuid() != 0) return 0;
#endif
    if (guard_owner_fd < 0) return 0;
    uid_t expected_uid = geteuid();
    gid_t expected_gid = getegid();
    int parent = open(GUARD_APP_HELPER_PARENT,
        O_RDONLY | O_DIRECTORY | O_NOFOLLOW | O_CLOEXEC);
    int guard_dir = open_guard_dir();
    int named_owner = guard_dir >= 0
        ? openat(guard_dir, GUARD_OWNER_LOCK, O_RDONLY | O_NOFOLLOW | O_CLOEXEC) : -1;
    struct stat self, live, owner, named;
    int exact = parent >= 0 && guard_dir >= 0 && named_owner >= 0 &&
        stat("/proc/self/exe", &self) == 0 &&
        fstatat(parent, GUARD_APP_HELPER_LIVE, &live, AT_SYMLINK_NOFOLLOW) == 0 &&
        S_ISREG(live.st_mode) && live.st_uid == expected_uid && live.st_gid == expected_gid &&
        live.st_nlink == 1 && (live.st_mode & 07777) == 0700 &&
        self.st_dev == live.st_dev && self.st_ino == live.st_ino &&
        fstat(guard_owner_fd, &owner) == 0 && fstat(named_owner, &named) == 0 &&
        S_ISREG(owner.st_mode) && owner.st_uid == expected_uid && owner.st_gid == expected_gid &&
        owner.st_nlink == 1 && (owner.st_mode & 07777) == 0600 &&
        owner.st_dev == named.st_dev && owner.st_ino == named.st_ino;
    if (named_owner >= 0) close(named_owner);
    if (guard_dir >= 0) close(guard_dir);
    if (parent >= 0) close(parent);
    return exact;
}

static int guard_app_autonomous_profile(void) {
    if (!guard_maintenance_supervised()) return 0;
#ifdef HAPANELD_TEST
    if (test_app_autonomous_profile == 1) return 1;
#endif
    return guard_app_autonomous_files_exact();
}

void cmd_guardcaps(conn_ctx *ctx, const char *args) {
    if (*args) { error_reply(ctx, "ARGS", "caps"); return; }
    reply(ctx->fd, guard_app_autonomous_profile()
        ? "OK GUARDCAPS 1 PREPARE DEFINE STREAM ACTION HEALTH REFUSAL STATUS EVIDENCE CANCEL RETIRE JOURNAL AUTONOMOUS SUPERVISED TERMINAL_RETIRE\n"
        : (guard_maintenance_supervised()
            ? "OK GUARDCAPS 1 PREPARE DEFINE STREAM ACTION HEALTH REFUSAL STATUS EVIDENCE CANCEL RETIRE JOURNAL SUPERVISED TERMINAL_RETIRE\n"
            : "OK GUARDCAPS 1 PREPARE DEFINE STREAM ACTION HEALTH REFUSAL STATUS EVIDENCE CANCEL RETIRE JOURNAL TERMINAL_RETIRE\n"));
}

void cmd_guardprepare(conn_ctx *ctx, const char *args) {
    if (!guard_admission_ready(ctx)) return;
    if (!guard_app_autonomous_profile()) {
        error_reply(ctx, "STATE", "autonomous");
        return;
    }
    char storage[513], *tokens[14];
    int count = split_tokens(args, storage, tokens, 14);
    guard_plan plan;
    uint64_t baseline_bytes, baseline_app_state, overall_budget, settings_bytes;
    uint32_t baseline_schema, settings_version;
    if (count != 13 || !lower_hex_64(tokens[0]) || !lower_hex_64(tokens[1]) ||
        !lower_hex_64(tokens[2]) || !lower_hex_64(tokens[4]) ||
        parse_u64(tokens[3], 1, GUARD_MAX_DB_BYTES, &baseline_bytes) != 0 ||
        parse_u32(tokens[5], 1, UINT32_MAX, &baseline_schema) != 0 ||
        parse_u64(tokens[6], 1, UINT64_MAX, &baseline_app_state) != 0 ||
        !lower_hex_64(tokens[7]) || !lower_hex_64(tokens[8]) ||
        parse_u64(tokens[9], GUARD_RECOVERY_RESERVE_MS + GUARD_FORWARD_MIN_MS,
                  GUARD_OVERALL_MAX_MS, &overall_budget) != 0 ||
        parse_u32(tokens[10], 2, 2, &settings_version) != 0 ||
        parse_u64(tokens[11], 1, GUARD_MAX_SETTINGS_BYTES, &settings_bytes) != 0 ||
        !lower_hex_64(tokens[12])) {
        error_reply(ctx, "ARGS", "prepare"); return;
    }
    /* Bind the session to the caller's package here, once.  Everything downstream -- including the
     * paths with no caller at all -- reads it back out of the durable record. */
    const char *caller_package = guard_caller_package(ctx);
    if (!caller_package) { error_reply(ctx, "STATE", "package"); return; }
    pthread_mutex_lock(&package_gate);
    pthread_mutex_lock(&guard_lock);
    int dir = open_guard_dir();
    if (dir < 0) {
        pthread_mutex_unlock(&guard_lock); pthread_mutex_unlock(&package_gate);
        error_reply(ctx, "IO", "custody"); return;
    }
    guard_plan existing;
    int draft = load_plan_at(dir, GUARD_DRAFT, &existing);
    int manifest = load_plan_at(dir, GUARD_MANIFEST, &existing);
    if (draft != 0 || manifest != 0) {
        close(dir); pthread_mutex_unlock(&guard_lock); pthread_mutex_unlock(&package_gate);
        error_reply(ctx, draft < 0 || manifest < 0 ? "HOLD" : "BUSY", "session"); return;
    }
    char boot[65];
    if (current_boot_nonce(boot) != 0 || strcmp(boot, tokens[1]) != 0) {
        close(dir); pthread_mutex_unlock(&guard_lock); pthread_mutex_unlock(&package_gate);
        error_reply(ctx, "BOOT", "mismatch"); return;
    }
    uint64_t now = guard_monotonic_ms();
    if (now == 0 || now > UINT64_MAX - overall_budget) {
        close(dir); pthread_mutex_unlock(&guard_lock); pthread_mutex_unlock(&package_gate);
        error_reply(ctx, "DEADLINE", "prepare"); return;
    }
    memset(&plan, 0, sizeof plan);
    snprintf(plan.package, sizeof plan.package, "%s", caller_package);
    snprintf(plan.session, sizeof plan.session, "%s", tokens[0]);
    snprintf(plan.boot, sizeof plan.boot, "%s", tokens[1]);
    snprintf(plan.signer, sizeof plan.signer, "%s", tokens[2]);
    plan.generation = 1;
    plan.overall_deadline_ms = now + overall_budget;
    plan.forward_deadline_ms = plan.overall_deadline_ms - GUARD_RECOVERY_RESERVE_MS;
    plan.settings_authority_version = settings_version;
    plan.settings_authority_bytes = settings_bytes;
    snprintf(plan.settings_authority_sha, sizeof plan.settings_authority_sha, "%s", tokens[12]);
    plan.baseline_bytes = baseline_bytes;
    snprintf(plan.baseline_sha, sizeof plan.baseline_sha, "%s", tokens[4]);
    plan.baseline_schema = baseline_schema;
    plan.baseline_app_state = baseline_app_state;
    snprintf(plan.baseline_app_state_sha, sizeof plan.baseline_app_state_sha, "%s", tokens[7]);
    snprintf(plan.baseline_settings_sha, sizeof plan.baseline_settings_sha, "%s", tokens[8]);
    int stored = store_plan_at(dir, GUARD_DRAFT, GUARD_DRAFT_TMP, &plan);
    close(dir);
    pthread_mutex_unlock(&guard_lock);
    pthread_mutex_unlock(&package_gate);
    if (stored == GUARD_PUBLISH_INDETERMINATE) error_reply(ctx, "INDETERMINATE", "draft");
    else if (stored != 0) error_reply(ctx, "IO", "draft");
    else ok_reply(ctx, "GUARDPREPARE", plan.generation, GUARD_PHASE_STAGING);
}

void cmd_guarddefine(conn_ctx *ctx, const char *args) {
    if (!guard_admission_ready(ctx)) return;
    char storage[513], *tokens[10];
    int count = split_tokens(args, storage, tokens, 10);
    uint64_t generation, bytes, version_code;
    uint32_t minimum, maximum, expected;
    if (count != 9 || !lower_hex_64(tokens[0]) ||
        (strcmp(tokens[2], "A") != 0 && strcmp(tokens[2], "B") != 0) ||
        parse_u64(tokens[1], 1, UINT64_MAX, &generation) != 0 ||
        parse_u64(tokens[3], 1, GUARD_MAX_APK_BYTES, &bytes) != 0 ||
        !lower_hex_64(tokens[4]) || parse_u64(tokens[5], 1, UINT64_MAX, &version_code) != 0 ||
        parse_u32(tokens[6], 1, UINT32_MAX, &minimum) != 0 ||
        parse_u32(tokens[7], 1, UINT32_MAX, &maximum) != 0 ||
        parse_u32(tokens[8], 1, UINT32_MAX, &expected) != 0 ||
        minimum > maximum || expected < minimum || expected > maximum) {
        error_reply(ctx, "ARGS", "define"); return;
    }
    pthread_mutex_lock(&guard_lock);
    int dir = open_guard_dir();
    guard_plan plan;
    int loaded = dir >= 0 ? load_draft_reconciled(dir, &plan) : -1;
    if (loaded != 1) {
        if (dir >= 0) close(dir);
        pthread_mutex_unlock(&guard_lock);
        error_reply(ctx, loaded == 0 ? "STATE" : "HOLD", "draft"); return;
    }
    if (strcmp(plan.session, tokens[0]) != 0 || plan.generation != generation) {
        close(dir); pthread_mutex_unlock(&guard_lock); error_reply(ctx, "STALE", "generation"); return;
    }
    if (!guard_caller_owns_plan(ctx, &plan)) {
        close(dir); pthread_mutex_unlock(&guard_lock); error_reply(ctx, "STATE", "package"); return;
    }
    guard_artifact *artifact;
    const char *name, *upload;
    (void)name; (void)upload;
    if (plan_role(&plan, tokens[2], &artifact, &name, &upload) != 0) {
        close(dir); pthread_mutex_unlock(&guard_lock); error_reply(ctx, "ARGS", "role"); return;
    }
    if (artifact->defined) {
        int same = artifact->bytes == bytes && strcmp(artifact->sha, tokens[4]) == 0 &&
            artifact->version_code == version_code && artifact->contract_min == minimum &&
            artifact->contract_max == maximum && artifact->expected_schema == expected;
        close(dir); pthread_mutex_unlock(&guard_lock);
        if (same) ok_reply(ctx, "GUARDDEFINE", plan.generation, GUARD_PHASE_STAGING);
        else error_reply(ctx, "IMMUTABLE", "role");
        return;
    }
    artifact->defined = 1;
    artifact->bytes = bytes;
    snprintf(artifact->sha, sizeof artifact->sha, "%s", tokens[4]);
    artifact->version_code = version_code;
    artifact->contract_min = minimum;
    artifact->contract_max = maximum;
    artifact->expected_schema = expected;
    if (!plans_compatible(&plan)) {
        close(dir); pthread_mutex_unlock(&guard_lock); error_reply(ctx, "CONTRACT", "plan"); return;
    }
    plan.generation++;
    int stored = store_plan_at(dir, GUARD_DRAFT, GUARD_DRAFT_TMP, &plan);
    close(dir); pthread_mutex_unlock(&guard_lock);
    if (stored == GUARD_PUBLISH_INDETERMINATE) error_reply(ctx, "INDETERMINATE", "draft");
    else if (stored != 0) error_reply(ctx, "IO", "draft");
    else ok_reply(ctx, "GUARDDEFINE", plan.generation, GUARD_PHASE_STAGING);
}

void cmd_guardstream(conn_ctx *ctx, const char *args) {
    ctx->terminal = 1;
    if (!guard_admission_ready(ctx)) return;
    char storage[513], *tokens[6];
    int count = split_tokens(args, storage, tokens, 6);
    uint64_t generation, bytes;
    size_t tail = ctx->request_terminator == '\r' && ctx->body_prefix_len && ctx->body_prefix[0] == '\n' ? 1 : 0;
    if (ctx->body_prefix_len > tail || count != 5 || !lower_hex_64(tokens[0]) ||
        parse_u64(tokens[1], 1, UINT64_MAX, &generation) != 0 ||
        (strcmp(tokens[2], "A") != 0 && strcmp(tokens[2], "B") != 0 && strcmp(tokens[2], "SETTINGS") != 0) ||
        parse_u64(tokens[3], 1, strcmp(tokens[2], "SETTINGS") == 0 ? GUARD_MAX_SETTINGS_BYTES : GUARD_MAX_APK_BYTES, &bytes) != 0 ||
        !lower_hex_64(tokens[4])) { error_reply(ctx, "ARGS", "stream"); return; }
    if (pthread_mutex_trylock(&guard_lock) != 0) { error_reply(ctx, "BUSY", "owner"); return; }
    int dir = open_guard_dir();
    guard_plan plan;
    int loaded = dir >= 0 ? load_draft_reconciled(dir, &plan) : -1;
    if (loaded != 1) {
        if (dir >= 0) close(dir);
        pthread_mutex_unlock(&guard_lock);
        error_reply(ctx, loaded == 0 ? "STATE" : "HOLD", "draft"); return;
    }
    if (strcmp(plan.session, tokens[0]) != 0 || plan.generation != generation) {
        close(dir); pthread_mutex_unlock(&guard_lock); error_reply(ctx, "STALE", "generation"); return;
    }
    if (!guard_caller_owns_plan(ctx, &plan)) {
        close(dir); pthread_mutex_unlock(&guard_lock); error_reply(ctx, "STATE", "package"); return;
    }
    guard_artifact *artifact = NULL;
    const char *name = NULL, *upload = NULL;
    int settings = strcmp(tokens[2], "SETTINGS") == 0;
    int identity = settings
        ? plan.settings_authority_bytes == bytes &&
          strcmp(plan.settings_authority_sha, tokens[4]) == 0
        : plan_role(&plan, tokens[2], &artifact, &name, &upload) == 0 &&
          artifact->defined && artifact->bytes == bytes &&
          strcmp(artifact->sha, tokens[4]) == 0;
    if (!identity) {
        close(dir); pthread_mutex_unlock(&guard_lock); error_reply(ctx, "MISMATCH", "artifact"); return;
    }
    if ((settings && plan.settings_authority_staged) || (!settings && artifact->staged)) {
        close(dir); pthread_mutex_unlock(&guard_lock);
        ok_reply(ctx, "GUARDSTREAM", plan.generation, GUARD_PHASE_STAGING); return;
    }
    if (settings) { name = GUARD_SETTINGS; upload = GUARD_SETTINGS_UPLOAD; }
    int streamed = stream_into_artifact(ctx, dir, upload, name, bytes, tokens[4]);
    const char *publish_detail = "artifact";
    if (streamed == 0 && settings && validate_settings_authority_at(dir, &plan) != 0) {
        streamed = -1;
        (void)remove_fixed_nondir(dir, GUARD_SETTINGS);
        (void)fsync(dir);
    }
    if (streamed == 0) {
        if (settings) plan.settings_authority_staged = 1;
        else artifact->staged = 1;
        plan.generation++;
        streamed = store_plan_at(dir, GUARD_DRAFT, GUARD_DRAFT_TMP, &plan);
        publish_detail = "draft";
    }
    close(dir); pthread_mutex_unlock(&guard_lock);
    if (streamed == GUARD_PUBLISH_INDETERMINATE)
        error_reply(ctx, "INDETERMINATE", publish_detail);
    else if (streamed != 0) error_reply(ctx, "STREAM", "custody");
    else ok_reply(ctx, "GUARDSTREAM", plan.generation, GUARD_PHASE_STAGING);
}

static void status_for_plan(conn_ctx *ctx, const guard_plan *plan, enum guard_phase phase,
                            const char *role, const char *sha, uint64_t vc, uint32_t schema,
                            const char *error, const char *outcome) {
    char line[512];
    snprintf(line, sizeof line,
        "OK GUARDSTATUS %" PRIu64 " %s %s %s %s %s %" PRIu64 " %u %" PRIu64
        " %s %s %" PRIu64 " %" PRIu64 "\n",
        plan ? plan->generation : 0, guard_phase_name(phase), plan ? plan->session : "NONE",
        plan ? plan->boot : "NONE", role, sha, vc, schema,
        plan ? plan->baseline_app_state : 0, error, outcome,
        plan ? plan->overall_deadline_ms : 0, plan ? plan->forward_deadline_ms : 0);
    reply(ctx->fd, line);
}

void cmd_guardstatus(conn_ctx *ctx, const char *args) {
    if (*args) { error_reply(ctx, "ARGS", "status"); return; }
    pthread_mutex_lock(&guard_lock);
    int dir = open_guard_dir();
    guard_plan plan;
    guard_journal journal;
    int retirement = dir >= 0 ? reconcile_terminal_retirement_mode(dir, 0) : -1;
    int manifest = retirement == 0
        ? load_manifest_reconciled(dir, &plan, &journal, 0)
        : (retirement == 1 ? 0 : -1);
    int journal_state = manifest == 1 ? 1 : 0;
    int draft = manifest == 0 ? load_draft_reconciled(dir, &plan) : 0;
    guard_capture capture;
    int capture_state = manifest == 0 && draft == 1 ? load_capture_at(dir, &capture) : 0;
    int capture_valid = capture_state != 1 || capture_matches_draft(&capture, &plan);
    int empty_exact = retirement >= 0 && retirement != 2 && manifest == 0 && draft == 0 &&
        capture_state == 0 && dir >= 0 && retirement_owner_lock_exact(dir) &&
        empty_inventory_safe(dir);
    if (dir >= 0) close(dir);
    pthread_mutex_unlock(&guard_lock);
    if (retirement < 0 || retirement == 2) {
        error_reply(ctx, "HOLD", "retirement");
    } else if (manifest < 0 || draft < 0 || journal_state < 0 || capture_state < 0 ||
        !capture_valid || (manifest == 1 && journal_state != 1))
        error_reply(ctx, "HOLD", "record");
    else if (manifest == 1) {
        plan.generation = journal.generation;
        status_for_plan(ctx, &plan, journal.phase, journal.role, journal.installed_sha,
            journal.version_code, journal.schema, journal.error, journal.outcome);
    }
    else if (draft == 1) status_for_plan(ctx, &plan, GUARD_PHASE_STAGING,
        "NONE", "NONE", 0, 0,
        capture_state == 1
            ? (capture.state == GUARD_CAPTURE_FAILED_NO_MUTATION
                ? "FAILED_NO_MUTATION" : "CAPTURE_INTENT")
            : "NONE",
        "NONE");
    else if (!empty_exact) error_reply(ctx, "HOLD", "retirement");
    else status_for_plan(ctx, NULL, GUARD_PHASE_EMPTY,
        "NONE", "NONE", 0, 0, "NONE", "NONE");
}

void cmd_guardevidence(conn_ctx *ctx, const char *args) {
    char storage[513], *tokens[2];
    int count = split_tokens(args, storage, tokens, 2);
    if (count != 1 || !lower_hex_64(tokens[0])) { error_reply(ctx, "ARGS", "evidence"); return; }
    pthread_mutex_lock(&guard_lock);
    int dir = open_guard_dir();
    guard_plan plan;
    guard_journal journal;
    int loaded = dir >= 0 ? load_manifest_reconciled(dir, &plan, &journal, 0) : -1;
    int manifested = loaded == 1;
    int journal_state = manifested ? 1 : 0;
    if (loaded == 0) loaded = load_draft_reconciled(dir, &plan);
    if (dir >= 0) close(dir);
    pthread_mutex_unlock(&guard_lock);
    if (loaded != 1 || (manifested && journal_state != 1)) {
        error_reply(ctx, loaded == 0 ? "STATE" : "HOLD", "record"); return;
    }
    if (strcmp(plan.session, tokens[0]) != 0) { error_reply(ctx, "SESSION", "mismatch"); return; }
    char evidence[GUARD_EVIDENCE_MAX_BYTES];
    int length = format_guard_evidence(&plan, &journal, manifested, evidence);
    if (length <= 0 || (size_t)length >= sizeof evidence) error_reply(ctx, "IO", "evidence");
    else reply(ctx->fd, evidence);
}

void cmd_guardcancel(conn_ctx *ctx, const char *args) {
    if (!guard_admission_ready(ctx)) return;
    char storage[513], *tokens[3];
    int count = split_tokens(args, storage, tokens, 3);
    uint64_t generation;
    if (count != 2 || !lower_hex_64(tokens[0]) ||
        parse_u64(tokens[1], 1, UINT64_MAX, &generation) != 0) {
        error_reply(ctx, "ARGS", "cancel"); return;
    }
    pthread_mutex_lock(&guard_lock);
    int dir = open_guard_dir();
    guard_plan plan;
    int manifest = dir >= 0 ? load_plan_at(dir, GUARD_MANIFEST, &plan) : -1;
    int loaded = manifest == 0 ? load_draft_reconciled(dir, &plan) : manifest;
    if (loaded != 1 || strcmp(plan.session, tokens[0]) != 0 || plan.generation != generation) {
        if (dir >= 0) close(dir);
        pthread_mutex_unlock(&guard_lock);
        error_reply(ctx, loaded == 1 ? "STALE" : (loaded == 0 ? "STATE" : "HOLD"), "cancel"); return;
    }
    if (!guard_caller_owns_plan(ctx, &plan)) {
        close(dir); pthread_mutex_unlock(&guard_lock);
        error_reply(ctx, "STATE", "package"); return;
    }
    if (manifest == 1) {
        close(dir); pthread_mutex_unlock(&guard_lock); error_reply(ctx, "ARMED", "cancel"); return;
    }
    guard_capture capture;
    int capture_state = load_capture_at(dir, &capture);
    if (capture_state < 0 || (capture_state == 1 &&
        (!capture_matches_draft(&capture, &plan) ||
         capture.state != GUARD_CAPTURE_FAILED_NO_MUTATION))) {
        close(dir);
        pthread_mutex_unlock(&guard_lock);
        error_reply(ctx, capture_state < 0 ? "HOLD" : "ARMED", "cancel");
        return;
    }
    int intent = GUARD_PUBLISH_FAILED;
    if (capture_state == 0) {
        if (initialize_capture(&plan, &capture) == 0) {
            capture.state = GUARD_CAPTURE_CANCEL_INTENT;
            intent = store_capture_at(dir, &capture);
        }
    } else {
        capture.state = GUARD_CAPTURE_CANCEL_INTENT;
        intent = store_capture_at(dir, &capture);
    }
    int removed = intent == GUARD_PUBLISH_COMMITTED
        ? finish_cancel_locked(dir, &plan, &capture) : intent;
    close(dir); pthread_mutex_unlock(&guard_lock);
    if (removed == GUARD_PUBLISH_INDETERMINATE)
        error_reply(ctx, "INDETERMINATE", "cancel");
    else if (removed != GUARD_PUBLISH_COMMITTED) error_reply(ctx, "HOLD", "cancel");
    else ok_reply(ctx, "GUARDCANCEL", generation + 1, GUARD_PHASE_EMPTY);
}

void cmd_guardaction(conn_ctx *ctx, const char *args) {
    if (!guard_admission_ready(ctx)) return;
    char storage[513], *tokens[4];
    int count = split_tokens(args, storage, tokens, 4);
    uint64_t generation;
    if (count != 3 || !lower_hex_64(tokens[0]) ||
        parse_u64(tokens[1], 1, UINT64_MAX, &generation) != 0) {
        error_reply(ctx, "ARGS", "action"); return;
    }
    int capture_action = strcmp(tokens[2], "CAPTURE_BASELINE") == 0;
    int withhold_action = strcmp(tokens[2], "WITHHOLD_PREMIGRATE") == 0;
    int restore_action = strcmp(tokens[2], "RESTORE_PREMIGRATE") == 0;
    int finalize_action = strcmp(tokens[2], "FINALIZE") == 0;
    if (!capture_action && !withhold_action && !restore_action && !finalize_action) {
        error_reply(ctx, "STATE", "action"); return;
    }
    pthread_mutex_lock(&guard_lock);
    int dir = open_guard_dir();
    guard_plan plan;
    guard_journal existing;
    int manifest = dir >= 0 ? load_manifest_reconciled(dir, &plan, &existing, 1) : -1;
    if (manifest == 1 && !guard_caller_owns_plan(ctx, &plan)) {
        close(dir); pthread_mutex_unlock(&guard_lock);
        error_reply(ctx, "STATE", "package"); return;
    }
    if (withhold_action) {
        if (manifest != 1) {
            if (dir >= 0) close(dir);
            pthread_mutex_unlock(&guard_lock);
            error_reply(ctx, manifest == 0 ? "STATE" : "HOLD", "withhold");
            return;
        }
        int same_session = strcmp(plan.session, tokens[0]) == 0;
        if (same_session &&
            ((existing.phase == GUARD_PHASE_RECOVERY_WITHHELD &&
              existing.generation == generation + 1) ||
             (existing.phase == GUARD_PHASE_WAIT_A_REFUSAL &&
              existing.generation == generation + 2))) {
            uint64_t current = existing.generation;
            enum guard_phase phase = existing.phase;
            close(dir);
            pthread_mutex_unlock(&guard_lock);
            ok_reply(ctx, "GUARDACTION", current, phase);
            return;
        }
        if (!same_session || existing.generation != generation ||
            existing.phase != GUARD_PHASE_B_HEALTHY) {
            close(dir);
            pthread_mutex_unlock(&guard_lock);
            error_reply(ctx, same_session ? "STALE" : "MISMATCH", "withhold");
            return;
        }
        uint64_t now = guard_monotonic_ms();
        int intent_publish = GUARD_PUBLISH_FAILED;
        int custody_publish = GUARD_PUBLISH_FAILED;
        int exact = guard_maintenance_supervised() && now != 0 &&
            now < plan.forward_deadline_ms &&
            installed_apk_stable_exact(plan.package, &plan.b) == 0;
        if (exact) intent_publish = prepare_recovery_custody_intent(dir, &plan, &existing);
        if (intent_publish != GUARD_PUBLISH_COMMITTED ||
            TEST_FAULT(GUARD_TEST_FAULT_WITHHOLD_AFTER_INTENT)) {
            close(dir);
            pthread_mutex_unlock(&guard_lock);
            error_reply(ctx, intent_publish == GUARD_PUBLISH_FAILED ? "HOLD" : "INDETERMINATE",
                        "premigrate");
            return;
        }
        exact = force_stop_guard_app(plan.package) == 0;
        if (exact && TEST_FAULT(GUARD_TEST_FAULT_WITHHOLD_AFTER_FORCE_STOP))
            custody_publish = GUARD_PUBLISH_INDETERMINATE;
        else if (exact) custody_publish = seal_recovery_custody(dir, &plan, &existing);
        if (custody_publish == GUARD_PUBLISH_INDETERMINATE) {
            close(dir);
            pthread_mutex_unlock(&guard_lock);
            error_reply(ctx, "INDETERMINATE", "premigrate");
            return;
        }
        exact = exact && custody_publish == GUARD_PUBLISH_COMMITTED;
        if (!exact) {
            close(dir);
            pthread_mutex_unlock(&guard_lock);
            error_reply(ctx, "HOLD", "withhold");
            return;
        }
        existing.generation++;
        existing.phase = GUARD_PHASE_RECOVERY_WITHHELD;
        existing.deadline_ms = 0;
        journal_set_role(&existing, "B", &plan.b);
        snprintf(existing.error, sizeof existing.error, "NONE");
        int stored = store_journal_at(dir, &existing);
        uint64_t current = existing.generation;
        close(dir);
        pthread_mutex_unlock(&guard_lock);
        publish_reply(ctx, stored, "premigrate", "GUARDACTION", current,
            GUARD_PHASE_RECOVERY_WITHHELD);
        return;
    }
    if (restore_action) {
        if (manifest != 1) {
            if (dir >= 0) close(dir);
            pthread_mutex_unlock(&guard_lock);
            error_reply(ctx, manifest == 0 ? "STATE" : "HOLD", "restore");
            return;
        }
        int same_session = strcmp(plan.session, tokens[0]) == 0;
        if (same_session &&
            ((existing.phase == GUARD_PHASE_RECOVERY_RESTORED &&
              existing.generation == generation + 1) ||
             (existing.phase == GUARD_PHASE_SUBMITTED_A &&
              existing.generation == generation + 2) ||
             (existing.phase == GUARD_PHASE_WAIT_A_HEALTH &&
              existing.generation == generation + 3))) {
            uint64_t current = existing.generation;
            enum guard_phase phase = existing.phase;
            close(dir);
            pthread_mutex_unlock(&guard_lock);
            ok_reply(ctx, "GUARDACTION", current, phase);
            return;
        }
        if (!same_session || existing.generation != generation ||
            existing.phase != GUARD_PHASE_A_REFUSED) {
            close(dir);
            pthread_mutex_unlock(&guard_lock);
            error_reply(ctx, same_session ? "STALE" : "MISMATCH", "restore");
            return;
        }
        uint64_t now = guard_monotonic_ms();
        int intent_publish = GUARD_PUBLISH_FAILED;
        int restore_publish = GUARD_PUBLISH_FAILED;
        int exact = guard_maintenance_supervised() && now != 0 &&
            now < plan.overall_deadline_ms &&
            installed_apk_stable_exact(plan.package, &plan.b) == 0;
        if (exact && strcmp(existing.error, "NONE") == 0) {
            snprintf(existing.error, sizeof existing.error, "RESTORE_INTENT");
            intent_publish = store_journal_at(dir, &existing);
        } else if (exact && strcmp(existing.error, "RESTORE_INTENT") == 0) {
            intent_publish = GUARD_PUBLISH_COMMITTED;
        }
        if (intent_publish != GUARD_PUBLISH_COMMITTED ||
            TEST_FAULT(GUARD_TEST_FAULT_RESTORE_AFTER_INTENT)) {
            close(dir);
            pthread_mutex_unlock(&guard_lock);
            error_reply(ctx, intent_publish == GUARD_PUBLISH_FAILED ? "HOLD" : "INDETERMINATE",
                        "restore");
            return;
        }
        restore_publish = resume_restore_intent_locked(dir, &plan, &existing);
        if (restore_publish == GUARD_PUBLISH_INDETERMINATE) {
            close(dir);
            pthread_mutex_unlock(&guard_lock);
            error_reply(ctx, "INDETERMINATE", "restore");
            return;
        }
        if (restore_publish != GUARD_PUBLISH_COMMITTED) {
            close(dir);
            pthread_mutex_unlock(&guard_lock);
            error_reply(ctx, "HOLD", "restore");
            return;
        }
        uint64_t current = existing.generation;
        close(dir);
        pthread_mutex_unlock(&guard_lock);
        publish_reply(ctx, restore_publish, "restore", "GUARDACTION", current,
            GUARD_PHASE_RECOVERY_RESTORED);
        return;
    }
    if (finalize_action) {
        if (manifest != 1) {
            if (dir >= 0) close(dir);
            pthread_mutex_unlock(&guard_lock);
            error_reply(ctx, manifest == 0 ? "STATE" : "HOLD", "finalize");
            return;
        }
        int same_session = strcmp(plan.session, tokens[0]) == 0;
        if (same_session && existing.phase == GUARD_PHASE_FINALIZED &&
            existing.generation == generation + 1 &&
            strcmp(existing.outcome, "NONE") != 0) {
            uint64_t current = existing.generation;
            close(dir);
            pthread_mutex_unlock(&guard_lock);
            ok_reply(ctx, "GUARDACTION", current, GUARD_PHASE_FINALIZED);
            return;
        }
        if (!same_session || existing.generation != generation ||
            existing.phase != GUARD_PHASE_A_HEALTHY) {
            close(dir);
            pthread_mutex_unlock(&guard_lock);
            error_reply(ctx, same_session ? "STALE" : "MISMATCH", "finalize");
            return;
        }
        uint64_t now = guard_monotonic_ms();
        int rolled_back = strcmp(existing.error, "NONE") != 0;
        const char *final_outcome = rolled_back
            ? rollback_outcome_for_error(existing.error) : "CANARY_PASSED";
        int exact = strcmp(existing.outcome, "NONE") == 0 &&
            now != 0 && now < plan.overall_deadline_ms &&
            installed_apk_stable_exact(plan.package, &plan.a) == 0 &&
            (rolled_back ? rollback_inventory_exact(&plan) == 0
                         : final_recovery_artifacts_exact(&plan, &existing) == 0) &&
            (rolled_back ||
             live_db_semantic_exact(dir, &plan, plan.a.expected_schema, 0) == 0);
        if (!exact) {
            close(dir);
            pthread_mutex_unlock(&guard_lock);
            error_reply(ctx, "HOLD", "finalize");
            return;
        }
        existing.generation++;
        existing.phase = GUARD_PHASE_FINALIZED;
        existing.deadline_ms = 0;
        journal_set_role(&existing, "A", &plan.a);
        snprintf(existing.error, sizeof existing.error, "NONE");
        snprintf(existing.outcome, sizeof existing.outcome, "%s", final_outcome);
        int stored = store_journal_at(dir, &existing);
        uint64_t current = existing.generation;
        close(dir);
        pthread_mutex_unlock(&guard_lock);
        publish_reply(ctx, stored, "terminal", "GUARDACTION", current,
            GUARD_PHASE_FINALIZED);
        return;
    }
    if (manifest == 1) {
        close(dir); pthread_mutex_unlock(&guard_lock);
        if (strcmp(plan.session, tokens[0]) == 0 &&
            existing.generation >= generation && existing.phase >= GUARD_PHASE_PREPARED)
            ok_reply(ctx, "GUARDACTION", existing.generation, existing.phase);
        else error_reply(ctx, "ARMED", "action");
        return;
    }
    int loaded = manifest == 0 ? load_draft_reconciled(dir, &plan) : -1;
    if (loaded != 1 || strcmp(plan.session, tokens[0]) != 0 || plan.generation != generation ||
        !plan.a.staged || !plan.b.staged || !plan.settings_authority_staged) {
        if (dir >= 0) close(dir);
        pthread_mutex_unlock(&guard_lock);
        error_reply(ctx, loaded == 1 ? "STALE" : (loaded == 0 ? "STATE" : "HOLD"), "capture");
        return;
    }
    if (!guard_caller_owns_plan(ctx, &plan)) {
        close(dir); pthread_mutex_unlock(&guard_lock);
        error_reply(ctx, "STATE", "package"); return;
    }
    if (!guard_maintenance_supervised()) {
        close(dir); pthread_mutex_unlock(&guard_lock);
        error_reply(ctx, "UNSUPERVISED", "arm"); return;
    }
    guard_capture capture;
    int capture_state = load_capture_at(dir, &capture);
    if (capture_state == 0) {
        int intent_publish = start_capture_locked(dir, &plan, &capture);
        if (intent_publish != GUARD_PUBLISH_COMMITTED) {
            close(dir);
            pthread_mutex_unlock(&guard_lock);
            error_reply(ctx,
                intent_publish == GUARD_PUBLISH_INDETERMINATE ? "INDETERMINATE" : "IO",
                "capture_intent");
            return;
        }
    } else if (capture_state < 0 || !capture_matches_draft(&capture, &plan) ||
               capture.state >= GUARD_CAPTURE_FAILED_LAUNCHING) {
        close(dir);
        pthread_mutex_unlock(&guard_lock);
        error_reply(ctx, "HOLD", "capture_intent");
        return;
    }
    int capture_publish = complete_capture_locked(dir, &plan, &capture);
    if (capture_publish != GUARD_PUBLISH_COMMITTED) {
        close(dir);
        pthread_mutex_unlock(&guard_lock);
        /* Once the intent is published the caller cannot infer whether force-stop or a later
         * rename occurred.  Durable STATUS is the only safe settlement authority. */
        error_reply(ctx, "INDETERMINATE", "capture");
        return;
    }

    guard_journal journal;
    int complete = load_manifest_reconciled(dir, &plan, &journal, 1);
    close(dir);
    pthread_mutex_unlock(&guard_lock);
    if (complete != 1 || !guard_maintenance_supervised()) {
        error_reply(ctx, "UNSUPERVISED", "owner_lost");
        return;
    }
    ok_reply(ctx, "GUARDACTION", journal.generation, journal.phase);
}

/* Only this exact pre-manifest tuple can authorize recovery of the stopped incumbent.
 * Loading it without a deadline permits settlement after expiry, never a late launch. */
static int load_failed_capture_at(int dir, guard_plan *plan, guard_capture *capture) {
    return load_plan_at(dir, GUARD_DRAFT, plan) == 1 &&
        namespace_has_only_known_names(dir) && plan_boot_is_current(plan) &&
        load_capture_at(dir, capture) == 1 && capture_matches_draft(capture, plan) &&
        (capture->state == GUARD_CAPTURE_FAILED_LAUNCHING ||
         capture->state == GUARD_CAPTURE_FAILED_LAUNCH_ATTEMPTED ||
         capture->state == GUARD_CAPTURE_FAILED_NO_MUTATION);
}

/* No install/restore was admitted. Settle even a failed or expired recovery attempt;
 * this state records no maintenance mutation, not evidence of app health. */
static int settle_failed_capture_at(int dir, guard_capture *capture) {
    capture->state = GUARD_CAPTURE_FAILED_NO_MUTATION;
    return store_capture_at(dir, capture) == GUARD_PUBLISH_COMMITTED ? 0 : -1;
}

int guard_maintenance_supervisor_tick(void) {
    if (!guard_maintenance_supervisor_authoritative() || !guard_initialized) return -1;
    pthread_mutex_lock(&guard_lock);
    int dir = open_guard_dir();
    guard_plan plan;
    guard_journal journal;
    int retirement = dir >= 0 ? reconcile_terminal_retirement_mode(dir, 0) : -1;
    if (retirement != 0) {
        if (dir >= 0) close(dir);
        pthread_mutex_unlock(&guard_lock);
        return retirement == 1 ? GUARD_WORK_NONE : -1;
    }
    int loaded = load_manifest_reconciled(dir, &plan, &journal, 1);
    if (loaded == 0) {
        guard_plan draft;
        guard_capture capture;
        if (dir >= 0 && load_failed_capture_at(dir, &draft, &capture)) {
            uint64_t now = guard_monotonic_ms();
            int work = GUARD_WORK_NONE;
            if (capture.state != GUARD_CAPTURE_FAILED_NO_MUTATION) {
                if (capture.state == GUARD_CAPTURE_FAILED_LAUNCHING && now != 0 &&
                    now < draft.overall_deadline_ms &&
                    load_draft_reconciled(dir, &draft) == 1 &&
                    installed_apk_stable_exact(draft.package, &draft.a) == 0)
                    work = GUARD_WORK_LAUNCH_A;
                else if (settle_failed_capture_at(dir, &capture) != 0) work = -1;
            }
            close(dir);
            pthread_mutex_unlock(&guard_lock);
            return work;
        }
        int draft_state = dir >= 0 ? load_draft_reconciled(dir, &draft) : -1;
        int capture_state = dir >= 0 ? load_capture_at(dir, &capture) : -1;
        if (capture_state == 0 && draft_state >= 0) {
            if (dir >= 0) close(dir);
            pthread_mutex_unlock(&guard_lock);
            return GUARD_WORK_NONE;
        }
        if (draft_state != 1 || capture_state != 1 ||
            !capture_matches_draft(&capture, &draft)) {
            if (dir >= 0) close(dir);
            pthread_mutex_unlock(&guard_lock);
            return -1;
        }
        int completed = complete_capture_locked(dir, &draft, &capture);
        if (completed == 0) {
            close(dir);
            pthread_mutex_unlock(&guard_lock);
            return GUARD_WORK_NONE;
        }
        /* A post-publication failure may already have produced a valid manifest.  Reconcile
         * that successor before classifying the capture as failed. */
        loaded = load_manifest_reconciled(dir, &plan, &journal, 1);
        if (loaded == 1) {
            close(dir);
            pthread_mutex_unlock(&guard_lock);
            return GUARD_WORK_NONE;
        }
        if (loaded < 0 || installed_apk_stable_exact(draft.package, &draft.a) != 0) {
            close(dir);
            pthread_mutex_unlock(&guard_lock);
            return -1;
        }
        capture.state = GUARD_CAPTURE_FAILED_LAUNCHING;
        if (store_capture_at(dir, &capture) != 0) {
            close(dir);
            pthread_mutex_unlock(&guard_lock);
            return -1;
        }
        close(dir);
        pthread_mutex_unlock(&guard_lock);
        return GUARD_WORK_LAUNCH_A;
    }
    if (loaded != 1) {
        if (dir >= 0) close(dir);
        pthread_mutex_unlock(&guard_lock);
        return -1;
    }
    int work = GUARD_WORK_NONE;
    uint64_t overall_now = guard_monotonic_ms();
    if (overall_now == 0) {
        journal.generation++;
        journal.phase = GUARD_PHASE_AMBIGUOUS;
        journal_clear_role(&journal);
        journal.deadline_ms = 0;
        snprintf(journal.error, sizeof journal.error, "CLOCK_FAILED");
        snprintf(journal.outcome, sizeof journal.outcome, "AMBIGUOUS");
        int stored = store_journal_at(dir, &journal);
        close(dir); pthread_mutex_unlock(&guard_lock);
        return stored == 0 ? GUARD_WORK_NONE : -1;
    }
    if (overall_now >= plan.overall_deadline_ms &&
        journal.phase != GUARD_PHASE_ROLLBACK_REQUIRED &&
        journal.phase != GUARD_PHASE_ROLLBACK_A_SUBMITTED &&
        journal.phase != GUARD_PHASE_ROLLBACK_DB_PREPARED &&
        journal.phase != GUARD_PHASE_ROLLBACK_DB_RESTORED &&
        journal.phase != GUARD_PHASE_A_HEALTHY &&
        journal.phase != GUARD_PHASE_FINALIZED &&
        journal.phase != GUARD_PHASE_AMBIGUOUS) {
        journal.generation++;
        journal.phase = GUARD_PHASE_ROLLBACK_REQUIRED;
        journal_clear_role(&journal);
        journal.deadline_ms = 0;
        snprintf(journal.error, sizeof journal.error, "OVERALL_TIMEOUT");
        int stored = store_journal_at(dir, &journal);
        close(dir); pthread_mutex_unlock(&guard_lock);
        return stored == 0 ? GUARD_WORK_NONE : -1;
    }
    if (overall_now >= plan.overall_deadline_ms &&
        (journal.phase == GUARD_PHASE_ROLLBACK_REQUIRED ||
         journal.phase == GUARD_PHASE_ROLLBACK_A_SUBMITTED ||
         journal.phase == GUARD_PHASE_ROLLBACK_DB_PREPARED ||
         journal.phase == GUARD_PHASE_ROLLBACK_DB_RESTORED)) {
        journal.generation++;
        journal.phase = GUARD_PHASE_AMBIGUOUS;
        journal_clear_role(&journal);
        journal.deadline_ms = 0;
        snprintf(journal.error, sizeof journal.error, "RECOVERY_TIMEOUT");
        snprintf(journal.outcome, sizeof journal.outcome, "AMBIGUOUS");
        int stored = store_journal_at(dir, &journal);
        close(dir); pthread_mutex_unlock(&guard_lock);
        return stored == GUARD_PUBLISH_COMMITTED ? GUARD_WORK_NONE : -1;
    }
    int forward_phase = journal.phase == GUARD_PHASE_PREPARED ||
        journal.phase == GUARD_PHASE_SUBMITTED_B ||
        journal.phase == GUARD_PHASE_WAIT_B_HEALTH ||
        journal.phase == GUARD_PHASE_B_HEALTHY ||
        journal.phase == GUARD_PHASE_RECOVERY_WITHHELD ||
        journal.phase == GUARD_PHASE_WAIT_A_REFUSAL ||
        journal.phase == GUARD_PHASE_A_REFUSED;
    if (overall_now >= plan.forward_deadline_ms && forward_phase) {
        journal.generation++;
        journal.phase = GUARD_PHASE_ROLLBACK_REQUIRED;
        journal_clear_role(&journal);
        journal.deadline_ms = 0;
        snprintf(journal.error, sizeof journal.error, "FORWARD_TIMEOUT");
        int stored = store_journal_at(dir, &journal);
        close(dir); pthread_mutex_unlock(&guard_lock);
        return stored == 0 ? GUARD_WORK_NONE : -1;
    }
    if (journal.phase == GUARD_PHASE_PREPARED) {
        journal.generation++;
        journal.phase = GUARD_PHASE_SUBMITTED_B;
        journal.pm_settled = 0;
        journal_clear_role(&journal);
        journal.deadline_ms = 0;
        snprintf(journal.error, sizeof journal.error, "NONE");
        if (store_journal_at(dir, &journal) != 0) {
            close(dir); pthread_mutex_unlock(&guard_lock); return -1;
        }
        work = GUARD_WORK_INSTALL_B;
    } else if (journal.phase == GUARD_PHASE_B_HEALTHY &&
               journal.premigrate_bytes != 0 && journal.b_primary_bytes != 0) {
        int sealed = installed_apk_stable_exact(plan.package, &plan.b) == 0 &&
            force_stop_guard_app(plan.package) == 0
            ? (TEST_FAULT(GUARD_TEST_FAULT_WITHHOLD_AFTER_FORCE_STOP)
                ? GUARD_PUBLISH_INDETERMINATE
                : seal_recovery_custody(dir, &plan, &journal))
            : GUARD_PUBLISH_FAILED;
        if (sealed == GUARD_PUBLISH_COMMITTED) {
            journal.generation++;
            journal.phase = GUARD_PHASE_RECOVERY_WITHHELD;
            journal.deadline_ms = 0;
            journal_set_role(&journal, "B", &plan.b);
            snprintf(journal.error, sizeof journal.error, "NONE");
            if (store_journal_at(dir, &journal) != GUARD_PUBLISH_COMMITTED)
                work = GUARD_WORK_NONE;
        } else if (sealed == GUARD_PUBLISH_INDETERMINATE) {
            work = GUARD_WORK_NONE;
        } else {
            work = -1;
        }
    } else if (journal.phase == GUARD_PHASE_RECOVERY_WITHHELD) {
        if (advance_recovery_withheld_locked(dir, &plan, &journal) != 0) {
            close(dir); pthread_mutex_unlock(&guard_lock); return -1;
        }
        work = GUARD_WORK_LAUNCH_B;
    } else if (journal.phase == GUARD_PHASE_A_REFUSED &&
               strcmp(journal.error, "RESTORE_INTENT") == 0) {
        int restored = resume_restore_intent_locked(dir, &plan, &journal);
        work = restored == GUARD_PUBLISH_FAILED ? -1 : GUARD_WORK_NONE;
    } else if (journal.phase == GUARD_PHASE_RECOVERY_RESTORED) {
        if (overall_now >= plan.overall_deadline_ms ||
            installed_apk_stable_exact(plan.package, &plan.b) != 0 ||
            live_premigrate_state(&plan) != 1 ||
            hash_regular_at(dir, GUARD_PREMIGRATE, journal.premigrate_bytes,
                            journal.premigrate_sha) != 0) {
            close(dir); pthread_mutex_unlock(&guard_lock); return -1;
        }
        journal.generation++;
        journal.phase = GUARD_PHASE_SUBMITTED_A;
        journal.pm_settled = 0;
        journal_clear_role(&journal);
        journal.deadline_ms = 0;
        snprintf(journal.error, sizeof journal.error, "NONE");
        if (store_journal_at(dir, &journal) != 0) {
            close(dir); pthread_mutex_unlock(&guard_lock); return -1;
        }
        work = GUARD_WORK_INSTALL_A;
    } else if (journal.phase == GUARD_PHASE_ROLLBACK_REQUIRED) {
        if (!journal.pm_settled || overall_now >= plan.overall_deadline_ms) {
            journal.generation++;
            journal.phase = GUARD_PHASE_AMBIGUOUS;
            journal_clear_role(&journal);
            journal.deadline_ms = 0;
            snprintf(journal.error, sizeof journal.error, "ROLLBACK_AUTHORITY_LOST");
            snprintf(journal.outcome, sizeof journal.outcome, "AMBIGUOUS");
            if (store_journal_at(dir, &journal) != GUARD_PUBLISH_COMMITTED) work = -1;
        } else {
            int exact_a = installed_apk_stable_exact(plan.package, &plan.a) == 0;
            int exact_b = !exact_a && installed_apk_stable_exact(plan.package, &plan.b) == 0;
            journal.generation++;
            journal.rollback_attempt_consumed = 1;
            journal.recovery_deadline_ms = plan.overall_deadline_ms;
            journal.deadline_ms = 0;
            if (exact_a) {
                journal.phase = GUARD_PHASE_ROLLBACK_DB_PREPARED;
                journal.pm_settled = 1;
                journal_set_role(&journal, "A", &plan.a);
            } else if (exact_b) {
                journal.phase = GUARD_PHASE_ROLLBACK_A_SUBMITTED;
                journal.pm_settled = 0;
                journal_clear_role(&journal);
                work = GUARD_WORK_INSTALL_A;
            } else {
                journal.phase = GUARD_PHASE_AMBIGUOUS;
                journal.pm_settled = 0;
                journal_clear_role(&journal);
                snprintf(journal.error, sizeof journal.error, "PACKAGE_UNKNOWN");
                snprintf(journal.outcome, sizeof journal.outcome, "AMBIGUOUS");
            }
            if (store_journal_at(dir, &journal) != GUARD_PUBLISH_COMMITTED) work = -1;
        }
    } else if (journal.phase == GUARD_PHASE_ROLLBACK_DB_PREPARED) {
        int restored = restore_baseline_primary(dir, &plan, &journal);
        if (restored == GUARD_PUBLISH_COMMITTED) {
            uint64_t now = guard_monotonic_ms();
            if (now == 0 || now >= plan.overall_deadline_ms ||
                now > UINT64_MAX - GUARD_HEALTH_TIMEOUT_MS) {
                work = -1;
            } else {
                journal.generation++;
                journal.phase = GUARD_PHASE_ROLLBACK_DB_RESTORED;
                journal.pm_settled = 1;
                journal_set_role(&journal, "A", &plan.a);
                uint64_t phase_deadline = now + GUARD_HEALTH_TIMEOUT_MS;
                journal.deadline_ms = phase_deadline < plan.overall_deadline_ms
                    ? phase_deadline : plan.overall_deadline_ms;
                if (store_journal_at(dir, &journal) != GUARD_PUBLISH_COMMITTED) work = -1;
                else work = GUARD_WORK_LAUNCH_A;
            }
        } else if (restored == GUARD_PUBLISH_INDETERMINATE) {
            work = GUARD_WORK_NONE;
        } else {
            work = -1;
        }
    } else if (journal.phase == GUARD_PHASE_SUBMITTED_A ||
               journal.phase == GUARD_PHASE_SUBMITTED_B ||
               journal.phase == GUARD_PHASE_ROLLBACK_A_SUBMITTED) {
        int active = pm_process_active(&journal);
        if (active < 0) {
            int recorded = journal.pm_spawned;
            journal_clear_pm_process(&journal);
            journal.generation++;
            journal.phase = GUARD_PHASE_AMBIGUOUS;
            journal_clear_role(&journal);
            journal.deadline_ms = 0;
            snprintf(journal.error, sizeof journal.error,
                recorded ? "EXECUTOR_UNKNOWN" : "EXECUTOR_NOT_RECORDED");
            snprintf(journal.outcome, sizeof journal.outcome, "AMBIGUOUS");
            if (store_journal_at(dir, &journal) != GUARD_PUBLISH_COMMITTED) work = -1;
        }
    } else if ((journal.phase == GUARD_PHASE_WAIT_B_HEALTH ||
                journal.phase == GUARD_PHASE_WAIT_A_HEALTH ||
                journal.phase == GUARD_PHASE_WAIT_A_REFUSAL ||
                journal.phase == GUARD_PHASE_ROLLBACK_DB_RESTORED) &&
               journal.deadline_ms != 0) {
        uint64_t now = guard_monotonic_ms();
        if (now == 0) {
            journal.generation++;
            journal.phase = GUARD_PHASE_AMBIGUOUS;
            journal_clear_role(&journal);
            journal.deadline_ms = 0;
            snprintf(journal.error, sizeof journal.error, "CLOCK_FAILED");
            snprintf(journal.outcome, sizeof journal.outcome, "AMBIGUOUS");
            if (store_journal_at(dir, &journal) != 0) work = -1;
        } else if (now >= journal.deadline_ms) {
            enum guard_phase expired_phase = journal.phase;
            journal.generation++;
            journal.phase = expired_phase == GUARD_PHASE_ROLLBACK_DB_RESTORED
                ? GUARD_PHASE_AMBIGUOUS : GUARD_PHASE_ROLLBACK_REQUIRED;
            journal_clear_role(&journal);
            journal.deadline_ms = 0;
            snprintf(journal.error, sizeof journal.error, "%s",
                expired_phase == GUARD_PHASE_WAIT_A_REFUSAL
                    ? "REFUSAL_TIMEOUT" : "HEALTH_TIMEOUT");
            if (expired_phase == GUARD_PHASE_ROLLBACK_DB_RESTORED)
                snprintf(journal.outcome, sizeof journal.outcome, "AMBIGUOUS");
            if (store_journal_at(dir, &journal) != 0) work = -1;
        }
    }
    close(dir);
    pthread_mutex_unlock(&guard_lock);
    return work;
}

int guard_maintenance_supervisor_work_deadline(enum guard_supervisor_work work,
                                               uint64_t *deadline_ms) {
    if (!guard_maintenance_supervisor_authoritative() || !deadline_ms) return -1;
    pthread_mutex_lock(&guard_lock);
    int dir = open_guard_dir();
    guard_plan plan;
    guard_journal journal;
    int loaded = dir >= 0 ? load_manifest_reconciled(dir, &plan, &journal, 0) : -1;
    uint64_t deadline = 0;
    int expected = 0;
    if (loaded == 1) {
        switch (work) {
            case GUARD_WORK_INSTALL_B:
                expected = journal.phase == GUARD_PHASE_SUBMITTED_B;
                deadline = plan.forward_deadline_ms;
                break;
            case GUARD_WORK_INSTALL_A:
                expected = journal.phase == GUARD_PHASE_SUBMITTED_A ||
                    journal.phase == GUARD_PHASE_ROLLBACK_A_SUBMITTED;
                deadline = plan.overall_deadline_ms;
                break;
            case GUARD_WORK_LAUNCH_B:
                expected = journal.phase == GUARD_PHASE_WAIT_B_HEALTH ||
                    journal.phase == GUARD_PHASE_WAIT_A_REFUSAL;
                deadline = journal.deadline_ms;
                break;
            case GUARD_WORK_LAUNCH_A:
                expected = journal.phase == GUARD_PHASE_WAIT_A_HEALTH ||
                    journal.phase == GUARD_PHASE_ROLLBACK_DB_RESTORED;
                deadline = journal.deadline_ms;
                break;
            default:
                break;
        }
    }
    if (loaded == 0 && work == GUARD_WORK_LAUNCH_A) {
        guard_capture capture;
        expected = load_failed_capture_at(dir, &plan, &capture) &&
            capture.state == GUARD_CAPTURE_FAILED_LAUNCHING &&
            load_draft_reconciled(dir, &plan) == 1 &&
            installed_apk_stable_exact(plan.package, &plan.a) == 0;
        if (expected) deadline = plan.overall_deadline_ms;
    }
    uint64_t now = guard_monotonic_ms();
    if (dir >= 0) close(dir);
    pthread_mutex_unlock(&guard_lock);
    if (!expected || now == 0 || deadline == 0 || now >= deadline) return -1;
    *deadline_ms = deadline;
    return 0;
}

static int guard_plan_package_now(enum guard_supervisor_work work,
                                  char package[GUARD_PACKAGE_BYTES]) {
    pthread_mutex_lock(&guard_lock);
    int dir = open_guard_dir();
    guard_plan plan;
    guard_journal journal;
    int loaded = dir >= 0 ? load_manifest_reconciled(dir, &plan, &journal, 0) : -1;
    if (loaded == 0 && work == GUARD_WORK_LAUNCH_A) {
        guard_capture capture;
        uint64_t now = guard_monotonic_ms();
        if (load_failed_capture_at(dir, &plan, &capture) &&
            capture.state == GUARD_CAPTURE_FAILED_LAUNCHING &&
            load_draft_reconciled(dir, &plan) == 1 &&
            installed_apk_stable_exact(plan.package, &plan.a) == 0 &&
            (now = guard_monotonic_ms()) != 0 && now < plan.overall_deadline_ms) {
            /* Consume before spawn: a crash or uncertain exec must never replay this launch. */
            capture.state = GUARD_CAPTURE_FAILED_LAUNCH_ATTEMPTED;
            if (store_capture_at(dir, &capture) == GUARD_PUBLISH_COMMITTED) loaded = 1;
        }
    }
    if (loaded == 1) snprintf(package, GUARD_PACKAGE_BYTES, "%s", plan.package);
    if (dir >= 0) close(dir);
    pthread_mutex_unlock(&guard_lock);
    return loaded == 1 ? 0 : -1;
}

int guard_maintenance_supervisor_start_work(enum guard_supervisor_work work, pid_t *pid) {
    if (!guard_maintenance_supervisor_authoritative() || !pid) return -1;
    uint64_t deadline;
    if (guard_maintenance_supervisor_work_deadline(work, &deadline) != 0) return -1;
    const char *path;
    const char *const *argv;
    static const char *const install_a[] = {
        "pm", "install", "-r", "-d", GUARD_A_APK_PATH, NULL,
    };
    static const char *const install_b[] = {
        "pm", "install", "-r", "-d", GUARD_B_APK_PATH, NULL,
    };
    /* The launch target is the package the plan is bound to.  The supervisor has no caller, so it
     * reads the durable manifest or consumes the exact failed-capture recovery authority. */
    char package[GUARD_PACKAGE_BYTES];
    const char *launch[7];
    int package_work = 1;
    if (work == GUARD_WORK_INSTALL_A) { path = "/system/bin/pm"; argv = install_a; }
    else if (work == GUARD_WORK_INSTALL_B) { path = "/system/bin/pm"; argv = install_b; }
    else if (work == GUARD_WORK_LAUNCH_A || work == GUARD_WORK_LAUNCH_B) {
        if (guard_plan_package_now(work, package) != 0) return -1;
        launch[0] = "monkey";
        launch[1] = "-p";
        launch[2] = package;
        launch[3] = "-c";
        launch[4] = "android.intent.category.LAUNCHER";
        launch[5] = "1";
        launch[6] = NULL;
        path = "/system/bin/monkey"; argv = launch; package_work = 0;
    } else return -1;
    if (sysexec_start_argv(path, argv, 1, pid) != 0) return -1;
    if (!package_work) return 0;

    uint64_t start_ticks = 0;
    if (process_start_ticks(*pid, &start_ticks) != 1) {
        int ignored;
        (void)sysexec_terminate_argv(*pid, &ignored);
        return -2;
    }
    pthread_mutex_lock(&guard_lock);
    int dir = open_guard_dir();
    guard_plan plan;
    guard_journal journal;
    int loaded = dir >= 0 ? load_manifest_reconciled(dir, &plan, &journal, 0) : -1;
    int expected = loaded == 1 &&
        ((work == GUARD_WORK_INSTALL_B && journal.phase == GUARD_PHASE_SUBMITTED_B) ||
         (work == GUARD_WORK_INSTALL_A &&
          (journal.phase == GUARD_PHASE_SUBMITTED_A ||
           journal.phase == GUARD_PHASE_ROLLBACK_A_SUBMITTED))) &&
        !journal.pm_spawned && !journal.pm_settled;
    int stored = GUARD_PUBLISH_FAILED;
    if (expected) {
        journal.pm_spawned = 1;
        journal.pm_pid = (uint64_t)*pid;
        journal.pm_start_ticks = start_ticks;
        stored = store_journal_at(dir, &journal);
    }
    if (dir >= 0) close(dir);
    pthread_mutex_unlock(&guard_lock);
    if (stored != GUARD_PUBLISH_COMMITTED) {
        int ignored;
        (void)sysexec_terminate_argv(*pid, &ignored);
        return -2;
    }
    return 0;
}

int guard_maintenance_supervisor_complete(enum guard_supervisor_work work,
                                          enum guard_execution_result result, int wait_status) {
    if (!guard_maintenance_supervisor_authoritative()) return -1;
    pthread_mutex_lock(&guard_lock);
    int dir = open_guard_dir();
    guard_plan plan;
    guard_journal journal;
    int loaded = dir >= 0 ? load_manifest_reconciled(dir, &plan, &journal, 0) : -1;
    if (loaded != 1) {
        if (loaded == 0 && work == GUARD_WORK_LAUNCH_A && dir >= 0) {
            guard_plan draft;
            guard_capture capture;
            if (load_failed_capture_at(dir, &draft, &capture)) {
                int stored = settle_failed_capture_at(dir, &capture);
                close(dir);
                pthread_mutex_unlock(&guard_lock);
                return stored == 0 ? GUARD_WORK_NONE : -1;
            }
        }
        if (dir >= 0) close(dir);
        pthread_mutex_unlock(&guard_lock);
        return -1;
    }
    if (work == GUARD_WORK_LAUNCH_A || work == GUARD_WORK_LAUNCH_B) {
        int expected = work == GUARD_WORK_LAUNCH_A
            ? (journal.phase == GUARD_PHASE_WAIT_A_HEALTH ||
               journal.phase == GUARD_PHASE_ROLLBACK_DB_RESTORED)
            : (journal.phase == GUARD_PHASE_WAIT_B_HEALTH ||
               journal.phase == GUARD_PHASE_WAIT_A_REFUSAL);
        if (!expected) { close(dir); pthread_mutex_unlock(&guard_lock); return -1; }
        if (result != GUARD_EXEC_REAPED || !WIFEXITED(wait_status) || WEXITSTATUS(wait_status) != 0) {
            journal.generation++;
            snprintf(journal.error, sizeof journal.error, "LAUNCH_FAILED");
            if (store_journal_at(dir, &journal) != 0) {
                close(dir); pthread_mutex_unlock(&guard_lock); return -1;
            }
        }
        close(dir); pthread_mutex_unlock(&guard_lock); return GUARD_WORK_NONE;
    }

    int rollback_install = work == GUARD_WORK_INSTALL_A &&
        journal.phase == GUARD_PHASE_ROLLBACK_A_SUBMITTED;
    enum guard_phase expected_phase = work == GUARD_WORK_INSTALL_B
        ? GUARD_PHASE_SUBMITTED_B : GUARD_PHASE_SUBMITTED_A;
    if (journal.phase != expected_phase && !rollback_install) {
        close(dir); pthread_mutex_unlock(&guard_lock); return -1;
    }
    journal_clear_pm_process(&journal);
    const guard_artifact *target = work == GUARD_WORK_INSTALL_B ? &plan.b : &plan.a;
    const guard_artifact *incumbent = work == GUARD_WORK_INSTALL_B ? &plan.a : &plan.b;
    int target_exact = installed_apk_stable_exact(plan.package, target) == 0;
    int incumbent_exact = !target_exact && installed_apk_stable_exact(plan.package, incumbent) == 0;
    int normal_exit = result == GUARD_EXEC_REAPED && WIFEXITED(wait_status);
    int success_exit = normal_exit && WEXITSTATUS(wait_status) == 0;
    int next_work = GUARD_WORK_NONE;
    if (target_exact && normal_exit) {
        if (rollback_install) {
            journal.generation++;
            journal.phase = GUARD_PHASE_ROLLBACK_DB_PREPARED;
            journal.pm_settled = 1;
            journal.deadline_ms = 0;
            journal_set_role(&journal, "A", &plan.a);
            if (store_journal_at(dir, &journal) != GUARD_PUBLISH_COMMITTED) next_work = -1;
        } else {
            int settled = settle_submitted_locked(dir, &plan, &journal, "IDENTITY_MISMATCH");
            if (settled != 1) next_work = -1;
            else next_work = work == GUARD_WORK_INSTALL_B
                ? GUARD_WORK_LAUNCH_B : GUARD_WORK_LAUNCH_A;
        }
    } else if (result == GUARD_EXEC_NOT_STARTED ||
               (normal_exit && !success_exit && incumbent_exact)) {
        journal.generation++;
        journal.phase = rollback_install ? GUARD_PHASE_AMBIGUOUS : GUARD_PHASE_ROLLBACK_REQUIRED;
        journal.pm_settled = 1;
        journal_clear_role(&journal);
        journal.deadline_ms = 0;
        snprintf(journal.error, sizeof journal.error,
            result == GUARD_EXEC_NOT_STARTED ? "PM_NOT_STARTED" : "PM_REJECTED");
        if (rollback_install) snprintf(journal.outcome, sizeof journal.outcome, "AMBIGUOUS");
        if (store_journal_at(dir, &journal) != 0) next_work = -1;
    } else {
        journal.generation++;
        journal.phase = GUARD_PHASE_AMBIGUOUS;
        journal_clear_role(&journal);
        journal.deadline_ms = 0;
        snprintf(journal.error, sizeof journal.error,
            result == GUARD_EXEC_TIMED_OUT ? "PM_TIMEOUT" :
            (result == GUARD_EXEC_WAIT_LOST ? "PM_WAIT_LOST" : "PM_INDETERMINATE"));
        snprintf(journal.outcome, sizeof journal.outcome, "AMBIGUOUS");
        if (store_journal_at(dir, &journal) != 0) next_work = -1;
    }
    close(dir);
    pthread_mutex_unlock(&guard_lock);
    return next_work;
}

void cmd_guardhealth(conn_ctx *ctx, const char *args) {
    if (!guard_admission_ready(ctx)) return;
    char storage[513], *tokens[14];
    int count = split_tokens(args, storage, tokens, 14);
    uint64_t generation, version_code, app_state_count;
    uint32_t schema;
    if (count != 13 || !lower_hex_64(tokens[0]) || !lower_hex_64(tokens[2]) ||
        (strcmp(tokens[3], "A") != 0 && strcmp(tokens[3], "B") != 0) ||
        !lower_hex_64(tokens[4]) ||
        parse_u64(tokens[1], 1, UINT64_MAX, &generation) != 0 ||
        parse_u64(tokens[5], 1, UINT64_MAX, &version_code) != 0 ||
        parse_u32(tokens[6], 1, UINT32_MAX, &schema) != 0 ||
        (strcmp(tokens[7], "OK") != 0 && strcmp(tokens[7], "FAIL") != 0) ||
        parse_u64(tokens[8], 1, UINT64_MAX, &app_state_count) != 0 ||
        !lower_hex_64(tokens[9]) || !lower_hex_64(tokens[10]) ||
        (strcmp(tokens[11], "PRESENT") != 0 && strcmp(tokens[11], "ABSENT") != 0) ||
        (strcmp(tokens[12], "NA") != 0 && strcmp(tokens[12], "RESTORED") != 0 &&
         strcmp(tokens[12], "BASELINE") != 0)) {
        error_reply(ctx, "ARGS", "health");
        return;
    }

    pthread_mutex_lock(&guard_lock);
    int dir = open_guard_dir();
    guard_plan plan;
    guard_journal journal;
    int loaded = dir >= 0 ? load_manifest_reconciled(dir, &plan, &journal, 0) : -1;
    if (loaded != 1) {
        if (dir >= 0) close(dir);
        pthread_mutex_unlock(&guard_lock);
        error_reply(ctx, loaded == 0 ? "STATE" : "HOLD", "health");
        return;
    }
    if (!guard_caller_owns_plan(ctx, &plan)) {
        close(dir); pthread_mutex_unlock(&guard_lock);
        error_reply(ctx, "STATE", "package"); return;
    }
    const guard_artifact *artifact = strcmp(tokens[3], "A") == 0 ? &plan.a : &plan.b;
    enum guard_phase expected_phase = artifact == &plan.b
        ? GUARD_PHASE_WAIT_B_HEALTH
        : (strcmp(tokens[12], "BASELINE") == 0
            ? GUARD_PHASE_ROLLBACK_DB_RESTORED : GUARD_PHASE_WAIT_A_HEALTH);
    int identity = strcmp(plan.session, tokens[0]) == 0 && strcmp(plan.boot, tokens[2]) == 0 &&
        strcmp(artifact->sha, tokens[4]) == 0 && artifact->version_code == version_code &&
        artifact->expected_schema == schema;
    int semantic = app_state_count == plan.baseline_app_state &&
        strcmp(tokens[9], plan.baseline_app_state_sha) == 0 &&
        strcmp(tokens[10], plan.baseline_settings_sha) == 0;
    int role_proof = artifact == &plan.b
        ? strcmp(tokens[11], "PRESENT") == 0 && strcmp(tokens[12], "NA") == 0
        : strcmp(tokens[11], "ABSENT") == 0 &&
          ((expected_phase == GUARD_PHASE_WAIT_A_HEALTH &&
            strcmp(tokens[12], "RESTORED") == 0) ||
           (expected_phase == GUARD_PHASE_ROLLBACK_DB_RESTORED &&
            strcmp(tokens[12], "BASELINE") == 0));

    /* An exact lost-reply replay is accepted only for the one immediately reached successor. */
    if (identity && semantic && role_proof && strcmp(tokens[7], "OK") == 0 &&
        journal.generation == generation + 1 &&
        ((artifact == &plan.b && journal.phase == GUARD_PHASE_B_HEALTHY) ||
         (artifact == &plan.a && journal.phase == GUARD_PHASE_A_HEALTHY))) {
        enum guard_phase phase = journal.phase;
        uint64_t current = journal.generation;
        close(dir);
        pthread_mutex_unlock(&guard_lock);
        ok_reply(ctx, "GUARDHEALTH", current, phase);
        return;
    }
    if (!identity || journal.generation != generation || journal.phase != expected_phase) {
        close(dir);
        pthread_mutex_unlock(&guard_lock);
        error_reply(ctx, identity ? "STALE" : "MISMATCH", "health");
        return;
    }

    uint64_t now = guard_monotonic_ms();
    int phase_active = journal.deadline_ms != 0 && now != 0 &&
        now < journal.deadline_ms && now < plan.overall_deadline_ms;
    int independently_exact = phase_active &&
        installed_apk_stable_exact(plan.package, artifact) == 0 &&
        live_db_semantic_exact(dir, &plan, schema, strcmp(tokens[11], "PRESENT") == 0) == 0 &&
        (artifact == &plan.b ||
         (strcmp(tokens[12], "BASELINE") == 0
            ? rollback_inventory_exact(&plan) == 0
            : final_recovery_artifacts_exact(&plan, &journal) == 0));
    if (expected_phase == GUARD_PHASE_ROLLBACK_DB_RESTORED &&
        (strcmp(journal.error, "NONE") == 0 || strcmp(journal.outcome, "NONE") != 0))
        independently_exact = 0;
    journal.generation++;
    journal.deadline_ms = 0;
    if (strcmp(tokens[7], "OK") == 0 && semantic && role_proof && independently_exact) {
        journal.phase = artifact == &plan.b ? GUARD_PHASE_B_HEALTHY : GUARD_PHASE_A_HEALTHY;
        journal_set_role(&journal, tokens[3], artifact);
        /* Rollback health is not terminal.  Preserve its durable cause and leave outcome NONE;
         * the generation-bound FINALIZE transition alone derives the public typed outcome. */
        if (expected_phase != GUARD_PHASE_ROLLBACK_DB_RESTORED)
            snprintf(journal.error, sizeof journal.error, "NONE");
    } else {
        journal.phase = expected_phase == GUARD_PHASE_ROLLBACK_DB_RESTORED
            ? GUARD_PHASE_AMBIGUOUS : GUARD_PHASE_ROLLBACK_REQUIRED;
        journal_clear_role(&journal);
        snprintf(journal.error, sizeof journal.error, "%s",
            !phase_active ? "HEALTH_TIMEOUT" :
            strcmp(tokens[7], "FAIL") == 0 ? "HEALTH_FAILED" :
            (!semantic || !role_proof ? "HEALTH_MISMATCH" : "HEALTH_UNVERIFIED"));
        if (expected_phase == GUARD_PHASE_ROLLBACK_DB_RESTORED)
            snprintf(journal.outcome, sizeof journal.outcome, "AMBIGUOUS");
    }
    int stored = store_journal_at(dir, &journal);
    enum guard_phase phase = journal.phase;
    uint64_t current = journal.generation;
    close(dir);
    pthread_mutex_unlock(&guard_lock);
    publish_reply(ctx, stored, "journal", "GUARDHEALTH", current, phase);
}

void cmd_guardrefusal(conn_ctx *ctx, const char *args) {
    if (!guard_admission_ready(ctx)) return;
    char storage[513], *tokens[8];
    int count = split_tokens(args, storage, tokens, 8);
    uint64_t generation, version_code;
    if (count != 7 || !lower_hex_64(tokens[0]) || !lower_hex_64(tokens[2]) ||
        strcmp(tokens[3], "A") != 0 || !lower_hex_64(tokens[4]) ||
        parse_u64(tokens[1], 1, UINT64_MAX, &generation) != 0 ||
        parse_u64(tokens[5], 1, UINT64_MAX, &version_code) != 0 ||
        strcmp(tokens[6], "PRIMARY_ABOVE_MAXIMUM_WITHOUT_PREMIGRATE") != 0) {
        error_reply(ctx, "ARGS", "refusal");
        return;
    }
    pthread_mutex_lock(&guard_lock);
    int dir = open_guard_dir();
    guard_plan plan;
    guard_journal journal;
    int loaded = dir >= 0 ? load_manifest_reconciled(dir, &plan, &journal, 0) : -1;
    if (loaded != 1) {
        if (dir >= 0) close(dir);
        pthread_mutex_unlock(&guard_lock);
        error_reply(ctx, loaded == 0 ? "STATE" : "HOLD", "refusal");
        return;
    }
    if (!guard_caller_owns_plan(ctx, &plan)) {
        close(dir); pthread_mutex_unlock(&guard_lock);
        error_reply(ctx, "STATE", "package"); return;
    }
    int identity = strcmp(plan.session, tokens[0]) == 0 && strcmp(plan.boot, tokens[2]) == 0 &&
        strcmp(plan.a.sha, tokens[4]) == 0 && plan.a.version_code == version_code;
    if (identity && journal.phase == GUARD_PHASE_A_REFUSED &&
        journal.generation == generation + 1) {
        uint64_t current = journal.generation;
        close(dir);
        pthread_mutex_unlock(&guard_lock);
        ok_reply(ctx, "GUARDREFUSAL", current, GUARD_PHASE_A_REFUSED);
        return;
    }
    if (!identity || journal.generation != generation ||
        journal.phase != GUARD_PHASE_WAIT_A_REFUSAL) {
        close(dir);
        pthread_mutex_unlock(&guard_lock);
        error_reply(ctx, identity ? "STALE" : "MISMATCH", "refusal");
        return;
    }
    uint64_t now = guard_monotonic_ms();
    int independently_exact = journal.deadline_ms != 0 && now != 0 &&
        now < journal.deadline_ms && now < plan.forward_deadline_ms &&
        now < plan.overall_deadline_ms &&
        installed_apk_stable_exact(plan.package, &plan.b) == 0 &&
        live_db_semantic_exact(dir, &plan, plan.b.expected_schema, 1) == 0;
    if (!independently_exact) {
        close(dir);
        pthread_mutex_unlock(&guard_lock);
        error_reply(ctx, "HOLD", "refusal");
        return;
    }
    journal.generation++;
    journal.phase = GUARD_PHASE_A_REFUSED;
    journal.deadline_ms = 0;
    journal_set_role(&journal, "B", &plan.b);
    snprintf(journal.error, sizeof journal.error, "NONE");
    int stored = store_journal_at(dir, &journal);
    uint64_t current = journal.generation;
    close(dir);
    pthread_mutex_unlock(&guard_lock);
    publish_reply(ctx, stored, "journal", "GUARDREFUSAL", current,
        GUARD_PHASE_A_REFUSED);
}

int guard_maintenance_package_busy(void) {
    if (!guard_initialized) return 1;
    pthread_mutex_lock(&guard_lock);
    int dir = open_guard_dir();
    guard_plan plan;
    int manifest = dir >= 0 ? load_plan_at(dir, GUARD_MANIFEST, &plan) : -1;
    int draft = manifest == 0 && dir >= 0 ? load_plan_at(dir, GUARD_DRAFT, &plan) : 0;
    guard_journal journal;
    int journal_state = dir >= 0 ? load_journal_at(dir, &journal) : -1;
    int empty = dir >= 0 && manifest == 0 && draft == 0 && journal_state == 0 &&
        empty_inventory_safe(dir);
    if (dir >= 0) close(dir);
    pthread_mutex_unlock(&guard_lock);
    return !empty;
}

int guard_maintenance_install_begin(void) {
    if (pthread_mutex_trylock(&package_gate) != 0) return -1;
    if (guard_maintenance_package_busy()) {
        pthread_mutex_unlock(&package_gate);
        return -1;
    }
    return 0;
}

void guard_maintenance_install_end(void) { pthread_mutex_unlock(&package_gate); }

static int finalized_retirement_preflight(int dir, const guard_plan *plan,
                                          const guard_journal *journal, int uninstalled) {
    int rolled_back = strncmp(journal->outcome, "ROLLED_BACK_", 12) == 0;
    int recovery_exact = journal->premigrate_bytes == 0
        ? known_file_present(dir, GUARD_PREMIGRATE) == 0
        : retirement_regular_exact_at(dir, GUARD_PREMIGRATE,
            journal->premigrate_bytes, journal->premigrate_sha);
    recovery_exact = recovery_exact && (journal->b_primary_bytes == 0
        ? known_file_present(dir, GUARD_B_PRIMARY) == 0
        : retirement_regular_exact_at(dir, GUARD_B_PRIMARY,
            journal->b_primary_bytes, journal->b_primary_sha));
    int exact = journal->phase == GUARD_PHASE_FINALIZED && terminal_outcome(journal->outcome) &&
        strcmp(journal->role, "A") == 0 &&
        retirement_owner_lock_exact(dir) && retirement_namespace_exact(dir, 1) &&
        retirement_regular_exact_at(dir, GUARD_A_APK, plan->a.bytes, plan->a.sha) &&
        retirement_regular_exact_at(dir, GUARD_B_APK, plan->b.bytes, plan->b.sha) &&
        retirement_regular_exact_at(dir, GUARD_SETTINGS,
            plan->settings_authority_bytes, plan->settings_authority_sha) &&
        validate_settings_authority_at(dir, plan) == 0 &&
        retirement_regular_exact_at(dir, GUARD_BASELINE, plan->baseline_bytes,
                                    plan->baseline_sha) && recovery_exact &&
        (uninstalled || (installed_apk_stable_exact(plan->package, &plan->a) == 0 &&
        (rolled_back ? rollback_inventory_exact(plan) == 0
                     : (strcmp(journal->outcome, "CANARY_PASSED") == 0 &&
                        final_recovery_artifacts_exact(plan, journal) == 0 &&
                        live_db_semantic_exact(dir, plan, plan->a.expected_schema, 0) == 0)))) &&
        known_file_present(dir, GUARD_REPLACEMENT) == 0 &&
        known_file_present(dir, GUARD_REPLACEMENT_TMP) == 0;
    return exact;
}

int open_app_helper_parent(void) {
    int dir = open(GUARD_APP_HELPER_PARENT, O_RDONLY | O_DIRECTORY | O_NOFOLLOW | O_CLOEXEC);
    struct stat st;
    if (dir < 0 || fstat(dir, &st) != 0 || !S_ISDIR(st.st_mode) ||
        (st.st_uid != 0 && st.st_uid != geteuid()) ||
        ((st.st_mode & (S_IWGRP | S_IWOTH)) != 0 && (st.st_mode & S_ISVTX) == 0)) {
        if (dir >= 0) close(dir);
        return -1;
    }
    return dir;
}

int app_helper_identity_at(int dir, const char *name, uint64_t *bytes,
                                  char sha[65], uint64_t *dev, uint64_t *ino) {
    int fd = openat(dir, name, O_RDONLY | O_NONBLOCK | O_NOFOLLOW | O_CLOEXEC);
    struct stat st;
    int exact = fd >= 0 && fstat(fd, &st) == 0 && S_ISREG(st.st_mode) &&
        st.st_uid == geteuid() && st.st_nlink == 1 && (st.st_mode & 0777) == 0700 &&
        st.st_size > 0 && (uint64_t)st.st_size <= GUARD_REPLACEMENT_MAX_BINARY_BYTES;
    if (exact) {
        *bytes = (uint64_t)st.st_size;
        *dev = (uint64_t)st.st_dev;
        *ino = (uint64_t)st.st_ino;
        exact = hapaneld_sha256_fd(fd, *bytes, sha) == 0;
    }
    if (fd >= 0) close(fd);
    return exact ? 0 : -1;
}

int app_helper_identity_matches(int dir, const char *name, uint64_t bytes,
                                       const char *sha, uint64_t dev, uint64_t ino) {
    uint64_t actual_bytes = 0, actual_dev = 0, actual_ino = 0;
    char actual_sha[65];
    return app_helper_identity_at(dir, name, &actual_bytes, actual_sha,
                                  &actual_dev, &actual_ino) == 0 &&
        actual_bytes == bytes && actual_dev == dev && actual_ino == ino &&
        strcmp(actual_sha, sha) == 0 ? 0 : -1;
}

/* Report bytes from the fixed live name only when this worker is executing that exact inode. The
 * second metadata/name check prevents a concurrent rename or in-place rewrite from turning the
 * opened file into a stale authority while it is being hashed. */
static int app_helper_self_identity(uint64_t *bytes, char sha[65]) {
    int parent = open_app_helper_parent();
    int fd = parent >= 0
        ? openat(parent, GUARD_APP_HELPER_LIVE, O_RDONLY | O_NOFOLLOW | O_CLOEXEC) : -1;
    struct stat before, after, self, named;
    int exact = bytes && sha && lower_hex_64(helper_build_id()) && fd >= 0 &&
        fstat(fd, &before) == 0 && stat("/proc/self/exe", &self) == 0 &&
        S_ISREG(before.st_mode) && before.st_uid == geteuid() && before.st_gid == getegid() &&
        before.st_nlink == 1 &&
        (before.st_mode & 0777) == 0700 && before.st_size > 0 &&
        (uint64_t)before.st_size <= GUARD_REPLACEMENT_MAX_BINARY_BYTES &&
        before.st_dev == self.st_dev && before.st_ino == self.st_ino;
    if (exact) {
        *bytes = (uint64_t)before.st_size;
        exact = hapaneld_sha256_fd(fd, *bytes, sha) == 0 && fstat(fd, &after) == 0 &&
            fstatat(parent, GUARD_APP_HELPER_LIVE, &named, AT_SYMLINK_NOFOLLOW) == 0 &&
            S_ISREG(named.st_mode) && stat_identity_unchanged_strict(&before, &after) &&
            stat_identity_unchanged_strict(&before, &named);
    }
    if (fd >= 0) close(fd);
    if (parent >= 0) close(parent);
    return exact ? 0 : -1;
}

void cmd_guardself(conn_ctx *ctx, const char *args) {
    if (*args) {
        error_reply(ctx, "ARGS", "self");
        return;
    }
    uint64_t bytes = 0;
    char sha[65];
    if (app_helper_self_identity(&bytes, sha) != 0) {
        error_reply(ctx, "HOLD", "self");
        return;
    }
    char line[192];
    snprintf(line, sizeof line, "OK GUARDSELF 1 %" PRIu64 " %s %s\n",
             bytes, sha, helper_build_id());
    reply(ctx->fd, line);
}

static int seal_app_helper_stage_at(int parent, uint64_t bytes, const char *sha,
                                    uint64_t dev, uint64_t ino) {
    int fd = openat(parent, GUARD_APP_HELPER_STAGE,
        O_RDWR | O_NOFOLLOW | O_CLOEXEC);
    struct stat st;
    int exact = fd >= 0 && fstat(fd, &st) == 0 && S_ISREG(st.st_mode) &&
        st.st_uid == geteuid() && st.st_nlink == 1 && (st.st_mode & 0777) == 0700 &&
        (uint64_t)st.st_size == bytes && (uint64_t)st.st_dev == dev &&
        (uint64_t)st.st_ino == ino && !TEST_FAULT(GUARD_TEST_FAULT_REPLACEMENT_STAGE_FILE_SYNC) &&
        fsync(fd) == 0;
    if (fd >= 0) close(fd);
    if (!exact || TEST_FAULT(GUARD_TEST_FAULT_REPLACEMENT_STAGE_DIR_SYNC) || fsync(parent) != 0)
        return -1;
    return app_helper_identity_matches(parent, GUARD_APP_HELPER_STAGE,
        bytes, sha, dev, ino);
}

int replacement_boot_current(const guard_replacement *replacement) {
    char boot[65];
    return current_boot_nonce(boot) == 0 && strcmp(boot, replacement->boot) == 0;
}

int guard_maintenance_replacement_parent_requested(void) {
    if (!guard_maintenance_supervisor_authoritative()) return 0;
    int dir = open_guard_dir();
    if (dir < 0) return 0;
    guard_replacement replacement;
    /* This only identifies the reaped worker's publication. Do not promote a temporary record. */
    int requested = load_replacement_at(dir, &replacement) == 1 &&
        replacement.phase == GUARD_REPLACEMENT_REQUESTED && replacement.generation == 1 &&
        replacement_boot_current(&replacement);
    close(dir);
    return requested;
}

int replacement_request_topology_exact(const guard_replacement *replacement) {
    int parent = open_app_helper_parent();
    if (parent < 0) return -1;
    int exact = app_helper_identity_matches(parent, GUARD_APP_HELPER_LIVE,
            replacement->old_bytes, replacement->old_sha,
            replacement->old_dev, replacement->old_ino) == 0 &&
        app_helper_identity_matches(parent, GUARD_APP_HELPER_STAGE,
            replacement->new_bytes, replacement->new_sha,
            replacement->new_dev, replacement->new_ino) == 0 &&
        known_file_present(parent, GUARD_APP_HELPER_PREVIOUS) == 0;
    close(parent);
    return exact ? 0 : -1;
}

int replacement_old_caller_exact(const guard_replacement *replacement) {
    if (replacement_request_topology_exact(replacement) != 0) return -1;
#ifndef HAPANELD_TEST_SKIP_SELF_BINDING
    int parent = open_app_helper_parent();
    struct stat self_st, live_st;
    int exact = parent >= 0 && stat("/proc/self/exe", &self_st) == 0 &&
        fstatat(parent, GUARD_APP_HELPER_LIVE, &live_st, AT_SYMLINK_NOFOLLOW) == 0 &&
        self_st.st_dev == live_st.st_dev && self_st.st_ino == live_st.st_ino;
    if (parent >= 0) close(parent);
    return exact ? 0 : -1;
#else
    return 0;
#endif
}

int previous_helper_bytes_exact(int parent, const guard_replacement *replacement) {
    uint64_t bytes = 0, dev = 0, ino = 0;
    char sha[65];
    return app_helper_identity_at(parent, GUARD_APP_HELPER_PREVIOUS,
        &bytes, sha, &dev, &ino) == 0 && bytes == replacement->old_bytes &&
        strcmp(sha, replacement->old_sha) == 0 ? 0 : -1;
}

/* This separate bootstrap never adopts a lease. The exclusive owner lock proves that the old
 * supervisor is gone, including on this boot. Only the untouched pre-swap pair
 * can be aborted; every other Guard artifact or topology remains owned recovery state. */
int stale_replacement_namespace_exact(int dir) {
    int fd = openat(dir, ".", O_RDONLY | O_DIRECTORY | O_NOFOLLOW | O_CLOEXEC);
    DIR *stream = fd >= 0 ? fdopendir(fd) : NULL;
    if (!stream) { if (fd >= 0) close(fd); return 0; }
    int exact = 1;
    unsigned entries = 0;
    errno = 0;
    for (struct dirent *entry = readdir(stream); entry; entry = readdir(stream)) {
        if (++entries > 16 || (strcmp(entry->d_name, ".") != 0 &&
            strcmp(entry->d_name, "..") != 0 &&
            strcmp(entry->d_name, GUARD_OWNER_LOCK) != 0 &&
            strcmp(entry->d_name, GUARD_REPLACEMENT) != 0)) { exact = 0; break; }
        errno = 0;
    }
    if (errno != 0) exact = 0;
    closedir(stream);
    return exact;
}

int stale_helper_identity_exact(int parent, const char *name,
                                       uint64_t bytes, const char *sha,
                                       uint64_t dev, uint64_t ino) {
    int fd = openat(parent, name, O_RDONLY | O_NONBLOCK | O_NOFOLLOW | O_CLOEXEC);
    struct stat before, after, named;
    char actual[65];
    int exact = fd >= 0 && fstat(fd, &before) == 0 && S_ISREG(before.st_mode) &&
        before.st_uid == 0 && before.st_gid == 0 && before.st_nlink == 1 &&
        (before.st_mode & 07777) == 0700 && bytes > 0 &&
        bytes <= GUARD_REPLACEMENT_MAX_BINARY_BYTES && (uint64_t)before.st_size == bytes &&
        (uint64_t)before.st_dev == dev && (uint64_t)before.st_ino == ino &&
        hapaneld_sha256_fd(fd, bytes, actual) == 0 && strcmp(actual, sha) == 0 &&
        fstat(fd, &after) == 0 && fstatat(parent, name, &named, AT_SYMLINK_NOFOLLOW) == 0 &&
        stat_identity_unchanged_strict(&before, &after) &&
        stat_identity_unchanged_strict(&before, &named);
    if (fd >= 0) close(fd);
    return exact;
}

static int stale_replacement_read(int dir, guard_replacement *replacement) {
    int fd = openat(dir, GUARD_REPLACEMENT, O_RDONLY | O_NONBLOCK | O_NOFOLLOW | O_CLOEXEC);
    struct stat before, after, named;
    char bytes[GUARD_MAX_RECORD_BYTES];
    int exact = fd >= 0 && fstat(fd, &before) == 0 && S_ISREG(before.st_mode) &&
        before.st_uid == 0 && before.st_gid == 0 && before.st_nlink == 1 &&
        (before.st_mode & 07777) == 0600 && before.st_size > 0 &&
        before.st_size < (off_t)sizeof bytes;
    size_t used = 0;
    while (exact && used < (size_t)before.st_size) {
        ssize_t count = read(fd, bytes + used, (size_t)before.st_size - used);
        if (count < 0 && errno == EINTR) continue;
        if (count <= 0) { exact = 0; break; }
        used += (size_t)count;
    }
    bytes[used] = '\0';
    exact = exact && fstat(fd, &after) == 0 &&
        fstatat(dir, GUARD_REPLACEMENT, &named, AT_SYMLINK_NOFOLLOW) == 0 &&
        stat_identity_unchanged_strict(&before, &after) &&
        stat_identity_unchanged_strict(&before, &named) &&
        deserialize_replacement(bytes, used, replacement) == 0;
    if (fd >= 0) close(fd);
    return exact;
}

int stale_owner_metadata_safe(int dir) {
    struct stat st;
    if (fstatat(dir, GUARD_OWNER_LOCK, &st, AT_SYMLINK_NOFOLLOW) != 0)
        return errno == ENOENT;
    return S_ISREG(st.st_mode) && st.st_uid == 0 && st.st_gid == 0 &&
        st.st_nlink == 1 && (st.st_mode & 07777) == 0600;
}

/* Compatibility for supervisors predating occupied-FD3 export. Only their exact, already
 * granted pre-swap transaction may be restarted; no ordinary live owner is displaced. */
int stale_replacement_custody_exact(int parent, int dir,
        const guard_replacement *replacement, const struct stat *journal, const char *boot) {
    struct stat current;
    char current_boot[65];
    return current_boot_nonce(current_boot) == 0 && strcmp(boot, current_boot) == 0 &&
        stale_owner_metadata_safe(dir) && stale_replacement_namespace_exact(dir) &&
        fstatat(dir, GUARD_REPLACEMENT, &current, AT_SYMLINK_NOFOLLOW) == 0 &&
        stat_identity_unchanged_strict(journal, &current) &&
        known_file_present(parent, GUARD_APP_HELPER_PREVIOUS) == 0 &&
        known_file_present(parent, GUARD_APP_HELPER_PREVIOUS_TMP) == 0 &&
        stale_helper_identity_exact(parent, GUARD_APP_HELPER_LIVE, replacement->old_bytes,
            replacement->old_sha, replacement->old_dev, replacement->old_ino) &&
        stale_helper_identity_exact(parent, GUARD_APP_HELPER_STAGE, replacement->new_bytes,
            replacement->new_sha, replacement->new_dev, replacement->new_ino);
}

static int retire_stalled_replacement_owner(int parent, int dir,
        const guard_replacement *replacement, const struct stat *journal, const char *boot) {
    if (replacement->phase != GUARD_REPLACEMENT_GRANTED || replacement->generation != 2 ||
        !replacement_boot_current(replacement)) return -1;
    struct sockaddr_un address = { .sun_family = AF_UNIX };
    memcpy(address.sun_path + 1, SOCK_NAME, sizeof SOCK_NAME - 1);
    struct ucred peer;
    socklen_t peer_size = sizeof peer;
    int worker = -1, supervisor = -1, result = -1;
    int socket_fd = guard_connect_socket_bounded(&address,
        (socklen_t)(offsetof(struct sockaddr_un, sun_path) + sizeof SOCK_NAME), GUARD_STALE_CONNECT_TIMEOUT_MS);
    if (socket_fd < 0 || getsockopt(socket_fd, SOL_SOCKET, SO_PEERCRED, &peer, &peer_size) != 0 ||
        peer.uid != 0 || peer.pid <= 1 || peer.pid == getpid()) goto done;
    char path[64], record[1024], state;
    snprintf(path, sizeof path, "/proc/%ld", (long)peer.pid);
    worker = open(path, O_RDONLY | O_DIRECTORY | O_CLOEXEC);
    int status = worker >= 0 ? openat(worker, "stat", O_RDONLY | O_CLOEXEC) : -1;
    ssize_t used = status >= 0 ? read(status, record, sizeof record - 1) : -1;
    if (status >= 0) close(status);
    if (used <= 0) goto done;
    record[used] = 0;
    char *tail = strrchr(record, ')');
    long parent_pid;
    if (!tail || sscanf(tail + 1, " %c %ld", &state, &parent_pid) != 2 ||
        parent_pid <= 1 || parent_pid > INT_MAX || parent_pid == getpid() || state == 'Z') goto done;
    snprintf(path, sizeof path, "/proc/%ld", parent_pid);
    supervisor = open(path, O_RDONLY | O_DIRECTORY | O_CLOEXEC);
    struct stat pinned, reached, old, worker_exe, fd3, null, owner;
    if (supervisor < 0 || fstat(supervisor, &pinned) != 0 || pinned.st_uid != 0 ||
        fstatat(supervisor, "exe", &old, 0) != 0 ||
        fstatat(worker, "exe", &worker_exe, 0) != 0 ||
        (uint64_t)old.st_dev != replacement->old_dev ||
        (uint64_t)old.st_ino != replacement->old_ino ||
        worker_exe.st_dev != old.st_dev || worker_exe.st_ino != old.st_ino ||
        fstatat(supervisor, "fd/3", &fd3, 0) != 0 || stat("/dev/null", &null) != 0 ||
        !S_ISCHR(fd3.st_mode) || fd3.st_dev != null.st_dev || fd3.st_ino != null.st_ino ||
        fstatat(dir, GUARD_OWNER_LOCK, &owner, AT_SYMLINK_NOFOLLOW) != 0) goto done;
    int command = openat(supervisor, "cmdline", O_RDONLY | O_CLOEXEC);
    used = command >= 0 ? read(command, record, sizeof record) : -1;
    if (command >= 0) close(command);
    if (used <= 0 || record[used - 1] != 0) goto done;
    size_t first = strnlen(record, (size_t)used) + 1;
    if (first >= (size_t)used) goto done;
    size_t arguments = (size_t)used - first;
    int supervise = arguments == sizeof "--supervise" &&
        memcmp(record + first, "--supervise", sizeof "--supervise") == 0;
    int app_lease = arguments == sizeof "--supervise-app-lease" + 65 &&
        memcmp(record + first, "--supervise-app-lease", sizeof "--supervise-app-lease") == 0 &&
        lower_hex_64(record + first + sizeof "--supervise-app-lease");
    if (!supervise && !app_lease) goto done;
    int owner_found = 0;
    for (int fd = 4; fd < 1024; fd++) {
        char name[32]; struct stat held;
        snprintf(name, sizeof name, "fd/%d", fd);
        if (fstatat(supervisor, name, &held, 0) == 0 &&
            held.st_dev == owner.st_dev && held.st_ino == owner.st_ino) { owner_found = 1; break; }
    }
    uint64_t started, checked;
    if (!owner_found || process_start_ticks((pid_t)parent_pid, &started) != 1 ||
        fstatat(supervisor, "exe", &old, 0) != 0 ||
        (uint64_t)old.st_dev != replacement->old_dev || (uint64_t)old.st_ino != replacement->old_ino ||
        stat(path, &reached) != 0 || reached.st_dev != pinned.st_dev || reached.st_ino != pinned.st_ino ||
        process_start_ticks((pid_t)parent_pid, &checked) != 1 || checked != started ||
        !stale_replacement_custody_exact(parent, dir, replacement, journal, boot) ||
        fstatat(worker, "exe", &worker_exe, 0) != 0 ||
        worker_exe.st_dev != old.st_dev || worker_exe.st_ino != old.st_ino ||
        stat(path, &reached) != 0 || reached.st_dev != pinned.st_dev || reached.st_ino != pinned.st_ino ||
        process_start_ticks((pid_t)parent_pid, &checked) != 1 || checked != started ||
        kill((pid_t)parent_pid, SIGTERM) != 0) goto done;
    /* The worker inherits the owner lease and has PDEATHSIG. Acquire only after both have
     * released custody; a stuck worker keeps the journal and candidate untouched. */
    for (unsigned attempt = 0; attempt < 200; attempt++) {
        struct stat still_executing;
        if (fstatat(worker, "exe", &still_executing, 0) != 0 && (errno == ENOENT || errno == ESRCH) &&
            acquire_owner_lock(dir) == 0) { result = 0; break; }
        usleep(10000);
    }
done:
    if (socket_fd >= 0) close(socket_fd);
    if (worker >= 0) close(worker);
    if (supervisor >= 0) close(supervisor);
    return result;
}

int guard_maintenance_reconcile_stale_replacement(void) {
    if (geteuid() != 0) return -1;
    helper_transaction_lock transaction;
    if (acquire_helper_transaction_lock(&transaction) != HELPER_TRANSACTION_LOCK_ACQUIRED)
        return -1;
    pthread_mutex_lock(&guard_lock);
    /* Do not chmod an unsafe existing namespace, block on a directory flock, or touch a
     * live owner's lease. The fixed bootstrap holds transaction -> directory -> owner. */
    int parent = open_app_helper_parent();
    int dir = -1, result = -1;
    struct stat directory, journal, journal_after;
    if (parent < 0 || (mkdirat(parent, GUARD_DIR_NAME, 0700) != 0 && errno != EEXIST))
        goto done;
    dir = openat(parent, GUARD_DIR_NAME, O_RDONLY | O_DIRECTORY | O_NOFOLLOW | O_CLOEXEC);
    if (dir < 0 || fstat(dir, &directory) != 0 || !S_ISDIR(directory.st_mode) ||
        directory.st_uid != 0 || directory.st_gid != 0 ||
        (directory.st_mode & 07777) != 0700 || guard_flock_dir_briefly(dir) != 0 ||
        !stale_owner_metadata_safe(dir)) goto done;
    if (known_file_present(dir, GUARD_REPLACEMENT_TMP) == 1) { result = guard_reconcile_prior_boot_stale_tmp_at(parent, dir) == 0 ? 1 : -1; goto done; }
    int present = known_file_present(dir, GUARD_REPLACEMENT);
    if (present == 0) {
        if (acquire_owner_lock(dir) == 0 && retirement_owner_lock_exact(dir) &&
            empty_inventory_safe(dir)) result = 0;
        goto done;
    }
    guard_replacement replacement;
    char boot[65];
    if (present != 1 || known_file_present(dir, GUARD_OWNER_LOCK) != 1 ||
        !stale_replacement_namespace_exact(dir) ||
        fstatat(dir, GUARD_REPLACEMENT, &journal, AT_SYMLINK_NOFOLLOW) != 0 ||
        !S_ISREG(journal.st_mode) || journal.st_uid != 0 || journal.st_gid != 0 ||
        (journal.st_mode & 07777) != 0600 || journal.st_nlink != 1 ||
        !stale_replacement_read(dir, &replacement) || current_boot_nonce(boot) != 0) goto done;
    int prior_boot = strcmp(boot, replacement.boot) != 0;
    int clean_pre = ((replacement.phase == GUARD_REPLACEMENT_REQUESTED && replacement.generation == 1) ||
        (replacement.phase == GUARD_REPLACEMENT_GRANTED && replacement.generation == 2)) &&
        known_file_present(parent, GUARD_APP_HELPER_PREVIOUS) == 0 &&
        known_file_present(parent, GUARD_APP_HELPER_PREVIOUS_TMP) == 0 &&
        stale_helper_identity_exact(parent, GUARD_APP_HELPER_LIVE, replacement.old_bytes,
            replacement.old_sha, replacement.old_dev, replacement.old_ino) &&
        stale_helper_identity_exact(parent, GUARD_APP_HELPER_STAGE, replacement.new_bytes,
            replacement.new_sha, replacement.new_dev, replacement.new_ino);
    int prior_backup = prior_boot && !clean_pre &&
        guard_prior_boot_topology_exact(parent, &replacement, NULL, NULL, NULL, NULL, NULL, NULL, NULL);
    if ((!clean_pre && !prior_backup) ||
        fstatat(dir, GUARD_REPLACEMENT, &journal_after, AT_SYMLINK_NOFOLLOW) != 0 ||
        !stat_identity_unchanged_strict(&journal, &journal_after) ||
        !stale_replacement_namespace_exact(dir)) goto done;
    if (acquire_owner_lock(dir) != 0 &&
        retire_stalled_replacement_owner(parent, dir, &replacement, &journal, boot) != 0) goto done;
    /* The incumbent is now gone. Recheck every recorded byte and inode under its actual lease. */
    if (!retirement_owner_lock_exact(dir)) goto done;
    if (prior_backup) {
        if (guard_reconcile_prior_boot_stale_at(parent, dir, &replacement, &journal, boot) == 0) result = 1;
        goto done;
    }
    if (!stale_replacement_custody_exact(parent, dir, &replacement, &journal, boot)) goto done;
    if (!TEST_FAULT(GUARD_TEST_FAULT_STALE_REPLACEMENT_UNLINK)) {
        guard_empty_sync_mark_pending();
        if (unlinkat(dir, GUARD_REPLACEMENT, 0) == 0 &&
            !TEST_FAULT(GUARD_TEST_FAULT_STALE_REPLACEMENT_DIR_SYNC) && fsync(dir) == 0) {
            guard_empty_sync_clear_durable();
            result = 1;
        }
    }
done:
    if (dir >= 0) close(dir);
    if (parent >= 0) close(parent);
    pthread_mutex_unlock(&guard_lock);
    if (release_helper_transaction_lock(&transaction) != 0) result = -1;
    return result;
}

int guard_maintenance_replacement_startup_reconcile_app(char nonce[65]) {
    if (!nonce) return -1;
    nonce[0] = '\0';
    pthread_mutex_lock(&guard_lock);
    int dir = open_guard_dir();
    if (dir < 0 || acquire_owner_lock(dir) != 0) {
        if (dir >= 0) close(dir);
        pthread_mutex_unlock(&guard_lock);
        return -1;
    }
    guard_replacement replacement;
    int loaded = load_replacement_reconciled(dir, &replacement);
    if (loaded == 0) {
        close(dir);
        pthread_mutex_unlock(&guard_lock);
        return 0;
    }
    int parent = open_app_helper_parent();
    int previous = parent >= 0 ? known_file_present(parent, GUARD_APP_HELPER_PREVIOUS) : -1;
    int previous_tmp = parent >= 0 ? known_file_present(parent, GUARD_APP_HELPER_PREVIOUS_TMP) : -1;
    int stage = parent >= 0 ? known_file_present(parent, GUARD_APP_HELPER_STAGE) : -1;
    char boot[65];
    int have_boot = loaded == 1 && current_boot_nonce(boot) == 0;
    int same_boot = have_boot && strcmp(boot, replacement.boot) == 0;
    int prior_boot = have_boot && strcmp(boot, replacement.boot) != 0;
    int result = -1;
    if (loaded != 1 || !have_boot || (prior_boot && (replacement.phase == GUARD_REPLACEMENT_REQUESTED ||
        (replacement.phase == GUARD_REPLACEMENT_GRANTED && previous == 0 && previous_tmp == 0)))) goto reconcile_done;
    int old_live = 0, new_live = 0, exact_stage = 0, exact_previous = 0;
    int prior_exact = guard_prior_boot_topology_exact(parent, &replacement, &old_live, &new_live,
        &exact_stage, &stage, &previous, &exact_previous, &previous_tmp);
    if (prior_boot) {
        result = prior_exact ? guard_reconcile_prior_boot_replacement_at(parent, dir, &replacement,
            old_live, new_live, exact_stage, stage, previous, exact_previous, previous_tmp, 0) : -1;
    } else if (same_boot && (replacement.phase == GUARD_REPLACEMENT_REQUESTED ||
        replacement.phase == GUARD_REPLACEMENT_GRANTED || replacement.phase == GUARD_REPLACEMENT_BACKUP_DURABLE) &&
        old_live && exact_stage && (previous == 0 || exact_previous) &&
        (previous_tmp == 0 || guard_previous_tmp_safe(parent, replacement.old_bytes))) {
        int cleaned = (previous_tmp == 0 || unlinkat(parent, GUARD_APP_HELPER_PREVIOUS_TMP, 0) == 0) &&
            (previous == 0 || unlinkat(parent, GUARD_APP_HELPER_PREVIOUS, 0) == 0) &&
            ((previous == 0 && previous_tmp == 0) || fsync(parent) == 0);
        if (cleaned && (replacement.phase != GUARD_REPLACEMENT_BACKUP_DURABLE || !TEST_FAULT(GUARD_TEST_FAULT_REPLACEMENT_ABORT_AFTER_PREVIOUS))) {
            guard_empty_sync_mark_pending();
            if (unlinkat(dir, GUARD_REPLACEMENT, 0) == 0 && fsync(dir) == 0) {
                guard_empty_sync_clear_durable();
                result = 0;
            }
        }
    } else if (same_boot && (replacement.phase == GUARD_REPLACEMENT_BACKUP_DURABLE ||
        replacement.phase == GUARD_REPLACEMENT_SWAPPED) && new_live && stage == 0 && exact_previous) {
        int durable = 1;
        if (replacement.phase == GUARD_REPLACEMENT_BACKUP_DURABLE) {
            replacement.phase = GUARD_REPLACEMENT_SWAPPED;
            replacement.generation++;
            durable = store_replacement_at(dir, &replacement) == GUARD_PUBLISH_COMMITTED;
        }
        if (replacement.phase == GUARD_REPLACEMENT_SWAPPED && durable) {
            snprintf(nonce, 65, "%s", replacement.nonce);
            result = 1;
        }
    } else if (same_boot && replacement.phase == GUARD_REPLACEMENT_SWAPPED && new_live && stage == 0 &&
        previous == 0) {
        guard_empty_sync_mark_pending();
        if (unlinkat(dir, GUARD_REPLACEMENT, 0) == 0 && fsync(dir) == 0) {
            guard_empty_sync_clear_durable();
            result = 0;
        }
    }
reconcile_done:
    if (parent >= 0) close(parent);
    close(dir);
    pthread_mutex_unlock(&guard_lock);
    return result;
}

static int read_replacement_ticket(char ticket[65]) {
    int fd = open("/dev/urandom", O_RDONLY | O_NOFOLLOW | O_CLOEXEC);
    if (fd < 0) return -1;
    unsigned char random[32];
    size_t used = 0;
    while (used < sizeof random) {
        ssize_t count = read(fd, random + used, sizeof random - used);
        if (count < 0 && errno == EINTR) continue;
        if (count <= 0) { close(fd); return -1; }
        used += (size_t)count;
    }
    close(fd);
    hapaneld_sha256_hex(random, ticket);
    return 0;
}

/* Called with guard_lock held. A matching permit can be submitted or fenced once. */
static int consume_replacement_ticket(const char *nonce, const char *ticket) {
    if (strcmp(replacement_ticket_nonce, nonce) != 0 || strcmp(replacement_ticket, ticket) != 0)
        return 0;
    replacement_ticket_nonce[0] = '\0';
    replacement_ticket[0] = '\0';
    return 1;
}

static void cmd_guardretire_ticket(conn_ctx *ctx, const char *nonce, const char *ticket,
                                   const char *incumbent_build) {
    if (strcmp(helper_build_id(), incumbent_build) != 0) {
        error_reply(ctx, "STALE", "replacement");
        return;
    }
    pthread_mutex_lock(&guard_lock);
    int dir = open_guard_dir();
    int ready = guard_initialized && guard_worker_retirement && dir >= 0 &&
        known_file_present(dir, GUARD_REPLACEMENT) == 0 &&
        known_file_present(dir, GUARD_REPLACEMENT_TMP) == 0;
    if (dir >= 0) close(dir);
    if (!ready) {
        pthread_mutex_unlock(&guard_lock);
        error_reply(ctx, "HOLD", "replacement");
        return;
    }
    const char *kind = "FENCED";
    if (ticket) {
        /* A mismatching permit is already fenced, including after worker restart. */
        (void)consume_replacement_ticket(nonce, ticket);
    } else {
        if (strcmp(replacement_ticket_nonce, nonce) != 0) {
            if (read_replacement_ticket(replacement_ticket) != 0) {
                pthread_mutex_unlock(&guard_lock);
                error_reply(ctx, "HOLD", "replacement");
                return;
            }
            memcpy(replacement_ticket_nonce, nonce, sizeof replacement_ticket_nonce);
        }
        kind = "TICKET";
        ticket = replacement_ticket;
    }
    char line[160];
    snprintf(line, sizeof line, "OK GUARDRETIRE 3 %s %s %s\n", kind, nonce, ticket);
    pthread_mutex_unlock(&guard_lock);
    reply(ctx->fd, line);
}

static void cmd_guardretire_app(conn_ctx *ctx, const char *args) {
    char storage[513], *tokens[5];
    int count = split_tokens(args, storage, tokens, 5);
    if (count == 1 && strcmp(tokens[0], "APP_CAPS") == 0) {
        reply(ctx->fd, "OK GUARDRETIRE 3 APP_PRESERVE\n");
        return;
    }
    if (count == 3 && strcmp(tokens[0], "APP_TICKET") == 0 &&
        lower_hex_64(tokens[1]) && lower_hex_64(tokens[2])) {
        cmd_guardretire_ticket(ctx, tokens[1], NULL, tokens[2]);
        return;
    }
    if (count == 4 && strcmp(tokens[0], "APP_RECONCILE") == 0 &&
        lower_hex_64(tokens[1]) && lower_hex_64(tokens[2]) && lower_hex_64(tokens[3])) {
        cmd_guardretire_ticket(ctx, tokens[1], tokens[2], tokens[3]);
        return;
    }
    int preserve_adb = (count == 4 || count == 5) && strcmp(tokens[0], "APP_PRESERVE") == 0;
    int ticketed = preserve_adb && count == 5;
    if ((!preserve_adb && (count != 4 || strcmp(tokens[0], "APP") != 0)) ||
        (ticketed && !lower_hex_64(tokens[4])) ||
        !lower_hex_64(tokens[1]) || !lower_hex_64(tokens[2]) || !lower_hex_64(tokens[3])) {
        error_reply(ctx, "ARGS", "retire");
        return;
    }
    if (pthread_mutex_trylock(&package_gate) != 0) {
        error_reply(ctx, "BUSY", "replacement");
        return;
    }
    helper_transaction_lock transaction_lock;
    int transaction = acquire_helper_transaction_lock(&transaction_lock);
    if (transaction != HELPER_TRANSACTION_LOCK_ACQUIRED) {
        pthread_mutex_unlock(&package_gate);
        error_reply(ctx, transaction == HELPER_TRANSACTION_LOCK_BUSY ? "BUSY" : "HOLD",
                    "replacement");
        return;
    }
    if (!guard_admission_ready(ctx)) {
        (void)release_helper_transaction_lock(&transaction_lock);
        pthread_mutex_unlock(&package_gate);
        return;
    }
    if (preserve_adb && (!guard_worker_retirement || adb_recovery_worker_replacement_blocked())) {
        (void)release_helper_transaction_lock(&transaction_lock);
        pthread_mutex_unlock(&package_gate);
        error_reply(ctx, "BUSY", "replacement");
        return;
    }
    pthread_mutex_lock(&guard_lock);
    if (ticketed && !consume_replacement_ticket(tokens[1], tokens[4])) {
        pthread_mutex_unlock(&guard_lock);
        (void)release_helper_transaction_lock(&transaction_lock);
        pthread_mutex_unlock(&package_gate);
        error_reply(ctx, "STALE", "replacement");
        return;
    }
    int dir = open_guard_dir();
    int safe = dir >= 0 && replacement_namespace_empty(dir);
    if (!safe) {
        if (dir >= 0) close(dir);
        pthread_mutex_unlock(&guard_lock);
        (void)release_helper_transaction_lock(&transaction_lock);
        pthread_mutex_unlock(&package_gate);
        error_reply(ctx, "ARMED", "replacement");
        return;
    }
    int parent = open_app_helper_parent();
    guard_replacement replacement;
    memset(&replacement, 0, sizeof replacement);
    int valid = parent >= 0 && current_boot_nonce(replacement.boot) == 0;
    replacement.phase = GUARD_REPLACEMENT_REQUESTED;
    replacement.generation = 1;
    snprintf(replacement.nonce, sizeof replacement.nonce, "%s", tokens[1]);
    snprintf(replacement.new_build, sizeof replacement.new_build, "%s", tokens[3]);
    if (valid) valid = app_helper_identity_at(parent, GUARD_APP_HELPER_LIVE,
        &replacement.old_bytes, replacement.old_sha,
        &replacement.old_dev, &replacement.old_ino) == 0;
    if (valid) valid = app_helper_identity_at(parent, GUARD_APP_HELPER_STAGE,
        &replacement.new_bytes, replacement.new_sha,
        &replacement.new_dev, &replacement.new_ino) == 0 &&
        strcmp(replacement.new_sha, tokens[2]) == 0 &&
        strcmp(replacement.old_sha, replacement.new_sha) != 0;
    const char *refusal = "replacement";
    if (valid && replacement_old_caller_exact(&replacement) != 0) {
        valid = 0;
        refusal = "topology";
    }
    if (valid) valid = seal_app_helper_stage_at(parent, replacement.new_bytes,
        replacement.new_sha, replacement.new_dev, replacement.new_ino) == 0;
    if (parent >= 0) close(parent);
    /* Let the parent check the final record if the worker dies during publication. */
    if (valid && preserve_adb)
        atomic_store(guard_worker_retirement, GUARD_WORKER_PUBLISHING_PRESERVING_ADB);
    int published = valid ? store_replacement_at(dir, &replacement) : GUARD_PUBLISH_FAILED;
    if (guard_worker_retirement && published == GUARD_PUBLISH_COMMITTED)
        atomic_store(guard_worker_retirement, preserve_adb
            ? GUARD_WORKER_RETIRE_PRESERVING_ADB : GUARD_WORKER_RETIRE_LEGACY);
    else if (valid && preserve_adb && published == GUARD_PUBLISH_FAILED)
        atomic_store(guard_worker_retirement, 0);
    if (dir >= 0) close(dir);
    if (published != GUARD_PUBLISH_COMMITTED) {
        pthread_mutex_unlock(&guard_lock);
        (void)release_helper_transaction_lock(&transaction_lock);
        pthread_mutex_unlock(&package_gate);
        error_reply(ctx, published == GUARD_PUBLISH_INDETERMINATE ? "INDETERMINATE" : "HOLD",
                    refusal);
        return;
    }
    (void)release_helper_transaction_lock(&transaction_lock);
    guard_initialized = 0;
    /* Keep guard_lock held through process death: the durable fence closes admission before reply. */
    (void)reply(ctx->fd, "OK GUARDRETIRE 1 REQUESTED\n");
    _exit(GUARD_REPLACEMENT_EXIT);
}

static void cmd_guardretire_terminal(conn_ctx *ctx, const char *args) {
    char storage[513], *tokens[4];
    int count = split_tokens(args, storage, tokens, 4);
    uint64_t generation = 0;
    if (count != 4 || strcmp(tokens[0], "TERMINAL") != 0 ||
        !lower_hex_64(tokens[1]) ||
        parse_u64(tokens[2], 1, UINT64_MAX - 1, &generation) != 0 ||
        !lower_hex_64(tokens[3])) {
        error_reply(ctx, "ARGS", "retire");
        return;
    }
    if (!guard_initialized) {
        error_reply(ctx, "HOLD", "retirement");
        return;
    }
    if (pthread_mutex_trylock(&package_gate) != 0) {
        error_reply(ctx, "HOLD", "retirement");
        return;
    }
    pthread_mutex_lock(&guard_lock);
    int dir = open_guard_dir();
    guard_plan plan;
    guard_journal journal;
    int raw_manifest = dir >= 0 ? load_plan_at(dir, GUARD_MANIFEST, &plan) : -1;
    int raw_journal = dir >= 0 ? load_journal_at(dir, &journal) : -1;
    if (raw_journal == 1 && journal.phase == GUARD_PHASE_RETIRING) {
        int evidence_match = strcmp(journal.session, tokens[1]) == 0 &&
            strcmp(journal.retirement_sha, tokens[3]) == 0;
        if (dir >= 0) close(dir);
        pthread_mutex_unlock(&guard_lock);
        pthread_mutex_unlock(&package_gate);
        if (!evidence_match) error_reply(ctx, "MISMATCH", "evidence");
        else error_reply(ctx, "STALE", "retirement");
        return;
    }
    int loaded = raw_manifest >= 0 && raw_journal >= 0
        ? load_manifest_reconciled(dir, &plan, &journal, 0) : -1;
    if (loaded != 1) {
        if (dir >= 0) close(dir);
        pthread_mutex_unlock(&guard_lock);
        pthread_mutex_unlock(&package_gate);
        error_reply(ctx, loaded == 0 ? "STATE" : "HOLD", "retirement");
        return;
    }
    if (strcmp(plan.session, tokens[1]) != 0) {
        close(dir);
        pthread_mutex_unlock(&guard_lock);
        pthread_mutex_unlock(&package_gate);
        error_reply(ctx, "MISMATCH", "evidence");
        return;
    }
    if (!guard_caller_owns_plan(ctx, &plan)) {
        close(dir);
        pthread_mutex_unlock(&guard_lock);
        pthread_mutex_unlock(&package_gate);
        error_reply(ctx, "STATE", "package");
        return;
    }
    if (journal.generation != generation) {
        close(dir);
        pthread_mutex_unlock(&guard_lock);
        pthread_mutex_unlock(&package_gate);
        error_reply(ctx, "STALE", "retirement");
        return;
    }
    if (journal.phase != GUARD_PHASE_FINALIZED) {
        int hold = journal.phase == GUARD_PHASE_AMBIGUOUS;
        close(dir);
        pthread_mutex_unlock(&guard_lock);
        pthread_mutex_unlock(&package_gate);
        error_reply(ctx, hold ? "HOLD" : "STATE", "retirement");
        return;
    }
    char evidence_sha[65];
    int exact = finalized_retirement_preflight(dir, &plan, &journal, 0) &&
        guard_evidence_sha(&plan, &journal, evidence_sha) == 0;
    if (!exact) {
        close(dir);
        pthread_mutex_unlock(&guard_lock);
        pthread_mutex_unlock(&package_gate);
        error_reply(ctx, "HOLD", "retirement");
        return;
    }
    if (strcmp(evidence_sha, tokens[3]) != 0) {
        close(dir);
        pthread_mutex_unlock(&guard_lock);
        pthread_mutex_unlock(&package_gate);
        error_reply(ctx, "MISMATCH", "evidence");
        return;
    }
    journal.generation++;
    journal.phase = GUARD_PHASE_RETIRING;
    snprintf(journal.retirement_sha, sizeof journal.retirement_sha, "%s", evidence_sha);
    int published = store_journal_at(dir, &journal);
    if (published != GUARD_PUBLISH_COMMITTED) {
        close(dir);
        pthread_mutex_unlock(&guard_lock);
        pthread_mutex_unlock(&package_gate);
        error_reply(ctx, "INDETERMINATE", "retirement");
        return;
    }
    int retired = reconcile_terminal_retirement_at(dir);
    close(dir);
    pthread_mutex_unlock(&guard_lock);
    pthread_mutex_unlock(&package_gate);
    if (retired != 1) {
        error_reply(ctx, "INDETERMINATE", "retirement");
        return;
    }
    char reply_line[160];
    snprintf(reply_line, sizeof reply_line, "OK GUARDRETIRE %" PRIu64 " EMPTY\n",
             generation + 1);
    reply(ctx->fd, reply_line);
}

void cmd_guardretire(conn_ctx *ctx, const char *args) {
    if (strncmp(args, "TERMINAL", 8) == 0 &&
        (args[8] == '\0' || args[8] == ' ' || args[8] == '\t'))
        cmd_guardretire_terminal(ctx, args);
    else
        cmd_guardretire_app(ctx, args);
}

int guard_maintenance_retire_uninstalled(void) {
    if (!guard_maintenance_supervisor_authoritative() || !helper_app_data_absent()) return -1;
    helper_transaction_lock lease;
    if (acquire_helper_transaction_lock(&lease) != HELPER_TRANSACTION_LOCK_ACQUIRED) return -1;
    pthread_mutex_lock(&guard_lock);
    int parent = open_app_helper_parent();
    struct stat self, live;
    int exact = parent >= 0 && stat("/proc/self/exe", &self) == 0 &&
        fstatat(parent, GUARD_APP_HELPER_LIVE, &live, AT_SYMLINK_NOFOLLOW) == 0 &&
        S_ISREG(live.st_mode) && live.st_uid == geteuid() && live.st_nlink == 1 &&
        self.st_dev == live.st_dev && self.st_ino == live.st_ino;
    int dir = exact ? open_guard_dir() : -1;
    exact = exact && dir >= 0 && acquire_owner_lock(dir) == 0 &&
        retirement_owner_lock_exact(dir) && helper_app_data_absent();
    if (exact) {
        guard_plan plan;
        guard_journal journal;
        int manifest = load_plan_at(dir, GUARD_MANIFEST, &plan);
        int stored = load_journal_at(dir, &journal);
        // A completed Guard session no longer needs the uninstalled app's live DB/installed APK.
        // Keep its signed artifacts and durable terminal journal checks before discarding custody.
        if (manifest == 1 && stored == 1 && journal.phase == GUARD_PHASE_FINALIZED &&
            journal_matches_plan(&plan, &journal) &&
            finalized_retirement_preflight(dir, &plan, &journal, 1)) {
            char evidence[65];
            exact = guard_evidence_sha(&plan, &journal, evidence) == 0;
            if (exact) {
                journal.generation++;
                journal.phase = GUARD_PHASE_RETIRING;
                snprintf(journal.retirement_sha, sizeof journal.retirement_sha, "%s", evidence);
                exact = store_journal_at(dir, &journal) == GUARD_PUBLISH_COMMITTED;
            }
        }
        exact = exact && reconcile_terminal_retirement_at(dir) >= 0 &&
            replacement_namespace_empty(dir);
    }
    // Unknown entries, active plans and interrupted Companion restores retain their custody.
    if (exact) exact = companion_retire_uninstalled() == 0;
    static const char *const remnants[] = {
        GUARD_APP_HELPER_STAGE, GUARD_APP_HELPER_PREVIOUS, GUARD_APP_HELPER_PREVIOUS_TMP,
    };
    for (size_t i = 0; exact && i < sizeof remnants / sizeof remnants[0]; i++) {
        struct stat st;
        if (fstatat(parent, remnants[i], &st, AT_SYMLINK_NOFOLLOW) != 0) {
            if (errno != ENOENT) exact = 0;
        } else if (!S_ISREG(st.st_mode) || st.st_uid != geteuid() || st.st_nlink != 1 ||
                   unlinkat(parent, remnants[i], 0) != 0) exact = 0;
    }
    const char *guard_parent = GUARD_PARENT;
#ifdef HAPANELD_TEST
    const char *test_parent = getenv("HAPANELD_GUARD_TEST_PARENT");
    if (test_parent && *test_parent) guard_parent = test_parent;
#endif
    int state_parent = exact ? open(guard_parent, O_RDONLY | O_DIRECTORY | O_NOFOLLOW | O_CLOEXEC) : -1;
    struct stat held, named;
    exact = exact && state_parent >= 0 && fstat(dir, &held) == 0 &&
        fstatat(state_parent, GUARD_DIR_NAME, &named, AT_SYMLINK_NOFOLLOW) == 0 &&
        held.st_dev == named.st_dev && held.st_ino == named.st_ino && helper_app_data_absent();
    if (exact) {
        exact = unlinkat(dir, GUARD_OWNER_LOCK, 0) == 0 && fsync(dir) == 0;
        close(guard_owner_fd);
        guard_owner_fd = -1;
        exact = exact && unlinkat(state_parent, GUARD_DIR_NAME, AT_REMOVEDIR) == 0 &&
            fsync(state_parent) == 0;
    }
    // Last mutation: a crash before this point leaves a launchable binary that can retry cleanup.
    if (exact) exact = helper_app_data_absent() &&
        fstatat(parent, GUARD_APP_HELPER_LIVE, &named, AT_SYMLINK_NOFOLLOW) == 0 &&
        named.st_dev == live.st_dev && named.st_ino == live.st_ino &&
        unlinkat(parent, GUARD_APP_HELPER_LIVE, 0) == 0;
    if (exact) (void)fsync(parent);
    if (state_parent >= 0) close(state_parent);
    if (dir >= 0) close(dir);
    if (parent >= 0) close(parent);
    pthread_mutex_unlock(&guard_lock);
    (void)release_helper_transaction_lock(&lease);
    return exact ? 0 : -1;
}

#ifdef HAPANELD_TEST
void guard_test_set_fault(enum guard_test_fault fault) { test_fault = fault; }
void guard_test_set_supervised(int supervised) { guard_maintenance_set_supervised(supervised); }
void guard_test_set_pm_process_state(int state) { test_pm_process_state = state; }
void guard_test_set_app_autonomous_profile(int enabled) {
    test_app_autonomous_profile = enabled == 1;
}

static void remove_test_file(const char *name) {
    int dir = open_guard_dir();
    if (dir >= 0) { (void)remove_fixed_nondir(dir, name); close(dir); }
}

void guard_test_reset(void) {
    pthread_mutex_lock(&guard_lock);
    if (guard_owner_fd >= 0) { close(guard_owner_fd); guard_owner_fd = -1; }
    static const char *const names[] = {
        GUARD_DRAFT, GUARD_DRAFT_TMP, GUARD_MANIFEST, GUARD_MANIFEST_TMP,
        GUARD_JOURNAL, GUARD_JOURNAL_TMP, GUARD_CAPTURE, GUARD_CAPTURE_TMP,
        GUARD_A_APK, GUARD_B_APK,
        GUARD_A_UPLOAD, GUARD_B_UPLOAD, GUARD_BASELINE, GUARD_BASELINE_TMP,
        GUARD_PREMIGRATE, GUARD_PREMIGRATE_TMP, GUARD_B_PRIMARY, GUARD_B_PRIMARY_TMP,
        GUARD_HEALTH_COPY, GUARD_HEALTH_COPY_TMP,
        GUARD_SETTINGS, GUARD_SETTINGS_UPLOAD,
    };
    for (size_t i = 0; i < sizeof names / sizeof names[0]; i++) remove_test_file(names[i]);
    (void)unlink(GUARD_APP_HELPER_PARENT "/" GUARD_APP_HELPER_LIVE);
    (void)unlink(GUARD_APP_HELPER_PARENT "/" GUARD_APP_HELPER_STAGE);
    (void)unlink(GUARD_APP_HELPER_PARENT "/" GUARD_APP_HELPER_PREVIOUS);
    (void)unlink(GUARD_APP_HELPER_PARENT "/" GUARD_APP_HELPER_PREVIOUS_TMP);
    (void)unlink(HELPER_TRANSACTION_LOCK_PARENT "/" HELPER_TRANSACTION_LOCK_NAME "/"
                 HELPER_TRANSACTION_LOCK_PID);
    (void)rmdir(HELPER_TRANSACTION_LOCK_PARENT "/" HELPER_TRANSACTION_LOCK_NAME);
    test_fault = GUARD_TEST_FAULT_NONE;
    guard_test_set_now_ms(0);
    test_pm_process_state = 0;
    test_app_autonomous_profile = 0;
    guard_initialized = 0;
    guard_empty_sync_mark_pending();
    guard_maintenance_set_supervised(0);
    pthread_mutex_unlock(&guard_lock);
}

int guard_test_reconcile(void) { return guard_maintenance_init(); }
int guard_test_restore_baseline_now(void) {
    pthread_mutex_lock(&guard_lock);
    int dir = open_guard_dir();
    guard_plan plan;
    guard_journal journal;
    int loaded = dir >= 0 ? load_manifest_reconciled(dir, &plan, &journal, 0) : -1;
    int restored = loaded == 1 ? restore_baseline_primary(dir, &plan, &journal) : -1;
    if (dir >= 0) close(dir);
    pthread_mutex_unlock(&guard_lock);
    return restored;
}
int guard_test_final_restore_receipt_exact(void) {
    pthread_mutex_lock(&guard_lock);
    int dir = open_guard_dir();
    guard_plan plan;
    guard_journal journal;
    int loaded = dir >= 0 ? load_manifest_reconciled(dir, &plan, &journal, 0) : -1;
    int exact = loaded == 1 ? final_restore_receipt_exact(&plan, &journal) : -1;
    if (dir >= 0) close(dir);
    pthread_mutex_unlock(&guard_lock);
    return exact;
}
void guard_test_drop_runtime(void) {
    pthread_mutex_lock(&guard_lock);
    if (guard_owner_fd >= 0) close(guard_owner_fd);
    guard_owner_fd = -1;
    guard_initialized = 0;
    guard_empty_sync_mark_pending();
    pthread_mutex_unlock(&guard_lock);
}
#endif
