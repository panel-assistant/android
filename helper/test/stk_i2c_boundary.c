#include <errno.h>
#include <linux/i2c-dev.h>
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

typedef struct {
    int open_ok;
    int present[2];       // index 0 = 0x46, index 1 = 0x47
    uint8_t pdt_id[2];
    int pdt_rc[2];
    uint8_t sample[2][STK_I2C_READ_LEN];
    int sample_rc[2];
    int pdt_reads[2];
    int sample_reads[2];
    int invalid_ops;
    int open_fds;
} fake_i2c_bus_t;

static fake_i2c_bus_t fake_bus;

static void fake_bus_reset(void) {
    memset(&fake_bus, 0, sizeof fake_bus);
    fake_bus.open_ok = 1;
    fake_bus.pdt_rc[0] = 2;
    fake_bus.pdt_rc[1] = 2;
    fake_bus.sample_rc[0] = 2;
    fake_bus.sample_rc[1] = 2;
}

static int fake_i2c_open(const char *path, int flags) {
    (void)flags;
    if (!path || strcmp(path, STK_I2C_BUS_PATH) != 0) {
        fake_bus.invalid_ops++;
        errno = EACCES;
        return -1;
    }
    if (!fake_bus.open_ok) {
        errno = ENOENT;
        return -1;
    }
    fake_bus.open_fds++;
    return 4242;
}

static int fake_i2c_close(int fd) {
    if (fd == 4242 && fake_bus.open_fds > 0) fake_bus.open_fds--;
    return 0;
}

