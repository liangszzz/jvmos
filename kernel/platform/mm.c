/* physical frames, kernel heap, and the (single) user address space */
#include "kernel.h"
#include "fs.h"

extern char kernel_end[];
u64 kernel_end_pa;

/* ---------------- physical frames: bitmap below 4 GiB ---------------- */
#define PTE_P 1UL
#define PTE_RW 2UL
#define PTE_PS 0x80UL
#define PTE_KEPT 0x200UL /* frame kept while not present (PROT_NONE) */
#define PTE_SHARED 0x400UL /* the frame belongs to a tmpfs file, not to this mapping */
#define PTE_ADDR 0x000ffffffffff000UL

#define MAX_FRAMES (USER_BASE >> 12) /* all that the identity map can hold */
static u64 frame_bitmap[MAX_FRAMES / 64]; /* 1 = used */
static u64 nr_total, nr_free;
u64 ram_end; /* physical address above all usable memory */
static u64 scan_hint;

struct hvm_start_info {
	u32 magic, version, flags, nr_modules;
	u64 modlist_paddr, cmdline_paddr, rsdp_paddr, memmap_paddr;
	u32 memmap_entries, reserved;
};
struct hvm_memmap_entry { u64 addr, size; u32 type, reserved; };
struct hvm_modlist_entry { u64 paddr, size, cmdline_paddr, reserved; };

static inline void bm_set(u64 f) { frame_bitmap[f / 64] |= 1UL << (f % 64); }
static inline void bm_clr(u64 f) { frame_bitmap[f / 64] &= ~(1UL << (f % 64)); }
static inline bool bm_test(u64 f) { return frame_bitmap[f / 64] >> (f % 64) & 1; }

void pmm_init(void *si_)
{
	struct hvm_start_info *si = si_;
	memset(frame_bitmap, 0xff, sizeof frame_bitmap);
	kernel_end_pa = ALIGN_UP((u64)kernel_end, PAGE_SIZE);
	struct hvm_memmap_entry *mm = (void *)si->memmap_paddr;
	/* the boot code maps 4 GiB; map the memory above it with 1 GiB pages, so that here too virtual = physical */
	u32 ea, eb, ec, ed;
	cpuid(0x80000001, 0, &ea, &eb, &ec, &ed);
	bool gbpages = ed & (1 << 26);
	for (u32 i = 0; i < si->memmap_entries; i++)
		if (mm[i].type == 1 && mm[i].addr + mm[i].size > ram_end) ram_end = MIN(mm[i].addr + mm[i].size, USER_BASE);
	if (!gbpages && ram_end > (1UL << 32)) ram_end = 1UL << 32;
	for (u64 g = 4; g < (ram_end + (1UL << 30) - 1) >> 30; g++) {
		extern u64 boot_pdpt[];
		boot_pdpt[g] = (g << 30) | PTE_P | PTE_RW | PTE_PS;
	}
	for (u32 i = 0; i < si->memmap_entries; i++) {
		if (mm[i].type != 1) continue;
		u64 s = ALIGN_UP(mm[i].addr, PAGE_SIZE), e = ALIGN_DOWN(mm[i].addr + mm[i].size, PAGE_SIZE);
		if (e > ram_end) e = ram_end;
		for (u64 a = s; a < e; a += PAGE_SIZE) {
			if (a < 0x100000 || a < kernel_end_pa) continue;
			if (a >= 0xF0000000UL && a < (1UL << 32)) continue; /* the uncached window */
			bm_clr(a >> 12); nr_free++; nr_total++;
		}
	}
	/* keep modules and cmdline */
	struct hvm_modlist_entry *ml = (void *)si->modlist_paddr;
	for (u32 i = 0; i < si->nr_modules; i++)
		for (u64 a = ALIGN_DOWN(ml[i].paddr, PAGE_SIZE); a < ml[i].paddr + ml[i].size; a += PAGE_SIZE)
			if (!bm_test(a >> 12)) { bm_set(a >> 12); nr_free--; }
	u64 c = ALIGN_DOWN(si->cmdline_paddr, PAGE_SIZE);
	if (c && !bm_test(c >> 12)) { bm_set(c >> 12); nr_free--; }
	scan_hint = kernel_end_pa >> 12;
}

