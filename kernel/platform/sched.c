/* threads, scheduler (uniprocessor, preemptive), timers, futex */
#include "kernel.h"

#define KSTACK_SIZE (64 * 1024)
#define ISTACK_SIZE (16 * 1024)
#define PFSTACK_SIZE (16 * 1024)
#define STACK_PAGES ((KSTACK_SIZE + ISTACK_SIZE + PFSTACK_SIZE) / PAGE_SIZE)
u64 timeslice_ns = 10000000UL; /* jv.slice= (us) */
#define TIMESLICE_NS timeslice_ns

struct thread *all_threads;
int nr_threads;
static int next_tid = 2;
static struct thread *rq_head, *rq_tail;
static struct thread *sleepers; /* sorted by wake_at */
static struct ktimer *ktimers; /* sorted by deadline */
static struct thread *zombie;
extern u64 idle_poll_ns;
/* CPUs woken from their halt that have not looked at the run queue yet. They are still in their idle thread. */
volatile u64 waking_mask;
volatile u64 poll_mask, stat_poll_wakes, stat_poll_holes;
volatile u64 stat_switches;
size_t xsave_size = 512;
u8 *fpu_init_state;
static u64 xcr0;
#define idle_thread (this_cpu()->idle)

extern void switch_to(u64 *prev_ksp, u64 next_ksp);
extern void kthread_trampoline(void);
extern void uthread_trampoline(void);
extern void ret_to_frame(void);
void tss_set_ist(u64 ist1, u64 ist2);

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

static struct thread *thread_alloc(const char *name)
{
	struct thread *t = kzalloc(sizeof *t);
	u64 base = pmm_alloc_contig(STACK_PAGES);
	t->stack_base = (void *)base; t->stack_size = STACK_PAGES * PAGE_SIZE;
	t->kstack_top = base + KSTACK_SIZE;
	t->istack_top = base + KSTACK_SIZE + ISTACK_SIZE;
	t->pfstack_top = base + KSTACK_SIZE + ISTACK_SIZE + PFSTACK_SIZE;
	t->fpu = (u8 *)pmm_alloc();
	memcpy(t->fpu, fpu_init_state, xsave_size);
	t->name = name;
	strcpy(t->comm, name ? name : "?");
	t->state = T_BLOCKED;
	t->on_cpu = -1;
	u64 f = irq_save();
	t->tid = next_tid++;
	t->all_next = all_threads; all_threads = t; nr_threads++;
	irq_restore(f);
	return t;
}

u64 steal_ns = 50000; /* jv.steal= (us): a polling CPU takes a runnable thread only after it has waited this long */

static void rq_push(struct thread *t)
{
	t->enq_ns = now_ns();
	t->next_run = NULL;
	if (rq_tail) rq_tail->next_run = t; else rq_head = t;
	rq_tail = t;
}
static struct thread *rq_pop(void)
{
	struct thread *t = rq_head;
	if (t) { rq_head = t->next_run; if (!rq_head) rq_tail = NULL; }
	return t;
}

/* A polling CPU that finds a hole in its time was taken off its host CPU: the host has other work for it, perhaps the
   vCPU that holds the lock. It then halts when idle, without polling first, for a while. */
#define POLL_HOLE_NS 500000
#define POLL_BACKOFF_NS 100000000

