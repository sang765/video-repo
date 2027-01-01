package tsuki.site.vi.du

import org.json.JSONObject
import java.io.ByteArrayOutputStream
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Pure-Kotlin implementation of the stream.googleapiscdn.com (DU) crypto:
 * session token transform, playlist envelope, segment URL/keys.
 */
internal object DuCrypto {

	data class Envelope(
		val cn: String,
		val sk: String,
		val ts: String,
		val uid: String,
	)

/** Re-encrypts the decoy JWT `jti` hex characters using an LCG seeded by the page. */
	fun vkp5(token: String, seed: Long): String {
		val parts = token.split(".")
		if (parts.size != 3) return token
		val q = parts[1].replace('-', '+').replace('_', '/').let {
			val pad = (4 - it.length % 4) % 4
			if (pad == 0) it else it + "=".repeat(pad)
		}
		val j = String(Base64Std.decode(q), Charsets.ISO_8859_1)
		var k = j.indexOf("\"jti\":\"")
		if (k < 0) return token
		k += 7
		val e = j.indexOf('"', k)
		val hex = "0123456789abcdef"
		val out = StringBuilder()
		var x = seed
		for (i in k until e) {
			val ch = j[i]
			if ((i - k) % 2 == 1) {
				x = (x * 48271L) % 2147483647L
				val n = hex.indexOf(ch)
				if (n < 0) return token
				out.append(hex[((n - (x % 16).toInt() + 16) % 16)])
			} else {
				out.append(ch)
			}
		}
		val rebuilt = j.substring(0, k) + out + j.substring(e)
		val encoded = Base64Std.encode(rebuilt.toByteArray(Charsets.ISO_8859_1))
			.replace('+', '-')
			.replace('/', '_')
			.trimEnd('=')
		return parts[0] + "." + encoded + "." + parts[2]
	}

	fun parseEnvelope(headerValue: String): Envelope {
		val decoded = String(Base64Url.decode(headerValue), Charsets.UTF_8)
		val start = decoded.indexOf('{')
		val end = decoded.lastIndexOf('}')
		require(start >= 0 && end > start) { "Invalid DU playlist envelope" }
		val json = JSONObject(decoded.substring(start, end + 1))
		return Envelope(
			cn = json.get("cn").toString(),
			sk = json.get("sk").toString(),
			ts = json.get("ts").toString(),
			uid = json.get("uid").toString(),
		)
	}

	fun decryptPlaylist(rawPlaylist: String, envelope: Envelope, origin: String): String {
		val lines = rawPlaylist.split('\n')
		val tokens = ArrayList<String>()
		val headerLines = ArrayList<String>()
		for (line in lines) {
			if (line.startsWith("#") || line.trim().isEmpty()) {
				if (!line.startsWith("#EXTINF:") &&
					!line.startsWith("#EXT-X-ENDLIST") &&
					!line.startsWith("#EXT-X-KEY")
				) {
					headerLines.add(line)
				}
			} else {
				TOKEN_REGEX.find(line)?.groupValues?.getOrNull(1)?.let { tokens.add(it) }
			}
		}
		require(tokens.isNotEmpty()) { "No _t tokens in DU playlist" }
		require(headerLines.isNotEmpty()) { "No header in DU playlist" }
		val concatenated = tokens.joinToString("")
		val cnBytes = Base64Url.decode(envelope.cn)
		require(cnBytes.size >= 12) { "Invalid DU envelope key" }
		val iv = cnBytes.copyOfRange(0, 12)
		val unshuffles: List<(String) -> String> = listOf(
			{ value -> a9(value, envelope.sk) },
			{ value -> value },
		)
		val hmacMessages = listOf(
			"${envelope.uid}:${envelope.ts}:${envelope.sk}:0",
			"${envelope.uid}:${envelope.ts}:${envelope.sk}",
		)
		val header = headerLines.filter { it.isNotBlank() }.joinToString("\n")
		for (unshuffle in unshuffles) {
			for (hmacMessage in hmacMessages) {
				try {
					val unshuffled = unshuffle(concatenated)
					val cipherText = Base64Url.decode(unshuffled)
					val key = hmacSha256(cnBytes, hmacMessage.toByteArray(Charsets.UTF_8))
					val decrypted = aesGcmDecrypt(key, iv, cipherText)
					val plaintext = String(decrypted, Charsets.UTF_8)
					val bodyText = if (plaintext.contains("#EXTINF") || plaintext.contains("/hls/")) {
						plaintext
					} else {
						String(unmask(decrypted, envelope.sk, envelope.ts), Charsets.UTF_8)
					}
					if (!bodyText.contains("#EXTINF") && !bodyText.contains("/hls/")) continue
					val body = bodyText.split('\n').joinToString("\n") { line ->
						when {
							line.startsWith("#") || line.trim().isEmpty() -> line
							line.startsWith("/") -> origin + line
							else -> line
						}
					}
					val combined = (header + "\n" + body).trim()
					val withHeader = if (combined.startsWith("#EXTM3U")) {
						combined
					} else {
						"#EXTM3U\n" + combined.replace(Regex("(?im)^#EXTM3U[^\n]*\n?"), "")
					}
					return if (withHeader.contains("#EXT-X-ENDLIST")) withHeader else withHeader + "\n#EXT-X-ENDLIST"
				} catch (_: Throwable) {
					// try next unshuffle/hmac combination
				}
			}
		}
		throw IllegalArgumentException("Failed to decrypt DU playlist")
	}

