/* /proc, as much of it as monitoring libraries read (JVM management beans, Micrometer, OSHI): included by fs.c.
 * The files are tmpfs vnodes marked VF_PROC, refilled each time they are opened and never writable. */
struct pbuf { char *p; int n, cap; };
static void pc(struct pbuf *b, char c) { if (b->n < b->cap) b->p[b->n++] = c; }
static void ps(struct pbuf *b, const char *s) { while (*s) pc(b, *s++); }
static void pu(struct pbuf *b, u64 v)
{
	char t[24]; int n = 0;
	do t[n++] = '0' + v % 10; while (v /= 10);
	while (n) pc(b, t[--n]);
}
static void p2(struct pbuf *b, u64 hundredths) { pu(b, hundredths / 100); pc(b, '.'); pc(b, '0' + hundredths % 100 / 10); pc(b, '0' + hundredths % 10); }
static void pkb(struct pbuf *b, const char *key, u64 bytes) { ps(b, key); pu(b, bytes / 1024); ps(b, " kB\n"); }

extern int smp_ncpu, nr_threads;

static void gen_meminfo(struct pbuf *b)
{
	u64 total = pmm_total_pages() * PAGE_SIZE, fr = pmm_free_pages() * PAGE_SIZE;
	pkb(b, "MemTotal:       ", total); pkb(b, "MemFree:        ", fr); pkb(b, "MemAvailable:   ", fr);
	pkb(b, "Buffers:        ", 0); pkb(b, "Cached:         ", 0); pkb(b, "SwapTotal:      ", 0); pkb(b, "SwapFree:       ", 0);
}
static void gen_cpuinfo(struct pbuf *b)
{
	u32 r[13] = { 0 };
	for (int i = 0; i < 3; i++) cpuid(0x80000002 + i, 0, &r[4 * i], &r[4 * i + 1], &r[4 * i + 2], &r[4 * i + 3]);
	for (int i = 0; i < smp_ncpu; i++) {
		ps(b, "processor\t: "); pu(b, i);
		ps(b, "\nmodel name\t: "); ps(b, (char *)r);
		ps(b, "\nphysical id\t: 0\nsiblings\t: "); pu(b, smp_ncpu);
		ps(b, "\ncore id\t\t: "); pu(b, i);
		ps(b, "\ncpu cores\t: "); pu(b, smp_ncpu);
		ps(b, "\nflags\t\t: fpu tsc msr pae cx8 sep cmov clflush mmx fxsr sse sse2 ht syscall nx lm pni ssse3 cx16 sse4_1 sse4_2 popcnt aes avx\n\n");
	}
}
static void gen_uptime(struct pbuf *b)
{
	u64 up = now_ns() / 10000000UL, busy = sched_process_ns() / 10000000UL, all = up * smp_ncpu;
	p2(b, up); pc(b, ' '); p2(b, all > busy ? all - busy : 0); pc(b, '\n');
}
static void gen_stat(struct pbuf *b)
{
	u64 up = now_ns() / 10000000UL, busy = sched_process_ns() / 10000000UL, all = up * smp_ncpu, idle = all > busy ? all - busy : 0;
	for (int i = -1; i < smp_ncpu; i++) {
		int div = i < 0 ? 1 : smp_ncpu; /* per CPU: an even share of the total */
		ps(b, "cpu"); if (i >= 0) pu(b, i);
		ps(b, i < 0 ? "  " : " "); pu(b, busy / div); ps(b, " 0 0 "); pu(b, idle / div); ps(b, " 0 0 0 0 0 0\n");
	}
	ps(b, "btime "); pu(b, (wall_ns() - now_ns()) / 1000000000UL); ps(b, "\nprocesses 1\nprocs_running 1\nprocs_blocked 0\n");
}
static void gen_loadavg(struct pbuf *b)
{
	u64 up = now_ns() + 1, load = sched_process_ns() * 100 / up; /* average since boot */
	for (int i = 0; i < 3; i++) { p2(b, load); pc(b, ' '); }
	ps(b, "1/"); pu(b, nr_threads); ps(b, " 1\n");
}
static void gen_version(struct pbuf *b) { ps(b, "Linux version 6.18.0-jvmos (jvmos) #1 SMP\n"); }
static void gen_status(struct pbuf *b)
{
	ps(b, "Name:\tjava\nUmask:\t0022\nState:\tR (running)\nTgid:\t1\nPid:\t1\nPPid:\t0\nUid:\t0\t0\t0\t0\nGid:\t0\t0\t0\t0\nFDSize:\t1024\n");
	pkb(b, "VmPeak:\t", vm_vsize()); pkb(b, "VmSize:\t", vm_vsize()); pkb(b, "VmRSS:\t", vm_resident_pages() * PAGE_SIZE);
	ps(b, "VmSwap:\t0 kB\nThreads:\t"); pu(b, nr_threads); pc(b, '\n');
}
static void gen_self_stat(struct pbuf *b)
{
	ps(b, "1 (java) R 0 1 1 0 -1 0 0 0 0 0 "); pu(b, sched_process_ns() / 10000000UL); ps(b, " 0 0 0 20 0 "); pu(b, nr_threads);
	ps(b, " 0 0 "); pu(b, vm_vsize()); pc(b, ' '); pu(b, vm_resident_pages());
	ps(b, " 0 0 0 0 0 0 0 0 0 0 0 0 0 0 0 0 0 0 0 0 0 0 0 0 0 0 0 0\n");
}
static void gen_statm(struct pbuf *b) { pu(b, vm_vsize() / PAGE_SIZE); pc(b, ' '); pu(b, vm_resident_pages()); ps(b, " 0 0 0 0 0\n"); }
/* what Files.getFileStore looks a file's mount up in */
static void gen_mounts(struct pbuf *b)
{
	bool box = p9_root() != NULL;
	ps(b, box ? "container / 9p rw 0 0\n" : "root / ext4 ro 0 0\ntmpfs /data tmpfs rw 0 0\n");
	ps(b, "tmpfs /tmp tmpfs rw 0 0\n");
}
static void gen_cmdline(struct pbuf *b) { ps(b, "java"); pc(b, 0); }

