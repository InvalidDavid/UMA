package tsuki.site.id.nsfw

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

import tsuki.util.LinkResolver
import tsuki.util.generateUid
import tsuki.util.parseJson

import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.json.JSONObject
import java.time.Instant
import java.util.EnumSet
import java.util.Locale

@MangaSourceParser("SEKTEDOUJIN", "SekteDoujin", "id", ContentType.HENTAI)
internal class SekteDoujin(context: MangaLoaderContext) :
    PagedMangaParser(context, MangaParserSource.SEKTEDOUJIN, pageSize = 15) {

    override val configKeyDomain = ConfigKey.Domain("sektedoujin.cc")

    override val availableSortOrders: Set<SortOrder> = EnumSet.of(SortOrder.UPDATED)

    override val filterCapabilities = MangaListFilterCapabilities(
        isSearchSupported = true,
        isSearchWithFiltersSupported = true,
    )

    override suspend fun getFilterOptions(): MangaListFilterOptions {
        val genres = webClient.httpGet("https://$domain/api/bootstrap").parseJson().optJSONArray("genres")
        val tags = LinkedHashSet<MangaTag>()
        if (genres != null) {
            for (i in 0 until genres.length()) {
                val name = genres.optJSONObject(i)?.optString("name")?.trim().orEmpty()
                if (name.isNotEmpty()) {
                    tags += MangaTag(name.replaceFirstChar { it.titlecase(Locale.ROOT) }, name, source)
                }
            }
        }
        return MangaListFilterOptions(
            availableTags = tags,
            availableStates = EnumSet.of(MangaState.ONGOING, MangaState.FINISHED, MangaState.PAUSED),
            availableContentTypes = EnumSet.of(
                ContentType.MANGA,
                ContentType.MANHWA,
                ContentType.MANHUA,
                ContentType.DOUJINSHI,
            ),
        )
    }

    override suspend fun getListPage(page: Int, order: SortOrder, filter: MangaListFilter): List<Manga> {
        val url = "https://$domain/api/latest".toHttpUrl().newBuilder().apply {
            addQueryParameter("page", page.toString())
            addQueryParameter("limit", pageSize.toString())
            filter.query?.trim()?.takeIf { it.isNotEmpty() }?.let { addQueryParameter("q", it) }
            filter.tags.firstOrNull()?.let { addQueryParameter("genre", it.key) }
            filter.types.firstOrNull()?.let { type ->
                when (type) {
                    ContentType.MANGA -> "Manga"
                    ContentType.MANHWA -> "Manhwa"
                    ContentType.MANHUA -> "Manhua"
                    ContentType.DOUJINSHI -> "Doujinshi"
                    else -> null
                }?.let { addQueryParameter("type", it) }
            }
            filter.states.firstOrNull()?.let { state ->
                when (state) {
                    MangaState.ONGOING -> "Ongoing"
                    MangaState.FINISHED -> "Completed"
                    MangaState.PAUSED -> "Hiatus"
                    else -> null
                }?.let { addQueryParameter("status", it) }
            }
        }.build()
        val json = webClient.httpGet(url).parseJson()
        if (page > json.optInt("totalPages", Int.MAX_VALUE)) return emptyList()
        val items = json.optJSONArray("items") ?: return emptyList()
        return (0 until items.length()).mapNotNull { i -> parseManga(items.getJSONObject(i)) }
    }

    private fun parseManga(obj: JSONObject): Manga? {
        val slug = obj.optString("slug").takeIf { it.isNotEmpty() } ?: return null
        val href = "/manga/$slug"
        return Manga(
            id = generateUid(href),
            title = obj.optString("title"),
            altTitles = setOfNotNull(obj.optString("alt_title").trim().takeIf { it.isNotEmpty() }),
            url = href,
            publicUrl = "https://$domain$href",
            rating = obj.optDouble("rating").takeIf { !it.isNaN() }?.let { (it / 10).toFloat() } ?: RATING_UNKNOWN,
            contentRating = ContentRating.ADULT,
            coverUrl = absoluteUrl(obj.optString("cover_image")),
            tags = parseGenres(obj.optString("genres")),
            state = parseState(obj.optString("status")),
            authors = setOfNotNull(obj.optString("author").trim().takeIf { it.isNotEmpty() }),
            source = source,
        )
    }

    override suspend fun resolveLink(resolver: LinkResolver, link: HttpUrl): Manga? {
        if (link.host != domain) return null
        val segments = link.pathSegments.filter { it.isNotEmpty() }
        if (segments.size != 2 || segments[0] != "manga") return null
        val href = "/manga/${segments[1]}"
        return getDetails(
            Manga(
                id = generateUid(href),
                title = "",
                altTitles = emptySet(),
                url = href,
                publicUrl = "https://$domain$href",
                rating = RATING_UNKNOWN,
                contentRating = ContentRating.ADULT,
                coverUrl = null,
                tags = emptySet(),
                state = null,
                authors = emptySet(),
                source = source,
            ),
        )
    }

    override suspend fun getDetails(manga: Manga): Manga {
        val slug = manga.url.trimEnd('/').substringAfterLast('/')
        val json = webClient.httpGet("https://$domain/api/series/$slug").parseJson()
        val series = json.getJSONObject("series")
        val list = parseManga(series) ?: manga
        val chapters = json.optJSONArray("chapters")
        val chapterList = (0 until (chapters?.length() ?: 0)).mapNotNull { i ->
            val ch = chapters!!.getJSONObject(i)
            val number = ch.optString("chapter_number").trim().takeIf { it.isNotEmpty() } ?: return@mapNotNull null
            val href = "/read/$slug/chapter-$number"
            MangaChapter(
                id = generateUid(href),
                title = ch.optString("title").trim().takeIf { it.isNotEmpty() },
                number = number.toFloatOrNull() ?: 0f,
                volume = 0,
                url = href,
                uploadDate = runCatching { Instant.parse(ch.optString("published_at")).toEpochMilli() }.getOrDefault(0L),
                source = source,
                scanlator = null,
                branch = null,
            )
        }.sortedBy { it.number }
        val artist = series.optString("artist").trim().takeIf { it.isNotEmpty() && it != "N/A" }
        return manga.copy(
            title = list.title.ifEmpty { manga.title },
            altTitles = list.altTitles,
            coverUrl = list.coverUrl ?: manga.coverUrl,
            rating = list.rating,
            tags = list.tags,
            state = list.state,
            authors = list.authors + setOfNotNull(artist),
            description = series.optString("synopsis").trim(),
            contentRating = ContentRating.ADULT,
            chapters = chapterList,
        )
    }

    override suspend fun getPages(chapter: MangaChapter): List<MangaPage> {
        val slug = chapter.url.substringAfter("/read/").substringBefore('/')
        val number = chapter.url.substringAfterLast("/chapter-")
        val images = webClient.httpGet("https://$domain/api/read/$slug/$number").parseJson()
            .getJSONObject("chapter").optJSONArray("images") ?: return emptyList()
        return (0 until images.length()).mapNotNull { i ->
            val url = images.optString(i).trim().takeIf { it.isNotEmpty() } ?: return@mapNotNull null
            val https = if (url.startsWith("http://")) "https://" + url.removePrefix("http://") else url
            MangaPage(
                id = generateUid(https),
                url = https,
                preview = null,
                source = source,
            )
        }
    }

    private fun absoluteUrl(path: String): String? = when {
        path.isBlank() -> null
        path.startsWith("/") -> "https://$domain$path"
        else -> path
    }

    private fun parseGenres(genres: String): Set<MangaTag> =
        genres.split(',').mapNotNullTo(LinkedHashSet()) { raw ->
            val name = raw.trim()
            if (name.isEmpty()) null else MangaTag(name.replaceFirstChar { it.titlecase(Locale.ROOT) }, name, source)
        }

    private fun parseState(status: String): MangaState? = when (status.trim().lowercase(Locale.ROOT)) {
        "ongoing" -> MangaState.ONGOING
        "completed" -> MangaState.FINISHED
        "hiatus" -> MangaState.PAUSED
        else -> null
    }
}
