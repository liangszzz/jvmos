/* SMP: per-CPU state, the giant kernel lock, AP bring-up (INIT-SIPI), IPIs, TLB shootdown.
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
static bool bkl_unfair;
static volatile int bkl_owner; /* the CPU that took the lock last */
#define PV_CHECK 256 /* rounds of a wait loop between two looks at what the host is running */
static inline bool bkl_try(void)
{
	u32 s = __atomic_load_n(&bkl_serving, __ATOMIC_ACQUIRE);
	return __atomic_load_n(&bkl_next, __ATOMIC_RELAXED) == s &&
		__atomic_compare_exchange_n(&bkl_next, &s, s + 1, false, __ATOMIC_ACQUIRE, __ATOMIC_RELAXED);
}
volatile u64 stat_bkl_acq, stat_bkl_cont, stat_bkl_spins, stat_ipis, stat_shootdowns, stat_pv_flushes, stat_pv_yields;

/* A CPU that waits for the lock has interrupts off and cannot take the shootdown IPI, so it
   answers shootdown requests from the wait loop. */
static inline void tlb_poll(void)
{
	u64 req = tlb_req_mask;
	if (!req) return;
	u32 id = this_cpu()->id;
	if (req & (1UL << id)) {
		write_cr3(read_cr3());
		__atomic_fetch_and(&tlb_req_mask, ~(1UL << id), __ATOMIC_RELEASE);
		/* Stopped by the host between the two lines above, this CPU may have been answered for (pv_tlb_flush), and what
		   it cleared was the next request: whatever the TLB took in since the first flush must not reach user code. */
		write_cr3(read_cr3());
	}
}

/* lock profile (jv.stats>=3): who takes the lock, by return address */
volatile int bkl_prof;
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
	u32 t = bkl_unfair ? 0 : __atomic_fetch_add(&bkl_next, 1, __ATOMIC_ACQUIRE);
	for (u32 n = 1; bkl_unfair ? !bkl_try() : __atomic_load_n(&bkl_serving, __ATOMIC_ACQUIRE) != t; n++) {
		if (!contended) { contended = true; __atomic_fetch_add(&stat_bkl_cont, 1, __ATOMIC_RELAXED); }
		tlb_poll();
		cpu_relax();
		__atomic_fetch_add(&stat_bkl_spins, 1, __ATOMIC_RELAXED);
		if (n % PV_CHECK == 0 && pv_yield_to(bkl_owner)) __atomic_fetch_add(&stat_pv_yields, 1, __ATOMIC_RELAXED);
	}
	stat_bkl_acq++; /* we hold the lock now */
	bkl_owner = this_cpu()->id;
	if (bkl_prof) prof_add((u64)__builtin_return_address(0), contended);
}

void bkl_unlock(void) { __atomic_fetch_add(&bkl_serving, 1, __ATOMIC_RELEASE); }

void percpu_init_bsp(void)
{
	struct percpu *c = &percpus[0];
	c->self = c; c->id = 0; c->apic_id = 0; c->programmed = ~0UL;
	wrmsr(MSR_GS_BASE, (u64)c);
}

void ipi_send(int cpu, int vec)
{
	stat_ipis++;
	lapic_ipi(percpus[cpu].apic_id, 0x4000 | vec);
}

