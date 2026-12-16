package dev.embymediadl

import kotlinx.coroutines.test.runTest
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class SessionsTest {
    private val sampleSession = EmbySession(
        baseUrl = "https://media.example.test",
        pinnedHost = "media.example.test",
        pinnedAddress = "127.0.0.1",
        accessToken = "super-secret-emby-token",
        userId = "user-42",
        serverId = "server-9",
        deviceId = "device-abc",
        userName = "demo",
    )

    @Test
    fun `toString redacts access token`() {
        assertFalse(sampleSession.toString().contains("super-secret-emby-token"))
    }

    @Test
    fun `encrypted file session store hides plaintext and binds ciphertext to user id`() = runTest {
        val dir = Files.createTempDirectory("emby-dl-sessions")
        val key = ByteArray(32) { (it + 11).toByte() }
        val store = EncryptedFileSessionStore(dir, key)

        store.put("user-a", sampleSession)
        val rawFiles = Files.list(dir).use { stream -> stream.toList() }
        assertEquals(1, rawFiles.size)
        val rawText = Files.readAllBytes(rawFiles.single()).decodeToString()
        assertFalse(rawText.contains("super-secret-emby-token"))

        val reloaded = EncryptedFileSessionStore(dir, key).get("user-a")
        assertEquals(sampleSession, reloaded)
        assertNull(EncryptedFileSessionStore(dir, key).get("user-b"))

        // Wrong key refuses to decrypt.
        val wrongKey = ByteArray(32) { (it + 99).toByte() }
        assertNull(EncryptedFileSessionStore(dir, wrongKey).get("user-a"))

        // Copying ciphertext into another user's slot fails GCM AAD authentication.
        store.put("user-b", sampleSession.copy(accessToken = "other-token"))
        val allFiles = Files.list(dir).use { stream -> stream.toList() }
        val userAFile = rawFiles.single()
        val userBFile = allFiles.first { it != userAFile }
        Files.write(userBFile, Files.readAllBytes(userAFile))
        assertNull(store.get("user-b"))

        store.remove("user-a")
        assertNull(store.get("user-a"))
    }

    @Test
    fun `loadOrCreateKey persists a stable 32-byte key across restarts`() {
        val dir = Files.createTempDirectory("emby-dl-key")
        val first = EncryptedFileSessionStore.loadOrCreateKey(dir, null)
        val second = EncryptedFileSessionStore.loadOrCreateKey(dir, null)
        assertEquals(32, first.size)
        assertNotNull(second)
        assertEquals(first.toList(), second.toList())
    }
}
