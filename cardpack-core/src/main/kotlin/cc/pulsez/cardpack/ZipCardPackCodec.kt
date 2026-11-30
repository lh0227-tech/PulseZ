package cc.pulsez.cardpack

import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipException
import java.util.zip.ZipFile
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

/**
 * Error classifications for Open Role `.zip` package packing and unpacking.
 */
enum class ZipPackError {
    /** Input does not start with a valid ZIP signature (`PK\x03\x04` or `PK\x05\x06`). */
    NOT_ZIP,

    /** Valid ZIP archive, but missing `manifest.json` or `format != "open-role-zip"`. */
    NOT_OPEN_ROLE_ZIP,

    /** Unsupported `formatVersion` in `manifest.json`. */
    UNSUPPORTED_VERSION,

    /** Entry name failed Zip Slip path traversal / safety validation. */
    ZIP_SLIP_DETECTED,

    /** Entry count, per-entry size, total decompressed size, or compression ratio exceeded safety caps. */
    SIZE_LIMIT_EXCEEDED,

    /** Corrupted ZIP, CRC mismatch, SHA-256 mismatch, invalid UTF-8, or malformed JSON. */
    CORRUPTED_DATA,
}

/**
 * Exception thrown by [ZipCardPackCodec] on validation or I/O failure.
 */
class ZipPackException(
    val error: ZipPackError,
    override val message: String,
    cause: Throwable? = null,
) : Exception(message, cause)

/**
 * Safety thresholds for Open Role `.zip` packages.
 *
 * Limits bound memory use and prevent unexpectedly large or numerous archive entries.
 */
data class ZipPackLimits(
    val maxEntries: Int = 2_000,
    val maxTextJsonBytes: Long = 4L * 1024 * 1024,
    val maxScriptChunkBytes: Long = 32L * 1024 * 1024,
    val maxCoverBytes: Long = 16L * 1024 * 1024,
    val maxTotalDecompressedBytes: Long = 64L * 1024 * 1024,
    val maxCompressionRatio: Long = 50L,
) {
    companion object {
        val DEFAULT: ZipPackLimits = ZipPackLimits()
    }
}

/**
 * Cover image asset to bundle inside `assets/cover.<ext>`.
 */
data class OpenRoleCoverAsset(
    val extension: String,
    val bytes: ByteArray,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is OpenRoleCoverAsset) return false
        return extension == other.extension && bytes.contentEquals(other.bytes)
    }

    override fun hashCode(): Int = 31 * extension.hashCode() + bytes.contentHashCode()
}

/**
 * Streaming writer descriptor for a single script chunk (`scripts/001.txt`, etc.).
 */
class OpenRoleScriptChunkWriter(
    val fileName: String,
    val title: String = "",
    val charCount: Long = 0L,
    val writer: (OutputStream) -> Unit,
) {
    companion object {
        fun fromText(
            fileName: String,
            title: String = "",
            text: String,
        ): OpenRoleScriptChunkWriter {
            val bytes = text.toByteArray(StandardCharsets.UTF_8)
            return OpenRoleScriptChunkWriter(
                fileName = fileName,
                title = title,
                charCount = text.length.toLong(),
                writer = { out -> out.write(bytes) },
            )
        }
    }
}

/**
 * Optional multi-chunk script payload to pack into `scripts/`.
 */
data class OpenRoleScriptPack(
    val title: String = "",
    val retrievalMode: String = "",
    val aiRoleMode: String = "",
    val chunks: List<OpenRoleScriptChunkWriter>,
)

/**
 * Result of unpacking an Open Role `.zip` package.
 */
data class UnpackedRolePack(
    val manifest: OpenRoleManifest,
    val card: OpenCard,
    val lorebook: OpenLorebook? = null,
    val scriptIndex: OpenScriptIndex? = null,
    val scriptChunks: Map<String, ByteArray> = emptyMap(),
    val cover: OpenRoleCoverAsset? = null,
    val readmeText: String? = null,
)

/**
 * Codec for filename-agnostic Open Role `.zip` packages (`format = "open-role-zip"`).
 *
 * Internal layout:
 * - `manifest.json` (`format = "open-role-zip"`, `formatVersion = 1`, `privacyScrubbed`, `compat`, `sha256`)
 * - `card.json` (slimmed lossless [OpenCard])
 * - `lorebook.json` (optional slimmed lossless [OpenLorebook])
 * - `scripts/index.json` + `scripts/001.txt ...` (optional large script chunks, streamed)
 * - `assets/cover.<ext>` (optional original cover image)
 * - `角色简介.txt` (human-readable plain text preview)
 */
object ZipCardPackCodec {

    const val ENTRY_MANIFEST = "manifest.json"
    const val ENTRY_CARD = "card.json"
    const val ENTRY_LOREBOOK = "lorebook.json"
    const val ENTRY_SCRIPTS_INDEX = "scripts/index.json"
    const val ENTRY_README = "角色简介.txt"

    private const val STREAM_BUFFER_SIZE = 16 * 1024
    private const val ZIP_LOCAL_HEADER = 0x50_4B_03_04
    private const val ZIP_EMPTY_EOCD = 0x50_4B_05_06

    private val coverRegex = Regex("^assets/cover\\.([a-zA-Z0-9]+)$")
    private val scriptChunkRegex = Regex("^scripts/([^/]+\\.txt)$")
    private val safeScriptNameRegex = Regex("^[a-zA-Z0-9._-]+\\.txt$")

