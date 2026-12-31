package main

import (
	"bytes"
	"encoding/hex"
	"net"
	"strconv"
	"strings"
)

// A container's IPv6: its global address, the prefix length of the neighbours it reaches without a router, that router.
type ip6 struct {
	dev    string
	ip     net.IP // nil: none
	length int    // of the address as the interface has it
	onLink int    // 128: everything goes through the router, as with Calico and kindnet
	gw     net.IP // nil: none
}

// From /proc/net/if_inet6 and /proc/net/ipv6_route; dev "": the interface the default route leaves by, or the first with an address.
func findIP6(dev, addresses, routes string) ip6 {
	const ( // flags of an address
		temporary  = 0x01
		dadFailed  = 0x08
		deprecated = 0x20
	)
	type route struct {
		to, via net.IP
		length  int
		metric  uint64
		dev     string
	}
	var table []route
	for _, l := range strings.Split(routes, "\n") { // to, its length, from, its length, via, metric, references, use, flags, device
		w := strings.Fields(l)
		if len(w) < 10 {
			continue
		}
		to, e1 := hex.DecodeString(w[0])
		via, e2 := hex.DecodeString(w[4])
		length, e3 := strconv.ParseUint(w[1], 16, 8)
		metric, e4 := strconv.ParseUint(w[5], 16, 32)
		flags, e5 := strconv.ParseUint(w[8], 16, 32)
		if e1 == nil && e2 == nil && e3 == nil && e4 == nil && e5 == nil && len(to) == 16 && len(via) == 16 && flags&0x200 == 0 /* not "unreachable" */ {
			table = append(table, route{to, via, int(length), metric, w[9]})
		}
	}
	router := func(dev string) (string, net.IP) {
		var best *route
		for i, r := range table {
			if r.length == 0 && !r.via.IsUnspecified() && (dev == "" || r.dev == dev) && (best == nil || r.metric < best.metric) {
				best = &table[i]
			}
		}
		if best == nil {
			return dev, nil
		}
		return best.dev, best.via
	}
	c := ip6{}
	c.dev, c.gw = router(dev)
	for _, l := range strings.Split(addresses, "\n") { // address, interface number, prefix length, scope, flags, device
		w := strings.Fields(l)
		if len(w) < 6 || w[3] != "00" || c.dev != "" && w[5] != c.dev {
			continue
		}
		ip, e1 := hex.DecodeString(w[0])
		length, e2 := strconv.ParseUint(w[2], 16, 8)
		flags, e3 := strconv.ParseUint(w[4], 16, 32)
		if e1 != nil || e2 != nil || e3 != nil || len(ip) != 16 || length > 128 || flags&(temporary|dadFailed|deprecated) != 0 {
			continue
		}
		c.dev, c.ip, c.length, c.onLink = w[5], ip, int(length), 128
		break
	}
	if c.ip == nil {
		return ip6{}
	}
	subnet := c.ip.Mask(net.CIDRMask(c.length, 128))
	for _, r := range table {
		if r.dev == c.dev && r.length == c.length && r.via.IsUnspecified() && bytes.Equal(r.to, subnet) {
			c.onLink = c.length
		}
	}
	return c
}

func containerIP6(dev string) ip6 {
	return findIP6(dev, readLine("/proc/net/if_inet6"), readLine("/proc/net/ipv6_route"))
}

// For the kernel: what NetworkInterface shows.
func (c ip6) kernelArgument() string {
	if c.ip == nil {
		return ""
	}
	return " jv.ip6=" + hex.EncodeToString(c.ip) + "/" + hex.EncodeToString([]byte{byte(c.length)})
}
