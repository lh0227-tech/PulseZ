package cc.pulsez.cardpack

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class ZipCardPackCodecTest {

    @Rule
    @JvmField
    val tempFolder = TemporaryFolder()

    @Test
    fun `packs and unpacks arbitrary filename zip with scripts cover lorebook and readme`() {
        val card = OpenCard(
            name = "林雾",
            nickname = "小雾",
            description = "住在旧灯塔里的守夜人。",
            firstMes = "海风很凉，进来坐吧。",
            alternateGreetings = listOf("今晚的潮水比平时更高。"),
            compat = CardCompat(spec = CardNormalizer.SPEC_V3, specVersion = "3.0", lorebookShape = CardNormalizer.SHAPE_ARRAY),
        )
        val lorebook = OpenLorebook(
            name = "灯塔设定集",
            entries = listOf(
                OpenLorebookEntry(
                    id = "1",
                    keys = listOf("灯塔"),
                    content = "建于百年前的石砌灯塔。",
                    constant = true,
                ),
            ),
            compat = CardCompat(spec = CardNormalizer.SPEC_V3, specVersion = "3.0", lorebookShape = CardNormalizer.SHAPE_ARRAY),
        )
        val cover = OpenRoleCoverAsset("png", PngCardCodecTest.buildMinimalPng(emptyList()))
        val scripts = OpenRoleScriptPack(
            title = "守夜日志",
            retrievalMode = "LIBRARY",
            aiRoleMode = "KEEP_SELF",
            chunks = listOf(
                OpenRoleScriptChunkWriter.fromText("001.txt", "第一章", "海雾渐渐散去。"),
                OpenRoleScriptChunkWriter.fromText("002.txt", "第二章", "远处亮起一盏孤灯。"),
            ),
        )

        // Arbitrary filename (not restricted to custom extension)
        val zipFile = File(tempFolder.root, "任意名字-备份.zip")
        zipFile.outputStream().use { out ->
            val manifest = ZipCardPackCodec.pack(
                output = out,
                card = card,
                lorebook = lorebook,
                scripts = scripts,
                cover = cover,
            )
            assertEquals("open-role-zip", manifest.format)
            assertEquals(1, manifest.formatVersion)
            assertTrue(manifest.privacyScrubbed)
            assertTrue(manifest.sha256.containsKey("card.json"))
            assertTrue(manifest.sha256.containsKey("lorebook.json"))
            assertTrue(manifest.sha256.containsKey("scripts/001.txt"))
            assertTrue(manifest.sha256.containsKey("assets/cover.png"))
        }

        // Unpack via File with streaming scriptChunkSink
        val streamedChunks = LinkedHashMap<String, String>()
        val unpackedFromFile = ZipCardPackCodec.unpack(zipFile) { path, stream ->
            streamedChunks[path] = stream.readBytes().toString(StandardCharsets.UTF_8)
        }
        assertEquals("林雾", unpackedFromFile.card.name)
        assertEquals("小雾", unpackedFromFile.card.nickname)
        assertNotNull(unpackedFromFile.lorebook)
        assertEquals(1, unpackedFromFile.lorebook!!.entries.size)
        assertArrayEquals(cover.bytes, unpackedFromFile.cover!!.bytes)
        assertEquals("海雾渐渐散去。", streamedChunks["scripts/001.txt"])
        assertEquals("远处亮起一盏孤灯。", streamedChunks["scripts/002.txt"])
        assertTrue(unpackedFromFile.readmeText!!.contains("角色名称：小雾"))
        assertFalse(unpackedFromFile.readmeText!!.contains("她"))
        assertFalse(unpackedFromFile.readmeText!!.contains("他"))

        // Unpack via InputStream as well
        val unpackedFromStream = zipFile.inputStream().use { ZipCardPackCodec.unpack(it) }
        assertEquals("林雾", unpackedFromStream.card.name)
        assertEquals("海雾渐渐散去。", unpackedFromStream.scriptChunks["scripts/001.txt"]?.toString(StandardCharsets.UTF_8))
    }

    @Test
    fun `blocks Zip Slip entry names`() {
        val maliciousNames = listOf(
            "../evil.txt",
            "a/../../evil.txt",
            "/etc/passwd",
            "scripts\\001.txt",
            "C:/Windows/win.ini",
            "a/D:/secret.txt",
            "scripts//001.txt",
            "card.json\u0000.txt",
            ".",
        )
        for (badName in maliciousNames) {
            assertFalse("Expected unsafe: $badName", ZipCardPackCodec.isSafeFileEntryName(badName))
            val zipBytes = buildRawZip(mapOf(badName to "bad".toByteArray()))
            try {
                ZipCardPackCodec.unpack(zipBytes)
                fail("Expected ZIP_SLIP_DETECTED for $badName")
            } catch (e: ZipPackException) {
                assertEquals(ZipPackError.ZIP_SLIP_DETECTED, e.error)
            }
        }
    }

    @Test
    fun `blocks Zip Bomb by compression ratio and total bytes and entry count`() {
        // 1. Ratio bomb: 300 KiB of repetitive bytes compresses far beyond 50:1
        val bombPayload = ByteArray(300 * 1024) { 'Z'.code.toByte() }
        val manifest = """{"format":"open-role-zip","formatVersion":1,"privacyScrubbed":true}"""
        val ratioBombZip = buildRawZip(
            mapOf(
                "manifest.json" to manifest.toByteArray(),
                "card.json" to bombPayload,
            ),
        )
        try {
            ZipCardPackCodec.unpack(ratioBombZip)
            fail("Expected SIZE_LIMIT_EXCEEDED for ratio bomb")
        } catch (e: ZipPackException) {
            assertEquals(ZipPackError.SIZE_LIMIT_EXCEEDED, e.error)
        }

        // 2. Entry count bomb (> custom maxEntries)
        val manyEntries = (1..10).associate { "extra_$it.txt" to "ok".toByteArray() } +
            mapOf("manifest.json" to manifest.toByteArray(), "card.json" to """{"name":"A"}""".toByteArray())
        val countZip = buildRawZip(manyEntries)
        try {
            ZipCardPackCodec.unpack(countZip, ZipPackLimits(maxEntries = 5))
            fail("Expected SIZE_LIMIT_EXCEEDED for too many entries")
        } catch (e: ZipPackException) {
            assertEquals(ZipPackError.SIZE_LIMIT_EXCEEDED, e.error)
        }

        // 3. Total decompressed bytes cap
        val tightTotalLimits = ZipPackLimits(maxTotalDecompressedBytes = 50L, maxCompressionRatio = 1000L)
        val normalZip = ZipCardPackCodec.packToBytes(OpenCard(name = "Alice", description = "Long enough description to exceed 50 bytes easily."))
        try {
            ZipCardPackCodec.unpack(normalZip, tightTotalLimits)
            fail("Expected SIZE_LIMIT_EXCEEDED for total decompressed bytes")
        } catch (e: ZipPackException) {
            assertEquals(ZipPackError.SIZE_LIMIT_EXCEEDED, e.error)
        }
    }

    @Test
    fun `rejects non-open-role zip and SHA256 tampering`() {
        val regularZip = buildRawZip(mapOf("hello.txt" to "world".toByteArray()))
        try {
            ZipCardPackCodec.unpack(regularZip)
            fail("Expected NOT_OPEN_ROLE_ZIP")
        } catch (e: ZipPackException) {
            assertEquals(ZipPackError.NOT_OPEN_ROLE_ZIP, e.error)
        }

        // Tampered sha256 in manifest
        val tamperedManifest = """
            {
              "format": "open-role-zip",
              "formatVersion": 1,
              "privacyScrubbed": true,
              "sha256": { "card.json": "0000000000000000000000000000000000000000000000000000000000000000" }
            }
        """.trimIndent()
        val tamperedZip = buildRawZip(
            mapOf(
                "manifest.json" to tamperedManifest.toByteArray(),
                "card.json" to """{"name":"Alice"}""".toByteArray(),
            ),
        )
        try {
            ZipCardPackCodec.unpack(tamperedZip)
            fail("Expected CORRUPTED_DATA on sha256 mismatch")
        } catch (e: ZipPackException) {
            assertEquals(ZipPackError.CORRUPTED_DATA, e.error)
        }
    }

    @Test
    fun `rejects missing manifest entries, blank hashes, and missing card hash identically on File and InputStream`() {
        val cardBytes = """{"name":"Alice"}""".toByteArray(StandardCharsets.UTF_8)
        val cardSha = sha256Hex(cardBytes)
        val loreBytes = """{"entries":[]}""".toByteArray(StandardCharsets.UTF_8)
        val loreSha = sha256Hex(loreBytes)
        val scriptBytes = "hello".toByteArray(StandardCharsets.UTF_8)
        val scriptSha = sha256Hex(scriptBytes)

        // 1. Manifest references an entry that does not exist in the ZIP archive
        val missingListedManifest = """
            {
              "format": "open-role-zip",
              "formatVersion": 1,
              "privacyScrubbed": true,
              "sha256": {
                "card.json": "$cardSha",
                "lorebook.json": "$loreSha"
              }
            }
        """.trimIndent()
        assertCorruptedOnBothFileAndStream(
            "missing listed entry",
            buildRawZip(
                mapOf(
                    "manifest.json" to missingListedManifest.toByteArray(StandardCharsets.UTF_8),
                    "card.json" to cardBytes,
                ),
            ),
        )

        // 2. Manifest has empty/whitespace hash for a listed entry
        val blankEntryHashManifest = """
            {
              "format": "open-role-zip",
              "formatVersion": 1,
              "privacyScrubbed": true,
              "sha256": {
                "card.json": "$cardSha",
                "lorebook.json": "   "
              }
            }
        """.trimIndent()
        assertCorruptedOnBothFileAndStream(
            "blank entry hash",
            buildRawZip(
                mapOf(
                    "manifest.json" to blankEntryHashManifest.toByteArray(StandardCharsets.UTF_8),
                    "card.json" to cardBytes,
                    "lorebook.json" to loreBytes,
                ),
            ),
        )

        // 2b. Manifest has empty hash for streamed script chunk (scriptChunkSink path)
        val blankScriptHashManifest = """
            {
              "format": "open-role-zip",
              "formatVersion": 1,
              "privacyScrubbed": true,
              "sha256": {
                "card.json": "$cardSha",
                "scripts/001.txt": ""
              }
            }
        """.trimIndent()
        val blankScriptZipFile = tempFolder.newFile("blank-script-hash.zip")
        blankScriptZipFile.writeBytes(
            buildRawZip(
                mapOf(
                    "manifest.json" to blankScriptHashManifest.toByteArray(StandardCharsets.UTF_8),
                    "card.json" to cardBytes,
                    "scripts/001.txt" to scriptBytes,
                ),
            ),
        )
        try {
            ZipCardPackCodec.unpack(blankScriptZipFile) { _, stream -> stream.readBytes() }
            fail("Expected CORRUPTED_DATA for blank script chunk hash on File sink unpack")
        } catch (e: ZipPackException) {
            assertEquals(ZipPackError.CORRUPTED_DATA, e.error)
        }

        // 3. Core card.json missing from manifest.sha256
        val missingCardHashManifest = """
            {
              "format": "open-role-zip",
              "formatVersion": 1,
              "privacyScrubbed": true,
              "sha256": {
                "scripts/001.txt": "$scriptSha"
              }
            }
        """.trimIndent()
        assertCorruptedOnBothFileAndStream(
            "missing card.json hash",
            buildRawZip(
                mapOf(
                    "manifest.json" to missingCardHashManifest.toByteArray(StandardCharsets.UTF_8),
                    "card.json" to cardBytes,
                    "scripts/001.txt" to scriptBytes,
                ),
            ),
        )

        // 3b. Core card.json has blank hash in manifest.sha256
        val blankCardHashManifest = """
            {
              "format": "open-role-zip",
              "formatVersion": 1,
              "privacyScrubbed": true,
              "sha256": {
                "card.json": ""
              }
            }
        """.trimIndent()
        assertCorruptedOnBothFileAndStream(
            "blank card.json hash",
            buildRawZip(
                mapOf(
                    "manifest.json" to blankCardHashManifest.toByteArray(StandardCharsets.UTF_8),
                    "card.json" to cardBytes,
                ),
            ),
        )
    }

    @Test
    fun `rejects duplicate entry names identically on File and InputStream`() {
        val cardBytes = """{"name":"Alice"}""".toByteArray(StandardCharsets.UTF_8)
        val evilCardBytes = """{"name":"Mallory"}""".toByteArray(StandardCharsets.UTF_8)
        val manifestJson = """
            {
              "format": "open-role-zip",
              "formatVersion": 1,
              "privacyScrubbed": true,
              "sha256": {
                "card.json": "${sha256Hex(cardBytes)}"
              }
            }
        """.trimIndent()

        // ZipOutputStream forbids adding two entries with the same name directly, so build with a
        // same-length placeholder ("dup1.json" -> "card.json") and rewrite the ASCII name bytes in both
        // the Local File Header and Central Directory.
        val rawWithPlaceholder = buildRawZip(
            mapOf(
                "manifest.json" to manifestJson.toByteArray(StandardCharsets.UTF_8),
                "card.json" to cardBytes,
                "dup1.json" to evilCardBytes,
            ),
        )
        val duplicateZipBytes = replaceAsciiBytes(rawWithPlaceholder, "dup1.json", "card.json")
        val duplicateFile = tempFolder.newFile("duplicate-entry.zip")
        duplicateFile.writeBytes(duplicateZipBytes)

        try {
            ZipCardPackCodec.unpack(duplicateFile)
            fail("Expected CORRUPTED_DATA for duplicate entry on File unpack")
        } catch (e: ZipPackException) {
            assertEquals(ZipPackError.CORRUPTED_DATA, e.error)
            assertTrue(e.message!!.contains("Duplicate entry: card.json"))
        }

        try {
            duplicateFile.inputStream().use { ZipCardPackCodec.unpack(it) }
            fail("Expected CORRUPTED_DATA for duplicate entry on InputStream unpack")
        } catch (e: ZipPackException) {
            assertEquals(ZipPackError.CORRUPTED_DATA, e.error)
            assertTrue(e.message!!.contains("Duplicate entry: card.json"))
        }
    }

    private fun replaceAsciiBytes(source: ByteArray, from: String, to: String): ByteArray {
        val fromBytes = from.toByteArray(StandardCharsets.US_ASCII)
        val toBytes = to.toByteArray(StandardCharsets.US_ASCII)
        require(fromBytes.size == toBytes.size)
        val copy = source.copyOf()
        var i = 0
        while (i <= copy.size - fromBytes.size) {
            var matched = true
            for (j in fromBytes.indices) {
                if (copy[i + j] != fromBytes[j]) {
                    matched = false
                    break
                }
            }
            if (matched) {
                toBytes.copyInto(copy, destinationOffset = i)
                i += fromBytes.size
            } else {
                i++
            }
        }
        return copy
    }

    private fun assertCorruptedOnBothFileAndStream(label: String, zipBytes: ByteArray) {
        val zipFile = tempFolder.newFile("corrupted-${label.replace(' ', '-')}.zip")
        zipFile.writeBytes(zipBytes)

        try {
            ZipCardPackCodec.unpack(zipFile)
            fail("Expected CORRUPTED_DATA on File unpack ($label)")
        } catch (e: ZipPackException) {
            assertEquals("File unpack error for $label", ZipPackError.CORRUPTED_DATA, e.error)
        }

        try {
            zipFile.inputStream().use { ZipCardPackCodec.unpack(it) }
            fail("Expected CORRUPTED_DATA on InputStream unpack ($label)")
        } catch (e: ZipPackException) {
            assertEquals("InputStream unpack error for $label", ZipPackError.CORRUPTED_DATA, e.error)
        }
    }

    private fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    private fun buildRawZip(entries: Map<String, ByteArray>): ByteArray {
        val out = ByteArrayOutputStream()
        ZipOutputStream(out).use { zos ->
            for ((name, bytes) in entries) {
                zos.putNextEntry(ZipEntry(name))
                zos.write(bytes)
                zos.closeEntry()
            }
        }
        return out.toByteArray()
    }
}
