/* Linux x86_64 syscall ABI for the ring-0 process: platform calls are
 * served here, file/socket calls are forwarded to LKL (asm-generic numbers). */
#include "kernel.h"
#include "lklnr.h"
#include "fs.h"

#define E(x) (-(long)(x))
#define ENOENT 2
#define ESRCH 3
#define EINTR 4
#define EBADF 9
#define ECHILD 10
#define ENOMEM 12
#define EFAULT 14
#define EINVAL 22
#define ENOTTY 25
#define ENOSYS 38
#define AT_FDCWD (-100)

volatile u64 stat_syscalls;
static u64 nr_counts[512];
static int trace_syscalls;
extern void syscall_entry(void);

void syscall_init(void)
{
	wrmsr(MSR_STAR, 0x08UL << 32);
	wrmsr(MSR_LSTAR, (u64)syscall_entry);
	wrmsr(MSR_FMASK, 0x40700); /* clear IF TF DF AC */
}

/* any argument that points into a file mapping is faulted in first (2 pages: paths, small
   structs); buffers with explicit lengths are prefaulted by their callers */
static inline void prefault_arg(long x) { if ((u64)x >= USER_BASE && (u64)x < USER_END) vm_prefault(x, 2 * PAGE_SIZE); }
static long L(long nr, long a, long b, long c, long d, long e, long f)
{
	prefault_arg(a); prefault_arg(b); prefault_arg(c); prefault_arg(d); prefault_arg(e); prefault_arg(f);
	return lkl_sys(nr, a, b, c, d, e, f);
}
#define L0(n) L(LNR_##n, 0, 0, 0, 0, 0, 0)
#define L1(n, a) L(LNR_##n, (long)(a), 0, 0, 0, 0, 0)
#define L2(n, a, b) L(LNR_##n, (long)(a), (long)(b), 0, 0, 0, 0)
#define L3(n, a, b, c) L(LNR_##n, (long)(a), (long)(b), (long)(c), 0, 0, 0)
#define L4(n, a, b, c, d) L(LNR_##n, (long)(a), (long)(b), (long)(c), (long)(d), 0, 0)
#define L5(n, a, b, c, d, e) L(LNR_##n, (long)(a), (long)(b), (long)(c), (long)(d), (long)(e), 0)
#define L6(n, a, b, c, d, e, f) L(LNR_##n, (long)(a), (long)(b), (long)(c), (long)(d), (long)(e), (long)(f))

/* ---- struct conversions ---- */
struct gstat { /* asm-generic */
	u64 dev, ino; u32 mode, nlink, uid, gid; u64 rdev, pad1; s64 size; s32 blksize, pad2; s64 blocks;
	s64 atime, atime_ns, mtime, mtime_ns, ctime, ctime_ns; u32 unused4, unused5;
};
struct xstat { /* x86_64 */
	u64 dev, ino, nlink; u32 mode, uid, gid, pad0; u64 rdev; s64 size, blksize, blocks;
	u64 atime, atime_ns, mtime, mtime_ns, ctime, ctime_ns; s64 unused[3];
};
static void cvt_stat(struct xstat *x, const struct gstat *g)
{
	memset(x, 0, sizeof *x);
	x->dev = g->dev; x->ino = g->ino; x->nlink = g->nlink; x->mode = g->mode; x->uid = g->uid; x->gid = g->gid;
	x->rdev = g->rdev; x->size = g->size; x->blksize = g->blksize; x->blocks = g->blocks;
	x->atime = g->atime; x->atime_ns = g->atime_ns; x->mtime = g->mtime; x->mtime_ns = g->mtime_ns;
	x->ctime = g->ctime; x->ctime_ns = g->ctime_ns;
}
static long do_fstatat(long dfd, const char *path, struct xstat *st, long flags)
{
	struct gstat g;
	long r = L4(newfstatat, dfd, path, &g, flags);
	if (r == 0) cvt_stat(st, &g);
	return r;
}
static long do_fstat(long fd, struct xstat *st)
{
	struct gstat g;
	long r = L2(fstat, fd, &g);
	if (r == 0) cvt_stat(st, &g);
	return r;
}

