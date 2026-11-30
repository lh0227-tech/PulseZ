package cc.pulsez.app.wire

/**
 * 流式输出末尾协议标签过滤器（严格 $O(N)$ 增量前缀锁定状态机，纯 Kotlin / 零 Android 依赖）。
 *
 * 拦截并静默剥离：
 * - `[[pz:next_scene]]`（大小写不敏感，置 `sceneAdvanceTriggered = true`）
 * - `[[pz:emo=...|rel=...]]`（兼容已有情绪/关系协议标签，解析 `emotion` / `relation`）
 *
 */
class StreamingSuffixFilter {

    data class Result(
        val cleanText: String,
        val sceneAdvanceTriggered: Boolean,
        val emotion: String?,
        val relation: String?,
    )

    private enum class State {
        IDLE,
        WHITESPACE,
        MATCHING_HEAD,
        INSIDE_TAG,
    }

    private val emitted = StringBuilder()
    private val pending = StringBuilder()
    private var state: State = State.IDLE
    private var headMatchLen: Int = 0
    private var tagBodyStartIndex: Int = 0
    private var pendingSeparatorAfterRemovedTag: Boolean = false

    private var sceneAdvanceTriggered: Boolean = false
    private var emotion: String? = null
    private var relation: String? = null

    /**
     * 消费一段增量输出并返回当前完整、可安全展示给 UI 的文本。
     */
    fun onDelta(chunk: String): String {
        if (chunk.isEmpty()) return emitted.toString()
        for (i in chunk.indices) {
            processChar(chunk[i])
        }
        return emitted.toString()
    }

    /**
     * 流结束收口，处理尾部残留缓存并返回干净正文与解析出的协议状态。
     */
    fun finish(): Result {
        when (state) {
            State.IDLE, State.WHITESPACE -> {
                pending.clear()
            }
            State.MATCHING_HEAD -> {
                if (headMatchLen <= 2) {
                    // 孤立的 "[" 或 "[["，属于正常文本末尾括号，刷入正文不吞字
                    flushPendingToEmitted()
                } else {
                    // 已匹配 "[[p" / "[[pz"，属于被 max_tokens 截断的半截协议头，连同前导空白丢弃
                    pending.clear()
                }
            }
            State.INSIDE_TAG -> {
                // 未闭合的 "[[pz:..."，属于被截断的半截协议标签，直接丢弃且不触发翻页
                pending.clear()
            }
        }
        state = State.IDLE
        headMatchLen = 0
        pendingSeparatorAfterRemovedTag = false
        return Result(
            cleanText = emitted.toString().trim(),
            sceneAdvanceTriggered = sceneAdvanceTriggered,
            emotion = emotion,
            relation = relation,
        )
    }

    private fun processChar(ch: Char) {
        when (state) {
            State.IDLE -> processIdleChar(ch)
            State.WHITESPACE -> {
                when {
                    ch.isWhitespace() -> pending.append(ch)
                    ch == '[' -> {
                        pending.append(ch)
                        headMatchLen = 1
                        state = State.MATCHING_HEAD
                    }
                    else -> {
                        flushPendingToEmitted()
                        state = State.IDLE
                        processIdleChar(ch)
                    }
                }
            }
            State.MATCHING_HEAD -> {
                val expected = PREFIX_HEAD[headMatchLen]
                if (ch.lowercaseChar() == expected) {
                    pending.append(ch)
                    headMatchLen++
                    if (headMatchLen == PREFIX_HEAD.length) {
                        tagBodyStartIndex = pending.length
                        state = State.INSIDE_TAG
                    }
                } else if (headMatchLen == 2 && ch == '[') {
                    // 形如 "...[[[pz:..."：保留最后两个 "[" 作为新头部前缀，其余立即刷出
                    flushPendingRangeToEmitted(0, pending.length - 1)
                    pending.delete(0, pending.length - 1)
                    pending.append('[')
                    headMatchLen = 2
                    state = State.MATCHING_HEAD
                } else {
                    flushPendingToEmitted()
                    headMatchLen = 0
                    state = State.IDLE
                    processIdleChar(ch)
                }
            }
            State.INSIDE_TAG -> {
                if (ch == '\n' || ch == '\r') {
                    flushPendingToEmitted()
                    headMatchLen = 0
                    state = State.IDLE
                    processIdleChar(ch)
                } else {
                    pending.append(ch)
                    val bodyLen = pending.length - tagBodyStartIndex
                    if (bodyLen >= 2 &&
                        pending[pending.length - 2] == ']' &&
                        pending[pending.length - 1] == ']'
                    ) {
                        val inner = pending.substring(tagBodyStartIndex, pending.length - 2).trim()
                        if (handleClosedTag(inner)) {
                            pendingSeparatorAfterRemovedTag = true
                            pending.clear()
                            headMatchLen = 0
                            state = State.IDLE
                        } else {
                            flushPendingToEmitted()
                            headMatchLen = 0
                            state = State.IDLE
                        }
                    } else if (bodyLen > MAX_TAG_BODY_LEN) {
                        flushPendingToEmitted()
                        headMatchLen = 0
                        state = State.IDLE
                    }
                }
            }
        }
    }