    private val manifestJson = Json {
        encodeDefaults = true
        ignoreUnknownKeys = true
        prettyPrint = true
    }

    private val parseJson = Json {
        ignoreUnknownKeys = true
    }

    /**
     * Validates that a ZIP file entry name cannot trigger Zip Slip path traversal.
     *
     * Rejects empty names, NUL bytes, backslashes `\`, leading `/`, `.` or `..` segments,
     * empty segments (`//` or trailing `/`), and Windows drive prefixes (`C:`).
     */
    fun isSafeFileEntryName(name: String): Boolean {
        if (name.isEmpty()) return false
        if (name.indexOf('\u0000') >= 0) return false
        if (name.indexOf('\\') >= 0) return false
        if (name.startsWith('/')) return false

        var start = 0
        while (true) {
            val slash = name.indexOf('/', start)
            val end = if (slash < 0) name.length else slash
            if (end == start) return false
            val len = end - start
            if (len >= 2 && name[start + 1] == ':' && name[start].isLetter()) return false
            if (len == 1 && name[start] == '.') return false
            if (len == 2 && name[start] == '.' && name[start + 1] == '.') return false
            if (slash < 0) break
            start = slash + 1
        }
        return true
    }

    /** Checks a ZIP directory entry name (trailing `/` stripped). */
    fun isSafeDirectoryEntryName(name: String): Boolean {
        val trimmed = name.removeSuffix("/")
        if (trimmed.isEmpty()) return false
        return isSafeFileEntryName(trimmed)
    }

    /**
     * Packs an [OpenCard] (and optional [lorebook], [scripts], [cover]) into a standard `.zip` stream.
     *
     * @return the written [OpenRoleManifest] with SHA-256 digests of all payload entries.
     */
    fun pack(
        output: OutputStream,
        card: OpenCard,
        lorebook: OpenLorebook? = card.characterBook,
        scripts: OpenRoleScriptPack? = null,
        cover: OpenRoleCoverAsset? = null,
        privacyScrubbed: Boolean = true,
        readmeOverride: String? = null,
        limits: ZipPackLimits = ZipPackLimits.DEFAULT,
    ): OpenRoleManifest {
        val effectiveLorebook = lorebook ?: card.characterBook
        val cardForFile = if (effectiveLorebook != null && card.characterBook != null) {
            card.copy(characterBook = null)
        } else {
            card
        }

        val shaMap = LinkedHashMap<String, String>()
        val cardBytes = CardNormalizer.encodeCardJson(cardForFile, prettyPrint = true)
            .toByteArray(StandardCharsets.UTF_8)
        validateWriteSize(ENTRY_CARD, cardBytes.size.toLong(), limits.maxTextJsonBytes)

        val lorebookBytes = effectiveLorebook?.let {
            CardNormalizer.encodeLorebookJson(it, prettyPrint = true).toByteArray(StandardCharsets.UTF_8)
        }
        if (lorebookBytes != null) {
            validateWriteSize(ENTRY_LOREBOOK, lorebookBytes.size.toLong(), limits.maxTextJsonBytes)
        }

        val readmeBytes = (readmeOverride ?: buildPlainReadme(cardForFile, effectiveLorebook))
            .toByteArray(StandardCharsets.UTF_8)
        validateWriteSize(ENTRY_README, readmeBytes.size.toLong(), limits.maxTextJsonBytes)

        val coverEntryName: String? = cover?.let { asset ->
            val ext = sanitizeCoverExtension(asset.extension)
            validateWriteSize("assets/cover.$ext", asset.bytes.size.toLong(), limits.maxCoverBytes)
            "assets/cover.$ext"
        }

        val zos = ZipOutputStream(output)
        zos.use { zipOut ->
            writeHashedEntry(zipOut, ENTRY_CARD, cardBytes, shaMap)
            if (lorebookBytes != null) {
                writeHashedEntry(zipOut, ENTRY_LOREBOOK, lorebookBytes, shaMap)
            }
            writeHashedEntry(zipOut, ENTRY_README, readmeBytes, shaMap)
            if (cover != null && coverEntryName != null) {
                writeHashedEntry(zipOut, coverEntryName, cover.bytes, shaMap)
            }

            if (scripts != null && scripts.chunks.isNotEmpty()) {
                val chunkMetas = ArrayList<OpenScriptChunkMeta>(scripts.chunks.size)
                val usedNames = HashSet<String>()
                scripts.chunks.forEachIndexed { idx, chunk ->
                    val safeFileName = chunk.fileName.ifBlank {
                        String.format("%03d.txt", idx + 1)
                    }
                    if (!safeScriptNameRegex.matches(safeFileName) || !usedNames.add(safeFileName)) {
                        throw ZipPackException(
                            ZipPackError.ZIP_SLIP_DETECTED,
                            "Invalid or duplicate script chunk file name: $safeFileName",
                        )
                    }
                    val entryPath = "scripts/$safeFileName"
                    val entry = ZipEntry(entryPath)
                    zipOut.putNextEntry(entry)
                    val digest = MessageDigest.getInstance("SHA-256")
                    var byteCount = 0L
                    val countingDigestOut = object : OutputStream() {
                        override fun write(b: Int) {
                            byteCount++
                            if (byteCount > limits.maxScriptChunkBytes) {
                                throw ZipPackException(
                                    ZipPackError.SIZE_LIMIT_EXCEEDED,
                                    "Script chunk $entryPath exceeds ${limits.maxScriptChunkBytes} bytes",
                                )
                            }
                            digest.update(b.toByte())
                            zipOut.write(b)
                        }

                        override fun write(b: ByteArray, off: Int, len: Int) {
                            byteCount += len
                            if (byteCount > limits.maxScriptChunkBytes) {
                                throw ZipPackException(
                                    ZipPackError.SIZE_LIMIT_EXCEEDED,
                                    "Script chunk $entryPath exceeds ${limits.maxScriptChunkBytes} bytes",
                                )
                            }
                            digest.update(b, off, len)
                            zipOut.write(b, off, len)
                        }
                    }
                    chunk.writer(countingDigestOut)
                    zipOut.closeEntry()

                    val hashHex = digest.digest().toHexLower()
                    shaMap[entryPath] = hashHex
                    chunkMetas += OpenScriptChunkMeta(
                        path = entryPath,
                        title = chunk.title,
                        charCount = chunk.charCount,
                        byteSize = byteCount,
                        sha256 = hashHex,
                    )
                }

                val scriptIndex = OpenScriptIndex(
                    title = scripts.title,
                    retrievalMode = scripts.retrievalMode,
                    aiRoleMode = scripts.aiRoleMode,
                    chunks = chunkMetas,
                )
                val indexBytes = manifestJson.encodeToString(scriptIndex).toByteArray(StandardCharsets.UTF_8)
                validateWriteSize(ENTRY_SCRIPTS_INDEX, indexBytes.size.toLong(), limits.maxTextJsonBytes)
                writeHashedEntry(zipOut, ENTRY_SCRIPTS_INDEX, indexBytes, shaMap)
            }

            val compat = card.compat ?: effectiveLorebook?.compat
            val manifest = OpenRoleManifest(
                format = OpenRoleManifest.FORMAT_OPEN_ROLE_ZIP,
                formatVersion = OpenRoleManifest.CURRENT_FORMAT_VERSION,
                privacyScrubbed = privacyScrubbed,
                compat = compat,
                sha256 = shaMap,
            )
            val manifestBytes = manifestJson.encodeToString(manifest).toByteArray(StandardCharsets.UTF_8)
            validateWriteSize(ENTRY_MANIFEST, manifestBytes.size.toLong(), limits.maxTextJsonBytes)
            zipOut.putNextEntry(ZipEntry(ENTRY_MANIFEST))
            zipOut.write(manifestBytes)
            zipOut.closeEntry()
            return manifest
        }
    }

