package moe.desupon.platform.log

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import kotlin.test.assertEquals
import kotlin.test.assertFalse

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
class CoreLogPumpTest {
    @Test
    fun pollsOnlyWhileAttachedAndEnabledAndFlushesOnDetach() = runTest {
        val pump = CoreLogPump(backgroundScope)
        val seen = mutableListOf<CoreLogEntry>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { pump.logs.collect { seen += it } }
        var reads = 0
        var pending = "[]"
        pump.attach { reads++; pending.also { pending = "[]" } }
        advanceTimeBy(1_000)
        assertEquals(0, reads, "off by default, with no native polling")

        pump.setEnabled(true)
        pending = """[{"level":3,"message":"warning password=hidden","atMs":123}]"""
        advanceTimeBy(251)
        runCurrent()
        assertEquals(1, seen.size)
        assertEquals(123L, seen.single().atMs)
        assertFalse(seen.single().message.contains("hidden"))
        pending = """[{"level":2,"message":"shutdown","atMs":456}]"""
        pump.detach()
        assertEquals(listOf(123L, 456L), seen.map { it.atMs })
        val stoppedReads = reads
        advanceTimeBy(1_000)
        assertEquals(stoppedReads, reads)

        pump.attach { reads++; "[]" }
        advanceTimeBy(251)
        assertEquals(stoppedReads + 1, reads)
        pump.setEnabled(false)
        val disabledReads = reads
        advanceTimeBy(1_000)
        assertEquals(disabledReads, reads, "turning logging off cancels polling immediately")
    }

    @Test
    fun reattachingRetiresThePreviousReader() = runTest {
        val scope = CoroutineScope(backgroundScope.coroutineContext + UnconfinedTestDispatcher(testScheduler))
        val pump = CoreLogPump(scope)
        var oldReads = 0
        var newReads = 0
        pump.setEnabled(true)
        pump.attach { oldReads++; "[]" }
        pump.attach { newReads++; "[]" }
        val retiredReads = oldReads
        advanceTimeBy(501)
        assertEquals(retiredReads, oldReads)
        assertEquals(2, newReads)
        pump.detach()
    }
}
