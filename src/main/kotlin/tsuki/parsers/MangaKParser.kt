package tsuki.parsers

import tsuki.MangaLoaderContext
import tsuki.config.ConfigKey
import tsuki.core.PagedMangaParser
import tsuki.exception.ParseException

import tsuki.model.ContentRating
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

import tsuki.util.LinkResolver
import tsuki.util.generateUid
import tsuki.util.nullIfEmpty
import tsuki.util.oneOrThrowIfMany
import tsuki.util.parseHtml
import tsuki.util.parseJson
import tsuki.util.parseSafe
import tsuki.util.toTitleCase
import tsuki.util.urlEncoded
import tsuki.util.json.mapJSON
import tsuki.util.json.mapJSONNotNullToSet
import tsuki.util.json.mapJSONToSet

import org.json.JSONObject
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.EnumSet
import java.util.Locale
import java.util.TimeZone
import okhttp3.Interceptor
import okhttp3.Response
import okhttp3.HttpUrl

internal abstract class MangaKParser(
    context: MangaLoaderContext,
    source: MangaParserSource,
    domain: String
) : PagedMangaParser(context, source, pageSize = 24) {

    override val configKeyDomain = ConfigKey.Domain(domain)

    private val apiUrl: String get() = "https://api.$domain"

    override fun onCreateConfig(keys: MutableCollection<ConfigKey<*>>) {
        super.onCreateConfig(keys)
        keys.add(userAgentKey)
    }

    override fun intercept(chain: Interceptor.Chain): Response {
        val request = chain.request()
        if (!request.url.host.matches(IMAGE_FALLBACK_REGEX)) {
            return chain.proceed(request)
        }
        val urls = listOf(
            request.url,
            request.url.newBuilder().setQueryParameter("v", "1").build(),
            request.url.newBuilder().host(FALLBACK_IMAGE_HOST).build(),
        )
        for (url in urls.dropLast(1)) {
            val response = try {
                chain.proceed(request.newBuilder().url(url).build())
            } catch (e: IOException) {
                if (chain.call().isCanceled()) throw e
                continue
            }
            if (response.isSuccessful) return response
            response.close()
        }
        return chain.proceed(request.newBuilder().url(urls.last()).build())
    }

    override val availableSortOrders: Set<SortOrder> = EnumSet.of(
        SortOrder.UPDATED,
        SortOrder.NEWEST,
        SortOrder.RATING,
        SortOrder.POPULARITY,
        SortOrder.POPULARITY_TODAY,
        SortOrder.POPULARITY_WEEK,
        SortOrder.POPULARITY_MONTH,
        // SortOrder.ALPHABETICAL,
    )

    override val filterCapabilities = MangaListFilterCapabilities(
        isSearchSupported = true,
        isSearchWithFiltersSupported = true,
        isMultipleTagsSupported = true,
        isTagsExclusionSupported = true,
        isAuthorSearchSupported = true,
    )

    override suspend fun getFilterOptions() = MangaListFilterOptions(
        availableTags = fetchTags(),
        availableStates = EnumSet.of(
            MangaState.ONGOING,
            MangaState.FINISHED,
            MangaState.PAUSED,
            MangaState.ABANDONED
        ),
        availableContentTypes = EnumSet.of(
            ContentType.MANGA,
            ContentType.MANHWA,
            ContentType.MANHUA,
        ),
        availableDemographics = EnumSet.of(
            Demographic.SHOUJO,
            Demographic.SEINEN,
            Demographic.SHOUNEN,
            Demographic.JOSEI,
        ),
        availableContentRating = EnumSet.of(
            ContentRating.SAFE,
            ContentRating.SUGGESTIVE,
            ContentRating.ADULT,
        ),
    )

    private suspend fun fetchTags(): Set<MangaTag> {
        val json = webClient.httpGet("$apiUrl/genres").parseJson()
        return json.getJSONObject("data").getJSONArray("items").mapJSONToSet { item ->
            MangaTag(
                title = item.getString("name").toTitleCase(sourceLocale),
                key = item.getString("slug"),
                source = source,
            )
        }
    }

    override suspend fun getListPage(page: Int, order: SortOrder, filter: MangaListFilter): List<Manga> {
        val url = buildString {
            append(apiUrl)
            append("/titles/search?page=")
            append(page)
            append("&limit=")
            append(pageSize)

            if (filter.query.isNullOrBlank()) {
                when (order) {
                    SortOrder.POPULARITY -> append("&sort=views")
                    SortOrder.POPULARITY_TODAY -> append("&sort=views_today")
                    SortOrder.POPULARITY_WEEK -> append("&sort=views_7days")
                    SortOrder.POPULARITY_MONTH -> append("&sort=views_30days")
                    SortOrder.UPDATED -> append("&sort=latest")
                    SortOrder.NEWEST -> append("&sort=newest")
                    SortOrder.RATING -> append("&sort=rating")
                    SortOrder.ALPHABETICAL -> append("&sort=alphabetical")
                    else -> append("&sort=latest")
                }
            }

            filter.query?.trim()?.take(QUERY_LENGTH_LIMIT)?.takeIf { it.isNotEmpty() }?.let { q ->
                append("&q=")
                append(q.urlEncoded())
            }

            filter.author?.toSlug()?.takeIf { it.isNotEmpty() }?.let { author ->
                append("&author=")
                append(author.urlEncoded())
            }

            if (filter.tags.isNotEmpty()) {
                append("&genres=")
                append(filter.tags.joinToString(",") { it.key })
            }

            if (filter.tagsExclude.isNotEmpty()) {
                append("&exclude=")
                append(filter.tagsExclude.joinToString(",") { it.key })
            }

            filter.types.oneOrThrowIfMany()?.let {
                val value = when (it) {
                    ContentType.MANGA -> "manga"
                    ContentType.MANHWA -> "manhwa"
                    ContentType.MANHUA -> "manhua"
                    else -> return@let
                }
                append("&type=")
                append(value)
            }

            filter.contentRating.oneOrThrowIfMany()?.let {
                append("&content_rating=")
                append(
                    when (it) {
                        ContentRating.SAFE -> "safe"
                        ContentRating.SUGGESTIVE -> "suggestive"
                        ContentRating.ADULT -> "pornographic"
                    },
                )
            }

            filter.demographics.oneOrThrowIfMany()?.let {
                val value = when (it) {
                    Demographic.SHOUJO -> "shoujo"
                    Demographic.SEINEN -> "seinen"
                    Demographic.SHOUNEN -> "shounen"
                    Demographic.JOSEI -> "josei"
                    else -> return@let
                }
                append("&demographic=")
                append(value)
            }

            filter.states.oneOrThrowIfMany()?.let {
                val value = when (it) {
                    MangaState.ONGOING -> "ongoing"
                    MangaState.FINISHED -> "completed"
                    else -> return@let
                }
                append("&status=")
                append(value)
            }
        }

        val json = webClient.httpGet(url).parseJson()
        return json.getJSONObject("data").getJSONArray("items").mapJSON { item ->
            item.toManga()
        }
    }

    private fun JSONObject.toManga(): Manga {
        val relativeUrl = getString("url")
        return Manga(
            id = generateUid(getString("id")),
            title = getString("name"),
            altTitles = parseAltTitles(),
            url = getString("id"),
            publicUrl = "https://$domain$relativeUrl",
            rating = optDouble("rating", 0.0).toRating(),
            contentRating = optString("content_rating").nullIfEmpty().toContentRating(),
            coverUrl = optString("cover").nullIfEmpty(),
            tags = parseTags(),
            state = optString("status").toMangaState(),
            authors = emptySet(),
            description = optString("summary").nullIfEmpty(),
            source = source,
        )
    }

    private fun String?.toContentRating() = when (this) {
        "safe" -> ContentRating.SAFE
        "suggestive" -> ContentRating.SUGGESTIVE
        "erotica", "pornographic" -> ContentRating.ADULT
        else -> null
    }

    private fun JSONObject.parseAltTitles(): Set<String> {
        val result = mutableSetOf<String>()
        optJSONArray("alt_names")?.let { arr ->
            for (i in 0 until arr.length()) {
                arr.optJSONObject(i)?.optString("name")?.nullIfEmpty()?.let { result.add(it) }
            }
        }
        optString("alt_name").nullIfEmpty()?.let { result.add(it) }
        return result
    }

    private fun JSONObject.parseTags(): Set<MangaTag> =
        optJSONArray("genres")?.mapJSONNotNullToSet { genre ->
            val slug = genre.optString("slug").nullIfEmpty() ?: return@mapJSONNotNullToSet null
            MangaTag(genre.getString("name").toTitleCase(sourceLocale), slug, source)
        }.orEmpty()

    override suspend fun getDetails(manga: Manga): Manga {
        val json = webClient.httpGet("$apiUrl/titles/${manga.url}").parseJson()
            .getJSONObject("data").getJSONObject("title")

        val authors = json.optJSONArray("authors")?.mapJSONNotNullToSet {
            it.optString("name").nullIfEmpty()
        }.orEmpty()
        val artists = json.optJSONArray("artists")?.mapJSONNotNullToSet {
            it.optString("name").nullIfEmpty()
        }.orEmpty()

        return manga.copy(
            title = json.optString("name").nullIfEmpty() ?: manga.title,
            altTitles = json.parseAltTitles().ifEmpty { manga.altTitles },
            description = json.optString("summary").nullIfEmpty() ?: manga.description,
            tags = json.parseTags().ifEmpty { manga.tags },
            authors = authors + artists,
            state = json.optString("status").toMangaState() ?: manga.state,
            rating = json.optDouble("rating", 0.0).toRating(),
            contentRating = json.optString("content_rating").nullIfEmpty().toContentRating() ?: manga.contentRating,
            chapters = fetchChapters(manga.url, json.optLong("cv")),
        )
    }

    private suspend fun fetchChapters(id: String, cv: Long): List<MangaChapter> {
        val json = webClient.httpGet("$apiUrl/titles/$id/chapters?cv=$cv").parseJson()
        val chaptersArray = json.getJSONObject("data").getJSONArray("chapters")
        val total = chaptersArray.length()
        val dateFormat = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss", Locale.US).apply {
            timeZone = TimeZone.getTimeZone("UTC")
        }
        val result = ArrayList<MangaChapter>(total)
        for (i in total - 1 downTo 0) {
            val chapter = chaptersArray.getJSONObject(i)
            result.add(
                MangaChapter(
                    id = generateUid(chapter.getString("id")),
                    title = chapter.optString("name").nullIfEmpty(),
                    number = chapter.optDouble("chapter_number", Double.NaN)
                        .takeUnless { it.isNaN() }
                        ?.toFloat()
                        ?: (total - i).toFloat(),
                    volume = 0,
                    url = chapter.getString("url"),
                    scanlator = null,
                    uploadDate = dateFormat.parseSafe(chapter.optString("updated_at").substringBefore('.')),
                    branch = null,
                    source = source,
                ),
            )
        }
        return result
    }

    // /titles/<id>-<slug>: the default resolver would keep the whole path as the url, and the API wants the id
    override suspend fun resolveLink(resolver: LinkResolver, link: HttpUrl): Manga? {
        val segments = link.pathSegments.filter { it.isNotEmpty() }
        if (segments.firstOrNull() != "titles") return null
        val id = segments.getOrNull(1)?.substringBefore('-')?.nullIfEmpty() ?: return null
        return webClient.httpGet("$apiUrl/titles/$id").parseJson()
            .getJSONObject("data").getJSONObject("title").toManga()
    }

    override suspend fun getPages(chapter: MangaChapter): List<MangaPage> {
        val doc = webClient.httpGet("https://$domain${chapter.url}").parseHtml()
        val raw = doc.selectFirst("script#__NEXT_DATA__")?.data()
            ?: throw ParseException("Cannot find chapter data", chapter.url)
        val initialChapter = JSONObject(raw)
            .getJSONObject("props")
            .getJSONObject("pageProps")
            .getJSONObject("initialChapter")
        val images = initialChapter.optJSONArray("images")?.let { arr ->
            (0 until arr.length()).mapNotNull { arr.optString(it).nullIfEmpty() }
        }?.ifEmpty { null }
            ?: initialChapter.optJSONArray("pages")?.let { arr ->
                (0 until arr.length()).mapNotNull { arr.optJSONObject(it)?.optString("url")?.nullIfEmpty() }
            }?.ifEmpty { null }
            ?: throw ParseException("Cannot find chapter pages", chapter.url)
        return images.map { imageUrl ->
            MangaPage(
                id = generateUid(imageUrl),
                url = imageUrl,
                preview = null,
                source = source,
            )
        }
    }

    private fun String.toSlug() = lowercase(Locale.US)
        .replace(SLUG_DROP_REGEX, "")
        .trim()
        .replace(WHITESPACE_REGEX, "-")

    private fun Double.toRating() = if (this > 0.0) (this / 5.0).toFloat() else RATING_UNKNOWN

    private fun String?.toMangaState() = when (this?.lowercase(Locale.US)) {
        "ongoing" -> MangaState.ONGOING
        "completed" -> MangaState.FINISHED
        "hiatus" -> MangaState.PAUSED
        "cancelled" -> MangaState.ABANDONED
        else -> null
    }

    companion object {
        private const val FALLBACK_IMAGE_HOST = "rx.rzyn.net"
        private const val QUERY_LENGTH_LIMIT = 50
        private val IMAGE_FALLBACK_REGEX = Regex("rx\\.qvzr[a-z]\\.org")
        private val SLUG_DROP_REGEX = Regex("[^a-z0-9\\s-]")
        private val WHITESPACE_REGEX = Regex("\\s+")
    }
}
