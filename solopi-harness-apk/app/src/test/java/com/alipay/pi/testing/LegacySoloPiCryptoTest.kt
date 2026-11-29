package com.alipay.pi.testing

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import javax.crypto.Cipher
import javax.crypto.spec.SecretKeySpec

class LegacySoloPiCryptoTest {
    @Test
    fun decryptsOnlyWithAnExplicitSeed() {
        val seed = "legacy-test-fixture"
        val cipher = Cipher.getInstance("AES/ECB/PKCS5Padding").apply {
            init(Cipher.ENCRYPT_MODE, SecretKeySpec(LegacySoloPiCrypto.deriveKey(seed), "AES"))
        }
        val ciphertext = cipher.doFinal("hello".toByteArray()).joinToString("") { "%02X".format(it) }
        assertThrows(IllegalArgumentException::class.java) { LegacySoloPiCrypto.decrypt(ciphertext) }
        assertEquals("hello", LegacySoloPiCrypto.decrypt(ciphertext, seed))
    }
}
