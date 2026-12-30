/* arm64: what the shared code needs to know about the processor.
 *
 * Everything runs at EL1. The JVM and the application run with SP_EL0 as their stack pointer (EL1t), the kernel with SP_EL1
 * (EL1h): an exception from "user" code switches to the thread's kernel stack by itself, one inside the kernel nests on it.
 * TPIDR_EL0 is the thread pointer of user code, TPIDR_EL1 the per-CPU structure, TPIDRRO_EL0 the current thread. */
#ifndef JV_ARCH_H
#define JV_ARCH_H

#define STR_(x) #x
#define STR(x) STR_(x)
#define sysreg_read(r) ({ u64 v_; __asm__ volatile("mrs %0," STR(r) : "=r"(v_)); v_; })
#define sysreg_write(r, v) __asm__ volatile("msr " STR(r) ",%x0" :: "rZ"((u64)(v)))
#define isb() __asm__ volatile("isb" ::: "memory")
#define dsb(t) __asm__ volatile("dsb " #t ::: "memory")

/* DAIF.I is what IF is on x86: masked = this CPU holds the giant lock */
static inline bool irqs_on(void) { return !(sysreg_read(daif) & 0x80); }
static inline void local_irq_on(void) { __asm__ volatile("msr daifclr, #2" ::: "memory"); }
static inline void local_irq_off(void) { __asm__ volatile("msr daifset, #2" ::: "memory"); }
/* wfi returns for a pending interrupt even while it is masked: none is lost between the look at the queue and here */
static inline void cpu_idle(void) { __asm__ volatile("dsb sy; wfi; msr daifclr, #2; isb" ::: "memory"); }
static inline void cpu_halt(void) { __asm__ volatile("wfi"); }
static inline void cpu_relax(void) { __asm__ volatile("yield" ::: "memory"); }
static inline u64 cycles(void) { __asm__ volatile("isb"); return sysreg_read(cntvct_el0); }
static inline u64 get_tls(void) { return sysreg_read(tpidr_el0); }
static inline void set_tls(u64 v) { sysreg_write(tpidr_el0, v); }

/* ---------- register frame (entry.S) ---------- */
struct regs {
	u64 x[31];
	u64 sp, pc, pstate; /* 248, 256, 264 */
	u64 esr, err;       /* 272, 280; err: system call number (dump_threads) */
};
#define PSTATE_USER 0x344 /* EL1t, interrupts on; debug, SError and FIQ masked */

#define ARCH_NAME "aarch64"
#define ELF_MACHINE 183
#define SYS_CLOCK_GETTIME 113
#define VIRTIO_MMIO_PROBE 0UL /* the device tree lists the transports */
#define MINSIGSTKSZ 5120
#define REG_PC(r) ((r)->pc)
#define REG_SP(r) ((r)->sp)
#define REG_RET(r) ((r)->x[0])
#define REG_NR(r) ((r)->x[8])
#define REG_ARGS(r) { (r)->x[0], (r)->x[1], (r)->x[2], (r)->x[3], (r)->x[4], (r)->x[5] }
static inline bool regs_irqs_on(struct regs *r) { return !(r->pstate & 0x80); }
static inline bool regs_from_user(struct regs *r) { return (r->pstate & 0xf) == 4; }
static inline void regs_user(struct regs *r) { r->pstate = PSTATE_USER; }

static inline u64 crc32c_u64(u64 c, u64 v) { u32 r; __asm__(".arch_extension crc\n\tcrc32cx %w0, %w1, %2" : "=r"(r) : "r"((u32)c), "r"(v)); return r; }
static inline u32 crc32c_u8(u32 c, u8 v) { __asm__(".arch_extension crc\n\tcrc32cb %w0, %w0, %w1" : "+r"(c) : "r"((u32)v)); return c; }

static inline struct percpu *this_cpu(void) { return (struct percpu *)sysreg_read(tpidr_el1); }
static inline struct thread *current_thread(void) { return (struct thread *)sysreg_read(tpidrro_el0); }
static inline void set_current(struct thread *t) { sysreg_write(tpidrro_el0, t); }

/* interrupts: a "vector" is the GIC's INTID; LPIs (message signalled, from 8192) follow at LPI_VEC */
#define LPI_VEC 1024
#define NR_LPIS 32
#define NR_VECTORS (LPI_VEC + NR_LPIS)
#define IRQ_VEC_BASE 0
#define VEC_RESCHED 1 /* SGI */
#define VEC_TIMER 27  /* virtual timer (PPI) */

