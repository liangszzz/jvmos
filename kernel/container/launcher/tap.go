package main

import (
	"encoding/hex"
	"errors"
	"fmt"
	"net"
	"os"
	"strings"
	"syscall"
	"unsafe"
)

// The machine in the container's place on its network: same address, same Ethernet address, every packet passed between the
// container's interface and a tap device (as Kata Containers does it). The application is reached and seen under the
// container's own address; for the container itself nothing is left of the network but a way to the machine.
//
// The network belongs to the pod and stays as it is when the container is started again: what it was is written down at the
// interface (its alias), and taken from there the next time.
type tap struct {
	eth    *net.Interface
	ip, gw net.IP
	prefix int
	vhost  bool
	peer   net.IP
	name   string
}

const tapName, tapPeer = "jvmos0", "169.254.75.1"

// The interface the default route leaves by, and its gateway.
func defaultRoute() (string, net.IP) {
	first := ""
	for i, l := range strings.Split(readLine("/proc/net/route"), "\n") {
		w := strings.Fields(l)
		if i == 0 || len(w) < 8 {
			continue
		}
		if first == "" {
			first = w[0]
		}
		if w[1] == "00000000" && w[7] == "00000000" {
			if g, err := hex.DecodeString(w[2]); err == nil && len(g) == 4 {
				return w[0], net.IPv4(g[3], g[2], g[1], g[0]).To4()
			}
		}
	}
	return first, net.IPv4zero.To4()
}

func tapNetwork() (*network, error) {
	t := &tap{name: tapName, peer: net.ParseIP(tapPeer).To4()}
	all, err := net.Interfaces()
	if err != nil {
		return nil, err
	}
	for _, i := range all { // an earlier container of the pod was here
		var gw string
		if s, ok := strings.CutPrefix(readLine("/sys/class/net/"+i.Name+"/ifalias"), "jvmos "); ok {
			var cidr string
			if k, _ := fmt.Sscan(s, &cidr, &gw); k == 2 {
				if ip, n, err := net.ParseCIDR(cidr); err == nil {
					t.eth, t.ip, t.gw = &i, ip.To4(), net.ParseIP(gw).To4()
					t.prefix, _ = n.Mask.Size()
				}
			}
		}
	}
	if t.eth == nil {
		dev, gw := defaultRoute()
		if t.eth, err = net.InterfaceByName(dev); err != nil {
			return nil, errors.New("the container has no network interface with a route")
		}
		t.gw = gw
		as, _ := t.eth.Addrs()
		for _, a := range as {
			if n, ok := a.(*net.IPNet); ok && n.IP.To4() != nil {
				t.ip = n.IP.To4()
				t.prefix, _ = n.Mask.Size()
				break
			}
		}
		if t.ip == nil {
			return nil, fmt.Errorf("%s has no IPv4 address", dev)
		}
	}
	f, err := os.OpenFile("/dev/net/tun", os.O_RDWR|syscall.O_NONBLOCK, 0)
	if err != nil {
		return nil, fmt.Errorf("%w (Docker: --device /dev/net/tun)", err)
	}
	var req [40]byte
	copy(req[:15], t.name)
	le.PutUint16(req[16:], 0x0002|0x1000|0x4000) // TAP, NO_PI, VNET_HDR
	if e := ioctl(f, 0x400454ca /* TUNSETIFF */, &req); e != 0 {
		return nil, fmt.Errorf("a tap device: %w (it needs the capability NET_ADMIN)", e)
	}
	dev, err := net.InterfaceByName(t.name)
	if err != nil {
		return nil, err
	}
	cidr := fmt.Sprintf("%s/%d", t.ip, t.prefix)
	steps := []func() error{
		func() error { return link(dev.Index, true, attr(4, u32(uint32(t.eth.MTU)))) },
		func() error { return address(syscall.RTM_NEWADDR, createExcl, dev.Index, t.peer, 32) },
		func() error { return link(t.eth.Index, true, attr(20, name("jvmos "+cidr+" "+t.gw.String()))) },
		func() error {
			if err := address(syscall.RTM_DELADDR, 0, t.eth.Index, t.ip, t.prefix); !errors.Is(err, syscall.EADDRNOTAVAIL) {
				return err
			}
			return nil
		},
		func() error { return routeTo(t.ip, dev.Index, t.peer) },
		func() error { return neighbour(t.ip, t.eth.HardwareAddr, dev.Index) },
		func() error { return ingressQueue(t.eth.Index) },
		func() error { return ingressQueue(dev.Index) },
		func() error { return keep(dev.Index, t.peer, 1) },
		func() error { return redirect(dev.Index, t.eth.Index, 2) },
		func() error { return redirect(t.eth.Index, dev.Index, 1) },
	}
	for _, s := range steps {
		if err := s(); err != nil {
			return nil, err
		}
	}
	dropNetAdmin()
	n := &network{reach: t.ip.String(), shown: t.ip.String(), tap: t, files: []*os.File{f}}
	n.proxies = &proxies{to: n.reach, open: map[int]net.Listener{}}
	n.resolvConf()
	if v, err := os.OpenFile("/dev/vhost-net", os.O_RDWR, 0); err == nil {
		t.vhost = true
		n.files = append(n.files, v)
	}
	for _, d := range n.dns {
		if strings.HasPrefix(d, "127.") {
			return nil, fmt.Errorf("the container's name server %s is on its loopback interface, which the machine cannot reach: set JVMOS_DNS (Docker: use --dns or the default bridge)", d)
		}
	}
	return n, nil
}

// The network is set up: nothing after this, QEMU least of all, needs the capability. (Also, the jvmos command of another
// process in the container could not look into this one if this one could do more.)
func dropNetAdmin() {
	head := [2]uint32{0x20080522, 0}
	var sets [6]uint32 // effective, permitted, inheritable: the low halves, then the high ones
	if _, _, e := syscall.RawSyscall(syscall.SYS_CAPGET, uintptr(unsafe.Pointer(&head)), uintptr(unsafe.Pointer(&sets)), 0); e != 0 {
		return
	}
	for i := range 3 {
		sets[i] &^= 1 << 12
	}
	syscall.AllThreadsSyscall(syscall.SYS_CAPSET, uintptr(unsafe.Pointer(&head)), uintptr(unsafe.Pointer(&sets)), 0)
}

func ioctl(f *os.File, req uintptr, arg *[40]byte) syscall.Errno {
	_, _, e := syscall.Syscall(syscall.SYS_IOCTL, f.Fd(), req, uintptr(unsafe.Pointer(arg)))
	return e
}

func (t *tap) properties() []string {
	return []string{"-Djvmos.ip=" + t.ip.String(), "-Djvmos.gw=" + t.gw.String(), "-Djvmos.mask=" + net.IP(net.CIDRMask(t.prefix, 32)).String(),
		fmt.Sprintf("-Djvmos.mtu=%d", t.eth.MTU), "-Djvmos.ip6=off"}
}

func (t *tap) qemu(fd, files int) []string {
	dev := fmt.Sprintf("tap,id=n0,fd=%d", fd)
	if t.vhost && files > 1 {
		dev += fmt.Sprintf(",vhost=on,vhostfd=%d", fd+1)
	}
	return []string{"-netdev", dev, "-device", "virtio-net-device,netdev=n0,mac=" + t.eth.HardwareAddr.String()}
}
