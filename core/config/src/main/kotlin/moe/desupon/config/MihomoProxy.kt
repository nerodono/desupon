package moe.desupon.config

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import moe.desupon.model.network.DnsStrategy

/** Converts the persisted node format without silently dropping authentication or transport options. */
internal object MihomoProxy {
    class Unsupported(val reason: String) : Exception(reason, null, false, false)
    private fun reject(reason: String): Nothing = throw Unsupported(reason)

    fun convert(source: JsonObject, strategy: DnsStrategy): JsonObject {
        val type = source.string("type") ?: reject("proxy type missing")
        val target = when (type) {
            "shadowsocks" -> "ss"
            "socks" -> "socks5"
            "juicity" -> reject("Juicity is not supported by Mihomo")
            "vless", "vmess", "trojan", "hysteria", "hysteria2", "tuic", "anytls", "wireguard", "http", "openvpn" -> type
            else -> reject("proxy protocol is unsupported by Mihomo")
        }
        val body = Fields(source, "node")
        val out = LinkedHashMap<String, JsonElement>()
        body.ignore("type", "domain_resolver")
        body.copy(out, "tag", "name")
        out["type"] = JsonPrimitive(target)
        body.copy(out, "server")
        body.copy(out, "server_port", "port")
        body.copy(out, "detour", "dialer-proxy")
        body.copy(out, "tcp_fast_open", "tfo")
        body.copy(out, "tcp_multi_path", "mptcp")
        out["ip-version"] = JsonPrimitive(if (strategy == DnsStrategy.IPV4_ONLY) "ipv4" else "ipv4-prefer")
        if (type !in setOf("http", "hysteria", "hysteria2", "tuic")) out["udp"] = JsonPrimitive(true)
        if (type in setOf("trojan", "hysteria", "hysteria2", "tuic", "anytls") && source.obj("tls")?.bool("enabled") != true) {
            reject("proxy requires enabled TLS in Mihomo")
        }
        body.take("tls")?.let { tls ->
            val config = tls as? JsonObject ?: reject("TLS settings are malformed")
            tls(config, type, out)
        }
        body.take("transport")?.let { transport ->
            transport(transport as? JsonObject ?: reject("transport settings are malformed"), type, out)
        }
        body.take("multiplex")?.let { value ->
            val mux = Fields(value as? JsonObject ?: reject("multiplex settings are malformed"), "multiplex")
            val smux = LinkedHashMap<String, JsonElement>()
            mux.copy(smux, "enabled")
            for (key in listOf("protocol", "padding", "max_connections", "min_streams", "max_streams")) mux.copy(smux, key, key.replace('_', '-'))
            mux.finish()
            out["smux"] = JsonObject(smux)
        }
        when (type) {
            "vless" -> {
                for (key in listOf("uuid", "flow", "encryption")) body.copy(out, key)
                body.copy(out, "packet_encoding", "packet-encoding")
            }
            "vmess" -> {
                body.copy(out, "uuid")
                out["cipher"] = body.take("security") ?: JsonPrimitive("auto")
                out["alterId"] = body.take("alter_id") ?: JsonPrimitive(0)
                body.copy(out, "global_padding", "global-padding")
                body.copy(out, "authenticated_length", "authenticated-length")
                body.copy(out, "packet_encoding", "packet-encoding")
            }
            "trojan" -> body.copy(out, "password")
            "shadowsocks" -> {
                body.copy(out, "method", "cipher")
                body.copy(out, "password")
                val plugin = body.take("plugin")
                val opts = body.take("plugin_opts")
                if (plugin != null) {
                    val name = (plugin as? JsonPrimitive)?.contentOrNull ?: reject("Shadowsocks plugin is malformed")
                    if (name !in setOf("obfs-local", "v2ray-plugin")) reject("Shadowsocks plugin is unsupported by Mihomo")
                    out["plugin"] = JsonPrimitive(if (name == "obfs-local") "obfs" else name)
                    if (opts != null) out["plugin-opts"] = pluginOptions(opts, name)
                } else if (opts != null) reject("Shadowsocks plugin options have no plugin")
                body.take("udp_over_tcp")?.let { value ->
                    when (value) {
                        is JsonObject -> {
                            val uot = Fields(value, "UDP over TCP")
                            uot.copy(out, "enabled", "udp-over-tcp")
                            uot.copy(out, "version", "udp-over-tcp-version")
                            uot.finish()
                        }
                        else -> out["udp-over-tcp"] = value
                    }
                }
            }
            "hysteria", "hysteria2" -> {
                for (direction in listOf("up", "down")) {
                    val value = body.take(direction)
                    val mbps = body.take("${direction}_mbps")
                    (value ?: mbps?.let { JsonPrimitive("${scalar(it)} Mbps") })?.let { out[direction] = it }
                }
                body.take("server_ports")?.let { value ->
                    out["ports"] = JsonPrimitive(strings(value).joinToString(",") { it.replace(':', '-') })
                }
                val interval = body.take("hop_interval")
                val maxInterval = body.take("hop_interval_max")
                if (interval != null || maxInterval != null) {
                    val start = interval?.let(::seconds) ?: 30
                    if (type == "hysteria2") {
                        out["hop-interval"] = JsonPrimitive(maxInterval?.let { "$start-${seconds(it)}" } ?: "$start")
                    } else {
                        if (maxInterval != null) reject("Hysteria v1 hop interval range is unsupported")
                        out["hop-interval"] = JsonPrimitive(start)
                    }
                }
                if (type == "hysteria") {
                    body.copy(out, "auth")
                    body.copy(out, "auth_str", "auth-str")
                    body.copy(out, "obfs")
                    body.copy(out, "recv_window_conn", "recv-window-conn")
                    body.copy(out, "recv_window", "recv-window")
                    body.copy(out, "disable_mtu_discovery", "disable-mtu-discovery")
                } else {
                    body.copy(out, "password")
                    body.copy(out, "bbr_profile", "bbr-profile")
                    body.take("obfs")?.let { value ->
                        val obfs = Fields(value as? JsonObject ?: reject("Hysteria2 obfuscation is malformed"), "Hysteria2 obfuscation")
                        obfs.copy(out, "type", "obfs")
                        obfs.copy(out, "password", "obfs-password")
                        obfs.copy(out, "min_packet_size", "obfs-min-packet-size")
                        obfs.copy(out, "max_packet_size", "obfs-max-packet-size")
                        obfs.finish()
                    }
                }
            }
            "tuic" -> {
                body.copy(out, "uuid")
                body.copy(out, "password")
                body.copy(out, "congestion_control", "congestion-controller")
                body.copy(out, "udp_relay_mode", "udp-relay-mode")
                body.copy(out, "zero_rtt_handshake", "reduce-rtt")
                body.take("heartbeat")?.let { out["heartbeat-interval"] = JsonPrimitive(seconds(it) * 1000) }
            }
            "anytls" -> {
                body.copy(out, "password")
                body.copy(out, "min_idle_session", "min-idle-session")
                for (key in listOf("idle_session_check_interval", "idle_session_timeout")) {
                    body.take(key)?.let { out[key.replace('_', '-')] = JsonPrimitive(seconds(it)) }
                }
            }
            "http", "socks" -> {
                body.copy(out, "username")
                body.copy(out, "password")
                if (type == "socks") {
                    body.take("version")?.let { if (scalar(it) != "5") reject("only SOCKS5 is supported by Mihomo") }
                    if (body.take("udp_over_tcp") != null) reject("SOCKS UDP over TCP is unsupported by Mihomo")
                } else {
                    body.take("path")?.let { if (scalar(it).isNotEmpty() && scalar(it) != "/") reject("HTTP proxy path is unsupported by Mihomo") }
                    body.copy(out, "headers")
                }
            }
            "openvpn" -> {
                for (key in listOf(
                    "proto", "dev", "cipher", "data-ciphers", "data-ciphers-fallback", "auth", "comp-lzo",
                    "ca", "cert", "key", "tls-auth", "key-direction", "tls-crypt", "tls-crypt-v2",
                    "username", "password", "peer-info", "ping", "ping-restart", "tran-window",
                    "handshake-timeout", "mtu", "remote-dns-resolve", "dns",
                )) body.copy(out, key)
                out.putIfAbsent("handshake-timeout", JsonPrimitive(30))
            }
            "wireguard" -> wireguard(body, out)
        }
        body.finish()
        if (type != "wireguard" && (out.string("server").isNullOrBlank() || out.int("port") !in 1..65535)) reject("proxy server or port is invalid")
        return JsonObject(out).also { proxy ->
            ConfigValidator.checkProxy(proxy).takeIf { it.isNotEmpty() }?.let { reject(it.joinToString("; ")) }
        }
    }

