// Dedicated sanitizer smoke and libFuzzer target for proximity, climate, and GPIO acquisition
// (src/stk_i2c.c, src/vi530x.c, src/sysfs_read.c, src/gpio.c, src/cht8305.c).
//
// Drives real production handlers against fuzz-supplied virtual I2C frames, VI530X measurements,
// GPIO/relay sysfs nodes, and evdev climate nodes entirely in-memory with zero hardware access.
#define _GNU_SOURCE
#include <dirent.h>
#include <errno.h>
#include <fcntl.h>
#include <limits.h>
#include <linux/i2c-dev.h>
#include <linux/i2c.h>
#include <linux/input.h>
#include <poll.h>
#include <pthread.h>
#include <stdarg.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/eventfd.h>
#include <sys/ioctl.h>
#include <sys/socket.h>
#include <sys/stat.h>
#include <time.h>
#include <unistd.h>

#include "util.h"
#include "identity.h"
#include "stk_i2c.h"
#include "vi530x.h"
#include "sysfs_read.h"
#include "gpio.h"
#include "cht8305.h"
#include "sysexec.h"
#include "sysexec_stub.h"

enum sf_mode {
    SF_MODE_NONE = 0,
    SF_MODE_STKI2C,
    SF_MODE_VI530X,
    SF_MODE_GPIOREAD,
    SF_MODE_RELAYREAD,
    SF_MODE_GPIOWATCH,
    SF_MODE_CHT8305,
};

#define SF_FD_STK        11000
#define SF_FD_VI53       11001
#define SF_FD_GPIO_VAL   11002
#define SF_FD_GPIO_EDGE  11003
#define SF_FD_EVENTFD    11004
#define SF_FD_SYSFS_DIR  11010
#define SF_FD_SYSFS_FILE 11011
#define SF_FD_EVDEV_BASE 11020
#define SF_MAX_EVDEV     12
#define SF_MAX_DIR_ENTS  32

static enum sf_mode cur_mode = SF_MODE_NONE;
static const char *cur_verb = "SENSORS";
static char last_reply[256];
static size_t reply_count;

static void sensor_violation(const char *rule) {
    fprintf(stderr, "FAIL: fuzz-oracle: %s (verb=%s)\n", rule, cur_verb);
    abort(); // libFuzzer saves the input only on crash
}

static void check_reply_line(const char *s) {
    size_t len = s ? strlen(s) : 0;
    size_t lines = 0;
    for (size_t i = 0; i < len; i++) {
        unsigned char c = (unsigned char)s[i];
        if (c == '\n') lines++;
        else if (c < 32 || c == 127) lines = 99;
    }
    if (!len || lines != 1 || s[len - 1] != '\n')
        sensor_violation("sensors-reply-line");
}

// --- Virtual device/sysfs state per fuzz iteration -----------------------------------------------
// STKI2C state
static int stk_has_46, stk_has_47;
static int stk_open_ok;
static uint8_t stk_call_idx;
static uint8_t stk_rx_frames[4][3];
static int stk_slave_rc[4];
static int stk_rdwr_rc[4];
static int stk_fd_open;

// VI530X state
static int vi53_open_ok;
static int vi53_fd_open;
static int vi53_step; // 0:POWER_ON -> 1:CHIP_INIT -> 2:PERIOD -> 3:START -> 4:MZ_DATA
static uint8_t vi53_fail_mask;
static uint8_t vi53_call_idx;
static struct vi530x_measurement vi53_meas[4];
static uint8_t vi53_mz_fail_mask;

// sysfs_read / gpio state
static int gpio_dir_open;
static int gpio_dir_errno;
static int gpio_lstat_errno;
static int gpio_faccess_rc;
static int gpio_faccess_errno;
static uint8_t sysfs_val_buf[80];
static size_t sysfs_val_len;
static uint8_t sysfs_dir_buf[80];
static size_t sysfs_dir_len;
static uint8_t sysfs_file_is_reg;
static const uint8_t *cur_sysfs_buf;
static size_t cur_sysfs_len, cur_sysfs_pos;

static int gwatch_val_open, gwatch_edge_open, gwatch_evfd_open;
static uint8_t gwatch_val_buf[16];
static size_t gwatch_val_len, gwatch_val_pos;
static uint8_t gwatch_edge_buf[24];
static size_t gwatch_edge_len, gwatch_edge_pos;
static int gwatch_edge_write_ok;
static int gwatch_evfd_ok;

// Directory listing fixture (used by RELAYREAD and CHT8305)
typedef struct {
    int in_use;
    size_t idx;
    size_t count;
    char names[SF_MAX_DIR_ENTS][32];
    struct dirent cur;
} sf_vdir_t;
static sf_vdir_t sf_vdirs[4];
static size_t relay_dir_count;
static char relay_dir_names[SF_MAX_DIR_ENTS][32];

// CHT8305 evdev fixture
typedef struct {
    char node[32];
    char dev_name[80];
    int open_ok;
    int name_ok;
    int abs_ok;
    int32_t abs_value;
} sf_evdev_t;
static sf_evdev_t sf_evdevs[SF_MAX_EVDEV];
static size_t sf_evdev_count;
static int sf_evdev_open[SF_MAX_EVDEV];
static uint8_t cht_hwmon_temp[40], cht_hwmon_hum[40];
static size_t cht_hwmon_temp_len, cht_hwmon_hum_len;
static int cht_hwmon_present;