void idle_loop(void)
{
	struct percpu *c = this_cpu(); /* an idle thread never leaves its CPU */
	u64 bit = 1UL << c->id, no_poll_until = 0;
	for (;;) {
		cli();
		idle_mask &= ~bit; waking_mask &= ~bit;
		bool poll = idle_poll_ns && now_ns() >= no_poll_until;
		if (*(struct thread * volatile *)&rq_head && (!poll || now_ns() - rq_head->enq_ns >= steal_ns)) { schedule(); continue; }
		if (poll) {
			/* poll with interrupts on before halting: an interrupt that wakes a
			   thread preempts idle directly (sched_tick) without a HLT exit */
			u64 until = now_ns() + idle_poll_ns;
			poll_mask |= bit; /* wakers need not send an IPI: this CPU is looking at the run queue */
			u64 last = now_ns(), ran = *(volatile u64 *)&c->idle->last_run;
			sti();
			for (;;) {
				u64 now = now_ns(), r = *(volatile u64 *)&c->idle->last_run;
				if (r != ran) break; /* another thread ran here meanwhile (and cleared poll_mask): not a hole, start over */
				if (now > last + POLL_HOLE_NS) { no_poll_until = now + POLL_BACKOFF_NS; stat_poll_holes++; break; }
				last = now;
				struct thread *h = *(struct thread * volatile *)&rq_head;
				if (h && now - h->enq_ns >= steal_ns) break;
				if (!h && now >= until) break;
				if (h) until = MAX(until, now + 1000); /* work is queued but young: keep watching */
				cpu_relax();
			}
			cli();
			poll_mask &= ~bit;
			if (rq_head || c->idle->last_run != ran) continue;
		}
		idle_mask |= bit; /* under the lock: wakers see it and send an IPI */
		bkl_unlock();
		__asm__ volatile("sti; hlt" ::: "memory");
	}
}
static void idle_fn(void *a) { (void)a; idle_loop(); }
/* jv.idlepoll= (us): how long an idle CPU polls before it halts; 50 with several CPUs. Not longer: the host CPU it burns is
   often the one that the host needs to move this guest's packets (Spring Boot, 2 vCPUs: a third of the throughput with 2 ms). */
u64 idle_poll_ns;
int idle_poll_set;

void sched_init(void)
{
	/* the boot context becomes thread "init" */
	struct thread *t = thread_alloc("init");
	t->tid = 0;
	extern char boot_stack_top[];
	pmm_free_contig((u64)t->stack_base, KSTACK_SIZE / PAGE_SIZE); /* keep IST parts */
	t->kstack_top = (u64)boot_stack_top;
	t->state = T_RUNNABLE;
	t->last_run = 0;
	t->on_cpu = 0;
	cpu0.cur = t;
	cpu0.kstack_top = t->kstack_top;
	tss_set_ist(t->istack_top, t->pfstack_top);
	struct thread *idle = thread_create_kernel("idle", idle_fn, NULL);
	cpu0.idle = idle;
	idle->on_cpu = -1;
	/* idle is not on the run queue */
	u64 f = irq_save();
	struct thread **pp = &rq_head; struct thread *prev = NULL;
	while (*pp && *pp != idle) { prev = *pp; pp = &(*pp)->next_run; }
	if (*pp) { *pp = idle->next_run; if (rq_tail == idle) rq_tail = prev; }
	irq_restore(f);
}

/* idle thread of an application processor: it runs on the stack the AP was started with */
struct thread *sched_make_idle(int cpu)
{
	struct thread *t = thread_alloc("idle");
	t->state = T_RUNNABLE;
	t->on_cpu = -1;
	percpus[cpu].idle = t;
	return t;
}

struct thread *thread_create_kernel(const char *name, void (*fn)(void *), void *arg)
{
	struct thread *t = thread_alloc(name);
	u64 *sp = (u64 *)t->kstack_top;
	*--sp = 0; /* alignment */
	*--sp = (u64)kthread_trampoline;
	*--sp = 0; /* rbp */
	*--sp = (u64)fn; /* rbx */
	*--sp = (u64)arg; /* r12 */
	*--sp = 0; *--sp = 0; *--sp = 0; /* r13 r14 r15 */
	t->ksp = (u64)sp;
	t->kfn = fn; t->karg = arg;
	u64 f = irq_save();
	t->state = T_RUNNABLE;
	rq_push(t);
	irq_restore(f);
	return t;
}

struct thread *thread_create_user(struct regs *frame, u64 fsbase)
{
	struct thread *t = thread_alloc("user");
	t->is_user = true;
	t->fsbase = fsbase;
	struct regs *r = (struct regs *)(t->kstack_top - sizeof(struct regs));
	*r = *frame;
	u64 *sp = (u64 *)r;
	*--sp = (u64)uthread_trampoline;
	*--sp = 0; *--sp = 0; *--sp = 0; *--sp = 0; *--sp = 0; *--sp = 0;
	t->ksp = (u64)sp;
	return t; /* caller makes it runnable */
}