	fun a9(input: String, sk: String): String {
		val chars = input.toCharArray()
		val n = chars.size
		if (n <= 1) return input
		val targets = IntArray(n)
		var v = parseHexPrefix(sk)
		for (l in n - 1 downTo 1) {
			v = nextA8(v)
			targets[l] = (v % (l + 1)).toInt()
		}
		for (l in 1 until n) {
			val j = targets[l]
			val tmp = chars[l]
			chars[l] = chars[j]
			chars[j] = tmp
		}
		return String(chars)
	}

	fun unmask(plain: ByteArray, sk: String, ts: String): ByteArray {
		val n = plain.size
		if (n == 0) return plain.copyOf()
		var x = fnv1a32("$sk|$ts").let { if (it == 0L) 1L else it }
		fun next(): Long {
			x = (x xor ((x shl 13) and 0xffffffffL)) and 0xffffffffL
			x = (x xor (x ushr 17)) and 0xffffffffL
			x = (x xor ((x shl 5) and 0xffffffffL)) and 0xffffffffL
			return x
		}
		val perm = IntArray(n) { it }
		for (r in n - 1 downTo 1) {
			val sw = (next() % (r + 1).toLong()).toInt()
			val tmp = perm[r]
			perm[r] = perm[sw]
			perm[sw] = tmp
		}
		val out = ByteArray(n)
		var ks = 0L
		for (m in 0 until n) {
			if ((m and 3) == 0) ks = next()
			val keyByte = ((ks ushr (8 * (m and 3))) and 0xffL).toInt()
			out[perm[m]] = (plain[m].toInt() xor keyByte).toByte()
		}
		return out
	}

	fun key64FromToken(token: String): String {
		val parts = token.split('.')
		require(parts.size >= 2) { "Invalid DU token" }
		val payload = String(Base64Url.decode(parts[1]), Charsets.UTF_8)
		val jti = JSONObject(payload).getString("jti")
		val builder = StringBuilder(jti.length / 2 + 1)
		var i = 1
		while (i < jti.length) {
			builder.append(jti[i])
			i += 2
		}
		require(builder.isNotEmpty()) { "Invalid DU token jti" }
		return builder.toString()
	}

	fun decryptSegmentUrl(cipherParam: String, segmentIndex: Int, videoId: String, key64: String): String {
		val key = hmacSha256(
			key64.toByteArray(Charsets.UTF_8),
			"url-cipher|$videoId".toByteArray(Charsets.UTF_8),
		)
		val counter = ByteArray(16)
		counter[12] = ((segmentIndex ushr 24) and 0xff).toByte()
		counter[13] = ((segmentIndex ushr 16) and 0xff).toByte()
		counter[14] = ((segmentIndex ushr 8) and 0xff).toByte()
		counter[15] = (segmentIndex and 0xff).toByte()
		val plain = aesCtrDecrypt(key, counter, Base64Url.decode(cipherParam))
		val url = String(plain, Charsets.UTF_8)
		require(url.startsWith("http://") || url.startsWith("https://")) {
			"Invalid DU segment URL"
		}
		return url
	}

	data class SegmentKeyProof(
		val proof: String,
		val nonceB64: String,
		val time36: String,
	)

	fun buildSegmentKeyProof(
		kw: String,
		segId: String,
		kwTime: KeyWrapTime?,
		nonce: ByteArray,
		nowMs: Long = System.currentTimeMillis(),
	): SegmentKeyProof {
		val key = kw.toByteArray(Charsets.UTF_8)
		val nonceB64 = Base64Url.encode(nonce)
		if (kwTime == null) {
			val tagInput = "kwh1|$segId|$nonceB64".toByteArray(Charsets.UTF_8)
			val tag = hmacSha256(key, tagInput).copyOfRange(0, 12)
			return SegmentKeyProof(
				proof = "$nonceB64.${Base64Url.encode(tag)}",
				nonceB64 = nonceB64,
				time36 = "",
			)
		}
		val timeSeconds = kwTime.serverTimeSeconds + (nowMs - kwTime.clientTimeMs) / 1000L
		val time36 = java.lang.Long.toString(timeSeconds, 36)
		val tagInput = "kwh2|$segId|$time36|$nonceB64".toByteArray(Charsets.UTF_8)
		val tag = hmacSha256(key, tagInput).copyOfRange(0, 12)
		return SegmentKeyProof(
			proof = "2.$time36.$nonceB64.${Base64Url.encode(tag)}",
			nonceB64 = nonceB64,
			time36 = time36,
		)
	}

