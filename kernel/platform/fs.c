/* Native VFS of the platform layer : the root is the read-only ext4 image on virtio-blk,
 * /tmp is an in-memory file system, /dev holds a few pseudo devices. One process, one fd table.
 * Everything runs under the giant lock; only a disk read can sleep, so there are no other locks. */
#include "fs.h"

#define ENOENT 2
#define EIO 5
#define EBADF 9
#define ENOMEM 12
#define EACCES 13
#define EFAULT 14
#define EEXIST 17
#define EXDEV 18
#define ENOTDIR 20
#define EISDIR 21
#define EINVAL 22
#define EMFILE 24
#define ENOTTY 25
#define EFBIG 27
#define ESPIPE 29
#define EROFS 30
#define ENAMETOOLONG 36
#define ENOSYS 38
#define ENOTEMPTY 39
#define ELOOP 40
#define EAFNOSUPPORT 97
#define ENETUNREACH 101
#define E(x) (-(long)(x))
#define AT_FDCWD (-100)
#define AT_SYMLINK_NOFOLLOW 0x100
#define AT_REMOVEDIR 0x200
#define AT_EMPTY_PATH 0x1000
#define O_ACCMODE 3
#define O_CREAT 0x40
#define O_EXCL 0x80
#define O_TRUNC 0x200
#define O_APPEND 0x400
#define O_DIRECTORY 0x10000
#define O_NOFOLLOW 0x20000
#define O_CLOEXEC 0x80000
#define PATHMAX 4096
#define MAXFD 1024
#define S_IFSOCK 0140000

extern u64 java_dev_base;
extern void jdev_add(u64 base, int gsi);

struct file { int refs; struct vnode *vn; u64 pos; u32 flags; char *path; };
static struct file *fdt[MAXFD];
static u8 fdcl[MAXFD];
static char cwd_path[PATHMAX] = "/";
static u32 umask_v = 022;
static struct vnode *vroot, *tmp_root, *dev_root, *data_root, *deploy_root;
static void fs_notify(struct vnode *dir, u32 mask, const char *name, int len);
static void fs_notify_modify(struct vnode *v);
static void ds_link(struct vnode *d, const char *name, int len, struct vnode *v);
static void ds_unlink(struct vnode *d, const char *name, int len);
static void ds_write(struct vnode *v);
static void ds_attach(struct vnode *v);
static void ds_grow(struct vnode *v, u64 ncap);
static void ds_detach_cache(struct vnode *v);
static void ds_set_dirty(struct vnode *v, u64 pg);
static long ds_load(struct vnode *v, u64 pg);
static bool ds_present(struct vnode *v, u64 pg);
static bool ds_on, ds_replaying;
static u64 ds_used, ds_cap, ds_ndirty, ds_dirty_max;
static void ds_truncate(struct vnode *v, u64 size);
static long ds_commit(void);
static bool ds_mapped; /* a file under /data is or was mapped: every commit has to look for stores */
static struct vnode dv_null, dv_zero, dv_random, dv_urandom, dv_console;
static struct vnode dv_out[2]; /* standard output and error, when they are not the console */
static u64 next_tino = 1;

static s64 wall_s(void) { return wall_ns() / 1000000000UL; }

/* ---------------- random ---------------- */
static u64 rng_state = 0x9e3779b97f4a7c15UL;
static u64 rnd64(void)
{
	u64 v; unsigned char ok;
	__asm__ volatile("rdrand %0; setc %1" : "=r"(v), "=qm"(ok));
	if (ok) return v;
	rng_state ^= rdtsc(); rng_state ^= rng_state << 13; rng_state ^= rng_state >> 7; rng_state ^= rng_state << 17;
	return rng_state;
}

/* ---------------- tmpfs ---------------- */
static struct vnode *tmp_new(u32 mode)
{
	struct vnode *v = kzalloc(sizeof *v);
	v->fs = FS_TMP; v->mode = mode; v->ino = next_tino++;
	v->nlink = S_ISDIR(mode) ? 2 : 1;
	v->atime = v->mtime = v->ctime = wall_s();
	return v;
}
static char *kstrndup(const char *s, int n) { char *d = kmalloc(n + 1); memcpy(d, s, n); d[n] = 0; return d; }

static void tmp_free_data(struct vnode *v)
{
	ds_detach_cache(v);
	for (u64 i = 0; i < v->ncap; i++) if (v->pages[i]) pmm_free((u64)v->pages[i]);
	if (v->pages) kfree(v->pages);
	v->pages = NULL; v->ncap = 0;
}
static void tmp_release(struct vnode *v)
{
	if (v->fs != FS_TMP || !v->unlinked || v->refs > 0) return;
	tmp_free_data(v);
	if (v->target) kfree(v->target);
	kfree(v);
}
static struct vnode *tmp_lookup(struct vnode *d, const char *name, int len)
{
	for (struct tdent *e = d->ents; e; e = e->next)
		if ((int)strlen(e->name) == len && !memcmp(e->name, name, len)) return e->vn;
	return NULL;
}
static void tmp_link(struct vnode *d, const char *name, int len, struct vnode *v)
{
	struct tdent *e = kmalloc(sizeof *e), **pp = &d->ents;
	e->name = kstrndup(name, len); e->vn = v; e->next = NULL;
	while (*pp) pp = &(*pp)->next;
	*pp = e;
	d->mtime = d->ctime = wall_s();
	if (S_ISDIR(v->mode)) { d->nlink++; v->tparent = d; }
	fs_notify(d, 0x100 /* IN_CREATE */, name, len);
	ds_link(d, name, len, v);
}
static struct vnode *tmp_detach(struct vnode *d, const char *name, int len)
{
	for (struct tdent **pp = &d->ents; *pp; pp = &(*pp)->next) {
		struct tdent *e = *pp;
		if ((int)strlen(e->name) != len || memcmp(e->name, name, len)) continue;
		*pp = e->next;
		struct vnode *v = e->vn;
		if (S_ISDIR(v->mode)) d->nlink--;
		fs_notify(d, 0x200 /* IN_DELETE */, name, len);
		ds_unlink(d, name, len);
		kfree(e->name); kfree(e);
		d->mtime = d->ctime = wall_s();
		return v;
	}
	return NULL;
}
static void tmp_unlink_ent(struct vnode *d, const char *name, int len)
{
	struct vnode *v = tmp_detach(d, name, len);
	if (!v) return;
	if (S_ISDIR(v->mode) || --v->nlink == 0) { v->unlinked = true; tmp_release(v); }
}
static long tmp_read(struct vnode *v, u8 *dst, u64 off, u64 len)
{
	if (off >= v->size) return 0;
	if (len > v->size - off) len = v->size - off;
	u64 done = 0;
	while (done < len) {
		u64 pos = off + done, pg = pos >> 12, po = pos & 4095, c = MIN(len - done, 4096 - po);
		if (pg < v->ncap && !v->pages[pg] && v->dp && v->dp[pg].loc) {
			long r = ds_load(v, pg);
			if (r < 0) return done ? (long)done : r;
			continue;
		}
		if (pg < v->ncap && v->pages[pg]) {
			u8 *page = v->pages[pg];
			if (v->dp) { v->dp[pg].pin++; v->dp[pg].flags |= 4 /* DP_USED */; } /* the copy may fault and reclaim memory */
			memcpy(dst + done, page + po, c);
			if (v->dp && pg < v->ncap && v->dp[pg].pin) v->dp[pg].pin--;
		} else memset(dst + done, 0, c);
		done += c;
	}
	return done;
}
static long tmp_grow(struct vnode *v, u64 npages)
{
	if (npages <= v->ncap) return 0;
	u64 nc = MAX(npages, v->ncap * 2 + 4);
	u8 **np = kzalloc(nc * sizeof(u8 *));
	if (v->pages) { memcpy(np, v->pages, v->ncap * sizeof(u8 *)); kfree(v->pages); }
	if (v->dp) ds_grow(v, nc);
	v->pages = np; v->ncap = nc;
	if (v->pid) ds_attach(v);
	return 0;
}
static long tmp_write(struct vnode *v, const u8 *src, u64 off, u64 len)
{
	if (off + len < off || off + len > (1UL << 40)) return E(EFBIG);
	tmp_grow(v, (off + len + 4095) >> 12);
	u64 done = 0;
	while (done < len) {
		u64 pos = off + done, pg = pos >> 12, po = pos & 4095, c = MIN(len - done, 4096 - po);
		if (!v->pages[pg]) {
			bool on_disk = v->dp && v->dp[pg].loc;
			if (on_disk && c != 4096) { /* part of a page that is only on the disk */
				long r = ds_load(v, pg);
				if (r < 0) return done ? (long)done : r;
				continue;
			}
			if (!on_disk && v->pid && ds_on && ds_used >= ds_cap) return done ? (long)done : E(28 /* ENOSPC */);
			fs_reclaim();
			if (pmm_free_pages() < 2048) return done ? (long)done : E(ENOMEM); /* keep 8 MiB for the kernel */
			v->pages[pg] = (u8 *)pmm_alloc_zero();
			if (!on_disk && v->pid) ds_used++;
		}
		u8 *page = v->pages[pg];
		if (v->dp) v->dp[pg].pin++;
		memcpy(page + po, src + done, c);
		if (v->dp) {
			if (v->dp[pg].pin) v->dp[pg].pin--;
			if (v->pid) ds_set_dirty(v, pg); else v->dp[pg].loc = 0; /* what is on the disk is stale */
		}
		done += c;
		if (v->pid && ds_on && !(pg & 1023) && ds_ndirty > ds_dirty_max) { ds_write(v); ds_commit(); }
	}
	if (off + len > v->size) v->size = off + len;
	v->mtime = v->ctime = wall_s();
	ds_write(v);
	fs_notify_modify(v);
	if (v->pid && ds_on && ds_ndirty > ds_dirty_max) ds_commit(); /* a writer faster than the disk waits for it */
	return done;
}
static void tmp_truncate(struct vnode *v, u64 size)
{
	/* the page that stays in part has to be in memory to be cleared (during a replay the records that follow bring it) */
	if (size < v->size && (size & 4095) && !ds_replaying && (size >> 12) < v->ncap) ds_load(v, size >> 12);
	ds_truncate(v, size);
	if (size < v->size) {
		for (u64 pg = (size + 4095) >> 12; pg < v->ncap; pg++) {
			bool had = ds_present(v, pg);
			if (v->dp) { v->dp[pg].loc = 0; v->dp[pg].flags &= ~1 /* DP_DIRTY */; v->dp[pg].ver++; }
			if (v->pages[pg]) {
				if (v->nmaps) { memset(v->pages[pg], 0, 4096); continue; } /* still mapped somewhere: keep the frame */
				pmm_free((u64)v->pages[pg]); v->pages[pg] = NULL;
			}
			if (had && v->pid && ds_used) ds_used--;
		}
		if (size & 4095) { u64 pg = size >> 12; if (pg < v->ncap && v->pages[pg]) memset(v->pages[pg] + (size & 4095), 0, 4096 - (size & 4095)); if (v->dp && v->pid && !ds_replaying) ds_set_dirty(v, pg); }
	}
	v->size = size;
	v->mtime = v->ctime = wall_s();
	fs_notify_modify(v);
}

