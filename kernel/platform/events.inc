/* Pipes, socket pairs, inotify and a poll that can block: included by fs.c (it works on its vnodes and fd table).
 * The JDK's WatchService needs all of them: inotify for the events, a socket pair to wake its polling thread. */
#define EAGAIN 11
#define EPIPE 32
#define O_NONBLOCK 0x800
#define S_IFIFO 0010000
#define PIPE_CAP 16384
#define IN_MODIFY 0x2
#define IN_MOVED_FROM 0x40
#define IN_MOVED_TO 0x80
#define IN_CREATE 0x100
#define IN_DELETE 0x200
#define IN_IGNORED 0x8000
#define IN_ISDIR 0x40000000

static struct waitq pollq; /* everybody blocked on a pipe, an event queue or in poll */
static void poll_wake(void) { u64 f = irq_save(); wake_all(&pollq); irq_restore(f); }
/* sleep until something changes; false: a signal arrived */
static bool poll_sleep(u64 deadline)
{
	u64 f = irq_save();
	int why = block_on_timeout(&pollq, deadline);
	irq_restore(f);
	return why != 2;
}

/* ---- pipes and socket pairs: each end has a receive ring and knows its peer ---- */
struct pend { u8 buf[PIPE_CAP]; u32 head, n; struct vnode *peer; bool rd, wr; };

static struct vnode *pend_new(u32 mode, bool rd, bool wr)
{
	struct vnode *v = kzalloc(sizeof *v);
	struct pend *p = kzalloc(sizeof *p);
	p->rd = rd; p->wr = wr;
	v->fs = FS_DEV; v->dev = DV_PIPE; v->mode = mode; v->ino = next_tino++; v->nlink = 1; v->priv = p;
	return v;
}

static long make_pair(int *out, bool sock, u64 flags)
{
	u32 mode = sock ? S_IFSOCK | 0777 : S_IFIFO | 0600;
	struct vnode *a = pend_new(mode, true, sock), *b = pend_new(mode, sock, true);
	((struct pend *)a->priv)->peer = b; ((struct pend *)b->priv)->peer = a;
	u32 fl = flags & O_NONBLOCK;
	long x = fd_install(file_new(a, fl | (sock ? 2 : 0), NULL), 0, flags & O_CLOEXEC);
	long y = x < 0 ? x : fd_install(file_new(b, fl | (sock ? 2 : 1), NULL), 0, flags & O_CLOEXEC);
	if (y < 0) { if (x >= 0) fd_close(x); return y; }
	out[0] = x; out[1] = y;
	return 0;
}

static long pipe_read(struct file *f, u8 *dst, u64 len)
{
	struct pend *p = f->vn->priv;
	if (!len) return 0;
	for (;;) {
		if (p->n) break;
		if (!p->peer) return 0;
		if (f->flags & O_NONBLOCK) return E(EAGAIN);
		if (!poll_sleep(0)) return E(4 /* EINTR */);
	}
	u64 n = MIN(len, (u64)p->n);
	for (u64 i = 0; i < n; i++) dst[i] = p->buf[(p->head + i) % PIPE_CAP];
	p->head = (p->head + n) % PIPE_CAP; p->n -= n;
	poll_wake();
	return n;
}

static long pipe_write(struct file *f, const u8 *src, u64 len)
{
	struct pend *self = f->vn->priv;
	u64 done = 0;
	while (done < len) {
		if (!self->peer) return done ? (long)done : E(EPIPE);
		struct pend *q = self->peer->priv;
		u64 n = MIN(len - done, (u64)(PIPE_CAP - q->n));
		for (u64 i = 0; i < n; i++) q->buf[(q->head + q->n + i) % PIPE_CAP] = src[done + i];
		q->n += n; done += n;
		if (n) poll_wake();
		if (done == len) break;
		if (f->flags & O_NONBLOCK) return done ? (long)done : E(EAGAIN);
		if (!poll_sleep(0)) return done ? (long)done : E(4);
	}
	return done;
}

