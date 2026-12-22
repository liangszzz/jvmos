/* virtio-balloon, free page reporting only (VIRTIO_BALLOON_F_REPORTING): the host takes back the memory behind pages that
 * are free in here, so that what the JVM gives back (heap uncommit, deleted files in /tmp) really leaves the VM's footprint.
 * Nothing is inflated and nobody has to ask.
 *
 * Every other second a thread looks for 64 KiB blocks that have been free since its last look. It takes them out of the
 * allocator (a reported page must not be touched until the device is done with it), hands them to the device and puts them
 * back. A block is reported again only after something in it has been allocated meanwhile. Legacy virtio-mmio, polled. */
#include "kernel.h"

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
#define R_STATUS 0x070
#define F_REPORTING (1u << 5)
#define REPORT_QUEUE 3 /* inflate, deflate, statistics (QEMU always has it), then reporting */
#define F_NEXT 1
#define F_WRITE 2

struct vdesc { u64 addr; u32 len; u16 flags, next; };

static volatile u8 *regs;
static struct vdesc *desc;
static volatile u16 *avail, *used;
static int qn;
static u16 avail_idx;
static u64 reported_total;

static inline u32 rd(int off) { return *(volatile u32 *)(regs + off); }
static inline void wr(int off, u32 v) { *(volatile u32 *)(regs + off) = v; }

/* hand the segments to the device and wait until it is done; false if it does not answer */
static bool report(const u64 *addr, const u32 *len, int n)
{
	for (int i = 0; i < n; i++)
		desc[i] = (struct vdesc){ addr[i], len[i], (u16)(F_WRITE | (i < n - 1 ? F_NEXT : 0)), (u16)(i + 1) };
	avail[2 + (avail_idx % qn)] = 0;
	__atomic_thread_fence(__ATOMIC_RELEASE);
	avail[1] = ++avail_idx;
	__atomic_thread_fence(__ATOMIC_SEQ_CST);
	wr(R_QUEUE_NOTIFY, REPORT_QUEUE);
	for (int i = 0; i < 5000; i++) {
		__asm__ volatile("" ::: "memory");
		if (used[1] == avail_idx) return true;
		u64 f = irq_save();
		sleep_until(now_ns() + 1000000);
		irq_restore(f);
	}
	return false;
}

static void balloon_thread(void *arg)
{
	(void)arg;
	static u64 addr[64];
	static u32 len[64];
	int max = MIN(qn, 64);
	u64 last_log = 0;
	for (;;) {
		u64 f = irq_save();
		sleep_until(now_ns() + 2000000000UL);
		irq_restore(f);
		pmm_report_scan(); /* blocks free now and at the previous scan become candidates */
		u64 round = 0;
		for (;;) {
			int n = pmm_report_take(addr, len, max);
			if (!n) break;
			bool ok = report(addr, len, n);
			if (!ok) { /* the device may still write to them: they stay taken */
				kprintf("jvmos: balloon: the device does not answer, no more page reporting\n");
				return;
			}
			for (int i = 0; i < n; i++) { pmm_report_return(addr[i], len[i]); round += len[i]; }
		}
		reported_total += round;
		if (round >= (64UL << 20) && now_ns() - last_log > 10000000000UL) {
			kprintf("jvmos: balloon: %lu MiB of free memory returned to the host (%lu MiB since boot)\n", round >> 20, reported_total >> 20);
			last_log = now_ns();
		}
	}
}

int balloon_init(u64 base)
{
	if (regs) return -1;
	regs = (volatile u8 *)base;
	if (rd(R_DEVICE_ID) != 5 || !(rd(R_HOST_FEATURES) & F_REPORTING)) { regs = NULL; return -1; }
	wr(R_STATUS, 0);
	wr(R_STATUS, 1 | 2);
	wr(R_GUEST_FEATURES, F_REPORTING);
	wr(R_GUEST_PAGE_SIZE, 4096);
	wr(R_QUEUE_SEL, REPORT_QUEUE);
	qn = rd(R_QUEUE_NUM_MAX);
	if (qn < 2) { wr(R_STATUS, 0); regs = NULL; return -1; }
	u64 avail_off = 16UL * qn, used_off = ALIGN_UP(avail_off + 6 + 2UL * qn, 4096), total = used_off + ALIGN_UP(6 + 8UL * qn, 4096);
	u64 ring = pmm_alloc_contig(total / PAGE_SIZE);
	memset((void *)ring, 0, total);
	desc = (struct vdesc *)ring;
	avail = (volatile u16 *)(ring + avail_off);
	used = (volatile u16 *)(ring + used_off);
	avail[0] = 1; /* no interrupts: the thread polls */
	wr(R_QUEUE_NUM, qn);
	wr(R_QUEUE_ALIGN, 4096);
	wr(R_QUEUE_PFN, (u32)(ring >> 12));
	wr(R_STATUS, 1 | 2 | 4);
	thread_create_kernel("balloon", balloon_thread, NULL);
	kprintf("jvmos: virtio-balloon: free memory is reported to the host\n");
	return 0;
}
