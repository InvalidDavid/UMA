package tsuki.site.all

import tsuki.MangaLoaderContext
import tsuki.MangaSourceParser
import tsuki.config.ConfigKey
import tsuki.core.PagedMangaParser
import tsuki.exception.ParseException

import tsuki.model.ContentType
import tsuki.model.Demographic
import tsuki.model.Manga
import tsuki.model.MangaChapter
import tsuki.model.MangaListFilter
import tsuki.model.MangaListFilterCapabilities
import tsuki.model.MangaListFilterOptions
import tsuki.model.MangaPage
import tsuki.model.MangaParserSource
import tsuki.model.MangaState
import tsuki.model.MangaTag
import tsuki.model.RATING_UNKNOWN
import tsuki.model.SortOrder

import tsuki.util.ChaptersListBuilder
import tsuki.util.generateUid
import tsuki.util.parseJson
import tsuki.util.parseJsonArray
import tsuki.util.parseSafe
import tsuki.util.await

import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.EnumSet
import java.util.Locale
import java.util.TimeZone

// TODO: refractor and add future langauge support

@MangaSourceParser("MANGADOTNET", "MangaDot")
internal class MangaDot(context: MangaLoaderContext) :
    PagedMangaParser(context, MangaParserSource.MANGADOTNET, 20) {

    override val configKeyDomain = ConfigKey.Domain("mangadot.net")
    private val baseUrl = "https://$domain"
    private val apiBase = "$baseUrl/api"
    private val dateFormat = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.ROOT).apply {
        timeZone = TimeZone.getTimeZone("UTC")
    }

    private val showAdultKey = ConfigKey.ShowSuspiciousContent(false)

    override fun onCreateConfig(keys: MutableCollection<ConfigKey<*>>) {
        super.onCreateConfig(keys)
        keys.add(userAgentKey)
        keys.add(showAdultKey)
    }

    private suspend fun fetchRscBody(url: String): String {
        val request = Request.Builder()
            .url(url)
            .headers(getRequestHeaders())
            .build()
        return context.httpClient.newCall(request).await().use { response ->
            response.body?.string().orEmpty()
        }
    }

    private fun decodeRscBody(body: String): Any? {
        val lines = body.split('\n').filter { it.isNotEmpty() }
        if (lines.isEmpty()) return null

        val flatJson = JSONArray(lines[0])
        val flat = MutableList<Any?>(flatJson.length()) { flatJson.opt(it) }

        val promises = mutableMapOf<Int, Int>()

        for (i in 1 until lines.size) {
            val line = lines[i]
            val colon = line.indexOf(':')
            if (colon <= 0) continue
            val head = line.substring(0, colon)
            val payload = line.substring(colon + 1)

            val wrapped = runCatching { JSONArray("[$payload]").opt(0) }.getOrNull() ?: continue

            val valueIndex: Int = when (wrapped) {
                is JSONArray -> {
                    val start = flat.size
                    for (j in 0 until wrapped.length()) flat.add(wrapped.opt(j))
                    start
                }
                is Number -> wrapped.toInt()
                else -> continue
            }

            if (head[0] == 'P') {
                head.drop(1).toIntOrNull()?.let { promises[it] = valueIndex }
            }
        }

        val cache = arrayOfNulls<Any>(flat.size)
        val nil = Any()

        fun resolve(i: Int): Any? {
            if (i < 0 || i >= flat.size) return null
            cache[i]?.let { return if (it === nil) null else it }

            val result: Any? = when (val el = flat[i]) {
                null, JSONObject.NULL -> null
                is String, is Number, is Boolean -> el
                is JSONArray -> {
                    val first = el.opt(0)
                    when {
                        first is String && first == "P" -> {
                            val pIdx = el.optInt(1, -1)
                            promises[pIdx]?.let { resolve(it) }
                        }
                        first is String && first == "Z" -> resolve(el.optInt(1, -1))
                        else -> {
                            val out = ArrayList<Any?>(el.length())
                            for (j in 0 until el.length()) out.add(resolve(el.optInt(j, -1)))
                            out
                        }
                    }
                }
                is JSONObject -> {
                    val map = LinkedHashMap<String, Any?>()
                    for (key in el.keys()) {
                        val actualKey = if (key.startsWith("_")) {
                            val idx = key.removePrefix("_").toIntOrNull()
                            (idx?.let { flat.getOrNull(it) as? String }) ?: key
                        } else key
                        map[actualKey] = resolve(el.optInt(key, -1))
                    }
                    map
                }
                else -> null
            }
            cache[i] = result ?: nil
            return result
        }

        return resolve(0)
    }

    @Suppress("UNCHECKED_CAST")
    private suspend fun fetchRscRoute(url: String, route: String): Map<String, Any?> {
        val body = fetchRscBody(url)
        val decoded = decodeRscBody(body)
            ?: throw ParseException("Failed to decode RSC data", url)
        return (decoded as? Map<String, Any?>)?.get(route) as? Map<String, Any?>
            ?: throw ParseException("Missing RSC route '$route'", url)
    }

    override val filterCapabilities = MangaListFilterCapabilities(
        isSearchSupported = true,
        isMultipleTagsSupported = true,
        isTagsExclusionSupported = true,
        isSearchWithFiltersSupported = true,
    )

    override val availableSortOrders: Set<SortOrder> = EnumSet.of(
        SortOrder.UPDATED,
        SortOrder.POPULARITY,
        SortOrder.RATING,
        SortOrder.ALPHABETICAL,
        SortOrder.RELEVANCE,
        SortOrder.ADDED,
    )

    @Volatile
    private var cachedGenres: Set<String>? = null

    // The site's search page carries its current genre list (data.allGenres). Names outside it
    // (e.g. "Gourmet") are tags in the API and are filtered with tags / excludeTags instead.
    @Suppress("UNCHECKED_CAST")
    private suspend fun getGenres(): Set<String> {
        cachedGenres?.let { return it }
        val live = runCatching {
            val route = fetchRscRoute("$baseUrl/search.data?_routes=pages/SearchPage", "pages/SearchPage")
            (route.asMap("data")?.get("allGenres") as? List<*>)
                ?.filterIsInstance<String>()
                ?.map { it.trim() }
                ?.filter { it.isNotEmpty() }
                ?.toSet()
        }.getOrNull()
        val genres = live?.takeIf { it.isNotEmpty() } ?: GENRES
        cachedGenres = genres
        return genres
    }

    override suspend fun getFilterOptions(): MangaListFilterOptions {
        return MangaListFilterOptions(
            availableTags = getGenres().mapTo(LinkedHashSet()) { MangaTag(it, it, source) },
            availableStates = EnumSet.of(MangaState.ONGOING, MangaState.FINISHED, MangaState.PAUSED),
            availableContentTypes = EnumSet.of(
                ContentType.MANGA,
                ContentType.MANHWA,
                ContentType.MANHUA,
                ContentType.ONE_SHOT,
                ContentType.OTHER,
            ),
            availableDemographics = EnumSet.of(
                Demographic.JOSEI,
                Demographic.SEINEN,
                Demographic.SHOUJO,
                Demographic.SHOUNEN,
            ),
            availableLocales = setOf(
                Locale.ENGLISH,
                Locale.FRENCH,
                Locale.GERMAN,
                Locale("id"),
                Locale("pt", "BR"),
                Locale("es"),
                Locale("es", "419"),
                Locale("th"),
                Locale("vi"),
                Locale("zh", "Hant"),
            )
        )
    }

    private fun shouldHideAdultCovers(): Boolean = !config[showAdultKey]

    private fun isBlurworthy(v: Any?): Boolean = when (v) {
        is Number -> v.toInt() == 1
        is Boolean -> v
        is String -> v == "1" || v.equals("true", ignoreCase = true)
        else -> false
    }

    private fun resolvePhotoUrl(photo: String?): String? =
        photo?.takeIf { it.isNotBlank() }?.let {
            when {
                it.startsWith("/") -> "$baseUrl$it"
                it.startsWith("http") -> it
                else -> null
            }
        }

    private var selectedLanguage: String? = null

    override suspend fun getListPage(page: Int, order: SortOrder, filter: MangaListFilter): List<Manga> {
        selectedLanguage = filter.locale?.let { localeToLang(it) } ?: "en"
        return getSearchPage(page, order, filter)
    }

    private suspend fun getSearchPage(page: Int, order: SortOrder, filter: MangaListFilter): List<Manga> {
        val adultParam = if (config[showAdultKey]) "both" else "0"
        val url = "$baseUrl/api/search".toHttpUrl().newBuilder().apply {
            if (!filter.query.isNullOrBlank()) addQueryParameter("search", filter.query!!)
            addQueryParameter("page", page.toString())
            addQueryParameter("adult", adultParam)
            selectedLanguage?.let { addQueryParameter("lang", it) }

            val (sortBy, sortOrder) = when (order) {
                SortOrder.UPDATED -> "latest" to "desc"
                SortOrder.ALPHABETICAL -> "alphabetical" to "asc"
                SortOrder.POPULARITY -> "views" to "desc"
                SortOrder.RATING -> "rating" to "desc"
                // The site ranks text searches by "relevance" (its default whenever a search is set).
                SortOrder.RELEVANCE -> "relevance" to "desc"
                SortOrder.ADDED -> "chapters" to "desc"
                else -> "latest" to "desc"
            }
            addQueryParameter("sortBy", sortBy)
            addQueryParameter("sortOrder", sortOrder)

            if (filter.states.size == 1) addQueryParameter("status", filter.states.first().toApiStatus())

            filter.types.forEach { ct ->
                when (ct) {
                    ContentType.MANGA -> addQueryParameter("origin", "JP")
                    ContentType.MANHWA -> addQueryParameter("origin", "KR")
                    ContentType.MANHUA -> addQueryParameter("origin", "CN")
                    ContentType.ONE_SHOT -> addQueryParameter("origin", "ONESHOT")
                    ContentType.OTHER -> addQueryParameter("origin", "EN")
                    else -> {}
                }
            }

            filter.demographics.forEach { demographic ->
                addQueryParameter("genres", demographic.name.lowercase().replaceFirstChar { it.uppercase() })
            }
            filter.tags.forEach {
                if (it.key.startsWith(TAG_PREFIX)) addQueryParameter("tags", it.key.removePrefix(TAG_PREFIX))
                else addQueryParameter("genres", it.key)
            }
            filter.tagsExclude.forEach {
                if (it.key.startsWith(TAG_PREFIX)) addQueryParameter("excludeTags", it.key.removePrefix(TAG_PREFIX))
                else addQueryParameter("excludeGenres", it.key)
            }
        }.build().toString()

        val json = webClient.httpGet(url).parseJson()
        val items = json.optJSONArray("manga_list")
            ?: json.optJSONArray("results")
            ?: throw ParseException("Missing manga list in search response", url)

        return (0 until items.length()).map { i -> parseMangaFromList(items.getJSONObject(i)) }
    }

    private fun parseMangaFromList(data: JSONObject): Manga {
        val id = data.optInt("id", data.optInt("manga_id", 0)).takeIf { it > 0 }?.toString() ?: ""
        val title = data.optString("title")
        val photo = data.optString("photo")
        val blurworthy = isBlurworthy(data.opt("is_blurworthy"))

        val coverUrl = if (blurworthy && shouldHideAdultCovers()) {
            NSFW_PLACEHOLDER
        } else {
            resolvePhotoUrl(photo)
        }

        return Manga(
            id = generateUid(id),
            url = id,
            publicUrl = "$baseUrl/manga/$id",
            coverUrl = coverUrl,
            title = title,
            altTitles = emptySet(),
            rating = RATING_UNKNOWN,
            contentRating = null,
            tags = emptySet(),
            state = null,
            authors = emptySet(),
            source = source,
        )
    }

    private fun localeToLang(locale: Locale): String = when (locale.language) {
        "pt" if locale.country == "BR" -> "pt-br"
        "es" if locale.country == "419" -> "es-la"
        "zh" if locale.country == "Hant" -> "zh-hk"
        "in" -> "id" // Java reports Locale("id") (Indonesian) under its legacy code "in"
        else -> locale.language
    }

    override suspend fun getDetails(manga: Manga): Manga = coroutineScope {
        // manga.url is the numeric id; a manga opened from a link arrives as "/manga/<id>".
        val mangaId = manga.url.trimEnd('/').substringAfterLast('/')
        val url = "$baseUrl/manga/$mangaId.data?_routes=pages/MangaDetailPage"
        val routeValue = fetchRscRoute(url, "pages/MangaDetailPage")

        val mangaInfo = routeValue
            .asMap("data")?.asMap("mangaData")?.asMap("manga")
            ?: throw ParseException("Missing manga data in detail route", url)

        val title = mangaInfo["title"] as? String ?: manga.title
        val description = mangaInfo["description"] as? String

        val blurworthy = isBlurworthy(mangaInfo["is_blurworthy"])
        val coverUrl = if (blurworthy && shouldHideAdultCovers()) {
            NSFW_PLACEHOLDER
        } else {
            resolvePhotoUrl(mangaInfo["photo"] as? String) ?: manga.coverUrl
        }

        val largeCoverUrl = resolvePhotoUrl(mangaInfo["banner_image"] as? String)

        val genres = (mangaInfo["genres"] as? List<*>)
            ?.filterIsInstance<String>()
            ?.mapNotNull { it.trim().ifBlank { null } }
            .orEmpty()

        val altTitles = (mangaInfo["alt_titles"] as? List<*>)
            ?.filterIsInstance<String>()
            ?.mapNotNull { it.trim().ifBlank { null } }
            ?.toSet()
            .orEmpty()

        val origin = mangaInfo["country_of_origin"] as? String
        val authorRaw = mangaInfo["authors"] as? String
        val author = parseJsonArrayString(authorRaw)?.joinToString(", ") ?: authorRaw

        val statusText = mangaInfo["status_text"] as? String
        val status = mangaInfo["status"] as? String
        val state = when {
            !statusText.isNullOrBlank() -> when (statusText.lowercase()) {
                "ongoing" -> MangaState.ONGOING
                "completed" -> MangaState.FINISHED
                "hiatus" -> MangaState.PAUSED
                else -> null
            }
            !status.isNullOrBlank() -> when (status.lowercase()) {
                "ongoing" -> MangaState.ONGOING
                "completed" -> MangaState.FINISHED
                "hiatus" -> MangaState.PAUSED
                else -> null
            }
            else -> null
        }

        val knownGenres = getGenres()
        val tagSet = genres.mapTo(LinkedHashSet(genres.size)) { name ->
            val genre = knownGenres.firstOrNull { it.equals(name, ignoreCase = true) }
            if (genre != null) {
                MangaTag(key = genre, title = genre, source = source)
            } else {
                MangaTag(key = TAG_PREFIX + name, title = name.replaceFirstChar { it.uppercase() }, source = source)
            }
        }
        when (origin) {
            "JP" -> tagSet.add(MangaTag("Manga", "Manga", source))
            "KR" -> tagSet.add(MangaTag("Manhwa", "Manhwa", source))
            "CN" -> tagSet.add(MangaTag("Manhua", "Manhua", source))
        }

        val rawRating = (mangaInfo["avg_rating"] as? Number)?.toDouble() ?: -1.0
        val rating = if (rawRating >= 0.0) (rawRating / 10.0).toFloat() else RATING_UNKNOWN

        val chapterLang = selectedLanguage ?: "en"
        val chaptersDeferred = async { fetchChaptersAndVolumes(mangaId, chapterLang) }

        manga.copy(
            title = title,
            coverUrl = coverUrl,
            largeCoverUrl = largeCoverUrl,
            rating = rating,
            description = description,
            altTitles = altTitles,
            tags = tagSet,
            state = state,
            authors = setOfNotNull(author).filterTo(mutableSetOf()) { it.isNotBlank() },
            chapters = chaptersDeferred.await(),
        )
    }

    private fun parseJsonArrayString(raw: String?): List<String>? {
        if (raw.isNullOrBlank()) return null
        return try {
            val arr = JSONArray(raw)
            (0 until arr.length()).mapNotNull { arr.optString(it) }
        } catch (_: Exception) { null }
    }

    private suspend fun fetchChaptersAndVolumes(mangaId: String, lang: String): List<MangaChapter> = coroutineScope {
        val chaptersDeferred = async { fetchChaptersFromApi(mangaId, lang) }
        val volumesDeferred = async { fetchVolumesFromApi(mangaId, lang) }
        val chapters = chaptersDeferred.await()
        val volumes = volumesDeferred.await()
        val builder = ChaptersListBuilder(chapters.size + volumes.size)
        builder.addAll(chapters)
        builder.addAll(volumes)
        builder.toList()
    }

    private suspend fun fetchChaptersFromApi(mangaId: String, lang: String): List<MangaChapter> {
        val response = webClient.httpGet("$apiBase/manga/$mangaId/chapters/list?lang=$lang").parseJsonArray()
        val allChapters = (0 until response.length()).map { response.getJSONObject(it) }

        val chaptersByTeam = mutableMapOf<String, MutableList<JSONObject>>()
        for (ch in allChapters) {
            val team = listOf(
                ch.optString("group_name", ""),
                ch.optString("scanlator_name", "")
            ).firstOrNull { it.isNotBlank() && !it.equals("null", ignoreCase = true) } ?: "Unknown"
            chaptersByTeam.getOrPut(team) { mutableListOf() }.add(ch)
        }

        val allNumbers = allChapters.map { it.optDouble("chapter_number", 0.0).toFloat() }.distinct().sorted()
        val result = mutableListOf<MangaChapter>()

        for ((team, teamChapters) in chaptersByTeam) {
            val mapByNum = teamChapters.associateBy { it.optDouble("chapter_number", 0.0).toFloat() }
            for (num in allNumbers) {
                val chapter = mapByNum[num] ?: continue
                val chId = chapter.get("id").toString() // the API sends a number
                val src = chapter.optString("source", "user")
                val name = chapter.optString("chapter_title", "").nullIfEmpty()
                val date = chapter.optString("date_added", "").nullIfEmpty()
                val title = buildString {
                    val numStr = num.toString().removeSuffix(".0")
                    append("Chapter $numStr")
                    val cleanName = name?.trim()?.takeIf { it.isNotEmpty() && !it.equals("null", ignoreCase = true) }
                    if (cleanName != null && !cleanName.contains(numStr)) append(": ").append(cleanName)
                }
                val chapterUrl = JSONObject().apply {
                    put("id", chId)
                    put("source", src)
                }.toString()
                result.add(
                    MangaChapter(
                        id = generateUid("$team-$chId"),
                        title = title,
                        number = num,
                        volume = 0,
                        url = chapterUrl,
                        uploadDate = date?.let { dateFormat.parseSafe(it) } ?: 0L,
                        source = source,
                        scanlator = team,
                        branch = team,
                    )
                )
            }
        }
        return result
    }

    private suspend fun fetchVolumesFromApi(mangaId: String, lang: String): List<MangaChapter> {
        val volumesResponse = runCatching {
            webClient.httpGet("$apiBase/manga/$mangaId/volumes?lang=$lang").parseJsonArray()
        }.getOrNull() ?: return emptyList()

        val volumes = (0 until volumesResponse.length()).map { volumesResponse.getJSONObject(it) }
            .sortedBy { it.optDouble("volume_number", 0.0).toFloat() }

        return volumes.mapNotNull { vol ->
            if (vol.optString("language", "en") != lang) return@mapNotNull null
            val volId = vol.getInt("id")
            val volNum = vol.optDouble("volume_number", 0.0).toFloat()
            val volDate = vol.optString("date_added", "").nullIfEmpty()
            val volSource = vol.optString("source", "user")
            val volGroup = vol.optString("group_name", "").nullIfEmpty()
                ?: vol.optString("scanlator_name", "").nullIfEmpty()
                ?: "Unknown"
            val volumeUrl = JSONObject().apply {
                put("id", volId)
                put("source", volSource)
            }.toString()
            MangaChapter(
                id = generateUid("vol-$volId"),
                title = "Volume ${volNum.toString().removeSuffix(".0")}",
                number = volNum,
                volume = 0,
                url = volumeUrl,
                uploadDate = volDate?.let { dateFormat.parseSafe(it) } ?: 0L,
                source = source,
                scanlator = volGroup,
                branch = "Volume",
            )
        }
    }

    override suspend fun getPages(chapter: MangaChapter): List<MangaPage> {
        val chapterData = JSONObject(chapter.url)
        val chapterId = chapterData.get("id").toString() // volumes store it as a number
        val src = chapterData.optString("source", "user")
        val segment = if (src == "user") "uploads" else "chapters"
        val response = webClient.httpGet("$baseUrl/api/$segment/$chapterId/images").parseJson()
        val data = response.optJSONObject("data")
        val imagesArray = if (data != null && data.has("images")) data.getJSONArray("images") else response.getJSONArray("images")
        return (0 until imagesArray.length()).mapNotNull { i ->
            val img = imagesArray.getJSONObject(i)
            val imgUrl = img.optString("url", "").nullIfEmpty() ?: return@mapNotNull null
            val fullUrl = when {
                imgUrl.startsWith("/") -> "$baseUrl$imgUrl"
                imgUrl.startsWith("http") -> imgUrl
                else -> return@mapNotNull null
            }
            MangaPage(id = generateUid(fullUrl), url = fullUrl, preview = null, source = this.source)
        }
    }

    @Suppress("UNCHECKED_CAST")
    override suspend fun getRelatedManga(seed: Manga): List<Manga> {
        val url = "$baseUrl/manga/${seed.url.trimEnd('/').substringAfterLast('/')}.data?_routes=pages/MangaDetailPage"
        val routeValue = fetchRscRoute(url, "pages/MangaDetailPage")

        val dataMap = routeValue.asMap("data")
            ?: throw ParseException("Missing 'data' in detail route", url)

        val related = mutableListOf<Manga>()
        (dataMap["suggestions"] as? List<*>)
            ?.filterIsInstance<Map<String, Any?>>()
            ?.mapTo(related) { parseMangaFromList(JSONObject(it)) }

        val relationsData = dataMap.asMap("relationsData")
        val relations = relationsData?.asMap("relations") as? Map<String, List<Map<String, Any?>>>
        relations?.values?.forEach { list ->
            list.mapTo(related) { parseMangaFromList(JSONObject(it)) }
        }

        return related
    }

    private fun MangaState.toApiStatus() = when (this) {
        MangaState.ONGOING -> "Ongoing"
        MangaState.FINISHED -> "Completed"
        MangaState.PAUSED -> "Hiatus"
        else -> ""
    }

    @Suppress("UNCHECKED_CAST")
    private fun Map<String, Any?>.asMap(key: String): Map<String, Any?>? = this[key] as? Map<String, Any?>
    private fun String?.nullIfEmpty(): String? = if (this.isNullOrEmpty()) null else this

    companion object {
        private const val TAG_PREFIX = "tag:"

        // Fallback when the live list cannot be loaded: a snapshot of the site's allGenres.
        private val GENRES = setOf(
            "Action", "Adventure", "Comedy", "Drama", "Fantasy", "Horror", "Mystery", "Romance", "Sci-Fi",
            "Slice of Life", "Sports", "Supernatural", "Thriller", "Isekai", "Martial Arts",
            "Psychological", "Shounen", "Shoujo", "Seinen", "Josei", "Mecha", "Historical", "School Life",
            "Harem", "Ecchi", "Music", "Cooking", "Medical", "Crime", "Tragedy", "Academy", "Acting",
            "Adult", "Aliens", "Animals", "Anthology", "Avant Garde", "Award Winning", "BDSM", "Boys Love",
            "Bully", "Business", "Child Abuse", "Child Neglect", "Comic", "Crossdressing", "Cultivation",
            "Delinquents", "Demons", "Difficult Childhood", "Doujinshi", "Erotica", "Female Protagonist",
            "Femdom", "Futanari", "Gender Bender", "Genderswap", "Ghosts", "Girls Love", "Gore", "Gyaru",
            "Hentai", "Hunters", "Idol", "Incest", "Loli", "Lolicon", "Mafia", "Magic", "Mahou Shoujo",
            "Manga", "Manhua", "Manhwa", "Mature", "Medieval Era", "MILF", "Military", "Monster Girls",
            "Monsters", "Murim", "Myth", "Necromancer", "Ninja", "Nobility", "Office Romance",
            "Office Worker", "One Shot", "Otome", "Overpowered", "Philosophical", "Playboy", "Police",
            "Politics", "Post-Apocalyptic", "Regression", "Reincarnation", "Revenge", "Reverse Harem",
            "Royalty", "Samurai", "Shota", "Shotacon", "Shoujo Ai", "Shounen Ai", "Smut", "Superhero",
            "Survival", "System", "Time Travel", "Traditional Games", "Uncensored", "Vampires",
            "Video Games", "Villainess", "Virtual Reality", "War", "Webtoon", "Wuxia", "Yaoi", "Yuri",
            "Zombies"
        )

        private const val NSFW_PLACEHOLDER = "https://fakeimg.cnbattle.com/400x600/?text=NSFW"
    }
}
