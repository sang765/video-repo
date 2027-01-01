package tsuki.site.vi.du

import org.jsoup.Jsoup
import org.jsoup.nodes.Element
import java.util.IdentityHashMap

/**
 * Minimal JavaScript interpreter and DOM/CSS layout emulator for the
 * stream.googleapiscdn.com player page fingerprint script.
 *
 * The page generates a randomized script that builds a detached DOM tree,
 * folds DOM query results and CSS layout offsets into window._avsPv, and
 * transforms the decoy avsToken into window._avsSk. Everything here is pure
 * JVM (no Android or JS engine), so the plugin can compute those values
 * natively.
 */
internal class DuJsException(message: String) : RuntimeException(message)

internal sealed class JsVal {
	data class Num(val v: Double) : JsVal()
	data class Str(val v: String) : JsVal()
	data class Bool(val v: Boolean) : JsVal()
	data class Obj(val host: JsHost) : JsVal()
	data class ListVal(val items: List<JsVal>) : JsVal()
	data class RegexVal(val pattern: String, val flags: String) : JsVal()
	data class Fn(val name: String?, val params: List<String>, val body: List<Stmt>, val closure: Scope) : JsVal()
	object Null : JsVal()
	object Undef : JsVal()
}

internal interface JsHost

internal class JsEnv(
	val document: DomDocument,
	var token: String,
) {
	val windowProps = HashMap<String, JsVal>()
}

// region DOM model

internal sealed class DomNode(val owner: DomDocument?) : JsHost {
	var parent: DomElement? = null
	abstract val nodeName: String
	open val nodeValue: String? get() = null
}

internal class DomText(owner: DomDocument?, val data: String) : DomNode(owner) {
	override val nodeName: String = "#text"
	override val nodeValue: String get() = data
}

internal class DomComment(owner: DomDocument?, val data: String) : DomNode(owner) {
	override val nodeName: String = "#comment"
	override val nodeValue: String get() = data
}

internal class DomElement(owner: DomDocument?, val tagName: String) : DomNode(owner) {
	val attrs = LinkedHashMap<String, String>()
	val children = ArrayList<DomNode>()
	var queryRoot: Element? = null
	var queryMap: IdentityHashMap<Element, DomNode>? = null
	val styleText: String
		get() = children.joinToString("") { if (it is DomText) it.data else "" }

	override val nodeName: String = tagName.uppercase()

	fun className(): String = attrs["class"] ?: ""

	fun setClassName(value: String) {
		if (value.isEmpty()) attrs.remove("class") else attrs["class"] = value
	}

	fun getAttribute(name: String): String? = attrs[name.lowercase()]

	fun setInnerHtml(html: String, doc: DomDocument) {
		children.clear()
		queryRoot = null
		queryMap = null
		val body = Jsoup.parseBodyFragment(html).body()
		val map = IdentityHashMap<Element, DomNode>()
		for (node in body.childNodes()) {
			convertJsoupNode(node, doc, map)?.let {
				it.parent = this
				children.add(it)
			}
		}
		queryRoot = body
		queryMap = map
	}

	fun appendChild(node: DomNode): DomNode {
		node.parent?.children?.remove(node)
		node.parent = this
		children.add(node)
		return node
	}

	fun removeChild(node: DomNode): DomNode {
		if (!children.remove(node)) throw DuJsException("removeChild: not a child")
		node.parent = null
		return node
	}

	fun descendants(): List<DomElement> {
		val out = ArrayList<DomElement>()
		fun walk(node: DomElement) {
			for (child in node.children) {
				if (child is DomElement) {
					out.add(child)
					walk(child)
				}
			}
		}
		walk(this)
		return out
	}

	fun getElementsByTagName(tag: String): List<DomElement> {
		val lower = tag.lowercase()
		val all = descendants()
		return if (lower == "*") all else all.filter { it.tagName.equals(lower, ignoreCase = true) }
	}

	fun querySelectorAll(selector: String): List<DomNode> {
		val root = queryRoot ?: return emptyList()
		val map = queryMap ?: return emptyList()
		return try {
			root.select(selector).mapNotNull { map[it] }
		} catch (_: Exception) {
			emptyList()
		}
	}

	fun classList(): List<String> = className().split(Regex("\\s+")).filter { it.isNotEmpty() }

	fun offsetMetric(metric: String): Int {
		val doc = owner ?: return 0
		return doc.cssLayout().offset(this, metric)
	}
}

private fun convertJsoupNode(
	node: org.jsoup.nodes.Node,
	doc: DomDocument,
	map: IdentityHashMap<Element, DomNode>,
): DomNode? = when (node) {
	is Element -> {
		val el = DomElement(doc, node.tagName())
		for (attr in node.attributes()) {
			el.attrs[attr.key.lowercase()] = attr.value
		}
		for (child in node.childNodes()) {
			convertJsoupNode(child, doc, map)?.let {
				it.parent = el
				el.children.add(it)
			}
		}
		map[node] = el
		el
	}
	is org.jsoup.nodes.TextNode -> DomText(doc, node.wholeText)
	is org.jsoup.nodes.Comment -> DomComment(doc, node.data)
	else -> null
}

internal class DomDocument : JsHost {
	val documentElement = DomElement(this, "html")
	val head = DomElement(this, "head")

	init {
		head.parent = documentElement
		documentElement.children.add(head)
	}

	private var layoutCache: CssLayout? = null
	private var layoutCssSource: String? = null

	fun createElement(tag: String): DomElement = DomElement(this, tag.lowercase())

	fun createTextNode(text: String): DomText = DomText(this, text)

	fun getElementsByTagName(tag: String): List<DomElement> {
		val lower = tag.lowercase()
		if (lower == "head") return listOf(head)
		val out = ArrayList<DomElement>()
		if (lower == "html" || lower == "*") out.add(documentElement)
		out.addAll(documentElement.getElementsByTagName(tag))
		return out
	}

	fun cssLayout(): CssLayout {
		val css = collectCss()
		val cached = layoutCache
		if (cached != null && layoutCssSource == css) return cached
		val parsed = CssLayout.parse(css)
		layoutCache = parsed
		layoutCssSource = css
		return parsed
	}

	private fun collectCss(): String {
		val styles = documentElement.descendants().filter { it.tagName.equals("style", ignoreCase = true) }
		return styles.joinToString("\n") { it.styleText }
	}
}

internal class AttributesHost(val attrs: Map<String, String>) : JsHost

// endregion

// region CSS layout

internal data class CssCompound(val tag: String?, val classes: List<String>) {
	fun matches(el: DomElement): Boolean {
		if (tag != null && !el.tagName.equals(tag, ignoreCase = true)) return false
		if (classes.isNotEmpty()) {
			val own = el.classList().toHashSet()
			for (c in classes) if (c !in own) return false
		}
		return true
	}
}

