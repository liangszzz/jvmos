/* NVMe driver of the platform layer: the root file system on a PCIe disk. Read only (the root is mounted read-only),
 * page-granular like blk.c, up to NSLOT commands in flight, completion by MSI-X (with a timed re-check).
 * The Java driver (form C) is separate and uses the other controllers. */
#include "kernel.h"
#include "pci.h"

#define R_CAP 0x00
#define R_CC 0x14
#define R_CSTS 0x1c
#define R_AQA 0x24
#define R_ASQ 0x28
#define R_ACQ 0x30
#define R_DB 0x1000

#define QD 64
#define NSLOT 32
#define MAXSEG 16
#define VEC_NVME 0x70

struct sqe { u32 cdw0, nsid, rsvd[4]; u64 prp1, prp2; u32 cdw10, cdw11, cdw12, cdw13, cdw14, cdw15; };
struct cqe { u32 dw0, dw1; u16 sqhd, sqid; u32 dw3; };
struct nreq { volatile int busy, done; u32 status; struct waitq wq; u64 *prp; };
struct queue { struct sqe *sq; volatile struct cqe *cq; u32 tail, head, phase, size, id; };

static volatile u8 *regs;
static int dstrd;
static struct queue admq, ioq;
static struct nreq reqs[NSLOT];
static struct waitq slot_wq;
static int maxseg = MAXSEG, lbs = 512;
static bool nvme_up;
static int root_bdf = -1;
extern volatile u64 blk_sectors, blk_reads, blk_pages;

static inline u32 rd32(int off) { return *(volatile u32 *)(regs + off); }
static inline void wr32(int off, u32 v) { *(volatile u32 *)(regs + off) = v; }
static void wr64(int off, u64 v) { wr32(off, (u32)v); wr32(off + 4, v >> 32); }
static void doorbell(struct queue *q, bool cq, u32 v) { wr32(R_DB + ((2 * q->id + cq) << (2 + dstrd)), v); }

static void submit(struct queue *q, const struct sqe *e)
{
	q->sq[q->tail] = *e;
	q->tail = (q->tail + 1) % q->size;
	__atomic_thread_fence(__ATOMIC_SEQ_CST);
	doorbell(q, false, q->tail);
}

/* the next completion of q, if there is one */
static bool next_completion(struct queue *q, u32 *cid, u32 *status)
{
	__asm__ volatile("" ::: "memory");
	u32 dw3 = q->cq[q->head].dw3;
	if (((dw3 >> 16) & 1) != q->phase) return false;
	__atomic_thread_fence(__ATOMIC_ACQUIRE);
	*cid = dw3 & 0xffff; *status = dw3 >> 17;
	q->head = (q->head + 1) % q->size;
	if (!q->head) q->phase ^= 1;
	doorbell(q, true, q->head);
	return true;
}

static int wait_ready(u32 want, u64 timeout_ns)
{
	u64 end = now_ns() + timeout_ns;
	while ((rd32(R_CSTS) & 1) != want) {
		if (rd32(R_CSTS) & 2) return -1;
		if (now_ns() > end) return -1;
		__builtin_ia32_pause();
	}
	return 0;
}

/* admin commands run once, at boot: poll */
static int admin(struct sqe *e)
{
	static u16 cid;
	e->cdw0 |= (u32)cid++ << 16;
	submit(&admq, e);
	u64 end = now_ns() + 10000000000UL;
	u32 c, st;
	while (!next_completion(&admq, &c, &st)) {
		if (now_ns() > end) return -1;
		__builtin_ia32_pause();
	}
	return st ? -1 : 0;
}

static void reap(void)
{
	u32 cid, st;
	while (next_completion(&ioq, &cid, &st))
		if (cid < NSLOT) { reqs[cid].status = st; reqs[cid].done = 1; wake_all(&reqs[cid].wq); }
}

static void nvme_irq(int vec) { reap(); }

static void queue_alloc(struct queue *q, u32 id, u32 size)
{
	q->sq = (struct sqe *)pmm_alloc_zero();
	q->cq = (volatile struct cqe *)pmm_alloc_zero();
	q->tail = q->head = 0; q->phase = 1; q->size = size; q->id = id;
}

