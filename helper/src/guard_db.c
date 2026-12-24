// Guard database backup, semantic verification, premigrate custody, and rollback recovery.
// Split out of guard_maintenance.c.
#define _GNU_SOURCE
#include "guard_maintenance_internal.h"

static int snapshot_regular_at(int dir, const char *name, int required,
                               guard_file_snapshot *snapshot);
static int snapshot_unchanged(const guard_file_snapshot *before,
                              const guard_file_snapshot *after);
static int db_dir_matches_plan(int db_dir, const guard_plan *plan);

static int open_dir_chain(const char *absolute) {
    if (!absolute || absolute[0] != '/') return -1;
    int dir = open("/", O_RDONLY | O_DIRECTORY | O_NOFOLLOW | O_CLOEXEC);
    if (dir < 0) return -1;
    char path[512];
    if (strlen(absolute) >= sizeof path) { close(dir); return -1; }
    snprintf(path, sizeof path, "%s", absolute + 1);
    char *save = NULL;
    for (char *part = strtok_r(path, "/", &save); part; part = strtok_r(NULL, "/", &save)) {
        if (!*part || strcmp(part, ".") == 0 || strcmp(part, "..") == 0) { close(dir); return -1; }
        int next = openat(dir, part, O_RDONLY | O_DIRECTORY | O_NOFOLLOW | O_CLOEXEC);
        close(dir);
        if (next < 0) return -1;
        dir = next;
    }
    return dir;
}

// The database directory of the app package.  The test root mirrors the same shape.
static int guard_app_db_dir_path(const char *package, char *output, size_t capacity) {
    if (!package || !helper_known_package(package)) return -1;
    int length = snprintf(output, capacity, GUARD_APP_USER_ROOT "/%s/databases", package);
    return length > 0 && (size_t)length < capacity ? 0 : -1;
}

static int open_app_db_dir(const guard_plan *plan) {
    char path[GUARD_APP_PATH_BYTES];
    if (guard_app_db_dir_path(plan->package, path, sizeof path) != 0) return -1;
    return open_dir_chain(path);
}

static int sqlite_schema_fd(int fd, uint32_t *schema) {
    unsigned char header[64];
    if (lseek(fd, 0, SEEK_SET) < 0) return -1;
    size_t used = 0;
    while (used < sizeof header) {
        ssize_t count = read(fd, header + used, sizeof header - used);
        if (count < 0 && errno == EINTR) continue;
        if (count <= 0) return -1;
        used += (size_t)count;
    }
    static const unsigned char magic[16] = "SQLite format 3";
    if (memcmp(header, magic, 15) != 0 || header[15] != 0) return -1;
    *schema = ((uint32_t)header[60] << 24) | ((uint32_t)header[61] << 16) |
        ((uint32_t)header[62] << 8) | (uint32_t)header[63];
    return lseek(fd, 0, SEEK_SET) >= 0 ? 0 : -1;
}

static int fixed_db_sidecars_absent(int db_dir) {
    static const char *const names[] = {
        GUARD_DB_NAME "-wal", GUARD_DB_NAME "-shm", GUARD_DB_NAME "-journal",
        GUARD_DB_NAME ".restore.tmp",
    };
    for (size_t i = 0; i < sizeof names / sizeof names[0]; i++) {
        struct stat st;
        if (fstatat(db_dir, names[i], &st, AT_SYMLINK_NOFOLLOW) == 0 || errno != ENOENT) return 0;
    }
    return 1;
}

static int checkpointed_db_sidecars_safe(int db_dir, const guard_plan *plan) {
    guard_file_snapshot wal, shm;
    return known_file_present(db_dir, GUARD_DB_NAME "-journal") == 0 &&
        known_file_present(db_dir, GUARD_DB_NAME ".restore.tmp") == 0 &&
        snapshot_regular_at(db_dir, GUARD_DB_NAME "-wal", 0, &wal) == 0 &&
        snapshot_regular_at(db_dir, GUARD_DB_NAME "-shm", 0, &shm) == 0 &&
        (!wal.present || (wal.stat.st_size == 0 &&
          (uint64_t)wal.stat.st_uid == plan->db_uid &&
          (uint64_t)wal.stat.st_gid == plan->db_gid)) &&
        (!shm.present || ((uint64_t)shm.stat.st_uid == plan->db_uid &&
          (uint64_t)shm.stat.st_gid == plan->db_gid));
}

static int canonicalize_capture_sidecars(int db_dir, uid_t uid, gid_t gid) {
    if (known_file_present(db_dir, GUARD_DB_NAME "-journal") != 0 ||
        known_file_present(db_dir, GUARD_DB_NAME ".restore.tmp") != 0)
        return -1;
    static const char *const names[] = { GUARD_DB_NAME "-wal", GUARD_DB_NAME "-shm" };
    for (size_t i = 0; i < sizeof names / sizeof names[0]; i++) {
        struct stat named;
        if (fstatat(db_dir, names[i], &named, AT_SYMLINK_NOFOLLOW) != 0) {
            if (errno == ENOENT) continue;
            return -1;
        }
        if (!S_ISREG(named.st_mode) || named.st_nlink != 1 || named.st_uid != uid ||
            named.st_gid != gid || (i == 0 && named.st_size != 0) ||
            (i == 1 && (named.st_size < 0 || named.st_size > 1024 * 1024)))
            return -1;
        int fd = openat(db_dir, names[i], O_RDONLY | O_NOFOLLOW | O_CLOEXEC);
        struct stat opened;
        int exact = fd >= 0 && fstat(fd, &opened) == 0 &&
            snapshot_unchanged(&(guard_file_snapshot){ .present = 1, .stat = named },
                               &(guard_file_snapshot){ .present = 1, .stat = opened });
        if (fd >= 0) close(fd);
        if (!exact || unlinkat(db_dir, names[i], 0) != 0) return -1;
    }
    if (fsync(db_dir) != 0) return -1;
    return fixed_db_sidecars_absent(db_dir) ? 0 : -1;
}

static int copy_baseline(int custody, int source, const guard_plan *plan) {
    int existing = known_file_present(custody, GUARD_BASELINE);
    if (existing < 0) return -1;
    if (existing == 1)
        return hash_regular_at(custody, GUARD_BASELINE, plan->baseline_bytes, plan->baseline_sha);
    guard_empty_sync_mark_pending();
    if (remove_fixed_nondir(custody, GUARD_BASELINE_TMP) != 0) return -1;
    int output = openat(custody, GUARD_BASELINE_TMP,
        O_WRONLY | O_CREAT | O_EXCL | O_NOFOLLOW | O_CLOEXEC, 0400);
    if (output < 0 || lseek(source, 0, SEEK_SET) < 0) {
        if (output >= 0) close(output);
        return -1;
    }
    hapaneld_sha256 hash;
    hapaneld_sha256_init(&hash);
    uint64_t remaining = plan->baseline_bytes;
    unsigned char buffer[65536];
    int copied = 1;
    while (remaining > 0) {
        size_t wanted = remaining < sizeof buffer ? (size_t)remaining : sizeof buffer;
        ssize_t count = read(source, buffer, wanted);
        if (count < 0 && errno == EINTR) continue;
        if (count <= 0 || write_complete(output, buffer, (size_t)count) != 0) { copied = 0; break; }
        hapaneld_sha256_update(&hash, buffer, (size_t)count);
        remaining -= (uint64_t)count;
    }
    unsigned char extra;
    ssize_t extra_count = -1;
    if (copied) do extra_count = read(source, &extra, 1); while (extra_count < 0 && errno == EINTR);
    unsigned char digest[32];
    char actual[65];
    hapaneld_sha256_final(&hash, digest);
    hapaneld_sha256_hex(digest, actual);
    int durable = copied && extra_count == 0 && strcmp(actual, plan->baseline_sha) == 0 &&
        fchmod(output, 0400) == 0 && !TEST_FAULT(GUARD_TEST_FAULT_BASELINE_COPY) &&
        fsync(output) == 0;
    if (close(output) != 0) durable = 0;
    if (!durable) { (void)unlinkat(custody, GUARD_BASELINE_TMP, 0); return -1; }
    if (TEST_FAULT(GUARD_TEST_FAULT_BASELINE_RENAME) ||
        renameat(custody, GUARD_BASELINE_TMP, custody, GUARD_BASELINE) != 0) return -1;
    if (TEST_FAULT(GUARD_TEST_FAULT_BASELINE_DIR_SYNC) || fsync(custody) != 0)
        return GUARD_PUBLISH_INDETERMINATE;
    return hash_regular_at(custody, GUARD_BASELINE, plan->baseline_bytes, plan->baseline_sha);
}

static int copy_exact_to_custody(int custody, int source, const char *temporary,
                                 const char *final, uint64_t bytes, const char *sha) {
    int recovery_custody = strcmp(final, GUARD_PREMIGRATE) == 0 ||
        strcmp(final, GUARD_B_PRIMARY) == 0;
    int existing = known_file_present(custody, final);
    if (existing < 0) return -1;
    if (existing == 1) return hash_regular_at(custody, final, bytes, sha);
    guard_empty_sync_mark_pending();
    if (check_space(bytes) != 0 || remove_fixed_nondir(custody, temporary) != 0 ||
        lseek(source, 0, SEEK_SET) < 0) return -1;
    int output = openat(custody, temporary,
        O_WRONLY | O_CREAT | O_EXCL | O_NOFOLLOW | O_CLOEXEC, 0400);
    if (output < 0) return -1;
    hapaneld_sha256 hash;
    hapaneld_sha256_init(&hash);
    uint64_t remaining = bytes;
    unsigned char buffer[65536];
    int copied = 1;
    while (remaining > 0) {
        size_t wanted = remaining < sizeof buffer ? (size_t)remaining : sizeof buffer;
        ssize_t count = read(source, buffer, wanted);
        if (count < 0 && errno == EINTR) continue;
        if (count <= 0 || write_complete(output, buffer, (size_t)count) != 0) {
            copied = 0;
            break;
        }
        hapaneld_sha256_update(&hash, buffer, (size_t)count);
        remaining -= (uint64_t)count;
    }
    unsigned char extra;
    ssize_t extra_count = -1;
    if (copied) do extra_count = read(source, &extra, 1); while (extra_count < 0 && errno == EINTR);
    unsigned char digest[32];
    char actual[65];
    hapaneld_sha256_final(&hash, digest);
    hapaneld_sha256_hex(digest, actual);
    int durable = copied && extra_count == 0 && strcmp(actual, sha) == 0 &&
        fchmod(output, 0400) == 0 &&
        (!recovery_custody || !TEST_FAULT(GUARD_TEST_FAULT_PREMIGRATE_FILE_SYNC)) &&
        fsync(output) == 0;
    if (close(output) != 0) durable = 0;
    if (!durable) {
        (void)unlinkat(custody, temporary, 0);
        return -1;
    }
    if ((recovery_custody && TEST_FAULT(GUARD_TEST_FAULT_PREMIGRATE_RENAME)) ||
        renameat(custody, temporary, custody, final) != 0) return -1;
    if ((recovery_custody && TEST_FAULT(GUARD_TEST_FAULT_PREMIGRATE_DIR_SYNC)) ||
        fsync(custody) != 0) return GUARD_PUBLISH_INDETERMINATE;
    return hash_regular_at(custody, final, bytes, sha);
}

