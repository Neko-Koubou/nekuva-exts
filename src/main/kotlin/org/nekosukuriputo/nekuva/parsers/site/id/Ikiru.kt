package org.nekosukuriputo.nekuva.parsers.site.id

import okhttp3.Headers
import okhttp3.HttpUrl
import org.json.JSONArray
import org.json.JSONObject
import org.jsoup.Jsoup
import org.nekosukuriputo.nekuva.parsers.MangaLoaderContext
import org.nekosukuriputo.nekuva.parsers.MangaSourceParser
import org.nekosukuriputo.nekuva.parsers.config.ConfigKey
import org.nekosukuriputo.nekuva.parsers.core.PagedMangaParser
import org.nekosukuriputo.nekuva.parsers.model.*
import org.nekosukuriputo.nekuva.parsers.network.CommonHeaders
import org.nekosukuriputo.nekuva.parsers.util.*
import org.nekosukuriputo.nekuva.parsers.util.json.*
import java.text.SimpleDateFormat
import java.util.*

@MangaSourceParser("IKIRU", "Ikiru", "id")
internal class Ikiru(context: MangaLoaderContext) :
	PagedMangaParser(context, MangaParserSource.IKIRU, 20) {

	override val configKeyDomain = ConfigKey.Domain(
		"v1.ikiru.ws",
		"11.ikiru.wtf",
		"10.ikiru.wtf",
		"09.ikiru.wtf",
		"07.ikiru.wtf",
	)

	private val defaultCdnUrl = "https://cdn.ikiru.app"

	override fun onCreateConfig(keys: MutableCollection<ConfigKey<*>>) {
		super.onCreateConfig(keys)
		keys.add(userAgentKey)
	}

	override fun getRequestHeaders(): Headers = super.getRequestHeaders().newBuilder()
		.add(CommonHeaders.REFERER, "https://$domain/")
		.add(CommonHeaders.ORIGIN, "https://$domain")
		.build()

	override val availableSortOrders: Set<SortOrder> = EnumSet.of(
		SortOrder.POPULARITY,
		SortOrder.UPDATED,
		SortOrder.NEWEST,
		SortOrder.RATING,
		SortOrder.ALPHABETICAL,
	)

	override val filterCapabilities: MangaListFilterCapabilities
		get() = MangaListFilterCapabilities(
			isMultipleTagsSupported = true,
			isTagsExclusionSupported = true,
			isSearchSupported = true,
			isSearchWithFiltersSupported = true,
			isAuthorSearchSupported = true,
		)

	override suspend fun getFilterOptions() = MangaListFilterOptions(
		availableTags = fetchAvailableTags(),
		availableStates = EnumSet.of(
			MangaState.ONGOING,
			MangaState.FINISHED,
			MangaState.PAUSED,
		),
		availableContentTypes = EnumSet.of(
			ContentType.MANGA,
			ContentType.MANHWA,
			ContentType.MANHUA,
			ContentType.NOVEL,
		),
	)

	override suspend fun getListPage(page: Int, order: SortOrder, filter: MangaListFilter): List<Manga> {
		val url = urlBuilder().addPathSegments("api/v1/series").apply {
			addQueryParameter("page", page.toString())
			addQueryParameter("limit", pageSize.toString())
			addQueryParameter(
				"sort",
				when (order) {
					SortOrder.POPULARITY -> "popular"
					SortOrder.UPDATED -> "update"
					SortOrder.NEWEST -> "added"
					SortOrder.RATING -> "rating"
					SortOrder.ALPHABETICAL -> "title"
					else -> "popular"
				},
			)

			filter.query?.trim()?.takeIf { it.isNotEmpty() }?.let { query ->
				addQueryParameter("q", query)
			}

			filter.author?.trim()?.takeIf { it.isNotEmpty() }?.let { author ->
				addQueryParameter("author", author)
			}

			if (filter.tags.isNotEmpty()) {
				val genresParam = filter.tags.mapNotNull(::resolveGenreParam).joinToString(",")
				if (genresParam.isNotEmpty()) {
					addQueryParameter("genre", genresParam)
				}
			}

			if (filter.tagsExclude.isNotEmpty()) {
				val excludeParam = filter.tagsExclude.mapNotNull(::resolveGenreParam).joinToString(",")
				if (excludeParam.isNotEmpty()) {
					addQueryParameter("exclude", excludeParam)
				}
			}

			// /api/v1/series only accepts a single type value
			filter.types.firstNotNullOfOrNull { type ->
				when (type) {
					ContentType.MANGA -> "Manga"
					ContentType.MANHWA -> "Manhwa"
					ContentType.MANHUA -> "Manhua"
					ContentType.NOVEL -> "Novel"
					else -> null
				}
			}?.let { typeParam ->
				addQueryParameter("type", typeParam)
			}

			// /api/v1/series only accepts a single status value
			filter.states.firstNotNullOfOrNull { state ->
				when (state) {
					MangaState.ONGOING -> "Ongoing"
					MangaState.FINISHED -> "Completed"
					MangaState.PAUSED -> "Hiatus"
					else -> null
				}
			}?.let { statusParam ->
				addQueryParameter("status", statusParam)
			}
		}.build()

		val json = webClient.httpGet(url).parseJson()
		val items = json.optJSONArray("data") ?: return emptyList()

		return items.mapJSON { jo ->
			val slug = jo.getString("slug")
			val relativeUrl = "/manga/$slug/"
			Manga(
				id = generateUid(relativeUrl),
				url = relativeUrl,
				publicUrl = "https://$domain/series/$slug",
				title = jo.getString("title"),
				altTitles = parseAltTitles(jo.opt("altTitles")),
				coverUrl = resolveImageUrl(jo.getStringOrNull("coverUrl")),
				largeCoverUrl = null,
				description = jo.getStringOrNull("synopsis")?.let(::cleanHtmlDescription),
				rating = parseRating(jo.opt("rating")),
				tags = parseGenres(jo.optJSONArray("genreList") ?: jo.optJSONArray("genres")),
				authors = parseAuthors(jo),
				state = parseState(jo.getStringOrNull("status")),
				contentRating = if (jo.getBooleanOrDefault("isAdult", false)) ContentRating.ADULT else null,
				source = source,
			)
		}
	}

	override suspend fun getDetails(manga: Manga): Manga {
		val slug = extractMangaSlug(manga.url)
		val detailUrl = urlBuilder()
			.addPathSegments("api/v1/series")
			.addPathSegment(slug)
			.build()

		val json = webClient.httpGet(detailUrl).parseJson()
		val data = json.getJSONObject("data")
		val realSlug = data.getStringOrNull("slug") ?: slug

		val coverUrl = resolveImageUrl(data.getStringOrNull("coverUrl") ?: data.getStringOrNull("img")) ?: manga.coverUrl
		val largeCoverUrl = resolveImageUrl(data.getStringOrNull("backdropUrl")) ?: coverUrl
		val parsedTags = parseGenres(
			data.optJSONArray("genreObjects") ?: data.optJSONArray("genreList") ?: data.optJSONArray("genres"),
		)
		val parsedAuthors = parseAuthors(data)
		val parsedAltTitles = parseAltTitles(data.opt("altTitles"))
		val parsedRating = parseRating(data.opt("rating"))
		val chaptersArray = data.optJSONArray("chapters") ?: JSONArray()

		val chapters = chaptersArray.mapChapters(reversed = true) { _, ch ->
			val number = ch.getFloatOrDefault("chapterNumber", -1f)
			val numberStr = formatChapterNumber(ch.opt("chapterNumber"), number)
			if (numberStr.isEmpty()) return@mapChapters null
			val chapterUrl = "/manga/$realSlug/chapter-$numberStr/"
			val title = ch.getStringOrNull("title")?.takeIf { it.isNotBlank() } ?: "Chapter $numberStr"
			val uploadDate = (
				ch.getStringOrNull("publishedAt")
					?: ch.getStringOrNull("updatedAt")
					?: ch.getStringOrNull("createdAt")
				)?.parseIsoDate() ?: 0L

			MangaChapter(
				id = generateUid(chapterUrl),
				title = title,
				number = number,
				volume = 0,
				url = chapterUrl,
				scanlator = null,
				uploadDate = uploadDate,
				branch = null,
				source = source,
			)
		}

		return manga.copy(
			publicUrl = "https://$domain/series/$realSlug",
			title = data.getStringOrNull("title") ?: manga.title,
			altTitles = parsedAltTitles.ifEmpty { manga.altTitles },
			description = data.getStringOrNull("synopsis")?.let(::cleanHtmlDescription) ?: manga.description,
			coverUrl = coverUrl,
			largeCoverUrl = largeCoverUrl,
			rating = if (parsedRating != RATING_UNKNOWN) parsedRating else manga.rating,
			tags = parsedTags.ifEmpty { manga.tags },
			authors = parsedAuthors.ifEmpty { manga.authors },
			state = parseState(data.getStringOrNull("status")) ?: manga.state,
			contentRating = if (data.getBooleanOrDefault("isAdult", false)) ContentRating.ADULT else manga.contentRating,
			chapters = chapters,
		)
	}

	override suspend fun getPages(chapter: MangaChapter): List<MangaPage> {
		val (mangaSlug, rawNum) = extractChapterParts(chapter.url)
		val candidateNum = if (LEGACY_WP_POST_ID_REGEX.containsMatchIn(rawNum)) {
			rawNum.substringBeforeLast('.')
		} else {
			rawNum
		}

		var json = fetchChapterJson(mangaSlug, candidateNum)
		var data = json.optJSONObject("data")

		if ((json.optBoolean("success") != true || data == null) && chapter.number > 0f) {
			val fallbackNum = formatChapterNumber(null, chapter.number)
			if (fallbackNum.isNotEmpty() && fallbackNum != candidateNum) {
				json = fetchChapterJson(mangaSlug, fallbackNum)
				data = json.optJSONObject("data")
			}
		}

		val pages = data?.optJSONArray("pages") ?: return emptyList()
		val indexedUrls = ArrayList<Pair<Int, String>>(pages.length())
		for (i in 0 until pages.length()) {
			val item = pages.getJSONObject(i)
			val rawImage = item.getStringOrNull("imageUrl") ?: item.getStringOrNull("filePath") ?: continue
			val imageUrl = resolveImageUrl(rawImage) ?: continue
			val pageNum = item.optInt("pageNumber", i)
			indexedUrls.add(pageNum to imageUrl)
		}

		return indexedUrls
			.sortedBy { it.first }
			.map { (_, imageUrl) ->
				MangaPage(
					id = generateUid(imageUrl),
					url = imageUrl,
					preview = null,
					source = source,
				)
			}
	}

	private suspend fun fetchChapterJson(mangaSlug: String, chapterNumber: String): JSONObject {
		val url = urlBuilder()
			.addPathSegments("api/v1/series")
			.addPathSegment(mangaSlug)
			.addPathSegment("chapters")
			.addPathSegment(chapterNumber)
			.build()
		return webClient.httpGet(url).parseJson()
	}

	override suspend fun resolveLink(resolver: LinkResolver, link: HttpUrl): Manga? {
		val segments = link.pathSegments.filter { it.isNotEmpty() }
		val baseIndex = segments.indexOf("series").takeIf { it != -1 } ?: segments.indexOf("manga")
		val slug = if (baseIndex != -1) segments.getOrNull(baseIndex + 1) else null
		if (slug.isNullOrEmpty()) return null
		val relativeUrl = "/manga/$slug/"
		return resolver.resolveManga(
			parser = this,
			url = relativeUrl,
			id = generateUid(relativeUrl),
		)
	}

	private suspend fun fetchAvailableTags(): Set<MangaTag> {
		val json = webClient.httpGet("https://$domain/api/v1/genres").parseJson()
		val allGenres = json.optJSONArray("data") ?: return emptySet()
		val tags = LinkedHashSet<MangaTag>(allGenres.length())
		val seenKeys = HashSet<String>(allGenres.length())

		for (i in 0 until allGenres.length()) {
			val item = allGenres.getJSONObject(i)
			if (item.optInt("seriesCount", 1) <= 0) continue
			val rawName = item.getStringOrNull("name")?.trim()?.takeIf { it.isNotEmpty() } ?: continue
			val slug = item.getStringOrNull("slug")?.trim()?.takeIf { it.isNotEmpty() }
				?: rawName.lowercase(Locale.ROOT)
			if (seenKeys.add(slug.lowercase(Locale.ROOT))) {
				tags.add(
					MangaTag(
						key = slug,
						title = rawName.toTitleCase(sourceLocale),
						source = source,
					),
				)
			}
		}

		return tags
	}

	private fun resolveGenreParam(tag: MangaTag): String? {
		val key = tag.key.trim()
		if (key.isEmpty() || UUID_REGEX.matches(key)) {
			return tag.title.trim().takeIf { it.isNotEmpty() }
		}
		return key
	}

	private fun parseGenres(array: JSONArray?): Set<MangaTag> {
		if (array == null) return emptySet()
		val tags = LinkedHashSet<MangaTag>(array.length())
		val seenKeys = HashSet<String>(array.length())
		for (i in 0 until array.length()) {
			val item = array.opt(i)
			val rawName: String
			val slug: String
			when (item) {
				is JSONObject -> {
					rawName = item.getStringOrNull("name")?.trim()?.takeIf { it.isNotEmpty() } ?: continue
					slug = item.getStringOrNull("slug")?.trim()?.takeIf { it.isNotEmpty() }
						?: rawName.lowercase(Locale.ROOT)
				}

				is String -> {
					rawName = item.trim().takeIf { it.isNotEmpty() } ?: continue
					slug = rawName.lowercase(Locale.ROOT)
				}

				else -> continue
			}
			if (seenKeys.add(slug.lowercase(Locale.ROOT))) {
				tags.add(
					MangaTag(
						key = slug,
						title = rawName.toTitleCase(sourceLocale),
						source = source,
					),
				)
			}
		}
		return tags
	}

	private fun parseAuthors(obj: JSONObject): Set<String> {
		val creators = obj.optJSONArray("creators")
		if (creators != null) {
			val authorNames = LinkedHashSet<String>()
			val fallbackNames = LinkedHashSet<String>()
			for (i in 0 until creators.length()) {
				val creator = creators.optJSONObject(i) ?: continue
				val name = creator.getStringOrNull("name")?.trim()?.takeIf { it.isNotEmpty() } ?: continue
				val role = creator.getStringOrNull("role")?.trim()?.lowercase(Locale.ROOT)
				if (role == "author") {
					authorNames.add(name)
				} else {
					fallbackNames.add(name)
				}
			}
			if (authorNames.isNotEmpty()) return authorNames
			if (fallbackNames.isNotEmpty()) return fallbackNames
		}
		val rawAuthor = obj.getStringOrNull("author")?.trim()
		return if (!rawAuthor.isNullOrEmpty() && rawAuthor != "-") {
			setOf(rawAuthor)
		} else {
			emptySet()
		}
	}

	private fun parseAltTitles(raw: Any?): Set<String> {
		if (raw == null || raw === JSONObject.NULL) return emptySet()
		return when (raw) {
			is JSONArray -> buildSet {
				for (i in 0 until raw.length()) {
					raw.optString(i).trim().takeIf(String::isNotEmpty)?.let(::add)
				}
			}

			is String -> {
				val trimmed = raw.trim()
				if (trimmed.isEmpty()) {
					emptySet()
				} else if (trimmed.startsWith('[')) {
					trimmed.toJSONArrayOrNull()?.let(::parseAltTitles) ?: emptySet()
				} else {
					trimmed.split(',')
						.mapNotNull { it.trim().takeIf(String::isNotEmpty) }
						.toSet()
				}
			}

			else -> emptySet()
		}
	}

	private fun parseRating(raw: Any?): Float {
		val score = when (raw) {
			is Number -> raw.toFloat()
			is String -> raw.trim().toFloatOrNull() ?: -1f
			else -> -1f
		}
		return if (score > 0f) (score / 10f).coerceIn(0f, 1f) else RATING_UNKNOWN
	}

	private fun parseState(status: String?): MangaState? = when (status?.uppercase(Locale.ROOT)) {
		"ONGOING" -> MangaState.ONGOING
		"COMPLETED", "FINISHED" -> MangaState.FINISHED
		"HIATUS", "PAUSED" -> MangaState.PAUSED
		"DROPPED", "CANCELLED" -> MangaState.ABANDONED
		else -> null
	}

	private fun resolveImageUrl(raw: String?): String? {
		val trimmed = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return null
		return if (trimmed.startsWith("http://", ignoreCase = true) ||
			trimmed.startsWith("https://", ignoreCase = true)
		) {
			trimmed
		} else {
			"$defaultCdnUrl/${trimmed.trimStart('/')}"
		}
	}

	private fun cleanHtmlDescription(raw: String): String? {
		return Jsoup.parseBodyFragment(raw).text().trim().nullIfEmpty()
	}

	private fun extractMangaSlug(rawUrl: String): String {
		val withoutQuery = rawUrl.substringBefore('?')
		val afterPrefix = when {
			"/series/" in withoutQuery -> withoutQuery.substringAfter("/series/")
			"/manga/" in withoutQuery -> withoutQuery.substringAfter("/manga/")
			else -> withoutQuery
		}
		val segment = afterPrefix.trim('/').substringBefore('/')
		return safeUrlDecode(segment)
	}

	private fun extractChapterParts(rawUrl: String): Pair<String, String> {
		val withoutQuery = rawUrl.substringBefore('?')
		val afterPrefix = when {
			"/series/" in withoutQuery -> withoutQuery.substringAfter("/series/")
			"/manga/" in withoutQuery -> withoutQuery.substringAfter("/manga/")
			else -> withoutQuery
		}.trim('/')
		val mangaSlug = safeUrlDecode(afterPrefix.substringBefore('/'))
		val rest = afterPrefix.substringAfter('/', "")
		val rawNum = when {
			rest.startsWith("chapter/") -> rest.removePrefix("chapter/").substringBefore('/')
			rest.startsWith("chapter-") -> rest.removePrefix("chapter-").substringBefore('/')
			else -> rest.substringBefore('/')
		}.trim('/')
		return mangaSlug to rawNum
	}

	private fun safeUrlDecode(value: String): String {
		if (!REGEX_PERCENT_ENCODED.containsMatchIn(value)) return value
		return try {
			value.urlDecode()
		} catch (_: Exception) {
			value
		}
	}

	private fun formatChapterNumber(raw: Any?, floatVal: Float): String {
		if (raw == null || raw === JSONObject.NULL) {
			return if (floatVal >= 0f) {
				if (floatVal % 1f == 0f) floatVal.toInt().toString() else floatVal.toString()
			} else {
				""
			}
		}
		return when (raw) {
			is Number -> {
				val d = raw.toDouble()
				if (d % 1.0 == 0.0) d.toLong().toString() else d.toString()
			}

			is String -> raw.trim()
			else -> if (floatVal >= 0f) {
				if (floatVal % 1f == 0f) floatVal.toInt().toString() else floatVal.toString()
			} else {
				""
			}
		}
	}

	private fun String.parseIsoDate(): Long {
		return try {
			val normalized = replace(REGEX_MILLIS_UTC, "Z")
				.replace("+00:00", "Z")
			SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US)
				.apply {
					timeZone = TimeZone.getTimeZone("UTC")
				}
				.parse(normalized)?.time ?: 0L
		} catch (_: Exception) {
			0L
		}
	}

	private companion object {
		val UUID_REGEX = Regex("^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$")
		val LEGACY_WP_POST_ID_REGEX = Regex("\\.\\d{5,}$")
		val REGEX_MILLIS_UTC = Regex("\\.\\d+(?=Z$|\\+00:00$)")
		val REGEX_PERCENT_ENCODED = Regex("%[0-9a-fA-F]{2}")
	}
}
