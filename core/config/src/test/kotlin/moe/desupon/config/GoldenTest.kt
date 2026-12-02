package moe.desupon.config

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import moe.desupon.model.network.DnsSettings
import moe.desupon.model.network.DnsStrategy
import moe.desupon.model.network.NetworkMode
import moe.desupon.model.node.Tier
import moe.desupon.model.routing.SplitAction
import moe.desupon.model.routing.SplitRule
import moe.desupon.model.routing.SplitRuleKind
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Golden configs, also fed to the real core by native/bridge/golden_test.go.
 * Files under invalid/ break one rule each; the core must refuse them and [ConfigGenerator.validate] must flag them.
 */
class GoldenTest {
    private val gen = ConfigGenerator()

    private val goldens = Goldens(Goldens.root, foreign = setOf(FromParserGoldenTest.FROM_PARSER))

    private fun valid(): Map<String, String> = with(Fixtures) {
        mapOf(
            "probe-all-types.json" to gen.probeConfig(all).json.raw(),
            "main-open-rules.json" to gen.mainConfig(
                MainConfigRequest(
                    selection = mapOf(
                        Tier.DIRECT to listOf(vlessXhttp, vlessXhttpH3, vlessReality, vlessEncryption, vmessWs, trojanGrpc, shadowsocks),
                        Tier.RU to listOf(hysteria2, hysteria, tuic, anytls, socks, http, wireguard, amneziawg),
                    ),
                    mode = NetworkMode.OPEN,
                    rules = rules,
                    ruleSets = ruleSets,
                ),
            ).json.raw(),
            "main-whitelist-lan.json" to gen.mainConfig(
                MainConfigRequest(
                    selection = mapOf(
                        Tier.DIRECT to listOf(vlessXhttp),
                        Tier.RU to listOf(hysteria2, amneziawg),
                        Tier.TURN to listOf(wireguard),
                    ),
                    mode = NetworkMode.WHITELIST,
                    dns = DnsSettings(remote = "tls://dns.example.net", strategy = DnsStrategy.IPV4_ONLY),
                    lanBypass = true,
                    mtu = 1400,
                ),
            ).json.raw(),
            "main-fixed-node.json" to gen.mainConfig(
                MainConfigRequest(
                    selection = mapOf(Tier.DIRECT to listOf(vlessReality)),
                    mode = NetworkMode.OPEN,
                    routeNodes = listOf(openvpn),
                    rules = listOf(
                        SplitRule(order = 0, kind = SplitRuleKind.DOMAIN_SUFFIX, value = "corp.example", action = SplitAction.NODE, targetNodeId = openvpn.id, dnsServer = "10.0.0.53"),
                        SplitRule(order = 1, kind = SplitRuleKind.IP_CIDR, value = "10.20.0.0/16", action = SplitAction.NODE, targetNodeId = openvpn.id),
                    ),
                    lanBypass = true,
                ),
            ).json.raw(),
            "main-placeholder.json" to gen.placeholderConfig(lanBypass = true).raw(),
            "main-turn-only.json" to gen.mainConfig(
                MainConfigRequest(selection = mapOf(Tier.TURN to listOf(wireguard)), mode = NetworkMode.OFFLINE),
            ).json.raw(),
        )
    }

    /** These malformed credentials must be rejected by both Kotlin and the actual Mihomo parser. */
    private fun invalid(): Map<String, String> = with(Fixtures) {
        fun single(node: moe.desupon.model.node.Node, edit: (MutableMap<String, JsonElement>) -> Unit): String {
            val root = parse(gen.probeConfig(listOf(node)).json.raw()).toMutableMap()
            val item = (root["proxies"] as JsonArray).single().jsonObject.toMutableMap().also(edit)
            root["proxies"] = JsonArray(listOf(JsonObject(item)))
            return JsonObject(root).toString()
        }
        mapOf(
            "invalid/wg-short-private-key.json" to single(wireguard) { it["private-key"] = JsonPrimitive(SHORT_KEY) },
            "invalid/reality-short-public-key.json" to single(vlessReality) { o ->
                o["reality-opts"] = JsonObject(o["reality-opts"]!!.jsonObject + ("public-key" to JsonPrimitive(SHORT_KEY.trimEnd('='))))
            },
            "invalid/ss2022-key-length.json" to single(shadowsocks) { it["password"] = JsonPrimitive(WG_PSK) },
            "invalid/tuic-uuid.json" to single(tuic) { it["uuid"] = JsonPrimitive("not-a-uuid") },
        )
    }

    /** 31 bytes, base64. */
    private val SHORT_KEY = "c3ludGhldGljLXNob3J0LWtleS0wMDAwMDAwMDAwMQ=="

    @Test
    fun `goldens match`() {
        goldens.check(valid() + invalid())
    }

    @Test
    fun `invalid goldens are flagged by validate`() {
        for ((name, json) in invalid()) {
            assertTrue(gen.validate(json, ConfigKind.PROBE).isNotEmpty(), "$name passed validate")
        }
    }

    @Test
    fun `valid goldens pass validate`() {
        for ((name, json) in valid()) {
            assertEquals(emptyList(), gen.validate(json), name)
        }
    }
}