static int snapshot_regular_at(int dir, const char *name, int required,
                               guard_file_snapshot *snapshot) {
    memset(snapshot, 0, sizeof *snapshot);
    if (fstatat(dir, name, &snapshot->stat, AT_SYMLINK_NOFOLLOW) != 0)
        return !required && errno == ENOENT ? 0 : -1;
    if (!S_ISREG(snapshot->stat.st_mode) || snapshot->stat.st_nlink != 1) return -1;
    snapshot->present = 1;
    return 0;
}

static int snapshot_unchanged(const guard_file_snapshot *before,
                              const guard_file_snapshot *after) {
    if (before->present != after->present) return 0;
    if (!before->present) return 1;
    return before->stat.st_dev == after->stat.st_dev &&
        before->stat.st_ino == after->stat.st_ino &&
        before->stat.st_uid == after->stat.st_uid &&
        before->stat.st_gid == after->stat.st_gid &&
        before->stat.st_mode == after->stat.st_mode &&
        before->stat.st_nlink == after->stat.st_nlink &&
        before->stat.st_size == after->stat.st_size &&
        before->stat.st_mtim.tv_sec == after->stat.st_mtim.tv_sec &&
        before->stat.st_mtim.tv_nsec == after->stat.st_mtim.tv_nsec;
}

static int hex_nibble(unsigned char value) {
    if (value >= '0' && value <= '9') return value - '0';
    if (value >= 'a' && value <= 'f') return value - 'a' + 10;
    if (value >= 'A' && value <= 'F') return value - 'A' + 10;
    return -1;
}

static int lower_hex_even(const char *value, int allow_empty) {
    size_t length = value ? strlen(value) : 0;
    if ((!allow_empty && length == 0) || (length & 1U) != 0) return 0;
    for (size_t i = 0; i < length; i++)
        if (!((value[i] >= '0' && value[i] <= '9') ||
              (value[i] >= 'a' && value[i] <= 'f'))) return 0;
    return 1;
}

static int valid_utf8_hex(const char *hex, int reject_control) {
    size_t length = strlen(hex);
    unsigned char bytes[4];
    size_t offset = 0;
    while (offset < length) {
        int high = hex_nibble((unsigned char)hex[offset]);
        int low = hex_nibble((unsigned char)hex[offset + 1]);
        if (high < 0 || low < 0) return 0;
        bytes[0] = (unsigned char)((high << 4) | low);
        size_t count = bytes[0] < 0x80 ? 1 :
            ((bytes[0] & 0xe0) == 0xc0 ? 2 :
             ((bytes[0] & 0xf0) == 0xe0 ? 3 :
              ((bytes[0] & 0xf8) == 0xf0 ? 4 : 0)));
        if (count == 0 || offset + count * 2 > length ||
            (reject_control && (bytes[0] < 0x20 || bytes[0] == 0x7f))) return 0;
        for (size_t i = 1; i < count; i++) {
            high = hex_nibble((unsigned char)hex[offset + i * 2]);
            low = hex_nibble((unsigned char)hex[offset + i * 2 + 1]);
            if (high < 0 || low < 0) return 0;
            bytes[i] = (unsigned char)((high << 4) | low);
            if ((bytes[i] & 0xc0) != 0x80) return 0;
        }
        uint32_t codepoint = count == 1 ? bytes[0] :
            (count == 2 ? ((uint32_t)(bytes[0] & 0x1f) << 6) | (bytes[1] & 0x3f) :
             (count == 3 ? ((uint32_t)(bytes[0] & 0x0f) << 12) |
                 ((uint32_t)(bytes[1] & 0x3f) << 6) | (bytes[2] & 0x3f) :
                 ((uint32_t)(bytes[0] & 0x07) << 18) |
                 ((uint32_t)(bytes[1] & 0x3f) << 12) |
                 ((uint32_t)(bytes[2] & 0x3f) << 6) | (bytes[3] & 0x3f)));
        if ((count == 2 && codepoint < 0x80) || (count == 3 && codepoint < 0x800) ||
            (count == 4 && codepoint < 0x10000) || codepoint > 0x10ffff ||
            (codepoint >= 0xd800 && codepoint <= 0xdfff)) return 0;
        offset += count * 2;
    }
    return 1;
}

int validate_settings_authority_at(int dir, const guard_plan *plan) {
    if (plan->settings_authority_version != 2 ||
        hash_regular_at(dir, GUARD_SETTINGS, plan->settings_authority_bytes,
                        plan->settings_authority_sha) != 0)
        return -1;
    int fd = openat(dir, GUARD_SETTINGS, O_RDONLY | O_NOFOLLOW | O_CLOEXEC);
    char *record = malloc((size_t)plan->settings_authority_bytes + 1);
    if (fd < 0 || !record) {
        if (fd >= 0) close(fd);
        free(record);
        return -1;
    }
    size_t used = 0;
    while (used < (size_t)plan->settings_authority_bytes) {
        ssize_t count = read(fd, record + used,
            (size_t)plan->settings_authority_bytes - used);
        if (count < 0 && errno == EINTR) continue;
        if (count <= 0) break;
        used += (size_t)count;
    }
    close(fd);
    record[used] = '\0';
    int valid = used == (size_t)plan->settings_authority_bytes &&
        used >= 4 && memcmp(record, "S2\n", 3) == 0 && record[used - 1] == '\n';
    char previous[1025] = {0};
    unsigned records = 0;
    char *cursor = valid ? record + 3 : NULL;
    while (valid && cursor && *cursor) {
        char *end = strchr(cursor, '\n');
        if (!end) { valid = 0; break; }
        *end = '\0';
        char *fields[3] = { cursor, NULL, NULL };
        fields[1] = strchr(fields[0], '|');
        if (fields[1]) *fields[1]++ = '\0';
        fields[2] = fields[1] ? strchr(fields[1], '|') : NULL;
        if (fields[2]) *fields[2]++ = '\0';
        static const char *const type_hex[] = {
            "626f6f6c65616e", "696e74", "6c6f6e67", "666c6f6174", "737472696e67",
        };
        int known_type = 0;
        if (fields[2] && !strchr(fields[2], '|'))
            for (size_t i = 0; i < sizeof type_hex / sizeof type_hex[0]; i++)
                if (strcmp(fields[1], type_hex[i]) == 0) known_type = 1;
        valid = fields[1] && fields[2] && lower_hex_even(fields[0], 0) &&
            strlen(fields[0]) < sizeof previous && lower_hex_even(fields[1], 0) &&
            lower_hex_even(fields[2], 1) && valid_utf8_hex(fields[0], 1) &&
            valid_utf8_hex(fields[2], 0) && known_type &&
            (records == 0 || strcmp(previous, fields[0]) < 0) && records < 1024;
        if (valid) {
            snprintf(previous, sizeof previous, "%s", fields[0]);
            records++;
        }
        cursor = end + 1;
    }
    free(record);
    return valid && records > 0 ? 0 : -1;
}

static int sha_frame_hex(hapaneld_sha256 *hash, const char *hex, int nullable) {
    if (nullable && strcmp(hex, "N") == 0) {
        const unsigned char absent = 0;
        hapaneld_sha256_update(hash, &absent, 1);
        return 0;
    }
    if (nullable) {
        if (*hex != 'V') return -1;
        hex++;
    }
    size_t length = strlen(hex);
    if ((length & 1U) != 0) return -1;
    const unsigned char present = 1;
    unsigned char framed_length[8];
    uint64_t bytes = (uint64_t)(length / 2);
    for (int shift = 56, index = 0; shift >= 0; shift -= 8, index++)
        framed_length[index] = (unsigned char)((bytes >> shift) & 0xffU);
    hapaneld_sha256_update(hash, &present, 1);
    hapaneld_sha256_update(hash, framed_length, sizeof framed_length);
    unsigned char decoded[1024];
    size_t used = 0;
    for (size_t offset = 0; offset < length; offset += 2) {
        int high = hex_nibble((unsigned char)hex[offset]);
        int low = hex_nibble((unsigned char)hex[offset + 1]);
        if (high < 0 || low < 0) return -1;
        decoded[used++] = (unsigned char)((high << 4) | low);
        if (used == sizeof decoded) {
            hapaneld_sha256_update(hash, decoded, used);
            used = 0;
        }
    }
    if (used) hapaneld_sha256_update(hash, decoded, used);
    return 0;
}

static void sha_frame_ascii(hapaneld_sha256 *hash, const char *value) {
    const unsigned char present = 1;
    unsigned char framed_length[8];
    uint64_t bytes = (uint64_t)strlen(value);
    for (int shift = 56, index = 0; shift >= 0; shift -= 8, index++)
        framed_length[index] = (unsigned char)((bytes >> shift) & 0xffU);
    hapaneld_sha256_update(hash, &present, 1);
    hapaneld_sha256_update(hash, framed_length, sizeof framed_length);
    hapaneld_sha256_update(hash, value, (size_t)bytes);
}

static int canonical_signed_decimal(const char *value) {
    if (!value || !*value) return 0;
    const char *digits = value;
    if (*digits == '-') {
        digits++;
        if (!*digits || strcmp(digits, "0") == 0) return 0;
    }
    if (digits[0] == '0' && digits[1] != '\0') return 0;
    for (const char *p = digits; *p; p++) if (*p < '0' || *p > '9') return 0;
    return 1;
}

static int split_row_fields(char *line, char *fields[5]) {
    fields[0] = line;
    for (int index = 1; index < 5; index++) {
        char *separator = strchr(fields[index - 1], '|');
        if (!separator) return -1;
        *separator = '\0';
        fields[index] = separator + 1;
    }
    return strchr(fields[4], '|') ? -1 : 0;
}

