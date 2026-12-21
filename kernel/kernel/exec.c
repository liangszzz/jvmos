/* start the (single) process: load the ELF interpreter and jump to it in ring 0 */
#include "kernel.h"
#include "lklnr.h"
#include "fs.h"

struct ehdr { u8 ident[16]; u16 type, machine; u32 version; u64 entry, phoff, shoff; u32 flags; u16 ehsize, phentsize, phnum, shentsize, shnum, shstrndx; };
struct phdr { u32 type, flags; u64 offset, vaddr, paddr, filesz, memsz, align; };
#define PT_LOAD 1
#define PT_INTERP 3

long kfile_read_all(const char *path, u8 **buf, size_t *len)
{
	if (nolkl) return fs_read_all(path, buf, len);
	long fd = lkl_sys(LNR_openat, -100, (long)path, 0, 0, 0, 0);
	if (fd < 0) return fd;
	size_t cap = 1 << 20, n = 0;
	u8 *b = kmalloc(cap);
	for (;;) {
		if (n == cap) { u8 *nb = kmalloc(cap * 2); memcpy(nb, b, n); kfree(b); b = nb; cap *= 2; }
		long r = lkl_sys(LNR_read, fd, (long)(b + n), cap - n, 0, 0, 0);
		if (r < 0) { kfree(b); lkl_sys(LNR_close, fd, 0, 0, 0, 0, 0); return r; }
		if (r == 0) break;
		n += r;
	}
	lkl_sys(LNR_close, fd, 0, 0, 0, 0, 0);
	*buf = b; *len = n;
	return 0;
}

static u64 load_elf(const char *path, struct ehdr *out_eh, u64 *phdr_addr)
{
	u8 *img; size_t len;
	long r = kfile_read_all(path, &img, &len);
	if (r < 0) panic("exec: cannot read %s: %ld", path, r);
	struct ehdr *eh = (void *)img;
	if (memcmp(eh->ident, "\177ELF", 4) || eh->machine != 62) panic("exec: %s is not an x86_64 ELF", path);
	struct phdr *ph = (void *)(img + eh->phoff);
	u64 lo = ~0UL, hi = 0;
	for (int i = 0; i < eh->phnum; i++) {
		if (ph[i].type != PT_LOAD) continue;
		lo = MIN(lo, ALIGN_DOWN(ph[i].vaddr, PAGE_SIZE));
		hi = MAX(hi, ALIGN_UP(ph[i].vaddr + ph[i].memsz, PAGE_SIZE));
	}
	u64 bias = 0;
	if (eh->type == 3 /* ET_DYN */) {
		long base = sys_mmap(0, hi - lo, 3, 0x22, -1, 0);
		if (base < 0) panic("exec: mmap");
		bias = base - lo;
	} else {
		if (sys_mmap(lo, hi - lo, 3, 0x32, -1, 0) < 0) panic("exec: mmap fixed");
	}
	for (int i = 0; i < eh->phnum; i++) {
		if (ph[i].type != PT_LOAD) continue;
		memcpy((void *)(bias + ph[i].vaddr), img + ph[i].offset, ph[i].filesz);
	}
	for (int i = 0; i < eh->phnum; i++) {
		if (ph[i].type != PT_LOAD) continue;
		u64 s = ALIGN_DOWN(bias + ph[i].vaddr, PAGE_SIZE), e = ALIGN_UP(bias + ph[i].vaddr + ph[i].memsz, PAGE_SIZE);
		int prot = ((ph[i].flags & 4) ? 1 : 0) | ((ph[i].flags & 2) ? 2 : 0) | ((ph[i].flags & 1) ? 4 : 0);
		sys_mprotect(s, e - s, prot);
	}
	*out_eh = *eh;
	*phdr_addr = bias + lo + eh->phoff; /* phdrs live in the first segment */
	out_eh->entry = bias + eh->entry;
	kfree(img);
	return bias;
}

static u64 push_str(u64 *sp, const char *s)
{
	size_t n = strlen(s) + 1;
	*sp -= n;
	memcpy((void *)*sp, s, n);
	return *sp;
}

void exec_start(int argc, char **argv, int envc, char **envp)
{
	struct ehdr eh; u64 phdr;
	load_elf(argv[0], &eh, &phdr);
	/* stack */
	u64 ssize = 8UL << 20;
	long st = sys_mmap(USER_STACK_TOP - ssize, ssize, 3, 0x32 | 0x20000, -1, 0);
	if (st < 0) panic("exec: stack");
	u64 sp = USER_STACK_TOP;
	u64 aargv[64], aenvp[64];
	for (int i = 0; i < argc; i++) aargv[i] = push_str(&sp, argv[i]);
	for (int i = 0; i < envc; i++) aenvp[i] = push_str(&sp, envp[i]);
	u64 plat = push_str(&sp, "x86_64");
	u64 execfn = aargv[0];
	sp -= 16;
	u64 rnd = sp;
	for (int i = 0; i < 16; i++) ((u8 *)rnd)[i] = rdtsc() >> (i % 8);
	sp = ALIGN_DOWN(sp, 16);
	u32 a, b, c, d;
	cpuid(1, 0, &a, &b, &c, &d);
	u64 aux[][2] = {
		{ 3, phdr }, { 4, 56 }, { 5, eh.phnum }, { 6, PAGE_SIZE }, { 7, 0 }, { 8, 0 }, { 9, eh.entry },
		{ 11, 0 }, { 12, 0 }, { 13, 0 }, { 14, 0 }, { 15, plat }, { 16, d }, { 17, 100 }, { 23, 0 },
		{ 25, rnd }, { 26, 0 }, { 31, execfn }, { 51, xsave_size + 1024 }, { 0, 0 },
	};
	size_t words = 1 + argc + 1 + envc + 1 + ARRAY_SIZE(aux) * 2;
	sp -= words * 8;
	sp = ALIGN_DOWN(sp, 16);
	u64 *p = (u64 *)sp;
	*p++ = argc;
	for (int i = 0; i < argc; i++) *p++ = aargv[i];
	*p++ = 0;
	for (int i = 0; i < envc; i++) *p++ = aenvp[i];
	*p++ = 0;
	for (size_t i = 0; i < ARRAY_SIZE(aux); i++) { *p++ = aux[i][0]; *p++ = aux[i][1]; }

	struct regs fr;
	memset(&fr, 0, sizeof fr);
	fr.rip = eh.entry; fr.rsp = sp; fr.cs = 0x08; fr.ss = 0x10; fr.rflags = 0x202;
	struct thread *t = thread_create_user(&fr, 0);
	strcpy(t->comm, "main");
	t->tid = 1; /* pid == tid of the main thread */
	kprintf("jkern: exec %s (entry %lx, sp %lx) as tid %d\n", argv[0], eh.entry, sp, t->tid);
	u64 f = irq_save();
	wake(t, 0);
	irq_restore(f);
}
