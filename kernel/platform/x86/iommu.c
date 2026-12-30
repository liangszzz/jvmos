/* IOMMUs: jvmos does not use them (drivers hand devices physical addresses), so one that the firmware left translating has
 * to be switched off, or every DMA is blocked. Found through ACPI: Intel DMAR, AMD IVRS.
 * jv.iommu.test=1 does the opposite first, for the test: it turns the IOMMU on with tables that block everything.
 * jv.iommu=keep then leaves it that way (the test's control). */
#include "kernel.h"

#define MAX_IOMMU 8
static struct { u64 pa; bool amd; } units[MAX_IOMMU];
static int nr_units;

void iommu_add(u64 pa, bool amd)
{
	for (int i = 0; i < nr_units; i++) if (units[i].pa == pa) return;
	if (pa && nr_units < MAX_IOMMU) { units[nr_units].pa = pa; units[nr_units].amd = amd; nr_units++; }
}

/* Intel VT-d registers */
#define GCMD 0x18
#define GSTS 0x1c
#define RTADDR 0x20
#define PMEN 0x64
#define TE (1u << 31)
#define SRTP (1u << 30)
#define IRE (1u << 25)
/* AMD: device table base, control */
#define AMD_DEVTAB 0x00
#define AMD_CTRL 0x18

static inline u32 r32(volatile u8 *r, int o) { return *(volatile u32 *)(r + o); }
static inline void w32(volatile u8 *r, int o, u32 v) { *(volatile u32 *)(r + o) = v; }
static inline u64 r64(volatile u8 *r, int o) { return *(volatile u64 *)(r + o); }
static inline void w64(volatile u8 *r, int o, u64 v) { *(volatile u64 *)(r + o) = v; }

static void wait_sts(volatile u8 *r, u32 bit, bool set)
{
	for (u64 n = 0; !!(r32(r, GSTS) & bit) != set; n++)
		if (n > 10000000UL) panic("IOMMU does not respond (status %x)", r32(r, GSTS));
}
/* the command register holds no state: repeat the persistent bits of the status, plus the change */
static u32 cmd_base(volatile u8 *r) { return r32(r, GSTS) & 0x96ffffffu; }

static void block_everything(volatile u8 *r, bool amd)
{
	if (amd) {
		static u64 devtab[65536 * 4] __attribute__((aligned(4096)));
		for (int i = 0; i < 65536; i++) devtab[4 * i] = 3; /* valid, translation valid, mode 0, no read, no write */
		w64(r, AMD_DEVTAB, (u64)devtab | (sizeof devtab / 4096 - 1));
		w64(r, AMD_CTRL, r64(r, AMD_CTRL) | 1);
	} else {
		w64(r, RTADDR, pmm_alloc_zero()); /* an empty root table */
		w32(r, GCMD, cmd_base(r) | SRTP);
		wait_sts(r, SRTP, true);
		w32(r, GCMD, cmd_base(r) | TE);
		wait_sts(r, TE, true);
	}
}

static const char *switch_off(volatile u8 *r, bool amd)
{
	if (amd) {
		u64 c = r64(r, AMD_CTRL);
		if (!(c & 1)) return "off";
		w64(r, AMD_CTRL, c & ~1UL);
		if (r64(r, AMD_CTRL) & 1) panic("cannot switch the AMD IOMMU off (locked by the firmware?)");
		return "was on, switched off";
	}
	const char *s = "off";
	if (r32(r, PMEN) & (1u << 31)) { /* protected memory regions (pre-boot DMA protection) */
		w32(r, PMEN, 0);
		s = "had protected memory regions, disabled";
	}
	if (r32(r, GSTS) & TE) { w32(r, GCMD, cmd_base(r) & ~TE); wait_sts(r, TE, false); s = "was on, switched off"; }
	if (r32(r, GSTS) & IRE) { w32(r, GCMD, cmd_base(r) & ~IRE); wait_sts(r, IRE, false); s = "was on, switched off"; }
	return s;
}

void iommu_init(bool test, bool keep)
{
	for (int i = 0; i < nr_units; i++) {
		volatile u8 *r = (volatile u8 *)mmio_map(units[i].pa, 0x4000);
		if (test) block_everything(r, units[i].amd);
		kprintf("jvmos: %s IOMMU at %lx: %s\n", units[i].amd ? "AMD" : "Intel", units[i].pa,
			keep ? "left as it is (jv.iommu=keep)" : switch_off(r, units[i].amd));
	}
}
