package bridge

import (
	"bytes"
	"encoding/json"
	"fmt"
	C "github.com/metacubex/mihomo/constant"
	"google.golang.org/protobuf/encoding/protowire"
	"net/netip"
	"os"
	"path/filepath"
	"regexp"
	"strings"
	"testing"
)

func pbBytes(b []byte, num protowire.Number, v []byte) []byte {
	b = protowire.AppendTag(b, num, protowire.BytesType)
	return protowire.AppendBytes(b, v)
}

func pbVarint(b []byte, num protowire.Number, v uint64) []byte {
	b = protowire.AppendTag(b, num, protowire.VarintType)
	return protowire.AppendVarint(b, v)
}

func cidrItem(ip []byte, bits uint64) []byte {
	return pbVarint(pbBytes(nil, 1, ip), 2, bits)
}

func prefixItem(prefix string) []byte {
	p := netip.MustParsePrefix(prefix)
	return cidrItem(p.Addr().AsSlice(), uint64(p.Bits()))
}

func domainItem(typ uint64, value string) []byte {
	var b []byte
	if typ != geoDomainPlain {
		b = pbVarint(b, 1, typ)
	}
	return pbBytes(b, 2, []byte(value))
}

func geoEntryMsg(code string, items ...[]byte) []byte {
	b := pbBytes(nil, 1, []byte(code))
	for _, item := range items {
		b = pbBytes(b, 2, item)
	}
	return b
}

func datList(entries ...[]byte) []byte {
	var b []byte
	for _, e := range entries {
		b = pbBytes(b, 1, e)
	}
	return b
}

func writeDat(t *testing.T, content []byte) string {
	t.Helper()
	path := filepath.Join(t.TempDir(), "test.dat")
	if err := os.WriteFile(path, content, 0o644); err != nil {
		t.Fatal(err)
	}
	return path
}

func testGeoIPDat(t *testing.T) string {
	ru := geoEntryMsg("RU",
		prefixItem("1.2.3.0/24"),
		prefixItem("::ffff:5.6.0.0/112"),
		prefixItem("2001:db8::/32"),
		cidrItem([]byte{10, 1, 2, 3}, 8),
	)
	// v2ray v5 fields: resource_hash, code, file_path.
	ru = pbBytes(ru, 4, []byte{1, 2, 3})
	ru = pbBytes(ru, 5, []byte("RU"))
	ru = pbBytes(ru, 68000, []byte("geoip.dat"))
	return writeDat(t, datList(
		ru,
		pbVarint(geoEntryMsg("NOT-RU", prefixItem("1.2.3.0/24")), 3, 1),
		geoEntryMsg("EMPTY"),
		pbVarint(geoEntryMsg("ALL"), 3, 1),
	))
}

func testGeoSiteDat(t *testing.T) string {
	mixed := geoEntryMsg("CATEGORY-RU",
		domainItem(geoDomainFull, "Full.Example.com"),
		domainItem(geoDomainRoot, "example.org"),
		domainItem(geoDomainRoot, "пример.рф"),
		domainItem(geoDomainPlain, "keyword"),
		domainItem(geoDomainRegex, `^re[0-9]+\.test$`),
		domainItem(geoDomainRegex, `^(?!skip)lookahead\.test$`),
		domainItem(geoDomainRegex, ""),
		domainItem(geoDomainFull, "example.org"),
		// Domain.attribute {key: "ads", bool_value: true}
		pbBytes(domainItem(geoDomainRoot, "attr.example"), 3, pbVarint(pbBytes(nil, 1, []byte("ads")), 2, 1)),
		domainItem(7, "future.example"),
		domainItem(geoDomainFull, "bad\nhost.example"),
	)
	mixed = pbBytes(mixed, 3, []byte{0xaa, 0xbb})
	mixed = pbBytes(mixed, 68000, []byte("geosite.dat"))
	codeLast := pbBytes(pbBytes(nil, 2, domainItem(geoDomainRoot, "blocked.example")), 1, []byte("ru blocked"))
	return writeDat(t, append(pbVarint(nil, 2, 42), datList(
		mixed,
		geoEntryMsg("GEOLOCATION-!CN", domainItem(geoDomainRoot, "google.com")),
		codeLast,
		geoEntryMsg("RU-BLOCKED", domainItem(geoDomainRoot, "rutracker.org")),
		geoEntryMsg("ru-blocked-2"),
		geoEntryMsg("A/B Ü"),
		geoEntryMsg("ALL-SKIPPED", domainItem(geoDomainRegex, `(?=x)`)),
	)...))
}

