/* kvmclock time source + x2APIC timer (TSC-deadline when available) */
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
u64 boot_wall_ns;
u64 tsc_khz;
static bool use_deadline;
static u64 apic_ticks_per_ms;
static bool have_kvmclock;
static u64 tsc0;

u64 now_ns(void)
{
	if (!have_kvmclock) return (rdtsc() - tsc0) * 1000000UL / tsc_khz;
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

#define X2APIC_EOI 0x80B
#define X2APIC_SVR 0x80F
#define X2APIC_LVT_TIMER 0x832
#define X2APIC_TMICT 0x838
#define X2APIC_TMCCT 0x839
#define X2APIC_TDCR 0x83E

void lapic_eoi(void) { wrmsr(X2APIC_EOI, 0); }

void time_init(void)
{
	u32 a, b, c, d;
	cpuid(0x40000000, 0, &a, &b, &c, &d);
	bool kvm = b == 0x4b4d564b; /* "KVMKVMKVM" */
	if (kvm) {
		cpuid(0x40000001, 0, &a, &b, &c, &d);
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
	if (!have_kvmclock) panic("kvmclock not available (need KVM)");
	cpuid(1, 0, &a, &b, &c, &d);
	use_deadline = c & (1 << 24);
	if (!(c & (1 << 21))) panic("x2APIC not available");
}

void time_init_ap(void)
{
	struct pvclock *p = &pvcs[this_cpu()->id];
	wrmsr(0x4b564d01, (u64)p | 1);
	while (p->version & 1) cpu_relax();
}

void lapic_init(void)
{
	u64 base = rdmsr(0x1B);
	wrmsr(0x1B, base | (1 << 11) | (1 << 10)); /* enable + x2APIC */
	wrmsr(X2APIC_SVR, 0x100 | VEC_SPURIOUS);
	if (use_deadline) {
		wrmsr(X2APIC_LVT_TIMER, VEC_TIMER | (2 << 17));
	} else {
		wrmsr(X2APIC_TDCR, 0xB); /* divide by 1 */
		wrmsr(X2APIC_LVT_TIMER, VEC_TIMER | (1 << 16)); /* masked while calibrating */
		wrmsr(X2APIC_TMICT, 0xffffffff);
		u64 t0 = now_ns();
		while (now_ns() - t0 < 10000000) cpu_relax();
		u64 ticks = 0xffffffffUL - rdmsr(X2APIC_TMCCT);
		apic_ticks_per_ms = ticks / 10;
		wrmsr(X2APIC_TMICT, 0);
		wrmsr(X2APIC_LVT_TIMER, VEC_TIMER); /* one-shot */
	}
	if (this_cpu()->id == 0)
		kprintf("jkern: tsc %lu kHz, timer %s, wall %lu s\n", tsc_khz,
			use_deadline ? "tsc-deadline" : "apic one-shot", boot_wall_ns / 1000000000UL);
}

/* program the next timer interrupt no later than deadline (irqs off) */
void timer_program(u64 deadline)
{
	u64 now = now_ns();
	struct percpu *c = this_cpu();
	if (c->programmed > now && c->programmed <= deadline) return; /* an earlier one is pending */
	c->programmed = deadline;
	u64 delta = deadline > now ? deadline - now : 1000;
	if (delta > 1000000000UL) delta = 1000000000UL;
	if (use_deadline) {
		wrmsr(MSR_TSC_DEADLINE, rdtsc() + delta * tsc_khz / 1000000UL);
	} else {
		u64 ticks = delta * apic_ticks_per_ms / 1000000UL;
		if (!ticks) ticks = 1;
		if (ticks > 0xffffffffUL) ticks = 0xffffffffUL;
		wrmsr(X2APIC_TMICT, ticks);
	}
}

/* timer vector handler */
void timer_irq(void)
{
	this_cpu()->programmed = ~0UL;
	timers_check(now_ns());
}
