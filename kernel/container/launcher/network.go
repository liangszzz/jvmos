package main

import (
	"fmt"
	"net"
	"os"
	"strconv"
	"strings"
)

// How the machine is connected.
//
// user (the default): QEMU's own network stack. Needs no privilege. Connections end in the emulator, which opens them again on
// the other side: the application sees 10.0.2.2 as the peer of every incoming one, and only TCP and UDP get through. A port is
// open outside from the moment the application listens on it, so TCP probes mean what they should.
//
// tap: the machine takes over the container's interface with its address (tap.go). Needs NET_ADMIN and /dev/net/tun.
type network struct {
	reach   string // where this container reaches the machine
	shown   string // the container's own address, "" if it has none
	dns     []string
	search  []string
	ndots   int
	tap     *tap
	files   []*os.File
	proxies *proxies
}

func containerAddress() string {
	addrs, _ := net.InterfaceAddrs()
	for _, a := range addrs {
		if n, ok := a.(*net.IPNet); ok && n.IP.To4() != nil && n.IP.IsGlobalUnicast() {
			return n.IP.String()
		}
	}
	return ""
}

func (n *network) resolvConf() {
	n.ndots = 1
	for _, l := range strings.Split(readLine("/etc/resolv.conf"), "\n") {
		w := strings.Fields(l)
		if len(w) < 2 {
			continue
		}
		switch w[0] {
		case "nameserver":
			if ip := net.ParseIP(w[1]); ip != nil && ip.To4() != nil {
				n.dns = append(n.dns, w[1])
			}
		case "domain":
			n.search = w[1:2]
		case "search":
			n.search = w[1:]
		case "options":
			for _, o := range w[1:] {
				if v, ok := strings.CutPrefix(o, "ndots:"); ok {
					n.ndots, _ = strconv.Atoi(v)
				}
			}
		}
	}
	if s := os.Getenv("JVMOS_DNS"); s != "" {
		n.dns = strings.Split(s, ",")
	}
}

func userNetwork() *network {
	n := &network{reach: "127.0.0.1", shown: containerAddress()}
	n.resolvConf()
	if os.Getenv("JVMOS_DNS") == "" {
		n.dns = []string{guestDNS} // QEMU passes the questions on to the container's server
	}
	return n
}

// For the Java kernel.
func (n *network) properties() []string {
	p := []string{"-Djvmos.dns=" + strings.Join(n.dns, ","), "-Djvmos.dns.search=" + strings.Join(n.search, ","), fmt.Sprintf("-Djvmos.dns.ndots=%d", n.ndots)}
	if n.tap != nil {
		return append(p, n.tap.properties()...)
	}
	p = append(p, "-Djvmos.ip="+guestAddress, "-Djvmos.gw="+guestGateway, "-Djvmos.neighbours="+guestGateway, "-Djvmos.ip6=off", "-Djvmos.tcp.probe.ms=10")
	if n.shown != "" {
		p = append(p, "-Djvmos.ip.shown="+n.shown)
	}
	return p
}

// For QEMU; the network's files are passed to it from descriptor fd on.
func (n *network) qemu(fd int) []string {
	if n.tap != nil {
		return n.tap.qemu(fd, len(n.files))
	}
	a := []string{"-netdev", fmt.Sprintf("user,id=n0,hostfwd=tcp:127.0.0.1:%d-:%d", adminPort(), adminPort()), "-device", "virtio-net-device,netdev=n0"}
	if f := os.Getenv("JVMOS_PCAP"); f != "" { // the packets' headers only: what they carry is nobody's business
		a = append(a, "-object", "filter-dump,id=dump,netdev=n0,maxlen=94,file="+strings.ReplaceAll(f, ",", ",,"))
	}
	return a
}

// The application started or stopped listening on a port.
func (n *network) port(q *qmp, open bool, proto string, port int) error {
	if n.tap != nil {
		if proto == "tcp" {
			return n.proxies.set(open, port)
		}
		return nil
	}
	if open {
		return q.monitor(fmt.Sprintf("hostfwd_add n0 %s::%d-:%d", proto, port, port))
	}
	q.monitor(fmt.Sprintf("hostfwd_remove n0 %s::%d", proto, port)) // says "removed"
	return nil
}