struct xepoll { u32 events; u64 data; } __attribute__((packed));
struct gepoll { u32 events; u32 pad; u64 data; };
static long do_epoll_ctl(long epfd, long op, long fd, struct xepoll *ev)
{
	struct gepoll g = { 0 };
	if (ev) { g.events = ev->events; g.data = ev->data; }
	return L4(epoll_ctl, epfd, op, fd, ev ? &g : NULL);
}
static long do_epoll_wait(long epfd, struct xepoll *evs, long max, long timeout, const u64 *sigmask)
{
	if (max <= 0 || max > 4096) return E(EINVAL);
	struct gepoll stackbuf[64];
	struct gepoll *g = max <= 64 ? stackbuf : kmalloc(max * sizeof *g);
	long r = L6(epoll_pwait, epfd, g, max, timeout, sigmask, 8);
	for (long i = 0; i < r; i++) { evs[i].events = g[i].events; evs[i].data = g[i].data; }
	if (g != stackbuf) kfree(g);
	return r;
}

struct timespec { s64 sec, nsec; };
struct timeval { s64 sec, usec; };

/* ---- console for fds 0..2 ---- */
struct iovec { u64 base, len; };
static long console_writev(const struct iovec *iov, long n)
{
	long tot = 0;
	for (long i = 0; i < n; i++) { console_write((void *)iov[i].base, iov[i].len); tot += iov[i].len; }
	return tot;
}

/* ---- threads ---- */
#define CLONE_VM 0x100
#define CLONE_SETTLS 0x80000
#define CLONE_PARENT_SETTID 0x100000
#define CLONE_CHILD_CLEARTID 0x200000
#define CLONE_CHILD_SETTID 0x1000000
extern void fpu_save(u8 *a);

static long do_clone(struct regs *r, u64 flags, u64 sp, u64 ptid, u64 ctid, u64 tls)
{
	/* no processes: one address space. A vfork (posix_spawn) must fail too: its parent would have to wait for an exec that
	   never happens, and frees the child's stack as soon as clone returns */
	if (!(flags & CLONE_VM) || (flags & 0x4000 /* CLONE_VFORK */)) return E(ENOSYS);
	struct regs frame = *r;
	frame.rax = 0;
	if (sp) frame.rsp = sp;
	struct thread *cur = current;
	u64 fs;
	__asm__ volatile("rdfsbase %0" : "=r"(fs));
	struct thread *t = thread_create_user(&frame, (flags & CLONE_SETTLS) ? tls : fs);
	fpu_save(t->fpu); /* child starts with the parent's live FPU state */
	t->sigmask = cur->sigmask;
	t->in_grp = cur->in_grp;
	if (flags & CLONE_PARENT_SETTID) *(u32 *)ptid = t->tid;
	if (flags & CLONE_CHILD_SETTID) *(u32 *)ctid = t->tid;
	if (flags & CLONE_CHILD_CLEARTID) t->clear_child_tid = ctid;
	u64 f = irq_save();
	wake(t, 0);
	irq_restore(f);
	return t->tid;
}

struct clone_args { u64 flags, pidfd, child_tid, parent_tid, exit_signal, stack, stack_size, tls, set_tid, set_tid_size, cgroup; };

/* ---- misc ---- */
static u64 rng_state;
static u64 rnd64(void)
{
	u64 v;
	unsigned char ok;
	__asm__ volatile("rdrand %0; setc %1" : "=r"(v), "=qm"(ok));
	if (ok) return v;
	rng_state ^= rdtsc(); rng_state ^= rng_state << 13; rng_state ^= rng_state >> 7; rng_state ^= rng_state << 17;
	return rng_state;
}

struct rlimit { u64 cur, max; };
static void get_rlimit(int res, struct rlimit *rl)
{
	rl->cur = rl->max = ~0UL;
	if (res == 3) { rl->cur = 8UL << 20; }          /* STACK */
	else if (res == 7) { rl->cur = rl->max = 65536; } /* NOFILE */
	else if (res == 4) { rl->cur = 0; }               /* CORE */
	else if (res == 6) { rl->cur = rl->max = 4096; }  /* NPROC */
}

struct sysinfo {
	s64 uptime; u64 loads[3]; u64 totalram, freeram, sharedram, bufferram, totalswap, freeswap;
	u16 procs, pad; u32 pad2; u64 totalhigh, freehigh; u32 mem_unit; char _f[4];
};

static void do_exit_group(long code)
{
	extern void jk_shutdown(int code);
	jk_shutdown(code);
}

long sys_tgkill(int tgid, int tid, int sig);

