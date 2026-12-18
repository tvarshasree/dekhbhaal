package com.dekhbhaal.app.core

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.IOException
import java.nio.ByteBuffer
import java.security.GeneralSecurityException
import java.security.KeyStore
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

private val Context.secureCredentialDataStore: DataStore<Preferences> by preferencesDataStore(
    name = "dekhbhaal_secure_credentials",
)

enum class CredentialScope {
    DEVICE,
    OWNER,
    CARETAKER,
}

@Serializable
data class StoredCredentials(
    val deviceToken: String? = null,
    val deviceTokenExpiresAtMs: Long? = null,
    val ownerToken: String? = null,
    val ownerTokenExpiresAtMs: Long? = null,
    val pendingSetupIdempotencyKey: String? = null,
    val pendingSetupRecoverySecret: String? = null,
    val deviceRefreshToken: String? = null,
    val deviceRefreshExpiresAtMs: Long? = null,
    val ownerRefreshToken: String? = null,
    val ownerRefreshExpiresAtMs: Long? = null,
    /** Next refresh credential, saved before it is sent so a lost response cannot lose it. */
    val pendingDeviceRefreshToken: String? = null,
    val pendingOwnerRefreshToken: String? = null,
    /** Kept apart from the shed's device credential so joining as a caretaker never overwrites it. */
    val caretakerToken: String? = null,
    val caretakerTokenExpiresAtMs: Long? = null,
    val caretakerRefreshToken: String? = null,
    val caretakerRefreshExpiresAtMs: Long? = null,
    val pendingCaretakerRefreshToken: String? = null,
) {
    fun tokenFor(scope: CredentialScope): String? = when (scope) {
        CredentialScope.DEVICE -> deviceToken
        CredentialScope.OWNER -> ownerToken
        CredentialScope.CARETAKER -> caretakerToken
    }

    fun expiresAtFor(scope: CredentialScope): Long? = when (scope) {
        CredentialScope.DEVICE -> deviceTokenExpiresAtMs
        CredentialScope.OWNER -> ownerTokenExpiresAtMs
        CredentialScope.CARETAKER -> caretakerTokenExpiresAtMs
    }

    fun refreshTokenFor(scope: CredentialScope): String? = when (scope) {
        CredentialScope.DEVICE -> deviceRefreshToken
        CredentialScope.OWNER -> ownerRefreshToken
        CredentialScope.CARETAKER -> caretakerRefreshToken
    }

    fun refreshExpiresAtFor(scope: CredentialScope): Long? = when (scope) {
        CredentialScope.DEVICE -> deviceRefreshExpiresAtMs
        CredentialScope.OWNER -> ownerRefreshExpiresAtMs
        CredentialScope.CARETAKER -> caretakerRefreshExpiresAtMs
    }

    fun pendingRefreshTokenFor(scope: CredentialScope): String? = when (scope) {
        CredentialScope.DEVICE -> pendingDeviceRefreshToken
        CredentialScope.OWNER -> pendingOwnerRefreshToken
        CredentialScope.CARETAKER -> pendingCaretakerRefreshToken
    }
}

class SecureStorageException(message: String, cause: Throwable? = null) : Exception(message, cause)

interface KeystoreCipher {
    @Throws(GeneralSecurityException::class)
    fun encrypt(plaintext: ByteArray): ByteArray

    @Throws(GeneralSecurityException::class)
    fun decrypt(ciphertext: ByteArray): ByteArray
}

/** AES-256-GCM cipher backed by an AndroidKeyStore key that never leaves secure hardware/Keystore. */
class AndroidKeystoreCipher(
    private val keyAlias: String = DEFAULT_KEY_ALIAS,
) : KeystoreCipher {

    override fun encrypt(plaintext: ByteArray): ByteArray {
        val secretKey = getOrCreateKey()
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, secretKey)
        val iv = cipher.iv
        val encrypted = cipher.doFinal(plaintext)
        return ByteBuffer.allocate(4 + iv.size + encrypted.size)
            .putInt(iv.size)
            .put(iv)
            .put(encrypted)
            .array()
    }

    override fun decrypt(ciphertext: ByteArray): ByteArray {
        val buf = ByteBuffer.wrap(ciphertext)
        if (ciphertext.size < 4) throw GeneralSecurityException("Corrupted credential envelope.")
        val ivLen = buf.int
        if (ivLen <= 0 || ivLen > 32 || buf.remaining() <= ivLen) {
            throw GeneralSecurityException("Invalid IV length in credential envelope.")
        }
        val iv = ByteArray(ivLen)
        buf.get(iv)
        val encrypted = ByteArray(buf.remaining())
        buf.get(encrypted)

        val secretKey = getExistingKey()
            ?: throw GeneralSecurityException("AndroidKeyStore key '$keyAlias' is missing or invalidated.")
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.DECRYPT_MODE, secretKey, GCMParameterSpec(GCM_TAG_BITS, iv))
        return cipher.doFinal(encrypted)
    }

    private fun getExistingKey(): SecretKey? {
        val ks = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        return (ks.getEntry(keyAlias, null) as? KeyStore.SecretKeyEntry)?.secretKey
    }

    private fun getOrCreateKey(): SecretKey {
        getExistingKey()?.let { return it }
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
        val spec = KeyGenParameterSpec.Builder(
            keyAlias,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
        )
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .build()
        generator.init(spec)
        return generator.generateKey()
    }

    companion object {
        private const val ANDROID_KEYSTORE = "AndroidKeyStore"
        private const val DEFAULT_KEY_ALIAS = "dekhbhaal_cred_master_key_v1"
        private const val TRANSFORMATION = "AES/GCM/NoPadding"
        private const val GCM_TAG_BITS = 128
    }
}

