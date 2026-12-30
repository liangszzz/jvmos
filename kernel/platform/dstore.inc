/* Persistence of /data: included by fs.c. The files are written to a disk of their own as a log; what is in memory is a cache.
 *
 * Disk: block 0 is the mark "JVDATA01" (written by whoever prepares the disk; a disk without it is never touched), the rest
 * is two halves. A commit is a header block, the pages it brings (one per block), and a stream of records that says whose they
 * are. Pages and records are flushed before the header is written, so a commit is either there completely or not at all. Every
 * commit holds all changes since the previous one, so what survives a power cut is the state at some commit, never a mixture.
 * fsync, fdatasync, msync and sync commit; so does a kernel thread every second, a writer that is far ahead, and the shutdown.
 * When a half is full, everything is written as one checkpoint commit into the other half.
 *
 * Every page knows its block on the disk. A page that has not changed since it was written there can be dropped from memory
 * when memory runs low and is read back when somebody asks for it, so /data is as large as half of the disk, not as memory.
 * Pages of files that are mapped stay in memory. */
#define DS_MAGIC 0x32474f4c434a4b4aUL
#define DS_MAGIC1 0x544d4d434a4b414aUL /* the earlier layout (pages inside the record stream): read, then rewritten */
enum { R_NODE = 1, R_UNLINK, R_SIZE, R_PAGE, R_TARGET };
struct drec { u8 type, pad; u16 namelen; u32 mode; u64 pid, a, b; }; /* + name, padded to 8 */
struct dhdr { u64 magic, gen, seq, len, ndata; u32 crc, hcrc; };
struct dhdr1 { u64 magic, gen, seq, len; u32 crc, hcrc; };
#define DP_DIRTY 1 /* changed since it was last written */
#define DP_BUSY 2  /* in the commit that is being written */
#define DP_USED 4  /* read lately: passed over once when memory is reclaimed */
#define DS_RUN 16

/* a growing byte stream in pages (no large contiguous allocations) */
struct dbuf { u64 *pg; u64 npg, cap, len; bool failed; };
/* one page of a commit: from memory (a snapshot) or copied from where it is on the disk now */
struct dsrc { struct vnode *v; u64 mem; u32 pg, loc, crc; u16 ver, pad; };

static bool ds_on, ds_replaying, ds_error, ds_busy, ds_changed;
static struct waitq ds_wq;
static struct dbuf ds_ops; /* namespace changes since the last commit, in order */
static u64 ds_next_pid = 2, ds_half_blocks, ds_gen, ds_seq, ds_pos; /* ds_pos: next free block in the current half */
static int ds_half;
static struct vnode *ds_cached; /* every node that has pages known to the disk layer */
static u64 ds_used, ds_cap, ds_ndirty, ds_dirty_max, ds_low;

static void db_put(struct dbuf *b, const void *src, u64 n)
{
	while (n) {
		u64 i = b->len >> 12, off = b->len & 4095, c = MIN(n, 4096 - off);
		if (i == b->npg) {
			if (b->npg == b->cap) {
				u64 nc = b->cap * 2 + 16, *np = kmalloc(nc * sizeof(u64));
				if (b->pg) { memcpy(np, b->pg, b->npg * sizeof(u64)); kfree(b->pg); }
				b->pg = np; b->cap = nc;
			}
			if (pmm_free_pages() < 2048) { b->failed = true; return; }
			b->pg[b->npg++] = pmm_alloc_zero();
		}
		memcpy((void *)(b->pg[i] + off), src, c);
		src = (const u8 *)src + c; n -= c; b->len += c;
	}
}
static void db_free(struct dbuf *b)
{
	for (u64 i = 0; i < b->npg; i++) pmm_free(b->pg[i]);
	if (b->pg) kfree(b->pg);
	memset(b, 0, sizeof *b);
}
static void db_get(struct dbuf *b, u64 at, void *dst, u64 n)
{
	while (n) {
		u64 off = at & 4095, c = MIN(n, 4096 - off);
		memcpy(dst, (void *)(b->pg[at >> 12] + off), c);
		dst = (u8 *)dst + c; at += c; n -= c;
	}
}

