/* GICv3 ITS: message signalled interrupts of PCI devices. A device writes an event number to GITS_TRANSLATER; tables that
 * only the ITS reads turn (device, event) into an LPI, which goes to CPU 0. Its number is LPI_VEC + n to the rest of the kernel. */
#include "kernel.h"

static u64 its;
static u64 *cmdq; static u32 cwr;
static u8 *prop;
static u64 target; /* CPU 0's redistributor as commands name it */
static int state;  /* 0 untried, 1 works, -1 not there */
static int nlpi;
static struct { int bdf, events; } devs[NR_LPIS];

static inline u64 r64(u64 a) { return *(volatile u64 *)a; }
static inline void w64(u64 a, u64 v) { *(volatile u64 *)a = v; }
static inline u32 r32(u64 a) { return *(volatile u32 *)a; }
static inline void w32(u64 a, u32 v) { *(volatile u32 *)a = v; }
static void clean(u64 a, u64 n) { for (u64 e = a + n; a < e; a += 64) __asm__ volatile("dc cvac, %0" :: "r"(a)); dsb(sy); }

/* false: no answer. The queue is not used again then (drivers without an interrupt poll). */
static bool command(u64 a, u64 b, u64 c)
{
	if (state < 0) return false;
	u64 *q = cmdq + cwr / 8;
	q[0] = a; q[1] = b; q[2] = c; q[3] = 0;
	clean((u64)q, 32);
	cwr = (cwr + 32) % 4096;
	w64(its + 0x88, cwr);
	u64 end = now_ns() + 1000000000UL;
	while (r64(its + 0x90) != cwr) {
		if (now_ns() > end || (r64(its + 0x90) & 1)) {
			kprintf("jvmos: the interrupt translation service (ITS) does not answer (command %lx)\n", a & 0xff);
			state = -1;
			return false;
		}
		cpu_relax();
	}
	return true;
}

/* n contiguous pages, aligned to their size */
static u64 aligned(u64 pages) { return ALIGN_UP(pmm_alloc_contig(2 * pages), pages * PAGE_SIZE); }

static bool init(void)
{
	extern bool no_msi;
	if (!machine.its || no_msi) return false;
	its = dev_map(machine.its, 0x20000);
	u64 typer = r64(its + 8), rd = gicr_base(0), shareable = 1UL << 10 | 7UL << 7; /* inner shareable, write-back */
	w32(its, r32(its) & ~1u);
	while (!(r32(its) & (1u << 31))) cpu_relax();
	/* redistributor: configuration (one byte for each LPI, 8192 of them) and pending bits */
	if (!(r32(rd) & 1)) {
		prop = (u8 *)aligned(2);
		memset(prop, 0xa0, 8192); /* disabled */
		clean((u64)prop, 8192);
		u64 pend = aligned(16);
		memset((void *)pend, 0, 65536);
		clean(pend, 65536);
		w64(rd + 0x70, (u64)prop | shareable | 13);
		w64(rd + 0x78, pend | shareable | 1UL << 62);
		dsb(sy);
		w32(rd, r32(rd) | 1);
		dsb(sy);
	} else return false; /* the firmware left LPIs on with its own tables: they cannot be moved */
	/* the ITS's private tables: devices, collections */
	for (int i = 0; i < 8; i++) {
		u64 b = r64(its + 0x100 + 8 * i);
		int type = b >> 56 & 7, esize = (b >> 48 & 31) + 1;
		if (type != 1 && type != 4) continue;
		u64 bytes = type == 1 ? (u64)esize << MIN((int)(typer >> 13 & 31) + 1, 16) : 4096; /* device ids are bus:device.function, 16 bits */
		u64 v = 0;
		for (int ps = 0; ps < 3; ps++) { /* the page size the ITS takes: 4, 16 or 64 KiB */
			u64 psz = 4096UL << 2 * ps, n = ALIGN_UP(bytes, psz) / psz;
			if (n > 256) continue;
			u64 t = ALIGN_UP(pmm_alloc_contig((n + 1) * psz / PAGE_SIZE), psz);
			memset((void *)t, 0, n * psz);
			clean(t, n * psz);
			v = 1UL << 63 | (b & (7UL << 56 | 31UL << 48)) | 7UL << 59 | t | 1UL << 10 | (u64)ps << 8 | (n - 1);
			w64(its + 0x100 + 8 * i, v);
			if ((r64(its + 0x100 + 8 * i) >> 8 & 3) == (u64)ps) break;
			v = 0;
		}
		if (!v) return false;
	}
	cmdq = (u64 *)pmm_alloc_zero();
	w64(its + 0x80, 1UL << 63 | 7UL << 59 | (u64)cmdq | 1UL << 10);
	w64(its + 0x88, 0);
	cwr = 0;
	w32(its, r32(its) | 1);
	target = typer >> 19 & 1 ? machine.gicr + (rd - dev_map(machine.gicr, machine.gicr_size)) : (r64(rd + 8) >> 8 & 0xffff) << 16;
	return command(0x09, 0, 1UL << 63 | (target & 0x000fffffffff0000UL)) && /* MAPC: collection 0 = CPU 0 */
		command(0x05, 0, target & 0x000fffffffff0000UL) && /* SYNC */
		command(0x0d, 0, 0);                               /* INVALL */
}

long its_alloc(int bdf, int *vec, u64 *addr, u64 *data)
{
	u64 f = irq_save();
	if (!state) state = init() ? 1 : -1;
	if (state < 0 || nlpi == NR_LPIS) { irq_restore(f); return -1; }
	int d = 0;
	while (d < NR_LPIS && devs[d].events && devs[d].bdf != bdf) d++;
	if (!devs[d].events) {
		devs[d].bdf = bdf;
		u64 itt = pmm_alloc_zero();
		clean(itt, PAGE_SIZE);
		command(0x08 | (u64)bdf << 32, 4 /* 32 events */, 1UL << 63 | itt); /* MAPD */
	}
	int ev = devs[d].events++, n = nlpi++;
	prop[n] = 0xa1; /* priority a0, enabled */
	clean((u64)&prop[n], 1);
	command(0x0a | (u64)bdf << 32, (u64)(8192 + n) << 32 | (u32)ev, 0); /* MAPTI: to collection 0 */
	command(0x0c | (u64)bdf << 32, ev, 0);                              /* INV: read the configuration again */
	if (!command(0x05, 0, target & 0x000fffffffff0000UL)) { irq_restore(f); return -1; }
	*vec = LPI_VEC + n; *addr = machine.its + 0x10040; *data = ev;
	irq_restore(f);
	return 0;
}
