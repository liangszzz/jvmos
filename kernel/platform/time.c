/* Time and the local APIC. Under KVM the clock is kvmclock; on a PC it is the TSC, calibrated against the ACPI PM timer
 * (or the PIT) and started from the CMOS clock. The APIC is used in x2APIC mode when the CPU has it, else through its
 * registers at 0xfee00000; the timer is TSC-deadline when available, else one-shot. */
#include "kernel.h"

struct pvclock {
	volatile u32 version, pad0;
	volatile u64 tsc_timestamp, system_time;
	volatile u32 mul;
	volatile s8 shift;
	volatile u8 flags, pad[2];
} __attribute__((aligned(64)));
struct pvwall { volatile u32 version, sec, nsec; } __attribute__((aligned(16)));

static struct pvclock pvcs[MAX_CPUS]; /* one per vCPU: the host updates the page registered by each */
static struct pvwall pvw;
/* KVM's steal time record, one per vCPU: the host marks a vCPU it is not running, and flushes its TLB before running it
   again when asked to in the same byte (KVM_FEATURE_PV_TLB_FLUSH). */
static struct pvsteal {
	volatile u64 steal;
	volatile u32 version, flags;
	volatile u8 preempted, pad[47];
} __attribute__((aligned(64))) pvst[MAX_CPUS];
#define PV_PREEMPTED 1
#define PV_FLUSH_TLB 2
static bool have_pv_flush;
static void pv_steal_init(int cpu) { if (have_pv_flush) wrmsr(0x4b564d03, (u64)&pvst[cpu] | 1); }
/* true: the host is not running this vCPU and will flush its TLB first when it does */
bool pv_tlb_flush(int cpu)
{
	u8 s = pvst[cpu].preempted;
	return have_pv_flush && (s & PV_PREEMPTED) &&
		__atomic_compare_exchange_n(&pvst[cpu].preempted, &s, s | PV_FLUSH_TLB, false, __ATOMIC_SEQ_CST, __ATOMIC_RELAXED);
}
u64 boot_wall_ns;
u64 tsc_khz;
static bool use_deadline;
static u64 apic_ticks_per_ms;
static bool have_kvmclock;
static u64 tsc0;

static u64 tsc_mul; /* ns per TSC tick, 32.32 fixed point */

u64 now_ns(void)
{
	if (!have_kvmclock) return (u64)(((unsigned __int128)(rdtsc() - tsc0) * tsc_mul) >> 32);
	struct pvclock *pvc_ = &pvcs[this_cpu()->id];
#define pvc (*pvc_)
	u32 v; u64 ns;
	do {
		v = pvc.version;
		__asm__ volatile("" ::: "memory");
		u64 delta = rdtsc() - pvc.tsc_timestamp;
		if (pvc.shift < 0) delta >>= -pvc.shift; else delta <<= pvc.shift;
		ns = pvc.system_time + (u64)(((unsigned __int128)delta * pvc.mul) >> 32);
		__asm__ volatile("" ::: "memory");
	} while ((v & 1) || v != pvc.version);
#undef pvc
	return ns;
}
u64 wall_ns(void) { return boot_wall_ns + now_ns(); }

#define APIC_EOI 0xB0
#define APIC_ID 0x20
#define APIC_SVR 0xF0
#define APIC_ICR 0x300
#define APIC_ICR_HI 0x310
#define APIC_LVT_TIMER 0x320
#define APIC_TMICT 0x380
#define APIC_TMCCT 0x390
#define APIC_TDCR 0x3E0

bool x2apic; /* also read by the TLB IPI entry in entry.S */
static volatile u32 *const xapic = (volatile u32 *)0xfee00000UL; /* in the uncached part of the identity map */

static u32 apic_rd(u32 reg) { return x2apic ? (u32)rdmsr(0x800 + (reg >> 4)) : xapic[reg / 4]; }
static void apic_wr(u32 reg, u32 v) { if (x2apic) wrmsr(0x800 + (reg >> 4), v); else xapic[reg / 4] = v; }