bool fs_file_no_shared_writes(struct file *f) { return f->vn->fs == FS_9P; }
bool fs_file_shared(struct file *f) { return f->vn->fs == FS_TMP && S_ISREG(f->vn->mode) && !(f->vn->vflags & VF_PROC); }
void fs_file_map(struct file *f, int delta) { f->vn->nmaps += delta; if (delta > 0) { f->vn->mapped = true; if (f->vn->pid) ds_mapped = true; } }
u64 fs_file_page(struct file *f, u64 index)
{
	struct vnode *v = f->vn;
	if (index >= (1UL << 28)) return 0;
	tmp_grow(v, index + 1);
	if (!v->pages[index] && v->dp && v->dp[index].loc && ds_load(v, index) < 0) return 0;
	if (!v->pages[index]) {
		if (v->pid && ds_on && ds_used >= ds_cap) return 0;
		fs_reclaim();
		if (pmm_free_pages() < 2048) return 0;
		v->pages[index] = (u8 *)pmm_alloc_zero();
		if (v->pid) ds_used++;
	}
	return (u64)v->pages[index];
}

/* ---------------- /dev ---------------- */
static struct vnode *dev_lookup(const char *n, int len)
{
	if (len == 4 && !memcmp(n, "null", 4)) return &dv_null;
	if (len == 4 && !memcmp(n, "zero", 4)) return &dv_zero;
	if (len == 6 && !memcmp(n, "random", 6)) return &dv_random;
	if (len == 7 && !memcmp(n, "urandom", 7)) return &dv_urandom;
	if (len == 7 && !memcmp(n, "console", 7)) return &dv_console;
	return NULL;
}
static const char *const dev_names[] = { "null", "zero", "random", "urandom", "console" };
static struct vnode *const dev_nodes[] = { &dv_null, &dv_zero, &dv_random, &dv_urandom, &dv_console };

static void dev_init(void)
{
	struct vnode *all[] = { &dv_null, &dv_zero, &dv_random, &dv_urandom, &dv_console };
	u32 rd[] = { 0x0103, 0x0105, 0x0108, 0x0109, 0x0501 };
	u8 kind[] = { DV_NULL, DV_ZERO, DV_RANDOM, DV_RANDOM, DV_CONSOLE };
	for (int i = 0; i < 5; i++) {
		all[i]->fs = FS_DEV; all[i]->dev = kind[i]; all[i]->mode = S_IFCHR | 0666; all[i]->ino = 10 + i;
		all[i]->nlink = 1; all[i]->rdev = rd[i]; all[i]->refs = 1;
	}
	dev_root = kzalloc(sizeof *dev_root);
	dev_root->fs = FS_DEV; dev_root->dev = DV_ROOT; dev_root->mode = S_IFDIR | 0755; dev_root->ino = 1; dev_root->nlink = 2; dev_root->refs = 1;
	tmp_root = tmp_new(S_IFDIR | 01777);
	tmp_root->refs = 1;
}

#include "procfs.inc"

/* ---------------- generic vnode operations ---------------- */
bool tmp_outside; /* jv.tmp=host: /tmp is a volume of the container */
static struct vnode *mount_at(struct vnode *dir, const char *n, int len)
{
	if (dir != vroot) return NULL;
	if (dir->fs == FS_9P) { /* the container's own root: only what the machine needs lies over it */
		if (len == 6 && !memcmp(n, ".jvmos", 6)) return deploy_root;
		if (len == 3 && !memcmp(n, "tmp", 3) && !tmp_outside) return tmp_root;
		if (len == 3 && !memcmp(n, "dev", 3)) return dev_root;
		if (len == 4 && !memcmp(n, "proc", 4)) return proc_root;
		static const struct { const char *name; int len; } own[] = { { "jre", 3 }, { "jvmos", 5 }, { "lib", 3 }, { "lib64", 5 } };
		struct vnode *v;
		for (int i = 0; i < 4; i++)
			if (len == own[i].len && !memcmp(n, own[i].name, len) && e4_lookup(e4_root(), n, len, &v) == 0) return v;
		return NULL;
	}
	if (len == 3 && !memcmp(n, "tmp", 3)) return tmp_root;
	if (len == 3 && !memcmp(n, "dev", 3)) return dev_root;
	if (len == 4 && !memcmp(n, "data", 4)) return data_root; /* the applications' directory: cwd and home */
		if (len == 6 && !memcmp(n, "deploy", 6)) return deploy_root; /* from the application disk */
	if (len == 4 && !memcmp(n, "proc", 4)) return proc_root;
	return NULL;
}
static long vn_lookup(struct vnode *dir, const char *n, int len, bool last, struct vnode **out)
{
	if (!S_ISDIR(dir->mode)) return E(ENOTDIR);
	struct vnode *m = mount_at(dir, n, len);
	if (m) { *out = m; return 0; }
	if (dir->fs == FS_9P) {
		if (dir == vroot && len == 3 && !memcmp(n, "sys", 3)) return E(ENOENT); /* describes the host */
		/* what the container's dynamic linker is to load and where from: here it would bring in parts of another glibc */
		if ((len == 11 && !memcmp(n, "ld.so.cache", 11)) || (len == 13 && !memcmp(n, "ld.so.preload", 13))) return E(ENOENT);
		return p9_lookup(dir, n, len, last, out);
	}
	if (dir->fs == FS_E4) return e4_lookup(dir, n, len, out);
	if (dir->fs == FS_TMP) { struct vnode *v = tmp_lookup(dir, n, len); if (!v) return E(ENOENT); *out = v; return 0; }
	struct vnode *v = dir->dev == DV_ROOT ? dev_lookup(n, len) : NULL;
	if (!v) return E(ENOENT);
	*out = v;
	return 0;
}
static long vn_readlink(struct vnode *v, char *buf, int max)
{
	if (!S_ISLNK(v->mode)) return E(EINVAL);
	if (v->fs == FS_E4) return e4_readlink(v, buf, max);
	if (v->fs == FS_9P) return p9_readlink(v, buf, max);
	int n = MIN((int)strlen(v->target), max);
	memcpy(buf, v->target, n);
	return n;
}