/* CRC-32C, the instruction of SSE 4.2 */
static u32 crc_add(u32 c, const u8 *p, u64 n)
{
	u64 r = c;
	for (; n >= 8; p += 8, n -= 8) __asm__("crc32q %1, %0" : "+r"(r) : "m"(*(const u64 *)p));
	c = r;
	for (; n; p++, n--) __asm__("crc32b %1, %0" : "+r"(c) : "m"(*p));
	return c;
}
static u32 db_crc(struct dbuf *b)
{
	u32 c = ~0u;
	for (u64 at = 0; at < b->len; at += 4096) c = crc_add(c, (u8 *)b->pg[at >> 12], MIN(4096UL, b->len - at));
	return ~c;
}
static u32 page_crc(u64 pa) { return ~crc_add(~0u, (u8 *)pa, 4096); }
static u64 page_hash(const u8 *p)
{
	u64 h = 0x9e3779b97f4a7c15UL;
	for (int i = 0; i < 512; i++) h = (h ^ ((const u64 *)p)[i]) * 0x100000001b3UL, h ^= h >> 29;
	return h | 1; /* 0 means "nothing logged" */
}

static void emit(struct dbuf *b, int type, u64 pid, u32 mode, u64 a, u64 x, const char *name, int namelen)
{
	struct drec r = { type, 0, namelen, mode, pid, a, x };
	static const u8 zero[8];
	db_put(b, &r, sizeof r);
	if (namelen) db_put(b, name, namelen);
	db_put(b, zero, (8 - namelen % 8) % 8);
}

/* ---- the cache ---- */
static bool ds_present(struct vnode *v, u64 pg) { return v->pages[pg] || (v->dp && v->dp[pg].loc); }
/* start keeping track of v's pages (v->ncap of them) */
static void ds_attach(struct vnode *v)
{
	if (v->dp || !v->ncap) return;
	v->dp = kzalloc(v->ncap * sizeof *v->dp);
	v->phash = kzalloc(v->ncap * sizeof(u64));
	v->cprev = NULL; v->cnext = ds_cached;
	if (ds_cached) ds_cached->cprev = v;
	ds_cached = v;
}
static void ds_grow(struct vnode *v, u64 ncap) /* before v->ncap changes to ncap */
{
	struct dpage *d = kzalloc(ncap * sizeof *d);
	u64 *h = kzalloc(ncap * sizeof(u64));
	memcpy(d, v->dp, v->ncap * sizeof *d); kfree(v->dp);
	memcpy(h, v->phash, v->ncap * sizeof(u64)); kfree(v->phash);
	v->dp = d; v->phash = h;
}
static void ds_detach_cache(struct vnode *v) /* the node is being freed */
{
	if (!v->dp) return;
	if (v->pid) for (u64 pg = 0; pg < v->ncap; pg++) if (ds_present(v, pg) && ds_used) ds_used--;
	if (v->cprev) v->cprev->cnext = v->cnext; else ds_cached = v->cnext;
	if (v->cnext) v->cnext->cprev = v->cprev;
	kfree(v->dp); kfree(v->phash);
	v->dp = NULL; v->phash = NULL;
}
static void ds_set_dirty(struct vnode *v, u64 pg)
{
	if (!(v->dp[pg].flags & DP_DIRTY)) { v->dp[pg].flags |= DP_DIRTY; ds_ndirty++; }
}

/* Drop pages that are on the disk until enough memory is free again. Does not sleep. */
void fs_reclaim(void)
{
	static bool active;
	if (p9_root() && pmm_free_pages() < 16384) { u64 f = irq_save(); p9_reclaim(4096); irq_restore(f); } /* what was read from the container's files */
	if (!ds_on || pmm_free_pages() >= ds_low) return;
	u64 f = irq_save();
	if (!active) {
		active = true;
		for (int round = 0; round < 2 && pmm_free_pages() < ds_low + 4096; round++)
			for (struct vnode *v = ds_cached; v && pmm_free_pages() < ds_low + 4096; v = v->cnext) {
				if (v->mapped || v->nmaps) continue;
				for (u64 pg = 0; pg < v->ncap; pg++) {
					struct dpage *d = &v->dp[pg];
					if (!v->pages[pg] || !d->loc || d->pin || (d->flags & (DP_DIRTY | DP_BUSY))) continue;
					if (d->flags & DP_USED) { d->flags &= ~DP_USED; continue; }
					pmm_free((u64)v->pages[pg]); v->pages[pg] = NULL;
				}
			}
		active = false;
	}
	irq_restore(f);
}

