package com.hereliesaz.guillotine.update

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.content.FileProvider
import com.hereliesaz.guillotine.BuildConfig
import com.hereliesaz.aznavrail.updates.AzUpdateChecker
import com.hereliesaz.aznavrail.updates.AzGitHubFeed
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

/**
 * Self-update for the direct-download (github) build. Compares this build's [BuildConfig.VERSION_NAME]
 * against the `.apk` asset attached to the latest GitHub Release; if newer, downloads it and hands it
 * to the system package installer. The Play build never uses this (Play policy forbids self-updating
 * APKs, and Play delivers its own updates). All network work runs off the main thread and fails soft.
 */
object AndroidUpdater {

    /** A newer release available to install. */
    data class Available(
        val version: String,
        val notes: String,
        val htmlUrl: String,
        val asset: ReleaseAsset,
    )

    /**
     * Outcome of [check]. Distinguishes "up to date" from "couldn't tell" — a manual check used to
     * report "You're on the latest version" when it was merely offline.
     */
    sealed interface CheckResult {
        data object UpToDate : CheckResult
        data class Update(val available: Available) : CheckResult
        data class Failed(val reason: String) : CheckResult
    }

    /** Check published Android assets through AzNavRail, keeping the Android version namespace. */
    suspend fun check(context: Context): CheckResult = withContext(Dispatchers.IO) {
        when (val feed = AzUpdateChecker.readGitHubReleases(context, "HereLiesAz/Guillotine")) {
            is AzGitHubFeed.Failed -> CheckResult.Failed(feed.reason)
            AzGitHubFeed.Skipped -> CheckResult.Failed("Updates are managed by this build's store.")
            is AzGitHubFeed.Loaded -> {
                val candidates = feed.releases.flatMap { release ->
                    release.assets.map { asset ->
                        val info = ReleaseInfo(release.tag, release.tag, release.notes, release.pageUrl, listOf(
                            ReleaseAsset(asset.name, asset.downloadUrl, asset.size,
                                asset.digest?.removePrefix("sha256:")?.lowercase()?.takeIf { it.matches(Regex("[0-9a-f]{64}")) })
                        ))
                        classify(info, BuildConfig.VERSION_NAME)
                    }
                }
                val updates = candidates.filterIsInstance<CheckResult.Update>()
                updates.maxWithOrNull(Comparator { a, b ->
                    UpdateChecker.compareVersions(a.available.version, b.available.version)
                }) ?: if (candidates.any { it is CheckResult.UpToDate }) CheckResult.UpToDate
                    else CheckResult.Failed("No comparable Android APK in the published releases.")
            }
        }
    }

    /** Pure decision behind [check]; [release] is null when the fetch failed. */
    internal fun classify(release: ReleaseInfo?, currentVersion: String): CheckResult {
        if (release == null) return CheckResult.Failed("Couldn't reach GitHub to check for updates.")
        val apk = release.asset { it.endsWith(".apk", ignoreCase = true) }
            ?: return CheckResult.Failed("The latest release has no APK to compare against.")
        val latest = UpdateChecker.versionIn(apk.name)
            ?: return CheckResult.Failed("Couldn't read the version of the latest release.")
        return if (UpdateChecker.isNewer(current = currentVersion, latest = latest)) {
            CheckResult.Update(Available(latest, release.notes, release.htmlUrl, apk))
        } else {
            CheckResult.UpToDate
        }
    }

    /**
     * Download [a]'s APK into `cacheDir/updates` (cleared first so old APKs don't pile up), reporting
     * progress in 0..1. Returns the downloaded file, or null on failure.
     */
    suspend fun download(context: Context, a: Available, onProgress: (Float) -> Unit): File? =
        withContext(Dispatchers.IO) {
            val dir = File(context.cacheDir, "updates").apply { mkdirs() }
            dir.listFiles()?.forEach { it.delete() }
            val dest = File(dir, a.asset.name.ifBlank { "guillotine-update.apk" })
            val ok = UpdateChecker.download(a.asset.downloadUrl, dest) { read, total ->
                if (total > 0) onProgress((read.toFloat() / total).coerceIn(0f, 1f))
            }
            if (!ok) {
                null
            } else {
                // Same gap the desktop updater had: the APK went straight to the package installer with
                // nothing checked. A file that fails is deleted, since the next run clears this dir only
                // *before* downloading and a leftover bad APK is what must never reach the installer.
                when (val v = UpdateChecker.verify(dest, a.asset)) {
                    is UpdateVerification.Failed -> {
                        lastVerification = v
                        dest.delete()
                        null
                    }
                    else -> {
                        lastVerification = v
                        dest
                    }
                }
            }
        }

    /**
     * How the last [download] verified. `SizeOnly` means the release published no digest to check
     * against — installable, but not something to call verified.
     */
    @Volatile
    var lastVerification: UpdateVerification? = null
        private set

    /** True if the OS will let us launch a package-install intent without first visiting Settings. */
    fun canInstall(context: Context): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.O || context.packageManager.canRequestPackageInstalls()

    /** Open the system "install unknown apps" screen for this app so the user can grant the permission. */
    fun requestInstallPermission(context: Context) {
        context.startActivity(
            Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${context.packageName}"))
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
        )
    }

    /** Hand [file] to the system package installer via the update FileProvider. */
    fun install(context: Context, file: File) {
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.updateprovider", file)
        context.startActivity(
            Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, "application/vnd.android.package-archive")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
            },
        )
    }
}
