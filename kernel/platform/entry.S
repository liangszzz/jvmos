/* jvmos boot (PVH, 32-bit) + interrupt/syscall entry + context switch */

/* PVH ELF note: XEN_ELFNOTE_PHYS32_ENTRY (18) */
	.section .note.Xen, "a"
	.align 4
	.long 4
	.long 4
	.long 18
	.asciz "Xen"
	.long pvh_start

	.section .boot, "ax"
/* Multiboot2 header (GRUB); must be in the first 32 KiB of the file */
	.align 8
mb2_header:
	.long 0xe85250d6, 0, mb2_header_end - mb2_header, -(0xe85250d6 + 0 + (mb2_header_end - mb2_header))
	.word 3, 0                      /* entry address tag */
	.long 12, mb2_start
	.long 0                         /* padding to 8 bytes */
	.word 6, 0                      /* modules page aligned */
	.long 8
	.word 5, 1                      /* frame buffer, optional: any size, 32 bits per pixel */
	.long 20, 0, 0, 32
	.long 0                         /* padding */
	.word 0, 0                      /* end */
	.long 8
mb2_header_end:

	.code32
	.globl mb2_start
mb2_start:                              /* 32-bit, paging off, ebx = multiboot2 information */
	cli
	movl $1, mb2_boot
	jmp pvh_start

	.globl pvh_start
pvh_start:
	cli
	cld
	movl %ebx, %edi                 /* hvm_start_info (physical) */
	lgdt gdt_ptr32
	movl $0x10, %eax
	movl %eax, %ds
	movl %eax, %es
	movl %eax, %ss
	movl $boot_stack_top, %esp

	/* 4 page directories of 2 MiB pages: identity map 0..4 GiB,
	   0xF0000000.. uncached (LAPIC, IOAPIC, virtio-mmio) */
	movl $boot_pd, %esi
	xorl %ecx, %ecx
1:	movl %ecx, %eax
	shll $21, %eax
	orl $0x83, %eax                 /* P | RW | PS */
	cmpl $0x780, %ecx
	jb 2f
	orl $0x18, %eax                 /* PCD | PWT */
2:	movl %eax, (%esi,%ecx,8)
	movl $0, 4(%esi,%ecx,8)
	incl %ecx
	cmpl $2048, %ecx
	jb 1b

	movl $boot_pdpt, %esi
	movl $boot_pd, %eax
	orl $3, %eax
	movl %eax, 0(%esi)
	addl $4096, %eax
	movl %eax, 8(%esi)
	addl $4096, %eax
	movl %eax, 16(%esi)
	addl $4096, %eax
	movl %eax, 24(%esi)

	movl $boot_pml4, %esi
	movl $boot_pdpt, %eax
	orl $3, %eax
	movl %eax, (%esi)

	movl %cr4, %eax
	orl $0x20, %eax                 /* PAE */
	movl %eax, %cr4
	movl $boot_pml4, %eax
	movl %eax, %cr3
	movl $0xC0000080, %ecx          /* EFER: LME | SCE | NXE */
	rdmsr
	orl $0x901, %eax
	wrmsr
	movl %cr0, %eax
	orl $0x80010001, %eax           /* PG | WP | PE */
	movl %eax, %cr0
	ljmp $0x08, $long_mode

	.code64
long_mode:
	movl $0x10, %eax
	movl %eax, %ds
	movl %eax, %es
	movl %eax, %ss
	xorl %eax, %eax
	movl %eax, %fs
	movl %eax, %gs
	lgdt gdt_ptr64
	movq $boot_stack_top, %rsp
	xorl %ebp, %ebp
	/* rdi = start_info */
	call kmain
3:	hlt
	jmp 3b

	.section .data
	.align 16
	.globl gdt
gdt:
	.quad 0
	.quad 0x00AF9A000000FFFF        /* 0x08 code64 */
	.quad 0x00CF92000000FFFF        /* 0x10 data */
	.quad 0x00CF9A000000FFFF        /* 0x18 code32 (unused) */
	.quad 0
	.fill 64, 8, 0                  /* MAX_CPUS x 2: 0x28.. one 16-byte TSS descriptor per CPU (tss_install) */
