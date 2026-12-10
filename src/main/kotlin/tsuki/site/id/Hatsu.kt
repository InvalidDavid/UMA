package tsuki.site.id

import tsuki.MangaLoaderContext
import tsuki.MangaSourceParser
import tsuki.config.ConfigKey
import tsuki.core.PagedMangaParser
import tsuki.exception.ParseException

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
import tsuki.util.json.getBooleanOrDefault
import tsuki.util.json.getFloatOrDefault
import tsuki.util.json.getIntOrDefault
import tsuki.util.json.getStringOrNull
import tsuki.util.oneOrThrowIfMany
import tsuki.util.parseJson
import tsuki.util.toAbsoluteUrl

import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl

import org.json.JSONObject
import org.jsoup.Jsoup

import java.text.SimpleDateFormat
import java.util.EnumSet
import java.util.Locale
import java.util.TimeZone

@MangaSourceParser("HATSU", "Hatsu", "id")
internal class Hatsu(context: MangaLoaderContext) :
    PagedMangaParser(context, MangaParserSource.HATSU, 24) {

    override val configKeyDomain = ConfigKey.Domain("new.hatsu.to")

    private val apiUrl get() = "https://$domain/api"
    
    private val projectTagKey = "@project"

    override fun onCreateConfig(keys: MutableCollection<ConfigKey<*>>) {
        super.onCreateConfig(keys)
        keys.add(userAgentKey)
    }

    override val availableSortOrders: Set<SortOrder> = EnumSet.of(
        SortOrder.POPULARITY,
        SortOrder.POPULARITY_ASC,
        SortOrder.UPDATED,
        SortOrder.UPDATED_ASC,
        SortOrder.NEWEST,
        SortOrder.NEWEST_ASC,
        SortOrder.ALPHABETICAL,
        SortOrder.ALPHABETICAL_DESC,
    )

    override val filterCapabilities = MangaListFilterCapabilities(
        isSearchSupported = true,
        isMultipleTagsSupported = true,
        isTagsExclusionSupported = false,
        isSearchWithFiltersSupported = true,
    )

    @Volatile
    private var cachedTags: Set<MangaTag>? = null

    override suspend fun getFilterOptions(): MangaListFilterOptions {
        val genres = fetchGenres()
        return MangaListFilterOptions(
            availableTags = genres + MangaTag(
                key = projectTagKey,
                title = "Only Projects",
                source = source,
            ),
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

    private suspend fun fetchGenres(): Set<MangaTag> {
        cachedTags?.let { return it }
        val tags = runCatching {
            val url = "$apiUrl/user/genres".toHttpUrl()
            val data = webClient.httpGet(url.toString()).parseJson().requireData(url.toString())
            val arr = data.optJSONArray("allGenres") ?: return@runCatching emptySet()
            (0 until arr.length()).mapNotNull { i ->
                val jo = arr.optJSONObject(i) ?: return@mapNotNull null
                val id = jo.getStringOrNull("id")?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
                val name = jo.getStringOrNull("name")?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
                MangaTag(key = id, title = name, source = source)
            }.toSet()
        }.getOrDefault(emptySet())
        cachedTags = tags
        return tags
    }

    override suspend fun getListPage(page: Int, order: SortOrder, filter: MangaListFilter): List<Manga> {
        if (filter.tags.any { it.key == projectTagKey }) {
            val url = "$apiUrl/public/manga/project".toHttpUrl().newBuilder()
                .addQueryParameter("layout", "vertical")
                .addQueryParameter("page", page.toString())
                .addQueryParameter("limit", pageSize.toString())
                .build()
                .toString()
            val data = webClient.httpGet(url).parseJson().requireData(url)
            val arr = data.optJSONArray("project") ?: return emptyList()
            return (0 until arr.length()).mapNotNull { i ->
                arr.optJSONObject(i)?.let(::parseMangaItem)
            }
        }

        val builder = "$apiUrl/public/library/search".toHttpUrl().newBuilder()
            .addQueryParameter("page", page.toString())
            .addQueryParameter("limit", pageSize.toString())
        
        filter.query?.takeIf { it.isNotBlank() }?.let {
            builder.addQueryParameter("query", it.trim())
        }

        val (sortBy, sortDir) = order.toSortParams()
        builder.addQueryParameter("sortBy", sortBy)
        builder.addQueryParameter("sort", sortDir)

        filter.tags.forEach { tag ->
            if (tag.key != projectTagKey) {
                builder.addQueryParameter("genre", tag.key)
            }
        }

        filter.types.oneOrThrowIfMany()?.let { type ->
            val typeParam = when (type) {
                ContentType.MANGA -> "MANGA"
                ContentType.MANHWA -> "MANHWA"
                ContentType.MANHUA -> "MANHUA"
                else -> null
            }
            if (typeParam != null) builder.addQueryParameter("type", typeParam)
        }

        filter.states.oneOrThrowIfMany()?.let { state ->
            val statusParam = when (state) {
                MangaState.ONGOING -> "ONGOING"
                MangaState.FINISHED -> "COMPLETED"
                else -> null
            }
            if (statusParam != null) builder.addQueryParameter("status", statusParam)
        }

        val url = builder.build().toString()
        val data = webClient.httpGet(url).parseJson().requireData(url)
        val arr = data.optJSONArray("mangas") ?: return emptyList()
        return (0 until arr.length()).mapNotNull { i ->
            arr.optJSONObject(i)?.let(::parseMangaItem)
        }
    }

    private fun SortOrder.toSortParams(): Pair<String, String> = when (this) {
        SortOrder.POPULARITY -> "popular" to "desc"
        SortOrder.POPULARITY_ASC -> "popular" to "asc"
        SortOrder.UPDATED -> "updated" to "desc"
        SortOrder.UPDATED_ASC -> "updated" to "asc"
        SortOrder.NEWEST -> "created" to "desc"
        SortOrder.NEWEST_ASC -> "created" to "asc"
        SortOrder.ALPHABETICAL -> "title" to "asc"
        SortOrder.ALPHABETICAL_DESC -> "title" to "desc"
        else -> "popular" to "desc"
    }

    private fun parseMangaItem(jo: JSONObject): Manga? {
        val slug = jo.getStringOrNull("slug")?.takeIf { it.isNotBlank() } ?: return null
        val title = jo.getStringOrNull("title")?.takeIf { it.isNotBlank() } ?: return null
        val cover = jo.getStringOrNull("featuredImage")?.takeIf { it.isNotBlank() }
        val relUrl = "/manga/$slug"
        return Manga(
            id = generateUid(relUrl),
            title = title,
            altTitles = emptySet(),
            url = relUrl,
            publicUrl = relUrl.toAbsoluteUrl(domain),
            rating = RATING_UNKNOWN,
            contentRating = null,
            coverUrl = cover,
            tags = emptySet(),
            state = null,
            authors = emptySet(),
            source = source,
        )
    }

    override suspend fun getDetails(manga: Manga): Manga {
        val slug = manga.url.trimEnd('/').substringAfterLast("/")
        val url = "$apiUrl/public/manga/$slug"
        val data = webClient.httpGet(url).parseJson().requireData(url)

        val title = data.getStringOrNull("title")?.takeIf { it.isNotBlank() } ?: manga.title
        val cover = data.getStringOrNull("featuredImage")?.takeIf { it.isNotBlank() } ?: manga.coverUrl

        val description = data.getStringOrNull("description")?.let { html ->
            Jsoup.parse(html).text().takeIf { it.isNotBlank() }
        }

        val state = when (data.getStringOrNull("status")) {
            "ONGOING" -> MangaState.ONGOING
            "COMPLETED" -> MangaState.FINISHED
            "HIATUS" -> MangaState.PAUSED
            "CANCELLED" -> MangaState.ABANDONED
            else -> null
        }

        val metadata = data.optJSONObject("metadata")

        val author = metadata?.optJSONArray("author")?.let { arr ->
            (0 until arr.length()).mapNotNull { i ->
                arr.optJSONObject(i)?.getStringOrNull("name")?.takeIf { it.isNotBlank() }
            }.joinToString(", ").takeIf { it.isNotBlank() }
        }
        val artist = metadata?.optJSONArray("artist")?.let { arr ->
            (0 until arr.length()).mapNotNull { i ->
                arr.optJSONObject(i)?.getStringOrNull("name")?.takeIf { it.isNotBlank() }
            }.joinToString(", ").takeIf { it.isNotBlank() }
        }
        val authors = setOfNotNull(author, artist)

        val altTitles = metadata?.optJSONArray("alternateTitles")?.let { arr ->
            (0 until arr.length())
                .mapNotNull { i -> arr.optString(i).takeIf { s -> s.isNotBlank() } }
                .filterNot { it.equals(title, ignoreCase = true) }
                .toSet()
        }.orEmpty()

        val tags = metadata?.optJSONArray("genre")?.let { arr ->
            (0 until arr.length()).mapNotNull { i ->
                val name = arr.optJSONObject(i)
                    ?.getStringOrNull("name")
                    ?.takeIf { it.isNotBlank() }
                    ?: return@mapNotNull null
                MangaTag(key = name.lowercase(Locale.ROOT), title = name, source = source)
            }.toSet()
        }.orEmpty()

        val rating = metadata?.optDouble("score", 0.0)?.let { score ->
            if (score > 0.0) (score / 10.0).toFloat().coerceIn(0f, 1f) else RATING_UNKNOWN
        } ?: RATING_UNKNOWN

        val dateFormat = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss", Locale.ROOT).apply {
            timeZone = TimeZone.getTimeZone("UTC")
        }

        val chaptersArray = data.optJSONObject("chapters")?.optJSONArray("chapters")
        val chapters = chaptersArray?.let { arr ->
            (0 until arr.length()).mapNotNull { i ->
                val ch = arr.optJSONObject(i) ?: return@mapNotNull null
                val number = ch.getFloatOrDefault("number", 0f)
                val numberStr = number.toString().removeSuffix(".0")
                val relUrl = "/manga/$slug/chapter-$numberStr"
                val createdAt = ch.getStringOrNull("createdAt")
                val uploadDate = createdAt?.let {
                    runCatching { dateFormat.parse(it.substringBefore('.'))?.time }.getOrNull()
                } ?: 0L

                MangaChapter(
                    id = generateUid(relUrl),
                    title = "Chapter $numberStr",
                    number = number,
                    volume = 0,
                    url = relUrl,
                    uploadDate = uploadDate,
                    scanlator = null,
                    branch = null,
                    source = source,
                )
            }.sortedBy { it.number }
        }.orEmpty()

        return manga.copy(
            title = title,
            altTitles = altTitles,
            coverUrl = cover,
            description = description,
            authors = authors,
            tags = tags,
            state = state,
            rating = rating,
            chapters = chapters,
        )
    }

    override suspend fun getPages(chapter: MangaChapter): List<MangaPage> {
        val slug = chapter.url.substringAfter("/manga/").substringBeforeLast("/chapter-")
        val number = chapter.url.substringAfterLast("/chapter-")
        val url = "$apiUrl/public/chapter/$number".toHttpUrl().newBuilder()
            .addQueryParameter("mangaSlug", slug)
            .build()
            .toString()

        val data = webClient.httpGet(url).parseJson().requireData(url)
        val arr = data.optJSONArray("medias") ?: return emptyList()

        return (0 until arr.length())
            .mapNotNull { i ->
                val jo = arr.optJSONObject(i) ?: return@mapNotNull null
                val filePath = jo.getStringOrNull("filePath")?.takeIf { it.isNotBlank() }
                    ?: return@mapNotNull null
                val pageNumber = jo.getIntOrDefault("pageNumber", i)
                Triple(pageNumber, filePath, i)
            }
            .sortedBy { it.first }
            .map { (pageNumber, filePath, _) ->
                MangaPage(
                    id = generateUid("${chapter.url}#$pageNumber"),
                    url = filePath,
                    preview = null,
                    source = source,
                )
            }
    }

    override suspend fun resolveLink(resolver: LinkResolver, link: HttpUrl): Manga? {
        if (link.host != domain && !link.host.endsWith(".$domain")) return null
        if (link.pathSegments.firstOrNull() != "manga") return null
        val slug = link.pathSegments.getOrNull(1)?.takeIf { it.isNotEmpty() } ?: return null
        val relUrl = "/manga/$slug"
        return getDetails(
            Manga(
                id = generateUid(relUrl),
                title = slug,
                altTitles = emptySet(),
                url = relUrl,
                publicUrl = relUrl.toAbsoluteUrl(domain),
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

    private fun JSONObject.requireData(url: String): JSONObject {
        if (!getBooleanOrDefault("success", false)) {
            throw ParseException(
                getStringOrNull("message")?.takeIf { it.isNotBlank() } ?: "Request failed",
                url,
            )
        }
        return optJSONObject("data")
            ?: throw ParseException("Empty data in response", url)
    }
}
