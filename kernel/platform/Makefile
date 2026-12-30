# jvmos: the platform layer (JVM in ring 0, on ARM: at EL1)
#   make                  -> jvmos.elf        (x86-64)
#   make ARCH=arm64       -> jvmos-arm64.img  (ARM64: a Linux "Image" for QEMU -kernel, and an EFI program)
ARCH ?= x86
COMMON = main lib mm sched smp signal syscall exec javadev fbcon blk pci nvme scsi balloon ext4 fs
ifeq ($(ARCH),arm64)
CROSS ?= $(if $(filter aarch64,$(shell uname -m)),,aarch64-linux-gnu-)
ARCH_CFLAGS = -mgeneral-regs-only -mstrict-align -march=armv8-a -mno-outline-atomics -ffixed-x18 -fpie -include arm64/hidden.h
ARCH_LDFLAGS = -pie --no-dynamic-linker -Bsymbolic -z norelro -z text
ARCH_OBJS = entry smp machine irq its time fdt efi acpi
TARGET = jvmos-arm64.img
else
CROSS ?=
ARCH_CFLAGS = -mno-red-zone -mgeneral-regs-only -fno-pic -fno-pie
ARCH_LDFLAGS = -static -no-pie
ARCH_OBJS = entry smp machine irq time acpi iommu mb2
TARGET = jvmos.elf
endif
CC = $(CROSS)gcc
LD = $(CROSS)ld
OBJCOPY = $(CROSS)objcopy
CFLAGS = -O2 -g -std=gnu11 -ffreestanding $(ARCH_CFLAGS) -I$(ARCH) -I. \
	-fno-stack-protector -fno-builtin -fno-asynchronous-unwind-tables -fno-omit-frame-pointer \
	-Wall -Wextra -Wno-unused-parameter -Wno-unused-function
B = build/$(ARCH)
OBJS = $(ARCH_OBJS:%=$B/$(ARCH)-%.o) $(COMMON:%=$B/%.o)
HDRS = kernel.h fs.h pci.h $(wildcard $(ARCH)/*.h)

all: $(TARGET)

$B/$(ARCH)-%.o: $(ARCH)/%.c $(HDRS) | $B
	$(CC) $(CFLAGS) -c $< -o $@
$B/$(ARCH)-%.o: $(ARCH)/%.S $(HDRS) | $B
	$(CC) -I$(ARCH) -c $< -o $@
$B/%.o: %.c $(HDRS) | $B
	$(CC) $(CFLAGS) -c $< -o $@
$B:
	mkdir -p $@
FONT ?= /usr/share/consolefonts/Lat15-VGA16.psf.gz
fontdata.h: mkfont.py $(FONT)
	python3 mkfont.py $(FONT) > $@
$B/fbcon.o: fontdata.h
$B/fs.o: procfs.inc events.inc dstore.inc deploy.inc

$B/jvmos.full: $(OBJS) $(ARCH)/kernel.ld
	$(LD) -nostdlib $(ARCH_LDFLAGS) -z noexecstack -T $(ARCH)/kernel.ld -o $@ $(OBJS)
jvmos.elf: $B/jvmos.full
	$(OBJCOPY) --strip-debug $< $@
	@size $@
jvmos-arm64.img: $B/jvmos.full
	$(OBJCOPY) -O binary $< $@
	@$(CROSS)size $<

clean:
	rm -rf build jvmos.elf jvmos-arm64.img
.PHONY: all clean