/* bring page pg of v back from the disk (with a few that follow it there); sleeps. 0: present now, or no longer on the disk */
static long ds_load(struct vnode *v, u64 pg)
{
	long r = 0;
	u64 f = irq_save();
	while (!r && pg < v->ncap && !v->pages[pg] && v->dp && v->dp[pg].loc) {
		u32 loc = v->dp[pg].loc;
		u64 pa[DS_RUN];
		int n = 0;
		fs_reclaim();
		while (n < DS_RUN && pg + n < v->ncap && !v->pages[pg + n] && v->dp[pg + n].loc == loc + n && (!n || pmm_free_pages() > 4096))
			pa[n++] = pmm_alloc();
		v->refs++;
		r = blk_data_io(false, loc, pa, n);
		v->refs--;
		for (int i = 0; i < n; i++) {
			u64 p = pg + i;
			if (!r && p < v->ncap && !v->pages[p] && v->dp && v->dp[p].loc == loc + i) { /* nothing happened to it meanwhile */
				if (page_crc(pa[i]) == v->dp[p].crc) {
					v->pages[p] = (u8 *)pa[i];
					if (v->mapped) v->phash[p] = page_hash(v->pages[p]);
					continue;
				}
				if (!i) { r = E(EIO); kprintf("jvmos: /data: block %u is damaged\n", loc); }
			}
			pmm_free(pa[i]);
		}
	}
	irq_restore(f);
	return r;
}

/* ---- what the file system tells us (no sleeping here) ---- */
static void ds_adopt(struct vnode *v) /* a node that was not persistent is now under /data */
{
	v->pid = ds_next_pid++;
	v->psize = ~0UL;
	v->chg = true;
	ds_attach(v);
	for (u64 pg = 0; pg < v->ncap; pg++) if (ds_present(v, pg)) { ds_used++; if (v->pages[pg]) ds_set_dirty(v, pg); }
	if (v->mapped) ds_mapped = true;
}
static void ds_forget(struct vnode *v) /* moved out of /data: what is only on the disk stays readable from there */
{
	if (v->pid && v->dp) for (u64 pg = 0; pg < v->ncap; pg++) {
		if (ds_present(v, pg) && ds_used) ds_used--;
		if (v->pages[pg]) v->dp[pg].flags &= ~DP_DIRTY;
	}
	v->pid = 0;
	for (struct tdent *e = v->ents; e; e = e->next) ds_forget(e->vn);
}
static void ds_link(struct vnode *d, const char *name, int len, struct vnode *v)
{
	if (!ds_on || ds_replaying) return;
	if (!d->pid) { if (v->pid) ds_forget(v); return; }
	bool fresh = !v->pid;
	if (fresh) ds_adopt(v);
	emit(&ds_ops, R_NODE, v->pid, v->mode, d->pid, 0, name, len);
	if (fresh && S_ISLNK(v->mode)) emit(&ds_ops, R_TARGET, v->pid, 0, 0, 0, v->target, strlen(v->target));
	if (fresh && S_ISDIR(v->mode))
		for (struct tdent *e = v->ents; e; e = e->next) ds_link(v, e->name, strlen(e->name), e->vn);
	ds_changed = true;
}
static void ds_unlink(struct vnode *d, const char *name, int len)
{
	if (!ds_on || ds_replaying || !d->pid) return;
	emit(&ds_ops, R_UNLINK, 0, 0, d->pid, 0, name, len);
	ds_changed = true;
}
static void ds_write(struct vnode *v)
{
	if (!v->pid) return;
	v->chg = true;
	ds_changed = true;
}
static void ds_truncate(struct vnode *v, u64 size)
{
	if (!v->pid || ds_replaying) return;
	v->chg = true;
	if (size < v->size) emit(&ds_ops, R_SIZE, v->pid, 0, size, wall_s(), NULL, 0); /* in order with the other changes: what is cut off stays cut off */
	ds_changed = true;
}

