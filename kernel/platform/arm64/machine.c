/* arm64: start information from the device tree, serial console (PL011), power-off (PSCI), memory map, random numbers,
 * CPU features, new threads' stacks. */
#include "kernel.h"
#include "startinfo.h"

/* ---- boot information ---- */
static struct hvm_start_info si;
static struct hvm_memmap_entry map[MAX_MEM];
static struct hvm_modlist_entry mod;

void *arch_start_info(void *dtb)
{
	if (!machine.efi && !fdt_parse(dtb)) panic("no device tree (x0 = %p)", dtb);
	if (!machine.gicd || !machine.gicr) panic("no GICv3: start QEMU with -machine virt,gic-version=3");
	si.magic = START_MAGIC;
	si.cmdline_paddr = (u64)machine.cmdline;
	for (int i = 0; i < machine.nmem; i++) map[i] = (struct hvm_memmap_entry){ machine.mem[i].base, machine.mem[i].size, 1, 0 };
	si.memmap_paddr = (u64)map; si.memmap_entries = machine.nmem;
	if (machine.initrd && machine.initrd_end > machine.initrd) {
		mod.paddr = machine.initrd; mod.size = machine.initrd_end - machine.initrd;
		si.modlist_paddr = (u64)&mod; si.nr_modules = 1;
	}
	return &si;
}

u32 mb2_boot; /* pci.c: 1 = firmware has assigned the BARs */
static u64 uart = 0x09000000;
static bool semihosting; /* jv.semihosting=1: QEMU's software emulation takes the exit code this way */
void arch_firmware(void *start_info, const char *cmdline)
{
	(void)start_info;
	mb2_boot = machine.efi;
	if (machine.uart != uart) uart = dev_map(machine.uart, 0x1000); /* until here: where "virt" machines have it */
	extern u64 pci_ecam;
	extern int pci_buses;
	extern u64 pci_mmio_next, pci_mmio_end;
	if (machine.pci_mmio) { pci_mmio_next = machine.pci_mmio; pci_mmio_end = machine.pci_mmio + machine.pci_mmio_size; }
	pci_ecam = machine.ecam; pci_buses = MIN(machine.ecam_size >> 20, 256UL);
	semihosting = strstr(cmdline, "jv.semihosting=1") != NULL;
}
int arch_cpu_count(void) { return machine.ncpu ? machine.ncpu : 1; }

/* "virtio_mmio.device=<size>@<base>:<interrupt>" for every transport that has a device. From the last to the first: QEMU gives
   the first -device the highest address, and the first disk is the root. */
void arch_devices(char *list, size_t size)
{
	for (int i = machine.nvmmio - 1; i >= 0; i--) {
		u64 r = machine.vmmio[i].base;
		if (*(volatile u32 *)r != 0x74726976 || !*(volatile u32 *)(r + 8)) continue;
		size_t l = strlen(list);
		snprintf(list + l, size - l, "virtio_mmio.device=0x200@0x%lx:%d ", r, machine.vmmio[i].intid);
	}
}

/* ---- memory map ---- */
/* The boot code maps the GiB the kernel is in; add the rest of the RAM, virtual = physical: whole GiB as blocks, the edges in 2 MiB pieces
   (what lies beside RAM may be devices, which a cacheable mapping would let the CPU touch). */
u64 arch_map_ram(u64 ram_end)
{
	extern u64 boot_l1[];
	static u64 l2[32][512] __attribute__((aligned(4096)));
	int used = 0;
	for (int i = 0; i < machine.nmem; i++) {
		u64 s = ALIGN_DOWN(machine.mem[i].base, 1UL << 21), e = MIN(ALIGN_UP(machine.mem[i].base + machine.mem[i].size, 1UL << 21), ram_end);
		for (u64 a = s; a < e;) {
			u64 g = a >> 30, ge = (g + 1) << 30;
			if (pte_block(boot_l1[g])) { a = ge; continue; } /* the kernel's own */
			if (!(a & ((1UL << 30) - 1)) && e >= ge && !boot_l1[g]) { pte_set(&boot_l1[g], a | PTE_BLOCK_RAM); a = ge; continue; }
			if (!boot_l1[g]) {
				if (used == ARRAY_SIZE(l2)) return a;
				pte_set(&boot_l1[g], (u64)l2[used++] | PTE_TABLE);
			}
			u64 *t = (u64 *)(boot_l1[g] & PTE_ADDR);
			if (!(t[a >> 21 & 511] & 1)) pte_set(&t[a >> 21 & 511], a | PTE_BLOCK_RAM);
			a += 1UL << 21;
		}
	}
	return ram_end;
}
void mm_guard_null(void) {} /* nothing is mapped below 0x08000000 */

