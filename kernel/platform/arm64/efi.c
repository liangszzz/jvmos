/* The kernel as an EFI program: read the command line from the volume it was started from, take over what the firmware knows
 * (ACPI, memory map, clock, random numbers), then leave the firmware. Runs on the firmware's stack and page tables, before
 * the .bss is cleared: what has to last is in "machine", which is initialised data. */
#include "kernel.h"

typedef u64 status;
#define EFIERR(s) ((s) >> 63)
struct guid { u32 a; u16 b, c; u8 d[8]; };
struct memdesc { u32 type, pad; u64 phys, virt, pages, attr; };
struct efitime { u16 year; u8 month, day, hour, minute, second, pad1; u32 ns; short tz; u8 daylight, pad2; };
struct textout { void *reset; status (*output)(struct textout *, const u16 *); };
struct runtime { u8 hdr[24]; status (*get_time)(struct efitime *, void *); };
struct boot {
	u8 hdr[24]; void *tpl[2];
	void *alloc_pages, *free_pages;
	status (*get_memory_map)(u64 *size, void *map, u64 *key, u64 *dsize, u32 *dver);
	status (*alloc_pool)(int type, u64 size, void **buf);
	void *free_pool, *event[6], *proto[3];
	status (*handle_protocol)(void *handle, const struct guid *, void **);
	void *r1[9];
	status (*exit_boot_services)(void *image, u64 key);
	void *r2[10];
	status (*locate_protocol)(const struct guid *, void *, void **);
};
struct cfgtab { struct guid g; void *table; };
struct systab {
	u8 hdr[24]; const u16 *vendor; u32 rev, pad; void *in_h, *in, *out_h; struct textout *out; void *err_h, *err;
	struct runtime *rt; struct boot *bs; u64 ntab; struct cfgtab *tab;
};
_Static_assert(__builtin_offsetof(struct boot, handle_protocol) == 152 && __builtin_offsetof(struct boot, exit_boot_services) == 232 &&
	__builtin_offsetof(struct boot, locate_protocol) == 320 && __builtin_offsetof(struct systab, tab) == 112, "UEFI tables");
struct loaded { u32 rev, pad; void *parent, *st, *device, *path, *r; u32 optsize, pad2; const u16 *options; };
struct file_p {
	u64 rev; status (*open)(struct file_p *, struct file_p **, const u16 *, u64 mode, u64 attr);
	status (*close)(struct file_p *); void *delete_; status (*read)(struct file_p *, u64 *size, void *buf);
};
struct simplefs { u64 rev; status (*open_volume)(struct simplefs *, struct file_p **); };
struct rng { void *info; status (*get)(struct rng *, void *alg, u64 size, u8 *out); };

static struct systab *st;
static void say(const char *s)
{
	u16 b[128]; int n = 0;
	for (; *s && n < 125; s++) { if (*s == '\n') b[n++] = '\r'; b[n++] = *s; }
	b[n] = 0;
	st->out->output(st->out, b);
}

static bool guid_is(const struct guid *g, u32 a, u16 b, u16 c, u8 d0) { return g->a == a && g->b == b && g->c == c && g->d[0] == d0; }

/* \jvmos\cmdline.txt on the volume the program came from; line ends count as blanks, lines that start with # are left out */
static bool read_cmdline(void *image)
{
	const struct guid li = { 0x5b1b31a1, 0x9562, 0x11d2, { 0x8e, 0x3f, 0, 0xa0, 0xc9, 0x69, 0x72, 0x3b } };
	const struct guid sf = { 0x964e5b22, 0x6459, 0x11d2, { 0x8e, 0x39, 0, 0xa0, 0xc9, 0x69, 0x72, 0x3b } };
	struct loaded *l; struct simplefs *fs; struct file_p *root, *f;
	u16 name[32]; const char *n = "\\jvmos\\cmdline.txt"; int i;
	for (i = 0; n[i]; i++) name[i] = n[i];
	name[i] = 0;
	if (EFIERR(st->bs->handle_protocol(image, &li, (void **)&l)) || EFIERR(st->bs->handle_protocol(l->device, &sf, (void **)&fs)) ||
	    EFIERR(fs->open_volume(fs, &root)) || EFIERR(root->open(root, &f, name, 1, 0))) return false;
	u64 len = sizeof machine.cmdline - 1;
	if (EFIERR(f->read(f, &len, machine.cmdline))) return false;
	char *o = machine.cmdline;
	bool start = true, skip = false;
	for (u64 k = 0; k < len; k++) {
		char c = machine.cmdline[k];
		if (c == '\n' || c == '\r') { start = true; skip = false; c = ' '; }
		else if (start) { skip = c == '#'; start = false; }
		if (!skip) *o++ = c;
	}
	*o = 0;
	return true;
}

