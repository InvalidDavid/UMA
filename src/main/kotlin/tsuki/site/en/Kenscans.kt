package tsuki.site.en

import tsuki.MangaLoaderContext
import tsuki.MangaSourceParser
import tsuki.parsers.MadaraParser

import tsuki.model.RATING_UNKNOWN
import tsuki.model.Manga
import tsuki.model.MangaParserSource
import tsuki.model.MangaTag
import tsuki.model.SortOrder

import tsuki.util.attrAsRelativeUrl
import tsuki.util.generateUid
import tsuki.util.mapNotNullToSet
import tsuki.util.parseHtml
import tsuki.util.selectFirstOrThrow
import tsuki.util.src
import tsuki.util.textOrNull
import tsuki.util.toAbsoluteUrl
import tsuki.util.toTitleCase

import org.jsoup.nodes.Document
import java.util.EnumSet

@MangaSourceParser("KENSCANS", "Kenscans", "en")
internal class Kenscans(context: MangaLoaderContext) :
    MadaraParser(context, MangaParserSource.KENSCANS, "kensscan.com") {

    override val withoutAjax = true
    override val selectChapter = "li.wp-manga-chapter:not(.kvp-row--locked)"

    override val availableSortOrders: Set<SortOrder> = EnumSet.of(
        SortOrder.UPDATED,
        SortOrder.POPULARITY,
        SortOrder.NEWEST,
        SortOrder.ALPHABETICAL,
        SortOrder.RELEVANCE,
    )

    override suspend fun fetchAvailableTags(): Set<MangaTag> {
        val doc = webClient.httpGet("https://$domain/?s=&post_type=wp-manga").parseHtml()
        return doc.select("input[name='genre[]']").mapNotNullToSet { input ->
            val key = input.attr("value").ifEmpty { return@mapNotNullToSet null }
            val title = input.nextElementSibling()?.textOrNull() ?: return@mapNotNullToSet null
            MangaTag(
                key = key,
                title = title.toTitleCase(sourceLocale),
                source = source,
            )
        }
    }

    override fun parseMangaList(doc: Document): List<Manga> {
        val items = doc.select("div.manga-item, div.c-tabs-item__content")
        if (items.isEmpty()) return super.parseMangaList(doc)
        return items.map { div ->
            val a = div.selectFirstOrThrow("h3 a")
            val href = a.attrAsRelativeUrl("href")
            Manga(
                id = generateUid(href),
                url = href,
                publicUrl = href.toAbsoluteUrl(domain),
                coverUrl = div.selectFirst("img")?.src(),
                title = a.text(),
                altTitles = emptySet(),
                rating = RATING_UNKNOWN,
                tags = div.select("div.manga-genre-list a, .mg_genres a").mapNotNullToSet { tag ->
                    MangaTag(
                        key = tag.attr("href").removeSuffix("/").substringAfterLast('/'),
                        title = tag.textOrNull()?.toTitleCase(sourceLocale) ?: return@mapNotNullToSet null,
                        source = source,
                    )
                },
                authors = emptySet(),
                state = null,
                source = source,
                contentRating = null,
            )
        }
    }
}
