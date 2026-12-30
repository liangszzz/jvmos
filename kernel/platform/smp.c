/* SMP: per-CPU state and the giant kernel lock (starting the other CPUs, IPIs and TLB flushes: x86/smp.c, arm64/smp.c).
 *
 * Locking model: see the comment on irq_save() in kernel.h. One ticket lock (the "giant lock")
 * protects all kernel data; it is held exactly while a CPU runs with interrupts off. Everything
 * that runs with interrupts on (user code) runs in
 * parallel on all CPUs. */
#include "kernel.h"

struct percpu percpus[MAX_CPUS];
int smp_ncpu = 1;
volatile u64 online_mask = 1; /* CPU 0 */
volatile u64 idle_mask;       /* CPUs in the idle loop (bit set under the lock, before it is dropped) */
volatile u64 tlb_req_mask;    /* CPUs that still have to flush for the current shootdown */

/* ticket lock; the boot CPU starts out holding ticket 0 (it boots with IF=0) */
static volatile u32 bkl_next = 1, bkl_serving = 0;
/* In a virtual machine the lock is not handed out in order: the next in line may be a vCPU the host is not running,
   and everybody behind it would wait for the host's scheduler, at every handover. There a CPU takes a ticket only
   when it is served at once, so whoever is running gets the lock. */
bool bkl_unfair;
static inline bool bkl_try(void)
{
	u32 s = __atomic_load_n(&bkl_serving, __ATOMIC_ACQUIRE);
	return __atomic_load_n(&bkl_next, __ATOMIC_RELAXED) == s &&
		__atomic_compare_exchange_n(&bkl_next, &s, s + 1, false, __ATOMIC_ACQUIRE, __ATOMIC_RELAXED);
}
volatile u64 stat_bkl_acq, stat_bkl_cont, stat_bkl_spins, stat_ipis, stat_shootdowns, stat_pv_flushes;

void arch_lock_poll(void); /* called while a CPU waits for the lock with interrupts off */

/* lock profile (jv.stats>=3): who takes the lock, by return address */
volatile int bkl_prof;
/* TSC ticks all CPUs together waited for the lock, and ticks it was held (jv.stats>=3) */
volatile u64 stat_bkl_wait, stat_bkl_held;
static u64 held_since;
static struct { u64 addr, n, cont; } prof[256];
static void prof_add(u64 a, bool cont)
{
	u32 h = (a >> 2) * 2654435761u >> 24;
	for (int i = 0; i < 256; i++) {
		u32 j = (h + i) & 255;
		if (prof[j].addr == a || !prof[j].addr) { prof[j].addr = a; prof[j].n++; prof[j].cont += cont; return; }
	}
}
void bkl_prof_dump(void)
{
	for (int k = 0; k < 8; k++) {
		int b = -1;
		for (int i = 0; i < 256; i++) if (prof[i].addr && (b < 0 || prof[i].n > prof[b].n)) b = i;
		if (b < 0 || !prof[b].n) break;
		kprintf("jvmos-lockprof: %lx n=%lu contended=%lu\n", prof[b].addr, prof[b].n, prof[b].cont);
		prof[b].n = 0;
	}
	memset(prof, 0, sizeof prof);
}

void bkl_lock(void)
{
	bool contended = false;
	u64 t0 = bkl_prof ? cycles() : 0;
	u32 t = bkl_unfair ? 0 : __atomic_fetch_add(&bkl_next, 1, __ATOMIC_ACQUIRE);
	while (bkl_unfair ? !bkl_try() : __atomic_load_n(&bkl_serving, __ATOMIC_ACQUIRE) != t) {
		if (!contended) { contended = true; __atomic_fetch_add(&stat_bkl_cont, 1, __ATOMIC_RELAXED); }
		arch_lock_poll();
		cpu_relax();
		__atomic_fetch_add(&stat_bkl_spins, 1, __ATOMIC_RELAXED);
	}
	stat_bkl_acq++; /* we hold the lock now */
	if (bkl_prof) {
		held_since = cycles();
		if (contended && t0) stat_bkl_wait += held_since - t0;
		prof_add((u64)__builtin_return_address(0), contended);
	}
}

void bkl_unlock(void)
{
	if (bkl_prof && held_since) { stat_bkl_held += cycles() - held_since; held_since = 0; }
	__atomic_fetch_add(&bkl_serving, 1, __ATOMIC_RELEASE);
	/* What makes a virtual machine exit to the host takes longer than most of what the lock protects: it is noted under
	   the lock and done here. Interrupts are still off, so nothing on this CPU comes in between. */
	struct percpu *c = this_cpu();
	if (c->timer_due) timer_write();
	while (c->kick_due) {
		int i = __builtin_ctzl(c->kick_due);
		c->kick_due &= c->kick_due - 1;
		ipi_send(i, VEC_RESCHED);
	}
}

void ipi_resched(int cpu) { this_cpu()->kick_due |= 1UL << cpu; }

