#define _GNU_SOURCE
#include "guard_maintenance_internal.h"
#include "adb_recovery.h"
#include <stdatomic.h>
#include <stddef.h>
#include <sys/mman.h>
#include <sys/socket.h>
#include <sys/un.h>
#ifndef SOCK_NAME
#define SOCK_NAME "hapaneld-helper"
#endif


pthread_mutex_t guard_lock = PTHREAD_MUTEX_INITIALIZER;
static pthread_mutex_t package_gate = PTHREAD_MUTEX_INITIALIZER;
int guard_initialized;
static int guard_supervised;
static int guard_supervisor_owner;
static pid_t guard_supervisor_pid = -1;
static _Atomic int *guard_worker_retirement;
static _Atomic int guard_empty_sync_local = 1;
static _Atomic int *guard_empty_sync_shared;
/* The socket worker owns one unsubmitted permit. The supervisor never inherits it. */
static char replacement_ticket_nonce[65];
static char replacement_ticket[65];
int guard_owner_fd = -1;

int known_file_present(int dir, const char *name);
int empty_inventory_safe(int dir);
static int plans_compatible(const guard_plan *plan);
int open_guard_dir(void);
static int load_replacement_at(int dir, guard_replacement *replacement);
int load_replacement_reconciled(int dir, guard_replacement *replacement);
static uint64_t monotonic_ms(void);
static int load_manifest_reconciled(int dir, guard_plan *plan, guard_journal *journal,
                                    int repair_missing_journal);
static int load_capture_at(int dir, guard_capture *capture);
static int finish_cancel_locked(int dir, const guard_plan *plan,
                                const guard_capture *capture);
static int reconcile_orphaned_cancel_at(int dir);
static int reconcile_terminal_retirement_mode(int dir, int sync_empty);
static int reconcile_terminal_retirement_at(int dir);

#ifdef HAPANELD_TEST
enum guard_test_fault test_fault;
static uint64_t test_now_ms;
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

const char *guard_phase_name(enum guard_phase phase) {
    static const char *const names[] = {
        "EMPTY", "STAGING", "PREPARED", "SUBMITTED_A", "SUBMITTED_B",
        "WAIT_A_HEALTH", "WAIT_B_HEALTH", "B_HEALTHY", "RECOVERY_WITHHELD",
        "WAIT_A_REFUSAL", "A_REFUSED", "RECOVERY_RESTORED", "ROLLBACK_REQUIRED",
        "ROLLBACK_A_SUBMITTED", "ROLLBACK_DB_PREPARED", "ROLLBACK_DB_RESTORED",
        "A_HEALTHY", "FINALIZED", "RETIRING", "AMBIGUOUS",
    };
    return phase >= GUARD_PHASE_EMPTY && phase <= GUARD_PHASE_AMBIGUOUS
        ? names[(unsigned)phase] : "AMBIGUOUS";
}

static _Atomic int *guard_empty_sync_slot(void) {
    return guard_empty_sync_shared ? guard_empty_sync_shared : &guard_empty_sync_local;
}

int guard_empty_sync_ensure_shared(void) {
    if (guard_empty_sync_shared) return 0;
    void *slot = mmap(NULL, sizeof *guard_empty_sync_shared,
                      PROT_READ | PROT_WRITE, MAP_SHARED | MAP_ANONYMOUS, -1, 0);
    if (slot == MAP_FAILED) return -1;
    atomic_init((_Atomic int *)slot, atomic_load(&guard_empty_sync_local));
    guard_empty_sync_shared = slot;
    return 0;
}

int guard_empty_sync_is_pending(void) {
    return atomic_load(guard_empty_sync_slot()) != 0;
}

void guard_empty_sync_mark_pending(void) {
    atomic_store(guard_empty_sync_slot(), 1);
}

void guard_empty_sync_clear_durable(void) {
    atomic_store(guard_empty_sync_slot(), 0);
}

int open_guard_dir(void) {
    const char *parent_path = GUARD_PARENT;
#ifdef HAPANELD_TEST
    const char *test_parent = getenv("HAPANELD_GUARD_TEST_PARENT");
    if (test_parent && *test_parent) parent_path = test_parent;
#endif
    int parent = open(parent_path, O_RDONLY | O_DIRECTORY | O_NOFOLLOW | O_CLOEXEC);
    if (parent < 0) return -1;
    struct stat parent_st;
    if (fstat(parent, &parent_st) != 0 || !S_ISDIR(parent_st.st_mode) ||
        (parent_st.st_uid != 0 && parent_st.st_uid != geteuid()) ||
        ((parent_st.st_mode & (S_IWGRP | S_IWOTH)) != 0 &&
         (parent_st.st_mode & S_ISVTX) == 0)) {
        close(parent);
        return -1;
    }
    int created = 0;
    int dir = openat(parent, GUARD_DIR_NAME, O_RDONLY | O_DIRECTORY | O_NOFOLLOW | O_CLOEXEC);
    if (dir < 0 && errno == ENOENT) {
        if (mkdirat(parent, GUARD_DIR_NAME, 0700) == 0) created = 1;
        else if (errno != EEXIST) { close(parent); return -1; }
        dir = openat(parent, GUARD_DIR_NAME, O_RDONLY | O_DIRECTORY | O_NOFOLLOW | O_CLOEXEC);
    }
    struct stat st;
    int ok = dir >= 0 && fstat(dir, &st) == 0 && S_ISDIR(st.st_mode) &&
        st.st_uid == geteuid() && (!created || fsync(parent) == 0);
    close(parent);
    if (!ok) {
        if (dir >= 0) close(dir);
        return -1;
    }
    if (flock(dir, LOCK_EX) != 0) {
        close(dir);
        return -1;
    }
    if (fstat(dir, &st) != 0 || !S_ISDIR(st.st_mode) || st.st_uid != geteuid()) {
        close(dir);
        return -1;
    }
    if (created) guard_empty_sync_mark_pending();
    if ((st.st_mode & 07777) != 0700) {
        int was_pending = atomic_exchange(guard_empty_sync_slot(), 1);
        if (fchmod(dir, 0700) != 0 || fsync(dir) != 0) {
            close(dir);
            return -1;
        }
        if (!was_pending) atomic_store(guard_empty_sync_slot(), 0);
    }
    return dir;
}

int remove_fixed_nondir(int dir, const char *name) {
    struct stat st;
    if (fstatat(dir, name, &st, AT_SYMLINK_NOFOLLOW) != 0) return errno == ENOENT ? 0 : -1;
    if (S_ISDIR(st.st_mode)) return -1;
    return unlinkat(dir, name, 0);
}

int check_space(uint64_t wanted) {
    struct statvfs space;
    if (statvfs(GUARD_PARENT, &space) != 0 || space.f_bavail == 0 || space.f_frsize == 0 ||
        wanted > UINT64_MAX - GUARD_STORAGE_HEADROOM ||
        (uint64_t)space.f_bavail > UINT64_MAX / (uint64_t)space.f_frsize) return -1;
    return (uint64_t)space.f_bavail * (uint64_t)space.f_frsize >=
        wanted + GUARD_STORAGE_HEADROOM ? 0 : -1;
}

int hash_regular_at(int dir, const char *name, uint64_t bytes, const char *sha) {
    int fd = openat(dir, name, O_RDONLY | O_NOFOLLOW | O_CLOEXEC);
    if (fd < 0) return -1;
    struct stat st;
    char actual[65];
    int ok = fstat(fd, &st) == 0 && S_ISREG(st.st_mode) && st.st_uid == geteuid() &&
        (st.st_mode & 0777) == 0400 &&
        st.st_nlink == 1 && (uint64_t)st.st_size == bytes &&
        hapaneld_sha256_fd(fd, bytes, actual) == 0 && strcmp(actual, sha) == 0;
    close(fd);
    return ok ? 0 : -1;
}

int current_boot_nonce(char out[65]) {
    int fd = open(GUARD_BOOT_ID, O_RDONLY | O_NOFOLLOW | O_CLOEXEC);
    if (fd < 0) return -1;
    unsigned char raw[128];
    ssize_t count;
    do count = read(fd, raw, sizeof raw); while (count < 0 && errno == EINTR);
    close(fd);
    if (count <= 0 || count == (ssize_t)sizeof raw) return -1;
    while (count > 0 && (raw[count - 1] == '\n' || raw[count - 1] == '\r')) count--;
    if (count != 36) return -1;
    for (ssize_t i = 0; i < count; i++) {
        int hyphen = i == 8 || i == 13 || i == 18 || i == 23;
        if (hyphen ? raw[i] != '-' :
            !((raw[i] >= '0' && raw[i] <= '9') || (raw[i] >= 'a' && raw[i] <= 'f')))
            return -1;
    }
    hapaneld_sha256 hash;
    unsigned char digest[32];
    static const unsigned char domain[] = "hapaneld-guard-boot-v1";
    hapaneld_sha256_init(&hash);
    hapaneld_sha256_update(&hash, domain, sizeof domain);
    hapaneld_sha256_update(&hash, raw, (size_t)count);
    hapaneld_sha256_final(&hash, digest);
    hapaneld_sha256_hex(digest, out);
    return 0;
}

static int plan_boot_is_current(const guard_plan *plan) {
    char boot[65];
    return current_boot_nonce(boot) == 0 && strcmp(plan->boot, boot) == 0;
}

static int body_with_checksum(const char *body, char *output, size_t capacity) {
    hapaneld_sha256 hash;
    unsigned char digest[32];
    char hex[65];
    hapaneld_sha256_init(&hash);
    hapaneld_sha256_update(&hash, body, strlen(body));
    hapaneld_sha256_final(&hash, digest);
    hapaneld_sha256_hex(digest, hex);
    int length = snprintf(output, capacity, "%sSHA256 %s\n", body, hex);
    return length > 0 && (size_t)length < capacity ? length : -1;
}

static int serialize_plan(const guard_plan *plan, char output[GUARD_MAX_RECORD_BYTES]) {
    char body[GUARD_MAX_RECORD_BYTES];
    int length = snprintf(
        body, sizeof body,
        "V1 %s %s %s %" PRIu64 " %" PRIu64 " %s %u %" PRIu64 " %s %s"
        " %d %d %" PRIu64 " %s %" PRIu64 " %u %u %u"
        " %d %d %" PRIu64 " %s %" PRIu64 " %u %u %u"
        " %d %" PRIu64 " %" PRIu64 " %" PRIu64 " %" PRIu64
        " %" PRIu64 " %" PRIu64 " %u %s %" PRIu64 " %" PRIu64
        " %u %" PRIu64 " %s %d %s\n",
        plan->session, plan->boot, plan->signer, plan->generation,
        plan->baseline_bytes, plan->baseline_sha, plan->baseline_schema,
        plan->baseline_app_state, plan->baseline_app_state_sha, plan->baseline_settings_sha,
        plan->a.defined, plan->a.staged, plan->a.bytes,
        plan->a.defined ? plan->a.sha : "NONE", plan->a.version_code,
        plan->a.contract_min, plan->a.contract_max, plan->a.expected_schema,
        plan->b.defined, plan->b.staged, plan->b.bytes,
        plan->b.defined ? plan->b.sha : "NONE", plan->b.version_code,
        plan->b.contract_min, plan->b.contract_max, plan->b.expected_schema,
        plan->captured, plan->db_dir_dev, plan->db_dir_ino, plan->db_dev, plan->db_ino,
        plan->db_uid, plan->db_gid, plan->db_mode, plan->captured ? plan->db_label : "NONE",
        plan->overall_deadline_ms, plan->forward_deadline_ms,
        plan->settings_authority_version, plan->settings_authority_bytes,
        plan->settings_authority_sha, plan->settings_authority_staged, plan->package);
    if (length <= 0 || (size_t)length >= sizeof body) return -1;
    return body_with_checksum(body, output, GUARD_MAX_RECORD_BYTES);
}

