/* jkern: form B -- the JVM runs in ring 0 of the VM; Linux is linked in as a library (LKL)
 * and provides virtio drivers, ext4 and TCP/IP. This file boots the platform layer. */
#include "kernel.h"
#include "lklnr.h"
#include "fs.h"

static char cmdline[2048];
static char devices[1024];
static char *argv[64], *envp[96];
static int argc, envc;
static char ipaddr[32] = "", netmask[32] = "255.255.255.0", gateway[32] = "";
static int show_stats;
extern void syscall_trace(int on);
extern void syscall_stats(void);

void enable_cpu_features(void)
{
	u64 cr4;
	__asm__ volatile("mov %%cr4,%0" : "=r"(cr4));
	cr4 |= (1 << 9) | (1 << 10) | (1 << 18) | (1 << 16) | (1 << 7); /* OSFXSR OSXMMEXCPT OSXSAVE FSGSBASE PGE */
	__asm__ volatile("mov %0,%%cr4" ::"r"(cr4));
	u64 cr0;
	__asm__ volatile("mov %%cr0,%0" : "=r"(cr0));
	cr0 &= ~((1UL << 2) | (1UL << 3)); /* EM TS */
	cr0 |= (1UL << 1) | (1UL << 5);    /* MP NE */
	__asm__ volatile("mov %0,%%cr0" ::"r"(cr0));
	/* PAT entry 4 (unused by any mapping at boot) = write-combining, on every CPU: for the frame buffer */
	wrmsr(0x277, (rdmsr(0x277) & ~(0xffUL << 32)) | (1UL << 32));
}

static void parse_cmdline(void)
{
	/* "jk.key=value ... -- /path/prog args ... [virtio_mmio.device=...]" */
	static char buf[2048];
	strcpy(buf, cmdline);
	char *p = buf;
	bool in_args = false;
	envp[envc++] = "PATH=/jre/bin:/bin";
	envp[envc++] = "HOME=/";
	envp[envc++] = "LANG=C.UTF-8";
	while (*p) {
		while (*p == ' ') p++;
		if (!*p) break;
		char *tok = p;
		while (*p && *p != ' ') p++;
		if (*p) *p++ = 0;
		if (!strncmp(tok, "virtio_mmio.device=", 19)) {
			size_t l = strlen(devices);
			snprintf(devices + l, sizeof devices - l, "%s ", tok);
			continue;
		}
		if (in_args) { if (argc < 63) argv[argc++] = tok; continue; }
		if (!strcmp(tok, "--")) { in_args = true; continue; }
		if (!strncmp(tok, "jk.ip=", 6)) strcpy(ipaddr, tok + 6);
		else if (!strncmp(tok, "jk.mask=", 8)) strcpy(netmask, tok + 8);
		else if (!strncmp(tok, "jk.gw=", 6)) strcpy(gateway, tok + 6);
		else if (!strncmp(tok, "jk.ncpu=", 8)) smp_ncpu = strtol(tok + 8, NULL, 10);
		else if (!strncmp(tok, "jk.verbose=", 11)) verbose = strtol(tok + 11, NULL, 10);
		else if (!strncmp(tok, "jk.trace=", 9)) syscall_trace(strtol(tok + 9, NULL, 10));
		else if (!strncmp(tok, "jk.stats=", 9)) { show_stats = strtol(tok + 9, NULL, 10); { extern volatile int bkl_prof; bkl_prof = show_stats >= 3; } }
		else if (!strncmp(tok, "jk.root=", 8)) { extern bool root_nvme; root_nvme = !strncmp(tok + 8, "nvme", 4); }
		else if (!strncmp(tok, "jk.reboot=", 10)) { extern bool reboot_on_failure; reboot_on_failure = strtol(tok + 10, NULL, 10) != 0; }
		else if (!strncmp(tok, "jk.data=", 8)) { extern bool data_nvme; data_nvme = !strncmp(tok + 8, "nvme", 4); }
		else if (!strncmp(tok, "jk.app=", 7)) { extern bool app_nvme; app_nvme = !strncmp(tok + 7, "nvme", 4); }
		else if (!strncmp(tok, "jk.nolkl=", 9)) { extern bool nolkl; nolkl = strtol(tok + 9, NULL, 10) != 0; }
		else if (!strncmp(tok, "jk.virtio_irq_base=", 19)) { extern int virtio_irq_base; virtio_irq_base = strtol(tok + 19, NULL, 10); }
		else if (!strncmp(tok, "jk.steal=", 9)) { extern u64 steal_ns; steal_ns = strtol(tok + 9, NULL, 10) * 1000; }
		else if (!strncmp(tok, "jk.idlepoll=", 12)) { extern u64 idle_poll_ns; extern int idle_poll_set; idle_poll_ns = strtol(tok + 12, NULL, 10) * 1000; idle_poll_set = 1; }
		else if (!strncmp(tok, "jk.lklmem=", 10)) { extern int lkl_mem_mb; lkl_mem_mb = strtol(tok + 10, NULL, 10); }
		else if (!strncmp(tok, "jk.lkllog=", 10)) { extern int lkl_loglevel; lkl_loglevel = strtol(tok + 10, NULL, 10); }
		else if (!strncmp(tok, "jk.sigtrace=", 12)) { extern int sig_trace; sig_trace = strtol(tok + 12, NULL, 10); }
		else if (!strncmp(tok, "jk.slice=", 9)) { extern u64 timeslice_ns; timeslice_ns = strtol(tok + 9, NULL, 10) * 1000; }
		else if (!strncmp(tok, "jk.irqwd=", 9)) { extern u64 irq_watchdog_ns; irq_watchdog_ns = strtol(tok + 9, NULL, 10) * 1000; }
		else if (!strncmp(tok, "jk.javadev=", 11)) { extern u64 java_dev_base; java_dev_base = !strncmp(tok + 11, "net", 3) ? 1 : (u64)strtol(tok + 11, NULL, 16); }
		else if (!strncmp(tok, "jk.env=", 7)) { if (envc < 63) envp[envc++] = tok + 7; }
	}
	argv[argc] = NULL; envp[envc] = NULL;
}