/* called on the new user thread's stack before ret_to_frame */
void thread_first_run(void)
{
}

static void reap_zombie(void)
{
	if (zombie && zombie != current) {
		struct thread *z = zombie;
		zombie = NULL;
		if (z->tid != 1 || true) {
			u64 base = (u64)z->stack_base;
			if (z->kstack_top == base + KSTACK_SIZE) pmm_free_contig(base, STACK_PAGES);
			else pmm_free_contig(base + KSTACK_SIZE, (ISTACK_SIZE + PFSTACK_SIZE) / PAGE_SIZE);
			pmm_free((u64)z->fpu);
			z->stack_base = NULL; z->fpu = NULL;
			if (z->is_user) { /* nobody joins a user thread here (futex on clear_child_tid) */
				struct thread **pp = &all_threads;
				while (*pp && *pp != z) pp = &(*pp)->all_next;
				if (*pp) *pp = z->all_next;
				kfree(z);
			}
		}
	}
}

/* One CPU group for the application: all its threads share quota ns of CPU per period ns (jv_group_cap).
   Members are the threads that called jv_group_join and their clones, except the JVM's own service threads
   (GC, JIT, VM thread ...): throttling those would stall every thread at the next safepoint. */
struct capgrp app_grp;
static bool jvm_internal(const char *c)
{
	static const char *const pre[] = { "VM ", "GC ", "G1 ", "C1 ", "C2 ", "Service", "Monitor", "Signal", "Reference", "Finalizer",
		"Common-Clean", "Notification", "Attach", "Sweeper", "Compiler", "jvmos-", "ZGC", "Shenandoah", NULL };
	for (int i = 0; pre[i]; i++) if (!strncmp(c, pre[i], strlen(pre[i]))) return true;
	return false;
}
static inline bool grp_member(struct thread *t) { return t->in_grp && app_grp.period && !jvm_internal(t->comm); }
/* A new period starts as soon as the old one is over: whoever looks first rolls it, so that threads woken at the
   boundary see a fresh budget. Reservations of the old period are void (gen). */
#define GRP_LOAN (app_grp.quota / 4)  /* so much of the next period's budget may be spent in advance, by light threads only */
#define GRP_LIGHT (app_grp.quota / 8) /* a thread that ran less than this lately is a light one */
static inline void grp_roll(u64 now)
{
	if (now < app_grp.end) return;
	/* what was used beyond the quota (GRP_LOAN) comes out of the next period, unless a whole period went by unused */
	u64 over = app_grp.used > app_grp.quota && now - app_grp.end < app_grp.period ? app_grp.used - app_grp.quota : 0;
	app_grp.end = now + app_grp.period; app_grp.used = MIN(over, GRP_LOAN); app_grp.gen++;
}
/* What a thread ran lately: it halves with every period. (Counted per period, a CPU hog that got nothing in the last one
   would pass for a thread that wants little.) */
static u64 grp_recent(struct thread *t)
{
	u64 n = app_grp.gen - t->grp_pgen;
	if (n) { t->grp_pused = n < 64 ? t->grp_pused >> n : 0; t->grp_pgen = app_grp.gen; }
	return t->grp_pused;
}
static u64 next_deadline(u64 now);
#define GRP_MIN 50000ULL /* ns: below this a reservation is not worth a timer interrupt */
/* The budget is handed out in reservations: a thread that is switched in (or ticks) reserves a stretch of CPU time from
   the group's budget in advance and gives back what it did not use. So the threads running on all CPUs together can
   never hold more than the budget, and the overshoot is bounded by timer latency, not by the number of CPUs. */
