#ifndef HAPANELD_ZIGBEE_SUPERVISOR_H
#define HAPANELD_ZIGBEE_SUPERVISOR_H

#include "cmd.h"

enum zigbee_drain_result {
    ZIGBEE_DRAIN_TIMED_OUT = -1,
    ZIGBEE_DRAIN_READY = 0,
    ZIGBEE_DRAIN_PENDING = 1,
};

void cmd_zigbeesupervise(conn_ctx *ctx, const char *args);
int zigbee_supervisor_containment_begin(unsigned *remaining_ms);
void zigbee_supervisor_containment_end(void);
int zigbee_supervisor_owner_init(void);
void zigbee_supervisor_custody_verified(int verified);
void zigbee_supervisor_worker(void);
void zigbee_supervisor_poll(void);
void zigbee_supervisor_worker_lost(void);
enum zigbee_drain_result zigbee_supervisor_drain(void);
void zigbee_supervisor_resume(void);

#endif
