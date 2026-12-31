# hapaneld-helper — root helper daemon for sandbox-walled panels

A tiny root daemon that gives ha-paneld a whitelisted, authenticated control surface for the things a sandboxed Android app can't reach itself: the RGB LED, screen-backlight power, hardware-button and GPIO instrumentation, display density / CPU governor / screencap / perf snapshots, and app reload/start/reboot. It began as an LED-only helper (the former `hapaneld-ledd`) and was **renamed `hapaneld-helper`** to match its broader role; the code is split by capability under [`src/`](#source-layout). The app installs and updates its bundled helper — see [Boot persistence](#boot-persistence-init-service).

## Why it exists

Panels expose their RGB LED one of two ways:

- **App-accessible char device** (e.g. rk3576 `/dev/ledjni`, world-rwx, SELinux `device` label). ha-paneld drives these **directly** from its own NDK — no helper, no root.
- **Root-only sysfs** (e.g. Tuya TPA10 `/sys/class/leds/avs-pwm-led/avsux_animation`, SELinux `sysfs_lights`, `system:system`). A normal Android app (`untrusted_app` domain) **cannot** write this node, and **cannot** exec `su` to escalate. On these panels the RGB capability lives behind the Android lights HAL / vendor system service and is reachable only by system/root code.

For the second class, `hapaneld-helper` runs **outside the app sandbox** in a root domain that *can* write the node, and exposes a minimal command surface on an **abstract-namespace UNIX socket** (`@hapaneld-helper`). ha-paneld connects to it and asks for colours. The app stays a single uniform API; the privilege is isolated here. The socket is authenticated by peer uid (see [Safety](#safety)), so no other app on the panel can reach it — unlike the earlier loopback-TCP listener.

## Protocol

Newline-terminated ASCII on the abstract UNIX socket `@hapaneld-helper`. Ordinary commands may share a persistent connection. Recovery operations are terminal: `VERSION` and `BUILDID` may precede one operation, then the connection closes after its reply. `SHELL` carries an exact byte-counted program immediately after its header.

| Command | Effect | Reply |
| --- | --- | --- |
| `VERSION` | read the helper identity without touching hardware | `HELPER version=1.26.0 proto=1.26` / `ERR` when arguments are supplied |
| `BUILDID` | read the compiled helper binary build SHA-256 identity without touching hardware | `BUILDID <64-hex>` / `ERR` when arguments are supplied |
| `RGB <r> <g> <b>` | set LED colour (strict canonical decimal 0..255 each, no extra arguments) | `OK` / `ERR` |
| `OFF` | LED off | `OK` / `ERR` |
| `BTN <0..255>` | button-backlight brightness (strict canonical decimal 0..255) | `OK` / `ERR` |
| `LEDPROBE` | which RGB-LED backend this panel has (so the app gates the LED entity on a reachable node) | `ledjni` / `sysfs` / `none` |
| `LED <node> <payload>` | write one bounded printable non-space ASCII payload (1..16 bytes, newline-terminated) to a direct regular attribute file under `/sys/class/leds/<device>/<attribute>`, refusing traversal, symlinks (`O_NOFOLLOW`), and non-channel/hazard attributes (`uevent`, `trigger`, `avsux_select`, `custom_animation`, etc.) (protocol 1.26) | `OK` / `ERR` |
| `LEDCHECK <node>` | read-only presence check for one direct regular attribute file under `/sys/class/leds/<device>/<attribute>` under the same path and `O_NOFOLLOW` rules as `LED` (protocol 1.26) | `OK` / `ERR` |
| `SCREEN ON` / `SCREEN OFF` | screen backlight power (`bl_power` 0/4; exact `ON` or `OFF` only) | `OK` / `ERR` |
| `KEYEVENT SLEEP` / `KEYEVENT WAKEUP` | Android screen power for panels with no `/sys/class/backlight` device, by injecting the named key. Named keys only — there is no numeric form, so no caller or profile can select another keycode. `input` is an app_process wrapper and can wedge instead of failing, so the injection runs under a deadline; at it, the wrapper's whole process group is killed and reaped rather than holding the connection | `OK` (the request ran) / `ERR` |
| `BLPOWER` | read physical screen-backlight power (`bl_power`) | `0`–`4` / `ERR` |
| `BLREAD` | read effective and maximum backlight brightness | `<actual> <max>` / `ERR` |
| `BLSET <n>` | set hardware backlight brightness (strict canonical decimal 0..1000000, clamped to hardware maximum) | `OK` / `ERR` |
| `SCREENCAP` | capture the screen as PNG | raw PNG bytes, then EOF |
| `LOGCATCAPS` | probe the authenticated full-system log stream; older helpers return `ERR` | `LOGCATCAPS 1` / `ERR` for arguments |
| `LOGCAT` | follow all Android log buffers from the current time using fixed `logcat -b all -T 1 -v long -v epoch` arguments; the client closes the socket to stop the stream | `OK`, then raw long-format lines including blank entry separators / `ERR` for arguments or start failure |
| `LOGCATDUMP <n>` | one bounded backlog of the last `n` (1–1000) entries from all Android log buffers using fixed `logcat -b all -v long -v epoch -v printable -d -t <n>` arguments; no other argument is accepted. The child runs under a 3 s deadline and is killed and reaped at it, and output stops at 256 KiB, so the last entry may be cut. Protocol 1.4 and later | `OK`, then raw long-format lines, then EOF / `ERR` for a missing, out-of-range or malformed count or start failure |
| `RELOAD <pkg>` | force-stop + relaunch an app (dashboard reload); serialized with supported Companion data transactions | `OK` / `ERR` / `BUSY` |
| `START <pkg/cls>` | launch an activity by component (root, bypasses BAL limits); serialized with supported Companion data transactions | `OK` / `ERR` / `BUSY` |
| `SETHOME <pkg/cls>` | set the default home (launcher) to a component — re-asserts the dashboard app as home after a HOME-app install clears it | `OK` / `ERR` |
| `OVERLAY <pkg> [mode]` | read or set the package's `SYSTEM_ALERT_WINDOW` app-op; omit `mode` to query, or use `allow`, `deny`, `ignore`, `default`, or `foreground` to restore an exact prior state | `MODE=<mode>` / `OK` / `ERR` |
| `APPSTATE <pkg>` | app-watchdog probe: is the package alive and focused? (`pidof` + focused window) | `FG` / `BG` / `DEAD` / `ERR` |
| `STOP <pkg>` | force-stop a non-critical package (`am force-stop`); serialized with supported Companion transactions | `OK` / `ERR` / `BUSY` |
| `DISABLE <pkg>` | disable a non-critical package (`pm disable-user --user 0`) | `OK` / `ERR` |
| `ENABLE <pkg>` | re-enable a package (`pm enable`) | `OK` / `ERR` |
| `INSTALL <path>` | retired pathname-based install verb kept as a fail-closed compatibility stub (never opens a caller pathname; use `INSTALLSTREAM2` / `INSTALLSTREAMUPGRADE2`) | `ERR` |
| `INSTALLSTREAM <bytes>` / `INSTALLSTREAMUPGRADE <bytes>` | legacy byte-counted APK stream install (same embedded DEX verifier as `INSTALLSTREAM2`, generic `ERR` on PackageManager failure) | `READY`, then `OK` / `FAIL APK_REJECTED` / `FAIL VERIFY_UNAVAILABLE` / `ERR` / `BUSY` / `STREAMERR` |
| `INSTALLSTREAM2 <bytes>` / `INSTALLSTREAMUPGRADE2 <bytes>` | stage one byte-counted APK, verify its package and v2/v3 signature, then invoke PackageManager once. The upgrade-only form omits the downgrade flag (protocol 1.19) | `READY`, then send the declared payload and half-close the socket. Replies are `OK`, a fixed `FAIL <reason>`, or EOF if the result is uncertain. Before upload, the helper can reply `BUSY`, `STREAMERR` for an invalid declaration, or `FAIL <reason>`. |
| `INSTALLGC <path>` | record a cancellation tombstone for a staged install file under the daemon's install lock before the app unlinks it | `OK` / `ERR` / `BUSY` |
| `COMPANIONCAPS` | exact Companion data-protocol compatibility probe | `COMPANIONCAPS 1 BACKUP RESTORE STATUS JOURNAL` |
| `COMPANIONSTATUS` | report whether the daemon-wide Companion transaction lane is available | `IDLE` / `BUSY` |
| `COMPANIONBACKUP <pkg> [HOLD]` | recover any interrupted transaction, force-stop a supported HA Companion package, descriptor-open and validate its fixed login files, stream a bounded raw snapshot including optional DB WAL/SHM, then relaunch only from a proven-safe state (`HOLD` leaves Companion stopped until the caller restores) | `BACKUP <count> <bytes>` + framed `FILE <relative> <bytes>` payloads + `DONE [RELAUNCH_ERR]`, or `BUSY` / `ERR [RELAUNCH_ERR]` |
| `COMPANIONRESTORE <pkg> <db-bytes\|-> <session-bytes\|-> <integration-bytes\|-> [EXPECT <sha256\|-> <sha256\|->]` | receive the fixed restore set into root-owned staging (optionally checking expected SHA-256 digests), recover any interrupted transaction, force-stop, replace the allowlisted files through descriptor-relative staging/rename with durable rollback/commit markers, remove stale DB WAL/SHM, then relaunch only after commit or confirmed rollback | `READY`, then `OK` / `COMMITTED RELAUNCH_ERR` / `ROLLED_BACK [RELAUNCH_ERR]` / `ROLLBACK_FAILED RELAUNCH_SUPPRESSED`; `BUSY` / `STREAMERR` before upload |
| `GUARDCAPS` | advertise Guard database maintenance and self-replacement capabilities | `GUARDCAPS <version> ...` / `ERR` |
| `GUARDSELF` | report the authenticated app's current installed APK path, SHA-256, and version metadata | `GUARDSELF ...` / `ERR` |
| `GUARDPREPARE <fields...>` | start a bounded Guard maintenance transaction draft with pinned boot, build, schema, and deadline parameters | `OK` / `ERR <reason>` |
| `GUARDDEFINE <fields...>` | declare an expected Guard staged artifact (slot, kind, size, SHA-256, and version bounds) for the active draft | `OK` / `ERR <reason>` |
| `GUARDSTREAM <tx> <seq> <slot> <bytes> <sha256>` | stream a byte-counted Guard artifact payload into root-owned staging on a dedicated terminal connection | `READY`, then `OK` / `ERR <reason>` |
| `GUARDACTION <tx> <seq> <action>` | execute a Guard state transition (`CAPTURE_BASELINE`, `WITHHOLD_PREMIGRATE`, `RESTORE_PREMIGRATE`, `FINALIZE`) | `OK` / `ERR <reason>` |
| `GUARDHEALTH <fields...>` | submit a Guard post-install health attestation from the running panel app | `OK` / `ERR <reason>` |
| `GUARDREFUSAL <fields...>` | record an app-side Guard refusal reason and trigger rollback/cleanup | `OK` / `ERR <reason>` |
| `GUARDSTATUS` | read the current Guard transaction/manifest/journal summary without mutating state | `GUARDSTATUS ...` / `ERR` |
| `GUARDEVIDENCE <tx>` | read bounded Guard transaction diagnostic evidence for a transaction id | `GUARDEVIDENCE ...` / `ERR` |
| `GUARDCANCEL <tx> <seq>` | cancel an active Guard draft and clean staged artifacts | `OK` / `ERR <reason>` |
| `GUARDRETIRE <APP\|TERMINAL> <fields...>` | retire a superseded helper image (app-lease replacement handshake or terminal uninstall cleanup) | `OK` / `ERR <reason>` |
| `INPUTV2` | advertise truthful initial evdev open/grab acknowledgement semantics; older helpers return their normal unknown-verb `ERR` | `OK` |
| `INPUTV3` | advertise reader-owned evdev descriptor lifecycle and `WATCHRESET` support | `OK` / `ERR` when arguments are supplied |
| `WATCHRESET` | clear the evdev watch table before reconfiguring button watches (refused while any subscriber is active) | `OK` / `ERR` |
| `WATCH <evdev> <0\|1>` | open a `/dev/input/eventN` node; `1` requires `EVIOCGRAB` (suppress the default Android action). Idempotent only for the same node and grab policy | `OK` only after the initial open, requested grab, and reader start succeed; otherwise `ERR` |
| `SUBSCRIBE` | acquire requested grabs and stream async `KEY <code> <value>` / `SW <code> <value>` lines from every `WATCH`ed node until disconnect | `OK` only after required grabs are active; `ERR` on grab failure or subscriber overflow |
| `GPIOV1` | advertise the generic GPIO watch/stream contract; older helpers return their normal unknown-verb `ERR` | `OK` / `ERR` when arguments are supplied |
| `GPIORESET` | clear the GPIO watch table before configuring a new sensor runtime; independent of evdev `WATCHRESET` | `OK`, or `ERR` while any GPIO subscriber is active / when arguments are supplied |
| `GPIOWATCH <n>` | hold and watch the already-exported `/sys/class/gpio/gpio<n>/value`, with `n` restricted to 0–65535 and at most eight distinct watches | `OK` only after the initial open/read and reader start succeed; otherwise `ERR` |
| `GPIOSUBSCRIBE` | stream current, changed, and unavailable GPIO status independently of evdev subscribers | `OK`, then `GPIO <n> <0\|1>` or `GPIOUNAVAILABLE <n>` records until disconnect; `ERR` on subscriber overflow / arguments |
| `DENSITY` / `DENSITY <80..640>\|reset` | get display density / set it (`wm density`, bounded 80..640 dpi or `reset`) | `PHYS=<n> OVER=<n\|->` / `ERR` (get) · `OK` / `ERR` (set) |
| `FONTSCALE` / `FONTSCALE <0.5..1.5>\|reset` | get system font scale / set it (`settings system font_scale`, bounded canonical decimal 0.5..1.5 or `reset`) | `SCALE=<n\|null>` / `ERR` (get) · `OK` / `ERR` (set) |
| `BOOTCHIME SILENCE` / `BOOTCHIME RESTORE <ring-spk> <ring> <notif> <ring-stream> <notif-stream>` | silence or restore Android ring/notification audio stream volumes around unattended reboots | `OK` / `ERR` |
| `GOVREAD CURRENT` / `GOVREAD AVAILABLE` | read the fixed cpu0 scaling governor / available governors directly, without subprocesses (protocol 1.5) | `GOVREAD <tokens>` / `ERR` |
| `GOV <name>` | set the CPU scaling governor on all cores | `OK` / `ERR` |
| `ZIGBEESTATE` | argument-free, fixed Sonoff gateway footprint and complete process observation (protocol 1.6) | ordered `ZIGBEESTATE 1` frame ending `END`, or `ERR` |
| `ZIGBEEHEALTH` | the same observation plus process start/jiffy samples, total CPU, bounded watchdog and network evidence (protocol 1.7) | ordered `ZIGBEEHEALTH 1` frame ending `END`, or `ERR` |
| `ZIGBEECRASHES` | no arguments (protocol 1.23). Count text tombstones for `/vendor/bin/siliconlabs_host/zgateway` killed by SIGABRT in the last 600 seconds. Read system-wide Android DropBox usage and capacity. | `ZIGBEECRASHES <aborts> <entries> <max>` (decimal counts, `-1` for unavailable tombstones and `-1 -1` for unavailable DropBox counts) or `ERR` for arguments |
| `ZIGBEEPROBE` | root-only observation diagnostic with no arguments (protocol 1.25) | `ZIGBEEPROBE 1 OK`, a fixed failure stage, or `ERR` |
| `ZIGBEESUPERVISE STATUS/RENEW/RELEASE/OFF` | read capability, renew the opted-in app lease, restore the stock guard, or disarm for router shutdown (protocol 1.25) | `ZIGBEESUPERVISE <UNSUPPORTED/READY/ACTIVE/IDLE/ERROR>` or `ERR` |
| `ZIGBEEROLE` | argument-free, one fixed local broker topic under a 3500 ms child deadline (protocol 1.8) | `ZIGBEEROLE <hex JSON bytes>` / `ERR` |
| `RELAYREAD <RELAY or ST_RELAY or STRELAY> <COUNT or 1..16>` | fixed relay class inventory/value (protocol 1.11) | `RELAYREAD <class> COUNT=<0..16 or ?>` / `RELAYREAD <class> RELAY=<n> VALUE=<0 or 1 or ?>` / `ERR` |
| `GPIOREAD <0..65535>` | fixed GPIO value and output preparation observation (protocol 1.12) | `GPIOREAD <pin> VALUE=<0 or 1 or ?> PREPARED=<0 or 1 or ?>` / `ERR` |
| `GFXINFO SELF` | fixed authenticated app cumulative HWUI counters (protocol 1.14) | `GFXINFO SINCE=<u64> TOTAL=<u32> JANKY=<u32>` / `ERR` |
| `COMPILE SELF` | run `cmd package compile -m speed-profile` on the authenticated app's own package, within 180 seconds; the package never comes from the request (protocol 1.24) | `OK` / `ERR` |
| `WEBVIEWFLAGS CLEAR` / `WEBVIEWFLAGS <k=v>...` | atomically write (`O_NOFOLLOW`, `0644`) or remove `/data/local/tmp/webview-command-line` for the authenticated app from the 4-field allowlist (`gpu_memory_mb` 64..256, `gpu_program_cache_kb` 4096..32768, `raster_mode` `auto` or `cpu`, `raster_threads` 1..2); never accepts free-form flags (protocol 1.25) | `OK` / `ERR` |
| `CDPSTATE` | argument-free fixed relay process/listener exposure observation (protocol 1.13) | `CDPSTATE PRESENT` / `CDPSTATE ABSENT` / `CDPSTATE UNKNOWN` / `ERR` |
| `ADBSTATE` | argument-free bounded fixed Android ADB properties and direct TCP listener inventory (protocol 1.10) | `PROPS=<0 or 1 or ?> LISTEN=<0 or 1 or ?>` / `ERR` |
| `ADBRECOVERYENSURE` | argument-free legacy readiness/bootstrap probe for the shared recovery owner (protocol 1.15) | `ADBRECOVERYENSURE READY` / `ADBRECOVERYENSURE UNAVAILABLE` / `ERR` for arguments |
| `STATUS` | read the shared recovery lease (protocol 1.16); a lifecycle without recovery custody names the check that refused it | `READY 1 <build-id> <managed> <hold> <security-unverified>` / `UNAVAILABLE <reason>` / `ERR` |
| `ARM <nonce>` / `BEAT <nonce>` / `RENEW <nonce>` | arm, beat, or extend (without reasserting adbd settings) the healthy-app recovery lease using a 64-character lowercase hexadecimal nonce (protocol 1.16+) | `OK` / `HELD` / `ERR` |
| `RECOVER <nonce>` | reopen network ADB and hold it open until a fresh compatible session (protocol 1.16) | `OK` / `ERR` |
| `SHELL <timeout-ms> <bytes>` | execute the following exact program bytes as root; timeout 1..180000 ms, program 1..65536 bytes with no NUL (protocol 1.16) | `RESULT <exit-code> <timeout-flag> <truncated-flag> <output-bytes>` then exact merged output bytes, at most 32768; `BUSY` / `ERR` |
| `WIFISTATUS` | argument-free bounded current Wi-Fi fields from fixed Android commands (protocol 1.9) | `SSID=<hex or -> RSSI=<dBm or ->` / `ERR` |
| `ZIGBEECONTAIN` | argument-free containment under one shared 8500 ms budget for Tuya TPA10 vendor holders, Sonoff `/vendor/bin/siliconlabs_host`, or stock Sonoff Termux bridge-cube; targets only allowlisted packages/processes and demotes a surviving gateway | `OK` / `PARTIAL` / `ERR` |
| `EZSPSTOP` | stop the native EZSP worker thread and release `/dev/ttyS5` idempotently (protocol 1.20+) | `OK` / `ERR` |
| `EZSPSTATUS` | passive non-blocking snapshot of the native EZSP router state (uses `lstat` + fail-closed `/proc` holder scan without opening `/dev/ttyS5` while stopped), network parameters (`pan`/`epan`), join outcome + `join_seq`, and ASH frame counters (protocol 1.21) | single-line `EZSPSTATUS state=… … pan=… epan=… join=… join_seq=… rx=… tx=… errors=…` / `ERR` |
| `STKI2C` | bounded read-only atomic `I2C_RDWR` read of Sensortek `STK3a5x` (`0x46`) or `STK3x3x` (`0x47`) regs `0x10..0x12` on `/dev/i2c-2` via `I2C_SLAVE_FORCE` after verifying reg `0x3E` (`PDT_ID`) matches a Sensortek `0x51..0x5F` chip before caching; never writes config registers or unbinds kernel drivers (protocol 1.21) | `ADDR=0x46 READY=1 RAW=<uint16>` / `ADDR=0x46 READY=0` / `ERR` |
| `EMMCSTAT` | argument-free bounded read-only JEDEC eMMC health (`/sys/block/mmcblk[0-9]/device/{name,manfid,life_time,pre_eol_info}`, `stat`) and `/proc/mounts`-resolved `/data` ext4 write counters (`/sys/fs/ext4/<dev>/{lifetime,session}_write_kbytes`) (protocol 1.22) | single-line `EMMCSTAT mmc=… name=… manfid=… life_time=… pre_eol=… data_dev=… fstype=… dirsync=… ext4_life_kb=… ext4_sess_kb=… mmc_wr_sec=…` / `ERR` |
| `PERFDUMP` / `PERFDUMP BRIDGE <uid>` | CPU/load/temp/gpu/process snapshot (for sandbox-walled apps); `BRIDGE <uid>` adds bounded Zigbee bridge process rows for that Termux uid | marker-delimited stream, then EOF |
| `CHT8305` | room temp/humidity from exact allowlisted input layouts (`temperature`/`humidity` or ZX-SMT156 `sun-ths`/`sun-hum`), coherent hwmon temp+humidity pair, or fixed S9E device-tree path | `T=<centi> H=<centi>` / `ERR` |
| `VI530X` | bounded Time-of-Flight proximity measurement from `/dev/vi530x` via fixed ioctl sequence (no exec) | `D=<mm> S=<status> C=<confidence>` / `ERR` |
| `REBOOT` / `REBOOT AWAIT` | reboot the panel through every mechanism in turn rather than trusting a zero exit status. Each mechanism gets a fixed window: it runs in its own process group under that window as a hard deadline, the whole group is killed and reaped if it has not returned by then (so a wrapper's forked worker dies with it), and any unused remainder is waited out, so a wedged actuator costs the same as a fast one and never blocks the mechanisms behind it. `REBOOT` accepts first and then goes down; `REBOOT AWAIT` answers only when the reboot demonstrably did not happen, so the client's EOF is the success signal | `OK` (then down) · `ERR` when every mechanism ran and the panel is still up, or the argument is not `AWAIT` |
| `GRANT <pkg> <capability>` | apply one grant from a fixed table to the app's own package: `NOTIFICATIONS`, `MICROPHONE`, `CAMERA` (runtime permissions, granted only when Android proves them denied and no flag records a decision: a denial flagged `USER_SET`, `USER_FIXED` or `POLICY_FIXED` is kept and answered `ERR`), `WRITESETTINGS`, `OVERLAY` (app-ops, set to allow only while unset or `default`; an explicit mode such as the owner's deny is kept and answered `ERR`), `BATTERY` (deviceidle whitelist, `cmd` with a `dumpsys` fallback), `ACCESSIBILITY` (append the panel service to the shared secure setting and enable accessibility, idempotently). No free-form permission, app-op or setting name is accepted, and no other package | `OK` / `ERR` |
| `PA_IDENTITY` | typed Panel Assistant identity read: model, serial, ABI, SDK, the helper's uid, `ro.secure`, `ro.debuggable` and `su` on the helper's PATH (protocol 1.17) | `OK <n>` + n bytes of `key=value` lines / `ERR <code>` |
| `PA_REPAIR <launch:0\|1> <secure_settings:0\|1>` | repair the app's grants Android proves missing and nobody decided: accessibility list (best-effort compare-and-set), the three app ops only while unset or `default` (an explicit mode such as the owner's deny is kept), notifications on SDK 33+, camera and microphone where the feature is listed (a denial flagged `USER_SET`, `USER_FIXED` or `POLICY_FIXED` is kept and reported `denied`), `WRITE_SECURE_SETTINGS` when requested; then readbacks and the vendor probe (protocol 1.17) | `OK <n>` + identity, `accessibility`, `accessibility_enabled`, `op.<OP>`, `notifications`, `camera`, `microphone`, `secure_settings`, `device`, `vendor` / `ERR <code>` |
| `PA_HOME <launch:0\|1> <repair\|deferred>` | the app's HOME policy, restore or claim; shell-path claims hold the `/system` lock without waiting and pass it to every HOME actuator; the chooser's Always button is pressed only when exactly one is shown under a title naming the app and every HOME candidate the package manager lists is the app or a preinstalled system package (protocol 1.17) | `OK <n>` + identity, `policy`, `chooser`, `home` / `ERR busy` / `ERR <code>` |
| `PA_ADMIN` | make the app's fixed receiver a device admin unless Android lists it (protocol 1.17) | `OK <n>` + identity, `admin=active\|unknown`, `home` / `ERR <code>` |
| `PA_VENDOR setup` | Meta Portal or Shelly vendor setup: write the restore record once (never over an existing one), then apply and read back (protocol 1.17) | `OK <n>` + identity, `device=meta\|shelly\|other`, per-key readbacks, `converged=0\|1` / `ERR <code>` |
| `PA_RESTORE vendor\|display` | put back what a vendor or display record holds, and forget the record once every value reads back (protocol 1.17) | `OK <n>` + identity, `result=restored\|unrestored\|none` / `ERR failed` for a refused record |
| `PA_OBSERVE move\|recovery` | read-only package, HOME and firmware observation, or boot id, uptime, HOME, Shelly pid and the app's stopped flag (protocol 1.17) | `OK <n>` + identity and the observation keys / `ERR <code>` |
| `PA_HANDBACK vendor\|component <pkg/class>` | hand HOME to the fixed Shelly splash or to a component that passes the HOME validator, read it back, then observe as `PA_OBSERVE move` (protocol 1.17) | `OK <n>` + identity, `handed=0\|1` and the move keys / `ERR home-unsafe` / `ERR <code>` |
| `PING` | liveness probe | `OK` |
| anything else | — | `ERR` |

Both install stream variants and their legacy forms use a dedicated connection. Send the header
and wait for `READY` before sending the payload. The helper closes the connection after the final
reply or admission refusal. If staging fails during upload, the helper drains the declared payload
with a bounded deadline so a client that writes before reading can receive the staging reason.

After staging, the helper launches its embedded DEX verifier from the existing root-owned staging
directory. Verification covers APK signature scheme v2 or v3 on the panel's SDK and the manifest
package/certificate pair from `app/src/main/java/io/panelassistant/android/util/InstallPins.java`,
which the app also compiles. Only the panel app, Companion minimal, and the two curated WebView
signers are admitted. An unapproved APK returns `FAIL APK_REJECTED`; a verifier launch or runtime
failure returns `FAIL VERIFY_UNAVAILABLE`. Both leave PackageManager untouched and remove the
staged APK. These two replies are also distinct on the legacy stream verbs. The verifier artifact
is generated from the pinned Android build-tools 36.0.0 `apksigner.jar` and embedded in the helper
ELF so the app process cannot replace its code or pins. `INSTALLSTREAMUPGRADE` and
`INSTALLSTREAMUPGRADE2` reject downgrades through PackageManager. The non-upgrade verbs use
`-d` only when the verifier accepted the pinned Companion package, for its restore route.

The reasoned install verbs return `NO_SPACE` for staging or PackageManager storage exhaustion,
`STAGING_FAILED` for other staging errors, and `UPLOAD_FAILED` for an incomplete or malformed
payload. A completed PackageManager command can report `SIGNATURE_MISMATCH`, `VERSION_DOWNGRADE`,
`INVALID_APK`, or the generic `PM_FAILED`. Its raw output stays local. The original
`INSTALLSTREAM` and `INSTALLSTREAMUPGRADE` retain their earlier generic error replies apart from
the two verifier results above.

`ADBRECOVERYENSURE` accepts no paths, build IDs or commands. A merged helper proves its shared compatibility endpoint instead of starting a competing lease owner. The fixed secondary executable and `--adb-recovery` entry remain for older bootstrap callers. When no main helper is running, a verified secondary executable can start the merged service; an occupied incompatible main socket is refused. This secondary bootstrap does not acquire canonical Guard replacement authority. The command does not arm or renew a lease.

Recovery framing has an absolute two-second admission/body deadline from the first header byte. Once the recovery verb is recognized, a stalled header read uses the remaining deadline. An incomplete prefix that could still become an ordinary command keeps the ordinary idle policy; completing it after two seconds cannot admit recovery. Recovery headers must contain printable ASCII, end with LF, and be shorter than 160 bytes before LF. CR, NUL, control bytes, extra arguments and oversized headers are rejected. Already-read payload bytes belong exclusively to the terminal operation, including binary bytes and ordinary-command-looking lines. Trailing bytes beyond the declared program are discarded when the connection closes. Ordinary CR/LF command and subscriber behavior is unchanged.

The main lifecycle parent owns one recovery lease, an independent guardian and up to four shell executors. Its ordinary socket worker hands authenticated descriptors and bounded request bytes to that parent; the parent rechecks the real peer credentials. The compatibility recovery listener shares that same lease. Worker loss restores ADB before restart; replacement drains recovery custody before executing the new helper image. Clients admit protocol 1.16 and the exact bundled build ID on the same connection before sending recovery commands. An unchanged older client that pins a different helper build is incompatible even if its legacy socket still exists.

`GOVREAD` accepts exactly `CURRENT` or `AVAILABLE`, with no extra arguments. It reads only
`/sys/devices/system/cpu/cpu0/cpufreq/scaling_governor` or `scaling_available_governors` in the same
directory. Each returned token matches `[A-Za-z0-9_.-]{1,63}`; `CURRENT` requires exactly one token,
and `AVAILABLE` requires one or more in their original order. Spaces, tabs, CR and LF are normalized
to single spaces between tokens. The reply has one trailing newline. Empty input, other control bytes,
NUL, invalid tokens, open/read failure, or raw input reaching the 4096-byte overflow probe returns
`ERR`; at most 4095 raw bytes can succeed. There is no subprocess fallback. The broader read grammar
does not change the governor writer's allowlist.

`WIFISTATUS` executes only `/system/bin/cmd wifi status`, with `/system/bin/dumpsys wifi`
as a fallback after a complete nonzero exit. Both share one 2000 ms monotonic budget and a
128 KiB complete-capture bound per attempt (at most 256 KiB read across both attempts, with one
reused buffer and only the selected capture parsed). Timeout, overflow, I/O failure and embedded NUL never trigger
fallback; nonzero primary output is discarded, while failure prefixes in the selected successful
capture return `ERR`. Only one recognized current `WifiInfo:` or `mWifiInfo` record is admitted;
historical RSSI and the connection banner cannot supply fields. Multiple records are ambiguous.
The ordered reply is `SSID=<lowercase hex or -> RSSI=<-126..0 or ->` followed by one newline,
at most 80 bytes. SSID and RSSI can independently be unavailable. SSIDs must be 1–32 bytes of
printable UTF-8; quoted commas are supported. Unknown SSIDs, ambiguous quoting, hex/unsupported
representations, controls, malformed UTF-8 and oversized SSIDs are unavailable. No raw dump,
BSSID or MAC address is returned. These formats follow Android's WifiShellCommand/WifiInfo;
no vendor-specific stdout format is assumed.

`STATUS` answers `UNAVAILABLE <reason>` when this lifecycle holds no recovery custody, and only for `STATUS`; every other recovery verb still answers `ERR`. The reason is one fixed code for the check that refused the latest attempt: `not_root`, `cgroup_unreadable`, `cgroup_unknown_domain` (a uid/pid service group in a hierarchy other than cgroup v2, memory or cpuacct), `cgroup_absent`, `init_unified_not_root`, `unified_group_foreign`, `unified_root_refused`, `init_memory_not_root`, `memory_group_foreign`, `memory_root_refused`, `init_cpuacct_not_root`, `cpuacct_group_foreign`, `cpuacct_root_refused`, `cgroup_move_ineffective`, `session_refused`, `socket_failed`, `directory_unavailable`, `directory_refused`, `startup_stale`, `retiring_unreadable`, `retiring_undrained`, `bind_failed`, `incumbent_current` (a same-build owner already serves recovery), `incumbent_refused`, `custody_lock_held`, `custody_lock_refused`, `listen_failed`, `lease_map_failed`, `guardian_failed` or `channel_failed`, and `starting` before the first attempt. Custody is retried for the process's life; a changed code reaches the running socket worker through a shared slot, so `STATUS` follows it without dropping the worker's clients. A helper started through Magisk's `su` begins in `/dev/memcg/apps`, the parent of init's per-app groups, which init never kills; like an Android `uid_N/pid_N` group it is left for the proved memcg root. Without a per-app memcg (Android 8.1 kernels without one, Android 11 boards that are not low-RAM) Android kills these groups through cpuacct, so a `uid_N/pid_N` group there is left for the proved `/acct` root; on cgroup v2 the same groups may sit under `/system` or `/apps` (Android 15 and later). A helper that already leads its own process group, where `setsid()` refuses, is outside every other process's group kill, and ignores `SIGHUP` instead. A retried `--adb-recovery` that finds this exact build serving without custody reuses it (exit 0) rather than exiting at once; one that finds another build executing the recovery launch image (or its displaced stage image) replaces it and starts in its place. When that incumbent holds custody (`READY`), bootstrap runs `RECOVER`, proves network ADB is open, records `.replacement-retiring`, signals only the proved owner and waits for every process of that image (including its guardian) to drain. When that incumbent holds no custody (`UNAVAILABLE` or pre-1.0.9 `ERR`), bootstrap first takes `.lease-owner.lock` to prove no custody is held and fence its retry, signals only the proved owner, and starts only when no process of that image remains. It never ends the app's installed helper outside the recovery launch image or an incumbent whose custody or recovery check fails.

`ZIGBEESTATE`, `ZIGBEEHEALTH` and `ZIGBEEROLE` accept no arguments. Paths are fixed to
`/vendor/bin/siliconlabs_host`, `/data/vendor/siliconlabs_host` and `/proc`; callers cannot select
another layout or target. A missing gateway directory alone never proves stopped: state and health
complete a bounded scan (at most 8192 numeric process entries), skip vanished entries, zombies and
kernel threads, and verify candidate executable inodes against the fixed gateway binary or platform
shell. An unreadable, malformed, oversized or ambiguous observation, duplicate exact process, or
symlinked/non-directory gateway tree returns `ERR`. No state or health read executes a subprocess.

The state frame contains these exact ordered lines after `ZIGBEESTATE 1`: `managed=`, `guard=`,
`run=`, `binary=`, `broker=`, `package_marker=`, `running=`, `guard_running=`, `package=`, then `END`.
Flags are `0` or `1`. Package is lowercase hex encoding at most 120 printable UTF-8 bytes (empty
allowed); the frame is at most 512 bytes. File flags describe regular, non-symlinked files; binary
and broker must also have an executable bit. Absence requires a complete process scan.

Health uses the same fields after `ZIGBEEHEALTH 1`, then `gateway_pid=`, `gateway_start=`,
`gateway_jiffies=`, `guard_pid=`, `guard_start=`, `guard_jiffies=`, `total_jiffies=`, `recursive=`,
`netinfo=`, and `END`. Process triplets are all canonical decimal values or all `-` when absent;
start time is Linux start ticks, and jiffies are user plus system ticks. Total CPU sums the first
eight aggregate counters (guest ticks are already included). Values fit signed 64-bit integers;
PIDs fit a positive signed 32-bit integer. `recursive` is a `0`/`1` flag for the exact legacy recursive
library-path assignment in a bounded 64 KiB guard script. `netinfo` is lowercase hex of at most 4096
opaque bytes, or `-` when unavailable. The authoritative canonical file wins; only an absent/empty
file permits the fixed gateway-log fallback (last 200 lines, bounded to 64 KiB per file). Nonregular,
unreadable or oversized canonical evidence stays unknown. The app retains JSON parsing and public
redaction; raw network evidence must never become public attributes. Health is at most 9216 bytes.

Role runs only `/vendor/bin/siliconlabs_host/mosquitto_sub` with fixed argv
`-h 127.0.0.1 -p 1883 -i hapaneld_zr -t zigbee/system/network-role/information -C 1 -W 3`.
Only this child receives `LD_LIBRARY_PATH=/vendor/bin/siliconlabs_host`; the daemon environment is
unchanged. A failed, empty, NUL-containing, oversized or timed-out result returns `ERR`, without a
shell or fallback. Success returns complete broker JSON as lowercase hex (at most 4096 raw bytes,
8204 wire bytes); the app validates JSON and the printable role. Every frame ends with a newline.

`ZIGBEESUPERVISE STATUS` reads eligibility and current ownership. Only the authenticated app can
send the other operations. `RENEW` starts supervision only on a qualified stock layout and the
same process must then renew before the 20-second lease expires. `READY` can indicate that takeover
is in progress. `RELEASE` restores stock supervision. `OFF` ends custody for deliberate router
shutdown. Repeat either until `IDLE` confirms custody has settled. A separate recovery process
handles lifecycle loss, and the lifecycle parent restores the stock guard if that process dies.
Unknown and provisional layouts report `UNSUPPORTED`. The native process fixture is excluded from
Android builds.

`VERSION` is the stable compatibility bootstrap. `version` is the helper release version and `proto` is the wire protocol version; clients accept the same protocol major and treat later minor versions as additive. Helpers from before this command return the ordinary unknown-command `ERR`, so the app verifies them with `PING` and reports them as reachable but compatibility-unverified. Run `hapaneld-helper --version` to print the same identity without initializing hardware or binding the socket.

`WATCH`/`SUBSCRIBE` instrument physical buttons the Android input pipeline doesn't deliver to a sandboxed app — e.g. the WF1589T power key (grabbed so it no longer sleeps the panel) and the TPA10 orange button (an `EV_SW` switch, not a key). The **app** chooses which validated profile node to watch and whether to grab it; the daemon streams raw events and the app decides what each means. The app first probes `INPUTV2`, requires each `WATCH` acknowledgement before subscribing, and treats an older helper's stream as usable but diagnostically unverified. A current daemon never degrades a requested exclusive grab into a non-exclusive reader, holds a grab only while at least one subscriber owns delivery, and releases it when the last subscriber disconnects. If a node disappears after setup, its reader retries until it can reopen and, where requested, re-establish the grab.

`GPIOV1`/`GPIORESET`/`GPIOWATCH`/`GPIOSUBSCRIBE` form a separate sensor domain, so a proximity reporter can reconnect and reconfigure without interrupting an existing evdev button subscription. The app supplies the GPIO number from its `DeviceProfile`; the daemon derives only the fixed legacy-sysfs `value` and `edge` paths and never exports a GPIO or changes its direction. It holds the `value` descriptor for the watch lifetime, configures `edge=both` when the kernel exposes a recognised edge attribute, waits on `poll(POLLPRI)`, and restores the prior edge setting on reset. When edge configuration is unavailable, it falls back to a fixed 500 ms sample interval on the same descriptor—there is no shell command or process per sample. Edge mode also rechecks every five seconds so a missed vendor-driver notification cannot leave state stale indefinitely. The first `GPIO <n> <0|1>` record after subscribing is the current binary value; later values are emitted only on change. If the held descriptor becomes unreadable, the helper emits one `GPIOUNAVAILABLE <n>` status before its bounded reopen loop; a recovered descriptor emits its current value and restores availability. As with the evdev stream, a hardware/status event can race ahead of the subscription `OK`, so clients accept valid records during that handshake.

`SCREEN OFF` powers the display backlight down at the hardware level (true off) while leaving the device Awake — no keyguard, so it wakes without a PIN. This is why a panel with a device PIN needs the daemon for screen-off: a sandboxed app can only dim Settings brightness (clamped to a minimum on many panels) and `lockNow()` would force the keyguard.

## Safety

- **Peer-uid authentication.** The transport is an abstract-namespace UNIX socket, so the daemon reads the connecting process's credentials (`SO_PEERCRED`) and accepts **only** ha-paneld's current live uid plus root. ADB operators use a root shell; generic Android shell uid 2000 is rejected because Shizuku also runs authorized applications under that identity. The app's uid is resolved live by `stat`-ing `/data/data/io.panelassistant.android`, because it changes on every reinstall. Every other local app is rejected and the connection closed before a single command runs. (The earlier `127.0.0.1:8889` TCP listener had no auth — any app with `INTERNET` could `REBOOT`/`SCREENCAP` it.)
- **Bounded parsing.** Commands split across reads still parse; ordinary overlong lines are discarded through their delimiter, while an oversized recovery header closes the connection. Unknown verbs return `ERR`. Recovery payload bytes are never dispatched as ordinary commands.
- **Fixed Zigbee containment.** `ZIGBEECONTAIN` accepts no arguments and admits only the exact Sonoff vendor-native directory. It does not use broad process-name matching or accept a caller-selected path.
- **Resource limits.** Concurrent connections are capped, and an idle connection is dropped after a timeout — except long-lived `SUBSCRIBE`/`GPIOSUBSCRIBE` streams, which are meant to sit idle reading events. Evdev and GPIO each have fixed eight-watch and eight-subscriber registries, while the global 16-connection cap remains the outer bound. GPIO fallback sampling has fixed 500 ms and two-second reopen intervals, so unavailable or non-edge hardware cannot create a busy loop or a process storm.
- **Bounded GPIO mutation.** `GPIOWATCH` accepts only a decimal number from 0 to 65535. It derives fixed `/sys/class/gpio/gpio<n>/value` and `edge` paths, writes only the recognised `edge` attribute to request `both`, and restores its prior recognised value on reset. It never writes GPIO `export`, `unexport`, `direction`, or `value`.
- **Descriptor-anchored Companion files.** Backup and restore accept only the full/minimal HA Companion package names and the fixed login-file set; no caller pathname reaches the filesystem. Package, parent and file components are opened relative to trusted directory descriptors with `O_NOFOLLOW`, and live files must be app-owned, regular, single-link inodes within strict per-file and aggregate bounds. Restore uploads first enter a root-owned compartment, then a single helper-owned transaction stages replacement inodes, preserves owner and SELinux label, and fsyncs a fixed-format prepared marker before moving old live files. Old-to-rollback renames are directory-fsynced before new live files are installed; a separately named committed marker is atomically renamed and fsynced before rollback cleanup. After a daemon or power interruption, the next Companion data command rolls a prepared transaction back or finishes a committed transaction, and unexplained rollback artifacts fail closed rather than being deleted. Supported Companion `START`/`RELOAD` requests return `BUSY` while the mutex is held and while any durable marker or unexplained rollback remains after a daemon restart.
- **Typed Panel Assistant commands.** The `PA_` verbs answer only the app's own uid; a root shell gets `ERR caller`, and the target package always comes from the authenticated caller, never the request. Requests are parsed with bounded fields and refuse an extra token; no request byte reaches argv unless it equals an entry of `src/pa_allowlist.h` or passes the strict component check and the one HOME validator (critical packages, either app id, `android/*` and `com.android.settings/*` are refused, and the package must be installed). Android tools run as fixed argv without a shell, under one deadline per command (60 s for `PA_HOME`). Panel output is parsed in C and only bounded words, integers or table entries reach the reply, whose values are printable ASCII without `=` and at most 255 bytes. Restore records are opened with `O_NOFOLLOW` and checked on the descriptor (regular file, one link, owner root or shell, at most 512 bytes, known keys only); a new record is written to a fresh `.part` and linked into place without replacing an existing one. The chooser window dump goes to a root-only directory under `/data/local`, never `/data/local/tmp`. Error codes: `caller`, `args`, `deadline`, `busy`, `absent` (`PA_REPAIR`: the app is not installed), `critical`, `home-unsafe`, `failed`; `critical` is reserved and not emitted by the current verbs.
- **Administrative shell exception.** `SHELL` executes caller-supplied programs as root. Kernel peer-uid admission and app-side maintenance approval govern this operation; it is not a fixed-command grammar or a restricted shell. Deadlines, output caps and process-group cleanup bound execution, not the program's privileges.
- The fixed commands that shell out (`RELOAD`, `START`, `REBOOT` via `am`/`svc`) sanitise their argument against a strict char-whitelist; the LED/backlight writes touch **only** the whitelisted nodes (`avs-pwm-led/avsux_animation`, `button-backlight/brightness`).

> [!CAUTION]
> The daemon never writes `avs-pwm-led/avsux_select` or `custom_animation`. Those are firmware-backed and **reliably reboot the TPA10**.

A set colour **holds** until the next command (no auto-revert); `OFF` writes black. Handing the LED back to the vendor's idle animation currently requires a reboot.

## Extending the helper (contributor guide)

ha-paneld's per-panel facts live in versioned **runtime YAML profiles** on the app side. A new panel that can use existing compiled mechanisms should need only one YAML profile; a genuinely new mechanism still requires a reviewed core driver. The daemon honours the same boundary: it remains **panel-blind**, exposing generic, parameterised primitives while validated profile data selects a compiled mechanism and its bounded targets.

How well each capability meets that today:

| Capability | Where panel specifics live | New-panel change |
| --- | --- | --- |
| **Buttons** (`WATCH`/`SUBSCRIBE`) | the app passes the evdev node + grab flag from its profile; daemon streams raw events | **profile only** — no daemon change |
| **GPIO inputs** (`GPIOWATCH`/`GPIOSUBSCRIBE`) | the app passes a bounded GPIO number from its profile; daemon derives fixed sysfs paths and streams binary values | **profile only** — no daemon change |
| **Screen** (`SCREEN`, `KEYEVENT`) | daemon auto-discovers `/sys/class/backlight`; `KEYEVENT` covers panels that have no backlight class at all | **profile only** — the app picks the route from `hardware.screen_off` |
| **Reboot / reload / start** | generic `am`/`svc` | **none** |
| **LED** (`LED`/`LEDCHECK`, legacy `RGB`/`OFF`/`BTN`) | for `/sys/class/leds/` nodes, the app passes the node path + bounded payload from its profile (`LED`/`LEDCHECK`); legacy `RGB`/`OFF`/`BTN` remain for the TPA10 `avsux` animation format | **profile only** for `/sys/class/leds/` nodes; core change only for a new non-sysfs protocol |

> [!NOTE]
> **Buttons and generic LED writes are the reference pattern.** `WATCH` takes `/dev/input/` targets as a parameter from the profile, and `LED`/`LEDCHECK` take `/sys/class/leds/<device>/<attribute>` targets with bounded payloads and a forbidden-attribute blocklist. A new panel with an unusual physical button or root-only LED class node needs **zero** daemon edits — just a validated profile entry. New capabilities should copy this shape.

### Legacy LED seam (`RGB`/`OFF`/`BTN`)

`LED` and `LEDCHECK` (protocol 1.26+) parameterise root-only LED access under `/sys/class/leds/<device>/<attribute>`, rejecting symlinks, traversal, non-regular files, and kernel metadata / firmware-trigger attributes (including `avsux_select` and `custom_animation`). The legacy `RGB`/`OFF`/`BTN` verbs remain for the TPA10 `avsux` `HOLD_MS:RRGGBB` animation format and its dedicated `LEDPROBE`.

### Adding a new device class (i2c, IR, haptics, …)

The daemon is the right home for any capability that needs **root or system privilege a sandboxed app can't reach** — e.g. an i2c sensor whose sysfs is `system`-owned, an IR blaster `/dev` node, a PWM/haptic. The extension recipe:

1. Add a small, self-contained handler in the module that owns the capability (a new `src/<name>.c` for a new device class), then **register the verb** with one `COMMAND(VERB, cmd_...)` row in `src/commands.def`. That's the whole wiring — `dispatch()` matches the verb *exactly* and hands your handler the argument string.
2. **Take the target as a parameter** from the app (don't hardcode a panel's path), and **whitelist it by class prefix** — the way `WATCH` restricts to `/dev/input/` and `LED`/`LEDCHECK` restrict to `/sys/class/leds/`. For a reader (i2c/sensor), stream values to `SUBSCRIBE`rs using the existing async-line mechanism in `src/input.c`.
3. Keep the safety model intact: the peer-uid auth gates the whole socket, but still bound every buffer, validate/clamp inputs (the `src/util.c` validators), width-bound every `sscanf`, pass request-derived values only through structural `sysexec_*_argv()` calls or direct filesystem operations, and never write firmware-backed nodes (see the CAUTION above). Fixed-command shell programs are reserved for audited argument-free constants; the administrative `SHELL` operation in `adb_recovery.c` is the explicit exception.
4. Publish the matching HA entity from the app per `DeviceProfile` capability — the daemon stays the privileged mechanism, the profile stays the policy.

A genuinely new *primitive* is the one acceptable reason to change the core daemon; per-panel *selection* of existing primitives must stay in the `DeviceProfile`. That boundary keeps a unique panel's contribution to a single profile file wherever the underlying primitive already exists.

### New-verb checklist

Every new or changed helper verb must satisfy all seven items before submission:

1. **Manifest and header:** register the verb in `src/commands.def` and declare its handler in its module header (or `src/dispatch.c`).
2. **Protocol documentation:** document the exact request grammar, argument bounds, and reply format in the Protocol table of `helper/README.md`.
3. **Strict input parsing:** parse every numeric argument with the shared strict parser in `src/util.c` (no raw `strtol`/`strtoul`/`sscanf("%d")`), reject missing, extra, NUL, or control bytes, and enforce explicit domain bounds.
4. **Failing-first unit tests:** add wire-level unit tests in `helper/test/` covering valid inputs, malformed/boundary arguments, and error replies.
5. **Fuzz corpus and coverage gate:** add reviewed syntax/variant seeds (or a no-argument declaration) in `helper/fuzz/seeds.py` — plus a dedicated fuzz target when parsing binary, device, or framed stream payloads — and verify `python3 helper/test/verb-coverage.py` passes with zero uncovered verbs.
6. **Rule checks:** verify `helper/fuzz/oracles.c` (single-line vs framed reply list, critical-package, shell, and device/target invariants) and run `bash helper/fuzz/oracle_proof.sh`.
7. **Protocol version and independent review:** bump `HAPANELD_HELPER_PROTOCOL_MINOR` in `src/version.h` for additive wire capabilities, and ensure an independent review covers the protocol bump before release.

## Source layout

The daemon is split by capability under `helper/src/` (the binary, `@hapaneld-helper` socket, and init service keep their historical names — only the source is modular):

| File | Responsibility |
| --- | --- |
| `main.c` | lifecycle parent, socket worker, abstract-socket bind, `SO_PEERCRED` peer-auth, connection cap |
| `adb_recovery.c` | shared recovery lease, guardian, compatibility listener and administrative shell executors |
| `identity.c` | the one table of app package ids, their data directories and the caller enum — read by peer-auth, the path and package validators, Guard, and the package-restricted verbs |
| `server.c` | the bounded line accumulator (`server_serve`) + idle timeout |
| `commands.def` / `dispatch.c` | the shared verb→handler manifest + exact-match `dispatch()` |
| `version.c` | stable helper and protocol identity exposed by `VERSION` and `--version` |
| `led.c` / `screen.c` / `input.c` / `gpio.c` | LED (sysfs + ledjni), backlight power, evdev buttons, held-descriptor GPIO streams |
| `sysctl.c` | density / governor read-back and control / reload / start / reboot / screencap privileged operations |
| `companion.c` | descriptor-anchored, bounded HA Companion backup/restore transaction |
| `perf.c` | `PERFDUMP` `/proc` snapshot |
| `zigbee.c` | bounded fixed-layout gateway state, health and role observations |
| `logcat.c` | bounded full-system log stream; sends complete entries only, with a drop record when entry or rate limits apply |
| `cht8305.c` | `CHT8305`-compatible room climate read from exact input names/axes (`EVIOCGABS`, no exec) |
| `pa_commands.c` / `pa_allowlist.h` | the typed Panel Assistant commands and the one helper-side table of values they may use, compared with `test/pa-typed-allowlist.json` by value |
| `util.c` | clamp, node IO, the argument validators, including the strict component and HOME target checks |
| `sysexec.c` | fixed-command execution, pipe, thread and reboot mechanisms; request values use absolute paths and argv |

Fixed-command tests swap `sysexec` for a stub. Recovery fixtures additionally isolate their own process and execution boundary; replacing `sysexec` alone does not prevent administrative shell execution.

## Build and test

```bash
./helper/build.sh        # cross-compile both ABIs at Android API 26 -> helper/dist/<abi>/hapaneld-helper

make -C helper           # host -Werror compile check (the same src/*.c set)
make -C helper test      # host-native unit tests (validators, clamp, /proc parser, dispatch, accumulator)
make -C helper fuzz      # bounded in-house ASan+UBSan smoke — see fuzz/README.md for its limits
```

Or compile by hand with any Android NDK: `*-clang -O2 -s -Ihelper/src -o hapaneld-helper helper/src/*.c`.

## Installation

The panel app installs and updates the helper bundled in its APK through `BundledHelperInstaller`. Install and update the app through Panel Assistant; the standalone shell installer is retired.

## Boot persistence (init service)

Every supported route executes `/data/local/hapaneld-helper --supervise`; system, vendor, and systemless storage contain boot registrations only. The app chooses the first verified registration route:

- A writable-system/userdebug panel receives the init registration in `/system/etc/init`.
- Otherwise, a writable vendor init directory receives the same registration in `/vendor/etc/init`.
- Otherwise, a read-only-system panel is accepted only when a supported Magisk, KernelSU, or APatch service runner is detected; it receives a `service.d` launcher under `/data/adb/service.d`.

The bundled executable retains `--adb-recovery` for compatibility bootstrap. The current app sends recovery and administrative shell requests through `@hapaneld-helper`; the temporary legacy recovery listener belongs to the same lifecycle owner and lease. Browser and HTTP callers cannot use this local authenticated transport.

Before managed network ADB closure, the lifecycle owner establishes a persistent positive boot fallback and an independently watched healthy-app lease. Closure stops adbd using runtime properties; the firmware's boot path restores the positive baseline, and a fresh compatible session reapplies closure. Expiry, app removal, socket-worker failure or recovery-owner failure restores network ADB. Explicit recovery holds it open until a later compatible session. The secondary executable's root-owned directory remains a compatibility bootstrap slot, distinct from canonical installation and Guard custody.

Guard DB maintenance requires physical approval for each exact request. Automatic recovery invalidates the app's durable security authority before reopening ADB. If allocating a fence fails, recovery retires the old authority without allocating a new file. If storage prevents every durable invalidation, emergency recovery still opens ADB and reports security as unverified; fresh live OFF proof remains mandatory before database maintenance can be admitted.

`ADBSTATE` returns exactly `PROPS=0 LISTEN=0\n` with each scalar independently `0`, `1`, or `?`
(17 bytes). Five supervised `/system/bin/getprop` children read only `service.adb.listen_addrs`,
`service.adb.tcp.port`, `persist.adb.tcp.port`, `service.adb.tls.port`, and
`persist.adb.tls_server.enable`, in that order, sharing a 2000 ms monotonic budget. Each capture
accepts at most 256 stdout bytes with an overflow probe; nonzero exit, timeout, I/O failure,
overflow, and embedded NUL are unknown. A complete successful empty value is inactive. Any
nonempty trimmed listen-address value is active; ports retain signed 32-bit decimal semantics
(1..65535 active, nonpositive inactive, malformed/overflow/greater values unknown); enable accepts
only `0` or `1`. A positive property wins unknown observations; otherwise every property must be
proven inactive. Fixed supervised commands preserve successful-empty versus failed reads; this
operation starts up to five children and does not use the ambiguous absent-property result of the
Bionic property API. There is no shell, `su`, caller-provided target, or settings mutation.

Listener observation directly reads only `/proc/net/tcp` and `/proc/net/tcp6`, each bounded to
128 KiB plus an overflow probe. Each table must have a complete recognized header and well-formed
rows; unreadable, nonregular, NUL, malformed, unterminated, or overflowing tables are unknown.
Port 5555 in LISTEN state counts at any local address, including loopback. A complete positive
table wins an unavailable other table; a negative requires both complete valid tables. A malformed
later row invalidates an earlier positive in the same table. This read-only parser is separate
from ADB recovery and does not change recovery actions.

`RELAYREAD` accepts only the exact class selectors `RELAY`, `ST_RELAY`, and `STRELAY`, mapped internally to `/sys/class/relay`, `/sys/class/st_relay`, and `/sys/class/strelay`. `COUNT` completes a bounded directory scan (at most 256 entries, including `.` and `..`) and counts consecutive names `relay1` through `relay16`, independently of their values. A missing class is known zero; failed, overflowing or incomplete scans are unknown. Seventeen consecutive names are unsupported and unknown. Gaps end the count. Numeric selectors are canonical decimal 1..16 and read the fixed `relayN` node directly. Both response forms echo the admitted selector and end in one newline.

`GPIOREAD` accepts only a canonical decimal pin 0..65535 and observes `/sys/class/gpio/gpioN/value` and `direction`. Values are independent of output preparation: `VALUE` accepts only trimmed `0` or `1`; `PREPARED` is one only when trimmed direction is `out` and the fixed value node passes `W_OK`. Direction `in` or an established missing/denied/read-only value node proves preparation zero. Otherwise malformed or unavailable direction/access evidence remains unknown. Value read failure does not erase independent preparation evidence; inability to open the GPIO directory for reading alone does not prove that its value node is unwritable. Each scalar must be a regular file, fully read within 64 raw bytes plus an overflow probe, contain no NUL, and match exactly after ASCII whitespace trimming. Replies are at most 64 bytes, echo the canonical pin, and terminate with one newline. Unknown fields use `?`.

`EMMCSTAT` takes no arguments and performs purely read-only bounded reads of `/sys/block/mmcblk[0-9]/device/{name,manfid,life_time,pre_eol_info}` (selecting the `mmcblk` device backing `/data` via direct partition or bounded `/sys/block/dm-*/slaves` walk, skipping unrelated SD cards when `/data` sits on UFS/`sd*` storage, and otherwise preferring a device with `life_time` while skipping `boot0`/`boot1`/`rpmb` pseudo-devices), `/sys/block/mmcblk[0-9]/stat` sector writes, and `/proc/mounts`-resolved `/data` filesystem type, `dirsync` flag, and `/sys/fs/ext4/<dev>/{lifetime_write_kbytes,session_write_kbytes}` for `dm-*`, `mmcblk*p*`, or `sd*` block devices. Unknown or inaccessible fields use `?`.

These observations follow legitimate kernel sysfs class/device symlinks. They never export GPIOs, write values or directions, configure edges, start watchers, or execute commands. Caller paths, arbitrary classes, noncanonical integers, and extra arguments are rejected with `ERR`.

`CDPSTATE` reads only fixed `/proc/PID/comm`, `/proc/net/tcp`, and `/proc/net/tcp6`. An exact complete `cdprelay` comm record or an independently complete valid TCP table with any local-address port9222 in LISTEN state proves `PRESENT`. `ABSENT` requires a complete negative process scan and complete valid negative tables; only IPv6 table open `ENOENT` is permitted as negative. Missing IPv4 or any other unavailable evidence remains `UNKNOWN` unless another complete observation proves presence. A malformed later row invalidates an earlier matching row in the same table. The existing ADB5555 observation retains its own stricter missing-table policy.

The process scan is limited to8192 total directory entries, including non-PID entries. Each comm file must be regular, complete within64rawbytes plus an overflow probe, NUL-free and newline-terminated. Only the exact complete bytes `cdprelay\n` count positive; other kernel-valid names may contain nonprintable bytes or embedded newlines. An unreadable or malformed live comm record makes absence unknown, but scanning continues so later independent process evidence can prove presence. Missing comm is skipped only after confirming its PID directory disappeared. Each TCP table is bounded at128KiB plus an overflow probe. Replies are exact newline-terminated records of at most17bytes. Extra arguments are rejected before observations. This is a non-atomic exposure observation, including arbitrary processes with the exact comm name; it does not authenticate an executable, filter zombies, run commands, or stop/start processes.


`GFXINFO SELF` derives the target package from the authenticated app identity table and executes only `/system/bin/dumpsys gfxinfo io.panelassistant.android`, without flags, under a two-second deadline and the fixed clean child environment. Root/operator and unauthenticated callers have no SELF package and receive `ERR`; caller packages, PIDs, reset/framestats flags, and extra arguments are rejected before capture. This intentionally runs one fixed platform command, with no shell or su fallback.

The capture must finish successfully, fit within 128 KiB plus an overflow probe, contain no NUL, and end in a newline. Exactly one ordered complete primary `Stats since:`, `Total frames rendered:`, and `Janky frames:` summary is accepted. Separately named legacy-jank and unrelated lines are ignored; missing, duplicated, malformed, or multiple-process summaries and failure lines produce `ERR`. Exactly one positive-PID process header must identify the fixed package. Decimal counters reject signs, leading zeros, overflow, and trailing garbage; epoch supports the full unsigned 64-bit range, counts the unsigned 32-bit range, and janky cannot exceed total. The AOSP two-decimal percentage presentation is checked for shape and omitted from the reply; older zero-frame `nan` presentations are conservatively unavailable. The canonical newline-terminated frame is at most 128 bytes. These are cumulative counters; this operation does not reset HWUI state or report interval percentiles.


`GUARDRETIRE APP_CAPS` returns `OK GUARDRETIRE 3 APP_PRESERVE` for ticketed retirement. An
authenticated caller can request `APP_TICKET <nonce> <incumbent-build>` and record the
exact nonce and ticket from `OK GUARDRETIRE 3 TICKET <nonce> <ticket>` before submitting
`APP_PRESERVE <nonce> <staged-sha> <staged-build> <ticket>`. Each identifier is 64 lowercase hex
digits. A worker holds at most one unused ticket. Admission consumes it and the replacement
journal governs the rest of the handoff. `APP_RECONCILE <nonce> <ticket> <incumbent-build>`
returns `OK GUARDRETIRE 3 FENCED <nonce> <ticket>` only when both replacement journals are
absent and the exact permit can no longer admit retirement. A restarted worker starts without
any tickets. Ticket issuance and reconciliation leave the ADB listener and lease unchanged.

`--reconcile-stale-replacement` is a fixed, root-only bootstrap command with no arguments.
It returns exactly `STALE_REPLACEMENT RECONCILED`, `STALE_REPLACEMENT NONE`, or
`STALE_REPLACEMENT HOLD`, followed by one newline; HOLD has nonzero exit status.
It acquires the shared helper transaction lock and exclusive Guard directory/owner custody.
Only a valid prior-boot REQUESTED/generation1 or GRANTED/generation2 journal with exact recorded
root:root0700 single-link old live and new staged binary identities can be retired. The Guard
namespace must contain only its owner lock and that journal; previous copies, temporary records,
active owners, malformed state, current-boot records, and later phases remain HOLD.
The command preserves both binaries, removes the journal last, and requires directory fsync before
reporting reconciliation. It never promotes or launches either binary and does not change normal
supervisor startup or same-boot lease recovery. An authenticated app bootstrap must run the exact
bundled helper from a separate verified recovery slot, preserving the transaction's staged file,
then recheck the ordinary install authority. File hashing is bounded to16MiB per recorded binary;
callers must bound the bootstrap process lifetime. This is recovery of interrupted helper
replacement, not authorization to discard Guard plans, settings, or database custody.