/* Free page reporting (balloon.c), in blocks of 16 frames: 64 KiB. A block is "told" once the host has it back, until
   something in it is allocated again. */
#define RB 16
static u8 told[MAX_FRAMES / RB / 8], idle[MAX_FRAMES / RB / 8];
static inline void rb_used(u64 fr) { u64 b = fr / RB; told[b / 8] &= ~(1 << (b % 8)); idle[b / 8] &= ~(1 << (b % 8)); }
static inline bool rb_free(u64 b) { return !(frame_bitmap[b * RB / 64] >> (b * RB % 64) & 0xffff); }
static u8 candidate[MAX_FRAMES / RB / 8];
static u64 report_next;

/* free at the previous scan and still free: worth reporting (a block that is reused at once is not) */
void pmm_report_scan(void)
{
	u64 f = irq_save();
	for (u64 b = 0; b < MAX_FRAMES / RB; b++) {
		u8 m = 1 << (b % 8);
		bool fr = rb_free(b);
		if (fr && (idle[b / 8] & m) && !(told[b / 8] & m)) candidate[b / 8] |= m; else candidate[b / 8] &= ~m;
		if (fr) idle[b / 8] |= m; else idle[b / 8] &= ~m;
	}
	report_next = 0;
	irq_restore(f);
}
/* take up to max runs of candidate blocks out of the allocator (never more than a quarter of what is free) */
int pmm_report_take(u64 *addr, u32 *len, int max)
{
	u64 f = irq_save();
	int n = 0;
	u64 budget = MIN(nr_free / 4, (256UL << 20) / PAGE_SIZE);
	for (u64 b = report_next; b < MAX_FRAMES / RB && budget >= RB; b++) {
		if (!(candidate[b / 8] & (1 << (b % 8))) || !rb_free(b)) continue;
		if (n && addr[n - 1] + len[n - 1] == (b * RB) << 12 && len[n - 1] < (4u << 20)) len[n - 1] += RB << 12;
		else if (n < max) { addr[n] = (b * RB) << 12; len[n] = RB << 12; n++; }
		else break;
		candidate[b / 8] &= ~(1 << (b % 8));
		for (u64 i = 0; i < RB; i++) bm_set(b * RB + i);
		nr_free -= RB; budget -= RB;
		report_next = b + 1;
	}
	irq_restore(f);
	return n;
}
void pmm_report_return(u64 pa, u32 bytes)
{
	u64 f = irq_save();
	for (u64 fr = pa >> 12; fr < (pa + bytes) >> 12; fr++) {
		bm_clr(fr); nr_free++;
		if (fr < scan_hint) scan_hint = fr;
		told[fr / RB / 8] |= 1 << (fr / RB % 8);
	}
	irq_restore(f);
}

u64 pmm_alloc(void)
{
	if (!nr_total) panic("pmm_alloc before pmm_init");
	u64 f = irq_save();
	for (u64 pass = 0; pass < 2; pass++) {
		for (u64 w = scan_hint / 64; w < MAX_FRAMES / 64; w++) {
			if (frame_bitmap[w] == ~0UL) continue;
			u64 b = __builtin_ctzl(~frame_bitmap[w]);
			u64 fr = w * 64 + b;
			bm_set(fr); nr_free--; scan_hint = fr; rb_used(fr);
			irq_restore(f);
			return fr << 12;
		}
		scan_hint = 0;
	}
	irq_restore(f);
	panic("out of physical memory");
}
u64 pmm_alloc_zero(void) { u64 p = pmm_alloc(); memset((void *)p, 0, PAGE_SIZE); return p; }
void pmm_free(u64 pa)
{
	u64 f = irq_save();
	u64 fr = pa >> 12;
	if (!bm_test(fr)) panic("double free of frame %lx", pa);
	bm_clr(fr); nr_free++;
	if (fr < scan_hint) scan_hint = fr;
	irq_restore(f);
}
u64 pmm_alloc_contig(size_t pages)
{
	u64 f = irq_save();
	u64 run = 0, start = 0;
	for (u64 fr = kernel_end_pa >> 12; fr < MAX_FRAMES; fr++) {
		if ((fr % 64) == 0 && frame_bitmap[fr / 64] == ~0UL) { fr += 63; run = 0; continue; }
		if (bm_test(fr)) { run = 0; continue; }
		if (!run) start = fr;
		if (++run == pages) {
			for (u64 i = start; i < start + pages; i++) { bm_set(i); rb_used(i); }
			nr_free -= pages;
			irq_restore(f);
			return start << 12;
		}
	}
	irq_restore(f);
	panic("out of contiguous memory (%lu pages)", pages);
}
void pmm_free_contig(u64 pa, size_t pages) { for (size_t i = 0; i < pages; i++) pmm_free(pa + i * PAGE_SIZE); }
u64 pmm_free_pages(void) { return nr_free; }
u64 pmm_total_pages(void) { return nr_total; }

