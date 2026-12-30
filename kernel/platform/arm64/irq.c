/* arm64: exceptions, the GICv3, signal frames */
#include "kernel.h"

static void (*irq_handlers[NR_VECTORS])(int);
volatile u64 stat_irqs;

/* ---------------- GICv3 ---------------- */
#define ICC_IAR1 S3_0_C12_C12_0
#define ICC_EOIR1 S3_0_C12_C12_1
#define ICC_CTLR S3_0_C12_C12_4
#define ICC_SRE S3_0_C12_C12_5
#define ICC_IGRPEN1 S3_0_C12_C12_7
#define ICC_PMR S3_0_C4_C6_0
#define ICC_BPR1 S3_0_C12_C12_3

static u64 gicd, gicr[MAX_CPUS]; /* gicr: the redistributor of each of our CPUs */
static inline u32 r32(u64 a) { return *(volatile u32 *)a; }
static inline void w32(u64 a, u32 v) { *(volatile u32 *)a = v; }
static inline u64 r64(u64 a) { return *(volatile u64 *)a; }

u64 gicr_base(int cpu) { return gicr[cpu]; }
void irq_register(int vector, void (*fn)(int)) { irq_handlers[vector] = fn; }

static void gicd_wait(void) { while (r32(gicd) & (1u << 31)) cpu_relax(); }
static void gicr_wait(u64 r) { while (r32(r) & (1u << 3)) cpu_relax(); }
static u32 mpidr_aff(void) { u64 m = sysreg_read(mpidr_el1); return (m & 0xffffff) | (m >> 32 & 0xff) << 24; }

/* the distributor, once: everything off, group 1, to CPU 0 */
void traps_init(void)
{
	gicd = dev_map(machine.gicd, 0x10000);
	w32(gicd, 0); gicd_wait();
	int n = ((r32(gicd + 4) & 31) + 1) * 32;
	if (n > 1020) n = 1020;
	for (int i = 32; i < n; i += 32) { w32(gicd + 0x180 + i / 8, ~0u); w32(gicd + 0x80 + i / 8, ~0u); }
	for (int i = 32; i < n; i += 4) w32(gicd + 0x400 + i, 0xa0a0a0a0);
	gicd_wait();
	w32(gicd, 1 << 4 | 1 << 1 | 1 << 0); /* affinity routing, group 1 */
	gicd_wait();
	u32 a = mpidr_aff();
	for (int i = 32; i < n; i++) *(volatile u64 *)(gicd + 0x6000 + 8 * i) = (a & 0xffffff) | (u64)(a >> 24) << 32;
}

void gic_enable(int id)
{
	u64 b = id < 32 ? gicr[this_cpu()->id] + 0x10000 : gicd;
	w32(b + 0x100 + id / 32 * 4, 1u << (id % 32));
}

/* a shared interrupt of a device goes to CPU 0; the vector is its number */
void irq_route(int id, int vector, bool level)
{
	(void)vector;
	u64 f = irq_save(), c = gicd + 0xc00 + id / 16 * 4;
	u32 bit = 2u << (id % 16 * 2);
	w32(c, level ? r32(c) & ~bit : r32(c) | bit);
	gic_enable(id);
	irq_restore(f);
}

/* redistributor and CPU interface of the calling CPU */
void gic_cpu_init(int cpu)
{
	u32 aff = mpidr_aff();
	u64 base = dev_map(machine.gicr, machine.gicr_size), r = 0;
	for (u64 o = 0; o < machine.gicr_size; o += 0x20000) {
		u64 t = r64(base + o + 8);
		if (t >> 32 == aff) { r = base + o; break; }
		if (t & 16) break; /* last */
	}
	if (!r) panic("no GIC redistributor for cpu %d (affinity %x)", cpu, aff);
	gicr[cpu] = r;
	w32(r + 0x14, r32(r + 0x14) & ~2u); /* awake */
	while (r32(r + 0x14) & 4) cpu_relax();
	u64 s = r + 0x10000;
	w32(s + 0x180, ~0u);
	w32(s + 0x80, ~0u);
	for (int i = 0; i < 32; i += 4) w32(s + 0x400 + i, 0xa0a0a0a0);
	gicr_wait(r);
	sysreg_write(ICC_SRE, sysreg_read(ICC_SRE) | 1);
	isb();
	sysreg_write(ICC_PMR, 0xf0);
	sysreg_write(ICC_BPR1, 0);
	sysreg_write(ICC_CTLR, 0); /* EOI drops the priority and deactivates */
	sysreg_write(ICC_IGRPEN1, 1);
	isb();
	w32(s + 0x100, 1u << VEC_RESCHED | 1u << VEC_TIMER);
}