#define SYS(n) case n:
/* buffers that LKL will copy to/from must not fault into file mappings while LKL runs */
static void prefault_iov(u64 iov, u64 n)
{
	if (n > 1024) return;
	vm_prefault(iov, n * 16);
	for (u64 i = 0; i < n; i++) vm_prefault(((u64 *)iov)[2 * i], ((u64 *)iov)[2 * i + 1]);
}
static void prefault_msg(u64 msg)
{
	vm_prefault(msg, 56);
	vm_prefault(*(u64 *)(msg + 0), *(u32 *)(msg + 8));    /* msg_name */
	prefault_iov(*(u64 *)(msg + 16), *(u64 *)(msg + 24));
	vm_prefault(*(u64 *)(msg + 32), *(u64 *)(msg + 40));  /* msg_control */
}

/* Pseudo devices served by the platform layer itself (no device nodes needed in the root image):
   /dev/null, /dev/zero, /dev/random, /dev/urandom. An open reserves an fd number in LKL (any real file),
   and reads and writes on that fd never reach LKL. */
#ifndef LONG_MIN
#define LONG_MIN (-9223372036854775807L - 1)
#endif
enum { DEV_NONE = 0, DEV_NULL, DEV_ZERO, DEV_RANDOM };
static u8 fdkind[1024];
static int dev_kind(const char *p)
{
	if (strncmp(p, "/dev/", 5)) return DEV_NONE;
	p += 5;
	if (!strcmp(p, "null")) return DEV_NULL;
	if (!strcmp(p, "zero")) return DEV_ZERO;
	if (!strcmp(p, "random") || !strcmp(p, "urandom")) return DEV_RANDOM;
	return DEV_NONE;
}
static long dev_open(int dirfd, const char *path, long flags, long mode)
{
	int k = path ? dev_kind(path) : DEV_NONE;
	if (!k) return LONG_MIN;
	long fd = L4(openat, AT_FDCWD, "/etc/hostname", 0, 0); /* a placeholder fd */
	if (fd >= 0 && fd < 1024) fdkind[fd] = k;
	(void)dirfd; (void)flags; (void)mode;
	return fd;
}
static long dev_read(int k, void *buf, long n)
{
	if (k == DEV_NULL) return 0;
	if (k == DEV_ZERO) { memset(buf, 0, n); return n; }
	u8 *p = buf;
	for (long i = 0; i < n; i += 8) { u64 v = rnd64(); memcpy(p + i, &v, MIN(8, n - i)); }
	return n;
}

