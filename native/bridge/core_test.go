package bridge

import (
	"encoding/json"
	"net"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"strings"
	"testing"

	"google.golang.org/protobuf/encoding/protowire"
)

const directConfig = `{"mode":"rule","dns":{"enable":false},"proxies":[{"name":"n-a","type":"direct"},{"name":"n-b","type":"direct"}],"proxy-groups":[{"name":"proxy","type":"select","proxies":["n-a","n-b"]}],"rules":["MATCH,proxy"]}`

type testProtector struct{}

func (testProtector) Protect(int32) bool { return true }

func TestEngineLifecycleAndSelection(t *testing.T) {
	if err := Setup(t.TempDir(), t.TempDir()); err != nil {
		t.Fatal(err)
	}
	e := NewEngine(testProtector{})
	defer e.Close()
	if err := e.Start(directConfig, -1); err != nil {
		t.Fatal(err)
	}
	if err := e.Select("proxy", "n-b"); err != nil {
		t.Fatal(err)
	}
	snapshot, err := e.Snapshot()
	if err != nil {
		t.Fatal(err)
	}
	if !strings.Contains(snapshot, `"selected":"n-b"`) {
		t.Fatal(snapshot)
	}
	if err := e.Select("proxy", "missing"); err == nil {
		t.Fatal("selected unknown member")
	}
	if err := e.ResetOutbound("n-a"); err != nil {
		t.Fatal(err)
	}
	if err := e.ResetNetwork(); err != nil {
		t.Fatal(err)
	}
	if err := e.Start(`{"port":12345}`, -1); err == nil {
		t.Fatal("listener accepted")
	}
	if _, err := e.Snapshot(); err != nil {
		t.Fatal("failed validation stopped running service", err)
	}
	other := NewEngine(testProtector{})
	if err := other.Start(directConfig, -1); err == nil {
		t.Fatal("concurrent engine started")
	}
	_ = other.Close()
	if err := e.Stop(); err != nil {
		t.Fatal(err)
	}
	if _, err := e.Snapshot(); err == nil {
		t.Fatal("stopped snapshot succeeded")
	}
	if err := e.Start(directConfig, -1); err != nil {
		t.Fatal(err)
	}
}

func TestProbeStrict204WarmAndNoListeners(t *testing.T) {
	server := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.URL.Path == "/ok" {
			w.WriteHeader(204)
		} else {
			w.WriteHeader(200)
			_, _ = w.Write([]byte("blocked"))
		}
	}))
	defer server.Close()
	before := ownSockets(t)
	probeStartedHook = func() {
		if got := newListeners(t, before); len(got) > 0 {
			t.Errorf("probe opened listeners: %v", got)
		}
	}
	defer func() { probeStartedHook = nil }()
	for _, tc := range []struct {
		path string
		ok   bool
	}{{"/ok", true}, {"/blocked", false}} {
		output, err := Probe(&ProbeRequest{NodesJSON: `{"proxies":[{"name":"n-a","type":"direct"}]}`, URL: server.URL + tc.path, DNSCSV: "1.1.1.1", TimeoutMs: 1000}, testProtector{})
		if err != nil {
			t.Fatal(err)
		}
		var results []probeNodeResult
		if err := json.Unmarshal([]byte(output), &results); err != nil {
			t.Fatal(err)
		}
		if len(results) != 1 || results[0].OK != tc.ok {
			t.Fatal(output)
		}
		if tc.ok && !results[0].Warm {
			t.Fatal("warm request not measured", output)
		}
	}
	if got := newListeners(t, before); len(got) > 0 {
		t.Fatal("probe leaked listener", got)
	}
}

func TestProbeIsolationAndChain(t *testing.T) {
	for _, bad := range []string{`{"tun":{},"proxies":[]}`, `{"proxy-providers":{},"proxies":[]}`, `{"proxies":[{"name":"a","type":"direct","dialer-proxy":"b"},{"name":"b","type":"direct","dialer-proxy":"a"}]}`} {
		if _, err := Probe(&ProbeRequest{NodesJSON: bad, URL: "http://127.0.0.1", DNSCSV: "1.1.1.1"}, testProtector{}); err == nil {
			t.Fatalf("accepted %s", bad)
		}
	}
	server := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, _ *http.Request) { w.WriteHeader(204) }))
	defer server.Close()
	output, err := Probe(&ProbeRequest{NodesJSON: `{"proxies":[{"name":"n-a","type":"direct","dialer-proxy":"n-a-1"},{"name":"n-a-1","type":"direct"}]}`, URL: server.URL, DNSCSV: "1.1.1.1", TimeoutMs: 1000}, testProtector{})
	if err != nil {
		t.Fatal(err)
	}
	var results []probeNodeResult
	_ = json.Unmarshal([]byte(output), &results)
	if len(results) != 1 || results[0].Tag != "n-a" {
		t.Fatal(output)
	}
}