static u64 grp_unit(void) { u64 u = app_grp.quota / 2; return u < 1000000 ? 1000000 : u > 4000000 ? 4000000 : u; } /* every tick costs interrupt time that is charged too: not too small */
static void grp_charge(struct thread *t, u64 now) /* what t ran since its mark */
{
	grp_roll(now);
	if (!t->cap_mark || now < t->cap_mark) { t->cap_mark = now; return; } /* never marked: nothing to charge yet */
	u64 d = now - t->cap_mark;
	if (d > app_grp.period) d = app_grp.period; /* a stale mark (the group was configured while it ran) */
	t->cap_mark = now;
	app_grp.total_ns += d;
	t->grp_pused = grp_recent(t) + d;
	if (t->grp_gen != app_grp.gen) { t->grp_resv = 0; t->grp_gen = app_grp.gen; app_grp.used += d; return; } /* reserved in a past period */
	if (d <= t->grp_resv) t->grp_resv -= d; else { app_grp.used += d - t->grp_resv; t->grp_resv = 0; }
}
/* make sure t holds a reservation; returns it (0: the group is out of budget until the period ends) */
static u64 grp_reserve(struct thread *t, u64 now)
{
	grp_roll(now);
	if (t->grp_gen != app_grp.gen) { t->grp_resv = 0; t->grp_gen = app_grp.gen; }
	if (t->grp_resv >= GRP_MIN) return t->grp_resv;
	u64 rem = app_grp.quota > app_grp.used ? app_grp.quota - app_grp.used : 0;
	u64 s = MIN(grp_unit(), rem);
	if (rem < GRP_MIN) {
		/* The budget is gone, often within the first moments of the period: CPU hogs take it in a few large pieces. A thread
		   that wants little (a request passes through several of them) does not have to win that race: it gets an advance. */
		u64 light = GRP_LIGHT, recent = grp_recent(t), lim = app_grp.quota + GRP_LOAN;
		if (recent >= light || app_grp.used >= lim) return t->grp_resv;
		s = MIN(light - recent, lim - app_grp.used);
		if (s < GRP_MIN) return t->grp_resv;
	}
	app_grp.used += s; t->grp_resv += s;
	return t->grp_resv;
}
static void grp_release(struct thread *t) /* t stops running: give back what it did not use */
{
	if (t->grp_gen == app_grp.gen) app_grp.used -= MIN(app_grp.used, t->grp_resv);
	t->grp_resv = 0;
}

/* fold the time since cap_mark into the current period (a new period starts when the old one ends) */
static void cap_account(struct thread *t, u64 now)
{
	if (now >= t->cap_end) { t->cap_end = now + t->cap_period; t->cap_used = 0; t->cap_mark = now; }
	t->cap_used += now - t->cap_mark;
	t->cap_mark = now;
}

/* CPU time of the process (every thread but the idle ones) and of one thread, running slice included */
static u64 dead_cpu_ns;
static u64 cpu_so_far(struct thread *t) { return t->cpu_ns + (t->on_cpu >= 0 ? now_ns() - t->last_run : 0); }
u64 sched_process_ns(void)
{
	u64 f = irq_save(), n = dead_cpu_ns;
	for (struct thread *t = all_threads; t; t = t->all_next)
		if (t->state != T_DEAD && strcmp(t->name, "idle")) n += cpu_so_far(t);
	irq_restore(f);
	return n;
}
/* what the idle threads ran, all CPUs together */
u64 sched_idle_ns(void)
{
	u64 f = irq_save(), n = 0;
	for (int i = 0; i < smp_ncpu; i++) n += cpu_so_far(percpus[i].idle);
	irq_restore(f);
	return n;
}
u64 sched_thread_ns(int tid)
{
	u64 f = irq_save(), n = 0;
	for (struct thread *t = all_threads; t; t = t->all_next)
		if (t->tid == tid && t->state != T_DEAD) n = cpu_so_far(t);
	irq_restore(f);
	return n;
}