/* ---------------- path walk ---------------- */
#define WALK_FOLLOW 1
#define WALK_PARENT 2 /* the last component may be missing: *out = NULL, *pdir/last describe it */
#define WALK_RAW 4 /* the container's root without what lies over it */
struct walk { char bufa[PATHMAX], bufb[PATHMAX], np[PATHMAX]; struct vnode *stk[64]; int plen[64]; };

/* Resolve `path` (relative to `base`, an absolute resolved path). *np receives the resolved path. */
static long walk_path(const char *base, const char *path, int flags, struct vnode **out, struct vnode **pdir, char *last, char *np_out)
{
	bool raw = flags & WALK_RAW;
	struct walk *w = kmalloc(sizeof *w);
	long rc = 0;
	struct vnode *res = NULL;
	int depth = 0, links = 0;
	if (!path[0]) { rc = E(ENOENT); goto done; }
	char *rest = w->bufa, *spare = w->bufb;
	if (path[0] == '/') { if (strlen(path) >= PATHMAX) { rc = E(ENAMETOOLONG); goto done; } strcpy(rest, path); }
	else {
		size_t bl = strlen(base), pl = strlen(path);
		if (bl + pl + 2 >= PATHMAX) { rc = E(ENAMETOOLONG); goto done; }
		memcpy(rest, base, bl); if (bl != 1) rest[bl++] = '/';
		memcpy(rest + bl, path, pl + 1);
	}
	w->stk[0] = vroot; w->plen[0] = 1; strcpy(w->np, "/");
	const char *p = rest;
	for (;;) {
		while (*p == '/') p++;
		if (!*p) break;
		const char *c = p;
		while (*p && *p != '/') p++;
		int len = p - c;
		if (len > 255) { rc = E(ENAMETOOLONG); goto done; }
		const char *q = p;
		while (*q == '/') q++;
		bool lastc = !*q;
		if (len == 1 && c[0] == '.') continue;
		if (len == 2 && c[0] == '.' && c[1] == '.') {
			if (depth > 0) { depth--; w->np[w->plen[depth]] = 0; }
			continue;
		}
		struct vnode *cur = w->stk[depth], *child = NULL;
		long r = raw && depth == 0 ? p9_lookup(cur, c, len, lastc, &child) : vn_lookup(cur, c, len, lastc, &child);
		if (r < 0) {
			if (r == E(ENOENT) && lastc && (flags & WALK_PARENT)) {
				if (pdir) *pdir = cur;
				if (last) { memcpy(last, c, len); last[len] = 0; }
				res = NULL;
				goto finish;
			}
			rc = r; goto done;
		}
		if (S_ISLNK(child->mode) && (!lastc || (flags & WALK_FOLLOW))) {
			if (++links > 40) { rc = E(ELOOP); goto done; }
			char t[PATHMAX];
			long n = vn_readlink(child, t, PATHMAX - 1);
			if (n < 0) { rc = n; goto done; }
			t[n] = 0;
			size_t rl = strlen(q);
			if (n + 1 + rl + 1 >= PATHMAX) { rc = E(ENAMETOOLONG); goto done; }
			memcpy(spare, t, n); spare[n] = '/'; memcpy(spare + n + 1, q, rl + 1);
			if (t[0] == '/') { depth = 0; w->np[1] = 0; }
			char *tmp = rest; rest = spare; spare = tmp;
			p = rest;
			continue;
		}
		if (depth >= 63) { rc = E(ENAMETOOLONG); goto done; }
		depth++;
		w->stk[depth] = child;
		int l0 = w->plen[depth - 1];
		if (l0 + 1 + len >= PATHMAX) { rc = E(ENAMETOOLONG); goto done; }
		if (l0 != 1) w->np[l0++] = '/';
		memcpy(w->np + l0, c, len); w->np[l0 + len] = 0;
		w->plen[depth] = l0 + len;
		if (lastc && (flags & WALK_PARENT)) {
			if (pdir) *pdir = w->stk[depth - 1];
			if (last) { memcpy(last, c, len); last[len] = 0; }
		}
	}
	res = w->stk[depth];
	if (depth == 0 && (flags & WALK_PARENT)) { if (pdir) *pdir = vroot; if (last) last[0] = 0; }
finish:
	if (np_out) strcpy(np_out, w->np);
	*out = res;
done:
	kfree(w);
	return rc;
}

static void pipe_release(struct vnode *v);
static void inotify_release(struct vnode *v);
static long pipe_read(struct file *f, u8 *dst, u64 len);
static long pipe_write(struct file *f, const u8 *src, u64 len);
static long inotify_read(struct file *f, u8 *dst, u64 len);
/* ---------------- fd table ---------------- */
static struct file *file_new(struct vnode *vn, u32 flags, const char *path)
{
	struct file *f = kzalloc(sizeof *f);
	f->refs = 1; f->vn = vn; f->flags = flags;
	if (path && S_ISDIR(vn->mode)) { f->path = kmalloc(strlen(path) + 1); strcpy(f->path, path); }
	vn->refs++;
	return f;
}
void fs_fput(struct file *f)
{
	if (!f || --f->refs > 0) return;
	struct vnode *v = f->vn;
	v->refs--;
	tmp_release(v);
	if (v->fs == FS_9P && v->refs == 0) p9_close(v);
	if (v->fs == FS_DEV && v->dev == DV_SOCK && v->refs == 0) kfree(v);
	else if (v->fs == FS_DEV && v->dev == DV_PIPE && v->refs == 0) pipe_release(v);
	else if (v->fs == FS_DEV && v->dev == DV_INOTIFY && v->refs == 0) inotify_release(v);
	if (f->path) kfree(f->path);
	kfree(f);
}
struct file *fs_fget(long fd)
{
	if (fd < 0 || fd >= MAXFD || !fdt[fd]) return NULL;
	fdt[fd]->refs++;
	return fdt[fd];
}
static long fd_install(struct file *f, int min, bool cloexec)
{
	for (int i = min; i < MAXFD; i++) if (!fdt[i]) { fdt[i] = f; fdcl[i] = cloexec; return i; }
	fs_fput(f);
	return E(EMFILE);
}
static long fd_close(long fd)
{
	if (fd < 0 || fd >= MAXFD || !fdt[fd]) return E(EBADF);
	struct file *f = fdt[fd];
	fdt[fd] = NULL; fdcl[fd] = 0;
	fs_fput(f);
	return 0;
}
#define GETF(fd) struct file *f = (fd) >= 0 && (fd) < MAXFD ? fdt[fd] : NULL; if (!f) return E(EBADF)

/* the absolute path a relative lookup starts from */
static long base_of(long dfd, const char *path, const char **base)
{
	dfd = (int)dfd; /* the register holds the zero-extended 32-bit value */
	if (path[0] == '/' || dfd == AT_FDCWD) { *base = cwd_path; return 0; }
	if (dfd < 0 || dfd >= MAXFD || !fdt[dfd]) return E(EBADF);
	if (!fdt[dfd]->path) return E(ENOTDIR);
	*base = fdt[dfd]->path;
	return 0;
}
static bool glibc_part(const char *path)
{
	static const char *const own[] = { "ld-linux", "libc.so", "libm.so", "libdl.so", "libpthread.so", "librt.so", "libresolv.so", "libutil.so",
		"libmvec.so", "libanl.so", "libnsl.so", "libnss_", "libthread_db.so", "libBrokenLocale.so" };
	const char *base = path;
	for (const char *p = path; *p; p++) if (*p == '/') base = p + 1;
	for (u32 i = 0; i < ARRAY_SIZE(own); i++) if (!strncmp(base, own[i], strlen(own[i]))) return true;
	return strstr(path, "/glibc-hwcaps/") != NULL;
}
static long lookup_at(long dfd, const char *path, int flags, struct vnode **out, char *np)
{
	const char *base;
	long r = base_of(dfd, path, &base);
	if (r < 0) return r;
	r = walk_path(base, path, flags, out, NULL, NULL, np);
	/* a library that the root image does not have may be one of the container's, but not of its glibc: there can be only one */
	if (r == E(ENOENT) && vroot->fs == FS_9P && !strncmp(path, "/lib", 4) && !glibc_part(path)) r = walk_path(base, path, flags | WALK_RAW, out, NULL, NULL, np);
	return r;
}

