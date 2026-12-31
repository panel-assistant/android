#define _GNU_SOURCE
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <unistd.h>
#include <signal.h>
#include <sys/mman.h>
#include <sys/stat.h>
#include <sys/vfs.h>
#include <dirent.h>
#include <sys/wait.h>
#include <fcntl.h>
#include <errno.h>
#include <stdarg.h>
#include <sys/file.h>
#include <time.h>
static const char *fixture_path(const char *name) {
    static char paths[4][512]; static unsigned next;
    char *path = paths[next++ % 4];
    snprintf(path, 512, "%s/%s", getenv("HAPANELD_ADB_FIXTURE"), name); return path;
}
/* Per-run fixture identity (the Makefile force-includes adb_recovery_paths.h). */
char fixture_app_data[512], fixture_app_user_data[512];
static char fixture_socket[64], fixture_main_socket[64];
static void *fixture_lease_region;
static void *fixture_mmap(void *address, size_t length, int protection, int flags, int file, off_t offset) {
    /* The refusal-code slot is one pointer and stays a real private-to-the-lifecycle mapping. */
    if (length == sizeof(void *)) return mmap(address, length, protection, flags, file, offset);
    (void)address; (void)length; (void)protection; (void)flags; (void)file; (void)offset;
    return fixture_lease_region; /* shared with the test so it can hold the actuator */
}
/* Lease tests fork their owner in-process. Model its canonical self pin only here;
 * the real replacement driver executes and verifies the actual canonical ELF inode. */
/* fixture_custody picks a starting /proc/self/cgroup shape; fixture_migrated holds one bit per
 * hierarchy (FIXTURE_ALL: all of them) whose root's cgroup.procs took this process, so a write to
 * the wrong root leaves the right hierarchy where it was. */
static int fixture_custody, fixture_migrated, fixture_root_fd = -1, fixture_root_directory = -1, fixture_root_kind;
enum { FIXTURE_UNIFIED = 1, FIXTURE_MEMORY = 2, FIXTURE_CPUACCT = 4, FIXTURE_ALL = 7 };
/* FIXTURE_MAGIC_REAL gives each root its real filesystem type; any other value models a wrong one. */
#define FIXTURE_MAGIC_REAL (-1L)
static long fixture_magic = 0x63677270;
/* The owner leads its own process group, as from an interactive shell, so setsid() refuses. */
static int fixture_group_leader;
static const char *const fixture_shapes[] = {
    [1] = "4:memory:/\n0::/uid_0/pid_42\n",
    [2] = "4:memory:/apps/uid_0/pid_42\n3:cpuset:/\n",
    [3] = "4:memory:/\n0::/unknown\n",
    [4] = "4:memory:/\n2:cpuacct:/uid_0/pid_42\n",
    /* Magisk's daemon escapes to the /acct, /dev/cg2_bpf and /sys/fs/cgroup roots but joins
     * /dev/memcg/apps itself, so every su child it forks starts in the per-app memcg parent. */
    [5] = "4:memory:/apps\n2:cpuacct:/\n0::/\n",
    /* Lenovo ThinkSmart View, Android 8.1 without CONFIG_MEMCG (PA-916572): cpuacct only. */
    [6] = "3:cpuset:/\n2:cpu:/\n1:cpuacct:/\n",
    [7] = "3:cpuset:/\n2:cpu:/\n1:cpuacct:/uid_0/pid_42\n",
    /* Android 11 rk3566 not low-RAM (NSPanel Pro Gen2 class, PA-117117): read under su on hall
     * panel, a TPA10 on the same SoC; the su child inherits adbd's cpuacct group. */
    [8] = "6:schedtune:/\n5:memory:/\n4:cpuset:/\n3:cpuacct:/uid_0/pid_336\n2:cpu:/\n1:blkio:/\n0::/\n",
    /* AOSP Android 17 (PA-699014, ha-integration #51): adbd's group, then the app's. */
    [9] = "0::/system/uid_0/pid_336\n",
    [10] = "0::/apps/uid_10111/pid_4242\n",
    /* Still refused: a service domain in a hierarchy libprocessgroup never kills through. */
    [11] = "4:memory:/\n3:cpu:/uid_0/pid_42\n0::/\n",
    [12] = "4:memory:/\n0::/docker/4242\n",
    [13] = "3:cpuset:/\n2:cpu:/\n",
    [14] = "0::/\n",
    /* A cpuacct parent that is no uid_/pid_ group stays where it is, as 1.0.9 left it. */
    [15] = "4:memory:/\n2:cpuacct:/system\n0::/\n",
};
static int fixture_kind(const char *line) {
    if (!strncmp(line, "0::", 3)) return FIXTURE_UNIFIED;
    const char *controllers = strchr(line, ':') + 1;
    if (!strncmp(controllers, "memory:", 7)) return FIXTURE_MEMORY;
    return strncmp(controllers, "cpuacct:", 8) ? 0 : FIXTURE_CPUACCT;
}
/* Renders the shape as this process sees it now; returns 1 while any hierarchy is outside its root. */
static int fixture_render(int init, char *text, size_t size) {
    int outside = 0; size_t used = 0;
    for (const char *line = fixture_shapes[fixture_custody]; *line;) {
        const char *end = strchr(line, '\n'), *group = strchr(strchr(line, ':') + 1, ':') + 1;
        int kind = fixture_kind(line);
        int root = init || (kind && (fixture_migrated & kind));
        /* Android kills through cpuacct only its uid_U/pid_P groups; any other v1 or v2 group counts. */
        if (!root && kind && strncmp(group, "/\n", 2) && (kind != FIXTURE_CPUACCT || strstr(group, "/uid_"))) outside = 1;
        int n = root ? snprintf(text + used, size - used, "%.*s/\n", (int)(group - line), line)
                     : snprintf(text + used, size - used, "%.*s\n", (int)(end - line), line);
        if (n < 0 || (size_t)n >= size - used) abort();
        used += (size_t)n; line = end + 1;
    }
    return outside;
}
static void custody_receipt(void) {
    char path[700], text[512]; snprintf(path, sizeof path, "%s/custody-%ld", getenv("HAPANELD_ADB_FIXTURE"), (long)getpid());
    int outside = fixture_render(0, text, sizeof text);
    int fd = open(path, O_CREAT | O_TRUNC | O_WRONLY, 0600);
    if (fd < 0 || write(fd, outside ? "service" : "root", outside ? 7 : 4) < 0) abort();
    close(fd);
}
static int custody_proc(const char *path) {
    char text[512];
    (void)fixture_render(!strcmp(path, "/proc/1/cgroup"), text, sizeof text);
    FILE *stream = tmpfile(); if (!stream) abort();
    if (fputs(text, stream) < 0 || fflush(stream) || fseek(stream, 0, SEEK_SET)) abort();
    int fd = dup(fileno(stream)); fclose(stream);
    if (!strcmp(path, "/proc/self/cgroup")) custody_receipt();
    return fd;
}
static int __attribute__((unused)) fixture_fstatfs(int fd, struct statfs *fs) {
    int result = fstatfs(fd, fs);
    if (!result && fixture_custody && fd == fixture_root_directory)
        fs->f_type = fixture_magic != FIXTURE_MAGIC_REAL ? fixture_magic : fixture_root_kind == FIXTURE_UNIFIED ? 0x63677270 : 0x27e0eb;
    return result;
}
static ssize_t fixture_write(int fd, const void *bytes, size_t count) {
    if (fixture_custody && fd == fixture_root_fd) {
        char expected[32]; int length = snprintf(expected, sizeof expected, "%ld\n", (long)getpid());
        if ((size_t)length != count || memcmp(expected, bytes, count)) abort();
        if (access(fixture_path("custody-write-fails"), F_OK) == 0) { errno = EPERM; return -1; }
        if (access(fixture_path("custody-no-effect"), F_OK)) fixture_migrated |= fixture_root_kind;
        custody_receipt(); return (ssize_t)count;
    }
    return write(fd, bytes, count);
}
static int fixture_close(int fd) {
    if (fd == fixture_root_fd) fixture_root_fd = -1;
    if (fd == fixture_root_directory) fixture_root_directory = -1;
    return close(fd);
}
static pid_t fixture_fork(void) {
    pid_t child = fork();
    if (!child && fixture_custody) custody_receipt();
    return child;
}
static int fixture_open(const char *path, int flags, ...) {
    mode_t mode = 0;
    if (flags & O_CREAT) { va_list ap; va_start(ap, flags); mode = (mode_t)va_arg(ap, int); va_end(ap); }
    if (fixture_custody && (!strcmp(path, "/proc/self/cgroup") || !strcmp(path, "/proc/1/cgroup"))) return custody_proc(path);
    if (fixture_custody && (!strcmp(path, "/sys/fs/cgroup") || !strcmp(path, "/dev/memcg") || !strcmp(path, "/acct"))) {
        fixture_root_kind = path[1] == 's' ? FIXTURE_UNIFIED : path[1] == 'd' ? FIXTURE_MEMORY : FIXTURE_CPUACCT;
        fixture_root_directory = open(fixture_path("cgroup"), flags, mode); return fixture_root_directory;
    }
    if (!strcmp(path, "/proc/self/exe")) {
        if (!access(fixture_path("superseded"), F_OK)) return open(path, flags, mode);
        if (!access(fixture_path("superseded-mid"), F_OK))
            (void)rename(fixture_path("superseded-mid"), fixture_path("superseded"));
        return open(fixture_path("helper/helper"), flags, mode);
    }
    return open(path, flags, mode);
}
static int fixture_openat(int directory, const char *name, int flags, ...) {
    mode_t mode = 0;
    if (flags & O_CREAT) { va_list arguments; va_start(arguments, flags); mode = (mode_t)va_arg(arguments, int); va_end(arguments); }
    if ((flags & O_CREAT) && access(fixture_path("fence-write-fails"),F_OK)==0 &&
        (!strcmp(name,"network-adb-recovery.fence") || !strcmp(name,".remote-debug-security-authority.v1.publish"))) { errno=ENOSPC; return -1; }
    int fd = openat(directory,name,flags,mode);
    if (fixture_custody && directory == fixture_root_directory && !strcmp(name, "cgroup.procs")) fixture_root_fd = fd;
    return fd;
}
static int fixture_unlinkat(int directory, const char *name, int flags) {
    if(!strcmp(name,"remote-debug-security-authority.v1") && access(fixture_path("authority-readonly"),F_OK)==0) { errno=EROFS; return -1; }
    return unlinkat(directory,name,flags);
}
static int fixture_execve(const char *path, char *const arguments[], char *const environment[]) {
    extern char **environ;
    /* Only property fixtures need the host fixture directory. Shells use the real clean env. */
    return execve(path, arguments, !strcmp(path,"/proc/self/exe") ? environ : environment);
}
int __android_log_write(int priority, const char *tag, const char *text) {
    char line[1024];
    int length = snprintf(line, sizeof line, "%d %s %s\n", priority, tag, text);
    int fd = open(fixture_path("android.log"), O_WRONLY | O_CREAT | O_APPEND | O_CLOEXEC, 0600);
    if (fd < 0 || length < 0 || (size_t)length >= sizeof line || write(fd, line, (size_t)length) != length) abort();
    close(fd); return 1;
}
/* init's side of properties: reads in process, as the helper reads the property area; writes from
 * the setprop child the helper starts (main below), which the 2 s capture can kill. */