gdt_end:
gdt_ptr32:
	.word gdt_end - gdt - 1
	.long gdt
	.align 8
	.globl gdt_ptr64
gdt_ptr64:
	.word gdt_end - gdt - 1
	.quad gdt

	.section .bss
	.align 4096
	.globl boot_pml4
boot_pml4: .skip 4096
	.globl boot_pdpt
boot_pdpt: .skip 4096
boot_pd:   .skip 4096 * 4
	.align 16
boot_stack: .skip 65536
	.globl boot_stack_top
boot_stack_top:

/* ------------------------------------------------------------------ */
	.text
	.code64

#define SAVE_REGS \
	pushq %rax; pushq %rbx; pushq %rcx; pushq %rdx; pushq %rsi; pushq %rdi; pushq %rbp; \
	pushq %r8; pushq %r9; pushq %r10; pushq %r11; pushq %r12; pushq %r13; pushq %r14; pushq %r15

	.globl ret_to_frame
ret_to_frame:
	testl $0x200, 152(%rsp)         /* frame rflags: the context we return to runs unlocked */
	jz 1f
	call bkl_unlock
1:
ret_unlocked:
	popq %r15; popq %r14; popq %r13; popq %r12; popq %r11; popq %r10; popq %r9; popq %r8
	popq %rbp; popq %rdi; popq %rsi; popq %rdx; popq %rcx; popq %rbx; popq %rax
	addq $16, %rsp
	iretq

isr_common:
	SAVE_REGS
	cld
	movq %rsp, %rdi
	call interrupt_dispatch
	jmp ret_to_frame

.macro ISR_NOERR n
	.align 16
isr_\n:
	pushq $0
	pushq $\n
	jmp isr_common
.endm
.macro ISR_ERR n
	.align 16
isr_\n:
	pushq $\n
	jmp isr_common
.endm

.altmacro
.macro ISR n
.if (\n == 8) || (\n == 10) || (\n == 11) || (\n == 12) || (\n == 13) || (\n == 14) || (\n == 17) || (\n == 21) || (\n == 29) || (\n == 30)
	ISR_ERR \n
.else
	ISR_NOERR \n
.endif
.endm

.set i, 0
.rept 256
	ISR %i
	.set i, i + 1
.endr

.macro ISRADDR n
	.quad isr_\n
.endm
	.section .rodata
	.align 8
	.globl isr_table
isr_table:
.set i, 0
.rept 256
	ISRADDR %i
	.set i, i + 1
.endr
	.text

/* TLB shootdown IPI (VEC_TLB). Runs without the giant lock: the sender holds it and waits for
   every CPU in tlb_req_mask to clear its bit. IST1 like every other vector (user code may use
   the red zone, so nothing may be pushed on its stack). */
	.align 16
	.globl tlb_ipi_entry
tlb_ipi_entry:
	pushq %rax
	pushq %rcx
	pushq %rdx
	movl %gs:32, %ecx               /* percpu->id */
	btq %rcx, tlb_req_mask(%rip)    /* already answered from the lock's wait loop (tlb_poll): this IPI is late, and a new */
	jnc 3f                          /* request may arrive at any moment, which a flush done before it must not answer */
	movq %cr3, %rax
	movq %rax, %cr3
	lock btrq %rcx, tlb_req_mask(%rip)
	movq %rax, %cr3                 /* again: see tlb_poll */
3:
	cmpb $0, x2apic(%rip)
	je 1f
	movl $0x80B, %ecx               /* x2APIC EOI */
	xorl %eax, %eax
	xorl %edx, %edx
	wrmsr
	jmp 2f
1:	movl $0xfee000b0, %eax          /* xAPIC EOI (a 32-bit move: the address must not be sign-extended) */
	movl $0, (%rax)
2:
	popq %rdx
	popq %rcx
	popq %rax
	iretq

/* SYSCALL from ring 0: rcx = rip, r11 = rflags, IF cleared by FMASK, stack untouched */
	.align 16
	.globl syscall_entry
