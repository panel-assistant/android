#!/usr/bin/env python3
"""Behavior tests for tools/dump-android-firmware.sh using a mock adb binary."""

from __future__ import annotations

import gzip
import os
import stat
import subprocess
import tarfile
import tempfile
import unittest
from pathlib import Path

SCRIPT = Path(__file__).resolve().parents[1] / "dump-android-firmware.sh"


def make_mock_adb(bin_dir: Path, log_file: Path, fake_root: Path, fail_mode: str = "none") -> None:
    """Create a mock `adb` executable backed by a real fake filesystem under `fake_root`."""
    adb = bin_dir / "adb"
    adb.write_text(
        f"""#!/usr/bin/env bash
set -euo pipefail
LOG="{log_file}"
FAKE_ROOT="{fake_root}"
FAIL_MODE="{fail_mode}"

# Strip -s <serial>
if [ "${{1:-}}" = "-s" ]; then
  shift 2
fi

sub="${{1:-}}"
shift || true
printf '%s %s\\n' "$sub" "$*" >> "$LOG"

case "$sub" in
  devices)
    printf 'List of devices attached\\nMOCKPANEL01\\tdevice\\n'
    ;;
  get-state)
    printf 'device\\n'
    ;;
  root)
    echo "MOCK_ADB_ROOT_CALLED" >&2
    exit 99
    ;;
  shell)
    cmd="$1"
    case "$cmd" in
      'id -u') echo 2000 ;;
      su*) exit 1 ;;
      'getprop ro.debuggable') echo 1 ;;
      'getprop ro.product.brand') echo testbrand ;;
      'getprop ro.product.model') echo TestPanel86 ;;
      'getprop ro.product.device') echo tp86 ;;
      'getprop ro.build.version.release') echo 11 ;;
      'getprop ro.build.version.sdk') echo 30 ;;
      'getprop ro.product.cpu.abilist') echo arm64-v8a ;;
      'getprop ro.build.id') echo R11TEST ;;
      getprop)
        cat <<'PROPS'
[ro.product.model]: [TestPanel86]
[ro.serialno]: [SN123456789]
[ro.ril.imei]: [351234567890123]
[persist.radio.meid]: [A1000012345678]
[dhcp.wlan0.gateway]: [192.168.42.1]
[net.dns1]: [8.8.4.4]
[net.dns2]: [1.1.1.1]
[sys.boot.ip]: [10.20.30.40]
[wifi.interface.mac]: [AA:BB:CC:DD:EE:FF]
[ro.boot.custom_addr]: [172.16.88.9]
PROPS
        ;;
      'cat /proc/cmdline')
        echo "console=ttyS0 androidboot.serialno=SN123456789 androidboot.imei=351234567890123 modem.meid=A1000012345678 ril.iccid=89014103211118510720 ip=192.168.42.99 serverip=192.168.42.1 bootnote=192.168.99.5 ethaddr=11:22:33:44:55:66"
        ;;
      'cat /proc/cpuinfo')
        printf 'Hardware\t: MockSoC\nSerial\t\t: 0123456789abcdef\n'
        ;;
      'uname -a') echo "Linux mock 5.10.0 aarch64" ;;
      'cat /proc/version') echo "Linux version 5.10.0" ;;
      *) echo "" ;;
    esac
    ;;
  exec-out)
    cmd="$1"
    # Rewrite device paths to FAKE_ROOT so real find/tar commands execute against the fixture tree.
    case "$cmd" in
      *"/sys/firmware/devicetree/base/compatible"*)
        [ -r "$FAKE_ROOT/sys/firmware/devicetree/base/compatible" ] && echo yes
        ;;
      *"find /sys/firmware/devicetree/base"*)
        rewritten="${{cmd//\\/sys\\/firmware\\/devicetree\\/base/$FAKE_ROOT/sys/firmware/devicetree/base}}"
        bash -c "$rewritten"
        ;;
      *"[ ! -L '/"*)
        part="$(printf '%s' "$cmd" | sed -nE "s/.*'\\/([a-z_]+)'.*/\\1/p")"
        if [ -n "$part" ] && [ ! -L "$FAKE_ROOT/$part" ] && [ -d "$FAKE_ROOT/$part" ]; then
          echo yes
        fi
        ;;
      *"tar -cf - 'system'"*)
        if [ "$FAIL_MODE" = "exec-out-error" ]; then
          printf 'partial-broken-stream'
          exit 1
        elif [ "$FAIL_MODE" = "truncated-tar" ]; then
          printf 'not-a-valid-tar-archive-at-all-padded-past-64-bytes-0123456789abcdefghijklmnopqrstuvwxyz'
          exit 0
        fi
        (cd "$FAKE_ROOT" && tar -cf - system)
        ;;
      *)
        exit 0
        ;;
    esac
    ;;
  *)
    exit 0
    ;;
esac
""",
        encoding="utf-8",
    )
    adb.chmod(adb.stat().st_mode | stat.S_IXUSR)