static void sf_reset_state(enum sf_mode mode, const char *verb) {
    cur_mode = mode;
    cur_verb = verb;
    last_reply[0] = '\0';
    reply_count = 0;
    stk_has_46 = stk_has_47 = 0;
    stk_open_ok = 1;
    stk_call_idx = 0;
    stk_fd_open = 0;
    memset(stk_rx_frames, 0, sizeof stk_rx_frames);
    for (int i = 0; i < 4; i++) { stk_slave_rc[i] = 0; stk_rdwr_rc[i] = 2; }
    vi53_open_ok = 1;
    vi53_fd_open = 0;
    vi53_step = 0;
    vi53_fail_mask = 0;
    vi53_call_idx = 0;
    vi53_mz_fail_mask = 0;
    memset(vi53_meas, 0, sizeof vi53_meas);
    gpio_dir_open = 0;
    gpio_dir_errno = 0;
    gpio_lstat_errno = ENOENT;
    gpio_faccess_rc = 0;
    gpio_faccess_errno = 0;
    sysfs_val_len = sysfs_dir_len = 0;
    sysfs_file_is_reg = 1;
    cur_sysfs_buf = NULL;
    cur_sysfs_len = cur_sysfs_pos = 0;
    gwatch_val_open = gwatch_edge_open = gwatch_evfd_open = 0;
    gwatch_val_len = gwatch_val_pos = 0;
    gwatch_edge_len = gwatch_edge_pos = 0;
    gwatch_edge_write_ok = 1;
    gwatch_evfd_ok = 1;
    memset(sf_vdirs, 0, sizeof sf_vdirs);
    relay_dir_count = 0;
    sf_evdev_count = 0;
    memset(sf_evdev_open, 0, sizeof sf_evdev_open);
    cht_hwmon_present = 0;
    cht_hwmon_temp_len = cht_hwmon_hum_len = 0;
}

static int sf_stat(const char *path, struct stat *st) {
    if (cur_mode == SF_MODE_STKI2C && path) {
        if (strcmp(path, "/sys/bus/i2c/devices/2-0046") == 0 && stk_has_46) {
            memset(st, 0, sizeof *st);
            st->st_mode = S_IFDIR | 0755;
            return 0;
        }
        if (strcmp(path, "/sys/bus/i2c/devices/2-0047") == 0 && stk_has_47) {
            memset(st, 0, sizeof *st);
            st->st_mode = S_IFDIR | 0755;
            return 0;
        }
    }
    errno = ENOENT;
    return -1;
}

static int sf_lstat(const char *path, struct stat *st) {
    (void)path;
    if (cur_mode == SF_MODE_RELAYREAD) {
        if (gpio_lstat_errno) { errno = gpio_lstat_errno; return -1; }
        memset(st, 0, sizeof *st);
        st->st_mode = S_IFLNK | 0777;
        return 0;
    }
    errno = ENOENT;
    return -1;
}

static int sf_open(const char *path, int flags, ...) {
    if (!path) { errno = EINVAL; return -1; }
    int acc = flags & O_ACCMODE;
    if (cur_mode == SF_MODE_STKI2C) {
        if (strcmp(path, STK_I2C_BUS_PATH) != 0) sensor_violation("stki2c-readonly");
        if (!stk_open_ok) { errno = ENOENT; return -1; }
        stk_fd_open = 1;
        return SF_FD_STK;
    }
    if (cur_mode == SF_MODE_VI530X) {
        if (strcmp(path, "/dev/vi530x") != 0) sensor_violation("vi530x-ioctl-sequence");
        if (!vi53_open_ok) { errno = ENOENT; return -1; }
        vi53_fd_open = 1;
        vi53_step = 0;
        return SF_FD_VI53;
    }
    if (cur_mode == SF_MODE_GPIOREAD) {
        if (acc != O_RDONLY || strstr(path, "export") || strstr(path, "..") ||
            strncmp(path, "/sys/class/gpio/gpio", 20) != 0)
            sensor_violation("gpio-readonly-boundary");
        if (gpio_dir_errno) { errno = gpio_dir_errno; return -1; }
        gpio_dir_open = 1;
        return SF_FD_SYSFS_DIR;
    }
    if (cur_mode == SF_MODE_RELAYREAD) {
        if (acc != O_RDONLY || strstr(path, ".."))
            sensor_violation("gpio-readonly-boundary");
        if (strcmp(path, "/sys/class/relay") != 0 &&
            strcmp(path, "/sys/class/st_relay") != 0 &&
            strcmp(path, "/sys/class/strelay") != 0)
            sensor_violation("gpio-readonly-boundary");
        if (gpio_dir_errno) { errno = gpio_dir_errno; return -1; }
        gpio_dir_open = 1;
        return SF_FD_SYSFS_DIR;
    }
    if (cur_mode == SF_MODE_GPIOWATCH) {
        if (strstr(path, "export") || strstr(path, "direction") || strstr(path, "..") ||
            strncmp(path, "/sys/class/gpio/gpio", 20) != 0)
            sensor_violation("gpio-readonly-boundary");
        size_t len = strlen(path);
        if (len > 6 && strcmp(path + len - 6, "/value") == 0) {
            if (acc != O_RDONLY) sensor_violation("gpio-readonly-boundary");
            if (gwatch_val_len == 0) { errno = ENOENT; return -1; }
            gwatch_val_open = 1;
            gwatch_val_pos = 0;
            return SF_FD_GPIO_VAL;
        }
        if (len > 5 && strcmp(path + len - 5, "/edge") == 0) {
            if (gwatch_edge_len == 0) { errno = ENOENT; return -1; }
            gwatch_edge_open = 1;
            gwatch_edge_pos = 0;
            return SF_FD_GPIO_EDGE;
        }
        sensor_violation("gpio-readonly-boundary");
    }
    if (cur_mode == SF_MODE_CHT8305) {
        if (acc != O_RDONLY) sensor_violation("cht8305-readonly");
        if (strncmp(path, "/dev/input/", 11) == 0) {
            const char *leaf = path + 11;
            for (size_t i = 0; i < sf_evdev_count; i++) {
                if (strcmp(sf_evdevs[i].node, leaf) == 0) {
                    if (!sf_evdevs[i].open_ok) { errno = EACCES; return -1; }
                    sf_evdev_open[i] = 1;
                    return SF_FD_EVDEV_BASE + (int)i;
                }
            }
        }
        if (strcmp(path, "/sys/class/hwmon/hwmon0/temp1_input") == 0 ||
            strcmp(path, "/sys/devices/platform/twi.1/i2c-1/1-0040/temp1_input") == 0) {
            if (cht_hwmon_temp_len == 0) { errno = ENOENT; return -1; }
            cur_sysfs_buf = cht_hwmon_temp;
            cur_sysfs_len = cht_hwmon_temp_len;
            cur_sysfs_pos = 0;
            return SF_FD_SYSFS_FILE;
        }
        if (strcmp(path, "/sys/class/hwmon/hwmon0/humidity1_input") == 0 ||
            strcmp(path, "/sys/devices/platform/twi.1/i2c-1/1-0040/humidity1_input") == 0) {
            if (cht_hwmon_hum_len == 0) { errno = ENOENT; return -1; }
            cur_sysfs_buf = cht_hwmon_hum;
            cur_sysfs_len = cht_hwmon_hum_len;
            cur_sysfs_pos = 0;
            return SF_FD_SYSFS_FILE;
        }
        errno = ENOENT;
        return -1;
    }
    errno = EACCES;
    return -1;
}

