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
	"sync"
	"time"
	"unsafe"

	"github.com/sbekti/bektty/native/tailscale/routing"
	"golang.org/x/net/dns/dnsmessage"
	"tailscale.com/client/local"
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

// localClient talks to the running node, as the tailscale command does.
func localClient() (*local.Client, error) {
	s := current()
	if s == nil {
		return nil, errors.New("tailscale is off")
	}
	return s.LocalClient()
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
	client, err := localClient()
	if err != nil {
		return nil, err
	}
	ctx, cancel := context.WithTimeout(context.Background(), queryTimeout)
	defer cancel()
	return client.Status(ctx)
}

// login starts an interactive login and returns its URL, for the user to open in a browser.
func login() (string, error) {
	client, err := localClient()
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

// configure sets the node's name in the tailnet, which its MagicDNS name comes from, and whether it
// uses the subnet routes peers serve and the tailnet's DNS, as "tailscale set" does with
// --hostname, --accept-routes, and --accept-dns. With online false, the node leaves the tailnet but
// stays signed in, as with "tailscale down".
func configure(hostname string, subnetRoutes, dns, online bool) error {
	client, err := localClient()
	if err != nil {
		return err
	}
	ctx, cancel := context.WithTimeout(context.Background(), queryTimeout)
	defer cancel()
	_, err = client.EditPrefs(ctx, &ipn.MaskedPrefs{
		Prefs:          ipn.Prefs{Hostname: hostname, RouteAll: subnetRoutes, CorpDNS: dns, WantRunning: online},
		HostnameSet:    true,
		RouteAllSet:    true,
		CorpDNSSet:     true,
		WantRunningSet: true,
	})
	return err
}

func logout() error {
	client, err := localClient()
	if err != nil {
		return err
	}
	ctx, cancel := context.WithTimeout(context.Background(), queryTimeout)
	defer cancel()
	return client.Logout(ctx)
}

// route returns the IP to dial for address, a name or an IP, when the tailnet reaches it, or "" when
// it doesn't. local holds the routes of the device's own network (see routing.Table).
func route(address, local string) string {
	client, err := localClient()
	if err != nil {
		return ""
	}
	ctx, cancel := context.WithTimeout(context.Background(), queryTimeout)
	defer cancel()
	st, err := client.Status(ctx)
	if err != nil || st.BackendState != ipn.Running.String() {
		return ""
	}
	prefs, err := client.GetPrefs(ctx)
	if err != nil {
		return ""
	}
	table := routing.Table{SubnetRoutes: prefs.RouteAll, Local: routing.ParsePrefixes(local)}
	for _, peer := range st.Peer {
		each := routing.Peer{IPs: peer.TailscaleIPs}
		if peer.PrimaryRoutes != nil {
			each.Routes = peer.PrimaryRoutes.AsSlice()
		}
		table.Peers = append(table.Peers, each)
	}
	for _, ip := range resolve(ctx, client, address, prefs.CorpDNS) {
		if table.ByIP(ip) {
			return ip.String()
		}
	}
	return ""
}

// resolve returns address as an IP, or the IPs of the name. With the tailnet's DNS on, it asks the
// node's resolver first, as 100.100.100.100 answers on other devices: MagicDNS names and split DNS
// domains. Then it asks the device's DNS.
func resolve(ctx context.Context, client *local.Client, address string, tailnetDNS bool) []netip.Addr {
	if ip, err := netip.ParseAddr(address); err == nil {
		return []netip.Addr{ip}
	}
	if tailnetDNS {
		if ips := lookup(ctx, client, address); len(ips) > 0 {
			return ips
		}
	}
	ips, _ := net.DefaultResolver.LookupNetIP(ctx, "ip", address)
	return ips
}

// lookup asks the node's resolver for the IPv4 and IPv6 addresses of name.
func lookup(ctx context.Context, client *local.Client, name string) []netip.Addr {
	var ips []netip.Addr
	for _, kind := range []string{"A", "AAAA"} {
		answer, _, err := client.QueryDNS(ctx, name, kind)
		if err != nil {
			continue
		}
		var parser dnsmessage.Parser
		if _, err := parser.Start(answer); err != nil || parser.SkipAllQuestions() != nil {
			continue
		}
		for {
			header, err := parser.AnswerHeader()
			if err != nil {
				break
			}
			switch header.Type {
			case dnsmessage.TypeA:
				if record, err := parser.AResource(); err == nil {
					ips = append(ips, netip.AddrFrom4(record.A))
				}
			case dnsmessage.TypeAAAA:
				if record, err := parser.AAAAResource(); err == nil {
					ips = append(ips, netip.AddrFrom16(record.AAAA))
				}
			default:
				if parser.SkipAnswer() != nil {
					return ips
				}
			}
		}
	}
	return ips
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
