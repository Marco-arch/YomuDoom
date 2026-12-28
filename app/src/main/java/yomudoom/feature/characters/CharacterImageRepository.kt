package yomudoom.feature.characters

import eu.kanade.tachiyomi.data.track.TrackerManager
import eu.kanade.tachiyomi.network.NetworkHelper
import eu.kanade.tachiyomi.util.OnlineCoverFetcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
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
import tachiyomi.core.common.preference.PreferenceStore
import tachiyomi.core.common.util.system.logcat
import tachiyomi.domain.manga.interactor.GetManga
import tachiyomi.domain.track.interactor.GetTracks
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.io.IOException
import java.net.URLEncoder
import java.text.Normalizer
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import kotlin.time.Duration.Companion.seconds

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
    private val getManga: GetManga = Injekt.get(),
    private val preferenceStore: PreferenceStore = Injekt.get(),
    networkHelper: NetworkHelper = Injekt.get(),
    /**
     * For long unattended jobs: waits when AniList limits the requests, throws when it does not answer
     * (so "no answer" is never taken as "no such work") and does not lend titles to guessed works.
     */
    private val unattended: Boolean = false,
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
        val tracks = if (mangaId > 0) getTracks.await(mangaId) else emptyList()
        val anilistId = tracks.firstOrNull { it.trackerId == TrackerManager.ANILIST && it.remoteId > 0 }?.remoteId
        val malId = tracks.firstOrNull { it.trackerId == MY_ANIME_LIST && it.remoteId > 0 }?.remoteId

        val tracked = when {
            anilistId != null -> fetchAniListWork(id = anilistId, idMal = null)
            malId != null -> fetchAniListWork(id = null, idMal = malId)
                ?: CharacterWork(null, malId, title, emptyList(), null, null, confirmed = true)
            else -> null
        }
        val saved = if (tracked == null && mangaId > 0) loadSelectedWork(mangaId) else null
        val result = when {
            tracked != null -> listOf(tracked.copy(confirmed = true))
            saved != null -> listOf(saved.copy(confirmed = true))
            else -> {
                val primary = searchWorks(title)
                if (primary.any { isStrictMatch(title, it) } || mangaId <= 0) {
                    primary
                } else {
                    val altCandidates = mutableListOf<CharacterWork>()
                    val description = runCatching { getManga.await(mangaId)?.description }.getOrNull()
                    for (alt in extractDescriptionAltTitles(description).take(3)) {
                        val altFound = searchWorks(alt)
                        altCandidates += altFound
                        if (altFound.any { isStrictMatch(alt, it) }) break
                    }
                    (primary + altCandidates).distinctBy(::workIdentityKey)
                }
            }
        }
        if (mangaId > 0 && result.isNotEmpty()) {
            workCache[mangaId] = result
        }
        result
    }

    /**
     * The work of a library manga, only when there is no doubt: linked by a tracker, chosen by the user,
     * or with exactly the same title. Meant for jobs where nobody checks each result.
     */
    suspend fun findExactWork(mangaId: Long, title: String, description: String?): CharacterWork? {
        val alternatives = extractDescriptionAltTitles(description).take(3)
        val works = resolveWorks(mangaId, title)
        pickExactWork(fullTitles(title) + alternatives, works)?.let { return it }
        // Without a strict match the alternative titles were already searched above.
        if (works.none { isStrictMatch(title, it) }) return null
        return alternatives.firstNotNullOfOrNull { pickExactWork(listOf(it), searchWorks(it)) }
    }

    /** Persists the user's manual work choice for [mangaId] so alternative scan titles are remembered. */
    fun saveSelectedWork(mangaId: Long, work: CharacterWork) {
        if (mangaId <= 0) return
        val confirmed = work.copy(confirmed = true)
        workCache[mangaId] = listOf(confirmed)
        val payload = buildJsonObject {
            work.anilistId?.let { put("anilistId", it) }
            work.malId?.let { put("malId", it) }
            put("title", work.title)
            work.coverUrl?.let { put("coverUrl", it) }
            work.format?.let { put("format", it) }
        }.toString()
        preferenceStore.getString(workPrefKey(mangaId), "").set(payload)
    }

    private fun loadSelectedWork(mangaId: Long): CharacterWork? {
        val raw = preferenceStore.getString(workPrefKey(mangaId), "").get()
        if (raw.isBlank()) return null
        return runCatching {
            val obj = json.parseToJsonElement(raw).jsonObject
            val title = obj.str("title") ?: return null
            val anilistId = obj.long("anilistId")
            val malId = obj.long("malId")
            if (anilistId == null && malId == null) return null
            CharacterWork(
                anilistId = anilistId,
                malId = malId,
                title = title,
                altTitles = emptyList(),
                coverUrl = obj.str("coverUrl"),
                format = obj.str("format"),
                confirmed = true,
            )
        }.getOrNull()
    }

    /** Title search used when the manga has no tracker binding, or when the user searches by hand. */
    suspend fun searchWorks(title: String): List<CharacterWork> = withContext(Dispatchers.IO) {
        val queries = titleQueries(title)
        val found = mutableListOf<CharacterWork>()
        for (query in queries.take(3)) {
            found += searchAniListWorks(query)
            if (found.any { workScore(title, it) >= STRICT_TITLE_SCORE }) break
        }
        if (found.none { workScore(title, it) >= STRICT_TITLE_SCORE }) {
            found += searchMangaDexWorks(queries.take(2))
        }
        if (found.isEmpty()) {
            found += searchJikanWorks(queries.firstOrNull() ?: title)
        }
        found.distinctBy(::workIdentityKey)
            .map { it to workScore(title, it) }
            .filter { it.second >= LOOSE_TITLE_SCORE }
            .sortedByDescending { it.second }
            .map { it.first }
    }

    fun isStrictMatch(title: String, work: CharacterWork): Boolean =
        work.confirmed || workScore(title, work) >= STRICT_TITLE_SCORE

    private val characterCache = ConcurrentHashMap<String, List<WorkCharacter>>()
    private val fandomCache = ConcurrentHashMap<String, String>()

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

    /** Images of [character] only, taken from Fandom Wiki, AniList, and MyAnimeList. */
    suspend fun imagesOf(
        character: WorkCharacter,
        work: CharacterWork? = null,
    ): List<CharacterImage> = withContext(Dispatchers.IO) {
        val (fandomImages, malImages) = coroutineScope {
            val f = async { work?.let { fetchFandomImages(it, character) }.orEmpty() }
            val m = async { character.malId?.let { fetchJikanPictures(it) }.orEmpty() }
            f.await() to m.await()
        }

        val images = mutableListOf<CharacterImage>()
        val aniListUrl = character.imageUrl?.takeUnless(::isPlaceholder)
        val aniListSource = if (character.anilistId != null) "AniList" else "MyAnimeList"

        if (fandomImages.isNotEmpty()) {
            // Fandom's lead/introduction image is usually a clean anime or manga portrait rather than stylized art.
            images += fandomImages
            aniListUrl?.let { images += CharacterImage(it, aniListSource, primary = false) }
        } else {
            aniListUrl?.let { images += CharacterImage(it, aniListSource, primary = true) }
        }
        images += malImages
        images.distinctBy { it.url }
    }

    // ---------------------------------------------------------------- AniList

    private suspend fun fetchAniListWork(id: Long?, idMal: Long?): CharacterWork? {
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

    private suspend fun searchAniListWorks(search: String): List<CharacterWork> {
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
            popularity = media.long("popularity") ?: 0,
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
                    node { id name { full native alternative } image { large } description }
                  }
                }
              }
            }
        """.trimIndent()

        suspend fun parsePage(page: Int): Pair<List<WorkCharacter>, Boolean> {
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
                    description = sanitizeDescription(node.str("description")),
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

    private suspend fun aniList(query: String, variables: JsonObject): JsonObject? {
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
        repeat(ANILIST_ATTEMPTS) {
            val waitSeconds = try {
                client.newCall(request).execute().use { response ->
                    when {
                        response.isSuccessful ->
                            return json.parseToJsonElement(response.body.string()).jsonObject.obj("data")
                        // AniList answers 404 when the work does not exist.
                        !unattended || response.code == 404 -> return null
                        response.code == 429 -> response.header("Retry-After")?.toLongOrNull() ?: 60L
                        else -> throw IOException("AniList: HTTP ${response.code}")
                    }
                }
            } catch (e: Exception) {
                logcat(LogPriority.WARN, e) { "AniList request failed" }
                if (unattended) throw e
                return null
            }
            delay(waitSeconds.coerceIn(1, 90).seconds)
        }
        throw IOException("AniList: HTTP 429")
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

    // ---------------------------------------------------------- Fandom Wiki

    private suspend fun fetchFandomImages(
        work: CharacterWork,
        character: WorkCharacter,
    ): List<CharacterImage> {
        val subdomain = resolveFandomSubdomain(work) ?: return emptyList()
        val pageTitle = findFandomCharacterPage(subdomain, character) ?: return emptyList()

        val pageQuery = fandomApi(
            subdomain,
            mapOf(
                "action" to "query",
                "titles" to pageTitle,
                "prop" to "pageimages|images",
                "piprop" to "original",
                "imlimit" to "20",
                "redirects" to "1",
                "format" to "json",
            ),
        )?.obj("query")?.obj("pages")?.values?.firstOrNull() as? JsonObject ?: return emptyList()

        val leadUrl = pageQuery.obj("original")?.str("source")?.takeUnless(::isPlaceholder)
        val fileTitles = pageQuery.arr("images").orEmpty()
            .mapNotNull { (it as? JsonObject)?.str("title") }
            .filter { isUsefulWikiFile(it) }
            .sortedByDescending { wikiFilePriority(it) }
            .take(MAX_FANDOM_IMAGES)

        val extraUrls = if (fileTitles.isNotEmpty()) {
            fetchFandomImageUrls(subdomain, fileTitles)
        } else {
            emptyList()
        }

        val introUrl = extraUrls.firstOrNull { (title, _) ->
            val lower = title.lowercase()
            lower.contains("introduction") || lower.contains("first appearance") || lower.contains("anime")
        }?.second

        val primaryUrl = introUrl ?: leadUrl ?: extraUrls.firstOrNull()?.second ?: return emptyList()
        val allUrls = (listOf(primaryUrl) + listOfNotNull(leadUrl) + extraUrls.map { it.second }).distinct()
        return allUrls.mapIndexed { index, url ->
            CharacterImage(url = url, source = "Fandom Wiki", primary = index == 0)
        }
    }

    private suspend fun resolveFandomSubdomain(work: CharacterWork): String? {
        val cacheKey = "${work.anilistId}:${work.malId}:${work.title}"
        fandomCache[cacheKey]?.let { cached -> return cached.ifEmpty { null } }

        val candidates = fandomSubdomainCandidates(work)
        val found = coroutineScope {
            candidates.map { sub ->
                async {
                    val ok = fandomApi(
                        sub,
                        mapOf("action" to "query", "meta" to "siteinfo", "format" to "json"),
                    )?.obj("query")?.obj("general") != null
                    if (ok) sub else null
                }
            }.mapNotNull { it.await() }.firstOrNull()
        }
        fandomCache[cacheKey] = found.orEmpty()
        return found
    }

    private fun findFandomCharacterPage(subdomain: String, character: WorkCharacter): String? {
        val root = fandomApi(
            subdomain,
            mapOf(
                "action" to "query",
                "list" to "search",
                "srsearch" to character.name,
                "srlimit" to "5",
                "format" to "json",
            ),
        ) ?: return null
        val hits = root.obj("query")?.arr("search").orEmpty().mapNotNull { (it as? JsonObject)?.str("title") }
        return hits.firstOrNull { title ->
            !title.contains("/") &&
                !title.contains("(") &&
                character.allNames.any { CharacterNameMatcher.isSameCharacterName(it, title) }
        } ?: hits.firstOrNull { title ->
            !title.contains("/") &&
                character.allNames.any { CharacterNameMatcher.isSameCharacterName(it, title.substringBefore(" (")) }
        }
    }

    private fun fetchFandomImageUrls(subdomain: String, fileTitles: List<String>): List<Pair<String, String>> {
        val pages = fandomApi(
            subdomain,
            mapOf(
                "action" to "query",
                "titles" to fileTitles.joinToString("|"),
                "prop" to "imageinfo",
                "iiprop" to "url|size",
                "format" to "json",
            ),
        )?.obj("query")?.obj("pages") ?: return emptyList()

        return pages.values.mapNotNull { elem ->
            val obj = elem as? JsonObject ?: return@mapNotNull null
            val title = obj.str("title") ?: return@mapNotNull null
            val info = obj.arr("imageinfo")?.firstOrNull() as? JsonObject ?: return@mapNotNull null
            val width = info.long("width") ?: 0L
            val height = info.long("height") ?: 0L
            if (width < MIN_IMAGE_DIMENSION || height < MIN_IMAGE_DIMENSION) return@mapNotNull null
            val url = info.str("url")?.takeUnless(::isPlaceholder) ?: return@mapNotNull null
            title to url
        }
    }

    private fun fandomApi(subdomain: String, params: Map<String, String>): JsonObject? {
        val query = params.entries.joinToString("&") { (k, v) ->
            "${URLEncoder.encode(k, "UTF-8")}=${URLEncoder.encode(v, "UTF-8")}"
        }
        val request = Request.Builder()
            .url("https://$subdomain.fandom.com/api.php?$query")
            .header("User-Agent", USER_AGENT)
            .header("Accept", "application/json")
            .build()
        return try {
            client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) return null
                json.parseToJsonElement(response.body.string()).jsonObject
            }
        } catch (e: Exception) {
            logcat(LogPriority.WARN, e) { "Fandom request failed for $subdomain" }
            null
        }
    }

    private fun fandomSubdomainCandidates(work: CharacterWork): List<String> {
        val titles = (listOf(work.title) + work.altTitles)
            .flatMap { listOf(it, it.substringBefore(":").trim(), it.substringBefore(" - ").trim()) }
            .filter { it.isNotBlank() }
        val slugs = linkedSetOf<String>()
        for (t in titles) {
            val words = t.lowercase().replace(Regex("[^a-z0-9\\s]"), " ").trim().split(Regex("\\s+")).filter {
                it.isNotEmpty()
            }
            if (words.isEmpty()) continue
            val compact = words.joinToString("")
            val hyphen = words.joinToString("-")
            if (compact.length >= 3) slugs += compact
            if (hyphen.length >= 3 && hyphen != compact) slugs += hyphen
        }
        return slugs.take(MAX_FANDOM_SUBDOMAIN_CANDIDATES)
    }

    private fun isUsefulWikiFile(title: String): Boolean {
        val lower = title.lowercase()
        val hasImageExt =
            lower.endsWith(".png") || lower.endsWith(".jpg") || lower.endsWith(".jpeg") || lower.endsWith(".webp")
        if (!hasImageExt) return false
        return IGNORED_WIKI_TOKENS.none { lower.contains(it) }
    }

    private fun wikiFilePriority(title: String): Int {
        val lower = title.lowercase()
        var score = 0
        if (lower.contains("introduction") || lower.contains("first")) score += 4
        if (lower.contains("anime")) score += 3
        if (lower.contains("manga")) score += 2
        if (lower.contains("portrait") || lower.contains("infobox") || lower.contains("profile")) score += 2
        return score
    }

    // ---------------------------------------------------------- MangaDex & Jikan work search

    private suspend fun searchMangaDexWorks(queries: List<String>): List<CharacterWork> {
        val results = mutableListOf<CharacterWork>()
        for (query in queries) {
            if (query.isBlank()) continue
            val encoded = URLEncoder.encode(query, "UTF-8")
            val url = "https://api.mangadex.org/manga?title=$encoded&limit=8&includes[]=cover_art" +
                "&contentRating[]=safe&contentRating[]=suggestive&contentRating[]=erotica&contentRating[]=pornographic"
            val request = Request.Builder()
                .url(url)
                .header("User-Agent", USER_AGENT)
                .header("Accept", "application/json")
                .build()
            val root = try {
                client.newCall(request).execute().use { response ->
                    if (!response.isSuccessful) {
                        null
                    } else {
                        json.parseToJsonElement(response.body.string()).jsonObject
                    }
                }
            } catch (e: Exception) {
                logcat(LogPriority.WARN, e) { "MangaDex work search failed" }
                null
            } ?: continue

            for (elem in root.arr("data").orEmpty()) {
                val obj = elem as? JsonObject ?: continue
                val mangaId = obj.str("id") ?: continue
                val attr = obj.obj("attributes") ?: continue
                val titleMap = attr.obj("title")
                val mainTitle = titleMap?.str("en")
                    ?: titleMap?.values?.firstNotNullOfOrNull { it.primitiveContent() }
                    ?: continue
                val mdAltTitles = attr.arr("altTitles").orEmpty().mapNotNull { alt ->
                    (alt as? JsonObject)?.values?.firstNotNullOfOrNull { it.primitiveContent() }
                }
                val allMdTitles = (listOf(mainTitle) + mdAltTitles).distinct()

                val links = attr.obj("links")
                val alId = links?.str("al")?.toLongOrNull()
                val malId = links?.str("mal")?.toLongOrNull()

                val aniWork = when {
                    alId != null -> fetchAniListWork(id = alId, idMal = null)
                    malId != null -> fetchAniListWork(id = null, idMal = malId)
                    else -> searchAniListWorks(mainTitle).firstOrNull()
                }
                val linked = alId != null || malId != null
                if (aniWork != null && unattended && !linked) {
                    results += aniWork
                } else if (aniWork != null) {
                    results += aniWork.copy(altTitles = (aniWork.altTitles + allMdTitles).distinct())
                } else if (malId != null) {
                    val coverFile = obj.arr("relationships").orEmpty().firstNotNullOfOrNull { rel ->
                        val relObj = rel as? JsonObject ?: return@firstNotNullOfOrNull null
                        if (relObj.str("type") == "cover_art") relObj.obj("attributes")?.str("fileName") else null
                    }
                    results += CharacterWork(
                        anilistId = null,
                        malId = malId,
                        title = mainTitle,
                        altTitles = allMdTitles,
                        coverUrl = coverFile?.let { "https://uploads.mangadex.org/covers/$mangaId/$it.512.jpg" },
                        format = "MANGA",
                        confirmed = false,
                    )
                }
            }
            if (results.isNotEmpty()) break
        }
        return results
    }

    private suspend fun searchJikanWorks(query: String): List<CharacterWork> {
        if (query.isBlank()) return emptyList()
        val encoded = URLEncoder.encode(query, "UTF-8")
        val root = jikan("manga?q=$encoded&limit=5") ?: return emptyList()
        return root.arr("data").orEmpty().mapNotNull { elem ->
            val obj = elem as? JsonObject ?: return@mapNotNull null
            val malId = obj.long("mal_id") ?: return@mapNotNull null
            val title = obj.str("title") ?: return@mapNotNull null
            val english = obj.str("title_english")
            val synonyms = obj.arr("title_synonyms").orEmpty().mapNotNull { it.primitiveContent() }
            val allJikanTitles = (listOfNotNull(english, title) + synonyms).distinct()
            val aniWork = fetchAniListWork(id = null, idMal = malId)
            aniWork?.copy(altTitles = (aniWork.altTitles + allJikanTitles).distinct())
                ?: CharacterWork(
                    anilistId = null,
                    malId = malId,
                    title = english ?: title,
                    altTitles = allJikanTitles,
                    coverUrl = jikanImage(obj, preferLarge = true),
                    format = obj.str("type"),
                    confirmed = false,
                )
        }
    }

    // ---------------------------------------------------------------- helpers

    private fun workScore(title: String, work: CharacterWork): Int {
        val queries = titleQueries(title).map(::stripDiacritics)
        val candidates = (listOf(work.title) + work.altTitles).map(::stripDiacritics)
        return queries.maxOfOrNull { q ->
            candidates.maxOfOrNull { c -> OnlineCoverFetcher.scoreTitleMatch(q, c) } ?: 0
        } ?: 0
    }

    private fun titleQueries(title: String): List<String> {
        val bracketed = BRACKET_CONTENT_REGEX.findAll(title)
            .map { it.groupValues[1].ifEmpty { it.groupValues[2] }.trim() }
            .filter { it.length >= 3 && stripDiacritics(it).lowercase() !in IGNORED_BRACKET_TAGS }
            .toList()
        val clean = title.replace(BRACKET_CONTENT_REGEX, "").replace(Regex("\\s+"), " ").trim()
        return (
            listOf(
                clean,
                clean.substringBefore(" - ").trim(),
                clean.substringBefore(":").trim(),
                title.trim(),
            ) + bracketed
            ).filter { it.length >= 2 }.distinct()
    }

    private fun extractDescriptionAltTitles(description: String?): List<String> {
        if (description.isNullOrBlank()) return emptyList()
        return description.lines()
            .mapNotNull { line ->
                ALT_TITLE_LINE_REGEX.find(line.trim())?.groupValues?.getOrNull(1)
            }
            .flatMap { raw -> raw.split(',', ';', '|', '/') }
            .map { it.trim().trim('"', '\'', '.', ' ') }
            .filter { it.length >= 2 }
            .distinct()
    }

    private fun workIdentityKey(work: CharacterWork): String =
        work.anilistId?.let { "al:$it" } ?: "mal:${work.malId}:${work.title}"

    private fun workPrefKey(mangaId: Long): String = "yomudoom_character_work_$mangaId"

    private fun stripDiacritics(text: String): String =
        Normalizer.normalize(text, Normalizer.Form.NFD).replace(DIACRITICS_REGEX, "")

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
        private const val ANILIST_ATTEMPTS = 4
        private const val CLEAR_LEAD = 10
        private const val MAX_ANILIST_CHARACTER_PAGES = 8
        private const val MAX_FANDOM_IMAGES = 8
        private const val MAX_FANDOM_SUBDOMAIN_CANDIDATES = 4
        private const val MIN_IMAGE_DIMENSION = 180L
        private const val STRICT_TITLE_SCORE = 85
        private const val LOOSE_TITLE_SCORE = 50
        private const val USER_AGENT = "YomuDoom/1.0 (https://github.com/Marco-arch/YomuDoom)"
        private const val MEDIA_FIELDS =
            "id idMal format popularity title { romaji english native } synonyms coverImage { large }"
        private val IGNORED_WIKI_TOKENS =
            listOf("icon", "logo", "wiki", "flag", "badge", "button", "site-", "placeholder")
        private val IGNORED_BRACKET_TAGS = setOf(
            "pt-br", "pt", "br", "en", "eng", "es", "esp", "scan", "color", "colorido",
            "webtoon", "manhwa", "manhua", "manga", "novel", "official", "oficial", "hd", "raw",
        )
        private val DIACRITICS_REGEX = Regex("\\p{Mn}+")
        private val BRACKET_CONTENT_REGEX = Regex("\\[(.*?)]|\\((.*?)\\)")
        private val ALT_TITLE_LINE_REGEX = Regex(
            "^(?:alt(?:ernative)?\\s*(?:titles?|names?)?|t[ií]tulos?\\s+alternativos?|nomes?\\s+alternativos?|sin[oô]nimos?|synonyms?|aka|also\\s+known\\s+as|other\\s+names?)\\s*[:\\-]\\s*(.+)$",
            RegexOption.IGNORE_CASE,
        )
        private val ANILIST_SPOILER_REGEX = Regex("~![\\s\\S]*?!~")
        private val HTML_BREAK_REGEX = Regex("<br\\s*/?>", RegexOption.IGNORE_CASE)
        private val HTML_TAG_REGEX = Regex("<[^>]+>")
        private val MARKDOWN_LINK_REGEX = Regex("\\[([^\\]]+)]\\([^)]+\\)")
        private val MULTI_NEWLINE_REGEX = Regex("\\n{3,}")

        /** The title without scan tags, plus any other title given in brackets. */
        internal fun fullTitles(title: String): List<String> =
            (
                listOf(title.replace(BRACKET_CONTENT_REGEX, "")) +
                    BRACKET_CONTENT_REGEX.findAll(title).map { it.groupValues[1].ifEmpty { it.groupValues[2] } }
                )
                .filter { titleKey(it).length >= 2 && it.trim().lowercase() !in IGNORED_BRACKET_TAGS }

        /**
         * The work that carries exactly one of [titles]. When several do, the one far better known than
         * the others; null if none stands out.
         */
        internal fun pickExactWork(titles: List<String>, works: List<CharacterWork>): CharacterWork? {
            works.firstOrNull { it.confirmed }?.let { return it }
            val keys = titles.map(::titleKey).filter { it.isNotEmpty() }.toSet()
            val exact = works
                .filter { it.format != "NOVEL" && (it.altTitles + it.title).any { name -> titleKey(name) in keys } }
                .distinctBy { it.anilistId ?: it.malId }
                .sortedByDescending { it.popularity }
            val best = exact.firstOrNull() ?: return null
            val next = exact.getOrNull(1) ?: return best
            return best.takeIf { it.popularity > 0 && it.popularity >= next.popularity * CLEAR_LEAD }
        }

        private fun titleKey(title: String): String =
            Normalizer.normalize(title, Normalizer.Form.NFKD).replace(DIACRITICS_REGEX, "")
                .lowercase().filter(Char::isLetterOrDigit)

        /** Removes AniList `~!...!~` spoiler blocks and formatting markup from character descriptions. */
        internal fun sanitizeDescription(raw: String?): String? {
            if (raw.isNullOrBlank()) return null
            val cleaned = raw
                .replace(ANILIST_SPOILER_REGEX, "")
                .replace(HTML_BREAK_REGEX, "\n")
                .replace(HTML_TAG_REGEX, "")
                .replace(MARKDOWN_LINK_REGEX, "$1")
                .replace("__", "")
                .replace("**", "")
                .replace(Regex("[ \\t]+\\n"), "\n")
                .replace(MULTI_NEWLINE_REGEX, "\n\n")
                .trim()
            return cleaned.takeIf { it.isNotBlank() }
        }
    }
}