u64 dev_map(u64 pa, u64 size) { return pa >= 0x08000000UL && pa + size <= 0x10000000UL ? pa : mmio_map(pa, size); }

bool arch_mmio_ok(u64 pa, u64 size)
{
	if (pa + size < pa) return false;
	for (int i = 0; i < machine.nmem; i++)
		if (pa < machine.mem[i].base + machine.mem[i].size && machine.mem[i].base < pa + size) return false;
	return true;
}
long arch_msi_alloc(int bdf, int *vec, u64 *addr, u64 *data)
{
	return its_alloc(bdf, vec, addr, data);
}

void icache_sync(u64 addr, u64 len)
{
	u64 ctr = sysreg_read(ctr_el0), dl = 4UL << (ctr >> 16 & 15), il = 4UL << (ctr & 15);
	for (u64 a = ALIGN_DOWN(addr, dl); a < addr + len; a += dl) __asm__ volatile("dc cvau, %0" :: "r"(a));
	dsb(ish);
	if ((ctr >> 14 & 3) == 3) /* PIPT: by address reaches every alias */
		for (u64 a = ALIGN_DOWN(addr, il); a < addr + len; a += il) __asm__ volatile("ic ivau, %0" :: "r"(a));
	else __asm__ volatile("ic ialluis");
	dsb(ish); isb();
}

/* ---- serial console ---- */
static inline volatile u32 *ur(int off) { return (volatile u32 *)(uart + off); }
void serial_init(void)
{
	*ur(0x30) = 0;
	*ur(0x38) = 0;           /* no interrupts */
	*ur(0x2c) = 0x70;        /* 8 bits, FIFO; the speed stays as the firmware set it */
	*ur(0x30) = 0x301;       /* on, transmit, receive */
}
void serial_putc(char c)
{
	while (*ur(0x18) & 0x20) cpu_relax();
	*ur(0) = (u8)c;
}
int serial_getc(void) { return *ur(0x18) & 0x10 ? -1 : (int)(*ur(0) & 0xff); }

/* ---- power ---- */
long psci(u64 fn, u64 a, u64 b, u64 c)
{
	register u64 x0 __asm__("x0") = fn;
	register u64 x1 __asm__("x1") = a;
	register u64 x2 __asm__("x2") = b;
	register u64 x3 __asm__("x3") = c;
#define CLOBBER "x4", "x5", "x6", "x7", "x8", "x9", "x10", "x11", "x12", "x13", "x14", "x15", "x16", "x17", "memory"
	if (machine.psci_smc) __asm__ volatile("smc #0" : "+r"(x0), "+r"(x1), "+r"(x2), "+r"(x3) :: CLOBBER);
	else __asm__ volatile("hvc #0" : "+r"(x0), "+r"(x1), "+r"(x2), "+r"(x3) :: CLOBBER);
	return x0;
}
void machine_restart(void) { psci(0x84000009, 0, 0, 0); }
void machine_off(int code)
{
	if (semihosting) {
		u64 block[2] = { 0x20026 /* ADP_Stopped_ApplicationExit */, (u8)code };
		register u64 x0 __asm__("x0") = 0x18; /* SYS_EXIT */
		register u64 x1 __asm__("x1") = (u64)block;
		__asm__ volatile("hlt #0xf000" : "+r"(x0) : "r"(x1) : "memory");
	}
	psci(0x84000008, 0, 0, 0);
	kprintf("jvmos: halted, the machine can be switched off\n");
	for (;;) { cli(); cpu_halt(); }
}

