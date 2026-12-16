package dev.embymediadl

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import java.io.Closeable
import java.io.InputStream
import java.net.InetAddress
import java.net.URLEncoder
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

@Serializable
data class SubtitleTrack(
    val index: Int,
    val language: String? = null,
    val canonicalLanguage: String? = null,
    val label: String,
    val codec: String? = null,
    val isDefault: Boolean = false,
    val isForced: Boolean = false,
    val isExternal: Boolean = false,
    val deliveryUrl: String? = null,
)

@Serializable
data class MediaSourceInfo(
    val id: String,
    val name: String? = null,
    val container: String? = null,
    val size: Long? = null,
    val mediaType: String? = null,
    val bitrate: Long? = null,
    val isInfiniteStream: Boolean = false,
    val subtitles: List<SubtitleTrack> = emptyList(),
    val pictureSubtitleCount: Int = 0,
)

@Serializable
data class EmbyItemDetail(
    val id: String,
    val name: String,
    val displayTitle: String,
    val type: String? = null,
    val mediaType: String? = null,
    val year: Int? = null,
    val seriesId: String? = null,
    val seriesName: String? = null,
    val seasonId: String? = null,
    val seasonNumber: Int? = null,
    val episodeNumber: Int? = null,
    val container: String? = null,
    val primaryImageTag: String? = null,
    val sources: List<MediaSourceInfo> = emptyList(),
)

@Serializable
data class EmbyEpisodeSummary(
    val id: String,
    val name: String,
    val displayTitle: String,
    val seasonNumber: Int? = null,
    val episodeNumber: Int? = null,
    val container: String? = null,
    val size: Long? = null,
    val primarySourceId: String? = null,
)

class EmbyAuthException(message: String, val statusCode: Int? = null) : Exception(message)
class EmbyUpstreamException(message: String, val statusCode: Int? = null) : Exception(message)

class OpenedStream(
    val statusCode: Int,
    val contentType: String,
    val contentLength: Long?,
    val contentRange: String?,
    val etag: String?,
    val body: InputStream,
    private val response: Response,
) : Closeable {
    override fun close() {
        response.close()
    }
}

object EmbyIdentity {
    const val CLIENT = "EmbyMediaDownloader"
    const val DEVICE = "Download Server"
    const val VERSION = "2.0.0"

    fun authorizationHeader(deviceId: String, userId: String? = null): String {
        val userPart = userId?.takeIf { it.isNotBlank() }?.let { """UserId="$it", """ } ?: ""
        return """MediaBrowser ${userPart}Client="$CLIENT", Device="$DEVICE", DeviceId="$deviceId", Version="$VERSION""""
    }

    /** Stable per app user + server origin so reconnecting reuses the same Emby device entry. */
    fun deviceId(appUserId: String, baseUrl: String): String {
        val digest = MessageDigest.getInstance("SHA-256")
            .digest("$CLIENT|$appUserId|$baseUrl".encodeToByteArray())
        return digest.take(16).joinToString("") { "%02x".format(it) }
    }
}

