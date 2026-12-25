package org.nekosukuriputo.nekuva.parsers

import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.nekosukuriputo.nekuva.parsers.model.ContentType
import org.nekosukuriputo.nekuva.parsers.model.MangaListFilter
import org.nekosukuriputo.nekuva.parsers.model.MangaParserSource
import org.nekosukuriputo.nekuva.parsers.model.MangaState
import org.nekosukuriputo.nekuva.parsers.model.SortOrder
import org.nekosukuriputo.nekuva.parsers.util.mimeType
import java.util.EnumSet
import kotlin.time.Duration.Companion.minutes

internal class KiryuuParserTest {

	private val context = MangaLoaderContextMock
	private val timeout = 2.minutes

	@Test
	fun kiryuuFiltersSearchAndSorts() = runTest(timeout = timeout) {
		val parser = context.newParserInstance(MangaParserSource.KIRYUU)
		val options = parser.getFilterOptions()
		assertTrue(options.availableTags.isNotEmpty())
		assertTrue(options.availableStates.isNotEmpty())
		assertTrue(options.availableContentTypes.isNotEmpty())

		// All declared sort orders return results
		for (order in parser.availableSortOrders) {
			val sorted = parser.getList(0, order, MangaListFilter.EMPTY)
			assertTrue(sorted.isNotEmpty(), "Empty list for Kiryuu sort order $order")
		}

		// Search
		val searchResults = parser.getList(0, SortOrder.UPDATED, MangaListFilter(query = "overgeared"))
		assertTrue(searchResults.any { it.title.contains("Overgeared", ignoreCase = true) })

		// Combined filter: genre + type + status
		val actionTag = options.availableTags.first { it.key == "action" }
		val filtered = parser.getList(
			0,
			SortOrder.POPULARITY,
			MangaListFilter(
				tags = setOf(actionTag),
				types = EnumSet.of(ContentType.MANHWA),
				states = EnumSet.of(MangaState.ONGOING),
			),
		)
		assertTrue(filtered.isNotEmpty())
	}

	@Test
	fun kiryuuDetailsPagesAndLinks() = runTest(timeout = timeout) {
		val parser = context.newParserInstance(MangaParserSource.KIRYUU)
		val list = parser.getList(0, SortOrder.POPULARITY, MangaListFilter.EMPTY)
		assertTrue(list.isNotEmpty())

		val sample = list.first()
		val details = parser.getDetails(sample)
		assertEquals(sample.id, details.id)
		assertTrue(details.publicUrl.startsWith("https://kiryuu.net/manga/"))
		val chapters = checkNotNull(details.chapters)
		assertFalse(chapters.isEmpty())

		val pages = parser.getPages(chapters.last())
		assertTrue(pages.isNotEmpty())
		context.doRequest(parser.getPageUrl(pages.first()), MangaParserSource.KIRYUU).use { res ->
			assertTrue(res.isSuccessful, "Kiryuu image fetch failed: ${res.code}")
			assertTrue(res.mimeType?.startsWith("image/") == true, "Unexpected mimeType: ${res.mimeType}")
		}

		// New and old links resolve to identical UID
		val slug = sample.url.trim('/').substringAfter("manga/")
		val resolvedNew = context.newLinkResolver("https://kiryuu.net/manga/$slug").getManga()
		val resolvedOld = context.newLinkResolver("https://v8.kiryuu.to/manga/$slug/").getManga()
		assertEquals(sample.id, resolvedNew?.id)
		assertEquals(sample.id, resolvedOld?.id)
	}
}
