/* virtio-blk (virtio-mmio, legacy interface) driver of the platform layer: the native replacement for
 * the block layer LKL used to provide. Requests are page-granular (4 KiB) scatter/gather transfers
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
#define NBLK 2 /* the root disk and the data disk (/data) */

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
static struct vblk disks[NBLK]; /* 0: root, 1: data */
volatile u64 blk_sectors, blk_reads, blk_pages;

static inline u32 rd(struct vblk *d, int off) { return *(volatile u32 *)(d->regs + off); }
static inline void wr(struct vblk *d, int off, u32 v) { *(volatile u32 *)(d->regs + off) = v; }

/* completed requests: used ring entries -> done flags (giant lock held) */
static void reap(struct vblk *d)
{
	__asm__ volatile("" ::: "memory");
	while (d->last_used != d->used[1]) {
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
	if (rd(d, R_VERSION) != 1) { kprintf("jkern: blk: only the legacy virtio-mmio interface is implemented\n"); return -3; }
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
	ioapic_route(gsi, d->vec, false);
	wr(d, R_STATUS, 1 | 2 | 4);
	kprintf("jkern: virtio-blk %lx (gsi %d): %lu MiB\n", base, gsi, d->sectors / 2048);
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

/* ---- the data disk: claimed only if its first bytes say it is ours, everything else is left alone ---- */
int blk_data_probe(u64 base, int gsi)
{
	struct vblk *d = &disks[1];
	if (d->up || vblk_init(d, base, gsi)) return -1;
	u64 pg = pmm_alloc_zero();
	u64 f = irq_save();
	long r = d->sectors >= 8 ? blk_xfer(d, T_IN, 0, &pg, 1) : -5;
	irq_restore(f);
	bool ours = !r && !memcmp((void *)pg, "JKDATA01", 8);
	pmm_free(pg);
	if (!ours) { d->up = false; wr(d, R_STATUS, 0); return -1; }
	return 0;
}
u64 blk_data_blocks(void) { return disks[1].up ? disks[1].sectors / 8 : 0; }
/* n pages from/to 4 KiB block `blk` of the data disk */
long blk_data_io(bool write, u64 blk, const u64 *pages, int n)
{
	struct vblk *d = &disks[1];
	if (!d->up || (blk + n) * 8 > d->sectors) return -5;
	while (n > 0) {
		int c = MIN(n, MAXSEG);
		u64 f = irq_save();
		long r = blk_xfer(d, write ? T_OUT : T_IN, blk * 8, pages, c);
		irq_restore(f);
		if (r) return r;
		blk += c; pages += c; n -= c;
	}
	return 0;
}
long blk_data_flush(void)
{
	struct vblk *d = &disks[1];
	if (!d->flush) return 0; /* without the feature the device writes through */
	u64 f = irq_save();
	long r = blk_xfer(d, T_FLUSH, 0, NULL, 0);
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
	kprintf("jkern: root image in memory: %lu MiB at %lx\n", ramroot_size >> 20, ramroot_base);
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
