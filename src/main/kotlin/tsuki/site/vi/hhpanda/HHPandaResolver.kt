package tsuki.site.vi.hhpanda

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import org.jsoup.Jsoup
import tsuki.model.MediaSource
import tsuki.util.await
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.math.BigInteger
import java.security.AlgorithmParameters
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.SecureRandom
import java.security.interfaces.ECPublicKey
import java.security.spec.ECGenParameterSpec
import java.security.spec.ECParameterSpec
import java.security.spec.ECPoint
import java.security.spec.ECPublicKeySpec
import java.util.zip.GZIPInputStream
import javax.crypto.Cipher
import javax.crypto.KeyAgreement
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Resolves streamfree.vip player embeds used by HHPanda.
 *
 * The embed page exposes an ephemeral P-256 key and a pass token. A playback
 * report is sealed with ECDH + HKDF-SHA256 + AES-256-GCM against the server key
 * and POSTed to /embed/api/playback; the encrypted response contains the HLS
 * master/media playlists and the segment keys inline. Those playlists are
 * served through [HHPandaLocalProxy] so ExoPlayer sees a normal HLS URL.
 */
internal object HHPandaResolver {

	private const val EMBED_HOST = "streamfree.vip"
	private const val PLAYBACK_URL = "https://streamfree.vip/embed/api/playback"
	private const val REFERER = "https://hhpanda.st/"
	private const val ACCEPT_LANGUAGE = "vi-VN,vi;q=0.9,en-US;q=0.8,en;q=0.7"

	suspend fun resolve(
		embedUrl: String,
		client: OkHttpClient,
		userAgent: String,
		source: MediaSource,
	): String {
		val url = embedUrl.trim()
		if (!url.startsWith("https://$EMBED_HOST/", ignoreCase = true)) {
			throw IOException("Not a streamfree embed URL")
		}
		val key = url + "|" + userAgent
		val mutex = synchronized(cacheLock) {
			cachedUrl(key)?.let { return it }
			resolveLocks.getOrPut(key) { Mutex() }
		}
		return mutex.withLock {
			synchronized(cacheLock) { cachedUrl(key) }?.let { return@withLock it }
			resolveFresh(url, client, userAgent, source)
		}
	}

