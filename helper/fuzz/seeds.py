#!/usr/bin/env python3
"""Generate deterministic command and transport seeds from the production verb manifest.

Reading the manifest here prevents corpus omissions; this is corpus construction, not an assertion
about source spelling or a substitute for caller-level behavioral checks.
"""
import hashlib
from pathlib import Path
import re
import sys

here = Path(__file__).resolve().parent
out = Path(sys.argv[1])
out.mkdir(parents=True, exist_ok=True)
for previous in out.iterdir():
    if previous.is_file():
        previous.unlink()
verbs = re.findall(r'^COMMAND\((\w+),', (here.parent / 'src/commands.def').read_text(), re.M)
h = '1' * 64
boot = hashlib.sha256(b'hapaneld-guard-boot-v1\0' + b'00000000-0000-0000-0000-000000000000').hexdigest()
pkg = 'io.homeassistant.companion.android.minimal'
args = {
    'RGB': '1 2 3', 'BTN': '5', 'LED': '/sys/class/leds/red/brightness 255',
    'LEDCHECK': '/sys/class/leds/red/brightness',
    'SCREEN': 'ON', 'KEYEVENT': 'SLEEP', 'BLSET': '127',
    'LOGCATDUMP': '300', 'RELOAD': 'com.example.app', 'START': 'com.example.app/.Main',
    'SETHOME': 'com.example.app/.Home', 'APPSTATE': 'com.example.app',
    'STOP': 'com.eWeLinkControlPanel', 'DISABLE': 'com.eWeLinkControlPanel',
    'ENABLE': 'com.eWeLinkControlPanel', 'OVERLAY': 'com.example.app deny',
    'GRANT': 'io.panelassistant.android WRITESETTINGS',
    'INSTALL': '/data/user/0/io.panelassistant.android/files/helper-install-staging/update.apk',
    'INSTALLSTREAM': '3', 'INSTALLSTREAMUPGRADE': '3',
    'INSTALLSTREAM2': '3', 'INSTALLSTREAMUPGRADE2': '3',
    'INSTALLGC': '/data/user/0/io.panelassistant.android/files/helper-install-staging/update.apk',
    'COMPANIONBACKUP': pkg,
    'COMPANIONRESTORE': f'{pkg} 3 0 0',
    'GUARDPREPARE': f'{h} {boot} {h} 8 {h} 14 2 {h} {h} 900000 2 3 {h}',
    'GUARDDEFINE': f'{h} 1 A 3 {h} 568 1 14 14',
    'GUARDSTREAM': f'{h} 2 A 3 {h}', 'GUARDACTION': f'{h} 6 CAPTURE_BASELINE',
    'GUARDHEALTH': f'{h} 9 {boot} B {h} 569 15 OK 2 {h} {h} PRESENT NA',
    'GUARDREFUSAL': f'{h} 12 {boot} A {h} 568 PRIMARY_ABOVE_MAXIMUM_WITHOUT_PREMIGRATE',
    'GUARDEVIDENCE': h, 'GUARDCANCEL': f'{h} 1', 'GUARDRETIRE': f'APP {h} {h} {h}',
    'WATCH': '/dev/input/event0 1', 'GPIOWATCH': '0', 'DENSITY': '240',
    'FONTSCALE': '1.15', 'BOOTCHIME': 'RESTORE 1 1 1 7 7', 'GOV': 'schedutil',
    'GOVREAD': 'CURRENT', 'RELAYREAD': 'RELAY COUNT',
    'ZIGBEESUPERVISE': 'STATUS',
    'GPIOREAD': '0', 'GFXINFO': 'SELF', 'COMPILE': 'SELF',
    'WEBVIEWFLAGS': 'gpu_memory_mb=128 gpu_program_cache_kb=16384',
    'ARM': h, 'BEAT': h, 'RECOVER': h, 'RENEW': h, 'SHELL': '100 3',
    'PA_REPAIR': '1 0', 'PA_HOME': '1 repair', 'PA_VENDOR': 'setup', 'PA_RESTORE': 'vendor',
    'PA_OBSERVE': 'move', 'PA_HANDBACK': 'component com.example.home/.Home',
}
noargs = set('COMPANIONSTATUS ZIGBEECONTAIN OFF LEDPROBE BLPOWER BLREAD SCREENCAP LOGCATCAPS LOGCAT COMPANIONCAPS BUILDID GUARDCAPS GUARDSELF GUARDSTATUS INPUTV2 INPUTV3 WATCHRESET SUBSCRIBE GPIOV1 GPIORESET GPIOSUBSCRIBE REBOOT ZIGBEESTATE ZIGBEEHEALTH ZIGBEECRASHES ZIGBEEPROBE ZIGBEEROLE WIFISTATUS ADBSTATE PERFDUMP CHT8305 VI530X STKI2C EMMCSTAT VERSION PING CDPSTATE ADBRECOVERYENSURE STATUS PA_IDENTITY PA_ADMIN EZSPSTOP EZSPSTATUS'.split())
assert set(verbs) == set(args) | noargs, 'Add a reviewed argument seed/no-argument declaration for new verbs'