/* ---------------- kernel heap ---------------- */
struct kblk { u64 size; u64 magic; }; /* 16 byte header */
#define KMAGIC 0x6a6b6d616c6c6f63UL
static void *freelist[12]; /* 16 .. 32768 */
static int size_class(size_t n) { int c = 0; size_t s = 16; while (s < n) s <<= 1, c++; return c; }

void *kmalloc(size_t n)
{
	size_t need = n + sizeof(struct kblk);
	if (need > 2048) {
		size_t pages = ALIGN_UP(need, PAGE_SIZE) / PAGE_SIZE;
		struct kblk *b = (void *)pmm_alloc_contig(pages);
		b->size = pages * PAGE_SIZE; b->magic = KMAGIC;
		return b + 1;
	}
	int c = size_class(need);
	size_t sz = 16UL << c;
	u64 f = irq_save();
	if (!freelist[c]) {
		u8 *p = (u8 *)pmm_alloc();
		for (size_t off = 0; off + sz <= PAGE_SIZE; off += sz) {
			*(void **)(p + off) = freelist[c];
			freelist[c] = p + off;
		}
	}
	struct kblk *b = freelist[c];
	freelist[c] = *(void **)b;
	irq_restore(f);
	b->size = sz; b->magic = KMAGIC;
	return b + 1;
}
void *kzalloc(size_t n) { void *p = kmalloc(n); memset(p, 0, n); return p; }
void kfree(void *p)
{
	if (!p) return;
	struct kblk *b = (struct kblk *)p - 1;
	if (b->magic != KMAGIC) panic("kfree: bad block %p", p);
	b->magic = 0;
	if (b->size >= PAGE_SIZE) { pmm_free_contig((u64)b, b->size / PAGE_SIZE); return; }
	int c = size_class(b->size);
	u64 f = irq_save();
	*(void **)b = freelist[c];
	freelist[c] = b;
	irq_restore(f);
}

/* The low 64 KiB must fault like on Linux (mmap_min_addr): HotSpot relies on reads at
   null + small offset raising SIGSEGV (implicit null checks). The boot identity map covers
   them with a 2 MiB page, so split it and leave the first 16 pages not present. Physical
   memory below 1 MiB is never handed out by the pmm, and start_info has been consumed. */
#define NULL_GUARD_PAGES 16
void mm_guard_null(void)
{
	u64 *pml4 = (u64 *)(read_cr3() & 0x000ffffffffff000UL);
	u64 *pdpt = (u64 *)(pml4[0] & 0x000ffffffffff000UL);
	u64 *pd = (u64 *)(pdpt[0] & 0x000ffffffffff000UL);
	u64 *pt = (u64 *)pmm_alloc_zero();
	for (u64 i = NULL_GUARD_PAGES; i < 512; i++) pt[i] = (i * PAGE_SIZE) | 3; /* P | RW */
	pd[0] = (u64)pt | 3;
	tlb_shootdown();
}

/* ---------------- user address space ---------------- */

#define PROT_READ 1
#define PROT_WRITE 2
#define PROT_EXEC 4
#define MAP_SHARED 1
#define MAP_PRIVATE 2
#define MAP_FIXED 0x10
#define MAP_ANONYMOUS 0x20
#define MAP_FIXED_NOREPLACE 0x100000
#define EINVAL 22
#define ENOMEM 12
#define EEXIST 17
#define EFAULT 14

