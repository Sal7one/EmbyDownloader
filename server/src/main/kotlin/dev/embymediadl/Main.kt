package dev.embymediadl

import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.application.Application
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.ApplicationStopped
import io.ktor.server.application.install
import io.ktor.server.engine.embeddedServer
import io.ktor.server.netty.Netty
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation
import io.ktor.server.plugins.cors.routing.CORS
import io.ktor.server.plugins.statuspages.StatusPages
import io.ktor.server.request.header
import io.ktor.server.response.respond
import kotlinx.serialization.json.Json
import java.nio.file.Path
import java.security.MessageDigest

fun Application.configureDownloaderApp(
    client: EmbyClient,
    sessions: SessionStore,
    queue: DownloadQueue,
    allowedHosts: Set<String> = emptySet(),
    allowInsecurePublicHttp: Boolean = false,
    corsOrigins: Set<String> = emptySet(),
    userIdOf: (ApplicationCall) -> String?,
) {
    install(ContentNegotiation) {
        json(Json { ignoreUnknownKeys = true; encodeDefaults = true })
    }
    if (corsOrigins.isNotEmpty()) {
        install(CORS) {
            allowMethod(HttpMethod.Get)
            allowMethod(HttpMethod.Post)
            allowMethod(HttpMethod.Delete)
            allowMethod(HttpMethod.Options)
            allowHeader(HttpHeaders.Authorization)
            allowHeader(HttpHeaders.ContentType)
            allowHeader("X-User-Id")
            allowHeader(HttpHeaders.Range)
            corsOrigins.forEach { origin ->
                val uri = java.net.URI(origin)
                val hostPort = if (uri.port == -1) uri.host else "${uri.host}:${uri.port}"
                allowHost(hostPort, schemes = listOf(uri.scheme))
            }
        }
    }
    install(StatusPages) {
        exception<EmbyAuthException> { call, cause ->
            call.response.status(HttpStatusCode.Unauthorized)
            call.respond(ErrorResponse(cause.message ?: "Emby authentication failed"))
        }
        exception<HostNotAllowedException> { call, cause ->
            call.response.status(HttpStatusCode.Forbidden)
            call.respond(ErrorResponse(cause.message ?: "Host not allowed"))
        }
        exception<BadServerAddressException> { call, cause ->
            call.response.status(HttpStatusCode.BadRequest)
            call.respond(ErrorResponse(cause.message ?: "Invalid server address"))
        }
        exception<EmbyUpstreamException> { call, cause ->
            val status = when (cause.statusCode) {
                403 -> HttpStatusCode.Forbidden
                404 -> HttpStatusCode.NotFound
                else -> HttpStatusCode.BadGateway
            }
            call.response.status(status)
            call.respond(ErrorResponse(cause.message ?: "Emby request failed"))
        }
        exception<NoSuchElementException> { call, cause ->
            call.response.status(HttpStatusCode.NotFound)
            call.respond(ErrorResponse(cause.message ?: "Item not found"))
        }
        exception<IllegalStateException> { call, cause ->
            call.response.status(HttpStatusCode.Conflict)
            call.respond(ErrorResponse(cause.message ?: "Precondition not met"))
        }
        exception<IllegalArgumentException> { call, cause ->
            call.response.status(HttpStatusCode.BadRequest)
            call.respond(ErrorResponse(cause.message ?: "Invalid request"))
        }
    }

    embyDownloaderRoutes(
        client = client,
        sessions = sessions,
        queue = queue,
        allowedHosts = allowedHosts,
        allowInsecurePublicHttp = allowInsecurePublicHttp,
        userIdOf = userIdOf,
    )
}

fun main() {
    val port = System.getenv("PORT")?.toIntOrNull() ?: 8080
    val bindHost = System.getenv("BIND_HOST") ?: "127.0.0.1"
    val allowedHosts = System.getenv("EMBY_ALLOWED_HOSTS").orEmpty()
        .split(',').map { it.trim().lowercase() }.filter { it.isNotEmpty() }.toSet()
    val allowInsecurePublicHttp = System.getenv("EMBY_ALLOW_INSECURE_HTTP")?.equals("true", ignoreCase = true) == true
    val corsOrigins = System.getenv("CORS_ALLOWED_ORIGINS").orEmpty()
        .split(',').map { it.trim() }.filter { it.isNotEmpty() }.toSet()

    val stateDir = Path.of(System.getenv("STATE_DIR") ?: "./data/state").toAbsolutePath().normalize()
    val downloadDir = Path.of(System.getenv("DOWNLOAD_DIR") ?: "./data/downloads").toAbsolutePath().normalize()
    val maxParallel = (System.getenv("MAX_PARALLEL_JOBS")?.toIntOrNull() ?: DownloadQueue.DEFAULT_MAX_PARALLEL).coerceIn(1, 8)
    val segments = (System.getenv("DOWNLOAD_SEGMENTS")?.toIntOrNull() ?: RangedDownloadEngine.DEFAULT_SEGMENTS).coerceIn(1, 16)
    val serviceToken = System.getenv("SERVICE_API_TOKEN")?.takeIf { it.isNotBlank() }

    val encryptionKey = EncryptedFileSessionStore.loadOrCreateKey(stateDir, System.getenv("SESSION_ENCRYPTION_KEY_BASE64"))
    val sessions = EncryptedFileSessionStore(stateDir.resolve("sessions"), encryptionKey)
    val client = EmbyClient()
    val engine = RangedDownloadEngine(client = client, segments = segments)
    val queue = DownloadQueue(
        stateDir = stateDir,
        outputDir = downloadDir,
        sessions = sessions,
        client = client,
        engine = engine,
        maxParallel = maxParallel,
    )

    if (allowedHosts.isEmpty()) {
        System.err.println("WARNING: EMBY_ALLOWED_HOSTS is empty; /api/emby/connect accepts any reachable host.")
    }
    if (serviceToken == null) {
        System.err.println("WARNING: SERVICE_API_TOKEN is unset; trusting X-User-Id header (suitable for loopback testing only).")
    }

    val expectedTokenBytes = serviceToken?.encodeToByteArray()

    embeddedServer(Netty, port = port, host = bindHost) {
        monitor.subscribe(ApplicationStopped) {
            queue.close()
            client.close()
        }
        configureDownloaderApp(
            client = client,
            sessions = sessions,
            queue = queue,
            allowedHosts = allowedHosts,
            allowInsecurePublicHttp = allowInsecurePublicHttp,
            corsOrigins = corsOrigins,
        ) { call ->
            if (expectedTokenBytes != null) {
                val auth = call.request.header(HttpHeaders.Authorization).orEmpty()
                val provided = auth.removePrefix("Bearer ").takeIf { auth.startsWith("Bearer ") }?.trim()
                    ?: return@configureDownloaderApp null
                if (!MessageDigest.isEqual(provided.encodeToByteArray(), expectedTokenBytes)) {
                    return@configureDownloaderApp null
                }
                call.request.header("X-User-Id")?.takeIf { it.isNotBlank() } ?: "owner"
            } else {
                call.request.header("X-User-Id")?.takeIf { it.isNotBlank() }
            }
        }
    }.start(wait = true)
}
