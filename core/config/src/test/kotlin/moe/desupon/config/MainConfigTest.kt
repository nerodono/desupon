package moe.desupon.config

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import moe.desupon.config.Fixtures.byTag
import moe.desupon.config.Fixtures.objects
import moe.desupon.config.Fixtures.strings
import moe.desupon.model.network.DnsSettings
import moe.desupon.model.network.DnsStrategy
import moe.desupon.model.network.NetworkMode
import moe.desupon.model.node.Tier
import moe.desupon.model.routing.SplitAction
import moe.desupon.model.routing.SplitRule
import moe.desupon.model.routing.SplitRuleKind
import kotlin.test.*

class MainConfigTest {
    private val gen = ConfigGenerator()
    private val request = MainConfigRequest(
        selection = mapOf(Tier.RU to listOf(Fixtures.hysteria2, Fixtures.amneziawg),
            Tier.DIRECT to listOf(Fixtures.vlessXhttp, Fixtures.vlessReality, Fixtures.vmessWs, Fixtures.trojanGrpc, Fixtures.shadowsocks, Fixtures.anytls),
            Tier.TURN to listOf(Fixtures.wireguard)),
        mode = NetworkMode.OPEN, rules = Fixtures.rules, ruleSets = Fixtures.ruleSets,
    )
    private fun build(r: MainConfigRequest = request) = gen.mainConfig(r).let { it to Fixtures.parse(it.json.raw()) }

    @Test fun `selector membership preserves tiers and a preferred member starts first`() {
        val (cfg, root) = build()
        val expected = listOf(Tier.DIRECT, Tier.RU, Tier.TURN).flatMap { request.selection.getValue(it) }.map { it.id.tag }
        assertEquals(expected, cfg.nodeTags)
        assertEquals(expected, root.byTag("proxy")["proxies"]!!.strings())
        assertEquals("select", root.byTag("proxy").string("type"))
        val (_, preferred) = build(request.copy(preferred = Fixtures.hysteria2.id))
        assertEquals(Fixtures.hysteria2.id.tag, preferred.byTag("proxy")["proxies"]!!.strings().first())
        assertEquals(Fixtures.hysteria2.id.tag, build(request.copy(mode = NetworkMode.WHITELIST)).first.nodeTags.first())
    }

    @Test fun `Android owns the tun and no local listeners or config persistence are configured`() {
        val (_, root) = build()
        val tun = root.obj("tun")!!
        assertEquals("gvisor", tun.string("stack"))
        assertEquals(ConfigGenerator.DEFAULT_MTU, tun.int("mtu"))
        assertFalse(tun.bool("auto-route")!!)
        assertFalse(tun.bool("auto-detect-interface")!!)
        assertEquals(ConfigGenerator.TUN_ADDRESS, tun["inet4-address"]!!.strings() + tun["inet6-address"]!!.strings())
        assertEquals(listOf("any:53", "tcp://any:53"), tun["dns-hijack"]!!.strings())
        for (key in listOf("port", "socks-port", "mixed-port", "redir-port", "tproxy-port")) assertEquals(0, root.int(key))
        for (key in listOf("external-controller", "listeners", "outbounds", "inbounds", "endpoints")) assertFalse(key in root)
        assertFalse(root.obj("profile")!!.bool("store-selected")!!)
        assertFalse(root.obj("profile")!!.bool("store-fake-ip")!!)
        assertNull(root.obj("dns")!!["listen"])
    }

