/* The file system of the container around the virtual machine: a 9P2000.L client over virtio (virtio-mmio, legacy interface;
 * QEMU's virtio-9p-device). With it the application finds its files, configuration and volumes under the paths they have in
 * the container; what it writes there is written by the host.
 *
 * Names: a file is looked at again each time it is opened or asked about, a directory on the way to it after a second, so
 * changes made outside (a new ConfigMap, another container of the pod) are seen. Data: pages that were read stay in memory
 * until memory is needed or the file's size or time of change is a new one at an open. Writes go to the host at once.
 * Not there: writable shared mappings, and notice of changes made outside (inotify).
 *
 * Everything runs under the giant lock, which a request gives up while it waits. A vnode that lost its name is therefore
 * freed only some time later: another thread may be on its way through it. */
#include "fs.h"

#define ENOENT 2
#define EIO 5
#define EINVAL 22
#define ENAMETOOLONG 36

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

#define QN 128           /* what QEMU's device has */
#define MAXSEG 16        /* data pages per request */
#define DPS (MAXSEG + 2) /* descriptors per request: message, reply, data */
#define NSLOT (QN / DPS)
#define F_NEXT 1
#define F_WRITE 2
#define MSIZE (MAXSEG * 4096 + 4096)

enum { T_STATFS = 8, T_LOPEN = 12, T_LCREATE = 14, T_SYMLINK = 16, T_READLINK = 22, T_GETATTR = 24, T_SETATTR = 26, T_READDIR = 40,
       T_FSYNC = 50, T_MKDIR = 72, T_RENAMEAT = 74, T_UNLINKAT = 76, T_VERSION = 100, T_ATTACH = 104, T_WALK = 110, T_READ = 116,
       T_WRITE = 118, T_CLUNK = 120, R_LERROR = 7 };

struct vdesc { u64 addr; u32 len; u16 flags, next; };
struct req {
	volatile int busy, done;
	bool forget; /* nobody waits for the reply */
	struct waitq wq;
	u8 *t, *r;   /* the message and the reply, a page each */
	u32 tn, rn;  /* bytes put into the message, bytes taken out of the reply */
};
static volatile u8 *regs;
static struct vdesc *desc;
static volatile u16 *avail, *used;
static u16 avail_idx, last_used;
static struct req reqs[NSLOT];
static struct waitq slot_wq;
static u32 next_fid = 1;
int proc_uid, proc_gid; /* jv.uid=, jv.gid=: who the container runs as */

/* what the client knows about a vnode */
struct p9node {
	struct vnode v; /* first: a vnode of this file system is one of these */
	u32 fid, rfid, wfid; /* by name; open for reading, for writing (0: not open) */
	u32 qver; u64 qpath;
	u64 checked;         /* when the attributes were last read */
	struct p9node *parent, *child, *sib_next, *sib_prev, *hnext;
	char *name;
	u64 next_page;       /* where a sequential reader goes on */
	int io;              /* transfers under way: the pages stay */
	bool stale;          /* ... and are to be dropped after that */
	struct p9node *cnext, *cprev; bool cached; /* the vnodes that have pages */
	struct p9node *dnext; u64 dead_at;
};
#define N(vn) ((struct p9node *)(vn))
#define HASH 4096
static struct p9node *hash[HASH], *root, *cached, *dead;
static u64 npages, page_max;
static int nnodes;
volatile u64 p9_requests, p9_read_bytes;

static inline u32 rd(int off) { return *(volatile u32 *)(regs + off); }
static inline void wr(int off, u32 v) { *(volatile u32 *)(regs + off) = v; }

/* ---------------- requests ---------------- */
static void reap(void)
{
	__asm__ volatile("" ::: "memory");
	while (last_used != used[1]) {
		u32 slot = *(volatile u32 *)&used[2 + 4 * (last_used & (QN - 1))] / DPS;
		last_used++;
		__atomic_thread_fence(__ATOMIC_ACQUIRE);
		if (slot >= NSLOT) continue;
		struct req *q = &reqs[slot];
		if (q->forget) { q->forget = false; q->busy = 0; wake_one(&slot_wq); }
		else { q->done = 1; wake_all(&q->wq); }
	}
}
static void p9_irq(int vec) { wr(R_INT_ACK, rd(R_INT_STATUS)); reap(); }

