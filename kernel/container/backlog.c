/* Preloaded into QEMU: what its user network (libslirp) lacks when it listens for a container's ports.
 *
 * The queue: it asks for one of one connection. When several clients connect at the same moment, the kernel drops the others'
 * handshakes, and they wait a second and more to try again.
 *
 * IPv6: QEMU forwards ports of IPv4 addresses only. So a socket it binds to a port of every IPv4 address is exchanged here for
 * one that takes both. The user network goes on seeing IPv4: an IPv6 client appears under an address of 198.18.0.0/15 that
 * stands for it, one for each (two clients may use the same port), and what is sent there goes to the client. */
#define _GNU_SOURCE
#include <arpa/inet.h>
#include <errno.h>
#include <fcntl.h>
#include <netinet/in.h>
#include <string.h>
#include <sys/socket.h>
#include <sys/syscall.h>
#include <unistd.h>

int listen(int fd, int queue) { return syscall(SYS_listen, fd, queue < 4096 ? 4096 : queue); } /* somaxconn still limits it */

#define FDS 65536
#define PEERS 65536
#define STANDS_FOR 0xc6120000u
static unsigned char both[FDS]; /* descriptors of exchanged sockets; only QEMU's main thread uses them */
static struct in6_addr peers[PEERS];

static int exchanged(int fd) { return fd >= 0 && fd < FDS && both[fd]; }

static unsigned stand_in(const struct in6_addr *a)
{
	static const struct in6_addr none;
	unsigned h = 2166136261u;
	for (int i = 0; i < 16; i++) h = (h ^ a->s6_addr[i]) * 16777619u;
	h ^= h >> 16;
	for (int i = 0; i < 64; i++) {
		struct in6_addr *p = &peers[(h + i) % PEERS];
		if (!memcmp(p, &none, 16)) *p = *a;
		if (!memcmp(p, a, 16)) return STANDS_FOR + (h + i) % PEERS;
	}
	peers[h % PEERS] = *a; /* full: one that has not been seen for long, most likely */
	return STANDS_FOR + h % PEERS;
}

/* The address the kernel gave in `six`, as the user network knows it. */
static void as_ipv4(const struct sockaddr_in6 *six, struct sockaddr *to, socklen_t *len)
{
	struct sockaddr_in a = { .sin_family = AF_INET, .sin_port = six->sin6_port };
	if (IN6_IS_ADDR_V4MAPPED(&six->sin6_addr)) memcpy(&a.sin_addr, six->sin6_addr.s6_addr + 12, 4);
	else if (!IN6_IS_ADDR_UNSPECIFIED(&six->sin6_addr)) a.sin_addr.s_addr = htonl(stand_in(&six->sin6_addr));
	if (!to || !len) return;
	memcpy(to, &a, *len < sizeof a ? *len : sizeof a);
	*len = sizeof a;
}

int bind(int fd, const struct sockaddr *addr, socklen_t len)
{
	const struct sockaddr_in *a = (const void *)addr;
	int type, on = 1, off = 0;
	socklen_t n = sizeof type;
	if (fd >= 0 && fd < FDS && len >= sizeof *a && a->sin_family == AF_INET && a->sin_port && a->sin_addr.s_addr == INADDR_ANY
	    && !getsockopt(fd, SOL_SOCKET, SO_TYPE, &type, &n)) {
		struct sockaddr_in6 any = { .sin6_family = AF_INET6, .sin6_port = a->sin_port };
		int s = socket(AF_INET6, type | SOCK_CLOEXEC, 0);
		if (s >= 0) {
			int ok = !setsockopt(s, IPPROTO_IPV6, IPV6_V6ONLY, &off, sizeof off)
				&& (type != SOCK_STREAM || !setsockopt(s, SOL_SOCKET, SO_REUSEADDR, &on, sizeof on))
				&& !syscall(SYS_bind, s, &any, sizeof any)
				&& !fcntl(s, F_SETFL, fcntl(fd, F_GETFL)) && dup3(s, fd, O_CLOEXEC) == fd;
			syscall(SYS_close, s);
			if (ok) { both[fd] = 1; return 0; }
		}
	}
	return syscall(SYS_bind, fd, addr, len); /* no IPv6 here, or the port is taken there: IPv4 alone */
}

int close(int fd)
{
	if (exchanged(fd)) both[fd] = 0;
	return syscall(SYS_close, fd);
}

int getsockname(int fd, struct sockaddr *restrict addr, socklen_t *restrict len)
{
	if (!exchanged(fd)) return syscall(SYS_getsockname, fd, addr, len);
	struct sockaddr_in6 six;
	socklen_t n = sizeof six;
	int r = syscall(SYS_getsockname, fd, &six, &n);
	if (!r) as_ipv4(&six, addr, len);
	return r;
}

int accept(int fd, struct sockaddr *restrict addr, socklen_t *restrict len)
{
	if (!exchanged(fd)) return syscall(SYS_accept, fd, addr, len);
	struct sockaddr_in6 six;
	socklen_t n = sizeof six;
	int r = syscall(SYS_accept, fd, &six, &n);
	if (r >= 0) as_ipv4(&six, addr, len);
	return r;
}

ssize_t recvfrom(int fd, void *restrict b, size_t size, int flags, struct sockaddr *restrict addr, socklen_t *restrict len)
{
	if (!exchanged(fd)) return syscall(SYS_recvfrom, fd, b, size, flags, addr, len);
	struct sockaddr_in6 six = { 0 };
	socklen_t n = sizeof six;
	ssize_t r = syscall(SYS_recvfrom, fd, b, size, flags, &six, &n);
	if (r >= 0) as_ipv4(&six, addr, len);
	return r;
}

ssize_t sendto(int fd, const void *b, size_t size, int flags, const struct sockaddr *addr, socklen_t len)
{
	const struct sockaddr_in *a = (const void *)addr;
	if (!exchanged(fd) || !addr || len < sizeof *a || a->sin_family != AF_INET) return syscall(SYS_sendto, fd, b, size, flags, addr, len);
	struct sockaddr_in6 six = { .sin6_family = AF_INET6, .sin6_port = a->sin_port };
	unsigned v4 = ntohl(a->sin_addr.s_addr);
	if (v4 - STANDS_FOR < PEERS && memcmp(&peers[v4 - STANDS_FOR], &six.sin6_addr, 16)) six.sin6_addr = peers[v4 - STANDS_FOR];
	else {
		six.sin6_addr.s6_addr[10] = six.sin6_addr.s6_addr[11] = 0xff;
		memcpy(six.sin6_addr.s6_addr + 12, &a->sin_addr, 4);
	}
	return syscall(SYS_sendto, fd, b, size, flags, &six, sizeof six);
}
