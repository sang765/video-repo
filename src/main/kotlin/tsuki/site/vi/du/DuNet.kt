package tsuki.site.vi.du

import okhttp3.Headers
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import tsuki.model.MediaSource
import tsuki.util.await
import java.io.IOException
import java.security.SecureRandom

/** Shared DU (stream.googleapiscdn.com) HTTP headers and key endpoint helpers. */
internal object DuNet {
	private const val ACCEPT_LANGUAGE = "vi-VN,vi;q=0.9,en-US;q=0.8,en;q=0.7"
	private val SEG_ID_REGEX = Regex("/seg-key/([A-Za-z0-9_-]{32,44})(?:[?#]|$)")
	private val KEY_URI_REGEX = Regex("URI=\"([^\"]+)\"")
	private val KEY_METHOD_REGEX = Regex("METHOD=([^,\"]+)")
	private val SEGMENT_PATH_REGEX = Regex("^/hls/([0-9a-fA-F]+)\\.ts$")
	private val random = SecureRandom()

	fun originOf(url: HttpUrl): String {
		val defaultPort = if (url.scheme == "https") 443 else 80
		return if (url.port == defaultPort) {
			"${url.scheme}://${url.host}"
		} else {
			"${url.scheme}://${url.host}:${url.port}"
		}
	}

	fun videoIdOf(embedUrl: HttpUrl): String = embedUrl.encodedPath
		.removePrefix("/player/")
		.trimEnd('/')
		.ifEmpty { throw IOException("Invalid DU embed URL") }

	fun secChUa(userAgent: String): String {
		val version = Regex("Chrome/(\\d+)").find(userAgent)?.groupValues?.getOrNull(1) ?: "120"
		return "\"Chromium\";v=\"$version\", \"Not.A/Brand\";v=\"24\", \"Android WebView\";v=\"$version\""
	}

	private fun commonHeaders(userAgent: String): Headers.Builder = Headers.Builder()
		.add("User-Agent", userAgent)
		.add("Accept", "*/*")
		.add("Accept-Language", ACCEPT_LANGUAGE)
		.add("sec-ch-ua", secChUa(userAgent))
		.add("sec-ch-ua-mobile", "?1")
		.add("sec-ch-ua-platform", "\"Android\"")

	fun apiRequest(url: String, embedUrl: String, userAgent: String): Request.Builder = Request.Builder()
		.url(url)
		.headers(
			commonHeaders(userAgent)
				.add("Referer", embedUrl)
				.add("Sec-Fetch-Dest", "empty")
				.add("Sec-Fetch-Mode", "cors")
				.add("Sec-Fetch-Site", "same-origin")
				.add("Upgrade-Insecure-Requests", "1")
				.build(),
		)

	fun crossOriginRequest(
		url: String,
		origin: String,
		userAgent: String,
		range: String? = null,
	): Request.Builder {
		val headers = commonHeaders(userAgent)
			.add("Origin", origin)
			.add("Referer", "$origin/")
			.add("Sec-Fetch-Dest", "empty")
			.add("Sec-Fetch-Mode", "cors")
			.add("Sec-Fetch-Site", "cross-site")
		if (range != null) headers.add("Range", range)
		return Request.Builder().url(url).headers(headers.build())
	}

	fun playerRequest(url: String, userAgent: String, navigate: Boolean): Request.Builder {
		val headers = commonHeaders(userAgent)
			.removeAll("Accept")
			.add("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,image/avif,image/webp,*/*;q=0.8")
			.add("Referer", url)
		if (navigate) {
			headers.add("Sec-Fetch-Mode", "navigate")
			headers.add("Sec-Fetch-Dest", "iframe")
			headers.add("Sec-Fetch-Site", "cross-site")
			headers.add("Upgrade-Insecure-Requests", "1")
		}
		return Request.Builder().url(url).headers(headers.build())
	}

	fun keyIdFromUri(keyUri: String): String =
		SEG_ID_REGEX.find(keyUri)?.groupValues?.getOrNull(1)
			?: throw IOException("Invalid DU segment key URI")

	fun parsePlaylistKeys(playlist: String): List<String> {
		val result = LinkedHashSet<String>()
		for (line in playlist.lineSequence()) {
			if (!line.startsWith("#EXT-X-KEY")) continue
			val method = KEY_METHOD_REGEX.find(line)?.groupValues?.getOrNull(1)?.trim()?.uppercase()
			if (method == "NONE") continue
			val uri = KEY_URI_REGEX.find(line)?.groupValues?.getOrNull(1)?.trim().orEmpty()
			if (uri.isNotEmpty()) result.add(uri)
		}
		return result.toList()
	}

