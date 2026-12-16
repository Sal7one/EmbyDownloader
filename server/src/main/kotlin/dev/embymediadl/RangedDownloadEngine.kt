package dev.embymediadl

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import java.io.IOException
import java.io.InterruptedIOException
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.nio.file.StandardOpenOption.CREATE
import java.nio.file.StandardOpenOption.READ
import java.nio.file.StandardOpenOption.WRITE
import java.util.concurrent.Callable
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLongArray

class DownloadRefusedException(val code: String, message: String) : Exception(message)

data class DownloadPlanRequest(
    val itemId: String,
    val sourceId: String,
    val title: String,
    val container: String?,
    val subtitleTracks: List<SubtitleTrack> = emptyList(),
    val cleanSubtitles: Boolean = true,
    val saveArtwork: Boolean = false,
    val primaryImageTag: String? = null,
)

data class CompletedDownload(
    val videoFile: Path,
    val videoFileName: String,
    val bytesWritten: Long,
    val subtitleFiles: List<String>,
    val artworkFile: String? = null,
)

/**
 * Downloads an Emby static stream into a preallocated hidden .part file using parallel byte-range
 * segments when the server provides ranges and a strong ETag validator, falling back to a single
 * stream otherwise. Segment offsets are checkpointed atomically so interruptions or restarts resume
 * without re-fetching completed bytes, and a changed ETag cleanly restarts from zero.
 */
