package com.myapps.networkmonitor.core.security

import android.content.Context
import android.content.SharedPreferences
import android.util.Base64
import com.google.crypto.tink.Aead
import com.google.crypto.tink.KeyTemplates
import com.google.crypto.tink.RegistryConfiguration
import com.google.crypto.tink.aead.AeadConfig
import com.google.crypto.tink.integration.android.AndroidKeysetManager
import dagger.Binds
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Hardware-backed credential vault storing router passwords, Vodafone OAuth tokens,
 * cookies, cURL headers, Telegram bot tokens, and Cloudflare API secrets cleanly outside plaintext SQLite.
 */
interface SecretVault {
    fun putSecret(key: String, value: String)
    fun getSecret(key: String): String?
    fun deleteSecret(key: String)
    fun clearAll()
}

@Singleton
class TinkSecretVault @Inject constructor(
    @ApplicationContext private val context: Context,
) : SecretVault {

    private val prefs: SharedPreferences by lazy {
        context.getSharedPreferences(SECRET_DATA_PREFS, Context.MODE_PRIVATE)
    }

    private val aead: Aead by lazy {
        AeadConfig.register()
        val keysetHandle = AndroidKeysetManager.Builder()
            .withSharedPref(context, KEYSET_NAME, KEYSET_PREFS)
            .withKeyTemplate(KeyTemplates.get("AES256_GCM"))
            .withMasterKeyUri(MASTER_KEY_URI)
            .build()
            .keysetHandle
        keysetHandle.getPrimitive(RegistryConfiguration.get(), Aead::class.java)
    }

    override fun putSecret(key: String, value: String) {
        if (value.isEmpty()) {
            deleteSecret(key)
            return
        }
        val associatedData = key.toByteArray(Charsets.UTF_8)
        val ciphertext = aead.encrypt(value.toByteArray(Charsets.UTF_8), associatedData)
        val encoded = Base64.encodeToString(ciphertext, Base64.NO_WRAP)
        prefs.edit().putString(key, encoded).apply()
    }

    override fun getSecret(key: String): String? {
        val encoded = prefs.getString(key, null) ?: return null
        return runCatching {
            val ciphertext = Base64.decode(encoded, Base64.NO_WRAP)
            val plaintext = aead.decrypt(ciphertext, key.toByteArray(Charsets.UTF_8))
            String(plaintext, Charsets.UTF_8)
        }.getOrNull()
    }

    override fun deleteSecret(key: String) {
        prefs.edit().remove(key).apply()
    }

    override fun clearAll() {
        prefs.edit().clear().apply()
    }

    companion object {
        private const val KEYSET_NAME = "nm_master_keyset"
        private const val KEYSET_PREFS = "nm_tink_keyset_prefs"
        private const val SECRET_DATA_PREFS = "nm_encrypted_secrets"
        private const val MASTER_KEY_URI = "android-keystore://nm_master_aes_key"

        fun routerPasswordKey(gatewayKey: String): String = "router.hilink.$gatewayKey"
        fun vodafoneAccountSecretKey(accountKey: String): String = "vodafone.secrets.$accountKey"
        fun ispCurlSecretKey(networkId: String): String = "isp.curl.$networkId"
        fun telegramBotTokenKey(accountKey: String): String = "companion.telegram.$accountKey"
        fun cloudflareSecretKey(accountKey: String): String = "companion.cloudflare.$accountKey"
    }
}

class InMemorySecretVault : SecretVault {
    private val map = linkedMapOf<String, String>()

    @Synchronized
    override fun putSecret(key: String, value: String) {
        if (value.isEmpty()) map.remove(key) else map[key] = value
    }

    @Synchronized
    override fun getSecret(key: String): String? = map[key]

    @Synchronized
    override fun deleteSecret(key: String) {
        map.remove(key)
    }

    @Synchronized
    override fun clearAll() {
        map.clear()
    }
}

@Module
@InstallIn(SingletonComponent::class)
abstract class SecurityModule {
    @Binds
    @Singleton
    abstract fun bindSecretVault(impl: TinkSecretVault): SecretVault
}
