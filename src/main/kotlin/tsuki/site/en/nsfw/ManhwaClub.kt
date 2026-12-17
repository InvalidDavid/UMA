package tsuki.site.en

import tsuki.MangaLoaderContext
import tsuki.MangaSourceParser
import tsuki.parsers.MadaraParser

import tsuki.model.ContentType
import tsuki.model.MangaParserSource

@MangaSourceParser("MANHWACLUB", "ManhwaClub", "en", ContentType.HENTAI)
internal class ManhwaClub(context: MangaLoaderContext) :
    MadaraParser(context, MangaParserSource.MANHWACLUB, "manhwaclub.net", pageSize = 20) {
    // the site's admin-ajax list answers with an empty body
    override val withoutAjax = true
}