/* What the application disk says about starting Java: /deploy/jkern.conf holds options and properties (a java argument file),
 * /deploy/env lines NAME=value for the environment (secrets go there: unlike the command line they are not printed). */
static bool has(const u8 *buf, size_t len, const char *what)
{
	size_t n = strlen(what);
	for (size_t i = 0; i + n <= len; i++) if (!memcmp(buf + i, what, n)) return true;
	return false;
}
static void argv_insert(int at, char *s)
{
	if (argc >= 63) return;
	for (int i = argc; i > at; i--) argv[i] = argv[i - 1];
	argv[at] = s; argc++; argv[argc] = NULL;
}
static void deployment(void)
{
	u8 *buf;
	size_t len;
	int m = 0;
	while (m < argc && strcmp(argv[m], "-m")) m++;
	if (m < argc && fs_read_all("/deploy/jkern.conf", &buf, &len) >= 0) {
		argv_insert(m, "@/deploy/jkern.conf"); /* before -m: it overrides what was said before */
		/* another Java agent opens sockets before main: the network has to be up first (jkern.kernel.NetAgent) */
		if (has(buf, len, "-javaagent:") && argc > 1) argv_insert(1 + (argv[1] && strstr(argv[0], "ld-linux") ? 1 : 0), "-javaagent:/formc/jkern-net.jar");
		kfree(buf);
	}
	if (fs_read_all("/deploy/env", &buf, &len) >= 0) {
		char *text = kmalloc(len + 1); /* stays: envp points into it */
		memcpy(text, buf, len); text[len] = 0;
		kfree(buf);
		for (char *p = text; *p;) {
			char *line = p;
			while (*p && *p != '\n') p++;
			char *end = p;
			if (*p) p++;
			while (end > line && end[-1] == '\r') end--;
			*end = 0;
			if (*line && *line != '#' && strchr(line, '=') && envc < 95) envp[envc++] = line;
		}
		envp[envc] = NULL;
	}
}

static u32 parse_ip(const char *s)
{
	u32 v = 0;
	for (int i = 0; i < 4; i++) { v |= (u32)strtol(s, (char **)&s, 10) << (8 * i); if (*s == '.') s++; }
	return v; /* network byte order in memory */
}

struct ifreq { char name[16]; union { struct { u16 family, port; u32 addr; u8 zero[8]; } sin; short flags; int ivalue; u8 pad[24]; } u; };

