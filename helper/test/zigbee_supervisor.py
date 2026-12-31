#!/usr/bin/env python3
"""Test Zigbee handoff through the helper socket using independently observed Linux processes."""

from contextlib import contextmanager
import fcntl
import hashlib
import os
from pathlib import Path
import shutil
import signal
import socket
import subprocess
import sys
import time


APP_UID = 65534
OTHER_UID = 65533
ROLES = ("guard", "broker", "gateway")
POLL_SECONDS = 0.02
LEASE_SECONDS = 1.8
STALL_SECONDS = 5.0
OLD_BUILD_ID = "e" * 64
NEW_BUILD_ID = "d" * 64
BOOT_ID_VALUE = "00000000-0000-0000-0000-000000000001\n"

# Every start is recorded, including a duplicate that exits between /proc samples.
ROLE_PROGRAM = r"""
#define _POSIX_C_SOURCE 200809L
#include <errno.h>
#include <fcntl.h>
#include <signal.h>
#include <stdio.h>
#include <stdlib.h>
#include <time.h>
#include <unistd.h>

int main(int argc, char **argv) {
    char log[4096];
    if (argc != 1 || snprintf(log, sizeof log, "%s.starts", argv[0]) >= (int)sizeof log)
        return 1;
    int deferred = getenv("ZIGBEE_TEST_DEFER_TERM") != NULL;
    sigset_t term;
    if (deferred && (sigemptyset(&term) || sigaddset(&term, SIGTERM) ||
                     sigprocmask(SIG_BLOCK, &term, NULL)))
        return 1;
    int fd = open(log, O_WRONLY | O_APPEND | O_CREAT, 0600);
    if (fd < 0 || write(fd, "start\n", 6) != 6 || close(fd))
        return 1;
    if (deferred) {
        int received;
        if (sigwait(&term, &received) || received != SIGTERM)
            return 1;
        fd = open(log, O_WRONLY | O_APPEND);
        if (fd < 0 || write(fd, "term\n", 5) != 5)
            return 1;
        struct timespec delay = { .tv_sec = 1, .tv_nsec = 400000000 };
        while (nanosleep(&delay, &delay) && errno == EINTR) {}
        return write(fd, "exit\n", 5) != 5 || close(fd);
    }
    for (;;) pause();
}
"""


def wait_for(predicate, message, seconds=7):
    deadline = time.monotonic() + seconds
    while time.monotonic() < deadline:
        result = predicate()
        if result:
            return result
        time.sleep(POLL_SECONDS)
    raise AssertionError(message)


@contextmanager
def connection(address, timeout=2):
    with socket.socket(socket.AF_UNIX) as wire:
        wire.settimeout(timeout)
        wire.connect("\0" + address)
        yield wire


def send(wire, command):
    wire.sendall((command + "\n").encode())
    with wire.makefile("rb") as stream:
        return stream.readline(128).decode().rstrip("\n")


def request(address, command, timeout=2):
    with connection(address, timeout=timeout) as wire:
        return send(wire, command)


def peer(address):
    # Keep one real PID for the whole lease, with a new authenticated connection per command.
    for command in sys.stdin:
        try:
            print(request(address, command.rstrip("\n")), flush=True)
        except (BrokenPipeError, ConnectionResetError):
            print("", flush=True)
        except OSError as exc:
            print(f"socket error {exc}", flush=True)


def zigbee(action):
    return "ZIGBEESUPERVISE " + action


def executable_key(path):
    info = path.stat()
    return info.st_dev, info.st_ino


def process_stat(proc):
    # The command name inside /proc/PID/stat can contain spaces and closing parentheses.
    return (proc / "stat").read_text().rsplit(")", 1)[1].split()


def process_start(proc):
    stat = process_stat(proc)
    return int(stat[19]) if stat[0] != "Z" else None


def process_state(identity):
    pid, started = identity
    try:
        stat = process_stat(Path(f"/proc/{pid}"))
        if int(stat[19]) == started and stat[0] != "Z":
            return stat[0]
    except (FileNotFoundError, ProcessLookupError):
        pass
    return None


def running_images(keys):
    found = {key: set() for key in keys}
    for proc in Path("/proc").iterdir():
        if not proc.name.isdecimal():
            continue
        try:
            key = executable_key(proc / "exe")
            if key in found:
                started = process_start(proc)
                if started is not None:
                    found[key].add((int(proc.name), started))
        except (FileNotFoundError, PermissionError, ProcessLookupError):
            pass
    return found


def signal_process(identity, signum):
    pid, started = identity
    try:
        if process_start(Path(f"/proc/{pid}")) == started:
            os.kill(pid, signum)
    except (FileNotFoundError, ProcessLookupError):
        pass


