// Zero-flash native ASHv2/EZSP Zigbee router driver for Silicon Labs EFR32 NCP radios.
//
// Security and hardware invariants:
//   * Production builds open ONLY "/dev/ttyS5" with O_NOFOLLOW, verify S_ISCHR, check /proc for
//     any noncooperating external fd holder before touching the UART, and require both
//     non-blocking LOCK_EX flock and TIOCEXCL; caller bytes select an allowlisted mode only.
//   * Strictly zero-flash: never opens GPIO sysfs, never toggles reset/bootloader pins, and never
//     emits ezspLaunchStandaloneBootloader (0x008F).
//   * Single-owner concurrency: one background worker thread owns the UART fd while running;
//     status reads copy an in-memory snapshot under a short mutex without blocking on UART I/O.
#define _GNU_SOURCE
#include "ezsp.h"
#include "util.h"

#include <dirent.h>
#include <errno.h>
#include <fcntl.h>
#include <limits.h>
#include <poll.h>
#include <pthread.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/file.h>
#include <sys/ioctl.h>
#include <sys/stat.h>
#include <termios.h>
#include <time.h>
#include <unistd.h>

#define EZSP_DEFAULT_UART_PATH "/dev/ttyS5"

// ASHv2 wire constants (Silicon Labs UG101 §4.2). Only the six control bytes below are stuffed;
// 0xFF is an inter-frame wake byte ignored only when idle between frames.
#define ASH_FLAG   0x7Eu
#define ASH_ESC    0x7Du
#define ASH_XON    0x11u
#define ASH_XOFF   0x13u
#define ASH_SUBST  0x18u
#define ASH_CANCEL 0x1Au
#define ASH_WAKE   0xFFu

#define ASH_CTRL_RST    0xC0u
#define ASH_CTRL_RSTACK 0xC1u
#define ASH_CTRL_ERROR  0xC2u

#define ASH_MAX_RAW       256u
#define ASH_MAX_STUFFED   520u
#define ASH_MAX_RETRIES   3u
#define ASH_RX_DRAIN_CAP  256u

// EZSP frame IDs (Silicon Labs UG100, EZSP v8..v14+).
#define EZSP_CMD_VERSION                0x0000u
#define EZSP_CMD_NOP                    0x0005u
#define EZSP_CMD_CALLBACK               0x0006u
#define EZSP_CB_NO_CALLBACKS            0x0007u
#define EZSP_CMD_NETWORK_INIT           0x0017u
#define EZSP_CMD_NETWORK_STATE          0x0018u
#define EZSP_CB_STACK_STATUS            0x0019u
#define EZSP_CMD_START_SCAN             0x001Au
#define EZSP_CB_NETWORK_FOUND           0x001Bu
#define EZSP_CB_SCAN_COMPLETE           0x001Cu
#define EZSP_CMD_JOIN_NETWORK           0x001Fu
#define EZSP_CMD_LEAVE_NETWORK          0x0020u
#define EZSP_CMD_GET_EUI64              0x0026u
#define EZSP_CMD_GET_NODE_ID            0x0027u
#define EZSP_CMD_GET_NETWORK_PARAMETERS 0x0028u
#define EZSP_CMD_SET_INITIAL_SECURITY   0x0068u

#define EZSP_NODE_TYPE_UNKNOWN     0u
#define EZSP_NODE_TYPE_COORDINATOR 1u
#define EZSP_NODE_TYPE_ROUTER      2u
#define EZSP_NODE_TYPE_END_DEVICE  3u
#define EZSP_NODE_TYPE_SLEEPY_END  4u

#define EZSP_ACTIVE_SCAN        0x01u
#define EZSP_ALL_24GHZ_CHANNELS 0x07FFF800u
#define EZSP_SCAN_DURATION      3u
#define EZSP_MAX_CANDIDATES     8u

// Legacy 1-byte EmberStatus (EZSP v4..v13) and Simplicity SDK 4-byte sl_status_t (EZSP v14+).
#define EMBER_SUCCESS             0x00u
#define EMBER_INVALID_CALL        0x70u
#define EMBER_NETWORK_UP          0x90u
#define EMBER_NETWORK_DOWN        0x91u
#define EMBER_NOT_JOINED          0x93u
#define EMBER_LIBRARY_NOT_PRESENT 0xB5u

#define SL_STATUS_OK                0x00000000u
#define SL_STATUS_NOT_SUPPORTED     0x0000000Fu
#define SL_STATUS_NETWORK_UP        0x00000015u
#define SL_STATUS_NETWORK_DOWN      0x00000016u
#define SL_STATUS_NOT_JOINED        0x00000017u
#define SL_STATUS_INVALID_PARAMETER 0x00000021u

// Zigbee 3.0 standard initial security bitmask (ember-types.h):
// EMBER_TRUST_CENTER_GLOBAL_LINK_KEY (0x0004) | EMBER_HAVE_PRECONFIGURED_KEY (0x0100) |
// EMBER_REQUIRE_ENCRYPTED_KEY (0x0800).
#define EZSP_Z3_JOIN_SECURITY_BITMASK 0x0904u

static const uint8_t ZIGBEE_ALLIANCE_09_KEY[16] = {
    'Z','i','g','B','e','e','A','l','l','i','a','n','c','e','0','9',
};

typedef enum {
    EZSP_MODE_INVALID = 0, EZSP_MODE_115200_XON, EZSP_MODE_115200_RTS,
    EZSP_MODE_57600_XON, EZSP_MODE_AUTO,
} ezsp_mode_t;

typedef enum {
    EZSP_STATE_STOPPED = 0, EZSP_STATE_STARTING, EZSP_STATE_RUNNING, EZSP_STATE_BUSY,
    EZSP_STATE_UNAVAILABLE, EZSP_STATE_RADIO_UNRESPONSIVE, EZSP_STATE_UNSUPPORTED_NCP,
    EZSP_STATE_ERROR,
} ezsp_state_t;

typedef enum {
    EZSP_JOIN_IDLE = 0, EZSP_JOIN_SEARCHING, EZSP_JOIN_JOINED,
    EZSP_JOIN_NO_NETWORK, EZSP_JOIN_UNSUPPORTED_NCP, EZSP_JOIN_FAILED,
} ezsp_join_t;

typedef struct {
    ezsp_state_t state;
    ezsp_mode_t mode;
    uint8_t protocol_version, stack_type, node_type, channel;
    uint16_t stack_version, pan_id, node_id;
    int has_eui64, has_pan, has_epid, has_node, joined; // joined: -1 unknown, 0 no, 1 yes
    uint8_t eui64[8], extended_pan_id[8];
    ezsp_join_t join_state;
    uint64_t join_seq;
    uint64_t rx_frames, tx_frames, errors;
} ezsp_snapshot_t;

typedef struct {
    uint8_t channel, extended_pan_id[8], nwk_update_id, lqi;
    uint16_t pan_id;
} ezsp_candidate_t;

typedef struct {
    int fd, wake_fd;
    ezsp_mode_t active_mode;
    uint8_t ash_tx_seq, ash_rx_seq, ezsp_seq, protocol_version;
    int use_legacy_header, rx_escaped, rx_discard, need_nak, callback_pending;
    uint8_t rx_buf[ASH_MAX_RAW];
    size_t rx_len;
    int saw_network_up, saw_network_down, saw_scan_complete, scan_status_ok, collecting_scan;
    ezsp_candidate_t candidates[EZSP_MAX_CANDIDATES];
    size_t candidate_count;
    uint64_t rx_frames, tx_frames, errors;
} ezsp_link_t;

// Frame disposition returned by the single ASH receiver ash_handle_rx_frame().
typedef enum {
    ASH_RX_NONE = 0,       // async callback handled or ignored control frame
    ASH_RX_ACK,            // matching ACK received
    ASH_RX_NAK,            // NAK received -> retransmit
    ASH_RX_RESPONSE,       // matching synchronous EZSP response copied to caller
    ASH_RX_CALLBACK_DONE,  // EZSP_CMD_CALLBACK serviced one callback
    ASH_RX_NO_CALLBACKS,   // EZSP_CMD_CALLBACK returned EZSP_CB_NO_CALLBACKS
    ASH_RX_ERROR,          // ASH ERROR or transport write error on ACK/NAK
} ash_rx_result_t;

static pthread_mutex_t ezsp_op_mu = PTHREAD_MUTEX_INITIALIZER;
static pthread_mutex_t ezsp_state_mu = PTHREAD_MUTEX_INITIALIZER;
static ezsp_snapshot_t ezsp_snap = { .state = EZSP_STATE_STOPPED, .joined = -1 };
static int ezsp_worker_active, ezsp_want_stop;
static uint64_t ezsp_join_req_seq, ezsp_want_join_seq;
static pthread_t ezsp_worker_tid;
static int ezsp_wake_pipe[2] = { -1, -1 };

static unsigned cfg_ash_timeout_ms = 250u;
static unsigned cfg_cmd_timeout_ms = 1000u;
static unsigned cfg_join_timeout_ms = 8000u;
static unsigned cfg_keepalive_ms = 15000u;

#ifdef HAPANELD_TEST
static char test_uart_override[PATH_MAX];
static char test_proc_override[PATH_MAX];
static const char *ezsp_uart_path(void) {
    return test_uart_override[0] ? test_uart_override : EZSP_DEFAULT_UART_PATH;
}
static const char *ezsp_proc_root(void) {
    return test_proc_override[0] ? test_proc_override : "/proc";
}
void ezsp_test_set_uart_path(const char *path) {
    pthread_mutex_lock(&ezsp_op_mu);
    if (!path || !*path) test_uart_override[0] = '\0';
    else snprintf(test_uart_override, sizeof test_uart_override, "%s", path);
    pthread_mutex_unlock(&ezsp_op_mu);
}
void ezsp_test_set_proc_root(const char *path) {
    pthread_mutex_lock(&ezsp_op_mu);
    if (!path || !*path) test_proc_override[0] = '\0';
    else snprintf(test_proc_override, sizeof test_proc_override, "%s", path);
    pthread_mutex_unlock(&ezsp_op_mu);
}
void ezsp_test_set_timeouts(unsigned ash_ms, unsigned cmd_ms, unsigned join_ms, unsigned keepalive_ms) {
    pthread_mutex_lock(&ezsp_op_mu);
    if (ash_ms) cfg_ash_timeout_ms = ash_ms;
    if (cmd_ms) cfg_cmd_timeout_ms = cmd_ms;
    if (join_ms) cfg_join_timeout_ms = join_ms;
    if (keepalive_ms) cfg_keepalive_ms = keepalive_ms;
    pthread_mutex_unlock(&ezsp_op_mu);
}
#else
static const char *ezsp_uart_path(void) { return EZSP_DEFAULT_UART_PATH; }
static const char *ezsp_proc_root(void) { return "/proc"; }
#endif

