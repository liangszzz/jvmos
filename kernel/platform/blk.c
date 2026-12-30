/* virtio-blk (virtio-mmio, legacy interface) driver of the platform layer: in place of
 * the block layer. Requests are page-granular (4 KiB) scatter/gather transfers
 * between the disk and kernel pages; the caller sleeps until the device completes them. */
#include "kernel.h"

#define R_MAGIC 0x000
#define R_VERSION 0x004
#define R_DEVICE_ID 0x008
#define R_HOST_FEATURES 0x010
#define R_GUEST_FEATURES 0x020
#define R_GUEST_PAGE_SIZE 0x028
#define R_QUEUE_SEL 0x030
#define R_QUEUE_NUM_MAX 0x034
#define R_QUEUE_NUM 0x038
#define R_QUEUE_ALIGN 0x03c
#define R_QUEUE_PFN 0x040
#define R_QUEUE_NOTIFY 0x050
#define R_INT_STATUS 0x060
#define R_INT_ACK 0x064
#define R_STATUS 0x070
#define R_CONFIG 0x100

#define QN 256                    /* ring size */
#define MAXSEG 16                 /* data pages per request */
#define DPS (MAXSEG + 2)          /* descriptors per request slot: header, data pages, status */
#define NSLOT (QN / DPS)
#define F_NEXT 1
#define F_WRITE 2
#define T_IN 0
#define T_OUT 1
#define T_FLUSH 4
#define VIRTIO_BLK_F_FLUSH (1u << 9)
#define NBLK 3 /* the root disk, the data disk (/data), and one to look at the application disk */

struct vdesc { u64 addr; u32 len; u16 flags, next; };
struct slot { u32 type, rsvd; u64 sector; u8 status; u8 pad[7]; };
struct req { volatile int busy, done; struct waitq wq; };

struct vblk {
	volatile u8 *regs;
	struct vdesc *desc;
	volatile u16 *avail, *used; /* flags, idx, ring... */
	struct slot *slots;
	struct req reqs[NSLOT];
	struct waitq slot_wq;
	u16 avail_idx, last_used;
	u64 sectors;
	int vec;
	bool up, flush;
};
static struct vblk disks[NBLK]; /* 0: root, 1: data, 2: application (only while it is read) */
volatile u64 blk_sectors, blk_reads, blk_pages;

static inline u32 rd(struct vblk *d, int off) { return *(volatile u32 *)(d->regs + off); }
static inline void wr(struct vblk *d, int off, u32 v) { *(volatile u32 *)(d->regs + off) = v; }

/* completed requests: used ring entries -> done flags (giant lock held) */
static void reap(struct vblk *d)
{
	while (d->last_used != __atomic_load_n(&d->used[1], __ATOMIC_ACQUIRE)) {
		u32 id = *(volatile u32 *)&d->used[2 + 4 * (d->last_used & (QN - 1))]; /* ring entry: id (u32), len (u32) */
		u16 slot = id / DPS;
		d->last_used++;
		__atomic_thread_fence(__ATOMIC_ACQUIRE);
		if (slot < NSLOT) { d->reqs[slot].done = 1; wake_all(&d->reqs[slot].wq); }
	}
}

static void blk_irq(int vec)
{
	for (int i = 0; i < NBLK; i++) {
		struct vblk *d = &disks[i];
		if (!d->up || d->vec != vec) continue;
		wr(d, R_INT_ACK, rd(d, R_INT_STATUS)); /* ack first, then reap: a completion after the ack raises a new edge */
		reap(d);
	}
}

