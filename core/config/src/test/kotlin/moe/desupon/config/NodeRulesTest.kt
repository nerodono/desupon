package moe.desupon.config

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import moe.desupon.config.Fixtures.byTag
import moe.desupon.config.Fixtures.objects
import moe.desupon.config.Fixtures.strings
import moe.desupon.model.Secret
import moe.desupon.model.network.DnsSettings
import moe.desupon.model.network.DnsStrategy
import moe.desupon.model.node.Node
import moe.desupon.model.node.NodeId
import kotlin.test.*

class NodeRulesTest {
    private val gen = ConfigGenerator()
    private var serial = 0
    private fun one(node: Node) = Fixtures.parse(gen.probeConfig(listOf(node)).json.raw()).byTag(node.id.tag)
    private fun variant(base: Node, from: String, to: String) = base.copy(id = NodeId("%016x".format(++serial) + base.id.hash),
        outboundJson = Secret(base.outboundJson.raw().replace(from, to).also { check(it.contains(to)) }))

    @Test fun `all supported protocols convert to real Mihomo proxy types`() {
        val config = gen.probeConfig(Fixtures.all)
        assertEquals(mapOf(Fixtures.juicity.id to "Juicity is not supported by Mihomo"), config.rejected)
        val root = Fixtures.parse(config.json.raw())
        assertEquals(Fixtures.all.size - 1, root.objects("proxies").size)
        assertEquals("ss", root.byTag(Fixtures.shadowsocks.id.tag).string("type"))
        assertEquals("socks5", root.byTag(Fixtures.socks.id.tag).string("type"))
        assertEquals("wireguard", root.byTag(Fixtures.amneziawg.id.tag).string("type"))
        assertEquals("openvpn", root.byTag(Fixtures.openvpn.id.tag).string("type"))
        assertEquals(30, root.byTag(Fixtures.openvpn.id.tag).int("handshake-timeout"))
        assertFalse("outbounds" in root || "endpoints" in root || "tun" in root || "rules" in root)
        assertTrue(root.objects("proxies").none { "tag" in it || "server_port" in it || "domain_resolver" in it })
    }

    @Test fun `XHTTP uses native option names and preserves normalization`() {
        val proxy = one(Fixtures.vlessXhttp)
        assertEquals("xhttp", proxy.string("network"))
        val options = proxy.obj("xhttp-opts")!!
        assertEquals(NodeRules.DEFAULT_X_PADDING, options.string("x-padding-bytes"))
        assertEquals("cdn.example.com", options.string("host"))
        assertEquals(setOf("User-Agent"), options.obj("headers")!!.keys)
        assertEquals(listOf("h2", "http/1.1"), proxy["alpn"]!!.strings())
        assertEquals("random", proxy.string("client-fingerprint"))
        val quic = one(Fixtures.vlessXhttpH3)
        assertEquals(listOf("h3", "h2"), quic["alpn"]!!.strings())
        assertNull(quic["client-fingerprint"])
        assertEquals("200-800", quic.obj("xhttp-opts")!!.string("x-padding-bytes"))
    }

    @Test fun `REALITY preserves keys and enforces chrome with hybrid key exchange`() {
        val proxy = one(Fixtures.vlessReality)
        assertEquals("chrome", proxy.string("client-fingerprint"))
        assertTrue(proxy.bool("tls")!!)
        assertEquals(Fixtures.REALITY_PUBLIC, proxy.obj("reality-opts")!!.string("public-key"))
        assertTrue(proxy.obj("reality-opts")!!.bool("support-x25519mlkem768")!!)
        assertEquals(NodeRules.VISION, proxy.string("flow"))
        assertEquals(Fixtures.vlessReality.id.tag, proxy.string("name"))
    }

    @Test fun `WireGuard and AmneziaWG map peers addresses and v3 options`() {
        val wg = one(Fixtures.wireguard)
        assertEquals("10.66.0.2", wg.string("ip"))
        assertEquals(Fixtures.WG_PRIVATE, wg.string("private-key"))
        val peer = wg.objects("peers").single()
        assertEquals(Fixtures.WG_PSK, peer.string("pre-shared-key"))
        assertNull(peer["reserved"]); assertNull(peer["persistent-keepalive"])
        val awg = one(Fixtures.amneziawg).obj("amnezia-wg-option")!!
        assertEquals(3, awg.int("version"))
        assertEquals(Fixtures.AWG_HPK, awg.string("header-protection-key"))
        assertEquals("100000000-100999999", awg.string("h1"))
        assertTrue(awg.bool("random-trailers")!!)
    }

    @Test fun `Hysteria hopping rates and obfuscation map without changing units`() {
        val hy = one(Fixtures.hysteria)
        assertEquals("50 Mbps", hy.string("up")); assertEquals("200 Mbps", hy.string("down"))
        assertEquals(Fixtures.PASSWORD, hy.string("auth-str"))
        val hy2 = one(Fixtures.hysteria2)
        assertEquals("20000-30000", hy2.string("ports")); assertEquals("30", hy2.string("hop-interval"))
        assertEquals("salamander", hy2.string("obfs")); assertEquals(Fixtures.OBFS_PASSWORD, hy2.string("obfs-password"))
        assertNull(hy2["client-fingerprint"])
    }

    @Test fun `WS gRPC and TLS fields match upstream options`() {
        assertEquals("ws", one(Fixtures.vmessWs).string("network"))
        assertEquals("/ws", one(Fixtures.vmessWs).obj("ws-opts")!!.string("path"))
        assertEquals("auto", one(Fixtures.vmessWs).string("cipher"))
        assertEquals("svc", one(Fixtures.trojanGrpc).obj("grpc-opts")!!.string("grpc-service-name"))
        assertEquals("tj.example.com", one(Fixtures.trojanGrpc).string("sni"))
    }

