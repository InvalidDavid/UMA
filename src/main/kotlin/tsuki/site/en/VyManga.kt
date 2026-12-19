package tsuki.site.en

import tsuki.MangaLoaderContext
import tsuki.MangaSourceParser
import tsuki.config.ConfigKey
import tsuki.core.PagedMangaParser

import tsuki.model.ContentRating
import tsuki.model.Manga
import tsuki.model.MangaChapter
import tsuki.model.MangaListFilter
import tsuki.model.MangaListFilterCapabilities
import tsuki.model.MangaListFilterOptions
import tsuki.model.MangaPage
import tsuki.model.MangaParserSource
import tsuki.model.MangaState
import tsuki.model.MangaTag
import tsuki.model.RATING_UNKNOWN
import tsuki.model.SortOrder
import tsuki.model.WordSet

import tsuki.util.attrAsRelativeUrl
import tsuki.util.generateUid
import tsuki.util.mapChapters
import tsuki.util.mapToSet
import tsuki.util.oneOrThrowIfMany
import tsuki.util.parseHtml
import tsuki.util.parseSafe
import tsuki.util.requireSrc
import tsuki.util.selectFirstOrThrow
import tsuki.util.src
import tsuki.util.textOrNull
import tsuki.util.toAbsoluteUrl
import tsuki.util.urlEncoded

import java.text.DateFormat
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.EnumSet

