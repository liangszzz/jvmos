OUTPUT_FORMAT("elf64-littleaarch64")
ENTRY(image_head)
/* QEMU puts an Image with text_offset 0 at 2 MiB into RAM (RAM starts at 1 GiB on "virt"). The kernel is not relocatable. */
SECTIONS {
	. = 0x40200000;
	kernel_start = .;
	.boot : { *(.boot) }
	.text : { *(.text .text.*) }
	.rodata : { *(.rodata .rodata.*) }
	.data : ALIGN(4096) { *(.data .data.*) . = ALIGN(4096); }
	kernel_data_end = .;
	.bss (NOLOAD) : ALIGN(4096) { bss_start = .; *(.bss .bss.*) *(COMMON) . = ALIGN(4096); }
	kernel_end = .;
	image_size = kernel_end - kernel_start;
	/DISCARD/ : { *(.note.GNU-stack) *(.note.gnu.*) *(.comment) *(.eh_frame) }
}