static uint64_t monotonic_ms(void) {
    struct timespec ts;
    if (clock_gettime(CLOCK_MONOTONIC, &ts) != 0) return 0;
    return (uint64_t)ts.tv_sec * 1000ULL + (uint64_t)(ts.tv_nsec / 1000000L);
}

static ezsp_mode_t parse_mode(const char *args) {
    if (!args || !*args) return EZSP_MODE_INVALID;
    if (strcmp(args, "115200_XON") == 0) return EZSP_MODE_115200_XON;
    if (strcmp(args, "115200_RTS") == 0) return EZSP_MODE_115200_RTS;
    if (strcmp(args, "57600_XON") == 0)  return EZSP_MODE_57600_XON;
    if (strcmp(args, "AUTO") == 0)       return EZSP_MODE_AUTO;
    return EZSP_MODE_INVALID;
}

static const char *mode_name(ezsp_mode_t m) {
    switch (m) {
        case EZSP_MODE_115200_XON: return "115200_XON";
        case EZSP_MODE_115200_RTS: return "115200_RTS";
        case EZSP_MODE_57600_XON:  return "57600_XON";
        case EZSP_MODE_AUTO:       return "AUTO";
        default:                   return "-";
    }
}

static const char *state_name(ezsp_state_t s) {
    switch (s) {
        case EZSP_STATE_STOPPED:            return "stopped";
        case EZSP_STATE_STARTING:           return "starting";
        case EZSP_STATE_RUNNING:            return "running";
        case EZSP_STATE_BUSY:               return "busy";
        case EZSP_STATE_UNAVAILABLE:        return "unavailable";
        case EZSP_STATE_RADIO_UNRESPONSIVE: return "radio_unresponsive";
        case EZSP_STATE_UNSUPPORTED_NCP:    return "unsupported_ncp";
        default:                            return "error";
    }
}

static const char *join_name(ezsp_join_t j) {
    switch (j) {
        case EZSP_JOIN_IDLE:            return "idle";
        case EZSP_JOIN_SEARCHING:       return "searching";
        case EZSP_JOIN_JOINED:          return "joined";
        case EZSP_JOIN_NO_NETWORK:      return "no_network";
        case EZSP_JOIN_UNSUPPORTED_NCP: return "unsupported_ncp";
        default:                        return "failed";
    }
}

static const char *role_name(uint8_t node_type, int joined) {
    if (joined == 0) return "none";
    switch (node_type) {
        case EZSP_NODE_TYPE_COORDINATOR: return "coordinator";
        case EZSP_NODE_TYPE_ROUTER:      return "router";
        case EZSP_NODE_TYPE_END_DEVICE:
        case EZSP_NODE_TYPE_SLEEPY_END:  return "end_device";
        default:                         return joined == 1 ? "unknown" : "none";
    }
}

static void ezsp_clear_network(ezsp_snapshot_t *snap) {
    snap->joined = 0;
    snap->node_type = EZSP_NODE_TYPE_UNKNOWN;
    snap->has_pan = 0;
    snap->pan_id = 0;
    snap->has_epid = 0;
    memset(snap->extended_pan_id, 0, sizeof snap->extended_pan_id);
    snap->channel = 0;
    snap->has_node = 0;
    snap->node_id = 0;
}

static void ezsp_mark_radio_unresponsive(ezsp_snapshot_t *snap) {
    ezsp_clear_network(snap);
    snap->joined = -1;
    snap->state = EZSP_STATE_RADIO_UNRESPONSIVE;
}

static uint16_t ash_crc16(const uint8_t *data, size_t len) {
    uint16_t crc = 0xFFFFu;
    for (size_t i = 0; i < len; i++) {
        crc ^= (uint16_t)data[i] << 8;
        for (int b = 0; b < 8; b++)
            crc = (crc & 0x8000u) ? (uint16_t)((crc << 1) ^ 0x1021u) : (uint16_t)(crc << 1);
    }
    return crc;
}

static int ash_is_reserved(uint8_t b) {
    return b == ASH_FLAG || b == ASH_ESC || b == ASH_XON ||
           b == ASH_XOFF || b == ASH_SUBST || b == ASH_CANCEL;
}

static size_t ash_stuff_frame(const uint8_t *raw, size_t raw_len, int lead_cancel,
                              uint8_t *out, size_t out_cap) {
    if (!raw || !raw_len || raw_len > ASH_MAX_RAW - 2u) return 0;
    uint16_t crc = ash_crc16(raw, raw_len);
    uint8_t with_crc[ASH_MAX_RAW];
    memcpy(with_crc, raw, raw_len);
    with_crc[raw_len]     = (uint8_t)(crc >> 8);
    with_crc[raw_len + 1] = (uint8_t)(crc & 0xFFu);

    size_t pos = 0;
    if (lead_cancel) {
        if (pos >= out_cap) return 0;
        out[pos++] = ASH_CANCEL;
    }
    for (size_t i = 0; i < raw_len + 2u; i++) {
        uint8_t b = with_crc[i];
        if (ash_is_reserved(b)) {
            if (pos + 2u > out_cap) return 0;
            out[pos++] = ASH_ESC;
            out[pos++] = (uint8_t)(b ^ 0x20u);
        } else {
            if (pos + 1u > out_cap) return 0;
            out[pos++] = b;
        }
    }
    if (pos + 1u > out_cap) return 0;
    out[pos++] = ASH_FLAG;
    return pos;
}

static void ash_randomize(uint8_t *buf, size_t len) {
    uint8_t r = 0x42u;
    for (size_t i = 0; i < len; i++) {
        buf[i] ^= r;
        r = (r & 1u) ? (uint8_t)((r >> 1) ^ 0xB8u) : (uint8_t)(r >> 1);
    }
}

static int ezsp_should_stop(void) {
    pthread_mutex_lock(&ezsp_state_mu);
    int stop = ezsp_want_stop;
    pthread_mutex_unlock(&ezsp_state_mu);
    return stop;
}

static void ezsp_drain_wake_pipe(int wake_fd) {
    if (wake_fd < 0) return;
    uint8_t drain[64];
    for (int i = 0; i < 4; i++) {
        ssize_t n = read(wake_fd, drain, sizeof drain);
        if (n <= 0) break;
    }
}

static int write_all_bounded(int fd, const uint8_t *data, size_t len, uint64_t deadline_ms) {
    size_t sent = 0;
    while (sent < len) {
        ssize_t n = write(fd, data + sent, len - sent);
        if (n > 0) { sent += (size_t)n; continue; }
        if (n < 0 && errno == EINTR) continue;
        if (n < 0 && (errno == EAGAIN || errno == EWOULDBLOCK)) {
            uint64_t now = monotonic_ms();
            if (now >= deadline_ms) return -1;
            struct pollfd pfd = { .fd = fd, .events = POLLOUT };
            int wait = (int)((deadline_ms - now) > 1000u ? 1000u : (deadline_ms - now));
            if (poll(&pfd, 1, wait) <= 0) return -1;
            continue;
        }
        return -1;
    }
    return 0;
}

static void ezsp_close_uart(int *fd) {
    if (fd && *fd >= 0) {
        (void)ioctl(*fd, TIOCNXCL);
        close(*fd);
        *fd = -1;
    }
}

static int ezsp_configure_tty(int fd, ezsp_mode_t mode) {
    struct termios tio;
    if (tcgetattr(fd, &tio) != 0) return -1;
    cfmakeraw(&tio);
    tio.c_cflag |= (CLOCAL | CREAD);
    tio.c_cflag &= ~(PARENB | CSTOPB | CSIZE | CRTSCTS);
    tio.c_cflag |= CS8;
    tio.c_iflag &= ~(IXON | IXOFF | IXANY);

    speed_t baud = B115200;
    if (mode == EZSP_MODE_115200_XON) {
        baud = B115200;
        tio.c_iflag |= (IXON | IXOFF);
        tio.c_cc[VSTART] = ASH_XON;
        tio.c_cc[VSTOP]  = ASH_XOFF;
    } else if (mode == EZSP_MODE_115200_RTS) {
        baud = B115200;
        tio.c_cflag |= CRTSCTS;
    } else if (mode == EZSP_MODE_57600_XON) {
        baud = B57600;
        tio.c_iflag |= (IXON | IXOFF);
        tio.c_cc[VSTART] = ASH_XON;
        tio.c_cc[VSTOP]  = ASH_XOFF;
    } else {
        return -1;
    }
    if (cfsetispeed(&tio, baud) != 0 || cfsetospeed(&tio, baud) != 0) return -1;
    // With O_NONBLOCK, VMIN=1/VTIME=0 guarantees empty reads return EAGAIN rather than 0.
    tio.c_cc[VMIN]  = 1;
    tio.c_cc[VTIME] = 0;
    if (tcsetattr(fd, TCSANOW, &tio) != 0) return -1;
    (void)tcflush(fd, TCIOFLUSH);
    return 0;
}

