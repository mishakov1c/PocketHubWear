package dev.mishakov.pockethub.wear

import android.content.pm.ActivityInfo
import android.content.pm.ApplicationInfo
import android.content.pm.FeatureInfo
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.content.pm.Signature
import android.content.pm.SigningInfo
import android.os.Bundle
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowSigningInfo
import org.robolectric.annotation.Config
import java.io.ByteArrayInputStream
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.Locale

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30, 35, 36])
class WearUpdateTest {
    @get:Rule val directory = TemporaryFolder()
    private val now = requireNotNull(WearVersion.parse("0.1.0-beta.3"))
    private val ru = Locale.forLanguageTag("ru-RU")
    private val en = Locale.US
    private val fake = "APK FIXTURE ONLY".encodeToByteArray()
    private val hash = MessageDigest.getInstance("SHA-256").digest(fake).joinToString("") { "%02x".format(it) }
    private val foreign = "https://not-a-github-release.invalid/fake.apk"
    private val appId = "dev.mishakov.pockethub.release"

    private fun version(s: String) = requireNotNull(WearVersion.parse(s))
    private fun row(
        name: String, draft: Boolean = false, asset: String = "PocketHubWear-$name.apk",
        digest: String? = "sha256:$hash", url: String = WearUpdate("0.0.1", "", 1, null).releasePage
            .substringBefore("/tag/") + "/download/v$name/$asset",
        bytes: Number = fake.size, preview: Boolean = name.contains("-"),
        body: String = "## Русский\n- Исправлена проверка\n\n## English\n- New check",
    ): JSONObject {
        val origin = JSONObject().put("name", asset).put("state", "uploaded")
            .put("content_type", "application/vnd.android.package-archive").put("size", bytes)
            .put("browser_download_url", url)
        if (digest != null) origin.put("digest", digest)
        return JSONObject().put("tag_name", "v$name").put("draft", draft)
            .put("prerelease", preview).put("published_at", "2026-12-15T01:00:01Z")
            .put("body", body).put("assets", JSONArray().put(origin))
    }
    private fun feed(vararg rows: JSONObject) = JSONArray().apply { rows.forEach { put(it) } }.toString()
    private fun find(json: String, locale: Locale = en) = GitHubWearUpdates.candidate(json, now, locale)

    @Test fun ordersNumericVersionsAndNeverOffersDowngradesOrDrafts() {
        assertTrue(version("0.1.0-beta.10") > version("0.1.0-beta.9"))
        assertTrue(version("0.1.0") > version("0.1.0-rc.5"))
        assertTrue(version("0.1.0-rc.2") > version("0.1.0-beta.5"))
        assertNull(WearVersion.parse("0.01.0-beta.3"))
        assertNull(WearVersion.parse("0.1.0-beta.-3"))
        val same = row("0.1.0-beta.3")
        assertNull(find(feed(same, row("0.1.0-beta.2"), row("0.1.0-beta.4", draft = true))))
        assertEquals(
            "0.1.0-beta.12", find(feed(row("0.1.0-beta.12"), row("0.1.0-beta.9"), same))?.name
        )
        assertNull(GitHubWearUpdates.candidate(feed(row("0.1.1-beta.1")), version("0.1.0"), en))
        assertEquals("0.1.1", GitHubWearUpdates.candidate(row("0.1.1").toString(), version("0.1.0"), en)?.name)
    }

    @Test fun beta13SeesBeta14ExactlyOnce() {
        val previous = "0.1.0-beta.13"
        val candidate = "0.1.0-beta.14"
        val catalog = feed(row(previous), row(candidate))
        val offered = requireNotNull(GitHubWearUpdates.candidate(catalog, version(previous), ru))
        assertEquals(candidate, offered.name)
        assertEquals(hash, offered.digest)
        assertNull(GitHubWearUpdates.candidate(catalog, version(candidate), ru))
    }

