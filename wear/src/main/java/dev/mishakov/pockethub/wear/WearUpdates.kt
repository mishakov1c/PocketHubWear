package dev.mishakov.pockethub.wear

import android.os.SystemClock
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL
import java.security.MessageDigest
import java.util.Locale
import javax.net.ssl.HttpsURLConnection

internal data class WearVersion(
    val major: Int, val minor: Int, val patch: Int, val channel: Int, val sequence: Int,
) : Comparable<WearVersion> {
    val preview get() = channel < STABLE

    override fun compareTo(other: WearVersion): Int =
        compareValuesBy(this, other, { it.major }, { it.minor }, { it.patch }, { it.channel }, { it.sequence })

    companion object {
        private const val STABLE = 2
        private val syntax = Regex("""(0|[1-9]\d{0,5})\.(0|[1-9]\d{0,5})\.(0|[1-9]\d{0,5})(?:-(beta|rc)\.([1-9]\d{0,5}))?""")
        fun parse(name: String): WearVersion? {
            val m = syntax.matchEntire(name) ?: return null
            val (major, minor, patch, channel, sequence) = m.destructured
            return WearVersion(major.toInt(), minor.toInt(), patch.toInt(),
                when (channel) { "beta" -> 0; "rc" -> 1; else -> STABLE },
                sequence.toIntOrNull() ?: 0)
        }
    }
}

internal class WearUpdate(
    val name: String,
    val notes: String,
    val size: Int,
    val digest: String?,
) {
    val releasePage get() = "$RELEASES/tag/v$name"
    val assetUrl get() = "$RELEASES/download/v$name/PocketHubWear-$name.apk"

    companion object {
        const val RELEASES = "https://github.com/mishakov1c/PocketHubWear/releases"
        const val MAX_APK_BYTES = 32 * 1024 * 1024
    }
}

internal interface WearUpdateSource {
    fun check(current: WearVersion, locale: Locale, includeBeta: Boolean = current.preview): WearUpdate?
    fun download(candidate: WearUpdate, directory: File): File
}

internal class UpdateRateLimited : Exception("Release check limit reached")