static int hex_is_config(const char *hex) {
    static const char config_hex[] = "636f6e666967";
    if (strlen(hex) != sizeof config_hex - 1) return 0;
    for (size_t i = 0; i < sizeof config_hex - 1; i++)
        if ((unsigned char)(hex[i] | 0x20) != (unsigned char)config_hex[i]) return 0;
    return 1;
}

typedef struct {
    char *key;
    char *type;
    char *value;
    int known;
} guard_config_row;

static int hex_case_compare(const char *left, const char *right) {
    while (*left && *right) {
        unsigned char a = (unsigned char)*left++;
        unsigned char b = (unsigned char)*right++;
        if (a >= 'A' && a <= 'F') a = (unsigned char)(a + ('a' - 'A'));
        if (b >= 'A' && b <= 'F') b = (unsigned char)(b + ('a' - 'A'));
        if (a != b) return a < b ? -1 : 1;
    }
    return *left ? 1 : (*right ? -1 : 0);
}

static int settings_v2_digest(int dir, guard_config_row *config, size_t config_count,
                              char output[65]) {
    int fd = openat(dir, GUARD_SETTINGS, O_RDONLY | O_NOFOLLOW | O_CLOEXEC);
    struct stat st;
    if (fd < 0 || fstat(fd, &st) != 0 || st.st_size <= 0 ||
        st.st_size > (off_t)GUARD_MAX_SETTINGS_BYTES) {
        if (fd >= 0) close(fd);
        return -1;
    }
    char *authority = malloc((size_t)st.st_size + 1);
    if (!authority) { close(fd); return -1; }
    size_t used = 0;
    while (used < (size_t)st.st_size) {
        ssize_t count = read(fd, authority + used, (size_t)st.st_size - used);
        if (count < 0 && errno == EINTR) continue;
        if (count <= 0) break;
        used += (size_t)count;
    }
    close(fd);
    authority[used] = '\0';
    if (used != (size_t)st.st_size || used < 4 || memcmp(authority, "S2\n", 3) != 0) {
        free(authority);
        return -1;
    }
    hapaneld_sha256 settings;
    hapaneld_sha256_init(&settings);
    sha_frame_ascii(&settings, "guard-db/settings/v2");
    char *cursor = authority + 3;
    int valid = 1;
    while (valid && *cursor) {
        char *end = strchr(cursor, '\n');
        if (!end) { valid = 0; break; }
        *end = '\0';
        char *key = cursor;
        char *type = strchr(key, '|');
        if (type) *type++ = '\0';
        char *value = type ? strchr(type, '|') : NULL;
        if (value) *value++ = '\0';
        if (!type || !value || strchr(value, '|')) { valid = 0; break; }
        guard_config_row *present = NULL;
        for (size_t i = 0; i < config_count; i++) {
            if (hex_case_compare(config[i].key, key) == 0) {
                present = &config[i];
                present->known = 1;
                break;
            }
        }
        sha_frame_ascii(&settings, "config-effective-v2");
        valid = sha_frame_hex(&settings, key, 0) == 0 &&
            sha_frame_hex(&settings, present ? present->type : type, 0) == 0;
        if (valid) {
            if (present && strcmp(present->value, "N") != 0)
                valid = sha_frame_hex(&settings, present->value, 1) == 0;
            else
                valid = sha_frame_hex(&settings, value, 0) == 0;
        }
        cursor = end + 1;
    }
    for (size_t i = 0; valid && i < config_count; i++) {
        if (config[i].known) continue;
        sha_frame_ascii(&settings, "config-extra-v2");
        valid = sha_frame_hex(&settings, config[i].key, 0) == 0 &&
            sha_frame_hex(&settings, config[i].type, 0) == 0 &&
            sha_frame_hex(&settings, config[i].value, 1) == 0;
    }
    unsigned char digest[32];
    if (valid) {
        hapaneld_sha256_final(&settings, digest);
        hapaneld_sha256_hex(digest, output);
    }
    free(authority);
    return valid ? 0 : -1;
}

static int parse_sqlite_semantic_output(int dir, char *output, uint32_t expected_schema,
                                        int expected_probe, const guard_plan *plan) {
    char *save = NULL;
    char *schema_line = strtok_r(output, "\n", &save);
    char *quick_line = strtok_r(NULL, "\n", &save);
    char *probe_line = strtok_r(NULL, "\n", &save);
    char *count_line = strtok_r(NULL, "\n", &save);
    uint32_t schema, probe;
    uint64_t declared_count;
    if (!schema_line || !quick_line || !probe_line || !count_line ||
        parse_u32(schema_line, 1, UINT32_MAX, &schema) != 0 || schema != expected_schema ||
        strcmp(quick_line, "ok") != 0 || parse_u32(probe_line, 0, 1, &probe) != 0 ||
        probe != (uint32_t)expected_probe ||
        parse_u64(count_line, 1, UINT64_MAX, &declared_count) != 0 ||
        declared_count != plan->baseline_app_state) return -1;
    if (declared_count > 65536) return -1;
    guard_config_row *config = calloc((size_t)declared_count, sizeof *config);
    if (!config) return -1;
    hapaneld_sha256 ordered;
    hapaneld_sha256_init(&ordered);
    sha_frame_ascii(&ordered, "guard-db/app-state/v1");
    uint64_t rows = 0;
    size_t config_count = 0;
    for (char *line = strtok_r(NULL, "\n", &save); line; line = strtok_r(NULL, "\n", &save)) {
        if (rows >= declared_count) { free(config); return -1; }
        char *fields[5];
        if (split_row_fields(line, fields) != 0 || !canonical_signed_decimal(fields[4]) ||
            sha_frame_hex(&ordered, fields[0], 0) != 0 ||
            sha_frame_hex(&ordered, fields[1], 0) != 0 ||
            sha_frame_hex(&ordered, fields[2], 0) != 0 ||
            sha_frame_hex(&ordered, fields[3], 1) != 0) {
            free(config);
            return -1;
        }
        sha_frame_ascii(&ordered, fields[4]);
        if (hex_is_config(fields[0])) {
            config[config_count].key = fields[1];
            config[config_count].type = fields[2];
            config[config_count].value = fields[3];
            config_count++;
        }
        rows++;
    }
    unsigned char digest[32];
    char ordered_hex[65], settings_hex[65];
    hapaneld_sha256_final(&ordered, digest);
    hapaneld_sha256_hex(digest, ordered_hex);
    int settings_valid = settings_v2_digest(dir, config, config_count, settings_hex) == 0;
    free(config);
    return settings_valid && rows == declared_count &&
        strcmp(ordered_hex, plan->baseline_app_state_sha) == 0 &&
        strcmp(settings_hex, plan->baseline_settings_sha) == 0 ? 0 : -1;
}

static int db_label_matches(int fd, const guard_plan *plan) {
    char label[GUARD_LABEL_BYTES];
    ssize_t length = fgetxattr(fd, "security.selinux", label, sizeof label);
#ifdef HAPANELD_TEST
    if (length < 0 && (errno == ENODATA || errno == ENOTSUP))
        return strcmp(plan->db_label, "NONE") == 0;
#endif
    return length > 0 && (size_t)length == strlen(plan->db_label) &&
        memcmp(label, plan->db_label, (size_t)length) == 0;
}

int live_db_semantic_exact(int custody, const guard_plan *plan,
                                  uint32_t expected_schema, int expected_probe) {
    int db_dir = open_app_db_dir(plan);
    if (db_dir < 0) return -1;
    struct stat dir_before, dir_after;
    guard_file_snapshot before[3], after[3];
    static const char *const names[] = {
        GUARD_DB_NAME, GUARD_DB_NAME "-wal", GUARD_DB_NAME "-shm",
    };
    int db = openat(db_dir, GUARD_DB_NAME, O_RDONLY | O_NOFOLLOW | O_CLOEXEC);
    struct stat db_st;
    uint32_t raw_schema = 0;
    uint64_t source_bytes = 0;
    char source_sha[65];
    int exact = fstat(db_dir, &dir_before) == 0 &&
        (uint64_t)dir_before.st_dev == plan->db_dir_dev &&
        (uint64_t)dir_before.st_ino == plan->db_dir_ino && db >= 0 &&
        fstat(db, &db_st) == 0 && S_ISREG(db_st.st_mode) && db_st.st_nlink == 1 &&
        (uint64_t)db_st.st_uid == plan->db_uid && (uint64_t)db_st.st_gid == plan->db_gid &&
        (uint32_t)(db_st.st_mode & 07777) == plan->db_mode && db_label_matches(db, plan) &&
        db_st.st_size > 0 && (uint64_t)db_st.st_size <= GUARD_MAX_DB_BYTES &&
        (source_bytes = (uint64_t)db_st.st_size) > 0 &&
        sqlite_schema_fd(db, &raw_schema) == 0 && raw_schema == expected_schema &&
        hapaneld_sha256_fd(db, source_bytes, source_sha) == 0 &&
        known_file_present(db_dir, GUARD_DB_NAME "-journal") == 0 &&
        known_file_present(db_dir, GUARD_DB_NAME ".restore.tmp") == 0;
    for (size_t i = 0; exact && i < sizeof names / sizeof names[0]; i++)
        exact = snapshot_regular_at(db_dir, names[i], i == 0, &before[i]) == 0;
    if (exact && before[1].present)
        exact = before[1].stat.st_size == 0 &&
            (uint64_t)before[1].stat.st_uid == plan->db_uid &&
            (uint64_t)before[1].stat.st_gid == plan->db_gid;
    if (exact && before[2].present)
        exact = (uint64_t)before[2].stat.st_uid == plan->db_uid &&
            (uint64_t)before[2].stat.st_gid == plan->db_gid;
    if (exact)
        exact = copy_exact_to_custody(custody, db, GUARD_HEALTH_COPY_TMP,
            GUARD_HEALTH_COPY, source_bytes, source_sha) == 0;
    if (db >= 0) close(db);
    char *output = exact ? malloc((size_t)GUARD_SQLITE_PROOF_MAX_BYTES + 1) : NULL;
    static const char sql[] =
        "PRAGMA query_only=ON;BEGIN;PRAGMA user_version;PRAGMA quick_check(1);"
        "SELECT count(*) FROM sqlite_master WHERE type='table' AND name='" GUARD_PROBE_TABLE "';"
        "SELECT count(*) FROM app_state;"
        "SELECT hex(CAST(namespace AS BLOB)),hex(CAST(state_key AS BLOB)),"
        "hex(CAST(value_type AS BLOB)),CASE WHEN value_text IS NULL THEN 'N' "
        "ELSE 'V'||hex(CAST(value_text AS BLOB)) END,CASE WHEN typeof(updated_at)='integer' THEN CAST(updated_at AS TEXT) ELSE 'X' END "
        "FROM app_state ORDER BY namespace COLLATE BINARY,state_key COLLATE BINARY;COMMIT;";
    const char *const argv[] = {
        "sqlite3", "-batch", "-noheader", "-separator", "|", "-uri",
        GUARD_HEALTH_COPY_URI, sql, NULL,
    };
    int timed_out = 0;
    int status = output ? sysexec_capture_argv_timeout(
        GUARD_SQLITE_PATH, argv, output, (size_t)GUARD_SQLITE_PROOF_MAX_BYTES + 1,
        GUARD_SQLITE_PROOF_TIMEOUT_MS, &timed_out) : -1;
    exact = exact && output && status == 0 && !timed_out &&
        parse_sqlite_semantic_output(custody, output, expected_schema, expected_probe, plan) == 0;
    free(output);
    exact = exact && known_file_present(db_dir, GUARD_DB_NAME "-journal") == 0 &&
        known_file_present(db_dir, GUARD_DB_NAME ".restore.tmp") == 0 &&
        known_file_present(custody, GUARD_HEALTH_COPY "-wal") == 0 &&
        known_file_present(custody, GUARD_HEALTH_COPY "-shm") == 0 &&
        known_file_present(custody, GUARD_HEALTH_COPY "-journal") == 0;
    for (size_t i = 0; exact && i < sizeof names / sizeof names[0]; i++) {
        exact = snapshot_regular_at(db_dir, names[i], i == 0, &after[i]) == 0 &&
            snapshot_unchanged(&before[i], &after[i]);
    }
    int verify = exact
        ? openat(db_dir, GUARD_DB_NAME, O_RDONLY | O_NOFOLLOW | O_CLOEXEC) : -1;
    char verify_sha[65];
    exact = exact && verify >= 0 && hapaneld_sha256_fd(verify, source_bytes, verify_sha) == 0 &&
        strcmp(verify_sha, source_sha) == 0 && fstat(db_dir, &dir_after) == 0 &&
        dir_before.st_dev == dir_after.st_dev && dir_before.st_ino == dir_after.st_ino &&
        dir_before.st_mtim.tv_sec == dir_after.st_mtim.tv_sec &&
        dir_before.st_mtim.tv_nsec == dir_after.st_mtim.tv_nsec &&
        dir_before.st_ctim.tv_sec == dir_after.st_ctim.tv_sec &&
        dir_before.st_ctim.tv_nsec == dir_after.st_ctim.tv_nsec;
    if (verify >= 0) close(verify);
    int removed_copy = remove_fixed_nondir(custody, GUARD_HEALTH_COPY) == 0 &&
        remove_fixed_nondir(custody, GUARD_HEALTH_COPY_TMP) == 0 && fsync(custody) == 0;
    close(db_dir);
    return exact && removed_copy ? 0 : -1;
}

