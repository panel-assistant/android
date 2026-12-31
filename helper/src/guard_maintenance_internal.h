// Shared private definitions of the Guard maintenance module: paths, records and the state the
// replacement-lease code in guard_replacement.c shares with guard_maintenance.c. Not a public API.
#ifndef HAPANELD_GUARD_MAINTENANCE_INTERNAL_H
#define HAPANELD_GUARD_MAINTENANCE_INTERNAL_H

#include "guard_maintenance.h"
#include "companion.h"
#include "sha256.h"
#include "sysexec.h"
#include "util.h"
#include "version.h"
#include <errno.h>
#include <dirent.h>
#include <fcntl.h>
#include <inttypes.h>
#include <limits.h>
#include <pthread.h>
#include <signal.h>
#include <stdatomic.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/socket.h>
#include <sys/stat.h>
#include <sys/statvfs.h>
#include <sys/types.h>
#include <sys/un.h>
#include <sys/wait.h>
#include <sys/file.h>
#include <sys/xattr.h>
#include <time.h>
#include <unistd.h>

#ifdef HAPANELD_TEST
#include "test_tmp.h"
#define GUARD_PARENT HAPANELD_TEST_TMP
#define GUARD_DIR_NAME ".hapaneld-guard-db-test"
#define GUARD_APP_USER_ROOT HAPANELD_TEST_TMP "/.hapaneld-guard-app-test/data/user/0"
#define GUARD_BOOT_ID HAPANELD_TEST_TMP "/.hapaneld-guard-db-test.boot-id"
#define GUARD_INSTALLED_APK HAPANELD_TEST_TMP "/.hapaneld-guard-installed/base.apk"
#else
#define GUARD_PARENT "/data/local"
#define GUARD_DIR_NAME ".hapaneld-guard-db"
#define GUARD_APP_USER_ROOT "/data/user/0"
#define GUARD_BOOT_ID "/proc/sys/kernel/random/boot_id"
#endif