static void fixture_put(const char *name, const char *value) {
    FILE *f = fopen(fixture_path(name), "w"); if (!f) abort(); fputs(value, f); fclose(f);
}
int fixture_props_get(const char *name, char *out, size_t capacity) {
    if (!strcmp(name, "init.svc.adbd")) {
        FILE *sf = fopen(fixture_path("close-adb-when-staged"), "r");
        if (sf) {
            char stage[700] = "";
            if (fgets(stage, sizeof stage, sf)) {
                stage[strcspn(stage, "\r\n")] = 0;
                if (stage[0] && access(stage, F_OK) == 0) {
                    fclose(sf);
                    if (capacity < 8) return -1;
                    memcpy(out, "stopped", 8);
                    return 0;
                }
            }
            fclose(sf);
        }
    }
    char text[1024] = ""; FILE *f = fopen(fixture_path(name), "r");
    if (f) { if (!fgets(text, sizeof text, f)) text[0] = 0; fclose(f); }
    text[strcspn(text, "\r\n")] = 0;
    if (strlen(text) >= capacity) return -1;
    memcpy(out, text, strlen(text) + 1);
    return 0;
}
int fixture_props_set(const char *name, const char *value) {
    FILE *log = fopen(fixture_path("props.writes"), "a");
    if (!log || fprintf(log, "%s=%s\n", name, value) < 0 || fclose(log)) abort();
    if (access(fixture_path("fail-setprop"), F_OK) == 0) return -1;
    if (!strcmp(name, "ctl.stop")) {
        fixture_put("init.svc.adbd", "stopped"); fixture_put("tcp", "");
        DIR *members = opendir(getenv("HAPANELD_ADB_FIXTURE")); struct dirent *entry;
        while (members && (entry = readdir(members))) {
            long pid = 0; char extra, kind[16] = "";
            if (sscanf(entry->d_name, "custody-%ld%c", &pid, &extra) != 1 || pid <= 1) continue;
            FILE *f = fopen(fixture_path(entry->d_name), "r");
            if (f) { if (!fgets(kind, sizeof kind, f)) kind[0] = 0; fclose(f); }
            if (!strcmp(kind, "service")) (void)kill((pid_t)pid, SIGKILL);
        }
        if (members) closedir(members);
    } else if (!strcmp(name, "ctl.restart")) {
        int calls = open(fixture_path("restart.calls"), O_WRONLY | O_CREAT | O_APPEND, 0600);
        if (calls < 0 || write(calls, "restart\n", 8) != 8) abort();
        close(calls);
        while (access(fixture_path("pause-restart"), F_OK) == 0) usleep(5000);
        if (access(fixture_path("no_backup/network-adb-recovery.fence"), F_OK) ||
            access(fixture_path("no_backup/.remote-debug-security-authority.v1.publish"), F_OK)) fixture_put("unfenced-reopen", "yes");
        fixture_put("init.svc.adbd", "running");
        fixture_put("tcp", access(fixture_path("loopback-only"), F_OK) == 0 ? "0: 0100007F:15B3 00000000:0000 0A\n" : "0: 00000000:15B3 00000000:0000 0A\n");
    } else fixture_put(name, value);
    return 0;
}
#define props_get fixture_props_get
#define close fixture_close
#define fstatfs fixture_fstatfs
#define write fixture_write
#define fork fixture_fork
#define open fixture_open
#define openat fixture_openat
#define unlinkat fixture_unlinkat
#define execve fixture_execve
#define mmap fixture_mmap
#define ADB_RECOVERY_GETPROP "/proc/self/exe"
#define ADB_RECOVERY_SETPROP "/proc/self/exe"
#define ADB_RECOVERY_SHELL "/bin/sh"
#define ADB_RECOVERY_TCP fixture_path("tcp")
#define ADB_RECOVERY_TCP6 fixture_path("tcp6")
#define ADB_RECOVERY_FENCE_PARENT fixture_path("no_backup")
#define ADB_RECOVERY_SOCKET fixture_socket
#define ADB_RECOVERY_DIRECTORY fixture_path("helper")
#define ADB_RECOVERY_BOOT_ID fixture_path("boot_id")
#define ADB_RECOVERY_MAIN_SOCKET fixture_main_socket
static unsigned fixture_lease_ms=600;
#define ADB_RECOVERY_LEASE_MS fixture_lease_ms
#define __ANDROID__ 1
#include "../src/adb_recovery.c"
#undef __ANDROID__
#undef close
#undef fstatfs
#undef write
#undef fork
#undef open
#undef openat
#undef unlinkat
#undef execve
#undef mmap
static int fixture_main_bind(int fd, const struct sockaddr *address, socklen_t length) {
    const char *path = getenv("HAPANELD_MAIN_FIXTURE_PATH");
    const struct sockaddr_un *unix_address = (const struct sockaddr_un *)address;
    if (path && *path && address->sa_family == AF_UNIX && !unix_address->sun_path[0] &&
        length == offsetof(struct sockaddr_un, sun_path) + 1 + strlen(fixture_main_socket) &&
        !memcmp(unix_address->sun_path + 1, fixture_main_socket, strlen(fixture_main_socket))) {
        struct sockaddr_un mapped = { .sun_family = AF_UNIX };
        if (strlen(path) >= sizeof mapped.sun_path) { errno = ENAMETOOLONG; return -1; }
        memcpy(mapped.sun_path, path, strlen(path) + 1);
        return bind(fd, (struct sockaddr *)&mapped, offsetof(struct sockaddr_un, sun_path) + strlen(path) + 1);
    }
    return bind(fd, address, length);
}
#define bind fixture_main_bind
#define SOCK_NAME fixture_main_socket
#define main lifecycle_fixture_main
#include "../src/main.c"
#undef main
#undef bind
static int failures;
#define CHECK(c,m) do { if (!(c)) { fprintf(stderr,"FAIL: %s\n",m); failures++; } } while (0)
static pid_t owner = -1, fixture_guardian = -1, socket_worker = -1;
static void put(const char *name, const char *value) {
    FILE *f = fopen(fixture_path(name), "w"); if (!f) abort(); fputs(value, f); fclose(f);
}
static char *get(const char *name) {
    static char text[1024]; FILE *f = fopen(fixture_path(name), "r"); text[0] = 0;
    if (f) { if (!fgets(text, sizeof text, f)) text[0] = 0; fclose(f); } return text;
}
static int connect_recovery(const char *socket_name) {
    int fd = socket(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC, 0);
    struct sockaddr_un addr = { .sun_family = AF_UNIX };
    socklen_t length = offsetof(struct sockaddr_un, sun_path) + 1 + strlen(socket_name);
    const char *path = getenv("HAPANELD_MAIN_FIXTURE_PATH");
    if (path && *path && !strcmp(socket_name, fixture_main_socket)) {
        if (strlen(path) >= sizeof addr.sun_path) abort();
        memcpy(addr.sun_path, path, strlen(path) + 1);
        length = offsetof(struct sockaddr_un, sun_path) + strlen(path) + 1;
    } else memcpy(addr.sun_path + 1, socket_name, strlen(socket_name));
    if (fd < 0 || connect(fd, (struct sockaddr *)&addr, length)) { if (fd >= 0) close(fd); return -1; }
    struct timeval timeout = { .tv_sec = 15 };
    setsockopt(fd,SOL_SOCKET,SO_RCVTIMEO,&timeout,sizeof timeout); return fd;
}
static int connect_owner(void) { return connect_recovery(fixture_main_socket); }
static int request(const char *text, char *out, size_t size) {
    int fd = connect_owner(); if (fd < 0) return -1;
    if (write_all(fd,text,strlen(text))) { close(fd); return -1; }
    read_deadline=now_ms()+15000;
    int rc=read_line(fd,out,size); close(fd); return rc;
}
static int network_is(const char *state) { return !strcmp(get("init.svc.adbd"),state); }
static int wait_network(const char *state) {
    long long until = now_ms() + 10000;
    while (now_ms() < until) { if (network_is(state)) return 1; usleep(20000); }
    return network_is(state);
}
static void kill_direct_children(pid_t parent) {
    char proc[128];
    snprintf(proc, sizeof proc, "/proc/%ld/task/%ld/children", (long)parent, (long)parent);
    FILE *f = fopen(proc, "r");
    if (!f) return;
    long child;
    while (fscanf(f, "%ld", &child) == 1) if (child > 1) (void)kill((pid_t)child, SIGKILL);
    fclose(f);
}
static void reap_all_children(void) {
    long long until = now_ms() + 5000;
    for (;;) {
        pid_t r = waitpid(-1, NULL, WNOHANG);
        if (r > 0) continue;
        if (r < 0 && errno == ECHILD) break;
        if (r < 0 && errno == EINTR) continue;
        kill_direct_children(getpid());
        if (now_ms() >= until) break;
        usleep(10000);
    }
}
static void stop(void) {
    if (owner > 1) {
        (void)kill(owner, SIGSTOP);
        kill_direct_children(owner);
        (void)kill(owner, SIGKILL);
        while (waitpid(owner, NULL, 0) < 0 && errno == EINTR) {}
        owner = -1;
    }
    if (fixture_guardian > 1) { (void)kill(fixture_guardian, SIGKILL); while (waitpid(fixture_guardian, NULL, 0) < 0 && errno == EINTR) {} fixture_guardian = -1; }
    if (socket_worker > 1) { (void)kill(socket_worker, SIGKILL); while (waitpid(socket_worker, NULL, 0) < 0 && errno == EINTR) {} socket_worker = -1; }
    reap_all_children();
}
static void prepare(void) {
    unlink(fixture_path("android.log"));
    unlink(fixture_path("no_backup/network-adb-recovery.fence"));
    unlink(fixture_path("no_backup/.remote-debug-security-authority.v1.publish"));
    unlink(fixture_path("unfenced-reopen"));
    unlink(fixture_path("getprop-child")); unlink(fixture_path("setprop-child")); unlink(fixture_path("props.writes"));
    put("init.svc.adbd","running");put("persist.adb.tcp.port","");put("service.adb.tcp.port","5555");
    put("tcp","0: 00000000:15B3 00000000:0000 0A\n");put("tcp6","");
    if (mkdir(ADB_RECOVERY_DIRECTORY,0700) && errno != EEXIST) abort();
    int source = open("/proc/self/exe", O_RDONLY), target = open(fixture_path("helper/helper"), O_WRONLY|O_CREAT|O_TRUNC|O_NOFOLLOW,0700);
    if(source<0 || target<0)abort();
    char bytes[16384]; ssize_t n;
    while((n=read(source,bytes,sizeof bytes))>0){ ssize_t used=0; while(used<n){ssize_t w=write(target,bytes+used,(size_t)(n-used));if(w<=0)abort();used+=w;} }
    if(n<0 || close(source) || close(target))abort();
}
static void start(void) {
    prepare();
    owner=fork();if(!owner){
        if (fixture_group_leader && setpgid(0, 0)) _exit(98);
        int null = open("/dev/null", O_WRONLY);
        if (null < 0 || dup2(null, STDERR_FILENO) < 0) _exit(99);
        if (null != STDERR_FILENO) close(null);
        char *arguments[] = {"hapaneld-helper", NULL};
        _exit(lifecycle_fixture_main(1, arguments));
    }
    char response[160];int ready=0;
    /* Fixture readiness, not a product deadline: a loaded host can take over a second to copy and start it. */
    for(int i=0;i<500;i++){if(!request("STATUS\n",response,sizeof response)){ready=1;break;}usleep(10000);}
    CHECK(ready,"main worker socket starts with independent lifecycle recovery");
    int connected = connect_owner(); struct ucred peer; socklen_t peer_size = sizeof peer;
    if (connected >= 0 && !getsockopt(connected, SOL_SOCKET, SO_PEERCRED, &peer, &peer_size))
        CHECK(peer.pid == owner, "main socket credentials identify the lifecycle owner that reserved the listener");
    if (connected >= 0) close(connected);
    char proc[128];snprintf(proc,sizeof proc,"/proc/%ld/task/%ld/children",(long)owner,(long)owner);
    FILE*f=fopen(proc,"r");long child=-1, worker_pid=-1;if(f){if (fscanf(f,"%ld %ld",&child,&worker_pid) != 2) worker_pid = -1;fclose(f);}fixture_guardian=(pid_t)child; socket_worker=(pid_t)worker_pid;
    CHECK(socket_worker > 1 && socket_worker != owner, "lifecycle owner has a separate main socket worker");
    CHECK(fixture_guardian>1,"recovery owner has an independent guardian");
}
static const char *fixture_nonce="aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa";
static void arm(void) {
    char command[100],response[160];snprintf(command,sizeof command,"ARM %s\n",fixture_nonce);
    CHECK(!request(command,response,sizeof response)&&!strcmp(response,"OK"),"lease arms before runtime close");
    CHECK(network_is("stopped"),"managed lease closes adbd");
    CHECK(!strcmp(get("persist.adb.tcp.port"),"5555"),"closure preserves positive reboot fallback");
    CHECK(access(fixture_path("getprop-child"),F_OK)!=0,"the lease reads properties without a getprop child");
    char writes[4096]=""; FILE *log=fopen(fixture_path("props.writes"),"r");
    if(log){size_t n=fread(writes,1,sizeof writes-1,log);writes[n]=0;fclose(log);}
    CHECK(strstr(writes,"persist.adb.tcp.port=5555\n")&&strstr(writes,"service.adb.tcp.port=-1\nctl.stop=adbd\n"),
          "closure asks init for the boot fallback, the runtime port and the adbd stop, in that order");
}
/* Observe lease deadlines, with margins for property subprocesses and host scheduling. */
static void wait_until(long long deadline) {
    while (now_ms() < deadline) usleep(5000);
}
static int line_count(const char *name) {
    FILE *input = fopen(fixture_path(name), "r");
    char line[1024]; int count = 0;
    while (input && fgets(line, sizeof line, input)) count++;
    if (input) fclose(input);
    return count;
}
static int reopen_log_count(void) { return line_count("android.log"); }
static void check_reopen_log(const char *expected_actor, pid_t expected_pid,
                             long long renewed_before, long long renewed_after,
                             long long reopened_after) {
    long long until = now_ms() + 3000;
    while (!reopen_log_count() && now_ms() < until) usleep(5000);
    CHECK(reopen_log_count() == 1, "successful lease reopen emits exactly one Android warning with stderr discarded");
    char line[1024], build[65], boot[65], actor[16], extra;
    unsigned gap = 0, threshold = 0; long emitter = 0, recorded_owner = 0;
    long long renewed = 0, triggered = 0, reopened = 0, owner_started = 0;
    snprintf(line, sizeof line, "%s", get("android.log"));
    if (*line) printf("reopen diagnostic: %s", line);
    int fields = sscanf(line, "5 AdbLease adb_lease event=reopen cause=lease gap_ms=%u lease_ms=%u renewed_ms=%lld triggered_ms=%lld reopened_ms=%lld helper_build=%64s boot_id=%64s owner_pid=%ld owner_started_ms=%lld pid=%ld actor=%15s %c",
        &gap, &threshold, &renewed, &triggered, &reopened, build, boot, &recorded_owner, &owner_started, &emitter, actor, &extra);
    CHECK(fields == 11, "lease reopen diagnostic has the structured Android warning schema");
    if (fields != 11) return;
    CHECK(gap >= fixture_lease_ms && threshold == fixture_lease_ms && triggered - renewed == gap &&
          renewed >= renewed_before && renewed <= renewed_after && reopened >= triggered && reopened >= reopened_after &&
          reopened <= now_ms() && owner_started > 0 && owner_started <= renewed,
          "lease reopen diagnostic reports the triggering renewal gap and monotonic recovery time");
    char actual_boot[65] = ""; FILE *input = fopen("/proc/sys/kernel/random/boot_id", "r");
    if (input) { if (fscanf(input, "%64s", actual_boot) != 1) actual_boot[0] = 0; fclose(input); }
    int actor_matches = expected_actor ? emitter == expected_pid && !strcmp(actor, expected_actor) :
        (!strcmp(actor, "owner") && emitter == owner) || (!strcmp(actor, "guardian") && emitter == fixture_guardian);
    CHECK(!strcmp(build, HAPANELD_BUILD_ID) && !strcmp(boot, actual_boot) && recorded_owner == owner && actor_matches,
          "lease reopen diagnostic identifies the exact helper boot owner and recovery actor");
}
static void reopen_diagnostic_tests(void) {
    char command[100], response[160];
    long long arm_before, arm_after;
    fixture_lease_ms = 2000;
    start();
    CHECK(!kill(fixture_guardian, SIGSTOP), "diagnostic fixture isolates owner expiry from the guardian");
    arm(); usleep(100000);
    long long beat_before = now_ms();
    snprintf(command, sizeof command, "BEAT %s\n", fixture_nonce);
    CHECK(!request(command, response, sizeof response) && !strcmp(response, "OK"), "diagnostic fixture renews the actual recovery lease");
    long long beat_after = now_ms();
    CHECK(wait_network("running"), "owner expiry successfully reopens for the diagnostic fixture");
    check_reopen_log("owner", owner, beat_before, beat_after, beat_after);
    CHECK(!kill(fixture_guardian, SIGCONT), "diagnostic fixture resumes the independent guardian");
    usleep(150000);
    CHECK(reopen_log_count() == 1, "owner and guardian do not duplicate one lease reopen diagnostic");
    arm(); CHECK(wait_network("running"), "a rearmed lease expires through the same recovery owner");
    long long second_until = now_ms() + 3000;
    while (reopen_log_count() < 2 && now_ms() < second_until) usleep(5000);
    CHECK(reopen_log_count() == 2, "a later armed lease emits its own reopen diagnostic");
    stop();

    fixture_lease_ms = 600;
    start(); CHECK(!kill(fixture_guardian, SIGSTOP), "diagnostic fixture defers guardian until owner starts reopening");
    arm_before = now_ms(); arm(); arm_after = now_ms();
    put("pause-restart", "yes"); unlink(fixture_path("restart.calls"));
    long long concurrent_until = now_ms() + 3000;
    while (line_count("restart.calls") < 1 && now_ms() < concurrent_until) usleep(5000);
    CHECK(line_count("restart.calls") == 1, "owner begins a lease-driven network reopen");
    CHECK(!kill(fixture_guardian, SIGCONT), "guardian resumes during the owner's network proof");
    concurrent_until = now_ms() + 3000;
    while (line_count("restart.calls") < 2 && now_ms() < concurrent_until) usleep(5000);
    CHECK(line_count("restart.calls") == 2, "owner and guardian both attempt the same lease reopen");
    unlink(fixture_path("pause-restart"));
    CHECK(wait_network("running"), "concurrent lease recovery successfully restores network ADB");
    usleep(150000);
    check_reopen_log(NULL, 0, arm_before, arm_after, arm_after);
    stop();

    start(); unlink(fixture_path("restart.calls"));
    arm_before = now_ms(); arm(); arm_after = now_ms();
    put("loopback-only", "yes");
    int slow = connect_recovery(fixture_socket); CHECK(slow >= 0 && !write_all(slow, "S", 1), "diagnostic fixture blocks owner framing to force guardian expiry");
    long long deadline = now_ms() + 3000;
    while (!line_count("restart.calls") && now_ms() < deadline) usleep(10000);
    CHECK(line_count("restart.calls") >= 1 && reopen_log_count() == 0, "unproved network reopen emits no success diagnostic");
    long long allowed_at = now_ms(); unlink(fixture_path("loopback-only"));
    deadline = now_ms() + 5000;
    while (!reopen_log_count() && now_ms() < deadline) usleep(10000);
    check_reopen_log("guardian", fixture_guardian, arm_before, arm_after, allowed_at);
    close(slow); usleep(150000);
    CHECK(reopen_log_count() == 1, "delayed guardian recovery and owner retry emit one success diagnostic");
    stop();

    fixture_lease_ms = 1000;
    start(); arm(); arm_after = now_ms();
    snprintf(command, sizeof command, "RECOVER %s\n", fixture_nonce);
    CHECK(!request(command, response, sizeof response) && !strcmp(response, "OK"), "diagnostic fixture explicitly recovers before lease expiry");
    wait_until(arm_after + 1150);
    CHECK(reopen_log_count() == 0, "explicit recovery is not reported as lease expiry");
    stop();

    fixture_lease_ms = 3000;
    start(); CHECK(!kill(fixture_guardian, SIGSTOP), "diagnostic fixture isolates app-removal recovery from guardian expiry");
    arm_before = now_ms(); arm(); arm_after = now_ms();
    put("loopback-only", "yes"); unlink(fixture_path("restart.calls"));
    CHECK(!rmdir(APP_DATA) && !rmdir(APP_USER_DATA), "diagnostic fixture removes app data before lease expiry");
    deadline = arm_before + 2900;
    while (!line_count("restart.calls") && now_ms() < deadline) usleep(5000);
    CHECK(line_count("restart.calls") >= 1, "app-removal recovery begins before lease expiry");
    wait_until(arm_after + 3150);
    CHECK(!mkdir(APP_DATA, 0700) && !mkdir(APP_USER_DATA, 0700), "diagnostic fixture restores app data during pending recovery");
    unlink(fixture_path("loopback-only"));
    CHECK(!kill(fixture_guardian, SIGCONT), "diagnostic fixture resumes guardian after nonlease recovery crossed expiry");
    deadline = now_ms() + 5000;
    while (strcmp(get("tcp"), "0: 00000000:15B3 00000000:0000 0A\n") && now_ms() < deadline) usleep(5000);
    CHECK(!strcmp(get("tcp"), "0: 00000000:15B3 00000000:0000 0A\n"), "pending app-removal recovery proves network ADB after the lease deadline");
    usleep(150000);
    CHECK(reopen_log_count() == 0, "app-removal recovery crossing expiry retains its initiating nonlease cause");
    stop();
    fixture_lease_ms = 600;
}
/* The steady state: the app beats every 30 s while network ADB is already closed. A beat then
 * starts no property child and writes nothing; a beat after something reopened adbd closes it again. */
static void steady_beat_tests(void) {
    char command[100], response[160];
    start(); arm();
    unlink(fixture_path("getprop-child")); unlink(fixture_path("setprop-child")); unlink(fixture_path("props.writes"));
    snprintf(command, sizeof command, "BEAT %s\n", fixture_nonce);
    CHECK(!request(command,response,sizeof response) && !strcmp(response,"OK"), "a beat on a closed network renews the lease");
    CHECK(access(fixture_path("getprop-child"),F_OK)!=0 && access(fixture_path("setprop-child"),F_OK)!=0,
          "a beat on an already closed network starts no property child");
    CHECK(access(fixture_path("props.writes"),F_OK)!=0, "a beat on an already closed network writes no property");
    CHECK(network_is("stopped"), "a closed network stays closed across beats");
    /* Something else changed one part of the closed state: the next beat closes it all again. */
    const char *const cases[3][4] = {
        { "init.svc.adbd", "running", "", "a beat closes adbd that something else restarted" },
        { "service.adb.tcp.port", "5555", "", "a beat resets a runtime port something else set" },
        { "tcp", "0: 00000000:15B3 00000000:0000 0A\n", "", "a beat closes a listener something else opened" },
    };
    for (int i = 0; i < 3; i++) {
        put(cases[i][0], cases[i][1]); unlink(fixture_path("props.writes"));
        CHECK(!request(command,response,sizeof response) && !strcmp(response,"OK"), "a beat after an outside change renews the lease");
        CHECK(access(fixture_path("props.writes"),F_OK)==0 && network_is("stopped") &&
              !strcmp(get("service.adb.tcp.port"),"-1") && !*get("tcp"), cases[i][3]);
    }
    stop();
}
static void heartbeat_tests(void) {
    const char *second = "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb";
    char command[100], response[160];
    fixture_lease_ms = 3000;
    start(); arm();
    snprintf(command, sizeof command, "ARM %s\n", second);
    CHECK(!request(command,response,sizeof response) && !strcmp(response,"OK"),
          "replacement session arms a fresh lease");
    long long armed_after = now_ms();
    wait_until(armed_after + 300);
    snprintf(command, sizeof command, "BEAT %s\n", fixture_nonce);
    CHECK(!request(command,response,sizeof response) && !strcmp(response,"ERR"),
          "superseded heartbeat is rejected");
    CHECK(wait_network("running"),"superseded heartbeat cannot renew the current lease");
    stop();

    start(); arm();
    snprintf(command, sizeof command, "ARM %s\n", second);
    CHECK(!request(command,response,sizeof response) && !strcmp(response,"OK"),
          "current heartbeat session arms");
    armed_after = now_ms();
    wait_until(armed_after + 800);
    snprintf(command, sizeof command, "BEAT %s\n", second);
    CHECK(!request(command,response,sizeof response) && !strcmp(response,"OK"),
          "current heartbeat is accepted");
    wait_until(armed_after + 3150);
    CHECK(network_is("stopped"),"current heartbeat keeps ADB closed beyond the original lease");
    CHECK(wait_network("running"),"current heartbeat renewal eventually expires");
    stop();
    fixture_lease_ms = 600;
}
static void passive_renewal_tests(void) {
    const char *other_nonce = "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb";
    const char *outside_listener = "0: 00000000:15B3 00000000:0000 0A\n";
    char command[100], response[160];

    fixture_lease_ms = 3000;
    start(); arm(); long long armed_after = now_ms();
    snprintf(command, sizeof command, "RENEW %s\n", other_nonce);
    CHECK(!request(command, response, sizeof response) && !strcmp(response, "ERR"),
          "an unrelated nonce cannot renew the recovery lease");
    wait_until(armed_after + 800);
    unlink(fixture_path("props.writes"));
    snprintf(command, sizeof command, "RENEW %s\n", fixture_nonce);
    CHECK(!request(command, response, sizeof response) && !strcmp(response, "OK"),
          "the exact lease nonce renews while the listener is closed");
    CHECK(access(fixture_path("props.writes"), F_OK) != 0, "passive renewal writes no property");
    wait_until(armed_after + 3150);
    CHECK(network_is("stopped"), "passive renewal keeps ADB closed beyond the original lease");
    CHECK(wait_network("running"), "passive renewal still expires when the app goes away");
    stop();

    start(); arm();
    put("tcp", outside_listener);
    unlink(fixture_path("props.writes"));
    CHECK(!request(command, response, sizeof response) && !strcmp(response, "ERR"),
          "passive renewal refuses a listener opened by another actor");
    CHECK(!strcmp(get("tcp"), outside_listener) && access(fixture_path("props.writes"), F_OK) != 0,
          "passive renewal leaves the outside listener untouched");
    snprintf(command, sizeof command, "RECOVER %s\n", other_nonce);
    CHECK(!request(command, response, sizeof response) && !strcmp(response, "OK"),
          "intentional recovery still opens ADB");
    snprintf(command, sizeof command, "RENEW %s\n", fixture_nonce);
    CHECK(!request(command, response, sizeof response) && !strcmp(response, "ERR") && network_is("running"),
          "a superseded nonce cannot interfere with intentional recovery");
    stop();
    fixture_lease_ms = 600;
}
static void absent_data_test(void) {
    fixture_lease_ms = 60000;
    start(); arm();
    CHECK(!rmdir(APP_DATA) && !rmdir(APP_USER_DATA),"controlled app data is removed");
    /* The 60-second lease separates prompt absence recovery from expiry without a tight host race. */
    CHECK(wait_network("running"),"absent app data promptly reopens ADB before lease expiry");
    stop();
    CHECK(!mkdir(APP_DATA,0700) && !mkdir(APP_USER_DATA,0700),"controlled app data is restored");
    fixture_lease_ms = 600;
}
/* Only the managed trigger can reopen here: the actuator is held, so the retirement block
 * cannot act, and the 60-second lease keeps the fixture_guardian's expiry path idle. */