class Fixture:
    def __init__(self, source, root, address, defer_guard_exit=False):
        self.source = source
        self.root = root
        self.address = address
        self.roles = {role: root / role for role in ROLES}
        self.program = root / "role-program"
        self.binary = Path(os.environ.get("ZIGBEE_TEST_LIVE_HELPER", root / "test-helper"))
        self.app = root / "app"
        self.defer_guard_exit = defer_guard_exit
        self.processes = []

    def __enter__(self):
        try:
            self.root.mkdir(mode=0o700, parents=True, exist_ok=True)
            self.app.mkdir(mode=0o700)
            os.chown(self.app, APP_UID, APP_UID)
            subprocess.run(
                ["cc", "-Wall", "-Wextra", "-Werror", "-x", "c", "-o", str(self.program), "-"],
                input=ROLE_PROGRAM, text=True, check=True,
            )
            for path in self.roles.values():
                shutil.copyfile(self.program, path)
                path.chmod(0o755)
            self.role_keys = {role: executable_key(path) for role, path in self.roles.items()}
            self.boot_id = self.binary.parent / ".hapaneld-guard-db-test.boot-id"
            self.boot_id.write_text(BOOT_ID_VALUE)
            self.boot_id.chmod(0o600)
            self.staged_binary = self.binary.parent / (self.binary.name + ".new")
            self.staged_key = None
            with self.source.open("rb") as original, self.binary.open("xb") as copied:
                self.binary_created = True
                shutil.copyfileobj(original, copied)
            self.binary.chmod(0o700)
            self.helper_key = executable_key(self.binary)
            self.log = (self.root / "helper.log").open("w+")
            self.owner = self.spawn([self.binary, "--supervise"], stderr=self.log)
            self.client = self.start_peer(APP_UID)
            wait_for(self.socket_ready, "helper socket did not start")
            for role, path in self.roles.items():
                env = None
                if role == "guard" and self.defer_guard_exit:
                    env = {"ZIGBEE_TEST_DEFER_TERM": "1"}
                self.spawn([path], cwd=self.root, env=env)
            wait_for(
                lambda: all(len(ids) == 1 for ids in self.roles_running().values()) and
                        all(self.starts(role) == 1 for role in ROLES),
                "fixture did not start all three vendor roles",
            )
            self.original = self.roles_running()
            return self
        except BaseException:
            self.__exit__(*sys.exc_info())
            raise

    def __exit__(self, exception_type, _exception, _traceback):
        # Kill the lifecycle root before cleaning its workers so it cannot respawn them.
        if hasattr(self, "owner"):
            self.owner.kill()
            self.owner.wait(timeout=3)
        keys = set(getattr(self, "role_keys", {}).values())
        if hasattr(self, "helper_key"):
            keys.add(self.helper_key)
        if getattr(self, "staged_key", None) is not None:
            keys.add(self.staged_key)
        if hasattr(self, "binary") and self.binary.exists():
            keys.add(executable_key(self.binary))
        if keys:
            def fixture_stopped():
                remaining = running_images(keys)
                for processes in remaining.values():
                    for identity in processes:
                        signal_process(identity, signal.SIGKILL)
                return not any(remaining.values())

            wait_for(fixture_stopped, "fixture left running processes")
        for process in reversed(self.processes):
            process.kill()
            process.communicate(timeout=3)
        if getattr(self, "binary_created", False):
            self.binary.unlink(missing_ok=True)
        if hasattr(self, "staged_binary"):
            self.staged_binary.unlink(missing_ok=True)
        if hasattr(self, "binary"):
            for suffix in (".previous", ".previous.tmp"):
                (self.binary.parent / (self.binary.name + suffix)).unlink(missing_ok=True)
            guard_dir = self.guard_dir()
            if guard_dir.exists():
                shutil.rmtree(guard_dir)
            tx_lock = self.binary.parent / ".hapaneld-helper-transaction-lock-test"
            if tx_lock.exists():
                shutil.rmtree(tx_lock)
            (self.binary.parent / ".hapaneld-helper-transaction-lock-test.reclaim").unlink(missing_ok=True)
        if hasattr(self, "boot_id"):
            self.boot_id.unlink(missing_ok=True)
        if hasattr(self, "log"):
            if exception_type is not None:
                self.log.seek(0)
                print(self.log.read(), file=sys.stderr, end="")
            self.log.close()

    def spawn(self, args, **kwargs):
        process = subprocess.Popen(args, **kwargs)
        self.processes.append(process)
        return process

    def start_peer(self, uid):
        return self.spawn(
            [sys.executable, "-c", Path(__file__).read_text(), "--peer", self.address],
            user=uid, group=uid, extra_groups=[], stdin=subprocess.PIPE, stdout=subprocess.PIPE,
            text=True, bufsize=1,
        )

    def app_request(self, action, client=None):
        who = self.client if client is None else client
        who.stdin.write(zigbee(action) + "\n")
        who.stdin.flush()
        return who.stdout.readline().rstrip("\n")

    def root_request(self, action):
        return request(self.address, zigbee(action))

    def socket_ready(self, timeout=2):
        try:
            return request(self.address, "PING", timeout=timeout) == "OK"
        except OSError:
            return False

    def roles_running(self):
        found = running_images(self.role_keys.values())
        return {role: found[key] for role, key in self.role_keys.items()}

    def starts(self, role):
        log = self.root / f"{role}.starts"
        return log.read_text().count("start\n") if log.exists() else 0

    def begin_delayed_takeover(self):
        assert self.root_request("STATUS") == zigbee("READY")
        assert self.app_request("RENEW") == zigbee("READY"), "takeover was active before guard exit"
        log = self.root / "guard.starts"
        wait_for(lambda: "term\n" in log.read_text(), "original guard did not receive SIGTERM")
        assert self.roles_running()["guard"] == self.original["guard"], "fixture missed the guard's exit delay"

    def takeover(self):
        wait_for(lambda: self.root_request("STATUS") == zigbee("READY"),
                 "verified vendor guard was not ready for takeover")
        wait_for(lambda: self.app_request("RENEW") == zigbee("ACTIVE"),
                 "authenticated app could not take over Zigbee supervision")
        running = self.roles_running()
        assert not running["guard"], "takeover left the vendor guard running"
        self.assert_original_services(running)
        assert self.starts("guard") == 1, "takeover relaunched the guard"

    def assert_original_services(self, running, roles=("broker", "gateway")):
        for role in roles:
            assert running[role] == self.original[role], f"original {role} did not stay up"
            assert self.starts(role) == 1, f"healthy {role} was restarted"

    def assert_handback(self, seconds=7):
        def restored():
            # Count the starts before looking at the processes: a guard that starts in between would otherwise
            # be counted against a snapshot that still shows the original one.
            starts = self.starts("guard")
            running = self.roles_running()
            self.assert_original_services(running)
            if len(running["guard"]) == 1 and starts == 2:
                assert not running["guard"] & self.original["guard"], "handback retained the old guard"
                return True
            assert len(running["guard"]) <= 1 and starts <= 2, "handback ran multiple guards"
            return False

        wait_for(restored, "handback did not launch one new guard", seconds)
        return restored

    def guard_dir(self):
        return self.binary.parent / ".hapaneld-guard-db-test"

    def replacement_record(self):
        return self.guard_dir() / "replacement.v1"

    def replacement_tmp(self):
        return self.guard_dir() / ".replacement.v1.tmp"

    def stage_replacement(self):
        raw = self.source.read_bytes()
        old_marker = b"BUILDID " + OLD_BUILD_ID.encode()
        new_marker = b"BUILDID " + NEW_BUILD_ID.encode()
        assert raw.count(old_marker) == 1, "fixture binary did not carry unique OLD_BUILD_ID"
        staged = raw.replace(old_marker, new_marker, 1)
        self.staged_binary.write_bytes(staged)
        self.staged_binary.chmod(0o700)
        self.staged_key = executable_key(self.staged_binary)
        return hashlib.sha256(staged).hexdigest()

    def helper_process(self, name):
        keys = [self.helper_key]
        if self.staged_key is not None and self.staged_key not in keys:
            keys.append(self.staged_key)
        for processes in running_images(keys).values():
            for identity in processes:
                try:
                    comm = Path(f"/proc/{identity[0]}/comm").read_text().strip()
                    if comm == name:
                        return identity
                except (FileNotFoundError, ProcessLookupError):
                    continue
        return None

    def custodian(self):
        return self.helper_process("zigbee-custody")

    def pause_takeover(self):
        wait_for(lambda: self.root_request("STATUS") == zigbee("READY"),
                 "verified vendor guard was not ready for takeover")
        wait_for(lambda: self.app_request("RENEW") == zigbee("ACTIVE"),
                 "authenticated app could not take over Zigbee supervision")
        assert self.original_guard_state() == "T", "ACTIVE did not leave the original guard stopped"

    def original_guard_state(self):
        running = self.roles_running()
        self.assert_original_services(running)
        return self.guard_state(running)

    def guard_state(self, running):
        assert running["guard"] == self.original["guard"], "original guard generation changed"
        assert self.starts("guard") == 1, "supervisor started another guard"
        return process_state(next(iter(self.original["guard"])))

    def guard_resumed(self):
        return self.original_guard_state() not in (None, "T", "t")

    def socket_worker(self):
        # /proc/net/unix distinguishes an accepted socket from the inherited listening fd.
        connected = set()
        for line in Path("/proc/net/unix").read_text().splitlines()[1:]:
            fields = line.split()
            if len(fields) == 8 and fields[5] == "03" and fields[7] == "@" + self.address:
                connected.add(f"socket:[{fields[6]}]")
        for identity in running_images([self.helper_key])[self.helper_key]:
            try:
                for fd in Path(f"/proc/{identity[0]}/fd").iterdir():
                    try:
                        if os.readlink(fd) in connected:
                            return identity
                    except FileNotFoundError:
                        continue
            except FileNotFoundError:
                continue
        return None


