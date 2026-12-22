/*
 * jvmos /init — PID 1 for a single-JVM VM (form A).
 *
 * Responsibilities, and nothing more:
 *   1. mount proc, sys, devtmpfs, tmpfs
 *   2. bring up lo and eth0 with a static address (QEMU user-net defaults)
 *   3. start the JVM with the argfile /app/jvm.args
 *   4. reap zombies; when the JVM exits, power off the VM
 *
 * Build: gcc -static -O2 -Wall -o init init.c
 */
#define _GNU_SOURCE
#include <arpa/inet.h>
#include <errno.h>
#include <fcntl.h>
#include <net/if.h>
#include <net/route.h>
#include <netinet/in.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/ioctl.h>
#include <sys/mount.h>
#include <sys/reboot.h>
#include <sys/socket.h>
#include <sys/stat.h>
#include <sys/wait.h>
#include <time.h>
#include <unistd.h>

#define IP_ADDR "10.0.2.15"
#define IP_MASK "255.255.255.0"
#define IP_GW   "10.0.2.2"
#define JAVA    "/opt/jre/bin/java"
#define ARGFILE "@/app/jvm.args"
#define SYSDISK "/dev/vda"

static double uptime(void) {
    struct timespec ts;
    clock_gettime(CLOCK_BOOTTIME, &ts);
    return ts.tv_sec + ts.tv_nsec / 1e9;
}

#define LOG(fmt, ...) fprintf(stderr, "[init %8.3f] " fmt "\n", uptime(), ##__VA_ARGS__)

static void mnt(const char *src, const char *dst, const char *type, unsigned long fl, const char *opt) {
    mkdir(dst, 0755);
    if (mount(src, dst, type, fl, opt) && errno != EBUSY)
        LOG("mount %s on %s failed: %s", type, dst, strerror(errno));
}

static void set_addr(int s, const char *ifn, unsigned long req, const char *addr) {
    struct ifreq ifr = {0};
    struct sockaddr_in *sa = (struct sockaddr_in *)&ifr.ifr_addr;
    strncpy(ifr.ifr_name, ifn, IFNAMSIZ - 1);
    sa->sin_family = AF_INET;
    inet_pton(AF_INET, addr, &sa->sin_addr);
    if (ioctl(s, req, &ifr)) LOG("%s addr ioctl failed: %s", ifn, strerror(errno));
}

static int if_up(int s, const char *ifn) {
    struct ifreq ifr = {0};
    strncpy(ifr.ifr_name, ifn, IFNAMSIZ - 1);
    if (ioctl(s, SIOCGIFFLAGS, &ifr)) return -1;
    ifr.ifr_flags |= IFF_UP | IFF_RUNNING;
    return ioctl(s, SIOCSIFFLAGS, &ifr);
}

static void net_setup(void) {
    int s = socket(AF_INET, SOCK_DGRAM, 0);
    if (s < 0) { LOG("socket: %s", strerror(errno)); return; }
    if_up(s, "lo");
    if (if_up(s, "eth0")) { LOG("no eth0, network disabled"); close(s); return; }
    set_addr(s, "eth0", SIOCSIFADDR, IP_ADDR);
    set_addr(s, "eth0", SIOCSIFNETMASK, IP_MASK);

    struct rtentry rt = {0};
    struct sockaddr_in *gw = (struct sockaddr_in *)&rt.rt_gateway;
    struct sockaddr_in *dst = (struct sockaddr_in *)&rt.rt_dst;
    struct sockaddr_in *msk = (struct sockaddr_in *)&rt.rt_genmask;
    gw->sin_family = dst->sin_family = msk->sin_family = AF_INET;
    inet_pton(AF_INET, IP_GW, &gw->sin_addr);
    rt.rt_flags = RTF_UP | RTF_GATEWAY;
    if (ioctl(s, SIOCADDRT, &rt) && errno != EEXIST) LOG("default route: %s", strerror(errno));
    close(s);
    LOG("eth0 %s gw %s", IP_ADDR, IP_GW);
}

