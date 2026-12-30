/* The device tree the machine monitor passes: where the RAM, the GIC, the UART and the virtio transports are. Only what the
 * kernel uses, and only the forms QEMU's "virt" machine writes (two cells for addresses and for sizes). */
#include "kernel.h"

struct machine machine = { .uart = 0x09000000, .psci_smc = false };

static inline u32 be32(const u8 *p) { return (u32)p[0] << 24 | p[1] << 16 | p[2] << 8 | p[3]; }
static inline u64 be64(const u8 *p) { return (u64)be32(p) << 32 | be32(p + 4); }

struct node { const char *name; const u8 *compat, *reg, *irq, *method, *devtype, *ranges, *status; u32 compat_len, reg_len, ranges_len; };

static bool is(const struct node *n, const char *what)
{
	for (u32 i = 0; n->compat && i < n->compat_len; i += strlen((const char *)n->compat + i) + 1)
		if (!strcmp((const char *)n->compat + i, what)) return true;
	return false;
}

static void node_done(const struct node *n, const struct node *parent)
{
	struct machine *m = &machine;
	if (n->status && !strcmp((const char *)n->status, "disabled")) return;
	if (n->devtype && !strcmp((const char *)n->devtype, "memory"))
		for (u32 i = 0; i + 16 <= n->reg_len && m->nmem < MAX_MEM; i += 16) { m->mem[m->nmem].base = be64(n->reg + i); m->mem[m->nmem++].size = be64(n->reg + i + 8); }
	else if (n->devtype && !strcmp((const char *)n->devtype, "cpu") && parent && !strcmp(parent->name, "cpus")) {
		if (n->reg && m->ncpu < 32) m->mpidr[m->ncpu++] = n->reg_len >= 8 ? be64(n->reg) : be32(n->reg);
	} else if (is(n, "arm,gic-v3") && n->reg_len >= 32) { m->gicd = be64(n->reg); m->gicr = be64(n->reg + 16); m->gicr_size = be64(n->reg + 24); }
	else if (is(n, "arm,gic-v3-its") && n->reg) m->its = be64(n->reg);
	else if (is(n, "arm,pl011") && n->reg) m->uart = be64(n->reg);
	else if (is(n, "arm,pl031") && n->reg) m->rtc = be64(n->reg);
	else if (is(n, "arm,psci-1.0") || is(n, "arm,psci-0.2") || is(n, "arm,psci")) m->psci_smc = n->method && !strcmp((const char *)n->method, "smc");
	else if (is(n, "pci-host-ecam-generic") && n->reg) {
		m->ecam = be64(n->reg); m->ecam_size = be64(n->reg + 8);
		for (u32 i = 0; i + 28 <= n->ranges_len; i += 28) /* child (3 cells), parent (2), size (2) */
			if ((be32(n->ranges + i) >> 24 & 3) == 2) { m->pci_mmio = be64(n->ranges + i + 12); m->pci_mmio_size = be64(n->ranges + i + 20); }
	} else if (is(n, "virtio,mmio") && n->reg && n->irq && m->nvmmio < (int)ARRAY_SIZE(m->vmmio)) {
		m->vmmio[m->nvmmio].base = be64(n->reg);
		m->vmmio[m->nvmmio++].intid = be32(n->irq + 4) + (be32(n->irq) ? 16 : 32);
	}
}

static void seed_add(const u8 *p, u32 len)
{
	for (u32 i = 0; i < len && machine.seed_len < sizeof machine.seed; i++) machine.seed[machine.seed_len++] = p[i];
}

bool fdt_parse(const u8 *dtb)
{
	if (!dtb || be32(dtb) != 0xd00dfeed) return false;
	const u8 *p = dtb + be32(dtb + 8);
	const char *strings = (const char *)dtb + be32(dtb + 12);
	static struct node st[16];
	int depth = -1;
	for (;;) {
		u32 tok = be32(p); p += 4;
		if (tok == 1) { /* begin node */
			if (++depth >= (int)ARRAY_SIZE(st)) return false;
			memset(&st[depth], 0, sizeof st[0]);
			st[depth].name = (const char *)p;
			p += ALIGN_UP(strlen((const char *)p) + 1, 4);
		} else if (tok == 2) { /* end node */
			node_done(&st[depth], depth ? &st[depth - 1] : NULL);
			if (--depth < 0) return true;
		} else if (tok == 3) { /* property */
			u32 len = be32(p);
			const char *name = strings + be32(p + 4);
			const u8 *v = p + 8;
			struct node *n = &st[depth];
			if (!strcmp(name, "compatible")) { n->compat = v; n->compat_len = len; }
			else if (!strcmp(name, "reg")) { n->reg = v; n->reg_len = len; }
			else if (!strcmp(name, "interrupts") && len >= 12) n->irq = v;
			else if (!strcmp(name, "method")) n->method = v;
			else if (!strcmp(name, "status")) n->status = v;
			else if (!strcmp(name, "ranges")) { n->ranges = v; n->ranges_len = len; }
			else if (!strcmp(name, "device_type")) n->devtype = v;
			else if (!strcmp(n->name, "chosen")) {
				if (!strcmp(name, "bootargs")) { memcpy(machine.cmdline, v, MIN(len, sizeof machine.cmdline - 1)); }
				else if (!strcmp(name, "linux,initrd-start")) machine.initrd = len == 8 ? be64(v) : be32(v);
				else if (!strcmp(name, "linux,initrd-end")) machine.initrd_end = len == 8 ? be64(v) : be32(v);
				else if (!strcmp(name, "rng-seed") || !strcmp(name, "kaslr-seed")) seed_add(v, len);
			}
			p += 8 + ALIGN_UP(len, 4);
		} else if (tok == 9) return true;
		else if (tok != 4) return false;
	}
}
