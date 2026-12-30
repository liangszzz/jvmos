/* x86 SMP: per-CPU base, IPIs through the local APIC, TLB shootdown, start of the other CPUs (INIT-SIPI). */
#include "kernel.h"

/* A CPU that waits for the lock has interrupts off and cannot take the shootdown IPI, so it
   answers shootdown requests from the wait loop. */
void arch_lock_poll(void)
{
	u64 req = tlb_req_mask;
	if (!req) return;
	u32 id = this_cpu()->id;
	if (req & (1UL << id)) {
		write_cr3(read_cr3());
		__atomic_fetch_and(&tlb_req_mask, ~(1UL << id), __ATOMIC_RELEASE);
	}
}

void percpu_init_bsp(void)
{
	struct percpu *c = &percpus[0];
	c->self = c; c->id = 0; c->apic_id = 0; c->programmed = ~0UL;
	wrmsr(MSR_GS_BASE, (u64)c);
}

void ipi_send(int cpu, int vec)
{
	__atomic_fetch_add(&stat_ipis, 1, __ATOMIC_RELAXED);
	lapic_ipi(percpus[cpu].apic_id, 0x4000 | vec);
}

void tlb_shootdown(void)
{
	struct percpu *me = this_cpu();
	write_cr3(read_cr3());
	if (online_mask == 1) return;
	stat_shootdowns++;
	/* a CPU in its idle thread, halted, polling or just woken, touches no user memory: context_switch flushes before it does */
	u64 targets = 0, idle = idle_mask | poll_mask | waking_mask;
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
	while (__atomic_load_n(&tlb_req_mask, __ATOMIC_ACQUIRE)) cpu_relax();
}

/* ---------------- application processors ---------------- */
extern bool bkl_unfair; /* smp.c */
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