static void p8(struct req *q, u8 v) { q->t[q->tn++] = v; }
static void p16(struct req *q, u16 v) { memcpy(q->t + q->tn, &v, 2); q->tn += 2; }
static void p32(struct req *q, u32 v) { memcpy(q->t + q->tn, &v, 4); q->tn += 4; }
static void p64(struct req *q, u64 v) { memcpy(q->t + q->tn, &v, 8); q->tn += 8; }
static void pstr(struct req *q, const char *s, int n) { p16(q, n); memcpy(q->t + q->tn, s, n); q->tn += n; }
static u8 g8(struct req *q) { return q->r[q->rn++]; }
static u16 g16(struct req *q) { u16 v; memcpy(&v, q->r + q->rn, 2); q->rn += 2; return v; }
static u32 g32(struct req *q) { u32 v; memcpy(&v, q->r + q->rn, 4); q->rn += 4; return v; }
static u64 g64(struct req *q) { u64 v; memcpy(&v, q->r + q->rn, 8); q->rn += 8; return v; }

/* a free slot, with the head of a message of this type in it; may sleep */
static struct req *begin(int type)
{
	for (;;) {
		reap();
		for (int i = 0; i < NSLOT; i++) {
			struct req *q = &reqs[i];
			if (q->busy) continue;
			q->busy = 1; q->done = 0; q->forget = false; q->tn = 0;
			p32(q, 0); p8(q, type); p16(q, type == T_VERSION ? 0xffff : i);
			return q;
		}
		block_on_timeout(&slot_wq, now_ns() + 2000000);
	}
}
static void end(struct req *q) { q->busy = 0; wake_one(&slot_wq); }

/* Send. data: n pages that follow the message (out) or receive what follows the first rlen bytes of the reply. */
static void submit(struct req *q, u32 rlen, const u64 *data, int n, u32 bytes, bool out)
{
	int h = (q - reqs) * DPS, d = h;
	u32 size = q->tn + (out ? bytes : 0);
	memcpy(q->t, &size, 4);
	desc[d] = (struct vdesc){ (u64)q->t, q->tn, F_NEXT, d + 1 }; d++;
	for (int i = 0; i < n && out; i++, d++) desc[d] = (struct vdesc){ data[i], MIN(bytes - i * 4096U, 4096U), F_NEXT, d + 1 };
	desc[d] = (struct vdesc){ (u64)q->r, rlen, F_WRITE, 0 };
	for (int i = 0; i < n && !out; i++) {
		desc[d].flags |= F_NEXT; desc[d].next = d + 1; d++;
		desc[d] = (struct vdesc){ data[i], MIN(bytes - i * 4096U, 4096U), F_WRITE, 0 };
	}
	avail[2 + (avail_idx & (QN - 1))] = h;
	__atomic_thread_fence(__ATOMIC_RELEASE);
	avail[1] = ++avail_idx;
	__atomic_thread_fence(__ATOMIC_SEQ_CST);
	wr(R_QUEUE_NOTIFY, 0);
	p9_requests++;
}
/* ... and wait for the reply: 0, or a negative error (the request is then over) */
static long call_data(struct req *q, u32 rlen, const u64 *data, int n, u32 bytes, bool out)
{
	submit(q, rlen, data, n, bytes, out);
	while (!q->done) {
		block_on_timeout(&q->wq, now_ns() + 2000000); /* the timeout covers a missed edge interrupt */
		reap();
	}
	q->rn = 7;
	if (q->r[4] != R_LERROR) return 0;
	u32 e = g32(q);
	end(q);
	return e && e < 4096 ? -(long)e : -EIO;
}
static long call(struct req *q) { return call_data(q, 4096, NULL, 0, 0, false); }

