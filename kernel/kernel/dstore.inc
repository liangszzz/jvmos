/* Persistence of /data: included by fs.c. The files live in memory (tmpfs); this writes them to a disk of their own as a log.
 *
 * Disk: block 0 is the mark "JKDATA01" (written by whoever prepares the disk; a disk without it is never touched), the rest
 * is two halves. A commit is a header block and a stream of records, both under a CRC, followed by a flush: it is either there
 * completely or not at all. Every commit holds all changes since the previous one, so what survives a power cut is the state at
 * some commit, never a mixture. fsync, fdatasync, msync and sync commit; so does a kernel thread every second and the shutdown.
 * When a half is full, everything is written as one checkpoint commit into the other half.
 *
 * The data must fit in memory, and in half of the disk. */
#define DS_MAGIC 0x544d4d434a4b414aUL
enum { R_NODE = 1, R_UNLINK, R_SIZE, R_PAGE, R_TARGET };
struct drec { u8 type, pad; u16 namelen; u32 mode; u64 pid, a, b; }; /* + name, padded to 8; R_PAGE: + 4096 bytes */
struct dhdr { u64 magic, gen, seq, len; u32 crc, hcrc; };

/* a growing byte stream in pages (no large contiguous allocations) */
struct dbuf { u64 *pg; u64 npg, cap, len; bool failed; };

static bool ds_on, ds_replaying, ds_error, ds_busy, ds_changed;
static struct waitq ds_wq;
static struct dbuf ds_ops; /* namespace changes since the last commit, in order */
static u64 ds_next_pid = 2, ds_half_blocks, ds_gen, ds_seq, ds_pos; /* ds_pos: next free block in the current half */
static int ds_half;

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
			if (pmm_free_pages() < 4096) { b->failed = true; return; }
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

static u32 crc_tab[256];
static u32 crc_add(u32 c, const u8 *p, u64 n)
{
	if (!crc_tab[1])
		for (u32 i = 0; i < 256; i++) { u32 r = i; for (int k = 0; k < 8; k++) r = r & 1 ? 0x82f63b78 ^ (r >> 1) : r >> 1; crc_tab[i] = r; }
	while (n--) c = crc_tab[(c ^ *p++) & 255] ^ (c >> 8);
	return c;
}
static u32 db_crc(struct dbuf *b)
{
	u32 c = ~0u;
	for (u64 at = 0; at < b->len; at += 4096) c = crc_add(c, (u8 *)b->pg[at >> 12], MIN(4096UL, b->len - at));
	return ~c;
}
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

