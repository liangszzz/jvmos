package main

import (
	"encoding/hex"
	"errors"
	"fmt"
	"net"
	"os"
	"strconv"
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
	ip, gw net.IP // IPv4; without one, an address that only the container and the machine know
	inner  bool   // ... which this is
	prefix int    // the neighbours reached without a router
	six    ip6
	vhost  bool
	peer   net.IP
	name   string
}

const tapName, tapPeer, tapInner = "jvmos0", "169.254.75.1", "169.254.75.2"

// Where the container's own connections to the machine's IPv6 address come from.
const tapPeer6 = "fd6a:766d:6f73::1"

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

// How far an interface's own subnet is on the link; 32: not at all, everything goes through the gateway (kindnet, Calico).
func onLink4(table, dev string, ip net.IP, prefix int) int {
	word := func(b []byte) string { return fmt.Sprintf("%02X%02X%02X%02X", b[3], b[2], b[1], b[0]) }
	mask := net.CIDRMask(prefix, 32)
	for _, l := range strings.Split(table, "\n") { // interface, destination, gateway, flags, ..., mask
		if w := strings.Fields(l); len(w) >= 8 && w[0] == dev && w[1] == word(ip.Mask(mask)) && w[2] == "00000000" && w[7] == word(mask) {
			return prefix
		}
	}
	return 32
}

// The line written at the interface: address/prefix and router of IPv4, then of IPv6; "-" for what there is not.
func (t *tap) note() string {
	four, six := "- -", "- -"
	if !t.inner {
		four = fmt.Sprintf("%s/%d %s", t.ip, t.prefix, t.gw)
	}
	if t.six.ip != nil {
		gw := "-"
		if t.six.gw != nil {
			gw = t.six.gw.String()
		}
		six = fmt.Sprintf("%s/%d/%d %s", t.six.ip, t.six.length, t.six.onLink, gw)
	}
	return "jvmos " + four + " " + six
}
func (t *tap) recall(note string) bool {
	w := strings.Fields(note)
	if len(w) != 5 && len(w) != 3 || w[0] != "jvmos" { // three: written by an earlier version
		return false
	}
	if w[1] != "-" {
		ip, n, err := net.ParseCIDR(w[1])
		if err != nil || ip.To4() == nil {
			return false
		}
		t.ip, t.gw = ip.To4(), net.ParseIP(w[2]).To4()
		t.prefix, _ = n.Mask.Size()
	}
	if len(w) == 5 && w[3] != "-" {
		p := strings.Split(w[3], "/")
		if len(p) != 3 {
			return false
		}
		t.six.ip = net.ParseIP(p[0]).To16()
		t.six.length, _ = strconv.Atoi(p[1])
		t.six.onLink, _ = strconv.Atoi(p[2])
		t.six.gw = net.ParseIP(w[4]) // nil for "-"
	}
	return t.ip != nil || t.six.ip != nil
}

