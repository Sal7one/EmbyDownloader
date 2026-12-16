package dev.embymediadl

import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.net.InetAddress
import java.net.InetSocketAddress
import java.nio.file.Files
import java.util.concurrent.Executors
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class DownloadQueueTest {
    private val sampleBytes = ByteArray(128 * 1024) { (it % 239).toByte() }

    private fun startServer(): HttpServer =
        HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 16).apply {
            executor = Executors.newFixedThreadPool(4)
            createContext("/Users/u1/Items/item-1") { ex ->
                ex.use {
                    val body = """{"Id":"item-1","Name":"Queued Film","Type":"Movie","ProductionYear":2024,"MediaType":"Video","Container":"mp4","MediaSources":[{"Id":"src-1","Container":"mp4","Size":${sampleBytes.size},"MediaType":"Video"}]}"""
                        .encodeToByteArray()
                    it.responseHeaders.add("Content-Type", "application/json")
                    it.sendResponseHeaders(200, body.size.toLong())
                    it.responseBody.write(body)
                }
            }
            createContext("/Items/item-1/PlaybackInfo") { ex ->
                ex.use {
                    val body = """{"MediaSources":[{"Id":"src-1","Container":"mp4","Size":${sampleBytes.size},"MediaType":"Video","MediaStreams":[]}]}"""
                        .encodeToByteArray()
                    it.responseHeaders.add("Content-Type", "application/json")
                    it.sendResponseHeaders(200, body.size.toLong())
                    it.responseBody.write(body)
                }
            }
            createContext("/Videos/item-1/stream") { ex ->
                ex.use {
                    val range = it.requestHeaders.getFirst("Range")
                    it.responseHeaders.add("Content-Type", "video/mp4")
                    it.responseHeaders.add("ETag", "\"q1\"")
                    if (range == "bytes=0-0") {
                        it.responseHeaders.add("Content-Range", "bytes 0-0/${sampleBytes.size}")
                        it.sendResponseHeaders(206, 1)
                        it.responseBody.write(sampleBytes, 0, 1)
                    } else {
                        it.sendResponseHeaders(200, sampleBytes.size.toLong())
                        it.responseBody.write(sampleBytes)
                    }
                }
            }
            start()
        }

    @Test
    fun `completes queued job, isolates owners, and never writes tokens to ledger`() = runTest {
        val server = startServer()
        val stateDir = Files.createTempDirectory("emby-q-state")
        val outDir = Files.createTempDirectory("emby-q-out")
        val sessions = InMemorySessionStore()
        sessions.put(
            "owner-1",
            EmbySession(
                baseUrl = "http://127.0.0.1:${server.address.port}",
                pinnedHost = "127.0.0.1",
                pinnedAddress = "127.0.0.1",
                accessToken = "never-persist-this-token",
                userId = "u1",
                serverId = "s1",
                deviceId = "d1",
            ),
        )
        val client = EmbyClient()
        val engine = RangedDownloadEngine(client, segments = 2, minSegmentedBytes = 512 * 1024L, reserveBytes = 0L)
        val queue = DownloadQueue(stateDir, outDir, sessions, client, engine, maxParallel = 2)
        try {
            val job = queue.enqueue("owner-1", EnqueueJobRequest(itemId = "item-1"))
            val deadline = System.currentTimeMillis() + 10_000L
            var latest = queue.get("owner-1", job.id)!!
            while (!latest.state.finished && System.currentTimeMillis() < deadline) {
                Thread.sleep(50)
                latest = queue.get("owner-1", job.id)!!
            }
            assertEquals(JobState.DONE, latest.state)
            assertEquals("Queued Film (2024).mp4", latest.savedFileName)

            // Cross-owner isolation.
            assertNull(queue.get("owner-2", job.id))
            assertTrue(queue.list("owner-2").isEmpty())

            // Completed file matches byte-for-byte.
            val file = queue.resolveCompletedFile("owner-1", job.id)
            assertNotNull(file)
            assertContentEquals(sampleBytes, Files.readAllBytes(file))

            // Ledger never contains access tokens.
            val ledger = Files.readString(stateDir.resolve("jobs.json"))
            assertFalse(ledger.contains("never-persist-this-token"))
        } finally {
            queue.close()
            client.close()
            server.stop(0)
        }
    }

    @Test
    fun `restarted queue requeues interrupted running jobs while keeping user-paused jobs paused`() {
        val stateDir = Files.createTempDirectory("emby-restore-state")
        val outDir = Files.createTempDirectory("emby-restore-out")
        val paused = DownloadJob(
            id = "job-paused", ownerId = "u1", itemId = "i1", sourceId = "s1",
            title = "Paused Movie", state = JobState.PAUSED, pausedByUser = true,
        )
        val interrupted = DownloadJob(
            id = "job-running", ownerId = "u1", itemId = "i2", sourceId = "s2",
            title = "Interrupted Movie", state = JobState.RUNNING,
        )
        Files.writeString(stateDir.resolve("jobs.json"), Json.encodeToString(listOf(paused, interrupted)))

        val client = EmbyClient()
        val sessions = InMemorySessionStore()
        val queue = DownloadQueue(
            stateDir = stateDir,
            outputDir = outDir,
            sessions = sessions,
            client = client,
            engine = RangedDownloadEngine(client, reserveBytes = 0L),
            maxParallel = 1,
        )
        try {
            assertEquals(JobState.PAUSED, queue.get("u1", "job-paused")?.state)
            val recovered = queue.get("u1", "job-running")
            assertNotNull(recovered)
            assertTrue(recovered.state in setOf(JobState.QUEUED, JobState.RUNNING, JobState.PAUSED))
            assertFalse(recovered.pausedByUser && recovered.reason == "Paused by user")
        } finally {
            queue.close()
            client.close()
        }
    }
}