syscall_entry:
	movq %rsp, %gs:8
	movq %gs:16, %rsp
	pushq $0x10
	pushq %gs:8
	pushq %r11
	pushq $0x08
	pushq %rcx
	pushq %rax
	pushq $256
	SAVE_REGS
	cld
	movq %rsp, %rdi
	call syscall_fast               /* done without the giant lock? */
	testb %al, %al
	jnz ret_unlocked
	movq %rsp, %rdi
	call syscall_dispatch
	jmp ret_to_frame

/* void switch_to(u64 *prev_ksp, u64 next_ksp) */
	.globl switch_to
switch_to:
	pushq %rbp
	pushq %rbx
	pushq %r12
	pushq %r13
	pushq %r14
	pushq %r15
	movq %rsp, (%rdi)
	movq %rsi, %rsp
	popq %r15
	popq %r14
	popq %r13
	popq %r12
	popq %rbx
	popq %rbp
	ret

/* first run of a kernel thread: rbx = fn, r12 = arg */
	.globl kthread_trampoline
kthread_trampoline:
	movq %r12, %rdi
	call *%rbx
	call thread_exit_current
	ud2

/* first run of a user thread: rsp -> struct regs */
	.globl uthread_trampoline
uthread_trampoline:
	call thread_first_run
	jmp ret_to_frame

/* lkl jmp_buf helpers (gcc builtins would need frame pointer juggling) */
/* int jv_setjmp(u64 buf[8]) ; void jv_longjmp(u64 buf[8], int v) */
	.globl jv_setjmp
jv_setjmp:
	movq %rbx, 0(%rdi)
	movq %rbp, 8(%rdi)
	movq %r12, 16(%rdi)
	movq %r13, 24(%rdi)
	movq %r14, 32(%rdi)
	movq %r15, 40(%rdi)
	leaq 8(%rsp), %rdx
	movq %rdx, 48(%rdi)
	movq (%rsp), %rdx
	movq %rdx, 56(%rdi)
	xorl %eax, %eax
	ret
	.globl jv_longjmp
jv_longjmp:
	movl %esi, %eax
	testl %eax, %eax
	jnz 1f
	incl %eax
1:	movq 0(%rdi), %rbx
	movq 8(%rdi), %rbp
	movq 16(%rdi), %r12
	movq 24(%rdi), %r13
	movq 32(%rdi), %r14
	movq 40(%rdi), %r15
	movq 48(%rdi), %rsp
	jmp *56(%rdi)


/* ------------------------------------------------------------------ */
/* Application-processor start: INIT-SIPI lands here in real mode. smp_boot copies this blob to
   AP_PHYS, stores the idle thread's kernel stack at AP_PHYS+0xfe0 and the CPU number at +0xfe8. */
	.set AP_PHYS, 0x10000
	.align 16
	.code16
	.globl ap_tramp_start
ap_tramp_start:
	cli
	cld
	movw %cs, %ax
	movw %ax, %ds
	lgdtl (ap_gdtr - ap_tramp_start)
	movl %cr0, %eax
	orl $1, %eax
	movl %eax, %cr0
	ljmpl $0x18, $(AP_PHYS + (ap_tramp32 - ap_tramp_start))
	.code32
ap_tramp32:
	movl $0x10, %eax
	movl %eax, %ds
	movl %eax, %es
	movl %eax, %ss
	movl %eax, %fs
	movl %eax, %gs
	movl %cr4, %eax
	orl $0x20, %eax                 /* PAE */
	movl %eax, %cr4
	movl $boot_pml4, %eax
	movl %eax, %cr3
	movl $0xC0000080, %ecx          /* EFER: LME | SCE | NXE */
	rdmsr
	orl $0x901, %eax
	wrmsr
	movl %cr0, %eax
	orl $0x80010001, %eax           /* PG | WP | PE */
	movl %eax, %cr0
	ljmpl $0x08, $(AP_PHYS + (ap_tramp64 - ap_tramp_start))
	.code64
ap_tramp64:
	movq (AP_PHYS + 0xfe0), %rsp
	movl (AP_PHYS + 0xfe8), %edi
	xorl %ebp, %ebp
	movq $ap_main, %rax
	call *%rax
1:	hlt
	jmp 1b
	.align 8
ap_gdtr:
	.word gdt_end - gdt - 1
	.long gdt
	.globl ap_tramp_end
ap_tramp_end:

	.section .note.GNU-stack, "", @progbits
