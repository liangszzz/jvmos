/* Devices handed to Java code running in ring 0.
 * The JVM accesses MMIO and DMA memory directly (identity-mapped, FFM);
 * the platform layer only provides contiguous DMA memory and interrupt waits.
 *   1000 jv_dma_alloc(bytes)              -> physical (= virtual) address, zeroed
 *   1001 jv_dev(index, u64 out[2])        -> out = { mmio base, gsi }
 *   1002 jv_irq_wait(index, seen, ns)     -> interrupt count (blocks while == seen)
 *   1003 jv_stats(u64 out[8])             -> platform counters
 *   1004 jv_cpu_cap(tid, quota_us, period_us) -> CPU bandwidth cap for a thread
 *   1006 jv_kick(index)                   -> wake the sleeper of jv_irq_wait
 *   1012 jv_ecam(what)                    -> physical address of PCI configuration space; what = 1: number of buses
 *   1013 jv_mmio_map(pa, size)            -> where those device registers can be accessed
 *   1011 jv_root_disk()                   -> bus<<8|dev<<3|fn of the NVMe controller the kernel uses, or -1
 *   1010 jv_msi_alloc(u64 out[3])         -> out = { index, MSI address, MSI data }: an interrupt vector for a PCI device
 *   1005 jv_thread_stat(tid, u64 out[4])  -> cpu ns, throttle count, used in period, state
 */
#include "kernel.h"

u64 java_dev_base; /* jv.javadev=: the virtio device that Java drives */

struct jdev { u64 base; int gsi; int vec; volatile u64 count; volatile bool masked; struct waitq q; };
static struct jdev jdevs[8];
static int nr_jdevs;
volatile u64 stat_jdev_irqs;

static void jdev_irq(int vec)
{
	for (int i = 0; i < nr_jdevs; i++)
		if (jdevs[i].vec == vec) { jdevs[i].count++; stat_jdev_irqs++; wake_all_preempt(&jdevs[i].q); }
}

void jdev_add(u64 base, int gsi)
{
	if (nr_jdevs >= 8) return;
	jdevs[nr_jdevs].base = base; jdevs[nr_jdevs].gsi = gsi; jdevs[nr_jdevs].vec = IRQ_VEC_BASE + gsi;
	nr_jdevs++;
	irq_register(IRQ_VEC_BASE + gsi, jdev_irq);
	ioapic_route(gsi, IRQ_VEC_BASE + gsi, false); /* edge: no IOAPIC access per interrupt */
	kprintf("jvmos: virtio-mmio %lx (gsi %d) reserved for Java\n", base, gsi);
}

/* An MSI vector: a device writes `data` to `addr` and the local APIC of CPU 0 raises the vector (edge, fixed).
   The entry is an ordinary jdev (jv_irq_wait / jv_kick work on it) with no MMIO base. */
#define MSI_VEC_FIRST 0x80
static int nr_msi;
static long msi_alloc(u64 *out)
{
	if (nr_jdevs >= 8 || nr_msi >= 32) return -12;
	int vec = MSI_VEC_FIRST + nr_msi++, i = nr_jdevs++;
	jdevs[i].base = 0; jdevs[i].gsi = -1; jdevs[i].vec = vec;
	irq_register(vec, jdev_irq);
	out[0] = i; out[1] = 0xfee00000UL; out[2] = vec;
	return 0;
}

