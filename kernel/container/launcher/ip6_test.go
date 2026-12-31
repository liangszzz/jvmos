package main

import (
	"net"
	"strings"
	"testing"
)

const lo6 = "00000000000000000000000000000001 01 80 10 80       lo\n"

func TestFindIP6(t *testing.T) {
	link := "fe800000000000000042acfffe110002 05 40 20 80     eth0\n"
	docker := "fd770001000000000000000000000002 05 40 00 82     eth0\n"
	// to, length, from, length, via, metric, references, use, flags, device
	none := " 00000000000000000000000000000000 00 "
	rest := " 00000001 00000000 "
	onLink := "fd770001000000000000000000000000 40" + none + "00000000000000000000000000000000 00000100" + rest + "00000001     eth0\n"
	router := "00000000000000000000000000000000 00" + none + "fd770001000000000000000000000001 00000400" + rest + "00000003     eth0\n"
	calicoRouter := "00000000000000000000000000000000 00" + none + "fe80000000000000eceeeefffeeeeeee 00000400" + rest + "00000003     eth0\n"
	kindRoute := "fd770001000000000000000000000000 40" + none + "fd770001000000000000000000000001 00000400" + rest + "00000003     eth0\n"
	reject := "00000000000000000000000000000000 00" + none + "00000000000000000000000000000000 ffffffff" + rest + "00200200       lo\n"
	for _, x := range []struct{ what, dev, addresses, routes, want string }{
		{"docker", "eth0", lo6 + docker + link, onLink + router + reject, "eth0 fd77:1::2/64/64 fd77:1::1"},
		{"docker, IPv6 alone", "", lo6 + docker + link, onLink + router + reject, "eth0 fd77:1::2/64/64 fd77:1::1"},
		{"kindnet: neighbours through the router too", "eth0", lo6 + docker + link, kindRoute + router, "eth0 fd77:1::2/64/128 fd77:1::1"},
		{"calico", "eth0", lo6 + "fd770005000000000000000000000002 04 80 00 80     eth0\n", calicoRouter, "eth0 fd77:5::2/128/128 fe80::ecee:eeff:feee:eeee"},
		{"link-local only", "eth0", lo6 + link, reject, ""},
		{"temporary address first", "eth0", "fd770001000000000000000000000009 05 40 00 01     eth0\n" + docker, onLink, "eth0 fd77:1::2/64/64 -"},
		{"on another interface", "eth1", lo6 + docker, onLink + router, ""},
		{"no IPv6 in the kernel", "eth0", "", "", ""},
	} {
		c := findIP6(x.dev, x.addresses, x.routes)
		got := ""
		if c.ip != nil {
			n := &tap{six: c, inner: true}
			got = c.dev + " " + n.note()[len("jvmos - - "):]
		}
		if got != x.want {
			t.Errorf("%s: got %q, want %q", x.what, got, x.want)
		}
	}
	if a := findIP6("eth0", docker, "").kernelArgument(); a != " jv.ip6=fd770001000000000000000000000002/40" {
		t.Error(a)
	}
}

func TestNote(t *testing.T) {
	four := tap{ip: net.IPv4(10, 1, 2, 3).To4(), gw: net.IPv4(10, 1, 2, 1).To4(), prefix: 24}
	six := ip6{ip: net.ParseIP("fd00::5"), length: 64, onLink: 128, gw: net.ParseIP("fe80::1")}
	both, alone, noRouter := four, tap{inner: true, six: six}, four
	both.six = six
	noRouter.six = six
	noRouter.six.gw = nil
	for _, x := range []tap{four, both, alone, noRouter} {
		var y tap
		if n := x.note(); !y.recall(n) {
			t.Errorf("%q is not understood", n)
		} else if y.inner = y.ip == nil; y.note() != n {
			t.Errorf("%q became %q", n, y.note())
		}
	}
	var old tap
	if !old.recall("jvmos 10.1.2.3/24 10.1.2.1") || old.note() != four.note() {
		t.Errorf("the earlier form became %q", old.note())
	}
	for _, bad := range []string{"", "jvmos", "eth0 of a pod", "jvmos - - - -", "jvmos x/24 10.1.2.1 - -"} {
		if new(tap).recall(bad) {
			t.Errorf("%q was accepted", bad)
		}
	}
}

func TestOnLink4(t *testing.T) {
	head := "Iface\tDestination\tGateway \tFlags\tRefCnt\tUse\tMetric\tMask\t\tMTU\tWindow\tIRTT\n"
	ip := net.IPv4(10, 244, 0, 5).To4()
	docker := head + "eth0\t00000000\t0100F40A\t0003\t0\t0\t0\t00000000\t0\t0\t0\neth0\t0000F40A\t00000000\t0001\t0\t0\t0\t00FFFFFF\t0\t0\t0\n"
	kindnet := head + "eth0\t00000000\t0100F40A\t0003\t0\t0\t0\t00000000\t0\t0\t0\neth0\t0000F40A\t0100F40A\t0003\t0\t0\t0\t00FFFFFF\t0\t0\t0\neth0\t0100F40A\t00000000\t0005\t0\t0\t0\tFFFFFFFF\t0\t0\t0\n"
	if n := onLink4(docker, "eth0", ip, 24); n != 24 {
		t.Error("docker", n)
	}
	if n := onLink4(kindnet, "eth0", ip, 24); n != 32 {
		t.Error("kindnet", n)
	}
}

func TestGuestServers(t *testing.T) {
	for _, x := range []struct{ in, want string }{{"", guestDNS}, {"10.96.0.10", guestDNS}, {"fd00::a", guestDNS6}, {"fd00::a 10.96.0.10 fd00::b", guestDNS6 + " " + guestDNS}} {
		if got := strings.Join(guestServers(strings.Fields(x.in)), " "); got != x.want {
			t.Errorf("%q: %q, want %q", x.in, got, x.want)
		}
	}
}
