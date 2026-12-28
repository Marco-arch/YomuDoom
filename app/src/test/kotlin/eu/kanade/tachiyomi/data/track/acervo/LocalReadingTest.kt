package eu.kanade.tachiyomi.data.track.acervo

import eu.kanade.tachiyomi.data.database.models.Track
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class LocalReadingTest {

    private fun shelf(status: Long, chapter: Double = 0.0, total: Long = 0) = Track.create(1001L).apply {
        this.status = status
        last_chapter_read = chapter
        total_chapters = total
    }

    private val reading = LocalReading(lastChapter = 20.0, startedAt = 100, lastReadAt = 200)

    @Test
    fun `unread manga stays as planned`() {
        val track = shelf(Acervo.PLAN_TO_READ).apply { addLocalReading(null) }
        assertEquals(Acervo.PLAN_TO_READ, track.status)
    }

    @Test
    fun `started manga goes to reading with its chapter`() {
        val track = shelf(Acervo.PLAN_TO_READ).apply { addLocalReading(reading) }
        assertEquals(Acervo.READING, track.status)
        assertEquals(20.0, track.last_chapter_read)
        assertEquals(100L, track.started_reading_date)
    }

    @Test
    fun `shelf ahead of the app is kept`() {
        val track = shelf(Acervo.ON_HOLD, chapter = 50.0, total = 80).apply {
            started_reading_date = 5
            addLocalReading(reading)
        }
        assertEquals(Acervo.ON_HOLD, track.status)
        assertEquals(50.0, track.last_chapter_read)
        assertEquals(5L, track.started_reading_date)
    }

    @Test
    fun `last chapter finishes the manga`() {
        val track = shelf(Acervo.READING, total = 20).apply { addLocalReading(reading) }
        assertEquals(Acervo.COMPLETED, track.status)
        assertEquals(200L, track.finished_reading_date)
    }
}