static int vblk_init(struct vblk *d, u64 base, int gsi)
{
	d->regs = (volatile u8 *)base;
	if (rd(d, R_MAGIC) != 0x74726976 || rd(d, R_DEVICE_ID) != 2) return -2;
	if (rd(d, R_VERSION) != 1) { kprintf("jvmos: blk: only the legacy virtio-mmio interface is implemented\n"); return -3; }
	wr(d, R_STATUS, 0);
	wr(d, R_STATUS, 1 | 2);
	d->flush = rd(d, R_HOST_FEATURES) & VIRTIO_BLK_F_FLUSH;
	wr(d, R_GUEST_FEATURES, d->flush ? VIRTIO_BLK_F_FLUSH : 0); /* no seg_max, no event index */
	wr(d, R_GUEST_PAGE_SIZE, 4096);
	wr(d, R_QUEUE_SEL, 0);
	if (rd(d, R_QUEUE_NUM_MAX) < QN) return -4;
	u64 avail_off = 16UL * QN, used_off = ALIGN_UP(avail_off + 6 + 2UL * QN, 4096), total = used_off + ALIGN_UP(6 + 8UL * QN, 4096);
	u64 ring = pmm_alloc_contig(total / PAGE_SIZE);
	memset((void *)ring, 0, total);
	/* The struct may have served another disk (probing for /data or the application): the device counts from zero again.
	   With the old indices it runs stale ring entries, and a request passes for done before it is. */
	d->avail_idx = d->last_used = 0;
	memset(d->reqs, 0, sizeof d->reqs);
	d->desc = (struct vdesc *)ring;
	d->avail = (volatile u16 *)(ring + avail_off);
	d->used = (volatile u16 *)(ring + used_off);
	wr(d, R_QUEUE_NUM, QN);
	wr(d, R_QUEUE_ALIGN, 4096);
	wr(d, R_QUEUE_PFN, (u32)(ring >> 12));
	d->slots = (struct slot *)pmm_alloc_zero();
	u32 lo = rd(d, R_CONFIG), hi = rd(d, R_CONFIG + 4);
	d->sectors = ((u64)hi << 32) | lo;
	d->vec = IRQ_VEC_BASE + gsi;
	d->up = true;
	irq_register(d->vec, blk_irq);
	irq_route(gsi, d->vec, false);
	wr(d, R_STATUS, 1 | 2 | 4);
	kprintf("jvmos: virtio-blk %lx (gsi %d): %lu MiB\n", base, gsi, d->sectors / 2048);
	return 0;
}

int blk_init(u64 base, int gsi)
{
	if (disks[0].up) return -1;
	int r = vblk_init(&disks[0], base, gsi);
	if (!r) blk_sectors = disks[0].sectors;
	return r;
}

/* One request: n (<= MAXSEG) pages at disk sector `sector`, or a flush (n = 0). Returns 0 or -EIO. May sleep:
   call with interrupts off from a thread. */
static long blk_xfer(struct vblk *d, int type, u64 sector, const u64 *pages, int n)
{
	int s;
	for (;;) {
		for (s = 0; s < NSLOT; s++) if (!d->reqs[s].busy) break;
		if (s < NSLOT) break;
		block_on_timeout(&d->slot_wq, now_ns() + 2000000);
		reap(d);
	}
	struct req *rq = &d->reqs[s];
	rq->busy = 1; rq->done = 0;
	struct slot *sl = &d->slots[s];
	sl->type = type; sl->rsvd = 0; sl->sector = sector; sl->status = 0xff;
	int h = s * DPS;
	d->desc[h] = (struct vdesc){ (u64)sl, 16, F_NEXT, h + 1 };
	for (int i = 0; i < n; i++)
		d->desc[h + 1 + i] = (struct vdesc){ pages[i], PAGE_SIZE, (u16)(F_NEXT | (type == T_IN ? F_WRITE : 0)), h + 2 + i };
	d->desc[h + 1 + n] = (struct vdesc){ (u64)&sl->status, 1, F_WRITE, 0 };
	d->avail[2 + (d->avail_idx & (QN - 1))] = h;
	__atomic_thread_fence(__ATOMIC_RELEASE);
	d->avail_idx++;
	d->avail[1] = d->avail_idx;
	__atomic_thread_fence(__ATOMIC_SEQ_CST);
	wr(d, R_QUEUE_NOTIFY, 0);
	while (!rq->done) {
		block_on_timeout(&rq->wq, now_ns() + 2000000); /* the timeout covers a missed edge interrupt */
		reap(d);
	}
	long r = sl->status == 0 ? 0 : -5;
	rq->busy = 0;
	wake_one(&d->slot_wq);
	if (type == T_IN) { blk_reads++; blk_pages += n; }
	return r;
}

