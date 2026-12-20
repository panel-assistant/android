// The helper transaction lock (/dev/.hapaneld-helper-transaction.lock): a directory holding its owner's
// pid, shared with the app's root shell writers. Split out of guard_maintenance.c.
#define _GNU_SOURCE
#include "guard_maintenance_internal.h"
#include <sys/file.h>

static int helper_transaction_lock_namespace_exact(int dir) {
    int duplicate = openat(dir, ".", O_RDONLY | O_DIRECTORY | O_NOFOLLOW | O_CLOEXEC);
    if (duplicate < 0) return 0;
    DIR *stream = fdopendir(duplicate);
    if (!stream) { close(duplicate); return 0; }
    int exact = 1;
    errno = 0;
    for (struct dirent *entry = readdir(stream); entry; entry = readdir(stream)) {
        if (strcmp(entry->d_name, ".") == 0 || strcmp(entry->d_name, "..") == 0 ||
            strcmp(entry->d_name, HELPER_TRANSACTION_LOCK_PID) == 0) {
            errno = 0;
            continue;
        }
        exact = 0;
        break;
    }
    if (errno != 0) exact = 0;
    closedir(stream);
    return exact;
}

static int helper_transaction_lock_dir_exact(int parent, int dir, struct stat *snapshot) {
    struct stat held, named;
    int exact = fstat(dir, &held) == 0 &&
        fstatat(parent, HELPER_TRANSACTION_LOCK_NAME, &named, AT_SYMLINK_NOFOLLOW) == 0 &&
        S_ISDIR(held.st_mode) && held.st_uid == geteuid() && held.st_gid == getegid() &&
        (held.st_mode & (S_IWGRP | S_IWOTH)) == 0 &&
        stat_identity_unchanged_strict(&held, &named);
    if (exact && snapshot) *snapshot = held;
    return exact;
}

static int helper_transaction_lock_pid_exact(int dir, pid_t *holder,
                                             struct stat *snapshot) {
    int fd = openat(dir, HELPER_TRANSACTION_LOCK_PID,
        O_RDONLY | O_NOFOLLOW | O_CLOEXEC);
    struct stat before, after, named;
    char record[32];
    int exact = fd >= 0 && fstat(fd, &before) == 0 && S_ISREG(before.st_mode) &&
        before.st_uid == geteuid() && before.st_gid == getegid() && before.st_nlink == 1 &&
        (before.st_mode & (S_IWGRP | S_IWOTH)) == 0 && before.st_size >= 2 &&
        before.st_size < (off_t)sizeof record;
    size_t used = 0;
    while (exact && used < (size_t)before.st_size) {
        ssize_t count = read(fd, record + used, (size_t)before.st_size - used);
        if (count < 0 && errno == EINTR) continue;
        if (count <= 0) { exact = 0; break; }
        used += (size_t)count;
    }
    unsigned char extra;
    ssize_t extra_count = -1;
    if (exact) {
        do extra_count = read(fd, &extra, 1); while (extra_count < 0 && errno == EINTR);
        exact = extra_count == 0 && fstat(fd, &after) == 0 &&
            fstatat(dir, HELPER_TRANSACTION_LOCK_PID, &named, AT_SYMLINK_NOFOLLOW) == 0 &&
            stat_identity_unchanged_strict(&before, &after) &&
            stat_identity_unchanged_strict(&before, &named);
    }
    if (fd >= 0) close(fd);
    if (!exact || used < 2 || record[used - 1] != '\n') return -1;
    record[used - 1] = '\0';
    uint64_t parsed = 0;
    if (parse_u64(record, 2, INT_MAX, &parsed) != 0) return -1;
    if (holder) *holder = (pid_t)parsed;
    if (snapshot) *snapshot = before;
    return 0;
}

static int open_helper_transaction_lock_parent(void) {
    int parent = open(HELPER_TRANSACTION_LOCK_PARENT,
        O_RDONLY | O_DIRECTORY | O_NOFOLLOW | O_CLOEXEC);
    struct stat st;
    int exact = parent >= 0 && fstat(parent, &st) == 0 && S_ISDIR(st.st_mode) &&
        st.st_uid == geteuid() && st.st_gid == getegid() &&
        ((st.st_mode & (S_IWGRP | S_IWOTH)) == 0 || (st.st_mode & S_ISVTX) != 0);
    if (!exact && parent >= 0) { close(parent); parent = -1; }
    return parent;
}

