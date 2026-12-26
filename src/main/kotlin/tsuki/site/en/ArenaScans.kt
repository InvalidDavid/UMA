package tsuki.site.en

import tsuki.MangaLoaderContext
import tsuki.MangaSourceParser
import tsuki.parsers.MangaThemesia

import tsuki.model.ContentType
import tsuki.model.Manga
import tsuki.model.MangaListFilter
import tsuki.model.MangaListFilterOptions
import tsuki.model.MangaParserSource
import tsuki.model.MangaState
import tsuki.model.MangaTag
import tsuki.model.SortOrder

import tsuki.util.parseHtml
import tsuki.util.toTitleCase
import tsuki.util.urlEncoded

import org.jsoup.nodes.Element
import java.util.EnumSet

@MangaSourceParser("ARENASCANS", "Arena Scans", "en")
internal class ArenaScans(context: MangaLoaderContext) :
    MangaThemesia(context, MangaParserSource.ARENASCANS, "arenascan.com") {

    override val searchSelector = ".mrc-titles .mrc-title"
    override val relatedSelector = ".mrc-panel--related .mrc-card"

    // the site has no "dropped" status
    override suspend fun getFilterOptions(): MangaListFilterOptions = super.getFilterOptions().copy(
        availableStates = EnumSet.of(MangaState.ONGOING, MangaState.FINISHED, MangaState.PAUSED),
    )

    override suspend fun fetchGenres(): Set<MangaTag> =
        webClient.httpGet("https://$domain/$mangaDirectory/").parseHtml()
            .select(".mrc-chips__list label")
            .mapNotNull { label ->
                val key = label.selectFirst("input")?.attr("value").orEmpty()
                val title = label.text().trim()
                if (key.isEmpty() || title.isEmpty()) return@mapNotNull null
                MangaTag(key = key, title = title.toTitleCase(sourceLocale), source = source)
            }
            .distinctBy { it.title }
            .toCollection(LinkedHashSet())

    // search is "q" here, not "s", and it has pages and works together with the filters
    override suspend fun getListPage(page: Int, order: SortOrder, filter: MangaListFilter): List<Manga> {
        val url = buildString {
            append("https://$domain/$mangaDirectory/?page=$page")
            filter.query?.trim()?.takeIf { it.isNotEmpty() }?.let { append("&q=${it.urlEncoded()}") }
            when (filter.states.firstOrNull()) {
                MangaState.ONGOING -> append("&status=ongoing")
                MangaState.FINISHED -> append("&status=completed")
                MangaState.PAUSED -> append("&status=hiatus")
                else -> Unit
            }
            when (filter.types.firstOrNull()) {
                ContentType.MANGA -> append("&type=manga")
                ContentType.MANHWA -> append("&type=manhwa")
                ContentType.MANHUA -> append("&type=manhua")
                ContentType.COMICS -> append("&type=comic")
                ContentType.NOVEL -> append("&type=novel")
                else -> Unit
            }
            filter.tags.forEach { append("&genre[]=${it.key.urlEncoded()}") }
            append("&order=")
            append(
                when (order) {
                    SortOrder.POPULARITY -> "popular"
                    SortOrder.ADDED -> "latest"
                    SortOrder.ALPHABETICAL -> "title"
                    SortOrder.ALPHABETICAL_DESC -> "titlereverse"
                    else -> "update"
                },
            )
        }
        return parseMangaList(webClient.httpGet(url).parseHtml())
    }

    // the first link of a related card is its cover, which has no title
    override fun parseMangaElement(element: Element): Manga? {
        val manga = super.parseMangaElement(element) ?: return null
        val cardTitle = element.selectFirst(".mrc-card__title")?.text() ?: return manga
        return manga.copy(title = cardTitle)
    }
}
