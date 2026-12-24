/* IDT, TSS, IOAPIC, exceptions, signal delivery */
#include "kernel.h"

struct idt_entry { u16 off0, sel; u8 ist, type; u16 off1; u32 off2, zero; } __attribute__((packed));
struct tss { u32 r0; u64 rsp[3]; u64 r1; u64 ist[7]; u64 r2; u16 r3, iomap; } __attribute__((packed));

static struct idt_entry idt[256] __attribute__((aligned(16)));
static struct tss tss[MAX_CPUS] __attribute__((aligned(16)));
static u8 ist3_stack[MAX_CPUS][16384] __attribute__((aligned(16)));
extern void tlb_ipi_entry(void);
extern u64 isr_table[256];
extern u64 gdt[];
static void (*irq_handlers[256])(int);
volatile u64 stat_irqs;

void tss_set_ist(u64 ist1, u64 ist2) { struct tss *t = &tss[this_cpu()->id]; t->ist[0] = ist1; t->ist[1] = ist2; }

void idt_init(void)
{
	for (int i = 0; i < 256; i++) {
		u64 a = isr_table[i];
		idt[i].off0 = a; idt[i].off1 = a >> 16; idt[i].off2 = a >> 32;
		idt[i].sel = 0x08; idt[i].type = 0x8E; idt[i].zero = 0;
		idt[i].ist = 1;
	}
	idt[14].ist = 2;
	idt[2].ist = 3; idt[8].ist = 3; idt[18].ist = 3;
	{ u64 a = (u64)tlb_ipi_entry; idt[VEC_TLB].off0 = a; idt[VEC_TLB].off1 = a >> 16; idt[VEC_TLB].off2 = a >> 32; }
	tss_install(0);
	struct { u16 l; u64 b; } __attribute__((packed)) p = { sizeof idt - 1, (u64)idt };
	__asm__ volatile("lidt %0" ::"m"(p));
	__asm__ volatile("ltr %w0" ::"r"(0x28));
	/* mask the 8259s */
	outb(0x21, 0xff); outb(0xa1, 0xff);
	{ /* firmware may leave I/O APIC lines open (QEMU direct boot does not): mask them all, drivers open theirs */
		extern void ioapic_mask_all(void);
		ioapic_mask_all();
	}
}

/* each CPU has its own TSS (IST stacks differ per thread and per CPU) and descriptor */
void tss_install(int cpu)
{
	struct tss *t = &tss[cpu];
	t->ist[2] = (u64)ist3_stack[cpu] + sizeof ist3_stack[cpu];
	t->iomap = sizeof *t;
	u64 base = (u64)t, lim = sizeof *t - 1;
	gdt[5 + 2 * cpu] = (lim & 0xffff) | ((base & 0xffffff) << 16) | (0x89UL << 40) | (((lim >> 16) & 0xf) << 48) | (((base >> 24) & 0xff) << 56);
	gdt[6 + 2 * cpu] = base >> 32;
}

void cpu_traps_init(int cpu)
{
	struct { u16 l; u64 b; } __attribute__((packed)) p = { sizeof idt - 1, (u64)idt };
	__asm__ volatile("lidt %0" ::"m"(p));
	__asm__ volatile("ltr %w0" ::"r"((u16)(0x28 + 16 * cpu)));
}

void irq_register(int vector, void (*fn)(int)) { irq_handlers[vector] = fn; }

#define IOAPIC ((volatile u32 *)0xfec00000UL)
static void ioapic_write(u32 reg, u32 v) { IOAPIC[0] = reg; IOAPIC[4] = v; }
void ioapic_route(int gsi, int vector, bool level)
{
	ioapic_write(0x10 + 2 * gsi + 1, 0); /* dest apic 0 */
	ioapic_write(0x10 + 2 * gsi, vector | (level ? (1 << 15) : 0));
}

void ioapic_mask_all(void)
{
	IOAPIC[0] = 1;
	int n = ((IOAPIC[4] >> 16) & 0xff) + 1;
	for (int g = 0; g < n; g++) { ioapic_write(0x10 + 2 * g, 1 << 16); ioapic_write(0x11 + 2 * g, 0); }
}

/* level-triggered lines are masked from the IRQ until the device has been serviced */
void ioapic_mask(int gsi, bool masked)
{
	IOAPIC[0] = 0x10 + 2 * gsi;
	u32 v = IOAPIC[4];
	IOAPIC[4] = masked ? (v | (1 << 16)) : (v & ~(1u << 16));
}

