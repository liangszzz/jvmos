/* NVMe driver of the platform layer: the root file system (read only) and the disk /data is kept on. Page-granular like
 * blk.c, up to NSLOT commands in flight per controller, completion by MSI-X (with a timed re-check).
 * The Java driver is separate and uses the controllers this one does not keep. */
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
#define NCTRL 4

struct sqe { u32 cdw0, nsid, rsvd[4]; u64 prp1, prp2; u32 cdw10, cdw11, cdw12, cdw13, cdw14, cdw15; };
struct cqe { u32 dw0, dw1; u16 sqhd, sqid; u32 dw3; };
struct nreq { volatile int busy, done; u32 status; struct waitq wq; u64 *prp; };
struct queue { struct sqe *sq; volatile struct cqe *cq; u32 tail, head, phase, size, id; };

struct nvme {
	int vec;
	volatile u8 *regs;
	struct queue admq, ioq;
	struct nreq reqs[NSLOT];
	struct waitq slot_wq;
	int dstrd, maxseg, lbs, bdf;
	u16 cid;
	u64 sectors; /* of 512 bytes */
	bool up, vwc;
};
static struct nvme ctrls[NCTRL];
static struct nvme *rootc;
extern volatile u64 blk_sectors, blk_reads, blk_pages;

static inline u32 rd32(struct nvme *c, int off) { return *(volatile u32 *)(c->regs + off); }
static inline void wr32(struct nvme *c, int off, u32 v) { *(volatile u32 *)(c->regs + off) = v; }
static void wr64(struct nvme *c, int off, u64 v) { wr32(c, off, (u32)v); wr32(c, off + 4, v >> 32); }
static void doorbell(struct nvme *c, struct queue *q, bool cq, u32 v) { wr32(c, R_DB + ((2 * q->id + cq) << (2 + c->dstrd)), v); }

static void submit(struct nvme *c, struct queue *q, const struct sqe *e)
{
	q->sq[q->tail] = *e;
	q->tail = (q->tail + 1) % q->size;
	__atomic_thread_fence(__ATOMIC_SEQ_CST);
	doorbell(c, q, false, q->tail);
}

/* the next completion of q, if there is one */
static bool next_completion(struct nvme *c, struct queue *q, u32 *cid, u32 *status)
{
	u32 dw3 = __atomic_load_n(&q->cq[q->head].dw3, __ATOMIC_ACQUIRE);
	if (((dw3 >> 16) & 1) != q->phase) return false;
	__atomic_thread_fence(__ATOMIC_ACQUIRE);
	*cid = dw3 & 0xffff; *status = dw3 >> 17;
	q->head = (q->head + 1) % q->size;
	if (!q->head) q->phase ^= 1;
	doorbell(c, q, true, q->head);
	return true;
}

static int wait_ready(struct nvme *c, u32 want, u64 timeout_ns)
{
	u64 end = now_ns() + timeout_ns;
	while ((rd32(c, R_CSTS) & 1) != want) {
		if (rd32(c, R_CSTS) & 2) return -1;
		if (now_ns() > end) return -1;
		cpu_relax();
	}
	return 0;
}

/* admin commands run once, at boot: poll */
static int admin(struct nvme *c, struct sqe *e)
{
	e->cdw0 |= (u32)c->cid++ << 16;
	submit(c, &c->admq, e);
	u64 end = now_ns() + 10000000000UL;
	u32 id, st;
	while (!next_completion(c, &c->admq, &id, &st)) {
		if (now_ns() > end) return -1;
		cpu_relax();
	}
	return st ? -1 : 0;
}

static void reap(struct nvme *c)
{
	u32 cid, st;
	while (next_completion(c, &c->ioq, &cid, &st))
		if (cid < NSLOT) { c->reqs[cid].status = st; c->reqs[cid].done = 1; wake_all(&c->reqs[cid].wq); }
}

static void nvme_irq(int vec)
{
	for (u32 i = 0; i < ARRAY_SIZE(ctrls); i++)
		if (ctrls[i].up && ctrls[i].vec == vec) reap(&ctrls[i]);
}