def unknown_layout(fixture):
    fixture.roles["gateway"].rename(fixture.root / "unrecognized-gateway")
    for action in ("STATUS", "RENEW"):
        assert fixture.app_request(action) == zigbee("UNSUPPORTED"), f"unknown layout accepted {action}"
    for action in ("OFF", "RELEASE"):
        assert fixture.app_request(action) == zigbee("IDLE"), f"unknown layout changed with {action}"
    assert fixture.roles_running() == fixture.original, "unknown layout altered live vendor roles"


def socket_authentication(fixture):
    foreign = fixture.start_peer(OTHER_UID)
    for action in ("STATUS", "RENEW", "OFF", "RELEASE"):
        assert fixture.app_request(action, foreign) == "", f"unrelated UID could issue {action}"
    assert fixture.root_request("STATUS") == zigbee("READY")
    for action in ("RENEW", "OFF", "RELEASE"):
        assert fixture.root_request(action) in ("ERR", zigbee("ERROR")), f"root could issue {action}"
    assert fixture.roles_running() == fixture.original, "an unauthorized caller altered vendor roles"
    fixture.takeover()
    for action in ("OFF", "RELEASE"):
        assert fixture.root_request(action) in ("ERR", zigbee("ERROR")), f"root could issue {action} while active"
    competing_app = fixture.start_peer(APP_UID)
    assert fixture.app_request("RENEW", competing_app) == zigbee("ERROR"), "different PID renewed the lease"
    assert fixture.root_request("STATUS") == zigbee("ACTIVE"), "rejected command changed the active lease"
    fixture.assert_original_services(fixture.roles_running())


def release(fixture):
    fixture.takeover()
    assert fixture.app_request("RELEASE") in (zigbee("ACTIVE"), zigbee("IDLE"))
    restored = fixture.assert_handback()
    wait_for(lambda: fixture.app_request("RELEASE") == zigbee("IDLE"),
             "release did not settle to IDLE")
    assert restored(), "release did not leave the stock guard in charge"


def router_off(fixture):
    fixture.takeover()
    assert fixture.app_request("OFF") in (zigbee("ACTIVE"), zigbee("IDLE"))
    wait_for(lambda: fixture.app_request("OFF") == zigbee("IDLE"),
             "OFF did not release custody for router containment")
    time.sleep(LEASE_SECONDS + 0.2)
    running = fixture.roles_running()
    assert not running["guard"] and fixture.starts("guard") == 1, "OFF relaunched the guard"
    fixture.assert_original_services(running)


def off_during_handback(fixture):
    fixture.takeover()
    directory = os.open(fixture.root, os.O_RDONLY | os.O_DIRECTORY)
    try:
        fcntl.flock(directory, fcntl.LOCK_EX | fcntl.LOCK_NB)
        assert fixture.app_request("RELEASE") == zigbee("ACTIVE"), "handback did not start"
        wait_for(lambda: fixture.root_request("STATUS") == zigbee("ERROR"),
                 "custodian did not enter handback")
        assert fixture.app_request("OFF") == zigbee("ACTIVE"), "OFF settled before the launch fence"
    finally:
        os.close(directory)
    wait_for(lambda: fixture.app_request("OFF") == zigbee("IDLE"),
             "OFF did not settle after fencing the stock launcher")
    assert not fixture.roles_running()["guard"], "handback resurrected the guard after OFF"
    assert fixture.starts("guard") == 1, "OFF allowed a new stock guard launch"
    fixture.assert_original_services(fixture.roles_running())


def lease_expiry(fixture):
    fixture.takeover()
    # The app stays alive but stops renewing. STATUS traffic must not extend its lease.
    def no_longer_active():
        return (fixture.root_request("STATUS") != zigbee("ACTIVE") or
                fixture.roles_running()["guard"])

    wait_for(no_longer_active, "lease did not expire during read-only STATUS requests")
    fixture.assert_handback()


def app_renewal(fixture):
    fixture.takeover()
    start = time.monotonic()
    while time.monotonic() - start < LEASE_SECONDS + 0.2:
        time.sleep(0.1)
        assert fixture.app_request("RENEW") == zigbee("ACTIVE"), "renewal lost an active lease"
        running = fixture.roles_running()
        assert not running["guard"], "guard returned despite renewals"
        fixture.assert_original_services(running)
    fixture.assert_handback()


def service_recovery(fixture):
    fixture.takeover()
    custodian = wait_for(fixture.custodian, "could not identify the independent custodian")
    # The custodian may not look before both have exited: it rightly restarts a missing gateway at once.
    signal_process(custodian, signal.SIGSTOP)
    wait_for(lambda: process_state(custodian) == "T", "custodian did not stop")
    services = [next(iter(fixture.original[role])) for role in ("gateway", "broker")]
    for service in services:
        signal_process(service, signal.SIGKILL)
    wait_for(lambda: not any(map(process_state, services)), "vendor services survived SIGKILL")
    signal_process(custodian, signal.SIGCONT)

    def repaired():
        assert fixture.app_request("RENEW") == zigbee("ACTIVE"), "service failure lost custody"
        starts = {role: fixture.starts(role) for role in ("broker", "gateway")}
        running = fixture.roles_running()
        assert not running["guard"], "service repair brought back the guard"
        if all(len(running[role]) == 1 and starts[role] == 2 for role in starts):
            return running
        return None

    running = wait_for(repaired, "supervisor did not repair missing broker and gateway")
    for role in ("broker", "gateway"):
        assert not running[role] & fixture.original[role], f"repair retained the old {role}"
    assert next(iter(running["broker"]))[1] < next(iter(running["gateway"]))[1], "gateway started before broker"
    assert fixture.app_request("OFF") in (zigbee("ACTIVE"), zigbee("IDLE"))
    wait_for(lambda: fixture.app_request("OFF") == zigbee("IDLE"),
             "OFF did not settle after service repair")


