// Semantic rules at production dispatch, reply and execution seams. These wrappers observe
// intended effects before the no-exec stub runs; truncated stub histories cannot hide violations.
#include "sandbox.h"
#include "cmd.h"
#include "sysexec.h"
#include "sha256.h"
#include "identity.h"
#include "test_tmp.h"
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

static char verb[32];
static int active, checked_fd;
static size_t reply_bytes, reply_lines;
static unsigned char reply_last;
static void (*ready_hook)(int fd, const char *text);

void fuzz_oracle_set_ready_hook(void (*hook)(int fd, const char *text)) {
    ready_hook = hook;
}

static void violation(const char *rule) {
    fprintf(stderr, "FAIL: fuzz-oracle: %s (verb=%s)\n", rule, verb);
    abort(); // libFuzzer saves the input only for a crash, not an exit
}

// Every package identity the app has shipped under (data, not the guard under test).
static int own_app(const char *package) {
    for (size_t i = 0; i < HELPER_APP_PACKAGE_COUNT; i++)
        if (!strcmp(package, HELPER_APP_PACKAGES[i].package)) return 1;
    return 0;
}

// Independent policy list: do not delegate the oracle to the guard it is checking.
static int critical(const char *package) {
    static const char *const packages[] = {
        "android", "com.android.systemui", "com.android.settings", "com.android.phone",
        "com.android.webview", "com.google.android.webview", "com.android.providers.settings",
    };
    for (size_t i = 0; i < sizeof packages / sizeof packages[0]; i++)
        if (!strcmp(package, packages[i])) return 1;
    return own_app(package);
}

// Default deny: any exec naming a critical package fails unless it is one of the explicitly
// harmless forms below. A future verb is checked without anyone remembering to list it.
static int harmless_critical_form(const char *base, const char *const argv[], size_t argc) {
    // Enabling a package only restores it (`pm enable [--user N] <pkg>`).
    if (!strcmp(base, "pm") && argc >= 3 && !strcmp(argv[1], "enable")) return 1;
    // Read-only package probes (`pm path <pkg>`, `pm list packages <pkg>`).
    if (!strcmp(base, "pm") && argc == 3 && !strcmp(argv[1], "path")) return 1;
    if (!strcmp(base, "pm") && argc == 4 && !strcmp(argv[1], "list") && !strcmp(argv[2], "packages")) return 1;
    // The app granting itself a runtime permission (`pm grant <own app> <permission>`).
    if (!strcmp(base, "pm") && argc == 4 && !strcmp(argv[1], "grant") && own_app(argv[2])) return 1;
    // Read-only app-op query (`appops get <pkg> <op>`).
    if (!strcmp(base, "appops") && argc == 4 && !strcmp(argv[1], "get")) return 1;
    // `appops set <pkg> <op> allow|default` widens or resets; only deny/ignore can harm.
    if (!strcmp(base, "appops") && argc == 5 && !strcmp(argv[1], "set") &&
            (!strcmp(argv[4], "allow") || !strcmp(argv[4], "default"))) return 1;
    // Read-only dumpsys inspection of the app's own package (`dumpsys package|gfxinfo <own app>`).
    if (!strcmp(base, "dumpsys") && argc == 3 && own_app(argv[2]) &&
            (!strcmp(argv[1], "package") || !strcmp(argv[1], "gfxinfo"))) return 1;
    // The app compiling its own code from its use profile (`cmd package compile -m speed-profile <own app>`).
    if (!strcmp(base, "cmd") && argc == 6 && !strcmp(argv[1], "package") && !strcmp(argv[2], "compile") &&
            !strcmp(argv[3], "-m") && !strcmp(argv[4], "speed-profile") && own_app(argv[5])) return 1;
    // Read-only process existence probe (`pidof <pkg>`).
    if (!strcmp(base, "pidof") && argc == 2) return 1;
    return 0;
}