static void clunk(u32 fid)
{
	if (!fid) return;
	struct req *q = begin(T_CLUNK);
	p32(q, fid);
	q->forget = true;
	submit(q, 4096, NULL, 0, 0, false);
}
static long walk(u32 fid, u32 nfid, const char *name, int len)
{
	struct req *q = begin(T_WALK);
	p32(q, fid); p32(q, nfid); p16(q, name ? 1 : 0);
	if (name) pstr(q, name, len);
	long r = call(q);
	if (!r) end(q);
	return r;
}

/* ---------------- vnodes ---------------- */
struct attr { u32 qver, mode, uid, gid; u64 qpath, nlink, rdev, size, blocks, atime, mtime, mtime_ns, ctime; };
static long getattr(u32 fid, struct attr *a)
{
	struct req *q = begin(T_GETATTR);
	p32(q, fid); p64(q, 0x7ff);
	long r = call(q);
	if (r) return r;
	g64(q); g8(q); a->qver = g32(q); a->qpath = g64(q);
	a->mode = g32(q); a->uid = g32(q); a->gid = g32(q); a->nlink = g64(q); a->rdev = g64(q); a->size = g64(q);
	g64(q); a->blocks = g64(q);
	a->atime = g64(q); g64(q); a->mtime = g64(q); a->mtime_ns = g64(q); a->ctime = g64(q);
	end(q);
	return 0;
}

static void drop_pages(struct p9node *n)
{
	struct vnode *v = &n->v;
	for (u64 i = 0; i < v->ncap; i++) if (v->pages[i]) { pmm_free((u64)v->pages[i]); v->pages[i] = NULL; npages--; }
}
static void apply(struct p9node *n, const struct attr *a)
{
	struct vnode *v = &n->v;
	if (a->qver != n->qver || a->size != v->size || (s64)a->mtime != v->mtime || a->mtime_ns != v->mtime_ns) n->stale = true;
	if (n->stale && !n->io) { drop_pages(n); n->stale = false; }
	n->qver = a->qver; n->qpath = a->qpath; n->checked = now_ns();
	v->mode = a->mode; v->uid = a->uid; v->gid = a->gid; v->nlink = a->nlink; v->rdev = a->rdev; v->ino = a->qpath;
	v->size = a->size; v->nblocks = a->blocks; v->atime = a->atime; v->mtime = a->mtime; v->mtime_ns = a->mtime_ns; v->ctime = a->ctime;
}

static u32 name_hash(struct p9node *dir, const char *s, int n)
{
	u64 h = (u64)dir * 0x9e3779b97f4a7c15UL;
	for (int i = 0; i < n; i++) h = (h ^ (u8)s[i]) * 0x100000001b3UL;
	return (h ^ h >> 32) % HASH;
}
static struct p9node *find(struct p9node *dir, const char *s, int n)
{
	for (struct p9node *c = hash[name_hash(dir, s, n)]; c; c = c->hnext)
		if (c->parent == dir && (int)strlen(c->name) == n && !memcmp(c->name, s, n)) return c;
	return NULL;
}
static void attach(struct p9node *dir, struct p9node *n, const char *s, int len)
{
	n->name = kmalloc(len + 1); memcpy(n->name, s, len); n->name[len] = 0;
	n->parent = dir;
	n->sib_prev = NULL; n->sib_next = dir->child;
	if (dir->child) dir->child->sib_prev = n;
	dir->child = n;
	u32 h = name_hash(dir, s, len);
	n->hnext = hash[h]; hash[h] = n;
}
static void detach(struct p9node *n)
{
	if (!n->parent) return;
	struct p9node **pp = &hash[name_hash(n->parent, n->name, strlen(n->name))];
	while (*pp != n) pp = &(*pp)->hnext;
	*pp = n->hnext;
	if (n->sib_prev) n->sib_prev->sib_next = n->sib_next; else n->parent->child = n->sib_next;
	if (n->sib_next) n->sib_next->sib_prev = n->sib_prev;
	kfree(n->name);
	n->name = NULL; n->parent = NULL;
}
static void bury(struct p9node *n)
{
	n->dead_at = now_ns(); n->dnext = dead; dead = n;
	n->v.unlinked = true;
}
/* the name is gone (or means something else now), and with it all below */
static void forget(struct p9node *n)
{
	while (n->child) forget(n->child);
	detach(n);
	bury(n);
}
static void collect(void) /* free what lost its name long enough ago and is not open */
{
	u64 now = now_ns();
	for (struct p9node **pp = &dead; *pp;) {
		struct p9node *n = *pp;
		if (n->v.refs > 0 || n->io || n->child || now - n->dead_at < 30000000000UL) { pp = &n->dnext; continue; }
		*pp = n->dnext;
		u32 fids[3] = { n->fid, n->rfid, n->wfid };
		drop_pages(n);
		if (n->cached) { if (n->cprev) n->cprev->cnext = n->cnext; else cached = n->cnext; if (n->cnext) n->cnext->cprev = n->cprev; }
		if (n->v.pages) kfree(n->v.pages);
		kfree(n);
		nnodes--;
		for (int i = 0; i < 3; i++) clunk(fids[i]); /* may sleep */
		return; /* the list may have changed; the rest next time */
	}
}
#define MAXNODES 16384
static void trim(void) /* so many names were looked up that some have to be forgotten */
{
	static int hand;
	u64 now = now_ns();
	for (int seen = 0, gone = 0; seen < HASH && gone < 256; seen++, hand = (hand + 1) % HASH)
		for (struct p9node *c = hash[hand], *nx; c; c = nx) {
			nx = c->hnext;
			if (c->child || c->v.refs > 0 || c->io || now - c->checked < 10000000000UL) continue;
			forget(c); gone++;
		}
}

