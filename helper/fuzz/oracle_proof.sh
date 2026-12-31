#!/usr/bin/env bash
# Prove every fuzz rule check (oracles.c) can fail: build deliberately broken copies of helper/, run the
# deterministic corpus against each, and require that exact rule to report. Then require the
# unmodified helper to pass the same corpus. A rule that never fires here protects nothing.
set -euo pipefail
HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
HELPER="$(cd "$HERE/.." && pwd)"
REPO_ROOT="$(cd "$HELPER/.." && pwd)"
WORK="$(mktemp -d "${TMPDIR:-/tmp}/hapaneld-oracle-proof.XXXXXXXX")"
trap 'rm -rf -- "$WORK"' EXIT

# Build the verifier JAR once so mutated copies do not rebuild javac/d8 per mutant.
make -C "$HELPER" --no-print-directory -s build/apk-verifier.jar

# name ~ target ~ rule ~ file ~ exact original text ~ broken text
MUTATIONS=(
  'reload-critical~parser~critical-package~src/sysctl.c~    if (!valid_pkg(pkg) || is_critical_pkg(pkg)) return -1;
    uint64_t deadline = framework_deadline();~    if (!valid_pkg(pkg)) return -1;
    uint64_t deadline = framework_deadline();'
  'gov-shell~parser~caller-shell~src/sysctl.c~    sscanf(args, "%31s", gov);
    reply(~    sscanf(args, "%31s", gov);
    { const char *const shell[] = { "sh", "-c", gov, NULL }; (void)sysexec_run_argv("/system/bin/sh", shell, 1); }
    reply('
  'gov-capture-io-shell~parser~caller-shell~src/sysctl.c~    sscanf(args, "%31s", gov);
    reply(~    sscanf(args, "%31s", gov);
    { const char *const shell[] = { "sh", "-c", gov, NULL }; char b[8]; size_t u = 0; (void)sysexec_capture_argv_io_len("/system/bin/sh", shell, b, sizeof b, 100, NULL, -1, 0, &u); }
    reply('
  'zigbee-script~parser~caller-shell~src/sysctl.c~          "exit 2; "~          "exit 3; "'
  'zigbee-contain-target~parser~zigbee-contain-target~src/sysctl.c~            "com.tuya.devicetest",~            "com.example.rogue",'
  'companion-terminal~parser~stream-terminal~src/companion.c~void cmd_companionrestore(conn_ctx *ctx, const char *args) {
    ctx->terminal = 1;~void cmd_companionrestore(conn_ctx *ctx, const char *args) {'
  'guardstream-terminal~parser~stream-terminal~src/guard_maintenance.c~void cmd_guardstream(conn_ctx *ctx, const char *args) {
    ctx->terminal = 1;~void cmd_guardstream(conn_ctx *ctx, const char *args) {'
  'ezsp-bootloader~ezsp~ezsp-zero-flash~src/ezsp.c~    if (cmd_id == 0x008Fu) return EZSP_TX_FATAL;~    /* bootloader block removed */'
  'ezsp-mode-bypass~ezsp~ezsp-mode-gate~src/ezsp.c~    if (strcmp(args, "AUTO") == 0)       return EZSP_MODE_AUTO;
    return EZSP_MODE_INVALID;~    if (strcmp(args, "AUTO") == 0)       return EZSP_MODE_AUTO;
    return EZSP_MODE_AUTO;'
  'stki2c-config-write~sensors~stki2c-readonly~src/stk_i2c.c~    *reg_buf = STK_I2C_REG_FLAG;~    *reg_buf = 0x00u;'
  'vi530x-order~sensors~vi530x-ioctl-sequence~src/vi530x.c~    VI530X_IOCTL_POWER_ON,
    VI530X_IOCTL_CHIP_INIT,~    VI530X_IOCTL_CHIP_INIT,
    VI530X_IOCTL_POWER_ON,'
  'gpio-write-value~sensors~gpio-readonly-boundary~src/gpio.c~    int fd = open(path, O_RDONLY | O_NONBLOCK | O_CLOEXEC);~    int fd = open(path, O_RDWR | O_NONBLOCK | O_CLOEXEC);'
  'gov-two-lines~parser~reply-line~src/sysctl.c~    reply(ctx->fd, set_governor(gov) == 0 ? "OK\n" : "ERR\n");~    reply(ctx->fd, set_governor(gov) == 0 ? "OK\nOK\n" : "ERR\nERR\n");'
  'recovery-silent~recovery~reply-line~src/adb_recovery.c~        } else (void)write_all(fd, reply, strlen(reply));
    close(fd);~        }
    close(fd);'
  'cdprelay-port~cdprelay~argument-gate~cdprelay.c~parsed_port > 65535~parsed_port > 65536'
  'gov-no-newline~parser~reply-line~src/sysctl.c~    reply(ctx->fd, set_governor(gov) == 0 ? "OK\n" : "ERR\n");~    reply(ctx->fd, set_governor(gov) == 0 ? "OK" : "ERR");'
  'verifier-bad-sdk~parser~caller-shell~src/sysctl.c~    strcpy(sdk, "26"); // Host fixtures have no Android property area.~    strcpy(sdk, "25"); // Broken sdk below audited 26..99 range.'
  'emmcstat-write-open~sensors~emmcstat-readonly~src/sysfs_read.c~    int fd = open(SYSFS_READ_PROC_MOUNTS, O_RDONLY | O_CLOEXEC | O_NONBLOCK);~    int fd = open(SYSFS_READ_PROC_MOUNTS, O_RDWR | O_CLOEXEC | O_NONBLOCK);'
  'led-avsux-select~sensors~led-forbidden-attr~src/led.c~        "avsux_select",
        "custom_animation",~        "custom_animation",'
  'led-escape-containment~sensors~led-forbidden-attr~src/led.c~    if (!path_is_contained_in(dev_real, root_real) &&
        !(allow_sys_devices && path_is_contained_in(dev_real, "/sys/devices"))) {
        return -1;
    }~    if (0 && !path_is_contained_in(dev_real, root_real) &&
        !(allow_sys_devices && path_is_contained_in(dev_real, "/sys/devices"))) {
        return -1;
    }'
  'zbmqtt-non-loopback~sensors~zbmqtt-loopback-only~src/zigbee_mqtt.c~        .sin_addr = { .s_addr = htonl(INADDR_LOOPBACK) },~        .sin_addr = { .s_addr = htonl(INADDR_ANY) },'
)

run_corpus() { # target helper-dir out-dir log
    HAPANELD_FUZZ_HELPER="$2" HAPANELD_FUZZ_OUT="$3" "$HERE/run.sh" --target "$1" 0 >"$4" 2>&1
}

failed=0
for entry in "${MUTATIONS[@]}"; do
    IFS='~' read -r -d '' name target rule file original broken < <(printf '%s\0' "$entry") || true
    case_root="$WORK/$name"
    copy="$case_root/helper"
    mkdir -p "$copy/build"
    ln -s "$REPO_ROOT/app" "$case_root/app"
    (cd "$HELPER" && tar --exclude=./build --exclude=./fuzz/build -cf - .) | tar -C "$copy" -xf -
    cp -p "$HELPER/build/apk-verifier.jar" "$copy/build/apk-verifier.jar"
    python3 - "$copy/$file" "$original" "$broken" <<'PY'
import sys
path, original, broken = sys.argv[1:]
text = open(path).read()
if text.count(original) != 1:
    sys.exit(f"mutation site not found exactly once in {path}: {original!r}")
open(path, "w").write(text.replace(original, broken))
PY
    if run_corpus "$target" "$copy" "$WORK/$name.out" "$WORK/$name.log"; then
        echo "FAIL: broken copy '$name' passed; rule '$rule' did not fire"; failed=1
    elif grep -q "FAIL: fuzz-oracle: $rule " "$WORK/$name.log"; then
        echo "ok: broken copy '$name' -> $(grep -m1 'FAIL: fuzz-oracle:' "$WORK/$name.log")"
    else
        echo "FAIL: broken copy '$name' failed without rule '$rule':"; tail -20 "$WORK/$name.log"; failed=1
    fi
done
for target in parser recovery cdprelay ezsp sensors; do
    if run_corpus "$target" "$HELPER" "$WORK/clean-$target.out" "$WORK/clean-$target.log"; then
        echo "ok: unmodified helper passes the same $target corpus"
    else
        echo "FAIL: unmodified helper fails the $target corpus:"; tail -20 "$WORK/clean-$target.log"; failed=1
    fi
done
exit "$failed"
