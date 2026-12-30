/* Standard output and standard error of the application, each on a virtio console of its own (virtio-mmio, legacy interface;
 * QEMU: -device virtio-serial-device -device virtconsole). The serial port costs an exit to the host for every byte and mixes
 * both with what the kernel says; here a write is one exit. The first device is standard output, the second standard error.
 * A write returns when the host has been told; it waits only while all buffers are under way (a reader that is too slow). */
#include "kernel.h"

#define R_MAGIC 0x000
#define R_VERSION 0x004
#define R_DEVICE_ID 0x008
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
#define TXQ 1 /* the queue from the guest to the host */
#define QN 32
#define NBUF 16

struct vdesc { u64 addr; u32 len; u16 flags, next; };
static struct vcon {
	volatile u8 *regs;
	struct vdesc *desc;
	volatile u16 *avail, *used;
	u16 avail_idx, last_used;
	u32 busy; /* buffers that are under way or being filled */
	u8 *buf[NBUF];
	struct waitq wq;
	int vec;
	bool up;
} con[2];

static inline u32 rd(struct vcon *c, int off) { return *(volatile u32 *)(c->regs + off); }
static inline void wr(struct vcon *c, int off, u32 v) { *(volatile u32 *)(c->regs + off) = v; }

static void reap(struct vcon *c)
{
	__asm__ volatile("" ::: "memory");
	bool any = false;
	for (; c->last_used != c->used[1]; c->last_used++, any = true)
		c->busy &= ~(1u << (*(volatile u32 *)&c->used[2 + 4 * (c->last_used & (QN - 1))] & 31));
	if (any) wake_all(&c->wq);
}
static void vcon_irq(int vec)
{
	for (int i = 0; i < 2; i++) if (con[i].up && con[i].vec == vec) { wr(&con[i], R_INT_ACK, rd(&con[i], R_INT_STATUS)); reap(&con[i]); }
}

bool vcon_up(int i) { return con[i].up; }

void vcon_write(int i, const char *s, u64 n)
{
	struct vcon *c = &con[i];
	u64 f = irq_save();
	while (n) {
		reap(c);
		int b = 0;
		while (b < NBUF && (c->busy & (1u << b))) b++;
		if (b == NBUF) { block_on_timeout(&c->wq, now_ns() + 2000000); continue; }
		c->busy |= 1u << b;
		u32 k = MIN(n, 4096UL);
		memcpy(c->buf[b], s, k); /* may fault and sleep: the buffer is taken */
		c->desc[b] = (struct vdesc){ (u64)c->buf[b], k, 0, 0 };
		c->avail[2 + (c->avail_idx & (QN - 1))] = b;
		__atomic_thread_fence(__ATOMIC_RELEASE);
		c->avail[1] = ++c->avail_idx;
		__atomic_thread_fence(__ATOMIC_SEQ_CST);
		wr(c, R_QUEUE_NOTIFY, TXQ);
		s += k; n -= k;
	}
	irq_restore(f);
}

/* before the machine is switched off: until the host has everything, but not for ever */
void vcon_drain(void)
{
	u64 f = irq_save(), end = now_ns() + 5000000000UL;
	for (int i = 0; i < 2; i++)
		while (con[i].up && con[i].last_used != con[i].avail_idx && now_ns() < end) {
			reap(&con[i]);
			if (con[i].last_used != con[i].avail_idx) block_on_timeout(&con[i].wq, now_ns() + 1000000);
		}
	irq_restore(f);
}

int vcon_init(u64 base, int gsi)
{
	struct vcon *c = con[0].up ? &con[1] : &con[0];
	if (c->up) return -1;
	c->regs = (volatile u8 *)base;
	if (rd(c, R_MAGIC) != 0x74726976 || rd(c, R_DEVICE_ID) != 3 || rd(c, R_VERSION) != 1) return -2;
	wr(c, R_STATUS, 0);
	wr(c, R_STATUS, 1 | 2);
	wr(c, R_GUEST_FEATURES, 0);
	wr(c, R_GUEST_PAGE_SIZE, 4096);
	wr(c, R_QUEUE_SEL, TXQ);
	if (rd(c, R_QUEUE_NUM_MAX) < QN) return -4;
	u64 avail_off = 16UL * QN, used_off = 4096;
	u64 ring = pmm_alloc_contig(2);
	memset((void *)ring, 0, 8192);
	c->desc = (struct vdesc *)ring;
	c->avail = (volatile u16 *)(ring + avail_off);
	c->used = (volatile u16 *)(ring + used_off);
	for (int i = 0; i < NBUF; i++) c->buf[i] = (u8 *)pmm_alloc();
	wr(c, R_QUEUE_NUM, QN);
	wr(c, R_QUEUE_ALIGN, 4096);
	wr(c, R_QUEUE_PFN, (u32)(ring >> 12));
	c->vec = IRQ_VEC_BASE + gsi;
	c->up = true;
	irq_register(c->vec, vcon_irq);
	ioapic_route(gsi, c->vec, false);
	wr(c, R_STATUS, 1 | 2 | 4);
	return 0;
}
