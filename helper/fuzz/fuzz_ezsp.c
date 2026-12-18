// Dedicated sanitizer smoke and libFuzzer target for the zero-flash ASHv2/EZSP router (src/ezsp.c).
//
// Drives the real ASH framing/unstuffing/CRC/randomizer, EZSP v4..v14+ parser, callbacks, scan
// candidate selection, version negotiation, identity/network query, Zigbee 3.0 router join, /proc
// external-holder scan, and all five EZSP wire commands over an isolated in-memory virtual UART.
// No real UART, /proc, GPIO, or worker thread is touched.
#define _GNU_SOURCE
#include <dirent.h>
#include <errno.h>
#include <fcntl.h>
#include <limits.h>
#include <poll.h>
#include <pthread.h>
#include <stdarg.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/file.h>
#include <sys/ioctl.h>
#include <sys/stat.h>
#include <sys/sysmacros.h>
#include <termios.h>
#include <time.h>
#include <unistd.h>

#include "ezsp.h"
#include "util.h"

#define EZSP_FAKE_UART_FD 10000
#define EZSP_FAKE_WAKE_R  10001
#define EZSP_FAKE_WAKE_W  10002
#define EZSP_FAKE_RDEV    makedev(4, 69)

static const char *active_verb = "EZSP";
static char last_reply[1024];
static size_t reply_count;

static void ezsp_violation(const char *rule) {
    fprintf(stderr, "FAIL: fuzz-oracle: %s (verb=%s)\n", rule, active_verb);
    abort(); // libFuzzer saves the input only on crash
}

static void check_single_line(const char *s, const char *rule) {
    size_t len = s ? strlen(s) : 0;
    size_t lines = 0;
    for (size_t i = 0; i < len; i++) {
        unsigned char c = (unsigned char)s[i];
        if (c == '\n') lines++;
        else if (c < 32 || c == 127) lines = 99;
    }
    if (!len || lines != 1 || s[len - 1] != '\n')
        ezsp_violation(rule);
}

int reply(int fd, const char *s) {
    (void)fd;
    check_single_line(s, "ezsp-reply-line");
    snprintf(last_reply, sizeof last_reply, "%s", s);
    reply_count++;
    return 0;
}

// --- Independent wire-level ASH + EZSP TX inspector (zero-flash rule) ----------------------------
static uint8_t tx_ash_buf[512];
static size_t tx_ash_len;
static int tx_ash_esc, tx_ash_discard;
static size_t tx_bytes_written;
static unsigned tx_op_count;

static void tx_inspector_reset(void) {
    tx_ash_len = 0;
    tx_ash_esc = 0;
    tx_ash_discard = 0;
    tx_bytes_written = 0;
    tx_op_count = 0;
}

static uint16_t oracle_crc16(const uint8_t *data, size_t len) {
    uint16_t crc = 0xFFFFu;
    for (size_t i = 0; i < len; i++) {
        crc ^= (uint16_t)data[i] << 8;
        for (int b = 0; b < 8; b++)
            crc = (crc & 0x8000u) ? (uint16_t)((crc << 1) ^ 0x1021u) : (uint16_t)(crc << 1);
    }
    return crc;
}

static void oracle_derandomize(uint8_t *buf, size_t len) {
    uint8_t r = 0x42u;
    for (size_t i = 0; i < len; i++) {
        buf[i] ^= r;
        r = (r & 1u) ? (uint8_t)((r >> 1) ^ 0xB8u) : (uint8_t)(r >> 1);
    }
}

static void tx_inspect_byte(uint8_t b) {
    if (b == 0x11u || b == 0x13u) return;
    if (b == 0x1Au) { tx_ash_len = 0; tx_ash_esc = 0; tx_ash_discard = 0; return; }
    if (b == 0x18u) { tx_ash_discard = 1; tx_ash_esc = 0; return; }
    if (b == 0x7Eu) {
        size_t n = tx_ash_len;
        int bad = tx_ash_discard || tx_ash_esc;
        tx_ash_len = 0; tx_ash_esc = 0; tx_ash_discard = 0;
        if (bad || n < 3u) return;
        uint16_t got = (uint16_t)(((uint16_t)tx_ash_buf[n - 2u] << 8) | tx_ash_buf[n - 1u]);
        if (oracle_crc16(tx_ash_buf, n - 2u) != got) return;
        // ASH DATA frame: bit 7 of control byte is 0.
        if ((tx_ash_buf[0] & 0x80u) == 0u && n >= 6u) {
            size_t pay_len = n - 3u;
            uint8_t pay[512];
            memcpy(pay, tx_ash_buf + 1u, pay_len);
            oracle_derandomize(pay, pay_len);
            // Host->NCP command frame (frameControl bit 7 == 0): forbid 0x008F in both header formats.
            if ((pay[1] & 0x80u) == 0u) {
                if (pay[2] == 0x8Fu || (pay_len >= 5u && pay[2] == 0x01u && pay[3] == 0x8Fu && pay[4] == 0x00u))
                    ezsp_violation("ezsp-zero-flash");
            }
        }
        return;
    }
    if (tx_ash_discard) return;
    if (b == 0x7Du) { tx_ash_esc = 1; return; }
    if (tx_ash_esc) { b ^= 0x20u; tx_ash_esc = 0; }
    if (tx_ash_len < sizeof tx_ash_buf) tx_ash_buf[tx_ash_len++] = b;
    else tx_ash_discard = 1;
}