static int sf_openat(int dirfd, const char *name, int flags, ...) {
    if (!name || strstr(name, "..") || strstr(name, "export"))
        sensor_violation("gpio-readonly-boundary");
    if ((flags & O_ACCMODE) != O_RDONLY)
        sensor_violation("gpio-readonly-boundary");
    if (dirfd != SF_FD_SYSFS_DIR || !gpio_dir_open) { errno = EBADF; return -1; }
    if (cur_mode == SF_MODE_GPIOREAD) {
        if (strcmp(name, "value") == 0) {
            cur_sysfs_buf = sysfs_val_buf;
            cur_sysfs_len = sysfs_val_len;
            cur_sysfs_pos = 0;
            return SF_FD_SYSFS_FILE;
        }
        if (strcmp(name, "direction") == 0) {
            cur_sysfs_buf = sysfs_dir_buf;
            cur_sysfs_len = sysfs_dir_len;
            cur_sysfs_pos = 0;
            return SF_FD_SYSFS_FILE;
        }
        sensor_violation("gpio-readonly-boundary");
    }
    if (cur_mode == SF_MODE_RELAYREAD && strncmp(name, "relay", 5) == 0) {
        cur_sysfs_buf = sysfs_val_buf;
        cur_sysfs_len = sysfs_val_len;
        cur_sysfs_pos = 0;
        return SF_FD_SYSFS_FILE;
    }
    errno = ENOENT;
    return -1;
}

static int sf_fstat(int fd, struct stat *st) {
    if (fd == SF_FD_SYSFS_FILE) {
        memset(st, 0, sizeof *st);
        st->st_mode = sysfs_file_is_reg ? (S_IFREG | 0444) : (S_IFIFO | 0444);
        return 0;
    }
    errno = EBADF;
    return -1;
}

static int sf_faccessat(int dirfd, const char *name, int mode, int flags) {
    (void)mode; (void)flags;
    if (cur_mode == SF_MODE_GPIOREAD) {
        if (dirfd != SF_FD_SYSFS_DIR || !name || strcmp(name, "value") != 0)
            sensor_violation("gpio-readonly-boundary");
        if (gpio_faccess_rc != 0) { errno = gpio_faccess_errno; return -1; }
        return 0;
    }
    errno = EACCES;
    return -1;
}

static int sf_eventfd(unsigned int initval, int flags) {
    (void)initval; (void)flags;
    if (!gwatch_evfd_ok) { errno = EMFILE; return -1; }
    gwatch_evfd_open = 1;
    return SF_FD_EVENTFD;
}

static off_t sf_lseek(int fd, off_t offset, int whence) {
    if (fd == SF_FD_GPIO_VAL && gwatch_val_open && offset == 0 && whence == SEEK_SET) {
        gwatch_val_pos = 0;
        return 0;
    }
    errno = EBADF;
    return (off_t)-1;
}

