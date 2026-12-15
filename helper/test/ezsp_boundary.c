// Drive real dispatch/handlers for the native zero-flash ASHv2/EZSP Zigbee router over real
// Linux POSIX PTYs paired with an in-process mock Silicon Labs EFR32 NCP (EZSP v8 and v14).
#define _GNU_SOURCE
#include <errno.h>
#include <fcntl.h>
#include <poll.h>
#include <pthread.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/file.h>
#include <sys/socket.h>
#include <sys/stat.h>
#include <termios.h>
#include <unistd.h>

#include "dispatch.h"
#include "ezsp.h"
#include "sysexec_stub.h"
#include "test_tmp.h"

static int failures;
#define CHECK(c, text) do { \
    if (!(c)) { printf("FAIL: %s (%s:%d)\n", text, __FILE__, __LINE__); failures++; } \
} while (0)

static void command(const char *line, char *out, size_t capacity) {
    int pair[2];
    CHECK(socketpair(AF_UNIX, SOCK_STREAM, 0, pair) == 0, "EZSP dispatch socket opens");
    conn_ctx ctx = { .fd = pair[0], .caller = HELPER_CALLER_SUCCESSOR };
    char input[256];
    snprintf(input, sizeof input, "%s", line);
    dispatch(&ctx, input);
    shutdown(pair[0], SHUT_WR);
    size_t used = 0;
    while (used + 1 < capacity) {
        ssize_t n = read(pair[1], out + used, capacity - 1 - used);
        if (n <= 0) break;
        used += (size_t)n;
    }
    out[used] = 0;
    close(pair[0]);
    close(pair[1]);
}

// --- Mock EFR32 NCP over the master side of a real POSIX PTY ------------------------------------
typedef struct {
    int master_fd;
    char slave_path[128];
    pthread_t tid;
    volatile int stop;

    // Configurable NCP behavior:
    uint8_t protocol_version;  // 8 (1-byte EmberStatus) or 14 (4-byte sl_status_t)
    uint16_t stack_version;    // e.g. 0x6A10 or 0x8020
    uint8_t eui64[8];
    int initially_joined;
    uint16_t pan_id;
    uint8_t channel;
    uint16_t node_id;
    int emit_open_beacons;     // 0 = none, 1 = 3 beacons (closed, weak, strong)
    int refuse_router_join;    // 1 = return unsupported status on joinNetwork(EMBER_ROUTER)
    int inject_nak_once;       // 1 = NAK first DATA frame to exercise ASH retransmission
    int drop_nops;             // 1 = stop answering ezspNop to exercise keepalive drop
    int silent;                // 1 = answer nothing at all

    // Recorded observations from host traffic:
    volatile int saw_rst;
    volatile int saw_network_init;
    volatile int saw_security_valid;
    volatile int saw_start_scan;
    volatile int saw_join_router;
    volatile uint16_t join_pan_seen;
    volatile uint8_t join_channel_seen;
    volatile int saw_leave;
    volatile int saw_nop;
    volatile int saw_bootloader_cmd;
} mock_ncp_t;

static void mock_send_ash(int fd, const uint8_t *raw, size_t raw_len) {
    uint8_t wire[520];
    size_t n = ezsp_test_ash_stuff(raw, raw_len, wire, sizeof wire);
    size_t sent = 0;
    while (sent < n) {
        ssize_t w = write(fd, wire + sent, n - sent);
        if (w > 0) sent += (size_t)w;
        else if (w < 0 && errno == EINTR) continue;
        else break;
    }
}

static size_t mock_put_status(uint8_t proto, uint8_t *dst, uint32_t v14_st, uint8_t v8_st) {
    if (proto >= 14u) {
        dst[0] = (uint8_t)(v14_st & 0xFFu);
        dst[1] = (uint8_t)((v14_st >> 8) & 0xFFu);
        dst[2] = (uint8_t)((v14_st >> 16) & 0xFFu);
        dst[3] = (uint8_t)((v14_st >> 24) & 0xFFu);
        return 4u;
    }
    dst[0] = v8_st;
    return 1u;
}

