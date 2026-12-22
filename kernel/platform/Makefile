# jkern: the platform layer (JVM in ring 0)
CC = gcc
CFLAGS = -O2 -g -std=gnu11 -ffreestanding -fno-pic -fno-pie -mno-red-zone -mgeneral-regs-only \
	-fno-stack-protector -fno-builtin -fno-asynchronous-unwind-tables -fno-omit-frame-pointer \
	-Wall -Wextra -Wno-unused-parameter -Wno-unused-function
OBJS = entry.o smp.o main.o lib.o mm.o sched.o time.o irq.o syscall.o exec.o javadev.o acpi.o fbcon.o iommu.o mb2.o blk.o pci.o nvme.o balloon.o ext4.o fs.o

all: jkern.elf

%.o: %.c kernel.h fs.h pci.h
	$(CC) $(CFLAGS) -c $< -o $@
FONT ?= /usr/share/consolefonts/Lat15-VGA16.psf.gz
fontdata.h: mkfont.py $(FONT)
	python3 mkfont.py $(FONT) > $@
fbcon.o: fontdata.h

fs.o: procfs.inc events.inc dstore.inc
entry.o: entry.S
	$(CC) -c $< -o $@

jkern.elf: $(OBJS) kernel.ld
	ld -nostdlib -static -no-pie -z noexecstack -T kernel.ld -o jkern.full $(OBJS)
	objcopy --strip-debug jkern.full $@
	@size $@

clean:
	rm -f *.o jkern.elf jkern.full
.PHONY: all clean
