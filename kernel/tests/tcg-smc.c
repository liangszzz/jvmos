/* A bug of QEMU's software emulation (seen with 8.2.2 and 10.2.1, -accel tcg,thread=multi), not of jvmos: after two CPUs
   met in one page of code, one changing a function while the other runs its neighbour for the first time, later changes to
   that page can go unnoticed and the old instructions keep running. A JVM changes code all the time (the GC moves objects
   whose addresses are in it). On a real CPU and with thread=single the count here is 0; a JVM still crashes now and then
   with thread=single, on Linux too, for a reason not found (docs/history.md). Run it in a Linux guest with two CPUs:
     gcc -O2 -static -pthread tests/tcg-smc.c -o /tmp/tcg-smc && /tmp/tcg-smc 10 */
#define _GNU_SOURCE
#include <pthread.h>
#include <sched.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <stdint.h>
#include <sys/mman.h>
#include <time.h>
static volatile uint8_t *pg; static _Atomic uint32_t phase, ack; static uint32_t got1, got2; static int secs;
static void pin(int c) { cpu_set_t s; CPU_ZERO(&s); CPU_SET(c, &s); sched_setaffinity(0, sizeof s, &s); }
static void ser(void) { uint32_t a = 0, b, c = 0, d; __asm__ volatile("cpuid" : "+a"(a), "=b"(b), "+c"(c), "=d"(d)); }
// f1 at 0, f2 at 1024 of one page. A: runs f2 for the first time since it was changed, just while B changes f1 (which A ran before).
// Then B changes f2 and A runs it: the new constant has to come out.
static uint32_t (*f1)(void), (*f2)(void);
static void spin(uint32_t n) { while (n--) __asm__ volatile("" ::: "memory"); }
static void *runner(void *x) { (void)x; pin(1);
	for (uint32_t p = 1;; p += 3) {
		while (phase != p) if (phase == ~0u) return 0;
		ser(); f1(); ack = p;
		while (phase != p + 1);
		spin((p * 7) & 255); got1 = f2(); ack = p + 1;
		while (phase != p + 2);
		ser(); got2 = f2(); ack = p + 2;
	} }
int main(int c, char **v) { secs = c > 1 ? atoi(v[1]) : 20; pin(0);
	pg = mmap(0, 4096, 7, MAP_PRIVATE | MAP_ANONYMOUS, -1, 0);
	pg[0] = pg[1024] = 0xb8; pg[5] = pg[1029] = 0xc3;
	f1 = (void *)pg; f2 = (void *)(pg + 1024); volatile uint32_t *i1 = (uint32_t *)(pg + 1), *i2 = (uint32_t *)(pg + 1025);
	pthread_t t; pthread_create(&t, 0, runner, 0);
	time_t end = time(0) + secs; uint32_t n = 0, s2 = 0;
	for (uint32_t p = 1; time(0) < end; p += 3, n++) {
		*i2 = p; phase = p; while (ack != p);
		phase = p + 1; spin((n * 13) & 1023); *i1 = p; while (ack != p + 1);
		*i2 = p + 2; phase = p + 2; while (ack != p + 2);
		if (got2 != p + 2) { s2++; if (*i2 != p + 2) puts("memory is old too"); }
	}
	phase = ~0u; pthread_join(t, 0);
	printf("SMC2 rounds %u, ran the old instruction although memory had the new one: %u\n", n, s2); return 0; }
