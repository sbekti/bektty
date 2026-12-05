// Package routing decides which IPs BekTTY reaches through the tailnet. Names are resolved before,
// by the caller. It has no cgo, so its tests run on the build machine.
package routing

import (
	"net/netip"
	"strings"
)

// Peer is what routing needs to know about another device on the tailnet.
type Peer struct {
	// IPs are the peer's Tailscale addresses.
	IPs []netip.Addr
	// Routes are the subnet routes the peer serves for the tailnet.
	Routes []netip.Prefix
}

// Table holds the tailnet's routes and the device's own.
type Table struct {
	Peers []Peer
	// SubnetRoutes is whether this node uses the subnet routes that peers serve.
	SubnetRoutes bool
	// Local holds the routes of the network the device uses, such as its Wi-Fi subnet.
	Local []netip.Prefix
}

// ByIP reports whether the tailnet reaches ip: a peer's Tailscale address, or an address in a
// subnet route. As in a routing table, the more specific route wins: a subnet route loses to an
// equal or narrower local route, so a host on the device's own network stays on that network.
func (t Table) ByIP(ip netip.Addr) bool {
	ip = ip.Unmap()
	local := longest(t.Local, ip)
	for _, peer := range t.Peers {
		for _, each := range peer.IPs {
			if each == ip {
				return true
			}
		}
		if t.SubnetRoutes && longest(peer.Routes, ip) > local {
			return true
		}
	}
	return false
}

// ParsePrefixes reads prefixes separated by spaces, such as "192.168.1.0/24 fd00::/64", and skips
// any it can't read.
func ParsePrefixes(text string) []netip.Prefix {
	var prefixes []netip.Prefix
	for _, field := range strings.Fields(text) {
		if prefix, err := netip.ParsePrefix(field); err == nil {
			prefixes = append(prefixes, prefix)
		}
	}
	return prefixes
}

// longest returns the length of the longest prefix that contains ip, or -1 when none does.
func longest(prefixes []netip.Prefix, ip netip.Addr) int {
	bits := -1
	for _, prefix := range prefixes {
		if prefix.Contains(ip) && prefix.Bits() > bits {
			bits = prefix.Bits()
		}
	}
	return bits
}