static void mock_send_ezsp(int fd, uint8_t *ncp_tx_seq, uint8_t ncp_rx_seq,
                           int legacy, uint8_t ezsp_seq, uint8_t fc_lo,
                           uint16_t frame_id, const uint8_t *params, size_t plen) {
    uint8_t pkt[256];
    size_t hdr = legacy ? 3u : 5u;
    pkt[0] = ezsp_seq;
    pkt[1] = fc_lo;
    if (legacy) {
        pkt[2] = (uint8_t)(frame_id & 0xFFu);
    } else {
        pkt[2] = 0x01u;
        pkt[3] = (uint8_t)(frame_id & 0xFFu);
        pkt[4] = (uint8_t)(frame_id >> 8);
    }
    if (plen > 0) memcpy(pkt + hdr, params, plen);
    size_t ezsp_len = hdr + plen;

    uint8_t ash[256];
    ash[0] = (uint8_t)(((*ncp_tx_seq & 7u) << 4) | (ncp_rx_seq & 7u));
    memcpy(ash + 1, pkt, ezsp_len);
    ezsp_test_ash_randomize(ash + 1, ezsp_len);
    mock_send_ash(fd, ash, 1u + ezsp_len);
    *ncp_tx_seq = (uint8_t)((*ncp_tx_seq + 1u) & 7u);
}

