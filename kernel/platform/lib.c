#include "kernel.h"

int verbose;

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
void *memmove(void *d, const void *s, size_t n)
{
	u8 *dd = d; const u8 *ss = s;
	if (dd == ss || n == 0) return d;
	if (dd < ss || dd >= ss + n) return memcpy(d, s, n);
	while (n--) dd[n] = ss[n];
	return d;
}
int memcmp(const void *a, const void *b, size_t n)
{
	const u8 *x = a, *y = b;
	for (size_t i = 0; i < n; i++) if (x[i] != y[i]) return x[i] - y[i];
	return 0;
}
size_t strlen(const char *s) { size_t n = 0; while (s[n]) n++; return n; }
int strcmp(const char *a, const char *b) { while (*a && *a == *b) a++, b++; return (u8)*a - (u8)*b; }
int strncmp(const char *a, const char *b, size_t n)
{
	for (; n; n--, a++, b++) { if (*a != *b || !*a) return (u8)*a - (u8)*b; }
	return 0;
}
char *strcpy(char *d, const char *s) { char *r = d; while ((*d++ = *s++)); return r; }
char *strchr(const char *s, int c) { for (; *s; s++) if (*s == c) return (char *)s; return c ? NULL : (char *)s; }
char *strstr(const char *h, const char *n)
{
	size_t l = strlen(n);
	for (; *h; h++) if (!strncmp(h, n, l)) return (char *)h;
	return NULL;
}
long strtol(const char *s, char **end, int base)
{
	long v = 0; int neg = 0;
	while (*s == ' ') s++;
	if (*s == '-') neg = 1, s++;
	if ((base == 0 || base == 16) && s[0] == '0' && (s[1] == 'x' || s[1] == 'X')) s += 2, base = 16;
	if (base == 0) base = 10;
	for (;; s++) {
		int d;
		if (*s >= '0' && *s <= '9') d = *s - '0';
		else if (*s >= 'a' && *s <= 'z') d = *s - 'a' + 10;
		else if (*s >= 'A' && *s <= 'Z') d = *s - 'A' + 10;
		else break;
		if (d >= base) break;
		v = v * base + d;
	}
	if (end) *end = (char *)s;
	return neg ? -v : v;
}

