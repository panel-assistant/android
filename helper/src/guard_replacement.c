// Helper self-replacement: grant, export and adopt the Guard owner-lock lease, and stage, adopt
// and commit the replacement app helper. Split out of guard_maintenance.c.
#define _GNU_SOURCE
#include "guard_maintenance_internal.h"
#include <poll.h>

static int revoke_replacement_lease(void) {
    /* FD3 may itself be the authoritative owner, including after adoption. */
    if (guard_owner_fd == GUARD_REPLACEMENT_LEASE_FD) {
        int flags = fcntl(guard_owner_fd, F_GETFD, 0);
        return flags >= 0 && fcntl(guard_owner_fd, F_SETFD, flags | FD_CLOEXEC) == 0 ? 0 : -1;
    }
    close(GUARD_REPLACEMENT_LEASE_FD);
    return 0;
}

int guard_maintenance_replacement_parent_grant(char nonce[65]) {
    if (!guard_maintenance_supervisor_authoritative() || !nonce) return GUARD_REPLACEMENT_HOLD;
    if (guard_maintenance_replacement_export_lease() != 0) {
        char abort_nonce[65] = "";
        int loaded = -1;
        pthread_mutex_lock(&guard_lock);
        int dir = open_guard_dir();
        guard_replacement replacement;
        loaded = dir >= 0 ? load_replacement_reconciled(dir, &replacement) : -1;
        if (loaded == 1 && replacement.phase == GUARD_REPLACEMENT_REQUESTED &&
            replacement_boot_current(&replacement) &&
            replacement_old_caller_exact(&replacement) == 0)
            snprintf(abort_nonce, sizeof abort_nonce, "%s", replacement.nonce);
        if (dir >= 0) close(dir);
        pthread_mutex_unlock(&guard_lock);
        if (abort_nonce[0])
            return guard_maintenance_replacement_parent_abort(abort_nonce) == 0
                ? GUARD_REPLACEMENT_NONE : GUARD_REPLACEMENT_HOLD;
        (void)revoke_replacement_lease();
        return loaded == 0 ? GUARD_REPLACEMENT_NONE : GUARD_REPLACEMENT_HOLD;
    }
    pthread_mutex_lock(&guard_lock);
    int dir = open_guard_dir();
    guard_replacement replacement;
    int loaded = dir >= 0 ? load_replacement_reconciled(dir, &replacement) : -1;
    int valid = loaded == 1 && replacement.phase == GUARD_REPLACEMENT_REQUESTED &&
        replacement_boot_current(&replacement) && replacement_old_caller_exact(&replacement) == 0;
    int stored = GUARD_PUBLISH_FAILED;
    /* The lease is already exported before opening the directory or publishing GRANTED. */
    if (valid) {
        replacement.phase = GUARD_REPLACEMENT_GRANTED;
        replacement.generation++;
        stored = store_replacement_at(dir, &replacement);
    }
    int tmp_present = stored == GUARD_PUBLISH_INDETERMINATE && dir >= 0 &&
        known_file_present(dir, GUARD_REPLACEMENT_TMP) != 0;
    if (stored == GUARD_PUBLISH_COMMITTED) snprintf(nonce, 65, "%s", replacement.nonce);
    if (dir >= 0) close(dir);
    pthread_mutex_unlock(&guard_lock);
    if (stored == GUARD_PUBLISH_COMMITTED) return GUARD_REPLACEMENT_READY;
    /* A failed publication or a post-rename dir-sync failure (where .replacement.v1.tmp is
     * already gone and GRANTED sits on disk) aborts REQUESTED/GRANTED and returns NONE only when
     * the fence is durably removed; a failed abort or pre-rename synced temp returns HOLD so the
     * supervisor never respawns a worker over an abandoned fence. */
    if (valid && (stored == GUARD_PUBLISH_FAILED ||
                  (stored == GUARD_PUBLISH_INDETERMINATE && !tmp_present)))
        return guard_maintenance_replacement_parent_abort(replacement.nonce) == 0
            ? GUARD_REPLACEMENT_NONE : GUARD_REPLACEMENT_HOLD;
    (void)revoke_replacement_lease();
    return loaded == 0 ? GUARD_REPLACEMENT_NONE : GUARD_REPLACEMENT_HOLD;
}

