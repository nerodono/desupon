package moe.desupon.platform.libbox

import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import kotlin.test.assertEquals
import kotlin.test.assertNull

@RunWith(RobolectricTestRunner::class)
class CoreSnapshotTest {
    @Test
    fun decodesMihomoSnapshotForSelectionAndStallDetection() {
        val snapshot = CoreSnapshot.parse(
            """{"status":{"uplinkRate":10,"downlinkRate":20,"uplinkTotal":100,"downlinkTotal":200,"connectionsIn":1,"connectionsOut":1},
            "groups":[{"tag":"proxy","type":"select","selected":"n-a","selectable":true,"items":[{"tag":"n-a","type":"vless","delayMs":23}]}],
            "connections":[{"id":"one","network":"tcp","destination":"example.org:443","domain":null,"outbound":"n-a",
            "chain":["n-a","proxy"],"uplinkTotal":100,"downlinkTotal":200,"createdAtMs":1000,"closed":false}]}""",
        )
        assertEquals(20, snapshot.status.downlinkRate)
        assertEquals("n-a", snapshot.groups.single().selected)
        assertEquals(23, snapshot.groups.single().items.single().delayMs)
        assertNull(snapshot.connections.single().domain)
        assertEquals(1, snapshot.connections.proxied().size)
        assertEquals(200, snapshot.connections.trafficByOutbound().getValue("n-a").downlinkTotal)
    }

    @Test
    fun nullNativeSlicesAndUntestedDelaysAreEmpty() {
        val snapshot = CoreSnapshot.parse("""{"status":{},"groups":null,"connections":null}""")
        assertEquals(emptyList(), snapshot.groups)
        assertEquals(emptyList(), snapshot.connections)
    }
}
