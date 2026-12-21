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
) {
    val allNames: List<String>
        get() = (listOf(name) + listOfNotNull(nativeName) + alternativeNames).filter { it.isNotBlank() }
}

data class CharacterImage(
    val url: String,
    val source: String,
)
