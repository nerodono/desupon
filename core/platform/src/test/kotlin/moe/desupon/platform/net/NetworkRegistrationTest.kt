package moe.desupon.platform.net

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class NetworkRegistrationTest {
    private var current = "wifi"
    private val registered = mutableListOf<(String) -> Unit>()
    private val removed = mutableListOf<(String) -> Unit>()
    private val registration = NetworkRegistration(
        current = { current },
        add = { listener -> registered += listener; listener("stale registration snapshot") },
        remove = { listener -> registered -= listener; removed += listener },
    )

    @Test
    fun queuedEventsCannotRestoreAnOlderNetworkOrTouchAClosedSession() {
        val seen = mutableListOf<String>()
        registration.start(seen::add)
        val queued = registered.single()
        current = "mobile"
        queued("wifi")
        assertEquals(listOf("wifi", "mobile"), seen)

        registration.close()
        queued("mobile")
        assertEquals(listOf("wifi", "mobile"), seen)
        assertTrue(registered.isEmpty())
    }

    @Test
    fun restartingMonitorFencesCallbacksFromThePreviousEngine() {
        val first = mutableListOf<String>()
        val second = mutableListOf<String>()
        registration.start(first::add)
        val stale = registered.single()
        current = "mobile"
        registration.start(second::add)
        stale("wifi")
        assertEquals(listOf("wifi"), first)
        assertEquals(listOf("mobile"), second)
        assertEquals(1, registered.size)
        assertEquals(listOf(stale), removed)
    }

    @Test
    fun failedInitialDeliveryUnregistersTheCallback() {
        runCatching { registration.start { error("stopped service") } }
        assertTrue(registered.isEmpty())
        assertEquals(1, removed.size)
        // The observer may already have queued the removed callback.
        removed.single()("wifi")
    }

    @Test
    fun networkChangeIsAppliedAfterAnInFlightVpnEstablishment() {
        val seen = mutableListOf<String>()
        registration.start { seen += "update:$it" }
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val delivered = CountDownLatch(1)
        val establishing = thread {
            registration.withCurrent { network ->
                entered.countDown()
                release.await(5, TimeUnit.SECONDS)
                seen += "establish:$network"
            }
        }
        assertTrue(entered.await(5, TimeUnit.SECONDS))
        current = "mobile"
        val forward = registered.single()
        val changing = thread { forward("mobile"); delivered.countDown() }
        try {
            assertFalse(delivered.await(100, TimeUnit.MILLISECONDS), "the callback must not be overwritten by establish")
        } finally {
            release.countDown()
            establishing.join(5_000)
            changing.join(5_000)
        }
        assertEquals(listOf("update:wifi", "establish:wifi", "update:mobile"), seen)
    }
}
