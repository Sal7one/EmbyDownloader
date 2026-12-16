package dev.embymediadl

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import java.net.InetAddress
import java.net.InetSocketAddress
import java.nio.file.Files
import java.util.Collections
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class RangedDownloadEngineTest {
    private val payload = ByteArray(2 * 1024 * 1024 + 333) { ((it * 29) % 251).toByte() }
    private var currentEtag = "\"v1\""

    private fun startMockServer(
        stopAfterBytes: Long = Long.MAX_VALUE,
        stoppedFlag: AtomicBoolean = AtomicBoolean(false),
        servedBytes: AtomicLong = AtomicLong(0),
        rangesSeen: MutableList<String> = Collections.synchronizedList(mutableListOf()),
        supportRanges: Boolean = true,
    ): HttpServer = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 16).apply {
        executor = Executors.newFixedThreadPool(8)
        createContext("/Videos/item-1/stream") { exchange ->
            exchange.use { ex ->
                if (ex.requestHeaders.getFirst("X-Emby-Token") != "test-token") {
                    ex.sendResponseHeaders(401, -1)
                    return@use
                }
                val range = ex.requestHeaders.getFirst("Range")
                val ifRange = ex.requestHeaders.getFirst("If-Range")
                ex.responseHeaders.add("Content-Type", "video/x-matroska")
                if (supportRanges) ex.responseHeaders.add("ETag", currentEtag)

                if (!supportRanges || range == null || (ifRange != null && ifRange != currentEtag)) {
                    ex.sendResponseHeaders(200, payload.size.toLong())
                    ex.responseBody.write(payload)
                    servedBytes.addAndGet(payload.size.toLong())
                    return@use
                }
                rangesSeen += range
                val parts = range.removePrefix("bytes=").split('-')
                val from = parts[0].toLong()
                val to = parts[1].takeIf { it.isNotEmpty() }?.toLong() ?: (payload.size - 1L)
                val end = minOf(to, payload.size - 1L)
                ex.responseHeaders.add("Content-Range", "bytes $from-$end/${payload.size}")
                ex.sendResponseHeaders(206, end - from + 1)
                var pos = from
                while (pos <= end) {
                    if (stoppedFlag.get() || servedBytes.get() >= stopAfterBytes) {
                        stoppedFlag.set(true)
                        return@use
                    }
                    val len = minOf(32 * 1024L, end - pos + 1).toInt()
                    ex.responseBody.write(payload, pos.toInt(), len)
                    servedBytes.addAndGet(len.toLong())
                    pos += len
                }
            }
        }
        // Tier 1 subtitle (/Stream.srt) for track 3, Tier 2 (/0/Stream.srt) for track 4, missing track 5.
        createContext("/Videos/item-1/source-1/Subtitles/3/Stream.srt") { ex ->
            sendSubtitle(ex, "00:00:01.000 --> 00:00:03.000\nEnglish line\n")
        }
        createContext("/Videos/item-1/source-1/Subtitles/4/0/Stream.srt") { ex ->
            sendSubtitle(ex, "\uFEFF00:00:02.500 --> 00:00:04.500 align:middle\nمرحبا\n")
        }
        start()
    }

    private fun sendSubtitle(exchange: HttpExchange, text: String) {
        exchange.use {
            if (it.requestHeaders.getFirst("X-Emby-Token") != "test-token") {
                it.sendResponseHeaders(401, -1)
                return@use
            }
            val bytes = text.encodeToByteArray()
            it.responseHeaders.add("Content-Type", "application/x-subrip")
            it.sendResponseHeaders(200, bytes.size.toLong())
            it.responseBody.write(bytes)
        }
    }

    private fun session(port: Int) = EmbySession(
        baseUrl = "http://127.0.0.1:$port",
        pinnedHost = "127.0.0.1",
        pinnedAddress = "127.0.0.1",
        accessToken = "test-token",
        userId = "u1",
        serverId = "s1",
        deviceId = "d1",
    )

    @Test
    fun `downloads byte for byte across parallel segments and saves cleaned subtitles via 3-tier fallback`() {
        val ranges = Collections.synchronizedList(mutableListOf<String>())
        val server = startMockServer(rangesSeen = ranges)
        val client = EmbyClient()
        try {
            val workDir = Files.createTempDirectory("emby-work")
            val outDir = Files.createTempDirectory("emby-out")
            val engine = RangedDownloadEngine(
                client = client,
                segments = 4,
                minSegmentedBytes = 512 * 1024L,
                reserveBytes = 0L,
                checkpointIntervalMillis = 100L,
            )
            val result = engine.download(
                session = session(server.address.port),
                request = DownloadPlanRequest(
                    itemId = "item-1",
                    sourceId = "source-1",
                    title = "Sample Show - S01E02 - Pilot",
                    container = "mkv",
                    subtitleTracks = listOf(
                        SubtitleTrack(index = 3, language = "en", canonicalLanguage = "eng", label = "English"),
                        SubtitleTrack(index = 4, language = "ar", canonicalLanguage = "ara", label = "Arabic", isForced = true),
                        SubtitleTrack(index = 5, language = "fr", canonicalLanguage = "fra", label = "French"),
                    ),
                ),
                workDir = workDir,
                outputDir = outDir,
                cancelled = AtomicBoolean(false),
            ) { _, _ -> }

            assertContentEquals(payload, Files.readAllBytes(result.videoFile))
            assertEquals("Sample Show - S01E02 - Pilot.mkv", result.videoFileName)
            assertTrue(ranges.count { it != "bytes=0-0" } >= 4)
            assertFalse(Files.exists(workDir.resolve("download.state")))
            assertEquals(2, result.subtitleFiles.size)

            val engSub = Files.readString(outDir.resolve(result.subtitleFiles[0]))
            val araSub = Files.readString(outDir.resolve(result.subtitleFiles[1]))
            assertTrue(engSub.contains("00:00:01,000 --> 00:00:03,000"))
            assertTrue(araSub.contains("00:00:02,500 --> 00:00:04,500"))
            assertTrue(araSub.contains("مرحبا"))
            assertTrue(result.subtitleFiles[1].contains(".ara.forced.4.srt"))
        } finally {
            client.close()
            server.stop(0)
        }
    }

    @Test
    fun `resumes interrupted segmented download from saved checkpoint without refetching completed bytes`() {
        val workDir = Files.createTempDirectory("emby-resume-work")
        val outDir = Files.createTempDirectory("emby-resume-out")
        val client = EmbyClient()
        val engine = RangedDownloadEngine(
            client = client,
            segments = 4,
            minSegmentedBytes = 512 * 1024L,
            reserveBytes = 0L,
            checkpointIntervalMillis = 50L,
        )

        val stopped = AtomicBoolean(false)
        val firstServed = AtomicLong(0)
        val firstServer = startMockServer(stopAfterBytes = 1024 * 1024L, stoppedFlag = stopped, servedBytes = firstServed)
        val cancelled = AtomicBoolean(false)
        try {
            val stopper = Thread {
                while (!stopped.get()) Thread.sleep(15)
                Thread.sleep(200)
                cancelled.set(true)
            }.apply { start() }
            assertFails {
                engine.download(
                    session = session(firstServer.address.port),
                    request = DownloadPlanRequest("item-1", "source-1", "Resume Film", "mkv"),
                    workDir = workDir,
                    outputDir = outDir,
                    cancelled = cancelled,
                ) { _, _ -> }
            }
            stopper.join()
        } finally {
            firstServer.stop(0)
        }

        assertTrue(Files.exists(workDir.resolve("download.state")), "checkpoint file must exist after interruption")

        val secondServed = AtomicLong(0)
        val secondServer = startMockServer(servedBytes = secondServed)
        try {
            val result = engine.download(
                session = session(secondServer.address.port),
                request = DownloadPlanRequest("item-1", "source-1", "Resume Film", "mkv"),
                workDir = workDir,
                outputDir = outDir,
                cancelled = AtomicBoolean(false),
            ) { _, _ -> }
            assertContentEquals(payload, Files.readAllBytes(result.videoFile))
            assertTrue(
                secondServed.get() < payload.size.toLong() - 256 * 1024L,
                "Expected resume to skip already-saved bytes, served=${secondServed.get()} total=${payload.size}",
            )
        } finally {
            client.close()
            secondServer.stop(0)
        }
    }

    @Test
    fun `falls back cleanly to single stream when server does not offer ranges`() {
        val server = startMockServer(supportRanges = false)
        val client = EmbyClient()
        try {
            val workDir = Files.createTempDirectory("emby-single-work")
            val outDir = Files.createTempDirectory("emby-single-out")
            val engine = RangedDownloadEngine(client = client, segments = 4, minSegmentedBytes = 512 * 1024L, reserveBytes = 0L)
            val result = engine.download(
                session = session(server.address.port),
                request = DownloadPlanRequest("item-1", "source-1", "Single Stream Film", "mp4"),
                workDir = workDir,
                outputDir = outDir,
                cancelled = AtomicBoolean(false),
            ) { _, _ -> }
            assertContentEquals(payload, Files.readAllBytes(result.videoFile))
        } finally {
            client.close()
            server.stop(0)
        }
    }
}