int guard_maintenance_replacement_export_lease(void) {
    if (!guard_maintenance_supervisor_authoritative() || guard_owner_fd < 0 ||
        TEST_FAULT(GUARD_TEST_FAULT_REPLACEMENT_EXPORT_LEASE)) return -1;
    struct stat owner, exported;
    if (fstat(guard_owner_fd, &owner) != 0 || !S_ISREG(owner.st_mode) ||
        owner.st_uid != geteuid() || owner.st_nlink != 1) return -1;
    /* FD3 can be /dev/null inherited from su. dup2 closes that local descriptor while the
     * authoritative open file description retains the lock without an ownership gap. */
    if (dup2(guard_owner_fd, GUARD_REPLACEMENT_LEASE_FD) < 0 ||
        fstat(GUARD_REPLACEMENT_LEASE_FD, &exported) != 0 ||
        owner.st_dev != exported.st_dev || owner.st_ino != exported.st_ino) return -1;
    int flags = fcntl(GUARD_REPLACEMENT_LEASE_FD, F_GETFD, 0);
    return flags >= 0 && fcntl(GUARD_REPLACEMENT_LEASE_FD, F_SETFD,
        flags & ~FD_CLOEXEC) == 0 ? 0 : -1;
}

int guard_maintenance_replacement_parent_abort(const char nonce[65]) {
    if (!guard_maintenance_supervisor_authoritative() || !nonce || !lower_hex_64(nonce)) return -1;
    pthread_mutex_lock(&guard_lock);
    int dir = open_guard_dir();
    guard_replacement replacement;
    int loaded = dir >= 0 ? load_replacement_reconciled(dir, &replacement) : -1;
    int safe = loaded == 1 && strcmp(replacement.nonce, nonce) == 0 &&
        (replacement.phase == GUARD_REPLACEMENT_REQUESTED ||
         replacement.phase == GUARD_REPLACEMENT_GRANTED) &&
        replacement_boot_current(&replacement) && replacement_old_caller_exact(&replacement) == 0;
    int removed = 0;
    if (safe) {
        guard_empty_sync_mark_pending();
        removed = unlinkat(dir, GUARD_REPLACEMENT, 0) == 0 && fsync(dir) == 0;
        if (removed) guard_empty_sync_clear_durable();
    }
    if (dir >= 0) close(dir);
    int revoked = revoke_replacement_lease() == 0;
    pthread_mutex_unlock(&guard_lock);
    return removed && revoked ? 0 : -1;
}

static int adopt_replacement_lease(const char nonce[65], guard_replacement *replacement,
                                   int *guard_dir) {
#ifndef HAPANELD_TEST_SKIP_SELF_BINDING
    if (geteuid() != 0) return -1;
#endif
    if (!nonce || !lower_hex_64(nonce)) return -1;
    int dir = open_guard_dir();
    int owner = dir >= 0 ? openat(dir, GUARD_OWNER_LOCK,
        O_RDWR | O_NOFOLLOW | O_CLOEXEC) : -1;
    struct stat lease_st, owner_st;
    int valid = dir >= 0 && owner >= 0 &&
        fstat(GUARD_REPLACEMENT_LEASE_FD, &lease_st) == 0 &&
        fstat(owner, &owner_st) == 0 && S_ISREG(lease_st.st_mode) &&
        lease_st.st_uid == geteuid() && lease_st.st_nlink == 1 &&
        (lease_st.st_mode & 0777) == 0600 && lease_st.st_dev == owner_st.st_dev &&
        lease_st.st_ino == owner_st.st_ino &&
        flock(GUARD_REPLACEMENT_LEASE_FD, LOCK_EX | LOCK_NB) == 0 &&
        load_replacement_reconciled(dir, replacement) == 1 &&
        strcmp(replacement->nonce, nonce) == 0 && replacement_boot_current(replacement);
    if (owner >= 0) close(owner);
    if (!valid) {
        if (dir >= 0) close(dir);
        return -1;
    }
    if (guard_owner_fd >= 0 && guard_owner_fd != GUARD_REPLACEMENT_LEASE_FD) close(guard_owner_fd);
    guard_owner_fd = GUARD_REPLACEMENT_LEASE_FD;
    *guard_dir = dir;
    return 0;
}

