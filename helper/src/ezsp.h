#ifndef HAPANELD_EZSP_H
#define HAPANELD_EZSP_H

#include "cmd.h"

// Zero-flash native ASHv2/EZSP Zigbee router driver for EFR32 NCP radios (/dev/ttyS5).
// Never toggles reset/bootloader GPIOs and never invokes ezspLaunchStandaloneBootloader.
void cmd_ezspprobe(conn_ctx *ctx, const char *args);
void cmd_ezspstart(conn_ctx *ctx, const char *args);
void cmd_ezspjoin(conn_ctx *ctx, const char *args);
void cmd_ezspstop(conn_ctx *ctx, const char *args);
void cmd_ezspstatus(conn_ctx *ctx, const char *args);

// Stop the background EZSP worker and release the UART on graceful daemon shutdown.
void ezsp_shutdown(void);

#ifdef HAPANELD_TEST
// Test-only hooks compiled out of production builds. Production always uses /dev/ttyS5 and /proc.
void ezsp_test_set_uart_path(const char *path);
void ezsp_test_set_proc_root(const char *path);
void ezsp_test_set_timeouts(unsigned ash_ms, unsigned cmd_ms, unsigned join_ms, unsigned keepalive_ms);
#endif

#endif
