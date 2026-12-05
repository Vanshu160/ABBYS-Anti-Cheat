package com.example.mobilescanner

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.FilterInputStream
import java.io.InputStream

/** A log "file" held in memory, optionally unable to seek or to report its size, like some content providers. */
internal class FakeLogSource(
    override val displayName: String,
    private val bytes: ByteArray?,
    override val sizeBytes: Long = bytes?.size?.toLong() ?: -1L,
    override val modifiedMs: Long = 0L,
    private val canSkip: Boolean = true
) : LogSource {
    override fun open(): InputStream? {
        val b = bytes ?: return null
        val ins = ByteArrayInputStream(b)
        return if (canSkip) ins else object : FilterInputStream(ins) {
            override fun skip(n: Long): Long = 0L
        }
    }
}

class LogImportTest {
    private val max = 512 * 1024

    private fun ok(r: LogRead): LogRead.Ok {
        assertTrue("expected Ok but was ${r::class.simpleName}", r is LogRead.Ok)
        return r as LogRead.Ok
    }

    private fun ascii(n: Int): ByteArray = ByteArray(n) { ('a'.code + it % 26).toByte() }

    // ---- ordinary logs ---------------------------------------------------------------------

    @Test fun normalUtf8LogIsReadWhole() {
        val text = "[12:00:00] [main/INFO]: Loading Minecraft 1.20.4\n[12:00:01] [main/INFO]: Done\n"
        val r = ok(LogImport.read(FakeLogSource("latest.log", text.toByteArray()), max))
        assertEquals(text, String(r.utf8, Charsets.UTF_8))
        assertFalse(r.truncated)
        assertEquals("UTF-8", r.encoding)
        assertEquals(text.length.toLong(), r.totalBytes)
    }

