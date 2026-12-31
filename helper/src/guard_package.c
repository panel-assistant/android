// Guard package custody, APK identity checks, supervisor work execution, stale/startup
// replacement reconciliation, and uninstall retirement. Split out of guard_maintenance.c.
#define _GNU_SOURCE
#include "guard_maintenance_internal.h"
#include "adb_recovery.h"
#include <stddef.h>
#include <sys/socket.h>
#include <sys/un.h>
#ifndef SOCK_NAME
#define SOCK_NAME "hapaneld-helper"
#endif

pthread_mutex_t package_gate = PTHREAD_MUTEX_INITIALIZER;

#ifdef HAPANELD_TEST
static int test_pm_process_state, test_app_autonomous_profile;
int guard_test_use_real_pm_path;
void guard_test_set_pm_process_state(int state) { test_pm_process_state = state; }
void guard_test_set_app_autonomous_profile(int enabled) {
    test_app_autonomous_profile = enabled == 1;
}
#endif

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
const char *guard_caller_package(const conn_ctx *ctx) {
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
int guard_caller_owns_plan(const conn_ctx *ctx, const guard_plan *plan) {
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
int complete_capture_locked(int dir, guard_plan *plan, guard_capture *capture) {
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

int start_capture_locked(int dir, const guard_plan *plan, guard_capture *capture) {
    if (initialize_capture(plan, capture) != 0) return GUARD_PUBLISH_FAILED;
    return store_capture_at(dir, capture);
}

const char *rollback_outcome_for_error(const char *error) {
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

int guard_app_autonomous_profile(void) {
    if (!guard_maintenance_supervised()) return 0;
#ifdef HAPANELD_TEST
    if (test_app_autonomous_profile == 1) return 1;
#endif
    return guard_app_autonomous_files_exact();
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
    int dir = open_guard_dir_try();
    if (dir < 0 && (errno == EWOULDBLOCK || errno == EAGAIN)) {
        pthread_mutex_unlock(&guard_lock);
        return GUARD_WORK_NONE;
    }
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

int finalized_retirement_preflight(int dir, const guard_plan *plan,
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
int app_helper_self_identity(uint64_t *bytes, char sha[65]) {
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

int seal_app_helper_stage_at(int parent, uint64_t bytes, const char *sha,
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

#ifndef GUARD_STALE_MOUNT_UPGRADE_TIMEOUT_MS
#define GUARD_STALE_MOUNT_UPGRADE_TIMEOUT_MS 10000U
#endif

/* Identify a live incumbent trapped in a different mount namespace whose /data/data view no longer
 * matches the installed app in init's mount namespace (Android 11+ per-app mount isolation left
 * behind by an earlier build after uninstall and reinstall). */
static int stale_mount_namespace_incumbent(pid_t *peer_pid_out) {
    if (!peer_pid_out) return 0;
    struct sockaddr_un address = { .sun_family = AF_UNIX };
    memcpy(address.sun_path + 1, SOCK_NAME, sizeof SOCK_NAME - 1);
    int socket_fd = guard_connect_socket_bounded(&address,
        (socklen_t)(offsetof(struct sockaddr_un, sun_path) + sizeof SOCK_NAME),
        GUARD_STALE_CONNECT_TIMEOUT_MS);
    if (socket_fd < 0) return 0;
    struct ucred peer;
    socklen_t peer_size = sizeof peer;
    int valid_peer = getsockopt(socket_fd, SOL_SOCKET, SO_PEERCRED, &peer, &peer_size) == 0 &&
        peer.uid == 0 && peer.pid > 1 && peer.pid != getpid();
    close(socket_fd);
    if (!valid_peer) return 0;

    char peer_ns_buf[64], peer_app_buf[PATH_MAX];
    int n = snprintf(peer_ns_buf, sizeof peer_ns_buf, "/proc/%ld/ns/mnt", (long)peer.pid);
    if (n <= 0 || (size_t)n >= sizeof peer_ns_buf) return 0;
    const char *self_ns_path = "/proc/self/ns/mnt";
    const char *peer_ns_path = peer_ns_buf;
    const char *app_data_path = APP_DATA;
    const char *peer_app_path = peer_app_buf;
#ifdef HAPANELD_TEST
    const char *override = getenv("HAPANELD_TEST_SELF_MNT_NS");
    if (override && *override) self_ns_path = override;
    override = getenv("HAPANELD_TEST_PEER_MNT_NS");
    if (override && *override) peer_ns_path = override;
    override = getenv("HAPANELD_TEST_APP_DATA");
    if (override && *override) app_data_path = override;
    override = getenv("HAPANELD_TEST_PEER_APP_DATA");
    if (override && *override) {
        peer_app_path = override;
    } else
#endif
    {
        n = snprintf(peer_app_buf, sizeof peer_app_buf, "/proc/%ld/root%s",
                     (long)peer.pid, app_data_path);
        if (n <= 0 || (size_t)n >= sizeof peer_app_buf) return 0;
    }

    struct stat self_ns, peer_ns;
    if (stat(self_ns_path, &self_ns) != 0 || stat(peer_ns_path, &peer_ns) != 0) return 0;
    if (self_ns.st_dev == peer_ns.st_dev && self_ns.st_ino == peer_ns.st_ino) return 0;

    struct stat live_app, peer_app;
    if (stat(app_data_path, &live_app) != 0 || !S_ISDIR(live_app.st_mode) ||
        live_app.st_uid == 0) return 0;
    if (stat(peer_app_path, &peer_app) != 0) {
        if (errno != ENOENT && errno != ENOTDIR) return 0;
    } else if (S_ISDIR(peer_app.st_mode) &&
               peer_app.st_uid == live_app.st_uid &&
               peer_app.st_dev == live_app.st_dev &&
               peer_app.st_ino == live_app.st_ino) {
        return 0;
    }
    *peer_pid_out = peer.pid;
    return 1;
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
        if (acquire_owner_lock(dir) == 0) {
            if (retirement_owner_lock_exact(dir) && empty_inventory_safe(dir)) result = 0;
            goto done;
        }
        pid_t stale_peer = -1;
        if (stale_mount_namespace_incumbent(&stale_peer)) {
            close(dir);
            close(parent);
            pthread_mutex_unlock(&guard_lock);
            if (release_helper_transaction_lock(&transaction) != 0) return -1;
            return guard_maintenance_bootstrap_upgrade_app(
                stale_peer, SOCK_NAME, adb_recovery_network_listener_open,
                GUARD_STALE_MOUNT_UPGRADE_TIMEOUT_MS) == 0 ? 1 : -1;
        }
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
    if (exact) sweep_app_helper_stage_uploads(parent);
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
