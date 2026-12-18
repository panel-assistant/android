#!/usr/bin/env bash
# Copyright (c) Panel Assistant contributors
# SPDX-License-Identifier: Apache-2.0
#
# dump-android-firmware.sh — Read-only ADB firmware & hardware-probe dumper for Android panels & tablets
#
# Safety & privacy guarantees (auditable by design):
#   - Strictly READ-ONLY on the device: writes nothing to device storage, installs nothing, never reboots.
#   - NEVER reads or dumps /data, /sdcard, /storage, /cache, user apps, accounts, or device-unique /
#     DRM / factory-calibration partitions (userdata, idme, nvram, nvdata, proinfo, persist, frp,
#     dkb, kb, sec1, seccfg, security, vendor_storage, updatekey, misc, metadata).
#   - Automatically redacts serial numbers (ro.serialno/dsn/usid/imei/meid), MAC addresses, and
#     IP addresses from getprop and /proc/cmdline.
#   - Local-only by default: uploads NOTHING unless --upload-key or --upload-url is explicitly passed.
#   - Works with BOTH standard non-root ADB (uid=2000 shell) and rooted ADB (uid=0 or su).
#   - Runs on Linux, macOS, and Windows (Git Bash / WSL).
#
# One-liner usage (Linux / macOS / Windows Git Bash):
#   curl -fsSL https://panel-assistant.io/go/dump-firmware | bash -s -- --upload-key "<KEY>"
#
# Local-only usage (inspect the file yourself before sharing):
#   curl -fsSL -o dump-android-firmware.sh https://panel-assistant.io/go/dump-firmware
#   chmod +x dump-android-firmware.sh
#   ./dump-android-firmware.sh
#
# Direct S3/R2 pre-signed PUT URL usage (reusable until expiry if a run fails):
#   curl -fsSL https://panel-assistant.io/go/dump-firmware | bash -s -- --upload-url "<PRESIGNED_PUT_URL>"

# Prevent Git Bash / MSYS2 on Windows from rewriting Android paths like /system -> C:/Program Files/Git/system.
export MSYS_NO_PATHCONV=1
export MSYS2_ARG_CONV_EXCL="*"

set -euo pipefail

_PA_DUMP_WORK_DIR=""
cleanup() {
  if [ -n "${_PA_DUMP_WORK_DIR:-}" ]; then
    rm -rf -- "$_PA_DUMP_WORK_DIR"
  fi
}