class EmbyClient(
    private val clientFactory: (PinnedServer) -> OkHttpClient = { NetworkGuard.pinnedClient(it) },
    private val dnsResolver: (String) -> Array<InetAddress> = InetAddress::getAllByName,
) : Closeable {
    private val clients = ConcurrentHashMap<PinnedServer, OkHttpClient>()
    private val json = Json { ignoreUnknownKeys = true; isLenient = true }
    private val random = SecureRandom()

    fun clientFor(server: PinnedServer): OkHttpClient =
        clients.computeIfAbsent(server) { clientFactory(it) }

    fun connect(
        rawBaseUrl: String,
        username: String,
        password: String,
        appUserId: String,
        allowedHosts: Set<String> = emptySet(),
        allowInsecurePublicHttp: Boolean = false,
    ): EmbySession {
        val pinned = NetworkGuard.resolveAndPin(
            rawUrl = rawBaseUrl,
            allowedHosts = allowedHosts,
            allowInsecurePublicHttp = allowInsecurePublicHttp,
            resolver = dnsResolver,
        )
        val deviceId = EmbyIdentity.deviceId(appUserId, pinned.baseUrl)
        val bodyJson = buildJsonObject {
            put("Username", username)
            put("Pw", password)
        }.toString()

        val request = Request.Builder()
            .url("${pinned.baseUrl}/Users/AuthenticateByName")
            .header("X-Emby-Authorization", EmbyIdentity.authorizationHeader(deviceId))
            .header("Accept", "application/json")
            .post(bodyJson.toRequestBody(JSON_MEDIA_TYPE))
            .build()

        clientFor(pinned).newCall(request).execute().use { response ->
            when (response.code) {
                200 -> Unit
                401, 403 -> throw EmbyAuthException("Emby rejected the credentials", response.code)
                else -> throw EmbyUpstreamException("Emby sign-in failed (${response.code})", response.code)
            }
            val payload = parseJsonObject(response, MAX_JSON_BYTES)
            val token = payload.text("AccessToken")
                ?: throw EmbyAuthException("Emby returned no access token")
            val userObj = payload["User"] as? JsonObject
            val userId = userObj?.text("Id")
                ?: throw EmbyAuthException("Emby returned no user id")
            val userName = userObj.text("Name") ?: username
            val serverId = payload.text("ServerId") ?: ""
            return EmbySession(
                baseUrl = pinned.baseUrl,
                pinnedHost = pinned.host,
                pinnedAddress = pinned.pinnedAddress,
                accessToken = token,
                userId = userId,
                serverId = serverId,
                deviceId = deviceId,
                userName = userName,
            )
        }
    }

    /**
     * Fetches item details as the signed-in Emby user and enriches media sources with
     * PlaybackInfo (IsPlayback=false) so external sidecar subtitles and default stream indexes
     * are always visible even when the plain item endpoint omits them.
     */
    fun item(session: EmbySession, itemId: String, includePlaybackInfo: Boolean = true): EmbyItemDetail? {
        val cleanId = validateWireId(itemId)
        val itemJson = getJson(session, "/Users/${enc(session.userId)}/Items/${enc(cleanId)}")
            ?: return null
        val playbackSources = if (includePlaybackInfo) {
            runCatching { playbackInfoSources(session, cleanId) }.getOrDefault(emptyMap())
        } else {
            emptyMap()
        }
        return parseItemDetail(itemJson, playbackSources)
    }

    /** Lists playable episodes inside a Series or Season for batch downloading. */
    fun episodes(session: EmbySession, containerItemId: String): List<EmbyEpisodeSummary> {
        val parent = item(session, containerItemId, includePlaybackInfo = false) ?: return emptyList()
        val path = when (parent.type) {
            "Series" -> "/Shows/${enc(parent.id)}/Episodes?UserId=${enc(session.userId)}&Fields=MediaSources,Container"
            "Season" -> {
                val seriesId = parent.seriesId
                if (!seriesId.isNullOrBlank()) {
                    "/Shows/${enc(seriesId)}/Episodes?UserId=${enc(session.userId)}&SeasonId=${enc(parent.id)}&Fields=MediaSources,Container"
                } else {
                    "/Users/${enc(session.userId)}/Items?ParentId=${enc(parent.id)}&IncludeItemTypes=Episode,Movie,Video&Recursive=true&Fields=MediaSources,Container"
                }
            }
            else -> "/Users/${enc(session.userId)}/Items?ParentId=${enc(parent.id)}&IncludeItemTypes=Episode,Movie,Video&Recursive=true&Fields=MediaSources,Container"
        }
        val root = getJson(session, path) ?: return emptyList()
        return root.array("Items").mapNotNull { element ->
            val obj = element as? JsonObject ?: return@mapNotNull null
            val id = obj.text("Id") ?: return@mapNotNull null
            val mediaType = obj.text("MediaType")
            if (mediaType != null && mediaType != "Video") return@mapNotNull null
            val name = obj.text("Name") ?: "Untitled"
            val type = obj.text("Type")
            val seriesName = obj.text("SeriesName") ?: parent.seriesName ?: parent.name.takeIf { parent.type == "Series" }
            val seasonNum = obj.number("ParentIndexNumber")?.toInt()
            val epNum = obj.number("IndexNumber")?.toInt()
            val firstSource = obj.array("MediaSources").firstOrNull() as? JsonObject
            EmbyEpisodeSummary(
                id = id,
                name = name,
                displayTitle = FileNaming.formatTitle(name, type, seriesName, seasonNum, epNum, obj.number("ProductionYear")?.toInt()),
                seasonNumber = seasonNum,
                episodeNumber = epNum,
                container = firstSource?.text("Container") ?: obj.text("Container"),
                size = firstSource?.number("Size"),
                primarySourceId = firstSource?.text("Id"),
            )
        }
    }

    /**
     * Fetches one text subtitle stream using a 3-tier fallback:
     * 1. /Videos/{itemId}/{sourceId}/Subtitles/{index}/Stream.srt
     * 2. /Videos/{itemId}/{sourceId}/Subtitles/{index}/0/Stream.srt (Emby 4.8+)
     * 3. Sanitized server-relative DeliveryUrl from PlaybackInfo (credentials stripped).
     */
    fun fetchSubtitle(
        session: EmbySession,
        itemId: String,
        sourceId: String,
        track: SubtitleTrack,
        cleanSubRip: Boolean = true,
        stripFormattingTags: Boolean = false,
    ): ByteArray? {
        val cleanItem = validateWireId(itemId)
        val cleanSource = validateWireId(sourceId)
        val direct = "/Videos/${enc(cleanItem)}/${enc(cleanSource)}/Subtitles/${track.index}/Stream.srt"
        val withStart = "/Videos/${enc(cleanItem)}/${enc(cleanSource)}/Subtitles/${track.index}/0/Stream.srt"
        val safeDelivery = track.deliveryUrl?.let(::withoutToken)?.takeIf { url ->
            val route = url.substringBefore('?').lowercase(Locale.ROOT)
            (route.endsWith(".srt") || route.endsWith(".vtt")) && url != direct && url != withStart
        }

        val candidates = listOfNotNull(direct, withStart, safeDelivery)
        for (path in candidates) {
            val bytes = getBytes(session, path, MAX_SUBTITLE_BYTES) ?: continue
            if (!cleanSubRip) return bytes
            val cleaned = SubRipCleaner.clean(bytes.decodeToString(), stripFormattingTags = stripFormattingTags)
            if (cleaned.isNotEmpty()) return cleaned.encodeToByteArray()
            return bytes
        }
        return null
    }

    /** Best-effort compact poster/still JPEG fetch for sidecar artwork. */
    fun fetchArtwork(session: EmbySession, itemId: String, tag: String? = null, maxHeight: Int = 600): ByteArray? {
        val cleanItem = validateWireId(itemId)
        val tagParam = tag?.takeIf { it.isNotBlank() }?.let { "&tag=${enc(it)}" } ?: ""
        return getBytes(session, "/Items/${enc(cleanItem)}/Images/Primary?maxHeight=$maxHeight&quality=85$tagParam", MAX_IMAGE_BYTES)
    }

    /**
     * Opens the original file via Emby's static playback endpoint. Refuses redirects and
     * compressed responses; validates media MIME types and Content-Range bounds when resuming.
     */
    fun openOriginal(
        session: EmbySession,
        itemId: String,
        sourceId: String,
        range: String? = null,
        ifRange: String? = null,
    ): OpenedStream {
        val cleanItem = validateWireId(itemId)
        val cleanSource = validateWireId(sourceId)
        val playSessionId = ByteArray(16).also(random::nextBytes).joinToString("") { "%02x".format(it) }

        val url = "${session.baseUrl}/Videos/${enc(cleanItem)}/stream".toHttpUrl().newBuilder()
            .addQueryParameter("Static", "true")
            .addQueryParameter("MediaSourceId", cleanSource)
            .addQueryParameter("UserId", session.userId)
            .addQueryParameter("DeviceId", session.deviceId)
            .addQueryParameter("PlaySessionId", playSessionId)
            .build()

        val request = Request.Builder()
            .url(url)
            .header("X-Emby-Token", session.accessToken)
            .header("X-Emby-Authorization", EmbyIdentity.authorizationHeader(session.deviceId, session.userId))
            .header("Accept-Encoding", "identity")
            .apply {
                range?.let { header("Range", it) }
                ifRange?.let { header("If-Range", it) }
            }
            .get()
            .build()

        val response = clientFor(session.pinnedServer()).newCall(request).execute()
        try {
            when (response.code) {
                200, 206 -> Unit
                401 -> {
                    response.close()
                    throw EmbyAuthException("Emby session expired", 401)
                }
                403 -> {
                    response.close()
                    throw EmbyUpstreamException("Emby refused original-file streaming for this item", 403)
                }
                else -> {
                    val code = response.code
                    response.close()
                    throw EmbyUpstreamException("Emby did not return the original file ($code)", code)
                }
            }

            val encodings = response.headers.values("Content-Encoding")
            if (encodings.isNotEmpty() && encodings.any { !it.equals("identity", ignoreCase = true) }) {
                throw EmbyUpstreamException("Refused compressed media response", response.code)
            }

            val rawType = response.header("Content-Type")?.substringBefore(';')?.trim()?.lowercase(Locale.ROOT)
                ?: "application/octet-stream"
            if (!rawType.startsWith("video/") && !rawType.startsWith("audio/") && rawType != "application/octet-stream") {
                throw EmbyUpstreamException("Unexpected media content type: $rawType", response.code)
            }

            val length = response.header("Content-Length")?.toLongOrNull()
                ?: response.body.contentLength().takeIf { it >= 0L }

            return OpenedStream(
                statusCode = response.code,
                contentType = rawType,
                contentLength = length,
                contentRange = response.header("Content-Range"),
                etag = response.header("ETag"),
                body = response.body.byteStream(),
                response = response,
            )
        } catch (e: Exception) {
            response.close()
            throw e
        }
    }

    private fun playbackInfoSources(session: EmbySession, itemId: String): Map<String, JsonObject> {
        val url = "${session.baseUrl}/Items/${enc(itemId)}/PlaybackInfo".toHttpUrl().newBuilder()
            .addQueryParameter("UserId", session.userId)
            .addQueryParameter("IsPlayback", "false")
            .addQueryParameter("AutoOpenLiveStream", "false")
            .addQueryParameter("MaxStreamingBitrate", "200000000")
            .build()

        val request = Request.Builder()
            .url(url)
            .header("X-Emby-Token", session.accessToken)
            .header("X-Emby-Authorization", EmbyIdentity.authorizationHeader(session.deviceId, session.userId))
            .header("Accept", "application/json")
            .post(PLAYBACK_INFO_PROFILE.toRequestBody(JSON_MEDIA_TYPE))
            .build()

        clientFor(session.pinnedServer()).newCall(request).execute().use { response ->
            if (response.code != 200) return emptyMap()
            val root = parseJsonObject(response, MAX_JSON_BYTES)
            return root.array("MediaSources")
                .mapNotNull { it as? JsonObject }
                .mapNotNull { source -> source.text("Id")?.let { it to source } }
                .toMap()
        }
    }

    private fun getJson(session: EmbySession, relativePath: String): JsonObject? {
        val request = Request.Builder()
            .url("${session.baseUrl}$relativePath")
            .header("X-Emby-Token", session.accessToken)
            .header("X-Emby-Authorization", EmbyIdentity.authorizationHeader(session.deviceId, session.userId))
            .header("Accept", "application/json")
            .get()
            .build()

        clientFor(session.pinnedServer()).newCall(request).execute().use { response ->
            return when (response.code) {
                200 -> parseJsonObject(response, MAX_JSON_BYTES)
                404, 400 -> null
                401 -> throw EmbyAuthException("Emby session expired", 401)
                else -> throw EmbyUpstreamException("Emby lookup failed (${response.code})", response.code)
            }
        }
    }

    private fun getBytes(session: EmbySession, relativePath: String, maxBytes: Int): ByteArray? {
        val request = Request.Builder()
            .url("${session.baseUrl}$relativePath")
            .header("X-Emby-Token", session.accessToken)
            .header("X-Emby-Authorization", EmbyIdentity.authorizationHeader(session.deviceId, session.userId))
            .get()
            .build()

        return try {
            clientFor(session.pinnedServer()).newCall(request).execute().use { response ->
                if (response.code != 200) return null
                val bytes = response.body.byteStream().readNBytes(maxBytes + 1)
                bytes.takeIf { it.isNotEmpty() && it.size <= maxBytes }
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun parseJsonObject(response: Response, maxBytes: Int): JsonObject {
        val bytes = response.body.byteStream().readNBytes(maxBytes + 1)
        if (bytes.size > maxBytes) throw EmbyUpstreamException("Emby response exceeded size limit", response.code)
        val text = bytes.decodeToString()
        return if (text.isBlank()) JsonObject(emptyMap()) else json.parseToJsonElement(text).jsonObject
    }

    override fun close() {
        clients.values.forEach { client ->
            client.dispatcher.executorService.shutdown()
            client.connectionPool.evictAll()
        }
        clients.clear()
    }

    companion object {
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
        private const val MAX_JSON_BYTES = 8 * 1024 * 1024
        private const val MAX_SUBTITLE_BYTES = 8 * 1024 * 1024
        private const val MAX_IMAGE_BYTES = 4 * 1024 * 1024
        const val MAX_SUBTITLE_TRACKS = 64

        private val WIRE_ID = Regex("[A-Za-z0-9][A-Za-z0-9._:-]{0,127}")
        private val TEXT_SUBTITLES = setOf("srt", "subrip", "vtt", "webvtt", "ass", "ssa", "smi", "sami", "mov_text", "ttml", "txt")
        private val CREDENTIAL_PARAMETERS = setOf("api_key", "apikey", "x-emby-token", "accesstoken", "access_token", "token")

        private val ISO_639_ALIASES = mapOf(
            "arb" to "ara", "alb" to "sqi", "arm" to "hye", "baq" to "eus", "bur" to "mya",
            "chi" to "zho", "cze" to "ces", "dut" to "nld", "fre" to "fra", "geo" to "kat",
            "ger" to "deu", "gre" to "ell", "ice" to "isl", "mac" to "mkd", "mao" to "mri",
            "may" to "msa", "per" to "fas", "rum" to "ron", "slo" to "slk", "tib" to "bod",
            "wel" to "cym",
        )

        private val PLAYBACK_INFO_PROFILE: String = buildJsonObject {
            putJsonObject("DeviceProfile") {
                put("Name", EmbyIdentity.CLIENT)
                put("MaxStaticBitrate", 200_000_000)
                put("MaxStreamingBitrate", 200_000_000)
                putJsonArray("DirectPlayProfiles") {
                    add(buildJsonObject {
                        put("Container", "mp4,m4v,mov,mkv,webm,avi,ts,m2ts")
                        put("Type", "Video")
                    })
                }
                putJsonArray("SubtitleProfiles") {
                    listOf("srt", "subrip", "vtt", "ass", "ssa").forEach { format ->
                        add(buildJsonObject { put("Format", format); put("Method", "External") })
                    }
                }
            }
        }.toString()

        fun validateWireId(id: String): String {
            require(WIRE_ID.matches(id)) { "Invalid Emby identifier" }
            return id
        }

        fun strongValidator(etag: String?): String? =
            etag?.trim()?.takeIf { it.length in 3..256 && it.startsWith('"') && it.endsWith('"') }

        /** Strips every credential query parameter from a server-relative Emby URL; returns null otherwise. */
        fun withoutToken(url: String): String? {
            if (!url.startsWith("/") || url.startsWith("//")) return null
            val path = url.substringBefore('?')
            val query = url.substringAfter('?', "").split('&').filter { part ->
                part.isNotEmpty() && part.substringBefore('=').lowercase(Locale.ROOT) !in CREDENTIAL_PARAMETERS
            }
            return if (query.isEmpty()) path else "$path?${query.joinToString("&")}"
        }

        /** Normalizes ISO 639-1, 639-2/B, 639-2/T, and BCP-47 tags into a canonical 3-letter code. */
        fun canonicalLanguage(code: String?): String? {
            val short = code?.trim()?.lowercase(Locale.ROOT)
                ?.substringBefore('-')?.substringBefore('_')
                ?.takeIf { it.isNotEmpty() && it != "und" } ?: return null
            val mapped = ISO_639_ALIASES[short] ?: short
            val iso3 = runCatching { Locale.forLanguageTag(mapped).isO3Language }
                .getOrNull()?.lowercase(Locale.ROOT)?.takeIf { it.isNotBlank() && it != "und" }
            return iso3?.let { ISO_639_ALIASES[it] ?: it } ?: mapped
        }

        fun parseItemDetail(itemJson: JsonObject, playbackSources: Map<String, JsonObject> = emptyMap()): EmbyItemDetail {
            val id = itemJson.text("Id") ?: throw EmbyUpstreamException("Emby item missing Id")
            val name = itemJson.text("Name") ?: "Untitled"
            val type = itemJson.text("Type")
            val seriesName = itemJson.text("SeriesName")
            val seasonNum = itemJson.number("ParentIndexNumber")?.toInt()
            val episodeNum = itemJson.number("IndexNumber")?.toInt()
            val year = itemJson.number("ProductionYear")?.toInt()
            val images = itemJson["ImageTags"] as? JsonObject

            val itemSources = itemJson.array("MediaSources").mapNotNull { it as? JsonObject }
            val mergedOrder = LinkedHashMap<String, Pair<JsonObject?, JsonObject?>>()
            itemSources.forEach { src ->
                src.text("Id")?.let { sid -> mergedOrder[sid] = src to playbackSources[sid] }
            }
            playbackSources.forEach { (sid, pbSrc) ->
                if (sid !in mergedOrder) mergedOrder[sid] = null to pbSrc
            }

            val sources = mergedOrder.map { (sid, pair) ->
                val (itemSrc, pbSrc) = pair
                val primary = itemSrc ?: pbSrc!!
                val mergedSubtitles = mergeSubtitles(itemSrc, pbSrc)
                val pictureCount = maxOf(
                    itemSrc?.let(::pictureSubtitleCount) ?: 0,
                    pbSrc?.let(::pictureSubtitleCount) ?: 0,
                )
                MediaSourceInfo(
                    id = sid,
                    name = primary.text("Name") ?: pbSrc?.text("Name"),
                    container = primary.text("Container") ?: pbSrc?.text("Container"),
                    size = primary.number("Size") ?: pbSrc?.number("Size"),
                    mediaType = primary.text("MediaType") ?: pbSrc?.text("MediaType") ?: itemJson.text("MediaType"),
                    bitrate = primary.number("Bitrate") ?: pbSrc?.number("Bitrate"),
                    isInfiniteStream = primary.flag("IsInfiniteStream") || (pbSrc?.flag("IsInfiniteStream") == true),
                    subtitles = mergedSubtitles,
                    pictureSubtitleCount = pictureCount,
                )
            }

            return EmbyItemDetail(
                id = id,
                name = name,
                displayTitle = FileNaming.formatTitle(name, type, seriesName, seasonNum, episodeNum, year),
                type = type,
                mediaType = itemJson.text("MediaType"),
                year = year,
                seriesId = itemJson.text("SeriesId"),
                seriesName = seriesName,
                seasonId = itemJson.text("SeasonId"),
                seasonNumber = seasonNum,
                episodeNumber = episodeNum,
                container = sources.firstOrNull()?.container ?: itemJson.text("Container"),
                primaryImageTag = images?.text("Primary"),
                sources = sources,
            )
        }

        internal fun mergeSubtitles(itemSource: JsonObject?, playbackSource: JsonObject?): List<SubtitleTrack> {
            val fromItem = itemSource?.let(::subtitlesOf).orEmpty()
            val fromPlayback = playbackSource?.let(::subtitlesOf).orEmpty()
            val byIndex = LinkedHashMap<Int, SubtitleTrack>()
            fromItem.forEach { byIndex[it.index] = it }
            fromPlayback.forEach { pb ->
                val existing = byIndex[pb.index]
                byIndex[pb.index] = if (existing == null) pb else existing.copy(
                    deliveryUrl = pb.deliveryUrl ?: existing.deliveryUrl,
                    isDefault = existing.isDefault || pb.isDefault,
                    isForced = existing.isForced || pb.isForced,
                    isExternal = existing.isExternal || pb.isExternal,
                )
            }
            return byIndex.values.take(MAX_SUBTITLE_TRACKS)
        }

        internal fun subtitlesOf(source: JsonObject): List<SubtitleTrack> {
            val defaultIndex = source.number("DefaultSubtitleStreamIndex")?.toInt()?.takeIf { it >= 0 }
            data class RawTrack(val track: SubtitleTrack, val extraTitle: String?)
            val raw = source.array("MediaStreams").mapNotNull { element ->
                val stream = element as? JsonObject ?: return@mapNotNull null
                if (stream.text("Type") != "Subtitle") return@mapNotNull null
                val index = stream.number("Index")?.toInt() ?: return@mapNotNull null
                val codec = stream.text("Codec")?.lowercase(Locale.ROOT)
                val isText = (stream["IsTextSubtitleStream"] as? JsonPrimitive)?.booleanOrNull ?: (codec in TEXT_SUBTITLES)
                if (!isText) return@mapNotNull null

                val language = stream.text("Language")?.lowercase(Locale.ROOT)
                    ?.takeIf { it.matches(Regex("[a-z]{2,3}(-[a-z0-9]{2,8})?")) && it != "und" }
                val canonical = canonicalLanguage(language)
                val forced = stream.flag("IsForced")
                val external = stream.flag("IsExternal")
                val deliveryUrl = stream.text("DeliveryUrl")?.let(::withoutToken)
                val displayName = canonical?.let { Locale.forLanguageTag(it).getDisplayLanguage(Locale.ENGLISH).ifBlank { null } }
                    ?: language?.let { Locale.forLanguageTag(it).getDisplayLanguage(Locale.ENGLISH).ifBlank { null } }
                    ?: stream.text("DisplayTitle")?.take(40)
                    ?: "Subtitles ${index + 1}"
                val baseLabel = if (forced) "$displayName (forced)" else displayName
                val extraTitle = stream.text("Title")?.trim()?.take(28)?.takeIf {
                    it.isNotEmpty() && !it.equals(displayName, ignoreCase = true) && !it.equals(baseLabel, ignoreCase = true)
                }
                RawTrack(
                    track = SubtitleTrack(
                        index = index,
                        language = language,
                        canonicalLanguage = canonical,
                        label = baseLabel,
                        codec = codec,
                        isDefault = stream.flag("IsDefault") || index == defaultIndex,
                        isForced = forced,
                        isExternal = external,
                        deliveryUrl = deliveryUrl,
                    ),
                    extraTitle = extraTitle,
                )
            }.take(MAX_SUBTITLE_TRACKS)

            val counts = raw.groupingBy { it.track.label }.eachCount()
            return raw.map { entry ->
                if ((counts[entry.track.label] ?: 0) > 1 && entry.extraTitle != null) {
                    entry.track.copy(label = "${entry.track.label} - ${entry.extraTitle}")
                } else {
                    entry.track
                }
            }
        }

        internal fun pictureSubtitleCount(source: JsonObject): Int = source.array("MediaStreams").count { element ->
            val stream = element as? JsonObject ?: return@count false
            if (stream.text("Type") != "Subtitle") return@count false
            val codec = stream.text("Codec")?.lowercase(Locale.ROOT)
            !((stream["IsTextSubtitleStream"] as? JsonPrimitive)?.booleanOrNull ?: (codec in TEXT_SUBTITLES))
        }

        private fun enc(value: String): String = URLEncoder.encode(value, Charsets.UTF_8).replace("+", "%20")

        private fun JsonObject.text(key: String): String? =
            (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.content?.takeIf { it.isNotEmpty() }

        private fun JsonObject.number(key: String): Long? =
            (this[key] as? JsonPrimitive)?.takeIf { !it.isString }?.longOrNull

        private fun JsonObject.flag(key: String): Boolean =
            (this[key] as? JsonPrimitive)?.booleanOrNull == true

        private fun JsonObject.array(key: String): List<JsonElement> =
            (this[key] as? JsonArray).orEmpty()
    }
}
