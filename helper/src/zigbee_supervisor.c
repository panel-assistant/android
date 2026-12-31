// The helper lifecycle serializes app requests. A detached custodian runs the
// vendor transitions, and the lifecycle can start a replacement restorer if it dies.
#define _GNU_SOURCE
#include "zigbee_supervisor.h"
#include "identity.h"
#include "util.h"
#include "zigbee_vendor.h"
#include "zigbee_mqtt.h"

#include <dirent.h>
#include <errno.h>
#include <fcntl.h>
#include <limits.h>
#include <poll.h>
#include <pthread.h>
#include <signal.h>
#include <stdatomic.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/mman.h>
#include <sys/prctl.h>
#include <sys/socket.h>
#include <sys/wait.h>
#include <time.h>
#include <unistd.h>

#if defined(HAPANELD_TEST) && defined(ZB_VENDOR_FIXTURE_ROOT)
#define LEASE_MS 1800u
#define CHECK_MS 100u
#define FIRST_RETRY_MS 200u
#define HANDBACK_TIMEOUT_MS 2500u
#define HANDBACK_KILL_GRACE_MS 1500u
#define SHUTDOWN_TIMEOUT_MS 2500u
#define SHUTDOWN_RETRY_MS 200u
#define SHUTDOWN_KILL_GRACE_MS 1500u
#else
#define LEASE_MS 20000u
#define CHECK_MS 5000u
#define FIRST_RETRY_MS 3000u
#define HANDBACK_TIMEOUT_MS 12000u
#define HANDBACK_KILL_GRACE_MS 2500u
#define SHUTDOWN_TIMEOUT_MS 2500u
#define SHUTDOWN_RETRY_MS 500u
#define SHUTDOWN_KILL_GRACE_MS 2000u
#endif
#define GUARDIAN_STALL_MS 5000u
#define REQUEST_MS 1000u
#define CONTAIN_WAIT_MS 3500u

enum operation { STATUS, RENEW, RELEASE, OFF };
enum response { UNSUPPORTED, READY, ACTIVE, IDLE, ERROR };
enum intent { RUN, RESTORE, SHUT_DOWN };
enum phase { STARTING, MANAGING, RECOVERING, RESTORED, QUIESCED, FAILED };

static const char *const responses[] = {
    "ZIGBEESUPERVISE UNSUPPORTED\n", "ZIGBEESUPERVISE READY\n",
    "ZIGBEESUPERVISE ACTIVE\n", "ZIGBEESUPERVISE IDLE\n",
    "ZIGBEESUPERVISE ERROR\n",
};

struct custody {
    _Atomic unsigned deadline, heartbeat;
    _Atomic unsigned restore_deadline, shutdown_deadline;
    _Atomic int intent, phase, retirement_armed;
};

struct request {
    unsigned serial, deadline;
    int operation;
    pid_t peer;
    uint64_t started;
};

struct answer { unsigned serial; int result; };

static int owner_channel = -1, worker_channel = -1;
static pthread_mutex_t request_lock = PTHREAD_MUTEX_INITIALIZER;
static unsigned serial;

static struct custody *custody;
static struct zb_vendor_snapshot target;
static pid_t guardian = -1, app_peer;
static uint64_t app_started;
static unsigned retry_at;
static int draining, drain_failed;
#ifdef __ANDROID__
static int independent_custody;
#endif

static int clock_ms(unsigned *now) {
    struct timespec ts;
    if (clock_gettime(CLOCK_BOOTTIME, &ts) != 0) return -1;
    *now = (unsigned)((uint64_t)ts.tv_sec * 1000 + (unsigned)ts.tv_nsec / 1000000u);
    return 0;
}

static int due(unsigned now, unsigned deadline) {
    return (int32_t)(now - deadline) >= 0;
}

static void pause_ms(unsigned ms) {
    struct timespec pause = { .tv_sec = ms / 1000, .tv_nsec = (long)(ms % 1000) * 1000000L };
    while (nanosleep(&pause, &pause) != 0 && errno == EINTR) {}
}

