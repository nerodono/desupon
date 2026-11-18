package bridge

import (
	"context"
	"crypto/tls"
	"crypto/x509"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net"
	"net/http"
	"net/http/httptrace"
	"net/netip"
	"strconv"
	"strings"
	"sync"
	"sync/atomic"
	"syscall"
	"time"

	"github.com/metacubex/mihomo/component/proxydialer"
	C "github.com/metacubex/mihomo/constant"
)

const (
	StageTransport = "transport"
	StageTLS       = "tls"
	StageGet204    = "get204"
)

const (
	defaultProbeTimeoutMs   = 5000
	defaultProbeConcurrency = 8
	maxProbeBody            = 64 << 10
	maxThroughputBytes      = 1 << 20
)

// ProbeRequest: NodesJSON is a TUN-less Mihomo config; DNSCSV and Interface* describe the underlying network.
// IPv4Only skips AAAA lookups: the network has no IPv6 or the user turned it off.
// TimeoutsJSON optionally maps a tag to its own timeout in milliseconds, overriding TimeoutMs.
type ProbeRequest struct {
	NodesJSON      string
	URL            string
	DNSCSV         string
	InterfaceName  string
	InterfaceIndex int32
	TimeoutMs      int32
	Concurrency    int32
	IPv4Only       bool
	TimeoutsJSON   string
}

// ProbeResult: OK means exactly HTTP 204 with an empty body; Stage names the step that failed or answered.
// ConnectMs is the time until the connection to the target was usable, FirstMs the first request including it,
// RttMs a second request on the same connection when Warm, else FirstMs.
type ProbeResult struct {
	OK        bool
	Stage     string
	Error     string
	Code      int32
	BodyLen   int32
	RttMs     int32
	ConnectMs int32
	FirstMs   int32
	Warm      bool
}

type probeNodeResult struct {
	Tag       string `json:"tag"`
	OK        bool   `json:"ok"`
	Stage     string `json:"stage"`
	Code      int    `json:"code"`
	BodyLen   int    `json:"body_len"`
	RttMs     int64  `json:"rtt_ms"`
	ConnectMs int64  `json:"connect_ms"`
	FirstMs   int64  `json:"first_ms"`
	Warm      bool   `json:"warm"`
	Error     string `json:"error,omitempty"`
}

// ThroughputResult: OK means an HTTP 200 answered; Bytes of its body arrived within BodyMs, capped by the request.
type ThroughputResult struct {
	OK     bool
	Code   int32
	Bytes  int32
	BodyMs int32
	Error  string
}

var probeStartedHook func()