/* ---- random numbers ----
   Few processors have an instruction for them (RNDR came with ARMv8.5). ChaCha20 seeded with what the machine monitor put into
   the device tree (rng-seed: from the host's generator); every block gives the next key first, so that a leak of the state
   does not reveal earlier output. */
static u32 key[8], pool[16];
static int have;
static bool seeded;
#define ROL(x, n) ((x) << (n) | (x) >> (32 - (n)))
#define QR(a, b, c, d) (a += b, d = ROL(d ^ a, 16), c += d, b = ROL(b ^ c, 12), a += b, d = ROL(d ^ a, 8), c += d, b = ROL(b ^ c, 7))
static void chacha_block(u64 nonce)
{
	u32 s[16] = { 0x61707865, 0x3320646e, 0x79622d32, 0x6b206574 }, x[16];
	memcpy(s + 4, key, 32);
	s[14] = nonce; s[15] = nonce >> 32;
	memcpy(x, s, 64);
	for (int i = 0; i < 10; i++) {
		QR(x[0], x[4], x[8], x[12]); QR(x[1], x[5], x[9], x[13]); QR(x[2], x[6], x[10], x[14]); QR(x[3], x[7], x[11], x[15]);
		QR(x[0], x[5], x[10], x[15]); QR(x[1], x[6], x[11], x[12]); QR(x[2], x[7], x[8], x[13]); QR(x[3], x[4], x[9], x[14]);
	}
	for (int i = 0; i < 16; i++) pool[i] = x[i] + s[i];
	memcpy(key, pool, 32);
	have = 4; /* u64 left in the second half */
}
u64 arch_random(void)
{
	u64 f = irq_save();
	if (!seeded) {
		seeded = true;
		if (machine.seed_len < 32) { /* the time that memory accesses take varies a little: better than nothing, not more */
			kprintf("jvmos: WARNING: the machine passed no random seed; keys made here are weaker than they should be\n");
			for (int i = 0; i < 4096; i++) {
				u64 t = cycles();
				__asm__ volatile("dc civac, %0; dsb sy" :: "r"(&pool[i % 16]));
				key[i % 8] = ROL(key[i % 8], 5) ^ (u32)(cycles() - t) ^ (u32)t;
				if (i % 8 == 7) chacha_block(t);
			}
		}
		for (u32 i = 0; i < machine.seed_len; i++) ((u8 *)key)[i % 32] ^= machine.seed[i];
		memset(machine.seed, 0, sizeof machine.seed);
	}
	if (!have) chacha_block(cycles()); /* the counter as nonce: it helps when there is no seed */
	u64 v;
	memcpy(&v, pool + 8 + 2 * --have, 8);
	memset(pool + 8 + 2 * have, 0, 8);
	irq_restore(f);
	return v;
}

/* ---- CPU ---- */
void enable_cpu_features(void) {} /* entry.S */
void syscall_init(void) {}        /* the vectors handle svc */