    /** Convenience method packing to a [ByteArray]. */
    fun packToBytes(
        card: OpenCard,
        lorebook: OpenLorebook? = card.characterBook,
        scripts: OpenRoleScriptPack? = null,
        cover: OpenRoleCoverAsset? = null,
        privacyScrubbed: Boolean = true,
        readmeOverride: String? = null,
        limits: ZipPackLimits = ZipPackLimits.DEFAULT,
    ): ByteArray {
        val out = ByteArrayOutputStream()
        pack(out, card, lorebook, scripts, cover, privacyScrubbed, readmeOverride, limits)
        return out.toByteArray()
    }

    /**
     * Unpacks an Open Role `.zip` file using random-access [ZipFile] for strict Central Directory verification.
     *
     * Optional [scriptChunkSink] receives `scripts/<chunk>.txt` streams directly without holding 32 MiB chunks in RAM.
     */
    fun unpack(
        file: File,
        limits: ZipPackLimits = ZipPackLimits.DEFAULT,
        scriptChunkSink: ((path: String, input: InputStream) -> Unit)? = null,
    ): UnpackedRolePack {
        if (!file.isFile) {
            throw ZipPackException(ZipPackError.CORRUPTED_DATA, "Package file not found")
        }
        val head = ByteArray(4)
        file.inputStream().use { ins ->
            val r = ins.read(head)
            if (r < 4 || !isZipMagic(head)) {
                throw ZipPackException(ZipPackError.NOT_ZIP, "File is not a ZIP archive")
            }
        }
        val zip = try {
            ZipFile(file)
        } catch (e: ZipException) {
            throw ZipPackException(ZipPackError.CORRUPTED_DATA, "Failed to open ZIP: ${e.message}", e)
        } catch (e: IOException) {
            throw ZipPackException(ZipPackError.CORRUPTED_DATA, "Failed to open ZIP: ${e.message}", e)
        }

        zip.use { zf ->
            val entryMap = LinkedHashMap<String, ZipEntry>()
            var entryCount = 0
            val enumEntries = zf.entries()
            while (enumEntries.hasMoreElements()) {
                val entry = enumEntries.nextElement()
                entryCount++
                if (entryCount > limits.maxEntries) {
                    throw ZipPackException(
                        ZipPackError.SIZE_LIMIT_EXCEEDED,
                        "ZIP entry count exceeds ${limits.maxEntries}",
                    )
                }
                if (entry.isDirectory) {
                    if (!isSafeDirectoryEntryName(entry.name)) {
                        throw ZipPackException(
                            ZipPackError.ZIP_SLIP_DETECTED,
                            "Unsafe directory entry: ${entry.name}",
                        )
                    }
                    continue
                }
                if (!isSafeFileEntryName(entry.name)) {
                    throw ZipPackException(
                        ZipPackError.ZIP_SLIP_DETECTED,
                        "Unsafe file entry: ${entry.name}",
                    )
                }
                if (entryMap.putIfAbsent(entry.name, entry) != null) {
                    throw ZipPackException(
                        ZipPackError.CORRUPTED_DATA,
                        "Duplicate entry: ${entry.name}",
                    )
                }
            }

            val manifestEntry = entryMap[ENTRY_MANIFEST]
                ?: throw ZipPackException(ZipPackError.NOT_OPEN_ROLE_ZIP, "Missing manifest.json")

            var totalDecompressed = 0L

            fun readEntryBounded(entry: ZipEntry, maxBytes: Long): ByteArray {
                val declared = entry.size
                val compressed = entry.compressedSize
                if (declared > maxBytes) {
                    throw ZipPackException(
                        ZipPackError.SIZE_LIMIT_EXCEEDED,
                        "Entry ${entry.name} declared size exceeds $maxBytes bytes",
                    )
                }
                if (declared > 0 && exceedsRatio(declared, compressed, limits.maxCompressionRatio)) {
                    throw ZipPackException(
                        ZipPackError.SIZE_LIMIT_EXCEEDED,
                        "Entry ${entry.name} compression ratio exceeds ${limits.maxCompressionRatio}:1",
                    )
                }

                val out = ByteArrayOutputStream()
                val crc = CRC32()
                val buf = ByteArray(STREAM_BUFFER_SIZE)
                var readForEntry = 0L
                try {
                    val stream = zf.getInputStream(entry)
                        ?: throw ZipPackException(ZipPackError.CORRUPTED_DATA, "Cannot open ${entry.name}")
                    stream.use { ins ->
                        while (true) {
                            val n = ins.read(buf)
                            if (n < 0) break
                            if (n == 0) continue
                            readForEntry += n
                            if (readForEntry > maxBytes) {
                                throw ZipPackException(
                                    ZipPackError.SIZE_LIMIT_EXCEEDED,
                                    "Entry ${entry.name} exceeds $maxBytes bytes",
                                )
                            }
                            if (totalDecompressed + readForEntry > limits.maxTotalDecompressedBytes) {
                                throw ZipPackException(
                                    ZipPackError.SIZE_LIMIT_EXCEEDED,
                                    "Total decompressed bytes exceed ${limits.maxTotalDecompressedBytes}",
                                )
                            }
                            if (exceedsRatio(readForEntry, compressed, limits.maxCompressionRatio)) {
                                throw ZipPackException(
                                    ZipPackError.SIZE_LIMIT_EXCEEDED,
                                    "Entry ${entry.name} compression ratio exceeds ${limits.maxCompressionRatio}:1",
                                )
                            }
                            out.write(buf, 0, n)
                            crc.update(buf, 0, n)
                        }
                    }
                } catch (e: ZipPackException) {
                    throw e
                } catch (e: ZipException) {
                    throw ZipPackException(ZipPackError.CORRUPTED_DATA, "Corrupted entry ${entry.name}", e)
                } catch (e: IOException) {
                    throw ZipPackException(ZipPackError.CORRUPTED_DATA, "Failed reading ${entry.name}", e)
                }

                if (declared >= 0 && readForEntry != declared) {
                    throw ZipPackException(
                        ZipPackError.CORRUPTED_DATA,
                        "Entry ${entry.name} declared size mismatch",
                    )
                }
                if (entry.crc >= 0 && crc.value != entry.crc) {
                    throw ZipPackException(
                        ZipPackError.CORRUPTED_DATA,
                        "Entry ${entry.name} CRC32 mismatch",
                    )
                }
                totalDecompressed += readForEntry
                return out.toByteArray()
            }

            val manifestBytes = readEntryBounded(manifestEntry, limits.maxTextJsonBytes)
            val manifest = parseAndValidateManifest(decodeStrictUtf8(manifestBytes))
            val verifiedPaths = HashSet<String>()

            val cardEntry = entryMap[ENTRY_CARD]
                ?: throw ZipPackException(ZipPackError.CORRUPTED_DATA, "Missing card.json")
            val cardBytes = readEntryBounded(cardEntry, limits.maxTextJsonBytes)
            verifyDigestIfListed(manifest, ENTRY_CARD, cardBytes)
            verifiedPaths += ENTRY_CARD

            val lorebookBytes = entryMap[ENTRY_LOREBOOK]?.let { entry ->
                readEntryBounded(entry, limits.maxTextJsonBytes).also {
                    verifyDigestIfListed(manifest, ENTRY_LOREBOOK, it)
                    verifiedPaths += ENTRY_LOREBOOK
                }
            }

            val readmeText = entryMap[ENTRY_README]?.let { entry ->
                val bytes = readEntryBounded(entry, limits.maxTextJsonBytes)
                verifyDigestIfListed(manifest, ENTRY_README, bytes)
                verifiedPaths += ENTRY_README
                decodeStrictUtf8(bytes)
            }

            val coverEntry = entryMap.entries.firstOrNull { coverRegex.matches(it.key) }
            val cover = coverEntry?.let { (path, entry) ->
                val bytes = readEntryBounded(entry, limits.maxCoverBytes)
                verifyDigestIfListed(manifest, path, bytes)
                verifiedPaths += path
                val ext = coverRegex.matchEntire(path)!!.groupValues[1].lowercase()
                OpenRoleCoverAsset(ext, bytes)
            }

            val scriptIndex = entryMap[ENTRY_SCRIPTS_INDEX]?.let { entry ->
                val bytes = readEntryBounded(entry, limits.maxTextJsonBytes)
                verifyDigestIfListed(manifest, ENTRY_SCRIPTS_INDEX, bytes)
                verifiedPaths += ENTRY_SCRIPTS_INDEX
                parseScriptIndex(decodeStrictUtf8(bytes))
            }

            val scriptChunks = LinkedHashMap<String, ByteArray>()
            for ((path, entry) in entryMap) {
                if (!scriptChunkRegex.matches(path)) continue
                if (scriptChunkSink != null) {
                    val compressed = entry.compressedSize
                    val declared = entry.size
                    if (declared > limits.maxScriptChunkBytes) {
                        throw ZipPackException(
                            ZipPackError.SIZE_LIMIT_EXCEEDED,
                            "Script chunk $path exceeds ${limits.maxScriptChunkBytes} bytes",
                        )
                    }
                    if (declared > 0 && exceedsRatio(declared, compressed, limits.maxCompressionRatio)) {
                        throw ZipPackException(
                            ZipPackError.SIZE_LIMIT_EXCEEDED,
                            "Script chunk $path compression ratio exceeds ${limits.maxCompressionRatio}:1",
                        )
                    }
                    val digest = MessageDigest.getInstance("SHA-256")
                    val crc = CRC32()
                    var chunkBytes = 0L
                    val rawStream = zf.getInputStream(entry)
                        ?: throw ZipPackException(ZipPackError.CORRUPTED_DATA, "Cannot open $path")
                    val guardedStream = object : InputStream() {
                        override fun read(): Int {
                            val b = rawStream.read()
                            if (b >= 0) {
                                account(1)
                                digest.update(b.toByte())
                                crc.update(b)
                            }
                            return b
                        }

                        override fun read(b: ByteArray, off: Int, len: Int): Int {
                            val n = rawStream.read(b, off, len)
                            if (n > 0) {
                                account(n)
                                digest.update(b, off, n)
                                crc.update(b, off, n)
                            }
                            return n
                        }

                        private fun account(delta: Int) {
                            chunkBytes += delta
                            if (chunkBytes > limits.maxScriptChunkBytes) {
                                throw ZipPackException(
                                    ZipPackError.SIZE_LIMIT_EXCEEDED,
                                    "Script chunk $path exceeds ${limits.maxScriptChunkBytes} bytes",
                                )
                            }
                            if (totalDecompressed + chunkBytes > limits.maxTotalDecompressedBytes) {
                                throw ZipPackException(
                                    ZipPackError.SIZE_LIMIT_EXCEEDED,
                                    "Total decompressed bytes exceed ${limits.maxTotalDecompressedBytes}",
                                )
                            }
                            if (exceedsRatio(chunkBytes, compressed, limits.maxCompressionRatio)) {
                                throw ZipPackException(
                                    ZipPackError.SIZE_LIMIT_EXCEEDED,
                                    "Script chunk $path compression ratio exceeds ${limits.maxCompressionRatio}:1",
                                )
                            }
                        }

                        override fun close() {
                            rawStream.close()
                        }
                    }
                    guardedStream.use { scriptChunkSink(path, it) }
                    if (declared >= 0 && chunkBytes != declared) {
                        throw ZipPackException(ZipPackError.CORRUPTED_DATA, "Script chunk $path size mismatch")
                    }
                    if (entry.crc >= 0 && crc.value != entry.crc) {
                        throw ZipPackException(ZipPackError.CORRUPTED_DATA, "Script chunk $path CRC32 mismatch")
                    }
                    totalDecompressed += chunkBytes
                    val expectedHash = manifest.sha256[path]
                    if (expectedHash != null) {
                        verifyExpectedDigest(
                            path = path,
                            expectedHash = expectedHash,
                            actualHash = digest.digest().toHexLower(),
                        )
                    }
                    verifiedPaths += path
                } else {
                    val bytes = readEntryBounded(entry, limits.maxScriptChunkBytes)
                    verifyDigestIfListed(manifest, path, bytes)
                    verifiedPaths += path
                    scriptChunks[path] = bytes
                }
            }

            // Use the same manifest integrity checks as the streaming decoder.
            validateManifestSha256Entries(manifest)
            for ((path, expectedHash) in manifest.sha256) {
                if (path in verifiedPaths) continue
                val entry = entryMap[path]
                    ?: throw ZipPackException(
                        ZipPackError.CORRUPTED_DATA,
                        "Missing entry listed in manifest sha256: $path",
                    )
                val bytes = readEntryBounded(entry, entryLimitFor(path, limits))
                verifyExpectedDigest(path = path, expectedHash = expectedHash, actualHash = sha256Hex(bytes))
                verifiedPaths += path
            }

            return assembleUnpackedPack(
                manifest = manifest,
                cardBytes = cardBytes,
                lorebookBytes = lorebookBytes,
                scriptIndex = scriptIndex,
                scriptChunks = scriptChunks,
                cover = cover,
                readmeText = readmeText,
            )
        }
    }