    private fun tls(tls: JsonObject, type: String, out: MutableMap<String, JsonElement>) {
        if (type in setOf("shadowsocks", "wireguard")) reject("TLS is unsupported for this proxy protocol")
        val fields = Fields(tls, "TLS")
        val enabled = fields.take("enabled")
        if (type in setOf("vless", "vmess", "http", "socks")) out["tls"] = enabled ?: JsonPrimitive(false)
        else if (enabled != JsonPrimitive(true)) reject("proxy requires TLS")
        val sni = fields.take("server_name")
        if (sni != null) {
            if (type == "socks") reject("SOCKS5 TLS server name override is unsupported by Mihomo")
            out[if (type in setOf("vless", "vmess")) "servername" else "sni"] = sni
        }
        fields.copy(out, "insecure", "skip-cert-verify")
        fields.take("alpn")?.let { value ->
            val alpn = strings(value)
            if (type in setOf("http", "socks") && alpn.isNotEmpty()) reject("TLS ALPN is unsupported for this proxy protocol")
            if (alpn.isNotEmpty()) out["alpn"] = jsonValue(alpn)
        }
        fields.take("disable_sni")?.let {
            if (it == JsonPrimitive(true) && type != "tuic") reject("disabling TLS SNI is unsupported for this protocol")
            if (type == "tuic") out["disable-sni"] = it
        }
        fields.take("utls")?.let { value ->
            val utls = Fields(value as? JsonObject ?: reject("uTLS settings are malformed"), "uTLS")
            val on = utls.take("enabled")
            val fingerprint = utls.take("fingerprint")
            if (on == JsonPrimitive(true) && fingerprint != null) {
                if (type !in setOf("vless", "vmess", "trojan", "anytls")) reject("uTLS is unsupported for this protocol")
                out["client-fingerprint"] = fingerprint
            }
            utls.finish()
        }
        fields.take("reality")?.let { value ->
            val reality = Fields(value as? JsonObject ?: reject("REALITY settings are malformed"), "REALITY")
            val on = reality.take("enabled")
            if (on == JsonPrimitive(true)) {
                if (type !in setOf("vless", "vmess", "trojan")) reject("REALITY is unsupported for this protocol")
                val options = LinkedHashMap<String, JsonElement>()
                reality.copy(options, "public_key", "public-key")
                reality.copy(options, "short_id", "short-id")
                reality.copy(options, "support_x25519mlkem768", "support-x25519mlkem768")
                reality.finish()
                out["reality-opts"] = JsonObject(options)
            }
        }
        fields.take("ech")?.let { value ->
            val ech = Fields(value as? JsonObject ?: reject("ECH settings are malformed"), "ECH")
            val on = ech.take("enabled")
            val config = ech.take("config")
            if (on == JsonPrimitive(true)) {
                if (type in setOf("http", "socks")) reject("ECH is unsupported for this proxy protocol")
                val encoded = config?.let { strings(it).filterNot { line -> line.startsWith("-----") }.joinToString("") }
                out["ech-opts"] = jsonObject("enable" to true, "config" to encoded)
            }
            ech.finish()
        }
        for (key in listOf("fragment", "record_fragment")) {
            fields.take(key)?.let { if (it != JsonPrimitive(false)) reject("TLS fragmentation is unsupported by Mihomo") }
        }
        if (fields.take("certificate_public_key_sha256") != null) reject("TLS SPKI pinning is unsupported by Mihomo")
        if (fields.take("certificate") != null || fields.take("certificate_path") != null) reject("per-node TLS trust certificates are unsupported by Mihomo")
        fields.finish()
    }

