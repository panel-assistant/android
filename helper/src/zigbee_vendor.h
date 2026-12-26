#ifndef HAPANELD_ZIGBEE_VENDOR_H
#define HAPANELD_ZIGBEE_VENDOR_H

#include <stdbool.h>
#include <stdint.h>
#include <sys/types.h>

enum zb_vendor_layout {
    ZB_VENDOR_UNKNOWN,
    ZB_VENDOR_SONOFF_111,
    ZB_VENDOR_SONOFF_230,
    ZB_VENDOR_FIXTURE,
};

enum zb_vendor_role {
    ZB_VENDOR_GUARD,
    ZB_VENDOR_GATEWAY,
    ZB_VENDOR_BROKER,
};

struct zb_vendor_process {
    pid_t pid;
    uint64_t start;
    dev_t device;
    ino_t inode;
};

struct zb_vendor_snapshot {
    enum zb_vendor_layout layout;
    struct zb_vendor_process guard, gateway, broker;
};

/* On qualified layouts, a zero PID means the role was absent. Provisional layouts
 * can also report an unverified role as zero. A failed sample never establishes absence. */
int zb_vendor_sample(struct zb_vendor_snapshot *out);
bool zb_vendor_qualified(enum zb_vendor_layout layout);
bool zb_vendor_eligible(const struct zb_vendor_snapshot *snapshot);
/* Returns credentials only for a layout with a qualified local MQTT provider. */
bool zb_vendor_mqtt_auth(enum zb_vendor_layout layout, char username[64], char password[128]);

struct zb_vendor_guard_control {
    bool (*authorize)(void *);
    bool (*authorize_launch)(void *);
    void (*progress)(void *);
    void *context;
};

/* A single no-fork holder owns the returned pipe ends until handback. Closing
 * either end lets the kernel resume the exact guard, even after abrupt death. */
bool zb_vendor_pause_layout(enum zb_vendor_layout layout);
int zb_vendor_pause_guard(const struct zb_vendor_snapshot *snapshot,
                          const struct zb_vendor_guard_control *control, int wake[2]);
bool zb_vendor_guard_paused(const struct zb_vendor_process *expected,
                            const struct zb_vendor_process *observed);

/* Authorize commits the identity for recovery before the first signal attempt. */
int zb_vendor_retire(const struct zb_vendor_snapshot *snapshot,
                     const struct zb_vendor_guard_control *control);
/* Fence any in-flight launch and settle only the guard before router OFF. */
int zb_vendor_quiesce_guard(enum zb_vendor_layout layout,
                            const struct zb_vendor_guard_control *control);
/* A pending guard may still exit after SIGTERM. Settle that generation first. */
int zb_vendor_restore(enum zb_vendor_layout layout, const struct zb_vendor_process *pending,
                      const struct zb_vendor_guard_control *control);
int zb_vendor_start(enum zb_vendor_layout layout, enum zb_vendor_role role,
                    const struct zb_vendor_process *held, const struct zb_vendor_guard_control *control);

#endif
