/* Linux x86_64 syscall ABI for the ring-0 process: platform calls are served here, files and sockets by the
 * native file layer (fs.c). */
#include "kernel.h"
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
struct timespec { s64 sec, nsec; };
struct timeval { s64 sec, usec; };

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
	extern void jv_shutdown(int code);
	jv_shutdown(code);
}

long sys_tgkill(int tgid, int tid, int sig);

#define SYS(n) case n:
/* buffers the file layer copies to/from are faulted into file mappings first */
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

volatile u64 sc_hist[512], clk_tid[1024];
/* Reading a clock needs no kernel data, so it does not take the giant lock (a third to a half of all system calls of a
   busy JVM). Called with interrupts off and without the lock; true: done, return to the caller as it is. */
bool syscall_fast(struct regs *r)
{
	if (r->rax != 228 || !(r->rflags & 0x200) || trace_syscalls) return false;
	u32 id = r->rdi;
	if (id > 7 || id == 2 || id == 3) return false; /* CPU time clocks */
	struct thread *t = current;
	if (bkl_prof) { sc_hist[228]++; if (t->tid < 1024) clk_tid[t->tid]++; }
	u64 ns = id == 0 || id == 5 ? wall_ns() : now_ns();
	struct timespec *ts = (void *)r->rsi;
	/* The store can fault, and a fault with interrupts off would count as one under the lock: allow interrupts, as in
	   the caller. This thread may move to another CPU here. */
	__asm__ volatile("sti" ::: "memory");
	ts->sec = ns / 1000000000UL; ts->nsec = ns % 1000000000UL;
	__asm__ volatile("cli" ::: "memory");
	if (t->sigpending & ~t->sigmask) return false; /* came in meanwhile, was not delivered into kernel code: the slow way does */
	r->rax = 0;
	return true;
}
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
	{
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
	SYS(102) SYS(107) /* get[e]uid */ { extern int proc_uid; ret = proc_uid; break; }
	SYS(104) SYS(108) /* get[e]gid */ { extern int proc_gid; ret = proc_gid; break; }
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
		strcpy(u, "Linux"); { extern char hostname[]; strcpy(u + 65, hostname); } strcpy(u + 130, "6.18.0-jvmos");
		strcpy(u + 195, "#1 jvmos"); strcpy(u + 260, "x86_64"); strcpy(u + 325, "(none)");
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
	SYS(1000) SYS(1001) SYS(1002) SYS(1003) SYS(1004) SYS(1005) SYS(1006) SYS(1007) SYS(1008) SYS(1009) SYS(1010) SYS(1011) SYS(1012) SYS(1013) SYS(1014) SYS(1015) SYS(1016) SYS(1017) { extern long jv_syscall(u64, long, long, long); ret = jv_syscall(nr, a0, a1, a2); break; }
	default:
		ret = E(ENOSYS);
		if (verbose || trace_syscalls) kprintf("jvmos: unimplemented syscall %lu (tid %d, rip %lx)\n", nr, t->tid, r->rcx);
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
