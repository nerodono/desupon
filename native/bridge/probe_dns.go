package bridge

import (
	"context"
	"encoding/base64"
	"encoding/json"
	"errors"
	"net"
	"net/netip"

	"github.com/metacubex/mihomo/adapter"
	"github.com/metacubex/mihomo/component/proxydialer"
	C "github.com/metacubex/mihomo/constant"
	D "github.com/miekg/dns"
)

func buildProbeGraph(ctx context.Context, defs map[string]map[string]any, name string, direct *probeDialer) (C.Proxy, func(), error) {
	proxies := map[string]C.Proxy{}
	closeAll := func() {
		for _, p := range proxies {
			_ = p.Close()
		}
	}
	var build func(string) (C.Proxy, error)
	build = func(name string) (C.Proxy, error) {
		if p, ok := proxies[name]; ok {
			return p, nil
		}
		// Each candidate owns its adapters and configuration. Resolving a server
		// must never mutate another candidate or an already running VPN session.
		b, _ := json.Marshal(defs[name])
		var raw map[string]any
		_ = json.Unmarshal(b, &raw)
		var d C.Dialer = direct
		if hop, _ := raw["dialer-proxy"].(string); hop != "" {
			p, err := build(hop)
			if err != nil {
				return nil, err
			}
			d = proxydialer.New(p, false)
		}
		if err := prepareProbeProxy(ctx, raw, direct); err != nil {
			return nil, err
		}
		p, err := adapter.ParseProxy(raw, adapter.WithDialerForAPI(d))
		if err != nil {
			return nil, err
		}
		wrapped := adapter.NewProxy(&probeProxyAdapter{ProxyAdapter: p.Adapter(), resolver: direct})
		proxies[name] = wrapped
		return wrapped, nil
	}
	p, err := build(name)
	return p, closeAll, err
}

func (d *probeDialer) lookup(ctx context.Context, host string) (netip.Addr, error) {
	if ip, err := netip.ParseAddr(host); err == nil {
		ip = ip.Unmap()
		if d.ipv4Only && !ip.Is4() {
			return netip.Addr{}, errors.New("IPv6 is disabled")
		}
		return ip, nil
	}
	network := "ip"
	if d.ipv4Only {
		network = "ip4"
	}
	ips, err := d.d.Resolver.LookupNetIP(ctx, network, host)
	if err != nil {
		return netip.Addr{}, err
	}
	if len(ips) == 0 {
		return netip.Addr{}, errors.New("DNS returned no addresses")
	}
	for _, ip := range ips {
		if ip.Is4() {
			return ip, nil
		}
	}
	return ips[0], nil
}

// Several QUIC and WireGuard adapters resolve outside DialerForAPI. Give them
// literal endpoints, retaining the original TLS name, so a pool probe never
// consults the running core's DNS configuration (which may deliberately refuse).
func prepareProbeProxy(ctx context.Context, raw map[string]any, direct *probeDialer) error {
	kind, _ := raw["type"].(string)
	host, _ := raw["server"].(string)
	if direct.ipv4Only {
		raw["ip-version"] = "ipv4"
	}
	switch kind {
	case "hysteria", "hysteria2", "tuic", "wireguard":
		if host != "" {
			if kind != "wireguard" {
				if sni, _ := raw["sni"].(string); sni == "" {
					raw["sni"] = host
				}
			}
			ip, err := direct.lookup(ctx, host)
			if err != nil {
				return err
			}
			raw["server"] = ip.String()
			// Mihomo's dual-stack helper delegates even literal addresses to
			// its global resolver. Its single-stack helpers recognize literals
			// first; pin the already resolved QUIC endpoint to that family.
			if kind != "wireguard" {
				if ip.Is4() {
					raw["ip-version"] = "ipv4"
				} else {
					raw["ip-version"] = "ipv6"
				}
			}
		}
	}
	if kind == "wireguard" {
		for _, peer := range objects(raw["peers"]) {
			host, _ := peer["server"].(string)
			ip, err := direct.lookup(ctx, host)
			if err != nil {
				return err
			}
			peer["server"] = ip.String()
		}
	}
	if ech, ok := raw["ech-opts"].(map[string]any); ok {
		enabled, _ := ech["enable"].(bool)
		inline, _ := ech["config"].(string)
		if enabled && inline == "" {
			query, _ := ech["query-server-name"].(string)
			if query == "" {
				query, _ = raw["servername"].(string)
			}
			if query == "" {
				query, _ = raw["sni"].(string)
			}
			if query == "" {
				query = host
			}
			value, err := direct.echConfig(ctx, query)
			if err != nil {
				return err
			}
			ech["config"] = base64.StdEncoding.EncodeToString(value)
		}
	}
	return nil
}

func (d *probeDialer) echConfig(ctx context.Context, host string) ([]byte, error) {
	query := new(D.Msg)
	query.SetQuestion(D.Fqdn(host), D.TypeHTTPS)
	address := d.dnsAddress
	if _, _, err := net.SplitHostPort(address); err != nil {
		address = net.JoinHostPort(address, "53")
	}
	client := D.Client{Net: "udp", Dialer: &d.d}
	reply, _, err := client.ExchangeContext(ctx, query, address)
	if err != nil {
		return nil, err
	}
	if reply.Truncated {
		client.Net = "tcp"
		reply, _, err = client.ExchangeContext(ctx, query, address)
		if err != nil {
			return nil, err
		}
	}
	for _, rr := range reply.Answer {
		if https, ok := rr.(*D.HTTPS); ok {
			for _, value := range https.Value {
				if ech, ok := value.(*D.SVCBECHConfig); ok && len(ech.ECH) > 0 {
					return ech.ECH, nil
				}
			}
		}
	}
	return nil, errors.New("underlying DNS returned no ECH configuration")
}

type probeProxyAdapter struct {
	C.ProxyAdapter
	resolver *probeDialer
}

func (p *probeProxyAdapter) metadata(ctx context.Context, m *C.Metadata) (*C.Metadata, error) {
	if p.Type() != C.WireGuard || m.Resolved() {
		return m, nil
	}
	ip, err := p.resolver.lookup(ctx, m.Host)
	if err != nil {
		return nil, err
	}
	copy := *m
	copy.DstIP = ip
	return &copy, nil
}
func (p *probeProxyAdapter) DialContext(ctx context.Context, m *C.Metadata) (C.Conn, error) {
	m, err := p.metadata(ctx, m)
	if err != nil {
		return nil, err
	}
	return p.ProxyAdapter.DialContext(ctx, m)
}
func (p *probeProxyAdapter) ListenPacketContext(ctx context.Context, m *C.Metadata) (C.PacketConn, error) {
	m, err := p.metadata(ctx, m)
	if err != nil {
		return nil, err
	}
	return p.ProxyAdapter.ListenPacketContext(ctx, m)
}
