package tsuki.site.es.nsfw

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
import tsuki.model.ContentType

import tsuki.util.LinkResolver
import tsuki.util.generateUid
import tsuki.util.parseHtml
import tsuki.util.parseJson
import tsuki.util.toAbsoluteUrl
import tsuki.util.toRelativeUrl

import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.json.JSONObject
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.text.SimpleDateFormat
import java.util.EnumSet
import java.util.Locale

@MangaSourceParser("SUBMANHWA", "Submanhwa", "es", ContentType.HENTAI)
internal class Submanhwa(context: MangaLoaderContext) :
    PagedMangaParser(context, MangaParserSource.SUBMANHWA, pageSize = 20) {

    override val configKeyDomain = ConfigKey.Domain("submanhwa.com")

    private val dateFormat = SimpleDateFormat("d MMM. yyyy", Locale.ENGLISH)

    @Volatile
    private var genresCache: Set<MangaTag>? = null

    @Volatile
    private var latestCache: List<Manga> = emptyList()

    private val chapterListConfig = Regex("""var\s+C\s*=\s*(\{"url":"[^"]*lista-capitulos[^\n]*?\});""")

    override fun onCreateConfig(keys: MutableCollection<ConfigKey<*>>) {
        super.onCreateConfig(keys)
        keys.add(userAgentKey)
    }

    override fun getRequestHeaders() = super.getRequestHeaders().newBuilder()
        .set("Accept-Language", "es-PE,es;q=0.9,en-US;q=0.8,en;q=0.7")
        .set("Referer", "https://$domain/")
        .build()

    override val availableSortOrders: Set<SortOrder> = EnumSet.of(
        SortOrder.UPDATED,
        SortOrder.POPULARITY,
        SortOrder.NEWEST,
        SortOrder.ALPHABETICAL,
    )

    override val filterCapabilities = MangaListFilterCapabilities(
        isSearchSupported = true,
        isSearchWithFiltersSupported = true,
        isMultipleTagsSupported = false,
    )

    override suspend fun getFilterOptions(): MangaListFilterOptions {
        val genres = genresCache ?: fetchGenres().also { genresCache = it }
        return MangaListFilterOptions(
            availableTags = genres,
            availableStates = EnumSet.of(MangaState.ONGOING, MangaState.FINISHED),
        )
    }

    private suspend fun fetchGenres(): Set<MangaTag> = try {
        val doc = webClient.httpGet("https://$domain/biblioteca").parseHtml()
        doc.select("a.tag-chip").mapNotNull { chip ->
            val name = chip.ownText().trim()
            val id = chip.absUrl("href").toHttpUrl().queryParameter("genre")
            if (name.isNotBlank() && !id.isNullOrBlank()) {
                MangaTag(name, id, source)
            } else null
        }.toSet()
    } catch (_: Exception) {
        emptySet()
    }

    override suspend fun getListPage(page: Int, order: SortOrder, filter: MangaListFilter): List<Manga> {
        val query = filter.query?.trim().orEmpty()
        val hasFilters = filter.tags.isNotEmpty() || filter.states.isNotEmpty()

        return if (query.isEmpty() && !hasFilters) {
            when (order) {
                SortOrder.POPULARITY, SortOrder.POPULARITY_ASC -> parsePopularList(page)
                SortOrder.UPDATED, SortOrder.UPDATED_ASC, SortOrder.RELEVANCE -> parseLatestList(page)
                else -> parseSearchList(page, query, order, filter)
            }
        } else {
            parseSearchList(page, query, order, filter)
        }
    }

    private suspend fun parsePopularList(page: Int): List<Manga> {
        val url = "https://$domain/filterList?page=$page&sortBy=views&asc=false"
        val doc = webClient.httpGet(url).parseHtml()
        return doc.select(".series-card").mapNotNull { element ->
            val a = element.selectFirst("a") ?: return@mapNotNull null
            val title = element.selectFirst(".series-title")?.text()
                ?: element.selectFirst("h3 a")?.text()
                ?: a.text()
            element.toManga(title, a.absUrl("href"))
        }
    }

    // the home page lists every recent update at once; page 1 fetches it, later pages slice that fetch
    private suspend fun parseLatestList(page: Int): List<Manga> {
        if (page == 1 || latestCache.isEmpty()) {
            val doc = webClient.httpGet("https://$domain").parseHtml()
            // each card is one link to the series, with the title in a div under the cover
            latestCache = doc.select("a.up-card").mapNotNull { a ->
                val title = a.selectFirst(".up-title")?.text()?.trim().orEmpty().ifEmpty { a.attr("title").trim() }
                a.toManga(title, a.absUrl("href"))
            }.distinctBy { it.id }
        }
        return latestCache.drop((page - 1) * pageSize).take(pageSize)
    }

    private suspend fun parseSearchList(page: Int, query: String, order: SortOrder, filter: MangaListFilter): List<Manga> {
        val url = "https://$domain/biblioteca".toHttpUrl().newBuilder().apply {
            if (query.isNotEmpty()) addQueryParameter("search", query)
            sortParam(order).takeIf { it.isNotEmpty() }?.let { addQueryParameter("sort", it) }
            when (filter.states.firstOrNull()) {
                MangaState.ONGOING -> addQueryParameter("status", "1")
                MangaState.FINISHED -> addQueryParameter("status", "2")
                else -> Unit
            }
            filter.tags.firstOrNull()?.key?.let { addQueryParameter("genre", it) }
            addQueryParameter("page", page.toString())
        }.build().toString()

        val doc = webClient.httpGet(url).parseHtml()
        return doc.select("a.lib-card").mapNotNull { element ->
            val title = element.selectFirst(".lib-title")?.text() ?: return@mapNotNull null
            element.toManga(title, element.absUrl("href"))
        }
    }

    private fun sortParam(order: SortOrder): String = when (order) {
        SortOrder.NEWEST, SortOrder.NEWEST_ASC -> "new"
        SortOrder.POPULARITY, SortOrder.POPULARITY_ASC -> "popular"
        SortOrder.ALPHABETICAL, SortOrder.ALPHABETICAL_DESC -> "az"
        else -> ""
    }

    override suspend fun getDetails(manga: Manga): Manga {
        val doc = webClient.httpGet(manga.url.toAbsoluteUrl(domain)).parseHtml()

        val info = doc.selectFirst(".sr-info")
        val meta = info?.selectFirst(".sr-meta")

        val title = info?.selectFirst("h1")?.text()?.takeIf { it.isNotBlank() } ?: manga.title
        val coverUrl = doc.selectFirst("img.sr-cover")?.absUrl("src") ?: manga.coverUrl

        val altNames = info?.selectFirst(".sr-alt")?.text()
            ?.split(Regex("""[|/•,;]"""))
            ?.map { it.trim() }
            ?.filter { it.isNotBlank() }
            ?.toSet()
            .orEmpty()

        val description = buildString {
            info?.select(".sr-stats .sr-stat")?.joinToString(" | ") { it.text() }
                ?.takeIf { it.isNotBlank() }?.let { append(it) }
            doc.selectFirst(".sr-summary > p")?.text()?.takeIf { it.isNotBlank() }?.let {
                if (isNotEmpty()) append("\n\n")
                append(it)
            }
            if (altNames.isNotEmpty()) {
                if (isNotEmpty()) append("\n\n")
                append("Alternative names:\n")
                altNames.forEach { append("- ").append(it).append('\n') }
            }
        }.trim().ifBlank { null }

        val state = when {
            info?.selectFirst(".ongoing") != null -> MangaState.ONGOING
            info?.selectFirst(".ended") != null -> MangaState.FINISHED
            else -> null
        }

        val authors = meta?.select("dt:contains(Autor(es)) + dd a")
            ?.mapNotNull { it.text().takeIf { t -> t.isNotBlank() } }
            ?.toSet()
            .orEmpty()
        val artists = meta?.select("dt:contains(Artist(s)) + dd a")
            ?.mapNotNull { it.text().takeIf { t -> t.isNotBlank() } }
            ?.toSet()
            .orEmpty()

        val tags = info?.select(".sr-badge.type, .sr-cat, .sr-tag")
            ?.mapNotNull { el ->
                val text = el.text().trim()
                if (text.isBlank()) null else MangaTag(text, text, source)
            }
            ?.toSet()
            .orEmpty()

        val chapters = parseChapters(doc)

        return manga.copy(
            title = title,
            coverUrl = coverUrl,
            description = description,
            authors = authors + artists,
            tags = tags,
            state = state,
            chapters = chapters,
            altTitles = altNames,
        )
    }

    // the series page shows a few rows; the rest come from its lista-capitulos endpoint
    private suspend fun parseChapters(doc: Document): List<MangaChapter> {
        val config = doc.select("script").firstNotNullOfOrNull { chapterListConfig.find(it.data())?.groupValues?.get(1) }
            ?.let { runCatching { JSONObject(it) }.getOrNull() }
        val listUrl = config?.optString("url")?.toHttpUrlOrNull()
            ?: return parseChapterRows(doc.select("#lc-list .lc-row"))
        val rows = ArrayList<Element>()
        var offset = 0
        while (true) {
            val url = listUrl.newBuilder()
                .addQueryParameter("orden", "asc")
                .addQueryParameter("offset", offset.toString())
                .addQueryParameter("limit", CHAPTER_PAGE.toString())
                .addQueryParameter("vol", config.optString("vol", "0"))
                .addQueryParameter("dl", config.optString("dl", "0"))
                .addQueryParameter("up", config.optString("up", "0"))
                .build()
            val json = webClient.httpGet(url).parseJson()
            rows += Jsoup.parseBodyFragment(json.optString("html"), "https://$domain/").select(".lc-row")
            val next = json.optInt("offset", offset)
            if (!json.optBoolean("mas") || next <= offset || next >= json.optInt("total", next)) break
            offset = next
        }
        return parseChapterRows(rows)
    }

    private fun parseChapterRows(rows: List<Element>): List<MangaChapter> {
        return rows.mapNotNull { element ->
            val a = element.selectFirst("a.lc-t") ?: return@mapNotNull null
            val name = a.text()
            val href = a.absUrl("href")
            if (href.isBlank()) return@mapNotNull null
            val url = href.toRelativeUrl(domain)

            val dateText = element.selectFirst(".lc-d")
                ?.clone()
                ?.apply { select(".lc-tag").remove() }
                ?.text()
                ?.replace("🕒", "")
                ?.replace(Regex("""\s+"""), " ")
                ?.trim()

            val uploadDate = dateText?.takeIf { it.isNotBlank() }?.let(::parseDate) ?: 0L
            val number = element.attr("data-num").toFloatOrNull()
                ?: Regex("""\d+(\.\d+)?""").find(name)?.value?.toFloatOrNull()
                ?: 0f

            MangaChapter(
                id = legacyUid(url),
                title = name,
                number = number,
                volume = 0,
                url = url,
                uploadDate = uploadDate,
                scanlator = null,
                branch = null,
                source = source,
            )
        }.distinctBy { it.id }.sortedBy { it.number }
    }

    private fun parseDate(text: String): Long {
        val cleaned = text.trim()
        runCatching { dateFormat.parse(cleaned)?.time }
            .getOrNull()
            ?.takeIf { it > 0L }
            ?.let { return it }

        val match = Regex("""(\d{1,2})\s+(\p{L}+)\.?\s+(\d{4})""").find(cleaned) ?: return 0L
        val normalized = "${match.groupValues[1]} ${match.groupValues[2]}. ${match.groupValues[3]}"
        return runCatching { dateFormat.parse(normalized)?.time ?: 0L }.getOrDefault(0L)
    }

    override suspend fun getPages(chapter: MangaChapter): List<MangaPage> {
        val doc = webClient.httpGet(chapter.url.toAbsoluteUrl(domain)).parseHtml()
        return doc.select("#all img").mapNotNull { img ->
            val url = img.imgAttr().takeIf { it.isNotBlank() } ?: return@mapNotNull null
            MangaPage(
                id = generateUid(url),
                url = url,
                preview = null,
                source = source,
            )
        }
    }

    private fun Element.imgAttr(): String {
        if (hasAttr("data-src")) return absUrl("data-src")
        if (hasAttr("data-lazy-src")) return absUrl("data-lazy-src")
        return absUrl("src")
    }

    private fun Element.toManga(title: String, href: String): Manga? {
        if (title.isBlank() || href.isBlank()) return null
        val url = href.toRelativeUrl(domain)
        return Manga(
            id = legacyUid(url),
            url = url,
            publicUrl = url.toAbsoluteUrl(domain),
            title = title,
            coverUrl = selectFirst("img")?.absUrl("src"),
            altTitles = emptySet(),
            rating = RATING_UNKNOWN,
            contentRating = null,
            tags = emptySet(),
            state = null,
            authors = emptySet(),
            source = source,
        )
    }

    override suspend fun resolveLink(resolver: LinkResolver, link: HttpUrl): Manga? {
        val segments = link.encodedPathSegments
        if (segments.firstOrNull() != "serie" || segments.getOrNull(1).isNullOrBlank()) return null
        val url = "/serie/${segments[1]}"
        return getDetails(
            Manga(
                id = legacyUid(url),
                title = "",
                url = url,
                publicUrl = url.toAbsoluteUrl(domain),
                coverUrl = null,
                altTitles = emptySet(),
                rating = RATING_UNKNOWN,
                contentRating = null,
                tags = emptySet(),
                state = null,
                authors = emptySet(),
                source = source,
            ),
        )
    }

    // ids were made from the absolute url; keep them
    private fun legacyUid(url: String) = generateUid("https://submanhwa.com$url")

    override suspend fun getRelatedManga(seed: Manga): List<Manga> = emptyList()

    private companion object {
        const val CHAPTER_PAGE = 100
    }
}
