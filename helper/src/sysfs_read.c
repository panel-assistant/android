#include "sysfs_read.h"
#include "util.h"
#include <ctype.h>
#include <dirent.h>
#include <errno.h>
#include <fcntl.h>
#include <inttypes.h>
#include <limits.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/stat.h>
#include <unistd.h>

#ifndef SYSFS_READ_CLASS_ROOT
#define SYSFS_READ_CLASS_ROOT "/sys/class"
#endif
#ifndef SYSFS_READ_BLOCK_ROOT
#define SYSFS_READ_BLOCK_ROOT "/sys/block"
#endif
#ifndef SYSFS_READ_EXT4_ROOT
#define SYSFS_READ_EXT4_ROOT "/sys/fs/ext4"
#endif
#ifndef SYSFS_READ_PROC_MOUNTS
#define SYSFS_READ_PROC_MOUNTS "/proc/mounts"
#endif
#ifndef SYSFS_READ_DEV_BLOCK_ROOT
#define SYSFS_READ_DEV_BLOCK_ROOT "/dev/block"
#endif
#define SCALAR_BYTES 64u
#define STAT_BYTES 256u
#define MOUNTS_BYTES 65536u
#define DIRECTORY_ENTRIES 256u
#define DM_SLAVE_MAX_DEPTH 4u

static int whitespace(unsigned char c) { return c == ' ' || (c >= '\t' && c <= '\r'); }
static char state(int n) { return n < 0 ? '?' : (char)('0' + n); }
// Complete finite reads only; sysfs class/device symlinks are legitimate kernel layouts.
static int scalar(int dirfd, const char *name, const char *zero, const char *one) {
    int fd = openat(dirfd, name, O_RDONLY | O_CLOEXEC | O_NONBLOCK);
    if (fd < 0) return -1;
    char raw[SCALAR_BYTES + 1];
    size_t used = 0;
    int result = -1;
    struct stat st;
    if (fstat(fd, &st) || !S_ISREG(st.st_mode)) goto done;
    for (;;) {
        ssize_t got = read(fd, raw + used, sizeof raw - used);
        if (got < 0) { if (errno == EINTR) continue; goto done; }
        if (!got) break;
        used += (size_t)got;
        if (used > SCALAR_BYTES) goto done;
    }
    if (memchr(raw, 0, used)) goto done;
    size_t start = 0;
    while (start < used && whitespace((unsigned char)raw[start])) start++;
    while (used > start && whitespace((unsigned char)raw[used-1])) used--;
    raw[used] = 0;
    if (!strcmp(raw + start, zero)) result = 0;
    else if (!strcmp(raw + start, one)) result = 1;
done:
    close(fd);
    return result;
}
static int inaccessible(int error) {
    return error == ENOENT || error == ENOTDIR || error == EACCES || error == EPERM || error == EROFS;
}
static int relay_count(const char *path) {
    int fd = open(path, O_RDONLY | O_DIRECTORY | O_CLOEXEC | O_NONBLOCK);
    if (fd < 0) {
        int error = errno;
        struct stat st;
        // A dangling class symlink is not proof that the class itself is absent.
        return error == ENOENT && lstat(path, &st) < 0 && errno == ENOENT ? 0 : -1;
    }
    DIR *dir = fdopendir(fd);
    if (!dir) { close(fd); return -1; }
    unsigned present = 0, entries = 0;
    int result = -1;
    for (;;) {
        errno = 0;
        struct dirent *entry = readdir(dir);
        if (!entry) { if (errno) goto done; break; }
        if (++entries > DIRECTORY_ENTRIES) goto done;
        uint32_t n = 0;
        if (!strncmp(entry->d_name, "relay", 5) && parse_u32(entry->d_name + 5, 1, 17, &n) == 0)
            present |= 1u << (n - 1);
    }
    unsigned count = 0;
    while (count < 17 && (present & (1u << count))) count++;
    if (count > 16) goto done;
    result = (int)count;
done:
    closedir(dir);
    return result;
}
void cmd_relayread(conn_ctx *ctx, const char *args) {
    static const struct { const char *selector; const char *directory; } classes[] = {
        { "RELAY", "relay" }, { "ST_RELAY", "st_relay" }, { "STRELAY", "strelay" }
    };
    const char *selector = NULL, *directory = NULL, *value = NULL;
    for (unsigned i = 0; i < sizeof classes / sizeof classes[0]; i++) {
        size_t length = strlen(classes[i].selector);
        if (!strncmp(args, classes[i].selector, length) && args[length] == ' ') {
            selector = classes[i].selector; directory = classes[i].directory; value = args + length + 1; break;
        }
    }
    uint32_t index = 0;
    int count = value && !strcmp(value, "COUNT");
    if (!selector || (!count && parse_u32(value, 1, 16, &index) != 0)) { reply(ctx->fd, "ERR\n"); return; }
    char path[sizeof SYSFS_READ_CLASS_ROOT + 32], response[64];
    snprintf(path, sizeof path, "%s/%s", SYSFS_READ_CLASS_ROOT, directory);
    if (count) {
        int n = relay_count(path);
        if (n < 0) snprintf(response, sizeof response, "RELAYREAD %s COUNT=?\n", selector);
        else snprintf(response, sizeof response, "RELAYREAD %s COUNT=%d\n", selector, n);
    } else {
        int fd = open(path, O_RDONLY | O_DIRECTORY | O_CLOEXEC | O_NONBLOCK);
        int n = -1;
        if (fd >= 0) { char name[16]; snprintf(name, sizeof name, "relay%u", index); n = scalar(fd, name, "0", "1"); close(fd); }
        snprintf(response, sizeof response, "RELAYREAD %s RELAY=%u VALUE=%c\n", selector, index, state(n));
    }
    reply(ctx->fd, response);
}
void cmd_gpioread(conn_ctx *ctx, const char *args) {
    uint32_t pin = 0;
    if (parse_u32(args, 0, 65535, &pin) != 0) { reply(ctx->fd, "ERR\n"); return; }
    char path[sizeof SYSFS_READ_CLASS_ROOT + 32], response[64];
    snprintf(path, sizeof path, "%s/gpio/gpio%u", SYSFS_READ_CLASS_ROOT, pin);
    int fd = open(path, O_RDONLY | O_DIRECTORY | O_CLOEXEC | O_NONBLOCK);
    int value = -1, prepared = -1;
    if (fd >= 0) {
        value = scalar(fd, "value", "0", "1");
        int direction = scalar(fd, "direction", "in", "out");
        int writable = faccessat(fd, "value", W_OK, 0) == 0 ? 1 : inaccessible(errno) ? 0 : -1;
        prepared = direction == 0 || writable == 0 ? 0 : direction == 1 && writable == 1 ? 1 : -1;
        close(fd);
    } else if (errno == ENOENT || errno == ENOTDIR) prepared = 0;
    snprintf(response, sizeof response, "GPIOREAD %u VALUE=%c PREPARED=%c\n", pin, state(value), state(prepared));
    reply(ctx->fd, response);
}