# Wrap entire script in main() so a truncated `curl | bash` stream never partially executes.
main() {
  local MODE="full"
  local ADB_SERIAL=""
  local OUT_BASE="${PWD}"
  local INCLUDE_SUPER=0
  local SPLIT_MB=""
  local UPLOAD_KEY=""
  local UPLOAD_URL=""
  local RETRY_FILE=""
  local UPLOAD_ENDPOINT="${PA_FIRMWARE_UPLOAD_ENDPOINT:-https://upload.panel-assistant.io/v1/presign}"

  usage() {
    cat <<'EOF'
Usage: dump-android-firmware.sh [options]

Options:
  -s <serial>              ADB device serial or host:port (if multiple devices attached)
  -o <dir>                 Output directory on host (default: current directory)
  --lite                   Smaller dump (~100-250 MB): probes, props, etc/, framework/, HALs, WebView & core APKs
  --include-super          (Root only) Also dump raw super block partition (adds 3-5 GB)
  --upload-key <KEY>       Upload finished archive using a reusable Panel Assistant submission key
  --upload-url <URL>       Upload finished archive directly to a pre-signed S3/R2 PUT URL
  --retry-upload <FILE>    Upload an already-created local .tar without re-dumping the device
  --upload-endpoint <URL>  Override presign API endpoint (default: https://upload.panel-assistant.io/v1/presign)
  --split-mb <N>           Split local archive if larger than N MiB (default: 1900 for local WeTransfer; disabled for uploads)
  --no-split               Do not split final archive regardless of size
  -h, --help               Show this help

Examples:
  # Local dump only (nothing uploaded):
  ./dump-android-firmware.sh

  # Dump and upload with a reusable submission key:
  curl -fsSL https://panel-assistant.io/go/dump-firmware | bash -s -- --upload-key "PA-XXXX-XXXX"

  # Smaller dump for slow connections:
  curl -fsSL https://panel-assistant.io/go/dump-firmware | bash -s -- --lite --upload-key "PA-XXXX-XXXX"
EOF
  }

  while [ $# -gt 0 ]; do
    case "$1" in
      -s) ADB_SERIAL="${2:?missing value for -s}"; shift 2 ;;
      -o) OUT_BASE="${2:?missing value for -o}"; shift 2 ;;
      --lite) MODE="lite"; shift ;;
      --include-super) INCLUDE_SUPER=1; shift ;;
      --upload-key) UPLOAD_KEY="${2:?missing value for --upload-key}"; shift 2 ;;
      --upload-url) UPLOAD_URL="${2:?missing value for --upload-url}"; shift 2 ;;
      --retry-upload) RETRY_FILE="${2:?missing value for --retry-upload}"; shift 2 ;;
      --upload-endpoint) UPLOAD_ENDPOINT="${2:?missing value for --upload-endpoint}"; shift 2 ;;
      --split-mb) SPLIT_MB="${2:?missing value for --split-mb}"; shift 2 ;;
      --no-split) SPLIT_MB=0; shift ;;
      -h|--help) usage; exit 0 ;;
      *) echo "Unknown option: $1" >&2; usage >&2; exit 2 ;;
    esac
  done

  if [ -n "$UPLOAD_KEY" ] && [ -n "$UPLOAD_URL" ]; then
    echo "ERROR: Pass either --upload-key OR --upload-url, not both." >&2
    exit 2
  fi

  if [ -n "$RETRY_FILE" ]; then
    if [ ! -f "$RETRY_FILE" ]; then
      echo "ERROR: --retry-upload file not found: ${RETRY_FILE}" >&2
      exit 1
    fi
    if [ -z "$UPLOAD_KEY" ] && [ -z "$UPLOAD_URL" ]; then
      echo "ERROR: --retry-upload requires --upload-key or --upload-url." >&2
      exit 2
    fi
  fi

  # Default splitting: disabled when uploading directly to R2/S3 (5 GiB single PUT), 1900 MiB for local WeTransfer.
  if [ -z "$SPLIT_MB" ]; then
    if [ -n "$UPLOAD_KEY" ] || [ -n "$UPLOAD_URL" ]; then
      SPLIT_MB=0
    else
      SPLIT_MB=1900
    fi
  fi

  # Detect host OS so error messages give accurate instructions (especially on Windows / WSL).
  local HOST_UNAME HOST_ENV="linux"
  HOST_UNAME="$(uname -s 2>/dev/null || echo unknown)"
  case "$HOST_UNAME" in
    Darwin*) HOST_ENV="macos" ;;
    MINGW*|MSYS*|CYGWIN*) HOST_ENV="windows-gitbash" ;;
    Linux*)
      if grep -qiE 'microsoft|wsl' /proc/sys/kernel/osrelease 2>/dev/null; then
        HOST_ENV="wsl"
      fi
      ;;
  esac

  for cmd in tar awk sed base64 gzip; do
    if ! command -v "$cmd" >/dev/null 2>&1; then
      echo "ERROR: required command '$cmd' not found. Install it and retry." >&2
      exit 1
    fi
  done

  if [ -n "$UPLOAD_KEY" ] || [ -n "$UPLOAD_URL" ]; then
    if ! command -v curl >/dev/null 2>&1; then
      echo "ERROR: 'curl' is required when using --upload-key or --upload-url." >&2
      exit 1
    fi
  fi

  local SHA_CMD=""
  if command -v sha256sum >/dev/null 2>&1; then
    SHA_CMD="sha256sum"
  elif command -v shasum >/dev/null 2>&1; then
    SHA_CMD="shasum"
  else
    echo "ERROR: neither sha256sum nor shasum found." >&2
    exit 1
  fi

  sha256_run() {
    if [ "$SHA_CMD" = "sha256sum" ]; then
      sha256sum "$@"
    else
      shasum -a 256 "$@"
    fi
  }

  local FINAL_TAR FINAL_BYTES FINAL_MIB FINAL_SHA TAG_NAME

  if [ -n "$RETRY_FILE" ]; then
    FINAL_TAR="$RETRY_FILE"
    TAG_NAME="$(basename "$FINAL_TAR")"
    FINAL_BYTES="$(wc -c < "$FINAL_TAR" | tr -d ' ')"
    FINAL_MIB="$((FINAL_BYTES / 1048576))"
    FINAL_SHA="$(sha256_run "$FINAL_TAR" | awk '{print $1}')"
    echo "Retrying upload of existing archive:"
    echo "  File:   ${FINAL_TAR}"
    echo "  Size:   ${FINAL_MIB} MiB (${FINAL_BYTES} bytes)"
    echo "  SHA256: ${FINAL_SHA}"
  else
  # Locate adb (supports Windows adb.exe in Git Bash / WSL fallback).
  local ADB_BIN=""
  if command -v adb >/dev/null 2>&1; then
    ADB_BIN="adb"
  elif [ "$HOST_ENV" = "windows-gitbash" ] || [ "$HOST_ENV" = "wsl" ]; then
    if command -v adb.exe >/dev/null 2>&1; then
      ADB_BIN="adb.exe"
    fi
  fi

  if [ -z "$ADB_BIN" ]; then
    echo "ERROR: 'adb' not found in PATH." >&2
    case "$HOST_ENV" in
      windows-gitbash)
        cat >&2 <<'EOF'