    private fun transport(transport: JsonObject, type: String, out: MutableMap<String, JsonElement>) {
        val fields = Fields(transport, "transport")
        val network = scalar(fields.take("type") ?: reject("transport type missing"))
        val allowed = when (type) {
            "vless" -> setOf("ws", "httpupgrade", "grpc", "http", "xhttp")
            "vmess" -> setOf("ws", "httpupgrade", "grpc", "http", "mkcp")
            "trojan" -> setOf("ws", "grpc")
            else -> emptySet()
        }
        if (network !in allowed) reject("transport is unsupported by Mihomo for this protocol")
        out["network"] = JsonPrimitive(when (network) { "httpupgrade" -> "ws"; "http" -> "h2"; else -> network })
        val options = LinkedHashMap<String, JsonElement>()
        val optionKey = when (network) {
            "ws", "httpupgrade" -> {
                fields.copy(options, "path")
                fields.copy(options, "headers")
                fields.copy(options, "max_early_data", "max-early-data")
                fields.copy(options, "early_data_header_name", "early-data-header-name")
                if (network == "httpupgrade") {
                    options["v2ray-http-upgrade"] = JsonPrimitive(true)
                    fields.take("host")?.let { options["headers"] = jsonObject("Host" to it) }
                }
                "ws-opts"
            }
            "grpc" -> { fields.copy(options, "service_name", "grpc-service-name"); "grpc-opts" }
            "http" -> {
                fields.copy(options, "host")
                fields.copy(options, "path")
                "h2-opts"
            }
            "mkcp" -> {
                for (key in listOf("mtu", "tti", "uplink_capacity", "downlink_capacity", "congestion", "read_buffer", "write_buffer", "seed")) fields.copy(options, key, key.replace('_', '-'))
                fields.copy(options, "header_type", "header")
                "mkcp-opts"
            }
            "xhttp" -> {
                for (key in listOf("path", "host", "mode", "headers", "no_grpc_header", "x_padding_obfs_mode", "x_padding_key", "x_padding_header", "x_padding_placement", "x_padding_method", "uplink_http_method", "session_placement", "session_key", "session_table", "seq_placement", "seq_key", "uplink_data_placement", "uplink_data_key")) fields.copy(options, key, key.replace('_', '-'))
                for (key in listOf("x_padding_bytes", "session_length", "uplink_chunk_size", "sc_max_each_post_bytes", "sc_min_posts_interval_ms")) {
                    fields.take(key)?.let { options[key.replace('_', '-')] = JsonPrimitive(range(it)) }
                }
                fields.take("xmux")?.let { value ->
                    val xmux = Fields(value as? JsonObject ?: reject("XHTTP reuse settings are malformed"), "XHTTP reuse")
                    val reuse = LinkedHashMap<String, JsonElement>()
                    for (key in listOf("max_concurrency", "max_connections", "c_max_reuse_times", "h_max_request_times", "h_max_reusable_secs")) {
                        xmux.take(key)?.let { reuse[key.replace('_', '-')] = JsonPrimitive(range(it)) }
                    }
                    xmux.copy(reuse, "h_keep_alive_period", "h-keep-alive-period")
                    xmux.finish()
                    options["reuse-settings"] = JsonObject(reuse)
                }
                // The persisted download object differs from Mihomo's partial proxy structure.
                if (fields.take("download") != null) reject("XHTTP separate download settings are unsupported")
                "xhttp-opts"
            }
            else -> error("checked above")
        }
        fields.finish()
        out[optionKey] = JsonObject(options)
    }