long jv_syscall(u64 nr, long a0, long a1, long a2)
{
	switch (nr) {
	case 1010:
		return msi_alloc((u64 *)a0);
	case 1014: {
		extern void fs_set_netif(u32 ip, u32 mask, u64 mac);
		fs_set_netif(a0, a1, a2);
		return 0;
	}
	case 1012: { /* a0 = 1: how many buses it covers */
		extern u64 pci_ecam;
		extern int pci_buses;
		return a0 == 1 ? (u64)pci_buses : pci_ecam;
	}
	case 1013:
		{ extern u64 ram_end; /* device space only, never RAM: the hole below 4 GiB, or above all memory */
			bool hole = (u64)a0 >= 0x80000000UL && (u64)a0 < (1UL << 32);
			if (!a1 || (u64)a1 > (256UL << 20) || (!hole && (u64)a0 < MAX(ram_end, 1UL << 32))) return -22; }
		return mmio_map(a0, a1);
	case 1011: {
		extern int nvme_root_bdf(void);
		return nvme_root_bdf();
	}
	case 1016: /* jv_adjust_clock(ns): step the wall clock */
		boot_wall_ns += a0;
		return 0;
	case 1017: { /* jv_log(text, length): a line for the kernel's console */
		char b[256];
		int n = MIN((u64)a1, sizeof b - 1);
		memcpy(b, (void *)a0, n); b[n] = 0;
		kprintf("%s\n", b);
		return 0;
	}
	case 1015: {
		extern bool nvme_owns(int bdf); /* is the NVMe function at a0 the platform layer's (root or /data)? */
		return nvme_owns(a0);
	}
	case 1000: {
		size_t pages = ALIGN_UP((u64)a0, PAGE_SIZE) / PAGE_SIZE;
		u64 p = pmm_alloc_contig(pages);
		memset((void *)p, 0, pages * PAGE_SIZE);
		return p;
	}
	case 1001:
		if (a0 < 0 || a0 >= nr_jdevs) return -19;
		((u64 *)a1)[0] = jdevs[a0].base; ((u64 *)a1)[1] = jdevs[a0].gsi;
		return 0;
	case 1002: {
		if (a0 < 0 || a0 >= nr_jdevs) return -19;
		struct jdev *d = &jdevs[a0];
		if (a2 <= 0) return d->count; /* just read the count; the line stays as it is */
		/* edge-triggered: the caller acknowledged the device (line low) and re-checked its
		   rings before calling, so any later completion raises a new edge and bumps count */
		if (d->count == (u64)a1) {
			struct thread *t = current;
			if (!(t->sigpending & ~t->sigmask)) block_on_timeout(&d->q, now_ns() + a2);
		}
		return d->count;
	}
	case 1006: { /* jv_kick(index): behave as if the device interrupted (wakes a jv_irq_wait sleeper) */
		if (a0 < 0 || a0 >= nr_jdevs) return -19;
		jdevs[a0].count++;
		wake_all_preempt(&jdevs[a0].q);
		return 0;
	}
	case 1004: { /* jv_cpu_cap(tid, quota_us, period_us): at most quota of CPU per period; 0,0 removes the cap */
		struct thread *t = find_thread(a0);
		if (!t) return -3;
		if (a1 <= 0 || a2 <= 0) { t->cap_period = 0; return 0; }
		t->cap_quota = (u64)a1 * 1000; t->cap_period = (u64)a2 * 1000; t->cap_end = 0; t->cap_used = 0;
		return 0;
	}
	case 1007: /* jv_group_cap(quota_us, period_us): the application group may use quota of CPU (all CPUs together) per period; 0,0 removes it */
		if (a0 <= 0 || a1 <= 0) { app_grp.period = 0; return 0; }
		app_grp.quota = (u64)a0 * 1000; app_grp.period = (u64)a1 * 1000; app_grp.end = 0; app_grp.used = 0;
		return 0;
	case 1008: /* jv_group_join(): the calling thread, and the threads it creates from now on, belong to the application group */
		current->in_grp = true; current->cap_mark = now_ns();
		return 0;
	case 1009: { /* jv_group_stat(u64 out[4]) = { cpu_ns used by members, throttle events, used in period, quota } */
		u64 *o = (u64 *)a0;
		o[0] = app_grp.total_ns; o[1] = app_grp.throttles; o[2] = app_grp.used; o[3] = app_grp.quota;
		return 0;
	}
	case 1005: { /* jv_thread_stat(tid, u64 out[4]) = { cpu_ns, throttles, cap_used, state } */
		struct thread *t = find_thread(a0);
		if (!t) return -3;
		u64 *o = (u64 *)a1;
		o[0] = t->cpu_ns; o[1] = t->cap_throttles; o[2] = t->cap_used; o[3] = t->state;
		return 0;
	}
	case 1003: {
		extern volatile u64 stat_syscalls, stat_pf, stat_irqs, stat_switches;
		u64 *o = (u64 *)a0;
		o[0] = stat_syscalls; o[1] = 0; o[2] = stat_irqs; o[3] = stat_switches;
		o[4] = stat_pf; o[5] = vm_resident_pages(); o[6] = stat_jdev_irqs; o[7] = now_ns();
		return 0;
	}
	}
	return -38;
}
