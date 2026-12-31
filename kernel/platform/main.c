/* jvmos: JVM in ring 0 of the machine. This file boots the platform layer. */
#include "kernel.h"
#include "fs.h"

static char cmdline[2048];
static char devices[1024];
static char *argv[64];
#define MAXENV 4096
static char *envp[MAXENV + 1];
char hostname[65] = "jvmos";
static int argc, envc;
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
	/* "jv.key=value ... -- /path/prog args ... [virtio_mmio.device=...]" */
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
		if (!strncmp(tok, "jv.ncpu=", 8)) smp_ncpu = strtol(tok + 8, NULL, 10);
		else if (!strncmp(tok, "jv.verbose=", 11)) verbose = strtol(tok + 11, NULL, 10);
		else if (!strncmp(tok, "jv.trace=", 9)) syscall_trace(strtol(tok + 9, NULL, 10));
		else if (!strncmp(tok, "jv.stats=", 9)) { show_stats = strtol(tok + 9, NULL, 10); { extern volatile int bkl_prof; bkl_prof = show_stats >= 3; } }
		else if (!strncmp(tok, "jv.root=", 8)) { extern bool root_nvme; root_nvme = !strncmp(tok + 8, "nvme", 4); }
		else if (!strncmp(tok, "jv.reboot=", 10)) { extern bool reboot_on_failure; reboot_on_failure = strtol(tok + 10, NULL, 10) != 0; }
		else if (!strncmp(tok, "jv.data=", 8)) { extern bool data_nvme; data_nvme = !strncmp(tok + 8, "nvme", 4); }
		else if (!strncmp(tok, "jv.app=", 7)) { extern bool app_nvme; app_nvme = !strncmp(tok + 7, "nvme", 4); }
		else if (!strncmp(tok, "jv.virtio_irq_base=", 19)) { extern int virtio_irq_base; virtio_irq_base = strtol(tok + 19, NULL, 10); }
		else if (!strncmp(tok, "jv.steal=", 9)) { extern u64 steal_ns; steal_ns = strtol(tok + 9, NULL, 10) * 1000; }
		else if (!strncmp(tok, "jv.idlepoll=", 12)) { extern u64 idle_poll_ns; extern int idle_poll_set; idle_poll_ns = strtol(tok + 12, NULL, 10) * 1000; idle_poll_set = 1; }
		else if (!strncmp(tok, "jv.sigtrace=", 12)) { extern int sig_trace; sig_trace = strtol(tok + 12, NULL, 10); }
		else if (!strncmp(tok, "jv.slice=", 9)) { extern u64 timeslice_ns; timeslice_ns = strtol(tok + 9, NULL, 10) * 1000; }
		else if (!strncmp(tok, "jv.javadev=", 11)) { extern u64 java_dev_base; java_dev_base = !strncmp(tok + 11, "net", 3) ? 1 : (u64)strtol(tok + 11, NULL, 16); }
		else if (!strncmp(tok, "jv.env=", 7)) { if (envc < MAXENV) envp[envc++] = tok + 7; }
		else if (!strncmp(tok, "jv.uid=", 7)) { extern int proc_uid; proc_uid = strtol(tok + 7, NULL, 10); }
		else if (!strncmp(tok, "jv.gid=", 7)) { extern int proc_gid; proc_gid = strtol(tok + 7, NULL, 10); }
		else if (!strncmp(tok, "jv.ip6=", 7)) { extern char if_ip6[36]; if (strlen(tok + 7) == 35) strcpy(if_ip6, tok + 7); }
		else if (!strcmp(tok, "jv.tmp=host")) { extern bool tmp_outside; tmp_outside = true; }
	}
	argv[argc] = NULL; envp[envc] = NULL;
}

