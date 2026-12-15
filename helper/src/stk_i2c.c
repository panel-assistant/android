#include "stk_i2c.h"
#include "util.h"

#include <fcntl.h>
#include <linux/i2c-dev.h>
#include <linux/i2c.h>
#include <pthread.h>
#include <stdio.h>
#include <string.h>
#include <sys/ioctl.h>
#include <sys/stat.h>
#include <unistd.h>

#define STK_SYSFS_46 "/sys/bus/i2c/devices/2-0046"
#define STK_SYSFS_47 "/sys/bus/i2c/devices/2-0047"

static pthread_mutex_t stk_lock = PTHREAD_MUTEX_INITIALIZER;
static int stk_fd = -1;
static uint16_t stk_cached_addr = 0;
#ifdef HAPANELD_TEST
static int stk_open_attempts = 0;
#endif

static void stk_close_locked(void) {
    if (stk_fd >= 0) close(stk_fd);
    stk_fd = -1;
    stk_cached_addr = 0;
}

static int stk_addr_allowed(uint16_t addr) {
    return addr == STK_I2C_ADDR_STK3A5X || addr == STK_I2C_ADDR_STK3X3X;
}

static int stk_decode_frame(const uint8_t frame[STK_I2C_READ_LEN], uint16_t *out_raw) {
    if ((frame[0] & STK_I2C_FLAG_PSDR) == 0) {
        return STK_I2C_NOT_READY;
    }
    *out_raw = (uint16_t)(((uint16_t)frame[1] << 8) | (uint16_t)frame[2]);
    return STK_I2C_READY;
}

static int stk_format_reply(uint16_t addr, int ready, uint16_t raw, char *out, size_t outsz) {
    if (!stk_addr_allowed(addr)) return 0;
    int written = ready
        ? snprintf(out, outsz, "ADDR=0x%02x READY=1 RAW=%u\n", (unsigned)addr, (unsigned)raw)
        : snprintf(out, outsz, "ADDR=0x%02x READY=0\n", (unsigned)addr);
    return written > 0 && (size_t)written < outsz;
}

static int stk_probe_order(int has_sysfs_46, int has_sysfs_47, uint16_t out_addrs[2]) {
    if (has_sysfs_46 && !has_sysfs_47) {
        out_addrs[0] = STK_I2C_ADDR_STK3A5X;
        out_addrs[1] = STK_I2C_ADDR_STK3X3X;
        return 2;
    }
    if (has_sysfs_47 && !has_sysfs_46) {
        out_addrs[0] = STK_I2C_ADDR_STK3X3X;
        out_addrs[1] = STK_I2C_ADDR_STK3A5X;
        return 2;
    }
    // Both present or neither present: probe STK3a5x (0x46) first, then STK3x3x (0x47).
    out_addrs[0] = STK_I2C_ADDR_STK3A5X;
    out_addrs[1] = STK_I2C_ADDR_STK3X3X;
    return 2;
}

static int stk_build_rdwr(uint16_t addr, uint8_t *reg_buf, uint8_t rx_buf[STK_I2C_READ_LEN],
                          struct i2c_msg msgs[2], struct i2c_rdwr_ioctl_data *rdwr) {
    if (!stk_addr_allowed(addr)) return 0;
    *reg_buf = STK_I2C_REG_FLAG;
    memset(rx_buf, 0, STK_I2C_READ_LEN);
    msgs[0].addr  = addr;
    msgs[0].flags = 0;
    msgs[0].len   = 1;
    msgs[0].buf   = reg_buf;
    msgs[1].addr  = addr;
    msgs[1].flags = I2C_M_RD;
    msgs[1].len   = STK_I2C_READ_LEN;
    msgs[1].buf   = rx_buf;
    rdwr->msgs    = msgs;
    rdwr->nmsgs   = 2;
    return 1;
}

static int stk_sysfs_exists(const char *path) {
    struct stat st;
    return stat(path, &st) == 0 && S_ISDIR(st.st_mode);
}

static int stk_rdwr_succeeded(int ioctl_rc, unsigned int nmsgs) {
    return ioctl_rc == (int)nmsgs;
}

static int stk_read_atomic_locked(int fd, uint16_t addr, uint8_t rx[STK_I2C_READ_LEN]) {
    if (!stk_addr_allowed(addr)) return 0;
    // Use I2C_SLAVE_FORCE so the kernel adapter mutex serialises access against the active kernel
    // proximity poller without unbinding the driver or writing any configuration register.
    if (ioctl(fd, I2C_SLAVE_FORCE, (unsigned long)addr) < 0) return 0;
    uint8_t reg = STK_I2C_REG_FLAG;
    struct i2c_msg msgs[2];
    struct i2c_rdwr_ioctl_data rdwr;
    if (!stk_build_rdwr(addr, &reg, rx, msgs, &rdwr)) return 0;
    return stk_rdwr_succeeded(ioctl(fd, I2C_RDWR, &rdwr), rdwr.nmsgs);
}

