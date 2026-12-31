// Guard custody locks, directory sync durability, record serialization, journal persistence,
// reconciliation, evidence formatting, and supervision authority. Split out of guard_maintenance.c.
#define _GNU_SOURCE
#include "guard_maintenance_internal.h"
#include <sys/mman.h>

pthread_mutex_t guard_lock = PTHREAD_MUTEX_INITIALIZER;
int guard_initialized;
int guard_owner_fd = -1;
_Atomic int *guard_worker_retirement;
static int guard_supervised;
static int guard_supervisor_owner;
static pid_t guard_supervisor_pid = -1;
static _Atomic int guard_empty_sync_local = 1;
static _Atomic int *guard_empty_sync_shared;

#ifdef HAPANELD_TEST
enum guard_test_fault test_fault;
static uint64_t test_now_ms;
void guard_test_set_now_ms(uint64_t now_ms) { test_now_ms = now_ms; }
#endif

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

static int open_guard_dir_mode(int nonblock) {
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
    if (flock(dir, nonblock ? (LOCK_EX | LOCK_NB) : LOCK_EX) != 0) {
        int err = errno;
        close(dir);
        errno = err;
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

int open_guard_dir(void) { return open_guard_dir_mode(0); }

int open_guard_dir_try(void) { return open_guard_dir_mode(1); }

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

int plan_boot_is_current(const guard_plan *plan) {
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

int load_plan_at(int dir, const char *name, guard_plan *plan) {
    char record[GUARD_MAX_RECORD_BYTES];
    size_t length;
    int present = read_record_at(dir, name, record, &length);
    if (present <= 0) return present;
    return deserialize_plan(record, length, plan) == 0 ? 1 : -1;
}

int load_journal_at(int dir, guard_journal *journal) {
    char record[GUARD_MAX_RECORD_BYTES];
    size_t length;
    int present = read_record_at(dir, GUARD_JOURNAL, record, &length);
    if (present <= 0) return present;
    return deserialize_journal(record, length, journal) == 0 ? 1 : -1;
}

int load_capture_at(int dir, guard_capture *capture) {
    char record[GUARD_MAX_RECORD_BYTES];
    size_t length;
    int present = read_record_at(dir, GUARD_CAPTURE, record, &length);
    if (present <= 0) return present;
    return deserialize_capture(record, length, capture) == 0 ? 1 : -1;
}

int load_replacement_at(int dir, guard_replacement *replacement) {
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

int store_plan_at(int dir, const char *name, const char *temporary, const guard_plan *plan) {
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

int store_capture_at(int dir, const guard_capture *capture) {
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

int initialize_capture(const guard_plan *draft, guard_capture *capture) {
    memset(capture, 0, sizeof *capture);
    snprintf(capture->session, sizeof capture->session, "%s", draft->session);
    capture->draft_generation = draft->generation;
    capture->state = GUARD_CAPTURE_INTENT;
    return plan_record_sha(draft, capture->draft_sha);
}

int capture_matches_draft(const guard_capture *capture, const guard_plan *draft) {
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

int initialize_journal(const guard_plan *plan, guard_journal *journal) {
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

int journal_matches_plan(const guard_plan *plan, const guard_journal *journal) {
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

int namespace_has_only_known_names(int dir) {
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

int cleanup_committed_capture_at(int dir, int draft_present, int capture_present) {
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

int load_manifest_reconciled(int dir, guard_plan *plan, guard_journal *journal,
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

int plan_role(guard_plan *plan, const char *role, guard_artifact **artifact,
                     const char **name, const char **upload) {
    if (strcmp(role, "A") == 0) {
        *artifact = &plan->a; *name = GUARD_A_APK; *upload = GUARD_A_UPLOAD; return 0;
    }
    if (strcmp(role, "B") == 0) {
        *artifact = &plan->b; *name = GUARD_B_APK; *upload = GUARD_B_UPLOAD; return 0;
    }
    return -1;
}

int plans_compatible(const guard_plan *plan) {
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

int load_draft_reconciled(int dir, guard_plan *plan) {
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
    uint64_t now = loaded == 1 ? guard_monotonic_ms() : 0;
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

uint64_t guard_monotonic_ms(void) {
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

void journal_clear_role(guard_journal *journal) {
    snprintf(journal->role, sizeof journal->role, "NONE");
    snprintf(journal->installed_sha, sizeof journal->installed_sha, "NONE");
    journal->version_code = 0;
    journal->schema = 0;
}

void journal_clear_pm_process(guard_journal *journal) {
    journal->pm_spawned = 0;
    journal->pm_pid = 0;
    journal->pm_start_ticks = 0;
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

int format_guard_evidence(const guard_plan *plan, const guard_journal *journal,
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

int guard_evidence_sha(const guard_plan *plan, const guard_journal *journal,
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

int reconcile_orphaned_cancel_at(int dir) {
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

int finish_cancel_locked(int dir, const guard_plan *plan,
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

int replacement_namespace_empty(int dir) {
    return empty_inventory_safe(dir);
}

int terminal_outcome(const char *outcome) {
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

int retirement_namespace_exact(int dir, int manifest_present) {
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

int retirement_regular_exact_at(int dir, const char *name,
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
int reconcile_terminal_retirement_mode(int dir, int sync_empty) {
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

int reconcile_terminal_retirement_at(int dir) {
    return reconcile_terminal_retirement_mode(dir, 1);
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

/* A Guard session from a prior boot can never resume across boot_id changes. Reclaim its
 * resumeless APK copies, uploads and staging temps while preserving baseline.db, premigrate.db,
 * b-primary.db, settings.v2, and the plan/journal records so Guard stays in fail-closed hold. */
static void reclaim_prior_boot_artifacts_at(int dir) {
    if (!namespace_has_only_known_names(dir)) return;
    char boot[65];
    if (current_boot_nonce(boot) != 0) return;
    guard_plan plan;
    int raw_manifest = load_plan_at(dir, GUARD_MANIFEST, &plan);
    int prior_boot = raw_manifest == 1 && strcmp(plan.boot, boot) != 0;
    if (!prior_boot && raw_manifest == 0) {
        int raw_draft = load_plan_at(dir, GUARD_DRAFT, &plan);
        prior_boot = raw_draft == 1 && strcmp(plan.boot, boot) != 0;
    }
    if (!prior_boot) return;
    static const char *const resumeless[] = {
        GUARD_A_APK, GUARD_B_APK, GUARD_A_UPLOAD, GUARD_B_UPLOAD,
        GUARD_SETTINGS_UPLOAD, GUARD_HEALTH_COPY, GUARD_HEALTH_COPY_TMP,
        GUARD_DRAFT_TMP, GUARD_MANIFEST_TMP, GUARD_JOURNAL_TMP,
        GUARD_CAPTURE_TMP, GUARD_BASELINE_TMP, GUARD_PREMIGRATE_TMP,
        GUARD_B_PRIMARY_TMP,
    };
    int removed = 0;
    for (size_t i = 0; i < sizeof resumeless / sizeof resumeless[0]; i++) {
        struct stat st;
        if (fstatat(dir, resumeless[i], &st, AT_SYMLINK_NOFOLLOW) == 0 &&
            S_ISREG(st.st_mode) && st.st_uid == geteuid() && st.st_nlink == 1 &&
            unlinkat(dir, resumeless[i], 0) == 0) {
            removed = 1;
        }
    }
    if (removed) (void)fsync(dir);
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
    if (!safe) reclaim_prior_boot_artifacts_at(dir);
    guard_initialized = safe;
    close(dir);
    pthread_mutex_unlock(&guard_lock);
    return safe ? 0 : 1;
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

int guard_maintenance_supervised(void) {
    return guard_supervised && guard_supervisor_pid > 1 &&
        getppid() == guard_supervisor_pid && kill(guard_supervisor_pid, 0) == 0;
}

int guard_maintenance_supervisor_authoritative(void) {
    return guard_supervisor_owner && guard_supervisor_pid > 1 &&
        getpid() == guard_supervisor_pid;
}