/* A file mapping holds its own reference to the open file, shared by the VMAs that map it. Pages are read on first touch (fault-around), not at mmap time. */
struct mfile { int refs; struct file *file; bool shared; };
struct vma { u64 start, end; u32 prot, flags; struct mfile *file; u64 off; struct vma *next; };
static struct vma *vmas;
static u64 resident;
static u64 brk_cur = BRK_BASE;
volatile u64 stat_file_faults, stat_file_pages;
#define FAULT_AROUND (16 * PAGE_SIZE)
static u64 file_lo = ~0UL, file_hi; /* bounding box of all file mappings ever made */

u64 vm_resident_pages(void) { return resident; }
u64 vm_vsize(void)
{
	u64 n = 0;
	for (struct vma *v = vmas; v; v = v->next) n += v->end - v->start;
	return n;
}

static void mfile_put(struct mfile *m)
{
	if (!m || --m->refs > 0) return;
	if (m->shared) fs_file_map(m->file, -1);
	fs_fput(m->file);
	kfree(m);
}
static u64 *pt_walk(u64 va, bool create)
{
	u64 *t = (u64 *)(read_cr3() & PTE_ADDR);
	for (int lvl = 3; lvl > 0; lvl--) {
		u64 idx = (va >> (12 + 9 * lvl)) & 511;
		if (!(t[idx] & PTE_P)) {
			if (!create) return NULL;
			t[idx] = pmm_alloc_zero() | PTE_P | PTE_RW;
		}
		if (t[idx] & PTE_PS) panic("pt_walk: huge page at %lx", va);
		t = (u64 *)(t[idx] & PTE_ADDR);
	}
	return &t[(va >> 12) & 511];
}

/* Device registers: physical address -> an uncached mapping above the user half (which ends at USER_END), so that they may
   sit anywhere in the physical address space (64-bit PCI BARs) and are never accessed through the cached identity map. */
#define MMIO_VBASE 0x00007f8000000000UL
static u64 map_device(u64 pa, u64 size, u64 cache)
{
	static u64 next = MMIO_VBASE;
	u64 f = irq_save();
	u64 first = ALIGN_DOWN(pa, 1UL << 21), end = ALIGN_UP(pa + size, 1UL << 21), va = next;
	next += end - first;
	for (u64 p = first, v = va; p < end; p += 1UL << 21, v += 1UL << 21) {
		u64 *t = (u64 *)(read_cr3() & PTE_ADDR);
		for (int shift = 39; shift >= 30; shift -= 9) {
			int i = (v >> shift) & 511;
			if (!(t[i] & PTE_P)) t[i] = pmm_alloc_zero() | PTE_P | PTE_RW;
			t = (u64 *)(t[i] & PTE_ADDR);
		}
		t[(v >> 21) & 511] = p | PTE_P | PTE_RW | PTE_PS | cache;
	}
	irq_restore(f);
	return va + (pa - first);
}

u64 mmio_map(u64 pa, u64 size) { return map_device(pa, size, 0x18); }      /* PCD | PWT: uncached */
u64 mmio_map_wc(u64 pa, u64 size) { return map_device(pa, size, 1UL << 12); } /* PAT entry 4: write-combining */

static u64 prot_flags(u32 prot) { return (prot & PROT_WRITE) ? (PTE_P | PTE_RW) : PTE_P; }

