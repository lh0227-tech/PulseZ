package cc.pulsez.cardpack

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import java.nio.charset.StandardCharsets
import java.util.Base64
import java.util.zip.CRC32
import java.util.zip.DataFormatException
import java.util.zip.Inflater

/**
 * Error classifications when reading or validating character card containers.
 */
enum class CardReadError {
    /** File magic indicates JPEG (`FF D8 FF`) or WebP (`RIFF....WEBP`) re-encoded by IM apps. */
    COMPRESSED_BY_IM,

    /** Valid PNG container without `ccv3` or `chara` card metadata chunks. */
    NO_CARD_METADATA,

    /** Malformed container, bad CRC32, truncated stream, invalid Base64/UTF-8, or invalid JSON. */
    CORRUPTED_DATA,

    /** Safety cap exceeded (chunk size, decompressed size, ratio, Base64 length, JSON size/depth). */
    SIZE_LIMIT_EXCEEDED,
}

/**
 * Exception thrown by codecs when a read/write/validation operation fails.
 */
class CardPackException(
    val error: CardReadError,
    override val message: String,
    cause: Throwable? = null,
) : Exception(message, cause)

/**
 * Safety thresholds for PNG character card parsing and writing, including limits for text chunks,
 * decompressed data, Base64 payloads, JSON size, and nesting depth.
 */
data class PngLimits(
    val maxTextChunkBytes: Int = 4 * 1024 * 1024,
    val maxDecompressedTextBytes: Int = 4 * 1024 * 1024,
    val maxCompressionRatio: Int = 50,
    val maxBase64Chars: Int = 5_767_168, // 5.5 MiB
    val maxJsonBytes: Int = 4 * 1024 * 1024,
    val maxJsonNestingDepth: Int = 32,
) {
    companion object {
        val DEFAULT: PngLimits = PngLimits()
    }
}

/**
 * Result of reading character card JSON metadata from a PNG stream.
 */
sealed class PngCardReadResult {
    data class Success(
        val jsonText: String,
        val keyword: String,
        val chunkType: String,
    ) : PngCardReadResult()

    data class Failure(
        val error: CardReadError,
        val detail: String,
    ) : PngCardReadResult()
}

/**
 * Lossless streaming PNG Character Card (V1 / V2 / V3) codec.
 *
 * Specifications:
 * - W3C PNG Specification (https://www.w3.org/TR/png/): 8-byte header, big-endian chunks, CRC32 over type+data, `IEND` terminator.
 * - Character Card V3 (`SPEC_V3.md`) & SillyTavern `character-card-parser.js`: case-insensitive keyword matching,
 *   prioritizing `ccv3` over `chara`, with `iTXt` / `zTXt` fallback.
 */
object PngCardCodec {

    private val PNG_SIGNATURE = byteArrayOf(
        0x89.toByte(), 0x50, 0x4E, 0x47,
        0x0D, 0x0A, 0x1A, 0x0A,
    )

    private val IEND_BYTES = "IEND".toByteArray(StandardCharsets.US_ASCII)
    private val TEXT_BYTES = "tEXt".toByteArray(StandardCharsets.US_ASCII)
    private val IEND_CRC = crc32(IEND_BYTES, ByteArray(0))

    private const val INFLATE_BUFFER_SIZE = 8 * 1024
    private const val STREAM_SKIP_BUFFER_SIZE = 16 * 1024

    private val jsonParser = Json {
        isLenient = false
        ignoreUnknownKeys = true
    }

    private data class ChunkCandidate(
        val chunkType: String,
        val keyword: String,
        val data: ByteArray,
    )

    /**
     * Reads and validates card JSON metadata from [bytes].
     */
    fun read(bytes: ByteArray, limits: PngLimits = PngLimits.DEFAULT): PngCardReadResult =
        ByteArrayInputStream(bytes).use { read(it, limits) }

