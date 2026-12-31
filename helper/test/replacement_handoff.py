#!/usr/bin/env python3
"""Build helpers for the real app replacement and stale-owner recovery callers.

HAPANELD_INCUMBENT_SOURCE may name an untouched historical source checkout to qualify
an installed incumbent independently of the candidate. The default old role models the
pre-merge worker-owned listener and occupied-FD3 defect; it has no merged recovery owner.
The candidate uses its real main. The ADB choice cases run the incumbent's unmodified
Guard RETIRE and recovery paths with synthetic init properties and listener inventories.
"""
import hashlib
import os
from pathlib import Path
import re
import shutil
import signal
import subprocess
import socket
import sys
import tempfile
import time

def replace_once(text, old, new):
    if text.count(old) != 1:
        raise AssertionError('historical incumbent fixture seam changed: ' + old)
    return text.replace(old, new, 1)

def request(root, command, timeout=3, recovery=False):
    try:
        with socket.socket(socket.AF_UNIX, socket.SOCK_STREAM) as client:
            client.settimeout(timeout)
            client.connect('\0' + (root/'socket').read_text() + ('-adb' if recovery else ''))
            client.sendall((command + '\n').encode())
            return read_reply(client)
    except (OSError, TimeoutError):
        return None


def read_reply(client):
    reply = b''
    while not reply.endswith(b'\n'):
        block = client.recv(4096)
        if not block:
            break
        reply += block
    return reply.decode().rstrip('\n')


def send_without_reply(root, command):
    with socket.socket(socket.AF_UNIX, socket.SOCK_STREAM) as client:
        client.settimeout(3)
        client.connect('\0' + (root/'socket').read_text())
        client.sendall((command + '\n').encode())


INCUMBENT_BUILD = 'b'*64
SUCCESSOR_BUILD = 'a'*64


def replacement_ticket(root, nonce):
    reply = request(root, f'GUARDRETIRE APP_TICKET {nonce} {INCUMBENT_BUILD}')
    match = re.fullmatch(rf'OK GUARDRETIRE 3 TICKET {nonce} ([0-9a-f]{{64}})', reply or '')
    if match is None:
        raise AssertionError(f'expected incumbent ticket for {nonce}, got {reply}')
    return match[1]


def reconcile_ticket(root, nonce, ticket):
    reply = request(root, f'GUARDRETIRE APP_RECONCILE {nonce} {ticket} {INCUMBENT_BUILD}')
    if reply != f'OK GUARDRETIRE 3 FENCED {nonce} {ticket}':
        raise AssertionError(f'expected exact fence for {nonce}, got {reply}')


def test_pre_send_fence(root, sha, setprop):
    first_nonce, second_nonce = 'd'*64, 'f'*64
    first = replacement_ticket(root, first_nonce)
    delayed = f'GUARDRETIRE APP_PRESERVE {first_nonce} {sha} {SUCCESSOR_BUILD} {first}'
    guard_dir = root/'data/local/.hapaneld-guard-db'
    for name in ('replacement.v1', '.replacement.v1.tmp'):
        journal = guard_dir/name
        journal.touch(mode=0o600, exist_ok=False)
        reply = request(root, f'GUARDRETIRE APP_RECONCILE {first_nonce} {first} {INCUMBENT_BUILD}')
        if reply != 'ERR HOLD replacement' or not journal.exists():
            raise AssertionError(f'fence did not preserve unresolved {name}: {reply}')
        journal.unlink()
    with socket.socket(socket.AF_UNIX, socket.SOCK_STREAM) as client:
        client.settimeout(3)
        client.connect('\0' + (root/'socket').read_text())
        client.sendall(delayed.encode())
        subprocess.run([str(setprop), 'ctl.restart', 'adbd'], check=True)
        reconcile_ticket(root, first_nonce, first)
        client.sendall(b'\n')
        if read_reply(client) != 'ERR STALE replacement':
            raise AssertionError('a late first request retired after its successful fence')
    # A lost ticket reply creates no app or replacement journal. Reissue for a fresh attempt.
    send_without_reply(root, f'GUARDRETIRE APP_TICKET {second_nonce} {INCUMBENT_BUILD}')
    second = replacement_ticket(root, second_nonce)
    if first == second:
        raise AssertionError('fresh native attempt reused a fenced ticket')
    reconcile_ticket(root, first_nonce, first)
    if request(root, f'GUARDRETIRE APP_RECONCILE {second_nonce} {second} {SUCCESSOR_BUILD}') != 'ERR STALE replacement':
        raise AssertionError('reconciliation accepted the wrong incumbent build')
    # A ticket belonging to one nonce cannot be revoked by a different nonce.
    reconcile_ticket(root, first_nonce, second)
    if request(root, delayed) != 'ERR STALE replacement':
        raise AssertionError('a late first request invalidated a fresh ticket')
    if (request(root, 'BUILDID') != 'BUILDID ' + INCUMBENT_BUILD or
            '15B3' not in (root/'tcp').read_text()):
        raise AssertionError('fencing a presend attempt changed incumbent or independent ADB')
    return second_nonce, second