/* What the application disk says about starting Java: /deploy/jvmos.conf holds options and properties (a java argument file),
 * /deploy/env lines NAME=value for the environment (secrets go there: unlike the command line they are not printed).
 * For a container (container/): the directory is /.jvmos, the variables end in a zero byte each, so that a value may have
 * lines, and there are the files cwd (where to start) and hostname. */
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
	if (m < argc && fs_read_all("/deploy/jvmos.conf", &buf, &len) >= 0) {
		argv_insert(m, "@/deploy/jvmos.conf"); /* before -m: it overrides what was said before */
		/* another Java agent opens sockets before main: the network has to be up first (jvmos.kernel.NetAgent) */
		if (has(buf, len, "-javaagent:") && argc > 1) argv_insert(1 + (argv[1] && strstr(argv[0], "ld-linux") ? 1 : 0), "-javaagent:/jvmos/jvmos-net.jar");
		kfree(buf);
	}
	extern struct vnode *p9_root(void);
	bool box = p9_root() != NULL;
	if (box && fs_read_all("/.jvmos/hostname", &buf, &len) >= 0) { len = MIN(len, sizeof hostname - 1); memcpy(hostname, buf, len); hostname[len] = 0; kfree(buf); }
	if (box && fs_read_all("/.jvmos/cwd", &buf, &len) >= 0) {
		extern long fs_chdir(const char *path);
		buf[len] = 0;
		long r = fs_chdir((char *)buf);
		if (r < 0) kprintf("jvmos: cannot start in %s: error %ld\n", buf, -r);
		kfree(buf);
	}
	if (box) envc = 0; /* the container's own, complete */
	if (fs_read_all(box ? "/.jvmos/env" : "/deploy/env", &buf, &len) >= 0) {
		char *text = kmalloc(len + 1); /* stays: envp points into it */
		memcpy(text, buf, len); text[len] = 0;
		kfree(buf);
		for (char *p = text; *p;) {
			char *line = p;
			while (*p && (*p != '\n' || box)) p++;
			char *end = p;
			if (*p || (box && p < text + len)) p++;
			while (!box && end > line && end[-1] == '\r') end--;
			*end = 0;
			if (*line && (*line != '#' || box) && strchr(line, '=') && envc < MAXENV) envp[envc++] = line;
		}
		envp[envc] = NULL;
	}
}

static void console_watch(void *arg);