/* free frames and clear PTEs in [s,e) */
#define FREE_BATCH 256
static void free_batch(u64 *b, int n)
{
	tlb_shootdown(); /* other CPUs may still hold translations of these frames */
	for (int i = 0; i < n; i++) pmm_free(b[i]);
}
static void unmap_range(u64 s, u64 e)
{
	u64 *pml4 = (u64 *)(read_cr3() & PTE_ADDR);
	u64 batch[FREE_BATCH]; int nb = 0;
	u64 va = s;
	bool shared = false;
	while (va < e) {
		u64 i4 = (va >> 39) & 511, i3 = (va >> 30) & 511, i2 = (va >> 21) & 511;
		if (!(pml4[i4] & PTE_P)) { va = ALIGN_DOWN(va, 1UL << 39) + (1UL << 39); continue; }
		u64 *pdpt = (u64 *)(pml4[i4] & PTE_ADDR);
		if (!(pdpt[i3] & PTE_P)) { va = ALIGN_DOWN(va, 1UL << 30) + (1UL << 30); continue; }
		u64 *pd = (u64 *)(pdpt[i3] & PTE_ADDR);
		if (!(pd[i2] & PTE_P)) { va = ALIGN_DOWN(va, 1UL << 21) + (1UL << 21); continue; }
		u64 *pt = (u64 *)(pd[i2] & PTE_ADDR);
		u64 lim = MIN(e, ALIGN_DOWN(va, 1UL << 21) + (1UL << 21));
		for (; va < lim; va += PAGE_SIZE) {
			u64 *p = &pt[(va >> 12) & 511];
			if (*p & (PTE_P | PTE_KEPT)) {
				if (*p & PTE_SHARED) { *p = 0; shared = true; continue; }
				batch[nb++] = *p & PTE_ADDR; resident--;
				*p = 0;
				if (nb == FREE_BATCH) { free_batch(batch, nb); nb = 0; }
			}
		}
	}
	if (nb) free_batch(batch, nb);
	else if (shared) tlb_shootdown();
}

static struct vma *vma_find(u64 a)
{
	for (struct vma *v = vmas; v; v = v->next) {
		if (a < v->start) return NULL;
		if (a < v->end) return v;
	}
	return NULL;
}
static bool range_free(u64 s, u64 e)
{
	if (s < USER_BASE || e > USER_END || e <= s) return false;
	for (struct vma *v = vmas; v; v = v->next) {
		if (v->start >= e) break;
		if (v->end > s) return false;
	}
	return true;
}
static u64 find_gap(u64 len)
{
	u64 cand = USER_BASE + (1UL << 32);
	for (struct vma *v = vmas; v; v = v->next) {
		if (v->end <= cand) continue;
		if (v->start >= cand + len) break;
		cand = ALIGN_UP(v->end, PAGE_SIZE);
	}
	return cand + len <= USER_END ? cand : 0;
}
static void vma_merge(void);
static void vma_insert(u64 s, u64 e, u32 prot, u32 flags, struct mfile *file, u64 off)
{
	struct vma *n = kmalloc(sizeof *n);
	n->start = s; n->end = e; n->prot = prot; n->flags = flags; n->file = file; n->off = off;
	if (file) { file->refs++; if (s < file_lo) file_lo = s; if (e > file_hi) file_hi = e; }
	struct vma **pp = &vmas;
	while (*pp && (*pp)->start < s) pp = &(*pp)->next;
	n->next = *pp; *pp = n;
	vma_merge();
}
static void vma_merge(void)
{
	for (struct vma *v = vmas; v && v->next;) {
		struct vma *w = v->next;
		if (v->end == w->start && v->prot == w->prot && v->flags == w->flags && v->file == w->file &&
		    (!v->file || v->off + (v->end - v->start) == w->off)) {
			v->end = w->end; v->next = w->next; mfile_put(w->file); kfree(w);
		} else v = w;
	}
}
/* split so that no vma crosses a */
static void vma_split(u64 a)
{
	struct vma *v = vma_find(a);
	if (!v || v->start == a) return;
	struct vma *n = kmalloc(sizeof *n);
	*n = *v; n->start = a; v->end = a; v->next = n;
	if (n->file) { n->file->refs++; n->off = v->off + (a - v->start); }
}
static void vma_remove(u64 s, u64 e)
{
	vma_split(s); vma_split(e);
	struct vma **pp = &vmas;
	while (*pp) {
		struct vma *v = *pp;
		if (v->start >= s && v->end <= e) { *pp = v->next; mfile_put(v->file); kfree(v); }
		else pp = &v->next;
	}
	unmap_range(s, e);
}

