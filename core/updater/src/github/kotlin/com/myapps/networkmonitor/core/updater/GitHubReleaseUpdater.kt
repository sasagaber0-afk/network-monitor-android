package com.myapps.networkmonitor.core.updater

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.content.pm.PackageManager
import android.os.Build
import com.myapps.networkmonitor.core.network.DirectIspHttpClient
import dagger.Binds
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.FileOutputStream
import java.security.MessageDigest
import java.util.Locale
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class GitHubReleaseUpdater @Inject constructor(
    @ApplicationContext private val context: Context,
    @DirectIspHttpClient private val httpClient: OkHttpClient,
    private val config: UpdaterConfig,
) : AppUpdater {
    override val isSelfUpdateSupported: Boolean = true

    private val json = Json { ignoreUnknownKeys = true }
    private val prefs by lazy { context.getSharedPreferences("nm_updater_cache", Context.MODE_PRIVATE) }
    internal var signatureVerifierOverrideForTests: ((File) -> Unit)? = null

    private fun isAllowedUpdateUrl(url: String): Boolean {
        val parsed = runCatching { java.net.URI(url) }.getOrNull() ?: return false
        val scheme = parsed.scheme?.lowercase(Locale.US) ?: return false
        if (scheme == "https") return true
        val host = parsed.host?.lowercase(Locale.US) ?: return false
        return config.manifestUrlOverride != null && scheme == "http" && host in setOf("127.0.0.1", "localhost")
    }

    override suspend fun checkForUpdate(forceRefresh: Boolean): UpdateCheckResult = withContext(Dispatchers.IO) {
        val manifestUrl = config.resolvedManifestUrl
        if (!isAllowedUpdateUrl(manifestUrl)) {
            return@withContext UpdateCheckResult.Failed("Update manifest URL must use HTTPS.")
        }
        val reqBuilder = Request.Builder().url(manifestUrl).get()
        val cachedEtag = if (!forceRefresh) prefs.getString(KEY_ETAG, null) else null
        if (!cachedEtag.isNullOrBlank()) {
            reqBuilder.header("If-None-Match", cachedEtag)
        }

        runCatching {
            httpClient.newCall(reqBuilder.build()).execute().use { resp ->
                if (resp.code == 304) {
                    val cachedJson = prefs.getString(KEY_MANIFEST_JSON, null)
                        ?: return@use UpdateCheckResult.UpToDate(config.currentVersionName)
                    val cachedManifest = json.decodeFromString<ReleaseManifest>(cachedJson)
                    return@use evaluateManifest(cachedManifest)
                }
                if (!resp.isSuccessful) {
                    return@use UpdateCheckResult.Failed("HTTP ${resp.code} checking updates")
                }
                val bodyStr = resp.body?.string().orEmpty()
                val manifest = json.decodeFromString<ReleaseManifest>(bodyStr)
                resp.header("ETag")?.let { etag ->
                    prefs.edit().putString(KEY_ETAG, etag).putString(KEY_MANIFEST_JSON, bodyStr).apply()
                }
                evaluateManifest(manifest)
            }
        }.getOrElse { ex ->
            UpdateCheckResult.Failed(ex.message ?: "Network error checking updates")
        }
    }

    private fun evaluateManifest(manifest: ReleaseManifest): UpdateCheckResult {
        if (!isValidSigningCertPin(manifest.signingCertSha256)) {
            return UpdateCheckResult.Failed("Release signing certificate fingerprint mismatch.")
        }
        if (manifest.minSdk > Build.VERSION.SDK_INT) {
            return UpdateCheckResult.UpToDate(config.currentVersionName)
        }
        return if (manifest.versionCode > config.currentVersionCode) {
            UpdateCheckResult.UpdateAvailable(manifest)
        } else {
            UpdateCheckResult.UpToDate(config.currentVersionName)
        }
    }

    override suspend fun downloadAndVerifyApk(
        manifest: ReleaseManifest,
        destDir: File,
        onProgress: (Long, Long) -> Unit,
    ): Result<File> = withContext(Dispatchers.IO) {
        if (!isValidSigningCertPin(manifest.signingCertSha256)) {
            return@withContext Result.failure(SecurityException("Untrusted release certificate fingerprint"))
        }
        if (!isAllowedUpdateUrl(manifest.downloadUrl)) {
            return@withContext Result.failure(SecurityException("APK download URL must use HTTPS"))
        }
        destDir.mkdirs()
        val rawName = manifest.apkFileName.ifBlank { "NetworkMonitor-v${manifest.versionName}.apk" }
        val safeName = File(rawName).name
        if (safeName.isBlank() || safeName != rawName || safeName.contains("..") || safeName.contains('/') || safeName.contains('\\')) {
            return@withContext Result.failure(SecurityException("Invalid APK filename: $rawName"))
        }
        val canonicalDest = destDir.canonicalFile
        val tempFile = File(canonicalDest, "$safeName.part")
        val finalFile = File(canonicalDest, safeName)
        if (finalFile.canonicalFile.parentFile != canonicalDest || tempFile.canonicalFile.parentFile != canonicalDest) {
            return@withContext Result.failure(SecurityException("Resolved APK path escapes update directory"))
        }
        tempFile.delete()
        finalFile.delete()

        runCatching {
            val req = Request.Builder().url(manifest.downloadUrl).get().build()
            httpClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) error("Download HTTP ${resp.code}")
                val body = resp.body ?: error("Empty response body")
                val total = body.contentLength()
                val digest = MessageDigest.getInstance("SHA-256")
                var downloaded = 0L
                val buf = ByteArray(16_384)
                body.byteStream().use { input ->
                    FileOutputStream(tempFile).use { output ->
                        while (true) {
                            val n = input.read(buf)
                            if (n < 0) break
                            digest.update(buf, 0, n)
                            output.write(buf, 0, n)
                            downloaded += n
                            onProgress(downloaded, total)
                        }
                    }
                }
                val actualSha = digest.digest().joinToString("") { "%02x".format(Locale.US, it) }
                val expectedSha = manifest.apkSha256.trim().lowercase(Locale.US)
                if (actualSha != expectedSha) {
                    tempFile.delete()
                    error("APK SHA-256 mismatch (expected $expectedSha, got $actualSha)")
                }
                val verifier = signatureVerifierOverrideForTests ?: ::verifyApkSigningCertificate
                verifier(tempFile)
                if (!tempFile.renameTo(finalFile)) {
                    tempFile.copyTo(finalFile, overwrite = true)
                    tempFile.delete()
                }
                finalFile
            }
        }.onFailure {
            tempFile.delete()
        }
    }

    @Suppress("DEPRECATION")
    internal fun verifyApkSigningCertificate(apkFile: File) {
        val pm = context.packageManager
        val flags = if (Build.VERSION.SDK_INT >= 28) {
            PackageManager.GET_SIGNING_CERTIFICATES
        } else {
            PackageManager.GET_SIGNATURES
        }
        val pkgInfo = pm.getPackageArchiveInfo(apkFile.absolutePath, flags)
            ?: throw SecurityException("Unable to inspect downloaded APK archive signature.")
        val sigs = if (Build.VERSION.SDK_INT >= 28) {
            pkgInfo.signingInfo?.apkContentsSigners
        } else {
            pkgInfo.signatures
        }
        if (sigs == null || sigs.size != 1) {
            throw SecurityException("Downloaded APK must carry exactly one valid signing certificate.")
        }
        val expected = config.expectedSigningCertSha256.trim().lowercase(Locale.US)
        val matched = sigs.all { sig ->
            val sha = MessageDigest.getInstance("SHA-256").digest(sig.toByteArray())
                .joinToString("") { "%02x".format(Locale.US, it) }
            sha == expected
        }
        if (!matched) {
            throw SecurityException("Downloaded APK signing key does not match pinned developer certificate.")
        }
    }

    override fun canInstallPackages(): Boolean =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            context.packageManager.canRequestPackageInstalls()
        } else {
            true
        }

    override fun installApk(apkFile: File): Result<Unit> = runCatching {
        if (!apkFile.exists()) error("APK file does not exist")
        val installer = context.packageManager.packageInstaller
        val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL)
        val sessionId = installer.createSession(params)
        installer.openSession(sessionId).use { session ->
            session.openWrite("base.apk", 0L, apkFile.length()).use { out ->
                apkFile.inputStream().use { it.copyTo(out) }
                session.fsync(out)
            }
            val callbackIntent = Intent(context, InstallStatusReceiver::class.java).apply {
                action = ACTION_INSTALL_STATUS
            }
            val flags = PendingIntent.FLAG_UPDATE_CURRENT or
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) PendingIntent.FLAG_MUTABLE else 0
            val pendingIntent = PendingIntent.getBroadcast(context, sessionId, callbackIntent, flags)
            session.commit(pendingIntent.intentSender)
        }
    }

    private fun isValidSigningCertPin(manifestPin: String): Boolean {
        val expected = config.expectedSigningCertSha256.trim().lowercase(Locale.US)
        val actual = manifestPin.trim().lowercase(Locale.US)
        return expected.isNotEmpty() && actual == expected
    }

    companion object {
        const val ACTION_INSTALL_STATUS = "com.myapps.networkmonitor.INSTALL_STATUS"
        private const val KEY_ETAG = "etag"
        private const val KEY_MANIFEST_JSON = "manifest_json"
    }
}

class InstallStatusReceiver : BroadcastReceiver() {
    @Suppress("DEPRECATION")
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != GitHubReleaseUpdater.ACTION_INSTALL_STATUS) return
        val status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)
        if (status == PackageInstaller.STATUS_PENDING_USER_ACTION) {
            val confirmIntent: Intent? = if (Build.VERSION.SDK_INT >= 33) {
                intent.getParcelableExtra(Intent.EXTRA_INTENT, Intent::class.java)
            } else {
                intent.getParcelableExtra(Intent.EXTRA_INTENT)
            }
            if (confirmIntent != null) {
                confirmIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                runCatching { context.startActivity(confirmIntent) }
            }
        }
    }
}

@Module
@InstallIn(SingletonComponent::class)
abstract class UpdaterFlavorModule {
    @Binds
    @Singleton
    abstract fun bindAppUpdater(impl: GitHubReleaseUpdater): AppUpdater
}
