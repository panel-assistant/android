#define _GNU_SOURCE
#include "guard_maintenance_internal.h"
#include "adb_recovery.h"
#include <poll.h>

/* The socket worker owns one unsubmitted permit. The supervisor never inherits it. */
static char replacement_ticket_nonce[65];
static char replacement_ticket[65];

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

static uint64_t stream_wall_ms(void) {
    struct timespec ts;
    if (clock_gettime(CLOCK_MONOTONIC, &ts) != 0 || ts.tv_sec < 0) return 0;
    return (uint64_t)ts.tv_sec * 1000ULL + (uint64_t)ts.tv_nsec / 1000000ULL;
}

static ssize_t read_stream_bounded(int fd, void *buf, size_t wanted, uint64_t deadline_ms) {
    for (;;) {
        uint64_t now = stream_wall_ms();
        if (!now || now >= deadline_ms) return -1;
        uint64_t rem = deadline_ms - now;
        struct pollfd pfd = { .fd = fd, .events = POLLIN };
        int ready = poll(&pfd, 1, rem > (uint64_t)INT_MAX ? INT_MAX : (int)rem);
        if (ready < 0 && errno == EINTR) continue;
        if (ready <= 0) return -1;
        ssize_t count = read(fd, buf, wanted);
        if (count < 0 && (errno == EINTR || errno == EAGAIN || errno == EWOULDBLOCK)) continue;
        return count;
    }
}

/* Releases *dir_fd (and therefore the custody directory flock) across the socket read loop so
 * the supervisor lifecycle loop never blocks on a slow upload, then re-acquires *dir_fd and
 * re-verifies the draft and staged upload inode before atomic rename. */
static int stream_into_artifact(
    conn_ctx *ctx, int *dir_fd, const char *upload, const char *final,
    uint64_t bytes, const char *expected_sha,
    const char *session, uint64_t generation, guard_plan *plan
) {
    int dir = *dir_fd;
    guard_empty_sync_mark_pending();
    if (check_space(bytes) != 0 || remove_fixed_nondir(dir, upload) != 0) return -1;
    int output = openat(dir, upload, O_WRONLY | O_CREAT | O_EXCL | O_NOFOLLOW | O_CLOEXEC, 0600);
    if (output < 0) return -1;
    struct stat upload_st;
    if (fstat(output, &upload_st) != 0 || !S_ISREG(upload_st.st_mode) ||
        upload_st.st_uid != geteuid() || upload_st.st_nlink != 1) {
        close(output); (void)unlinkat(dir, upload, 0); return -1;
    }
    uint64_t started = stream_wall_ms();
    if (!started) { close(output); (void)unlinkat(dir, upload, 0); return -1; }
    uint64_t deadline_ms = started + GUARD_STREAM_TIMEOUT_MS;

    close(dir);
    *dir_fd = -1;

    int copied = 1;
    if (reply(ctx->fd, "READY\n") != 0) copied = 0;
    hapaneld_sha256 hash;
    hapaneld_sha256_init(&hash);
    uint64_t remaining = bytes;
    unsigned char buffer[65536];
    while (copied && remaining > 0) {
        size_t wanted = remaining < sizeof buffer ? (size_t)remaining : sizeof buffer;
        ssize_t count = read_stream_bounded(ctx->fd, buffer, wanted, deadline_ms);
        if (count <= 0) { copied = 0; break; }
        remaining -= (uint64_t)count;
        if (write_complete(output, buffer, (size_t)count) != 0) {
            drain_stream_bounded(ctx->fd, remaining, HAPANELD_STREAM_DRAIN_TIMEOUT_MS);
            copied = 0;
            break;
        }
        hapaneld_sha256_update(&hash, buffer, (size_t)count);
    }
    unsigned char extra;
    if (copied) copied = read_stream_bounded(ctx->fd, &extra, 1, deadline_ms) == 0;
    unsigned char digest[32];
    char actual_sha[65];
    hapaneld_sha256_final(&hash, digest);
    hapaneld_sha256_hex(digest, actual_sha);
    int durable = copied && strcmp(actual_sha, expected_sha) == 0 && fchmod(output, 0400) == 0 &&
        !TEST_FAULT(GUARD_TEST_FAULT_ARTIFACT_FILE_SYNC) && fsync(output) == 0;
    if (close(output) != 0) durable = 0;

    dir = open_guard_dir();
    *dir_fd = dir;
    if (dir < 0) return -1;
    struct stat after_st;
    int upload_exact = fstatat(dir, upload, &after_st, AT_SYMLINK_NOFOLLOW) == 0 &&
        S_ISREG(after_st.st_mode) && after_st.st_uid == geteuid() && after_st.st_nlink == 1 &&
        after_st.st_dev == upload_st.st_dev && after_st.st_ino == upload_st.st_ino;
    if (!durable || !upload_exact) {
        if (upload_exact) (void)unlinkat(dir, upload, 0);
        return -1;
    }
    if (load_draft_reconciled(dir, plan) != 1 ||
        strcmp(plan->session, session) != 0 || plan->generation != generation) {
        (void)unlinkat(dir, upload, 0);
        return -1;
    }
    if (TEST_FAULT(GUARD_TEST_FAULT_ARTIFACT_RENAME) || renameat(dir, upload, dir, final) != 0)
        return -1;
    if (TEST_FAULT(GUARD_TEST_FAULT_ARTIFACT_DIR_SYNC) || fsync(dir) != 0)
        return GUARD_PUBLISH_INDETERMINATE;
    return hash_regular_at(dir, final, bytes, expected_sha);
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
    int streamed = stream_into_artifact(ctx, &dir, upload, name, bytes, tokens[4],
                                        tokens[0], generation, &plan);
    const char *publish_detail = "artifact";
    if (streamed == 0 && settings && validate_settings_authority_at(dir, &plan) != 0) {
        streamed = -1;
        (void)remove_fixed_nondir(dir, GUARD_SETTINGS);
        (void)fsync(dir);
    }
    if (streamed == 0) {
        if (settings) {
            plan.settings_authority_staged = 1;
        } else if (plan_role(&plan, tokens[2], &artifact, &name, &upload) == 0) {
            artifact->staged = 1;
        } else {
            streamed = -1;
        }
        if (streamed == 0) {
            plan.generation++;
            streamed = store_plan_at(dir, GUARD_DRAFT, GUARD_DRAFT_TMP, &plan);
            publish_detail = "draft";
        }
    }
    if (dir >= 0) close(dir);
    pthread_mutex_unlock(&guard_lock);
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

#ifdef HAPANELD_TEST
void guard_test_set_fault(enum guard_test_fault fault) { test_fault = fault; }
void guard_test_set_supervised(int supervised) { guard_maintenance_set_supervised(supervised); }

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
    guard_test_set_pm_process_state(0);
    guard_test_set_app_autonomous_profile(0);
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