/* ---------------- exceptions ---------------- */
void dump_regs(struct regs *r)
{
	kprintf("  pc %016lx sp %016lx pstate %lx esr %lx far %lx tid %d\n", r->pc, r->sp, r->pstate, r->esr, sysreg_read(far_el1), current ? current->tid : -1);
	for (int i = 0; i < 31; i += 4) {
		for (int j = i; j < i + 4 && j < 31; j++) kprintf("  x%d%s %016lx", j, j < 10 ? " " : "", r->x[j]);
		kprintf("\n");
	}
}

extern void timer_irq(void);
extern void timer_quiet(void);

void bad_dispatch(struct regs *r, u64 far)
{
	crash_lock();
	kprintf("jvmos: unexpected exception (esr %lx far %lx)\n", r->esr, far);
	dump_regs(r);
	panic("exception");
}

/* data and instruction aborts, undefined instructions, alignment, breakpoints */
void sync_dispatch(struct regs *r, u64 far)
{
	u32 ec = r->esr >> 26 & 63, fsc = r->esr & 63;
	bool user = regs_from_user(r);
	if (regs_irqs_on(r)) bkl_lock(); /* the interrupted context ran unlocked; ret_to_frame unlocks */
	int sig = 4, code = 1; /* SIGILL ILL_ILLOPC: HotSpot plants undefined instructions on purpose */
	u64 addr = r->pc;
	if (ec == 0x20 || ec == 0x21 || ec == 0x24 || ec == 0x25) {
		bool fetch = ec < 0x24, perm = fsc >= 12 && fsc < 16;
		addr = far;
		if (fsc >= 4 && fsc < 16) { /* translation, access flag, permission */
			/* cache maintenance reports itself as a write: it only reads */
			u64 err = (perm ? 1 : 0) | (fetch ? 16 : (r->esr & (1 << 6)) && !(r->esr & (1 << 8)) ? 2 : 0);
			if (vm_fault(far, err) == 0) return;
			sig = 11; code = perm ? 2 : 1;
		} else { sig = 7; code = fsc == 0x21 ? 1 : 2; }
	} else if (ec == 0x22 || ec == 0x26) { sig = 7; code = 1; }   /* pc or sp misaligned */
	else if (ec == 0x3c) { sig = 5; code = 1; }                   /* brk */
	else if (ec == 0x2c) { sig = 8; code = 0; }
	if (!user) {
		crash_lock();
		kprintf("jvmos: exception in kernel on cpu %d (class %x, address %lx)\n", this_cpu()->id, ec, far);
		dump_regs(r);
		panic("exception");
	}
	force_signal(r, sig, code, addr);
	deliver_pending_signals(r);
}

void irq_dispatch(struct regs *r)
{
	u32 id = sysreg_read(ICC_IAR1) & 0xffffff;
	dsb(sy);
	bool early = id == VEC_TIMER || id == VEC_RESCHED;
	if (early) { /* an exit to the host: not under the lock */
		if (id == VEC_TIMER) timer_quiet(); /* the line is level sensitive */
		sysreg_write(ICC_EOIR1, id); isb();
	}
	if (regs_irqs_on(r)) bkl_lock();
	if (id >= 1020 && id < 1024) return; /* spurious */
	stat_irqs++;
	if (id == VEC_TIMER) timer_irq();
	else if (!early) { /* the resched interrupt: the point is the sched_tick below */
		u32 v = id >= 8192 ? LPI_VEC + (id - 8192) : id;
		if (v < NR_VECTORS && irq_handlers[v]) irq_handlers[v](v);
		sysreg_write(ICC_EOIR1, id); isb();
	}
	sched_tick();
	if (regs_from_user(r)) deliver_pending_signals(r);
}