    /**
     * Streaming PNG reader. Validates magic bytes, scans chunks until `IEND`,
     * prioritizes `ccv3` over `chara` (`tEXt` over `iTXt`/`zTXt`), and enforces bomb caps.
     */
    fun read(input: InputStream, limits: PngLimits = PngLimits.DEFAULT): PngCardReadResult {
        val headerResult = checkMagicHeader(input)
        if (headerResult != null) return headerResult

        var ccv3Text: ChunkCandidate? = null
        var ccv3Fallback: ChunkCandidate? = null
        var charaText: ChunkCandidate? = null
        var charaFallback: ChunkCandidate? = null
        var foundIend = false

        val intBuf = ByteArray(4)
        val typeBuf = ByteArray(4)

        while (true) {
            val lenRead = readUpTo(input, intBuf, 4)
            if (lenRead == 0) {
                return PngCardReadResult.Failure(
                    CardReadError.CORRUPTED_DATA,
                    "Unexpected end of PNG stream before IEND",
                )
            }
            if (lenRead < 4) {
                return PngCardReadResult.Failure(
                    CardReadError.CORRUPTED_DATA,
                    "Truncated PNG chunk length",
                )
            }
            val length = readIntBigEndian(intBuf)
            if (length < 0) {
                return PngCardReadResult.Failure(
                    CardReadError.CORRUPTED_DATA,
                    "Invalid PNG chunk length",
                )
            }
            if (!readExact(input, typeBuf, 4)) {
                return PngCardReadResult.Failure(
                    CardReadError.CORRUPTED_DATA,
                    "Truncated PNG chunk type",
                )
            }
            val chunkType = String(typeBuf, StandardCharsets.US_ASCII)

            if (chunkType == "IEND") {
                if (!skipExact(input, length.toLong() + 4L)) {
                    return PngCardReadResult.Failure(
                        CardReadError.CORRUPTED_DATA,
                        "Truncated IEND chunk",
                    )
                }
                foundIend = true
                break
            }

            val isText = chunkType.equals("tEXt", ignoreCase = true)
            val isZtxt = chunkType.equals("zTXt", ignoreCase = true)
            val isItxt = chunkType.equals("iTXt", ignoreCase = true)

            if (isText || isZtxt || isItxt) {
                if (length > limits.maxTextChunkBytes) {
                    return PngCardReadResult.Failure(
                        CardReadError.SIZE_LIMIT_EXCEEDED,
                        "PNG text chunk ($chunkType) exceeds ${limits.maxTextChunkBytes} bytes",
                    )
                }
                val data = ByteArray(length)
                if (!readExact(input, data, length)) {
                    return PngCardReadResult.Failure(
                        CardReadError.CORRUPTED_DATA,
                        "Truncated PNG $chunkType chunk data",
                    )
                }
                val crcBuf = ByteArray(4)
                if (!readExact(input, crcBuf, 4)) {
                    return PngCardReadResult.Failure(
                        CardReadError.CORRUPTED_DATA,
                        "Truncated PNG $chunkType chunk CRC",
                    )
                }
                val keyword = extractKeyword(data) ?: continue
                val keywordLower = keyword.lowercase()
                if (keywordLower == "ccv3" || keywordLower == "chara") {
                    val expectedCrc = readIntBigEndian(crcBuf).toLong() and 0xFFFF_FFFFL
                    val actualCrc = crc32(typeBuf, data)
                    if (actualCrc != expectedCrc) {
                        return PngCardReadResult.Failure(
                            CardReadError.CORRUPTED_DATA,
                            "CRC32 mismatch on $chunkType ($keywordLower) chunk",
                        )
                    }
                    val canonicalType = when {
                        isText -> "tEXt"
                        isZtxt -> "zTXt"
                        else -> "iTXt"
                    }
                    val candidate = ChunkCandidate(canonicalType, keywordLower, data)
                    if (keywordLower == "ccv3") {
                        if (isText) {
                            if (ccv3Text == null) ccv3Text = candidate
                        } else {
                            if (ccv3Fallback == null) ccv3Fallback = candidate
                        }
                    } else {
                        if (isText) {
                            if (charaText == null) charaText = candidate
                        } else {
                            if (charaFallback == null) charaFallback = candidate
                        }
                    }
                }
            } else {
                if (!skipExact(input, length.toLong() + 4L)) {
                    return PngCardReadResult.Failure(
                        CardReadError.CORRUPTED_DATA,
                        "Truncated PNG $chunkType chunk",
                    )
                }
            }
        }

        if (!foundIend) {
            return PngCardReadResult.Failure(
                CardReadError.CORRUPTED_DATA,
                "PNG stream missing IEND chunk",
            )
        }

        val selected = ccv3Text ?: ccv3Fallback ?: charaText ?: charaFallback
            ?: return PngCardReadResult.Failure(
                CardReadError.NO_CARD_METADATA,
                "PNG has no ccv3 or chara metadata chunk",
            )

        return decodeCandidate(selected, limits)
    }

