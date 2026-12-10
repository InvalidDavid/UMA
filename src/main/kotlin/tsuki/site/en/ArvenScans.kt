package tsuki.site.en

import tsuki.MangaLoaderContext
import tsuki.MangaSourceParser
import tsuki.config.ConfigKey
import tsuki.core.PagedMangaParser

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
import tsuki.util.json.asTypedList
import tsuki.util.json.getFloatOrDefault
import tsuki.util.json.getIntOrDefault
import tsuki.util.json.getStringOrNull
import tsuki.util.json.mapJSON
import tsuki.util.json.mapJSONNotNull
import tsuki.util.json.mapJSONNotNullToSet
import tsuki.util.mapNotNullToSet
import tsuki.util.nl2br
import tsuki.util.nullIfEmpty
import tsuki.util.oneOrThrowIfMany
import tsuki.util.parseJson
import tsuki.util.parseSafe
import tsuki.util.toAbsoluteUrl
import tsuki.util.toTitleCase

import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.EnumSet
import java.util.Locale
import java.util.TimeZone

@MangaSourceParser("ARVENSCANS", "ArvenScans", "en")
internal class ArvenScans(context: MangaLoaderContext) :
    PagedMangaParser(context, MangaParserSource.ARVENSCANS, 24) {

    override val configKeyDomain = ConfigKey.Domain("arventoons.com")

    private val apiDomain: String
        get() = "api.$domain"

    override val availableSortOrders: Set<SortOrder> = EnumSet.of(
        SortOrder.UPDATED,
        SortOrder.POPULARITY,
        SortOrder.NEWEST,
    )

    override val filterCapabilities: MangaListFilterCapabilities
        get() = MangaListFilterCapabilities(
            isSearchSupported = true,
            isMultipleTagsSupported = false,
        )

    override fun onCreateConfig(keys: MutableCollection<ConfigKey<*>>) {
        super.onCreateConfig(keys)
        keys.add(userAgentKey)
    }

    override suspend fun getFilterOptions(): MangaListFilterOptions {
        val genres = webClient.httpGet(api("genres").build()).parseJson().getJSONArray("data")
        return MangaListFilterOptions(
            availableTags = genres.mapJSONNotNullToSet { jo ->
                if (jo.getIntOrDefault("work_count", 0) > 0) parseGenre(jo) else null
            },
        )
    }

    override suspend fun getListPage(page: Int, order: SortOrder, filter: MangaListFilter): List<Manga> {
        val query = filter.query?.trim().orEmpty()
        val genre = filter.tags.oneOrThrowIfMany()
        val url = when {
            query.isNotEmpty() -> worksUrl(page, order).addQueryParameter("search", query)

            genre != null -> api("genres", genre.key, "works").addPage(page)

            order == SortOrder.POPULARITY -> {
                if (page > 1) return emptyList()
                api("works", "most-read").addQueryParameter("limit", "20")
            }

            else -> worksUrl(page, order)
        }
        return webClient.httpGet(url.build()).parseJson()
            .getJSONArray("data")
            .mapJSON(::parseWork)
    }

    private fun worksUrl(page: Int, order: SortOrder): HttpUrl.Builder =
        api("works").addPage(page).apply {
            if (order == SortOrder.UPDATED) addQueryParameter("sort", "updated")
        }

    override suspend fun getDetails(manga: Manga): Manga = coroutineScope {
        val workId = workIdOf(manga.url)
        val work = async { webClient.httpGet(api("works", workId).build()).parseJson() }
        val genres = async {
            webClient.httpGet(api("works", workId, "genres").build())
                .parseJson()
                .optJSONArray("data")
        }
        val chapters = async { loadChapters(workId) }
        parseWork(work.await(), genres.await()).copy(
            id = manga.id,
            url = manga.url,
            chapters = chapters.await(),
        )
    }

    private suspend fun loadChapters(workId: String): List<MangaChapter> = coroutineScope {
        val first = loadChaptersPage(workId, 1)
        val totalPages = first.optJSONObject("meta")?.getIntOrDefault("total_pages", 1) ?: 1
        val rest = (2..totalPages).map { page ->
            async { loadChaptersPage(workId, page) }
        }.awaitAll()

        val dateFormat = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss", Locale.ROOT).apply {
            timeZone = TimeZone.getTimeZone("UTC")
        }
        (listOf(first) + rest).flatMap { json ->
            json.getJSONArray("data").mapJSONNotNull { parseChapter(it, dateFormat) }
        }.sortedBy { it.number }
    }

    private suspend fun loadChaptersPage(workId: String, page: Int): JSONObject {
        val url = api("works", workId, "chapters")
            .addQueryParameter("page", page.toString())
            .addQueryParameter("limit", "100")
            .addQueryParameter("order", "desc")
        return webClient.httpGet(url.build()).parseJson()
    }

    override suspend fun getPages(chapter: MangaChapter): List<MangaPage> {
        val images = webClient.httpGet(api("chapters", chapter.url).build())
            .parseJson()
            .optJSONArray("images")
            ?.asTypedList<String>()
            .orEmpty()
        return images.mapIndexed { index, path ->
            MangaPage(
                id = generateUid("${chapter.url}/$index"),
                url = path.toAbsoluteUrl(apiDomain),
                preview = null,
                source = source,
            )
        }
    }

    override suspend fun resolveLink(resolver: LinkResolver, link: HttpUrl): Manga? {
        val segments = link.pathSegments
        val name = segments.getOrNull(1)?.nullIfEmpty() ?: return null
        val workId = when (segments.first()) {
            "series" -> resolveWorkId(name)
            "reader" -> webClient.httpGet(api("chapters", name).build())
                .parseJson()
                .getString("work_id")
            else -> return null
        }
        return resolver.resolveManga(this, url = workId)
    }

    private suspend fun workIdOf(url: String): String =
        if ('/' in url) resolveWorkId(url.trim('/').substringAfterLast('/')) else url

    private suspend fun resolveWorkId(slug: String): String =
        webClient.httpGet(api("resolve", "work", slug).build()).parseJson().getString("work_id")

    private fun parseWork(jo: JSONObject): Manga =
        parseWork(jo, jo.optJSONArray("genres"))

    private fun parseWork(jo: JSONObject, genres: JSONArray?): Manga {
        val id = jo.getString("id")
        val cover = jo.getStringOrNull("cover_url")
            ?.nullIfEmpty()
            ?.toAbsoluteUrl(apiDomain)

        return Manga(
            id = generateUid(id),
            title = jo.getString("title").trim(),
            altTitles = jo.optJSONArray("alt_titles")
                ?.asTypedList<String>()
                ?.mapNotNullToSet { it.trim().nullIfEmpty() }
                .orEmpty(),
            url = id,
            publicUrl = "https://$domain/series/${jo.getStringOrNull("slug") ?: id}",
            rating = RATING_UNKNOWN,
            contentRating = null,
            coverUrl = if (cover != null && COVERS_PATH in cover) "$cover?w=$COVER_WIDTH" else cover,
            largeCoverUrl = cover,
            tags = genres?.mapJSONNotNullToSet(::parseGenre).orEmpty(),
            state = when (jo.getStringOrNull("status")) {
                "ongoing" -> MangaState.ONGOING
                "completed" -> MangaState.FINISHED
                "hiatus" -> MangaState.PAUSED
                else -> null
            },
            authors = jo.getStringOrNull("author")
                ?.split(',', '/')
                ?.mapNotNullToSet { name ->
                    name.trim().takeUnless { it.isEmpty() || it.equals("updating", true) }
                }
                .orEmpty(),
            description = jo.getStringOrNull("description")
                ?.trim()
                ?.replace("&", "&amp;")
                ?.replace("<", "&lt;")
                ?.replace(">", "&gt;")
                ?.nl2br(),
            source = source,
        )
    }

    private fun parseGenre(jo: JSONObject): MangaTag? {
        return MangaTag(
            key = jo.getStringOrNull("slug")?.nullIfEmpty() ?: return null,
            title = jo.getStringOrNull("name_en")?.nullIfEmpty()?.toTitleCase(Locale.ENGLISH)
                ?: return null,
            source = source,
        )
    }

    private fun parseChapter(jo: JSONObject, dateFormat: SimpleDateFormat): MangaChapter? {
        if (jo.getIntOrDefault("coins", 0) > 0) return null

        val id = jo.getString("id")
        val number = jo.getFloatOrDefault("chapter_number", 0f)
        val numberStr = number.toString().removeSuffix(".0")
        val title = jo.getStringOrNull("title")?.trim()?.nullIfEmpty()

        return MangaChapter(
            id = generateUid(id),
            title = if (title == null) {
                "Chapter $numberStr"
            } else {
                "Chapter $numberStr: $title"
            },
            number = number,
            volume = 0,
            url = id,
            scanlator = null,
            uploadDate = dateFormat.parseSafe(
                jo.getStringOrNull("created_at")?.substringBefore('.'),
            ),
            branch = null,
            source = source,
        )
    }

    private fun api(vararg path: String): HttpUrl.Builder {
        val builder = "https://$apiDomain".toHttpUrl().newBuilder()
        path.forEach(builder::addPathSegment)
        return builder
    }

    private fun HttpUrl.Builder.addPage(page: Int): HttpUrl.Builder =
        addQueryParameter("page", page.toString())
            .addQueryParameter("limit", pageSize.toString())

    private companion object {
        const val COVERS_PATH = "/uploads/covers/"
        const val COVER_WIDTH = 320
    }
}
