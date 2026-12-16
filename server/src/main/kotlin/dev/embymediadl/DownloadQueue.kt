package dev.embymediadl

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.Closeable
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean

@Serializable
enum class JobState {
    QUEUED,
    RUNNING,
    PAUSED,
    WAITING,
    DONE,
    FAILED,
    CANCELLED;

    val active: Boolean get() = this == QUEUED || this == RUNNING || this == WAITING
    val finished: Boolean get() = this == DONE || this == FAILED || this == CANCELLED
}

@Serializable
data class DownloadJob(
    val id: String,
    val ownerId: String,
    val itemId: String,
    val sourceId: String,
    val title: String,
    val container: String? = null,
    val state: JobState = JobState.QUEUED,
    val doneBytes: Long = 0L,
    val totalBytes: Long? = null,
    val reason: String? = null,
    val failures: Int = 0,
    val retryAtEpochMs: Long = 0L,
    val pausedByUser: Boolean = false,
    val includeSubtitles: Boolean = true,
    val subtitleIndexes: List<Int> = emptyList(),
    val cleanSubtitles: Boolean = true,
    val saveArtwork: Boolean = false,
    val savedFileName: String? = null,
    val savedSubtitles: List<String> = emptyList(),
    val savedArtwork: String? = null,
    val createdAtEpochMs: Long = 0L,
    val updatedAtEpochMs: Long = 0L,
)

data class EnqueueJobRequest(
    val itemId: String,
    val sourceId: String? = null,
    val includeSubtitles: Boolean = true,
    val subtitleIndexes: List<Int> = emptyList(),
    val cleanSubtitles: Boolean = true,
    val saveArtwork: Boolean = false,
)

/**
 * Persistent bounded-concurrency download queue. Persists state atomically to jobs.json without
 * ever writing Emby tokens to disk; each run resolves the owner's live session on demand.
 */