def put(name, value):
    (out / name).write_bytes(value if isinstance(value, bytes) else value.encode())

variants = {
    'LED': [
        '/sys/class/leds/led_r/brightness o',
        '/sys/class/adw/adwdev/adwred o',
        '/sys/class/leds/../backlight/brightness 0',
        '/sys/class/leds/avs-pwm-led/avsux_select 1',
        '/sys/class/leds/red/uevent change',
        '/sys/class/leds/red/brightness ' + 'a' * 17,
        '/sys/class/leds/red/brightness 1 extra',
    ],
    'LEDCHECK': [
        '/sys/class/adw/adwdev/adwred',
        '/sys/class/leds/../backlight/brightness',
        '/sys/class/leds/avs-pwm-led/custom_animation',
        '/sys/class/leds/red/brightness extra',
    ],
    'ZIGBEESUPERVISE': ['RENEW', 'RELEASE', 'OFF'],
    'KEYEVENT': ['WAKEUP'], 'SCREEN': ['OFF'], 'DENSITY': ['', 'reset'],
    'FONTSCALE': ['', 'reset'], 'GOVREAD': ['AVAILABLE'], 'REBOOT': ['RECOVERY'],
    'BOOTCHIME': ['SILENCE'], 'OVERLAY': ['com.example.app allow', 'com.example.app default'],
    'WEBVIEWFLAGS': ['CLEAR', 'raster_mode=cpu raster_threads=2', 'raster_mode=auto'],
    'GRANT': ['io.panelassistant.android ' + capability for capability in
              ('NOTIFICATIONS', 'MICROPHONE', 'CAMERA', 'OVERLAY', 'BATTERY', 'ACCESSIBILITY')],
    'COMPANIONRESTORE': [f'{pkg} 3 0 0 EXPECT {h} -'],
    'GUARDRETIRE': [f'TERMINAL {h} 1 {h}'],
    'GUARDACTION': [f'{h} 1 ' + action for action in
                    ('WITHHOLD_PREMIGRATE', 'RESTORE_PREMIGRATE', 'FINALIZE')],
    # Typed Panel Assistant commands: every table value, then an over-long component, two slashes,
    # an extra token and a value outside the table.
    'PA_REPAIR': ['0 0', '0 1', '1 1', '1 0 extra', '2 0', '1 yes'],
    'PA_HOME': ['0 repair', '1 deferred', '1 repair extra', '2 repair', '1 restore'],
    'PA_VENDOR': ['setup extra', 'restore'],
    'PA_RESTORE': ['display', 'vendor extra', 'shelly'],
    'PA_OBSERVE': ['recovery', 'move extra', 'logs'],
    'PA_HANDBACK': ['vendor', 'component com.example.' + 'a' * 140 + '/.Home', 'component com.example/a/b',
                    'component com.example.home/.Home extra', 'component android/.Resolver',
                    'component com.android.systemui/.Home', 'other com.example.home/.Home'],
}
summary = ['verb\tseed_count\tclasses']
for verb in verbs:
    valid = verb + (' ' + args[verb] if verb in args else '')
    cases = [('syntax', valid + '\n'), ('missing', verb + '\n'),
             ('extra', valid + ' extra\n'), ('nul', valid.encode() + b'\0ignored\n'),
             ('crlf', valid + '\r\n')]
    for value in ('-1', '0', '1', '65535', '65536', '2147483647', '2147483648',
                  '18446744073709551615', '18446744073709551616', ';|`$()&<>'):
        cases.append(('arg-' + str(len(cases)), verb + ' ' + value + '\n'))
    for length in (511, 512, 513, 1024, 8192):
        cases.append((f'length-{length}', (verb + ' ').ljust(length, 'A') + '\n'))
    if verb == 'SHELL':
        cases += [('body', valid + '\nabc'),
                  ('body-verbs', 'SHELL 100 9\nPING\nOFF\nPING\n'),
                  ('body-nul', b'SHELL 100 3\na\x00b'),
                  ('body-short', 'SHELL 100 4\nabc'),
                  ('bad-timeout', 'SHELL 180001 3\nabc'),
                  ('bad-count', 'SHELL 100 65537\nabc'),
                  ('extra-header-token', 'SHELL 100 3 extra\nabc')]
    cases += [(f'variant-{i}', verb + ' ' + argument + '\n')
              for i, argument in enumerate(variants.get(verb, []))]
    for name, value in cases:
        put(verb + '-' + name, value)
    summary.append(f'{verb}\t{len(cases)}\tsyntax,missing,extra,nul,crlf,numeric,metachar,line-boundary')