static int verify_checksum(char *record, size_t length) {
    if (length < 73 || record[length - 1] != '\n') return -1;
    char *line = strrchr(record, '\n');
    if (!line || line == record) return -1;
    *line = '\0';
    char *checksum = strrchr(record, '\n');
    *line = '\n';
    if (!checksum) return -1;
    checksum++;
    if (strncmp(checksum, "SHA256 ", 7) != 0 || strlen(checksum) != 72 ||
        checksum[71] != '\n') return -1;
    char expected[65];
    memcpy(expected, checksum + 7, 64);
    expected[64] = '\0';
    if (!lower_hex_64(expected)) return -1;
    size_t body_size = (size_t)(checksum - record);
    hapaneld_sha256 hash;
    unsigned char digest[32];
    char actual[65];
    hapaneld_sha256_init(&hash);
    hapaneld_sha256_update(&hash, record, body_size);
    hapaneld_sha256_final(&hash, digest);
    hapaneld_sha256_hex(digest, actual);
    if (strcmp(actual, expected) != 0) return -1;
    record[body_size - 1] = '\0';
    return 0;
}

static int deserialize_plan(char *record, size_t length, guard_plan *plan) {
    if (verify_checksum(record, length) != 0) return -1;
    char *tokens[GUARD_TOKEN_COUNT];
    size_t count = 0;
    char *save = NULL;
    for (char *token = strtok_r(record, " ", &save); token; token = strtok_r(NULL, " ", &save)) {
        if (count == GUARD_TOKEN_COUNT) return -1;
        tokens[count++] = token;
    }
    /* The bound package is a required field with NO backward-compatible default: a record without
     * it fails the token count and is refused.  That is safe because a helper only ever replaces
     * itself through guard_maintenance_replacement_safe() / GUARDRETIRE APP; both admit a
     * replacement only on a provably empty Guard namespace, and the swapped-in binary re-arms in
     * guard_maintenance_replacement_worker_commit_app() only on one too (all three go through
     * empty_inventory_safe, which tolerates nothing but the owner lock).  So this build can never
     * inherit a manifest, draft or journal written by a build that did not record the package. */
    if (count != 43 || strcmp(tokens[0], "V1") != 0 ||
        !lower_hex_64(tokens[1]) || !lower_hex_64(tokens[2]) || !lower_hex_64(tokens[3]) ||
        !lower_hex_64(tokens[6]) || !lower_hex_64(tokens[9]) || !lower_hex_64(tokens[10]) ||
        !helper_known_package(tokens[42])) return -1;
    memset(plan, 0, sizeof *plan);
    snprintf(plan->package, sizeof plan->package, "%s", tokens[42]);
    snprintf(plan->session, sizeof plan->session, "%s", tokens[1]);
    snprintf(plan->boot, sizeof plan->boot, "%s", tokens[2]);
    snprintf(plan->signer, sizeof plan->signer, "%s", tokens[3]);
    snprintf(plan->baseline_sha, sizeof plan->baseline_sha, "%s", tokens[6]);
    snprintf(plan->baseline_app_state_sha, sizeof plan->baseline_app_state_sha, "%s", tokens[9]);
    snprintf(plan->baseline_settings_sha, sizeof plan->baseline_settings_sha, "%s", tokens[10]);
    uint32_t flag;
    if (parse_u64(tokens[4], 1, UINT64_MAX, &plan->generation) != 0 ||
        parse_u64(tokens[5], 1, GUARD_MAX_DB_BYTES, &plan->baseline_bytes) != 0 ||
        parse_u32(tokens[7], 1, UINT32_MAX, &plan->baseline_schema) != 0 ||
        parse_u64(tokens[8], 1, UINT64_MAX, &plan->baseline_app_state) != 0 ||
        parse_u32(tokens[11], 0, 1, &flag) != 0) return -1;
    plan->a.defined = (int)flag;
    if (parse_u32(tokens[12], 0, 1, &flag) != 0) return -1;
    plan->a.staged = (int)flag;
    if (parse_u64(tokens[13], 0, GUARD_MAX_APK_BYTES, &plan->a.bytes) != 0 ||
        parse_u64(tokens[15], 0, UINT64_MAX, &plan->a.version_code) != 0 ||
        parse_u32(tokens[16], 0, UINT32_MAX, &plan->a.contract_min) != 0 ||
        parse_u32(tokens[17], 0, UINT32_MAX, &plan->a.contract_max) != 0 ||
        parse_u32(tokens[18], 0, UINT32_MAX, &plan->a.expected_schema) != 0 ||
        parse_u32(tokens[19], 0, 1, &flag) != 0) return -1;
    plan->b.defined = (int)flag;
    if (parse_u32(tokens[20], 0, 1, &flag) != 0) return -1;
    plan->b.staged = (int)flag;
    if (parse_u64(tokens[21], 0, GUARD_MAX_APK_BYTES, &plan->b.bytes) != 0 ||
        parse_u64(tokens[23], 0, UINT64_MAX, &plan->b.version_code) != 0 ||
        parse_u32(tokens[24], 0, UINT32_MAX, &plan->b.contract_min) != 0 ||
        parse_u32(tokens[25], 0, UINT32_MAX, &plan->b.contract_max) != 0 ||
        parse_u32(tokens[26], 0, UINT32_MAX, &plan->b.expected_schema) != 0 ||
        parse_u32(tokens[27], 0, 1, &flag) != 0) return -1;
    plan->captured = (int)flag;
    if (parse_u64(tokens[28], 0, UINT64_MAX, &plan->db_dir_dev) != 0 ||
        parse_u64(tokens[29], 0, UINT64_MAX, &plan->db_dir_ino) != 0 ||
        parse_u64(tokens[30], 0, UINT64_MAX, &plan->db_dev) != 0 ||
        parse_u64(tokens[31], 0, UINT64_MAX, &plan->db_ino) != 0 ||
        parse_u64(tokens[32], 0, UINT64_MAX, &plan->db_uid) != 0 ||
        parse_u64(tokens[33], 0, UINT64_MAX, &plan->db_gid) != 0 ||
        parse_u32(tokens[34], 0, 07777, &plan->db_mode) != 0 ||
        parse_u64(tokens[36], 1, UINT64_MAX, &plan->overall_deadline_ms) != 0 ||
        parse_u64(tokens[37], 1, UINT64_MAX, &plan->forward_deadline_ms) != 0 ||
        plan->forward_deadline_ms >= plan->overall_deadline_ms ||
        plan->overall_deadline_ms - plan->forward_deadline_ms != GUARD_RECOVERY_RESERVE_MS ||
        parse_u32(tokens[38], 2, 2, &plan->settings_authority_version) != 0 ||
        parse_u64(tokens[39], 1, GUARD_MAX_SETTINGS_BYTES,
                  &plan->settings_authority_bytes) != 0 ||
        !lower_hex_64(tokens[40]) || parse_u32(tokens[41], 0, 1, &flag) != 0)
        return -1;
    snprintf(plan->settings_authority_sha, sizeof plan->settings_authority_sha, "%s", tokens[40]);
    plan->settings_authority_staged = (int)flag;
    if ((plan->a.defined && (!lower_hex_64(tokens[14]) || plan->a.bytes == 0 ||
         plan->a.version_code == 0 || plan->a.contract_min > plan->a.contract_max ||
         plan->a.expected_schema < plan->a.contract_min ||
         plan->a.expected_schema > plan->a.contract_max)) ||
        (!plan->a.defined && strcmp(tokens[14], "NONE") != 0) ||
        (plan->b.defined && (!lower_hex_64(tokens[22]) || plan->b.bytes == 0 ||
         plan->b.version_code == 0 || plan->b.contract_min > plan->b.contract_max ||
         plan->b.expected_schema < plan->b.contract_min ||
         plan->b.expected_schema > plan->b.contract_max)) ||
        (!plan->b.defined && strcmp(tokens[22], "NONE") != 0) ||
        (plan->a.staged && !plan->a.defined) || (plan->b.staged && !plan->b.defined)) return -1;
    if (plan->captured) {
        size_t label_length = strlen(tokens[35]);
        if (!plan->a.staged || !plan->b.staged || !label_length || label_length >= GUARD_LABEL_BYTES)
            return -1;
        for (size_t i = 0; i < label_length; i++)
            if ((unsigned char)tokens[35][i] < 0x21 || (unsigned char)tokens[35][i] > 0x7e)
                return -1;
        snprintf(plan->db_label, sizeof plan->db_label, "%s", tokens[35]);
    } else if (strcmp(tokens[35], "NONE") != 0 || plan->db_dir_dev || plan->db_dir_ino ||
               plan->db_dev || plan->db_ino || plan->db_uid || plan->db_gid || plan->db_mode) {
        return -1;
    }
    if (plan->a.defined) snprintf(plan->a.sha, sizeof plan->a.sha, "%s", tokens[14]);
    if (plan->b.defined) snprintf(plan->b.sha, sizeof plan->b.sha, "%s", tokens[22]);
    return 0;
}

static int parse_phase(const char *name, enum guard_phase *phase) {
    for (int candidate = GUARD_PHASE_EMPTY; candidate <= GUARD_PHASE_AMBIGUOUS; candidate++) {
        if (strcmp(name, guard_phase_name((enum guard_phase)candidate)) == 0) {
            *phase = (enum guard_phase)candidate;
            return 0;
        }
    }
    return -1;
}

static int safe_record_token(const char *token, size_t capacity) {
    size_t length = token ? strlen(token) : 0;
    if (!length || length >= capacity) return 0;
    for (size_t i = 0; i < length; i++)
        if (!((token[i] >= 'A' && token[i] <= 'Z') || token[i] == '_')) return 0;
    return 1;
}

static int serialize_journal(const guard_journal *journal, char output[GUARD_MAX_RECORD_BYTES]) {
    char body[GUARD_MAX_RECORD_BYTES];
    int length = snprintf(body, sizeof body,
        "J1 %s %" PRIu64 " %s %" PRIu64 " %s %s %s %" PRIu64 " %u %" PRIu64
        " %s %s %d %d %" PRIu64 " %d %" PRIu64 " %" PRIu64
        " %" PRIu64 " %s %" PRIu64 " %s %s\n",
        journal->session, journal->manifest_generation, journal->manifest_sha,
        journal->generation, guard_phase_name(journal->phase),
        journal->role, journal->installed_sha, journal->version_code, journal->schema,
        journal->deadline_ms, journal->error, journal->outcome,
        journal->pm_settled, journal->rollback_attempt_consumed,
        journal->recovery_deadline_ms, journal->pm_spawned, journal->pm_pid,
        journal->pm_start_ticks,
        journal->premigrate_bytes, journal->premigrate_sha,
        journal->b_primary_bytes, journal->b_primary_sha,
        journal->retirement_sha);
    if (length <= 0 || (size_t)length >= sizeof body) return -1;
    return body_with_checksum(body, output, GUARD_MAX_RECORD_BYTES);
}