On Windows (Git Bash):
  1. Install Android Platform-Tools:  winget install Google.PlatformTools
  2. Close and reopen Git Bash (or add platform-tools to PATH), then re-run this command.
  (Note: Do not run this script in cmd.exe or bare PowerShell; use Git Bash or WSL.)
EOF
        ;;
      wsl)
        cat >&2 <<'EOF'
On Windows WSL:
  Install adb in WSL:  sudo apt update && sudo apt install -y adb
  Note: USB devices in WSL require either Windows adb.exe on PATH, usbipd-win, or Network ADB (-s <IP>:5555).
EOF
        ;;
      macos)
        echo "On macOS:  brew install android-platform-tools" >&2
        ;;
      *)
        echo "On Linux:  sudo apt install -y adb   (or dnf/pacman equivalent)" >&2
        ;;
    esac
    exit 1
  fi

  local ADB=("$ADB_BIN")
  if [ -n "$ADB_SERIAL" ]; then
    ADB+=( -s "$ADB_SERIAL" )
  fi

  # 1. Verify exactly one target device is reachable and authorized.
  echo "[1/6] Checking ADB connection (host=${HOST_ENV}, adb=${ADB_BIN})..."
  if [ -z "$ADB_SERIAL" ]; then
    local devs=()
    local line
    while IFS= read -r line; do
      [ -n "$line" ] && devs+=("$line")
    done < <("$ADB_BIN" devices | tr -d '\r' | awk 'NR>1 && $2=="device" {print $1}')

    # WSL convenience fallback: if Linux adb sees 0 USB devices, try Windows adb.exe if present.
    if [ "${#devs[@]}" -eq 0 ] && [ "$HOST_ENV" = "wsl" ] && [ "$ADB_BIN" = "adb" ] && command -v adb.exe >/dev/null 2>&1; then
      while IFS= read -r line; do
        [ -n "$line" ] && devs+=("$line")
      done < <(adb.exe devices | tr -d '\r' | awk 'NR>1 && $2=="device" {print $1}')
      if [ "${#devs[@]}" -gt 0 ]; then
        ADB_BIN="adb.exe"
        echo "      Found USB device via Windows adb.exe."
      fi
    fi

    if [ "${#devs[@]}" -eq 0 ]; then
      echo "ERROR: No authorized ADB device found. Check USB/network ADB and any authorization prompt on the device." >&2
      if [ "$HOST_ENV" = "wsl" ]; then
        echo "WSL tip: USB devices belong to Windows unless attached with usbipd-win, or use Network ADB (-s <IP>:5555)." >&2
      fi
      "$ADB_BIN" devices >&2 || true
      exit 1
    elif [ "${#devs[@]}" -gt 1 ]; then
      echo "ERROR: Multiple ADB devices detected. Re-run with -s <serial>:" >&2
      printf '  %s\n' "${devs[@]}" >&2
      exit 1
    fi
    ADB=("$ADB_BIN" -s "${devs[0]}")
  fi

  "${ADB[@]}" get-state >/dev/null

  # Helper to run a read-only shell command and strip CRs from text output.
  adb_sh() {
    "${ADB[@]}" shell "$1" | tr -d '\r'
  }

  # Detect privilege level (strictly read-only; never restarts adbd or calls adb root).
  local ROOT_MODE="none"
  local UID_NOW
  UID_NOW="$(adb_sh 'id -u' 2>/dev/null || echo 2000)"
  if [ "$UID_NOW" = "0" ]; then
    ROOT_MODE="direct"
  elif [ "$(adb_sh 'su 0 id -u 2>/dev/null || true')" = "0" ]; then
    ROOT_MODE="su0"
  elif [ "$(adb_sh 'su -c "id -u" 2>/dev/null || true')" = "0" ]; then
    ROOT_MODE="suc"
  fi

  # Binary-safe remote execution via adb exec-out.
  # IMPORTANT: callers producing binary streams (tar/dd) MUST redirect stderr to /dev/null
  # inside the device command because adb exec-out merges remote stdout and stderr.
  adb_exec() {
    local cmd="$1"
    local b64
    case "$ROOT_MODE" in
      direct|none)
        "${ADB[@]}" exec-out "$cmd"
        ;;
      su0)
        b64="$(printf '%s\n' "$cmd" | base64 | tr -d '\n')"
        "${ADB[@]}" exec-out "echo '${b64}' | base64 -d | su 0 sh"
        ;;
      suc)
        b64="$(printf '%s\n' "$cmd" | base64 | tr -d '\n')"
        "${ADB[@]}" exec-out "echo '${b64}' | base64 -d | su -c sh"
        ;;
    esac
  }

  adb_text() {
    adb_exec "$1" | tr -d '\r'
  }

  file_size() {
    wc -c < "$1" | tr -d ' '
  }

  # Gather non-sensitive device identity for archive naming.
  local BRAND MODEL DEVICE ANDROID_VER SDK_VER ABIS BUILD_ID STAMP TAG WORK_DIR BUNDLE_DIR
  BRAND="$(adb_sh 'getprop ro.product.brand' | tr '[:upper:] /' '[:lower:]__' | tr -cd 'a-z0-9._-')"
  MODEL="$(adb_sh 'getprop ro.product.model' | tr ' /' '__' | tr -cd 'A-Za-z0-9._-')"
  DEVICE="$(adb_sh 'getprop ro.product.device' | tr ' /' '__' | tr -cd 'A-Za-z0-9._-')"
  ANDROID_VER="$(adb_sh 'getprop ro.build.version.release' | tr -cd 'A-Za-z0-9._-')"
  SDK_VER="$(adb_sh 'getprop ro.build.version.sdk' | tr -cd '0-9')"
  ABIS="$(adb_sh 'getprop ro.product.cpu.abilist' | tr -cd 'A-Za-z0-9.,_-')"
  BUILD_ID="$(adb_sh 'getprop ro.build.id' | tr ' /' '__' | tr -cd 'A-Za-z0-9._-')"
  STAMP="$(date -u +%Y%m%dT%H%M%SZ)"

  TAG="fw-${BRAND:-android}-${DEVICE:-unknown}-${BUILD_ID:-unknown}-${MODE}-${STAMP}"
  WORK_DIR="$(mktemp -d "${OUT_BASE%/}/.${TAG}.XXXXXX")"
  _PA_DUMP_WORK_DIR="$WORK_DIR"
  BUNDLE_DIR="${WORK_DIR}/${TAG}"
  mkdir -p "${BUNDLE_DIR}/probe" "${BUNDLE_DIR}/fs"

  trap cleanup EXIT

  echo "      Device:     ${BRAND:-unknown} ${MODEL:-unknown} (device=${DEVICE:-unknown}, Android ${ANDROID_VER:-?} / API ${SDK_VER:-?}, ABI=${ABIS:-?})"
  echo "      Build ID:   ${BUILD_ID:-unknown}"
  echo "      ADB mode:   root=${ROOT_MODE} (dump mode=${MODE})"
  echo "      Privacy:    /data, /sdcard, user apps, and ID/DRM/calibration partitions are EXCLUDED."

  # Single sensitive-key pattern shared across getprop and /proc/cmdline (mawk/BSD-awk safe: no {m,n}).
  local SENSITIVE_KEY_RE='(serialno|serial|dsn|usid|imei|meid|imsi|iccid|esn|mac|ethaddr|bssid|ssid|ipaddress|ip_?addr|ipv4|ipv6|gateway|dns|dhcp\.|net\.dns|wifi\.interface|wifimac|btmac|bt_?addr|bt_?address|nfsroot|hostname|android_id|device_id|serverip)'

  sanitize_props() {
    awk -v key_re="$SENSITIVE_KEY_RE" '
      function redact_macs(s) {
        gsub(/[0-9A-Fa-f][0-9A-Fa-f]:[0-9A-Fa-f][0-9A-Fa-f]:[0-9A-Fa-f][0-9A-Fa-f]:[0-9A-Fa-f][0-9A-Fa-f]:[0-9A-Fa-f][0-9A-Fa-f]:[0-9A-Fa-f][0-9A-Fa-f]/, "<REDACTED_MAC>", s)
        return s
      }
      {
        line = $0
        if (match(line, /^\[[^]]+\]: \[/)) {
          sep = index(line, "]: [")
          key = substr(line, 2, sep - 2)
          val = substr(line, sep + 4)
          sub(/\]$/, "", val)
          if (tolower(key) ~ key_re) {
            print "[" key "]: [<REDACTED>]"
            next
          }
          if (val ~ /^[0-9]+\.[0-9]+\.[0-9]+\.[0-9]+(\/[0-9]+)?$/ || val ~ /^[0-9A-Fa-f:]*:[0-9A-Fa-f:]*:[0-9A-Fa-f:]*(\/[0-9]+)?$/) {
            print "[" key "]: [<REDACTED_IP>]"
            next
          }
          print "[" key "]: [" redact_macs(val) "]"
          next
        }
        print redact_macs(line)
      }
    '
  }

  sanitize_cmdline() {
    awk -v key_re="$SENSITIVE_KEY_RE" '
      {
        out = ""
        for (i = 1; i <= NF; i++) {
          tok = $i
          eq = index(tok, "=")
          if (eq > 1) {
            k = substr(tok, 1, eq - 1)
            v = substr(tok, eq + 1)
            lk = tolower(k)
            if (lk ~ key_re || lk == "ip" || lk ~ /^androidboot\.(serial|wifi|bt|mac|dsn|usid|imei|meid|imsi|iccid|esn|ip|gateway|dns)/) {
              tok = k "=<REDACTED>"
            } else {
              gsub(/[0-9A-Fa-f][0-9A-Fa-f]:[0-9A-Fa-f][0-9A-Fa-f]:[0-9A-Fa-f][0-9A-Fa-f]:[0-9A-Fa-f][0-9A-Fa-f]:[0-9A-Fa-f][0-9A-Fa-f]:[0-9A-Fa-f][0-9A-Fa-f]/, "<REDACTED_MAC>", v)
              gsub(/[0-9]+\.[0-9]+\.[0-9]+\.[0-9]+/, "<REDACTED_IP>", v)
              tok = k "=" v
            }
          } else {
            gsub(/[0-9A-Fa-f][0-9A-Fa-f]:[0-9A-Fa-f][0-9A-Fa-f]:[0-9A-Fa-f][0-9A-Fa-f]:[0-9A-Fa-f][0-9A-Fa-f]:[0-9A-Fa-f][0-9A-Fa-f]:[0-9A-Fa-f][0-9A-Fa-f]/, "<REDACTED_MAC>", tok)
            gsub(/[0-9]+\.[0-9]+\.[0-9]+\.[0-9]+/, "<REDACTED_IP>", tok)
          }
          out = (i == 1 ? tok : out " " tok)
        }
        print out
      }
    '
  }

  # 2. Collect hardware & OS probes (small text files, works with or without root).
  echo "[2/6] Collecting hardware, sensor, audio, display, and build probes..."
  adb_sh 'getprop' | sanitize_props > "${BUNDLE_DIR}/probe/getprop.txt" || true
  adb_sh 'uname -a' > "${BUNDLE_DIR}/probe/uname.txt" || true
  adb_sh 'cat /proc/version' > "${BUNDLE_DIR}/probe/proc_version.txt" || true
  adb_sh 'cat /proc/cpuinfo' | sed -E 's/^([Ss]erial[[:space:]]*:[[:space:]]*).*/\1<REDACTED>/' > "${BUNDLE_DIR}/probe/proc_cpuinfo.txt" || true
  adb_sh 'cat /proc/meminfo' > "${BUNDLE_DIR}/probe/proc_meminfo.txt" || true
  adb_sh 'cat /proc/cmdline' | sanitize_cmdline > "${BUNDLE_DIR}/probe/proc_cmdline.txt" || true
  adb_sh 'cat /proc/partitions' > "${BUNDLE_DIR}/probe/proc_partitions.txt" || true
  adb_sh 'cat /proc/mounts' > "${BUNDLE_DIR}/probe/proc_mounts.txt" || true
  adb_sh 'cat /proc/bus/input/devices' > "${BUNDLE_DIR}/probe/input_devices.txt" || true
  adb_sh 'cat /proc/asound/cards 2>/dev/null; echo "---"; cat /proc/asound/pcm 2>/dev/null' > "${BUNDLE_DIR}/probe/asound.txt" || true
  adb_sh 'df -h' > "${BUNDLE_DIR}/probe/df.txt" || true
  adb_sh 'ls -la /dev/block/by-name /dev/block/platform/*/by-name /dev/block/platform/*/*/by-name /dev/block/bootdevice/by-name 2>/dev/null' > "${BUNDLE_DIR}/probe/by_name_partitions.txt" || true
  adb_sh 'ls -la /dev/ttyS* /dev/ttyAMA* /dev/ttyMSM* /dev/ttyHS* /dev/i2c-* /dev/psensor /dev/temperature /dev/humidity 2>/dev/null' > "${BUNDLE_DIR}/probe/dev_nodes.txt" || true
  adb_sh 'pm list packages -s -f | sort' > "${BUNDLE_DIR}/probe/pm_system_packages.txt" || true
  adb_sh 'pm list features | sort' > "${BUNDLE_DIR}/probe/pm_features.txt" || true
  adb_sh 'cmd overlay list 2>/dev/null' > "${BUNDLE_DIR}/probe/overlays.txt" || true

  adb_text '
