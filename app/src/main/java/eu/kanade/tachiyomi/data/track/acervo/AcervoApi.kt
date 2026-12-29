package eu.kanade.tachiyomi.data.track.acervo

import eu.kanade.tachiyomi.data.database.models.Track
import eu.kanade.tachiyomi.data.track.acervo.dto.AcervoManga
import eu.kanade.tachiyomi.data.track.acervo.dto.AcervoProfile
import eu.kanade.tachiyomi.data.track.acervo.dto.AcervoSearch
import eu.kanade.tachiyomi.data.track.acervo.dto.AcervoSearchItem
import eu.kanade.tachiyomi.data.track.model.TrackSearch
import eu.kanade.tachiyomi.network.GET
import eu.kanade.tachiyomi.network.HttpException
import eu.kanade.tachiyomi.network.PUT
import eu.kanade.tachiyomi.network.awaitSuccess
import eu.kanade.tachiyomi.network.jsonMime
import eu.kanade.tachiyomi.network.parseAs
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.CacheControl
import okhttp3.Headers
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.RequestBody.Companion.toRequestBody
import tachiyomi.core.common.util.lang.withIOContext
import uy.kohesive.injekt.injectLazy
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset

class AcervoApi(
    private val trackId: Long,
    private val client: OkHttpClient,
    private val key: () -> String,
) {

    private val json: Json by injectLazy()

    suspend fun getProfile(key: String): AcervoProfile = withIOContext {
        with(json) {
            client.newCall(GET("$API_URL/me", headers(key), CacheControl.FORCE_NETWORK))
                .awaitSuccess()
                .parseAs<AcervoProfile>()
        }
    }

    suspend fun search(query: String): List<TrackSearch> = lookUp(query).results.map(::toTrackSearch)

    /** The Acervo id of the work called [title], or null when more than one could be it. */
    suspend fun findExact(title: String): Long? = lookUp(title).exact?.id

    private suspend fun lookUp(query: String): AcervoSearch = withIOContext {
        val url = "$API_URL/manga".toHttpUrl().newBuilder()
            .addQueryParameter("q", query)
            .build()
        with(json) {
            client.newCall(GET(url))
                .awaitSuccess()
                .parseAs<AcervoSearch>()
        }
    }

    private fun toTrackSearch(item: AcervoSearchItem) = TrackSearch.create(trackId).apply {
        remote_id = item.id
        title = item.title
        total_chapters = item.chaptersCount ?: 0
        cover_url = item.coverUrl.orEmpty()
        summary = item.synopsis.orEmpty()
        authors = item.authors
        start_date = item.publishedYear?.toString().orEmpty()
        tracking_url = SHELF_URL
    }

    /** The shelf entry, or null when the manga is not on the shelf yet. */
    suspend fun getManga(track: Track): AcervoManga? = withIOContext {
        try {
            with(json) {
                client.newCall(GET("$API_URL/manga/${track.remote_id}", headers(key()), CacheControl.FORCE_NETWORK))
                    .awaitSuccess()
                    .parseAs<AcervoManga>()
            }
        } catch (e: HttpException) {
            if (e.code == 404) null else throw e
        }
    }

    /** Saves the progress and returns the shelf entry. Acervo adds the manga to the shelf when it is new. */
    suspend fun saveManga(track: Track, author: String? = null): AcervoManga = withIOContext {
        val body = buildJsonObject {
            put("status", track.toAcervoStatus())
            put("chapters_read", track.last_chapter_read)
            put("rating", track.score.toInt())
            put("started_at", track.started_reading_date.toIsoDate())
            put("finished_at", track.finished_reading_date.toIsoDate())
            if (track.remote_id >= TITLE_ONLY_ID) {
                put("title", track.title)
                put("author", author)
            }
        }
        with(json) {
            client.newCall(
                PUT(
                    "$API_URL/manga/${track.remote_id}",
                    headers(key()),
                    body.toString().toRequestBody(jsonMime),
                    CacheControl.FORCE_NETWORK,
                ),
            )
                .awaitSuccess()
                .parseAs<AcervoManga>()
        }
    }

    private fun headers(key: String): Headers = Headers.headersOf("Authorization", "Bearer $key")

    companion object {
        private const val BASE_URL = "https://acervo-gilt.vercel.app"
        private const val API_URL = "$BASE_URL/api/app"
        const val SHELF_URL = "$BASE_URL/estante"

        /** From here on, the id stands for a title that no catalog has. */
        private const val TITLE_ONLY_ID = 2_000_000_000_000L
        private const val TITLE_ONLY_COUNT = 1_000_000_000_000UL

        /** Always the same id for the same title, so sending it again does not add a second volume. */
        internal fun titleOnlyId(title: String): Long {
            val hash = title.trim().lowercase().encodeToByteArray().fold(0xcbf29ce484222325UL) { hash, byte ->
                (hash xor byte.toUByte().toULong()) * 0x100000001b3UL
            }
            return TITLE_ONLY_ID + (hash % TITLE_ONLY_COUNT).toLong()
        }
    }
}

private fun Track.toAcervoStatus(): String = when (status) {
    Acervo.READING -> "reading"
    Acervo.COMPLETED -> "read"
    Acervo.ON_HOLD -> "paused"
    Acervo.DROPPED -> "abandoned"
    else -> "want_to_read"
}

private fun Long.toIsoDate(): String? =
    if (this > 0) Instant.ofEpochMilli(this).atZone(ZoneOffset.UTC).toLocalDate().toString() else null

private fun String?.toEpochMillis(): Long =
    this?.let { LocalDate.parse(it).atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli() } ?: 0

internal fun Track.copyFrom(remote: AcervoManga) {
    status = when (remote.status) {
        "reading" -> Acervo.READING
        "read" -> Acervo.COMPLETED
        "paused" -> Acervo.ON_HOLD
        "abandoned" -> Acervo.DROPPED
        else -> Acervo.PLAN_TO_READ
    }
    last_chapter_read = remote.chaptersRead
    total_chapters = remote.chaptersCount ?: total_chapters
    score = remote.rating?.toDouble() ?: 0.0
    started_reading_date = remote.startedAt.toEpochMillis()
    finished_reading_date = remote.finishedAt.toEpochMillis()
}

/** What was read in the app. Dates are 0 when unknown. */
data class LocalReading(val lastChapter: Double, val startedAt: Long, val lastReadAt: Long)

internal fun Track.addLocalReading(reading: LocalReading?) {
    if (reading == null) return
    if (status == Acervo.PLAN_TO_READ) status = Acervo.READING
    if (reading.lastChapter > last_chapter_read) last_chapter_read = reading.lastChapter
    if (started_reading_date == 0L) started_reading_date = reading.startedAt
    if (status != Acervo.COMPLETED && total_chapters > 0 && last_chapter_read >= total_chapters) {
        status = Acervo.COMPLETED
        if (finished_reading_date == 0L) finished_reading_date = reading.lastReadAt
    }
}