int capture_baseline(int custody, guard_plan *plan) {
    if ((!guard_maintenance_supervised() && !guard_maintenance_supervisor_authoritative()) ||
        !plan->a.staged || !plan->b.staged ||
        installed_apk_exact(plan->package, &plan->a) != 0 || check_space(plan->baseline_bytes) != 0) return -1;
    int db_dir = open_app_db_dir(plan);
    if (db_dir < 0) return -1;
    int db = openat(db_dir, GUARD_DB_NAME, O_RDONLY | O_NOFOLLOW | O_CLOEXEC);
    struct stat dir_st, before, after;
    uint32_t schema;
    char actual[65];
    int valid = db >= 0 && fstat(db_dir, &dir_st) == 0 && fstat(db, &before) == 0 &&
        S_ISREG(before.st_mode) && before.st_nlink == 1 && before.st_uid == dir_st.st_uid &&
        canonicalize_capture_sidecars(db_dir, before.st_uid, before.st_gid) == 0 &&
        (uint64_t)before.st_size == plan->baseline_bytes &&
        sqlite_schema_fd(db, &schema) == 0 && schema == plan->baseline_schema &&
        hapaneld_sha256_fd(db, plan->baseline_bytes, actual) == 0 &&
        strcmp(actual, plan->baseline_sha) == 0;
    ssize_t label_length = valid ? fgetxattr(db, "security.selinux", plan->db_label,
        sizeof plan->db_label - 1) : -1;
#ifdef HAPANELD_TEST
    if (valid && label_length < 0 && (errno == ENODATA || errno == ENOTSUP)) {
        snprintf(plan->db_label, sizeof plan->db_label, "NONE");
        label_length = 4;
    }
#endif
    if (label_length <= 0 || label_length >= (ssize_t)sizeof plan->db_label) valid = 0;
    else plan->db_label[label_length] = 0;
    int baseline_publish = valid ? copy_baseline(custody, db, plan) : GUARD_PUBLISH_FAILED;
    if (baseline_publish != GUARD_PUBLISH_COMMITTED) valid = 0;
    if (valid && (fstat(db, &after) != 0 || before.st_dev != after.st_dev ||
        before.st_ino != after.st_ino || before.st_size != after.st_size ||
        before.st_mtim.tv_sec != after.st_mtim.tv_sec || before.st_mtim.tv_nsec != after.st_mtim.tv_nsec ||
        !fixed_db_sidecars_absent(db_dir))) valid = 0;
    if (valid) {
        plan->captured = 1;
        plan->db_dir_dev = (uint64_t)dir_st.st_dev;
        plan->db_dir_ino = (uint64_t)dir_st.st_ino;
        plan->db_dev = (uint64_t)before.st_dev;
        plan->db_ino = (uint64_t)before.st_ino;
        plan->db_uid = (uint64_t)before.st_uid;
        plan->db_gid = (uint64_t)before.st_gid;
        plan->db_mode = (uint32_t)(before.st_mode & 07777);
    }
    if (db >= 0) close(db);
    close(db_dir);
    return valid ? GUARD_PUBLISH_COMMITTED :
        (baseline_publish == GUARD_PUBLISH_INDETERMINATE
            ? GUARD_PUBLISH_INDETERMINATE : GUARD_PUBLISH_FAILED);
}

static int recovery_database_name(char output[128], uint32_t schema, const char *kind) {
    int length = snprintf(output, 128, "%s.v%u.%s", GUARD_DB_NAME, schema, kind);
    return length > 0 && length < 128 ? 0 : -1;
}

static int named_sidecars_absent(int dir, const char *name) {
    static const char *const suffixes[] = { "-wal", "-shm", "-journal", ".guard.tmp" };
    char candidate[192];
    for (size_t i = 0; i < sizeof suffixes / sizeof suffixes[0]; i++) {
        int length = snprintf(candidate, sizeof candidate, "%s%s", name, suffixes[i]);
        if (length <= 0 || (size_t)length >= sizeof candidate ||
            known_file_present(dir, candidate) != 0) return 0;
    }
    return 1;
}

static int source_file_exact_metadata(int fd, const guard_plan *plan, uint32_t schema,
                                      struct stat *snapshot, uint64_t *bytes, char sha[65]) {
    uint32_t observed_schema = 0;
    return fstat(fd, snapshot) == 0 && S_ISREG(snapshot->st_mode) && snapshot->st_nlink == 1 &&
        (uint64_t)snapshot->st_uid == plan->db_uid && (uint64_t)snapshot->st_gid == plan->db_gid &&
        (uint32_t)(snapshot->st_mode & 07777) == plan->db_mode &&
        snapshot->st_size > 0 && (uint64_t)snapshot->st_size <= GUARD_MAX_DB_BYTES &&
        db_label_matches(fd, plan) && sqlite_schema_fd(fd, &observed_schema) == 0 &&
        observed_schema == schema && (*bytes = (uint64_t)snapshot->st_size) > 0 &&
        hapaneld_sha256_fd(fd, *bytes, sha) == 0 ? 0 : -1;
}

static int source_file_unchanged(int fd, const struct stat *before) {
    struct stat after;
    return fstat(fd, &after) == 0 && before->st_dev == after.st_dev &&
        before->st_ino == after.st_ino && before->st_uid == after.st_uid &&
        before->st_gid == after.st_gid && before->st_mode == after.st_mode &&
        before->st_nlink == after.st_nlink && before->st_size == after.st_size &&
        before->st_mtim.tv_sec == after.st_mtim.tv_sec &&
        before->st_mtim.tv_nsec == after.st_mtim.tv_nsec;
}