def wait_build(root, build):
    deadline = time.monotonic() + 15
    while time.monotonic() < deadline:
        if request(root, 'BUILDID') == 'BUILDID ' + build:
            return
        time.sleep(0.02)
    raise RuntimeError('supervisor did not publish build ' + build)


if sys.argv[1] == '--request':
    reply = request(Path(sys.argv[2]), sys.argv[3])
    if reply is None:
        sys.exit(1)
    print(reply)
    sys.exit(0)

GRANT_FAILURES = ('grant-armed', 'grant-released', 'legacy-open-grant')
EXPIRING = ('expiring', 'safe-expiring')
# A released incumbent answers only the APP request. While the listener already serves 5555 its drain and
# worker-loss recovery find nothing to open, so every outcome must leave ADB listening and adbd unrestarted.
LEGACY_OPEN = ('legacy-open', 'legacy-open-released', 'legacy-open-abort', 'legacy-open-grant')
ADB_CHOICES = ('closed', 'open', 'armed', 'released', 'abort-armed', 'abort-released',
               *GRANT_FAILURES, 'grant-unreadable', 'bare-exit', 'safe-armed', 'safe-late-arm', 'safe-delayed-reap',
               *EXPIRING, 'legacy-open', 'legacy-open-released', 'legacy-open-abort')
if sys.argv[1:] == ['--adb-choices']:
    runs = [subprocess.Popen([sys.executable, __file__, '--adb-choice', choice])
            for choice in ADB_CHOICES if choice not in EXPIRING]
    ordinary = [run.wait() for run in runs]
    expiry = [subprocess.call([sys.executable, __file__, '--adb-choice', choice]) for choice in EXPIRING]
    sys.exit(1 if any(ordinary + expiry) else 0)

if sys.argv[1] == '--adb-choice':
    if sys.argv[2] not in ADB_CHOICES:
        sys.exit('unknown ADB choice')
    with tempfile.TemporaryDirectory(prefix='handoff-') as directory:
        sys.exit(subprocess.call([sys.executable, __file__, directory, sys.argv[2]]))

adb_choice = sys.argv[2] if len(sys.argv) > 2 else None
root = Path(sys.argv[1]).resolve()
candidate = Path(os.environ.get('HAPANELD_CANDIDATE_SOURCE', Path(__file__).resolve().parents[2]))
incumbent = Path(os.environ.get('HAPANELD_INCUMBENT_SOURCE', candidate))
local = root/'data/local'
local.mkdir(parents=True, exist_ok=True)
local.chmod(0o751)
(root/'dev').mkdir(exist_ok=True)
(root/'dev').chmod(0o755)
(root/'app').mkdir(exist_ok=True)
(root/'boot').write_text('123e4567-e89b-12d3-a456-426614174000')
socket_name = 'handoff-' + root.name
(root/'socket').write_text(socket_name)
if adb_choice:
    setprop = root/'setprop'
    setprop.write_text("""#!/bin/sh
cd "${0%/*}" || exit 1
printf '%s' "$2" > "$1" || exit 1
case "$1" in
    ctl.restart)
        printf '%s\n' restart >> restart-attempts
        if [ -e pause-restart ]; then
            : > restart-entered
            while [ ! -e release-restart ]; do sleep 0.01; done
        fi
        printf running > init.svc.adbd
        printf '0: 00000000:15B3 00000000:0000 0A\\n' > tcp
        ;;
    ctl.stop)
        printf stopped > init.svc.adbd
        : > tcp
        ;;
esac
""")
    setprop.chmod(0o700)
    (root/'tcp6').touch()
    initial_action = 'ctl.stop' if adb_choice in ('closed', 'open', 'safe-late-arm') else 'ctl.restart'
    subprocess.run([str(setprop), initial_action, 'adbd'], check=True)

