/* jvmos arm64: boot, exception vectors, context switch, string operations */

#define FRAME 288
#define F_SP 248
#define F_PC 256
#define F_ESR 272

/* MAIR: 0 = normal write-back, 1 = device nGnRE, 2 = normal non-cacheable (write-combining) */
#define MAIR 0x4404ff
/* TCR: 48-bit TTBR0, 4 KiB granule, walks write-back inner shareable, no TTBR1; the PA size is added from ID_AA64MMFR0 */
#define TCR (16 | 1 << 8 | 1 << 10 | 3 << 12 | 1 << 23)
/* SCTLR: the RES1 bits, MMU, data and instruction cache, SP alignment check */
#define SCTLR (0x30d00800 | 1 << 0 | 1 << 2 | 1 << 3 | 1 << 12)

	.section .boot, "ax"
	.globl image_head
	.hidden image_head, image_size, text_size, data_offset, data_file_size, data_size
/* One file, two ways in: a Linux arm64 Image (QEMU -kernel passes the device tree in x0) and a PE executable that UEFI
   firmware starts. "MZ" is also a harmless instruction. The kernel runs wherever it is loaded (4 KiB aligned, below 64 GiB). */
image_head:
	ccmp x18, #0, #0xd, pl          /* "MZ" */
	b primary_entry
	.quad 0                         /* text_offset */
	.long image_size, 0
	.quad 0xa                       /* little endian, 4 KiB pages, anywhere in RAM */
	.quad 0, 0, 0
	.ascii "ARM\x64"
	.long pe_header - image_head
	.align 3
pe_header:
	.ascii "PE\0\0"
	.short 0xaa64, 2                /* ARM64, two sections */
	.long 0, 0, 0
	.short section_table - optional_header, 0x206
optional_header:
	.short 0x20b
	.byte 2, 20
	.long text_size, data_file_size, 0
	.long efi_entry - image_head
	.long 0x1000                    /* base of code */
	.quad 0                         /* image base */
	.long 0x1000, 0x200             /* section and file alignment */
	.short 0, 0, 0, 0, 0, 0
	.long 0, image_size, 0x1000, 0
	.short 10, 0                    /* EFI application */
	.quad 0, 0, 0, 0
	.long 0, 6
	.quad 0, 0, 0, 0, 0, 0
section_table:
	.ascii ".text\0\0\0"
	.long text_size, 0x1000, text_size, 0x1000, 0, 0
	.short 0, 0
	.long 0x60000020                /* code, read, execute */
	.ascii ".data\0\0\0"
	.long data_size, data_offset, data_file_size, data_offset, 0, 0
	.short 0, 0
	.long 0xc0000040                /* data, read, write */
	.org image_head + 0x1000

/* absolute addresses in the data: add where we are. x0 is kept; uses x9-x14. Repeating it changes nothing. */
relocate:
	adrp x9, image_head
	adrp x10, rela_start
	add x10, x10, :lo12:rela_start
	adrp x11, rela_end
	add x11, x11, :lo12:rela_end