static void *mock_ncp_thread(void *arg) {
    mock_ncp_t *m = (mock_ncp_t *)arg;
    uint8_t rx_buf[256];
    size_t rx_len = 0;
    int rx_esc = 0, rx_disc = 0;
    uint8_t ncp_tx_seq = 0, ncp_rx_seq = 0;
    int negotiated_legacy = 1;
    int joined = m->initially_joined;
    uint16_t cur_pan = m->pan_id;
    uint8_t cur_ch = m->channel;
    uint16_t cur_node = m->node_id;
    int nak_remaining = m->inject_nak_once;
    uint8_t async_seq = 100u;

    while (!m->stop) {
        struct pollfd pfd = { .fd = m->master_fd, .events = POLLIN };
        int pr = poll(&pfd, 1, 20);
        if (pr <= 0) continue;
        if (pfd.revents & (POLLERR | POLLNVAL)) break;
        if (pfd.revents & POLLHUP) { usleep(5000); continue; }
        uint8_t b;
        ssize_t n = read(m->master_fd, &b, 1u);
        if (n <= 0) continue;
        if (m->silent) continue;

        if (b == 0x11u || b == 0x13u || b == 0xF8u) continue;
        if (b == 0x1Au) { rx_len = 0; rx_esc = 0; rx_disc = 0; continue; }
        if (b == 0x18u) { rx_disc = 1; rx_esc = 0; continue; }
        if (b == 0x7Eu) {
            size_t flen = rx_len;
            int bad = rx_disc || rx_esc;
            rx_len = 0; rx_esc = 0; rx_disc = 0;
            if (bad || flen < 3u) continue;
            uint16_t got_crc = (uint16_t)(((uint16_t)rx_buf[flen - 2u] << 8) | rx_buf[flen - 1u]);
            if (ezsp_test_ash_crc16(rx_buf, flen - 2u) != got_crc) continue;

            uint8_t ctrl = rx_buf[0];
            if (ctrl == 0xC0u) {
                // RST -> RSTACK (ASHv2, reset code 0x0B software reset)
                m->saw_rst++;
                ncp_tx_seq = 0;
                ncp_rx_seq = 0;
                negotiated_legacy = 1;
                uint8_t rstack[3] = { 0xC1u, 0x02u, 0x0Bu };
                mock_send_ash(m->master_fd, rstack, sizeof rstack);
                continue;
            }
            if ((ctrl & 0x80u) != 0x00u) continue; // ignore ACK/NAK from host

            if (nak_remaining > 0) {
                nak_remaining--;
                uint8_t nak = (uint8_t)(0xA0u | (ncp_rx_seq & 7u));
                mock_send_ash(m->master_fd, &nak, 1u);
                continue;
            }

            uint8_t frm = (uint8_t)((ctrl >> 4) & 7u);
            if (frm != ncp_rx_seq) {
                if ((ctrl & 0x08u) && frm == ((ncp_rx_seq - 1u) & 7u) && m->drop_nops) m->saw_nop++;
                continue;
            }
            ncp_rx_seq = (uint8_t)((ncp_rx_seq + 1u) & 7u);
            size_t pay_len = flen - 3u;
            uint8_t pay[256];
            memcpy(pay, rx_buf + 1u, pay_len);
            ezsp_test_ash_randomize(pay, pay_len);

            uint8_t seq = pay[0];
            uint16_t cid = 0;
            const uint8_t *params = NULL;
            size_t plen = 0;
            if (negotiated_legacy) {
                if (pay_len < 3u) continue;
                cid = pay[2];
                params = pay + 3u;
                plen = pay_len - 3u;
            } else {
                if (pay_len < 5u) continue;
                cid = (uint16_t)pay[3] | ((uint16_t)pay[4] << 8);
                params = pay + 5u;
                plen = pay_len - 5u;
            }

            if (cid == 0x008Fu) { m->saw_bootloader_cmd = 1; continue; }

            uint8_t resp[64];
            memset(resp, 0, sizeof resp);

            if (cid == 0x0000u && plen >= 1u) {
                uint8_t desired = params[0];
                resp[0] = m->protocol_version;
                resp[1] = 2u; // EmberZNet PRO
                resp[2] = (uint8_t)(m->stack_version & 0xFFu);
                resp[3] = (uint8_t)(m->stack_version >> 8);
                mock_send_ezsp(m->master_fd, &ncp_tx_seq, ncp_rx_seq,
                               negotiated_legacy, seq, 0x80u, cid, resp, 4u);
                if (desired == 4u && m->protocol_version >= 8u) negotiated_legacy = 0;
            } else if (cid == 0x0005u) {
                m->saw_nop++;
                if (!m->drop_nops) {
                    mock_send_ezsp(m->master_fd, &ncp_tx_seq, ncp_rx_seq,
                                   negotiated_legacy, seq, 0x80u, cid, NULL, 0u);
                }
            } else if (cid == 0x0006u) {
                mock_send_ezsp(m->master_fd, &ncp_tx_seq, ncp_rx_seq,
                               negotiated_legacy, seq, 0x80u, cid, NULL, 0u);
            } else if (cid == 0x0026u) {
                memcpy(resp, m->eui64, 8u);
                mock_send_ezsp(m->master_fd, &ncp_tx_seq, ncp_rx_seq,
                               negotiated_legacy, seq, 0x80u, cid, resp, 8u);
            } else if (cid == 0x0018u) {
                resp[0] = joined ? 2u : 0u;
                mock_send_ezsp(m->master_fd, &ncp_tx_seq, ncp_rx_seq,
                               negotiated_legacy, seq, 0x80u, cid, resp, 1u);
            } else if (cid == 0x0017u) {
                m->saw_network_init++;
                size_t sl = mock_put_status(m->protocol_version, resp,
                                            joined ? 0x00000000u : 0x00000017u,
                                            joined ? 0x00u : 0x93u);
                mock_send_ezsp(m->master_fd, &ncp_tx_seq, ncp_rx_seq,
                               negotiated_legacy, seq, 0x80u, cid, resp, sl);
            } else if (cid == 0x0028u) {
                if (joined) {
                    size_t off = mock_put_status(m->protocol_version, resp, 0x00000000u, 0x00u);
                    resp[off++] = 2u; // EMBER_ROUTER
                    // 20-byte EmberNetworkParameters
                    memset(resp + off, 0xAA, 8u);
                    resp[off + 8]  = (uint8_t)(cur_pan & 0xFFu);
                    resp[off + 9]  = (uint8_t)(cur_pan >> 8);
                    resp[off + 10] = 8u;
                    resp[off + 11] = cur_ch;
                    mock_send_ezsp(m->master_fd, &ncp_tx_seq, ncp_rx_seq,
                                   negotiated_legacy, seq, 0x80u, cid, resp, off + 20u);
                } else {
                    size_t sl = mock_put_status(m->protocol_version, resp, 0x00000017u, 0x93u);
                    mock_send_ezsp(m->master_fd, &ncp_tx_seq, ncp_rx_seq,
                                   negotiated_legacy, seq, 0x80u, cid, resp, sl);
                }
            } else if (cid == 0x0027u) {
                uint16_t nid = joined ? cur_node : 0xFFFEu;
                resp[0] = (uint8_t)(nid & 0xFFu);
                resp[1] = (uint8_t)(nid >> 8);
                mock_send_ezsp(m->master_fd, &ncp_tx_seq, ncp_rx_seq,
                               negotiated_legacy, seq, 0x80u, cid, resp, 2u);
            } else if (cid == 0x0020u) {
                m->saw_leave++;
                joined = 0;
                size_t sl = mock_put_status(m->protocol_version, resp, 0x00000000u, 0x00u);
                mock_send_ezsp(m->master_fd, &ncp_tx_seq, ncp_rx_seq,
                               negotiated_legacy, seq, 0x80u, cid, resp, sl);
                // Async stackStatusHandler(NETWORK_DOWN)
                uint8_t cb[8];
                size_t cl = mock_put_status(m->protocol_version, cb, 0x00000016u, 0x91u);
                mock_send_ezsp(m->master_fd, &ncp_tx_seq, ncp_rx_seq,
                               negotiated_legacy, async_seq++, 0x88u, 0x0019u, cb, cl);
            } else if (cid == 0x0068u) {
                if (plen == 43u && params[0] == 0x04u && params[1] == 0x09u &&
                    memcmp(params + 2, "ZigBeeAlliance09", 16u) == 0) {
                    m->saw_security_valid = 1;
                }
                size_t sl = mock_put_status(m->protocol_version, resp, 0x00000000u, 0x00u);
                mock_send_ezsp(m->master_fd, &ncp_tx_seq, ncp_rx_seq,
                               negotiated_legacy, seq, 0x80u, cid, resp, sl);
            } else if (cid == 0x001Au) {
                m->saw_start_scan++;
                size_t sl = mock_put_status(m->protocol_version, resp, 0x00000000u, 0x00u);
                mock_send_ezsp(m->master_fd, &ncp_tx_seq, ncp_rx_seq,
                               negotiated_legacy, seq, 0x80u, cid, resp, sl);
                if (m->emit_open_beacons) {
                    // Beacon 1: closed network (allowingJoin=0) with high LQI -> MUST be ignored
                    uint8_t b1[16] = { 15u, 0x99u, 0x99u, 1,2,3,4,5,6,7,8, 0u, 2u, 1u, 255u, (uint8_t)-30 };
                    mock_send_ezsp(m->master_fd, &ncp_tx_seq, ncp_rx_seq,
                                   negotiated_legacy, async_seq++, 0x88u, 0x001Bu, b1, sizeof b1);
                    // Beacon 2: open network, weak LQI 110, PAN 0x1111 ch 11
                    uint8_t b2[16] = { 11u, 0x11u, 0x11u, 2,2,3,4,5,6,7,8, 1u, 2u, 2u, 110u, (uint8_t)-70 };
                    mock_send_ezsp(m->master_fd, &ncp_tx_seq, ncp_rx_seq,
                                   negotiated_legacy, async_seq++, 0x88u, 0x001Bu, b2, sizeof b2);
                    // Beacon 3: open network, strongest LQI 240, PAN 0x2345 ch 20
                    uint8_t b3[16] = { 20u, 0x45u, 0x23u, 3,2,3,4,5,6,7,8, 1u, 2u, 3u, 240u, (uint8_t)-40 };
                    mock_send_ezsp(m->master_fd, &ncp_tx_seq, ncp_rx_seq,
                                   negotiated_legacy, async_seq++, 0x88u, 0x001Bu, b3, sizeof b3);
                }
                // scanCompleteHandler
                uint8_t sc[8];
                sc[0] = 26u;
                size_t scl = 1u + mock_put_status(m->protocol_version, sc + 1u, 0x00000000u, 0x00u);
                mock_send_ezsp(m->master_fd, &ncp_tx_seq, ncp_rx_seq,
                               negotiated_legacy, async_seq++, 0x88u, 0x001Cu, sc, scl);
            } else if (cid == 0x001Fu && plen >= 21u) {
                if (params[0] == 2u) m->saw_join_router = 1;
                m->join_pan_seen = (uint16_t)params[9] | ((uint16_t)params[10] << 8);
                m->join_channel_seen = params[12];
                if (m->refuse_router_join) {
                    size_t sl = mock_put_status(m->protocol_version, resp, 0x0000000Fu, 0x70u);
                    mock_send_ezsp(m->master_fd, &ncp_tx_seq, ncp_rx_seq,
                                   negotiated_legacy, seq, 0x80u, cid, resp, sl);
                } else {
                    size_t sl = mock_put_status(m->protocol_version, resp, 0x00000000u, 0x00u);
                    mock_send_ezsp(m->master_fd, &ncp_tx_seq, ncp_rx_seq,
                                   negotiated_legacy, seq, 0x80u, cid, resp, sl);
                    joined = 1;
                    cur_pan = m->join_pan_seen;
                    cur_ch = m->join_channel_seen;
                    cur_node = 0x4567u;
                    uint8_t cb[8];
                    size_t cl = mock_put_status(m->protocol_version, cb, 0x00000015u, 0x90u);
                    mock_send_ezsp(m->master_fd, &ncp_tx_seq, ncp_rx_seq,
                                   negotiated_legacy, async_seq++, 0x88u, 0x0019u, cb, cl);
                }
            }
            continue;
        }
        if (rx_disc) continue;
        if (b == 0x7Du) { rx_esc = 1; continue; }
        if (rx_esc) { b ^= 0x20u; rx_esc = 0; }
        if (rx_len < sizeof rx_buf) rx_buf[rx_len++] = b;
        else rx_disc = 1;
    }
    return NULL;
}

