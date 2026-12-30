/* How the boot path describes the machine to the rest of the kernel (the PVH format; other loaders are converted). */
struct hvm_start_info {
	u32 magic, version, flags, nr_modules;
	u64 modlist_paddr, cmdline_paddr, rsdp_paddr, memmap_paddr;
	u32 memmap_entries, reserved;
};
struct hvm_memmap_entry { u64 addr, size; u32 type, reserved; };
struct hvm_modlist_entry { u64 paddr, size, cmdline_paddr, reserved; };
#define START_MAGIC 0x336ec578