static int copy_app_helper_at(int parent, const char *source_name,
                              const char *temporary_name, uint64_t bytes,
                              const char *sha) {
    if (remove_fixed_nondir(parent, temporary_name) != 0) return -1;
    int source = openat(parent, source_name, O_RDONLY | O_NOFOLLOW | O_CLOEXEC);
    int output = openat(parent, temporary_name,
        O_WRONLY | O_CREAT | O_EXCL | O_NOFOLLOW | O_CLOEXEC, 0700);
    uint64_t remaining = bytes;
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
    char actual[65];
    hapaneld_sha256_final(&hash, digest);
    hapaneld_sha256_hex(digest, actual);
    int durable = copied && remaining == 0 && strcmp(actual, sha) == 0 &&
        fchmod(output, 0700) == 0 && fsync(output) == 0;
    if (source >= 0) close(source);
    if (output >= 0 && close(output) != 0) durable = 0;
    if (!durable) {
        (void)remove_fixed_nondir(parent, temporary_name);
        return -1;
    }
    return 0;
}

int guard_maintenance_replacement_stage_app(const char nonce[65]) {
    guard_replacement replacement;
    int dir = -1;
    if (adopt_replacement_lease(nonce, &replacement, &dir) != 0 ||
        replacement.phase != GUARD_REPLACEMENT_GRANTED ||
        replacement_request_topology_exact(&replacement) != 0) {
        if (dir >= 0) close(dir);
        return -1;
    }
    int parent = open_app_helper_parent();
    int staged_self = parent >= 0;
#ifndef HAPANELD_TEST_SKIP_SELF_BINDING
    struct stat self_st, staged_st;
    staged_self = staged_self && stat("/proc/self/exe", &self_st) == 0 &&
        fstatat(parent, GUARD_APP_HELPER_STAGE, &staged_st, AT_SYMLINK_NOFOLLOW) == 0 &&
        self_st.st_dev == staged_st.st_dev && self_st.st_ino == staged_st.st_ino;
#endif
    staged_self = staged_self && strcmp(helper_build_id(), replacement.new_build) == 0;
    if (!staged_self || known_file_present(parent, GUARD_APP_HELPER_PREVIOUS) != 0 ||
        copy_app_helper_at(parent, GUARD_APP_HELPER_LIVE,
            GUARD_APP_HELPER_PREVIOUS_TMP, replacement.old_bytes,
            replacement.old_sha) != 0 ||
        renameat(parent, GUARD_APP_HELPER_PREVIOUS_TMP,
                 parent, GUARD_APP_HELPER_PREVIOUS) != 0 || fsync(parent) != 0) {
        if (parent >= 0) close(parent);
        close(dir);
        return -1;
    }
    uint64_t backup_bytes = 0, backup_dev = 0, backup_ino = 0;
    char backup_sha[65];
    int backup_exact = parent >= 0 && app_helper_identity_at(parent,
        GUARD_APP_HELPER_PREVIOUS, &backup_bytes, backup_sha,
        &backup_dev, &backup_ino) == 0 && backup_bytes == replacement.old_bytes &&
        strcmp(backup_sha, replacement.old_sha) == 0;
    if (!staged_self || !backup_exact || TEST_FAULT(GUARD_TEST_FAULT_REPLACEMENT_AFTER_BACKUP)) {
        if (parent >= 0) close(parent);
        close(dir);
        return -1;
    }
    replacement.phase = GUARD_REPLACEMENT_BACKUP_DURABLE;
    replacement.generation++;
    if (store_replacement_at(dir, &replacement) != GUARD_PUBLISH_COMMITTED ||
        renameat(parent, GUARD_APP_HELPER_STAGE, parent, GUARD_APP_HELPER_LIVE) != 0 ||
        fsync(parent) != 0 ||
        app_helper_identity_matches(parent, GUARD_APP_HELPER_LIVE,
            replacement.new_bytes, replacement.new_sha,
            replacement.new_dev, replacement.new_ino) != 0 ||
        TEST_FAULT(GUARD_TEST_FAULT_REPLACEMENT_AFTER_SWAP)) {
        close(parent);
        close(dir);
        return -1;
    }
    replacement.phase = GUARD_REPLACEMENT_SWAPPED;
    replacement.generation++;
    int stored = store_replacement_at(dir, &replacement);
    close(parent);
    close(dir);
    return stored == GUARD_PUBLISH_COMMITTED ? 0 : -1;
}