internal data class CssRule(
	val parts: List<CssCompound>,
	val specificity: Int,
	val order: Int,
	val declarations: Map<String, String>,
)

internal class CssLayout(private val rules: List<CssRule>) {

	fun offset(el: DomElement, metric: String): Int {
		val props = computeProps(el)
		val width = px(props["width"]) ?: 0
		val height = px(props["height"]) ?: 0
		val padding = parsePadding(props["padding"])
		val boxSizing = props["box-sizing"]?.trim()?.lowercase() ?: "content-box"
		val contentW = if (boxSizing == "border-box") width - padding.left - padding.right else width
		val contentH = if (boxSizing == "border-box") height - padding.top - padding.bottom else height
		val offsetWidth = maxOf(0, contentW) + padding.left + padding.right
		val offsetHeight = maxOf(0, contentH) + padding.top + padding.bottom
		val left = px(props["left"]) ?: 0
		val top = px(props["top"]) ?: 0
		return when (metric) {
			"offsetWidth" -> offsetWidth
			"offsetHeight" -> offsetHeight
			"offsetLeft" -> left
			"offsetTop" -> top
			else -> 0
		}
	}

	private fun computeProps(el: DomElement): Map<String, String> {
		val matched = ArrayList<CssRule>()
		for (rule in rules) {
			if (matchesChain(rule.parts, el)) matched.add(rule)
		}
		matched.sortWith(compareBy<CssRule> { it.specificity }.thenBy { it.order })
		val out = HashMap<String, String>()
		for (rule in matched) out.putAll(rule.declarations)
		return out
	}

	private fun matchesChain(parts: List<CssCompound>, el: DomElement): Boolean {
		if (parts.isEmpty()) return false
		if (!parts.last().matches(el)) return false
		var remaining = parts.size - 2
		var current: DomElement? = el.parent
		while (remaining >= 0 && current != null) {
			if (parts[remaining].matches(current)) remaining--
			current = current.parent
		}
		return remaining < 0
	}

	private fun px(value: String?): Int? {
		val text = value?.trim() ?: return null
		if (text == "0") return 0
		val cleaned = text.removeSuffix("px").trim()
		return cleaned.toIntOrNull() ?: cleaned.toDoubleOrNull()?.toInt()
	}

	private fun parsePadding(value: String?): Padding {
		val text = value?.trim() ?: return Padding(0, 0, 0, 0)
		val parts = text.split(Regex("\\s+")).mapNotNull { px(it) }
		return when (parts.size) {
			1 -> Padding(parts[0], parts[0], parts[0], parts[0])
			2 -> Padding(parts[0], parts[1], parts[0], parts[1])
			3 -> Padding(parts[0], parts[1], parts[2], parts[1])
			4 -> Padding(parts[0], parts[1], parts[2], parts[3])
			else -> Padding(0, 0, 0, 0)
		}
	}

	private data class Padding(val top: Int, val right: Int, val bottom: Int, val left: Int)

	companion object {
		fun parse(css: String): CssLayout {
			val rules = ArrayList<CssRule>()
			var order = 0
			for (block in css.split('}')) {
				val brace = block.indexOf('{')
				if (brace < 0) continue
				val selectorText = block.substring(0, brace).trim()
				val declText = block.substring(brace + 1).trim()
				if (selectorText.isEmpty() || declText.isEmpty()) continue
				val declarations = LinkedHashMap<String, String>()
				for (decl in declText.split(';')) {
					val colon = decl.indexOf(':')
					if (colon <= 0) continue
					val name = decl.substring(0, colon).trim().lowercase()
					val value = decl.substring(colon + 1).trim()
					if (name.isNotEmpty()) declarations[name] = value
				}
				for (selector in selectorText.split(',')) {
					val parts = selector.trim().split(Regex("\\s+")).map(::parseCompound)
					if (parts.isEmpty() || parts.any { it.tag == null && it.classes.isEmpty() }) continue
					val specificity = parts.sumOf { it.classes.size } * 1000 + parts.count { it.tag != null }
					rules.add(CssRule(parts, specificity, order++, declarations))
				}
			}
			return CssLayout(rules)
		}

		private fun parseCompound(token: String): CssCompound {
			var tag: String? = null
			val classes = ArrayList<String>()
			var idx = 0
			if (idx < token.length && token[idx] != '.') {
				val start = idx
				while (idx < token.length && token[idx] != '.') idx++
				tag = token.substring(start, idx)
			}
			while (idx < token.length) {
				if (token[idx] == '.') {
					idx++
					val start = idx
					while (idx < token.length && token[idx] != '.') idx++
					val name = token.substring(start, idx)
					if (name.isNotEmpty()) classes.add(name)
				} else {
					idx++
				}
			}
			return CssCompound(tag, classes)
		}
	}
}

// endregion

// region JS tokenizer/parser/evaluator

private enum class TokType { IDENT, NUMBER, STRING, REGEX, PUNCT, EOF }

private data class Token(val type: TokType, val text: String, val num: Double = 0.0, val flags: String = "")

private class Tokenizer(private val src: String) {
	private var pos = 0
	private var lastAllowsRegex = true

	fun tokenize(): List<Token> {
		val out = ArrayList<Token>()
		while (true) {
			skipSpace()
			if (pos >= src.length) {
				out.add(Token(TokType.EOF, ""))
				return out
			}
			val c = src[pos]
			val tok: Token = when {
				c == '"' || c == '\'' -> {
					lastAllowsRegex = false
					Token(TokType.STRING, readString(c))
				}
				c.isDigit() -> {
					lastAllowsRegex = false
					readNumber()
				}
				c.isLetter() || c == '_' || c == '$' -> {
					val ident = readIdent()
					lastAllowsRegex = ident.text in setOf(
						"return", "typeof", "case", "in", "new", "delete", "void", "throw", "else", "do"
					)
					ident
				}
				c == '/' && lastAllowsRegex -> {
					lastAllowsRegex = false
					readRegex()
				}
				else -> {
					val punctuation = readPunct()
					lastAllowsRegex = punctuation.text !in setOf(")", "]", "}", "++", "--")
					punctuation
				}
			}
			out.add(tok)
		}
	}

	private fun skipSpace() {
		while (pos < src.length) {
			val c = src[pos]
			if (c.isWhitespace()) {
				pos++
			} else if (src.startsWith("//", pos)) {
				while (pos < src.length && src[pos] != '\n') pos++
			} else if (src.startsWith("/*", pos)) {
				val end = src.indexOf("*/", pos + 2)
				pos = if (end < 0) src.length else end + 2
			} else {
				break
			}
		}
	}