static void managed_absent_trigger_test(void) {
    recovery_lease *shared = fixture_lease_region;
    fixture_lease_ms = 60000;
    start(); arm();
    int held = 0;
    for (int i = 0; i < 100 && !held; i++) { int expected = 0; held = atomic_compare_exchange_strong(&shared->actuator, &expected, 2); if (!held) usleep(5000); }
    CHECK(held,"test holds the recovery actuator");
    CHECK(!rmdir(APP_DATA) && !rmdir(APP_USER_DATA),"controlled app data is removed under a held actuator");
    CHECK(wait_network("running"),"managed lease reopens ADB on absent app data while the actuator is held");
    CHECK(atomic_load(&shared->actuator) == 2,"retirement path did not take the held actuator");
    CHECK(!mkdir(APP_DATA,0700) && !mkdir(APP_USER_DATA,0700),"controlled app data is restored after held-actuator case");
    atomic_store(&shared->actuator, 0);
    stop();
    fixture_lease_ms = 600;
}
static void unauthorized_test(void) {
    for (int alias = 0; alias < 2; alias++) {
    pid_t stranger = fork();
    if (!stranger) {
        if (setuid(65534)) _exit(99);
        int fd = connect_recovery(alias ? fixture_socket : fixture_main_socket);
        if (fd < 0) _exit(98);
        (void)send(fd, "STATUS\n", 7, MSG_NOSIGNAL);
        char byte; int count = (int)read(fd, &byte, 1); close(fd);
        _exit(count <= 0 ? 0 : 97);
    }
    int status; while(waitpid(stranger,&status,0)<0&&errno==EINTR){}
    CHECK(WIFEXITED(status) && WEXITSTATUS(status)==0,"unrelated local UID cannot access administrator socket");
    }
}
static pid_t command_worker(void) {
    char proc[128]; snprintf(proc,sizeof proc,"/proc/%ld/task/%ld/children",(long)owner,(long)owner);
    FILE *input=fopen(proc,"r"); if(!input)return -1;
    long child, result=-1;
    while(fscanf(input,"%ld",&child)==1)if(child!=(long)fixture_guardian && child!=(long)socket_worker)result=child;
    fclose(input);return (pid_t)result;
}
static void worker_death_test(void) {
    stop(); fixture_lease_ms = 60000; start();
    arm();
    int fd=connect_owner();const char *program="sleep 30";char header[100];
    snprintf(header,sizeof header,"SHELL 30000 %zu\n",strlen(program));write_all(fd,header,strlen(header));write_all(fd,program,strlen(program));
    pid_t worker=-1;
    long long spawn_until = now_ms() + 3000;
    while (now_ms() < spawn_until) { worker = command_worker(); if (worker > 1) break; usleep(10000); }
    CHECK(worker>1,"shell has a supervised execution worker");
    if(worker>1)kill(worker,SIGKILL);
    CHECK(wait_network("running"),"execution worker death reopens before lease expiry");close(fd);
    fixture_lease_ms = 600;
}
static void occupied_main_test(void) {
    int listener = open_main_listener(0);
    CHECK(listener >= 0, "occupied-main fixture reserves an incompatible main listener");
    unlink(fixture_path("restart.calls"));
    put("init.svc.adbd", "stopped");
    pid_t candidate = fork();
    if (!candidate) {
        char *arguments[] = {"hapaneld-helper", NULL};
        _exit(lifecycle_fixture_main(1, arguments));
    }
    int status = 0; pid_t reaped = 0;
    for (int i = 0; i < 100 && !reaped; i++) { reaped = waitpid(candidate, &status, WNOHANG); if (!reaped) usleep(10000); }
    CHECK(reaped == candidate && WIFEXITED(status) && WEXITSTATUS(status) == 1,
          "occupied main refuses startup instead of looping or replacing its owner");
    CHECK(network_is("stopped") && access(fixture_path("restart.calls"), F_OK),
          "occupied main refusal cannot mutate the network recovery route");
    int alias = connect_recovery(fixture_socket);
    CHECK(alias < 0, "occupied main refusal cannot publish a second recovery owner");
    if (alias >= 0) close(alias);
    if (!reaped) { kill(candidate, SIGKILL); waitpid(candidate, NULL, 0); }
    if (listener >= 0) close(listener);
}
static void main_worker_loss_test(void) {
    fixture_lease_ms = 60000;
    start(); arm();
    put("pause-restart", "yes"); unlink(fixture_path("restart.calls"));
    CHECK(!kill(socket_worker, SIGKILL), "main worker loss fixture kills only the socket worker");
    long long until = now_ms() + 1500;
    while (!line_count("restart.calls") && now_ms() < until) usleep(5000);
    CHECK(line_count("restart.calls") == 1, "main worker loss starts independent network recovery");
    int pending = connect_owner();
    if (pending >= 0) (void)write_all(pending, "PING\n", 5);
    struct pollfd ready = { .fd = pending, .events = POLLIN };
    CHECK(pending >= 0 && poll(&ready, 1, 100) == 0,
          "main worker cannot restart before network recovery is proved");
    unlink(fixture_path("pause-restart"));
    CHECK(wait_network("running"), "main worker loss restores the surviving network route");
    read_deadline = now_ms() + 4000; char response[160];
    CHECK(pending >= 0 && !read_line(pending, response, sizeof response) && !strcmp(response, "OK"),
          "main worker restarts after recovery proof and serves ordinary commands");
    if (pending >= 0) close(pending);
    socket_worker = command_worker();
    CHECK(socket_worker > 1, "main worker successor remains owned by the same lifecycle parent");
    CHECK(!request("STATUS\n", response, sizeof response) && strstr(response, " 0 0 "),
          "main worker restart leaves effective management disarmed");
    stop(); fixture_lease_ms = 600;
}
static void ipc_peer_test(void) {
    char name[80]; snprintf(name, sizeof name, "hapaneld-ipc-auth-%ld", (long)getpid());
    struct sockaddr_un address = { .sun_family = AF_UNIX };
    memcpy(address.sun_path + 1, name, strlen(name));
    int listener = socket(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC, 0);
    if (listener < 0 || bind(listener, (struct sockaddr *)&address, offsetof(struct sockaddr_un, sun_path) + 1 + strlen(name)) || listen(listener, 1)) abort();
    pid_t stranger = fork();
    if (!stranger) {
        close(listener);
        if (setuid(65534)) _exit(99);
        int connection = connect_recovery(name);
        if (connection < 0) _exit(98);
        (void)write_all(connection, "STATUS\n", 7);
        char response; int count = (int)recv(connection, &response, 1, 0);
        close(connection); _exit(count <= 0 ? 0 : 97);
    }
    int client = accept4(listener, NULL, NULL, SOCK_CLOEXEC);
    if (client < 0 || owner_channel_open()) abort();
    char header[7]; if (recv(client, header, sizeof header, MSG_WAITALL) != sizeof header) abort();
    lease = fixture_lease_region; memset(lease, 0, sizeof *lease);
    conn_ctx fake = { .fd = client, .caller = HELPER_CALLER_ROOT, .request = "STATUS", .request_len = 6,
        .request_terminator = '\n', .request_started_ms = now_ms() };
    cmd_adb_recovery(&fake, "");
    CHECK(fake.terminal, "private handoff consumes the connection even with forged caller metadata");
    close(client); owner_receive();
    close(listener); close(owner_channel); close(worker_channel); owner_channel = worker_channel = -1; lease = NULL;
    int status; while (waitpid(stranger, &status, 0) < 0 && errno == EINTR) {}
    CHECK(WIFEXITED(status) && WEXITSTATUS(status) == 0,
          "owner rechecks actual passed peer credentials despite forged root caller metadata");
}
static void combined_frame_test(void) {
    int fd = connect_owner(); char frame[512], response[160], bytes[7] = {0};
    const char *program = "printf prefix";
    int size = snprintf(frame, sizeof frame, "SHELL 1000 %zu\n%sPING\n", strlen(program), program);
    CHECK(fd >= 0 && send(fd, frame, (size_t)size, MSG_NOSIGNAL) == size,
          "combined main frame submits header body and trailing command together");
    read_deadline = now_ms() + 4000;
    CHECK(!read_line(fd, response, sizeof response) && !strcmp(response, "RESULT 0 0 0 6") &&
          !exact_read(fd, bytes, 6) && !strcmp(bytes, "prefix"),
          "combined main frame preserves every already-read shell body byte");
    char tail; CHECK(recv(fd, &tail, 1, 0) <= 0, "terminal main shell payload cannot redispatch trailing PING");
    close(fd);
    static const unsigned char nul[] = "STATUS\0hidden\nPING\n";
    static const unsigned char high[] = "STATUS\177\nPING\n";
    static const unsigned char cr[] = "STATUS\r\nPING\n";
    unsigned char huge[166]; memset(huge, ' ', sizeof huge); memcpy(huge, "STATUS", 6);
    memcpy(huge + 160, "\nPING\n", 6);
    const unsigned char *cases[] = {nul, high, cr, huge};
    size_t sizes[] = {sizeof nul - 1, sizeof high - 1, sizeof cr - 1, sizeof huge};
    for (size_t i = 0; i < sizeof sizes / sizeof *sizes; i++) {
        fd = connect_owner(); CHECK(fd >= 0, "malformed raw main framing connects");
        if (fd < 0) continue;
        (void)send(fd, cases[i], sizes[i], MSG_NOSIGNAL); (void)shutdown(fd, SHUT_WR);
        ssize_t received = recv(fd, response, sizeof response - 1, 0);
        int rejected = received <= 0;
        if (received > 0) {
            response[received] = 0;
            char trailing;
            rejected = !strncmp(response, "ERR", 3) && !strstr(response, "\nOK") && recv(fd, &trailing, 1, 0) <= 0;
        }
        CHECK(rejected, "malformed raw recovery header closes without executing following PING");
        close(fd);
    }
}
static void failed_uninstall_drain_clears_draining_test(void) {
    prepare();
    pid_t child = fork();
    if (!child) {
        if (adb_recovery_owner_init()) _exit(91);
        put("init.svc.adbd", "stopped"); put("tcp", ""); put("loopback-only", "yes");
        int drain_rc = adb_recovery_owner_drain(ADB_RECOVERY_DRAIN_UNINSTALL);
        unlink(fixture_path("loopback-only"));
        if (drain_rc != -1) _exit(92);
        int channel[2]; if (socketpair(AF_UNIX, SOCK_STREAM, 0, channel)) _exit(93);
        char arm_line[80]; snprintf(arm_line, sizeof arm_line, "ARM %s", fixture_nonce);
        owner_request(channel[0], arm_line, NULL, 0);
        char reply[16] = {0};
        ssize_t n = read(channel[1], reply, sizeof reply - 1);
        close(channel[1]);
        if (n != 3 || strcmp(reply, "OK\n")) {
            if (guardian > 0) (void)kill(guardian, SIGKILL);
            _exit(94);
        }
        /* The acknowledged close must survive subsequent owner ticks without reopening ADB. */
        owner_tick();
        int survived = effective_managed() && !recovery_pending && tcp_listener(0) == 0;
        /* A BEAT arriving while recovery_pending is set must be refused rather than acknowledged and reopened. */
        recovery_pending = 1;
        int bchan[2]; if (socketpair(AF_UNIX, SOCK_STREAM, 0, bchan)) _exit(96);
        char beat_line[80]; snprintf(beat_line, sizeof beat_line, "BEAT %s", fixture_nonce);
        owner_request(bchan[0], beat_line, NULL, 0);
        char breply[16] = {0};
        ssize_t bn = read(bchan[1], breply, sizeof breply - 1);
        close(bchan[1]);
        int beat_refused = bn == 4 && !strcmp(breply, "ERR\n");
        if (guardian > 0) (void)kill(guardian, SIGKILL);
        _exit(survived && beat_refused ? 0 : 95);
    }
    int status = 0; while (waitpid(child, &status, 0) < 0 && errno == EINTR) {}
    CHECK(WIFEXITED(status) && WEXITSTATUS(status) == 0,
          "failed uninstall drain clears owner_draining and an acknowledged ARM survives the next tick");
    prepare();
}
static void guardian_drain_exec_test(void) {
    pid_t child = fork();
    if (!child) {
        if (adb_recovery_owner_init()) _exit(91);
        pid_t previous = guardian; long long until = now_ms() + 3000;
        int result;
        do { result = adb_recovery_owner_drain(1); if (result) adb_recovery_owner_poll(10); } while (result && now_ms() < until);
        if (result || previous <= 1 || kill(previous, 0) == 0) _exit(92);
        for (int i = 0; i < 4; i++) adb_recovery_owner_poll(10);
        if (guardian > 0) _exit(93);
        int channel[2]; if (socketpair(AF_UNIX, SOCK_STREAM, 0, channel)) _exit(94);
        char arm_line[80]; snprintf(arm_line, sizeof arm_line, "ARM %s", fixture_nonce);
        owner_request(channel[0], arm_line, NULL, 0);
        char reply[8] = {0}; if (read(channel[1], reply, sizeof reply) != 4 || strcmp(reply, "ERR\n")) _exit(95);
        close(channel[1]);
        char previous_pid[40]; snprintf(previous_pid, sizeof previous_pid, "%ld", (long)previous);
        char *arguments[] = {"adb_recovery_test", "--drain-exec", previous_pid, NULL};
        execv("/proc/self/exe", arguments); _exit(96);
    }
    int status = 0; while (waitpid(child, &status, 0) < 0 && errno == EINTR) {}
    CHECK(WIFEXITED(status) && WEXITSTATUS(status) == 0,
          "guardian drain reaps guardian suppresses restart rejects ARM and permits same-PID exec");
    reap_all_children();
}
/* After guardian expiry finishes reopening ADB, a preserving replacement drain must not fail
 * merely because the lifecycle parent has not yet run owner_tick() to clear local managed. */