static void context_switch(struct thread *prev, struct thread *next)
{
	u64 now = now_ns();
	prev->cpu_ns += now - prev->last_run;
	if (prev->cap_period) cap_account(prev, now);
	else if (grp_member(prev)) { grp_charge(prev, now); grp_release(prev); }
	next->last_run = now;
	if (grp_member(next) && next != this_cpu()->idle) {
		next->cap_mark = now;
		u64 r = grp_reserve(next, now);
		timer_program(now + (r ? r : 1000)); /* no budget: the first tick throttles it */
	}
	if (next->cap_period && next != this_cpu()->idle) {
		next->cap_mark = now;
		if (now >= next->cap_end) { next->cap_end = now + next->cap_period; next->cap_used = 0; }
		/* interrupt when the quota of this period is used up */
		timer_program(now + (next->cap_quota > next->cap_used ? next->cap_quota - next->cap_used : 1000));
	}
	if (prev->is_user && prev->state != T_DEAD) {
		xsave(prev->fpu);
		__asm__ volatile("rdfsbase %0" : "=r"(prev->fsbase));
	}
	if (next->is_user) {
		xrstor(next->fpu);
		wrfsbase(next->fsbase);
	}
	struct percpu *c = this_cpu();
	/* An interrupt can take the idle thread off its CPU from the middle of idle_loop. The CPU is not idle from here on:
	   a shootdown that skipped it would leave this thread with stale translations of frames that are then reused. */
	if (next != c->idle) { u64 b = ~(1UL << c->id); idle_mask &= b; poll_mask &= b; waking_mask &= b; }
	if (c->tlb_flush_pending) { c->tlb_flush_pending = false; write_cr3(read_cr3()); } /* shootdown missed while idle */
	prev->on_cpu = -1; next->on_cpu = c->id;
	c->cur = next;
	c->kstack_top = next->kstack_top;
	tss_set_ist(next->istack_top, next->pfstack_top);
	stat_switches++;
	switch_to(&prev->ksp, next->ksp);
	/* back on prev */
	reap_zombie();
}

void schedule(void)
{
	struct thread *prev = current;
	struct thread *next = rq_pop();
	this_cpu()->need_resched = false;
	if (!next) {
		if (prev->state == T_RUNNABLE && prev != idle_thread) return;
		next = idle_thread;
	}
	if (next == prev) return;
	context_switch(prev, next);
}

void yield(void)
{
	u64 f = irq_save();
	if (rq_head) { rq_push(current); schedule(); }
	irq_restore(f);
}

void wake(struct thread *t, int reason)
{
	if (t->state != T_BLOCKED) return;
	/* remove from wait queue and sleeper list */
	if (t->waiting_on) {
		struct waitq *q = t->waiting_on;
		struct thread **pp = &q->head, *prev = NULL;
		while (*pp && *pp != t) { prev = *pp; pp = &(*pp)->next_wait; }
		if (*pp) { *pp = t->next_wait; if (q->tail == t) q->tail = prev; }
		t->waiting_on = NULL;
	}
	if (t->wake_at) {
		struct thread **pp = &sleepers;
		while (*pp && *pp != t) pp = &(*pp)->timer_next;
		if (*pp) *pp = t->timer_next;
		t->wake_at = 0;
	}
	t->wake_reason = reason;
	t->state = T_RUNNABLE;
	rq_push(t);
	sched_kick_cpu(t);
}

/* A thread has been put on the run queue: get a CPU to look at it. Prefer an idle CPU (IPI),
   else this CPU's own timeslice timer will rotate it in. Called with the lock held. */
static bool kicked_other;
/* A woken CPU often finds the queue empty again, because the waker blocked and took the thread itself. For so long after its
   wake-up it counts for the next thread as well; one that takes longer is waiting for the host. */
#define WAKING_NS 100000
static int pop64(u64 v) { int n = 0; while (v) { v &= v - 1; n++; } return n; }
void sched_kick_cpu(struct thread *t)
{
	(void)t;
	struct percpu *me = this_cpu();
	kicked_other = false;
	u64 others = idle_mask & ~(1UL << me->id) & online_mask;
	int queued = 0;
	for (struct thread *q = rq_head; q && queued < 8; q = q->next_run) queued++;
	u64 coming = 0, now = now_ns();
	for (u64 m = waking_mask & ~(1UL << me->id); m; m &= m - 1)
		if (now - percpus[__builtin_ctzl(m)].kicked_ns < WAKING_NS) coming |= m & -m;
	if (pop64((poll_mask | coming) & ~(1UL << me->id)) >= queued) { stat_poll_wakes++; kicked_other = true; } /* a CPU that polls or is on its way takes it */
	else if (others) {
		int j = __builtin_ctzl(others);
		idle_mask &= ~(1UL << j); /* one IPI per idle period */
		waking_mask |= 1UL << j; percpus[j].kicked_ns = now;
		ipi_resched(j);
		kicked_other = true;
	} else if (me->cur == me->idle) me->need_resched = true;
	else timer_program(now + TIMESLICE_NS);
}