    /**
     * Losslessly injects or replaces `chara` (V2) and/or `ccv3` (V3) `tEXt` chunks into a PNG image.
     * Existing `chara` / `ccv3` text chunks are stripped; all image and other ancillary chunks are copied verbatim.
     */
    fun write(
        pngBytes: ByteArray,
        charaJson: String? = null,
        ccv3Json: String? = null,
        limits: PngLimits = PngLimits.DEFAULT,
    ): ByteArray {
        val out = ByteArrayOutputStream(pngBytes.size + 4096)
        ByteArrayInputStream(pngBytes).use { input ->
            write(input, out, charaJson, ccv3Json, limits)
        }
        return out.toByteArray()
    }

    /**
     * Streaming lossless PNG V2/V3 metadata writer.
     */
    fun write(
        pngInput: InputStream,
        output: OutputStream,
        charaJson: String? = null,
        ccv3Json: String? = null,
        limits: PngLimits = PngLimits.DEFAULT,
    ) {
        require(charaJson != null || ccv3Json != null) {
            "At least one of charaJson or ccv3Json must be provided"
        }

        val charaChunkData = charaJson?.let { buildTextChunkData("chara", it, limits) }
        val ccv3ChunkData = ccv3Json?.let { buildTextChunkData("ccv3", it, limits) }

        val magicError = checkMagicHeader(pngInput)
        if (magicError != null) {
            throw CardPackException(magicError.error, magicError.detail)
        }
        output.write(PNG_SIGNATURE)

        val intBuf = ByteArray(4)
        val typeBuf = ByteArray(4)
        val copyBuf = ByteArray(STREAM_SKIP_BUFFER_SIZE)
        var wroteIend = false

        while (true) {
            val lenRead = readUpTo(pngInput, intBuf, 4)
            if (lenRead == 0) break
            if (lenRead < 4) {
                throw CardPackException(CardReadError.CORRUPTED_DATA, "Truncated PNG chunk length")
            }
            val length = readIntBigEndian(intBuf)
            if (length < 0) {
                throw CardPackException(CardReadError.CORRUPTED_DATA, "Invalid PNG chunk length")
            }
            if (!readExact(pngInput, typeBuf, 4)) {
                throw CardPackException(CardReadError.CORRUPTED_DATA, "Truncated PNG chunk type")
            }
            val chunkType = String(typeBuf, StandardCharsets.US_ASCII)

            if (chunkType == "IEND") {
                if (!skipExact(pngInput, length.toLong() + 4L)) {
                    throw CardPackException(CardReadError.CORRUPTED_DATA, "Truncated IEND chunk")
                }
                if (charaChunkData != null) {
                    writeChunk(output, TEXT_BYTES, charaChunkData)
                }
                if (ccv3ChunkData != null) {
                    writeChunk(output, TEXT_BYTES, ccv3ChunkData)
                }
                writeIntBigEndian(output, 0)
                output.write(IEND_BYTES)
                writeIntBigEndian(output, IEND_CRC.toInt())
                wroteIend = true
                break
            }

            if (chunkType.equals("tEXt", ignoreCase = true) ||
                chunkType.equals("zTXt", ignoreCase = true) ||
                chunkType.equals("iTXt", ignoreCase = true)
            ) {
                if (length > limits.maxTextChunkBytes) {
                    throw CardPackException(
                        CardReadError.SIZE_LIMIT_EXCEEDED,
                        "Existing text chunk exceeds ${limits.maxTextChunkBytes} bytes",
                    )
                }
                val data = ByteArray(length)
                if (!readExact(pngInput, data, length)) {
                    throw CardPackException(CardReadError.CORRUPTED_DATA, "Truncated $chunkType chunk")
                }
                val crcBuf = ByteArray(4)
                if (!readExact(pngInput, crcBuf, 4)) {
                    throw CardPackException(CardReadError.CORRUPTED_DATA, "Truncated $chunkType CRC")
                }
                val keywordLower = extractKeyword(data)?.lowercase()
                if (keywordLower == "chara" || keywordLower == "ccv3") {
                    continue
                }
                output.write(intBuf)
                output.write(typeBuf)
                output.write(data)
                output.write(crcBuf)
            } else {
                output.write(intBuf)
                output.write(typeBuf)
                copyExact(pngInput, output, length.toLong() + 4L, copyBuf)
            }
        }

        if (!wroteIend) {
            throw CardPackException(CardReadError.CORRUPTED_DATA, "Input PNG missing IEND chunk")
        }
    }

