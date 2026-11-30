package cc.pulsez.cardpack

/**
 * Shared safety checks for JSON payloads before full deserialization.
 */
internal object JsonSafety {

    /**
     * Counts maximum `{` / `[` nesting depth without parsing into an AST,
     * protecting against deeply nested JSON bombs (`StackOverflowError`).
     *
     * Respects JSON string literals and backslash escapes.
     *
     * @return observed maximum depth, or -1 if [maxDepth] was exceeded early.
     */
    fun measureDepthOrExceeded(json: String, maxDepth: Int): Int {
        var depth = 0
        var maxObserved = 0
        var inString = false
        var escaped = false
        for (i in 0 until json.length) {
            val c = json[i]
            if (inString) {
                if (escaped) {
                    escaped = false
                } else if (c == '\\') {
                    escaped = true
                } else if (c == '"') {
                    inString = false
                }
                continue
            }
            when (c) {
                '"' -> inString = true
                '{', '[' -> {
                    depth++
                    if (depth > maxDepth) return -1
                    if (depth > maxObserved) maxObserved = depth
                }
                '}', ']' -> {
                    if (depth > 0) depth--
                }
            }
        }
        return maxObserved
    }
}
