/* x86-64: serial console, power-off, CPU features, FPU state, new threads' stacks. */
#include "kernel.h"

/* ---- string operations ---- */
void *memcpy(void *d, const void *s, size_t n)
{
	void *ret = d;
	__asm__ volatile("rep movsb" : "+D"(d), "+S"(s), "+c"(n)::"memory");
	return ret;
}
void *memset(void *d, int c, size_t n)
{
	void *ret = d;
	__asm__ volatile("rep stosb" : "+D"(d), "+c"(n) : "a"(c) : "memory");
	return ret;
}

/* ---- serial console (COM1) ---- */
#define COM1 0x3f8
void serial_init(void)
{
	outb(COM1 + 1, 0);
	outb(COM1 + 3, 0x80);
	outb(COM1 + 0, 1); /* 115200 */
	outb(COM1 + 1, 0);
	outb(COM1 + 3, 3);
	outb(COM1 + 2, 0xC7);
	outb(COM1 + 4, 0x0B);
}
void serial_putc(char c)
{
	while (!(inb(COM1 + 5) & 0x20)) cpu_relax();
	outb(COM1, c);
}
int serial_getc(void)
{
	if (inb(COM1 + 5) == 0xff || !(inb(COM1 + 5) & 1)) return -1;
	return inb(COM1);
}

void machine_restart(void)
{
	outb(0xcf9, 0x06); /* PC reset control */
	outb(0x64, 0xfe);  /* keyboard controller */
	struct { u16 limit; u64 base; } __attribute__((packed)) none = { 0, 0 };
	__asm__ volatile("cli; lidt %0; int3" :: "m"(none)); /* triple fault: always resets */
}
void machine_off(int code)
{
	/* isa-debug-exit (iobase 0xf4): qemu exits with (code << 1) | 1 */
	outb(0xf4, (u8)code);
	kprintf("jvmos: halted, the machine can be switched off\n"); /* no such device: a PC; the screen stays */
	for (;;) { cli(); cpu_halt(); }
}

static u64 rng_state = 0x9e3779b97f4a7c15UL;
u64 arch_random(void)
{
	u64 v;
	unsigned char ok;
	__asm__ volatile("rdrand %0; setc %1" : "=r"(v), "=qm"(ok));
	if (ok) return v;
	rng_state ^= rdtsc(); rng_state ^= rng_state << 13; rng_state ^= rng_state >> 7; rng_state ^= rng_state << 17;
	return rng_state;
}

extern void syscall_entry(void);
void syscall_init(void)
{
	wrmsr(MSR_STAR, 0x08UL << 32);
	wrmsr(MSR_LSTAR, (u64)syscall_entry);
	wrmsr(MSR_FMASK, 0x40700); /* clear IF TF DF AC */
}

/* ---- FPU state ---- */
size_t xsave_size = 512;
u8 *fpu_init_state;
static u64 xcr0;
static inline void xsave(u8 *a) { __asm__ volatile("xsave64 (%0)" ::"r"(a), "a"((u32)xcr0), "d"((u32)(xcr0 >> 32)) : "memory"); }
static inline void xrstor(u8 *a) { __asm__ volatile("xrstor64 (%0)" ::"r"(a), "a"((u32)xcr0), "d"((u32)(xcr0 >> 32)) : "memory"); }
void fpu_save(u8 *a) { xsave(a); }
void fpu_restore(u8 *a) { xrstor(a); }
u64 fpu_xcr0(void) { return xcr0; }

void xsave_cpu_init(void)
{
	__asm__ volatile("xsetbv" ::"c"(0), "a"((u32)xcr0), "d"((u32)(xcr0 >> 32)));
	u32 mxcsr = 0x1f80;
	__asm__ volatile("fninit; ldmxcsr %0" ::"m"(mxcsr));
}

void xsave_area_init(void)
{
	u32 a, b, c, d;
	cpuid(0xd, 0, &a, &b, &c, &d);
	xcr0 = a & 0xe7; /* x87, SSE, AVX, AVX-512 (no MPX) */
	xcr0 |= 3;
	__asm__ volatile("xsetbv" ::"c"(0), "a"((u32)xcr0), "d"((u32)(xcr0 >> 32)));
	cpuid(0xd, 0, &a, &b, &c, &d);
	xsave_size = b;
	if (xsave_size > PAGE_SIZE) panic("xsave area too big: %lu", xsave_size);
	fpu_init_state = (u8 *)pmm_alloc_zero();
	u32 mxcsr = 0x1f80;
	__asm__ volatile("fninit; ldmxcsr %0" ::"m"(mxcsr));
	xsave(fpu_init_state);
}

/* ---- threads ---- */
extern void kthread_trampoline(void);
extern void uthread_trampoline(void);
void tss_set_ist(u64 ist1, u64 ist2);
void arch_kthread_stack(struct thread *t, void (*fn)(void *), void *arg)
{
	u64 *sp = (u64 *)t->kstack_top;
	*--sp = 0; /* alignment */
	*--sp = (u64)kthread_trampoline;
	*--sp = 0; /* rbp */
	*--sp = (u64)fn; /* rbx */
	*--sp = (u64)arg; /* r12 */
	*--sp = 0; *--sp = 0; *--sp = 0; /* r13 r14 r15 */
	t->ksp = (u64)sp;
}
void arch_uthread_stack(struct thread *t, struct regs *frame)
{
	struct regs *r = (struct regs *)(t->kstack_top - sizeof(struct regs));
	*r = *frame;
	u64 *sp = (u64 *)r;
	*--sp = (u64)uthread_trampoline;
	*--sp = 0; *--sp = 0; *--sp = 0; *--sp = 0; *--sp = 0; *--sp = 0;
	t->ksp = (u64)sp;
}
void arch_switch_stacks(struct thread *next) { tss_set_ist(next->istack_top, next->pfstack_top); }

