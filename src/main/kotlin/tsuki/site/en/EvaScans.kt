package tsuki.site.en

import tsuki.MangaLoaderContext
import tsuki.MangaSourceParser
import tsuki.parsers.MangaThemesia

import tsuki.model.MangaParserSource
import tsuki.model.MangaTag

import tsuki.util.toTitleCase

@MangaSourceParser("EVASCANS", "Eva Scans", "en")
internal class EvaScans(context: MangaLoaderContext) :
    MangaThemesia(context, MangaParserSource.EVASCANS, "evascans.net", pageSize = 40) {
    override val mangaDirectory = "series"

    override suspend fun fetchGenres(): Set<MangaTag> =
        super.fetchGenres().mapTo(LinkedHashSet()) { it.copy(title = it.title.toTitleCase(sourceLocale)) }
}
