/* Read-only ext4 over the virtio-blk driver, with a 4 KiB page cache and read-ahead.
 * Supports what mke2fs produces for a root image: extent-mapped files, directories (linear scan,
 * which also works for htree directories), fast and slow symlinks. No journal replay, no inline
 * data, block sizes up to 4 KiB. Kernel code runs under the giant lock: a pointer into a cached
 * page is valid until the next call that can sleep. */
#include "fs.h"

#define EIO 5
#define ENOENT 2
#define ENOMEM 12
#define EINVAL 22

static inline u16 le16(const u8 *p) { return p[0] | (p[1] << 8); }
static inline u32 le32(const u8 *p) { return p[0] | (p[1] << 8) | (p[2] << 16) | ((u32)p[3] << 24); }

/* ---------------- page cache ---------------- */
enum { ST_FREE = 0, ST_LOADING, ST_VALID };
#define BC_HASH 8192
#define BC_MAX 24576 /* 96 MiB */
#define RA_MAX 16
struct bpage { u64 blk; u8 *data; struct bpage *hnext; u8 state, ref; struct waitq wq; };
static struct bpage *bc_hash[BC_HASH];
static struct bpage **bc_all;
static int bc_n, bc_hand;
static u64 dev_pages;
volatile u64 bc_hits, bc_miss, bc_evict;

static void bc_unhash(struct bpage *p)
{
	for (struct bpage **pp = &bc_hash[p->blk % BC_HASH]; *pp; pp = &(*pp)->hnext)
		if (*pp == p) { *pp = p->hnext; return; }
}
static struct bpage *bc_find(u64 blk)
{
	for (struct bpage *p = bc_hash[blk % BC_HASH]; p; p = p->hnext) if (p->blk == blk) return p;
	return NULL;
}
static struct bpage *bc_alloc(void)
{
	if (bc_n < BC_MAX && pmm_free_pages() > 8192) {
		struct bpage *p = kzalloc(sizeof *p);
		p->data = (u8 *)pmm_alloc();
		bc_all[bc_n++] = p;
		return p;
	}
	for (int i = 0; i < 2 * bc_n; i++) {
		struct bpage *p = bc_all[bc_hand];
		bc_hand = (bc_hand + 1) % bc_n;
		if (p->state == ST_FREE) return p;
		if (p->state != ST_VALID) continue;
		if (p->ref) { p->ref = 0; continue; }
		bc_unhash(p); p->state = ST_FREE; bc_evict++;
		return p;
	}
	return NULL;
}

/* the cached 4 KiB page `blk` of the disk; on a miss, up to `ra` following pages are read with it */
static u8 *bc_get(u64 blk, int ra)
{
	for (;;) {
		struct bpage *p = bc_find(blk);
		if (p) {
			if (p->state == ST_LOADING) { block_on(&p->wq); continue; }
			p->ref = 1; bc_hits++;
			return p->data;
		}
		bc_miss++;
		int n = 1;
		while (n < 1 + ra && n < RA_MAX && blk + n < dev_pages && !bc_find(blk + n)) n++;
		struct bpage *ps[RA_MAX]; u64 pa[RA_MAX]; int got = 0;
		for (; got < n; got++) {
			struct bpage *q = bc_alloc();
			if (!q) break;
			ps[got] = q; q->blk = blk + got; q->state = ST_LOADING; q->ref = 0;
			q->hnext = bc_hash[q->blk % BC_HASH]; bc_hash[q->blk % BC_HASH] = q;
			pa[got] = (u64)q->data;
		}
		if (!got) { block_on_timeout(NULL, now_ns() + 1000000); continue; }
		long r = blk_read_pages(blk, pa, got); /* sleeps */
		for (int i = 0; i < got; i++) {
			struct bpage *q = ps[i];
			if (r) { bc_unhash(q); q->state = ST_FREE; } else { q->state = ST_VALID; q->ref = i == 0; }
			wake_all(&q->wq);
		}
		if (r) return NULL;
		return ps[0]->data;
	}
}

static long dev_read(u64 off, void *dst, u64 len, int ra)
{
	u8 *d = dst;
	while (len) {
		u64 po = off & 4095, c = MIN(len, 4096 - po);
		u8 *pg = bc_get(off >> 12, ra);
		if (!pg) return -EIO;
		memcpy(d, pg + po, c);
		off += c; d += c; len -= c;
		if (ra > 0) ra--;
	}
	return 0;
}

/* ---------------- superblock and inodes ---------------- */
static struct {
	bool up;
	u32 bs, ipg, bpg, groups, inodes;
	u16 isize, dsize;
	u64 gdt_off;
} e4;

#define VHASH 2048
static struct vnode *vhash[VHASH];
static struct vnode *root;
u64 e4_nvnodes;

