package tsuki.site.vi.du

/**
 * Extracts the player-page session values needed to resolve googleapiscdn (DU):
 * the computed `pv` fingerprint, the re-encrypted `sk` token, the per-page key
 * wrap secret `kw` and the server/client time pair used for v2 key proofs.
 *
 * The page's inline script is executed by the pure-JVM [DuJsProgram] so no
 * WebView or JS engine is required.
 */
internal object DuPv {

	data class Result(
		val pv: String,
		val sk: String,
		val kw: String,
		val kwTime: DuCrypto.KeyWrapTime?,
		val token: String,
	)

	private val TOKEN_DECL_REGEX = Regex(
		"""(?:const|var|let)\s+avsToken\s*=\s*((?:"(?:[^"\\]|\\.)*"\s*\+?\s*)+)\s*;""",
	)
	private val STRING_LITERAL_REGEX = Regex(""""((?:[^"\\]|\\.)*)"""")
	private val KW_REGEX = Regex("""_avsKw\s*=\s*["']([0-9a-fA-F]{16,64})["']""")
	private val KW_TIME_REGEX = Regex("""_avsKwT\s*=\s*\[\s*(\d+)\s*,\s*Date\.now\(\s*\)\s*\]""")
	private val SCRIPT_REGEX = Regex("<script[^>]*>(.*?)</script>", RegexOption.DOT_MATCHES_ALL)

	fun extract(html: String): Result {
		val token = extractToken(html) ?: throw DuJsException("DU player page has no avsToken")
		val kw = extractKw(html)
		val kwTime = extractKwTime(html)
		val script = extractPvScript(html) ?: throw DuJsException("DU player page has no pv script")
		val program = DuJsProgram.compile(script)
		val env = JsEnv(DomDocument(), token)
		program.run(env)
		val pv = (env.windowProps["_avsPv"] as? JsVal.Str)?.v.orEmpty()
		val sk = (env.windowProps["_avsSk"] as? JsVal.Str)?.v.orEmpty()
		if (pv.isEmpty() || sk.isEmpty()) {
			throw DuJsException("DU pv script produced empty globals")
		}
		return Result(pv = pv, sk = sk, kw = kw, kwTime = kwTime, token = token)
	}

	internal fun extractToken(html: String): String? {
		val decl = TOKEN_DECL_REGEX.find(html) ?: run {
			val single = Regex("""(?:const|var|let)\s+avsToken\s*=\s*"([^"]+)""").find(html)
			return single?.groupValues?.get(1)
		}
		val joined = STRING_LITERAL_REGEX.findAll(decl.groupValues[1])
			.joinToString("") { unescapeJsString(it.groupValues[1]) }
		return joined.ifEmpty { null }
	}

	private fun unescapeJsString(value: String): String {
		if ('\\' !in value) return value
		val sb = StringBuilder(value.length)
		var i = 0
		while (i < value.length) {
			val ch = value[i]
			if (ch != '\\' || i == value.length - 1) {
				sb.append(ch)
				i++
				continue
			}
			i++
			when (val escaped = value[i]) {
				'n' -> sb.append('\n')
				'r' -> sb.append('\r')
				't' -> sb.append('\t')
				'b' -> sb.append('\b')
				'f' -> sb.append('\u000c')
				'v' -> sb.append('\u000b')
				'0' -> sb.append('\u0000')
				'x' -> {
					val hex = value.substring(i + 1, minOf(value.length, i + 3))
					val code = hex.toIntOrNull(16)
					if (code != null) {
						sb.append(code.toChar())
						i += 2
					} else {
						sb.append(escaped)
					}
				}
				'u' -> {
					val hex = value.substring(i + 1, minOf(value.length, i + 5))
					val code = hex.toIntOrNull(16)
					if (code != null) {
						sb.append(code.toChar())
						i += 4
					} else {
						sb.append(escaped)
					}
				}
				else -> sb.append(escaped)
			}
			i++
		}
		return sb.toString()
	}

	private fun extractKw(html: String): String =
		KW_REGEX.find(html)?.groupValues?.getOrNull(1).orEmpty()

	private fun extractKwTime(html: String): DuCrypto.KeyWrapTime? {
		val match = KW_TIME_REGEX.find(html) ?: return null
		val serverTime = match.groupValues[1].toLongOrNull() ?: return null
		return DuCrypto.KeyWrapTime(
			serverTimeSeconds = serverTime,
			clientTimeMs = System.currentTimeMillis(),
		)
	}

	private fun extractPvScript(html: String): String? {
		val scripts = SCRIPT_REGEX.findAll(html).map { it.groupValues[1] }.toList()
		return scripts.lastOrNull { it.contains("_avsPv") && it.contains("function") }
			?: scripts.firstOrNull { it.contains("window._avsPv") && it.contains("function") }
	}
}