/* ---- what the file system tells us (no sleeping here) ---- */
static void ds_adopt(struct vnode *v) /* a node that was not persistent is now under /data */
{
	v->pid = ds_next_pid++;
	v->psize = ~0UL;
	if (v->ncap) {
		v->dirty = kmalloc(v->ncap); memset(v->dirty, 1, v->ncap);
		v->phash = kzalloc(v->ncap * sizeof(u64));
	}
	if (v->mapped) ds_mapped = true;
}
static void ds_forget(struct vnode *v) /* moved out of /data */
{
	v->pid = 0;
	if (v->dirty) kfree(v->dirty);
	if (v->phash) kfree(v->phash);
	v->dirty = NULL; v->phash = NULL;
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
static void ds_write(struct vnode *v, u64 off, u64 len)
{
	if (!v->pid || !len) return;
	for (u64 pg = off >> 12; pg <= (off + len - 1) >> 12 && pg < v->ncap; pg++) v->dirty[pg] = 1;
	ds_changed = true;
}
static void ds_truncate(struct vnode *v, u64 size)
{
	if (!v->pid || ds_replaying || size >= v->size) { if (v->pid) ds_changed = true; return; }
	emit(&ds_ops, R_SIZE, v->pid, 0, size, wall_s(), NULL, 0); /* in order with the other changes: what is cut off stays cut off */
	for (u64 pg = (size + 4095) >> 12; pg < v->ncap; pg++) { v->dirty[pg] = 0; v->phash[pg] = 0; }
	if ((size & 4095) && (size >> 12) < v->ncap) v->dirty[size >> 12] = 1;
	ds_changed = true;
}

/* ---- commit ---- */
/* the changed (or, for a checkpoint, all) contents below directory d */
static void collect(struct dbuf *b, struct vnode *d, bool all)
{
	for (struct tdent *e = d->ents; e; e = e->next) {
		struct vnode *v = e->vn;
		if (all) {
			emit(b, R_NODE, v->pid, v->mode, d->pid, 0, e->name, strlen(e->name));
			if (S_ISLNK(v->mode)) emit(b, R_TARGET, v->pid, 0, 0, 0, v->target, strlen(v->target));
		}
		if (S_ISDIR(v->mode)) { collect(b, v, all); continue; }
		if (!S_ISREG(v->mode)) continue;
		bool changed = false;
		for (u64 pg = 0; pg < v->ncap && pg < (v->size + 4095) >> 12; pg++) {
			if (!v->pages[pg]) { if (v->dirty) v->dirty[pg] = 0; continue; }
			u64 h = 0;
			if (v->mapped) h = page_hash(v->pages[pg]); /* stores through a mapping leave no other trace */
			if (!all && !v->dirty[pg] && (!v->mapped || h == v->phash[pg])) continue;
			emit(b, R_PAGE, v->pid, 0, pg, 0, NULL, 0);
			db_put(b, v->pages[pg], 4096);
			v->dirty[pg] = 0; v->phash[pg] = h;
			changed = true;
		}
		if (all || changed || v->size != v->psize) {
			emit(b, R_SIZE, v->pid, 0, v->size, v->mtime, NULL, 0);
			v->psize = v->size;
		}
	}
}

static long ds_write_commit(int half, u64 pos, u64 gen, u64 seq, struct dbuf *b)
{
	u64 hp = pmm_alloc_zero(), base = 1 + half * ds_half_blocks;
	struct dhdr *h = (void *)hp;
	h->magic = DS_MAGIC; h->gen = gen; h->seq = seq; h->len = b->len; h->crc = db_crc(b);
	h->hcrc = ~crc_add(~0u, (u8 *)h, __builtin_offsetof(struct dhdr, hcrc));
	long r = blk_data_io(true, base + pos + 1, b->pg, b->npg);
	if (!r) r = blk_data_io(true, base + pos, &hp, 1);
	if (!r) r = blk_data_flush();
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
		/* snapshot without sleeping: the giant lock keeps the tree still */
		struct dbuf b = ds_ops;
		memset(&ds_ops, 0, sizeof ds_ops);
		ds_changed = false;
		collect(&b, data_root, false);
		if (b.failed) r = E(ENOMEM);
		else if (b.len) {
			u64 need = 1 + b.npg;
			if (ds_pos + need <= ds_half_blocks) {
				r = ds_write_commit(ds_half, ds_pos, ds_gen, ds_seq, &b);
				if (!r) { ds_pos += need; ds_seq++; }
			} else { /* this half is full: a checkpoint of everything into the other one */
				db_free(&b);
				collect(&b, data_root, true);
				if (b.failed || 1 + b.npg > ds_half_blocks) {
					r = E(28 /* ENOSPC */);
					kprintf("jkern: /data does not fit on its disk (%lu MiB, half holds %lu MiB)\n", b.len >> 20, ds_half_blocks >> 8);
				} else {
					r = ds_write_commit(!ds_half, 0, ds_gen + 1, 0, &b);
					if (!r) { ds_half = !ds_half; ds_gen++; ds_seq = 1; ds_pos = 1 + b.npg; }
				}
			}
		}
		db_free(&b);
		if (r) { ds_error = true; kprintf("jkern: /data: commit failed (%ld), no further writes to the disk\n", r); }
		ds_busy = false;
		wake_all(&ds_wq);
	}
	irq_restore(f);
	return r;
}
void fs_data_sync(void) { ds_commit(); }

