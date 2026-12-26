package tsuki.site.en

import tsuki.MangaLoaderContext
import tsuki.MangaSourceParser
import tsuki.parsers.MangaThemesia

import tsuki.model.MangaParserSource
import tsuki.model.MangaTag

import tsuki.util.toTitleCase

import org.jsoup.nodes.Element

@MangaSourceParser("MADARASCANS", "Madara Scans", "en")
internal class MadaraScans(context: MangaLoaderContext) :
    MangaThemesia(context, MangaParserSource.MADARASCANS, "madarascans.net", pageSize = 30) {
    override val mangaDirectory = "series"

    override suspend fun fetchGenres(): Set<MangaTag> =
        super.fetchGenres().mapTo(LinkedHashSet()) { it.copy(title = it.title.toTitleCase(sourceLocale)) }

    override fun transformChapterName(element: Element, name: String): String {
        return if (element.selectFirst("a[data-bs-target='#lockedChapterModal']") != null) {
            "🔒 $name"
        } else {
            name
        }
    }
}
