// Package main builds libbektty-tailscale.so, BekTTY's own Tailscale node. It runs Tailscale in
// user space with tsnet, so BekTTY reaches tailnet hosts without the Android VPN slot. jni.c wraps
// these functions for Kotlin (session/Tailnet.kt).
package main

/*
#cgo LDFLAGS: -llog
#include <android/log.h>
#include <stdlib.h>

static void logLine(const char *line) { __android_log_write(ANDROID_LOG_INFO, "tailscale", line); }
*/
import "C"

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net"
	"net/netip"
	"strconv"
	"strings"
	"sync"
	"time"
	"unsafe"

	// Lists network interfaces and resolves names where Android denies apps netlink (golang/go#40569).
	_ "tailscale.com/feature/androidbin"
	"tailscale.com/ipn"
	"tailscale.com/ipn/ipnstate"
	"tailscale.com/tsnet"
)

const (
	dialTimeout  = 15 * time.Second
	queryTimeout = 10 * time.Second
)

var (
	mu       sync.Mutex
	server   *tsnet.Server
	forwards = map[int]net.Listener{}
)

func main() {}

// logf writes to Android's log. The build leaves out Tailscale's log upload (ts_omit_logtail).
func logf(format string, args ...any) {
	line := C.CString(fmt.Sprintf(format, args...))
	C.logLine(line)
	C.free(unsafe.Pointer(line))
}

func current() *tsnet.Server {
	mu.Lock()
	defer mu.Unlock()
	return server
}

// start runs the node with its state in dir. It signs in with the saved state, or waits for an
// interactive login, whose URL status reports.
func start(dir, hostname string) error {
	mu.Lock()
	defer mu.Unlock()
	if server != nil {
		return nil
	}
	s := &tsnet.Server{Dir: dir, Hostname: hostname, Logf: logf, UserLogf: logf}
	if err := s.Start(); err != nil {
		s.Close()
		return err
	}
	server = s
	return nil
}

// stop shuts the node down and closes every forward.
func stop() {
	mu.Lock()
	s := server
	server = nil
	listeners := forwards
	forwards = map[int]net.Listener{}
	mu.Unlock()
	for _, listener := range listeners {
		listener.Close()
	}
	if s != nil {
		s.Close()
	}
}

// status is what BekTTY shows about the node. Kotlin parses it (TailnetStatus).
type status struct {
	State       string       `json:"state"`
	User        string       `json:"user,omitempty"`
	Address     string       `json:"address,omitempty"`
	Relay       string       `json:"relay,omitempty"`
	Peers       int          `json:"peers"`
	Connections []connection `json:"connections"`
}

// connection is how the node reaches a peer it's talking to: direct, peer-relay, or relay.
type connection struct {
	Name string `json:"name"`
	Path string `json:"path"`
}

func statusJSON() string {
	out := status{State: "Stopped", Connections: []connection{}}
	if st, err := query(); err == nil {
		out.State = st.BackendState
		if self := st.Self; self != nil {
			out.Relay = self.Relay
			if user, ok := st.User[self.UserID]; ok {
				out.User = user.LoginName
			}
		}
		if len(st.TailscaleIPs) > 0 {
			out.Address = st.TailscaleIPs[0].String()
		}
		out.Peers = len(st.Peer)
		for _, peer := range st.Peer {
			if peer.Active {
				out.Connections = append(out.Connections, connection{peer.HostName, path(peer)})
			}
		}
	}
	text, _ := json.Marshal(out)
	return string(text)
}

func path(peer *ipnstate.PeerStatus) string {
	switch {
	case peer.CurAddr != "":
		return "direct"
	case peer.PeerRelay != "":
		return "peer-relay"
	default:
		return "relay"
	}
}

func query() (*ipnstate.Status, error) {
	s := current()
	if s == nil {
		return nil, errors.New("tailscale is off")
	}
	client, err := s.LocalClient()
	if err != nil {
		return nil, err
	}
	ctx, cancel := context.WithTimeout(context.Background(), queryTimeout)
	defer cancel()
	return client.Status(ctx)
}

// login starts an interactive login and returns its URL, for the user to open in a browser.
func login() (string, error) {
	s := current()
	if s == nil {
		return "", errors.New("tailscale is off")
	}
	client, err := s.LocalClient()
	if err != nil {
		return "", err
	}
	ctx, cancel := context.WithTimeout(context.Background(), queryTimeout)
	defer cancel()
	if err := client.StartLoginInteractive(ctx); err != nil {
		return "", err
	}
	for ctx.Err() == nil {
		if st, err := client.StatusWithoutPeers(ctx); err == nil && st.AuthURL != "" {
			return st.AuthURL, nil
		}
		time.Sleep(200 * time.Millisecond)
	}
	return "", errors.New("no login URL from the control server")
}

