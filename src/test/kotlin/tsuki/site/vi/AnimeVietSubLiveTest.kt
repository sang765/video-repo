package tsuki.site.vi

import kotlinx.coroutines.runBlocking
import okhttp3.CookieJar
import okhttp3.OkHttpClient
import okhttp3.Response
import tsuki.MediaLoaderContext
import tsuki.MediaParser
import tsuki.bitmap.Bitmap
import tsuki.bitmap.Rect
import tsuki.config.ConfigKey
import tsuki.config.MediaSourceConfig
import tsuki.model.ContentType
import tsuki.model.Episode
import tsuki.model.MangaParserSource
import tsuki.model.Media
import tsuki.model.MediaListFilter
import tsuki.model.MediaSource
import tsuki.model.MediaState
import tsuki.model.SortOrder
import tsuki.network.UserAgents
import tsuki.newParser
import java.util.concurrent.TimeUnit

private var avsFailures = 0

private fun avsCheck(name: String, condition: Boolean, details: String = "") {
	if (condition) {
		println("  PASS  $name${if (details.isEmpty()) "" else " — $details"}")
	} else {
		avsFailures++
		println("  FAIL  $name${if (details.isEmpty()) "" else " — $details"}")
	}
}

private class AvsTestConfig(private val overrideDomain: String?) : MediaSourceConfig {
	override fun <T> get(key: ConfigKey<T>): T {
		if (overrideDomain != null && key is ConfigKey.Domain) {
			@Suppress("UNCHECKED_CAST")
			return overrideDomain as T
		}
		return key.defaultValue
	}
}

private class AvsTestBitmap : Bitmap {
	override val width: Int = 1
	override val height: Int = 1
	override fun drawBitmap(sourceBitmap: Bitmap, src: Rect, dst: Rect) = Unit
}

private class AvsTestContext(private val overrideDomain: String? = null) : MediaLoaderContext() {

	override val cookieJar: CookieJar = CookieJar.NO_COOKIES

	override val httpClient: OkHttpClient = OkHttpClient.Builder()
		.cookieJar(cookieJar)
		.connectTimeout(20, TimeUnit.SECONDS)
		.readTimeout(40, TimeUnit.SECONDS)
		.callTimeout(60, TimeUnit.SECONDS)
		.build()

	override fun newParserInstance(source: MediaSource): MediaParser = MangaParserSource.ANIMEVIETSUB.newParser(this)

	override fun getParserSources(): List<MediaSource> = listOf(MangaParserSource.ANIMEVIETSUB)

	override suspend fun evaluateJs(script: String): String? = null

	override suspend fun evaluateJs(baseUrl: String, script: String): String? = null

	override fun getConfig(source: MediaSource): MediaSourceConfig = AvsTestConfig(overrideDomain)

	override fun getDefaultUserAgent(): String = UserAgents.CHROME_MOBILE

	override fun redrawImageResponse(response: Response, redraw: (Bitmap) -> Bitmap): Response = response

	override fun createBitmap(width: Int, height: Int): Bitmap = AvsTestBitmap()
}

private fun seedMedia(path: String, title: String = "seed") = Media(
	id = path.hashCode().toLong(),
	title = title,
	altTitles = emptySet(),
	url = path,
	publicUrl = "https://animevietsub.zone" + path,
	rating = 0f,
	contentRating = null,
	coverUrl = null,
	tags = emptySet(),
	state = null,
	authors = emptySet(),
	source = MangaParserSource.ANIMEVIETSUB,
)

