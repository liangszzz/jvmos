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

struct vdesc { u64 addr; u32 len; u16 flags, next; };
struct slot { u32 type, rsvd; u64 sector; u8 status; u8 pad[7]; };
struct req { volatile int busy, done; struct waitq wq; };

static volatile u8 *regs;
static struct vdesc *desc;
static volatile u16 *avail, *used; /* flags, idx, ring... */
static struct slot *slots;
static struct req reqs[NSLOT];
static struct waitq slot_wq;
static u16 avail_idx, last_used;
volatile u64 blk_sectors, blk_reads, blk_pages;
static bool blk_up;

static inline u32 rd(int off) { return *(volatile u32 *)(regs + off); }
static inline void wr(int off, u32 v) { *(volatile u32 *)(regs + off) = v; }

/* completed requests: used ring entries -> done flags (giant lock held) */
static void reap(void)
{
	__asm__ volatile("" ::: "memory");
	while (last_used != used[1]) {
		u32 id = *(volatile u32 *)&used[2 + 4 * (last_used & (QN - 1))]; /* ring entry: id (u32), len (u32) */
		u16 slot = id / DPS;
		last_used++;
		__atomic_thread_fence(__ATOMIC_ACQUIRE);
		if (slot < NSLOT) { reqs[slot].done = 1; wake_all(&reqs[slot].wq); }
	}
}

static void blk_irq(int vec)
{
	wr(R_INT_ACK, rd(R_INT_STATUS)); /* ack first, then reap: a completion after the ack raises a new edge */
	reap();
}

int blk_init(u64 base, int gsi)
{
	if (blk_up) return -1;
	regs = (volatile u8 *)base;
	if (rd(R_MAGIC) != 0x74726976 || rd(R_DEVICE_ID) != 2) return -2;
	if (rd(R_VERSION) != 1) { kprintf("jkern: blk: only the legacy virtio-mmio interface is implemented\n"); return -3; }
	wr(R_STATUS, 0);
	wr(R_STATUS, 1 | 2);
	wr(R_GUEST_FEATURES, 0); /* plain: no seg_max, no flush, no event index */
	wr(R_GUEST_PAGE_SIZE, 4096);
	wr(R_QUEUE_SEL, 0);
	if (rd(R_QUEUE_NUM_MAX) < QN) return -4;
	u64 avail_off = 16UL * QN, used_off = ALIGN_UP(avail_off + 6 + 2UL * QN, 4096), total = used_off + ALIGN_UP(6 + 8UL * QN, 4096);
	u64 ring = pmm_alloc_contig(total / PAGE_SIZE);
	memset((void *)ring, 0, total);
	desc = (struct vdesc *)ring;
	avail = (volatile u16 *)(ring + avail_off);
	used = (volatile u16 *)(ring + used_off);
	wr(R_QUEUE_NUM, QN);
	wr(R_QUEUE_ALIGN, 4096);
	wr(R_QUEUE_PFN, (u32)(ring >> 12));
	slots = (struct slot *)pmm_alloc_zero();
	u32 lo = rd(R_CONFIG), hi = rd(R_CONFIG + 4);
	blk_sectors = ((u64)hi << 32) | lo;
	irq_register(IRQ_VEC_BASE + gsi, blk_irq);
	ioapic_route(gsi, IRQ_VEC_BASE + gsi, false);
	wr(R_STATUS, 1 | 2 | 4);
	blk_up = true;
	kprintf("jkern: virtio-blk %lx (gsi %d): %lu MiB\n", base, gsi, blk_sectors / 2048);
	return 0;
}

/* Transfer n (<= MAXSEG) pages starting at disk sector `sector`. Returns 0 or -EIO. May sleep:
   call with interrupts off from a thread. */
static long blk_xfer(int write, u64 sector, const u64 *pages, int n)
{
	int s;
	for (;;) {
		for (s = 0; s < NSLOT; s++) if (!reqs[s].busy) break;
		if (s < NSLOT) break;
		block_on_timeout(&slot_wq, now_ns() + 2000000);
		reap();
	}
	struct req *rq = &reqs[s];
	rq->busy = 1; rq->done = 0;
	struct slot *sl = &slots[s];
	sl->type = write ? T_OUT : T_IN; sl->rsvd = 0; sl->sector = sector; sl->status = 0xff;
	int d = s * DPS;
	desc[d] = (struct vdesc){ (u64)sl, 16, F_NEXT, d + 1 };
	for (int i = 0; i < n; i++)
		desc[d + 1 + i] = (struct vdesc){ pages[i], PAGE_SIZE, (u16)(F_NEXT | (write ? 0 : F_WRITE)), d + 2 + i };
	desc[d + 1 + n] = (struct vdesc){ (u64)&sl->status, 1, F_WRITE, 0 };
	avail[2 + (avail_idx & (QN - 1))] = d;
	__atomic_thread_fence(__ATOMIC_RELEASE);
	avail_idx++;
	avail[1] = avail_idx;
	__atomic_thread_fence(__ATOMIC_SEQ_CST);
	wr(R_QUEUE_NOTIFY, 0);
	while (!rq->done) {
		block_on_timeout(&rq->wq, now_ns() + 2000000); /* the timeout covers a missed edge interrupt */
		reap();
	}
	long r = sl->status == 0 ? 0 : -5;
	rq->busy = 0;
	wake_one(&slot_wq);
	blk_reads++; blk_pages += n;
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
	if (!blk_up) return -5;
	if ((blk + n) * 8 > blk_sectors) return -5;
	while (n > 0) {
		int c = MIN(n, MAXSEG);
		long r = blk_xfer(0, blk * 8, pages, c);
		if (r) return r;
		blk += c; pages += c; n -= c;
	}
	return 0;
}