int guard_maintenance_replacement_supervisor_adopt_app(const char nonce[65]) {
    guard_replacement replacement;
    int dir = -1;
    if (adopt_replacement_lease(nonce, &replacement, &dir) != 0 ||
        replacement.phase != GUARD_REPLACEMENT_SWAPPED ||
        strcmp(helper_build_id(), replacement.new_build) != 0) {
        if (dir >= 0) close(dir);
        return -1;
    }
    int parent = open_app_helper_parent();
    uint64_t previous_bytes = 0, previous_dev = 0, previous_ino = 0;
    char previous_sha[65];
    int exact = parent >= 0 && app_helper_identity_matches(parent, GUARD_APP_HELPER_LIVE,
            replacement.new_bytes, replacement.new_sha,
            replacement.new_dev, replacement.new_ino) == 0 &&
        app_helper_identity_at(parent, GUARD_APP_HELPER_PREVIOUS,
            &previous_bytes, previous_sha, &previous_dev, &previous_ino) == 0 &&
        previous_bytes == replacement.old_bytes && strcmp(previous_sha, replacement.old_sha) == 0;
#ifndef HAPANELD_TEST
    struct stat self_st, live_st;
    exact = exact && stat("/proc/self/exe", &self_st) == 0 &&
        fstatat(parent, GUARD_APP_HELPER_LIVE, &live_st, AT_SYMLINK_NOFOLLOW) == 0 &&
        self_st.st_dev == live_st.st_dev && self_st.st_ino == live_st.st_ino;
#endif
    if (parent >= 0) close(parent);
    if (!exact) {
        close(dir);
        return -1;
    }
    int flags = fcntl(GUARD_REPLACEMENT_LEASE_FD, F_GETFD, 0);
    if (flags < 0 || fcntl(GUARD_REPLACEMENT_LEASE_FD, F_SETFD,
                           flags | FD_CLOEXEC) != 0 ||
        guard_empty_sync_ensure_shared() != 0) {
        close(dir);
        return -1;
    }
    guard_initialized = 0;
    close(dir);
    return 0;
}

int guard_maintenance_replacement_worker_commit_app(const char nonce[65]) {
    if ((!guard_maintenance_supervised() && !guard_maintenance_supervisor_authoritative()) ||
        !nonce || !lower_hex_64(nonce)) return -1;
    pthread_mutex_lock(&guard_lock);
    int dir = open_guard_dir();
    guard_replacement replacement;
    int loaded = dir >= 0 ? load_replacement_reconciled(dir, &replacement) : -1;
    int parent = open_app_helper_parent();
    int previous_present = parent >= 0
        ? known_file_present(parent, GUARD_APP_HELPER_PREVIOUS) : -1;
    if (loaded == 0 && previous_present == 0 && dir >= 0 && empty_inventory_safe(dir)) {
        int synced = !guard_empty_sync_is_pending() || fsync(dir) == 0;
        if (synced) guard_empty_sync_clear_durable();
        guard_initialized = synced;
        if (parent >= 0) close(parent);
        close(dir);
        pthread_mutex_unlock(&guard_lock);
        return synced ? 0 : -1;
    }
    if (loaded == 1 && previous_present == 0 && parent >= 0 &&
        replacement.phase == GUARD_REPLACEMENT_SWAPPED &&
        strcmp(replacement.nonce, nonce) == 0 && replacement_boot_current(&replacement) &&
        strcmp(helper_build_id(), replacement.new_build) == 0 &&
        app_helper_identity_matches(parent, GUARD_APP_HELPER_LIVE,
            replacement.new_bytes, replacement.new_sha,
            replacement.new_dev, replacement.new_ino) == 0) {
        guard_empty_sync_mark_pending();
        int resumed = unlinkat(dir, GUARD_REPLACEMENT, 0) == 0 && fsync(dir) == 0;
        if (resumed) guard_empty_sync_clear_durable();
        close(parent);
        close(dir);
        guard_initialized = resumed;
        pthread_mutex_unlock(&guard_lock);
        return resumed ? 0 : -1;
    }
    uint64_t previous_bytes = 0, previous_dev = 0, previous_ino = 0;
    char previous_sha[65];
    int exact = loaded == 1 && parent >= 0 &&
        replacement.phase == GUARD_REPLACEMENT_SWAPPED &&
        strcmp(replacement.nonce, nonce) == 0 && replacement_boot_current(&replacement) &&
        strcmp(helper_build_id(), replacement.new_build) == 0 &&
        app_helper_identity_matches(parent, GUARD_APP_HELPER_LIVE,
            replacement.new_bytes, replacement.new_sha,
            replacement.new_dev, replacement.new_ino) == 0 &&
        app_helper_identity_at(parent, GUARD_APP_HELPER_PREVIOUS,
            &previous_bytes, previous_sha, &previous_dev, &previous_ino) == 0 &&
        previous_bytes == replacement.old_bytes && strcmp(previous_sha, replacement.old_sha) == 0;
    int committed = exact && unlinkat(parent, GUARD_APP_HELPER_PREVIOUS, 0) == 0 &&
        fsync(parent) == 0;
    if (committed) {
        guard_empty_sync_mark_pending();
        committed = unlinkat(dir, GUARD_REPLACEMENT, 0) == 0 && fsync(dir) == 0;
        if (committed) guard_empty_sync_clear_durable();
    }
    if (parent >= 0) close(parent);
    if (dir >= 0) close(dir);
    guard_initialized = committed;
    pthread_mutex_unlock(&guard_lock);
    return committed ? 0 : -1;
}

