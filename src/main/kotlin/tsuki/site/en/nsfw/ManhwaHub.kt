package tsuki.site.en.nsfw

import tsuki.MangaLoaderContext
import tsuki.MangaSourceParser
import tsuki.parsers.MadaraParser

import tsuki.model.ContentType
import tsuki.model.Manga
import tsuki.model.MangaChapter
import tsuki.model.MangaParserSource

import tsuki.util.parseJson

import org.jsoup.nodes.Document

@MangaSourceParser("MANHWAHUB", "ManhwaHub", "en", ContentType.HENTAI)
internal class ManhwaHub(context: MangaLoaderContext) :
    MadaraParser(context, MangaParserSource.MANHWAHUB, "manhwahub.to", pageSize = 18) {
    override val listUrl = "manhwa/"
    override val tagPrefix = "genre/"
    override val datePattern = "dd MMM yy"

    override suspend fun getChapters(manga: Manga, doc: Document): List<MangaChapter> {
        val more = doc.selectFirst("span.chapter-readmore[data-manga-id]")
        val list = doc.selectFirst("ul.version-chap")
        if (more != null && list != null) {
            val form = mapOf(
                "action" to "wp-manga-get-chapters",
                "manga_id" to more.attr("data-manga-id"),
                "offset" to more.attr("data-offset").ifEmpty { "12" },
            )
            val json = webClient.httpPost("https://$domain/wp-admin/admin-ajax.php", form).parseJson()
            json.optJSONObject("data")?.optString("html")?.let { list.append(it) }
        }
        return super.getChapters(manga, doc)
    }
}