package tsuki.site.id

import tsuki.MangaLoaderContext
import tsuki.MangaSourceParser
import tsuki.config.ConfigKey
import tsuki.core.PagedMangaParser

import tsuki.model.ContentRating
import tsuki.model.ContentType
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

import tsuki.util.LinkResolver
import tsuki.util.generateUid
import tsuki.util.oneOrThrowIfMany
import tsuki.util.parseJson
import tsuki.util.parseJsonArray
import tsuki.util.parseSafe
import tsuki.util.json.getFloatOrDefault
import tsuki.util.json.getStringOrNull
import tsuki.util.json.mapJSON
import tsuki.util.json.mapJSONToSet
import tsuki.util.json.toStringSet

import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.EnumSet
import java.util.Locale
import java.util.TimeZone

@MangaSourceParser("KOMIKU", "Komiku", "id")
internal class Komiku(context: MangaLoaderContext) :
    PagedMangaParser(context, MangaParserSource.KOMIKU, 60) {

    override val configKeyDomain = ConfigKey.Domain("komiku.to")

    override fun onCreateConfig(keys: MutableCollection<ConfigKey<*>>) {
        super.onCreateConfig(keys)
        keys.add(userAgentKey)
    }

    override val availableSortOrders: Set<SortOrder> = EnumSet.of(
        SortOrder.UPDATED,
        SortOrder.POPULARITY,
        SortOrder.POPULARITY_TODAY,
        SortOrder.POPULARITY_WEEK,
        SortOrder.POPULARITY_MONTH,
        SortOrder.NEWEST,
        SortOrder.ALPHABETICAL,
    )

    override val filterCapabilities = MangaListFilterCapabilities(
        isSearchSupported = true,
        isMultipleTagsSupported = true,
    )

    override suspend fun getFilterOptions() = MangaListFilterOptions(
        availableTags = fetchGenres(),
        availableStates = EnumSet.of(MangaState.ONGOING, MangaState.FINISHED, MangaState.PAUSED),
        availableContentTypes = EnumSet.of(ContentType.MANGA, ContentType.MANHWA, ContentType.MANHUA),
    )

    override suspend fun getListPage(page: Int, order: SortOrder, filter: MangaListFilter): List<Manga> {
        val query = filter.query?.trim().orEmpty()
        val url = "https://$domain/api/${if (query.isEmpty()) "comics" else "search"}".toHttpUrl().newBuilder()
        url.addQueryParameter("page", page.toString())
        url.addQueryParameter("per_page", pageSize.toString())

        if (query.isNotEmpty()) {
            url.addQueryParameter("q", query)
        } else {
            when (order) {
                SortOrder.POPULARITY -> "popular"
                SortOrder.POPULARITY_TODAY -> "popular_daily"
                SortOrder.POPULARITY_WEEK -> "popular_weekly"
                SortOrder.POPULARITY_MONTH -> "popular_monthly"
                SortOrder.NEWEST -> "new"
                SortOrder.ALPHABETICAL -> "title"
                else -> null // last updated
            }?.let { url.addQueryParameter("sort", it) }

            if (filter.tags.isNotEmpty()) {
                url.addQueryParameter("genre", filter.tags.joinToString(",") { it.key })
            }
            when (filter.states.oneOrThrowIfMany()) {
                MangaState.ONGOING -> "ongoing"
                MangaState.FINISHED -> "completed"
                MangaState.PAUSED -> "hiatus"
                else -> null
            }?.let { url.addQueryParameter("status", it) }
            when (filter.types.oneOrThrowIfMany()) {
                ContentType.MANGA -> "manga"
                ContentType.MANHWA -> "manhwa"
                ContentType.MANHUA -> "manhua"
                else -> null
            }?.let { url.addQueryParameter("tipe", it) }
        }

        return webClient.httpGet(url.build()).parseJson().getJSONArray("items").mapJSON { parseManga(it) }
    }

    override suspend fun getDetails(manga: Manga): Manga {
        val slug = manga.url.removeSurrounding("/manga/", "/")
        val comic = webClient.httpGet("https://$domain/api/comics/$slug").parseJson().getJSONObject("comic")
        val chapters = webClient.httpGet("https://$domain/api/comics/$slug/chapters").parseJson()
            .getJSONArray("chapters")

        val dateFormat = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.ROOT).apply {
            timeZone = TimeZone.getTimeZone("UTC")
        }

        return parseManga(comic).copy(
            id = manga.id,
            url = manga.url,
            altTitles = comic.optJSONArray("alt_titles")?.toStringSet().orEmpty(),
            description = comic.getStringOrNull("synopsis"),
            chapters = chapters.mapJSON { jo ->
                val chapterSlug = jo.getString("slug")
                val url = "/$slug-$chapterSlug/"
                val lock = if (jo.optBoolean("is_premium")) "🔒 " else ""
                MangaChapter(
                    id = generateUid(url),
                    title = "${lock}Chapter ${chapterSlug.removePrefix("chapter-")}",
                    number = jo.getFloatOrDefault("number", 0f),
                    volume = 0,
                    url = url,
                    scanlator = null,
                    uploadDate = dateFormat.parseSafe(jo.getStringOrNull("published_at")),
                    branch = null,
                    source = source,
                )
            },
        )
    }

    override suspend fun getPages(chapter: MangaChapter): List<MangaPage> {
        val path = chapter.url.trim('/')
        val slug = path.substringBeforeLast("-chapter-")
        val number = path.substringAfterLast("-chapter-")
        val pages = webClient.httpGet("https://$domain/api/comics/$slug/chapters/$number/pages").parseJson()
            .getJSONArray("pages")
        if (pages.length() == 0) throw Exception("Chapter is locked or has no pages")

        return pages.mapJSON { jo ->
            val src = jo.getString("src")
            MangaPage(
                id = generateUid(src),
                url = src,
                preview = null,
                source = source,
            )
        }
    }

    override suspend fun resolveLink(resolver: LinkResolver, link: HttpUrl): Manga? {
        if (link.pathSegments.firstOrNull() != "manga") return null
        val slug = link.pathSegments.getOrNull(1)?.takeIf { it.isNotEmpty() } ?: return null
        return resolver.resolveManga(this, "/manga/$slug/")
    }

    private fun parseManga(jo: JSONObject): Manga {
        val slug = jo.getString("slug")
        // Same form as before the site moved, so saved titles keep their ID.
        val url = "/manga/$slug/"
        val rating = jo.optJSONObject("stats")?.getFloatOrDefault("rating_avg", 0f) ?: 0f
        val ageRating = jo.optInt("age_rating")
        val covers = jo.optJSONObject("thumbnail")?.optJSONObject("variants")
        return Manga(
            id = generateUid(url),
            title = jo.getString("title"),
            altTitles = emptySet(),
            url = url,
            publicUrl = "https://$domain/manga/$slug",
            rating = if (rating > 0f) rating / 5f else RATING_UNKNOWN,
            contentRating = when {
                ageRating >= 18 -> ContentRating.ADULT
                ageRating >= 16 -> ContentRating.SUGGESTIVE
                else -> null
            },
            // Keyed by width: w300, w462...
            coverUrl = covers?.keys()?.asSequence()?.maxByOrNull { it.drop(1).toIntOrNull() ?: 0 }
                ?.let { covers.getStringOrNull(it) },
            tags = jo.optJSONArray("genres")?.mapJSONToSet {
                MangaTag(title = it.getString("name"), key = it.getString("slug"), source = source)
            }.orEmpty(),
            state = when (jo.optJSONObject("status")?.getStringOrNull("slug")) {
                "ongoing" -> MangaState.ONGOING
                "completed" -> MangaState.FINISHED
                "hiatus" -> MangaState.PAUSED
                else -> null
            },
            authors = emptySet(), // the site doesn't list any
            description = jo.getStringOrNull("blurb"),
            source = source,
        )
    }

    private suspend fun fetchGenres(): Set<MangaTag> {
        val genres = webClient.httpGet("https://$domain/api/taxonomies").parseJsonArray()
            .mapJSON { it }.first { it.getString("key") == "genre" }.getJSONArray("terms")
            .mapJSON { it.getString("name") to it.getString("slug") }
        // Some genres are listed twice ("horror", "horror-2"). A comma means "any of these".
        return genres.groupBy({ it.first }, { it.second }).map { (name, slugs) ->
            MangaTag(title = name, key = slugs.joinToString(","), source = source)
        }.toSet()
    }
}
