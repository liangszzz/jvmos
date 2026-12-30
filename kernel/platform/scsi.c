/* virtio-scsi on PCI (the 1.0 "modern" interface): what cloud machines attach their disks to. One request queue, page-granular
 * transfers like blk.c. READ/WRITE(16), so that disks of any size work. */
#include "kernel.h"
#include "pci.h"

#define QN 256
#define MAXSEG 16
#define DPS (MAXSEG + 2) /* descriptors per request: command, data pages, response */
#define NSLOT (QN / DPS)
#define NUNIT 8
#define F_NEXT 1
#define F_WRITE 2
#define CDB 32
#define SENSE 96

struct vdesc { u64 addr; u32 len; u16 flags, next; };
struct cmd { u8 lun[8]; u64 tag; u8 attr, prio, crn, cdb[CDB]; } __attribute__((packed));
struct resp { u32 sense_len, resid; u16 qualifier; u8 status, response, sense[SENSE]; } __attribute__((packed));
struct slot { struct cmd c; u8 pad[13]; struct resp r; u8 pad2[256 - 64 - sizeof(struct resp)]; };
_Static_assert(sizeof(struct cmd) == 51 && sizeof(struct slot) == 256, "virtio-scsi layout");
struct sreq { volatile int busy, done; struct waitq wq; };

static volatile u8 *common, *notify;
static struct vdesc *desc;
static volatile u16 *avail, *used;
static struct slot *slots;
static struct sreq reqs[NSLOT];
static struct waitq slot_wq;
static u16 avail_idx, last_used;
static struct { u8 target; u16 lun; u64 sectors; u32 lbs; } units[NUNIT]; /* disks, in the order found */
static int nr_units, probed;
extern volatile u64 blk_reads, blk_pages;

static inline u8 r8(int o) { return common[o]; }
static inline void w8(int o, u8 v) { common[o] = v; }
static inline u16 r16(int o) { return *(volatile u16 *)(common + o); }
static inline void w16(int o, u16 v) { *(volatile u16 *)(common + o) = v; }
static inline u32 r32(int o) { return *(volatile u32 *)(common + o); }
static inline void w32(int o, u32 v) { *(volatile u32 *)(common + o) = v; }

static void reap(void)
{
	while (last_used != __atomic_load_n(&used[1], __ATOMIC_ACQUIRE)) {
		u32 s = *(volatile u32 *)&used[2 + 4 * (last_used & (QN - 1))] / DPS;
		last_used++;
		if (s < NSLOT) { reqs[s].done = 1; wake_all(&reqs[s].wq); }
	}
}
static u64 nr_irqs, nr_cmds;
static void scsi_irq(int vec) { (void)vec; nr_irqs++; reap(); }
void scsi_stats(void) { if (nr_units) kprintf("jvmos: scsi: %lu commands, %lu interrupts\n", nr_cmds, nr_irqs); }

/* One command; data: n pages, or `bytes` at pages[0]. Returns 0, a SCSI status (> 0), or a negative number when there is no such
   unit. May sleep: call with interrupts off from a thread. */
static long command(u8 target, u16 lun, const u8 *cdb, bool write, const u64 *pages, int n, u32 bytes)
{
	int s;
	for (;;) {
		for (s = 0; s < NSLOT; s++) if (!reqs[s].busy) break;
		if (s < NSLOT) break;
		block_on_timeout(&slot_wq, now_ns() + 2000000);
		reap();
	}
	struct sreq *rq = &reqs[s];
	nr_cmds++;
	rq->busy = 1; rq->done = 0;
	struct slot *sl = &slots[s];
	memset(sl, 0, sizeof *sl);
	sl->c.lun[0] = 1; sl->c.lun[1] = target; sl->c.lun[2] = 0x40 | lun >> 8; sl->c.lun[3] = lun;
	sl->c.tag = s + 1;
	memcpy(sl->c.cdb, cdb, 16);
	sl->r.response = 0xff;
	int h = s * DPS, d = h;
	desc[d] = (struct vdesc){ (u64)&sl->c, sizeof sl->c, F_NEXT, d + 1 }; d++;
	if (write) for (int i = 0; i < n; i++, d++) desc[d] = (struct vdesc){ pages[i], bytes ? bytes : PAGE_SIZE, F_NEXT, d + 1 };
	bool in = !write && n;
	desc[d] = (struct vdesc){ (u64)&sl->r, sizeof sl->r, (u16)(F_WRITE | (in ? F_NEXT : 0)), d + 1 }; d++;
	if (in) for (int i = 0; i < n; i++, d++)
		desc[d] = (struct vdesc){ pages[i], bytes ? bytes : PAGE_SIZE, (u16)(F_WRITE | (i < n - 1 ? F_NEXT : 0)), d + 1 };
	avail[2 + (avail_idx & (QN - 1))] = h;
	__atomic_thread_fence(__ATOMIC_RELEASE);
	avail[1] = ++avail_idx;
	__atomic_thread_fence(__ATOMIC_SEQ_CST);
	*(volatile u16 *)notify = 2;
	while (!rq->done) {
		block_on_timeout(&rq->wq, now_ns() + 2000000); /* the timeout covers a missed interrupt, or none at all */
		reap();
	}
	long r = sl->r.response ? -(long)sl->r.response : sl->r.status;
	if (r == 0 && sl->r.resid && !bytes) r = 2; /* a short transfer of whole pages */
	rq->busy = 0;
	wake_one(&slot_wq);
	return r;
}