	private fun readIdent(): Token {
		val start = pos
		while (pos < src.length) {
			val c = src[pos]
			if (c.isLetterOrDigit() || c == '_' || c == '$') pos++ else break
		}
		return Token(TokType.IDENT, src.substring(start, pos))
	}

	private fun readNumber(): Token {
		val start = pos
		if (src.startsWith("0x", pos, ignoreCase = true)) {
			pos += 2
			while (pos < src.length && src[pos].isLetterOrDigit()) pos++
			val text = src.substring(start, pos)
			val value = text.substring(2).toLongOrNull(16)?.toDouble() ?: 0.0
			return Token(TokType.NUMBER, text, value)
		}
		while (pos < src.length && (src[pos].isDigit() || src[pos] == '.')) pos++
		val text = src.substring(start, pos)
		return Token(TokType.NUMBER, text, text.toDoubleOrNull() ?: 0.0)
	}

	private fun readString(quote: Char): String {
		pos++
		val sb = StringBuilder()
		while (pos < src.length) {
			val c = src[pos++]
			if (c == quote) break
			if (c != '\\') {
				sb.append(c)
				continue
			}
			if (pos >= src.length) break
			val esc = src[pos++]
			when (esc) {
				'n' -> sb.append('\n')
				'r' -> sb.append('\r')
				't' -> sb.append('\t')
				'b' -> sb.append('\b')
				'f' -> sb.append('\u000c')
				'v' -> sb.append('\u000b')
				'0' -> sb.append('\u0000')
				'\n' -> Unit
				'x' -> {
					if (pos + 2 <= src.length) {
						val code = src.substring(pos, pos + 2).toIntOrNull(16)
						if (code != null) {
							sb.append(code.toChar())
							pos += 2
						} else {
							sb.append('x')
						}
					}
				}
				'u' -> {
					if (pos < src.length && src[pos] == '{') {
						val end = src.indexOf('}', pos)
						if (end > 0) {
							val code = src.substring(pos + 1, end).toIntOrNull(16)
							if (code != null) {
								sb.appendCodePoint(code)
								pos = end + 1
							} else {
								sb.append('u')
							}
						} else {
							sb.append('u')
						}
					} else if (pos + 4 <= src.length) {
						val code = src.substring(pos, pos + 4).toIntOrNull(16)
						if (code != null) {
							sb.append(code.toChar())
							pos += 4
						} else {
							sb.append('u')
						}
					}
				}
				else -> sb.append(esc)
			}
		}
		return sb.toString()
	}

	private fun readRegex(): Token {
		pos++ // opening slash
		val sb = StringBuilder()
		var inClass = false
		while (pos < src.length) {
			val c = src[pos++]
			if (c == '\\' && pos < src.length) {
				sb.append(c)
				sb.append(src[pos++])
				continue
			}
			if (c == '[') inClass = true else if (c == ']') inClass = false
			if (c == '/' && !inClass) break
			sb.append(c)
		}
		val flagsStart = pos
		while (pos < src.length && src[pos].isLetter()) pos++
		return Token(TokType.REGEX, sb.toString(), flags = src.substring(flagsStart, pos))
	}

	private fun readPunct(): Token {
		val multi = listOf("===", "!==", "==", "!=", "<=", ">=", "&&", "||", "+=", "-=", "*=", "/=", "%=", "++", "--")
		for (op in multi) {
			if (src.startsWith(op, pos)) {
				pos += op.length
				return Token(TokType.PUNCT, op)
			}
		}
		val c = src[pos++]
		return Token(TokType.PUNCT, c.toString())
	}
}

internal sealed class Expr
private data class NumExpr(val value: Double) : Expr()
private data class StrExpr(val value: String) : Expr()
private data class RegexExpr(val pattern: String, val flags: String) : Expr()
private data class IdentExpr(val name: String) : Expr()
private data class MemberExpr(val target: Expr, val name: String) : Expr()
private data class IndexExpr(val target: Expr, val index: Expr) : Expr()
private data class CallExpr(val callee: Expr, val args: List<Expr>) : Expr()
private data class UnaryExpr(val op: String, val operand: Expr) : Expr()
private data class UpdateExpr(val target: Expr, val op: String, val prefix: Boolean) : Expr()
private data class BinaryExpr(val op: String, val left: Expr, val right: Expr) : Expr()
private data class CondExpr(val cond: Expr, val thenExpr: Expr, val elseExpr: Expr) : Expr()
private data class AssignExpr(val target: Expr, val value: Expr) : Expr()
private data class CompoundAssignExpr(val target: Expr, val op: String, val value: Expr) : Expr()
private data class CommaExpr(val left: Expr, val right: Expr) : Expr()

internal sealed class Stmt
private data class VarStmt(val decls: List<Pair<String, Expr?>>) : Stmt()
private data class FunctionStmt(val name: String, val params: List<String>, val body: List<Stmt>) : Stmt()
private data class IfStmt(val cond: Expr, val thenStmt: Stmt?, val elseStmt: Stmt?) : Stmt()
private data class WhileStmt(val cond: Expr, val body: Stmt?) : Stmt()
private data class ForStmt(val init: Stmt?, val cond: Expr?, val update: Expr?, val body: Stmt?) : Stmt()
private data class ReturnStmt(val value: Expr?) : Stmt()
private object BreakStmt : Stmt()
private object ContinueStmt : Stmt()
private data class TryStmt(val tryBody: List<Stmt>, val catchName: String?, val catchBody: List<Stmt>) : Stmt()
private data class BlockStmt(val body: List<Stmt>) : Stmt()
internal data class ExprStmt(val expr: Expr) : Stmt()

private class JsParser(private val tokens: List<Token>) {
	private var pos = 0

	private fun peek(): Token = tokens[pos]
	private fun next(): Token = tokens[pos++]
	private fun isPunct(text: String): Boolean = peek().type == TokType.PUNCT && peek().text == text
	private fun isIdent(text: String): Boolean = peek().type == TokType.IDENT && peek().text == text
	private fun expectPunct(text: String): Token {
		if (!isPunct(text)) throw DuJsException("Expected '$text' at token '${peek().text}'")
		return next()
	}
	private fun expectIdent(): String {
		val tok = peek()
		if (tok.type != TokType.IDENT) throw DuJsException("Expected identifier at '${tok.text}'")
		pos++
		return tok.text
	}

	fun parseProgram(): List<Stmt> {
		val out = ArrayList<Stmt>()
		while (peek().type != TokType.EOF) {
			parseStatement()?.let { out.add(it) }
		}
		return out
	}