static void sleeper_add(struct thread *t, u64 deadline)
{
	t->wake_at = deadline;
	struct thread **pp = &sleepers;
	while (*pp && (*pp)->wake_at <= deadline) pp = &(*pp)->timer_next;
	t->timer_next = *pp; *pp = t;
	if (sleepers == t) timer_program(deadline);
}

int block_on_timeout(struct waitq *q, u64 deadline)
{
	struct thread *t = current;
	t->state = T_BLOCKED;
	t->wake_reason = 0;
	if (q) {
		t->next_wait = NULL;
		if (q->tail) q->tail->next_wait = t; else q->head = t;
		q->tail = t;
		t->waiting_on = q;
	}
	if (deadline) sleeper_add(t, deadline);
	schedule();
	return t->wake_reason;
}
void block_on(struct waitq *q) { block_on_timeout(q, 0); }
void wake_one(struct waitq *q) { if (q->head) wake(q->head, 0); }
void wake_all(struct waitq *q) { while (q->head) wake(q->head, 0); }

/* Wakeup preemption for device-interrupt wakes (I/O-bound threads): the woken thread goes to the
   front of the run queue and preempts the current thread when the interrupt returns, instead of
   waiting for the current thread's timeslice to end. */
volatile u64 stat_wake_preempt;
void wake_preempt(struct thread *t)
{
	if (t->state != T_BLOCKED) return;
	wake(t, 0);
	struct thread **pp = &rq_head, *prev = NULL;
	while (*pp && *pp != t) { prev = *pp; pp = &(*pp)->next_run; }
	if (*pp && pp != &rq_head) {
		*pp = t->next_run;
		if (rq_tail == t) rq_tail = prev;
		t->next_run = rq_head; rq_head = t;
	}
	if (!kicked_other) this_cpu()->need_resched = true;
	stat_wake_preempt++;
}
void wake_all_preempt(struct waitq *q) { while (q->head) wake_preempt(q->head); }

void sleep_until(u64 deadline)
{
	u64 f = irq_save();
	while (now_ns() < deadline) {
		if (block_on_timeout(NULL, deadline) == 2) break;
	}
	irq_restore(f);
}

void ktimer_arm(struct ktimer *t, u64 deadline)
{
	u64 f = irq_save();
	if (t->armed) ktimer_cancel(t);
	t->deadline = deadline; t->armed = true;
	struct ktimer **pp = &ktimers;
	while (*pp && (*pp)->deadline <= deadline) pp = &(*pp)->next;
	t->next = *pp; *pp = t;
	if (ktimers == t) timer_program(deadline);
	irq_restore(f);
}
void ktimer_cancel(struct ktimer *t)
{
	u64 f = irq_save();
	struct ktimer **pp = &ktimers;
	while (*pp && *pp != t) pp = &(*pp)->next;
	if (*pp) *pp = t->next;
	t->armed = false;
	irq_restore(f);
}

static u64 next_deadline(u64 now)
{
	u64 next = ~0UL;
	if (sleepers) next = sleepers->wake_at;
	if (ktimers && ktimers->deadline < next) next = ktimers->deadline;
	if (rq_head && current != idle_thread) next = MIN(next, now + TIMESLICE_NS);
	return next;
}

/* timer interrupt (irqs off) */
void timers_check(u64 now)
{
	while (sleepers && sleepers->wake_at <= now) wake(sleepers, 1);
	while (ktimers && ktimers->deadline <= now) {
		struct ktimer *k = ktimers;
		ktimers = k->next; k->armed = false;
		k->fn();
	}
	u64 next = next_deadline(now);
	if (current != idle_thread && grp_member(current)) next = MIN(next, now + (current->grp_resv > 1000 ? current->grp_resv : 1000));
	if (next != ~0UL) timer_program(next);
}

