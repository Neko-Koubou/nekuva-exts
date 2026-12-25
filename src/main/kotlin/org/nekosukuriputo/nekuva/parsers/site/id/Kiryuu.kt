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
import org.nekosukuriputo.nekuva.parsers.model.ContentType
import org.nekosukuriputo.nekuva.parsers.model.Manga
import org.nekosukuriputo.nekuva.parsers.model.MangaChapter
import org.nekosukuriputo.nekuva.parsers.model.MangaListFilter
import org.nekosukuriputo.nekuva.parsers.model.MangaListFilterCapabilities
import org.nekosukuriputo.nekuva.parsers.model.MangaListFilterOptions
import org.nekosukuriputo.nekuva.parsers.model.MangaPage
import org.nekosukuriputo.nekuva.parsers.model.MangaParserSource
import org.nekosukuriputo.nekuva.parsers.model.MangaState
import org.nekosukuriputo.nekuva.parsers.model.MangaTag
import org.nekosukuriputo.nekuva.parsers.model.RATING_UNKNOWN
import org.nekosukuriputo.nekuva.parsers.model.SortOrder
import org.nekosukuriputo.nekuva.parsers.network.CommonHeaders
import org.nekosukuriputo.nekuva.parsers.util.LinkResolver
import org.nekosukuriputo.nekuva.parsers.util.generateUid
import org.nekosukuriputo.nekuva.parsers.util.json.getFloatOrDefault
import org.nekosukuriputo.nekuva.parsers.util.json.getStringOrNull
import org.nekosukuriputo.nekuva.parsers.util.json.mapJSON
import org.nekosukuriputo.nekuva.parsers.util.json.toJSONArrayOrNull
import org.nekosukuriputo.nekuva.parsers.util.mapChapters
import org.nekosukuriputo.nekuva.parsers.util.nullIfEmpty
import org.nekosukuriputo.nekuva.parsers.util.parseHtml
import org.nekosukuriputo.nekuva.parsers.util.toTitleCase
import org.nekosukuriputo.nekuva.parsers.util.urlBuilder
import org.nekosukuriputo.nekuva.parsers.util.urlDecode
import java.text.SimpleDateFormat
import java.util.EnumSet
import java.util.Locale
import java.util.TimeZone