static void ezsp_scan_fd_dir(const char *fd_dir_path, dev_t target_rdev,
                             int *found, int *incomplete, int *saw_entry) {
    DIR *fdd = opendir(fd_dir_path);
    if (!fdd) {
        if (errno != ENOENT && errno != ESRCH) *incomplete = 1;
        return;
    }
    int dfd = dirfd(fdd);
    if (dfd < 0) {
        *incomplete = 1;
        closedir(fdd);
        return;
    }
    struct dirent *fe;
    while (!*found && (fe = readdir(fdd)) != NULL) {
        if (fe->d_name[0] < '0' || fe->d_name[0] > '9') continue;
        if (saw_entry) *saw_entry = 1;
        struct stat fst;
        if (fstatat(dfd, fe->d_name, &fst, 0) != 0) {
            if (errno != ENOENT && errno != EBADF && errno != ESRCH) *incomplete = 1;
            continue;
        }
        if (S_ISCHR(fst.st_mode) && fst.st_rdev == target_rdev) {
            *found = 1;
            break;
        }
    }
    closedir(fdd);
}

// Scan <proc>/<pid>/fd/* (and <proc>/<pid>/task/<tid>/fd/* when <proc>/<pid>/fd has no entries,
// such as a live thread whose thread-group leader has exited) for any other process or thread
// holding the same character device (including an ordinary open() without flock or TIOCEXCL).
// Skipping task/<tid>/fd when the thread-group leader's fd table is populated avoids re-statting
// ~100k shared thread descriptors on Android panels (~1.8 s -> ~60 ms on NSPanel Pro).
// Returns 1 if another process/thread holds it, 0 only if the full scan completed with zero live
// holders, or -1 if /proc or any live process/thread's fd table or fd stat could not be read.
static int ezsp_has_external_holder(dev_t target_rdev) {
    const char *proc_root = ezsp_proc_root();
    DIR *proc = opendir(proc_root);
    if (!proc) return -1;
    pid_t self = getpid();
    int found = 0, incomplete = 0;
    struct dirent *de;
    while (!found && (de = readdir(proc)) != NULL) {
        uint64_t pid_u64 = 0;
        if (parse_u64(de->d_name, 1, INT_MAX, &pid_u64) != 0 || (pid_t)pid_u64 == self) continue;
        char path[PATH_MAX];
        int n = snprintf(path, sizeof path, "%s/%llu/fd", proc_root, (unsigned long long)pid_u64);
        if (n < 0 || (size_t)n >= sizeof path) { incomplete = 1; continue; }
        int saw_fd = 0;
        ezsp_scan_fd_dir(path, target_rdev, &found, &incomplete, &saw_fd);
        if (found) break;
        if (saw_fd) continue;

        n = snprintf(path, sizeof path, "%s/%llu/task", proc_root, (unsigned long long)pid_u64);
        if (n < 0 || (size_t)n >= sizeof path) { incomplete = 1; continue; }
        DIR *tasks = opendir(path);
        if (!tasks) {
            if (errno != ENOENT && errno != ESRCH) incomplete = 1;
            continue;
        }
        struct dirent *te;
        while (!found && (te = readdir(tasks)) != NULL) {
            uint64_t tid_u64 = 0;
            if (parse_u64(te->d_name, 1, INT_MAX, &tid_u64) != 0 || tid_u64 == pid_u64) continue;
            n = snprintf(path, sizeof path, "%s/%llu/task/%llu/fd", proc_root,
                         (unsigned long long)pid_u64, (unsigned long long)tid_u64);
            if (n < 0 || (size_t)n >= sizeof path) { incomplete = 1; continue; }
            ezsp_scan_fd_dir(path, target_rdev, &found, &incomplete, NULL);
        }
        closedir(tasks);
    }
    closedir(proc);
    if (found) return 1;
    return incomplete ? -1 : 0;
}

// Strict exclusivity: fixed node with O_NOFOLLOW, verified S_ISCHR, fail-closed /proc
// external-holder guard before open() and re-checked after TIOCEXCL before tcsetattr/tcflush,
// plus non-blocking flock.
static int ezsp_open_uart(ezsp_mode_t mode, ezsp_state_t *err_state) {
    const char *path = ezsp_uart_path();
    struct stat pre;
    if (lstat(path, &pre) != 0 || !S_ISCHR(pre.st_mode)) {
        *err_state = EZSP_STATE_UNAVAILABLE;
        return -1;
    }
    int holder = ezsp_has_external_holder(pre.st_rdev);
    if (holder != 0) {
        *err_state = (holder > 0) ? EZSP_STATE_BUSY : EZSP_STATE_ERROR;
        return -1;
    }
    int fd = open(path, O_RDWR | O_NOCTTY | O_NONBLOCK | O_CLOEXEC | O_NOFOLLOW);
    if (fd < 0) {
        *err_state = (errno == EBUSY) ? EZSP_STATE_BUSY : EZSP_STATE_UNAVAILABLE;
        return -1;
    }
    struct stat st;
    if (fstat(fd, &st) != 0 || !S_ISCHR(st.st_mode) || st.st_rdev != pre.st_rdev) {
        close(fd);
        *err_state = EZSP_STATE_UNAVAILABLE;
        return -1;
    }
    if (flock(fd, LOCK_EX | LOCK_NB) != 0) {
        int e = errno;
        close(fd);
        *err_state = (e == EWOULDBLOCK || e == EAGAIN || e == EBUSY) ? EZSP_STATE_BUSY : EZSP_STATE_UNAVAILABLE;
        return -1;
    }
    if (ioctl(fd, TIOCEXCL) != 0) {
        int e = errno;
        close(fd);
        *err_state = (e == EBUSY) ? EZSP_STATE_BUSY : EZSP_STATE_UNAVAILABLE;
        return -1;
    }
    // Re-check after TIOCEXCL (which blocks any future open) and before tcsetattr/tcflush.
    holder = ezsp_has_external_holder(st.st_rdev);
    if (holder != 0) {
        ezsp_close_uart(&fd);
        *err_state = (holder > 0) ? EZSP_STATE_BUSY : EZSP_STATE_ERROR;
        return -1;
    }
    if (ezsp_configure_tty(fd, mode) != 0) {
        ezsp_close_uart(&fd);
        *err_state = EZSP_STATE_UNAVAILABLE;
        return -1;
    }
    return fd;
}

static int ash_send_raw(ezsp_link_t *link, const uint8_t *raw, size_t raw_len, int lead_cancel) {
    uint8_t wire[ASH_MAX_STUFFED];
    size_t wire_len = ash_stuff_frame(raw, raw_len, lead_cancel, wire, sizeof wire);
    if (!wire_len) return -1;
    if (write_all_bounded(link->fd, wire, wire_len, monotonic_ms() + cfg_ash_timeout_ms) != 0) {
        link->errors++;
        return -1;
    }
    link->tx_frames++;
    return 0;
}

static int ash_send_ack(ezsp_link_t *link) {
    uint8_t ack = (uint8_t)(0x80u | (link->ash_rx_seq & 7u));
    return ash_send_raw(link, &ack, 1u, 0);
}

static int ash_send_nak(ezsp_link_t *link) {
    uint8_t nak = (uint8_t)(0xA0u | (link->ash_rx_seq & 7u));
    return ash_send_raw(link, &nak, 1u, 0);
}

// Feed one byte into the ASHv2 RX unstuffing/CRC state machine.
// Sets link->need_nak when a DATA frame fails CRC so the caller requests retransmission.
static size_t ash_rx_byte(ezsp_link_t *link, uint8_t b, uint8_t *out_frame, size_t out_cap) {
    if (b == ASH_XON || b == ASH_XOFF) return 0;
    if (b == ASH_WAKE && link->rx_len == 0 && !link->rx_escaped && !link->rx_discard) return 0;
    if (b == ASH_CANCEL) {
        link->rx_len = 0; link->rx_escaped = 0; link->rx_discard = 0;
        return 0;
    }
    if (b == ASH_SUBST) {
        link->rx_discard = 1; link->rx_escaped = 0;
        return 0;
    }
    if (b == ASH_FLAG) {
        size_t n = link->rx_len;
        int bad = link->rx_discard || link->rx_escaped;
        link->rx_len = 0; link->rx_escaped = 0; link->rx_discard = 0;
        if (bad || n < 3u) {
            if (bad && n > 0 && (link->rx_buf[0] & 0x80u) == 0u) link->need_nak = 1;
            return 0;
        }
        uint16_t got_crc = (uint16_t)(((uint16_t)link->rx_buf[n - 2u] << 8) | link->rx_buf[n - 1u]);
        if (ash_crc16(link->rx_buf, n - 2u) != got_crc) {
            link->errors++;
            if ((link->rx_buf[0] & 0x80u) == 0u) link->need_nak = 1;
            return 0;
        }
        size_t body = n - 2u;
        if (body > out_cap) return 0;
        memcpy(out_frame, link->rx_buf, body);
        link->rx_frames++;
        return body;
    }
    if (link->rx_discard) return 0;
    if (b == ASH_ESC) { link->rx_escaped = 1; return 0; }
    if (link->rx_escaped) { b ^= 0x20u; link->rx_escaped = 0; }
    if (link->rx_len >= ASH_MAX_RAW) {
        link->rx_discard = 1; link->errors++;
        return 0;
    }
    link->rx_buf[link->rx_len++] = b;
    return 0;
}