static int deserialize_journal(char *record, size_t length, guard_journal *journal) {
    if (verify_checksum(record, length) != 0) return -1;
    char *tokens[25];
    size_t count = 0;
    char *save = NULL;
    for (char *token = strtok_r(record, " ", &save); token; token = strtok_r(NULL, " ", &save)) {
        if (count == sizeof tokens / sizeof tokens[0]) return -1;
        tokens[count++] = token;
    }
    if ((count != 23 && count != 24) || strcmp(tokens[0], "J1") != 0 ||
        !lower_hex_64(tokens[1]) ||
        !lower_hex_64(tokens[3])) return -1;
    memset(journal, 0, sizeof *journal);
    snprintf(journal->session, sizeof journal->session, "%s", tokens[1]);
    if (parse_u64(tokens[2], 1, UINT64_MAX, &journal->manifest_generation) != 0 ||
        parse_u64(tokens[4], 1, UINT64_MAX, &journal->generation) != 0 ||
        parse_phase(tokens[5], &journal->phase) != 0 ||
        (strcmp(tokens[6], "NONE") != 0 && strcmp(tokens[6], "A") != 0 &&
         strcmp(tokens[6], "B") != 0) ||
        (strcmp(tokens[7], "NONE") != 0 && !lower_hex_64(tokens[7])) ||
        parse_u64(tokens[8], 0, UINT64_MAX, &journal->version_code) != 0 ||
        parse_u32(tokens[9], 0, UINT32_MAX, &journal->schema) != 0 ||
        parse_u64(tokens[10], 0, UINT64_MAX, &journal->deadline_ms) != 0 ||
        !safe_record_token(tokens[11], sizeof journal->error) ||
        !safe_record_token(tokens[12], sizeof journal->outcome)) return -1;
    uint32_t flag;
    if (parse_u32(tokens[13], 0, 1, &flag) != 0) return -1;
    journal->pm_settled = (int)flag;
    if (parse_u32(tokens[14], 0, 1, &flag) != 0) return -1;
    journal->rollback_attempt_consumed = (int)flag;
    if (parse_u64(tokens[15], 0, UINT64_MAX, &journal->recovery_deadline_ms) != 0 ||
        parse_u32(tokens[16], 0, 1, &flag) != 0) return -1;
    journal->pm_spawned = (int)flag;
    if (parse_u64(tokens[17], 0, INT_MAX, &journal->pm_pid) != 0 ||
        parse_u64(tokens[18], 0, UINT64_MAX, &journal->pm_start_ticks) != 0 ||
        parse_u64(tokens[19], 0, GUARD_MAX_DB_BYTES, &journal->premigrate_bytes) != 0 ||
        (strcmp(tokens[20], "NONE") != 0 && !lower_hex_64(tokens[20])) ||
        parse_u64(tokens[21], 0, GUARD_MAX_DB_BYTES, &journal->b_primary_bytes) != 0 ||
        (strcmp(tokens[22], "NONE") != 0 && !lower_hex_64(tokens[22]))) return -1;
    snprintf(journal->manifest_sha, sizeof journal->manifest_sha, "%s", tokens[3]);
    snprintf(journal->role, sizeof journal->role, "%s", tokens[6]);
    snprintf(journal->installed_sha, sizeof journal->installed_sha, "%s", tokens[7]);
    snprintf(journal->error, sizeof journal->error, "%s", tokens[11]);
    snprintf(journal->outcome, sizeof journal->outcome, "%s", tokens[12]);
    snprintf(journal->premigrate_sha, sizeof journal->premigrate_sha, "%s", tokens[20]);
    snprintf(journal->b_primary_sha, sizeof journal->b_primary_sha, "%s", tokens[22]);
    snprintf(journal->retirement_sha, sizeof journal->retirement_sha, "%s",
             count == 24 ? tokens[23] : "NONE");
    if ((journal->premigrate_bytes == 0) != (strcmp(journal->premigrate_sha, "NONE") == 0) ||
        (journal->b_primary_bytes == 0) != (strcmp(journal->b_primary_sha, "NONE") == 0) ||
        (strcmp(journal->retirement_sha, "NONE") != 0 &&
         !lower_hex_64(journal->retirement_sha)))
        return -1;
    return 0;
}

static const char *capture_state_name(enum guard_capture_state state) {
    static const char *const names[] = {
        "INTENT", "STOP_ATTEMPTED", "FAILED_LAUNCHING", "FAILED_NO_MUTATION",
        "FAILED_LAUNCH_ATTEMPTED", "CANCEL_INTENT",
    };
    return state >= GUARD_CAPTURE_INTENT && state <= GUARD_CAPTURE_CANCEL_INTENT
        ? names[(unsigned)state] : "INVALID";
}

static int parse_capture_state(const char *name, enum guard_capture_state *state) {
    for (int candidate = GUARD_CAPTURE_INTENT;
         candidate <= GUARD_CAPTURE_CANCEL_INTENT; candidate++) {
        if (strcmp(name, capture_state_name((enum guard_capture_state)candidate)) == 0) {
            *state = (enum guard_capture_state)candidate;
            return 0;
        }
    }
    return -1;
}

static int serialize_capture(const guard_capture *capture,
                             char output[GUARD_MAX_RECORD_BYTES]) {
    char body[GUARD_MAX_RECORD_BYTES];
    int length = snprintf(body, sizeof body, "C1 %s %" PRIu64 " %s %s\n",
        capture->session, capture->draft_generation, capture->draft_sha,
        capture_state_name(capture->state));
    if (length <= 0 || (size_t)length >= sizeof body) return -1;
    return body_with_checksum(body, output, GUARD_MAX_RECORD_BYTES);
}

static int deserialize_capture(char *record, size_t length, guard_capture *capture) {
    if (verify_checksum(record, length) != 0) return -1;
    char *tokens[6];
    size_t count = 0;
    char *save = NULL;
    for (char *token = strtok_r(record, " ", &save); token;
         token = strtok_r(NULL, " ", &save)) {
        if (count == sizeof tokens / sizeof tokens[0]) return -1;
        tokens[count++] = token;
    }
    if (count != 5 || strcmp(tokens[0], "C1") != 0 || !lower_hex_64(tokens[1]) ||
        !lower_hex_64(tokens[3])) return -1;
    memset(capture, 0, sizeof *capture);
    snprintf(capture->session, sizeof capture->session, "%s", tokens[1]);
    snprintf(capture->draft_sha, sizeof capture->draft_sha, "%s", tokens[3]);
    return parse_u64(tokens[2], 1, UINT64_MAX, &capture->draft_generation) == 0 &&
        parse_capture_state(tokens[4], &capture->state) == 0 ? 0 : -1;
}

static const char *replacement_phase_name(enum guard_replacement_phase phase) {
    static const char *const names[] = { "REQUESTED", "GRANTED", "BACKUP_DURABLE", "SWAPPED" };
    return phase >= GUARD_REPLACEMENT_REQUESTED && phase <= GUARD_REPLACEMENT_SWAPPED
        ? names[(unsigned)phase] : "INVALID";
}

static int parse_replacement_phase(const char *name, enum guard_replacement_phase *phase) {
    for (int candidate = GUARD_REPLACEMENT_REQUESTED;
         candidate <= GUARD_REPLACEMENT_SWAPPED; candidate++) {
        if (strcmp(name, replacement_phase_name((enum guard_replacement_phase)candidate)) == 0) {
            *phase = (enum guard_replacement_phase)candidate;
            return 0;
        }
    }
    return -1;
}

static int serialize_replacement(const guard_replacement *replacement,
                                 char output[GUARD_MAX_RECORD_BYTES]) {
    char body[GUARD_MAX_RECORD_BYTES];
    int length = snprintf(body, sizeof body,
        "R1 %s %s APP %s %" PRIu64 " %" PRIu64 " %s %" PRIu64 " %" PRIu64
        " %" PRIu64 " %s %" PRIu64 " %" PRIu64 " %s\n",
        replacement->boot, replacement->nonce, replacement_phase_name(replacement->phase),
        replacement->generation, replacement->old_bytes, replacement->old_sha,
        replacement->old_dev, replacement->old_ino, replacement->new_bytes,
        replacement->new_sha, replacement->new_dev, replacement->new_ino,
        replacement->new_build);
    if (length <= 0 || (size_t)length >= sizeof body) return -1;
    return body_with_checksum(body, output, GUARD_MAX_RECORD_BYTES);
}

int deserialize_replacement(char *record, size_t length,
                                   guard_replacement *replacement) {
    if (verify_checksum(record, length) != 0) return -1;
    char *tokens[16];
    size_t count = 0;
    char *save = NULL;
    for (char *token = strtok_r(record, " ", &save); token;
         token = strtok_r(NULL, " ", &save)) {
        if (count == sizeof tokens / sizeof tokens[0]) return -1;
        tokens[count++] = token;
    }
    if (count != 15 || strcmp(tokens[0], "R1") != 0 || !lower_hex_64(tokens[1]) ||
        !lower_hex_64(tokens[2]) || strcmp(tokens[3], "APP") != 0 ||
        !lower_hex_64(tokens[7]) || !lower_hex_64(tokens[11]) ||
        !lower_hex_64(tokens[14])) return -1;
    memset(replacement, 0, sizeof *replacement);
    snprintf(replacement->boot, sizeof replacement->boot, "%s", tokens[1]);
    snprintf(replacement->nonce, sizeof replacement->nonce, "%s", tokens[2]);
    snprintf(replacement->old_sha, sizeof replacement->old_sha, "%s", tokens[7]);
    snprintf(replacement->new_sha, sizeof replacement->new_sha, "%s", tokens[11]);
    snprintf(replacement->new_build, sizeof replacement->new_build, "%s", tokens[14]);
    return parse_replacement_phase(tokens[4], &replacement->phase) == 0 &&
        parse_u64(tokens[5], 1, UINT64_MAX, &replacement->generation) == 0 &&
        parse_u64(tokens[6], 1, GUARD_REPLACEMENT_MAX_BINARY_BYTES,
                  &replacement->old_bytes) == 0 &&
        parse_u64(tokens[8], 1, UINT64_MAX, &replacement->old_dev) == 0 &&
        parse_u64(tokens[9], 1, UINT64_MAX, &replacement->old_ino) == 0 &&
        parse_u64(tokens[10], 1, GUARD_REPLACEMENT_MAX_BINARY_BYTES,
                  &replacement->new_bytes) == 0 &&
        parse_u64(tokens[12], 1, UINT64_MAX, &replacement->new_dev) == 0 &&
        parse_u64(tokens[13], 1, UINT64_MAX, &replacement->new_ino) == 0 ? 0 : -1;
}

static int read_record_at(int dir, const char *name, char output[GUARD_MAX_RECORD_BYTES], size_t *length) {
    int fd = openat(dir, name, O_RDONLY | O_NOFOLLOW | O_CLOEXEC);
    if (fd < 0) return errno == ENOENT ? 0 : -1;
    struct stat st;
    if (fstat(fd, &st) != 0 || !S_ISREG(st.st_mode) || st.st_uid != geteuid() ||
        (st.st_mode & 0777) != 0600 || st.st_nlink != 1 ||
        st.st_size <= 0 || st.st_size >= GUARD_MAX_RECORD_BYTES) {
        close(fd);
        return -1;
    }
    size_t used = 0;
    while (used < (size_t)st.st_size) {
        ssize_t count = read(fd, output + used, (size_t)st.st_size - used);
        if (count < 0 && errno == EINTR) continue;
        if (count <= 0) { close(fd); return -1; }
        used += (size_t)count;
    }
    close(fd);
    output[used] = '\0';
    *length = used;
    return 1;
}

static int load_plan_at(int dir, const char *name, guard_plan *plan) {
    char record[GUARD_MAX_RECORD_BYTES];
    size_t length;
    int present = read_record_at(dir, name, record, &length);
    if (present <= 0) return present;
    return deserialize_plan(record, length, plan) == 0 ? 1 : -1;
}

static int load_journal_at(int dir, guard_journal *journal) {
    char record[GUARD_MAX_RECORD_BYTES];
    size_t length;
    int present = read_record_at(dir, GUARD_JOURNAL, record, &length);
    if (present <= 0) return present;
    return deserialize_journal(record, length, journal) == 0 ? 1 : -1;
}

static int load_capture_at(int dir, guard_capture *capture) {
    char record[GUARD_MAX_RECORD_BYTES];
    size_t length;
    int present = read_record_at(dir, GUARD_CAPTURE, record, &length);
    if (present <= 0) return present;
    return deserialize_capture(record, length, capture) == 0 ? 1 : -1;
}

static int load_replacement_at(int dir, guard_replacement *replacement) {
    char record[GUARD_MAX_RECORD_BYTES];
    size_t length;
    int present = read_record_at(dir, GUARD_REPLACEMENT, record, &length);
    if (present <= 0) return present;
    return deserialize_replacement(record, length, replacement) == 0 ? 1 : -1;
}

static int replacement_same_transaction(const guard_replacement *left,
                                        const guard_replacement *right) {
    return strcmp(left->boot, right->boot) == 0 &&
        strcmp(left->nonce, right->nonce) == 0 && left->old_bytes == right->old_bytes &&
        strcmp(left->old_sha, right->old_sha) == 0 && left->old_dev == right->old_dev &&
        left->old_ino == right->old_ino && left->new_bytes == right->new_bytes &&
        strcmp(left->new_sha, right->new_sha) == 0 && left->new_dev == right->new_dev &&
        left->new_ino == right->new_ino && strcmp(left->new_build, right->new_build) == 0;
}

