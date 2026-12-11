package tsuki.site.en.nsfw

import tsuki.MangaLoaderContext
import tsuki.MangaSourceParser
import tsuki.parsers.MadaraParser

import tsuki.model.ContentRating
import tsuki.model.ContentType
import tsuki.model.Manga
import tsuki.model.MangaListFilter
import tsuki.model.MangaParserSource
import tsuki.model.RATING_UNKNOWN
import tsuki.model.SortOrder

import tsuki.util.generateUid
import tsuki.util.parseHtml
import tsuki.util.toAbsoluteUrl
import tsuki.util.toRelativeUrl

import org.jsoup.nodes.Document


@MangaSourceParser("ALLPORNCOMIC", "AllPornComic", "en", ContentType.HENTAI)
internal class AllPornComic(context: MangaLoaderContext) :
    MadaraParser(context, MangaParserSource.ALLPORNCOMIC, "allporncomic.com", pageSize = 24) {
    override val withoutAjax = true
    override val listUrl = "genresa/"
    override val tagPrefix = "porncomic-category/"
    override val selectGenres = "li.cat-item a[href*=porncomic-category/]"
    override val datePattern = "MMMM dd, yyyy"

    override val filterCapabilities
        get() = super.filterCapabilities.copy(
            isMultipleTagsSupported = false,
            isSearchWithFiltersSupported = false,
            isYearSupported = false,
            isAuthorSearchSupported = false,
        )

    override suspend fun getFilterOptions() = super.getFilterOptions().copy(
        availableStates = emptySet(),
        availableContentRating = emptySet(),
    )

    override suspend fun getListPage(page: Int, order: SortOrder, filter: MangaListFilter): List<Manga> {
        val query = filter.query?.trim().orEmpty()
        if (query.isNotEmpty()) return search(query, page)

        val sort = when (order) {
            SortOrder.POPULARITY -> "views"
            SortOrder.UPDATED -> "latest"
            SortOrder.NEWEST -> "new-manga"
            SortOrder.ALPHABETICAL -> "alphabet"
            SortOrder.RATING -> "rating"
            else -> ""
        }
        val url = buildString {
            append("https://").append(domain).append('/')
            append(filter.tags.firstOrNull()?.let { "$tagPrefix${it.key}/" } ?: "porncomic/")
            if (page > 0) append("page/").append(page + 1).append('/')
            append("?m_orderby=").append(sort)
        }
        return parseMangaList(webClient.httpGet(url).parseHtml())
    }

    // Cards keep the title in h3.mdr-cg-title, which the base selectors miss.
    override fun parseMangaList(doc: Document): List<Manga> {
        val titles = doc.select("div.page-item-detail").associate { div ->
            val a = div.selectFirst("a[href]")
            a?.attr("href")?.toRelativeUrl(domain) to
                (div.selectFirst("h3.mdr-cg-title a")?.text() ?: a?.attr("title")).orEmpty().trim()
        }
        return super.parseMangaList(doc).map { manga ->
            if (manga.title.isNotBlank()) manga else manga.copy(title = titles[manga.url].orEmpty())
        }
    }

    // The site's own search box (Ajax Search Pro); its WordPress ?s= search returns no results.
    private suspend fun search(query: String, page: Int): List<Manga> {
        val payload = mapOf(
            "action" to "ajaxsearchpro_search",
            "aspp" to query,
            "asid" to "2",
            "asp_inst_id" to "2_1",
            "asp_call_num" to page.toString(),
            "options" to "qtranslate_lang=0&filters_changed=0&filters_initial=1&device=1",
        )
        val doc = webClient.httpPost("https://$domain/wp-admin/admin-ajax.php", payload).parseHtml()
        return doc.select("div.item[data-id]").mapNotNull { item ->
            val a = item.selectFirst("h3 a.asp_res_url") ?: return@mapNotNull null
            val href = a.attr("href").toRelativeUrl(domain)
            val title = a.ownText().trim().ifEmpty { return@mapNotNull null }
            Manga(
                id = generateUid(href),
                url = href,
                publicUrl = href.toAbsoluteUrl(domain),
                coverUrl = item.selectFirst("img")?.attr("src")?.ifEmpty { null },
                title = title,
                altTitles = emptySet(),
                rating = RATING_UNKNOWN,
                tags = emptySet(),
                authors = emptySet(),
                state = null,
                source = source,
                contentRating = ContentRating.ADULT,
            )
        }
    }
}
