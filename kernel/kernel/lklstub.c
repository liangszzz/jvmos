/* Stand-ins for the LKL entry points, linked into jkern-c.elf: the form C kernel contains no
 * Linux code at all. Booting it without jk.nolkl=1 stops with a clear message. */
#include "kernel.h"

int lkl_mem_mb, lkl_loglevel;
volatile u64 stat_lkl_syscalls;
u64 irq_watchdog_ns;
void lkl_tls_destroy(struct thread *t) { }
u64 java_dev_base; /* jk.javadev=: the virtio device that Java drives */

void lkl_boot(const char *devices) { panic("this kernel was built without LKL: boot it with jk.nolkl=1"); }
long lkl_sys(long nr, long a, long b, long c, long d, long e, long f) { return -38; }
long lkl_syscall(long no, long *params) { return -38; }
void lkl_irq_raise(int irq) { }
int lkl_trigger_irq(int irq) { return 0; }
void dump_devices(void) { }