/* fid stands for name in dir: its vnode, a new one or the one another thread made meanwhile (fid is then given back) */
static struct p9node *enter(struct p9node *dir, const char *name, int len, u32 fid, const struct attr *a)
{
	struct p9node *n = find(dir, name, len);
	if (n && (n->qpath != a->qpath || (n->v.mode & S_IFMT) != (a->mode & S_IFMT))) { forget(n); n = NULL; }
	if (n) { apply(n, a); clunk(fid); return n; }
	n = kzalloc(sizeof *n);
	n->v.fs = FS_9P; n->fid = fid;
	apply(n, a);
	attach(dir, n, name, len);
	nnodes++;
	return n;
}

long p9_refresh(struct vnode *v, u64 max_age)
{
	struct p9node *n = N(v);
	if (now_ns() - n->checked < max_age) return 0;
	struct attr a;
	long r = getattr(n->rfid ? n->rfid : n->wfid ? n->wfid : n->fid, &a);
	if (!r) apply(n, &a);
	return r;
}

long p9_lookup(struct vnode *dir, const char *name, int len, bool last, struct vnode **out)
{
	struct p9node *d = N(dir), *n = find(d, name, len);
	struct attr a;
	long r;
	if (n && now_ns() - n->checked < (last ? 1000000UL : 1000000000UL)) { *out = &n->v; return 0; }
	if (dead) collect();
	if (n) { /* the name, not the open file: does it still stand for the same thing? */
		n->io++;
		r = getattr(n->fid, &a);
		n->io--;
		if (!r && a.qpath == n->qpath && (a.mode & S_IFMT) == (n->v.mode & S_IFMT)) { if (n->parent) { apply(n, &a); *out = &n->v; return 0; } }
		if (n->parent) forget(n);
	}
	if (nnodes > MAXNODES) trim();
	u32 fid = next_fid++;
	r = walk(d->fid, fid, name, len);
	if (r) return r;
	r = getattr(fid, &a);
	if (r) { clunk(fid); return r; }
	*out = &enter(d, name, len, fid, &a)->v;
	return 0;
}

