package yomudoom.feature.characters

import eu.kanade.tachiyomi.data.track.TrackerManager
import eu.kanade.tachiyomi.network.NetworkHelper
import eu.kanade.tachiyomi.util.OnlineCoverFetcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import logcat.LogPriority
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import tachiyomi.core.common.util.system.logcat
import tachiyomi.domain.track.interactor.GetTracks
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/**
 * Finds images of one character of one work.
 *
 * How it keeps results to the right character of the right work:
 * 1. The work is taken from the manga's AniList / MyAnimeList tracker binding when there is one.
 *    Otherwise it must match the title strictly, and the user can see and change it.
 * 2. The typed name is only searched inside that work's own character list
 *    (AniList + MyAnimeList via Jikan), never in a global search.
 * 3. Images come only from that character's own entry: its AniList portrait and its
 *    MyAnimeList picture gallery. No keyword image search is used, so no other
 *    character or work can show up.
 */
class CharacterImageRepository(
    private val getTracks: GetTracks = Injekt.get(),
    networkHelper: NetworkHelper = Injekt.get(),
) {

    private val json = Json { ignoreUnknownKeys = true }

    private val client: OkHttpClient = networkHelper.client.newBuilder()
        .connectTimeout(8, TimeUnit.SECONDS)
        .readTimeout(12, TimeUnit.SECONDS)
        .callTimeout(20, TimeUnit.SECONDS)
        .build()

    private val workCache = ConcurrentHashMap<Long, List<CharacterWork>>()

    /** Works that the manga being read can be, best first. */
    suspend fun resolveWorks(mangaId: Long, title: String): List<CharacterWork> = withContext(Dispatchers.IO) {
        if (mangaId > 0) {
            workCache[mangaId]?.let { return@withContext it }
        }
        val tracks = getTracks.await(mangaId)
        val anilistId = tracks.firstOrNull { it.trackerId == TrackerManager.ANILIST && it.remoteId > 0 }?.remoteId
        val malId = tracks.firstOrNull { it.trackerId == MY_ANIME_LIST && it.remoteId > 0 }?.remoteId

        val tracked = when {
            anilistId != null -> fetchAniListWork(id = anilistId, idMal = null)
            malId != null -> fetchAniListWork(id = null, idMal = malId)
                ?: CharacterWork(null, malId, title, emptyList(), null, null, confirmed = true)
            else -> null
        }
        val result = if (tracked != null) {
            listOf(tracked.copy(confirmed = true))
        } else {
            searchWorks(title)
        }
        if (mangaId > 0 && result.isNotEmpty()) {
            workCache[mangaId] = result
        }
        result
    }

    /** Title search used when the manga has no tracker binding, or when the user searches by hand. */
    suspend fun searchWorks(title: String): List<CharacterWork> = withContext(Dispatchers.IO) {
        val found = mutableListOf<CharacterWork>()
        for (query in titleQueries(title).take(3)) {
            found += searchAniListWorks(query)
            if (found.any { workScore(title, it) >= STRICT_TITLE_SCORE }) break
        }
        found.distinctBy { it.anilistId }
            .map { it to workScore(title, it) }
            .filter { it.second >= LOOSE_TITLE_SCORE }
            .sortedByDescending { it.second }
            .map { it.first }
    }

    fun isStrictMatch(title: String, work: CharacterWork): Boolean =
        work.confirmed || workScore(title, work) >= STRICT_TITLE_SCORE

    private val characterCache = ConcurrentHashMap<String, List<WorkCharacter>>()

    /** The full character list of [work], from AniList and MyAnimeList, merged. */
    suspend fun charactersOf(
        work: CharacterWork,
        onPartial: suspend (List<WorkCharacter>) -> Unit = {},
    ): List<WorkCharacter> = withContext(Dispatchers.IO) {
        val key = "${work.anilistId}:${work.malId}"
        characterCache[key]?.let { return@withContext it }

        val (anilist, mal) = coroutineScope {
            val malDeferred = async { work.malId?.let { fetchJikanCharacters(it) }.orEmpty() }
            val anilistList = work.anilistId?.let { mediaId ->
                fetchAniListCharacters(mediaId) { partial ->
                    if (partial.isNotEmpty()) onPartial(partial)
                }
            }.orEmpty()
            anilistList to malDeferred.await()
        }

        val merged = anilist.toMutableList()
        for (malChar in mal) {
            val index = merged.indexOfFirst { aniChar ->
                aniChar.malId == null &&
                    aniChar.allNames.any { CharacterNameMatcher.isSameCharacterName(it, malChar.name) }
            }
            if (index >= 0) {
                val aniChar = merged[index]
                merged[index] = aniChar.copy(
                    malId = malChar.malId,
                    // MAL spells some names differently ("Monkey D., Luffy" vs "Luffy Monkey").
                    alternativeNames = (aniChar.alternativeNames + malChar.name).distinct(),
                    imageUrl = aniChar.imageUrl ?: malChar.imageUrl,
                )
            } else {
                merged += malChar
            }
        }
        if (merged.isNotEmpty()) characterCache[key] = merged
        merged
    }

    /** Images of [character] only, taken from its own AniList and MyAnimeList entries. */
    suspend fun imagesOf(character: WorkCharacter): List<CharacterImage> = withContext(Dispatchers.IO) {
        val images = mutableListOf<CharacterImage>()
        character.imageUrl?.takeUnless(::isPlaceholder)?.let {
            val source = if (character.anilistId != null) "AniList" else "MyAnimeList"
            images += CharacterImage(it, source, primary = true)
        }
        character.malId?.let { images += fetchJikanPictures(it) }
        images.distinctBy { it.url }
    }

    // ---------------------------------------------------------------- AniList

    private fun fetchAniListWork(id: Long?, idMal: Long?): CharacterWork? {
        val query = """
            query (${'$'}id: Int, ${'$'}idMal: Int) {
              Media(id: ${'$'}id, idMal: ${'$'}idMal, type: MANGA) { $MEDIA_FIELDS }
            }
        """.trimIndent()
        val data = aniList(
            query,
            buildJsonObject {
                if (id != null) put("id", id)
                if (idMal != null) put("idMal", idMal)
            },
        ) ?: return null
        return data.obj("Media")?.let(::parseWork)
    }

    private fun searchAniListWorks(search: String): List<CharacterWork> {
        val query = """
            query (${'$'}search: String) {
              Page(page: 1, perPage: 10) {
                media(search: ${'$'}search, type: MANGA) { $MEDIA_FIELDS }
              }
            }
        """.trimIndent()
        val data = aniList(query, buildJsonObject { put("search", search) }) ?: return emptyList()
        return data.obj("Page")?.arr("media").orEmpty().mapNotNull { (it as? JsonObject)?.let(::parseWork) }
    }

    private fun parseWork(media: JsonObject): CharacterWork? {
        val id = media.long("id") ?: return null
        val titles = media.obj("title")
        val english = titles?.str("english")
        val romaji = titles?.str("romaji")
        val native = titles?.str("native")
        val synonyms = media.arr("synonyms").orEmpty().mapNotNull { it.jsonPrimitive.contentOrNull }
        return CharacterWork(
            anilistId = id,
            malId = media.long("idMal"),
            title = english ?: romaji ?: native ?: return null,
            altTitles = (listOfNotNull(romaji, english, native) + synonyms).distinct(),
            coverUrl = media.obj("coverImage")?.str("large"),
            format = media.str("format"),
            confirmed = false,
        )
    }

    private suspend fun fetchAniListCharacters(
        mediaId: Long,
        onFirstPage: suspend (List<WorkCharacter>) -> Unit = {},
    ): List<WorkCharacter> {
        val query = """
            query (${'$'}id: Int, ${'$'}page: Int) {
              Media(id: ${'$'}id) {
                characters(page: ${'$'}page, perPage: 25, sort: [ROLE, RELEVANCE, ID]) {
                  pageInfo { hasNextPage }
                  edges {
                    role
                    node { id name { full native alternative } image { large } }
                  }
                }
              }
            }
        """.trimIndent()

        fun parsePage(page: Int): Pair<List<WorkCharacter>, Boolean> {
            val connection = aniList(
                query,
                buildJsonObject {
                    put("id", mediaId)
                    put("page", page)
                },
            )?.obj("Media")?.obj("characters") ?: return emptyList<WorkCharacter>() to false

            val list = connection.arr("edges").orEmpty().mapNotNull { edge ->
                val edgeObj = edge as? JsonObject ?: return@mapNotNull null
                val node = edgeObj.obj("node") ?: return@mapNotNull null
                val name = node.obj("name")
                val full = name?.str("full") ?: return@mapNotNull null
                WorkCharacter(
                    anilistId = node.long("id"),
                    malId = null,
                    name = full,
                    nativeName = name.str("native"),
                    alternativeNames = name.arr("alternative").orEmpty()
                        .mapNotNull { it.jsonPrimitive.contentOrNull }
                        .filter { it.isNotBlank() },
                    role = edgeObj.str("role"),
                    imageUrl = node.obj("image")?.str("large")?.takeUnless(::isPlaceholder),
                )
            }
            val hasNext = connection.obj("pageInfo")?.bool("hasNextPage") == true
            return list to hasNext
        }

        val (firstPage, hasNext) = parsePage(1)
        if (firstPage.isEmpty()) return emptyList()
        onFirstPage(firstPage)

        if (!hasNext) return firstPage.distinctBy { it.anilistId }

        val rest = coroutineScope {
            (2..MAX_ANILIST_CHARACTER_PAGES).map { page ->
                async { parsePage(page).first }
            }.flatMap { it.await() }
        }
        return (firstPage + rest).distinctBy { it.anilistId }
    }

    private fun aniList(query: String, variables: JsonObject): JsonObject? {
        val payload = buildJsonObject {
            put("query", query)
            put("variables", variables)
        }.toString()
        val request = Request.Builder()
            .url("https://graphql.anilist.co")
            .header("User-Agent", USER_AGENT)
            .header("Accept", "application/json")
            .post(payload.toRequestBody("application/json".toMediaType()))
            .build()
        return try {
            client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) return null
                json.parseToJsonElement(response.body.string()).jsonObject.obj("data")
            }
        } catch (e: Exception) {
            logcat(LogPriority.WARN, e) { "AniList request failed" }
            null
        }
    }

    // ---------------------------------------------------------- Jikan (MAL)

    private fun fetchJikanCharacters(malMangaId: Long): List<WorkCharacter> {
        val root = jikan("manga/$malMangaId/characters") ?: return emptyList()
        return root.arr("data").orEmpty().mapNotNull { entry ->
            val entryObj = entry as? JsonObject ?: return@mapNotNull null
            val character = entryObj.obj("character") ?: return@mapNotNull null
            val malId = character.long("mal_id") ?: return@mapNotNull null
            val name = character.str("name") ?: return@mapNotNull null
            WorkCharacter(
                anilistId = null,
                malId = malId,
                name = name,
                nativeName = null,
                alternativeNames = emptyList(),
                role = entryObj.str("role")?.uppercase(),
                imageUrl = jikanImage(character)?.takeUnless(::isPlaceholder),
            )
        }
    }

    private fun fetchJikanPictures(malCharacterId: Long): List<CharacterImage> {
        val root = jikan("characters/$malCharacterId/pictures") ?: return emptyList()
        return root.arr("data").orEmpty().mapNotNull { picture ->
            val obj = picture as? JsonObject ?: return@mapNotNull null
            val url = jikanImage(obj, preferLarge = true) ?: obj.str("large_image_url") ?: obj.str("image_url")
            url?.takeUnless(::isPlaceholder)?.let { CharacterImage(it, "MyAnimeList") }
        }
    }

    private fun jikanImage(obj: JsonObject, preferLarge: Boolean = false): String? {
        val images = obj.obj("images")
        val jpg = images?.obj("jpg") ?: obj.obj("jpg")
        val webp = images?.obj("webp") ?: obj.obj("webp")
        val large = jpg?.str("large_image_url") ?: webp?.str("large_image_url")
        val normal = jpg?.str("image_url") ?: webp?.str("image_url")
        return if (preferLarge) large ?: normal else normal ?: large
    }

    private fun jikan(path: String): JsonObject? {
        val request = Request.Builder()
            .url("https://api.jikan.moe/v4/$path")
            .header("User-Agent", USER_AGENT)
            .header("Accept", "application/json")
            .build()
        repeat(2) { attempt ->
            try {
                client.newCall(request).execute().use { response ->
                    // Jikan allows ~3 requests per second; wait and retry once when rate limited.
                    if (response.code == 429 && attempt == 0) {
                        Thread.sleep(1_200)
                        return@repeat
                    }
                    if (!response.isSuccessful) return null
                    return json.parseToJsonElement(response.body.string()).jsonObject
                }
            } catch (e: Exception) {
                logcat(LogPriority.WARN, e) { "Jikan request failed" }
                return null
            }
        }
        return null
    }

    // ---------------------------------------------------------------- helpers

    private fun workScore(title: String, work: CharacterWork): Int =
        (listOf(work.title) + work.altTitles).maxOfOrNull { OnlineCoverFetcher.scoreTitleMatch(title, it) } ?: 0

    private fun titleQueries(title: String): List<String> {
        val clean = title.replace(Regex("\\[.*?]|\\(.*?\\)"), "").replace(Regex("\\s+"), " ").trim()
        return listOf(
            clean,
            clean.substringBefore(" - ").trim(),
            clean.substringBefore(":").trim(),
            title.trim(),
        ).filter { it.length >= 2 }.distinct()
    }

    private fun isPlaceholder(url: String): Boolean =
        url.contains("/default.jpg") || url.contains("default.png") || url.contains("questionmark")

    private fun JsonObject.obj(key: String): JsonObject? = this[key] as? JsonObject
    private fun JsonObject.arr(key: String): JsonArray? = this[key] as? JsonArray
    private fun JsonObject.str(key: String): String? =
        this[key].primitiveContent()?.takeIf { it.isNotBlank() }
    private fun JsonObject.long(key: String): Long? =
        (this[key]?.takeUnless { it is JsonNull } as? JsonPrimitive)?.longOrNull
    private fun JsonObject.bool(key: String): Boolean? = this[key].primitiveContent()?.toBooleanStrictOrNull()
    private fun JsonElement?.primitiveContent(): String? =
        (this?.takeUnless { it is JsonNull } as? JsonPrimitive)?.contentOrNull

    companion object {
        private const val MY_ANIME_LIST = 1L
        private const val MAX_ANILIST_CHARACTER_PAGES = 8
        private const val STRICT_TITLE_SCORE = 85
        private const val LOOSE_TITLE_SCORE = 50
        private const val USER_AGENT = "YomuDoom/1.0 (https://github.com/Marco-arch/YomuDoom)"
        private const val MEDIA_FIELDS =
            "id idMal format title { romaji english native } synonyms coverImage { large }"
    }
}
