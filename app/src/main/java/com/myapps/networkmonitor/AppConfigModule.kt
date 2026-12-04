package com.myapps.networkmonitor

import com.myapps.networkmonitor.core.updater.UpdaterConfig
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import javax.inject.Singleton

@Module
@InstallIn(SingletonComponent::class)
object AppConfigModule {
    @Provides
    @Singleton
    fun provideUpdaterConfig(): UpdaterConfig = UpdaterConfig(
        githubRepo = BuildConfig.GITHUB_REPO,
        currentVersionName = BuildConfig.VERSION_NAME,
        currentVersionCode = BuildConfig.VERSION_CODE,
        expectedSigningCertSha256 = BuildConfig.EXPECTED_SIGNING_CERT_SHA256,
    )
}