static void preserving_drain_after_guardian_recovery_test(void) {
    pid_t child = fork();
    if (!child) {
        if (adb_recovery_owner_init()) _exit(91);
        managed = 1;
        atomic_store(&lease->armed, 0);
        atomic_store(&lease->recovering, 0);
        atomic_store(&lease->recovered, 0);
        if (adb_recovery_owner_drain(ADB_RECOVERY_DRAIN_PRESERVING_REPLACEMENT) == 0) _exit(92);
        atomic_store(&lease->recovered, 1);
        pid_t previous = guardian;
        int drained = adb_recovery_owner_drain(ADB_RECOVERY_DRAIN_PRESERVING_REPLACEMENT);
        int gone = previous > 1 && kill(previous, 0) < 0 && errno == ESRCH;
        _exit(drained == 0 && gone && !managed ? 0 : 93);
    }
    int status = 0; while (waitpid(child, &status, 0) < 0 && errno == EINTR) {}
    CHECK(WIFEXITED(status) && WEXITSTATUS(status) == 0,
          "preserving drain succeeds after guardian recovery even before owner_tick clears managed");
    reap_all_children();
}
static int wait_tracked_child(pid_t *child, int milliseconds) {
    if (*child <= 1) return 0;
    long long deadline = now_ms() + milliseconds;
    for (;;) {
        pid_t done = waitpid(*child, NULL, WNOHANG);
        if (done == *child) { *child = -1; return 1; }
        if (done < 0 && errno == ECHILD) { *child = -1; return 0; }
        if (done < 0 && errno != EINTR) return 0;
        if (now_ms() >= deadline) return 0;
        usleep(10000);
    }
}
static void successor_guardian_test(void) {
    int client = -1, reaped;
    fixture_lease_ms = 60000; start(); arm();
    CHECK(!adb_recovery_legacy_main(fixture_main_socket),
          "merged incumbent cannot authorize the generic legacy process sweep");
    put("pause-restart", "yes"); unlink(fixture_path("restart.calls"));
    kill(owner, SIGKILL);
    reaped = wait_tracked_child(&owner, 2000);
    CHECK(reaped, "killed lifecycle owner exits before successor admission");
    if (!reaped) goto cleanup;
    reaped = wait_tracked_child(&socket_worker, 2000);
    CHECK(reaped, "socket worker exits after lifecycle owner death");
    if (!reaped) goto cleanup;
    long long until = now_ms() + 2000;
    while (!line_count("restart.calls") && now_ms() < until) usleep(5000);
    CHECK(line_count("restart.calls") == 1, "orphan guardian begins recovery before successor admission");
    owner = fork();
    if (!owner) { char *arguments[] = {"hapaneld-helper", NULL}; _exit(lifecycle_fixture_main(1, arguments)); }
    long long connect_until = now_ms() + 3000;
    while ((client = connect_owner()) < 0 && now_ms() < connect_until) usleep(10000);
    if (client >= 0) (void)write_all(client, "ARM aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa\n", 69);
    struct pollfd ready = {.fd = client, .events = POLLIN};
    CHECK(client >= 0 && poll(&ready, 1, 150) == 0 && network_is("stopped"),
          "successor cannot admit ARM while orphan guardian recovery is unproved");
    unlink(fixture_path("pause-restart"));
    reaped = wait_tracked_child(&fixture_guardian, 4000);
    CHECK(reaped, "orphan guardian exits after reopening before successor admission");
    if (!reaped) goto cleanup;
    char reply[160]; read_deadline = now_ms() + 4000;
    CHECK(client >= 0 && !read_line(client, reply, sizeof reply) && !strcmp(reply, "OK"),
          "successor admits queued ARM only after orphan guardian finishes recovery");
    if (client >= 0) { close(client); client = -1; }
    CHECK(!request("RECOVER aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa\n", reply, sizeof reply) && !strcmp(reply, "OK") && network_is("running"),
          "successor retains a working independent recovery route");
    int ready_main = 0;
    for (int i = 0; i < 100; i++) { if (!request("STATUS\n", reply, sizeof reply) && !strncmp(reply, "READY 1 ", 8)) { ready_main = 1; break; } usleep(10000); }
    CHECK(ready_main, "successor gains recovery custody after orphan guardian exits");
    char proc[128]; snprintf(proc, sizeof proc, "/proc/%ld/task/%ld/children", (long)owner, (long)owner);
    FILE *file = fopen(proc, "r"); long first = -1, second = -1;
    if (file) { if (fscanf(file, "%ld %ld", &first, &second) != 2) second = -1; fclose(file); }
    fixture_guardian = (pid_t)first; socket_worker = (pid_t)second;
 cleanup:
    if (client >= 0) close(client);
    unlink(fixture_path("pause-restart"));
    stop(); fixture_lease_ms = 600;
}
static void shell_tests(void) {
    int fd=connect_owner();const char*program="printf out; printf err >&2; exit 7";char header[100];
    snprintf(header,sizeof header,"SHELL 1000 %zu\n",strlen(program));write_all(fd,header,strlen(header));write_all(fd,program,strlen(program));
    read_deadline=now_ms()+4000;char reply[160];CHECK(!read_line(fd,reply,sizeof reply)&&!strcmp(reply,"RESULT 7 0 0 6"),"shell returns exact nonzero status and byte count");
    char bytes[7]={0};CHECK(!exact_read(fd,bytes,6)&&!strcmp(bytes,"outerr"),"shell merges stdout and stderr without text conversion");close(fd);
    // A busy machine needs longer than 100 ms to print the 32768 bytes that prove the bound.
    fd=connect_owner();program="while :; do printf 0123456789; done";snprintf(header,sizeof header,"SHELL 1000 %zu\n",strlen(program));
    write_all(fd,header,strlen(header));write_all(fd,program,strlen(program));read_deadline=now_ms()+4000;
    int endless=read_line(fd,reply,sizeof reply);
    if(endless || strcmp(reply,"RESULT -1 1 1 32768"))fprintf(stderr,"endless output result: %s\n",endless ? "unreadable" : reply);
    CHECK(!endless&&!strcmp(reply,"RESULT -1 1 1 32768"),"endless output remains bounded and times out");close(fd);
    fd=connect_owner();program="sleep 30 & wait";snprintf(header,sizeof header,"SHELL 100 %zu\n",strlen(program));write_all(fd,header,strlen(header));write_all(fd,program,strlen(program));read_deadline=now_ms()+4000;
    CHECK(!read_line(fd,reply,sizeof reply)&&!strcmp(reply,"RESULT -1 1 0 0"),"timeout terminates the whole shell process group");close(fd);
    fd=connect_owner();
    program="if [ \"$ANDROID_ROOT\" != /system ] || [ \"$ANDROID_DATA\" != /data ] || [ \"${CLASSPATH-unset}\" != unset ]; then exit 134; fi; printf package:/system/framework/framework-res.apk";
    snprintf(header,sizeof header,"SHELL 1000 %zu\n",strlen(program));write_all(fd,header,strlen(header));write_all(fd,program,strlen(program));read_deadline=now_ms()+4000;
    int read_result=read_line(fd,reply,sizeof reply);
    if(read_result || strcmp(reply,"RESULT 0 0 0 43"))fprintf(stderr,"platform environment result: %s\n",read_result ? "unreadable" : reply);
    CHECK(!read_result&&!strcmp(reply,"RESULT 0 0 0 43"),"platform command receives fixed Android roots without inherited classpath");
    char package[44]={0};CHECK(!exact_read(fd,package,43)&&!strcmp(package,"package:/system/framework/framework-res.apk"),"platform package response survives the production shell environment");close(fd);
}
/* Adversarial request framing against the real owner. Every reply must be one of the protocol's
 * fixed answers (or a close), malformed SHELL framing must never execute its program, and the owner
 * must still answer afterwards. A well-formed request with the same program is the positive control
 * that proves the sentinel check can go red. */
static int allowed_reply(const char *reply) {
    return !strcmp(reply,"ERR") || !strcmp(reply,"OK") || !strcmp(reply,"HELD") || !strcmp(reply,"BUSY") ||
        !strncmp(reply,"READY 1 ",8) || !strncmp(reply,"RESULT ",7);
}
static void send_framed_reply(const char *header, const char *payload, size_t payload_size, int *bad_reply, char *reply, size_t reply_size) {
    reply[0]=0;
    int fd=connect_owner(); if(fd<0){*bad_reply=1;return;}
    (void)send(fd,header,strlen(header),MSG_NOSIGNAL);
    if(payload_size)(void)send(fd,payload,payload_size,MSG_NOSIGNAL);
    shutdown(fd,SHUT_WR);
    read_deadline=now_ms()+3000;
    if(read_line(fd,reply,reply_size))reply[0]=0;
    else if(!allowed_reply(reply)){fprintf(stderr,"unexpected reply '%s' to '%.60s'\n",reply,header);*bad_reply=1;}
    close(fd);
}
static void send_framed(const char *header, const char *payload, size_t payload_size, int *bad_reply) {
    char reply[160]; send_framed_reply(header,payload,payload_size,bad_reply,reply,sizeof reply);
}
static void wait_executors_idle(void) {
    for(int i=0;i<300 && command_worker()>1;i++)usleep(10000);
}
static void malformed_request_tests(void) {
    char sentinel[600],program[700],header[200];int bad_reply=0;
    snprintf(sentinel,sizeof sentinel,"%s",fixture_path("malformed-executed"));
    snprintf(program,sizeof program,"touch '%s'",sentinel);
    size_t n=strlen(program);
    char *with_nul=malloc(n+2); if(!with_nul)abort(); memcpy(with_nul,program,n); with_nul[n]=0; with_nul[n+1]='x';
    /* expect: "ERR" for a refused header, "" for a close with no reply (framing or payload refused). */
    struct { const char *format; size_t declared; size_t sent; const char *payload; const char *expect; } cases[]={
        {"SHELL 0 %zu\n",n,n,program,"ERR"}, {"SHELL 180001 %zu\n",n,n,program,"ERR"},
        {"SHELL 1000 0\n",0,n,program,"ERR"}, {"SHELL 1000 65537\n",0,n,program,"ERR"},
        {"SHELL 1000 %zu x\n",n,n,program,"ERR"}, {"SHELL 1000\n",0,n,program,"ERR"},
        {"SHELL +1000 %zu\n",n,n,program,"ERR"}, {"SHELL 01000 %zu\n",n,n,program,"ERR"},
        {"SHELL 1000 0%zu\n",n,n,program,"ERR"}, {"SHELL 1000  %zu\n",n,n,program,"ERR"},
        {"shell 1000 %zu\n",n,n,program,"ERR"}, {"SHELLX 1000 %zu\n",n,n,program,"ERR"},
        {"SHELL 1000 %zu\n",n,n-1,program,""}, {"SHELL 1000 %zu\n",n+2,n+2,with_nul,""},
        {"SHELL 1000 %zu\r\n",n,n,program,""}, {"SHELL\t1000\t%zu\x01\n",n,n,program,""},
    };
    unlink(sentinel);
    for(size_t i=0;i<sizeof cases/sizeof cases[0];i++){
        snprintf(header,sizeof header,cases[i].format,cases[i].declared);
        char reply[160];
        send_framed_reply(header,cases[i].payload,cases[i].sent,&bad_reply,reply,sizeof reply);
        wait_executors_idle();
        if(strcmp(reply,cases[i].expect)){fprintf(stderr,"malformed case %zu replied '%s', want '%s'\n",i,reply,cases[i].expect);
            CHECK(0,"malformed SHELL framing is refused with the fixed reply");}
        if(access(sentinel,F_OK)==0){fprintf(stderr,"malformed case %zu executed: %.60s",i,header);unlink(sentinel);
            CHECK(0,"malformed SHELL framing never executes its program");}
    }
    /* Overlong and control-byte lines are closed without a reply. */
    char overlong[400];memset(overlong,'S',sizeof overlong-2);overlong[sizeof overlong-2]='\n';overlong[sizeof overlong-1]=0;
    send_framed(overlong,NULL,0,&bad_reply);
    /* Deterministic pseudo-random lines over the protocol's own alphabet. */
    static const char alphabet[]="SHELLARMBEATRECOVERSTATUSRENEW 0123456789abcdef\t-+x";
    unsigned seed=0x5eed1234u;
    for(int i=0;i<300;i++){
        char line[200];size_t length=(seed=seed*1103515245u+12345u)%170;
        for(size_t k=0;k<length;k++){seed=seed*1103515245u+12345u;line[k]=alphabet[(seed>>16)%(sizeof alphabet-1)];}
        line[length]='\n';line[length+1]=0;
        send_framed(line,NULL,0,&bad_reply);
    }
    wait_executors_idle();
    CHECK(!bad_reply,"adversarial framing receives only fixed protocol replies");
    CHECK(access(sentinel,F_OK)!=0,"adversarial framing never executes a program");
    char reply[160];
    CHECK(!request("STATUS\n",reply,sizeof reply)&&!strncmp(reply,"READY 1 ",8),"owner still answers after adversarial framing");
    CHECK(network_is("running"),"adversarial framing leaves the unarmed network route open");
    snprintf(header,sizeof header,"SHELL 1000 %zu\n",n);
    send_framed(header,program,n,&bad_reply);wait_executors_idle();
    CHECK(access(sentinel,F_OK)==0,"positive control: well-formed SHELL executes the same program");
    unlink(sentinel);free(with_nul);
}
static void clear_custody_receipts(void) {
    DIR *directory = opendir(getenv("HAPANELD_ADB_FIXTURE")); struct dirent *entry;
    while (directory && (entry = readdir(directory))) {
        if (!strncmp(entry->d_name, "custody-", 8)) unlink(fixture_path(entry->d_name));
    }
    if (directory) closedir(directory);
}
static void custody_tests(void) {
    CHECK(!mkdir(fixture_path("cgroup"), 0700), "custody fixture creates its root");
    put("cgroup/cgroup.procs", "1\n");
    CHECK(!chmod(fixture_path("cgroup/cgroup.procs"), 0600), "custody fixture root control is private");
    /* Each shape must reach the root of exactly the hierarchy it started outside: 1 cgroup v2,
     * 2 and 5 memcg, 4 and 7 and 8 cpuacct (/acct), 9 and 10 cgroup v2 under /system and /apps. */
    static const int moved[] = {1, 2, 5, 4, 7, 8, 9, 10};
    for (size_t shape = 0; shape < sizeof moved / sizeof *moved; shape++) {
        fixture_custody = moved[shape]; fixture_migrated = 0; fixture_magic = FIXTURE_MAGIC_REAL;
        pid_t service = fork();
        if (!service) { custody_receipt(); for (;;) pause(); }
        char service_receipt[80]; snprintf(service_receipt, sizeof service_receipt, "custody-%ld", (long)service);
        long long receipt_until = now_ms() + 3000;
        while (access(fixture_path(service_receipt), F_OK) != 0 && now_ms() < receipt_until) usleep(10000);
        start();
        char name[80]; snprintf(name, sizeof name, "custody-%ld", (long)owner);
        CHECK(!strcmp(get(name), "root"), "recovery owner leaves the service cgroup before readiness");
        snprintf(name, sizeof name, "custody-%ld", (long)fixture_guardian);
        long long guardian_receipt_until = now_ms() + 3000;
        while (!*get(name) && now_ms() < guardian_receipt_until) usleep(10000);
        CHECK(!strcmp(get(name), "root"), "guardian inherits independent recovery custody");
        arm();
        /* SIGKILL is delivered asynchronously: a loaded host may not have reaped the service the
         * instant ARM replies. Nothing else signals it, so a bounded wait still proves ARM killed it. */
        int status = 0; pid_t killed = 0;
        for (int waited = 0; waited < 200 && (killed = waitpid(service, &status, WNOHANG)) == 0; waited++) usleep(10000);
        CHECK(killed == service && WIFSIGNALED(status) && WTERMSIG(status) == SIGKILL,
              "ARM really terminates the modeled adbd service cgroup");
        CHECK(!kill(owner, 0) && !kill(fixture_guardian, 0), "owner and guardian survive adbd service termination");
        char reply[160];
        CHECK(!request("STATUS\n", reply, sizeof reply), "recovery remains ready after adbd service termination");
        if (!killed) { kill(service, SIGKILL); waitpid(service, NULL, 0); }
        stop(); clear_custody_receipts();
    }
    /* Already independent custody needs no filesystem mutation; magic 0 refuses any attempt. The
     * ThinkSmart View (6) and an Android 17 owner leading its own process group in the root
     * cgroup (14) are this case: libprocessgroup has no group of theirs to kill. */
    static const int stationary[] = {6, 14, 15};
    for (size_t shape = 0; shape < sizeof stationary / sizeof *stationary; shape++) {
        fixture_custody = stationary[shape]; fixture_migrated = 0; fixture_magic = 0; fixture_group_leader = shape == 1;
        start();
        char name[80], reply[160] = ""; snprintf(name, sizeof name, "custody-%ld", (long)owner);
        CHECK(!strcmp(get(name), "root") && !request("STATUS\n", reply, sizeof reply) && !strncmp(reply, "READY 1 ", 8),
              "an owner already outside every killable group takes custody where it is");
        stop(); clear_custody_receipts(); fixture_group_leader = 0;
    }
    fixture_custody = 1; fixture_migrated = FIXTURE_ALL; fixture_magic = 0;
    start();
    CHECK(!kill(owner, 0) && !kill(fixture_guardian, 0), "existing root custody is reused without migration");
    pid_t incumbent = owner;
    /* Fault 7: a cpuacct (/acct) move the kernel did not apply is refused like a cgroup v2 one. */
    for (int fault = 0; fault < 8; fault++) {
        fixture_migrated = 0; fixture_magic = fault == 0 ? 0 : fault == 7 ? FIXTURE_MAGIC_REAL : 0x63677270;
        fixture_custody = fault == 4 ? 3 : fault == 5 ? 11 : fault == 6 ? 13 : fault == 7 ? 7 : 1;
        if (fault == 1) put("cgroup/cgroup.procs", "42\n");
        if (fault == 2) put("custody-write-fails", "yes");
        if (fault == 3 || fault == 7) put("custody-no-effect", "yes");
        pid_t refused = fork(); if (!refused) _exit(adb_recovery_main());
        int status; waitpid(refused, &status, 0);
        CHECK(WIFEXITED(status) && WEXITSTATUS(status) == 1, "unproved recovery custody refuses startup");
        char reply[160];
        CHECK(owner == incumbent && !kill(incumbent, 0) && !request("STATUS\n", reply, sizeof reply),
              "custody refusal preserves the matching incumbent and its socket");
        /* Also isolate admission from incumbent checks: an unsafe fresh candidate
         * must fail before it can bind a socket, even if no old owner exists. */
        stop();
        refused = fork(); if (!refused) _exit(adb_recovery_main());
        pid_t exited = 0;
        for (int i = 0; i < 100 && !exited; i++) { exited = waitpid(refused, &status, WNOHANG); if (!exited) usleep(10000); }
        CHECK(exited == refused && WIFEXITED(status) && WEXITSTATUS(status) == 1,
              "unproved fresh recovery custody refuses startup");
        if (!exited) {
            char path[128]; snprintf(path, sizeof path, "/proc/%ld/task/%ld/children", (long)refused, (long)refused);
            FILE *children = fopen(path, "r"); long child;
            if (children) { while (fscanf(children, "%ld", &child) == 1) if (child > 1) kill((pid_t)child, SIGKILL); fclose(children); }
            kill(refused, SIGKILL); waitpid(refused, NULL, 0);
        }
        put("cgroup/cgroup.procs", "1\n"); unlink(fixture_path("custody-write-fails")); unlink(fixture_path("custody-no-effect"));
        fixture_migrated = FIXTURE_ALL; fixture_custody = 1; fixture_magic = 0; start(); incumbent = owner;
    }
    stop(); clear_custody_receipts(); fixture_custody = fixture_migrated = 0;
    unlink(fixture_path("cgroup/cgroup.procs")); rmdir(fixture_path("cgroup"));
}

/* Recovery custody retry: a lifecycle owner whose first init failed keeps serving and
 * acquires custody once the obstacle clears, without killing a healthy same-build owner. */