func geoIndexOf(t *testing.T, path, kind string) []geoCategory {
	t.Helper()
	out, err := GeoDataIndex(path, kind)
	if err != nil {
		t.Fatalf("GeoDataIndex: %v", err)
	}
	var index []geoCategory
	if err := json.Unmarshal([]byte(out), &index); err != nil {
		t.Fatal(err)
	}
	return index
}

func geoConvertAll(t *testing.T, path, kind, dir string, names ...string) map[string]geoConverted {
	t.Helper()
	namesJSON, _ := json.Marshal(names)
	out, err := GeoDataConvert(path, kind, string(namesJSON), dir)
	if err != nil {
		t.Fatalf("GeoDataConvert: %v", err)
	}
	var manifest []geoConverted
	if err := json.Unmarshal([]byte(out), &manifest); err != nil {
		t.Fatal(err)
	}
	byName := map[string]geoConverted{}
	for _, m := range manifest {
		byName[m.Name] = m
	}
	return byName
}

func assertNoTemps(t *testing.T, dir string) {
	t.Helper()
	temps, _ := filepath.Glob(filepath.Join(dir, "*.tmp"))
	if len(temps) > 0 {
		t.Fatalf("temporary files left: %v", temps)
	}
}

func TestGeoDataIndex(t *testing.T) {
	site := geoIndexOf(t, testGeoSiteDat(t), geoKindSite)
	wantSite := []geoCategory{
		{"CATEGORY-RU", "geosite-category-ru", 11},
		{"GEOLOCATION-!CN", "geosite-geolocation-not-cn", 1},
		{"ru blocked", "geosite-ru-blocked", 1},
		{"RU-BLOCKED", "geosite-ru-blocked-2", 1},
		{"ru-blocked-2", "geosite-ru-blocked-2-2", 0},
		{"A/B Ü", "geosite-a-b--", 0},
		{"ALL-SKIPPED", "geosite-all-skipped", 1},
	}
	if fmt.Sprint(site) != fmt.Sprint(wantSite) {
		t.Fatalf("geosite index\n got %v\nwant %v", site, wantSite)
	}
	tag := regexp.MustCompile(`^[A-Za-z0-9._-]+$`)
	for _, c := range site {
		if !tag.MatchString(c.Name) {
			t.Errorf("name %q is not a valid rule-set tag", c.Name)
		}
	}

	ip := geoIndexOf(t, testGeoIPDat(t), geoKindIP)
	wantIP := []geoCategory{
		{"RU", "geoip-ru", 4},
		{"NOT-RU", "geoip-not-ru", 1},
		{"EMPTY", "geoip-empty", 0},
		{"ALL", "geoip-all", 0},
	}
	if fmt.Sprint(ip) != fmt.Sprint(wantIP) {
		t.Fatalf("geoip index\n got %v\nwant %v", ip, wantIP)
	}
}

