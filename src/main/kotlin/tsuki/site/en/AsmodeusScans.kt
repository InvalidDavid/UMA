package tsuki.site.en

import tsuki.MangaLoaderContext
import tsuki.MangaSourceParser
import tsuki.parsers.KeyoappV2

import tsuki.model.MangaParserSource

@MangaSourceParser("ASMODEUSSCANS", "Asmodeus Scans", "en")
internal class AsmodeusScans(context: MangaLoaderContext) :
    KeyoappV2(context, MangaParserSource.ASMODEUSSCANS, "asmotoon.com", 20)