/* end of an interrupt: preempt if needed (irqs off) */
void sched_tick(void)
{
	struct thread *t = current;
	struct percpu *c = this_cpu();
	if (t != idle_thread && grp_member(t)) {
		u64 now = now_ns();
		grp_charge(t, now);
		if (!grp_reserve(t, now)) {
			/* Out of budget until the period ends. Fairness: all throttled threads wake at the boundary and the first ones
			   reserve the whole budget, so a thread that wants a little (a request handler) would always be last behind
			   CPU hogs. The less a thread ran lately, the earlier it wakes (max-min fairness, 1/16 ns per ns used). */
			u64 delay = grp_recent(t) >> 4;
			if (delay > 500000) delay = 500000;
			app_grp.throttles++; grp_release(t);
			block_on_timeout(NULL, app_grp.end + delay);
			return;
		}
		{ u64 nd = next_deadline(now); u64 mine = now + t->grp_resv; timer_program(nd < mine ? nd : mine); } /* the handler ran before this tick: re-arm for the reservation */
	}
	if (t->cap_period && t != idle_thread) {
		u64 now = now_ns();
		cap_account(t, now);
		if (t->cap_used >= t->cap_quota) { /* out of quota: sleep until the next period */
			t->cap_throttles++;
			block_on_timeout(NULL, t->cap_end);
			return;
		}
	}
	if (!rq_head) return;
	if (t == idle_thread) { schedule(); return; }
	if (c->need_resched || now_ns() - t->last_run >= TIMESLICE_NS) {
		c->need_resched = false;
		rq_push(t);
		schedule();
	} else {
		timer_program(t->last_run + TIMESLICE_NS); /* poked by an IPI: look again at the end of the slice */
	}
}
void sched_kick(void) { this_cpu()->need_resched = true; }

void thread_exit_current(void)
{
	struct thread *t = current;
	cli();
	if (t->clear_child_tid) {
		*(u32 *)t->clear_child_tid = 0;
		futex_wake(t->clear_child_tid, 1, ~0u);
	}
	dead_cpu_ns += cpu_so_far(t);
	t->state = T_DEAD;
	wake_all(&t->exitq);
	reap_zombie();
	zombie = t;
	nr_threads--;
	schedule();
	panic("dead thread rescheduled");
}

struct thread *find_thread(int tid)
{
	for (struct thread *t = all_threads; t; t = t->all_next)
		if (t->tid == tid && t->state != T_DEAD) return t;
	return NULL;
}

void dump_threads(void)
{
	kprintf("threads (current %d):\n", current ? current->tid : -1);
	for (struct thread *t = all_threads; t; t = t->all_next) {
		if (t->state == T_DEAD) continue;
		kprintf("  %3d %-15s %s%s cpu %lu ms wq %p futex %lx wake_in %ld ms sys %ld\n", t->tid, t->comm,
			t->state == T_RUNNABLE ? "R" : "B", t->is_user ? " user" : "", t->cpu_ns / 1000000,
			t->waiting_on, t->futex_addr, t->wake_at ? (long)(t->wake_at - now_ns()) / 1000000 : -1,
			t->uregs ? (long)t->uregs->err : -1L);
	}
}

/* ---------------- futex ---------------- */
#define FUTEX_WAIT 0
#define FUTEX_WAKE 1
#define FUTEX_REQUEUE 3
#define FUTEX_CMP_REQUEUE 4
#define FUTEX_WAKE_OP 5
#define FUTEX_WAIT_BITSET 9
#define FUTEX_WAKE_BITSET 10
#define FUTEX_PRIVATE 128
#define FUTEX_CLOCK_REALTIME 256
#define EAGAIN 11
#define ETIMEDOUT 110
#define EINTR 4
#define ENOSYS 38

#define FUTEX_BUCKETS 256
static struct waitq futex_q[FUTEX_BUCKETS];
static struct waitq *fq(u64 a) { return &futex_q[(a >> 2) * 2654435761u % FUTEX_BUCKETS]; }

struct timespec { s64 sec, nsec; };

long futex_wake(u64 uaddr, int n, u32 bitset)
{
	struct waitq *q = fq(uaddr);
	int woken = 0;
	struct thread *t = q->head;
	while (t && woken < n) {
		struct thread *nx = t->next_wait;
		if (t->futex_addr == uaddr && (t->futex_bitset & bitset)) { wake(t, 0); woken++; }
		t = nx;
	}
	return woken;
}

