package tsuki.site.en

import tsuki.MangaLoaderContext
import tsuki.MangaSourceParser
import tsuki.config.ConfigKey
import tsuki.core.PagedMangaParser

import tsuki.model.ContentRating
import tsuki.model.ContentType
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
import tsuki.model.YEAR_UNKNOWN

import tsuki.util.LinkResolver
import tsuki.util.generateUid
import tsuki.util.parseJson
import tsuki.util.oneOrThrowIfMany

import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.json.JSONArray
import org.json.JSONObject
import java.time.Instant
import java.util.EnumSet
import java.util.Locale

@MangaSourceParser("CHIKARI", "Chikari", "en")
class Chikari(context: MangaLoaderContext) :
    PagedMangaParser(context, MangaParserSource.CHIKARI, 36) {

    override val configKeyDomain = ConfigKey.Domain("chikari.moe")

    override val availableSortOrders: Set<SortOrder> = EnumSet.of(
        SortOrder.NEWEST,
        SortOrder.POPULARITY,
        SortOrder.ALPHABETICAL,
        SortOrder.UPDATED,
        SortOrder.RATING,
    )

    override val filterCapabilities = MangaListFilterCapabilities(
        isSearchSupported = true,
        isMultipleTagsSupported = true,
        isTagsExclusionSupported = true,
        isSearchWithFiltersSupported = true,
        isYearSupported = true,
    )

    private val tags by lazy {
        GENRES.entries.map { (slug, title) ->
            MangaTag(key = slug, title = title, source = source)
        }.toSet()
    }

    override suspend fun getFilterOptions() = MangaListFilterOptions(
        availableTags = tags,
        availableStates = EnumSet.of(
            MangaState.ONGOING,
            MangaState.FINISHED,
            MangaState.PAUSED,
            MangaState.ABANDONED,
        ),
        availableContentTypes = EnumSet.of(
            ContentType.MANGA,
            ContentType.MANHWA,
            ContentType.MANHUA,
            ContentType.OTHER,
        ),
        availableContentRating = EnumSet.of(ContentRating.SAFE, ContentRating.ADULT),
    )

    override suspend fun getListPage(page: Int, order: SortOrder, filter: MangaListFilter): List<Manga> {
        val offset = (page - 1) * pageSize
        val url = buildApiUrl(offset, order, filter)
        val response = webClient.httpGet(url).parseJson()
        return parseMangaList(response)
    }

    private fun buildApiUrl(offset: Int, order: SortOrder, filter: MangaListFilter): String {
        val sortParam = when (order) {
            SortOrder.NEWEST -> "added"
            SortOrder.POPULARITY -> "popular"
            SortOrder.ALPHABETICAL -> "title"
            SortOrder.UPDATED -> "updated"
            SortOrder.RATING -> "top_rated"
            else -> "popular"
        }

        return "https://$domain/api/series".toHttpUrl().newBuilder().apply {
            addQueryParameter("sort", sortParam)
            addQueryParameter("limit", pageSize.toString())
            addQueryParameter("offset", offset.toString())
            addQueryParameter("adult", (filter.contentRating.oneOrThrowIfMany() == ContentRating.ADULT).toString())

            filter.query?.takeIf { it.isNotBlank() }?.let { addQueryParameter("q", it) }
            filter.tags.forEach { addQueryParameter("genre", it.key) }
            filter.tagsExclude.forEach { addQueryParameter("genre_exclude", it.key) }
            filter.types.forEach { addQueryParameter("type", it.toQueryParam()) }
            filter.states.firstOrNull()?.let { addQueryParameter("status", it.toQueryParam()) }
            if (filter.year != YEAR_UNKNOWN) addQueryParameter("year", filter.year.toString())
        }.build().toString()
    }

    private fun parseMangaList(json: JSONObject): List<Manga> {
        val items = json.getJSONArray("items")
        return (0 until items.length()).mapNotNull { parseMangaItem(items.getJSONObject(it)) }
    }

    private fun parseMangaItem(item: JSONObject): Manga? {
        val slug = item.optString("slug").takeIf { it.isNotEmpty() } ?: return null
        val title = item.optString("title").takeIf { it.isNotEmpty() } ?: return null
        val url = "/series/$slug"
        return Manga(
            id = generateUid(slug),
            title = title,
            altTitles = emptySet(),
            url = url,
            publicUrl = url.toAbsoluteUrl(domain),
            rating = normalizeRating(item.optDouble("rating", 0.0)),
            contentRating = parseContentRating(item.optBoolean("is_nsfw", false)),
            coverUrl = item.optString("cover_url").takeIf { it.isNotEmpty() },
            tags = emptySet(),
            state = parseStatus(item.optString("status")),
            authors = emptySet(),
            source = source,
        )
    }

    override suspend fun resolveLink(resolver: LinkResolver, link: HttpUrl): Manga? {
        val segments = link.pathSegments
        if (segments.getOrNull(0) != "series") return null
        val slug = segments.getOrNull(1)?.takeIf { it.isNotBlank() } ?: return null
        val url = "/series/$slug"
        return getDetails(
            Manga(
                id = generateUid(slug),
                title = slug,
                altTitles = emptySet(),
                url = url,
                publicUrl = url.toAbsoluteUrl(domain),
                rating = RATING_UNKNOWN,
                contentRating = null,
                coverUrl = null,
                tags = emptySet(),
                state = null,
                authors = emptySet(),
                source = source,
            ),
        )
    }

    private val detailsCacheLock = Any()
    private val detailsCache = object : LinkedHashMap<String, Manga>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Manga>?): Boolean = size > 10
    }

    override suspend fun getDetails(manga: Manga): Manga {
        synchronized(detailsCacheLock) { detailsCache[manga.url]?.let { return it } }

        val result = try {
            coroutineScope {
                val slug = manga.url.substringAfterLast("/")
                val detailsJson = webClient.httpGet("https://$domain/api/series/$slug").parseJson()
                val data = detailsJson.optJSONObject("data") ?: detailsJson

                val chaptersDeferred = async { fetchChapters(slug, data) }

                val title = data.optString("title", manga.title)
                val cover = data.optString("cover_url").takeIf { it.isNotEmpty() } ?: manga.coverUrl
                val description = data.optString("description").takeIf { it.isNotEmpty() } ?: ""

                val allTags = mutableSetOf<MangaTag>()
                data.optJSONArray("genres")?.let { arr ->
                    for (i in 0 until arr.length()) {
                        val g = arr.optJSONObject(i) ?: continue
                        val gs = g.optString("slug")
                        val gn = g.optString("name")
                        if (gs.isNotBlank() && gn.isNotBlank()) {
                            allTags.add(MangaTag(key = gs, title = gn, source = source))
                        }
                    }
                }

                val authors = mutableSetOf<String>()
                data.optJSONArray("authors")?.let { arr ->
                    for (i in 0 until arr.length()) {
                        val a = arr.optJSONObject(i) ?: continue
                        a.optString("name").takeIf { it.isNotBlank() }?.let { authors.add(it) }
                    }
                }

                val altTitles = mutableSetOf<String>()
                data.optJSONArray("alt_titles")?.let { arr ->
                    for (i in 0 until arr.length()) {
                        arr.optString(i).takeIf { it.isNotBlank() }?.let { altTitles.add(it) }
                    }
                }

                manga.copy(
                    title = title,
                    coverUrl = cover,
                    description = description,
                    authors = authors,
                    tags = allTags,
                    altTitles = altTitles,
                    state = parseStatus(data.optString("status")),
                    rating = normalizeRating(data.optDouble("rating", 0.0)),
                    contentRating = parseContentRating(data.optBoolean("is_nsfw", false)),
                    chapters = chaptersDeferred.await(),
                )
            }
        } catch (_: Exception) {
            manga
        }

        synchronized(detailsCacheLock) { detailsCache[manga.url] = result }
        return result
    }

    private suspend fun fetchChapters(slug: String, detailsJson: JSONObject? = null): List<MangaChapter> {
        try {
            val limit = 200
            fun buildUrl(offset: Int) =
                "https://$domain/api/series/$slug/chapters".toHttpUrl().newBuilder()
                    .addQueryParameter("order", "desc")
                    .addQueryParameter("limit", limit.toString())
                    .addQueryParameter("offset", offset.toString())
                    .build()
                    .toString()

            val firstResponse = webClient.httpGet(buildUrl(0)).parseJson()
            val total = firstResponse.optInt("total", 0)

            val allDtos = mutableListOf<JSONObject>()
            firstResponse.optJSONArray("items")?.let { items ->
                for (i in 0 until items.length()) allDtos.add(items.getJSONObject(i))
            }

            val remainingOffsets = (allDtos.size until total step limit).toList()
            if (remainingOffsets.isNotEmpty()) {
                val pages = coroutineScope {
                    remainingOffsets.map { offset ->
                        async {
                            runCatching {
                                val response = webClient.httpGet(buildUrl(offset)).parseJson()
                                val items = response.optJSONArray("items") ?: return@runCatching emptyList()
                                (0 until items.length()).map { items.getJSONObject(it) }
                            }.getOrDefault(emptyList())
                        }
                    }.awaitAll()
                }
                pages.forEach { allDtos.addAll(it) }
            }

            if (allDtos.isNotEmpty()) {
                return allDtos
                    .flatMap { parseChapterDto(it, slug) }
                    .distinctBy { it.id }
                    .sortedBy { it.number }
            }
        } catch (_: Exception) {
        }

        if (detailsJson != null) {
            val allDtos = mutableListOf<JSONObject>()
            detailsJson.optJSONArray("chapters_head")?.let { arr ->
                for (i in 0 until arr.length()) allDtos.add(arr.getJSONObject(i))
            }
            detailsJson.optJSONArray("chapters_tail")?.let { arr ->
                for (i in 0 until arr.length()) allDtos.add(arr.getJSONObject(i))
            }
            return allDtos
                .flatMap { parseChapterDto(it, slug) }
                .distinctBy { it.id }
                .sortedBy { it.number }
        }
        return emptyList()
    }

    private fun parseChapterDto(dto: JSONObject, slug: String): List<MangaChapter> {
        val numberRaw = dto.opt("number")
        val number: Double? = if (numberRaw == null || numberRaw == JSONObject.NULL) null
        else dto.optDouble("number")
        val token = number?.toString()?.removeSuffix(".0") ?: "oneshot"
        val baseUrl = "/reader/$slug/$token"

        val displayTitle = if (number == null) "Oneshot" else "Chapter $token"

        val uploadDate = parseDate(dto.optString("created_at"))

        val scans = dto.optJSONArray("scans")
        if (scans == null || scans.length() == 0) {
            return listOf(
                MangaChapter(
                    id = generateUid("$slug-$token"),
                    url = baseUrl,
                    title = displayTitle,
                    number = number?.toFloat() ?: 0f,
                    volume = 0,
                    uploadDate = uploadDate,
                    scanlator = null,
                    branch = null,
                    source = source,
                )
            )
        }

        return (0 until scans.length()).mapNotNull { i ->
            val scan = scans.optJSONObject(i) ?: return@mapNotNull null
            val scanSlug = scan.optString("slug").takeIf { it.isNotBlank() } ?: return@mapNotNull null
            val scanName = scan.optString("name").takeIf { it.isNotBlank() }
            MangaChapter(
                id = generateUid("$slug-$token-$scanSlug"),
                url = "$baseUrl?scan=$scanSlug",
                title = displayTitle,
                number = number?.toFloat() ?: 0f,
                volume = 0,
                uploadDate = uploadDate,
                scanlator = scanName,
                branch = scanSlug,
                source = source,
            )
        }
    }

    override suspend fun getPages(chapter: MangaChapter): List<MangaPage> {
        try {
            val parsed = chapter.url.toAbsoluteUrl(domain).toHttpUrl()
            val segments = parsed.pathSegments
            // /reader/<slug>/<token>?scan=<scanSlug>
            if (segments.size < 3) return emptyList()
            val slug = segments[1]
            val token = segments[2]
            val scan = parsed.queryParameter("scan")

            val builder = "https://$domain/api/series/$slug/chapters/$token"
                .toHttpUrl().newBuilder()
            scan?.let { builder.addQueryParameter("scan", it) }

            val response = webClient.httpGet(builder.build().toString()).parseJson()
            val pagesArray = response.optJSONArray("pages") ?: return emptyList()

            return (0 until pagesArray.length()).map { i ->
                val url = pagesArray.getString(i)
                MangaPage(
                    id = generateUid(url),
                    url = url,
                    preview = null,
                    source = source,
                )
            }
        } catch (_: Exception) {
            return emptyList()
        }
    }

    override suspend fun getRelatedManga(seed: Manga): List<Manga> {
        try {
            val slug = seed.url.substringAfterLast("/")
            val response = webClient.httpGet("https://$domain/api/series/$slug/similar")
            val array = response.toJSONArray()
            return (0 until array.length()).mapNotNull { parseMangaItem(array.getJSONObject(it)) }
        } catch (_: Exception) {
            return emptyList()
        }
    }

    private fun okhttp3.Response.toJSONArray(): JSONArray {
        val body = body?.string()
            ?: throw tsuki.exception.ParseException("Empty response body", request.url.toString())
        return JSONArray(body)
    }

    private fun parseStatus(status: String?): MangaState? = when (status?.lowercase(Locale.ROOT)) {
        "releasing" -> MangaState.ONGOING
        "completed" -> MangaState.FINISHED
        "hiatus" -> MangaState.PAUSED
        "cancelled" -> MangaState.ABANDONED
        else -> null
    }

    private fun normalizeRating(rating: Double): Float =
        if (rating > 0) rating.toFloat() / 10f else RATING_UNKNOWN

    private fun parseContentRating(isNsfw: Boolean): ContentRating =
        if (isNsfw) ContentRating.ADULT else ContentRating.SAFE

    private fun parseDate(dateStr: String): Long =
        runCatching { Instant.parse(dateStr).toEpochMilli() }.getOrDefault(0L)

    private fun ContentType.toQueryParam(): String = when (this) {
        ContentType.MANGA -> "manga"
        ContentType.MANHWA -> "manhwa"
        ContentType.MANHUA -> "manhua"
        ContentType.OTHER -> "oel"
        else -> "manga"
    }

    private fun MangaState.toQueryParam(): String = when (this) {
        MangaState.ONGOING -> "releasing"
        MangaState.FINISHED -> "completed"
        MangaState.PAUSED -> "hiatus"
        MangaState.ABANDONED -> "cancelled"
        else -> "upcoming"
    }

    private fun String.toAbsoluteUrl(domain: String): String =
        if (startsWith("http")) this else "https://$domain$this"

    companion object {
        private val TITLE_PREFIX_REGEX = Regex(
            """^\s*(?:(?:chapter|ch\.?)\s*[\d.]+\s*[\p{Pd}:.]?\s*|[\d.]+\s*:\s*)""",
            RegexOption.IGNORE_CASE,
        )

        private val GENRES = mapOf(
            "action" to "Action",
            "adult" to "Adult",
            "adventure" to "Adventure",
            "award_winning" to "Award Winning",
            "boys_love" to "Boys Love",
            "comedy" to "Comedy",
            "doujinshi" to "Doujinshi",
            "drama" to "Drama",
            "ecchi" to "Ecchi",
            "erotica" to "Erotica",
            "fantasy" to "Fantasy",
            "gender_bender" to "Gender Bender",
            "girls_love" to "Girls Love",
            "gourmet" to "Gourmet",
            "harem" to "Harem",
            "historical" to "Historical",
            "horror" to "Horror",
            "josei" to "Josei",
            "mahou_shoujo" to "Mahou Shoujo",
            "martial_arts" to "Martial Arts",
            "mature" to "Mature",
            "mecha" to "Mecha",
            "music" to "Music",
            "mystery" to "Mystery",
            "psychological" to "Psychological",
            "romance" to "Romance",
            "school_life" to "School Life",
            "sci-fi" to "Sci-Fi",
            "seinen" to "Seinen",
            "shotacon" to "Shotacon",
            "shoujo" to "Shoujo",
            "shoujo_ai" to "Shoujo Ai",
            "shounen" to "Shounen",
            "shounen_ai" to "Shounen Ai",
            "slice_of_life" to "Slice of Life",
            "smut" to "Smut",
            "sports" to "Sports",
            "supernatural" to "Supernatural",
            "suspense" to "Suspense",
            "thriller" to "Thriller",
            "tragedy" to "Tragedy",
            "yaoi" to "Yaoi",
            "yuri" to "Yuri",
        )
    }
}
