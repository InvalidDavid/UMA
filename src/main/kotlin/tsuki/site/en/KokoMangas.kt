package tsuki.site.en

import tsuki.MangaLoaderContext
import tsuki.MangaSourceParser
import tsuki.parsers.MadaraParser

import tsuki.model.MangaParserSource
import tsuki.model.MangaTag
import tsuki.model.SortOrder

import androidx.collection.arraySetOf
import java.util.EnumSet

@MangaSourceParser("KOKOMANGAS", "KokoMangas", "en")
internal class KokoMangas(context: MangaLoaderContext) :
    MadaraParser(context, MangaParserSource.KOKOMANGAS, "kokomangas.com") {

    override val availableSortOrders: Set<SortOrder> = EnumSet.of(
        SortOrder.UPDATED,
        SortOrder.UPDATED_ASC,
        SortOrder.POPULARITY,
        SortOrder.POPULARITY_ASC,
        SortOrder.NEWEST,
        SortOrder.NEWEST_ASC,
        SortOrder.ALPHABETICAL,
        SortOrder.ALPHABETICAL_DESC,
        SortOrder.RELEVANCE,
    )

    override suspend fun fetchAvailableTags(): Set<MangaTag> = arraySetOf(
        MangaTag("Action", "action", source),
        MangaTag("Adventure", "adventure", source),
        MangaTag("Comedy", "comedy", source),
        MangaTag("Drama", "drama", source),
        MangaTag("Ecchi", "ecchi", source),
        MangaTag("Fantasy", "fantasy", source),
        MangaTag("Gyaru", "gyaru", source),
        MangaTag("Harem", "harem", source),
        MangaTag("Horror", "horror", source),
        MangaTag("Incest", "incest", source),
        MangaTag("Isekai", "isekai", source),
        MangaTag("Magic", "magic", source),
        MangaTag("Monsters", "monsters", source),
        MangaTag("Mystery", "mystery", source),
        MangaTag("NTR", "ntr", source),
        MangaTag("Philosophical", "philosophical", source),
        MangaTag("Psychological", "psychological", source),
        MangaTag("Romance", "romance", source),
        MangaTag("School Life", "school-life", source),
        MangaTag("Slice of Life", "slice-of-life", source),
        MangaTag("Supernatural", "supernatural", source),
        MangaTag("Survival", "survival", source),
        MangaTag("Thriller", "thriller", source),
    )
}