int load_replacement_reconciled(int dir, guard_replacement *replacement) {
    guard_replacement current, temporary;
    int final_state = load_replacement_at(dir, &current);
    char record[GUARD_MAX_RECORD_BYTES];
    size_t length = 0;
    int tmp_state = read_record_at(dir, GUARD_REPLACEMENT_TMP, record, &length);
    if (tmp_state == 1) tmp_state = deserialize_replacement(record, length, &temporary) == 0 ? 1 : -1;
    if (final_state < 0 || tmp_state < 0) return -1;
    if (tmp_state == 0) {
        if (final_state == 1) *replacement = current;
        return final_state;
    }
    if (final_state == 1 && replacement_same_transaction(&current, &temporary) &&
        temporary.generation == current.generation && temporary.phase == current.phase) {
        if (unlinkat(dir, GUARD_REPLACEMENT_TMP, 0) != 0 || fsync(dir) != 0) return -1;
        *replacement = current;
        return 1;
    }
    int promotable = final_state == 0
        ? temporary.phase == GUARD_REPLACEMENT_REQUESTED && temporary.generation == 1
        : replacement_same_transaction(&current, &temporary) &&
          temporary.generation == current.generation + 1 &&
          temporary.phase == current.phase + 1;
    if (!promotable) return -1;
    if (renameat(dir, GUARD_REPLACEMENT_TMP, dir, GUARD_REPLACEMENT) != 0) return -1;
    int synced = fsync(dir) == 0;
    guard_replacement promoted;
    int loaded = load_replacement_at(dir, &promoted);
    if (!synced || loaded != 1 || !replacement_same_transaction(&temporary, &promoted) ||
        temporary.phase != promoted.phase || temporary.generation != promoted.generation) return -1;
    *replacement = promoted;
    return 1;
}

static int atomic_write_at(
    int dir,
    const char *temporary,
    const char *final,
    const void *bytes,
    size_t size,
    enum guard_test_fault file_fault,
    enum guard_test_fault rename_fault,
    enum guard_test_fault dir_fault
) {
    guard_empty_sync_mark_pending();
    if (remove_fixed_nondir(dir, temporary) != 0) return -1;
    int fd = openat(dir, temporary, O_WRONLY | O_CREAT | O_EXCL | O_NOFOLLOW | O_CLOEXEC, 0600);
    if (fd < 0) return -1;
    int ok = write_complete(fd, bytes, size) == 0 && fchmod(fd, 0600) == 0 &&
        !TEST_FAULT(file_fault) && fsync(fd) == 0;
    if (close(fd) != 0) ok = 0;
    if (!ok) { (void)unlinkat(dir, temporary, 0); return -1; }
    if (TEST_FAULT(rename_fault) || renameat(dir, temporary, dir, final) != 0) {
        (void)unlinkat(dir, temporary, 0);
        return -1;
    }
    return !TEST_FAULT(dir_fault) && fsync(dir) == 0
        ? GUARD_PUBLISH_COMMITTED : GUARD_PUBLISH_INDETERMINATE;
}

static int store_plan_at(int dir, const char *name, const char *temporary, const guard_plan *plan) {
    char record[GUARD_MAX_RECORD_BYTES];
    int length = serialize_plan(plan, record);
    if (length < 0) return -1;
    enum guard_test_fault file_fault = strcmp(name, GUARD_MANIFEST) == 0
        ? GUARD_TEST_FAULT_MANIFEST_FILE_SYNC : GUARD_TEST_FAULT_DRAFT_FILE_SYNC;
    enum guard_test_fault rename_fault = strcmp(name, GUARD_MANIFEST) == 0
        ? GUARD_TEST_FAULT_MANIFEST_RENAME : GUARD_TEST_FAULT_DRAFT_RENAME;
    enum guard_test_fault dir_fault = strcmp(name, GUARD_MANIFEST) == 0
        ? GUARD_TEST_FAULT_MANIFEST_DIR_SYNC : GUARD_TEST_FAULT_DRAFT_DIR_SYNC;
    return atomic_write_at(dir, temporary, name, record, (size_t)length,
        file_fault, rename_fault, dir_fault);
}

int store_journal_at(int dir, const guard_journal *journal) {
    char record[GUARD_MAX_RECORD_BYTES];
    int length = serialize_journal(journal, record);
    if (length < 0) return -1;
    return atomic_write_at(dir, GUARD_JOURNAL_TMP, GUARD_JOURNAL,
        record, (size_t)length, GUARD_TEST_FAULT_JOURNAL_FILE_SYNC,
        GUARD_TEST_FAULT_JOURNAL_RENAME, GUARD_TEST_FAULT_JOURNAL_DIR_SYNC);
}

static int store_capture_at(int dir, const guard_capture *capture) {
    char record[GUARD_MAX_RECORD_BYTES];
    int length = serialize_capture(capture, record);
    if (length < 0) return -1;
    int stopped = capture->state != GUARD_CAPTURE_INTENT;
    return atomic_write_at(dir, GUARD_CAPTURE_TMP, GUARD_CAPTURE,
        record, (size_t)length,
        stopped ? GUARD_TEST_FAULT_CAPTURE_STOP_FILE_SYNC
                : GUARD_TEST_FAULT_CAPTURE_INTENT_FILE_SYNC,
        stopped ? GUARD_TEST_FAULT_CAPTURE_STOP_RENAME
                : GUARD_TEST_FAULT_CAPTURE_INTENT_RENAME,
        stopped ? GUARD_TEST_FAULT_CAPTURE_STOP_DIR_SYNC
                : GUARD_TEST_FAULT_CAPTURE_INTENT_DIR_SYNC);
}

int store_replacement_at(int dir, const guard_replacement *replacement) {
    char record[GUARD_MAX_RECORD_BYTES];
    int length = serialize_replacement(replacement, record);
    if (length < 0) return GUARD_PUBLISH_FAILED;
    enum guard_test_fault dir_fault = replacement->phase == GUARD_REPLACEMENT_BACKUP_DURABLE
        ? GUARD_TEST_FAULT_REPLACEMENT_BACKUP_DIR_SYNC
        : (replacement->phase == GUARD_REPLACEMENT_SWAPPED
            ? GUARD_TEST_FAULT_REPLACEMENT_SWAPPED_DIR_SYNC
            : GUARD_TEST_FAULT_REPLACEMENT_DIR_SYNC);
    enum guard_test_fault retained_tmp_fault = replacement->phase == GUARD_REPLACEMENT_REQUESTED
        ? GUARD_TEST_FAULT_REPLACEMENT_REQUESTED_TMP_SYNCED
        : (replacement->phase == GUARD_REPLACEMENT_GRANTED
            ? GUARD_TEST_FAULT_REPLACEMENT_GRANTED_TMP_SYNCED
            : (replacement->phase == GUARD_REPLACEMENT_BACKUP_DURABLE
                ? GUARD_TEST_FAULT_REPLACEMENT_BACKUP_TMP_SYNCED
                : GUARD_TEST_FAULT_REPLACEMENT_SWAPPED_TMP_SYNCED));
    guard_empty_sync_mark_pending();
    if (remove_fixed_nondir(dir, GUARD_REPLACEMENT_TMP) != 0) return GUARD_PUBLISH_FAILED;
    int fd = openat(dir, GUARD_REPLACEMENT_TMP,
        O_WRONLY | O_CREAT | O_EXCL | O_NOFOLLOW | O_CLOEXEC, 0600);
    if (fd < 0) return GUARD_PUBLISH_FAILED;
    int durable = write_complete(fd, record, (size_t)length) == 0 && fchmod(fd, 0600) == 0 &&
        !TEST_FAULT(GUARD_TEST_FAULT_REPLACEMENT_FILE_SYNC) && fsync(fd) == 0;
    if (close(fd) != 0) durable = 0;
    if (!durable) {
        (void)remove_fixed_nondir(dir, GUARD_REPLACEMENT_TMP);
        return GUARD_PUBLISH_FAILED;
    }
    if (TEST_FAULT(retained_tmp_fault)) return GUARD_PUBLISH_INDETERMINATE;
    if (TEST_FAULT(GUARD_TEST_FAULT_REPLACEMENT_RENAME) ||
        renameat(dir, GUARD_REPLACEMENT_TMP, dir, GUARD_REPLACEMENT) != 0) {
        (void)remove_fixed_nondir(dir, GUARD_REPLACEMENT_TMP);
        return GUARD_PUBLISH_FAILED;
    }
    return !TEST_FAULT(dir_fault) && fsync(dir) == 0
        ? GUARD_PUBLISH_COMMITTED : GUARD_PUBLISH_INDETERMINATE;
}

static int plan_record_sha(const guard_plan *plan, char output[65]) {
    char record[GUARD_MAX_RECORD_BYTES];
    int length = serialize_plan(plan, record);
    if (length < 0) return -1;
    hapaneld_sha256 hash;
    unsigned char digest[32];
    hapaneld_sha256_init(&hash);
    hapaneld_sha256_update(&hash, record, (size_t)length);
    hapaneld_sha256_final(&hash, digest);
    hapaneld_sha256_hex(digest, output);
    return 0;
}

static int initialize_capture(const guard_plan *draft, guard_capture *capture) {
    memset(capture, 0, sizeof *capture);
    snprintf(capture->session, sizeof capture->session, "%s", draft->session);
    capture->draft_generation = draft->generation;
    capture->state = GUARD_CAPTURE_INTENT;
    return plan_record_sha(draft, capture->draft_sha);
}

static int capture_matches_draft(const guard_capture *capture, const guard_plan *draft) {
    char draft_sha[65];
    return strcmp(capture->session, draft->session) == 0 &&
        capture->draft_generation == draft->generation &&
        plan_record_sha(draft, draft_sha) == 0 && strcmp(capture->draft_sha, draft_sha) == 0;
}

static int capture_matches_manifest_predecessor(const guard_capture *capture,
                                                const guard_plan *manifest) {
    if (!manifest->captured || manifest->generation <= 1) return 0;
    guard_plan draft = *manifest;
    draft.generation--;
    draft.captured = 0;
    draft.db_dir_dev = 0;
    draft.db_dir_ino = 0;
    draft.db_dev = 0;
    draft.db_ino = 0;
    draft.db_uid = 0;
    draft.db_gid = 0;
    draft.db_mode = 0;
    draft.db_label[0] = '\0';
    return capture_matches_draft(capture, &draft);
}

static int initialize_journal(const guard_plan *plan, guard_journal *journal) {
    memset(journal, 0, sizeof *journal);
    snprintf(journal->session, sizeof journal->session, "%s", plan->session);
    journal->manifest_generation = plan->generation;
    if (plan_record_sha(plan, journal->manifest_sha) != 0) return -1;
    journal->generation = plan->generation;
    journal->phase = GUARD_PHASE_PREPARED;
    snprintf(journal->role, sizeof journal->role, "NONE");
    snprintf(journal->installed_sha, sizeof journal->installed_sha, "NONE");
    snprintf(journal->error, sizeof journal->error, "NONE");
    snprintf(journal->outcome, sizeof journal->outcome, "NONE");
    journal->pm_settled = 1;
    snprintf(journal->premigrate_sha, sizeof journal->premigrate_sha, "NONE");
    snprintf(journal->b_primary_sha, sizeof journal->b_primary_sha, "NONE");
    snprintf(journal->retirement_sha, sizeof journal->retirement_sha, "NONE");
    return 0;
}

