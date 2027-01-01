package tsuki.site.vi.du

import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import tsuki.model.MediaSource
import tsuki.util.await
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.IOException

/**
 * Resolves a stream.googleapiscdn.com (DU) player page natively: fetch the
 * player page, run its fingerprint script with [DuJsProgram], request and
 * decrypt the playlist, prefetch the segment keys (so a Cloudflare challenge
 * surfaces during resolution and can open the host captcha flow), then start
 * a loopback proxy that serves decrypted segments to ExoPlayer.
 */
internal object DuResolver {

	suspend fun resolve(
		embedUrl: String,
		client: OkHttpClient,
		userAgent: String,
		source: MediaSource,
	): String {
		val embed = embedUrl.toHttpUrlOrNull() ?: throw IOException("Invalid DU embed URL")
		if (!embed.host.equals(DU_HOST, ignoreCase = true)) {
			throw IOException("Not a DU embed URL")
		}
		val key = embed.toString() + "|" + userAgent
		val mutex = synchronized(cacheLock) {
			cachedUrl(key)?.let { return it }
			resolveLocks.getOrPut(key) { Mutex() }
		}
		return mutex.withLock {
			synchronized(cacheLock) { cachedUrl(key) }?.let { return@withLock it }
			val url = resolveFresh(embed, client, userAgent, source)
			url
		}
	}

	private suspend fun resolveFresh(
		embed: HttpUrl,
		client: OkHttpClient,
		userAgent: String,
		source: MediaSource,
	): String {
		val origin = DuNet.originOf(embed)
		val videoId = DuNet.videoIdOf(embed)

		val html = fetchPlayerPage(client, embed.toString(), userAgent, source)
		val page = DuPv.extract(html)

		val playlistUrl = buildPlaylistUrl(origin, videoId, embed.host, page)
		val (rawPlaylist, envelopeHeader) = fetchPlaylist(
			client = client,
			playlistUrl = playlistUrl,
			embedUrl = embed.toString(),
			userAgent = userAgent,
			source = source,
		)
		val playlist = if (isEncryptedPlaylist(rawPlaylist)) {
			val header = envelopeHeader ?: throw IOException("DU encrypted playlist missing x-envelope")
			DuCrypto.decryptPlaylist(rawPlaylist, DuCrypto.parseEnvelope(header), origin)
		} else {
			rawPlaylist
		}
		val normalized = DuNet.normalizePlaylist(playlist, origin)
		if (normalized.lineSequence().none { it.isNotBlank() && !it.startsWith("#") }) {
			throw IOException("DU playlist has no segments")
		}

		val key64 = DuCrypto.key64FromToken(page.sk)
		val prefetchedKeys = LinkedHashMap<String, ByteArray>()
		for (keyUri in DuNet.parsePlaylistKeys(normalized)) {
			prefetchedKeys[keyUri] = DuNet.fetchSegmentKey(
				client = client,
				keyUri = keyUri,
				embedUrl = embed.toString(),
				userAgent = userAgent,
				source = source,
				kw = page.kw,
				kwTime = page.kwTime,
			)
		}

		val proxy = DuLocalProxy(
			client = client,
			origin = origin,
			embedUrl = embed.toString(),
			userAgent = userAgent,
			source = source,
			page = page,
			key64 = key64,
			finalPlaylist = normalized,
			prefetchedKeys = prefetchedKeys,
		)
		return try {
			val url = proxy.start()
			synchronized(cacheLock) {
				cache[embed.toString() + "|" + userAgent] = proxy to url
			}
			url
		} catch (e: Exception) {
			proxy.close()
			throw e
		}
	}

	private suspend fun fetchPlayerPage(
		client: OkHttpClient,
		embedUrl: String,
		userAgent: String,
		source: MediaSource,
	): String {
		var lastCode = 0
		for (navigate in listOf(true, false)) {
			val request = DuNet.playerRequest(embedUrl, userAgent, navigate)
				.tag(MediaSource::class.java, source)
				.build()
			val response = client.newCall(request).await()
			response.use { res ->
				lastCode = res.code
				val body = res.body.string()
				if (res.isSuccessful && body.contains("avsToken")) return body
			}
		}
		throw IOException("DU player page HTTP $lastCode")
	}

	private suspend fun fetchPlaylist(
		client: OkHttpClient,
		playlistUrl: String,
		embedUrl: String,
		userAgent: String,
		source: MediaSource,
	): Pair<String, String?> {
		val request = DuNet.apiRequest(playlistUrl, embedUrl, userAgent)
			.tag(MediaSource::class.java, source)
			.build()
		val response = client.newCall(request).await()
		response.use { res ->
			if (!res.isSuccessful) throw IOException("DU playlist HTTP ${res.code}")
			return res.body.string() to res.header("x-envelope")
		}
	}

	private fun isEncryptedPlaylist(raw: String): Boolean =
		raw.contains("_t=") && raw.contains("_c=")

	private fun buildPlaylistUrl(
		origin: String,
		videoId: String,
		host: String,
		page: DuPv.Result,
	): String {
		val base: HttpUrl = origin.toHttpUrlOrNull() ?: throw IOException("Invalid DU origin")
		val fc = DuCrypto.Base64Url.encode(host.toByteArray(Charsets.UTF_8))
		return base.newBuilder()
			.addPathSegment("playlist")
			.addPathSegment(videoId)
			.addPathSegment("playlist.m3u8")
			.addQueryParameter("token", page.sk)
			.addQueryParameter("fc", fc)
			.addQueryParameter("pv", page.pv)
			.build()
			.toString()
	}

	private val cacheLock = Any()
	private val cache = HashMap<String, Pair<DuLocalProxy, String>>()
	private val resolveLocks = HashMap<String, Mutex>()

	private fun cachedUrl(key: String): String? {
		val entry = cache[key] ?: return null
		if (DuProxyRegistry.isActive(entry.first)) {
			DuProxyRegistry.touch(entry.first)
			return entry.second
		}
		cache.remove(key)
		return null
	}

	private const val DU_HOST = "stream.googleapiscdn.com"
}