static int mock_ncp_start(mock_ncp_t *m) {
    m->master_fd = posix_openpt(O_RDWR | O_NOCTTY | O_NONBLOCK | O_CLOEXEC);
    if (m->master_fd < 0) return -1;
    if (grantpt(m->master_fd) != 0 || unlockpt(m->master_fd) != 0) {
        close(m->master_fd);
        return -1;
    }
    if (ptsname_r(m->master_fd, m->slave_path, sizeof m->slave_path) != 0) {
        close(m->master_fd);
        return -1;
    }
    struct termios tio;
    if (tcgetattr(m->master_fd, &tio) == 0) {
        cfmakeraw(&tio);
        (void)tcsetattr(m->master_fd, TCSANOW, &tio);
    }
    m->stop = 0;
    if (pthread_create(&m->tid, NULL, mock_ncp_thread, m) != 0) {
        close(m->master_fd);
        return -1;
    }
    return 0;
}

static void mock_ncp_stop(mock_ncp_t *m) {
    m->stop = 1;
    (void)pthread_join(m->tid, NULL);
    if (m->master_fd >= 0) { close(m->master_fd); m->master_fd = -1; }
}

static void ezsp_test_check_diag(int ok, const char *label, const char *out) {
    if (!ok) printf("  got: %s", out);
    CHECK(ok, label);
}
static void wait_status_contains(const char *needle, int timeout_ms, char *out, size_t cap) {
    for (int elapsed = 0; elapsed < timeout_ms; elapsed += 20) {
        command("EZSPSTATUS", out, cap);
        if (strstr(out, needle) != NULL) return;
        usleep(20000);
    }
    command("EZSPSTATUS", out, cap);
}