static void net_up(const char *ifname, const char *ip, const char *mask)
{
	long s = lkl_sys(LNR_socket, 2, 2, 0, 0, 0, 0);
	if (s < 0) { kprintf("jkern: socket: %ld\n", s); return; }
	struct ifreq ifr;
	memset(&ifr, 0, sizeof ifr); strcpy(ifr.name, ifname);
	if (ip) {
		ifr.u.sin.family = 2; ifr.u.sin.addr = parse_ip(ip);
		long r = lkl_sys(LNR_ioctl, s, 0x8916 /* SIOCSIFADDR */, (long)&ifr, 0, 0, 0);
		if (r < 0) kprintf("jkern: SIOCSIFADDR %s: %ld\n", ifname, r);
		memset(&ifr.u, 0, sizeof ifr.u);
		ifr.u.sin.family = 2; ifr.u.sin.addr = parse_ip(mask);
		lkl_sys(LNR_ioctl, s, 0x891c /* SIOCSIFNETMASK */, (long)&ifr, 0, 0, 0);
	}
	memset(&ifr.u, 0, sizeof ifr.u);
	lkl_sys(LNR_ioctl, s, 0x8913 /* SIOCGIFFLAGS */, (long)&ifr, 0, 0, 0);
	ifr.u.flags |= 1 | 0x40; /* UP RUNNING */
	long r = lkl_sys(LNR_ioctl, s, 0x8914 /* SIOCSIFFLAGS */, (long)&ifr, 0, 0, 0);
	if (r < 0) kprintf("jkern: SIOCSIFFLAGS %s: %ld\n", ifname, r);
	lkl_sys(LNR_close, s, 0, 0, 0, 0, 0);
}

static void mount_root(void)
{
	long r;
	lkl_sys(LNR_mkdirat, -100, (long)"/sys", 0755, 0, 0, 0);
	r = lkl_sys(LNR_mount, (long)"sysfs", (long)"/sys", (long)"sysfs", 0, 0, 0);
	if (r < 0) panic("mount sysfs: %ld", r);
	char devno[32] = { 0 };
	long fd = lkl_sys(LNR_openat, -100, (long)"/sys/block/vda/dev", 0, 0, 0, 0);
	if (fd < 0) panic("no virtio-blk disk (vda): %ld", fd);
	lkl_sys(LNR_read, fd, (long)devno, sizeof devno - 1, 0, 0, 0);
	lkl_sys(LNR_close, fd, 0, 0, 0, 0, 0);
	char *colon;
	long major = strtol(devno, &colon, 10), minor = strtol(colon + 1, NULL, 10);
	u32 dev = (minor & 0xff) | (major << 8) | ((minor & ~0xff) << 12);
	r = lkl_sys(LNR_mknodat, -100, (long)"/vda", 0060000 | 0600, dev, 0, 0);
	if (r < 0) panic("mknod vda: %ld", r);
	lkl_sys(LNR_mkdirat, -100, (long)"/root", 0755, 0, 0, 0);
	r = lkl_sys(LNR_mount, (long)"/vda", (long)"/root", (long)"ext4", 0, (long)"", 0);
	if (r < 0) panic("mount ext4: %ld", r);
	r = lkl_sys(LNR_chroot, (long)"/root", 0, 0, 0, 0, 0);
	if (r < 0) panic("chroot: %ld", r);
	lkl_sys(LNR_chdir, (long)"/", 0, 0, 0, 0, 0);
	/* fds 0,1,2 (console is intercepted in the syscall layer) */
	for (int i = 0; i < 3; i++) {
		long f = lkl_sys(LNR_openat, -100, (long)"/dev/null", 2, 0, 0, 0);
		if (f < 0) f = lkl_sys(LNR_openat, -100, (long)"/", 0, 0, 0, 0);
		if (f != i) kprintf("jkern: stdio fd %d -> %ld\n", i, f);
	}
	/* realtime clock */
	struct { s64 sec, nsec; } ts = { wall_ns() / 1000000000UL, wall_ns() % 1000000000UL };
	lkl_sys(LNR_clock_settime, 0, (long)&ts, 0, 0, 0, 0);
}

static void console_watch(void *arg);