func Probe(req *ProbeRequest, protector Protector) (string, error) {
	return onGoroutineErr(func() (string, error) { return probePool(req, protector) })
}
func probePool(req *ProbeRequest, protector Protector) (string, error) {
	if req == nil || req.URL == "" {
		return "", errors.New("probe: URL is required")
	}
	var raw map[string]any
	if err := json.Unmarshal([]byte(req.NodesJSON), &raw); err != nil {
		return "", err
	}
	if raw == nil {
		return "", errors.New("probe: configuration must be an object")
	}
	// Probes only instantiate proxy adapters: no config.Parse/Apply or shared DNS.
	for _, key := range []string{"tun", "listeners", "external-controller", "proxy-providers", "rule-providers", "inbounds", "services"} {
		if _, ok := raw[key]; ok {
			return "", fmt.Errorf("probe: config must not contain %s", key)
		}
	}
	dns, ok := firstDNSServer(req.DNSCSV)
	if !ok {
		return "", errors.New("probe: no underlying DNS server")
	}
	direct := newProbeDialer(protector, dns, req.IPv4Only)
	defs := map[string]map[string]any{}
	order := []string{}
	for _, m := range objects(raw["proxies"]) {
		name, _ := m["name"].(string)
		if name == "" {
			return "", errors.New("probe: proxy without name")
		}
		if _, exists := defs[name]; exists {
			return "", errors.New("probe: duplicate proxy name")
		}
		defs[name] = m
		order = append(order, name)
	}

	tags := map[string]bool{}
	for name := range defs {
		tags[name] = true
	}
	candidates := []string{}
	for _, name := range order {
		visited := map[string]bool{}
		for hop := name; hop != ""; {
			if visited[hop] {
				return "", errors.New("probe: cyclic dialer chain")
			}
			visited[hop] = true
			m, ok := defs[hop]
			if !ok {
				return "", fmt.Errorf("probe: unknown dialer %s", hop)
			}
			if err := validateProxy(m); err != nil {
				return "", err
			}
			hop, _ = m["dialer-proxy"].(string)
		}
		if !isChainHop(name, tags) {
			candidates = append(candidates, name)
		}
	}
	if probeStartedHook != nil {
		probeStartedHook()
	}
	timeouts := map[string]int32{}
	if req.TimeoutsJSON != "" {
		if err := json.Unmarshal([]byte(req.TimeoutsJSON), &timeouts); err != nil {
			return "", err
		}
	}
	sem := make(chan struct{}, positive(req.Concurrency, defaultProbeConcurrency))
	results := make([]probeNodeResult, len(candidates))
	var wg sync.WaitGroup

	for i, name := range candidates {
		wg.Go(func() {
			sem <- struct{}{}
			defer func() { <-sem }()
			timeout := time.Duration(positive(timeouts[name], positive(req.TimeoutMs, defaultProbeTimeoutMs))) * time.Millisecond
			ctx, cancel := context.WithTimeout(context.Background(), timeout)
			defer cancel()
			start := time.Now()
			p, closeProxies, err := buildProbeGraph(ctx, defs, name, direct)
			defer closeProxies()
			if err != nil {
				results[i] = probeNodeResult{Tag: name, Stage: StageTransport, Error: maskSecrets(err.Error())}
				return
			}
			setupMs := time.Since(start).Milliseconds()
			r := probeHTTP(ctx, proxydialer.New(p, false), req.URL, timeout)
			r.Tag = name
			r.ConnectMs += setupMs
			r.FirstMs += setupMs
			if !r.Warm {
				r.RttMs += setupMs
			}
			results[i] = r
		})
	}
	wg.Wait()
	b, err := json.Marshal(results)
	return string(b), err
}
func objects(v any) []map[string]any {
	var out []map[string]any
	list, _ := v.([]any)
	for _, item := range list {
		if m, ok := item.(map[string]any); ok {
			out = append(out, m)
		}
	}
	return out
}
func firstDNSServer(csv string) (string, bool) {
	var fallback string
	for _, s := range strings.Split(csv, ",") {
		ip, err := netip.ParseAddr(strings.TrimSpace(s))
		if err != nil {
			continue
		}
		if ip.Is4() {
			return ip.String(), true
		}
		if fallback == "" {
			fallback = ip.String()
		}
	}
	return fallback, fallback != ""
}

// maxChainHops matches the hop limit of the config generator, which tags hop i of node T as "T-i".
const maxChainHops = 3

// withoutChainHops drops the helper outbounds a chained node dials through; they are probed only as part of their node.
func withoutChainHops(dialers []C.Proxy) []C.Proxy {
	tags := make(map[string]bool, len(dialers))
	for _, d := range dialers {
		tags[d.Name()] = true
	}
	out := dialers[:0:0]
	for _, d := range dialers {
		if !isChainHop(d.Name(), tags) {
			out = append(out, d)
		}
	}
	return out
}

func isChainHop(tag string, tags map[string]bool) bool {
	i := strings.LastIndexByte(tag, '-')
	if i <= 0 || i != len(tag)-2 {
		return false
	}
	n := tag[i+1] - '0'
	return n >= 1 && n <= maxChainHops && tags[tag[:i]]
}

// A private dialer keeps probe DNS, socket protection and IPv4 policy independent
// of Mihomo's process-wide live resolver and proxy registry.
type probeDialer struct {
	d          net.Dialer
	protector  Protector
	ipv4Only   bool
	dnsAddress string
}