/* ---------------- data transfer ---------------- */
static long vn_read(struct vnode *v, void *buf, u64 off, u64 len)
{
	if (S_ISDIR(v->mode)) return E(EISDIR);
	if (v->fs == FS_E4) return e4_read(v, buf, off, len);
	if (v->fs == FS_9P) return p9_read(v, buf, off, len);
	if (v->fs == FS_TMP) return tmp_read(v, buf, off, len);
	switch (v->dev) {
	case DV_ZERO: memset(buf, 0, len); return len;
	case DV_RANDOM: { u8 *p = buf; for (u64 i = 0; i < len; i += 8) { u64 x = rnd64(); memcpy(p + i, &x, MIN(8, len - i)); } return len; }
	case DV_SOCK: return E(ENOSYS);
	default: return 0;
	}
}
static long vn_write(struct vnode *v, const void *buf, u64 off, u64 len)
{
	if (S_ISDIR(v->mode)) return E(EISDIR);
	if (v->fs == FS_E4) return E(EROFS);
	if (v->fs == FS_TMP) return tmp_write(v, buf, off, len);
	if (v->fs == FS_9P) return p9_write(v, buf, off, len);
	if (v->dev == DV_CONSOLE) { console_write(buf, len); return len; }
	if (v->dev == DV_OUT) { vcon_write(v - dv_out, buf, len); return len; }
	if (v->dev == DV_SOCK) return E(ENOSYS);
	return len;
}
long fs_file_pread(struct file *f, void *buf, u64 len, u64 off) { return vn_read(f->vn, buf, off, len); }

static long do_read(long fd, void *buf, u64 len, s64 off /* -1: use the position */)
{
	GETF(fd);
	if ((f->flags & O_ACCMODE) == 1) return E(EBADF);
	f->refs++;
	u64 pos = off >= 0 ? (u64)off : f->pos;
	long r = f->vn->fs == FS_DEV && f->vn->dev == DV_PIPE ? pipe_read(f, buf, len)
	       : f->vn->fs == FS_DEV && f->vn->dev == DV_INOTIFY ? inotify_read(f, buf, len) : vn_read(f->vn, buf, pos, len);
	if (r > 0 && off < 0 && f->vn->fs != FS_DEV) f->pos = pos + r;
	fs_fput(f);
	return r;
}
static long do_write(long fd, const void *buf, u64 len, s64 off)
{
	GETF(fd);
	if ((f->flags & O_ACCMODE) == 0) return E(EBADF);
	f->refs++;
	u64 pos = off >= 0 ? (u64)off : f->pos;
	if (off < 0 && (f->flags & O_APPEND) && (f->vn->fs == FS_TMP || f->vn->fs == FS_9P)) pos = f->vn->size;
	long r = f->vn->fs == FS_DEV && f->vn->dev == DV_PIPE ? pipe_write(f, buf, len) : vn_write(f->vn, buf, pos, len);
	if (r > 0 && off < 0 && f->vn->fs != FS_DEV) f->pos = pos + r;
	fs_fput(f);
	return r;
}
/* File to file only (sockets are Java's). HotSpot merges the segments of a heap dump this way and has no other way to. */
static long do_sendfile(long out, long in, s64 *off, u64 count)
{
	GETF(in);
	if (f->vn->fs == FS_DEV) return E(EINVAL);
	if (off && *off < 0) return E(EINVAL);
	u8 *buf = (u8 *)pmm_alloc();
	long tot = 0, r = 0;
	while ((u64)tot < count) {
		r = do_read(in, buf, MIN(4096UL, count - tot), off ? *off + tot : -1);
		if (r <= 0) break;
		long w = do_write(out, buf, r, -1);
		if (w != r && !off) f->pos -= r - (w > 0 ? w : 0); /* what was not written has not been consumed */
		if (w <= 0) { r = w; break; }
		tot += w;
		if (w < r) break;
	}
	pmm_free((u64)buf);
	if (off) *off += tot;
	return tot ? tot : r;
}
struct iovec { u64 base, len; };
static long do_rwv(bool wr, long fd, const struct iovec *iov, long n, s64 off)
{
	if (n < 0 || n > 1024) return E(EINVAL);
	long tot = 0;
	for (long i = 0; i < n; i++) {
		if (!iov[i].len) continue;
		long r = wr ? do_write(fd, (void *)iov[i].base, iov[i].len, off < 0 ? -1 : off + tot)
			    : do_read(fd, (void *)iov[i].base, iov[i].len, off < 0 ? -1 : off + tot);
		if (r < 0) return tot ? tot : r;
		tot += r;
		if ((u64)r < iov[i].len) break;
	}
	return tot;
}

static long do_lseek(long fd, long off, long whence)
{
	GETF(fd);
	if (f->vn->fs == FS_DEV) return 0;
	s64 np;
	if (whence == 0) np = off;
	else if (whence == 1) np = (s64)f->pos + off;
	else if (whence == 2) np = (s64)f->vn->size + off;
	else if (whence == 3 || whence == 4) { if (off < 0 || (u64)off > f->vn->size) return E(6 /* ENXIO */); np = whence == 3 ? off : (s64)f->vn->size; }
	else return E(EINVAL);
	if (np < 0) return E(EINVAL);
	f->pos = np;
	return np;
}

/* ---------------- stat ---------------- */
struct xstat {
	u64 dev, ino, nlink; u32 mode, uid, gid, pad0; u64 rdev; s64 size, blksize, blocks;
	u64 atime, atime_ns, mtime, mtime_ns, ctime, ctime_ns; s64 unused[3];
};
static u64 vn_blocks(struct vnode *v) { return v->fs == FS_E4 || v->fs == FS_9P ? v->nblocks : (v->size + 511) / 512; }
static u64 vn_dev(struct vnode *v) { return v->fs == FS_E4 ? 0x801 : v->fs == FS_TMP ? 0x802 : v->fs == FS_9P ? 0x803 : 0x5; }
static void fill_stat(struct xstat *x, struct vnode *v)
{
	memset(x, 0, sizeof *x);
	x->dev = vn_dev(v); x->ino = v->ino; x->nlink = v->nlink; x->mode = v->mode; x->uid = v->uid; x->gid = v->gid;
	x->rdev = v->rdev; x->size = v->size; x->blksize = 4096; x->blocks = vn_blocks(v);
	x->atime = v->atime; x->mtime = v->mtime; x->ctime = v->ctime; x->mtime_ns = v->mtime_ns;
}
struct statx_ts { s64 sec; u32 nsec; s32 pad; };
struct xstatx {
	u32 mask, blksize; u64 attributes; u32 nlink, uid, gid; u16 mode, pad; u64 ino, size, blocks, attributes_mask;
	struct statx_ts atime, btime, ctime, mtime;
	u32 rdev_major, rdev_minor, dev_major, dev_minor; u64 spare[14];
};
static void fill_statx(struct xstatx *x, struct vnode *v)
{
	memset(x, 0, sizeof *x);
	x->mask = 0x7ff; x->blksize = 4096; x->nlink = v->nlink; x->uid = v->uid; x->gid = v->gid; x->mode = v->mode;
	x->ino = v->ino; x->size = v->size; x->blocks = vn_blocks(v);
	x->atime.sec = v->atime; x->mtime.sec = v->mtime; x->ctime.sec = v->ctime; x->btime.sec = v->ctime; x->mtime.nsec = v->mtime_ns;
	x->rdev_major = (v->rdev >> 8) & 0xfff; x->rdev_minor = v->rdev & 0xff;
	x->dev_major = 0; x->dev_minor = vn_dev(v);
}
static long stat_target(long dfd, const char *path, long flags, struct vnode **out)
{
	dfd = (int)dfd;
	if (!path[0] && (flags & AT_EMPTY_PATH)) {
		if (dfd == AT_FDCWD) return lookup_at(AT_FDCWD, ".", WALK_FOLLOW, out, NULL);
		GETF(dfd);
		*out = f->vn;
		return 0;
	}
	return lookup_at(dfd, path, (flags & AT_SYMLINK_NOFOLLOW) ? 0 : WALK_FOLLOW, out, NULL);
}

