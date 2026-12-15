#include <linux/i2c.h>
#include <stdio.h>
#include <string.h>
#include <sys/socket.h>
#include <unistd.h>

#include "cmd.h"
#include "dispatch.h"
#include "stk_i2c.h"

static int failures = 0;

#define CHECK(cond, ...) do { \
    if (!(cond)) { \
        fprintf(stderr, "FAIL: " __VA_ARGS__); \
        failures++; \
    } \
} while (0)

static void dispatch_reply(const char *cmd, char *out, size_t outsz) {
    int sp[2];
    if (socketpair(AF_UNIX, SOCK_STREAM, 0, sp) != 0) {
        out[0] = '\0';
        return;
    }
    conn_ctx ctx = { .fd = sp[0], .subscribed = 0, .caller = HELPER_CALLER_ROOT };
    char buf[256];
    snprintf(buf, sizeof buf, "%s", cmd);
    dispatch(&ctx, buf);
    shutdown(sp[0], SHUT_WR);
    ssize_t n = read(sp[1], out, outsz - 1);
    out[n > 0 ? n : 0] = '\0';
    close(sp[0]);
    close(sp[1]);
}

int main(void) {
    // Only STK3a5x (0x46) and STK3x3x (0x47) are permitted; every other slave address is refused.
    CHECK(stk_i2c_test_addr_allowed(0x46), "stki2c allows 0x46 (STK3a5x)\n");
    CHECK(stk_i2c_test_addr_allowed(0x47), "stki2c allows 0x47 (STK3x3x)\n");
    CHECK(!stk_i2c_test_addr_allowed(0x00), "stki2c rejects 0x00\n");
    CHECK(!stk_i2c_test_addr_allowed(0x39), "stki2c rejects unrelated 0x39\n");
    CHECK(!stk_i2c_test_addr_allowed(0x45), "stki2c rejects 0x45\n");
    CHECK(!stk_i2c_test_addr_allowed(0x48), "stki2c rejects 0x48\n");

    // Atomic combined I2C_RDWR transaction: 2 msgs, msg[0] writes 1 byte reg 0x10 (never reg 0x00),
    // msg[1] reads 3 bytes [flag, msb, lsb] with I2C_M_RD.
    uint8_t reg_buf = 0;
    uint8_t rx_buf[STK_I2C_READ_LEN] = { 0xaa, 0xbb, 0xcc };
    unsigned int nmsgs = 0;
    uint16_t m0_addr = 0, m0_flags = 0, m0_len = 0;
    uint8_t m0_byte = 0;
    uint16_t m1_addr = 0, m1_flags = 0, m1_len = 0;
    CHECK(stk_i2c_test_build_rdwr(0x46, &reg_buf, rx_buf, &nmsgs,
                                  &m0_addr, &m0_flags, &m0_len, &m0_byte,
                                  &m1_addr, &m1_flags, &m1_len),
          "stki2c builds atomic I2C_RDWR for 0x46\n");
    CHECK(nmsgs == 2, "stki2c uses exactly 2 i2c_msg entries\n");
    CHECK(m0_addr == 0x46 && m0_flags == 0 && m0_len == 1 && m0_byte == 0x10,
          "stki2c msg[0] writes 1-byte start register 0x10 only\n");
    CHECK(m1_addr == 0x46 && m1_flags == I2C_M_RD && m1_len == 3,
          "stki2c msg[1] reads 3 bytes with I2C_M_RD\n");
    CHECK(!stk_i2c_test_build_rdwr(0x39, &reg_buf, rx_buf, &nmsgs,
                                   &m0_addr, &m0_flags, &m0_len, &m0_byte,
                                   &m1_addr, &m1_flags, &m1_len),
          "stki2c refuses to build I2C_RDWR for disallowed slave address\n");

    // I2C_RDWR returns the count of executed messages; require both messages (partial transfer fails closed).
    CHECK(stk_i2c_test_rdwr_succeeded(2, 2), "stki2c accepts complete 2-message I2C_RDWR transfer\n");
    CHECK(!stk_i2c_test_rdwr_succeeded(1, 2), "stki2c rejects partial 1-of-2 I2C_RDWR transfer\n");
    CHECK(!stk_i2c_test_rdwr_succeeded(0, 2), "stki2c rejects 0-of-2 I2C_RDWR transfer\n");
    CHECK(!stk_i2c_test_rdwr_succeeded(-1, 2), "stki2c rejects negative I2C_RDWR error\n");

    // Wire decoding: ready bit 0x40 clear -> NOT_READY; set -> big-endian uint16 (msb << 8 | lsb).
    uint16_t raw = 0xbeef;
    const uint8_t not_ready[3] = { 0x3f, 0x12, 0x34 };
    CHECK(stk_i2c_test_decode(not_ready, &raw) == STK_I2C_NOT_READY,
          "stki2c treats clear FLG_PSDR (0x40) as NOT_READY\n");
    CHECK(raw == 0xbeef, "stki2c leaves output untouched when NOT_READY\n");

    const uint8_t ready_be[3] = { 0x40, 0x01, 0x02 };
    CHECK(stk_i2c_test_decode(ready_be, &raw) == STK_I2C_READY && raw == 258u,
          "stki2c decodes big-endian uint16 (0x0102 == 258, got %u)\n", (unsigned)raw);

    const uint8_t ready_max[3] = { 0xff, 0xff, 0xfe };
    CHECK(stk_i2c_test_decode(ready_max, &raw) == STK_I2C_READY && raw == 65534u,
          "stki2c decodes upper 16-bit range (got %u)\n", (unsigned)raw);

    const uint8_t ready_zero[3] = { 0x40, 0x00, 0x00 };
    CHECK(stk_i2c_test_decode(ready_zero, &raw) == STK_I2C_READY && raw == 0u,
          "stki2c decodes zero count (got %u)\n", (unsigned)raw);

    // Probe ordering follows sysfs hint when unique, else 0x46 then 0x47.
    uint16_t order[2] = { 0, 0 };
    CHECK(stk_i2c_test_probe_order(1, 0, order) == 2 && order[0] == 0x46 && order[1] == 0x47,
          "stki2c probes 0x46 first when 2-0046 exists\n");
    CHECK(stk_i2c_test_probe_order(0, 1, order) == 2 && order[0] == 0x47 && order[1] == 0x46,
          "stki2c probes 0x47 first when only 2-0047 exists\n");
    CHECK(stk_i2c_test_probe_order(0, 0, order) == 2 && order[0] == 0x46 && order[1] == 0x47,
          "stki2c defaults to 0x46 then 0x47 when neither sysfs node exists\n");

    // Reply wire format and truncation guard.
    char out[64];
    CHECK(stk_i2c_test_format(0x46, 1, 258, out, sizeof out) &&
          strcmp(out, "ADDR=0x46 READY=1 RAW=258\n") == 0,
          "stki2c ready wire format (got %s)\n", out);
    CHECK(stk_i2c_test_format(0x47, 0, 0, out, sizeof out) &&
          strcmp(out, "ADDR=0x47 READY=0\n") == 0,
          "stki2c not-ready wire format (got %s)\n", out);
    CHECK(!stk_i2c_test_format(0x39, 1, 10, out, sizeof out),
          "stki2c refuses to format disallowed address\n");
    CHECK(!stk_i2c_test_format(0x46, 1, 258, out, 10),
          "stki2c refuses truncated reply\n");

    // Dispatch boundary: rejects arguments without touching /dev/i2c-2, and refuses cleanly when absent.
    stk_i2c_test_reset();
    char reply[128];
    dispatch_reply("STKI2C 0x46", reply, sizeof reply);
    CHECK(strcmp(reply, "ERR\n") == 0 && stk_i2c_test_open_count() == 0,
          "stki2c rejects arguments without opening /dev/i2c-2 (got %s, opens=%d)\n",
          reply, stk_i2c_test_open_count());
    dispatch_reply("STKI2C", reply, sizeof reply);
    CHECK(strcmp(reply, "ERR\n") == 0 && stk_i2c_test_open_count() == 1,
          "stki2c refuses cleanly where /dev/i2c-2 is absent (got %s, opens=%d)\n",
          reply, stk_i2c_test_open_count());

    if (failures) {
        fprintf(stderr, "STK_I2C_BOUNDARY FAILED: %d assertion(s)\n", failures);
        return 1;
    }
    printf("STK_I2C_BOUNDARY OK\n");
    return 0;
}