/** Read the project's static channel first; fall back only when the feed is unavailable. */
internal class GitHubWearUpdates(
    private val nanoTime: () -> Long = SystemClock::elapsedRealtimeNanos,
    private val connect: (URL) -> HttpURLConnection = { it.openConnection() as HttpsURLConnection },
) : WearUpdateSource {
    override fun check(current: WearVersion, locale: Locale, includeBeta: Boolean): WearUpdate? {
        val deadline = nanoTime() + CHECK_TIMEOUT
        val channel = if (includeBeta) "beta" else "stable"
        val feed = try {
            fetch("$FEED/$channel.json", "raw.githubusercontent.com", minOf(deadline, nanoTime() + FEED_TIMEOUT), "application/json")
        } catch (_: FeedUnavailable) {
            null
        }
        if (feed != null) {
            val tokens = JSONTokener(feed)
            val manifest = tokens.nextValue() as? JSONObject ?: error("Invalid update feed")
            require(tokens.nextClean() == '\u0000')
            require(manifest.opt("schema") == 1 && manifest.opt("channel") == channel)
            val releases = requireNotNull(manifest.optJSONArray("releases"))
            require(releases.length() <= 12)
            return candidate(releases.toString(), current, locale, includeBeta)?.also { requireNotNull(it.digest) }
        }
        val url = API + if (includeBeta) "?per_page=12" else "/latest"
        return candidate(fetch(url, "api.github.com", deadline, "application/vnd.github+json"), current, locale, includeBeta)
    }

    private fun fetch(url: String, host: String, deadline: Long, accept: String): String {
        val bytes = ByteArrayOutputStream()
        open(url, listOf(host), redirects = 0, deadline, accept) { stream, length ->
            require(length == -1L || length in 1..MAX_JSON.toLong())
            copy(stream, MAX_JSON, deadline) { data, count -> bytes.write(data, 0, count) }
        }
        return bytes.toByteArray().decodeToString(throwOnInvalidSequence = true)
    }

    override fun download(candidate: WearUpdate, directory: File): File {
        val digest = requireNotNull(candidate.digest)
        require(SHA.matches(digest) && WearVersion.parse(candidate.name) != null)
        require(candidate.size in 1..WearUpdate.MAX_APK_BYTES)
        require(directory.mkdirs() || directory.isDirectory)
        val apk = File.createTempFile("candidate-", ".apk", directory)
        try {
            val checksum = MessageDigest.getInstance("SHA-256")
            val deadline = nanoTime() + DOWNLOAD_TIMEOUT
            FileOutputStream(apk).use { out ->
                open(candidate.assetUrl, ASSET_HOSTS, redirects = 3, deadline, APK_MIME) { stream, length ->
                    require(length == -1L || length == candidate.size.toLong())
                    val total = copy(stream, candidate.size, deadline) { data, count ->
                        out.write(data, 0, count)
                        checksum.update(data, 0, count)
                    }
                    require(total == candidate.size)
                }
            }
            require(checksum.digest().joinToString("") { "%02x".format(Locale.ROOT, it.toInt() and 255) } == digest)
            return apk
        } catch (failure: Exception) {
            apk.delete()
            throw failure
        }
    }

    private fun checkDeadline(deadline: Long) {
        check(!Thread.currentThread().isInterrupted && nanoTime() < deadline)
    }

    private fun copy(stream: InputStream, max: Int, deadline: Long, consume: (ByteArray, Int) -> Unit): Int {
        val chunk = ByteArray(16_384)
        var count = 0
        while (true) {
            checkDeadline(deadline)
            val n = stream.read(chunk)
            checkDeadline(deadline)
            if (n < 0) return count
            require(n > 0 && n <= max - count)
            count += n
            consume(chunk, n)
        }
    }

    private fun open(
        initial: String, hosts: List<String>, redirects: Int, deadline: Long, accept: String,
        read: (InputStream, Long) -> Unit,
    ) {
        var uri = URI(initial)
        repeat(redirects + 1) { hop ->
            checkDeadline(deadline)
            require(uri.scheme == "https" && uri.host in hosts && uri.rawUserInfo == null &&
                uri.port in listOf(-1, 443) && uri.rawFragment == null)
            val conn = connect(uri.toURL())
            try {
                conn.instanceFollowRedirects = false
                conn.useCaches = false
                conn.connectTimeout = CONNECT_MS
                conn.readTimeout = READ_MS
                conn.requestMethod = "GET"
                conn.setRequestProperty("User-Agent", "PocketHubWear")
                conn.setRequestProperty("Accept", accept)
                conn.setRequestProperty("Accept-Encoding", "identity")
                if (uri.host == "api.github.com") conn.setRequestProperty("X-GitHub-Api-Version", "2022-11-28")
                val status = conn.responseCode
                checkDeadline(deadline)
                when (status) {
                    HttpURLConnection.HTTP_OK -> {
                        conn.inputStream.use { read(it, conn.contentLengthLong) }
                        checkDeadline(deadline)
                        return
                    }
                    301, 302, 303, 307, 308 -> {
                        require(hop < redirects)
                        val location = requireNotNull(conn.getHeaderField("Location"))
                        require(location.length <= 8192)
                        uri = uri.resolve(location)
                    }
                    404, 502, 503, 504 -> if (uri.host == "raw.githubusercontent.com") throw FeedUnavailable()
                    else error("Release information unavailable")
                    403, 429 -> throw UpdateRateLimited()
                    else -> error("Release information unavailable")
                }
            } finally {
                conn.disconnect()
            }
        }
        error("Too many release redirects")
    }

    private class FeedUnavailable : Exception()

    companion object {
        private const val FEED = "https://raw.githubusercontent.com/mishakov1c/PocketHubWear/update-feed"
        private const val FEED_TIMEOUT = 8_000_000_000L
        private const val API = "https://api.github.com/repos/mishakov1c/PocketHubWear/releases"
        private const val APK_MIME = "application/vnd.android.package-archive"
        private val ASSET_HOSTS = listOf("github.com", "release-assets.githubusercontent.com", "objects.githubusercontent.com")
        private const val MAX_JSON = 1024 * 1024
        private const val CONNECT_MS = 5_000
        private const val READ_MS = 6_000
        private const val CHECK_TIMEOUT = 18_000_000_000L
        private const val DOWNLOAD_TIMEOUT = 70_000_000_000L
        private val SHA = Regex("[0-9a-f]{64}")
        // 1.0.1 is a bridge released after 1.1.0-beta.1: code 21 > code 20,
        // even though semantic version ordering is reversed. The stale beta is
        // ineligible on the bridge (including API fallback or a lagging feed).
        // All downloads still undergo the installer's independent versionCode check.
        private val CHANNEL_BRIDGE = requireNotNull(WearVersion.parse("1.0.1"))
        private val BEFORE_BRIDGE_BETA = requireNotNull(WearVersion.parse("1.1.0-beta.1"))

        internal fun candidate(json: String, current: WearVersion, locale: Locale, includeBeta: Boolean = current.preview): WearUpdate? {
            val tokens = JSONTokener(json)
            val result = tokens.nextValue()
            require(tokens.nextClean() == '\u0000')
            val releases = when (result) {
                is JSONArray -> (0 until minOf(result.length(), 12)).mapNotNull { result.optJSONObject(it) }
                is JSONObject -> listOf(result)
                else -> error("Invalid releases response")
            }
            val found = mutableListOf<Pair<WearVersion, WearUpdate>>()
            for (release in releases) {
                if (release.opt("draft") != false || release.optString("published_at").isBlank()) continue
                val tag = release.opt("tag_name") as? String ?: continue
                if (!tag.startsWith("v")) continue
                val name = tag.substring(1)
                val version = WearVersion.parse(name) ?: continue
                if (release.opt("prerelease") != version.preview || version <= current || (!includeBeta && version.preview)) continue
                if (current >= CHANNEL_BRIDGE && version.preview && version <= BEFORE_BRIDGE_BETA) continue
                val expectedName = "PocketHubWear-$name.apk"
                val assets = release.optJSONArray("assets") ?: continue
                val asset = (0 until minOf(assets.length(), 32)).mapNotNull { assets.optJSONObject(it) }
                    .filter { it.opt("name") == expectedName }.singleOrNull() ?: continue
                if (asset.opt("state") != "uploaded" ||
                    asset.opt("content_type") !in listOf(APK_MIME, "application/octet-stream")) continue
                val bytes = asset.opt("size") ?: continue
                if (bytes !is Int && bytes !is Long) continue
                val size = (bytes as Number).toLong()
                if (size !in 1L..WearUpdate.MAX_APK_BYTES.toLong()) continue
                val rawDigest = asset.opt("digest") as? String
                val digest = rawDigest?.takeIf { it.startsWith("sha256:") }
                    ?.substringAfter(':')?.lowercase(Locale.ROOT)?.takeIf { SHA.matches(it) }
                val notes = (release.opt("body") as? String).orEmpty()
                val candidate = WearUpdate(name, releaseNotes(notes, locale.language == "ru"), size.toInt(), digest)
                if (asset.opt("browser_download_url") != candidate.assetUrl) continue
                found.add(version to candidate)
            }
            val latest = found.maxByOrNull { it.first } ?: return null
            // Unexpected duplicate release metadata must not turn into an ambiguous download.
            return latest.second.takeIf { found.count { (version, _) -> version == latest.first } == 1 }
        }

        private val heading = Regex("""^#{1,6}\s+(.+)$""")
        private val noteLink = Regex("""\[([^\]]+)\]\([^)]*\)""")
        private val url = Regex("""https?://\S+""", RegexOption.IGNORE_CASE)
        internal fun releaseNotes(notes: String, russian: Boolean): String {
            val languages = if (russian) setOf("русский", "ru") else setOf("english", "en")
            var language = false
            val short = mutableListOf<String>()
            for (raw in notes.take(16_384).lineSequence()) {
                val line = raw.trim()
                val title = heading.matchEntire(line)?.groupValues?.get(1)?.trim()?.lowercase(Locale.ROOT)
                if (title != null) {
                    language = title in languages
                    continue
                }
                if (!language || line.isBlank()) continue
                val body = line.replace(noteLink, "$1").replace(url, "")
                    .trimStart('-', '*', '+', '•', ' ')
                    .filterNot { it.isISOControl() || it.category == CharCategory.FORMAT }
                    .replace("**", "").replace("\u0060", "").trim()
                if (body.isBlank()) continue
                val text = if (body.length <= 132) body else body.take(131).trimEnd { it.isHighSurrogate() } + "…"
                short.add("• $text")
                if (short.size == 3) break
            }
            return short.joinToString("\n")
        }
    }
}
