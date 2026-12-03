package moe.desupon.app

import android.content.ClipData
import android.content.Context
import android.content.Intent
import androidx.core.content.FileProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.Callback
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

internal fun interface ApkDownloader {
    suspend fun download(release: AppRelease, onProgress: (downloadedBytes: Long, totalBytes: Long) -> Unit)
}

internal class AndroidApkDownloader(
    private val context: Context,
    private val client: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .build(),
) : ApkDownloader {
    override suspend fun download(release: AppRelease, onProgress: (downloadedBytes: Long, totalBytes: Long) -> Unit) {
        val directory = File(context.cacheDir, "updates")
        directory.mkdirs()
        directory.listFiles()?.forEach(File::delete)
        val partial = File(directory, "download.part")
        val apk = File(directory, "desupon-${release.version}.apk")
        try {
            val request = Request.Builder().url(release.downloadUrl).header("User-Agent", "Desupon").build()
            client.newCall(request).await().use { response ->
                if (!response.isSuccessful) throw IOException("APK download: HTTP ${response.code}")
                save(response, release, partial, onProgress)
            }
            if (!partial.renameTo(apk)) throw IOException("Cannot move downloaded APK")
            install(apk)
        } finally {
            partial.delete()
        }
    }

    private suspend fun save(
        response: Response,
        release: AppRelease,
        target: File,
        onProgress: (downloadedBytes: Long, totalBytes: Long) -> Unit,
    ) = withContext(Dispatchers.IO) {
        val digest = MessageDigest.getInstance("SHA-256")
        var downloaded = 0L
        FileOutputStream(target).use { output ->
            response.body.byteStream().use { input ->
                val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
                while (true) {
                    currentCoroutineContext().ensureActive()
                    val count = input.read(buffer)
                    if (count < 0) break
                    output.write(buffer, 0, count)
                    digest.update(buffer, 0, count)
                    downloaded += count
                    onProgress(downloaded, release.size)
                }
            }
        }
        if (downloaded == 0L || downloaded != release.size) throw IOException("Incomplete APK download")
        val actualDigest = digest.digest().joinToString("") { "%02x".format(it) }
        if (release.sha256 != null && actualDigest != release.sha256) throw IOException("APK checksum mismatch")
    }

    private fun install(apk: File) {
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", apk)
        val intent = Intent(Intent.ACTION_VIEW)
            .setDataAndType(uri, "application/vnd.android.package-archive")
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION)
        intent.clipData = ClipData.newRawUri("Desupon update", uri)
        context.startActivity(intent)
    }
}

private suspend fun Call.await(): Response = suspendCancellableCoroutine { continuation ->
    continuation.invokeOnCancellation { cancel() }
    enqueue(
        object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                if (continuation.isActive) continuation.resumeWithException(e)
            }

            override fun onResponse(call: Call, response: Response) {
                continuation.resume(response) { _, value, _ -> value.close() }
            }
        },
    )
}