static int close_inherited(void) {
    DIR *fds = opendir("/proc/self/fd");
    if (!fds) return -1;
    struct dirent *entry;
    errno = 0;
    while ((entry = readdir(fds)) != NULL) {
        char *end;
        long fd = strtol(entry->d_name, &end, 10);
        if (!*end && fd > 2 && fd <= INT_MAX && fd != dirfd(fds)) close((int)fd);
        errno = 0;
    }
    int failed = errno;
    return closedir(fds) || failed ? -1 : 0;
}

// Authenticate a lease to the process generation accepted by SO_PEERCRED.
static uint64_t peer_start(pid_t pid) {
    char path[40], record[2048];
    if (pid <= 1) return 0;
    snprintf(path, sizeof path, "/proc/%ld/stat", (long)pid);
    int fd = open(path, O_RDONLY | O_CLOEXEC | O_NOFOLLOW);
    if (fd < 0) return 0;
    ssize_t length;
    do length = read(fd, record, sizeof record - 1); while (length < 0 && errno == EINTR);
    close(fd);
    if (length <= 0 || length == sizeof record - 1) return 0;
    record[length] = 0;
    char *field = strrchr(record, ')');
    if (!field || field + 4 >= record + length || field[1] != ' ' ||
        field[2] == 'Z' || field[2] == 'X' || field[3] != ' ') return 0;
    field += 4;
    for (int n = 4; n < 22; ++n) {
        field = strchr(field, ' ');
        if (!field) return 0;
        ++field;
    }
    if (*field < '0' || *field > '9') return 0;
    char *end;
    errno = 0;
    uint64_t start = strtoull(field, &end, 10);
    return !errno && *end == ' ' ? start : 0;
}

static int custody_tick(pid_t owner, unsigned *now) {
    if (clock_ms(now)) return 0;
    atomic_store(&custody->heartbeat, *now);
    return getppid() == owner && !due(*now, atomic_load(&custody->deadline)) &&
        atomic_load(&custody->intent) == RUN;
}

static void retirement_heartbeat(void *context) {
    (void)context;
    unsigned now;
    if (!clock_ms(&now)) atomic_store(&custody->heartbeat, now);
}

static bool arm_retirement(void *context) {
    pid_t owner = *(pid_t *)context;
    unsigned now;
    if (!custody_tick(owner, &now)) return false;
    /* Publish before attempting the signal. On custodian loss, the replacement
     * must finish settling this exact guard, even if it still looks healthy. */
    atomic_store(&custody->retirement_armed, 1);
    return true;
}

static bool authorize_handback_launch(void *context) {
    (void)context;
    // OFF remains pending until the custodian has settled every authorized launch.
    return atomic_load(&custody->intent) == RESTORE;
}

static unsigned arm_deadline(_Atomic unsigned *slot, unsigned now, unsigned limit) {
    unsigned existing = atomic_load(slot);
    if (existing) return existing;
    unsigned next = now + limit;
    if (!next) next = 1u;
    if (atomic_compare_exchange_strong(slot, &existing, next)) return next;
    return existing;
}

static unsigned active_handback_deadline(unsigned now, int intent) {
    return intent == SHUT_DOWN
        ? arm_deadline(&custody->shutdown_deadline, now, SHUTDOWN_TIMEOUT_MS)
        : arm_deadline(&custody->restore_deadline, now, HANDBACK_TIMEOUT_MS);
}

static unsigned handback_kill_grace(int intent) {
    return intent == SHUT_DOWN ? SHUTDOWN_KILL_GRACE_MS : HANDBACK_KILL_GRACE_MS;
}

static void handback(void) {
    const struct zb_vendor_guard_control control = {
        .authorize_launch = authorize_handback_launch,
        .progress = retirement_heartbeat,
    };
    int running = RUN;
    (void)atomic_compare_exchange_strong(&custody->intent, &running, RESTORE);
    atomic_store(&custody->phase, RECOVERING);
    for (;;) {
        unsigned now;
        if (clock_ms(&now)) break;
        atomic_store(&custody->heartbeat, now);
        int intent = atomic_load(&custody->intent);
        unsigned limit = active_handback_deadline(now, intent);
        if (due(now, limit)) break;
        const struct zb_vendor_process *pending = atomic_load(&custody->retirement_armed)
            ? &target.guard : NULL;
        int result = intent == SHUT_DOWN ? zb_vendor_quiesce_guard(target.layout, &control)
                                         : zb_vendor_restore(target.layout, pending, &control);
        if (intent != atomic_load(&custody->intent)) continue;
        if (!result) {
            atomic_store(&custody->phase, intent == SHUT_DOWN ? QUIESCED : RESTORED);
            return;
        }
        if (clock_ms(&now) || due(now, limit)) break;
        unsigned retry = intent == SHUT_DOWN ? SHUTDOWN_RETRY_MS : FIRST_RETRY_MS;
        unsigned next = now + retry;
        if (due(next, limit)) next = limit;
        while (!clock_ms(&now) && !due(now, next) && atomic_load(&custody->intent) == intent) {
            atomic_store(&custody->heartbeat, now);
            unsigned step = next - now;
            pause_ms(step < 50u ? step : 50u);
        }
    }
    atomic_store(&custody->phase, FAILED);
}

