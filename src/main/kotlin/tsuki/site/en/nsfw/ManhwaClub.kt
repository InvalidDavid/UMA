package tsuki.site.en.nsfw

import tsuki.MangaLoaderContext
import tsuki.MangaSourceParser
import tsuki.parsers.MadaraParser

import tsuki.model.ContentType
import tsuki.model.MangaParserSource

@MangaSourceParser("MANHWACLUB", "ManhwaClub", "en", ContentType.HENTAI)
internal class ManhwaClub(context: MangaLoaderContext) :
    MadaraParser(context, MangaParserSource.MANHWACLUB, "manhwaclub.net", 20) {
    override val withoutAjax = true
}