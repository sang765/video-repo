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
		.followRedirects(true)
		.build()

	override fun newParserInstance(source: MediaSource): MediaParser = MangaParserSource.RULE34VIDEOS.newParser(this)

	override fun getParserSources(): List<MediaSource> = listOf(MangaParserSource.RULE34VIDEOS)

	override suspend fun evaluateJs(script: String): String? = null

	override suspend fun evaluateJs(baseUrl: String, script: String): String? = null

	override fun getConfig(source: MediaSource): MediaSourceConfig = TestConfig(overrideDomain)

	override fun getDefaultUserAgent(): String = UserAgents.CHROME_MOBILE

	override fun redrawImageResponse(response: Response, redraw: (Bitmap) -> Bitmap): Response = response

	override fun createBitmap(width: Int, height: Int): Bitmap = TestBitmap()
}

fun main(): Unit = runBlocking {
	println("== Rule34Videos live test ==")
	val context = TestContext()
	val parser = MangaParserSource.RULE34VIDEOS.newParser(context)
	check("factory returns wrapper for Rule34Videos", parser.source == MangaParserSource.RULE34VIDEOS)
	check("content type is HENTAI", parser.source.contentType == ContentType.HENTAI)
	check("locale is English", parser.source.locale == "en", parser.source.locale)
	check("domain is rule34video.com", parser.domain == "rule34video.com", parser.domain)
	check(
		"sort orders contain NEWEST + POPULARITY + RATING",
		parser.availableSortOrders.containsAll(listOf(SortOrder.NEWEST, SortOrder.POPULARITY, SortOrder.RATING)),
		parser.availableSortOrders.joinToString(),
	)

	println("\n-- filter options --")
	val options = parser.getFilterOptions()
	val tags = options.availableTags
	check("filter options tags loaded", tags.size >= 20, "${tags.size} tags")
	val sound = tags.firstOrNull { it.key == "sound" }
	val category = tags.firstOrNull { it.key.startsWith("cat:") }
	check("known tag 'sound' present", sound != null)
	check("category options present", category != null, category?.key.orEmpty())
	println("    sample: " + tags.take(5).joinToString { "${it.title}=${it.key}" })

	println("\n-- list: page 1 --")
	val page1 = parser.getList(offset = 0, order = SortOrder.NEWEST, filter = MediaListFilter.EMPTY)
	check("page 1 has 20-24 items", page1.size in 20..24, "${page1.size}")
	val first = page1.firstOrNull()
	check("first item has title", first != null && first.title.isNotBlank(), first?.title.orEmpty())
	check("first item url is /video/...", first?.url?.startsWith("/video/") == true, first?.url.orEmpty())
	check("first item has absolute cover", first?.coverUrl?.startsWith("https://") == true, first?.coverUrl.orEmpty())
	check("publicUrl uses domain", first?.publicUrl?.startsWith("https://rule34video.com/video/") == true, first?.publicUrl.orEmpty())
	check("content rating ADULT", first?.contentRating == ContentRating.ADULT)
	check("ids are unique", page1.map { it.id }.toSet().size == page1.size)
	println("    first 3: " + page1.take(3).joinToString(" | ") { it.title })

	println("\n-- list: offset 24 (page 2) --")
	val page2 = parser.getList(offset = 24, order = SortOrder.NEWEST, filter = MediaListFilter.EMPTY)
	check("page 2 has 20-24 items", page2.size in 20..24, "${page2.size}")
	check("page 2 disjoint from page 1", page2.none { p -> page1.any { it.url == p.url } })
	println("    first: " + page2.firstOrNull()?.title)

	println("\n-- list: sort orders --")
	val popular = parser.getList(offset = 0, order = SortOrder.POPULARITY, filter = MediaListFilter.EMPTY)
	val rated = parser.getList(offset = 0, order = SortOrder.RATING, filter = MediaListFilter.EMPTY)
	check("popular list has items", popular.isNotEmpty(), "${popular.size}")
	check("rated list has items", rated.isNotEmpty(), "${rated.size}")
	println("    popular: ${popular.firstOrNull()?.title} | rated: ${rated.firstOrNull()?.title}")

	println("\n-- search --")
	val searched = parser.getList(offset = 0, order = SortOrder.NEWEST, filter = MediaListFilter(query = "test"))
	check("search returns results", searched.isNotEmpty(), "${searched.size}")
	check("search results are video urls", searched.all { it.url.startsWith("/video/") })
	println("    first: " + searched.take(3).joinToString(" | ") { it.title })

	println("\n-- filters: tag / category / author --")
	val tagged = parser.getList(
		offset = 0,
		order = SortOrder.POPULARITY,
		filter = MediaListFilter(tags = setOf(sound ?: tags.first())),
	)
	check("tag filter returns results", tagged.isNotEmpty(), "${tagged.size}")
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
	check("details cover loaded", !details.coverUrl.isNullOrBlank())
	val episode = details.episodes?.firstOrNull()
	check("episode url is /video/...", episode?.url?.startsWith("/video/") == true, episode?.url.orEmpty())
	check("episode duration parsed", (episode?.duration ?: 0) > 0, "${episode?.duration}s")
	check("episode upload date parsed", (episode?.uploadDate ?: 0) > 0, "${episode?.uploadDate}")
	println("    title: ${details.title}")
	println("    authors: ${details.authors.joinToString()}")
	println("    description: ${details.description?.take(80)}")

	if (!episode?.url.isNullOrBlank()) {
		val sources = parser.getVideoSources(episode!!)
		check("video sources not empty", sources.isNotEmpty(), "${sources.size}")
		check("sources are absolute mp4", sources.all { it.url.startsWith("https://") && it.url.contains(".mp4") })
		check("sources format mp4", sources.all { it.format == "mp4" })
		check("sources have thumbnail", sources.all { !it.thumbnail.isNullOrBlank() })
		check(
			"quality descending",
			sources.map { it.quality.removeSuffix("p").toIntOrNull() ?: 0 } ==
				sources.map { it.quality.removeSuffix("p").toIntOrNull() ?: 0 }.sortedDescending(),
			sources.joinToString { it.quality },
		)
		check("no duplicate urls", sources.map { it.url }.toSet().size == sources.size)
		sources.forEach { println("    src: ${it.quality} ${it.format} -> ${it.url.take(90)}...") }
		if (sources.isNotEmpty()) {
			val direct = parser.getVideoUrl(sources.first())
			check("getVideoUrl returns http url", direct.startsWith("https://") && direct.contains(".mp4"), direct)
			val request = Request.Builder()
				.url(direct)
				.header("User-Agent", UserAgents.CHROME_MOBILE)
				.header("Range", "bytes=0-1023")
				.build()
			context.httpClient.newCall(request).execute().use { res ->
				val bytes = res.body.bytes()
				check(
					"stream responds with video bytes",
					res.code in setOf(200, 206) && bytes.isNotEmpty(),
					"code=${res.code} len=${bytes.size} type=${res.header("content-type")}",
				)
			}
		}
		val pages = parser.getPages(episode)
		check("getPages returns playable pages", pages.isNotEmpty(), "${pages.size}")
		check(
			"getPageUrl returns http url",
			pages.firstOrNull()?.let { parser.getPageUrl(it) }?.startsWith("https://") == true,
		)
	}

	val author = details.authors.firstOrNull()
	if (!author.isNullOrBlank()) {
		val byAuthor = runCatching {
			parser.getList(offset = 0, order = SortOrder.NEWEST, filter = MediaListFilter(author = author))
		}
		check("author filter returns results", byAuthor.isSuccess && byAuthor.getOrNull()?.isNotEmpty() == true, "${byAuthor.getOrNull()?.size} ${byAuthor.exceptionOrNull()}")
	}

	println("\n-- nonsense search --")
	val noResult = runCatching {
		parser.getList(0, SortOrder.NEWEST, MediaListFilter(query = "zzzzqqqqxxxxnotfound"))
	}
	check("nonsense query returns empty", noResult.isSuccess && noResult.getOrNull().isNullOrEmpty(), "${noResult.getOrNull()?.size} ${noResult.exceptionOrNull()}")

	println("\n== RESULT: ${if (failures == 0) "ALL PASSED" else "$failures FAILED"} ==")
	if (failures != 0) {
		kotlin.system.exitProcess(1)
	}
}
