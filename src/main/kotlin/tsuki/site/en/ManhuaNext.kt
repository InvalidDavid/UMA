package tsuki.site.en

import tsuki.MangaLoaderContext
import tsuki.MangaSourceParser
import tsuki.parsers.MadaraParser

import tsuki.model.MangaParserSource

@MangaSourceParser("MANHUANEXT", "ManhuaNext", "en")
internal class ManhuaNext(context: MangaLoaderContext) :
    MadaraParser(context, MangaParserSource.MANHUANEXT, "manhuanext.com", pageSize = 16)