int e4_mount(void)
{
	dev_pages = blk_sectors / 8;
	bc_all = kmalloc(sizeof(void *) * BC_MAX);
	u8 sb[1024];
	if (dev_read(1024, sb, 1024, 0)) return -EIO;
	if (le16(sb + 0x38) != 0xEF53) { kprintf("jvmos: ext4: bad magic\n"); return -EINVAL; }
	u32 log = le32(sb + 0x18);
	e4.bs = 1024u << log;
	if (e4.bs > 4096) { kprintf("jvmos: ext4: block size %u not supported\n", e4.bs); return -EINVAL; }
	u32 incompat = le32(sb + 0x60);
	if (incompat & (0x8000 /* inline_data */ | 0x10 /* meta_bg */)) { kprintf("jvmos: ext4: unsupported features %x\n", incompat); return -EINVAL; }
	e4.inodes = le32(sb + 0);
	e4.bpg = le32(sb + 0x20); e4.ipg = le32(sb + 0x28);
	e4.isize = le32(sb + 0x4c) >= 1 ? le16(sb + 0x58) : 128;
	e4.dsize = (incompat & 0x80) ? le16(sb + 0xfe) : 32;
	u64 blocks = le32(sb + 4) | ((incompat & 0x80) ? (u64)le32(sb + 0x150) << 32 : 0);
	e4.groups = (blocks - le32(sb + 0x14) + e4.bpg - 1) / e4.bpg;
	e4.gdt_off = (u64)(le32(sb + 0x14) + 1) * e4.bs;
	e4.up = true;
	root = e4_vget(2);
	if (!root) return -EIO;
	kprintf("jvmos: ext4 root: %u KiB blocks, %u inodes in %u groups\n", e4.bs / 1024, e4.inodes, e4.groups);
	return 0;
}
struct vnode *e4_root(void) { return root; }

struct vnode *e4_vget(u32 ino)
{
	for (struct vnode *v = vhash[ino % VHASH]; v; v = v->hnext) if (v->ino == ino) return v;
	if (ino == 0 || ino > e4.inodes) return NULL;
	u32 g = (ino - 1) / e4.ipg, idx = (ino - 1) % e4.ipg;
	u8 gd[64];
	if (dev_read(e4.gdt_off + (u64)g * e4.dsize, gd, MIN(e4.dsize, 64), 0)) return NULL;
	u64 itab = le32(gd + 8);
	if (e4.dsize >= 64) itab |= (u64)le32(gd + 0x28) << 32;
	u8 in[256];
	memset(in, 0, sizeof in);
	if (dev_read(itab * e4.bs + (u64)idx * e4.isize, in, MIN(e4.isize, 256), 0)) return NULL;
	/* another thread may have read the same inode while we slept */
	for (struct vnode *v = vhash[ino % VHASH]; v; v = v->hnext) if (v->ino == ino) return v;
	struct vnode *v = kzalloc(sizeof *v);
	v->fs = FS_E4; v->ino = ino;
	v->mode = le16(in + 0);
	v->uid = le16(in + 2) | ((u32)le16(in + 0x78) << 16);
	v->gid = le16(in + 0x18) | ((u32)le16(in + 0x7a) << 16);
	v->size = le32(in + 4) | ((u64)le32(in + 0x6c) << 32);
	v->atime = le32(in + 8); v->ctime = le32(in + 0xc); v->mtime = le32(in + 0x10);
	v->nlink = le16(in + 0x1a);
	v->nblocks = le32(in + 0x1c);
	v->flags = le32(in + 0x20);
	memcpy(v->ib, in + 0x28, 60);
	if (S_IFMT & v->mode) { u32 t = v->mode & S_IFMT; if (t == S_IFCHR || t == 0060000) v->rdev = le32(in + 0x28 + 4); }
	v->hnext = vhash[ino % VHASH]; vhash[ino % VHASH] = v;
	e4_nvnodes++;
	return v;
}

/* ---------------- block mapping ---------------- */
/* 1: data at *pblk for *run contiguous blocks; 0: a hole of *run blocks; <0: error */
static long e4_bmap(struct vnode *v, u64 lblk, u64 *pblk, u64 *run)
{
	if (!(v->flags & 0x80000)) return -EIO; /* only extent-mapped files */
	const u8 *n = v->ib;
	for (;;) {
		if (le16(n) != 0xF30A) return -EIO;
		int entries = le16(n + 2), depth = le16(n + 6);
		if (depth == 0) {
			for (int i = 0; i < entries; i++) {
				const u8 *e = n + 12 + 12 * i;
				u64 blk = le32(e); u32 len = le16(e + 4); bool uninit = false;
				if (len > 32768) { len -= 32768; uninit = true; }
				if (lblk >= blk && lblk < blk + len) {
					*run = blk + len - lblk;
					if (uninit) return 0;
					*pblk = (((u64)le16(e + 6) << 32) | le32(e + 8)) + (lblk - blk);
					return 1;
				}
				if (blk > lblk) { *run = blk - lblk; return 0; }
			}
			*run = 1UL << 30;
			return 0;
		}
		u64 leaf = 0; bool found = false;
		for (int i = 0; i < entries; i++) {
			const u8 *e = n + 12 + 12 * i;
			if (le32(e) > lblk) break;
			leaf = le32(e + 4) | ((u64)le16(e + 8) << 32); found = true;
		}
		if (!found) { *run = 1UL << 30; return 0; }
		u64 off = leaf * e4.bs;
		u8 *pg = bc_get(off >> 12, 0); /* may sleep: the old node pointer is dead after this */
		if (!pg) return -EIO;
		n = pg + (off & 4095);
	}
}