static int read_trimmed_file(int dirfd, const char *name, char *out, size_t cap, size_t max_raw) {
    if (cap == 0 || max_raw == 0) return -1;
    int fd = dirfd == AT_FDCWD
        ? open(name, O_RDONLY | O_CLOEXEC | O_NONBLOCK)
        : openat(dirfd, name, O_RDONLY | O_CLOEXEC | O_NONBLOCK);
    if (fd < 0) return -1;
    struct stat st;
    if (fstat(fd, &st) != 0 || !S_ISREG(st.st_mode)) { close(fd); return -1; }
    char *raw = malloc(max_raw + 2u);
    if (!raw) { close(fd); return -1; }
    size_t used = 0;
    int ok = 0;
    for (;;) {
        ssize_t got = read(fd, raw + used, (max_raw + 1u) - used);
        if (got < 0) { if (errno == EINTR) continue; goto done; }
        if (got == 0) break;
        used += (size_t)got;
        if (used > max_raw) goto done;
    }
    if (memchr(raw, 0, used) != NULL) goto done;
    size_t start = 0;
    while (start < used && whitespace((unsigned char)raw[start])) start++;
    while (used > start && whitespace((unsigned char)raw[used - 1])) used--;
    size_t len = used - start;
    if (len == 0 || len >= cap) goto done;
    memcpy(out, raw + start, len);
    out[len] = '\0';
    ok = 1;
done:
    free(raw);
    close(fd);
    return ok ? 0 : -1;
}