// Read next valid ASH frame until deadline_ms with bounded per-wake RX draining.
// Returns >0 frame len, 0 on timeout or stop/wake interruption, -1 on UART hangup/I/O error.
static ssize_t ash_read_frame(ezsp_link_t *link, uint8_t *out_frame, size_t out_cap,
                              uint64_t deadline_ms, int check_stop) {
    for (;;) {
        if (check_stop && ezsp_should_stop()) return 0;
        uint64_t now = monotonic_ms();
        if (now >= deadline_ms) return 0;

        struct pollfd pfds[2];
        nfds_t nfds = 1;
        pfds[0].fd = link->fd;
        pfds[0].events = POLLIN;
        pfds[0].revents = 0;
        if (link->wake_fd >= 0) {
            pfds[1].fd = link->wake_fd;
            pfds[1].events = POLLIN;
            pfds[1].revents = 0;
            nfds = 2;
        }
        uint64_t rem = deadline_ms - now;
        int wait_ms = (int)(rem > 200u ? 200u : rem);
        int pr = poll(pfds, nfds, wait_ms);
        if (pr < 0) {
            if (errno == EINTR) continue;
            return -1;
        }
        if (pr == 0) continue;
        if (nfds == 2 && (pfds[1].revents & POLLIN)) {
            // Drain wake pipe immediately so a pending join wake never spins poll().
            ezsp_drain_wake_pipe(link->wake_fd);
            if (check_stop && ezsp_should_stop()) return 0;
        }
        if (pfds[0].revents & (POLLERR | POLLHUP | POLLNVAL)) return -1;
        if (pfds[0].revents & POLLIN) {
            for (size_t budget = 0; budget < ASH_RX_DRAIN_CAP; budget++) {
                if (check_stop && ezsp_should_stop()) return 0;
                if (monotonic_ms() >= deadline_ms) return 0;
                uint8_t byte;
                ssize_t n = read(link->fd, &byte, 1u);
                if (n == 1) {
                    size_t flen = ash_rx_byte(link, byte, out_frame, out_cap);
                    if (link->need_nak) {
                        link->need_nak = 0;
                        if (ash_send_nak(link) != 0) return -1;
                    }
                    if (flen > 0) return (ssize_t)flen;
                    continue;
                }
                if (n == 0) break; // Healthy non-blocking empty read; POLLHUP handles hangup.
                if (errno == EINTR) continue;
                if (errno == EAGAIN || errno == EWOULDBLOCK) break;
                return -1;
            }
        }
    }
}

static int ezsp_read_status(const ezsp_link_t *link, const uint8_t *payload, size_t len,
                            size_t *offset, uint32_t *out_status) {
    if (link->protocol_version >= 14u) {
        if (*offset + 4u > len) return -1;
        const uint8_t *p = payload + *offset;
        *out_status = (uint32_t)p[0] | ((uint32_t)p[1] << 8) |
                      ((uint32_t)p[2] << 16) | ((uint32_t)p[3] << 24);
        *offset += 4u;
        return 0;
    }
    if (*offset + 1u > len) return -1;
    *out_status = payload[*offset];
    *offset += 1u;
    return 0;
}

static int ezsp_status_is_ok(const ezsp_link_t *l, uint32_t s) {
    return (l->protocol_version >= 14u) ? (s == SL_STATUS_OK) : (s == EMBER_SUCCESS);
}
static int ezsp_status_is_network_up(const ezsp_link_t *l, uint32_t s) {
    return (l->protocol_version >= 14u) ? (s == SL_STATUS_NETWORK_UP) : (s == EMBER_NETWORK_UP);
}
static int ezsp_status_is_network_down(const ezsp_link_t *l, uint32_t s) {
    return (l->protocol_version >= 14u) ? (s == SL_STATUS_NETWORK_DOWN) : (s == EMBER_NETWORK_DOWN);
}
static int ezsp_status_is_not_joined(const ezsp_link_t *l, uint32_t s) {
    return (l->protocol_version >= 14u) ? (s == SL_STATUS_NOT_JOINED) : (s == EMBER_NOT_JOINED);
}
static int ezsp_status_is_unsupported_router(const ezsp_link_t *l, uint32_t s) {
    if (l->protocol_version >= 14u) return s == SL_STATUS_NOT_SUPPORTED || s == SL_STATUS_INVALID_PARAMETER;
    return s == EMBER_INVALID_CALL || s == EMBER_LIBRARY_NOT_PRESENT;
}

static void ezsp_record_candidate(ezsp_link_t *link, const ezsp_candidate_t *cand) {
    if (cand->channel < 11u || cand->channel > 26u) return;
    for (size_t i = 0; i < link->candidate_count; i++) {
        ezsp_candidate_t *cur = &link->candidates[i];
        if (cur->channel == cand->channel && cur->pan_id == cand->pan_id &&
            memcmp(cur->extended_pan_id, cand->extended_pan_id, 8u) == 0) {
            if (cand->lqi > cur->lqi) *cur = *cand;
            return;
        }
    }
    if (link->candidate_count < EZSP_MAX_CANDIDATES) {
        link->candidates[link->candidate_count++] = *cand;
        return;
    }
    size_t worst = 0;
    for (size_t i = 1; i < EZSP_MAX_CANDIDATES; i++)
        if (link->candidates[i].lqi < link->candidates[worst].lqi) worst = i;
    if (cand->lqi > link->candidates[worst].lqi) link->candidates[worst] = *cand;
}

static void ezsp_handle_callback(ezsp_link_t *link, uint16_t frame_id,
                                 const uint8_t *params, size_t plen) {
    if (frame_id == EZSP_CB_STACK_STATUS) {
        size_t off = 0; uint32_t st = 0;
        if (ezsp_read_status(link, params, plen, &off, &st) == 0) {
            if (ezsp_status_is_network_up(link, st)) link->saw_network_up = 1;
            else if (ezsp_status_is_network_down(link, st)) link->saw_network_down = 1;
        }
    } else if (frame_id == EZSP_CB_NETWORK_FOUND && link->collecting_scan) {
        if (plen >= 15u) {
            uint8_t allowing_join = params[11];
            if (allowing_join) {
                ezsp_candidate_t cand;
                memset(&cand, 0, sizeof cand);
                cand.channel = params[0];
                cand.pan_id = (uint16_t)params[1] | ((uint16_t)params[2] << 8);
                memcpy(cand.extended_pan_id, params + 3, 8u);
                cand.nwk_update_id = params[13];
                cand.lqi = params[14];
                ezsp_record_candidate(link, &cand);
            }
        }
    } else if (frame_id == EZSP_CB_SCAN_COMPLETE) {
        // scanCompleteHandler: channel(1) + status(1 or 4).
        size_t off = 1u; uint32_t st = 0;
        if (plen >= 2u && ezsp_read_status(link, params, plen, &off, &st) == 0) {
            link->scan_status_ok = ezsp_status_is_ok(link, st);
        } else {
            link->scan_status_ok = 0;
        }
        link->saw_scan_complete = 1;
    }
}

static int ezsp_parse_frame(const ezsp_link_t *link, const uint8_t *data, size_t len,
                            uint8_t *seq, uint8_t *fc_lo, uint16_t *frame_id,
                            const uint8_t **params, size_t *plen) {
    if (link->use_legacy_header) {
        if (len < 3u) return -1;
        *seq = data[0]; *fc_lo = data[1]; *frame_id = data[2];
        *params = data + 3u; *plen = len - 3u;
        return 0;
    }
    if (len < 5u) return -1;
    *seq = data[0]; *fc_lo = data[1];
    *frame_id = (uint16_t)data[3] | ((uint16_t)data[4] << 8);
    *params = data + 5u; *plen = len - 5u;
    return 0;
}

// Single authoritative ASH frame receiver shared by synchronous transactions, async waits, and
// the background worker loop. Owns sequence checks, duplicate ACK, out-of-sequence NAK,
// de-randomization, callbackPending tracking, EZSP_CMD_CALLBACK responses, and async callbacks.
static ash_rx_result_t ash_handle_rx_frame(ezsp_link_t *link, uint8_t *rx_frame, size_t flen,
                                           int expecting_resp, uint8_t expected_ack,
                                           uint8_t match_seq, uint16_t match_cmd_id,
                                           int *acked_io, uint8_t *resp_out, size_t resp_cap,
                                           size_t *resp_len_out) {
    uint8_t rctrl = rx_frame[0];
    if (rctrl == ASH_CTRL_ERROR) {
        link->errors++;
        return ASH_RX_ERROR;
    }
    if ((rctrl & 0xE0u) == 0x80u) {
        if (expecting_resp && acked_io && (rctrl & 7u) == expected_ack && !*acked_io) {
            *acked_io = 1;
            link->ash_tx_seq = expected_ack;
            return ASH_RX_ACK;
        }
        return ASH_RX_NONE;
    }
    if ((rctrl & 0xE0u) == 0xA0u) {
        link->errors++;
        return ASH_RX_NAK;
    }
    if ((rctrl & 0x80u) != 0x00u || flen < 2u) return ASH_RX_NONE;

    uint8_t frm_num = (uint8_t)((rctrl >> 4) & 7u);
    uint8_t re_tx   = (uint8_t)((rctrl >> 3) & 1u);
    uint8_t ack_num = (uint8_t)(rctrl & 7u);
    if (expecting_resp && acked_io && ack_num == expected_ack && !*acked_io) {
        *acked_io = 1;
        link->ash_tx_seq = expected_ack;
    }
    if (re_tx && frm_num == ((link->ash_rx_seq - 1u) & 7u)) {
        return ash_send_ack(link) == 0 ? ASH_RX_NONE : ASH_RX_ERROR;
    }
    if (frm_num != link->ash_rx_seq) {
        link->errors++;
        return ash_send_nak(link) == 0 ? ASH_RX_NONE : ASH_RX_ERROR;
    }
    link->ash_rx_seq = (uint8_t)((link->ash_rx_seq + 1u) & 7u);
    if (ash_send_ack(link) != 0) return ASH_RX_ERROR;

    size_t pay_len = flen - 1u;
    ash_randomize(rx_frame + 1u, pay_len);

    uint8_t rseq = 0, rfc = 0;
    uint16_t rid = 0;
    const uint8_t *rparams = NULL;
    size_t rplen = 0;
    if (ezsp_parse_frame(link, rx_frame + 1u, pay_len, &rseq, &rfc, &rid, &rparams, &rplen) != 0) {
        link->errors++;
        return ASH_RX_NONE;
    }
    if (rfc & 0x04u) link->callback_pending = 1;

    if (expecting_resp && (rfc & 0x80u) && rseq == match_seq) {
        uint8_t cb_type = (uint8_t)(rfc & 0x18u);
        if (match_cmd_id == EZSP_CMD_CALLBACK) {
            // UG100: response to callback (0x0006) is either noCallbacks (cb_type=0x00, 0x0007)
            // or a synchronous callback (cb_type=0x08). Asynchronous callbacks (cb_type=0x10) must
            // not complete the pending CALLBACK transaction even when sequences coincide.
            if (cb_type == 0x00u && rid == EZSP_CB_NO_CALLBACKS) {
                if (acked_io && !*acked_io) { *acked_io = 1; link->ash_tx_seq = expected_ack; }
                return ASH_RX_NO_CALLBACKS;
            }
            if (cb_type == 0x08u) {
                if (acked_io && !*acked_io) { *acked_io = 1; link->ash_tx_seq = expected_ack; }
                ezsp_handle_callback(link, rid, rparams, rplen);
                return ASH_RX_CALLBACK_DONE;
            }
        } else if (cb_type == 0x00u && rid == match_cmd_id) {
            if (acked_io && !*acked_io) { *acked_io = 1; link->ash_tx_seq = expected_ack; }
            if (rplen > resp_cap) return ASH_RX_ERROR;
            if (rplen > 0 && resp_out) memcpy(resp_out, rparams, rplen);
            if (resp_len_out) *resp_len_out = rplen;
            return ASH_RX_RESPONSE;
        }
    }

    ezsp_handle_callback(link, rid, rparams, rplen);
    return ASH_RX_NONE;
}