    /** Convenience method unpacking from a [ByteArray]. */
    fun unpack(bytes: ByteArray, limits: ZipPackLimits = ZipPackLimits.DEFAULT): UnpackedRolePack =
        ByteArrayInputStream(bytes).use { unpack(it, limits) }

    /**
     * Streaming unpack from an arbitrary [InputStream] (e.g. Android `ContentResolver.openInputStream`).
     * Enforces Zip Slip, entry count, per-entry size, total decompressed size, compression ratio, and SHA-256.
     */
    fun unpack(
        input: InputStream,
        limits: ZipPackLimits = ZipPackLimits.DEFAULT,
    ): UnpackedRolePack {
        val buffered = input.buffered()
        buffered.mark(4)
        val head = ByteArray(4)
        var headRead = 0
        while (headRead < 4) {
            val r = buffered.read(head, headRead, 4 - headRead)
            if (r < 0) break
            headRead += r
        }
        if (headRead < 4 || !isZipMagic(head)) {
            throw ZipPackException(ZipPackError.NOT_ZIP, "Stream is not a ZIP archive")
        }
        buffered.reset()

        val zis = ZipInputStream(buffered)
        var entryCount = 0
        var totalDecompressed = 0L

        val collectedBytes = LinkedHashMap<String, ByteArray>()
        val actualHashes = LinkedHashMap<String, String>()
        val seenFileEntries = HashSet<String>()
        var manifestBytes: ByteArray? = null
        var cardBytes: ByteArray? = null
        var lorebookBytes: ByteArray? = null
        var scriptIndexBytes: ByteArray? = null
        var readmeBytes: ByteArray? = null
        var coverPath: String? = null
        var coverBytes: ByteArray? = null
        val scriptChunks = LinkedHashMap<String, ByteArray>()

        try {
            while (true) {
                val entry = zis.nextEntry ?: break
                entryCount++
                if (entryCount > limits.maxEntries) {
                    throw ZipPackException(
                        ZipPackError.SIZE_LIMIT_EXCEEDED,
                        "ZIP entry count exceeds ${limits.maxEntries}",
                    )
                }
                if (entry.isDirectory) {
                    if (!isSafeDirectoryEntryName(entry.name)) {
                        throw ZipPackException(
                            ZipPackError.ZIP_SLIP_DETECTED,
                            "Unsafe directory entry: ${entry.name}",
                        )
                    }
                    zis.closeEntry()
                    continue
                }
                if (!isSafeFileEntryName(entry.name)) {
                    throw ZipPackException(
                        ZipPackError.ZIP_SLIP_DETECTED,
                        "Unsafe file entry: ${entry.name}",
                    )
                }

                val name = entry.name
                if (!seenFileEntries.add(name)) {
                    throw ZipPackException(
                        ZipPackError.CORRUPTED_DATA,
                        "Duplicate entry: $name",
                    )
                }
                val entryLimit = entryLimitFor(name, limits)

                val out = ByteArrayOutputStream()
                val buf = ByteArray(STREAM_BUFFER_SIZE)
                var readForEntry = 0L
                val declared = entry.size
                if (declared > entryLimit) {
                    throw ZipPackException(
                        ZipPackError.SIZE_LIMIT_EXCEEDED,
                        "Entry $name declared size exceeds $entryLimit bytes",
                    )
                }

                while (true) {
                    val n = zis.read(buf)
                    if (n < 0) break
                    if (n == 0) continue
                    readForEntry += n
                    if (readForEntry > entryLimit) {
                        throw ZipPackException(
                            ZipPackError.SIZE_LIMIT_EXCEEDED,
                            "Entry $name exceeds $entryLimit bytes",
                        )
                    }
                    if (totalDecompressed + readForEntry > limits.maxTotalDecompressedBytes) {
                        throw ZipPackException(
                            ZipPackError.SIZE_LIMIT_EXCEEDED,
                            "Total decompressed bytes exceed ${limits.maxTotalDecompressedBytes}",
                        )
                    }
                    val compressedDuringRead = entry.compressedSize
                    if (compressedDuringRead > 0 &&
                        exceedsRatio(readForEntry, compressedDuringRead, limits.maxCompressionRatio)
                    ) {
                        throw ZipPackException(
                            ZipPackError.SIZE_LIMIT_EXCEEDED,
                            "Entry $name compression ratio exceeds ${limits.maxCompressionRatio}:1",
                        )
                    }
                    out.write(buf, 0, n)
                }
                zis.closeEntry()

                val compressedAfter = entry.compressedSize
                if (compressedAfter > 0 &&
                    exceedsRatio(readForEntry, compressedAfter, limits.maxCompressionRatio)
                ) {
                    throw ZipPackException(
                        ZipPackError.SIZE_LIMIT_EXCEEDED,
                        "Entry $name compression ratio exceeds ${limits.maxCompressionRatio}:1",
                    )
                }

                totalDecompressed += readForEntry
                val bytes = out.toByteArray()
                val hash = sha256Hex(bytes)

                when {
                    name == ENTRY_MANIFEST -> if (manifestBytes == null) manifestBytes = bytes
                    name == ENTRY_CARD -> if (cardBytes == null) {
                        cardBytes = bytes
                        actualHashes[name] = hash
                    }
                    name == ENTRY_LOREBOOK -> if (lorebookBytes == null) {
                        lorebookBytes = bytes
                        actualHashes[name] = hash
                    }
                    name == ENTRY_SCRIPTS_INDEX -> if (scriptIndexBytes == null) {
                        scriptIndexBytes = bytes
                        actualHashes[name] = hash
                    }
                    name == ENTRY_README -> if (readmeBytes == null) {
                        readmeBytes = bytes
                        actualHashes[name] = hash
                    }
                    coverRegex.matches(name) -> if (coverBytes == null) {
                        coverPath = name
                        coverBytes = bytes
                        actualHashes[name] = hash
                    }
                    scriptChunkRegex.matches(name) -> if (!scriptChunks.containsKey(name)) {
                        scriptChunks[name] = bytes
                        actualHashes[name] = hash
                    }
                    else -> {
                        collectedBytes.putIfAbsent(name, bytes)
                        actualHashes.putIfAbsent(name, hash)
                    }
                }
            }
        } catch (e: ZipPackException) {
            throw e
        } catch (e: ZipException) {
            throw ZipPackException(ZipPackError.CORRUPTED_DATA, "Corrupted ZIP stream: ${e.message}", e)
        } catch (e: IOException) {
            throw ZipPackException(ZipPackError.CORRUPTED_DATA, "Failed reading ZIP stream: ${e.message}", e)
        }

        val mBytes = manifestBytes
            ?: throw ZipPackException(ZipPackError.NOT_OPEN_ROLE_ZIP, "Missing manifest.json")
        val manifest = parseAndValidateManifest(decodeStrictUtf8(mBytes))

        val cBytes = cardBytes
            ?: throw ZipPackException(ZipPackError.CORRUPTED_DATA, "Missing card.json")

        // Use the same manifest integrity checks as the file-based decoder.
        validateManifestSha256Entries(manifest)
        for ((path, expectedHash) in manifest.sha256) {
            val actualHash = actualHashes[path]
                ?: throw ZipPackException(ZipPackError.CORRUPTED_DATA, "Missing entry listed in manifest sha256: $path")
            verifyExpectedDigest(path = path, expectedHash = expectedHash, actualHash = actualHash)
        }

        val cover = if (coverPath != null && coverBytes != null) {
            val ext = coverRegex.matchEntire(coverPath)!!.groupValues[1].lowercase()
            OpenRoleCoverAsset(ext, coverBytes)
        } else {
            null
        }

        val scriptIndex = scriptIndexBytes?.let { parseScriptIndex(decodeStrictUtf8(it)) }
        val readmeText = readmeBytes?.let { decodeStrictUtf8(it) }

        return assembleUnpackedPack(
            manifest = manifest,
            cardBytes = cBytes,
            lorebookBytes = lorebookBytes,
            scriptIndex = scriptIndex,
            scriptChunks = scriptChunks,
            cover = cover,
            readmeText = readmeText,
        )
    }

