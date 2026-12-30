OUTPUT_FORMAT("elf64-littleaarch64")
ENTRY(image_head)
/* Position independent: linked at 0, the entry code applies the relocations (all of them in .data). Two parts, for the PE
 * section table in entry.S: headers, code and constants (read only under UEFI), then data and .bss. */
SECTIONS {
	. = 0;
	kernel_start = .;
	.boot : { *(.boot) }
	.text : { *(.text .text.*) }
	.rodata : { *(.rodata .rodata.*) }
	.rela.dyn : ALIGN(8) { rela_start = .; *(.rela .rela.*) rela_end = .; }
	. = ALIGN(4096);
	data_start = .;
	.data : { *(.data .data.*) *(.got .got.plt) . = ALIGN(4096); }
	data_end = .;
	.bss (NOLOAD) : { bss_start = .; *(.bss .bss.*) *(COMMON) . = ALIGN(4096); }
	kernel_end = .;
	image_size = ABSOLUTE(kernel_end - kernel_start);
	text_size = ABSOLUTE(data_start - 0x1000);
	data_offset = ABSOLUTE(data_start - kernel_start);
	data_file_size = ABSOLUTE(data_end - data_start);
	data_size = ABSOLUTE(kernel_end - data_start);
	/DISCARD/ : { *(.note.GNU-stack) *(.note.gnu.*) *(.comment) *(.eh_frame) *(.interp .dynamic .dynsym .dynstr .hash .gnu.hash) }
}
ASSERT(rela_end - rela_start > 0, "no relocations")