interface SecureCredentialStore {
    suspend fun readCredentials(): Result<StoredCredentials>
    suspend fun saveCredentials(credentials: StoredCredentials): Result<Unit>
    suspend fun updateCredentials(transform: (StoredCredentials) -> StoredCredentials): Result<StoredCredentials>
    suspend fun savePendingSetupRecovery(idempotencyKey: String, recoverySecret: String): Result<Unit>
    suspend fun clearPendingSetupRecovery(): Result<Unit>
    suspend fun quarantineCorruptedData(): Result<Unit>
}

class KeystoreCredentialStore(
    private val dataStore: DataStore<Preferences>,
    private val cipher: KeystoreCipher = AndroidKeystoreCipher(),
    private val json: Json = Json { ignoreUnknownKeys = true },
) : SecureCredentialStore {

    constructor(context: Context) : this(context.applicationContext.secureCredentialDataStore)

    private val mutex = Mutex()

    override suspend fun readCredentials(): Result<StoredCredentials> = mutex.withLock {
        readUnlocked()
    }

    override suspend fun saveCredentials(credentials: StoredCredentials): Result<Unit> = mutex.withLock {
        writeUnlocked(credentials)
    }

    override suspend fun updateCredentials(
        transform: (StoredCredentials) -> StoredCredentials,
    ): Result<StoredCredentials> = mutex.withLock {
        val current = readUnlocked().getOrElse { return@withLock Result.failure(it) }
        val updated = transform(current)
        writeUnlocked(updated).fold(
            onSuccess = { Result.success(updated) },
            onFailure = { Result.failure(it) },
        )
    }

    override suspend fun savePendingSetupRecovery(idempotencyKey: String, recoverySecret: String): Result<Unit> =
        updateCredentials {
            it.copy(
                pendingSetupIdempotencyKey = idempotencyKey,
                pendingSetupRecoverySecret = recoverySecret,
            )
        }.map { }

    override suspend fun clearPendingSetupRecovery(): Result<Unit> =
        updateCredentials {
            it.copy(
                pendingSetupIdempotencyKey = null,
                pendingSetupRecoverySecret = null,
            )
        }.map { }

    override suspend fun quarantineCorruptedData(): Result<Unit> = mutex.withLock {
        try {
            dataStore.edit { it.remove(KEY_ENCRYPTED_BLOB) }
            Result.success(Unit)
        } catch (t: Throwable) {
            Result.failure(SecureStorageException("Failed to clear unreadable secure credential blob.", t))
        }
    }

    private suspend fun readUnlocked(): Result<StoredCredentials> {
        return try {
            val prefs = try {
                dataStore.data.first()
            } catch (io: IOException) {
                emptyPreferences()
            }
            val encoded = prefs[KEY_ENCRYPTED_BLOB] ?: return Result.success(StoredCredentials())
            val encrypted = Base64.getDecoder().decode(encoded)
            val plaintext = cipher.decrypt(encrypted).decodeToString()
            Result.success(json.decodeFromString<StoredCredentials>(plaintext))
        } catch (e: GeneralSecurityException) {
            Result.failure(SecureStorageException("AndroidKeyStore decrypt failed.", e))
        } catch (e: IllegalArgumentException) {
            Result.failure(SecureStorageException("Corrupted base64 credential payload.", e))
        } catch (e: SerializationException) {
            Result.failure(SecureStorageException("Corrupted credential JSON.", e))
        } catch (t: Throwable) {
            Result.failure(SecureStorageException("Unexpected secure credential read failure.", t))
        }
    }

    private suspend fun writeUnlocked(credentials: StoredCredentials): Result<Unit> {
        return try {
            val plaintext = json.encodeToString(credentials).encodeToByteArray()
            val encrypted = cipher.encrypt(plaintext)
            val encoded = Base64.getEncoder().encodeToString(encrypted)
            dataStore.edit { it[KEY_ENCRYPTED_BLOB] = encoded }
            Result.success(Unit)
        } catch (e: GeneralSecurityException) {
            Result.failure(SecureStorageException("AndroidKeyStore encrypt failed.", e))
        } catch (t: Throwable) {
            Result.failure(SecureStorageException("Unexpected secure credential write failure.", t))
        }
    }

    private companion object {
        val KEY_ENCRYPTED_BLOB = stringPreferencesKey("encrypted_credentials_v1")
    }
}