for role, source, build in [('old', incumbent, 'b'*64), ('new', candidate, 'a'*64)]:
    helper = root/role
    shutil.copytree(source/'helper/src', helper/'src')
    remap = {
        '#define GUARD_PARENT "/data/local"': f'#define GUARD_PARENT "{local}"',
        '#define GUARD_APP_HELPER_PARENT "/data/local"': f'#define GUARD_APP_HELPER_PARENT "{local}"',
        '#define HELPER_TRANSACTION_LOCK_PARENT "/dev"': f'#define HELPER_TRANSACTION_LOCK_PARENT "{root}/dev"',
        '"/proc/sys/kernel/random/boot_id"': f'"{root}/boot"',
        '"/data/local/hapaneld-helper"': f'"{local}/hapaneld-helper"',
        '"/data/local/.hapaneld-helper.new"': f'"{local}/.hapaneld-helper.new"',
    }
    if adb_choice:
        remap['#define ADB_RECOVERY_SOCKET "hapaneld-adb-recovery"'] = f'#define ADB_RECOVERY_SOCKET "{socket_name}-adb"'
    for path in (helper/'src').glob('*.[ch]'):
        text = path.read_text()
        for old, new in remap.items():
            text = text.replace(old, new)
        # The default fixture preserves the occupied-FD3 defect in the old role. Qualification
        # can instead name an untouched released source tree, with no behavioral substitutions.
        if role == 'old' and not adb_choice and 'HAPANELD_INCUMBENT_SOURCE' not in os.environ:
            if path.name == 'guard_replacement.c':
                # Historical parent grants published GRANTED before main exported the lease.
                text = replace_once(text, '    if (guard_maintenance_replacement_export_lease() != 0) {\n        char abort_nonce[65] = "";',
                                    '    if (0) {\n        char abort_nonce[65] = "";')
                text = replace_once(text, '    /* FD3 can be /dev/null inherited from su.',
                                    '    if (guard_owner_fd != 3 && fcntl(3, F_GETFD) >= 0) return -1;\n    /* FD3 can be /dev/null inherited from su.')
            if path.name == 'main.c':
                # Historical supervisors kept serving after any grant that did not export the lease.
                text = replace_once(text, 'if (granted == GUARD_REPLACEMENT_NONE) {',
                                    'if (granted != GUARD_REPLACEMENT_READY || guard_maintenance_replacement_export_lease() != 0) {')
                # Historical SO_PEERCRED identifies the accepting worker, whose parent owns
                # the Guard lease. The merged parent-owned listener is not that topology.
                text = replace_once(text,
                                    '    int listener = open_main_listener(may_retire_replaced);\n'
                                    '    if (listener < 0) return 1;\n',
                                    '    int listener = may_retire_replaced;\n')
                text = replace_once(text, '    int recovery = adb_recovery_owner_init() == 0;',
                                    '    int recovery = 0;')
                # The incumbent stands in for a release without custody retries.
                text = replace_once(text,
                                    '        if (!recovery && executor <= 1 && pending_work == GUARD_WORK_NONE',
                                    '        if (0 && !recovery && executor <= 1 && pending_work == GUARD_WORK_NONE')
                text = replace_once(text,
                                    '    _exit(run_daemon(argc, argv, replacement_nonce, listener));',
                                    '    listener = open_main_listener(listener);\n'
                                    '    if (listener < 0) _exit(1);\n'
                                    '    _exit(run_daemon(argc, argv, replacement_nonce, listener));')
        path.write_text(text)
    sources = sorted((helper/'src').glob('*.c'))
    # Released helpers before props.c read properties through a getprop child.
    getprop_child = adb_choice and not (helper/'src/props.c').exists()
    if adb_choice and not getprop_child:
        sources.remove(helper/'src/props.c')
        sources.append(candidate/'helper/test/props_fixture.c')
    grant_fault = role == 'old' and adb_choice in GRANT_FAILURES
    if grant_fault:
        fault = root/'grant_fault.c'
        fault.write_text(r'''#include <errno.h>
#include <fcntl.h>
#include <string.h>
#include <unistd.h>
int __real_renameat(int olddir, const char *old, int newdir, const char *new);
int __wrap_renameat(int olddir, const char *old, int newdir, const char *new) {
    if (!strcmp(old, ".replacement.v1.tmp") && !strcmp(new, "replacement.v1") &&
        faccessat(newdir, new, F_OK, 0) == 0) {
        int marker = open(PROPS_FIXTURE_DIR "/grant-write-refused", O_WRONLY | O_CREAT | O_EXCL, 0600);
        if (marker >= 0) { close(marker); errno = EIO; return -1; }
    }
    return __real_renameat(olddir, old, newdir, new);
}
''')
        sources.append(fault)
    missing_journal = role == 'old' and adb_choice == 'grant-unreadable'
    if missing_journal:
        fault = root/'missing_journal.c'
        fault.write_text(r'''#include "guard_maintenance.h"
#include <stdio.h>
#define JOURNAL_DIR PROPS_FIXTURE_DIR "/data/local/.hapaneld-guard-db/"
int __real_guard_maintenance_replacement_parent_grant(char nonce[65]);
int __wrap_guard_maintenance_replacement_parent_grant(char nonce[65]) {
    /* The supervisor has reaped the worker that acknowledged the request. */
    rename(JOURNAL_DIR "replacement.v1", JOURNAL_DIR "replacement.unavailable");
    return __real_guard_maintenance_replacement_parent_grant(nonce);
}
''')
        sources.append(fault)
    bare_exit = role == 'old' and adb_choice == 'bare-exit'
    if bare_exit:
        fault = root/'bare_exit.c'
        fault.write_text(r'''#include "guard_maintenance.h"
#include <sys/socket.h>
#include <unistd.h>
int __real_accept(int sockfd, struct sockaddr *addr, socklen_t *addrlen);
int __wrap_accept(int sockfd, struct sockaddr *addr, socklen_t *addrlen) {
    int fd = __real_accept(sockfd, addr, addrlen);
    if (fd >= 0 && !unlink(PROPS_FIXTURE_DIR "/exit-worker")) _exit(GUARD_REPLACEMENT_EXIT);
    return fd;
}
''')
        sources.append(fault)
    late_arm = role == 'old' and adb_choice == 'safe-late-arm'
    if late_arm:
        fault = root/'late_arm.c'
        fault.write_text(r'''#include "guard_maintenance.h"
#include <unistd.h>
_Noreturn void __real__exit(int status);
_Noreturn void __wrap__exit(int status) {
    if (status == GUARD_REPLACEMENT_EXIT && !unlink(PROPS_FIXTURE_DIR "/pause-retire")) {
        while (access(PROPS_FIXTURE_DIR "/release-retire", F_OK)) usleep(10000);
    }
    __real__exit(status);
}
''')
        sources.append(fault)
    delayed_reap = role == 'old' and adb_choice == 'safe-delayed-reap'
    if delayed_reap:
        fault = root/'delayed_reap.c'
        fault.write_text(r'''#include <fcntl.h>
#include <signal.h>
#include <sys/wait.h>
#include <unistd.h>
static pid_t delayed;
int __real_kill(pid_t pid, int signal);
pid_t __real_waitpid(pid_t pid, int *status, int options);
int __wrap_kill(pid_t pid, int signal) {
    if (signal == SIGKILL && !unlink(PROPS_FIXTURE_DIR "/delay-reap")) delayed = pid;
    return __real_kill(pid, signal);
}
pid_t __wrap_waitpid(pid_t pid, int *status, int options) {
    if (pid == delayed && access(PROPS_FIXTURE_DIR "/allow-reap", F_OK)) return 0;
    pid_t done = __real_waitpid(pid, status, options);
    if (pid == delayed && done == pid) {
        int marker = open(PROPS_FIXTURE_DIR "/guardian-reaped", O_WRONLY | O_CREAT, 0600);
        if (marker >= 0) close(marker);
    }
    return done;
}
''')
        sources.append(fault)
    command = ['cc', '-O1', '-g', '-Wall', '-Wextra', '-Werror', '-Wno-format-truncation',
               '-DHAPANELD_BUILD_ID="'+build+'"',
               '-DSOCK_NAME="'+socket_name+'"', '-DAPP_DATA="'+str(root/'app')+'"',
                '-I'+str(helper/'src'), *map(str, sources),
               '-lpthread', '-o', str(root/role/'helper')]
    if 'HAPANELD_VERIFIER_BLOB' in (helper/'src/sysctl.c').read_text():
        verifier = candidate/'helper/build/apk-verifier.jar'
        if not verifier.is_file():
            subprocess.run(['make', '-C', str(candidate/'helper'), 'build/apk-verifier.jar'], check=True)
        command.insert(1, f'-DHAPANELD_VERIFIER_BLOB="{verifier}"')
    if grant_fault:
        command.insert(1, '-Wl,--wrap=renameat')
    if missing_journal:
        command.insert(1, '-Wl,--wrap=guard_maintenance_replacement_parent_grant')
    if bare_exit:
        command.insert(1, '-Wl,--wrap=accept')
    if late_arm:
        command.insert(1, '-Wl,--wrap=_exit')
    if delayed_reap:
        command[1:1] = ['-Wl,--wrap=kill', '-Wl,--wrap=waitpid']
    if adb_choice:
        if adb_choice in EXPIRING:
            command.insert(1, '-DADB_RECOVERY_LEASE_MS=600')
        for name, path in {
            'ADB_RECOVERY_DIRECTORY': root/'recovery',
            'ADB_RECOVERY_FENCE_PARENT': root,
            'ADB_RECOVERY_TCP': root/'tcp',
            'ADB_RECOVERY_TCP6': root/'tcp6',
            'ADB_RECOVERY_SETPROP': setprop,
            'PROPS_FIXTURE_DIR': root,
        }.items():
            command.insert(1, f'-D{name}="{path}"')
        if getprop_child:
            getprop = root/'getprop'
            getprop.write_text('#!/bin/sh\ncd "${0%/*}" || exit 1\ncat "$1" 2>/dev/null\necho\n')
            getprop.chmod(0o700)
            command.insert(1, f'-DADB_RECOVERY_GETPROP="{getprop}"')
    subprocess.run(command, check=True, stdout=subprocess.DEVNULL)
