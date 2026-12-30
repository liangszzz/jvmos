/* PCI(e) for the platform layer, just enough to find the NVMe controller the root file system is on: ECAM access, bus
 * enumeration through bridges, BAR assignment and MSI-X.
 * Without firmware (direct boot) BARs of every function on bus 0 are assigned here, so that the Java PCI code finds
 * them assigned and the two allocators cannot collide. With firmware it has configured bridges and BARs: nothing is touched
 * until a driver asks for a function. */
#include "kernel.h"
#include "pci.h"

u64 pci_ecam = 0xe0000000UL;                        /* physical; ACPI MCFG replaces the QEMU microvm value */
static u64 ecam_va;
int pci_buses = 1;
extern u32 mb2_boot; /* booted by GRUB: firmware has set the machine up */
u64 pci_mmio_next = 0xc0000000UL, pci_mmio_end = 0xe0000000UL; /* room for BARs that no firmware has assigned */
static struct pcidev devs[64];
static int nr_devs, scanned;

static inline volatile u32 *cfg(int bus, int dev, int fn, int off) { return (volatile u32 *)(ecam_va + ((u64)bus << 20) + (dev << 15) + (fn << 12) + off); }
u32 pci_read(struct pcidev *d, int off) { return *cfg(d->bus, d->dev, d->fn, off); }
void pci_write(struct pcidev *d, int off, u32 v) { *cfg(d->bus, d->dev, d->fn, off) = v; }

static void assign_bars(struct pcidev *d)
{
	u32 cmd = pci_read(d, 4) & 0xffff;
	pci_write(d, 4, cmd & ~7u); /* decoding off while probing */
	for (int i = 0; i < 6; i++) {
		int off = 0x10 + 4 * i;
		u32 old = pci_read(d, off);
		if (old & 1) continue; /* I/O BAR */
		bool is64 = ((old >> 1) & 3) == 2;
		u32 oldhi = is64 ? pci_read(d, off + 4) : 0;
		pci_write(d, off, ~0u);
		u64 mask = pci_read(d, off) & ~0xfu, hi = 0xffffffffu;
		if (is64) { pci_write(d, off + 4, ~0u); hi = pci_read(d, off + 4); pci_write(d, off + 4, oldhi); }
		u64 size = (!mask && (!is64 || !hi)) ? 0 : ~(((is64 ? hi : 0xffffffffUL) << 32) | mask) + 1;
		if (!size) { pci_write(d, off, old); i += is64; continue; }
		u64 cur = ((u64)oldhi << 32) | (old & ~0xfu);
		if (!cur && d->bus) { i += is64; continue; } /* behind a bridge only the firmware can have made room */
		if (!cur) {
			pci_mmio_next = ALIGN_UP(pci_mmio_next, size);
			if (pci_mmio_next + size > pci_mmio_end) panic("PCI memory window exhausted");
			cur = pci_mmio_next; pci_mmio_next += size;
		}
		pci_write(d, off, (u32)cur | (old & 0xf));
		if (is64) pci_write(d, off + 4, (u32)(cur >> 32));
		d->bar[i] = mmio_map(cur, size);
		i += is64;
	}
	pci_write(d, 4, cmd | 6); /* memory space, bus master */
	for (struct pcidev *b = d->bridge; b; b = b->bridge) /* DMA and MSIs have to get through the bridges */
		pci_write(b, 4, (pci_read(b, 4) & 0xffff) | 6);
}

static void scan_bus(int bus, struct pcidev *bridge)
{
	for (int dev = 0; dev < 32; dev++) {
		u32 id = *cfg(bus, dev, 0, 0);
		if ((id & 0xffff) == 0xffff || !id) continue;
		int nfn = (*cfg(bus, dev, 0, 0x0c) >> 16) & 0x80 ? 8 : 1;
		for (int fn = 0; fn < nfn && nr_devs < 64; fn++) {
			if ((*cfg(bus, dev, fn, 0) & 0xffff) == 0xffff) continue;
			struct pcidev *d = &devs[nr_devs++];
			d->bus = bus; d->dev = dev; d->fn = fn; d->bridge = bridge;
			d->cls = *cfg(bus, dev, fn, 8) >> 8;
			if (((*cfg(bus, dev, fn, 0x0c) >> 16) & 0x7f) == 1) { /* PCI-PCI bridge: what is behind it */
				int sec = (*cfg(bus, dev, fn, 0x18) >> 8) & 0xff;
				if (sec > bus && sec < pci_buses) scan_bus(sec, d);
			} else if (!mb2_boot)
				assign_bars(d);
		}
	}
}

static void scan(void)
{
	scanned = 1;
	ecam_va = mmio_map(pci_ecam, (u64)pci_buses << 20);
	scan_bus(0, NULL);
}

struct pcidev *pci_find(u32 cls, int skip)
{
	if (!scanned) scan();
	for (int i = 0; i < nr_devs; i++)
		if (devs[i].cls == cls && !skip--) {
			if (mb2_boot) assign_bars(&devs[i]);
			return &devs[i];
		}
	return NULL;
}

/* Make MSI-X entry 0 of d write `data` to `addr`. Returns 0, or -1 if the function has no MSI-X. */
int pci_msix(struct pcidev *d, u64 addr, u32 data)
{
	if (!(pci_read(d, 4) & 0x00100000)) return -1;
	int p = pci_read(d, 0x34) & 0xfc;
	for (int guard = 0; p && guard < 48; guard++) {
		u32 h = pci_read(d, p);
		if ((h & 0xff) == 0x11) {
			u32 tab = pci_read(d, p + 4);
			if (!d->bar[tab & 7]) return -1;
			volatile u32 *t = (volatile u32 *)(d->bar[tab & 7] + (tab & ~7u));
			u32 mc = h >> 16;
			pci_write(d, p, (h & 0xffff) | ((mc | 0xc000) << 16)); /* enabled, function masked */
			t[0] = addr; t[1] = addr >> 32; t[2] = data; t[3] = 0;
			pci_write(d, p, (h & 0xffff) | (((mc | 0x8000) & ~0x4000u) << 16));
			pci_write(d, 4, (pci_read(d, 4) & 0xffff) | (1 << 10)); /* INTx off */
			return 0;
		}
		p = (h >> 8) & 0xfc;
	}
	return -1;
}
