package moe.desupon.app

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.io.IOException
import java.util.concurrent.TimeUnit

internal data class AppRelease(
    val version: String,
    val pageUrl: String,
    val downloadUrl: String,
    val size: Long,
    val sha256: String?,
)

internal fun interface AppReleaseSource {
    suspend fun latest(abi: String): AppRelease?
}

internal class GitHubReleaseSource(
    private val client: OkHttpClient = defaultClient(),
    private val userAgent: String,
) : AppReleaseSource {
    override suspend fun latest(abi: String): AppRelease? = withContext(Dispatchers.IO) {
        val request = Request.Builder()
            .url(RELEASES_URL)
            .header("Accept", "application/vnd.github+json")
            .header("User-Agent", userAgent)
            .build()
        client.newCall(request).execute().use { response ->
            if (!response.isSuccessful) throw IOException("GitHub releases: HTTP ${response.code}")
            parseGitHubReleases(response.body.string(), abi)
                .maxWithOrNull { a, b -> ReleaseVersion.compare(a.version, b.version) }
        }
    }

    private companion object {
        const val RELEASES_URL = "https://api.github.com/repos/nerodono/desupon/releases?per_page=20"

        fun defaultClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(15, TimeUnit.SECONDS)
            .callTimeout(30, TimeUnit.SECONDS)
            .build()
    }
}

@Serializable
private data class GitHubRelease(
    @SerialName("tag_name") val tagName: String,
    @SerialName("html_url") val htmlUrl: String,
    val draft: Boolean = false,
    val assets: List<GitHubAsset> = emptyList(),
)

@Serializable
private data class GitHubAsset(
    val name: String,
    @SerialName("browser_download_url") val downloadUrl: String,
    val size: Long = 0,
    val digest: String? = null,
)

private val githubJson = Json { ignoreUnknownKeys = true }

internal fun parseGitHubReleases(body: String, abi: String): List<AppRelease> {
    val releases = githubJson.decodeFromString<List<GitHubRelease>>(body)
    return releases.mapNotNull { release ->
        if (release.draft) return@mapNotNull null
        val version = release.tagName.trim().removePrefix("v")
        if (ReleaseVersion.parse(version) == null || !release.htmlUrl.isHttpsUrl()) return@mapNotNull null
        val asset = release.assets.firstOrNull {
            it.name == "desupon-$abi-release.apk" && it.downloadUrl.isHttpsUrl() && it.size > 0
        } ?: return@mapNotNull null
        AppRelease(
            version = version,
            pageUrl = release.htmlUrl,
            downloadUrl = asset.downloadUrl,
            size = asset.size,
            sha256 = asset.digest?.removePrefix("sha256:")?.takeIf { it.matches(Regex("[0-9a-fA-F]{64}")) }?.lowercase(),
        )
    }
}

private fun String.isHttpsUrl(): Boolean = toHttpUrlOrNull()?.scheme == "https"

internal object ReleaseVersion {
    fun isNewer(candidate: String, current: String): Boolean =
        parse(candidate) != null && parse(current) != null && compare(candidate, current) > 0

    fun compare(a: String, b: String): Int {
        val left = parse(a) ?: return if (parse(b) == null) 0 else -1
        val right = parse(b) ?: return 1
        for (i in 0 until maxOf(left.core.size, right.core.size)) {
            val result = compareNumeric(left.core.getOrElse(i) { "0" }, right.core.getOrElse(i) { "0" })
            if (result != 0) return result
        }
        if (left.pre.isEmpty() || right.pre.isEmpty()) {
            return when {
                left.pre.isEmpty() && right.pre.isEmpty() -> 0
                left.pre.isEmpty() -> 1
                else -> -1
            }
        }
        for (i in 0 until maxOf(left.pre.size, right.pre.size)) {
            val aPart = left.pre.getOrNull(i) ?: return -1
            val bPart = right.pre.getOrNull(i) ?: return 1
            val aNumeric = aPart.all(Char::isDigit)
            val bNumeric = bPart.all(Char::isDigit)
            val result = when {
                aNumeric && bNumeric -> compareNumeric(aPart, bPart)
                aNumeric != bNumeric -> if (aNumeric) -1 else 1
                else -> aPart.compareTo(bPart)
            }
            if (result != 0) return result
        }
        return 0
    }

    fun parse(raw: String): Parsed? {
        val value = raw.trim().removePrefix("v").substringBefore('+')
        val parts = value.split('-', limit = 2)
        val core = parts[0].split('.')
        if (core.any { it.isEmpty() || it.any { c -> !c.isDigit() } }) return null
        val pre = parts.getOrNull(1)?.split('.') ?: emptyList()
        if (parts.size == 2 && pre.any { it.isEmpty() }) return null
        return Parsed(core, pre)
    }

    private fun compareNumeric(a: String, b: String): Int {
        val left = a.trimStart('0').ifEmpty { "0" }
        val right = b.trimStart('0').ifEmpty { "0" }
        if (left.length != right.length) return left.length.compareTo(right.length)
        return left.compareTo(right)
    }

    internal data class Parsed(val core: List<String>, val pre: List<String>)
}
