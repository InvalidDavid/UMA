package tsuki.site.all.nsfw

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
import tsuki.model.MangaTag
import tsuki.model.RATING_UNKNOWN
import tsuki.model.SortOrder

import tsuki.util.LinkResolver
import tsuki.util.attrAsRelativeUrl
import tsuki.util.generateUid
import tsuki.util.mapToSet
import tsuki.util.nullIfEmpty
import tsuki.util.parseFailed
import tsuki.util.parseHtml
import tsuki.util.toAbsoluteUrl
import tsuki.util.urlEncoded

import okhttp3.HttpUrl

import java.util.EnumSet

@MangaSourceParser("MISSKON", "MissKon", type = ContentType.HENTAI)
internal class Misskon(context: MangaLoaderContext) : PagedMangaParser(context, MangaParserSource.MISSKON, 24) {

    override val configKeyDomain = ConfigKey.Domain("misskon.com")

    override fun onCreateConfig(keys: MutableCollection<ConfigKey<*>>) {
		super.onCreateConfig(keys)
		keys.add(userAgentKey)
	}

    override val availableSortOrders: Set<SortOrder> = EnumSet.of(
        SortOrder.UPDATED,
        SortOrder.POPULARITY
    )

    override val filterCapabilities: MangaListFilterCapabilities
		get() = MangaListFilterCapabilities(isSearchSupported = true)

    override suspend fun getFilterOptions(): MangaListFilterOptions {
        val doc = webClient.httpGet("https://$domain/categories/").parseHtml()
        val tags = doc.select(".tag-showcase-title a[href*=/tag/]").mapNotNull { a ->
            val key = a.attr("href").substringAfter("/tag/").trim('/')
            val title = a.text().trim()
            if (key.isEmpty() || title.isEmpty()) null else MangaTag(title = title, key = key, source = source)
        }.distinctBy { it.key }.distinctBy { it.title }
        return MangaListFilterOptions(availableTags = tags.toSet())
    }

    override suspend fun getListPage(page: Int, order: SortOrder, filter: MangaListFilter): List<Manga> {
        val url = buildString {
            append("https://")
            append(domain)
            when {
                !filter.query.isNullOrEmpty() -> {
                    append("/page/$page/")
                    append("?s=")
                    append((filter.query?.urlEncoded() ?: ""))
                }
                filter.tags.isNotEmpty() -> {
                    append("/tag/")
                    append(filter.tags.first().key)
                    append("/page/$page/")
                }
                order == SortOrder.POPULARITY -> {
                    // top3 has one page; its /page/2/ repeats page 1
                    if (page > 1) return emptyList()
                    append("/top3/")
                }
                else -> {
                    append("/page/$page")
                }
            }
        }

        val doc = webClient.httpGet(url).parseHtml()
        return doc.select("article.item-list").map { article ->
            val titleEl = article.selectFirst(".post-box-title")!!
            val href = titleEl.selectFirst("a")?.attrAsRelativeUrl("href")
                ?: article.parseFailed("Cannot find manga link")

            Manga(
                id = generateUid(href),
                title = titleEl.text(),
                altTitles = emptySet(),
                url = href,
                publicUrl = href.toAbsoluteUrl(domain),
                rating = RATING_UNKNOWN,
                contentRating = ContentRating.ADULT,
                // the first posts are not lazy-loaded and have no data-src
                coverUrl = article.selectFirst(".post-thumbnail img")?.let { img ->
                    img.absUrl("data-src").ifEmpty { img.absUrl("src").takeUnless { it.startsWith("data:") }.orEmpty() }
                }?.nullIfEmpty(),
                tags = setOf(),
                state = null,
                authors = emptySet(),
                source = source,
            )
        }
    }

    override suspend fun getDetails(manga: Manga): Manga {
        val doc = webClient.httpGet(manga.url.toAbsoluteUrl(domain)).parseHtml()
        val postInnerEl = doc.selectFirst("article > .post-inner")!!

        return manga.copy(
            title = doc.selectFirst("h1.post-title")?.text()?.nullIfEmpty() ?: manga.title,
            description = postInnerEl.selectFirst(".entry .box.info .box-inner-block")?.html().orEmpty(),
            tags = postInnerEl.select(".post-tag > a").mapToSet { a ->
                MangaTag(
                    key = a.text().lowercase(),
                    title = a.text(),
                    source = source
                )
            },
            chapters = listOf(
                MangaChapter(
                    id = manga.id,
                    title = "Oneshot", // 1 album, idk
                    number = 1f,
                    volume = 0,
                    url = manga.url,
                    scanlator = null,
                    uploadDate = 0L,
                    branch = null,
                    source = source
                )
            )
        )
    }

    override suspend fun resolveLink(resolver: LinkResolver, link: HttpUrl): Manga? {
        val slug = link.pathSegments.firstOrNull { it.isNotEmpty() } ?: return null
        if (slug == "tag" || slug == "page" || slug == "categories" || slug.startsWith("top")) return null
        val url = "/$slug/"
        return getDetails(
            Manga(
                id = generateUid(url),
                title = "",
                altTitles = emptySet(),
                url = url,
                publicUrl = url.toAbsoluteUrl(domain),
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

    override suspend fun getPages(chapter: MangaChapter): List<MangaPage> {
        val doc = webClient.httpGet(chapter.url.toAbsoluteUrl(domain)).parseHtml()
        val basePageUrl = doc.selectFirst("link[rel=canonical]")?.absUrl("href")
            ?: chapter.url.toAbsoluteUrl(domain)

        val pages = mutableListOf<MangaPage>()
        val pageLinks = doc.select("div.post-inner div.page-link:nth-child(1) .post-page-numbers")

        if (pageLinks.isEmpty()) {
            // Single page gallery
            return doc.select("div.post-inner > div.entry > p > img")
                .mapNotNull { img -> img.absUrl("data-src") }
                .mapIndexed { _, url ->
                    MangaPage(
                        id = generateUid(url),
                        url = url,
                        preview = null,
                        source = source
                    )
                }
        }

        // Multi-page gallery
        pageLinks.forEachIndexed { index, pageEl ->
            val pageDoc = when (index) {
                0 -> doc
                else -> {
                    val url = "$basePageUrl${pageEl.text()}/"
                    webClient.httpGet(url).parseHtml()
                }
            }

            pages.addAll(
                pageDoc.select("div.post-inner > div.entry > p > img")
                    .mapNotNull { img -> img.absUrl("data-src") }
                    .map { url ->
                        MangaPage(
                            id = generateUid(url),
                            url = url,
                            preview = null,
                            source = source
                        )
                    }
            )
        }
        return pages
    }
}
