/* x86-64: what the shared code needs to know about the processor. */
#ifndef JV_ARCH_H
#define JV_ARCH_H

static inline void outb(u16 p, u8 v) { __asm__ volatile("outb %0,%1" ::"a"(v), "Nd"(p)); }
static inline u8 inb(u16 p) { u8 v; __asm__ volatile("inb %1,%0" : "=a"(v) : "Nd"(p)); return v; }
static inline void outl(u16 p, u32 v) { __asm__ volatile("outl %0,%1" ::"a"(v), "Nd"(p)); }
static inline u64 rdmsr(u32 m) { u32 lo, hi; __asm__ volatile("rdmsr" : "=a"(lo), "=d"(hi) : "c"(m)); return ((u64)hi << 32) | lo; }
static inline void wrmsr(u32 m, u64 v) { __asm__ volatile("wrmsr" ::"c"(m), "a"((u32)v), "d"((u32)(v >> 32))); }
static inline u64 rdtsc(void) { u32 lo, hi; __asm__ volatile("rdtsc" : "=a"(lo), "=d"(hi)); return ((u64)hi << 32) | lo; }
static inline void cpuid(u32 leaf, u32 sub, u32 *a, u32 *b, u32 *c, u32 *d) {
	__asm__ volatile("cpuid" : "=a"(*a), "=b"(*b), "=c"(*c), "=d"(*d) : "a"(leaf), "c"(sub));
}
static inline u64 read_cr2(void) { u64 v; __asm__ volatile("mov %%cr2,%0" : "=r"(v)); return v; }
static inline u64 read_cr3(void) { u64 v; __asm__ volatile("mov %%cr3,%0" : "=r"(v)); return v; }
static inline void write_cr3(u64 v) { __asm__ volatile("mov %0,%%cr3" ::"r"(v) : "memory"); }
static inline void invlpg(u64 a) { __asm__ volatile("invlpg (%0)" ::"r"(a) : "memory"); }
static inline bool irqs_on(void) { u64 f; __asm__ volatile("pushfq; popq %0" : "=r"(f)); return f & 0x200; }
static inline void local_irq_on(void) { __asm__ volatile("sti" ::: "memory"); }
static inline void local_irq_off(void) { __asm__ volatile("cli" ::: "memory"); }
static inline void cpu_idle(void) { __asm__ volatile("sti; hlt" ::: "memory"); } /* no interrupt fits in between */
static inline void cpu_halt(void) { __asm__ volatile("hlt"); }
static inline u64 cycles(void) { return rdtsc(); }
static inline u64 get_tls(void) { u64 v; __asm__ volatile("rdfsbase %0" : "=r"(v)); return v; }
static inline void set_tls(u64 v) { __asm__ volatile("wrfsbase %0" ::"r"(v)); }
static inline void cpu_relax(void) { __asm__ volatile("pause"); }

#define MSR_FS_BASE 0xC0000100
#define MSR_GS_BASE 0xC0000101
#define MSR_EFER 0xC0000080
#define MSR_STAR 0xC0000081
#define MSR_LSTAR 0xC0000082
#define MSR_FMASK 0xC0000084
#define MSR_TSC_DEADLINE 0x6E0

/* ---------- register frame (entry.S) ---------- */
struct regs {
	u64 r15, r14, r13, r12, r11, r10, r9, r8;
	u64 rbp, rdi, rsi, rdx, rcx, rbx, rax;
	u64 vec, err; /* syscall: vec=256, err=orig rax */
	u64 rip, cs, rflags, rsp, ss;
};
#define VEC_SYSCALL 256

#define ARCH_NAME "x86_64"
#define ELF_MACHINE 62
#define SYS_CLOCK_GETTIME 228
#define VIRTIO_MMIO_PROBE 0xfeb00000UL /* where QEMU microvm has the transports */
#define MINSIGSTKSZ (fpu_size + 1024)
static inline u64 crc32c_u64(u64 c, u64 v) { __asm__("crc32q %1, %0" : "+r"(c) : "rm"(v)); return c; } /* SSE 4.2 */
static inline u32 crc32c_u8(u32 c, u8 v) { __asm__("crc32b %1, %0" : "+r"(c) : "qm"(v)); return c; }
/* registers of a frame by role */
#define REG_PC(r) ((r)->rip)
#define REG_SP(r) ((r)->rsp)
#define REG_RET(r) ((r)->rax)
#define REG_NR(r) ((r)->rax)
#define REG_ARGS(r) { (r)->rdi, (r)->rsi, (r)->rdx, (r)->r10, (r)->r8, (r)->r9 }
static inline bool regs_irqs_on(struct regs *r) { return r->rflags & 0x200; }
static inline void regs_user(struct regs *r) { r->cs = 0x08; r->ss = 0x10; r->rflags = 0x202; }

static inline struct percpu *this_cpu(void) { struct percpu *c; __asm__("movq %%gs:0,%0" : "=r"(c)); return c; }
static inline struct thread *current_thread(void) { struct thread *t; __asm__("movq %%gs:24,%0" : "=r"(t)); return t; }
static inline void set_current(struct thread *t) { (void)t; } /* read from percpu */

/* interrupts */
#define NR_VECTORS 256
#define IRQ_VEC_BASE 32
#define VEC_TIMER 0xf0
#define VEC_RESCHED 0xf1 /* wake an idle CPU / force a look at the run queue */
#define VEC_TLB 0xf2     /* TLB shootdown (handled in entry.S without the giant lock) */
#define VEC_SPURIOUS 0xff
bool pv_tlb_flush(int cpu);
void ioapic_mask(int gsi, bool masked);
void lapic_ipi(u32 apic, u32 cmd);
u32 lapic_id(void);
void lapic_eoi(void);

/* page tables */
#define PTE_P 1UL
#define PTE_RW 2UL
#define PTE_PS 0x80UL
#define PTE_KEPT 0x200UL /* frame kept while not present (PROT_NONE) */
#define PTE_SHARED 0x400UL /* the frame belongs to a tmpfs file, not to this mapping */
#define PTE_ADDR 0x000ffffffffff000UL
#define PTE_TABLE (PTE_P | PTE_RW)               /* entry that points to a lower table */
#define PTE_PROT (PTE_P | PTE_RW | PTE_KEPT)     /* the bits that mprotect changes */
#define PTE_BLOCK_UC (PTE_P | PTE_RW | PTE_PS | 0x18)      /* 2 MiB of device registers: PCD | PWT */
#define PTE_BLOCK_WC (PTE_P | PTE_RW | PTE_PS | 1UL << 12) /* PAT entry 4: write-combining */
static inline bool pte_block(u64 e) { return e & PTE_PS; }
static inline void pte_set(u64 *p, u64 v) { *p = v; }
static inline u64 *pt_root(void) { return (u64 *)(read_cr3() & PTE_ADDR); }
static inline u64 prot_flags(u32 prot) { return (prot & 2 /* PROT_WRITE */) ? (PTE_P | PTE_RW) : PTE_P; }
static inline void tlb_flush_local(void) { write_cr3(read_cr3()); }
static inline void tlb_flush_page(u64 va) { invlpg(va); }
static inline void icache_sync(u64 pa, u64 len) { (void)pa; (void)len; } /* coherent */
extern u64 kernel_end_pa;
static inline bool kernel_owns(u64 a) { return a < 0x100000 || a < kernel_end_pa; } /* and the low memory */
/* no RAM is handed out where the boot page tables map uncached */
static inline bool ram_usable(u64 a) { return a < 0xF0000000UL || a >= (1UL << 32); }

#endif