shutil.copyfile(root/'old/helper', local/'hapaneld-helper')
(local/'hapaneld-helper').chmod(0o700)
shutil.copyfile(root/'new/helper', root/'asset')
(root/'asset').chmod(0o700)
launch = 'exec 3</dev/null; exec "$1" --supervise'
process = subprocess.Popen(['bash', '-c', launch, 'handoff', str(local/'hapaneld-helper')],
                           stdin=subprocess.DEVNULL, stdout=subprocess.DEVNULL,
                           stderr=subprocess.DEVNULL, start_new_session=True)
(root/'incumbent.pid').write_text(str(process.pid))
print('real incumbent started', process.pid, flush=True)

if adb_choice:
    try:
        wait_build(root, 'b'*64)
        status = request(root, 'STATUS')
        if status != 'READY 1 ' + 'b'*64 + ' 0 0 0':
            raise RuntimeError(f'incumbent did not acquire recovery custody: {status}')
        abort = adb_choice in ('abort-armed', 'abort-released', 'legacy-open-abort')
        missing_journal = adb_choice == 'grant-unreadable'
        grant_failure = adb_choice in GRANT_FAILURES
        bare_exit = adb_choice == 'bare-exit'
        nonce = 'c'*64
        if adb_choice not in ('closed', 'open', 'safe-late-arm', 'legacy-open'):
            reply = request(root, 'ARM ' + nonce)
            if reply != 'OK' or (root/'tcp').read_text():
                raise RuntimeError(f'live ARM did not close the listener: {reply}')
            if adb_choice in ('released', 'abort-released', 'grant-released', 'grant-unreadable',
                              'bare-exit', 'safe-delayed-reap', *LEGACY_OPEN):
                if request(root, 'RECOVER ' + nonce) != 'OK' or not (root/'tcp').read_text():
                    raise RuntimeError('live RECOVER did not reopen the listener')
                # The app's Network ADB OFF uses init to clear the port after give-back. The owner whose
                # Network ADB stays ON keeps the given-back listener, with the lease ever armed.
                if adb_choice not in LEGACY_OPEN:
                    subprocess.run([str(setprop), 'ctl.stop', 'adbd'], check=True)
            if adb_choice in EXPIRING:
                (root/'pause-restart').touch()
                # Only the independent guardian can now observe expiry and begin reopening.
                os.kill(process.pid, signal.SIGSTOP)
                deadline = time.monotonic() + 10
                while not (root/'restart-entered').exists():
                    if time.monotonic() >= deadline:
                        raise RuntimeError('independent guardian did not reach the restart barrier')
                    time.sleep(0.01)
                os.kill(process.pid, signal.SIGCONT)
        if bare_exit:
            exit_marker = root/'exit-worker'
            exit_marker.touch()
            if request(root, 'BUILDID') or exit_marker.exists():
                raise RuntimeError('socket worker did not exit without acknowledging RETIRE')
            wait_build(root, 'b'*64)
            if '15B3' not in (root/'tcp').read_text():
                print('FAIL: bare replacement exit must preserve genuine worker-loss recovery')
                sys.exit(1)
            print('PASS: genuine worker loss recovers after a bare replacement exit')
            sys.exit(0)
        stage = local/'.hapaneld-helper.new'
        journal = local/'.hapaneld-guard-db/replacement.v1'
        if adb_choice == 'closed':
            status_before = request(root, 'GUARDSTATUS')
            caps_before = request(root, 'GUARDCAPS')
            reply = request(root, 'GUARDRETIRE APP_CAPS')
            if reply != 'OK GUARDRETIRE 3 APP_PRESERVE':
                raise RuntimeError(f'incumbent did not advertise safe retirement: {reply}')
            if (request(root, 'BUILDID') != 'BUILDID ' + 'b'*64 or
                    request(root, 'GUARDSTATUS') != status_before or
                    request(root, 'GUARDCAPS') != caps_before or stage.exists() or journal.exists() or
                    journal.with_name('.replacement.v1.tmp').exists() or (root/'tcp').read_text() or
                    (root/'network-adb-recovery.fence').exists()):
                raise RuntimeError('capability query changed incumbent, Guard or listener state')
        if abort:
            # Keep the exact stage identity valid through the grant, then make execve fail.
            stage.write_text(f'#!{root}/missing-interpreter\n')
            stage.chmod(0o700)
        else:
            shutil.copy(root/'asset', stage)
        sha = hashlib.sha256(stage.read_bytes()).hexdigest()
        if adb_choice == 'closed':
            status_before = request(root, 'GUARDSTATUS')
            stage_before = stage.stat()
            for malformed in (
                f"APP_PRESERVE {'d'*63} {sha} {'a'*64}",
                f"APP_PRESERVE {'d'*64} invalid {'a'*64}",
                f"APP_PRESERVE {'d'*64} {sha} {'A'*64}",
                f"APP_PRESERVE {'d'*64} {sha}",
                f"APP_PRESERVE {'d'*64} {sha} {'a'*64} extra",
                f"APP_TICKET {'d'*63} {'b'*64}",
                f"APP_RECONCILE {'d'*64} {'A'*64} {'b'*64}",
                f"APP_RECONCILE {'d'*64} {'e'*64}",
                f"APP_SAFE {'d'*64} {sha} {'a'*64}",
                "APP_CAPS extra",
                f"APP_CAPS {'d'*64} {sha} {'a'*64}",
            ):
                if request(root, 'GUARDRETIRE ' + malformed) != 'ERR ARGS retire':
                    raise RuntimeError(f'incumbent accepted malformed retirement: {malformed}')
            if (request(root, 'BUILDID') != 'BUILDID ' + 'b'*64 or
                    request(root, 'GUARDSTATUS') != status_before or journal.exists() or
                    journal.with_name('.replacement.v1.tmp').exists() or
                    stage.stat() != stage_before or (root/'tcp').read_text()):
                raise RuntimeError('malformed retirement changed incumbent or staged state')
        intent = ('APP_PRESERVE' if adb_choice.startswith('safe-') or
                  adb_choice in ('closed', 'open', 'abort-released') else 'APP')
        if adb_choice == 'safe-late-arm':
            (root/'pause-retire').touch()
        if adb_choice == 'safe-delayed-reap':
            (root/'delay-reap').touch()
        retirement_nonce = 'd'*64
        ticket = None
        if adb_choice == 'open':
            retirement_nonce, ticket = test_pre_send_fence(root, sha, setprop)
        elif adb_choice in ('safe-armed', 'safe-late-arm'):
            ticket = replacement_ticket(root, retirement_nonce)
        retire_command = f'GUARDRETIRE {intent} {retirement_nonce} {sha} {SUCCESSOR_BUILD}'
        if ticket is not None:
            retire_command += f' {ticket}'
        restarts = root/'restart-attempts'
        before_retire = restarts.read_bytes() if restarts.exists() else b''
        if adb_choice == 'safe-armed':
            send_without_reply(root, retire_command)
        reply = request(root, retire_command)
        if adb_choice in ('safe-armed', 'safe-expiring'):
            if reply != 'ERR BUSY replacement':
                raise RuntimeError(f'active ADB recovery did not defer before publication: {reply}')
            if (journal.exists() or journal.with_name('.replacement.v1.tmp').exists() or
                    request(root, 'BUILDID') != 'BUILDID ' + 'b'*64 or (root/'tcp').read_text()):
                raise RuntimeError('deferred replacement changed the incumbent or ADB listener')
            if adb_choice == 'safe-armed':
                reconcile_ticket(root, retirement_nonce, ticket)
            if adb_choice == 'safe-expiring':
                (root/'release-restart').touch()
                deadline = time.monotonic() + 10
                while not (root/'tcp').read_text() and time.monotonic() < deadline:
                    time.sleep(0.01)
            else:
                if request(root, 'BEAT ' + nonce) != 'OK' or (root/'tcp').read_text():
                    raise RuntimeError('deferred replacement disrupted the live lease')
                if request(root, 'RECOVER ' + nonce) != 'OK':
                    raise RuntimeError('ordinary lease release stopped working after deferral')
            if not (root/'tcp').read_text() or request(root, 'BUILDID') != 'BUILDID ' + 'b'*64:
                raise RuntimeError('ordinary recovery failed while the incumbent remained live')
            before_retire = restarts.read_bytes()
            fresh_command = f"GUARDRETIRE {intent} {'f'*64} {sha} {SUCCESSOR_BUILD}"
            if adb_choice == 'safe-armed':
                if request(root, retire_command) != 'ERR STALE replacement':
                    raise AssertionError('a lost BUSY request survived exact reconciliation')
                fresh_command += ' ' + replacement_ticket(root, 'f'*64)
            deadline = time.monotonic() + 10
            while time.monotonic() < deadline:
                reply = request(root, fresh_command)
                if reply != 'ERR BUSY replacement':
                    break
                time.sleep(0.02)
        if reply != 'OK GUARDRETIRE 1 REQUESTED':
            raise RuntimeError(f'live replacement refused: {reply}')
        if adb_choice == 'safe-late-arm':
            reconcile = f'GUARDRETIRE APP_RECONCILE {retirement_nonce} {ticket} {INCUMBENT_BUILD}'
            with socket.socket(socket.AF_UNIX, socket.SOCK_STREAM) as client:
                client.settimeout(0.15)
                client.connect('\0' + (root/'socket').read_text())
                client.sendall((reconcile + '\n').encode())
                try:
                    if read_reply(client) != 'ERR HOLD replacement':
                        raise AssertionError('reconcile fenced a durable retirement')
                except TimeoutError:
                    # The admitted worker holds guard_lock until it exits.
                    if not journal.exists():
                        raise AssertionError('journal absent during the admitted retirement')
            if request(root, 'ARM ' + nonce, recovery=True) != 'OK' or (root/'tcp').read_text():
                raise RuntimeError('failed to arm via the incumbent between ACK and worker exit')
            (root/'release-retire').touch()
            deadline = time.monotonic() + 15
            while journal.exists() and time.monotonic() < deadline:
                time.sleep(0.02)
            wait_build(root, 'b'*64)
            if (journal.exists() or (root/'tcp').read_text() or
                    request(root, 'BEAT ' + nonce) != 'OK'):
                raise RuntimeError('rollback disrupted the lease armed after publication')
            if request(root, 'RECOVER ' + nonce) != 'OK':
                raise AssertionError('restarted worker did not resume ordinary recovery')
            if request(root, retire_command) != 'ERR STALE replacement':
                raise AssertionError('restarted worker accepted a ticket from its predecessor')
            reconcile_ticket(root, retirement_nonce, ticket)
            print('PASS: APP_PRESERVE rolls back a late ARM with its lease intact and fences the old worker ticket')
            sys.exit(0)
        if adb_choice == 'safe-delayed-reap':
            deadline = time.monotonic() + 15
            while journal.exists() and time.monotonic() < deadline:
                time.sleep(0.02)
            wait_build(root, 'b'*64)
            if journal.exists() or (root/'delay-reap').exists():
                raise RuntimeError('intentional guardian drain did not reach delayed OLD rollback')
            (root/'allow-reap').touch()
            deadline = time.monotonic() + 10
            while not (root/'guardian-reaped').exists() and time.monotonic() < deadline:
                time.sleep(0.02)
            if (not (root/'guardian-reaped').exists() or
                    request(root, 'STATUS', recovery=True) != 'READY 1 ' + 'b'*64 + ' 0 1 0' or
                    (root/'tcp').read_text() or restarts.read_bytes() != before_retire):
                raise RuntimeError('delayed reap was mistaken for unexpected guardian loss')
            if request(root, 'ARM ' + 'e'*64) != 'OK':
                raise RuntimeError('incumbent did not resume lease service after delayed reap')
            print('PASS: APP_PRESERVE preserves closed ADB after delayed guardian reap and OLD rollback')
            sys.exit(0)
        if adb_choice == 'expiring':
            # A premature replacement reaches the socket while the actual reopen is still blocked.
            deadline = time.monotonic() + 0.4
            while time.monotonic() < deadline:
                if request(root, 'BUILDID', timeout=0.05) == 'BUILDID ' + 'a'*64:
                    raise AssertionError('replacement killed the expiring guardian before ADB reopened')
                time.sleep(0.01)
            (root/'release-restart').touch()
        if abort:
            deadline = time.monotonic() + 15
            while journal.exists() and time.monotonic() < deadline:
                time.sleep(0.02)
            if journal.exists():
                raise RuntimeError('supervisor did not roll back the accepted replacement')
        if grant_failure or missing_journal:
            marker = root/'grant-write-refused' if grant_failure else journal.with_suffix('.unavailable')
            deadline = time.monotonic() + 15
            while not marker.exists() and time.monotonic() < deadline:
                time.sleep(0.02)
            if not marker.exists():
                raise RuntimeError('supervisor did not reach the grant fault')
        rejected = abort or grant_failure or missing_journal
        wait_build(root, ('b' if rejected else 'a')*64)
        opened = '15B3' in (root/'tcp').read_text()
        expected_open = adb_choice in ('armed', 'open', *EXPIRING, 'abort-armed', 'grant-armed', 'safe-armed',
                                       *LEGACY_OPEN)
        if opened != expected_open:
            print(f'FAIL: replacement must preserve ADB choice for {adb_choice}')
            sys.exit(1)
        if adb_choice == 'open' and (root/'network-adb-recovery.fence').exists():
            print('FAIL: replacement must leave firmware-open ADB without a recovery fence')
            sys.exit(1)
        if ((intent == 'APP_PRESERVE' or adb_choice in LEGACY_OPEN) and
                (restarts.read_bytes() if restarts.exists() else b'') != before_retire):
            raise RuntimeError(f'ADB restarted during {intent} handoff for {adb_choice}')
        if rejected and request(root, 'ARM ' + 'e'*64) != 'OK':
            raise RuntimeError('incumbent did not resume lease service after the abort')
        if grant_failure:
            if journal.exists():
                print('FAIL: failed grant left the exact request fenced')
                sys.exit(1)
            if request(root, f"GUARDRETIRE APP {'f'*64} {sha} {'a'*64}") != 'OK GUARDRETIRE 1 REQUESTED':
                raise RuntimeError('incumbent did not accept a fresh request after the failed grant')
            wait_build(root, 'a'*64)
        print(f'PASS: {intent} replacement preserves ADB choice for {adb_choice}')
    finally:
        try:
            os.killpg(process.pid, signal.SIGKILL)
        except ProcessLookupError:
            pass
        process.wait()