static void dump_regs(struct regs *r)
{
	kprintf("  rip %016lx rsp %016lx rflags %lx vec %lu err %lx cr2 %lx\n", r->rip, r->rsp, r->rflags, r->vec, r->err, read_cr2());
	kprintf("  rax %016lx rbx %016lx rcx %016lx rdx %016lx\n", r->rax, r->rbx, r->rcx, r->rdx);
	kprintf("  rsi %016lx rdi %016lx rbp %016lx r8  %016lx\n", r->rsi, r->rdi, r->rbp, r->r8);
	kprintf("  r9  %016lx r10 %016lx r11 %016lx r12 %016lx\n", r->r9, r->r10, r->r11, r->r12);
	kprintf("  r13 %016lx r14 %016lx r15 %016lx tid %d\n", r->r13, r->r14, r->r15, current ? current->tid : -1);
}

static inline bool user_rip(u64 rip) { return rip >= USER_BASE; }

extern void timer_irq(void);
extern void sched_tick(void);

void interrupt_dispatch(struct regs *r)
{
	u64 v = r->vec;
	if (v == VEC_TIMER || v == VEC_RESCHED) lapic_eoi(); /* an exit to the host: not under the lock */
	if (r->rflags & 0x200) bkl_lock(); /* the interrupted context ran unlocked; ret_to_frame unlocks */
	if (v == 14) {
		u64 addr = read_cr2();
		if (vm_fault(addr, r->err) == 0) return;
		if (user_rip(r->rip) || addr >= USER_BASE) {
			if (!user_rip(r->rip)) {
				kprintf("jvmos: kernel fault on user address %lx (rip %lx)\n", addr, r->rip);
				dump_regs(r);
				panic("bad user pointer");
			}
			force_signal(r, 11, (r->err & 1) ? 2 : 1, addr);
			deliver_pending_signals(r);
			return;
		}
		kprintf("jvmos: kernel page fault at %lx\n", addr);
		dump_regs(r);
		panic("page fault");
	}
	if (v < 32) {
		if (user_rip(r->rip)) {
			int sig = 11, code = 0x80; u64 addr = 0;
			switch (v) {
			case 0: sig = 8; code = 1; addr = r->rip; break; /* SIGFPE FPE_INTDIV */
			case 16: case 19: sig = 8; code = 0; addr = r->rip; break;
			case 6: sig = 4; code = 1; addr = r->rip; break; /* SIGILL ILL_ILLOPC */
			case 3: sig = 5; code = 0x80; break;
			case 13: sig = 11; code = 0x80; break;
			}
			force_signal(r, sig, code, addr);
			deliver_pending_signals(r);
			return;
		}
		crash_lock();
		kprintf("jvmos: exception %lu in kernel on cpu %d\n", v, this_cpu()->id);
		dump_regs(r);
		panic("exception");
	}
	stat_irqs++;
	if (v == VEC_TIMER) {
		timer_irq();
	} else if (v == VEC_SPURIOUS) {
		return;
	} else if (v == VEC_RESCHED) {
		/* the point is the sched_tick below */
	} else {
		if (irq_handlers[v]) irq_handlers[v](v);
		lapic_eoi();
	}
	sched_tick();
	if (user_rip(r->rip)) deliver_pending_signals(r);
}

/* ---------------- signals ---------------- */
struct ksigaction { u64 handler, flags, restorer, mask; };
static struct ksigaction sigacts[65];
#define SA_SIGINFO 4
#define SA_ONSTACK 0x08000000
#define SA_RESETHAND 0x80000000
#define SA_NODEFER 0x40000000
#define SS_ONSTACK 1
#define SS_DISABLE 2

struct siginfo { s32 signo, errno_, code, pad; u64 addr; u8 rest[128 - 24]; };
struct sigcontext {
	u64 r8, r9, r10, r11, r12, r13, r14, r15, rdi, rsi, rbp, rbx, rdx, rax, rcx, rsp, rip, eflags;
	u16 cs, gs, fs, ss;
	u64 err, trapno, oldmask, cr2, fpstate, reserved[8];
};
struct ucontext {
	u64 flags, link;
	u64 ss_sp; s32 ss_flags, pad; u64 ss_size;
	struct sigcontext mc;
	u64 sigmask;
};
struct rt_sigframe { u64 pretcode; struct ucontext uc; struct siginfo info; };