int seal_recovery_custody(int custody, const guard_plan *plan,
                                 guard_journal *journal) {
    int db_dir = open_app_db_dir(plan);
    char premigrate_name[128];
    if (db_dir < 0 || recovery_database_name(
            premigrate_name, plan->a.expected_schema, "premigrate") != 0) {
        if (db_dir >= 0) close(db_dir);
        return -1;
    }
    struct stat dir_st;
    int main_fd = openat(db_dir, GUARD_DB_NAME, O_RDONLY | O_NOFOLLOW | O_CLOEXEC);
    int premigrate_fd = openat(db_dir, premigrate_name, O_RDONLY | O_NOFOLLOW | O_CLOEXEC);
    struct stat main_before, premigrate_before;
    uint64_t main_bytes = 0, premigrate_bytes = 0;
    char main_sha[65], premigrate_sha[65];
    int exact = fstat(db_dir, &dir_st) == 0 &&
        (uint64_t)dir_st.st_dev == plan->db_dir_dev &&
        (uint64_t)dir_st.st_ino == plan->db_dir_ino &&
        main_fd >= 0 && premigrate_fd >= 0 &&
        source_file_exact_metadata(main_fd, plan, plan->b.expected_schema,
            &main_before, &main_bytes, main_sha) == 0 &&
        checkpointed_db_sidecars_safe(db_dir, plan) &&
        canonicalize_capture_sidecars(db_dir, main_before.st_uid, main_before.st_gid) == 0 &&
        named_sidecars_absent(db_dir, premigrate_name) &&
        source_file_exact_metadata(premigrate_fd, plan, plan->a.expected_schema,
            &premigrate_before, &premigrate_bytes, premigrate_sha) == 0 &&
        premigrate_bytes == plan->baseline_bytes &&
        strcmp(premigrate_sha, plan->baseline_sha) == 0;
    int empty_intent = journal->premigrate_bytes == 0 && journal->b_primary_bytes == 0 &&
        strcmp(journal->premigrate_sha, "NONE") == 0 &&
        strcmp(journal->b_primary_sha, "NONE") == 0;
    int exact_intent = exact && journal->phase == GUARD_PHASE_B_HEALTHY &&
        journal->premigrate_bytes == premigrate_bytes &&
        strcmp(journal->premigrate_sha, premigrate_sha) == 0 &&
        journal->b_primary_bytes == main_bytes && strcmp(journal->b_primary_sha, main_sha) == 0;
    int intent_publish = GUARD_PUBLISH_COMMITTED;
    if (exact && empty_intent) {
        journal->premigrate_bytes = premigrate_bytes;
        snprintf(journal->premigrate_sha, sizeof journal->premigrate_sha, "%s", premigrate_sha);
        journal->b_primary_bytes = main_bytes;
        snprintf(journal->b_primary_sha, sizeof journal->b_primary_sha, "%s", main_sha);
        intent_publish = store_journal_at(custody, journal);
        exact_intent = intent_publish == GUARD_PUBLISH_COMMITTED;
    }
    exact = exact && exact_intent;
    int premigrate_publish = exact
        ? copy_exact_to_custody(custody, premigrate_fd, GUARD_PREMIGRATE_TMP,
            GUARD_PREMIGRATE, premigrate_bytes, premigrate_sha)
        : GUARD_PUBLISH_FAILED;
    int primary_publish = premigrate_publish == GUARD_PUBLISH_COMMITTED
        ? copy_exact_to_custody(custody, main_fd, GUARD_B_PRIMARY_TMP,
            GUARD_B_PRIMARY, main_bytes, main_sha)
        : GUARD_PUBLISH_FAILED;
    int publication_cut = primary_publish == GUARD_PUBLISH_COMMITTED &&
        TEST_FAULT(GUARD_TEST_FAULT_RECOVERY_CUSTODY_PUBLISHED);
    exact = exact && premigrate_publish == GUARD_PUBLISH_COMMITTED &&
        primary_publish == GUARD_PUBLISH_COMMITTED &&
        !publication_cut &&
        source_file_unchanged(main_fd, &main_before) &&
        source_file_unchanged(premigrate_fd, &premigrate_before) &&
        checkpointed_db_sidecars_safe(db_dir, plan) &&
        named_sidecars_absent(db_dir, premigrate_name);
    if (main_fd >= 0) close(main_fd);
    if (premigrate_fd >= 0) close(premigrate_fd);
    close(db_dir);
    if (!exact) {
        if (intent_publish == GUARD_PUBLISH_INDETERMINATE || publication_cut ||
            premigrate_publish == GUARD_PUBLISH_INDETERMINATE ||
            primary_publish == GUARD_PUBLISH_INDETERMINATE)
            return GUARD_PUBLISH_INDETERMINATE;
        return GUARD_PUBLISH_FAILED;
    }
    return GUARD_PUBLISH_COMMITTED;
}

int prepare_recovery_custody_intent(int custody, const guard_plan *plan,
                                           guard_journal *journal) {
    int empty_intent = journal->premigrate_bytes == 0 && journal->b_primary_bytes == 0 &&
        strcmp(journal->premigrate_sha, "NONE") == 0 &&
        strcmp(journal->b_primary_sha, "NONE") == 0;
    if (!empty_intent)
        return journal->premigrate_bytes == plan->baseline_bytes &&
            strcmp(journal->premigrate_sha, plan->baseline_sha) == 0 &&
            journal->b_primary_bytes != 0 && lower_hex_64(journal->b_primary_sha)
            ? GUARD_PUBLISH_COMMITTED : GUARD_PUBLISH_FAILED;

    int db_dir = open_app_db_dir(plan);
    char premigrate_name[128];
    if (db_dir < 0 || recovery_database_name(
            premigrate_name, plan->a.expected_schema, "premigrate") != 0) {
        if (db_dir >= 0) close(db_dir);
        return GUARD_PUBLISH_FAILED;
    }
    struct stat dir_st, main_before, premigrate_before;
    int main_fd = openat(db_dir, GUARD_DB_NAME, O_RDONLY | O_NOFOLLOW | O_CLOEXEC);
    int premigrate_fd = openat(db_dir, premigrate_name, O_RDONLY | O_NOFOLLOW | O_CLOEXEC);
    uint64_t main_bytes = 0, premigrate_bytes = 0;
    char main_sha[65], premigrate_sha[65];
    int exact = fstat(db_dir, &dir_st) == 0 &&
        (uint64_t)dir_st.st_dev == plan->db_dir_dev &&
        (uint64_t)dir_st.st_ino == plan->db_dir_ino &&
        main_fd >= 0 && premigrate_fd >= 0 &&
        source_file_exact_metadata(main_fd, plan, plan->b.expected_schema,
            &main_before, &main_bytes, main_sha) == 0 &&
        checkpointed_db_sidecars_safe(db_dir, plan) &&
        named_sidecars_absent(db_dir, premigrate_name) &&
        source_file_exact_metadata(premigrate_fd, plan, plan->a.expected_schema,
            &premigrate_before, &premigrate_bytes, premigrate_sha) == 0 &&
        premigrate_bytes == plan->baseline_bytes &&
        strcmp(premigrate_sha, plan->baseline_sha) == 0 &&
        source_file_unchanged(main_fd, &main_before) &&
        source_file_unchanged(premigrate_fd, &premigrate_before);
    if (main_fd >= 0) close(main_fd);
    if (premigrate_fd >= 0) close(premigrate_fd);
    close(db_dir);
    if (!exact) return GUARD_PUBLISH_FAILED;

    journal->premigrate_bytes = premigrate_bytes;
    snprintf(journal->premigrate_sha, sizeof journal->premigrate_sha, "%s", premigrate_sha);
    journal->b_primary_bytes = main_bytes;
    snprintf(journal->b_primary_sha, sizeof journal->b_primary_sha, "%s", main_sha);
    return store_journal_at(custody, journal);
}

int live_premigrate_state(const guard_plan *plan) {
    int db_dir = open_app_db_dir(plan);
    char premigrate_name[128];
    if (!db_dir_matches_plan(db_dir, plan) || recovery_database_name(
            premigrate_name, plan->a.expected_schema, "premigrate") != 0) {
        if (db_dir >= 0) close(db_dir);
        return -1;
    }
    int present = known_file_present(db_dir, premigrate_name);
    if (present == 0) {
        close(db_dir);
        return 0;
    }
    int fd = present == 1
        ? openat(db_dir, premigrate_name, O_RDONLY | O_NOFOLLOW | O_CLOEXEC) : -1;
    struct stat snapshot;
    uint64_t bytes = 0;
    char sha[65];
    int exact = fd >= 0 && named_sidecars_absent(db_dir, premigrate_name) &&
        source_file_exact_metadata(fd, plan, plan->a.expected_schema,
            &snapshot, &bytes, sha) == 0 &&
        bytes == plan->baseline_bytes && strcmp(sha, plan->baseline_sha) == 0;
    if (fd >= 0) close(fd);
    close(db_dir);
    return exact ? 1 : -1;
}

int remove_live_premigrate(const guard_plan *plan) {
    int state = live_premigrate_state(plan);
    if (state <= 0) return state;
    int db_dir = open_app_db_dir(plan);
    char premigrate_name[128];
    if (db_dir < 0 || recovery_database_name(
            premigrate_name, plan->a.expected_schema, "premigrate") != 0) {
        if (db_dir >= 0) close(db_dir);
        return -1;
    }
    int removed = unlinkat(db_dir, premigrate_name, 0) == 0 && fsync(db_dir) == 0;
    close(db_dir);
    return removed ? 0 : -1;
}

static int live_primary_matches_b_custody(const guard_plan *plan,
                                          const guard_journal *journal) {
    int db_dir = open_app_db_dir(plan);
    if (!db_dir_matches_plan(db_dir, plan) || !checkpointed_db_sidecars_safe(db_dir, plan)) {
        if (db_dir >= 0) close(db_dir);
        return -1;
    }
    int fd = openat(db_dir, GUARD_DB_NAME, O_RDONLY | O_NOFOLLOW | O_CLOEXEC);
    struct stat snapshot;
    uint64_t bytes = 0;
    char sha[65];
    int exact = fd >= 0 &&
        source_file_exact_metadata(fd, plan, plan->b.expected_schema,
            &snapshot, &bytes, sha) == 0 &&
        bytes == journal->b_primary_bytes && strcmp(sha, journal->b_primary_sha) == 0;
    if (fd >= 0) close(fd);
    close(db_dir);
    return exact ? 0 : -1;
}

static int apply_database_metadata(int fd, const guard_plan *plan) {
    if (fchown(fd, (uid_t)plan->db_uid, (gid_t)plan->db_gid) != 0 ||
        fchmod(fd, (mode_t)plan->db_mode) != 0) return -1;
#ifdef HAPANELD_TEST
    if (strcmp(plan->db_label, "NONE") == 0) return 0;
#endif
    return fsetxattr(fd, "security.selinux", plan->db_label,
        strlen(plan->db_label), 0) == 0 ? 0 : -1;
}