/* ---------------- directories ---------------- */
struct dctx { u8 *buf; u64 cap, used; };
static int emit_dirent(void *c, u64 ino, int dtype, const char *name, int len)
{
	struct dctx *d = c;
	u64 rl = ALIGN_UP(19 + len + 1, 8);
	if (d->used + rl > d->cap) return 1;
	u8 *p = d->buf + d->used;
	memset(p, 0, rl);
	*(u64 *)p = ino; *(s64 *)(p + 8) = d->used + rl; *(u16 *)(p + 16) = rl; p[18] = dtype;
	memcpy(p + 19, name, len);
	d->used += rl;
	return 0;
}
static int vtype_dt(u32 mode)
{
	switch (mode & S_IFMT) { case S_IFDIR: return 4; case S_IFREG: return 8; case S_IFLNK: return 10; case S_IFCHR: return 2; default: return 0; }
}
static long do_getdents(long fd, u8 *buf, u64 cap)
{
	GETF(fd);
	struct vnode *v = f->vn;
	if (!S_ISDIR(v->mode)) return E(ENOTDIR);
	struct dctx d = { buf, cap, 0 };
	f->refs++;
	long r = 0;
	if (v->fs == FS_E4) {
		u64 ck = f->pos;
		r = e4_readdir(v, &ck, emit_dirent, &d);
		if (r == 0 && d.used == 0 && ck < v->size) r = E(EINVAL); /* buffer too small for one entry */
		f->pos = ck;
	} else if (v->fs == FS_9P) {
		u64 ck = f->pos, was = ck;
		r = p9_readdir(v, &ck, emit_dirent, &d);
		if (r == 0 && d.used == 0 && ck != was) r = E(EINVAL);
		f->pos = ck;
	} else {
		u64 idx = 0, want = f->pos;
		bool full = false;
		struct vnode *parent = v->fs == FS_TMP ? (v->tparent ? v->tparent : vroot) : vroot;
		for (int pass = 0; pass < 2 && !full; pass++) {
			if (pass == 0) {
				if (idx++ >= want && emit_dirent(&d, v->ino, 4, ".", 1)) { full = true; idx--; }
				if (!full && idx++ >= want && emit_dirent(&d, parent->ino, 4, "..", 2)) { full = true; idx--; }
			} else if (v->fs == FS_TMP) {
				for (struct tdent *e = v->ents; e && !full; e = e->next)
					if (idx++ >= want && emit_dirent(&d, e->vn->ino, vtype_dt(e->vn->mode), e->name, strlen(e->name))) { full = true; idx--; }
			} else {
				for (int i = 0; i < 5 && !full; i++)
					if (idx++ >= want && emit_dirent(&d, dev_nodes[i]->ino, 2, dev_names[i], strlen(dev_names[i]))) { full = true; idx--; }
			}
		}
		if (full && d.used == 0) r = E(EINVAL);
		f->pos = idx;
	}
	fs_fput(f);
	return r < 0 ? r : (long)d.used;
}

/* ---------------- open and create ---------------- */
static long split_parent(long dfd, const char *path, struct vnode **pdir, char *last, struct vnode **out)
{
	const char *base;
	long r = base_of(dfd, path, &base);
	if (r < 0) return r;
	return walk_path(base, path, WALK_PARENT, out, pdir, last, NULL);
}
static struct vnode *tmp_create(struct vnode *dir, const char *name, u32 mode)
{
	struct vnode *v = tmp_new(mode);
	tmp_link(dir, name, strlen(name), v);
	return v;
}

static long do_open(long dfd, const char *path, long flags, long mode)
{
	struct vnode *v = NULL;
	char np[PATHMAX];
	long r;
	if (flags & O_CREAT) {
		struct vnode *pd = NULL; char last[256];
		const char *base;
		r = base_of(dfd, path, &base);
		if (r < 0) return r;
		r = walk_path(base, path, WALK_PARENT | ((flags & O_NOFOLLOW) ? 0 : WALK_FOLLOW), &v, &pd, last, np);
		if (r < 0) return r;
		if (v) { if (flags & O_EXCL) return E(EEXIST); }
		else {
			if (!pd || !last[0]) return E(EINVAL);
			if (pd->fs == FS_9P) {
				r = p9_create(pd, last, flags & (O_EXCL | O_TRUNC), mode & ~umask_v & 07777, &v);
				if (r < 0) return r;
			} else {
				if (pd->fs != FS_TMP || (pd->vflags & VF_PROC)) return E(EROFS);
				v = tmp_create(pd, last, S_IFREG | (mode & ~umask_v & 07777));
			}
			size_t l = strlen(np);
			if (l + strlen(last) + 2 < PATHMAX) { if (l != 1) np[l++] = '/'; strcpy(np + l, last); }
		}
	} else {
		r = lookup_at(dfd, path, (flags & O_NOFOLLOW) ? 0 : WALK_FOLLOW, &v, np);
		if (r < 0) return r;
	}
	int acc = flags & O_ACCMODE;
	if (S_ISLNK(v->mode)) return E(ELOOP);
	if (v->vflags & VF_PROC) {
		if (acc != 0 || (flags & O_TRUNC)) return E(EACCES);
		proc_refresh(v);
	}
	if ((flags & O_DIRECTORY) && !S_ISDIR(v->mode)) return E(ENOTDIR);
	if (S_ISDIR(v->mode) && acc != 0) return E(EISDIR);
	if (v->fs == FS_E4 && (acc != 0 || (flags & O_TRUNC))) return E(EROFS);
	if ((flags & O_TRUNC) && v->fs == FS_TMP && S_ISREG(v->mode)) tmp_truncate(v, 0);
	struct file *nf = file_new(v, flags & ~(O_CREAT | O_EXCL | O_TRUNC), np);
	if (v->fs == FS_9P) {
		p9_refresh(v, 1000000); /* what others wrote before this open is seen */
		r = p9_open(v, acc);
		if (!r && (flags & O_TRUNC) && S_ISREG(v->mode) && v->size) r = p9_setattr(v, 8, 0, 0, NULL);
		if (r < 0) { fs_fput(nf); return r; }
	}
	return fd_install(nf, 0, flags & O_CLOEXEC);
}

static long do_mkdir(long dfd, const char *path, long mode)
{
	struct vnode *pd = NULL, *ex = NULL; char last[256];
	long r = split_parent(dfd, path, &pd, last, &ex);
	if (r < 0) return r;
	if (ex) return E(EEXIST);
	if (!pd || !last[0]) return E(EINVAL);
	if (pd->fs == FS_9P) return p9_mkdir(pd, last, mode & ~umask_v & 07777);
	if (pd->fs != FS_TMP || (pd->vflags & VF_PROC)) return E(EROFS);
	tmp_create(pd, last, S_IFDIR | (mode & ~umask_v & 07777));
	return 0;
}
static long do_unlink(long dfd, const char *path, bool dir)
{
	struct vnode *pd = NULL, *v = NULL; char last[256];
	long r = split_parent(dfd, path, &pd, last, &v);
	if (r < 0) return r;
	if (!v || !pd) return E(ENOENT);
	if (pd->fs == FS_9P) return v->fs == FS_9P ? p9_unlink(pd, last, dir) : E(16 /* EBUSY */);
	if (pd->fs != FS_TMP || (pd->vflags & VF_PROC)) return E(pd->fs == FS_E4 ? EROFS : EACCES);
	if (dir && !S_ISDIR(v->mode)) return E(ENOTDIR);
	if (!dir && S_ISDIR(v->mode)) return E(EISDIR);
	if (dir && v->ents) return E(ENOTEMPTY);
	tmp_unlink_ent(pd, last, strlen(last));
	return 0;
}
static long do_rename(long odfd, const char *op, long ndfd, const char *np)
{
	struct vnode *opd = NULL, *ov = NULL, *npd = NULL, *nv = NULL; char ol[256], nl[256];
	long r = split_parent(odfd, op, &opd, ol, &ov);
	if (r < 0) return r;
	if (!ov) return E(ENOENT);
	r = split_parent(ndfd, np, &npd, nl, &nv);
	if (r < 0) return r;
	if (opd->fs == FS_9P && npd->fs == FS_9P && ov->fs == FS_9P) return nl[0] ? p9_rename(opd, ol, npd, nl) : E(EINVAL);
	if (opd->fs != FS_TMP || npd->fs != FS_TMP) return E(opd->fs == FS_E4 || npd->fs == FS_E4 ? EROFS : EXDEV);
	if ((opd->vflags | npd->vflags | ov->vflags) & VF_PROC) return E(EACCES);
	if (!nl[0]) return E(EINVAL);
	if (nv == ov) return 0;
	if (nv) { if (S_ISDIR(nv->mode) != S_ISDIR(ov->mode)) return E(S_ISDIR(nv->mode) ? EISDIR : ENOTDIR); if (nv->ents) return E(ENOTEMPTY); tmp_unlink_ent(npd, nl, strlen(nl)); }
	struct vnode *m = tmp_detach(opd, ol, strlen(ol)); /* a move keeps the vnode and its link count */
	tmp_link(npd, nl, strlen(nl), m);
	return 0;
}
static long do_symlink(const char *target, long dfd, const char *path)
{
	struct vnode *pd = NULL, *ex = NULL; char last[256];
	long r = split_parent(dfd, path, &pd, last, &ex);
	if (r < 0) return r;
	if (ex) return E(EEXIST);
	if (pd && pd->fs == FS_9P) return p9_symlink(pd, last, target);
	if (!pd || pd->fs != FS_TMP || (pd->vflags & VF_PROC)) return E(EROFS);
	struct vnode *v = tmp_new(S_IFLNK | 0777);
	v->target = kstrndup(target, strlen(target));
	v->size = strlen(target);
	tmp_link(pd, last, strlen(last), v);
	return 0;
}