/* ---- the data disk (/data) ----
   Claimed only if it says it is ours: the disk, or one partition of its GPT, starts with "JVDATA01". Everything else is only
   read, never written; reads and writes of /data cannot leave the disk or partition that carries the mark. */
extern int nvme_disk(int idx, u64 *sectors, int *lbs);
extern void nvme_release(int idx);
extern long nvme_io(int idx, bool write, u64 sector, const u64 *pages, int n);
extern long nvme_flush(int idx);
static struct { bool on; int bus, unit; u64 start, sectors; } data; /* in 512-byte sectors */

/* where a disk is */
enum { BUS_VIRTIO, BUS_NVME, BUS_SCSI };
static const char *const bus_name[] = { "a virtio disk", "an NVMe disk", "a SCSI disk" };
extern int scsi_disk(int idx, u64 *sectors);
extern long scsi_io(int idx, bool write, u64 sector, const u64 *pages, int n);
extern long scsi_flush(int idx);
static struct { bool on; int bus, unit; u64 start, sectors; } root; /* a root file system that is a partition */

static long raw_io(int bus, int unit, bool write, u64 sector, const u64 *pages, int n)
{
	u64 f = irq_save();
	long r = 0;
	if (bus == BUS_NVME) r = nvme_io(unit, write, sector, pages, n);
	else if (bus == BUS_SCSI) r = scsi_io(unit, write, sector, pages, n);
	else
		while (n > 0 && !r) {
			int c = MIN(n, MAXSEG);
			r = blk_xfer(&disks[unit], write ? T_OUT : T_IN, sector, pages, c);
			sector += c * 8UL; pages += c; n -= c;
		}
	irq_restore(f);
	return r;
}

/* what a disk or partition says it is, by its first page */
static bool is_data(const u8 *p) { return !memcmp(p, "JVDATA01", 8); }
static bool is_root(const u8 *p) { return *(const u16 *)(p + 1024 + 56) == 0xEF53 && !memcmp(p + 1024 + 120, "jvroot", 7); } /* ext4, by its label */
static bool is_app(const u8 *p) { return !memcmp(p, "jvmos.conf\0", 11) && !memcmp(p + 257, "ustar", 5); }
static bool marked(int bus, int unit, u64 sector, u64 pg, bool (*is)(const u8 *))
{
	if (!raw_io(bus, unit, false, sector, &pg, 1)) return is((u8 *)pg);
	kprintf("jvmos: cannot read sector %lu of a disk while looking for /data and the application: it is left alone\n", sector); /* never silently: /data would be in memory */
	return false;
}

/* the byte at offset off of the disk, through the one-page cache pg (which holds the page at *have) */
static u8 *disk_at(int bus, int unit, u64 off, u64 pg, u64 *have)
{
	u64 page = off & ~4095UL;
	if (*have != page) {
		if (raw_io(bus, unit, false, page / 512, &pg, 1)) return NULL;
		*have = page;
	}
	return (u8 *)pg + (off - page);
}

/* The whole disk, or a partition of its GPT, that is what `is` says: its extent in 512-byte sectors (part: 0 = whole disk). */
static bool find(int bus, int unit, u64 sectors, int lbs, bool (*is)(const u8 *), u64 *startp, u64 *lenp, int *partp)
{
	if (sectors < 8) return false;
	u64 pg = pmm_alloc_zero(), pg2 = pmm_alloc_zero(), have = ~0UL;
	u64 start = 0, len = 0;
	int part = 0;
	if (marked(bus, unit, 0, pg, is)) len = sectors;
	else {
		u8 *h = disk_at(bus, unit, lbs, pg, &have);
		if (h && !memcmp(h, "EFI PART", 8)) {
			u64 table = *(u64 *)(h + 72) * lbs;
			u32 count = *(u32 *)(h + 80), esize = *(u32 *)(h + 84);
			for (u32 i = 0; i < count && i < 128 && esize == 128 && !len; i++) {
				u8 *e = disk_at(bus, unit, table + i * 128UL, pg, &have);
				if (!e) break;
				if (!(*(u64 *)e | *(u64 *)(e + 8))) continue; /* unused entry */
				u64 first = *(u64 *)(e + 32), last = *(u64 *)(e + 40);
				if (last < first || first * lbs < 4096 || last >= sectors / (lbs / 512)) continue;
				u64 s = first * (lbs / 512), l = (last - first + 1) * (lbs / 512);
				if (l >= 8 && marked(bus, unit, s, pg2, is)) { start = s; len = l; part = i + 1; }
			}
		}
	}
	pmm_free(pg); pmm_free(pg2);
	*startp = start; *lenp = len; *partp = part;
	return len != 0;
}

