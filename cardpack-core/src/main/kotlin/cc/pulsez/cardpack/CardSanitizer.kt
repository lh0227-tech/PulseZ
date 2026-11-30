package cc.pulsez.cardpack

/**
 * Security sanitizer, macro processor, and plain-text summary extractor for Character Cards & Lorebooks.
 *
 * - Expands character and user macros and removes hidden comments and decorators before text is used.
 * - Removes active HTML elements, event handlers, scriptable/data URLs, and remote images.
 */
object CardSanitizer {

    // Dangerous block elements (entire tag + inner content removed)
    private val DANGEROUS_BLOCK_REGEX = Regex(
        """<\s*(script|style|iframe|object|embed|svg|form|picture)\b[^>]*>[\s\S]*?<\s*/\s*\1\s*>""",
        setOf(RegexOption.IGNORE_CASE),
    )

    // Self-closing or dangling dangerous tags + external <img> / <picture> / <source> / <meta> / <link> / <base>
    private val DANGEROUS_SINGLE_TAG_REGEX = Regex(
        """<\s*/?\s*(script|style|iframe|object|embed|img|picture|source|svg|form|input|link|meta|base)\b[^>]*>""",
        setOf(RegexOption.IGNORE_CASE),
    )

    // Inline HTML event handlers like onclick="..." or onerror='...' or onload=fn()
    private val INLINE_EVENT_ATTR_REGEX = Regex(
        """\s+on[a-z]+\s*=\s*(?:"[^"]*"|'[^']*'|[^\s>]+)""",
        setOf(RegexOption.IGNORE_CASE),
    )

    // srcset attributes on any remaining tags (e.g. srcset="https://...")
    private val SRCSET_ATTR_REGEX = Regex(
        """\s*\bsrcset\s*=\s*(?:"[^"]*"|'[^']*'|[^\s>]+)""",
        setOf(RegexOption.IGNORE_CASE),
    )

    // HTML numeric / URI-relevant named entities used to obfuscate javascript: / data:
    private val NUMERIC_HTML_ENTITY_REGEX = Regex("""&#(?:x([0-9a-fA-F]+)|([0-9]+));?""")
    private val NAMED_URI_HTML_ENTITY_REGEX = Regex("""&(amp|colon|tab|newline);""", RegexOption.IGNORE_CASE)
    private const val MAX_ENTITY_DECODE_ROUNDS = 4

    // Obfuscated or plain javascript: pseudo-protocol
    private val JAVASCRIPT_URI_REGEX = Regex(
        """j\s*a\s*v\s*a\s*s\s*c\s*r\s*i\s*p\s*t\s*:[^\s"'<>)]*""",
        setOf(RegexOption.IGNORE_CASE),
    )

    // data: URIs with MIME prefix (e.g. data:text/html;base64,... or data:image/svg+xml,...)
    private val DATA_URI_REGEX = Regex(
        """data\s*:\s*[a-z0-9.+-]+/[a-z0-9.+-]+(?:\s*;[^,\s"'<>)]*)*,[^\s"'<>)]*""",
        setOf(RegexOption.IGNORE_CASE),
    )

    // Markdown remote or data-URI image syntax: ![alt](https://...) / ![alt](http://...) / ![alt](//...) / ![alt](data:...)
    private val REMOTE_MARKDOWN_IMAGE_REGEX = Regex(
        """!\[([^\]]*)\]\(\s*(?:https?:|//|data:)[^)]*\)""",
        setOf(RegexOption.IGNORE_CASE),
    )

    // Generic HTML tag stripper (for plain-text summary extraction)
    private val ANY_HTML_TAG_REGEX = Regex("""<[^>]+>""")

    // Macros
    private val CHAR_MACRO_REGEX = Regex("""\{\{\s*char\s*\}\}|<BOT>|<char>""", RegexOption.IGNORE_CASE)
    private val USER_MACRO_REGEX = Regex("""\{\{\s*user\s*\}\}|<USER>""", RegexOption.IGNORE_CASE)
    private val ORIGINAL_MACRO_REGEX = Regex("""\{\{\s*original\s*\}\}""", RegexOption.IGNORE_CASE)
    private val COMMENT_MACRO_REGEX = Regex(
        """\{\{\s*(?://[\s\S]*?|comment\s*:[\s\S]*?)\}\}""",
        RegexOption.IGNORE_CASE,
    )
    private val HIDDEN_KEY_MACRO_REGEX = Regex(
        """\{\{\s*hidden_key\s*:[\s\S]*?\}\}""",
        RegexOption.IGNORE_CASE,
    )
    private val START_TAG_REGEX = Regex("""<START>""", RegexOption.IGNORE_CASE)