// --- Virtual UART, virtual clock, and virtual /proc state ----------------------------------------
static const uint8_t *rx_stream;
static size_t rx_stream_len, rx_stream_pos;
static uint64_t fake_now_ms = 10000;
static int uart_open_state;
static unsigned uart_open_attempts;
static int uart_present = 1;
static int uart_is_chr = 1;
static int uart_open_errno;
static int uart_flock_errno;
static int uart_tiocexcl_errno;
static int uart_tty_fail;
static int wake_open_r, wake_open_w;

// Tiny virtual /proc model for ezsp_has_external_holder().
#define MAX_VPROC_DIRS 8
#define MAX_VPROC_ENTRIES 16

typedef struct {
    char name[32];
    int is_chr;
    dev_t rdev;
    int fstat_err;
} vproc_entry_t;

typedef struct {
    int in_use;
    int kind; // 0=proc_root, 1=pid_fd, 2=pid_task, 3=tid_fd
    size_t idx;
    size_t count;
    vproc_entry_t entries[MAX_VPROC_ENTRIES];
    struct dirent cur;
} vproc_dir_t;

static vproc_dir_t vproc_dirs[MAX_VPROC_DIRS];
static int vproc_enabled;
static int vproc_root_err;
static int vproc_fd_err;
static int vproc_task_err;
static size_t vproc_pid_count;
static vproc_entry_t vproc_pids[MAX_VPROC_ENTRIES];
static size_t vproc_fd_count;
static vproc_entry_t vproc_fds[MAX_VPROC_ENTRIES];
static size_t vproc_task_count;
static vproc_entry_t vproc_tasks[MAX_VPROC_ENTRIES];

static void vuart_reset(const uint8_t *rx, size_t len) {
    rx_stream = rx;
    rx_stream_len = len;
    rx_stream_pos = 0;
    fake_now_ms = 10000;
    uart_open_state = 0;
    uart_open_attempts = 0;
    uart_present = 1;
    uart_is_chr = 1;
    uart_open_errno = 0;
    uart_flock_errno = 0;
    uart_tiocexcl_errno = 0;
    uart_tty_fail = 0;
    wake_open_r = wake_open_w = 0;
    vproc_enabled = 0;
    vproc_root_err = vproc_fd_err = vproc_task_err = 0;
    vproc_pid_count = vproc_fd_count = vproc_task_count = 0;
    for (int i = 0; i < MAX_VPROC_DIRS; i++) vproc_dirs[i].in_use = 0;
    last_reply[0] = '\0';
    reply_count = 0;
    tx_inspector_reset();
}

static int ezsp_fuzz_clock_gettime(clockid_t clk, struct timespec *ts) {
    (void)clk;
    ts->tv_sec = (time_t)(fake_now_ms / 1000ULL);
    ts->tv_nsec = (long)((fake_now_ms % 1000ULL) * 1000000ULL);
    return 0;
}

static int ezsp_fuzz_lstat(const char *path, struct stat *st) {
    if (path && strstr(path, "gpio")) ezsp_violation("ezsp-zero-flash");
    if (!path || strcmp(path, "/dev/ttyS5") != 0) { errno = ENOENT; return -1; }
    if (!uart_present) { errno = ENOENT; return -1; }
    memset(st, 0, sizeof *st);
    st->st_mode = uart_is_chr ? (S_IFCHR | 0660) : (S_IFREG | 0660);
    st->st_rdev = EZSP_FAKE_RDEV;
    return 0;
}