    private fun checkMagicHeader(input: InputStream): PngCardReadResult.Failure? {
        val head = ByteArray(8)
        val read = readUpTo(input, head, 8)
        if (read < 3) {
            return PngCardReadResult.Failure(
                CardReadError.CORRUPTED_DATA,
                "File too short to be a PNG image",
            )
        }
        // JPEG: FF D8 FF
        if ((head[0].toInt() and 0xFF) == 0xFF &&
            (head[1].toInt() and 0xFF) == 0xD8 &&
            (head[2].toInt() and 0xFF) == 0xFF
        ) {
            return PngCardReadResult.Failure(
                CardReadError.COMPRESSED_BY_IM,
                "JPEG image detected (likely re-encoded by IM app)",
            )
        }
        // WebP: RIFF....WEBP (bytes 0..3 == RIFF, bytes 8..11 == WEBP)
        if (read >= 4 &&
            head[0] == 'R'.code.toByte() &&
            head[1] == 'I'.code.toByte() &&
            head[2] == 'F'.code.toByte() &&
            head[3] == 'F'.code.toByte()
        ) {
            if (read == 8) {
                val webp = ByteArray(4)
                if (readExact(input, webp, 4) &&
                    webp[0] == 'W'.code.toByte() &&
                    webp[1] == 'E'.code.toByte() &&
                    webp[2] == 'B'.code.toByte() &&
                    webp[3] == 'P'.code.toByte()
                ) {
                    return PngCardReadResult.Failure(
                        CardReadError.COMPRESSED_BY_IM,
                        "WebP image detected (likely re-encoded by IM app)",
                    )
                }
            }
            return PngCardReadResult.Failure(
                CardReadError.CORRUPTED_DATA,
                "RIFF container is not a valid PNG",
            )
        }
        if (read < 8 || !head.contentEquals(PNG_SIGNATURE)) {
            return PngCardReadResult.Failure(
                CardReadError.CORRUPTED_DATA,
                "Invalid PNG signature",
            )
        }
        return null
    }