/* ---- commit ---- */
/* the names (for a checkpoint) and the changed sizes below directory d */
static void collect_names(struct dbuf *b, struct vnode *d, bool all)
{
	for (struct tdent *e = d->ents; e; e = e->next) {
		struct vnode *v = e->vn;
		if (all) {
			emit(b, R_NODE, v->pid, v->mode, d->pid, 0, e->name, strlen(e->name));
			if (S_ISLNK(v->mode)) emit(b, R_TARGET, v->pid, 0, 0, 0, v->target, strlen(v->target));
		}
		if (S_ISDIR(v->mode)) { collect_names(b, v, all); continue; }
		if (!S_ISREG(v->mode)) continue;
		if (all || v->chg || v->size != v->psize) {
			emit(b, R_SIZE, v->pid, 0, v->size, v->mtime, NULL, 0);
			v->psize = v->size; v->chg = false;
		}
	}
}
/* The changed (for a checkpoint: all) pages. Also those of files without a name that are still open: they can be dropped
 * from memory, and a checkpoint has to move them along. Returns how many. */
static u64 collect_pages(struct dbuf *meta, struct dbuf *src, bool all)
{
	u64 n = 0;
	for (struct vnode *v = ds_cached; v; v = v->cnext) {
		for (u64 pg = 0; pg < v->ncap && pg < (v->size + 4095) >> 12; pg++) {
			struct dpage *d = &v->dp[pg];
			struct dsrc s = { v, 0, pg, d->loc, d->crc, d->ver, 0 };
			u64 h = 0;
			if (v->pages[pg] && v->mapped) h = page_hash(v->pages[pg]); /* stores through a mapping leave no other trace */
			bool changed = v->pages[pg] && ((d->flags & DP_DIRTY) || (v->mapped && h != v->phash[pg]));
			if (!changed && !(all && ds_present(v, pg))) continue;
			if (v->pages[pg] && (changed || !d->loc)) {
				if (pmm_free_pages() < 2048) { src->failed = true; return n; }
				s.mem = pmm_alloc();
				memcpy((void *)s.mem, v->pages[pg], 4096);
				s.crc = page_crc(s.mem);
				v->phash[pg] = h;
			}
			db_put(src, &s, sizeof s);
			if (src->failed) { if (s.mem) pmm_free(s.mem); return n; }
			d->flags = (d->flags & ~DP_DIRTY) | DP_BUSY;
			v->refs++;
			if (v->pid) emit(meta, R_PAGE, v->pid, 0, pg, n | (u64)s.crc << 32, NULL, 0);
			n++;
		}
	}
	return n;
}
/* after the commit (base: its first data block) or instead of it (base 0) */
static void finish_pages(struct dbuf *src, u64 n, u64 base)
{
	for (u64 i = 0; i < n; i++) {
		struct dsrc s;
		db_get(src, i * sizeof s, &s, sizeof s);
		struct vnode *v = s.v;
		if (v->dp && s.pg < v->ncap) {
			struct dpage *d = &v->dp[s.pg];
			d->flags &= ~DP_BUSY;
			if (d->ver == s.ver) { /* not cut off meanwhile */
				if (base) { d->loc = base + i; d->crc = s.crc; }
				else if (s.mem) { d->flags |= DP_DIRTY; if (v->mapped) v->phash[s.pg] = 0; }
			}
		}
		if (s.mem) pmm_free(s.mem);
		v->refs--;
		tmp_release(v);
	}
}

