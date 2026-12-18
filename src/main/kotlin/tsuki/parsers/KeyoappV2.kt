package tsuki.parsers

import tsuki.MangaLoaderContext
import tsuki.config.ConfigKey
import tsuki.core.PagedMangaParser
import tsuki.network.OkHttpWebClient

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
import tsuki.util.mapNotNullToSet
import tsuki.util.parseHtml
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
import java.util.TimeZone

abstract class KeyoappV2(
    context: MangaLoaderContext,
    source: MangaParserSource,
    domain: String,
    pageSize: Int = 20,
) : PagedMangaParser(context, source, pageSize) {

    override val configKeyDomain: ConfigKey.Domain = ConfigKey.Domain(domain)

    override val webClient = OkHttpWebClient(context.httpClient, source)

    protected val baseUrl get() = "https://$domain"

    protected open val showPaidChapters: Boolean = false

    protected open fun popularMangaSelector(): String? = null

    override val availableSortOrders: Set<SortOrder> = EnumSet.of(
        SortOrder.UPDATED,
        SortOrder.NEWEST,
        SortOrder.POPULARITY,
        SortOrder.RELEVANCE,
    )

    override val filterCapabilities: MangaListFilterCapabilities
        get() = MangaListFilterCapabilities(
            isSearchSupported = true,
            isMultipleTagsSupported = true,
            isSearchWithFiltersSupported = true,
        )
    
    @Volatile
    private var cachedFilterData: FilterData? = null

    override suspend fun getFilterOptions(): MangaListFilterOptions {
        val data = fetchFilterData()
        return MangaListFilterOptions(
            availableTags = data.genres,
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
        )
    }

    private suspend fun fetchFilterData(): FilterData {
        cachedFilterData?.let { return it }
        val url = baseUrl.toHttpUrl().newBuilder()
            .addQueryParameter("browse", "1")
            .build()
        val doc = webClient.httpGet(url.toString()).parseHtml()

        val genreParam: String? = null
        val genres = mutableSetOf<MangaTag>()
        var resolvedGenreParam: String? = genreParam

        doc.select("[id^=fsel-]:has(a[role=option])").forEach { group ->
            val options = group.select("a[role=option][href]").mapNotNull { a ->
                val optionUrl = a.attr("abs:href").toHttpUrlOrNull() ?: return@mapNotNull null
                val param = optionUrl.queryParameterNames.firstOrNull { it != "browse" }
                    ?: return@mapNotNull null
                param to (a.text().replaceFirstChar { it.uppercase() } to optionUrl.queryParameter(param).orEmpty())
            }
            if (options.isEmpty()) return@forEach
            val param = options.first().first
            val values = options.map { it.second }.filterNot { it.second == "novel" }

            if (param == "genre" || param == "genre[]" || param == "genres" || param == "tag" || param == "tag[]") {
                resolvedGenreParam = param
                values.forEach { (name, value) ->
                    if (value.isNotBlank()) {
                        genres += MangaTag(title = name, key = value, source = source)
                    }
                }
            }
        }

        val data = FilterData(genres = genres, genreParam = resolvedGenreParam ?: "genre[]")
        cachedFilterData = data
        return data
    }

    private data class FilterData(
        val genres: Set<MangaTag>,
        val genreParam: String,
    )
    
    override suspend fun getListPage(page: Int, order: SortOrder, filter: MangaListFilter): List<Manga> {
        val hasFilters = !filter.query.isNullOrBlank() || filter.tags.isNotEmpty() || filter.states.isNotEmpty() || filter.types.isNotEmpty()

        return when {
            !hasFilters && order == SortOrder.POPULARITY -> {
                fetchSearchPage(page, sort = "popular")
            }
            !hasFilters && (order == SortOrder.UPDATED || order == SortOrder.NEWEST) -> {
                fetchLatestPage(page)
            }
            else -> {
                fetchSearchPage(
                    page = page,
                    query = filter.query?.trim()?.takeIf { it.isNotBlank() },
                    sort = when (order) {
                        SortOrder.POPULARITY -> "popular"
                        SortOrder.NEWEST -> "newest"
                        SortOrder.ALPHABETICAL -> "alphabetical"
                        else -> null
                    },
                    tags = filter.tags,
                    states = filter.states,
                    types = filter.types,
                )
            }
        }
    }

    private suspend fun fetchLatestPage(page: Int): List<Manga> {
        val url = baseUrl.toHttpUrl().newBuilder()
            .addQueryParameter("_ajax", "recent-chapters")
            .addQueryParameter("page", page.toString())
            .build()
        val doc = webClient.httpGet(url.toString()).parseHtml()
        return doc.select("article.ru-card")
            .filterNot { it.isNovel() }
            .map(::latestCardToManga)
    }

    private suspend fun fetchSearchPage(
        page: Int,
        query: String? = null,
        sort: String? = null,
        tags: Set<MangaTag> = emptySet(),
        states: Set<MangaState> = emptySet(),
        types: Set<ContentType> = emptySet(),
    ): List<Manga> {
        val data = fetchFilterData()
        val builder = baseUrl.toHttpUrl().newBuilder()
            .addQueryParameter("_ajax", "search")
            .addQueryParameter("offset", ((page - 1) * pageSize).toString())

        query?.let { builder.addQueryParameter("q", it) }
        sort?.let { builder.addQueryParameter("sort", it) }

        tags.forEach { builder.addQueryParameter(data.genreParam, it.key) }

        states.firstOrNull()?.let {
            val status = when (it) {
                MangaState.ONGOING -> "ongoing"
                MangaState.FINISHED -> "completed"
                MangaState.PAUSED -> "hiatus"
                MangaState.ABANDONED -> "dropped"
                else -> null
            }
            status?.let { s -> builder.addQueryParameter("status", s) }
        }

        types.firstOrNull()?.let {
            val type = when (it) {
                ContentType.MANGA -> "manga"
                ContentType.MANHWA -> "manhwa"
                ContentType.MANHUA -> "manhua"
                else -> null
            }
            type?.let { t -> builder.addQueryParameter("type", t) }
        }

        val response = webClient.httpGet(builder.build().toString())
        val body = response.body?.string().orEmpty()
        if (body.isBlank()) return emptyList()

        val json = runCatching { JSONObject(body) }.getOrNull() ?: return emptyList()
        val html = json.optString("html").takeIf { it.isNotBlank() } ?: return emptyList()
        val doc = Jsoup.parse(html, baseUrl)

        val selector = popularMangaSelector() ?: "a[href]:has(h2)"
        return doc.select(selector)
            .filterNot { it.isNovel() }
            .map(::searchEntryToManga)
    }

    private fun latestCardToManga(card: Element): Manga {
        val link = card.selectFirst("h2.ru-title > a") ?: card.selectFirst("a[href]")
        ?: throw IllegalStateException("No link in latest card")
        val absUrl = link.attr("abs:href")
        return Manga(
            id = generateUid(absUrl),
            url = absUrl.toRelativeUrl(domain),
            publicUrl = absUrl,
            title = link.text().trim(),
            altTitles = emptySet(),
            rating = RATING_UNKNOWN,
            contentRating = null,
            coverUrl = card.selectFirst("img.ru-cover-img")?.attr("abs:data-src"),
            largeCoverUrl = null,
            tags = emptySet(),
            state = null,
            authors = emptySet(),
            description = null,
            source = source,
        )
    }

    private fun searchEntryToManga(entry: Element): Manga {
        val absUrl = entry.attr("abs:href")
        return Manga(
            id = generateUid(absUrl),
            url = absUrl.toRelativeUrl(domain),
            publicUrl = absUrl,
            title = entry.selectFirst("h2")?.text()?.trim() ?: "",
            altTitles = emptySet(),
            rating = RATING_UNKNOWN,
            contentRating = null,
            coverUrl = entry.selectFirst("img")?.attr("abs:data-src"),
            largeCoverUrl = null,
            tags = emptySet(),
            state = null,
            authors = emptySet(),
            description = null,
            source = source,
        )
    }
    
    override suspend fun getDetails(manga: Manga): Manga {
        val slug = extractSeriesSlug(manga.url.toAbsoluteUrl(domain)) ?: return manga
        val seriesUrl = "$baseUrl/$slug".toHttpUrl()
        val doc = webClient.httpGet(seriesUrl.toString()).parseHtml()

        val title = doc.selectFirst("h1")?.text()?.trim()
            ?: doc.selectFirst("meta[property=og:title]")?.attr("content")?.substringBefore(" - ")
            ?: manga.title
        val thumbnail = doc.selectFirst("meta[property=og:image]")?.attr("content")
            ?.let { if (it.startsWith("http")) it else "$baseUrl$it" }

        val author = doc.metaValue("Author")
        val artist = doc.metaValue("Artist")
        val altName = doc.selectFirst("details[data-testid=series-other-names] li.select-all")
            ?.text()?.trim()?.takeIf { it.isNotEmpty() }

        val status = doc.selectFirst(":matchesOwn((?i)^(ongoing|completed|dropped|paused|hiatus)(\\s+series)?$)")
            ?.parseStatus()

        val genres = doc.select("a[href*=\"?browse&tag\"]")
            .mapNotNullToSet { a ->
                val value = a.attr("abs:href").toHttpUrlOrNull()
                    ?.let { it.queryParameter("tag[]") ?: it.queryParameter("tag") }
                    ?.takeIf { it.isNotBlank() }
                    ?: return@mapNotNullToSet null
                MangaTag(title = a.text().trim(), key = value, source = source)
            }

        val chapters = fetchChapterList(slug)

        return manga.copy(
            title = title,
            altTitles = setOfNotNull(altName),
            coverUrl = thumbnail ?: manga.coverUrl,
            description = doc.selectFirst("#series-desc")?.text()?.trim()
                ?.takeIf { it.isNotEmpty() },
            authors = setOfNotNull(author, artist),
            tags = genres,
            state = status,
            chapters = chapters,
        )
    }

    private suspend fun fetchChapterList(slug: String): List<MangaChapter> {
        val url = baseUrl.toHttpUrl().newBuilder()
            .addQueryParameter("_chapters_html", "1")
            .addQueryParameter("series_slug", slug)
            .build()
        val body = webClient.httpGet(url.toString()).body?.string().orEmpty()
        if (body.isBlank()) return emptyList()

        val json = runCatching { JSONObject(body) }.getOrNull() ?: return emptyList()
        val rowsHtml = json.optString("rows_html")
        if (rowsHtml.isBlank()) return emptyList()

        val rowsDoc = Jsoup.parse(rowsHtml, baseUrl)
        return rowsDoc.select("a.chapter-row[href]")
            .filter { showPaidChapters || it.attr("data-ch-locked") != "1" }
            .map { element ->
                val href = element.attr("abs:href")
                val label = element.attr("data-ch-label").ifBlank {
                    element.selectFirst("span")?.text() ?: "Chapter"
                }
                val number = Regex("""(\d+(?:\.\d+)?)""")
                    .find(label)
                    ?.groupValues?.get(1)?.toFloatOrNull() ?: 0f

                MangaChapter(
                    id = generateUid(href),
                    title = label,
                    number = number,
                    volume = 0,
                    url = href,
                    scanlator = null,
                    uploadDate = element.attr("data-ch-date")
                        .toLongOrNull()?.times(1000) ?: 0L,
                    branch = null,
                    source = source,
                )
            }
            .reversed()
    }
    
    override suspend fun getPages(chapter: MangaChapter): List<MangaPage> {
        val doc = webClient.httpGet(chapter.url).parseHtml()
        return doc.select("#strip-reader img.reader-page")
            .mapIndexed { i, element ->
                val src = element.attr("abs:src").ifBlank {
                    element.attr("abs:data-src")
                }
                MangaPage(
                    id = generateUid("${chapter.id}-$i"),
                    url = src,
                    preview = null,
                    source = source,
                )
            }
    }
    
    override suspend fun resolveLink(resolver: LinkResolver, link: HttpUrl): Manga? {
        if (link.host != domain || link.querySize > 0) return null
        val slug = extractSeriesSlug(link.toString()) ?: return null
        val path = if (link.pathSegments.firstOrNull() == "series") "/series/$slug" else "/$slug"
        return getDetails(
            Manga(
                id = generateUid("$baseUrl$path"),
                url = path,
                publicUrl = "$baseUrl$path",
                title = "",
                altTitles = emptySet(),
                rating = RATING_UNKNOWN,
                contentRating = null,
                coverUrl = null,
                largeCoverUrl = null,
                tags = emptySet(),
                state = null,
                authors = emptySet(),
                description = null,
                source = source,
            ),
        )
    }

    private fun extractSeriesSlug(url: String): String? {
        val parsed = url.toHttpUrlOrNull() ?: return null
        val segments = parsed.pathSegments.filter { it.isNotBlank() }
        if (segments.isEmpty()) return null
        // Accept /series/<slug> or /<slug>/
        if (segments[0] == "series" && segments.size >= 2) return segments[1]
        return segments[0]
    }

    private fun Document.metaValue(label: String): String? = (
            selectFirst("span.text-xs:containsOwn($label)")?.parent()?.nextElementSibling()
                ?: selectFirst(".l3-person:has(.l3-role:containsOwn($label)) .truncate")
            )?.text()?.trim()?.takeIf { it.isNotEmpty() }

    private fun Element.isNovel(): Boolean = select(
        """[data-type="novel" i], [aria-label="novel" i], span:matchesOwn((?i)^novel$)""",
    ).isNotEmpty()

    private fun Element.parseStatus(): MangaState? = when (
        text().substringBefore(' ').lowercase(Locale.ROOT)
    ) {
        "ongoing" -> MangaState.ONGOING
        "completed" -> MangaState.FINISHED
        "dropped" -> MangaState.ABANDONED
        "paused", "hiatus" -> MangaState.PAUSED
        else -> null
    }

    @Suppress("unused")
    private fun parseChapterDate(raw: String?): Long {
        if (raw.isNullOrBlank()) return 0L
        val iso = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss", Locale.US).apply {
            timeZone = TimeZone.getTimeZone("UTC")
        }
        return runCatching { iso.parse(raw)?.time ?: 0L }.getOrDefault(0L)
    }
}