static int stk_read_sample_locked(uint16_t *out_addr, int *out_ready, uint16_t *out_raw) {
    if (stk_fd < 0) {
#ifdef HAPANELD_TEST
        stk_open_attempts++;
#endif
        stk_fd = open(STK_I2C_BUS_PATH, O_RDWR | O_CLOEXEC);
        if (stk_fd < 0) return 0;
    }

    uint8_t rx[STK_I2C_READ_LEN];
    if (stk_addr_allowed(stk_cached_addr)) {
        if (stk_read_atomic_locked(stk_fd, stk_cached_addr, rx)) {
            *out_addr = stk_cached_addr;
            *out_ready = stk_decode_frame(rx, out_raw);
            return 1;
        }
        // Descriptor or cached address failed: close and fall through to a clean probe on next call.
        stk_close_locked();
        return 0;
    }

    uint16_t order[2];
    int count = stk_probe_order(stk_sysfs_exists(STK_SYSFS_46), stk_sysfs_exists(STK_SYSFS_47), order);
    for (int i = 0; i < count; i++) {
        if (stk_read_atomic_locked(stk_fd, order[i], rx)) {
            stk_cached_addr = order[i];
            *out_addr = order[i];
            *out_ready = stk_decode_frame(rx, out_raw);
            return 1;
        }
    }

    stk_close_locked();
    return 0;
}

void cmd_stki2c(conn_ctx *ctx, const char *args) {
    if (args && *args != '\0') {
        reply(ctx->fd, "ERR\n");
        return;
    }

    uint16_t addr = 0;
    int ready = 0;
    uint16_t raw = 0;
    int ok = 0;

    pthread_mutex_lock(&stk_lock);
    ok = stk_read_sample_locked(&addr, &ready, &raw);
    pthread_mutex_unlock(&stk_lock);

    char out[64];
    if (ok && stk_format_reply(addr, ready, raw, out, sizeof out)) {
        reply(ctx->fd, out);
        return;
    }
    reply(ctx->fd, "ERR\n");
}

#ifdef HAPANELD_TEST
int stk_i2c_test_decode(const uint8_t frame[STK_I2C_READ_LEN], uint16_t *out_raw) {
    return stk_decode_frame(frame, out_raw);
}

int stk_i2c_test_format(uint16_t addr, int ready, uint16_t raw, char *out, size_t outsz) {
    return stk_format_reply(addr, ready, raw, out, outsz);
}

int stk_i2c_test_addr_allowed(uint16_t addr) {
    return stk_addr_allowed(addr);
}

int stk_i2c_test_probe_order(int has_sysfs_46, int has_sysfs_47, uint16_t out_addrs[2]) {
    return stk_probe_order(has_sysfs_46, has_sysfs_47, out_addrs);
}

int stk_i2c_test_build_rdwr(uint16_t addr, uint8_t *reg_buf, uint8_t rx_buf[STK_I2C_READ_LEN],
                            unsigned int *out_nmsgs,
                            uint16_t *out_m0_addr, uint16_t *out_m0_flags, uint16_t *out_m0_len, uint8_t *out_m0_byte,
                            uint16_t *out_m1_addr, uint16_t *out_m1_flags, uint16_t *out_m1_len) {
    struct i2c_msg msgs[2];
    struct i2c_rdwr_ioctl_data rdwr;
    if (!stk_build_rdwr(addr, reg_buf, rx_buf, msgs, &rdwr)) return 0;
    *out_nmsgs    = rdwr.nmsgs;
    *out_m0_addr  = msgs[0].addr;
    *out_m0_flags = msgs[0].flags;
    *out_m0_len   = msgs[0].len;
    *out_m0_byte  = msgs[0].buf[0];
    *out_m1_addr  = msgs[1].addr;
    *out_m1_flags = msgs[1].flags;
    *out_m1_len   = msgs[1].len;
    return 1;
}

void stk_i2c_test_reset(void) {
    pthread_mutex_lock(&stk_lock);
    stk_close_locked();
    stk_open_attempts = 0;
    pthread_mutex_unlock(&stk_lock);
}

int stk_i2c_test_open_count(void) {
    pthread_mutex_lock(&stk_lock);
    int n = stk_open_attempts;
    pthread_mutex_unlock(&stk_lock);
    return n;
}

int stk_i2c_test_rdwr_succeeded(int ioctl_rc, unsigned int nmsgs) {
    return stk_rdwr_succeeded(ioctl_rc, nmsgs);
}
#endif