static long ds_write_commit(int half, u64 pos, u64 gen, u64 seq, struct dbuf *meta, struct dbuf *src, u64 n)
{
	u64 hp = pmm_alloc_zero(), base = 1 + half * ds_half_blocks + pos, bounce[DS_RUN], out[DS_RUN];
	for (int k = 0; k < DS_RUN; k++) bounce[k] = pmm_alloc();
	long r = 0;
	for (u64 i = 0; i < n && !r; i += DS_RUN) {
		int c = MIN((u64)DS_RUN, n - i);
		struct dsrc s[DS_RUN];
		db_get(src, i * sizeof s[0], s, c * sizeof s[0]);
		for (int k = 0; k < c && !r;) { /* fetch what is only on the disk, in runs */
			if (s[k].mem) { out[k] = s[k].mem; k++; continue; }
			int m = 1;
			while (k + m < c && !s[k + m].mem && s[k + m].loc == s[k].loc + m) m++;
			r = blk_data_io(false, s[k].loc, bounce + k, m);
			for (int j = 0; j < m && !r; j++) {
				out[k + j] = bounce[k + j];
				if (page_crc(bounce[k + j]) != s[k + j].crc) { r = E(EIO); kprintf("jvmos: /data: block %u is damaged\n", s[k + j].loc); }
			}
			k += m;
		}
		if (!r) r = blk_data_io(true, base + 1 + i, out, c);
	}
	if (!r) r = blk_data_io(true, base + 1 + n, meta->pg, meta->npg);
	if (!r) r = blk_data_flush();
	struct dhdr *h = (void *)hp;
	h->magic = DS_MAGIC; h->gen = gen; h->seq = seq; h->len = meta->len; h->ndata = n; h->crc = db_crc(meta);
	h->hcrc = ~crc_add(~0u, (u8 *)h, __builtin_offsetof(struct dhdr, hcrc));
	if (!r) r = blk_data_io(true, base, &hp, 1);
	if (!r) r = blk_data_flush();
	for (int k = 0; k < DS_RUN; k++) pmm_free(bounce[k]);
	pmm_free(hp);
	return r;
}

static long ds_commit(void)
{
	if (!ds_on) return 0;
	u64 f = irq_save();
	while (ds_busy) block_on(&ds_wq);
	if (ds_error) { irq_restore(f); return E(EIO); }
	long r = 0;
	if (ds_changed || ds_mapped || ds_ops.len) {
		ds_busy = true;
		fs_reclaim();
		/* snapshot without sleeping: the giant lock keeps the tree still */
		struct dbuf meta = ds_ops, src = { 0 };
		memset(&ds_ops, 0, sizeof ds_ops);
		ds_changed = false;
		ds_ndirty = 0;
		collect_names(&meta, data_root, false);
		u64 n = collect_pages(&meta, &src, false);
		int half = ds_half;
		u64 pos = ds_pos, gen = ds_gen, seq = ds_seq;
		if (meta.failed || src.failed) r = E(ENOMEM);
		else if (meta.len || n) {
			if (pos + 1 + n + meta.npg > ds_half_blocks) { /* this half is full: a checkpoint of everything into the other one */
				finish_pages(&src, n, 0);
				db_free(&meta); db_free(&src);
				collect_names(&meta, data_root, true);
				n = collect_pages(&meta, &src, true);
				half = !ds_half; pos = 0; gen++; seq = 0;
				if (meta.failed || src.failed) r = E(ENOMEM);
				else if (1 + n + meta.npg > ds_half_blocks) {
					r = E(28 /* ENOSPC */);
					kprintf("jvmos: /data does not fit on its disk (%lu MiB, half holds %lu MiB)\n", n >> 8, ds_half_blocks >> 8);
				}
			}
			if (!r) r = ds_write_commit(half, pos, gen, seq, &meta, &src, n);
			if (!r) { ds_half = half; ds_gen = gen; ds_seq = seq + 1; ds_pos = pos + 1 + n + meta.npg; }
		}
		finish_pages(&src, n, r ? 0 : 1 + half * ds_half_blocks + pos + 1);
		db_free(&meta); db_free(&src);
		if (r) { ds_error = true; kprintf("jvmos: /data: commit failed (%ld), no further writes to the disk\n", r); }
		ds_busy = false;
		wake_all(&ds_wq);
	}
	irq_restore(f);
	return r;
}
void fs_data_sync(void) { ds_commit(); }