    private fun decodeCandidate(candidate: ChunkCandidate, limits: PngLimits): PngCardReadResult {
        val data = candidate.data
        val nulIdx = data.indexOf(0)
        if (nulIdx <= 0 || nulIdx > 79) {
            return PngCardReadResult.Failure(
                CardReadError.CORRUPTED_DATA,
                "Invalid keyword delimiter in ${candidate.chunkType}",
            )
        }

        val rawTextBytes: ByteArray = when (candidate.chunkType) {
            "tEXt" -> data.copyOfRange(nulIdx + 1, data.size)
            "zTXt" -> {
                if (nulIdx + 2 > data.size) {
                    return PngCardReadResult.Failure(
                        CardReadError.CORRUPTED_DATA,
                        "Truncated zTXt header",
                    )
                }
                val compressionMethod = data[nulIdx + 1].toInt() and 0xFF
                if (compressionMethod != 0) {
                    return PngCardReadResult.Failure(
                        CardReadError.CORRUPTED_DATA,
                        "Unsupported zTXt compression method: $compressionMethod",
                    )
                }
                when (val inflated = inflateBounded(data, nulIdx + 2, limits)) {
                    is InflateResult.Ok -> inflated.bytes
                    is InflateResult.Err -> return inflated.failure
                }
            }
            "iTXt" -> {
                if (nulIdx + 3 > data.size) {
                    return PngCardReadResult.Failure(
                        CardReadError.CORRUPTED_DATA,
                        "Truncated iTXt header",
                    )
                }
                val compressionFlag = data[nulIdx + 1].toInt() and 0xFF
                val compressionMethod = data[nulIdx + 2].toInt() and 0xFF
                val langEnd = indexOfByte(data, 0, nulIdx + 3)
                if (langEnd < 0) {
                    return PngCardReadResult.Failure(
                        CardReadError.CORRUPTED_DATA,
                        "Missing iTXt language tag terminator",
                    )
                }
                val transEnd = indexOfByte(data, 0, langEnd + 1)
                if (transEnd < 0) {
                    return PngCardReadResult.Failure(
                        CardReadError.CORRUPTED_DATA,
                        "Missing iTXt translated keyword terminator",
                    )
                }
                val textStart = transEnd + 1
                when (compressionFlag) {
                    0 -> data.copyOfRange(textStart, data.size)
                    1 -> {
                        if (compressionMethod != 0) {
                            return PngCardReadResult.Failure(
                                CardReadError.CORRUPTED_DATA,
                                "Unsupported iTXt compression method: $compressionMethod",
                            )
                        }
                        when (val inflated = inflateBounded(data, textStart, limits)) {
                            is InflateResult.Ok -> inflated.bytes
                            is InflateResult.Err -> return inflated.failure
                        }
                    }
                    else -> return PngCardReadResult.Failure(
                        CardReadError.CORRUPTED_DATA,
                        "Invalid iTXt compression flag: $compressionFlag",
                    )
                }
            }
            else -> return PngCardReadResult.Failure(
                CardReadError.CORRUPTED_DATA,
                "Unsupported chunk type: ${candidate.chunkType}",
            )
        }

        // Fallback for iTXt/zTXt tools that stored raw UTF-8 JSON instead of Base64
        if (candidate.chunkType != "tEXt") {
            val maybeUtf8 = decodeStrictUtf8OrNull(rawTextBytes)
            val trimmed = maybeUtf8?.trimStart()
            if (trimmed != null && trimmed.startsWith("{")) {
                return validateAndWrapJson(
                    rawTextBytes.size,
                    maybeUtf8,
                    candidate.keyword,
                    candidate.chunkType,
                    limits,
                )
            }
        }

        if (rawTextBytes.size > limits.maxBase64Chars) {
            return PngCardReadResult.Failure(
                CardReadError.SIZE_LIMIT_EXCEEDED,
                "Base64 payload exceeds ${limits.maxBase64Chars} characters",
            )
        }

        val cleanedBase64 = stripAsciiWhitespace(rawTextBytes)
        if (cleanedBase64.length > limits.maxBase64Chars) {
            return PngCardReadResult.Failure(
                CardReadError.SIZE_LIMIT_EXCEEDED,
                "Base64 payload exceeds ${limits.maxBase64Chars} characters",
            )
        }
        val paddedBase64 = padBase64(cleanedBase64)
            ?: return PngCardReadResult.Failure(
                CardReadError.CORRUPTED_DATA,
                "Invalid Base64 length in ${candidate.keyword}",
            )

        val decodedJsonBytes = try {
            Base64.getDecoder().decode(paddedBase64)
        } catch (e: IllegalArgumentException) {
            return PngCardReadResult.Failure(
                CardReadError.CORRUPTED_DATA,
                "Invalid Base64 payload in ${candidate.keyword}: ${e.message}",
            )
        }

        if (decodedJsonBytes.size > limits.maxJsonBytes) {
            return PngCardReadResult.Failure(
                CardReadError.SIZE_LIMIT_EXCEEDED,
                "Decoded JSON exceeds ${limits.maxJsonBytes} bytes",
            )
        }

        val jsonText = decodeStrictUtf8OrNull(decodedJsonBytes)
            ?: return PngCardReadResult.Failure(
                CardReadError.CORRUPTED_DATA,
                "Decoded card payload is not valid UTF-8",
            )

        return validateAndWrapJson(
            decodedJsonBytes.size,
            jsonText,
            candidate.keyword,
            candidate.chunkType,
            limits,
        )
    }