# Multi-command seeds get beyond isolated argument rejection into private Guard state parsers.
prepare = 'GUARDPREPARE ' + args['GUARDPREPARE'] + '\n'
put('guard-prepare-define', prepare + 'GUARDDEFINE ' + args['GUARDDEFINE'] + '\nGUARDSTATUS\n')
put('guard-prepare-cancel', prepare + 'GUARDCANCEL ' + args['GUARDCANCEL'] + '\nGUARDSTATUS\n')
put('guard-prepare-stream', prepare + 'GUARDDEFINE ' + args['GUARDDEFINE'] + '\nGUARDSTREAM ' + args['GUARDSTREAM'] + '\nabc\n')
put('recovery-admitted-sequence', f'VERSION\nBUILDID\nARM {h}\nPING\n')
put('recovery-header-control', b'STATUS\x01\nPING\n')
put('recovery-header-overflow-body', 'SHELL ' + '1' * 600 + '\nPING\nOFF\n')
put('transport-reply-flood', 'PING\n' * 1500)
put('transport-overlong-recovery', 'X' * 8192 + '\nPING\n')
put('transport-binary', b'\xff\xfe\x00\x01\r\nRGB 1 2 3\x00OFF\n')
# Interactive 0x01 fixtures reach GUARDSTREAM, COMPANIONRESTORE, and all ZIGBEECONTAIN branches.
put('interactive-guardstream-apk-a', b'\x01\x00\x00PK\x03\x04dummy-apk-a')
put('interactive-guardstream-apk-b-badsha', b'\x01\x00\x06PK\x03\x04dummy-apk-b')
put('interactive-guardstream-settings-valid', b'\x01\x00\x01S2\n6b|696e74|31\n7a|737472696e67|6869\n')
put('interactive-guardstream-settings-unsorted', b'\x01\x00\x01S2\n7a|696e74|31\n6b|696e74|32\n')
put('interactive-guardstream-settings-extra-byte', b'\x01\x00\x11S2\n6b|696e74|31\n')
put('interactive-guardstream-truncated', b'\x01\x00\x09S2\n6b|696e74|31\n')
put('interactive-companion-commit', b'\x01\x01\x02\x08\x05\x05SQLite3!sess!intg!')
put('interactive-companion-expect-match', b'\x01\x01\x86\x06\x04\x04dbdataxxxxxml!')
put('interactive-companion-expect-mismatch', b'\x01\x01\x0e\x06\x04\x04dbdataxxxxxml!')
valid_marker = f'V1 {pkg} 1f 1f\n'.encode()
put('interactive-companion-prepared-marker', b'\x01\x01\x12' + bytes([len(valid_marker)]) + valid_marker + b'\x04\x00\x00abcd')
put('interactive-companion-committed-marker', b'\x01\x01\x32' + bytes([len(valid_marker)]) + valid_marker + b'\x04\x00\x00abcd')
put('interactive-companion-corrupt-marker', b'\x01\x01\x12\x0cV1 bad 0 0\n!\x04\x00\x00abcd')
put('interactive-zigbeecontain-tpa10', b'\x01\x02\x01')
put('interactive-zigbeecontain-tpa10-symlink', b'\x01\x02\x09')
put('interactive-zigbeecontain-termux', b'\x01\x02\x06')
put('interactive-zigbeecontain-legacy', b'\x01\x02\x00')
put('interactive-zigbeecontain-extra-arg', b'\x01\x02\x10extra')
# Interactive INSTALLSTREAM* fixtures reach verify_install_stage -> sysexec_capture_apk_verifier and pm_install_failure.
put('interactive-installstream-allow', b'\x01\x03\x02PK\x03\x04dummy-apk')
put('interactive-installstream-companion-downgrade', b'\x01\x03\x04PK\x03\x04dummy-apk')
put('interactive-installstream-upgrade-reject', b'\x01\x03\x0bPK\x03\x04dummy-apk')
pm_nospace = b'Error: failed to write; Failed to allocate 4096 because only 1024 allocatable\n'
put('interactive-installstream-pm-nospace', b'\x01\x03\x12' + bytes([len(pm_nospace)]) + pm_nospace + b'PK\x03\x04apk')
pm_sig = b'Failure [INSTALL_FAILED_UPDATE_INCOMPATIBLE: signatures do not match]\n'
put('interactive-installstream-pm-sig', b'\x01\x03\x13' + bytes([len(pm_sig)]) + pm_sig + b'PK\x03\x04apk')
# Interactive ZIGBEECRASHES fixtures reach recent_aborts -> gateway_abort and dropbox count_field.
zgateway_tomb = b'*** *** ***\npid: 421, tid: 425, name: zgateway  >>> /vendor/bin/siliconlabs_host/zgateway <<<\nsignal 6 (SIGABRT), code -1\n'
other_tomb = b'pid: 99, tid: 99, name: other  >>> /system/bin/other <<<\nsignal 11 (SIGSEGV)\n'
dropbox_ok = b'Drop box contents: 14 entries\nMax entries: 1000\n'
put('interactive-zigbeecrashes-abort', b'\x01\x04\x05' + bytes([len(zgateway_tomb)]) + zgateway_tomb + bytes([len(other_tomb)]) + other_tomb + dropbox_ok)
put('interactive-zigbeecrashes-symlink-and-nul', b'\x01\x04\x03\x06a\x00bcdeDrop box contents: 9999999999999999999999 entries\nMax entries: 0\n')
put('interactive-zigbeecrashes-empty', b'\x01\x04\x00Drop box contents: 0 entries\nMax entries: 500\n')
(out.parent / 'corpus-summary.tsv').write_text('\n'.join(summary) + '\n')
# libFuzzer's dictionary keeps structured tokens reachable while mutation optimizes branches.
with (out.parent / 'commands.dict').open('w') as dictionary:
    for token in verbs + ['SELF', 'CURRENT', 'AVAILABLE', 'CAPTURE_BASELINE', 'FINALIZE',
                           'EXPECT', 'TERMINAL', 'RESTORED', 'RELEASE', 'WRITE_SETTINGS', 'WRITESETTINGS', pkg, h, boot]:
        dictionary.write('"' + token + '"\n')
print(f'Corpus: {len(verbs)} verbs, {sum(1 for _ in out.iterdir())} seeds; {out.parent / "corpus-summary.tsv"}')
