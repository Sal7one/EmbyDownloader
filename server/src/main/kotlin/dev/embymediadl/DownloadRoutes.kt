package dev.embymediadl

import io.ktor.http.ContentType
import io.ktor.http.Headers
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.OutgoingContent
import io.ktor.server.application.Application
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.receive
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.response.respondBytes
import io.ktor.server.routing.delete
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.route
import io.ktor.server.routing.routing
import io.ktor.utils.io.ByteWriteChannel
import io.ktor.utils.io.writeFully
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import java.io.RandomAccessFile
import java.nio.file.Files

@Serializable
data class HealthResponse(
    val status: String,
    val version: String,
    val features: List<String>,
)

@Serializable
data class ConnectRequest(
    val server: String,
    val username: String,
    val password: String,
)

@Serializable
data class SessionStatusResponse(
    val connected: Boolean,
    val serverId: String? = null,
    val userId: String? = null,
    val userName: String? = null,
    val deviceId: String? = null,
)

@Serializable
data class CreateJobRequest(
    val itemId: String,
    val sourceId: String? = null,
    val includeSubtitles: Boolean = true,
    val subtitleIndexes: List<Int> = emptyList(),
    val cleanSubtitles: Boolean = true,
    val saveArtwork: Boolean = false,
)

@Serializable
data class CreateBatchRequest(
    val containerId: String,
    val includeSubtitles: Boolean = true,
    val cleanSubtitles: Boolean = true,
    val saveArtwork: Boolean = false,
    val maxItems: Int = 50,
)

@Serializable
data class BatchJobsResponse(
    val queued: Int,
    val jobs: List<DownloadJob>,
)

@Serializable
data class ErrorResponse(val error: String)