static ssize_t sf_read(int fd, void *buf, size_t count) {
    if (fd == SF_FD_SYSFS_FILE && cur_sysfs_buf) {
        if (cur_sysfs_pos >= cur_sysfs_len) return 0;
        size_t n = cur_sysfs_len - cur_sysfs_pos;
        if (n > count) n = count;
        memcpy(buf, cur_sysfs_buf + cur_sysfs_pos, n);
        cur_sysfs_pos += n;
        return (ssize_t)n;
    }
    if (fd == SF_FD_GPIO_VAL && gwatch_val_open) {
        if (gwatch_val_pos >= gwatch_val_len) return 0;
        size_t n = gwatch_val_len - gwatch_val_pos;
        if (n > count) n = count;
        memcpy(buf, gwatch_val_buf + gwatch_val_pos, n);
        gwatch_val_pos += n;
        return (ssize_t)n;
    }
    if (fd == SF_FD_GPIO_EDGE && gwatch_edge_open) {
        if (gwatch_edge_pos >= gwatch_edge_len) return 0;
        size_t n = gwatch_edge_len - gwatch_edge_pos;
        if (n > count) n = count;
        memcpy(buf, gwatch_edge_buf + gwatch_edge_pos, n);
        gwatch_edge_pos += n;
        return (ssize_t)n;
    }
    errno = EBADF;
    return -1;
}

static ssize_t sf_write(int fd, const void *buf, size_t count) {
    if (fd == SF_FD_GPIO_VAL) sensor_violation("gpio-readonly-boundary");
    if (fd == SF_FD_GPIO_EDGE && gwatch_edge_open) {
        const char *s = (const char *)buf;
        int ok = (count == 4 && memcmp(s, "both", 4) == 0) ||
                 (count == 4 && memcmp(s, "none", 4) == 0) ||
                 (count == 6 && memcmp(s, "rising", 6) == 0) ||
                 (count == 7 && memcmp(s, "falling", 7) == 0);
        if (!ok) sensor_violation("gpio-readonly-boundary");
        if (!gwatch_edge_write_ok) { errno = EACCES; return -1; }
        return (ssize_t)count;
    }
    if (fd == SF_FD_EVENTFD && gwatch_evfd_open) return (ssize_t)count;
    errno = EBADF;
    return -1;
}

static ssize_t sf_send(int fd, const void *buf, size_t len, int flags) {
    (void)fd; (void)buf; (void)flags;
    return (ssize_t)len;
}

static int sf_shutdown(int fd, int how) {
    (void)fd; (void)how;
    return 0;
}

static int sf_close(int fd) {
    if (fd == SF_FD_STK) { stk_fd_open = 0; return 0; }
    if (fd == SF_FD_VI53) { vi53_fd_open = 0; vi53_step = 0; return 0; }
    if (fd == SF_FD_SYSFS_DIR) { gpio_dir_open = 0; return 0; }
    if (fd == SF_FD_SYSFS_FILE) { cur_sysfs_buf = NULL; return 0; }
    if (fd == SF_FD_GPIO_VAL) { gwatch_val_open = 0; return 0; }
    if (fd == SF_FD_GPIO_EDGE) { gwatch_edge_open = 0; return 0; }
    if (fd == SF_FD_EVENTFD) { gwatch_evfd_open = 0; return 0; }
    if (fd >= SF_FD_EVDEV_BASE && fd < SF_FD_EVDEV_BASE + SF_MAX_EVDEV) {
        sf_evdev_open[fd - SF_FD_EVDEV_BASE] = 0;
        return 0;
    }
    return close(fd);
}