#define GUARD_DIR GUARD_PARENT "/" GUARD_DIR_NAME
// The package a session acts on is bound once, at GUARDPREPARE, from the caller's SO_PEERCRED
// identity, and lives in the durable plan; every later verb and every reconcile derives the package
// id, its database directory, `pm path`, `am force-stop` and `monkey -p` target from that record.
// GUARD_DB_NAME and every restore-record, schema and metadata identifier stay byte-identical,
// because shipped 0.4.1 verifiers compare them exactly.
#define GUARD_DB_NAME "ha-paneld.db"
#define GUARD_APP_PATH_BYTES 512
#define GUARD_PACKAGE_BYTES 64
#define GUARD_DRAFT "draft.v1"
#define GUARD_DRAFT_TMP ".draft.v1.tmp"
#define GUARD_MANIFEST "manifest.v1"
#define GUARD_MANIFEST_TMP ".manifest.v1.tmp"
#define GUARD_JOURNAL "journal.v1"
#define GUARD_JOURNAL_TMP ".journal.v1.tmp"
#define GUARD_CAPTURE "capture.v1"
#define GUARD_CAPTURE_TMP ".capture.v1.tmp"
#define GUARD_REPLACEMENT "replacement.v1"
#define GUARD_REPLACEMENT_TMP ".replacement.v1.tmp"
#define GUARD_A_APK "a.apk"
#define GUARD_B_APK "b.apk"
#define GUARD_A_UPLOAD ".a.apk.upload"
#define GUARD_B_UPLOAD ".b.apk.upload"
#define GUARD_BASELINE "baseline.db"
#define GUARD_BASELINE_TMP ".baseline.db.tmp"
#define GUARD_PREMIGRATE "premigrate.db"
#define GUARD_PREMIGRATE_TMP ".premigrate.db.tmp"
#define GUARD_B_PRIMARY "b-primary.db"
#define GUARD_B_PRIMARY_TMP ".b-primary.db.tmp"
#define GUARD_HEALTH_COPY "health.db"
#define GUARD_HEALTH_COPY_TMP ".health.db.tmp"
#define GUARD_SETTINGS "settings.v2"
#define GUARD_SETTINGS_UPLOAD ".settings.v2.upload"
#define GUARD_OWNER_LOCK ".owner.lock"
#define GUARD_A_APK_PATH GUARD_DIR "/" GUARD_A_APK
#define GUARD_B_APK_PATH GUARD_DIR "/" GUARD_B_APK
#define GUARD_HEALTH_COPY_URI "file:" GUARD_DIR "/" GUARD_HEALTH_COPY "?immutable=1"
#define GUARD_ROLLBACK_TMP ".guard.rollback.tmp"
#define GUARD_APP_RESTORE_RECORD ".ha-paneld.db.restore.v1"
#define GUARD_APP_RESTORE_RECORD_TMP ".ha-paneld.db.restore.v1.tmp"
#define GUARD_APP_RESTORE_PREPARED ".ha-paneld.db.restore.prepared.v1"
#define GUARD_APP_RESTORE_MAX_RECORD_BYTES 2048
#define GUARD_REPLACEMENT_MAX_BINARY_BYTES (16ULL * 1024ULL * 1024ULL)
#ifdef HAPANELD_TEST
#define GUARD_APP_HELPER_PARENT HAPANELD_TEST_TMP
#define GUARD_APP_HELPER_LIVE ".hapaneld-helper-live-test"
#define GUARD_APP_HELPER_STAGE ".hapaneld-helper-live-test.new"
#define GUARD_APP_HELPER_PREVIOUS ".hapaneld-helper-live-test.previous"
#define GUARD_APP_HELPER_PREVIOUS_TMP ".hapaneld-helper-live-test.previous.tmp"
#define HELPER_TRANSACTION_LOCK_PARENT HAPANELD_TEST_TMP
#define HELPER_TRANSACTION_LOCK_NAME ".hapaneld-helper-transaction-lock-test"
#else
#define GUARD_APP_HELPER_PARENT "/data/local"
#define GUARD_APP_HELPER_LIVE "hapaneld-helper"
#define GUARD_APP_HELPER_STAGE ".hapaneld-helper.new"
#define GUARD_APP_HELPER_PREVIOUS ".hapaneld-helper.previous"
#define GUARD_APP_HELPER_PREVIOUS_TMP ".hapaneld-helper.previous.tmp"
#define HELPER_TRANSACTION_LOCK_PARENT "/dev"
#define HELPER_TRANSACTION_LOCK_NAME ".hapaneld-helper-transaction.lock"
#endif
#define HELPER_TRANSACTION_LOCK_PID "pid"
/* An empty transaction lock (no pid record, or an empty one) whose directory is at least this old was
 * left by a writer killed between its mkdir and its pid write: no caller lets a transaction run longer.
 * The app's shell writers apply the same bound (BundledHelperInstaller.kt). */
#define HELPER_TRANSACTION_LOCK_ABANDONED_SECONDS 120
/* Every reclaim, shell or native, holds an exclusive flock on this file while it reads and replaces the lock. */
#define HELPER_TRANSACTION_LOCK_RECLAIM HELPER_TRANSACTION_LOCK_NAME ".reclaim"
#define GUARD_MAX_RECORD_BYTES 4096
#define GUARD_MAX_APK_BYTES (256ULL * 1024ULL * 1024ULL)
#define GUARD_MAX_DB_BYTES (64ULL * 1024ULL * 1024ULL)
#define GUARD_MAX_SETTINGS_BYTES (256ULL * 1024ULL)
#define GUARD_STORAGE_HEADROOM (64ULL * 1024ULL * 1024ULL)
#define GUARD_TOKEN_COUNT 48
#define GUARD_LABEL_BYTES 256
#define GUARD_HEALTH_TIMEOUT_MS (2ULL * 60ULL * 1000ULL)
#define GUARD_OVERALL_MAX_MS (30ULL * 60ULL * 1000ULL)
#define GUARD_RECOVERY_RESERVE_MS (8ULL * 60ULL * 1000ULL)
#define GUARD_FORWARD_MIN_MS (2ULL * 60ULL * 1000ULL)
#define GUARD_SQLITE_PROOF_MAX_BYTES (8ULL * 1024ULL * 1024ULL)
#define GUARD_SQLITE_PROOF_TIMEOUT_MS 5000U
#ifndef GUARD_STREAM_TIMEOUT_MS
#define GUARD_STREAM_TIMEOUT_MS 120000U
#endif
#ifndef GUARD_PM_PATH_TIMEOUT_MS
#define GUARD_PM_PATH_TIMEOUT_MS 5000U
#endif
#ifndef GUARD_STALE_CONNECT_TIMEOUT_MS
#define GUARD_STALE_CONNECT_TIMEOUT_MS 2000U
#endif
#define GUARD_AM_TIMEOUT_MS 10000U
#define GUARD_SQLITE_PATH "/system/bin/sqlite3"
#define GUARD_PROBE_TABLE "db_compatibility_canary_v15"