    // Markdown cleanup for summary
    private val MD_LINK_REGEX = Regex("""\[([^\]]+)\]\([^)]*\)""")
    private val MD_HEADING_OR_QUOTE_REGEX = Regex("""^\s*(?:#{1,6}\s*|>\s*|[-*+]\s+|\d+\.\s+)""", RegexOption.MULTILINE)
    private val MD_DECORATION_REGEX = Regex("""(\*\*|__|~~|\*|_|`)""")
    private val MULTI_SPACE_REGEX = Regex("""[ \t]+""")
    private val MULTI_NEWLINE_REGEX = Regex("""\n{3,}""")

    /**
     * Strips dangerous HTML tags (`<script>`, `<style>`, `<iframe>`, `<object>`, `<embed>`, `<picture>`,
     * `<source>`, etc.), inline `on*=` handlers, `srcset=` attributes, `javascript:` / `data:` URIs
     * (including HTML entity-encoded bypasses), `<img>` tags, and external Markdown images.
     */
    fun sanitizeHtmlAndScripts(text: String): String {
        if (text.isEmpty()) return text
        var result = decodeUriHtmlEntities(text)
        // Loop block removal to handle nested obfuscated tags like <scr<script>ipt>...</script>
        repeat(3) {
            val next = DANGEROUS_BLOCK_REGEX.replace(result, "")
            if (next == result) return@repeat
            result = next
        }
        result = DANGEROUS_SINGLE_TAG_REGEX.replace(result, "")
        result = REMOTE_MARKDOWN_IMAGE_REGEX.replace(result) { match ->
            val alt = match.groupValues[1].trim()
            if (alt.isNotEmpty()) alt else ""
        }
        result = INLINE_EVENT_ATTR_REGEX.replace(result, "")
        result = SRCSET_ATTR_REGEX.replace(result, "")
        result = JAVASCRIPT_URI_REGEX.replace(result, "")
        result = DATA_URI_REGEX.replace(result, "")
        return result
    }

    private fun decodeUriHtmlEntities(text: String): String {
        var result = text
        // Converge nested entity encodings (e.g. &#38;#38;#58; or &amp;colon;) with a bounded loop.
        for (round in 0 until MAX_ENTITY_DECODE_ROUNDS) {
            if (!result.contains('&')) break
            var next = NAMED_URI_HTML_ENTITY_REGEX.replace(result) { match ->
                when (match.groupValues[1].lowercase()) {
                    "amp" -> "&"
                    "colon" -> ":"
                    "tab" -> "\t"
                    "newline" -> "\n"
                    else -> match.value
                }
            }
            next = NUMERIC_HTML_ENTITY_REGEX.replace(next) { match ->
                val hex = match.groupValues[1]
                val dec = match.groupValues[2]
                val codePoint = if (hex.isNotEmpty()) hex.toIntOrNull(16) else dec.toIntOrNull(10)
                when {
                    codePoint == null || codePoint <= 0 || codePoint > 0x10FFFF -> ""
                    codePoint in 0xD800..0xDFFF -> ""
                    codePoint == 9 || codePoint == 10 || codePoint == 13 -> codePoint.toChar().toString()
                    codePoint < 0x20 || codePoint == 0x7F -> ""
                    else -> String(Character.toChars(codePoint))
                }
            }
            if (next == result) break
            result = next
        }
        return result
    }

    /**
     * Replaces `{{char}}`/`<BOT>`/`<char>` (using [nickname] when non-blank, otherwise [charName]),
     * `{{user}}`/`<USER>`, and `{{original}}`.
     */
    fun replaceMacros(
        text: String,
        charName: String,
        userName: String = "你",
        originalText: String = "",
        nickname: String? = null,
    ): String {
        if (text.isEmpty()) return text
        val effectiveChar = nickname?.takeIf { it.isNotBlank() } ?: charName
        var result = text
        if (effectiveChar.isNotEmpty()) {
            result = CHAR_MACRO_REGEX.replace(result) { effectiveChar }
        }
        if (userName.isNotEmpty()) {
            result = USER_MACRO_REGEX.replace(result) { userName }
        }
        result = ORIGINAL_MACRO_REGEX.replace(result) { originalText }
        return result
    }

    /**
     * Strips V3 comment macros (`{{// ...}}`, `{{comment:...}}`), hidden keyword macros
     * (`{{hidden_key:...}}`), and leading lorebook `@@` / `@@@` decorator lines before sending to an AI.
     */
    fun stripPromptDirectives(text: String, stripLeadingDecorators: Boolean = true): String {
        if (text.isEmpty()) return text
        var result = text
        result = COMMENT_MACRO_REGEX.replace(result, "")
        result = HIDDEN_KEY_MACRO_REGEX.replace(result, "")
        if (stripLeadingDecorators) {
            result = stripLeadingDecoratorLines(result)
        }
        return result.trim()
    }