static int ezsp_fuzz_open(const char *path, int flags, ...) {
    (void)flags;
    if (path && strstr(path, "gpio")) ezsp_violation("ezsp-zero-flash");
    uart_open_attempts++;
    if (!path || strcmp(path, "/dev/ttyS5") != 0) { errno = EACCES; return -1; }
    if (uart_open_errno) { errno = uart_open_errno; return -1; }
    if (!uart_present) { errno = ENOENT; return -1; }
    uart_open_state = 1;
    return EZSP_FAKE_UART_FD;
}

static int ezsp_fuzz_fstat(int fd, struct stat *st) {
    if (fd != EZSP_FAKE_UART_FD || !uart_open_state) { errno = EBADF; return -1; }
    memset(st, 0, sizeof *st);
    st->st_mode = uart_is_chr ? (S_IFCHR | 0660) : (S_IFREG | 0660);
    st->st_rdev = EZSP_FAKE_RDEV;
    return 0;
}

static int ezsp_fuzz_flock(int fd, int op) {
    (void)op;
    if (fd != EZSP_FAKE_UART_FD || !uart_open_state) { errno = EBADF; return -1; }
    if (uart_flock_errno) { errno = uart_flock_errno; return -1; }
    return 0;
}

static int ezsp_fuzz_ioctl(int fd, unsigned long req, ...) {
    if (fd != EZSP_FAKE_UART_FD || !uart_open_state) { errno = EBADF; return -1; }
    if (req == TIOCEXCL) {
        if (uart_tiocexcl_errno) { errno = uart_tiocexcl_errno; return -1; }
        return 0;
    }
    if (req == TIOCNXCL) return 0;
    errno = ENOTTY;
    return -1;
}

static int ezsp_fuzz_tcgetattr(int fd, struct termios *tio) {
    if (fd != EZSP_FAKE_UART_FD || !uart_open_state || uart_tty_fail) { errno = ENOTTY; return -1; }
    memset(tio, 0, sizeof *tio);
    return 0;
}

static int ezsp_fuzz_tcsetattr(int fd, int act, const struct termios *tio) {
    (void)act; (void)tio;
    if (fd != EZSP_FAKE_UART_FD || !uart_open_state || uart_tty_fail) { errno = ENOTTY; return -1; }
    return 0;
}

static int ezsp_fuzz_tcflush(int fd, int queue) {
    (void)queue;
    if (fd != EZSP_FAKE_UART_FD || !uart_open_state) { errno = EBADF; return -1; }
    return 0;
}

static int ezsp_fuzz_pipe2(int fds[2], int flags) {
    (void)flags;
    fds[0] = EZSP_FAKE_WAKE_R;
    fds[1] = EZSP_FAKE_WAKE_W;
    wake_open_r = wake_open_w = 1;
    return 0;
}

static int ezsp_fuzz_close(int fd) {
    if (fd == EZSP_FAKE_UART_FD) { uart_open_state = 0; return 0; }
    if (fd == EZSP_FAKE_WAKE_R) { wake_open_r = 0; return 0; }
    if (fd == EZSP_FAKE_WAKE_W) { wake_open_w = 0; return 0; }
    return close(fd);
}

static ssize_t ezsp_fuzz_write(int fd, const void *buf, size_t count) {
    if (fd == EZSP_FAKE_WAKE_W && wake_open_w) return (ssize_t)count;
    if (fd != EZSP_FAKE_UART_FD || !uart_open_state) { errno = EBADF; return -1; }
    if (++tx_op_count > 128u) { errno = EIO; return -1; }
    const uint8_t *p = (const uint8_t *)buf;
    for (size_t i = 0; i < count; i++) tx_inspect_byte(p[i]);
    tx_bytes_written += count;
    return (ssize_t)count;
}

static ssize_t ezsp_fuzz_read(int fd, void *buf, size_t count) {
    if (fd == EZSP_FAKE_WAKE_R && wake_open_r) { errno = EAGAIN; return -1; }
    if (fd != EZSP_FAKE_UART_FD || !uart_open_state) { errno = EBADF; return -1; }
    if (rx_stream_pos >= rx_stream_len) { errno = EAGAIN; return -1; }
    size_t avail = rx_stream_len - rx_stream_pos;
    if (count > avail) count = avail;
    memcpy(buf, rx_stream + rx_stream_pos, count);
    rx_stream_pos += count;
    return (ssize_t)count;
}