    private fun assembleUnpackedPack(
        manifest: OpenRoleManifest,
        cardBytes: ByteArray,
        lorebookBytes: ByteArray?,
        scriptIndex: OpenScriptIndex?,
        scriptChunks: Map<String, ByteArray>,
        cover: OpenRoleCoverAsset?,
        readmeText: String?,
    ): UnpackedRolePack {
        val rawCard = CardNormalizer.decodeCardJson(decodeStrictUtf8(cardBytes))
        val lorebook = lorebookBytes?.let { CardNormalizer.decodeLorebookJson(decodeStrictUtf8(it)) }
        val finalCard = if (lorebook != null && rawCard.characterBook == null) {
            rawCard.copy(characterBook = lorebook)
        } else {
            rawCard
        }
        return UnpackedRolePack(
            manifest = manifest,
            card = finalCard,
            lorebook = lorebook ?: finalCard.characterBook,
            scriptIndex = scriptIndex,
            scriptChunks = scriptChunks,
            cover = cover,
            readmeText = readmeText,
        )
    }

    private fun parseAndValidateManifest(text: String): OpenRoleManifest {
        val manifest = try {
            parseJson.decodeFromString<OpenRoleManifest>(text)
        } catch (e: Exception) {
            throw ZipPackException(ZipPackError.CORRUPTED_DATA, "Malformed manifest.json: ${e.message}", e)
        }
        if (manifest.format != OpenRoleManifest.FORMAT_OPEN_ROLE_ZIP) {
            throw ZipPackException(
                ZipPackError.NOT_OPEN_ROLE_ZIP,
                "Unexpected package format: ${manifest.format}",
            )
        }
        if (manifest.formatVersion < 1 || manifest.formatVersion > OpenRoleManifest.CURRENT_FORMAT_VERSION) {
            throw ZipPackException(
                ZipPackError.UNSUPPORTED_VERSION,
                "Unsupported open-role-zip formatVersion: ${manifest.formatVersion}",
            )
        }
        return manifest
    }

