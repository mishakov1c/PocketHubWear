package dev.mishakov.pockethub.wear

import android.app.PendingIntent
import android.content.Intent
import android.content.pm.PackageInstaller
import android.os.Looper
import android.provider.Settings
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Switch
import java.util.concurrent.CountDownLatch
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import java.io.File
import java.util.Locale
import java.util.concurrent.TimeUnit
import kotlin.math.roundToInt

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35, 36], qualifiers = "ru-rRU-sw160dp-w160dp-h160dp-round-watch-xhdpi")
@LooperMode(LooperMode.Mode.PAUSED)
class AboutWatchTest {
    private lateinit var ctl: ActivityController<WearActivity>
    private val activity get() = ctl.get()
    private val staged = StagedWearUpdate(123, 8)
    private val release = WearUpdate("0.1.0-beta.10", "• Пример для теста", 1, "a".repeat(64))
    private var current = true
    private var checks = 0
    private var installedName = "0.1.0-beta.3"
    private var checkedChannel: Boolean? = null
    private var beforeCheckReturn: (() -> Unit)? = null
    private var downloads = 0
    private var stages = 0
    private var refused = false
    private var abandons = 0
    private var permission = InstallAccess.ALLOWED
    private var sent: PendingIntent? = null
    private var timer = false
    private var fixture: File? = null
    private val location = Intent(Settings.ACTION_SETTINGS)
    private val official = object : WearUpdateSource {
        override fun check(current: WearVersion, locale: Locale, includeBeta: Boolean): WearUpdate? {
            checks++
            checkedChannel = includeBeta
            beforeCheckReturn?.invoke()
            assertEquals("ru", locale.language)
            return release.takeIf { !this@AboutWatchTest.current }
        }

        override fun download(candidate: WearUpdate, directory: File): File {
            assertSame(release, candidate)
            downloads++
            check(directory.mkdirs() || directory.isDirectory)
            return File.createTempFile("fixture-", ".apk", directory).also {
                it.writeBytes(byteArrayOf(1))
                fixture = it
            }
        }
    }
    private val installer = object : WearUpdateInstaller {
        override val installedVersion get() = installedName
        override fun access() = permission
        override fun permissionIntent() = location
        override fun stage(candidate: WearUpdate, apk: File): StagedWearUpdate {
            assertSame(release, candidate)
            assertTrue(apk.isFile)
            stages++
            check(!refused)
            return staged
        }

        override fun commit(staged: StagedWearUpdate, callback: PendingIntent) {
            assertEquals(this@AboutWatchTest.staged, staged)
            sent = callback
        }

        override fun abandon(staged: StagedWearUpdate) { abandons++ }
    }
    private lateinit var page: AboutWatchScreen

    @Before fun open() {
        enableWatchBack()
        ctl = Robolectric.buildActivity(WearActivity::class.java).setup()
        ctl.windowFocusChanged(true)
        page = AboutWatchScreen(activity, { timer }, official, installer)
        page.onResume()
    }

    @After fun close() {
        page.destroy()
        ctl.pause().stop().destroy()
    }

    private fun waitForWorker() {
        requireNotNull(page.job).get(15, TimeUnit.SECONDS)
        shadowOf(Looper.getMainLooper()).idle()
    }
    private fun click(id: Int) = assertTrue(activity.requireViewById<Button>(id).performClick())
    private fun view(id: Int) = activity.requireViewById<View>(id)
    private fun text(id: Int) = activity.requireViewById<TextView>(id).text.toString()

    private fun assertUpdateButtonsOnly() {
        val buttons = mutableListOf<Int>()
        fun visit(v: View) {
            if (v is Button) buttons.add(v.id)
            if (v is ViewGroup) repeat(v.childCount) { visit(v.getChildAt(it)) }
        }
        visit(view(android.R.id.content))
        assertEquals(listOf(R.id.update_include_beta, R.id.update_check, R.id.update_apply), buttons)
    }