func newProbeDialer(p Protector, dns string, ipv4 bool) *probeDialer {
	control := func(_, _ string, c syscall.RawConn) error { return protectSocket(p, c) }
	r := &net.Resolver{PreferGo: true, Dial: func(ctx context.Context, network, address string) (net.Conn, error) {
		d := net.Dialer{Control: control}
		address = dns
		if _, _, err := net.SplitHostPort(address); err != nil {
			address = net.JoinHostPort(dns, "53")
		}
		return d.DialContext(ctx, network, address)
	}}
	return &probeDialer{d: net.Dialer{Control: control, Resolver: r}, protector: p, ipv4Only: ipv4, dnsAddress: dns}
}
func (d *probeDialer) DialContext(ctx context.Context, network, address string) (net.Conn, error) {
	if d.ipv4Only && (network == "tcp" || network == "udp") {
		network += "4"
	}
	return d.d.DialContext(ctx, network, address)
}
func (d *probeDialer) ListenPacket(ctx context.Context, network, address string, remote netip.AddrPort) (net.PacketConn, error) {
	lc := net.ListenConfig{Control: func(_, _ string, c syscall.RawConn) error { return protectSocket(d.protector, c) }}
	if d.ipv4Only && network == "udp" {
		network = "udp4"
	}
	return lc.ListenPacket(ctx, network, address)
}
func ProbeOutbound(e *Engine, tag, url string, timeoutMs int32) (*ProbeResult, error) {
	return onGoroutineErr(func() (*ProbeResult, error) {
		ctx, p, err := liveProxy(e, tag)
		if err != nil {
			return nil, err
		}
		r := probeHTTP(ctx, proxydialer.New(p, false), url, time.Duration(positive(timeoutMs, defaultProbeTimeoutMs))*time.Millisecond)
		return r.result(), nil
	})
}
func (r probeNodeResult) result() *ProbeResult {
	return &ProbeResult{OK: r.OK, Stage: r.Stage, Error: r.Error, Code: int32(r.Code), BodyLen: int32(r.BodyLen), RttMs: int32(r.RttMs), ConnectMs: int32(r.ConnectMs), FirstMs: int32(r.FirstMs), Warm: r.Warm}
}
func ThroughputOutbound(e *Engine, tag, url string, maxBytes, timeoutMs int32) (*ThroughputResult, error) {
	return onGoroutineErr(func() (*ThroughputResult, error) {
		ctx, p, err := liveProxy(e, tag)
		if err != nil {
			return nil, err
		}
		limit := min(int64(positive(maxBytes, maxProbeBody)), int64(maxThroughputBytes))
		return throughputHTTP(ctx, proxydialer.New(p, false), url, limit, time.Duration(positive(timeoutMs, defaultProbeTimeoutMs))*time.Millisecond), nil
	})
}
func throughputHTTP(parent context.Context, dialer C.Dialer, url string, limit int64, timeout time.Duration) *ThroughputResult {
	ctx, cancel := context.WithTimeout(parent, timeout)
	defer cancel()
	transport := newProbeTransport(dialer, nil)
	defer transport.CloseIdleConnections()
	client := &http.Client{Transport: transport}
	req, err := http.NewRequestWithContext(ctx, http.MethodGet, url, nil)
	if err != nil {
		return &ThroughputResult{Error: err.Error()}
	}
	resp, err := client.Do(req)
	if err != nil {
		return &ThroughputResult{Error: maskSecrets(err.Error())}
	}
	defer resp.Body.Close()
	start := time.Now()
	n, err := io.Copy(io.Discard, io.LimitReader(resp.Body, limit))
	r := &ThroughputResult{OK: resp.StatusCode == http.StatusOK, Code: int32(resp.StatusCode), Bytes: int32(n), BodyMs: int32(time.Since(start).Milliseconds())}
	if !r.OK {
		r.Error = "unexpected response " + resp.Status
	} else if err != nil {
		r.Error = maskSecrets(err.Error())
	}
	return r
}