static int is_mmc_user_dev(const char *name) {
    if (strncmp(name, "mmcblk", 6) != 0) return 0;
    const char *p = name + 6;
    if (!*p) return 0;
    size_t digits = 0;
    while (*p) {
        if (*p < '0' || *p > '9') return 0;
        digits++;
        p++;
    }
    return digits >= 1u && digits <= 4u;
}

static int is_dm_dev(const char *name) {
    if (!name || strncmp(name, "dm-", 3) != 0) return 0;
    const char *p = name + 3;
    size_t digits = 0;
    while (*p) {
        if (*p < '0' || *p > '9') return 0;
        digits++;
        p++;
    }
    return digits >= 1u && digits <= 6u;
}

static int extract_mmc_base(const char *name, char out[16]) {
    if (!name || strncmp(name, "mmcblk", 6) != 0) return 0;
    const char *p = name + 6;
    size_t digits = 0;
    while (*p >= '0' && *p <= '9') { digits++; p++; }
    if (digits < 1u || digits > 4u) return 0;
    if (*p != '\0') {
        if (*p != 'p') return 0;
        p++;
        size_t pdigits = 0;
        while (*p >= '0' && *p <= '9') { pdigits++; p++; }
        if (pdigits < 1u || pdigits > 4u || *p != '\0') return 0;
    }
    size_t base_len = 6u + digits;
    if (base_len >= 16u) return 0;
    memcpy(out, name, base_len);
    out[base_len] = '\0';
    return 1;
}

static int is_sd_block_dev(const char *name) {
    if (!name || strncmp(name, "sd", 2) != 0) return 0;
    const char *p = name + 2;
    size_t letters = 0;
    while (*p >= 'a' && *p <= 'z') { letters++; p++; }
    if (letters < 1u || letters > 2u) return 0;
    size_t digits = 0;
    while (*p >= '0' && *p <= '9') { digits++; p++; }
    return *p == '\0' && digits <= 4u;
}

static int is_data_block_dev(const char *name) {
    if (!name || !*name) return 0;
    if (is_dm_dev(name)) return 1;
    if (is_sd_block_dev(name)) return 1;
    if (strncmp(name, "mmcblk", 6) == 0) {
        const char *p = name + 6;
        size_t d1 = 0, d2 = 0;
        while (*p >= '0' && *p <= '9') { d1++; p++; }
        if (d1 < 1u || d1 > 4u || *p != 'p') return 0;
        p++;
        while (*p >= '0' && *p <= '9') { d2++; p++; }
        return *p == '\0' && d2 >= 1u && d2 <= 4u;
    }
    return 0;
}