void jk_shutdown(int code)
{
	sti();
	if (nolkl) { extern void fs_data_sync(void); fs_data_sync(); }
	if (!nolkl) {
		lkl_sys(LNR_sync, 0, 0, 0, 0, 0, 0);
		/* remount read-only so ext4 is clean (V5) */
		lkl_sys(LNR_mount, (long)"/vda", (long)"/", (long)"ext4", 0x21 /* MS_REMOUNT|MS_RDONLY */, (long)"", 0);
	}
	cli();
	if (show_stats) {
		extern volatile u64 stat_syscalls, stat_lkl_syscalls, stat_pf, stat_irqs, stat_switches;
		kprintf("jkern: uptime %lu ms, syscalls %lu (lkl %lu), page faults %lu, irqs %lu, switches %lu, resident %lu MiB, free %lu MiB\n",
			now_ns() / 1000000, stat_syscalls, stat_lkl_syscalls, stat_pf, stat_irqs, stat_switches,
			vm_resident_pages() * 4 / 1024, pmm_free_pages() * 4 / 1024);
		if (smp_ncpu > 1) {
			extern volatile u64 stat_bkl_acq, stat_bkl_cont, stat_bkl_spins, stat_ipis, stat_shootdowns;
			kprintf("jkern: smp: giant lock %lu acquisitions, %lu contended, %lu spins; %lu ipis, %lu shootdowns\n",
				stat_bkl_acq, stat_bkl_cont, stat_bkl_spins, stat_ipis, stat_shootdowns);
		}
		if (show_stats > 1) syscall_stats();
		if (nolkl) { extern void e4_stats(void); e4_stats(); }
	}
	kprintf("jkern: exit %d\n", code);
	poweroff(code);
}