int sig_trace;
void force_signal(struct regs *r, int sig, int code, u64 addr)
{
	(void)r;
	struct thread *t = current;
	struct ksigaction *a = &sigacts[sig];
	if (a->handler <= 1 || (t->sigmask & (1UL << (sig - 1)))) {
		/* default action for a synchronous fault: the process dies */
		kprintf("jvmos: fatal signal %d (code %d addr %lx) in thread %d\n", sig, code, addr, t->tid);
		dump_regs(r);
		poweroff(128 + sig);
	}
	t->sig_code[sig] = code; t->sig_addr[sig] = addr;
	if (sig_trace) kprintf("sig: tid %d sig %d code %d addr %lx rip %lx\n", t->tid, sig, code, addr, r->rip);
	t->sigpending |= 1UL << (sig - 1);
}

extern void fpu_save(u8 *a);
extern void fpu_restore(u8 *a);

static void setup_frame(struct regs *r, int sig)
{
	struct thread *t = current;
	struct ksigaction *a = &sigacts[sig];
	u64 sp = r->rsp - 128;
	if ((a->flags & SA_ONSTACK) && t->altstack_size && !(t->altstack_flags & SS_DISABLE) &&
	    !(r->rsp >= t->altstack_sp && r->rsp < t->altstack_sp + t->altstack_size))
		sp = t->altstack_sp + t->altstack_size;
	u64 top = sp;
	sp -= xsave_size;
	sp = ALIGN_DOWN(sp, 64);
	u64 fpstate = sp;
	sp -= sizeof(struct rt_sigframe);
	sp = ALIGN_DOWN(sp, 16) - 8;
	/* fault the frame in now: a nested #PF on the #PF stack would clobber this frame */
	for (u64 pa = ALIGN_DOWN(sp, PAGE_SIZE); pa < top; pa += PAGE_SIZE)
		if (vm_fault(pa, 2) < 0) { kprintf("jvmos: no stack for signal %d\n", sig); poweroff(128 + sig); }
	memset((void *)fpstate + 512, 0, 64); /* xsave header must be sane */
	fpu_save((u8 *)fpstate);
	struct rt_sigframe *f = (void *)sp;
	memset(f, 0, sizeof *f);
	f->pretcode = a->restorer;
	f->uc.ss_sp = t->altstack_sp; f->uc.ss_size = t->altstack_size; f->uc.ss_flags = t->altstack_flags;
	struct sigcontext *m = &f->uc.mc;
	m->r8 = r->r8; m->r9 = r->r9; m->r10 = r->r10; m->r11 = r->r11; m->r12 = r->r12; m->r13 = r->r13;
	m->r14 = r->r14; m->r15 = r->r15; m->rdi = r->rdi; m->rsi = r->rsi; m->rbp = r->rbp; m->rbx = r->rbx;
	m->rdx = r->rdx; m->rax = r->rax; m->rcx = r->rcx; m->rsp = r->rsp; m->rip = r->rip; m->eflags = r->rflags;
	m->cs = 0x33; m->ss = 0x2b; /* what user code expects to see */
	m->err = r->vec < 32 ? r->err : 0; m->trapno = r->vec < 32 ? r->vec : 0;
	m->oldmask = t->sigmask; m->cr2 = t->sig_addr[sig]; m->fpstate = fpstate;
	f->uc.sigmask = t->sigmask;
	f->info.signo = sig; f->info.code = t->sig_code[sig]; f->info.addr = t->sig_addr[sig];
	t->sigmask |= a->mask;
	if (!(a->flags & SA_NODEFER)) t->sigmask |= 1UL << (sig - 1);
	u64 handler = a->handler;
	if (a->flags & SA_RESETHAND) a->handler = 0;
	r->rip = handler; r->rsp = sp;
	r->rdi = sig; r->rsi = (u64)&f->info; r->rdx = (u64)&f->uc; r->rax = 0;
	r->rflags &= ~(0x400UL | 0x100UL); /* DF, TF */
	t->sig_code[sig] = 0; t->sig_addr[sig] = 0;
}

