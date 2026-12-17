// Small dependency-free helpers shared across the daemon: byte clamping, sysfs/file IO primitives,
// the socket reply writer, and input validators for structural privileged operations.
// Nothing here execs or spawns — that surface lives in sysexec.c, so this file stays pure and is
// unit-testable host-native.
#ifndef HAPANELD_UTIL_H
#define HAPANELD_UTIL_H

#include <stddef.h>
#include <stdint.h>

#ifndef HAPANELD_STREAM_DRAIN_TIMEOUT_MS
#define HAPANELD_STREAM_DRAIN_TIMEOUT_MS 10000U
#endif

// Discard up to [remaining] declared body bytes (plus EOF when remaining == 0) from socket [fd]
// within [timeout_ms] ms so a sender blocked writing its upload cleanly receives the error reply.
void drain_stream_bounded(int fd, uint64_t remaining, unsigned timeout_ms);

int  clamp(int v);                                  // clamp to 0..255

// Write a NUL-terminated string to a (sysfs) node. Returns 0 on success, -1 on any failure.
int  write_node(const char *path, const char *val);

// Write all bytes unless the peer fails/stalls. Returns 0 on success, -1 on failure.
int write_complete(int fd, const void *bytes, size_t size);

// Write a NUL-terminated string to a socket fd. A failed reply shuts down that connection so its
// server worker exits instead of parsing further commands for a peer that can no longer receive.
int reply(int fd, const char *s);

// First line of [path] into [dst] (NUL-terminated, newline stripped). dst[0]='\0' on failure.
void first_line(const char *path, char *dst, size_t dstsz);

// Copy the whole contents of [path] to fd [out]. Returns 0 on success, -1 on read/write/open failure;
// a failed socket write shuts down the connection.
int cat_to(int out, const char *path);

// Strict canonical unsigned decimal parsers: reject empty strings, signs, whitespace, leading
// zeros (except bare "0"), overflow, and values outside [minimum, maximum]. Return 0 on success,
// -1 on failure. Shared across all wire handlers and /proc readers.
int  parse_u64(const char *text, uint64_t minimum, uint64_t maximum, uint64_t *value);
int  parse_u32(const char *text, uint32_t minimum, uint32_t maximum, uint32_t *value);

// Argument validators — request-derived values remain typed and are passed only as argv fields or
// direct filesystem values; they are never interpolated into shell programs.
int  valid_pkg(const char *s);        // Android package: [A-Za-z0-9._]+
int  valid_component(const char *s);  // pkg/class component: package chars plus '/'
int  valid_num(const char *s);        // non-empty decimal digits only
int  valid_decimal(const char *s);    // decimal with at most one dot, >=1 digit (e.g. "1.15")
int  valid_gov(const char *s);        // CPU governor name: [a-z0-9_]+
int  is_critical_pkg(const char *s);  // never-stop/disable backstop (systemui/settings/webview/both our ids/…)
int  valid_apk_path(const char *s);   // .apk under either known package's data dir, no '..', no "'"

// Longest component the typed Panel Assistant commands accept, so a request header stays short.
#define VALID_COMPONENT_MAX 127
// One Android component: exactly one '/', a package [A-Za-z][A-Za-z0-9_.]* and a class
// [A-Za-z.][A-Za-z0-9_.$]*, at most VALID_COMPONENT_MAX bytes.
int  valid_component_strict(const char *s);
// The same shape without the request cap (at most 4096 bytes), for components read from the panel,
// such as another app's entry in the shared accessibility list.
int  valid_component_shape(const char *s);
// The one HOME target check, shared by PA_HOME restore and PA_HANDBACK: a strict component that is
// not a critical package, not either app id, not android/* or com.android.settings/* (the chooser
// and FallbackHome), and whose package [package_present] confirms installed. The callback keeps the
// package manager query out of this exec-free file.
int  valid_home_target(const char *component, int (*package_present)(const char *package));

#endif
