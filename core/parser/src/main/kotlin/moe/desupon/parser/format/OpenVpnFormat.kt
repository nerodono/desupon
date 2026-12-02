package moe.desupon.parser.format

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import moe.desupon.parser.internal.Candidate
import moe.desupon.parser.internal.Issues
import moe.desupon.parser.internal.lines2
import moe.desupon.parser.internal.malformed

internal object OpenVpnFormat {
    private val CLIENT = Regex("(?im)^\\s*client\\s*(?:[#;].*)?$")
    private val REMOTE = Regex("(?im)^\\s*remote\\s+\\S+")
    private val BLOCK = Regex("(?is)<(ca|cert|key|tls-auth|tls-crypt|tls-crypt-v2|auth-user-pass)>\\s*(.*?)\\s*</\\1>")

    private data class Remote(val host: String, val port: Int, val proto: String?)

    fun looksLike(text: String): Boolean = CLIENT.containsMatchIn(text) && REMOTE.containsMatchIn(text)

    fun parse(text: String): List<Candidate> {
        val blocks = BLOCK.findAll(text).associate { it.groupValues[1].lowercase() to it.groupValues[2].trim() }
        val body = BLOCK.replace(text, "")
        val options = linkedMapOf<String, JsonPrimitive>()
        val lists = mutableMapOf<String, List<String>>()
        val remotes = mutableListOf<Remote>()
        val issues = Issues()
        var proto = "udp"
        var authUserPass = false

        for (raw in body.lines2()) {
            val line = raw.trim()
            if (line.isEmpty() || line.startsWith('#') || line.startsWith(';')) continue
            val fields = tokenize(line)
            if (fields.isEmpty()) continue
            val key = fields[0].lowercase()
            val arg = fields.getOrNull(1)
            when (key) {
                "remote" -> {
                    val host = arg?.removeSurrounding("[", "]") ?: malformed("OpenVPN remote host missing")
                    val port = fields.getOrNull(2)?.toIntOrNull() ?: 1194
                    if (port !in 1..65535) malformed("OpenVPN remote port invalid")
                    remotes += Remote(host, port, fields.getOrNull(3)?.let(::normalizeProto))
                }
                "proto" -> proto = normalizeProto(arg)
                "dev" -> {
                    if (arg?.lowercase() != "tun") issues.unsupported("OpenVPN only dev tun is supported")
                    options[key] = JsonPrimitive(arg.orEmpty())
                }
                "dev-type", "topology", "client", "pull", "tls-client", "nobind", "persist-key", "persist-tun",
                "resolv-retry", "remote-cert-tls", "auth-nocache", "verb", "mute", "explicit-exit-notify",
                "route", "route-ipv6", "redirect-gateway", "dhcp-option", "route-gateway", "route-noexec",
                "ifconfig", "ifconfig-ipv6", "register-dns", "block-outside-dns", "reneg-sec", "hand-window",
                "connect-retry", "connect-timeout", "connect-retry-max", "remote-random", "float" -> Unit
                "cipher", "auth" -> options[key] = JsonPrimitive(arg?.uppercase() ?: malformed("OpenVPN $key value missing"))
                "data-ciphers" -> lists[key] = arg?.split(':')?.map(String::trim)?.filter(String::isNotEmpty)?.map(String::uppercase)
                    ?: malformed("OpenVPN data-ciphers value missing")
                "data-ciphers-fallback" -> options[key] = JsonPrimitive(arg?.uppercase() ?: malformed("OpenVPN fallback cipher missing"))
                "comp-lzo" -> options[key] = JsonPrimitive(arg?.lowercase() ?: "yes")
                "key-direction" -> options[key] = JsonPrimitive(arg ?: malformed("OpenVPN key-direction missing"))
                "ping", "ping-restart" -> options[key] = JsonPrimitive(nonNegative(arg, key))
                "tun-mtu", "mtu" -> options["mtu"] = JsonPrimitive(nonNegative(arg, key))
                "auth-user-pass" -> {
                    authUserPass = true
                    if (arg != null && !blocks.containsKey("auth-user-pass")) issues.unsupported("OpenVPN credentials must be inline")
                }
                "ca", "cert", "key", "tls-auth", "tls-crypt", "tls-crypt-v2" -> {
                    if (!blocks.containsKey(key)) issues.unsupported("OpenVPN $key must be inline")
                }
                "fragment", "mssfix", "tls-cipher", "tls-version-min", "tls-version-max", "verify-x509-name",
                "x509-username-field", "static-challenge", "management", "management-client", "http-proxy",
                "socks-proxy", "up", "down", "ipchange", "script-security", "plugin", "pkcs12", "cryptoapicert",
                "compress", "sndbuf", "rcvbuf", "txqueuelen" -> issues.unsupported("OpenVPN option $key is unsupported")
                else -> issues.unsupported("OpenVPN option $key is unsupported")
            }
        }
        if (remotes.isEmpty()) malformed("OpenVPN remote missing")
        if (proto !in setOf("udp", "tcp") || remotes.any { it.proto != null && it.proto !in setOf("udp", "tcp") }) {
            issues.unsupported("OpenVPN only UDP and TCP are supported")
        }

        blocks.forEach { (key, value) ->
            if (key == "auth-user-pass") {
                val credentials = value.lines2().map(String::trim).filter(String::isNotEmpty)
                options["username"] = JsonPrimitive(credentials.getOrNull(0) ?: malformed("OpenVPN username missing"))
                options["password"] = JsonPrimitive(credentials.getOrNull(1) ?: malformed("OpenVPN password missing"))
            } else {
                options[key] = JsonPrimitive(value)
            }
        }
        if (authUserPass && "username" !in options) {
            issues.unsupported("OpenVPN username/password required")
        }
        if ("ca" !in blocks) issues.unsupported("OpenVPN inline CA required")
        if (("cert" in blocks) != ("key" in blocks)) issues.unsupported("OpenVPN cert and key must be paired")
        if (blocks["key"]?.contains("ENCRYPTED PRIVATE KEY") == true) issues.unsupported("OpenVPN encrypted private keys are unsupported")

        return remotes.map { remote ->
            val out = LinkedHashMap<String, kotlinx.serialization.json.JsonElement>()
            out["type"] = JsonPrimitive("openvpn")
            out["server"] = JsonPrimitive(remote.host)
            out["server_port"] = JsonPrimitive(remote.port)
            out["proto"] = JsonPrimitive(remote.proto ?: proto)
            options.forEach { (key, value) -> out[key] = value }
            lists.forEach { (key, value) -> out[key] = JsonArray(value.map(::JsonPrimitive)) }
            out.putIfAbsent("dev", JsonPrimitive("tun"))
            out.putIfAbsent("handshake-timeout", JsonPrimitive(30))
            Candidate(JsonObject(out), null, issues.reason)
        }
    }

