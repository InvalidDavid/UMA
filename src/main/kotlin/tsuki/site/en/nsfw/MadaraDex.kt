package tsuki.site.en.nsfw

import tsuki.MangaLoaderContext
import tsuki.MangaSourceParser
import tsuki.config.ConfigKey
import tsuki.network.CommonHeaders
import tsuki.network.UserAgents
import tsuki.parsers.MadaraParser
import tsuki.exception.ParseException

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
import tsuki.util.getCookies
import tsuki.util.insertCookies
import tsuki.util.nullIfEmpty
import tsuki.util.parseHtml
import tsuki.util.toAbsoluteUrl
import tsuki.util.toRelativeUrl

import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Interceptor
import okhttp3.Response
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.text.SimpleDateFormat
import java.util.EnumSet
import java.util.Locale

private const val F_URL = "fullUrl="

@MangaSourceParser("MADARADEX", "MadaraDex", "en", ContentType.HENTAI)
internal class MadaraDex(context: MangaLoaderContext) :
    MadaraParser(context, MangaParserSource.MADARADEX, "madaradex.org", pageSize = 24) {

    init {
        context.cookieJar.insertCookies(domain, "wpmanga-adault=1")
    }

    override fun onCreateConfig(keys: MutableCollection<ConfigKey<*>>) {
        super.onCreateConfig(keys)
        keys.remove(userAgentKey)
    }

    override fun getRequestHeaders() = super.getRequestHeaders()
        .newBuilder()
        .set(CommonHeaders.USER_AGENT, UserAgents.CHROME_DESKTOP)
        .set(CommonHeaders.REFERER, "https://$domain/")
        .build()

    override val authUrl: String
        get() = "https://$domain"

    override suspend fun isAuthorized(): Boolean {
        return context.cookieJar.getCookies(domain).any {
            it.name.contains("cm_uaid")
        }
    }

    override val listUrl = "title/"
    override val tagPrefix = "genre/"
    override val postReq = true
    override val stylePage = ""

    override val availableSortOrders: Set<SortOrder> = EnumSet.of(
        SortOrder.UPDATED,
        SortOrder.NEWEST,
        SortOrder.POPULARITY,
    )

    override val filterCapabilities: MangaListFilterCapabilities
        get() = MangaListFilterCapabilities(
            isMultipleTagsSupported = true,
            isTagsExclusionSupported = true,
            isSearchSupported = true,
            isSearchWithFiltersSupported = true,
        )

    override suspend fun getFilterOptions() = MangaListFilterOptions(
        availableTags = fetchAvailableTags(),
        availableStates = EnumSet.of(
            MangaState.ONGOING,
            MangaState.FINISHED,
            MangaState.PAUSED,
            MangaState.ABANDONED,
        ),
    )

    override suspend fun fetchAvailableTags(): Set<MangaTag> {
        val doc = webClient.httpGet("https://$domain/all/").parseHtml()
        return doc.select("select[name^=genre_state]").mapNotNullTo(LinkedHashSet()) { select ->
            val id = select.attr("name").substringAfter('[').substringBefore(']')
            val title = select.parent()?.ownText()?.trim()
            if (id.isEmpty() || title.isNullOrEmpty()) null else MangaTag(title, id, source)
        }
    }

    override suspend fun getListPage(page: Int, order: SortOrder, filter: MangaListFilter): List<Manga> {
        val url = "https://$domain/all/".toHttpUrl().newBuilder().apply {
            addQueryParameter("mdxr_index", "1")
            addQueryParameter("mdxr_page", (page + 1).toString())
            addQueryParameter(
                "order",
                when (order) {
                    SortOrder.NEWEST -> "new"
                    SortOrder.POPULARITY -> "popular"
                    else -> "latest"
                },
            )
            filter.query?.takeIf { it.isNotBlank() }?.let { addQueryParameter("q", it) }
            filter.states.firstOrNull()?.let { state ->
                addQueryParameter(
                    "status",
                    when (state) {
                        MangaState.FINISHED -> "end"
                        MangaState.PAUSED -> "on-hold"
                        MangaState.ABANDONED -> "canceled"
                        else -> "on-going"
                    },
                )
            }
            filter.tags.forEach { addQueryParameter("genre_state[${it.key}]", "include") }
            filter.tagsExclude.forEach { addQueryParameter("genre_state[${it.key}]", "exclude") }
            if (filter.tags.size > 1) addQueryParameter("match", "all")
        }.build()
        val doc = webClient.httpGet(url).parseHtml()
        return doc.select("article.mdxr-card").mapNotNull { card ->
            val a = card.selectFirst("h3 a[href]") ?: return@mapNotNull null
            val href = a.attr("abs:href").toRelativeUrl(domain)
            Manga(
                id = generateUid(href),
                title = a.text().trim().ifEmpty { a.attr("title") },
                url = href,
                publicUrl = href.toAbsoluteUrl(domain),
                coverUrl = card.selectFirst("img.mdxr-cover")?.attr("abs:src"),
                altTitles = emptySet(),
                rating = RATING_UNKNOWN,
                contentRating = ContentRating.ADULT,
                tags = emptySet(),
                state = null,
                authors = emptySet(),
                source = source,
            )
        }
    }

    override suspend fun resolveLink(resolver: LinkResolver, link: HttpUrl): Manga? {
        if (link.host != domain) return null
        val segments = link.pathSegments.filter { it.isNotEmpty() }
        if (segments.size != 2 || segments[0] != "title") return null
        val href = "/title/${segments[1]}/"
        return getDetails(
            Manga(
                id = generateUid(href),
                title = "",
                url = href,
                publicUrl = href.toAbsoluteUrl(domain),
                coverUrl = null,
                altTitles = emptySet(),
                rating = RATING_UNKNOWN,
                contentRating = ContentRating.ADULT,
                tags = emptySet(),
                state = null,
                authors = emptySet(),
                source = source,
            ),
        )
    }

    override suspend fun getDetails(manga: Manga): Manga {
        val doc = webClient.httpGet(manga.url.toAbsoluteUrl(domain)).parseHtml()
        val state = when (doc.selectFirst("[data-series-status]")?.attr("data-series-status")) {
            "on-going" -> MangaState.ONGOING
            "end" -> MangaState.FINISHED
            "on-hold" -> MangaState.PAUSED
            "canceled" -> MangaState.ABANDONED
            else -> null
        }
        return manga.copy(
            title = doc.selectFirst("h1#mdxr-series-title")?.text()?.trim() ?: manga.title,
            coverUrl = doc.selectFirst("img.mdxr-cover")?.attr("abs:src") ?: manga.coverUrl,
            altTitles = doc.select(".mdxr-alternative-copy").mapNotNullTo(HashSet()) { it.text().trim().nullIfEmpty() },
            description = doc.selectFirst("#mdxr-summary-text")?.html(),
            tags = doc.select("a[href*=/genre/]").mapNotNullTo(LinkedHashSet()) { a ->
                val key = a.attr("href").trimEnd('/').substringAfterLast('/')
                val title = a.text().trim()
                if (key.isEmpty() || title.isEmpty()) null else MangaTag(title, key, source)
            },
            authors = doc.select("a[href*=/authors/], a[href*=/artists/]").mapNotNullTo(LinkedHashSet()) {
                it.text().trim().nullIfEmpty()
            },
            state = state,
            contentRating = ContentRating.ADULT,
            chapters = parseChapters(doc),
        )
    }

    private fun parseChapters(doc: Document): List<MangaChapter> {
        val dateFormat = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.ROOT)
        return doc.select("li.wp-manga-chapter > a[href]").map { a -> parseChapter(a, dateFormat) }.reversed()
    }

    private fun parseChapter(a: Element, dateFormat: SimpleDateFormat): MangaChapter {
        val href = a.attr("abs:href").toRelativeUrl(domain)
        val nameEl = a.selectFirst("span.mdxr-chapter-name")
        val title = nameEl?.text()?.trim()?.nullIfEmpty() ?: a.text().trim()
        val date = a.parent()?.selectFirst("time.chapter-release-date")?.attr("datetime")
        return MangaChapter(
            id = generateUid(href),
            title = title,
            number = nameEl?.attr("data-chapter-number")?.toFloatOrNull() ?: 0f,
            volume = 0,
            url = href,
            uploadDate = runCatching { dateFormat.parse(date!!)!!.time }.getOrDefault(0L),
            source = source,
            scanlator = null,
            branch = null,
        )
    }


    override suspend fun getPages(chapter: MangaChapter): List<MangaPage> {

        val fullUrl = chapter.url.toAbsoluteUrl(domain)

        val doc = webClient
            .httpGet(fullUrl)
            .parseHtml()


        val images = extractImages(doc)


        if (images.isEmpty()) {
            val message = if (doc.selectFirst("img[data-mdx-chapter-claim]") != null) {
                "This site only shows chapter images after a browser security check, open the chapter in the browser to read it"
            } else {
                "No images found"
            }
            throw ParseException(message, fullUrl)
        }


        return images.map { image ->

            val imageUrl = image
                .toRelativeUrl(domain)
                .toHttpUrl()
                .newBuilder()
                .fragment(F_URL + fullUrl)
                .build()
                .toString()


            MangaPage(
                id = generateUid(imageUrl),
                url = imageUrl,
                preview = null,
                source = source,
            )
        }
    }


    private fun extractImages(document: Document): List<String> {

        val pageBreakImages =
            document
                .select("div.page-break img")
                .mapNotNull {
                    it.attr("data-src")
                        .ifBlank {
                            it.attr("src")
                        }
                        .nullIfEmpty()
                }


        if (pageBreakImages.isNotEmpty()) {
            return pageBreakImages
        }


        return document
            .body()
            .select(selectBodyPage)
            .flatMap { body ->
                body.select(selectPage)
                    .flatMap { page ->
                        page.select("img")
                            .mapNotNull {
                                it.attr("src")
                                    .nullIfEmpty()
                            }
                    }
            }
    }


    override fun intercept(chain: Interceptor.Chain): Response {
        val request = chain.request()
        val url = request.url

        val fullUrl = url.fragment
            ?.substringAfter(F_URL, "")

        if (!fullUrl.isNullOrEmpty()) {

            copyCookies()

            val cleanUrl = url.newBuilder()
                .fragment(null)
                .build()

            val newRequest = request.newBuilder()
                .header(
                    CommonHeaders.REFERER,
                    fullUrl
                )
                .header(
                    CommonHeaders.USER_AGENT,
                    UserAgents.CHROME_DESKTOP
                )
                .url(cleanUrl)
                .build()

            return chain.proceed(newRequest)
        }

        return super.intercept(chain)
    }


    private fun copyCookies() {
        val cookies = context.cookieJar.getCookies(domain)

        cookies.forEach {
            context.cookieJar.insertCookies(
                "cdn.$domain",
                "${it.name}=${it.value}"
            )
        }
    }
}
