package yomudoom.feature.characters

import java.text.Normalizer

/**
 * Matches a typed name against the character list of ONE work.
 *
 * The search never leaves that list, so a result can only be a character of the work
 * being read. Matching is strict on purpose: every typed word must be the start of a word
 * of one of the character's names ("luf" finds "Monkey D. Luffy", "zoro" finds
 * "Roronoa Zoro", "nami luffy" finds nothing).
 */
object CharacterNameMatcher {

    private val diacritics = "\\p{Mn}+".toRegex()
    private val separators = "[\\s,._\\-·・'\"()]+".toRegex()

    fun normalize(text: String): String =
        Normalizer.normalize(text, Normalizer.Form.NFD)
            .replace(diacritics, "")
            .lowercase()
            .trim()

    fun tokens(text: String): List<String> =
        normalize(text).split(separators).filter { it.isNotBlank() }

    /** Same name regardless of word order and punctuation ("Luffy, Monkey D." == "Monkey D. Luffy"). */
    fun sameName(a: String, b: String): Boolean {
        val ta = tokens(a)
        val tb = tokens(b)
        return ta.isNotEmpty() && ta.sorted() == tb.sorted()
    }

    /**
     * Used to join the AniList and MyAnimeList entries of a character of the same work.
     * Same words, or one name contains every word (at least two) of the other:
     * AniList "Luffy Monkey" and MAL "Monkey D., Luffy" are the same character.
     */
    fun isSameCharacterName(a: String, b: String): Boolean {
        if (sameName(a, b)) return true
        val ta = tokens(a).toSet()
        val tb = tokens(b).toSet()
        val (small, big) = if (ta.size <= tb.size) ta to tb else tb to ta
        return small.size >= 2 && big.containsAll(small)
    }

    /** 0 means no match. Higher is better. */
    fun score(query: String, name: String): Int {
        val q = normalize(query).replace(separators, " ").trim()
        val n = normalize(name).replace(separators, " ").trim()
        if (q.isEmpty() || n.isEmpty()) return 0

        // Names without spaces (Japanese, Korean, Chinese): substring match on the native script.
        if (!q.contains(' ') && !n.contains(' ') && q.any { it.code > 0x2E80 }) {
            return when {
                q == n -> 100
                n.contains(q) -> 70
                else -> 0
            }
        }

        val queryTokens = tokens(query)
        val nameTokens = tokens(name)
        if (sameName(query, name)) return 100

        val used = BooleanArray(nameTokens.size)
        var exactWords = 0
        for (qt in queryTokens) {
            val exact = nameTokens.indices.firstOrNull { !used[it] && nameTokens[it] == qt }
            val index = exact ?: nameTokens.indices.firstOrNull { !used[it] && nameTokens[it].startsWith(qt) }
                ?: return 0
            if (exact != null) exactWords++
            used[index] = true
        }
        // Every typed word is a whole word of the name: strong. Only prefixes: weaker.
        return if (exactWords == queryTokens.size) 90 else 60 + 20 * exactWords / queryTokens.size
    }

    fun score(query: String, character: WorkCharacter): Int =
        character.allNames.maxOfOrNull { score(query, it) } ?: 0

    fun search(query: String, characters: List<WorkCharacter>): List<WorkCharacter> =
        characters
            .map { it to score(query, it) }
            .filter { it.second > 0 }
            .sortedWith(
                compareByDescending<Pair<WorkCharacter, Int>> { it.second }
                    .thenBy { if (it.first.role.equals("MAIN", ignoreCase = true)) 0 else 1 },
            )
            .map { it.first }
}