static void queue_alloc(struct queue *q, u32 id, u32 size)
{
	q->sq = (struct sqe *)pmm_alloc_zero();
	q->cq = (volatile struct cqe *)pmm_alloc_zero();
	q->tail = q->head = 0; q->phase = 1; q->size = size; q->id = id;
}

/* Bring up controller number idx (in bus order). Returns 0, or a negative number if there is none or it fails. */
static int ctrl_init(int idx)
{
	struct nvme *c = &ctrls[idx];
	if (c->up) return 0;
	struct pcidev *d = pci_find(0x010802, idx);
	if (!d || !d->bar[0]) return -1;
	c->regs = (volatile u8 *)d->bar[0];
	u64 cap = rd32(c, R_CAP) | ((u64)rd32(c, R_CAP + 4) << 32);
	u64 timeout = ((cap >> 24) & 0xff) * 500000000UL + 1000000000UL;
	c->dstrd = (cap >> 32) & 0xf;
	c->maxseg = MAXSEG;
	if ((cap >> 48) & 0xf) return -2; /* 4 KiB pages unsupported */
	wr32(c, R_CC, 0);
	if (wait_ready(c, 0, timeout)) return -3;
	queue_alloc(&c->admq, 0, 16);
	queue_alloc(&c->ioq, 1, QD);
	wr32(c, R_AQA, (15 << 16) | 15);
	wr64(c, R_ASQ, (u64)c->admq.sq); wr64(c, R_ACQ, (u64)c->admq.cq);
	wr32(c, R_CC, 1 | (6 << 16) | (4 << 20));
	if (wait_ready(c, 1, timeout)) return -4;
	u64 maddr, mdata;
	bool msix = !arch_msi_alloc(d->bus << 8 | d->dev << 3 | d->fn, &c->vec, &maddr, &mdata) && pci_msix(d, maddr, mdata) == 0; /* one vector per controller */
	if (msix) irq_register(c->vec, nvme_irq);

	u8 *id = (u8 *)pmm_alloc_zero();
	if (admin(c, &(struct sqe){ .cdw0 = 0x09, .cdw10 = 0x07 })) return -5;                     /* one I/O queue pair */
	if (admin(c, &(struct sqe){ .cdw0 = 0x06, .prp1 = (u64)id, .cdw10 = 1 })) return -6;       /* identify controller */
	if (id[77] && id[77] < 5) c->maxseg = MIN(MAXSEG, 1 << id[77]);
	c->vwc = id[525] & 1;
	if (admin(c, &(struct sqe){ .cdw0 = 0x05, .prp1 = (u64)c->ioq.cq, .cdw10 = ((QD - 1) << 16) | 1, .cdw11 = (msix ? 2 : 0) | 1 })) return -7;
	if (admin(c, &(struct sqe){ .cdw0 = 0x01, .prp1 = (u64)c->ioq.sq, .cdw10 = ((QD - 1) << 16) | 1, .cdw11 = (1 << 16) | 1 })) return -8;
	if (admin(c, &(struct sqe){ .cdw0 = 0x06, .nsid = 1, .prp1 = (u64)id, .cdw10 = 0 })) return -9; /* identify namespace 1 */
	u64 nsze = *(u64 *)id;
	c->lbs = 1 << ((*(u32 *)(id + 128 + 4 * (id[26] & 0xf)) >> 16) & 0xff);
	pmm_free((u64)id);
	if (!nsze || (c->lbs != 512 && c->lbs != 4096)) return -10;
	for (int i = 0; i < NSLOT; i++) c->reqs[i].prp = (u64 *)pmm_alloc_zero();
	c->sectors = nsze * (c->lbs / 512);
	c->bdf = (d->bus << 8) | (d->dev << 3) | d->fn;
	c->up = true;
	kprintf("jvmos: nvme %02x:%02x.%d: %lu MiB, %d-byte blocks, %s\n", d->bus, d->dev, d->fn, c->sectors / 2048, c->lbs, msix ? "MSI-X" : "polled");
	return 0;
}