static void mem_add(u64 base, u64 size)
{
	struct machine *m = &machine;
	for (int i = 0; i < m->nmem; i++) {
		if (m->mem[i].base + m->mem[i].size == base) { m->mem[i].size += size; return; }
		if (base + size == m->mem[i].base) { m->mem[i].base = base; m->mem[i].size += size; return; }
	}
	if (m->nmem < MAX_MEM) { m->mem[m->nmem].base = base; m->mem[m->nmem++].size = size; }
}

static u64 epoch(const struct efitime *t)
{
	u64 y = t->year, mo = t->month, d = t->day;
	if (y < 2020 || mo < 1 || mo > 12) return 0;
	if (mo <= 2) { mo += 12; y--; }
	u64 days = 365 * y + y / 4 - y / 100 + y / 400 + (153 * (mo - 3) + 2) / 5 + d - 1 - 719468;
	s64 s = days * 86400 + t->hour * 3600 + t->minute * 60 + t->second;
	return t->tz != 2047 ? s + t->tz * 60 : s; /* 2047: unspecified, taken as UTC */
}

status efi_main(void *image, struct systab *systab)
{
	struct machine *m = &machine;
	st = systab;
	say("jvmos: started by UEFI\n");
	if (!read_cmdline(image)) { say("jvmos: cannot read \\jvmos\\cmdline.txt\n"); return 1UL << 63 | 14; }
	const u8 *rsdp = NULL;
	for (u64 i = 0; i < st->ntab; i++) if (guid_is(&st->tab[i].g, 0x8868e871, 0xe4f1, 0x11d3, 0xbc)) rsdp = st->tab[i].table;
	if (!acpi_parse(rsdp)) { say("jvmos: no usable ACPI tables (a GICv3 is needed)\n"); return 1UL << 63 | 3; }
	struct efitime t;
	if (!EFIERR(st->rt->get_time(&t, NULL))) { m->wall_sec = epoch(&t); m->wall_count = cycles(); }
	const struct guid rg = { 0x3152bca5, 0xeade, 0x433d, { 0x86, 0x2e, 0xc0, 0x1c, 0xdc, 0x29, 0x1f, 0x44 } };
	struct rng *r;
	if (!EFIERR(st->bs->locate_protocol(&rg, NULL, (void **)&r)) && !EFIERR(r->get(r, NULL, 32, m->seed))) m->seed_len = 32;
	/* the memory map changes with every call into the firmware: ask again if it says that the key is stale */
	u64 cap = 0, key, dsize = 0; u32 dver;
	u8 *map = NULL;
	st->bs->get_memory_map(&cap, NULL, &key, &dsize, &dver);
	cap += 16 * dsize;
	if (EFIERR(st->bs->alloc_pool(2, cap, (void **)&map))) return 1UL << 63 | 9;
	u64 size; status s = 1UL << 63;
	for (int i = 0; i < 4 && EFIERR(s); i++) {
		size = cap;
		if (EFIERR(st->bs->get_memory_map(&size, map, &key, &dsize, &dver))) return 1UL << 63 | 5;
		s = st->bs->exit_boot_services(image, key);
	}
	if (EFIERR(s)) return s;
	/* loader and boot services memory (1-4) is free from now on, like the free memory (7) */
	for (u64 o = 0; o + dsize <= size; o += dsize) {
		struct memdesc *d = (void *)(map + o);
		if ((d->type >= 1 && d->type <= 4) || d->type == 7) mem_add(d->phys, d->pages * 4096);
	}
	m->efi = true;
	return 0;
}
