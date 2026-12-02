package bridge

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"net/netip"
	"slices"
	"strings"
	"sync"
	"syscall"

	"github.com/metacubex/mihomo/adapter"
	"github.com/metacubex/mihomo/adapter/outboundgroup"
	"github.com/metacubex/mihomo/common/orderedmap"
	"github.com/metacubex/mihomo/component/process"
	"github.com/metacubex/mihomo/component/resolver"
	"github.com/metacubex/mihomo/config"
	C "github.com/metacubex/mihomo/constant"
	"github.com/metacubex/mihomo/hub/executor"
	"github.com/metacubex/mihomo/listener"
	LC "github.com/metacubex/mihomo/listener/config"
	"github.com/metacubex/mihomo/tunnel"
	"github.com/metacubex/mihomo/tunnel/statistic"
)

// Mihomo has one process-wide tunnel. Serializing ownership prevents a stale Engine
// from stopping or inspecting a later VPN session.
var coreMu sync.Mutex
var activeEngine *Engine

type Engine struct {
	logs      logBuffer
	protector Protector
	cfg       *config.Config
	proxies   map[string]map[string]any
	resetters map[string]*resettableAdapter
	closed    bool
	owner     OwnerResolver
	dnsCSV    string
	content   string
	context   context.Context
	cancel    context.CancelFunc
}

func NewEngine(protector Protector) *Engine { return &Engine{protector: protector} }

func CheckConfig(content string) error {
	return onGoroutineError(func() error {
		coreMu.Lock()
		defer coreMu.Unlock()
		c, _, err := parseConfig(content)
		if c != nil {
			closeConfig(c)
		}
		return err
	})
}

func parseConfig(content string) (*config.Config, map[string]map[string]any, error) {
	var raw map[string]any
	if err := json.Unmarshal([]byte(content), &raw); err != nil {
		return nil, nil, err
	}
	if raw == nil {
		return nil, nil, errors.New("configuration must be an object")
	}
	for _, key := range []string{"port", "socks-port", "mixed-port", "redir-port", "tproxy-port"} {
		if n, ok := raw[key].(float64); ok && n != 0 {
			return nil, nil, fmt.Errorf("%s must be disabled", key)
		}
	}
	for _, key := range []string{"external-controller", "external-controller-unix", "external-controller-pipe", "external-controller-tls", "listeners", "tunnels", "proxy-providers", "ss-config", "vmess-config", "tuic-server"} {
		if v, ok := raw[key]; ok && v != "" && v != nil {
			return nil, nil, fmt.Errorf("%s is not supported by the embedded core", key)
		}
	}
	raw["profile"] = map[string]any{"store-selected": false, "store-fake-ip": false}
	raw["geo-auto-update"] = false
	raw["find-process-mode"] = "strict"
	if d, ok := raw["dns"].(map[string]any); ok {
		d["listen"] = ""
	}
	if t, ok := raw["tun"].(map[string]any); ok {
		t["auto-route"] = false
		t["auto-redirect"] = false
		t["auto-detect-interface"] = false
		t["file-descriptor"] = 0
	}
	// Keep ordered DNS policies: JSON maps otherwise sort keys before Mihomo sees them.
	var original map[string]json.RawMessage
	_ = json.Unmarshal([]byte(content), &original)
	if d, ok := raw["dns"].(map[string]any); ok {
		var originalDNS map[string]json.RawMessage
		_ = json.Unmarshal(original["dns"], &originalDNS)
		if policy, ok := originalDNS["nameserver-policy"]; ok {
			d["nameserver-policy"] = policy
		}
	}
	b, err := json.Marshal(raw)
	if err != nil {
		return nil, nil, err
	}
	for _, p := range objects(raw["proxies"]) {
		if err := validateProxy(p); err != nil {
			return nil, nil, err
		}
	}
	cfg, err := config.Parse(b)
	if err != nil {
		return nil, nil, err
	}
	if t, ok := raw["tun"].(map[string]any); ok {
		if a, ok := t["inet4-address"].([]any); ok {
			cfg.General.Tun.Inet4Address = nil
			for _, v := range a {
				s, _ := v.(string)
				prefix, e := netip.ParsePrefix(s)
				if e != nil {
					closeConfig(cfg)
					return nil, nil, e
				}
				cfg.General.Tun.Inet4Address = append(cfg.General.Tun.Inet4Address, prefix)
			}
		}
	}
	defs := map[string]map[string]any{}
	for _, item := range objects(raw["proxies"]) {
		name, _ := item["name"].(string)
		defs[name] = item
	}
	return cfg, defs, nil
}