static int restore_live_premigrate(int custody, const guard_plan *plan,
                                   const guard_journal *journal) {
    int state = live_premigrate_state(plan);
    if (state == 1) return 0;
    int primary_exact = live_primary_matches_b_custody(plan, journal) == 0;
    int custody_exact = hash_regular_at(custody, GUARD_PREMIGRATE,
        journal->premigrate_bytes, journal->premigrate_sha) == 0;
    if (state < 0 || !primary_exact || !custody_exact)
        return -1;
    int db_dir = open_app_db_dir(plan);
    char final[128], temporary[160];
    if (db_dir < 0 || recovery_database_name(
            final, plan->a.expected_schema, "premigrate") != 0 ||
        snprintf(temporary, sizeof temporary, "%s.guard.tmp", final) <= 0 ||
        remove_fixed_nondir(db_dir, temporary) != 0 ||
        !named_sidecars_absent(db_dir, final)) {
        if (db_dir >= 0) close(db_dir);
        return -1;
    }
    int source = openat(custody, GUARD_PREMIGRATE, O_RDONLY | O_NOFOLLOW | O_CLOEXEC);
    int output = openat(db_dir, temporary,
        O_WRONLY | O_CREAT | O_EXCL | O_NOFOLLOW | O_CLOEXEC, plan->db_mode);
    if (output >= 0 && TEST_FAULT(GUARD_TEST_FAULT_RESTORE_TEMP_CREATED)) {
        if (source >= 0) close(source);
        close(output);
        close(db_dir);
        return GUARD_PUBLISH_INDETERMINATE;
    }
    int copied = source >= 0 && output >= 0;
    uint64_t remaining = journal->premigrate_bytes;
    hapaneld_sha256 hash;
    hapaneld_sha256_init(&hash);
    unsigned char buffer[65536];
    while (copied && remaining > 0) {
        size_t wanted = remaining < sizeof buffer ? (size_t)remaining : sizeof buffer;
        ssize_t count = read(source, buffer, wanted);
        if (count < 0 && errno == EINTR) continue;
        if (count <= 0 || write_complete(output, buffer, (size_t)count) != 0) {
            copied = 0;
            break;
        }
        hapaneld_sha256_update(&hash, buffer, (size_t)count);
        remaining -= (uint64_t)count;
    }
    unsigned char digest[32];
    char sha[65];
    hapaneld_sha256_final(&hash, digest);
    hapaneld_sha256_hex(digest, sha);
    int durable = copied && remaining == 0 && strcmp(sha, journal->premigrate_sha) == 0 &&
        apply_database_metadata(output, plan) == 0 &&
        !TEST_FAULT(GUARD_TEST_FAULT_RESTORE_FILE_SYNC) && fsync(output) == 0;
    if (source >= 0) close(source);
    if (output >= 0 && close(output) != 0) durable = 0;
    int file_cut = TEST_FAULT(GUARD_TEST_FAULT_RESTORE_FILE_SYNC);
    int rename_cut = TEST_FAULT(GUARD_TEST_FAULT_RESTORE_RENAME);
    if (!durable || rename_cut || renameat(db_dir, temporary, db_dir, final) != 0) {
        (void)remove_fixed_nondir(db_dir, temporary);
        close(db_dir);
        return file_cut || rename_cut ? GUARD_PUBLISH_INDETERMINATE
                                     : GUARD_PUBLISH_FAILED;
    }
    if (TEST_FAULT(GUARD_TEST_FAULT_RESTORE_DIR_SYNC) || fsync(db_dir) != 0) {
        close(db_dir);
        return GUARD_PUBLISH_INDETERMINATE;
    }
    close(db_dir);
    return live_premigrate_state(plan) == 1 ? 0 : -1;
}

int resume_restore_intent_locked(int dir, const guard_plan *plan,
                                        guard_journal *journal) {
    if (journal->phase != GUARD_PHASE_A_REFUSED ||
        strcmp(journal->error, "RESTORE_INTENT") != 0 ||
        installed_apk_stable_exact(plan->package, &plan->b) != 0 ||
        force_stop_guard_app(plan->package) != 0)
        return GUARD_PUBLISH_FAILED;
    if (TEST_FAULT(GUARD_TEST_FAULT_RESTORE_AFTER_FORCE_STOP))
        return GUARD_PUBLISH_INDETERMINATE;
    int restored = restore_live_premigrate(dir, plan, journal);
    if (restored != GUARD_PUBLISH_COMMITTED) return restored;
    journal->generation++;
    journal->phase = GUARD_PHASE_RECOVERY_RESTORED;
    journal->deadline_ms = 0;
    journal_set_role(journal, "B", &plan->b);
    snprintf(journal->error, sizeof journal->error, "NONE");
    return store_journal_at(dir, journal);
}

static int remove_live_recovery_artifact_exact(int db_dir, const char *name,
                                               const guard_plan *plan, uint32_t schema,
                                               uint64_t bytes, const char *sha) {
    int present = known_file_present(db_dir, name);
    if (present <= 0) return present;
    if (!named_sidecars_absent(db_dir, name)) return -1;
    int fd = openat(db_dir, name, O_RDONLY | O_NOFOLLOW | O_CLOEXEC);
    struct stat snapshot;
    uint64_t actual_bytes = 0;
    char actual_sha[65];
    int exact = fd >= 0 && source_file_exact_metadata(fd, plan, schema,
        &snapshot, &actual_bytes, actual_sha) == 0 && actual_bytes == bytes &&
        strcmp(actual_sha, sha) == 0;
    if (fd >= 0) close(fd);
    return exact && unlinkat(db_dir, name, 0) == 0 ? 0 : -1;
}

static int app_restore_rollback_preflight(int db_dir, const guard_plan *plan,
                                          const guard_journal *journal,
                                          int *primary_may_be_absent);
static int cleanup_rollback_recovery_artifacts(int db_dir, const guard_plan *plan,
                                               const guard_journal *journal);

int restore_baseline_primary(int custody, const guard_plan *plan,
                                    const guard_journal *journal) {
    if (installed_apk_stable_exact(plan->package, &plan->a) != 0 ||
        force_stop_guard_app(plan->package) != 0 ||
        hash_regular_at(custody, GUARD_BASELINE, plan->baseline_bytes,
                        plan->baseline_sha) != 0)
        return GUARD_PUBLISH_FAILED;
    int db_dir = open_app_db_dir(plan);
    struct stat dir_st;
    if (db_dir < 0 || fstat(db_dir, &dir_st) != 0 ||
        (uint64_t)dir_st.st_dev != plan->db_dir_dev ||
        (uint64_t)dir_st.st_ino != plan->db_dir_ino ||
        canonicalize_capture_sidecars(db_dir, (uid_t)plan->db_uid,
                                      (gid_t)plan->db_gid) != 0) {
        if (db_dir >= 0) close(db_dir);
        return GUARD_PUBLISH_FAILED;
    }
    int primary_may_be_absent = 0;
    if (app_restore_rollback_preflight(
            db_dir, plan, journal, &primary_may_be_absent) != 0) {
        close(db_dir);
        return GUARD_PUBLISH_FAILED;
    }

    int primary_state = known_file_present(db_dir, GUARD_DB_NAME);
    if (primary_state < 0) { close(db_dir); return GUARD_PUBLISH_FAILED; }
    if (primary_state == 0 && !primary_may_be_absent) {
        close(db_dir);
        return GUARD_PUBLISH_FAILED;
    }
    if (primary_state == 1) {
        int primary = openat(db_dir, GUARD_DB_NAME, O_RDONLY | O_NOFOLLOW | O_CLOEXEC);
        struct stat snapshot;
        uint64_t bytes = 0;
        char sha[65];
        uint32_t schema = 0;
        int exact = primary >= 0 && fstat(primary, &snapshot) == 0 &&
            S_ISREG(snapshot.st_mode) && snapshot.st_nlink == 1 &&
            (uint64_t)snapshot.st_uid == plan->db_uid &&
            (uint64_t)snapshot.st_gid == plan->db_gid &&
            (uint32_t)(snapshot.st_mode & 07777) == plan->db_mode &&
            db_label_matches(primary, plan) && sqlite_schema_fd(primary, &schema) == 0 &&
            snapshot.st_size > 0 && (uint64_t)snapshot.st_size <= GUARD_MAX_DB_BYTES &&
            (bytes = (uint64_t)snapshot.st_size) > 0 &&
            hapaneld_sha256_fd(primary, bytes, sha) == 0 &&
            ((schema == plan->a.expected_schema && bytes == plan->baseline_bytes &&
              strcmp(sha, plan->baseline_sha) == 0) ||
             (schema == plan->b.expected_schema &&
              (journal->b_primary_bytes == 0 ||
               (bytes == journal->b_primary_bytes &&
                strcmp(sha, journal->b_primary_sha) == 0))));
        if (primary >= 0) close(primary);
        if (!exact) { close(db_dir); return GUARD_PUBLISH_FAILED; }
    }

    int source = openat(custody, GUARD_BASELINE, O_RDONLY | O_NOFOLLOW | O_CLOEXEC);
    int output = openat(db_dir, GUARD_ROLLBACK_TMP,
        O_WRONLY | O_CREAT | O_EXCL | O_NOFOLLOW | O_CLOEXEC, plan->db_mode);
    uint64_t remaining = plan->baseline_bytes;
    hapaneld_sha256 hash;
    hapaneld_sha256_init(&hash);
    unsigned char buffer[65536];
    int copied = source >= 0 && output >= 0;
    while (copied && remaining > 0) {
        size_t wanted = remaining < sizeof buffer ? (size_t)remaining : sizeof buffer;
        ssize_t count = read(source, buffer, wanted);
        if (count < 0 && errno == EINTR) continue;
        if (count <= 0 || write_complete(output, buffer, (size_t)count) != 0) {
            copied = 0;
            break;
        }
        hapaneld_sha256_update(&hash, buffer, (size_t)count);
        remaining -= (uint64_t)count;
    }
    unsigned char digest[32];
    char sha[65];
    hapaneld_sha256_final(&hash, digest);
    hapaneld_sha256_hex(digest, sha);
    int durable = copied && remaining == 0 && strcmp(sha, plan->baseline_sha) == 0 &&
        apply_database_metadata(output, plan) == 0 && fsync(output) == 0 &&
        !TEST_FAULT(GUARD_TEST_FAULT_DB_AFTER_ASIDE);
    if (source >= 0) close(source);
    if (output >= 0 && close(output) != 0) durable = 0;
    if (!durable || renameat(db_dir, GUARD_ROLLBACK_TMP, db_dir, GUARD_DB_NAME) != 0) {
        (void)remove_fixed_nondir(db_dir, GUARD_ROLLBACK_TMP);
        close(db_dir);
        return GUARD_PUBLISH_FAILED;
    }
    if (TEST_FAULT(GUARD_TEST_FAULT_DB_AFTER_PROMOTE) || fsync(db_dir) != 0) {
        close(db_dir);
        return GUARD_PUBLISH_INDETERMINATE;
    }
    int cleanup = cleanup_rollback_recovery_artifacts(db_dir, plan, journal);
    close(db_dir);
    return cleanup;
}

enum app_restore_phase {
    APP_RESTORE_PREPARED = 0,
    APP_RESTORE_SOURCE_ASIDE,
    APP_RESTORE_RESTORED,
};

typedef struct {
    enum app_restore_phase phase;
    uint32_t source_schema;
    uint64_t source_bytes;
    char source_sha[65];
    uint32_t staged_schema;
    uint64_t staged_bytes;
    char staged_sha[65];
    char guard_session[65];
    uint64_t guard_generation;
} app_restore_receipt;

static int ascii_hex(const char *value, char *output, size_t capacity) {
    static const char digits[] = "0123456789abcdef";
    size_t length = strlen(value);
    if (length == 0 || length > (capacity - 1) / 2) return -1;
    for (size_t index = 0; index < length; index++) {
        unsigned char byte = (unsigned char)value[index];
        output[index * 2] = digits[byte >> 4];
        output[index * 2 + 1] = digits[byte & 15];
    }
    output[length * 2] = '\0';
    return 0;
}