	fun unmaskSegmentKey(
		kw: String,
		segId: String,
		proof: SegmentKeyProof,
		response: ByteArray,
	): ByteArray {
		if (response.size == 16) return response
		require(response.size == 17) { "Invalid DU segment key response length ${response.size}" }
		val marker = response[0].toInt() and 0xff
		val maskInput = when (marker) {
			2 -> {
				require(proof.time36.isNotEmpty()) { "DU v2 key without time" }
				"kwm2|$segId|${proof.time36}|${proof.nonceB64}"
			}
			1 -> "kwm1|$segId|${proof.nonceB64}"
			else -> throw IllegalArgumentException("Invalid DU segment key marker $marker")
		}
		val mask = hmacSha256(kw.toByteArray(Charsets.UTF_8), maskInput.toByteArray(Charsets.UTF_8))
		val key = ByteArray(16)
		for (i in 0 until 16) {
			key[i] = (response[1 + i].toInt() xor mask[i].toInt()).toByte()
		}
		return key
	}

	data class KeyWrapTime(
		val serverTimeSeconds: Long,
		val clientTimeMs: Long,
	)

	fun decryptSegment(key: ByteArray, segmentIndex: Int, data: ByteArray): ByteArray {
		require(key.size == 16) { "Invalid DU segment key length ${key.size}" }
		val iv = ByteArray(16)
		iv[12] = ((segmentIndex ushr 24) and 0xff).toByte()
		iv[13] = ((segmentIndex ushr 16) and 0xff).toByte()
		iv[14] = ((segmentIndex ushr 8) and 0xff).toByte()
		iv[15] = (segmentIndex and 0xff).toByte()
		val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
		cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), IvParameterSpec(iv))
		return cipher.doFinal(data)
	}

	fun hmacSha256(key: ByteArray, message: ByteArray): ByteArray {
		val mac = Mac.getInstance("HmacSHA256")
		mac.init(SecretKeySpec(key, "HmacSHA256"))
		return mac.doFinal(message)
	}

	fun aesGcmDecrypt(key: ByteArray, iv: ByteArray, cipherText: ByteArray): ByteArray {
		val cipher = Cipher.getInstance("AES/GCM/NoPadding")
		cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, iv))
		return cipher.doFinal(cipherText)
	}

	fun aesCtrDecrypt(key: ByteArray, counter: ByteArray, cipherText: ByteArray): ByteArray {
		val cipher = Cipher.getInstance("AES/CTR/NoPadding")
		cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), IvParameterSpec(counter))
		return cipher.doFinal(cipherText)
	}

	private fun nextA8(value: Long): Long = (value * 1664525L + 1013904223L) and 0xffffffffL

	private fun parseHexPrefix(sk: String): Long {
		var value = 0L
		var digits = 0
		for (ch in sk.take(8)) {
			val digit = Character.digit(ch, 16)
			if (digit < 0) break
			value = value * 16L + digit
			digits++
		}
		return if (digits == 0) 0L else value and 0xffffffffL
	}

	private fun fnv1a32(text: String): Long {
		var hash = 0x811c9dc5L
		for (byte in text.toByteArray(Charsets.UTF_8)) {
			hash = hash xor (byte.toLong() and 0xffL)
			hash = (hash * 16777619L) and 0xffffffffL
		}
		return hash
	}

/** Standard base64 used by JS atob/btoa (Latin-1 byte strings). */
	object Base64Std {
		private const val ALPHABET = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/"
		private val DECODE = IntArray(128) { -1 }.also { table ->
			for (i in ALPHABET.indices) table[ALPHABET[i].code] = i
			table['-'.code] = 62
			table['_'.code] = 63
		}

		fun decode(input: String): ByteArray {
			val out = ByteArrayOutputStream(input.length * 3 / 4 + 3)
			var buffer = 0
			var bits = 0
			for (ch in input) {
				if (ch == '=' || ch.isWhitespace()) continue
				val value = if (ch.code < 128) DECODE[ch.code] else -1
				require(value >= 0) { "Invalid base64 character" }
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
				out.append(if (has1) ALPHABET[((b1 and 15) shl 2) or (b2 ushr 6)] else '=')
				out.append(if (has2) ALPHABET[b2 and 63] else '=')
			}
			return out.toString()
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

		fun encode(bytes: ByteArray, padding: Boolean = false): String {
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
				if (has1) {
					out.append(ALPHABET[((b1 and 15) shl 2) or (b2 ushr 6)])
				} else if (padding) {
					out.append('=')
				}
				if (has2) {
					out.append(ALPHABET[b2 and 63])
				} else if (padding) {
					out.append('=')
				}
			}
			return out.toString()
		}
	}

	private val TOKEN_REGEX = Regex("[?&]_t=([^&\\s]+)")
}