func (e *Engine) Start(content string, tunFD int32) error {
	return onGoroutineError(func() error {
		coreMu.Lock()
		defer coreMu.Unlock()
		if e.closed {
			return errors.New("engine is closed")
		}
		if activeEngine != nil && activeEngine != e {
			return errors.New("another Mihomo engine is running")
		}
		logEngine.Store(e)
		defer func() {
			if activeEngine != e {
				logEngine.CompareAndSwap(e, nil)
			}
		}()
		originalContent := content
		content = replaceSystemDNS(content, e.dnsCSV)
		cfg, defs, err := parseConfig(content)
		if err != nil {
			return err
		}
		// Validate the entire configuration before disturbing an existing session.
		if cfg.General.Tun.Enable && tunFD < 0 {
			closeConfig(cfg)
			return errors.New("TUN descriptor is required")
		}
		if cfg.General.Tun.Enable {
			fd, err := syscall.Dup(int(tunFD))
			if err != nil {
				closeConfig(cfg)
				return err
			}
			cfg.General.Tun.FileDescriptor = fd
		}
		e.stopLocked()
		platformMu.Lock()
		platform = e.protector
		platformMu.Unlock()
		ownerMu.Lock()
		ownerResolver = e.owner
		ownerMu.Unlock()
		e.resetters = map[string]*resettableAdapter{}
		for name := range defs {
			if p, ok := cfg.Proxies[name].(*adapter.Proxy); ok {
				r := &resettableAdapter{ProxyAdapter: p.ProxyAdapter, current: p.ProxyAdapter}
				p.ProxyAdapter = r
				e.resetters[name] = r
			}
		}
		e.context, e.cancel = context.WithCancel(context.Background())
		e.cfg = cfg
		e.proxies = defs
		e.content = originalContent
		activeEngine = e
		logEngine.Store(e)
		cfg.General.LogLevel = platformLogLevel()
		statistic.DefaultManager.ResetStatistic()
		executor.ApplyConfig(cfg, true)
		if cfg.General.Tun.Enable && !listener.GetTunConf().Enable {
			e.stopLocked()
			return errors.New("Mihomo failed to start TUN")
		}
		return nil
	})
}

