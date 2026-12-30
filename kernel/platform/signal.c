/* signals: actions, masks, delivery. What a signal frame looks like is up to x86/irq.c and arm64/irq.c. */
#include "kernel.h"

/* ---------------- signals ---------------- */
static struct ksigaction sigacts[65];
#define SA_SIGINFO 4
#define SA_RESETHAND 0x80000000
#define SA_NODEFER 0x40000000
#define SS_ONSTACK 1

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
	if (sig_trace) kprintf("sig: tid %d sig %d code %d addr %lx pc %lx\n", t->tid, sig, code, addr, REG_PC(r));
	t->sigpending |= 1UL << (sig - 1);
}

static void signal_enter(struct regs *r, int sig)
{
	struct thread *t = current;
	struct ksigaction *a = &sigacts[sig];
	signal_frame(r, sig, a); /* saves the signal mask as it was */
	t->sigmask |= a->mask;
	if (!(a->flags & SA_NODEFER)) t->sigmask |= 1UL << (sig - 1);
	if (a->flags & SA_RESETHAND) a->handler = 0;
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
		signal_enter(r, sig);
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
