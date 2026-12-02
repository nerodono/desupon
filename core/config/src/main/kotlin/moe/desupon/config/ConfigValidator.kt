package moe.desupon.config

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

/** Listener, routing, and reference invariants; error messages never contain untrusted field values. */
internal object ConfigValidator {
    private val HOP = Regex("n-[0-9a-f]{16}-[1-9]")
    private val NODE = Regex("n-[0-9a-f]{16}(-[1-9])?")
    private val KEY32 = Regex("[A-Za-z0-9+/]{43}=")
    private val KEY16 = Regex("[A-Za-z0-9+/]{22}==")
    private val UUID = Regex("[0-9a-fA-F]{8}(-?)[0-9a-fA-F]{4}\\1[0-9a-fA-F]{4}\\1[0-9a-fA-F]{4}\\1[0-9a-fA-F]{12}")

    fun validate(json: String, kind: ConfigKind?): List<String> {
        val root = parseObject(json) ?: return listOf("config is not a JSON object")
        val k = kind ?: if (root.obj("tun")?.bool("enable") == true) ConfigKind.MAIN else ConfigKind.PROBE
        val errors = mutableListOf<String>()
        for (key in listOf("port", "socks-port", "mixed-port", "redir-port", "tproxy-port")) {
            if (root.int(key) != 0) errors += "$key must be explicitly disabled"
        }
        for (key in listOf("external-controller", "external-controller-tls", "external-controller-unix", "external-controller-pipe", "external-doh-server", "listeners", "tunnels", "proxy-providers", "inbounds", "outbounds", "endpoints", "services")) {
            if (root.containsKey(key)) errors += "$key is forbidden"
        }
        if (root.obj("tuic-server")?.bool("enable") == true || root.obj("ntp")?.bool("enable") == true) errors += "extra service enabled"
        if (root.bool("allow-lan") != false) errors += "allow-lan must be disabled"
        if (root.string("mode") != "rule") errors += "mode must be rule"
        if (root.string("log-level") != "silent") errors += "config logging must be silent; the app controls runtime verbosity"
        val profile = root.obj("profile")
        if (profile?.bool("store-selected") != false || profile.bool("store-fake-ip") != false) errors += "profile persistence must be disabled"
        val dns = root.obj("dns")
        if (dns == null || dns.bool("enable") != true) errors += "DNS must be enabled"
        if (dns?.containsKey("listen") == true) errors += "DNS listener is forbidden"
        if (dns?.array("nameserver").isNullOrEmpty()) errors += "DNS nameserver missing"
        if (dns?.array("proxy-server-nameserver").isNullOrEmpty()) errors += "proxy DNS missing"
        if (dns?.array("default-nameserver").isNullOrEmpty()) errors += "bootstrap DNS missing"
        if (root.bool("ipv6") == null || dns?.bool("ipv6") != root.bool("ipv6")) errors += "IPv6 policy is inconsistent"
        checkTun(root, k, errors)
        val names = mutableSetOf("DIRECT", "REJECT", "REJECT-DROP", "PASS", "COMPATIBLE")
        val proxies = root.array("proxies").mapIndexedNotNull { index, value ->
            val proxy = value as? JsonObject
            if (proxy == null) errors += "proxies[$index] is not an object"
            else {
                val name = proxy.string("name")
                if (name == null || !NODE.matches(name)) errors += "proxies[$index] name is invalid"
                if (name != null && !names.add(name)) errors += "proxies[$index] name is duplicated"
                checkProxy(proxy).forEach { errors += "proxies[$index]: $it" }
            }
            proxy
        }
        val groups = root.array("proxy-groups").filterIsInstance<JsonObject>()
        for (group in groups) {
            if (group.string("name") != ConfigGenerator.TAG_PROXY || group.string("type") != "select") errors += "unexpected proxy group"
            group.string("name")?.let { if (!names.add(it)) errors += "duplicate proxy group" }
        }
        for (group in groups) {
            val members = strings(group["proxies"])
            if (members.isEmpty() || members.any { it !in names }) errors += "group references an unknown proxy"
            if (members.any(HOP::matches)) errors += "group lists a chain hop"
        }
        val byName = proxies.associateBy { it.string("name") }
        for (proxy in proxies) {
            val seen = mutableSetOf(proxy.string("name"))
            var next = proxy.string("dialer-proxy")
            if (next != null && next !in names) errors += "dialer-proxy references an unknown proxy"
            while (next != null && seen.add(next)) next = byName[next]?.string("dialer-proxy")
            if (next != null) errors += "dialer-proxy chain loops"
        }
        val providers = root.obj("rule-providers").orEmpty()
        for ((_, value) in providers) {
            val provider = value as? JsonObject
            if (provider == null || provider.string("type") !in setOf("file", "inline")) errors += "rule provider must be local"
            if (provider?.string("behavior") !in setOf("classical", "ipcidr")) errors += "rule provider behavior is unsupported"
            if (provider?.string("type") == "file" && (provider.string("format") != "text" || provider.string("path").isNullOrEmpty())) errors += "rule provider file is invalid"
        }
        val rules = strings(root["rules"])
        for (rule in rules) {
            val tokens = rule.split(',')
            if (tokens.lastOrNull() !in names) errors += "rule references an unknown proxy"
            if (tokens.firstOrNull() == "RULE-SET" && tokens.getOrNull(1) !in providers) errors += "rule references an unknown provider"
        }
        if (k == ConfigKind.PROBE) {
            if (groups.isNotEmpty() || providers.isNotEmpty() || rules.isNotEmpty()) errors += "routing or shared state in probe config"
        } else {
            val placeholder = proxies.isEmpty() && groups.isEmpty()
            if (placeholder) {
                if (rules != listOf("MATCH,REJECT") || strings(dns?.get("nameserver")) != listOf("rcode://refused")) errors += "placeholder must reject all traffic and DNS"
            } else {
                if (rules.lastOrNull() != "MATCH,proxy") errors += "final rule must be proxy"
                if (rules.firstOrNull()?.let { it.startsWith("PROCESS-NAME,") && it.endsWith(",proxy") } != true) errors += "rules must start with own package"
            }
        }
        dns?.obj("nameserver-policy")?.keys?.forEach {
            if (it.startsWith("rule-set:") && it.substringAfter(':') !in providers) errors += "DNS references an unknown provider"
        }
        return errors
    }