    private fun validateAndWrapJson(
        jsonByteLength: Int,
        jsonText: String,
        keyword: String,
        chunkType: String,
        limits: PngLimits,
    ): PngCardReadResult {
        if (jsonByteLength > limits.maxJsonBytes) {
            return PngCardReadResult.Failure(
                CardReadError.SIZE_LIMIT_EXCEEDED,
                "JSON exceeds ${limits.maxJsonBytes} bytes",
            )
        }
        val depth = JsonSafety.measureDepthOrExceeded(jsonText, limits.maxJsonNestingDepth)
        if (depth < 0) {
            return PngCardReadResult.Failure(
                CardReadError.SIZE_LIMIT_EXCEEDED,
                "JSON nesting depth exceeds ${limits.maxJsonNestingDepth}",
            )
        }
        val parsed = try {
            jsonParser.parseToJsonElement(jsonText)
        } catch (e: Exception) {
            return PngCardReadResult.Failure(
                CardReadError.CORRUPTED_DATA,
                "Malformed JSON in $keyword: ${e.message}",
            )
        }
        if (parsed !is JsonObject) {
            return PngCardReadResult.Failure(
                CardReadError.CORRUPTED_DATA,
                "Card JSON root in $keyword is not a JSON object",
            )
        }
        return PngCardReadResult.Success(
            jsonText = jsonText,
            keyword = keyword,
            chunkType = chunkType,
        )
    }

    private sealed class InflateResult {
        data class Ok(val bytes: ByteArray) : InflateResult()
        data class Err(val failure: PngCardReadResult.Failure) : InflateResult()
    }

    private fun inflateBounded(data: ByteArray, offset: Int, limits: PngLimits): InflateResult {
        val compressedLen = (data.size - offset).coerceAtLeast(0)
        val inflater = Inflater()
        val out = ByteArrayOutputStream()
        val buf = ByteArray(INFLATE_BUFFER_SIZE)
        var totalOut = 0L
        return try {
            inflater.setInput(data, offset, compressedLen)
            while (!inflater.finished()) {
                val count = inflater.inflate(buf)
                if (count == 0) {
                    if (inflater.needsInput()) {
                        return InflateResult.Err(
                            PngCardReadResult.Failure(
                                CardReadError.CORRUPTED_DATA,
                                "Truncated zlib stream in PNG text chunk",
                            ),
                        )
                    }
                    if (inflater.needsDictionary()) {
                        return InflateResult.Err(
                            PngCardReadResult.Failure(
                                CardReadError.CORRUPTED_DATA,
                                "Unsupported preset zlib dictionary in PNG text chunk",
                            ),
                        )
                    }
                } else {
                    totalOut += count
                    if (totalOut > limits.maxDecompressedTextBytes) {
                        return InflateResult.Err(
                            PngCardReadResult.Failure(
                                CardReadError.SIZE_LIMIT_EXCEEDED,
                                "Decompressed PNG text chunk exceeds ${limits.maxDecompressedTextBytes} bytes",
                            ),
                        )
                    }
                    if (compressedLen > 0 && totalOut > compressedLen.toLong() * limits.maxCompressionRatio) {
                        return InflateResult.Err(
                            PngCardReadResult.Failure(
                                CardReadError.SIZE_LIMIT_EXCEEDED,
                                "PNG text chunk compression ratio exceeds ${limits.maxCompressionRatio}:1",
                            ),
                        )
                    }
                    out.write(buf, 0, count)
                }
            }
            InflateResult.Ok(out.toByteArray())
        } catch (e: DataFormatException) {
            InflateResult.Err(
                PngCardReadResult.Failure(
                    CardReadError.CORRUPTED_DATA,
                    "Corrupted zlib data in PNG text chunk: ${e.message}",
                ),
            )
        } finally {
            inflater.end()
        }
    }

    private fun buildTextChunkData(keyword: String, jsonText: String, limits: PngLimits): ByteArray {
        val jsonBytes = jsonText.toByteArray(StandardCharsets.UTF_8)
        if (jsonBytes.size > limits.maxJsonBytes) {
            throw CardPackException(
                CardReadError.SIZE_LIMIT_EXCEEDED,
                "Card JSON exceeds ${limits.maxJsonBytes} bytes",
            )
        }
        val b64Bytes = Base64.getEncoder().encode(jsonBytes)
        if (b64Bytes.size > limits.maxBase64Chars) {
            throw CardPackException(
                CardReadError.SIZE_LIMIT_EXCEEDED,
                "Base64 payload exceeds ${limits.maxBase64Chars} bytes",
            )
        }
        val kwBytes = keyword.toByteArray(StandardCharsets.ISO_8859_1)
        val totalLen = kwBytes.size + 1 + b64Bytes.size
        if (totalLen > limits.maxTextChunkBytes) {
            throw CardPackException(
                CardReadError.SIZE_LIMIT_EXCEEDED,
                "PNG tEXt chunk exceeds ${limits.maxTextChunkBytes} bytes",
            )
        }
        return ByteArray(totalLen).apply {
            System.arraycopy(kwBytes, 0, this, 0, kwBytes.size)
            this[kwBytes.size] = 0
            System.arraycopy(b64Bytes, 0, this, kwBytes.size + 1, b64Bytes.size)
        }
    }