    private fun wireguard(fields: Fields, out: MutableMap<String, JsonElement>) {
        fields.copy(out, "private_key", "private-key")
        fields.copy(out, "mtu")
        val addresses = strings(fields.take("address") ?: reject("WireGuard address missing"))
        val v4 = addresses.filterNot { ':' in it }
        val v6 = addresses.filter { ':' in it }
        if (v4.size > 1 || v6.size > 1 || addresses.isEmpty()) reject("WireGuard requires at most one address per family")
        v4.singleOrNull()?.let { out["ip"] = JsonPrimitive(it.substringBefore('/')) }
        v6.singleOrNull()?.let { out["ipv6"] = JsonPrimitive(it.substringBefore('/')) }
        val peers = fields.take("peers") as? JsonArray ?: reject("WireGuard peers missing")
        out["peers"] = JsonArray(peers.map { value ->
            val peer = Fields(value as? JsonObject ?: reject("WireGuard peer is malformed"), "WireGuard peer")
            val result = LinkedHashMap<String, JsonElement>()
            peer.copy(result, "address", "server")
            peer.copy(result, "port")
            peer.copy(result, "public_key", "public-key")
            peer.copy(result, "pre_shared_key", "pre-shared-key")
            peer.copy(result, "allowed_ips", "allowed-ips")
            peer.finish()
            JsonObject(result)
        })
        out["ip-stack"] = jsonObject("mode" to "gvisor")
        fields.take("amnezia")?.let { value ->
            val awg = Fields(value as? JsonObject ?: reject("AmneziaWG settings are malformed"), "AmneziaWG")
            val options = LinkedHashMap<String, JsonElement>()
            for (key in listOf("jc", "jmin", "jmax", "s1", "s2", "s3", "s4", "i1", "i2", "i3", "i4", "i5", "j1", "j2", "j3", "itime", "header_protection_key", "content_padding_addition", "rekey_after_time", "rekey_timeout", "reject_after_time", "keepalive_timeout", "max_handshake_attempts", "random_trailers", "disable_cookies")) {
                awg.copy(options, key, key.replace('_', '-'))
            }
            for (key in listOf("h1", "h2", "h3", "h4")) awg.take(key)?.let { options[key] = JsonPrimitive(range(it)) }
            val v3 = options.keys.any { it in setOf("header-protection-key", "content-padding-addition", "rekey-after-time", "rekey-timeout", "reject-after-time", "keepalive-timeout", "max-handshake-attempts", "random-trailers", "disable-cookies") }
            options["version"] = awg.take("version") ?: JsonPrimitive(if (v3) 3 else 2)
            awg.finish()
            out["amnezia-wg-option"] = JsonObject(options)
        }
    }

