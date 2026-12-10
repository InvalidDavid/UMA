package tsuki.site.en

import tsuki.MangaLoaderContext
import tsuki.MangaSourceParser
import tsuki.parsers.KeyoappV2

import tsuki.model.MangaParserSource

@MangaSourceParser("MISTSCANS", "Mist Scans", "en")
internal class MistScans(context: MangaLoaderContext) :
    KeyoappV2(context, MangaParserSource.MISTSCANS, "mistscans.to", 20)
