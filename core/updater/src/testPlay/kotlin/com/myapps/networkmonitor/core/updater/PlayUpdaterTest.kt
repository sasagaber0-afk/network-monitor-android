package com.myapps.networkmonitor.core.updater

import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class PlayUpdaterTest {
    @Test
    fun `Play flavor disables self-updates cleanly`() = runTest {
        val updater = NoOpPlayUpdater()
        assertFalse(updater.isSelfUpdateSupported)
        assertFalse(updater.canInstallPackages())
        assertTrue(updater.checkForUpdate() is UpdateCheckResult.Disabled)
        val manifest = ReleaseManifest("1.0.0", 1, "v1.0.0", 26, "a.apk", 10L, "0", "0", "https://x")
        assertTrue(updater.downloadAndVerifyApk(manifest, File(".")).isFailure)
    }
}
