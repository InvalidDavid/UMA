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

import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.EnumSet
import java.util.Locale
import okhttp3.HttpUrl
import okhttp3.Interceptor
import okhttp3.Response

internal abstract class MangaKParser(
    context: MangaLoaderContext,
    source: MangaParserSource,
    domain: String
) : PagedMangaParser(context, source, pageSize = 24) {

    override val configKeyDomain = ConfigKey.Domain(domain)

    private val apiUrl: String get() = "https://api.$domain"

    private val dateFormat = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss", Locale.US)

    override fun onCreateConfig(keys: MutableCollection<ConfigKey<*>>) {
        super.onCreateConfig(keys)
        keys.add(userAgentKey)
    }

    override fun intercept(chain: Interceptor.Chain): Response {
        val request = chain.request()
        val response = chain.proceed(request)
        if (!response.isSuccessful && request.url.host.matches(IMAGE_FALLBACK_REGEX)) {
            response.close()
            val newUrl = request.url.newBuilder().host(FALLBACK_IMAGE_HOST).build()
            return chain.proceed(request.newBuilder().url(newUrl).build())
        }
        return response
    }

    override val availableSortOrders: Set<SortOrder> = EnumSet.of(
        SortOrder.UPDATED,
        SortOrder.NEWEST,
        SortOrder.RATING,
        SortOrder.POPULARITY,
        SortOrder.POPULARITY_TODAY,
        SortOrder.POPULARITY_WEEK,
        SortOrder.POPULARITY_MONTH,
        SortOrder.ALPHABETICAL,
    )

    override val filterCapabilities: MangaListFilterCapabilities
        get() = MangaListFilterCapabilities(
            isSearchSupported = true,
            isSearchWithFiltersSupported = true,
            isMultipleTagsSupported = true,
            isTagsExclusionSupported = true,
            isAuthorSearchSupported = true
        )

    override suspend fun getFilterOptions() = MangaListFilterOptions(
        availableTags = fetchTags(),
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
        val allExcludedTags = filter.tagsExclude.map { it.key }.toMutableSet()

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

            filter.query?.trim()?.takeIf { it.isNotEmpty() }?.let { q ->
                val cleaned = q
                    .filter { it.isLetterOrDigit() || it == ' ' }
                    .trim()
                    .take(50)
                if (cleaned.isNotEmpty()) {
                    append("&q=")
                    append(cleaned.urlEncoded())
                }
            }

            filter.author?.trim()?.takeIf { it.isNotEmpty() }?.let { author ->
                append("&author=")
                append(author.urlEncoded())
            }

            if (filter.tags.isNotEmpty()) {
                append("&genres=")
                append(filter.tags.joinToString(",") { it.key })
            }

            if (allExcludedTags.isNotEmpty()) {
                append("&exclude=")
                append(allExcludedTags.joinToString(","))
            }

            filter.types.oneOrThrowIfMany()?.let {
                append("&type=")
                append(
                    when (it) {
                        ContentType.MANGA -> "manga"
                        ContentType.MANHWA -> "manhwa"
                        ContentType.MANHUA -> "manhua"
                        else -> return@let
                    },
                )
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
                append("&demographic=")
                append(
                    when (it) {
                        Demographic.SHOUJO -> "shoujo"
                        Demographic.SEINEN -> "seinen"
                        Demographic.SHOUNEN -> "shounen"
                        Demographic.JOSEI -> "josei"
                        else -> return@let
                    },
                )
            }

            filter.states.oneOrThrowIfMany()?.let {
                append("&status=")
                append(
                    when (it) {
                        MangaState.ONGOING -> "ongoing"
                        MangaState.FINISHED -> "completed"
                        MangaState.PAUSED -> "hiatus"
                        MangaState.ABANDONED -> "cancelled"
                        else -> return@let
                    },
                )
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

    override suspend fun getDetails(manga: Manga): Manga = coroutineScope {
        val json = webClient.httpGet("$apiUrl/titles/${manga.url}").parseJson()
            .getJSONObject("data").getJSONObject("title")

        val cv = json.optLong("cv")
        val chaptersDeferred = async { fetchChapters(manga.url, cv) }

        val authors = json.optJSONArray("authors")?.mapJSONNotNullToSet {
            it.optString("name").nullIfEmpty()
        }.orEmpty()
        val artists = json.optJSONArray("artists")?.mapJSONNotNullToSet {
            it.optString("name").nullIfEmpty()
        }.orEmpty()

        val contentRating = json.optString("content_rating").nullIfEmpty()?.let {
            when (it) {
                "safe" -> ContentRating.SAFE
                "suggestive" -> ContentRating.SUGGESTIVE
                "erotica", "pornographic" -> ContentRating.ADULT
                else -> null
            }
        }

        manga.copy(
            title = json.optString("name").nullIfEmpty() ?: manga.title,
            altTitles = json.parseAltTitles().ifEmpty { manga.altTitles },
            description = json.optString("summary").nullIfEmpty() ?: manga.description,
            tags = json.parseTags().ifEmpty { manga.tags },
            authors = authors + artists,
            state = json.optString("status").toMangaState() ?: manga.state,
            rating = json.optDouble("rating", 0.0).toRating(),
            contentRating = contentRating ?: manga.contentRating,
            chapters = chaptersDeferred.await(),
        )
    }

    private suspend fun fetchChapters(id: String, cv: Long): List<MangaChapter> {
        val json = webClient.httpGet("$apiUrl/titles/$id/chapters?cv=$cv").parseJson()
        val chapters = json.getJSONObject("data").getJSONArray("chapters").mapJSON { it }
        val total = chapters.size
        return chapters.mapIndexed { index, chapter ->
            MangaChapter(
                id = generateUid(chapter.getString("id")),
                title = chapter.optString("name").nullIfEmpty(),
                number = chapter.optDouble("chapter_number", Double.NaN)
                    .takeUnless { it.isNaN() }
                    ?.toFloat()
                    ?: (total - index).toFloat(),
                volume = 0,
                url = chapter.getString("url"),
                scanlator = null,
                uploadDate = dateFormat.parseSafe(chapter.optString("updated_at").substringBefore('.')),
                branch = null,
                source = source,
            )
        }.reversed()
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
        val images = JSONObject(raw)
            .getJSONObject("props")
            .getJSONObject("pageProps")
            .getJSONObject("initialChapter")
            .getJSONArray("images")
        return (0 until images.length()).map { i ->
            val imageUrl = images.getString(i)
            MangaPage(
                id = generateUid(imageUrl),
                url = imageUrl,
                preview = null,
                source = source,
            )
        }
    }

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
        private val IMAGE_FALLBACK_REGEX = Regex("rx\\.qvzr[a-z]\\.org")
    }
}