static u64 be(const u8 *p, int n) { u64 v = 0; while (n--) v = v << 8 | *p++; return v; }
static void put(u8 *p, u64 v, int n) { while (n--) { p[n] = v; v >>= 8; } }

/* is there a disk at target/lun? */
static void probe_unit(u8 target, u16 lun, u64 pg)
{
	u8 *b = (u8 *)pg;
	u8 inq[16] = { 0x12, 0, 0, 0, 36 };
	if (command(target, lun, inq, false, &pg, 1, 36) || (b[0] & 0x1f) || b[0] >> 5) return; /* not a direct-access device */
	u8 tur[16] = { 0 };
	long r = 1;
	for (int i = 0; i < 20 && r; i++) { r = command(target, lun, tur, false, NULL, 0, 0); if (r) sleep_until(now_ns() + (i < 4 ? 1000000UL : 100000000UL)); } /* unit attention, becoming ready */
	u8 cap[16] = { 0x9e, 0x10, [13] = 32 };
	if (r || command(target, lun, cap, false, &pg, 1, 32)) return;
	u64 last = be(b, 8); u32 lbs = be(b + 8, 4);
	if (lbs != 512 && lbs != 4096) return;
	units[nr_units].target = target; units[nr_units].lun = lun; units[nr_units].lbs = lbs;
	units[nr_units++].sectors = (last + 1) * (lbs / 512);
	kprintf("jvmos: scsi disk at target %d lun %d: %lu MiB, %d-byte blocks\n", target, lun, (last + 1) * lbs >> 20, lbs);
}

static int queue(int q, u64 ring, int n, bool irq)
{
	w16(22, q);
	if (r16(24) < n) return -1;
	w16(24, n);
	w16(26, irq ? 0 : 0xffff);
	if (irq && r16(26) != 0) return -1;
	u64 a[3] = { ring, ring + 16UL * n, ALIGN_UP(ring + 16UL * n + 6 + 2UL * n, 4096) };
	for (int i = 0; i < 3; i++) { w32(32 + 8 * i, a[i]); w32(36 + 8 * i, a[i] >> 32); }
	return 0;
}