	private fun parseStatement(): Stmt? {
		while (isPunct(";")) pos++
		val tok = peek()
		if (tok.type == TokType.PUNCT && tok.text == "{") {
			pos++
			val body = parseStatementsUntilBrace()
			expectPunct("}")
			return BlockStmt(body)
		}
		if (tok.type == TokType.IDENT) {
			when (tok.text) {
				"try" -> return parseTry()
				"var", "let", "const" -> {
					pos++
					val stmt = parseVarDecl()
					if (isPunct(";")) pos++
					return stmt
				}
				"function" -> return parseFunctionDecl()
				"if" -> return parseIf()
				"while" -> return parseWhile()
				"for" -> return parseFor()
				"return" -> return parseReturn()
				"break" -> {
					pos++
					if (isPunct(";")) pos++
					return BreakStmt
				}
				"continue" -> {
					pos++
					if (isPunct(";")) pos++
					return ContinueStmt
				}
			}
		}
		val expr = parseExpression()
		if (isPunct(";")) pos++
		return ExprStmt(expr)
	}

	private fun parseFunctionDecl(): FunctionStmt {
		expectIdent() // function
		val name = expectIdent()
		expectPunct("(")
		val params = ArrayList<String>()
		if (!isPunct(")")) {
			while (true) {
				params.add(expectIdent())
				if (isPunct(",")) {
					pos++
					continue
				}
				break
			}
		}
		expectPunct(")")
		expectPunct("{")
		val body = parseStatementsUntilBrace()
		expectPunct("}")
		return FunctionStmt(name, params, body)
	}

	private fun parseIf(): IfStmt {
		expectIdent() // if
		expectPunct("(")
		val cond = parseExpression()
		expectPunct(")")
		val thenStmt = parseStatement()
		var elseStmt: Stmt? = null
		if (isIdent("else")) {
			pos++
			elseStmt = parseStatement()
		}
		return IfStmt(cond, thenStmt, elseStmt)
	}

	private fun parseWhile(): WhileStmt {
		expectIdent()
		expectPunct("(")
		val cond = parseExpression()
		expectPunct(")")
		val body = parseStatement()
		return WhileStmt(cond, body)
	}

	private fun parseFor(): ForStmt {
		expectIdent()
		expectPunct("(")
		var init: Stmt? = null
		if (!isPunct(";")) {
			if (isIdent("var") || isIdent("let") || isIdent("const")) {
				pos++
				init = parseVarDecl()
			} else {
				init = ExprStmt(parseExpression())
			}
		}
		expectPunct(";")
		var cond: Expr? = null
		if (!isPunct(";")) cond = parseExpression()
		expectPunct(";")
		var update: Expr? = null
		if (!isPunct(")")) update = parseExpression()
		expectPunct(")")
		val body = parseStatement()
		return ForStmt(init, cond, update, body)
	}

	private fun parseReturn(): ReturnStmt {
		expectIdent()
		val value: Expr? = if (isPunct(";") || isPunct("}") || peek().type == TokType.EOF) null else parseExpression()
		if (isPunct(";")) pos++
		return ReturnStmt(value)
	}

	private fun parseTry(): TryStmt {
		expectIdent() // try
		expectPunct("{")
		val tryBody = parseStatementsUntilBrace()
		expectPunct("}")
		if (!isIdent("catch")) {
			val ctx = tokens.subList(maxOf(0, pos - 12), minOf(tokens.size, pos + 4)).joinToString(" ") { it.type.name + ":" + it.text }
			throw DuJsException("Expected catch at token $pos $ctx")
		}
		pos++
		var catchName: String? = null
		if (isPunct("(")) {
			pos++
			catchName = expectIdent()
			expectPunct(")")
		}
		expectPunct("{")
		val catchBody = parseStatementsUntilBrace()
		expectPunct("}")
		return TryStmt(tryBody, catchName, catchBody)
	}

	private fun parseStatementsUntilBrace(): List<Stmt> {
		val out = ArrayList<Stmt>()
		while (!isPunct("}") && peek().type != TokType.EOF) {
			parseStatement()?.let { out.add(it) }
		}
		return out
	}

	private fun parseVarDecl(): VarStmt {
		val decls = ArrayList<Pair<String, Expr?>>()
		while (true) {
			val name = expectIdent()
			val init = if (isPunct("=")) {
				pos++
				parseAssignment()
			} else {
				null
			}
			decls.add(name to init)
			if (isPunct(",")) {
				pos++
				continue
			}
			break
		}
		return VarStmt(decls)
	}

	private fun parseExpression(): Expr {
		var expr = parseAssignment()
		while (isPunct(",")) {
			pos++
			expr = CommaExpr(expr, parseAssignment())
		}
		return expr
	}

	private fun parseAssignment(): Expr {
		val left = parseConditional()
		val tok = peek()
		if (tok.type == TokType.PUNCT && tok.text in setOf("=", "+=", "-=", "*=", "/=", "%=")) {
			pos++
			val right = parseAssignment()
			return if (tok.text == "=") AssignExpr(left, right)
			else CompoundAssignExpr(left, tok.text.removeSuffix("="), right)
		}
		return left
	}

	private fun parseConditional(): Expr {
		val cond = parseLogicalOr()
		if (isPunct("?")) {
			pos++
			val thenExpr = parseAssignment()
			expectPunct(":")
			val elseExpr = parseAssignment()
			return CondExpr(cond, thenExpr, elseExpr)
		}
		return cond
	}

	private fun parseLogicalOr(): Expr {
		var left = parseLogicalAnd()
		while (isPunct("||")) {
			pos++
			left = BinaryExpr("||", left, parseLogicalAnd())
		}
		return left
	}

	private fun parseLogicalAnd(): Expr {
		var left = parseBitOr()
		while (isPunct("&&")) {
			pos++
			left = BinaryExpr("&&", left, parseBitOr())
		}
		return left
	}

	private fun parseBitOr(): Expr {
		var left = parseBitXor()
		while (isPunct("|")) {
			pos++
			left = BinaryExpr("|", left, parseBitXor())
		}
		return left
	}

	private fun parseBitXor(): Expr {
		var left = parseBitAnd()
		while (isPunct("^")) {
			pos++
			left = BinaryExpr("^", left, parseBitAnd())
		}
		return left
	}

	private fun parseBitAnd(): Expr {
		var left = parseEquality()
		while (isPunct("&")) {
			pos++
			left = BinaryExpr("&", left, parseEquality())
		}
		return left
	}

	private fun parseEquality(): Expr {
		var left = parseRelational()
		while (isPunct("===") || isPunct("!==") || isPunct("==") || isPunct("!=")) {
			val op = next().text
			left = BinaryExpr(op, left, parseRelational())
		}
		return left
	}

