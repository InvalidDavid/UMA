package tsuki.site.en

import tsuki.MangaLoaderContext
import tsuki.MangaSourceParser
import tsuki.parsers.MangaThemesia

import tsuki.model.MangaParserSource
import tsuki.model.MangaTag

import tsuki.util.toTitleCase

@MangaSourceParser("ARENASCANS", "Arena Scans", "en")
internal class ArenaScans(context: MangaLoaderContext) :
    MangaThemesia(context, MangaParserSource.ARENASCANS, "arenascan.com") {

    override suspend fun fetchGenres(): Set<MangaTag> =
        super.fetchGenres()
            .map { it.copy(title = it.title.toTitleCase(sourceLocale)) }
            .distinctBy { it.title }
            .toCollection(LinkedHashSet())
}