/* ---- printf ---- */
static void out_c(char *buf, size_t size, size_t *pos, char c)
{
	if (*pos + 1 < size) buf[*pos] = c;
	(*pos)++;
}
static void out_num(char *buf, size_t size, size_t *pos, u64 v, int base, int width, int zero, int neg, int upper)
{
	char tmp[32]; int n = 0;
	const char *dig = upper ? "0123456789ABCDEF" : "0123456789abcdef";
	do { tmp[n++] = dig[v % base]; v /= base; } while (v);
	if (neg) width--;
	if (neg && zero) out_c(buf, size, pos, '-');
	for (int i = n; i < width; i++) out_c(buf, size, pos, zero ? '0' : ' ');
	if (neg && !zero) out_c(buf, size, pos, '-');
	while (n) out_c(buf, size, pos, tmp[--n]);
}
int vsnprintf(char *buf, size_t size, const char *fmt, va_list ap)
{
	size_t pos = 0;
	for (; *fmt; fmt++) {
		if (*fmt != '%') { out_c(buf, size, &pos, *fmt); continue; }
		fmt++;
		int zero = 0, width = 0, lng = 0, left = 0, prec = -1;
		if (*fmt == '-') left = 1, fmt++;
		if (*fmt == '0') zero = 1, fmt++;
		if (*fmt == '*') { width = va_arg(ap, int); fmt++; }
		while (*fmt >= '0' && *fmt <= '9') width = width * 10 + (*fmt++ - '0');
		if (*fmt == '.') { fmt++; prec = 0; if (*fmt == '*') { prec = va_arg(ap, int); fmt++; } while (*fmt >= '0' && *fmt <= '9') prec = prec * 10 + (*fmt++ - '0'); }
		while (*fmt == 'l' || *fmt == 'z' || *fmt == 'h' || *fmt == 'L' || *fmt == 'j' || *fmt == 't') { if (*fmt == 'l' || *fmt == 'z' || *fmt == 'j' || *fmt == 't') lng++; fmt++; }
		switch (*fmt) {
		case 'd': case 'i': {
			s64 v = lng ? va_arg(ap, s64) : va_arg(ap, int);
			out_num(buf, size, &pos, v < 0 ? -(u64)v : (u64)v, 10, width, zero, v < 0, 0);
			break;
		}
		case 'u': out_num(buf, size, &pos, lng ? va_arg(ap, u64) : va_arg(ap, unsigned), 10, width, zero, 0, 0); break;
		case 'x': out_num(buf, size, &pos, lng ? va_arg(ap, u64) : va_arg(ap, unsigned), 16, width, zero, 0, 0); break;
		case 'X': out_num(buf, size, &pos, lng ? va_arg(ap, u64) : va_arg(ap, unsigned), 16, width, zero, 0, 1); break;
		case 'p': out_c(buf, size, &pos, '0'); out_c(buf, size, &pos, 'x'); out_num(buf, size, &pos, (u64)va_arg(ap, void *), 16, width, zero, 0, 0); break;
		case 'c': out_c(buf, size, &pos, (char)va_arg(ap, int)); break;
		case 's': {
			const char *s = va_arg(ap, const char *);
			if (!s) s = "(null)";
			int l = strlen(s);
			if (prec >= 0 && l > prec) l = prec;
			if (!left) for (int i = l; i < width; i++) out_c(buf, size, &pos, ' ');
			for (int i = 0; i < l; i++) out_c(buf, size, &pos, s[i]);
			if (left) for (int i = l; i < width; i++) out_c(buf, size, &pos, ' ');
			break;
		}
		case '%': out_c(buf, size, &pos, '%'); break;
		default: out_c(buf, size, &pos, '%'); out_c(buf, size, &pos, *fmt); break;
		}
	}
	if (size) buf[pos < size ? pos : size - 1] = 0;
	return pos;
}
int snprintf(char *buf, size_t size, const char *fmt, ...)
{
	va_list ap; va_start(ap, fmt);
	int r = vsnprintf(buf, size, fmt, ap);
	va_end(ap);
	return r;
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
static void serial_putc(char c)
{
	while (!(inb(COM1 + 5) & 0x20)) cpu_relax();
	outb(COM1, c);
}
void console_write(const char *s, size_t n)
{
	u64 f = irq_save();
	for (size_t i = 0; i < n; i++) {
		if (s[i] == '\n') serial_putc('\r');
		serial_putc(s[i]);
	}
	fbcon_write(s, n);
	irq_restore(f);
}
int kprintf(const char *fmt, ...)
{
	char buf[512];
	va_list ap; va_start(ap, fmt);
	int n = vsnprintf(buf, sizeof buf, fmt, ap);
	va_end(ap);
	console_write(buf, MIN((size_t)n, sizeof buf - 1));
	return n;
}

bool reboot_on_failure; /* jv.reboot=1 */
void poweroff(int code)
{
	if (code && reboot_on_failure) {
		kprintf("jvmos: failed (%d), restarting the machine in 3 s\n", code);
		for (u64 end = now_ns() + 3000000000UL; now_ns() < end;) __builtin_ia32_pause();
		outb(0xcf9, 0x06); /* PC reset control */
		outb(0x64, 0xfe);  /* keyboard controller */
		struct { u16 limit; u64 base; } __attribute__((packed)) none = { 0, 0 };
		__asm__ volatile("cli; lidt %0; int3" :: "m"(none)); /* triple fault: always resets */
	}
	/* isa-debug-exit (iobase 0xf4): qemu exits with (code << 1) | 1 */
	outb(0xf4, (u8)code);
	kprintf("jvmos: halted, the machine can be switched off\n"); /* no such device: a PC; the screen stays */
	for (;;) { cli(); __asm__ volatile("hlt"); }
}
/* only the first CPU to crash reports; the others stop, so that the report stays readable (on the screen of a PC it is all
   there is) */
void crash_lock(void)
{
	static int owner = -1;
	int me = this_cpu()->id, free = -1;
	cli();
	if (!__atomic_compare_exchange_n(&owner, &free, me, false, __ATOMIC_SEQ_CST, __ATOMIC_SEQ_CST) && free != me)
		for (;;) __asm__ volatile("hlt");
}
void panic(const char *fmt, ...)
{
	char buf[512];
	crash_lock();
	va_list ap; va_start(ap, fmt);
	vsnprintf(buf, sizeof buf, fmt, ap);
	va_end(ap);
	kprintf("\n*** jvmos panic: %s\n", buf);
	dump_threads();
	poweroff(0x7f);
}