static void erase_auth(char *buffer, size_t size) {
    volatile char *at = buffer;
    while (size--) *at++ = 0;
}

static bool running_custody(void *context) {
    unsigned now;
    return custody_tick(*(pid_t *)context, &now);
}

static bool allow_guard_pause(void *context) {
    unsigned now;
    return getppid() == *(pid_t *)context && !clock_ms(&now) &&
        !due(now, atomic_load(&custody->deadline)) && atomic_load(&custody->intent) == RUN;
}

/* This child alone owns both asynchronous wake descriptors. Parent death or
 * reaping the holder closes the final references. It must never fork. */
static void hold_paused_guard(pid_t parent, int ready) {
    if (prctl(PR_SET_PDEATHSIG, SIGKILL) || getppid() != parent ||
        prctl(PR_SET_NAME, "zigbee-wake", 0, 0, 0)) _exit(1);
    const struct zb_vendor_guard_control control = {
        .authorize = allow_guard_pause,
        .context = &parent,
    };
    int wake[2];
    if (zb_vendor_pause_guard(&target, &control, wake) ||
        send(ready, "A", 1, MSG_NOSIGNAL | MSG_DONTWAIT) != 1) _exit(1);
    close(ready);
    for (;;) pause();
}

static void release_holder(pid_t holder) {
    if (holder <= 0) return;
    // The child remains ours until waitpid reaps it.
    (void)kill(holder, SIGKILL);
    while (waitpid(holder, NULL, 0) < 0 && errno == EINTR) {}
}

static pid_t acquire_holder(pid_t owner) {
    int ready[2];
    if (socketpair(AF_UNIX, SOCK_SEQPACKET | SOCK_CLOEXEC, 0, ready)) return -1;
    pid_t parent = getpid();
    pid_t holder = fork();
    if (!holder) {
        close(ready[0]);
        hold_paused_guard(parent, ready[1]);
    }
    close(ready[1]);
    bool acquired = false;
    unsigned now;
    if (holder > 0 && custody_tick(owner, &now)) {
        unsigned deadline = now + GUARDIAN_STALL_MS / 2;
        do {
            struct pollfd reply = { .fd = ready[0], .events = POLLIN };
            int count = poll(&reply, 1, 50);
            if (count > 0) {
                char status;
                acquired = recv(ready[0], &status, sizeof status, MSG_DONTWAIT) == 1 && status == 'A';
                break;
            }
            if (count < 0 && errno != EINTR) break;
        } while (custody_tick(owner, &now) && !due(now, deadline));
    }
    close(ready[0]);
    if (acquired) return holder;
    release_holder(holder);
    return -1;
}

