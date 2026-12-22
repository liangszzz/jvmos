# jkern: form B platform layer (JVM in ring 0, LKL as a library)
LKL ?= ../out/lkl
CC = gcc
CFLAGS = -O2 -g -std=gnu11 -ffreestanding -fno-pic -fno-pie -mno-red-zone -mgeneral-regs-only \
	-fno-stack-protector -fno-builtin -fno-asynchronous-unwind-tables -fno-omit-frame-pointer \
	-Wall -Wextra -Wno-unused-parameter -Wno-unused-function
OBJS = entry.o smp.o main.o lib.o mm.o sched.o time.o irq.o lklhost.o syscall.o exec.o javadev.o acpi.o fbcon.o iommu.o mb2.o blk.o pci.o nvme.o balloon.o ext4.o fs.o

all: jkern.elf jkern-c.elf

lklnr.h: $(LKL)/lib/lkl.o
	grep -h '^#define __lkl__NR\(3264\)\?_[a-z0-9_]* [0-9]*$$' $(LKL)/include/lkl/asm-generic/unistd.h | 	  sed 's/__lkl__NR\(3264\)\?_/LNR_/' | sort -u > $@
	grep -h '^#define __lkl__NR_newfstatat __lkl__NR3264_fstatat' $(LKL)/include/lkl/asm-generic/unistd.h >/dev/null && 	  echo '#define LNR_newfstatat LNR_fstatat' >> $@ || true

%.o: %.c kernel.h lklnr.h fs.h pci.h
	$(CC) $(CFLAGS) -c $< -o $@
FONT ?= /usr/share/consolefonts/Lat15-VGA16.psf.gz
fontdata.h: mkfont.py $(FONT)
	python3 mkfont.py $(FONT) > $@
fbcon.o: fontdata.h

fs.o: procfs.inc events.inc dstore.inc
entry.o: entry.S
	$(CC) -c $< -o $@

jkern.elf: $(OBJS) kernel.ld $(LKL)/lib/lkl.o
	ld -nostdlib -static -no-pie -z noexecstack -T kernel.ld -o jkern.full $(OBJS) $(LKL)/lib/lkl.o
	objcopy --strip-debug jkern.full $@
	@size $@

# form C kernel: no LKL at all (native ext4/tmpfs file layer, Java network stack)
OBJS_C = $(filter-out lklhost.o,$(OBJS)) lklstub.o
jkern-c.elf: $(OBJS_C) kernel.ld
	ld -nostdlib -static -no-pie -z noexecstack -T kernel.ld -o jkern-c.full $(OBJS_C)
	objcopy --strip-debug jkern-c.full $@
	@size $@

clean:
	rm -f *.o jkern.elf jkern.full jkern-c.elf jkern-c.full lklnr.h
.PHONY: all clean
