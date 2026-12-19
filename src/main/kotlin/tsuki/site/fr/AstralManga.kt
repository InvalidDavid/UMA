package tsuki.site.fr

import tsuki.MangaLoaderContext
import tsuki.MangaSourceParser
import tsuki.config.ConfigKey
import tsuki.core.PagedMangaParser
import tsuki.exception.ParseException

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

import tsuki.util.generateUid
import tsuki.util.json.getStringOrNull
import tsuki.util.parseHtml
import tsuki.util.parseJson
import tsuki.util.suspendlazy.suspendLazy
import tsuki.util.toAbsoluteUrl

import okhttp3.HttpUrl.Companion.toHttpUrl

import org.json.JSONArray
import org.json.JSONObject

import java.text.SimpleDateFormat
import java.util.EnumSet
import java.util.Locale
import java.util.TimeZone

@MangaSourceParser("ASTRALMANGA", "Astral Manga", "fr")
internal class AstralManga(context: MangaLoaderContext) :
    PagedMangaParser(context, MangaParserSource.ASTRALMANGA, 24) {

    override val configKeyDomain = ConfigKey.Domain("astral-manga.fr")

    override fun onCreateConfig(keys: MutableCollection<ConfigKey<*>>) {
        super.onCreateConfig(keys)
        keys.add(userAgentKey)
    }

    override val availableSortOrders: Set<SortOrder> = EnumSet.of(
        SortOrder.ALPHABETICAL,
        SortOrder.ALPHABETICAL_DESC,
    )

    override val filterCapabilities = MangaListFilterCapabilities(
        isSearchSupported = true,
        isSearchWithFiltersSupported = true,
        isMultipleTagsSupported = true,
        isTagsExclusionSupported = true,
    )

    private val genres = suspendLazy {
        val names = sortedSetOf<String>()
        for (page in 1..20) {
            val arr = webClient.httpGet("https://$domain/api/mangas?page=$page&pageSize=100&sortBy=title&sortOrder=asc")
                .parseJson().optJSONArray("mangas").objects()
            arr.forEach { names += it.names("genres") }
            if (arr.size < 100) break
        }
        names.mapTo(LinkedHashSet()) { MangaTag(title = it, key = it, source = source) }
    }

    override suspend fun getFilterOptions() = MangaListFilterOptions(
        availableTags = genres.get(),
        availableStates = EnumSet.of(
            MangaState.ONGOING,
            MangaState.FINISHED,
            MangaState.PAUSED,
            MangaState.ABANDONED,
        ),
        availableContentTypes = EnumSet.of(
            ContentType.MANGA,
            ContentType.MANHWA,
            ContentType.MANHUA,
        ),
    )

    override suspend fun getListPage(page: Int, order: SortOrder, filter: MangaListFilter): List<Manga> {
        val url = "https://$domain/api/mangas".toHttpUrl().newBuilder().apply {
            addQueryParameter("page", page.toString())
            addQueryParameter("pageSize", pageSize.toString())
            filter.query?.trim()?.takeIf { it.isNotEmpty() }?.let { addQueryParameter("query", it) }
            if (filter.tags.isNotEmpty()) {
                addQueryParameter("includedGenres", filter.tags.joinToString(",") { it.key })
                addQueryParameter("includeMode", "and")
            }
            if (filter.tagsExclude.isNotEmpty()) {
                addQueryParameter("excludedGenres", filter.tagsExclude.joinToString(",") { it.key })
                addQueryParameter("excludeMode", "or")
            }
            filter.states.mapNotNull { it.toApi() }.takeIf { it.isNotEmpty() }?.let {
                addQueryParameter("includedStatuses", it.joinToString(","))
                addQueryParameter("statusIncludeMode", "or")
            }
            filter.types.mapNotNull { it.toApi() }.takeIf { it.isNotEmpty() }?.let {
                addQueryParameter("includedTypes", it.joinToString(","))
                addQueryParameter("typeIncludeMode", "or")
            }
            addQueryParameter("sortBy", "title")
            addQueryParameter("sortOrder", if (order == SortOrder.ALPHABETICAL_DESC) "desc" else "asc")
        }.build()
        val arr = webClient.httpGet(url).parseJson().optJSONArray("mangas") ?: return emptyList()
        return (0 until arr.length()).mapNotNull { i -> arr.optJSONObject(i)?.toManga() }
    }

    override suspend fun getDetails(manga: Manga): Manga {
        val doc = webClient.httpGet(manga.url.toAbsoluteUrl(domain)).parseHtml()
        val data = doc.flightData().objectAfter("\"manga\":{\"id\":")
            ?: throw ParseException("Manga data not found", manga.url.toAbsoluteUrl(domain))
        val details = data.toManga() ?: manga
        val people = (data.names("authors") + data.names("artists")).toSet()
        val dateFormat = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss", Locale.ROOT).apply {
            timeZone = TimeZone.getTimeZone("UTC")
        }
        val now = System.currentTimeMillis()
        val chapters = data.optJSONArray("chapters").objects().mapNotNull { ch ->
            val id = ch.getStringOrNull("id") ?: return@mapNotNull null
            val number = ch.optDouble("orderId", 0.0).toFloat()
            val date = ch.getStringOrNull("publishDate")?.removePrefix("\$D")?.let {
                runCatching { dateFormat.parse(it.substringBefore('.'))?.time }.getOrNull()
            } ?: 0L
            if (date > now) return@mapNotNull null
            val name = ch.getStringOrNull("name")?.trim().orEmpty()
            val label = "Chapitre ${number.toString().removeSuffix(".0")}"
            val url = "${manga.url}/chapter/$id"
            MangaChapter(
                id = generateUid(url),
                title = if (name.isEmpty()) label else "$label : $name",
                number = number,
                volume = 0,
                url = url,
                scanlator = data.names("teams").joinToString().ifEmpty { null },
                uploadDate = date,
                branch = null,
                source = source,
            )
        }.sortedBy { it.number }
        return details.copy(
            description = data.getStringOrNull("description"),
            authors = people,
            chapters = chapters,
        )
    }

    override suspend fun getPages(chapter: MangaChapter): List<MangaPage> {
        val url = chapter.url.toAbsoluteUrl(domain)
        val chapterId = chapter.url.substringAfterLast('/')
        val data = webClient.httpGet(url).parseHtml().flightData().objectAfter("\"chapter\":{\"id\":\"$chapterId\"")
            ?: throw ParseException("Chapter data not found", url)
        return data.optJSONArray("images").objects()
            .sortedBy { it.optInt("orderId") }
            .mapNotNull { img ->
                val link = img.getStringOrNull("link")?.toCdnUrl() ?: return@mapNotNull null
                MangaPage(id = generateUid(link), url = link, preview = null, source = source)
            }
    }

    private fun JSONObject.toManga(): Manga? {
        val urlId = getStringOrNull("urlId") ?: return null
        val url = "/manga/$urlId"
        return Manga(
            id = generateUid(url),
            title = getStringOrNull("title") ?: return null,
            altTitles = emptySet(),
            url = url,
            publicUrl = url.toAbsoluteUrl(domain),
            rating = optDouble("avgNote", 0.0).toFloat().takeIf { it > 0f }?.div(5f) ?: RATING_UNKNOWN,
            contentRating = when {
                optBoolean("isAdult") -> ContentRating.ADULT
                optBoolean("isAdvised") -> ContentRating.SUGGESTIVE
                else -> ContentRating.SAFE
            },
            coverUrl = optJSONObject("cover")?.optJSONObject("image")?.getStringOrNull("link")?.toCdnUrl(),
            tags = names("genres").mapTo(LinkedHashSet()) { MangaTag(title = it, key = it, source = source) },
            state = when (getStringOrNull("status")) {
                "ON_GOING" -> MangaState.ONGOING
                "COMPLETED" -> MangaState.FINISHED
                "PAUSED" -> MangaState.PAUSED
                "ABORTED" -> MangaState.ABANDONED
                else -> null
            },
            authors = emptySet(),
            source = source,
        )
    }

    private fun String.toCdnUrl(): String {
        val path = if (startsWith("s3:")) "https://cdn.$domain/" + removePrefix("s3:") else this
        return path.toHttpUrl().toString()
    }

    private fun JSONObject.names(key: String): List<String> =
        optJSONArray(key).objects().mapNotNull { it.getStringOrNull("name")?.trim()?.takeIf(String::isNotEmpty) }

    private fun JSONArray?.objects(): List<JSONObject> =
        if (this == null) emptyList() else (0 until length()).mapNotNull { optJSONObject(it) }

    private fun MangaState.toApi() = when (this) {
        MangaState.ONGOING -> "ON_GOING"
        MangaState.FINISHED -> "COMPLETED"
        MangaState.PAUSED -> "PAUSED"
        MangaState.ABANDONED -> "ABORTED"
        else -> null
    }

    private fun ContentType.toApi() = when (this) {
        ContentType.MANGA -> "MANGA"
        ContentType.MANHWA -> "MANHWA"
        ContentType.MANHUA -> "MANHUA"
        else -> null
    }

    private fun org.jsoup.nodes.Document.flightData(): String =
        select("script").mapNotNull { script ->
            val text = script.data()
            val start = text.indexOf("self.__next_f.push([1,")
            if (start < 0) return@mapNotNull null
            val raw = text.substring(start + "self.__next_f.push([1,".length).trim().removeSuffix(";").removeSuffix(")").removeSuffix("]")
            runCatching { JSONArray("[$raw]").getString(0) }.getOrNull()
        }.joinToString("")

    private fun String.objectAfter(marker: String): JSONObject? {
        val keyAt = indexOf(marker)
        if (keyAt < 0) return null
        val start = indexOf('{', keyAt + marker.substringBefore('{').length)
        var depth = 0
        var inString = false
        var escaped = false
        for (i in start until length) {
            val c = this[i]
            if (inString) {
                when {
                    escaped -> escaped = false
                    c == '\\' -> escaped = true
                    c == '"' -> inString = false
                }
            } else {
                when (c) {
                    '"' -> inString = true
                    '{' -> depth++
                    '}' -> if (--depth == 0) return runCatching { JSONObject(substring(start, i + 1)) }.getOrNull()
                }
            }
        }
        return null
    }
}
