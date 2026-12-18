package tsuki.site.en

import tsuki.MangaLoaderContext
import tsuki.MangaSourceParser
import tsuki.parsers.KeyoappV2

import tsuki.model.MangaParserSource

@MangaSourceParser("TIMELESSTOONS", "TimelessToons", "en")
internal class TimelessToons(context: MangaLoaderContext) :
    KeyoappV2(context, MangaParserSource.TIMELESSTOONS, "timelesstoons.net", 20)