    @Test fun acceptedBetaMovesToStableAndTheStableChannelStaysCurrent() {
        val previous = "0.1.0-beta.14"
        val stable = "0.1.0"
        val requests = mutableListOf<String>()
        val source = GitHubWearUpdates(nanoTime = { 0L }) { url ->
            assertEquals("raw.githubusercontent.com", url.host)
            val channel = url.path.substringAfterLast('/').removeSuffix(".json")
            assertTrue(url.path.endsWith("/update-feed/$channel.json"))
            requests += channel
            val manifest = JSONObject().put("schema", 1).put("channel", channel)
                .put("releases", JSONArray().put(row(stable)))
            Response(url, manifest.toString().encodeToByteArray())
        }
        val offer = requireNotNull(source.check(version(previous), ru))
        assertEquals(stable, offer.name)
        assertEquals(hash, offer.digest)
        assertEquals("https://github.com/mishakov1c/PocketHubWear/releases/download/v0.1.0/PocketHubWear-0.1.0.apk", offer.assetUrl)
        assertNull(source.check(version(stable), ru))
        assertEquals(listOf("beta", "stable"), requests)
        assertTrue(SystemWearInstaller.isNewOfficialWearArchive(apk(previous, 14L), apk(stable, 15L), stable))
        assertFalse(SystemWearInstaller.isNewOfficialWearArchive(apk(previous, 14L), apk(stable, 14L), stable))
    }

    @Test fun nextBetaRequiresExplicitOptInAndCanUpdateAnExistingWearInstallation() {
        val stable = "0.1.0"
        val beta = "0.2.0-beta.1"
        val catalog = feed(row(beta), row(stable))
        assertNull(GitHubWearUpdates.candidate(catalog, version(stable), ru))
        assertEquals(beta, GitHubWearUpdates.candidate(catalog, version("0.1.0-beta.14"), ru)?.name)
        assertNull(GitHubWearUpdates.candidate(catalog, version(beta), ru))
        assertTrue(SystemWearInstaller.isNewOfficialWearArchive(apk(stable, 15L), apk(beta, 16L), beta))
    }

    @Test fun moduleBetaUpdatesBetaOneWithoutReplacingTheStableChannel() {
        val previous = "0.2.0-beta.1"
        val beta = "0.2.0-beta.2"
        val catalog = feed(row(beta), row(previous), row("0.1.0"))
        assertEquals(beta, GitHubWearUpdates.candidate(catalog, version(previous), ru)?.name)
        assertNull(GitHubWearUpdates.candidate(catalog, version("0.1.0"), ru))
        assertNull(GitHubWearUpdates.candidate(catalog, version(beta), ru))
        assertTrue(SystemWearInstaller.isNewOfficialWearArchive(apk(previous, 16L), apk(beta, 17L), beta))
    }

    @Test fun protectedResetBetaUpdatesThePublishedModuleBetaOnlyOnTheBetaChannel() {
        val previous = "0.2.0-beta.2"
        val previousHash = "f238d1d3debf5cfe3ec907b90dbe5a69d64abcfa4b8489e0c3b155786ec562e1"
        val beta = "0.2.0-beta.3"
        val released = row(previous, digest = "sha256:$previousHash")
        assertEquals(previousHash, GitHubWearUpdates.candidate(feed(released), version("0.2.0-beta.1"), ru)?.digest)
        val catalog = feed(released, row("0.1.0"), row(beta))
        assertEquals(beta, GitHubWearUpdates.candidate(catalog, version(previous), ru)?.name)
        assertNull(GitHubWearUpdates.candidate(catalog, version("0.1.0"), ru))
        assertNull(GitHubWearUpdates.candidate(catalog, version(beta), ru))
        assertTrue(SystemWearInstaller.isNewOfficialWearArchive(apk(previous, 17L), apk(beta, 18L), beta))
        assertFalse(SystemWearInstaller.isNewOfficialWearArchive(apk(previous, 17L), apk(beta, 17L), beta))
    }