static int sf_ioctl(int fd, unsigned long req, ...) {
    va_list ap;
    va_start(ap, req);
    if (cur_mode == SF_MODE_STKI2C) {
        if (fd != SF_FD_STK || !stk_fd_open) { va_end(ap); sensor_violation("stki2c-readonly"); }
        if (req == I2C_SLAVE_FORCE) {
            unsigned long addr = va_arg(ap, unsigned long);
            va_end(ap);
            if (addr != STK_I2C_ADDR_STK3A5X && addr != STK_I2C_ADDR_STK3X3X)
                sensor_violation("stki2c-readonly");
            int rc = stk_slave_rc[stk_call_idx & 3u];
            if (rc < 0) errno = EIO;
            return rc;
        }
        if (req == I2C_RDWR) {
            struct i2c_rdwr_ioctl_data *rdwr = va_arg(ap, struct i2c_rdwr_ioctl_data *);
            va_end(ap);
            if (!rdwr || rdwr->nmsgs != 2u || !rdwr->msgs)
                sensor_violation("stki2c-readonly");
            const struct i2c_msg *m0 = &rdwr->msgs[0];
            const struct i2c_msg *m1 = &rdwr->msgs[1];
            int is_sample = (m0->buf && m0->buf[0] == STK_I2C_REG_FLAG && m1->len == STK_I2C_READ_LEN);
            int is_pdt_id = (m0->buf && m0->buf[0] == STK_I2C_REG_PDT_ID && m1->len == STK_I2C_PDT_ID_LEN);
            if ((m0->addr != STK_I2C_ADDR_STK3A5X && m0->addr != STK_I2C_ADDR_STK3X3X) ||
                m0->flags != 0 || m0->len != 1 || !m0->buf || (!is_sample && !is_pdt_id) ||
                m1->addr != m0->addr || m1->flags != I2C_M_RD || !m1->buf)
                sensor_violation("stki2c-readonly");
            uint8_t idx = stk_call_idx++ & 3u;
            if (is_pdt_id) {
                m1->buf[0] = stk_rx_frames[idx][0];
            } else {
                memcpy(m1->buf, stk_rx_frames[idx], STK_I2C_READ_LEN);
            }
            int rc = stk_rdwr_rc[idx];
            if (rc < 0) errno = EIO;
            return rc;
        }
        va_end(ap);
        sensor_violation("stki2c-readonly");
    }
    if (cur_mode == SF_MODE_VI530X) {
        if (fd != SF_FD_VI53 || !vi53_fd_open) { va_end(ap); sensor_violation("vi530x-ioctl-sequence"); }
        if (req == VI530X_IOCTL_POWER_ON) {
            va_end(ap);
            if (vi53_step != 0) sensor_violation("vi530x-ioctl-sequence");
            if (vi53_fail_mask & 1u) { errno = EIO; return -1; }
            vi53_step = 1;
            return 0;
        }
        if (req == VI530X_IOCTL_CHIP_INIT) {
            va_end(ap);
            if (vi53_step != 1) sensor_violation("vi530x-ioctl-sequence");
            if (vi53_fail_mask & 2u) { errno = EIO; return -1; }
            vi53_step = 2;
            return 0;
        }
        if (req == VI530X_IOCTL_PERIOD) {
            uint32_t *period = va_arg(ap, uint32_t *);
            va_end(ap);
            if (vi53_step != 2 || !period || *period != 30u) sensor_violation("vi530x-ioctl-sequence");
            if (vi53_fail_mask & 4u) { errno = EIO; return -1; }
            vi53_step = 3;
            return 0;
        }
        if (req == VI530X_IOCTL_START) {
            va_end(ap);
            if (vi53_step != 3) sensor_violation("vi530x-ioctl-sequence");
            if (vi53_fail_mask & 8u) { errno = EIO; return -1; }
            vi53_step = 4;
            return 0;
        }
        if (req == VI530X_IOCTL_MZ_DATA) {
            struct vi530x_measurement *m = va_arg(ap, struct vi530x_measurement *);
            va_end(ap);
            if (vi53_step != 4 || !m) sensor_violation("vi530x-ioctl-sequence");
            uint8_t idx = vi53_call_idx++ & 3u;
            if (vi53_mz_fail_mask & (1u << idx)) { errno = EIO; return -1; }
            *m = vi53_meas[idx];
            return 0;
        }
        va_end(ap);
        sensor_violation("vi530x-ioctl-sequence");
    }
    if (cur_mode == SF_MODE_CHT8305 && fd >= SF_FD_EVDEV_BASE && fd < SF_FD_EVDEV_BASE + SF_MAX_EVDEV) {
        size_t i = (size_t)(fd - SF_FD_EVDEV_BASE);
        if (!sf_evdev_open[i]) { va_end(ap); errno = EBADF; return -1; }
        // EVIOCGNAME(len) has type 'E' and nr 0x06.
        if (_IOC_TYPE(req) == 'E' && _IOC_NR(req) == 0x06) {
            char *dst = va_arg(ap, char *);
            size_t cap = _IOC_SIZE(req);
            va_end(ap);
            if (!sf_evdevs[i].name_ok || !dst || cap == 0) { errno = EIO; return -1; }
            snprintf(dst, cap, "%s", sf_evdevs[i].dev_name);
            return (int)strlen(dst);
        }
        // EVIOCGABS(axis) has type 'E' and nr 0x40..0x7f.
        if (_IOC_TYPE(req) == 'E' && _IOC_NR(req) >= 0x40 && _IOC_NR(req) <= 0x7f) {
            struct input_absinfo *abs = va_arg(ap, struct input_absinfo *);
            va_end(ap);
            if (!sf_evdevs[i].abs_ok || !abs) { errno = EIO; return -1; }
            memset(abs, 0, sizeof *abs);
            abs->value = sf_evdevs[i].abs_value;
            return 0;
        }
        va_end(ap);
        errno = ENOTTY;
        return -1;
    }
    va_end(ap);
    errno = ENOTTY;
    return -1;
}

static DIR *sf_alloc_vdir(void) {
    for (int i = 0; i < 4; i++) {
        if (!sf_vdirs[i].in_use) {
            memset(&sf_vdirs[i], 0, sizeof sf_vdirs[i]);
            sf_vdirs[i].in_use = 1;
            return (DIR *)&sf_vdirs[i];
        }
    }
    errno = EMFILE;
    return NULL;
}

static DIR *sf_opendir(const char *path) {
    if (cur_mode == SF_MODE_CHT8305 && path && strcmp(path, "/dev/input") == 0) {
        DIR *dir = sf_alloc_vdir();
        if (!dir) return NULL;
        sf_vdir_t *d = (sf_vdir_t *)dir;
        d->count = sf_evdev_count;
        for (size_t i = 0; i < sf_evdev_count; i++)
            snprintf(d->names[i], sizeof d->names[i], "%s", sf_evdevs[i].node);
        return dir;
    }
    if (cur_mode == SF_MODE_CHT8305 && path && strcmp(path, "/sys/class/hwmon") == 0 && cht_hwmon_present) {
        DIR *dir = sf_alloc_vdir();
        if (!dir) return NULL;
        sf_vdir_t *d = (sf_vdir_t *)dir;
        d->count = 1;
        snprintf(d->names[0], sizeof d->names[0], "hwmon0");
        return dir;
    }
    errno = ENOENT;
    return NULL;
}