    @Test fun actualHomeLinksToAboutAndBackWithCompactScrollableControls() {
        val size = (activity.resources.configuration.screenWidthDp * activity.resources.displayMetrics.density).roundToInt()
        val exact = View.MeasureSpec.makeMeasureSpec(size, View.MeasureSpec.EXACTLY)
        val content = activity.requireViewById<ViewGroup>(android.R.id.content).getChildAt(0) as ScrollView
        content.measure(exact, exact)
        content.layout(0, 0, size, size)
        content.fullScroll(View.FOCUS_DOWN)
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(view(R.id.watch_settings).isAttachedToWindow)
        click(R.id.watch_settings)
        assertTrue(view(R.id.about).isAttachedToWindow)
        assertEquals("Обновления", text(R.id.about))
        click(R.id.about)
        val page = activity.requireViewById<ViewGroup>(android.R.id.content).getChildAt(0) as ScrollView
        page.measure(exact, exact)
        page.layout(0, 0, size, size)
        val check = view(R.id.update_check)
        assertTrue(check.width in 1..size && check.height <= size)
        assertUpdateButtonsOnly()
        assertTrue(check.isEnabled && check.visibility == View.VISIBLE)
        assertEquals("Проверить обновления", text(R.id.update_check))
        assertEquals("1.1.0-beta.2", BuildConfig.VERSION_NAME.removeSuffix("-dev"))
        assertEquals(activity.getString(R.string.update_version, BuildConfig.VERSION_NAME), text(R.id.about_current))
        assertEquals(View.GONE, view(R.id.update_apply).visibility)
        activity.watchBack()
        assertNotNull(activity.findViewById<View>(R.id.modules))
        activity.watchBack()
        assertNotNull(activity.findViewById<View>(R.id.wallet))
    }

    @Test @Config(qualifiers = "en-rUS-sw160dp-w160dp-h160dp-round-watch-xhdpi")
    fun englishAboutPageHasOnlyUpdaterControls() {
        click(R.id.watch_settings)
        click(R.id.about)
        assertUpdateButtonsOnly()
        assertEquals(activity.getString(R.string.update_check), text(R.id.update_check))
        assertTrue(view(R.id.update_check).isEnabled)
        assertEquals(View.VISIBLE, view(R.id.update_check).visibility)
        assertEquals(View.GONE, view(R.id.update_apply).visibility)
        assertTrue(activity.getString(R.string.update_manual).contains("github.com/mishakov1c/PocketHubWear/releases"))
    }

    @Test fun unavailableInstallerStillExplainsManualUpdateWithoutExternalButtons() {
        permission = InstallAccess.UNAVAILABLE
        current = false
        page.open()
        click(R.id.update_check)
        waitForWorker()
        assertUpdateButtonsOnly()
        assertEquals(View.GONE, view(R.id.update_apply).visibility)
        assertEquals(activity.getString(R.string.update_manual), text(R.id.update_status))
        assertTrue(text(R.id.update_status).contains("github.com/mishakov1c/PocketHubWear/releases"))
        assertEquals(0, downloads)
    }

    @Test fun explicitCheckShowsCurrentOrNewVersionWithoutDownloading() {
        page.open()
        assertEquals(0, checks)
        click(R.id.update_check)
        waitForWorker()
        assertEquals(1, checks)
        assertEquals(activity.getString(R.string.update_current), text(R.id.update_status))
        assertEquals(0, downloads)
        current = false
        click(R.id.update_check)
        waitForWorker()
        assertEquals(2, checks)
        assertEquals("Доступна: 0.1.0-beta.10", text(R.id.update_version))
        assertEquals("• Пример для теста", text(R.id.update_notes))
        assertEquals(0, downloads)
        assertNull(sent)
    }

    @Test fun explicitChannelChoicePersistsAndClearsPreviousOffer() {
        installedName = "1.0.0"
        page.open()
        fun toggle() = activity.requireViewById<Switch>(R.id.update_include_beta)
        assertFalse(toggle().isChecked)
        assertEquals("Получать бета-версии", toggle().text.toString())
        toggle().performClick()
        assertTrue(toggle().isChecked)
        current = false
        click(R.id.update_check)
        waitForWorker()
        assertEquals(true, checkedChannel)
        assertEquals(View.VISIBLE, view(R.id.update_apply).visibility)
        toggle().performClick()
        assertFalse(toggle().isChecked)
        assertEquals(View.GONE, view(R.id.update_apply).visibility)
        assertEquals(View.GONE, view(R.id.update_version).visibility)
        assertEquals(View.VISIBLE, view(R.id.update_check).visibility)
        page.close()
        installedName = "1.1.0-beta.1"
        page.open()
        assertFalse(toggle().isChecked) // explicit off wins over the preview default
        current = true
        click(R.id.update_check)
        waitForWorker()
        assertEquals(false, checkedChannel)
        toggle().performClick()
        page.close()
        installedName = "1.2.0"
        page.open()
        assertTrue(toggle().isChecked) // explicit on survives changing to a stable version
    }

