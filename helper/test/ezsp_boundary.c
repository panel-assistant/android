// Drive real dispatch/handlers for the native zero-flash ASHv2/EZSP Zigbee router over real
// Linux POSIX PTYs paired with an independent in-process mock Silicon Labs EFR32 NCP (v8 and v14).
#define _GNU_SOURCE
#include <errno.h>
#include <fcntl.h>
#include <poll.h>
#include <pthread.h>
#include <stdatomic.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/file.h>
#include <sys/ioctl.h>
#include <sys/socket.h>
#include <sys/stat.h>
#include <sys/wait.h>
#include <termios.h>
#include <time.h>
#include <unistd.h>

#include "dispatch.h"
#include "ezsp.h"
#include "sysexec_stub.h"
#include "test_tmp.h"

static int failures;
#define CHECK(c, text) do { \
    if (!(c)) { printf("FAIL: %s (%s:%d)\n", text, __FILE__, __LINE__); failures++; } \
} while (0)

static uint64_t now_ms(void) {
    struct timespec ts;
    clock_gettime(CLOCK_MONOTONIC, &ts);
    return (uint64_t)ts.tv_sec * 1000ULL + (uint64_t)(ts.tv_nsec / 1000000L);
}

static void dispatch_command(const char *line, char *out, size_t capacity) {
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

// Active verbs (EZSPSTATUS, EZSPSTOP) always go through dispatch(). Retained internal engine
// handlers (EZSPPROBE, EZSPSTART, EZSPJOIN — removed from commands.def for 1.1.0) are invoked
// directly here so the mock-NCP protocol engine tests continue to verify them; dispatch rejection
// of those three verbs is explicitly pinned in test_admission_and_file_guards().
static void command(const char *line, char *out, size_t capacity) {
    int pair[2];
    CHECK(socketpair(AF_UNIX, SOCK_STREAM, 0, pair) == 0, "EZSP dispatch socket opens");
    conn_ctx ctx = { .fd = pair[0], .caller = HELPER_CALLER_SUCCESSOR };
    if (strncmp(line, "EZSPPROBE", 9) == 0 && (line[9] == '\0' || line[9] == ' ')) {
        cmd_ezspprobe(&ctx, line[9] == ' ' ? line + 10 : "");
    } else if (strncmp(line, "EZSPSTART", 9) == 0 && (line[9] == '\0' || line[9] == ' ')) {
        cmd_ezspstart(&ctx, line[9] == ' ' ? line + 10 : "");
    } else if (strncmp(line, "EZSPJOIN", 8) == 0 && (line[8] == '\0' || line[8] == ' ')) {
        cmd_ezspjoin(&ctx, line[8] == ' ' ? line + 9 : "");
    } else {
        char input[256];
        snprintf(input, sizeof input, "%s", line);
        dispatch(&ctx, input);
    }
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

// --- Independent UG101 ASHv2 wire codec for the mock NCP (shares zero framing code with ezsp.c) -
static uint16_t mock_ash_crc16(const uint8_t *buf, size_t len) {
    uint16_t crc = 0xFFFFu;
    for (size_t i = 0; i < len; i++) {
        crc ^= (uint16_t)((uint16_t)buf[i] << 8);
        for (int bit = 0; bit < 8; bit++) {
            if (crc & 0x8000u) crc = (uint16_t)((crc << 1) ^ 0x1021u);
            else crc = (uint16_t)(crc << 1);
        }
    }
    return crc;
}

static int mock_is_reserved(uint8_t b) {
    return b == 0x7Eu || b == 0x7Du || b == 0x11u || b == 0x13u || b == 0x18u || b == 0x1Au;
}

static size_t mock_ash_encode(const uint8_t *raw, size_t raw_len, int bad_crc,
                              uint8_t *out, size_t cap) {
    uint16_t crc = mock_ash_crc16(raw, raw_len);
    if (bad_crc) crc ^= 0x00FFu;
    uint8_t tmp[260];
    memcpy(tmp, raw, raw_len);
    tmp[raw_len]     = (uint8_t)(crc >> 8);
    tmp[raw_len + 1] = (uint8_t)(crc & 0xFFu);

    size_t pos = 0;
    for (size_t i = 0; i < raw_len + 2u && pos + 2u < cap; i++) {
        if (mock_is_reserved(tmp[i])) {
            out[pos++] = 0x7Du;
            out[pos++] = (uint8_t)(tmp[i] ^ 0x20u);
        } else {
            out[pos++] = tmp[i];
        }
    }
    if (pos < cap) out[pos++] = 0x7Eu;
    return pos;
}

static void mock_ash_rand(uint8_t *buf, size_t len) {
    uint8_t r = 0x42u;
    for (size_t i = 0; i < len; i++) {
        buf[i] ^= r;
        r = (r & 1u) ? (uint8_t)((r >> 1) ^ 0xB8u) : (uint8_t)(r >> 1);
    }
}

// --- Mock EFR32 NCP over the master side of a real POSIX PTY ------------------------------------
typedef struct {
    int master_fd;
    char slave_path[128];
    pthread_t tid;
    _Atomic int stop;

    // Immutable before thread start:
    uint8_t protocol_version;  // 8 (1-byte EmberStatus) or 14 (4-byte sl_status_t)
    uint16_t stack_version;
    uint8_t eui64[8];
    uint8_t epan[8];
    int initially_joined;
    uint16_t pan_id;
    uint8_t channel;
    uint16_t node_id;

    // Dynamic knobs (cross-thread atomic):
    _Atomic int emit_open_beacons;
    _Atomic int fail_scan_complete;
    _Atomic int refuse_router_join;
    _Atomic int inject_nak_once;
    _Atomic int corrupt_crc_once;
    _Atomic int prepend_wake_bytes;
    _Atomic int fragment_delay_us;
    _Atomic int drop_after_version;
    _Atomic int drop_nops;
    _Atomic int silent;
    _Atomic int continuous_noise;
    _Atomic int queue_callback_on_nop;
    _Atomic int inject_ash_error_on_leave;
    _Atomic int inject_ash_error_on_scan;
    _Atomic int inject_ash_error_on_join;
    _Atomic int inject_ash_error_on_nop;
    _Atomic int scan_delay_ms;
    _Atomic uint16_t second_scan_pan;

    // Recorded host observations (cross-thread atomic):
    _Atomic int saw_any_rx_byte;
    _Atomic int saw_rst;
    _Atomic int saw_host_nak;
    _Atomic int saw_network_init;
    _Atomic int saw_security_valid;
    _Atomic int saw_start_scan;
    _Atomic int saw_join_router;
    _Atomic int saw_join_attempts;
    _Atomic uint16_t join_pan_seen;
    _Atomic uint8_t join_channel_seen;
    _Atomic int saw_leave;
    _Atomic int saw_nop;
    _Atomic int saw_data_after_error;
    _Atomic int saw_callback_cmd;
    _Atomic int saw_bootloader_cmd;
    _Atomic int saw_v4_version_req;
    _Atomic int saw_v14_version_req;
    _Atomic int captured_termios;
    _Atomic unsigned captured_cflag;
    _Atomic unsigned captured_iflag;
    _Atomic unsigned captured_ispeed;
    _Atomic unsigned captured_ospeed;
    _Atomic uint8_t captured_vstart;
    _Atomic uint8_t captured_vstop;
} mock_ncp_t;

static void mock_write_wire(const mock_ncp_t *m, const uint8_t *wire, size_t len) {
    int frag_us = atomic_load(&m->fragment_delay_us);
    if (atomic_load(&m->prepend_wake_bytes)) {
        uint8_t wake[2] = { 0xFFu, 0xFFu };
        ssize_t ignored = write(m->master_fd, wake, sizeof wake);
        (void)ignored;
    }
    size_t sent = 0;
    while (sent < len && !atomic_load(&m->stop)) {
        size_t chunk = (frag_us > 0) ? ((len - sent > 2u) ? 2u : (len - sent)) : (len - sent);
        ssize_t w = write(m->master_fd, wire + sent, chunk);
        if (w > 0) {
            sent += (size_t)w;
            if (frag_us > 0 && sent < len) usleep((useconds_t)frag_us);
        } else if (w < 0 && (errno == EINTR || errno == EAGAIN || errno == EWOULDBLOCK)) {
            usleep(1000);
        } else {
            break;
        }
    }
}

static void mock_send_ash(const mock_ncp_t *m, const uint8_t *raw, size_t raw_len, int bad_crc) {
    uint8_t wire[540];
    size_t n = mock_ash_encode(raw, raw_len, bad_crc, wire, sizeof wire);
    mock_write_wire(m, wire, n);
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

typedef struct {
    uint8_t raw[256];
    size_t len;
    int valid;
} saved_tx_t;

static void mock_send_ezsp(mock_ncp_t *m, saved_tx_t *last_tx, uint8_t *ncp_tx_seq,
                           uint8_t ncp_rx_seq, int legacy, uint8_t ezsp_seq, uint8_t fc_lo,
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
    mock_ash_rand(ash + 1, ezsp_len);

    if (last_tx) {
        memcpy(last_tx->raw, ash, 1u + ezsp_len);
        last_tx->len = 1u + ezsp_len;
        last_tx->valid = 1;
    }

    int corrupt = 0;
    int expected = 1;
    if (atomic_compare_exchange_strong(&m->corrupt_crc_once, &expected, 0)) corrupt = 1;
    mock_send_ash(m, ash, 1u + ezsp_len, corrupt);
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
    uint8_t cur_epan[8];
    memcpy(cur_epan, m->epan, 8u);
    uint8_t cur_ch = m->channel;
    uint16_t cur_node = m->node_id;
    uint8_t async_seq = 100u;
    int queued_down_cb = 0;
    int sent_ash_error = 0;
    saved_tx_t last_tx = { .valid = 0 };

    while (!atomic_load(&m->stop)) {
        if (atomic_load(&m->continuous_noise)) {
            uint8_t junk[64];
            memset(junk, 0x5Au, sizeof junk);
            ssize_t ignored = write(m->master_fd, junk, sizeof junk);
            (void)ignored;
            usleep(1000);
            continue;
        }

        struct pollfd pfd = { .fd = m->master_fd, .events = POLLIN };
        int pr = poll(&pfd, 1, 15);
        if (pr <= 0) continue;
        if (pfd.revents & (POLLERR | POLLNVAL)) break;
        if (pfd.revents & POLLHUP) { usleep(5000); continue; }
        uint8_t b;
        ssize_t n = read(m->master_fd, &b, 1u);
        if (n <= 0) continue;
        atomic_fetch_add(&m->saw_any_rx_byte, 1);
        if (atomic_load(&m->silent)) continue;

        if (b == 0x11u || b == 0x13u) continue;
        if (b == 0xFFu && rx_len == 0 && !rx_esc && !rx_disc) continue;
        if (b == 0x1Au) { rx_len = 0; rx_esc = 0; rx_disc = 0; continue; }
        if (b == 0x18u) { rx_disc = 1; rx_esc = 0; continue; }
        if (b == 0x7Eu) {
            size_t flen = rx_len;
            int bad = rx_disc || rx_esc;
            rx_len = 0; rx_esc = 0; rx_disc = 0;
            if (bad || flen < 3u) continue;
            uint16_t got_crc = (uint16_t)(((uint16_t)rx_buf[flen - 2u] << 8) | rx_buf[flen - 1u]);
            if (mock_ash_crc16(rx_buf, flen - 2u) != got_crc) continue;

            uint8_t ctrl = rx_buf[0];
            if (ctrl == 0xC0u) {
                struct termios tio;
                if (tcgetattr(m->master_fd, &tio) == 0) {
                    atomic_store(&m->captured_cflag, (unsigned)tio.c_cflag);
                    atomic_store(&m->captured_iflag, (unsigned)tio.c_iflag);
                    atomic_store(&m->captured_ispeed, (unsigned)cfgetispeed(&tio));
                    atomic_store(&m->captured_ospeed, (unsigned)cfgetospeed(&tio));
                    atomic_store(&m->captured_vstart, (uint8_t)tio.c_cc[VSTART]);
                    atomic_store(&m->captured_vstop, (uint8_t)tio.c_cc[VSTOP]);
                    atomic_store(&m->captured_termios, 1);
                }
                atomic_fetch_add(&m->saw_rst, 1);
                ncp_tx_seq = 0;
                ncp_rx_seq = 0;
                negotiated_legacy = 1;
                last_tx.valid = 0;
                uint8_t rstack[3] = { 0xC1u, 0x02u, 0x0Bu };
                mock_send_ash(m, rstack, sizeof rstack, 0);
                continue;
            }
            if ((ctrl & 0xE0u) == 0xA0u) {
                // Host sent ASH NAK: retransmit last DATA frame with reTx=1 and clean CRC.
                atomic_fetch_add(&m->saw_host_nak, 1);
                if (last_tx.valid) {
                    last_tx.raw[0] |= 0x08u;
                    mock_send_ash(m, last_tx.raw, last_tx.len, 0);
                }
                continue;
            }
            if ((ctrl & 0x80u) != 0x00u) continue; // ignore host ACK
            if (sent_ash_error) atomic_fetch_add(&m->saw_data_after_error, 1);

            int nak_expected = 1;
            if (atomic_compare_exchange_strong(&m->inject_nak_once, &nak_expected, 0)) {
                uint8_t nak = (uint8_t)(0xA0u | (ncp_rx_seq & 7u));
                mock_send_ash(m, &nak, 1u, 0);
                continue;
            }

            uint8_t frm = (uint8_t)((ctrl >> 4) & 7u);
            if (frm != ncp_rx_seq) {
                if ((ctrl & 0x08u) && frm == ((ncp_rx_seq - 1u) & 7u) && atomic_load(&m->drop_nops)) {
                    uint8_t ack = (uint8_t)(0x80u | ncp_rx_seq);
                    mock_send_ash(m, &ack, 1u, 0);
                }
                continue;
            }
            ncp_rx_seq = (uint8_t)((ncp_rx_seq + 1u) & 7u);
            size_t pay_len = flen - 3u;
            uint8_t pay[256];
            memcpy(pay, rx_buf + 1u, pay_len);
            mock_ash_rand(pay, pay_len);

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

            if (cid == 0x008Fu) { atomic_store(&m->saw_bootloader_cmd, 1); continue; }
            if (cid != 0x0000u && atomic_load(&m->drop_after_version)) continue;

            uint8_t resp[64];
            memset(resp, 0, sizeof resp);

            if (cid == 0x0000u && plen >= 1u) {
                uint8_t desired = params[0];
                if (negotiated_legacy && desired == 4u) atomic_fetch_add(&m->saw_v4_version_req, 1);
                if (!negotiated_legacy && desired == 14u) atomic_fetch_add(&m->saw_v14_version_req, 1);
                resp[0] = m->protocol_version;
                resp[1] = 2u;
                resp[2] = (uint8_t)(m->stack_version & 0xFFu);
                resp[3] = (uint8_t)(m->stack_version >> 8);
                mock_send_ezsp(m, &last_tx, &ncp_tx_seq, ncp_rx_seq,
                               negotiated_legacy, seq, 0x80u, cid, resp, 4u);
                if (desired == 4u && m->protocol_version >= 8u) negotiated_legacy = 0;
            } else if (cid == 0x0005u) {
                atomic_fetch_add(&m->saw_nop, 1);
                int err_nop_exp = 1;
                if (atomic_compare_exchange_strong(&m->inject_ash_error_on_nop, &err_nop_exp, 0)) {
                    uint8_t err[3] = { 0xC2u, 0x02u, 0x0Bu };
                    sent_ash_error = 1;
                    mock_send_ash(m, err, sizeof err, 0);
                } else if (atomic_load(&m->drop_nops)) {
                    // Accept the ASH DATA frame but leave the EZSP request unanswered.
                    uint8_t ack = (uint8_t)(0x80u | ncp_rx_seq);
                    mock_send_ash(m, &ack, 1u, 0);
                } else {
                    uint8_t fc = 0x80u;
                    int cb_exp = 1;
                    if (atomic_compare_exchange_strong(&m->queue_callback_on_nop, &cb_exp, 0)) {
                        queued_down_cb = 1;
                        joined = 0;
                        fc = 0x84u; // callbackPending=1
                    }
                    mock_send_ezsp(m, &last_tx, &ncp_tx_seq, ncp_rx_seq,
                                   negotiated_legacy, seq, fc, cid, NULL, 0u);
                }
            } else if (cid == 0x0006u) {
                int cb_num = atomic_fetch_add(&m->saw_callback_cmd, 1) + 1;
                if (queued_down_cb) {
                    queued_down_cb = 0;
                    uint8_t cb[8];
                    size_t cl = mock_put_status(m->protocol_version, cb, 0x00000016u, 0x91u);
                    // Synchronous callback reply (cb_type=0x08 | callbackPending=0x04 -> 0x8C).
                    mock_send_ezsp(m, &last_tx, &ncp_tx_seq, ncp_rx_seq,
                                   negotiated_legacy, seq, 0x8Cu, 0x0019u, cb, cl);
                } else {
                    if (cb_num == 2) {
                        // Emit an unsolicited asynchronous callback (cb_type=0x10 | callbackPending=0x04
                        // -> fc_lo=0x94) with the SAME ezsp_seq right before noCallbacks; host must not
                        // let it complete EZSP_CMD_CALLBACK and trigger a spurious 3rd CALLBACK poll.
                        uint8_t dummy[2] = { 0x00u, 0x00u };
                        mock_send_ezsp(m, &last_tx, &ncp_tx_seq, ncp_rx_seq,
                                       negotiated_legacy, seq, 0x94u, 0x0099u, dummy, sizeof dummy);
                    }
                    mock_send_ezsp(m, &last_tx, &ncp_tx_seq, ncp_rx_seq,
                                   negotiated_legacy, seq, 0x80u, 0x0007u, NULL, 0u);
                }
            } else if (cid == 0x0026u) {
                memcpy(resp, m->eui64, 8u);
                mock_send_ezsp(m, &last_tx, &ncp_tx_seq, ncp_rx_seq,
                               negotiated_legacy, seq, 0x80u, cid, resp, 8u);
            } else if (cid == 0x0018u) {
                resp[0] = joined ? 2u : 0u;
                mock_send_ezsp(m, &last_tx, &ncp_tx_seq, ncp_rx_seq,
                               negotiated_legacy, seq, 0x80u, cid, resp, 1u);
            } else if (cid == 0x0017u) {
                atomic_fetch_add(&m->saw_network_init, 1);
                size_t sl = mock_put_status(m->protocol_version, resp,
                                            joined ? 0x00000000u : 0x00000017u,
                                            joined ? 0x00u : 0x93u);
                mock_send_ezsp(m, &last_tx, &ncp_tx_seq, ncp_rx_seq,
                               negotiated_legacy, seq, 0x80u, cid, resp, sl);
            } else if (cid == 0x0028u) {
                if (joined) {
                    size_t off = mock_put_status(m->protocol_version, resp, 0x00000000u, 0x00u);
                    resp[off++] = 2u; // EMBER_ROUTER
                    memcpy(resp + off, cur_epan, 8u);
                    resp[off + 8]  = (uint8_t)(cur_pan & 0xFFu);
                    resp[off + 9]  = (uint8_t)(cur_pan >> 8);
                    resp[off + 10] = 8u;
                    resp[off + 11] = cur_ch;
                    mock_send_ezsp(m, &last_tx, &ncp_tx_seq, ncp_rx_seq,
                                   negotiated_legacy, seq, 0x80u, cid, resp, off + 20u);
                } else {
                    size_t sl = mock_put_status(m->protocol_version, resp, 0x00000017u, 0x93u);
                    mock_send_ezsp(m, &last_tx, &ncp_tx_seq, ncp_rx_seq,
                                   negotiated_legacy, seq, 0x80u, cid, resp, sl);
                }
            } else if (cid == 0x0027u) {
                uint16_t nid = joined ? cur_node : 0xFFFEu;
                resp[0] = (uint8_t)(nid & 0xFFu);
                resp[1] = (uint8_t)(nid >> 8);
                mock_send_ezsp(m, &last_tx, &ncp_tx_seq, ncp_rx_seq,
                               negotiated_legacy, seq, 0x80u, cid, resp, 2u);
            } else if (cid == 0x0020u) {
                atomic_fetch_add(&m->saw_leave, 1);
                joined = 0;
                size_t sl = mock_put_status(m->protocol_version, resp, 0x00000000u, 0x00u);
                mock_send_ezsp(m, &last_tx, &ncp_tx_seq, ncp_rx_seq,
                               negotiated_legacy, seq, 0x80u, cid, resp, sl);
                if (atomic_load(&m->inject_ash_error_on_leave)) {
                    uint8_t err[3] = { 0xC2u, 0x02u, 0x0Bu };
                    mock_send_ash(m, err, sizeof err, 0);
                } else {
                    uint8_t cb[8];
                    size_t cl = mock_put_status(m->protocol_version, cb, 0x00000016u, 0x91u);
                    mock_send_ezsp(m, &last_tx, &ncp_tx_seq, ncp_rx_seq,
                                   negotiated_legacy, async_seq++, 0x90u, 0x0019u, cb, cl);
                }
            } else if (cid == 0x0068u) {
                if (plen == 43u && params[0] == 0x04u && params[1] == 0x09u &&
                    memcmp(params + 2, "ZigBeeAlliance09", 16u) == 0) {
                    atomic_store(&m->saw_security_valid, 1);
                }
                size_t sl = mock_put_status(m->protocol_version, resp, 0x00000000u, 0x00u);
                mock_send_ezsp(m, &last_tx, &ncp_tx_seq, ncp_rx_seq,
                               negotiated_legacy, seq, 0x80u, cid, resp, sl);
            } else if (cid == 0x001Au) {
                int scan_num = atomic_fetch_add(&m->saw_start_scan, 1) + 1;
                size_t sl = mock_put_status(m->protocol_version, resp, 0x00000000u, 0x00u);
                mock_send_ezsp(m, &last_tx, &ncp_tx_seq, ncp_rx_seq,
                               negotiated_legacy, seq, 0x80u, cid, resp, sl);
                int sdelay = atomic_load(&m->scan_delay_ms);
                if (sdelay > 0) usleep((useconds_t)sdelay * 1000u);
                if (atomic_load(&m->inject_ash_error_on_scan)) {
                    uint8_t err[3] = { 0xC2u, 0x02u, 0x0Bu };
                    mock_send_ash(m, err, sizeof err, 0);
                } else {
                    if (atomic_load(&m->emit_open_beacons)) {
                        uint16_t second_pan = atomic_load(&m->second_scan_pan);
                        if (scan_num >= 2 && second_pan != 0u) {
                            uint8_t b4[16] = {
                                25u, (uint8_t)(second_pan & 0xFFu), (uint8_t)(second_pan >> 8),
                                4,2,3,4,5,6,7,8, 1u, 2u, 4u, 250u, (uint8_t)-35
                            };
                            mock_send_ezsp(m, &last_tx, &ncp_tx_seq, ncp_rx_seq,
                                           negotiated_legacy, async_seq++, 0x90u, 0x001Bu, b4, sizeof b4);
                        } else {
                            uint8_t b1[16] = { 15u, 0x99u, 0x99u, 1,2,3,4,5,6,7,8, 0u, 2u, 1u, 255u, (uint8_t)-30 };
                            mock_send_ezsp(m, &last_tx, &ncp_tx_seq, ncp_rx_seq,
                                           negotiated_legacy, async_seq++, 0x90u, 0x001Bu, b1, sizeof b1);
                            uint8_t b2[16] = { 11u, 0x11u, 0x11u, 2,2,3,4,5,6,7,8, 1u, 2u, 2u, 110u, (uint8_t)-70 };
                            mock_send_ezsp(m, &last_tx, &ncp_tx_seq, ncp_rx_seq,
                                           negotiated_legacy, async_seq++, 0x90u, 0x001Bu, b2, sizeof b2);
                            uint8_t b3[16] = { 20u, 0x45u, 0x23u, 3,2,3,4,5,6,7,8, 1u, 2u, 3u, 240u, (uint8_t)-40 };
                            mock_send_ezsp(m, &last_tx, &ncp_tx_seq, ncp_rx_seq,
                                           negotiated_legacy, async_seq++, 0x90u, 0x001Bu, b3, sizeof b3);
                        }
                    }
                    uint8_t sc[8];
                    sc[0] = 26u;
                    int bad_scan = atomic_load(&m->fail_scan_complete);
                    size_t scl = 1u + mock_put_status(m->protocol_version, sc + 1u,
                                                      bad_scan ? 0x00000001u : 0x00000000u,
                                                      bad_scan ? 0x01u : 0x00u);
                    mock_send_ezsp(m, &last_tx, &ncp_tx_seq, ncp_rx_seq,
                                   negotiated_legacy, async_seq++, 0x90u, 0x001Cu, sc, scl);
                }
            } else if (cid == 0x001Fu && plen >= 21u) {
                atomic_fetch_add(&m->saw_join_attempts, 1);
                if (params[0] == 2u) atomic_store(&m->saw_join_router, 1);
                uint16_t jpan = (uint16_t)params[9] | ((uint16_t)params[10] << 8);
                atomic_store(&m->join_pan_seen, jpan);
                atomic_store(&m->join_channel_seen, params[12]);
                if (atomic_load(&m->refuse_router_join)) {
                    size_t sl = mock_put_status(m->protocol_version, resp, 0x0000000Fu, 0x70u);
                    mock_send_ezsp(m, &last_tx, &ncp_tx_seq, ncp_rx_seq,
                                   negotiated_legacy, seq, 0x80u, cid, resp, sl);
                } else {
                    size_t sl = mock_put_status(m->protocol_version, resp, 0x00000000u, 0x00u);
                    mock_send_ezsp(m, &last_tx, &ncp_tx_seq, ncp_rx_seq,
                                   negotiated_legacy, seq, 0x80u, cid, resp, sl);
                    if (atomic_load(&m->inject_ash_error_on_join)) {
                        uint8_t err[3] = { 0xC2u, 0x02u, 0x0Bu };
                        mock_send_ash(m, err, sizeof err, 0);
                    } else {
                        joined = 1;
                        memcpy(cur_epan, params + 1, 8u);
                        cur_pan = jpan;
                        cur_ch = params[12];
                        cur_node = 0x4567u;
                        uint8_t cb[8];
                        size_t cl = mock_put_status(m->protocol_version, cb, 0x00000015u, 0x90u);
                        mock_send_ezsp(m, &last_tx, &ncp_tx_seq, ncp_rx_seq,
                                       negotiated_legacy, async_seq++, 0x90u, 0x0019u, cb, cl);
                    }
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
    if (grantpt(m->master_fd) != 0 || unlockpt(m->master_fd) != 0 ||
        ptsname_r(m->master_fd, m->slave_path, sizeof m->slave_path) != 0) {
        close(m->master_fd);
        return -1;
    }
    struct termios tio;
    if (tcgetattr(m->master_fd, &tio) == 0) {
        cfmakeraw(&tio);
        (void)tcsetattr(m->master_fd, TCSANOW, &tio);
    }
    atomic_store(&m->stop, 0);
    if (pthread_create(&m->tid, NULL, mock_ncp_thread, m) != 0) {
        close(m->master_fd);
        return -1;
    }
    return 0;
}

static void mock_ncp_stop(mock_ncp_t *m) {
    atomic_store(&m->stop, 1);
    (void)pthread_join(m->tid, NULL);
    if (m->master_fd >= 0) { close(m->master_fd); m->master_fd = -1; }
}

static void check_diag(int ok, const char *label, const char *out) {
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

static int verify_uart_free(const char *path) {
    int fd = open(path, O_RDWR | O_NOCTTY | O_NONBLOCK);
    if (fd < 0) return 0;
    int ok = (flock(fd, LOCK_EX | LOCK_NB) == 0);
    close(fd);
    return ok;
}

static int verify_uart_tiocexcl_held(const char *path) {
    int fd = open(path, O_RDONLY | O_NOCTTY | O_NONBLOCK);
    if (fd < 0) return errno == EBUSY;
    int excl = 0;
    int rc = ioctl(fd, TIOCGEXCL, &excl);
    close(fd);
    return rc == 0 && excl == 1;
}

typedef struct {
    const char *slave_path;
    int ready_wr;
    int release_rd;
} exited_leader_arg_t;

static void *exited_leader_worker(void *raw) {
    exited_leader_arg_t *a = (exited_leader_arg_t *)raw;
    int cfd = open(a->slave_path, O_RDWR | O_NOCTTY);
    if (cfd < 0) _exit(20);
    struct termios tio;
    if (tcgetattr(cfd, &tio) != 0) _exit(21);
    cfsetispeed(&tio, B9600);
    cfsetospeed(&tio, B9600);
    if (tcsetattr(cfd, TCSANOW, &tio) != 0) _exit(22);

    // Wait until the thread-group leader has exited (zombie 'Z' in /proc/<pid>/stat), so
    // /proc/<pid>/fd is empty while this live worker thread still holds the UART fd.
    char stat_path[64], stat_buf[256];
    snprintf(stat_path, sizeof stat_path, "/proc/%lu/stat", (unsigned long)getpid());
    for (int i = 0; i < 200; i++) {
        int sfd = open(stat_path, O_RDONLY);
        if (sfd >= 0) {
            ssize_t n = read(sfd, stat_buf, sizeof stat_buf - 1);
            close(sfd);
            if (n > 0) {
                stat_buf[n] = '\0';
                char *rp = strrchr(stat_buf, ')');
                if (rp && rp[1] == ' ' && rp[2] == 'Z') break;
            }
        }
        usleep(5000);
    }

    uint8_t ok = 1;
    if (write(a->ready_wr, &ok, 1u) != 1) _exit(23);
    close(a->ready_wr);
    uint8_t go = 0;
    ssize_t rn = read(a->release_rd, &go, 1u);
    (void)rn;
    close(a->release_rd);
    struct termios after;
    if (tcgetattr(cfd, &after) != 0) _exit(24);
    int same = (cfgetispeed(&after) == B9600 && cfgetospeed(&after) == B9600);
    close(cfd);
    _exit(same ? 0 : 25);
}

static char clean_proc_root[256];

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

    // Regular file must be refused by S_ISCHR before flock/termios (even when flock-locked).
    char regpath[256];
    snprintf(regpath, sizeof regpath, "%s/not-a-tty", HAPANELD_TEST_TMP);
    int fd = open(regpath, O_CREAT | O_TRUNC | O_RDWR, 0600);
    CHECK(fd >= 0 && flock(fd, LOCK_EX | LOCK_NB) == 0, "regular-file fixture opens and locks");
    ezsp_test_set_uart_path(regpath);
    command("EZSPPROBE 115200_XON", out, sizeof out);
    check_diag(strstr(out, "EZSPPROBE state=unavailable ") != NULL,
               "EZSP rejects non-character-device file", out);
    if (fd >= 0) close(fd);

    // Non-TTY character device (/dev/full) must fail closed on strict TIOCEXCL.
    ezsp_test_set_uart_path("/dev/full");
    command("EZSPPROBE 115200_XON", out, sizeof out);
    check_diag(strstr(out, "EZSPPROBE state=unavailable ") != NULL,
               "EZSP rejects non-TTY char device via strict TIOCEXCL", out);

    // Passive EZSPSTATUS reports unavailable on missing path and stopped on free PTY without writing UART.
    char missing_path[256];
    snprintf(missing_path, sizeof missing_path, "%s/no-such-tty", HAPANELD_TEST_TMP);
    unlink(missing_path);
    ezsp_test_set_uart_path(missing_path);
    command("EZSPSTATUS", out, sizeof out);
    check_diag(strstr(out, "EZSPSTATUS state=unavailable ") != NULL,
               "passive EZSPSTATUS reports unavailable when UART node is missing", out);

    // Symlink to a real PTY must be refused by O_NOFOLLOW / lstat.
    mock_ncp_t ncp = { .protocol_version = 14u, .stack_version = 0x8020u };
    CHECK(mock_ncp_start(&ncp) == 0, "mock PTY starts for symlink test");
    ezsp_test_set_uart_path(ncp.slave_path);
    // EZSPPROBE, EZSPSTART, and EZSPJOIN are not dispatched in commands.def (1.1.0); dispatch()
    // must reject all three with ERR and zero UART bytes even when a live PTY is present.
    const char *removed[] = {
        "EZSPPROBE 115200_XON", "EZSPPROBE AUTO",
        "EZSPSTART 115200_XON", "EZSPSTART AUTO",
        "EZSPJOIN",
    };
    for (size_t i = 0; i < sizeof removed / sizeof removed[0]; i++) {
        dispatch_command(removed[i], out, sizeof out);
        check_diag(strcmp(out, "ERR\n") == 0,
                   "dispatch rejects removed native-router verb with ERR", out);
    }
    CHECK(atomic_load(&ncp.saw_any_rx_byte) == 0,
          "removed EZSPPROBE/EZSPSTART/EZSPJOIN verbs transmit zero UART bytes through dispatch");
    command("EZSPSTOP", out, sizeof out);
    command("EZSPSTATUS", out, sizeof out);
    check_diag(strstr(out, "EZSPSTATUS state=stopped ") != NULL && atomic_load(&ncp.saw_any_rx_byte) == 0,
               "passive EZSPSTATUS reports stopped on free PTY without touching UART", out);
    char linkpath[256];
    snprintf(linkpath, sizeof linkpath, "%s/tty-link", HAPANELD_TEST_TMP);
    unlink(linkpath);
    CHECK(symlink(ncp.slave_path, linkpath) == 0, "symlink fixture created");
    ezsp_test_set_uart_path(linkpath);
    command("EZSPPROBE 115200_XON", out, sizeof out);
    check_diag(strstr(out, "EZSPPROBE state=unavailable ") != NULL,
               "EZSP refuses symlinked UART node", out);

    // Noncooperating external process holding an ordinary open() (NO flock, NO TIOCEXCL) must
    // remain completely undisturbed (busy reported, termios preserved, zero UART bytes transmitted).
    // Uses real /proc (NULL override) to verify live kernel /proc/<pid>/fd and /proc/<pid>/task/<tid>/fd.
    ezsp_test_set_uart_path(ncp.slave_path);
    ezsp_test_set_proc_root(NULL);
    int ready_pipe[2], release_pipe[2];
    CHECK(pipe(ready_pipe) == 0 && pipe(release_pipe) == 0, "holder sync pipes open");
    pid_t child = fork();
    if (child == 0) {
        close(ready_pipe[0]);
        close(release_pipe[1]);
        int cfd = open(ncp.slave_path, O_RDWR | O_NOCTTY);
        if (cfd < 0) _exit(10);
        struct termios tio;
        if (tcgetattr(cfd, &tio) != 0) _exit(11);
        cfsetispeed(&tio, B9600);
        cfsetospeed(&tio, B9600);
        if (tcsetattr(cfd, TCSANOW, &tio) != 0) _exit(12);
        uint8_t ok = 1;
        if (write(ready_pipe[1], &ok, 1u) != 1) _exit(13);
        uint8_t go = 0;
        ssize_t rn = read(release_pipe[0], &go, 1u);
        (void)rn;
        struct termios after;
        if (tcgetattr(cfd, &after) != 0) _exit(14);
        int same = (cfgetispeed(&after) == B9600 && cfgetospeed(&after) == B9600);
        close(cfd);
        _exit(same ? 0 : 15);
    }
    CHECK(child > 0, "external holder child forks");
    close(ready_pipe[1]);
    close(release_pipe[0]);
    uint8_t ready = 0;
    CHECK(read(ready_pipe[0], &ready, 1u) == 1 && ready == 1, "external holder opened ordinary fd");
    close(ready_pipe[0]);
    command("EZSPSTATUS", out, sizeof out);
    check_diag(strstr(out, "EZSPSTATUS state=busy ") != NULL,
               "passive EZSPSTATUS detects noncooperating external UART holder", out);
    command("EZSPPROBE 115200_XON", out, sizeof out);
    check_diag(strstr(out, "EZSPPROBE state=busy ") != NULL,
               "EZSPPROBE fails closed as busy for noncooperating external holder", out);
    command("EZSPSTART 115200_XON", out, sizeof out);
    check_diag(strstr(out, "EZSPSTART state=busy ") != NULL,
               "EZSPSTART fails closed as busy for noncooperating external holder", out);
    CHECK(atomic_load(&ncp.saw_any_rx_byte) == 0,
          "noncooperating external holder sees zero UART bytes from EZSPSTATUS/PROBE/START");
    uint8_t go = 1;
    ssize_t wn = write(release_pipe[1], &go, 1u);
    (void)wn;
    close(release_pipe[1]);
    int wstatus = 0;
    CHECK(waitpid(child, &wstatus, 0) == child && WIFEXITED(wstatus) && WEXITSTATUS(wstatus) == 0,
          "noncooperating external holder termios remains undisturbed");

    // Live worker thread holding UART after its thread-group leader exits (/proc/<pid>/fd empty,
    // /proc/<pid>/task/<tid>/fd still holds the PTY) must also be detected with zero UART I/O.
    {
        int rdy[2], rel[2];
        CHECK(pipe(rdy) == 0 && pipe(rel) == 0, "exited-leader sync pipes open");
        int rx_before = atomic_load(&ncp.saw_any_rx_byte);
        pid_t lchild = fork();
        if (lchild == 0) {
            close(rdy[0]);
            close(rel[1]);
            static exited_leader_arg_t arg;
            arg.slave_path = ncp.slave_path;
            arg.ready_wr = rdy[1];
            arg.release_rd = rel[0];
            pthread_t wt;
            if (pthread_create(&wt, NULL, exited_leader_worker, &arg) != 0) _exit(19);
            pthread_exit(NULL);
        }
        CHECK(lchild > 0, "exited-leader holder child forks");
        close(rdy[1]);
        close(rel[0]);
        uint8_t r = 0;
        CHECK(read(rdy[0], &r, 1u) == 1 && r == 1, "exited-leader worker holds UART after leader exit");
        close(rdy[0]);
        command("EZSPSTATUS", out, sizeof out);
        check_diag(strstr(out, "EZSPSTATUS state=busy ") != NULL,
                   "passive EZSPSTATUS detects live thread holder after thread-group leader exits", out);
        command("EZSPPROBE 115200_XON", out, sizeof out);
        check_diag(strstr(out, "EZSPPROBE state=busy ") != NULL,
                   "EZSPPROBE fails closed as busy when live thread holds UART after leader exit", out);
        command("EZSPSTART 115200_XON", out, sizeof out);
        check_diag(strstr(out, "EZSPSTART state=busy ") != NULL,
                   "EZSPSTART fails closed as busy when live thread holds UART after leader exit", out);
        CHECK(atomic_load(&ncp.saw_any_rx_byte) == rx_before,
              "exited-leader live thread holder sees zero UART bytes from EZSPSTATUS/PROBE/START");
        uint8_t g = 1;
        ssize_t w = write(rel[1], &g, 1u);
        (void)w;
        close(rel[1]);
        int ls = 0;
        CHECK(waitpid(lchild, &ls, 0) == lchild && WIFEXITED(ls) && WEXITSTATUS(ls) == 0,
              "exited-leader live thread holder termios remains undisturbed");
    }
    ezsp_test_set_proc_root(clean_proc_root);

    // Busy lock held by another descriptor in the same process must also fail closed as busy.
    int holder = open(ncp.slave_path, O_RDWR | O_NOCTTY | O_NONBLOCK);
    CHECK(holder >= 0 && flock(holder, LOCK_EX | LOCK_NB) == 0, "competing UART holder acquires flock");
    command("EZSPSTART 115200_XON", out, sizeof out);
    check_diag(strstr(out, "EZSPSTART state=busy ") != NULL,
               "EZSPSTART fails closed as busy when another holder owns flock", out);
    close(holder);

    // Incomplete /proc scan (unreadable PID fd table or failed fd stat) must fail closed without
    // opening, configuring, flushing, or sending ASH RST to the UART.
    {
        char fake_proc[256], pid_dir[300], fd_path[320];
        snprintf(fake_proc, sizeof fake_proc, "%s/proc-incomplete", HAPANELD_TEST_TMP);
        mkdir(fake_proc, 0700);
        snprintf(pid_dir, sizeof pid_dir, "%s/99991", fake_proc);
        mkdir(pid_dir, 0700);
        snprintf(fd_path, sizeof fd_path, "%s/fd", pid_dir);
        unlink(fd_path);
        // A regular file at <proc>/99991/fd makes opendir() fail with ENOTDIR even under uid=0.
        int f = open(fd_path, O_CREAT | O_TRUNC | O_WRONLY, 0600);
        CHECK(f >= 0, "incomplete-proc ENOTDIR fixture created");
        if (f >= 0) close(f);

        int rx_before = atomic_load(&ncp.saw_any_rx_byte);
        ezsp_test_set_proc_root(fake_proc);
        command("EZSPSTATUS", out, sizeof out);
        check_diag(strstr(out, "EZSPSTATUS state=error ") != NULL,
                   "incomplete /proc fd-dir scan preserves error rather than reporting stopped", out);
        command("EZSPPROBE 115200_XON", out, sizeof out);
        check_diag(strstr(out, "EZSPPROBE state=error ") != NULL,
                   "incomplete /proc fd-dir scan fails closed on EZSPPROBE", out);
        command("EZSPSTART 115200_XON", out, sizeof out);
        check_diag(strstr(out, "EZSPSTART state=error ") != NULL,
                   "incomplete /proc fd-dir scan fails closed on EZSPSTART", out);
        CHECK(atomic_load(&ncp.saw_any_rx_byte) == rx_before,
              "incomplete /proc fd-dir scan transmits zero UART bytes");

        // Now test a readable fd directory containing an unstatable ELOOP fd entry.
        unlink(fd_path);
        mkdir(fd_path, 0700);
        char loop_a[340], loop_b[340];
        snprintf(loop_a, sizeof loop_a, "%s/3", fd_path);
        snprintf(loop_b, sizeof loop_b, "%s/loop-target", pid_dir);
        unlink(loop_a); unlink(loop_b);
        CHECK(symlink(loop_b, loop_a) == 0 && symlink(loop_a, loop_b) == 0,
              "incomplete-proc ELOOP fd fixture created");
        command("EZSPSTATUS", out, sizeof out);
        check_diag(strstr(out, "EZSPSTATUS state=error ") != NULL,
                   "incomplete /proc fd fstatat failure preserves error rather than reporting stopped", out);
        command("EZSPSTART 115200_XON", out, sizeof out);
        check_diag(strstr(out, "EZSPSTART state=error ") != NULL,
                   "incomplete /proc fd fstatat failure fails closed on EZSPSTART", out);
        CHECK(atomic_load(&ncp.saw_any_rx_byte) == rx_before,
              "incomplete /proc fd fstatat failure transmits zero UART bytes");
        ezsp_test_set_proc_root(clean_proc_root);
        command("EZSPSTOP", out, sizeof out);

        // Non-canonical or >INT_MAX numeric directory names under /proc are not valid Linux PIDs and
        // must be ignored rather than misparsed or treated as incomplete scan errors.
        char nonpid_proc[256], over_dir[300], over_fd[320], lead_dir[300], lead_fd[320];
        snprintf(nonpid_proc, sizeof nonpid_proc, "%s/proc-nonpid", HAPANELD_TEST_TMP);
        mkdir(nonpid_proc, 0700);
        snprintf(over_dir, sizeof over_dir, "%s/4294967296", nonpid_proc);
        mkdir(over_dir, 0700);
        snprintf(over_fd, sizeof over_fd, "%s/fd", over_dir);
        int of = open(over_fd, O_CREAT | O_TRUNC | O_WRONLY, 0600);
        CHECK(of >= 0, "over-INT_MAX /proc fixture created");
        if (of >= 0) close(of);
        snprintf(lead_dir, sizeof lead_dir, "%s/00099991", nonpid_proc);
        mkdir(lead_dir, 0700);
        snprintf(lead_fd, sizeof lead_fd, "%s/fd", lead_dir);
        int lf = open(lead_fd, O_CREAT | O_TRUNC | O_WRONLY, 0600);
        CHECK(lf >= 0, "leading-zero /proc fixture created");
        if (lf >= 0) close(lf);
        ezsp_test_set_proc_root(nonpid_proc);
        command("EZSPSTATUS", out, sizeof out);
        check_diag(strstr(out, "EZSPSTATUS state=stopped ") != NULL,
                   "EZSPSTATUS ignores non-canonical and >INT_MAX /proc directory entries", out);
        ezsp_test_set_proc_root(clean_proc_root);
    }
    mock_ncp_stop(&ncp);

    CHECK(sysexec_stub_count_run("") == 0 && sysexec_stub_count_argv_calls() == 0,
          "EZSP never executes shell subprocesses");
}

static void test_ezsp_v14_fragmented_probe_start_callbacks_stop(void) {
    char out[512];
    mock_ncp_t ncp = {
        .protocol_version = 14u,
        .stack_version = 0x8020u,
        // Include raw 0xF8 and 0xFF inside payload to prove neither is stripped/dropped in-frame.
        .eui64 = { 0x11, 0x22, 0xF8, 0xFF, 0x55, 0x66, 0x77, 0x88 },
        .epan  = { 0x01, 0xF8, 0x03, 0x04, 0x05, 0x06, 0x07, 0xA8 },
        .initially_joined = 1,
        .pan_id = 0x1A2Bu,
        .channel = 15u,
        .node_id = 0x1234u,
        .inject_nak_once = 1,
        .corrupt_crc_once = 1,
        .prepend_wake_bytes = 1,
        .fragment_delay_us = 3000,
    };
    CHECK(mock_ncp_start(&ncp) == 0, "mock EZSP v14 fragmented PTY starts");
    ezsp_test_set_uart_path(ncp.slave_path);

    // Fragmented read + 0xFF wake + 0xF8/0xFF payload + host-side NAK on bad CRC + NCP-side NAK.
    command("EZSPPROBE 115200_XON", out, sizeof out);
    check_diag(strstr(out, "EZSPPROBE state=ok mode=115200_XON ezsp=14 stack=8020 "
                           "eui64=88776655fff82211 joined=1 role=router pan=0x1a2b "
                           "epan=a80706050403f801 channel=15 node=0x1234\n") != NULL,
               "EZSPPROBE handles fragmented UART reads, 0xF8/0xFF data, CRC NAK retry, and epan=", out);
    CHECK(atomic_load(&ncp.saw_host_nak) >= 1, "host transmits ASH NAK on corrupted NCP DATA CRC");
    CHECK(atomic_load(&ncp.saw_network_init) == 0 && atomic_load(&ncp.saw_join_router) == 0 &&
          atomic_load(&ncp.saw_leave) == 0 && atomic_load(&ncp.saw_bootloader_cmd) == 0,
          "EZSPPROBE is strictly read-only and never invokes standalone bootloader");

    // Start with AUTO under fragmented UART timing.
    command("EZSPSTART AUTO", out, sizeof out);
    check_diag(strstr(out, "EZSPSTART state=running mode=115200_XON ezsp=14 stack=8020") != NULL &&
               strstr(out, "joined=1 role=router pan=0x1a2b epan=a80706050403f801 channel=15 node=0x1234\n") != NULL,
               "EZSPSTART AUTO succeeds under fragmented UART timing and reports epan=", out);
    CHECK(atomic_load(&ncp.saw_network_init) == 1, "EZSPSTART invokes networkInit once");
    CHECK(verify_uart_tiocexcl_held(ncp.slave_path), "EZSPSTART holds kernel TIOCEXCL lock on UART");

    // Probe while running returns live snapshot without resetting the radio; repeated START is idempotent.
    int rst_before = atomic_load(&ncp.saw_rst);
    command("EZSPPROBE 115200_XON", out, sizeof out);
    CHECK(strstr(out, "EZSPPROBE state=ok mode=115200_XON ezsp=14") != NULL &&
          atomic_load(&ncp.saw_rst) == rst_before,
          "EZSPPROBE while running returns live snapshot without disrupting UART");
    command("EZSPSTART 115200_XON", out, sizeof out);
    CHECK(strstr(out, "EZSPSTART state=running ") != NULL && atomic_load(&ncp.saw_rst) == rst_before,
          "repeated EZSPSTART for active mode is idempotent");

    // Exercise queued EZSP_CMD_CALLBACK (0x0006) -> sync 0x8C stackStatusHandler(NETWORK_DOWN) ->
    // coinciding-seq async 0x94 ignored -> 0x80 noCallbacks (0x0007) in exactly 2 CALLBACK polls.
    atomic_store(&ncp.fragment_delay_us, 0);
    atomic_store(&ncp.queue_callback_on_nop, 1);
    wait_status_contains("joined=0 role=none pan=- epan=- channel=0 node=-", 2000, out, sizeof out);
    usleep(80000); // allow any spurious extra CALLBACK poll to fire if type-10 completed CALLBACK
    check_diag(strstr(out, "joined=0 role=none pan=- epan=- channel=0 node=-") != NULL &&
               atomic_load(&ncp.saw_callback_cmd) == 2,
               "worker drains queued callbacks via EZSP_CMD_CALLBACK until noCallbacks and refreshes state", out);

    command("EZSPSTOP", out, sizeof out);
    CHECK(strcmp(out, "OK\n") == 0, "EZSPSTOP returns OK");
    command("EZSPSTATUS", out, sizeof out);
    CHECK(strstr(out, "EZSPSTATUS state=stopped ") != NULL, "EZSPSTATUS reports stopped after EZSPSTOP");
    CHECK(verify_uart_free(ncp.slave_path), "EZSPSTOP releases exclusive UART lock cleanly");

    mock_ncp_stop(&ncp);
}

static void test_ezsp_v8_router_join_scan_errors_and_unsupported_release(void) {
    char out[512];
    mock_ncp_t ncp = {
        .protocol_version = 8u,
        .stack_version = 0x6A10u,
        .eui64 = { 0xA0, 0xB1, 0xC2, 0xD3, 0xE4, 0xF5, 0x06, 0x17 },
        .initially_joined = 0,
        .emit_open_beacons = 1,
        .fragment_delay_us = 2000,
    };
    CHECK(mock_ncp_start(&ncp) == 0, "mock EZSP v8 PTY starts");
    ezsp_test_set_uart_path(ncp.slave_path);

    command("EZSPJOIN", out, sizeof out);
    CHECK(strcmp(out, "EZSPJOIN state=stopped seq=0\n") == 0, "EZSPJOIN reports stopped when driver is not running");

    command("EZSPSTART 115200_RTS", out, sizeof out);
    check_diag(strstr(out, "EZSPSTART state=running mode=115200_RTS ezsp=8 stack=6a10") != NULL &&
               strstr(out, "joined=0 role=none pan=- epan=- channel=0 node=-") != NULL,
               "EZSPSTART v8 handles fragmented reads and unjoined EmberStatus", out);

    // Failed scanCompleteHandler status must abort join without calling joinNetwork.
    atomic_store(&ncp.fragment_delay_us, 0);
    atomic_store(&ncp.fail_scan_complete, 1);
    command("EZSPJOIN", out, sizeof out);
    CHECK(strncmp(out, "EZSPJOIN state=searching seq=", 29) == 0, "EZSPJOIN triggers asynchronous router search");
    wait_status_contains("join=failed", 2000, out, sizeof out);
    check_diag(strstr(out, "join=failed") != NULL && atomic_load(&ncp.saw_join_router) == 0,
               "non-OK scanCompleteHandler fails join without attempting joinNetwork", out);

    // Clean scan joins strongest open beacon as EMBER_ROUTER.
    atomic_store(&ncp.fail_scan_complete, 0);
    command("EZSPJOIN", out, sizeof out);
    wait_status_contains("join=joined", 2000, out, sizeof out);
    check_diag(strstr(out, "joined=1 role=router pan=0x2345 epan=0807060504030203 channel=20 node=0x4567 join=joined") != NULL,
               "EZSPJOIN selects strongest LQI open beacon, joins as EMBER_ROUTER, and reports epan=", out);
    CHECK(atomic_load(&ncp.saw_security_valid) == 1,
          "EZSPJOIN configures Zigbee 3.0 bitmask 0x0904 and ZigBeeAlliance09 key");
    CHECK(atomic_load(&ncp.saw_join_router) == 1 && atomic_load(&ncp.join_pan_seen) == 0x2345u &&
          atomic_load(&ncp.join_channel_seen) == 20u && atomic_load(&ncp.saw_bootloader_cmd) == 0,
          "EZSPJOIN sends nodeType=EMBER_ROUTER, skips closed/weaker beacons, never flashes");

    // Re-join with no open beacons leaves prior network and clears all stale network fields.
    atomic_store(&ncp.emit_open_beacons, 0);
    command("EZSPJOIN", out, sizeof out);
    wait_status_contains("join=no_network", 2000, out, sizeof out);
    check_diag(strstr(out, "joined=0 role=none pan=- epan=- channel=0 node=- join=no_network") != NULL &&
               atomic_load(&ncp.saw_leave) == 1,
               "EZSPJOIN clears stale network parameters after leave when no open beacon is found", out);

    // Router-refusing NCP -> transitions to state=unsupported_ncp AND immediately releases UART.
    atomic_store(&ncp.emit_open_beacons, 1);
    atomic_store(&ncp.refuse_router_join, 1);
    command("EZSPJOIN", out, sizeof out);
    wait_status_contains("state=unsupported_ncp", 2000, out, sizeof out);
    check_diag(strstr(out, "state=unsupported_ncp") != NULL &&
               strstr(out, "joined=0 role=none pan=- epan=- channel=0 node=- join=unsupported_ncp") != NULL &&
               atomic_load(&ncp.saw_bootloader_cmd) == 0,
               "EZSPJOIN transitions to state=unsupported_ncp without flashing when NCP refuses router", out);
    CHECK(verify_uart_free(ncp.slave_path),
          "worker immediately releases UART upon state=unsupported_ncp before EZSPSTOP");

    command("EZSPSTOP", out, sizeof out);
    mock_ncp_stop(&ncp);
}

static void test_post_negotiation_drops_noise_stop_and_hangup(void) {
    char out[512];

    // 1. Silent radio at probe/start.
    mock_ncp_t silent = { .protocol_version = 14u, .silent = 1 };
    CHECK(mock_ncp_start(&silent) == 0, "silent PTY starts");
    ezsp_test_set_uart_path(silent.slave_path);
    command("EZSPPROBE AUTO", out, sizeof out);
    check_diag(strstr(out, "EZSPPROBE state=radio_unresponsive ") != NULL,
               "EZSPPROBE AUTO fails cleanly as radio_unresponsive on silent radio", out);
    command("EZSPSTART 115200_XON", out, sizeof out);
    check_diag(strstr(out, "EZSPSTART state=radio_unresponsive ") != NULL,
               "EZSPSTART reports radio_unresponsive on silent radio", out);
    mock_ncp_stop(&silent);

    // 2. Post-negotiation transport drop (ezspVersion succeeds, then radio goes dark).
    mock_ncp_t half = { .protocol_version = 14u, .stack_version = 0x8020u, .drop_after_version = 1 };
    CHECK(mock_ncp_start(&half) == 0, "post-version-drop PTY starts");
    ezsp_test_set_uart_path(half.slave_path);
    command("EZSPPROBE 115200_XON", out, sizeof out);
    check_diag(strstr(out, "EZSPPROBE state=radio_unresponsive ") != NULL,
               "EZSPPROBE propagates post-negotiation I/O failure as radio_unresponsive", out);
    CHECK(verify_uart_free(half.slave_path), "failed EZSPPROBE releases UART");
    command("EZSPSTART 115200_XON", out, sizeof out);
    check_diag(strstr(out, "EZSPSTART state=radio_unresponsive ") != NULL,
               "EZSPSTART propagates post-negotiation I/O failure as radio_unresponsive", out);
    CHECK(verify_uart_free(half.slave_path), "failed EZSPSTART releases UART without spawning worker");
    mock_ncp_stop(&half);

    // 3. Continuous RX noise must not prevent prompt EZSPSTOP.
    mock_ncp_t noisy = {
        .protocol_version = 14u, .stack_version = 0x8020u,
        .initially_joined = 1, .pan_id = 0x2222u, .channel = 15u, .node_id = 0x0002u,
    };
    CHECK(mock_ncp_start(&noisy) == 0, "noisy PTY starts");
    ezsp_test_set_uart_path(noisy.slave_path);
    command("EZSPSTART 115200_XON", out, sizeof out);
    CHECK(strstr(out, "EZSPSTART state=running ") != NULL, "noisy worker starts cleanly");
    atomic_store(&noisy.continuous_noise, 1);
    usleep(30000);
    uint64_t t0 = now_ms();
    command("EZSPSTOP", out, sizeof out);
    uint64_t dt = now_ms() - t0;
    CHECK(strcmp(out, "OK\n") == 0 && dt < 500u,
          "EZSPSTOP terminates worker promptly under continuous RX noise");
    CHECK(verify_uart_free(noisy.slave_path), "EZSPSTOP under RX noise releases UART");
    mock_ncp_stop(&noisy);

    // 4. Keepalive drop transitions running worker cleanly to radio_unresponsive, clears network fields, and releases UART.
    mock_ncp_t drop = {
        .protocol_version = 14u, .stack_version = 0x8020u,
        .epan = { 0x10, 0x20, 0x30, 0x40, 0x50, 0x60, 0x70, 0x80 },
        .initially_joined = 1, .pan_id = 0x3333u, .channel = 25u, .node_id = 0x0010u,
        .drop_nops = 1,
    };
    CHECK(mock_ncp_start(&drop) == 0, "keepalive-drop PTY starts");
    ezsp_test_set_uart_path(drop.slave_path);
    command("EZSPSTART 115200_XON", out, sizeof out);
    check_diag(strstr(out, "EZSPSTART state=running ") != NULL &&
               strstr(out, "joined=1 role=router pan=0x3333 epan=8070605040302010 channel=25 node=0x0010") != NULL,
               "keepalive-drop worker starts with populated network fields", out);
    wait_status_contains("state=radio_unresponsive", 2500, out, sizeof out);
    // The next NOP is sent only after the previous request times out. Three accepted
    // requests prove the worker survived two misses and exited without sending a fourth.
    int nops = atomic_load(&drop.saw_nop);
    if (nops != 3) printf("  got: %d logical NOP requests\n", nops);
    CHECK(nops == 3, "worker survives two logical NOP misses and exits on the third");
    check_diag(strstr(out, "state=radio_unresponsive ") != NULL &&
               strstr(out, "joined=unknown role=none pan=- epan=- channel=0 node=-") != NULL,
               "worker exits to radio_unresponsive with cleared network fields after keepalive failures", out);
    CHECK(verify_uart_free(drop.slave_path), "worker releases UART on keepalive failure");
    command("EZSPSTOP", out, sizeof out);
    mock_ncp_stop(&drop);

    // 5. EZSP v14 join (4-byte sl_status_t) + mid-run UART hangup while running clears network fields.
    mock_ncp_t v14j = {
        .protocol_version = 14u, .stack_version = 0x8020u,
        .eui64 = { 0x01, 0x02, 0x03, 0x04, 0x05, 0x06, 0x07, 0x08 },
        .initially_joined = 0, .emit_open_beacons = 1,
    };
    CHECK(mock_ncp_start(&v14j) == 0, "EZSP v14 join PTY starts");
    ezsp_test_set_uart_path(v14j.slave_path);
    command("EZSPSTART 57600_XON", out, sizeof out);
    check_diag(strstr(out, "EZSPSTART state=running mode=57600_XON ezsp=14") != NULL &&
               strstr(out, "joined=0 role=none pan=- epan=-") != NULL,
               "EZSPSTART v14 handles 57600_XON and 4-byte SL_STATUS_NOT_JOINED", out);
    command("EZSPJOIN", out, sizeof out);
    wait_status_contains("join=joined", 2000, out, sizeof out);
    check_diag(strstr(out, "joined=1 role=router pan=0x2345 epan=0807060504030203 channel=20 node=0x4567 join=joined") != NULL,
               "EZSPJOIN v14 decodes 4-byte SL_STATUS_NETWORK_UP and updates live parameters", out);
    // Close PTY master while worker is running -> simulates UART hangup.
    mock_ncp_stop(&v14j);
    wait_status_contains("state=radio_unresponsive", 2000, out, sizeof out);
    check_diag(strstr(out, "state=radio_unresponsive ") != NULL &&
               strstr(out, "joined=unknown role=none pan=- epan=- channel=0 node=-") != NULL,
               "running worker clears stale network fields and goes radio_unresponsive on UART hangup", out);
    command("EZSPSTOP", out, sizeof out);

    // 6. EZSP v14 SL_STATUS_NOT_SUPPORTED -> state=unsupported_ncp and UART release.
    mock_ncp_t v14u = {
        .protocol_version = 14u, .stack_version = 0x8020u,
        .initially_joined = 0, .emit_open_beacons = 1, .refuse_router_join = 1,
    };
    CHECK(mock_ncp_start(&v14u) == 0, "EZSP v14 unsupported PTY starts");
    ezsp_test_set_uart_path(v14u.slave_path);
    command("EZSPSTART 115200_XON", out, sizeof out);
    CHECK(strstr(out, "EZSPSTART state=running ") != NULL, "v14 unsupported worker starts");
    command("EZSPJOIN", out, sizeof out);
    wait_status_contains("state=unsupported_ncp", 2000, out, sizeof out);
    check_diag(strstr(out, "state=unsupported_ncp") != NULL && strstr(out, "join=unsupported_ncp") != NULL,
               "EZSPJOIN v14 classifies 4-byte SL_STATUS_NOT_SUPPORTED as unsupported_ncp", out);
    CHECK(verify_uart_free(v14u.slave_path), "v14 unsupported_ncp immediately releases UART");
    command("EZSPSTOP", out, sizeof out);
    mock_ncp_stop(&v14u);
}

static void test_async_wait_ash_error_releases_uart(void) {
    char out[512];

    // 1. ASH ERROR while waiting for scanCompleteHandler must exit worker and release UART.
    mock_ncp_t err_scan = {
        .protocol_version = 14u, .stack_version = 0x8020u,
        .initially_joined = 0, .inject_ash_error_on_scan = 1,
    };
    CHECK(mock_ncp_start(&err_scan) == 0, "ASH-error-on-scan PTY starts");
    ezsp_test_set_uart_path(err_scan.slave_path);
    command("EZSPSTART 115200_XON", out, sizeof out);
    CHECK(strstr(out, "EZSPSTART state=running ") != NULL, "scan-error worker starts");
    command("EZSPJOIN", out, sizeof out);
    wait_status_contains("state=radio_unresponsive", 2000, out, sizeof out);
    check_diag(strstr(out, "state=radio_unresponsive ") != NULL &&
               strstr(out, "joined=unknown role=none pan=- epan=- channel=0 node=-") != NULL,
               "ASH ERROR during scan exits worker to radio_unresponsive with cleared network fields", out);
    CHECK(verify_uart_free(err_scan.slave_path), "ASH ERROR during scan releases UART before EZSPSTOP");
    command("EZSPSTOP", out, sizeof out);
    mock_ncp_stop(&err_scan);

    // 2. ASH ERROR while waiting for leave NETWORK_DOWN must exit worker and release UART.
    mock_ncp_t err_leave = {
        .protocol_version = 14u, .stack_version = 0x8020u,
        .epan = { 1,2,3,4,5,6,7,8 }, .initially_joined = 1, .pan_id = 0x5555u, .channel = 15u, .node_id = 0x1111u,
        .inject_ash_error_on_leave = 1,
    };
    CHECK(mock_ncp_start(&err_leave) == 0, "ASH-error-on-leave PTY starts");
    ezsp_test_set_uart_path(err_leave.slave_path);
    command("EZSPSTART 115200_XON", out, sizeof out);
    CHECK(strstr(out, "EZSPSTART state=running ") != NULL, "leave-error worker starts");
    command("EZSPJOIN", out, sizeof out);
    wait_status_contains("state=radio_unresponsive", 2000, out, sizeof out);
    check_diag(strstr(out, "state=radio_unresponsive ") != NULL &&
               strstr(out, "joined=unknown role=none pan=- epan=- channel=0 node=-") != NULL &&
               atomic_load(&err_leave.saw_start_scan) == 0,
               "ASH ERROR during leave exits worker to radio_unresponsive without continuing to scan", out);
    CHECK(verify_uart_free(err_leave.slave_path), "ASH ERROR during leave releases UART before EZSPSTOP");
    command("EZSPSTOP", out, sizeof out);
    mock_ncp_stop(&err_leave);

    // 3. ASH ERROR while waiting for join NETWORK_UP must abort immediately without trying next candidate.
    mock_ncp_t err_join = {
        .protocol_version = 14u, .stack_version = 0x8020u,
        .initially_joined = 0, .emit_open_beacons = 1, .inject_ash_error_on_join = 1,
    };
    CHECK(mock_ncp_start(&err_join) == 0, "ASH-error-on-join PTY starts");
    ezsp_test_set_uart_path(err_join.slave_path);
    command("EZSPSTART 115200_XON", out, sizeof out);
    CHECK(strstr(out, "EZSPSTART state=running ") != NULL, "join-error worker starts");
    command("EZSPJOIN", out, sizeof out);
    wait_status_contains("state=radio_unresponsive", 2000, out, sizeof out);
    check_diag(strstr(out, "state=radio_unresponsive ") != NULL &&
               strstr(out, "joined=unknown role=none pan=- epan=- channel=0 node=-") != NULL &&
               atomic_load(&err_join.saw_join_attempts) == 1,
               "ASH ERROR during join aborts candidate loop and releases UART cleanly", out);
    CHECK(verify_uart_free(err_join.slave_path), "ASH ERROR during join releases UART before EZSPSTOP");
    command("EZSPSTOP", out, sizeof out);
    mock_ncp_stop(&err_join);

    // 4. Single confirmed ASH ERROR during idle keepalive NOP must exit immediately (not wait for
    // 3 misses), clear all stale network fields, and release UART before EZSPSTOP.
    mock_ncp_t err_nop = {
        .protocol_version = 14u, .stack_version = 0x8020u,
        .epan = { 0x11, 0x22, 0x33, 0x44, 0x55, 0x66, 0x77, 0x88 },
        .initially_joined = 1, .pan_id = 0x4444u, .channel = 15u, .node_id = 0x2222u,
        .inject_ash_error_on_nop = 1,
    };
    CHECK(mock_ncp_start(&err_nop) == 0, "ASH-error-on-nop PTY starts");
    ezsp_test_set_uart_path(err_nop.slave_path);
    command("EZSPSTART 115200_XON", out, sizeof out);
    CHECK(strstr(out, "EZSPSTART state=running ") != NULL &&
          strstr(out, "pan=0x4444") != NULL, "keepalive-error worker starts joined");
    wait_status_contains("state=radio_unresponsive", 400, out, sizeof out);
    check_diag(strstr(out, "state=radio_unresponsive ") != NULL &&
               strstr(out, "joined=unknown role=none pan=- epan=- channel=0 node=-") != NULL &&
               atomic_load(&err_nop.saw_nop) == 1 &&
               atomic_load(&err_nop.saw_data_after_error) == 0,
               "ASH ERROR during keepalive NOP exits worker on first error with cleared network fields", out);
    CHECK(verify_uart_free(err_nop.slave_path),
          "ASH ERROR during keepalive NOP releases UART before EZSPSTOP");
    command("EZSPSTOP", out, sizeof out);
    mock_ncp_stop(&err_nop);
}

static unsigned long long parse_join_seq(const char *reply) {
    const char *p = strstr(reply, "seq=");
    return p ? strtoull(p + 4, NULL, 10) : 0ULL;
}

static void test_superseded_join_request_ownership(void) {
    char out[512];
    mock_ncp_t ncp = {
        .protocol_version = 14u, .stack_version = 0x8020u,
        .initially_joined = 0,
        .emit_open_beacons = 1,
        .scan_delay_ms = 120,
        .second_scan_pan = 0x5678u,
    };
    CHECK(mock_ncp_start(&ncp) == 0, "superseded-join PTY starts");
    ezsp_test_set_uart_path(ncp.slave_path);
    command("EZSPSTART 115200_XON", out, sizeof out);
    CHECK(strstr(out, "EZSPSTART state=running ") != NULL, "superseded-join worker starts");

    // Start join #1 (slow scan -> joins 0x2345), wait until scan #1 is in flight, then queue #2 (-> 0x5678).
    command("EZSPJOIN", out, sizeof out);
    unsigned long long seq1 = parse_join_seq(out);
    CHECK(seq1 > 0ULL, "first EZSPJOIN returns monotonic seq");
    uint64_t wait_scan_dl = now_ms() + 1000u;
    while (atomic_load(&ncp.saw_start_scan) < 1 && now_ms() < wait_scan_dl) usleep(2000);
    CHECK(atomic_load(&ncp.saw_start_scan) == 1, "first scan is actively in flight before second EZSPJOIN");

    command("EZSPJOIN", out, sizeof out);
    unsigned long long seq2 = parse_join_seq(out);
    CHECK(seq2 == seq1 + 1ULL, "second EZSPJOIN increments monotonic seq");

    char want_final[64], stale_seq1[64];
    snprintf(want_final, sizeof want_final, "join=joined join_seq=%llu", seq2);
    snprintf(stale_seq1, sizeof stale_seq1, "join=joined join_seq=%llu", seq1);
    int leaked_stale = 0, saw_final = 0;
    uint64_t dl = now_ms() + 2500u;
    while (now_ms() < dl) {
        command("EZSPSTATUS", out, sizeof out);
        if (strstr(out, stale_seq1) != NULL ||
            (strstr(out, "join=joined ") != NULL && strstr(out, "pan=0x2345") != NULL)) {
            leaked_stale = 1;
            break;
        }
        if (strstr(out, want_final) != NULL && strstr(out, "pan=0x5678") != NULL) {
            saw_final = 1;
            break;
        }
        usleep(2000);
    }
    CHECK(!leaked_stale, "superseded join #1 result is never exposed once join #2 is queued");
    check_diag(saw_final, "queued join #2 leaves first network and reports its own join_seq and PAN", out);
    command("EZSPSTOP", out, sizeof out);
    mock_ncp_stop(&ncp);
}

static void seed_tty_mode(const char *slave_path, speed_t baud, int set_rtscts, int set_xon) {
    int fd = open(slave_path, O_RDWR | O_NOCTTY | O_NONBLOCK);
    CHECK(fd >= 0, "seed_tty_mode opens PTY slave");
    if (fd < 0) return;
    struct termios tio;
    CHECK(tcgetattr(fd, &tio) == 0, "seed_tty_mode reads termios");
    tio.c_cflag &= ~CRTSCTS;
    tio.c_iflag &= ~(IXON | IXOFF | IXANY);
    if (set_rtscts) tio.c_cflag |= CRTSCTS;
    if (set_xon) tio.c_iflag |= (IXON | IXOFF | IXANY);
    tio.c_cc[VSTART] = 0;
    tio.c_cc[VSTOP] = 0;
    CHECK(cfsetispeed(&tio, baud) == 0 && cfsetospeed(&tio, baud) == 0, "seed_tty_mode sets baud");
    CHECK(tcsetattr(fd, TCSANOW, &tio) == 0, "seed_tty_mode applies opposite termios");
    close(fd);
}

static void test_ezsp_v14_handshake_and_termios_flow_control(void) {
    char out[512];

    // 1. Gen 1 (ns86p/ns120p): 115200 with hardware RTS/CTS (rtscts=true) on EmberZNet 8.0.2.0 (EZSP v14).
    mock_ncp_t gen1 = {
        .protocol_version = 14u,
        .stack_version = 0x8020u,
        .eui64 = { 0x10, 0x20, 0x30, 0x40, 0x50, 0x60, 0x70, 0x80 },
        .epan  = { 0x01, 0x02, 0x03, 0x04, 0x05, 0x06, 0x07, 0x08 },
        .initially_joined = 1,
        .pan_id = 0x1234u,
        .channel = 20u,
        .node_id = 0x0042u,
    };
    CHECK(mock_ncp_start(&gen1) == 0, "EZSP v14 RTS/CTS PTY starts");
    ezsp_test_set_uart_path(gen1.slave_path);
    seed_tty_mode(gen1.slave_path, B57600, 0, 1);

    command("EZSPPROBE 115200_RTS", out, sizeof out);
    check_diag(strstr(out, "EZSPPROBE state=ok mode=115200_RTS ezsp=14 stack=8020 ") != NULL &&
               strstr(out, "joined=1 role=router pan=0x1234 epan=0807060504030201 channel=20 node=0x0042\n") != NULL,
               "EZSPPROBE 115200_RTS negotiates EmberZNet 8.0.2.0 (EZSP v14) cleanly", out);
    CHECK(atomic_load(&gen1.saw_v4_version_req) == 1 && atomic_load(&gen1.saw_v14_version_req) == 1,
          "EZSPPROBE v14 handshake sends legacy version(4) then extended version(14)");
    CHECK(atomic_load(&gen1.captured_termios) == 1 &&
          atomic_load(&gen1.captured_ispeed) == (unsigned)B115200 &&
          atomic_load(&gen1.captured_ospeed) == (unsigned)B115200 &&
          (atomic_load(&gen1.captured_cflag) & (unsigned)CRTSCTS) != 0u &&
          (atomic_load(&gen1.captured_iflag) & (unsigned)(IXON | IXOFF | IXANY)) == 0u &&
          (atomic_load(&gen1.captured_cflag) & (unsigned)(CSIZE | PARENB | CSTOPB)) == (unsigned)CS8,
          "115200_RTS configures B115200 8N1 with CRTSCTS enabled and software flow control disabled");

    seed_tty_mode(gen1.slave_path, B57600, 0, 1);
    command("EZSPSTART 115200_RTS", out, sizeof out);
    check_diag(strstr(out, "EZSPSTART state=running mode=115200_RTS ezsp=14 stack=8020 ") != NULL,
               "EZSPSTART 115200_RTS starts EmberZNet 8.0.2.0 (EZSP v14) cleanly", out);
    command("EZSPSTATUS", out, sizeof out);
    check_diag(strstr(out, "EZSPSTATUS state=running mode=115200_RTS ezsp=14 stack=8020 ") != NULL,
               "EZSPSTATUS reports running EmberZNet 8.0.2.0 (EZSP v14) in 115200_RTS mode", out);
    {
        struct termios live;
        CHECK(tcgetattr(gen1.master_fd, &live) == 0 &&
              cfgetispeed(&live) == B115200 && cfgetospeed(&live) == B115200 &&
              (live.c_cflag & CRTSCTS) != 0 &&
              (live.c_iflag & (IXON | IXOFF | IXANY)) == 0 &&
              (live.c_cflag & (CSIZE | PARENB | CSTOPB)) == CS8,
              "live running 115200_RTS UART keeps B115200 8N1 with CRTSCTS and no XON/XOFF");
    }
    command("EZSPSTOP", out, sizeof out);
    CHECK(strcmp(out, "OK\n") == 0 && verify_uart_free(gen1.slave_path), "EZSPSTOP releases 115200_RTS UART");
    mock_ncp_stop(&gen1);

    // 2. Gen 2 (ns86p-gen2): 115200 with software flow control (rtscts=false) on EmberZNet 8.0.2.0 (EZSP v14).
    mock_ncp_t gen2 = {
        .protocol_version = 14u,
        .stack_version = 0x8020u,
        .eui64 = { 0xA1, 0xB2, 0xC3, 0xD4, 0xE5, 0xF6, 0x07, 0x18 },
        .epan  = { 0x11, 0x22, 0x33, 0x44, 0x55, 0x66, 0x77, 0x88 },
        .initially_joined = 1,
        .pan_id = 0x5678u,
        .channel = 15u,
        .node_id = 0x0099u,
    };
    CHECK(mock_ncp_start(&gen2) == 0, "EZSP v14 XON/XOFF PTY starts");
    ezsp_test_set_uart_path(gen2.slave_path);
    seed_tty_mode(gen2.slave_path, B57600, 1, 0);

    command("EZSPPROBE 115200_XON", out, sizeof out);
    check_diag(strstr(out, "EZSPPROBE state=ok mode=115200_XON ezsp=14 stack=8020 ") != NULL &&
               strstr(out, "joined=1 role=router pan=0x5678 epan=8877665544332211 channel=15 node=0x0099\n") != NULL,
               "EZSPPROBE 115200_XON negotiates EmberZNet 8.0.2.0 (EZSP v14) cleanly", out);
    CHECK(atomic_load(&gen2.saw_v4_version_req) == 1 && atomic_load(&gen2.saw_v14_version_req) == 1,
          "EZSPPROBE 115200_XON v14 handshake sends legacy version(4) then extended version(14)");
    CHECK(atomic_load(&gen2.captured_termios) == 1 &&
          atomic_load(&gen2.captured_ispeed) == (unsigned)B115200 &&
          atomic_load(&gen2.captured_ospeed) == (unsigned)B115200 &&
          (atomic_load(&gen2.captured_cflag) & (unsigned)CRTSCTS) == 0u &&
          (atomic_load(&gen2.captured_iflag) & (unsigned)(IXON | IXOFF)) == (unsigned)(IXON | IXOFF) &&
          (atomic_load(&gen2.captured_iflag) & (unsigned)IXANY) == 0u &&
          atomic_load(&gen2.captured_vstart) == 0x11u &&
          atomic_load(&gen2.captured_vstop) == 0x13u &&
          (atomic_load(&gen2.captured_cflag) & (unsigned)(CSIZE | PARENB | CSTOPB)) == (unsigned)CS8,
          "115200_XON configures B115200 8N1 with CRTSCTS disabled and IXON/IXOFF (0x11/0x13) enabled");

    seed_tty_mode(gen2.slave_path, B57600, 1, 0);
    command("EZSPSTART 115200_XON", out, sizeof out);
    check_diag(strstr(out, "EZSPSTART state=running mode=115200_XON ezsp=14 stack=8020 ") != NULL,
               "EZSPSTART 115200_XON starts EmberZNet 8.0.2.0 (EZSP v14) cleanly", out);
    command("EZSPSTATUS", out, sizeof out);
    check_diag(strstr(out, "EZSPSTATUS state=running mode=115200_XON ezsp=14 stack=8020 ") != NULL,
               "EZSPSTATUS reports running EmberZNet 8.0.2.0 (EZSP v14) in 115200_XON mode", out);
    {
        struct termios live;
        CHECK(tcgetattr(gen2.master_fd, &live) == 0 &&
              cfgetispeed(&live) == B115200 && cfgetospeed(&live) == B115200 &&
              (live.c_cflag & CRTSCTS) == 0 &&
              (live.c_iflag & (IXON | IXOFF)) == (IXON | IXOFF) &&
              (live.c_iflag & IXANY) == 0 &&
              live.c_cc[VSTART] == 0x11u && live.c_cc[VSTOP] == 0x13u &&
              (live.c_cflag & (CSIZE | PARENB | CSTOPB)) == CS8,
              "live running 115200_XON UART keeps B115200 8N1 with CRTSCTS off and XON/XOFF on");
    }
    command("EZSPSTOP", out, sizeof out);
    CHECK(strcmp(out, "OK\n") == 0 && verify_uart_free(gen2.slave_path), "EZSPSTOP releases 115200_XON UART");
    mock_ncp_stop(&gen2);
}

int main(void) {
    snprintf(clean_proc_root, sizeof clean_proc_root, "%s/proc-clean", HAPANELD_TEST_TMP);
    mkdir(clean_proc_root, 0700);
    ezsp_test_set_proc_root(clean_proc_root);
    ezsp_test_set_timeouts(40u, 150u, 900u, 50u);
    test_admission_and_file_guards();
    test_ezsp_v14_handshake_and_termios_flow_control();
    test_ezsp_v14_fragmented_probe_start_callbacks_stop();
    test_ezsp_v8_router_join_scan_errors_and_unsupported_release();
    test_post_negotiation_drops_noise_stop_and_hangup();
    test_async_wait_ash_error_releases_uart();
    test_superseded_join_request_ownership();
    ezsp_shutdown();
    if (failures) return 1;
    puts("EZSP BOUNDARY OK");
    return 0;
}
