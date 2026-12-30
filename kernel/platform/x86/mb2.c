/* Multiboot2 entry (GRUB, e.g. on UEFI): turn the boot information into the PVH start info the rest of the kernel reads.
 * Everything is copied into the kernel image here, before the physical memory manager hands out the memory GRUB used.
 * A first module (module2 in grub.cfg) is the root file system image, kept in memory and used as the root disk. */
#include "kernel.h"

struct hvm_start_info {
	u32 magic, version, flags, nr_modules;
	u64 modlist_paddr, cmdline_paddr, rsdp_paddr, memmap_paddr;
	u32 memmap_entries, reserved;
};
struct hvm_memmap_entry { u64 addr, size; u32 type, reserved; };
struct hvm_modlist_entry { u64 paddr, size, cmdline_paddr, reserved; };
struct tag { u32 type, size; };

u32 mb2_boot; /* set by the multiboot2 entry in entry.S */

static struct hvm_start_info si;
static struct hvm_memmap_entry map[256];
static struct hvm_modlist_entry mods[4];
static char line[2048];
static u8 rsdp[64];

void *mb2_start_info(const u8 *info)
{
	u32 total = *(const u32 *)info;
	si.magic = 0x336ec578;
	for (const u8 *p = info + 8; p < info + total;) {
		const struct tag *t = (const void *)p;
		if (t->type == 0) break;
		if (t->type == 1) { /* command line */
			u32 n = MIN(t->size - 8, sizeof line - 1);
			memcpy(line, p + 8, n);
			si.cmdline_paddr = (u64)line;
		} else if (t->type == 3 && si.nr_modules < 4) { /* module */
			struct hvm_modlist_entry *m = &mods[si.nr_modules++];
			m->paddr = *(const u32 *)(p + 8);
			m->size = *(const u32 *)(p + 12) - m->paddr;
		} else if (t->type == 6) { /* memory map: same types as e820 */
			u32 esize = *(const u32 *)(p + 8);
			for (const u8 *e = p + 16; e + esize <= p + t->size && si.memmap_entries < 256; e += esize) {
				struct hvm_memmap_entry *m = &map[si.memmap_entries++];
				m->addr = *(const u64 *)e; m->size = *(const u64 *)(e + 8); m->type = *(const u32 *)(e + 16);
			}
		} else if (t->type == 8 && p[29] == 1) { /* frame buffer, direct RGB */
			extern u64 fb_phys;
			extern u32 fb_pitch, fb_width, fb_height, fb_bpp;
			fb_phys = *(const u64 *)(p + 8); fb_pitch = *(const u32 *)(p + 16);
			fb_width = *(const u32 *)(p + 20); fb_height = *(const u32 *)(p + 24); fb_bpp = p[28];
		} else if ((t->type == 14 || t->type == 15) && !(si.rsdp_paddr && t->type == 14)) { /* ACPI RSDP (15: 2.0+) */
			memcpy(rsdp, p + 8, MIN(t->size - 8, sizeof rsdp));
			si.rsdp_paddr = (u64)rsdp;
		}
		p += (t->size + 7) & ~7u;
	}
	si.modlist_paddr = (u64)mods;
	si.memmap_paddr = (u64)map;
	return &si;
}
