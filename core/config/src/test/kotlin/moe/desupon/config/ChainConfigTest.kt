package moe.desupon.config

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import moe.desupon.config.Fixtures.byTag
import moe.desupon.config.Fixtures.objects
import moe.desupon.config.Fixtures.strings
import moe.desupon.model.Secret
import moe.desupon.model.network.NetworkMode
import moe.desupon.model.node.Node
import moe.desupon.model.node.NodeId
import moe.desupon.model.node.Protocol
import moe.desupon.model.node.Tier
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ChainConfigTest {
    private val gen = ConfigGenerator()
    private var serial = 0

    /** [base] dialing through [hops], nearest first, the way the parser stores it. */
    private fun chained(base: Node, vararg hops: Node): Node {
        val json = Fixtures.parse(base.outboundJson.raw())
        val chain = JsonArray(hops.map { Fixtures.parse(it.outboundJson.raw()) })
        return base.copy(
            id = NodeId("%016x".format(++serial) + base.id.hash.drop(16)),
            outboundJson = Secret(JsonObject(json + (Node.CHAIN_KEY to chain)).toString()),
        )
    }

    private fun JsonObject.str(key: String): String? = this[key]?.jsonPrimitive?.content

    private fun main(vararg nodes: Node): JsonObject = Fixtures.parse(
        gen.mainConfig(MainConfigRequest(selection = mapOf(Tier.DIRECT to nodes.toList()), mode = NetworkMode.OPEN)).json.raw(),
    )

    @Test
    fun `sleep-fragile nodes keep a QUIC session, on the node or a hop, including hysteria2`() {
        val vlessQuic = Fixtures.node(
            Protocol.VLESS, "vq.example.com", 443,
            """{"type":"vless","server":"vq.example.com","server_port":443,"uuid":"${Fixtures.UUID}",
               "tls":{"enabled":true,"server_name":"vq.example.com","alpn":["h3"]},"transport":{"type":"quic"}}""",
        )
        for (node in listOf(Fixtures.tuic, Fixtures.juicity, Fixtures.hysteria, Fixtures.hysteria2, Fixtures.vlessXhttpH3, vlessQuic)) {
            assertTrue(ConfigGenerator.sleepFragile(node), node.displayName)
        }
        for (node in listOf(Fixtures.vlessXhttp, Fixtures.vlessReality, Fixtures.trojanGrpc, Fixtures.shadowsocks, Fixtures.anytls)) {
            assertFalse(ConfigGenerator.sleepFragile(node), node.displayName)
        }
        assertTrue(ConfigGenerator.sleepFragile(chained(Fixtures.shadowsocks, Fixtures.vlessXhttpH3)))
        assertTrue(ConfigGenerator.sleepFragile(chained(Fixtures.vlessReality, vlessQuic, Fixtures.shadowsocks)))
        assertTrue(ConfigGenerator.sleepFragile(chained(Fixtures.shadowsocks, Fixtures.hysteria2)))
        assertFalse(ConfigGenerator.sleepFragile(Fixtures.tuic.copy(outboundJson = Secret("{"))))
    }

    @Test
    fun `pooled nodes carry every flow over one TCP connection, on the node or a hop`() {
        val muxed = Fixtures.node(
            Protocol.SHADOWSOCKS, "198.51.100.9", 8388,
            """{"type":"shadowsocks","server":"198.51.100.9","server_port":8388,"method":"2022-blake3-aes-128-gcm",
               "password":"${Fixtures.SS_PASSWORD}","multiplex":{"enabled":true,"protocol":"h2mux"}}""",
        )
        for (node in listOf(Fixtures.trojanGrpc, Fixtures.vlessXhttp, Fixtures.anytls, muxed)) {
            assertTrue(ConfigGenerator.pooled(node), node.displayName)
        }
        for (node in listOf(Fixtures.vlessXhttpH3, Fixtures.vmessWs, Fixtures.vlessReality, Fixtures.shadowsocks, Fixtures.tuic, Fixtures.hysteria2)) {
            assertFalse(ConfigGenerator.pooled(node), node.displayName)
        }
        assertTrue(ConfigGenerator.pooled(chained(Fixtures.shadowsocks, Fixtures.trojanGrpc)))
    }

    @Test
    fun `hops are emitted once per node, linked by detour, outside the groups`() {
        val node = chained(Fixtures.vlessReality, Fixtures.trojanGrpc, Fixtures.shadowsocks)
        val cfg = gen.mainConfig(MainConfigRequest(selection = mapOf(Tier.DIRECT to listOf(node, node, Fixtures.socks)), mode = NetworkMode.OPEN))
        assertEquals(listOf(node.id.tag, Fixtures.socks.id.tag), cfg.nodeTags)
        val root = Fixtures.parse(cfg.json.raw())
        val hop1 = "${node.id.tag}-1"
        val hop2 = "${node.id.tag}-2"
        val head = root.byTag(node.id.tag)
        assertEquals(hop1, head.str("dialer-proxy"))
        assertNull(head["domain_resolver"])
        assertNull(head[Node.CHAIN_KEY])
        assertEquals("chrome", head.str("client-fingerprint"))
        root.byTag(hop1).let {
            assertEquals("trojan", it.str("type"))
            assertEquals(hop2, it.str("dialer-proxy"))
            assertNull(it["domain_resolver"])
        }
        root.byTag(hop2).let {
            assertEquals("ss", it.str("type"))
            assertNull(it["dialer-proxy"])
            assertEquals("ipv4-prefer", it.str("ip-version"))
        }
        assertEquals(1, root.objects("proxies").count { it.str("name") == hop1 })
        for (group in root.objects("proxy-groups")) {
            assertFalse(group["proxies"]!!.strings().any { it.startsWith("${node.id.tag}-") })
        }
    }

    @Test
    fun `probe config carries the hops`() {
        val node = chained(Fixtures.trojanGrpc, Fixtures.vlessReality)
        val cfg = gen.probeConfig(listOf(node))
        assertEquals(listOf(node.id.tag), cfg.nodeTags)
        val root = Fixtures.parse(cfg.json.raw())
        assertEquals(listOf(node.id.tag, "${node.id.tag}-1"), root.objects("proxies").map { it.str("name") })
    }

    @Test
    fun `wireguard hops and nodes use proxies and retain their IP preference`() {
        val viaWg = chained(Fixtures.trojanGrpc, Fixtures.wireguard)
        val wgViaTrojan = chained(Fixtures.wireguard, Fixtures.trojanGrpc)
        val root = main(viaWg, wgViaTrojan)
        assertEquals("wireguard", root.objects("proxies").single { it.str("name") == "${viaWg.id.tag}-1" }.str("type"))
        val wg = root.objects("proxies").single { it.str("name") == wgViaTrojan.id.tag }
        assertEquals("${wgViaTrojan.id.tag}-1", wg.str("dialer-proxy"))
        assertEquals("ipv4-prefer", wg.str("ip-version"))
        assertEquals("trojan", root.objects("proxies").single { it.str("name") == "${wgViaTrojan.id.tag}-1" }.str("type"))
    }

    @Test
    fun `a hop the core would refuse rejects only its node`() {
        val badHop = Fixtures.vlessReality.copy(
            outboundJson = Secret(Fixtures.vlessReality.outboundJson.raw().replace(Fixtures.REALITY_PUBLIC, "c2hvcnQ")),
        )
        val node = chained(Fixtures.trojanGrpc, badHop)
        val tooLong = chained(Fixtures.trojanGrpc, Fixtures.socks, Fixtures.socks, Fixtures.socks, Fixtures.socks)
        val cfg = gen.probeConfig(listOf(node, tooLong, Fixtures.socks))
        assertTrue(cfg.rejected[node.id]?.startsWith("chain hop 1: REALITY public_key") == true, cfg.rejected[node.id])
        assertEquals("chain longer than 3", cfg.rejected[tooLong.id])
        assertEquals(listOf(Fixtures.socks.id.tag), cfg.nodeTags)
        assertTrue(Fixtures.parse(cfg.json.raw()).objects("proxies").none { it.str("name")!!.startsWith(node.id.tag) })
    }

    @Test
    fun `validator refuses groups listing a hop and detour loops`() {
        val node = chained(Fixtures.trojanGrpc, Fixtures.socks)
        val root = main(node)
        val hop = "${node.id.tag}-1"
        val outbounds = (root.objects("proxies") + root.objects("proxy-groups")).map { o ->
            when (o.str("name")) {
                ConfigGenerator.TAG_PROXY -> JsonObject(o + ("proxies" to JsonArray((o["proxies"]!!.strings() + hop).map(::JsonPrimitive))))
                hop -> JsonObject(o + ("dialer-proxy" to JsonPrimitive(node.id.tag)))
                else -> o
            }
        }
        val violations = gen.validate(JsonObject(root + mapOf("proxies" to JsonArray(outbounds.filter { it.str("type") != "select" }), "proxy-groups" to JsonArray(outbounds.filter { it.str("type") == "select" }))).toString(), ConfigKind.MAIN)
        assertTrue(violations.any { it.contains("lists a chain hop") }, violations.toString())
        assertTrue(violations.any { it.contains("dialer-proxy chain loops") }, violations.toString())
        assertEquals(emptyList(), gen.validate(root.toString(), ConfigKind.MAIN))
    }
}