    @Test fun acceptedModuleBetaAndOldStableAreOfferedStable100() {
        val stable = "1.0.0"
        val beta = "0.2.0-beta.3"
        val requests = mutableListOf<String>()
        val source = GitHubWearUpdates(nanoTime = { 0L }) { url ->
            assertEquals("raw.githubusercontent.com", url.host)
            val channel = url.path.substringAfterLast('/').removeSuffix(".json")
            assertTrue(url.path.endsWith("/update-feed/$channel.json"))
            requests += channel
            val manifest = JSONObject().put("schema", 1).put("channel", channel)
                .put("releases", JSONArray().put(row(stable)))
            Response(url, manifest.toString().encodeToByteArray())
        }
        assertEquals(stable, source.check(version(beta), ru)?.name)
        assertEquals(stable, source.check(version("0.1.0"), ru)?.name)
        assertNull(source.check(version(stable), ru))
        assertEquals(listOf("beta", "stable", "stable"), requests)
        assertTrue(SystemWearInstaller.isNewOfficialWearArchive(apk(beta, 18L), apk(stable, 19L), stable))
        assertTrue(SystemWearInstaller.isNewOfficialWearArchive(apk("0.1.0", 15L), apk(stable, 19L), stable))
        assertFalse(SystemWearInstaller.isNewOfficialWearArchive(apk(beta, 18L), apk(stable, 18L), stable))
    }

    @Test fun explicitChannelSelectsHigherBetaOrStableWithoutDowngrades() {
        val stable = version("1.0.1")
        val priorBeta = version("1.1.0-beta.1")
        val beta = "1.1.0-beta.2"
        val catalog = feed(row("1.0.1"), row(beta), row("1.1.0-beta.1"))
        assertNull(GitHubWearUpdates.candidate(catalog, stable, ru, false))
        val staleCatalog = feed(row("1.0.1"), row("1.1.0-beta.1"))
        assertNull(GitHubWearUpdates.candidate(staleCatalog, stable, ru, true))
        val staleFallback = GitHubWearUpdates(nanoTime = { 0L }) { url ->
            if (url.host == "raw.githubusercontent.com") Response(url, code = 404)
            else Response(url, staleCatalog.encodeToByteArray())
        }
        assertNull(staleFallback.check(stable, ru, true))
        assertEquals("1.0.2-beta.1", GitHubWearUpdates.candidate(feed(row("1.0.2-beta.1")), stable, ru, true)?.name)
        assertFalse(SystemWearInstaller.isNewOfficialWearArchive(
            apk("1.0.1", 21L), apk("1.1.0-beta.1", 20L), "1.1.0-beta.1"))
        assertEquals(beta, GitHubWearUpdates.candidate(catalog, stable, ru, true)?.name)
        assertEquals(beta, GitHubWearUpdates.candidate(catalog, priorBeta, ru, true)?.name)
        assertNull(GitHubWearUpdates.candidate(catalog, priorBeta, ru, false))
        val later = feed(row("1.1.0"), row(beta))
        assertEquals("1.1.0", GitHubWearUpdates.candidate(later, priorBeta, ru, false)?.name)
        assertEquals("1.1.0", GitHubWearUpdates.candidate(later, priorBeta, ru, true)?.name)
        assertTrue(SystemWearInstaller.isNewOfficialWearArchive(apk("1.0.1", 21L), apk(beta, 22L), beta))
        assertFalse(SystemWearInstaller.isNewOfficialWearArchive(apk("1.0.1", 21L), apk(beta, 21L), beta))
    }

    @Test fun explicitChannelControlsBothStaticRouteAndFallbackFilter() {
        val requests = mutableListOf<String>()
        val catalog = feed(row("1.0.1"), row("1.1.0-beta.2"))
        val source = GitHubWearUpdates(nanoTime = { 0L }) { url ->
            requests += url.toString()
            if (url.host == "raw.githubusercontent.com") Response(url, code = 404)
            else Response(url, catalog.encodeToByteArray())
        }
        assertEquals("1.1.0-beta.2", source.check(version("1.0.0"), ru, true)?.name)
        assertEquals("1.0.1", source.check(version("1.0.0"), ru, false)?.name)
        assertNull(source.check(version("1.1.0-beta.1"), ru, false))
        assertTrue(requests[0].endsWith("/beta.json"))
        assertTrue(requests[1].endsWith("?per_page=12"))
        assertTrue(requests[2].endsWith("/stable.json"))
        assertTrue(requests[3].endsWith("/latest"))
        assertTrue(requests[4].endsWith("/stable.json"))
    }