/* send an inter-processor interrupt: cmd is the low half of the interrupt command register */
void lapic_ipi(u32 apic, u32 cmd)
{
	if (x2apic) { wrmsr(0x830, ((u64)apic << 32) | cmd); return; }
	u64 f = irq_save();
	while (xapic[APIC_ICR / 4] & (1 << 12)) cpu_relax();
	xapic[APIC_ICR_HI / 4] = apic << 24;
	xapic[APIC_ICR / 4] = cmd;
	while (xapic[APIC_ICR / 4] & (1 << 12)) cpu_relax();
	irq_restore(f);
}
u32 lapic_id(void) { return x2apic ? apic_rd(APIC_ID) : apic_rd(APIC_ID) >> 24; }
void lapic_eoi(void) { apic_wr(APIC_EOI, 0); }

static inline u32 port_inl(u16 port) { u32 v; __asm__ volatile("inl %1,%0" : "=a"(v) : "Nd"(port)); return v; }

/* TSC ticks in a known time, measured with the ACPI PM timer (3.579545 MHz) or else PIT channel 2 (1.193182 MHz) */
static u64 calibrate_tsc(const char **how)
{
	extern u32 acpi_pm_port;
	extern bool acpi_pm_32bit;
	if (acpi_pm_port) {
		u32 mask = acpi_pm_32bit ? 0xffffffffu : 0xffffffu, want = 3579545 / 20; /* 50 ms */
		u32 p0 = port_inl(acpi_pm_port) & mask, p;
		u64 t0 = rdtsc(), spins = 0;
		do p = (port_inl(acpi_pm_port) - p0) & mask; while (p < want && ++spins < 100000000UL);
		if (p >= want) { *how = "the ACPI PM timer"; return (rdtsc() - t0) * 3579545UL / p / 1000; }
	}
	u32 latch = 1193182 / 20;
	if (inb(0x61) == 0xff) { /* no such port (QEMU microvm): nothing says when channel 2 is done; watch channel 0 count */
		outb(0x43, 0x34); /* channel 0, lo/hi, mode 2 */
		outb(0x40, 0); outb(0x40, 0);
		u64 t = rdtsc(), ticks = 0, n = 0;
		for (u16 last = 0; ticks < latch;) {
			outb(0x43, 0); /* latch the count */
			u16 now = inb(0x40); now |= inb(0x40) << 8;
			ticks += (u16)(last - now); last = now;
			if (++n > 100000000UL) panic("no timer to calibrate the TSC with");
		}
		*how = "the PIT";
		return (rdtsc() - t) * 1193182UL / ticks / 1000;
	}
	outb(0x61, (inb(0x61) & ~2) | 1); /* gate channel 2, speaker off */
	outb(0x43, 0xb0);                 /* channel 2, lo/hi, mode 0 */
	outb(0x42, latch & 0xff); outb(0x42, latch >> 8);
	u64 t0 = rdtsc(), spins = 0;
	while (!(inb(0x61) & 0x20)) if (++spins > 100000000UL) panic("no timer to calibrate the TSC with");
	*how = "the PIT";
	return (rdtsc() - t0) * 1193182UL / latch / 1000;
}

static u8 cmos(u8 reg) { outb(0x70, reg); return inb(0x71); }

/* seconds since 1970 from the CMOS clock, assumed to run in UTC */
static u64 rtc_seconds(void)
{
	u8 v[6], w[6];
	static const u8 reg[6] = { 0, 2, 4, 7, 8, 9 }; /* sec min hour day month year */
	int tries = 0;
	do {
		while (cmos(0x0a) & 0x80 && ++tries < 100000) cpu_relax();
		for (int i = 0; i < 6; i++) v[i] = cmos(reg[i]);
		while (cmos(0x0a) & 0x80 && ++tries < 100000) cpu_relax();
		for (int i = 0; i < 6; i++) w[i] = cmos(reg[i]);
	} while (memcmp(v, w, 6) && ++tries < 100000);
	u8 st = cmos(0x0b);
	bool pm = v[2] & 0x80;
	v[2] &= 0x7f;
	if (!(st & 4)) for (int i = 0; i < 6; i++) v[i] = (v[i] & 15) + 10 * (v[i] >> 4); /* BCD */
	if (!(st & 2)) v[2] = v[2] % 12 + (pm ? 12 : 0);
	u64 y = 2000 + v[5], m = v[4], d = v[3];
	if (m <= 2) { m += 12; y--; }
	u64 days = 365 * y + y / 4 - y / 100 + y / 400 + (153 * (m - 3) + 2) / 5 + d - 1 - 719468;
	return days * 86400 + v[2] * 3600 + v[1] * 60 + v[0];
}

