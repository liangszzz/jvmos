package main

import (
	"encoding/binary"
	"fmt"
	"syscall"
)

// The little of the kernel's routing netlink that the tap network needs: the images it runs in have no ip or tc.

var le = binary.LittleEndian

func attr(kind uint16, data []byte) []byte {
	b := make([]byte, 4, 4+len(data)+3)
	le.PutUint16(b, uint16(4+len(data)))
	le.PutUint16(b[2:], kind)
	b = append(b, data...)
	for len(b)%4 != 0 {
		b = append(b, 0)
	}
	return b
}
func attrs(a ...[]byte) []byte {
	var b []byte
	for _, x := range a {
		b = append(b, x...)
	}
	return b
}
func u32(v uint32) []byte  { return le.AppendUint32(nil, v) }
func name(s string) []byte { return append([]byte(s), 0) }

// One request; the answer is an acknowledgement.
func netlink(what string, kind, flags uint16, body ...[]byte) error {
	s, err := syscall.Socket(syscall.AF_NETLINK, syscall.SOCK_RAW|syscall.SOCK_CLOEXEC, syscall.NETLINK_ROUTE)
	if err != nil {
		return err
	}
	defer syscall.Close(s)
	data := attrs(body...)
	h := make([]byte, 16, 16+len(data))
	le.PutUint32(h, uint32(16+len(data)))
	le.PutUint16(h[4:], kind)
	le.PutUint16(h[6:], flags|syscall.NLM_F_REQUEST|syscall.NLM_F_ACK)
	le.PutUint32(h[8:], 1)
	if err := syscall.Sendto(s, append(h, data...), 0, &syscall.SockaddrNetlink{Family: syscall.AF_NETLINK}); err != nil {
		return fmt.Errorf("%s: %w", what, err)
	}
	r := make([]byte, 8192)
	n, _, err := syscall.Recvfrom(s, r, 0)
	if err != nil {
		return fmt.Errorf("%s: %w", what, err)
	}
	if n >= 20 && le.Uint16(r[4:]) == syscall.NLMSG_ERROR {
		if e := int32(le.Uint32(r[16:])); e != 0 {
			return fmt.Errorf("%s: %w", what, syscall.Errno(-e))
		}
	}
	return nil
}

const createExcl = syscall.NLM_F_CREATE | syscall.NLM_F_EXCL

func link(index int, up bool, a ...[]byte) error {
	h := make([]byte, 16)
	le.PutUint32(h[4:], uint32(index))
	if up {
		le.PutUint32(h[8:], syscall.IFF_UP)
		le.PutUint32(h[12:], syscall.IFF_UP)
	}
	return netlink("the interface's settings", syscall.RTM_NEWLINK, 0, h, attrs(a...))
}
func family(ip []byte) byte {
	if len(ip) == 4 {
		return syscall.AF_INET
	}
	return syscall.AF_INET6
}
func address(kind uint16, flags uint16, index int, ip []byte, prefix int) error {
	h := []byte{family(ip), byte(prefix), 0, 0, 0, 0, 0, 0}
	if len(ip) == 16 {
		h[2] = 2 // IFA_F_NODAD: usable at once
	}
	le.PutUint32(h[4:], uint32(index))
	return netlink("the interface's address", kind, flags, h, attr(syscall.IFA_LOCAL, ip), attr(syscall.IFA_ADDRESS, ip))
}
func routeTo(ip []byte, index int, source []byte) error {
	h := []byte{family(ip), byte(8 * len(ip)), 0, 0, syscall.RT_TABLE_MAIN, syscall.RTPROT_STATIC, syscall.RT_SCOPE_LINK, syscall.RTN_UNICAST, 0, 0, 0, 0}
	return netlink("the route", syscall.RTM_NEWROUTE, syscall.NLM_F_CREATE|syscall.NLM_F_REPLACE, h,
		attr(syscall.RTA_DST, ip), attr(syscall.RTA_OIF, u32(uint32(index))), attr(syscall.RTA_PREFSRC, source))
}
func neighbour(ip, mac []byte, index int) error {
	h := make([]byte, 12)
	h[0] = family(ip)
	le.PutUint32(h[4:], uint32(index))
	le.PutUint16(h[8:], 0x80) // permanent
	return netlink("the neighbour", syscall.RTM_NEWNEIGH, syscall.NLM_F_CREATE|syscall.NLM_F_REPLACE, h, attr(1, ip), attr(2, mac))
}

// ---- traffic control
const (
	ingress  = 0xffff0000
	allKinds = 0x0300 // ETH_P_ALL, ETH_P_IP, ETH_P_IPV6 in network byte order
	ipv4     = 0x0008
	ipv6     = 0xdd86
)

func tc(index int, handle, parent, info uint32) []byte {
	h := make([]byte, 20)
	le.PutUint32(h[4:], uint32(index))
	le.PutUint32(h[8:], handle)
	le.PutUint32(h[12:], parent)
	le.PutUint32(h[16:], info)
	return h
}

// A fresh ingress queue, without filters.
func ingressQueue(index int) error {
	netlink("", syscall.RTM_DELQDISC, 0, tc(index, ingress, 0xfffffff1, 0)) // of an earlier container of this pod
	return netlink("the ingress queue", syscall.RTM_NEWQDISC, createExcl, tc(index, ingress, 0xfffffff1, 0), attr(1, name("ingress")))
}

// A u32 filter for packets of one protocol (or all) whose network header has these bytes, four or a multiple, at an offset; none: every packet.
func filter(what string, index int, priority, proto uint32, value []byte, offset uint32, verdict ...[]byte) error {
	mask := []byte{255, 255, 255, 255}
	if value == nil {
		mask, value = make([]byte, 4), make([]byte, 4)
	}
	sel := []byte{1 /* terminal */, 0, byte(len(value) / 4), 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0}
	for i := 0; i < len(value); i += 4 {
		sel = attrs(sel, mask, value[i:i+4], u32(offset+uint32(i)), u32(0))
	}
	return netlink(what, syscall.RTM_NEWTFILTER, createExcl, tc(index, 0, ingress, priority<<16|proto),
		attr(1, name("u32")), attr(2, attrs(append([][]byte{attr(5, sel)}, verdict...)...)))
}

// Whatever comes in on one interface goes out on the other.
func redirect(from, to int, priority uint32) error {
	parms := attrs(u32(0), u32(0), u32(4 /* stolen */), u32(0), u32(0), u32(1 /* egress redirect */), u32(uint32(to)))
	mirred := attr(1, attrs(attr(1, name("mirred")), attr(2, attr(2, parms))))
	return filter("the redirection (tc: u32, mirred)", from, priority, allKinds, nil, 0, attr(7, mirred))
}

// Packets to this address are not redirected.
func keep(index int, ip []byte, priority uint32) error {
	proto, destination := uint32(ipv4), uint32(16)
	if len(ip) == 16 {
		proto, destination = ipv6, 24
	}
	return filter("the exception (tc: u32)", index, priority, proto, ip, destination, attr(1, u32(1)))
}
