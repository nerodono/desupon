package bridge

import (
	"encoding/json"
	"io/fs"
	"os"
	"path/filepath"
	"reflect"
	"strings"
	"testing"

	"github.com/metacubex/mihomo/adapter/outbound"
)

// Mihomo deliberately ignores unknown mapping keys. Parsing alone cannot catch
// a generator that misspells a security or transport field, so pin every emitted
// proxy option to the actual structs compiled into the app.
func TestGoldenProxyOptionNames(t *testing.T) {
	optionTypes := map[string]reflect.Type{
		"vless":     reflect.TypeOf(outbound.VlessOption{}),
		"vmess":     reflect.TypeOf(outbound.VmessOption{}),
		"trojan":    reflect.TypeOf(outbound.TrojanOption{}),
		"ss":        reflect.TypeOf(outbound.ShadowSocksOption{}),
		"socks5":    reflect.TypeOf(outbound.Socks5Option{}),
		"http":      reflect.TypeOf(outbound.HttpOption{}),
		"hysteria":  reflect.TypeOf(outbound.HysteriaOption{}),
		"hysteria2": reflect.TypeOf(outbound.Hysteria2Option{}),
		"tuic":      reflect.TypeOf(outbound.TuicOption{}),
		"anytls":    reflect.TypeOf(outbound.AnyTLSOption{}),
		"wireguard": reflect.TypeOf(outbound.WireGuardOption{}),
		"openvpn":   reflect.TypeOf(outbound.OpenVPNOption{}),
	}
	root := "../../core/config/src/test/resources/golden"
	checked := 0
	err := filepath.WalkDir(root, func(path string, entry fs.DirEntry, walkErr error) error {
		if walkErr != nil {
			return walkErr
		}
		if entry.IsDir() || !strings.HasSuffix(path, ".json") {
			return nil
		}
		t.Run(strings.TrimPrefix(path, root+"/"), func(t *testing.T) {
			data, err := os.ReadFile(path)
			if err != nil {
				t.Fatal(err)
			}
			var config struct {
				Proxies []map[string]any `json:"proxies"`
			}
			if err := json.Unmarshal(data, &config); err != nil {
				t.Fatal(err)
			}
			for _, proxy := range config.Proxies {
				protocol, _ := proxy["type"].(string)
				optionType, ok := optionTypes[protocol]
				if !ok {
					t.Fatalf("unexpected proxy type %q", protocol)
				}
				delete(proxy, "type") // dispatched by adapter.ParseProxy, outside the options struct
				if mux, ok := proxy["smux"]; ok {
					checkOptionShape(t, "smux", mux, reflect.TypeOf(outbound.SingMuxOption{}))
					delete(proxy, "smux")
				}
				checkOptionShape(t, protocol, proxy, optionType)
				checked++
			}
		})
		return nil
	})
	if err != nil {
		t.Fatal(err)
	}
	if checked < 20 {
		t.Fatalf("only %d proxies checked", checked)
	}
}

func checkOptionShape(t *testing.T, path string, value any, optionType reflect.Type) {
	t.Helper()
	for optionType.Kind() == reflect.Pointer {
		optionType = optionType.Elem()
	}
	switch optionType.Kind() {
	case reflect.Struct:
		mapping, ok := value.(map[string]any)
		if !ok {
			return
		} // WeaklyTypedInput handles scalar representations.
		fields := optionFields(optionType)
		for key, nested := range mapping {
			field, ok := fields[key]
			if !ok {
				t.Errorf("%s.%s is not an option in %s", path, key, optionType)
				continue
			}
			checkOptionShape(t, path+"."+key, nested, field)
		}
	case reflect.Slice:
		if values, ok := value.([]any); ok {
			for _, nested := range values {
				checkOptionShape(t, path+"[]", nested, optionType.Elem())
			}
		}
	}
}

func optionFields(optionType reflect.Type) map[string]reflect.Type {
	fields := make(map[string]reflect.Type)
	for i := 0; i < optionType.NumField(); i++ {
		field := optionType.Field(i)
		if field.Anonymous {
			for name, nested := range optionFields(field.Type) {
				fields[name] = nested
			}
			continue
		}
		name := strings.Split(field.Tag.Get("proxy"), ",")[0]
		if name != "" && name != "-" {
			fields[name] = field.Type
		}
	}
	return fields
}