/* ---------------- sleep, poll, pipes, inotify ---------------- */
static long do_sleep(const s64 *ts /* sec, nsec; NULL = until a signal */)
{
	u64 f = irq_save();
	long r = 0;
	if (ts) sleep_until(now_ns() + (u64)ts[0] * 1000000000UL + ts[1]);
	else if (block_on_timeout(NULL, 0) == 2) r = E(4 /* EINTR */);
	irq_restore(f);
	return r;
}
#include "events.inc"
#include "dstore.inc"
#include "deploy.inc"

/* ---------------- boot ---------------- */
static void fs_setup_stdio(void)
{
	for (int i = 0; i < 3; i++) {
		struct vnode *v = i == 0 && vcon_up(0) ? &dv_null : i && vcon_up(i - 1) ? &dv_out[i - 1] : &dv_console;
		fdt[i] = file_new(v, i == 0 ? 0 : 1, NULL);
	}
}

/* GSI of virtio-mmio transport 0 when the command line does not say (QEMU microvm: 5; with ACPI + PCIe: 16): jv.virtio_irq_base= */
int virtio_irq_base = 5;
bool data_nvme; /* jv.data=nvme: /data may be on an NVMe disk or partition */
bool app_nvme;  /* jv.app=nvme: so may the application */
bool root_nvme; /* jv.root=nvme: the root is on NVMe even if there are virtio disks (they then belong to Java) */

static bool virtio_probe(u64 base, int gsi, bool have_blk, bool *took_blk)
{
	u32 id = *(volatile u32 *)(base + 8);
	if (id == 9) { p9_init(base, gsi); return have_blk; }
	if (id == 3) { vcon_init(base, gsi); return have_blk; }
	if (id == 5) { extern int balloon_init(u64 base); balloon_init(base); return have_blk; }
	if (id == 1 && (base == java_dev_base || java_dev_base == 1)) { jdev_add(base, gsi); java_dev_base = base; return have_blk; }
	if (id == 2 && !have_blk && !root_nvme && blk_init(base, gsi) == 0) { *took_blk = true; return true; }
	if (id == 2 && (have_blk || root_nvme) && blk_app_probe(base, gsi) == 0) return have_blk; /* the application's */
	if (id == 2 && (have_blk || root_nvme) && blk_data_probe(base, gsi) == 0) return have_blk; /* marked as the /data disk */
	if (id == 2 && (have_blk || root_nvme) && java_dev_base) { jdev_add(base, gsi); }
	return have_blk; /* a further disk belongs to Java (the data store) */
}

void fs_boot(const char *devices)
{
	u64 t0 = now_ns();
	bool have_blk = false, took = false, listed = false;
	deploy_root = tmp_new(S_IFDIR | 0755); deploy_root->refs = 1;
	extern u64 ramroot_size;
	extern void blk_ram_init(void);
	if (ramroot_size) { blk_ram_init(); have_blk = true; listed = true; } /* booted by a loader: no virtio-mmio machine */
	for (const char *p = devices; (p = strstr(p, "virtio_mmio.device=")); p++) {
		const char *c = strchr(p, ':');
		if (!c) break;
		int gsi = strtol(c + 1, NULL, 10);
		const char *at = strchr(p, '@');
		u64 base = at ? (u64)strtol(at + 1, NULL, 16) : 0;
		if (!base) continue;
		listed = true;
		have_blk = virtio_probe(base, gsi, have_blk, &took);
	}
	/* With ACPI the machine does not put virtio_mmio.device= on the command line (the firmware tables describe the devices):
	   probe the transports at their fixed addresses (QEMU microvm: 0xfeb00000 + 0x200 * i, GSI jv.virtio_irq_base + i). */
	if (!listed)
		for (int i = 0; i < 24; i++) {
			u64 base = 0xfeb00000UL + 0x200UL * i;
			if (*(volatile u32 *)base != 0x74726976) continue;
			have_blk = virtio_probe(base, virtio_irq_base + i, have_blk, &took);
		}
	if (!have_blk) { /* no virtio root disk: an NVMe controller on PCIe */
		extern int nvme_init(void);
		int r = nvme_init();
		if (r == 0) have_blk = true;
		else if (root_nvme) panic("jv.root=nvme: no usable NVMe disk (%d)", r);
	}
	if (!have_blk) panic("no root disk (virtio-blk or NVMe)");
	if (e4_mount() < 0) panic("cannot mount the root file system");
	vroot = p9_root() ? p9_root() : e4_root();
	dev_init();
	for (int i = 0; i < 2; i++) {
		dv_out[i].fs = FS_DEV; dv_out[i].dev = DV_OUT; dv_out[i].mode = S_IFCHR | 0620; dv_out[i].ino = 20 + i;
		dv_out[i].nlink = 1; dv_out[i].rdev = 0x0501; dv_out[i].refs = 1;
	}
	data_root = tmp_new(S_IFDIR | 0755); data_root->refs = 1; data_root->tparent = vroot;
	deploy_root->tparent = vroot;
	proc_init();
	proc_root->tparent = vroot;
	if (data_nvme || app_nvme) blk_probe_nvme(data_nvme, app_nvme);
	ds_mount();
	strcpy(cwd_path, p9_root() ? "/" : "/data");
	fs_setup_stdio();
	kprintf("jvmos: native root (ext4 read-only, tmpfs on /tmp and /data) ready in %lu ms\n", (now_ns() - t0) / 1000000);
}

long fs_read_all(const char *path, u8 **buf, size_t *len)
{
	struct vnode *v;
	long r = lookup_at(AT_FDCWD, path, WALK_FOLLOW, &v, NULL);
	if (r < 0) return r;
	if (!S_ISREG(v->mode)) return E(EINVAL);
	if (v->fs == FS_9P && (r = p9_open(v, 0)) < 0) return r;
	u8 *b = kmalloc(v->size + 1);
	r = vn_read(v, b, 0, v->size);
	if (r < 0) { kfree(b); return r; }
	*buf = b; *len = r;
	return 0;
}

/* ---------------- syscalls ---------------- */
static long do_fcntl(long fd, long cmd, long arg)
{
	GETF(fd);
	switch (cmd) {
	case 0: case 1030: { /* F_DUPFD, F_DUPFD_CLOEXEC */
		f->refs++;
		return fd_install(f, arg, cmd == 1030);
	}
	case 1: return fdcl[fd] ? 1 : 0;
	case 2: fdcl[fd] = arg & 1; return 0;
	case 3: return f->flags | 0x8000 /* O_LARGEFILE */;
	case 4: f->flags = (f->flags & ~(O_APPEND | 0x800)) | (arg & (O_APPEND | 0x800)); return 0;
	case 5: case 6: case 7: case 36: case 37: case 38: return 0; /* advisory locks: nobody to conflict with */
	default: return E(EINVAL);
	}
}
static long do_dup3(long a, long b, long flags)
{
	if (a < 0 || a >= MAXFD || !fdt[a]) return E(EBADF);
	if (b < 0 || b >= MAXFD) return E(EBADF);
	if (a == b) return b;
	if (fdt[b]) fd_close(b);
	fdt[a]->refs++;
	fdt[b] = fdt[a]; fdcl[b] = (flags & O_CLOEXEC) != 0;
	return b;
}
static long do_chdir_path(long dfd, const char *path)
{
	struct vnode *v; char np[PATHMAX];
	long r = lookup_at(dfd, path, WALK_FOLLOW, &v, np);
	if (r < 0) return r;
	if (!S_ISDIR(v->mode)) return E(ENOTDIR);
	strcpy(cwd_path, np);
	return 0;
}
long fs_chdir(const char *path) { return do_chdir_path(AT_FDCWD, path); }
static long do_statfs(struct vnode *v, u8 *buf)
{
	memset(buf, 0, 120);
	if (v->fs == FS_9P) {
		u64 bs, n[3];
		long r = p9_statfs(v, &bs, &n[0], &n[1], &n[2]);
		if (r < 0) return r;
		*(u64 *)(buf + 0) = 0x01021997; *(u64 *)(buf + 8) = bs; *(u64 *)(buf + 16) = n[0]; *(u64 *)(buf + 24) = n[1]; *(u64 *)(buf + 32) = n[2];
		*(u64 *)(buf + 56) = 255; *(u64 *)(buf + 64) = bs;
		return 0;
	}
	u64 type = v->fs == FS_E4 ? 0xEF53 : v->fs == FS_TMP ? 0x01021994 : 0x1373;
	*(u64 *)(buf + 0) = type; *(u64 *)(buf + 8) = 4096;
	if (v->fs == FS_TMP) { *(u64 *)(buf + 16) = pmm_total_pages(); *(u64 *)(buf + 24) = pmm_free_pages(); *(u64 *)(buf + 32) = pmm_free_pages(); }
	if (v->fs == FS_TMP && v->pid && ds_on) {
		u64 left = ds_cap > ds_used ? ds_cap - ds_used : 0;
		*(u64 *)(buf + 16) = ds_cap; *(u64 *)(buf + 24) = left; *(u64 *)(buf + 32) = left;
	}
	*(u64 *)(buf + 56) = 255; *(u64 *)(buf + 64) = 4096; *(u64 *)(buf + 72) = v->fs == FS_E4 ? 1 : 0;
	return 0;
}
/* The one network interface, as the Java stack configured it (syscall 1014): what NetworkInterface asks for by ioctl. */
static u32 if_ip, if_mask; /* 0: no IPv4 */
static u64 if_mac;
void fs_set_netif(u32 ip, u32 mask, u64 mac) { if_ip = ip; if_mask = mask; if_mac = mac; }

