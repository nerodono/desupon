package moe.desupon.platform.iface

import android.os.Build
import moe.desupon.platform.libbox.PackageOverrides
import org.json.JSONArray
import org.json.JSONObject
import java.math.BigInteger
import java.net.InetAddress

/** Android owns routes and DNS; Mihomo only receives the established TUN descriptor. */
internal object MihomoTun {
    fun spec(configJson: String, apps: PackageOverrides, sdk: Int = Build.VERSION.SDK_INT): TunSpec {
        val config = JSONObject(configJson)
        val tun = config.getJSONObject("tun")
        require(tun.getBoolean("enable")) { "tun: interface must be enabled" }
        val v4 = tun.optJSONArray("inet4-address").prefixes()
        val v6 = if (config.optBoolean("ipv6", true)) tun.optJSONArray("inet6-address").prefixes() else emptyList()
        require(v4.isNotEmpty()) { "tun: IPv4 address is required" }
        val includes = tun.optJSONArray("route-address").prefixes()
        val excludes = tun.optJSONArray("route-exclude-address").prefixes().flatMap { subtract(it, includes) }
        val roots = listOf(Prefix("0.0.0.0", 0)) + if (v6.isNotEmpty()) listOf(Prefix("::", 0)) else emptyList()
        val dns = v4.map(::nextAddress) + v6.map(::nextAddress)
        val mtu = tun.getInt("mtu")
        require(mtu in 1280..1500) { "tun: invalid mtu" }
        return TunSpec(
            mtu = mtu,
            addresses = v4 + v6,
            dnsServers = dns,
            routes = if (sdk >= 33) roots + includes else roots.flatMap { subtract(it, excludes) } + includes,
            excludeRoutes = if (sdk >= 33) excludes else emptyList(),
            allowedApps = apps.include,
            disallowedApps = if (apps.include.isEmpty()) apps.exclude else emptyList(),
        )
    }

    private fun JSONArray?.prefixes(): List<Prefix> = if (this == null) emptyList() else (0 until length()).map { index ->
        val parts = getString(index).split('/')
        require(parts.size == 2) { "tun: invalid address prefix" }
        val address = InetAddress.getByName(parts[0])
        val length = parts[1].toInt()
        require(length in 0..address.address.size * 8) { "tun: invalid prefix length" }
        Prefix(parts[0], length)
    }

    private fun nextAddress(prefix: Prefix): String {
        val bytes = InetAddress.getByName(prefix.address).address
        require(prefix.length < bytes.size * 8) { "tun: DNS needs a peer address" }
        return address(BigInteger(1, bytes) + BigInteger.ONE, bytes.size)
    }

    /** CIDR subtraction for Android 10–12, whose VPN builder has no excludeRoute. */
    private fun subtract(root: Prefix, excludes: List<Prefix>): List<Prefix> {
        val size = if (root.isIpv6) 16 else 4
        val bits = size * 8
        val base = BigInteger(1, InetAddress.getByName(root.address).address)
        val relevant = excludes.filter { it.isIpv6 == root.isIpv6 }.map {
            val start = BigInteger(1, InetAddress.getByName(it.address).address).shiftRight(bits - it.length).shiftLeft(bits - it.length)
            start to it.length
        }
        fun visit(start: BigInteger, prefix: Int): List<Prefix> {
            val end = start + BigInteger.ONE.shiftLeft(bits - prefix) - BigInteger.ONE
            val overlaps = relevant.filter { (value, len) -> value <= end && value + BigInteger.ONE.shiftLeft(bits - len) > start }
            if (overlaps.isEmpty()) return listOf(Prefix(address(start, size), prefix))
            if (overlaps.any { (value, len) -> len <= prefix && value <= start }) return emptyList()
            val child = prefix + 1
            return visit(start, child) + visit(start + BigInteger.ONE.shiftLeft(bits - child), child)
        }
        return visit(base, root.length)
    }

    private fun address(value: BigInteger, size: Int): String {
        val raw = value.toByteArray()
        val result = ByteArray(size)
        val count = minOf(raw.size, size)
        raw.copyInto(result, size - count, raw.size - count)
        return InetAddress.getByAddress(result).hostAddress!!
    }
}