func newProbeTransport(dialer C.Dialer, dialed *atomic.Bool) *http.Transport {
	return &http.Transport{
		DialContext: func(ctx context.Context, network, addr string) (net.Conn, error) {
			conn, err := dialer.DialContext(ctx, network, addr)
			if err == nil && dialed != nil {
				dialed.Store(true)
			}
			return conn, err
		},
		TLSClientConfig:     &tls.Config{RootCAs: probeRootPool},
		ForceAttemptHTTP2:   true,
		MaxIdleConnsPerHost: 1,
	}
}

// probeRootPool replaces the system roots in tests only.
var probeRootPool *x509.CertPool

// probeHTTP measures in stages over one kept connection: connect, a first request, then a warm second one.
// A failed second request still passes, with the first request's time and Warm unset.
// HTTP keepalive supplies the warm request; a KeepSession context would leave an unselected proxy's
// idle transport alive after the probe closes, including its periodic QUIC keepalives.
func probeHTTP(parent context.Context, dialer C.Dialer, url string, timeout time.Duration) probeNodeResult {
	ctx, cancel := context.WithTimeout(parent, timeout)
	defer cancel()
	var dialed, tlsDone atomic.Bool
	transport := newProbeTransport(dialer, &dialed)
	defer transport.CloseIdleConnections()
	client := &http.Client{
		Transport:     transport,
		CheckRedirect: func(*http.Request, []*http.Request) error { return http.ErrUseLastResponse },
	}
	start := time.Now()
	var connectAt atomic.Int64
	trace := &httptrace.ClientTrace{
		TLSHandshakeDone: func(_ tls.ConnectionState, err error) { tlsDone.Store(err == nil) },
		GotConn: func(info httptrace.GotConnInfo) {
			if !info.Reused {
				connectAt.CompareAndSwap(0, int64(time.Since(start)))
			}
		},
	}
	get := func() (int, int64, error) {
		req, err := http.NewRequestWithContext(httptrace.WithClientTrace(ctx, trace), http.MethodGet, url, nil)
		if err != nil {
			return 0, 0, err
		}
		resp, err := client.Do(req)
		if err != nil {
			return 0, 0, err
		}
		n, _ := io.Copy(io.Discard, io.LimitReader(resp.Body, maxProbeBody))
		_ = resp.Body.Close()
		return resp.StatusCode, n, nil
	}
	code, n, err := get()
	if err != nil {
		stage := StageGet204
		switch {
		case !dialed.Load():
			stage = StageTransport
		case strings.HasPrefix(url, "https:") && !tlsDone.Load():
			stage = StageTLS
		}
		return probeNodeResult{Stage: stage, Error: maskSecrets(err.Error())}
	}
	first := time.Since(start)
	r := probeNodeResult{Stage: StageGet204, Code: code, BodyLen: int(n), RttMs: first.Milliseconds(), FirstMs: first.Milliseconds()}
	r.ConnectMs = time.Duration(connectAt.Load()).Milliseconds()
	if connectAt.Load() == 0 {
		r.ConnectMs = r.FirstMs
	}
	r.OK = code == http.StatusNoContent && n == 0
	if !r.OK {
		r.Error = "unexpected response " + strconv.Itoa(code) + " " + http.StatusText(code)
		return r
	}
	second := time.Now()
	if code, n, err := get(); err == nil && code == http.StatusNoContent && n == 0 {
		r.RttMs = time.Since(second).Milliseconds()
		r.Warm = true
	}
	return r
}

func positive(v int32, fallback int) int {
	if v > 0 {
		return int(v)
	}
	return fallback
}

func liveProxy(e *Engine, tag string) (context.Context, C.Proxy, error) {
	coreMu.Lock()
	defer coreMu.Unlock()
	if e == nil {
		return nil, nil, errors.New("engine required")
	}
	if err := e.running(); err != nil {
		return nil, nil, err
	}
	p, ok := e.cfg.Proxies[tag]
	if !ok {
		return nil, nil, errors.New("proxy not found")
	}
	return e.context, p, nil
}