func TestGeoDataRejectsMalformed(t *testing.T) {
	valid := datList(geoEntryMsg("RU", prefixItem("1.2.3.0/24")))
	overflow := append(bytes.Repeat([]byte{0xff}, 10), 0x01)
	cases := map[string]struct {
		content []byte
		kind    string
	}{
		"empty file":         {nil, geoKindIP},
		"no list entries":    {pbVarint(nil, 2, 1), geoKindIP},
		"truncated":          {valid[:len(valid)-1], geoKindIP},
		"entry past the end": {append(protowire.AppendTag(nil, 1, protowire.BytesType), 0x7f, 0x0a), geoKindIP},
		"varint overflow":    {append(protowire.AppendTag(nil, 1, protowire.BytesType), overflow...), geoKindIP},
		"group wire type":    {protowire.AppendTag(nil, 1, protowire.StartGroupType), geoKindIP},
		"field number zero":  {[]byte{0x02, 0x00}, geoKindIP},
		"entry without code": {datList(pbBytes(nil, 2, prefixItem("1.2.3.0/24"))), geoKindIP},
		"geoip read as site": {valid, geoKindSite},
		"geosite read as ip": {datList(geoEntryMsg("RU", domainItem(geoDomainRoot, "example.ru"))), geoKindIP},
		"plain domain as ip": {datList(geoEntryMsg("RU", domainItem(geoDomainPlain, "example"))), geoKindIP},
		"code of wrong type": {datList(pbVarint(nil, 1, 5)), geoKindIP},
		"reverse wrong type": {datList(pbBytes(geoEntryMsg("RU"), 3, []byte{1})), geoKindIP},
		"unknown kind":       {valid, "geodomain"},
		"bad address length": {datList(geoEntryMsg("RU", prefixItem("1.2.3.0/24"), cidrItem([]byte{1, 2, 3, 4, 5}, 8))), geoKindIP},
		"bad prefix length":  {datList(geoEntryMsg("RU", cidrItem([]byte{1, 2, 3, 4}, 33))), geoKindIP},
	}
	for name, c := range cases {
		t.Run(name, func(t *testing.T) {
			path := writeDat(t, c.content)
			_, err := GeoDataIndex(path, c.kind)
			if err == nil {
				t.Fatal("index accepted it")
			}
			t.Logf("rejected: %v", err)
			if _, err := GeoDataConvert(path, c.kind, `["geoip-ru"]`, t.TempDir()); err == nil {
				t.Fatal("convert accepted it")
			}
		})
	}
	if _, err := GeoDataIndex(filepath.Join(t.TempDir(), "absent.dat"), geoKindIP); err == nil {
		t.Fatal("index of a missing file succeeded")
	}

	t.Run("no file replaced unless all convert", func(t *testing.T) {
		dir := t.TempDir()
		installed := filepath.Join(dir, "geoip-good.txt")
		if err := os.WriteFile(installed, []byte("previous"), 0o644); err != nil {
			t.Fatal(err)
		}
		path := writeDat(t, datList(
			geoEntryMsg("GOOD", prefixItem("1.2.3.0/24")),
			geoEntryMsg("BAD-LENGTH", cidrItem([]byte{1, 2, 3, 4, 5}, 8)),
			geoEntryMsg("BAD-PREFIX", cidrItem([]byte{1, 2, 3, 4}, 33)),
		))
		if _, err := GeoDataIndex(path, geoKindIP); err == nil {
			t.Fatal("index accepted a file that does not convert in full")
		}
		for _, bad := range []string{"geoip-bad-length", "geoip-bad-prefix"} {
			if _, err := GeoDataConvert(path, geoKindIP, `["geoip-good","`+bad+`"]`, dir); err == nil {
				t.Fatalf("%s converted", bad)
			}
		}
		_, err := GeoDataConvert(path, geoKindIP, `["geoip-good","geoip-absent","geoip-gone"]`, dir)
		if err == nil || !strings.Contains(err.Error(), "geoip-absent, geoip-gone") {
			t.Fatalf("missing names: %v", err)
		}
		if _, err := GeoDataConvert(path, geoKindIP, `{"geoip-good":true}`, dir); err == nil {
			t.Fatal("non-array names accepted")
		}
		if content, _ := os.ReadFile(installed); string(content) != "previous" {
			t.Fatal("installed set was replaced by a failed conversion")
		}
		assertNoTemps(t, dir)
	})
}

func TestGeoDataPanicIsAnError(t *testing.T) {
	out, err := geoCall(func() (string, error) { panic("index out of range") })
	if err == nil || out != "" || !strings.Contains(err.Error(), "index out of range") {
		t.Fatalf("got %q, %v", out, err)
	}
}

func TestGeoDataReloadsRunningEngine(t *testing.T) {
	dir := t.TempDir()
	if err := Setup(dir, t.TempDir()); err != nil {
		t.Fatal(err)
	}
	first := writeDat(t, datList(geoEntryMsg("RU", prefixItem("1.2.3.0/24"))))
	geoConvertAll(t, first, geoKindIP, dir, "geoip-ru")
	cfg := fmt.Sprintf("{\"dns\":{\"enable\":false},\"rule-providers\":{\"geoip-ru\":{\"type\":\"file\",\"format\":\"text\",\"behavior\":\"ipcidr\",\"path\":%q}},\"rules\":[\"RULE-SET,geoip-ru,DIRECT\",\"MATCH,REJECT\"]}", filepath.Join(dir, "geoip-ru.txt"))
	e := NewEngine(testProtector{})
	defer e.Close()
	if err := e.Start(cfg, -1); err != nil {
		t.Fatal(err)
	}
	provider := e.cfg.RuleProviders["geoip-ru"]
	matches := func(ip string) bool {
		return provider.Match(&C.Metadata{DstIP: netip.MustParseAddr(ip)}, C.RuleMatchHelper{})
	}
	if !matches("1.2.3.4") {
		t.Fatal("initial provider did not load")
	}
	second := writeDat(t, datList(geoEntryMsg("RU", prefixItem("9.9.9.0/24"))))
	geoConvertAll(t, second, geoKindIP, dir, "geoip-ru")
	if !matches("9.9.9.9") || matches("1.2.3.4") {
		t.Fatal("running engine did not pick up replacement atomically")
	}
}