    private fun pluginOptions(value: JsonElement, plugin: String): JsonObject {
        val allowed = if (plugin == "obfs-local") setOf("mode", "host") else setOf("mode", "host", "path", "tls", "mux")
        if (value is JsonObject) {
            if (value.keys.any { it !in allowed }) reject("Shadowsocks plugin option is unsupported")
            return value
        }
        val options = LinkedHashMap<String, JsonElement>()
        for (entry in scalar(value).split(';').filter { it.isNotEmpty() }) {
            val key = entry.substringBefore('=')
            val normalized = when (key) { "obfs" -> "mode"; "obfs-host" -> "host"; else -> key }
            if (normalized !in allowed) reject("Shadowsocks plugin option is unsupported")
            options[normalized] = if ('=' in entry) JsonPrimitive(entry.substringAfter('=')) else JsonPrimitive(true)
        }
        if (plugin == "v2ray-plugin") options.putIfAbsent("mode", JsonPrimitive("websocket"))
        return JsonObject(options)
    }

    private fun strings(value: JsonElement): List<String> = when (value) {
        is JsonArray -> value.map(::scalar)
        is JsonPrimitive -> listOf(scalar(value))
        else -> reject("list field is malformed")
    }
    private fun scalar(value: JsonElement): String = (value as? JsonPrimitive)?.contentOrNull ?: reject("scalar field is malformed")
    private fun range(value: JsonElement): String = when (value) {
        is JsonObject -> "${scalar(value["from"] ?: reject("range start missing"))}-${scalar(value["to"] ?: reject("range end missing"))}"
        else -> scalar(value)
    }
    private fun seconds(value: JsonElement): Int {
        val text = scalar(value)
        val match = Regex("([0-9]+)(s|m|h)?").matchEntire(text) ?: reject("duration is unsupported by Mihomo")
        val count = match.groupValues[1].toLongOrNull() ?: reject("duration is too large")
        val result = count * when (match.groupValues[2]) { "m" -> 60; "h" -> 3600; else -> 1 }
        if (result !in 0..Int.MAX_VALUE.toLong()) reject("duration is too large")
        return result.toInt()
    }

    private class Fields(source: JsonObject, private val context: String) {
        private val remaining = source.toMutableMap()
        fun take(key: String): JsonElement? = remaining.remove(key)
        fun ignore(vararg keys: String) { keys.forEach(remaining::remove) }
        fun copy(out: MutableMap<String, JsonElement>, from: String, to: String = from) { take(from)?.let { out[to] = it } }
        fun finish() { if (remaining.isNotEmpty()) reject("$context option is unsupported by Mihomo") }
    }
}