typedef struct {
    int defined;
    int staged;
    uint64_t bytes;
    char sha[65];
    uint64_t version_code;
    uint32_t contract_min;
    uint32_t contract_max;
    uint32_t expected_schema;
} guard_artifact;

typedef struct {
    char session[65];
    char boot[65];
    char signer[65];
    char package[GUARD_PACKAGE_BYTES];
    uint64_t generation;
    uint64_t overall_deadline_ms;
    uint64_t forward_deadline_ms;
    uint32_t settings_authority_version;
    uint64_t settings_authority_bytes;
    char settings_authority_sha[65];
    int settings_authority_staged;
    uint64_t baseline_bytes;
    char baseline_sha[65];
    uint32_t baseline_schema;
    uint64_t baseline_app_state;
    char baseline_app_state_sha[65];
    char baseline_settings_sha[65];
    guard_artifact a;
    guard_artifact b;
    int captured;
    uint64_t db_dir_dev;
    uint64_t db_dir_ino;
    uint64_t db_dev;
    uint64_t db_ino;
    uint64_t db_uid;
    uint64_t db_gid;
    uint32_t db_mode;
    char db_label[GUARD_LABEL_BYTES];
} guard_plan;

typedef struct {
    char session[65];
    uint64_t manifest_generation;
    char manifest_sha[65];
    uint64_t generation;
    enum guard_phase phase;
    char role[5];
    char installed_sha[65];
    uint64_t version_code;
    uint32_t schema;
    uint64_t deadline_ms;
    char error[33];
    char outcome[33];
    int pm_settled;
    int pm_spawned;
    uint64_t pm_pid;
    uint64_t pm_start_ticks;
    int rollback_attempt_consumed;
    uint64_t recovery_deadline_ms;
    uint64_t premigrate_bytes;
    char premigrate_sha[65];
    uint64_t b_primary_bytes;
    char b_primary_sha[65];
    char retirement_sha[65];
} guard_journal;

enum guard_capture_state {
    GUARD_CAPTURE_INTENT = 0,
    GUARD_CAPTURE_STOP_ATTEMPTED,
    GUARD_CAPTURE_FAILED_LAUNCHING,
    GUARD_CAPTURE_FAILED_NO_MUTATION,
    GUARD_CAPTURE_FAILED_LAUNCH_ATTEMPTED,
    GUARD_CAPTURE_CANCEL_INTENT,
};

typedef struct {
    char session[65];
    uint64_t draft_generation;
    char draft_sha[65];
    enum guard_capture_state state;
} guard_capture;

enum guard_replacement_phase {
    GUARD_REPLACEMENT_REQUESTED = 0,
    GUARD_REPLACEMENT_GRANTED,
    GUARD_REPLACEMENT_BACKUP_DURABLE,
    GUARD_REPLACEMENT_SWAPPED,
};

typedef struct {
    char boot[65];
    char nonce[65];
    enum guard_replacement_phase phase;
    uint64_t generation;
    uint64_t old_bytes;
    char old_sha[65];
    uint64_t old_dev;
    uint64_t old_ino;
    uint64_t new_bytes;
    char new_sha[65];
    uint64_t new_dev;
    uint64_t new_ino;
    char new_build[65];
} guard_replacement;

typedef struct {
    int present;
    struct stat stat;
} guard_file_snapshot;

typedef struct {
    int parent;
    int dir;
    struct stat dir_stat;
    struct stat pid_stat;
} helper_transaction_lock;

enum helper_transaction_lock_result {
    HELPER_TRANSACTION_LOCK_HOLD = -1,
    HELPER_TRANSACTION_LOCK_ACQUIRED = 0,
    HELPER_TRANSACTION_LOCK_BUSY = 1,
};

