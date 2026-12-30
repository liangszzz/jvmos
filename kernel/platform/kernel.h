/* jvmos: platform layer -- JVM in ring 0 of the machine. */
#ifndef JV_KERNEL_H
#define JV_KERNEL_H

typedef unsigned char u8;
typedef unsigned short u16;
typedef unsigned int u32;
typedef unsigned long u64;
typedef signed char s8;
typedef int s32;
typedef long s64;
typedef unsigned long size_t;
typedef long ssize_t;
typedef unsigned long uintptr_t;
#define NULL ((void *)0)
#define bool _Bool
#define true 1
#define false 0

#define PAGE_SIZE 4096UL
#define PAGE_MASK (~(PAGE_SIZE - 1))
#define ALIGN_UP(x, a) (((x) + (a) - 1) & ~((u64)(a) - 1))
#define ALIGN_DOWN(x, a) ((x) & ~((u64)(a) - 1))
#define MIN(a, b) ((a) < (b) ? (a) : (b))
#define MAX(a, b) ((a) > (b) ? (a) : (b))
#define ARRAY_SIZE(a) (sizeof(a) / sizeof((a)[0]))
#define unlikely(x) __builtin_expect(!!(x), 0)
#define likely(x) __builtin_expect(!!(x), 1)

/* user address space (everything is ring 0, one address space) */
#define USER_BASE 0x0000001000000000UL /* 64 GiB: below is the kernel identity map of physical memory */
#define USER_END 0x00007f0000000000UL
#define USER_STACK_TOP 0x00007e0000000000UL
#define BRK_BASE 0x0000080000000000UL
#define BRK_MAX (BRK_BASE + (1UL << 30))

/* ---------- lib.c ---------- */
void *memcpy(void *d, const void *s, size_t n);
void *memset(void *d, int c, size_t n);
void *memmove(void *d, const void *s, size_t n);
int memcmp(const void *a, const void *b, size_t n);
size_t strlen(const char *s);
int strcmp(const char *a, const char *b);
int strncmp(const char *a, const char *b, size_t n);
char *strcpy(char *d, const char *s);
char *strchr(const char *s, int c);
char *strstr(const char *h, const char *n);
long strtol(const char *s, char **end, int base);
typedef __builtin_va_list va_list;
#define va_start __builtin_va_start
#define va_end __builtin_va_end
#define va_arg __builtin_va_arg
int vsnprintf(char *buf, size_t size, const char *fmt, va_list ap);
int snprintf(char *buf, size_t size, const char *fmt, ...);
int kprintf(const char *fmt, ...);
void console_write(const char *s, size_t n);
void serial_init(void);
void serial_putc(char c);
int serial_getc(void); /* -1: nothing there */
__attribute__((noreturn)) void machine_off(int code); /* hand the exit code to the virtual machine monitor, or halt */
void machine_restart(void);
u64 arch_random(void);
u64 arch_hwcap(void);
const char *arch_cpu_model(void);
void *arch_start_info(void *info);
void arch_firmware(void *start_info, const char *cmdline); /* tables and tree the firmware left: CPUs, PCI, IOMMUs */
int arch_cpu_count(void);
void arch_devices(char *list, size_t size); /* add devices the command line does not name, as "virtio_mmio.device=" entries */
u64 arch_map_ram(u64 ram_end);
bool arch_mmio_ok(u64 pa, u64 size); /* may Java map this as device registers? */
long arch_msi_alloc(int bdf, int *vec, u64 *addr, u64 *data); /* a message signalled interrupt for the PCI function bdf (bus << 8 | dev << 3 | fn) */
__attribute__((noreturn)) void panic(const char *fmt, ...);
__attribute__((noreturn)) void poweroff(int code);
extern int verbose;
#define dbg(...) do { if (verbose) kprintf(__VA_ARGS__); } while (0)

