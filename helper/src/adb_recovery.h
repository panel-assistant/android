#ifndef HAPANELD_ADB_RECOVERY_H
#define HAPANELD_ADB_RECOVERY_H
#include "cmd.h"
int adb_recovery_ensure(void);
int adb_recovery_main(void);
void cmd_adb_recovery(conn_ctx *ctx, const char *args);
int adb_recovery_owner_init(void);
/* The fixed code for why this process holds no recovery custody; "none" once it does. */
const char *adb_recovery_unavailable_reason(void);
void adb_recovery_owner_poll(int timeout_ms);
void adb_recovery_owner_worker(void);
int adb_recovery_worker_replacement_blocked(void);
int adb_recovery_owner_reset_worker(int worker_lost, int preserve_lease);
enum adb_recovery_drain {
    ADB_RECOVERY_DRAIN_LEGACY_REPLACEMENT,
    ADB_RECOVERY_DRAIN_UNINSTALL,
    ADB_RECOVERY_DRAIN_PRESERVING_REPLACEMENT,
};
int adb_recovery_owner_drain(enum adb_recovery_drain mode);
void adb_recovery_owner_cancel_drain(void);
int adb_recovery_owner_retire_files(void);
int adb_recovery_network_listener_open(void);
int adb_recovery_bootstrap(void);
int adb_recovery_legacy_main(const char *name);
#endif
