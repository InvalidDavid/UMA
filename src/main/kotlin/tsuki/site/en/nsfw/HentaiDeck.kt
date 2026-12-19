package tsuki.site.en.nsfw

import tsuki.MangaLoaderContext
import tsuki.MangaSourceParser
import tsuki.parsers.MangaThemesia

import tsuki.model.ContentType
import tsuki.model.MangaParserSource

@MangaSourceParser("HENTAIDECK", "HentaiDeck", "en", ContentType.HENTAI)
internal class HentaiDeck(context: MangaLoaderContext) :
    MangaThemesia(context, MangaParserSource.HENTAIDECK, "hentaideck.com")