static long futex_requeue(u64 uaddr, int nwake, int nreq, u64 uaddr2)
{
	long n = futex_wake(uaddr, nwake, ~0u);
	struct waitq *q = fq(uaddr), *q2 = fq(uaddr2);
	struct thread *t = q->head;
	while (t && nreq > 0) {
		struct thread *nx = t->next_wait;
		if (t->futex_addr == uaddr) {
			/* move t from q to q2 */
			struct thread **pp = &q->head, *prev = NULL;
			while (*pp != t) { prev = *pp; pp = &(*pp)->next_wait; }
			*pp = t->next_wait; if (q->tail == t) q->tail = prev;
			t->next_wait = NULL;
			if (q2->tail) q2->tail->next_wait = t; else q2->head = t;
			q2->tail = t; t->waiting_on = q2; t->futex_addr = uaddr2;
			nreq--; n++;
		}
		t = nx;
	}
	return n;
}

long sys_futex(u64 uaddr, int op, u32 val, u64 utime, u64 uaddr2, u32 val3)
{
	int cmd = op & 127;
	switch (cmd) {
	case FUTEX_WAIT:
	case FUTEX_WAIT_BITSET: {
		u32 bitset = cmd == FUTEX_WAIT ? ~0u : val3;
		if (!bitset) return -22;
		if (*(volatile u32 *)uaddr != val) return -EAGAIN;
		u64 deadline = 0;
		if (utime) {
			struct timespec *ts = (void *)utime;
			u64 ns = ts->sec * 1000000000UL + ts->nsec;
			if (cmd == FUTEX_WAIT) deadline = now_ns() + ns;
			else if (op & FUTEX_CLOCK_REALTIME) deadline = ns > wall_ns() ? now_ns() + (ns - wall_ns()) : now_ns();
			else deadline = ns;
			if (deadline == 0) deadline = 1;
			if (deadline <= now_ns()) return -ETIMEDOUT;
		}
		struct thread *t = current;
		t->futex_addr = uaddr; t->futex_bitset = bitset;
		if (t->sigpending & ~t->sigmask) return -EINTR;
		int r = block_on_timeout(fq(uaddr), deadline);
		t->futex_addr = 0;
		if (r == 1) return -ETIMEDOUT;
		if (r == 2) return -EINTR;
		return 0;
	}
	case FUTEX_WAKE:
		return futex_wake(uaddr, val, ~0u);
	case FUTEX_WAKE_BITSET:
		return futex_wake(uaddr, val, val3);
	case FUTEX_REQUEUE:
		return futex_requeue(uaddr, val, (int)utime, uaddr2);
	case FUTEX_CMP_REQUEUE:
		if (*(volatile u32 *)uaddr != val3) return -EAGAIN;
		return futex_requeue(uaddr, val, (int)utime, uaddr2);
	case FUTEX_WAKE_OP: {
		u32 opc = (val3 >> 28) & 7, cmp = (val3 >> 24) & 15;
		u32 oparg = (val3 >> 12) & 0xfff, cmparg = val3 & 0xfff;
		if ((val3 >> 31) & 1) oparg = 1u << oparg;
		volatile u32 *p2 = (u32 *)uaddr2;
		u32 old = *p2;
		switch (opc) { case 0: *p2 = oparg; break; case 1: *p2 = old + oparg; break; case 2: *p2 = old | oparg; break; case 3: *p2 = old & ~oparg; break; case 4: *p2 = old ^ oparg; break; }
		long n = futex_wake(uaddr, val, ~0u);
		bool c = false;
		switch (cmp) { case 0: c = old == cmparg; break; case 1: c = old != cmparg; break; case 2: c = (int)old < (int)cmparg; break; case 3: c = (int)old <= (int)cmparg; break; case 4: c = (int)old > (int)cmparg; break; case 5: c = (int)old >= (int)cmparg; break; }
		if (c) n += futex_wake(uaddr2, (int)utime, ~0u);
		return n;
	}
	}
	return -ENOSYS;
}