static void maintain_services(pid_t owner, unsigned now, pid_t *holder) {
    struct zb_mqtt mqtt;
    zb_mqtt_init(&mqtt, ZB_MQTT_PORT);
    char username[64] = {0}, password[128] = {0};
    int observe_mqtt = zb_vendor_mqtt_auth(target.layout, username, password);
    unsigned next = now;
    unsigned retry = FIRST_RETRY_MS;
    const bool paused = *holder > 0;
    const struct zb_vendor_guard_control control = {
        .authorize_launch = running_custody,
        .progress = retirement_heartbeat,
        .context = &owner,
    };
    while (custody_tick(owner, &now)) {
        if (observe_mqtt && zb_mqtt_tick(&mqtt, now, username, password)) {
            fputs("Zigbee gateway reported an MQTT KeepAlive timeout\n", stderr);
        }
        if (due(now, next)) {
            struct zb_vendor_snapshot live;
            if (!zb_vendor_sample(&live) && live.layout == target.layout) {
                if (paused ? !zb_vendor_guard_paused(&target.guard, &live.guard) : live.guard.pid > 0)
                    break;
                if (live.broker.pid > 0 && live.gateway.pid > 0) {
                    next = now + CHECK_MS;
                    retry = FIRST_RETRY_MS;
                } else {
                    int role = live.broker.pid > 0 ? ZB_VENDOR_GATEWAY : ZB_VENDOR_BROKER;
                    if (paused && role == ZB_VENDOR_GATEWAY) break;
                    if (custody_tick(owner, &now))
                        (void)zb_vendor_start(target.layout, role, paused ? &target.guard : NULL, &control);
                    next = now + retry;
                    if (retry < 30000u / 2) retry *= 2;
                }
            } else {
                // Identity or layout became ambiguous. Give custody back to stock.
                break;
            }
        }
        pid_t child;
        while ((child = waitpid(-1, NULL, WNOHANG)) > 0)
            if (child == *holder) *holder = -1;
        if (paused && *holder < 0) break;
        pause_ms(CHECK_MS < 250u ? 50u : 250u);
    }
    zb_mqtt_close(&mqtt);
    erase_auth(username, sizeof username);
    erase_auth(password, sizeof password);
}

static void guardian_run(pid_t owner, int restoring) {
    if (setsid() < 0 || close_inherited() || prctl(PR_SET_NAME, "zigbee-custody", 0, 0, 0)) {
        atomic_store(&custody->phase, restoring ? FAILED : RESTORED);
        _exit(1);
    }
    if (!restoring) {
        unsigned now;
        if (!custody_tick(owner, &now)) {
            handback();
            _exit(0);
        }
        const struct zb_vendor_guard_control control = {
            .authorize = arm_retirement,
            .progress = retirement_heartbeat,
            .context = &owner,
        };
        bool paused = zb_vendor_pause_layout(target.layout);
        pid_t holder = paused ? acquire_holder(owner) : -1;
        bool acquired = paused ? holder > 0 : !zb_vendor_retire(&target, &control);
        if (acquired && custody_tick(owner, &now)) {
            atomic_store(&custody->phase, MANAGING);
            maintain_services(owner, now, &holder);
        }
        release_holder(holder);
    }
    handback();
    _exit(0);
}

static int spawn_guardian(unsigned now, int restoring) {
    atomic_store(&custody->heartbeat, now);
    pid_t owner = getpid();
    guardian = fork();
    if (!guardian) guardian_run(owner, restoring);
    return guardian < 0 ? -1 : 0;
}

static void clear_custody(void) {
    munmap(custody, sizeof *custody);
    custody = NULL;
    guardian = -1;
    app_peer = 0;
    app_started = 0;
}

static void reap_guardian(unsigned now) {
    if (!custody) return;
    int intent = atomic_load(&custody->intent);
    unsigned limit = intent != RUN ? active_handback_deadline(now, intent) : 0;
    if (guardian > 0) {
        pid_t result = waitpid(guardian, NULL, WNOHANG);
        if (result == 0) {
            if (due(now, atomic_load(&custody->heartbeat) + GUARDIAN_STALL_MS) ||
                (limit && due(now, limit + handback_kill_grace(intent))))
                (void)kill(guardian, SIGKILL);
            return;
        }
        if (result < 0 && errno != ECHILD) return;
        guardian = -1;
        (void)clock_ms(&now);
        intent = atomic_load(&custody->intent);
        int phase = atomic_load(&custody->phase);
        if (phase == QUIESCED ||
            (phase == RESTORED && intent != SHUT_DOWN)) {
            clear_custody();
            return;
        }
        if (intent != SHUT_DOWN) {
            atomic_store(&custody->intent, RESTORE);
            intent = RESTORE;
        }
        limit = active_handback_deadline(now, intent);
        if (due(now, limit)) {
            if (draining) drain_failed = 1;
            clear_custody();
            return;
        }
        atomic_store(&custody->phase, RECOVERING);
        retry_at = now;
    } else if (limit && due(now, limit)) {
        if (draining) drain_failed = 1;
        clear_custody();
        return;
    }
    if (due(now, retry_at) && spawn_guardian(now, 1)) retry_at = now + FIRST_RETRY_MS;
}

