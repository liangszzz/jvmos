/* Preloaded into QEMU. Its user network listens for a forwarded port with a queue of one connection: when several clients
 * connect at the same moment, the kernel drops the others' handshakes, and they wait a second and more to try again. */
#include <sys/syscall.h>
#include <unistd.h>
int listen(int fd, int queue) { return syscall(SYS_listen, fd, queue < 4096 ? 4096 : queue); } /* somaxconn still limits it */
