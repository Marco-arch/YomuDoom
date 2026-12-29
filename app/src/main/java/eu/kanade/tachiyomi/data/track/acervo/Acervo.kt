package eu.kanade.tachiyomi.data.track.acervo

import android.app.Application
import dev.icerock.moko.resources.StringResource
import eu.kanade.tachiyomi.R
import eu.kanade.tachiyomi.data.database.models.Track
import eu.kanade.tachiyomi.data.track.BaseTracker
import eu.kanade.tachiyomi.data.track.model.TrackSearch
import eu.kanade.tachiyomi.network.HttpException
import tachiyomi.core.common.i18n.stringResource
import tachiyomi.i18n.MR
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import tachiyomi.domain.track.model.Track as DomainTrack

/**
 * Acervo, a personal bookshelf. The user connects it with a code created in their Acervo profile.
 * It is not a [eu.kanade.tachiyomi.data.track.DeletableTracker] on purpose: the shelf entry also
 * holds covers, notes and reviews that must outlive the tracking.
 */
class Acervo(id: Long) : BaseTracker(id, "Acervo") {

    companion object {
        const val READING = 1L
        const val COMPLETED = 2L
        const val ON_HOLD = 3L
        const val DROPPED = 4L
        const val PLAN_TO_READ = 5L

        private val SCORE_LIST = listOf("-") + (1..5).map(Int::toString)
    }

    private val api by lazy { AcervoApi(id, client, ::getPassword) }

    override val supportsReadingDates: Boolean = true

    override fun getLogo(): Int = R.drawable.brand_acervo

    override fun getStatusList(): List<Long> = listOf(READING, COMPLETED, ON_HOLD, DROPPED, PLAN_TO_READ)

    override fun getStatus(status: Long): StringResource? = when (status) {
        READING -> MR.strings.reading
        COMPLETED -> MR.strings.completed
        ON_HOLD -> MR.strings.on_hold
        DROPPED -> MR.strings.dropped
        PLAN_TO_READ -> MR.strings.plan_to_read
        else -> null
    }

    override fun getReadingStatus(): Long = READING

    override fun getRereadingStatus(): Long = -1

    override fun getCompletionStatus(): Long = COMPLETED

    override fun getScoreList(): List<String> = SCORE_LIST

    override fun get10PointScore(track: DomainTrack): Double = track.score * 2

    override fun displayScore(track: DomainTrack): String =
        if (track.score > 0) track.score.toInt().toString() else "-"

    override suspend fun update(track: Track, didReadChapter: Boolean): Track {
        if (track.status != COMPLETED && didReadChapter) {
            if (track.total_chapters > 0 && track.last_chapter_read.toLong() == track.total_chapters) {
                track.status = COMPLETED
                track.finished_reading_date = System.currentTimeMillis()
            } else {
                track.status = READING
                if (track.last_chapter_read == 1.0) {
                    track.started_reading_date = System.currentTimeMillis()
                }
            }
        }
        api.saveManga(track)
        return track
    }

    override suspend fun bind(track: Track, hasReadChapters: Boolean): Track {
        val remote = api.getManga(track)
        if (remote != null) {
            track.copyFrom(remote)
            if (track.status == PLAN_TO_READ && hasReadChapters) track.status = READING
        } else {
            track.status = if (hasReadChapters) READING else PLAN_TO_READ
            track.score = 0.0
        }
        return update(track)
    }

    override suspend fun search(query: String): List<TrackSearch> = api.search(query)

    suspend fun findExact(title: String): Long? = api.findExact(title)

    override suspend fun refresh(track: Track): Track {
        track.copyFrom(api.getManga(track) ?: throw Exception("Could not find manga"))
        return track
    }

    /**
     * Puts [track] on the shelf with what was read in the app. What the shelf already has is kept:
     * the chapter only moves forward, and score, dates and pauses stay as they are.
     */
    suspend fun export(track: Track, reading: LocalReading?, author: String? = null): Track {
        api.getManga(track)?.let(track::copyFrom) ?: run { track.status = PLAN_TO_READ }
        track.addLocalReading(reading)
        val sentStatus = track.status
        track.copyFrom(api.saveManga(track, author))
        // A new manga only gets its chapter count now, so only now it can turn out to be finished.
        track.addLocalReading(reading)
        if (track.status != sentStatus) track.copyFrom(api.saveManga(track))
        return track
    }

    override suspend fun login(username: String, password: String) {
        val key = password.trim()
        val profile = try {
            api.getProfile(key)
        } catch (e: HttpException) {
            if (e.code != 401) throw e
            throw Exception(Injekt.get<Application>().stringResource(MR.strings.acervo_invalid_code))
        }
        saveDisplayUsername(profile.name)
        saveCredentials("acervo", key)
    }
}