static int journal_matches_plan(const guard_plan *plan, const guard_journal *journal) {
    char manifest_sha[65];
    if (plan_record_sha(plan, manifest_sha) != 0 ||
        strcmp(plan->session, journal->session) != 0 ||
        journal->manifest_generation != plan->generation ||
        strcmp(journal->manifest_sha, manifest_sha) != 0 ||
        journal->generation < plan->generation || journal->deadline_ms > plan->overall_deadline_ms ||
        journal->phase < GUARD_PHASE_PREPARED || journal->phase > GUARD_PHASE_AMBIGUOUS ||
        ((journal->phase == GUARD_PHASE_RETIRING) !=
         lower_hex_64(journal->retirement_sha)) ||
        (journal->phase != GUARD_PHASE_RETIRING &&
         strcmp(journal->retirement_sha, "NONE") != 0))
        return 0;
    int submitted = journal->phase == GUARD_PHASE_SUBMITTED_A ||
        journal->phase == GUARD_PHASE_SUBMITTED_B ||
        journal->phase == GUARD_PHASE_ROLLBACK_A_SUBMITTED;
    int rollback_phase = journal->phase == GUARD_PHASE_ROLLBACK_REQUIRED ||
        journal->phase == GUARD_PHASE_ROLLBACK_A_SUBMITTED ||
        journal->phase == GUARD_PHASE_ROLLBACK_DB_PREPARED ||
        journal->phase == GUARD_PHASE_ROLLBACK_DB_RESTORED;
    if ((submitted && journal->pm_settled) ||
        (journal->pm_spawned != (journal->pm_pid > 1 && journal->pm_start_ticks > 0)) ||
        (journal->pm_spawned && !submitted) ||
        (!journal->pm_spawned && (journal->pm_pid != 0 || journal->pm_start_ticks != 0)) ||
        (journal->rollback_attempt_consumed &&
         journal->recovery_deadline_ms != plan->overall_deadline_ms) ||
        (!journal->rollback_attempt_consumed && journal->recovery_deadline_ms != 0) ||
        ((journal->phase == GUARD_PHASE_ROLLBACK_A_SUBMITTED ||
          journal->phase == GUARD_PHASE_ROLLBACK_DB_PREPARED ||
          journal->phase == GUARD_PHASE_ROLLBACK_DB_RESTORED) &&
         !journal->rollback_attempt_consumed) ||
        (rollback_phase && journal->recovery_deadline_ms != 0 &&
         journal->recovery_deadline_ms != plan->overall_deadline_ms))
        return 0;
    int waits = journal->phase == GUARD_PHASE_WAIT_A_HEALTH ||
        journal->phase == GUARD_PHASE_WAIT_B_HEALTH ||
        journal->phase == GUARD_PHASE_WAIT_A_REFUSAL ||
        journal->phase == GUARD_PHASE_ROLLBACK_DB_RESTORED;
    if (waits != (journal->deadline_ms != 0)) return 0;
    if ((journal->phase == GUARD_PHASE_WAIT_B_HEALTH ||
         journal->phase == GUARD_PHASE_WAIT_A_REFUSAL) &&
        journal->deadline_ms > plan->forward_deadline_ms) return 0;
    const guard_artifact *expected = NULL;
    switch (journal->phase) {
        case GUARD_PHASE_WAIT_B_HEALTH:
        case GUARD_PHASE_B_HEALTHY:
        case GUARD_PHASE_RECOVERY_WITHHELD:
        case GUARD_PHASE_WAIT_A_REFUSAL:
        case GUARD_PHASE_A_REFUSED:
        case GUARD_PHASE_RECOVERY_RESTORED:
            expected = &plan->b;
            break;
        case GUARD_PHASE_WAIT_A_HEALTH:
        case GUARD_PHASE_ROLLBACK_DB_PREPARED:
        case GUARD_PHASE_ROLLBACK_DB_RESTORED:
        case GUARD_PHASE_A_HEALTHY:
        case GUARD_PHASE_FINALIZED:
        case GUARD_PHASE_RETIRING:
            expected = &plan->a;
            break;
        default:
            break;
    }
    if (!expected)
        return strcmp(journal->role, "NONE") == 0 &&
            strcmp(journal->installed_sha, "NONE") == 0 &&
            journal->version_code == 0 && journal->schema == 0;
    return strcmp(journal->role, expected == &plan->a ? "A" : "B") == 0 &&
        strcmp(journal->installed_sha, expected->sha) == 0 &&
        journal->version_code == expected->version_code &&
        journal->schema == expected->expected_schema;
}

static int journal_custody_exact(int dir, const guard_plan *plan,
                                 const guard_journal *journal) {
    int has_recovery = journal->premigrate_bytes != 0 || journal->b_primary_bytes != 0;
    if (has_recovery) {
        if (journal->premigrate_bytes != plan->baseline_bytes ||
            strcmp(journal->premigrate_sha, plan->baseline_sha) != 0 ||
            journal->b_primary_bytes == 0 || !lower_hex_64(journal->b_primary_sha))
            return 0;
        int premigrate = known_file_present(dir, GUARD_PREMIGRATE);
        int primary = known_file_present(dir, GUARD_B_PRIMARY);
        int intent_only = journal->phase == GUARD_PHASE_B_HEALTHY;
        if (premigrate < 0 || primary < 0 ||
            (premigrate == 1 && hash_regular_at(dir, GUARD_PREMIGRATE,
                journal->premigrate_bytes, journal->premigrate_sha) != 0) ||
            (primary == 1 && hash_regular_at(dir, GUARD_B_PRIMARY,
                journal->b_primary_bytes, journal->b_primary_sha) != 0) ||
            (!intent_only && (premigrate != 1 || primary != 1)))
            return 0;
    } else {
        int premigrate = known_file_present(dir, GUARD_PREMIGRATE);
        int primary = known_file_present(dir, GUARD_B_PRIMARY);
        /* WITHHOLD seals premigrate first.  A crash or lost dir-fsync result after that
         * rename has one uniquely recoverable pre-journal topology: the B_HEALTHY
         * journal still carries no recovery identity, the sealed file is the exact
         * immutable baseline, and B-primary has not appeared.  Admit only that cut so
         * the same action can verify the existing premigrate and finish B-primary
         * custody; every other unjournaled recovery object remains HOLD. */
        int partial_withhold = journal->phase == GUARD_PHASE_B_HEALTHY &&
            premigrate == 1 && primary == 0 &&
            hash_regular_at(dir, GUARD_PREMIGRATE, plan->baseline_bytes,
                            plan->baseline_sha) == 0;
        if (strcmp(journal->premigrate_sha, "NONE") != 0 ||
            strcmp(journal->b_primary_sha, "NONE") != 0 ||
            premigrate < 0 || primary < 0 ||
            (!partial_withhold && (premigrate != 0 || primary != 0)))
            return 0;
    }
    int rolled_back = strncmp(journal->outcome, "ROLLED_BACK_", 12) == 0 ||
        (journal->phase == GUARD_PHASE_A_HEALTHY &&
         strcmp(journal->outcome, "NONE") == 0 &&
         strcmp(journal->error, "NONE") != 0);
    int must_have = journal->phase == GUARD_PHASE_RECOVERY_WITHHELD ||
        journal->phase == GUARD_PHASE_WAIT_A_REFUSAL ||
        journal->phase == GUARD_PHASE_A_REFUSED ||
        journal->phase == GUARD_PHASE_RECOVERY_RESTORED ||
        journal->phase == GUARD_PHASE_SUBMITTED_A ||
        journal->phase == GUARD_PHASE_WAIT_A_HEALTH ||
        ((journal->phase == GUARD_PHASE_A_HEALTHY ||
          journal->phase == GUARD_PHASE_FINALIZED ||
          journal->phase == GUARD_PHASE_RETIRING) && !rolled_back);
    return !must_have || has_recovery;
}

static int plan_identity_equal(const guard_plan *a, const guard_plan *b) {
    return strcmp(a->session, b->session) == 0 && strcmp(a->boot, b->boot) == 0 &&
        strcmp(a->package, b->package) == 0 &&
        strcmp(a->signer, b->signer) == 0 &&
        a->overall_deadline_ms == b->overall_deadline_ms &&
        a->forward_deadline_ms == b->forward_deadline_ms &&
        a->settings_authority_version == b->settings_authority_version &&
        a->settings_authority_bytes == b->settings_authority_bytes &&
        strcmp(a->settings_authority_sha, b->settings_authority_sha) == 0 &&
        a->settings_authority_staged == b->settings_authority_staged &&
        a->baseline_bytes == b->baseline_bytes && strcmp(a->baseline_sha, b->baseline_sha) == 0 &&
        a->baseline_schema == b->baseline_schema &&
        a->baseline_app_state == b->baseline_app_state &&
        strcmp(a->baseline_app_state_sha, b->baseline_app_state_sha) == 0 &&
        strcmp(a->baseline_settings_sha, b->baseline_settings_sha) == 0 &&
        a->a.defined == b->a.defined && a->a.staged == b->a.staged &&
        a->a.bytes == b->a.bytes && strcmp(a->a.sha, b->a.sha) == 0 &&
        a->a.version_code == b->a.version_code && a->a.contract_min == b->a.contract_min &&
        a->a.contract_max == b->a.contract_max && a->a.expected_schema == b->a.expected_schema &&
        a->b.defined == b->b.defined && a->b.staged == b->b.staged &&
        a->b.bytes == b->b.bytes && strcmp(a->b.sha, b->b.sha) == 0 &&
        a->b.version_code == b->b.version_code && a->b.contract_min == b->b.contract_min &&
        a->b.contract_max == b->b.contract_max && a->b.expected_schema == b->b.expected_schema;
}

static int known_namespace_name(const char *name) {
    static const char *const names[] = {
        GUARD_OWNER_LOCK, GUARD_DRAFT, GUARD_DRAFT_TMP, GUARD_MANIFEST, GUARD_MANIFEST_TMP,
        GUARD_JOURNAL, GUARD_JOURNAL_TMP, GUARD_CAPTURE, GUARD_CAPTURE_TMP,
        GUARD_REPLACEMENT, GUARD_REPLACEMENT_TMP,
        GUARD_A_APK, GUARD_B_APK, GUARD_A_UPLOAD,
        GUARD_B_UPLOAD, GUARD_BASELINE, GUARD_BASELINE_TMP,
        GUARD_PREMIGRATE, GUARD_PREMIGRATE_TMP, GUARD_B_PRIMARY, GUARD_B_PRIMARY_TMP,
        GUARD_HEALTH_COPY, GUARD_HEALTH_COPY_TMP,
        GUARD_SETTINGS, GUARD_SETTINGS_UPLOAD,
    };
    for (size_t i = 0; i < sizeof names / sizeof names[0]; i++)
        if (strcmp(name, names[i]) == 0) return 1;
    return 0;
}

static int namespace_has_only_known_names(int dir) {
    int duplicate = openat(dir, ".", O_RDONLY | O_DIRECTORY | O_NOFOLLOW | O_CLOEXEC);
    if (duplicate < 0) return 0;
    DIR *stream = fdopendir(duplicate);
    if (!stream) { close(duplicate); return 0; }
    int safe = 1;
    errno = 0;
    for (struct dirent *entry = readdir(stream); entry; entry = readdir(stream)) {
        if (strcmp(entry->d_name, ".") == 0 || strcmp(entry->d_name, "..") == 0) continue;
        if (!known_namespace_name(entry->d_name)) { safe = 0; break; }
        errno = 0;
    }
    if (errno != 0) safe = 0;
    closedir(stream);
    return safe;
}

/* Only load_manifest_reconciled calls this, after it has hashed every staged artifact
 * and validated the settings authority under the same guard lock. */
static int remove_reconciled_temps(int dir) {
    static const char *const names[] = {
        GUARD_DRAFT_TMP, GUARD_MANIFEST_TMP, GUARD_JOURNAL_TMP, GUARD_CAPTURE_TMP,
        GUARD_A_UPLOAD, GUARD_B_UPLOAD, GUARD_BASELINE_TMP,
        GUARD_PREMIGRATE_TMP, GUARD_B_PRIMARY_TMP,
        GUARD_HEALTH_COPY, GUARD_HEALTH_COPY_TMP,
        GUARD_SETTINGS_UPLOAD,
    };
    int changed = 0;
    for (size_t i = 0; i < sizeof names / sizeof names[0]; i++) {
        int present = known_file_present(dir, names[i]);
        if (present < 0) return -1;
        if (present == 1) {
            if (remove_fixed_nondir(dir, names[i]) != 0) return -1;
            changed = 1;
        }
    }
    return !changed || fsync(dir) == 0 ? 0 : -1;
}