static bool claim(int bus, int unit, u64 sectors, int lbs)
{
	u64 start, len;
	int part;
	if (data.on || sectors < 512 || !find(bus, unit, sectors, lbs, is_data, &start, &len, &part) || len < 512) return false;
	data.on = true; data.bus = bus; data.unit = unit; data.start = start; data.sectors = len;
	if (part) kprintf("jvmos: /data disk: partition %d of %s, %lu MiB\n", part, bus_name[bus], len / 2048);
	else kprintf("jvmos: /data disk: all of %s, %lu MiB\n", bus_name[bus], len / 2048);
	return true;
}

/* ---- the application disk (deploy.inc) ---- */
#define APP_WINDOW 16
void fs_deploy(u64 size); /* deploy.inc */
static struct { bool on; int bus, unit; u64 start, sectors, have; u64 pg[APP_WINDOW]; } app;

/* len bytes at byte offset off of the application's disk or partition */
long blk_app_read(u64 off, u8 *dst, u64 len)
{
	if (off + len > app.sectors * 512) return -5;
	while (len) {
		u64 w = off / (APP_WINDOW * 4096UL);
		if (w != app.have) {
			u64 sector = w * APP_WINDOW * 8, left = app.sectors - sector;
			int n = MIN((u64)APP_WINDOW, (left + 7) / 8);
			if (raw_io(app.bus, app.unit, false, app.start + sector, app.pg, n)) return -5;
			app.have = w;
		}
		u64 in = off % (APP_WINDOW * 4096UL), c = MIN(len, 4096 - in % 4096);
		memcpy(dst, (u8 *)app.pg[in / 4096] + in % 4096, c);
		dst += c; off += c; len -= c;
	}
	return 0;
}

static bool load_app(int bus, int unit, u64 sectors, int lbs)
{
	u64 start, len;
	int part;
	if (app.on || !find(bus, unit, sectors, lbs, is_app, &start, &len, &part)) return false;
	app.on = true; app.bus = bus; app.unit = unit; app.start = start; app.sectors = len & ~7UL; app.have = ~0UL;
	for (int i = 0; i < APP_WINDOW; i++) app.pg[i] = pmm_alloc();
	fs_deploy(app.sectors * 512);
	for (int i = 0; i < APP_WINDOW; i++) pmm_free(app.pg[i]);
	return true;
}

int blk_app_probe(u64 base, int gsi)
{
	struct vblk *d = &disks[2];
	if (app.on || vblk_init(d, base, gsi)) return -1;
	bool found = load_app(BUS_VIRTIO, 2, d->sectors, 512);
	d->up = false; wr(d, R_STATUS, 0);
	return found ? 0 : -1;
}

int blk_data_probe(u64 base, int gsi)
{
	struct vblk *d = &disks[1];
	if (d->up || data.on || vblk_init(d, base, gsi)) return -1;
	if (claim(BUS_VIRTIO, 1, d->sectors, 512)) return 0;
	d->up = false; wr(d, R_STATUS, 0);
	return -1;
}
/* jv.data=nvme: look for the mark on the NVMe disks. Those without it are stopped again and left to Java. */
void blk_probe_nvme(bool want_data, bool want_app)
{
	for (int i = 0; (want_data && !data.on) || (want_app && !app.on); i++) {
		u64 sectors;
		int lbs, r = nvme_disk(i, &sectors, &lbs);
		if (r == -1) break;
		if (r) continue;
		if (want_app) load_app(BUS_NVME, i, sectors, lbs); /* may be another partition of the disk /data is on */
		if (!(want_data && claim(BUS_NVME, i, sectors, lbs))) nvme_release(i);
	}
	if (want_data && !data.on) kprintf("jvmos: jv.data=nvme: no NVMe disk or partition is marked JVDATA01, /data stays in memory\n");
	if (want_app && !app.on) kprintf("jvmos: jv.app=nvme: no NVMe disk or partition holds an application archive\n");
}
/* The disks of a SCSI adapter: the root file system (ext4 labelled "jvroot"), then /data and the application, each a whole
   disk or a partition. Without a root file system on any of them: -1. */
