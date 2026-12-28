package yomudoom.feature.characters

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

class ExactWorkTest {

    private fun work(
        id: Long,
        title: String,
        vararg alt: String,
        format: String = "MANGA",
        confirmed: Boolean = false,
        popularity: Long = 0,
    ) = CharacterWork(id, null, title, alt.toList(), null, format, confirmed, popularity)

    private fun pick(title: String, vararg works: CharacterWork) =
        CharacterImageRepository.pickExactWork(CharacterImageRepository.fullTitles(title), works.toList())?.anilistId

    @Test
    fun `accepts same title ignoring case accents and scan tags`() {
        assertEquals(1L, pick("Pokémon: Adventures [PT-BR]", work(1, "POKEMON Adventures")))
        assertEquals(1L, pick("As Aventuras de Greed (Overgeared)", work(1, "Overgeared")))
        assertEquals(1L, pick("進撃の巨人", work(1, "Attack on Titan", "進撃の巨人")))
    }

    @Test
    fun `refuses titles that only start the same`() {
        assertNull(pick("Naruto", work(1, "Naruto: Sasuke's Story")))
        assertNull(pick("Naruto: Sasuke's Story", work(1, "Naruto")))
    }

    @Test
    fun `same title only passes when one work is far better known`() {
        assertNull(pick("Monster", work(1, "Monster"), work(2, "Monster")))
        assertNull(pick("Monster", work(1, "Monster", popularity = 900), work(2, "Monster", popularity = 100)))
        assertEquals(
            1L,
            pick("Monster", work(2, "Monster", popularity = 455), work(1, "Monster", popularity = 110_666)),
        )
        assertEquals(1L, pick("Monster", work(1, "Monster"), work(2, "Monster", format = "NOVEL")))
    }

    @Test
    fun `a confirmed work does not need the title`() {
        assertEquals(1L, pick("Any scan title", work(1, "Real title", confirmed = true)))
    }
}