void kmain(void *start_info)
{
	percpu_init_bsp();
	serial_init();
	{ extern u32 mb2_boot; extern void *mb2_start_info(const u8 *); if (mb2_boot) start_info = mb2_start_info(start_info); }
	struct { u32 magic, version, flags, nr_modules; u64 modlist, cmdline; } *si = start_info;
	if (si->magic != 0x336ec578) panic("bad PVH start info");
	if (si->cmdline) strcpy(cmdline, (char *)si->cmdline);
	{ /* a boot module is a root file system image held in memory */
		extern u64 ramroot_base, ramroot_size;
		if (si->nr_modules) { ramroot_base = ((u64 *)si->modlist)[0]; ramroot_size = ((u64 *)si->modlist)[1]; }
	}
	enable_cpu_features();
	pmm_init(start_info);
	fbcon_init();
	xsave_area_init(); /* allocates the FPU init template: needs the pmm */
	idt_init();
	{ /* ACPI, when the boot path gives us its root pointer: CPUs, PCI configuration space, the PM timer */
		extern void acpi_init(const u8 *);
		extern u64 acpi_ecam, pci_ecam;
		acpi_init((const u8 *)((u64 *)start_info)[4]);
		extern int acpi_ecam_buses, pci_buses;
		if (acpi_ecam) { pci_ecam = acpi_ecam; pci_buses = acpi_ecam_buses; }
		extern void iommu_init(bool test, bool keep);
		iommu_init(strstr(cmdline, "jk.iommu.test=1") != NULL, strstr(cmdline, "jk.iommu=keep") != NULL);
	}
	time_init();
	sched_init();
	lapic_init();
	syscall_init();
	parse_cmdline();
	{ /* SMP defaults: idle CPUs poll briefly instead of halting, and only take threads that have waited */
		extern u64 idle_poll_ns; extern int idle_poll_set;
		if (smp_ncpu > 1 && !idle_poll_set) idle_poll_ns = 2000000;
	}
	{
		extern int acpi_ncpu;
		if (smp_ncpu <= 0) smp_ncpu = acpi_ncpu > 0 ? MIN(acpi_ncpu, MAX_CPUS) : 1; /* jk.ncpu=0: all */
	}
	smp_boot();
	kprintf("jkern: form B platform layer, %lu MiB free, cmdline: %s\n", pmm_free_pages() * 4 / 1024, cmdline);
	u64 t0 = now_ns();
	if (nolkl) {
		fs_boot(devices);
	} else {
		lkl_boot(devices);
		u64 t1 = now_ns();
		mount_root();
		net_up("lo", "127.0.0.1", "255.0.0.0");
		if (ipaddr[0]) net_up("eth0", ipaddr, netmask);
		u64 t2 = now_ns();
		kprintf("jkern: lkl up in %lu ms, root mounted, net %s (+%lu ms)\n", (t1 - t0) / 1000000, ipaddr[0] ? ipaddr : "none", (t2 - t1) / 1000000);
	}
	if (nolkl) deployment();
	if (!argc) { kprintf("jkern: nothing to run\n"); jk_shutdown(0); }
	{ extern void mm_guard_null(void); mm_guard_null(); }
	exec_start(argc, argv, envc, envp);
	thread_create_kernel("console", console_watch, NULL);
	/* the init thread now just waits */
	cli();
	for (;;) {
		block_on_timeout(NULL, now_ns() + (show_stats >= 3 ? 5000000000UL : 1000000000UL));
		if (verbose > 1 || show_stats >= 4) { extern void dump_devices(void); dump_threads(); dump_devices(); }
		if (show_stats >= 3) {
			extern volatile u64 stat_syscalls, stat_lkl_syscalls, stat_pf, stat_irqs, stat_switches;
			static u64 l[5];
			u64 c[5] = { stat_syscalls, stat_lkl_syscalls, stat_pf, stat_irqs, stat_switches };
			kprintf("jkern-stats: syscalls %lu lkl %lu pf %lu irqs %lu switches %lu (per 5 s)\n",
				c[0] - l[0], c[1] - l[1], c[2] - l[2], c[3] - l[3], c[4] - l[4]);
			memcpy(l, c, sizeof l);
			{ /* top system calls in this interval */
				extern volatile u64 sc_hist[512];
				static u64 hl[512];
				for (int k = 0; k < 4; k++) {
					int b = -1; u64 bd = 0;
					for (int i = 0; i < 512; i++) { u64 d = sc_hist[i] - hl[i]; if (d > bd) { bd = d; b = i; } }
					if (b < 0 || bd < 1000) break;
					kprintf("jkern-top-syscall: nr %d count %lu\n", b, bd);
					hl[b] = sc_hist[b];
				}
				for (int i = 0; i < 512; i++) hl[i] = sc_hist[i];
				{ /* who calls clock_gettime */
					extern volatile u64 clk_tid[1024];
					static u64 tl[1024];
					for (int k = 0; k < 3; k++) {
						int b = -1; u64 bd = 0;
						for (int i = 0; i < 1024; i++) { u64 d = clk_tid[i] - tl[i]; if (d > bd) { bd = d; b = i; } }
						if (b < 0 || bd < 100000) break;
						const char *nm = "?";
						for (struct thread *t = all_threads; t; t = t->all_next) if (t->tid == b) nm = t->comm;
						kprintf("jkern-clock-callers: tid %d (%s) %lu\n", b, nm, bd);
						tl[b] = clk_tid[b];
					}
					for (int i = 0; i < 1024; i++) tl[i] = clk_tid[i];
				}
			}
			if (smp_ncpu > 1) {
				extern volatile u64 stat_bkl_acq, stat_bkl_cont, stat_bkl_spins, stat_ipis, stat_shootdowns;
				static u64 sl[5];
				u64 d[5] = { stat_bkl_acq, stat_bkl_cont, stat_bkl_spins, stat_ipis, stat_shootdowns };
				kprintf("jkern-smp: lock %lu contended %lu spins %lu ipis %lu shootdowns %lu (per 5 s)\n",
					d[0] - sl[0], d[1] - sl[1], d[2] - sl[2], d[3] - sl[3], d[4] - sl[4]);
				memcpy(sl, d, sizeof sl);
				{ extern void bkl_prof_dump(void); bkl_prof_dump(); }
			}
		}
	}
}

/* Stopping cleanly: Ctrl-C on the serial console asks the application to end (SIGTERM, so the JVM runs its shutdown hooks and
   /data is written); a second one stops the machine at once. */
static void console_watch(void *arg)
{
	(void)arg;
	bool asked = false;
	for (;;) {
		u64 f = irq_save();
		sleep_until(now_ns() + 100000000UL);
		irq_restore(f);
		while (inb(0x3fd) != 0xff && (inb(0x3fd) & 1)) {
			if (inb(0x3f8) != 3) continue;
			if (asked) { kprintf("jkern: stopping now\n"); jk_shutdown(130); }
			asked = true;
			kprintf("jkern: stop requested on the console, sending SIGTERM\n");
			extern long sys_tgkill(int tgid, int tid, int sig);
			sys_tgkill(1, 1, 15);
		}
	}
}
