package dev.mishakov.pockethub.wear

import android.app.Activity
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageInstaller
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.view.View
import android.widget.Button
import android.widget.TextView
import android.widget.Switch
import androidx.core.content.ContextCompat
import java.io.File
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.Future

internal class AboutWatchScreen(
    private val activity: Activity,
    private val unfinishedTimer: () -> Boolean,
    private val source: WearUpdateSource = GitHubWearUpdates(),
    private val installer: WearUpdateInstaller = SystemWearInstaller(activity),
) {
    private val worker = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())
    private val cache get() = File(activity.cacheDir, "verified-wear-update")
    private var operation = Any()
    internal var job: Future<*>? = null
        private set
    private var resumed = false
    private var candidate: WearUpdate? = null
    // Local, explicit channel preference. Existing preview installations remain opted-in
    // until the user chooses otherwise; a fresh stable installation starts opted-out.
    private val updatePrefs by lazy { activity.getSharedPreferences("wear_update", Context.MODE_PRIVATE) }

    private fun receivesBeta(): Boolean {
        val version = runCatching { installer.installedVersion }.getOrDefault("")
        val default = WearVersion.parse(version.removeSuffix("-dev"))?.preview ?: false
        return updatePrefs.getBoolean("include_beta", default)
    }

    private fun setReceivesBeta(enabled: Boolean) {
        if (staged != null || status == R.string.update_downloading ||
            status == R.string.update_confirm_system || receivesBeta() == enabled) return
        updatePrefs.edit().putBoolean("include_beta", enabled).apply()
        // A check made on the other channel can never enable its old download button.
        stopWork()
        candidate = null
        manualOnly = false
        requestedPermission = false
        status = 0
        render()
    }
    private var status = 0
    private var requestedPermission = false
    private var manualOnly = false
    private var staged: StagedWearUpdate? = null
    private var callback: PendingIntent? = null
    private var resultReceiver: BroadcastReceiver? = null
    private var confirming = false
    private val timeout = Runnable { endInstall(R.string.update_manual, manual = true) }
    var active = false
        private set

    fun open() {
        if (active) return
        active = true
        render()
    }

    fun close() {
        active = false
        stopWork()
        endInstall()
        requestedPermission = false
        candidate = null
        manualOnly = false
        status = 0
    }

    fun onResume() {
        resumed = true
        if (requestedPermission) {
            requestedPermission = false
            val allowed = installer.access() == InstallAccess.ALLOWED
            manualOnly = !allowed
            status = if (allowed) R.string.update_permission_granted else R.string.update_permission_denied
        }
        if (active) render()
    }

    fun onPause() {
        resumed = false
    }

    fun onStop() {
        if (!active) return
        if (job != null) {
            stopWork()
            status = R.string.update_cancelled
        }
        if (staged != null && !confirming) endInstall(R.string.update_cancelled)
    }

    fun destroy() {
        close()
        worker.shutdownNow()
    }

    fun onInstallerResult(request: Int) {
        if (request != INSTALL_REQUEST || staged == null) return
        // Confirmation UI can return before Android has finished updating the package.
        // Only its session status counts. Never abandon merely because its activity returned.
        main.removeCallbacks(timeout)
        main.postDelayed(timeout, SESSION_TIMEOUT_MS)
    }

    private fun stopWork() {
        operation = Any()
        job?.cancel(true)
        job = null
    }

    private fun foreground() =
        active && resumed && activity.hasWindowFocus() && !activity.isFinishing && !activity.isDestroyed

    private fun check() {
        if (!foreground() || job != null || staged != null) return
        val display = runCatching { installer.installedVersion }.getOrDefault("")
        val installed = WearVersion.parse(display.removeSuffix("-dev"))
        if (installed == null) {
            status = R.string.update_unavailable
            render()
            return
        }
        val locale = activity.resources.configuration.locales[0]
        val includeBeta = receivesBeta()
        val request = Any().also { operation = it }
        candidate = null
        manualOnly = false
        status = R.string.update_checking
        render()
        job = worker.submit {
            val answer = runCatching { source.check(installed, locale, includeBeta) }
            main.post {
                if (operation !== request || !active) return@post
                job = null
                candidate = answer.getOrNull()
                status = when (answer.exceptionOrNull()) {
                    is UpdateRateLimited -> R.string.update_rate_limit
                    null -> if (candidate == null) R.string.update_current else 0
                    else -> R.string.update_unavailable
                }
                if (candidate != null && (candidate?.digest == null || installer.access() == InstallAccess.UNAVAILABLE)) {
                    manualOnly = true
                    status = R.string.update_manual
                }
                render()
            }
        }
    }

    private fun update() {
        val release = candidate ?: return
        if (!foreground() || job != null || staged != null || manualOnly) return
        if (unfinishedTimer()) {
            status = R.string.update_timer_running
            render()
            return
        }
        when (installer.access()) {
            InstallAccess.UNAVAILABLE -> {
                manualOnly = true
                status = R.string.update_manual
                render()
                return
            }
            InstallAccess.NEEDS_PERMISSION -> {
                requestedPermission = true
                try {
                    activity.startActivity(installer.permissionIntent())
                } catch (_: RuntimeException) {
                    requestedPermission = false
                    manualOnly = true
                    status = R.string.update_manual
                    render()
                }
                return // Always require another explicit tap after system Settings.
            }
            InstallAccess.ALLOWED -> Unit
        }
        val request = Any().also { operation = it }
        status = R.string.update_downloading
        render()
        val location = cache
        job = worker.submit {
            // Ordinary failures clean up immediately. Clean encrypted-free old scratch APKs on a
            // later explicit attempt after abrupt OS process death, not on any background schedule.
            location.listFiles()?.filter { it.name.startsWith("candidate-") && it.name.endsWith(".apk") &&
                System.currentTimeMillis() - it.lastModified() > STALE_FILE_MS }?.forEach(File::delete)
            val apk = runCatching { source.download(release, location) }.getOrNull()
            val prepared = if (apk == null) null else try {
                if (Thread.currentThread().isInterrupted) null else installer.stage(release, apk)
            } catch (_: Exception) {
                null
            } finally {
                apk.delete()
            }
            main.post {
                if (operation !== request || !foreground() || unfinishedTimer()) {
                    prepared?.let(installer::abandon)
                    if (operation === request && active) {
                        job = null
                        status = if (unfinishedTimer()) R.string.update_timer_running else R.string.update_cancelled
                        render()
                    }
                } else {
                    job = null
                    if (prepared != null) {
                        handOff(prepared)
                    } else {
                        status = if (apk == null) R.string.update_download_failed else R.string.update_rejected
                        // The official release page remains available; never pass a failed archive
                        // to another installer or substitute a different asset.
                        render()
                    }
                }
            }
        }
    }

    private fun handOff(prepared: StagedWearUpdate) {
        val action = activity.packageName + ".wear_install." + UUID.randomUUID()
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, result: Intent) {
                if (result.action != action || staged != prepared ||
                    result.getIntExtra(PackageInstaller.EXTRA_SESSION_ID, -1) != prepared.id
                ) return
                when (result.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)) {
                    PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                        if (confirming) return
                        val intent = confirmation(result)
                        if (!foreground() || unfinishedTimer() || intent == null) {
                            endInstall(R.string.update_manual, manual = true)
                            return
                        }
                        try {
                            confirming = true
                            main.removeCallbacks(timeout)
                            @Suppress("DEPRECATION")
                            activity.startActivityForResult(intent, INSTALL_REQUEST)
                        } catch (_: RuntimeException) {
                            endInstall(R.string.update_manual, manual = true)
                        }
                    }
                    PackageInstaller.STATUS_SUCCESS -> endInstall(R.string.update_installed, abandon = false)
                    PackageInstaller.STATUS_FAILURE_ABORTED -> endInstall(R.string.update_cancelled)
                    else -> endInstall(R.string.update_manual, manual = true)
                }
            }
        }
        staged = prepared
        try {
            // Only the system holding this per-session, package-scoped PendingIntent can fill
            // in the status and confirmation Intent. This receiver is not exported.
            ContextCompat.registerReceiver(activity, receiver, IntentFilter(action), ContextCompat.RECEIVER_NOT_EXPORTED)
            resultReceiver = receiver
            val result = PendingIntent.getBroadcast(activity, 0, Intent(action).setPackage(activity.packageName),
                PendingIntent.FLAG_MUTABLE)
            callback = result
            installer.commit(prepared, result)
            main.postDelayed(timeout, SESSION_TIMEOUT_MS)
            status = R.string.update_confirm_system
            render()
        } catch (_: RuntimeException) {
            endInstall(R.string.update_manual, manual = true)
        }
    }

    @Suppress("DEPRECATION")
    private fun confirmation(result: Intent): Intent? = if (Build.VERSION.SDK_INT >= 33) {
        result.getParcelableExtra(Intent.EXTRA_INTENT, Intent::class.java)
    } else result.getParcelableExtra(Intent.EXTRA_INTENT)

    private fun endInstall(message: Int = 0, manual: Boolean = false, abandon: Boolean = true) {
        main.removeCallbacks(timeout)
        confirming = false
        resultReceiver?.let(activity::unregisterReceiver)
        resultReceiver = null
        callback?.cancel()
        callback = null
        staged?.let { if (abandon) installer.abandon(it) }
        staged = null
        if (message != 0) {
            status = message
            manualOnly = manual
            render()
        }
    }

    private fun render() {
        if (!active || !resumed || activity.isFinishing) return
        activity.setContentView(R.layout.wear_about)
        val current = runCatching { installer.installedVersion }.getOrDefault("").ifBlank { "—" }
        activity.requireViewById<TextView>(R.id.about_current).text = activity.getString(R.string.update_version, current)
        val release = candidate
        val busy = status in arrayOf(R.string.update_checking, R.string.update_downloading, R.string.update_confirm_system)
        activity.requireViewById<Switch>(R.id.update_include_beta).apply {
            isChecked = receivesBeta()
            isEnabled = staged == null && status != R.string.update_downloading &&
                status != R.string.update_confirm_system
            setOnCheckedChangeListener { button, checked ->
                if (button.isAttachedToWindow && button.isEnabled) setReceivesBeta(checked)
            }
        }
        activity.requireViewById<TextView>(R.id.update_version).apply {
            if (release == null) visibility = View.GONE
            else text = activity.getString(R.string.update_new, release.name)
        }
        activity.requireViewById<TextView>(R.id.update_status).apply {
            if (status == 0) visibility = View.GONE else setText(status)
            keepScreenOn = busy
        }
        activity.requireViewById<Button>(R.id.update_check).apply {
            visibility = if (release != null || busy) View.GONE else View.VISIBLE
            setOnClickListener { if (it.isAttachedToWindow) check() }
        }
        activity.requireViewById<Button>(R.id.update_apply).apply {
            visibility = if (release != null && !busy && !manualOnly) View.VISIBLE else View.GONE
            setOnClickListener { if (it.isAttachedToWindow) update() }
        }
        activity.requireViewById<TextView>(R.id.update_notes).apply {
            if (release?.notes.isNullOrBlank()) visibility = View.GONE else text = release?.notes
        }
    }

    companion object {
        private const val INSTALL_REQUEST = 19_472
        private const val SESSION_TIMEOUT_MS = 25_000L
        private const val STALE_FILE_MS = 30 * 60 * 1000L
    }
}