1:	cmp x10, x11
	b.hs 2f
	ldp x12, x13, [x10], #24
	ldur x14, [x10, #-8]
	cmp w13, #1027                  /* R_AARCH64_RELATIVE */
	b.ne 1b
	add x14, x14, x9
	str x14, [x9, x12]
	b 1b
2:	ret

/* UEFI starts the program here: x0 = image handle, x1 = system table; MMU and caches on, on the firmware's stack */
efi_entry:
	stp x29, x30, [sp, #-32]!
	mov x29, sp
	stp x19, x20, [sp, #16]
	mov x19, x0
	bl relocate
	mov x0, x19
	bl efi_main                     /* returns 0 once the firmware is out of the way, or an error for it */
	cbnz x0, 9f
	msr daifset, #0xf
	/* everything to memory, then on without MMU and caches, as the direct boot starts */
	adrp x1, image_head
	adrp x2, kernel_end
1:	dc civac, x1
	add x1, x1, #64
	cmp x1, x2
	b.lo 1b
	dsb sy
	ic iallu
	dsb sy
	isb
	mrs x9, CurrentEL
	cmp x9, #8
	b.eq 2f
	mrs x9, sctlr_el1
	bic x9, x9, #1
	bic x9, x9, #4
	bic x9, x9, #0x1000
	msr sctlr_el1, x9
	b 3f
2:	mrs x9, sctlr_el2
	bic x9, x9, #1
	bic x9, x9, #4
	bic x9, x9, #0x1000
	msr sctlr_el2, x9
3:	isb
	mov x0, xzr                     /* no device tree: efi_main has filled in "machine" */
	b primary_entry
9:	ldp x19, x20, [sp, #16]
	ldp x29, x30, [sp], #32
	ret

/* down to EL1 if a hypervisor-capable machine starts us at EL2 */
to_el1:
	mrs x9, CurrentEL
	cmp x9, #8
	b.ne 1f
	mov x9, #(1 << 31)              /* EL1 is AArch64 */
	msr hcr_el2, x9
	mrs x9, cnthctl_el2
	orr x9, x9, #3
	msr cnthctl_el2, x9
	msr cntvoff_el2, xzr
	mov x9, #0x33ff
	msr cptr_el2, x9
	mrs x9, S3_4_C12_C9_5           /* ICC_SRE_EL2: EL1 may use the GIC system registers */
	mov x10, #9
	orr x9, x9, x10
	msr S3_4_C12_C9_5, x9
	isb
	mrs x9, midr_el1
	msr vpidr_el2, x9
	mrs x9, mpidr_el1
	msr vmpidr_el2, x9
	mov x9, #0x3c5
	msr spsr_el2, x9
	msr elr_el2, x30
	eret
1:	ret

/* registers of a CPU, MMU on with the boot page tables. Uses x9-x11. */
cpu_setup:
	ldr x9, =MAIR
	msr mair_el1, x9
	ldr x9, =TCR
	mrs x10, id_aa64mmfr0_el1
	and x10, x10, #7
	cmp x10, #5
	mov x11, #5
	csel x10, x10, x11, lo
	orr x9, x9, x10, lsl #32
	msr tcr_el1, x9
	adrp x9, boot_l0
	msr ttbr0_el1, x9
	mov x9, #(3 << 20)              /* FP and SIMD */
	msr cpacr_el1, x9
	msr mdscr_el1, xzr
	msr tpidrro_el0, xzr
	msr tpidr_el0, xzr
	adrp x9, vectors
	add x9, x9, :lo12:vectors
	msr vbar_el1, x9
	ic iallu
	tlbi vmalle1
	dsb sy
	isb
	ldr x9, =SCTLR
	msr sctlr_el1, x9
	isb
	ret

primary_entry:
	msr daifset, #0xf
	mov x19, x0
	bl to_el1
	msr spsel, #1
	bl relocate
	/* clear .bss (the page tables are in it); nothing of it may linger in a cache once the MMU is on */
	adrp x1, bss_start
	adrp x2, kernel_end
1:	stp xzr, xzr, [x1], #16
	cmp x1, x2
	b.lo 1b
	/* identity map: the GiB or two the kernel is in (arch_map_ram adds the rest), 0x08000000..0x10000000 devices (GIC, UART, RTC, virtio-mmio).
	   Address 0 stays unmapped, as HotSpot's implicit null checks need it. */
	adrp x1, boot_l0
	adrp x2, boot_l1
	orr x3, x2, #3
	str x3, [x1]
	adrp x4, boot_l2_dev
	orr x3, x4, #3
	str x3, [x2]
	adrp x5, image_head
	adrp x6, kernel_end
	sub x6, x6, #1
	lsr x5, x5, #30
	lsr x6, x6, #30
5:	ldr x3, =(1 | 3 << 8 | 1 << 10 | 1 << 54)
	orr x3, x3, x5, lsl #30
	str x3, [x2, x5, lsl #3]
	add x5, x5, #1
	cmp x5, x6
	b.ls 5b
	add x4, x4, #(64 * 8)
	ldr x3, =(0x08000000 | 1 | 1 << 2 | 1 << 10 | 1 << 53 | 1 << 54)
	mov x5, #64
2:	str x3, [x4], #8
	add x3, x3, #0x200000
	subs x5, x5, #1
	b.ne 2b
	dsb sy
	adrp x1, bss_start
	adrp x2, kernel_end
3:	dc ivac, x1
	add x1, x1, #64
	cmp x1, x2
	b.lo 3b
	dsb sy
	bl cpu_setup
	adrp x9, boot_stack_top
	mov sp, x9
	mov x29, xzr
	mov x30, xzr
	mov x0, x19
	bl kmain
4:	wfi
	b 4b

/* started by PSCI CPU_ON with the CPU number in x0 */
	.globl secondary_entry
secondary_entry:
	msr daifset, #0xf
	mov x19, x0
	bl to_el1
	msr spsel, #1
	bl cpu_setup
	adrp x9, ap_stacks
	add x9, x9, :lo12:ap_stacks
	ldr x9, [x9, x19, lsl #3]
	mov sp, x9
	mov x29, xzr
	mov x0, x19
	adrp x9, ap_main
	add x9, x9, :lo12:ap_main
	br x9
	.ltorg

	.section .bss
	.align 12
	.globl boot_l0, boot_l1
boot_l0: .skip 4096
boot_l1: .skip 4096
boot_l2_dev: .skip 4096
boot_stack: .skip 65536
	.globl boot_stack_top
boot_stack_top:

/* ------------------------------------------------------------------ */
	.text

.macro VENTRY target
	.align 7
	sub sp, sp, #FRAME
	stp x0, x1, [sp]
	stp x2, x3, [sp, #16]
	b \target
.endm

	.align 11
	.globl vectors
vectors:
	/* from code that runs on SP_EL0: the JVM */
	VENTRY sync_user
	VENTRY irq_user
	VENTRY bad_exception
	VENTRY bad_exception
	/* from the kernel itself */
	VENTRY sync_kernel
	VENTRY irq_kernel
	VENTRY bad_exception
	VENTRY bad_exception
	/* from EL0: never used */
	.rept 8
	VENTRY bad_exception
	.endr

.macro SAVE user
	stp x4, x5, [sp, #32]
	stp x6, x7, [sp, #48]
	stp x8, x9, [sp, #64]
	stp x10, x11, [sp, #80]
	stp x12, x13, [sp, #96]
	stp x14, x15, [sp, #112]
	stp x16, x17, [sp, #128]
	stp x18, x19, [sp, #144]
	stp x20, x21, [sp, #160]
	stp x22, x23, [sp, #176]
	stp x24, x25, [sp, #192]
	stp x26, x27, [sp, #208]
	stp x28, x29, [sp, #224]
.if \user
	mrs x20, sp_el0
.else
	add x20, sp, #FRAME
.endif
	mrs x21, elr_el1
	mrs x22, spsr_el1
	mrs x23, esr_el1
	mrs x24, far_el1
	stp x30, x20, [sp, #240]
	stp x21, x22, [sp, #F_PC]
	stp x23, x8, [sp, #F_ESR]
.endm

sync_user:
	SAVE 1
	lsr x9, x23, #26
	cmp x9, #0x15                   /* svc */
	b.ne 1f
	mov x0, sp
	bl syscall_fast                 /* done without the giant lock? */
	tbnz w0, #0, ret_unlocked
	mov x0, sp
	bl syscall_dispatch
	b ret_to_frame
sync_kernel:
	SAVE 0
1:	mov x0, sp
	mov x1, x24
	bl sync_dispatch
	b ret_to_frame
irq_user:
	SAVE 1
	b 1f
irq_kernel:
	SAVE 0
1:	mov x0, sp
	bl irq_dispatch
	b ret_to_frame
bad_exception:
	SAVE 0
	mov x0, sp
	mov x1, x24
	bl bad_dispatch
	b .

	.globl ret_to_frame
ret_to_frame:
	ldr x0, [sp, #F_PC + 8]         /* the context we return to runs unlocked if its interrupts are on */
	tbnz x0, #7, ret_unlocked
	bl bkl_unlock
ret_unlocked:
	ldp x21, x22, [sp, #F_PC]
	msr elr_el1, x21
	msr spsr_el1, x22
	ldp x30, x20, [sp, #240]
	tbnz x22, #0, 1f                /* back to EL1h: the stack pointer is where this frame ends */
	msr sp_el0, x20
1:	ldp x0, x1, [sp]
	ldp x2, x3, [sp, #16]
	ldp x4, x5, [sp, #32]
	ldp x6, x7, [sp, #48]
	ldp x8, x9, [sp, #64]
	ldp x10, x11, [sp, #80]
	ldp x12, x13, [sp, #96]
	ldp x14, x15, [sp, #112]
	ldp x16, x17, [sp, #128]
	ldp x18, x19, [sp, #144]
	ldp x20, x21, [sp, #160]
	ldp x22, x23, [sp, #176]
	ldp x24, x25, [sp, #192]
	ldp x26, x27, [sp, #208]
	ldp x28, x29, [sp, #224]
	add sp, sp, #FRAME
	eret

/* void switch_to(u64 *prev_ksp, u64 next_ksp) */
	.globl switch_to
switch_to:
	stp x29, x30, [sp, #-96]!
	stp x19, x20, [sp, #16]
	stp x21, x22, [sp, #32]
	stp x23, x24, [sp, #48]
	stp x25, x26, [sp, #64]
	stp x27, x28, [sp, #80]
	mov x9, sp
	str x9, [x0]
	mov sp, x1
	ldp x19, x20, [sp, #16]
	ldp x21, x22, [sp, #32]
	ldp x23, x24, [sp, #48]
	ldp x25, x26, [sp, #64]
	ldp x27, x28, [sp, #80]
	ldp x29, x30, [sp], #96
	ret

/* first run of a kernel thread: x19 = fn, x20 = arg */
	.globl kthread_trampoline
kthread_trampoline:
	mov x0, x20
	blr x19
	bl thread_exit_current
	b .

/* first run of a user thread: sp -> struct regs */
	.globl uthread_trampoline
uthread_trampoline:
	bl thread_first_run
	b ret_to_frame

/* where signal handlers return to: glibc sets no restorer on arm64, the kernel provides it (Linux: in the vDSO) */
	.align 4
	nop
	.globl sigreturn_trampoline
sigreturn_trampoline:
	mov x8, #139
	svc #0

/* FP state in the layout of Linux's struct fpsimd_context: 8 bytes header, fpsr, fpcr, q0-q31 */
	.arch_extension fp
	.arch_extension simd
	.globl fpu_save
fpu_save:
	mrs x1, fpsr
	mrs x2, fpcr
	stp w1, w2, [x0, #8]
	stp q0, q1, [x0, #16]
	stp q2, q3, [x0, #48]
	stp q4, q5, [x0, #80]
	stp q6, q7, [x0, #112]
	stp q8, q9, [x0, #144]
	stp q10, q11, [x0, #176]
	stp q12, q13, [x0, #208]
	stp q14, q15, [x0, #240]
	stp q16, q17, [x0, #272]
	stp q18, q19, [x0, #304]
	stp q20, q21, [x0, #336]
	stp q22, q23, [x0, #368]
	stp q24, q25, [x0, #400]
	stp q26, q27, [x0, #432]
	stp q28, q29, [x0, #464]
	stp q30, q31, [x0, #496]
	ret
	.globl fpu_restore
fpu_restore:
	ldp w1, w2, [x0, #8]
	msr fpsr, x1
	msr fpcr, x2
	ldp q0, q1, [x0, #16]
	ldp q2, q3, [x0, #48]
	ldp q4, q5, [x0, #80]
	ldp q6, q7, [x0, #112]
	ldp q8, q9, [x0, #144]
	ldp q10, q11, [x0, #176]
	ldp q12, q13, [x0, #208]
	ldp q14, q15, [x0, #240]
	ldp q16, q17, [x0, #272]
	ldp q18, q19, [x0, #304]
	ldp q20, q21, [x0, #336]
	ldp q22, q23, [x0, #368]
	ldp q24, q25, [x0, #400]
	ldp q26, q27, [x0, #432]
	ldp q28, q29, [x0, #464]
	ldp q30, q31, [x0, #496]
	ret

/* void *memcpy(void *d, const void *s, size_t n): forwards only, as memmove relies on */
	.globl memcpy
memcpy:
	mov x3, x0
	subs x2, x2, #32
	b.lo 2f
1:	ldp x4, x5, [x1]
	ldp x6, x7, [x1, #16]
	add x1, x1, #32
	stp x4, x5, [x3]
	stp x6, x7, [x3, #16]
	add x3, x3, #32
	subs x2, x2, #32
	b.hs 1b
2:	adds x2, x2, #32
	b.eq 5f
3:	subs x2, x2, #8
	b.lo 4f
	ldr x4, [x1], #8
	str x4, [x3], #8
	b 3b
4:	adds x2, x2, #8
	b.eq 5f
6:	ldrb w4, [x1], #1
	strb w4, [x3], #1
	subs x2, x2, #1
	b.ne 6b
5:	ret

/* void *memset(void *d, int c, size_t n) */
	.globl memset
memset:
	mov x3, x0
	and x1, x1, #0xff
	orr x1, x1, x1, lsl #8
	orr x1, x1, x1, lsl #16
	orr x1, x1, x1, lsl #32
	cbnz x1, 2f
	cmp x2, #256
	b.lo 2f
	mrs x4, dczid_el0
	cmp x4, #4                      /* dc zva allowed, 64 bytes */
	b.ne 2f
0:	tst x3, #63                     /* up to a 64-byte boundary */
	b.eq 1f
	strb wzr, [x3], #1
	sub x2, x2, #1
	b 0b
1:	subs x2, x2, #64
	b.lo 7f
	dc zva, x3
	add x3, x3, #64
	b 1b
7:	add x2, x2, #64
2:	subs x2, x2, #16
	b.lo 4f
	stp x1, x1, [x3], #16
	b 2b
4:	adds x2, x2, #16
	b.eq 5f
6:	strb w1, [x3], #1
	subs x2, x2, #1
	b.ne 6b
5:	ret

	.section .note.GNU-stack, "", %progbits
