package com.dekhbhaal.app.core

import android.security.keystore.KeyPermanentlyInvalidatedException
import com.dekhbhaal.app.data.prefs.InMemoryPreferencesDataStore
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.security.GeneralSecurityException
import java.security.KeyStoreException

private class FakeXorCipher : KeystoreCipher {
    var failReadsWith: GeneralSecurityException? = null
    var failWritesWith: GeneralSecurityException? = null

    override fun encrypt(plaintext: ByteArray): ByteArray {
        failWritesWith?.let { throw it }
        return plaintext.map { (it.toInt() xor 0x5A).toByte() }.toByteArray()
    }

    override fun decrypt(ciphertext: ByteArray): ByteArray {
        failReadsWith?.let { throw it }
        return ciphertext.map { (it.toInt() xor 0x5A).toByte() }.toByteArray()
    }
}

class KeystoreCredentialStoreTest {

    @Test
    fun roundTripsCredentialsAndPreservesPendingRecoveryUntilCleared() = runTest {
        val cipher = FakeXorCipher()
        val store = KeystoreCredentialStore(InMemoryPreferencesDataStore(), cipher)

        store.savePendingSetupRecovery("idemp-1", "secret-xyz-1234567890").getOrThrow()
        store.updateCredentials {
            it.copy(
                deviceToken = "dev-tok",
                deviceTokenExpiresAtMs = 1000L,
                ownerToken = "own-tok",
                ownerTokenExpiresAtMs = 2000L,
            )
        }.getOrThrow()

        val beforeClear = store.readCredentials().getOrThrow()
        assertEquals("idemp-1", beforeClear.pendingSetupIdempotencyKey)
        assertEquals("secret-xyz-1234567890", beforeClear.pendingSetupRecoverySecret)
        assertEquals("dev-tok", beforeClear.deviceToken)
        assertEquals("own-tok", beforeClear.ownerToken)

        store.clearPendingSetupRecovery().getOrThrow()
        val afterClear = store.readCredentials().getOrThrow()
        assertNull(afterClear.pendingSetupIdempotencyKey)
        assertNull(afterClear.pendingSetupRecoverySecret)
        assertEquals("dev-tok", afterClear.deviceToken)
        assertEquals("own-tok", afterClear.ownerToken)
    }

    @Test
    fun returnsFailureInsteadOfCrashingWhenKeystoreKeyIsUnavailableOrInvalidated() = runTest {
        val cipher = FakeXorCipher()
        val ds = InMemoryPreferencesDataStore()
        val store = KeystoreCredentialStore(ds, cipher)

        store.saveCredentials(StoredCredentials(deviceToken = "dev-1", ownerToken = "own-1")).getOrThrow()

        cipher.failReadsWith = KeyPermanentlyInvalidatedException("key invalidated")
        val failedRead = store.readCredentials()
        assertTrue(failedRead.isFailure)
        assertTrue(failedRead.exceptionOrNull() is SecureStorageException)

        // Quarantine clears unreadable ciphertext safely so user can re-authenticate without crash.
        cipher.failReadsWith = null
        store.quarantineCorruptedData().getOrThrow()
        val emptyAfter = store.readCredentials().getOrThrow()
        assertNull(emptyAfter.deviceToken)
        assertNull(emptyAfter.ownerToken)

        // Write failure also returns Result.failure cleanly.
        cipher.failWritesWith = KeyStoreException("hardware keystore locked")
        val failedWrite = store.saveCredentials(StoredCredentials(deviceToken = "dev-2"))
        assertTrue(failedWrite.isFailure)
    }
}
