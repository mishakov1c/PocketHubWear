package dev.mishakov.pockethub.wear

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.FeatureInfo
import android.content.pm.PackageInfo
import android.content.pm.PackageInstaller
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.UserManager
import android.provider.Settings
import java.io.File

internal enum class InstallAccess { ALLOWED, NEEDS_PERMISSION, UNAVAILABLE }

internal data class StagedWearUpdate(val id: Int, val versionCode: Long)

internal interface WearUpdateInstaller {
    val installedVersion: String
    fun access(): InstallAccess
    fun permissionIntent(): Intent
    fun stage(candidate: WearUpdate, apk: File): StagedWearUpdate
    fun commit(staged: StagedWearUpdate, callback: PendingIntent)
    fun abandon(staged: StagedWearUpdate)
}

/** Ordinary Android installer only: no elevated privileges, silent updates or Settings bypass. */
internal class SystemWearInstaller(
    private val context: Context,
) : WearUpdateInstaller {
    private val pm get() = context.packageManager
    private val installer get() = pm.packageInstaller

    override val installedVersion: String get() = installed().versionName.orEmpty()

    override fun access(): InstallAccess = try {
        val user = context.getSystemService(UserManager::class.java)
        if (!pm.hasSystemFeature(PackageManager.FEATURE_WATCH) ||
            (context.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0 ||
            user?.hasUserRestriction(UserManager.DISALLOW_INSTALL_APPS) == true ||
            user?.hasUserRestriction(UserManager.DISALLOW_INSTALL_UNKNOWN_SOURCES) == true ||
            user?.hasUserRestriction(UserManager.DISALLOW_INSTALL_UNKNOWN_SOURCES_GLOBALLY) == true
        ) {
            InstallAccess.UNAVAILABLE
        } else if (pm.canRequestPackageInstalls()) {
            InstallAccess.ALLOWED
        } else {
            InstallAccess.NEEDS_PERMISSION
        }
    } catch (_: RuntimeException) {
        InstallAccess.UNAVAILABLE
    }

    override fun permissionIntent() = Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
        Uri.fromParts("package", context.packageName, null))

    override fun stage(candidate: WearUpdate, apk: File): StagedWearUpdate {
        require(access() == InstallAccess.ALLOWED)
        require(apk.length() == candidate.size.toLong() && candidate.size in 1..WearUpdate.MAX_APK_BYTES)
        val parsed = archive(apk) ?: error("Cannot read APK")
        val current = installed()
        require(isNewOfficialWearArchive(current, parsed, candidate.name))
        val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL).apply {
            setAppPackageName(context.packageName)
            setSize(apk.length())
            setInstallReason(PackageManager.INSTALL_REASON_USER)
            if (Build.VERSION.SDK_INT >= 31) setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_REQUIRED)
            if (Build.VERSION.SDK_INT >= 33) setPackageSource(PackageInstaller.PACKAGE_SOURCE_DOWNLOADED_FILE)
        }
        val id = installer.createSession(params)
        val stage = StagedWearUpdate(id, parsed.longVersionCode)
        try {
            installer.openSession(id).use { session ->
                session.openWrite("base.apk", 0, apk.length()).use { stream ->
                    apk.inputStream().use { input ->
                        val buffer = ByteArray(16_384)
                        while (true) {
                            check(!Thread.currentThread().isInterrupted)
                            val count = input.read(buffer)
                            if (count < 0) break
                            stream.write(buffer, 0, count)
                        }
                    }
                    session.fsync(stream)
                }
            }
            return stage
        } catch (failure: Exception) {
            abandon(stage)
            throw failure
        }
    }

    override fun commit(staged: StagedWearUpdate, callback: PendingIntent) {
        require(access() == InstallAccess.ALLOWED && staged.versionCode > installed().longVersionCode)
        installer.openSession(staged.id).use { it.commit(callback.intentSender) }
    }

    override fun abandon(staged: StagedWearUpdate) {
        try {
            installer.abandonSession(staged.id)
        } catch (_: RuntimeException) {
            // It was already cancelled, completed or abandoned by Android.
        }
    }

    @Suppress("DEPRECATION")
    private fun installed(): PackageInfo = if (Build.VERSION.SDK_INT >= 33) {
        pm.getPackageInfo(context.packageName, PackageManager.PackageInfoFlags.of(PackageManager.GET_SIGNING_CERTIFICATES.toLong()))
    } else pm.getPackageInfo(context.packageName, PackageManager.GET_SIGNING_CERTIFICATES)

    @Suppress("DEPRECATION")
    private fun archive(apk: File): PackageInfo? {
        val flags = PackageManager.GET_SIGNING_CERTIFICATES or PackageManager.GET_CONFIGURATIONS or
            PackageManager.GET_META_DATA or PackageManager.GET_ACTIVITIES
        return if (Build.VERSION.SDK_INT >= 33) {
            pm.getPackageArchiveInfo(apk.absolutePath, PackageManager.PackageInfoFlags.of(flags.toLong()))
        } else pm.getPackageArchiveInfo(apk.absolutePath, flags)
    }

    companion object {
        internal fun isNewOfficialWearArchive(current: PackageInfo, actual: PackageInfo, name: String): Boolean {
            if (current.packageName.isNullOrBlank() || current.packageName != actual.packageName ||
                actual.versionName != name || actual.longVersionCode <= current.longVersionCode
            ) return false
            val currentVersion = WearVersion.parse(current.versionName.orEmpty()) ?: return false
            val offered = WearVersion.parse(name) ?: return false
            if (offered <= currentVersion) return false
            val app = actual.applicationInfo ?: return false
            if (app.minSdkVersion > Build.VERSION.SDK_INT || (app.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0 ||
                app.metaData?.getBoolean("com.google.android.wearable.standalone", false) != true
            ) return false
            if (actual.reqFeatures.orEmpty().none {
                    it.name == PackageManager.FEATURE_WATCH && (it.flags and FeatureInfo.FLAG_REQUIRED) != 0
                } || actual.activities.orEmpty().none {
                    it.name == WearActivity::class.java.name && it.exported
                }) return false
            val installedSigner = current.signingInfo?.apkContentsSigners?.singleOrNull() ?: return false
            val offeredSigner = actual.signingInfo?.apkContentsSigners?.singleOrNull() ?: return false
            return installedSigner == offeredSigner
        }
    }
}