/* Take the first NVMe controller as the root disk. Returns 0, or a negative number if there is none or it fails. */
int nvme_init(void)
{
	struct pcidev *d = pci_find(0x010802, 0);
	if (!d || !d->bar[0]) return -1;
	regs = (volatile u8 *)d->bar[0];
	u64 cap = rd32(R_CAP) | ((u64)rd32(R_CAP + 4) << 32);
	u64 timeout = ((cap >> 24) & 0xff) * 500000000UL + 1000000000UL;
	dstrd = (cap >> 32) & 0xf;
	if ((cap >> 48) & 0xf) return -2; /* 4 KiB pages unsupported */
	wr32(R_CC, 0);
	if (wait_ready(0, timeout)) return -3;
	queue_alloc(&admq, 0, 16);
	queue_alloc(&ioq, 1, QD);
	wr32(R_AQA, (15 << 16) | 15);
	wr64(R_ASQ, (u64)admq.sq); wr64(R_ACQ, (u64)admq.cq);
	wr32(R_CC, 1 | (6 << 16) | (4 << 20));
	if (wait_ready(1, timeout)) return -4;
	bool msix = pci_msix(d, VEC_NVME) == 0;
	if (msix) irq_register(VEC_NVME, nvme_irq);

	u8 *id = (u8 *)pmm_alloc_zero();
	if (admin(&(struct sqe){ .cdw0 = 0x09, .cdw10 = 0x07 })) return -5;                     /* one I/O queue pair */
	if (admin(&(struct sqe){ .cdw0 = 0x06, .prp1 = (u64)id, .cdw10 = 1 })) return -6;       /* identify controller */
	if (id[77] && id[77] < 5) maxseg = MIN(MAXSEG, 1 << id[77]);
	if (admin(&(struct sqe){ .cdw0 = 0x05, .prp1 = (u64)ioq.cq, .cdw10 = ((QD - 1) << 16) | 1, .cdw11 = (msix ? 2 : 0) | 1 })) return -7;
	if (admin(&(struct sqe){ .cdw0 = 0x01, .prp1 = (u64)ioq.sq, .cdw10 = ((QD - 1) << 16) | 1, .cdw11 = (1 << 16) | 1 })) return -8;
	if (admin(&(struct sqe){ .cdw0 = 0x06, .nsid = 1, .prp1 = (u64)id, .cdw10 = 0 })) return -9; /* identify namespace 1 */
	u64 nsze = *(u64 *)id;
	lbs = 1 << ((*(u32 *)(id + 128 + 4 * (id[26] & 0xf)) >> 16) & 0xff);
	if (!nsze || (lbs != 512 && lbs != 4096)) return -10;
	for (int i = 0; i < NSLOT; i++) reqs[i].prp = (u64 *)pmm_alloc_zero();
	blk_sectors = nsze * (lbs / 512);
	root_bdf = (d->bus << 8) | (d->dev << 3) | d->fn;
	nvme_up = true;
	kprintf("jkern: nvme %02x:%02x.%d: %lu MiB, %d-byte blocks, %s\n", d->bus, d->dev, d->fn, blk_sectors / 2048, lbs, msix ? "MSI-X" : "polled");
	return 0;
}

bool nvme_active(void) { return nvme_up; }
int nvme_root_bdf(void) { return root_bdf; }

/* Read n (<= MAXSEG) pages starting at 4 KiB block `blk`. May sleep: call with interrupts off from a thread. */
static long xfer(u64 blk, const u64 *pages, int n)
{
	int s;
	for (;;) {
		for (s = 0; s < NSLOT; s++) if (!reqs[s].busy) break;
		if (s < NSLOT) break;
		block_on_timeout(&slot_wq, now_ns() + 2000000);
		reap();
	}
	struct nreq *rq = &reqs[s];
	rq->busy = 1; rq->done = 0;
	struct sqe e = { .cdw0 = 0x02 | ((u32)s << 16), .nsid = 1, .prp1 = pages[0] };
	if (n == 2) e.prp2 = pages[1];
	else if (n > 2) { for (int i = 1; i < n; i++) rq->prp[i - 1] = pages[i]; e.prp2 = (u64)rq->prp; }
	u64 lba = blk * (4096 / lbs);
	e.cdw10 = (u32)lba; e.cdw11 = lba >> 32; e.cdw12 = n * (4096 / lbs) - 1;
	submit(&ioq, &e);
	while (!rq->done) {
		block_on_timeout(&rq->wq, now_ns() + 2000000); /* the timeout covers a missed edge interrupt */
		reap();
	}
	long r = rq->status ? -5 : 0;
	rq->busy = 0;
	wake_one(&slot_wq);
	blk_reads++; blk_pages += n;
	return r;
}

long nvme_read_pages(u64 blk, const u64 *pages, int n)
{
	if ((blk + n) * 8 > blk_sectors) return -5;
	while (n > 0) {
		int c = MIN(n, maxseg);
		long r = xfer(blk, pages, c);
		if (r) return r;
		blk += c; pages += c; n -= c;
	}
	return 0;
}