@MangaSourceParser("VYMANGA", "VyManga", "en")
internal class VyManga(context: MangaLoaderContext) :
    PagedMangaParser(context, MangaParserSource.VYMANGA, pageSize = 36) {

    override val configKeyDomain: ConfigKey.Domain = ConfigKey.Domain("mangavyvy.net")

    override fun onCreateConfig(keys: MutableCollection<ConfigKey<*>>) {
        super.onCreateConfig(keys)
        keys.add(userAgentKey)
    }

    override val availableSortOrders: Set<SortOrder> = EnumSet.of(
        SortOrder.POPULARITY,
        SortOrder.POPULARITY_ASC,
        SortOrder.RATING,
        SortOrder.RATING_ASC,
        SortOrder.NEWEST,
        SortOrder.NEWEST_ASC,
        SortOrder.UPDATED,
        SortOrder.UPDATED_ASC,
    )

    override val filterCapabilities: MangaListFilterCapabilities
        get() = MangaListFilterCapabilities(
            isSearchSupported = true,
            isSearchWithFiltersSupported = true,
            isMultipleTagsSupported = true,
            isTagsExclusionSupported = true,
        )

    override suspend fun getFilterOptions() = MangaListFilterOptions(
        availableTags = fetchAvailableTags(),
        availableStates = EnumSet.of(MangaState.ONGOING, MangaState.FINISHED),
    )

    override suspend fun getListPage(page: Int, order: SortOrder, filter: MangaListFilter): List<Manga> {
        val url = buildString {
            append("https://")
            append(domain)
            append("/search?search_po=0&q=")

            filter.query?.let {
                append(filter.query.urlEncoded())
            }

            append("&author_po=0&author=")

            append("&completed=")
            filter.states.oneOrThrowIfMany()?.let {
                append(
                    when (it) {
                        MangaState.ONGOING -> "0"
                        MangaState.FINISHED -> "1"
                        else -> ""
                    },
                )
            }

            append("&sort=")
            when (order) {
                SortOrder.POPULARITY -> append("viewed&sort_type=desc")
                SortOrder.POPULARITY_ASC -> append("viewed&sort_type=asc")
                SortOrder.RATING -> append("scored&sort_type=desc")
                SortOrder.RATING_ASC -> append("scored&sort_type=asc")
                SortOrder.NEWEST -> append("created_at&sort_type=desc")
                SortOrder.NEWEST_ASC -> append("created_at&sort_type=asc")
                SortOrder.UPDATED -> append("updated_at&sort_type=desc")
                SortOrder.UPDATED_ASC -> append("updated_at&sort_type=asc")
                else -> append("updated_at&sort_type=desc")
            }

            filter.tags.forEach { tag ->
                append("&genre[]=")
                append(tag.key)
            }

            filter.tagsExclude.forEach { tagsExclude ->
                append("&exclude_genre[]=")
                append(tagsExclude.key)
            }

            append("&page=")
            append(page.toString())
        }
        val doc = webClient.httpGet(url).parseHtml()
        return doc.select(".comic-item, .comic-card").map { div ->
            val href = div.selectFirstOrThrow("a").attrAsRelativeUrl("href")
            Manga(
                id = generateUid(href),
                url = href,
                publicUrl = href.toAbsoluteUrl(domain),
                coverUrl = div.selectFirst(".comic-image img, img.v2-cover")?.src(),
                title = div.selectFirst(".comic-title, h3")?.text().orEmpty(),
                altTitles = emptySet(),
                rating = RATING_UNKNOWN,
                tags = emptySet(),
                authors = emptySet(),
                state = null,
                source = source,
                contentRating = if (isNsfwSource) ContentRating.ADULT else null,
            )
        }
    }

    private suspend fun fetchAvailableTags(): Set<MangaTag> {
        val doc = webClient.httpGet("https://$domain/search").parseHtml()

        val tags = mutableSetOf<MangaTag>()
        doc.select(".checkbox-genre").forEach { element ->
            val label = element.text().trim()
            val key = element.attr("data-value").trim()

            if (!label.isNullOrBlank() && !key.isNullOrBlank()) {
                tags += MangaTag(
                    title = label,
                    key = key,
                    source = source,
                )
            }
        }
        return tags
    }

    override suspend fun getDetails(manga: Manga): Manga {
        val doc = webClient.httpGet(manga.url.toAbsoluteUrl(domain)).parseHtml()
        val simpleDateFormat = SimpleDateFormat("MMM dd, yyy", sourceLocale)
        val stats = doc.select("h1 ~ div span")
        return manga.copy(
            title = doc.selectFirst("h1")?.text()?.takeIf { it.isNotBlank() } ?: manga.title,
            tags = doc.select("dl dd a[href*=/genre/]").mapToSet { a ->
                MangaTag(
                    key = a.attr("href").substringAfterLast('/'),
                    title = a.text(),
                    source = source,
                )
            },
            description = doc.selectFirst("div.summary .content")?.text().orEmpty(),
            state = stats.firstNotNullOfOrNull {
                when (it.ownText().lowercase()) {
                    "ongoing" -> MangaState.ONGOING
                    "completed" -> MangaState.FINISHED
                    else -> null
                }
            },
            // "9.67/10"
            rating = doc.selectFirst("h1 ~ div strong")?.text()?.toFloatOrNull()?.div(10f) ?: RATING_UNKNOWN,
            chapters = doc.select("div.list div.list-group a").mapChapters(reversed = true) { i, a ->
                val url = a.attrAsRelativeUrl("href")
                val name = a.selectFirst(".v2-ch-name, span")?.textOrNull()
                MangaChapter(
                    // the href is an encrypted redirect that changes on every load
                    id = generateUid("${manga.url}#${a.id()}#$name"),
                    title = name,
                    number = i + 1f,
                    volume = 0,
                    url = url,
                    scanlator = null,
                    uploadDate = parseChapterDate(
                        simpleDateFormat,
                        a.selectFirst(".v2-ch-date, p")?.text(),
                    ),
                    branch = null,
                    source = source,
                )
            },
        )
    }

    private fun parseChapterDate(dateFormat: DateFormat, date: String?): Long {
        val d = date?.lowercase() ?: return 0
        return when {
            d.endsWith(" ago") -> parseRelativeDate(date)
            else -> dateFormat.parseSafe(date)
        }
    }

    private fun parseRelativeDate(date: String): Long {
        val number = Regex("""(\d+)""").find(date)?.value?.toIntOrNull() ?: return 0
        val cal = Calendar.getInstance()
        return when {
            WordSet("second").anyWordIn(date) -> cal.apply { add(Calendar.SECOND, -number) }.timeInMillis
            WordSet("minute", "minutes").anyWordIn(date) -> cal.apply { add(Calendar.MINUTE, -number) }.timeInMillis
            WordSet("hour", "hours").anyWordIn(date) -> cal.apply { add(Calendar.HOUR, -number) }.timeInMillis
            WordSet("day", "days").anyWordIn(date) -> cal.apply { add(Calendar.DAY_OF_MONTH, -number) }.timeInMillis
            WordSet("week", "weeks").anyWordIn(date) -> cal.apply { add(Calendar.WEEK_OF_YEAR, -number) }.timeInMillis
            WordSet("month", "months").anyWordIn(date) -> cal.apply { add(Calendar.MONTH, -number) }.timeInMillis
            WordSet("year").anyWordIn(date) -> cal.apply { add(Calendar.YEAR, -number) }.timeInMillis
            else -> 0
        }
    }

    override suspend fun getPages(chapter: MangaChapter): List<MangaPage> {
        val doc = webClient.httpGet(chapter.url.toAbsoluteUrl(domain)).parseHtml()
        return doc.select("img.d-block").map { img ->
            val url = img.requireSrc()
            MangaPage(
                id = generateUid(url),
                url = url,
                preview = null,
                source = source,
            )
        }
    }
}