static int adapter_init(void)
{
	struct pcidev *d = NULL;
	for (int i = 0; (d = pci_find(0x010000, i)); i++) {
		u32 id = pci_read(d, 0);
		if (id == 0x10481af4 || id == 0x10041af4) break; /* modern, or transitional (has the modern interface too) */
	}
	if (!d) return -1;
	volatile u8 *nbase = NULL;
	u32 mult = 0;
	int p = pci_read(d, 4) & 0x00100000 ? pci_read(d, 0x34) & 0xfc : 0;
	for (int guard = 0; p && guard < 48; guard++) {
		u32 h = pci_read(d, p);
		if ((h & 0xff) == 9) {
			u32 bar = pci_read(d, p + 4) & 0xff, off = pci_read(d, p + 8), type = h >> 24;
			if (bar < 6 && d->bar[bar]) {
				if (type == 1 && !common) common = (volatile u8 *)d->bar[bar] + off;
				if (type == 2 && !nbase) { nbase = (volatile u8 *)d->bar[bar] + off; mult = pci_read(d, p + 16); }
			}
		}
		p = (h >> 8) & 0xfc;
	}
	if (!common || !nbase) { kprintf("jvmos: virtio-scsi without the 1.0 interface\n"); return -2; }
	w8(20, 0);
	while (r8(20)) cpu_relax();
	w8(20, 1 | 2);
	w32(0, 1);
	u32 high = r32(4);
	if (!(high & 1)) return -3; /* VERSION_1 */
	w32(8, 0); w32(12, 0);
	w32(8, 1); w32(12, high & 3); /* VERSION_1, and ACCESS_PLATFORM where the machine insists on it */
	w8(20, 1 | 2 | 8);
	if (!(r8(20) & 8)) return -4;
	int vec; u64 maddr, mdata;
	bool msix = !arch_msi_alloc(d->bus << 8 | d->dev << 3 | d->fn, &vec, &maddr, &mdata) && !pci_msix(d, maddr, mdata);
	if (msix) irq_register(vec, scsi_irq);
	/* the control and event queues have to exist, nothing is ever put into them */
	u64 off = 0;
	for (int q = 0; q < 3; q++) {
		int n = q == 2 ? QN : 64;
		w16(22, q);
		if (q != 2 && r16(24) < n) n = r16(24);
		u64 total = ALIGN_UP(16UL * n + 6 + 2UL * n, 4096) + ALIGN_UP(6 + 8UL * n, 4096);
		u64 ring = pmm_alloc_contig(total / PAGE_SIZE);
		memset((void *)ring, 0, total);
		if (queue(q, ring, n, q == 2 && msix)) return -5;
		if (q == 2) {
			desc = (struct vdesc *)ring; avail = (volatile u16 *)(ring + 16UL * n); used = (volatile u16 *)ALIGN_UP(ring + 16UL * n + 6 + 2UL * n, 4096);
			off = (u64)r16(30) * mult;
		}
		w16(28, 1);
	}
	notify = nbase + off;
	slots = (struct slot *)pmm_alloc_zero();
	_Static_assert(sizeof(struct slot) * NSLOT <= PAGE_SIZE, "slots fit a page");
	w8(20, 1 | 2 | 8 | 4);
	kprintf("jvmos: virtio-scsi %02x:%02x.%d, %s\n", d->bus, d->dev, d->fn, msix ? "MSI-X" : "polled");
	return 0;
}

/* disk number idx: 0, or -1: there is none */
int scsi_disk(int idx, u64 *sectors)
{
	if (!probed) {
		probed = 1;
		if (adapter_init()) return -1;
		u64 f = irq_save(), pg = pmm_alloc_zero();
		for (int t = 0; t < 8 && nr_units < NUNIT; t++)
			for (int l = 0; l < 4 && nr_units < NUNIT; l++) probe_unit(t, l, pg);
		pmm_free(pg);
		irq_restore(f);
	}
	if (idx >= nr_units) return -1;
	*sectors = units[idx].sectors;
	return 0;
}

/* n pages from/to 512-byte sector `sector` of disk idx */
long scsi_io(int idx, bool write, u64 sector, const u64 *pages, int n)
{
	u32 k = units[idx].lbs / 512;
	if (idx >= nr_units || sector + n * 8UL > units[idx].sectors || sector % k) return -5;
	while (n > 0) {
		int c = MIN(n, MAXSEG), tries = 0;
		u8 cdb[16] = { write ? 0x8a : 0x88 };
		put(cdb + 2, sector / k, 8);
		put(cdb + 10, c * 8 / k, 4);
		while (command(units[idx].target, units[idx].lun, cdb, write, pages, c, 0)) { /* unit attention and busy pass */
			if (++tries == 5) return -5;
			sleep_until(now_ns() + 10000000UL * tries);
		}
		if (!write) { blk_reads++; blk_pages += c; }
		sector += c * 8UL; pages += c; n -= c;
	}
	return 0;
}
long scsi_flush(int idx)
{
	u8 cdb[16] = { 0x35 }; /* SYNCHRONIZE CACHE(10): everything */
	for (int i = 0; i < 5; i++) if (!command(units[idx].target, units[idx].lun, cdb, false, NULL, 0, 0)) return 0;
	return -5;
}