int guard_connect_socket_bounded(const struct sockaddr_un *address, socklen_t len, unsigned timeout_ms) {
    struct timespec ts;
    if (clock_gettime(CLOCK_MONOTONIC, &ts) != 0) return -1;
    uint64_t deadline = (uint64_t)ts.tv_sec * 1000ULL + (uint64_t)ts.tv_nsec / 1000000ULL + timeout_ms;
    int fd = socket(AF_UNIX, SOCK_STREAM | SOCK_NONBLOCK | SOCK_CLOEXEC, 0);
    if (fd < 0) return -1;
    for (;;) {
        if (clock_gettime(CLOCK_MONOTONIC, &ts) != 0) { close(fd); return -1; }
        uint64_t now = (uint64_t)ts.tv_sec * 1000ULL + (uint64_t)ts.tv_nsec / 1000000ULL;
        if (now >= deadline) { close(fd); errno = ETIMEDOUT; return -1; }
        if (connect(fd, (const struct sockaddr *)address, len) == 0) return fd;
        int err = errno;
        if (err == EINTR) continue;
        if (err == EAGAIN) {
            /* On Linux, AF_UNIX SOCK_NONBLOCK connect() returns EAGAIN without initiating an
             * async handshake when the listen backlog is full. Retry connect() under the shared
             * monotonic deadline so a transiently full backlog succeeds once accepted. */
            if (clock_gettime(CLOCK_MONOTONIC, &ts) != 0) { close(fd); return -1; }
            now = (uint64_t)ts.tv_sec * 1000ULL + (uint64_t)ts.tv_nsec / 1000000ULL;
            if (now >= deadline) { close(fd); errno = ETIMEDOUT; return -1; }
            uint64_t rem = deadline - now;
            usleep((useconds_t)((rem < 10ULL ? rem : 10ULL) * 1000ULL));
            continue;
        }
        if (err != EINPROGRESS) { close(fd); errno = err; return -1; }
        for (;;) {
            if (clock_gettime(CLOCK_MONOTONIC, &ts) != 0) { close(fd); return -1; }
            now = (uint64_t)ts.tv_sec * 1000ULL + (uint64_t)ts.tv_nsec / 1000000ULL;
            if (now >= deadline) { close(fd); errno = ETIMEDOUT; return -1; }
            struct pollfd event = { .fd = fd, .events = POLLOUT };
            int ready = poll(&event, 1, (int)(deadline - now));
            if (ready < 0 && errno == EINTR) continue;
            if (ready <= 0) { close(fd); errno = ETIMEDOUT; return -1; }
            int sock_err = 0;
            socklen_t err_len = sizeof sock_err;
            if (getsockopt(fd, SOL_SOCKET, SO_ERROR, &sock_err, &err_len) != 0 || sock_err != 0) {
                close(fd);
                errno = sock_err ? sock_err : EIO;
                return -1;
            }
            return fd;
        }
    }
}

int guard_flock_dir_briefly(int dir) {
    for (unsigned attempt = 0; attempt < 20; attempt++) {
        if (flock(dir, LOCK_EX | LOCK_NB) == 0) return 0;
        if (errno != EWOULDBLOCK && errno != EAGAIN) return -1;
        usleep(10000);
    }
    return -1;
}

