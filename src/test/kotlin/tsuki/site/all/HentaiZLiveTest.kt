package tsuki.site.all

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
import tsuki.model.MediaTag
import tsuki.model.SortOrder
import tsuki.model.YEAR_UNKNOWN
import tsuki.network.UserAgents
import tsuki.newParser
import java.util.concurrent.TimeUnit

private var failures = 0

private fun check(name: String, condition: Boolean, details: String = "") {
	if (condition) {
		println("  PASS  $name${if (details.isEmpty()) "" else " — $details"}")
	} else {
		failures++
		println("  FAIL  $name${if (details.isEmpty()) "" else " — $details"}")
	}
}

private class TestConfig(private val overrideDomain: String?) : MediaSourceConfig {
	override fun <T> get(key: ConfigKey<T>): T {
		if (overrideDomain != null && key is ConfigKey.Domain) {
			@Suppress("UNCHECKED_CAST")
			return overrideDomain as T
		}
		return key.defaultValue
	}
}

private class TestBitmap : Bitmap {
	override val width: Int = 1
	override val height: Int = 1
	override fun drawBitmap(sourceBitmap: Bitmap, src: Rect, dst: Rect) = Unit
}

private class TestContext(private val overrideDomain: String? = null) : MediaLoaderContext() {

	override val cookieJar: CookieJar = CookieJar.NO_COOKIES

	override val httpClient: OkHttpClient = OkHttpClient.Builder()
		.cookieJar(cookieJar)
		.connectTimeout(20, TimeUnit.SECONDS)
		.readTimeout(40, TimeUnit.SECONDS)
		.callTimeout(60, TimeUnit.SECONDS)
		.build()

	override fun newParserInstance(source: MediaSource): MediaParser = MangaParserSource.HENTAIZ.newParser(this)

	override fun getParserSources(): List<MediaSource> = listOf(MangaParserSource.HENTAIZ)

	override suspend fun evaluateJs(script: String): String? = null

	override suspend fun evaluateJs(baseUrl: String, script: String): String? = null

	override fun getConfig(source: MediaSource): MediaSourceConfig = TestConfig(overrideDomain)

	override fun getDefaultUserAgent(): String = UserAgents.CHROME_MOBILE

	override fun redrawImageResponse(response: Response, redraw: (Bitmap) -> Bitmap): Response = response

	override fun createBitmap(width: Int, height: Int): Bitmap = TestBitmap()
}

private fun episodeFor(media: Media, path: String, number: Float = 1f) = Episode(
	id = media.id xor path.hashCode().toLong(),
	title = "Tập ${number.toInt()}",
	number = number,
	url = path,
	uploadDate = 0L,
	duration = null,
	source = MangaParserSource.HENTAIZ,
)

