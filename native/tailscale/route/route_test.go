package route

import (
	"net/netip"
	"testing"
)

var table = Table{
	Peers: []Peer{
		{IPs: []netip.Addr{netip.MustParseAddr("100.64.0.1"), netip.MustParseAddr("fd7a:115c:a1e0::1")}},
		{
			IPs:    []netip.Addr{netip.MustParseAddr("100.64.0.2")},
			Routes: []netip.Prefix{netip.MustParsePrefix("10.0.0.0/8"), netip.MustParsePrefix("192.168.50.0/24")},
		},
	},
	SubnetRoutes: true,
	Local:        ParsePrefixes("10.1.2.0/24 192.168.50.0/25 fe80::/64 not-a-prefix"),
}

func TestByIP(t *testing.T) {
	for _, test := range []struct {
		ip   string
		want bool
	}{
		{"100.64.0.1", true},                   // a peer's Tailscale address
		{"fd7a:115c:a1e0::1", true},            // and its IPv6 one
		{"::ffff:100.64.0.1", true},            // written as IPv4-mapped IPv6
		{"100.64.0.9", false},                  // no peer has it
		{"10.9.9.9", true},                     // in a subnet route
		{"10.1.2.3", false},                    // on the device's own /24, inside the /8
		{"192.168.50.200", true},               // in the /24 route, outside the local /25
		{"192.168.50.10", false},               // the local /25 is narrower than the /24 route
		{"8.8.8.8", false},                     // nothing routes it
	} {
		if got := table.ByIP(netip.MustParseAddr(test.ip)); got != test.want {
			t.Errorf("ByIP(%s) = %v, want %v", test.ip, got, test.want)
		}
	}
}

func TestByIPWithoutSubnetRoutes(t *testing.T) {
	off := table
	off.SubnetRoutes = false
	if off.ByIP(netip.MustParseAddr("10.9.9.9")) {
		t.Error("a subnet route was used while subnet routes are off")
	}
	if !off.ByIP(netip.MustParseAddr("100.64.0.1")) {
		t.Error("a peer's Tailscale address must still go through the tailnet")
	}
}
