package tsuki.site.en

import tsuki.MangaLoaderContext
import tsuki.MangaSourceParser
import tsuki.parsers.KeyoappV2

import tsuki.model.MangaParserSource

@MangaSourceParser("GENZTOONS", "Genz Toons", "en")
internal class GenzToons(context: MangaLoaderContext) :
    KeyoappV2(context, MangaParserSource.GENZTOONS, "genztoons.net", 20)