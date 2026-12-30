/* arm64: the generic timer. The virtual counter is the clock, the virtual timer (PPI 27) the timer interrupt; both work the
 * same with and without KVM. Wall-clock time comes from the PL031. */
#include "kernel.h"

u64 boot_wall_ns;
u64 tsc_khz; /* of the counter: the statistics in main.c convert cycles() with it */
static u64 freq, count0, mul; /* mul: ns per tick, 32.32 fixed point */

u64 now_ns(void) { return (u64)(((unsigned __int128)(cycles() - count0) * mul) >> 32); }
u64 wall_ns(void) { return boot_wall_ns + now_ns(); }

void time_init(void)
{
	freq = sysreg_read(cntfrq_el0);
	if (!freq) panic("the counter's frequency is not set");
	count0 = cycles();
	mul = (1000000000UL << 32) / freq;
	tsc_khz = freq / 1000;
	if (machine.rtc) boot_wall_ns = *(volatile u32 *)dev_map(machine.rtc, 0x1000) * 1000000000UL;
	else if (machine.wall_sec) boot_wall_ns = machine.wall_sec * 1000000000UL + (u64)((unsigned __int128)(count0 - machine.wall_count) * mul >> 32);
}
void time_init_ap(void) {}

/* interrupt controller and timer of this CPU */
void intc_init(void)
{
	int cpu = this_cpu()->id;
	sysreg_write(cntv_ctl_el0, 0);
	gic_cpu_init(cpu);
	if (cpu == 0) kprintf("jvmos: arm64: %s, counter %lu kHz, GICv3, wall %lu s\n", arch_cpu_model(), tsc_khz, boot_wall_ns / 1000000000UL);
}

/* program the next timer interrupt no later than deadline (irqs off) */
void timer_program(u64 deadline)
{
	u64 now = now_ns();
	struct percpu *c = this_cpu();
	if (c->programmed > now && c->programmed <= deadline) return; /* an earlier one is pending */
	c->programmed = deadline;
	c->timer_due = true;
}
void timer_write(void)
{
	struct percpu *c = this_cpu();
	u64 now = now_ns(), deadline = c->programmed;
	c->timer_due = false;
	u64 delta = deadline > now ? deadline - now : 1000;
	if (delta > 1000000000UL) delta = 1000000000UL;
	sysreg_write(cntv_cval_el0, cycles() + delta * freq / 1000000000UL + 1);
	sysreg_write(cntv_ctl_el0, 1);
	isb();
}
void timer_quiet(void) { sysreg_write(cntv_ctl_el0, 0); isb(); }
void timer_irq(void)
{
	this_cpu()->programmed = ~0UL;
	this_cpu()->timer_due = false;
	timers_check(now_ns());
}
