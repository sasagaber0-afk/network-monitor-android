package com.myapps.networkmonitor.core.security

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class InMemorySecretVaultTest {
    @Test
    fun `secret vault stores retrieves and clears entries`() {
        val vault = InMemorySecretVault()
        vault.putSecret("router.192.168.8.1", "pass-placeholder")
        assertEquals("pass-placeholder", vault.getSecret("router.192.168.8.1"))
        vault.deleteSecret("router.192.168.8.1")
        assertNull(vault.getSecret("router.192.168.8.1"))
    }
}