void tlb_shootdown(void)
{
	struct percpu *me = this_cpu();
	write_cr3(read_cr3());
	if (online_mask == 1) return;
	stat_shootdowns++;
	/* a CPU in its idle thread, halted or polling, touches no user memory: context_switch flushes before it does */
	u64 targets = 0, idle = idle_mask | poll_mask;
	for (int i = 0; i < smp_ncpu; i++) {
		if (i == (int)me->id || !(online_mask & (1UL << i))) continue;
		if (idle & (1UL << i)) percpus[i].tlb_flush_pending = true; /* flushed when it runs a thread */
		else if (pv_tlb_flush(i)) stat_pv_flushes++; /* waiting for a vCPU that is not running takes a host time slice */
		else targets |= 1UL << i;
	}
	if (!targets) return;
	__atomic_store_n(&tlb_req_mask, targets, __ATOMIC_SEQ_CST);
	for (int i = 0; i < smp_ncpu; i++)
		if (targets & (1UL << i)) ipi_send(i, VEC_TLB);
	for (u32 n = 1; (targets = __atomic_load_n(&tlb_req_mask, __ATOMIC_ACQUIRE)); n++) {
		cpu_relax();
		if (n % PV_CHECK) continue;
		/* one that the host has stopped since it was asked: the host flushes for it, and its IPI finds nothing to do */
		for (int i = 0; i < smp_ncpu; i++)
			if ((targets & (1UL << i)) && pv_tlb_flush(i)) { __atomic_fetch_and(&tlb_req_mask, ~(1UL << i), __ATOMIC_SEQ_CST); stat_pv_flushes++; }
	}
}

/* ---------------- application processors ---------------- */
extern char ap_tramp_start[], ap_tramp_end[];
#define AP_PHYS 0x10000UL

static void udelay_ns(u64 ns)
{
	u64 t = now_ns();
	while (now_ns() - t < ns) cpu_relax();
}

/* entered from the trampoline in 64-bit mode on the idle thread's kernel stack, IF=0 */
void ap_main(u32 id)
{
	struct percpu *c = &percpus[id];
	wrmsr(MSR_GS_BASE, (u64)c);
	enable_cpu_features();
	xsave_cpu_init();
	cpu_traps_init(id);
	syscall_init();
	time_init_ap();
	lapic_init();
	c->apic_id = lapic_id(); /* IPIs go to the real APIC id */
	c->cur = c->idle;
	c->kstack_top = c->idle->kstack_top;
	c->idle->on_cpu = id;
	extern void tss_set_ist(u64 ist1, u64 ist2);
	tss_set_ist(c->idle->istack_top, c->idle->pfstack_top);
	__atomic_fetch_or(&online_mask, 1UL << id, __ATOMIC_SEQ_CST);
	bkl_lock(); /* IF=0 means "holding the lock": wait until the boot CPU lets go */
	idle_loop();
}

void smp_boot(void)
{
	if (smp_ncpu > MAX_CPUS) smp_ncpu = MAX_CPUS;
	u32 a, b, cx, d;
	cpuid(1, 0, &a, &b, &cx, &d);
	bkl_unfair = cx >> 31; /* "running under a hypervisor"; only this CPU runs yet, and both ways use the same counters */
	for (int i = 1; i < smp_ncpu; i++) {
		struct percpu *c = &percpus[i];
		extern u32 acpi_apic_ids[];
		extern int acpi_ncpu;
		u32 apic = i < acpi_ncpu ? acpi_apic_ids[i] : (u32)i; /* without ACPI: ids 0..n-1 (QEMU) */
		c->self = c; c->id = i; c->apic_id = apic; c->programmed = ~0UL;
		struct thread *idle = sched_make_idle(i);
		tss_install(i);
		memcpy((void *)AP_PHYS, ap_tramp_start, ap_tramp_end - ap_tramp_start);
		*(volatile u64 *)(AP_PHYS + 0xfe0) = idle->kstack_top;
		*(volatile u32 *)(AP_PHYS + 0xfe8) = i;
		lapic_ipi(apic, 0x4500);                                  /* INIT, level assert */
		udelay_ns(10000000);
		for (int k = 0; k < 2; k++) {
			lapic_ipi(apic, 0x4600 | (AP_PHYS >> 12));              /* SIPI */
			udelay_ns(1000000);
		}
		u64 t = now_ns();
		while (!(online_mask & (1UL << i)) && now_ns() - t < 1000000000UL) cpu_relax();
		if (!(online_mask & (1UL << i))) {
			kprintf("jvmos: cpu %d did not start\n", i);
			smp_ncpu = i; /* CPUs are brought up in order: use what we have */
			break;
		}
	}
	kprintf("jvmos: %d cpu(s) online\n", smp_ncpu);
}