	private suspend fun resolveFresh(
		embedUrl: String,
		client: OkHttpClient,
		userAgent: String,
		source: MediaSource,
	): String {
		val html = fetchText(
			client = client,
			url = embedUrl,
			userAgent = userAgent,
			source = source,
			referer = REFERER,
		)
		val doc = Jsoup.parse(html, embedUrl)
		val serverKey = doc.selectFirst("meta[name=sp-playback-key]")
			?.attr("content")
			?.trim()
			.orEmpty()
		val embedRaw = doc.selectFirst("meta[name=sp-embed]")
			?.attr("content")
			?.trim()
			.orEmpty()
		if (serverKey.isEmpty() || embedRaw.isEmpty()) {
			throw IOException("HHPanda embed missing playback metadata")
		}
		val embed = runCatching { JSONObject(embedRaw) }
			.getOrElse { throw IOException("Invalid HHPanda embed metadata") }
		val videoId = embed.optString("video").trim()
		if (videoId.isEmpty()) throw IOException("HHPanda embed missing video id")
		val pass = embed.optString("pass").trim()
		val sourceName = embed.optString("source").trim()

		val serverPubRaw = Base64Url.decode(serverKey)
		val params = ecParameterSpec()
		val serverPub = decodePublicKey(serverPubRaw, params)

		val generator = KeyPairGenerator.getInstance("EC")
		generator.initialize(ECGenParameterSpec("secp256r1"))
		val keyPair = generator.generateKeyPair()
		val clientPub = keyPair.public as ECPublicKey
		val clientPubRaw = rawPublicKey(clientPub)

		val agreement = KeyAgreement.getInstance("ECDH")
		agreement.init(keyPair.private)
		agreement.doPhase(serverPub, true)
		val shared = agreement.generateSecret()

		val salt = clientPubRaw + serverPubRaw
		val reportKey = hkdfSha256(shared, salt, "sp-playback report")
		val answerKey = hkdfSha256(shared, salt, "sp-playback answer")
		val aad = videoId.toByteArray(Charsets.UTF_8)

		val reportIv = ByteArray(12).also { random.nextBytes(it) }
		val reportPlain = "[1,1,1,[0,0,0],1,1]".toByteArray(Charsets.UTF_8)
		val reportCipher = aesGcmEncrypt(reportKey, reportIv, aad, reportPlain)
		val report = Base64Url.encode(reportIv + reportCipher)

		val body = JSONObject()
			.put("video_id", videoId)
			.put("public_key", Base64Url.encode(clientPubRaw))
			.put("report", report)
		if (pass.isNotEmpty()) body.put("pass", pass)
		if (sourceName.isNotEmpty()) body.put("source", sourceName)

		val request = Request.Builder()
			.url(PLAYBACK_URL)
			.header("User-Agent", userAgent)
			.header("Accept", "*/*")
			.header("Accept-Language", ACCEPT_LANGUAGE)
			.header("Content-Type", "application/json")
			.header("x-sp-csrf", "1")
			.header("Origin", "https://$EMBED_HOST")
			.header("Referer", embedUrl)
			.header("Sec-Fetch-Dest", "empty")
			.header("Sec-Fetch-Mode", "cors")
			.header("Sec-Fetch-Site", "cross-site")
			.tag(MediaSource::class.java, source)
			.post(body.toString().toRequestBody(JSON_MEDIA_TYPE))
			.build()

		val responseBytes = client.newCall(request).await().use { res ->
			val bytes = res.body.bytes()
			if (!res.isSuccessful) {
				val detail = runCatching { JSONObject(String(bytes, Charsets.UTF_8)).optString("detail") }
					.getOrNull()
					?.trim()
					.orEmpty()
				throw IOException("HHPanda playback HTTP ${res.code}" + if (detail.isEmpty()) "" else ": $detail")
			}
			bytes
		}
		if (responseBytes.size < 13) throw IOException("HHPanda playback answer too short")
		val answerRaw = aesGcmDecrypt(
			key = answerKey,
			iv = responseBytes.copyOfRange(0, 12),
			aad = aad,
			cipherText = responseBytes.copyOfRange(12, responseBytes.size),
		)
		val answerBytes = if (answerRaw.size >= 2 && answerRaw[0] == 0x1f.toByte() && answerRaw[1] == 0x8b.toByte()) {
			gunzip(answerRaw)
		} else {
			answerRaw
		}
		val answer = runCatching { JSONObject(String(answerBytes, Charsets.UTF_8)) }
			.getOrElse { throw IOException("Invalid HHPanda playback answer") }
		val engine = answer.optString("engine").trim()
		val master = answer.optString("master").trim()
		val playlistsJson = answer.optJSONObject("playlists")
		if (!engine.equals("mse", ignoreCase = true) || master.isEmpty() || playlistsJson == null) {
			throw IOException("HHPanda playback not HLS (engine=$engine)")
		}
		val playlists = LinkedHashMap<String, String>()
		for (path in playlistsJson.keys()) {
			val content = playlistsJson.optString(path)
			if (content.isNotEmpty()) playlists[path] = content
		}
		if (!playlists.containsKey(master)) throw IOException("HHPanda playback missing master playlist")
		val keys = LinkedHashMap<String, ByteArray>()
		answer.optJSONObject("keys")?.let { keysJson ->
			for (path in keysJson.keys()) {
				val value = keysJson.optString(path).trim()
				if (value.isNotEmpty()) {
					keys[path] = Base64Url.decode(value)
				}
			}
		}

		val proxy = HHPandaLocalProxy(masterPath = master, playlists = playlists, keys = keys)
		return try {
			val url = proxy.start()
			synchronized(cacheLock) {
				cache[embedUrl + "|" + userAgent] = proxy to url
			}
			url
		} catch (e: Exception) {
			proxy.close()
			throw e
		}
	}

	private suspend fun fetchText(
		client: OkHttpClient,
		url: String,
		userAgent: String,
		source: MediaSource,
		referer: String?,
	): String {
		val builder = Request.Builder()
			.url(url)
			.header("User-Agent", userAgent)
			.header("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,image/avif,image/webp,*/*;q=0.8")
			.header("Accept-Language", ACCEPT_LANGUAGE)
			.header("Sec-Fetch-Dest", "iframe")
			.header("Sec-Fetch-Mode", "navigate")
			.header("Sec-Fetch-Site", "cross-site")
			.tag(MediaSource::class.java, source)
		if (!referer.isNullOrEmpty()) builder.header("Referer", referer)
		return client.newCall(builder.build()).await().use { res ->
			if (!res.isSuccessful) throw IOException("HHPanda embed HTTP ${res.code}")
			res.body.string()
		}
	}

	private fun cachedUrl(key: String): String? {
		val entry = cache[key] ?: return null
		if (HHPandaProxyRegistry.isActive(entry.first)) {
			HHPandaProxyRegistry.touch(entry.first)
			return entry.second
		}
		cache.remove(key)
		return null
	}