static pid_t launch_logged_lifecycle(void) {
    unlink(fixture_path("lifecycle.err"));
    pid_t child = fork();
    if (!child) {
        int log = open(fixture_path("lifecycle.err"), O_WRONLY | O_CREAT | O_TRUNC | O_CLOEXEC, 0600);
        if (log < 0 || dup2(log, STDERR_FILENO) < 0) _exit(99);
        if (fixture_group_leader && setpgid(0, 0)) _exit(98);
        char *arguments[] = {"hapaneld-helper", NULL};
        _exit(lifecycle_fixture_main(1, arguments));
    }
    return child;
}
static int log_count(const char *needle) {
    FILE *f = fopen(fixture_path("lifecycle.err"), "r"); char line[256]; int count = 0;
    if (f) { while (fgets(line, sizeof line, f)) if (strstr(line, needle)) count++; fclose(f); }
    return count;
}
static int main_answers(const char *command, const char *prefix, int milliseconds) {
    char reply[160]; long long until = now_ms() + milliseconds;
    do {
        if (!request(command, reply, sizeof reply) && !strncmp(reply, prefix, strlen(prefix))) return 1;
        usleep(20000);
    } while (now_ms() < until);
    return 0;
}
static void kill_lifecycle(pid_t *lifecycle) {
    if (*lifecycle > 1) {
        (void)kill(*lifecycle, SIGSTOP);
        kill_direct_children(*lifecycle);
        (void)kill(*lifecycle, SIGKILL);
        while (waitpid(*lifecycle, NULL, 0) < 0 && errno == EINTR) {}
        *lifecycle = -1;
    }
    reap_all_children();
}
static pid_t refusing_incumbent(void) {
    int fd = socket(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC, 0);
    struct sockaddr_un address = { .sun_family = AF_UNIX };
    memcpy(address.sun_path + 1, fixture_socket, strlen(fixture_socket));
    if (fd < 0 || bind(fd, (struct sockaddr *)&address, offsetof(struct sockaddr_un, sun_path) + 1 + strlen(fixture_socket)) ||
        listen(fd, 8)) abort();
    pid_t child = fork();
    if (!child) { for (;;) { int c = accept(fd, NULL, NULL); if (c >= 0) close(c); } }
    close(fd); return child;
}
static void retry_refused_incumbent_test(void) {
    prepare();
    /* Not a recovery image: replacement must refuse it, as for an unrecognised legacy owner. */
    pid_t incumbent = refusing_incumbent();
    pid_t lifecycle = launch_logged_lifecycle();
    CHECK(main_answers("PING\n", "OK", 3000), "refused recovery custody still serves the main socket");
    CHECK(main_answers("STATUS\n", "UNAVAILABLE incumbent_refused", 1000),
          "recovery STATUS names the refused incumbent while another process holds custody");
    long long window = now_ms(); int before = log_count("retry refused");
    while (now_ms() < window + 2000) usleep(20000);
    int attempts = log_count("retry refused") - before;
    CHECK(attempts >= 2, "refused recovery custody is retried");
    CHECK(attempts <= 6, "recovery custody retry backs off");
    CHECK(log_count("unavailable (incumbent_refused)") == 1 && log_count("retry refused (incumbent_refused)") == log_count("retry refused"),
          "the lifecycle log names the refusal on every attempt");
    char reply[160];
    CHECK(!request("ARM aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa\n", reply, sizeof reply) && !strcmp(reply, "ERR") &&
          network_is("running"), "ARM stays refused until custody is acquired");
    kill(incumbent, SIGKILL); waitpid(incumbent, NULL, 0);
    CHECK(main_answers("STATUS\n", "READY 1 ", 3000), "main helper acquires recovery custody once the incumbent exits");
    CHECK(log_count("acquired on retry") == 1, "custody retry reports acquisition once");
    CHECK(!request("ARM aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa\n", reply, sizeof reply) && !strcmp(reply, "OK") &&
          network_is("stopped"), "retried custody admits ARM through the main socket");
    kill_lifecycle(&lifecycle);
}
static void retry_same_build_owner_test(void) {
    prepare(); unlink(fixture_path("restart.calls"));
    if (setenv("HAPANELD_FIXTURE_SOCKET", fixture_socket, 1)) abort();
    pid_t incumbent = fork();
    if (!incumbent) {
        char *arguments[] = {"helper", "--standalone-owner", NULL};
        extern char **environ;
        execve(fixture_path("helper/helper"), arguments, environ); _exit(98);
    }
    char reply[160]; int ready = 0, direct;
    for (int i = 0; i < 300 && !ready; i++) {
        direct = connect_recovery(fixture_socket);
        if (direct >= 0) {
            read_deadline = now_ms() + 4000;
            ready = !write_all(direct, "STATUS\n", 7) && !read_line(direct, reply, sizeof reply) && !strncmp(reply, "READY 1 " HAPANELD_BUILD_ID " ", strlen("READY 1 " HAPANELD_BUILD_ID " "));
            close(direct);
        }
        if (!ready) usleep(10000);
    }
    CHECK(ready, "same-build standalone owner serves recovery");
    pid_t lifecycle = launch_logged_lifecycle();
    CHECK(main_answers("PING\n", "OK", 3000), "main socket serves beside a same-build recovery owner");
    long long until = now_ms() + 5000;
    while (log_count("retry refused") < 2 && now_ms() < until) usleep(20000);
    CHECK(log_count("retry refused") >= 2, "main helper retries beside a same-build owner");
    CHECK(main_answers("STATUS\n", "UNAVAILABLE incumbent_current", 1000), "STATUS names the same-build owner that holds custody");
    CHECK(waitpid(incumbent, NULL, WNOHANG) == 0 && !kill(incumbent, 0), "retry never terminates a healthy same-build owner");
    direct = connect_recovery(fixture_socket); struct ucred peer; socklen_t size = sizeof peer;
    CHECK(direct >= 0 && !getsockopt(direct, SOL_SOCKET, SO_PEERCRED, &peer, &size) && peer.pid == incumbent,
          "same-build owner keeps the recovery socket");
    if (direct >= 0) close(direct);
    CHECK(access(fixture_path("restart.calls"), F_OK) != 0, "same-build owner is not asked to recover");
    kill(incumbent, SIGKILL); waitpid(incumbent, NULL, 0);
    CHECK(main_answers("STATUS\n", "READY 1 ", 3000), "main helper converges on sole custody after the other owner exits");
    kill_lifecycle(&lifecycle);
    unsetenv("HAPANELD_FIXTURE_SOCKET");
}
static void retry_custody_lock_test(void) {
    prepare();
    /* A separate holder: flock follows the open description, which a forked lifecycle would share. */
    unlink(fixture_path("lock-held"));
    pid_t holder = fork();
    if (!holder) {
        int lock = open(fixture_path("helper/.lease-owner.lock"), O_RDWR | O_CREAT | O_CLOEXEC, 0600);
        if (lock < 0 || fchmod(lock, 0600) || flock(lock, LOCK_EX | LOCK_NB)) _exit(1);
        put("lock-held", "yes"); for (;;) pause();
    }
    for (int i = 0; i < 200 && access(fixture_path("lock-held"), F_OK); i++) usleep(10000);
    CHECK(!access(fixture_path("lock-held"), F_OK), "fixture holds the custody lock as a draining guardian would");
    pid_t lifecycle = launch_logged_lifecycle();
    long long until = now_ms() + 7500;
    while (now_ms() < until) usleep(50000);
    CHECK(waitpid(lifecycle, NULL, WNOHANG) == 0, "a held custody lock does not end the main helper");
    CHECK(main_answers("PING\n", "OK", 2000), "a held custody lock leaves the main socket serving");
    CHECK(main_answers("STATUS\n", "UNAVAILABLE custody_lock_held", 1000), "a held custody lock keeps recovery refused and says so");
    kill(holder, SIGKILL); waitpid(holder, NULL, 0);
    CHECK(main_answers("STATUS\n", "READY 1 ", 9000), "main helper takes custody once the lock is released");
    kill_lifecycle(&lifecycle);
}
/* A refusal that changes between retries reaches STATUS: the worker that answers it is
 * a fork of the lifecycle parent, so it must not keep the first attempt's code. */
static pid_t hold_custody_lock(void) {
    unlink(fixture_path("lock-held"));
    pid_t holder = fork();
    if (!holder) {
        int lock = open(fixture_path("helper/.lease-owner.lock"), O_RDWR | O_CREAT | O_CLOEXEC, 0600);
        if (lock < 0 || fchmod(lock, 0600) || flock(lock, LOCK_EX | LOCK_NB)) _exit(1);
        put("lock-held", "yes"); for (;;) pause();
    }
    for (int i = 0; i < 200 && access(fixture_path("lock-held"), F_OK); i++) usleep(10000);
    return holder;
}
static void retry_reason_follows_test(void) {
    prepare();
    pid_t incumbent = refusing_incumbent();
    pid_t lifecycle = launch_logged_lifecycle();
    CHECK(main_answers("STATUS\n", "UNAVAILABLE incumbent_refused", 3000), "first refusal is reported");
    /* A client the socket worker has already accepted (within the 30 s idle bound). */
    int held = connect_owner(); usleep(200000);
    pid_t holder = hold_custody_lock();
    kill(incumbent, SIGKILL); waitpid(incumbent, NULL, 0);
    /* Each refused lock wait blocks the lifecycle parent for 6 s before the code changes. */
    CHECK(main_answers("STATUS\n", "UNAVAILABLE custody_lock_held", 20000), "a changed refusal replaces the first one in STATUS");
    char reply[160] = "";
    read_deadline = now_ms() + 4000;
    CHECK(held >= 0 && !write_all(held, "PING\n", 5) && !read_line(held, reply, sizeof reply) && !strcmp(reply, "OK"),
          "a changed refusal keeps the socket worker's open clients");
    if (held >= 0) close(held);
    kill(holder, SIGKILL); waitpid(holder, NULL, 0);
    CHECK(main_answers("STATUS\n", "READY 1 ", 9000), "custody follows once both obstacles clear");
    kill_lifecycle(&lifecycle);
}
/* The service-domain refusal stays a refusal, and now says which check made it. */
static void refused_shape_reason_test(void) {
    prepare();
    fixture_custody = 11; fixture_migrated = 0; fixture_magic = FIXTURE_MAGIC_REAL;
    pid_t lifecycle = launch_logged_lifecycle();
    CHECK(main_answers("PING\n", "OK", 3000), "a refused cgroup shape still serves the main socket");
    CHECK(main_answers("STATUS\n", "UNAVAILABLE cgroup_unknown_domain", 1000), "STATUS names the unknown service domain");
    char reply[160];
    CHECK(!request("ARM aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa\n", reply, sizeof reply) && !strcmp(reply, "ERR"),
          "ARM stays refused without custody");
    kill_lifecycle(&lifecycle); clear_custody_receipts();
    fixture_custody = 0; fixture_magic = 0x63677270;
}
/* A retried setup launch (--adb-recovery) meets the exact build it would start, already holding
 * the main socket without custody: it reuses it (0, "serving") instead of exiting 1 at once. */
static void bootstrap_reuses_unready_test(void) {
    prepare();
    int status = -1; pid_t launch = fork(); if (!launch) _exit(adb_recovery_bootstrap());
    waitpid(launch, &status, 0);
    CHECK(WIFEXITED(status) && WEXITSTATUS(status) == 2, "a first setup launch with no main helper starts the lifecycle");
    fixture_custody = 11; fixture_migrated = 0; fixture_magic = FIXTURE_MAGIC_REAL;
    pid_t lifecycle = launch_logged_lifecycle();
    CHECK(main_answers("STATUS\n", "UNAVAILABLE cgroup_unknown_domain", 3000), "the first launch serves without custody");
    for (int attempt = 0; attempt < 2; attempt++) {
        launch = fork(); if (!launch) _exit(adb_recovery_bootstrap());
        status = -1; waitpid(launch, &status, 0);
        CHECK(WIFEXITED(status) && WEXITSTATUS(status) == 0, "a retried setup launch reuses the same build serving without custody");
    }
    CHECK(waitpid(lifecycle, NULL, WNOHANG) == 0 && main_answers("STATUS\n", "UNAVAILABLE cgroup_unknown_domain", 1000),
          "the reused helper keeps serving and still says why it is not ready");
    kill_lifecycle(&lifecycle); clear_custody_receipts();
    fixture_custody = 0; fixture_magic = 0x63677270;
}
/* Writes this fixture to [path], under another build identity when [other]: the same code, as a
 * different release of it (1.0.9 on an owner's panel when 1.0.10 arrives) identifies itself. */
static void image_copy(const char *path, int other) {
    FILE *in = fopen("/proc/self/exe", "rb"); static char image[16 << 20]; size_t size;
    if (!in || !(size = fread(image, 1, sizeof image, in)) || size == sizeof image) abort();
    fclose(in);
    const char *id = HAPANELD_BUILD_ID; size_t length = strlen(id), replaced = 0;
    for (char *at = image; other && (at = memmem(at, size - (size_t)(at - image), id, length)); at += length, replaced++) memset(at, 'b', length);
    FILE *out = fopen(path, "wb");
    if ((other && !replaced) || !out || fwrite(image, 1, size, out) != size || fclose(out) || chmod(path, 0700)) abort();
}
/* Publishes [other] or this build as the canonical launch image by rename-over, as an update does. */
static void publish_image(int other) {
    char stage[700]; snprintf(stage, sizeof stage, "%s", fixture_path("helper/.stage-image"));
    image_copy(stage, other);
    if (rename(stage, fixture_path("helper/helper"))) abort();
}
static int custody_lock_held(void) {
    int fd = open(fixture_path("helper/.lease-owner.lock"), O_RDWR | O_CLOEXEC);
    int held = fd >= 0 && flock(fd, LOCK_EX | LOCK_NB) && errno == EWOULDBLOCK;
    if (fd >= 0) close(fd);
    return held;
}
/* A retried setup launch meets a launch of another build (e.g. a 1.0.7 or 1.0.9 helper left
 * running). It never touches an installed helper outside the recovery launch image. On the
 * displaced launch image: a READY incumbent is replaced through RECOVER + network-ADB proof +
 * .replacement-retiring drain (and refused when network ADB cannot be proven open or the
 * retiring receipt is corrupt); an UNAVAILABLE or pre-1.0.9 ERR incumbent is retired only when
 * .lease-owner.lock proves it holds no custody. */