static int ash_reset_link(ezsp_link_t *link) {
    link->rx_len = 0; link->rx_escaped = 0; link->rx_discard = 0; link->need_nak = 0;
    uint8_t rst = ASH_CTRL_RST;
    uint8_t frame[ASH_MAX_RAW];
    for (unsigned attempt = 0; attempt < 2u; attempt++) {
        if (ash_send_raw(link, &rst, 1u, 1) != 0) return -1;
        uint64_t deadline = monotonic_ms() + cfg_ash_timeout_ms;
        for (;;) {
            ssize_t n = ash_read_frame(link, frame, sizeof frame, deadline, 0);
            if (n < 0) return -1;
            if (n == 0) break;
            if (n >= 3 && frame[0] == ASH_CTRL_RSTACK && frame[1] == 0x02u) {
                link->ash_tx_seq = 0; link->ash_rx_seq = 0; link->ezsp_seq = 0;
                link->protocol_version = 4u; link->use_legacy_header = 1;
                return 0;
            }
        }
    }
    return -1;
}

// Send one EZSP command over ASH DATA and wait for its matching response.
// Returns >=0 on success (response length, or 1/0 for EZSP_CMD_CALLBACK),
// EZSP_TX_TIMEOUT (-1) on silent timeout/stop, or EZSP_TX_FATAL (-2) on confirmed ASH/UART failure.
enum { EZSP_TX_FATAL = -2, EZSP_TX_TIMEOUT = -1 };

static ssize_t ezsp_transact(ezsp_link_t *link, uint16_t cmd_id,
                             const uint8_t *req_params, size_t req_len,
                             uint8_t *resp_params, size_t resp_cap) {
    // Hard guard: ezspLaunchStandaloneBootloader (0x008F) is never permitted in zero-flash mode.
    if (cmd_id == 0x008Fu) return EZSP_TX_FATAL;

    uint8_t ezsp_pkt[ASH_MAX_RAW];
    size_t hdr_len = link->use_legacy_header ? 3u : 5u;
    if (hdr_len + req_len > ASH_MAX_RAW - 4u) return EZSP_TX_FATAL;

    uint8_t seq = link->ezsp_seq++;
    ezsp_pkt[0] = seq;
    ezsp_pkt[1] = 0x00u;
    if (link->use_legacy_header) {
        ezsp_pkt[2] = (uint8_t)(cmd_id & 0xFFu);
    } else {
        ezsp_pkt[2] = 0x01u; // EZSP_EXTENDED_FRAME_FORMAT_VERSION
        ezsp_pkt[3] = (uint8_t)(cmd_id & 0xFFu);
        ezsp_pkt[4] = (uint8_t)(cmd_id >> 8);
    }
    if (req_len > 0) memcpy(ezsp_pkt + hdr_len, req_params, req_len);
    size_t ezsp_len = hdr_len + req_len;

    uint8_t data_frame[ASH_MAX_RAW], rx_frame[ASH_MAX_RAW];
    uint8_t expected_ack = (uint8_t)((link->ash_tx_seq + 1u) & 7u);

    for (unsigned attempt = 0; attempt < ASH_MAX_RETRIES; attempt++) {
        uint8_t ctrl = (uint8_t)(((link->ash_tx_seq & 7u) << 4) |
                                 (attempt > 0 ? 0x08u : 0x00u) |
                                 (link->ash_rx_seq & 7u));
        data_frame[0] = ctrl;
        memcpy(data_frame + 1u, ezsp_pkt, ezsp_len);
        ash_randomize(data_frame + 1u, ezsp_len);
        if (ash_send_raw(link, data_frame, 1u + ezsp_len, 0) != 0) return EZSP_TX_FATAL;

        uint64_t deadline = monotonic_ms() + cfg_cmd_timeout_ms;
        int acked = 0;
        for (;;) {
            ssize_t n = ash_read_frame(link, rx_frame, sizeof rx_frame, deadline, link->wake_fd >= 0);
            if (n < 0) return EZSP_TX_FATAL;
            if (n == 0) {
                if (link->wake_fd >= 0 && ezsp_should_stop()) return EZSP_TX_TIMEOUT;
                if (acked) { link->errors++; return EZSP_TX_TIMEOUT; }
                break; // unacked timeout -> retry DATA frame
            }
            size_t rlen = 0;
            ash_rx_result_t res = ash_handle_rx_frame(link, rx_frame, (size_t)n, 1, expected_ack,
                                                      seq, cmd_id, &acked, resp_params, resp_cap, &rlen);
            if (res == ASH_RX_RESPONSE) return (ssize_t)rlen;
            if (res == ASH_RX_CALLBACK_DONE) return 1;
            if (res == ASH_RX_NO_CALLBACKS) return 0;
            if (res == ASH_RX_ERROR) return EZSP_TX_FATAL;
            if (res == ASH_RX_NAK) break; // retransmit
        }
    }
    link->errors++;
    return EZSP_TX_TIMEOUT;
}

static int ezsp_drain_callbacks(ezsp_link_t *link) {
    for (int i = 0; i < 16 && link->callback_pending; i++) {
        link->callback_pending = 0;
        ssize_t r = ezsp_transact(link, EZSP_CMD_CALLBACK, NULL, 0u, NULL, 0u);
        if (r < 0) return -1;
        if (r == 0) { link->callback_pending = 0; break; } // EZSP_CB_NO_CALLBACKS
    }
    return 0;
}

static int ezsp_negotiate_version(ezsp_link_t *link, ezsp_snapshot_t *snap) {
    uint8_t desired = 4u, resp[16];
    ssize_t n = ezsp_transact(link, EZSP_CMD_VERSION, &desired, 1u, resp, sizeof resp);
    if (n < 4) return -1;
    uint8_t proto = resp[0], stype = resp[1];
    uint16_t sver = (uint16_t)resp[2] | ((uint16_t)resp[3] << 8);
    if (proto < 4u || proto > 20u) return -1;

    link->protocol_version = proto;
    link->use_legacy_header = (proto < 8u) ? 1 : 0;
    if (proto != desired) {
        n = ezsp_transact(link, EZSP_CMD_VERSION, &proto, 1u, resp, sizeof resp);
        if (n < 4 || resp[0] != proto) return -1;
        stype = resp[1];
        sver = (uint16_t)resp[2] | ((uint16_t)resp[3] << 8);
    }
    snap->protocol_version = proto;
    snap->stack_type = stype;
    snap->stack_version = sver;
    return 0;
}

// Query EUI-64 and active network parameters. Returns 0 on transport success, -1 on I/O failure.
static int ezsp_query_identity_and_network(ezsp_link_t *link, ezsp_snapshot_t *snap) {
    uint8_t resp[64];
    ssize_t n = ezsp_transact(link, EZSP_CMD_GET_EUI64, NULL, 0u, resp, sizeof resp);
    if (n < 8) return -1;
    memcpy(snap->eui64, resp, 8u);
    snap->has_eui64 = 1;

    n = ezsp_transact(link, EZSP_CMD_NETWORK_STATE, NULL, 0u, resp, sizeof resp);
    if (n < 1) return -1;
    uint8_t nstate = resp[0];
    if (nstate == 2u || nstate == 3u) snap->joined = 1;
    else if (nstate == 0u) ezsp_clear_network(snap);

    n = ezsp_transact(link, EZSP_CMD_GET_NETWORK_PARAMETERS, NULL, 0u, resp, sizeof resp);
    if (n < 1) return -1;
    size_t off = 0; uint32_t st = 0;
    if (ezsp_read_status(link, resp, (size_t)n, &off, &st) != 0) return -1;

    if (ezsp_status_is_ok(link, st) && off + 21u <= (size_t)n) {
        uint8_t node_type = resp[off];
        const uint8_t *params = resp + off + 1u;
        uint16_t pan = (uint16_t)params[8] | ((uint16_t)params[9] << 8);
        uint8_t ch = params[11];
        if (node_type != EZSP_NODE_TYPE_UNKNOWN && pan != 0xFFFFu && ch >= 11u && ch <= 26u) {
            snap->joined = 1;
            snap->node_type = node_type;
            snap->has_pan = 1;
            snap->pan_id = pan;
            snap->has_epid = 1;
            memcpy(snap->extended_pan_id, params, 8u);
            snap->channel = ch;
        } else {
            ezsp_clear_network(snap);
        }
    } else if (ezsp_status_is_not_joined(link, st)) {
        ezsp_clear_network(snap);
    }

    if (snap->joined == 1) {
        n = ezsp_transact(link, EZSP_CMD_GET_NODE_ID, NULL, 0u, resp, sizeof resp);
        if (n < 2) return -1;
        uint16_t nid = (uint16_t)resp[0] | ((uint16_t)resp[1] << 8);
        if (nid != 0xFFFEu && nid != 0xFFFFu) {
            snap->has_node = 1;
            snap->node_id = nid;
        } else {
            snap->has_node = 0;
            snap->node_id = 0;
        }
    } else {
        snap->has_node = 0;
        snap->node_id = 0;
    }
    return 0;
}