int guard_previous_tmp_safe(int parent, uint64_t max_bytes) {
    struct stat st;
    return fstatat(parent, GUARD_APP_HELPER_PREVIOUS_TMP, &st, AT_SYMLINK_NOFOLLOW) == 0 &&
        S_ISREG(st.st_mode) && st.st_uid == 0 && st.st_gid == 0 && st.st_nlink == 1 &&
        (st.st_mode & 07777) == 0700 && (uint64_t)st.st_size <= max_bytes;
}

static int guard_previous_helper_exact_strict(int parent, const guard_replacement *replacement) {
    int fd = openat(parent, GUARD_APP_HELPER_PREVIOUS, O_RDONLY | O_NONBLOCK | O_NOFOLLOW | O_CLOEXEC);
    struct stat before, after, named;
    char actual[65];
    int exact = fd >= 0 && fstat(fd, &before) == 0 && S_ISREG(before.st_mode) &&
        before.st_uid == 0 && before.st_gid == 0 && before.st_nlink == 1 &&
        (before.st_mode & 07777) == 0700 && replacement->old_bytes > 0 &&
        replacement->old_bytes <= GUARD_REPLACEMENT_MAX_BINARY_BYTES &&
        (uint64_t)before.st_size == replacement->old_bytes &&
        hapaneld_sha256_fd(fd, replacement->old_bytes, actual) == 0 &&
        strcmp(actual, replacement->old_sha) == 0 &&
        fstat(fd, &after) == 0 &&
        fstatat(parent, GUARD_APP_HELPER_PREVIOUS, &named, AT_SYMLINK_NOFOLLOW) == 0 &&
        stat_identity_unchanged_strict(&before, &after) &&
        stat_identity_unchanged_strict(&before, &named);
    if (fd >= 0) close(fd);
    return exact;
}

int guard_prior_boot_topology_exact(int parent, const guard_replacement *replacement,
        int *old_live_out, int *new_live_out, int *exact_stage_out, int *stage_out,
        int *previous_out, int *exact_previous_out, int *previous_tmp_out) {
    if (parent < 0 || !replacement) return 0;
    int previous = known_file_present(parent, GUARD_APP_HELPER_PREVIOUS);
    int previous_tmp = known_file_present(parent, GUARD_APP_HELPER_PREVIOUS_TMP);
    int stage = known_file_present(parent, GUARD_APP_HELPER_STAGE);
    int old_live = stale_helper_identity_exact(parent, GUARD_APP_HELPER_LIVE,
        replacement->old_bytes, replacement->old_sha,
        replacement->old_dev, replacement->old_ino);
    int new_live = stale_helper_identity_exact(parent, GUARD_APP_HELPER_LIVE,
        replacement->new_bytes, replacement->new_sha,
        replacement->new_dev, replacement->new_ino);
    int exact_stage = stage == 1 && stale_helper_identity_exact(parent, GUARD_APP_HELPER_STAGE,
        replacement->new_bytes, replacement->new_sha,
        replacement->new_dev, replacement->new_ino);
    int exact_previous = previous == 1 && guard_previous_helper_exact_strict(parent, replacement);
    int safe_previous_tmp = previous_tmp == 0 ||
        (previous_tmp == 1 && guard_previous_tmp_safe(parent, replacement->old_bytes));
    if (old_live_out) *old_live_out = old_live;
    if (new_live_out) *new_live_out = new_live;
    if (exact_stage_out) *exact_stage_out = exact_stage;
    if (stage_out) *stage_out = stage;
    if (previous_out) *previous_out = previous;
    if (exact_previous_out) *exact_previous_out = exact_previous;
    if (previous_tmp_out) *previous_tmp_out = previous_tmp;
    int pre_swap = ((replacement->phase == GUARD_REPLACEMENT_GRANTED &&
                     (previous == 1 || previous_tmp == 1)) ||
                    replacement->phase == GUARD_REPLACEMENT_BACKUP_DURABLE) &&
        old_live && exact_stage && (previous == 0 || exact_previous) && safe_previous_tmp;
    int post_swap = (replacement->phase == GUARD_REPLACEMENT_BACKUP_DURABLE ||
                     replacement->phase == GUARD_REPLACEMENT_SWAPPED) &&
        new_live && stage == 0 && (previous == 0 || exact_previous) && safe_previous_tmp;
    return pre_swap || post_swap;
}