func closeConfig(cfg *config.Config) {
	for _, p := range cfg.Proxies {
		_ = p.Close()
	}
	for _, p := range cfg.Providers {
		if c, ok := p.(interface{ Close() error }); ok {
			_ = c.Close()
		}
	}
	for _, p := range cfg.RuleProviders {
		if c, ok := p.(interface{ Close() error }); ok {
			_ = c.Close()
		}
	}
}
func closeConnections(tags map[string]bool) {
	statistic.DefaultManager.Range(func(t statistic.Tracker) bool {
		if tags == nil || slices.ContainsFunc(t.Info().Chain, func(s string) bool { return tags[s] }) {
			_ = t.Close()
		}
		return true
	})
}
func (e *Engine) stopLocked() {
	if activeEngine != e {
		return
	}
	if e.cancel != nil {
		e.cancel()
	}
	tunnel.OnSuspend()
	listener.ReCreateTun(LC.Tun{}, tunnel.Tunnel)
	closeConnections(nil)
	if e.cfg != nil {
		closeConfig(e.cfg)
	}
	e.cfg = nil
	platformMu.Lock()
	platform = nil
	platformMu.Unlock()
	ownerMu.Lock()
	ownerResolver = nil
	ownerMu.Unlock()
	e.proxies = nil
	e.resetters = nil
	activeEngine = nil
	logEngine.CompareAndSwap(e, nil)
	resolver.ResetConnection()
}
func (e *Engine) Stop() error {
	return onGoroutineError(func() error { coreMu.Lock(); defer coreMu.Unlock(); e.stopLocked(); return nil })
}
func (e *Engine) Close() error {
	return onGoroutineError(func() error { coreMu.Lock(); defer coreMu.Unlock(); e.stopLocked(); e.closed = true; return nil })
}
func (e *Engine) running() error {
	if activeEngine != e || e.cfg == nil {
		return errors.New("Mihomo is not running")
	}
	return nil
}
func (e *Engine) Select(group, tag string) error {
	return onGoroutineError(func() error {
		coreMu.Lock()
		defer coreMu.Unlock()
		if err := e.running(); err != nil {
			return err
		}
		p, ok := e.cfg.Proxies[group]
		if !ok {
			return errors.New("selector not found")
		}
		s, ok := p.Adapter().(*outboundgroup.Selector)
		if !ok {
			return errors.New("outbound is not a selector")
		}
		return s.Set(tag)
	})
}
func (e *Engine) CloseConnections() error {
	return onGoroutineError(func() error {
		coreMu.Lock()
		defer coreMu.Unlock()
		if err := e.running(); err != nil {
			return err
		}
		closeConnections(nil)
		return nil
	})
}
func (e *Engine) ResetNetwork() error {
	return onGoroutineError(func() error {
		coreMu.Lock()
		defer coreMu.Unlock()
		if err := e.running(); err != nil {
			return err
		}
		closeConnections(nil)
		resolver.ClearCache()
		resolver.ResetConnection()
		return e.resetLocked("")
	})
}
func (e *Engine) ResetOutbound(tag string) error {
	return onGoroutineError(func() error {
		coreMu.Lock()
		defer coreMu.Unlock()
		if err := e.running(); err != nil {
			return err
		}
		return e.resetLocked(tag)
	})
}
func (e *Engine) resetLocked(tag string) error {
	tags := map[string]bool{}
	if tag == "" {
		for name := range e.proxies {
			tags[name] = true
		}
	} else {
		for tag != "" && !tags[tag] {
			raw, ok := e.proxies[tag]
			if !ok {
				return errors.New("outbound not found")
			}
			tags[tag] = true
			tag, _ = raw["dialer-proxy"].(string)
		}
	}
	replacements := map[string]C.ProxyAdapter{}
	for name := range tags {
		p, err := adapter.ParseProxy(e.proxies[name])
		if err != nil {
			for _, p := range replacements {
				_ = p.Close()
			}
			return err
		}
		replacements[name] = p.Adapter()
	}
	closeConnections(tags)
	for name, p := range replacements {
		e.resetters[name].replace(p)
	}
	return nil
}

// Keep the proxy identity held by selector providers while replacing its pooled
// QUIC/TLS client. A lock protects concurrent dials during reset and shutdown.
type resettableAdapter struct {
	C.ProxyAdapter
	mu      sync.RWMutex
	current C.ProxyAdapter
}

func (r *resettableAdapter) DialContext(ctx context.Context, m *C.Metadata) (C.Conn, error) {
	r.mu.RLock()
	p := r.current
	r.mu.RUnlock()
	return p.DialContext(ctx, m)
}
func (r *resettableAdapter) ListenPacketContext(ctx context.Context, m *C.Metadata) (C.PacketConn, error) {
	r.mu.RLock()
	p := r.current
	r.mu.RUnlock()
	return p.ListenPacketContext(ctx, m)
}
func (r *resettableAdapter) replace(p C.ProxyAdapter) {
	r.mu.Lock()
	defer r.mu.Unlock()
	_ = r.current.Close()
	r.current = p
}
func (r *resettableAdapter) Close() error { r.mu.Lock(); defer r.mu.Unlock(); return r.current.Close() }

// OwnerResolver is implemented using Android's connection-owner API.
type OwnerResolver interface {
	FindOwner(network, sourceIP string, sourcePort int32, destinationIP string, destinationPort int32) string
}

var ownerMu sync.RWMutex
var ownerResolver OwnerResolver

