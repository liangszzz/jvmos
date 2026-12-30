/* arm64 SMP: per-CPU base, interrupts between CPUs, TLB maintenance, start of the other CPUs (PSCI). */
#include "kernel.h"

void arch_lock_poll(void) {} /* TLB flushes are broadcast by the hardware: nobody waits for an answer */

extern bool bkl_unfair; /* smp.c */
void percpu_init_bsp(void)
{
	struct percpu *c = &percpus[0];
	c->self = c; c->id = 0; c->programmed = ~0UL;
	sysreg_write(tpidr_el1, c);
	set_current(NULL);
}

void ipi_send(int cpu, int vec)
{
	__atomic_fetch_add(&stat_ipis, 1, __ATOMIC_RELAXED);
	u64 m = machine.mpidr[cpu];
	dsb(ishst); /* what the interrupt is about must be visible first */
	sysreg_write(S3_0_C12_C11_5 /* ICC_SGI1R */, (m >> 32 & 0xff) << 48 | (m >> 16 & 0xff) << 32 | (m >> 8 & 0xff) << 16 |
		(m >> 4 & 0xf) << 44 | 1UL << (m & 0xf) | (u64)vec << 24);
	isb();
}

void tlb_shootdown(void)
{
	stat_shootdowns++;
	__asm__ volatile("dsb ishst; tlbi vmalle1is; dsb ish; isb" ::: "memory");
}

u64 ap_stacks[MAX_CPUS]; /* read by secondary_entry */
extern void secondary_entry(void);

void ap_main(u32 id)
{
	struct percpu *c = &percpus[id];
	sysreg_write(tpidr_el1, c);
	set_current(c->idle);
	intc_init();
	c->cur = c->idle;
	c->kstack_top = c->idle->kstack_top;
	c->idle->on_cpu = id;
	__atomic_fetch_or(&online_mask, 1UL << id, __ATOMIC_SEQ_CST);
	bkl_lock(); /* interrupts off means "holding the lock": wait until the boot CPU lets go */
	idle_loop();
}

void smp_boot(void)
{
	bkl_unfair = true; /* always a virtual machine; both ways use the same counters */
	if (smp_ncpu > MIN(MAX_CPUS, machine.ncpu)) smp_ncpu = MIN(MAX_CPUS, machine.ncpu);
	for (int i = 1; i < smp_ncpu; i++) {
		struct percpu *c = &percpus[i];
		c->self = c; c->id = i; c->programmed = ~0UL;
		struct thread *idle = sched_make_idle(i);
		ap_stacks[i] = idle->kstack_top;
		dsb(ish);
		long r = psci(0xC4000003 /* CPU_ON */, machine.mpidr[i], (u64)secondary_entry, i);
		u64 t = now_ns();
		while (!r && !(__atomic_load_n(&online_mask, __ATOMIC_ACQUIRE) & (1UL << i)) && now_ns() - t < 1000000000UL) cpu_relax();
		if (!(online_mask & (1UL << i))) {
			kprintf("jvmos: cpu %d did not start (%ld)\n", i, r);
			smp_ncpu = i;
			break;
		}
	}
	kprintf("jvmos: %d cpu(s) online\n", smp_ncpu);
}