static int layout_ready(void) {
#ifdef __ANDROID__
    if (!independent_custody) return 0;
#endif
    return !zb_vendor_sample(&target) && zb_vendor_eligible(&target);
}

static enum response begin_custody(unsigned now, const struct request *request) {
    if (!layout_ready()) return UNSUPPORTED;
    custody = mmap(NULL, sizeof *custody, PROT_READ | PROT_WRITE,
        MAP_SHARED | MAP_ANONYMOUS, -1, 0);
    if (custody == MAP_FAILED) { custody = NULL; return ERROR; }
    atomic_init(&custody->intent, RUN);
    atomic_init(&custody->phase, STARTING);
    atomic_init(&custody->retirement_armed, 0);
    atomic_init(&custody->heartbeat, now);
    atomic_init(&custody->deadline, now + LEASE_MS);
    atomic_init(&custody->restore_deadline, 0);
    atomic_init(&custody->shutdown_deadline, 0);
    app_peer = request->peer;
    app_started = request->started;
    if (spawn_guardian(now, 0)) { clear_custody(); return ERROR; }
    return READY;
}

static enum response owner_request(struct request request, unsigned now) {
    switch (request.operation) {
    case STATUS:
        if (custody) {
            if (atomic_load(&custody->intent) != RUN) return ERROR;
            int phase = atomic_load(&custody->phase);
            return phase == MANAGING ? ACTIVE : phase == STARTING ? READY : ERROR;
        }
        return layout_ready() ? READY : UNSUPPORTED;
    case RENEW:
        if (draining || !request.started || peer_start(request.peer) != request.started) return ERROR;
        if (!custody) return begin_custody(now, &request);
        if (app_peer != request.peer || app_started != request.started || atomic_load(&custody->intent) != RUN ||
            due(now, atomic_load(&custody->deadline))) return ERROR;
        atomic_store(&custody->deadline, now + LEASE_MS);
        return atomic_load(&custody->phase) == MANAGING ? ACTIVE : READY;
    case RELEASE:
        if (!custody) return IDLE;
        if (atomic_load(&custody->intent) != SHUT_DOWN) atomic_store(&custody->intent, RESTORE);
        return ACTIVE;
    case OFF:
        if (!custody) return IDLE;
        atomic_store(&custody->intent, SHUT_DOWN);
        return ACTIVE;
    default:
        return ERROR;
    }
}

void zigbee_supervisor_custody_verified(int verified) {
#ifdef __ANDROID__
    independent_custody = verified;
#else
    (void)verified;
#endif
}

int zigbee_supervisor_owner_init(void) {
    int channel[2];
    if (socketpair(AF_UNIX, SOCK_SEQPACKET | SOCK_NONBLOCK | SOCK_CLOEXEC, 0, channel)) return -1;
    owner_channel = channel[0];
    worker_channel = channel[1];
    return 0;
}

void zigbee_supervisor_worker(void) {
    if (owner_channel >= 0) close(owner_channel);
    owner_channel = -1;
}

void zigbee_supervisor_poll(void) {
    unsigned now;
    if (clock_ms(&now)) return;
    reap_guardian(now);
    if (owner_channel < 0) return;
    struct request request;
    if (recv(owner_channel, &request, sizeof request, MSG_DONTWAIT | MSG_TRUNC) != sizeof request)
        return;
    struct answer answer = { request.serial, ERROR };
    if (!due(now, request.deadline) && due(now + REQUEST_MS, request.deadline))
        answer.result = owner_request(request, now);
    (void)send(owner_channel, &answer, sizeof answer, MSG_DONTWAIT | MSG_NOSIGNAL);
}

void zigbee_supervisor_worker_lost(void) {
    if (custody && atomic_load(&custody->intent) != SHUT_DOWN) atomic_store(&custody->intent, RESTORE);
    if (owner_channel >= 0) close(owner_channel);
    if (worker_channel >= 0) close(worker_channel);
    owner_channel = worker_channel = -1;
    (void)zigbee_supervisor_owner_init();
}

