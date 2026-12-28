package yomudoom.feature.characters

/**
 * A work (manga/manhwa/webtoon) as known by AniList / MyAnimeList.
 *
 * [confirmed] is true when the work came from the user's own tracker binding, so it is
 * guaranteed to be the work being read. Otherwise it came from a strict title match.
 */
data class CharacterWork(
    val anilistId: Long?,
    val malId: Long?,
    val title: String,
    val altTitles: List<String>,
    val coverUrl: String?,
    val format: String?,
    val confirmed: Boolean,
    /** How many AniList users have it; 0 when unknown. */
    val popularity: Long = 0,
)

/** A character that belongs to one specific [CharacterWork]. */
data class WorkCharacter(
    val anilistId: Long?,
    val malId: Long?,
    val name: String,
    val nativeName: String?,
    val alternativeNames: List<String>,
    val role: String?,
    val imageUrl: String?,
    val description: String? = null,
) {
    val allNames: List<String>
        get() = (listOf(name) + listOfNotNull(nativeName) + alternativeNames).filter { it.isNotBlank() }
}

/**
 * [primary] is the character's main portrait, usually its look when it first appears.
 * Other images may show later arcs, so the UI hides them until the user reveals them.
 */
data class CharacterImage(
    val url: String,
    val source: String,
    val primary: Boolean = false,
)
