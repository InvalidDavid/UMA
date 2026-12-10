package tsuki.site.id.nsfw

import tsuki.MangaLoaderContext
import tsuki.MangaSourceParser
import tsuki.parsers.MangaThemesia

import tsuki.model.ContentType
import tsuki.model.Manga
import tsuki.model.MangaChapter
import tsuki.model.MangaListFilter
import tsuki.model.MangaParserSource
import tsuki.model.MangaTag
import tsuki.model.RATING_UNKNOWN
import tsuki.model.SortOrder

import tsuki.util.mapNotNullToSet
import tsuki.util.parseHtml
import tsuki.util.toAbsoluteUrl
import tsuki.util.urlEncoded

import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.jsoup.nodes.Document
import java.text.SimpleDateFormat
import java.util.Locale

@MangaSourceParser("LUVYAA", "Luvyaa", "id", ContentType.HENTAI)
internal class Luvyaa(context: MangaLoaderContext) :
    MangaThemesia(context, MangaParserSource.LUVYAA, "v6.luvyaa.co") {

    override val dateFormat = SimpleDateFormat("dd/MM/yyyy", Locale("id"))

    override suspend fun getListPage(page: Int, order: SortOrder, filter: MangaListFilter): List<Manga> {
        val query = filter.query?.trim()
        if (!query.isNullOrEmpty()) {
            val url = "https://$domain/?s=${query.urlEncoded()}&page=$page"
            return parseMangaList(webClient.httpGet(url).parseHtml())
        }
        return super.getListPage(page, order, filter)
    }

    override suspend fun getDetails(manga: Manga): Manga = coroutineScope {
        val fullUrl = manga.url.toAbsoluteUrl(domain)
        val doc = webClient.httpGet(fullUrl).parseHtml()

        val chaptersDeferred = async { loadChapters(doc, manga.url) }

        val title = doc.selectFirst(
            "h1.entry-title, .ts-breadcrumb li:last-child span, .infomanga h1, .animefull h1",
        )?.text() ?: manga.title

        val description = doc.selectFirst(
            ".desc, .entry-content[itemprop=description], .summary__content, .sinopsis, .entry-content p",
        )?.text()?.trim().orEmpty()

        val coverUrl = doc.selectFirst(
            ".thumb img, .infomanga img, .summary_image img, .cover img, img.wp-post-image",
        )?.imgAttr() ?: manga.coverUrl

        val table = doc.selectFirst("table.infotable")
        val hasTable = table != null

        val v6Authors = doc.select(
            ".meta-item:has(> .meta-label:matchesOwn(^Author$)) .meta-pill, " +
                    ".meta-item:has(> .meta-label:matchesOwn(^Artist$)) .meta-pill",
        ).mapNotNull { it.text().cleanAuthor() }.toSet()

        val authors = v6Authors.ifEmpty {
            if (hasTable) {
                listOfNotNull(
                    table.selectFirst("tr:has(td:contains(Author)) td:last-child")?.text().cleanAuthor(),
                    table.selectFirst("tr:has(td:contains(Artist)) td:last-child")?.text().cleanAuthor(),
                ).toSet()
            } else {
                doc.select(".author, .artist, .fmed span, .tsinfo .imptdt:contains(Author) i, .spe span:contains(Author) a")
                    .mapNotNull { it.text().cleanAuthor() }
                    .toSet()
            }
        }

        val tags = doc.select(".mgen a, .gnr a, .seriestugenre a, .genres-content a")
            .mapNotNullToSet { a ->
                val text = a.text().trim()
                if (text.isNotBlank()) MangaTag(key = text.lowercase(), title = text, source = source) else null
            }

        val statusText = doc.selectFirst(".kh-status .status-text")?.text()?.takeIf { it.isNotBlank() }
            ?: if (hasTable) {
                table.selectFirst("tr:has(td:contains(Status)) td:last-child")?.text()
            } else {
                doc.select(".imptdt:contains(Status) i, .tsinfo .imptdt:contains(Status) a, .fmed b:contains(Status)+span span")
                    .text()
                    .ifEmpty {
                        doc.selectFirst("div.post-content_item:contains(Status) div.summary-content")?.text()
                    }
            }

        val altTitles = parseAltTitles(doc, table, hasTable)
        val state = parseStatus(statusText)

        val rating = doc.selectFirst(".num[itemprop=ratingValue]")?.attr("content")?.toFloatOrNull()
            ?: doc.selectFirst(".num")?.text()?.toFloatOrNull()
        val normalizedRating = if (rating != null && rating > 0) rating / 10f else RATING_UNKNOWN

        manga.copy(
            title = title,
            description = description,
            coverUrl = coverUrl,
            authors = authors,
            tags = tags,
            state = state,
            rating = normalizedRating,
            chapters = chaptersDeferred.await(),
            altTitles = altTitles,
        )
    }

    override suspend fun loadChapters(doc: Document, mangaUrl: String): List<MangaChapter> {
        val base = "https://$domain/".toHttpUrl()
        val lockedPaths = LOCKED_URLS_REGEX.find(doc.html())?.groupValues?.get(1)
            ?.split(",")
            ?.mapNotNull { raw ->
                val cleaned = raw.trim().removeSurrounding("'").removeSurrounding("\"").replace("\\/", "/")
                if (cleaned.isBlank()) return@mapNotNull null
                base.resolve(cleaned)?.encodedPath?.trimEnd('/')
            }
            ?.toSet()
            .orEmpty()

        val chapters = super.loadChapters(doc, mangaUrl)
        if (lockedPaths.isEmpty()) return chapters

        return chapters.filterNot { chapter ->
            val path = chapter.url.substringBefore("?").substringBefore("#").trimEnd('/')
            val normalized = if (path.startsWith("/")) path else "/$path"
            normalized in lockedPaths
        }
    }

    private fun String?.cleanAuthor(): String? {
        val trimmed = this?.trim() ?: return null
        if (trimmed.isBlank()) return null
        return trimmed.takeUnless {
            it.equals("n/a", ignoreCase = true) ||
                    it.equals("updating", ignoreCase = true) ||
                    it == "-"
        }
    }

    companion object {
        private val LOCKED_URLS_REGEX = Regex("""lockedUrls\s*=\s*\[([^\]]*)]""")
    }
}