static int ezsp_connect_link(ezsp_mode_t req_mode, ezsp_link_t *link,
                             ezsp_snapshot_t *snap, ezsp_state_t *err_state) {
    static const ezsp_mode_t auto_order[] = {
        EZSP_MODE_115200_XON, EZSP_MODE_115200_RTS, EZSP_MODE_57600_XON,
    };
    const ezsp_mode_t *modes = (req_mode == EZSP_MODE_AUTO) ? auto_order : &req_mode;
    size_t count = (req_mode == EZSP_MODE_AUTO) ? 3u : 1u;

    *err_state = EZSP_STATE_RADIO_UNRESPONSIVE;
    for (size_t i = 0; i < count; i++) {
        memset(link, 0, sizeof *link);
        link->fd = -1;
        link->wake_fd = -1;
        link->active_mode = modes[i];

        ezsp_state_t open_err = EZSP_STATE_UNAVAILABLE;
        int fd = ezsp_open_uart(modes[i], &open_err);
        if (fd < 0) {
            *err_state = open_err;
            return -1;
        }
        link->fd = fd;
        if (ash_reset_link(link) == 0 && ezsp_negotiate_version(link, snap) == 0) {
            snap->mode = modes[i];
            return 0;
        }
        ezsp_close_uart(&link->fd);
        *err_state = EZSP_STATE_RADIO_UNRESPONSIVE;
    }
    return -1;
}

static void ezsp_publish_snapshot(const ezsp_snapshot_t *snap) {
    pthread_mutex_lock(&ezsp_state_mu);
    ezsp_snapshot_t next = *snap;
    if (next.state == EZSP_STATE_RUNNING && ezsp_want_join_seq > next.join_seq) {
        next.join_state = EZSP_JOIN_SEARCHING;
        next.join_seq = ezsp_join_req_seq;
    }
    ezsp_snap = next;
    pthread_mutex_unlock(&ezsp_state_mu);
}

// Wait until *flag becomes non-zero. Distinguishes transport/ASH failure from timeout or stop:
// returns EZSP_WAIT_OK (0), EZSP_WAIT_TIMEOUT (1 on deadline or stop), or EZSP_WAIT_IO_ERROR (-1).
enum { EZSP_WAIT_IO_ERROR = -1, EZSP_WAIT_OK = 0, EZSP_WAIT_TIMEOUT = 1 };

static int ezsp_wait_async(ezsp_link_t *link, const int *flag, uint64_t deadline_ms) {
    uint8_t rx_frame[ASH_MAX_RAW];
    while (!*flag) {
        if (ezsp_should_stop()) return EZSP_WAIT_TIMEOUT;
        if (link->callback_pending) {
            if (ezsp_drain_callbacks(link) != 0) return EZSP_WAIT_IO_ERROR;
            if (*flag) break;
        }
        uint64_t now = monotonic_ms();
        if (now >= deadline_ms) return EZSP_WAIT_TIMEOUT;
        ssize_t n = ash_read_frame(link, rx_frame, sizeof rx_frame, deadline_ms, 1);
        if (n < 0) return EZSP_WAIT_IO_ERROR;
        if (n == 0) {
            if (ezsp_should_stop() || monotonic_ms() >= deadline_ms) return EZSP_WAIT_TIMEOUT;
            continue;
        }
        if (ash_handle_rx_frame(link, rx_frame, (size_t)n, 0, 0, 0, 0, NULL, NULL, 0, NULL) == ASH_RX_ERROR)
            return EZSP_WAIT_IO_ERROR;
    }
    return EZSP_WAIT_OK;
}

// Execute Zigbee 3.0 EMBER_ROUTER join on the worker thread.
// Returns -1 on any UART/ASH transport failure so the worker closes/releases the UART through
// its single terminal path. Sets snap->state = EZSP_STATE_UNSUPPORTED_NCP on router refusal.
static int ezsp_run_join(ezsp_link_t *link, ezsp_snapshot_t *snap) {
    uint8_t resp[64];
    snap->join_state = EZSP_JOIN_SEARCHING;
    ezsp_publish_snapshot(snap);

    // 1. Leave any existing or stale network and clear old network parameters immediately.
    ssize_t n = ezsp_transact(link, EZSP_CMD_NETWORK_STATE, NULL, 0u, resp, sizeof resp);
    if (n < 1) { snap->join_state = EZSP_JOIN_FAILED; return -1; }
    if (resp[0] != 0u) {
        link->saw_network_down = 0;
        n = ezsp_transact(link, EZSP_CMD_LEAVE_NETWORK, NULL, 0u, resp, sizeof resp);
        if (n < 1) { snap->join_state = EZSP_JOIN_FAILED; return -1; }
        size_t off = 0; uint32_t st = 0;
        if (ezsp_read_status(link, resp, (size_t)n, &off, &st) == 0 && ezsp_status_is_ok(link, st)) {
            ezsp_clear_network(snap);
            ezsp_publish_snapshot(snap);
            if (ezsp_wait_async(link, &link->saw_network_down,
                                monotonic_ms() + cfg_cmd_timeout_ms) == EZSP_WAIT_IO_ERROR) {
                snap->join_state = EZSP_JOIN_FAILED;
                return -1;
            }
        }
    }
    if (ezsp_should_stop()) return 0;

    // 2. Configure standard Zigbee 3.0 Trust Center Link Key ("ZigBeeAlliance09").
    uint8_t sec[43];
    memset(sec, 0, sizeof sec);
    sec[0] = (uint8_t)(EZSP_Z3_JOIN_SECURITY_BITMASK & 0xFFu);
    sec[1] = (uint8_t)(EZSP_Z3_JOIN_SECURITY_BITMASK >> 8);
    memcpy(sec + 2, ZIGBEE_ALLIANCE_09_KEY, 16u);
    n = ezsp_transact(link, EZSP_CMD_SET_INITIAL_SECURITY, sec, sizeof sec, resp, sizeof resp);
    if (n < 1) { snap->join_state = EZSP_JOIN_FAILED; return -1; }
    {
        size_t off = 0; uint32_t st = 0;
        if (ezsp_read_status(link, resp, (size_t)n, &off, &st) != 0) {
            snap->join_state = EZSP_JOIN_FAILED;
            return 0;
        }
        if (ezsp_status_is_unsupported_router(link, st)) {
            ezsp_clear_network(snap);
            snap->join_state = EZSP_JOIN_UNSUPPORTED_NCP;
            snap->state = EZSP_STATE_UNSUPPORTED_NCP;
            return 0;
        }
        if (!ezsp_status_is_ok(link, st)) { snap->join_state = EZSP_JOIN_FAILED; return 0; }
    }

    // 3. Active scan across 2.4 GHz channels 11..26. Require clean scanCompleteHandler(OK).
    link->collecting_scan = 1;
    link->saw_scan_complete = 0;
    link->scan_status_ok = 0;
    link->candidate_count = 0;
    uint8_t scan_req[6] = {
        EZSP_ACTIVE_SCAN,
        (uint8_t)(EZSP_ALL_24GHZ_CHANNELS & 0xFFu),
        (uint8_t)((EZSP_ALL_24GHZ_CHANNELS >> 8) & 0xFFu),
        (uint8_t)((EZSP_ALL_24GHZ_CHANNELS >> 16) & 0xFFu),
        (uint8_t)((EZSP_ALL_24GHZ_CHANNELS >> 24) & 0xFFu),
        EZSP_SCAN_DURATION,
    };
    n = ezsp_transact(link, EZSP_CMD_START_SCAN, scan_req, sizeof scan_req, resp, sizeof resp);
    if (n < 1) { link->collecting_scan = 0; snap->join_state = EZSP_JOIN_FAILED; return -1; }
    {
        size_t off = 0; uint32_t st = 0;
        if (ezsp_read_status(link, resp, (size_t)n, &off, &st) != 0 || !ezsp_status_is_ok(link, st)) {
            link->collecting_scan = 0;
            snap->join_state = EZSP_JOIN_FAILED;
            return 0;
        }
    }
    int scan_waited = ezsp_wait_async(link, &link->saw_scan_complete, monotonic_ms() + cfg_join_timeout_ms);
    link->collecting_scan = 0;
    if (scan_waited == EZSP_WAIT_IO_ERROR) {
        snap->join_state = EZSP_JOIN_FAILED;
        return -1;
    }
    if (ezsp_should_stop()) return 0;
    if (scan_waited != EZSP_WAIT_OK || !link->scan_status_ok) {
        snap->join_state = EZSP_JOIN_FAILED;
        return 0;
    }
    if (link->candidate_count == 0) {
        snap->join_state = EZSP_JOIN_NO_NETWORK;
        return 0;
    }

    for (size_t i = 0; i < link->candidate_count; i++) {
        for (size_t j = i + 1; j < link->candidate_count; j++) {
            if (link->candidates[j].lqi > link->candidates[i].lqi) {
                ezsp_candidate_t tmp = link->candidates[i];
                link->candidates[i] = link->candidates[j];
                link->candidates[j] = tmp;
            }
        }
    }

    // 4. Attempt EMBER_ROUTER join on open candidates (best LQI first).
    for (size_t i = 0; i < link->candidate_count; i++) {
        if (ezsp_should_stop()) return 0;
        const ezsp_candidate_t *c = &link->candidates[i];
        uint8_t jreq[21];
        memset(jreq, 0, sizeof jreq);
        jreq[0] = EZSP_NODE_TYPE_ROUTER;
        memcpy(jreq + 1, c->extended_pan_id, 8u);
        jreq[9]  = (uint8_t)(c->pan_id & 0xFFu);
        jreq[10] = (uint8_t)(c->pan_id >> 8);
        jreq[11] = 8u;
        jreq[12] = c->channel;
        jreq[16] = c->nwk_update_id;
        jreq[17] = (uint8_t)(EZSP_ALL_24GHZ_CHANNELS & 0xFFu);
        jreq[18] = (uint8_t)((EZSP_ALL_24GHZ_CHANNELS >> 8) & 0xFFu);
        jreq[19] = (uint8_t)((EZSP_ALL_24GHZ_CHANNELS >> 16) & 0xFFu);
        jreq[20] = (uint8_t)((EZSP_ALL_24GHZ_CHANNELS >> 24) & 0xFFu);

        link->saw_network_up = 0;
        n = ezsp_transact(link, EZSP_CMD_JOIN_NETWORK, jreq, sizeof jreq, resp, sizeof resp);
        if (n < 1) { snap->join_state = EZSP_JOIN_FAILED; return -1; }
        size_t off = 0; uint32_t st = 0;
        if (ezsp_read_status(link, resp, (size_t)n, &off, &st) != 0) continue;
        if (ezsp_status_is_unsupported_router(link, st)) {
            ezsp_clear_network(snap);
            snap->join_state = EZSP_JOIN_UNSUPPORTED_NCP;
            snap->state = EZSP_STATE_UNSUPPORTED_NCP;
            return 0;
        }
        if (!ezsp_status_is_ok(link, st)) continue;

        int join_waited = ezsp_wait_async(link, &link->saw_network_up, monotonic_ms() + cfg_join_timeout_ms);
        if (join_waited == EZSP_WAIT_IO_ERROR) {
            snap->join_state = EZSP_JOIN_FAILED;
            return -1;
        }
        if (ezsp_should_stop()) return 0;
        if (join_waited == EZSP_WAIT_OK) {
            if (ezsp_query_identity_and_network(link, snap) != 0) {
                snap->join_state = EZSP_JOIN_FAILED;
                return -1;
            }
            snap->join_state = (snap->joined == 1) ? EZSP_JOIN_JOINED : EZSP_JOIN_FAILED;
            return 0;
        }
    }
    snap->join_state = EZSP_JOIN_FAILED;
    return 0;
}