static void pipe_release(struct vnode *v)
{
	struct pend *p = v->priv;
	if (p->peer) ((struct pend *)p->peer->priv)->peer = NULL;
	kfree(p);
	kfree(v);
	poll_wake();
}

/* ---- inotify ---- */
#define EVQ_CAP 16384
struct watch { int wd; struct vnode *v; u32 mask; struct watch *next; };
struct inotify { struct watch *watches; int next_wd; u32 n, last; u8 q[EVQ_CAP]; struct inotify *next; };
static struct inotify *inotifies;

static void ev_put(struct inotify *in, int wd, u32 mask, const char *name)
{
	u32 nl = name ? (strlen(name) + 16) / 16 * 16 : 0, size = 16 + nl;
	if (in->n && in->n - in->last == size) { /* like Linux, do not queue the same event twice in a row */
		u32 *e = (u32 *)(in->q + in->last);
		if (e[0] == (u32)wd && e[1] == mask && (!name || !memcmp(in->q + in->last + 16, name, strlen(name) + 1))) return;
	}
	if (in->n + size > EVQ_CAP) return;
	u32 *e = (u32 *)(in->q + in->n);
	memset(e, 0, size);
	e[0] = wd; e[1] = mask; e[3] = nl;
	if (name) memcpy(in->q + in->n + 16, name, strlen(name));
	in->last = in->n; in->n += size;
}

static void fs_notify(struct vnode *dir, u32 mask, const char *name, int len)
{
	if (!inotifies) return;
	char nb[256];
	if (len > 255) return;
	memcpy(nb, name, len); nb[len] = 0;
	bool any = false;
	for (struct inotify *in = inotifies; in; in = in->next)
		for (struct watch *w = in->watches; w; w = w->next)
			if (w->v == dir && (w->mask & mask)) { ev_put(in, w->wd, mask, nb); any = true; }
	if (any) poll_wake();
}

static void fs_notify_modify(struct vnode *v)
{
	if (!inotifies) return;
	bool any = false;
	for (struct inotify *in = inotifies; in; in = in->next)
		for (struct watch *w = in->watches; w; w = w->next) {
			if (!(w->mask & IN_MODIFY)) continue;
			if (w->v == v) { ev_put(in, w->wd, IN_MODIFY, NULL); any = true; continue; }
			if (!S_ISDIR(w->v->mode) || w->v->fs != FS_TMP) continue;
			for (struct tdent *e = w->v->ents; e; e = e->next)
				if (e->vn == v) { ev_put(in, w->wd, IN_MODIFY, e->name); any = true; }
		}
	if (any) poll_wake();
}

static long inotify_new(u64 flags)
{
	struct vnode *v = kzalloc(sizeof *v);
	struct inotify *in = kzalloc(sizeof *in);
	in->next_wd = 1; in->next = inotifies; inotifies = in;
	v->fs = FS_DEV; v->dev = DV_INOTIFY; v->mode = S_IFREG | 0600; v->ino = next_tino++; v->priv = in;
	return fd_install(file_new(v, flags & O_NONBLOCK, NULL), 0, flags & O_CLOEXEC);
}

static void watch_free(struct watch *w) { w->v->refs--; tmp_release(w->v); kfree(w); }

static void inotify_release(struct vnode *v)
{
	struct inotify *in = v->priv, **pp = &inotifies;
	while (*pp && *pp != in) pp = &(*pp)->next;
	if (*pp) *pp = in->next;
	for (struct watch *w = in->watches, *nx; w; w = nx) { nx = w->next; watch_free(w); }
	kfree(in);
	kfree(v);
}

static struct inotify *inotify_of(long fd)
{
	if (fd < 0 || fd >= MAXFD || !fdt[fd] || fdt[fd]->vn->fs != FS_DEV || fdt[fd]->vn->dev != DV_INOTIFY) return NULL;
	return fdt[fd]->vn->priv;
}