    @Test fun utf8ByteOrderMarkIsRemoved() {
        val text = "hello\nworld\n"
        val bytes = byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte()) + text.toByteArray()
        val r = ok(LogImport.read(FakeLogSource("latest.log", bytes), max))
        assertEquals(text, String(r.utf8, Charsets.UTF_8))
    }

    // ---- encodings and unusual characters ----------------------------------------------------

    @Test fun utf16WithByteOrderMarkIsConverted() {
        val text = "Caf\u00e9 \u65e5\u672c\u8a9e LiquidBounce\r\nline two\r\n"
        val le = byteArrayOf(0xFF.toByte(), 0xFE.toByte()) + text.toByteArray(Charsets.UTF_16LE)
        val be = byteArrayOf(0xFE.toByte(), 0xFF.toByte()) + text.toByteArray(Charsets.UTF_16BE)
        val rLe = ok(LogImport.read(FakeLogSource("latest.txt", le), max))
        val rBe = ok(LogImport.read(FakeLogSource("latest.txt", be), max))
        assertEquals(text, String(rLe.utf8, Charsets.UTF_8))
        assertEquals(text, String(rBe.utf8, Charsets.UTF_8))
        assertEquals("UTF-16 LE", rLe.encoding)
        assertEquals("UTF-16 BE", rBe.encoding)
    }

    @Test fun invalidUtf8BytesDoNotLoseTheAsciiAroundThem() {
        // Windows-1252 "é" is a lone 0xE9 byte, which is not valid UTF-8.
        val bytes = "Caf".toByteArray() + byteArrayOf(0xE9.toByte()) + " LiquidBounce started\n".toByteArray()
        val r = ok(LogImport.read(FakeLogSource("latest.log", bytes), max))
        assertTrue(String(r.utf8, Charsets.UTF_8).contains("LiquidBounce started"))
    }

    @Test fun emojiRightToLeftAndZeroWidthCharactersAreKept() {
        val text = "\uD83D\uDE00 \u05E9\u05DC\u05D5\u05DD kill\u200Baura \u0130stanbul\n"
        val r = ok(LogImport.read(FakeLogSource("latest.log", text.toByteArray()), max))
        assertEquals(text, String(r.utf8, Charsets.UTF_8))
    }

    @Test fun windowsLineEndingsAreKept() {
        val r = ok(LogImport.read(FakeLogSource("latest.log", "a\r\nb\r\nc\r\n".toByteArray()), max))
        assertEquals("a\r\nb\r\nc\r\n", String(r.utf8, Charsets.UTF_8))
    }

    // ---- empty, malformed, unreadable -------------------------------------------------------

    @Test fun emptyFileIsReportedAsEmpty() {
        assertTrue(LogImport.read(FakeLogSource("latest.log", ByteArray(0)), max) is LogRead.Empty)
        // a byte-order mark with nothing after it is empty too
        assertTrue(LogImport.read(FakeLogSource("latest.log", byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte())), max) is LogRead.Empty)
        assertTrue(LogImport.read(FakeLogSource("latest.log", byteArrayOf(0xFF.toByte(), 0xFE.toByte())), max) is LogRead.Empty)
    }

    @Test fun binaryFilesAreNotTreatedAsLogs() {
        val withNul = "hello".toByteArray() + byteArrayOf(0, 1, 2, 3) + "world".toByteArray()
        assertTrue(LogImport.read(FakeLogSource("latest.log", withNul), max) is LogRead.NotText)
        val zip = byteArrayOf(0x50, 0x4B, 0x03, 0x04) + ByteArray(100) { 7 }
        assertTrue(LogImport.read(FakeLogSource("latest.log", zip), max) is LogRead.NotText)
        val gzip = byteArrayOf(0x1F, 0x8B.toByte(), 8, 0) + ByteArray(100) { 9 }
        assertTrue(LogImport.read(FakeLogSource("latest.log", gzip), max) is LogRead.NotText)
        val png = ByteArray(200) { (it % 5).toByte() }
        assertTrue(LogImport.read(FakeLogSource("latest.log", png), max) is LogRead.NotText)
    }

    @Test fun ansiColoredConsoleOutputIsStillText() {
        val text = "\u001B[32mINFO\u001B[0m started\n"
        assertTrue(LogImport.read(FakeLogSource("latest.log", text.toByteArray()), max) is LogRead.Ok)
    }

    @Test fun unreadableFilesAreReported() {
        assertTrue(LogImport.read(FakeLogSource("latest.log", null), max) is LogRead.Unreadable)
        val throwing = object : LogSource {
            override val displayName = "latest.log"
            override val sizeBytes = 10L
            override val modifiedMs = 0L
            override fun open(): InputStream = object : InputStream() {
                override fun read(): Int = throw java.io.IOException("provider went away")
            }
        }
        assertTrue(LogImport.read(throwing, max) is LogRead.Unreadable)
    }

    // ---- large files -----------------------------------------------------------------------

    @Test fun onlyTheEndOfALargeFileIsReadWhetherOrNotItCanSeek() {
        val data = ascii(20 * 1024 * 1024)
        val expected = data.copyOfRange(data.size - max, data.size)
        for ((label, src) in listOf(
            "size known, can seek" to FakeLogSource("latest.log", data),
            "size known, cannot seek" to FakeLogSource("latest.log", data, canSkip = false),
            "size unknown" to FakeLogSource("latest.log", data, sizeBytes = -1L),
            "size unknown, cannot seek" to FakeLogSource("latest.log", data, sizeBytes = -1L, canSkip = false)
        )) {
            val r = ok(LogImport.read(src, max))
            assertArrayEquals(label, expected, r.utf8)
            assertTrue(label, r.truncated)
            assertTrue(label, r.totalBytes >= data.size.toLong())
        }
    }

    @Test fun windowEdgesAreExact() {
        for (n in listOf(1, max - 1, max, max + 1, 2 * max, 2 * max + 7)) {
            val data = ascii(n)
            val r = ok(LogImport.read(FakeLogSource("latest.log", data), max))
            assertArrayEquals("size $n", data.copyOfRange(maxOf(0, n - max), n), r.utf8)
            assertEquals("size $n", n > max, r.truncated)
        }
    }

    @Test fun progressIsReportedAndEndsAtOne() {
        val data = ascii(6 * 1024 * 1024)
        val seen = ArrayList<Float>()
        ok(LogImport.read(FakeLogSource("latest.log", data, canSkip = false), max, { seen.add(it) }))
        assertTrue(seen.isNotEmpty())
        assertEquals(1f, seen.last(), 0f)
        for (i in 1 until seen.size) assertTrue("progress went backwards", seen[i] >= seen[i - 1])
        assertTrue(seen.all { it in 0f..1f })
    }

    @Test fun largeUtf16FileKeepsItsCharactersAligned() {
        val text = "\u00e9\u65e5x".repeat(400_000) // 1.2M chars, 2.4 MB as UTF-16
        val le = byteArrayOf(0xFF.toByte(), 0xFE.toByte()) + text.toByteArray(Charsets.UTF_16LE)
        val r = ok(LogImport.read(FakeLogSource("latest.txt", le), max))
        val decoded = String(r.utf8, Charsets.UTF_8)
        assertTrue(r.truncated)
        assertFalse("a broken code unit shows up as U+FFFD", decoded.contains('\uFFFD'))
        assertEquals(text.takeLast(max / 2), decoded)
    }

    @Test fun aStalledProviderIsStopped() {
        var opens = 0
        val slow = object : LogSource {
            override val displayName = "latest.log"
            override val sizeBytes = -1L
            override val modifiedMs = 0L
            override fun open(): InputStream {
                opens++
                if (opens == 1) return ByteArrayInputStream(ascii(10_000))
                return object : InputStream() {
                    override fun read(): Int {
                        Thread.sleep(5)
                        return 'a'.code
                    }

                    override fun read(b: ByteArray, off: Int, len: Int): Int {
                        Thread.sleep(5)
                        b[off] = 'a'.code.toByte()
                        return 1
                    }
                }
            }
        }
        val started = System.currentTimeMillis()
        val r = LogImport.read(slow, max, maxMs = 200)
        assertTrue(r is LogRead.Unreadable)
        assertTrue("took too long to stop", System.currentTimeMillis() - started < 5_000)
    }

    // ---- names and the selection step ---------------------------------------------------------

    @Test fun onlyLogAndTxtFilesAreAccepted() {
        for (n in listOf("latest.log", "LATEST.LOG", "latest (1).log", "2024-05-01-1.log", "WhatsApp Chat.txt", "latest.log.txt", "debug.log")) {
            assertTrue(n, LogImport.hasSupportedName(n))
        }
        for (n in listOf("latest.log.gz", "mods.jar", "notes", "photo.png", "latest.zip", "latest.log.exe", "")) {
            assertFalse(n, LogImport.hasSupportedName(n))
        }
    }

    @Test fun displayNamesAreCleaned() {
        assertEquals("latest.log", LogImport.cleanName("/storage/emulated/0/Download/latest.log"))
        assertEquals("latest.log", LogImport.cleanName("C:\\Users\\x\\latest.log"))
        assertEquals("evil.log", LogImport.cleanName("ev\u0000il\n.log"))
        assertEquals("selected file", LogImport.cleanName(null))
        assertEquals(100, LogImport.cleanName("a".repeat(500) + ".log").length)
    }

    @Test fun sizesAreFormatted() {
        assertEquals("unknown", LogImport.formatSize(-1))
        assertEquals("0 B", LogImport.formatSize(0))
        assertEquals("1023 B", LogImport.formatSize(1023))
        assertEquals("1.0 KB", LogImport.formatSize(1024))
        assertEquals("1.5 MB", LogImport.formatSize(1_572_864))
        assertEquals("2.00 GB", LogImport.formatSize(2L * 1024 * 1024 * 1024))
    }

    @Test fun selectionShowsNameSizeTypeAndStatus() {
        val good = LogImport.inspect(FakeLogSource("latest.log", "hello\n".toByteArray()), "text/plain")
        assertTrue(good.ok)
        assertEquals("latest.log", good.name)
        assertEquals("6 B", good.sizeLabel)
        assertTrue(good.type.contains(".log") && good.type.contains("text/plain"))
        assertEquals("Ready to scan", good.status)

        val wrongType = LogImport.inspect(FakeLogSource("mods.jar", "PK".toByteArray()), "application/java-archive")
        assertFalse(wrongType.ok)
        assertNotNull(wrongType.problem)

        val empty = LogImport.inspect(FakeLogSource("latest.log", ByteArray(0)), null)
        assertFalse(empty.ok)
        assertTrue(empty.type.contains("type not reported"))

        val binary = LogImport.inspect(FakeLogSource("latest.log", ByteArray(64) { 0 }), "application/octet-stream")
        assertFalse(binary.ok)

        val gone = LogImport.inspect(FakeLogSource("latest.log", null), "text/plain")
        assertFalse(gone.ok)
    }
}