def app_exit(fixture):
    fixture.takeover()
    fixture.client.kill()
    fixture.client.wait(timeout=3)
    fixture.assert_handback()


def worker_exit(fixture):
    fixture.takeover()
    with connection(fixture.address) as wire:
        assert send(wire, zigbee("STATUS")) == zigbee("ACTIVE")
        worker = wait_for(fixture.socket_worker, "could not identify the process serving the socket")
        assert fixture.app_request("RENEW") == zigbee("ACTIVE")
        signal_process(worker, signal.SIGKILL)
    fixture.assert_handback(seconds=1.5)


def lifecycle_exit(fixture):
    fixture.takeover()
    fixture.owner.kill()
    fixture.owner.wait(timeout=3)
    fixture.assert_handback(seconds=1.5)


def custodian_exit(fixture):
    fixture.takeover()
    custodian = wait_for(fixture.custodian, "could not identify the independent custodian")
    signal_process(custodian, signal.SIGKILL)
    fixture.assert_handback(seconds=1.5)


def custodian_stall(fixture):
    fixture.takeover()
    custodian = wait_for(fixture.custodian, "could not identify the independent custodian")
    assert fixture.app_request("RENEW") == zigbee("ACTIVE")
    signal_process(custodian, signal.SIGSTOP)
    deadline = time.monotonic() + STALL_SECONDS - 0.5
    while time.monotonic() < deadline:
        assert fixture.app_request("RENEW") == zigbee("ACTIVE"), "live app lost its lease too early"
        assert not fixture.roles_running()["guard"], "guard returned before the stall deadline"
        time.sleep(0.08)
    # The latest renewal is still fresh throughout the handback window.
    fixture.assert_handback(seconds=1.5)


def delayed_guard_takeover(fixture):
    fixture.begin_delayed_takeover()

    def takeover_completed():
        status = fixture.root_request("STATUS")
        running = fixture.roles_running()
        fixture.assert_original_services(running)
        if status == zigbee("ACTIVE"):
            assert not running["guard"], "takeover was active before guard exit"
            return True
        return False

    # One RENEW must suffice. Status polling cannot retry a failed acquisition.
    wait_for(takeover_completed, "takeover did not become active after the original guard exited",
             seconds=LEASE_SECONDS)
    assert (fixture.root / "guard.starts").read_text() == "start\nterm\nexit\n", (
        "takeover did not let the original guard finish handling SIGTERM on its own"
    )


def assert_delayed_handback(fixture):
    assert fixture.roles_running()["guard"] == fixture.original["guard"], "interruption missed the exit delay"
    restored = fixture.assert_handback(seconds=4)
    time.sleep(LEASE_SECONDS)
    assert restored(), "handback did not leave one stock guard with the original services"
    assert (fixture.root / "guard.starts").read_text() == "start\nterm\nexit\nstart\n", (
        "replacement guard started before the original guard finished handling SIGTERM"
    )


def delayed_guard_release(fixture):
    fixture.begin_delayed_takeover()
    assert fixture.app_request("RELEASE") in (zigbee("ACTIVE"), zigbee("IDLE"))
    assert_delayed_handback(fixture)


def delayed_guard_custodian_exit(fixture):
    fixture.begin_delayed_takeover()
    custodian = wait_for(fixture.custodian, "could not identify the independent custodian")
    signal_process(custodian, signal.SIGKILL)
    assert_delayed_handback(fixture)


def delayed_guard_off_during_handback(fixture):
    fixture.begin_delayed_takeover()
    custodian = wait_for(fixture.custodian, "could not identify the independent custodian")
    signal_process(custodian, signal.SIGKILL)

    def handback_holds_launch_fence():
        replacement = fixture.custodian()
        if replacement is None or replacement == custodian:
            return False
        try:
            fcntl.flock(directory, fcntl.LOCK_EX | fcntl.LOCK_NB)
        except BlockingIOError:
            return True
        fcntl.flock(directory, fcntl.LOCK_UN)
        return False

    directory = os.open(fixture.root, os.O_RDONLY | os.O_DIRECTORY)
    try:
        # The replacement has begun settling the original guard under the launch lock.
        wait_for(handback_holds_launch_fence, "replacement custodian did not take the launch lock")
        assert fixture.app_request("OFF") == zigbee("ACTIVE"), "OFF settled before the original guard exited"
        assert fixture.roles_running()["guard"] == fixture.original["guard"], "OFF missed the guard's exit delay"
    finally:
        os.close(directory)
    wait_for(lambda: fixture.app_request("OFF") == zigbee("IDLE"),
             "OFF did not settle after the original guard exited")
    running = fixture.roles_running()
    fixture.assert_original_services(running)
    assert not running["guard"], "handback left a guard running after OFF"
    assert fixture.starts("guard") == 1, "OFF allowed a replacement guard to start"


def app_uninstall(fixture):
    assert "ZIGBEE_TEST_LIVE_HELPER" in os.environ, "uninstall requires the exact installed helper path"
    fixture.takeover()
    directory = os.open(fixture.root, os.O_RDONLY | os.O_DIRECTORY)
    try:
        # Keep the vendor actuator busy while the app identity disappears. The lifecycle
        # must stay alive while the independently observed guard has yet to return.
        fcntl.flock(directory, fcntl.LOCK_EX | fcntl.LOCK_NB)
        fixture.app.rmdir()
        time.sleep(0.4)
        assert fixture.owner.poll() is None, "helper exited before vendor handback"
        assert not fixture.roles_running()["guard"], "blocked handback unexpectedly launched the guard"
        assert fixture.client.poll() is None, "fixture killed the app instead of removing its identity"
    finally:
        os.close(directory)
    fixture.assert_handback(seconds=1.2)
    wait_for(lambda: fixture.owner.poll() is not None, "helper did not retire after handback")
    assert fixture.owner.returncode == 0 and not fixture.binary.exists(), "uninstall did not retire the installed helper"


def pause_release(fixture):
    fixture.pause_takeover()
    assert fixture.app_request("RELEASE") in (zigbee("ACTIVE"), zigbee("IDLE"))
    wait_for(lambda: fixture.app_request("RELEASE") == zigbee("IDLE"), "release did not settle to IDLE")
    assert fixture.guard_resumed(), "release did not resume the original guard before IDLE"


def pause_lease_expiry(fixture):
    fixture.pause_takeover()

    def expired():
        status = fixture.root_request("STATUS")
        return fixture.guard_resumed() and status == zigbee("READY")

    wait_for(expired, "original guard did not resume after expiry during read-only STATUS requests")