long sys_mmap(u64 addr, u64 len, u64 prot, u64 flags, s64 fd, u64 off)
{
	if (!len || (off & (PAGE_SIZE - 1))) return -EINVAL;
	len = ALIGN_UP(len, PAGE_SIZE);
	bool anon = flags & MAP_ANONYMOUS;
	struct mfile *mf = NULL;
	if (!anon) {
		/* private (copy-on-first-touch) file mapping: keep our own descriptor, read on fault */
		struct file *nf = NULL;
		nf = fs_fget(fd);
		if (!nf) return -9;
		if ((flags & MAP_SHARED) && (prot & 2) && fs_file_no_shared_writes(nf)) { fs_fput(nf); return -19; /* ENODEV */ }
		mf = kmalloc(sizeof *mf);
		mf->file = nf; mf->refs = 1; /* this reference is dropped below */
		mf->shared = (flags & MAP_SHARED) && fs_file_shared(nf);
		if (mf->shared) fs_file_map(nf, 1);
	}
	u64 f = irq_save();
	u64 at;
	if (flags & MAP_FIXED) {
		if (addr & (PAGE_SIZE - 1)) { at = 0; goto fail; }
		if (addr < USER_BASE || addr + len > USER_END) { at = 0; goto fail; }
		vma_remove(addr, addr + len);
		at = addr;
	} else if (flags & MAP_FIXED_NOREPLACE) {
		if (!range_free(addr, addr + len)) { mfile_put(mf); irq_restore(f); return -EEXIST; }
		at = addr;
	} else if (addr && !(addr & (PAGE_SIZE - 1)) && range_free(addr, addr + len)) {
		at = addr;
	} else {
		at = find_gap(len);
		if (!at) goto fail;
	}
	vma_insert(at, at + len, prot, flags & (MAP_SHARED | MAP_PRIVATE), mf, off);
	mfile_put(mf);
	irq_restore(f);
	return at;
fail:
	mfile_put(mf);
	irq_restore(f);
	return -ENOMEM;
}

/* fill [ws, we) of a file mapping around va from the file; called with interrupts off, may sleep */
static int file_fault(struct vma *v, u64 va)
{
	u64 ws = MAX(v->start, ALIGN_DOWN(va, FAULT_AROUND)), we = MIN(v->end, ws + FAULT_AROUND);
	struct mfile *mf = v->file;
	u64 foff = v->off + (ws - v->start);
	if (mf->shared) { /* map the file's own pages: writes are the file's contents */
		for (u64 a = ws; a < we; a += PAGE_SIZE) {
			u64 *p = pt_walk(a, true);
			if (*p & (PTE_P | PTE_KEPT)) continue;
			u64 fr = fs_file_page(mf->file, (foff + (a - ws)) >> 12);
			if (!fr) return a > va ? 0 : -1;
			*p = fr | PTE_SHARED | (v->prot ? prot_flags(v->prot) : PTE_KEPT);
		}
		return 0;
	}
	mf->refs++;
	u8 *buf = kmalloc(we - ws);
	long r = fs_file_pread(mf->file, buf, we - ws, foff); /* sleeps for the disk */
	if (r < 0) r = 0;
	stat_file_faults++;
	/* the address space may have changed while we slept: map only what still maps this file */
	for (u64 a = ws; a < we; a += PAGE_SIZE) {
		struct vma *x = vma_find(a);
		if (!x || x->file != mf || x->off + (a - x->start) != foff + (a - ws)) continue;
		u64 *p = pt_walk(a, true);
		if (*p & (PTE_P | PTE_KEPT)) continue;
		u64 fr = pmm_alloc();
		long have = r - (long)(a - ws);
		if (have >= (long)PAGE_SIZE) memcpy((void *)fr, buf + (a - ws), PAGE_SIZE);
		else {
			if (have > 0) memcpy((void *)fr, buf + (a - ws), have);
			memset((void *)fr + MAX(have, 0), 0, PAGE_SIZE - MAX(have, 0));
		}
		*p = fr | (x->prot ? prot_flags(x->prot) : PTE_KEPT);
		resident++; stat_file_pages++;
	}
	kfree(buf);
	mfile_put(mf);
	return 0; /* the faulting access is retried (and faults again if the mapping went away) */
}