static int is_safe_token(const char *s, size_t max_len) {
    size_t len = strlen(s);
    if (len == 0 || len > max_len) return 0;
    for (size_t i = 0; i < len; i++) {
        unsigned char c = (unsigned char)s[i];
        if (!((c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') ||
              (c >= '0' && c <= '9') || c == '_' || c == '-' || c == '.'))
            return 0;
    }
    return 1;
}

static int is_hex_token(const char *s, size_t max_digits) {
    if (!s || !*s) return 0;
    if (s[0] == '0' && (s[1] == 'x' || s[1] == 'X')) s += 2;
    size_t digits = 0;
    while (*s) {
        unsigned char c = (unsigned char)*s++;
        if (!isxdigit(c)) return 0;
        digits++;
    }
    return digits >= 1u && digits <= max_digits;
}

static int is_hex_byte_max(const char *s, unsigned max_val) {
    if (!is_hex_token(s, 2u)) return 0;
    if (s[0] == '0' && (s[1] == 'x' || s[1] == 'X')) s += 2;
    unsigned val = 0;
    while (*s) {
        unsigned char c = (unsigned char)*s++;
        unsigned d = (c >= '0' && c <= '9') ? (unsigned)(c - '0')
                   : (c >= 'a' && c <= 'f') ? (unsigned)(c - 'a' + 10)
                   : (unsigned)(c - 'A' + 10);
        val = (val << 4) | d;
    }
    return val <= max_val;
}

static int format_life_time(const char *raw, char *out, size_t cap) {
    const char *p = raw;
    char a[16], b[16];
    size_t alen = 0, blen = 0;
    while (*p && !whitespace((unsigned char)*p)) {
        if (alen + 1u >= sizeof a) return -1;
        a[alen++] = *p++;
    }
    a[alen] = '\0';
    while (*p && whitespace((unsigned char)*p)) p++;
    while (*p && !whitespace((unsigned char)*p)) {
        if (blen + 1u >= sizeof b) return -1;
        b[blen++] = *p++;
    }
    b[blen] = '\0';
    while (*p && whitespace((unsigned char)*p)) p++;
    if (*p != '\0' || !is_hex_byte_max(a, 0x0bu) || !is_hex_byte_max(b, 0x0bu)) return -1;
    int n = snprintf(out, cap, "%s,%s", a, b);
    return (n > 0 && (size_t)n < cap) ? 0 : -1;
}

static int parse_stat_written_sectors(const char *raw, uint64_t *out) {
    const char *p = raw;
    for (int idx = 0; idx < 7; idx++) {
        while (*p && whitespace((unsigned char)*p)) p++;
        if (!*p) return -1;
        char tok[32];
        size_t len = 0;
        while (*p && !whitespace((unsigned char)*p)) {
            if (len + 1u >= sizeof tok) return -1;
            tok[len++] = *p++;
        }
        tok[len] = '\0';
        if (idx == 6) return parse_u64(tok, 0, UINT64_MAX, out);
    }
    return -1;
}

static int has_mount_option(const char *options, const char *needle) {
    size_t nlen = strlen(needle);
    const char *p = options;
    while (*p) {
        const char *comma = strchr(p, ',');
        size_t tlen = comma ? (size_t)(comma - p) : strlen(p);
        if (tlen == nlen && memcmp(p, needle, nlen) == 0) return 1;
        if (!comma) break;
        p = comma + 1;
    }
    return 0;
}

static int has_dotdot_segment(const char *rel) {
    const char *p = rel;
    while (*p) {
        const char *slash = strchr(p, '/');
        size_t len = slash ? (size_t)(slash - p) : strlen(p);
        if ((len == 2u && p[0] == '.' && p[1] == '.') || (len == 1u && p[0] == '.')) return 1;
        if (!slash) break;
        p = slash + 1;
    }
    return 0;
}

static void resolve_data_mount(char data_dev[32], char fstype[20], int *dirsync_out) {
    data_dev[0] = '\0';
    fstype[0] = '\0';
    *dirsync_out = -1;
    int fd = open(SYSFS_READ_PROC_MOUNTS, O_RDONLY | O_CLOEXEC | O_NONBLOCK);
    if (fd < 0) return;
    struct stat st;
    if (fstat(fd, &st) != 0 || !S_ISREG(st.st_mode)) { close(fd); return; }
    char *buf = malloc(MOUNTS_BYTES + 2u);
    if (!buf) { close(fd); return; }
    size_t used = 0;
    for (;;) {
        ssize_t got = read(fd, buf + used, (MOUNTS_BYTES + 1u) - used);
        if (got < 0) { if (errno == EINTR) continue; used = 0; break; }
        if (got == 0) break;
        used += (size_t)got;
        if (used > MOUNTS_BYTES) { used = 0; break; }
    }
    close(fd);
    if (used == 0 || memchr(buf, 0, used) != NULL) { free(buf); return; }
    buf[used] = '\0';

    int have_block_match = 0;
    char *line = buf;
    while (line && *line) {
        char *nl = strchr(line, '\n');
        if (nl) *nl = '\0';
        char src[256], mp[128], fs[32], opts[512];
        if (sscanf(line, "%255s %127s %31s %511s", src, mp, fs, opts) == 4 &&
            strcmp(mp, "/data") == 0) {
            int is_dev_block = strncmp(src, "/dev/block/", 11) == 0;
            if (is_dev_block || !have_block_match) {
                char candidate[32] = "";
                if (is_dev_block) {
                    const char *rel = src + 11;
                    if (strchr(rel, '/') != NULL) {
                        if (!has_dotdot_segment(rel)) {
                            char link_path[PATH_MAX], resolved[PATH_MAX];
                            int n = snprintf(link_path, sizeof link_path, "%s/%s", SYSFS_READ_DEV_BLOCK_ROOT, rel);
                            if (n > 0 && (size_t)n < sizeof link_path && realpath(link_path, resolved) != NULL) {
                                const char *base = strrchr(resolved, '/');
                                base = base ? base + 1 : resolved;
                                if (is_data_block_dev(base)) snprintf(candidate, sizeof candidate, "%s", base);
                            }
                        }
                    } else if (is_data_block_dev(rel)) {
                        snprintf(candidate, sizeof candidate, "%s", rel);
                    }
                }
                if (is_dev_block) have_block_match = 1;
                snprintf(data_dev, 32, "%s", candidate);
                if (is_safe_token(fs, 16u)) snprintf(fstype, 20, "%s", fs);
                else fstype[0] = '\0';
                *dirsync_out = has_mount_option(opts, "dirsync") ? 1 : 0;
            }
        }
        line = nl ? nl + 1 : NULL;
    }
    free(buf);
}

typedef struct {
    char dev[16];
    char name[36];
    char manfid[20];
    char life_time[24];
    char pre_eol[16];
    char wr_sec[24];
} mmc_candidate;

enum data_backing {
    DATA_BACKING_UNKNOWN = 0,
    DATA_BACKING_MMC = 1,
    DATA_BACKING_NON_MMC = 2,
};

static enum data_backing resolve_data_backing(const char *data_dev, char out[16]) {
    out[0] = '\0';
    if (!data_dev || !*data_dev) return DATA_BACKING_UNKNOWN;
    if (extract_mmc_base(data_dev, out)) return DATA_BACKING_MMC;
    if (is_sd_block_dev(data_dev)) return DATA_BACKING_NON_MMC;
    if (!is_dm_dev(data_dev)) return DATA_BACKING_UNKNOWN;

    char visited[DM_SLAVE_MAX_DEPTH][16];
    size_t visited_count = 0;
    char cur[16];
    if (snprintf(cur, sizeof cur, "%s", data_dev) >= (int)sizeof cur) return DATA_BACKING_UNKNOWN;

    for (unsigned depth = 0; depth < DM_SLAVE_MAX_DEPTH; depth++) {
        snprintf(visited[visited_count++], sizeof visited[0], "%s", cur);
        char slaves_path[sizeof SYSFS_READ_BLOCK_ROOT + 40];
        int sn = snprintf(slaves_path, sizeof slaves_path, "%s/%s/slaves", SYSFS_READ_BLOCK_ROOT, cur);
        if (sn <= 0 || (size_t)sn >= sizeof slaves_path) return DATA_BACKING_UNKNOWN;
        int sfd = open(slaves_path, O_RDONLY | O_DIRECTORY | O_CLOEXEC | O_NONBLOCK);
        if (sfd < 0) return DATA_BACKING_UNKNOWN;
        DIR *dir = fdopendir(sfd);
        if (!dir) { close(sfd); return DATA_BACKING_UNKNOWN; }

        char found_mmc[16] = "";
        int found_non_mmc = 0;
        char next_dm[16] = "";
        int ambiguous = 0;
        int dm_ambiguous = 0;
        int scan_failed = 0;
        unsigned entries = 0;
        for (;;) {
            errno = 0;
            struct dirent *entry = readdir(dir);
            if (!entry) { if (errno) scan_failed = 1; break; }
            if (++entries > DIRECTORY_ENTRIES) { scan_failed = 1; break; }
            if (strcmp(entry->d_name, ".") == 0 || strcmp(entry->d_name, "..") == 0) continue;
            char mmc[16];
            if (extract_mmc_base(entry->d_name, mmc)) {
                if (!found_mmc[0]) snprintf(found_mmc, sizeof found_mmc, "%s", mmc);
                else if (strcmp(found_mmc, mmc) != 0) ambiguous = 1;
            } else if (is_sd_block_dev(entry->d_name)) {
                found_non_mmc = 1;
            } else if (is_dm_dev(entry->d_name)) {
                if (!next_dm[0]) snprintf(next_dm, sizeof next_dm, "%s", entry->d_name);
                else if (strcmp(next_dm, entry->d_name) != 0) dm_ambiguous = 1;
            }
        }
        closedir(dir);

        if (scan_failed || ambiguous) return DATA_BACKING_UNKNOWN;
        if (found_mmc[0]) {
            if (next_dm[0] || found_non_mmc) return DATA_BACKING_UNKNOWN;
            snprintf(out, 16u, "%s", found_mmc);
            return DATA_BACKING_MMC;
        }
        if (found_non_mmc) {
            if (next_dm[0]) return DATA_BACKING_UNKNOWN;
            return DATA_BACKING_NON_MMC;
        }
        if (!next_dm[0] || dm_ambiguous) return DATA_BACKING_UNKNOWN;
        for (size_t i = 0; i < visited_count; i++) {
            if (strcmp(visited[i], next_dm) == 0) return DATA_BACKING_UNKNOWN;
        }
        snprintf(cur, sizeof cur, "%s", next_dm);
    }
    return DATA_BACKING_UNKNOWN;
}

static int probe_mmc_device(const char *dev, mmc_candidate *out) {
    memset(out, 0, sizeof *out);

    char cand_name[36] = "";
    char cand_manfid[20] = "";
    char cand_life[24] = "";
    char cand_eol[16] = "";
    char cand_wr[24] = "";

    char dev_dir_path[sizeof SYSFS_READ_BLOCK_ROOT + 64];
    int n = snprintf(dev_dir_path, sizeof dev_dir_path, "%s/%s/device",
                     SYSFS_READ_BLOCK_ROOT, dev);
    if (n > 0 && (size_t)n < sizeof dev_dir_path) {
        int dfd = open(dev_dir_path, O_RDONLY | O_DIRECTORY | O_CLOEXEC | O_NONBLOCK);
        if (dfd >= 0) {
            char tmp[SCALAR_BYTES + 1u];
            if (read_trimmed_file(dfd, "name", tmp, sizeof tmp, SCALAR_BYTES) == 0 &&
                is_safe_token(tmp, 32u))
                snprintf(cand_name, sizeof cand_name, "%s", tmp);
            if (read_trimmed_file(dfd, "manfid", tmp, sizeof tmp, SCALAR_BYTES) == 0 &&
                is_hex_token(tmp, 8u))
                snprintf(cand_manfid, sizeof cand_manfid, "%s", tmp);
            if (read_trimmed_file(dfd, "life_time", tmp, sizeof tmp, SCALAR_BYTES) == 0)
                (void)format_life_time(tmp, cand_life, sizeof cand_life);
            if (read_trimmed_file(dfd, "pre_eol_info", tmp, sizeof tmp, SCALAR_BYTES) == 0 &&
                is_hex_token(tmp, 2u))
                snprintf(cand_eol, sizeof cand_eol, "%s", tmp);
            close(dfd);
        }
    }

    char stat_path[sizeof SYSFS_READ_BLOCK_ROOT + 64];
    char stat_buf[STAT_BYTES + 1u];
    uint64_t wr_sec = 0;
    int sn = snprintf(stat_path, sizeof stat_path, "%s/%s/stat",
                      SYSFS_READ_BLOCK_ROOT, dev);
    if (sn > 0 && (size_t)sn < sizeof stat_path &&
        read_trimmed_file(AT_FDCWD, stat_path, stat_buf, sizeof stat_buf, STAT_BYTES) == 0 &&
        parse_stat_written_sectors(stat_buf, &wr_sec) == 0)
        snprintf(cand_wr, sizeof cand_wr, "%" PRIu64, wr_sec);

    if (!cand_name[0] && !cand_manfid[0] && !cand_life[0] && !cand_eol[0] && !cand_wr[0])
        return 0;

    snprintf(out->dev, sizeof out->dev, "%s", dev);
    snprintf(out->name, sizeof out->name, "%s", cand_name);
    snprintf(out->manfid, sizeof out->manfid, "%s", cand_manfid);
    snprintf(out->life_time, sizeof out->life_time, "%s", cand_life);
    snprintf(out->pre_eol, sizeof out->pre_eol, "%s", cand_eol);
    snprintf(out->wr_sec, sizeof out->wr_sec, "%s", cand_wr);
    return 1;
}

void cmd_emmcstat(conn_ctx *ctx, const char *args) {
    if (*args != '\0') { reply(ctx->fd, "ERR\n"); return; }

    char data_dev[32] = "";
    char fstype[20] = "";
    int dirsync = -1;
    resolve_data_mount(data_dev, fstype, &dirsync);

    char preferred_mmc[16] = "";
    enum data_backing backing = resolve_data_backing(data_dev, preferred_mmc);

    mmc_candidate best;
    memset(&best, 0, sizeof best);
    int have_best = 0;

    if (backing == DATA_BACKING_MMC) {
        have_best = probe_mmc_device(preferred_mmc, &best);
    } else if (backing == DATA_BACKING_UNKNOWN) {
        int bfd = open(SYSFS_READ_BLOCK_ROOT, O_RDONLY | O_DIRECTORY | O_CLOEXEC | O_NONBLOCK);
        if (bfd >= 0) {
            DIR *dir = fdopendir(bfd);
            if (!dir) {
                close(bfd);
            } else {
                int best_rank = 0;
                unsigned entries = 0;
                for (;;) {
                    errno = 0;
                    struct dirent *entry = readdir(dir);
                    if (!entry) break;
                    if (++entries > DIRECTORY_ENTRIES) break;
                    if (!is_mmc_user_dev(entry->d_name)) continue;

                    mmc_candidate cand;
                    if (!probe_mmc_device(entry->d_name, &cand)) continue;
                    int cand_rank = cand.life_time[0] ? 2 : 1;
                    if (!have_best || cand_rank > best_rank ||
                        (cand_rank == best_rank && strcmp(cand.dev, best.dev) < 0)) {
                        best = cand;
                        best_rank = cand_rank;
                        have_best = 1;
                    }
                }
                closedir(dir);
            }
        }
    }

    char ext4_life_kb[24] = "";
    char ext4_sess_kb[24] = "";
    if (strcmp(fstype, "ext4") == 0 && data_dev[0] != '\0') {
        char ext4_dir[sizeof SYSFS_READ_EXT4_ROOT + 64];
        int en = snprintf(ext4_dir, sizeof ext4_dir, "%s/%s", SYSFS_READ_EXT4_ROOT, data_dev);
        if (en > 0 && (size_t)en < sizeof ext4_dir) {
            int efd = open(ext4_dir, O_RDONLY | O_DIRECTORY | O_CLOEXEC | O_NONBLOCK);
            if (efd >= 0) {
                char tmp[SCALAR_BYTES + 1u];
                uint64_t val = 0;
                if (read_trimmed_file(efd, "lifetime_write_kbytes", tmp, sizeof tmp, SCALAR_BYTES) == 0 &&
                    parse_u64(tmp, 0, UINT64_MAX, &val) == 0)
                    snprintf(ext4_life_kb, sizeof ext4_life_kb, "%" PRIu64, val);
                if (read_trimmed_file(efd, "session_write_kbytes", tmp, sizeof tmp, SCALAR_BYTES) == 0 &&
                    parse_u64(tmp, 0, UINT64_MAX, &val) == 0)
                    snprintf(ext4_sess_kb, sizeof ext4_sess_kb, "%" PRIu64, val);
                close(efd);
            }
        }
    }

    char response[384];
    snprintf(response, sizeof response,
             "EMMCSTAT mmc=%s name=%s manfid=%s life_time=%s pre_eol=%s data_dev=%s fstype=%s dirsync=%c ext4_life_kb=%s ext4_sess_kb=%s mmc_wr_sec=%s\n",
             best.dev[0] ? best.dev : "?",
             best.name[0] ? best.name : "?",
             best.manfid[0] ? best.manfid : "?",
             best.life_time[0] ? best.life_time : "?",
             best.pre_eol[0] ? best.pre_eol : "?",
             data_dev[0] ? data_dev : "?",
             fstype[0] ? fstype : "?",
             state(dirsync),
             ext4_life_kb[0] ? ext4_life_kb : "?",
             ext4_sess_kb[0] ? ext4_sess_kb : "?",
             best.wr_sec[0] ? best.wr_sec : "?");
    reply(ctx->fd, response);
}
