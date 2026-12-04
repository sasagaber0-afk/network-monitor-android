package com.myapps.networkmonitor.core.updater

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.myapps.networkmonitor.core.network.DirectHttpClientFactory
import kotlinx.coroutines.test.runTest
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.File
import java.security.MessageDigest
import java.util.Locale

@RunWith(RobolectricTestRunner::class)
class GitHubReleaseUpdaterTest {
    private val pinnedCert = "29dc0bee8201c37a21d14869964254c70d251d21de0b9364187136eb609fb688"

    @Test
    fun `conditional ETag 304 caches manifest and SHA-256 verification catches tampering`() = runTest {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val apkBytes = "FAKE-APK-BINARY-PAYLOAD-0123456789".toByteArray()
        val expectedSha = MessageDigest.getInstance("SHA-256").digest(apkBytes)
            .joinToString("") { "%02x".format(Locale.US, it) }

        val server = MockWebServer()
        var manifestCalls = 0
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val p = request.path ?: ""
                return when {
                    p == "/version.json" -> {
                        manifestCalls++
                        if (request.getHeader("If-None-Match") == "\"v2-etag\"") {
                            MockResponse().setResponseCode(304)
                        } else {
                            MockResponse()
                                .addHeader("ETag", "\"v2-etag\"")
                                .setBody(
                                    """{"versionName":"1.2.0","versionCode":1020000,"tag":"v1.2.0","minSdk":26,"apkFileName":"NetworkMonitor-v1.2.0.apk","apkSizeBytes":${apkBytes.size},"apkSha256":"$expectedSha","signingCertSha256":"$pinnedCert","downloadUrl":"${server.url("/app.apk")}"}"""
                                )
                        }
                    }
                    p == "/app.apk" -> MockResponse().setBody(okio.Buffer().write(apkBytes))
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }
        server.start()
        try {
            val updater = GitHubReleaseUpdater(
                context = ctx,
                httpClient = DirectHttpClientFactory().buildDirectInternetClient(),
                config = UpdaterConfig(
                    githubRepo = "sasagaber0-afk/network-monitor-android",
                    currentVersionName = "1.0.0",
                    currentVersionCode = 1_000_000,
                    expectedSigningCertSha256 = pinnedCert,
                    manifestUrlOverride = server.url("/version.json").toString(),
                ),
            )
            assertTrue(updater.isSelfUpdateSupported)

            val firstCheck = updater.checkForUpdate(forceRefresh = false)
            assertTrue(firstCheck is UpdateCheckResult.UpdateAvailable)
            val secondCheck = updater.checkForUpdate(forceRefresh = false)
            assertTrue(secondCheck is UpdateCheckResult.UpdateAvailable)
            assertEquals(2, manifestCalls)

            val manifest = (firstCheck as UpdateCheckResult.UpdateAvailable).manifest
            val destDir = File(ctx.cacheDir, "update-test").apply { deleteRecursively() }

            // Clean SHA-256 passes
            val goodRes = updater.downloadAndVerifyApk(manifest, destDir)
            assertTrue(goodRes.isSuccess)
            assertEquals(apkBytes.size.toLong(), goodRes.getOrThrow().length())

            // Tampered SHA-256 MUST fail and delete file
            val badManifest = manifest.copy(apkSha256 = "0".repeat(64))
            val badRes = updater.downloadAndVerifyApk(badManifest, destDir)
            assertTrue(badRes.isFailure)

            // Untrusted signing cert pin MUST fail check
            val evilServer = MockWebServer()
            evilServer.enqueue(
                MockResponse().setBody(
                    """{"versionName":"9.9.9","versionCode":9999999,"tag":"v9.9.9","apkSha256":"$expectedSha","signingCertSha256":"deadbeef","downloadUrl":"https://evil.invalid/a.apk"}"""
                )
            )
            evilServer.start()
            try {
                val evilUpdater = GitHubReleaseUpdater(
                    ctx,
                    DirectHttpClientFactory().buildDirectInternetClient(),
                    UpdaterConfig("a/b", "1.0.0", 1_000_000, pinnedCert, evilServer.url("/v.json").toString()),
                )
                assertTrue(evilUpdater.checkForUpdate(forceRefresh = true) is UpdateCheckResult.Failed)
            } finally {
                evilServer.shutdown()
            }
        } finally {
            server.shutdown()
        }
    }
}
