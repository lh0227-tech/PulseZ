package cc.pulsez.app.script

import android.content.ContentResolver
import android.net.Uri
import android.provider.OpenableColumns
import android.util.Xml
import cc.pulsez.app.importer.CharsetDetector
import cc.pulsez.app.importer.DecodeResult
import cc.pulsez.app.importer.deepseek.ZipMagic
import cc.pulsez.app.importer.withoutBom
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import org.xmlpull.v1.XmlPullParser
import org.xmlpull.v1.XmlPullParserException
import java.io.BufferedReader
import java.io.ByteArrayInputStream
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.io.InputStreamReader
import java.io.SequenceInputStream
import java.nio.ByteBuffer
import java.nio.CharBuffer
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction
import java.util.zip.ZipException
import java.util.zip.ZipInputStream

enum class ScriptSourceFormat {
    TXT,
    MD,
    DOCX,
    PASTE,
}

enum class ScriptParseErrorCode {
    EMPTY,
    TOO_LARGE,
    UNSUPPORTED_DOC,
    ENCRYPTED_OR_NOT_DOCX,
    DAMAGED,
    READ_FAILED,
}

sealed interface ScriptParseResult {
    data class Success(
        val text: String,
        val format: ScriptSourceFormat,
        val charset: String,
        val lossy: Boolean = false,
        val fileName: String? = null,
    ) : ScriptParseResult

    data class Failure(
        val code: ScriptParseErrorCode,
        val userMessage: String,
        val cause: Throwable? = null,
    ) : ScriptParseResult
}

sealed interface ScriptStreamResult {
    data class Success(
        val format: ScriptSourceFormat,
        val charset: String,
        val lossy: Boolean = false,
        val fileName: String? = null,
        val bytesRead: Long = 0L,
    ) : ScriptStreamResult

    data class Failure(
        val code: ScriptParseErrorCode,
        val userMessage: String,
        val cause: Throwable? = null,
    ) : ScriptStreamResult
}

/**
 * 零第三方依赖的多格式流式剧本文档解析器（支持最高 200 MiB `.txt` / `.md` / `.docx` 与 `.doc` 魔数嗅探）。
 *
 * 实现要点：
 * - `.txt` / `.md` 仅读取前 64 KiB 进行编码嗅探（BOM → 无 BOM UTF-16 → 尾部截断保护的严格 UTF-8 → GB18030 回退），
 *   再通过 `SequenceInputStream` + `BufferedReader` 逐行产出，避免整书驻留内存；
 * - `.docx` 使用 Android 原生 `ZipInputStream` + `XmlPullParser` 逐 `<w:p>` / `<w:tr>` 流式产出，
 *   段落或行结束即清空行缓冲，避免 100 MB 级 `.docx` OOM；
 * - 四重 Zip Bomb 防护（外层 200 MiB / 入口 2,000 / XML 解压 1 GiB / 压缩比 200x）与禁用外部 DTD 防止 OOM / XXE。
 */