/* page tables: 4 KiB granule, 48 bits, everything through TTBR0. User pages are EL1-only pages (AP[1] = 0): with AP[1] = 1
   the processor would refuse to execute writable ones at EL1. */
#define PTE_P 1UL
#define PTE_KEPT (1UL << 57)   /* software: frame kept while not present (PROT_NONE) */
#define PTE_SHARED (1UL << 56) /* software: the frame belongs to a tmpfs file, not to this mapping */
#define PTE_ADDR 0x0000fffffffff000UL
#define PTE_TABLE 3UL
#define PTE_PROT (~(PTE_ADDR | PTE_SHARED))
#define PTE_RO (1UL << 7)
#define PTE_PXN (1UL << 53)
#define PTE_UXN (1UL << 54)
#define PTE_ATTR(i) ((u64)(i) << 2) /* index into MAIR_EL1: 0 write-back, 1 device, 2 write-combining (entry.S) */
#define PTE_NORMAL (PTE_ATTR(0) | (3UL << 8) | (1UL << 10) | PTE_UXN)          /* inner shareable, accessed */
#define PTE_BLOCK_RAM (1UL | PTE_NORMAL)
#define PTE_BLOCK_UC (1UL | PTE_ATTR(1) | (1UL << 10) | PTE_UXN | PTE_PXN)
#define PTE_BLOCK_WC (1UL | PTE_ATTR(2) | (1UL << 10) | PTE_UXN | PTE_PXN)
static inline bool pte_block(u64 e) { return (e & 3) == 1; }
/* the walkers of all CPUs must see what an entry points to before the entry, and the entry before the access is repeated */
static inline void pte_set(u64 *p, u64 v) { dsb(ishst); *(volatile u64 *)p = v; dsb(ishst); isb(); }
static inline u64 *pt_root(void) { return (u64 *)(sysreg_read(ttbr0_el1) & PTE_ADDR); }
static inline u64 prot_flags(u32 prot)
{
	return 3 | PTE_NORMAL | ((prot & 2 /* PROT_WRITE */) ? 0 : PTE_RO) | ((prot & 4 /* PROT_EXEC */) ? 0 : PTE_PXN);
}
static inline void tlb_flush_local(void) { __asm__ volatile("dsb nshst; tlbi vmalle1; dsb nsh; isb" ::: "memory"); }
static inline void tlb_flush_page(u64 va) { __asm__ volatile("dsb ishst; tlbi vaale1is, %0; dsb ish; isb" :: "r"(va >> 12 & 0xfffffffffffUL) : "memory"); }
void icache_sync(u64 addr, u64 len); /* what was written there as data can be executed */
extern char kernel_start[], kernel_end[];
static inline bool kernel_owns(u64 a) { return a >= (u64)kernel_start && a < (u64)kernel_end; }
static inline bool ram_usable(u64 a) { (void)a; return true; }

/* the machine, as the device tree (fdt.c) or UEFI and ACPI (efi.c, acpi.c) describe it */
#define MAX_MEM 128
struct machine {
	u64 gicd, gicr, gicr_size, its, uart, rtc, ecam, ecam_size;
	u64 pci_mmio, pci_mmio_size; /* 32-bit memory window */
	u64 mpidr[32];
	int ncpu;
	bool psci_smc;
	u8 seed[64]; u32 seed_len;
	u64 initrd, initrd_end;
	struct { u64 base, size; } mem[MAX_MEM];
	int nmem;
	struct { u64 base; int intid; } vmmio[40];
	int nvmmio;
	bool efi;           /* started by UEFI: it has assigned the PCI BARs, and there is no device tree */
	u64 wall_sec, wall_count; /* the firmware's clock, and the counter when it was read */
	char cmdline[2048];
};
extern struct machine machine;
bool fdt_parse(const u8 *dtb);
bool acpi_parse(const u8 *rsdp);
long its_alloc(int bdf, int *vec, u64 *addr, u64 *data); /* its.c */
u64 gicr_base(int cpu);

u64 dev_map(u64 pa, u64 size); /* the boot mapping if it is in there, else a new one */
long psci(u64 fn, u64 a, u64 b, u64 c);
void gic_cpu_init(int cpu);
void gic_enable(int intid);

#endif
