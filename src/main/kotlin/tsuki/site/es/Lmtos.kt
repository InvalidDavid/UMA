package tsuki.site.es

import org.json.JSONArray
import org.json.JSONObject
import org.jsoup.nodes.Document
import tsuki.MangaLoaderContext
import tsuki.MangaSourceParser
import tsuki.config.ConfigKey
import tsuki.core.PagedMangaParser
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
import tsuki.util.FlightPage
import tsuki.util.NextJsData
import tsuki.util.generateUid
import tsuki.util.parseHtml
import tsuki.util.toAbsoluteUrl
import tsuki.util.urlEncoded
import java.text.SimpleDateFormat
import java.util.EnumSet
import java.util.Locale
import java.util.TimeZone

/** The site was renamed from LMTOS (lmtos.net) to Nanase Project; the old address redirects here. */
@MangaSourceParser("LMTOS", "Nanase Project (Lmtos)", "es")
internal class Lmtos(context: MangaLoaderContext) :
    PagedMangaParser(context, MangaParserSource.LMTOS, 30) {

    override val configKeyDomain = ConfigKey.Domain("nanaseproject.com")

    override val availableSortOrders: Set<SortOrder> = EnumSet.of(
        SortOrder.UPDATED,
        SortOrder.ALPHABETICAL,
        SortOrder.RATING,
    )

    override val filterCapabilities = MangaListFilterCapabilities(
        isSearchSupported = true,
        isSearchWithFiltersSupported = true,
        isMultipleTagsSupported = true,
    )

    override suspend fun getFilterOptions() = MangaListFilterOptions(
        availableTags = fetchGenres(),
        availableStates = EnumSet.of(
            MangaState.ONGOING,
            MangaState.FINISHED,
            MangaState.PAUSED,
        ),
        availableContentRating = EnumSet.of(ContentRating.SAFE, ContentRating.ADULT),
        availableContentTypes = EnumSet.of(
            ContentType.MANGA,
            ContentType.MANHUA,
            ContentType.ONE_SHOT,
        ),
        availableDemographics = EnumSet.of(
            Demographic.SHOUNEN,
            Demographic.SHOUJO,
            Demographic.SEINEN,
            Demographic.JOSEI,
        ),
    )

    private suspend fun fetchGenres(): Set<MangaTag> {
        val html = webClient.httpGet("https://$domain/series").body.string()
        val genres = NextJsData.findPage(html, "availableGenres")?.data?.optJSONArray("availableGenres")
            ?: throw Exception("Could not find the genre list")
        return genres.toTags()
    }

    override suspend fun getListPage(page: Int, order: SortOrder, filter: MangaListFilter): List<Manga> {
        val url = buildString {
            append("https://").append(domain).append("/series?page=").append(page)
            append("&sort=").append(
                when (order) {
                    SortOrder.ALPHABETICAL -> "title"
                    SortOrder.RATING -> "rating"
                    else -> "recent"
                },
            )
            filter.query?.trim()?.takeIf { it.isNotEmpty() }?.let { append("&q=").append(it.urlEncoded()) }
            filter.tags.forEach { append("&genre=").append(it.key.urlEncoded()) }
            when (filter.states.singleOrNull()) {
                MangaState.ONGOING -> append("&status=ongoing")
                MangaState.FINISHED -> append("&status=completed")
                MangaState.PAUSED -> append("&status=paused")
                else -> Unit
            }
            when (filter.types.singleOrNull()) {
                ContentType.MANGA -> append("&type=manga")
                ContentType.MANHUA -> append("&type=manhua")
                ContentType.ONE_SHOT -> append("&type=oneshot")
                else -> Unit
            }
            when (filter.contentRating.singleOrNull()) {
                ContentRating.SAFE -> append("&adult=safe")
                ContentRating.ADULT -> append("&adult=adult")
                else -> Unit
            }
            when (filter.demographics.singleOrNull()) {
                Demographic.SHOUNEN -> append("&demographic=shounen")
                Demographic.SHOUJO -> append("&demographic=shoujo")
                Demographic.SEINEN -> append("&demographic=seinen")
                Demographic.JOSEI -> append("&demographic=josei")
                else -> Unit
            }
        }

        // findPage counts text chunks in bytes, so long descriptions with accents don't hide the list
        val result = NextJsData.findPage(webClient.httpGet(url).body.string(), "mangas", "total", "pageSize")
            ?: throw Exception("Could not find the series list")
        // Past the end the site serves its last page again
        if ((page - 1) * result.data.getInt("pageSize") >= result.data.getInt("total")) return emptyList()

        val mangas = result.data.getJSONArray("mangas")
        return List(mangas.length()) { i -> parseManga(result, mangas.getJSONObject(i)) }
    }

    private fun parseManga(page: FlightPage, json: JSONObject): Manga {
        val url = "/manga/${json.getString("slug")}"
        return Manga(
            id = generateUid(url),
            url = url,
            publicUrl = url.toAbsoluteUrl(domain),
            title = page.text(json, "title").orEmpty(),
            altTitles = emptySet(),
            coverUrl = page.text(json, "coverImage"),
            rating = RATING_UNKNOWN,
            contentRating = if (json.optBoolean("isAdult")) ContentRating.ADULT else ContentRating.SAFE,
            tags = json.optJSONArray("genres")?.toTags().orEmpty(),
            state = when (json.optString("status")) {
                "ongoing" -> MangaState.ONGOING
                "completed" -> MangaState.FINISHED
                "paused" -> MangaState.PAUSED
                else -> null
            },
            authors = emptySet(),
            description = page.text(json, "description"),
            source = source,
        )
    }

    override suspend fun getDetails(manga: Manga): Manga {
        val doc = webClient.httpGet(manga.url.toAbsoluteUrl(domain)).parseHtml()
        val page = NextJsData.findPage(doc.outerHtml(), "chapters", "chapterTotal")
            ?: throw Exception("Could not find the chapter list")

        return manga.copy(
            title = doc.metaContent("og:title") ?: manga.title,
            altTitles = doc.selectFirst("p[class*=_alternatives_]")?.text()
                ?.split(" / ")
                ?.mapNotNullTo(LinkedHashSet()) { it.trim().ifEmpty { null } }
                .orEmpty(),
            coverUrl = manga.coverUrl ?: doc.metaContent("og:image"),
            contentRating = if (doc.select("div[class*=_genres_] > b").any { it.text() == "+18" }) {
                ContentRating.ADULT
            } else {
                ContentRating.SAFE
            },
            tags = doc.select("div[class*=_genres_] a[href*=/genero/]").mapTo(LinkedHashSet()) {
                MangaTag(key = it.text(), title = it.text(), source = source)
            }.ifEmpty { manga.tags },
            state = when (doc.fact("Estado")) {
                "En emisión" -> MangaState.ONGOING
                "Finalizado" -> MangaState.FINISHED
                "Pausado" -> MangaState.PAUSED
                else -> manga.state
            },
            authors = doc.fact("Autor")
                ?.split(',', ';')
                ?.mapNotNullTo(LinkedHashSet()) { name ->
                    name.trim().takeUnless { it.isEmpty() || it == "Sin dato" }
                }
                .orEmpty(),
            description = page.text("description") ?: manga.description,
            chapters = parseChapters(page, manga.url),
        )
    }

    private fun parseChapters(page: FlightPage, mangaUrl: String): List<MangaChapter> {
        val dateFormat = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.US).apply {
            timeZone = TimeZone.getTimeZone("UTC")
        }
        val items = page.data.getJSONArray("chapters")
        val chapters = ArrayList<MangaChapter>(items.length())
        // The site lists the newest chapter first
        for (i in items.length() - 1 downTo 0) {
            val item = items.getJSONObject(i)
            val chapterUrl = "$mangaUrl/${item.getString("slug")}"
            val versions = item.optJSONArray("versions")
            val count = versions?.length() ?: 0
            for (v in 0 until maxOf(count, 1)) {
                val version = versions?.optJSONObject(v)
                // With several groups the site needs to be told which one, or it goes back to the title page
                val token = version?.takeIf { count > 1 }?.let { page.text(it, "token") }
                val url = if (token == null) chapterUrl else "$chapterUrl?scan=${token.urlEncoded()}"
                chapters += MangaChapter(
                    // The first group keeps the plain address as its id, so reading progress survives
                    id = generateUid(if (v == 0) chapterUrl else url),
                    url = url,
                    title = page.text(item, "title"),
                    number = item.optDouble("number", 0.0).toFloat(),
                    volume = 0,
                    uploadDate = (page.text(item, "publishedAt") ?: page.text(item, "createdAt"))
                        ?.let { runCatching { dateFormat.parse(it)?.time }.getOrNull() } ?: 0L,
                    source = source,
                    scanlator = version?.let { page.text(it, "scan") } ?: page.text(item, "scan"),
                    branch = null,
                )
            }
        }
        return chapters
    }

    override suspend fun getPages(chapter: MangaChapter): List<MangaPage> {
        val html = webClient.httpGet(chapter.url.toAbsoluteUrl(domain)).body.string()
        val pages = NextJsData.findPage(html, "pages", "slug", "number")?.data?.optJSONArray("pages")
        if (pages == null || pages.length() == 0) throw Exception("This chapter has no pages")
        return List(pages.length()) { i ->
            val url = pages.getString(i)
            MangaPage(id = generateUid(url), url = url, preview = null, source = source)
        }
    }

    private fun JSONArray.toTags(): Set<MangaTag> = (0 until length()).mapTo(LinkedHashSet()) { i ->
        val name = getString(i)
        MangaTag(key = name, title = name, source = source)
    }

    private fun Document.metaContent(property: String): String? =
        selectFirst("meta[property=$property]")?.attr("content")?.ifEmpty { null }

    private fun Document.fact(label: String): String? =
        select("dt").firstOrNull { it.text() == label }?.nextElementSibling()?.text()?.ifEmpty { null }
}
