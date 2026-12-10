package tsuki.site.id

import tsuki.MangaLoaderContext
import tsuki.MangaSourceParser
import tsuki.config.ConfigKey
import tsuki.core.PagedMangaParser
import tsuki.network.UserAgents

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

import tsuki.util.LinkResolver
import tsuki.util.generateUid
import tsuki.util.nullIfEmpty
import tsuki.util.oneOrThrowIfMany
import tsuki.util.parseJson
import tsuki.util.parseSafe
import tsuki.util.toAbsoluteUrl
import tsuki.util.urlBuilder
import tsuki.util.json.getBooleanOrDefault
import tsuki.util.json.getFloatOrDefault
import tsuki.util.json.getIntOrDefault
import tsuki.util.json.getStringOrNull
import tsuki.util.json.mapJSONNotNull
import tsuki.util.json.mapJSONNotNullToSet
import tsuki.util.json.toStringSet
import tsuki.util.suspendlazy.suspendLazy

import okhttp3.HttpUrl
import okhttp3.Interceptor
import okhttp3.Response
import org.json.JSONArray
import org.jsoup.Jsoup
import java.text.SimpleDateFormat
import java.util.EnumSet
import java.util.Locale
import java.util.TimeZone

@MangaSourceParser("IKIRU", "Ikiru", "id")
internal class Ikiru(context: MangaLoaderContext) :
    PagedMangaParser(context, MangaParserSource.IKIRU, 21) {

    override val configKeyDomain = ConfigKey.Domain("v2.ikiru.wtf")
    override val userAgentKey = ConfigKey.UserAgent(UserAgents.CHROME_DESKTOP)

    override fun onCreateConfig(keys: MutableCollection<ConfigKey<*>>) {
        super.onCreateConfig(keys)
        keys.add(userAgentKey)
    }

    override fun intercept(chain: Interceptor.Chain): Response {
        val request = chain.request()
        val builder = request.newBuilder()
        if (request.header("User-Agent") == null) {
            builder.header("User-Agent", config[userAgentKey])
        }
        if (request.header("Referer") == null) {
            builder.header("Referer", "https://$domain/")
        }
        return chain.proceed(builder.build())
    }

    override val availableSortOrders: Set<SortOrder> = EnumSet.of(
        SortOrder.POPULARITY,
        SortOrder.UPDATED,
        SortOrder.RATING,
        SortOrder.ALPHABETICAL,
        SortOrder.ALPHABETICAL_DESC,
    )

    override val filterCapabilities: MangaListFilterCapabilities
        get() = MangaListFilterCapabilities(
            isSearchSupported = true,
            isSearchWithFiltersSupported = true,
            isMultipleTagsSupported = true,
            isTagsExclusionSupported = true,
            isAuthorSearchSupported = false,
        )

    private val availableTags = suspendLazy(initializer = ::fetchTags)

    private suspend fun fetchTags(): Set<MangaTag> = runCatching {
        val url = urlBuilder().apply {
            addPathSegment("api")
            addPathSegment("v1")
            addPathSegment("genres")
        }.build()
        val json = webClient.httpGet(url).parseJson()
        if (!json.getBooleanOrDefault("success", false)) return@runCatching emptySet()
        val dataArray = json.optJSONArray("data") ?: return@runCatching emptySet()

        dataArray.mapJSONNotNullToSet { item ->
            val slug = item.getStringOrNull("slug") ?: return@mapJSONNotNullToSet null
            val name = item.getStringOrNull("name") ?: slug
            MangaTag(key = slug, title = name, source = source)
        }
    }.getOrDefault(emptySet())

    override suspend fun getFilterOptions(): MangaListFilterOptions {
        return MangaListFilterOptions(
            availableTags = availableTags.get(),
            availableStates = EnumSet.of(
                MangaState.ONGOING,
                MangaState.FINISHED,
            ),
            availableContentTypes = EnumSet.of(
                ContentType.MANGA,
                ContentType.MANHWA,
                ContentType.MANHUA,
            ),
        )
    }

    override suspend fun getListPage(page: Int, order: SortOrder, filter: MangaListFilter): List<Manga> {
        val url = urlBuilder().apply {
            addPathSegment("api")
            addPathSegment("v1")
            addPathSegment("series")
            addQueryParameter("page", page.toString())

            if (!filter.query.isNullOrEmpty()) {
                addQueryParameter("q", filter.query!!.trim())
            }

            if (filter.tags.isNotEmpty()) {
                addQueryParameter("genre", filter.tags.joinToString(",") { it.key })
            }
            if (filter.tagsExclude.isNotEmpty()) {
                addQueryParameter("exclude", filter.tagsExclude.joinToString(",") { it.key })
            }

            filter.types.oneOrThrowIfMany()?.let { type ->
                val typeParam = when (type) {
                    ContentType.MANGA -> "Manga"
                    ContentType.MANHWA -> "Manhwa"
                    ContentType.MANHUA -> "Manhua"
                    else -> null
                }
                if (typeParam != null) addQueryParameter("type", typeParam)
            }

            filter.states.oneOrThrowIfMany()?.let { state ->
                val statusParam = when (state) {
                    MangaState.ONGOING -> "Ongoing"
                    MangaState.FINISHED -> "Completed"
                    else -> null
                }
                if (statusParam != null) addQueryParameter("status", statusParam)
            }

            addQueryParameter(
                "sort",
                when (order) {
                    SortOrder.POPULARITY -> "popular"
                    SortOrder.UPDATED -> "update"
                    SortOrder.ALPHABETICAL -> "title"
                    SortOrder.ALPHABETICAL_DESC -> "title"
                    SortOrder.RATING -> "rating"
                    else -> "popular"
                },
            )
        }.build()

        val json = webClient.httpGet(url).parseJson()
        if (!json.getBooleanOrDefault("success", false)) return emptyList()
        val dataArray = json.optJSONArray("data") ?: return emptyList()

        return dataArray.mapJSONNotNull { item ->
            val slug = item.getStringOrNull("slug") ?: return@mapJSONNotNull null
            val relativeUrl = "/manga/$slug"
            Manga(
                id = generateUid(relativeUrl),
                title = item.getStringOrNull("title") ?: slug,
                altTitles = emptySet(),
                url = relativeUrl,
                publicUrl = "/series/$slug".toAbsoluteUrl(domain),
                rating = RATING_UNKNOWN,
                contentRating = null,
                coverUrl = item.getStringOrNull("coverUrl"),
                tags = emptySet(),
                state = null,
                authors = emptySet(),
                source = source,
            )
        }
    }

    override suspend fun getDetails(manga: Manga): Manga {
        val slug = manga.url.substringAfterLast("/")
        val url = urlBuilder().apply {
            addPathSegment("api")
            addPathSegment("v1")
            addPathSegment("series")
            addPathSegment(slug)
        }.build()

        val json = webClient.httpGet(url).parseJson()
        if (!json.getBooleanOrDefault("success", false)) return manga
        val data = json.optJSONObject("data") ?: return manga

        val title = data.getStringOrNull("title") ?: manga.title

        val altTitles = data.optJSONArray("altTitles")
            ?.toStringSet()
            .orEmpty()
            .filterNot { it.equals(title, ignoreCase = true) }
            .toSet()

        val status = when (data.getStringOrNull("status")?.lowercase(Locale.ROOT)) {
            "ongoing" -> MangaState.ONGOING
            "completed" -> MangaState.FINISHED
            "hiatus" -> MangaState.PAUSED
            "cancelled", "canceled" -> MangaState.ABANDONED
            else -> null
        }

        val synopsis = data.getStringOrNull("synopsis")?.let {
            if (it.contains('<') && it.contains('>')) Jsoup.parse(it).text().nullIfEmpty() else it
        }

        val author = data.getStringOrNull("author")
        val artist = data.getStringOrNull("artist")
        val authors = setOfNotNull(author, artist).filter { it.isNotBlank() }.toSet()

        val coverUrl = data.getStringOrNull("coverUrl") ?: manga.coverUrl

        val genreNames = data.optJSONArray("genreNames")?.toStringSet().orEmpty()
        val tags = genreNames.mapTo(mutableSetOf()) {
            MangaTag(key = it, title = it, source = source)
        }.takeUnless { it.isEmpty() } ?: manga.tags

        val chaptersArray = data.optJSONArray("chapters") ?: JSONArray()
        val chapters = (0 until chaptersArray.length()).mapNotNull { i ->
            val ch = chaptersArray.optJSONObject(i) ?: return@mapNotNull null
            val number = ch.getFloatOrDefault("chapterNumber", (i + 1).toFloat())
            val numberStr = if (number % 1.0f == 0.0f) number.toInt().toString() else number.toString()
            val relUrl = "/manga/$slug/chapter-$numberStr"
            val rawTitle = ch.getStringOrNull("title")
            val displayTitle = cleanChapterName(rawTitle, numberStr)
            val uploadDate = parseDate(ch.getStringOrNull("publishedAt"))

            MangaChapter(
                id = generateUid(relUrl),
                url = relUrl,
                title = displayTitle,
                number = number,
                volume = 0,
                uploadDate = uploadDate,
                scanlator = null,
                branch = null,
                source = source,
            )
        }.sortedBy { it.number }

        return manga.copy(
            title = title,
            altTitles = altTitles,
            rating = manga.rating,
            contentRating = manga.contentRating,
            coverUrl = coverUrl,
            description = synopsis,
            tags = tags,
            state = status,
            authors = authors,
            chapters = chapters,
        )
    }

    override suspend fun getPages(chapter: MangaChapter): List<MangaPage> {
        val slug = chapter.url.substringBefore("/chapter-").substringAfterLast("/")
        val numberStr = chapter.url.substringAfterLast("/chapter-")
        val url = urlBuilder().apply {
            addPathSegment("api")
            addPathSegment("v1")
            addPathSegment("series")
            addPathSegment(slug)
            addPathSegment("chapters")
            addPathSegment(numberStr)
        }.build()

        val json = webClient.httpGet(url).parseJson()
        if (!json.getBooleanOrDefault("success", false)) return emptyList()
        val data = json.optJSONObject("data") ?: return emptyList()
        val pagesArray = data.optJSONArray("pages") ?: return emptyList()

        return (0 until pagesArray.length()).mapNotNull { i ->
            val page = pagesArray.optJSONObject(i) ?: return@mapNotNull null
            val imgUrl = page.getStringOrNull("imageUrl")?.takeIf { it.isNotBlank() }
                ?: return@mapNotNull null
            val pageNumber = page.getIntOrDefault("pageNumber", i)
            Triple(pageNumber, imgUrl, i)
        }
            .sortedBy { it.first }
            .map { (pageNumber, imgUrl, _) ->
                MangaPage(
                    id = generateUid("${chapter.url}#$pageNumber"),
                    url = imgUrl,
                    preview = null,
                    source = source,
                )
            }
    }

    override suspend fun resolveLink(resolver: LinkResolver, link: HttpUrl): Manga? {
        val segments = link.pathSegments.filter { it.isNotEmpty() }
        if (segments.size < 2 || segments[0] !in listOf("series", "manga")) return null
        val slug = segments[1]
        val relativeUrl = "/manga/$slug"
        return getDetails(
            Manga(
                id = generateUid(relativeUrl),
                title = slug,
                altTitles = emptySet(),
                url = relativeUrl,
                publicUrl = "/series/$slug".toAbsoluteUrl(domain),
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
    
    private fun cleanChapterName(rawTitle: String?, numberStr: String): String {
        val match = CHAPTER_TITLE_REGEX.findAll(rawTitle.orEmpty()).lastOrNull()
            ?: return "Chapter $numberStr"
        val matched = match.value
        return if (matched.startsWith("chapter", ignoreCase = true)) {
            "Chapter${matched.substring(7)}"
        } else {
            matched
        }
    }

    private fun parseDate(dateStr: String?): Long {
        if (dateStr.isNullOrEmpty()) return 0L
        val fullFormat = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.US).apply {
            timeZone = TimeZone.getTimeZone("UTC")
        }
        fullFormat.parseSafe(dateStr).takeIf { it != 0L }?.let { return it }
        val shortFormat = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US).apply {
            timeZone = TimeZone.getTimeZone("UTC")
        }
        return shortFormat.parseSafe(dateStr)
    }

    companion object {
        private val CHAPTER_TITLE_REGEX = Regex(
            """(Chapter\s*[\d.]+(?:\s*[:\-].*)?)""",
            RegexOption.IGNORE_CASE,
        )
    }
}