/* ---------- cpu ---------- */
/* What depends on the processor: x86/arch.h or arm64/arch.h (the Makefile's ARCH picks the include path). It provides
 * irqs_on(), local_irq_off(), local_irq_on(), cpu_idle(), cpu_relax(), cycles(), get_tls(), set_tls(), current_thread(),
 * this_cpu(), the page table bits, struct regs with its accessors (REG_*) and the interrupt numbers. */
struct thread;
struct percpu;
#include "arch.h"
/* Giant kernel lock (SMP). Invariant: a CPU runs with IF=0 exactly when it holds the lock.
 * cli() = disable + lock, sti() = unlock + enable, so every "interrupts off" region of the old
 * uniprocessor code is now mutually exclusive across CPUs, and a context switch hands the lock
 * from the old thread to the new one (both are inside such a region). Interrupt and syscall
 * entry take the lock when the interrupted context had IF=1; ret_to_frame drops it. */
extern volatile int bkl_prof;
void bkl_lock(void);
void bkl_unlock(void);
static inline void sti(void) { if (!irqs_on()) { bkl_unlock(); local_irq_on(); } }
static inline void cli(void) { if (irqs_on()) { local_irq_off(); bkl_lock(); } }
/* returns whether interrupts were on, for irq_restore */
static inline u64 irq_save(void)
{
	if (!irqs_on()) return 0;
	local_irq_off(); bkl_lock();
	return 1;
}
static inline void irq_restore(u64 was_on)
{
	if (was_on) sti(); else cli();
}

/* ---------- per cpu ---------- */
#define MAX_CPUS 32
struct percpu {
	struct percpu *self; /* 0 */
	u64 scratch; /* 8: user rsp at syscall entry */
	u64 kstack_top; /* 16 */
	struct thread *cur; /* 24 */
	u32 id, apic_id; /* 32 (entry.S reads id), 36 */
	struct thread *idle;
	u64 programmed; /* deadline of the timer programmed on this CPU */
	bool need_resched;
	volatile bool tlb_flush_pending; /* set while idle: flush before running a thread */
	bool timer_due; /* "programmed" is not in the hardware yet: bkl_unlock writes it */
	u64 kicked_ns; /* when it was last woken for the run queue */
	u64 kick_due; /* CPUs that bkl_unlock sends VEC_RESCHED to */
};
extern struct percpu percpus[MAX_CPUS];
#define cpu0 percpus[0]
extern int smp_ncpu;
extern volatile u64 stat_ipis, stat_shootdowns, stat_pv_flushes;
extern volatile u64 online_mask, idle_mask, poll_mask, waking_mask, tlb_req_mask;
#define current current_thread()
void percpu_init_bsp(void);
void smp_boot(void);
void ipi_send(int cpu, int vec);
void ipi_resched(int cpu); /* sent when the lock is dropped */
void tlb_shootdown(void); /* all CPUs flush their TLBs; returns once they have */

/* ---------- mm.c ---------- */
void pmm_init(void *start_info);
void iommu_add(u64 pa, bool amd);
void crash_lock(void);
u64 mmio_map(u64 pa, u64 size);
u64 mmio_map_wc(u64 pa, u64 size);
void lapic_ipi(u32 apic, u32 cmd);
u32 lapic_id(void);
void fbcon_init(void);
void fbcon_write(const char *s, size_t n);
u64 pmm_alloc(void); /* one zeroed? no: raw page, physical == virtual */
u64 pmm_alloc_zero(void);
void pmm_report_scan(void);
int pmm_report_take(u64 *addr, u32 *len, int max);
void pmm_report_return(u64 pa, u32 bytes);
u64 pmm_alloc_contig(size_t pages);
void pmm_free(u64 pa);
void pmm_free_contig(u64 pa, size_t pages);
u64 pmm_free_pages(void);
u64 pmm_total_pages(void);
void *kmalloc(size_t n);
void *kzalloc(size_t n);
void kfree(void *p);
void fs_reclaim(void); /* drop cached /data pages when memory is low */
void vm_init(void);
long sys_mmap(u64 addr, u64 len, u64 prot, u64 flags, s64 fd, u64 off);
long sys_munmap(u64 addr, u64 len);
long sys_mprotect(u64 addr, u64 len, u64 prot);
long sys_madvise(u64 addr, u64 len, u64 advice);
long sys_mremap(u64 old, u64 oldlen, u64 newlen, u64 flags, u64 newaddr);
long sys_brk(u64 addr);
long sys_mincore(u64 addr, u64 len, u8 *vec);
int vm_fault(u64 addr, u64 err); /* 0 handled, -1 -> SIGSEGV */
u64 vm_resident_pages(void);
void vm_prefault(u64 addr, u64 len);
u64 vm_vsize(void);
u64 sched_process_ns(void);
u64 sched_thread_ns(int tid);
void vm_dump(void);
extern u64 kernel_end_pa;