func init() {
	process.DefaultPackageNameResolver = func(m *C.Metadata) (string, error) {
		ownerMu.RLock()
		r := ownerResolver
		ownerMu.RUnlock()
		if r == nil {
			return "", process.ErrNotFound
		}
		name := r.FindOwner(m.NetWork.String(), m.SrcIP.String(), int32(m.SrcPort), m.DstIP.String(), int32(m.DstPort))
		if name == "" {
			return "", process.ErrNotFound
		}
		return name, nil
	}
}
func (e *Engine) SetOwnerResolver(r OwnerResolver) {
	coreMu.Lock()
	defer coreMu.Unlock()
	e.owner = r
	if activeEngine == e {
		ownerMu.Lock()
		ownerResolver = r
		ownerMu.Unlock()
	}
}
func replaceSystemDNS(content, csv string) string {
	values := []string{}
	for _, s := range strings.Split(csv, ",") {
		if ip, err := netip.ParseAddr(strings.TrimSpace(s)); err == nil {
			value := ip.String()
			if ip.Zone() != "" {
				value = "udp://[" + strings.ReplaceAll(value, "%", "%25") + "]"
			}
			values = append(values, value)
		}
	}
	if len(values) == 0 {
		return content
	}
	var root map[string]json.RawMessage
	if json.Unmarshal([]byte(content), &root) != nil {
		return content
	}
	var dns map[string]json.RawMessage
	if json.Unmarshal(root["dns"], &dns) != nil {
		return content
	}
	replace := func(raw json.RawMessage) json.RawMessage {
		var servers []string
		var single string
		if json.Unmarshal(raw, &single) == nil {
			servers = []string{single}
		} else if json.Unmarshal(raw, &servers) != nil {
			return raw
		}
		out := []string{}
		for _, s := range servers {
			if s == "system" {
				out = append(out, values...)
			} else {
				out = append(out, s)
			}
		}
		b, _ := json.Marshal(out)
		return b
	}
	for _, key := range []string{"nameserver", "default-nameserver", "proxy-server-nameserver", "direct-nameserver", "fallback"} {
		if v, ok := dns[key]; ok {
			dns[key] = replace(v)
		}
	}
	for _, key := range []string{"nameserver-policy", "proxy-server-nameserver-policy"} {
		if v, ok := dns[key]; ok {
			policy := orderedmap.New[string, json.RawMessage]()
			if json.Unmarshal(v, policy) == nil {
				for p := policy.Oldest(); p != nil; p = p.Next() {
					p.Value = replace(p.Value)
				}
				dns[key], _ = json.Marshal(policy)
			}
		}
	}
	root["dns"], _ = json.Marshal(dns)
	b, _ := json.Marshal(root)
	return string(b)
}
func (e *Engine) UpdateDNS(csv string) error {
	return onGoroutineError(func() error {
		coreMu.Lock()
		defer coreMu.Unlock()
		if e.closed {
			return errors.New("engine is closed")
		}
		if _, ok := firstDNSServer(csv); !ok {
			return errors.New("no underlying DNS server")
		}
		e.dnsCSV = csv
		if activeEngine != e || e.cfg == nil {
			return nil
		}
		parsed, _, err := parseConfig(replaceSystemDNS(e.content, csv))
		if err != nil {
			return err
		}
		// Keep live adapters and selector providers; new rules and DNS retain their
		// own provider references together instead of closing them prematurely.
		for _, p := range parsed.Proxies {
			_ = p.Close()
		}
		for _, p := range parsed.Providers {
			if c, ok := p.(interface{ Close() error }); ok {
				_ = c.Close()
			}
		}
		oldRuleProviders := e.cfg.RuleProviders
		parsed.Proxies = e.cfg.Proxies
		parsed.Providers = e.cfg.Providers
		parsed.General = e.cfg.General
		e.cfg = parsed
		executor.ApplyConfig(e.cfg, false)
		for _, p := range oldRuleProviders {
			if c, ok := p.(interface{ Close() error }); ok {
				_ = c.Close()
			}
		}
		return nil
	})
}