	private fun parseRelational(): Expr {
		var left = parseAdd()
		while (isPunct("<") || isPunct(">") || isPunct("<=") || isPunct(">=")) {
			val op = next().text
			left = BinaryExpr(op, left, parseAdd())
		}
		return left
	}

	private fun parseAdd(): Expr {
		var left = parseMul()
		while (isPunct("+") || isPunct("-")) {
			val op = next().text
			left = BinaryExpr(op, left, parseMul())
		}
		return left
	}

	private fun parseMul(): Expr {
		var left = parseUnary()
		while (isPunct("*") || isPunct("/") || isPunct("%")) {
			val op = next().text
			left = BinaryExpr(op, left, parseUnary())
		}
		return left
	}

	private fun parseUnary(): Expr {
		if (isPunct("!") || isPunct("-") || isPunct("+") || isPunct("~")) {
			val op = next().text
			return UnaryExpr(op, parseUnary())
		}
		if (isPunct("++") || isPunct("--")) {
			val op = next().text
			return UpdateExpr(parseUnary(), op, prefix = true)
		}
		return parsePostfix()
	}

	private fun parsePostfix(): Expr {
		var expr = parsePrimary()
		while (true) {
			when {
				isPunct(".") -> {
					pos++
					val tok = next()
					if (tok.type != TokType.IDENT) throw DuJsException("Expected property name at '${tok.text}'")
					expr = MemberExpr(expr, tok.text)
				}
				isPunct("[") -> {
					pos++
					val index = parseExpression()
					expectPunct("]")
					expr = IndexExpr(expr, index)
				}
				isPunct("(") -> {
					pos++
					val args = ArrayList<Expr>()
					if (!isPunct(")")) {
						while (true) {
							args.add(parseAssignment())
							if (isPunct(",")) {
								pos++
								continue
							}
							break
						}
					}
					expectPunct(")")
					expr = CallExpr(expr, args)
				}
				isPunct("++") || isPunct("--") -> {
					val op = next().text
					expr = UpdateExpr(expr, op, prefix = false)
				}
				else -> return expr
			}
		}
	}

	private fun parsePrimary(): Expr {
		val tok = peek()
		return when (tok.type) {
			TokType.NUMBER -> {
				pos++
				NumExpr(tok.num)
			}
			TokType.STRING -> {
				pos++
				StrExpr(tok.text)
			}
			TokType.REGEX -> {
				pos++
				RegexExpr(tok.text, tok.flags)
			}
			TokType.IDENT -> {
				pos++
				when (tok.text) {
					"true" -> NumExpr(1.0)
					"false" -> NumExpr(0.0)
					"null" -> IdentExpr("__null__")
					"undefined" -> IdentExpr("__undefined__")
					else -> IdentExpr(tok.text)
				}
			}
			TokType.PUNCT -> {
				if (tok.text == "(") {
					pos++
					val expr = parseExpression()
					expectPunct(")")
					expr
				} else {
					throw DuJsException("Unexpected token '${tok.text}'")
				}
			}
			else -> throw DuJsException("Unexpected end of script")
		}
	}
}

internal class DuJsProgram(private val statements: List<Stmt>) {

	fun run(env: JsEnv) {
		val ev = JsEvaluator(env)
		ev.runProgram(statements)
	}

	companion object {
		fun compile(script: String): DuJsProgram {
			val body = unwrapIife(script)
			val tokens = Tokenizer(body).tokenize()
			val statements = JsParser(tokens).parseProgram()
			return DuJsProgram(statements)
		}

		private fun unwrapIife(script: String): String {
			val trimmed = script.trim()
			val fnIdx = trimmed.indexOf("function")
			if (fnIdx < 0) return trimmed
			val brace = trimmed.indexOf('{', fnIdx)
			if (brace < 0) return trimmed
			val end = findMatchingBrace(trimmed, brace)
			return trimmed.substring(brace + 1, end)
		}

		private fun findMatchingBrace(text: String, openIndex: Int): Int {
			var depth = 0
			var i = openIndex
			while (i < text.length) {
				val c = text[i]
				if (c == '"' || c == '\'') {
					val quote = c
					i++
					while (i < text.length) {
						val ch = text[i]
						if (ch == '\\') {
							i += 2
							continue
						}
						if (ch == quote) break
						i++
					}
				} else if (c == '{') {
					depth++
				} else if (c == '}') {
					depth--
					if (depth == 0) return i
				}
				i++
			}
			throw DuJsException("Unbalanced braces in script")
		}
	}
}

internal class Scope(val parent: Scope?) {
	val vars = HashMap<String, JsVal>()

	fun lookup(name: String): JsVal? = vars[name] ?: parent?.lookup(name)
	fun define(name: String, value: JsVal) {
		vars[name] = value
	}
	fun assign(name: String, value: JsVal): Boolean {
		if (vars.containsKey(name)) {
			vars[name] = value
			return true
		}
		return parent?.assign(name, value) ?: false
	}
}

private class ReturnSignal(val value: JsVal) : RuntimeException(null, null, false, false)
private object BreakSignal : RuntimeException(null, null, false, false)
private object ContinueSignal : RuntimeException(null, null, false, false)

private class DocumentHost(val doc: DomDocument) : JsHost
private class WindowHost(val window: WindowProps) : JsHost
internal class WindowProps(val env: JsEnv)
private class NodePrototypeHost

private class JsEvaluator(private val env: JsEnv) {
	private val global = Scope(null)
	private var scope = global

	private fun windowHost(): WindowHost = WindowHost(WindowProps(env))

	fun runProgram(statements: List<Stmt>) {
		if ("avsToken" !in global.vars) global.define("avsToken", JsVal.Str(env.token))
		for (stmt in statements) execStmt(stmt)
	}