static void sockaddr_ip(u8 *sa, u32 ip)
{
	memset(sa, 0, 16);
	sa[0] = 2; /* AF_INET */
	sa[4] = ip >> 24; sa[5] = ip >> 16; sa[6] = ip >> 8; sa[7] = ip;
}

#ifndef ENODEV
#define ENODEV 19
#endif
#ifndef EADDRNOTAVAIL
#define EADDRNOTAVAIL 99
#endif
static long if_ioctl(u64 req, u8 *arg)
{
	int n = if_ip || if_ip6[0] ? 2 : 1; /* lo, and eth0 once the stack is up */
	if (req == 0x8912) { /* SIOCGIFCONF: { int len; struct ifreq *req } */
		int len = *(int *)arg;
		u8 *out = *(u8 **)(arg + 8);
		if (!if_ip) n = 1; /* this list is of IPv4 addresses */
		if (!out) { *(int *)arg = n * 40; return 0; }
		int i = 0;
		for (; i < n && (i + 1) * 40 <= len; i++) {
			u8 *r = out + i * 40;
			memset(r, 0, 40);
			strcpy((char *)r, i ? "eth0" : "lo");
			sockaddr_ip(r + 16, i ? if_ip : 0x7f000001);
		}
		*(int *)arg = i * 40;
		return 0;
	}
	if (req == 0x8910) { /* SIOCGIFNAME: index -> name */
		int idx = *(int *)(arg + 16);
		if (idx < 1 || idx > n) return E(ENODEV);
		strcpy((char *)arg, idx == 2 ? "eth0" : "lo");
		return 0;
	}
	bool eth = !strcmp((char *)arg, "eth0") && n == 2;
	if (!eth && strcmp((char *)arg, "lo")) return E(ENODEV);
	u32 ip = eth ? if_ip : 0x7f000001, mask = eth ? if_mask : 0xff000000;
	if (!ip && (req == 0x8915 || req == 0x891b || req == 0x8919 || req == 0x8917)) return E(EADDRNOTAVAIL);
	switch (req) {
	case 0x8913: *(short *)(arg + 16) = eth ? 0x1043 : 0x49; return 0;            /* flags: UP BROADCAST|LOOPBACK RUNNING */
	case 0x8915: sockaddr_ip(arg + 16, ip); return 0;                            /* address */
	case 0x891b: sockaddr_ip(arg + 16, mask); return 0;                          /* netmask */
	case 0x8919: sockaddr_ip(arg + 16, eth ? ip | ~mask : 0); return 0;          /* broadcast */
	case 0x8917: sockaddr_ip(arg + 16, 0); return 0;                             /* point-to-point destination */
	case 0x8921: *(int *)(arg + 16) = eth ? 1500 : 65536; return 0;              /* MTU */
	case 0x8933: *(int *)(arg + 16) = eth ? 2 : 1; return 0;                     /* index */
	case 0x8927: /* hardware address */
		memset(arg + 16, 0, 16);
		*(u16 *)(arg + 16) = eth ? 1 : 772; /* ARPHRD_ETHER, ARPHRD_LOOPBACK */
		for (int i = 0; eth && i < 6; i++) arg[18 + i] = if_mac >> (8 * (5 - i));
		return 0;
	}
	return E(ENOTTY);
}

static long sock_stub(long domain, long type)
{
	if (domain != 2 && domain != 1 && !(domain == 10 && if_ip6[0])) return E(EAFNOSUPPORT); /* IPv4, IPv6 where there is an address, and AF_UNIX stubs: the JDK probes for them; real traffic goes through the Java stack */
	struct vnode *v = kzalloc(sizeof *v);
	v->fs = FS_DEV; v->dev = DV_SOCK; v->mode = S_IFSOCK | 0777; v->ino = next_tino++; v->nlink = 1; v->flags = domain;
	return fd_install(file_new(v, 2 | ((type & 0x800) ? 0x800 : 0), NULL), 0, (type & 0x80000) != 0);
}
static bool is_sock(long fd)
{
	fd = (int)fd;
	if (fd < 0 || fd >= MAXFD || !fdt[fd] || fdt[fd]->vn->fs != FS_DEV) return false;
	return fdt[fd]->vn->dev == DV_SOCK || (fdt[fd]->vn->dev == DV_PIPE && (fdt[fd]->vn->mode & S_IFMT) == S_IFSOCK);
}