static int parse_app_restore_phase(const char *name, enum app_restore_phase *phase) {
    if (strcmp(name, "PREPARED") == 0) *phase = APP_RESTORE_PREPARED;
    else if (strcmp(name, "SOURCE_ASIDE") == 0) *phase = APP_RESTORE_SOURCE_ASIDE;
    else if (strcmp(name, "RESTORED") == 0) *phase = APP_RESTORE_RESTORED;
    else return -1;
    return 0;
}

static int split_exact_record_line(char *line, const char *name,
                                   char **fields, size_t field_count) {
    size_t name_length = strlen(name);
    if (!line || !name || field_count == 0 || strncmp(line, name, name_length) != 0 ||
        line[name_length] != ' ' || line[name_length + 1] == '\0') return -1;
    char *cursor = line + name_length + 1;
    for (size_t index = 0; index < field_count; index++) {
        if (*cursor == '\0' || *cursor == ' ') return -1;
        fields[index] = cursor;
        char *space = strchr(cursor, ' ');
        if (index + 1 == field_count) {
            if (space != NULL) return -1;
        } else {
            if (!space || space[1] == '\0' || space[1] == ' ') return -1;
            *space = '\0';
            cursor = space + 1;
        }
    }
    return 0;
}

static int db_dir_matches_plan(int db_dir, const guard_plan *plan) {
    struct stat directory;
    return db_dir >= 0 && fstat(db_dir, &directory) == 0 &&
        S_ISDIR(directory.st_mode) && (uint64_t)directory.st_dev == plan->db_dir_dev &&
        (uint64_t)directory.st_ino == plan->db_dir_ino;
}

static int read_app_restore_receipt_at(int db_dir, const char *name,
                                       const guard_plan *plan,
                                       app_restore_receipt *receipt) {
    int fd = openat(db_dir, name, O_RDONLY | O_NOFOLLOW | O_CLOEXEC);
    if (fd < 0) return errno == ENOENT ? 0 : -1;
    struct stat st, after, named;
    char record[GUARD_APP_RESTORE_MAX_RECORD_BYTES + 1];
    int exact = db_dir_matches_plan(db_dir, plan) && fstat(fd, &st) == 0 &&
        S_ISREG(st.st_mode) && st.st_nlink == 1 &&
        (uint64_t)st.st_uid == plan->db_uid && (uint64_t)st.st_gid == plan->db_gid &&
        (st.st_mode & 07777) == 0600 && db_label_matches(fd, plan) && st.st_size > 0 &&
        st.st_size <= GUARD_APP_RESTORE_MAX_RECORD_BYTES;
    size_t used = 0;
    while (exact && used < (size_t)st.st_size) {
        ssize_t count = read(fd, record + used, (size_t)st.st_size - used);
        if (count < 0 && errno == EINTR) continue;
        if (count <= 0) { exact = 0; break; }
        used += (size_t)count;
    }
    unsigned char extra;
    ssize_t extra_count = -1;
    if (exact) {
        do extra_count = read(fd, &extra, 1); while (extra_count < 0 && errno == EINTR);
        exact = extra_count == 0 && fstat(fd, &after) == 0 &&
            stat_identity_unchanged_strict(&st, &after) &&
            fstatat(db_dir, name, &named, AT_SYMLINK_NOFOLLOW) == 0 &&
            stat_identity_unchanged_strict(&st, &named);
    }
    close(fd);
    if (!exact || used == 0 || record[used - 1] != '\n') return -1;
    record[used] = '\0';
    for (size_t index = 0; index < used; index++) {
        unsigned char byte = (unsigned char)record[index];
        if (byte < 0x0a || byte > 0x7e || (byte > 0x0a && byte < 0x20)) return -1;
    }
    char *lines[8];
    size_t line_count = 0;
    char *cursor = record;
    while (line_count < 8) {
        lines[line_count++] = cursor;
        char *newline = strchr(cursor, '\n');
        if (!newline) return -1;
        *newline = '\0';
        cursor = newline + 1;
        if (*cursor == '\0') break;
    }
    if (line_count != 8 || *cursor != '\0' ||
        strcmp(lines[0], "HAPANELD_DATABASE_RESTORE_V1") != 0) return -1;
    size_t checksum_offset = (size_t)(lines[7] - record);
    for (size_t index = 0; index < checksum_offset; index++)
        if (record[index] == '\0') record[index] = '\n';
    if (strncmp(lines[7], "CHECKSUM ", 9) != 0 || !lower_hex_64(lines[7] + 9)) return -1;
    hapaneld_sha256 hash;
    unsigned char digest[32];
    char checksum[65];
    hapaneld_sha256_init(&hash);
    hapaneld_sha256_update(&hash, record, checksum_offset);
    hapaneld_sha256_final(&hash, digest);
    hapaneld_sha256_hex(digest, checksum);
    if (strcmp(checksum, lines[7] + 9) != 0) return -1;
    /* Restore NUL line terminators for exact bounded parsing below. */
    for (size_t index = 0; index < checksum_offset; index++)
        if (record[index] == '\n') record[index] = '\0';

    char *state_fields[1], *target_fields[2], *source_fields[3], *staged_fields[3];
    char *superseded_fields[1], *guard_fields[2];
    uint32_t source_schema = 0, staged_schema = 0;
    uint64_t source_bytes = 0, staged_bytes = 0, guard_generation = 0;
    if (split_exact_record_line(lines[1], "STATE", state_fields, 1) != 0 ||
        split_exact_record_line(lines[2], "TARGET", target_fields, 2) != 0 ||
        split_exact_record_line(lines[3], "SOURCE", source_fields, 3) != 0 ||
        split_exact_record_line(lines[4], "STAGED", staged_fields, 3) != 0 ||
        split_exact_record_line(lines[5], "SUPERSEDED", superseded_fields, 1) != 0 ||
        split_exact_record_line(lines[6], "GUARD", guard_fields, 2) != 0 ||
        parse_app_restore_phase(state_fields[0], &receipt->phase) != 0 ||
        parse_u32(source_fields[0], 1, UINT32_MAX, &source_schema) != 0 ||
        parse_u64(source_fields[1], 1, GUARD_MAX_DB_BYTES, &source_bytes) != 0 ||
        !lower_hex_64(source_fields[2]) ||
        parse_u32(staged_fields[0], 1, UINT32_MAX, &staged_schema) != 0 ||
        parse_u64(staged_fields[1], 1, GUARD_MAX_DB_BYTES, &staged_bytes) != 0 ||
        !lower_hex_64(staged_fields[2]) || !lower_hex_64(guard_fields[0]) ||
        parse_u64(guard_fields[1], 1, UINT64_MAX, &guard_generation) != 0) return -1;
    char expected_dir[1025], expected_name[321], expected_superseded[321], superseded[128];
    char db_dir_path[GUARD_APP_PATH_BYTES];
    if (guard_app_db_dir_path(plan->package, db_dir_path, sizeof db_dir_path) != 0 ||
        ascii_hex(db_dir_path, expected_dir, sizeof expected_dir) != 0 ||
        ascii_hex(GUARD_DB_NAME, expected_name, sizeof expected_name) != 0 ||
        recovery_database_name(superseded, plan->b.expected_schema, "superseded") != 0 ||
        ascii_hex(superseded, expected_superseded, sizeof expected_superseded) != 0 ||
        strcmp(target_fields[0], expected_dir) != 0 ||
        strcmp(target_fields[1], expected_name) != 0 ||
        strcmp(superseded_fields[0], expected_superseded) != 0) return -1;
    memset(receipt, 0, sizeof *receipt);
    if (parse_app_restore_phase(state_fields[0], &receipt->phase) != 0) return -1;
    receipt->source_schema = source_schema;
    receipt->source_bytes = source_bytes;
    snprintf(receipt->source_sha, sizeof receipt->source_sha, "%s", source_fields[2]);
    receipt->staged_schema = staged_schema;
    receipt->staged_bytes = staged_bytes;
    snprintf(receipt->staged_sha, sizeof receipt->staged_sha, "%s", staged_fields[2]);
    snprintf(receipt->guard_session, sizeof receipt->guard_session, "%s", guard_fields[0]);
    receipt->guard_generation = guard_generation;
    return 1;
}

static int app_restore_receipt_identity_matches(const app_restore_receipt *receipt,
                                                const guard_plan *plan,
                                                const guard_journal *journal,
                                                uint64_t expected_generation) {
    return expected_generation != 0 &&
        receipt->source_schema == plan->b.expected_schema &&
        receipt->source_bytes == journal->b_primary_bytes &&
        strcmp(receipt->source_sha, journal->b_primary_sha) == 0 &&
        receipt->staged_schema == plan->a.expected_schema &&
        receipt->staged_bytes == journal->premigrate_bytes &&
        strcmp(receipt->staged_sha, journal->premigrate_sha) == 0 &&
        strcmp(receipt->guard_session, plan->session) == 0 &&
        receipt->guard_generation == expected_generation;
}

static int app_restore_receipt_matches(const app_restore_receipt *receipt,
                                       const guard_plan *plan,
                                       const guard_journal *journal) {
    uint64_t expected_generation = journal->generation;
    if (journal->phase == GUARD_PHASE_A_HEALTHY) {
        if (expected_generation == 0) return 0;
        expected_generation--;
    } else if (journal->phase == GUARD_PHASE_FINALIZED) {
        if (expected_generation < 2) return 0;
        expected_generation -= 2;
    } else if (journal->phase == GUARD_PHASE_RETIRING) {
        if (expected_generation < 3) return 0;
        expected_generation -= 3;
    } else if (journal->phase != GUARD_PHASE_WAIT_A_HEALTH) {
        return 0;
    }
    return app_restore_receipt_identity_matches(
        receipt, plan, journal, expected_generation);
}

static int same_app_restore_transaction(const app_restore_receipt *left,
                                        const app_restore_receipt *right) {
    return left->source_schema == right->source_schema &&
        left->source_bytes == right->source_bytes &&
        strcmp(left->source_sha, right->source_sha) == 0 &&
        left->staged_schema == right->staged_schema &&
        left->staged_bytes == right->staged_bytes &&
        strcmp(left->staged_sha, right->staged_sha) == 0 &&
        strcmp(left->guard_session, right->guard_session) == 0 &&
        left->guard_generation == right->guard_generation;
}

