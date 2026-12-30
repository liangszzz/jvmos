/* PCI(e) functions of the platform layer (pci.c). */
struct pcidev { int bus, dev, fn; u32 cls; u64 bar[6]; struct pcidev *bridge; /* the bridge above it, or NULL */ };
extern u64 pci_ecam;
extern int pci_buses; /* buses the configuration space covers */
u32 pci_read(struct pcidev *d, int off);
void pci_write(struct pcidev *d, int off, u32 v);
struct pcidev *pci_find(u32 cls, int skip);
int pci_msix(struct pcidev *d, u64 addr, u32 data);