func tapNetwork() (*network, error) {
	t := &tap{name: tapName, peer: net.ParseIP(tapPeer).To4()}
	all, err := net.Interfaces()
	if err != nil {
		return nil, err
	}
	for _, i := range all { // an earlier container of the pod was here
		if t.recall(readLine("/sys/class/net/" + i.Name + "/ifalias")) {
			t.eth = &i
			break
		}
	}
	if t.eth == nil {
		dev, gw := defaultRoute()
		if t.six = containerIP6(dev); dev == "" {
			dev = t.six.dev
		}
		if t.eth, err = net.InterfaceByName(dev); err != nil {
			return nil, errors.New("the container has no network interface with a route")
		}
		t.gw = gw
		as, _ := t.eth.Addrs()
		for _, a := range as {
			if n, ok := a.(*net.IPNet); ok && n.IP.To4() != nil {
				t.ip = n.IP.To4()
				length, _ := n.Mask.Size()
				t.prefix = onLink4(readLine("/proc/net/route"), dev, t.ip, length)
				break
			}
		}
		if t.ip == nil && t.six.ip == nil {
			return nil, fmt.Errorf("%s has no address", dev)
		}
	}
	if t.ip == nil {
		t.ip, t.gw, t.prefix, t.inner = net.ParseIP(tapInner).To4(), net.IPv4zero.To4(), 32, true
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
	steps := []func() error{
		func() error { return link(dev.Index, true, attr(4, u32(uint32(t.eth.MTU)))) },
		func() error { return address(syscall.RTM_NEWADDR, createExcl, dev.Index, t.peer, 32) },
		func() error { return link(t.eth.Index, true, attr(20, name(t.note()))) },
		func() error {
			as, err := t.eth.Addrs()
			for _, a := range as { // none of them if an earlier container was here
				if n, ok := a.(*net.IPNet); ok && err == nil && (n.IP.Equal(t.ip) || n.IP.Equal(t.six.ip)) {
					ip, length := n.IP, 0
					if v4 := ip.To4(); v4 != nil {
						ip = v4
					}
					length, _ = n.Mask.Size()
					err = address(syscall.RTM_DELADDR, 0, t.eth.Index, ip, length)
				}
			}
			return err
		},
		func() error { return routeTo(t.ip, dev.Index, t.peer) },
		func() error { return neighbour(t.ip, t.eth.HardwareAddr, dev.Index) },
		func() error { return ingressQueue(t.eth.Index) },
		func() error { return ingressQueue(dev.Index) },
		func() error { return keep(dev.Index, t.peer, 1) },
		func() error { return keep(dev.Index, net.ParseIP(tapPeer6), 2) },
		func() error { return redirect(dev.Index, t.eth.Index, 3) },
		func() error { return redirect(t.eth.Index, dev.Index, 1) },
	}
	for _, s := range steps {
		if err := s(); err != nil {
			return nil, err
		}
	}
	if t.six.ip != nil {
		if err := t.reach6(dev.Index); err != nil { // the machine itself has IPv6 all the same
			say("processes of this container other than the application cannot reach its IPv6 address: %v", err)
		}
	}
	dropNetAdmin()
	n := &network{reach: t.ip.String(), shown: t.ip.String(), six: t.six, tap: t, files: []*os.File{f}}
	n.proxies = &proxies{to: n.reach, open: map[int][]net.Listener{}}
	n.resolvConf()
	if v, err := os.OpenFile("/dev/vhost-net", os.O_RDWR, 0); err == nil {
		t.vhost = true
		n.files = append(n.files, v)
	}
	for _, d := range n.dns {
		if ip := net.ParseIP(strings.Trim(d, "[]")); strings.HasPrefix(d, "127.") || ip != nil && ip.IsLoopback() {
			return nil, fmt.Errorf("the container's name server %s is on its loopback interface, which the machine cannot reach: set JVMOS_DNS (Docker: use --dns or the default bridge)", d)
		}
	}
	return n, nil
}

// The way from the container to the machine's IPv6 address, as the steps above make it for IPv4.
func (t *tap) reach6(index int) error {
	peer := net.ParseIP(tapPeer6)
	if err := address(syscall.RTM_NEWADDR, createExcl, index, peer, 128); err != nil {
		return err
	}
	if err := routeTo(t.six.ip, index, peer); err != nil {
		return err
	}
	return neighbour(t.six.ip, t.eth.HardwareAddr, index)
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
	p := []string{"-Djvmos.ip=" + t.ip.String(), "-Djvmos.gw=" + t.gw.String(), "-Djvmos.mask=" + net.IP(net.CIDRMask(t.prefix, 32)).String(),
		fmt.Sprintf("-Djvmos.mtu=%d", t.eth.MTU)}
	if t.six.ip == nil {
		return append(p, "-Djvmos.ip6=off")
	}
	p = append(p, fmt.Sprintf("-Djvmos.ip6=%s/%d", t.six.ip, t.six.onLink))
	if t.six.gw != nil {
		p = append(p, "-Djvmos.gw6="+t.six.gw.String())
	}
	if t.inner {
		p = append(p, "-Djvmos.ip4=off")
	}
	return p
}

func (t *tap) qemu(fd, files int) []string {
	dev := fmt.Sprintf("tap,id=n0,fd=%d", fd)
	if t.vhost && files > 1 {
		dev += fmt.Sprintf(",vhost=on,vhostfd=%d", fd+1)
	}
	return []string{"-netdev", dev, "-device", "virtio-net-device,netdev=n0,mac=" + t.eth.HardwareAddr.String()}
}
