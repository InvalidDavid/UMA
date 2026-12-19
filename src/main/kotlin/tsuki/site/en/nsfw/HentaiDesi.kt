package tsuki.site.en.nsfw

import tsuki.MangaLoaderContext
import tsuki.MangaSourceParser
import tsuki.parsers.MangaThemesia

import tsuki.model.ContentType
import tsuki.model.MangaParserSource

@MangaSourceParser("HENTAIDESI", "Hentai Desi", "en", ContentType.HENTAI)
internal class HentaiDesi(context: MangaLoaderContext) :
    MangaThemesia(context, MangaParserSource.HENTAIDESI, "hentaidesi.com", pageSize = 30)