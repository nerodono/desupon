@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package moe.desupon.app

import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

class AppUpdateManagerTest {
    private val release = AppRelease("0.2.0", "https://github.com/release", "https://github.com/update.apk", 100, null)
    private val owner = object : LifecycleOwner {
        override val lifecycle: Lifecycle get() = error("unused")
    }

    private inner class Check(var value: Long? = null) : LastUpdateCheck {
        override var atMs: Long?
            get() = value
            set(value) {
                this.value = value
            }
    }

    @Test
    fun `automatic checks run on foreground at most once per day`() = runTest {
        var now = 1_000_000L
        var calls = 0
        val lastCheck = Check()
        val manager = AppUpdateManager(
            currentVersion = "0.1.0",
            abi = "arm64-v8a",
            releases = { calls++; release },
            downloader = { _, _ -> },
            lastCheck = lastCheck,
            scope = backgroundScope,
            clock = { now },
        )

        manager.onStart(owner)
        runCurrent()
        assertEquals(1, calls)
        assertEquals(now, lastCheck.atMs)
        assertEquals(AppUpdateState.Available(release), manager.state.value)

        manager.dismiss()
        now += UpdateSchedule.INTERVAL_MS - 1
        manager.onStart(owner)
        runCurrent()
        assertEquals(1, calls)

        now += 1
        manager.onStart(owner)
        runCurrent()
        assertEquals(2, calls)
        assertEquals(AppUpdateState.Available(release), manager.state.value)
    }

    @Test
    fun `manual checks ignore the daily limit and report outcomes`() = runTest {
        var result: AppRelease? = null
        val manager = AppUpdateManager(
            currentVersion = "0.1.0",
            abi = "arm64-v8a",
            releases = { result },
            downloader = { _, _ -> },
            lastCheck = Check(Long.MAX_VALUE),
            scope = backgroundScope,
            clock = { 0 },
        )

        manager.checkNow()
        runCurrent()
        assertIs<AppUpdateState.CheckFailed>(manager.state.value)

        result = AppRelease("0.1.0", "https://github.com/release", "https://github.com/update.apk", 100, null)
        manager.checkNow()
        runCurrent()
        assertIs<AppUpdateState.UpToDate>(manager.state.value)
    }

    @Test
    fun `automatic network failures stay silent`() = runTest {
        val manager = AppUpdateManager(
            currentVersion = "0.1.0",
            abi = "arm64-v8a",
            releases = { throw java.io.IOException("offline") },
            downloader = { _, _ -> },
            lastCheck = Check(),
            scope = backgroundScope,
            clock = { 1 },
        )

        manager.onStart(owner)
        runCurrent()
        assertIs<AppUpdateState.Idle>(manager.state.value)
    }

    @Test
    fun `dismissing a download cancels it`() = runTest {
        var cancelled = false
        val manager = AppUpdateManager(
            currentVersion = "0.1.0",
            abi = "arm64-v8a",
            releases = { release },
            downloader = { _, _ ->
                try {
                    awaitCancellation()
                } catch (e: CancellationException) {
                    cancelled = true
                    throw e
                }
            },
            lastCheck = Check(),
            scope = backgroundScope,
            clock = { 1 },
        )

        manager.download(release)
        runCurrent()
        assertIs<AppUpdateState.Downloading>(manager.state.value)
        manager.dismiss()
        runCurrent()
        assertEquals(true, cancelled)
        assertIs<AppUpdateState.Idle>(manager.state.value)
    }
}
