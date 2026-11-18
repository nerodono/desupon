package bridge

import (
	"context"
	"crypto/ecdh"
	"crypto/rand"
	"encoding/base64"
	"encoding/hex"
	"errors"
	"fmt"
	"net"
	"net/http"
	"net/netip"
	"os"
	"strconv"
	"strings"
	"sync"
	"sync/atomic"
	"testing"
	"time"

	"github.com/metacubex/mihomo/component/proxydialer"
	"github.com/metacubex/mihomo/component/resolver"
	C "github.com/metacubex/mihomo/constant"
	"github.com/metacubex/mipstack"
	"github.com/metacubex/wireguard-go/conn"
	"github.com/metacubex/wireguard-go/device"
	"github.com/metacubex/wireguard-go/tun"
	D "github.com/miekg/dns"
)

// A placeholder VPN deliberately refuses DNS until a node has been selected.
// Pool probes must work in that state without replacing any live resolver.
type refusingProbeResolver struct {
	calls        atomic.Int32
	literalCalls atomic.Int32
}

func (r *refusingProbeResolver) LookupIP(_ context.Context, host string) ([]netip.Addr, error) {
	// Mihomo's common LookupIP path dispatches literals to the resolver too;
	// its real DNS resolver returns these locally before exchanging a query.
	if ip, err := netip.ParseAddr(host); err == nil {
		r.literalCalls.Add(1)
		return []netip.Addr{ip.Unmap()}, nil
	}
	r.calls.Add(1)
	return nil, fmt.Errorf("live DNS refuses pool probe for %s", host)
}
func (r *refusingProbeResolver) LookupIPv4(ctx context.Context, host string) ([]netip.Addr, error) {
	if ip, err := netip.ParseAddr(host); err == nil && !ip.Unmap().Is4() {
		return nil, resolver.ErrIPVersion
	}
	return r.LookupIP(ctx, host)
}
func (r *refusingProbeResolver) LookupIPv6(ctx context.Context, host string) ([]netip.Addr, error) {
	if ip, err := netip.ParseAddr(host); err == nil && !ip.Unmap().Is6() {
		return nil, resolver.ErrIPVersion
	}
	return r.LookupIP(ctx, host)
}
func (r *refusingProbeResolver) ResolveECH(context.Context, string) ([]byte, error) {
	r.calls.Add(1)
	return nil, errors.New("live DNS refuses ECH")
}
func (r *refusingProbeResolver) ExchangeContext(context.Context, *D.Msg) (*D.Msg, error) {
	r.calls.Add(1)
	return nil, errors.New("live DNS refuses exchange")
}
func (*refusingProbeResolver) Invalid() bool    { return true }
func (*refusingProbeResolver) ClearCache()      {}
func (*refusingProbeResolver) ResetConnection() {}

func refuseLiveProbeDNS(t *testing.T) *refusingProbeResolver {
	t.Helper()
	oldDefault, oldProxy, oldDirect, oldSystem := resolver.DefaultResolver, resolver.ProxyServerHostResolver, resolver.DirectHostResolver, resolver.SystemResolver
	r := new(refusingProbeResolver)
	resolver.DefaultResolver, resolver.ProxyServerHostResolver, resolver.DirectHostResolver, resolver.SystemResolver = r, r, r, r
	t.Cleanup(func() {
		if resolver.DefaultResolver != r || resolver.ProxyServerHostResolver != r || resolver.DirectHostResolver != r || resolver.SystemResolver != r {
			t.Error("standalone probe replaced a live DNS resolver")
		}
		resolver.DefaultResolver, resolver.ProxyServerHostResolver, resolver.DirectHostResolver, resolver.SystemResolver = oldDefault, oldProxy, oldDirect, oldSystem
		if calls := r.calls.Load(); calls != 0 {
			t.Errorf("standalone probe made %d queries through live DNS", calls)
		}
		if calls := r.literalCalls.Load(); calls != 0 {
			t.Logf("live resolver locally parsed %d IP literals without DNS queries", calls)
		}
	})
	return r
}

type probeDNSServer struct {
	address string
	mu      sync.Mutex
	queries map[D.Question]int
}