    @Test fun `routing keeps first match order and uses Mihomo builtins`() {
        val (cfg, root) = build()
        assertEquals(listOf(
            "PROCESS-NAME,moe.desupon.app,proxy", "DOMAIN,ads.example.com,REJECT", "DOMAIN,news.example.ru,proxy",
            "DOMAIN-SUFFIX,ru,DIRECT", "DOMAIN-KEYWORD,yandex,DIRECT", "IP-CIDR,77.88.0.0/18,DIRECT",
            "IP-CIDR6,2a02:6b8::/32,DIRECT", "RULE-SET,geosite-ru,DIRECT", "RULE-SET,geoip-ru,DIRECT", "MATCH,proxy",
        ), root["rules"]!!.strings())
        assertTrue(cfg.skippedRules.isEmpty())
        val providers = root.obj("rule-providers")!!
        assertEquals("classical", providers.obj("geosite-ru")!!.string("behavior"))
        assertEquals("ipcidr", providers.obj("geoip-ru")!!.string("behavior"))
        for (name in listOf("geosite-ru", "geoip-ru")) {
            val provider = providers.obj(name)!!
            assertEquals("file", provider.string("type")); assertEquals("text", provider.string("format"))
            assertTrue(provider.string("path")!!.endsWith(".txt"))
        }
        val custom = build(request.copy(selfPackage = "moe.desupon.app.debug")).second
        assertEquals("PROCESS-NAME,moe.desupon.app.debug,proxy", custom["rules"]!!.strings().first())
    }

    @Test fun `DNS split policies preserve ordered domain matching without routing IP sets through DNS`() {
        val root = build().second
        val dns = root.obj("dns")!!
        assertEquals(listOf("https://1.1.1.1/dns-query#proxy"), dns["nameserver"]!!.strings())
        for (key in listOf("default-nameserver", "proxy-server-nameserver", "direct-nameserver")) assertEquals(listOf("system"), dns[key]!!.strings())
        val policies = dns.obj("nameserver-policy")!!
        assertEquals(listOf("rcode://refused", "https://1.1.1.1/dns-query#proxy", "system", "system", "system"), policies.values.map { it.strings().single() })
        assertFalse("rule-set:geoip-ru" in policies)
        val payloads = policies.keys.take(4).map { root.obj("rule-providers")!!.obj(it.substringAfter(':'))!!["payload"]!!.strings().single() }
        assertEquals(listOf("DOMAIN,ads.example.com", "DOMAIN,news.example.ru", "DOMAIN-SUFFIX,ru", "DOMAIN-KEYWORD,yandex"), payloads)
    }

    @Test fun `remote DNS address forms and invalid fallback`() {
        val cases = mapOf("tls://dns.example.net" to "tls://dns.example.net#proxy",
            "https://dns.example.net:8443/q" to "https://dns.example.net:8443/q#proxy",
            "8.8.8.8" to "udp://8.8.8.8#proxy", "udp://[2001:db8::53]:5353" to "udp://[2001:db8::53]:5353#proxy",
            "h3://dns.example.net" to "https://dns.example.net/dns-query#proxy&h3=true")
        cases.forEach { (raw, expected) -> assertEquals(expected, RemoteDns.parse(raw)) }
        for (bad in listOf("ftp://x", "https://a#DIRECT", "udp://a:99999", "https://u:p@a")) assertNull(RemoteDns.parse(bad))
        assertEquals(1, build(request.copy(dns = DnsSettings("ftp://x"))).first.warnings.size)
    }

    @Test fun `IPv4 only removes IPv6 from DNS proxies and tun including placeholder`() {
        val root = build(request.copy(dns = DnsSettings(strategy = DnsStrategy.IPV4_ONLY), lanBypass = true)).second
        assertFalse(root.bool("ipv6")!!); assertFalse(root.obj("dns")!!.bool("ipv6")!!)
        assertTrue(root.obj("tun")!!["inet6-address"]!!.strings().isEmpty())
        assertEquals(ConfigGenerator.LAN_RANGES, root.obj("tun")!!["route-exclude-address"]!!.strings())
        root.objects("proxies").forEach { assertEquals("ipv4", it.string("ip-version")) }
        val placeholder = Fixtures.parse(gen.placeholderConfig(lanBypass = true, ipv4Only = true).raw())
        assertEquals(root.obj("tun"), placeholder.obj("tun"))
        assertFalse(placeholder.obj("dns")!!.bool("ipv6")!!)
    }

    @Test fun `placeholder rejects traffic and DNS before probing`() {
        val root = Fixtures.parse(gen.placeholderConfig().raw())
        assertEquals(listOf("MATCH,REJECT"), root["rules"]!!.strings())
        assertEquals(listOf("rcode://refused"), root.obj("dns")!!["nameserver"]!!.strings())
        assertTrue(root.objects("proxies").isEmpty()); assertTrue(root.objects("proxy-groups").isEmpty())
        assertEquals(emptyList(), gen.validate(root.toString(), ConfigKind.MAIN))
        val node = Fixtures.parse(gen.probeConfig(listOf(Fixtures.socks)).json.raw()).objects("proxies").single()
        assertTrue(gen.validate(JsonObject(root + ("proxies" to JsonArray(listOf(node)))).toString()).isNotEmpty())
    }