func TestCheckConfigRejectsNetworkListeners(t *testing.T) {
	for _, input := range []string{`{"port":1234}`, `{"external-controller":"127.0.0.1:9090"}`, `{"listeners":[]}`, `{"proxy-providers":{}}`} {
		if err := CheckConfig(input); err == nil {
			t.Errorf("accepted %s", input)
		}
	}
	if err := CheckConfig(directConfig); err != nil {
		t.Fatal(err)
	}
}

func TestMaskMihomoSecrets(t *testing.T) {
	for _, key := range []string{"private-key", "pre-shared-key", "public-key", "short-id", "auth-str", "obfs-password", "header-protection-key", "uuid", "password"} {
		if got := maskSecrets(key + "=secretvalue"); strings.Contains(got, "secretvalue") {
			t.Fatal(got)
		}
	}
}

func fieldBytes(n protowire.Number, b []byte) []byte {
	return protowire.AppendBytes(protowire.AppendTag(nil, n, protowire.BytesType), b)
}
func TestGeoDataTextConversion(t *testing.T) {
	entry := fieldBytes(1, []byte("TEST"))
	for typ, value := range map[uint64]string{geoDomainPlain: "keyword", geoDomainRegex: "^x[0-9]+\\.org$", geoDomainRoot: "example.org", geoDomainFull: "exact.org"} {
		d := protowire.AppendVarint(protowire.AppendTag(nil, 1, protowire.VarintType), typ)
		d = append(d, fieldBytes(2, []byte(value))...)
		entry = append(entry, fieldBytes(2, d)...)
	}
	dat := filepath.Join(t.TempDir(), "geosite.dat")
	if err := os.WriteFile(dat, fieldBytes(1, entry), 0600); err != nil {
		t.Fatal(err)
	}
	index, err := GeoDataIndex(dat, "geosite")
	if err != nil || !strings.Contains(index, "geosite-test") {
		t.Fatal(index, err)
	}
	out := t.TempDir()
	if _, err := GeoDataConvert(dat, "geosite", `["geosite-test"]`, out); err != nil {
		t.Fatal(err)
	}
	data, err := os.ReadFile(filepath.Join(out, "geosite-test.txt"))
	if err != nil {
		t.Fatal(err)
	}
	for _, line := range []string{"DOMAIN-SUFFIX,example.org", "DOMAIN,exact.org", "DOMAIN-KEYWORD,keyword", "DOMAIN-REGEX,^x[0-9]+\\.org$"} {
		if !strings.Contains(string(data), line) {
			t.Fatal(string(data))
		}
	}
	if _, err := GeoDataConvert(dat, "geosite", `["missing"]`, out); err == nil {
		t.Fatal("missing category accepted")
	}
}

func TestGeoIPCIDRAndReverse(t *testing.T) {
	cidr := fieldBytes(1, net.ParseIP("192.0.2.0").To4())
	cidr = protowire.AppendVarint(protowire.AppendTag(cidr, 2, protowire.VarintType), 24)
	entry := append(fieldBytes(1, []byte("TEST")), fieldBytes(2, cidr)...)
	for _, reverse := range []bool{false, true} {
		e := append([]byte(nil), entry...)
		if reverse {
			e = protowire.AppendVarint(protowire.AppendTag(e, 3, protowire.VarintType), 1)
		}
		dat := filepath.Join(t.TempDir(), "geoip.dat")
		_ = os.WriteFile(dat, fieldBytes(1, e), 0600)
		out := t.TempDir()
		if _, err := GeoDataConvert(dat, "geoip", `["geoip-test"]`, out); err != nil {
			t.Fatal(err)
		}
		data, _ := os.ReadFile(filepath.Join(out, "geoip-test.txt"))
		if strings.Contains(string(data), "IP-CIDR") {
			t.Fatal(string(data))
		}
		if !reverse && string(data) != "192.0.2.0/24\n" {
			t.Fatal(string(data))
		}
		if reverse && strings.Contains(string(data), "192.0.2.0/24") {
			t.Fatal("reverse still includes excluded range")
		}
	}
}