/* ---------- sched.c ---------- */
#define TLS_KEYS 8
struct waitq { struct thread *head, *tail; };
struct thread {
	u64 ksp; /* saved kernel rsp for switch_to: offset 0 */
	u64 kstack_top; /* offset 8: syscall stack top */
	u64 istack_top; /* irq/exception IST1 */
	u64 pfstack_top; /* #PF IST2 */
	void *stack_base; size_t stack_size; /* one allocation for the three */
	int tid;
	int state; /* RUNNABLE, BLOCKED, DEAD */
	const char *name;
	char comm[16];
	u64 fsbase;
	u8 *fpu; /* xsave area, 64-aligned */
	u64 fa_next; u32 fa_win; /* fault-around: where the next fault of a sequential walk would be, pages mapped last time */
	struct thread *next_run; /* run queue */
	struct thread *next_wait; /* wait queue */
	struct waitq *waiting_on;
	struct thread *all_next;
	u64 wake_at; /* ns, 0 = none */
	struct thread *timer_next;
	int wake_reason; /* 0 normal, 1 timeout, 2 signal */
	/* futex */
	u64 futex_addr; u32 futex_bitset;
	/* clone */
	u64 clear_child_tid;
	/* signals */
	u64 sigmask, sigpending;
	/* info of pending synchronous signals: per thread, because the thread can be preempted
	   between the fault and the delivery and another thread can fault meanwhile */
	int sig_code[65]; u64 sig_addr[65];
	u64 altstack_sp, altstack_size; int altstack_flags;
	struct regs *uregs; /* user frame of current syscall */
	void *tls[TLS_KEYS];
	bool detached, is_user;
	struct waitq exitq;
	u64 cpu_ns, last_run;
	int on_cpu; /* CPU it is running on, -1 if not running */
	/* CPU bandwidth cap (jv_cpu_cap): at most cap_quota ns of CPU per cap_period ns, then it sleeps
	   until the period ends. cap_period == 0: no cap. */
	u64 enq_ns; /* when it was put on the run queue */
	u64 cap_quota, cap_period, cap_used, cap_end, cap_mark, cap_throttles;
	u64 grp_pused, grp_pgen; /* CPU time it ran in the group's recent periods, halved with each, and the period of that value (fairness) */
	u64 grp_resv, grp_gen; /* CPU time reserved from the application group's budget, and the period it was reserved in */
	bool in_grp; /* member of the application CPU group (jv_group_join; inherited by clone) */
	void (*kfn)(void *); void *karg;
};
struct capgrp { u64 quota, period, used, end, throttles, total_ns, gen; };
extern struct capgrp app_grp;
enum { T_RUNNABLE, T_BLOCKED, T_DEAD };
void sched_init(void);
struct thread *sched_make_idle(int cpu); /* idle thread of an AP; its kernel stack is the AP's stack */
void idle_loop(void) __attribute__((noreturn));
void xsave_cpu_init(void);
void sched_kick_cpu(struct thread *t);
struct thread *thread_create_kernel(const char *name, void (*fn)(void *), void *arg);
struct thread *thread_create_user(struct regs *frame, u64 fsbase);
void schedule(void); /* call with irqs off */
void yield(void);
void thread_exit_current(void) __attribute__((noreturn));
void wake(struct thread *t, int reason);
void block_on(struct waitq *q); /* irqs off */
int block_on_timeout(struct waitq *q, u64 deadline_ns); /* irqs off; returns wake reason */
void wake_one(struct waitq *q);
void wake_all(struct waitq *q);
void wake_preempt(struct thread *t);
void wake_all_preempt(struct waitq *q);
void sched_tick(void);
void timers_check(u64 now);
void sleep_until(u64 deadline_ns);
long sys_futex(u64 uaddr, int op, u32 val, u64 timeout_or_val2, u64 uaddr2, u32 val3);
long futex_wake(u64 uaddr, int n, u32 bitset);
struct thread *find_thread(int tid);
extern struct thread *all_threads;
extern int nr_threads;
void xsave_area_init(void);
void fpu_save(u8 *a);
void fpu_restore(u8 *a);
void arch_kthread_stack(struct thread *t, void (*fn)(void *), void *arg); /* what switch_to finds on a new thread's stack */
void arch_uthread_stack(struct thread *t, struct regs *frame);
void arch_switch_stacks(struct thread *next); /* exception stacks of the thread that runs next */
extern size_t xsave_size;
extern u8 *fpu_init_state;
void ctx_stats(u64 *switches);
void dump_threads(void);