func privateProbeDNS(t *testing.T, addresses map[string]string, ech []byte) *probeDNSServer {
	t.Helper()
	socket, err := net.ListenPacket("udp4", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	s := &probeDNSServer{address: socket.LocalAddr().String(), queries: map[D.Question]int{}}
	started := make(chan struct{})
	server := &D.Server{PacketConn: socket, NotifyStartedFunc: func() { close(started) }, Handler: D.HandlerFunc(func(w D.ResponseWriter, query *D.Msg) {
		reply := new(D.Msg)
		reply.SetReply(query)
		for _, question := range query.Question {
			s.mu.Lock()
			s.queries[question]++
			s.mu.Unlock()
			header := D.RR_Header{Name: question.Name, Rrtype: question.Qtype, Class: D.ClassINET, Ttl: 30}
			host := strings.TrimSuffix(question.Name, ".")
			switch question.Qtype {
			case D.TypeA:
				if ip := net.ParseIP(addresses[host]).To4(); ip != nil {
					reply.Answer = append(reply.Answer, &D.A{Hdr: header, A: ip})
				}
			case D.TypeAAAA:
				if ip := net.ParseIP(addresses[host]); ip != nil && ip.To4() == nil {
					reply.Answer = append(reply.Answer, &D.AAAA{Hdr: header, AAAA: ip})
				}
			case D.TypeHTTPS:
				if len(ech) != 0 {
					reply.Answer = append(reply.Answer, &D.HTTPS{SVCB: D.SVCB{Hdr: header, Priority: 1, Target: ".", Value: []D.SVCBKeyValue{&D.SVCBECHConfig{ECH: ech}}}})
				}
			}
		}
		_ = w.WriteMsg(reply)
	})}
	go func() { _ = server.ActivateAndServe() }()
	<-started
	t.Cleanup(func() { _ = server.Shutdown() })
	return s
}

func (s *probeDNSServer) count(host string, kind uint16) int {
	s.mu.Lock()
	defer s.mu.Unlock()
	return s.queries[D.Question{Name: D.Fqdn(host), Qtype: kind, Qclass: D.ClassINET}]
}

func TestProbePrivateEndpointDNSAndECH(t *testing.T) {
	refuseLiveProbeDNS(t)
	echConfig := []byte{0, 4, 0xfe, 0x0d, 0, 0}
	dns := privateProbeDNS(t, map[string]string{"endpoint.test": "127.0.0.1", "peer.test": "127.0.0.2"}, echConfig)
	protector := new(countingProtector)
	direct := newProbeDialer(protector, dns.address, true)
	for _, kind := range []string{"hysteria", "hysteria2", "tuic"} {
		t.Run(kind, func(t *testing.T) {
			for _, sni := range []string{"", "certificate.test"} {
				raw := map[string]any{"type": kind, "server": "endpoint.test", "sni": sni}
				if err := prepareProbeProxy(context.Background(), raw, direct); err != nil {
					t.Fatal(err)
				}
				wantSNI := sni
				if wantSNI == "" {
					wantSNI = "endpoint.test"
				}
				if raw["server"] != "127.0.0.1" || raw["sni"] != wantSNI {
					t.Fatalf("resolved endpoint lost its TLS identity: %v", raw)
				}
			}
		})
	}
	peer := map[string]any{"server": "peer.test"}
	wg := map[string]any{"type": "wireguard", "peers": []any{peer}}
	if err := prepareProbeProxy(context.Background(), wg, direct); err != nil || peer["server"] != "127.0.0.2" {
		t.Fatalf("private WireGuard peer DNS: %v, %v", wg, err)
	}
	ech := map[string]any{"enable": true, "query-server-name": "ech.test"}
	raw := map[string]any{"type": "vless", "server": "endpoint.test", "ech-opts": ech}
	if err := prepareProbeProxy(context.Background(), raw, direct); err != nil {
		t.Fatal(err)
	}
	if ech["config"] != base64.StdEncoding.EncodeToString(echConfig) || dns.count("ech.test", D.TypeHTTPS) != 1 {
		t.Fatalf("ECH did not use the private DNS answer: %v", ech)
	}
	if protector.calls.Load() == 0 || dns.count("endpoint.test", D.TypeAAAA) != 0 {
		t.Fatal("private DNS bypassed socket protection or ignored IPv4-only policy")
	}
}

// Receiving a QUIC Initial is sufficient here: the test isolates endpoint DNS
// from protocol authentication, and never relies on an Internet proxy server.
func TestProbePrivateQUICEndpointTransport(t *testing.T) {
	// Cold-start Mihomo and an IPv4-only live VPN both have this flag set.
	// An independent pool probe must still honor its own IPv6 policy.
	previousIPv6 := resolver.DisableIPv6
	resolver.DisableIPv6 = true
	t.Cleanup(func() { resolver.DisableIPv6 = previousIPv6 })
	t.Run("ipv4", func(t *testing.T) { testProbePrivateQUICTransport(t, "udp4", "127.0.0.1", true) })
	t.Run("ipv6", func(t *testing.T) { testProbePrivateQUICTransport(t, "udp6", "::1", false) })
}

func testProbePrivateQUICTransport(t *testing.T, network, address string, ipv4Only bool) {
	refuseLiveProbeDNS(t)
	dns := privateProbeDNS(t, map[string]string{"quic.test": address}, nil)
	for _, kind := range []string{"hysteria", "hysteria2", "tuic"} {
		t.Run(kind, func(t *testing.T) {
			sink, err := net.ListenPacket(network, net.JoinHostPort(address, "0"))
			if err != nil {
				if network == "udp6" {
					t.Skipf("host IPv6 loopback is unavailable: %v", err)
				}
				t.Fatal(err)
			}
			defer sink.Close()
			protector := new(countingProtector)
			direct := newProbeDialer(protector, dns.address, ipv4Only)
			raw := map[string]any{"name": "candidate", "type": kind, "server": "quic.test", "port": sink.LocalAddr().(*net.UDPAddr).Port, "skip-cert-verify": true, "ip-version": "ipv4-prefer"}
			switch kind {
			case "hysteria":
				raw["up"], raw["down"], raw["auth-str"] = "10", "10", "secret"
			case "hysteria2":
				raw["password"] = "secret"
			case "tuic":
				raw["uuid"], raw["password"] = "00000000-0000-4000-8000-000000000001", "secret"
			}
			ctx, cancel := context.WithTimeout(context.Background(), 2*time.Second)
			defer cancel()
			proxy, closeAll, err := buildProbeGraph(ctx, map[string]map[string]any{"candidate": raw}, "candidate", direct)
			if err != nil {
				closeAll()
				t.Fatal(err)
			}
			done := make(chan error, 1)
			go func() {
				connection, err := proxy.DialContext(ctx, &C.Metadata{NetWork: C.TCP, Host: "target.test", DstPort: 80})
				if connection != nil {
					_ = connection.Close()
				}
				done <- err
			}()
			_ = sink.SetReadDeadline(time.Now().Add(time.Second))
			packet := make([]byte, 2048)
			n, _, err := sink.ReadFrom(packet)
			cancel()
			stopped := make(chan struct{})
			go func() {
				closeAll()
				<-done
				close(stopped)
			}()
			select {
			case <-stopped:
			case <-time.After(2 * time.Second):
				t.Error("closing a standalone QUIC probe exceeded two seconds")
				select {
				case <-stopped:
				case <-time.After(5 * time.Second):
					t.Fatal("standalone QUIC probe did not stop")
				}
			}
			if err != nil || n == 0 {
				t.Fatalf("QUIC transport did not reach the privately resolved server: %v", err)
			}
			if raw["server"] != "quic.test" || protector.calls.Load() < 2 {
				t.Fatal("probe mutated shared config or bypassed protected DNS/UDP sockets")
			}
		})
	}
}

type referenceWireGuardTun struct {
	*mipstack.Stack
	events chan tun.Event
	once   sync.Once
}

func (*referenceWireGuardTun) File() *os.File             { return nil }
func (d *referenceWireGuardTun) Events() <-chan tun.Event { return d.events }
func (d *referenceWireGuardTun) Close() error {
	d.once.Do(func() { close(d.events) })
	return d.Stack.Close()
}

// This peer uses wireguard-go directly and serves HTTP inside its IP stack,
// independently of Mihomo's outbound adapter and the host's routing table.
func referenceWireGuardHTTP(t *testing.T) (int, string, string) {
	t.Helper()
	serverKey, err := ecdh.X25519().GenerateKey(rand.Reader)
	if err != nil {
		t.Fatal(err)
	}
	clientKey, err := ecdh.X25519().GenerateKey(rand.Reader)
	if err != nil {
		t.Fatal(err)
	}
	stack, err := mipstack.New(mipstack.Config{LocalAddresses: []netip.Prefix{netip.MustParsePrefix("10.77.0.1/32")}, MTU: 1280})
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { _ = stack.Close() })
	if err = stack.Start(); err != nil {
		t.Fatal(err)
	}
	wgTun := &referenceWireGuardTun{Stack: stack, events: make(chan tun.Event, 1)}
	wg := device.NewDevice(wgTun, conn.NewDefaultBind(), device.NewLogger(device.LogLevelError, "probe-reference: "), 1)
	t.Cleanup(wg.Close)
	config := fmt.Sprintf("private_key=%s\nlisten_port=0\npublic_key=%s\nallowed_ip=10.77.0.2/32\n", hex.EncodeToString(serverKey.Bytes()), hex.EncodeToString(clientKey.PublicKey().Bytes()))
	if err = wg.IpcSet(config); err != nil {
		t.Fatal(err)
	}
	if err = wg.Up(); err != nil {
		t.Fatal(err)
	}
	state, err := wg.IpcGet()
	if err != nil {
		t.Fatal(err)
	}
	port := 0
	for _, line := range strings.Split(state, "\n") {
		if value, found := strings.CutPrefix(line, "listen_port="); found {
			port, err = strconv.Atoi(value)
			if err != nil {
				t.Fatal(err)
			}
		}
	}
	if port == 0 {
		t.Fatal("reference WireGuard peer did not bind UDP")
	}
	listener, err := stack.ListenTCP(context.Background(), "tcp", netip.MustParseAddrPort("10.77.0.1:8080"))
	if err != nil {
		t.Fatal(err)
	}
	server := &http.Server{Handler: http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.Host != "wg-target.test:8080" {
			w.WriteHeader(http.StatusBadRequest)
			return
		}
		w.WriteHeader(http.StatusNoContent)
	})}
	go func() { _ = server.Serve(listener) }()
	t.Cleanup(func() { _ = server.Close() })
	return port, base64.StdEncoding.EncodeToString(clientKey.Bytes()), base64.StdEncoding.EncodeToString(serverKey.PublicKey().Bytes())
}