enum guard_publish_result {
    GUARD_PUBLISH_FAILED = -1,
    GUARD_PUBLISH_COMMITTED = 0,
    GUARD_PUBLISH_INDETERMINATE = 1,
};

extern int guard_initialized;
extern pthread_mutex_t guard_lock;
extern pthread_mutex_t package_gate;
extern int guard_owner_fd;
extern _Atomic int *guard_worker_retirement;
#ifdef HAPANELD_TEST
extern enum guard_test_fault test_fault;
#define TEST_FAULT(value) (test_fault == (value))
#else
#define TEST_FAULT(value) ((void)(value), 0)
#endif
int app_helper_identity_at(int dir, const char *name, uint64_t *bytes,
                                  char sha[65], uint64_t *dev, uint64_t *ino);
int app_helper_identity_matches(int dir, const char *name, uint64_t bytes,
                                       const char *sha, uint64_t dev, uint64_t ino);
int current_boot_nonce(char output[65]);
int deserialize_replacement(char *record, size_t length, guard_replacement *replacement);
int empty_inventory_safe(int dir);
int known_file_present(int dir, const char *name);
int load_replacement_reconciled(int dir, guard_replacement *replacement);
int guard_empty_sync_ensure_shared(void);
int guard_empty_sync_is_pending(void);
void guard_empty_sync_mark_pending(void);
void guard_empty_sync_clear_durable(void);
int open_app_helper_parent(void);
int open_guard_dir(void);
int open_guard_dir_try(void);
void sweep_app_helper_stage_uploads(int parent);
int previous_helper_bytes_exact(int parent, const guard_replacement *replacement);
int remove_fixed_nondir(int dir, const char *name);
int replacement_boot_current(const guard_replacement *replacement);
int replacement_old_caller_exact(const guard_replacement *replacement);
int replacement_request_topology_exact(const guard_replacement *replacement);
int acquire_owner_lock(int dir);
int retirement_owner_lock_exact(int dir);
int stale_helper_identity_exact(int parent, const char *name, uint64_t bytes,
    const char *sha, uint64_t dev, uint64_t ino);
int stale_owner_metadata_safe(int dir);
int stale_replacement_custody_exact(int parent, int dir, const guard_replacement *replacement,
    const struct stat *journal, const char *boot);
int stale_replacement_namespace_exact(int dir);
int stat_identity_unchanged_strict(const struct stat *before, const struct stat *after);
int acquire_helper_transaction_lock(helper_transaction_lock *lock);
int release_helper_transaction_lock(helper_transaction_lock *lock);
int store_replacement_at(int dir, const guard_replacement *replacement);
#ifdef HAPANELD_TEST
extern int guard_test_use_real_pm_path;
int guard_test_installed_apk_exact(const char *package, uint64_t bytes, const char *sha);
#endif
int guard_connect_socket_bounded(const struct sockaddr_un *address, socklen_t len, unsigned timeout_ms);
int guard_flock_dir_briefly(int dir);
int guard_previous_tmp_safe(int parent, uint64_t max_bytes);
int guard_prior_boot_topology_exact(int parent, const guard_replacement *replacement,
    int *old_live_out, int *new_live_out, int *exact_stage_out, int *stage_out,
    int *previous_out, int *exact_previous_out, int *previous_tmp_out);
int guard_reconcile_prior_boot_replacement_at(int parent, int dir, guard_replacement *replacement,
    int old_live, int new_live, int exact_stage, int stage, int previous, int exact_previous,
    int previous_tmp, int respect_stale_faults);
int guard_reconcile_prior_boot_stale_at(int parent, int dir, guard_replacement *replacement,
    const struct stat *journal, const char *boot);
int guard_reconcile_prior_boot_stale_tmp_at(int parent, int dir);

/* Database backup, semantic verification, premigrate custody, and rollback recovery (guard_db.c). */
int validate_settings_authority_at(int dir, const guard_plan *plan);
int live_db_semantic_exact(int custody, const guard_plan *plan,
                           uint32_t expected_schema, int expected_probe);
int capture_baseline(int custody, guard_plan *plan);
int seal_recovery_custody(int custody, const guard_plan *plan,
                          guard_journal *journal);