    private fun parseScriptIndex(text: String): OpenScriptIndex = try {
        parseJson.decodeFromString(text)
    } catch (e: Exception) {
        throw ZipPackException(ZipPackError.CORRUPTED_DATA, "Malformed scripts/index.json: ${e.message}", e)
    }

    private fun entryLimitFor(name: String, limits: ZipPackLimits): Long = when {
        name == ENTRY_MANIFEST ||
            name == ENTRY_CARD ||
            name == ENTRY_LOREBOOK ||
            name == ENTRY_SCRIPTS_INDEX ||
            name == ENTRY_README -> limits.maxTextJsonBytes
        coverRegex.matches(name) -> limits.maxCoverBytes
        scriptChunkRegex.matches(name) -> limits.maxScriptChunkBytes
        else -> limits.maxTextJsonBytes
    }

    private fun validateManifestSha256Entries(manifest: OpenRoleManifest) {
        val cardHash = manifest.sha256[ENTRY_CARD]
        if (cardHash == null || cardHash.isBlank()) {
            throw ZipPackException(
                ZipPackError.CORRUPTED_DATA,
                "Missing or blank SHA-256 for $ENTRY_CARD",
            )
        }
        for ((path, expectedHash) in manifest.sha256) {
            if (expectedHash.isBlank()) {
                throw ZipPackException(
                    ZipPackError.CORRUPTED_DATA,
                    "Blank SHA-256 for $path",
                )
            }
        }
    }

