package yomudoom.feature.characters

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class CharacterNameMatcherTest {

    private fun character(name: String, native: String? = null, vararg alt: String, role: String = "SUPPORTING") =
        WorkCharacter(
            anilistId = name.hashCode().toLong(),
            malId = null,
            name = name,
            nativeName = native,
            alternativeNames = alt.toList(),
            role = role,
            imageUrl = null,
        )

    private val cast = listOf(
        character("Monkey D. Luffy", "モンキー・D・ルフィ", "Straw Hat", role = "MAIN"),
        character("Roronoa Zoro", "ロロノア・ゾロ", "Pirate Hunter", role = "MAIN"),
        character("Nami", "ナミ", "Cat Burglar", role = "MAIN"),
        character("Monkey D. Garp", "モンキー・D・ガープ"),
        character("Namur"),
    )

    @Test
    fun `MAL and AniList name orders are the same name`() {
        assertTrue(CharacterNameMatcher.sameName("Luffy, Monkey D.", "Monkey D. Luffy"))
        assertTrue(!CharacterNameMatcher.sameName("Garp, Monkey D.", "Monkey D. Luffy"))
        assertTrue(CharacterNameMatcher.isSameCharacterName("Luffy Monkey", "Monkey D., Luffy"))
        assertTrue(!CharacterNameMatcher.isSameCharacterName("Garp Monkey", "Monkey D., Luffy"))
        assertTrue(!CharacterNameMatcher.isSameCharacterName("Nami", "Nami Swan"))
    }

    @Test
    fun `single word finds the right character`() {
        assertEquals(listOf("Roronoa Zoro"), CharacterNameMatcher.search("zoro", cast).map { it.name })
    }

    @Test
    fun `whole name beats a longer name with the same start`() {
        assertEquals(listOf("Nami"), CharacterNameMatcher.search("nami", cast).map { it.name })
        assertEquals(listOf("Nami", "Namur"), CharacterNameMatcher.search("nam", cast).map { it.name })
    }

    @Test
    fun `shared family name lists every match, main role first`() {
        assertEquals(
            listOf("Monkey D. Luffy", "Monkey D. Garp"),
            CharacterNameMatcher.search("monkey", cast).map { it.name },
        )
    }

    @Test
    fun `words from two different characters match nobody`() {
        assertTrue(CharacterNameMatcher.search("nami luffy", cast).isEmpty())
        assertTrue(CharacterNameMatcher.search("goku", cast).isEmpty())
    }

    @Test
    fun `accents, aliases and native script work`() {
        assertEquals("Monkey D. Luffy", CharacterNameMatcher.search("Lúffy", cast).first().name)
        assertEquals("Monkey D. Luffy", CharacterNameMatcher.search("straw hat", cast).first().name)
        assertEquals("Roronoa Zoro", CharacterNameMatcher.search("ゾロ", cast).first().name)
    }

    @Test
    fun `sanitizeDescription removes AniList spoilers and markup`() {
        val raw =
            "<b>Waitress</b> at [Anteiku](https://example.com).<br>" +
                "~!Major plot spoiler\nacross lines!~ __Ghoul__."
        val cleaned = CharacterImageRepository.sanitizeDescription(raw)
        assertEquals("Waitress at Anteiku.\n Ghoul.", cleaned)
        assertNull(CharacterImageRepository.sanitizeDescription("~!Only spoiler!~"))
        assertNull(CharacterImageRepository.sanitizeDescription("   "))
    }
}
