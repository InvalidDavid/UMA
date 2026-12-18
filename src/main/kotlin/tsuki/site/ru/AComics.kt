package tsuki.site.ru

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
import tsuki.util.attrAsAbsoluteUrl
import tsuki.util.attrAsRelativeUrl
import tsuki.util.generateUid
import tsuki.util.insertCookies
import tsuki.util.mapNotNullToSet
import tsuki.util.oneOrThrowIfMany
import tsuki.util.parseHtml
import tsuki.util.requireSrc
import tsuki.util.selectFirstOrThrow
import tsuki.util.textOrNull
import tsuki.util.toAbsoluteUrl

import androidx.collection.ArrayMap
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.HttpUrl
import org.jsoup.nodes.Document
import java.util.EnumSet
import kotlin.collections.toSet

@MangaSourceParser("ACOMICS", "AComics", "ru", ContentType.COMICS)
internal class AComics(context: MangaLoaderContext) :
    PagedMangaParser(context, MangaParserSource.ACOMICS, pageSize = 10) {

    override val availableSortOrders: Set<SortOrder> = EnumSet.of(
        SortOrder.UPDATED,
        SortOrder.ALPHABETICAL,
        SortOrder.POPULARITY,
    )

    override val configKeyDomain = ConfigKey.Domain("acomics.ru")

    override val filterCapabilities: MangaListFilterCapabilities
        get() = MangaListFilterCapabilities(
            isMultipleTagsSupported = true,
            isSearchSupported = true,
        )

    init {
        paginator.firstPage = 0
        searchPaginator.firstPage = 0
        context.cookieJar.insertCookies(domain, "ageRestrict=18")
    }

    override suspend fun getFilterOptions() = MangaListFilterOptions(
        availableTags = getOrCreateTagMap().values.toSet(),
        availableStates = EnumSet.of(MangaState.ONGOING, MangaState.FINISHED),
    )

    override suspend fun getListPage(
        page: Int,
        order: SortOrder,
        filter: MangaListFilter,
    ): List<Manga> {
        val url = buildString {
            append("https://")
            append(domain)
            when {
                !filter.query.isNullOrEmpty() -> {
                    if (page > 0) {
                        return emptyList()
                    }
                    append("/search?keyword=")
                    append(filter.query)
                }

                else -> {
                    append("/comics?ratings[]=1&ratings[]=2&ratings[]=3&ratings[]=4&ratings[]=5&ratings[]=6&skip=")
                    append(page * 10)
                    append("&sort=")
                    append(
                        when (order) {
                            SortOrder.UPDATED -> "last_update"
                            SortOrder.ALPHABETICAL -> "serial_name"
                            SortOrder.POPULARITY -> "subscr_count"
                            else -> "last_update"
                        },
                    )

                    if (filter.tags.isNotEmpty()) {
                        append("&categories=")
                        append(filter.tags.joinToString(separator = ",") { it.key })
                    }

                    if (filter.states.isNotEmpty()) {
                        append("&updatable=")
                        append(
                            filter.states.oneOrThrowIfMany().let {
                                when (it) {
                                    MangaState.ONGOING -> "yes"
                                    MangaState.FINISHED -> "no"
                                    else -> "0"
                                }
                            },
                        )
                    }
                }
            }
        }

        return parseMangaList(webClient.httpGet(url).parseHtml())
    }

    private fun parseMangaList(docs: Document): List<Manga> {
        return docs.select("section.serial-card").map {
            val a = it.selectFirstOrThrow("a.cover")
            val url = a.attrAsRelativeUrl("href") + "/about"
            Manga(
                // ids were made from the absolute url; keep them
                id = generateUid("https://acomics.ru$url"),
                url = url,
                title = it.selectFirstOrThrow("h2.title a").text(),
                altTitles = emptySet(),
                publicUrl = url.toAbsoluteUrl(domain),
                rating = RATING_UNKNOWN,
                contentRating = if (isNsfwSource) ContentRating.ADULT else null,
                coverUrl = a.selectFirstOrThrow("img").attrAsAbsoluteUrl("data-real-src"),
                tags = emptySet(),
                state = null,
                authors = emptySet(),
                source = source,
            )
        }
    }

    private var tagCache: ArrayMap<String, MangaTag>? = null
    private val mutex = Mutex()

    private suspend fun getOrCreateTagMap(): Map<String, MangaTag> = mutex.withLock {
        tagCache?.let { return@withLock it }
        val tagMap = ArrayMap<String, MangaTag>()
        val tagElements = webClient.httpGet("https://$domain/comics")
            .parseHtml()
            .select("form.catalog-filters-form fieldset.categories label")
        for (el in tagElements) {
            val name = el.ownText().trim()
            val key = el.selectFirstOrThrow("input[name='categories[]']").attr("value")
            tagMap[name] = MangaTag(
                title = name,
                key = key,
                source = source,
            )
        }
        tagCache = tagMap
        return@withLock tagMap
    }

    override suspend fun getDetails(manga: Manga): Manga {
        val doc = webClient.httpGet(manga.url.toAbsoluteUrl(domain)).parseHtml()
        val tagMap = getOrCreateTagMap()
        val tags = doc.select("p.serial-about-badges .category").mapNotNullToSet { tagMap[it.text()] }
        val author = doc.selectFirst("p.serial-about-authors a")?.textOrNull()
        return manga.copy(
            tags = tags,
            description = doc.selectFirst("section.serial-about-text")?.textOrNull(),
            authors = setOfNotNull(author),
            chapters = listOf(
                MangaChapter(
                    id = manga.id,
                    title = manga.title,
                    number = 1f,
                    volume = 0,
                    url = manga.url.replace("/about", "/"),
                    scanlator = null,
                    uploadDate = 0,
                    branch = null,
                    source = source,
                ),
            ),
        )
    }

    override suspend fun resolveLink(resolver: LinkResolver, link: HttpUrl): Manga? {
        val slug = link.pathSegments.firstOrNull()?.takeIf { it.startsWith("~") && it.length > 1 } ?: return null
        val url = "/$slug/about"
        val doc = webClient.httpGet(url.toAbsoluteUrl(domain)).parseHtml()
        return getDetails(
            Manga(
                id = generateUid("https://acomics.ru$url"),
                url = url,
                title = doc.selectFirstOrThrow("h1").text(),
                altTitles = emptySet(),
                publicUrl = url.toAbsoluteUrl(domain),
                rating = RATING_UNKNOWN,
                contentRating = if (isNsfwSource) ContentRating.ADULT else null,
                coverUrl = doc.selectFirst("meta[property=og:image]")?.attrAsAbsoluteUrl("content"),
                tags = emptySet(),
                state = null,
                authors = emptySet(),
                source = source,
            ),
        )
    }

    override suspend fun getPages(chapter: MangaChapter): List<MangaPage> {
        val doc = webClient.httpGet((chapter.url + "1").toAbsoluteUrl(domain)).parseHtml()
        val totalPages = doc.selectFirstOrThrow("nav.reader-navigator[data-issue-count]")
            .attr("data-issue-count")
            .toInt()
        return (1..totalPages).map {
            val url = chapter.url + it
            MangaPage(
                id = generateUid(url),
                url = url,
                preview = null,
                source = source,
            )
        }
    }

    override suspend fun getPageUrl(page: MangaPage): String {
        val doc = webClient.httpGet(page.url.toAbsoluteUrl(domain)).parseHtml()
        return doc.selectFirstOrThrow("section.reader-issue img.issue").requireSrc()
    }
}
