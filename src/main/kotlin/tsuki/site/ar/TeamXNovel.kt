package tsuki.site.ar

import tsuki.MangaLoaderContext
import tsuki.MangaSourceParser
import tsuki.config.ConfigKey
import tsuki.core.PagedMangaParser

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

import tsuki.util.generateUid
import tsuki.util.urlEncoded
import tsuki.util.attrAsRelativeUrl
import tsuki.util.flattenTo
import tsuki.util.mapToSet
import tsuki.util.oneOrThrowIfMany
import tsuki.util.parseHtml
import tsuki.util.requireElementById
import tsuki.util.requireSrc
import tsuki.util.selectFirstOrThrow
import tsuki.util.src
import tsuki.util.toAbsoluteUrl
import tsuki.util.toRelativeUrl
import tsuki.util.toTitleCase

import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import org.jsoup.nodes.Element
import java.util.EnumSet

@MangaSourceParser("TEAMXNOVEL", "TeamXNovel", "ar")
internal class TeamXNovel(context: MangaLoaderContext) :
    PagedMangaParser(context, MangaParserSource.TEAMXNOVEL, 40) {

    override val availableSortOrders: Set<SortOrder> = EnumSet.of(SortOrder.UPDATED, SortOrder.POPULARITY)

    override val configKeyDomain = ConfigKey.Domain("fareeqx.com")

    override fun onCreateConfig(keys: MutableCollection<ConfigKey<*>>) {
        super.onCreateConfig(keys)
        keys.add(userAgentKey)
    }

    override val filterCapabilities: MangaListFilterCapabilities
        get() = MangaListFilterCapabilities(
            isSearchSupported = true,
        )

    override suspend fun getFilterOptions() = MangaListFilterOptions(
        availableTags = fetchAvailableTags(),
        availableContentTypes = EnumSet.of(
            ContentType.MANGA,
            ContentType.MANHWA,
            ContentType.MANHUA,
        ),
    )

    override suspend fun getListPage(page: Int, order: SortOrder, filter: MangaListFilter): List<Manga> {
        val query = filter.query
        val url = buildString {
            append("https://")
            append(domain)
            when {
                !query.isNullOrEmpty() -> {
                    append("/?search=")
                    append(query.urlEncoded())
                    append("&page=")
                    append(page)
                }

                // The latest updates can't be filtered, the full catalog can
                order == SortOrder.UPDATED && filter.tags.isEmpty() && filter.types.isEmpty() -> {
                    append("/?page=")
                    append(page)
                }

                else -> {
                    append("/series?page=")
                    append(page)

                    filter.tags.oneOrThrowIfMany()?.let {
                        append("&genre=")
                        append(it.key.urlEncoded())
                    }

                    filter.types.oneOrThrowIfMany()?.let {
                        append("&type=")
                        append(
                            when (it) {
                                ContentType.MANGA -> "مانجا ياباني"
                                ContentType.MANHWA -> "مانهوا كورية"
                                ContentType.MANHUA -> "مانها صيني"
                                else -> ""
                            }.urlEncoded(),
                        )
                    }
                }
            }
        }
        val doc = webClient.httpGet(url).parseHtml()
        return doc.select("div.listupd .bs .bsx").ifEmpty {
            // Not a.box, those are the popular titles shown beside every page
            doc.select("div.post-body div.box")
        }.map { div ->
            val href = div.selectFirstOrThrow("a").attrAsRelativeUrl("href")
            Manga(
                id = generateUid(href),
                title = div.select(".tt, h3").text(),
                altTitles = emptySet(),
                url = href,
                publicUrl = href.toAbsoluteUrl(domain),
                rating = RATING_UNKNOWN,
                contentRating = null,
                coverUrl = div.selectFirstOrThrow("img").src()?.replace("thumbnail_", ""),
                tags = emptySet(),
                state = parseState(div.selectFirst(".status")?.text()),
                authors = emptySet(),
                source = source,
            )
        }
    }

    private fun parseState(status: String?): MangaState? = when (status) {
        "مستمرة" -> MangaState.ONGOING
        "مكتمل" -> MangaState.FINISHED
        "متوقف" -> MangaState.PAUSED
        "متروك" -> MangaState.ABANDONED
        "قادم قريبًا" -> MangaState.UPCOMING
        else -> null
    }

    private suspend fun fetchAvailableTags(): Set<MangaTag> {
        val doc = webClient.httpGet("https://$domain/series").parseHtml()
        return doc.requireElementById("select_genre").select("option[value]:not([value=''])").mapToSet {
            MangaTag(
                key = it.attr("value"),
                title = it.text().toTitleCase(sourceLocale),
                source = source,
            )
        }
    }

    override suspend fun getDetails(manga: Manga): Manga {
        val doc = webClient.httpGet(manga.url.toAbsoluteUrl(domain)).parseHtml()
        val mangaUrl = manga.url.toAbsoluteUrl(domain)
        val maxPageChapterSelect = doc.select(".pagination .page-item a")
        var maxPageChapter = 1
        if (maxPageChapterSelect.isNotEmpty()) {
            maxPageChapterSelect.forEach {
                val i = it.attr("href").substringAfterLast("=").toInt()
                if (i > maxPageChapter) {
                    maxPageChapter = i
                }
            }
        }
        return manga.copy(
            title = doc.selectFirst(".author-info-title h1")?.text()?.ifEmpty { null } ?: manga.title,
            coverUrl = manga.coverUrl ?: doc.selectFirst("meta[property=og:image]")?.attr("content"),
            state = parseState(doc.selectFirstOrThrow(".full-list-info:contains(الحالة:) a").text()),
            tags = doc.select(".review-author-info a").mapToSet { a ->
                MangaTag(
                    key = a.text(),
                    title = a.text(),
                    source = source,
                )
            },
            description = doc.selectFirstOrThrow(".review-content").html(),
            chapters = run {
                if (maxPageChapter == 1) {
                    parseChapters(doc, manga.url)
                } else {
                    coroutineScope {
                        val result = ArrayList(parseChapters(doc, manga.url))
                        result.ensureCapacity(result.size * maxPageChapter)
                        (2..maxPageChapter).map { i ->
                            async {
                                loadChapters(mangaUrl, manga.url, i)
                            }
                        }.awaitAll()
                            .flattenTo(result)
                        result
                    }
                }
            }.distinctBy { it.id }.reversed(), // Some chapters are listed twice
        )
    }

    private suspend fun loadChapters(baseUrl: String, mangaUrl: String, page: Int): List<MangaChapter> {
        return parseChapters(webClient.httpGet("$baseUrl?page=$page").parseHtml().body(), mangaUrl)
    }

    private fun parseChapters(root: Element, mangaUrl: String): List<MangaChapter> {
        // Try current website structure first (enhanced-chapters-grid)
        val chapters = root.select("div.enhanced-chapters-grid a.chapter-link").ifEmpty {
            // Fallback to potential alternative structures
            root.select("div.chapter-card a").ifEmpty {
                root.select("div.eplister ul a").ifEmpty {
                    root.select("#chapter-contact .eplister ul li a")
                }
            }
        }

        return chapters.map { element ->
            val card = element.closest(".chapter-card")
            // Paid chapters all link to "#", but their address follows the same pattern as the free ones
            val isLocked = element.attr("href") == "#"
            val url = if (isLocked) {
                "$mangaUrl/${card?.attr("data-number")?.ifEmpty { null } ?: element.attr("data-bs-whatever")}"
            } else {
                element.attrAsRelativeUrl("href")
            }

            // Extract chapter number and title from current structure
            val chpNum = element.select(".chapter-number").text()
            val chpTitle = element.select(".chapter-title").text()

            // Fallback to old structure if current selectors are empty
            val finalChpNum = chpNum.ifEmpty {
                element.select("div.chapter-info div.chapter-number").text().ifEmpty {
                    element.select("div.epl-num").text()
                }
            }
            val finalChpTitle = chpTitle.ifEmpty {
                element.select("div.chapter-info div.chapter-title").text().ifEmpty {
                    element.select("div.epl-title").text()
                }
            }

            val title = when {
                finalChpNum.isNotBlank() -> "$finalChpNum - $finalChpTitle"
                else -> finalChpTitle
            }

            // Try to extract chapter number from data attribute or URL
            val chapterNumber = card?.attr("data-number")?.toFloatOrNull()
                ?: finalChpNum.filter { it.isDigit() || it == '.' }.toFloatOrNull()
                ?: url.substringAfterLast('/').toFloatOrNull()
                ?: 0f

            MangaChapter(
                id = generateUid(url),
                title = if (isLocked) "🔒 $title" else title,
                number = chapterNumber,
                volume = 0,
                url = url,
                scanlator = null,
                uploadDate = card?.attr("data-date")?.toLongOrNull()?.times(1000L) ?: 0L,
                branch = null,
                source = source,
            )
        }
    }

    override suspend fun getPages(chapter: MangaChapter): List<MangaPage> {
        val fullUrl = chapter.url.toAbsoluteUrl(domain)
        val doc = webClient.httpGet(fullUrl).parseHtml()
        // A paid chapter leads back to the title page
        val images = doc.select(".image_list img, .image_list canvas")
        if (images.isEmpty()) throw Exception("Chapter is locked or has no pages")
        return images.map { img ->
            val url = when {
                img.hasAttr("src") -> img.requireSrc().toRelativeUrl(domain)
                else -> img.attrAsRelativeUrl("data-src")
            }

            MangaPage(
                id = generateUid(url),
                url = url,
                preview = null,
                source = source,
            )
        }
    }
}