/* ---- replay ---- */
/* The commit at block pos of a half: its records into b, its header into out (the earlier layout: magic DS_MAGIC1, no data
 * blocks). False if there is none that is complete. */
static bool ds_read(int half, u64 pos, struct dhdr *out, struct dbuf *b)
{
	if (pos + 1 > ds_half_blocks) return false;
	u64 hp = pmm_alloc_zero(), base = 1 + half * ds_half_blocks;
	bool ok = !blk_data_io(false, base + pos, &hp, 1);
	struct dhdr h = *(struct dhdr *)hp;
	struct dhdr1 h1 = *(struct dhdr1 *)hp;
	pmm_free(hp);
	if (!ok) return false;
	if (h.magic == DS_MAGIC) {
		if (h.hcrc != ~crc_add(~0u, (u8 *)&h, __builtin_offsetof(struct dhdr, hcrc))) return false;
	} else if (h.magic == DS_MAGIC1) {
		if (h1.hcrc != ~crc_add(~0u, (u8 *)&h1, __builtin_offsetof(struct dhdr1, hcrc))) return false;
		h.len = h1.len; h.crc = h1.crc; h.ndata = 0;
	} else return false;
	u64 n = (h.len + 4095) >> 12;
	if (pos + 1 + h.ndata + n > ds_half_blocks) return false;
	static const u8 zero[4096];
	for (u64 i = 0; i < n; i++) db_put(b, zero, 4096);
	if (b->failed || (n && blk_data_io(false, base + pos + 1 + h.ndata, b->pg, n))) return false;
	b->len = h.len;
	if (db_crc(b) != h.crc) return false;
	*out = h;
	return true;
}

/* pid -> vnode while replaying */
static struct vnode **ds_map;
static u64 ds_map_cap;
static struct vnode *map_get(u64 pid) { return pid < ds_map_cap ? ds_map[pid] : NULL; }
static void map_set(u64 pid, struct vnode *v)
{
	if (pid >= ds_map_cap) {
		u64 nc = MAX(pid + 1, ds_map_cap * 2 + 64);
		struct vnode **n = kzalloc(nc * sizeof *n);
		if (ds_map) { memcpy(n, ds_map, ds_map_cap * sizeof *n); kfree(ds_map); }
		ds_map = n; ds_map_cap = nc;
	}
	ds_map[pid] = v;
	if (pid >= ds_next_pid) ds_next_pid = pid + 1;
}

/* data: the block of the commit's first page; old: pages are inside the records */
static void ds_apply(struct dbuf *b, u64 data, bool old)
{
	static char name[4097];
	static u8 page[4096];
	for (u64 at = 0; at + sizeof(struct drec) <= b->len;) {
		struct drec r;
		db_get(b, at, &r, sizeof r); at += sizeof r;
		if (r.namelen > 4096) return;
		db_get(b, at, name, r.namelen); name[r.namelen] = 0; at += (r.namelen + 7) & ~7;
		if (r.type == R_PAGE && old) { db_get(b, at, page, 4096); at += 4096; }
		struct vnode *v = map_get(r.pid);
		if (r.type == R_NODE) {
			struct vnode *d = map_get(r.a);
			if (!d || !S_ISDIR(d->mode)) continue;
			if (!v) { v = tmp_new(r.mode); v->pid = r.pid; v->refs++; map_set(r.pid, v); }
			struct vnode *o = tmp_lookup(d, name, r.namelen);
			if (o == v) continue;
			if (o) tmp_detach(d, name, r.namelen);
			tmp_link(d, name, r.namelen, v);
		} else if (r.type == R_UNLINK) {
			struct vnode *d = map_get(r.a);
			if (d) tmp_detach(d, name, r.namelen);
		} else if (!v) continue;
		else if (r.type == R_SIZE) {
			if (r.a < v->size) tmp_truncate(v, r.a);
			v->size = r.a; v->mtime = r.b; v->psize = r.a;
		} else if (r.type == R_PAGE) {
			tmp_grow(v, r.a + 1);
			ds_attach(v);
			if (old) {
				if (!v->pages[r.a]) v->pages[r.a] = (u8 *)pmm_alloc_zero();
				memcpy(v->pages[r.a], page, 4096);
				ds_set_dirty(v, r.a);
			} else {
				v->dp[r.a].loc = data + (u32)r.b; v->dp[r.a].crc = r.b >> 32;
			}
		} else if (r.type == R_TARGET) {
			if (v->target) kfree(v->target);
			v->target = kstrndup(name, r.namelen); v->size = r.namelen;
		}
	}
}

