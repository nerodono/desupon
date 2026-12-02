package moe.desupon.parser

import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import moe.desupon.model.node.Capability
import moe.desupon.model.node.Protocol
import moe.desupon.model.subscription.SubId
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertContains
import kotlin.test.assertTrue

class OpenVpnFormatTest {
    private val profile = """
        client
        dev tun
        proto udp
        remote vpn.corp.example 1194
        remote backup.corp.example 1195 tcp-client
        resolv-retry infinite
        nobind
        persist-key
        persist-tun
        remote-cert-tls server
        cipher AES-256-GCM
        auth SHA256
        auth-user-pass
        <ca>
        -----BEGIN CERTIFICATE-----
        AA==
        -----END CERTIFICATE-----
        </ca>
        <auth-user-pass>
        user
        secret
        </auth-user-pass>
    """.trimIndent()

    @Test
    fun importsInlineAuthenticationAndRoundTripsSavedOutbounds() {
        val parsed = SubscriptionParser.parse(profile.toByteArray(), SubId(1))
        assertEquals(BodyFormat.OVPN, parsed.format)
        assertEquals(2, parsed.nodes.size)
        val node = parsed.nodes.first()
        assertEquals(Protocol.OPENVPN, node.protocol)
        assertEquals(Capability.SUPPORTED, node.capability)
        val outbound = kotlinx.serialization.json.Json.parseToJsonElement(node.outboundJson.raw()).jsonObject
        assertEquals("vpn.corp.example", outbound.getValue("server").jsonPrimitive.content)
        assertEquals("udp", outbound.getValue("proto").jsonPrimitive.content)
        assertEquals("user", outbound.getValue("username").jsonPrimitive.content)
        assertEquals(30, outbound.getValue("handshake-timeout").jsonPrimitive.content.toInt())
        assertEquals("tcp", kotlinx.serialization.json.Json.parseToJsonElement(parsed.nodes[1].outboundJson.raw()).jsonObject.getValue("proto").jsonPrimitive.content)

        val source = ConfigParser.outboundText(node)
        val reread = ConfigParser.read(source, SubId(2))
        assertEquals(node.id, reread.nodes.single().id)
        assertEquals(Capability.SUPPORTED, reread.nodes.single().capability)
    }

    @Test
    fun unsupportedDataChannelOptionsAreReportedWithoutDroppingTheProfile() {
        val parsed = SubscriptionParser.parse((profile + "\nfragment 1300\nmssfix 1200").toByteArray(), SubId(1))
        assertEquals(2, parsed.nodes.size)
        assertTrue(parsed.nodes.all { it.capability == Capability.UNSUPPORTED })
        assertContains(parsed.unsupportedReasons.getValue(parsed.nodes.first().id), "fragment")
    }
}
