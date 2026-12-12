package tsuki.site.en

import tsuki.MangaLoaderContext
import tsuki.MangaSourceParser
import tsuki.parsers.MadaraParser

import tsuki.model.MangaChapter
import tsuki.model.MangaPage
import tsuki.model.MangaParserSource
import tsuki.model.MangaTag

import tsuki.util.generateUid
import tsuki.util.mapNotNullToSet
import tsuki.util.parseHtml
import tsuki.util.requireSrc
import tsuki.util.selectFirstOrThrow
import tsuki.util.textOrNull
import tsuki.util.toAbsoluteUrl
import tsuki.util.toRelativeUrl
import tsuki.util.toTitleCase

@MangaSourceParser("COCOMIC", "Cocomic", "en")
internal class Cocomic(context: MangaLoaderContext) :
    MadaraParser(context, MangaParserSource.COCOMIC, "cocomic.co") {

    override val selectDesc = "div.asura-synopsis-content"
    override val selectGenre = "div.asura-genres-row a.asura-genre-tag"

    override suspend fun fetchAvailableTags(): Set<MangaTag> {
        val doc = webClient.httpGet("https://$domain/").parseHtml()
        return doc.select("a.genre-cloud-tag").mapNotNullToSet { a ->
            val key = a.attr("href").removeSuffix("/").substringAfterLast('/').ifEmpty { return@mapNotNullToSet null }
            MangaTag(
                key = key,
                title = a.textOrNull()?.toTitleCase(sourceLocale) ?: return@mapNotNullToSet null,
                source = source,
            )
        }
    }

    override suspend fun getPages(chapter: MangaChapter): List<MangaPage> {
        val doc = webClient.httpGet(chapter.url.toAbsoluteUrl(domain)).parseHtml()
        return doc.selectFirstOrThrow("div.asura-stream-images").select("img").map { img ->
            val url = img.requireSrc().toRelativeUrl(domain)
            MangaPage(
                id = generateUid(url),
                url = url,
                preview = null,
                source = source,
            )
        }
    }
}