    private fun processIdleChar(ch: Char) {
        when {
            ch.isWhitespace() -> {
                pending.append(ch)
                state = State.WHITESPACE
            }
            ch == '[' -> {
                pending.append(ch)
                headMatchLen = 1
                state = State.MATCHING_HEAD
            }
            else -> {
                if (pendingSeparatorAfterRemovedTag) {
                    if (emitted.isNotEmpty() && !emitted[emitted.length - 1].isWhitespace()) {
                        emitted.append('\n')
                    }
                    pendingSeparatorAfterRemovedTag = false
                }
                emitted.append(ch)
            }
        }
    }

    private fun flushPendingToEmitted() {
        flushPendingRangeToEmitted(0, pending.length)
        pending.clear()
    }

    private fun flushPendingRangeToEmitted(start: Int, end: Int) {
        if (start >= end) return
        if (pendingSeparatorAfterRemovedTag) {
            if (emitted.isNotEmpty() &&
                !emitted[emitted.length - 1].isWhitespace() &&
                !pending[start].isWhitespace()
            ) {
                emitted.append('\n')
            }
            pendingSeparatorAfterRemovedTag = false
        }
        emitted.append(pending, start, end)
    }

    private fun handleClosedTag(inner: String): Boolean {
        if (inner.equals(NEXT_SCENE_TAG, ignoreCase = true)) {
            sceneAdvanceTriggered = true
            return true
        }
        return tryApplyEmoRel(inner)
    }

    private fun tryApplyEmoRel(inner: String): Boolean {
        if (inner.isEmpty()) return false
        val parts = inner.split('|')
        var hasValidKey = false
        var parsedEmo: String? = null
        var parsedRel: String? = null
        for (rawPart in parts) {
            val part = rawPart.trim()
            if (part.isEmpty()) continue
            val eqIdx = part.indexOf('=')
            if (eqIdx <= 0) return false
            val key = part.substring(0, eqIdx).trim().lowercase()
            val value = part.substring(eqIdx + 1).trim().lowercase()
            when (key) {
                "emo" -> {
                    hasValidKey = true
                    if (value in EMOTIONS) parsedEmo = value
                }
                "rel" -> {
                    hasValidKey = true
                    if (value in RELATIONS) parsedRel = value
                }
                else -> return false
            }
        }
        if (!hasValidKey) return false
        if (parsedEmo != null) emotion = parsedEmo
        if (parsedRel != null) relation = parsedRel
        return true
    }

    companion object {
        private const val PREFIX_HEAD = "[[pz:"
        private const val NEXT_SCENE_TAG = "next_scene"
        private const val MAX_TAG_BODY_LEN = 64

        private val EMOTIONS = setOf(
            "calm", "happy", "shy", "sad", "angry", "sleepy", "surprised", "smug",
        )
        private val RELATIONS = setOf("distant", "normal", "close", "intimate")
    }
}