def make_fake_device_tree(fake_root: Path) -> None:
    dt = fake_root / "sys/firmware/devicetree/base"
    (dt / "chosen").mkdir(parents=True)
    (dt / "ethernet@ff00").mkdir(parents=True)
    (dt / "compatible").write_text("vendor,test-panel-86\0", encoding="utf-8")
    (dt / "serial-number").write_text("DTSERIAL998877\0", encoding="utf-8")
    (dt / "chosen/bootargs").write_text("androidboot.serialno=DTSERIAL998877 ip=192.168.77.88\0", encoding="utf-8")
    (dt / "ethernet@ff00/local-mac-address").write_bytes(b"\xde\xad\xbe\xef\x00\x01")
    sys_etc = fake_root / "system/etc"
    sys_etc.mkdir(parents=True)
    (sys_etc / "build.prop").write_text("ro.product.model=TestPanel86\n", encoding="utf-8")


class DumpAndroidFirmwareTest(unittest.TestCase):
    def run_dump(self, fail_mode: str = "none", extra_args: list[str] | None = None) -> tuple[subprocess.CompletedProcess[str], Path, Path]:
        td = Path(tempfile.mkdtemp(prefix="dump-fw-test-"))
        self.addCleanup(lambda: subprocess.run(["python3", "-c", f"import shutil; shutil.rmtree({str(td)!r}, ignore_errors=True)"]))
        bin_dir = td / "bin"
        out_dir = td / 'out" dir'
        fake_root = td / "device"
        bin_dir.mkdir()
        out_dir.mkdir()
        make_fake_device_tree(fake_root)
        if extra_args and "--split-mb" in extra_args:
            (fake_root / "system/payload").write_bytes(os.urandom(2 * 1024 * 1024))
        log_file = td / "adb.log"
        make_mock_adb(bin_dir, log_file, fake_root, fail_mode=fail_mode)

        env = os.environ.copy()
        env["PATH"] = f"{bin_dir}:{env.get('PATH', '')}"
        cmd = ["bash", str(SCRIPT), "-o", str(out_dir), "--no-split", *(extra_args or [])]
        res = subprocess.run(cmd, env=env, capture_output=True, text=True, check=False)
        return res, out_dir, log_file

    def test_split_manifest_verifies_at_receiver(self) -> None:
        res, sender, _ = self.run_dump(extra_args=["--split-mb", "1"])
        self.assertEqual(res.returncode, 0, res.stderr + res.stdout)
        receiver = sender.parent / "receiver"
        receiver.mkdir()
        parts = sorted(sender.glob("*.tar.part-*"))
        self.assertGreater(len(parts), 1)
        (manifest,) = sender.glob("*.tar.parts.sha256")
        for path in [*parts, manifest]:
            path.rename(receiver / path.name)
        self.assertEqual(list(sender.iterdir()), [])
        subprocess.run(["sha256sum", "-c", manifest.name], cwd=receiver, check=True)
        entries = (receiver / manifest.name).read_text().splitlines()
        self.assertEqual([line.split()[1] for line in entries], [p.name for p in parts])

    def test_redacts_ips_macs_serials_and_excludes_dt_ids_without_calling_adb_root(self) -> None:
        res, out_dir, log_file = self.run_dump()
        self.assertEqual(res.returncode, 0, res.stderr + res.stdout)

        # 1. Never requests `adb root`, even on userdebug with no usable su
        adb_calls = log_file.read_text(encoding="utf-8").splitlines()
        self.assertFalse(any(line.startswith("root ") or line == "root" for line in adb_calls), adb_calls)

        # 2. Archive exists and skips absent partitions (/vendor, /oem) cleanly
        tars = list(out_dir.glob("*.tar"))
        self.assertEqual(len(tars), 1, list(out_dir.iterdir()))

        # 3. Inspect every text probe + devicetree.tar.gz inside the finished archive
        forbidden = [
            "SN123456789",
            "351234567890123",
            "A1000012345678",
            "89014103211118510720",
            "0123456789abcdef",
            "192.168.42.1",
            "8.8.4.4",
            "1.1.1.1",
            "10.20.30.40",
            "AA:BB:CC:DD:EE:FF",
            "172.16.88.9",
            "192.168.42.99",
            "192.168.99.5",
            "11:22:33:44:55:66",
            "DTSERIAL998877",
            "192.168.77.88",
        ]
        saw_props = False
        saw_cmdline = False
        saw_cpuinfo = False
        saw_dt = False
        with tarfile.open(tars[0], "r") as tf:
            for member in tf.getmembers():
                if not member.isfile():
                    continue
                raw = tf.extractfile(member).read()
                if member.name.endswith("/probe/devicetree.tar.gz"):
                    saw_dt = True
                    with tarfile.open(fileobj=gzip.GzipFile(fileobj=tf.extractfile(member)), mode="r:") as dt_tf:
                        dt_names = [m.name for m in dt_tf.getmembers()]
                        self.assertTrue(any(n.endswith("/compatible") for n in dt_names), dt_names)
                        self.assertFalse(any("serial" in n.lower() for n in dt_names), dt_names)
                        self.assertFalse(any("bootargs" in n.lower() for n in dt_names), dt_names)
                        self.assertFalse(any("mac" in n.lower() for n in dt_names), dt_names)
                        for m in dt_tf.getmembers():
                            if m.isfile():
                                dt_text = dt_tf.extractfile(m).read().decode("utf-8", errors="replace")
                                for secret in forbidden:
                                    self.assertNotIn(secret, dt_text, f"leaked {secret} in {m.name}")
                    continue
                if "/probe/" in member.name:
                    text = raw.decode("utf-8", errors="replace")
                    for secret in forbidden:
                        self.assertNotIn(secret, text, f"leaked {secret} in {member.name}")
                    if member.name.endswith("/probe/getprop.txt"):
                        saw_props = True
                        self.assertIn("[ro.product.model]: [TestPanel86]", text)
                    elif member.name.endswith("/probe/proc_cmdline.txt"):
                        saw_cmdline = True
                        self.assertIn("console=ttyS0", text)
                    elif member.name.endswith("/probe/proc_cpuinfo.txt"):
                        saw_cpuinfo = True
                        self.assertIn("MockSoC", text)
        self.assertTrue(saw_props and saw_cmdline and saw_cpuinfo and saw_dt)

    def test_fails_closed_when_system_exec_out_fails(self) -> None:
        res, out_dir, _ = self.run_dump(fail_mode="exec-out-error")
        self.assertNotEqual(res.returncode, 0, "failed /system capture must fail non-zero")
        self.assertIn("/system", res.stderr)
        self.assertEqual(list(out_dir.glob("*.tar")), [], "must not package partial dump")

    def test_fails_closed_when_system_archive_is_truncated_or_corrupt(self) -> None:
        res, out_dir, _ = self.run_dump(fail_mode="truncated-tar")
        self.assertNotEqual(res.returncode, 0, "corrupt /system archive must fail non-zero")
        self.assertIn("/system", res.stderr)
        self.assertEqual(list(out_dir.glob("*.tar")), [], "must not package corrupt dump")


if __name__ == "__main__":
    unittest.main()