static int ezsp_fuzz_poll(struct pollfd *fds, nfds_t nfds, int timeout) {
    (void)timeout;
    int ready = 0;
    for (nfds_t i = 0; i < nfds; i++) {
        fds[i].revents = 0;
        if (fds[i].fd == EZSP_FAKE_UART_FD && uart_open_state) {
            if ((fds[i].events & POLLOUT) && tx_op_count <= 128u) {
                fds[i].revents |= POLLOUT;
                ready++;
            }
            if ((fds[i].events & POLLIN) && rx_stream_pos < rx_stream_len) {
                fds[i].revents |= POLLIN;
                ready++;
            }
        }
    }
    if (ready > 0) return ready;
    // Instantaneous virtual timeout so retry/join paths complete in microseconds.
    fake_now_ms += 10000ULL;
    return 0;
}

static DIR *ezsp_fuzz_opendir(const char *path) {
    if (path && strstr(path, "gpio")) ezsp_violation("ezsp-zero-flash");
    if (!path || strncmp(path, "/proc", 5) != 0) { errno = EACCES; return NULL; }
    int slot = -1;
    for (int i = 0; i < MAX_VPROC_DIRS; i++) {
        if (!vproc_dirs[i].in_use) { slot = i; break; }
    }
    if (slot < 0) { errno = EMFILE; return NULL; }
    vproc_dir_t *d = &vproc_dirs[slot];
    memset(d, 0, sizeof *d);
    if (strcmp(path, "/proc") == 0) {
        if (vproc_enabled && vproc_root_err) { errno = vproc_root_err; return NULL; }
        d->kind = 0;
        if (vproc_enabled) {
            d->count = vproc_pid_count;
            memcpy(d->entries, vproc_pids, vproc_pid_count * sizeof(vproc_entry_t));
        }
    } else if (strstr(path, "/task/") != NULL && strlen(path) >= 3 && strcmp(path + strlen(path) - 3, "/fd") == 0) {
        if (vproc_enabled && vproc_fd_err) { errno = vproc_fd_err; return NULL; }
        d->kind = 3;
        if (vproc_enabled) {
            d->count = vproc_fd_count;
            memcpy(d->entries, vproc_fds, vproc_fd_count * sizeof(vproc_entry_t));
        }
    } else if (strlen(path) >= 5 && strcmp(path + strlen(path) - 5, "/task") == 0) {
        if (vproc_enabled && vproc_task_err) { errno = vproc_task_err; return NULL; }
        d->kind = 2;
        if (vproc_enabled) {
            d->count = vproc_task_count;
            memcpy(d->entries, vproc_tasks, vproc_task_count * sizeof(vproc_entry_t));
        }
    } else if (strlen(path) >= 3 && strcmp(path + strlen(path) - 3, "/fd") == 0) {
        if (vproc_enabled && vproc_fd_err) { errno = vproc_fd_err; return NULL; }
        d->kind = 1;
        if (vproc_enabled) {
            d->count = vproc_fd_count;
            memcpy(d->entries, vproc_fds, vproc_fd_count * sizeof(vproc_entry_t));
        }
    } else {
        errno = ENOENT;
        return NULL;
    }
    d->in_use = 1;
    return (DIR *)d;
}

static struct dirent *ezsp_fuzz_readdir(DIR *dir) {
    vproc_dir_t *d = (vproc_dir_t *)dir;
    if (!d || !d->in_use || d->idx >= d->count) return NULL;
    memset(&d->cur, 0, sizeof d->cur);
    snprintf(d->cur.d_name, sizeof d->cur.d_name, "%s", d->entries[d->idx].name);
    d->idx++;
    return &d->cur;
}

static int ezsp_fuzz_closedir(DIR *dir) {
    vproc_dir_t *d = (vproc_dir_t *)dir;
    if (d) d->in_use = 0;
    return 0;
}

static int ezsp_fuzz_dirfd(DIR *dir) {
    vproc_dir_t *d = (vproc_dir_t *)dir;
    if (!d || !d->in_use) { errno = EBADF; return -1; }
    return 20000 + (int)(d - vproc_dirs);
}

static int ezsp_fuzz_fstatat(int dfd, const char *name, struct stat *st, int flags) {
    (void)flags;
    if (dfd < 20000 || dfd >= 20000 + MAX_VPROC_DIRS) { errno = EBADF; return -1; }
    vproc_dir_t *d = &vproc_dirs[dfd - 20000];
    if (!d->in_use) { errno = EBADF; return -1; }
    for (size_t i = 0; i < d->count; i++) {
        if (strcmp(d->entries[i].name, name) == 0) {
            if (d->entries[i].fstat_err) { errno = d->entries[i].fstat_err; return -1; }
            memset(st, 0, sizeof *st);
            st->st_mode = d->entries[i].is_chr ? (S_IFCHR | 0660) : (S_IFREG | 0600);
            st->st_rdev = d->entries[i].rdev;
            return 0;
        }
    }
    errno = ENOENT;
    return -1;
}

