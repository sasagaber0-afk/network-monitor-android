package com.myapps.networkmonitor.core.network

import android.net.Network
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import okhttp3.OkHttpClient
import java.net.Proxy
import java.util.concurrent.TimeUnit
import javax.inject.Qualifier
import javax.inject.Singleton

@Qualifier
@Retention(AnnotationRetention.BINARY)
annotation class DirectIspHttpClient

@Qualifier
@Retention(AnnotationRetention.BINARY)
annotation class RouterLanHttpClient

@Singleton
class DirectHttpClientFactory {
    fun buildLanRouterClient(wifiNetwork: Network? = null): OkHttpClient =
        OkHttpClient.Builder()
            .proxy(Proxy.NO_PROXY)
            .connectTimeout(2500, TimeUnit.MILLISECONDS)
            .readTimeout(5000, TimeUnit.MILLISECONDS)
            .writeTimeout(5000, TimeUnit.MILLISECONDS)
            .retryOnConnectionFailure(false)
            .followRedirects(false)
            .apply {
                if (wifiNetwork != null) {
                    socketFactory(wifiNetwork.socketFactory)
                }
            }
            .build()

    fun buildDirectInternetClient(): OkHttpClient =
        OkHttpClient.Builder()
            .proxy(Proxy.NO_PROXY)
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(20, TimeUnit.SECONDS)
            .writeTimeout(20, TimeUnit.SECONDS)
            .build()
}

@Module
@InstallIn(SingletonComponent::class)
object NetworkModule {
    @Provides
    @Singleton
    fun provideDirectHttpClientFactory(): DirectHttpClientFactory = DirectHttpClientFactory()

    @Provides
    @Singleton
    @DirectIspHttpClient
    fun provideDirectIspClient(factory: DirectHttpClientFactory): OkHttpClient =
        factory.buildDirectInternetClient()

    @Provides
    @Singleton
    @RouterLanHttpClient
    fun provideRouterLanClient(factory: DirectHttpClientFactory): OkHttpClient =
        factory.buildLanRouterClient()
}
