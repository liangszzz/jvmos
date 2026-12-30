/* arm64 uses Linux's generic system call numbers, the shared code the ones of x86-64: translate.
 * The calls that arm64 does not have (open, stat, fork ...) all have an "at" form, which both have. */
#define NO_SYS 511 /* nothing has this number: ENOSYS */
static const u16 sysmap[] = {
	[17] = 79 /* getcwd */, [19] = 290 /* eventfd2 */, [20] = 291 /* epoll_create1 */, [21] = 233, [22] = 281 /* epoll_pwait */,
	[23] = 32 /* dup */, [24] = 292 /* dup3 */, [25] = 72 /* fcntl */, [26] = 294 /* inotify_init1 */, [27] = 254, [28] = 255,
	[29] = 16 /* ioctl */, [32] = 73 /* flock */, [34] = 258 /* mkdirat */, [35] = 263 /* unlinkat */, [36] = 266 /* symlinkat */,
	[37] = 265 /* linkat */, [38] = 264 /* renameat */, [43] = 137 /* statfs */, [44] = 138, [45] = 76 /* truncate */, [46] = 77,
	[47] = 285 /* fallocate */, [48] = 269 /* faccessat */, [49] = 80 /* chdir */, [50] = 81 /* fchdir */, [52] = 91 /* fchmod */,
	[53] = 268 /* fchmodat */, [54] = 260 /* fchownat */, [55] = 93 /* fchown */, [56] = 257 /* openat */, [57] = 3 /* close */,
	[59] = 293 /* pipe2 */, [61] = 217 /* getdents64 */, [62] = 8 /* lseek */, [63] = 0x8000 /* read: 0 */, [64] = 1 /* write */,
	[65] = 19 /* readv */, [66] = 20, [67] = 17 /* pread64 */, [68] = 18, [69] = 295 /* preadv */, [70] = 296, [71] = 40 /* sendfile */,
	[72] = 270 /* pselect6 */, [73] = 271 /* ppoll */, [78] = 267 /* readlinkat */, [79] = 262 /* newfstatat */, [80] = 5 /* fstat */,
	[81] = 162 /* sync */, [82] = 74 /* fsync */, [83] = 75, [88] = 280 /* utimensat */, [90] = 125 /* capget */, [91] = 126,
	[92] = 135 /* personality */, [93] = 60 /* exit */, [94] = 231 /* exit_group */, [96] = 218 /* set_tid_address */,
	[98] = 202 /* futex */, [99] = 273 /* set_robust_list */, [101] = 35 /* nanosleep */, [113] = 228 /* clock_gettime */,
	[114] = 229, [115] = 230 /* clock_nanosleep */, [119] = 144 /* sched_setscheduler */, [120] = 145, [121] = 143 /* sched_getparam */,
	[122] = 203 /* sched_setaffinity */, [123] = 204, [124] = 24 /* sched_yield */, [129] = 62 /* kill */, [130] = 200 /* tkill */,
	[131] = 234 /* tgkill */, [132] = 131 /* sigaltstack */, [133] = 130 /* rt_sigsuspend */, [134] = 13 /* rt_sigaction */,
	[135] = 14 /* rt_sigprocmask */, [136] = 127 /* rt_sigpending */, [139] = 15 /* rt_sigreturn */, [140] = 141 /* setpriority */,
	[141] = 140, [144] = 106 /* setgid */, [146] = 105 /* setuid */, [153] = 100 /* times */, [154] = 109 /* setpgid */,
	[155] = 121, [157] = 112 /* setsid */, [158] = 115 /* getgroups */, [160] = 63 /* uname */, [163] = 97 /* getrlimit */,
	[164] = 160, [165] = 98 /* getrusage */, [166] = 95 /* umask */, [167] = 157 /* prctl */, [168] = 309 /* getcpu */,
	[169] = 96 /* gettimeofday */, [172] = 39 /* getpid */, [173] = 110, [174] = 102 /* getuid */, [175] = 107, [176] = 104, [177] = 108,
	[178] = 186 /* gettid */, [179] = 99 /* sysinfo */, [198] = 41 /* socket */, [199] = 53 /* socketpair */, [200] = 49 /* bind */,
	[201] = 50, [202] = 43 /* accept */, [203] = 42 /* connect */, [204] = 51, [205] = 52, [206] = 44 /* sendto */, [207] = 45,
	[208] = 54 /* setsockopt */, [209] = 55, [210] = 48 /* shutdown */, [211] = 46 /* sendmsg */, [212] = 47, [214] = 12 /* brk */,
	[215] = 11 /* munmap */, [216] = 25 /* mremap */, [220] = 56 /* clone */, [221] = 59 /* execve */, [222] = 9 /* mmap */,
	[226] = 10 /* mprotect */, [227] = 26 /* msync */, [228] = 149 /* mlock */, [229] = 150, [230] = 151, [231] = 152,
	[232] = 27 /* mincore */, [233] = 28 /* madvise */, [242] = 288 /* accept4 */, [260] = 61 /* wait4 */, [261] = 302 /* prlimit64 */,
	[276] = 316 /* renameat2 */, [278] = 318 /* getrandom */, [279] = 319 /* memfd_create */, [283] = 324 /* membarrier */,
	[291] = 332 /* statx */, [293] = 334 /* rseq */,
};
static inline u64 syscall_nr(u64 nr, long *a)
{
	if (nr >= 424) return nr; /* the same everywhere since Linux 5.1; and the platform's own, from 1000 */
	u64 x = nr < ARRAY_SIZE(sysmap) && sysmap[nr] ? sysmap[nr] & 0x7fff : NO_SYS;
	if (nr == 220) { long tls = a[3]; a[3] = a[4]; a[4] = tls; } /* clone(flags, stack, ptid, tls, ctid) */
	return x;
}