/* Fault in the file-mapped pages of a user buffer before the kernel copies to or from it */
void vm_prefault(u64 addr, u64 len)
{
	if (!len || addr + len <= file_lo || addr >= file_hi) return;
	/* fast path: every page already present (the common case once a program runs) */
	if (len <= 4 * PAGE_SIZE) {
		bool all = true;
		for (u64 a = ALIGN_DOWN(addr, PAGE_SIZE); a < addr + len; a += PAGE_SIZE) {
			u64 *p = pt_walk(a, false);
			if (!p || !(*p & (PTE_P | PTE_KEPT))) { all = false; break; }
		}
		if (all) return;
	}
	u64 f = irq_save();
	u64 a = ALIGN_DOWN(addr, PAGE_SIZE), e = addr + len;
	while (a < e) {
		struct vma *v = vmas;
		while (v && v->end <= a) v = v->next;
		if (!v || v->start >= e) break;
		if (a < v->start) a = v->start;
		if (!v->file) { a = v->end; continue; }
		u64 *p = pt_walk(a, false);
		if ((!p || !(*p & (PTE_P | PTE_KEPT))) && v->prot) file_fault(v, a);
		a += PAGE_SIZE;
	}
	irq_restore(f);
}

long sys_munmap(u64 addr, u64 len)
{
	if (addr & (PAGE_SIZE - 1)) return -EINVAL;
	len = ALIGN_UP(len, PAGE_SIZE);
	if (addr < USER_BASE || addr + len > USER_END) return -EINVAL;
	u64 f = irq_save();
	vma_remove(addr, addr + len);
	irq_restore(f);
	return 0;
}

long sys_mprotect(u64 addr, u64 len, u64 prot)
{
	if (addr & (PAGE_SIZE - 1)) return -EINVAL;
	len = ALIGN_UP(len, PAGE_SIZE);
	u64 e = addr + len;
	u64 f = irq_save();
	/* must be fully mapped */
	for (u64 a = addr; a < e;) {
		struct vma *v = vma_find(a);
		if (!v) { irq_restore(f); return -ENOMEM; }
		a = v->end;
	}
	vma_split(addr); vma_split(e);
	for (struct vma *v = vmas; v; v = v->next)
		if (v->start >= addr && v->end <= e) v->prot = prot;
	bool stale = false; /* a TLB holds only present entries: growing into fresh or PROT_NONE pages needs no flush */
	for (u64 a = addr; a < e; a += PAGE_SIZE) {
		u64 *p = pt_walk(a, false);
		if (!p) { a = ALIGN_DOWN(a, 1UL << 21) + (1UL << 21) - PAGE_SIZE; continue; }
		if (!(*p & (PTE_P | PTE_KEPT))) continue;
		u64 want = prot ? prot_flags(prot) : PTE_KEPT;
		if ((*p & (PTE_P | PTE_RW | PTE_KEPT)) == want) continue;
		if (*p & PTE_P) stale = true;
		*p = (*p & (PTE_ADDR | PTE_SHARED)) | want;
	}
	if (stale) tlb_shootdown();
	vma_merge();
	irq_restore(f);
	return 0;
}

long sys_madvise(u64 addr, u64 len, u64 advice)
{
	if (advice == 4 /* DONTNEED */ || advice == 8 /* FREE */) {
		len = ALIGN_UP(len, PAGE_SIZE);
		u64 f = irq_save();
		unmap_range(addr, addr + len);
		irq_restore(f);
	}
	return 0;
}

long sys_mremap(u64 old, u64 oldlen, u64 newlen, u64 flags, u64 newaddr)
{
	(void)newaddr;
	oldlen = ALIGN_UP(oldlen, PAGE_SIZE); newlen = ALIGN_UP(newlen, PAGE_SIZE);
	u64 f = irq_save();
	struct vma *v = vma_find(old);
	if (!v || old + oldlen > v->end) { irq_restore(f); return -EFAULT; }
	if (newlen <= oldlen) { vma_remove(old + newlen, old + oldlen); irq_restore(f); return old; }
	if (range_free(old + oldlen, old + newlen)) {
		vma_insert(old + oldlen, old + newlen, v->prot, v->flags, v->file, v->file ? v->off + (old + oldlen - v->start) : 0);
		irq_restore(f); return old;
	}
	if (!(flags & 1 /* MAYMOVE */)) { irq_restore(f); return -ENOMEM; }
	u64 at = find_gap(newlen);
	if (!at) { irq_restore(f); return -ENOMEM; }
	u32 prot = v->prot, vf = v->flags;
	struct mfile *mf = v->file; u64 moff = mf ? v->off + (old - v->start) : 0;
	if (mf) mf->refs++;
	vma_insert(at, at + newlen, prot, vf, mf, moff);
	for (u64 o = 0; o < oldlen; o += PAGE_SIZE) {
		u64 *p = pt_walk(old + o, false);
		if (!p || !(*p & (PTE_P | PTE_KEPT))) continue;
		u64 *q = pt_walk(at + o, true);
		*q = *p; *p = 0;
	}
	tlb_shootdown();
	vma_remove(old, old + oldlen);
	mfile_put(mf);
	irq_restore(f);
	return at;
}