static long inotify_add(long fd, const char *path, u32 mask)
{
	struct inotify *in = inotify_of(fd);
	if (!in) return E(EINVAL);
	struct vnode *v;
	long r = lookup_at(AT_FDCWD, path, WALK_FOLLOW, &v, NULL);
	if (r < 0) return r;
	if (v->fs == FS_9P) return E(ENOSYS); /* nobody says when the host changes something: better an error than silence */
	for (struct watch *w = in->watches; w; w = w->next)
		if (w->v == v) { w->mask = mask; return w->wd; }
	struct watch *w = kzalloc(sizeof *w);
	w->wd = in->next_wd++; w->v = v; w->mask = mask; v->refs++;
	w->next = in->watches; in->watches = w;
	return w->wd;
}

static long inotify_rm(long fd, int wd)
{
	struct inotify *in = inotify_of(fd);
	if (!in) return E(EINVAL);
	for (struct watch **pp = &in->watches; *pp; pp = &(*pp)->next) {
		struct watch *w = *pp;
		if (w->wd != wd) continue;
		*pp = w->next;
		watch_free(w);
		ev_put(in, wd, IN_IGNORED, NULL);
		poll_wake();
		return 0;
	}
	return E(EINVAL);
}

static long inotify_read(struct file *f, u8 *dst, u64 len)
{
	struct inotify *in = f->vn->priv;
	while (!in->n) {
		if (f->flags & O_NONBLOCK) return E(EAGAIN);
		if (!poll_sleep(0)) return E(4);
	}
	u32 take = 0;
	while (take < in->n) {
		u32 size = 16 + ((u32 *)(in->q + take))[3];
		if (take + size > len) break;
		take += size;
	}
	if (!take) return E(EINVAL);
	memcpy(dst, in->q, take);
	for (u32 i = take; i < in->n; i++) in->q[i - take] = in->q[i];
	in->n -= take;
	in->last = in->last >= take ? in->last - take : 0;
	return take;
}

/* ---- poll ---- */
struct pollfd { int fd; short events, revents; };
static long do_ppoll(struct pollfd *fds, u64 n, const s64 *ts /* sec, nsec; NULL = forever */)
{
	u64 deadline = ts ? now_ns() + (u64)ts[0] * 1000000000UL + ts[1] : 0;
	for (;;) {
		long ready = 0;
		bool waitable = false; /* something that can become ready later */
		for (u64 i = 0; i < n; i++) {
			struct file *f = (fds[i].fd >= 0 && fds[i].fd < MAXFD) ? fdt[fds[i].fd] : NULL;
			if (fds[i].fd < 0) { fds[i].revents = 0; continue; }
			if (!f) { fds[i].revents = 0x20; ready++; continue; }
			struct vnode *v = f->vn;
			if (v->fs == FS_DEV && v->dev == DV_PIPE) {
				struct pend *p = v->priv;
				short r = 0;
				if (p->rd && (p->n || !p->peer)) r |= 0x1;
				if (p->wr && p->peer && ((struct pend *)p->peer->priv)->n < PIPE_CAP) r |= 0x4;
				fds[i].revents = (r & fds[i].events) | (p->peer ? 0 : 0x10);
				waitable = true;
			} else if (v->fs == FS_DEV && v->dev == DV_INOTIFY) {
				fds[i].revents = ((struct inotify *)v->priv)->n ? fds[i].events & 0x1 : 0;
				waitable = true;
			} else
				fds[i].revents = fds[i].events & (0x1 | 0x4); /* regular files and devices are always ready */
			if (fds[i].revents) ready++;
		}
		if (ready) return ready;
		if (ts && ts[0] == 0 && ts[1] == 0) return 0;
		if (!waitable) return n ? 0 : do_sleep(ts);
		if (deadline && now_ns() >= deadline) return 0;
		if (!poll_sleep(deadline)) return E(4);
	}
}
