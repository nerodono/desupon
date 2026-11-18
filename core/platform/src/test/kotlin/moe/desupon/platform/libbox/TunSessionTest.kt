package moe.desupon.platform.libbox

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class TunSessionTest {
    private val calls = mutableListOf<String>()
    private var failValidation = false
    private var failOpen = false
    private var failStart = false
    private var failStop = false

    private val session = TunSession(
        validate = { calls += "validate"; check(!failValidation) },
        open = { _, _ -> calls += "open"; check(!failOpen); 42 },
        start = { _, fd -> calls += "start:$fd"; check(!failStart) },
        stopCore = { calls += "stop"; check(!failStop) },
        closeTun = { calls += "close" },
    )

    @Test
    fun invalidConfigLeavesTheRunningTunnelIntact() {
        failValidation = true
        assertFailsWith<IllegalStateException> { session.reload("invalid", PackageOverrides(emptyList(), emptyList())) }
        assertEquals(listOf("validate"), calls)
    }

    @Test
    fun failureToEstablishReplacementLeavesThePreviousDescriptorOwned() {
        failOpen = true
        assertFailsWith<IllegalStateException> { session.reload("{}", PackageOverrides(emptyList(), emptyList())) }
        assertEquals(listOf("validate", "open"), calls)
    }

    @Test
    fun failedNativeStartReleasesBothNativeAndAndroidOwnership() {
        failStart = true
        failStop = true
        assertFailsWith<IllegalStateException> { session.reload("{}", PackageOverrides(emptyList(), emptyList())) }
        assertEquals(listOf("validate", "open", "start:42", "stop", "close"), calls)
    }

    @Test
    fun shutdownClosesAndroidEvenWhenNativeStopFails() {
        failStop = true
        assertFailsWith<IllegalStateException> { session.stop() }
        assertEquals(listOf("stop", "close"), calls)
    }
}
