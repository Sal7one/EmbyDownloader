package dev.embymediadl

import com.sun.net.httpserver.HttpServer
import io.ktor.client.request.delete
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsBytes
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.request.header
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.net.InetAddress
import java.net.InetSocketAddress
import java.nio.file.Files
import java.util.concurrent.Executors
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class DownloadRoutesTest {
    private val videoPayload = ByteArray(64 * 1024) { ((it * 13) % 251).toByte() }
    private val json = Json { ignoreUnknownKeys = true }

    private fun startFakeEmby(): HttpServer =
        HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 16).apply {
            executor = Executors.newFixedThreadPool(4)
            createContext("/Users/AuthenticateByName") { ex ->
                ex.use {
                    val body = """{"AccessToken":"tok-xyz","ServerId":"srv-1","User":{"Id":"emby-u1","Name":"demo"}}"""
                        .encodeToByteArray()
                    it.responseHeaders.add("Content-Type", "application/json")
                    it.sendResponseHeaders(200, body.size.toLong())
                    it.responseBody.write(body)
                }
            }
            createContext("/Users/emby-u1/Items/ep-1") { ex ->
                ex.use {
                    if (it.requestHeaders.getFirst("X-Emby-Token") != "tok-xyz") {
                        it.sendResponseHeaders(401, -1); return@use
                    }
                    // Include 15 text subtitles + 1 PGS picture track to verify >12 track support.
                    val subStreams = (1..15).joinToString(",") { idx ->
                        val lang = if (idx == 15) "ar" else "en"
                        """{"Type":"Subtitle","Index":$idx,"Codec":"subrip","Language":"$lang","IsTextSubtitleStream":true,"Title":"Track $idx"}"""
                    }
                    val body = """{
                        "Id":"ep-1","Name":"First Episode","Type":"Episode","MediaType":"Video",
                        "SeriesName":"Demo Series","ParentIndexNumber":1,"IndexNumber":1,"Container":"mkv",
                        "MediaSources":[{
                            "Id":"src-1","Container":"mkv","Size":${videoPayload.size},"MediaType":"Video",
                            "MediaStreams":[
                                {"Type":"Subtitle","Index":0,"Codec":"pgssub","Language":"eng","IsTextSubtitleStream":false},
                                $subStreams
                            ]
                        }]
                    }""".encodeToByteArray()
                    it.responseHeaders.add("Content-Type", "application/json")
                    it.sendResponseHeaders(200, body.size.toLong())
                    it.responseBody.write(body)
                }
            }
            createContext("/Items/ep-1/PlaybackInfo") { ex ->
                ex.use {
                    val body = """{
                        "MediaSources":[{
                            "Id":"src-1","Container":"mkv","Size":${videoPayload.size},"MediaType":"Video",
                            "DefaultSubtitleStreamIndex":15,
                            "MediaStreams":[{
                                "Type":"Subtitle","Index":15,"Codec":"srt","Language":"ar",
                                "IsTextSubtitleStream":true,"IsExternal":true,
                                "DeliveryUrl":"/Videos/ep-1/src-1/Subtitles/15/0/Stream.srt?api_key=tok-xyz"
                            }]
                        }]
                    }""".encodeToByteArray()
                    it.responseHeaders.add("Content-Type", "application/json")
                    it.sendResponseHeaders(200, body.size.toLong())
                    it.responseBody.write(body)
                }
            }
            createContext("/Videos/ep-1/src-1/Subtitles/15/0/Stream.srt") { ex ->
                ex.use {
                    if (it.requestHeaders.getFirst("X-Emby-Token") != "tok-xyz") {
                        it.sendResponseHeaders(401, -1); return@use
                    }
                    val sub = "\uFEFF00:00:01.250 --> 00:00:03.750\r\nترجمة عربية\r\n".encodeToByteArray()
                    it.responseHeaders.add("Content-Type", "application/x-subrip")
                    it.sendResponseHeaders(200, sub.size.toLong())
                    it.responseBody.write(sub)
                }
            }
            createContext("/Videos/ep-1/stream") { ex ->
                ex.use {
                    if (it.requestHeaders.getFirst("X-Emby-Token") != "tok-xyz") {
                        it.sendResponseHeaders(401, -1); return@use
                    }
                    val range = it.requestHeaders.getFirst("Range")
                    it.responseHeaders.add("Content-Type", "video/x-matroska")
                    it.responseHeaders.add("ETag", "\"etag-ep1\"")
                    if (range != null) {
                        val parts = range.removePrefix("bytes=").split('-')
                        val start = parts[0].toLong()
                        val end = minOf(parts[1].takeIf { p -> p.isNotEmpty() }?.toLong() ?: (videoPayload.size - 1L), videoPayload.size - 1L)
                        val len = (end - start + 1).toInt()
                        it.responseHeaders.add("Content-Range", "bytes $start-$end/${videoPayload.size}")
                        it.sendResponseHeaders(206, len.toLong())
                        it.responseBody.write(videoPayload, start.toInt(), len)
                    } else {
                        it.sendResponseHeaders(200, videoPayload.size.toLong())
                        it.responseBody.write(videoPayload)
                    }
                }
            }
            start()
        }

    @Test
    fun `end to end connect, item subtitles above 12 tracks, cleaned subtitle fetch, ranged proxy, and background job`() = testApplication {
        val fakeEmby = startFakeEmby()
        val stateDir = Files.createTempDirectory("emby-routes-state")
        val outDir = Files.createTempDirectory("emby-routes-out")
        val client = EmbyClient()
        val sessions = InMemorySessionStore()
        val engine = RangedDownloadEngine(client, segments = 2, minSegmentedBytes = 1024 * 1024L, reserveBytes = 0L)
        val queue = DownloadQueue(stateDir, outDir, sessions, client, engine, maxParallel = 2)

        application {
            configureDownloaderApp(
                client = client,
                sessions = sessions,
                queue = queue,
                allowedHosts = setOf("127.0.0.1"),
            ) { call -> call.request.header("X-User-Id")?.takeIf { it.isNotBlank() } }
        }

        try {
            val health = this.client.get("/health")
            assertEquals(HttpStatusCode.OK, health.status)
            assertTrue(health.bodyAsText().contains("ranged-segments"))

            // Unauthorized without X-User-Id.
            assertEquals(HttpStatusCode.Unauthorized, this.client.get("/api/emby/session").status)

            // Connect to mock Emby.
            val connectRes = this.client.post("/api/emby/connect") {
                header("X-User-Id", "alice")
                contentType(ContentType.Application.Json)
                setBody("""{"server":"http://127.0.0.1:${fakeEmby.address.port}","username":"demo","password":"pw"}""")
            }
            assertEquals(HttpStatusCode.OK, connectRes.status)
            assertFalse(connectRes.bodyAsText().contains("tok-xyz"))

            // Item lookup merges PlaybackInfo and returns all 15 text tracks without leaking api_key.
            val itemRes = this.client.get("/api/emby/items/ep-1") { header("X-User-Id", "alice") }
            assertEquals(HttpStatusCode.OK, itemRes.status)
            val itemText = itemRes.bodyAsText()
            assertFalse(itemText.contains("tok-xyz"))
            val parsedItem = json.parseToJsonElement(itemText).jsonObject
            val source0 = parsedItem["sources"]!!.jsonArray[0].jsonObject
            assertEquals(15, source0["subtitles"]!!.jsonArray.size)
            assertEquals(1, source0["pictureSubtitleCount"]!!.jsonPrimitive.content.toInt())

            // Subtitle endpoint uses 3-tier fallback and cleans VTT/BOM into strict SubRip.
            val subRes = this.client.get("/api/emby/subtitles/ep-1/src-1/15") { header("X-User-Id", "alice") }
            assertEquals(HttpStatusCode.OK, subRes.status)
            assertEquals("1\n00:00:01,250 --> 00:00:03,750\nترجمة عربية\n\n", subRes.bodyAsText())

            // Direct proxy preserves Range + 206 + ETag + Content-Range.
            val rangeRes = this.client.get("/api/emby/download/ep-1?source=src-1") {
                header("X-User-Id", "alice")
                header(HttpHeaders.Range, "bytes=100-199")
            }
            assertEquals(HttpStatusCode.PartialContent, rangeRes.status)
            assertEquals("bytes 100-199/${videoPayload.size}", rangeRes.headers[HttpHeaders.ContentRange])
            assertContentEquals(videoPayload.copyOfRange(100, 200), rangeRes.bodyAsBytes())

            // Background job downloads video + selected subtitle and serves completed file.
            val createJob = this.client.post("/api/emby/jobs") {
                header("X-User-Id", "alice")
                contentType(ContentType.Application.Json)
                setBody("""{"itemId":"ep-1","sourceId":"src-1","includeSubtitles":true,"subtitleIndexes":[15]}""")
            }
            assertEquals(HttpStatusCode.Accepted, createJob.status)
            val jobId = json.parseToJsonElement(createJob.bodyAsText()).jsonObject["id"]!!.jsonPrimitive.content

            val deadline = System.currentTimeMillis() + 10_000L
            var jobState = ""
            while (jobState != "DONE" && System.currentTimeMillis() < deadline) {
                Thread.sleep(50)
                val poll = this.client.get("/api/emby/jobs/$jobId") { header("X-User-Id", "alice") }
                jobState = json.parseToJsonElement(poll.bodyAsText()).jsonObject["state"]!!.jsonPrimitive.content
            }
            assertEquals("DONE", jobState)

            val savedFile = this.client.get("/api/emby/jobs/$jobId/file") { header("X-User-Id", "alice") }
            assertEquals(HttpStatusCode.OK, savedFile.status)
            assertContentEquals(videoPayload, savedFile.bodyAsBytes())

            // Sign out clears session.
            assertEquals(HttpStatusCode.NoContent, this.client.delete("/api/emby/session") { header("X-User-Id", "alice") }.status)
        } finally {
            queue.close()
            client.close()
            fakeEmby.stop(0)
        }
    }
}