int guard_reconcile_prior_boot_replacement_at(int parent, int dir, guard_replacement *replacement,
        int old_live, int new_live, int exact_stage, int stage, int previous, int exact_previous,
        int previous_tmp, int respect_stale_faults) {
    int safe_previous_tmp = previous_tmp == 0 ||
        (previous_tmp == 1 && guard_previous_tmp_safe(parent, replacement->old_bytes));
    int pre_swap = ((replacement->phase == GUARD_REPLACEMENT_GRANTED &&
                     (previous == 1 || previous_tmp == 1)) ||
                    replacement->phase == GUARD_REPLACEMENT_BACKUP_DURABLE) &&
        old_live && exact_stage && (previous == 0 || exact_previous) && safe_previous_tmp;
    int post_swap = (replacement->phase == GUARD_REPLACEMENT_BACKUP_DURABLE ||
                     replacement->phase == GUARD_REPLACEMENT_SWAPPED) &&
        new_live && stage == 0 && (previous == 0 || exact_previous) && safe_previous_tmp;
    if (!pre_swap && !post_swap) return -1;
    /* Promote prior-boot GRANTED with backup artifacts to BACKUP_DURABLE before unlinking them so
     * a crash after backup removal remains restartable through normal supervisor startup. */
    if (replacement->phase == GUARD_REPLACEMENT_GRANTED) {
        replacement->phase = GUARD_REPLACEMENT_BACKUP_DURABLE;
        replacement->generation++;
        if (store_replacement_at(dir, replacement) != GUARD_PUBLISH_COMMITTED) return -1;
    }
    /* Always fsync(dir) before unlinking backups so retries after a post-rename dir-sync failure
     * still commit BACKUP_DURABLE/SWAPPED durably ahead of backup deletion. */
    if (fsync(dir) != 0) return -1;
    if (previous_tmp == 1 && unlinkat(parent, GUARD_APP_HELPER_PREVIOUS_TMP, 0) != 0) return -1;
    if (previous == 1 && unlinkat(parent, GUARD_APP_HELPER_PREVIOUS, 0) != 0) return -1;
    /* Always fsync(parent) before removing the journal so retries after a failed parent sync
     * still preserve backup-unlink durability ahead of journal deletion. */
    if (fsync(parent) != 0) return -1;
    if (!respect_stale_faults && TEST_FAULT(GUARD_TEST_FAULT_REPLACEMENT_ABORT_AFTER_PREVIOUS))
        return -1;
    if (respect_stale_faults && TEST_FAULT(GUARD_TEST_FAULT_STALE_REPLACEMENT_UNLINK)) return -1;
    guard_empty_sync_mark_pending();
    if (unlinkat(dir, GUARD_REPLACEMENT, 0) != 0) return -1;
    if (respect_stale_faults && TEST_FAULT(GUARD_TEST_FAULT_STALE_REPLACEMENT_DIR_SYNC)) return -1;
    if (fsync(dir) != 0) return -1;
    guard_empty_sync_clear_durable();
    return 0;
}

int guard_reconcile_prior_boot_stale_at(int parent, int dir, guard_replacement *replacement,
        const struct stat *journal, const char *boot) {
    char current_boot[65];
    struct stat journal_after;
    int old_live = 0, new_live = 0, exact_stage = 0, stage = -1, previous = -1, exact_prev = 0, prev_tmp = -1;
    if (current_boot_nonce(current_boot) != 0 || strcmp(boot, current_boot) != 0 ||
        strcmp(current_boot, replacement->boot) == 0 ||
        !stale_owner_metadata_safe(dir) || !stale_replacement_namespace_exact(dir) ||
        fstatat(dir, GUARD_REPLACEMENT, &journal_after, AT_SYMLINK_NOFOLLOW) != 0 ||
        !stat_identity_unchanged_strict(journal, &journal_after) ||
        !guard_prior_boot_topology_exact(parent, replacement, &old_live, &new_live,
            &exact_stage, &stage, &previous, &exact_prev, &prev_tmp)) return -1;
    return guard_reconcile_prior_boot_replacement_at(parent, dir, replacement, old_live,
        new_live, exact_stage, stage, previous, exact_prev, prev_tmp, 1);
}

