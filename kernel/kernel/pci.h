/* PCI(e) functions of the platform layer (pci.c). */
struct pcidev { int bus, dev, fn; u32 cls; u64 bar[6]; };
extern u64 pci_ecam;
u32 pci_read(struct pcidev *d, int off);
void pci_write(struct pcidev *d, int off, u32 v);
struct pcidev *pci_find(u32 cls, int skip);
int pci_msix(struct pcidev *d, int vector);
