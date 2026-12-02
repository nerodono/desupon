package moe.desupon.config

import kotlinx.serialization.json.JsonObject
import moe.desupon.model.Secret
import moe.desupon.model.network.DnsSettings
import moe.desupon.model.network.DnsStrategy
import moe.desupon.model.network.NetworkMode
import moe.desupon.model.node.Node
import moe.desupon.model.node.NodeId
import moe.desupon.model.node.Tier
import moe.desupon.model.routing.SplitAction

/** Builds Mihomo configs from the stable, persisted subscription-node representation. */
class ConfigGenerator {
    /** Standalone probes have no TUN, listeners, rule providers, or persistent state. */
    fun probeConfig(nodes: List<Node>, dns: DnsSettings = DnsSettings()): GeneratedConfig {
        val built = buildNodes(nodes, dns.strategy)
        return finish(base(dns.ipv4Only) + jsonObject(
            "dns" to dns(dns.ipv4Only, "system"),
            "proxies" to built.proxies,
        ), ConfigKind.PROBE, built)
    }

    fun mainConfig(request: MainConfigRequest): GeneratedConfig {
        checkMtu(request.mtu)
        if (!RoutingBuilder.PACKAGE_NAME.matches(request.selfPackage)) throw ConfigException("own package name is invalid")
        val tiers = tierOrder(request.mode).let { it + (request.selection.keys - it.toSet()) }
        val targetIds = request.rules.filter { it.enabled && it.action == SplitAction.NODE }
            .mapNotNullTo(HashSet()) { it.targetNodeId }
        val selectorNodes = tiers.flatMap { request.selection[it].orEmpty() }.filter { it.id !in targetIds }
        val routeNodes = request.routeNodes.filter { it.id in targetIds }
        val all = buildNodes((selectorNodes + routeNodes).distinctBy { it.id }, request.dns.strategy)
        val selectorTags = selectorNodes.map { it.id.tag }.filter { it in all.tags }.distinct()
        if (selectorTags.isEmpty()) throw ConfigException(listOf("no usable nodes") + all.rejected.map { (id, reason) -> "${id.tag}: $reason" })
        val built = BuiltNodes(all.proxies, selectorTags, all.rejected)
        val seed = request.preferred?.tag?.takeIf { it in built.tags } ?: built.tags.first()
        val warnings = mutableListOf<String>()
        val remoteSpec = if (RemoteDns.parse(request.dns.remote) != null) request.dns.remote else {
            warnings += "remote DNS address unsupported, using the default"
            DnsSettings.DEFAULT_REMOTE
        }
        val remote = RemoteDns.parse(remoteSpec)!!
        val nodeRoutes = routeNodes.filter { it.id.tag in all.tags }.associate { node ->
            node.id to NodeRoute(node.id.tag, RemoteDns.parse(remoteSpec, node.id.tag)!!)
        }
        val routing = RoutingBuilder.build(request.rules, request.ruleSets, request.selfPackage, remote, nodeRoutes)
        return finish(base(request.dns.ipv4Only) + jsonObject(
            "dns" to dns(request.dns.ipv4Only, remote, routing.dnsPolicies),
            "tun" to tun(request.mtu, request.lanBypass, request.dns.ipv4Only, routing.routeAddresses),
            "proxies" to built.proxies,
            // Mihomo selects the first member unless the application explicitly selects another.
            "proxy-groups" to listOf(jsonObject("name" to TAG_PROXY, "type" to "select", "proxies" to listOf(seed) + (built.tags - seed))),
            "rules" to routing.rules + "MATCH,$TAG_PROXY",
            "rule-providers" to routing.providers.takeIf { it.isNotEmpty() }?.let(::JsonObject),
            "sniffer" to jsonObject("enable" to true, "override-destination" to false, "sniff" to jsonObject(
                "HTTP" to jsonObject("ports" to listOf("80", "8080-8880")),
                "TLS" to jsonObject("ports" to listOf("443", "8443")),
                "QUIC" to jsonObject("ports" to listOf("443", "8443")),
            )),
        ), ConfigKind.MAIN, built, routing.skipped, warnings)
    }