/* AT_HWCAP: what the ID registers say, for the features this kernel saves the state of (no SVE, no pointer authentication) */
u64 arch_hwcap(void)
{
	u64 isar0 = sysreg_read(id_aa64isar0_el1), isar1 = sysreg_read(id_aa64isar1_el1), pfr0 = sysreg_read(id_aa64pfr0_el1), h = 0;
#define F(reg, shift) ((reg) >> (shift) & 15)
	if (F(pfr0, 16) != 15) { h |= 1; if (F(pfr0, 16) >= 1) h |= 1 << 9; }   /* fp, fphp */
	if (F(pfr0, 20) != 15) { h |= 2; if (F(pfr0, 20) >= 1) h |= 1 << 10; }  /* asimd, asimdhp */
	if (F(isar0, 4) >= 1) h |= 1 << 3;    /* aes */
	if (F(isar0, 4) >= 2) h |= 1 << 4;    /* pmull */
	if (F(isar0, 8) >= 1) h |= 1 << 5;    /* sha1 */
	if (F(isar0, 12) >= 1) h |= 1 << 6;   /* sha2 */
	if (F(isar0, 12) >= 2) h |= 1 << 21;  /* sha512 */
	if (F(isar0, 16) >= 1) h |= 1 << 7;   /* crc32 */
	if (F(isar0, 20) >= 2) h |= 1 << 8;   /* atomics */
	if (F(isar0, 28) >= 1) h |= 1 << 12;  /* asimdrdm */
	if (F(isar0, 32) >= 1) h |= 1 << 17;  /* sha3 */
	if (F(isar0, 44) >= 1) h |= 1 << 20;  /* asimddp */
	if (F(isar1, 0) >= 1) h |= 1 << 16;   /* dcpop */
	if (F(isar1, 12) >= 1) h |= 1 << 13;  /* jscvt */
	if (F(isar1, 16) >= 1) h |= 1 << 14;  /* fcma */
	if (F(isar1, 20) >= 1) h |= 1 << 15;  /* lrcpc */
	h |= 1 << 11;                          /* cpuid: the ID registers can be read */
	return h;
}
const char *arch_cpu_model(void)
{
	u64 m = sysreg_read(midr_el1);
	if ((m >> 24 & 0xff) == 0x41)
		switch (m >> 4 & 0xfff) {
		case 0xd0c: return "Neoverse-N1"; case 0xd40: return "Neoverse-V1"; case 0xd49: return "Neoverse-N2"; case 0xd4f: return "Neoverse-V2";
		case 0xd08: return "Cortex-A72"; case 0xd07: return "Cortex-A57"; case 0xd0b: return "Cortex-A76";
		}
	return "ARMv8 processor";
}
void arch_cpuinfo(char *buf, size_t n)
{
	u64 m = sysreg_read(midr_el1), h = arch_hwcap();
	static const char *const names[] = { "fp", "asimd", "evtstrm", "aes", "pmull", "sha1", "sha2", "crc32", "atomics", "fphp", "asimdhp", "cpuid",
		"asimdrdm", "jscvt", "fcma", "lrcpc", "dcpop", "sha3", "sm3", "sm4", "asimddp", "sha512" };
	size_t l = snprintf(buf, n, "\nFeatures\t:");
	for (u32 i = 0; i < ARRAY_SIZE(names) && l < n; i++) if (h >> i & 1) l += snprintf(buf + l, n - l, " %s", names[i]);
	if (l < n) snprintf(buf + l, n - l, "\nCPU implementer\t: 0x%02lx\nCPU architecture: 8\nCPU variant\t: 0x%lx\nCPU part\t: 0x%03lx\nCPU revision\t: %lu\n\n",
		m >> 24 & 0xff, m >> 20 & 15, m >> 4 & 0xfff, m & 15);
}

/* ---- FPU state and threads ---- */
size_t fpu_size = 528;
u8 *fpu_init_state;
void fpu_init(void) { fpu_init_state = (u8 *)pmm_alloc_zero(); }
void xsave_cpu_init(void) {}

extern void kthread_trampoline(void);
extern void uthread_trampoline(void);
void arch_kthread_stack(struct thread *t, void (*fn)(void *), void *arg)
{
	u64 *sp = (u64 *)t->kstack_top - 12; /* what switch_to pops */
	memset(sp, 0, 96);
	sp[1] = (u64)kthread_trampoline;
	sp[2] = (u64)fn; sp[3] = (u64)arg; /* x19, x20 */
	t->ksp = (u64)sp;
}
void arch_uthread_stack(struct thread *t, struct regs *frame)
{
	struct regs *r = (struct regs *)(t->kstack_top - sizeof(struct regs));
	*r = *frame;
	u64 *sp = (u64 *)r - 12;
	memset(sp, 0, 96);
	sp[1] = (u64)uthread_trampoline;
	t->ksp = (u64)sp;
}
void arch_switch_stacks(struct thread *next) { (void)next; } /* SP_EL1 is the kernel stack: switch_to sets it */