    private fun normalizeProto(value: String?): String = when (value?.lowercase()) {
        null -> "udp"
        "tcp", "tcp-client", "tcp4", "tcp6", "tcp4-client", "tcp6-client" -> "tcp"
        "udp4", "udp6" -> "udp"
        else -> value.lowercase()
    }

    private fun nonNegative(value: String?, key: String): Int {
        val number = value?.toIntOrNull() ?: malformed("OpenVPN $key value invalid")
        if (number < 0) malformed("OpenVPN $key value invalid")
        return number
    }

    private fun tokenize(line: String): List<String> {
        val result = mutableListOf<String>()
        val current = StringBuilder()
        var quote: Char? = null
        var escaped = false
        fun flush() {
            if (current.isNotEmpty()) {
                result += current.toString()
                current.clear()
            }
        }
        for (c in line) {
            if (escaped) {
                current.append(c)
                escaped = false
                continue
            }
            if (c == '\\') {
                escaped = true
                continue
            }
            if (quote != null) {
                if (c == quote) quote = null else current.append(c)
                continue
            }
            when {
                c == '\'' || c == '"' -> quote = c
                c == '#' || c == ';' -> break
                c.isWhitespace() -> flush()
                else -> current.append(c)
            }
        }
        if (escaped) current.append('\\')
        if (quote != null) malformed("OpenVPN quote not closed")
        flush()
        return result
    }
}