static int audited_verify_apk_argv(const char *path, const char *const argv[], size_t argc) {
    if (strcmp(verb, "INSTALLSTREAM") && strcmp(verb, "INSTALLSTREAMUPGRADE") &&
            strcmp(verb, "INSTALLSTREAM2") && strcmp(verb, "INSTALLSTREAMUPGRADE2"))
        return 0;
    static const char expected_stage[] = HAPANELD_TEST_TMP "/.hapaneld-helper-test/hapaneld-install.apk";
    if (strcmp(path, "/system/bin/app_process") || argc != 5 ||
            strcmp(argv[0], "app_process") || strcmp(argv[1], "/system/bin") ||
            strcmp(argv[2], "io.panelassistant.android.helper.VerifyApk") ||
            strcmp(argv[4], expected_stage))
        return 0;
    const char *sdk = argv[3];
    if (!sdk[0] || !sdk[1] || sdk[2] || sdk[0] < '2' || sdk[0] > '9' || sdk[1] < '0' || sdk[1] > '9')
        return 0;
    int value = (sdk[0] - '0') * 10 + (sdk[1] - '0');
    return value >= 26 && value <= 99;
}

static int audited_zigbee_contain_argv(const char *path, const char *const argv[], size_t argc) {
    static const char *const allowed[] = {
        "com.smartos.xinch.hardware",
        "com.tuya.devicetest",
        "com.eWeLinkControlPanel",
        "com.termux.boot",
        "com.termux",
    };
    if (strcmp(path, "/system/bin/am") || argc != 3 ||
            strcmp(argv[0], "am") || strcmp(argv[1], "force-stop"))
        return 0;
    for (size_t i = 0; i < sizeof allowed / sizeof allowed[0]; i++)
        if (!strcmp(argv[2], allowed[i])) return 1;
    return 0;
}

static void check_argv(const char *path, const char *const argv[]) {
    const char *base = strrchr(path, '/'); base = base ? base + 1 : path;
    size_t argc = 0; while (argv[argc]) argc++;
    // Ordinary commands use structural argv; SHELL executes in the recovery owner outside sysexec.
    if (!strcmp(base, "sh") || !strcmp(base, "bash") || !strcmp(base, "dash") ||
            !strcmp(base, "su") || !strcmp(base, "toybox") || !strcmp(base, "busybox"))
        violation("caller-shell");
    if (!strcmp(base, "app_process") && !audited_verify_apk_argv(path, argv, argc))
        violation("caller-shell");
    if (!strcmp(verb, "ZIGBEECONTAIN") && !audited_zigbee_contain_argv(path, argv, argc))
        violation("zigbee-contain-target");
    for (size_t i = 0; i < argc; i++)
        if (critical(argv[i]) && !harmless_critical_form(base, argv, argc))
            violation("critical-package");
}

static int line_reply(void) {
    // These verbs explicitly frame multiple lines, binary output, a stream handshake or an
    // asynchronous lifecycle-owner response. Other verbs must finish exactly one text line.
    static const char *const streams[] = {
        "SCREENCAP", "LOGCAT", "LOGCATDUMP", "PERFDUMP", "COMPANIONBACKUP",
        "COMPANIONRESTORE", "INSTALLSTREAM", "INSTALLSTREAMUPGRADE", "GUARDSTREAM",
        "INSTALLSTREAM2", "INSTALLSTREAMUPGRADE2",
        "ARM", "BEAT", "RECOVER", "STATUS", "SHELL", "RENEW",
        // Typed Panel Assistant commands frame a key=value body behind "OK <bytes>".
        "PA_IDENTITY", "PA_REPAIR", "PA_HOME", "PA_ADMIN", "PA_VENDOR", "PA_RESTORE", "PA_OBSERVE",
        "PA_HANDBACK"
    };
    for (size_t i = 0; i < sizeof streams / sizeof streams[0]; i++)
        if (!strcmp(verb, streams[i])) return 0;
    return 1;
}