    @Test fun rejectsUnexpectedAssetNameUrlSizeAndDuplicateMetadata() {
        val bad = listOf(
            row("0.1.1-beta.1", asset = "PocketHub-0.1.1-beta.1.apk"),
            row("0.1.1-beta.2", url = foreign),
            row("0.1.1-beta.3", bytes = 32 * 1024 * 1024 + 1),
            row("0.1.1-beta.4", bytes = 53.4),
            row("0.1.1-beta.5", preview = false),
        )
        assertNull(find(feed(*bad.toTypedArray())))
        val duplicate = row("0.1.1-beta.6")
        assertNull(find(feed(duplicate, duplicate)))
        val repeatedAsset = row("0.1.1-beta.7").apply { getJSONArray("assets").put(getJSONArray("assets").get(0)) }
        assertNull(find(feed(repeatedAsset)))
    }

    @Test fun notesAreLocalizedBoundedAndNotASecondDownloadSource() {
        val txt = "## Русский\n- **Тест** [текст](https://evil.invalid)\n- второй\n- третий\n- лишний\n## English\n- English text"
        val a = row("0.1.2-beta.1", body = txt, digest = null)
        assertEquals("• Тест текст\n• второй\n• третий", find(feed(a), ru)?.notes)
        assertEquals("• English text", find(feed(a), en)?.notes)
        assertNull(find(feed(a), ru)?.digest)
        val wrong = row("0.1.2-beta.1", digest = "sha1:$hash")
        assertNull(find(feed(wrong))?.digest)
        assertEquals("", GitHubWearUpdates.releaseNotes("## Русский\n— тест", false))
    }

    private class Response(
        url: URL, private val bytes: ByteArray = byteArrayOf(), private val code: Int = 200,
        private val location: String? = null, private val length: Long = bytes.size.toLong(),
    ) : HttpURLConnection(url) {
        var closed = false
        override fun connect() = Unit
        override fun disconnect() { closed = true }
        override fun usingProxy() = false
        override fun getResponseCode() = code
        override fun getHeaderField(name: String) = if (name.equals("Location", true)) location else null
        override fun getContentLengthLong() = length
        override fun getInputStream() = ByteArrayInputStream(bytes)
    }

    @Test fun checkDoesNotDownloadAndDownloadOnlyAllowsOfficialHttpsRedirect() {
        val calls = mutableListOf<Response>()
        val test = GitHubWearUpdates(nanoTime = { 0L }) { url ->
            val r = when (url.host) {
                "raw.githubusercontent.com" -> Response(url, code = 404)
                "api.github.com" -> Response(url, feed(row("0.1.0-beta.4")).encodeToByteArray())
                "github.com" -> Response(url, code = 302, location = "https://release-assets.githubusercontent.com/test-signed-asset")
                "release-assets.githubusercontent.com" -> Response(url, fake)
                else -> error("Bad host called")
            }
            r.also { calls.add(it) }
        }
        val release = requireNotNull(test.check(now, ru))
        assertEquals(2, calls.size)
        val root = directory.newFolder()
        val file = test.download(release, root)
        assertArrayEquals(fake, file.readBytes())
        assertTrue(calls.all { it.closed })
        assertEquals("https://github.com/mishakov1c/PocketHubWear/releases/download/v0.1.0-beta.4/PocketHubWear-0.1.0-beta.4.apk",
            calls[2].url.toString())
        assertTrue(file.delete())

        for (blocked in listOf(foreign, "http://release-assets.githubusercontent.com/apk",
            "https://actor@github.com/file", "https://github.com:9443/file",
            "https://github.com.attacker.invalid/file")) {
            var redirects = 0
            val disallowed = GitHubWearUpdates(nanoTime = { 0L }) { url ->
                redirects++
                Response(url, code = 302, location = blocked)
            }
            assertTrue(runCatching { disallowed.download(release, root) }.isFailure)
            assertEquals(1, redirects)
            assertEquals(0, root.list().orEmpty().size)
        }
    }