    /** Establish the VPN before probing while rejecting all traffic, including DNS. */
    fun placeholderConfig(lanBypass: Boolean = false, mtu: Int = DEFAULT_MTU, ipv4Only: Boolean = false): Secret {
        checkMtu(mtu)
        val config = JsonObject(base(ipv4Only) + jsonObject(
            "dns" to dns(ipv4Only, "rcode://refused"),
            "tun" to tun(mtu, lanBypass, ipv4Only),
            "proxies" to emptyList<String>(),
            "rules" to listOf("MATCH,$TAG_BLOCK"),
        ))
        validate(config.toString(), ConfigKind.MAIN).takeIf { it.isNotEmpty() }?.let { throw ConfigException(it) }
        return Secret(config.toString())
    }

    fun validate(json: String, kind: ConfigKind? = null): List<String> = ConfigValidator.validate(json, kind)

    /** Same conversion gate used by main configs and probes, for saved-profile capability reporting. */
    fun rejectionReason(node: Node): String? = when (val normalized = NodeRules.normalize(node, DomainResolverDto(DNS_LOCAL, "prefer_ipv4"))) {
        is NodeRules.Outcome.Rejected -> normalized.reason
        is NodeRules.Outcome.Ok -> try {
            (listOf(normalized.json) + normalized.hops.map { it.json }).forEach { MihomoProxy.convert(it, DnsStrategy.PREFER_IPV4) }
            null
        } catch (e: MihomoProxy.Unsupported) { e.reason }
    }

    private fun base(ipv4Only: Boolean) = jsonObject(
        "mode" to "rule", "log-level" to "silent", "ipv6" to !ipv4Only,
        "port" to 0, "socks-port" to 0, "mixed-port" to 0, "redir-port" to 0, "tproxy-port" to 0,
        "allow-lan" to false, "find-process-mode" to "always",
        "profile" to jsonObject("store-selected" to false, "store-fake-ip" to false),
    )

    private fun dns(ipv4Only: Boolean, nameserver: String, policies: Map<String, kotlinx.serialization.json.JsonElement> = emptyMap()) = jsonObject(
        "enable" to true, "ipv6" to !ipv4Only, "enhanced-mode" to "redir-host",
        "use-hosts" to false, "use-system-hosts" to false,
        // Android replaces `system` with DNS servers from the underlying Network, protected from the VPN.
        "default-nameserver" to listOf("system"), "proxy-server-nameserver" to listOf("system"),
        "direct-nameserver" to listOf("system"), "nameserver" to listOf(nameserver),
        "nameserver-policy" to policies.takeIf { it.isNotEmpty() }?.let(::JsonObject),
        "fake-ip-range" to "198.19.250.1/30",
    )

    private fun tun(mtu: Int, lanBypass: Boolean, ipv4Only: Boolean, routeAddresses: List<String> = emptyList()) = jsonObject(
        "enable" to true, "stack" to "gvisor", "mtu" to mtu,
        "auto-route" to false, "auto-detect-interface" to false,
        "dns-hijack" to listOf("any:53", "tcp://any:53"),
        "inet4-address" to TUN_ADDRESS.filterNot { ':' in it },
        "inet6-address" to if (ipv4Only) emptyList() else TUN_ADDRESS.filter { ':' in it },
        "route-address" to routeAddresses.takeIf { it.isNotEmpty() },
        "route-exclude-address" to LAN_RANGES.takeIf { lanBypass },
    )

    private data class BuiltNodes(val proxies: List<JsonObject>, val tags: List<String>, val rejected: Map<NodeId, String>)