/* jv.ip6=ADDRESS/PREFIX in 32 and 2 hexadecimal digits: the address of eth0, for NetworkInterface. The JDK takes the platform to
   have IPv6 when this file is there, and looks before the Java stack is up. */
char if_ip6[36];
static void gen_if_inet6(struct pbuf *b)
{
	for (int i = 0; i < 32; i++) pc(b, i < 31 ? '0' : '1');
	ps(b, " 01 80 10 80       lo\n");
	for (int i = 0; i < 32; i++) pc(b, if_ip6[i]);
	ps(b, " 02 "); ps(b, if_ip6 + 33); ps(b, " 00 80     eth0\n");
}

static struct vnode *proc_root, *proc_fd, *proc_fd_entry;

static struct vnode *proc_add(struct vnode *dir, const char *name, u32 mode, void (*gen)(struct pbuf *))
{
	struct vnode *v = tmp_new(mode);
	v->vflags = VF_PROC; v->priv = (void *)gen;
	if (dir) tmp_link(dir, name, strlen(name), v);
	return v;
}

/* refill a /proc node before it is used */
static void proc_refresh(struct vnode *v)
{
	if (v == proc_fd) {
		char name[12];
		while (v->ents) { struct tdent *e = v->ents; v->ents = e->next; kfree(e->name); kfree(e); }
		for (int i = MAXFD - 1; i >= 0; i--) {
			if (!fdt[i]) continue;
			struct pbuf b = { name, 0, sizeof name - 1 };
			pu(&b, i); name[b.n] = 0;
			struct tdent *e = kmalloc(sizeof *e);
			e->name = kstrndup(name, b.n); e->vn = proc_fd_entry; e->next = v->ents; v->ents = e;
		}
		return;
	}
	if (!v->priv || !S_ISREG(v->mode)) return;
	struct pbuf b = { kmalloc(32768), 0, 32768 };
	((void (*)(struct pbuf *))v->priv)(&b);
	tmp_truncate(v, 0);
	tmp_write(v, (u8 *)b.p, 0, b.n);
	kfree(b.p);
}

static void proc_init(void)
{
	proc_root = proc_add(NULL, "", S_IFDIR | 0555, NULL);
	proc_root->refs = 1;
	static const struct { const char *n; void (*g)(struct pbuf *); } top[] = {
		{ "meminfo", gen_meminfo }, { "cpuinfo", gen_cpuinfo }, { "uptime", gen_uptime }, { "stat", gen_stat },
		{ "loadavg", gen_loadavg }, { "version", gen_version } };
	for (int i = 0; i < 6; i++) proc_add(proc_root, top[i].n, S_IFREG | 0444, top[i].g);
	struct vnode *self = proc_add(proc_root, "self", S_IFDIR | 0555, NULL);
	proc_add(self, "status", S_IFREG | 0444, gen_status);
	proc_add(self, "stat", S_IFREG | 0444, gen_self_stat);
	proc_add(self, "statm", S_IFREG | 0444, gen_statm);
	proc_add(self, "cmdline", S_IFREG | 0444, gen_cmdline);
	proc_add(self, "mounts", S_IFREG | 0444, gen_mounts);
	proc_add(proc_root, "mounts", S_IFREG | 0444, gen_mounts);
	if (if_ip6[0]) proc_add(proc_add(proc_root, "net", S_IFDIR | 0555, NULL), "if_inet6", S_IFREG | 0444, gen_if_inet6);
	proc_fd = proc_add(self, "fd", S_IFDIR | 0500, NULL);
	proc_fd_entry = proc_add(NULL, "", S_IFREG | 0400, NULL);
}