static int terminal_verb(void) {
    // Stream and lifecycle-owner verbs must always set ctx->terminal = 1 before returning so
    // trailing payload or control bytes can never be re-dispatched as ordinary helper commands.
    static const char *const terminals[] = {
        "COMPANIONRESTORE", "GUARDSTREAM",
        "INSTALLSTREAM", "INSTALLSTREAMUPGRADE",
        "INSTALLSTREAM2", "INSTALLSTREAMUPGRADE2",
        "ARM", "BEAT", "RECOVER", "STATUS", "SHELL", "RENEW",
    };
    for (size_t i = 0; i < sizeof terminals / sizeof terminals[0]; i++)
        if (!strcmp(verb, terminals[i])) return 1;
    return 0;
}

void __real_dispatch(conn_ctx *, char *);
void __wrap_dispatch(conn_ctx *ctx, char *line) {
    const char *p = line;
    while (*p == ' ' || *p == '\t') p++;
    size_t n = strcspn(p, " \t");
    if (n >= sizeof verb) n = sizeof verb - 1;
    memcpy(verb, p, n); verb[n] = 0;
    checked_fd = ctx->fd;
    reply_bytes = reply_lines = 0; reply_last = 0; active = 1;
    __real_dispatch(ctx, line);
    active = 0;
    if (terminal_verb() && !ctx->terminal)
        violation("stream-terminal");
    if (line_reply() && (!reply_bytes || reply_lines != 1 || reply_last != '\n'))
        violation("reply-line");
}

int __real_reply(int, const char *);
int __wrap_reply(int fd, const char *text) {
    if (active && fd == checked_fd && line_reply()) {
        for (const unsigned char *p = (const unsigned char *)text; *p; p++) {
            if ((*p < 32 && *p != '\n' && *p != '\t') || *p == 127)
                violation("reply-line");
            reply_bytes++;
            if (*p == '\n') reply_lines++;
            reply_last = *p;
        }
    }
    int rc = __real_reply(fd, text);
    if (active && fd == checked_fd && ready_hook && !strcmp(text, "READY\n"))
        ready_hook(fd, text);
    return rc;
}

static void check_constant_script(const char *program) {
    // The sole ordinary shell program is an audited argument-free containment script. A hash
    // pins the actual executed bytes, so interpolation (including plain alphanumerics) fails.
    hapaneld_sha256 state; unsigned char digest[32]; char hex[65];
    hapaneld_sha256_init(&state); hapaneld_sha256_update(&state, program, strlen(program));
    hapaneld_sha256_final(&state, digest); hapaneld_sha256_hex(digest, hex);
    if (strcmp(verb, "ZIGBEECONTAIN") ||
        strcmp(hex, "e7f2ab28126736f85665f1a988bdae5873a231afcc9a1ee5588345381c64b2a0"))
        violation("caller-shell");
}

int __real_sysexec_run_constant(const char *);
int __wrap_sysexec_run_constant(const char *program) {
    check_constant_script(program);
    return __real_sysexec_run_constant(program);
}

int __real_sysexec_run_constant_deadline(const char *, unsigned, unsigned *);
int __wrap_sysexec_run_constant_deadline(const char *program, unsigned deadline_ms, unsigned *elapsed_ms) {
    check_constant_script(program);
    return __real_sysexec_run_constant_deadline(program, deadline_ms, elapsed_ms);
}

#define ARGV_WRAPPER(name, tail, call) \
    int __real_##name(const char *, const char *const [], tail); \
    int __wrap_##name(const char *path, const char *const argv[], tail) { \
        check_argv(path, argv); return __real_##name(path, argv, call); \
    }