class RangedDownloadEngine(
    private val client: EmbyClient,
    private val segments: Int = DEFAULT_SEGMENTS,
    private val minSegmentedBytes: Long = DEFAULT_MIN_SEGMENTED_BYTES,
    private val reserveBytes: Long = DEFAULT_RESERVE_BYTES,
    private val checkpointIntervalMillis: Long = DEFAULT_CHECKPOINT_MILLIS,
) {
    fun download(
        session: EmbySession,
        request: DownloadPlanRequest,
        workDir: Path,
        outputDir: Path,
        cancelled: AtomicBoolean,
        onProgress: (doneBytes: Long, totalBytes: Long?) -> Unit,
    ): CompletedDownload {
        Files.createDirectories(workDir)
        Files.createDirectories(outputDir)

        val partFile = workDir.resolve(".download.part")
        val stateFile = workDir.resolve("download.state")
        checkNotCancelled(cancelled)

        val probe = probeStream(session, request.itemId, request.sourceId)
        val total = probe.totalBytes
        if (total != null && total > MAX_BYTES) {
            throw DownloadRefusedException("TOO_LARGE", "File exceeds maximum allowed download size")
        }
        if (total != null && reserveBytes > 0L) {
            val usable = runCatching { Files.getFileStore(outputDir).usableSpace }.getOrDefault(Long.MAX_VALUE)
            val alreadyAllocated = if (Files.isRegularFile(partFile)) Files.size(partFile) else 0L
            if (usable < total + reserveBytes - alreadyAllocated) {
                throw DownloadRefusedException("STORAGE_LOW", "Not enough free disk space for this download")
            }
        }

        if (total != null && probe.strongEtag != null && total >= minSegmentedBytes && segments > 1) {
            downloadSegmented(session, request, partFile, stateFile, total, probe.strongEtag, cancelled, onProgress)
        } else {
            downloadSingle(session, request, partFile, stateFile, total, probe.strongEtag, cancelled, onProgress)
        }

        checkNotCancelled(cancelled)
        val finalFileName = FileNaming.safeVideoFileName(request.title, request.container)
        val finalPath = FileNaming.uniquePath(outputDir, finalFileName)
        moveAtomically(partFile, finalPath)
        Files.deleteIfExists(stateFile)

        val finalSize = Files.size(finalPath)
        val stem = finalPath.fileName.toString().substringBeforeLast('.')

        // Subtitles and artwork run after the video completes so a missing sidecar never fails the film.
        val savedSubtitles = ArrayList<String>()
        for (track in request.subtitleTracks) {
            if (cancelled.get()) break
            val bytes = runCatching {
                client.fetchSubtitle(session, request.itemId, request.sourceId, track, cleanSubRip = request.cleanSubtitles)
            }.getOrNull() ?: continue
            val subName = FileNaming.safeSubtitleFileName(stem, track.canonicalLanguage ?: track.language, track.index, track.isForced)
            val subPath = outputDir.resolve(subName)
            val tmpSub = workDir.resolve(".sub.${track.index}.tmp")
            Files.write(tmpSub, bytes)
            moveAtomically(tmpSub, subPath)
            savedSubtitles += subPath.fileName.toString()
        }

        var artworkName: String? = null
        if (request.saveArtwork && !cancelled.get()) {
            val artBytes = runCatching {
                client.fetchArtwork(session, request.itemId, request.primaryImageTag)
            }.getOrNull()
            if (artBytes != null && artBytes.isNotEmpty()) {
                val artPath = outputDir.resolve("$stem.poster.jpg")
                val tmpArt = workDir.resolve(".art.tmp")
                Files.write(tmpArt, artBytes)
                moveAtomically(tmpArt, artPath)
                artworkName = artPath.fileName.toString()
            }
        }

        onProgress(finalSize, finalSize)
        return CompletedDownload(
            videoFile = finalPath,
            videoFileName = finalPath.fileName.toString(),
            bytesWritten = finalSize,
            subtitleFiles = savedSubtitles,
            artworkFile = artworkName,
        )
    }

    private fun probeStream(session: EmbySession, itemId: String, sourceId: String): ProbePlan {
        return client.openOriginal(session, itemId, sourceId, range = "bytes=0-0").use { response ->
            when (response.statusCode) {
                206 -> {
                    val total = PROBE_RANGE.matchEntire(response.contentRange.orEmpty())
                        ?.groupValues?.get(1)?.toLongOrNull()
                    if (total == null || total <= 0L) {
                        throw DownloadRefusedException("BAD_RANGE", "Server returned an invalid Content-Range during probe")
                    }
                    ProbePlan(total, EmbyClient.strongValidator(response.etag))
                }
                200 -> ProbePlan(response.contentLength?.takeIf { it > 0L }, null)
                else -> throw IOException("Unexpected probe status ${response.statusCode}")
            }
        }
    }

    private fun downloadSegmented(
        session: EmbySession,
        request: DownloadPlanRequest,
        partFile: Path,
        stateFile: Path,
        total: Long,
        etag: String,
        cancelled: AtomicBoolean,
        onProgress: (Long, Long?) -> Unit,
    ) {
        val count = segments.coerceIn(1, 16)
        val bounds = (0 until count).map { idx -> (total * idx / count) to (total * (idx + 1) / count - 1) }
        val saved = readState(stateFile, total, etag, count)
        val positions = AtomicLongArray(count).also { arr ->
            bounds.forEachIndexed { idx, (start, _) -> arr.set(idx, saved?.get(idx) ?: start) }
        }
        if (saved == null) {
            Files.deleteIfExists(partFile)
            Files.deleteIfExists(stateFile)
        }

        FileChannel.open(partFile, CREATE, WRITE, READ).use { channel ->
            if (channel.size() > total) channel.truncate(total)
            if (channel.size() < total) channel.write(ByteBuffer.wrap(byteArrayOf(0)), total - 1)

            val pool = Executors.newFixedThreadPool(count) { work ->
                Thread(work, "emby-dl-segment").apply { isDaemon = true }
            }
            try {
                val futures = bounds.mapIndexed { idx, (_, end) ->
                    pool.submit(Callable {
                        var attempts = 0
                        while (positions.get(idx) <= end) {
                            checkNotCancelled(cancelled)
                            val from = positions.get(idx)
                            try {
                                client.openOriginal(
                                    session = session,
                                    itemId = request.itemId,
                                    sourceId = request.sourceId,
                                    range = "bytes=$from-$end",
                                    ifRange = etag,
                                ).use { stream ->
                                    if (stream.statusCode == 200) {
                                        throw DownloadRefusedException("FILE_CHANGED", "Original file changed during download")
                                    }
                                    val streamEtag = EmbyClient.strongValidator(stream.etag)
                                    val expectedRange = "bytes $from-$end/$total"
                                    if (stream.statusCode != 206 ||
                                        streamEtag != etag ||
                                        stream.contentRange != expectedRange
                                    ) {
                                        throw IOException("Range mismatch: status=${stream.statusCode} range=${stream.contentRange}")
                                    }
                                    copyRange(stream.body, channel, positions, idx, end, cancelled)
                                }
                                attempts = 0
                            } catch (e: DownloadRefusedException) {
                                throw e
                            } catch (e: EmbyAuthException) {
                                throw e
                            } catch (e: IOException) {
                                if (e is InterruptedIOException && cancelled.get()) throw InterruptedException()
                                if (++attempts > MAX_RETRIES) throw e
                                Thread.sleep(minOf(1_000L * attempts, 5_000L))
                            }
                        }
                    })
                }

                var lastCheckpoint = System.nanoTime()
                val intervalNanos = TimeUnit.MILLISECONDS.toNanos(checkpointIntervalMillis)
                onProgress(bytesReceived(bounds, positions), total)
                while (futures.any { !it.isDone }) {
                    checkNotCancelled(cancelled)
                    Thread.sleep(100)
                    val now = System.nanoTime()
                    if (now - lastCheckpoint >= intervalNanos) {
                        channel.force(false)
                        writeState(stateFile, total, etag, positions)
                        onProgress(bytesReceived(bounds, positions), total)
                        lastCheckpoint = now
                    }
                }
                futures.forEach { future ->
                    try {
                        future.get()
                    } catch (e: ExecutionException) {
                        throw e.cause ?: e
                    }
                }
                channel.force(true)
            } catch (interrupted: InterruptedException) {
                runCatching {
                    channel.force(false)
                    writeState(stateFile, total, etag, positions)
                }
                throw interrupted
            } catch (error: Throwable) {
                // Keep valid segment progress on transient drops, but clear stale state if file changed.
                if (error is DownloadRefusedException && error.code == "FILE_CHANGED") {
                    runCatching { Files.deleteIfExists(stateFile); Files.deleteIfExists(partFile) }
                } else {
                    runCatching {
                        channel.force(false)
                        writeState(stateFile, total, etag, positions)
                    }
                }
                throw error
            } finally {
                pool.shutdownNow()
                pool.awaitTermination(10, TimeUnit.SECONDS)
            }
        }
    }

    private fun downloadSingle(
        session: EmbySession,
        request: DownloadPlanRequest,
        partFile: Path,
        stateFile: Path,
        knownTotal: Long?,
        strongEtag: String?,
        cancelled: AtomicBoolean,
        onProgress: (Long, Long?) -> Unit,
    ) {
        val existingBytes = if (strongEtag != null && Files.isRegularFile(partFile)) {
            val saved = readState(stateFile, knownTotal ?: -1L, strongEtag, 1)
            saved?.firstOrNull()?.takeIf { it in 1 until (knownTotal ?: Long.MAX_VALUE) } ?: 0L
        } else {
            0L
        }
        val rangeHeader = if (existingBytes > 0L) "bytes=$existingBytes-" else null
        val ifRangeHeader = if (existingBytes > 0L) strongEtag else null

        client.openOriginal(session, request.itemId, request.sourceId, range = rangeHeader, ifRange = ifRangeHeader).use { stream ->
            val resumed = stream.statusCode == 206 && existingBytes > 0L &&
                EmbyClient.strongValidator(stream.etag) == strongEtag
            val startOffset = if (resumed) existingBytes else 0L
            if (!resumed) {
                Files.deleteIfExists(partFile)
                Files.deleteIfExists(stateFile)
            }
            val total = stream.contentRange?.substringAfter('/')?.toLongOrNull()
                ?: stream.contentLength?.let { it + startOffset }
                ?: knownTotal

            FileChannel.open(partFile, CREATE, WRITE).use { channel ->
                channel.truncate(startOffset)
                channel.position(startOffset)
                val buffer = ByteArray(BLOCK_BYTES)
                var written = startOffset
                var lastReport = System.nanoTime()
                val intervalNanos = TimeUnit.MILLISECONDS.toNanos(checkpointIntervalMillis)
                onProgress(written, total)

                while (true) {
                    checkNotCancelled(cancelled)
                    val read = stream.body.read(buffer)
                    if (read < 0) break
                    val wrapped = ByteBuffer.wrap(buffer, 0, read)
                    while (wrapped.hasRemaining()) {
                        written += channel.write(wrapped)
                    }
                    if (written > MAX_BYTES) {
                        throw DownloadRefusedException("TOO_LARGE", "File exceeded maximum download size")
                    }
                    val now = System.nanoTime()
                    if (now - lastReport >= intervalNanos) {
                        if (strongEtag != null && total != null) {
                            channel.force(false)
                            writeState(stateFile, total, strongEtag, AtomicLongArray(longArrayOf(written)))
                        }
                        onProgress(written, total)
                        lastReport = now
                    }
                }
                if (total != null && written != total) {
                    if (strongEtag != null) {
                        channel.force(false)
                        writeState(stateFile, total, strongEtag, AtomicLongArray(longArrayOf(written)))
                    }
                    throw IOException("Stream ended early ($written of $total bytes)")
                }
                channel.force(true)
            }
        }
    }

    private fun copyRange(
        input: java.io.InputStream,
        channel: FileChannel,
        positions: AtomicLongArray,
        index: Int,
        end: Long,
        cancelled: AtomicBoolean,
    ) {
        val buffer = ByteArray(BLOCK_BYTES)
        while (positions.get(index) <= end) {
            checkNotCancelled(cancelled)
            val remaining = end - positions.get(index) + 1
            val read = input.read(buffer, 0, minOf(buffer.size.toLong(), remaining).toInt())
            if (read < 0) throw IOException("Segment $index ended early")
            var offset = positions.get(index)
            val wrapped = ByteBuffer.wrap(buffer, 0, read)
            while (wrapped.hasRemaining()) {
                offset += channel.write(wrapped, offset)
            }
            positions.set(index, offset)
        }
    }

    private fun bytesReceived(bounds: List<Pair<Long, Long>>, positions: AtomicLongArray): Long =
        bounds.indices.sumOf { idx -> (positions.get(idx) - bounds[idx].first).coerceAtLeast(0L) }

    private fun writeState(stateFile: Path, total: Long, etag: String, positions: AtomicLongArray) {
        val payload = buildJsonObject {
            put("total", total)
            put("etag", etag)
            putJsonArray("positions") {
                for (i in 0 until positions.length()) add(JsonPrimitive(positions.get(i)))
            }
        }
        val tmp = stateFile.resolveSibling("${stateFile.fileName}.tmp")
        Files.writeString(tmp, payload.toString())
        moveAtomically(tmp, stateFile)
    }

    private fun readState(stateFile: Path, total: Long, etag: String, count: Int): List<Long>? = try {
        if (!Files.isRegularFile(stateFile)) return null
        val root = Json.parseToJsonElement(Files.readString(stateFile)).jsonObject
        val savedTotal = root.getValue("total").jsonPrimitive.long
        val savedEtag = root.getValue("etag").jsonPrimitive.content
        val positions = root.getValue("positions").jsonArray.map { it.jsonPrimitive.long }
        positions.takeIf { savedTotal == total && savedEtag == etag && it.size == count }
    } catch (_: Exception) {
        null
    }

    private fun moveAtomically(from: Path, to: Path) {
        try {
            Files.move(from, to, REPLACE_EXISTING, ATOMIC_MOVE)
        } catch (_: Exception) {
            Files.move(from, to, REPLACE_EXISTING)
        }
    }

    private fun checkNotCancelled(cancelled: AtomicBoolean) {
        if (cancelled.get() || Thread.currentThread().isInterrupted) throw InterruptedException("Download cancelled")
    }

    private data class ProbePlan(val totalBytes: Long?, val strongEtag: String?)

    companion object {
        const val DEFAULT_SEGMENTS = 4
        const val DEFAULT_MIN_SEGMENTED_BYTES = 16L * 1024 * 1024
        const val DEFAULT_RESERVE_BYTES = 512L * 1024 * 1024
        const val DEFAULT_CHECKPOINT_MILLIS = 1_500L
        private const val BLOCK_BYTES = 256 * 1024
        private const val MAX_RETRIES = 6
        private const val MAX_BYTES = 128L * 1024 * 1024 * 1024
        private val PROBE_RANGE = Regex("bytes 0-0/([0-9]+)")
    }
}
