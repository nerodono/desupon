package bridge

import (
	"encoding/json"
	"io/fs"
	"os"
	"path/filepath"
	"strings"
	"testing"
)

// The Kotlin generator's real fixtures are accepted by the pinned native core,
// including chains, transports, DNS routing, WireGuard and Amnezia extensions.
func TestGoldenConfigs(t *testing.T) {
	root := "../../core/config/src/test/resources/golden"
	if err := Setup(t.TempDir(), t.TempDir()); err != nil {
		t.Fatal(err)
	}
	count := 0
	err := filepath.WalkDir(root, func(path string, d fs.DirEntry, err error) error {
		if err != nil {
			return err
		}
		if d.IsDir() || !strings.HasSuffix(path, ".json") {
			return nil
		}
		t.Run(strings.TrimPrefix(path, root+"/"), func(t *testing.T) {
			b, err := os.ReadFile(path)
			if err != nil {
				t.Fatal(err)
			}
			if strings.Contains(path, "/invalid/") {
				if err := CheckConfig(string(b)); err == nil {
					t.Fatal("invalid fixture accepted")
				}
				return
			}
			var raw map[string]json.RawMessage
			if err := json.Unmarshal(b, &raw); err != nil {
				t.Fatal(err)
			}
			if providersJSON, ok := raw["rule-providers"]; ok {
				var providers map[string]map[string]any
				if err := json.Unmarshal(providersJSON, &providers); err != nil {
					t.Fatal(err)
				}
				for name, p := range providers {
					if p["type"] == "file" {
						fixture := filepath.Join(t.TempDir(), name+".txt")
						content := "DOMAIN,example.org\n"
						if p["behavior"] == "ipcidr" {
							content = "192.0.2.0/24\n"
						}
						if err := os.WriteFile(fixture, []byte(content), 0600); err != nil {
							t.Fatal(err)
						}
						p["path"] = fixture
					}
				}
				raw["rule-providers"], _ = json.Marshal(providers)
				b, _ = json.Marshal(raw)
			}
			if err := CheckConfig(string(b)); err != nil {
				t.Fatal(err)
			}
			count++
		})
		return nil
	})
	if err != nil {
		t.Fatal(err)
	}
	if count < 10 {
		t.Fatalf("only %d fixtures checked", count)
	}
}

func TestSystemDNSPreservesCredentialsAndPolicyOrder(t *testing.T) {
	source := `{"proxies":[{"type":"socks5","name":"x","password":"system"}],"dns":{"nameserver":["system"],"nameserver-policy":{"z.example":["system"],"a.example":"system"}}}`
	got := replaceSystemDNS(source, "192.0.2.53,198.51.100.53")
	if !strings.Contains(got, `"password":"system"`) {
		t.Fatal("modified credential", got)
	}
	if strings.Index(got, "z.example") > strings.Index(got, "a.example") {
		t.Fatal("policy order changed", got)
	}
	if !strings.Contains(got, `["192.0.2.53","198.51.100.53"]`) {
		t.Fatal(got)
	}
}

func TestSystemDNSPreservesIPv6Zone(t *testing.T) {
	source := `{"dns":{"enable":true,"nameserver":["system"],"default-nameserver":["system"]},"proxies":[],"rules":["MATCH,REJECT"]}`
	replaced := replaceSystemDNS(source, "fe80::1%wlan0,192.168.1.1")
	parsed, _, err := parseConfig(replaced)
	if err != nil {
		t.Fatal(err)
	}
	defer closeConfig(parsed)
	servers := parsed.DNS.NameServer
	if len(servers) != 2 {
		t.Fatalf("unexpected DNS servers: %+v", servers)
	}
	if got := servers[0].Addr; got != "[fe80::1%wlan0]:53" {
		t.Fatalf("IPv6 zone changed: %q", got)
	}
	if got := servers[1].Addr; got != "192.168.1.1:53" {
		t.Fatalf("IPv4 DNS changed: %q", got)
	}
}

func TestNativeParsePreservesDNSPolicyOrder(t *testing.T) {
	config := `{"dns":{"enable":true,"nameserver":["192.0.2.53"],"default-nameserver":["192.0.2.53"],"nameserver-policy":{"z.example":["192.0.2.1"],"a.example":["192.0.2.2"]}}}`
	parsed, _, err := parseConfig(config)
	if err != nil {
		t.Fatal(err)
	}
	defer closeConfig(parsed)
	if len(parsed.DNS.NameServerPolicy) != 2 || parsed.DNS.NameServerPolicy[0].Domain != "z.example" || parsed.DNS.NameServerPolicy[1].Domain != "a.example" {
		t.Fatalf("DNS policy priority changed: %+v", parsed.DNS.NameServerPolicy)
	}
}