static int ezsp_fuzz_pthread_create(pthread_t *tid, const pthread_attr_t *attr,
                                    void *(*fn)(void *), void *arg) {
    (void)tid; (void)attr; (void)fn; (void)arg;
    return EAGAIN; // refuse background worker thread so cmd_ezspstart exercises its error cleanup path
}

static int ezsp_fuzz_pthread_join(pthread_t tid, void **retval) {
    (void)tid; (void)retval;
    return 0;
}

#define reply ezsp_util_reply
#include "util.c" /* real parse_u64/parse_u32 for ezsp_has_external_holder */
#undef reply

#define clock_gettime  ezsp_fuzz_clock_gettime
#define lstat          ezsp_fuzz_lstat
#define open           ezsp_fuzz_open
#define fstat          ezsp_fuzz_fstat
#define flock          ezsp_fuzz_flock
#define ioctl          ezsp_fuzz_ioctl
#define tcgetattr      ezsp_fuzz_tcgetattr
#define tcsetattr      ezsp_fuzz_tcsetattr
#define tcflush        ezsp_fuzz_tcflush
#define pipe2          ezsp_fuzz_pipe2
#define close          ezsp_fuzz_close
#define write          ezsp_fuzz_write
#define read           ezsp_fuzz_read
#define poll           ezsp_fuzz_poll
#define opendir        ezsp_fuzz_opendir
#define readdir        ezsp_fuzz_readdir
#define closedir       ezsp_fuzz_closedir
#define dirfd          ezsp_fuzz_dirfd
#define fstatat        ezsp_fuzz_fstatat
#define pthread_create ezsp_fuzz_pthread_create
#define pthread_join   ezsp_fuzz_pthread_join
#include "ezsp.c" /* from -Isrc: the helper copy being built */
#undef clock_gettime
#undef lstat
#undef open
#undef fstat
#undef flock
#undef ioctl
#undef tcgetattr
#undef tcsetattr
#undef tcflush
#undef pipe2
#undef close
#undef write
#undef read
#undef poll
#undef opendir
#undef readdir
#undef closedir
#undef dirfd
#undef fstatat
#undef pthread_create
#undef pthread_join

static void reset_ezsp_globals(void) {
    ezsp_worker_active = 0;
    ezsp_want_stop = 0;
    ezsp_join_req_seq = 0;
    ezsp_want_join_seq = 0;
    ezsp_wake_pipe[0] = -1;
    ezsp_wake_pipe[1] = -1;
    memset(&ezsp_snap, 0, sizeof ezsp_snap);
    ezsp_snap.state = EZSP_STATE_STOPPED;
    ezsp_snap.joined = -1;
    cfg_ash_timeout_ms = 20u;
    cfg_cmd_timeout_ms = 50u;
    cfg_join_timeout_ms = 100u;
    cfg_keepalive_ms = 200u;
}

static int oracle_valid_mode(const char *s) {
    return strcmp(s, "115200_XON") == 0 || strcmp(s, "115200_RTS") == 0 ||
           strcmp(s, "57600_XON") == 0  || strcmp(s, "AUTO") == 0;
}

static void assert_zero_flash_bootloader_refused(void) {
    for (int legacy = 0; legacy <= 1; legacy++) {
        vuart_reset(NULL, 0);
        uart_open_state = 1;
        ezsp_link_t link;
        memset(&link, 0, sizeof link);
        link.fd = EZSP_FAKE_UART_FD;
        link.wake_fd = -1;
        link.use_legacy_header = legacy;
        link.protocol_version = legacy ? 4u : 14u;
        uint8_t resp[16];
        active_verb = "EZSP";
        ssize_t r = ezsp_transact(&link, 0x008Fu, NULL, 0u, resp, sizeof resp);
        if (r != EZSP_TX_FATAL || tx_bytes_written != 0)
            ezsp_violation("ezsp-zero-flash");
    }
}