@MangaSourceParser("KIRYUU", "Kiryuu", "id")
internal class Kiryuu(context: MangaLoaderContext) :
	PagedMangaParser(context, MangaParserSource.KIRYUU, 24) {

	override val configKeyDomain = ConfigKey.Domain(
		"kiryuu.net",
		"v8.kiryuu.to",
		"v7.kiryuu.to",
	)

	override fun onCreateConfig(keys: MutableCollection<ConfigKey<*>>) {
		super.onCreateConfig(keys)
		keys.add(userAgentKey)
	}

	override fun getRequestHeaders(): Headers = super.getRequestHeaders().newBuilder()
		.add(CommonHeaders.REFERER, "https://$domain/")
		.build()

	override val availableSortOrders: Set<SortOrder> = EnumSet.of(
		SortOrder.UPDATED,
		SortOrder.NEWEST,
		SortOrder.POPULARITY,
		SortOrder.RATING,
		SortOrder.ALPHABETICAL,
	)

	override val filterCapabilities: MangaListFilterCapabilities
		get() = MangaListFilterCapabilities(
			isMultipleTagsSupported = true,
			isSearchSupported = true,
			isSearchWithFiltersSupported = true,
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
		),
	)

	override suspend fun getListPage(page: Int, order: SortOrder, filter: MangaListFilter): List<Manga> {
		val url = urlBuilder().addPathSegment("manga").apply {
			addQueryParameter("page", page.toString())
			addQueryParameter(
				"sort",
				when (order) {
					SortOrder.UPDATED -> "latest_update"
					SortOrder.NEWEST -> "new_manga"
					SortOrder.POPULARITY -> "popular"
					SortOrder.RATING -> "rating"
					SortOrder.ALPHABETICAL -> "title"
					else -> "latest_update"
				},
			)

			filter.query?.trim()?.takeIf { it.isNotEmpty() }?.let { query ->
				addQueryParameter("search", query)
			}

			for (tag in filter.tags) {
				addQueryParameter("genre[]", tag.key)
			}

			for (type in filter.types) {
				val typeParam = when (type) {
					ContentType.MANGA -> "Manga"
					ContentType.MANHWA -> "Manhwa"
					ContentType.MANHUA -> "Manhua"
					else -> null
				}
				if (typeParam != null) {
					addQueryParameter("type[]", typeParam)
				}
			}

			for (state in filter.states) {
				val statusParam = when (state) {
					MangaState.ONGOING -> "ongoing"
					MangaState.FINISHED -> "tamat"
					MangaState.PAUSED -> "hiatus"
					else -> null
				}
				if (statusParam != null) {
					addQueryParameter("status[]", statusParam)
				}
			}
		}.build()

		val props = fetchInertiaProps(url)
		val data = props.optJSONObject("mangas")?.optJSONArray("data") ?: return emptyList()

		return data.mapJSON { jo ->
			val slug = jo.getString("slug")
			val relativeUrl = "/manga/$slug/"
			Manga(
				id = generateUid(relativeUrl),
				url = relativeUrl,
				publicUrl = "https://$domain/manga/$slug",
				title = jo.getString("title"),
				altTitles = parseAltTitles(jo.opt("alternative_titles")),
				coverUrl = jo.getStringOrNull("poster")?.takeIf { it.isNotBlank() },
				largeCoverUrl = null,
				description = jo.getStringOrNull("synopsis")?.let(::cleanDescription),
				rating = parseRating(jo.opt("rating")),
				tags = parseGenres(jo.optJSONArray("genres")),
				authors = parseAuthors(jo.getStringOrNull("author"), jo.getStringOrNull("artist")),
				state = parseState(jo.getStringOrNull("status")),
				contentRating = null,
				source = source,
			)
		}
	}

	override suspend fun getDetails(manga: Manga): Manga {
		val slug = extractMangaSlug(manga.url)
		val url = urlBuilder()
			.addPathSegment("manga")
			.addPathSegment(slug)
			.build()

		val props = fetchInertiaProps(url)
		val data = props.getJSONObject("manga")
		val realSlug = data.getStringOrNull("slug") ?: slug

		val parsedAltTitles = parseAltTitles(data.opt("alternative_titles"))
		val parsedTags = parseGenres(data.optJSONArray("genres"))
		val parsedAuthors = parseAuthors(data.getStringOrNull("author"), data.getStringOrNull("artist"))
		val parsedRating = parseRating(data.opt("rating"))
		val chaptersArray = data.optJSONArray("chapters") ?: JSONArray()

		val chapters = chaptersArray.mapChapters(reversed = true) { _, ch ->
			val number = ch.getFloatOrDefault("chapter_number", -1f)
			val numberStr = formatChapterNumber(ch.opt("chapter_number"), number)
			if (numberStr.isEmpty()) return@mapChapters null
			val chapterUrl = "/manga/$realSlug/chapter/$numberStr"
			val title = ch.getStringOrNull("title")?.takeIf { it.isNotBlank() } ?: "Chapter $numberStr"
			val uploadDate = ch.getStringOrNull("created_at")?.parseIsoDate() ?: 0L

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
			publicUrl = "https://$domain/manga/$realSlug",
			title = data.getStringOrNull("title") ?: manga.title,
			altTitles = parsedAltTitles.ifEmpty { manga.altTitles },
			description = data.getStringOrNull("synopsis")?.let(::cleanDescription) ?: manga.description,
			coverUrl = data.getStringOrNull("poster")?.takeIf { it.isNotBlank() } ?: manga.coverUrl,
			rating = if (parsedRating != RATING_UNKNOWN) parsedRating else manga.rating,
			tags = parsedTags.ifEmpty { manga.tags },
			authors = parsedAuthors.ifEmpty { manga.authors },
			state = parseState(data.getStringOrNull("status")) ?: manga.state,
			chapters = chapters,
		)
	}

	override suspend fun getPages(chapter: MangaChapter): List<MangaPage> {
		val normalizedPath = normalizeChapterPath(chapter.url)
		val url = urlBuilder()
			.addPathSegments(normalizedPath.trimStart('/'))
			.build()

		val props = fetchInertiaProps(url)
		val images = props.optJSONObject("chapter")?.optJSONArray("images") ?: return emptyList()
		val indexedUrls = ArrayList<Pair<Int, String>>(images.length())
		for (i in 0 until images.length()) {
			val item = images.getJSONObject(i)
			val imageUrl = item.getStringOrNull("r2_url")?.takeIf { it.isNotBlank() }
				?: item.getStringOrNull("image_path")?.takeIf { it.isNotBlank() }
				?: continue
			val order = item.optInt("order", i)
			indexedUrls.add(order to imageUrl)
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

	override suspend fun resolveLink(resolver: LinkResolver, link: HttpUrl): Manga? {
		val segments = link.pathSegments.filter { it.isNotEmpty() }
		val mangaIndex = segments.indexOf("manga")
		val slug = if (mangaIndex != -1) segments.getOrNull(mangaIndex + 1) else null
		if (slug.isNullOrEmpty()) return null
		val relativeUrl = "/manga/$slug/"
		return resolver.resolveManga(
			parser = this,
			url = relativeUrl,
			id = generateUid(relativeUrl),
		)
	}

	private suspend fun fetchInertiaProps(url: HttpUrl): JSONObject {
		val doc = webClient.httpGet(url).parseHtml()
		val raw = doc.selectFirst("#app")?.attr("data-page")
			?.takeIf { it.isNotBlank() }
			?: doc.selectFirst("[data-page]")?.attr("data-page")
				?.takeIf { it.isNotBlank() }
			?: error("Inertia data-page payload not found for $url")
		return JSONObject(raw).getJSONObject("props")
	}

	private suspend fun fetchAvailableTags(): Set<MangaTag> {
		val props = fetchInertiaProps(urlBuilder().addPathSegment("manga").build())
		return parseGenres(props.optJSONArray("genres"))
	}

	private fun parseGenres(array: JSONArray?): Set<MangaTag> {
		if (array == null) return emptySet()
		val tags = LinkedHashSet<MangaTag>(array.length())
		val seenKeys = HashSet<String>(array.length())
		for (i in 0 until array.length()) {
			val item = array.getJSONObject(i)
			val slug = item.getStringOrNull("slug")?.trim()?.takeIf { it.isNotEmpty() } ?: continue
			val rawName = item.getStringOrNull("name")?.trim()?.takeIf { it.isNotEmpty() } ?: slug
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

	private fun parseAuthors(vararg rawValues: String?): Set<String> = buildSet {
		for (raw in rawValues) {
			val trimmed = raw?.trim() ?: continue
			if (trimmed.isEmpty() || trimmed == "-") continue
			for (part in trimmed.split(',')) {
				val name = part.trim()
				if (name.isNotEmpty() && name != "-") {
					add(name)
				}
			}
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
				if (trimmed.isEmpty() || trimmed == "-") {
					emptySet()
				} else if (trimmed.startsWith('[')) {
					trimmed.toJSONArrayOrNull()?.let(::parseAltTitles) ?: emptySet()
				} else {
					trimmed.split(',', ';')
						.mapNotNull { it.trim().takeIf { s -> s.isNotEmpty() && s != "-" } }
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

	private fun parseState(status: String?): MangaState? = when (status?.trim()?.lowercase(Locale.ROOT)) {
		"ongoing" -> MangaState.ONGOING
		"tamat", "completed", "finished" -> MangaState.FINISHED
		"hiatus", "on-hiatus", "paused" -> MangaState.PAUSED
		"dropped", "cancelled" -> MangaState.ABANDONED
		else -> null
	}

	private fun cleanDescription(raw: String): String? {
		val trimmed = raw.trim()
		if (trimmed.isEmpty()) return null
		return if ('<' in trimmed) {
			Jsoup.parseBodyFragment(trimmed).text().trim().nullIfEmpty()
		} else {
			trimmed
		}
	}

	private fun extractMangaSlug(rawUrl: String): String {
		val withoutQuery = rawUrl.substringBefore('?')
		val afterManga = if ("/manga/" in withoutQuery) {
			withoutQuery.substringAfter("/manga/")
		} else {
			withoutQuery
		}
		val segment = afterManga.trim('/').substringBefore('/')
		return safeUrlDecode(segment)
	}

	private fun normalizeChapterPath(rawUrl: String): String {
		val withoutQuery = rawUrl.substringBefore('?').trim('/')
		val match = LEGACY_CHAPTER_REGEX.find(withoutQuery)
		if (match != null) {
			val slug = safeUrlDecode(match.groupValues[1])
			val num = match.groupValues[2]
			return "/manga/$slug/chapter/$num"
		}
		return "/" + withoutQuery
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
		val LEGACY_CHAPTER_REGEX = Regex("^manga/([^/]+)/chapter-([^/]+)$")
		val REGEX_MILLIS_UTC = Regex("\\.\\d+(?=Z$|\\+00:00$)")
		val REGEX_PERCENT_ENCODED = Regex("%[0-9a-fA-F]{2}")
	}
}