def pause_holder_exit(fixture):
    fixture.pause_takeover()
    holder = wait_for(lambda: fixture.helper_process("zigbee-wake"), "could not identify the wake holder")
    assert fixture.app_request("RENEW") == zigbee("ACTIVE")
    signal_process(holder, signal.SIGKILL)
    wait_for(fixture.guard_resumed, "holder exit did not resume the original guard before lease expiry", seconds=1.5)
    assert process_state(holder) is None, "wake holder survived SIGKILL"


def pause_custody_exit(fixture):
    fixture.pause_takeover()
    holder = wait_for(lambda: fixture.helper_process("zigbee-wake"), "could not identify the wake holder")
    custodian = wait_for(fixture.custodian, "could not identify the independent custodian")
    assert fixture.app_request("RENEW") == zigbee("ACTIVE")
    # Freeze the lifecycle parent before either kill so it cannot launch a replacement custodian.
    fixture.owner.send_signal(signal.SIGSTOP)
    owner = fixture.owner.pid, process_start(Path(f"/proc/{fixture.owner.pid}"))
    wait_for(lambda: process_state(owner) == "T", "lifecycle parent did not stop")
    signal_process(custodian, signal.SIGKILL)
    fixture.owner.kill()
    fixture.owner.wait(timeout=3)
    wait_for(lambda: fixture.guard_resumed() and process_state(holder) is None,
             "custodian death did not terminate the holder and resume the original guard", seconds=1.5)


def pause_router_off(fixture):
    fixture.pause_takeover()

    def off_settled():
        reply = fixture.app_request("OFF")
        assert reply in (zigbee("ACTIVE"), zigbee("IDLE")), f"unexpected OFF reply: {reply}"
        running = fixture.roles_running()
        fixture.assert_original_services(running)
        assert running["guard"] <= fixture.original["guard"], "OFF replaced the original guard"
        assert fixture.starts("guard") == 1, "OFF started another guard"
        if reply == zigbee("IDLE"):
            assert not running["guard"], "OFF returned IDLE before the original guard exited"
            return True
        return False

    wait_for(off_settled, "OFF did not settle to IDLE")
    time.sleep(LEASE_SECONDS + 0.2)
    assert off_settled(), "OFF did not leave the original guard absent"


def pause_broker_recovery(fixture):
    fixture.pause_takeover()
    signal_process(next(iter(fixture.original["broker"])), signal.SIGKILL)

    def repaired():
        assert fixture.app_request("RENEW") == zigbee("ACTIVE"), "broker failure lost custody"
        starts = fixture.starts("broker")
        running = fixture.roles_running()
        fixture.assert_original_services(running, roles=("gateway",))
        assert fixture.guard_state(running) == "T", "broker repair resumed the guard"
        brokers = running["broker"]
        assert len(brokers) <= 1 and starts <= 2, "supervisor started duplicate brokers"
        if len(brokers) == 1 and starts == 2:
            assert not brokers & fixture.original["broker"], "broker repair retained the old broker"
            return brokers
        return None

    brokers = wait_for(repaired, "supervisor did not recover the missing broker while paused")
    wait_for(lambda: fixture.app_request("RELEASE") == zigbee("IDLE"), "release did not settle after broker repair")
    running = fixture.roles_running()
    fixture.assert_original_services(running, roles=("gateway",))
    assert fixture.guard_state(running) not in (None, "T", "t"), "original guard did not resume after broker repair"
    assert running["broker"] == brokers and fixture.starts("broker") == 2, "handback changed the recovered broker"


def pause_app_uninstall(fixture):
    assert "ZIGBEE_TEST_LIVE_HELPER" in os.environ, "uninstall requires the exact installed helper path"
    fixture.pause_takeover()
    directory = os.open(fixture.root, os.O_RDONLY | os.O_DIRECTORY)
    try:
        # Hold the handback completion lock so the guard can resume while the helper is still observable.
        fcntl.flock(directory, fcntl.LOCK_EX | fcntl.LOCK_NB)
        assert fixture.app_request("RENEW") == zigbee("ACTIVE")
        fixture.app.rmdir()
        wait_for(fixture.guard_resumed, "uninstall did not resume the original guard before lease expiry",
                 seconds=1.5)
        assert fixture.owner.poll() is None and fixture.binary.exists(), "helper retired before handback settled"
        assert fixture.client.poll() is None, "fixture killed the app instead of removing its identity"
    finally:
        os.close(directory)
    wait_for(lambda: fixture.owner.poll() is not None, "helper did not retire after pause handback")
    assert fixture.owner.returncode == 0 and not fixture.binary.exists(), "uninstall did not retire the installed helper"
    assert fixture.guard_resumed(), "retirement did not leave the original guard running"


def pause_gateway_fallback(fixture):
    fixture.pause_takeover()
    assert fixture.app_request("RENEW") == zigbee("ACTIVE")
    signal_process(next(iter(fixture.original["gateway"])), signal.SIGKILL)

    def restored():
        status = fixture.app_request("STATUS")
        running = fixture.roles_running()
        fixture.assert_original_services(running, roles=("broker",))
        assert running["gateway"] <= fixture.original["gateway"], "helper started a replacement gateway"
        assert fixture.starts("gateway") == 1, "helper relaunched the gateway"
        return (not running["gateway"] and fixture.guard_state(running) not in (None, "T", "t") and
                status == zigbee("UNSUPPORTED"))

    wait_for(restored, "gateway loss did not return supervision to the original guard before lease expiry",
             seconds=1.5)


def status_during_pending_off(fixture):
    # Case 1: OFF while custody is still STARTING (delayed guard exit keeps phase == STARTING).
    fixture.begin_delayed_takeover()
    assert fixture.app_request("OFF") == zigbee("ACTIVE"), "OFF settled before delayed guard exit"
    other_app = fixture.start_peer(APP_UID)
    assert fixture.app_request("STATUS", other_app) == zigbee("ERROR"), (
        "STATUS must report ERROR while OFF is pending in STARTING"
    )
    assert fixture.root_request("STATUS") == zigbee("ERROR"), (
        "root STATUS must report ERROR while OFF is pending in STARTING"
    )
    wait_for(lambda: fixture.app_request("OFF") == zigbee("IDLE"),
             "OFF during STARTING did not settle to IDLE")
    assert not fixture.roles_running()["guard"] and fixture.starts("guard") == 1, (
        "OFF during STARTING relaunched the guard"
    )