static int write_helper_transaction_lock_pid(int dir, struct stat *snapshot) {
    int fd = openat(dir, HELPER_TRANSACTION_LOCK_PID,
        O_WRONLY | O_CREAT | O_EXCL | O_NOFOLLOW | O_CLOEXEC, 0600);
    char record[32];
    int length = snprintf(record, sizeof record, "%ld\n", (long)getpid());
    int exact = fd >= 0 && length > 1 && (size_t)length < sizeof record &&
        fchmod(fd, 0600) == 0;
    size_t used = 0;
    while (exact && used < (size_t)length) {
        ssize_t count = write(fd, record + used, (size_t)length - used);
        if (count < 0 && errno == EINTR) continue;
        if (count <= 0) { exact = 0; break; }
        used += (size_t)count;
    }
    if (fd >= 0 && close(fd) != 0) exact = 0;
    pid_t holder = -1;
    return exact && helper_transaction_lock_pid_exact(dir, &holder, snapshot) == 0 &&
        holder == getpid() ? 0 : -1;
}

static void close_helper_transaction_lock(helper_transaction_lock *lock) {
    if (lock->dir >= 0) close(lock->dir);
    if (lock->parent >= 0) close(lock->parent);
    lock->dir = -1;
    lock->parent = -1;
}

int release_helper_transaction_lock(helper_transaction_lock *lock) {
    struct stat dir_stat, pid_stat;
    pid_t holder = -1;
    int exact = lock && lock->parent >= 0 && lock->dir >= 0 &&
        helper_transaction_lock_dir_exact(lock->parent, lock->dir, &dir_stat) &&
        stat_identity_unchanged_strict(&lock->dir_stat, &dir_stat) &&
        helper_transaction_lock_namespace_exact(lock->dir) &&
        helper_transaction_lock_pid_exact(lock->dir, &holder, &pid_stat) == 0 &&
        holder == getpid() && stat_identity_unchanged_strict(&lock->pid_stat, &pid_stat);
    int removed = exact && unlinkat(lock->dir, HELPER_TRANSACTION_LOCK_PID, 0) == 0 &&
        unlinkat(lock->parent, HELPER_TRANSACTION_LOCK_NAME, AT_REMOVEDIR) == 0;
    close_helper_transaction_lock(lock);
    return removed ? 0 : -1;
}

static int create_helper_transaction_lock(int parent, helper_transaction_lock *lock) {
    if (mkdirat(parent, HELPER_TRANSACTION_LOCK_NAME, 0700) != 0) return -1;
    int dir = openat(parent, HELPER_TRANSACTION_LOCK_NAME,
        O_RDONLY | O_DIRECTORY | O_NOFOLLOW | O_CLOEXEC);
    helper_transaction_lock created = { .parent = parent, .dir = dir };
    int exact = dir >= 0 && helper_transaction_lock_dir_exact(
        parent, dir, NULL) &&
        write_helper_transaction_lock_pid(dir, &created.pid_stat) == 0 &&
        helper_transaction_lock_dir_exact(parent, dir, &created.dir_stat) &&
        helper_transaction_lock_namespace_exact(dir);
    if (!exact) {
        if (dir >= 0) {
            pid_t holder = -1;
            struct stat ignored;
            if (helper_transaction_lock_pid_exact(dir, &holder, &ignored) == 0 &&
                holder == getpid()) (void)unlinkat(dir, HELPER_TRANSACTION_LOCK_PID, 0);
            close(dir);
        }
        (void)unlinkat(parent, HELPER_TRANSACTION_LOCK_NAME, AT_REMOVEDIR);
        return -1;
    }
    *lock = created;
    return 0;
}

/* An empty lock (no pid record, or an empty one) left by a writer killed between its mkdir and its pid
 * write, once older than any transaction may run. Nanoseconds, so the bound is never cut short. */
static int helper_transaction_lock_abandoned(int dir, const struct stat *dir_stat) {
    struct stat pid;
    int empty;
    if (fstatat(dir, HELPER_TRANSACTION_LOCK_PID, &pid, AT_SYMLINK_NOFOLLOW) == 0)
        empty = S_ISREG(pid.st_mode) && pid.st_size == 0 && pid.st_nlink == 1 &&
            pid.st_uid == geteuid() && pid.st_gid == getegid();
    else
        empty = errno == ENOENT;
    struct timespec now;
    if (!empty || clock_gettime(CLOCK_REALTIME, &now) != 0) return 0;
    if (now.tv_sec < dir_stat->st_mtim.tv_sec) return 0;
    uint64_t sec_diff = (uint64_t)(int64_t)now.tv_sec - (uint64_t)(int64_t)dir_stat->st_mtim.tv_sec;
    if (sec_diff > (uint64_t)HELPER_TRANSACTION_LOCK_ABANDONED_SECONDS) return 1;
    if (sec_diff < (uint64_t)HELPER_TRANSACTION_LOCK_ABANDONED_SECONDS) return 0;
    return now.tv_nsec >= dir_stat->st_mtim.tv_nsec;
}

