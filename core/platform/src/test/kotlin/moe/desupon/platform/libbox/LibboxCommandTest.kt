package moe.desupon.platform.libbox

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import moe.desupon.model.routing.AppSplit
import moe.desupon.platform.log.CoreException
import moe.desupon.platform.log.CoreLogEntry
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class LibboxCommandTest {
    private class FakeGateway : CoreGateway {
        val calls: MutableList<String> = CopyOnWriteArrayList()
        var connectGate = CountDownLatch(0)
        var failReload = false

        override fun onAttachChanged(listener: (Boolean) -> Unit) = listener(true)

        override fun startOrReload(configJson: String, overrides: PackageOverrides) {
            calls += "reload"
            if (failReload) error("core refused")
        }

        override fun select(group: String, tag: String) {
            calls += "select:$group/$tag"
        }

        override fun closeConnections() {
            calls += "closeConnections"
        }

        override fun resetNetwork() {
            calls += "resetNetwork"
        }

        override fun resetOutbound(tag: String) {
            calls += "resetOutbound:$tag"
        }

        override fun closeService() {
            calls += "closeService"
        }

        val handlers: MutableList<CoreClientHandler> = CopyOnWriteArrayList()

        override fun newClient(handler: CoreClientHandler): CoreClient {
            handlers += handler
            return object : CoreClient {
                override fun connect() {
                    calls += "connect"
                    connectGate.await(5, TimeUnit.SECONDS)
                    calls += "connected"
                }

                override fun disconnect() {
                    calls += "disconnect"
                }
            }
        }

        fun streamCalls() = calls.toList()
    }

    private val core = FakeGateway()
    private val readers = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)

    @AfterTest
    fun closeReaders() = readers.cancel()

    private fun command(dialWaitMs: Long = 3_000, observe: Boolean = true) =
        LibboxCommand(core, "moe.desupon.app", Dispatchers.IO, dialWaitMs).also { cmd ->
            if (observe) readers.launch(start = CoroutineStart.UNDISPATCHED) { cmd.status.collect {} }
        }

    private suspend fun awaitCall(call: String, count: Int = 1) {
        kotlinx.coroutines.withTimeout(5_000) {
            while (core.calls.count { it == call } < count) delay(10)
        }
    }

    @Test
    fun noNativePollingWithoutReadersAndControlStillWorks() = runBlocking<Unit> {
        val cmd = command(observe = false)
        cmd.reload("{}", AppSplit())
        cmd.select("proxy", "node")
        assertEquals(0, core.handlers.size)
        assertTrue("select:proxy/node" in core.calls)
        cmd.stop()
    }

    @Test
    fun readersShareStreamsAndLastReaderStopsNativePolling() = runBlocking<Unit> {
        val cmd = command(observe = false)
        cmd.reload("{}", AppSplit())
        val status = readers.launch { cmd.status.collect {} }
        awaitCall("connected")
        val connections = readers.launch { cmd.connections.collect {} }
        val groups = readers.launch { cmd.groups.collect {} }
        assertEquals(1, core.handlers.size)
        status.cancel()
        connections.cancel()
        assertFalse("disconnect" in core.calls)
        val stale = core.handlers.last()
        groups.cancel()
        awaitCall("disconnect")
        stale.disconnected()
        delay(600)
        assertEquals(1, core.handlers.size, "a suspended stream must not redial")

        val resumed = readers.launch { cmd.connections.collect {} }
        awaitCall("connected", 2)
        assertEquals(2, core.handlers.size, "screen on opens a fresh stream and snapshot")
        cmd.stop()
        awaitCall("disconnect", 2)
        resumed.cancel()
    }

    @Test
    fun readersCannotReopenStoppedCoreButResumeAfterReload() = runBlocking<Unit> {
        val cmd = command(observe = false)
        cmd.reload("{}", AppSplit())
        val status = readers.launch { cmd.status.collect {} }
        awaitCall("connected")
        cmd.stop()
        awaitCall("disconnect")
        val connections = readers.launch { cmd.connections.collect {} }
        assertEquals(1, core.handlers.size)
        cmd.reload("{}", AppSplit())
        assertEquals(2, core.handlers.size)
        status.cancel()
        connections.cancel()
        awaitCall("disconnect", 2)
        cmd.reload("{}", AppSplit())
        assertEquals(2, core.handlers.size, "reload without readers leaves polling stopped")
        cmd.stop()
    }

    @Test
    fun aDialFinishingAfterTheLastReaderLeavesIsDisconnectedAgain() = runBlocking<Unit> {
        core.connectGate = CountDownLatch(1)
        val cmd = command(observe = false)
        cmd.reload("{}", AppSplit())
        val status = readers.launch { cmd.status.collect {} }
        awaitCall("connect")
        status.cancel()
        awaitCall("disconnect")
        core.connectGate.countDown()
        awaitCall("connected")
        awaitCall("disconnect", 2)
        assertEquals(1, core.handlers.size, "retiring a blocked dial must not redial")
        cmd.stop()
    }

    @Test
    fun reloadReturnsOnlyOnceTheClientDialed() = runBlocking<Unit> {
        core.connectGate = CountDownLatch(1)
        val cmd = command()
        val reload = async { cmd.reload("{}", AppSplit()) }
        delay(200)
        assertFalse(reload.isCompleted, "reload returned before the client dialed")
        core.connectGate.countDown()
        reload.await()
        assertEquals(listOf("reload", "connect", "connected"), core.streamCalls())
    }

    @Test
    fun reloadRestartsOnlyObservedSnapshots() = runBlocking<Unit> {
        val cmd = command()
        cmd.reload("{}", AppSplit())
        cmd.reload("{}", AppSplit())
        cmd.stop()
        awaitCall("disconnect", 2)
        assertEquals(2, core.handlers.size, "one snapshot client per reload")
        val counts = core.streamCalls().groupingBy { it }.eachCount()
        assertEquals(mapOf("reload" to 2, "connect" to 2, "connected" to 2, "disconnect" to 2, "closeService" to 1), counts)
    }

    @Test
    fun logObserversNeverOpenSamplersAcrossReloadAndStop() = runBlocking<Unit> {
        val cmd = command(observe = false)
        val seen = CopyOnWriteArrayList<CoreLogEntry>()
        val collector = readers.launch(start = CoroutineStart.UNDISPATCHED) { cmd.logs.collect { seen += it } }
        cmd.reload("{}", AppSplit())
        cmd.reload("{}", AppSplit())
        cmd.stop()
        delay(100)
        assertTrue(core.handlers.isEmpty(), "a logs observer must not create a native sampler")
        assertEquals(listOf("reload", "reload", "closeService"), core.calls.toList())
        assertTrue(seen.isEmpty())
        assertTrue(cmd.logs.replayCache.isEmpty())
        collector.cancel()
    }

    @Test
    fun snapshotRecoveryDoesNotPublishLogsAndRetiredCallbacksStayInactive() = runBlocking<Unit> {
        val cmd = command()
        val seen = CopyOnWriteArrayList<CoreLogEntry>()
        val collector = readers.launch(start = CoroutineStart.UNDISPATCHED) { cmd.logs.collect { seen += it } }
        cmd.reload("{}", AppSplit())
        val first = core.handlers.single()
        first.disconnected()
        awaitCall("connected", 2)
        first.disconnected()
        delay(600)
        assertEquals(2, core.handlers.size, "a retired sampler must not restart")
        assertTrue(seen.isEmpty(), "native sampler recovery must not produce log entries")
        collector.cancel()
        cmd.stop()
    }

    @Test
    fun reloadGivesUpWaitingForASlowDial() = runBlocking<Unit> {
        core.connectGate = CountDownLatch(1)
        val cmd = command(dialWaitMs = 100)
        cmd.reload("{}", AppSplit())
        assertFalse("connected" in core.calls)
        core.connectGate.countDown()
    }

    @Test
    fun controlCallsGoToTheServerWhileTheClientReconnects() = runBlocking<Unit> {
        core.connectGate = CountDownLatch(1)
        val cmd = command(dialWaitMs = 50)
        cmd.reload("{}", AppSplit())
        cmd.select("proxy", "n-0000000000000001")
        cmd.closeConnections()
        cmd.resetNetwork()
        cmd.resetOutbound("n-0000000000000001")
        assertFalse("connected" in core.calls, "control calls waited for the client")
        assertTrue("select:proxy/n-0000000000000001" in core.calls)
        assertTrue("closeConnections" in core.calls)
        assertTrue("resetNetwork" in core.calls)
        assertTrue("resetOutbound:n-0000000000000001" in core.calls)
        core.connectGate.countDown()
    }

    @Test
    fun failedResetThrowsCoreException() = runBlocking<Unit> {
        val failing = object : CoreGateway by core {
            override fun resetNetwork(): Unit = error("core: service not started")
        }
        val cmd = LibboxCommand(failing, "moe.desupon.app", Dispatchers.IO)
        assertFailsWith<CoreException> { cmd.resetNetwork() }
    }

    @Test
    fun failedReloadThrowsCoreExceptionAndDialsNothing() = runBlocking<Unit> {
        core.failReload = true
        val cmd = command()
        assertFailsWith<CoreException> { cmd.reload("{}", AppSplit()) }
        assertEquals(listOf("reload"), core.calls.toList())
    }

    @Test
    fun stopDisconnectsTheClientAndClosesTheService() = runBlocking<Unit> {
        val cmd = command()
        cmd.reload("{}", AppSplit())
        cmd.stop()
        delay(100)
        assertTrue(core.calls.containsAll(listOf("closeService", "disconnect")))
    }
}
