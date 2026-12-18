package tsuki.site.fr

import tsuki.MangaLoaderContext
import tsuki.MangaSourceParser
import tsuki.parsers.MadaraParser

import tsuki.model.MangaChapter
import tsuki.model.MangaPage
import tsuki.model.MangaParserSource

import tsuki.util.generateUid
import tsuki.util.parseHtml
import tsuki.util.requireSrc
import tsuki.util.selectFirstOrThrow
import tsuki.util.toAbsoluteUrl
import tsuki.util.toRelativeUrl

@MangaSourceParser("MANGASCANTRAD", "Manga-Scantrad", "fr")
internal class MangaScantrad(context: MangaLoaderContext) :
    MadaraParser(context, MangaParserSource.MANGASCANTRAD, "manga-scantrad.com") {
    override val datePattern = "d MMMM yyyy"

    override suspend fun getPages(chapter: MangaChapter): List<MangaPage> {
        val doc = webClient.httpGet(chapter.url.toAbsoluteUrl(domain)).parseHtml()
        return doc.selectFirstOrThrow("div.reading-content").select("img").map { img ->
            val url = img.attr("data-mst-reader-src").trim().ifEmpty { img.requireSrc() }.toRelativeUrl(domain)
            MangaPage(
                id = generateUid(url),
                url = url,
                preview = null,
                source = source,
            )
        }
    }
}