static int fake_i2c_ioctl(int fd, unsigned long req, void *arg) {
    if (fd != 4242 || fake_bus.open_fds <= 0) {
        fake_bus.invalid_ops++;
        errno = EBADF;
        return -1;
    }
    if (req == I2C_SLAVE_FORCE) {
        uintptr_t addr = (uintptr_t)arg;
        if (addr != STK_I2C_ADDR_STK3A5X && addr != STK_I2C_ADDR_STK3X3X) {
            fake_bus.invalid_ops++;
            errno = EINVAL;
            return -1;
        }
        return 0;
    }
    if (req != I2C_RDWR || !arg) {
        fake_bus.invalid_ops++;
        errno = ENOTTY;
        return -1;
    }
    struct i2c_rdwr_ioctl_data *rdwr = (struct i2c_rdwr_ioctl_data *)arg;
    if (rdwr->nmsgs != 2u || !rdwr->msgs) {
        fake_bus.invalid_ops++;
        errno = EINVAL;
        return -1;
    }
    const struct i2c_msg *m0 = &rdwr->msgs[0];
    const struct i2c_msg *m1 = &rdwr->msgs[1];
    int slot = -1;
    if (m0->addr == STK_I2C_ADDR_STK3A5X) slot = 0;
    else if (m0->addr == STK_I2C_ADDR_STK3X3X) slot = 1;
    if (slot < 0 || m0->flags != 0 || m0->len != 1 || !m0->buf ||
        m1->addr != m0->addr || m1->flags != I2C_M_RD || !m1->buf) {
        fake_bus.invalid_ops++;
        errno = EINVAL;
        return -1;
    }
    if (!fake_bus.present[slot]) {
        errno = ENXIO;
        return -1;
    }
    if (m0->buf[0] == STK_I2C_REG_PDT_ID && m1->len == STK_I2C_PDT_ID_LEN) {
        fake_bus.pdt_reads[slot]++;
        m1->buf[0] = fake_bus.pdt_id[slot];
        if (fake_bus.pdt_rc[slot] < 0) errno = EIO;
        return fake_bus.pdt_rc[slot];
    }
    if (m0->buf[0] == STK_I2C_REG_FLAG && m1->len == STK_I2C_READ_LEN) {
        fake_bus.sample_reads[slot]++;
        memcpy(m1->buf, fake_bus.sample[slot], STK_I2C_READ_LEN);
        if (fake_bus.sample_rc[slot] < 0) errno = EIO;
        return fake_bus.sample_rc[slot];
    }
    fake_bus.invalid_ops++;
    errno = EINVAL;
    return -1;
}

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

    // Product-ID allowlist (reg 0x3E PDT_ID): Sensortek STK3x3x/STK3a5x 0x51..0x5F accepted;
    // 0x00, 0x50, 0xFF, and unrelated chip IDs rejected.
    CHECK(stk_i2c_test_pdt_id_allowed(0x51), "stki2c allows STK3335 PDT_ID 0x51\n");
    CHECK(stk_i2c_test_pdt_id_allowed(0x52), "stki2c allows STK3332 PDT_ID 0x52\n");
    CHECK(stk_i2c_test_pdt_id_allowed(0x53), "stki2c allows STK3331/3335-X PDT_ID 0x53\n");
    CHECK(stk_i2c_test_pdt_id_allowed(0x58), "stki2c allows STK3338 PDT_ID 0x58\n");
    CHECK(stk_i2c_test_pdt_id_allowed(0x59), "stki2c allows STK3338 rev PDT_ID 0x59\n");
    CHECK(stk_i2c_test_pdt_id_allowed(0x5f), "stki2c allows STK3337 PDT_ID 0x5F\n");
    CHECK(!stk_i2c_test_pdt_id_allowed(0x00), "stki2c rejects PDT_ID 0x00\n");
    CHECK(!stk_i2c_test_pdt_id_allowed(0x4f), "stki2c rejects PDT_ID 0x4F\n");
    CHECK(!stk_i2c_test_pdt_id_allowed(0x50), "stki2c rejects PDT_ID 0x50\n");
    CHECK(!stk_i2c_test_pdt_id_allowed(0x60), "stki2c rejects PDT_ID 0x60\n");
    CHECK(!stk_i2c_test_pdt_id_allowed(0x42), "stki2c rejects unrelated PDT_ID 0x42\n");
    CHECK(!stk_i2c_test_pdt_id_allowed(0xff), "stki2c rejects PDT_ID 0xFF\n");

    // Atomic read-only product-ID transaction: msg[0] writes 1 byte reg 0x3E, msg[1] reads 1 byte.
    uint8_t pdt_rx = 0xaa;
    CHECK(stk_i2c_test_build_pdt_rdwr(0x47, &reg_buf, &pdt_rx, &nmsgs,
                                      &m0_addr, &m0_flags, &m0_len, &m0_byte,
                                      &m1_addr, &m1_flags, &m1_len),
          "stki2c builds atomic PDT_ID I2C_RDWR for 0x47\n");
    CHECK(nmsgs == 2 && m0_addr == 0x47 && m0_flags == 0 && m0_len == 1 && m0_byte == 0x3e &&
          m1_addr == 0x47 && m1_flags == I2C_M_RD && m1_len == 1,
          "stki2c PDT_ID transaction reads 1 byte from reg 0x3E only\n");
    CHECK(!stk_i2c_test_build_pdt_rdwr(0x39, &reg_buf, &pdt_rx, &nmsgs,
                                       &m0_addr, &m0_flags, &m0_len, &m0_byte,
                                       &m1_addr, &m1_flags, &m1_len),
          "stki2c refuses to build PDT_ID I2C_RDWR for disallowed slave address\n");

    // Boundary test 1: non-STK device acknowledging at 0x46 (0x00, 0x42, 0xFF) must be rejected
    // without reading sample registers 0x10..0x12 and without caching 0x46.
    const uint8_t non_stk_ids[] = { 0x00, 0x42, 0xff };
    for (size_t i = 0; i < sizeof non_stk_ids / sizeof non_stk_ids[0]; i++) {
        stk_i2c_test_reset();
        fake_bus_reset();
        fake_bus.present[0] = 1;
        fake_bus.pdt_id[0] = non_stk_ids[i];
        fake_bus.sample[0][0] = 0x40;
        fake_bus.sample[0][1] = 0x01;
        fake_bus.sample[0][2] = 0x02;
        stk_i2c_test_set_ops(fake_i2c_open, fake_i2c_ioctl, fake_i2c_close);
        dispatch_reply("STKI2C", reply, sizeof reply);
        CHECK(strcmp(reply, "ERR\n") == 0,
              "stki2c rejects non-STK device at 0x46 (pdt_id=0x%02x, got %s)\n",
              (unsigned)non_stk_ids[i], reply);
        CHECK(fake_bus.pdt_reads[0] == 1 && fake_bus.sample_reads[0] == 0 &&
              fake_bus.open_fds == 0 && fake_bus.invalid_ops == 0,
              "stki2c refuses non-STK device without reading 0x10..0x12 or leaking fd (pdt=%d sample=%d fds=%d inv=%d)\n",
              fake_bus.pdt_reads[0], fake_bus.sample_reads[0], fake_bus.open_fds, fake_bus.invalid_ops);
        // Repeat call must still re-probe and refuse (never cached).
        dispatch_reply("STKI2C", reply, sizeof reply);
        CHECK(strcmp(reply, "ERR\n") == 0 && fake_bus.pdt_reads[0] == 2 && fake_bus.sample_reads[0] == 0,
              "stki2c never caches a rejected non-STK device across calls (got %s, pdt=%d sample=%d)\n",
              reply, fake_bus.pdt_reads[0], fake_bus.sample_reads[0]);
    }

    // Boundary test 2: partial I2C_RDWR return (1 of 2 msgs) on 0x3E fails closed even if byte is 0x5F.
    stk_i2c_test_reset();
    fake_bus_reset();
    fake_bus.present[0] = 1;
    fake_bus.pdt_id[0] = 0x5f;
    fake_bus.pdt_rc[0] = 1;
    stk_i2c_test_set_ops(fake_i2c_open, fake_i2c_ioctl, fake_i2c_close);
    dispatch_reply("STKI2C", reply, sizeof reply);
    CHECK(strcmp(reply, "ERR\n") == 0 && fake_bus.sample_reads[0] == 0 && fake_bus.open_fds == 0,
          "stki2c rejects partial I2C_RDWR on PDT_ID check without sampling or caching\n");

    // Boundary test 3: non-STK device at 0x46 plus real STK3337 (0x5F) at 0x47 skips 0x46,
    // verifies 0x47, samples 0x47, and caches 0x47 so subsequent polls skip 0x46 and reg 0x3E.
    stk_i2c_test_reset();
    fake_bus_reset();
    fake_bus.present[0] = 1;
    fake_bus.pdt_id[0] = 0x42; // non-STK at 0x46
    fake_bus.sample[0][0] = 0x40;
    fake_bus.sample[0][1] = 0x99;
    fake_bus.sample[0][2] = 0x99;
    fake_bus.present[1] = 1;
    fake_bus.pdt_id[1] = 0x5f; // STK3337 at 0x47
    fake_bus.sample[1][0] = 0x40;
    fake_bus.sample[1][1] = 0x01;
    fake_bus.sample[1][2] = 0x02;
    stk_i2c_test_set_ops(fake_i2c_open, fake_i2c_ioctl, fake_i2c_close);
    dispatch_reply("STKI2C", reply, sizeof reply);
    CHECK(strcmp(reply, "ADDR=0x47 READY=1 RAW=258\n") == 0,
          "stki2c skips non-STK 0x46 and reads verified STK3337 at 0x47 (got %s)\n", reply);
    CHECK(fake_bus.pdt_reads[0] == 1 && fake_bus.sample_reads[0] == 0 &&
          fake_bus.pdt_reads[1] == 1 && fake_bus.sample_reads[1] == 1 && fake_bus.invalid_ops == 0,
          "stki2c probes 0x3E on 0x46/0x47 and samples only verified 0x47\n");
    fake_bus.sample[1][1] = 0x02;
    fake_bus.sample[1][2] = 0x03;
    dispatch_reply("STKI2C", reply, sizeof reply);
    CHECK(strcmp(reply, "ADDR=0x47 READY=1 RAW=515\n") == 0 &&
          fake_bus.pdt_reads[0] == 1 && fake_bus.pdt_reads[1] == 1 && fake_bus.sample_reads[1] == 2,
          "stki2c caches verified 0x47 without re-probing 0x46 or reg 0x3E (got %s)\n", reply);
    stk_i2c_test_reset();

    if (failures) {
        fprintf(stderr, "STK_I2C_BOUNDARY FAILED: %d assertion(s)\n", failures);
        return 1;
    }
    printf("STK_I2C_BOUNDARY OK\n");
    return 0;
}
