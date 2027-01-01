package tsuki.site.en

import kotlinx.coroutines.runBlocking
import okhttp3.CookieJar
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import tsuki.MediaLoaderContext
import tsuki.MediaParser
import tsuki.bitmap.Bitmap
import tsuki.bitmap.Rect
import tsuki.config.ConfigKey
import tsuki.config.MediaSourceConfig
import tsuki.model.ContentRating
import tsuki.model.ContentType
import tsuki.model.MangaParserSource
import tsuki.model.MediaListFilter
import tsuki.model.MediaSource
import tsuki.model.SortOrder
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

private class XVideosTestConfig(private val overrideDomain: String?) : MediaSourceConfig {
	override fun <T> get(key: ConfigKey<T>): T {
		if (overrideDomain != null && key is ConfigKey.Domain) {
			@Suppress("UNCHECKED_CAST")
			return overrideDomain as T
		}
		return key.defaultValue
	}
}

private class XVideosTestBitmap : Bitmap {
	override val width: Int = 1
	override val height: Int = 1
	override fun drawBitmap(sourceBitmap: Bitmap, src: Rect, dst: Rect) = Unit
}

private class XVideosTestContext(private val overrideDomain: String? = null) : MediaLoaderContext() {

	override val cookieJar: CookieJar = CookieJar.NO_COOKIES

	override val httpClient: OkHttpClient = OkHttpClient.Builder()
		.cookieJar(cookieJar)
		.connectTimeout(20, TimeUnit.SECONDS)
		.readTimeout(40, TimeUnit.SECONDS)
		.callTimeout(60, TimeUnit.SECONDS)
		.followRedirects(true)
		.build()

	override fun newParserInstance(source: MediaSource): MediaParser = MangaParserSource.XVIDEOS.newParser(this)

	override fun getParserSources(): List<MediaSource> = listOf(MangaParserSource.XVIDEOS)

	override suspend fun evaluateJs(script: String): String? = null

	override suspend fun evaluateJs(baseUrl: String, script: String): String? = null

	override fun getConfig(source: MediaSource): MediaSourceConfig = XVideosTestConfig(overrideDomain)

	override fun getDefaultUserAgent(): String = UserAgents.CHROME_MOBILE

	override fun redrawImageResponse(response: Response, redraw: (Bitmap) -> Bitmap): Response = response

	override fun createBitmap(width: Int, height: Int): Bitmap = XVideosTestBitmap()
}

