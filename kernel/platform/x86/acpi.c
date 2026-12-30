/* The few ACPI tables the kernel needs, instead of addresses written into the code: MCFG (PCI configuration space)
 * and MADT (the local APIC ids of the CPUs). No AML. */
#include "kernel.h"

#define MAX_APICS 256
u32 acpi_apic_ids[MAX_APICS];
int acpi_ncpu;
u64 acpi_ecam;          /* segment 0, bus 0 */
int acpi_ecam_buses;
u32 acpi_pm_port;       /* I/O port of the PM timer */
bool acpi_pm_32bit;

struct sdt { char sig[4]; u32 len; u8 rest[28]; };

static inline u32 le32(const u8 *p) { u32 v; memcpy(&v, p, 4); return v; }
static inline u64 le64(const u8 *p) { u64 v; memcpy(&v, p, 8); return v; }

static const struct sdt *table(u64 pa)
{
	/* firmware tables are in RAM below 4 GiB on PCs; anything else would need a mapping we do not set up */
	return pa && pa < 0xf0000000UL ? (const struct sdt *)pa : NULL;
}

static void madt(const u8 *t, u32 len)
{
	for (u32 o = 44; o + 2 <= len && t[o + 1] >= 2; o += t[o + 1]) {
		u32 id, flags;
		if (t[o] == 0) { id = t[o + 3]; flags = le32(t + o + 4); }        /* processor local APIC */
		else if (t[o] == 9) { id = le32(t + o + 4); flags = le32(t + o + 8); } /* processor local x2APIC */
		else continue;
		if ((flags & 1) && acpi_ncpu < MAX_APICS) acpi_apic_ids[acpi_ncpu++] = id;
	}
}

void acpi_init(const u8 *rsdp)
{
	if (!rsdp || memcmp(rsdp, "RSD PTR ", 8)) return;
	bool xsdt = rsdp[15] >= 2 && le64(rsdp + 24);
	const struct sdt *root = table(xsdt ? le64(rsdp + 24) : le32(rsdp + 16));
	if (!root) return;
	int esize = xsdt ? 8 : 4;
	for (u32 o = 36; o + esize <= root->len; o += esize) {
		const struct sdt *s = table(xsdt ? le64((const u8 *)root + o) : le32((const u8 *)root + o));
		if (!s) continue;
		const u8 *t = (const u8 *)s;
		if (!memcmp(s->sig, "APIC", 4)) madt(t, s->len);
		else if (!memcmp(s->sig, "FACP", 4) && s->len >= 116) { acpi_pm_port = le32(t + 76); acpi_pm_32bit = le32(t + 112) & (1 << 8); }
		else if (!memcmp(s->sig, "DMAR", 4)) /* remapping structures; type 0: a unit, its registers at +8 */
			for (u32 e = 48; e + 16 <= s->len && le32(t + e) >> 16 >= 4; e += le32(t + e) >> 16) {
				if ((le32(t + e) & 0xffff) == 0) iommu_add(le64(t + e + 8), false);
			}
		else if (!memcmp(s->sig, "IVRS", 4)) /* IVHD blocks (types 0x10, 0x11, 0x40): registers at +8 */
			for (u32 e = 48; e + 16 <= s->len && le32(t + e) >> 16 >= 4; e += le32(t + e) >> 16) {
				if (t[e] == 0x10 || t[e] == 0x11 || t[e] == 0x40) iommu_add(le64(t + e + 8), true);
			}
		else if (!memcmp(s->sig, "MCFG", 4))
			for (u32 e = 44; e + 16 <= s->len; e += 16)
				if (!(t[e + 8] | t[e + 9]) && t[e + 10] == 0) { acpi_ecam = le64(t + e); acpi_ecam_buses = t[e + 11] + 1; }
	}
	kprintf("jvmos: acpi: %d cpu(s), PCI configuration space at %lx\n", acpi_ncpu, acpi_ecam);
}