    @Test fun `invalid rules skip safely and legacy SRS is never passed to Mihomo`() {
        val rules = listOf(Fixtures.rule(1, SplitRuleKind.IP_CIDR, "300.1.1.1/8", SplitAction.DIRECT),
            Fixtures.rule(2, SplitRuleKind.DOMAIN, "bad domain", SplitAction.DIRECT),
            Fixtures.rule(3, SplitRuleKind.RULE_SET, "legacy", SplitAction.DIRECT),
            Fixtures.rule(4, SplitRuleKind.IP_CIDR, "192.0.2.1", SplitAction.BLOCK))
        val (cfg, root) = build(request.copy(rules = rules, ruleSets = mapOf("legacy" to LocalRuleSet("/rules/a.srs"))))
        assertEquals(listOf(1L, 2L, 3L), cfg.skippedRules.map { it.rule.id })
        assertEquals("IP-CIDR,192.0.2.1/32,REJECT", root["rules"]!!.strings()[1])
        assertNull(root["rule-providers"])
    }

    @Test fun `fixed node rules load auxiliary tunnels without joining the selector`() {
        val target = Fixtures.socks
        val second = Fixtures.http
        val domain = SplitRule(
            id = 70, order = 1, kind = SplitRuleKind.DOMAIN_SUFFIX, value = "corp.example",
            action = SplitAction.NODE, targetNodeId = target.id, dnsServer = "10.0.0.53",
        )
        val subnet = SplitRule(
            id = 71, order = 2, kind = SplitRuleKind.IP_CIDR, value = "10.20.0.0/16",
            action = SplitAction.NODE, targetNodeId = target.id,
        )
        val other = SplitRule(
            id = 72, order = 3, kind = SplitRuleKind.DOMAIN, value = "other.example",
            action = SplitAction.NODE, targetNodeId = second.id,
        )
        val (cfg, root) = build(request.copy(
            selection = mapOf(Tier.DIRECT to listOf(Fixtures.vlessReality, target, second)),
            routeNodes = listOf(target, second), rules = listOf(domain, subnet, other), lanBypass = true,
        ))
        assertEquals(listOf(Fixtures.vlessReality.id.tag), cfg.nodeTags)
        assertEquals(listOf(Fixtures.vlessReality.id.tag), root.byTag("proxy")["proxies"]!!.strings())
        assertEquals("socks5", root.byTag(target.id.tag).string("type"))
        assertEquals("http", root.byTag(second.id.tag).string("type"))
        assertEquals(listOf(
            "PROCESS-NAME,moe.desupon.app,proxy", "DOMAIN-SUFFIX,corp.example,${target.id.tag}",
            "IP-CIDR,10.20.0.0/16,${target.id.tag}", "DOMAIN,other.example,${second.id.tag}", "MATCH,proxy",
        ), root["rules"]!!.strings())
        assertEquals(listOf(
            "udp://10.0.0.53#${target.id.tag}", "https://1.1.1.1/dns-query#${second.id.tag}",
        ), root.obj("dns")!!.obj("nameserver-policy")!!.values.map { it.strings().single() })
        assertEquals(listOf("10.20.0.0/16"), root.obj("tun")!!["route-address"]!!.strings())

        val missing = build(request.copy(rules = listOf(domain))).first
        assertEquals(listOf(domain.id), missing.skippedRules.map { it.rule.id })
    }

    @Test fun `invalid request fails without exposing credentials`() {
        for (mtu in listOf(1279, 9000)) assertFailsWith<ConfigException> { gen.mainConfig(request.copy(mtu = mtu)) }
        assertFailsWith<ConfigException> { gen.mainConfig(request.copy(selection = emptyMap())) }
        assertFailsWith<ConfigException> { gen.mainConfig(request.copy(selfPackage = "invalid package")) }
    }
}