/* ---- replay ---- */
/* read the commit at block pos of a half into b; false if there is none that is complete */
static bool ds_read(int half, u64 pos, struct dhdr *out, struct dbuf *b)
{
	if (pos + 1 > ds_half_blocks) return false;
	u64 hp = pmm_alloc_zero(), base = 1 + half * ds_half_blocks;
	bool ok = !blk_data_io(false, base + pos, &hp, 1);
	struct dhdr h = *(struct dhdr *)hp;
	pmm_free(hp);
	if (!ok || h.magic != DS_MAGIC || h.hcrc != ~crc_add(~0u, (u8 *)&h, __builtin_offsetof(struct dhdr, hcrc))) return false;
	u64 n = (h.len + 4095) >> 12;
	if (!n || pos + 1 + n > ds_half_blocks) return false;
	static const u8 zero[4096];
	for (u64 i = 0; i < n; i++) db_put(b, zero, 4096);
	if (b->failed || blk_data_io(false, base + pos + 1, b->pg, n)) return false;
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

static void ds_apply(struct dbuf *b)
{
	static char name[4097];
	static u8 page[4096];
	for (u64 at = 0; at + sizeof(struct drec) <= b->len;) {
		struct drec r;
		db_get(b, at, &r, sizeof r); at += sizeof r;
		if (r.namelen > 4096) return;
		db_get(b, at, name, r.namelen); name[r.namelen] = 0; at += (r.namelen + 7) & ~7;
		if (r.type == R_PAGE) { db_get(b, at, page, 4096); at += 4096; }
		struct vnode *v = map_get(r.pid);
		if (r.type == R_NODE) {
			struct vnode *d = map_get(r.a);
			if (!d || !S_ISDIR(d->mode)) continue;
			if (!v) { v = tmp_new(r.mode); v->pid = r.pid; v->refs++; map_set(r.pid, v); }
			struct vnode *old = tmp_lookup(d, name, r.namelen);
			if (old == v) continue;
			if (old) tmp_detach(d, name, r.namelen);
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
			if (!v->pages[r.a]) v->pages[r.a] = (u8 *)pmm_alloc_zero();
			memcpy(v->pages[r.a], page, 4096);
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
	for (;;) {
		u64 f = irq_save();
		sleep_until(now_ns() + 1000000000UL);
		irq_restore(f);
		ds_commit();
	}
}

static void ds_mount(void)
{
	u64 blocks = blk_data_blocks();
	if (blocks < 64) return;
	u64 t0 = now_ns();
	ds_half_blocks = (blocks - 1) / 2;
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
		while (ds_read(half, ds_pos, &h, &b) && h.gen == ds_gen && h.seq == ds_seq) {
			ds_apply(&b);
			ds_pos += 1 + b.npg; ds_seq++; n++;
			db_free(&b);
		}
		db_free(&b);
	} else { ds_half = 1; ds_gen = 0; ds_pos = ds_half_blocks; } /* empty disk: the first commit writes a checkpoint */
	/* nodes that no longer have a name go; the others are as logged */
	for (u64 i = 2; i < ds_map_cap; i++) if (ds_map[i]) ds_map[i]->unlinked = true;
	ds_mark(data_root);
	for (u64 i = 2; i < ds_map_cap; i++) {
		struct vnode *v = ds_map[i];
		if (!v) continue;
		v->refs--;
		if (v->unlinked) { tmp_release(v); continue; }
		if (v->ncap) {
			if (!v->dirty) v->dirty = kzalloc(v->ncap);
			if (!v->phash) v->phash = kzalloc(v->ncap * sizeof(u64));
		}
	}
	ds_replaying = false;
	if (ds_map) kfree(ds_map);
	ds_map = NULL; ds_map_cap = 0;
	thread_create_kernel("datasync", ds_thread, NULL);
	kprintf("jkern: /data is persistent: %lu commits replayed in %lu ms, %lu MiB per half\n", n, (now_ns() - t0) / 1000000, ds_half_blocks >> 8);
}
