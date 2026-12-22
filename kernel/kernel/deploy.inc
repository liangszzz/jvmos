/* The application disk, included by fs.c: a tar archive (ustar) whose first member is "jkern.conf", on a disk or GPT
 * partition of its own (blk.c finds it). It is unpacked into memory under /deploy, so a new version of the application, its
 * configuration or its secrets is a new archive and a restart; the root image stays as it is. */

static struct vnode *deploy_dir(struct vnode *d, const char *name, int len)
{
	struct vnode *v = tmp_lookup(d, name, len);
	if (v) return v;
	v = tmp_new(S_IFDIR | 0755);
	tmp_link(d, name, len, v);
	return v;
}

static u64 tar_number(const u8 *p, int n)
{
	u64 v = 0;
	for (int i = 0; i < n && p[i]; i++) if (p[i] >= '0' && p[i] <= '7') v = v * 8 + (p[i] - '0');
	return v;
}

/* size: bytes of the disk or partition that holds the archive */
void fs_deploy(u64 size)
{
	static u8 h[512], chunk[65536];
	static char path[260];
	u64 off = 0, files = 0, bytes = 0, t0 = now_ns();
	while (off + 512 <= size) {
		if (blk_app_read(off, h, 512)) panic("application disk: read error");
		if (!h[0]) break; /* the end of the archive */
		u32 sum = 0;
		for (int i = 0; i < 512; i++) sum += i >= 148 && i < 156 ? ' ' : h[i];
		if (memcmp(h + 257, "ustar", 5) || sum != tar_number(h + 148, 8)) panic("application disk: not a tar archive at byte %lu (use tar --format=ustar)", off);
		u64 len = tar_number(h + 124, 12);
		int n = 0;
		for (int i = 0; i < 155 && h[345 + i]; i++) path[n++] = h[345 + i];
		if (n) path[n++] = '/';
		for (int i = 0; i < 100 && h[i]; i++) path[n++] = h[i];
		path[n] = 0;
		off += 512;
		if (off + len < off || off + len > size) panic("application disk: %s is cut off", path);
		u8 type = h[156];
		if (type == '0' || type == 0 || type == '5') {
			struct vnode *d = deploy_root;
			char *p = path;
			for (;;) { /* the directories on the way */
				while (*p == '/') p++;
				char *e = p;
				while (*e && *e != '/') e++;
				int l = e - p;
				if ((l == 1 && p[0] == '.') && *e) { p = e; continue; }
				if (l == 2 && p[0] == '.' && p[1] == '.') panic("application disk: '..' in a name");
				if (*e) { d = deploy_dir(d, p, l); if (!S_ISDIR(d->mode)) panic("application disk: %s: not a directory", path); p = e; continue; }
				if (!l || (l == 1 && p[0] == '.')) break;
				if (type == '5') { deploy_dir(d, p, l); break; }
				if (len / 4096 + 16384 > pmm_free_pages()) panic("application disk: %s (%lu MiB) does not fit in memory", path, len >> 20);
				struct vnode *v = tmp_new(S_IFREG | 0444);
				tmp_link(d, p, l, v);
				for (u64 at = 0; at < len;) {
					u64 c = MIN(len - at, sizeof chunk);
					if (blk_app_read(off + at, chunk, c)) panic("application disk: read error");
					if (tmp_write(v, chunk, at, c) != (long)c) panic("application disk: out of memory");
					at += c;
				}
				files++; bytes += len;
				break;
			}
		}
		off += (len + 511) & ~511UL;
	}
	kprintf("jkern: application disk: %lu files, %lu MiB in /deploy, %lu ms\n", files, bytes >> 20, (now_ns() - t0) / 1000000);
}