func TestProbePrivateWireGuardEndpointAndTargetDNS(t *testing.T) {
	previousIPv6 := resolver.DisableIPv6
	resolver.DisableIPv6 = true
	t.Cleanup(func() { resolver.DisableIPv6 = previousIPv6 })
	t.Run("ipv4", func(t *testing.T) { testProbePrivateWireGuardDNS(t, "127.0.0.1", true) })
	t.Run("ipv6", func(t *testing.T) {
		check, err := net.ListenPacket("udp6", "[::1]:0")
		if err != nil {
			t.Skipf("host IPv6 loopback is unavailable: %v", err)
		}
		_ = check.Close()
		testProbePrivateWireGuardDNS(t, "::1", false)
	})
}

func testProbePrivateWireGuardDNS(t *testing.T, address string, ipv4Only bool) {
	refuseLiveProbeDNS(t)
	dns := privateProbeDNS(t, map[string]string{"wg-server.test": address, "wg-target.test": "10.77.0.1"}, nil)
	port, privateKey, publicKey := referenceWireGuardHTTP(t)
	protector := new(countingProtector)
	direct := newProbeDialer(protector, dns.address, ipv4Only)
	peer := map[string]any{"server": "wg-server.test", "port": port, "public-key": publicKey, "allowed-ips": []any{"0.0.0.0/0"}}
	raw := map[string]any{"name": "candidate", "type": "wireguard", "ip": "10.77.0.2", "private-key": privateKey, "mtu": 1280, "udp": true, "ip-version": "ipv4-prefer", "ip-stack": map[string]any{"mode": "gvisor"}, "peers": []any{peer}}
	ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
	defer cancel()
	proxy, closeAll, err := buildProbeGraph(ctx, map[string]map[string]any{"candidate": raw}, "candidate", direct)
	defer closeAll()
	if err != nil {
		t.Fatal(err)
	}
	result := probeHTTP(ctx, proxydialer.New(proxy, false), "http://wg-target.test:8080/generate_204", 5*time.Second)
	if !result.OK || !result.Warm {
		t.Fatalf("WireGuard standalone probe with refusing live DNS: %+v", result)
	}
	endpointType := uint16(D.TypeA)
	if !ipv4Only {
		endpointType = D.TypeAAAA
	}
	if dns.count("wg-server.test", endpointType) == 0 || dns.count("wg-target.test", D.TypeA) == 0 {
		t.Fatal("WireGuard did not resolve both endpoint and HTTP target through private DNS")
	}
	if peer["server"] != "wg-server.test" || protector.calls.Load() < 3 {
		t.Fatal("WireGuard probe mutated shared config or bypassed protected sockets")
	}
}