    private fun buildNodes(nodes: List<Node>, strategy: DnsStrategy): BuiltNodes {
        val proxies = mutableListOf<JsonObject>()
        val tags = mutableListOf<String>()
        val rejected = LinkedHashMap<NodeId, String>()
        for (node in nodes.distinctBy { it.id }) {
            when (val normalized = NodeRules.normalize(node, DomainResolverDto(DNS_LOCAL, strategyName(strategy)))) {
                is NodeRules.Outcome.Ok -> try {
                    // Convert the entire chain before adding it: a rejected hop must never leave a dangling proxy.
                    val converted = (listOf(normalized.json) + normalized.hops.map { it.json }).map { MihomoProxy.convert(it, strategy) }
                    proxies += converted
                    tags += node.id.tag
                } catch (e: MihomoProxy.Unsupported) {
                    rejected[node.id] = e.reason
                }
                is NodeRules.Outcome.Rejected -> rejected[node.id] = normalized.reason
            }
        }
        if (tags.isEmpty()) throw ConfigException(listOf("no usable nodes") + rejected.map { (id, reason) -> "${id.tag}: $reason" })
        return BuiltNodes(proxies, tags, rejected)
    }

    private fun finish(config: Map<String, kotlinx.serialization.json.JsonElement>, kind: ConfigKind, built: BuiltNodes,
                       skipped: List<SkippedRule> = emptyList(), warnings: List<String> = emptyList()): GeneratedConfig {
        val json = JsonObject(config).toString()
        validate(json, kind).takeIf { it.isNotEmpty() }?.let { throw ConfigException(it) }
        return GeneratedConfig(Secret(json), built.tags, built.rejected, skipped, warnings)
    }

    private fun checkMtu(mtu: Int) {
        if (mtu !in MIN_MTU..MAX_MTU) throw ConfigException("mtu must be within $MIN_MTU..$MAX_MTU")
    }

    companion object {
        const val SELF_PACKAGE = "moe.desupon.app"
        const val TAG_PROXY = "proxy"
        const val TAG_DIRECT = "DIRECT"
        const val TAG_BLOCK = "REJECT"
        const val TAG_TUN = "tun-in"
        const val DNS_LOCAL = "local"
        const val DNS_REMOTE = "remote"
        const val DEFAULT_MTU = 1500
        const val MIN_MTU = 1280
        const val MAX_MTU = 1500

        /** Mihomo sessions may have expired while Android suspended the process. */
        fun sleepFragile(node: Node): Boolean = dialed(node).any { (type, body) -> NodeRules.isQuic(type, body) }
        fun pooled(node: Node): Boolean = dialed(node).any { (type, body) -> NodeRules.isPooled(type, body) }
        private fun dialed(node: Node): List<Pair<String, JsonObject>> {
            val source = parseObject(node.outboundJson.raw()) ?: return emptyList()
            return (listOf(source) + source.array(Node.CHAIN_KEY).filterIsInstance<JsonObject>()).mapNotNull { body ->
                body.string("type")?.let { it to body }
            }
        }
        val TUN_ADDRESS = listOf("198.19.250.1/30", "fdc8:6e1a:9d3f::1/126")
        val LAN_RANGES = listOf("10.0.0.0/8", "172.16.0.0/12", "192.168.0.0/16", "169.254.0.0/16", "fc00::/7", "fe80::/10")
        fun tierOrder(mode: NetworkMode): List<Tier> = when (mode) {
            NetworkMode.OPEN, NetworkMode.UNKNOWN -> listOf(Tier.DIRECT, Tier.RU, Tier.TURN)
            NetworkMode.WHITELIST, NetworkMode.OFFLINE -> listOf(Tier.RU, Tier.DIRECT, Tier.TURN)
        }
        internal fun strategyName(strategy: DnsStrategy): String = when (strategy) {
            DnsStrategy.PREFER_IPV4 -> "prefer_ipv4"
            DnsStrategy.IPV4_ONLY -> "ipv4_only"
        }
    }
}
