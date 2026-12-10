package tsuki.site.en

import tsuki.MangaLoaderContext
import tsuki.MangaSourceParser
import tsuki.parsers.MangaThemesia

import tsuki.model.Manga
import tsuki.model.MangaParserSource
import tsuki.model.MangaTag
import tsuki.util.toTitleCase

@MangaSourceParser("ENTHUNDERSCANS", "EnThunderScans", "en")
internal class EnThunderScans(context: MangaLoaderContext) :
    MangaThemesia(context, MangaParserSource.ENTHUNDERSCANS, "en-thunderscans.com", pageSize = 30) {
    override val mangaDirectory = "comics"
    override val chapterListSelector = "div.bxcl li:not(:has(a[data-bs-target='#lockedChapterModal']))"

    // The site enters some genre names in lower case ("demons", "isekai", "time travel"); show them
    // capitalised, in the filter and on a title's page alike. Keys are unchanged.
    override suspend fun fetchGenres(): Set<MangaTag> = super.fetchGenres().mapTo(LinkedHashSet()) { it.capitalised() }

    override suspend fun getDetails(manga: Manga): Manga {
        val details = super.getDetails(manga)
        return details.copy(tags = details.tags.mapTo(LinkedHashSet()) { it.capitalised() })
    }

    private fun MangaTag.capitalised() = copy(title = title.toTitleCase(sourceLocale))
}