    /**
     * Full sanitization pipeline for text going into an AI prompt:
     * strips dangerous HTML/scripts, strips V3 comment/hidden macros and `@@`/`@@@` decorators,
     * and replaces character/user/original macros.
     */
    fun prepareForPrompt(
        text: String,
        charName: String,
        userName: String = "你",
        originalText: String = "",
        nickname: String? = null,
        stripLeadingDecorators: Boolean = true,
    ): String {
        val sanitized = sanitizeHtmlAndScripts(text)
        val noDirectives = stripPromptDirectives(sanitized, stripLeadingDecorators = stripLeadingDecorators)
        // 先清洗宏参数与指令，并在宏展开后再次清洗，避免展开内容重新引入未处理的指令。
        val cleanCharName = stripPromptDirectives(sanitizeHtmlAndScripts(charName), stripLeadingDecorators = true)
        val cleanUserName = stripPromptDirectives(sanitizeHtmlAndScripts(userName), stripLeadingDecorators = true)
        val cleanOriginalText = stripPromptDirectives(sanitizeHtmlAndScripts(originalText), stripLeadingDecorators = true)
        val cleanNickname = nickname?.let {
            stripPromptDirectives(sanitizeHtmlAndScripts(it), stripLeadingDecorators = true)
        }
        val replaced = replaceMacros(
            text = noDirectives,
            charName = cleanCharName,
            userName = cleanUserName,
            originalText = cleanOriginalText,
            nickname = cleanNickname,
        )
        val postSanitized = sanitizeHtmlAndScripts(replaced)
        return stripPromptDirectives(postSanitized, stripLeadingDecorators = stripLeadingDecorators).trim()
    }

    /**
     * Extracts a clean, plain-text summary (at most 2 concise lines) for waterfall character cards.
     *
     * Strips HTML, scripts, V3 comment/hidden macros, `@@` decorators, `<START>`, and Markdown syntax,
     * and replaces `{{char}}` / `{{user}}` cleanly. Truncates with `……`.
     */
    fun extractCleanSummary(
        description: String,
        personality: String = "",
        scenario: String = "",
        charName: String = "",
        nickname: String? = null,
        userName: String = "你",
        maxLength: Int = 96,
    ): String {
        val source = sequenceOf(description, personality, scenario)
            .firstOrNull { it.isNotBlank() }
            ?: return ""

        val cleanCharName = stripPromptDirectives(sanitizeHtmlAndScripts(charName), stripLeadingDecorators = true)
        val cleanNickname = nickname?.let {
            stripPromptDirectives(sanitizeHtmlAndScripts(it), stripLeadingDecorators = true)
        }
        val cleanUserName = stripPromptDirectives(sanitizeHtmlAndScripts(userName), stripLeadingDecorators = true)
        val effectiveChar = cleanNickname?.takeIf { it.isNotBlank() }
            ?: cleanCharName.takeIf { it.isNotBlank() }
            ?: "TA"

        var text = sanitizeHtmlAndScripts(source)
        text = stripPromptDirectives(text, stripLeadingDecorators = true)
        text = ANY_HTML_TAG_REGEX.replace(text, " ")
        text = START_TAG_REGEX.replace(text, " ")
        text = replaceMacros(
            text = text,
            charName = effectiveChar,
            userName = cleanUserName,
            nickname = cleanNickname,
        )
        text = sanitizeHtmlAndScripts(text)
        text = stripPromptDirectives(text, stripLeadingDecorators = true)
        text = ANY_HTML_TAG_REGEX.replace(text, " ")
        text = MD_LINK_REGEX.replace(text) { it.groupValues[1] }
        text = MD_HEADING_OR_QUOTE_REGEX.replace(text, "")
        text = MD_DECORATION_REGEX.replace(text, "")

        val lines = text
            .replace("\r\n", "\n")
            .replace('\r', '\n')
            .lineSequence()
            .map { MULTI_SPACE_REGEX.replace(it, " ").trim() }
            .filter { it.isNotEmpty() }
            .take(2)
            .toList()

        if (lines.isEmpty()) return ""
        val joined = MULTI_NEWLINE_REGEX.replace(lines.joinToString("\n"), "\n")
        if (joined.length <= maxLength) return joined
        val keep = (maxLength - 2).coerceAtLeast(1)
        return joined.take(keep).trimEnd() + "……"
    }

    /** Convenience overload extracting a clean 2-line summary directly from [card]. */
    fun extractCleanSummary(
        card: OpenCard,
        userName: String = "你",
        maxLength: Int = 96,
    ): String = extractCleanSummary(
        description = card.description,
        personality = card.personality,
        scenario = card.scenario,
        charName = card.name,
        nickname = card.nickname,
        userName = userName,
        maxLength = maxLength,
    )

    private fun stripLeadingDecoratorLines(text: String): String {
        val normalized = text.replace("\r\n", "\n").replace('\r', '\n')
        val lines = normalized.split('\n')
        var idx = 0
        while (idx < lines.size) {
            val trimmed = lines[idx].trimStart()
            if (trimmed.startsWith("@@")) {
                idx++
            } else if (trimmed.isEmpty() && idx > 0) {
                idx++
            } else {
                break
            }
        }
        if (idx == 0) return text
        return lines.subList(idx, lines.size).joinToString("\n")
    }
}
