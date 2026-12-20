OUTPUT_FORMAT("elf64-x86-64")
ENTRY(pvh_start)
PHDRS {
	text PT_LOAD FLAGS(7);
	note PT_NOTE;
}
SECTIONS {
	. = 0x100000;
	.boot : { *(.boot) } :text
	.note.Xen : { *(.note.Xen) } :text :note
	.text : { *(.text .text.*) } :text
	.rodata : { *(.rodata .rodata.*) } :text
	.data : { *(.data .data.*) } :text
	/* everything else from lkl.o (init sections, tables) is placed here as orphans */
	.bss (NOLOAD) : ALIGN(4096) { *(.bss .bss.*) *(COMMON) } :text
	. = ALIGN(4096);
	kernel_end = .;
	/DISCARD/ : { *(.note.GNU-stack) *(.comment) *(.eh_frame) }
}