static int cleanup_committed_capture_at(int dir, int draft_present, int capture_present) {
    if (capture_present) {
        if (unlinkat(dir, GUARD_CAPTURE, 0) != 0 || fsync(dir) != 0)
            return GUARD_PUBLISH_INDETERMINATE;
        if (TEST_FAULT(GUARD_TEST_FAULT_CAPTURE_CLEANUP_AFTER_CAPTURE))
            return GUARD_PUBLISH_INDETERMINATE;
    }
    if (draft_present && (unlinkat(dir, GUARD_DRAFT, 0) != 0 || fsync(dir) != 0))
        return GUARD_PUBLISH_INDETERMINATE;
    return GUARD_PUBLISH_COMMITTED;
}

static int load_manifest_reconciled(int dir, guard_plan *plan, guard_journal *journal,
                                    int repair_missing_journal) {
    int loaded = load_plan_at(dir, GUARD_MANIFEST, plan);
    if (loaded <= 0) return loaded;
    if (!namespace_has_only_known_names(dir) || !plan_boot_is_current(plan) || !plan->captured ||
        !plan->a.staged || !plan->b.staged || !plans_compatible(plan) ||
        plan->db_dir_dev == 0 || plan->db_dir_ino == 0 || plan->db_dev == 0 ||
        plan->db_ino == 0 || plan->db_mode == 0 || !plan->db_label[0] ||
        hash_regular_at(dir, GUARD_A_APK, plan->a.bytes, plan->a.sha) != 0 ||
        hash_regular_at(dir, GUARD_B_APK, plan->b.bytes, plan->b.sha) != 0 ||
        hash_regular_at(dir, GUARD_BASELINE, plan->baseline_bytes, plan->baseline_sha) != 0 ||
        !plan->settings_authority_staged ||
        validate_settings_authority_at(dir, plan) != 0)
        return -1;
    guard_plan draft;
    int draft_state = load_plan_at(dir, GUARD_DRAFT, &draft);
    if (draft_state < 0 || (draft_state == 1 &&
        (!plan_identity_equal(&draft, plan) || draft.captured || draft.generation + 1 != plan->generation)))
        return -1;
    guard_capture capture;
    int capture_state = load_capture_at(dir, &capture);
    int capture_valid = capture_state != 1 ||
        (capture.state == GUARD_CAPTURE_STOP_ATTEMPTED &&
         ((draft_state == 1 && capture_matches_draft(&capture, &draft)) ||
          (draft_state == 0 && capture_matches_manifest_predecessor(&capture, plan))));
    if (capture_state < 0 || !capture_valid)
        return -1;
    int journal_state = load_journal_at(dir, journal);
    if (journal_state == 0 && repair_missing_journal) {
        /* The only legitimate missing-journal topology is the initial manifest publication
         * window: the exact preceding draft is still present and proves that no later phase
         * could have existed.  Never manufacture PREPARED from a bare manifest because doing
         * so after journal loss could replay an already-submitted package operation. */
        if (draft_state != 1) return -1;
        if (initialize_journal(plan, journal) != 0) return -1;
        if (store_journal_at(dir, journal) != 0) return -1;
        journal_state = 1;
    }
    if (journal_state != 1 || !journal_matches_plan(plan, journal) ||
        !journal_custody_exact(dir, plan, journal)) return -1;
    if (remove_reconciled_temps(dir) != 0) return -1;
    if (cleanup_committed_capture_at(dir, draft_state == 1, capture_state == 1) !=
        GUARD_PUBLISH_COMMITTED) return -1;
    return 1;
}

static int plan_role(guard_plan *plan, const char *role, guard_artifact **artifact,
                     const char **name, const char **upload) {
    if (strcmp(role, "A") == 0) {
        *artifact = &plan->a; *name = GUARD_A_APK; *upload = GUARD_A_UPLOAD; return 0;
    }
    if (strcmp(role, "B") == 0) {
        *artifact = &plan->b; *name = GUARD_B_APK; *upload = GUARD_B_UPLOAD; return 0;
    }
    return -1;
}

static int plans_compatible(const guard_plan *plan) {
    if (!plan->a.defined || !plan->b.defined) return 1;
    return plan->a.version_code < plan->b.version_code &&
        plan->a.expected_schema == plan->baseline_schema &&
        plan->a.expected_schema < UINT32_MAX &&
        plan->b.expected_schema == plan->a.expected_schema + 1 &&
        plan->a.contract_min <= plan->baseline_schema &&
        plan->a.contract_max >= plan->baseline_schema &&
        plan->a.contract_max < plan->b.expected_schema &&
        plan->b.contract_min <= plan->baseline_schema &&
        plan->b.contract_max >= plan->b.expected_schema &&
        plan->b.expected_schema > plan->a.expected_schema;
}

static int reconcile_staged_artifacts(int dir, guard_plan *plan) {
    int changed = 0;
    const char *names[2] = { GUARD_A_APK, GUARD_B_APK };
    guard_artifact *artifacts[2] = { &plan->a, &plan->b };
    for (size_t i = 0; i < 2; i++) {
        guard_artifact *artifact = artifacts[i];
        if (!artifact->defined) continue;
        int exact = hash_regular_at(dir, names[i], artifact->bytes, artifact->sha) == 0;
        if (artifact->staged && !exact) return -1;
        if (!artifact->staged && exact) {
            artifact->staged = 1;
            changed = 1;
        }
    }
    int settings_exact = hash_regular_at(dir, GUARD_SETTINGS,
        plan->settings_authority_bytes, plan->settings_authority_sha) == 0;
    if (plan->settings_authority_staged &&
        (!settings_exact || validate_settings_authority_at(dir, plan) != 0)) return -1;
    if (!plan->settings_authority_staged && settings_exact) {
        if (validate_settings_authority_at(dir, plan) != 0) return -1;
        plan->settings_authority_staged = 1;
        changed = 1;
    }
    if (!changed) return 0;
    plan->generation++;
    return store_plan_at(dir, GUARD_DRAFT, GUARD_DRAFT_TMP, plan);
}