volatile u64 sc_hist[512], clk_tid[1024];
void syscall_dispatch(struct regs *r)
{
	if (r->rflags & 0x200) bkl_lock(); /* entered from unlocked code; ret_to_frame unlocks */
	u64 nr = r->rax;
	long a0 = r->rdi, a1 = r->rsi, a2 = r->rdx, a3 = r->r10, a4 = r->r8, a5 = r->r9;
	long ret;
	struct thread *t = current;
	t->uregs = r;
	stat_syscalls++; if (nr < 512) sc_hist[nr]++;
	if (nr == 228 && t->tid < 1024) clk_tid[t->tid]++;
	if (nr < 512) nr_counts[nr]++;
	if (nolkl) { /* native file layer (jk.nolkl=1): LKL is not running */
		switch (nr) {
		case 0: case 1: case 17: case 18: vm_prefault(a1, a2); break;
		case 19: case 20: case 295: case 296: prefault_iov(a1, a2); break;
		}
		prefault_arg(a0); prefault_arg(a1); prefault_arg(a2); prefault_arg(a3); prefault_arg(a4);
		bool handled;
		ret = fs_syscall(nr, a0, a1, a2, a3, a4, a5, &handled);
		if (handled) goto out;
	}
	switch (nr) {
	/* ---------------- files and sockets: LKL ---------------- */
	SYS(0) /* read */ vm_prefault(a1, a2); ret = a0 == 0 ? 0 : (a0 < 1024 && fdkind[a0]) ? dev_read(fdkind[a0], (void *)a1, a2) : L3(read, a0, a1, a2); break;
	SYS(1) /* write */ vm_prefault(a1, a2); if (a0 == 1 || a0 == 2) { console_write((void *)a1, a2); ret = a2; } else if (a0 >= 0 && a0 < 1024 && fdkind[a0]) ret = a2; else ret = L3(write, a0, a1, a2); break;
	SYS(2) /* open */ ret = dev_open(AT_FDCWD, (void *)a0, a1, a2); if (ret == LONG_MIN) ret = L4(openat, AT_FDCWD, a0, a1, a2); break;
	SYS(3) /* close */ if (a0 >= 0 && a0 < 1024) fdkind[a0] = 0; ret = a0 <= 2 ? 0 : L1(close, a0); break;
	SYS(4) /* stat */ ret = do_fstatat(AT_FDCWD, (void *)a0, (void *)a1, 0); break;
	SYS(5) /* fstat */ ret = do_fstat(a0, (void *)a1); break;
	SYS(6) /* lstat */ ret = do_fstatat(AT_FDCWD, (void *)a0, (void *)a1, 0x100); break;
	SYS(7) /* poll */ {
		struct timespec ts, *tp = NULL;
		if (a2 >= 0) { ts.sec = a2 / 1000; ts.nsec = (a2 % 1000) * 1000000; tp = &ts; }
		ret = L5(ppoll, a0, a1, tp, 0, 8);
		break;
	}
	SYS(8) /* lseek */ ret = L3(lseek, a0, a1, a2); break;
	SYS(16) /* ioctl */ ret = (a0 <= 2 && a1 == 0x5401) ? E(ENOTTY) : L3(ioctl, a0, a1, a2); break;
	SYS(17) /* pread64 */ vm_prefault(a1, a2); ret = (a0 >= 0 && a0 < 1024 && fdkind[a0]) ? dev_read(fdkind[a0], (void *)a1, a2) : L4(pread64, a0, a1, a2, a3); break;
	SYS(18) /* pwrite64 */ vm_prefault(a1, a2); ret = L4(pwrite64, a0, a1, a2, a3); break;
	SYS(19) /* readv */ prefault_iov(a1, a2); ret = a0 == 0 ? 0 : L3(readv, a0, a1, a2); break;
	SYS(20) /* writev */ prefault_iov(a1, a2); ret = (a0 == 1 || a0 == 2) ? console_writev((void *)a1, a2) : L3(writev, a0, a1, a2); break;
	SYS(21) /* access */ ret = L3(faccessat, AT_FDCWD, a0, a1); break;
	SYS(22) /* pipe */ ret = L2(pipe2, a0, 0); break;
	SYS(23) /* select */ {
		struct timespec ts, *tp = NULL;
		if (a4) { struct timeval *tv = (void *)a4; ts.sec = tv->sec; ts.nsec = tv->usec * 1000; tp = &ts; }
		ret = L6(pselect6, a0, a1, a2, a3, tp, 0);
		break;
	}
	SYS(32) /* dup */ ret = L1(dup, a0); break;
	SYS(33) /* dup2 */ ret = a0 == a1 ? (L2(fcntl, a0, 1) < 0 ? E(EBADF) : a1) : L3(dup3, a0, a1, 0); break;
	SYS(40) /* sendfile */ ret = L4(sendfile, a0, a1, a2, a3); break;
	SYS(41) /* socket */ ret = L3(socket, a0, a1, a2); break;
	SYS(42) /* connect */ ret = L3(connect, a0, a1, a2); break;
	SYS(43) /* accept */ ret = L3(accept, a0, a1, a2); break;
	SYS(44) /* sendto */ vm_prefault(a1, a2); ret = L6(sendto, a0, a1, a2, a3, a4, a5); break;
	SYS(45) /* recvfrom */ vm_prefault(a1, a2); ret = L6(recvfrom, a0, a1, a2, a3, a4, a5); break;
	SYS(46) /* sendmsg */ prefault_msg(a1); ret = L3(sendmsg, a0, a1, a2); break;
	SYS(47) /* recvmsg */ prefault_msg(a1); ret = L3(recvmsg, a0, a1, a2); break;
	SYS(48) /* shutdown */ ret = L2(shutdown, a0, a1); break;
	SYS(49) /* bind */ ret = L3(bind, a0, a1, a2); break;
	SYS(50) /* listen */ ret = L2(listen, a0, a1); break;
	SYS(51) /* getsockname */ ret = L3(getsockname, a0, a1, a2); break;
	SYS(52) /* getpeername */ ret = L3(getpeername, a0, a1, a2); break;
	SYS(53) /* socketpair */ ret = L4(socketpair, a0, a1, a2, a3); break;
	SYS(54) /* setsockopt */ ret = L5(setsockopt, a0, a1, a2, a3, a4); break;
	SYS(55) /* getsockopt */ ret = L5(getsockopt, a0, a1, a2, a3, a4); break;
	SYS(72) /* fcntl */ ret = L3(fcntl, a0, a1, a2); break;
	SYS(73) /* flock */ ret = L2(flock, a0, a1); break;
	SYS(74) /* fsync */ ret = L1(fsync, a0); break;
	SYS(75) /* fdatasync */ ret = L1(fdatasync, a0); break;
	SYS(76) /* truncate */ ret = L2(truncate, a0, a1); break;
	SYS(77) /* ftruncate */ ret = L2(ftruncate, a0, a1); break;
	SYS(79) /* getcwd */ ret = L2(getcwd, a0, a1); break;
	SYS(80) /* chdir */ ret = L1(chdir, a0); break;
	SYS(81) /* fchdir */ ret = L1(fchdir, a0); break;
	SYS(82) /* rename */ ret = L5(renameat2, AT_FDCWD, a0, AT_FDCWD, a1, 0); break;
	SYS(83) /* mkdir */ ret = L3(mkdirat, AT_FDCWD, a0, a1); break;
	SYS(84) /* rmdir */ ret = L3(unlinkat, AT_FDCWD, a0, 0x200); break;
	SYS(85) /* creat */ ret = L4(openat, AT_FDCWD, a0, 0x241, a1); break;
	SYS(86) /* link */ ret = L5(linkat, AT_FDCWD, a0, AT_FDCWD, a1, 0); break;
	SYS(87) /* unlink */ ret = L3(unlinkat, AT_FDCWD, a0, 0); break;
	SYS(88) /* symlink */ ret = L3(symlinkat, a0, AT_FDCWD, a1); break;
	SYS(89) /* readlink */ ret = L4(readlinkat, AT_FDCWD, a0, a1, a2); break;
	SYS(90) /* chmod */ ret = L3(fchmodat, AT_FDCWD, a0, a1); break;
	SYS(91) /* fchmod */ ret = L2(fchmod, a0, a1); break;
	SYS(92) /* chown */ ret = L5(fchownat, AT_FDCWD, a0, a1, a2, 0); break;
	SYS(93) /* fchown */ ret = L3(fchown, a0, a1, a2); break;
	SYS(94) /* lchown */ ret = L5(fchownat, AT_FDCWD, a0, a1, a2, 0x100); break;
	SYS(95) /* umask */ ret = L1(umask, a0); break;
	SYS(137) /* statfs */ ret = L2(statfs, a0, a1); break;
	SYS(138) /* fstatfs */ ret = L2(fstatfs, a0, a1); break;
	SYS(162) /* sync */ ret = L0(sync); break;
	SYS(213) /* epoll_create */ ret = L1(epoll_create1, 0); break;
	SYS(217) /* getdents64 */ ret = L3(getdents64, a0, a1, a2); break;
	SYS(232) /* epoll_wait */ ret = do_epoll_wait(a0, (void *)a1, a2, a3, NULL); break;
	SYS(233) /* epoll_ctl */ ret = do_epoll_ctl(a0, a1, a2, (void *)a3); break;
	SYS(257) /* openat */ ret = dev_open(a0, (void *)a1, a2, a3); if (ret == LONG_MIN) ret = L4(openat, a0, a1, a2, a3); break;
	SYS(258) /* mkdirat */ ret = L3(mkdirat, a0, a1, a2); break;
	SYS(259) /* mknodat */ ret = L4(mknodat, a0, a1, a2, a3); break;
	SYS(260) /* fchownat */ ret = L5(fchownat, a0, a1, a2, a3, a4); break;
	SYS(262) /* newfstatat */ ret = do_fstatat(a0, (void *)a1, (void *)a2, a3); break;
	SYS(263) /* unlinkat */ ret = L3(unlinkat, a0, a1, a2); break;
	SYS(264) /* renameat */ ret = L5(renameat2, a0, a1, a2, a3, 0); break;
	SYS(265) /* linkat */ ret = L5(linkat, a0, a1, a2, a3, a4); break;
	SYS(266) /* symlinkat */ ret = L3(symlinkat, a0, a1, a2); break;
	SYS(267) /* readlinkat */ ret = L4(readlinkat, a0, a1, a2, a3); break;
	SYS(268) /* fchmodat */ ret = L3(fchmodat, a0, a1, a2); break;
	SYS(269) /* faccessat */ ret = L3(faccessat, a0, a1, a2); break;
	SYS(270) /* pselect6 */ ret = L6(pselect6, a0, a1, a2, a3, a4, a5); break;
	SYS(271) /* ppoll */ ret = L5(ppoll, a0, a1, a2, a3, a4); break;
	SYS(280) /* utimensat */ ret = L4(utimensat, a0, a1, a2, a3); break;
	SYS(281) /* epoll_pwait */ ret = do_epoll_wait(a0, (void *)a1, a2, a3, (void *)a4); break;
	SYS(284) /* eventfd */ ret = L2(eventfd2, a0, 0); break;
	SYS(285) /* fallocate */ ret = L4(fallocate, a0, a1, a2, a3); break;
	SYS(288) /* accept4 */ ret = L4(accept4, a0, a1, a2, a3); break;
	SYS(290) /* eventfd2 */ ret = L2(eventfd2, a0, a1); break;
	SYS(291) /* epoll_create1 */ ret = L1(epoll_create1, a0); break;
	SYS(292) /* dup3 */ ret = L3(dup3, a0, a1, a2); break;
	SYS(293) /* pipe2 */ ret = L2(pipe2, a0, a1); break;
	SYS(295) /* preadv */ prefault_iov(a1, a2); ret = L5(preadv, a0, a1, a2, a3, a4); break;
	SYS(296) /* pwritev */ prefault_iov(a1, a2); ret = L5(pwritev, a0, a1, a2, a3, a4); break;
	SYS(299) /* recvmmsg */ ret = L5(recvmmsg, a0, a1, a2, a3, a4); break;
	SYS(307) /* sendmmsg */ ret = L4(sendmmsg, a0, a1, a2, a3); break;
	SYS(316) /* renameat2 */ ret = L5(renameat2, a0, a1, a2, a3, a4); break;
	SYS(332) /* statx */ ret = L5(statx, a0, a1, a2, a3, a4); break;
	SYS(436) /* close_range */ ret = L3(close_range, MAX(a0, 3), a1, a2); break;
	SYS(439) /* faccessat2 */ ret = L4(faccessat2, a0, a1, a2, a3); break;

	/* ---------------- memory ---------------- */
	SYS(9) ret = sys_mmap(a0, a1, a2, a3, a4, a5); break;
	SYS(10) ret = sys_mprotect(a0, a1, a2); break;
	SYS(11) ret = sys_munmap(a0, a1); break;
	SYS(12) ret = sys_brk(a0); break;
	SYS(25) ret = sys_mremap(a0, a1, a2, a3, a4); break;
	SYS(26) /* msync */ ret = 0; break;
	SYS(27) ret = sys_mincore(a0, a1, (void *)a2); break;
	SYS(28) ret = sys_madvise(a0, a1, a2); break;
	SYS(149) SYS(150) SYS(151) SYS(152) /* mlock munlock mlockall munlockall */ ret = 0; break;

	/* ---------------- signals ---------------- */
	SYS(13) ret = sys_rt_sigaction(a0, (void *)a1, (void *)a2, a3); break;
	SYS(14) ret = sys_rt_sigprocmask(a0, (void *)a1, (void *)a2, a3); break;
	SYS(15) sys_rt_sigreturn(r); deliver_pending_signals(r); t->uregs = NULL; return;
	SYS(131) ret = sys_sigaltstack((void *)a0, (void *)a1); break;
	SYS(200) /* tkill */ ret = sys_tgkill(1, a0, a1); break;
	SYS(234) /* tgkill */ ret = sys_tgkill(a0, a1, a2); break;
	SYS(62) /* kill */ ret = (a0 == 1 || a0 == 0) ? sys_tgkill(1, 1, a1) : E(ESRCH); break;
	SYS(127) /* rt_sigpending */ *(u64 *)a0 = t->sigpending; ret = 0; break;
	SYS(130) /* rt_sigsuspend */ {
		u64 old = t->sigmask; t->sigmask = *(u64 *)a0;
		while (!(t->sigpending & ~t->sigmask)) block_on_timeout(NULL, now_ns() + 1000000000UL);
		ret = E(EINTR);
		deliver_pending_signals(r);
		t->sigmask = old;
		break;
	}

	/* ---------------- threads and time ---------------- */
	SYS(24) /* sched_yield */ yield(); ret = 0; break;
	SYS(35) /* nanosleep */ {
		struct timespec *ts = (void *)a0;
		sleep_until(now_ns() + ts->sec * 1000000000UL + ts->nsec);
		ret = 0;
		break;
	}
	SYS(230) /* clock_nanosleep */ {
		struct timespec *ts = (void *)a2;
		u64 ns = ts->sec * 1000000000UL + ts->nsec;
		u64 dl = (a1 & 1) ? (a0 == 0 ? (ns > wall_ns() ? now_ns() + ns - wall_ns() : now_ns()) : ns) : now_ns() + ns;
		sleep_until(dl);
		ret = 0;
		break;
	}
	SYS(228) /* clock_gettime */ {
		struct timespec *ts = (void *)a1;
		u64 ns;
		if (a0 == 0 || a0 == 5) ns = wall_ns();
		else if (a0 == 2) ns = sched_process_ns();
		else if (a0 == 3) ns = t->cpu_ns + (now_ns() - t->last_run);
		else if ((int)a0 < 0) { /* clock of one thread (4) or process: the id is in the upper bits, inverted */
			int id = ~((int)a0 >> 3);
			ns = (a0 & 4) ? sched_thread_ns(id) : sched_process_ns();
		}
		else ns = now_ns();
		ts->sec = ns / 1000000000UL; ts->nsec = ns % 1000000000UL;
		ret = 0;
		break;
	}
	SYS(229) /* clock_getres */ if (a1) { ((struct timespec *)a1)->sec = 0; ((struct timespec *)a1)->nsec = 1; } ret = 0; break;
	SYS(96) /* gettimeofday */ {
		u64 ns = wall_ns();
		if (a0) { ((struct timeval *)a0)->sec = ns / 1000000000UL; ((struct timeval *)a0)->usec = ns % 1000000000UL / 1000; }
		ret = 0;
		break;
	}
	SYS(201) /* time */ ret = wall_ns() / 1000000000UL; if (a0) *(s64 *)a0 = ret; break;
	SYS(100) /* times */ ret = now_ns() / 10000000UL; if (a0) { memset((void *)a0, 0, 32); *(u64 *)a0 = sched_process_ns() / 10000000UL; } break;
	SYS(56) ret = do_clone(r, a0, a1, a2, a3, a4); break;
	SYS(435) /* clone3 */ {
		struct clone_args *ca = (void *)a0;
		ret = do_clone(r, ca->flags, ca->stack ? ca->stack + ca->stack_size : 0, ca->parent_tid, ca->child_tid, ca->tls);
		break;
	}
	SYS(57) SYS(58) SYS(59) /* fork vfork execve */ ret = E(ENOSYS); break;
	SYS(61) /* wait4 */ ret = E(ECHILD); break;
	SYS(60) /* exit */ t->uregs = NULL; thread_exit_current();
	SYS(231) /* exit_group */ do_exit_group(a0); ret = 0; break;
	SYS(202) ret = sys_futex(a0, a1, a2, a3, a4, a5); break;
	SYS(218) /* set_tid_address */ t->clear_child_tid = a0; ret = t->tid; break;
	SYS(273) /* set_robust_list */ ret = 0; break;
	SYS(334) /* rseq */ ret = E(ENOSYS); break;
	SYS(158) /* arch_prctl */
		if (a0 == 0x1002) { t->fsbase = a1; wrfsbase(a1); ret = 0; }
		else if (a0 == 0x1003) { __asm__ volatile("rdfsbase %0" : "=r"(*(u64 *)a1)); ret = 0; }
		else ret = E(EINVAL);
		break;
	SYS(157) /* prctl */
		if (a0 == 15) { memcpy(t->comm, (void *)a1, 15); t->comm[15] = 0; ret = 0; }
		else if (a0 == 16) { memcpy((void *)a1, t->comm, 16); ret = 0; }
		else if (a0 == 0x53564d41) ret = E(EINVAL);
		else ret = 0;
		break;
	SYS(39) /* getpid */ ret = 1; break;
	SYS(110) /* getppid */ ret = 0; break;
	SYS(186) /* gettid */ ret = t->tid; break;
	SYS(102) SYS(104) SYS(107) SYS(108) /* get[e]uid/gid */ ret = 0; break;
	SYS(105) SYS(106) SYS(109) SYS(112) SYS(111) SYS(121) ret = 0; break;
	SYS(115) /* getgroups */ ret = 0; break;
	SYS(203) /* sched_setaffinity */ ret = 0; break;
	SYS(204) /* sched_getaffinity */ if (a1 < 8) { ret = E(EINVAL); break; } memset((void *)a2, 0, a1); *(u64 *)a2 = (smp_ncpu >= 64 ? ~0UL : (1UL << smp_ncpu) - 1); ret = 8; break;
	SYS(143) SYS(145) SYS(144) /* sched_getparam/getscheduler/setscheduler */ if (nr == 143) *(int *)a1 = 0; ret = 0; break;
	SYS(140) /* getpriority */ ret = 20; break;
	SYS(141) /* setpriority */ ret = 0; break;
	SYS(309) /* getcpu */ if (a0) *(u32 *)a0 = this_cpu()->id; if (a1) *(u32 *)a1 = 0; ret = 0; break;
	SYS(318) /* getrandom */ {
		u8 *p = (void *)a0;
		for (long i = 0; i < a1; i += 8) { u64 v = rnd64(); memcpy(p + i, &v, MIN(8, a1 - i)); }
		ret = a1;
		break;
	}
	SYS(63) /* uname */ {
		char *u = (void *)a0;
		memset(u, 0, 65 * 6);
		strcpy(u, "Linux"); strcpy(u + 65, "jkern"); strcpy(u + 130, "6.18.0-jkern");
		strcpy(u + 195, "#1 jkern form B"); strcpy(u + 260, "x86_64"); strcpy(u + 325, "(none)");
		ret = 0;
		break;
	}
	SYS(99) /* sysinfo */ {
		struct sysinfo *si = (void *)a0;
		memset(si, 0, sizeof *si);
		si->uptime = now_ns() / 1000000000UL;
		si->totalram = pmm_total_pages() * PAGE_SIZE; si->freeram = pmm_free_pages() * PAGE_SIZE;
		si->procs = nr_threads; si->mem_unit = 1;
		ret = 0;
		break;
	}
	SYS(97) /* getrlimit */ get_rlimit(a0, (void *)a1); ret = 0; break;
	SYS(160) /* setrlimit */ ret = 0; break;
	SYS(302) /* prlimit64 */ if (a3) get_rlimit(a1, (void *)a3); ret = 0; break;
	SYS(98) /* getrusage */ {
		memset((void *)a1, 0, 144);
		u64 ns = a0 == 1 /* this thread */ ? t->cpu_ns + (now_ns() - t->last_run) : a0 == 0 ? sched_process_ns() : 0;
		((struct timeval *)a1)->sec = ns / 1000000000UL; ((struct timeval *)a1)->usec = ns % 1000000000UL / 1000;
		((u64 *)a1)[4] = vm_resident_pages() * PAGE_SIZE / 1024; /* ru_maxrss */
		ret = 0;
		break;
	}
	SYS(324) /* membarrier */ ret = a0 == 0 ? 0 : 0; break;
	SYS(135) /* personality */ ret = 0; break;
	SYS(125) SYS(126) /* capget capset */ ret = 0; break;
	SYS(1000) SYS(1001) SYS(1002) SYS(1003) SYS(1004) SYS(1005) SYS(1006) SYS(1007) SYS(1008) SYS(1009) SYS(1010) SYS(1011) SYS(1012) SYS(1013) SYS(1014) SYS(1015) SYS(1016) { extern long jk_syscall(u64, long, long, long); ret = jk_syscall(nr, a0, a1, a2); break; }
	default:
		ret = E(ENOSYS);
		if (verbose || trace_syscalls) kprintf("jkern: unimplemented syscall %lu (tid %d, rip %lx)\n", nr, t->tid, r->rcx);
	}
out:
	if (trace_syscalls) kprintf("[%d] sys %lu(%lx, %lx, %lx) = %ld\n", t->tid, nr, a0, a1, a2, ret);
	r->rax = ret;
	if (t->sigpending & ~t->sigmask) deliver_pending_signals(r);
	t->uregs = NULL;
}

void syscall_trace(int on) { trace_syscalls = on; }

void syscall_stats(void)
{
	kprintf("syscall counts:");
	for (int i = 0; i < 512; i++) if (nr_counts[i]) kprintf(" %d:%lu", i, nr_counts[i]);
	kprintf("\n");
}