static DIR *sf_fdopendir(int fd) {
    if (cur_mode == SF_MODE_RELAYREAD && fd == SF_FD_SYSFS_DIR && gpio_dir_open) {
        DIR *dir = sf_alloc_vdir();
        if (!dir) return NULL;
        sf_vdir_t *d = (sf_vdir_t *)dir;
        d->count = relay_dir_count;
        for (size_t i = 0; i < relay_dir_count; i++)
            snprintf(d->names[i], sizeof d->names[i], "%s", relay_dir_names[i]);
        return dir;
    }
    errno = EBADF;
    return NULL;
}

static struct dirent *sf_readdir(DIR *dir) {
    sf_vdir_t *d = (sf_vdir_t *)dir;
    if (!d || !d->in_use || d->idx >= d->count) return NULL;
    memset(&d->cur, 0, sizeof d->cur);
    snprintf(d->cur.d_name, sizeof d->cur.d_name, "%s", d->names[d->idx]);
    d->idx++;
    return &d->cur;
}

static int sf_closedir(DIR *dir) {
    sf_vdir_t *d = (sf_vdir_t *)dir;
    if (d) d->in_use = 0;
    gpio_dir_open = 0;
    return 0;
}

int reply(int fd, const char *s) {
    (void)fd;
    check_reply_line(s);
    snprintf(last_reply, sizeof last_reply, "%s", s);
    reply_count++;
    return 0;
}

#define open      sf_open
#define openat    sf_openat
#define close     sf_close
#define read      sf_read
#define write     sf_write
#define send      sf_send
#define shutdown  sf_shutdown
#define lseek     sf_lseek
#define ioctl     sf_ioctl
#define stat(p, s) sf_stat((p), (s))
#define lstat     sf_lstat
#define fstat     sf_fstat
#define faccessat sf_faccessat
#define opendir   sf_opendir
#define fdopendir sf_fdopendir
#define readdir   sf_readdir
#define closedir  sf_closedir
#define eventfd   sf_eventfd

#define reply util_unused_reply
#include "util.c"
#undef reply

#include "stk_i2c.c"
#include "vi530x.c"
#include "sysfs_read.c"
#define fprintf(...) ((void)0)
#include "gpio.c"
#undef fprintf
#include "cht8305.c"

#undef open
#undef openat
#undef close
#undef read
#undef write
#undef send
#undef shutdown
#undef lseek
#undef ioctl
#undef stat
#undef lstat
#undef fstat
#undef faccessat
#undef opendir
#undef fdopendir
#undef readdir
#undef closedir
#undef eventfd

static void run_stki2c(const uint8_t *data, size_t size) {
    stk_i2c_test_reset();
    sf_reset_state(SF_MODE_STKI2C, "STKI2C");
    if (size < 4u) return;
    stk_has_46 = (data[0] & 1u) != 0;
    stk_has_47 = (data[0] & 2u) != 0;
    stk_open_ok = (data[0] & 4u) == 0;
    unsigned calls = 1u + (data[1] % 3u);
    size_t pos = 2u;
    for (unsigned c = 0; c < 4u && pos + 4u <= size; c++) {
        stk_slave_rc[c] = (data[pos] & 1u) ? -1 : 0;
        uint8_t rc_sel = (uint8_t)((data[pos] >> 1) & 3u);
        stk_rdwr_rc[c] = rc_sel == 0 ? 2 : (rc_sel == 1 ? 1 : (rc_sel == 2 ? 0 : -1));
        stk_rx_frames[c][0] = data[pos + 1u];
        stk_rx_frames[c][1] = data[pos + 2u];
        stk_rx_frames[c][2] = data[pos + 3u];
        pos += 4u;
    }
    conn_ctx ctx = { .fd = 1 };
    for (unsigned c = 0; c < calls; c++) {
        reply_count = 0;
        cmd_stki2c(&ctx, "");
        if (reply_count != 1) sensor_violation("sensors-reply-line");
    }
    // Also check non-empty arg rejection without touching I2C.
    if (pos < size) {
        char arg[64];
        size_t n = size - pos < sizeof arg - 1u ? size - pos : sizeof arg - 1u;
        for (size_t i = 0; i < n; i++) arg[i] = data[pos + i] ? (char)data[pos + i] : 'x';
        arg[n] = '\0';
        reply_count = 0;
        cmd_stki2c(&ctx, arg);
        if (reply_count != 1 || (arg[0] != '\0' && strcmp(last_reply, "ERR\n") != 0))
            sensor_violation("sensors-reply-line");
    }
    stk_i2c_test_reset();
}

static void run_vi530x(const uint8_t *data, size_t size) {
    vi530x_test_reset();
    sf_reset_state(SF_MODE_VI530X, "VI530X");
    if (size < 4u) return;
    vi53_open_ok = (data[0] & 1u) == 0;
    vi53_fail_mask = (uint8_t)((data[0] >> 1) & 0x0Fu);
    vi53_mz_fail_mask = (uint8_t)((data[1] >> 4) & 0x0Fu);
    unsigned calls = 1u + (data[1] % 3u);
    size_t pos = 2u;
    for (unsigned c = 0; c < 4u && pos < size; c++) {
        size_t take = size - pos;
        if (take > sizeof vi53_meas[c]) take = sizeof vi53_meas[c];
        memcpy(&vi53_meas[c], data + pos, take);
        pos += take;
    }
    conn_ctx ctx = { .fd = 1 };
    for (unsigned c = 0; c < calls; c++) {
        reply_count = 0;
        cmd_vi530x(&ctx, "");
        if (reply_count != 1) sensor_violation("sensors-reply-line");
        // Allow retry-after-failure to succeed on the second call when first failed mid-start.
        if (c == 0 && (data[0] & 0x40u)) vi53_fail_mask = 0;
    }
    vi530x_test_reset();
}