long sys_brk(u64 addr)
{
	if (addr <= brk_cur || addr > BRK_MAX) {
		if (addr && addr > BRK_BASE && addr < brk_cur) {
			u64 f = irq_save();
			u64 ne = ALIGN_UP(addr, PAGE_SIZE), oe = ALIGN_UP(brk_cur, PAGE_SIZE);
			if (ne < oe) vma_remove(ne, oe);
			brk_cur = addr;
			irq_restore(f);
		}
		return brk_cur;
	}
	u64 f = irq_save();
	u64 os = ALIGN_UP(brk_cur, PAGE_SIZE), ne = ALIGN_UP(addr, PAGE_SIZE);
	if (ne > os) {
		if (!range_free(os, ne)) { irq_restore(f); return brk_cur; }
		vma_insert(os, ne, PROT_READ | PROT_WRITE, MAP_PRIVATE, NULL, 0);
	}
	brk_cur = addr;
	irq_restore(f);
	return brk_cur;
}

long sys_mincore(u64 addr, u64 len, u8 *vec)
{
	len = ALIGN_UP(len, PAGE_SIZE);
	for (u64 i = 0; i < len / PAGE_SIZE; i++) {
		u64 *p = pt_walk(addr + i * PAGE_SIZE, false);
		vec[i] = p && (*p & (PTE_P | PTE_KEPT));
	}
	return 0;
}

volatile u64 stat_pf;
#define FA_MAX 16u
int vm_fault(u64 addr, u64 err)
{
	stat_pf++;
	struct vma *v = vma_find(addr);
	if (!v || !v->prot) return -1;
	if ((err & 2) && !(v->prot & PROT_WRITE)) return -1;
	u64 va = ALIGN_DOWN(addr, PAGE_SIZE);
	u64 *p = pt_walk(va, true);
	if (*p & PTE_P) {
		/* stale flags (e.g. after mprotect) */
		*p = (*p & (PTE_ADDR | PTE_SHARED)) | prot_flags(v->prot);
		invlpg(va);
		return 0;
	}
	if (*p & PTE_KEPT) { *p = (*p & (PTE_ADDR | PTE_SHARED)) | prot_flags(v->prot); invlpg(va); return 0; }
	fs_reclaim(); /* /data pages that are on the disk make room */
	if (v->file) return file_fault(v, va);
	*p = pmm_alloc_zero() | prot_flags(v->prot);
	resident++;
	/* A thread that touches fresh pages one after the other (an allocation buffer, a new array) gets more of them with
	   each fault, 2, 4 ... FA_MAX: faults are most of the traffic on the giant lock. Any other pattern gets one. */
	struct thread *t = current;
	t->fa_win = va == t->fa_next ? MIN(MAX(t->fa_win, 1u) * 2, FA_MAX) : 1;
	u64 a = va + PAGE_SIZE, e = MIN(v->end, va + t->fa_win * PAGE_SIZE);
	if (pmm_free_pages() < pmm_total_pages() / 16) e = a; /* memory is short: only what is asked for */
	for (; a < e; a += PAGE_SIZE) {
		p = pt_walk(a, true);
		if (*p & (PTE_P | PTE_KEPT)) break;
		*p = pmm_alloc_zero() | prot_flags(v->prot);
		resident++;
	}
	t->fa_next = a;
	return 0;
}

void vm_init(void) {}

void vm_dump(void)
{
	for (struct vma *v = vmas; v; v = v->next)
		kprintf("  vma %016lx-%016lx prot %x\n", v->start, v->end, v->prot);
}
