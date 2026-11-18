/*
 * Portions Copyright (C) 2022 by nekohasekai <contact-sagernet@sekai.icu>
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program. If not, see <http://www.gnu.org/licenses/>.
 */

package moe.desupon.platform.iface

import android.content.Context
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.IpPrefix
import android.net.Network
import android.net.VpnService
import android.os.Build
import android.os.ParcelFileDescriptor
import android.os.Process
import android.system.OsConstants
import androidx.annotation.RequiresApi
import moe.desupon.core.bridge.Protector
import moe.desupon.core.bridge.OwnerResolver
import moe.desupon.platform.libbox.PackageOverrides
import moe.desupon.platform.net.NetworkObserver
import moe.desupon.platform.net.NetworkRegistration
import moe.desupon.platform.net.UnderlyingNetwork
import moe.desupon.platform.net.bindNativeSocket
import java.net.InetAddress
import java.net.InetSocketAddress

/** Owns Android's VPN interface and protects Mihomo's sockets from entering it. */
class CorePlatform(
    context: Context,
    private val host: VpnHost,
    private val observer: NetworkObserver,
) : Protector, OwnerResolver {
    private val app = context.applicationContext
    private val connectivity = app.getSystemService(ConnectivityManager::class.java)
    private val tunLock = Any()
    private var tun: ParcelFileDescriptor? = null
    private val monitor = NetworkRegistration({ observer.current.value }, observer::addListener, observer::removeListener)

    override fun protect(fd: Int): Boolean {
        if (!host.protect(fd)) return false
        return observer.current.value?.network?.bindNativeSocket(fd) ?: true
    }

    override fun findOwner(network: String, sourceIP: String, sourcePort: Int, destinationIP: String, destinationPort: Int): String {
        val protocol = when (network.lowercase()) {
            "tcp", "tcp4", "tcp6" -> OsConstants.IPPROTO_TCP
            "udp", "udp4", "udp6" -> OsConstants.IPPROTO_UDP
            else -> return ""
        }
        return runCatching {
            val uid = connectivity.getConnectionOwnerUid(
                protocol, InetSocketAddress(sourceIP, sourcePort), InetSocketAddress(destinationIP, destinationPort),
            )
            if (uid == Process.INVALID_UID) return@runCatching ""
            val names = app.packageManager.getPackagesForUid(uid).orEmpty()
            // Shared UIDs can have several package names. Preserve the app's explicit routing rule.
            names.firstOrNull { it == app.packageName } ?: names.firstOrNull().orEmpty()
        }.getOrDefault("")
    }

    /** The returned descriptor stays owned here; the Go bridge duplicates it. */
    fun openTun(configJson: String, overrides: PackageOverrides): Int {
        check(host.isVpnPrepared()) { "android: missing vpn permission" }
        val spec = MihomoTun.spec(configJson, overrides)
        val builder = host.newTunBuilder()
            .setSession(host.sessionLabel)
            .setMtu(spec.mtu)
            .setMetered(false)
        spec.applyTo(builder)
        val pfd = monitor.withCurrent { network ->
            builder.setUnderlyingNetworks(underlyingOf(network)).establish()
        } ?: error("android: the application is not prepared or is revoked")
        val previous = synchronized(tunLock) {
            val old = tun
            tun = pfd
            old
        }
        runCatching { previous?.close() }
        return pfd.fd
    }

    fun closeTun() {
        val pfd = synchronized(tunLock) {
            val old = tun
            tun = null
            old
        }
        runCatching { pfd?.close() }
    }

    fun startDefaultInterfaceMonitor(onNetwork: (UnderlyingNetwork?) -> Unit = {}) {
        monitor.start {
            host.setUnderlyingNetworks(underlyingOf(it))
            onNetwork(it)
        }
    }

    fun closeDefaultInterfaceMonitor() = monitor.close()
}

internal fun underlyingOf(network: UnderlyingNetwork?): Array<Network>? = network?.let { arrayOf(it.network) }

/** Never allowFamily: a family omitted from the spec stays blocked for tunneled apps. */
internal fun TunSpec.applyTo(builder: VpnService.Builder) {
    for (address in addresses) builder.addAddress(address.address, address.length)
    for (dns in dnsServers) builder.addDnsServer(dns)
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        for (route in routes) builder.addRoute(route.toIpPrefix())
        for (route in excludeRoutes) builder.excludeRoute(route.toIpPrefix())
    } else {
        for (route in routes) builder.addRoute(route.address, route.length)
    }
    for (pkg in allowedApps) {
        try {
            builder.addAllowedApplication(pkg)
        } catch (_: PackageManager.NameNotFoundException) {
        }
    }
    for (pkg in disallowedApps) {
        try {
            builder.addDisallowedApplication(pkg)
        } catch (_: PackageManager.NameNotFoundException) {
        }
    }
}

@RequiresApi(Build.VERSION_CODES.TIRAMISU)
private fun Prefix.toIpPrefix(): IpPrefix = IpPrefix(InetAddress.getByName(address), length)