    @Test fun anonymousRateLimitWrongDigestOversizeAndTimeoutLeaveNoPartialFiles() {
        val root = directory.newFolder()
        val candidate = requireNotNull(find(feed(row("0.1.0-beta.4"))))
        val limited = GitHubWearUpdates(nanoTime = { 0L }) { Response(it, code = 429) }
        assertTrue(runCatching { limited.check(now, ru) }.exceptionOrNull() is UpdateRateLimited)
        val wrong = fake.copyOf().apply { this[0] = (this[0].toInt() xor 1).toByte() }
        for (data in listOf(wrong, fake + fake, fake.copyOf(fake.size - 1))) {
            val broken = GitHubWearUpdates(nanoTime = { 0L }) { Response(it, data, length = -1) }
            assertTrue(runCatching { broken.download(candidate, root) }.isFailure)
            assertEquals(0, root.list().orEmpty().size)
        }
        var nano = 0L
        val slow = GitHubWearUpdates(nanoTime = { nano.also { nano += 40_000_000_000L } }) { Response(it, fake) }
        assertTrue(runCatching { slow.download(candidate, root) }.isFailure)
        assertEquals(0, root.list().orEmpty().size)
    }

    @Test fun staticFeedSucceedsEvenWhenGitHubApiQuotaIsExhausted() {
        var apiRequests = 0
        val source = GitHubWearUpdates(nanoTime = { 0L }) { url ->
            when (url.host) {
                "raw.githubusercontent.com" -> {
                    assertTrue(url.path.endsWith("/update-feed/beta.json"))
                    val body = JSONObject().put("schema", 1).put("channel", "beta")
                        .put("releases", JSONArray().put(row("0.1.0-beta.7")))
                    Response(url, body.toString().encodeToByteArray())
                }
                else -> { apiRequests++; Response(url, code = 429) }
            }
        }
        assertEquals("0.1.0-beta.7", source.check(version("0.1.0-beta.6"), en)?.name)
        assertEquals(0, apiRequests)
    }

    private fun apk(
        name: String = "0.1.0-beta.4", code: Long = 4, packageId: String = appId,
        sign: Int = 1, wearable: Boolean = true, standalone: Boolean = true,
        debug: Boolean = false,
    ) = PackageInfo().apply {
        packageName = packageId
        versionName = name
        longVersionCode = code
        applicationInfo = ApplicationInfo().apply {
            minSdkVersion = 30
            metaData = Bundle().apply { putBoolean("com.google.android.wearable.standalone", standalone) }
            flags = if (debug) ApplicationInfo.FLAG_DEBUGGABLE else 0
        }
        signingInfo = Shadow.newInstanceOf(SigningInfo::class.java).also {
            Shadow.extract<ShadowSigningInfo>(it).setSignatures(arrayOf(Signature(byteArrayOf(sign.toByte()))))
        }
        reqFeatures = if (wearable) arrayOf(FeatureInfo().apply {
            this.name = PackageManager.FEATURE_WATCH
            this.flags = FeatureInfo.FLAG_REQUIRED
        }) else null
        activities = arrayOf(ActivityInfo().apply { this.name = WearActivity::class.java.name; exported = true })
    }

    @Test fun acceptedApkMustBeWearOnlySamePackageAndSignerAndStrictlyNewer() {
        val installed = apk("0.1.0-beta.3", 3L)
        fun match(a: PackageInfo) = SystemWearInstaller.isNewOfficialWearArchive(installed, a, "0.1.0-beta.4")
        assertTrue(match(apk()))
        val invalid = listOf(
            apk(code = 2L), apk(code = 3L), apk(packageId = "$appId.foreign"), apk(sign = 2),
            apk(wearable = false), apk(standalone = false), apk(debug = true), apk(name = "0.1.9-beta.4"),
            apk().apply { signingInfo = null }, apk().apply { activities = null },
        )
        assertTrue(invalid.none { match(it) })
        val noSigner = apk("0.1.0-beta.3", 3).apply { signingInfo = null }
        assertFalse(SystemWearInstaller.isNewOfficialWearArchive(noSigner, apk(), "0.1.0-beta.4"))
    }
}