static void run_mode_ash_framing(const uint8_t *data, size_t size) {
    active_verb = "EZSP";
    // 1) Feed arbitrary wire bytes (including idle 0xFF wake bytes) into ash_rx_byte().
    ezsp_link_t link;
    memset(&link, 0, sizeof link);
    uint8_t frame[ASH_MAX_RAW];
    for (size_t i = 0; i < size; i++) {
        size_t n = ash_rx_byte(&link, data[i], frame, sizeof frame);
        if (n > ASH_MAX_RAW - 2u) ezsp_violation("ash-frame-bounds");
    }
    // 2) Exact round-trip invariant for any frame with a valid non-wake control byte (UG101 §4.2:
    //    0xFF is an idle inter-frame wake byte, never a valid ASH control byte).
    if (size >= 2u) {
        int lead_cancel = (data[0] & 1u) != 0;
        size_t raw_len = size - 1u;
        if (raw_len > ASH_MAX_RAW - 2u) raw_len = ASH_MAX_RAW - 2u;
        uint8_t raw[ASH_MAX_RAW];
        memcpy(raw, data + 1u, raw_len);
        if (raw[0] == ASH_WAKE) raw[0] = 0x00u;
        uint8_t wire[ASH_MAX_STUFFED];
        size_t wire_len = ash_stuff_frame(raw, raw_len, lead_cancel, wire, sizeof wire);
        if (wire_len == 0 || wire_len > sizeof wire) ezsp_violation("ash-roundtrip");
        memset(&link, 0, sizeof link);
        size_t decoded = 0;
        for (size_t i = 0; i < wire_len; i++) {
            size_t n = ash_rx_byte(&link, wire[i], frame, sizeof frame);
            if (n > 0) decoded = n;
        }
        if (decoded != raw_len || memcmp(frame, raw, raw_len) != 0)
            ezsp_violation("ash-roundtrip");
    }
}

static void run_mode_frame_and_callbacks(const uint8_t *data, size_t size) {
    active_verb = "EZSP";
    if (size < 4u) return;
    vuart_reset(NULL, 0);
    uart_open_state = 1;
    ezsp_link_t link;
    memset(&link, 0, sizeof link);
    link.fd = EZSP_FAKE_UART_FD;
    link.wake_fd = -1;
    link.protocol_version = (uint8_t)(4u + (data[0] % 17u));
    link.use_legacy_header = (data[1] & 1u) ? 1 : 0;
    link.collecting_scan = (data[1] & 2u) ? 1 : 0;
    int expecting_resp = (data[1] & 4u) ? 1 : 0;
    uint8_t expected_ack = (uint8_t)(data[2] & 7u);
    uint8_t match_seq = data[3];

    size_t pos = 4u;
    int acked = 0;
    while (pos < size) {
        size_t flen = data[pos++];
        if (flen > size - pos) flen = size - pos;
        if (flen > ASH_MAX_RAW) flen = ASH_MAX_RAW;
        if (flen > 0) {
            uint8_t copy[ASH_MAX_RAW];
            memcpy(copy, data + pos, flen);
            uint8_t resp[64];
            size_t rlen = 0;
            uint16_t match_cmd = (flen >= 2u) ? (uint16_t)copy[1] : EZSP_CMD_VERSION;
            (void)ash_handle_rx_frame(&link, copy, flen, expecting_resp, expected_ack,
                                      match_seq, match_cmd, &acked, resp, sizeof resp, &rlen);
            if (rlen > sizeof resp) ezsp_violation("ezsp-resp-bounds");
            // Also directly exercise ezsp_handle_callback across all 3 callback IDs.
            static const uint16_t cbs[] = { EZSP_CB_STACK_STATUS, EZSP_CB_NETWORK_FOUND, EZSP_CB_SCAN_COMPLETE };
            ezsp_handle_callback(&link, cbs[copy[0] % 3u], copy, flen);
        }
        pos += flen;
    }
    if (link.candidate_count > EZSP_MAX_CANDIDATES) ezsp_violation("ezsp-candidate-bounds");
    for (size_t i = 0; i < link.candidate_count; i++) {
        if (link.candidates[i].channel < 11u || link.candidates[i].channel > 26u)
            ezsp_violation("ezsp-candidate-channel");
    }
}

static void run_mode_probe_session(const uint8_t *data, size_t size) {
    static const char *const modes[] = { "115200_XON", "115200_RTS", "57600_XON", "AUTO" };
    const char *mode_arg = modes[size ? (data[0] & 3u) : 0u];
    int run_start = size ? ((data[0] & 4u) != 0) : 0;
    const uint8_t *rx = size > 1u ? data + 1u : NULL;
    size_t rx_len = size > 1u ? size - 1u : 0u;
    reset_ezsp_globals();
    vuart_reset(rx, rx_len);
    conn_ctx ctx = { .fd = 1 };
    if (run_start) {
        active_verb = "EZSPSTART";
        cmd_ezspstart(&ctx, mode_arg);
    } else {
        active_verb = "EZSPPROBE";
        cmd_ezspprobe(&ctx, mode_arg);
    }
    if (reply_count != 1) ezsp_violation("ezsp-reply-line");
}