/* kernel timers */
struct ktimer { void (*fn)(void); u64 deadline; struct ktimer *next; bool armed; };
void ktimer_arm(struct ktimer *t, u64 deadline);
void ktimer_cancel(struct ktimer *t);

/* ---------- time.c ---------- */
void time_init(void);
u64 now_ns(void); /* monotonic since boot */
u64 wall_ns(void); /* realtime */
void timer_program(u64 deadline_ns); /* takes effect when the lock is dropped */
void timer_write(void);
void lapic_eoi(void);
void lapic_init(void);
void time_init_ap(void); /* kvmclock page of this CPU */
extern u64 boot_wall_ns;
extern u64 tsc_khz;

/* ---------- irq.c ---------- */
void idt_init(void);
void tss_install(int cpu); /* TSS descriptor of a CPU in the GDT */
void cpu_traps_init(int cpu); /* AP: load IDT and TSS */
void enable_cpu_features(void);
void ioapic_route(int gsi, int vector, bool level);
void ioapic_mask(int gsi, bool masked);
void irq_register(int vector, void (*fn)(int vec));
void deliver_pending_signals(struct regs *r);
long sys_rt_sigaction(int sig, const void *act, void *oact, size_t sz);
long sys_rt_sigprocmask(int how, const u64 *set, u64 *oset, size_t sz);
long sys_sigaltstack(const void *ss, void *oss);
long sys_rt_sigreturn(struct regs *r);
long sys_tgkill(int tgid, int tid, int sig);
void force_signal(struct regs *r, int sig, int code, u64 addr);
void dump_regs(struct regs *r);
#define SA_ONSTACK 0x08000000
#define SS_DISABLE 2
struct siginfo { s32 signo, errno_, code, pad; u64 addr; u8 rest[128 - 24]; };
struct ksigaction { u64 handler, flags, restorer, mask; };
void signal_frame(struct regs *r, int sig, struct ksigaction *a); /* arch: push the frame, continue in the handler */

/* ---------- syscall.c ---------- */
void syscall_init(void);
void syscall_dispatch(struct regs *r);

/* ---------- exec.c ---------- */
void exec_start(int argc, char **argv, int envc, char **envp);

/* ---------- javacall: helpers for the Java kernel ---------- */
extern volatile u64 stat_syscalls, stat_pf, stat_irqs, stat_switches;

#endif