typedef struct { ezsp_link_t link; ezsp_snapshot_t snap; } ezsp_worker_arg_t;

static void *ezsp_worker_main(void *raw_arg) {
    ezsp_worker_arg_t *arg = (ezsp_worker_arg_t *)raw_arg;
    ezsp_link_t link = arg->link;
    ezsp_snapshot_t snap = arg->snap;
    free(arg);

    unsigned keepalive_failures = 0;
    uint8_t rx_frame[ASH_MAX_RAW], resp[64];

    for (;;) {
        int do_stop = 0;
        uint64_t join_seq = 0;
        pthread_mutex_lock(&ezsp_state_mu);
        do_stop = ezsp_want_stop;
        if (!do_stop && ezsp_want_join_seq) {
            join_seq = ezsp_want_join_seq;
            ezsp_want_join_seq = 0;
        }
        snap.rx_frames = link.rx_frames;
        snap.tx_frames = link.tx_frames;
        snap.errors = link.errors;
        // If a newer EZSPJOIN arrived while the previous join ran, never publish the superseded
        // request's terminal join_state; advertise the newer seq as searching and run it next.
        if (snap.state == EZSP_STATE_RUNNING && join_seq > snap.join_seq) {
            snap.join_state = EZSP_JOIN_SEARCHING;
            snap.join_seq = join_seq;
        }
        ezsp_snap = snap;
        pthread_mutex_unlock(&ezsp_state_mu);

        if (do_stop || snap.state != EZSP_STATE_RUNNING) break;
        if (join_seq) {
            snap.join_seq = join_seq;
            if (ezsp_run_join(&link, &snap) != 0) {
                ezsp_mark_radio_unresponsive(&snap);
                break;
            }
            if (snap.state != EZSP_STATE_RUNNING) break;
            keepalive_failures = 0;
            continue;
        }
        if (link.callback_pending) {
            link.saw_network_up = 0; link.saw_network_down = 0;
            if (ezsp_drain_callbacks(&link) != 0) {
                ezsp_mark_radio_unresponsive(&snap);
                break;
            }
            if ((link.saw_network_up || link.saw_network_down) &&
                ezsp_query_identity_and_network(&link, &snap) != 0) {
                ezsp_mark_radio_unresponsive(&snap);
                break;
            }
            continue;
        }

        struct pollfd pfds[2] = {
            { .fd = link.fd,      .events = POLLIN },
            { .fd = link.wake_fd, .events = POLLIN },
        };
        int wait_ms = (int)(cfg_keepalive_ms > (unsigned)INT_MAX ? (unsigned)INT_MAX : cfg_keepalive_ms);
        int pr = poll(pfds, 2, wait_ms);
        if (pr < 0) {
            if (errno == EINTR) continue;
            ezsp_clear_network(&snap);
            snap.joined = -1;
            snap.state = EZSP_STATE_ERROR;
            break;
        }
        if (pfds[1].revents & POLLIN) {
            ezsp_drain_wake_pipe(link.wake_fd);
            continue;
        }
        if (pfds[0].revents & (POLLERR | POLLHUP | POLLNVAL)) {
            ezsp_mark_radio_unresponsive(&snap);
            break;
        }
        if (pfds[0].revents & POLLIN) {
            int io_err = 0;
            for (size_t budget = 0; budget < ASH_RX_DRAIN_CAP; budget++) {
                if (ezsp_should_stop()) break;
                uint8_t byte;
                ssize_t n = read(link.fd, &byte, 1u);
                if (n == 1) {
                    size_t flen = ash_rx_byte(&link, byte, rx_frame, sizeof rx_frame);
                    if (link.need_nak) {
                        link.need_nak = 0;
                        if (ash_send_nak(&link) != 0) { io_err = 1; break; }
                    }
                    if (flen > 0) {
                        link.saw_network_up = 0; link.saw_network_down = 0;
                        if (ash_handle_rx_frame(&link, rx_frame, flen, 0, 0, 0, 0, NULL, NULL, 0, NULL) == ASH_RX_ERROR) {
                            io_err = 1;
                            break;
                        }
                        if ((link.saw_network_up || link.saw_network_down) &&
                            ezsp_query_identity_and_network(&link, &snap) != 0) {
                            io_err = 1;
                            break;
                        }
                    }
                    continue;
                }
                if (n == 0) break;
                if (errno == EINTR) continue;
                if (errno == EAGAIN || errno == EWOULDBLOCK) break;
                io_err = 1;
                break;
            }
            if (io_err) {
                ezsp_mark_radio_unresponsive(&snap);
                break;
            }
            continue;
        }

        // Keepalive tick: send EZSP NOP. Confirmed ASH ERROR or UART I/O loss exits immediately
        // through the terminal close-and-clear path; silent NOP timeouts tolerate up to 3 misses.
        ssize_t ka = ezsp_transact(&link, EZSP_CMD_NOP, NULL, 0u, resp, sizeof resp);
        if (ka >= 0) {
            keepalive_failures = 0;
        } else if (ka == EZSP_TX_FATAL || ++keepalive_failures >= 3u) {
            ezsp_mark_radio_unresponsive(&snap);
            break;
        }
    }

    ezsp_close_uart(&link.fd);
    pthread_mutex_lock(&ezsp_state_mu);
    snap.rx_frames = link.rx_frames;
    snap.tx_frames = link.tx_frames;
    snap.errors = link.errors;
    if (ezsp_want_stop) {
        memset(&ezsp_snap, 0, sizeof ezsp_snap);
        ezsp_snap.state = EZSP_STATE_STOPPED;
        ezsp_snap.joined = -1;
    } else {
        ezsp_snap = snap;
    }
    pthread_mutex_unlock(&ezsp_state_mu);
    return NULL;
}

static void ezsp_stop_locked(void) {
    if (ezsp_worker_active) {
        pthread_mutex_lock(&ezsp_state_mu);
        ezsp_want_stop = 1;
        pthread_mutex_unlock(&ezsp_state_mu);
        if (ezsp_wake_pipe[1] >= 0) {
            uint8_t b = 1;
            ssize_t ignored = write(ezsp_wake_pipe[1], &b, 1u);
            (void)ignored;
        }
        (void)pthread_join(ezsp_worker_tid, NULL);
        ezsp_worker_active = 0;
    }
    if (ezsp_wake_pipe[0] >= 0) { close(ezsp_wake_pipe[0]); ezsp_wake_pipe[0] = -1; }
    if (ezsp_wake_pipe[1] >= 0) { close(ezsp_wake_pipe[1]); ezsp_wake_pipe[1] = -1; }
    pthread_mutex_lock(&ezsp_state_mu);
    ezsp_want_stop = 0;
    ezsp_want_join_seq = 0;
    memset(&ezsp_snap, 0, sizeof ezsp_snap);
    ezsp_snap.state = EZSP_STATE_STOPPED;
    ezsp_snap.joined = -1;
    pthread_mutex_unlock(&ezsp_state_mu);
}

void ezsp_shutdown(void) {
    pthread_mutex_lock(&ezsp_op_mu);
    ezsp_stop_locked();
    pthread_mutex_unlock(&ezsp_op_mu);
}

static void format_hex8_be(int present, const uint8_t bytes[8], char out[17]) {
    if (!present) { strcpy(out, "-"); return; }
    for (int i = 0; i < 8; i++) snprintf(out + i * 2, 3u, "%02x", bytes[7 - i]);
}