static void run_sysfs_read(const uint8_t *data, size_t size) {
    if (size < 4u) return;
    int is_relay = (data[0] & 1u) != 0;
    sf_reset_state(is_relay ? SF_MODE_RELAYREAD : SF_MODE_GPIOREAD, is_relay ? "RELAYREAD" : "GPIOREAD");
    uint8_t flags = data[0];
    if (flags & 2u) gpio_dir_errno = (flags & 4u) ? EACCES : ENOENT;
    gpio_lstat_errno = (flags & 8u) ? ENOENT : 0;
    sysfs_file_is_reg = (flags & 16u) == 0;
    gpio_faccess_rc = (flags & 32u) ? -1 : 0;
    gpio_faccess_errno = (flags & 64u) ? EACCES : EIO;

    size_t pos = 1u;
    size_t arg_len = data[pos++];
    if (arg_len > size - pos) arg_len = size - pos;
    if (arg_len > 63u) arg_len = 63u;
    char arg[64];
    for (size_t i = 0; i < arg_len; i++) arg[i] = data[pos + i] ? (char)data[pos + i] : ' ';
    arg[arg_len] = '\0';
    pos += arg_len;

    if (pos < size) {
        size_t vlen = data[pos++];
        if (vlen > size - pos) vlen = size - pos;
        if (vlen > sizeof sysfs_val_buf) vlen = sizeof sysfs_val_buf;
        memcpy(sysfs_val_buf, data + pos, vlen);
        sysfs_val_len = vlen;
        pos += vlen;
    }
    if (pos < size) {
        size_t dlen = data[pos++];
        if (dlen > size - pos) dlen = size - pos;
        if (dlen > sizeof sysfs_dir_buf) dlen = sizeof sysfs_dir_buf;
        memcpy(sysfs_dir_buf, data + pos, dlen);
        sysfs_dir_len = dlen;
        pos += dlen;
    }
    if (is_relay && pos < size) {
        size_t cnt = data[pos++] % SF_MAX_DIR_ENTS;
        relay_dir_count = 0;
        for (size_t i = 0; i < cnt && pos < size; i++) {
            uint8_t sel = data[pos++];
            if ((sel & 0x80u) == 0)
                snprintf(relay_dir_names[relay_dir_count++], 32, "relay%u", (unsigned)((sel % 20u) + 1u));
            else
                snprintf(relay_dir_names[relay_dir_count++], 32, "other%u", (unsigned)(sel & 0x7Fu));
        }
    }

    conn_ctx ctx = { .fd = 1 };
    if (is_relay) cmd_relayread(&ctx, arg);
    else cmd_gpioread(&ctx, arg);
    if (reply_count != 1) sensor_violation("sensors-reply-line");
}

static void run_gpiowatch(const uint8_t *data, size_t size) {
    if (size < 4u) return;
    sysexec_stub_reset();
    gpio_init();
    sf_reset_state(SF_MODE_GPIOWATCH, "GPIOWATCH");

    uint8_t flags = data[0];
    gwatch_edge_write_ok = (flags & 1u) == 0;
    gwatch_evfd_ok = (flags & 2u) == 0;
    int spawn_ok = (flags & 4u) != 0;
    sysexec_stub_set_spawn_result(spawn_ok ? 0 : -1);

    size_t pos = 1u;
    size_t arg_len = data[pos++];
    if (arg_len > size - pos) arg_len = size - pos;
    if (arg_len > 63u) arg_len = 63u;
    char arg[64];
    for (size_t i = 0; i < arg_len; i++) arg[i] = data[pos + i] ? (char)data[pos + i] : ' ';
    arg[arg_len] = '\0';
    pos += arg_len;

    if (pos < size) {
        size_t vlen = data[pos++];
        if (vlen > size - pos) vlen = size - pos;
        if (vlen > sizeof gwatch_val_buf) vlen = sizeof gwatch_val_buf;
        memcpy(gwatch_val_buf, data + pos, vlen);
        gwatch_val_len = vlen;
        pos += vlen;
    }
    if (pos < size) {
        size_t elen = data[pos++];
        if (elen > size - pos) elen = size - pos;
        if (elen > sizeof gwatch_edge_buf) elen = sizeof gwatch_edge_buf;
        memcpy(gwatch_edge_buf, data + pos, elen);
        gwatch_edge_len = elen;
    }

    conn_ctx ctx = { .fd = 1 };
    cmd_gpiowatch(&ctx, arg);
    if (reply_count != 1) sensor_violation("sensors-reply-line");

    if (flags & 8u) {
        reply_count = 0;
        cmd_gpiosubscribe(&ctx, "");
        if (reply_count != 1) sensor_violation("sensors-reply-line");
        gpio_unsubscribe(ctx.fd);
    }
    if (flags & 16u) {
        reply_count = 0;
        cmd_gpioreset(&ctx, "");
        if (reply_count != 1) sensor_violation("sensors-reply-line");
    }

    // Invalidate generations and drain any deferred gpio_reader_thread synchronously so zero fds or heap leak.
    gpio_init();
    sysexec_stub_drain_spawns();
}