/* drop what has no name any more after the replay */
static void ds_mark(struct vnode *d)
{
	for (struct tdent *e = d->ents; e; e = e->next) { e->vn->unlinked = false; ds_mark(e->vn); }
}

static void ds_thread(void *arg)
{
	(void)arg;
	for (int tick = 1;; tick++) {
		u64 f = irq_save();
		sleep_until(now_ns() + 50000000UL);
		irq_restore(f);
		fs_reclaim();
		if (tick % 20 == 0) ds_commit();
	}
}

static void ds_mount(void)
{
	u64 blocks = blk_data_blocks();
	if (blocks < 64) return;
	u64 t0 = now_ns(), total = pmm_total_pages();
	ds_half_blocks = MIN((blocks - 1) / 2, 0x7ffffffeUL); /* block numbers are kept in 32 bits */
	ds_cap = ds_half_blocks - ds_half_blocks / 16;         /* the rest of a half is for records and recent commits */
	ds_low = MIN(MAX(total / 10, 8192UL), 65536UL);
	ds_dirty_max = MIN(MAX(total / 16, 4096UL), 32768UL);
	struct dbuf b = { 0 };
	struct dhdr h, best = { 0 };
	int half = -1;
	for (int i = 0; i < 2; i++) { /* a half is usable if it starts with a complete checkpoint: take the newer one */
		if (ds_read(i, 0, &h, &b) && h.seq == 0 && (half < 0 || h.gen > best.gen)) { half = i; best = h; }
		db_free(&b);
	}
	data_root->pid = 1;
	map_set(1, data_root);
	ds_on = true;
	ds_replaying = true;
	u64 n = 0;
	if (half >= 0) {
		ds_half = half; ds_gen = best.gen; ds_pos = 0; ds_seq = 0;
		bool old = best.magic == DS_MAGIC1;
		while (ds_read(half, ds_pos, &h, &b) && h.gen == ds_gen && h.seq == ds_seq) {
			ds_apply(&b, 1 + half * ds_half_blocks + ds_pos + 1, h.magic == DS_MAGIC1);
			ds_pos += 1 + h.ndata + b.npg; ds_seq++; n++;
			db_free(&b);
		}
		db_free(&b);
		if (old) ds_pos = ds_half_blocks; /* the next commit rewrites everything in the current layout */
	} else { ds_half = 1; ds_gen = 0; ds_pos = ds_half_blocks; } /* empty disk: the first commit writes a checkpoint */
	/* nodes that no longer have a name go; the others are as logged */
	for (u64 i = 2; i < ds_map_cap; i++) if (ds_map[i]) ds_map[i]->unlinked = true;
	ds_mark(data_root);
	for (u64 i = 2; i < ds_map_cap; i++) {
		struct vnode *v = ds_map[i];
		if (!v) continue;
		v->refs--;
		if (v->unlinked) tmp_release(v);
	}
	ds_used = 0;
	for (struct vnode *v = ds_cached; v; v = v->cnext) for (u64 pg = 0; pg < v->ncap; pg++) if (ds_present(v, pg)) ds_used++;
	ds_replaying = false;
	if (ds_map) kfree(ds_map);
	ds_map = NULL; ds_map_cap = 0;
	thread_create_kernel("datasync", ds_thread, NULL);
	kprintf("jvmos: /data is persistent: %lu commits replayed in %lu ms, %lu of %lu MiB used\n", n, (now_ns() - t0) / 1000000,
		ds_used >> 8, ds_cap >> 8);
}