int prepare_recovery_custody_intent(int custody, const guard_plan *plan,
                                    guard_journal *journal);
int live_premigrate_state(const guard_plan *plan);
int remove_live_premigrate(const guard_plan *plan);
int resume_restore_intent_locked(int dir, const guard_plan *plan,
                                 guard_journal *journal);
int restore_baseline_primary(int custody, const guard_plan *plan,
                             const guard_journal *journal);
int final_restore_receipt_exact(const guard_plan *plan,
                                const guard_journal *journal);
int final_recovery_artifacts_exact(const guard_plan *plan,
                                   const guard_journal *journal);
int rollback_inventory_exact(const guard_plan *plan);

/* Shared Guard locks, journal, record persistence, and reconciliation (guard_journal.c). */
int check_space(uint64_t wanted);
int hash_regular_at(int dir, const char *name, uint64_t bytes, const char *sha);
int plan_boot_is_current(const guard_plan *plan);
uint64_t guard_monotonic_ms(void);
int load_plan_at(int dir, const char *name, guard_plan *plan);
int load_journal_at(int dir, guard_journal *journal);
int load_capture_at(int dir, guard_capture *capture);
int load_replacement_at(int dir, guard_replacement *replacement);
int store_plan_at(int dir, const char *name, const char *temporary, const guard_plan *plan);
int store_journal_at(int dir, const guard_journal *journal);
int store_capture_at(int dir, const guard_capture *capture);
int initialize_capture(const guard_plan *draft, guard_capture *capture);
int capture_matches_draft(const guard_capture *capture, const guard_plan *draft);
int initialize_journal(const guard_plan *plan, guard_journal *journal);
int journal_matches_plan(const guard_plan *plan, const guard_journal *journal);
void journal_set_role(guard_journal *journal, const char *role,
                      const guard_artifact *artifact);
void journal_clear_role(guard_journal *journal);
void journal_clear_pm_process(guard_journal *journal);
int namespace_has_only_known_names(int dir);
int cleanup_committed_capture_at(int dir, int draft_present, int capture_present);
int load_manifest_reconciled(int dir, guard_plan *plan, guard_journal *journal,
                             int repair_missing_journal);
int plan_role(guard_plan *plan, const char *role, guard_artifact **artifact,
              const char **name, const char **upload);
int plans_compatible(const guard_plan *plan);
int load_draft_reconciled(int dir, guard_plan *plan);
int format_guard_evidence(const guard_plan *plan, const guard_journal *journal,
                          int manifested,
                          char evidence[GUARD_EVIDENCE_MAX_BYTES]);
int guard_evidence_sha(const guard_plan *plan, const guard_journal *journal,
                       char sha[65]);
int reconcile_orphaned_cancel_at(int dir);
int finish_cancel_locked(int dir, const guard_plan *plan,
                         const guard_capture *capture);
int replacement_namespace_empty(int dir);
int terminal_outcome(const char *outcome);
int retirement_namespace_exact(int dir, int manifest_allowed);
int retirement_regular_exact_at(int dir, const char *name, uint64_t bytes,
                                const char *sha);
int reconcile_terminal_retirement_mode(int dir, int sync_empty);
int reconcile_terminal_retirement_at(int dir);

/* Shared Guard package custody, supervisor work, and helper identity helpers (guard_package.c). */
const char *guard_caller_package(const conn_ctx *ctx);
int guard_caller_owns_plan(const conn_ctx *ctx, const guard_plan *plan);
int installed_apk_exact(const char *package, const guard_artifact *artifact);
int installed_apk_stable_exact(const char *package, const guard_artifact *artifact);
int force_stop_guard_app(const char *package);
int complete_capture_locked(int dir, guard_plan *plan, guard_capture *capture);
int start_capture_locked(int dir, const guard_plan *plan, guard_capture *capture);
const char *rollback_outcome_for_error(const char *error);
int guard_app_autonomous_profile(void);
int finalized_retirement_preflight(int dir, const guard_plan *plan,
                                   const guard_journal *journal, int uninstalled);
int app_helper_self_identity(uint64_t *bytes, char sha[65]);
int seal_app_helper_stage_at(int parent, uint64_t bytes, const char *sha,
                             uint64_t dev, uint64_t ino);

#endif