int blk_probe_scsi(void)
{
	for (int i = 0; ; i++) {
		u64 sectors, start, len;
		int part, r = scsi_disk(i, &sectors);
		if (r == -1) return -1;
		if (r || !find(BUS_SCSI, i, sectors, 512, is_root, &start, &len, &part)) continue;
		root.on = true; root.bus = BUS_SCSI; root.unit = i; root.start = start; root.sectors = blk_sectors = len;
		kprintf("jvmos: root file system: %s %d of %s, %lu MiB\n", part ? "partition" : "unit", part ? part : i, bus_name[BUS_SCSI], len / 2048);
		return 0;
	}
}
void blk_probe_scsi_rest(void)
{
	for (int i = 0; root.on && root.bus == BUS_SCSI; i++) {
		u64 sectors;
		int r = scsi_disk(i, &sectors);
		if (r == -1) break;
		if (r) continue;
		load_app(BUS_SCSI, i, sectors, 512);
		claim(BUS_SCSI, i, sectors, 512);
	}
}
u64 blk_data_blocks(void) { return data.on ? data.sectors / 8 : 0; }
/* n pages from/to 4 KiB block `blk` of the data disk */
long blk_data_io(bool write, u64 blk, const u64 *pages, int n)
{
	if (!data.on || (blk + n) * 8 > data.sectors) return -5;
	return raw_io(data.bus, data.unit, write, data.start + blk * 8, pages, n);
}
long blk_data_flush(void)
{
	u64 f = irq_save();
	long r = 0;
	if (data.bus == BUS_NVME) r = nvme_flush(data.unit);
	else if (data.bus == BUS_SCSI) r = scsi_flush(data.unit);
	else if (disks[data.unit].flush) r = blk_xfer(&disks[data.unit], T_FLUSH, 0, NULL, 0); /* without the feature the device writes through */
	irq_restore(f);
	return r;
}

/* A root image the boot loader put in memory (a multiboot2 module) */
u64 ramroot_base, ramroot_size;
static bool ram_up;
void blk_ram_init(void)
{
	blk_sectors = ramroot_size / 512;
	ram_up = true;
	kprintf("jvmos: root image in memory: %lu MiB at %lx\n", ramroot_size >> 20, ramroot_base);
}

/* read n pages starting at 4 KiB block `blk` into the (physical == virtual) pages */
long blk_read_pages(u64 blk, const u64 *pages, int n)
{
	if (ram_up) {
		if ((blk + n) * 8 > blk_sectors) return -5;
		for (int i = 0; i < n; i++) memcpy((void *)pages[i], (void *)(ramroot_base + (blk + i) * PAGE_SIZE), PAGE_SIZE);
		return 0;
	}
	{ extern bool nvme_active(void); extern long nvme_read_pages(u64, const u64 *, int); if (nvme_active()) return nvme_read_pages(blk, pages, n); }
	if (root.on) {
		if ((blk + n) * 8 > root.sectors) return -5;
		return raw_io(root.bus, root.unit, false, root.start + blk * 8, pages, n);
	}
	if (!disks[0].up) return -5;
	if ((blk + n) * 8 > blk_sectors) return -5;
	while (n > 0) {
		int c = MIN(n, MAXSEG);
		long r = blk_xfer(&disks[0], T_IN, blk * 8, pages, c);
		if (r) return r;
		blk += c; pages += c; n -= c;
	}
	return 0;
}