static void test_ash_primitives(void) {
    uint8_t rst[1] = { 0xC0u };
    CHECK(ezsp_test_ash_crc16(rst, 1u) == 0x38BCu, "ASHv2 CRC-16 of RST matches UG101 0x38BC");

    uint8_t wire[32];
    uint8_t raw[3] = { 0x7Eu, 0x11u, 0x1Au };
    size_t n = ezsp_test_ash_stuff(raw, 3u, wire, sizeof wire);
    CHECK(n >= 9u && wire[0] == 0x7Du && wire[1] == (0x7Eu ^ 0x20u) &&
          wire[2] == 0x7Du && wire[3] == (0x11u ^ 0x20u) &&
          wire[4] == 0x7Du && wire[5] == (0x1Au ^ 0x20u) &&
          wire[n - 1] == 0x7Eu,
          "ASHv2 stuffing escapes reserved bytes and ends with FLAG");

    uint8_t sample[8] = { 0x01, 0x02, 0x03, 0x04, 0xAA, 0x55, 0x00, 0xFF };
    uint8_t copy[8];
    memcpy(copy, sample, sizeof sample);
    ezsp_test_ash_randomize(copy, sizeof copy);
    CHECK(copy[0] == (uint8_t)(0x01u ^ 0x42u), "ASHv2 randomizer starts at seed 0x42");
    ezsp_test_ash_randomize(copy, sizeof copy);
    CHECK(memcmp(copy, sample, sizeof sample) == 0, "ASHv2 randomizer is its own inverse");
}