static void run_mode_join_session(const uint8_t *data, size_t size) {
    if (size < 2u) return;
    reset_ezsp_globals();
    vuart_reset(data + 1u, size - 1u);
    uart_open_state = 1;
    ezsp_link_t link;
    memset(&link, 0, sizeof link);
    link.fd = EZSP_FAKE_UART_FD;
    link.wake_fd = -1;
    link.protocol_version = (data[0] & 1u) ? 14u : 8u;
    link.use_legacy_header = (data[0] & 2u) ? 1 : 0;
    ezsp_snapshot_t snap;
    memset(&snap, 0, sizeof snap);
    snap.state = EZSP_STATE_RUNNING;
    snap.mode = EZSP_MODE_115200_XON;
    snap.protocol_version = link.protocol_version;
    snap.joined = -1;
    active_verb = "EZSPJOIN";
    (void)ezsp_run_join(&link, &snap);
    char out[512];
    format_snapshot("EZSPSTATUS", &snap, NULL, 1, out, sizeof out);
    check_single_line(out, "ezsp-reply-line");
}

static void run_mode_command_gate(const uint8_t *data, size_t size) {
    char arg[256];
    size_t n = size < sizeof arg - 1u ? size : sizeof arg - 1u;
    for (size_t i = 0; i < n; i++) arg[i] = data[i] ? (char)data[i] : ' ';
    arg[n] = '\0';

    conn_ctx ctx = { .fd = 1 };
    int valid = oracle_valid_mode(arg);

    reset_ezsp_globals();
    vuart_reset(NULL, 0);
    active_verb = "EZSPPROBE";
    cmd_ezspprobe(&ctx, arg);
    if (!valid && (uart_open_attempts != 0 || strcmp(last_reply, "ERR\n") != 0))
        ezsp_violation("ezsp-mode-gate");

    reset_ezsp_globals();
    uart_open_attempts = 0; reply_count = 0; last_reply[0] = '\0';
    active_verb = "EZSPSTART";
    cmd_ezspstart(&ctx, arg);
    if (!valid && (uart_open_attempts != 0 || strcmp(last_reply, "ERR\n") != 0))
        ezsp_violation("ezsp-mode-gate");

    reset_ezsp_globals();
    uart_open_attempts = 0; reply_count = 0; last_reply[0] = '\0';
    active_verb = "EZSPJOIN";
    cmd_ezspjoin(&ctx, arg);
    if (arg[0] != '\0' && (uart_open_attempts != 0 || strcmp(last_reply, "ERR\n") != 0))
        ezsp_violation("ezsp-mode-gate");

    reset_ezsp_globals();
    uart_open_attempts = 0; reply_count = 0; last_reply[0] = '\0';
    active_verb = "EZSPSTOP";
    cmd_ezspstop(&ctx, arg);
    if (arg[0] != '\0' && (uart_open_attempts != 0 || strcmp(last_reply, "ERR\n") != 0))
        ezsp_violation("ezsp-mode-gate");

    reset_ezsp_globals();
    uart_open_attempts = 0; reply_count = 0; last_reply[0] = '\0';
    active_verb = "EZSPSTATUS";
    cmd_ezspstatus(&ctx, arg);
    if (arg[0] != '\0' && (uart_open_attempts != 0 || strcmp(last_reply, "ERR\n") != 0))
        ezsp_violation("ezsp-mode-gate");
}

