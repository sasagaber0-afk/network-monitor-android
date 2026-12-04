package com.myapps.networkmonitor.core.updater

import android.content.Context
import androidx.hilt.work.HiltWorker
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import dagger.assisted.Assisted
import dagger.assisted.AssistedInject
import kotlinx.serialization.Serializable
import java.io.File

@Serializable
data class ReleaseManifest(
    val versionName: String,
    val versionCode: Int,
    val tag: String,
    val minSdk: Int = 26,
    val apkFileName: String = "",
    val apkSizeBytes: Long = 0L,
    val apkSha256: String,
    val signingCertSha256: String,
    val downloadUrl: String,
    val publishedAtUtc: String = "",
    val releaseNotesMarkdown: String = "",
)

data class UpdaterConfig(
    val githubRepo: String,
    val currentVersionName: String,
    val currentVersionCode: Int,
    val expectedSigningCertSha256: String,
    val manifestUrlOverride: String? = null,
) {
    val resolvedManifestUrl: String
        get() = manifestUrlOverride?.takeIf { it.isNotBlank() }
            ?: "https://github.com/$githubRepo/releases/latest/download/version.json"
}

sealed class UpdateCheckResult {
    data class UpToDate(val currentVersion: String) : UpdateCheckResult()
    data class UpdateAvailable(val manifest: ReleaseManifest) : UpdateCheckResult()
    data class Disabled(val reason: String) : UpdateCheckResult()
    data class Failed(val errorMessage: String) : UpdateCheckResult()
}

interface AppUpdater {
    val isSelfUpdateSupported: Boolean

    suspend fun checkForUpdate(forceRefresh: Boolean = false): UpdateCheckResult

    suspend fun downloadAndVerifyApk(
        manifest: ReleaseManifest,
        destDir: File,
        onProgress: (bytesDownloaded: Long, totalBytes: Long) -> Unit = { _, _ -> },
    ): Result<File>

    fun canInstallPackages(): Boolean

    fun installApk(apkFile: File): Result<Unit>
}

@HiltWorker
class UpdateCheckWorker @AssistedInject constructor(
    @Assisted appContext: Context,
    @Assisted params: WorkerParameters,
    private val updater: AppUpdater,
) : CoroutineWorker(appContext, params) {
    override suspend fun doWork(): Result {
        if (!updater.isSelfUpdateSupported) return Result.success()
        return when (updater.checkForUpdate(forceRefresh = false)) {
            is UpdateCheckResult.Failed -> Result.retry()
            else -> Result.success()
        }
    }

    companion object {
        const val WORK_NAME = "nm_periodic_update_check"
    }
}