    private fun checkTun(root: JsonObject, kind: ConfigKind, errors: MutableList<String>) {
        val tun = root.obj("tun")
        if (kind == ConfigKind.PROBE) {
            if (tun != null) errors += "TUN in probe config"
            return
        }
        if (tun == null || tun.bool("enable") != true) { errors += "TUN must be enabled"; return }
        if (tun.string("stack") != "gvisor") errors += "TUN stack must be gvisor"
        if (tun.int("mtu") == null) errors += "TUN mtu not explicit"
        else if (tun.int("mtu") !in ConfigGenerator.MIN_MTU..ConfigGenerator.MAX_MTU) errors += "TUN mtu out of range"
        if (tun.bool("auto-route") != false || tun.bool("auto-detect-interface") != false) errors += "Android must own TUN routes and interface selection"
        for (key in listOf("include-package", "exclude-package", "file-descriptor")) if (tun.containsKey(key)) errors += "TUN $key must be supplied by Android"
        if (strings(tun["inet4-address"]) != ConfigGenerator.TUN_ADDRESS.filterNot { ':' in it }) errors += "TUN IPv4 address is invalid"
        val v6 = strings(tun["inet6-address"])
        if (root.bool("ipv6") == true && v6 != ConfigGenerator.TUN_ADDRESS.filter { ':' in it } || root.bool("ipv6") == false && v6.isNotEmpty()) errors += "TUN IPv6 address is inconsistent"
        if (strings(tun["dns-hijack"]) != listOf("any:53", "tcp://any:53")) errors += "TUN DNS hijack missing"
    }

    internal fun checkProxy(proxy: JsonObject): List<String> {
        val errors = mutableListOf<String>()
        val type = proxy.string("type")
        if (type !in setOf("ss", "socks5", "http", "vless", "vmess", "trojan", "hysteria", "hysteria2", "tuic", "anytls", "wireguard", "openvpn")) errors += "unsupported proxy type"
        if (type != "wireguard" && (proxy.string("server").isNullOrBlank() || proxy.int("port") !in 1..65535)) errors += "proxy server or port is invalid"
        // Mihomo maps arbitrary VLESS/VMess user IDs to UUIDs, matching Xray's UUIDMap behavior.
        if (type == "tuic" && proxy.string("uuid")?.let(UUID::matches) != true) errors += "uuid is invalid"
        if (type in setOf("vmess", "vless") && proxy.string("uuid").isNullOrEmpty()) errors += "user ID is missing"
        proxy.obj("reality-opts")?.let {
            if (it.string("public-key")?.matches(Regex("[A-Za-z0-9_-]{43}")) != true) errors += "REALITY public key is invalid"
            if (it.bool("support-x25519mlkem768") != true || proxy.string("client-fingerprint") != "chrome") errors += "REALITY fingerprint or key exchange is invalid"
        }
        if (type == "vless" && proxy.string("flow")?.let { it.isNotEmpty() && it != NodeRules.VISION } == true) errors += "unsupported flow"
        if (type == "openvpn") {
            if (proxy.string("ca").isNullOrBlank()) errors += "OpenVPN CA is missing"
            if (proxy.string("proto") !in setOf("udp", "tcp")) errors += "OpenVPN transport is invalid"
            val cert = proxy.string("cert")
            val key = proxy.string("key")
            if (cert.isNullOrBlank() != key.isNullOrBlank()) errors += "OpenVPN certificate and key must be paired"
            if (cert.isNullOrBlank() && proxy.string("username").isNullOrBlank()) errors += "OpenVPN authentication is missing"
            val wraps = listOf("tls-auth", "tls-crypt", "tls-crypt-v2").count { !proxy.string(it).isNullOrBlank() }
            if (wraps > 1) errors += "OpenVPN control-channel keys are mutually exclusive"
            errors += openVpnCryptoViolations(proxy)
        }
        if (type == "wireguard") {
            if (proxy.string("private-key")?.let(KEY32::matches) != true) errors += "WireGuard private key is invalid"
            for (peer in proxy.array("peers").filterIsInstance<JsonObject>()) {
                if (peer.string("public-key")?.let(KEY32::matches) != true) errors += "WireGuard peer public key is invalid"
                if (peer.string("pre-shared-key")?.let { !KEY32.matches(it) } == true) errors += "WireGuard preshared key is invalid"
            }
        }
        if (type == "ss" && proxy.string("cipher")?.startsWith("2022-") == true) {
            val pattern = if (proxy.string("cipher") == "2022-blake3-aes-128-gcm") KEY16 else KEY32
            if (proxy.string("password")?.split(':')?.all(pattern::matches) != true) errors += "Shadowsocks 2022 key length is invalid"
        }
        return errors
    }

    private fun strings(value: JsonElement?): List<String> = (value as? JsonArray).orEmpty().mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
}