fun Application.embyDownloaderRoutes(
    client: EmbyClient,
    sessions: SessionStore,
    queue: DownloadQueue,
    allowedHosts: Set<String> = emptySet(),
    allowInsecurePublicHttp: Boolean = false,
    userIdOf: (ApplicationCall) -> String?,
) {
    routing {
        get("/health") {
            call.respond(
                HealthResponse(
                    status = "ok",
                    version = EmbyIdentity.VERSION,
                    features = listOf("ranged-segments", "subtitles", "subrip-clean", "jobs", "batch-episodes"),
                ),
            )
        }

        route("/api/emby") {
            post("/connect") {
                val appUserId = userIdOf(call)
                    ?: return@post call.fail(HttpStatusCode.Unauthorized, "Not signed in to this service")
                val body = call.receive<ConnectRequest>()
                val session = withContext(Dispatchers.IO) {
                    client.connect(
                        rawBaseUrl = body.server,
                        username = body.username,
                        password = body.password,
                        appUserId = appUserId,
                        allowedHosts = allowedHosts,
                        allowInsecurePublicHttp = allowInsecurePublicHttp,
                    )
                }
                sessions.put(appUserId, session)
                call.respond(
                    SessionStatusResponse(
                        connected = true,
                        serverId = session.serverId,
                        userId = session.userId,
                        userName = session.userName,
                        deviceId = session.deviceId,
                    ),
                )
            }

            get("/session") {
                val appUserId = userIdOf(call)
                    ?: return@get call.fail(HttpStatusCode.Unauthorized, "Not signed in to this service")
                val session = sessions.get(appUserId)
                if (session == null) {
                    call.respond(SessionStatusResponse(connected = false))
                } else {
                    call.respond(
                        SessionStatusResponse(
                            connected = true,
                            serverId = session.serverId,
                            userId = session.userId,
                            userName = session.userName,
                            deviceId = session.deviceId,
                        ),
                    )
                }
            }

            delete("/session") {
                val appUserId = userIdOf(call)
                    ?: return@delete call.fail(HttpStatusCode.Unauthorized, "Not signed in to this service")
                sessions.remove(appUserId)
                call.respond(NoContentResponse)
            }

            get("/items/{id}") {
                val appUserId = userIdOf(call)
                    ?: return@get call.fail(HttpStatusCode.Unauthorized, "Not signed in to this service")
                val session = sessions.get(appUserId)
                    ?: return@get call.fail(HttpStatusCode.Conflict, "Connect an Emby account first")
                val itemId = call.parameters["id"]
                    ?: return@get call.fail(HttpStatusCode.BadRequest, "Missing item id")

                val item = withContext(Dispatchers.IO) { client.item(session, itemId) }
                    ?: return@get call.fail(HttpStatusCode.NotFound, "No such item for this user")
                call.respond(item)
            }

            get("/items/{id}/episodes") {
                val appUserId = userIdOf(call)
                    ?: return@get call.fail(HttpStatusCode.Unauthorized, "Not signed in to this service")
                val session = sessions.get(appUserId)
                    ?: return@get call.fail(HttpStatusCode.Conflict, "Connect an Emby account first")
                val itemId = call.parameters["id"]
                    ?: return@get call.fail(HttpStatusCode.BadRequest, "Missing container id")

                val episodes = withContext(Dispatchers.IO) { client.episodes(session, itemId) }
                call.respond(episodes)
            }

            get("/subtitles/{id}/{source}/{index}") {
                val appUserId = userIdOf(call)
                    ?: return@get call.fail(HttpStatusCode.Unauthorized, "Not signed in to this service")
                val session = sessions.get(appUserId)
                    ?: return@get call.fail(HttpStatusCode.Conflict, "Connect an Emby account first")
                val itemId = call.parameters["id"]
                    ?: return@get call.fail(HttpStatusCode.BadRequest, "Missing item id")
                val sourceId = call.parameters["source"]
                    ?: return@get call.fail(HttpStatusCode.BadRequest, "Missing source id")
                val trackIndex = call.parameters["index"]?.toIntOrNull()
                    ?: return@get call.fail(HttpStatusCode.BadRequest, "Invalid subtitle index")

                val clean = call.request.queryParameters["clean"]?.lowercase() != "false"
                val stripTags = call.request.queryParameters["stripTags"]?.lowercase() == "true"

                val item = withContext(Dispatchers.IO) { client.item(session, itemId) }
                    ?: return@get call.fail(HttpStatusCode.NotFound, "No such item for this user")
                val source = item.sources.firstOrNull { it.id == sourceId }
                    ?: return@get call.fail(HttpStatusCode.NotFound, "No such media source")
                val track = source.subtitles.firstOrNull { it.index == trackIndex }
                    ?: return@get call.fail(HttpStatusCode.NotFound, "No such text subtitle track")

                val bytes = withContext(Dispatchers.IO) {
                    client.fetchSubtitle(session, item.id, source.id, track, cleanSubRip = clean, stripFormattingTags = stripTags)
                } ?: return@get call.fail(HttpStatusCode.NotFound, "Subtitle track could not be fetched from Emby")

                val fileName = FileNaming.safeSubtitleFileName(
                    videoBaseName = item.displayTitle,
                    language = track.canonicalLanguage ?: track.language,
                    index = track.index,
                    forced = track.isForced,
                )
                call.response.header(HttpHeaders.ContentDisposition, FileNaming.contentDisposition(fileName))
                call.response.header(HttpHeaders.CacheControl, "no-store")
                call.respondBytes(bytes, ContentType.parse("application/x-subrip; charset=utf-8"))
            }

            /** Direct streaming proxy with Range + If-Range pass-through (no local disk buffering). */
            get("/download/{id}") {
                val appUserId = userIdOf(call)
                    ?: return@get call.fail(HttpStatusCode.Unauthorized, "Not signed in to this service")
                val session = sessions.get(appUserId)
                    ?: return@get call.fail(HttpStatusCode.Conflict, "Connect an Emby account first")
                val itemId = call.parameters["id"]
                    ?: return@get call.fail(HttpStatusCode.BadRequest, "Missing item id")

                val item = withContext(Dispatchers.IO) { client.item(session, itemId, includePlaybackInfo = false) }
                    ?: return@get call.fail(HttpStatusCode.NotFound, "No such item for this user")
                if (item.mediaType != null && item.mediaType != "Video") {
                    return@get call.fail(HttpStatusCode.Conflict, "Not a video item")
                }
                val requestedSource = call.request.queryParameters["source"]
                val source = requestedSource?.let { sid -> item.sources.firstOrNull { it.id == sid } }
                    ?: item.sources.firstOrNull()
                    ?: return@get call.fail(HttpStatusCode.Conflict, "No media source available")
                if (source.isInfiniteStream) {
                    return@get call.fail(HttpStatusCode.Conflict, "Live streams cannot be saved")
                }

                val upstream = try {
                    withContext(Dispatchers.IO) {
                        client.openOriginal(
                            session = session,
                            itemId = item.id,
                            sourceId = source.id,
                            range = call.request.headers[HttpHeaders.Range],
                            ifRange = call.request.headers[HttpHeaders.IfRange],
                        )
                    }
                } catch (auth: EmbyAuthException) {
                    sessions.remove(appUserId)
                    throw auth
                }

                val fileName = FileNaming.safeVideoFileName(item.displayTitle, source.container ?: item.container)
                call.respond(object : OutgoingContent.WriteChannelContent() {
                    override val status: HttpStatusCode = HttpStatusCode.fromValue(upstream.statusCode)
                    override val contentType: ContentType = runCatching {
                        ContentType.parse(upstream.contentType)
                    }.getOrDefault(ContentType.Application.OctetStream)
                    override val contentLength: Long? = upstream.contentLength
                    override val headers: Headers = Headers.build {
                        append(HttpHeaders.ContentDisposition, FileNaming.contentDisposition(fileName))
                        append(HttpHeaders.AcceptRanges, "bytes")
                        append(HttpHeaders.CacheControl, "no-store")
                        upstream.contentRange?.let { append(HttpHeaders.ContentRange, it) }
                        upstream.etag?.let { append(HttpHeaders.ETag, it) }
                    }

                    override suspend fun writeTo(channel: ByteWriteChannel) {
                        try {
                            withContext(Dispatchers.IO) {
                                upstream.use { stream ->
                                    val buffer = ByteArray(128 * 1024)
                                    while (true) {
                                        val read = stream.body.read(buffer)
                                        if (read < 0) break
                                        channel.writeFully(buffer, 0, read)
                                    }
                                }
                            }
                        } catch (e: CancellationException) {
                            upstream.close()
                            throw e
                        }
                    }
                })
            }

            get("/jobs") {
                val appUserId = userIdOf(call)
                    ?: return@get call.fail(HttpStatusCode.Unauthorized, "Not signed in to this service")
                call.respond(queue.list(appUserId))
            }

            post("/jobs") {
                val appUserId = userIdOf(call)
                    ?: return@post call.fail(HttpStatusCode.Unauthorized, "Not signed in to this service")
                val body = call.receive<CreateJobRequest>()
                val job = withContext(Dispatchers.IO) {
                    queue.enqueue(
                        ownerId = appUserId,
                        request = EnqueueJobRequest(
                            itemId = body.itemId,
                            sourceId = body.sourceId,
                            includeSubtitles = body.includeSubtitles,
                            subtitleIndexes = body.subtitleIndexes,
                            cleanSubtitles = body.cleanSubtitles,
                            saveArtwork = body.saveArtwork,
                        ),
                    )
                }
                call.response.status(HttpStatusCode.Accepted)
                call.respond(job)
            }

            post("/jobs/batch") {
                val appUserId = userIdOf(call)
                    ?: return@post call.fail(HttpStatusCode.Unauthorized, "Not signed in to this service")
                val session = sessions.get(appUserId)
                    ?: return@post call.fail(HttpStatusCode.Conflict, "Connect an Emby account first")
                val body = call.receive<CreateBatchRequest>()
                val limit = body.maxItems.coerceIn(1, 100)
                val episodes = withContext(Dispatchers.IO) { client.episodes(session, body.containerId) }.take(limit)
                if (episodes.isEmpty()) {
                    return@post call.fail(HttpStatusCode.NotFound, "No downloadable episodes found in this container")
                }
                val created = withContext(Dispatchers.IO) {
                    episodes.mapNotNull { ep ->
                        runCatching {
                            queue.enqueue(
                                ownerId = appUserId,
                                request = EnqueueJobRequest(
                                    itemId = ep.id,
                                    sourceId = ep.primarySourceId,
                                    includeSubtitles = body.includeSubtitles,
                                    cleanSubtitles = body.cleanSubtitles,
                                    saveArtwork = body.saveArtwork,
                                ),
                            )
                        }.getOrNull()
                    }
                }
                call.response.status(HttpStatusCode.Accepted)
                call.respond(BatchJobsResponse(queued = created.size, jobs = created))
            }

            get("/jobs/{jobId}") {
                val appUserId = userIdOf(call)
                    ?: return@get call.fail(HttpStatusCode.Unauthorized, "Not signed in to this service")
                val jobId = call.parameters["jobId"]
                    ?: return@get call.fail(HttpStatusCode.BadRequest, "Missing job id")
                val job = queue.get(appUserId, jobId)
                    ?: return@get call.fail(HttpStatusCode.NotFound, "No such download job")
                call.respond(job)
            }

            post("/jobs/{jobId}/pause") {
                val appUserId = userIdOf(call)
                    ?: return@post call.fail(HttpStatusCode.Unauthorized, "Not signed in to this service")
                val jobId = call.parameters["jobId"]
                    ?: return@post call.fail(HttpStatusCode.BadRequest, "Missing job id")
                val job = queue.pause(appUserId, jobId)
                    ?: return@post call.fail(HttpStatusCode.NotFound, "No such download job")
                call.respond(job)
            }

            post("/jobs/{jobId}/resume") {
                val appUserId = userIdOf(call)
                    ?: return@post call.fail(HttpStatusCode.Unauthorized, "Not signed in to this service")
                val jobId = call.parameters["jobId"]
                    ?: return@post call.fail(HttpStatusCode.BadRequest, "Missing job id")
                val job = queue.resume(appUserId, jobId)
                    ?: return@post call.fail(HttpStatusCode.NotFound, "No such download job")
                call.respond(job)
            }

            post("/jobs/{jobId}/cancel") {
                val appUserId = userIdOf(call)
                    ?: return@post call.fail(HttpStatusCode.Unauthorized, "Not signed in to this service")
                val jobId = call.parameters["jobId"]
                    ?: return@post call.fail(HttpStatusCode.BadRequest, "Missing job id")
                val job = queue.cancel(appUserId, jobId)
                    ?: return@post call.fail(HttpStatusCode.NotFound, "No such download job")
                call.respond(job)
            }

            delete("/jobs/{jobId}") {
                val appUserId = userIdOf(call)
                    ?: return@delete call.fail(HttpStatusCode.Unauthorized, "Not signed in to this service")
                val jobId = call.parameters["jobId"]
                    ?: return@delete call.fail(HttpStatusCode.BadRequest, "Missing job id")
                val deleteFiles = call.request.queryParameters["deleteFiles"]?.lowercase() == "true"
                if (!queue.remove(appUserId, jobId, deleteFiles = deleteFiles)) {
                    return@delete call.fail(HttpStatusCode.Conflict, "Job not found or still active; cancel it first")
                }
                call.respond(NoContentResponse)
            }

            get("/jobs/{jobId}/file") {
                val appUserId = userIdOf(call)
                    ?: return@get call.fail(HttpStatusCode.Unauthorized, "Not signed in to this service")
                val jobId = call.parameters["jobId"]
                    ?: return@get call.fail(HttpStatusCode.BadRequest, "Missing job id")
                val file = queue.resolveCompletedFile(appUserId, jobId)
                    ?: return@get call.fail(HttpStatusCode.NotFound, "Completed file not found")

                val total = Files.size(file)
                val rangeHeader = call.request.headers[HttpHeaders.Range]
                val byteRange = parseSingleRange(rangeHeader, total)
                if (rangeHeader != null && byteRange == null) {
                    call.response.header(HttpHeaders.ContentRange, "bytes */$total")
                    return@get call.fail(HttpStatusCode.RequestedRangeNotSatisfiable, "Invalid byte range")
                }
                val start = byteRange?.first ?: 0L
                val end = byteRange?.second ?: (total - 1L).coerceAtLeast(0L)
                val length = if (total == 0L) 0L else (end - start + 1L)
                val status = if (byteRange != null) HttpStatusCode.PartialContent else HttpStatusCode.OK

                call.respond(object : OutgoingContent.WriteChannelContent() {
                    override val status: HttpStatusCode = status
                    override val contentType: ContentType = ContentType.Application.OctetStream
                    override val contentLength: Long = length
                    override val headers: Headers = Headers.build {
                        append(HttpHeaders.ContentDisposition, FileNaming.contentDisposition(file.fileName.toString()))
                        append(HttpHeaders.AcceptRanges, "bytes")
                        append(HttpHeaders.CacheControl, "no-store")
                        if (byteRange != null) append(HttpHeaders.ContentRange, "bytes $start-$end/$total")
                    }

                    override suspend fun writeTo(channel: ByteWriteChannel) {
                        if (length == 0L) return
                        withContext(Dispatchers.IO) {
                            RandomAccessFile(file.toFile(), "r").use { raf ->
                                raf.seek(start)
                                val buffer = ByteArray(128 * 1024)
                                var remaining = length
                                while (remaining > 0L) {
                                    val read = raf.read(buffer, 0, minOf(buffer.size.toLong(), remaining).toInt())
                                    if (read < 0) break
                                    channel.writeFully(buffer, 0, read)
                                    remaining -= read
                                }
                            }
                        }
                    }
                })
            }
        }
    }
}

private object NoContentResponse : OutgoingContent.NoContent() {
    override val status: HttpStatusCode = HttpStatusCode.NoContent
}

private suspend fun ApplicationCall.fail(status: HttpStatusCode, message: String) {
    response.status(status)
    respond(ErrorResponse(message))
}

private val SINGLE_RANGE = Regex("^bytes=(\\d+)-(\\d*)$")

private fun parseSingleRange(header: String?, total: Long): Pair<Long, Long>? {
    if (header == null || total <= 0L) return null
    val match = SINGLE_RANGE.matchEntire(header.trim()) ?: return null
    val start = match.groupValues[1].toLongOrNull() ?: return null
    val end = match.groupValues[2].takeIf { it.isNotEmpty() }?.toLongOrNull() ?: (total - 1L)
    val clampedEnd = minOf(end, total - 1L)
    if (start < 0L || start > clampedEnd) return null
    return start to clampedEnd
}