    @Test fun `unsupported security and protocol options reject nodes rather than weaken settings`() {
        val cases = mapOf(
            variant(Fixtures.vlessReality, "\"enabled\":true,\"server_name\"", "\"enabled\":true,\"certificate_public_key_sha256\":[\"pin\"],\"server_name\"") to "SPKI",
            variant(Fixtures.vlessReality, "\"enabled\":true,\"server_name\"", "\"enabled\":true,\"fragment\":true,\"server_name\"") to "fragmentation",
            variant(Fixtures.vlessReality, "\"enabled\":true,\"server_name\"", "\"enabled\":true,\"certificate\":[\"cert\"],\"server_name\"") to "trust certificates",
            variant(Fixtures.vlessXhttp, "\"vless\"", "\"vmess\"") to "transport",
            variant(Fixtures.trojanGrpc, "\"enabled\":true", "\"enabled\":false") to "requires enabled TLS",
            Fixtures.juicity to "Juicity",
        )
        for ((node, expected) in cases) assertContains(gen.rejectionReason(node)!!, expected)
        val built = gen.probeConfig(cases.keys.toList() + Fixtures.socks)
        assertEquals(cases.keys.map { it.id }.toSet(), built.rejected.keys)
        assertEquals(listOf(Fixtures.socks.id.tag), built.nodeTags)
    }

    @Test fun `TLS options cannot disappear on proxy adapters without matching support`() {
        fun withTls(node: Node, settings: JsonObject): Node = node.copy(outboundJson = Secret(
            JsonObject(Fixtures.parse(node.outboundJson.raw()) + ("tls" to settings)).toString(),
        ))
        assertContains(gen.rejectionReason(withTls(Fixtures.shadowsocks, jsonObject("enabled" to true)))!!, "TLS is unsupported")
        assertContains(gen.rejectionReason(withTls(Fixtures.http, jsonObject("enabled" to true, "alpn" to listOf("h2"))))!!, "ALPN")
        assertContains(gen.rejectionReason(withTls(Fixtures.http, jsonObject("enabled" to true, "ech" to jsonObject("enabled" to true))))!!, "ECH")
    }

    @Test fun `invalid keys and rates are rejected individually and errors stay secret-free`() {
        val cases = mapOf(
            variant(Fixtures.wireguard, Fixtures.WG_PRIVATE, "short") to "private_key",
            variant(Fixtures.amneziawg, Fixtures.WG_PUBLIC, "short") to "public_key",
            variant(Fixtures.vlessReality, Fixtures.REALITY_PUBLIC, "short") to "REALITY public_key",
            variant(Fixtures.shadowsocks, Fixtures.SS_PASSWORD, Fixtures.WG_PSK) to "shadowsocks 2022",
            variant(Fixtures.tuic, Fixtures.UUID, "not-a-uuid") to "tuic uuid",
            variant(Fixtures.hysteria, "\"up_mbps\":50,", "") to "upload rate",
            Fixtures.awgSmallPadding to "S1-S4",
            variant(Fixtures.amneziawg, "\"jmax\":159", "\"jmax\":50") to "Jmin above Jmax",
            variant(Fixtures.amneziawg, "\"h2\":\"200000000-200999999\"", "\"h2\":\"100500000-100600000\"") to "H1-H4 overlap",
        )
        val cfg = gen.probeConfig(cases.keys.toList() + Fixtures.socks)
        for ((node, reason) in cases) assertContains(cfg.rejected.getValue(node.id), reason)
        for (message in cfg.rejected.values) for (secret in Fixtures.SECRETS) assertFalse(secret in message)
    }

    @Test fun `DNS strategy reaches every proxy and repeated nodes appear once`() {
        for (strategy in DnsStrategy.entries) {
            val cfg = gen.probeConfig(Fixtures.all + Fixtures.socks, DnsSettings(strategy = strategy))
            val proxies = Fixtures.parse(cfg.json.raw()).objects("proxies")
            assertEquals(1, proxies.count { it.string("name") == Fixtures.socks.id.tag })
            for (proxy in proxies) assertEquals(if (strategy == DnsStrategy.IPV4_ONLY) "ipv4" else "ipv4-prefer", proxy.string("ip-version"))
        }
    }

    @Test fun `non nodes malformed nodes and unsupported imports never enter the core`() {
        val bad = listOf(Fixtures.freeturn, Fixtures.unsupported, Fixtures.malformed)
        assertEquals(bad.map { it.id }.toSet(), gen.probeConfig(bad + Fixtures.socks).rejected.keys)
        assertFailsWith<ConfigException> { gen.probeConfig(bad) }
        assertEquals(Secret.MASK, gen.probeConfig(listOf(Fixtures.socks)).json.toString())
    }

    @Test fun `TLS ECH and nested secret redaction preserve new format`() {
        val source = Fixtures.parse(Fixtures.vmessWs.outboundJson.raw())
        val tls = source.obj("tls")!!
        val node = Fixtures.vmessWs.copy(outboundJson = Secret(JsonObject(source + ("tls" to JsonObject(tls +
            ("ech" to jsonObject("enabled" to true, "config" to listOf("-----BEGIN ECH CONFIGS-----", "YWJj", "-----END ECH CONFIGS-----")))))).toString()))
        assertEquals("YWJj", one(node).obj("ech-opts")!!.string("config"))
    }
}