static void test_admission_and_file_guards(void) {
    char out[512];
    sysexec_stub_reset();
    const char *bad[] = {
        "EZSPPROBE", "EZSPPROBE /dev/ttyS5", "EZSPPROBE 115200_XON extra", "EZSPPROBE BAD",
        "EZSPSTART", "EZSPSTART ../ttyS5", "EZSPSTART AUTO extra",
        "EZSPJOIN x", "EZSPSTOP x", "EZSPSTATUS x",
    };
    for (size_t i = 0; i < sizeof bad / sizeof bad[0]; i++) {
        command(bad[i], out, sizeof out);
        CHECK(strcmp(out, "ERR\n") == 0, "EZSP rejects invalid mode, path or unexpected arguments");
    }

    // Regular file must be refused by S_ISCHR before flock/termios (even if locked by another fd).
    char regpath[256];
    snprintf(regpath, sizeof regpath, "%s/not-a-tty", HAPANELD_TEST_TMP);
    int fd = open(regpath, O_CREAT | O_TRUNC | O_RDWR, 0600);
    CHECK(fd >= 0 && flock(fd, LOCK_EX | LOCK_NB) == 0, "regular-file fixture opens and locks");
    ezsp_test_set_uart_path(regpath);
    command("EZSPPROBE 115200_XON", out, sizeof out);
    CHECK(strstr(out, "EZSPPROBE state=unavailable ") != NULL, "EZSP rejects non-character-device file");
    if (fd >= 0) close(fd);

    // Symlink to a real PTY must be refused by O_NOFOLLOW.
    mock_ncp_t ncp = { .protocol_version = 14u, .stack_version = 0x8020u };
    CHECK(mock_ncp_start(&ncp) == 0, "mock PTY starts for symlink test");
    char linkpath[256];
    snprintf(linkpath, sizeof linkpath, "%s/tty-link", HAPANELD_TEST_TMP);
    unlink(linkpath);
    CHECK(symlink(ncp.slave_path, linkpath) == 0, "symlink fixture created");
    ezsp_test_set_uart_path(linkpath);
    command("EZSPPROBE 115200_XON", out, sizeof out);
    CHECK(strstr(out, "EZSPPROBE state=unavailable ") != NULL, "EZSP refuses symlinked UART node");

    // Busy lock held by another descriptor must fail closed as busy.
    ezsp_test_set_uart_path(ncp.slave_path);
    int holder = open(ncp.slave_path, O_RDWR | O_NOCTTY | O_NONBLOCK);
    CHECK(holder >= 0 && flock(holder, LOCK_EX | LOCK_NB) == 0, "competing UART holder acquires flock");
    command("EZSPSTART 115200_XON", out, sizeof out);
    CHECK(strstr(out, "EZSPSTART state=busy ") != NULL, "EZSPSTART fails closed as busy when another holder owns UART");
    close(holder);
    mock_ncp_stop(&ncp);

    CHECK(sysexec_stub_count_run("") == 0 && sysexec_stub_count_argv_calls() == 0,
          "EZSP never executes shell subprocesses");
}

static void test_ezsp_v14_probe_start_idempotent_stop(void) {
    char out[512];
    mock_ncp_t ncp = {
        .protocol_version = 14u,
        .stack_version = 0x8020u,
        .eui64 = { 0x11, 0x22, 0x33, 0x44, 0x55, 0x66, 0x77, 0x88 },
        .initially_joined = 1,
        .pan_id = 0x1A2Bu,
        .channel = 15u,
        .node_id = 0x1234u,
        .inject_nak_once = 1,
    };
    CHECK(mock_ncp_start(&ncp) == 0, "mock EZSP v14 PTY starts");
    ezsp_test_set_uart_path(ncp.slave_path);

    // Read-only probe must negotiate v14, recover from ASH NAK, read EUI64/network, and never mutate.
    command("EZSPPROBE 115200_XON", out, sizeof out);
    CHECK(strstr(out, "EZSPPROBE state=ok mode=115200_XON ezsp=14 stack=8020 eui64=8877665544332211 joined=1 role=router pan=0x1a2b channel=15 node=0x1234\n") != NULL,
          "EZSPPROBE decodes EZSP v14 4-byte sl_status_t, EUI64, and joined router parameters");
    CHECK(ncp.saw_network_init == 0 && ncp.saw_join_router == 0 && ncp.saw_leave == 0,
          "EZSPPROBE is strictly read-only and never calls networkInit/join/leave");
    CHECK(ncp.saw_bootloader_cmd == 0, "EZSPPROBE never invokes standalone bootloader");

    // Start with AUTO resumes persisted NVM3 network via networkInit and keeps UART locked.
    command("EZSPSTART AUTO", out, sizeof out);
    CHECK(strstr(out, "EZSPSTART state=running mode=115200_XON ezsp=14 stack=8020") != NULL &&
          strstr(out, "joined=1 role=router pan=0x1a2b channel=15 node=0x1234\n") != NULL,
          "EZSPSTART AUTO connects, resumes NVM3 join via networkInit, and reports running");
    CHECK(ncp.saw_network_init == 1, "EZSPSTART invokes networkInit once");

    // Probe while running returns live snapshot without resetting the radio.
    int rst_before = ncp.saw_rst;
    command("EZSPPROBE 115200_XON", out, sizeof out);
    CHECK(strstr(out, "EZSPPROBE state=ok mode=115200_XON ezsp=14") != NULL && ncp.saw_rst == rst_before,
          "EZSPPROBE while running returns live snapshot without disrupting UART");

    // Idempotent second EZSPSTART keeps the same session.
    command("EZSPSTART 115200_XON", out, sizeof out);
    CHECK(strstr(out, "EZSPSTART state=running ") != NULL && ncp.saw_rst == rst_before,
          "repeated EZSPSTART for active mode is idempotent");

    // EZSPSTOP releases the UART cleanly so another flock immediately succeeds.
    command("EZSPSTOP", out, sizeof out);
    CHECK(strcmp(out, "OK\n") == 0, "EZSPSTOP returns OK");
    command("EZSPSTATUS", out, sizeof out);
    CHECK(strstr(out, "EZSPSTATUS state=stopped ") != NULL, "EZSPSTATUS reports stopped after EZSPSTOP");
    int verify_fd = open(ncp.slave_path, O_RDWR | O_NOCTTY | O_NONBLOCK);
    CHECK(verify_fd >= 0 && flock(verify_fd, LOCK_EX | LOCK_NB) == 0,
          "EZSPSTOP releases exclusive UART lock cleanly");
    if (verify_fd >= 0) close(verify_fd);

    mock_ncp_stop(&ncp);
}

