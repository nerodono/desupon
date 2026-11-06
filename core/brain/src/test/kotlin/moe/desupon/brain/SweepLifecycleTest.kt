@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package moe.desupon.brain

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import moe.desupon.brain.port.BrainEvent
import moe.desupon.brain.port.ConnState
import moe.desupon.brain.probe.PoolProbes
import moe.desupon.brain.probe.ProbeRequestResult
import moe.desupon.model.network.NetworkMemory
import moe.desupon.model.network.NetworkMode
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SweepLifecycleTest {
    @Test
    fun `network replacement interrupts an initial sweep before any nodes have passed`() = runTest {
        val nodes = (1..48).map { Nodes.ss("n$it") }
        val h = Harness(this, nodes, config = BrainConfig(poolConcurrency = 16))
        h.memory.map[WIFI] = NetworkMemory(WIFI, NetworkMode.OPEN, nodes.first().id, WALL_BASE)
        val gate = CompletableDeferred<Unit>()
        h.prober.poolGate = gate
        val connecting = async { h.connectOn(WIFI) }
        runCurrent()
        assertEquals(1, h.prober.poolRequests.size)

        h.brain.onEvent(netEvent(CELL))
        h.alive(*nodes.toTypedArray())
        h.prober.poolGate = null
        gate.complete(Unit)
        runCurrent()

        assertTrue(connecting.isCompleted)
        connecting.await()
        assertEquals(1, h.prober.poolRequests.count { it.network == netEvent(WIFI).network }, "a stale initial sweep must not start another batch")
        assertTrue(h.prober.poolRequests.any { it.network == netEvent(CELL).network })
        assertTrue(h.stats.forNetwork(WIFI).isEmpty(), "the interrupted native batch must not record results under the old network")
        assertIs<FakeLibbox.Call.Select>(h.libbox.calls.last())
        assertEquals(2, h.libbox.reloads.size, "a placeholder on the new network must replace the old loaded-plan bookkeeping")
        assertIs<ConnState.Connected>(h.brain.state.value)
    }

    @Test
    fun `network replacement interrupts a rescue sweep without ending the session`() = runTest {
        val nodes = (1..48).map { Nodes.ss("n$it") }
        val h = Harness(this, nodes, config = BrainConfig(poolConcurrency = 16))
        h.alive(*nodes.toTypedArray())
        h.connectOn(WIFI)
        runCurrent()
        h.kill(*nodes.toTypedArray())
        val gate = CompletableDeferred<Unit>()
        h.prober.poolGate = gate
        h.brain.onEvent(BrainEvent.Tick)
        runCurrent()
        advanceTimeBy(BrainConfig().confirmDelayMs)
        runCurrent()
        val oldRequests = h.prober.poolRequests.size
        assertTrue(h.activity.probing.value.isNotEmpty(), "rescue is waiting for its first batch")

        h.brain.onEvent(netEvent(CELL))
        h.alive(*nodes.toTypedArray())
        h.prober.poolGate = null
        gate.complete(Unit)
        runCurrent()

        assertEquals(oldRequests, h.prober.poolRequests.size, "the replacement network recovers via loaded nodes, without finishing the old sweep")
        assertIs<ConnState.Connected>(h.brain.state.value)
        assertTrue(CELL in h.memory.map)
    }

    @Test
    fun `initial network loss waits without more probes then connects when a network returns`() = runTest {
        val node = Nodes.ss("node")
        val h = Harness(this, listOf(node))
        val gate = CompletableDeferred<Unit>()
        h.prober.poolGate = gate
        val connecting = async { h.connectOn(WIFI) }
        runCurrent()
        h.brain.onEvent(BrainEvent.NetworkLost)
        gate.complete(Unit)
        runCurrent()

        assertTrue(!connecting.isCompleted)
        assertTrue(h.activity.probing.value.isEmpty())
        val requests = h.prober.poolRequests.size
        advanceTimeBy(BrainConfig().retryMaxMs)
        runCurrent()
        assertEquals(requests, h.prober.poolRequests.size)

        h.prober.poolGate = null
        h.alive(node)
        h.brain.onEvent(netEvent(CELL))
        runCurrent()

        assertTrue(connecting.isCompleted)
        connecting.await()
        assertIs<ConnState.Connected>(h.brain.state.value)
    }

    @Test
    fun `disconnect completes a UI request while its sweep is waiting`() = runTest {
        val node = Nodes.ss("node")
        val h = Harness(this, listOf(node))
        h.alive(node)
        h.connectOn(WIFI)
        runCurrent()
        h.prober.poolGate = CompletableDeferred()
        val requested = async { h.brain.probeSetPool() }
        runCurrent()
        assertTrue(h.activity.probing.value.isNotEmpty())

        h.brain.disconnect()
        runCurrent()

        assertTrue(requested.isCompleted)
        assertNull(requested.await())
        assertTrue(h.activity.probing.value.isEmpty())
        assertEquals(ConnState.Idle, h.brain.state.value)
    }

    @Test
    fun `a connect sweep stops starting batches on a network that was replaced`() = runTest {
        val nodes = (1..48).map { Nodes.ss("n$it") }
        val h = Harness(this, nodes, config = BrainConfig(poolConcurrency = 16))
        h.alive(*nodes.toTypedArray())
        val gate = CompletableDeferred<Unit>()
        h.prober.tagGate = nodes[20].tag to gate
        h.connectOn(WIFI)
        runCurrent()
        assertIs<ConnState.Connected>(h.brain.state.value)
        assertEquals(2, h.prober.poolRequests.size, "one completed batch and one waiting in the background")

        h.brain.onEvent(netEvent(CELL))
        runCurrent()
        val requestsAtChange = h.prober.poolRequests.size
        gate.complete(Unit)
        runCurrent()

        assertEquals(requestsAtChange, h.prober.poolRequests.size, "the old sweep must not start its third batch after the network changes")
        assertNull(h.activity.lastFullAtMs, "an interrupted sweep is not a completed full scan")
        assertIs<ConnState.Connected>(h.brain.state.value)
    }

    @Test
    fun `losing the network finishes an interrupted UI sweep and permits a new request`() = runTest {
        val nodes = (1..48).map { Nodes.ss("n$it") }
        val h = Harness(this, nodes, config = BrainConfig(poolConcurrency = 16))
        h.alive(*nodes.toTypedArray())
        h.connectOn(WIFI)
        runCurrent()
        val lastFull = h.activity.lastFullAtMs
        advanceTimeBy(PoolProbes.WIFI_FULL_INTERVAL_MS)
        var offTunnel = 0
        val probes = PoolProbes(
            { offTunnel++; ProbeRequestResult.Done(0) }, h.activity, h.clock, backgroundScope,
        )
        probes.attach(h.brain)
        val gate = CompletableDeferred<Unit>()
        h.prober.poolGate = gate
        val requested = async { probes.request() }
        runCurrent()
        assertTrue(h.activity.probing.value.isNotEmpty())

        h.brain.onEvent(BrainEvent.NetworkLost)
        runCurrent()

        assertTrue(requested.isCompleted, "the canceled sweep must release the UI request")
        assertEquals(ProbeRequestResult.NoNetwork, requested.await())
        assertEquals(0, offTunnel, "a canceled brain scan must not fall back to a new off-tunnel scan")
        assertTrue(h.activity.probing.value.isEmpty())
        assertEquals(lastFull, h.activity.lastFullAtMs)
        assertEquals(ProbeRequestResult.NoNetwork, probes.request(), "new requests while offline must not start probes")

        h.prober.poolGate = null
        gate.complete(Unit)
        h.brain.onEvent(netEvent(CELL))
        runCurrent()

        assertEquals(ProbeRequestResult.Done(nodes.size), probes.request())
        assertEquals(0, offTunnel)
        assertEquals(testScheduler.currentTime, h.activity.lastFullAtMs)
    }

    @Test
    fun `queued sweep completion is stale after disconnect and return to the same network`() = runTest {
        val nodes = listOf(Nodes.ss("a"), Nodes.ss("b"))
        val h = Harness(this, nodes)
        h.alive(*nodes.toTypedArray())
        h.connectOn(WIFI)
        runCurrent()
        val lastFull = h.activity.lastFullAtMs
        advanceTimeBy(PoolProbes.WIFI_FULL_INTERVAL_MS)
        val poolGate = CompletableDeferred<Unit>()
        h.prober.poolGate = poolGate
        val requested = async { h.brain.probeSetPool() }
        runCurrent()

        val liveGate = CompletableDeferred<Unit>()
        h.prober.liveGate = liveGate
        h.brain.onEvent(BrainEvent.Tick)
        runCurrent()
        h.brain.onEvent(BrainEvent.NetworkLost)
        runCurrent()
        h.brain.onEvent(netEvent(WIFI))
        runCurrent()
        poolGate.complete(Unit)
        runCurrent()
        assertTrue(h.activity.probing.value.isEmpty(), "the producer finished before the queued network events were handled")

        h.prober.liveGate = null
        liveGate.complete(Unit)
        runCurrent()

        assertEquals(ProbeRequestResult.NoNetwork, requested.await())
        assertEquals(lastFull, h.activity.lastFullAtMs, "a completion from the previous network epoch must not refresh the full-scan timestamp")
        assertIs<ConnState.Connected>(h.brain.state.value)
    }
}
