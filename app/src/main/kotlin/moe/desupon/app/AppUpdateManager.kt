package moe.desupon.app

import android.content.Context
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

internal sealed interface AppUpdateState {
    data object Idle : AppUpdateState
    data object Checking : AppUpdateState
    data object UpToDate : AppUpdateState
    data object CheckFailed : AppUpdateState
    data class Available(val release: AppRelease, val downloadFailed: Boolean = false) : AppUpdateState
    data class Downloading(val release: AppRelease, val downloadedBytes: Long, val totalBytes: Long) : AppUpdateState
}

internal fun interface UpdateClock {
    fun nowMs(): Long
}

internal interface LastUpdateCheck {
    var atMs: Long?
}

internal class SharedPreferencesLastUpdateCheck(context: Context) : LastUpdateCheck {
    private val preferences = context.getSharedPreferences("app_updates", Context.MODE_PRIVATE)

    override var atMs: Long?
        get() = preferences.getLong(KEY, 0).takeUnless { it == 0L }
        set(value) = preferences.edit().putLong(KEY, value ?: 0).apply()

    private companion object {
        const val KEY = "last_check"
    }
}

internal object UpdateSchedule {
    const val INTERVAL_MS = 24L * 60 * 60 * 1000

    fun isDue(lastCheckMs: Long?, nowMs: Long): Boolean =
        lastCheckMs == null || nowMs < lastCheckMs || nowMs - lastCheckMs >= INTERVAL_MS
}

internal class AppUpdateManager(
    val currentVersion: String,
    private val abi: String,
    private val releases: AppReleaseSource,
    private val downloader: ApkDownloader,
    private val lastCheck: LastUpdateCheck,
    private val scope: CoroutineScope,
    private val clock: UpdateClock,
) : DefaultLifecycleObserver {
    private val mutableState = MutableStateFlow<AppUpdateState>(AppUpdateState.Idle)
    val state: StateFlow<AppUpdateState> = mutableState.asStateFlow()
    private var checkJob: Job? = null
    private var downloadJob: Job? = null

    override fun onStart(owner: LifecycleOwner) = check(manual = false)

    fun checkNow() = check(manual = true)

    private fun check(manual: Boolean) {
        if (checkJob?.isActive == true || downloadJob?.isActive == true) return
        val now = clock.nowMs()
        if (!manual && !UpdateSchedule.isDue(lastCheck.atMs, now)) return
        lastCheck.atMs = now
        mutableState.value = AppUpdateState.Checking
        checkJob = scope.launch {
            val result = try {
                releases.latest(abi)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                null
            }
            mutableState.value = when {
                result != null && ReleaseVersion.isNewer(result.version, currentVersion) -> AppUpdateState.Available(result)
                result != null && manual -> AppUpdateState.UpToDate
                manual -> AppUpdateState.CheckFailed
                else -> AppUpdateState.Idle
            }
        }
    }

    fun download(release: AppRelease) {
        if (downloadJob?.isActive == true) return
        mutableState.value = AppUpdateState.Downloading(release, 0, release.size)
        downloadJob = scope.launch {
            try {
                downloader.download(release) { downloaded, total ->
                    mutableState.value = AppUpdateState.Downloading(release, downloaded, total)
                }
                mutableState.value = AppUpdateState.Idle
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                mutableState.value = AppUpdateState.Available(release, downloadFailed = true)
            }
        }
    }

    fun dismiss() {
        downloadJob?.cancel()
        downloadJob = null
        mutableState.value = AppUpdateState.Idle
    }
}
