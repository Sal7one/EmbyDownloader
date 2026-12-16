package dev.embymediadl

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.nio.file.attribute.PosixFilePermissions
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

@Serializable
data class EmbySession(
    val baseUrl: String,
    val pinnedHost: String,
    val pinnedAddress: String,
    val accessToken: String,
    val userId: String,
    val serverId: String,
    val deviceId: String,
    val userName: String = "",
) {
    fun pinnedServer(): PinnedServer = PinnedServer(baseUrl, pinnedHost, pinnedAddress)

    override fun toString(): String =
        "EmbySession(baseUrl=$baseUrl, userId=$userId, serverId=$serverId, deviceId=$deviceId, token=<redacted>)"
}

interface SessionStore {
    suspend fun get(appUserId: String): EmbySession?
    suspend fun put(appUserId: String, session: EmbySession)
    suspend fun remove(appUserId: String)
}

class InMemorySessionStore : SessionStore {
    private val sessions = ConcurrentHashMap<String, EmbySession>()
    private val lock = Mutex()

    override suspend fun get(appUserId: String): EmbySession? = sessions[appUserId]

    override suspend fun put(appUserId: String, session: EmbySession) = lock.withLock {
        sessions[appUserId] = session
    }

    override suspend fun remove(appUserId: String) {
        lock.withLock { sessions.remove(appUserId) }
    }
}

/**
 * File-backed session store encrypted with AES-256-GCM. Each file binds the application user ID
 * as GCM Additional Authenticated Data (AAD), so ciphertext copied across user slots fails auth.
 */
class EncryptedFileSessionStore(
    private val directory: Path,
    keyBytes: ByteArray,
) : SessionStore {
    private val key: SecretKeySpec
    private val lock = Mutex()
    private val random = SecureRandom()
    private val json = Json { ignoreUnknownKeys = true }

    init {
        require(keyBytes.size == 32) { "Session encryption key must be exactly 32 bytes (AES-256)" }
        key = SecretKeySpec(keyBytes.copyOf(), "AES")
        Files.createDirectories(directory)
        restrictPermissions(directory, "rwx------")
    }

    override suspend fun get(appUserId: String): EmbySession? = lock.withLock {
        val file = sessionFile(appUserId)
        if (!Files.isRegularFile(file)) return null
        return try {
            val payload = Files.readAllBytes(file)
            if (payload.size <= IV_BYTES + TAG_BYTES) return null
            val iv = payload.copyOfRange(0, IV_BYTES)
            val ciphertext = payload.copyOfRange(IV_BYTES, payload.size)
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(TAG_BITS, iv))
            cipher.updateAAD(aad(appUserId))
            val plaintext = cipher.doFinal(ciphertext)
            try {
                json.decodeFromString<EmbySession>(plaintext.decodeToString())
            } finally {
                plaintext.fill(0)
            }
        } catch (_: Exception) {
            null
        }
    }

    override suspend fun put(appUserId: String, session: EmbySession) {
        lock.withLock {
            val file = sessionFile(appUserId)
            val tmp = file.resolveSibling("${file.fileName}.tmp")
            val iv = ByteArray(IV_BYTES).also(random::nextBytes)
            val plaintext = json.encodeToString(session).encodeToByteArray()
            val ciphertext = try {
                val cipher = Cipher.getInstance(TRANSFORMATION)
                cipher.init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(TAG_BITS, iv))
                cipher.updateAAD(aad(appUserId))
                cipher.doFinal(plaintext)
            } finally {
                plaintext.fill(0)
            }
            val output = ByteArray(IV_BYTES + ciphertext.size)
            System.arraycopy(iv, 0, output, 0, IV_BYTES)
            System.arraycopy(ciphertext, 0, output, IV_BYTES, ciphertext.size)
            Files.write(tmp, output)
            restrictPermissions(tmp, "rw-------")
            Files.move(tmp, file, REPLACE_EXISTING, ATOMIC_MOVE)
        }
    }

    override suspend fun remove(appUserId: String) {
        lock.withLock {
            Files.deleteIfExists(sessionFile(appUserId))
        }
    }

    private fun sessionFile(appUserId: String): Path {
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(appUserId.encodeToByteArray())
            .joinToString("") { "%02x".format(it) }
        return directory.resolve("session-$digest.enc")
    }

    private fun aad(appUserId: String): ByteArray = "emby-media-downloader:session:v1|$appUserId".encodeToByteArray()

    companion object {
        private const val TRANSFORMATION = "AES/GCM/NoPadding"
        private const val IV_BYTES = 12
        private const val TAG_BITS = 128
        private const val TAG_BYTES = TAG_BITS / 8

        /** Loads a 32-byte key from [base64Key], or generates and persists one in [stateDir] with 0600 mode. */
        fun loadOrCreateKey(stateDir: Path, base64Key: String?): ByteArray {
            if (!base64Key.isNullOrBlank()) {
                val decoded = Base64.getDecoder().decode(base64Key.trim())
                require(decoded.size == 32) { "SESSION_ENCRYPTION_KEY_BASE64 must decode to 32 bytes" }
                return decoded
            }
            Files.createDirectories(stateDir)
            val keyFile = stateDir.resolve("session.key")
            if (Files.isRegularFile(keyFile)) {
                val existing = Base64.getDecoder().decode(Files.readString(keyFile).trim())
                if (existing.size == 32) return existing
            }
            val generated = ByteArray(32).also { SecureRandom().nextBytes(it) }
            val tmp = stateDir.resolve("session.key.tmp")
            Files.writeString(tmp, Base64.getEncoder().encodeToString(generated))
            restrictPermissions(tmp, "rw-------")
            Files.move(tmp, keyFile, REPLACE_EXISTING, ATOMIC_MOVE)
            return generated
        }

        private fun restrictPermissions(path: Path, posixMode: String) {
            runCatching {
                Files.setPosixFilePermissions(path, PosixFilePermissions.fromString(posixMode))
            }
        }
    }
}