	private fun execStmt(stmt: Stmt) {
		when (stmt) {
			is VarStmt -> {
				for ((name, init) in stmt.decls) {
					scope.define(name, if (init != null) eval(init) else JsVal.Undef)
				}
			}
			is FunctionStmt -> {
				scope.define(stmt.name, JsVal.Fn(stmt.name, stmt.params, stmt.body, scope))
			}
			is BlockStmt -> for (s in stmt.body) execStmt(s)
			is ExprStmt -> eval(stmt.expr)
			is IfStmt -> {
				if (truthy(eval(stmt.cond))) {
					stmt.thenStmt?.let { execStmt(it) }
				} else {
					stmt.elseStmt?.let { execStmt(it) }
				}
			}
			is WhileStmt -> {
				while (truthy(eval(stmt.cond))) {
					try {
						stmt.body?.let { execStmt(it) }
					} catch (_: ContinueSignal) {
						continue
					} catch (_: BreakSignal) {
						break
					}
				}
			}
			is ForStmt -> {
				stmt.init?.let { execStmt(it) }
				while (true) {
					val condition = stmt.cond?.let { truthy(eval(it)) } ?: true
					if (!condition) break
					try {
						stmt.body?.let { execStmt(it) }
					} catch (_: ContinueSignal) {
						// fall through to update
					} catch (_: BreakSignal) {
						break
					}
					stmt.update?.let { eval(it) }
				}
			}
			is ReturnStmt -> throw ReturnSignal(stmt.value?.let { eval(it) } ?: JsVal.Undef)
			is BreakStmt -> throw BreakSignal
			is ContinueStmt -> throw ContinueSignal
			is TryStmt -> {
				try {
					for (s in stmt.tryBody) execStmt(s)
				} catch (e: Throwable) {
					if (e is VirtualMachineError) throw e
					if (e is ReturnSignal || e is BreakSignal || e is ContinueSignal) throw e
					val previous = scope
					scope = Scope(previous)
					if (stmt.catchName != null) scope.define(stmt.catchName, JsVal.Str(e.message ?: "error"))
					try {
						for (s in stmt.catchBody) execStmt(s)
					} finally {
						scope = previous
					}
				}
			}
		}
	}

	private fun eval(expr: Expr): JsVal = when (expr) {
		is NumExpr -> JsVal.Num(expr.value)
		is StrExpr -> JsVal.Str(expr.value)
		is RegexExpr -> JsVal.RegexVal(expr.pattern, expr.flags)
		is IdentExpr -> when (expr.name) {
			"__null__" -> JsVal.Null
			"__undefined__" -> JsVal.Undef
			"document" -> JsVal.Obj(DocumentHost(env.document))
			"window" -> JsVal.Obj(windowHost())
			else -> scope.lookup(expr.name) ?: env.windowProps[expr.name] ?: JsVal.Undef
		}
		is MemberExpr -> getMember(eval(expr.target), expr.name)
		is IndexExpr -> getIndex(eval(expr.target), eval(expr.index))
		is CallExpr -> evalCall(expr)
		is UnaryExpr -> evalUnary(expr)
		is UpdateExpr -> evalUpdate(expr)
		is BinaryExpr -> evalBinary(expr)
		is CondExpr -> if (truthy(eval(expr.cond))) eval(expr.thenExpr) else eval(expr.elseExpr)
		is AssignExpr -> {
			val value = eval(expr.value)
			writeTarget(expr.target, value)
			value
		}
		is CompoundAssignExpr -> {
			val current = readTarget(expr.target)
			val rhs = eval(expr.value)
			val result = binaryOp(expr.op, current, rhs)
			writeTarget(expr.target, result)
			result
		}
		is CommaExpr -> {
			eval(expr.left)
			eval(expr.right)
		}
	}

	private fun readTarget(target: Expr): JsVal = when (target) {
		is IdentExpr -> scope.lookup(target.name) ?: env.windowProps[target.name] ?: JsVal.Undef
		is MemberExpr -> getMember(eval(target.target), target.name)
		is IndexExpr -> getIndex(eval(target.target), eval(target.index))
		else -> throw DuJsException("Unsupported assignment target")
	}

	private fun writeTarget(target: Expr, value: JsVal) {
		when (target) {
			is IdentExpr -> {
				if (!scope.assign(target.name, value)) global.define(target.name, value)
			}
			is MemberExpr -> setMember(eval(target.target), target.name, value)
			is IndexExpr -> throw DuJsException("Unsupported indexed assignment")
			else -> throw DuJsException("Unsupported assignment target")
		}
	}

	private fun evalCall(expr: CallExpr): JsVal {
		val callee = expr.callee
		val args = expr.args.map { eval(it) }
		if (callee is IdentExpr) {
			val value = scope.lookup(callee.name) ?: env.windowProps[callee.name]
			if (value is JsVal.Fn) return callUserFunction(value, args)
			return when (callee.name) {
				"atob" -> JsVal.Str(atob(jsString(args.getOrNull(0) ?: JsVal.Undef)))
				"btoa" -> JsVal.Str(btoa(jsString(args.getOrNull(0) ?: JsVal.Undef)))
				else -> throw DuJsException("Unknown function ${callee.name}")
			}
		}
		if (callee is MemberExpr) {
			val receiver = eval(callee.target)
			return callMethod(receiver, callee.name, args)
		}
		throw DuJsException("Unsupported call expression")
	}

	private fun callUserFunction(fn: JsVal.Fn, args: List<JsVal>): JsVal {
		val previous = scope
		scope = Scope(fn.closure)
		for ((i, name) in fn.params.withIndex()) {
			scope.define(name, args.getOrNull(i) ?: JsVal.Undef)
		}
		return try {
			for (s in fn.body) execStmt(s)
			JsVal.Undef
		} catch (r: ReturnSignal) {
			r.value
		} finally {
			scope = previous
		}
	}

	private fun evalUnary(expr: UnaryExpr): JsVal {
		val value = eval(expr.operand)
		return when (expr.op) {
			"!" -> JsVal.Bool(!truthy(value))
			"-" -> JsVal.Num(-toNumber(value))
			"+" -> JsVal.Num(toNumber(value))
			"~" -> JsVal.Num(toNumber(value).toLong().inv().toDouble())
			else -> throw DuJsException("Unsupported unary ${expr.op}")
		}
	}

	private fun evalUpdate(expr: UpdateExpr): JsVal {
		val old = readTarget(expr.target)
		val num = toNumber(old)
		val updated = if (expr.op == "++") num + 1.0 else num - 1.0
		writeTarget(expr.target, JsVal.Num(updated))
		return if (expr.prefix) JsVal.Num(updated) else JsVal.Num(num)
	}

	private fun evalBinary(expr: BinaryExpr): JsVal {
		if (expr.op == "||") {
			val left = eval(expr.left)
			return if (truthy(left)) left else eval(expr.right)
		}
		if (expr.op == "&&") {
			val left = eval(expr.left)
			return if (!truthy(left)) left else eval(expr.right)
		}
		return binaryOp(expr.op, eval(expr.left), eval(expr.right))
	}