for cls in leds backlight thermal power_supply gpio input; do
  echo "=== /sys/class/$cls ==="
  ls -la /sys/class/$cls 2>/dev/null
  for n in /sys/class/$cls/*; do
    [ -e "$n" ] || continue
    for attr in name type temp max_brightness brightness status capacity model_name; do
      [ -r "$n/$attr" ] && printf "  %s/%s = %s\n" "$n" "$attr" "$(head -c 128 "$n/$attr" 2>/dev/null | tr "\n" " ")"
    done
  done
done
echo "=== I2C devices ==="
for d in /sys/bus/i2c/devices/*; do
  [ -r "$d/name" ] && printf "  %s -> %s\n" "$d" "$(cat "$d/name" 2>/dev/null)"
done
echo "=== eMMC / block health (no serial) ==="
for b in /sys/block/mmcblk[0-9]; do
  [ -d "$b/device" ] || continue
  echo "--- $b ---"
  for attr in name manfid oemid date life_time pre_eol_info; do
    [ -r "$b/device/$attr" ] && printf "  %s = %s\n" "$attr" "$(cat "$b/device/$attr" 2>/dev/null)"
  done
done
' > "${BUNDLE_DIR}/probe/sysfs_inventory.txt" || true

  local svc
  for svc in sensorservice display audio media.camera power battery input webviewupdate; do
    adb_sh "dumpsys ${svc} 2>/dev/null" > "${BUNDLE_DIR}/probe/dumpsys_${svc}.txt" || true
  done

  # Capture Device Tree if readable, excluding raw serial, MAC, and bootargs entries.
  if adb_text 'test -r /sys/firmware/devicetree/base/compatible && echo yes' | grep -q yes; then
    echo "      Capturing /sys/firmware/devicetree/base (excluding serial/MAC/bootargs)..."
    if ! adb_exec "
      dt_list=\$(find /sys/firmware/devicetree/base -type f \
        ! -name 'serial-number' ! -name 'bootargs' \
        ! -name '*serial*' ! -name '*SERIAL*' \
        ! -name '*imei*' ! -name '*IMEI*' \
        ! -name '*meid*' ! -name '*MEID*' \
        ! -name '*dsn*' ! -name '*DSN*' \
        ! -name '*mac*' ! -name '*MAC*' \
        ! -name '*ethaddr*' ! -name '*ETHADDR*' 2>/dev/null)
      if [ -n \"\$dt_list\" ]; then
        set -f
        IFS='
'
        set -- \$dt_list
        tar -cf - \"\$@\" 2>/dev/null
      fi
    " | gzip -6 > "${BUNDLE_DIR}/probe/devicetree.tar.gz"; then
      rm -f "${BUNDLE_DIR}/probe/devicetree.tar.gz"
      echo "      Warning: skipped devicetree capture (read error)." >&2
    elif [ ! -s "${BUNDLE_DIR}/probe/devicetree.tar.gz" ] || ! gzip -t "${BUNDLE_DIR}/probe/devicetree.tar.gz" 2>/dev/null; then
      rm -f "${BUNDLE_DIR}/probe/devicetree.tar.gz"
    fi
  fi

  # 3. Root-only raw boot-chain partition dumps (strict safe allowlist — never userdata/idme/nvram/persist/frp/calibration).
  if [ "$ROOT_MODE" != "none" ]; then
    echo "[3/6] Root available (${ROOT_MODE}): dumping allowlisted boot-chain partitions..."
    mkdir -p "${BUNDLE_DIR}/raw_partitions"
    local SAFE_PARTS=(
      boot boot_a
      init_boot init_boot_a
      vendor_boot vendor_boot_a
      dtbo dtbo_a
      dtb dtb_a
      vbmeta vbmeta_a
      vbmeta_system vbmeta_system_a
      vbmeta_vendor vbmeta_vendor_a
      recovery recovery_a
      lk lk_a uboot uboot_a
      tee tee1 tee_a trust trust_a
      resource logo
    )
    if [ "$INCLUDE_SUPER" -eq 1 ]; then
      SAFE_PARTS+=( super )
    fi

    local BY_NAME_DIR part
    BY_NAME_DIR="$(adb_text 'for d in /dev/block/by-name /dev/block/bootdevice/by-name /dev/block/platform/*/by-name /dev/block/platform/*/*/by-name; do [ -d "$d" ] && echo "$d" && break; done')"
    if [ -n "$BY_NAME_DIR" ]; then
      for part in "${SAFE_PARTS[@]}"; do
        if adb_text "[ -e '${BY_NAME_DIR}/${part}' ] && echo yes" | grep -q yes; then
          echo "      Dumping raw partition: ${part}..."
          adb_exec "dd if='${BY_NAME_DIR}/${part}' bs=1048576 2>/dev/null" > "${BUNDLE_DIR}/raw_partitions/${part}.img" || rm -f "${BUNDLE_DIR}/raw_partitions/${part}.img"
        fi
      done
    fi
  else
    echo "[3/6] Non-root ADB (uid=2000): skipping raw /dev/block dumps (read-only filesystem trees will still be captured)."
  fi

  # 4. Capture read-only system partitions via streaming tar over ADB (never touches /data or /sdcard).
  echo "[4/6] Streaming read-only system firmware trees (${MODE} mode)..."
  local PART_LIST=(system vendor product system_ext odm oem)
  local COMP_EXT="tar.gz"
  if command -v zstd >/dev/null 2>&1; then
    COMP_EXT="tar.zst"
    compress_stream() { zstd -T0 -6 -q; }
    verify_archive() { zstd -t -q "$1" && zstd -dc -q "$1" | tar -tf - >/dev/null; }
  else
    compress_stream() { gzip -6; }
    verify_archive() { gzip -t "$1" && tar -tzf "$1" >/dev/null; }
  fi

  local part out_file sz tar_rc_guard
  if [ "$ROOT_MODE" = "none" ]; then
    # Non-root tar may return 1 when skipping root-only files inside a readable tree.
    tar_rc_guard='rc=$?; [ "$rc" -le 1 ]'
  else
    tar_rc_guard='rc=$?; [ "$rc" -eq 0 ]'
  fi

  for part in "${PART_LIST[@]}"; do
    # Skip missing directories and symlinks (e.g. /vendor -> /system/vendor on legacy layouts).
    if ! adb_text "[ ! -L '/${part}' ] && [ -d '/${part}' ] && echo yes" | grep -q yes; then
      continue
    fi

    out_file="${BUNDLE_DIR}/fs/${part}.${COMP_EXT}"

    if [ "$MODE" = "lite" ]; then
      echo "      Capturing /${part} (lite subset)..."
      if ! adb_exec "
        cd / &&
        list=\$(
          find '${part}' -maxdepth 2 -name '*.prop' 2>/dev/null
          for sub in etc framework overlay lib/hw lib64/hw bin/hw usr/keylayout usr/idc; do
            [ -e '${part}/'\"\$sub\" ] && echo '${part}/'\"\$sub\"
          done
          for appdir in app priv-app bundled_persist-app; do
            [ -d '${part}/'\"\$appdir\" ] || continue
            find '${part}/'\"\$appdir\" -maxdepth 2 -type d \\( \
              -iname '*webview*' -o -iname '*systemui*' -o -iname '*settings*' \
              -o -iname '*launcher*' -o -iname '*home*' -o -iname '*oobe*' \
              -o -iname '*provision*' -o -iname '*ota*' -o -iname '*upgrade*' \
              -o -iname '*device*' -o -iname '*setup*' -o -iname '*framework*' \
              -o -iname '*packageinstaller*' -o -iname '*permission*' -o -iname '*keyguard*' \
              -o -iname '*dream*' -o -iname '*screensaver*' -o -iname '*hardware*' \
              -o -iname '*relay*' -o -iname '*zigbee*' -o -iname '*smart*' \
              -o -iname '*tuya*' -o -iname '*shelly*' -o -iname '*smatek*' \
              -o -iname '*aqara*' -o -iname '*lumi*' -o -iname '*sonoff*' -o -iname '*alexa*' \
            \\) 2>/dev/null
          done
        )
        if [ -n \"\$list\" ]; then
          set -f
          IFS='
'
          set -- \$list
          tar -cf - \"\$@\" 2>/dev/null; ${tar_rc_guard}
        fi
      " | compress_stream > "$out_file"; then
        rm -f "$out_file"
        echo "ERROR: Failed while capturing /${part} (lite mode). Aborting before packaging/upload." >&2
        exit 1
      fi
    else
      echo "      Capturing /${part} (full read-only tree)..."
      if ! adb_exec "cd / && tar -cf - '${part}' 2>/dev/null; ${tar_rc_guard}" | compress_stream > "$out_file"; then
        rm -f "$out_file"
        echo "ERROR: Failed while capturing /${part}. Aborting before packaging/upload." >&2
        exit 1
      fi
    fi

    if [ ! -s "$out_file" ] || [ "$(file_size "$out_file")" -lt 64 ]; then
      rm -f "$out_file"
    elif ! verify_archive "$out_file" 2>/dev/null; then
      rm -f "$out_file"
      echo "ERROR: Captured archive for /${part} is corrupt or truncated. Aborting before packaging/upload." >&2
      exit 1
    else
      sz="$(du -h "$out_file" | awk '{print $1}')"
      echo "        -> ${part}.${COMP_EXT} (${sz})"
    fi
  done

  # 5. Write MANIFEST.txt and SHA256SUMS.txt.
  echo "[5/6] Generating manifest and SHA-256 checksums..."
  cat > "${BUNDLE_DIR}/MANIFEST.txt" <<EOF
Android Read-Only Firmware Dump
===============================
Timestamp (UTC): ${STAMP}
Brand / Model:   ${BRAND:-unknown} / ${MODEL:-unknown}
Device:          ${DEVICE:-unknown}
Android:         ${ANDROID_VER:-unknown} (API ${SDK_VER:-unknown})
ABI List:        ${ABIS:-unknown}
Build ID:        ${BUILD_ID:-unknown}
Dump Mode:       ${MODE}
ADB Root Mode:   ${ROOT_MODE}
Host OS:         $(uname -srm)

Privacy checklist:
- /data, /sdcard, /storage, /cache:       EXCLUDED
- User-installed third-party APKs:        EXCLUDED
- ID/DRM/factory-calibration partitions:  EXCLUDED
- Serial / DSN / MAC / IP properties:     REDACTED
EOF

  (
    cd "$BUNDLE_DIR"
    find . -type f ! -name 'SHA256SUMS.txt' | sort | while IFS= read -r f; do
      sha256_run "$f"
    done > SHA256SUMS.txt
  )

  # 6. Package final single file.
  echo "[6/6] Packaging final bundle..."
  FINAL_TAR="${OUT_BASE%/}/${TAG}.tar"
  TAG_NAME="${TAG}.tar"
  tar -C "$WORK_DIR" -cf "$FINAL_TAR" "$TAG"

  FINAL_BYTES="$(file_size "$FINAL_TAR")"
  FINAL_MIB="$((FINAL_BYTES / 1048576))"
  FINAL_SHA="$(sha256_run "$FINAL_TAR" | awk '{print $1}')"

  echo ""
  echo "=================================================================="
  echo "Firmware dump created:"
  echo "  File:   ${FINAL_TAR}"
  echo "  Size:   ${FINAL_MIB} MiB (${FINAL_BYTES} bytes)"
  echo "  SHA256: ${FINAL_SHA}"
  fi

  # Optional upload (explicit opt-in via --upload-key or --upload-url).
  if [ -n "$UPLOAD_KEY" ] || [ -n "$UPLOAD_URL" ]; then
    # R2 single-PUT limit is 5 GiB minus 5 MiB (5,363,466,240 bytes).
    if [ "$FINAL_BYTES" -gt 5363466240 ]; then
      echo ""
      echo "ERROR: Archive (${FINAL_MIB} MiB) exceeds the 5 GiB minus 5 MiB single-upload limit." >&2
      echo "Re-run with --lite, or share the local file directly." >&2
      exit 1
    fi

    local TARGET_URL="$UPLOAD_URL"
    if [ -n "$UPLOAD_KEY" ]; then
      echo ""
      echo "Requesting direct upload URL from ${UPLOAD_ENDPOINT}..."
      local PAYLOAD RESP
      PAYLOAD="$(printf '{"key":"%s","filename":"%s","size_bytes":%s,"sha256":"%s"}' \
        "$UPLOAD_KEY" "$TAG_NAME" "$FINAL_BYTES" "$FINAL_SHA")"
      if ! RESP="$(curl -fsS -X POST -H 'Content-Type: application/json' -d "$PAYLOAD" "$UPLOAD_ENDPOINT")"; then
        echo "ERROR: Failed to obtain upload URL (check key validity/expiry). Local dump preserved at:" >&2
        echo "  ${FINAL_TAR}" >&2
        exit 1
      fi
      # Extract "upload_url":"..." without requiring jq.
      TARGET_URL="$(printf '%s' "$RESP" | sed -nE 's/.*"upload_url"[[:space:]]*:[[:space:]]*"([^"]+)".*/\1/p')"
      if [ -z "$TARGET_URL" ]; then
        echo "ERROR: Presign endpoint did not return an upload_url. Response:" >&2
        echo "  ${RESP}" >&2
        echo "Local dump preserved at: ${FINAL_TAR}" >&2
        exit 1
      fi
    fi

    echo ""
    echo "Uploading ${TAG_NAME} (${FINAL_MIB} MiB)..."
    if curl --fail --progress-bar --retry 3 --retry-delay 5 \
         -X PUT -T "$FINAL_TAR" "$TARGET_URL"; then
      echo ""
      echo "Upload complete!"
      echo "  Filename: ${TAG_NAME}"
      echo "  SHA256:   ${FINAL_SHA}"
      echo "  Local copy kept at: ${FINAL_TAR} (you may delete it now)."
    else
      echo ""
      echo "ERROR: Upload failed. Your local dump is preserved at:" >&2
      echo "  ${FINAL_TAR}" >&2
      if [ -n "$UPLOAD_KEY" ]; then
        echo "Retry the upload without re-dumping using the same key:" >&2
        echo "  curl -fsSL https://panel-assistant.io/go/dump-firmware | bash -s -- --retry-upload '${FINAL_TAR}' --upload-key '${UPLOAD_KEY}'" >&2
      else
        echo "Retry the upload directly without re-dumping:" >&2
        echo "  curl --fail --progress-bar -X PUT -T '${FINAL_TAR}' '<PRESIGNED_URL>'" >&2
      fi
      exit 1
    fi
  elif [ "$SPLIT_MB" -gt 0 ] && [ "$FINAL_MIB" -gt "$SPLIT_MB" ]; then
    echo ""
    echo "Archive exceeds ${SPLIT_MB} MiB — splitting for file-transfer limits..."
    local SPLIT_BYTES="$((SPLIT_MB * 1048576))"
    split -b "$SPLIT_BYTES" "$FINAL_TAR" "${FINAL_TAR}.part-"
    rm -f "$FINAL_TAR"
    ls -lh "${FINAL_TAR}".part-*
    (CDPATH= cd -- "$OUT_BASE" && sha256_run "${TAG_NAME}".part-*) > "${FINAL_TAR}.parts.sha256"
    echo ""
    echo "Send ALL ${TAG}.tar.part-* files plus ${TAG}.tar.parts.sha256."
    echo "Recipient reassembly command:"
    echo "  sha256sum -c ${TAG}.tar.parts.sha256 && cat ${TAG}.tar.part-* > ${TAG}.tar"
  else
    echo ""
    echo "Local-only dump complete (nothing was uploaded)."
  fi
  echo "=================================================================="
}

main "$@"