	fun normalizePlaylist(playlist: String, origin: String): String {
		val base = origin.toHttpUrlOrNull() ?: throw IOException("Invalid DU origin")
		val out = ArrayList<String>()
		for (rawLine in playlist.split('\n')) {
			val line = rawLine.trimEnd('\r')
			if (line.contains("urn:avs:shield", ignoreCase = true)) continue
			if (line.startsWith("#EXT-X-KEY")) {
				val uri = KEY_URI_REGEX.find(line)?.groupValues?.getOrNull(1)
				if (uri != null && !uri.startsWith("http://", true) && !uri.startsWith("https://", true)) {
					val absolute = base.resolve(uri)?.toString() ?: uri
					out.add(line.replace(uri, absolute))
				} else {
					out.add(line)
				}
				continue
			}
			if (line.startsWith("#") || line.isBlank()) {
				out.add(line)
				continue
			}
			val absolute = line.toHttpUrlOrNull()?.toString()
				?: base.resolve(line)?.toString()
				?: throw IOException("Invalid DU playlist URL: $line")
			out.add(absolute)
		}
		return out.joinToString("\n")
	}

	fun segmentPathParts(segmentUrl: HttpUrl): Pair<String, String> {
		val videoId = SEGMENT_PATH_REGEX.find(segmentUrl.encodedPath)?.groupValues?.getOrNull(1)
			?: throw IOException("Invalid DU segment path")
		val cipherParam = segmentUrl.queryParameter("e")
			?: throw IOException("DU segment missing e parameter")
		return videoId to cipherParam
	}

	private fun buildKeyRequest(
		keyUri: String,
		embedUrl: String,
		userAgent: String,
		source: MediaSource,
		kw: String,
		kwTime: DuCrypto.KeyWrapTime?,
	): Pair<Request, DuCrypto.SegmentKeyProof?> {
		val builder = apiRequest(keyUri, embedUrl, userAgent)
		keyUri.toHttpUrlOrNull()?.let { url -> builder.header("Origin", originOf(url)) }
		var proof: DuCrypto.SegmentKeyProof? = null
		if (kw.isNotEmpty()) {
			val segId = keyIdFromUri(keyUri)
			val nonce = ByteArray(16).also { random.nextBytes(it) }
			proof = DuCrypto.buildSegmentKeyProof(kw, segId, kwTime, nonce)
			builder.header("X-Seg-Proof", proof.proof)
		}
		builder.tag(MediaSource::class.java, source)
		return builder.build() to proof
	}

	private fun unwrapKey(
		kw: String,
		keyUri: String,
		proof: DuCrypto.SegmentKeyProof?,
		bytes: ByteArray,
	): ByteArray {
		if (kw.isEmpty()) {
			if (bytes.size == 16) return bytes
			throw IOException("Unexpected bare DU segment key length ${bytes.size}")
		}
		val segId = keyIdFromUri(keyUri)
		if (bytes.size == 16) return bytes
		val resolvedProof = proof ?: throw IOException("Missing DU segment key proof")
		return DuCrypto.unmaskSegmentKey(kw, segId, resolvedProof, bytes)
	}

	suspend fun fetchSegmentKey(
		client: OkHttpClient,
		keyUri: String,
		embedUrl: String,
		userAgent: String,
		source: MediaSource,
		kw: String,
		kwTime: DuCrypto.KeyWrapTime?,
	): ByteArray {
		val (request, proof) = buildKeyRequest(keyUri, embedUrl, userAgent, source, kw, kwTime)
		val response = client.newCall(request).await()
		response.use { res ->
			if (!res.isSuccessful) throw IOException("DU seg-key HTTP ${res.code}")
			val bytes = res.body.bytes()
			return unwrapKey(kw, keyUri, proof, bytes)
		}
	}

	fun fetchSegmentKeyBlocking(
		client: OkHttpClient,
		keyUri: String,
		embedUrl: String,
		userAgent: String,
		source: MediaSource,
		kw: String,
		kwTime: DuCrypto.KeyWrapTime?,
	): ByteArray {
		val (request, proof) = buildKeyRequest(keyUri, embedUrl, userAgent, source, kw, kwTime)
		client.newCall(request).execute().use { res ->
			if (!res.isSuccessful) throw IOException("DU seg-key HTTP ${res.code}")
			val bytes = res.body.bytes()
			return unwrapKey(kw, keyUri, proof, bytes)
		}
	}
}