static int stale_replacement_namespace_with_tmp(int dir) {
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
            strcmp(entry->d_name, GUARD_REPLACEMENT) != 0 &&
            strcmp(entry->d_name, GUARD_REPLACEMENT_TMP) != 0)) { exact = 0; break; }
        errno = 0;
    }
    if (errno != 0) exact = 0;
    closedir(stream);
    return exact;
}

static int stale_replacement_read_name(int dir, const char *name, guard_replacement *replacement) {
    int fd = openat(dir, name, O_RDONLY | O_NONBLOCK | O_NOFOLLOW | O_CLOEXEC);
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
        fstatat(dir, name, &named, AT_SYMLINK_NOFOLLOW) == 0 &&
        stat_identity_unchanged_strict(&before, &after) &&
        stat_identity_unchanged_strict(&before, &named) &&
        deserialize_replacement(bytes, used, replacement) == 0;
    if (fd >= 0) close(fd);
    return exact;
}

/* Reconcile a valid synced .replacement.v1.tmp left across a reboot before retiring the promoted
 * journal. Same-boot temps and corrupt/foreign temps stay in HOLD. */
int guard_reconcile_prior_boot_stale_tmp_at(int parent, int dir) {
    char boot[65];
    guard_replacement tmp_rec, cur_rec, replacement;
    if (current_boot_nonce(boot) != 0 || known_file_present(dir, GUARD_OWNER_LOCK) != 1 ||
        !stale_owner_metadata_safe(dir) || !stale_replacement_namespace_with_tmp(dir) ||
        !stale_replacement_read_name(dir, GUARD_REPLACEMENT_TMP, &tmp_rec) ||
        strcmp(boot, tmp_rec.boot) == 0) return -1;
    int final_present = known_file_present(dir, GUARD_REPLACEMENT);
    if (final_present < 0 || (final_present == 1 &&
        (!stale_replacement_read_name(dir, GUARD_REPLACEMENT, &cur_rec) ||
         strcmp(boot, cur_rec.boot) == 0))) return -1;
    if (acquire_owner_lock(dir) != 0 || !retirement_owner_lock_exact(dir)) return -1;
    if (load_replacement_reconciled(dir, &replacement) != 1 ||
        strcmp(boot, replacement.boot) == 0 || !stale_replacement_namespace_exact(dir)) return -1;
    struct stat journal;
    if (fstatat(dir, GUARD_REPLACEMENT, &journal, AT_SYMLINK_NOFOLLOW) != 0 ||
        !S_ISREG(journal.st_mode) || journal.st_uid != 0 || journal.st_gid != 0 ||
        (journal.st_mode & 07777) != 0600 || journal.st_nlink != 1) return -1;
    int clean_pre = ((replacement.phase == GUARD_REPLACEMENT_REQUESTED && replacement.generation == 1) ||
        (replacement.phase == GUARD_REPLACEMENT_GRANTED && replacement.generation == 2)) &&
        known_file_present(parent, GUARD_APP_HELPER_PREVIOUS) == 0 &&
        known_file_present(parent, GUARD_APP_HELPER_PREVIOUS_TMP) == 0 &&
        stale_helper_identity_exact(parent, GUARD_APP_HELPER_LIVE, replacement.old_bytes,
            replacement.old_sha, replacement.old_dev, replacement.old_ino) &&
        stale_helper_identity_exact(parent, GUARD_APP_HELPER_STAGE, replacement.new_bytes,
            replacement.new_sha, replacement.new_dev, replacement.new_ino);
    if (clean_pre) {
        if (!stale_replacement_custody_exact(parent, dir, &replacement, &journal, boot)) return -1;
        if (TEST_FAULT(GUARD_TEST_FAULT_STALE_REPLACEMENT_UNLINK)) return -1;
        guard_empty_sync_mark_pending();
        if (unlinkat(dir, GUARD_REPLACEMENT, 0) != 0 ||
            TEST_FAULT(GUARD_TEST_FAULT_STALE_REPLACEMENT_DIR_SYNC) || fsync(dir) != 0)
            return -1;
        guard_empty_sync_clear_durable();
        return 0;
    }
    return guard_reconcile_prior_boot_stale_at(parent, dir, &replacement, &journal, boot);
}
