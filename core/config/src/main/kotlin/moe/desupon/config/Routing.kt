package moe.desupon.config

import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import moe.desupon.model.node.NodeId
import moe.desupon.model.routing.SplitAction
import moe.desupon.model.routing.SplitRule
import moe.desupon.model.routing.SplitRuleKind
import java.net.InetAddress
import java.net.URI
import java.util.Locale

internal class Routing(
    val rules: List<String>,
    val dnsPolicies: Map<String, JsonElement>,
    val providers: Map<String, JsonObject>,
    val routeAddresses: List<String>,
    val skipped: List<SkippedRule>,
)

internal data class NodeRoute(val tag: String, val dns: String)

internal object RoutingBuilder {
    private val RULE_SET_NAME = Regex("[A-Za-z0-9._-]+")
    private val DOMAIN_TEXT = Regex("[^\\s,\"'/\\\\()]+")
    private val IPV4 = Regex("(\\d{1,3})\\.(\\d{1,3})\\.(\\d{1,3})\\.(\\d{1,3})")
    private val IPV6_CHARS = Regex("[0-9A-Fa-f:.]+")
    internal val PACKAGE_NAME = Regex("[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z][A-Za-z0-9_]*)+")

    fun build(
        rules: List<SplitRule>,
        ruleSets: Map<String, LocalRuleSet>,
        selfPackage: String,
        remote: String,
        nodeRoutes: Map<NodeId, NodeRoute>,
    ): Routing {
        val routes = mutableListOf("PROCESS-NAME,$selfPackage,${ConfigGenerator.TAG_PROXY}")
        val policies = LinkedHashMap<String, JsonElement>()
        val providers = LinkedHashMap<String, JsonObject>()
        val skipped = mutableListOf<SkippedRule>()
        val routeAddresses = mutableListOf<String>()
        for ((index, rule) in rules.filter { it.enabled }.sortedBy { it.order }.withIndex()) {
            val value = rule.value.trim()
            val nodeRoute = if (rule.action == SplitAction.NODE) {
                rule.targetNodeId?.let(nodeRoutes::get) ?: run {
                    skipped += SkippedRule(rule, "fixed route node unavailable")
                    continue
                }
            } else null
            val target = when (rule.action) {
                SplitAction.DIRECT -> ConfigGenerator.TAG_DIRECT
                SplitAction.PROXY -> ConfigGenerator.TAG_PROXY
                SplitAction.NODE -> nodeRoute!!.tag
                SplitAction.BLOCK -> ConfigGenerator.TAG_BLOCK
            }
            var dns = true
            var routeAddress: String? = null
            val match = when (rule.kind) {
                SplitRuleKind.DOMAIN, SplitRuleKind.DOMAIN_SUFFIX, SplitRuleKind.DOMAIN_KEYWORD -> {
                    val domain = value.lowercase(Locale.ROOT).removePrefix(".").takeIf { DOMAIN_TEXT.matches(it) }
                    if (domain == null) { skipped += SkippedRule(rule, "invalid domain"); continue }
                    "${rule.kind.name.replace('_', '-')},$domain"
                }
                SplitRuleKind.IP_CIDR -> {
                    val cidr = normalizeCidr(value)
                    if (cidr == null) { skipped += SkippedRule(rule, "invalid CIDR"); continue }
                    dns = false
                    routeAddress = cidr
                    "${if (':' in cidr) "IP-CIDR6" else "IP-CIDR"},$cidr"
                }
                SplitRuleKind.RULE_SET -> {
                    val set = ruleSets[value]
                    if (!RULE_SET_NAME.matches(value) || set == null || !set.path.endsWith(".txt")) {
                        skipped += SkippedRule(rule, "Mihomo rule-set unavailable"); continue
                    }
                    providers[value] = jsonObject("type" to "file", "behavior" to if (set.domainBased) "classical" else "ipcidr", "format" to "text", "path" to set.path)
                    dns = set.domainBased
                    "RULE-SET,$value"
                }
            }
            val nodeDns = if (dns && nodeRoute != null) {
                val custom = rule.dnsServer?.trim()?.takeIf { it.isNotEmpty() }
                if (custom == null) nodeRoute.dns else RemoteDns.parse(custom, nodeRoute.tag)
            } else null
            if (dns && nodeRoute != null && nodeDns == null) {
                skipped += SkippedRule(rule, "fixed route DNS invalid")
                continue
            }
            routes += "$match,$target"
            routeAddress?.let { if (rule.action == SplitAction.NODE) routeAddresses += it }
            if (dns) {
                // Use ordered matchers for every rule: a domain trie would reorder exact and suffix rules.
                var name = "desupon-dns-$index"
                while (name in ruleSets || name in providers) name += "-"
                if (rule.kind == SplitRuleKind.RULE_SET) {
                    name = value
                } else {
                    providers[name] = jsonObject("type" to "inline", "behavior" to "classical", "payload" to listOf(match))
                }
                val server = when (rule.action) {
                    SplitAction.DIRECT -> "system"
                    SplitAction.PROXY -> remote
                    SplitAction.NODE -> nodeDns!!
                    SplitAction.BLOCK -> "rcode://refused"
                }
                // Repeated references retain the first matching rule, just like the traffic rules.
                policies.putIfAbsent("rule-set:$name", jsonValue(listOf(server)))
            }
        }
        return Routing(routes, policies, providers, routeAddresses.distinct(), skipped)
    }

