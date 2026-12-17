package tsuki.site.fr

import tsuki.MangaLoaderContext
import tsuki.MangaSourceParser
import tsuki.config.ConfigKey
import tsuki.core.PagedMangaParser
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
import tsuki.util.parseJson
import tsuki.util.urlEncoded
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.HttpUrl
import org.json.JSONArray
import org.json.JSONObject
import java.text.Normalizer
import java.util.EnumSet

@MangaSourceParser("MANGASKAI", "Mangas Kaï", "fr")
internal class MangasKai(context: MangaLoaderContext) :
    PagedMangaParser(context, MangaParserSource.MANGASKAI, pageSize = 36) {

    override val configKeyDomain = ConfigKey.Domain("mangaskai.com")

    override fun onCreateConfig(keys: MutableCollection<ConfigKey<*>>) {
        super.onCreateConfig(keys)
        keys.add(userAgentKey)
    }

    override val availableSortOrders: Set<SortOrder> = EnumSet.of(
        SortOrder.UPDATED,
        SortOrder.POPULARITY,
        SortOrder.POPULARITY_WEEK,
        SortOrder.RATING,
        SortOrder.ALPHABETICAL,
    )

    override val filterCapabilities = MangaListFilterCapabilities(
        isSearchSupported = true,
        isSearchWithFiltersSupported = true,
        isMultipleTagsSupported = true,
        isTagsExclusionSupported = true,
    )

    override suspend fun getFilterOptions() = MangaListFilterOptions(
        availableTags = getIndex().genres.mapTo(LinkedHashSet()) { it.toTag() },
        availableStates = EnumSet.of(MangaState.ONGOING, MangaState.FINISHED),
        availableContentTypes = EnumSet.of(ContentType.MANGA, ContentType.MANHWA, ContentType.MANHUA),
    )

    // The site has no paged list API: its catalogue loads every title from /wp/oeuvres once and
    // searches, filters and sorts that list in the browser. This does the same.
    override suspend fun getListPage(page: Int, order: SortOrder, filter: MangaListFilter): List<Manga> {
        val index = getIndex()
        val query = filter.query?.normalized()?.trim().orEmpty()
        val included = filter.tags.mapNotNullTo(HashSet()) { index.genreIndex[it.key] }
        val excluded = filter.tagsExclude.mapNotNullTo(HashSet()) { index.genreIndex[it.key] }
        val types = filter.types.mapNotNullTo(HashSet()) { it.toSiteType() }
        val matches = index.titles.filter { t ->
            (query.isEmpty() || t.searchKey.contains(query)) &&
                t.genres.containsAll(included) &&
                t.genres.none { it in excluded } &&
                (types.isEmpty() || t.type in types) &&
                (filter.states.isEmpty() || (if (t.finished) MangaState.FINISHED else MangaState.ONGOING) in filter.states)
        }
        val sorted = when (order) {
            SortOrder.POPULARITY -> matches.sortedByDescending { it.views }
            SortOrder.POPULARITY_WEEK -> matches.sortedByDescending { it.weekViews }
            SortOrder.RATING -> matches.sortedByDescending { it.rating }
            SortOrder.ALPHABETICAL -> matches.sortedBy { it.title.normalized() }
            else -> matches.sortedByDescending { it.updated }
        }
        val from = (page - 1) * pageSize
        if (from >= sorted.size) return emptyList()
        return sorted.subList(from, minOf(from + pageSize, sorted.size)).map { t ->
            Manga(
                id = generateUid(t.slug),
                title = t.title,
                altTitles = t.altTitles,
                url = t.slug,
                publicUrl = "https://$domain/manga/${t.slug}/",
                rating = if (t.rating > 0f) t.rating / 5f else RATING_UNKNOWN,
                contentRating = null,
                coverUrl = t.cover,
                tags = t.genres.mapNotNullTo(LinkedHashSet()) { index.genres.getOrNull(it)?.toTag() },
                state = if (t.finished) MangaState.FINISHED else MangaState.ONGOING,
                authors = emptySet(),
                source = source,
            )
        }
    }

    override suspend fun getDetails(manga: Manga): Manga {
        val s = fetchFiche(manga.url)
        val slug = s.getString("slug")
        val chapters = s.getJSONArray("chapitres")
        val total = chapters.length()
        return manga.copy(
            title = s.optString("t").ifBlank { manga.title },
            altTitles = s.optString("autres").splitAltTitles().ifEmpty { manga.altTitles },
            coverUrl = s.optString("couv").ifBlank { null }?.let { resolveUrl(it) } ?: manga.coverUrl,
            description = s.optString("synopsis").ifBlank { null },
            authors = (s.optJSONArray("auteurs").strings() + s.optJSONArray("artistes").strings()).toSet(),
            tags = s.optJSONArray("genres")?.let { arr ->
                (0 until arr.length()).mapTo(LinkedHashSet()) { i ->
                    val g = arr.getJSONObject(i)
                    MangaTag(key = g.getString("slug"), title = g.getString("nom"), source = source)
                }
            } ?: manga.tags,
            state = when (s.optString("statut")) {
                "end" -> MangaState.FINISHED
                "on-going" -> MangaState.ONGOING
                else -> manga.state
            },
            rating = s.optDouble("note", 0.0).takeIf { it > 0.0 }?.let { (it / 5.0).toFloat() } ?: manga.rating,
            // the site lists chapters newest first
            chapters = (0 until total).map { i ->
                val c = chapters.getJSONObject(i)
                val name = c.getString("nom")
                val subtitle = c.optString("ext").ifBlank { null }
                MangaChapter(
                    id = generateUid(c.getLong("id")),
                    title = if (subtitle != null) "$name - $subtitle" else name,
                    number = NUMBER_REGEX.find(name)?.value?.replace(',', '.')?.toFloatOrNull() ?: (total - i).toFloat(),
                    volume = 0,
                    url = "$slug/${c.getString("slug")}",
                    scanlator = null,
                    uploadDate = c.optLong("date", 0L) * 1000L,
                    branch = null,
                    source = source,
                )
            }.reversed(),
        )
    }

    override suspend fun getPages(chapter: MangaChapter): List<MangaPage> {
        val slug = chapter.url.substringBefore('/')
        val chap = chapter.url.substringAfter('/')
        val pages = webClient.httpGet("https://$domain/wp/chapitre/${slug.urlEncoded()}/${chap.urlEncoded()}")
            .parseJson().getJSONArray("pages")
        return (0 until pages.length()).map { i ->
            val p = pages.getJSONObject(i)
            // "o" is the original image; "u" is the site's resized proxy copy
            val url = p.optString("o").ifBlank { null } ?: resolveUrl(p.getString("u"))
            MangaPage(id = generateUid(url), url = url, preview = null, source = source)
        }
    }

    // /manga/<slug>/: the default resolver would keep the whole path as the url, and the API wants the slug
    override suspend fun resolveLink(resolver: LinkResolver, link: HttpUrl): Manga? {
        val segments = link.pathSegments.filter { it.isNotEmpty() }
        if (segments.firstOrNull() != "manga") return null
        val slug = segments.getOrNull(1) ?: return null
        val s = fetchFiche(slug)
        val manga = Manga(
            id = generateUid(s.getString("slug")),
            title = s.getString("t"),
            altTitles = emptySet(),
            url = s.getString("slug"),
            publicUrl = "https://$domain/manga/${s.getString("slug")}/",
            rating = RATING_UNKNOWN,
            contentRating = null,
            coverUrl = s.optString("mini").ifBlank { null }?.let { resolveUrl(it) },
            tags = emptySet(),
            state = null,
            authors = emptySet(),
            source = source,
        )
        return getDetails(manga)
    }

    private suspend fun fetchFiche(slug: String): JSONObject =
        webClient.httpGet("https://$domain/wp/fiche/${slug.urlEncoded()}").parseJson().getJSONObject("s")

    private class Genre(val name: String, val slug: String)

    private class Title(
        val slug: String,
        val title: String,
        val cover: String?,
        val type: String,
        val genres: List<Int>,
        val weekViews: Long,
        val views: Long,
        val rating: Float,
        val finished: Boolean,
        val updated: Long,
        val altTitles: Set<String>,
        val searchKey: String,
    )

    private class Index(val genres: List<Genre>, val titles: List<Title>, val loadedAt: Long) {
        val genreIndex: Map<String, Int> = genres.withIndex().associate { (i, g) -> g.slug to i }
    }

    private fun Genre.toTag() = MangaTag(key = slug, title = name, source = source)

    private val indexMutex = Mutex()
    private var index: Index? = null

    private suspend fun getIndex(): Index = indexMutex.withLock {
        index?.takeIf { System.currentTimeMillis() - it.loadedAt < INDEX_TTL_MS } ?: loadIndex().also { index = it }
    }

    // /wp/oeuvres keeps each title as an array; the field order is the one the site's own catalogue
    // script reads: 0 id, 1 title, 2 slug, 3 cover, 4 large cover, 5 type, 6 genres, 7 views this week,
    // 8 views, 9 rating, 10 finished, 11 chapter count, 12 last update, 13 other titles
    private suspend fun loadIndex(): Index {
        val json = webClient.httpGet("https://$domain/wp/oeuvres").parseJson()
        val base = json.optString("base")
        val types = json.getJSONArray("types").strings()
        val genres = json.getJSONArray("genres").let { arr ->
            (0 until arr.length()).map { i -> arr.getJSONArray(i).let { Genre(it.getString(0), it.getString(1)) } }
        }
        val s = json.getJSONArray("s")
        val titles = (0 until s.length()).mapNotNull { i ->
            val r = s.getJSONArray(i)
            val type = types.getOrNull(r.optInt(5, -1)).orEmpty()
            // webnovels have text chapters and no pages
            if (type == "webnovel") return@mapNotNull null
            val title = r.getString(1)
            val others = if (r.isNull(13)) "" else r.optString(13)
            Title(
                slug = r.getString(2),
                title = title,
                cover = r.optString(3).ifBlank { null }?.let { resolveUrl(it, base) },
                type = type,
                genres = r.optJSONArray(6)?.let { g -> (0 until g.length()).map { g.getInt(it) } }.orEmpty(),
                weekViews = r.optLong(7),
                views = r.optLong(8),
                rating = r.optDouble(9, 0.0).toFloat(),
                finished = r.optInt(10) == 1,
                updated = r.optLong(12),
                altTitles = others.splitAltTitles(),
                searchKey = "$title $others".normalized(),
            )
        }
        return Index(genres, titles, System.currentTimeMillis())
    }

    private fun resolveUrl(path: String, base: String = "https://$domain/"): String = when {
        path.startsWith("http://") || path.startsWith("https://") -> path
        path.startsWith("/") -> "https://$domain$path"
        else -> base + path
    }

    private fun ContentType.toSiteType() = when (this) {
        ContentType.MANGA -> "manga"
        ContentType.MANHWA -> "manhwa"
        ContentType.MANHUA -> "manhua"
        else -> null
    }

    private fun String.normalized(): String =
        Normalizer.normalize(lowercase(), Normalizer.Form.NFD).replace(DIACRITICS_REGEX, "")

    private fun String.splitAltTitles(): Set<String> =
        split(ALT_SPLIT_REGEX).map { it.trim() }.filterTo(LinkedHashSet()) { it.length > 1 }

    private fun JSONArray?.strings(): List<String> =
        if (this == null) emptyList() else (0 until length()).mapNotNull { optString(it).ifBlank { null } }

    private companion object {
        const val INDEX_TTL_MS = 10 * 60 * 1000L
        val NUMBER_REGEX = Regex("""\d+(?:[.,]\d+)?""")
        val DIACRITICS_REGEX = Regex("""\p{Mn}+""")
        val ALT_SPLIT_REGEX = Regex("""\s*(?:[,;|/\n]| - )\s*""")
    }
}