int main(void) {
    if (getpid() != 1) { fprintf(stderr, "must run as PID 1\n"); return 1; }

    /* If a read-only system image is attached as the first virtio-blk disk, it becomes "/".
     * Otherwise everything is expected inside the initramfs (step-1 layout). */
    mnt("devtmpfs", "/dev", "devtmpfs", MS_NOSUID, "mode=0755");
    struct stat sb;
    if (stat(SYSDISK, &sb) == 0) {
        mkdir("/sysroot", 0755);
        if (mount(SYSDISK, "/sysroot", "erofs", MS_RDONLY | MS_NODEV, NULL) == 0) {
            mount("/dev", "/sysroot/dev", NULL, MS_MOVE, NULL);
            if (chdir("/sysroot") || mount(".", "/", NULL, MS_MOVE, NULL) || chroot("."))
                LOG("switch to %s failed: %s", SYSDISK, strerror(errno));
            else if (chdir("/") == 0)
                LOG("root is %s (erofs, read-only)", SYSDISK);
        } else {
            LOG("mount %s: %s, staying on initramfs", SYSDISK, strerror(errno));
        }
    }

    mnt("proc", "/proc", "proc", MS_NOSUID | MS_NODEV | MS_NOEXEC, NULL);
    mnt("sysfs", "/sys", "sysfs", MS_NOSUID | MS_NODEV | MS_NOEXEC, NULL);
    mnt("tmpfs", "/tmp", "tmpfs", MS_NOSUID | MS_NODEV, "mode=1777");
    if (sethostname("jvmos", 5)) LOG("sethostname: %s", strerror(errno));
    LOG("filesystems mounted");

    net_setup();

    pid_t jvm = fork();
    if (jvm == 0) {
        /* JVM options: kernel cmdline "jvmos.jopts=-XX:+UseZGC,-Xmx600m" (comma separated),
         * placed before the argfile; default "-XX:+UseSerialGC,-Xmx128m". */
        static char cmdline[4096], *argv[64];
        int argc = 0;
        argv[argc++] = JAVA;
        char *jopts = NULL;
        int fd = open("/proc/cmdline", O_RDONLY);
        if (fd >= 0) {
            ssize_t n = read(fd, cmdline, sizeof cmdline - 1);
            close(fd);
            if (n > 0) {
                cmdline[n] = 0;
                for (char *t = strtok(cmdline, " \n"); t; t = strtok(NULL, " \n"))
                    if (!strncmp(t, "jvmos.jopts=", 12)) jopts = t + 12;
            }
        }
        static char defaults[] = "-XX:+UseSerialGC,-Xmx128m";
        if (!jopts) jopts = defaults;
        for (char *o = strtok(jopts, ","); o && argc < 60; o = strtok(NULL, ","))
            argv[argc++] = o;
        argv[argc++] = ARGFILE;
        argv[argc] = NULL;
        char *envp[] = {"PATH=/opt/jre/bin", "HOME=/tmp", "LANG=C.UTF-8", "TZ=UTC", NULL};
        if (chdir("/app")) _exit(126);
        execve(JAVA, argv, envp);
        LOG("execve %s: %s", JAVA, strerror(errno));
        _exit(127);
    }
    LOG("jvm started, pid %d", jvm);

    /* PID 1 duty: reap everything; stop when the JVM is gone. */
    for (;;) {
        int st;
        pid_t p = wait(&st);
        if (p < 0 && errno == ECHILD) break;
        if (p == jvm) {
            LOG("jvm exited (%s %d)", WIFEXITED(st) ? "code" : "signal",
                WIFEXITED(st) ? WEXITSTATUS(st) : WTERMSIG(st));
            break;
        }
    }
    sync();
    /* No ACPI on microvm, so power-off is unavailable. A reboot exits QEMU because it
     * runs with -no-reboot; this works on both microvm and q35. */
    LOG("shutting down");
    reboot(RB_AUTOBOOT);
    return 0;
}