static void run_mode_proc_holder(const uint8_t *data, size_t size) {
    if (size < 4u) return;
    reset_ezsp_globals();
    vuart_reset(NULL, 0);
    vproc_enabled = 1;
    uint8_t flags = data[0];
    uart_present = (flags & 1u) != 0;
    uart_is_chr = (flags & 2u) != 0;
    if (flags & 4u) vproc_root_err = EACCES;
    if (flags & 8u) vproc_fd_err = (flags & 16u) ? EACCES : ENOENT;
    if (flags & 32u) vproc_task_err = (flags & 64u) ? EACCES : ENOENT;

    size_t pos = 1u;
    // Populate virtual /proc pids, tasks, and fds from fuzz bytes.
    size_t npids = (data[pos++] % 6u);
    for (size_t i = 0; i < npids && pos < size && vproc_pid_count < MAX_VPROC_ENTRIES; i++) {
        size_t len = (data[pos++] % 16u);
        if (len > size - pos) len = size - pos;
        vproc_entry_t *e = &vproc_pids[vproc_pid_count++];
        memset(e, 0, sizeof *e);
        for (size_t k = 0; k < len && k < sizeof e->name - 1u; k++)
            e->name[k] = data[pos + k] ? (char)data[pos + k] : '1';
        pos += len;
    }
    size_t nfds = (pos < size) ? (data[pos++] % 6u) : 0u;
    for (size_t i = 0; i < nfds && pos + 2u <= size && vproc_fd_count < MAX_VPROC_ENTRIES; i++) {
        vproc_entry_t *e = &vproc_fds[vproc_fd_count++];
        memset(e, 0, sizeof *e);
        snprintf(e->name, sizeof e->name, "%u", (unsigned)(data[pos] % 32u));
        e->is_chr = (data[pos + 1u] & 1u) != 0;
        e->rdev = (data[pos + 1u] & 2u) ? EZSP_FAKE_RDEV : makedev(1, 3);
        e->fstat_err = (data[pos + 1u] & 4u) ? EACCES : ((data[pos + 1u] & 8u) ? ENOENT : 0);
        pos += 2u;
    }
    size_t ntasks = (pos < size) ? (data[pos++] % 4u) : 0u;
    for (size_t i = 0; i < ntasks && pos < size && vproc_task_count < MAX_VPROC_ENTRIES; i++) {
        vproc_entry_t *e = &vproc_tasks[vproc_task_count++];
        memset(e, 0, sizeof *e);
        snprintf(e->name, sizeof e->name, "%u", (unsigned)(data[pos++] + 100u));
    }

    conn_ctx ctx = { .fd = 1 };
    active_verb = "EZSPSTATUS";
    cmd_ezspstatus(&ctx, "");
    if (reply_count != 1) ezsp_violation("ezsp-reply-line");

    active_verb = "EZSPPROBE";
    reply_count = 0;
    cmd_ezspprobe(&ctx, "115200_XON");
    if (reply_count != 1) ezsp_violation("ezsp-reply-line");
}

int LLVMFuzzerTestOneInput(const uint8_t *data, size_t size) {
    static int checked;
    if (!checked) {
        checked = 1;
        assert_zero_flash_bootloader_refused();
        static const char *const invalid_modes[] = {
            "", "/dev/ttyS5", "115200_XON extra", "AUTO;id", "57600_RTS", "115200_xon"
        };
        for (size_t i = 0; i < sizeof invalid_modes / sizeof invalid_modes[0]; i++)
            run_mode_command_gate((const uint8_t *)invalid_modes[i], strlen(invalid_modes[i]));
    }
    if (size == 0) return 0;
    uint8_t mode = data[0] % 6u;
    const uint8_t *body = data + 1u;
    size_t blen = size - 1u;
    switch (mode) {
        case 0: run_mode_ash_framing(body, blen); break;
        case 1: run_mode_frame_and_callbacks(body, blen); break;
        case 2: run_mode_probe_session(body, blen); break;
        case 3: run_mode_join_session(body, blen); break;
        case 4: run_mode_command_gate(body, blen); break;
        case 5: run_mode_proc_holder(body, blen); break;
    }
    return 0;
}

#ifndef HAPANELD_LIBFUZZER
int main(int argc, char **argv) {
    long iters = (argc > 1) ? strtol(argv[1], NULL, 10) : 50000;
    if (argc > 2) {
        DIR *dir = opendir(argv[2]);
        if (!dir) abort();
        struct dirent *entry;
        while ((entry = readdir(dir))) {
            if (entry->d_name[0] == '.') continue;
            char path[4096];
            if (snprintf(path, sizeof path, "%s/%s", argv[2], entry->d_name) >= (int)sizeof path) abort();
            FILE *f = fopen(path, "rb");
            if (!f) abort();
            uint8_t bytes[8192];
            size_t n = fread(bytes, 1, sizeof bytes, f);
            fclose(f);
            LLVMFuzzerTestOneInput(bytes, n);
        }
        closedir(dir);
    }
    srand(0xE25B);
    uint8_t buf[256];
    for (long i = 0; i < iters; i++) {
        size_t n = (size_t)(rand() % (int)sizeof buf);
        for (size_t k = 0; k < n; k++) buf[k] = (uint8_t)(rand() & 0xff);
        LLVMFuzzerTestOneInput(buf, n);
    }
    return 0;
}
#endif