/* ---------------- open files ---------------- */
static long lopen(struct p9node *n, u32 flags, u32 *slot)
{
	u32 fid = next_fid++;
	long r = walk(n->fid, fid, NULL, 0);
	if (r) return r;
	struct req *q = begin(T_LOPEN);
	p32(q, fid); p32(q, flags);
	r = call(q);
	if (r) { clunk(fid); return r; }
	end(q);
	if (*slot) clunk(fid); /* another thread was faster */
	else *slot = fid;
	return 0;
}
#define O_RDWR 2
#define O_DIRECTORY 0x10000
#define O_NONBLOCK 0x800
/* open for what acc (O_RDONLY, O_WRONLY, O_RDWR) says; closed again when the last user is gone */
long p9_open(struct vnode *v, int acc)
{
	struct p9node *n = N(v);
	long r = 0;
	n->io++;
	if (acc != 1 && !n->rfid) r = lopen(n, S_ISDIR(v->mode) ? O_DIRECTORY : O_NONBLOCK, &n->rfid);
	if (!r && acc != 0 && !n->wfid) r = lopen(n, 1 | O_NONBLOCK, &n->wfid);
	n->io--;
	return r;
}
void p9_close(struct vnode *v) /* v->refs has reached 0 */
{
	u32 a = N(v)->rfid, b = N(v)->wfid;
	N(v)->rfid = N(v)->wfid = 0;
	clunk(a); clunk(b);
}

static void grow(struct p9node *n, u64 want)
{
	struct vnode *v = &n->v;
	if (want > v->ncap) {
		u64 nc = MAX(want, v->ncap + v->ncap / 2 + 4);
		u8 **np = kzalloc(nc * sizeof(u8 *));
		if (v->pages) { memcpy(np, v->pages, v->ncap * sizeof(u8 *)); kfree(v->pages); }
		v->pages = np; v->ncap = nc;
	}
	if (!n->cached) {
		n->cached = true; n->cprev = NULL; n->cnext = cached;
		if (cached) cached->cprev = n;
		cached = n;
	}
}
/* Give back pages: down to the limit, or `need` more than that. Files without transfers under way, the least recently looked at last. */
void p9_reclaim(u64 need)
{
	u64 goal = npages > page_max ? page_max - page_max / 8 : npages;
	goal = goal > need ? goal - need : 0;
	while (npages > goal) {
		struct p9node *old = NULL;
		for (struct p9node *n = cached; n; n = n->cnext) if (!n->io && n->v.pages && (!old || n->checked < old->checked)) old = n;
		if (!old) return;
		static u64 hand;
		u64 had = npages;
		struct vnode *v = &old->v;
		for (u64 i = 0; i < v->ncap && npages > goal; i++, hand++) {
			u64 k = hand % v->ncap;
			if (v->pages[k]) { pmm_free((u64)v->pages[k]); v->pages[k] = NULL; npages--; }
		}
		if (npages == had) { /* it has none: off the list */
			if (old->cprev) old->cprev->cnext = old->cnext; else cached = old->cnext;
			if (old->cnext) old->cnext->cprev = old->cprev;
			old->cached = false;
		}
	}
}

/* up to n pages of data at off, straight from the host; returns the bytes read */
static long read_pages(u32 fid, u64 off, const u64 *pg, int n)
{
	struct req *q = begin(T_READ);
	p32(q, fid); p64(q, off); p32(q, n * 4096);
	long r = call_data(q, 11, pg, n, n * 4096, false);
	if (r) return r;
	r = g32(q);
	end(q);
	p9_read_bytes += r;
	return r;
}
/* bring page pg of the file into memory, with some that follow */
static long fill(struct p9node *n, u64 pg)
{
	struct vnode *v = &n->v;
	u64 pa[MAXSEG], last = (v->size + 4095) >> 12;
	int max = pg == n->next_page ? MAXSEG : 8, c = 0;
	grow(n, last);
	while (c < max && pg + c < last && !v->pages[pg + c] && (!c || pmm_free_pages() > 8192)) pa[c++] = pmm_alloc();
	long r = read_pages(n->rfid, pg << 12, pa, c);
	for (int i = 0; i < c; i++) {
		long have = r - i * 4096L;
		if (r < 0 || pg + i >= v->ncap || v->pages[pg + i]) { pmm_free(pa[i]); continue; }
		if (have < 4096) memset((u8 *)pa[i] + MAX(have, 0), 0, 4096 - MAX(have, 0));
		v->pages[pg + i] = (u8 *)pa[i]; npages++;
	}
	n->next_page = pg + c;
	return r < 0 ? r : 0;
}

