package moe.desupon.config

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import moe.desupon.model.network.NetworkMode
import moe.desupon.model.node.Tier
import kotlin.test.*

class ValidatorTest {
    private val gen = ConfigGenerator()
    private val main = Fixtures.parse(gen.mainConfig(MainConfigRequest(mapOf(Tier.DIRECT to Fixtures.all), NetworkMode.OPEN)).json.raw())
    private val probe = Fixtures.parse(gen.probeConfig(Fixtures.all).json.raw())
    private fun JsonObject.with(key: String, value: JsonElement?) = JsonObject(toMutableMap().apply { if (value == null) remove(key) else put(key, value) })
    private fun JsonObject.at(key: String, transform: (JsonObject) -> JsonObject) = with(key, transform(obj(key)!!))
    private fun flagged(root: JsonObject, message: String, kind: ConfigKind? = null) {
        val errors = gen.validate(root.toString(), kind)
        assertTrue(errors.any { message in it }, "expected $message in $errors")
    }

    @Test fun `valid generated configs and bad JSON`() {
        assertEquals(emptyList(), gen.validate(main.toString()))
        assertEquals(emptyList(), gen.validate(probe.toString()))
        assertEquals(listOf("config is not a JSON object"), gen.validate("[1]"))
        assertEquals(listOf("config is not a JSON object"), gen.validate("{"))
    }
    @Test fun `all listeners and controllers are forbidden`() {
        for (key in listOf("port", "socks-port", "mixed-port", "redir-port", "tproxy-port")) {
            flagged(main.with(key, JsonPrimitive(1080)), key)
            flagged(main.with(key, null), key)
        }
        for (key in listOf("external-controller", "external-controller-tls", "external-controller-unix", "external-doh-server", "listeners", "tunnels", "proxy-providers", "inbounds")) {
            flagged(main.with(key, JsonPrimitive("unsafe")), key)
        }
        flagged(main.at("dns") { it.with("listen", JsonPrimitive("127.0.0.1:53")) }, "DNS listener")
        flagged(main.at("profile") { it.with("store-selected", JsonPrimitive(true)) }, "persistence")
    }
    @Test fun `tun routes descriptors and app overrides belong to Android`() {
        for (key in listOf("auto-route", "auto-detect-interface")) flagged(main.at("tun") { it.with(key, JsonPrimitive(true)) }, "Android must own")
        for (key in listOf("include-package", "exclude-package", "file-descriptor")) flagged(main.at("tun") { it.with(key, JsonPrimitive(42)) }, "supplied by Android")
        flagged(main.at("tun") { it.with("mtu", JsonPrimitive(9000)) }, "mtu out of range")
        flagged(main.at("tun") { it.with("mtu", null) }, "mtu not explicit")
        flagged(main.at("tun") { it.with("stack", JsonPrimitive("system")) }, "gvisor")
        flagged(main.at("tun") { it.with("inet4-address", jsonValue(listOf("172.19.0.1/30"))) }, "IPv4 address")
        flagged(main.at("tun") { it.with("dns-hijack", null) }, "DNS hijack")
        flagged(probe.with("tun", main["tun"]), "TUN in probe", ConfigKind.PROBE)
    }
    @Test fun `routing cannot silently leak to DIRECT and only local rule providers are accepted`() {
        flagged(main.with("rules", jsonValue(listOf("MATCH,DIRECT"))), "final rule")
        flagged(main.with("rules", jsonValue(listOf("DOMAIN,example.org,missing", "MATCH,proxy"))), "unknown proxy")
        flagged(main.with("rules", jsonValue(listOf("RULE-SET,missing,proxy", "MATCH,proxy"))), "unknown provider")
        flagged(main.with("rule-providers", jsonObject("remote" to jsonObject("type" to "http", "behavior" to "classical"))), "local")
        flagged(probe.with("rules", jsonValue(listOf("MATCH,DIRECT"))), "shared state", ConfigKind.PROBE)
    }
    @Test fun `IPv6 cannot leak through inconsistent DNS and tun settings`() {
        flagged(main.with("ipv6", JsonPrimitive(false)), "IPv6 policy")
        flagged(main.at("dns") { it.with("ipv6", JsonPrimitive(false)) }, "IPv6 policy")
        flagged(main.at("tun") { it.with("inet6-address", JsonArray(emptyList())) }, "IPv6 address")
        for (key in listOf("nameserver", "proxy-server-nameserver", "default-nameserver")) assertTrue(gen.validate(main.at("dns") { it.with(key, null) }.toString()).isNotEmpty())
    }
    @Test fun `diagnostics never echo poisoned credential values`() {
        val poisoned = probe.with("proxies", JsonArray(probe.array("proxies").map { value ->
            val proxy = value as JsonObject
            proxy.with("name", JsonPrimitive(Fixtures.PASSWORD)).with("dialer-proxy", JsonPrimitive(Fixtures.UUID)).with("type", JsonPrimitive(Fixtures.SS_PASSWORD))
        }))
        val errors = gen.validate(poisoned.toString())
        assertTrue(errors.size > 10)
        for (error in errors) for (secret in Fixtures.SECRETS) assertFalse(secret in error)
    }
}