/* Take the first NVMe controller as the root disk. */
int nvme_init(void)
{
	int r = ctrl_init(0);
	if (!r) { rootc = &ctrls[0]; blk_sectors = rootc->sectors; }
	return r;
}

bool nvme_active(void) { return rootc != NULL; }
/* is the function one the platform layer keeps for itself (Java must leave it alone)? */
bool nvme_owns(int bdf)
{
	for (int i = 0; i < NCTRL; i++) if (ctrls[i].up && ctrls[i].bdf == bdf) return true;
	return false;
}

int nvme_root_bdf(void) { return rootc ? rootc->bdf : -1; }

/* For the search for the /data disk: bring up controller idx. -1: there is none, -2: it is not to be had (the root disk,
   or it does not come up). */
int nvme_disk(int idx, u64 *sectors, int *lbs)
{
	if (idx >= NCTRL || !pci_find(0x010802, idx)) return -1;
	if (rootc == &ctrls[idx] || ctrl_init(idx)) return -2;
	*sectors = ctrls[idx].sectors; *lbs = ctrls[idx].lbs;
	return 0;
}
/* Not the disk we are looking for: stop the controller, so that Java finds it as after a reset. */
void nvme_release(int idx)
{
	struct nvme *c = &ctrls[idx];
	wr32(c, R_CC, 0);
	wait_ready(c, 0, 2000000000UL);
	c->up = false;
}

/* One command: op 0 flush, 1 write, 2 read; n (<= maxseg) pages at logical block lba. May sleep: call with interrupts off
   from a thread. */
static long xfer(struct nvme *c, int op, u64 lba, const u64 *pages, int n)
{
	int s;
	for (;;) {
		for (s = 0; s < NSLOT; s++) if (!c->reqs[s].busy) break;
		if (s < NSLOT) break;
		block_on_timeout(&c->slot_wq, now_ns() + 2000000);
		reap(c);
	}
	struct nreq *rq = &c->reqs[s];
	rq->busy = 1; rq->done = 0;
	struct sqe e = { .cdw0 = op | ((u32)s << 16), .nsid = 1 };
	if (n) {
		e.prp1 = pages[0];
		if (n == 2) e.prp2 = pages[1];
		else if (n > 2) { for (int i = 1; i < n; i++) rq->prp[i - 1] = pages[i]; e.prp2 = (u64)rq->prp; }
		e.cdw10 = (u32)lba; e.cdw11 = lba >> 32; e.cdw12 = n * (4096 / c->lbs) - 1;
	}
	submit(c, &c->ioq, &e);
	while (!rq->done) {
		block_on_timeout(&rq->wq, now_ns() + 2000000); /* the timeout covers a missed edge interrupt */
		reap(c);
	}
	long r = rq->status ? -5 : 0;
	rq->busy = 0;
	wake_one(&c->slot_wq);
	if (op == 2) { blk_reads++; blk_pages += n; }
	return r;
}

/* n pages from/to 512-byte sector `sector` of controller idx */
long nvme_io(int idx, bool write, u64 sector, const u64 *pages, int n)
{
	struct nvme *c = &ctrls[idx];
	if (!c->up || sector + n * 8UL > c->sectors || sector % (c->lbs / 512)) return -5;
	while (n > 0) {
		int k = MIN(n, c->maxseg);
		long r = xfer(c, write ? 1 : 2, sector / (c->lbs / 512), pages, k);
		if (r) return r;
		sector += k * 8UL; pages += k; n -= k;
	}
	return 0;
}
long nvme_flush(int idx)
{
	struct nvme *c = &ctrls[idx];
	return !c->vwc ? 0 : xfer(c, 0, 0, NULL, 0); /* without a volatile cache a completed write is on the medium */
}

long nvme_read_pages(u64 blk, const u64 *pages, int n) { return nvme_io(rootc - ctrls, false, blk * 8, pages, n); }