void deliver_pending_signals(struct regs *r)
{
	struct thread *t = current;
	u64 p;
	while ((p = t->sigpending & ~t->sigmask)) {
		int sig = __builtin_ctzl(p) + 1;
		t->sigpending &= ~(1UL << (sig - 1));
		struct ksigaction *a = &sigacts[sig];
		if (a->handler == 1) continue; /* SIG_IGN */
		if (a->handler == 0) {
			if (sig == 17 || sig == 23 || sig == 28) continue; /* CHLD URG WINCH: ignore */
			kprintf("jvmos: thread %d killed by signal %d\n", t->tid, sig);
			poweroff(128 + sig);
		}
		setup_frame(r, sig);
	}
}

long sys_rt_sigaction(int sig, const void *act, void *oact, size_t sz)
{
	(void)sz;
	if (sig < 1 || sig > 64 || sig == 9 || sig == 19) return act ? -22 : 0;
	if (oact) memcpy(oact, &sigacts[sig], sizeof(struct ksigaction));
	if (act) memcpy(&sigacts[sig], act, sizeof(struct ksigaction));
	return 0;
}

long sys_rt_sigprocmask(int how, const u64 *set, u64 *oset, size_t sz)
{
	(void)sz;
	struct thread *t = current;
	if (oset) *oset = t->sigmask;
	if (set) {
		u64 s = *set & ~((1UL << 8) | (1UL << 18)); /* KILL, STOP */
		if (how == 0) t->sigmask |= s;
		else if (how == 1) t->sigmask &= ~s;
		else if (how == 2) t->sigmask = s;
		else return -22;
	}
	return 0;
}

long sys_sigaltstack(const void *ss_, void *oss_)
{
	struct thread *t = current;
	struct { u64 sp; s32 flags, pad; u64 size; } *ss = (void *)ss_, *oss = oss_;
	if (oss) { oss->sp = t->altstack_sp; oss->size = t->altstack_size; oss->flags = t->altstack_size ? t->altstack_flags : SS_DISABLE; }
	if (ss) {
		if (ss->flags & SS_DISABLE) { t->altstack_size = 0; t->altstack_flags = SS_DISABLE; }
		else { t->altstack_sp = ss->sp; t->altstack_size = ss->size; t->altstack_flags = 0; }
	}
	return 0;
}

long sys_rt_sigreturn(struct regs *r)
{
	struct thread *t = current;
	struct ucontext *uc = (void *)r->rsp; /* the restorer's ret popped pretcode */
	struct sigcontext *m = &uc->mc;
	r->r8 = m->r8; r->r9 = m->r9; r->r10 = m->r10; r->r11 = m->r11; r->r12 = m->r12; r->r13 = m->r13;
	r->r14 = m->r14; r->r15 = m->r15; r->rdi = m->rdi; r->rsi = m->rsi; r->rbp = m->rbp; r->rbx = m->rbx;
	r->rdx = m->rdx; r->rax = m->rax; r->rcx = m->rcx; r->rsp = m->rsp; r->rip = m->rip;
	r->rflags = (m->eflags & 0xcd5) | 0x202;
	t->sigmask = uc->sigmask & ~((1UL << 8) | (1UL << 18));
	if (m->fpstate) fpu_restore((u8 *)m->fpstate);
	if (sig_trace) kprintf("sigreturn: tid %d -> rip %lx rsp %lx\n", t->tid, r->rip, r->rsp);
	return r->rax;
}

long sys_tgkill(int tgid, int tid, int sig)
{
	(void)tgid;
	struct thread *t = find_thread(tid);
	if (!t) return -3; /* ESRCH */
	if (sig == 0) return 0;
	if (sig < 1 || sig > 64) return -22;
	if (!(t->sigpending & (1UL << (sig - 1)))) { t->sig_code[sig] = -6 /* SI_TKILL */; t->sig_addr[sig] = 0; }
	t->sigpending |= 1UL << (sig - 1);
	/* running on another CPU: an IPI makes it deliver the signal when the interrupt returns */
	if (t->on_cpu >= 0 && t->on_cpu != (int)this_cpu()->id) ipi_resched(t->on_cpu);
	if (t->state == T_BLOCKED && !(t->sigmask & (1UL << (sig - 1))) && t->futex_addr) wake(t, 2);
	else if (t->state == T_BLOCKED && !(t->sigmask & (1UL << (sig - 1))) && t->wake_at && !t->waiting_on) wake(t, 2);
	return 0;
}