def status_during_pending_transition(fixture):
    # Case 2: OFF while custody is MANAGING and the custodian has not yet entered handback.
    fixture.takeover()
    custodian = wait_for(fixture.custodian, "could not identify the independent custodian")
    other_app = fixture.start_peer(APP_UID)
    signal_process(custodian, signal.SIGSTOP)
    wait_for(lambda: process_state(custodian) == "T", "custodian did not stop")
    try:
        assert fixture.app_request("OFF") == zigbee("ACTIVE"), "OFF settled while custodian stopped"
        assert fixture.app_request("STATUS", other_app) == zigbee("ERROR"), (
            "STATUS must report ERROR immediately after OFF in MANAGING"
        )
    finally:
        signal_process(custodian, signal.SIGCONT)
    wait_for(lambda: fixture.app_request("OFF") == zigbee("IDLE"),
             "OFF after MANAGING did not settle to IDLE")
    assert not fixture.roles_running()["guard"] and fixture.starts("guard") == 1, (
        "OFF after MANAGING relaunched the guard"
    )


def status_during_pending_release(fixture):
    # Case 3: RELEASE while custody is MANAGING and the custodian has not yet entered handback.
    fixture.takeover()
    custodian = wait_for(fixture.custodian, "could not identify the independent custodian")
    other_app = fixture.start_peer(APP_UID)
    signal_process(custodian, signal.SIGSTOP)
    wait_for(lambda: process_state(custodian) == "T", "custodian did not stop")
    try:
        assert fixture.app_request("RELEASE") == zigbee("ACTIVE"), "RELEASE settled while custodian stopped"
        assert fixture.app_request("STATUS", other_app) == zigbee("ERROR"), (
            "STATUS must report ERROR immediately after RELEASE in MANAGING"
        )
    finally:
        signal_process(custodian, signal.SIGCONT)
    restored = fixture.assert_handback()
    wait_for(lambda: fixture.app_request("RELEASE") == zigbee("IDLE"),
             "RELEASE did not settle to IDLE")
    assert restored(), "RELEASE did not restore the stock guard"


def stop_custodian(fixture):
    custodian = wait_for(fixture.custodian, "could not identify the independent custodian")
    signal_process(custodian, signal.SIGSTOP)
    wait_for(lambda: process_state(custodian) == "T", "custodian did not stop")
    return custodian


def request_replacement(fixture, staged_sha):
    nonce = "c" * 64
    reply = request(fixture.address, f"GUARDRETIRE APP {nonce} {staged_sha} {NEW_BUILD_ID}")
    assert reply == "OK GUARDRETIRE 1 REQUESTED", f"unexpected GUARDRETIRE reply: {reply}"


def request_replacement_and_wait_worker_exit(fixture, staged_sha):
    with connection(fixture.address) as wire:
        assert send(wire, "PING") == "OK"
        old_worker = wait_for(fixture.socket_worker, "could not identify the worker before replacement")
    request_replacement(fixture, staged_sha)
    wait_for(lambda: process_state(old_worker) is None, "old socket worker did not exit after GUARDRETIRE")
    return old_worker


def replacement_during_custody(fixture):
    assert "ZIGBEE_TEST_LIVE_HELPER" in os.environ, "replacement requires the exact installed helper path"
    fixture.takeover()
    staged_sha = fixture.stage_replacement()
    directory = os.open(fixture.root, os.O_RDONLY | os.O_DIRECTORY)
    try:
        fcntl.flock(directory, fcntl.LOCK_EX | fcntl.LOCK_NB)
        request_replacement_and_wait_worker_exit(fixture, staged_sha)
        time.sleep(0.3)
        assert not fixture.roles_running()["guard"], "blocked handback launched the guard"
        assert fixture.owner.poll() is None, "helper exited before vendor handback"
    finally:
        os.close(directory)
    restored = fixture.assert_handback(seconds=3)
    wait_for(lambda: fixture.socket_ready() and request(fixture.address, "BUILDID") == f"BUILDID {NEW_BUILD_ID}",
             "replacement helper did not take over after Zigbee handback")
    assert restored(), "replacement did not leave the restored stock guard running"
    assert request(fixture.address, "GUARDSTATUS").startswith("OK GUARDSTATUS 0 EMPTY "), (
        "replacement left Guard status non-EMPTY"
    )
    assert not fixture.replacement_record().exists() and not fixture.replacement_tmp().exists(), (
        "replacement left a journal file on disk"
    )
    assert fixture.custodian() is None, "replacement left zigbee-custody running"


def replacement_handback_timeout(fixture):
    assert "ZIGBEE_TEST_LIVE_HELPER" in os.environ, "replacement requires the exact installed helper path"
    fixture.takeover()
    staged_sha = fixture.stage_replacement()
    custodian = stop_custodian(fixture)
    moved = fixture.root / "guard.moved"
    fixture.roles["guard"].rename(moved)
    try:
        started = time.monotonic()
        request_replacement_and_wait_worker_exit(fixture, staged_sha)
        signal_process(custodian, signal.SIGCONT)
        wait_for(fixture.socket_ready, "helper did not recover after Zigbee handback timeout", seconds=6.5)
        elapsed = time.monotonic() - started
        assert elapsed >= 1.8, f"replacement aborted too early ({elapsed:.2f}s), skipping handback wait"
        assert elapsed < 3.5, f"replacement waited past handback deadline into kill grace ({elapsed:.2f}s)"
        assert fixture.owner.poll() is None, "supervisor exited instead of keeping its helper"
        assert request(fixture.address, "BUILDID") == f"BUILDID {OLD_BUILD_ID}", (
            "helper was replaced despite failed Zigbee handback"
        )
        assert request(fixture.address, "GUARDSTATUS").startswith("OK GUARDSTATUS 0 EMPTY "), (
            "aborted replacement did not restore EMPTY Guard status"
        )
        assert not fixture.replacement_record().exists() and not fixture.replacement_tmp().exists(), (
            "aborted replacement left replacement.v1 on disk"
        )
        assert fixture.custodian() is None, "timed-out handback left zigbee-custody running"
        assert fixture.root_request("STATUS") == zigbee("UNSUPPORTED"), (
            "broken vendor layout did not report UNSUPPORTED after handback timeout"
        )
    finally:
        signal_process(custodian, signal.SIGCONT)
        if moved.exists():
            moved.rename(fixture.roles["guard"])


