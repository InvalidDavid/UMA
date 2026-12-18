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
import tsuki.util.parseRaw
import tsuki.util.toAbsoluteUrl

import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.json.JSONArray
import org.json.JSONObject
import java.text.Collator
import java.text.Normalizer
import java.util.EnumSet
import java.util.Locale

private const val PAGE_SIZE = 36
private const val CATALOGUE_TTL_MS = 60_000L
private const val WEBNOVEL = "webnovel"

private val HOSTS = setOf("mangaskai.com", "mangas-origines.fr")
private val PATHS = setOf("manga", "oeuvre", "catalogues")
private val SPACES_REGEX = Regex("""\s+""")
private val DIACRITICS_REGEX = Regex("""\p{Mn}+""")
private val APOSTROPHES_REGEX = Regex("[’']")
private val CHAPTER_NUMBER_REGEX = Regex("""(\d+(?:\.\d+)?)""")

@MangaSourceParser("MANGASORIGINESFR", "Mangas-Origines", "fr")
internal class MangasOriginesFr(context: MangaLoaderContext) :
    PagedMangaParser(context, MangaParserSource.MANGASORIGINESFR, PAGE_SIZE) {

    override val configKeyDomain = ConfigKey.Domain("mangaskai.com")

    private val frenchCollator = Collator.getInstance(Locale.FRENCH).apply {
        strength = Collator.PRIMARY
    }

    @Volatile
    private var cachedCatalogue: Catalogue? = null

    @Volatile
    private var cachedCatalogueAt: Long = 0L

    override val availableSortOrders: Set<SortOrder> = EnumSet.of(
        SortOrder.UPDATED,
        SortOrder.POPULARITY,
        SortOrder.POPULARITY_WEEK,
        SortOrder.RATING,
        SortOrder.ALPHABETICAL,
    )

    override val filterCapabilities: MangaListFilterCapabilities
        get() = MangaListFilterCapabilities(
            isSearchSupported = true,
            isMultipleTagsSupported = true,
            isTagsExclusionSupported = true,
            isSearchWithFiltersSupported = true,
        )

    override suspend fun getFilterOptions(): MangaListFilterOptions {
        val catalogue = getCatalogue()
        return MangaListFilterOptions(
            availableTags = catalogue.usedGenres.mapTo(mutableSetOf()) { (name, slug) ->
                MangaTag(key = slug, title = name, source = source)
            },
            availableStates = EnumSet.of(MangaState.ONGOING, MangaState.FINISHED),
            availableContentTypes = EnumSet.of(
                ContentType.MANGA,
                ContentType.MANHWA,
                ContentType.MANHUA,
            ),
        )
    }

    override suspend fun getListPage(page: Int, order: SortOrder, filter: MangaListFilter): List<Manga> {
        val catalogue = getCatalogue()

        val includedGenres = filter.tags.mapNotNull { catalogue.genreIndexBySlug(it.key) }
        val excludedGenres = filter.tagsExclude.mapNotNull { catalogue.genreIndexBySlug(it.key) }
        val allowedTypes = filter.types.mapNotNullTo(HashSet()) { contentTypeName(it) }
        val allowedCompleted = filter.states.mapNotNullTo(HashSet()) {
            when (it) {
                MangaState.ONGOING -> 0
                MangaState.FINISHED -> 1
                else -> null
            }
        }
        val words = filter.query.orEmpty().toSearchKey()
            .split(SPACES_REGEX).filter { it.isNotEmpty() }

        val filtered = catalogue.entries.filter { entry ->
            val typeName = catalogue.types.getOrNull(entry.type)
            typeName != WEBNOVEL &&
                    (allowedTypes.isEmpty() || typeName in allowedTypes) &&
                    entry.genres.containsAll(includedGenres) &&
                    excludedGenres.none { it in entry.genres } &&
                    (allowedCompleted.isEmpty() || entry.completed in allowedCompleted) &&
                    (words.isEmpty() || run {
                        val key = "${entry.title} ${entry.altNames}".toSearchKey()
                        words.all { it in key }
                    })
        }

        val sorted = when (order) {
            SortOrder.POPULARITY -> filtered.sortedByDescending { it.views }
            SortOrder.POPULARITY_WEEK -> filtered.sortedByDescending { it.weekViews }
            SortOrder.RATING -> filtered.sortedWith(
                compareByDescending<Entry> { it.rating }.thenByDescending { it.views }
            )
            SortOrder.ALPHABETICAL -> filtered.sortedWith(compareBy(frenchCollator) { it.title })
            else -> filtered.sortedByDescending { it.updatedAt }
        }

        val start = (page - 1) * PAGE_SIZE
        return sorted.drop(start).take(PAGE_SIZE).map { entry ->
            val href = "/manga/${entry.slug}/"
            val coverUrl = catalogue.base?.let { resolveUrl(it, entry.cover) }
            Manga(
                id = generateUid(href),
                title = entry.title,
                url = href,
                publicUrl = href.toAbsoluteUrl(domain),
                coverUrl = coverUrl,
                altTitles = emptySet(),
                rating = RATING_UNKNOWN,
                contentRating = null,
                tags = emptySet(),
                state = null,
                authors = emptySet(),
                source = source,
            )
        }
    }

    override suspend fun getDetails(manga: Manga): Manga {
        val slug = extractSlug(manga.url) ?: return manga
        val json = JSONObject(webClient.httpGet("https://$domain/wp/fiche/$slug").parseRaw())
        val series = json.optJSONObject("s") ?: return manga
        val baseHttpUrl = "https://$domain".toHttpUrl()

        val title = series.optString("t").ifEmpty { manga.title }
        val cover = series.optString("couv").takeIf { it.isNotEmpty() }
        val status = series.optString("statut")
        val rating = series.optDouble("note", 0.0).toFloat()
        val year = series.optString("annee").takeIf { it.isNotEmpty() }
        val synopsis = series.optString("synopsis")
        val altNamesRaw = series.optString("autres")
        val altList = altNamesRaw.split('|', ';').map { it.trim() }.filter { it.isNotEmpty() }

        val authors = series.optJSONArray("auteurs")?.let { arr ->
            (0 until arr.length()).mapNotNull { arr.optString(it).takeIf { s -> s.isNotBlank() } }
        }.orEmpty()
        val artists = series.optJSONArray("artistes")?.let { arr ->
            (0 until arr.length()).mapNotNull { arr.optString(it).takeIf { s -> s.isNotBlank() } }
        }.orEmpty()
        val genreNames = series.optJSONArray("genres")?.let { arr ->
            (0 until arr.length()).mapNotNull { i ->
                arr.optJSONObject(i)?.optString("nom")?.takeIf { it.isNotEmpty() }
            }
        }.orEmpty()
        val typeName = series.optString("type").replaceFirstChar { it.uppercase() }

        val chapters = parseChapters(series.optJSONArray("chapitres"), slug)

        val description = buildString {
            if (rating > 0) appendLine("Note: ${"%.1f".format(Locale.ROOT, rating)}/5")
            if (year != null) appendLine("Année: $year")
            if (synopsis.isNotEmpty()) {
                appendLine()
                appendLine(synopsis.replace("\r\n", "\n"))
            }
            if (altList.isNotEmpty()) {
                appendLine()
                append("Autres titres: ")
                append(altList.joinToString(", "))
            }
        }.trimEnd()

        val tags = buildSet {
            genreNames.forEach { name ->
                add(MangaTag(title = name, key = name, source = source))
            }
            if (typeName.isNotEmpty()) {
                add(MangaTag(title = typeName, key = typeName.lowercase(Locale.ROOT), source = source))
            }
        }

        return manga.copy(
            title = title,
            altTitles = altList.toSet(),
            coverUrl = cover?.let { resolveUrl(baseHttpUrl, it) } ?: manga.coverUrl,
            description = description,
            authors = (authors + artists).toSet(),
            tags = tags,
            state = when (status) {
                "on-going" -> MangaState.ONGOING
                "end", "completed" -> MangaState.FINISHED
                "canceled" -> MangaState.ABANDONED
                "on-hold" -> MangaState.PAUSED
                else -> null
            },
            chapters = chapters,
        )
    }

    private fun parseChapters(chaptersArr: JSONArray?, mangaSlug: String): List<MangaChapter> {
        if (chaptersArr == null) return emptyList()
        return (0 until chaptersArr.length()).mapNotNull { i ->
            val ch = chaptersArr.optJSONObject(i) ?: return@mapNotNull null
            val chName = ch.optString("nom", "")
            val chExt = ch.optString("ext", "")
            val chSlug = ch.optString("slug").takeIf { it.isNotEmpty() } ?: return@mapNotNull null
            val chDate = ch.optLong("date", 0L)
            MangaChapter(
                id = generateUid("$mangaSlug/$chSlug"),
                title = if (chExt.isBlank()) chName else "$chName - $chExt",
                number = CHAPTER_NUMBER_REGEX.find(chName)?.groupValues?.get(1)?.toFloatOrNull() ?: 0f,
                volume = 0,
                url = "$mangaSlug/$chSlug",
                scanlator = null,
                uploadDate = chDate * 1000L,
                branch = null,
                source = source,
            )
        }.sortedBy { it.number }
    }

    override suspend fun getPages(chapter: MangaChapter): List<MangaPage> {
        val chapterSlug = chapter.url
        val json = JSONObject(webClient.httpGet("https://$domain/wp/chapitre/$chapterSlug").parseRaw())
        val pagesArr = json.optJSONArray("pages") ?: return emptyList()
        val baseHttpUrl = "https://$domain".toHttpUrl()
        return (0 until pagesArr.length()).mapNotNull { i ->
            val page = pagesArr.optJSONObject(i) ?: return@mapNotNull null
            val url = page.optString("u").takeIf { it.isNotEmpty() } ?: return@mapNotNull null
            val absUrl = resolveUrl(baseHttpUrl, url) ?: return@mapNotNull null
            MangaPage(
                id = generateUid(absUrl),
                url = absUrl,
                preview = null,
                source = source,
            )
        }
    }

    override suspend fun getRelatedManga(seed: Manga): List<Manga> {
        val slug = extractSlug(seed.url) ?: return emptyList()
        val json = JSONObject(webClient.httpGet("https://$domain/wp/fiche/$slug").parseRaw())
        val relatedArr = json.optJSONArray("proches") ?: return emptyList()
        val baseHttpUrl = "https://$domain".toHttpUrl()
        return (0 until relatedArr.length()).mapNotNull { i ->
            val rel = relatedArr.optJSONObject(i) ?: return@mapNotNull null
            if (rel.optString("y") == WEBNOVEL) return@mapNotNull null
            val relTitle = rel.optString("t").takeIf { it.isNotEmpty() } ?: return@mapNotNull null
            val relSlug = rel.optString("slug").takeIf { it.isNotEmpty() } ?: return@mapNotNull null
            val relCover = rel.optString("c").takeIf { it.isNotEmpty() }
            val href = "/manga/$relSlug/"
            Manga(
                id = generateUid(href),
                title = relTitle,
                url = href,
                publicUrl = href.toAbsoluteUrl(domain),
                coverUrl = relCover?.let { resolveUrl(baseHttpUrl, it) },
                altTitles = emptySet(),
                rating = RATING_UNKNOWN,
                contentRating = null,
                tags = emptySet(),
                state = null,
                authors = emptySet(),
                source = source,
            )
        }
    }

    override suspend fun resolveLink(resolver: LinkResolver, link: HttpUrl): Manga? {
        if (link.host.removePrefix("www.") !in HOSTS) return null
        val segments = link.pathSegments.filter { it.isNotEmpty() }
        val slug = when (segments.size) {
            2 if segments[0] in PATHS -> segments[1]
            1 if segments[0] !in PATHS -> segments[0]
            else -> return null
        }
        val href = "/manga/$slug/"
        return getDetails(
            Manga(
                id = generateUid(href),
                title = "",
                url = href,
                publicUrl = href.toAbsoluteUrl(domain),
                coverUrl = null,
                altTitles = emptySet(),
                rating = RATING_UNKNOWN,
                contentRating = null,
                tags = emptySet(),
                state = null,
                authors = emptySet(),
                source = source,
            ),
        )
    }

    private suspend fun getCatalogue(): Catalogue {
        val now = System.currentTimeMillis()
        cachedCatalogue?.let { if (now - cachedCatalogueAt < CATALOGUE_TTL_MS) return it }
        val raw = webClient.httpGet("https://$domain/wp/oeuvres").parseRaw()
        val catalogue = parseCatalogue(JSONObject(raw))
        cachedCatalogue = catalogue
        cachedCatalogueAt = now
        return catalogue
    }

    private fun parseCatalogue(json: JSONObject): Catalogue {
        val base = json.optString("base").takeIf { it.isNotEmpty() }?.toHttpUrlOrNull()
        val typesArr = json.optJSONArray("types")
        val types = if (typesArr != null) {
            (0 until typesArr.length()).map { typesArr.optString(it) }
        } else emptyList()
        val genresArr = json.optJSONArray("genres")
        val genres = if (genresArr != null) {
            (0 until genresArr.length()).mapNotNull { i ->
                val pair = genresArr.optJSONArray(i) ?: return@mapNotNull null
                val name = pair.optString(0)
                val slug = pair.optString(1)
                if (name.isNotEmpty() && slug.isNotEmpty()) name to slug else null
            }
        } else emptyList()
        val entriesArr = json.optJSONArray("s")
        val entries = if (entriesArr != null) {
            (0 until entriesArr.length()).mapNotNull { i ->
                val tuple = entriesArr.optJSONArray(i) ?: return@mapNotNull null
                val slug = tuple.optString(2)
                if (slug.isEmpty()) return@mapNotNull null
                val genreArr = tuple.optJSONArray(6)
                val genreIndices = if (genreArr != null) {
                    (0 until genreArr.length()).map { genreArr.optInt(it) }
                } else emptyList()
                Entry(
                    title = tuple.optString(1),
                    slug = slug,
                    cover = tuple.optString(3),
                    type = tuple.optInt(5),
                    genres = genreIndices,
                    weekViews = tuple.optInt(7),
                    views = tuple.optInt(8),
                    rating = tuple.optDouble(9, 0.0),
                    completed = tuple.optInt(10),
                    chapterCount = tuple.optInt(11),
                    updatedAt = tuple.optLong(12),
                    altNames = tuple.optString(13),
                )
            }
        } else emptyList()
        return Catalogue(base = base, types = types, genres = genres, entries = entries)
    }

    private fun Catalogue.genreIndexBySlug(slug: String): Int? =
        genres.indexOfFirst { it.second == slug }.takeIf { it >= 0 }

    private fun contentTypeName(type: ContentType): String? = when (type) {
        ContentType.MANGA -> "manga"
        ContentType.MANHWA -> "manhwa"
        ContentType.MANHUA -> "manhua"
        else -> null
    }

    private fun resolveUrl(base: HttpUrl, path: String): String? =
        if (path.startsWith("http")) path else base.resolve(path)?.toString()

    private fun extractSlug(url: String): String? {
        val trimmed = url.trim('/')
        if (trimmed.isEmpty()) return null
        val segments = trimmed.split('/').filter { it.isNotEmpty() }
        return when (segments.size) {
            2 if segments[0] in PATHS -> segments[1]
            1 if segments[0] !in PATHS -> segments[0]
            else -> null
        }
    }

    private fun String.toSearchKey(): String =
        Normalizer.normalize(lowercase(Locale.ROOT), Normalizer.Form.NFD)
            .replace(DIACRITICS_REGEX, "")
            .replace(APOSTROPHES_REGEX, " ")

    private data class Catalogue(
        val base: HttpUrl?,
        val types: List<String>,
        val genres: List<Pair<String, String>>,
        val entries: List<Entry>,
    ) {
        val usedGenres: List<Pair<String, String>>
            get() {
                val used = entries.asSequence()
                    .filter { types.getOrNull(it.type) != WEBNOVEL }
                    .flatMap { it.genres.asSequence() }
                    .toHashSet()
                return genres.filterIndexed { idx, _ -> idx in used }
            }
    }

    private data class Entry(
        val title: String,
        val slug: String,
        val cover: String,
        val type: Int,
        val genres: List<Int>,
        val weekViews: Int,
        val views: Int,
        val rating: Double,
        val completed: Int,
        val chapterCount: Int,
        val updatedAt: Long,
        val altNames: String,
    )
}