static void format_snapshot(const char *verb, const ezsp_snapshot_t *snap,
                            const char *override_state, int include_counters,
                            char *out, size_t cap) {
    char eui[17], epan[17], stack_str[16], pan_str[12], node_str[12];
    format_hex8_be(snap->has_eui64, snap->eui64, eui);
    format_hex8_be(snap->has_epid, snap->extended_pan_id, epan);
    if (snap->protocol_version) snprintf(stack_str, sizeof stack_str, "%04x", snap->stack_version);
    else strcpy(stack_str, "-");
    if (snap->has_pan) snprintf(pan_str, sizeof pan_str, "0x%04x", snap->pan_id);
    else strcpy(pan_str, "-");
    if (snap->has_node) snprintf(node_str, sizeof node_str, "0x%04x", snap->node_id);
    else strcpy(node_str, "-");

    const char *joined_str = snap->joined == 1 ? "1" : (snap->joined == 0 ? "0" : "unknown");
    const char *st = override_state ? override_state : state_name(snap->state);
    if (include_counters) {
        snprintf(out, cap,
                 "%s state=%s mode=%s ezsp=%u stack=%s eui64=%s joined=%s role=%s "
                 "pan=%s epan=%s channel=%u node=%s join=%s join_seq=%llu rx=%llu tx=%llu errors=%llu\n",
                 verb, st, mode_name(snap->mode), (unsigned)snap->protocol_version,
                 stack_str, eui, joined_str, role_name(snap->node_type, snap->joined),
                 pan_str, epan, (unsigned)snap->channel, node_str, join_name(snap->join_state),
                 (unsigned long long)snap->join_seq,
                 (unsigned long long)snap->rx_frames, (unsigned long long)snap->tx_frames,
                 (unsigned long long)snap->errors);
    } else {
        snprintf(out, cap,
                 "%s state=%s mode=%s ezsp=%u stack=%s eui64=%s joined=%s role=%s "
                 "pan=%s epan=%s channel=%u node=%s\n",
                 verb, st, mode_name(snap->mode), (unsigned)snap->protocol_version,
                 stack_str, eui, joined_str, role_name(snap->node_type, snap->joined),
                 pan_str, epan, (unsigned)snap->channel, node_str);
    }
}

void cmd_ezspprobe(conn_ctx *ctx, const char *args) {
    ezsp_mode_t mode = parse_mode(args);
    if (mode == EZSP_MODE_INVALID) { reply(ctx->fd, "ERR\n"); return; }

    char out[512];
    pthread_mutex_lock(&ezsp_op_mu);
    pthread_mutex_lock(&ezsp_state_mu);
    ezsp_snapshot_t cur = ezsp_snap;
    int running = ezsp_worker_active && cur.state == EZSP_STATE_RUNNING;
    pthread_mutex_unlock(&ezsp_state_mu);
    if (running) {
        format_snapshot("EZSPPROBE", &cur, "ok", 0, out, sizeof out);
        pthread_mutex_unlock(&ezsp_op_mu);
        reply(ctx->fd, out);
        return;
    }

    ezsp_link_t link;
    ezsp_snapshot_t snap;
    memset(&snap, 0, sizeof snap);
    snap.joined = -1;
    ezsp_state_t err_state = EZSP_STATE_ERROR;
    if (ezsp_connect_link(mode, &link, &snap, &err_state) != 0) {
        snap.state = err_state;
        format_snapshot("EZSPPROBE", &snap, NULL, 0, out, sizeof out);
        pthread_mutex_unlock(&ezsp_op_mu);
        reply(ctx->fd, out);
        return;
    }
    int qok = ezsp_query_identity_and_network(&link, &snap);
    ezsp_close_uart(&link.fd);
    pthread_mutex_unlock(&ezsp_op_mu);

    if (qok != 0) {
        ezsp_mark_radio_unresponsive(&snap);
        format_snapshot("EZSPPROBE", &snap, NULL, 0, out, sizeof out);
    } else {
        format_snapshot("EZSPPROBE", &snap, "ok", 0, out, sizeof out);
    }
    reply(ctx->fd, out);
}

void cmd_ezspstart(conn_ctx *ctx, const char *args) {
    ezsp_mode_t mode = parse_mode(args);
    if (mode == EZSP_MODE_INVALID) { reply(ctx->fd, "ERR\n"); return; }

    char out[512];
    pthread_mutex_lock(&ezsp_op_mu);
    if (ezsp_worker_active) {
        pthread_mutex_lock(&ezsp_state_mu);
        ezsp_snapshot_t cur = ezsp_snap;
        pthread_mutex_unlock(&ezsp_state_mu);
        if (cur.state == EZSP_STATE_RUNNING && (mode == EZSP_MODE_AUTO || cur.mode == mode)) {
            format_snapshot("EZSPSTART", &cur, NULL, 0, out, sizeof out);
            pthread_mutex_unlock(&ezsp_op_mu);
            reply(ctx->fd, out);
            return;
        }
        ezsp_stop_locked();
    }

    ezsp_link_t link;
    ezsp_snapshot_t snap;
    memset(&snap, 0, sizeof snap);
    snap.joined = -1;
    snap.join_state = EZSP_JOIN_IDLE;
    ezsp_state_t err_state = EZSP_STATE_ERROR;

    if (ezsp_connect_link(mode, &link, &snap, &err_state) != 0) {
        snap.state = err_state;
        ezsp_publish_snapshot(&snap);
        format_snapshot("EZSPSTART", &snap, NULL, 0, out, sizeof out);
        pthread_mutex_unlock(&ezsp_op_mu);
        reply(ctx->fd, out);
        return;
    }

    uint8_t init_req[2] = { 0x00u, 0x00u };
    uint8_t resp[64];
    int init_ok = (ezsp_transact(&link, EZSP_CMD_NETWORK_INIT, init_req, sizeof init_req, resp, sizeof resp) >= 0) &&
                  (ezsp_drain_callbacks(&link) == 0) &&
                  (ezsp_query_identity_and_network(&link, &snap) == 0);
    if (!init_ok) {
        ezsp_close_uart(&link.fd);
        ezsp_mark_radio_unresponsive(&snap);
        ezsp_publish_snapshot(&snap);
        format_snapshot("EZSPSTART", &snap, NULL, 0, out, sizeof out);
        pthread_mutex_unlock(&ezsp_op_mu);
        reply(ctx->fd, out);
        return;
    }

    ezsp_worker_arg_t *warg = NULL;
    if (pipe2(ezsp_wake_pipe, O_CLOEXEC | O_NONBLOCK) != 0 ||
        (warg = (ezsp_worker_arg_t *)malloc(sizeof *warg)) == NULL) {
        free(warg);
        ezsp_close_uart(&link.fd);
        if (ezsp_wake_pipe[0] >= 0) { close(ezsp_wake_pipe[0]); ezsp_wake_pipe[0] = -1; }
        if (ezsp_wake_pipe[1] >= 0) { close(ezsp_wake_pipe[1]); ezsp_wake_pipe[1] = -1; }
        snap.state = EZSP_STATE_ERROR;
        ezsp_publish_snapshot(&snap);
        format_snapshot("EZSPSTART", &snap, NULL, 0, out, sizeof out);
        pthread_mutex_unlock(&ezsp_op_mu);
        reply(ctx->fd, out);
        return;
    }

    link.wake_fd = ezsp_wake_pipe[0];
    snap.state = EZSP_STATE_RUNNING;
    snap.rx_frames = link.rx_frames;
    snap.tx_frames = link.tx_frames;
    snap.errors = link.errors;
    warg->link = link;
    warg->snap = snap;

    pthread_mutex_lock(&ezsp_state_mu);
    ezsp_want_stop = 0;
    ezsp_want_join_seq = 0;
    ezsp_snap = snap;
    pthread_mutex_unlock(&ezsp_state_mu);

    if (pthread_create(&ezsp_worker_tid, NULL, ezsp_worker_main, warg) != 0) {
        free(warg);
        ezsp_close_uart(&link.fd);
        close(ezsp_wake_pipe[0]); ezsp_wake_pipe[0] = -1;
        close(ezsp_wake_pipe[1]); ezsp_wake_pipe[1] = -1;
        snap.state = EZSP_STATE_ERROR;
        ezsp_publish_snapshot(&snap);
        format_snapshot("EZSPSTART", &snap, NULL, 0, out, sizeof out);
        pthread_mutex_unlock(&ezsp_op_mu);
        reply(ctx->fd, out);
        return;
    }
    ezsp_worker_active = 1;
    format_snapshot("EZSPSTART", &snap, NULL, 0, out, sizeof out);
    pthread_mutex_unlock(&ezsp_op_mu);
    reply(ctx->fd, out);
}

void cmd_ezspjoin(conn_ctx *ctx, const char *args) {
    if (*args) { reply(ctx->fd, "ERR\n"); return; }
    uint64_t seq = 0;
    pthread_mutex_lock(&ezsp_op_mu);
    pthread_mutex_lock(&ezsp_state_mu);
    int running = ezsp_worker_active && ezsp_snap.state == EZSP_STATE_RUNNING;
    if (running) {
        seq = ++ezsp_join_req_seq;
        ezsp_want_join_seq = seq;
        ezsp_snap.join_state = EZSP_JOIN_SEARCHING;
        ezsp_snap.join_seq = seq;
    }
    pthread_mutex_unlock(&ezsp_state_mu);

    if (running && ezsp_wake_pipe[1] >= 0) {
        uint8_t b = 2;
        ssize_t ignored = write(ezsp_wake_pipe[1], &b, 1u);
        (void)ignored;
    }
    pthread_mutex_unlock(&ezsp_op_mu);
    char out[64];
    snprintf(out, sizeof out, "EZSPJOIN state=%s seq=%llu\n",
             running ? "searching" : "stopped", (unsigned long long)seq);
    reply(ctx->fd, out);
}

void cmd_ezspstop(conn_ctx *ctx, const char *args) {
    if (*args) { reply(ctx->fd, "ERR\n"); return; }
    ezsp_shutdown();
    reply(ctx->fd, "OK\n");
}

void cmd_ezspstatus(conn_ctx *ctx, const char *args) {
    if (*args) { reply(ctx->fd, "ERR\n"); return; }
    pthread_mutex_lock(&ezsp_state_mu);
    ezsp_snapshot_t snap = ezsp_snap;
    pthread_mutex_unlock(&ezsp_state_mu);
    const char *override_state = NULL;
    if (snap.state == EZSP_STATE_STOPPED || snap.state == EZSP_STATE_BUSY ||
        snap.state == EZSP_STATE_UNAVAILABLE) {
        struct stat st;
        if (lstat(ezsp_uart_path(), &st) != 0 || !S_ISCHR(st.st_mode)) {
            override_state = "unavailable";
        } else {
            int holder = ezsp_has_external_holder(st.st_rdev);
            if (holder > 0) override_state = "busy";
            else if (holder < 0) override_state = "error";
            else override_state = "stopped";
        }
    }
    char out[512];
    format_snapshot("EZSPSTATUS", &snap, override_state, 1, out, sizeof out);
    reply(ctx->fd, out);
}