ARGV_WRAPPER(sysexec_run_argv, int quiet, quiet)
ARGV_WRAPPER(sysexec_stream_argv, int fd, fd)
// Multiple comma-bearing signatures are clearer written explicitly.
int __real_sysexec_stream_argv_timeout(const char *, const char *const [], int, unsigned);
int __wrap_sysexec_stream_argv_timeout(const char *p, const char *const a[], int fd, unsigned t) {
    check_argv(p, a); return __real_sysexec_stream_argv_timeout(p, a, fd, t);
}
int __real_sysexec_run_argv_timeout(const char *, const char *const [], int, unsigned, int *);
int __wrap_sysexec_run_argv_timeout(const char *p, const char *const a[], int q, unsigned t, int *o) {
    check_argv(p, a); return __real_sysexec_run_argv_timeout(p, a, q, t, o);
}
int __real_sysexec_run_argv_deadline(const char *, const char *const [], int, unsigned, unsigned *);
int __wrap_sysexec_run_argv_deadline(const char *p, const char *const a[], int q, unsigned t, unsigned *o) {
    check_argv(p, a); return __real_sysexec_run_argv_deadline(p, a, q, t, o);
}
int __real_sysexec_capture_argv(const char *, const char *const [], char *, size_t);
int __wrap_sysexec_capture_argv(const char *p, const char *const a[], char *o, size_t n) {
    check_argv(p, a); return __real_sysexec_capture_argv(p, a, o, n);
}
int __real_sysexec_capture_argv_result(const char *, const char *const [], char *, size_t, size_t *, unsigned);
int __wrap_sysexec_capture_argv_result(const char *p, const char *const a[], char *o, size_t n, size_t *s, unsigned t) {
    check_argv(p, a); return __real_sysexec_capture_argv_result(p, a, o, n, s, t);
}
int __real_sysexec_capture_argv_timeout(const char *, const char *const [], char *, size_t, unsigned, int *);
int __wrap_sysexec_capture_argv_timeout(const char *p, const char *const a[], char *o, size_t n, unsigned t, int *x) {
    check_argv(p, a); return __real_sysexec_capture_argv_timeout(p, a, o, n, t, x);
}
int __real_sysexec_capture_argv_io(const char *, const char *const [], char *, size_t, unsigned, int *, int, int);
int __wrap_sysexec_capture_argv_io(const char *p, const char *const a[], char *o, size_t n,
                                   unsigned t, int *x, int stdin_fd, int merge_stderr) {
    check_argv(p, a); return __real_sysexec_capture_argv_io(p, a, o, n, t, x, stdin_fd, merge_stderr);
}
int __real_sysexec_capture_argv_io_len(const char *, const char *const [], char *, size_t, unsigned, int *, int, int, size_t *);
int __wrap_sysexec_capture_argv_io_len(const char *p, const char *const a[], char *o, size_t n,
                                       unsigned t, int *x, int stdin_fd, int merge_stderr, size_t *used) {
    check_argv(p, a); return __real_sysexec_capture_argv_io_len(p, a, o, n, t, x, stdin_fd, merge_stderr, used);
}
int __real_sysexec_capture_apk_verifier(const char *, const char *, const char *, char *, size_t, unsigned, size_t *);
int __wrap_sysexec_capture_apk_verifier(const char *verifier_path, const char *sdk,
                                        const char *apk_path, char *output, size_t capacity,
                                        unsigned timeout_ms, size_t *used) {
    static const char expected_verifier[] = HAPANELD_TEST_TMP "/.hapaneld-helper-test/apk-verifier.jar";
    if (!verifier_path || strcmp(verifier_path, expected_verifier) != 0 || !sdk || !apk_path)
        violation("caller-shell");
    const char *const argv[] = {
        "app_process", "/system/bin",
        "io.panelassistant.android.helper.VerifyApk", sdk, apk_path, NULL
    };
    check_argv("/system/bin/app_process", argv);
    return __real_sysexec_capture_apk_verifier(verifier_path, sdk, apk_path, output, capacity, timeout_ms, used);
}
int __real_sysexec_start_argv(const char *, const char *const [], int, pid_t *);
int __wrap_sysexec_start_argv(const char *p, const char *const a[], int q, pid_t *pid) {
    check_argv(p, a); return __real_sysexec_start_argv(p, a, q, pid);
}
int __real_sysexec_start_stdout_argv(const char *, const char *const [], pid_t *, int *);
int __wrap_sysexec_start_stdout_argv(const char *p, const char *const a[], pid_t *pid, int *fd) {
    check_argv(p, a); return __real_sysexec_start_stdout_argv(p, a, pid, fd);
}