void enable_cpu_features(void)
{
	u64 cr4;
	__asm__ volatile("mov %%cr4,%0" : "=r"(cr4));
	cr4 |= (1 << 9) | (1 << 10) | (1 << 18) | (1 << 16) | (1 << 7); /* OSFXSR OSXMMEXCPT OSXSAVE FSGSBASE PGE */
	__asm__ volatile("mov %0,%%cr4" ::"r"(cr4));
	u64 cr0;
	__asm__ volatile("mov %%cr0,%0" : "=r"(cr0));
	cr0 &= ~((1UL << 2) | (1UL << 3)); /* EM TS */
	cr0 |= (1UL << 1) | (1UL << 5);    /* MP NE */
	__asm__ volatile("mov %0,%%cr0" ::"r"(cr0));
	/* PAT entry 4 (unused by any mapping at boot) = write-combining, on every CPU: for the frame buffer */
	wrmsr(0x277, (rdmsr(0x277) & ~(0xffUL << 32)) | (1UL << 32));
}

/* what the boot loader left, as PVH start info */
void *arch_start_info(void *info)
{
	extern u32 mb2_boot;
	extern void *mb2_start_info(const u8 *);
	return mb2_boot ? mb2_start_info(info) : info;
}
void arch_firmware(void *start_info, const char *cmdline)
{
	/* ACPI, when the boot path gives us its root pointer: CPUs, PCI configuration space, the PM timer */
	extern void acpi_init(const u8 *);
	extern u64 acpi_ecam, pci_ecam;
	acpi_init((const u8 *)((u64 *)start_info)[4]);
	extern int acpi_ecam_buses, pci_buses;
	if (acpi_ecam) { pci_ecam = acpi_ecam; pci_buses = acpi_ecam_buses; }
	extern void iommu_init(bool test, bool keep);
	iommu_init(strstr(cmdline, "jv.iommu.test=1") != NULL, strstr(cmdline, "jv.iommu=keep") != NULL);
}
int arch_cpu_count(void) { extern int acpi_ncpu; return acpi_ncpu > 0 ? acpi_ncpu : 1; }
void arch_devices(char *list, size_t size) { (void)list; (void)size; } /* the command line lists them */

/* the boot code maps 4 GiB; map the memory above it with 1 GiB pages, so that here too virtual = physical.
   Returns the end of the memory that can be used. */
u64 arch_map_ram(u64 ram_end)
{
	u32 ea, eb, ec, ed;
	cpuid(0x80000001, 0, &ea, &eb, &ec, &ed);
	bool gbpages = ed & (1 << 26);
	if (!gbpages && ram_end > (1UL << 32)) ram_end = 1UL << 32;
	for (u64 g = 4; g < (ram_end + (1UL << 30) - 1) >> 30; g++) {
		extern u64 boot_pdpt[];
		boot_pdpt[g] = (g << 30) | PTE_P | PTE_RW | PTE_PS;
	}
	return ram_end;
}

/* The low 64 KiB must fault like on Linux (mmap_min_addr): HotSpot relies on reads at
   null + small offset raising SIGSEGV (implicit null checks). The boot identity map covers
   them with a 2 MiB page, so split it and leave the first 16 pages not present. Physical
   memory below 1 MiB is never handed out by the pmm, and start_info has been consumed. */
#define NULL_GUARD_PAGES 16
void mm_guard_null(void)
{
	u64 *pml4 = (u64 *)(read_cr3() & 0x000ffffffffff000UL);
	u64 *pdpt = (u64 *)(pml4[0] & 0x000ffffffffff000UL);
	u64 *pd = (u64 *)(pdpt[0] & 0x000ffffffffff000UL);
	u64 *pt = (u64 *)pmm_alloc_zero();
	for (u64 i = NULL_GUARD_PAGES; i < 512; i++) pt[i] = (i * PAGE_SIZE) | 3; /* P | RW */
	pd[0] = (u64)pt | 3;
	tlb_shootdown();
}
u64 arch_hwcap(void) { u32 a, b, c, d; cpuid(1, 0, &a, &b, &c, &d); return d; }

/* device space only, never RAM: the hole below 4 GiB, or above all memory */
bool arch_mmio_ok(u64 pa, u64 size)
{
	extern u64 ram_end;
	(void)size;
	bool hole = pa >= 0x80000000UL && pa < (1UL << 32);
	return hole || pa >= MAX(ram_end, 1UL << 32);
}
#define MSI_VEC_FIRST 0x80
long arch_msi_alloc(int bdf, int *vec, u64 *addr, u64 *data)
{
	static int n;
	(void)bdf;
	if (n >= 48) return -1;
	*vec = MSI_VEC_FIRST + n++; *addr = 0xfee00000UL; *data = *vec;
	return 0;
}

/* /proc/cpuinfo: the model name, and the features HotSpot does not look for here (it asks the CPU) */
const char *arch_cpu_model(void)
{
	static u32 r[13];
	for (int i = 0; i < 3; i++) cpuid(0x80000002 + i, 0, &r[4 * i], &r[4 * i + 1], &r[4 * i + 2], &r[4 * i + 3]);
	return (char *)r;
}