/* ---------------- signal frames ---------------- */
struct fpsimd { u32 magic, size, fpsr, fpcr; u64 v[64]; };
struct sigcontext {
	u64 fault_address, regs[31], sp, pc, pstate;
	u8 reserved[4096] __attribute__((aligned(16)));
};
struct ucontext {
	u64 flags, link;
	u64 ss_sp; s32 ss_flags, pad; u64 ss_size;
	u64 sigmask; u8 unused[120];
	struct sigcontext mc __attribute__((aligned(16)));
};
struct rt_sigframe { struct siginfo info; struct ucontext uc; u64 fp, lr; };
extern int sig_trace;
extern char sigreturn_trampoline[];

void signal_frame(struct regs *r, int sig, struct ksigaction *a)
{
	struct thread *t = current;
	u64 sp = r->sp;
	if ((a->flags & SA_ONSTACK) && t->altstack_size && !(t->altstack_flags & SS_DISABLE) &&
	    !(r->sp >= t->altstack_sp && r->sp < t->altstack_sp + t->altstack_size))
		sp = t->altstack_sp + t->altstack_size;
	u64 top = sp;
	sp = ALIGN_DOWN(sp - sizeof(struct rt_sigframe), 16);
	for (u64 pa = ALIGN_DOWN(sp, PAGE_SIZE); pa < top; pa += PAGE_SIZE)
		if (vm_fault(pa, 2) < 0) { kprintf("jvmos: no stack for signal %d\n", sig); dump_regs(r); poweroff(128 + sig); }
	struct rt_sigframe *f = (void *)sp;
	memset(f, 0, sizeof *f);
	f->uc.ss_sp = t->altstack_sp; f->uc.ss_size = t->altstack_size; f->uc.ss_flags = t->altstack_size ? t->altstack_flags : SS_DISABLE;
	struct sigcontext *m = &f->uc.mc;
	memcpy(m->regs, r->x, sizeof m->regs);
	m->sp = r->sp; m->pc = r->pc; m->pstate = r->pstate & 0xf0000000; /* what user code expects to see: EL0 */
	m->fault_address = t->sig_addr[sig];
	struct fpsimd *fp = (void *)m->reserved;
	fpu_save((u8 *)fp);
	fp->magic = 0x46508001; fp->size = sizeof *fp;
	struct { u32 magic, size; u64 esr; } *e = (void *)(fp + 1);
	e->magic = 0x45535201; e->size = sizeof *e; e->esr = r->esr;
	f->uc.sigmask = t->sigmask;
	f->info.signo = sig; f->info.code = t->sig_code[sig]; f->info.addr = t->sig_addr[sig];
	f->fp = r->x[29]; f->lr = r->x[30];
	r->x[0] = sig; r->x[1] = (u64)&f->info; r->x[2] = (u64)&f->uc;
	r->x[29] = (u64)&f->fp;
	r->x[30] = (a->flags & 0x04000000 /* SA_RESTORER */) ? a->restorer : (u64)sigreturn_trampoline;
	r->sp = sp; r->pc = a->handler;
	r->pstate = PSTATE_USER;
}

long sys_rt_sigreturn(struct regs *r)
{
	struct thread *t = current;
	struct rt_sigframe *f = (void *)r->sp;
	struct sigcontext *m = &f->uc.mc;
	memcpy(r->x, m->regs, sizeof m->regs);
	r->sp = m->sp; r->pc = m->pc;
	r->pstate = (m->pstate & 0xf0000000) | PSTATE_USER;
	t->sigmask = f->uc.sigmask & ~((1UL << 8) | (1UL << 18));
	struct fpsimd *fp = (void *)m->reserved;
	if (fp->magic == 0x46508001) fpu_restore((u8 *)fp);
	if (sig_trace) kprintf("sigreturn: tid %d -> pc %lx sp %lx\n", t->tid, r->pc, r->sp);
	return r->x[0];
}