long p9_read(struct vnode *v, u8 *dst, u64 off, u64 len)
{
	struct p9node *n = N(v);
	long r = 0;
	u64 done = 0;
	n->io++;
	if (!n->rfid && (r = p9_open(v, 0)) < 0) goto out; /* a mapping of a file that was opened for writing */
	if (!S_ISREG(v->mode) || !v->size) { /* what has no size (a file the host makes up when it is read) is not kept */
		u64 pg = pmm_alloc();
		r = read_pages(n->rfid, off, &pg, 1);
		if (r > 0) { r = MIN((u64)r, len); memcpy(dst, (void *)pg, r); }
		pmm_free(pg);
		goto out;
	}
	if (npages > page_max) p9_reclaim(0);
	if (off >= v->size) goto out;
	if (len > v->size - off) len = v->size - off;
	while (done < len) {
		u64 pos = off + done, pg = pos >> 12, po = pos & 4095, c = MIN(len - done, 4096 - po);
		if (pg >= v->ncap || !v->pages[pg]) {
			if (pos >= v->size) break; /* it became shorter while we slept */
			if ((r = fill(n, pg)) < 0) break;
			continue;
		}
		memcpy(dst + done, v->pages[pg] + po, c); /* may fault, and sleep: n->io keeps the page */
		done += c;
	}
out:
	n->io--;
	return done ? (long)done : r;
}

long p9_write(struct vnode *v, const u8 *src, u64 off, u64 len)
{
	struct p9node *n = N(v);
	u64 pa[MAXSEG], done = 0;
	long r = 0;
	int np = MIN((len + 4095) / 4096, (u64)MAXSEG);
	n->io++;
	for (int i = 0; i < np; i++) pa[i] = pmm_alloc();
	while (done < len) {
		u32 c = MIN(len - done, np * 4096UL);
		for (u32 i = 0; i < c; i += 4096) memcpy((void *)pa[i / 4096], src + done + i, MIN(4096U, c - i));
		struct req *q = begin(T_WRITE);
		p32(q, n->wfid); p64(q, off + done); p32(q, c);
		r = call_data(q, 11, pa, (c + 4095) / 4096, c, true);
		if (r) break;
		u32 w = g32(q);
		end(q);
		for (u32 i = 0; i < w;) { /* the copy in memory, where there is one */
			u64 pos = off + done + i, pg = pos >> 12;
			u32 po = pos & 4095, k = MIN(MIN(w - i, 4096 - po), 4096 - i % 4096);
			if (pg < v->ncap && v->pages[pg]) memcpy(v->pages[pg] + po, (u8 *)pa[i / 4096] + i % 4096, k);
			i += k;
		}
		done += w;
		if (off + done > v->size) v->size = off + done;
		if (w < c) break;
	}
	for (int i = 0; i < np; i++) pmm_free(pa[i]);
	n->checked = 0;
	n->io--;
	return done ? (long)done : r;
}

