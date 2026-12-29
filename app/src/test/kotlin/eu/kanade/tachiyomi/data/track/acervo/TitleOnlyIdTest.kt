package eu.kanade.tachiyomi.data.track.acervo

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class TitleOnlyIdTest {

    @Test
    fun `the same title always gets the same id`() {
        assertEquals(AcervoApi.titleOnlyId("As Aventuras de Greed"), AcervoApi.titleOnlyId(" as aventuras de greed "))
        assertNotEquals(AcervoApi.titleOnlyId("As Aventuras de Greed"), AcervoApi.titleOnlyId("Overgeared"))
    }

    @Test
    fun `ids stay in the range Acervo reserves for them`() {
        val ids = (1..2000).map { AcervoApi.titleOnlyId("Obra $it") }
        assertTrue(ids.all { it in 2_000_000_000_000 until 3_000_000_000_000 })
        assertEquals(ids.size, ids.toSet().size)
    }
}