void jv_shutdown(int code)
{
	sti();
	{ extern void fs_data_sync(void); fs_data_sync(); }
	{ extern void vcon_drain(void); vcon_drain(); }
	cli();
	if (show_stats) {
		extern volatile u64 stat_syscalls, stat_pf, stat_irqs, stat_switches;
		kprintf("jvmos: uptime %lu ms, syscalls %lu, page faults %lu, irqs %lu, switches %lu, resident %lu MiB, free %lu MiB\n",
			now_ns() / 1000000, stat_syscalls, stat_pf, stat_irqs, stat_switches,
			vm_resident_pages() * 4 / 1024, pmm_free_pages() * 4 / 1024);
		if (smp_ncpu > 1) {
			extern volatile u64 stat_bkl_acq, stat_bkl_cont, stat_bkl_spins, stat_ipis, stat_shootdowns, stat_poll_holes, stat_pv_flushes;
			kprintf("jvmos: smp: giant lock %lu acquisitions, %lu contended, %lu spins; %lu ipis, %lu shootdowns, %lu poll holes, %lu flushes left to the host\n",
				stat_bkl_acq, stat_bkl_cont, stat_bkl_spins, stat_ipis, stat_shootdowns, stat_poll_holes, stat_pv_flushes);
		}
		if (show_stats > 1) syscall_stats();
		{ extern void e4_stats(void); e4_stats(); }
	}
	kprintf("jvmos: exit %d\n", code);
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
		iommu_init(strstr(cmdline, "jv.iommu.test=1") != NULL, strstr(cmdline, "jv.iommu=keep") != NULL);
	}
	time_init();
	sched_init();
	lapic_init();
	syscall_init();
	parse_cmdline();
	{
		extern int acpi_ncpu;
		if (smp_ncpu <= 0) smp_ncpu = acpi_ncpu > 0 ? MIN(acpi_ncpu, MAX_CPUS) : 1; /* jv.ncpu=0: all */
	}
	{ extern u64 idle_poll_ns; extern int idle_poll_set; if (smp_ncpu > 1 && !idle_poll_set) idle_poll_ns = 50000; }
	smp_boot();
	kprintf("jvmos: platform layer, %lu MiB free, cmdline: %s\n", pmm_free_pages() * 4 / 1024, cmdline);
	fs_boot(devices);
	deployment();
	if (!argc) { kprintf("jvmos: nothing to run\n"); jv_shutdown(0); }
	{ extern void mm_guard_null(void); mm_guard_null(); }
	exec_start(argc, argv, envc, envp);
	thread_create_kernel("console", console_watch, NULL);
	/* the init thread now just waits */
	cli();
	for (;;) {
		block_on_timeout(NULL, now_ns() + (show_stats >= 3 ? 5000000000UL : 1000000000UL));
		if (verbose > 1 || show_stats >= 4) dump_threads();
		if (show_stats >= 3) {
			extern volatile u64 stat_syscalls, stat_pf, stat_irqs, stat_switches;
			static u64 l[4];
			u64 c[4] = { stat_syscalls, stat_pf, stat_irqs, stat_switches };
			kprintf("jvmos-stats: syscalls %lu pf %lu irqs %lu switches %lu (per 5 s)\n",
				c[0] - l[0], c[1] - l[1], c[2] - l[2], c[3] - l[3]);
			memcpy(l, c, sizeof l);
			{ /* top system calls in this interval */
				extern volatile u64 sc_hist[512];
				static u64 hl[512];
				for (int k = 0; k < 4; k++) {
					int b = -1; u64 bd = 0;
					for (int i = 0; i < 512; i++) { u64 d = sc_hist[i] - hl[i]; if (d > bd) { bd = d; b = i; } }
					if (b < 0 || bd < 1000) break;
					kprintf("jvmos-top-syscall: nr %d count %lu\n", b, bd);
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
						kprintf("jvmos-clock-callers: tid %d (%s) %lu\n", b, nm, bd);
						tl[b] = clk_tid[b];
					}
					for (int i = 0; i < 1024; i++) tl[i] = clk_tid[i];
				}
			}
			if (smp_ncpu > 1) {
				extern volatile u64 stat_bkl_acq, stat_bkl_cont, stat_bkl_spins, stat_ipis, stat_shootdowns, stat_poll_holes;
				static u64 sl[5];
				u64 d[5] = { stat_bkl_acq, stat_bkl_cont, stat_bkl_spins, stat_ipis, stat_shootdowns };
				kprintf("jvmos-smp: lock %lu contended %lu spins %lu ipis %lu shootdowns %lu (per 5 s)\n",
					d[0] - sl[0], d[1] - sl[1], d[2] - sl[2], d[3] - sl[3], d[4] - sl[4]);
				memcpy(sl, d, sizeof sl);
				{ /* shares in 1/10 percent: busy and waiting of all CPU time, held of the wall time */
					extern volatile u64 stat_bkl_wait, stat_bkl_held;
					extern u64 tsc_khz, sched_idle_ns(void);
					static u64 pl[4];
					u64 n[4] = { now_ns(), sched_idle_ns(), stat_bkl_wait, stat_bkl_held };
					u64 wall = (n[0] - pl[0]) / 1000, all = wall * smp_ncpu; /* us */
					if (pl[0] && all) kprintf("jvmos-lock: cpus %d busy %lu waiting %lu held %lu permille\n", smp_ncpu,
						1000 - MIN(1000UL, (n[1] - pl[1]) / all), (n[2] - pl[2]) * 1000000 / tsc_khz / all, (n[3] - pl[3]) * 1000000 / tsc_khz / wall);
					memcpy(pl, n, sizeof pl);
				}
				{ extern void bkl_prof_dump(void); bkl_prof_dump(); }
			}
		}
	}
}

/* Stopping cleanly: Ctrl-C on the serial console asks the application to end (SIGTERM, so the JVM runs its shutdown hooks and
   /data is written); a second one stops the machine at once. */
static void signal_application(int sig)
{
	extern long sys_tgkill(int tgid, int tid, int sig);
	u64 f = irq_save(); /* it touches the run queues: under the lock */
	sys_tgkill(1, 1, sig);
	irq_restore(f);
}
static void console_watch(void *arg)
{
	(void)arg;
	bool asked = false;
	for (;;) {
		u64 f = irq_save();
		sleep_until(now_ns() + 100000000UL);
		irq_restore(f);
		while (inb(0x3fd) != 0xff && (inb(0x3fd) & 1)) {
			u8 key = inb(0x3f8);
			if (key == 0x1c) signal_application(3); /* Ctrl-\: SIGQUIT, on which the JVM prints what its threads do */
			if (key != 3) continue;
			if (asked) { kprintf("jvmos: stopping now\n"); jv_shutdown(130); }
			asked = true;
			kprintf("jvmos: stop requested on the console, sending SIGTERM\n");
			signal_application(15);
		}
	}
}