/* mask: what to set (1 mode, 8 size, 16 and 32 times, with 128 and 256 to the given values) */
long p9_setattr(struct vnode *v, u32 mask, u32 mode, u64 size, const s64 *times)
{
	struct p9node *n = N(v);
	struct req *q = begin(T_SETATTR);
	p32(q, n->wfid && (mask & 8) ? n->wfid : n->fid); p32(q, mask); p32(q, mode); p32(q, 0); p32(q, 0); p64(q, size);
	for (int i = 0; i < 4; i++) p64(q, times ? times[i] : 0);
	long r = call(q);
	if (r) return r;
	end(q);
	if (mask & 8) {
		for (u64 i = size >> 12; i < v->ncap && !n->io; i++) if (v->pages[i]) { pmm_free((u64)v->pages[i]); v->pages[i] = NULL; npages--; }
		v->size = size;
	}
	n->checked = 0;
	return 0;
}
long p9_fsync(struct vnode *v)
{
	struct p9node *n = N(v);
	if (!n->wfid && !n->rfid) return 0;
	struct req *q = begin(T_FSYNC);
	p32(q, n->wfid ? n->wfid : n->rfid); p32(q, 0);
	long r = call(q);
	if (!r) end(q);
	return r;
}
long p9_statfs(struct vnode *v, u64 *bsize, u64 *blocks, u64 *bfree, u64 *bavail)
{
	struct req *q = begin(T_STATFS);
	p32(q, N(v)->fid);
	long r = call(q);
	if (r) return r;
	g32(q); *bsize = g32(q); *blocks = g64(q); *bfree = g64(q); *bavail = g64(q);
	end(q);
	return 0;
}
long p9_readlink(struct vnode *v, char *buf, int max)
{
	struct req *q = begin(T_READLINK);
	p32(q, N(v)->fid);
	long r = call(q);
	if (r) return r;
	int l = g16(q);
	l = MIN(l, max);
	memcpy(buf, q->r + q->rn, l);
	end(q);
	return l;
}
long p9_readdir(struct vnode *v, u64 *cookie, int (*emit)(void *ctx, u64 ino, int dtype, const char *name, int len), void *ctx)
{
	struct p9node *n = N(v);
	long r = 0;
	u8 *b = (u8 *)pmm_alloc();
	n->io++;
	for (bool full = false; !full;) {
		struct req *q = begin(T_READDIR);
		p32(q, n->rfid); p64(q, *cookie); p32(q, 4096 - 11);
		if ((r = call(q))) break;
		u32 len = g32(q);
		len = MIN(len, 4096U - 11);
		memcpy(b, q->r + 11, len);
		end(q);
		if (!len) break;
		for (u32 at = 0; at + 24 <= len;) { /* qid (type, version, path), offset of the next entry, type, name */
			u64 ino, next; u16 l;
			memcpy(&ino, b + at + 5, 8); memcpy(&next, b + at + 13, 8); memcpy(&l, b + at + 22, 2);
			if (at + 24 + l > len) break;
			if (emit(ctx, ino, b[at + 21], (char *)b + at + 24, l)) { full = true; break; }
			*cookie = next;
			at += 24 + l;
		}
	}
	n->io--;
	pmm_free((u64)b);
	return r;
}

/* ---------------- names ---------------- */
/* a new file, open for writing (and reading if rdwr) */
long p9_create(struct vnode *dir, const char *name, u32 flags, u32 mode, struct vnode **out)
{
	struct p9node *d = N(dir);
	int len = strlen(name);
	u32 fid = next_fid++;
	long r = walk(d->fid, fid, NULL, 0);
	if (r) return r;
	struct req *q = begin(T_LCREATE);
	p32(q, fid); pstr(q, name, len); p32(q, flags | O_RDWR | 0x40); p32(q, mode); p32(q, proc_gid);
	r = call(q);
	if (r) { clunk(fid); return r; }
	end(q);
	r = p9_lookup(dir, name, len, true, out);
	if (r) { clunk(fid); return r; }
	struct p9node *n = N(*out);
	if (!n->wfid) n->wfid = fid; else clunk(fid);
	d->checked = 0;
	return 0;
}
long p9_mkdir(struct vnode *dir, const char *name, u32 mode)
{
	struct req *q = begin(T_MKDIR);
	p32(q, N(dir)->fid); pstr(q, name, strlen(name)); p32(q, mode); p32(q, proc_gid);
	long r = call(q);
	if (!r) end(q);
	N(dir)->checked = 0;
	return r;
}
long p9_symlink(struct vnode *dir, const char *name, const char *target)
{
	int tl = strlen(target);
	if (tl > 3000) return -ENAMETOOLONG;
	struct req *q = begin(T_SYMLINK);
	p32(q, N(dir)->fid); pstr(q, name, strlen(name)); pstr(q, target, tl); p32(q, proc_gid);
	long r = call(q);
	if (!r) end(q);
	N(dir)->checked = 0;
	return r;
}
long p9_unlink(struct vnode *dir, const char *name, bool isdir)
{
	struct req *q = begin(T_UNLINKAT);
	p32(q, N(dir)->fid); pstr(q, name, strlen(name)); p32(q, isdir ? 0x200 : 0);
	long r = call(q);
	if (r) return r;
	end(q);
	struct p9node *n = find(N(dir), name, strlen(name));
	if (n) forget(n);
	N(dir)->checked = 0;
	return 0;
}
long p9_rename(struct vnode *od, const char *on, struct vnode *nd, const char *nn)
{
	struct req *q = begin(T_RENAMEAT);
	p32(q, N(od)->fid); pstr(q, on, strlen(on)); p32(q, N(nd)->fid); pstr(q, nn, strlen(nn));
	long r = call(q);
	if (r) return r;
	end(q);
	struct p9node *t = find(N(nd), nn, strlen(nn)), *n = find(N(od), on, strlen(on));
	if (t && t != n) forget(t);
	if (n && t != n) { detach(n); attach(N(nd), n, nn, strlen(nn)); n->checked = 0; } /* QEMU has moved the fids along */
	N(od)->checked = N(nd)->checked = 0;
	return 0;
}