static void test_ezsp_v8_router_join_and_errors(void) {
    char out[512];
    mock_ncp_t ncp = {
        .protocol_version = 8u,
        .stack_version = 0x6A10u,
        .eui64 = { 0xA0, 0xB1, 0xC2, 0xD3, 0xE4, 0xF5, 0x06, 0x17 },
        .initially_joined = 0,
        .emit_open_beacons = 1,
    };
    CHECK(mock_ncp_start(&ncp) == 0, "mock EZSP v8 PTY starts");
    ezsp_test_set_uart_path(ncp.slave_path);

    // EZSPJOIN while stopped must report stopped.
    command("EZSPJOIN", out, sizeof out);
    CHECK(strcmp(out, "EZSPJOIN state=stopped\n") == 0, "EZSPJOIN reports stopped when driver is not running");

    command("EZSPSTART 115200_RTS", out, sizeof out);
    CHECK(strstr(out, "EZSPSTART state=running mode=115200_RTS ezsp=8 stack=6a10") != NULL &&
          strstr(out, "joined=0 role=none ") != NULL,
          "EZSPSTART v8 handles 1-byte EmberStatus unjoined state");

    command("EZSPJOIN", out, sizeof out);
    CHECK(strcmp(out, "EZSPJOIN state=searching\n") == 0, "EZSPJOIN triggers asynchronous router search");

    wait_status_contains("join=joined", 2000, out, sizeof out);
    CHECK(strstr(out, "joined=1 role=router pan=0x2345 channel=20 node=0x4567 join=joined") != NULL,
          "EZSPJOIN selects strongest LQI open beacon, joins as EMBER_ROUTER, and reports live parameters");
    CHECK(ncp.saw_security_valid == 1, "EZSPJOIN configures Zigbee 3.0 bitmask 0x0904 and ZigBeeAlliance09 key");
    CHECK(ncp.saw_join_router == 1 && ncp.join_pan_seen == 0x2345u && ncp.join_channel_seen == 20u,
          "EZSPJOIN sends nodeType=EMBER_ROUTER and skips closed/weaker beacons");
    CHECK(ncp.saw_bootloader_cmd == 0, "EZSPJOIN never invokes standalone bootloader");

    // Re-join when no networks are open -> leaves previous network and reports no_network.
    ncp.emit_open_beacons = 0;
    command("EZSPJOIN", out, sizeof out);
    wait_status_contains("join=no_network", 2000, out, sizeof out);
    CHECK(strstr(out, "join=no_network") != NULL && ncp.saw_leave == 1,
          "EZSPJOIN leaves prior network and reports no_network when no open beacon is found");

    // Router-refusing NCP (e.g. coordinator-only stock firmware) -> reports unsupported_ncp cleanly.
    ncp.emit_open_beacons = 1;
    ncp.refuse_router_join = 1;
    command("EZSPJOIN", out, sizeof out);
    wait_status_contains("join=unsupported_ncp", 2000, out, sizeof out);
    CHECK(strstr(out, "join=unsupported_ncp") != NULL && ncp.saw_bootloader_cmd == 0,
          "EZSPJOIN reports unsupported_ncp when stock firmware refuses EMBER_ROUTER without flashing");

    command("EZSPSTOP", out, sizeof out);
    mock_ncp_stop(&ncp);
}