def replacement_wedged_custodian_timeout(fixture):
    assert "ZIGBEE_TEST_LIVE_HELPER" in os.environ, "replacement requires the exact installed helper path"
    fixture.takeover()
    staged_sha = fixture.stage_replacement()
    with connection(fixture.address) as wire:
        assert send(wire, "PING") == "OK"
        old_worker = wait_for(fixture.socket_worker, "could not identify the worker before replacement")
    custodian = wait_for(fixture.custodian, "could not identify the independent custodian")
    # The stall timeout runs from the stop and the kill grace from the request, so nothing slow goes in between.
    started = time.monotonic()
    signal_process(custodian, signal.SIGSTOP)
    try:
        request_replacement(fixture, staged_sha)
        wait_for(lambda: process_state(old_worker) is None, "old socket worker did not exit after GUARDRETIRE")
        wait_for(lambda: process_state(custodian) is None, "wedged custodian was not killed")
        elapsed = time.monotonic() - started
        assert elapsed >= 3.5, f"wedged custodian was killed before kill grace ({elapsed:.2f}s)"
        assert elapsed < STALL_SECONDS - 0.25, (
            f"wedged custodian relied on stall timeout instead of handback kill grace ({elapsed:.2f}s)"
        )
        wait_for(lambda: fixture.socket_ready(timeout=0.2),
                 "helper did not recover after wedged custodian handback timeout")
        assert fixture.owner.poll() is None, "supervisor exited after wedged custodian timeout"
        assert request(fixture.address, "BUILDID") == f"BUILDID {OLD_BUILD_ID}", (
            "helper was replaced after wedged custodian timeout"
        )
        assert request(fixture.address, "GUARDSTATUS").startswith("OK GUARDSTATUS 0 EMPTY "), (
            "aborted replacement after wedged custodian did not restore EMPTY Guard status"
        )
        assert not fixture.replacement_record().exists() and not fixture.replacement_tmp().exists(), (
            "aborted replacement after wedged custodian left replacement.v1 on disk"
        )
        assert fixture.custodian() is None, "wedged custodian survived handback kill grace"
    finally:
        signal_process(custodian, signal.SIGCONT)


def app_uninstall_handback_timeout(fixture):
    assert "ZIGBEE_TEST_LIVE_HELPER" in os.environ, "uninstall requires the exact installed helper path"
    fixture.takeover()
    custodian = stop_custodian(fixture)
    os.chmod(fixture.root, 0o777)
    try:
        started = time.monotonic()
        fixture.app.rmdir()
        signal_process(custodian, signal.SIGCONT)
        time.sleep(0.4)
        assert fixture.owner.poll() is None, "helper retired without waiting for Zigbee handback"
        wait_for(lambda: fixture.owner.poll() is not None,
                 "uninstall did not finish after Zigbee handback timeout", seconds=6.5)
        elapsed = time.monotonic() - started
        assert elapsed >= 1.8, f"uninstall gave up too early ({elapsed:.2f}s)"
        assert fixture.owner.returncode == 0 and not fixture.binary.exists(), (
            "uninstall did not retire the installed helper cleanly"
        )
        assert fixture.custodian() is None, "uninstall timeout left zigbee-custody running"
        assert fixture.helper_process("zigbee-wake") is None, "uninstall timeout left zigbee-wake running"
    finally:
        signal_process(custodian, signal.SIGCONT)
        os.chmod(fixture.root, 0o700)


def router_off_handback_timeout(fixture):
    fixture.takeover()
    custodian = stop_custodian(fixture)
    extra_a = fixture.spawn([fixture.roles["guard"]], cwd=fixture.root)
    extra_b = fixture.spawn([fixture.roles["guard"]], cwd=fixture.root)
    try:
        wait_for(lambda: len(fixture.roles_running()["guard"]) == 2,
                 "fixture did not start duplicate guards")
        assert fixture.app_request("OFF") == zigbee("ACTIVE"), (
            "OFF settled immediately instead of entering handback on duplicate guards"
        )
        assert fixture.root_request("STATUS") == zigbee("ERROR"), (
            "STATUS did not report ERROR while OFF handback was pending"
        )
        started = time.monotonic()
        signal_process(custodian, signal.SIGCONT)
        wait_for(lambda: fixture.app_request("OFF") == zigbee("IDLE"),
                 "ZIGBEESUPERVISE OFF did not settle to IDLE on duplicate guards", seconds=6.5)
        elapsed = time.monotonic() - started
        assert elapsed >= 1.8, f"OFF gave up too early ({elapsed:.2f}s)"
        assert elapsed < 3.5, f"OFF waited past handback deadline into kill grace ({elapsed:.2f}s)"
        assert fixture.custodian() is None, "OFF timeout left zigbee-custody running"
        assert fixture.root_request("STATUS") == zigbee("UNSUPPORTED"), (
            "duplicate guards did not report UNSUPPORTED after OFF settled"
        )
        assert fixture.app_request("RENEW") == zigbee("UNSUPPORTED"), (
            "RENEW succeeded while duplicate guards were still present"
        )
    finally:
        signal_process(custodian, signal.SIGCONT)
        for proc in (extra_a, extra_b):
            proc.kill()
            proc.wait(timeout=3)


def pause_replacement_during_custody(fixture):
    assert "ZIGBEE_TEST_LIVE_HELPER" in os.environ, "replacement requires the exact installed helper path"
    fixture.pause_takeover()
    staged_sha = fixture.stage_replacement()
    directory = os.open(fixture.root, os.O_RDONLY | os.O_DIRECTORY)
    try:
        fcntl.flock(directory, fcntl.LOCK_EX | fcntl.LOCK_NB)
        request_replacement_and_wait_worker_exit(fixture, staged_sha)
        wait_for(fixture.guard_resumed, "replacement did not resume paused guard before handback", seconds=1.5)
        assert fixture.owner.poll() is None, "helper exited before pause handback settled"
    finally:
        os.close(directory)
    wait_for(lambda: fixture.socket_ready() and request(fixture.address, "BUILDID") == f"BUILDID {NEW_BUILD_ID}",
             "replacement helper did not take over after pause handback")
    assert fixture.guard_resumed(), "replacement did not leave the original guard running"
    assert request(fixture.address, "GUARDSTATUS").startswith("OK GUARDSTATUS 0 EMPTY "), (
        "replacement left Guard status non-EMPTY"
    )
    assert not fixture.replacement_record().exists() and not fixture.replacement_tmp().exists(), (
        "replacement left a journal file on disk"
    )
    assert fixture.custodian() is None and fixture.helper_process("zigbee-wake") is None, (
        "replacement left Zigbee helper children running"
    )