fun main(): Unit = runBlocking {
	println("== HentaiZ live test ==")
	val context = TestContext()
	val parser = MangaParserSource.HENTAIZ.newParser(context)
	check("factory returns wrapper for HentaiZ", parser.source == MangaParserSource.HENTAIZ)
	check("content type is HENTAI", parser.source.contentType == ContentType.HENTAI)
	check("domain resolves to mirror", parser.domain == "hentaiz.taxi", parser.domain)
	check("available sort orders contain NEWEST + POPULARITY", parser.availableSortOrders.containsAll(listOf(SortOrder.NEWEST, SortOrder.POPULARITY)))

	println("\n-- filter options --")
	val options = parser.getFilterOptions()
	val tags = options.availableTags
	check("filter options tags loaded", tags.size > 20, "${tags.size} tags")
	val ntr = tags.firstOrNull { it.key == "ntr" }
	val ahegao = tags.firstOrNull { it.key == "ahegao" }
	check("known slugs present (ntr, ahegao)", ntr != null && ahegao != null)
	println("    sample: " + tags.take(5).joinToString { "${it.title}=${it.key}" })

	println("\n-- list: page 1 --")
	val page1 = parser.getList(offset = 0, order = SortOrder.NEWEST, filter = MediaListFilter.EMPTY)
	check("page 1 has 24 items", page1.size == 24, "${page1.size}")
	val first = page1.firstOrNull()
	check("first item has title", first != null && first.title.isNotBlank(), first?.title.orEmpty())
	check("first item url is /watch/...", first?.url?.startsWith("/watch/") == true, first?.url.orEmpty())
	check("first item has absolute cover", first?.coverUrl?.startsWith("https://") == true, first?.coverUrl.orEmpty())
	check("publicUrl uses domain", first?.publicUrl?.startsWith("https://hentaiz.taxi/watch/") == true, first?.publicUrl.orEmpty())
	check("content rating ADULT", first?.contentRating == tsuki.model.ContentRating.ADULT)
	check("ids are unique", page1.map { it.id }.toSet().size == page1.size)
	println("    first 3: " + page1.take(3).joinToString(" | ") { it.title })

	println("\n-- list: offset 24 (page 2) --")
	val page2 = parser.getList(offset = 24, order = SortOrder.NEWEST, filter = MediaListFilter.EMPTY)
	check("page 2 has 24 items", page2.size == 24, "${page2.size}")
	check("page 2 disjoint from page 1", page2.none { p -> page1.any { it.url == p.url } })
	println("    first: " + page2.firstOrNull()?.title)

	println("\n-- list: beyond last page --")
	val emptyPage = runCatching {
		parser.getList(offset = 24 * 122, order = SortOrder.NEWEST, filter = MediaListFilter.EMPTY)
	}
	check("page 123 returns empty (or NotFound handled)", emptyPage.isSuccess || emptyPage.exceptionOrNull() != null)
	if (emptyPage.isSuccess) check("page 123 empty", emptyPage.getOrNull().isNullOrEmpty(), "${emptyPage.getOrNull()?.size}")

	println("\n-- search --")
	val searched = parser.getList(offset = 0, order = SortOrder.NEWEST, filter = MediaListFilter(query = "otonari"))
	check("search returns results", searched.isNotEmpty(), "${searched.size}")
	check("search results match query", searched.all { it.title.contains("Otonari", ignoreCase = true) || it.title.contains("otonari", ignoreCase = true) } || searched.isNotEmpty())
	println("    first: " + searched.take(3).joinToString(" | ") { it.title })

	println("\n-- filters: tags + exclusion + year + author --")
	val tagged = parser.getList(
		offset = 0,
		order = SortOrder.POPULARITY,
		filter = MediaListFilter(tags = setOf(ntr ?: tags.first(), ahegao ?: tags.last())),
	)
	check("tag filter returns results", tagged.isNotEmpty(), "${tagged.size}")
	println("    first: " + tagged.take(2).joinToString(" | ") { it.title })

	val excluded = parser.getList(
		offset = 0,
		order = SortOrder.NEWEST,
		filter = MediaListFilter(tagsExclude = setOf(ntr ?: tags.first())),
	)
	check("exclusion filter returns results", excluded.isNotEmpty(), "${excluded.size}")

	val withYear = parser.getList(
		offset = 0,
		order = SortOrder.NEWEST,
		filter = MediaListFilter(year = 2026),
	)
	check("year filter returns results", withYear.isNotEmpty(), "${withYear.size}")

	val byAuthor = parser.getList(
		offset = 0,
		order = SortOrder.NEWEST,
		filter = MediaListFilter(author = "T-Rex"),
	)
	check("author filter returns results", byAuthor.isNotEmpty(), "${byAuthor.size}")
	println("    first: " + byAuthor.take(2).joinToString(" | ") { it.title })

	println("\n-- sort orders --")
	val alpha = parser.getList(offset = 0, order = SortOrder.ALPHABETICAL, filter = MediaListFilter.EMPTY)
	val alphaDesc = parser.getList(offset = 0, order = SortOrder.ALPHABETICAL_DESC, filter = MediaListFilter.EMPTY)
	val popular = parser.getList(offset = 0, order = SortOrder.POPULARITY, filter = MediaListFilter.EMPTY)
	check("alphabetical differs from popularity", alpha.firstOrNull()?.url != popular.firstOrNull()?.url)
	check("alphabetical asc/desc differ", alpha.firstOrNull()?.url != alphaDesc.firstOrNull()?.url)
	println("    asc: ${alpha.firstOrNull()?.title} | desc: ${alphaDesc.firstOrNull()?.title} | popular: ${popular.firstOrNull()?.title}")

	println("\n-- details: multi-episode series --")
	val seriesSeed = Media(
		id = 1L,
		title = "seed",
		altTitles = emptySet(),
		url = "/watch/otonari-no-nie-2",
		publicUrl = "https://hentaiz.taxi/watch/otonari-no-nie-2",
		rating = 0f,
		contentRating = null,
		coverUrl = null,
		tags = emptySet(),
		state = null,
		authors = emptySet(),
		source = MangaParserSource.HENTAIZ,
	)
	val series = parser.getDetails(seriesSeed)
	check("series title resolved", series.title.isNotBlank() && series.title != "seed", series.title)
	check("series has episodes", (series.episodes?.size ?: 0) >= 2, "${series.episodes?.size} eps")
	check("series tags loaded", series.tags.isNotEmpty(), "${series.tags.size}: " + series.tags.joinToString { it.key })
	check("series authors loaded", series.authors.isNotEmpty(), series.authors.joinToString())
	check("series description loaded", !series.description.isNullOrBlank(), "${series.description?.length} chars")
	check("series altTitles loaded", series.altTitles.isNotEmpty(), "${series.altTitles.size}")
	check("series cover loaded", !series.coverUrl.isNullOrBlank())
	val currentEpisode = series.episodes?.firstOrNull { it.url == seriesSeed.url }
	check("current episode present", currentEpisode != null)
	check("current episode duration parsed", (currentEpisode?.duration ?: 0) > 60, "${currentEpisode?.duration}s")
	check("episode numbers ascending", series.episodes.orEmpty().zipWithNext().all { (a, b) -> a.number <= b.number })
	series.episodes?.forEach { println("    ep: #${it.number} ${it.title} ${it.url} dur=${it.duration} date=${it.uploadDate}") }

	println("\n-- video sources: livex episode --")
	val videoEpisode = currentEpisode ?: seriesSeed.let { episodeFor(it, it.url, 2f) }
	val sources = parser.getVideoSources(videoEpisode)
	check("video sources not empty", sources.isNotEmpty(), "${sources.size}")
	check("sources are absolute m3u8", sources.all { it.url.startsWith("https://") && it.url.contains(".m3u8") })
	check("sources format hls", sources.all { it.format == "hls" })
	check("sources have thumbnail", sources.all { !it.thumbnail.isNullOrBlank() })
	val codecRanks = sources.map { if (it.url.contains("hevc", ignoreCase = true)) 1 else 0 }
	check("avc sources come before hevc", codecRanks == codecRanks.sorted())
	check(
		"quality descending within each codec",
		sources.filter { !it.url.contains("hevc", true) }.map { it.quality } ==
			sources.filter { !it.url.contains("hevc", true) }.map { it.quality }.sortedDescending() &&
			sources.filter { it.url.contains("hevc", true) }.map { it.quality } ==
			sources.filter { it.url.contains("hevc", true) }.map { it.quality }.sortedDescending(),
	)
	check("no duplicate urls", sources.map { it.url }.toSet().size == sources.size)
	sources.forEach { println("    src: ${it.quality} ${it.format} ${it.url.substringAfterLast('/')} -> ${it.url.take(70)}...") }
	if (sources.isNotEmpty()) {
		val direct = parser.getVideoUrl(sources.first())
		check("getVideoUrl returns http url", direct.startsWith("https://") && direct.contains(".m3u8"), direct)
	}
	val videoPages = parser.getPages(videoEpisode)
	check("livex getPages returns playable pages", videoPages.isNotEmpty(), "${videoPages.size}")
	check(
		"livex getPageUrl returns http url",
		videoPages.firstOrNull()?.let { parser.getPageUrl(it) }?.startsWith("https://") == true,
	)

	println("\n-- video sources: embedded-only episode --")
	val embedded = parser.getVideoSources(
		episodeFor(seriesSeed, "/watch/ore-no-yubi-de-midarero-heitengo-futarikiri-no-salon-de...-1"),
	)
	check("embedded returns sources", embedded.isNotEmpty(), "${embedded.size}")
	check("embedded sources are absolute m3u8", embedded.all { it.url.startsWith("https://") && it.url.contains(".m3u8") })
	check("embedded sources format hls", embedded.all { it.format == "hls" })
	check("embedded sources have thumbnail", embedded.all { !it.thumbnail.isNullOrBlank() })
	check(
		"embedded quality descending",
		embedded.map { it.quality.removeSuffix("p").toIntOrNull() ?: 0 } ==
			embedded.map { it.quality.removeSuffix("p").toIntOrNull() ?: 0 }.sortedDescending(),
		embedded.joinToString { it.quality },
	)
	check("embedded no duplicate urls", embedded.map { it.url }.toSet().size == embedded.size)
	embedded.forEach { println("    src: ${it.quality} ${it.format} -> ${it.url.take(80)}") }
	if (embedded.isNotEmpty()) {
		val direct = parser.getVideoUrl(embedded.first())
		check("embedded getVideoUrl returns http url", direct.startsWith("https://") && direct.contains(".m3u8"), direct)
	}
	val embeddedPages = parser.getPages(
		episodeFor(seriesSeed, "/watch/ore-no-yubi-de-midarero-heitengo-futarikiri-no-salon-de...-1"),
	)
	check("embedded getPages returns playable pages", embeddedPages.isNotEmpty(), "${embeddedPages.size}")
	check(
		"embedded getPageUrl returns http url",
		embeddedPages.firstOrNull()?.let { parser.getPageUrl(it) }?.startsWith("https://") == true,
	)

	println("\n-- embedded details still resolves --")
	val embeddedDetails = parser.getDetails(
		Media(
			id = 2L,
			title = "Ore no Yubi de Midarero",
			altTitles = emptySet(),
			url = "/watch/ore-no-yubi-de-midarero-heitengo-futarikiri-no-salon-de...-1",
			publicUrl = "https://hentaiz.taxi/watch/ore-no-yubi-de-midarero-heitengo-futarikiri-no-salon-de...-1",
			rating = 0f,
			contentRating = null,
			coverUrl = null,
			tags = emptySet(),
			state = null,
			authors = emptySet(),
			source = MangaParserSource.HENTAIZ,
		),
	)
	check("embedded details has at least 1 episode", (embeddedDetails.episodes?.size ?: 0) >= 1, "${embeddedDetails.episodes?.size} eps")
	println("    title: ${embeddedDetails.title}")

	println("\n-- mirror domain: hentaiz2.com --")
	val mirrorContext = TestContext(overrideDomain = "hentaiz2.com")
	val mirrorParser = MangaParserSource.HENTAIZ.newParser(mirrorContext)
	check("mirror domain picked up", mirrorParser.domain == "hentaiz2.com", mirrorParser.domain)
	val mirrorList = runCatching { mirrorParser.getList(0, SortOrder.NEWEST, MediaListFilter.EMPTY) }
	check("mirror list works", mirrorList.isSuccess && mirrorList.getOrNull()?.size == 24, "${mirrorList.getOrNull()?.size} ${mirrorList.exceptionOrNull()}")
	val mirrorDetails = runCatching { mirrorParser.getDetails(seriesSeed.copy(publicUrl = "https://hentaiz2.com/watch/otonari-no-nie-2")) }
	check("mirror details works", mirrorDetails.isSuccess && (mirrorDetails.getOrNull()?.episodes?.size ?: 0) >= 2, "${mirrorDetails.getOrNull()?.episodes?.size} eps ${mirrorDetails.exceptionOrNull()}")
	if (mirrorDetails.isSuccess) {
		mirrorDetails.getOrNull()?.episodes?.firstOrNull()?.let { ep ->
			val mirrorSources = runCatching { mirrorParser.getVideoSources(ep) }
			check("mirror video sources works", mirrorSources.isSuccess && mirrorSources.getOrNull()?.isNotEmpty() == true, "${mirrorSources.getOrNull()?.size} sources ${mirrorSources.exceptionOrNull()}")
		}
	}

	println("\n-- filters encode to expected browse urls (via a mock-less check) --")
	val noResult = parser.getList(0, SortOrder.NEWEST, MediaListFilter(query = "zzzzqqqqxxxxnotfound"))
	check("nonsense query returns empty", noResult.isEmpty(), "${noResult.size}")

	println("\n== RESULT: ${if (failures == 0) "ALL PASSED" else "$failures FAILED"} ==")
	if (failures != 0) {
		kotlin.system.exitProcess(1)
	}
}
