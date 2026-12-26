// Drive real dispatch/handlers against fixed compile-time filesystem fixtures. No new module APIs.
// This same source also links against the pre-feature CORE_SRCS: unknown verbs compile, then fail
// the declared positive wire assertions while PING/argument rejection controls stay green.
#define _GNU_SOURCE
#include <errno.h>
#include <fcntl.h>
#include <ftw.h>
#include <pthread.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/socket.h>
#include <sys/stat.h>
#include <sys/wait.h>
#include <time.h>
#include <unistd.h>
#include "dispatch.h"
#include "sysexec_stub.h"
#include "zigbee_supervisor.h"

static int failures;
#define CHECK(c, text) do { if (!(c)) { printf("FAIL: %s (%s:%d)\n", text, __FILE__, __LINE__); failures++; } } while (0)
static int remove_entry(const char *path, const struct stat *st, int type, struct FTW *f) {
    (void)st; (void)type; (void)f; return remove(path);
}
static void clean(void) { (void)nftw(ZIGBEE_TEST_ROOT, remove_entry, 32, FTW_DEPTH | FTW_PHYS); }
static void bytes(const char *path, const void *data, size_t length, mode_t mode) {
    int fd = open(path, O_CREAT | O_TRUNC | O_WRONLY, mode);
    CHECK(fd >= 0, "Zigbee fixture file opens");
    if (fd >= 0) {
        CHECK(write(fd, data, length) == (ssize_t)length, "Zigbee fixture file writes");
        CHECK(close(fd) == 0, "Zigbee fixture file closes");
    }
}
static void text(const char *path, const char *value, mode_t mode) { bytes(path, value, strlen(value), mode); }
static void setup(void) {
    clean();
    CHECK(mkdir(ZIGBEE_TEST_ROOT, 0700) == 0, "Zigbee fixture root created");
    CHECK(mkdir(ZIGBEE_DIR, 0700) == 0, "Zigbee fixture vendor directory created");
    CHECK(mkdir(ZIGBEE_DATA, 0700) == 0, "Zigbee fixture data directory created");
    CHECK(mkdir(ZIGBEE_PROC, 0700) == 0, "Zigbee fixture proc directory created");
    text(ZIGBEE_SH, "shell", 0700);
    text(ZIGBEE_PROC "/stat", "cpu 100 2 30 400 5 6 7 8 20 1\ncpu0 50 1 15 200\n", 0600);
    sysexec_stub_reset();
}
static void command_as(const char *line, char *out, size_t capacity, enum helper_caller caller) {
    int pair[2]; CHECK(socketpair(AF_UNIX, SOCK_STREAM, 0, pair) == 0, "Zigbee dispatch socket opens");
    conn_ctx ctx = { .fd = pair[0], .caller = caller }; char input[256]; snprintf(input, sizeof input, "%s", line);
    dispatch(&ctx, input); shutdown(pair[0], SHUT_WR);
    size_t used = 0;
    while (used + 1 < capacity) {
        ssize_t n = read(pair[1], out+used, capacity-1-used);
        if (n <= 0) break;
        used += (size_t)n;
    }
    out[used] = 0; close(pair[0]); close(pair[1]);
}
static void command(const char *line, char *out, size_t capacity) {
    command_as(line, out, capacity, HELPER_CALLER_ROOT);
}
static void proc_stat(unsigned pid, unsigned long long start, unsigned long long flags, char state) {
    char path[1024], data[1024];
    snprintf(path, sizeof path, "%s/%u/stat", ZIGBEE_PROC, pid);
    snprintf(data, sizeof data, "%u (gateway ) tricky) %c 1 2 3 4 5 %llu 0 0 0 0 20 5 0 0 0 0 1 0 %llu 0\n", pid, state, flags, start);
    text(path, data, 0600);
}
static void process(unsigned pid, int guard, unsigned long long start) {
    char path[1024]; snprintf(path, sizeof path, "%s/%u", ZIGBEE_PROC, pid); CHECK(mkdir(path,0700)==0,"Zigbee process directory created");
    proc_stat(pid,start,0,'S');
    snprintf(path, sizeof path, "%s/%u/cmdline", ZIGBEE_PROC,pid);
    if (guard) { const char args[] = "sh\0" ZIGBEE_DIR "/guard_process.sh"; bytes(path,args,sizeof args,0600); }
    else { const char args[] = "zgateway"; bytes(path,args,sizeof args,0600); }
    snprintf(path,sizeof path,"%s/%u/exe",ZIGBEE_PROC,pid);
    CHECK(symlink(guard ? ZIGBEE_SH : ZIGBEE_DIR "/zgateway",path)==0,"Zigbee exe fixture links fixed inode");
}
static void layout(void) {
    text(ZIGBEE_DIR "/guard_process.sh", "#!/system/bin/sh\nexport LD_LIBRARY_PATH=/vendor/bin/siliconlabs_host/:${LD_LIBRARY_PATH}\n",0600);
    text(ZIGBEE_DIR "/zgateway","binary",0700);
    text(ZIGBEE_DIR "/mosquitto","broker",0700);
    text(ZIGBEE_DIR "/mosquitto_sub","client",0700);
}
static void admission_and_absence(void) {
    setup(); char out[10000];
    command("PING",out,sizeof out); CHECK(!strcmp(out,"OK\n"),"Zigbee pre-feature PING control stays green");
    const char *bad[]={"ZIGBEESTATE x","ZIGBEEHEALTH x","ZIGBEEROLE x","ZIGBEECRASHES x","ZIGBEESTATE;reboot","ZIGBEEHEALTH /proc","ZIGBEEROLE ../x"};
    for(size_t i=0;i<sizeof bad/sizeof bad[0];i++){command(bad[i],out,sizeof out);CHECK(!strcmp(out,"ERR\n"),"Zigbee rejects every argument and verb injection");}
    command("ZIGBEESTATE",out,sizeof out);
    CHECK(!strcmp(out,"ZIGBEESTATE 1\nmanaged=0\nguard=0\nrun=0\nbinary=0\nbroker=0\npackage_marker=0\nrunning=0\nguard_running=0\npackage=\nEND\n"),"Zigbee complete empty scan proves absent state");
    command("ZIGBEEHEALTH",out,sizeof out);
    CHECK(strstr(out,"gateway_pid=-\ngateway_start=-\ngateway_jiffies=-\nguard_pid=-\nguard_start=-\nguard_jiffies=-\ntotal_jiffies=558\nrecursive=0\nnetinfo=-\nEND\n")!=NULL,"Zigbee complete empty health preserves absence and total CPU");
    CHECK(sysexec_stub_count_run("")==0 && sysexec_stub_count_argv_calls()==0,"Zigbee state and health never execute subprocesses");
}
static void identities(void) {
    setup();layout();process(71,0,100);process(72,1,200);char out[10000];
    text(ZIGBEE_DIR "/run_guard_process.sh","managed",0600);text(ZIGBEE_DIR "/package_version","sonoff-v3.5.4\n",0600);
    command("ZIGBEESTATE",out,sizeof out);
    CHECK(strstr(out,"managed=1\nguard=1\nrun=0\nbinary=1\nbroker=1\npackage_marker=1\nrunning=1\nguard_running=1\npackage=736f6e6f66662d76332e352e34\nEND\n")!=NULL,"Zigbee state preserves footprint package and exact live processes");
    command("ZIGBEEHEALTH",out,sizeof out);
    CHECK(strstr(out,"gateway_pid=71\ngateway_start=100\ngateway_jiffies=25\nguard_pid=72\nguard_start=200\nguard_jiffies=25\ntotal_jiffies=558\nrecursive=1\n")!=NULL,"Zigbee health reports exact PID start and jiffy samples");
    // An executable symlink to the platform shell must compare by inode, not literal readlink text.
    unlink(ZIGBEE_SH);text(ZIGBEE_TEST_ROOT "/mksh","shell",0700);CHECK(symlink(ZIGBEE_TEST_ROOT "/mksh",ZIGBEE_SH)==0,"Zigbee shell fixture is a platform alias");
    command("ZIGBEESTATE",out,sizeof out);CHECK(strstr(out,"guard_running=1\n")!=NULL,"Zigbee verifies shell aliases by executable inode");
    process(73,0,300);command("ZIGBEESTATE",out,sizeof out);CHECK(!strcmp(out,"ERR\n"),"Zigbee duplicate exact processes remain unknown");
}
static void failures_remain_unknown(void) {
    char out[10000],path[1024];setup();layout();process(71,0,100);
    text(ZIGBEE_PROC "/71/stat","malformed stat\n",0600);command("ZIGBEESTATE",out,sizeof out);CHECK(!strcmp(out,"ERR\n"),"Zigbee malformed process record never proves absence");
    proc_stat(71,100,0,'S');unlink(ZIGBEE_PROC "/71/cmdline");CHECK(mkdir(ZIGBEE_PROC "/71/cmdline",0700)==0,"Zigbee denied read fixture created");command("ZIGBEESTATE",out,sizeof out);CHECK(!strcmp(out,"ERR\n"),"Zigbee incomplete process read never proves absence");
    setup();layout();process(71,0,100);unlink(ZIGBEE_PROC "/71/exe");CHECK(symlink(ZIGBEE_SH,ZIGBEE_PROC "/71/exe")==0,"Zigbee wrong exe fixture created");command("ZIGBEESTATE",out,sizeof out);CHECK(!strcmp(out,"ERR\n"),"Zigbee rejects a same-name foreign executable");
    setup();layout();process(71,0,100);unlink(ZIGBEE_DIR "/zgateway");command("ZIGBEESTATE",out,sizeof out);CHECK(!strcmp(out,"ERR\n"),"Zigbee missing binary with live candidate cannot prove absence");
    setup();rmdir(ZIGBEE_DIR);CHECK(symlink(ZIGBEE_DATA,ZIGBEE_DIR)==0,"Zigbee directory alias fixture created");command("ZIGBEESTATE",out,sizeof out);CHECK(!strcmp(out,"ERR\n"),"Zigbee symlinked layout is unknown");
    setup();unlink(ZIGBEE_PROC "/stat");rmdir(ZIGBEE_PROC);command("ZIGBEESTATE",out,sizeof out);CHECK(!strcmp(out,"ERR\n"),"Zigbee missing proc scan remains unknown");
    setup();snprintf(path,sizeof path,"%s/9",ZIGBEE_PROC);mkdir(path,0700);proc_stat(9,1,0,'Z');command("ZIGBEESTATE",out,sizeof out);CHECK(strstr(out,"running=0\n")!=NULL,"Zigbee skips zombies without requiring cmdline");
    proc_stat(9,1,0x00200000,'S');command("ZIGBEESTATE",out,sizeof out);CHECK(strstr(out,"running=0\n")!=NULL,"Zigbee skips kernel threads without requiring cmdline");
    unlink(ZIGBEE_PROC "/9/stat");command("ZIGBEESTATE",out,sizeof out);CHECK(strstr(out,"running=0\n")!=NULL,"Zigbee skips expected vanished process entries");
}
static void process_bounds(void) {
    setup(); layout(); process(71,0,100); char out[10000], raw[4097];
    memset(raw,'x',sizeof raw); raw[sizeof raw-1]=0;
    bytes(ZIGBEE_PROC "/71/cmdline",raw,sizeof raw,0600);
    command("ZIGBEESTATE",out,sizeof out);
    CHECK(!strcmp(out,"ERR\n"),"Zigbee oversized cmdline remains unknown");
    setup();
    for (unsigned i=1;i<=8193;i++) {
        char path[1024]; snprintf(path,sizeof path,"%s/%u",ZIGBEE_PROC,i);
        CHECK(mkdir(path,0700)==0,"Zigbee scan bound fixture created");
    }
    command("ZIGBEESTATE",out,sizeof out);
    CHECK(!strcmp(out,"ERR\n"),"Zigbee incomplete scan at process bound remains unknown");
    setup();text(ZIGBEE_PROC "/stat","cpu 1 broken 3 4\n",0600);
    command("ZIGBEEHEALTH",out,sizeof out);
    CHECK(!strcmp(out,"ERR\n"),"Zigbee malformed total CPU remains unknown");
}
static void bounds_and_network(void) {
    setup();layout();char out[10000],raw[65538];
    memset(raw,'a',121);bytes(ZIGBEE_DIR "/package_version",raw,120,0600);command("ZIGBEESTATE",out,sizeof out);CHECK(strstr(out,"package=6161")!=NULL,"Zigbee accepts the exact package byte bound");
    bytes(ZIGBEE_DIR "/package_version",raw,121,0600);command("ZIGBEESTATE",out,sizeof out);CHECK(!strcmp(out,"ERR\n"),"Zigbee rejects package overflow");
    text(ZIGBEE_DIR "/package_version","bad\001value",0600);command("ZIGBEESTATE",out,sizeof out);CHECK(!strcmp(out,"ERR\n"),"Zigbee rejects control bytes in package");
    { const unsigned char invalid[]={0xc0,0xaf};bytes(ZIGBEE_DIR "/package_version",invalid,sizeof invalid,0600); }command("ZIGBEESTATE",out,sizeof out);CHECK(!strcmp(out,"ERR\n"),"Zigbee rejects malformed UTF8 package");
    unlink(ZIGBEE_DIR "/package_version");
    text(ZIGBEE_DATA "/netinfo","{\"netinfo\":{\"roleType\":2,\"secret\":\"not-public\"}}",0600);command("ZIGBEEHEALTH",out,sizeof out);CHECK(strstr(out,"netinfo=7b226e6574696e666f22")!=NULL && !strstr(out,"secret"),"Zigbee health frames bounded canonical netinfo as opaque hex");
    memset(raw,'a',4096);bytes(ZIGBEE_DATA "/netinfo",raw,4096,0600);command("ZIGBEEHEALTH",out,sizeof out);CHECK(strlen(out)>8192 && strlen(out)<=9216 && strstr(out,"END\n"),"Zigbee accepts the exact network byte bound");
    bytes(ZIGBEE_DATA "/netinfo",raw,4097,0600);text(ZIGBEE_DIR "/zgateway.log","netinfo {\"nodeId\":1}\n",0600);command("ZIGBEEHEALTH",out,sizeof out);CHECK(strstr(out,"netinfo=-\nEND\n")!=NULL,"Zigbee oversized canonical source never falls back to stale logs");
    unlink(ZIGBEE_DATA "/netinfo");command("ZIGBEEHEALTH",out,sizeof out);CHECK(strstr(out,"netinfo=6e6574696e666f20")!=NULL,"Zigbee missing canonical source retains fixed log fallback");
    CHECK(mkfifo(ZIGBEE_DATA "/netinfo",0600)==0,"Zigbee FIFO fixture created");command("ZIGBEEHEALTH",out,sizeof out);CHECK(strstr(out,"netinfo=-\nEND\n")!=NULL,"Zigbee nonregular canonical source never falls back");
    memset(raw,'x',65537);bytes(ZIGBEE_DIR "/guard_process.sh",raw,65537,0600);command("ZIGBEEHEALTH",out,sizeof out);CHECK(!strcmp(out,"ERR\n"),"Zigbee bounded guard read never returns a false recursive flag");
}
static void zygote_padding(void) {
    // Captured 2026-11-30 from an NSPanel 86 on firmware 4.0.12 and one on 1.5.6: zygote and every app it
    // forks rewrite their title over argv and leave the rest NUL-padded, 69 to 103 empty arguments.
    setup();layout();process(71,0,100);char out[10000],path[1024],zygote[99]={0};
    memcpy(zygote,"zygote64",8);
    snprintf(path,sizeof path,"%s/251",ZIGBEE_PROC);CHECK(mkdir(path,0700)==0,"Zigbee zygote fixture created");
    proc_stat(251,50,0,'S');bytes(ZIGBEE_PROC "/251/cmdline",zygote,sizeof zygote,0600);
    command("ZIGBEESTATE",out,sizeof out);
    CHECK(strstr(out,"binary=1\nbroker=1\npackage_marker=0\nrunning=1\nguard_running=0\n")!=NULL,"Zigbee scan skips NUL-padded app titles and still finds the gateway");
    command("ZIGBEEHEALTH",out,sizeof out);CHECK(strstr(out,"gateway_pid=71\n")!=NULL,"Zigbee health survives NUL-padded app titles");
    // Exact guard admission is unchanged: padding after the script path is not the two-argument guard.
    process(72,1,200);{ char guard[sizeof("sh\0" ZIGBEE_DIR "/guard_process.sh")+4]={0};
    memcpy(guard,"sh\0" ZIGBEE_DIR "/guard_process.sh",sizeof("sh\0" ZIGBEE_DIR "/guard_process.sh"));
    bytes(ZIGBEE_PROC "/72/cmdline",guard,sizeof guard,0600); }
    command("ZIGBEESTATE",out,sizeof out);CHECK(strstr(out,"running=1\nguard_running=0\n")!=NULL,"Zigbee guard admission still needs exactly two arguments");
}
static void crashes(void) {
    setup();
    char out[256];
    const char *const argv[] = { "/system/bin/dumpsys", "dropbox", "hapaneld-counts-only", NULL };
    // Android tombstone and dumpsys headers captured on an NSPanel 86.
    const char full[] = "Drop box contents: 1000 entries\nMax entries: 1000\n"
                        "Searching for: hapaneld-counts-only\n\n(No entries found.)\n";
    sysexec_stub_add_popen("dropbox", full, 0);
    command("ZIGBEECRASHES", out, sizeof out);
    CHECK(!strcmp(out, "ZIGBEECRASHES -1 1000 1000\n"), "Zigbee missing tombstones preserve DropBox counts");
    CHECK(sysexec_stub_count_argv(argv[0], argv, 0) == 1, "Zigbee requests only filtered DropBox counts");

    CHECK(mkdir(ZIGBEE_TOMBSTONES, 0700) == 0, "Zigbee tombstone directory created");
    sysexec_stub_clear_popen_rules();
    sysexec_stub_add_popen("dropbox", "Drop box contents: 0 entries\nMax entries: 1000\n", 0);
    command("ZIGBEECRASHES", out, sizeof out);
    CHECK(!strcmp(out, "ZIGBEECRASHES 0 0 1000\n"), "Zigbee empty scans report known zero counts");

#define GATEWAY "pid: 14551, tid: 14557, name: zgateway  >>> /vendor/bin/siliconlabs_host/zgateway <<<\n"
#define ABORT_LINE "signal 6 (SIGABRT), code -6 (SI_TKILL), fault addr --------\n"
    text(ZIGBEE_TOMBSTONES "/tombstone_00", "ABI: 'arm'\n" GATEWAY ABORT_LINE "private details\n", 0600);
    text(ZIGBEE_TOMBSTONES "/tombstone_09", GATEWAY ABORT_LINE, 0600);
    text(ZIGBEE_TOMBSTONES "/tombstone_01", GATEWAY "signal 11 (SIGSEGV), code 1\n", 0600);
    text(ZIGBEE_TOMBSTONES "/tombstone_02", "pid: 1, tid: 2, name: zgateway  >>> /other/zgateway <<<\n" ABORT_LINE, 0600);
    text(ZIGBEE_TOMBSTONES "/tombstone_03.pb", GATEWAY ABORT_LINE, 0600);
    text(ZIGBEE_TOMBSTONES "/tombstone_04", GATEWAY ABORT_LINE, 0600);
    struct timespec old[2] = {{0}, { .tv_sec = time(NULL) - 601 }};
    CHECK(!utimensat(AT_FDCWD, ZIGBEE_TOMBSTONES "/tombstone_04", old, 0), "Zigbee stale tombstone dated");
    CHECK(!symlink("tombstone_00", ZIGBEE_TOMBSTONES "/tombstone_05"), "Zigbee tombstone alias created");
#undef ABORT_LINE
#undef GATEWAY
    command("ZIGBEECRASHES", out, sizeof out);
    CHECK(!strcmp(out, "ZIGBEECRASHES 2 0 1000\n"), "Zigbee counts only recent gateway SIGABRT text slots");

    sysexec_stub_clear_popen_rules();
    sysexec_stub_add_popen("dropbox", full, 1 << 8);
    command("ZIGBEECRASHES", out, sizeof out);
    CHECK(!strcmp(out, "ZIGBEECRASHES 2 -1 -1\n"), "Zigbee failed dumpsys cannot prove DropBox saturation");
    sysexec_stub_clear_popen_rules();
    sysexec_stub_add_popen("dropbox", "Drop box contents: 10 entries\nMax entries: 10x\n", 0);
    command("ZIGBEECRASHES", out, sizeof out);
    CHECK(!strcmp(out, "ZIGBEECRASHES 2 -1 -1\n"), "Zigbee malformed maximum invalidates both DropBox counts");
    sysexec_stub_clear_popen_rules();
    sysexec_stub_add_popen_bytes("dropbox", full, sizeof full, 0);
    command("ZIGBEECRASHES", out, sizeof out);
    CHECK(!strcmp(out, "ZIGBEECRASHES 2 -1 -1\n"), "Zigbee rejects binary DropBox output");
}
static void roles(void) {
    setup();layout();char out[10000];
    sysexec_stub_add_popen("mosquitto_sub","{\"role\":\"Repeater\"}\n",0);command("ZIGBEEROLE",out,sizeof out);CHECK(!strcmp(out,"ZIGBEEROLE 7b22726f6c65223a225265706561746572227d0a\n"),"Zigbee role frames the complete bounded broker response");
    sysexec_stub_clear_popen_rules();sysexec_stub_add_popen("mosquitto_sub","partial",1<<8);command("ZIGBEEROLE",out,sizeof out);CHECK(!strcmp(out,"ERR\n"),"Zigbee role rejects child failure and partial output");
    sysexec_stub_clear_popen_rules();command("ZIGBEEROLE",out,sizeof out);CHECK(!strcmp(out,"ERR\n"),"Zigbee role rejects empty broker output");
    sysexec_stub_timeout_run("mosquitto_sub");command("ZIGBEEROLE",out,sizeof out);CHECK(!strcmp(out,"ERR\n"),"Zigbee role rejects deadline expiry");
}
static int replace_all(const char *src, const char *from, const char *to, char *out, size_t cap) {
    size_t flen = strlen(from), tlen = strlen(to), used = 0; int count = 0;
    while (*src) {
        if (!strncmp(src, from, flen)) {
            if (used + tlen >= cap) return -1;
            memcpy(out + used, to, tlen); used += tlen; src += flen; count++;
        } else {
            if (used + 1 >= cap) return -1;
            out[used++] = *src++;
        }
    }
    out[used] = 0; return count;
}
static void contain_proc(const char *pid, const char *exe, const char *a0, const char *a1, const char *a2) {
    char dir[512], path[600]; snprintf(dir, sizeof dir, "%s/%s", ZIGBEE_PROC, pid);
    CHECK(mkdir(dir, 0700) == 0, "Zigbee contain proc dir created");
    snprintf(path, sizeof path, "%s/exe", dir); CHECK(symlink(exe, path) == 0, "Zigbee contain exe linked");
    snprintf(path, sizeof path, "%s/cmdline", dir);
    int fd = open(path, O_CREAT | O_TRUNC | O_WRONLY, 0600);
    CHECK(fd >= 0, "Zigbee contain cmdline opened");
    const char *args[] = { a0, a1, a2 };
    for (size_t i = 0; fd >= 0 && i < 3 && args[i]; i++) {
        size_t n = strlen(args[i]) + 1;
        CHECK(write(fd, args[i], n) == (ssize_t)n, "Zigbee contain cmdline written");
    }
    if (fd >= 0) close(fd);
}
static void read_log(const char *path, char *out, size_t cap) {
    if (!out || cap == 0) return;
    out[0] = 0;
    FILE *f = fopen(path, "r");
    if (f) { size_t n = fread(out, 1, cap - 1, f); out[n] = 0; fclose(f); }
}
static int run_contain_script_am(const char *script, const char *kill_hook,
                                 char *kills_out, size_t kills_cap,
                                 char *renice_out, size_t renice_cap,
                                 char *cpuset_out, size_t cpuset_cap,
                                 char *am_out, size_t am_cap) {
    char a[8192], b[8192], c[8192], d[8192], e[8192], assign[600], tb_assign[600], tu_assign[600], proc_pfx[600], cmd[14000];
    char log[600], renice_log[600], cpuset[600], am_log[600];
    if (kills_out && kills_cap) kills_out[0] = 0;
    if (renice_out && renice_cap) renice_out[0] = 0;
    if (cpuset_out && cpuset_cap) cpuset_out[0] = 0;
    if (am_out && am_cap) am_out[0] = 0;
    snprintf(assign, sizeof assign, "d=%s", ZIGBEE_DIR);
    snprintf(tb_assign, sizeof tb_assign, "tb=%s/termux_backup.tar.gz", ZIGBEE_TEST_ROOT);
    snprintf(tu_assign, sizeof tu_assign, "tu=%s/termux-usr", ZIGBEE_TEST_ROOT);
    snprintf(proc_pfx, sizeof proc_pfx, "%s/", ZIGBEE_PROC);
    snprintf(log, sizeof log, "%s/kills", ZIGBEE_TEST_ROOT);
    snprintf(renice_log, sizeof renice_log, "%s/renice", ZIGBEE_TEST_ROOT);
    snprintf(cpuset, sizeof cpuset, "%s/cpuset-tasks", ZIGBEE_TEST_ROOT);
    snprintf(am_log, sizeof am_log, "%s/am", ZIGBEE_TEST_ROOT);
    text(log, "", 0600); text(renice_log, "", 0600); text(cpuset, "", 0600); text(am_log, "", 0600);
    int dir_n = replace_all(script, "d=/vendor/bin/siliconlabs_host", assign, a, sizeof a);
    int tb_n = (dir_n == 1) ? replace_all(a, "tb=/vendor/termux_backup.tar.gz", tb_assign, d, sizeof d) : -1;
    int tu_n = (tb_n == 1) ? replace_all(d, "tu=/data/data/com.termux/files/usr", tu_assign, e, sizeof e) : -1;
    int proc_n = (tu_n == 1) ? replace_all(e, "/proc/", proc_pfx, b, sizeof b) : -1;
    int cpuset_n = (proc_n >= 4) ? replace_all(b, "/dev/cpuset/background/tasks", cpuset, c, sizeof c) : -1;
    if (dir_n != 1 || tb_n != 1 || tu_n != 1 || proc_n < 4 || cpuset_n != 2) {
        char diag[200];
        snprintf(diag, sizeof diag,
                 "Zigbee contain fixture substitution failed (dir=%d tb=%d tu=%d proc=%d cpuset=%d)",
                 dir_n, tb_n, tu_n, proc_n, cpuset_n);
        CHECK(0, diag);
        return -1;
    }
    int cmd_n = snprintf(cmd, sizeof cmd,
             "am() { printf '%%s\\n' \"$*\" >> '%s'; }; "
             "kill() { printf '%%s\\n' \"$*\" >> '%s'; sig=\"$1\"; shift; "
             "for zpid in \"$@\"; do %srm -f '%s'/\"$zpid\"/exe '%s'/\"$zpid\"/cmdline; "
             "rmdir '%s'/\"$zpid\"; done; }; "
             "renice() { printf '%%s\\n' \"$*\" >> '%s'; }; "
             "killall() { return 99; }; pkill() { return 99; }; sleep() { :; }; %s",
             am_log, log, kill_hook ? kill_hook : "", ZIGBEE_PROC, ZIGBEE_PROC, ZIGBEE_PROC, renice_log, c);
    if (cmd_n < 0 || (size_t)cmd_n >= sizeof cmd) {
        CHECK(0, "Zigbee contain fixture command fits buffer");
        return -1;
    }
    int st = system(cmd);
    if (!WIFEXITED(st)) {
        CHECK(0, "Zigbee contain fixture shell exited normally");
        return -1;
    }
    read_log(log, kills_out, kills_cap);
    if (renice_out) read_log(renice_log, renice_out, renice_cap);
    if (cpuset_out) read_log(cpuset, cpuset_out, cpuset_cap);
    if (am_out) read_log(am_log, am_out, am_cap);
    return WEXITSTATUS(st);
}
static int run_contain_script(const char *script, const char *kill_hook,
                              char *kills_out, size_t kills_cap,
                              char *renice_out, size_t renice_cap,
                              char *cpuset_out, size_t cpuset_cap) {
    return run_contain_script_am(script, kill_hook, kills_out, kills_cap, renice_out, renice_cap, cpuset_out, cpuset_cap, NULL, 0);
}
static void contain_layouts_ordering_and_idempotence(void) {
    char out[64], script[4096], kills[128], renice[128], cpuset[128], msg[160];
    setup(); command("ZIGBEECONTAIN", out, sizeof out);
    int have_script = sysexec_stub_last_run(script, sizeof script);
    CHECK(have_script, "ZIGBEECONTAIN produces containment script");
    if (!have_script) return;
    // 1. Layout admission matrix (single unified fixture for all Sonoff layouts).
    struct { const char *name; int run, gw, broker, guard, managed, ver; const char *targets; } cases[] = {
        {"4.x", 1, 1, 1, 0, 0, 0, "-TERM 101 102\n"},
        {"older native", 1, 1, 0, 1, 0, 0, "-TERM 103\n-TERM 101 102\n"},
        {"NSPPT managed", 1, 1, 0, 1, 1, 1, "-TERM 103\n-TERM 101 102\n"},
        {"4.x without broker", 1, 1, 0, 0, 0, 0, ""},
        {"4.x nonexecutable broker", 1, 1, -1, 0, 0, 0, ""},
        {"4.x without launcher", 0, 1, 1, 0, 0, 0, ""},
        {"4.x without gateway", 1, 0, 1, 0, 0, 0, ""},
        {"native without launcher", 0, 1, 0, 1, 0, 0, "-TERM 103\n-TERM 101 102\n"},
        {"mixed managed launcher", 1, 1, 1, 1, 1, 0, ""},
        {"mixed package version", 1, 1, 1, 1, 0, 1, ""},
        {"guardless managed marker", 1, 1, 1, 0, 1, 0, ""},
        {"guardless package marker", 1, 1, 1, 0, 0, 1, ""},
        {"guard symlink", 1, 1, 1, -1, 0, 0, ""},
    };
    for (size_t i = 0; i < sizeof cases / sizeof cases[0]; i++) {
        setup(); unlink(ZIGBEE_PROC "/stat");
        if (cases[i].run) text(ZIGBEE_DIR "/run.sh", "run", 0600);
        if (cases[i].gw) text(ZIGBEE_DIR "/zgateway", "bin", 0700);
        if (cases[i].broker) text(ZIGBEE_DIR "/mosquitto", "broker", cases[i].broker > 0 ? 0700 : 0600);
        if (cases[i].guard > 0) text(ZIGBEE_DIR "/guard_process.sh", "guard", 0600);
        else if (cases[i].guard < 0) CHECK(symlink("run.sh", ZIGBEE_DIR "/guard_process.sh") == 0, "guard symlink");
        if (cases[i].managed) text(ZIGBEE_DIR "/run_guard_process.sh", "m", 0600);
        if (cases[i].ver) text(ZIGBEE_DIR "/package_version", "v", 0600);
        contain_proc("101", ZIGBEE_DIR "/zgateway", ZIGBEE_DIR "/zgateway", NULL, NULL);
        contain_proc("102", ZIGBEE_DIR "/mosquitto", ZIGBEE_DIR "/mosquitto", "-c", ZIGBEE_DIR "/mosquitto.conf");
        contain_proc("103", "/system/bin/sh", "sh", ZIGBEE_DIR "/guard_process.sh", NULL);
        contain_proc("104", "/tmp/zgateway", ZIGBEE_DIR "/guard_process.sh", NULL, NULL);
        contain_proc("105", ZIGBEE_DIR "/zgateway", "/tmp/zgateway", NULL, NULL);
        contain_proc("106", ZIGBEE_DIR "/mosquitto", ZIGBEE_DIR "/mosquitto", "-c", "/tmp/mosquitto.conf");
        int expected = cases[i].targets[0] ? 0 : 3;
        int rc = run_contain_script(script, NULL, kills, sizeof kills, renice, sizeof renice, cpuset, sizeof cpuset);
        snprintf(msg, sizeof msg, "Zigbee %s admission returns %d", cases[i].name, expected);
        CHECK(rc == expected, msg);
        if (rc >= 0) {
            snprintf(msg, sizeof msg, "Zigbee %s signals only exact allowed processes", cases[i].name);
            CHECK(!strcmp(kills, cases[i].targets) && !renice[0] && !cpuset[0], msg);
        }
    }
    // 2. Sonoff 1.5.0-3.0.0 native: SIGTERM-resistant guard_process.sh (103) is killed through
    //    SIGKILL before lower-PID zgateway (101) receives its first signal; repeat is idempotent.
    setup(); unlink(ZIGBEE_PROC "/stat");
    text(ZIGBEE_DIR "/zgateway", "bin", 0700); text(ZIGBEE_DIR "/guard_process.sh", "guard", 0600);
    contain_proc("101", ZIGBEE_DIR "/zgateway", ZIGBEE_DIR "/zgateway", NULL, NULL);
    contain_proc("103", "/system/bin/sh", "sh", ZIGBEE_DIR "/guard_process.sh", NULL);
    {
        int rc = run_contain_script(script, "if [ \"$zpid\" = 103 ] && [ \"$sig\" = -TERM ]; then continue; fi; ",
                                    kills, sizeof kills, renice, sizeof renice, cpuset, sizeof cpuset);
        CHECK(rc == 0, "Zigbee guard-before-zgateway ordering exits 0");
        if (rc >= 0) {
            CHECK(!strcmp(kills, "-TERM 103\n-KILL 103\n-TERM 101\n") && !renice[0] && !cpuset[0],
                  "Zigbee quiesce terminates guard_process.sh through SIGKILL before signalling zgateway");
        }
    }
    CHECK(run_contain_script(script, NULL, kills, sizeof kills, renice, sizeof renice, cpuset, sizeof cpuset) == 0 && !kills[0],
          "Zigbee native second quiesce is idempotent");
    // 3. Guard survives SIGKILL: must NOT signal zgateway or mosquitto; demotes 101 and exits 2.
    setup(); unlink(ZIGBEE_PROC "/stat");
    text(ZIGBEE_DIR "/zgateway", "bin", 0700); text(ZIGBEE_DIR "/guard_process.sh", "guard", 0600);
    text(ZIGBEE_DIR "/mosquitto", "broker", 0700);
    contain_proc("101", ZIGBEE_DIR "/zgateway", ZIGBEE_DIR "/zgateway", NULL, NULL);
    contain_proc("102", ZIGBEE_DIR "/mosquitto", ZIGBEE_DIR "/mosquitto", "-c", ZIGBEE_DIR "/mosquitto.conf");
    contain_proc("103", "/system/bin/sh", "sh", ZIGBEE_DIR "/guard_process.sh", NULL);
    {
        int rc = run_contain_script(script, "if [ \"$zpid\" = 103 ]; then continue; fi; ",
                                    kills, sizeof kills, renice, sizeof renice, cpuset, sizeof cpuset);
        CHECK(rc == 2, "Zigbee surviving guard exits 2 without signalling gateway or broker");
        if (rc >= 0) {
            CHECK(!strcmp(kills, "-TERM 103\n-KILL 103\n"),
                  "Zigbee surviving guard never signals zgateway or mosquitto");
            CHECK(!strcmp(renice, "19 -p 101\n") && !strcmp(cpuset, "101\n"),
                  "Zigbee surviving guard demotes live gateway via renice and cpuset");
        }
    }
    // 4. Replacement guard (107) appears as guard 103 exits: fresh scan withholds gateway/broker
    //    signals, demotes 101 via renice and cpuset, and exits 2.
    setup(); unlink(ZIGBEE_PROC "/stat");
    text(ZIGBEE_DIR "/zgateway", "bin", 0700); text(ZIGBEE_DIR "/guard_process.sh", "guard", 0600);
    text(ZIGBEE_DIR "/mosquitto", "broker", 0700);
    contain_proc("101", ZIGBEE_DIR "/zgateway", ZIGBEE_DIR "/zgateway", NULL, NULL);
    contain_proc("102", ZIGBEE_DIR "/mosquitto", ZIGBEE_DIR "/mosquitto", "-c", ZIGBEE_DIR "/mosquitto.conf");
    contain_proc("103", "/system/bin/sh", "sh", ZIGBEE_DIR "/guard_process.sh", NULL);
    {
        char hook[2048];
        snprintf(hook, sizeof hook,
                 "if [ \"$zpid\" = 103 ]; then "
                 "mkdir -p '%s/107'; ln -s '/system/bin/sh' '%s/107/exe'; "
                 "printf 'sh\\000%%s\\000' '%s/guard_process.sh' > '%s/107/cmdline'; fi; ",
                 ZIGBEE_PROC, ZIGBEE_PROC, ZIGBEE_DIR, ZIGBEE_PROC);
        CHECK(run_contain_script(script, hook, kills, sizeof kills, renice, sizeof renice, cpuset, sizeof cpuset) == 2 &&
              !strcmp(kills, "-TERM 103\n") &&
              !strcmp(renice, "19 -p 101\n") && !strcmp(cpuset, "101\n"),
              "Zigbee replacement guard withholds gateway/broker signals and demotes live gateway");
    }
    // 5. Gateway respawns as PID 104 (old PID 101 exits) during guard shutdown: post-guard scan
    //    discovers and stops 104 without signalling stale 101.
    setup(); unlink(ZIGBEE_PROC "/stat");
    text(ZIGBEE_DIR "/zgateway", "bin", 0700); text(ZIGBEE_DIR "/guard_process.sh", "guard", 0600);
    contain_proc("101", ZIGBEE_DIR "/zgateway", ZIGBEE_DIR "/zgateway", NULL, NULL);
    contain_proc("103", "/system/bin/sh", "sh", ZIGBEE_DIR "/guard_process.sh", NULL);
    {
        char hook[2048];
        snprintf(hook, sizeof hook,
                 "if [ \"$zpid\" = 103 ]; then "
                 "rm -f '%s/101/exe' '%s/101/cmdline'; rmdir '%s/101'; "
                 "mkdir -p '%s/104'; ln -s '%s/zgateway' '%s/104/exe'; "
                 "printf '%%s\\000' '%s/zgateway' > '%s/104/cmdline'; fi; ",
                 ZIGBEE_PROC, ZIGBEE_PROC, ZIGBEE_PROC,
                 ZIGBEE_PROC, ZIGBEE_DIR, ZIGBEE_PROC, ZIGBEE_DIR, ZIGBEE_PROC);
        CHECK(run_contain_script(script, hook, kills, sizeof kills, renice, sizeof renice, cpuset, sizeof cpuset) == 0 &&
              !strcmp(kills, "-TERM 103\n-TERM 104\n") && !renice[0] && !cpuset[0],
              "Zigbee post-guard discovery stops respawned zgateway without signalling stale PID");
    }
    // 6. Sonoff 4.0.12+ (guard_process.sh absent): preserves guardless stop and repeats idempotently.
    setup(); unlink(ZIGBEE_PROC "/stat");
    text(ZIGBEE_DIR "/run.sh", "run", 0600); text(ZIGBEE_DIR "/zgateway", "bin", 0700);
    text(ZIGBEE_DIR "/mosquitto", "broker", 0700);
    contain_proc("101", ZIGBEE_DIR "/zgateway", ZIGBEE_DIR "/zgateway", NULL, NULL);
    contain_proc("102", ZIGBEE_DIR "/mosquitto", ZIGBEE_DIR "/mosquitto", "-c", ZIGBEE_DIR "/mosquitto.conf");
    CHECK(run_contain_script(script, NULL, kills, sizeof kills, renice, sizeof renice, cpuset, sizeof cpuset) == 0 &&
          !strcmp(kills, "-TERM 101 102\n") && !renice[0] && !cpuset[0],
          "Zigbee 4.x first quiesce preserves guardless behaviour");
    CHECK(run_contain_script(script, NULL, kills, sizeof kills, renice, sizeof renice, cpuset, sizeof cpuset) == 0 && !kills[0],
          "Zigbee 4.x second quiesce without guard_process.sh is idempotent");
    // 7. Sonoff 1.5.0-3.0.0 native when guard_process.sh is not running: stops zgateway cleanly.
    setup(); unlink(ZIGBEE_PROC "/stat");
    text(ZIGBEE_DIR "/zgateway", "bin", 0700); text(ZIGBEE_DIR "/guard_process.sh", "guard", 0600);
    contain_proc("101", ZIGBEE_DIR "/zgateway", ZIGBEE_DIR "/zgateway", NULL, NULL);
    CHECK(run_contain_script(script, NULL, kills, sizeof kills, renice, sizeof renice, cpuset, sizeof cpuset) == 0 &&
          !strcmp(kills, "-TERM 101\n") && !renice[0] && !cpuset[0],
          "Zigbee native quiesce without live guard_process.sh stops zgateway");
    // 8. Short argv[0]=="zgateway" with verified exe is detected, and a respawned zgateway after
    //    stop $rest is caught by the final /proc scan (demoted + exit 2, never falsely OK).
    setup(); unlink(ZIGBEE_PROC "/stat");
    text(ZIGBEE_DIR "/run.sh", "run", 0600); text(ZIGBEE_DIR "/zgateway", "bin", 0700);
    text(ZIGBEE_DIR "/mosquitto", "broker", 0700);
    contain_proc("201", ZIGBEE_DIR "/zgateway", "zgateway", NULL, NULL);
    {
        char hook[2048];
        snprintf(hook, sizeof hook,
                 "if [ \"$zpid\" = 201 ]; then "
                 "mkdir -p '%s/209'; ln -s '%s/zgateway' '%s/209/exe'; "
                 "printf 'zgateway\\000' > '%s/209/cmdline'; fi; ",
                 ZIGBEE_PROC, ZIGBEE_DIR, ZIGBEE_PROC, ZIGBEE_PROC);
        CHECK(run_contain_script(script, hook, kills, sizeof kills, renice, sizeof renice, cpuset, sizeof cpuset) == 2 &&
              !strcmp(kills, "-TERM 201\n") &&
              !strcmp(renice, "19 -p 209\n") && !strcmp(cpuset, "209\n"),
              "Zigbee contain detects argv0=zgateway and demotes a respawned gateway caught by final scan");
    }
    // 9. Sonoff 4.x / Gen 2 Termux bridge-cube (no /vendor/bin/siliconlabs_host): bounded
    //    stop_pkg() force-stops com.eWeLinkControlPanel, com.termux.boot, com.termux via
    //    /system/bin/am BEFORE signalling allowlisted bridge-cube node and Termux mosquitto;
    //    any force-stop failure or timeout fails closed with ERR without signalling processes.
    {
        char bc_path[600], node_exe[600], mosq_exe[600], mosq_cfg[600];
        snprintf(bc_path, sizeof bc_path, "%s/termux-usr/z2m/bridge-cube/dist/index.js", ZIGBEE_TEST_ROOT);
        snprintf(node_exe, sizeof node_exe, "%s/termux-usr/bin/node", ZIGBEE_TEST_ROOT);
        snprintf(mosq_exe, sizeof mosq_exe, "%s/termux-usr/bin/mosquitto", ZIGBEE_TEST_ROOT);
        snprintf(mosq_cfg, sizeof mosq_cfg, "%s/termux-usr/etc/mosquitto/mosquitto.conf", ZIGBEE_TEST_ROOT);
        setup(); unlink(ZIGBEE_PROC "/stat");
        mkdir(ZIGBEE_TEST_ROOT "/termux-usr", 0700);
        mkdir(ZIGBEE_TEST_ROOT "/termux-usr/z2m", 0700);
        mkdir(ZIGBEE_TEST_ROOT "/termux-usr/z2m/bridge-cube", 0700);
        mkdir(ZIGBEE_TEST_ROOT "/termux-usr/z2m/bridge-cube/dist", 0700);
        text(ZIGBEE_TEST_ROOT "/termux_backup.tar.gz", "tar", 0600);
        text(bc_path, "bridge", 0600);

        const char *const stop_ewelink[] = { "am", "force-stop", "com.eWeLinkControlPanel", NULL };
        const char *const stop_boot[] = { "am", "force-stop", "com.termux.boot", NULL };
        const char *const stop_termux[] = { "am", "force-stop", "com.termux", NULL };
        sysexec_stub_set_deadline_elapsed(2000);
        command("ZIGBEECONTAIN", out, sizeof out);
        CHECK(!strcmp(out, "OK\n"), "Zigbee 4.x/Gen 2 Termux ZIGBEECONTAIN returns OK when bounded stop_pkg succeeds");
        CHECK(sysexec_stub_count_argv("/system/bin/am", stop_ewelink, 1) == 1 &&
              sysexec_stub_count_argv("/system/bin/am", stop_boot, 1) == 1 &&
              sysexec_stub_count_argv("/system/bin/am", stop_termux, 1) == 1,
              "Zigbee 4.x/Gen 2 Termux quiesce force-stops eWeLinkControlPanel, termux.boot, and termux via bounded stop_pkg");
        CHECK(sysexec_stub_count_deadline_calls() == 4 &&
              sysexec_stub_deadline_ms(0) == 8500 &&
              sysexec_stub_deadline_ms(1) == 6500 &&
              sysexec_stub_deadline_ms(2) == 4500 &&
              sysexec_stub_deadline_ms(3) == 2500,
              "Zigbee 4.x/Gen 2 Termux force-stops and shell pass share one 8500ms budget below the 10s client timeout");

        // Budget exhaustion during force-stops must fail closed without starting the next stop or shell script.
        sysexec_stub_reset();
        sysexec_stub_set_deadline_elapsed(8500);
        command("ZIGBEECONTAIN", out, sizeof out);
        CHECK(!strcmp(out, "ERR\n") && sysexec_stub_count_deadline_calls() == 1 &&
              sysexec_stub_count_argv("/system/bin/am", stop_boot, 1) == 0 &&
              sysexec_stub_count_run("d=/vendor/bin/siliconlabs_host") == 0,
              "Zigbee 4.x/Gen 2 Termux quiesce fails closed when shared 8500ms budget is exhausted");

        // Budget exhaustion right after the third force-stop must fail closed without starting the shell pass.
        sysexec_stub_reset();
        sysexec_stub_set_deadline_elapsed(3000);
        command("ZIGBEECONTAIN", out, sizeof out);
        CHECK(!strcmp(out, "ERR\n") && sysexec_stub_count_deadline_calls() == 3 &&
              sysexec_stub_count_run("d=/vendor/bin/siliconlabs_host") == 0,
              "Zigbee 4.x/Gen 2 Termux quiesce skips shell pass when force-stops exhaust remaining budget");

        // Shell pass deadline expiry must fail closed with ERR.
        sysexec_stub_reset();
        sysexec_stub_timeout_run("d=/vendor/bin/siliconlabs_host");
        command("ZIGBEECONTAIN", out, sizeof out);
        CHECK(!strcmp(out, "ERR\n"),
              "Zigbee containment shell pass timeout fails closed with ERR");

        // Watchdog force-stop failure or timeout must fail closed with ERR without running the shell script.
        sysexec_stub_reset();
        sysexec_stub_fail_run("com.eWeLinkControlPanel", 1 << 8);
        command("ZIGBEECONTAIN", out, sizeof out);
        CHECK(!strcmp(out, "ERR\n") && sysexec_stub_count_argv("/system/bin/am", stop_boot, 1) == 0 &&
              sysexec_stub_count_run("d=/vendor/bin/siliconlabs_host") == 0,
              "Zigbee 4.x/Gen 2 Termux quiesce fails closed when eWeLinkControlPanel force-stop fails");
        sysexec_stub_reset();
        sysexec_stub_timeout_run("com.termux.boot");
        command("ZIGBEECONTAIN", out, sizeof out);
        CHECK(!strcmp(out, "ERR\n") && sysexec_stub_count_argv("/system/bin/am", stop_termux, 1) == 0 &&
              sysexec_stub_count_run("d=/vendor/bin/siliconlabs_host") == 0,
              "Zigbee 4.x/Gen 2 Termux quiesce fails closed when termux.boot force-stop times out");

        contain_proc("301", node_exe, node_exe, bc_path, NULL);
        contain_proc("302", mosq_exe, mosq_exe, "-c", mosq_cfg);
        contain_proc("303", node_exe, node_exe, "/tmp/user-script.js", NULL);
        int rc = run_contain_script(script, NULL, kills, sizeof kills, renice, sizeof renice, cpuset, sizeof cpuset);
        CHECK(rc == 0, "Zigbee 4.x/Gen 2 Termux bridge-cube quiesce exits 0");
        CHECK(!strcmp(kills, "-TERM 301 302\n") && !renice[0] && !cpuset[0],
              "Zigbee 4.x/Gen 2 Termux quiesce kills bridge-cube and Termux mosquitto only");
        // 10. Third-party Termux (no /vendor/termux_backup.tar.gz): refuses with exit 3 and runs zero am/kill.
        unlink(ZIGBEE_TEST_ROOT "/termux_backup.tar.gz");
        sysexec_stub_reset();
        command("ZIGBEECONTAIN", out, sizeof out);
        CHECK(sysexec_stub_count_argv_calls() == 0,
              "Zigbee third-party Termux without vendor backup marker never invokes am force-stop");
        rc = run_contain_script(script, NULL, kills, sizeof kills, renice, sizeof renice, cpuset, sizeof cpuset);
        CHECK(rc == 3 && !kills[0],
              "Zigbee third-party Termux without vendor backup marker fails closed with exit 3");

        // 11. Tuya TPA10 EFR32 quiesce: regular /sys/class/gpio/zigbee_rst/value admits bounded
        //     force-stops of com.smartos.xinch.hardware and com.tuya.devicetest without running
        //     the Sonoff shell pass or touching GPIO sysfs; symlinked marker is refused.
        setup(); unlink(ZIGBEE_PROC "/stat");
        mkdir(ZIGBEE_TEST_ROOT "/gpio", 0700);
        mkdir(ZIGBEE_TEST_ROOT "/gpio/zigbee_rst", 0700);
        text(ZIGBEE_TPA10_RST, "1\n", 0600);
        const char *const stop_xinch[] = { "am", "force-stop", "com.smartos.xinch.hardware", NULL };
        const char *const stop_devtest[] = { "am", "force-stop", "com.tuya.devicetest", NULL };
        sysexec_stub_set_deadline_elapsed(3000);
        command("ZIGBEECONTAIN", out, sizeof out);
        CHECK(!strcmp(out, "OK\n") &&
              sysexec_stub_count_argv("/system/bin/am", stop_xinch, 1) == 1 &&
              sysexec_stub_count_argv("/system/bin/am", stop_devtest, 1) == 1 &&
              sysexec_stub_count_deadline_calls() == 2 &&
              sysexec_stub_deadline_ms(0) == 8500 &&
              sysexec_stub_deadline_ms(1) == 5500 &&
              sysexec_stub_count_run("d=/vendor/bin/siliconlabs_host") == 0,
              "Zigbee TPA10 quiesce force-stops xinch.hardware and devicetest under shared 8500ms budget without shell pass");

        sysexec_stub_reset();
        sysexec_stub_fail_run("com.smartos.xinch.hardware", 1 << 8);
        command("ZIGBEECONTAIN", out, sizeof out);
        CHECK(!strcmp(out, "ERR\n") && sysexec_stub_count_argv("/system/bin/am", stop_devtest, 1) == 0,
              "Zigbee TPA10 quiesce fails closed when xinch.hardware force-stop fails");

        sysexec_stub_reset();
        sysexec_stub_timeout_run("com.tuya.devicetest");
        command("ZIGBEECONTAIN", out, sizeof out);
        CHECK(!strcmp(out, "ERR\n"),
              "Zigbee TPA10 quiesce fails closed when devicetest force-stop times out");

        sysexec_stub_reset();
        sysexec_stub_set_deadline_elapsed(8500);
        command("ZIGBEECONTAIN", out, sizeof out);
        CHECK(!strcmp(out, "ERR\n") && sysexec_stub_count_deadline_calls() == 1 &&
              sysexec_stub_count_argv("/system/bin/am", stop_devtest, 1) == 0,
              "Zigbee TPA10 quiesce fails closed when shared 8500ms budget is exhausted");

        unlink(ZIGBEE_TPA10_RST);
        text(ZIGBEE_TEST_ROOT "/gpio/target", "1\n", 0600);
        CHECK(symlink(ZIGBEE_TEST_ROOT "/gpio/target", ZIGBEE_TPA10_RST) == 0, "TPA10 symlink fixture created");
        sysexec_stub_reset();
        command("ZIGBEECONTAIN", out, sizeof out);
        CHECK(sysexec_stub_count_argv_calls() == 0,
              "Zigbee TPA10 refuses symlinked zigbee_rst marker with zero am force-stop calls");
    }
}
static void diagnostic(void) {
    setup();
    layout();
    process(71, 0, 100);
    char out[10000];
    command("ZIGBEEPROBE", out, sizeof out);
    CHECK(!strcmp(out, "ZIGBEEPROBE 1 OK\n"), "Zigbee probe accepts a complete health observation");
    command_as("ZIGBEEPROBE", out, sizeof out, HELPER_CALLER_SUCCESSOR);
    CHECK(!strcmp(out, "ERR\n"), "Zigbee probe is root only");
    command("ZIGBEEPROBE /proc", out, sizeof out);
    CHECK(!strcmp(out, "ERR\n"), "Zigbee probe rejects caller paths");

    char oversized[4097];
    memset(oversized, 'x', sizeof oversized);
    oversized[sizeof oversized - 1] = 0;
    bytes(ZIGBEE_PROC "/71/cmdline", oversized, sizeof oversized, 0600);
    command("ZIGBEEPROBE", out, sizeof out);
    CHECK(!strcmp(out, "ZIGBEEPROBE 1 CMDLINE_LIMIT\n"), "Zigbee probe explains oversized cmdline");
    command("ZIGBEEHEALTH", out, sizeof out);
    CHECK(!strcmp(out, "ERR\n"), "Zigbee health still fails closed on oversized cmdline");

    setup();
    layout();
    text(ZIGBEE_PROC "/stat", "cpu malformed\n", 0600);
    command("ZIGBEEPROBE", out, sizeof out);
    CHECK(!strcmp(out, "ZIGBEEPROBE 1 CPU_TOTAL\n"), "Zigbee probe distinguishes invalid CPU data");
    CHECK(sysexec_stub_count_run("") == 0 && sysexec_stub_count_argv_calls() == 0,
        "Zigbee probe never executes subprocesses");
}
struct lock_holder_args {
    int ready_fd;
    unsigned hold_ms;
};
static void *hold_supervision_lock(void *raw) {
    struct lock_holder_args *a = raw;
    unsigned budget = 8500;
    char token = 'F';
    if (zigbee_supervisor_containment_begin(&budget)) {
        token = 'L';
        if (write(a->ready_fd, &token, 1) == 1) {
            struct timespec req = { .tv_sec = a->hold_ms / 1000, .tv_nsec = (long)(a->hold_ms % 1000) * 1000000L };
            while (nanosleep(&req, &req) < 0 && errno == EINTR) {}
        }
        zigbee_supervisor_containment_end();
    } else {
        ssize_t ignored = write(a->ready_fd, &token, 1);
        (void)ignored;
    }
    return NULL;
}
static void contain_serializes_behind_supervision_lock(void) {
    setup();
    int sync_pipe[2];
    CHECK(pipe(sync_pipe) == 0, "Zigbee containment lock-serialization pipe created");
    struct lock_holder_args args = { .ready_fd = sync_pipe[1], .hold_ms = 80 };
    pthread_t holder;
    CHECK(pthread_create(&holder, NULL, hold_supervision_lock, &args) == 0,
          "Zigbee containment lock-holder thread created");
    char token = 0;
    CHECK(read(sync_pipe[0], &token, 1) == 1 && token == 'L',
          "Zigbee lock holder acquired request_lock before containment");
    char out[64];
    command("ZIGBEECONTAIN", out, sizeof out);
    CHECK(pthread_join(holder, NULL) == 0, "Zigbee containment lock-holder thread joined");
    close(sync_pipe[0]);
    close(sync_pipe[1]);
    CHECK(!strcmp(out, "OK\n"),
          "Zigbee containment serializes behind an in-flight supervision lock within budget");
    CHECK(sysexec_stub_count_deadline_calls() == 1 &&
          sysexec_stub_deadline_ms(0) < 8500 && sysexec_stub_deadline_ms(0) >= 6000,
          "Zigbee containment deducts lock wait time from its shared 8500ms budget");
}
int main(void) { admission_and_absence();identities();failures_remain_unknown();process_bounds();bounds_and_network();zygote_padding();diagnostic();crashes();roles();contain_layouts_ordering_and_idempotence();contain_serializes_behind_supervision_lock();clean();if(failures)return 1;puts("ZIGBEE BOUNDARY OK");return 0; }