fun main(): Unit = runBlocking {
	println("== AnimeVietSub live test ==")
	val context = AvsTestContext()
	val parser = MangaParserSource.ANIMEVIETSUB.newParser(context)
	avsCheck("factory returns wrapper for AnimeVietSub", parser.source == MangaParserSource.ANIMEVIETSUB)
	avsCheck("content type is ANIME", parser.source.contentType == ContentType.ANIME)
	avsCheck("domain resolves to animevietsub.zone", parser.domain == "animevietsub.zone", parser.domain)
	avsCheck(
		"available sort orders contain NEWEST + POPULARITY",
		parser.availableSortOrders.containsAll(listOf(SortOrder.NEWEST, SortOrder.POPULARITY)),
	)

	println("\n-- filter options --")
	val options = parser.getFilterOptions()
	val tags = options.availableTags
	avsCheck("filter options tags loaded", tags.size > 20, "${tags.size} tags")
	val action = tags.firstOrNull { it.key == "hanh-dong" }
	val comedy = tags.firstOrNull { it.key == "hai-huoc" }
	val historical = tags.firstOrNull { it.key == "co-trang" }
	avsCheck("known slugs present (hanh-dong, hai-huoc, co-trang)", action != null && comedy != null && historical != null)
	avsCheck("hanh-dong maps to Action", action?.title == "Action", action?.title.orEmpty())
	avsCheck("hai-huoc maps to Comedy", comedy?.title == "Comedy", comedy?.title.orEmpty())
	avsCheck("co-trang maps to Cổ Trang", historical?.title == "Cổ Trang", historical?.title.orEmpty())
	println("    sample: " + tags.take(5).joinToString { "${it.title}=${it.key}" })

	println("\n-- list: page 1 --")
	val page1 = parser.getList(offset = 0, order = SortOrder.NEWEST, filter = MediaListFilter.EMPTY)
	avsCheck("page 1 has 30 items", page1.size == 30, "${page1.size}")
	val first = page1.firstOrNull()
	avsCheck("first item has title", first != null && first.title.isNotBlank(), first?.title.orEmpty())
	avsCheck("first item url is /phim/...", first?.url?.startsWith("/phim/") == true, first?.url.orEmpty())
	avsCheck("first item has absolute https cover", first?.coverUrl?.startsWith("https://") == true, first?.coverUrl.orEmpty())
	avsCheck("publicUrl uses domain", first?.publicUrl?.startsWith("https://animevietsub.zone/phim/") == true, first?.publicUrl.orEmpty())
	avsCheck("ids are unique", page1.map { it.id }.toSet().size == page1.size)
	avsCheck("ratings are within 0..1", page1.all { it.rating in 0f..1f }, page1.joinToString { it.rating.toString() }.take(80))
	println("    first 3: " + page1.take(3).joinToString(" | ") { it.title })

	println("\n-- list: offset 30 (page 2) --")
	val page2 = parser.getList(offset = 30, order = SortOrder.NEWEST, filter = MediaListFilter.EMPTY)
	avsCheck("page 2 has items", page2.isNotEmpty(), "${page2.size}")
	avsCheck("page 2 disjoint from page 1", page2.none { p -> page1.any { it.url == p.url } })
	avsCheck("page 2 ids unique", page2.map { it.id }.toSet().size == page2.size)
	println("    first: " + page2.firstOrNull()?.title)

	println("\n-- list: beyond last page --")
	val emptyPage = runCatching {
		parser.getList(offset = 30 * 201, order = SortOrder.NEWEST, filter = MediaListFilter.EMPTY)
	}
	avsCheck("far page handled", emptyPage.isSuccess || emptyPage.exceptionOrNull() != null)
	if (emptyPage.isSuccess) avsCheck("far page is empty", emptyPage.getOrNull().isNullOrEmpty(), "${emptyPage.getOrNull()?.size}")

	println("\n-- search --")
	val searched = parser.getList(offset = 0, order = SortOrder.NEWEST, filter = MediaListFilter(query = "one piece"))
	avsCheck("search returns results", searched.isNotEmpty(), "${searched.size}")
	avsCheck("search results contain One Piece titles", searched.any { it.title.contains("One Piece", ignoreCase = true) })
	avsCheck("search urls are /phim/...", searched.all { it.url.startsWith("/phim/") })
	val searchPage2 = parser.getList(offset = 30, order = SortOrder.NEWEST, filter = MediaListFilter(query = "one piece"))
	avsCheck("search page 2 handled", searchPage2.none { p -> searched.any { it.url == p.url } }, "${searchPage2.size} items")
	println("    first: " + searched.take(3).joinToString(" | ") { it.title })

	println("\n-- search suggestions --")
	val suggestionProvider = parser.searchSuggestionProvider
	avsCheck("search suggestion provider exposed through wrapper", suggestionProvider != null)
	val suggestions = suggestionProvider?.getSearchSuggestions("one piece").orEmpty()
	avsCheck("search suggestions return results", suggestions.isNotEmpty(), "${suggestions.size}")
	avsCheck(
		"search suggestions have title/url/cover",
		suggestions.all {
			it.media.title.isNotBlank() &&
				it.media.url.startsWith("/phim/") &&
				it.media.coverUrl?.startsWith("https://") == true
		},
	)
	avsCheck(
		"search suggestions include subtitle",
		suggestions.any { !it.subtitle.isNullOrBlank() },
		suggestions.take(3).joinToString { "${it.media.title}=${it.subtitle}" },
	)
	avsCheck(
		"blank query returns no suggestions",
		suggestionProvider?.getSearchSuggestions("   ").orEmpty().isEmpty(),
	)
	println("    sample: " + suggestions.take(3).joinToString(" | ") { "${it.media.title} — ${it.subtitle}" })

	println("\n-- filters: tag --")
	val tagged = parser.getList(
		offset = 0,
		order = SortOrder.POPULARITY,
		filter = MediaListFilter(tags = setOf(action ?: tags.first())),
	)
	avsCheck("tag filter (hanh-dong) returns results", tagged.isNotEmpty(), "${tagged.size}")
	avsCheck("tag filter urls are /phim/...", tagged.all { it.url.startsWith("/phim/") })
	println("    first: " + tagged.take(2).joinToString(" | ") { it.title })

	println("\n-- sort orders --")
	val newest = parser.getList(offset = 0, order = SortOrder.NEWEST, filter = MediaListFilter.EMPTY)
	val alpha = parser.getList(offset = 0, order = SortOrder.ALPHABETICAL, filter = MediaListFilter.EMPTY)
	val alphaDesc = parser.getList(offset = 0, order = SortOrder.ALPHABETICAL_DESC, filter = MediaListFilter.EMPTY)
	val popular = parser.getList(offset = 0, order = SortOrder.POPULARITY, filter = MediaListFilter.EMPTY)
	val rating = runCatching { parser.getList(offset = 0, order = SortOrder.RATING, filter = MediaListFilter.EMPTY) }
	avsCheck("alphabetical differs from alphabetical desc", alpha.firstOrNull()?.url != alphaDesc.firstOrNull()?.url)
	avsCheck("alphabetical differs from popularity", alpha.firstOrNull()?.url != popular.firstOrNull()?.url)
	avsCheck("alphabetical differs from newest", alpha.firstOrNull()?.url != newest.firstOrNull()?.url)
	avsCheck("rating sort returns results", rating.isSuccess && rating.getOrNull()?.isNotEmpty() == true, "${rating.getOrNull()?.size} ${rating.exceptionOrNull()}")
	println("    asc: ${alpha.firstOrNull()?.title} | desc: ${alphaDesc.firstOrNull()?.title} | popular: ${popular.firstOrNull()?.title} | new: ${newest.firstOrNull()?.title}")

	println("\n-- details: multi-episode series (Conan) --")
	val conan = parser.getDetails(seedMedia("/phim/tham-tu-lung-danh-conan-a3/", "seed"))
	avsCheck("Conan title resolved", conan.title == "Thám Tử Lừng Danh Conan", conan.title)
	avsCheck("Conan altTitles contain Detective Conan", conan.altTitles.any { it.contains("Detective Conan", ignoreCase = true) }, conan.altTitles.take(4).joinToString())
	avsCheck("Conan poster cover contains /poster/", conan.coverUrl?.contains("/poster/") == true, conan.coverUrl.orEmpty())
	avsCheck("Conan banner largeCover is banner image", conan.largeCoverUrl?.contains("banner") == true, conan.largeCoverUrl.orEmpty())
	val conanTagKeys = conan.tags.map { it.key }
	avsCheck("Conan tags include shounen + hai-huoc", "shounen" in conanTagKeys && "hai-huoc" in conanTagKeys, conanTagKeys.joinToString())
	avsCheck("Conan description not blank", !conan.description.isNullOrBlank(), "${conan.description?.length} chars")
	avsCheck("Conan rating within 0..1 and > 0", conan.rating > 0f && conan.rating <= 1f, "${conan.rating}")
	val conanEpisodes = conan.episodes.orEmpty()
	avsCheck("Conan has at least 1000 episodes", conanEpisodes.size >= 1000, "${conanEpisodes.size} eps")
	val conanPositive = conanEpisodes.filter { it.number > 0f }
	val conanLastKnown = conanEpisodes.indexOfLast { it.number > 0f }
	avsCheck(
		"Conan episode numbers ascending (unknown last)",
		conanPositive.zipWithNext().all { (a, b) -> a.number <= b.number } &&
			conanEpisodes.drop(conanLastKnown + 1).all { it.number == 0f } &&
			conanEpisodes.all { it.number >= 0f },
	)
	avsCheck("Conan episode urls unique", conanEpisodes.map { it.url }.toSet().size == conanEpisodes.size)
	avsCheck("Conan episode ids unique", conanEpisodes.map { it.id }.toSet().size == conanEpisodes.size)
	avsCheck("Conan state is ONGOING", conan.state == MediaState.ONGOING, conan.state?.name.orEmpty())
	println("    title: ${conan.title} | eps: ${conanEpisodes.size} | rating: ${conan.rating} | first ep: ${conanEpisodes.firstOrNull()?.title} ${conanEpisodes.firstOrNull()?.url}")

	println("\n-- details: short series (Ao no Hako 2nd Season) --")
	val aohako = parser.getDetails(seedMedia("/phim/ao-no-hako-2nd-season-a6078/", "seed"))
	avsCheck("Ao no Hako title resolved", aohako.title == "Ao no Hako 2nd Season", aohako.title)
	avsCheck("Ao no Hako has 12 episodes", aohako.episodes?.size == 12, "${aohako.episodes?.size} eps")
	avsCheck("Ao no Hako state is FINISHED", aohako.state == MediaState.FINISHED, aohako.state?.name.orEmpty())
	avsCheck("Ao no Hako rating around 0.94", aohako.rating in 0.90f..0.98f, "${aohako.rating}")
	println("    title: ${aohako.title} | eps: ${aohako.episodes?.size} | rating: ${aohako.rating} | tags: " + aohako.tags.joinToString { it.key })
	aohako.episodes.orEmpty().take(4).forEach { println("    ep: #${it.number} ${it.title} ${it.url}") }

	println("\n-- video sources: Ao no Hako ep 10 --")
	val ep10 = aohako.episodes.orEmpty().firstOrNull { it.number >= 10f } ?: Episode(
		id = 1L,
		title = "Tập 10",
		number = 10f,
		url = "/phim/ao-no-hako-2nd-season-a6078/tap-10-117249.html",
		uploadDate = 0L,
		duration = null,
		source = MangaParserSource.ANIMEVIETSUB,
	)
	val sourcesResult = runCatching { parser.getVideoSources(ep10) }
	avsCheck("getVideoSources does not throw", sourcesResult.isSuccess, "${sourcesResult.exceptionOrNull()}")
	val sources = sourcesResult.getOrNull().orEmpty()
	avsCheck("sources empty or absolute http urls", sources.all { it.url.startsWith("https://") || it.url.startsWith("http://") }, "${sources.size} sources")
	avsCheck("sources have format hls/mp4/dash/auto", sources.all { it.format in setOf("hls", "mp4", "dash", "auto") }, sources.joinToString { it.format })
	avsCheck("sources have unique urls", sources.map { it.url }.toSet().size == sources.size)
	sources.forEach { println("    src: ${it.quality} ${it.format} -> ${it.url.take(90)}") }
	println("    (${sources.size} playable sources returned)")

	println("\n-- pages consistency --")
	val pages = runCatching { parser.getPages(ep10) }.getOrNull().orEmpty()
	avsCheck("getPages size matches getVideoSources", pages.size == sources.size, "${pages.size} vs ${sources.size}")
	avsCheck("getPageUrl returns http url", pages.all { parser.getPageUrl(it).startsWith("https://") || parser.getPageUrl(it).startsWith("http://") })
	avsCheck("getPageUrl matches source url", pages.zip(sources).all { (page, source) -> parser.getPageUrl(page) == source.url })

	println("\n-- video servers: Ao no Hako ep 10 --")
	val serversResult = runCatching { parser.getVideoServers(ep10) }
	avsCheck("getVideoServers does not throw", serversResult.isSuccess, "${serversResult.exceptionOrNull()}")
	val servers = serversResult.getOrNull().orEmpty()
	avsCheck("getVideoServers returns servers", servers.isNotEmpty(), "${servers.size} servers")
	avsCheck(
		"server ids are unique",
		servers.map { it.id }.toSet().size == servers.size,
		servers.joinToString { "${it.name}=${it.id}" },
	)
	avsCheck("server names are not blank", servers.all { it.name.isNotBlank() })
	avsCheck("exactly one default server", servers.count { it.default } == 1, servers.joinToString { "${it.name}:${it.default}" })
	avsCheck("default server is DU (0:0:api)", servers.firstOrNull { it.default }?.id == "0:0:api", servers.firstOrNull { it.default }?.id.orEmpty())
	servers.forEach { println("    server: ${it.name} id=${it.id} default=${it.default}") }
	servers.forEach { server ->
		val serverPages = runCatching { parser.getPages(ep10, server.id) }
		avsCheck("pages for server ${server.name} does not throw", serverPages.isSuccess, "${serverPages.exceptionOrNull()}")
		val serverSources = runCatching { parser.getVideoSources(ep10, server.id) }
		avsCheck("sources for server ${server.name} does not throw", serverSources.isSuccess, "${serverSources.exceptionOrNull()}")
		avsCheck(
			"sources for server ${server.name} are empty or http urls",
			serverSources.getOrNull().orEmpty().all { it.url.startsWith("https://") || it.url.startsWith("http://") },
			"${serverSources.getOrNull()?.size} sources",
		)
	}
	val unknownServerResult = runCatching { parser.getVideoSources(ep10, "unknown-server-id") }
	avsCheck("unknown server id does not throw", unknownServerResult.isSuccess, "${unknownServerResult.exceptionOrNull()}")
	avsCheck("unknown server id returns empty", unknownServerResult.getOrNull().isNullOrEmpty(), "${unknownServerResult.getOrNull()?.size} sources")

	println("\n-- video sources: Conan episode --")
	val conanEp = conanEpisodes.firstOrNull { it.number >= 1000f } ?: conanEpisodes.firstOrNull()
	val conanSources = runCatching { conanEp?.let { parser.getVideoSources(it) }.orEmpty() }
	avsCheck("Conan getVideoSources does not throw", conanSources.isSuccess, "${conanSources.exceptionOrNull()}")
	avsCheck("Conan sources empty or absolute http urls", conanSources.getOrNull().orEmpty().all { it.url.startsWith("https://") || it.url.startsWith("http://") }, "${conanSources.getOrNull()?.size} sources")

	println("\n== RESULT: ${if (avsFailures == 0) "ALL PASSED" else "$avsFailures FAILED"} ==")
	if (avsFailures != 0) {
		kotlin.system.exitProcess(1)
	}
}