fun main(): Unit = runBlocking {
	println("== XVideos live test ==")
	val context = XVideosTestContext()
	val parser = MangaParserSource.XVIDEOS.newParser(context)
	check("factory returns wrapper for XVideos", parser.source == MangaParserSource.XVIDEOS)
	check("content type is ADULT_MOVIE", parser.source.contentType == ContentType.ADULT_MOVIE)
	check("locale is English", parser.source.locale == "en", parser.source.locale)
	check("domain is www.xvideos.com", parser.domain == "www.xvideos.com", parser.domain)
	check(
		"sort orders contain NEWEST + POPULARITY + RELEVANCE",
		parser.availableSortOrders.containsAll(listOf(SortOrder.NEWEST, SortOrder.POPULARITY, SortOrder.RELEVANCE)),
		parser.availableSortOrders.joinToString(),
	)

	println("\n-- filter options --")
	val options = parser.getFilterOptions()
	val tags = options.availableTags
	check("filter options tags loaded", tags.size >= 20, "${tags.size} tags")
	val category = tags.firstOrNull { it.key.startsWith("cat:") }
	check("category options present", category != null, category?.key.orEmpty())
	println("    sample: " + tags.take(5).joinToString { "${it.title}=${it.key}" })

	println("\n-- list: page 1 --")
	val page1 = parser.getList(offset = 0, order = SortOrder.NEWEST, filter = MediaListFilter.EMPTY)
	check("page 1 has 20-27 items", page1.size in 20..27, "${page1.size}")
	val first = page1.firstOrNull()
	check("first item has title", first != null && first.title.isNotBlank(), first?.title.orEmpty())
	check("first item url is /video...", first?.url?.startsWith("/video") == true, first?.url.orEmpty())
	check("first item has absolute cover", first?.coverUrl?.startsWith("https://") == true, first?.coverUrl.orEmpty())
	check(
		"publicUrl uses domain",
		first?.publicUrl?.startsWith("https://www.xvideos.com/video") == true,
		first?.publicUrl.orEmpty(),
	)
	check("content rating ADULT", first?.contentRating == ContentRating.ADULT)
	check("ids are unique", page1.map { it.id }.toSet().size == page1.size)
	println("    first 3: " + page1.take(3).joinToString(" | ") { it.title })

	println("\n-- list: page 2 --")
	val page2 = parser.getList(offset = 27, order = SortOrder.NEWEST, filter = MediaListFilter.EMPTY)
	check("page 2 has items", page2.isNotEmpty(), "${page2.size}")
	check("page 2 disjoint from page 1", page2.none { p -> page1.any { it.url == p.url } })
	println("    first: " + page2.firstOrNull()?.title)

	println("\n-- search --")
	val searched = parser.getList(offset = 0, order = SortOrder.NEWEST, filter = MediaListFilter(query = "test"))
	check("search returns results", searched.isNotEmpty(), "${searched.size}")
	check("search results are video urls", searched.all { it.url.startsWith("/video") })

	println("\n-- filters: tag / category / author --")
	val fromDetails = first?.let { runCatching { parser.getDetails(it) }.getOrNull() }
	val tag = fromDetails?.tags?.firstOrNull { !it.key.startsWith("cat:") }
	if (tag != null) {
		val tagged = parser.getList(offset = 0, order = SortOrder.NEWEST, filter = MediaListFilter(tags = setOf(tag)))
		check("tag filter returns results", tagged.isNotEmpty(), "${tag.key}: ${tagged.size}")
	}
	val categorized = category?.let {
		parser.getList(offset = 0, order = SortOrder.NEWEST, filter = MediaListFilter(tags = setOf(it)))
	}.orEmpty()
	check("category filter returns results", categorized.isNotEmpty(), "${categorized.size}")

	println("\n-- details + video sources --")
	val seed = first ?: error("No list item found")
	val details = parser.getDetails(seed)
	check("details title resolved", details.title.isNotBlank(), details.title)
	check("details has exactly 1 episode", details.episodes?.size == 1, "${details.episodes?.size}")
	check("details tags loaded", details.tags.isNotEmpty(), "${details.tags.size}: " + details.tags.take(8).joinToString { it.key })
	check("details authors loaded", details.authors.isNotEmpty(), details.authors.joinToString())
	check("details cover loaded", !details.coverUrl.isNullOrBlank())
	val episode = details.episodes?.firstOrNull()
	check("episode url is /video...", episode?.url?.startsWith("/video") == true, episode?.url.orEmpty())
	check("episode duration parsed", (episode?.duration ?: 0) > 0, "${episode?.duration}s")
	check("episode upload date parsed", (episode?.uploadDate ?: 0) > 0, "${episode?.uploadDate}")
	println("    title: ${details.title}")
	println("    authors: ${details.authors.joinToString()}")

	if (!episode?.url.isNullOrBlank()) {
		val sources = parser.getVideoSources(episode!!)
		check("video sources not empty", sources.isNotEmpty(), "${sources.size}")
		check("sources are absolute urls", sources.all { it.url.startsWith("https://") })
		check("sources use mp4 or hls format", sources.all { it.format == "mp4" || it.format == "hls" })
		check("sources have thumbnail", sources.all { !it.thumbnail.isNullOrBlank() })
		check("no duplicate urls", sources.map { it.url }.toSet().size == sources.size)
		sources.forEach { println("    src: ${it.quality} ${it.format} -> ${it.url.take(90)}...") }
		val playable = sources.firstOrNull { it.format == "mp4" } ?: sources.firstOrNull()
		if (playable != null) {
			val direct = parser.getVideoUrl(playable)
			check("getVideoUrl returns http url", direct.startsWith("https://"), direct.take(90))
			val request = Request.Builder()
				.url(direct)
				.header("User-Agent", UserAgents.CHROME_MOBILE)
				.header("Range", "bytes=0-1023")
				.build()
			runCatching {
				context.httpClient.newCall(request).execute().use { res ->
					val bytes = res.body.bytes()
					check(
						"stream responds with video bytes",
						res.code in setOf(200, 206) && bytes.isNotEmpty(),
						"code=${res.code} len=${bytes.size} type=${res.header("content-type")}",
					)
				}
			}.onFailure { check("stream responds with video bytes", false, it.toString()) }
		}
		val pages = parser.getPages(episode)
		check("getPages returns playable pages", pages.isNotEmpty(), "${pages.size}")
		check(
			"getPageUrl returns http url",
			pages.firstOrNull()?.let { parser.getPageUrl(it) }?.startsWith("https://") == true,
		)
	}

	println("\n== RESULT: ${if (failures == 0) "ALL PASSED" else "$failures FAILED"} ==")
	if (failures != 0) {
		kotlin.system.exitProcess(1)
	}
}
