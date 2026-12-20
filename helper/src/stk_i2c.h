#ifndef HAPANELD_STK_I2C_H
#define HAPANELD_STK_I2C_H

#include "cmd.h"
#include <stddef.h>
#include <stdint.h>

// Bounded read-only I2C acquisition for Sensortek STK3a5x (0x46) and STK3x3x (0x47) proximity
// sensors on /dev/i2c-2. The kernel proximity driver (kept active via SensorManager) owns chip
// initialisation, IR LED drive current, and polling; this helper NEVER writes config registers or
// unbinds any kernel driver. Before caching a probed address it issues a read-only 1-byte I2C_RDWR
// product-ID check on register 0x3E (PDT_ID). Sample reads issue only a single atomic combined
// I2C_RDWR transaction:
//   msg[0]: write 1 byte (start register 0x10)
//   msg[1]: read 3 bytes ([flag, ps_msb, ps_lsb])
// Bit 6 (0x40 = FLG_PSDR) of flag must be set for a ready sample; count is big-endian uint16.

#define STK_I2C_BUS_PATH       "/dev/i2c-2"
#define STK_I2C_ADDR_STK3A5X   0x46u
#define STK_I2C_ADDR_STK3X3X   0x47u
#define STK_I2C_REG_FLAG       0x10u
#define STK_I2C_REG_PDT_ID     0x3Eu
#define STK_I2C_FLAG_PSDR      0x40u
#define STK_I2C_READ_LEN       3u
#define STK_I2C_PDT_ID_LEN     1u

enum stk_i2c_decode_result {
    STK_I2C_NOT_READY = 0,
    STK_I2C_READY     = 1,
};

// STKI2C — no arguments. Replies:
//   "ADDR=0x46 READY=1 RAW=<uint16>\n"  (or 0x47) when PSDR bit 0x40 is set
//   "ADDR=0x46 READY=0\n"               (or 0x47) when transaction succeeded but PSDR is clear
//   "ERR\n"                             when args are given, bus/sensor is absent, or I/O fails
void cmd_stki2c(conn_ctx *ctx, const char *args);

#ifdef HAPANELD_TEST
int stk_i2c_test_decode(const uint8_t frame[STK_I2C_READ_LEN], uint16_t *out_raw);
int stk_i2c_test_format(uint16_t addr, int ready, uint16_t raw, char *out, size_t outsz);
int stk_i2c_test_addr_allowed(uint16_t addr);
int stk_i2c_test_pdt_id_allowed(uint8_t pdt_id);
int stk_i2c_test_probe_order(int has_sysfs_46, int has_sysfs_47, uint16_t out_addrs[2]);
int stk_i2c_test_build_rdwr(uint16_t addr, uint8_t *reg_buf, uint8_t rx_buf[STK_I2C_READ_LEN],
                            unsigned int *out_nmsgs,
                            uint16_t *out_m0_addr, uint16_t *out_m0_flags, uint16_t *out_m0_len, uint8_t *out_m0_byte,
                            uint16_t *out_m1_addr, uint16_t *out_m1_flags, uint16_t *out_m1_len);
int stk_i2c_test_build_pdt_rdwr(uint16_t addr, uint8_t *reg_buf, uint8_t *rx_byte,
                                unsigned int *out_nmsgs,
                                uint16_t *out_m0_addr, uint16_t *out_m0_flags, uint16_t *out_m0_len, uint8_t *out_m0_byte,
                                uint16_t *out_m1_addr, uint16_t *out_m1_flags, uint16_t *out_m1_len);
void stk_i2c_test_set_ops(int (*open_fn)(const char *path, int flags),
                          int (*ioctl_fn)(int fd, unsigned long req, void *arg),
                          int (*close_fn)(int fd));
void stk_i2c_test_reset(void);
int stk_i2c_test_open_count(void);
int stk_i2c_test_rdwr_succeeded(int ioctl_rc, unsigned int nmsgs);
#endif

#endif