    @Test fun channelChangeInvalidatesAnInFlightCheck() {
        page.open()
        val started = CountDownLatch(1)
        val finished = CountDownLatch(1)
        val gate = CountDownLatch(1)
        current = false
        beforeCheckReturn = {
            started.countDown()
            try { gate.await(10, TimeUnit.SECONDS) }
            catch (_: InterruptedException) { }
            finally { finished.countDown() }
        }
        click(R.id.update_check)
        assertTrue(started.await(10, TimeUnit.SECONDS))
        activity.requireViewById<Switch>(R.id.update_include_beta).performClick()
        gate.countDown()
        assertTrue(finished.await(10, TimeUnit.SECONDS))
        shadowOf(Looper.getMainLooper()).idle()
        assertNull(page.job)
        assertFalse(activity.requireViewById<Switch>(R.id.update_include_beta).isChecked)
        assertEquals(View.GONE, view(R.id.update_apply).visibility)
        assertEquals(View.GONE, view(R.id.update_version).visibility)
        assertEquals(View.VISIBLE, view(R.id.update_check).visibility)
    }

    @Test fun permissionDenialFallsBackAndPermissionGrantRequiresAnotherTap() {
        permission = InstallAccess.NEEDS_PERMISSION
        current = false
        page.open()
        click(R.id.update_check)
        waitForWorker()
        click(R.id.update_apply)
        assertEquals(Settings.ACTION_SETTINGS, shadowOf(activity).nextStartedActivity.action)
        page.onPause()
        page.onResume() // the operator denied or left Settings.
        assertEquals(View.GONE, view(R.id.update_apply).visibility)
        assertEquals(activity.getString(R.string.update_permission_denied), text(R.id.update_status))
        assertTrue(text(R.id.update_status).contains("github.com/mishakov1c/PocketHubWear/releases"))
        assertUpdateButtonsOnly()
        assertEquals(0, downloads)

        page.close()
        page.open()
        click(R.id.update_check)
        waitForWorker()
        click(R.id.update_apply)
        page.onPause()
        permission = InstallAccess.ALLOWED
        page.onResume()
        assertEquals(0, downloads)
        assertEquals(View.VISIBLE, view(R.id.update_apply).visibility)
    }

    @Test fun runningTimerBlocksUpdateAndBadArchiveIsNeverHandedOff() {
        page.open()
        current = false
        click(R.id.update_check)
        waitForWorker()
        timer = true
        click(R.id.update_apply)
        assertEquals(activity.getString(R.string.update_timer_running), text(R.id.update_status))
        assertEquals(0, downloads)
        timer = false
        refused = true
        click(R.id.update_apply)
        waitForWorker()
        assertEquals(1, downloads)
        assertEquals(1, stages)
        assertEquals(activity.getString(R.string.update_rejected), text(R.id.update_status))
        assertFalse(requireNotNull(fixture).exists())
        assertNull(sent)
    }

    @Test fun packageInstallerConfirmationOnlyForTheExpectedSession() {
        page.open()
        current = false
        click(R.id.update_check)
        waitForWorker()
        click(R.id.update_apply)
        waitForWorker()
        assertEquals(1, downloads)
        assertFalse(requireNotNull(fixture).exists()) // installer owns the staged bytes now.
        assertNotNull(sent)
        val confirmation = Intent(Settings.ACTION_SETTINGS)
        fun result(id: Int, status: Int) {
            val report = Intent().putExtra(PackageInstaller.EXTRA_STATUS, status)
                .putExtra(PackageInstaller.EXTRA_SESSION_ID, id).putExtra(Intent.EXTRA_INTENT, confirmation)
            requireNotNull(sent).send(activity, 0, report)
            shadowOf(Looper.getMainLooper()).idle()
        }
        result(222, PackageInstaller.STATUS_PENDING_USER_ACTION)
        assertNull(shadowOf(activity).nextStartedActivityForResult)
        result(staged.id, PackageInstaller.STATUS_PENDING_USER_ACTION)
        assertEquals(Settings.ACTION_SETTINGS, shadowOf(activity).nextStartedActivityForResult.intent.action)
        result(staged.id, PackageInstaller.STATUS_FAILURE_ABORTED)
        assertEquals(activity.getString(R.string.update_cancelled), text(R.id.update_status))
        assertEquals(1, abandons)
    }
}