class ScriptDocumentParser(
    private val parserFactory: () -> XmlPullParser = { Xml.newPullParser() },
) {

    fun parseUri(
        contentResolver: ContentResolver,
        uri: Uri,
        fileNameHint: String? = null,
    ): ScriptParseResult {
        val fileName = fileNameHint?.takeIf { it.isNotBlank() } ?: queryDisplayName(contentResolver, uri)
        val declaredSize = queryDeclaredSize(contentResolver, uri)
        return try {
            val stream = contentResolver.openInputStream(uri)
                ?: return ScriptParseResult.Failure(
                    code = ScriptParseErrorCode.READ_FAILED,
                    userMessage = MSG_READ_FAILED,
                )
            stream.use { input ->
                parseStream(
                    input = input,
                    fileName = fileName,
                    declaredSizeBytes = declaredSize,
                )
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (oom: OutOfMemoryError) {
            ScriptParseResult.Failure(
                code = ScriptParseErrorCode.TOO_LARGE,
                userMessage = MSG_CONTENT_TOO_LARGE,
                cause = oom,
            )
        } catch (t: Throwable) {
            ScriptParseResult.Failure(
                code = ScriptParseErrorCode.READ_FAILED,
                userMessage = MSG_READ_FAILED,
                cause = t,
            )
        }
    }

    fun parseStream(
        input: InputStream,
        fileName: String? = null,
        declaredSizeBytes: Long? = null,
    ): ScriptParseResult {
        val out = StringBuilder()
        var firstLine = true
        val streamResult = parseStreamingChunks(
            input = input,
            fileName = fileName,
            declaredSizeBytes = declaredSizeBytes,
        ) { line, isContinuation ->
            if (!firstLine && !isContinuation) out.append('\n')
            firstLine = false
            out.append(line)
        }
        return when (streamResult) {
            is ScriptStreamResult.Failure -> ScriptParseResult.Failure(
                code = streamResult.code,
                userMessage = streamResult.userMessage,
                cause = streamResult.cause,
            )

            is ScriptStreamResult.Success -> {
                val text = if (streamResult.format == ScriptSourceFormat.DOCX) {
                    out.toString().trimEnd('\n')
                } else {
                    out.toString()
                }
                if (text.isBlank()) {
                    ScriptParseResult.Failure(
                        code = ScriptParseErrorCode.EMPTY,
                        userMessage = MSG_EMPTY,
                    )
                } else {
                    ScriptParseResult.Success(
                        text = text,
                        format = streamResult.format,
                        charset = streamResult.charset,
                        lossy = streamResult.lossy,
                        fileName = streamResult.fileName,
                    )
                }
            }
        }
    }

    fun parseUriStreaming(
        contentResolver: ContentResolver,
        uri: Uri,
        fileNameHint: String? = null,
        onBytesRead: ((Long) -> Unit)? = null,
        onLine: (String) -> Unit,
    ): ScriptStreamResult {
        val fileName = fileNameHint?.takeIf { it.isNotBlank() } ?: queryDisplayName(contentResolver, uri)
        val declaredSize = queryDeclaredSize(contentResolver, uri)
        return try {
            val stream = contentResolver.openInputStream(uri)
                ?: return ScriptStreamResult.Failure(
                    code = ScriptParseErrorCode.READ_FAILED,
                    userMessage = MSG_READ_FAILED,
                )
            stream.use { input ->
                parseStreaming(
                    input = input,
                    fileName = fileName,
                    declaredSizeBytes = declaredSize,
                    onBytesRead = onBytesRead,
                    onLine = onLine,
                )
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (oom: OutOfMemoryError) {
            ScriptStreamResult.Failure(
                code = ScriptParseErrorCode.TOO_LARGE,
                userMessage = MSG_CONTENT_TOO_LARGE,
                cause = oom,
            )
        } catch (t: Throwable) {
            ScriptStreamResult.Failure(
                code = ScriptParseErrorCode.READ_FAILED,
                userMessage = MSG_READ_FAILED,
                cause = t,
            )
        }
    }

    fun parseStreaming(
        input: InputStream,
        fileName: String? = null,
        declaredSizeBytes: Long? = null,
        onBytesRead: ((Long) -> Unit)? = null,
        onLine: (String) -> Unit,
    ): ScriptStreamResult = parseStreamingCore(
        input = input,
        fileName = fileName,
        declaredSizeBytes = declaredSizeBytes,
        onBytesRead = onBytesRead,
        onCheckActive = {},
    ) { line, _ ->
        onLine(line)
    }

    fun parseStreamingChunks(
        input: InputStream,
        fileName: String? = null,
        declaredSizeBytes: Long? = null,
        onBytesRead: ((Long) -> Unit)? = null,
        onChunk: (line: String, isContinuation: Boolean) -> Unit,
    ): ScriptStreamResult = parseStreamingCore(
        input = input,
        fileName = fileName,
        declaredSizeBytes = declaredSizeBytes,
        onBytesRead = onBytesRead,
        onCheckActive = {},
        onChunk = onChunk,
    )

    suspend fun parseStreamingSuspend(
        input: InputStream,
        fileName: String? = null,
        declaredSizeBytes: Long? = null,
        onBytesRead: ((Long) -> Unit)? = null,
        onLine: suspend (String) -> Unit,
    ): ScriptStreamResult = parseStreamingChunksSuspend(
        input = input,
        fileName = fileName,
        declaredSizeBytes = declaredSizeBytes,
        onBytesRead = onBytesRead,
    ) { line, _ ->
        onLine(line)
    }

    suspend fun parseStreamingChunksSuspend(
        input: InputStream,
        fileName: String? = null,
        declaredSizeBytes: Long? = null,
        onBytesRead: ((Long) -> Unit)? = null,
        onChunk: suspend (line: String, isContinuation: Boolean) -> Unit,
    ): ScriptStreamResult {
        val coroutineContext = currentCoroutineContext()
        return parseStreamingCore(
            input = input,
            fileName = fileName,
            declaredSizeBytes = declaredSizeBytes,
            onBytesRead = onBytesRead,
            onCheckActive = { coroutineContext.ensureActive() },
        ) { line, isContinuation ->
            onChunk(line, isContinuation)
        }
    }

    private inline fun parseStreamingCore(
        input: InputStream,
        fileName: String? = null,
        declaredSizeBytes: Long? = null,
        noinline onBytesRead: ((Long) -> Unit)? = null,
        noinline onCheckActive: () -> Unit,
        onChunk: (String, Boolean) -> Unit,
    ): ScriptStreamResult {
        val counting = CountingInputStream(input, onBytesRead)
        val ext = fileName?.substringAfterLast('.', missingDelimiterValue = "")
            ?.lowercase()
            ?.trim()
            ?.takeIf { it.isNotEmpty() }

        val headBuffer = ByteArray(MAGIC_PROBE_BYTES)
        val headRead = try {
            readUpTo(counting, headBuffer)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (e: IOException) {
            return ScriptStreamResult.Failure(
                code = ScriptParseErrorCode.READ_FAILED,
                userMessage = MSG_READ_FAILED,
                cause = e,
            )
        }
        if (headRead == 0) {
            return ScriptStreamResult.Failure(
                code = ScriptParseErrorCode.EMPTY,
                userMessage = MSG_EMPTY,
            )
        }
        val head = headBuffer.copyOf(headRead)
        val combined = SequenceInputStream(ByteArrayInputStream(head), counting)

        return when (ext) {
            "docx" -> when {
                isOle2(head) -> ScriptStreamResult.Failure(
                    code = ScriptParseErrorCode.ENCRYPTED_OR_NOT_DOCX,
                    userMessage = MSG_ENCRYPTED_OR_NOT_DOCX,
                )
                !ZipMagic.isZip(head) -> ScriptStreamResult.Failure(
                    code = ScriptParseErrorCode.DAMAGED,
                    userMessage = MSG_DAMAGED_DOCX,
                )
                else -> parseDocxStreamingCore(
                    combined,
                    counting,
                    declaredSizeBytes,
                    fileName,
                    onCheckActive,
                    onChunk,
                )
            }

            "doc" -> when {
                ZipMagic.isZip(head) -> parseDocxStreamingCore(
                    combined,
                    counting,
                    declaredSizeBytes,
                    fileName,
                    onCheckActive,
                    onChunk,
                )
                else -> ScriptStreamResult.Failure(
                    code = ScriptParseErrorCode.UNSUPPORTED_DOC,
                    userMessage = MSG_UNSUPPORTED_DOC,
                )
            }

            "md", "markdown" -> parseTextStreamingCore(
                combined,
                counting,
                declaredSizeBytes,
                ScriptSourceFormat.MD,
                fileName,
                onCheckActive,
                onChunk,
            )

            "txt" -> parseTextStreamingCore(
                combined,
                counting,
                declaredSizeBytes,
                ScriptSourceFormat.TXT,
                fileName,
                onCheckActive,
                onChunk,
            )

            else -> when {
                ZipMagic.isZip(head) -> parseDocxStreamingCore(
                    combined,
                    counting,
                    declaredSizeBytes,
                    fileName,
                    onCheckActive,
                    onChunk,
                )
                isOle2(head) -> ScriptStreamResult.Failure(
                    code = ScriptParseErrorCode.UNSUPPORTED_DOC,
                    userMessage = MSG_UNSUPPORTED_DOC,
                )
                else -> parseTextStreamingCore(
                    combined,
                    counting,
                    declaredSizeBytes,
                    ScriptSourceFormat.TXT,
                    fileName,
                    onCheckActive,
                    onChunk,
                )
            }
        }
    }

    private class TextEmitState {
        var hasNonBlankContent: Boolean = false
        var isFirstLine: Boolean = true
        var inContinuation: Boolean = false
    }

    private inline fun emitTextChunk(
        rawChunk: String,
        state: TextEmitState,
        isContinuation: Boolean,
        onCheckActive: () -> Unit,
        onChunk: (String, Boolean) -> Unit,
    ) {
        var cleaned = rawChunk
        if (!isContinuation && state.isFirstLine) {
            cleaned = cleaned.withoutBom()
            state.isFirstLine = false
        }
        if (!state.hasNonBlankContent && cleaned.isNotBlank()) {
            state.hasNonBlankContent = true
        }
        onCheckActive()
        onChunk(cleaned, isContinuation)
        onCheckActive()
    }

    private inline fun parseTextStreamingCore(
        input: InputStream,
        counting: CountingInputStream,
        declaredSizeBytes: Long?,
        format: ScriptSourceFormat,
        fileName: String?,
        onCheckActive: () -> Unit,
        onChunk: (String, Boolean) -> Unit,
    ): ScriptStreamResult {
        if (declaredSizeBytes != null && declaredSizeBytes > MAX_TEXT_BYTES) {
            return ScriptStreamResult.Failure(
                code = ScriptParseErrorCode.TOO_LARGE,
                userMessage = MSG_TEXT_TOO_LARGE,
            )
        }
        val bounded = BoundedOuterInputStream(input, MAX_TEXT_BYTES, MSG_TEXT_TOO_LARGE)
        return try {
            val sniffBuffer = ByteArray(SNIFF_BUFFER_BYTES)
            val sniffLen = readUpTo(bounded, sniffBuffer)
            if (sniffLen == 0) {
                return ScriptStreamResult.Failure(
                    code = ScriptParseErrorCode.EMPTY,
                    userMessage = MSG_EMPTY,
                )
            }
            val sniff = if (sniffLen == sniffBuffer.size) sniffBuffer else sniffBuffer.copyOf(sniffLen)
            val reachedEof = sniffLen < SNIFF_BUFFER_BYTES
            val sniffed = sniffTextEncoding(sniff, reachedEof)
            val replay = ByteArrayInputStream(sniff, sniffed.bomSkip, sniffLen - sniffed.bomSkip)
            val fullStream = SequenceInputStream(replay, bounded)

            val emitState = TextEmitState()
            val lineBuffer = StringBuilder()
            val charBuffer = CharArray(READ_BUFFER_BYTES)
            var pendingCr = false
            BufferedReader(InputStreamReader(fullStream, sniffed.charset), READ_BUFFER_BYTES).use { reader ->
                while (true) {
                    onCheckActive()
                    val readCount = reader.read(charBuffer)
                    if (readCount < 0) break
                    var i = 0
                    while (i < readCount) {
                        val ch = charBuffer[i]
                        i++
                        if (pendingCr) {
                            pendingCr = false
                            if (ch == '\n') {
                                continue
                            }
                        }
                        when (ch) {
                            '\n' -> {
                                if (lineBuffer.isNotEmpty() || !emitState.inContinuation) {
                                    emitTextChunk(
                                        lineBuffer.toString(),
                                        emitState,
                                        emitState.inContinuation,
                                        onCheckActive,
                                        onChunk,
                                    )
                                    lineBuffer.setLength(0)
                                }
                                emitState.inContinuation = false
                            }

                            '\r' -> {
                                if (lineBuffer.isNotEmpty() || !emitState.inContinuation) {
                                    emitTextChunk(
                                        lineBuffer.toString(),
                                        emitState,
                                        emitState.inContinuation,
                                        onCheckActive,
                                        onChunk,
                                    )
                                    lineBuffer.setLength(0)
                                }
                                emitState.inContinuation = false
                                pendingCr = true
                            }

                            '\u0000' -> Unit

                            else -> {
                                lineBuffer.append(ch)
                                if (lineBuffer.length >= MAX_STREAM_LINE_CHARS) {
                                    var cutLen = MAX_STREAM_LINE_CHARS
                                    if (lineBuffer[cutLen - 1].isHighSurrogate()) {
                                        cutLen--
                                    }
                                    emitTextChunk(
                                        lineBuffer.substring(0, cutLen),
                                        emitState,
                                        emitState.inContinuation,
                                        onCheckActive,
                                        onChunk,
                                    )
                                    emitState.inContinuation = true
                                    lineBuffer.delete(0, cutLen)
                                }
                            }
                        }
                    }
                }
            }
            if (lineBuffer.isNotEmpty()) {
                emitTextChunk(
                    lineBuffer.toString(),
                    emitState,
                    emitState.inContinuation,
                    onCheckActive,
                    onChunk,
                )
                lineBuffer.setLength(0)
            }
            if (!emitState.hasNonBlankContent) {
                return ScriptStreamResult.Failure(
                    code = ScriptParseErrorCode.EMPTY,
                    userMessage = MSG_EMPTY,
                )
            }
            ScriptStreamResult.Success(
                format = format,
                charset = sniffed.charsetName,
                lossy = sniffed.lossy,
                fileName = fileName,
                bytesRead = counting.bytesRead,
            )
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (limit: StreamLimitException) {
            ScriptStreamResult.Failure(
                code = limit.code,
                userMessage = limit.userMessage,
                cause = limit,
            )
        } catch (oom: OutOfMemoryError) {
            ScriptStreamResult.Failure(
                code = ScriptParseErrorCode.TOO_LARGE,
                userMessage = MSG_TEXT_TOO_LARGE,
                cause = oom,
            )
        } catch (e: IOException) {
            ScriptStreamResult.Failure(
                code = ScriptParseErrorCode.READ_FAILED,
                userMessage = MSG_READ_FAILED,
                cause = e,
            )
        }
    }

    private inline fun parseDocxStreamingCore(
        input: InputStream,
        counting: CountingInputStream,
        declaredSizeBytes: Long?,
        fileName: String?,
        noinline onCheckActive: () -> Unit,
        onChunk: (String, Boolean) -> Unit,
    ): ScriptStreamResult {
        if (declaredSizeBytes != null && declaredSizeBytes > MAX_DOCX_BYTES) {
            return ScriptStreamResult.Failure(
                code = ScriptParseErrorCode.TOO_LARGE,
                userMessage = MSG_DOCX_TOO_LARGE,
            )
        }
        val boundedOuter = BoundedOuterInputStream(input, MAX_DOCX_BYTES, MSG_DOCX_TOO_LARGE)
        val budget = DocxDecompressBudget(
            counting = counting,
            maxTotalBytes = MAX_DOCX_XML_BYTES,
            maxRatio = MAX_COMPRESSION_RATIO,
        )
        val drainBuffer = ByteArray(DRAIN_BUFFER_BYTES)
        return try {
            ZipInputStream(boundedOuter).use { zis ->
                var entryCount = 0
                var foundDocumentXml = false
                var hasNonBlankContent = false
                while (true) {
                    onCheckActive()
                    val entry = zis.nextEntry ?: break
                    entryCount++
                    if (entryCount > MAX_ZIP_ENTRIES) {
                        return ScriptStreamResult.Failure(
                            code = ScriptParseErrorCode.TOO_LARGE,
                            userMessage = MSG_CONTENT_TOO_LARGE,
                        )
                    }
                    if (entry.size > MAX_DOCX_XML_BYTES) {
                        return ScriptStreamResult.Failure(
                            code = ScriptParseErrorCode.TOO_LARGE,
                            userMessage = MSG_CONTENT_TOO_LARGE,
                        )
                    }
                    if (entry.compressedSize > 0 && entry.size > 0 &&
                        entry.size / entry.compressedSize > MAX_COMPRESSION_RATIO
                    ) {
                        return ScriptStreamResult.Failure(
                            code = ScriptParseErrorCode.TOO_LARGE,
                            userMessage = MSG_CONTENT_TOO_LARGE,
                        )
                    }
                    val normalizedName = entry.name.trimStart('/')
                    if (!entry.isDirectory && normalizedName == DOCUMENT_XML_ENTRY) {
                        val boundedEntry = BoundedEntryInputStream(
                            delegate = zis,
                            budget = budget,
                            compressedSize = entry.compressedSize,
                            maxRatio = MAX_COMPRESSION_RATIO,
                            onCheckActive = onCheckActive,
                        )
                        foundDocumentXml = true
                        hasNonBlankContent = parseDocumentXmlStreamingCore(
                            boundedEntry,
                            onCheckActive,
                            onChunk,
                        )
                        break
                    }
                    val entryCompressedSize = entry.compressedSize
                    var entryDecompressed = 0L
                    while (true) {
                        onCheckActive()
                        val read = zis.read(drainBuffer)
                        if (read < 0) break
                        if (read > 0) {
                            entryDecompressed += read
                            if (entryCompressedSize > 0 &&
                                entryDecompressed / entryCompressedSize > MAX_COMPRESSION_RATIO
                            ) {
                                throw StreamLimitException(ScriptParseErrorCode.TOO_LARGE, MSG_CONTENT_TOO_LARGE)
                            }
                            budget.recordAndCheck(read)
                        }
                    }
                }
                if (!foundDocumentXml) {
                    return ScriptStreamResult.Failure(
                        code = ScriptParseErrorCode.DAMAGED,
                        userMessage = MSG_DAMAGED_DOCX,
                    )
                }
                if (!hasNonBlankContent) {
                    return ScriptStreamResult.Failure(
                        code = ScriptParseErrorCode.EMPTY,
                        userMessage = MSG_EMPTY,
                    )
                }
                ScriptStreamResult.Success(
                    format = ScriptSourceFormat.DOCX,
                    charset = "UTF-8",
                    lossy = false,
                    fileName = fileName,
                    bytesRead = counting.bytesRead,
                )
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (limit: StreamLimitException) {
            ScriptStreamResult.Failure(
                code = limit.code,
                userMessage = limit.userMessage,
                cause = limit,
            )
        } catch (e: ZipException) {
            ScriptStreamResult.Failure(
                code = ScriptParseErrorCode.DAMAGED,
                userMessage = MSG_DAMAGED_DOCX,
                cause = e,
            )
        } catch (e: XmlPullParserException) {
            ScriptStreamResult.Failure(
                code = ScriptParseErrorCode.DAMAGED,
                userMessage = MSG_DAMAGED_DOCX,
                cause = e,
            )
        } catch (e: IOException) {
            ScriptStreamResult.Failure(
                code = ScriptParseErrorCode.DAMAGED,
                userMessage = MSG_DAMAGED_DOCX,
                cause = e,
            )
        } catch (oom: OutOfMemoryError) {
            ScriptStreamResult.Failure(
                code = ScriptParseErrorCode.TOO_LARGE,
                userMessage = MSG_CONTENT_TOO_LARGE,
                cause = oom,
            )
        }
    }

    private class DocxEmitState {
        var hasNonBlankContent: Boolean = false
        var isFirstLine: Boolean = true
        var inContinuation: Boolean = false
    }

    private inline fun emitDocxSingleLine(
        raw: String,
        state: DocxEmitState,
        isContinuation: Boolean,
        onCheckActive: () -> Unit,
        onChunk: (String, Boolean) -> Unit,
    ) {
        var line = if (raw.indexOf('\u0000') >= 0) raw.replace("\u0000", "") else raw
        if (!isContinuation && state.isFirstLine) {
            line = line.withoutBom()
            state.isFirstLine = false
        }
        if (!state.hasNonBlankContent && line.isNotBlank()) {
            state.hasNonBlankContent = true
        }
        onCheckActive()
        onChunk(line, isContinuation)
        onCheckActive()
    }

    private inline fun flushDocxOverflowIfNeeded(
        lineBuffer: StringBuilder,
        state: DocxEmitState,
        onCheckActive: () -> Unit,
        onChunk: (String, Boolean) -> Unit,
    ) {
        if (lineBuffer.length < MAX_STREAM_LINE_CHARS) return
        var start = 0
        var i = 0
        val len = lineBuffer.length
        while (i < len) {
            if (lineBuffer[i] == '\n') {
                emitDocxSingleLine(
                    lineBuffer.substring(start, i),
                    state,
                    state.inContinuation,
                    onCheckActive,
                    onChunk,
                )
                state.inContinuation = false
                start = i + 1
            }
            i++
        }
        if (start > 0) {
            lineBuffer.delete(0, start)
        }
        while (lineBuffer.length >= MAX_STREAM_LINE_CHARS) {
            var cutLen = MAX_STREAM_LINE_CHARS
            if (lineBuffer[cutLen - 1].isHighSurrogate()) {
                cutLen--
            }
            emitDocxSingleLine(
                lineBuffer.substring(0, cutLen),
                state,
                state.inContinuation,
                onCheckActive,
                onChunk,
            )
            state.inContinuation = true
            lineBuffer.delete(0, cutLen)
        }
    }

    private inline fun flushDocxBufferLines(
        lineBuffer: StringBuilder,
        state: DocxEmitState,
        onCheckActive: () -> Unit,
        onChunk: (String, Boolean) -> Unit,
    ) {
        var start = 0
        val len = lineBuffer.length
        var i = 0
        while (i < len) {
            if (lineBuffer[i] == '\n') {
                emitDocxSingleLine(
                    lineBuffer.substring(start, i),
                    state,
                    state.inContinuation,
                    onCheckActive,
                    onChunk,
                )
                state.inContinuation = false
                start = i + 1
            }
            i++
        }
        if (start < len || !state.inContinuation) {
            emitDocxSingleLine(
                lineBuffer.substring(start, len),
                state,
                state.inContinuation,
                onCheckActive,
                onChunk,
            )
        }
        state.inContinuation = false
        lineBuffer.setLength(0)
    }

    private inline fun parseDocumentXmlStreamingCore(
        xmlStream: InputStream,
        onCheckActive: () -> Unit,
        onChunk: (String, Boolean) -> Unit,
    ): Boolean {
        val parser = parserFactory()
        runCatching { parser.setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, true) }
        runCatching { parser.setFeature(XmlPullParser.FEATURE_PROCESS_DOCDECL, false) }
        runCatching { parser.setFeature(XmlPullParser.FEATURE_VALIDATION, false) }
        val boundedTextXml = BoundedXmlTextNodeInputStream(xmlStream)
        parser.setInput(boundedTextXml, "UTF-8")

        val lineBuffer = StringBuilder()
        val emitState = DocxEmitState()
        var skipDepth = 0
        var inText = false
        var xmlEventCounter = 0
        val rowFirstCellStack = ArrayDeque<Boolean>()
        val cellFirstParagraphStack = ArrayDeque<Boolean>()

        var eventType = parser.eventType
        while (eventType != XmlPullParser.END_DOCUMENT) {
            xmlEventCounter++
            if ((xmlEventCounter and 0xFF) == 0) {
                onCheckActive()
            }
            when (eventType) {
                XmlPullParser.START_TAG -> {
                    val localName = localTagName(parser)
                    if (skipDepth > 0) {
                        skipDepth++
                    } else if (isSkippedElement(parser, localName)) {
                        skipDepth = 1
                    } else {
                        when (localName) {
                            "tr" -> if (isWordNamespaceOrUnqualified(parser)) {
                                rowFirstCellStack.addLast(true)
                            }

                            "tc" -> if (isWordNamespaceOrUnqualified(parser)) {
                                if (rowFirstCellStack.isNotEmpty()) {
                                    val isFirst = rowFirstCellStack.removeLast()
                                    if (!isFirst) {
                                        lineBuffer.append('\t')
                                        flushDocxOverflowIfNeeded(lineBuffer, emitState, onCheckActive, onChunk)
                                    }
                                    rowFirstCellStack.addLast(false)
                                }
                                cellFirstParagraphStack.addLast(true)
                            }

                            "p" -> if (isWordNamespaceOrUnqualified(parser)) {
                                if (cellFirstParagraphStack.isNotEmpty()) {
                                    val isFirstPara = cellFirstParagraphStack.removeLast()
                                    if (!isFirstPara) {
                                        lineBuffer.append('\n')
                                        flushDocxOverflowIfNeeded(lineBuffer, emitState, onCheckActive, onChunk)
                                    }
                                    cellFirstParagraphStack.addLast(false)
                                }
                            }

                            "t" -> if (isWordNamespaceOrUnqualified(parser)) {
                                inText = true
                            }

                            "br" -> if (isWordNamespaceOrUnqualified(parser)) {
                                val breakType = attributeValue(parser, "type")
                                val outsideTable = cellFirstParagraphStack.isEmpty() && rowFirstCellStack.isEmpty()
                                if (outsideTable) {
                                    if (lineBuffer.isNotEmpty() || !emitState.inContinuation) {
                                        emitDocxSingleLine(
                                            lineBuffer.toString(),
                                            emitState,
                                            emitState.inContinuation,
                                            onCheckActive,
                                            onChunk,
                                        )
                                    }
                                    emitState.inContinuation = false
                                    lineBuffer.setLength(0)
                                    if (breakType == "page") {
                                        emitDocxSingleLine("", emitState, false, onCheckActive, onChunk)
                                    }
                                } else {
                                    lineBuffer.append(if (breakType == "page") "\n\n" else "\n")
                                    flushDocxOverflowIfNeeded(lineBuffer, emitState, onCheckActive, onChunk)
                                }
                            }

                            "cr" -> if (isWordNamespaceOrUnqualified(parser)) {
                                if (cellFirstParagraphStack.isEmpty() && rowFirstCellStack.isEmpty()) {
                                    if (lineBuffer.isNotEmpty() || !emitState.inContinuation) {
                                        emitDocxSingleLine(
                                            lineBuffer.toString(),
                                            emitState,
                                            emitState.inContinuation,
                                            onCheckActive,
                                            onChunk,
                                        )
                                    }
                                    emitState.inContinuation = false
                                    lineBuffer.setLength(0)
                                } else {
                                    lineBuffer.append('\n')
                                    flushDocxOverflowIfNeeded(lineBuffer, emitState, onCheckActive, onChunk)
                                }
                            }

                            "tab" -> if (isWordNamespaceOrUnqualified(parser)) {
                                lineBuffer.append('\t')
                                flushDocxOverflowIfNeeded(lineBuffer, emitState, onCheckActive, onChunk)
                            }
                        }
                    }
                }

                XmlPullParser.TEXT, XmlPullParser.CDSECT -> {
                    if (skipDepth == 0 && inText) {
                        val text = parser.text
                        if (!text.isNullOrEmpty()) {
                            val outsideTable = cellFirstParagraphStack.isEmpty() && rowFirstCellStack.isEmpty()
                            var i = 0
                            while (i < text.length) {
                                val ch = text[i]
                                when (ch) {
                                    '\r', '\n' -> {
                                        if (ch == '\r' && i + 1 < text.length && text[i + 1] == '\n') i++
                                        if (outsideTable) {
                                            if (lineBuffer.isNotEmpty() || !emitState.inContinuation) {
                                                emitDocxSingleLine(
                                                    lineBuffer.toString(),
                                                    emitState,
                                                    emitState.inContinuation,
                                                    onCheckActive,
                                                    onChunk,
                                                )
                                            }
                                            emitState.inContinuation = false
                                            lineBuffer.setLength(0)
                                        } else {
                                            lineBuffer.append('\n')
                                            flushDocxOverflowIfNeeded(lineBuffer, emitState, onCheckActive, onChunk)
                                        }
                                    }
                                    '\u0000' -> Unit
                                    else -> {
                                        lineBuffer.append(ch)
                                        if (lineBuffer.length >= MAX_STREAM_LINE_CHARS) {
                                            flushDocxOverflowIfNeeded(lineBuffer, emitState, onCheckActive, onChunk)
                                        }
                                    }
                                }
                                i++
                            }
                        }
                    }
                }

                XmlPullParser.END_TAG -> {
                    val localName = localTagName(parser)
                    if (skipDepth > 0) {
                        skipDepth--
                    } else {
                        when (localName) {
                            "t" -> if (isWordNamespaceOrUnqualified(parser)) {
                                inText = false
                            }

                            "p" -> if (isWordNamespaceOrUnqualified(parser)) {
                                if (cellFirstParagraphStack.isEmpty()) {
                                    flushDocxBufferLines(lineBuffer, emitState, onCheckActive, onChunk)
                                }
                            }

                            "tc" -> if (isWordNamespaceOrUnqualified(parser)) {
                                if (cellFirstParagraphStack.isNotEmpty()) {
                                    cellFirstParagraphStack.removeLast()
                                }
                            }

                            "tr" -> if (isWordNamespaceOrUnqualified(parser)) {
                                if (rowFirstCellStack.isNotEmpty()) {
                                    rowFirstCellStack.removeLast()
                                }
                                flushDocxBufferLines(lineBuffer, emitState, onCheckActive, onChunk)
                            }
                        }
                    }
                }
            }
            eventType = parser.next()
        }
        if (lineBuffer.isNotEmpty()) {
            flushDocxBufferLines(lineBuffer, emitState, onCheckActive, onChunk)
        }
        return emitState.hasNonBlankContent
    }

    internal fun queryDisplayName(contentResolver: ContentResolver, uri: Uri): String? =
        runCatching {
            contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
                val idx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                if (idx >= 0 && cursor.moveToFirst()) cursor.getString(idx) else null
            }
        }.getOrNull()

    internal fun queryDeclaredSize(contentResolver: ContentResolver, uri: Uri): Long? =
        runCatching {
            contentResolver.query(uri, arrayOf(OpenableColumns.SIZE), null, null, null)?.use { cursor ->
                val idx = cursor.getColumnIndex(OpenableColumns.SIZE)
                if (idx >= 0 && cursor.moveToFirst() && !cursor.isNull(idx)) cursor.getLong(idx) else null
            }
        }.getOrNull()

    private fun localTagName(parser: XmlPullParser): String {
        val raw = parser.name ?: return ""
        val colon = raw.indexOf(':')
        return if (colon >= 0) raw.substring(colon + 1) else raw
    }

    private fun isWordNamespaceOrUnqualified(parser: XmlPullParser): Boolean {
        val ns = parser.namespace
        val rawName = parser.name.orEmpty()
        return ns == WORD_NS || ns.isNullOrEmpty() || rawName.startsWith("w:")
    }

    private fun isSkippedElement(parser: XmlPullParser, localName: String): Boolean = when (localName) {
        "delText", "instrText" -> isWordNamespaceOrUnqualified(parser)
        "Fallback" -> {
            val ns = parser.namespace
            val rawName = parser.name.orEmpty()
            ns == MC_NS || ns.isNullOrEmpty() || rawName.startsWith("mc:")
        }
        else -> false
    }

    private fun attributeValue(parser: XmlPullParser, localAttr: String): String? {
        for (i in 0 until parser.attributeCount) {
            val name = parser.getAttributeName(i) ?: continue
            val local = name.substringAfter(':')
            if (local == localAttr) return parser.getAttributeValue(i)
        }
        return null
    }

    private class CountingInputStream(
        delegate: InputStream,
        private val onBytesRead: ((Long) -> Unit)? = null,
    ) : FilterInputStream(delegate) {
        var bytesRead: Long = 0L
            private set

        override fun read(): Int {
            val b = super.read()
            if (b >= 0) {
                bytesRead++
                onBytesRead?.invoke(bytesRead)
            }
            return b
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            val read = super.read(b, off, len)
            if (read > 0) {
                bytesRead += read
                onBytesRead?.invoke(bytesRead)
            }
            return read
        }
    }

    internal class StreamLimitException(
        val code: ScriptParseErrorCode,
        val userMessage: String,
    ) : IOException(userMessage)

    private class BoundedOuterInputStream(
        delegate: InputStream,
        private val maxBytes: Long,
        private val tooLargeMessage: String,
    ) : FilterInputStream(delegate) {
        private var totalRead = 0L

        override fun read(): Int {
            val b = super.read()
            if (b >= 0) {
                totalRead++
                if (totalRead > maxBytes) {
                    throw StreamLimitException(ScriptParseErrorCode.TOO_LARGE, tooLargeMessage)
                }
            }
            return b
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            val read = super.read(b, off, len)
            if (read > 0) {
                totalRead += read
                if (totalRead > maxBytes) {
                    throw StreamLimitException(ScriptParseErrorCode.TOO_LARGE, tooLargeMessage)
                }
            }
            return read
        }
    }

    private class DocxDecompressBudget(
        private val counting: CountingInputStream,
        private val maxTotalBytes: Long,
        private val maxRatio: Long,
    ) {
        private var totalDecompressedBytes: Long = 0L
        private val minUncompressedForEarlyRatioCheck: Long = RATIO_CHECK_MIN_COMPRESSED_BYTES * maxRatio

        fun recordAndCheck(delta: Int) {
            if (delta <= 0) return
            totalDecompressedBytes += delta
            if (totalDecompressedBytes > maxTotalBytes) {
                throw StreamLimitException(ScriptParseErrorCode.TOO_LARGE, MSG_CONTENT_TOO_LARGE)
            }
            val compressedBytes = counting.bytesRead.coerceAtLeast(1L)
            if ((compressedBytes >= RATIO_CHECK_MIN_COMPRESSED_BYTES ||
                    totalDecompressedBytes >= minUncompressedForEarlyRatioCheck) &&
                totalDecompressedBytes / compressedBytes > maxRatio
            ) {
                throw StreamLimitException(ScriptParseErrorCode.TOO_LARGE, MSG_CONTENT_TOO_LARGE)
            }
        }
    }

    private class BoundedEntryInputStream(
        delegate: InputStream,
        private val budget: DocxDecompressBudget,
        private val compressedSize: Long,
        private val maxRatio: Long,
        private val onCheckActive: () -> Unit,
    ) : FilterInputStream(delegate) {
        private var totalRead = 0L
        private var nextCancelCheckAtBytes = 0L

        override fun read(): Int {
            checkInitialActive()
            val b = super.read()
            if (b >= 0) advanceAndCheck(1)
            return b
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (off < 0 || len < 0 || len > b.size - off) {
                throw IndexOutOfBoundsException()
            }
            if (len == 0) return 0
            checkInitialActive()
            val read = super.read(b, off, len)
            if (read > 0) advanceAndCheck(read)
            return read
        }

        override fun skip(n: Long): Long {
            if (n <= 0L) return 0L
            val scratch = ByteArray(minOf(n, SKIP_SCRATCH_BYTES.toLong()).toInt())
            var skipped = 0L
            while (skipped < n) {
                val toRead = minOf(scratch.size.toLong(), n - skipped).toInt()
                val read = read(scratch, 0, toRead)
                if (read < 0) break
                skipped += read
            }
            return skipped
        }

        private fun checkInitialActive() {
            if (nextCancelCheckAtBytes == 0L) {
                onCheckActive()
                nextCancelCheckAtBytes = ENTRY_CANCEL_CHECK_INTERVAL_BYTES
            }
        }

        private fun advanceAndCheck(delta: Int) {
            totalRead += delta
            if (compressedSize > 0 && totalRead / compressedSize > maxRatio) {
                throw StreamLimitException(ScriptParseErrorCode.TOO_LARGE, MSG_CONTENT_TOO_LARGE)
            }
            budget.recordAndCheck(delta)
            if (totalRead >= nextCancelCheckAtBytes) {
                onCheckActive()
                nextCancelCheckAtBytes =
                    ((totalRead / ENTRY_CANCEL_CHECK_INTERVAL_BYTES) + 1L) * ENTRY_CANCEL_CHECK_INTERVAL_BYTES
            }
        }

        override fun close() {
            // Do not close the underlying ZipInputStream when XmlPullParser finishes.
        }
    }

    /**
     * Byte-level FSM filter over UTF-8 XML that caps the byte length of any single XML text node
     * without capping the overall `document.xml` size.
     */
    internal class BoundedXmlTextNodeInputStream(
        delegate: InputStream,
        private val maxTextNodeBytes: Long = MAX_DOCX_TEXT_NODE_BYTES,
    ) : FilterInputStream(delegate) {
        private enum class State {
            TEXT,
            LT_SEEN,
            LT_BANG,
            LT_BANG_DASH,
            CDATA_PREFIX,
            CDATA,
            COMMENT,
            PI,
            TAG,
            DECL,
        }

        private enum class DeclSubstate {
            NORMAL,
            LT,
            LT_BANG,
            LT_BANG_DASH,
            COMMENT,
            PI,
        }

        private var state = State.TEXT
        private var textNodeBytes = 0L
        private var tagQuote = 0
        private var commentDashCount = 0
        private var piQMarkSeen = false
        private var cdataMatchIdx = 0
        private var cdataCloseRun = 0
        private var declQuote = 0
        private var declBracketDepth = 0
        private var declSubstate = DeclSubstate.NORMAL
        private var declCommentDashCount = 0
        private var declPiQMarkSeen = false

        override fun read(): Int {
            val b = super.read()
            if (b >= 0) processByte(b)
            return b
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (off < 0 || len < 0 || len > b.size - off) {
                throw IndexOutOfBoundsException()
            }
            if (len == 0) return 0
            val read = super.read(b, off, len)
            if (read > 0) {
                var i = off
                val end = off + read
                while (i < end) {
                    processByte(b[i].toInt() and 0xFF)
                    i++
                }
            }
            return read
        }

        override fun skip(n: Long): Long {
            if (n <= 0L) return 0L
            val scratch = ByteArray(minOf(n, SKIP_SCRATCH_BYTES.toLong()).toInt())
            var skipped = 0L
            while (skipped < n) {
                val toRead = minOf(scratch.size.toLong(), n - skipped).toInt()
                val read = read(scratch, 0, toRead)
                if (read < 0) break
                skipped += read
            }
            return skipped
        }

        override fun markSupported(): Boolean = false

        override fun mark(readlimit: Int) = Unit

        override fun reset() {
            throw IOException("mark/reset not supported")
        }

        override fun close() {
            // Do not close the underlying stream when XmlPullParser finishes.
        }

        private fun addTextBytes(delta: Int) {
            textNodeBytes += delta
            if (textNodeBytes > maxTextNodeBytes) {
                throw StreamLimitException(ScriptParseErrorCode.TOO_LARGE, MSG_DOCX_NODE_TOO_LARGE)
            }
        }

        private fun enterTag(initialQuote: Int) {
            textNodeBytes = 0L
            tagQuote = initialQuote
            state = State.TAG
        }

        private fun enterDecl(initialBracketDepth: Int, initialQuote: Int) {
            textNodeBytes = 0L
            declBracketDepth = initialBracketDepth
            declQuote = initialQuote
            declSubstate = DeclSubstate.NORMAL
            declCommentDashCount = 0
            declPiQMarkSeen = false
            state = State.DECL
        }

        private fun processByte(b: Int) {
            when (state) {
                State.TEXT -> {
                    if (b == '<'.code) {
                        state = State.LT_SEEN
                    } else {
                        addTextBytes(1)
                    }
                }

                State.LT_SEEN -> when (b) {
                    '!'.code -> state = State.LT_BANG
                    '?'.code -> {
                        piQMarkSeen = false
                        state = State.PI
                    }
                    '>'.code -> {
                        textNodeBytes = 0L
                        state = State.TEXT
                    }
                    '\''.code, '"'.code -> enterTag(b)
                    else -> enterTag(0)
                }

                State.LT_BANG -> when (b) {
                    '-'.code -> state = State.LT_BANG_DASH
                    '['.code -> {
                        cdataMatchIdx = 0
                        state = State.CDATA_PREFIX
                    }
                    '>'.code -> {
                        textNodeBytes = 0L
                        state = State.TEXT
                    }
                    '\''.code, '"'.code -> enterDecl(initialBracketDepth = 0, initialQuote = b)
                    else -> enterDecl(initialBracketDepth = 0, initialQuote = 0)
                }

                State.LT_BANG_DASH -> when (b) {
                    '-'.code -> {
                        commentDashCount = 0
                        state = State.COMMENT
                    }
                    '>'.code -> {
                        textNodeBytes = 0L
                        state = State.TEXT
                    }
                    '\''.code, '"'.code -> enterDecl(initialBracketDepth = 0, initialQuote = b)
                    else -> enterDecl(initialBracketDepth = 0, initialQuote = 0)
                }

                State.CDATA_PREFIX -> {
                    if (b == CDATA_OPEN_SUFFIX[cdataMatchIdx]) {
                        cdataMatchIdx++
                        if (cdataMatchIdx == CDATA_OPEN_SUFFIX.size) {
                            cdataCloseRun = 0
                            state = State.CDATA
                        }
                    } else {
                        enterDecl(initialBracketDepth = 1, initialQuote = 0)
                        processDeclByte(b)
                    }
                }

                State.CDATA -> {
                    if (b == ']'.code) {
                        if (cdataCloseRun < 2) {
                            cdataCloseRun++
                        } else {
                            // A third consecutive ']' means the oldest ']' was CDATA body text.
                            addTextBytes(1)
                        }
                    } else if (b == '>'.code && cdataCloseRun == 2) {
                        cdataCloseRun = 0
                        state = State.TEXT
                    } else {
                        if (cdataCloseRun > 0) {
                            val held = cdataCloseRun
                            cdataCloseRun = 0
                            addTextBytes(held)
                        }
                        addTextBytes(1)
                    }
                }

                State.COMMENT -> {
                    if (b == '-'.code) {
                        if (commentDashCount < 2) commentDashCount++
                    } else if (b == '>'.code && commentDashCount == 2) {
                        commentDashCount = 0
                        state = State.TEXT
                    } else {
                        commentDashCount = 0
                    }
                }

                State.PI -> {
                    if (b == '?'.code) {
                        piQMarkSeen = true
                    } else if (b == '>'.code && piQMarkSeen) {
                        piQMarkSeen = false
                        state = State.TEXT
                    } else {
                        piQMarkSeen = false
                    }
                }

                State.TAG -> {
                    if (tagQuote != 0) {
                        if (b == tagQuote) tagQuote = 0
                    } else {
                        when (b) {
                            '\''.code, '"'.code -> tagQuote = b
                            '>'.code -> {
                                textNodeBytes = 0L
                                state = State.TEXT
                            }
                        }
                    }
                }

                State.DECL -> processDeclByte(b)
            }
        }

        private fun processDeclByte(b: Int) {
            when (declSubstate) {
                DeclSubstate.COMMENT -> {
                    if (b == '-'.code) {
                        if (declCommentDashCount < 2) declCommentDashCount++
                    } else if (b == '>'.code && declCommentDashCount == 2) {
                        declCommentDashCount = 0
                        declSubstate = DeclSubstate.NORMAL
                    } else {
                        declCommentDashCount = 0
                    }
                }

                DeclSubstate.PI -> {
                    if (b == '?'.code) {
                        declPiQMarkSeen = true
                    } else if (b == '>'.code && declPiQMarkSeen) {
                        declPiQMarkSeen = false
                        declSubstate = DeclSubstate.NORMAL
                    } else {
                        declPiQMarkSeen = false
                    }
                }

                DeclSubstate.LT -> {
                    when (b) {
                        '!'.code -> declSubstate = DeclSubstate.LT_BANG
                        '?'.code -> {
                            declPiQMarkSeen = false
                            declSubstate = DeclSubstate.PI
                        }
                        else -> {
                            declSubstate = DeclSubstate.NORMAL
                            processDeclNormalByte(b)
                        }
                    }
                }

                DeclSubstate.LT_BANG -> {
                    if (b == '-'.code) {
                        declSubstate = DeclSubstate.LT_BANG_DASH
                    } else {
                        declSubstate = DeclSubstate.NORMAL
                        processDeclNormalByte(b)
                    }
                }

                DeclSubstate.LT_BANG_DASH -> {
                    if (b == '-'.code) {
                        declCommentDashCount = 0
                        declSubstate = DeclSubstate.COMMENT
                    } else {
                        declSubstate = DeclSubstate.NORMAL
                        processDeclNormalByte(b)
                    }
                }

                DeclSubstate.NORMAL -> processDeclNormalByte(b)
            }
        }

        private fun processDeclNormalByte(b: Int) {
            if (declQuote != 0) {
                if (b == declQuote) declQuote = 0
                return
            }
            when (b) {
                '\''.code, '"'.code -> declQuote = b
                '['.code -> declBracketDepth++
                ']'.code -> if (declBracketDepth > 0) declBracketDepth--
                '<'.code -> if (declBracketDepth > 0) declSubstate = DeclSubstate.LT
                '>'.code -> if (declBracketDepth == 0) {
                    textNodeBytes = 0L
                    state = State.TEXT
                }
            }
        }

        private companion object {
            val CDATA_OPEN_SUFFIX = intArrayOf(
                'C'.code, 'D'.code, 'A'.code, 'T'.code, 'A'.code, '['.code,
            )
        }
    }

    internal data class SniffedEncoding(
        val charsetName: String,
        val charset: Charset,
        val bomSkip: Int,
        val lossy: Boolean,
    )

    companion object {
        const val MAX_DOCX_BYTES: Long = 200L * 1024 * 1024
        const val MAX_TEXT_BYTES: Long = 200L * 1024 * 1024
        const val MAX_ZIP_ENTRIES: Int = 2_000
        const val MAX_DOCX_XML_BYTES: Long = 1024L * 1024 * 1024
        const val MAX_COMPRESSION_RATIO: Long = 200L
        internal const val ENTRY_CANCEL_CHECK_INTERVAL_BYTES: Long = 64L * 1024
        internal const val MAX_DOCX_TEXT_NODE_BYTES: Long = 8L * 1024 * 1024
        const val MAX_PASTE_CHARS: Int = 2_000_000
        const val MAX_STREAM_LINE_CHARS: Int = 8_192

        private const val MAGIC_PROBE_BYTES = 8
        private const val SNIFF_BUFFER_BYTES = 64 * 1024
        private const val READ_BUFFER_BYTES = 32 * 1024
        private const val DRAIN_BUFFER_BYTES = 8 * 1024
        private const val SKIP_SCRATCH_BYTES = 4 * 1024
        private const val RATIO_CHECK_MIN_COMPRESSED_BYTES = 64L * 1024
        private const val UTF16_SAMPLE_BYTES = 4096
        private const val DOCUMENT_XML_ENTRY = "word/document.xml"
        private const val WORD_NS = "http://schemas.openxmlformats.org/wordprocessingml/2006/main"
        private const val MC_NS = "http://schemas.openxmlformats.org/markup-compatibility/2006"

        private val OLE2_MAGIC = byteArrayOf(
            0xD0.toByte(), 0xCF.toByte(), 0x11.toByte(), 0xE0.toByte(),
            0xA1.toByte(), 0xB1.toByte(), 0x1A.toByte(), 0xE1.toByte(),
        )

        const val MSG_EMPTY = "这份文件里没有读到正文内容。"
        const val MSG_TEXT_TOO_LARGE = "文件太大了（超过 200 MB），请拆小一点再试，或直接复制粘贴正文。"
        const val MSG_DOCX_TOO_LARGE = "文件太大了（超过 200 MB），请拆小一点再试，或直接复制粘贴正文。"
        const val MSG_CONTENT_TOO_LARGE = "文档正文内容过多，没法一次装下，请拆小一点再试，或直接复制粘贴正文。"
        internal const val MSG_DOCX_NODE_TOO_LARGE =
            "这份 Word 文档里有一段内容太长，没法一次读进来，请拆成几段或另存为 .txt 再试，也可以直接复制粘贴正文。"
        const val MSG_UNSUPPORTED_DOC = "暂不支持旧版 .doc 格式，请在 Word 或 WPS 中另存为 .docx 或 .txt，也可以直接复制粘贴正文。"
        const val MSG_ENCRYPTED_OR_NOT_DOCX = "这个文档可能已加密，或不是标准的 .docx 文件。如果有密码，请先取消密码后重试；也可以另存为 .txt 或直接复制粘贴正文。"
        const val MSG_DAMAGED_DOCX = "这份 .docx 文件可能已损坏或格式不完整，读不到正文。请在 Word 或 WPS 中重新保存后再试，或直接复制粘贴正文。"
        const val MSG_READ_FAILED = "读取文件失败，请确认文件还在本地后重试。"

        internal fun isOle2(head: ByteArray): Boolean {
            if (head.size < OLE2_MAGIC.size) return false
            for (i in OLE2_MAGIC.indices) {
                if (head[i] != OLE2_MAGIC[i]) return false
            }
            return true
        }

        internal fun decodeTextBytes(bytes: ByteArray): DecodeResult {
            if (!hasBom(bytes)) {
                detectBomlessUtf16(bytes)?.let { return it }
            }
            val base = CharsetDetector.decode(bytes)
            if (!hasBom(bytes) && !base.lossy && base.charset == CharsetDetector.UTF8 &&
                base.text.indexOf('\u0000') >= 0 && bytes.size % 2 == 0
            ) {
                detectBomlessUtf16(bytes, allowLowRatio = true)?.let { return it }
            }
            return base
        }

        internal fun sniffTextEncoding(bytes: ByteArray, reachedEof: Boolean): SniffedEncoding {
            val n = bytes.size
            fun at(i: Int): Int = bytes[i].toInt() and 0xFF

            if (n >= 4) {
                when {
                    at(0) == 0xFF && at(1) == 0xFE && at(2) == 0x00 && at(3) == 0x00 -> {
                        val cs = runCatching { Charset.forName("UTF-32LE") }.getOrNull()
                        if (cs != null) return SniffedEncoding("UTF-32LE", cs, bomSkip = 4, lossy = false)
                    }
                    at(0) == 0x00 && at(1) == 0x00 && at(2) == 0xFE && at(3) == 0xFF -> {
                        val cs = runCatching { Charset.forName("UTF-32BE") }.getOrNull()
                        if (cs != null) return SniffedEncoding("UTF-32BE", cs, bomSkip = 4, lossy = false)
                    }
                }
            }
            if (n >= 3 && at(0) == 0xEF && at(1) == 0xBB && at(2) == 0xBF) {
                return SniffedEncoding(CharsetDetector.UTF8, Charsets.UTF_8, bomSkip = 3, lossy = false)
            }
            if (n >= 2) {
                when {
                    at(0) == 0xFF && at(1) == 0xFE ->
                        return SniffedEncoding("UTF-16LE", utf16le(), bomSkip = 2, lossy = false)
                    at(0) == 0xFE && at(1) == 0xFF ->
                        return SniffedEncoding("UTF-16BE", utf16be(), bomSkip = 2, lossy = false)
                }
            }

            detectBomlessUtf16Prefix(bytes, reachedEof)?.let { return it }

            val utf8CheckLen = if (reachedEof) bytes.size else trimTrailingIncompleteUtf8(bytes, bytes.size)
            val utf8Sample = if (utf8CheckLen > 0) {
                strictDecodePrefix(bytes, utf8CheckLen, Charsets.UTF_8, endOfInput = true)
            } else {
                ""
            }
            if (utf8Sample != null) {
                if (utf8Sample.indexOf('\u0000') >= 0) {
                    detectBomlessUtf16Prefix(bytes, reachedEof, allowLowRatio = true)?.let { return it }
                }
                return SniffedEncoding(CharsetDetector.UTF8, Charsets.UTF_8, bomSkip = 0, lossy = false)
            }

            gb18030OrGbk()?.let { gb ->
                if (strictDecodePrefix(bytes, bytes.size, gb, endOfInput = reachedEof) != null) {
                    return SniffedEncoding(CharsetDetector.GB18030, gb, bomSkip = 0, lossy = false)
                }
            }

            return SniffedEncoding(CharsetDetector.UTF8, Charsets.UTF_8, bomSkip = 0, lossy = true)
        }

        /**
         * 跳过缓冲区末尾至多 3 个被 64 KiB 边界截断的多字节 UTF-8 字符（首字节 + 0~2 续字节），
         * 避免合法 UTF-8 大文件在缓冲区边界处被误判回退 GB18030。
         */
        internal fun trimTrailingIncompleteUtf8(bytes: ByteArray, length: Int): Int {
            if (length <= 0) return 0
            var contCount = 0
            val maxLookback = minOf(3, length)
            while (contCount < maxLookback) {
                val b = bytes[length - 1 - contCount].toInt() and 0xFF
                if ((b and 0xC0) != 0x80) break
                contCount++
            }
            val leadIdx = length - 1 - contCount
            if (leadIdx < 0) {
                // Only continuation bytes at the very start of an empty prefix -> invalid UTF-8
                return length
            }
            val lead = bytes[leadIdx].toInt() and 0xFF
            val expectedLen = when {
                (lead and 0x80) == 0 -> 1
                (lead and 0xE0) == 0xC0 -> 2
                (lead and 0xF0) == 0xE0 -> 3
                (lead and 0xF8) == 0xF0 -> 4
                else -> return length
            }
            val actualLen = 1 + contCount
            return if (actualLen < expectedLen) leadIdx else length
        }

        private fun hasBom(bytes: ByteArray): Boolean {
            if (bytes.size >= 3 &&
                (bytes[0].toInt() and 0xFF) == 0xEF &&
                (bytes[1].toInt() and 0xFF) == 0xBB &&
                (bytes[2].toInt() and 0xFF) == 0xBF
            ) {
                return true
            }
            if (bytes.size >= 2) {
                val b0 = bytes[0].toInt() and 0xFF
                val b1 = bytes[1].toInt() and 0xFF
                if ((b0 == 0xFF && b1 == 0xFE) || (b0 == 0xFE && b1 == 0xFF)) return true
            }
            if (bytes.size >= 4) {
                val b0 = bytes[0].toInt() and 0xFF
                val b1 = bytes[1].toInt() and 0xFF
                val b2 = bytes[2].toInt() and 0xFF
                val b3 = bytes[3].toInt() and 0xFF
                if ((b0 == 0x00 && b1 == 0x00 && b2 == 0xFE && b3 == 0xFF)) return true
            }
            return false
        }

        private fun detectBomlessUtf16(bytes: ByteArray, allowLowRatio: Boolean = false): DecodeResult? {
            if (bytes.size < 4 || bytes.size % 2 != 0) return null
            val sampleLen = minOf(bytes.size, UTF16_SAMPLE_BYTES) and 0x7FFFFFFE
            val pairs = sampleLen / 2
            if (pairs <= 0) return null
            var evenZero = 0
            var oddZero = 0
            var i = 0
            while (i < sampleLen) {
                if (bytes[i] == 0.toByte()) evenZero++
                if (bytes[i + 1] == 0.toByte()) oddZero++
                i += 2
            }
            val minRatio = if (allowLowRatio) 0.01 else 0.25
            val candidateOrder: List<Pair<String, Charset>> = when {
                oddZero > evenZero &&
                    oddZero.toDouble() / pairs >= minRatio &&
                    evenZero.toDouble() / pairs < 0.05 ->
                    listOf("UTF-16LE" to Charsets.UTF_16LE)

                evenZero > oddZero &&
                    evenZero.toDouble() / pairs >= minRatio &&
                    oddZero.toDouble() / pairs < 0.05 ->
                    listOf("UTF-16BE" to Charsets.UTF_16BE)

                else -> emptyList()
            }
            for ((name, charset) in candidateOrder) {
                val text = strictDecodePrefix(bytes, bytes.size, charset, endOfInput = true) ?: continue
                if (text.indexOf('\u0000') >= 0) continue
                if (hasSuspiciousControlChars(text)) continue
                return DecodeResult(text = text, charset = name, lossy = false)
            }
            return null
        }

        private fun detectBomlessUtf16Prefix(
            bytes: ByteArray,
            reachedEof: Boolean,
            allowLowRatio: Boolean = false,
        ): SniffedEncoding? {
            if (bytes.size < 4) return null
            if (reachedEof && bytes.size % 2 != 0) return null
            val checkLen = bytes.size and 0x7FFFFFFE
            val sampleLen = minOf(checkLen, UTF16_SAMPLE_BYTES) and 0x7FFFFFFE
            val pairs = sampleLen / 2
            if (pairs <= 0) return null
            var evenZero = 0
            var oddZero = 0
            var i = 0
            while (i < sampleLen) {
                if (bytes[i] == 0.toByte()) evenZero++
                if (bytes[i + 1] == 0.toByte()) oddZero++
                i += 2
            }
            val minRatio = if (allowLowRatio) 0.01 else 0.25
            val candidateOrder: List<Pair<String, Charset>> = when {
                oddZero > evenZero &&
                    oddZero.toDouble() / pairs >= minRatio &&
                    evenZero.toDouble() / pairs < 0.05 ->
                    listOf("UTF-16LE" to utf16le())

                evenZero > oddZero &&
                    evenZero.toDouble() / pairs >= minRatio &&
                    oddZero.toDouble() / pairs < 0.05 ->
                    listOf("UTF-16BE" to utf16be())

                else -> emptyList()
            }
            for ((name, charset) in candidateOrder) {
                val text = strictDecodePrefix(bytes, checkLen, charset, endOfInput = reachedEof) ?: continue
                if (text.indexOf('\u0000') >= 0) continue
                if (hasSuspiciousControlChars(text)) continue
                return SniffedEncoding(charsetName = name, charset = charset, bomSkip = 0, lossy = false)
            }
            return null
        }

        private fun strictDecodePrefix(
            bytes: ByteArray,
            length: Int,
            charset: Charset,
            endOfInput: Boolean,
        ): String? {
            return try {
                val decoder = charset.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                val inBuf = ByteBuffer.wrap(bytes, 0, length)
                val outBuf = CharBuffer.allocate(length + 4)
                val res = decoder.decode(inBuf, outBuf, endOfInput)
                if (res.isError) return null
                if (endOfInput) {
                    val flushRes = decoder.flush(outBuf)
                    if (flushRes.isError) return null
                }
                outBuf.flip()
                outBuf.toString()
            } catch (_: Exception) {
                null
            }
        }

        private fun hasSuspiciousControlChars(text: String): Boolean {
            var count = 0
            val sample = minOf(text.length, 512)
            for (i in 0 until sample) {
                val ch = text[i]
                if (ch < ' ' && ch != '\n' && ch != '\r' && ch != '\t') {
                    count++
                    if (count > 2) return true
                }
            }
            return false
        }

        private fun gb18030OrGbk(): Charset? =
            runCatching { Charset.forName(CharsetDetector.GB18030) }.getOrNull()
                ?: runCatching { Charset.forName("GBK") }.getOrNull()

        private fun utf16le(): Charset =
            runCatching { Charset.forName("UTF-16LE") }.getOrDefault(Charsets.UTF_16LE)

        private fun utf16be(): Charset =
            runCatching { Charset.forName("UTF-16BE") }.getOrDefault(Charsets.UTF_16BE)

        internal fun normalizeText(text: String): String =
            text.withoutBom()
                .replace("\r\n", "\n")
                .replace('\r', '\n')
                .replace("\u0000", "")

        private fun readUpTo(input: InputStream, dest: ByteArray): Int {
            var total = 0
            while (total < dest.size) {
                val read = input.read(dest, total, dest.size - total)
                if (read < 0) break
                total += read
            }
            return total
        }
    }
}