long e4_read(struct vnode *v, void *dst, u64 off, u64 len)
{
	if (off >= v->size) return 0;
	if (len > v->size - off) len = v->size - off;
	u8 *d = dst;
	u64 done = 0;
	while (done < len) {
		u64 pos = off + done, lblk = pos / e4.bs, bo = pos % e4.bs, pblk = 0, run = 0;
		long m = e4_bmap(v, lblk, &pblk, &run);
		if (m < 0) return m;
		u64 c = MIN(len - done, run * e4.bs - bo);
		if (m == 0) memset(d + done, 0, c);
		else {
			long r = dev_read(pblk * e4.bs + bo, d + done, c, (int)MIN(RA_MAX - 1, (c + 4095) / 4096));
			if (r < 0) return r;
		}
		done += c;
	}
	return done;
}

long e4_readlink(struct vnode *v, char *buf, int max)
{
	if (!S_ISLNK(v->mode)) return -EINVAL;
	long n = MIN((u64)max, v->size);
	if (v->nblocks == 0 && v->size < 60) { memcpy(buf, v->ib, n); return n; }
	return e4_read(v, buf, 0, n) < 0 ? -EIO : n;
}

/* ---------------- directories ---------------- */
long e4_lookup(struct vnode *dir, const char *name, int len, struct vnode **out)
{
	for (u64 pos = 0; pos < dir->size; pos += e4.bs) {
		u64 pblk = 0, run = 0;
		long m = e4_bmap(dir, pos / e4.bs, &pblk, &run);
		if (m < 0) return m;
		if (m == 0) continue;
		u64 off = pblk * e4.bs;
		u8 *pg = bc_get(off >> 12, 3);
		if (!pg) return -EIO;
		const u8 *b = pg + (off & 4095);
		u32 ino = 0;
		for (u32 p = 0; p + 8 <= e4.bs;) {
			u32 rl = le16(b + p + 4);
			if (rl < 8 || p + rl > e4.bs) break;
			if (le32(b + p) && b[p + 6] == len && !memcmp(b + p + 8, name, len)) { ino = le32(b + p); break; }
			p += rl;
		}
		if (ino) {
			struct vnode *v = e4_vget(ino);
			if (!v) return -EIO;
			*out = v;
			return 0;
		}
	}
	return -ENOENT;
}

static const u8 ft2dt[8] = { 0, 8, 4, 2, 6, 1, 12, 10 };
long e4_readdir(struct vnode *dir, u64 *cookie, int (*emit)(void *, u64, int, const char *, int), void *ctx)
{
	u64 p = *cookie;
	while (p < dir->size) {
		u64 pblk = 0, run = 0;
		long m = e4_bmap(dir, p / e4.bs, &pblk, &run);
		if (m < 0) return m;
		if (m == 0) { p = (p / e4.bs + 1) * e4.bs; continue; }
		u64 off = pblk * e4.bs;
		u8 *pg = bc_get(off >> 12, 3);
		if (!pg) return -EIO;
		const u8 *b = pg + (off & 4095);
		u32 bo = p % e4.bs;
		if (bo + 8 > e4.bs) { p = (p / e4.bs + 1) * e4.bs; continue; }
		u32 rl = le16(b + bo + 4);
		if (rl < 8 || bo + rl > e4.bs) { p = (p / e4.bs + 1) * e4.bs; continue; }
		if (le32(b + bo)) {
			int ft = b[bo + 7];
			if (emit(ctx, le32(b + bo), ft < 8 ? ft2dt[ft] : 0, (const char *)b + bo + 8, b[bo + 6])) { *cookie = p; return 0; }
		}
		p += rl;
	}
	*cookie = p;
	return 0;
}

void e4_stats(void)
{
	kprintf("jvmos: ext4: %lu disk requests (%lu pages), cache %lu hits %lu misses %lu evictions, %d pages, %lu vnodes\n",
		blk_reads, blk_pages, bc_hits, bc_miss, bc_evict, bc_n, e4_nvnodes);
}