    private fun verifyDigestIfListed(manifest: OpenRoleManifest, path: String, bytes: ByteArray) {
        val expected = manifest.sha256[path] ?: return
        verifyExpectedDigest(path = path, expectedHash = expected, actualHash = sha256Hex(bytes))
    }

    private fun verifyExpectedDigest(path: String, expectedHash: String, actualHash: String) {
        if (expectedHash.isBlank()) {
            throw ZipPackException(ZipPackError.CORRUPTED_DATA, "Blank SHA-256 for $path")
        }
        if (!actualHash.equals(expectedHash, ignoreCase = true)) {
            throw ZipPackException(ZipPackError.CORRUPTED_DATA, "SHA-256 mismatch for $path")
        }
    }

    private fun writeHashedEntry(
        zipOut: ZipOutputStream,
        entryName: String,
        bytes: ByteArray,
        shaMap: MutableMap<String, String>,
    ) {
        zipOut.putNextEntry(ZipEntry(entryName))
        zipOut.write(bytes)
        zipOut.closeEntry()
        shaMap[entryName] = sha256Hex(bytes)
    }

    private fun validateWriteSize(name: String, size: Long, limit: Long) {
        if (size > limit) {
            throw ZipPackException(
                ZipPackError.SIZE_LIMIT_EXCEEDED,
                "Entry $name ($size bytes) exceeds $limit bytes",
            )
        }
    }

