package eu.kanade.tachiyomi.data.track.acervo.dto

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
data class AcervoProfile(
    val name: String,
)

@Serializable
data class AcervoSearch(
    val results: List<AcervoSearchItem>,
    /** The work itself, when the name leaves no doubt. */
    val exact: AcervoSearchItem? = null,
)

@Serializable
data class AcervoSearchItem(
    val id: Long,
    val title: String,
    val authors: List<String> = emptyList(),
    val synopsis: String? = null,
    @SerialName("cover_url")
    val coverUrl: String? = null,
    @SerialName("chapters_count")
    val chaptersCount: Long? = null,
    @SerialName("published_year")
    val publishedYear: Int? = null,
)

@Serializable
data class AcervoManga(
    val title: String,
    val status: String,
    @SerialName("chapters_read")
    val chaptersRead: Double = 0.0,
    @SerialName("chapters_count")
    val chaptersCount: Long? = null,
    val rating: Int? = null,
    @SerialName("started_at")
    val startedAt: String? = null,
    @SerialName("finished_at")
    val finishedAt: String? = null,
)