    private fun writeChunk(output: OutputStream, typeBytes: ByteArray, data: ByteArray) {
        writeIntBigEndian(output, data.size)
        output.write(typeBytes)
        output.write(data)
        writeIntBigEndian(output, crc32(typeBytes, data).toInt())
    }

    private fun extractKeyword(data: ByteArray): String? {
        val maxSearch = minOf(data.size, 80)
        for (i in 0 until maxSearch) {
            if (data[i].toInt() == 0) {
                if (i == 0) return null
                return String(data, 0, i, StandardCharsets.ISO_8859_1)
            }
        }
        return null
    }

    private fun indexOfByte(data: ByteArray, target: Byte, fromIndex: Int): Int {
        for (i in fromIndex until data.size) {
            if (data[i] == target) return i
        }
        return -1
    }

    private fun stripAsciiWhitespace(bytes: ByteArray): String {
        val sb = StringBuilder(bytes.size)
        for (b in bytes) {
            val ch = (b.toInt() and 0xFF).toChar()
            if (ch != ' ' && ch != '\n' && ch != '\r' && ch != '\t') {
                sb.append(ch)
            }
        }
        return sb.toString()
    }

    private fun padBase64(s: String): String? = when (s.length % 4) {
        0 -> s
        1 -> null
        2 -> "$s=="
        3 -> "$s="
        else -> null
    }

    private fun decodeStrictUtf8OrNull(bytes: ByteArray): String? {
        val decoder = StandardCharsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
        return try {
            decoder.decode(ByteBuffer.wrap(bytes)).toString()
        } catch (_: CharacterCodingException) {
            null
        }
    }

    private fun crc32(typeBytes: ByteArray, data: ByteArray): Long {
        val crc = CRC32()
        crc.update(typeBytes)
        if (data.isNotEmpty()) crc.update(data)
        return crc.value
    }

    private fun readIntBigEndian(buf: ByteArray): Int =
        ((buf[0].toInt() and 0xFF) shl 24) or
            ((buf[1].toInt() and 0xFF) shl 16) or
            ((buf[2].toInt() and 0xFF) shl 8) or
            (buf[3].toInt() and 0xFF)

    private fun writeIntBigEndian(output: OutputStream, value: Int) {
        output.write((value ushr 24) and 0xFF)
        output.write((value ushr 16) and 0xFF)
        output.write((value ushr 8) and 0xFF)
        output.write(value and 0xFF)
    }

    private fun readUpTo(input: InputStream, buf: ByteArray, count: Int): Int {
        var total = 0
        while (total < count) {
            val r = input.read(buf, total, count - total)
            if (r < 0) break
            total += r
        }
        return total
    }

    private fun readExact(input: InputStream, buf: ByteArray, count: Int): Boolean =
        readUpTo(input, buf, count) == count

    private fun skipExact(input: InputStream, count: Long): Boolean {
        if (count < 0) return false
        var remaining = count
        val discard = ByteArray(minOf(count, STREAM_SKIP_BUFFER_SIZE.toLong()).toInt())
        while (remaining > 0) {
            val toRead = minOf(remaining, discard.size.toLong()).toInt()
            val r = input.read(discard, 0, toRead)
            if (r < 0) return false
            remaining -= r
        }
        return true
    }

    private fun copyExact(input: InputStream, output: OutputStream, count: Long, buf: ByteArray) {
        var remaining = count
        while (remaining > 0) {
            val toRead = minOf(remaining, buf.size.toLong()).toInt()
            val r = input.read(buf, 0, toRead)
            if (r < 0) {
                throw CardPackException(CardReadError.CORRUPTED_DATA, "Truncated PNG chunk stream")
            }
            output.write(buf, 0, r)
            remaining -= r
        }
    }
}
