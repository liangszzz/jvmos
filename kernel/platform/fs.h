/* Native file system layer: vnodes, the ext4 reader and the syscall-facing VFS. */
#ifndef JV_FS_H
#define JV_FS_H
#include "kernel.h"

enum { FS_E4 = 1, FS_TMP, FS_DEV, FS_9P };
enum { DV_NONE = 0, DV_ROOT, DV_NULL, DV_ZERO, DV_RANDOM, DV_CONSOLE, DV_SOCK, DV_PIPE, DV_INOTIFY, DV_OUT };
#define VF_PROC 1 /* generated, read-only */

#define S_IFMT 0170000
#define S_IFDIR 0040000
#define S_IFCHR 0020000
#define S_IFREG 0100000
#define S_IFLNK 0120000
#define S_ISDIR(m) (((m) & S_IFMT) == S_IFDIR)
#define S_ISREG(m) (((m) & S_IFMT) == S_IFREG)
#define S_ISLNK(m) (((m) & S_IFMT) == S_IFLNK)

struct tdent;
/* a page of a file under /data as the disk layer sees it (dstore.inc) */
struct dpage { u32 loc, crc; u8 flags, pin; u16 ver; }; /* loc: block on the disk, 0 if the page is not there */

struct vnode {
	u8 fs, dev;
	u32 mode, uid, gid, nlink, flags;
	u64 ino, size, nblocks; /* nblocks in 512-byte units */
	s64 atime, mtime, ctime;
	u32 mtime_ns; /* 9p only */
	u32 rdev;
	int refs; /* open files + mounts (tmpfs frees at 0 once unlinked) */
	struct vnode *hnext;
	u8 ib[60]; /* ext4: i_block (extent root or fast symlink target) */
	/* tmpfs */
	u8 **pages; u64 ncap;     /* file data: pages[i] is 4 KiB (NULL = hole) */
	struct tdent *ents;       /* directory entries */
	char *target;             /* symlink */
	struct vnode *tparent;
	bool unlinked;
	u8 vflags;
	int nmaps;                /* shared mappings of a tmpfs file */
	void *priv;               /* pipe end, inotify instance, /proc generator */
	/* persistence (dstore.inc): nodes under /data */
	u64 pid, psize;           /* id in the log (0: not persistent), size last logged */
	struct dpage *dp; u64 *phash; /* per page: where it is on the disk and its state / hash of the logged content (mapped files) */
	struct vnode *cnext, *cprev; /* the nodes that have dp */
	bool chg;                 /* written since the size and time were last logged */
	bool mapped;              /* was mapped shared: stores do not go through write() */};
struct tdent { char *name; struct vnode *vn; struct tdent *next; };

/* blk.c */
int blk_init(u64 base, int gsi);
long blk_read_pages(u64 blk, const u64 *pages, int n);
int blk_data_probe(u64 base, int gsi);
int blk_app_probe(u64 base, int gsi);
long blk_app_read(u64 off, u8 *dst, u64 len);
void blk_probe_nvme(bool want_data, bool want_app);
void fs_deploy(u64 size); /* unpack the application archive into /deploy */
u64 blk_data_blocks(void);
long blk_data_io(bool write, u64 blk, const u64 *pages, int n);
long blk_data_flush(void);
extern volatile u64 blk_sectors, blk_reads, blk_pages;

/* ext4.c */
int e4_mount(void);
struct vnode *e4_vget(u32 ino);
struct vnode *e4_root(void);
long e4_lookup(struct vnode *dir, const char *name, int len, struct vnode **out);
long e4_read(struct vnode *v, void *dst, u64 off, u64 len);
long e4_readlink(struct vnode *v, char *buf, int max);
long e4_readdir(struct vnode *dir, u64 *cookie, int (*emit)(void *ctx, u64 ino, int dtype, const char *name, int len), void *ctx);
void e4_stats(void);

/* p9.c: the file system of the container the machine runs in */
extern int proc_uid, proc_gid;
int p9_init(u64 base, int gsi);
struct vnode *p9_root(void);
long p9_lookup(struct vnode *dir, const char *name, int len, bool last, struct vnode **out);
long p9_refresh(struct vnode *v, u64 max_age);
long p9_open(struct vnode *v, int acc);
void p9_close(struct vnode *v);
long p9_read(struct vnode *v, u8 *dst, u64 off, u64 len);
long p9_write(struct vnode *v, const u8 *src, u64 off, u64 len);
long p9_setattr(struct vnode *v, u32 mask, u32 mode, u64 size, const s64 *times);
long p9_fsync(struct vnode *v);
long p9_statfs(struct vnode *v, u64 *bsize, u64 *blocks, u64 *bfree, u64 *bavail);
long p9_readlink(struct vnode *v, char *buf, int max);
long p9_readdir(struct vnode *v, u64 *cookie, int (*emit)(void *ctx, u64 ino, int dtype, const char *name, int len), void *ctx);
long p9_create(struct vnode *dir, const char *name, u32 flags, u32 mode, struct vnode **out);
long p9_mkdir(struct vnode *dir, const char *name, u32 mode);
long p9_symlink(struct vnode *dir, const char *name, const char *target);
long p9_unlink(struct vnode *dir, const char *name, bool isdir);
long p9_rename(struct vnode *od, const char *on, struct vnode *nd, const char *nn);
void p9_reclaim(u64 need);

/* vcon.c: standard output and standard error, each a virtio console of its own */
int vcon_init(u64 base, int gsi);
bool vcon_up(int i);
void vcon_write(int i, const char *s, u64 n);
void vcon_drain(void);

/* fs.c */
struct file;
void fs_boot(const char *devices);
long fs_read_all(const char *path, u8 **buf, size_t *len);
long fs_syscall(u64 nr, long a0, long a1, long a2, long a3, long a4, long a5, bool *handled);
struct file *fs_fget(long fd);
void fs_fput(struct file *f);
long fs_file_pread(struct file *f, void *buf, u64 len, u64 off);
void fs_data_sync(void); /* commit /data to its disk */
/* shared mappings of tmpfs files (mm.c): the file's own pages are mapped */
bool fs_file_shared(struct file *f);
bool fs_file_no_shared_writes(struct file *f); /* a writable shared mapping would lose what is stored in it */
void fs_file_map(struct file *f, int delta);
u64 fs_file_page(struct file *f, u64 index);

#endif