enum zigbee_drain_result zigbee_supervisor_drain(void) {
    draining = 1;
    if (custody && atomic_load(&custody->intent) != SHUT_DOWN) atomic_store(&custody->intent, RESTORE);
    zigbee_supervisor_poll();
    if (custody) return ZIGBEE_DRAIN_PENDING;
    return drain_failed ? ZIGBEE_DRAIN_TIMED_OUT : ZIGBEE_DRAIN_READY;
}

static enum response ask_owner_locked(enum operation op, pid_t peer) {
    if (worker_channel < 0) return op == OFF || op == RELEASE ? IDLE : UNSUPPORTED;
    enum response result = ERROR;
    unsigned now;
    if (clock_ms(&now)) goto done;
    struct request request = { ++serial, now + REQUEST_MS, op, peer,
        op == RENEW ? peer_start(peer) : 0 };
    if (op == RENEW && !request.started) goto done;
    if (send(worker_channel, &request, sizeof request, MSG_DONTWAIT | MSG_NOSIGNAL) != sizeof request)
        goto done;
    while (!clock_ms(&now) && !due(now, request.deadline)) {
        struct pollfd wait = { .fd = worker_channel, .events = POLLIN };
        int count = poll(&wait, 1, (int)(request.deadline - now));
        if (count < 0 && errno == EINTR) continue;
        if (count <= 0 || !(wait.revents & POLLIN)) break;
        struct answer answer;
        if (recv(worker_channel, &answer, sizeof answer, MSG_DONTWAIT | MSG_TRUNC) != sizeof answer)
            break;
        if (answer.serial != request.serial) continue;
        if (answer.result >= UNSUPPORTED && answer.result <= ERROR) result = answer.result;
        break;
    }
done:
    return result;
}

static enum response ask_owner(enum operation op, pid_t peer) {
    if (pthread_mutex_trylock(&request_lock)) return ERROR;
    enum response answer = ask_owner_locked(op, peer);
    pthread_mutex_unlock(&request_lock);
    return answer;
}

int zigbee_supervisor_containment_begin(unsigned *remaining_ms) {
    if (!remaining_ms || !*remaining_ms) return 0;
    unsigned start = 0, now = 0;
    int have_clock = !clock_ms(&start);
    unsigned wait_cap = *remaining_ms > CONTAIN_WAIT_MS ? CONTAIN_WAIT_MS : *remaining_ms;
    for (;;) {
        if (!pthread_mutex_trylock(&request_lock)) break;
        if (!have_clock || clock_ms(&now) || now - start >= wait_cap) return 0;
        pause_ms(10);
    }
    int ready = 0;
    for (;;) {
        if (ask_owner_locked(OFF, 0) == IDLE) { ready = 1; break; }
        if (!have_clock || clock_ms(&now) || now - start >= wait_cap) break;
        pause_ms(50);
    }
    if (have_clock && !clock_ms(&now)) {
        unsigned elapsed = now - start;
        *remaining_ms = elapsed < *remaining_ms ? (*remaining_ms - elapsed) : 0;
    }
    if (ready && *remaining_ms > 0) return 1;
    pthread_mutex_unlock(&request_lock);
    return 0;
}

void zigbee_supervisor_containment_end(void) {
    pthread_mutex_unlock(&request_lock);
}

void zigbee_supervisor_resume(void) {
    draining = 0;
    drain_failed = 0;
}

void cmd_zigbeesupervise(conn_ctx *ctx, const char *args) {
    enum operation op;
    if (!strcmp(args, "STATUS")) op = STATUS;
    else if (!strcmp(args, "RENEW")) op = RENEW;
    else if (!strcmp(args, "RELEASE")) op = RELEASE;
    else if (!strcmp(args, "OFF")) op = OFF;
    else { reply(ctx->fd, "ERR\n"); return; }
    if (op != STATUS && ctx->caller != HELPER_CALLER_SUCCESSOR) {
        reply(ctx->fd, "ERR\n"); return;
    }
    struct ucred peer = {0};
    if (op == RENEW) {
        socklen_t size = sizeof peer;
        if (getsockopt(ctx->fd, SOL_SOCKET, SO_PEERCRED, &peer, &size) || size != sizeof peer) {
            reply(ctx->fd, "ERR\n");
            return;
        }
    }
    reply(ctx->fd, responses[ask_owner(op, peer.pid)]);
}
