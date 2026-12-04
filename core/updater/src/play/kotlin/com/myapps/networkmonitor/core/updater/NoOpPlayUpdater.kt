package com.myapps.networkmonitor.core.updater

import dagger.Binds
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import java.io.File
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class NoOpPlayUpdater @Inject constructor() : AppUpdater {
    override val isSelfUpdateSupported: Boolean = false

    override suspend fun checkForUpdate(forceRefresh: Boolean): UpdateCheckResult =
        UpdateCheckResult.Disabled("Updates are managed via Google Play Store.")

    override suspend fun downloadAndVerifyApk(
        manifest: ReleaseManifest,
        destDir: File,
        onProgress: (Long, Long) -> Unit,
    ): Result<File> = Result.failure(UnsupportedOperationException("Self-update disabled in Play flavor"))

    override fun canInstallPackages(): Boolean = false

    override fun installApk(apkFile: File): Result<Unit> =
        Result.failure(UnsupportedOperationException("Self-update disabled in Play flavor"))
}

@Module
@InstallIn(SingletonComponent::class)
abstract class UpdaterFlavorModule {
    @Binds
    @Singleton
    abstract fun bindAppUpdater(impl: NoOpPlayUpdater): AppUpdater
}