def pause_replacement_handback_timeout(fixture):
    assert "ZIGBEE_TEST_LIVE_HELPER" in os.environ, "replacement requires the exact installed helper path"
    fixture.pause_takeover()
    staged_sha = fixture.stage_replacement()
    custodian = stop_custodian(fixture)
    os.chmod(fixture.root, 0o777)
    try:
        started = time.monotonic()
        request_replacement_and_wait_worker_exit(fixture, staged_sha)
        assert fixture.original_guard_state() == "T", "paused guard resumed before replacement drain ran"
        signal_process(custodian, signal.SIGCONT)
        wait_for(fixture.guard_resumed, "aborted replacement did not resume paused guard", seconds=1.5)
        wait_for(fixture.socket_ready, "helper did not recover after pause handback timeout", seconds=6.5)
        elapsed = time.monotonic() - started
        assert elapsed >= 1.8, f"pause replacement aborted too early ({elapsed:.2f}s)"
        assert fixture.owner.poll() is None, "supervisor exited instead of keeping its helper"
        assert request(fixture.address, "BUILDID") == f"BUILDID {OLD_BUILD_ID}", (
            "helper was replaced despite failed pause handback"
        )
        assert request(fixture.address, "GUARDSTATUS").startswith("OK GUARDSTATUS 0 EMPTY "), (
            "aborted pause replacement did not restore EMPTY Guard status"
        )
        assert not fixture.replacement_record().exists() and not fixture.replacement_tmp().exists(), (
            "aborted pause replacement left replacement.v1 on disk"
        )
        assert fixture.custodian() is None and fixture.helper_process("zigbee-wake") is None, (
            "aborted pause replacement left Zigbee helper children running"
        )
        assert fixture.guard_resumed(), "paused guard was not left running"
        assert fixture.root_request("STATUS") == zigbee("UNSUPPORTED"), (
            "broken layout did not report UNSUPPORTED after pause replacement abort"
        )
    finally:
        signal_process(custodian, signal.SIGCONT)
        os.chmod(fixture.root, 0o700)
    assert fixture.root_request("STATUS") == zigbee("READY"), (
        "restored layout did not report READY after pause replacement abort"
    )


def pause_app_uninstall_handback_timeout(fixture):
    assert "ZIGBEE_TEST_LIVE_HELPER" in os.environ, "uninstall requires the exact installed helper path"
    fixture.pause_takeover()
    custodian = stop_custodian(fixture)
    os.chmod(fixture.root, 0o777)
    try:
        started = time.monotonic()
        fixture.app.rmdir()
        assert fixture.original_guard_state() == "T", "paused guard resumed before uninstall drain ran"
        signal_process(custodian, signal.SIGCONT)
        wait_for(fixture.guard_resumed, "uninstall did not resume paused guard", seconds=1.5)
        time.sleep(0.3)
        assert fixture.owner.poll() is None, "helper retired without waiting for pause handback"
        wait_for(lambda: fixture.owner.poll() is not None,
                 "pause uninstall did not finish after Zigbee handback timeout", seconds=6.5)
        elapsed = time.monotonic() - started
        assert elapsed >= 1.8, f"pause uninstall gave up too early ({elapsed:.2f}s)"
        assert fixture.owner.returncode == 0 and not fixture.binary.exists(), (
            "pause uninstall did not retire the installed helper cleanly"
        )
        assert fixture.custodian() is None and fixture.helper_process("zigbee-wake") is None, (
            "pause uninstall left Zigbee helper children running"
        )
        assert fixture.guard_resumed(), "pause uninstall did not leave the original guard running"
    finally:
        signal_process(custodian, signal.SIGCONT)
        os.chmod(fixture.root, 0o700)


def pause_router_off_handback_timeout(fixture):
    fixture.pause_takeover()
    custodian = stop_custodian(fixture)
    os.chmod(fixture.root, 0o777)
    try:
        assert fixture.app_request("OFF") == zigbee("ACTIVE"), (
            "pause OFF settled immediately instead of entering handback on broken layout"
        )
        assert fixture.root_request("STATUS") == zigbee("ERROR"), (
            "STATUS did not report ERROR while pause OFF handback was pending"
        )
        started = time.monotonic()
        signal_process(custodian, signal.SIGCONT)
        wait_for(lambda: fixture.app_request("OFF") == zigbee("IDLE"),
                 "pause ZIGBEESUPERVISE OFF did not settle to IDLE on broken layout", seconds=6.5)
        elapsed = time.monotonic() - started
        assert elapsed >= 1.8, f"pause OFF gave up too early ({elapsed:.2f}s)"
        assert fixture.custodian() is None and fixture.helper_process("zigbee-wake") is None, (
            "pause OFF timeout left Zigbee helper children running"
        )
        assert fixture.root_request("STATUS") == zigbee("UNSUPPORTED"), (
            "broken layout did not report UNSUPPORTED after pause OFF settled"
        )
        assert fixture.app_request("RENEW") == zigbee("UNSUPPORTED"), (
            "RENEW succeeded on broken layout after pause OFF settled"
        )
    finally:
        signal_process(custodian, signal.SIGCONT)
        os.chmod(fixture.root, 0o700)
    assert fixture.root_request("STATUS") == zigbee("READY"), (
        "restored layout did not report READY after pause OFF settled"
    )


def main():
    if sys.argv[1] == "--peer":
        peer(sys.argv[2])
        return
    assert os.geteuid() == 0, "helper lifecycle fixture requires root and distinct socket peer UIDs"
    binary, root, address, *selected = sys.argv[1:]
    root = Path(root).resolve()
    binary = Path(binary).resolve()
    delayed_guard_cases = (delayed_guard_takeover, delayed_guard_release, delayed_guard_custodian_exit,
                           delayed_guard_off_during_handback, status_during_pending_off)
    # A slow TERM handler makes an early IDLE response observable during OFF.
    deferred_term_cases = (*delayed_guard_cases, pause_router_off)
    cases = (unknown_layout, socket_authentication, release, router_off, off_during_handback, lease_expiry,
             app_renewal, service_recovery, app_exit, worker_exit, lifecycle_exit,
             custodian_exit, custodian_stall, app_uninstall, status_during_pending_transition,
             status_during_pending_release, replacement_during_custody, replacement_handback_timeout,
             replacement_wedged_custodian_timeout, app_uninstall_handback_timeout,
             router_off_handback_timeout, *delayed_guard_cases)
    if selected:
        pause_cases = (pause_release, pause_lease_expiry, pause_holder_exit, pause_custody_exit,
                       pause_router_off, pause_broker_recovery, pause_app_uninstall, pause_gateway_fallback,
                       pause_replacement_during_custody, pause_replacement_handback_timeout,
                       pause_app_uninstall_handback_timeout, pause_router_off_handback_timeout)
        available = {case.__name__: case for case in (*cases, *pause_cases)}
        cases = tuple(available[name] for name in selected)
    # The private fixture directory is pinned into the test helper at compile time.
    root.mkdir(mode=0o700, parents=True, exist_ok=True)
    assert not any(root.iterdir()), f"fixture root must start empty: {root}"
    for case in cases:
        try:
            with Fixture(binary, root, address, defer_guard_exit=case in deferred_term_cases) as fixture:
                case(fixture)
        except AssertionError as exc:
            raise AssertionError(f"{case.__name__}: {exc}") from exc
        finally:
            for path in root.iterdir():
                if path.is_dir() and not path.is_symlink():
                    shutil.rmtree(path)
                else:
                    path.unlink()
        print(f"PASS {case.__name__}", flush=True)


if __name__ == "__main__":
    try:
        main()
    except AssertionError as exc:
        print(f"FAIL: {exc}", flush=True)
        sys.exit(1)
