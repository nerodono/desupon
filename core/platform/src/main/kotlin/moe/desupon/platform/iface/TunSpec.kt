package moe.desupon.platform.iface

data class Prefix(val address: String, val length: Int) {
    val isIpv6: Boolean get() = ':' in address
}

/** What Android applies to VpnService.Builder; never an HTTP proxy, never bypassable. */
data class TunSpec(
    val mtu: Int,
    val addresses: List<Prefix>,
    val dnsServers: List<String>,
    val routes: List<Prefix>,
    val excludeRoutes: List<Prefix>,
    val allowedApps: List<String>,
    val disallowedApps: List<String>,
)