/* Returns 1 for exact, 0 for absent, and -1 for any present non-exact object. */
static int named_database_exact_state(int db_dir, const char *name,
                                      const guard_plan *plan, uint32_t schema,
                                      uint64_t bytes, const char *sha) {
    int present = known_file_present(db_dir, name);
    if (present <= 0) return present;
    if (bytes == 0 || !lower_hex_64(sha) || !named_sidecars_absent(db_dir, name)) return -1;
    int fd = openat(db_dir, name, O_RDONLY | O_NOFOLLOW | O_CLOEXEC);
    struct stat snapshot;
    uint64_t actual_bytes = 0;
    char actual_sha[65];
    int exact = fd >= 0 && source_file_exact_metadata(fd, plan, schema,
        &snapshot, &actual_bytes, actual_sha) == 0 && actual_bytes == bytes &&
        strcmp(actual_sha, sha) == 0;
    if (fd >= 0) close(fd);
    return exact ? 1 : -1;
}

static int recovery_namespace_has_only_expected(int db_dir, const guard_plan *plan) {
    char premigrate[128], superseded[128];
    if (recovery_database_name(premigrate, plan->a.expected_schema, "premigrate") != 0 ||
        recovery_database_name(superseded, plan->b.expected_schema, "superseded") != 0)
        return 0;
    int duplicate = dup(db_dir);
    DIR *directory = duplicate >= 0 ? fdopendir(duplicate) : NULL;
    if (!directory) {
        if (duplicate >= 0) close(duplicate);
        return 0;
    }
    int exact = 1;
    struct dirent *entry;
    while ((entry = readdir(directory)) != NULL) {
        const char *name = entry->d_name;
        if (strncmp(name, GUARD_DB_NAME ".v", strlen(GUARD_DB_NAME ".v")) != 0 ||
            (!strstr(name, ".premigrate") && !strstr(name, ".superseded"))) continue;
        if (strcmp(name, premigrate) != 0 && strcmp(name, superseded) != 0) {
            exact = 0;
            break;
        }
    }
    closedir(directory);
    return exact;
}

static uint64_t expected_wait_a_health_generation(const guard_journal *journal) {
    /* PREPARED is the manifest generation. The fixed v1 forward path reaches
     * WAIT_A_HEALTH after nine durable successor transitions. */
    return journal->manifest_generation <= UINT64_MAX - 9
        ? journal->manifest_generation + 9 : 0;
}

static int app_restore_rollback_preflight(int db_dir, const guard_plan *plan,
                                          const guard_journal *journal,
                                          int *primary_may_be_absent) {
    if (!primary_may_be_absent || !db_dir_matches_plan(db_dir, plan) ||
        !recovery_namespace_has_only_expected(db_dir, plan)) return -1;
    *primary_may_be_absent = 0;
    app_restore_receipt current, temporary;
    int current_state = read_app_restore_receipt_at(
        db_dir, GUARD_APP_RESTORE_RECORD, plan, &current);
    int temporary_state = read_app_restore_receipt_at(
        db_dir, GUARD_APP_RESTORE_RECORD_TMP, plan, &temporary);
    if (current_state < 0 || temporary_state < 0) return -1;

    uint64_t expected_generation = expected_wait_a_health_generation(journal);
    if ((current_state == 1 && !app_restore_receipt_identity_matches(
            &current, plan, journal, expected_generation)) ||
        (temporary_state == 1 && !app_restore_receipt_identity_matches(
            &temporary, plan, journal, expected_generation)) ||
        (current_state == 1 && temporary_state == 1 &&
         (!same_app_restore_transaction(&current, &temporary) ||
          (temporary.phase != current.phase &&
           temporary.phase != (enum app_restore_phase)(current.phase + 1)))))
        return -1;

    int prepared = named_database_exact_state(db_dir, GUARD_APP_RESTORE_PREPARED,
        plan, plan->a.expected_schema, journal->premigrate_bytes,
        journal->premigrate_sha);
    char superseded_name[128];
    if (recovery_database_name(superseded_name, plan->b.expected_schema,
            "superseded") != 0) return -1;
    int superseded = named_database_exact_state(db_dir, superseded_name,
        plan, plan->b.expected_schema, journal->b_primary_bytes,
        journal->b_primary_sha);
    int primary_a = named_database_exact_state(db_dir, GUARD_DB_NAME,
        plan, plan->a.expected_schema, plan->baseline_bytes, plan->baseline_sha);
    int primary_b = named_database_exact_state(db_dir, GUARD_DB_NAME,
        plan, plan->b.expected_schema, journal->b_primary_bytes,
        journal->b_primary_sha);
    int primary_present = known_file_present(db_dir, GUARD_DB_NAME);
    int has_record = current_state == 1 || temporary_state == 1;
    int has_app_artifact = has_record || prepared == 1 || superseded == 1;
    if (prepared < 0 || superseded < 0 || primary_present < 0) return -1;
    if (!has_app_artifact && journal->b_primary_bytes == 0)
        return primary_present == 1 ? 0 : -1;
    if (primary_present == 1 && primary_a != 1 && primary_b != 1) return -1;
    if (!has_app_artifact) return primary_present == 1 ? 0 : -1;
    if (journal->premigrate_bytes == 0 || journal->b_primary_bytes == 0) return -1;

    enum app_restore_phase phase = current_state == 1 ? current.phase
        : (temporary_state == 1 ? temporary.phase : APP_RESTORE_PREPARED);
    int source_live = primary_b == 1 && prepared == 1 && superseded == 0;
    int source_aside = primary_present == 0 && prepared == 1 && superseded == 1;
    int restored = primary_a == 1 && prepared == 0 && superseded == 1;
    int helper_promoted = primary_a == 1;
    int phase_exact = !has_record || helper_promoted ||
        (phase == APP_RESTORE_PREPARED && (source_live || source_aside || restored)) ||
        (phase == APP_RESTORE_SOURCE_ASIDE && (source_aside || restored)) ||
        (phase == APP_RESTORE_RESTORED && restored);
    if (!phase_exact) return -1;
    if (!has_record && !helper_promoted && !source_live && !source_aside) return -1;
    *primary_may_be_absent = source_aside;
    return 0;
}

static int cleanup_rollback_recovery_artifacts(int db_dir, const guard_plan *plan,
                                               const guard_journal *journal) {
    int primary_may_be_absent = 0;
    if (app_restore_rollback_preflight(
            db_dir, plan, journal, &primary_may_be_absent) != 0 ||
        named_database_exact_state(db_dir, GUARD_DB_NAME, plan,
            plan->a.expected_schema, plan->baseline_bytes, plan->baseline_sha) != 1)
        return GUARD_PUBLISH_FAILED;
    char premigrate[128], superseded[128];
    if (recovery_database_name(premigrate, plan->a.expected_schema, "premigrate") != 0 ||
        recovery_database_name(superseded, plan->b.expected_schema, "superseded") != 0 ||
        remove_live_recovery_artifact_exact(db_dir, premigrate, plan,
            plan->a.expected_schema, plan->baseline_bytes, plan->baseline_sha) != 0 ||
        remove_live_recovery_artifact_exact(db_dir, superseded, plan,
            plan->b.expected_schema, journal->b_primary_bytes,
            journal->b_primary_sha) != 0 ||
        remove_live_recovery_artifact_exact(db_dir, GUARD_APP_RESTORE_PREPARED, plan,
            plan->a.expected_schema, journal->premigrate_bytes,
            journal->premigrate_sha) != 0 ||
        remove_fixed_nondir(db_dir, GUARD_APP_RESTORE_RECORD_TMP) != 0 ||
        remove_fixed_nondir(db_dir, GUARD_APP_RESTORE_RECORD) != 0 ||
        remove_fixed_nondir(db_dir, GUARD_ROLLBACK_TMP) != 0)
        return GUARD_PUBLISH_FAILED;
    return fsync(db_dir) == 0 ? GUARD_PUBLISH_COMMITTED : GUARD_PUBLISH_INDETERMINATE;
}

int final_restore_receipt_exact(const guard_plan *plan,
                                       const guard_journal *journal) {
    int db_dir = open_app_db_dir(plan);
    app_restore_receipt receipt;
    int exact = db_dir_matches_plan(db_dir, plan) &&
        read_app_restore_receipt_at(db_dir, GUARD_APP_RESTORE_RECORD,
            plan, &receipt) == 1 && receipt.phase == APP_RESTORE_RESTORED &&
        app_restore_receipt_matches(&receipt, plan, journal) &&
        known_file_present(db_dir, GUARD_APP_RESTORE_RECORD_TMP) == 0 &&
        known_file_present(db_dir, GUARD_APP_RESTORE_PREPARED) == 0;
    if (db_dir >= 0) close(db_dir);
    return exact ? 0 : -1;
}

int final_recovery_artifacts_exact(const guard_plan *plan,
                                          const guard_journal *journal) {
    if (live_premigrate_state(plan) != 1 || final_restore_receipt_exact(plan, journal) != 0)
        return -1;
    int db_dir = open_app_db_dir(plan);
    char superseded[128];
    if (!db_dir_matches_plan(db_dir, plan) || recovery_database_name(
            superseded, plan->b.expected_schema, "superseded") != 0 ||
        !named_sidecars_absent(db_dir, superseded)) {
        if (db_dir >= 0) close(db_dir);
        return -1;
    }
    int fd = openat(db_dir, superseded, O_RDONLY | O_NOFOLLOW | O_CLOEXEC);
    struct stat snapshot;
    uint64_t bytes = 0;
    char sha[65];
    int exact = fd >= 0 &&
        source_file_exact_metadata(fd, plan, plan->b.expected_schema,
            &snapshot, &bytes, sha) == 0 &&
        bytes == journal->b_primary_bytes && strcmp(sha, journal->b_primary_sha) == 0;
    if (fd >= 0) close(fd);
    close(db_dir);
    return exact ? 0 : -1;
}

int rollback_inventory_exact(const guard_plan *plan) {
    if (live_premigrate_state(plan) != 0) return -1;
    int db_dir = open_app_db_dir(plan);
    char superseded[128];
    int exact = db_dir_matches_plan(db_dir, plan) && recovery_database_name(
        superseded, plan->b.expected_schema, "superseded") == 0 &&
        known_file_present(db_dir, superseded) == 0 &&
        known_file_present(db_dir, GUARD_ROLLBACK_TMP) == 0 &&
        known_file_present(db_dir, GUARD_APP_RESTORE_RECORD) == 0 &&
        known_file_present(db_dir, GUARD_APP_RESTORE_RECORD_TMP) == 0 &&
        known_file_present(db_dir, GUARD_APP_RESTORE_PREPARED) == 0 &&
        recovery_namespace_has_only_expected(db_dir, plan);
    if (db_dir >= 0) close(db_dir);
    return exact ? 0 : -1;
}