// setHostname changes the name the node gives the tailnet, which its MagicDNS name comes from.
func setHostname(hostname string) error {
	s := current()
	if s == nil {
		return errors.New("tailscale is off")
	}
	client, err := s.LocalClient()
	if err != nil {
		return err
	}
	ctx, cancel := context.WithTimeout(context.Background(), queryTimeout)
	defer cancel()
	_, err = client.EditPrefs(ctx, &ipn.MaskedPrefs{Prefs: ipn.Prefs{Hostname: hostname}, HostnameSet: true})
	return err
}

func logout() error {
	s := current()
	if s == nil {
		return errors.New("tailscale is off")
	}
	client, err := s.LocalClient()
	if err != nil {
		return err
	}
	ctx, cancel := context.WithTimeout(context.Background(), queryTimeout)
	defer cancel()
	return client.Logout(ctx)
}

// routes reports whether the tailnet reaches address: a peer's Tailscale IP or MagicDNS name, or an
// address in a subnet route this node accepts. As in a routing table, the more specific route wins: a
// subnet route loses to an equal or narrower route of the device's own network, given in local (such
// as "192.168.1.0/24 fd00::/64"), so a host on the same Wi-Fi stays on the Wi-Fi.
func routes(address, local string) bool {
	st, err := query()
	if err != nil || st.BackendState != ipn.Running.String() {
		return false
	}
	name := strings.ToLower(strings.TrimSuffix(address, "."))
	magicDNS := st.CurrentTailnet != nil && st.CurrentTailnet.MagicDNSEnabled
	ips := resolve(address)
	var localRoutes []netip.Prefix
	for _, field := range strings.Fields(local) {
		if prefix, err := netip.ParsePrefix(field); err == nil {
			localRoutes = append(localRoutes, prefix)
		}
	}
	for _, peer := range st.Peer {
		dnsName := strings.TrimSuffix(peer.DNSName, ".")
		if magicDNS && (name == dnsName || name+"."+st.CurrentTailnet.MagicDNSSuffix == dnsName) {
			return true
		}
		for _, ip := range ips {
			if contains(peer.TailscaleIPs, ip) {
				return true
			}
			if peer.PrimaryRoutes != nil && longest(peer.PrimaryRoutes.AsSlice(), ip) > longest(localRoutes, ip) {
				return true
			}
		}
	}
	return false
}

// resolve returns address as an IP, or the IPs the device's DNS gives for it.
func resolve(address string) []netip.Addr {
	if ip, err := netip.ParseAddr(address); err == nil {
		return []netip.Addr{ip}
	}
	ctx, cancel := context.WithTimeout(context.Background(), queryTimeout)
	defer cancel()
	ips, _ := net.DefaultResolver.LookupNetIP(ctx, "ip", address)
	return ips
}

func contains(ips []netip.Addr, ip netip.Addr) bool {
	for _, each := range ips {
		if each == ip.Unmap() {
			return true
		}
	}
	return false
}

// longest returns the length of the longest prefix that contains ip, or -1 when none does.
func longest(prefixes []netip.Prefix, ip netip.Addr) int {
	bits := -1
	for _, prefix := range prefixes {
		if prefix.Contains(ip.Unmap()) && prefix.Bits() > bits {
			bits = prefix.Bits()
		}
	}
	return bits
}

// forward listens on a loopback port and connects each connection to host:port over the tailnet.
// It returns the port. SSH and Eternal Terminal connect there, as they do to a jump host's tunnel.
func forward(host string, port int) (int, error) {
	listener, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		return 0, err
	}
	local := listener.Addr().(*net.TCPAddr).Port
	mu.Lock()
	forwards[local] = listener
	mu.Unlock()
	target := net.JoinHostPort(host, strconv.Itoa(port))
	go func() {
		for {
			conn, err := listener.Accept()
			if err != nil {
				return
			}
			go pipe(conn, target)
		}
	}()
	return local, nil
}

func closeForward(local int) {
	mu.Lock()
	listener := forwards[local]
	delete(forwards, local)
	mu.Unlock()
	if listener != nil {
		listener.Close()
	}
}

// pipe copies between a local connection and a new tailnet connection to target, until either ends.
func pipe(local net.Conn, target string) {
	defer local.Close()
	s := current()
	if s == nil {
		return
	}
	ctx, cancel := context.WithTimeout(context.Background(), dialTimeout)
	remote, err := s.Dial(ctx, "tcp", target)
	cancel()
	if err != nil {
		logf("bektty: dial %s: %v", target, err)
		return
	}
	defer remote.Close()
	done := make(chan struct{}, 2)
	go func() { io.Copy(remote, local); done <- struct{}{} }()
	go func() { io.Copy(local, remote); done <- struct{}{} }()
	<-done
}
