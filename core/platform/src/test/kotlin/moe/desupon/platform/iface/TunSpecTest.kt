package moe.desupon.platform.iface

import moe.desupon.platform.libbox.PackageOverrides
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.math.BigInteger
import java.net.InetAddress
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@RunWith(RobolectricTestRunner::class)
class TunSpecTest {
    private val apps = PackageOverrides(emptyList(), listOf("org.example.bank"))
    private fun config(ipv6: Boolean = true, excludes: String = "[]", includes: String = "[]", mtu: Int = 1500) = """
        {"ipv6":$ipv6,"tun":{"enable":true,"auto-route":false,"mtu":$mtu,
        "inet4-address":["198.19.250.1/30"],"inet6-address":["fdc8:6e1a:9d3f::1/126"],
        "route-address":$includes,"route-exclude-address":$excludes}}
    """.trimIndent()

    @Test
    fun androidOwnsDefaultRoutesEvenWithNativeAutoRouteDisabled() {
        val spec = MihomoTun.spec(config(), apps, sdk = 34)
        assertEquals(listOf(Prefix("0.0.0.0", 0), Prefix("::", 0)), spec.routes)
        assertEquals(listOf("198.19.250.2", "fdc8:6e1a:9d3f:0:0:0:0:2"), spec.dnsServers)
        assertEquals(listOf("org.example.bank"), spec.disallowedApps)
        assertEquals(1500, spec.mtu)
    }

    @Test
    fun ipv4OnlyHasNoIpv6AddressDnsOrRoute() {
        for (sdk in listOf(29, 34)) {
            val spec = MihomoTun.spec(config(ipv6 = false), apps, sdk)
            assertEquals(listOf(Prefix("198.19.250.1", 30)), spec.addresses)
            assertEquals(listOf("198.19.250.2"), spec.dnsServers)
            assertEquals(listOf(Prefix("0.0.0.0", 0)), spec.routes)
        }
    }

    @Test
    fun exclusionsAreSubtractedOnOlderAndroidWithoutLosingPublicRoutes() {
        val excluded = """["10.0.0.0/8","192.168.0.0/16","fc00::/7","fe80::/10"]"""
        val old = MihomoTun.spec(config(excludes = excluded), apps, sdk = 29)
        val current = MihomoTun.spec(config(excludes = excluded), apps, sdk = 34)
        assertTrue(old.excludeRoutes.isEmpty())
        assertEquals(4, current.excludeRoutes.size)
        for (ip in listOf("10.1.2.3", "192.168.2.1", "fdc8::1", "fe80::1")) {
            assertFalse(old.routes.any { contains(it, ip) }, ip)
        }
        for (ip in listOf("1.1.1.1", "192.169.2.1", "2001:4860:4860::8888", "fe00::1")) {
            assertTrue(old.routes.any { contains(it, ip) }, ip)
        }
    }

    @Test
    fun nestedExclusionsAndWholeFamilyExclusionDoNotProduceOverlappingRoutes() {
        val spec = MihomoTun.spec(config(excludes = """["10.0.0.0/8","10.1.0.0/16","::/0"]"""), apps, sdk = 30)
        assertFalse(spec.routes.any { it.isIpv6 })
        assertFalse(spec.routes.any { contains(it, "10.1.1.1") })
        assertEquals(1, spec.routes.count { contains(it, "8.8.8.8") })
    }

    @Test
    fun fixedNodeSubnetsOverrideBroaderLanExclusions() {
        val old = MihomoTun.spec(config(excludes = """["10.0.0.0/8"]""", includes = """["10.20.0.0/16"]"""), apps, sdk = 29)
        val current = MihomoTun.spec(config(excludes = """["10.0.0.0/8"]""", includes = """["10.20.0.0/16"]"""), apps, sdk = 34)
        for (spec in listOf(old, current)) {
            assertTrue(spec.routes.any { contains(it, "10.20.1.2") })
            assertFalse(spec.excludeRoutes.any { contains(it, "10.20.1.2") })
        }
        assertFalse(old.routes.any { contains(it, "10.30.1.2") })
        assertTrue(current.excludeRoutes.any { contains(it, "10.30.1.2") })
    }

    @Test
    fun ownPackageStaysAllowedInSelectedOnlyMode() {
        val spec = MihomoTun.spec(config(), PackageOverrides(listOf("moe.desupon.app"), listOf("bank")), sdk = 34)
        assertEquals(listOf("moe.desupon.app"), spec.allowedApps)
        assertTrue(spec.disallowedApps.isEmpty())
    }

    @Test
    fun invalidMtuFailsBeforeEstablishingVpn() {
        assertFailsWith<IllegalArgumentException> { MihomoTun.spec(config(mtu = 0), apps, sdk = 34) }
    }

    private fun contains(prefix: Prefix, ip: String): Boolean {
        val source = InetAddress.getByName(prefix.address).address
        val target = InetAddress.getByName(ip).address
        if (source.size != target.size) return false
        val shift = source.size * 8 - prefix.length
        return BigInteger(1, source).shiftRight(shift) == BigInteger(1, target).shiftRight(shift)
    }
}