    /** IP literal or prefix to canonical `addr/len`; never triggers a DNS lookup. */
    internal fun normalizeCidr(text: String): String? {
        val slash = text.indexOf('/')
        val addr = if (slash < 0) text else text.substring(0, slash)
        val prefix = if (slash < 0) null else text.substring(slash + 1).toIntOrNull() ?: return null
        IPV4.matchEntire(addr)?.let { m ->
            if (m.groupValues.drop(1).any { it.toInt() > 255 }) return null
            if (prefix != null && prefix !in 0..32) return null
            return "$addr/${prefix ?: 32}"
        }
        if (':' !in addr || !IPV6_CHARS.matches(addr)) return null
        if (prefix != null && prefix !in 0..128) return null
        try {
            InetAddress.getByName(addr)
        } catch (_: Exception) {
            return null
        }
        return "${addr.lowercase(Locale.ROOT)}/${prefix ?: 128}"
    }
}

internal object RemoteDns {
    /** A Mihomo DNS endpoint explicitly dialled through the selected proxy. */
    fun parse(spec: String, target: String = ConfigGenerator.TAG_PROXY): String? {
        val text = spec.trim()
        if (text.isEmpty()) return null
        val raw = if ("://" in text) text else if (text.count { it == ':' } > 1) "udp://[${text.removeSurrounding("[", "]")}]" else "udp://$text"
        val uri = try { URI(raw) } catch (_: Exception) { return null }
        val scheme = uri.scheme?.lowercase(Locale.ROOT) ?: return null
        if (scheme !in setOf("https", "h3", "tls", "quic", "tcp", "udp")) return null
        if (uri.host.isNullOrEmpty() || uri.userInfo != null || uri.query != null || uri.fragment != null || uri.port !in -1..65535 || uri.port == 0) return null
        if (scheme !in setOf("https", "h3") && !uri.path.isNullOrEmpty() && uri.path != "/") return null
        val host = uri.host
        val port = if (uri.port < 0) "" else ":${uri.port}"
        val path = if (scheme in setOf("https", "h3")) uri.path.takeUnless { it.isNullOrEmpty() } ?: "/dns-query" else ""
        return "${if (scheme == "h3") "https" else scheme}://$host$port$path#$target${if (scheme == "h3") "&h3=true" else ""}"
    }
}