	private fun binaryOp(op: String, left: JsVal, right: JsVal): JsVal = when (op) {
		"+" -> {
			if (left is JsVal.Str || right is JsVal.Str) JsVal.Str(jsString(left) + jsString(right))
			else JsVal.Num(toNumber(left) + toNumber(right))
		}
		"-" -> JsVal.Num(toNumber(left) - toNumber(right))
		"*" -> JsVal.Num(toNumber(left) * toNumber(right))
		"/" -> JsVal.Num(toNumber(left) / toNumber(right))
		"%" -> {
			val a = toNumber(left)
			val b = toNumber(right)
			JsVal.Num(a - kotlin.math.truncate(a / b) * b)
		}
		"^" -> JsVal.Num((toNumber(left).toLong() xor toNumber(right).toLong()).toDouble())
		"|" -> JsVal.Num((toNumber(left).toLong() or toNumber(right).toLong()).toDouble())
		"&" -> JsVal.Num((toNumber(left).toLong() and toNumber(right).toLong()).toDouble())
		"===" -> JsVal.Bool(strictEquals(left, right))
		"!==" -> JsVal.Bool(!strictEquals(left, right))
		"==" -> JsVal.Bool(looseEquals(left, right))
		"!=" -> JsVal.Bool(!looseEquals(left, right))
		"<" -> JsVal.Bool(compareValues(left, right) < 0)
		">" -> JsVal.Bool(compareValues(left, right) > 0)
		"<=" -> JsVal.Bool(compareValues(left, right) <= 0)
		">=" -> JsVal.Bool(compareValues(left, right) >= 0)
		else -> throw DuJsException("Unsupported binary $op")
	}

	private fun strictEquals(a: JsVal, b: JsVal): Boolean = when {
		a is JsVal.Num && b is JsVal.Num -> a.v == b.v
		a is JsVal.Str && b is JsVal.Str -> a.v == b.v
		a is JsVal.Bool && b is JsVal.Bool -> a.v == b.v
		a is JsVal.Null && b is JsVal.Null -> true
		a is JsVal.Undef && b is JsVal.Undef -> true
		else -> a === b
	}

	private fun looseEquals(a: JsVal, b: JsVal): Boolean {
		if (a is JsVal.Null && b is JsVal.Undef || a is JsVal.Undef && b is JsVal.Null) return true
		if (strictEquals(a, b)) return true
		return jsString(a) == jsString(b)
	}

	private fun compareValues(a: JsVal, b: JsVal): Int {
		if (a is JsVal.Str && b is JsVal.Str) return a.v.compareTo(b.v)
		return toNumber(a).compareTo(toNumber(b))
	}

	private fun getMember(obj: JsVal, name: String): JsVal {
		when (obj) {
			is JsVal.Str -> if (name == "length") return JsVal.Num(obj.v.length.toDouble())
			is JsVal.ListVal -> if (name == "length") return JsVal.Num(obj.items.size.toDouble())
			is JsVal.Num -> return when (name) {
				"toString" -> JsVal.Fn("toString", emptyList(), emptyList(), global) // handled specially below
				else -> JsVal.Undef
			}
			is JsVal.Obj -> return getHostMember(obj.host, name)
			else -> {}
		}
		val host = (obj as? JsVal.Obj)?.host ?: throw DuJsException("Property '$name' on non-object")
		return getHostMember(host, name)
	}

	private fun getHostMember(host: JsHost, name: String): JsVal = when (host) {
		is DomElement -> when (name) {
			"childNodes" -> JsVal.ListVal(host.children.map { JsVal.Obj(it) })
			"firstChild" -> host.children.firstOrNull()?.let { JsVal.Obj(it) } ?: JsVal.Null
			"nodeName" -> JsVal.Str(host.nodeName)
			"nodeValue" -> JsVal.Null
			"className" -> JsVal.Str(host.className())
			"attributes" -> JsVal.Obj(AttributesHost(host.attrs))
			"innerHTML" -> JsVal.Str("")
			"offsetWidth", "offsetHeight", "offsetLeft", "offsetTop" ->
				JsVal.Num(host.offsetMetric(name).toDouble())
			"parentNode" -> host.parent?.let { JsVal.Obj(it) } ?: JsVal.Null
			"tagName" -> JsVal.Str(host.tagName.uppercase())
			else -> JsVal.Undef
		}
		is DomText -> when (name) {
			"nodeName" -> JsVal.Str(host.nodeName)
			"nodeValue" -> JsVal.Str(host.data)
			"firstChild" -> JsVal.Null
			"childNodes" -> JsVal.ListVal(emptyList())
			"parentNode" -> host.parent?.let { JsVal.Obj(it) } ?: JsVal.Null
			else -> JsVal.Undef
		}
		is DomComment -> when (name) {
			"nodeName" -> JsVal.Str(host.nodeName)
			"nodeValue" -> JsVal.Str(host.data)
			"firstChild" -> JsVal.Null
			"childNodes" -> JsVal.ListVal(emptyList())
			"parentNode" -> host.parent?.let { JsVal.Obj(it) } ?: JsVal.Null
			else -> JsVal.Undef
		}
		is AttributesHost -> if (name == "length") JsVal.Num(host.attrs.size.toDouble()) else JsVal.Undef
		is DocumentHost -> if (name == "documentElement") JsVal.Obj(host.doc.documentElement) else JsVal.Undef
		is WindowHost -> host.window.env.windowProps[name] ?: JsVal.Undef
		else -> JsVal.Undef
	}

	private fun setMember(obj: JsVal, name: String, value: JsVal) {
		val host = (obj as? JsVal.Obj)?.host ?: throw DuJsException("Assignment on non-object")
		when (host) {
			is DomElement -> when (name) {
				"innerHTML" -> host.setInnerHtml(jsString(value), env.document)
				"className" -> host.setClassName(jsString(value))
				else -> throw DuJsException("Unsupported element setter $name")
			}
			is WindowHost -> host.window.env.windowProps[name] = value
			else -> throw DuJsException("Unsupported setter $name")
		}
	}

	private fun getIndex(obj: JsVal, index: JsVal): JsVal {
		val idx = toNumber(index).toInt()
		return when (obj) {
			is JsVal.Str -> if (idx in obj.v.indices) JsVal.Str(obj.v[idx].toString()) else JsVal.Undef
			is JsVal.ListVal -> obj.items.getOrNull(idx) ?: JsVal.Undef
			else -> throw DuJsException("Index on non-list")
		}
	}