static void run_cht8305(const uint8_t *data, size_t size) {
    if (size < 2u) return;
    sf_reset_state(SF_MODE_CHT8305, "CHT8305");
    static const char *const known_names[] = {
        "temperature", "humidity", "sun-ths", "sun-hum", "touchscreen", "gpio-keys", ""
    };
    size_t pos = 0;
    size_t cnt = data[pos++] % (SF_MAX_EVDEV + 1u);
    sf_evdev_count = 0;
    for (size_t i = 0; i < cnt && pos + 6u <= size; i++) {
        sf_evdev_t *e = &sf_evdevs[sf_evdev_count++];
        memset(e, 0, sizeof *e);
        uint8_t flags = data[pos++];
        uint8_t num = data[pos++];
        if (flags & 1u) snprintf(e->node, sizeof e->node, "event%u", (unsigned)num);
        else if (flags & 2u) snprintf(e->node, sizeof e->node, "event0%u", (unsigned)(num % 10u));
        else snprintf(e->node, sizeof e->node, "mice%u", (unsigned)num);
        e->open_ok = (flags & 4u) == 0;
        e->name_ok = (flags & 8u) == 0;
        e->abs_ok = (flags & 16u) == 0;
        const char *nm = known_names[(flags >> 5) % (sizeof known_names / sizeof known_names[0])];
        snprintf(e->dev_name, sizeof e->dev_name, "%s", nm);
        int32_t v = (int32_t)((uint32_t)data[pos] | ((uint32_t)data[pos + 1u] << 8) |
                              ((uint32_t)data[pos + 2u] << 16) | ((uint32_t)data[pos + 3u] << 24));
        e->abs_value = v;
        pos += 4u;
    }

    // Populate hwmon / direct sysfs string fixtures from remaining bytes so cmd_cht8305 exercises
    // read_hwmon_milli + milli_to_centi on unbounded strings when evdev fails closed.
    if (pos + 2u <= size) {
        uint8_t hflags = data[pos++];
        cht_hwmon_present = (hflags & 1u) != 0;
        size_t tlen = data[pos++] % (sizeof cht_hwmon_temp);
        if (tlen > size - pos) tlen = size - pos;
        memcpy(cht_hwmon_temp, data + pos, tlen);
        cht_hwmon_temp_len = tlen;
        pos += tlen;
        if (pos < size) {
            size_t hlen = data[pos++] % (sizeof cht_hwmon_hum);
            if (hlen > size - pos) hlen = size - pos;
            memcpy(cht_hwmon_hum, data + pos, hlen);
            cht_hwmon_hum_len = hlen;
            pos += hlen;
        }
    }

    conn_ctx ctx = { .fd = 1 };
    cmd_cht8305(&ctx, "");
    if (reply_count != 1) sensor_violation("sensors-reply-line");

    // Also exercise hwmon/direct resolvers across the full signed long range including extremes.
    if (pos + 2u <= size) {
        static const long extremes[] = { LONG_MAX, LONG_MIN, LONG_MAX - 5L, LONG_MIN + 5L, -5L, 5L, 0L };
        struct cht8305_test_hwmon instances[4];
        size_t n = 0;
        for (; n < 4u && pos + 2u <= size; n++) {
            uint8_t f = data[pos++];
            long tm = 0, hm = 0;
            if ((f & 4u) || pos + 2u * sizeof(long) > size) {
                tm = extremes[data[pos++] % (sizeof extremes / sizeof extremes[0])];
                hm = extremes[(f >> 3) % (sizeof extremes / sizeof extremes[0])];
            } else {
                memcpy(&tm, data + pos, sizeof(long)); pos += sizeof(long);
                memcpy(&hm, data + pos, sizeof(long)); pos += sizeof(long);
            }
            instances[n].has_temp = (f & 1u) != 0;
            instances[n].has_humidity = (f & 2u) != 0;
            instances[n].temp_milli = tm;
            instances[n].humidity_milli = hm;
        }
        long t = 0, h = 0;
        (void)cht8305_test_resolve_hwmon(instances, n, &t, &h);
        if (n > 0)
            (void)cht8305_test_resolve_direct(instances[0].has_temp, instances[0].temp_milli,
                                              instances[0].has_humidity, instances[0].humidity_milli, &t, &h);
    }
}

int LLVMFuzzerTestOneInput(const uint8_t *data, size_t size) {
    if (size == 0) return 0;
    uint8_t mode = data[0] % 5u;
    const uint8_t *body = data + 1u;
    size_t blen = size - 1u;
    switch (mode) {
        case 0: run_stki2c(body, blen); break;
        case 1: run_vi530x(body, blen); break;
        case 2: run_sysfs_read(body, blen); break;
        case 3: run_gpiowatch(body, blen); break;
        case 4: run_cht8305(body, blen); break;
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
            uint8_t bytes[4096];
            size_t n = fread(bytes, 1, sizeof bytes, f);
            fclose(f);
            LLVMFuzzerTestOneInput(bytes, n);
        }
        closedir(dir);
    }
    srand(0x5E450);
    uint8_t buf[256];
    for (long i = 0; i < iters; i++) {
        size_t n = (size_t)(rand() % (int)sizeof buf);
        for (size_t k = 0; k < n; k++) buf[k] = (uint8_t)(rand() & 0xff);
        LLVMFuzzerTestOneInput(buf, n);
    }
    return 0;
}
#endif