static void bootstrap_retires_stale_launch_test(void) {
    prepare();
    char installed[700];
    snprintf(installed, sizeof installed, "%s", fixture_path("installed-helper"));
    image_copy(installed, 1);
    if (setenv("HAPANELD_FIXTURE_SOCKET", fixture_socket, 1) || setenv("HAPANELD_FIXTURE_MAIN_SOCKET", fixture_main_socket, 1)) abort();
    const struct { int launch_image; const char *mode; int retired; int start_new; const char *message; } cases[] = {
        {0, "refused", 0, 0, "a setup launch never ends another build's helper outside its launch image"},
        {0, "ready", 0, 0, "a setup launch never replaces another build holding custody outside its launch image"},
        {1, "acquiring", 0, 0, "a setup launch never ends another build whose supervisor has taken custody while its worker says UNAVAILABLE"},
        {1, "legacy-err-acquiring", 0, 0, "a setup launch never ends a pre-1.0.9 build whose supervisor holds custody while its worker says ERR"},
        {1, "refused", 1, 0, "a setup launch retires a stale launch of another build without custody"},
        {1, "legacy-err", 1, 1, "a setup launch retires a pre-1.0.9 build answering ERR without custody and serves the new build"},
        {1, "ready", 1, 1, "a setup launch replaces an older recovery build holding custody and serves the new build without reboot"},
        {1, "ready-armed", 1, 1, "a setup launch reopens network ADB before replacing an armed older recovery build and serves the new build"},
        {1, "ready-unproven", 0, 0, "a setup launch refuses to replace an older recovery build when network ADB cannot be proven open"},
        {1, "ready-custody-denied", 0, 0, "a setup launch whose own cgroup custody is denied never retires a READY older recovery build"},
        {1, "ready-corrupt-receipt", 0, 0, "a setup launch refuses to replace an older recovery build over a corrupt retiring receipt"},
        {1, "ready-foreign-receipt", 0, 0, "a setup launch refuses to replace an older recovery build over a foreign retiring receipt"},
        {1, "ready-foreign-hardlink-receipt", 0, 0, "a setup launch refuses to replace an older recovery build over a foreign hardlinked retiring receipt"},
        {1, "ready-superseded", 0, 0, "a superseded setup launch never touches an armed older recovery build"},
        {1, "ready-superseded-mid", 0, 0, "a setup launch superseded before RECOVER never mutates an armed older recovery build"},
        {1, "refused-corrupt-receipt", 0, 0, "a setup launch refuses to retire a stale launch over a corrupt retiring receipt"},
    };
    if (mkdir(fixture_path("cgroup"), 0700) && errno != EEXIST) abort();
    put("cgroup/cgroup.procs", "1\n");
    if (chmod(fixture_path("cgroup/cgroup.procs"), 0600)) abort();
    for (size_t i = 0; i < sizeof cases / sizeof *cases; i++) {
        prepare();
        if (cases[i].launch_image) publish_image(1);
        const char *child_mode = !strcmp(cases[i].mode, "ready-armed") ||
                                 !strcmp(cases[i].mode, "ready-unproven") ||
                                 !strcmp(cases[i].mode, "ready-custody-denied") ||
                                 !strcmp(cases[i].mode, "ready-corrupt-receipt") ||
                                 !strcmp(cases[i].mode, "ready-foreign-receipt") ||
                                 !strcmp(cases[i].mode, "ready-foreign-hardlink-receipt") ||
                                 !strcmp(cases[i].mode, "ready-superseded") ||
                                 !strcmp(cases[i].mode, "ready-superseded-mid") ? "ready" :
                                 !strcmp(cases[i].mode, "refused-corrupt-receipt") ? "refused" : cases[i].mode;
        pid_t incumbent = fork();
        if (!incumbent) {
            char *arguments[] = {"helper", "--stale-launch", (char *)child_mode, NULL};
            extern char **environ; execve(cases[i].launch_image ? fixture_path("helper/helper") : installed, arguments, environ); _exit(98);
        }
        CHECK(main_answers("BUILDID\n", "BUILDID bbbb", 3000), "another build's launch serves the main socket");
        /* The update that brings the retry displaces the image the stale launch runs. */
        if (cases[i].launch_image) publish_image(0);
        int acquiring = !strcmp(cases[i].mode, "acquiring") || !strcmp(cases[i].mode, "legacy-err-acquiring");
        if (!strcmp(cases[i].mode, "acquiring"))
            CHECK(main_answers("STATUS\n", "UNAVAILABLE", 1000) && custody_lock_held(),
                  "the stale supervisor holds custody while its worker answers UNAVAILABLE");
        if (!strcmp(cases[i].mode, "legacy-err-acquiring"))
            CHECK(main_answers("STATUS\n", "ERR", 1000) && custody_lock_held(),
                  "the pre-1.0.9 supervisor holds custody while its worker answers ERR");
        int preserve_armed = (!cases[i].launch_image && !strcmp(cases[i].mode, "ready")) ||
                             !strcmp(cases[i].mode, "ready-custody-denied") ||
                             !strcmp(cases[i].mode, "ready-corrupt-receipt") ||
                             !strcmp(cases[i].mode, "ready-foreign-receipt") ||
                             !strcmp(cases[i].mode, "ready-foreign-hardlink-receipt") ||
                             !strcmp(cases[i].mode, "ready-superseded") ||
                             !strcmp(cases[i].mode, "ready-superseded-mid");
        if (!strcmp(cases[i].mode, "ready-armed") || preserve_armed) {
            CHECK(main_answers("STATUS\n", "READY 1 bbbb", 5000),
                  "older recovery incumbent acquires recovery custody before ARM");
            char arm_cmd[100], arm_reply[160];
            snprintf(arm_cmd, sizeof arm_cmd, "ARM %s\n", fixture_nonce);
            CHECK(!request(arm_cmd, arm_reply, sizeof arm_reply) && !strcmp(arm_reply, "OK") && network_is("stopped"),
                  "older recovery incumbent is armed with network ADB closed before update");
        }
        if (!strcmp(cases[i].mode, "ready-unproven")) {
            put("loopback-only", "yes");
            put("init.svc.adbd", "stopped");
            put("tcp", "");
        }
        if (!strcmp(cases[i].mode, "ready-corrupt-receipt") || !strcmp(cases[i].mode, "refused-corrupt-receipt")) {
            int rfd = open(fixture_path("helper/.replacement-retiring"), O_WRONLY | O_CREAT | O_TRUNC | O_NOFOLLOW, 0600);
            if (rfd < 0 || write(rfd, "CORRUPT\n", 8) != 8 || close(rfd)) abort();
        }
        if (!strcmp(cases[i].mode, "ready-foreign-receipt")) {
            int rfd = open(fixture_path("helper/.replacement-retiring"), O_WRONLY | O_CREAT | O_TRUNC | O_NOFOLLOW, 0600);
            if (rfd < 0 || write(rfd, "RETIRING 1 999999 999999\n", 25) != 25 || close(rfd)) abort();
        }
        if (!strcmp(cases[i].mode, "ready-foreign-hardlink-receipt")) {
            char exe_path[64], body[128];
            struct stat inc_exe;
            snprintf(exe_path, sizeof exe_path, "/proc/%ld/exe", (long)incumbent);
            if (stat(exe_path, &inc_exe)) abort();
            int len = snprintf(body, sizeof body, "RETIRING 1 %ju %ju\n", (uintmax_t)inc_exe.st_dev, (uintmax_t)inc_exe.st_ino);
            int rfd = open(fixture_path("helper/.replacement-retiring"), O_WRONLY | O_CREAT | O_TRUNC | O_NOFOLLOW, 0600);
            if (rfd < 0 || write(rfd, body, (size_t)len) != len || close(rfd)) abort();
            if (link(fixture_path("helper/.replacement-retiring"), fixture_path("helper/foreign-hardlink"))) abort();
        }
        if (!strcmp(cases[i].mode, "ready-superseded")) put("superseded", "yes");
        if (!strcmp(cases[i].mode, "ready-superseded-mid")) put("superseded-mid", "yes");
        /* Run the successor from an unmigrated Android 8.1 cgroup shape (or denied domain). */
        int denied_custody = !strcmp(cases[i].mode, "ready-custody-denied");
        fixture_custody = denied_custody ? 11 : 6;
        fixture_migrated = 0;
        fixture_magic = FIXTURE_MAGIC_REAL;
        long long began = now_ms();
        if (cases[i].retired && cases[i].start_new) {
            /* Single-process --adb-recovery entry: bootstrap retires incumbent, then enters lifecycle. */
            pid_t replacement = fork();
            if (!replacement) {
                int null = open("/dev/null", O_WRONLY);
                if (null < 0 || dup2(null, STDERR_FILENO) < 0) _exit(99);
                if (null != STDERR_FILENO) close(null);
                int rc = adb_recovery_bootstrap();
                if (rc != 2) _exit(rc);
                char *arguments[] = {"hapaneld-helper", NULL};
                _exit(lifecycle_fixture_main(1, arguments));
            }
            CHECK(main_answers("BUILDID\n", "BUILDID aaaa", 5000) &&
                  main_answers("STATUS\n", "READY 1 aaaa", 5000) &&
                  now_ms() - began < 7500,
                  "the new recovery helper serves BUILDID and READY after bootstrap takeover");
            int alive = waitpid(incumbent, NULL, WNOHANG) == 0;
            if (!alive) incumbent = -1;
            CHECK(!alive && access(fixture_path("helper/.replacement-retiring"), F_OK) != 0, cases[i].message);
            if (!strcmp(cases[i].mode, "ready-armed"))
                CHECK(network_is("running"), "replacing an armed older recovery build leaves network ADB open");
            if (incumbent > 1) {
                (void)kill(incumbent, SIGSTOP);
                kill_direct_children(incumbent);
                (void)kill(incumbent, SIGKILL);
                while (waitpid(incumbent, NULL, 0) < 0 && errno == EINTR) {}
                incumbent = -1;
            }
            kill_lifecycle(&replacement);
        } else {
            pid_t launch = fork(); if (!launch) _exit(adb_recovery_bootstrap());
            int status = -1; waitpid(launch, &status, 0);
            int code = WIFEXITED(status) ? WEXITSTATUS(status) : -1;
            long long elapsed = now_ms() - began;
            /* A refused replacement must not have signalled the incumbent (its SIGTERM handler sleeps 300 ms). */
            if (!cases[i].retired && preserve_armed) usleep(400000);
            int alive = waitpid(incumbent, NULL, WNOHANG) == 0;
            /* Refusals must stay strictly inside PA's 8 s settle window. */
            CHECK(elapsed < 7500, "bootstrap decision stays within PA settle deadline");
            /* An installed helper outside the launch image is refused at once, without waiting on custody. */
            if (!cases[i].launch_image && !strcmp(cases[i].mode, "ready"))
                CHECK(elapsed < 3000, "a setup launch refuses a READY installed helper at once, without waiting on its custody lock");
            if (cases[i].retired) {
                int free_socket = connect_owner(); if (free_socket >= 0) close(free_socket);
                CHECK(code == 2 && !alive && free_socket < 0 && !custody_lock_held() &&
                      access(fixture_path("helper/.replacement-retiring"), F_OK) != 0, cases[i].message);
            } else {
                CHECK(code == 1 && alive && main_answers("BUILDID\n", "BUILDID bbbb", 1000) &&
                      (!acquiring || custody_lock_held()) &&
                      (strcmp(cases[i].mode, "ready-unproven") || custody_lock_held()), cases[i].message);
                if (preserve_armed)
                    CHECK(network_is("stopped") &&
                          main_answers("STATUS\n", "READY 1 bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb 1 0 0", 1000),
                          "refused bootstrap replacement preserves the incumbent's armed lease and closed network ADB");
            }
        }
        unlink(fixture_path("superseded"));
        unlink(fixture_path("superseded-mid"));
        unlink(fixture_path("loopback-only"));
        unlink(fixture_path("helper/.replacement-retiring"));
        unlink(fixture_path("helper/foreign-hardlink"));
        kill_lifecycle(&incumbent); clear_custody_receipts();
        for (int wait = 0; wait < 200 && custody_lock_held(); wait++) usleep(10000);
    }
    unlink(fixture_path("cgroup/cgroup.procs")); rmdir(fixture_path("cgroup"));
    unlink(installed); prepare();
    fixture_custody = 0; fixture_magic = 0x63677270;
}
#include "guard_maintenance_internal.h"
/* Stand-in for a canonical /data/local/hapaneld-helper exercising adb_recovery_bootstrap()'s
 * Guard-protocol in-place upgrade choreography. Serves each connection on its own thread like the
 * real daemon so bootstrap's concurrent upgrade connection does not stall on the first probe. */
typedef struct {
    pthread_mutex_t lock;
    const char *mode;
    int preserving;
    uint64_t self_bytes;
    char self_sha[65];
    int upgraded;
    char new_build[65];
    char ticket_nonce[65];
} canonical_standin_state;

typedef struct {
    canonical_standin_state *state;
    int fd;
} canonical_standin_conn;

static int standin_read_line(int fd, char *out, size_t capacity, int timeout_ms) {
    long long deadline = now_ms() + timeout_ms;
    size_t used = 0;
    while (used + 1 < capacity) {
        long long remaining = deadline - now_ms();
        if (remaining <= 0) return -1;
        struct pollfd ready = { .fd = fd, .events = POLLIN };
        int polled = poll(&ready, 1, remaining > INT_MAX ? INT_MAX : (int)remaining);
        if (polled < 0 && errno == EINTR) continue;
        if (polled <= 0) return -1;
        char ch;
        ssize_t n = recv(fd, &ch, 1, MSG_DONTWAIT);
        if (n < 0 && (errno == EINTR || errno == EAGAIN || errno == EWOULDBLOCK)) continue;
        if (n <= 0) return -1;
        if (ch == '\n') { out[used] = 0; return 0; }
        if (ch < 32 || ch > 126) return -1;
        out[used++] = ch;
    }
    return -1;
}

static void *canonical_standin_serve(void *arg) {
    canonical_standin_conn *conn = arg;
    canonical_standin_state *st = conn->state;
    int fd = conn->fd;
    free(conn);
    const char *permit = "cccccccccccccccccccccccccccccccccccccccccccccccccccccccccccccccc";
    char line[320];
    for (;;) {
        if (standin_read_line(fd, line, sizeof line, 2000)) break;
        int done = 0;
        pthread_mutex_lock(&st->lock);
        if (!strcmp(line, "VERSION")) {
            const char *v = (st->upgraded || st->preserving)
                ? "HELPER version=1.26.0 proto=1.26\n"
                : "HELPER version=1.3.0 proto=1.3\n";
            (void)write_all(fd, v, strlen(v));
        } else if (!strcmp(line, "BUILDID")) {
            char out[96];
            int n = snprintf(out, sizeof out, "BUILDID %s\n", st->upgraded ? st->new_build : helper_build_id());
            if (n > 0) (void)write_all(fd, out, (size_t)n);
        } else if (!strcmp(line, "STATUS")) {
            if (st->upgraded) {
                int dir = open(ADB_RECOVERY_DIRECTORY, O_RDONLY | O_DIRECTORY | O_CLOEXEC);
                int unlocked = dir >= 0 && flock(dir, LOCK_EX | LOCK_NB) == 0;
                if (dir >= 0) close(dir);
                if (unlocked) put("recovery-dir-unlocked", "yes");
                char out[128];
                int n = snprintf(out, sizeof out, "READY 1 %s 0 0 0\n", st->new_build);
                if (n > 0) (void)write_all(fd, out, (size_t)n);
            } else if (st->preserving) {
                char out[128];
                int n = snprintf(out, sizeof out, "READY 1 %s 1 0 0\n", helper_build_id());
                if (n > 0) (void)write_all(fd, out, (size_t)n);
            } else {
                (void)write_all(fd, "ERR\n", 4);
            }
        } else if (!strcmp(line, "GUARDSELF")) {
            if (!strcmp(st->mode, "pre-guard")) {
                (void)write_all(fd, "ERR\n", 4);
            } else {
                char out[256];
                int n = snprintf(out, sizeof out, "OK GUARDSELF 1 %" PRIu64 " %s %s\n",
                                 st->self_bytes, st->self_sha, helper_build_id());
                if (n > 0) (void)write_all(fd, out, (size_t)n);
            }
        } else if (!strcmp(line, "GUARDSTATUS")) {
            const char *status = !strcmp(st->mode, "guard-armed")
                ? "OK GUARDSTATUS 1 PREPARED NONE NONE NONE NONE 0 0 0 NONE NONE 0 0\n"
                : "OK GUARDSTATUS 0 EMPTY NONE NONE NONE NONE 0 0 0 NONE NONE 0 0\n";
            (void)write_all(fd, status, strlen(status));
        } else if (!strcmp(line, "GUARDRETIRE APP_CAPS")) {
            const char *caps = st->preserving
                ? "OK GUARDRETIRE 3 APP_PRESERVE\n"
                : "ERR ARGS retire\n";
            (void)write_all(fd, caps, strlen(caps));
        } else if (!strncmp(line, "GUARDRETIRE APP_TICKET ", 23)) {
            char n[65], b[65], extra;
            if (st->preserving && sscanf(line + 23, "%64s %64s %c", n, b, &extra) == 2 &&
                !strcmp(b, helper_build_id())) {
                snprintf(st->ticket_nonce, sizeof st->ticket_nonce, "%s", n);
                char out[192];
                int len = snprintf(out, sizeof out, "OK GUARDRETIRE 3 TICKET %s %s\n", n, permit);
                if (len > 0) (void)write_all(fd, out, (size_t)len);
            } else {
                (void)write_all(fd, "ERR ARGS retire\n", 16);
            }
        } else if (!strncmp(line, "GUARDRETIRE APP_RECONCILE ", 26)) {
            char n[65], p[65], b[65], extra;
            if (st->preserving && sscanf(line + 26, "%64s %64s %64s %c", n, p, b, &extra) == 3 &&
                !strcmp(n, st->ticket_nonce) && !strcmp(p, permit) && !strcmp(b, helper_build_id())) {
                put("reconciled-ticket", "yes");
                char out[192];
                int len = snprintf(out, sizeof out, "OK GUARDRETIRE 3 FENCED %s %s\n", n, permit);
                if (len > 0) (void)write_all(fd, out, (size_t)len);
            } else {
                (void)write_all(fd, "ERR ARGS retire\n", 16);
            }
        } else if (!strncmp(line, "GUARDRETIRE APP_PRESERVE ", 25)) {
            char n[65], s[65], b[65], p[65], extra;
            put("retire-sent", "preserve");
            if (!strcmp(st->mode, "preserving-busy")) {
                (void)write_all(fd, "ERR BUSY replacement\n", 21);
            } else {
                int stage_ok = 0;
                if (st->preserving && sscanf(line + 25, "%64s %64s %64s %64s %c", n, s, b, p, &extra) == 4 &&
                    !strcmp(n, st->ticket_nonce) && !strcmp(p, permit)) {
                    int pd = open_app_helper_parent();
                    uint64_t sb = 0, sd = 0, si = 0; char ss[65];
                    stage_ok = pd >= 0 && app_helper_identity_at(pd, GUARD_APP_HELPER_STAGE, &sb, ss, &sd, &si) == 0 &&
                        !strcmp(ss, s);
                    if (pd >= 0) close(pd);
                }
                if (stage_ok) {
                    snprintf(st->new_build, sizeof st->new_build, "%s", b);
                    st->upgraded = 1;
                    (void)write_all(fd, "OK GUARDRETIRE 1 REQUESTED\n", 27);
                    done = 1;
                } else {
                    (void)write_all(fd, "ERR HOLD replacement\n", 21);
                }
            }
        } else if (!strncmp(line, "GUARDRETIRE APP ", 16)) {
            char n[65], s[65], b[65], extra;
            put("retire-sent", "app");
            int stage_ok = 0;
            if (!st->preserving && sscanf(line + 16, "%64s %64s %64s %c", n, s, b, &extra) == 3) {
                int pd = open_app_helper_parent();
                uint64_t sb = 0, sd = 0, si = 0; char ss[65];
                stage_ok = pd >= 0 && app_helper_identity_at(pd, GUARD_APP_HELPER_STAGE, &sb, ss, &sd, &si) == 0 &&
                    !strcmp(ss, s);
                if (pd >= 0) close(pd);
            }
            if (stage_ok) {
                snprintf(st->new_build, sizeof st->new_build, "%s", b);
                st->upgraded = 1;
                (void)write_all(fd, "OK GUARDRETIRE 1 REQUESTED\n", 27);
                done = 1;
            } else {
                (void)write_all(fd, "ERR HOLD replacement\n", 21);
            }
        } else {
            (void)write_all(fd, "ERR\n", 4);
            done = 1;
        }
        pthread_mutex_unlock(&st->lock);
        if (done) break;
    }
    close(fd);
    return NULL;
}

static int canonical_helper_standin(const char *main_name, const char *mode) {
    int listener = socket(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC, 0);
    struct sockaddr_un address = { .sun_family = AF_UNIX };
    size_t length = strlen(main_name);
    if (listener < 0 || length + 1 > sizeof address.sun_path) return 94;
    memcpy(address.sun_path + 1, main_name, length);
    if (bind(listener, (struct sockaddr *)&address, offsetof(struct sockaddr_un, sun_path) + 1 + length) ||
        listen(listener, 8)) return 95;
    static canonical_standin_state state;
    memset(&state, 0, sizeof state);
    if (pthread_mutex_init(&state.lock, NULL) != 0) return 92;
    state.mode = mode;
    state.preserving = !strcmp(mode, "preserving-closed") || !strcmp(mode, "preserving-busy");
    uint64_t self_dev = 0, self_ino = 0;
    int parent = open_app_helper_parent();
    if (parent < 0 || app_helper_identity_at(parent, GUARD_APP_HELPER_LIVE,
            &state.self_bytes, state.self_sha, &self_dev, &self_ino) != 0) return 93;
    close(parent);
    for (;;) {
        int fd = accept4(listener, NULL, NULL, SOCK_CLOEXEC);
        if (fd < 0) { if (errno == EINTR) continue; return 96; }
        canonical_standin_conn *conn = malloc(sizeof *conn);
        if (!conn) { close(fd); continue; }
        conn->state = &state;
        conn->fd = fd;
        pthread_t thread;
        if (pthread_create(&thread, NULL, canonical_standin_serve, conn) != 0) {
            free(conn);
            close(fd);
            continue;
        }
        pthread_detach(thread);
    }
}

static void clean_canonical_helper_fixture(void) {
    unlink(GUARD_APP_HELPER_PARENT "/" GUARD_APP_HELPER_LIVE);
    unlink(GUARD_APP_HELPER_PARENT "/" GUARD_APP_HELPER_STAGE);
    unlink(GUARD_APP_HELPER_PARENT "/" GUARD_APP_HELPER_PREVIOUS);
    unlink(GUARD_APP_HELPER_PARENT "/" GUARD_APP_HELPER_PREVIOUS_TMP);
    unlink(GUARD_APP_HELPER_PARENT "/.hapaneld-helper.legacy-takeover");
    unlink(GUARD_APP_HELPER_PARENT "/.hapaneld-helper.legacy-takeover.tmp");
    unlink(GUARD_APP_HELPER_PARENT "/.hapaneld-helper.custody-migration");
    unlink(GUARD_APP_HELPER_PARENT "/.hapaneld-helper.custody-migration.tmp");
    unlink(GUARD_APP_HELPER_PARENT "/.hapaneld-helper-manual-upgrade");
    unlink(GUARD_DIR "/" GUARD_REPLACEMENT);
    unlink(GUARD_DIR "/" GUARD_REPLACEMENT_TMP);
    unlink(GUARD_DIR "/" GUARD_OWNER_LOCK);
    rmdir(GUARD_DIR);
    unlink(HELPER_TRANSACTION_LOCK_PARENT "/" HELPER_TRANSACTION_LOCK_NAME "/" HELPER_TRANSACTION_LOCK_PID);
    rmdir(HELPER_TRANSACTION_LOCK_PARENT "/" HELPER_TRANSACTION_LOCK_NAME);
}