	private fun callMethod(receiver: JsVal, name: String, args: List<JsVal>): JsVal {
		if (receiver is JsVal.Num) {
			if (name == "toString") {
				val radix = (args.getOrNull(0) as? JsVal.Num)?.v?.toInt() ?: 10
				return JsVal.Str(java.lang.Long.toString(receiver.v.toLong(), radix))
			}
			throw DuJsException("Unsupported number method $name")
		}
		if (receiver is JsVal.Str) {
			return when (name) {
				"charCodeAt" -> {
					val idx = (args.getOrNull(0) as? JsVal.Num)?.v?.toInt() ?: 0
					if (idx !in receiver.v.indices) JsVal.Num(Double.NaN)
					else JsVal.Num(receiver.v[idx].code.toDouble())
				}
				"charAt" -> {
					val idx = (args.getOrNull(0) as? JsVal.Num)?.v?.toInt() ?: 0
					JsVal.Str(if (idx in receiver.v.indices) receiver.v[idx].toString() else "")
				}
				"indexOf" -> {
					val needle = jsString(args.getOrNull(0) ?: JsVal.Undef)
					val from = (args.getOrNull(1) as? JsVal.Num)?.v?.toInt() ?: 0
					JsVal.Num(receiver.v.indexOf(needle, from.coerceAtLeast(0)).toDouble())
				}
				"substring" -> {
					val start = ((args.getOrNull(0) as? JsVal.Num)?.v?.toInt() ?: 0).coerceIn(0, receiver.v.length)
					val endArg = (args.getOrNull(1) as? JsVal.Num)?.v?.toInt() ?: receiver.v.length
					val end = endArg.coerceIn(0, receiver.v.length)
					val a = minOf(start, end)
					val b = maxOf(start, end)
					JsVal.Str(receiver.v.substring(a, b))
				}
				"split" -> {
					val sep = jsString(args.getOrNull(0) ?: JsVal.Undef)
					if (sep.isEmpty()) {
						JsVal.ListVal(receiver.v.map { JsVal.Str(it.toString()) })
					} else {
						JsVal.ListVal(receiver.v.split(sep).map { JsVal.Str(it) })
					}
				}
				"replace" -> {
					val pattern = args.getOrNull(0) ?: JsVal.Undef
					val replacement = jsString(args.getOrNull(1) ?: JsVal.Undef)
					JsVal.Str(jsReplace(receiver.v, pattern, replacement))
				}
				"toString" -> JsVal.Str(receiver.v)
				else -> throw DuJsException("Unsupported string method $name")
			}
		}
		val host = (receiver as? JsVal.Obj)?.host ?: throw DuJsException("Method $name on non-object")
		return when (host) {
			is DocumentHost -> when (name) {
				"createElement" -> {
					val tag = jsString(args.getOrNull(0) ?: throw DuJsException("createElement needs string"))
					JsVal.Obj(host.doc.createElement(tag))
				}
				"createTextNode" -> {
					val text = jsString(args.getOrNull(0) ?: throw DuJsException("createTextNode needs string"))
					JsVal.Obj(host.doc.createTextNode(text))
				}
				"getElementsByTagName" -> {
					val tag = jsString(args.getOrNull(0) ?: throw DuJsException("getElementsByTagName needs string"))
					JsVal.ListVal(host.doc.getElementsByTagName(tag).map { JsVal.Obj(it) })
				}
				"querySelectorAll" -> {
					val selector = jsString(args.getOrNull(0) ?: throw DuJsException("querySelectorAll needs string"))
					JsVal.ListVal(emptyList())
				}
				else -> throw DuJsException("Unsupported document method $name")
			}
			is DomElement -> when (name) {
				"appendChild" -> {
					val child = ((args.getOrNull(0) as? JsVal.Obj)?.host as? DomNode)
						?: throw DuJsException("appendChild needs node")
					JsVal.Obj(host.appendChild(child))
				}
				"removeChild" -> {
					val child = ((args.getOrNull(0) as? JsVal.Obj)?.host as? DomNode)
						?: throw DuJsException("removeChild needs node")
					JsVal.Obj(host.removeChild(child))
				}
				"getElementsByTagName" -> {
					val tag = jsString(args.getOrNull(0) ?: throw DuJsException("getElementsByTagName needs string"))
					JsVal.ListVal(host.getElementsByTagName(tag).map { JsVal.Obj(it) })
				}
				"querySelectorAll" -> {
					val selector = jsString(args.getOrNull(0) ?: throw DuJsException("querySelectorAll needs string"))
					JsVal.ListVal(host.querySelectorAll(selector).map { JsVal.Obj(it) })
				}
				"getAttribute" -> {
					val attrName = jsString(args.getOrNull(0) ?: throw DuJsException("getAttribute needs string"))
					host.getAttribute(attrName)?.let { JsVal.Str(it) } ?: JsVal.Null
				}
				else -> throw DuJsException("Unsupported element method $name")
			}
			else -> throw DuJsException("Unsupported method $name")
		}
	}

	private fun jsReplace(input: String, pattern: JsVal, replacement: String): String {
		if (pattern is JsVal.RegexVal) {
			val regex = Regex(pattern.pattern.replace("\\/", "/"))
			return if ('g' in pattern.flags) regex.replace(input, replacement)
			else regex.replaceFirst(input, replacement)
		}
		val needle = jsString(pattern)
		if (needle.isEmpty()) return input
		val idx = input.indexOf(needle)
		return if (idx < 0) input else input.substring(0, idx) + replacement + input.substring(idx + needle.length)
	}

	private fun atob(input: String): String {
		val bytes = DuCrypto.Base64Std.decode(input)
		val sb = StringBuilder(bytes.size)
		for (b in bytes) sb.append((b.toInt() and 0xff).toChar())
		return sb.toString()
	}

	private fun btoa(input: String): String {
		val bytes = ByteArray(input.length) { i -> (input[i].code and 0xff).toByte() }
		return DuCrypto.Base64Std.encode(bytes)
	}

	private fun truthy(value: JsVal): Boolean = when (value) {
		is JsVal.Num -> value.v != 0.0 && !value.v.isNaN()
		is JsVal.Str -> value.v.isNotEmpty()
		is JsVal.Bool -> value.v
		JsVal.Null, JsVal.Undef -> false
		else -> true
	}

	private fun toNumber(value: JsVal): Double = when (value) {
		is JsVal.Num -> value.v
		is JsVal.Bool -> if (value.v) 1.0 else 0.0
		is JsVal.Str -> value.v.trim().toDoubleOrNull() ?: if (value.v.isEmpty()) 0.0 else Double.NaN
		JsVal.Null -> 0.0
		JsVal.Undef -> Double.NaN
		else -> Double.NaN
	}

	private fun jsString(value: JsVal): String = when (value) {
		is JsVal.Str -> value.v
		is JsVal.Num -> {
			val d = value.v
			if (!d.isNaN() && d == kotlin.math.floor(d) && kotlin.math.abs(d) < 1e15) {
				d.toLong().toString()
			} else {
				d.toString()
			}
		}
		is JsVal.Bool -> if (value.v) "true" else "false"
		JsVal.Null -> "null"
		JsVal.Undef -> "undefined"
		else -> "[object Object]"
	}
}

// endregion