	private fun ecParameterSpec(): ECParameterSpec {
		val params = AlgorithmParameters.getInstance("EC")
		params.init(ECGenParameterSpec("secp256r1"))
		return params.getParameterSpec(ECParameterSpec::class.java)
	}

	private fun decodePublicKey(raw: ByteArray, params: ECParameterSpec): ECPublicKey {
		if (raw.size != 65 || raw[0] != 0x04.toByte()) {
			throw IOException("Invalid HHPanda playback public key")
		}
		val x = BigInteger(1, raw.copyOfRange(1, 33))
		val y = BigInteger(1, raw.copyOfRange(33, 65))
		val point = ECPoint(x, y)
		return KeyFactory.getInstance("EC")
			.generatePublic(ECPublicKeySpec(point, params)) as ECPublicKey
	}

	private fun rawPublicKey(key: ECPublicKey): ByteArray {
		val out = ByteArray(65)
		out[0] = 0x04
		writeFixed32(key.w.affineX, out, 1)
		writeFixed32(key.w.affineY, out, 33)
		return out
	}

	private fun writeFixed32(value: BigInteger, target: ByteArray, offset: Int) {
		val bytes = value.toByteArray()
		val start = if (bytes.size > 32) bytes.size - 32 else 0
		val length = bytes.size - start
		System.arraycopy(bytes, start, target, offset + 32 - length, length)
	}

	private fun hkdfSha256(ikm: ByteArray, salt: ByteArray, info: String): ByteArray {
		val mac = Mac.getInstance("HmacSHA256")
		mac.init(SecretKeySpec(salt, "HmacSHA256"))
		val prk = mac.doFinal(ikm)
		mac.init(SecretKeySpec(prk, "HmacSHA256"))
		mac.update(info.toByteArray(Charsets.UTF_8))
		mac.update(1)
		return mac.doFinal()
	}

	private fun aesGcmEncrypt(key: ByteArray, iv: ByteArray, aad: ByteArray, plain: ByteArray): ByteArray {
		val cipher = Cipher.getInstance("AES/GCM/NoPadding")
		cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, iv))
		cipher.updateAAD(aad)
		return cipher.doFinal(plain)
	}

	private fun aesGcmDecrypt(
		key: ByteArray,
		iv: ByteArray,
		aad: ByteArray,
		cipherText: ByteArray,
	): ByteArray {
		val cipher = Cipher.getInstance("AES/GCM/NoPadding")
		cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, iv))
		cipher.updateAAD(aad)
		return cipher.doFinal(cipherText)
	}

	private fun gunzip(data: ByteArray): ByteArray {
		GZIPInputStream(ByteArrayInputStream(data)).use { input ->
			val out = ByteArrayOutputStream(data.size * 2)
			input.copyTo(out)
			return out.toByteArray()
		}
	}

	object Base64Url {
		private const val ALPHABET = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_"
		private val DECODE = IntArray(128) { -1 }.also { table ->
			for (i in ALPHABET.indices) table[ALPHABET[i].code] = i
			table['+'.code] = 62
			table['/'.code] = 63
		}

		fun decode(input: String): ByteArray {
			val out = ByteArrayOutputStream(input.length * 3 / 4 + 3)
			var buffer = 0
			var bits = 0
			for (ch in input) {
				if (ch == '=' || ch.isWhitespace()) continue
				val value = if (ch.code < 128) DECODE[ch.code] else -1
				require(value >= 0) { "Invalid base64url character" }
				buffer = (buffer shl 6) or value
				bits += 6
				if (bits >= 8) {
					bits -= 8
					out.write((buffer ushr bits) and 0xff)
				}
			}
			return out.toByteArray()
		}

		fun encode(bytes: ByteArray): String {
			val out = StringBuilder((bytes.size * 4 + 2) / 3)
			var i = 0
			while (i < bytes.size) {
				val b0 = bytes[i++].toInt() and 0xff
				val has1 = i < bytes.size
				val b1 = if (has1) bytes[i++].toInt() and 0xff else 0
				val has2 = i < bytes.size
				val b2 = if (has2) bytes[i++].toInt() and 0xff else 0
				out.append(ALPHABET[b0 ushr 2])
				out.append(ALPHABET[((b0 and 3) shl 4) or (b1 ushr 4)])
				if (has1) out.append(ALPHABET[((b1 and 15) shl 2) or (b2 ushr 6)])
				if (has2) out.append(ALPHABET[b2 and 63])
			}
			return out.toString()
		}
	}

	private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
	private val random = SecureRandom()
	private val cacheLock = Any()
	private val cache = HashMap<String, Pair<HHPandaLocalProxy, String>>()
	private val resolveLocks = HashMap<String, Mutex>()
}
