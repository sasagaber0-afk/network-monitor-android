package com.myapps.networkmonitor.core.security

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.google.crypto.tink.Aead
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.security.GeneralSecurityException

@RunWith(RobolectricTestRunner::class)
class TinkSecretVaultResilienceTests {

    private class FakeReversibleAead : Aead {
        override fun encrypt(plaintext: ByteArray, associatedData: ByteArray): ByteArray {
            val mask = associatedData.fold(0x5A) { acc, b -> acc xor b.toInt() }.toByte()
            return ByteArray(plaintext.size + 1) { idx ->
                if (idx == 0) mask else (plaintext[idx - 1].toInt() xor mask.toInt()).toByte()
            }
        }

        override fun decrypt(ciphertext: ByteArray, associatedData: ByteArray): ByteArray {
            if (ciphertext.isEmpty()) throw GeneralSecurityException("Empty ciphertext")
            val expectedMask = associatedData.fold(0x5A) { acc, b -> acc xor b.toInt() }.toByte()
            if (ciphertext[0] != expectedMask) throw GeneralSecurityException("AAD mismatch")
            return ByteArray(ciphertext.size - 1) { idx ->
                (ciphertext[idx + 1].toInt() xor expectedMask.toInt()).toByte()
            }
        }
    }

    @Test
    fun `Scenario 3 and 4 - Missing credentials and corrupted ciphertext return null without crashing`() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val vault = TinkSecretVault(ctx).apply {
            aeadFactory = { FakeReversibleAead() }
        }

        assertNull(vault.getSecret("non_existent_key"))
        vault.deleteSecret("non_existent_key")

        // Write invalid base64 & truncated ciphertext directly into backing SharedPreferences
        val rawPrefs = ctx.getSharedPreferences("nm_encrypted_secrets", Context.MODE_PRIVATE)
        rawPrefs.edit()
            .putString("corrupt_b64", "!!!invalid-base64%%%")
            .putString("corrupt_cipher", "")
            .commit()

        assertNull(vault.getSecret("corrupt_b64"))
        assertNull(vault.getSecret("corrupt_cipher"))
    }

    @Test
    fun `Scenario 4 - Corrupted Keystore keyset resets only Tink prefs and recovers cleanly`() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        ctx.getSharedPreferences("nm_tink_keyset_prefs", Context.MODE_PRIVATE)
            .edit().putString("nm_master_keyset", "CORRUPTED_KEYSET_XML").commit()
        ctx.getSharedPreferences("nm_encrypted_secrets", Context.MODE_PRIVATE)
            .edit().putString("old_key", "STALE_CIPHERTEXT").commit()

        var attempts = 0
        val vault = TinkSecretVault(ctx).apply {
            aeadFactory = {
                attempts++
                if (attempts == 1) {
                    throw GeneralSecurityException("AndroidKeyStore key invalidated")
                }
                FakeReversibleAead()
            }
        }

        vault.putSecret("router.hilink.192.168.8.1", "super_secret_pw")
        assertEquals(2, attempts)
        assertTrue(vault.isVaultAvailable())
        assertEquals("super_secret_pw", vault.getSecret("router.hilink.192.168.8.1"))
        assertNull(vault.getSecret("old_key"))
        assertNull(
            ctx.getSharedPreferences("nm_tink_keyset_prefs", Context.MODE_PRIVATE)
                .getString("nm_master_keyset", null),
        )
    }

    @Test
    fun `Scenario 4 - Permanent Keystore unavailability degrades safely without throwing on startup`() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val vault = TinkSecretVault(ctx).apply {
            aeadFactory = { throw GeneralSecurityException("No AndroidKeyStore provider") }
        }

        assertFalse(vault.isVaultAvailable())
        vault.putSecret("vodafone.secrets.vodafone_egypt", "{\"token\":\"abc\"}")
        assertNull(vault.getSecret("vodafone.secrets.vodafone_egypt"))
        vault.deleteSecret("vodafone.secrets.vodafone_egypt")
        vault.clearAll()
    }
}