/* Called with the reclaim flock held, which every reclaimer (shell and native) takes, so nothing but the
 * lock's own owner can remove or rebind the name meanwhile; a dead or abandoned lock has no such owner.
 * Reclaims a dead holder's or an abandoned empty lock after re-proving the same lock in the same state. */
static int reclaim_helper_transaction_lock(int parent, helper_transaction_lock *lock) {
    int dir = openat(parent, HELPER_TRANSACTION_LOCK_NAME,
        O_RDONLY | O_DIRECTORY | O_NOFOLLOW | O_CLOEXEC);
    struct stat dir_before, pid_before, dir_after, pid_after;
    pid_t holder = -1, rebound_holder = -1;
    if (dir < 0 || !helper_transaction_lock_dir_exact(parent, dir, &dir_before) ||
        !helper_transaction_lock_namespace_exact(dir)) {
        if (dir >= 0) close(dir);
        return HELPER_TRANSACTION_LOCK_HOLD;
    }
    int recorded = helper_transaction_lock_pid_exact(dir, &holder, &pid_before) == 0;
    errno = 0;
    if (recorded && (kill(holder, 0) == 0 || errno == EPERM)) {
        close(dir);
        return HELPER_TRANSACTION_LOCK_BUSY;
    }
    if (recorded ? errno != ESRCH : !helper_transaction_lock_abandoned(dir, &dir_before)) {
        close(dir);
        return HELPER_TRANSACTION_LOCK_HOLD;
    }
    int same = helper_transaction_lock_dir_exact(parent, dir, &dir_after) &&
        stat_identity_unchanged_strict(&dir_before, &dir_after) &&
        helper_transaction_lock_namespace_exact(dir);
    if (same && recorded) {
        errno = 0;
        same = kill(holder, 0) != 0 && errno == ESRCH &&
            helper_transaction_lock_pid_exact(dir, &rebound_holder, &pid_after) == 0 &&
            holder == rebound_holder && stat_identity_unchanged_strict(&pid_before, &pid_after);
    } else if (same) {
        same = helper_transaction_lock_abandoned(dir, &dir_after);
    }
    int removed = same &&
        (unlinkat(dir, HELPER_TRANSACTION_LOCK_PID, 0) == 0 || (!recorded && errno == ENOENT)) &&
        unlinkat(parent, HELPER_TRANSACTION_LOCK_NAME, AT_REMOVEDIR) == 0;
    close(dir);
    return removed && create_helper_transaction_lock(parent, lock) == 0 ?
        HELPER_TRANSACTION_LOCK_ACQUIRED : HELPER_TRANSACTION_LOCK_HOLD;
}

int acquire_helper_transaction_lock(helper_transaction_lock *lock) {
    memset(lock, 0, sizeof *lock);
    lock->parent = -1;
    lock->dir = -1;
    int parent = open_helper_transaction_lock_parent();
    if (parent < 0) return HELPER_TRANSACTION_LOCK_HOLD;
    if (create_helper_transaction_lock(parent, lock) == 0)
        return HELPER_TRANSACTION_LOCK_ACQUIRED;
    if (errno != EEXIST) {
        close(parent);
        return HELPER_TRANSACTION_LOCK_HOLD;
    }
    /* Another reclaim holding this flock is about to own the lock: busy, as a live holder is. */
    int reclaim = openat(parent, HELPER_TRANSACTION_LOCK_RECLAIM,
        O_RDWR | O_CREAT | O_NOFOLLOW | O_CLOEXEC, 0600);
    struct stat marker;
    int result = reclaim < 0 || fstat(reclaim, &marker) != 0 || !S_ISREG(marker.st_mode) ?
        HELPER_TRANSACTION_LOCK_HOLD :
        flock(reclaim, LOCK_EX | LOCK_NB) != 0 ? HELPER_TRANSACTION_LOCK_BUSY :
        reclaim_helper_transaction_lock(parent, lock);
    if (reclaim >= 0) close(reclaim);
    if (result != HELPER_TRANSACTION_LOCK_ACQUIRED) close(parent);
    return result;
}