long fs_syscall(u64 nr, long a0, long a1, long a2, long a3, long a4, long a5, bool *handled)
{
	*handled = true;
	switch (nr) {
	case 0: return do_read(a0, (void *)a1, a2, -1);
	case 1: return do_write(a0, (void *)a1, a2, -1);
	case 2: return do_open(AT_FDCWD, (void *)a0, a1, a2);
	case 3: return fd_close(a0);
	case 4: case 6: { struct vnode *v; long r = stat_target(AT_FDCWD, (void *)a0, nr == 6 ? AT_SYMLINK_NOFOLLOW : 0, &v); if (r < 0) return r; fill_stat((void *)a1, v); return 0; }
	case 5: { GETF(a0); fill_stat((void *)a1, f->vn); return 0; }
	case 7: return do_ppoll((void *)a0, a1, a2 < 0 ? NULL : (s64[]){ a2 / 1000, (a2 % 1000) * 1000000 });
	case 8: return do_lseek(a0, a1, a2);
	case 16: {
		GETF(a0);
		if (a1 >= 0x8900 && a1 < 0x8a00 && f->vn->fs == FS_DEV && f->vn->dev == DV_SOCK) return if_ioctl(a1, (u8 *)a2);
		if (a1 == 0x541B /* FIONREAD */ && f->vn->fs == FS_DEV && f->vn->dev == DV_PIPE) { *(int *)a2 = ((struct pend *)f->vn->priv)->n; return 0; }
		if (a1 == 0x541B /* FIONREAD */ && S_ISREG(f->vn->mode)) { *(int *)a2 = f->vn->size > f->pos ? f->vn->size - f->pos : 0; return 0; }
		return E(ENOTTY);
	}
	case 17: return do_read(a0, (void *)a1, a2, a3);
	case 18: return do_write(a0, (void *)a1, a2, a3);
	case 19: return do_rwv(false, a0, (void *)a1, a2, -1);
	case 20: return do_rwv(true, a0, (void *)a1, a2, -1);
	case 295: return do_rwv(false, a0, (void *)a1, a2, a3);
	case 296: return do_rwv(true, a0, (void *)a1, a2, a3);
	case 21: case 269: case 439: {
		long dfd = nr == 21 ? AT_FDCWD : a0;
		struct vnode *v; long r = lookup_at(dfd, (void *)(nr == 21 ? a0 : a1), WALK_FOLLOW, &v, NULL);
		if (r < 0) return r;
		if ((nr == 21 ? a1 : a2) & 2 && v->fs == FS_E4) return E(EROFS);
		if (v->fs == FS_9P && proc_uid) { /* the host checks as this user when the file is opened */
			int want = (nr == 21 ? a1 : a2) & 7, bits = (int)v->uid == proc_uid ? v->mode >> 6 : (int)v->gid == proc_gid ? v->mode >> 3 : v->mode;
			if (want & ~bits) return E(EACCES);
		}
		return 0;
	}
	case 22: return make_pair((int *)a0, false, 0);
	case 293: return make_pair((int *)a0, false, a1);
	case 319: { /* memfd_create: a file without a name (ZGC keeps the heap in one) */
		struct vnode *v = tmp_new(S_IFREG | 0600);
		v->unlinked = true; v->nlink = 0;
		return fd_install(file_new(v, 2 /* read and write */, NULL), 0, a1 & 1 /* MFD_CLOEXEC */);
	}
	case 253: return inotify_new(0);
	case 294: return inotify_new(a0);
	case 254: return inotify_add(a0, (void *)a1, a2);
	case 255: return inotify_rm(a0, a1);
	case 23: { /* select: only the "sleep for a while" form is meaningful without pipes and sockets */
		if (a0 > 0) return 0;
		if (!a4) return do_sleep(NULL);
		s64 ts[2] = { ((s64 *)a4)[0], ((s64 *)a4)[1] * 1000 };
		return do_sleep(ts);
	}
	case 32: { GETF(a0); f->refs++; return fd_install(f, 0, false); }
	case 33: return do_dup3(a0, a1, 0);
	case 292: return a0 == a1 ? E(EINVAL) : do_dup3(a0, a1, a2);
	case 40: return do_sendfile(a0, a1, (s64 *)a2, a3);
	case 41: return sock_stub(a0, a1);
	case 42: if (is_sock(a0)) return fdt[a0]->vn->flags == 1 ? E(ENOENT) : E(ENETUNREACH); return E(EBADF);
	case 49: case 50: case 43: case 288: case 51: case 52: case 48: case 44: case 45: case 46: case 47: return is_sock(a0) ? E(ENETUNREACH) : E(EBADF);
	case 53: /* socketpair: the JDK keeps one end as a "pre-close" descriptor, and wakes pollers with another pair */
		if (a0 != 1) return E(EAFNOSUPPORT);
		return make_pair((int *)a3, true, a1);
	case 54: return is_sock(a0) ? 0 : E(EBADF);
	case 55: if (is_sock(a0)) { if (a3) memset((void *)a3, 0, 4); if (a4) *(u32 *)a4 = 4; return 0; } return E(EBADF);
	case 72: return do_fcntl(a0, a1, a2);
	case 73: { GETF(a0); return 0; } /* flock: one process, nothing to exclude (Java file locks use fcntl) */
	case 26: /* msync */
	case 162: return ds_commit();
	case 74: case 75: { GETF(a0); return f->vn->fs == FS_9P ? p9_fsync(f->vn) : f->vn->pid ? ds_commit() : 0; } /* fsync, fdatasync */
	case 76: { struct vnode *v; long r = lookup_at(AT_FDCWD, (void *)a0, WALK_FOLLOW, &v, NULL); if (r < 0) return r; if (v->fs == FS_9P) return p9_setattr(v, 8, 0, a1, NULL); if (v->fs != FS_TMP) return E(EROFS); tmp_truncate(v, a1); return 0; }
	case 77: { GETF(a0); if (f->vn->fs == FS_9P) return p9_setattr(f->vn, 8, 0, a1, NULL); if (f->vn->fs != FS_TMP) return E(f->vn->fs == FS_E4 ? EROFS : EINVAL); tmp_truncate(f->vn, a1); return 0; }
	case 285: { GETF(a0); if (f->vn->fs == FS_9P) { if (a1) return E(95 /* EOPNOTSUPP */); return (u64)(a2 + a3) > f->vn->size ? p9_setattr(f->vn, 8, 0, a2 + a3, NULL) : 0; } if (f->vn->fs == FS_TMP && !a1 && (u64)(a2 + a3) > f->vn->size) tmp_truncate(f->vn, a2 + a3); return 0; }
	case 79: { size_t l = strlen(cwd_path) + 1; if ((size_t)a1 < l) return E(34); memcpy((void *)a0, cwd_path, l); return l; }
	case 80: return do_chdir_path(AT_FDCWD, (void *)a0);
	case 81: { GETF(a0); if (!S_ISDIR(f->vn->mode) || !f->path) return E(ENOTDIR); strcpy(cwd_path, f->path); return 0; }
	case 82: return do_rename(AT_FDCWD, (void *)a0, AT_FDCWD, (void *)a1);
	case 264: case 316: return do_rename(a0, (void *)a1, a2, (void *)a3);
	case 83: return do_mkdir(AT_FDCWD, (void *)a0, a1);
	case 258: return do_mkdir(a0, (void *)a1, a2);
	case 84: return do_unlink(AT_FDCWD, (void *)a0, true);
	case 87: return do_unlink(AT_FDCWD, (void *)a0, false);
	case 263: return do_unlink(a0, (void *)a1, (a2 & AT_REMOVEDIR) != 0);
	case 85: return do_open(AT_FDCWD, (void *)a0, O_CREAT | O_TRUNC | 1, a1);
	case 86: case 265: return E(EXDEV);
	case 88: return do_symlink((void *)a0, AT_FDCWD, (void *)a1);
	case 266: return do_symlink((void *)a0, a1, (void *)a2);
	case 89: case 267: {
		struct vnode *v;
		long dfd = nr == 89 ? AT_FDCWD : a0;
		const char *path = (void *)(nr == 89 ? a0 : a1);
		char *buf = (void *)(nr == 89 ? a1 : a2);
		long sz = nr == 89 ? a2 : a3;
		long r = lookup_at(dfd, path, 0, &v, NULL);
		if (r < 0) return r;
		return vn_readlink(v, buf, sz);
	}
	case 90: case 91: case 268: { /* chmod, fchmod, fchmodat */
		struct vnode *v;
		if (nr == 91) { GETF(a0); v = f->vn; }
		else { long r = lookup_at(nr == 90 ? AT_FDCWD : a0, (void *)(nr == 90 ? a0 : a1), WALK_FOLLOW, &v, NULL); if (r < 0) return r; }
		return v->fs == FS_9P ? p9_setattr(v, 1, (nr == 268 ? a2 : a1) & 07777, 0, NULL) : 0;
	}
	case 280: { /* utimensat */
		struct vnode *v;
		if (!a1) { GETF(a0); v = f->vn; }
		else { long r = lookup_at(a0, (void *)a1, a3 & AT_SYMLINK_NOFOLLOW ? 0 : WALK_FOLLOW, &v, NULL); if (r < 0) return r; }
		if (v->fs != FS_9P) return 0;
		const s64 *ts = (void *)a2;
		u32 mask = 0;
		for (int i = 0; i < 2; i++) if (!ts || ts[2 * i + 1] != 0x3ffffffe /* UTIME_OMIT */) mask |= (16 << i) | (ts && ts[2 * i + 1] != 0x3fffffff /* UTIME_NOW */ ? 128 << i : 0);
		return mask ? p9_setattr(v, mask, 0, 0, ts) : 0;
	}
	case 92: case 93: case 94: case 260: return 0; /* owners (and in memory also modes and times): accepted, not kept */
	case 95: { u32 o = umask_v; umask_v = a0 & 0777; return o; }
	case 137: { struct vnode *v; long r = lookup_at(AT_FDCWD, (void *)a0, WALK_FOLLOW, &v, NULL); return r < 0 ? r : do_statfs(v, (void *)a1); }
	case 138: { GETF(a0); return do_statfs(f->vn, (void *)a1); }
	case 217: return do_getdents(a0, (void *)a1, a2);
	case 257: return do_open(a0, (void *)a1, a2, a3);
	case 262: { struct vnode *v; long r = stat_target(a0, (void *)a1, a3, &v); if (r < 0) return r; fill_stat((void *)a2, v); return 0; }
	case 332: { struct vnode *v; long r = stat_target(a0, (void *)a1, a2, &v); if (r < 0) return r; fill_statx((void *)a4, v); return 0; }
	case 270: { if (a0 > 0) return 0; return do_sleep((const s64 *)a4); }
	case 271: return do_ppoll((void *)a0, a1, a2 ? (const s64 *)a2 : NULL);
	case 213: case 232: case 233: case 281: case 291: case 284: case 290: return E(ENOSYS); /* epoll, eventfd */
	case 436: {
		u32 lo = MAX(a0, 3), hi = MIN((u64)a1, MAXFD - 1);
		for (u32 i = lo; i <= hi; i++) if (fdt[i]) { if (a2 & 4) fdcl[i] = 1; else fd_close(i); }
		return 0;
	}
	default: *handled = false; return 0;
	}
}