class DownloadQueue(
    private val stateDir: Path,
    private val outputDir: Path,
    private val sessions: SessionStore,
    private val client: EmbyClient,
    private val engine: RangedDownloadEngine,
    private val maxParallel: Int = DEFAULT_MAX_PARALLEL,
    private val backoffMillis: (Int) -> Long = ::defaultBackoffMillis,
    private val clock: () -> Long = System::currentTimeMillis,
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
) : Closeable {
    private val lock = Any()
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private val ledgerFile = stateDir.resolve("jobs.json")
    private val workRoot = stateDir.resolve("work")
    private val jobs = LinkedHashMap<String, DownloadJob>()
    private val running = HashMap<String, ActiveRun>()
    private var wakeJob: Job? = null
    private var lastPersistedAt = 0L

    private class ActiveRun(val coroutine: Job, val cancelled: AtomicBoolean)

    init {
        require(maxParallel in 1..8) { "maxParallel must be between 1 and 8" }
        Files.createDirectories(stateDir)
        Files.createDirectories(workRoot)
        Files.createDirectories(outputDir)
        restoreLedger()
        pump()
    }

    fun list(ownerId: String): List<DownloadJob> = synchronized(lock) {
        jobs.values.filter { it.ownerId == ownerId }.sortedByDescending { it.createdAtEpochMs }
    }

    fun get(ownerId: String, jobId: String): DownloadJob? = synchronized(lock) {
        jobs[jobId]?.takeIf { it.ownerId == ownerId }
    }

    suspend fun enqueue(ownerId: String, request: EnqueueJobRequest): DownloadJob {
        val session = sessions.get(ownerId) ?: throw IllegalStateException("Connect an Emby account first")
        val item = client.item(session, request.itemId)
            ?: throw NoSuchElementException("No such item for this user")
        if (item.mediaType != null && item.mediaType != "Video") {
            throw IllegalArgumentException("Item is not a downloadable video")
        }
        val source = request.sourceId?.let { wanted -> item.sources.firstOrNull { it.id == wanted } }
            ?: item.sources.firstOrNull()
            ?: throw IllegalArgumentException("No media source available")
        if (source.isInfiniteStream) {
            throw IllegalArgumentException("Live streams cannot be saved")
        }

        val now = clock()
        val created = synchronized(lock) {
            // Avoid duplicate active jobs for the exact same owner + item + source.
            val existing = jobs.values.firstOrNull {
                it.ownerId == ownerId && it.itemId == item.id && it.sourceId == source.id && !it.state.finished
            }
            if (existing != null) return@synchronized existing

            val job = DownloadJob(
                id = UUID.randomUUID().toString(),
                ownerId = ownerId,
                itemId = item.id,
                sourceId = source.id,
                title = item.displayTitle,
                container = source.container ?: item.container,
                state = JobState.QUEUED,
                totalBytes = source.size,
                includeSubtitles = request.includeSubtitles,
                subtitleIndexes = request.subtitleIndexes.distinct(),
                cleanSubtitles = request.cleanSubtitles,
                saveArtwork = request.saveArtwork,
                createdAtEpochMs = now,
                updatedAtEpochMs = now,
            )
            jobs[job.id] = job
            persistLocked()
            job
        }
        pump()
        return created
    }

    fun pause(ownerId: String, jobId: String): DownloadJob? {
        val active: ActiveRun?
        val updated = synchronized(lock) {
            val current = jobs[jobId]?.takeIf { it.ownerId == ownerId } ?: return null
            if (current.state.finished) return current
            val next = current.copy(
                state = JobState.PAUSED,
                pausedByUser = true,
                reason = "Paused by user",
                retryAtEpochMs = 0L,
                updatedAtEpochMs = clock(),
            )
            jobs[jobId] = next
            active = running.remove(jobId)
            persistLocked()
            next
        }
        active?.cancelled?.set(true)
        active?.coroutine?.cancel()
        pump()
        return updated
    }

    fun resume(ownerId: String, jobId: String): DownloadJob? {
        val updated = synchronized(lock) {
            val current = jobs[jobId]?.takeIf { it.ownerId == ownerId } ?: return null
            if (current.state !in setOf(JobState.PAUSED, JobState.FAILED, JobState.WAITING)) return current
            val next = current.copy(
                state = JobState.QUEUED,
                pausedByUser = false,
                reason = null,
                failures = 0,
                retryAtEpochMs = 0L,
                updatedAtEpochMs = clock(),
            )
            jobs[jobId] = next
            persistLocked()
            next
        }
        pump()
        return updated
    }

    fun cancel(ownerId: String, jobId: String): DownloadJob? {
        val active: ActiveRun?
        val updated = synchronized(lock) {
            val current = jobs[jobId]?.takeIf { it.ownerId == ownerId } ?: return null
            if (current.state == JobState.DONE) return current
            val next = current.copy(
                state = JobState.CANCELLED,
                pausedByUser = false,
                reason = "Cancelled",
                doneBytes = 0L,
                retryAtEpochMs = 0L,
                updatedAtEpochMs = clock(),
            )
            jobs[jobId] = next
            active = running.remove(jobId)
            persistLocked()
            next
        }
        if (active == null) {
            deleteWorkDir(jobId)
        } else {
            active.cancelled.set(true)
            active.coroutine.cancel()
            active.coroutine.invokeOnCompletion { deleteWorkDir(jobId) }
        }
        pump()
        return updated
    }

    fun remove(ownerId: String, jobId: String, deleteFiles: Boolean = false): Boolean {
        val removed = synchronized(lock) {
            val current = jobs[jobId]?.takeIf { it.ownerId == ownerId } ?: return false
            if (!current.state.finished) return false
            jobs.remove(jobId)
            persistLocked()
            current
        }
        deleteWorkDir(jobId)
        if (deleteFiles) {
            removed.savedFileName?.let { resolveSafeOutput(ownerId, it)?.let(Files::deleteIfExists) }
            removed.savedSubtitles.forEach { resolveSafeOutput(ownerId, it)?.let(Files::deleteIfExists) }
            removed.savedArtwork?.let { resolveSafeOutput(ownerId, it)?.let(Files::deleteIfExists) }
        }
        return true
    }

    fun resolveCompletedFile(ownerId: String, jobId: String): Path? {
        val job = get(ownerId, jobId) ?: return null
        if (job.state != JobState.DONE || job.savedFileName.isNullOrBlank()) return null
        return resolveSafeOutput(ownerId, job.savedFileName)?.takeIf { Files.isRegularFile(it) }
    }

    fun ownerOutputDir(ownerId: String): Path {
        val safeOwner = ownerId.filter { it.isLetterOrDigit() || it in "-_" }.take(64).ifEmpty { "default" }
        return outputDir.resolve(safeOwner).normalize()
    }

    private fun resolveSafeOutput(ownerId: String, fileName: String): Path? {
        val base = ownerOutputDir(ownerId)
        val candidate = base.resolve(fileName).normalize()
        return candidate.takeIf { it.startsWith(base) && it.parent == base }
    }

    fun pump() {
        val toStart = ArrayList<DownloadJob>()
        synchronized(lock) {
            val now = clock()
            for (job in jobs.values.toList()) {
                if (running.size + toStart.size >= maxParallel) break
                val due = job.state == JobState.QUEUED ||
                    (job.state == JobState.WAITING && job.retryAtEpochMs <= now && job.id !in running)
                if (!due) continue
                val started = job.copy(state = JobState.RUNNING, retryAtEpochMs = 0L, reason = null, updatedAtEpochMs = now)
                jobs[job.id] = started
                toStart += started
            }
            if (toStart.isNotEmpty()) persistLocked()
            toStart.forEach { job ->
                val flag = AtomicBoolean(false)
                val coroutine = scope.launch { execute(job, flag) }
                running[job.id] = ActiveRun(coroutine, flag)
            }
            scheduleWakeLocked(now)
        }
    }

    private fun scheduleWakeLocked(now: Long) {
        wakeJob?.cancel()
        val earliest = jobs.values
            .filter { it.state == JobState.WAITING && it.retryAtEpochMs > now }
            .minOfOrNull { it.retryAtEpochMs } ?: return
        val delayMs = (earliest - now).coerceAtLeast(10L)
        wakeJob = scope.launch {
            delay(delayMs)
            pump()
        }
    }

    private suspend fun execute(job: DownloadJob, cancelled: AtomicBoolean) {
        var sawNewBytes = false
        val outcome = try {
            val session = sessions.get(job.ownerId)
                ?: throw EmbyAuthException("Emby session expired; sign in again", 401)
            val detail = client.item(session, job.itemId)
                ?: throw DownloadRefusedException("GONE", "Emby no longer has this item")
            val source = detail.sources.firstOrNull { it.id == job.sourceId }
                ?: throw DownloadRefusedException("GONE", "Selected media version is no longer available")
            val chosenSubtitles = if (!job.includeSubtitles) {
                emptyList()
            } else if (job.subtitleIndexes.isNotEmpty()) {
                val wanted = job.subtitleIndexes.toSet()
                source.subtitles.filter { it.index in wanted }
            } else {
                source.subtitles
            }
            val plan = DownloadPlanRequest(
                itemId = detail.id,
                sourceId = source.id,
                title = detail.displayTitle,
                container = source.container ?: detail.container,
                subtitleTracks = chosenSubtitles,
                cleanSubtitles = job.cleanSubtitles,
                saveArtwork = job.saveArtwork,
                primaryImageTag = detail.primaryImageTag,
            )
            val completed = engine.download(
                session = session,
                request = plan,
                workDir = workDirFor(job.id),
                outputDir = ownerOutputDir(job.ownerId),
                cancelled = cancelled,
            ) { done, total ->
                if (done > job.doneBytes) sawNewBytes = true
                recordProgress(job.id, done, total)
            }
            RunOutcome.Done(completed)
        } catch (e: CancellationException) {
            throw e
        } catch (_: InterruptedException) {
            return
        } catch (e: EmbyAuthException) {
            RunOutcome.Blocked(e.message ?: "Emby session expired; reconnect and resume")
        } catch (e: DownloadRefusedException) {
            if (e.code == "STORAGE_LOW") RunOutcome.Blocked(e.message ?: "Not enough free disk space")
            else RunOutcome.Failed(e.message ?: "Download refused")
        } catch (e: EmbyUpstreamException) {
            if (e.statusCode in setOf(403, 404, 410)) RunOutcome.Failed(e.message ?: "Emby refused the file")
            else RunOutcome.Retry(e.message ?: "Temporary upstream error")
        } catch (e: IOException) {
            RunOutcome.Retry(e.message ?: "Connection interrupted")
        } catch (e: Throwable) {
            if (e is VirtualMachineError) throw e
            RunOutcome.Failed("Download failed (${e.javaClass.simpleName})")
        }

        synchronized(lock) {
            val active = running[job.id]
            if (active == null || active.cancelled !== cancelled) return
            running.remove(job.id)
            val current = jobs[job.id] ?: return
            if (current.state != JobState.RUNNING) return

            val now = clock()
            val next = when (outcome) {
                is RunOutcome.Done -> {
                    deleteWorkDir(job.id)
                    current.copy(
                        state = JobState.DONE,
                        doneBytes = outcome.completed.bytesWritten,
                        totalBytes = outcome.completed.bytesWritten,
                        savedFileName = outcome.completed.videoFileName,
                        savedSubtitles = outcome.completed.subtitleFiles,
                        savedArtwork = outcome.completed.artworkFile,
                        reason = null,
                        failures = 0,
                        retryAtEpochMs = 0L,
                        updatedAtEpochMs = now,
                    )
                }
                is RunOutcome.Retry -> {
                    val failures = if (sawNewBytes) 1 else current.failures + 1
                    if (failures > MAX_FAILURES) {
                        current.copy(
                            state = JobState.FAILED,
                            failures = failures,
                            reason = "Stopped after repeated connection failures. Resume to retry.",
                            retryAtEpochMs = 0L,
                            updatedAtEpochMs = now,
                        )
                    } else {
                        current.copy(
                            state = JobState.WAITING,
                            failures = failures,
                            reason = outcome.reason,
                            retryAtEpochMs = now + backoffMillis(failures),
                            updatedAtEpochMs = now,
                        )
                    }
                }
                is RunOutcome.Blocked -> current.copy(
                    state = JobState.PAUSED,
                    pausedByUser = true,
                    reason = outcome.reason,
                    retryAtEpochMs = 0L,
                    updatedAtEpochMs = now,
                )
                is RunOutcome.Failed -> current.copy(
                    state = JobState.FAILED,
                    reason = outcome.reason,
                    retryAtEpochMs = 0L,
                    updatedAtEpochMs = now,
                )
            }
            jobs[job.id] = next
            persistLocked()
        }
        pump()
    }

    private fun recordProgress(jobId: String, done: Long, total: Long?) {
        synchronized(lock) {
            val current = jobs[jobId] ?: return
            if (current.state != JobState.RUNNING) return
            val now = clock()
            val updated = current.copy(
                doneBytes = done,
                totalBytes = total ?: current.totalBytes,
                failures = if (done > current.doneBytes) 0 else current.failures,
                updatedAtEpochMs = now,
            )
            jobs[jobId] = updated
            if (now - lastPersistedAt >= PROGRESS_PERSIST_MS) {
                persistLocked()
            }
        }
    }

    private fun restoreLedger() {
        if (!Files.isRegularFile(ledgerFile)) return
        val restored = runCatching {
            json.decodeFromString<List<DownloadJob>>(Files.readString(ledgerFile))
        }.getOrDefault(emptyList())
        synchronized(lock) {
            for (job in restored) {
                val normalized = when {
                    job.state == JobState.RUNNING -> job.copy(state = JobState.QUEUED, reason = "Resuming after restart")
                    job.state == JobState.WAITING -> job.copy(retryAtEpochMs = 0L)
                    else -> job
                }
                jobs[normalized.id] = normalized
            }
            persistLocked()
        }
    }

    private fun persistLocked() {
        val tmp = stateDir.resolve("jobs.json.tmp")
        Files.writeString(tmp, json.encodeToString(jobs.values.toList()))
        try {
            Files.move(tmp, ledgerFile, REPLACE_EXISTING, ATOMIC_MOVE)
        } catch (_: Exception) {
            Files.move(tmp, ledgerFile, REPLACE_EXISTING)
        }
        lastPersistedAt = clock()
    }

    private fun workDirFor(jobId: String): Path =
        workRoot.resolve(jobId.filter { it.isLetterOrDigit() || it == '-' }.take(64))

    private fun deleteWorkDir(jobId: String) {
        val dir = workDirFor(jobId)
        if (!Files.exists(dir)) return
        runCatching {
            Files.walk(dir).sorted(Comparator.reverseOrder()).forEach { Files.deleteIfExists(it) }
        }
    }

    override fun close() {
        val activeRuns = synchronized(lock) {
            wakeJob?.cancel()
            running.values.toList().also { running.clear() }
        }
        activeRuns.forEach {
            it.cancelled.set(true)
            it.coroutine.cancel()
        }
        synchronized(lock) { persistLocked() }
        scope.cancel()
    }

    private sealed interface RunOutcome {
        class Done(val completed: CompletedDownload) : RunOutcome
        class Retry(val reason: String) : RunOutcome
        class Blocked(val reason: String) : RunOutcome
        class Failed(val reason: String) : RunOutcome
    }

    companion object {
        const val DEFAULT_MAX_PARALLEL = 2
        const val MAX_FAILURES = 10
        private const val PROGRESS_PERSIST_MS = 2_000L

        fun defaultBackoffMillis(failures: Int): Long =
            minOf(5L * 60_000L, 2_000L shl (failures - 1).coerceIn(0, 20))
    }
}