    private fun sanitizeCoverExtension(ext: String): String {
        val cleaned = ext.trim().removePrefix(".").lowercase().filter { it in 'a'..'z' || it in '0'..'9' }
        return cleaned.ifEmpty { "png" }
    }

    private fun buildPlainReadme(card: OpenCard, lorebook: OpenLorebook?): String {
        val displayName = card.nickname?.takeIf { it.isNotBlank() } ?: card.name.ifBlank { "未命名角色" }
        val sb = StringBuilder()
        sb.appendLine("角色名称：$displayName")
        if (card.characterVersion.isNotBlank()) {
            sb.appendLine("版本：${card.characterVersion}")
        }
        if (card.creator.isNotBlank()) {
            sb.appendLine("作者：${card.creator}")
        }
        if (card.description.isNotBlank()) {
            sb.appendLine()
            sb.appendLine("【角色设定】")
            sb.appendLine(CardSanitizer.sanitizeHtmlAndScripts(card.description).trim())
        }
        if (card.personality.isNotBlank()) {
            sb.appendLine()
            sb.appendLine("【性格特点】")
            sb.appendLine(CardSanitizer.sanitizeHtmlAndScripts(card.personality).trim())
        }
        if (card.scenario.isNotBlank()) {
            sb.appendLine()
            sb.appendLine("【当前场景】")
            sb.appendLine(CardSanitizer.sanitizeHtmlAndScripts(card.scenario).trim())
        }
        if (card.firstMes.isNotBlank()) {
            sb.appendLine()
            sb.appendLine("【开场白】")
            sb.appendLine(CardSanitizer.sanitizeHtmlAndScripts(card.firstMes).trim())
        }
        if (lorebook != null && lorebook.entries.isNotEmpty()) {
            sb.appendLine()
            sb.appendLine("【世界设定条目数】${lorebook.entries.size}")
        }
        return sb.toString()
    }

    private fun exceedsRatio(actual: Long, compressed: Long, maxRatio: Long): Boolean {
        if (actual <= 0L || compressed <= 0L || maxRatio <= 0L) return false
        if (compressed > Long.MAX_VALUE / maxRatio) return false
        return actual > compressed * maxRatio
    }

    private fun isZipMagic(head: ByteArray): Boolean {
        if (head.size < 4) return false
        val sig = ((head[0].toInt() and 0xFF) shl 24) or
            ((head[1].toInt() and 0xFF) shl 16) or
            ((head[2].toInt() and 0xFF) shl 8) or
            (head[3].toInt() and 0xFF)
        return sig == ZIP_LOCAL_HEADER || sig == ZIP_EMPTY_EOCD
    }

    private fun decodeStrictUtf8(bytes: ByteArray): String {
        val offset = if (bytes.size >= 3 &&
            (bytes[0].toInt() and 0xFF) == 0xEF &&
            (bytes[1].toInt() and 0xFF) == 0xBB &&
            (bytes[2].toInt() and 0xFF) == 0xBF
        ) {
            3
        } else {
            0
        }
        val decoder = StandardCharsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
        return try {
            decoder.decode(ByteBuffer.wrap(bytes, offset, bytes.size - offset)).toString()
        } catch (e: CharacterCodingException) {
            throw ZipPackException(ZipPackError.CORRUPTED_DATA, "Invalid UTF-8 text entry", e)
        }
    }

    private fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).toHexLower()

    private fun ByteArray.toHexLower(): String {
        val hexChars = "0123456789abcdef"
        val sb = StringBuilder(size * 2)
        for (b in this) {
            val v = b.toInt() and 0xFF
            sb.append(hexChars[v ushr 4])
            sb.append(hexChars[v and 0x0F])
        }
        return sb.toString()
    }
}