static int load_draft_reconciled(int dir, guard_plan *plan) {
    int loaded = load_plan_at(dir, GUARD_DRAFT, plan);
    if (loaded == 0) return reconcile_orphaned_cancel_at(dir) < 0 ? -1 : 0;
    if (loaded < 0 || !namespace_has_only_known_names(dir) || !plan_boot_is_current(plan))
        return -1;
    guard_capture capture;
    int capture_state = load_capture_at(dir, &capture);
    if (capture_state < 0) return -1;
    if (capture_state == 1 && capture.state == GUARD_CAPTURE_CANCEL_INTENT) {
        if (!capture_matches_draft(&capture, plan)) return -1;
        return finish_cancel_locked(dir, plan, &capture) == GUARD_PUBLISH_COMMITTED ? 0 : -1;
    }
    uint64_t now = loaded == 1 ? monotonic_ms() : 0;
    if (now == 0 || now >= plan->overall_deadline_ms || reconcile_staged_artifacts(dir, plan) != 0)
        return -1;
    if (loaded == 1) {
        int baseline = known_file_present(dir, GUARD_BASELINE);
        if (baseline < 0 || (baseline == 1 &&
            (!plan->a.staged || !plan->b.staged ||
             hash_regular_at(dir, GUARD_BASELINE, plan->baseline_bytes, plan->baseline_sha) != 0)))
            return -1;
    }
    return loaded;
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

static uint64_t monotonic_ms(void) {
#ifdef HAPANELD_TEST
    if (test_now_ms != 0) return test_now_ms;
#endif
    struct timespec now;
    if (clock_gettime(CLOCK_MONOTONIC, &now) != 0 || now.tv_sec < 0) return 0;
    uint64_t seconds = (uint64_t)now.tv_sec;
    if (seconds > UINT64_MAX / 1000ULL) return 0;
    return seconds * 1000ULL + (uint64_t)now.tv_nsec / 1000000ULL;
}

void journal_set_role(guard_journal *journal, const char *role,
                             const guard_artifact *artifact) {
    snprintf(journal->role, sizeof journal->role, "%s", role);
    snprintf(journal->installed_sha, sizeof journal->installed_sha, "%s", artifact->sha);
    journal->version_code = artifact->version_code;
    journal->schema = artifact->expected_schema;
}

static void journal_clear_role(guard_journal *journal) {
    snprintf(journal->role, sizeof journal->role, "NONE");
    snprintf(journal->installed_sha, sizeof journal->installed_sha, "NONE");
    journal->version_code = 0;
    journal->schema = 0;
}

static void journal_clear_pm_process(guard_journal *journal) {
    journal->pm_spawned = 0;
    journal->pm_pid = 0;
    journal->pm_start_ticks = 0;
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
        uint64_t now = monotonic_ms();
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
    uint64_t now = monotonic_ms();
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

int stat_identity_unchanged_strict(const struct stat *before,
                                          const struct stat *after) {
    return before->st_dev == after->st_dev && before->st_ino == after->st_ino &&
        before->st_uid == after->st_uid && before->st_gid == after->st_gid &&
        before->st_mode == after->st_mode && before->st_nlink == after->st_nlink &&
        before->st_size == after->st_size &&
        before->st_mtim.tv_sec == after->st_mtim.tv_sec &&
        before->st_mtim.tv_nsec == after->st_mtim.tv_nsec &&
        before->st_ctim.tv_sec == after->st_ctim.tv_sec &&
        before->st_ctim.tv_nsec == after->st_ctim.tv_nsec;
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
    uint64_t now = monotonic_ms();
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
    uint64_t now = monotonic_ms();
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

static int format_guard_evidence(const guard_plan *plan, const guard_journal *journal,
                                 int manifested,
                                 char evidence[GUARD_EVIDENCE_MAX_BYTES]) {
    int length = snprintf(evidence, GUARD_EVIDENCE_MAX_BYTES,
        "OK GUARDEVIDENCE 1\n"
        "SESSION %s\nBOOT %s\nPACKAGE %s\nSIGNER %s\n"
        "STATE %" PRIu64 " %s %s %s %" PRIu64 " %u %s %s %" PRIu64 " %" PRIu64 "\n"
        "BASELINE %" PRIu64 " %s %u %" PRIu64 " %s %s\n"
        "SETTINGS %u %" PRIu64 " %s\n"
        "A %d %d %" PRIu64 " %s %" PRIu64 " %u %u %u\n"
        "B %d %d %" PRIu64 " %s %" PRIu64 " %u %u %u\n"
        "PREMIGRATE %" PRIu64 " %s\n"
        "B_PRIMARY %" PRIu64 " %s\nEND\n",
        plan->session, plan->boot, plan->package, plan->signer,
        manifested ? journal->generation : plan->generation,
        guard_phase_name(manifested ? journal->phase : GUARD_PHASE_STAGING),
        manifested ? journal->role : "NONE", manifested ? journal->installed_sha : "NONE",
        manifested ? journal->version_code : 0, manifested ? journal->schema : 0,
        manifested ? journal->error : "NONE", manifested ? journal->outcome : "NONE",
        plan->overall_deadline_ms, plan->forward_deadline_ms,
        plan->baseline_bytes, plan->baseline_sha, plan->baseline_schema, plan->baseline_app_state,
        plan->baseline_app_state_sha, plan->baseline_settings_sha,
        plan->settings_authority_version, plan->settings_authority_bytes,
        plan->settings_authority_sha,
        plan->a.defined, plan->a.staged, plan->a.bytes,
        plan->a.defined ? plan->a.sha : "NONE",
        plan->a.version_code, plan->a.contract_min, plan->a.contract_max,
        plan->a.expected_schema,
        plan->b.defined, plan->b.staged, plan->b.bytes,
        plan->b.defined ? plan->b.sha : "NONE",
        plan->b.version_code, plan->b.contract_min, plan->b.contract_max,
        plan->b.expected_schema,
        manifested ? journal->premigrate_bytes : 0,
        manifested ? journal->premigrate_sha : "NONE",
        manifested ? journal->b_primary_bytes : 0,
        manifested ? journal->b_primary_sha : "NONE");
    return length > 0 && length < GUARD_EVIDENCE_MAX_BYTES ? length : -1;
}

static int guard_evidence_sha(const guard_plan *plan, const guard_journal *journal,
                              char output[65]) {
    char evidence[GUARD_EVIDENCE_MAX_BYTES];
    int length = format_guard_evidence(plan, journal, 1, evidence);
    if (length < 0) return -1;
    hapaneld_sha256 hash;
    unsigned char digest[32];
    hapaneld_sha256_init(&hash);
    hapaneld_sha256_update(&hash, evidence, (size_t)length);
    hapaneld_sha256_final(&hash, digest);
    hapaneld_sha256_hex(digest, output);
    return 0;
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

static int unlink_owned_artifact(int dir, const char *name, const guard_artifact *artifact) {
    if (!artifact->defined) return 0;
    struct stat st;
    if (fstatat(dir, name, &st, AT_SYMLINK_NOFOLLOW) != 0) return errno == ENOENT ? 0 : -1;
    if (hash_regular_at(dir, name, artifact->bytes, artifact->sha) != 0) return -1;
    return unlinkat(dir, name, 0);
}

static int cancel_marker_only(int dir) {
    int duplicate = openat(dir, ".", O_RDONLY | O_DIRECTORY | O_NOFOLLOW | O_CLOEXEC);
    if (duplicate < 0) return 0;
    DIR *stream = fdopendir(duplicate);
    if (!stream) { close(duplicate); return 0; }
    int safe = 1;
    errno = 0;
    for (struct dirent *entry = readdir(stream); entry; entry = readdir(stream)) {
        if (strcmp(entry->d_name, ".") == 0 || strcmp(entry->d_name, "..") == 0 ||
            strcmp(entry->d_name, GUARD_OWNER_LOCK) == 0 ||
            strcmp(entry->d_name, GUARD_CAPTURE) == 0 ||
            strcmp(entry->d_name, GUARD_CAPTURE_TMP) == 0) {
            errno = 0;
            continue;
        }
        safe = 0;
        break;
    }
    if (errno != 0) safe = 0;
    closedir(stream);
    return safe;
}

static int reconcile_orphaned_cancel_at(int dir) {
    guard_capture capture;
    int state = load_capture_at(dir, &capture);
    if (state == 0) return 0;
    if (state != 1 || capture.state != GUARD_CAPTURE_CANCEL_INTENT ||
        !cancel_marker_only(dir)) return -1;
    if (remove_fixed_nondir(dir, GUARD_CAPTURE_TMP) != 0) return -1;
    atomic_store(guard_empty_sync_slot(), 1);
    if (unlinkat(dir, GUARD_CAPTURE, 0) != 0 || fsync(dir) != 0) return -1;
    atomic_store(guard_empty_sync_slot(), 0);
    return 1;
}

static int finish_cancel_locked(int dir, const guard_plan *plan,
                                const guard_capture *capture) {
    if (!capture_matches_draft(capture, plan) ||
        capture->state != GUARD_CAPTURE_CANCEL_INTENT) return GUARD_PUBLISH_FAILED;
    if (unlink_owned_artifact(dir, GUARD_A_APK, &plan->a) != 0 || fsync(dir) != 0)
        return GUARD_PUBLISH_INDETERMINATE;
    if (TEST_FAULT(GUARD_TEST_FAULT_CANCEL_AFTER_ARTIFACT))
        return GUARD_PUBLISH_INDETERMINATE;
    if (unlink_owned_artifact(dir, GUARD_B_APK, &plan->b) != 0)
        return GUARD_PUBLISH_INDETERMINATE;
    int settings = known_file_present(dir, GUARD_SETTINGS);
    if (settings < 0 || (settings == 1 &&
        (!plan->settings_authority_staged || validate_settings_authority_at(dir, plan) != 0 ||
         unlinkat(dir, GUARD_SETTINGS, 0) != 0))) return GUARD_PUBLISH_INDETERMINATE;
    int baseline = known_file_present(dir, GUARD_BASELINE);
    if (baseline < 0 || (baseline == 1 &&
        (hash_regular_at(dir, GUARD_BASELINE, plan->baseline_bytes, plan->baseline_sha) != 0 ||
         unlinkat(dir, GUARD_BASELINE, 0) != 0))) return GUARD_PUBLISH_INDETERMINATE;
    static const char *const transient[] = {
        GUARD_DRAFT_TMP, GUARD_MANIFEST_TMP, GUARD_JOURNAL_TMP, GUARD_CAPTURE_TMP,
        GUARD_A_UPLOAD, GUARD_B_UPLOAD, GUARD_SETTINGS_UPLOAD, GUARD_BASELINE_TMP,
        GUARD_PREMIGRATE_TMP, GUARD_B_PRIMARY_TMP, GUARD_HEALTH_COPY,
        GUARD_HEALTH_COPY_TMP,
    };
    for (size_t i = 0; i < sizeof transient / sizeof transient[0]; i++)
        if (remove_fixed_nondir(dir, transient[i]) != 0) return GUARD_PUBLISH_INDETERMINATE;
    if (known_file_present(dir, GUARD_MANIFEST) != 0 ||
        known_file_present(dir, GUARD_JOURNAL) != 0 ||
        known_file_present(dir, GUARD_PREMIGRATE) != 0 ||
        known_file_present(dir, GUARD_B_PRIMARY) != 0 ||
        known_file_present(dir, GUARD_REPLACEMENT) != 0 ||
        known_file_present(dir, GUARD_REPLACEMENT_TMP) != 0 || fsync(dir) != 0)
        return GUARD_PUBLISH_INDETERMINATE;
    if (unlinkat(dir, GUARD_DRAFT, 0) != 0 || fsync(dir) != 0)
        return GUARD_PUBLISH_INDETERMINATE;
    if (TEST_FAULT(GUARD_TEST_FAULT_CANCEL_AFTER_DRAFT))
        return GUARD_PUBLISH_INDETERMINATE;
    atomic_store(guard_empty_sync_slot(), 1);
    if (unlinkat(dir, GUARD_CAPTURE, 0) != 0 || fsync(dir) != 0)
        return GUARD_PUBLISH_INDETERMINATE;
    atomic_store(guard_empty_sync_slot(), 0);
    return GUARD_PUBLISH_COMMITTED;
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
        uint64_t now = monotonic_ms();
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
        uint64_t now = monotonic_ms();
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
        uint64_t now = monotonic_ms();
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
            uint64_t now = monotonic_ms();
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
    uint64_t overall_now = monotonic_ms();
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
            uint64_t now = monotonic_ms();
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
        uint64_t now = monotonic_ms();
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
    uint64_t now = monotonic_ms();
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
        uint64_t now = monotonic_ms();
        if (load_failed_capture_at(dir, &plan, &capture) &&
            capture.state == GUARD_CAPTURE_FAILED_LAUNCHING &&
            load_draft_reconciled(dir, &plan) == 1 &&
            installed_apk_stable_exact(plan.package, &plan.a) == 0 &&
            (now = monotonic_ms()) != 0 && now < plan.overall_deadline_ms) {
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

    uint64_t now = monotonic_ms();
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
    uint64_t now = monotonic_ms();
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

int known_file_present(int dir, const char *name) {
    struct stat st;
    if (fstatat(dir, name, &st, AT_SYMLINK_NOFOLLOW) == 0) return 1;
    return errno == ENOENT ? 0 : -1;
}

int empty_inventory_safe(int dir) {
    int duplicate = openat(dir, ".", O_RDONLY | O_DIRECTORY | O_NOFOLLOW | O_CLOEXEC);
    if (duplicate < 0) return 0;
    DIR *stream = fdopendir(duplicate);
    if (!stream) { close(duplicate); return 0; }
    int safe = 1;
    errno = 0;
    for (struct dirent *entry = readdir(stream); entry; entry = readdir(stream)) {
        if (strcmp(entry->d_name, ".") == 0 || strcmp(entry->d_name, "..") == 0 ||
            strcmp(entry->d_name, GUARD_OWNER_LOCK) == 0) {
            errno = 0;
            continue;
        }
        safe = 0;
        break;
    }
    if (errno != 0) safe = 0;
    closedir(stream);
    return safe;
}

static int replacement_namespace_empty(int dir) {
    return empty_inventory_safe(dir);
}

static int terminal_outcome(const char *outcome) {
    static const char *const outcomes[] = {
        "CANARY_PASSED", "ROLLED_BACK_PM_REJECTED", "ROLLED_BACK_HEALTH_FAILED",
        "ROLLED_BACK_HEALTH_TIMEOUT", "ROLLED_BACK_REFUSAL_TIMEOUT",
        "ROLLED_BACK_OVERALL_TIMEOUT", "ROLLED_BACK_OPERATOR",
    };
    for (size_t index = 0; index < sizeof outcomes / sizeof outcomes[0]; index++)
        if (strcmp(outcome, outcomes[index]) == 0) return 1;
    return 0;
}

static int retirement_name_allowed(const char *name, int manifest_present) {
    if (strcmp(name, GUARD_OWNER_LOCK) == 0 || strcmp(name, GUARD_JOURNAL) == 0)
        return 1;
    if (!manifest_present) return 0;
    return strcmp(name, GUARD_MANIFEST) == 0 || strcmp(name, GUARD_A_APK) == 0 ||
        strcmp(name, GUARD_B_APK) == 0 || strcmp(name, GUARD_SETTINGS) == 0 ||
        strcmp(name, GUARD_BASELINE) == 0 || strcmp(name, GUARD_PREMIGRATE) == 0 ||
        strcmp(name, GUARD_B_PRIMARY) == 0;
}

static int retirement_namespace_exact(int dir, int manifest_present) {
    int duplicate = openat(dir, ".", O_RDONLY | O_DIRECTORY | O_NOFOLLOW | O_CLOEXEC);
    if (duplicate < 0) return 0;
    DIR *stream = fdopendir(duplicate);
    if (!stream) { close(duplicate); return 0; }
    int exact = 1;
    errno = 0;
    for (struct dirent *entry = readdir(stream); entry; entry = readdir(stream)) {
        if (strcmp(entry->d_name, ".") == 0 || strcmp(entry->d_name, "..") == 0) {
            errno = 0;
            continue;
        }
        if (!retirement_name_allowed(entry->d_name, manifest_present)) {
            exact = 0;
            break;
        }
        errno = 0;
    }
    if (errno != 0) exact = 0;
    closedir(stream);
    return exact;
}

int retirement_owner_lock_exact(int dir) {
    int named = openat(dir, GUARD_OWNER_LOCK, O_RDONLY | O_NOFOLLOW | O_CLOEXEC);
    struct stat held_st, named_st;
    int exact = guard_owner_fd >= 0 && named >= 0 &&
        fstat(guard_owner_fd, &held_st) == 0 && fstat(named, &named_st) == 0 &&
        S_ISREG(held_st.st_mode) && held_st.st_uid == geteuid() &&
        held_st.st_gid == getegid() && held_st.st_nlink == 1 &&
        (held_st.st_mode & 07777) == 0600 && held_st.st_dev == named_st.st_dev &&
        held_st.st_ino == named_st.st_ino;
    if (named >= 0) close(named);
    return exact;
}

static int retirement_regular_exact_at(int dir, const char *name,
                                       uint64_t bytes, const char *sha) {
    struct stat st;
    return fstatat(dir, name, &st, AT_SYMLINK_NOFOLLOW) == 0 &&
        S_ISREG(st.st_mode) && st.st_uid == geteuid() && st.st_nlink == 1 &&
        (st.st_mode & 07777) == 0400 && (uint64_t)st.st_size == bytes &&
        hash_regular_at(dir, name, bytes, sha) == 0;
}

static int retirement_file_exact_or_absent(int dir, const char *name,
                                           uint64_t bytes, const char *sha) {
    int present = known_file_present(dir, name);
    if (present < 0) return 0;
    if (bytes == 0 || strcmp(sha, "NONE") == 0)
        return present == 0 && bytes == 0 && strcmp(sha, "NONE") == 0;
    return present == 0 || retirement_regular_exact_at(dir, name, bytes, sha);
}

static int retirement_files_exact_or_absent(int dir, const guard_plan *plan,
                                            const guard_journal *journal) {
    int settings = known_file_present(dir, GUARD_SETTINGS);
    return retirement_namespace_exact(dir, 1) &&
        retirement_file_exact_or_absent(dir, GUARD_A_APK,
            plan->a.bytes, plan->a.sha) &&
        retirement_file_exact_or_absent(dir, GUARD_B_APK,
            plan->b.bytes, plan->b.sha) &&
        retirement_file_exact_or_absent(dir, GUARD_SETTINGS,
            plan->settings_authority_bytes, plan->settings_authority_sha) &&
        (settings == 0 || (settings == 1 && validate_settings_authority_at(dir, plan) == 0)) &&
        retirement_file_exact_or_absent(dir, GUARD_BASELINE,
            plan->baseline_bytes, plan->baseline_sha) &&
        retirement_file_exact_or_absent(dir, GUARD_PREMIGRATE,
            journal->premigrate_bytes, journal->premigrate_sha) &&
        retirement_file_exact_or_absent(dir, GUARD_B_PRIMARY,
            journal->b_primary_bytes, journal->b_primary_sha);
}

static int unlink_retirement_file(int dir, const char *name, uint64_t bytes,
                                  const char *sha, enum guard_test_fault fault) {
    int present = known_file_present(dir, name);
    if (present < 0 || (present == 1 &&
        (bytes == 0 || strcmp(sha, "NONE") == 0 ||
         !retirement_regular_exact_at(dir, name, bytes, sha))))
        return GUARD_PUBLISH_FAILED;
    if (present == 1 && (unlinkat(dir, name, 0) != 0 || fsync(dir) != 0))
        return GUARD_PUBLISH_INDETERMINATE;
    return TEST_FAULT(fault) ? GUARD_PUBLISH_INDETERMINATE
                             : GUARD_PUBLISH_COMMITTED;
}

static int retiring_journal_orphan_exact(const guard_journal *journal) {
    return journal->phase == GUARD_PHASE_RETIRING &&
        journal->generation > journal->manifest_generation &&
        lower_hex_64(journal->retirement_sha) && strcmp(journal->role, "A") == 0 &&
        lower_hex_64(journal->installed_sha) && journal->version_code != 0 &&
        journal->schema != 0 && journal->deadline_ms == 0 &&
        strcmp(journal->error, "NONE") == 0 && terminal_outcome(journal->outcome) &&
        journal->pm_settled && !journal->pm_spawned && journal->pm_pid == 0 &&
        journal->pm_start_ticks == 0;
}

/* Returns 0 when no retirement exists, 1 when EMPTY is durable, 2 at a simulated or
 * indeterminate cleanup cut, and -1 for an unproven RETIRING topology. */
static int reconcile_terminal_retirement_mode(int dir, int sync_empty) {
    guard_plan plan;
    guard_journal journal;
    int manifest = load_plan_at(dir, GUARD_MANIFEST, &plan);
    int journal_state = load_journal_at(dir, &journal);
    if (manifest < 0 || journal_state < 0) return -1;
    if (manifest == 0) {
        if (journal_state == 0) {
            int owner_exact = retirement_owner_lock_exact(dir);
            int inventory_empty = empty_inventory_safe(dir);
            if (!owner_exact || !inventory_empty) return 0;
            if (sync_empty || atomic_load(guard_empty_sync_slot())) {
                if (fsync(dir) != 0) return -1;
                if (TEST_FAULT(GUARD_TEST_FAULT_RETIRE_AFTER_JOURNAL)) return 2;
                atomic_store(guard_empty_sync_slot(), 0);
            }
            return 1;
        }
        if (!retiring_journal_orphan_exact(&journal) ||
            !retirement_owner_lock_exact(dir) ||
            !retirement_namespace_exact(dir, 0)) return -1;
        atomic_store(guard_empty_sync_slot(), 1);
        if (unlinkat(dir, GUARD_JOURNAL, 0) != 0) return -1;
        if (TEST_FAULT(GUARD_TEST_FAULT_RETIRE_JOURNAL_UNLINKED)) return 2;
        if (fsync(dir) != 0) return -1;
        if (TEST_FAULT(GUARD_TEST_FAULT_RETIRE_AFTER_JOURNAL)) return 2;
        atomic_store(guard_empty_sync_slot(), 0);
        return 1;
    }
    if (journal_state != 1 || journal.phase != GUARD_PHASE_RETIRING) return 0;
    if (!plan_boot_is_current(&plan) || !plan.captured || !plan.a.staged || !plan.b.staged ||
        !plans_compatible(&plan) || !journal_matches_plan(&plan, &journal) ||
        !retirement_owner_lock_exact(dir) ||
        !terminal_outcome(journal.outcome) || !retirement_files_exact_or_absent(
            dir, &plan, &journal)) return -1;

    static const char *const names[] = {
        GUARD_A_APK, GUARD_B_APK, GUARD_SETTINGS, GUARD_BASELINE,
        GUARD_PREMIGRATE, GUARD_B_PRIMARY,
    };
    const uint64_t bytes[] = {
        plan.a.bytes, plan.b.bytes, plan.settings_authority_bytes, plan.baseline_bytes,
        journal.premigrate_bytes, journal.b_primary_bytes,
    };
    const char *const hashes[] = {
        plan.a.sha, plan.b.sha, plan.settings_authority_sha, plan.baseline_sha,
        journal.premigrate_sha, journal.b_primary_sha,
    };
    const enum guard_test_fault faults[] = {
        GUARD_TEST_FAULT_RETIRE_AFTER_A, GUARD_TEST_FAULT_RETIRE_AFTER_B,
        GUARD_TEST_FAULT_RETIRE_AFTER_SETTINGS, GUARD_TEST_FAULT_RETIRE_AFTER_BASELINE,
        GUARD_TEST_FAULT_RETIRE_AFTER_PREMIGRATE,
        GUARD_TEST_FAULT_RETIRE_AFTER_B_PRIMARY,
    };
    for (size_t index = 0; index < sizeof names / sizeof names[0]; index++) {
        if (!retirement_files_exact_or_absent(dir, &plan, &journal)) return -1;
        int removed = unlink_retirement_file(
            dir, names[index], bytes[index], hashes[index], faults[index]);
        if (removed != GUARD_PUBLISH_COMMITTED)
            return removed == GUARD_PUBLISH_INDETERMINATE ? 2 : -1;
    }
    if (!retirement_files_exact_or_absent(dir, &plan, &journal) ||
        unlinkat(dir, GUARD_MANIFEST, 0) != 0 || fsync(dir) != 0)
        return -1;
    if (TEST_FAULT(GUARD_TEST_FAULT_RETIRE_AFTER_MANIFEST)) return 2;
    if (!retiring_journal_orphan_exact(&journal) ||
        !retirement_owner_lock_exact(dir) ||
        !retirement_namespace_exact(dir, 0))
        return -1;
    atomic_store(guard_empty_sync_slot(), 1);
    if (unlinkat(dir, GUARD_JOURNAL, 0) != 0) return -1;
    if (TEST_FAULT(GUARD_TEST_FAULT_RETIRE_JOURNAL_UNLINKED)) return 2;
    if (fsync(dir) != 0) return -1;
    if (TEST_FAULT(GUARD_TEST_FAULT_RETIRE_AFTER_JOURNAL)) return 2;
    atomic_store(guard_empty_sync_slot(), 0);
    return 1;
}

static int reconcile_terminal_retirement_at(int dir) {
    return reconcile_terminal_retirement_mode(dir, 1);
}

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

int acquire_owner_lock(int dir) {
    if (guard_owner_fd >= 0) return 0;
    guard_empty_sync_mark_pending();
    int fd = openat(dir, GUARD_OWNER_LOCK,
        O_RDWR | O_CREAT | O_NOFOLLOW | O_CLOEXEC, 0600);
    if (fd < 0) return -1;
    struct stat st;
    if (fstat(fd, &st) != 0 || !S_ISREG(st.st_mode) || st.st_uid != geteuid() ||
        st.st_nlink != 1 || flock(fd, LOCK_EX | LOCK_NB) != 0 ||
        ((st.st_mode & 07777) != 0600 && (fchmod(fd, 0600) != 0 || fsync(fd) != 0))) {
        close(fd);
        return -1;
    }
    guard_owner_fd = fd;
    return 0;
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

int guard_maintenance_init(void) {
    pthread_mutex_lock(&guard_lock);
    if (guard_empty_sync_ensure_shared() != 0) {
        pthread_mutex_unlock(&guard_lock);
        return -1;
    }
    int dir = open_guard_dir();
    if (dir < 0 || acquire_owner_lock(dir) != 0) {
        if (dir >= 0) close(dir);
        pthread_mutex_unlock(&guard_lock);
        return -1;
    }
    guard_plan plan;
    guard_journal journal;
    int retirement = reconcile_terminal_retirement_at(dir);
    int manifest = retirement == 0
        ? load_manifest_reconciled(dir, &plan, &journal, 1)
        : (retirement == 1 ? 0 : -1);
    int draft = manifest == 0 ? load_draft_reconciled(dir, &plan) : 0;
    guard_capture capture;
    int capture_state = manifest == 0 && draft == 1 ? load_capture_at(dir, &capture) : 0;
    int safe = retirement >= 0 && retirement != 2 && manifest >= 0 && draft >= 0 &&
        capture_state >= 0 && (capture_state != 1 || capture_matches_draft(&capture, &plan)) &&
        (manifest == 1 || draft == 1 ||
         (retirement_owner_lock_exact(dir) && empty_inventory_safe(dir)));
    guard_initialized = safe;
    close(dir);
    pthread_mutex_unlock(&guard_lock);
    return safe ? 0 : -1;
}

int guard_maintenance_replacement_safe(void) {
    if (guard_maintenance_init() != 0) return 1;
    pthread_mutex_lock(&guard_lock);
    int dir = open_guard_dir();
    int safe = dir >= 0 && replacement_namespace_empty(dir);
    if (dir >= 0) close(dir);
    pthread_mutex_unlock(&guard_lock);
    return safe ? 0 : 1;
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

void guard_maintenance_set_supervised(int supervised) {
    guard_supervised = supervised == 1;
    guard_supervisor_owner = 0;
    guard_supervisor_pid = guard_supervised ? getppid() : -1;
}

void guard_maintenance_set_worker_retirement(_Atomic int *retirement) {
    guard_worker_retirement = retirement;
}

void guard_maintenance_set_supervisor_owner(void) {
    pthread_mutex_lock(&guard_lock);
    int ready = guard_empty_sync_ensure_shared() == 0;
    pthread_mutex_unlock(&guard_lock);
    guard_supervised = 0;
    guard_supervisor_owner = ready;
    guard_supervisor_pid = ready ? getpid() : -1;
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

int guard_maintenance_supervised(void) {
    return guard_supervised && guard_supervisor_pid > 1 &&
        getppid() == guard_supervisor_pid && kill(guard_supervisor_pid, 0) == 0;
}

int guard_maintenance_supervisor_authoritative(void) {
    return guard_supervisor_owner && guard_supervisor_pid > 1 &&
        getpid() == guard_supervisor_pid;
}

#ifdef HAPANELD_TEST
void guard_test_set_fault(enum guard_test_fault fault) { test_fault = fault; }
void guard_test_set_supervised(int supervised) { guard_maintenance_set_supervised(supervised); }
void guard_test_set_now_ms(uint64_t now_ms) { test_now_ms = now_ms; }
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
    test_now_ms = 0;
    test_pm_process_state = 0;
    test_app_autonomous_profile = 0;
    guard_initialized = 0;
    guard_empty_sync_mark_pending();
    guard_supervised = 0;
    guard_supervisor_owner = 0;
    guard_supervisor_pid = -1;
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