void time_init(void)
{
	u32 a, b, c, d;
	cpuid(0x40000000, 0, &a, &b, &c, &d);
	bool kvm = b == 0x4b4d564b; /* "KVMKVMKVM" */
	if (kvm) {
		cpuid(0x40000001, 0, &a, &b, &c, &d);
		have_pv_flush = (a & (1 << 5)) && (a & (1 << 9)); /* steal time, PV TLB flush */
		pv_steal_init(0);
		if (a & (1 << 3)) {
			wrmsr(0x4b564d00, (u64)&pvw);
			wrmsr(0x4b564d01, (u64)&pvcs[0] | 1);
			have_kvmclock = true;
			while (pvcs[0].version & 1) cpu_relax();
			u64 k = (1000000UL << 32) / pvcs[0].mul;
			tsc_khz = pvcs[0].shift < 0 ? k << -pvcs[0].shift : k >> pvcs[0].shift;
			boot_wall_ns = (u64)pvw.sec * 1000000000UL + pvw.nsec;
		}
	}
	if (!have_kvmclock) {
		const char *how;
		tsc_khz = calibrate_tsc(&how);
		if (tsc_khz < 100000) panic("TSC calibration failed (%lu kHz)", tsc_khz);
		tsc_mul = (1000000UL << 32) / tsc_khz;
		tsc0 = rdtsc();
		boot_wall_ns = rtc_seconds() * 1000000000UL;
		kprintf("jvmos: no kvmclock: TSC calibrated against %s, time from the CMOS clock\n", how);
	}
	cpuid(1, 0, &a, &b, &c, &d);
	use_deadline = c & (1 << 24);
	x2apic = c & (1 << 21);
}

void time_init_ap(void)
{
	pv_steal_init(this_cpu()->id);
	if (!have_kvmclock) return; /* one TSC for all CPUs: synchronised at reset on anything with an invariant TSC */
	struct pvclock *p = &pvcs[this_cpu()->id];
	wrmsr(0x4b564d01, (u64)p | 1);
	while (p->version & 1) cpu_relax();
}

void lapic_init(void)
{
	u64 base = rdmsr(0x1B);
	wrmsr(0x1B, base | (1 << 11) | (x2apic ? 1 << 10 : 0)); /* enable (+ x2APIC) */
	apic_wr(APIC_SVR, 0x100 | VEC_SPURIOUS);
	if (use_deadline) {
		apic_wr(APIC_LVT_TIMER, VEC_TIMER | (2 << 17));
	} else {
		apic_wr(APIC_TDCR, 0xB); /* divide by 1 */
		apic_wr(APIC_LVT_TIMER, VEC_TIMER | (1 << 16)); /* masked while calibrating */
		apic_wr(APIC_TMICT, 0xffffffff);
		u64 t0 = now_ns();
		while (now_ns() - t0 < 10000000) cpu_relax();
		u64 ticks = 0xffffffffUL - apic_rd(APIC_TMCCT);
		apic_ticks_per_ms = ticks / 10;
		apic_wr(APIC_TMICT, 0);
		apic_wr(APIC_LVT_TIMER, VEC_TIMER); /* one-shot */
	}
	if (this_cpu()->id == 0)
		kprintf("jvmos: tsc %lu kHz, %s, timer %s, wall %lu s\n", tsc_khz, x2apic ? "x2APIC" : "xAPIC",
			use_deadline ? "tsc-deadline" : "apic one-shot", boot_wall_ns / 1000000000UL);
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
	if (use_deadline) {
		wrmsr(MSR_TSC_DEADLINE, rdtsc() + delta * tsc_khz / 1000000UL);
	} else {
		u64 ticks = delta * apic_ticks_per_ms / 1000000UL;
		if (!ticks) ticks = 1;
		if (ticks > 0xffffffffUL) ticks = 0xffffffffUL;
		apic_wr(APIC_TMICT, ticks);
	}
}

/* timer vector handler */
void timer_irq(void)
{
	this_cpu()->programmed = ~0UL;
	this_cpu()->timer_due = false;
	timers_check(now_ns());
}