/* ---------------- boot ---------------- */
struct vnode *p9_root(void) { return root ? &root->v : NULL; }

int p9_init(u64 base, int gsi)
{
	if (regs) return -1;
	regs = (volatile u8 *)base;
	if (rd(R_MAGIC) != 0x74726976 || rd(R_DEVICE_ID) != 9 || rd(R_VERSION) != 1) { regs = NULL; return -2; }
	wr(R_STATUS, 0);
	wr(R_STATUS, 1 | 2);
	wr(R_GUEST_FEATURES, 0);
	wr(R_GUEST_PAGE_SIZE, 4096);
	wr(R_QUEUE_SEL, 0);
	if (rd(R_QUEUE_NUM_MAX) < QN) { regs = NULL; return -4; }
	u64 avail_off = 16UL * QN, used_off = ALIGN_UP(avail_off + 6 + 2UL * QN, 4096), total = used_off + ALIGN_UP(6 + 8UL * QN, 4096);
	u64 ring = pmm_alloc_contig(total / PAGE_SIZE);
	memset((void *)ring, 0, total);
	desc = (struct vdesc *)ring;
	avail = (volatile u16 *)(ring + avail_off);
	used = (volatile u16 *)(ring + used_off);
	for (int i = 0; i < NSLOT; i++) { reqs[i].t = (u8 *)pmm_alloc(); reqs[i].r = (u8 *)pmm_alloc(); }
	wr(R_QUEUE_NUM, QN);
	wr(R_QUEUE_ALIGN, 4096);
	wr(R_QUEUE_PFN, (u32)(ring >> 12));
	irq_register(IRQ_VEC_BASE + gsi, p9_irq);
	ioapic_route(gsi, IRQ_VEC_BASE + gsi, false);
	wr(R_STATUS, 1 | 2 | 4);

	u64 f = irq_save();
	struct req *q = begin(T_VERSION);
	p32(q, MSIZE); pstr(q, "9P2000.L", 8);
	long r = call(q);
	if (!r) {
		u32 ms = g32(q);
		bool ok = g16(q) == 8 && !memcmp(q->r + q->rn, "9P2000.L", 8) && ms >= MSIZE;
		end(q);
		if (!ok) r = -EINVAL;
	}
	if (!r) {
		root = kzalloc(sizeof *root);
		root->v.fs = FS_9P; root->v.refs = 1; root->fid = next_fid++;
		q = begin(T_ATTACH);
		p32(q, root->fid); p32(q, ~0u); pstr(q, "jvmos", 5); pstr(q, "/", 1); p32(q, proc_uid);
		r = call(q);
		if (!r) end(q);
	}
	struct attr a;
	if (!r) r = getattr(root->fid, &a);
	if (!r) apply(root, &a);
	irq_restore(f);
	if (r) panic("the container's file system (virtio-9p): error %ld", -r);
	page_max = MAX(pmm_total_pages() / 8, 4096UL);
	kprintf("jvmos: the container's file system over virtio-9p (gsi %d)\n", gsi);
	return 0;
}
