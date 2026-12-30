/* ACPI tables, read while the firmware's memory map is still in force (efi.c): GIC, CPUs, PCI configuration space, console,
 * how to call PSCI. No AML: devices are found on PCI. */
#include "kernel.h"

static inline u32 le32(const u8 *p) { return p[0] | p[1] << 8 | p[2] << 16 | (u32)p[3] << 24; }
static inline u64 le64(const u8 *p) { return le32(p) | (u64)le32(p + 4) << 32; }

static void madt(const u8 *t, u32 len)
{
	struct machine *m = &machine;
	for (u32 o = 44; o + 2 <= len && t[o + 1] >= 2; o += t[o + 1]) {
		const u8 *e = t + o;
		if (e[0] == 0x0b && e[1] >= 76) { /* CPU interface: flags bit 0 = enabled */
			if ((le32(e + 12) & 1) && m->ncpu < 32) m->mpidr[m->ncpu++] = le64(e + 68);
		} else if (e[0] == 0x0c) m->gicd = le64(e + 8);
		else if (e[0] == 0x0e && !m->gicr) { m->gicr = le64(e + 4); m->gicr_size = le32(e + 12); }
		else if (e[0] == 0x0f && !m->its) m->its = le64(e + 8);
	}
}

bool acpi_parse(const u8 *rsdp)
{
	struct machine *m = &machine;
	if (!rsdp || memcmp(rsdp, "RSD PTR ", 8) || rsdp[15] < 2) return false;
	const u8 *x = (const u8 *)le64(rsdp + 24);
	if (!x || memcmp(x, "XSDT", 4)) return false;
	for (u32 o = 36; o + 8 <= le32(x + 4); o += 8) {
		const u8 *t = (const u8 *)le64(x + o);
		if (!t) continue;
		u32 len = le32(t + 4);
		if (!memcmp(t, "APIC", 4)) madt(t, len);
		else if (!memcmp(t, "FACP", 4) && len >= 131) m->psci_smc = !(le32(t + 128) >> 8 & 2); /* ARM boot flags at 129; bit 1: hvc */
		else if (!memcmp(t, "SPCR", 4) && len >= 52 && t[40] == 0 && (t[36] == 3 || t[36] == 0x0e)) m->uart = le64(t + 44); /* PL011, SBSA */
		else if (!memcmp(t, "MCFG", 4))
			for (u32 e = 44; e + 16 <= len; e += 16)
				if (!(t[e + 8] | t[e + 9]) && t[e + 10] == 0) { m->ecam = le64(t + e); m->ecam_size = (u64)(t[e + 11] + 1) << 20; }
	}
	return m->gicd && m->gicr && m->ncpu;
}