static void bootstrap_upgrades_canonical_helper_test(void) {
    prepare();
    if (setenv("HAPANELD_FIXTURE_SOCKET", fixture_socket, 1) ||
        setenv("HAPANELD_FIXTURE_MAIN_SOCKET", fixture_main_socket, 1)) abort();
    const struct {
        const char *mode;
        int adb_open;
        int loopback_only;
        const char *foreign_journal;
        int expect_rc;
        int expect_staged;
        int expect_retire;
        int expect_reconcile;
        const char *message;
    } cases[] = {
        {"released-open", 1, 0, NULL, 0, 1, 1, 0,
            "bootstrap upgrades a canonical pre-1.1 helper through GUARDRETIRE APP when network ADB is open"},
        {"released-closed", 0, 0, NULL, 1, 0, 0, 0,
            "bootstrap refuses GUARDRETIRE APP when adbd is stopped"},
        {"released-loopback", 1, 1, NULL, 1, 0, 0, 0,
            "bootstrap refuses GUARDRETIRE APP when TCP 5555 is loopback-only"},
        {"released-closed-mid-stage", 1, 0, NULL, 1, 1, 0, 0,
            "bootstrap rechecks network ADB after staging and refuses GUARDRETIRE APP if closed"},
        {"preserving-closed", 0, 0, NULL, 0, 1, 1, 0,
            "bootstrap upgrades a canonical 1.1+ helper through ticketed APP_PRESERVE even when network ADB is closed"},
        {"preserving-busy", 0, 0, NULL, 1, 1, 1, 1,
            "bootstrap fences its APP_TICKET with APP_RECONCILE when APP_PRESERVE is refused"},
        {"guard-armed", 1, 0, NULL, 1, 0, 0, 0,
            "bootstrap refuses to upgrade while Guard DB maintenance is not EMPTY"},
        {"pre-guard", 1, 0, NULL, 1, 0, 0, 0,
            "bootstrap refuses a pre-Guard helper that does not answer GUARDSELF"},
        {"released-open", 1, 0, GUARD_DIR "/" GUARD_REPLACEMENT, 1, 0, 0, 0,
            "bootstrap refuses to stage while replacement.v1 exists"},
        {"released-open", 1, 0, GUARD_APP_HELPER_PARENT "/" GUARD_APP_HELPER_PREVIOUS, 1, 0, 0, 0,
            "bootstrap refuses to stage while .previous exists"},
        {"released-open", 1, 0, GUARD_APP_HELPER_PARENT "/.hapaneld-helper.legacy-takeover", 1, 0, 0, 0,
            "bootstrap refuses to stage while .legacy-takeover exists"},
        {"released-open", 1, 0, GUARD_APP_HELPER_PARENT "/.hapaneld-helper-manual-upgrade", 1, 0, 0, 0,
            "bootstrap refuses to stage while a manual-upgrade journal exists"},
    };
    for (size_t i = 0; i < sizeof cases / sizeof *cases; i++) {
        clean_canonical_helper_fixture();
        if (mkdir(GUARD_DIR, 0700) != 0 && errno != EEXIST) abort();
        image_copy(GUARD_APP_HELPER_PARENT "/" GUARD_APP_HELPER_LIVE, 1);
        publish_image(0);
        put("init.svc.adbd", cases[i].adb_open ? "running" : "stopped");
        put("tcp", cases[i].loopback_only
            ? "0: 0100007F:15B3 00000000:0000 0A\n"
            : cases[i].adb_open ? "0: 00000000:15B3 00000000:0000 0A\n" : "");
        put("tcp6", "");
        unlink(fixture_path("retire-sent"));
        unlink(fixture_path("reconciled-ticket"));
        unlink(fixture_path("recovery-dir-unlocked"));
        unlink(fixture_path("close-adb-when-staged"));
        static const char orphan_stage[] =
            GUARD_APP_HELPER_PARENT "/.hapaneld-helper.app-stage-"
            "ffffffffffffffffffffffffffffffffffffffffffffffffffffffffffffffff";
        unlink(orphan_stage);
        if (!strcmp(cases[i].mode, "released-open")) {
            int ofd = open(orphan_stage, O_WRONLY | O_CREAT | O_TRUNC | O_NOFOLLOW, 0700);
            if (ofd < 0 || close(ofd) != 0) abort();
        }
        if (!strcmp(cases[i].mode, "released-closed-mid-stage"))
            put("close-adb-when-staged", GUARD_APP_HELPER_PARENT "/" GUARD_APP_HELPER_STAGE);
        if (cases[i].foreign_journal) {
            int jfd = open(cases[i].foreign_journal, O_WRONLY | O_CREAT | O_TRUNC | O_NOFOLLOW, 0600);
            if (jfd < 0 || close(jfd) != 0) abort();
        }
        pid_t incumbent = fork();
        if (incumbent < 0) abort();
        if (!incumbent) {
            execl(GUARD_APP_HELPER_PARENT "/" GUARD_APP_HELPER_LIVE,
                  "hapaneld-helper", "--canonical-helper", cases[i].mode, NULL);
            _exit(99);
        }
        CHECK(main_answers("BUILDID\n", "BUILDID bbbb", 3000), "canonical helper fixture answers BUILDID");
        pid_t launch = fork();
        if (!launch) _exit(adb_recovery_bootstrap());
        int status = -1;
        waitpid(launch, &status, 0);
        int code = WIFEXITED(status) ? WEXITSTATUS(status) : -1;
        int staged = access(GUARD_APP_HELPER_PARENT "/" GUARD_APP_HELPER_STAGE, F_OK) == 0;
        int retired = access(fixture_path("retire-sent"), F_OK) == 0;
        int reconciled = access(fixture_path("reconciled-ticket"), F_OK) == 0;
        CHECK(code == cases[i].expect_rc &&
              staged == cases[i].expect_staged &&
              retired == cases[i].expect_retire &&
              reconciled == cases[i].expect_reconcile,
              cases[i].message);
        if (cases[i].expect_rc == 0) {
            CHECK(main_answers("BUILDID\n", "BUILDID aaaa", 1000),
                  "upgraded canonical helper serves the new build id");
            CHECK(access(fixture_path("recovery-dir-unlocked"), F_OK) == 0,
                  "bootstrap releases recovery directory flock before upgraded canonical helper settles");
            if (!strcmp(cases[i].mode, "released-open")) {
                CHECK(access(orphan_stage, F_OK) != 0,
                      "bootstrap_stage_self sweeps abandoned app-stage uploads from other builds");
            }
        }
        unlink(orphan_stage);
        kill_lifecycle(&incumbent);
    }
    clean_canonical_helper_fixture();
    unlink(fixture_path("retire-sent"));
    unlink(fixture_path("reconciled-ticket"));
    prepare();
}
static void shell_client_io_no_recovery_test(void) {
    fixture_lease_ms = 60000;
    start(); arm();
    unlink(fixture_path("restart.calls"));
    char reply[160];

    int fd = connect_owner();
    CHECK(fd >= 0, "truncated SHELL client connects");
    if (fd >= 0) {
        (void)write_all(fd, "SHELL 1000 10\nabc", 17);
        close(fd);
    }
    usleep(200000);
    CHECK(network_is("stopped") && !line_count("restart.calls") &&
          !request("STATUS\n", reply, sizeof reply) && strstr(reply, " 1 0 0"),
          "truncated SHELL body does not trigger ADB recovery");

    fd = connect_owner();
    CHECK(fd >= 0, "NUL SHELL client connects");
    if (fd >= 0) {
        static const unsigned char bad[] = "SHELL 1000 4\na\0bc";
        (void)write_all(fd, bad, sizeof bad - 1);
        close(fd);
    }
    usleep(200000);
    CHECK(network_is("stopped") && !line_count("restart.calls") &&
          !request("STATUS\n", reply, sizeof reply) && strstr(reply, " 1 0 0"),
          "NUL byte in SHELL body does not trigger ADB recovery");

    fd = connect_owner();
    CHECK(fd >= 0, "disconnecting SHELL client connects");
    if (fd >= 0) {
        const char *program = "sleep 0.1; printf out";
        char frame[128];
        int len = snprintf(frame, sizeof frame, "SHELL 1000 %zu\n%s", strlen(program), program);
        (void)write_all(fd, frame, (size_t)len);
        close(fd);
    }
    usleep(350000);
    CHECK(network_is("stopped") && !line_count("restart.calls") &&
          !request("STATUS\n", reply, sizeof reply) && strstr(reply, " 1 0 0"),
          "client disconnect before SHELL RESULT does not trigger ADB recovery");

    stop();
    fixture_lease_ms = 600;
}
static void guardian_death_mid_recovery_clears_recovering_test(void) {
    fixture_lease_ms = 200;
    start();
    put("pause-restart", "yes");
    arm();
    recovery_lease *shared = fixture_lease_region;
    long long until = now_ms() + 3000;
    while (!atomic_load(&shared->recovering) && now_ms() < until) usleep(10000);
    CHECK(atomic_load(&shared->recovering) == 1,
          "guardian sets lease->recovering while expiry recovery is paused");
    CHECK(fixture_guardian > 1 && !kill(fixture_guardian, SIGKILL),
          "kill guardian while lease->recovering is set");
    if (fixture_guardian > 1) {
        while (waitpid(fixture_guardian, NULL, 0) < 0 && errno == EINTR) {}
        fixture_guardian = -1;
    }
    unlink(fixture_path("pause-restart"));
    CHECK(wait_network("running"), "owner direct recovery reopens ADB after mid-recovery guardian death");
    char arm_cmd[96], reply[160];
    snprintf(arm_cmd, sizeof arm_cmd, "ARM %s\n", fixture_nonce);
    int rearmed = 0;
    until = now_ms() + 2500;
    while (now_ms() < until) {
        if (!request(arm_cmd, reply, sizeof reply) && !strcmp(reply, "OK")) { rearmed = 1; break; }
        usleep(20000);
    }
    CHECK(rearmed && network_is("stopped"),
          "owner direct recovery clears lease->recovering so ARM succeeds after guardian respawn");
    stop();

    /* Also exercise RECOVER succeeding while guardian is dead and lease->recovering == 1. */
    start();
    arm();
    put("fail-setprop", "yes");
    shared = fixture_lease_region;
    until = now_ms() + 3000;
    while (!atomic_load(&shared->recovering) && now_ms() < until) usleep(10000);
    CHECK(atomic_load(&shared->recovering) == 1,
          "guardian sets lease->recovering before RECOVER dead-guardian check");
    CHECK(fixture_guardian > 1 && !kill(fixture_guardian, SIGKILL),
          "kill guardian while setprop fails for RECOVER dead-guardian check");
    fixture_guardian = -1;
    usleep(120000);
    CHECK(atomic_load(&shared->recovering) == 1 && network_is("stopped"),
          "lease->recovering stays 1 while owner_tick recovery retry fails");
    int writes_before = line_count("props.writes");
    until = now_ms() + 2000;
    while (line_count("props.writes") <= writes_before && now_ms() < until) usleep(1000);
    unlink(fixture_path("fail-setprop"));
    static const char next_nonce[] = "2222222222222222222222222222222222222222222222222222222222222222";
    char recover_cmd[96];
    snprintf(recover_cmd, sizeof recover_cmd, "RECOVER %s\n", fixture_nonce);
    CHECK(!request(recover_cmd, reply, sizeof reply) && !strcmp(reply, "OK"),
          "RECOVER succeeds directly after dead-guardian retry failure");
    CHECK(atomic_load(&shared->recovering) == 0,
          "RECOVER clears lease->recovering when guardian is dead");
    snprintf(arm_cmd, sizeof arm_cmd, "ARM %s\n", next_nonce);
    rearmed = 0;
    until = now_ms() + 2500;
    while (now_ms() < until) {
        if (!request(arm_cmd, reply, sizeof reply) && !strcmp(reply, "OK")) { rearmed = 1; break; }
        usleep(20000);
    }
    CHECK(rearmed && network_is("stopped"),
          "ARM with new session nonce succeeds after RECOVER clears lease->recovering");
    stop();
    fixture_lease_ms = 600;
}
static void retiring_receipt_prior_boot_and_self_test(void) {
    prepare();
    struct stat self_exe;
    CHECK(stat("/proc/self/exe", &self_exe) == 0, "stat self executable for retiring check");
    CHECK(stale_processes(&self_exe) == 0, "stale_processes excludes getpid()");

    char receipt[160];
    int len = snprintf(receipt, sizeof receipt,
        "RETIRING 2 999e4567-e89b-12d3-a456-426614174000 %ju %ju\n",
        (uintmax_t)self_exe.st_dev, (uintmax_t)self_exe.st_ino);
    int rfd = open(fixture_path("helper/.replacement-retiring"), O_WRONLY | O_CREAT | O_TRUNC | O_NOFOLLOW, 0600);
    if (rfd < 0 || write(rfd, receipt, (size_t)len) != len || close(rfd)) abort();

    pid_t child = fork();
    if (!child) {
        int rc = adb_recovery_owner_init();
        if (guardian > 0) (void)kill(guardian, SIGKILL);
        _exit(rc == 0 ? 0 : 1);
    }
    int status = 0;
    while (waitpid(child, &status, 0) < 0 && errno == EINTR) {}
    CHECK(WIFEXITED(status) && WEXITSTATUS(status) == 0 &&
          access(fixture_path("helper/.replacement-retiring"), F_OK) != 0,
          "prior-boot RETIRING 2 receipt is retired instead of blocking owner_init");
    unlink(fixture_path("helper/.replacement-retiring"));
    reap_all_children();
    prepare();
}
static void secondary_uninstall_retirement_and_backoff_test(void) {
    prepare();
    unlink(fixture_path("props.writes"));
    unlink(fixture_path("fail-setprop"));
    pid_t secondary = fork();
    if (!secondary) {
        char *arguments[] = { "hapaneld-helper", "--adb-recovery", NULL };
        _exit(lifecycle_fixture_main(2, arguments));
    }
    CHECK(main_answers("STATUS\n", "READY 1 ", 3000),
          "secondary --adb-recovery lifecycle serves READY");
    CHECK(access(fixture_path("helper/.lease-owner.lock"), F_OK) == 0,
          "secondary --adb-recovery holds .lease-owner.lock");

    put("init.svc.adbd", "stopped");
    put("tcp", "");
    put("fail-setprop", "yes");
    unlink(fixture_path("props.writes"));
    CHECK(!rmdir(APP_DATA) && !rmdir(APP_USER_DATA), "remove app data for secondary uninstall test");
    usleep(1200000);
    int writes = line_count("props.writes");
    CHECK(writes >= 1 && writes <= 3,
          "failed uninstall drain backs off 1 s instead of retrying every 50 ms");

    unlink(fixture_path("fail-setprop"));
    int status = 0;
    pid_t done = 0;
    long long until = now_ms() + 4000;
    while (now_ms() < until) {
        done = waitpid(secondary, &status, WNOHANG);
        if (done == secondary) break;
        usleep(20000);
    }
    if (done != secondary) kill_lifecycle(&secondary);
    CHECK(done == secondary && WIFEXITED(status) && WEXITSTATUS(status) == 0,
          "secondary --adb-recovery retires cleanly with exit 0 when app data disappears");
    CHECK(access(fixture_path("helper"), F_OK) != 0,
          "uninstall retirement removes helper binary, .lease-owner.lock, and recovery directory");
    reap_all_children();
    if (mkdir(APP_DATA, 0700) && errno != EEXIST) abort();
    if (mkdir(APP_USER_DATA, 0700) && errno != EEXIST) abort();
    prepare();
}
static void worker_loss_does_not_starve_supervisor_loop_test(void) {
    prepare();
    char guard_parent[640], guard_dir[700];
    snprintf(guard_parent, sizeof guard_parent, "%s/guard-parent-worker-reset", getenv("HAPANELD_ADB_FIXTURE"));
    snprintf(guard_dir, sizeof guard_dir, "%s/%s", guard_parent, GUARD_DIR_NAME);
    if (mkdir(guard_parent, 0700) && errno != EEXIST) abort();
    if (setenv("HAPANELD_GUARD_TEST_PARENT", guard_parent, 1)) abort();

    fixture_custody = 1; fixture_migrated = FIXTURE_ALL; fixture_magic = 0;
    fixture_lease_ms = 60000;
    pid_t sup = fork();
    if (!sup) {
        char *arguments[] = { "hapaneld-helper", "--supervise", NULL };
        _exit(lifecycle_fixture_main(2, arguments));
    }
    CHECK(main_answers("STATUS\n", "READY 1 ", 3000) && main_answers("PING\n", "OK", 2000),
          "supervised fixture starts with recovery custody for worker-reset tick check");

    char children_path[128];
    snprintf(children_path, sizeof children_path, "/proc/%ld/task/%ld/children", (long)sup, (long)sup);
    pid_t sup_worker = -1;
    long long until = now_ms() + 2000;
    while (sup_worker <= 1 && now_ms() < until) {
        FILE *f = fopen(children_path, "r");
        long a = -1, b = -1;
        if (f) {
            if (fscanf(f, "%ld %ld", &a, &b) == 2) sup_worker = (pid_t)b;
            fclose(f);
        }
        usleep(10000);
    }
    CHECK(sup_worker > 1, "located supervised socket worker for worker-reset tick check");

    recovery_lease *shared = fixture_lease_region;
    atomic_store(&shared->actuator, 2);
    if (sup_worker > 1) (void)kill(sup_worker, SIGKILL);
    usleep(150000);
    CHECK(chmod(guard_dir, 0755) == 0, "loosen guard_dir mode while worker_reset is blocked");
    int restored_mode = 0;
    until = now_ms() + 1000;
    while (now_ms() < until) {
        struct stat st;
        if (stat(guard_dir, &st) == 0 && (st.st_mode & 07777) == 0700) { restored_mode = 1; break; }
        usleep(20000);
    }
    CHECK(restored_mode,
          "worker_reset failure does not starve guard_maintenance_supervisor_tick()");
    atomic_store(&shared->actuator, 0);
    CHECK(main_answers("PING\n", "OK", 3000),
          "socket worker respawns once recovery reset succeeds");

    kill_lifecycle(&sup);
    unsetenv("HAPANELD_GUARD_TEST_PARENT");
    char rm_cmd[768];
    snprintf(rm_cmd, sizeof rm_cmd, "rm -rf -- '%s'", guard_parent);
    if (system(rm_cmd) != 0) failures++;
    fixture_custody = fixture_migrated = 0; fixture_magic = 0x63677270;
    fixture_lease_ms = 600;
    prepare();
}
static void abandoned_recovery_stages_swept_test(void) {
    prepare();
    put("helper/.ensure-99999-1", "abandoned-ensure");
    if (mkdir(fixture_path("helper/.retiring-99999-1"), 0700)) abort();
    put("helper/.retiring-99999-1/helper", "abandoned-retiring");
    const char *stale_dir = fixture_path("helper/.stage-0123456789abcdef0123456789abcdef");
    if (mkdir(stale_dir, 0700)) abort();
    put("helper/.stage-0123456789abcdef0123456789abcdef/helper", "stale-stage");
    struct timespec old_ts[2];
    clock_gettime(CLOCK_REALTIME, &old_ts[0]);
    old_ts[0].tv_sec -= 180;
    old_ts[1] = old_ts[0];
    if (utimensat(AT_FDCWD, stale_dir, old_ts, 0) != 0) abort();
    const char *fresh_dir = fixture_path("helper/.stage-fedcba9876543210fedcba9876543210");
    if (mkdir(fresh_dir, 0700)) abort();
    put("helper/.stage-fedcba9876543210fedcba9876543210/helper", "fresh-stage");
    put("helper/.stage-foreign", "keep");

    start();
    CHECK(access(fixture_path("helper/.ensure-99999-1"), F_OK) != 0,
          "owner_init sweeps abandoned .ensure-* stage files");
    CHECK(access(fixture_path("helper/.retiring-99999-1"), F_OK) != 0,
          "owner_init sweeps abandoned .retiring-* directories from dead PIDs");
    CHECK(access(stale_dir, F_OK) != 0,
          "owner_init sweeps stale .stage-<32hex> directories");
    CHECK(access(fresh_dir, F_OK) == 0,
          "owner_init preserves fresh in-progress .stage-<32hex> directories");
    CHECK(access(fixture_path("helper/.stage-foreign"), F_OK) == 0,
          "owner_init preserves unrelated .stage-foreign files");
    stop();
    unlink(fixture_path("helper/.stage-fedcba9876543210fedcba9876543210/helper"));
    rmdir(fresh_dir);
    unlink(fixture_path("helper/.stage-foreign"));
    prepare();
}
/* Minimal pre-1.0.9 main socket stand-in: answers VERSION/BUILDID/STATUS(ERR) as 1.0.7 did without custody. */
static int legacy_err_stale_launch(const char *main_name) {
    int listener = socket(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC, 0);
    struct sockaddr_un address = { .sun_family = AF_UNIX };
    size_t length = strlen(main_name);
    if (listener < 0 || length + 1 > sizeof address.sun_path) return 94;
    memcpy(address.sun_path + 1, main_name, length);
    if (bind(listener, (struct sockaddr *)&address, offsetof(struct sockaddr_un, sun_path) + 1 + length) ||
        listen(listener, 8)) return 95;
    for (;;) {
        int fd = accept4(listener, NULL, NULL, SOCK_CLOEXEC);
        if (fd < 0) { if (errno == EINTR) continue; return 96; }
        char line[160];
        for (;;) {
            read_deadline = now_ms() + 2000;
            if (read_line(fd, line, sizeof line)) break;
            if (!strcmp(line, "VERSION")) (void)write_all(fd, "HELPER version=1.17.0 proto=1.17\n", 33);
            else if (!strcmp(line, "BUILDID")) {
                char out[96];
                int n = snprintf(out, sizeof out, "BUILDID %s\n", helper_build_id());
                if (n > 0) (void)write_all(fd, out, (size_t)n);
            } else if (!strcmp(line, "STATUS")) { (void)write_all(fd, "ERR\n", 4); break; }
            else { (void)write_all(fd, "ERR\n", 4); break; }
        }
        close(fd);
    }
}
/* A stale launch takes a moment to stop, so a launch that does not wait for it would bind too soon. */
static void stale_launch_stops_slowly(int signal_number) { (void)signal_number; usleep(300000); _exit(0); }
int main(int argc,char **argv) {
    if (argc == 3 && !strcmp(argv[1], "--canonical-helper")) {
        const char *directory = getenv("HAPANELD_ADB_FIXTURE"),
                   *main_name = getenv("HAPANELD_FIXTURE_MAIN_SOCKET");
        if (!directory || !main_name) return 90;
        snprintf(fixture_main_socket, sizeof fixture_main_socket, "%s", main_name);
        return canonical_helper_standin(main_name, argv[2]);
    }
    if (argc == 3 && !strcmp(argv[1], "--stale-launch")) {
        signal(SIGTERM, stale_launch_stops_slowly);
        const char *directory = getenv("HAPANELD_ADB_FIXTURE"), *name = getenv("HAPANELD_FIXTURE_SOCKET"),
                   *main_name = getenv("HAPANELD_FIXTURE_MAIN_SOCKET");
        if (!directory || !name || !main_name) return 90;
        snprintf(fixture_socket, sizeof fixture_socket, "%s", name);
        snprintf(fixture_main_socket, sizeof fixture_main_socket, "%s", main_name);
        snprintf(fixture_app_data, sizeof fixture_app_data, "%s/app-data", directory);
        snprintf(fixture_app_user_data, sizeof fixture_app_user_data, "%s/app-user-data", directory);
        fixture_lease_region = mmap(NULL, 4096, PROT_READ | PROT_WRITE, MAP_SHARED | MAP_ANONYMOUS, -1, 0);
        if (fixture_lease_region == MAP_FAILED) return 91;
        fixture_lease_ms = 60000;
        int ready = !strcmp(argv[2], "ready");
        /* "acquiring" / "legacy-err-acquiring": the supervisor has just taken custody (the
         * lease-owner lock, which its guardian inherits) on retry while the worker still answers
         * UNAVAILABLE or ERR. The guardian stand-in runs this image and holds the lock. */
        if (!strcmp(argv[2], "acquiring") || !strcmp(argv[2], "legacy-err-acquiring")) {
            char lock[700]; snprintf(lock, sizeof lock, "%s/helper/.lease-owner.lock", directory);
            int fd = open(lock, O_RDWR | O_CREAT | O_NOFOLLOW, 0600);
            if (fd < 0 || flock(fd, LOCK_EX)) return 92;
            pid_t guardian = fork();
            if (guardian < 0) return 93;
            if (!guardian) { (void)prctl(PR_SET_PDEATHSIG, SIGKILL); for (;;) pause(); }
        }
        if (!strcmp(argv[2], "legacy-err") || !strcmp(argv[2], "legacy-err-acquiring"))
            return legacy_err_stale_launch(main_name);
        fixture_custody = ready ? 1 : 11; fixture_migrated = ready ? FIXTURE_ALL : 0; fixture_magic = ready ? 0 : FIXTURE_MAGIC_REAL;
        char *arguments[] = {"hapaneld-helper", NULL};
        return lifecycle_fixture_main(1, arguments);
    }
    if (argc == 3 && !strcmp(argv[1], "--drain-exec")) {
        pid_t prior = (pid_t)strtol(argv[2], NULL, 10);
        int directory = open(ADB_RECOVERY_DIRECTORY, O_RDONLY | O_DIRECTORY);
        int fd = directory >= 0 ? openat(directory, ".lease-owner.lock", O_RDWR | O_CLOEXEC) : -1;
        int valid = prior > 1 && kill(prior, 0) < 0 && errno == ESRCH && fd >= 0 && !flock(fd, LOCK_EX | LOCK_NB);
        if (fd >= 0) close(fd);
        if (directory >= 0) close(directory);
        return valid ? 0 : 97;
    }
    if (argc == 2 && !strcmp(argv[1], "--standalone-owner")) {
        const char *directory = getenv("HAPANELD_ADB_FIXTURE"), *name = getenv("HAPANELD_FIXTURE_SOCKET");
        if (!directory || !name) return 90;
        snprintf(fixture_socket, sizeof fixture_socket, "%s", name);
        snprintf(fixture_app_data, sizeof fixture_app_data, "%s/app-data", directory);
        snprintf(fixture_app_user_data, sizeof fixture_app_user_data, "%s/app-user-data", directory);
        fixture_lease_region = mmap(NULL, 4096, PROT_READ | PROT_WRITE, MAP_SHARED | MAP_ANONYMOUS, -1, 0);
        if (fixture_lease_region == MAP_FAILED) return 91;
        return adb_recovery_main();
    }
    int serve = argc == 2 && !strcmp(argv[1], "--serve");
    /* The helper once ran getprop and setprop as children of itself: mark any such child. */
    if(argc==2 && !serve){put("getprop-child","yes");char value[1024];if(fixture_props_get(argv[1],value,sizeof value))return 1;fputs(value,stdout);return 0;}
    if(argc==3){put("setprop-child","yes");return fixture_props_set(argv[1],argv[2]) ? 1 : 0;}
    prctl(PR_SET_CHILD_SUBREAPER,1);
    char directory[]="/tmp/adb-recovery-XXXXXX";if(!mkdtemp(directory)||setenv("HAPANELD_ADB_FIXTURE",directory,1))abort();
    if(setenv("ANDROID_ROOT","/poison-root",1)||setenv("ANDROID_DATA","/poison-data",1)||setenv("CLASSPATH","/poison-classpath",1))abort();
    snprintf(fixture_app_data,sizeof fixture_app_data,"%s/app-data",directory);
    snprintf(fixture_app_user_data,sizeof fixture_app_user_data,"%s/app-user-data",directory);
    snprintf(fixture_socket,sizeof fixture_socket,"hapaneld-adb-recovery-test-%ld",(long)getpid());
    snprintf(fixture_main_socket,sizeof fixture_main_socket,"hapaneld-main-recovery-test-%ld",(long)getpid());
    fixture_lease_region=mmap(NULL,4096,PROT_READ|PROT_WRITE,MAP_SHARED|MAP_ANONYMOUS,-1,0);
    if(fixture_lease_region==MAP_FAILED)abort();
    if (mkdir(fixture_path("no_backup"),0700)) abort();
    if (mkdir(APP_DATA,0700) || mkdir(APP_USER_DATA,0700)) abort();
    put("boot_id", "123e4567-e89b-12d3-a456-426614174000\n");
    if (serve) {
        fixture_lease_ms = 60000;
        /* Serve as an owner already in the root cgroup, as after a panel's migration, so the
         * JVM composition test does not depend on the host's cgroup layout (a systemd CI host
         * runs jobs in a service cgroup that the Android custody check rightly refuses). */
        fixture_custody = 1; fixture_migrated = FIXTURE_ALL; fixture_magic = 0;
        /* HAPANELD_SERVE_CUSTODY picks the starting cgroup shape, unmigrated as an in-app
         * install or a setup launch starts it: "magisk" a su child of Magisk's daemon (per-app
         * memcg parent); the owners' panels "thinksmart" (cpuacct only), "android11" (adbd's
         * cpuacct group), "android17" (adbd's /system group) and "android17_root" (root cgroup,
         * own process group); "service_domain" a service domain the custody check refuses. */
        static const struct { const char *name; int shape, leader; } shapes[] = {
            {"magisk", 5, 0}, {"thinksmart", 6, 0}, {"android11", 8, 0}, {"android17", 9, 0},
            {"android17_root", 14, 1}, {"service_domain", 11, 0},
        };
        const char *shape = getenv("HAPANELD_SERVE_CUSTODY");
        int refused = shape && !strcmp(shape, "service_domain");
        if (shape && *shape) {
            size_t i = 0;
            while (i < sizeof shapes / sizeof *shapes && strcmp(shapes[i].name, shape)) i++;
            if (i == sizeof shapes / sizeof *shapes) abort();
            if (mkdir(fixture_path("cgroup"), 0700)) abort();
            put("cgroup/cgroup.procs", "1\n");
            if (chmod(fixture_path("cgroup/cgroup.procs"), 0600)) abort();
            fixture_custody = shapes[i].shape; fixture_group_leader = shapes[i].leader;
            fixture_migrated = 0; fixture_magic = FIXTURE_MAGIC_REAL;
        }
        pid_t refused_lifecycle = -1;
        if (refused) {
            prepare(); refused_lifecycle = launch_logged_lifecycle();
            if (!main_answers("PING\n", "OK", 5000)) failures++;
        } else start();
        const char *path = getenv("HAPANELD_MAIN_FIXTURE_PATH");
        printf("%s\n", path && *path ? path : fixture_main_socket); fflush(stdout);
        (void)getchar();
        if (refused) kill_lifecycle(&refused_lifecycle); else stop();
        if (path && *path) unlink(path);
        char cleanup[700]; snprintf(cleanup, sizeof cleanup, "rm -rf -- '%s'", directory);
        return system(cleanup) || failures ? 1 : 0;
    }
    if (getenv("HAPANELD_RETRY_ONLY")) {
        retry_refused_incumbent_test(); retry_same_build_owner_test(); retry_custody_lock_test();
        retry_reason_follows_test(); refused_shape_reason_test(); bootstrap_reuses_unready_test();
        bootstrap_retires_stale_launch_test(); bootstrap_upgrades_canonical_helper_test();
        char command[700]; snprintf(command, sizeof command, "rm -rf -- '%s'", directory); if (system(command)) failures++;
        if (!failures) puts("adb recovery retry contracts passed");
        return failures ? 1 : 0;
    }
    retry_refused_incumbent_test(); retry_same_build_owner_test(); retry_custody_lock_test();
    retry_reason_follows_test(); refused_shape_reason_test(); bootstrap_reuses_unready_test();
    bootstrap_retires_stale_launch_test(); bootstrap_upgrades_canonical_helper_test();
    ipc_peer_test(); occupied_main_test(); main_worker_loss_test(); guardian_drain_exec_test(); failed_uninstall_drain_clears_draining_test(); preserving_drain_after_guardian_recovery_test(); successor_guardian_test();
    custody_tests(); steady_beat_tests(); heartbeat_tests(); passive_renewal_tests();
    reopen_diagnostic_tests(); absent_data_test(); managed_absent_trigger_test();
    start();unauthorized_test();combined_frame_test();shell_tests();malformed_request_tests();worker_death_test();stop();
    shell_client_io_no_recovery_test();
    guardian_death_mid_recovery_clears_recovering_test();
    retiring_receipt_prior_boot_and_self_test();
    secondary_uninstall_retirement_and_backoff_test();
    worker_loss_does_not_starve_supervisor_loop_test();
    abandoned_recovery_stages_swept_test();
    start();arm();
    int slow=connect_owner();write_all(slow,"S",1);
    CHECK(wait_network("running"),"guardian expires a lease while request framing is blocked");close(slow);
    char rearm[100],rearm_reply[160];int rearmed=0;
    snprintf(rearm,sizeof rearm,"ARM %s\n",fixture_nonce);
    long long rearm_deadline=now_ms()+5000;
    while(now_ms()<rearm_deadline){
        if(!request(rearm,rearm_reply,sizeof rearm_reply)&&!strcmp(rearm_reply,"OK")){rearmed=1;break;}
        usleep(10000);
    }
    CHECK(rearmed,"healthy app can rearm the same session after recovery finishes");
    CHECK(network_is("stopped"),"healthy app can rearm after automatic recovery without a new websocket");
    stop();fixture_lease_ms=60000;start();arm();
    kill(fixture_guardian,SIGKILL);waitpid(fixture_guardian,NULL,0);fixture_guardian=-1;
    CHECK(wait_network("running"),"guardian death reopens before lease expiry");
    stop();fixture_lease_ms=600;
    start();arm();
    int pending=connect_owner();
    char late[600];snprintf(late,sizeof late,"touch '%s'",fixture_path("orphan-executed"));
    char late_header[100];snprintf(late_header,sizeof late_header,"SHELL 1000 %zu\n",strlen(late));
    unlink(fixture_path("orphan-executed"));write_all(pending,late_header,strlen(late_header));usleep(30000);
    kill(owner,SIGKILL);waitpid(owner,NULL,0);owner=-1;
    usleep(300000);(void)send(pending,late,strlen(late),MSG_NOSIGNAL);close(pending);
    usleep(100000);CHECK(access(fixture_path("orphan-executed"),F_OK)!=0,"owner death before payload cannot launch an orphan shell");
    CHECK(wait_network("running"),"owner death independently reopens network ADB");
    CHECK(access(fixture_path("no_backup/network-adb-recovery.fence"),F_OK)==0 &&
          access(fixture_path("no_backup/.remote-debug-security-authority.v1.publish"),F_OK)==0,
          "independent reopen durably fences existing security authority");
    CHECK(access(fixture_path("unfenced-reopen"),F_OK)!=0,"network reopen cannot precede durable authority invalidation");stop();
    start();arm();char reply[160];
    CHECK(!request("RECOVER bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb\n",reply,sizeof reply)&&!strcmp(reply,"OK"),"a fresh session may recover before ARM");
    usleep(800000);CHECK(network_is("running"),"recovery hold survives the previous lease deadline");
    CHECK(!request("ARM bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb\n",reply,sizeof reply)&&!strcmp(reply,"HELD"),"explicit recovery hold rejects reclosure in the same session");
    CHECK(!request("ARM cccccccccccccccccccccccccccccccccccccccccccccccccccccccccccccccc\n",reply,sizeof reply)&&!strcmp(reply,"OK"),"a fresh compatible session releases the explicit recovery hold");stop();
    start();arm();put("loopback-only","yes");
    CHECK(!request("RECOVER aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa\n",reply,sizeof reply)&&!strcmp(reply,"ERR"),"loopback listener is not a network recovery acknowledgement");
    unlink(fixture_path("loopback-only"));stop();
    start();arm();
    put("no_backup/remote-debug-security-authority.v1","old-hardened-authority");put("fence-write-fails","yes");
    CHECK(wait_network("running"),"fence creation failure still recovers the dead app route");
    CHECK(access(fixture_path("no_backup/remote-debug-security-authority.v1"),F_OK)!=0,"allocation failure retires existing authority without a new file");
    unlink(fixture_path("fence-write-fails"));stop();
    start();arm();put("no_backup/remote-debug-security-authority.v1","old-hardened-authority");
    put("fence-write-fails","yes");put("authority-readonly","yes");
    CHECK(wait_network("running"),"read-only authority storage cannot strand emergency recovery");
    CHECK(!request("STATUS\n",reply,sizeof reply) && strstr(reply," 0 0 1")!=NULL,"emergency recovery reports unverified security and no managed-OFF proof");
    unlink(fixture_path("fence-write-fails"));unlink(fixture_path("authority-readonly"));stop();
    CHECK(!rmdir(APP_DATA) && !rmdir(APP_USER_DATA),"controlled app data cleanup succeeds");
    char command[700];snprintf(command,sizeof command,"rm -rf -- '%s'",directory);int cleanup_status = system(command); CHECK(cleanup_status == 0,"fixture cleanup succeeds");
    if(!failures)puts("adb recovery behavioral contracts passed");
    return failures?1:0;
}