static void test_silent_radio_and_keepalive_drop(void) {
    char out[512];
    // 1. Silent radio at probe/start.
    mock_ncp_t silent = { .protocol_version = 14u, .silent = 1 };
    CHECK(mock_ncp_start(&silent) == 0, "silent PTY starts");
    ezsp_test_set_uart_path(silent.slave_path);
    command("EZSPPROBE AUTO", out, sizeof out);
    ezsp_test_check_diag(strstr(out, "EZSPPROBE state=radio_unresponsive ") != NULL,
          "EZSPPROBE AUTO fails cleanly as radio_unresponsive on silent radio", out);
    command("EZSPSTART 115200_XON", out, sizeof out);
    ezsp_test_check_diag(strstr(out, "EZSPSTART state=radio_unresponsive ") != NULL,
          "EZSPSTART reports radio_unresponsive on silent radio without spawning stuck worker", out);
    mock_ncp_stop(&silent);

    // 2. Keepalive failure transitions running worker cleanly to radio_unresponsive and releases fd.
    mock_ncp_t drop = {
        .protocol_version = 14u,
        .stack_version = 0x8020u,
        .initially_joined = 1,
        .pan_id = 0x3333u,
        .channel = 25u,
        .node_id = 0x0010u,
        .drop_nops = 1,
    };
    CHECK(mock_ncp_start(&drop) == 0, "keepalive-drop PTY starts");
    ezsp_test_set_uart_path(drop.slave_path);
    command("EZSPSTART 115200_XON", out, sizeof out);
    CHECK(strstr(out, "EZSPSTART state=running ") != NULL, "worker starts before keepalive drop");
    wait_status_contains("state=radio_unresponsive", 2500, out, sizeof out);
    CHECK(strstr(out, "state=radio_unresponsive ") != NULL && drop.saw_nop >= 3,
          "worker exits cleanly to radio_unresponsive after consecutive keepalive failures");
    command("EZSPSTOP", out, sizeof out);
    mock_ncp_stop(&drop);

    // 3. EZSP v14 join (4-byte sl_status_t) + unsupported_ncp + mid-run UART hangup (master EOF).
    mock_ncp_t v14j = {
        .protocol_version = 14u,
        .stack_version = 0x8020u,
        .eui64 = { 0x01, 0x02, 0x03, 0x04, 0x05, 0x06, 0x07, 0x08 },
        .initially_joined = 0,
        .emit_open_beacons = 1,
    };
    CHECK(mock_ncp_start(&v14j) == 0, "EZSP v14 join PTY starts");
    ezsp_test_set_uart_path(v14j.slave_path);
    command("EZSPSTART 57600_XON", out, sizeof out);
    CHECK(strstr(out, "EZSPSTART state=running mode=57600_XON ezsp=14") != NULL &&
          strstr(out, "joined=0 role=none ") != NULL,
          "EZSPSTART v14 handles 57600_XON and 4-byte SL_STATUS_NOT_JOINED");

    command("EZSPJOIN", out, sizeof out);
    wait_status_contains("join=joined", 2000, out, sizeof out);
    CHECK(strstr(out, "joined=1 role=router pan=0x2345 channel=20 node=0x4567 join=joined") != NULL,
          "EZSPJOIN v14 decodes 4-byte SL_STATUS_NETWORK_UP and updates live parameters");

    v14j.refuse_router_join = 1;
    command("EZSPJOIN", out, sizeof out);
    wait_status_contains("join=unsupported_ncp", 2000, out, sizeof out);
    CHECK(strstr(out, "join=unsupported_ncp") != NULL,
          "EZSPJOIN v14 classifies 4-byte SL_STATUS_NOT_SUPPORTED as unsupported_ncp");

    // Closing the PTY master simulates mid-run UART hangup/disconnect.
    mock_ncp_stop(&v14j);
    wait_status_contains("state=radio_unresponsive", 2000, out, sizeof out);
    CHECK(strstr(out, "state=radio_unresponsive ") != NULL,
          "worker transitions cleanly to radio_unresponsive on UART hangup");
    command("EZSPSTOP", out, sizeof out);
}

int main(void) {
    ezsp_test_set_timeouts(40u, 80u, 800u, 50u);
    test_ash_primitives();
    test_admission_and_file_guards();
    test_ezsp_v14_probe_start_idempotent_stop();
    test_ezsp_v8_router_join_and_errors();
    test_silent_radio_and_keepalive_drop();
    ezsp_shutdown();
    if (failures) return 1;
    puts("EZSP BOUNDARY OK");
    return 0;
}
