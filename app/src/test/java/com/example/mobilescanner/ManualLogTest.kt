package com.example.mobilescanner

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * The manual log scan must behave exactly like the log part of a normal Minecraft scan. Every test that compares the
 * two feeds the same bytes to both: once as logs/latest.log of a real game folder (the normal pipeline) and once as a
 * hand-picked file.
 */
class ManualLogTest {
    @get:Rule val tmp = TemporaryFolder()

    private val redFlagLog = """
        [12:00:01] [main/INFO]: Loading Minecraft 1.20.4 with Fabric Loader 0.15.7
        [12:00:02] [main/INFO]: Loading 3 mods: fabric-api, sodium, lithium
        [12:00:03] [Render thread/INFO]: Initializing LiquidBounce Legacy b99
        [12:00:04] [Render thread/WARN]: Mixin apply failed meteordevelopment.meteorclient.mixin.MinecraftClientMixin
        [12:00:05] [main/INFO]: Command line: -javaagent:/storage/emulated/0/agent/cheat-agent.jar -Xmx2G
        [12:00:06] [Render thread/INFO]: Setting user: Player123
        [12:00:07] [Server thread/INFO]: Player123 joined the game
    """.trimIndent() + "\n"

    private val cleanLog = """
        [12:00:01] [main/INFO]: Loading Minecraft 1.20.4 with Fabric Loader 0.15.7
        [12:00:02] [main/INFO]: Loading 3 mods: fabric-api, sodium, lithium
        [12:00:03] [Render thread/INFO]: Backend library: LWJGL version 3.3.2
        [12:00:06] [Render thread/INFO]: Setting user: Player123
        [12:00:07] [Server thread/INFO]: Player123 joined the game
    """.trimIndent() + "\n"

    private val logTitles = listOf("Game log shows a Java agent", "Game log shows a mixin", "Game log mentions a cheat client")

    private fun isLogFinding(f: ScanFinding) = logTitles.any { f.title.startsWith(it) }

    /** The normal pipeline: a .minecraft folder with logs/latest.log, found and analyzed like the full scan does. */
    private class Normal(val findings: List<ScanFinding>, val path: String, val modified: Long)

    private fun normalScan(bytes: ByteArray): Normal {
        val game = File(tmp.newFolder(), ".minecraft").also { it.mkdirs() }
        File(game, "mods").mkdirs()
        val logs = File(game, "logs").also { it.mkdirs() }
        val log = File(logs, "latest.log")
        log.writeBytes(bytes)
        return Normal(MinecraftScanner.scanGameFolder(game).filter { isLogFinding(it) }, log.path, log.lastModified())
    }

    /** [modified] is what the provider reports; the normal scan prints the file's modified time, so parity tests pass the same one. */
    private fun manualScan(
        bytes: ByteArray, name: String = "latest.log", size: Long = bytes.size.toLong(), canSkip: Boolean = true, modified: Long = 0L
    ): List<ScanFinding> {
        val r = ManualLog.run(FakeLogSource(name, bytes, sizeBytes = size, modifiedMs = modified, canSkip = canSkip))
        assertTrue("expected a result but got ${(r as? LogScan.Failed)?.reason}", r is LogScan.Done)
        return (r as LogScan.Done).findings
    }

    private fun shape(f: List<ScanFinding>, replacePath: String? = null, with: String = "latest.log") =
        f.map { Triple(it.severity, it.title, if (replacePath != null) it.detail.replace(replacePath, with) else it.detail) }

    private fun assertSameAsNormal(bytes: ByteArray, name: String = "latest.log") {
        val n = normalScan(bytes)
        val manual = manualScan(bytes, name, modified = n.modified).filter { isLogFinding(it) }
        assertEquals(shape(n.findings, n.path, name), shape(manual))
    }

    // ---- same findings, same presentation --------------------------------------------------

    @Test fun knownRedFlagsMatchTheNormalScanExactly() {
        val n = normalScan(redFlagLog.toByteArray())
        val manual = manualScan(redFlagLog.toByteArray(), modified = n.modified).filter { isLogFinding(it) }
        assertTrue("the normal scan should flag this log", n.findings.size >= 3)
        assertEquals(shape(n.findings, n.path), shape(manual))
        // same severity labels, same detection names
        val titles = manual.map { it.title }
        assertTrue(titles.any { it == "Game log mentions a cheat client (liquidbounce)" })
        assertTrue(titles.any { it == "Game log shows a mixin from a cheat client (meteor)" })
        assertTrue(titles.any { it == "Game log shows a Java agent" })
        assertTrue(manual.all { it.severity == "WARN" })
    }

    @Test fun theVerdictMatchesTheNormalScanVerdict() {
        val n = normalScan(redFlagLog.toByteArray())
        val manual = manualScan(redFlagLog.toByteArray(), modified = n.modified)
        val vn = VerdictEngine.evaluate(n.findings)
        val vm = VerdictEngine.evaluate(manual)
        assertEquals(vn.level, vm.level)
        assertEquals(vn.reasons, vm.reasons)
        assertEquals(vn.detections, vm.detections)
        // A log alone is a weak trace in the existing rules: it is SUSPICIOUS ACTIVITY, and CHEAT DETECTED only when the
        // existing rules reach it (code evidence, two kinds of trace, or three families). Nothing is upgraded here.
        assertEquals(VerdictLevel.SUSPICIOUS_ACTIVITY, vm.level)
    }

    @Test fun aCleanLogGivesTheNormalCleanResultAndNothingInvented() {
        val manual = manualScan(cleanLog.toByteArray())
        assertTrue("no findings other than the coverage note: $manual", manual.all { it.severity == "INFO" })
        assertEquals(listOf(ManualLog.COVERAGE_TITLE), manual.map { it.title })
        val v = VerdictEngine.evaluate(manual)
        assertEquals(VerdictLevel.NO_CHEAT_DETECTED, v.level)
        assertEquals("NO CHEAT DETECTED", v.headline)
        assertTrue(v.limits.any { it.contains("Only the selected log file was scanned") })
        assertTrue(normalScan(cleanLog.toByteArray()).findings.isEmpty())
    }

    @Test fun logsSharedThroughOtherAppsScanTheSame() {
        // Names that Discord, WhatsApp, Telegram and the Downloads folder produce.
        for (name in listOf("latest.log", "latest (1).log", "latest-2.log", "WhatsApp Document 2026-12-05.txt", "2026-12-05-1.log", "latest.log.txt")) {
            assertTrue(name, LogImport.hasSupportedName(name))
            val manual = manualScan(redFlagLog.toByteArray(), name).filter { isLogFinding(it) }
            val base = manualScan(redFlagLog.toByteArray(), "latest.log").filter { isLogFinding(it) }
            assertEquals(name, shape(base, "latest.log", name), shape(manual))
        }
    }

    @Test fun largeLogsOnlyCountTheirEndLikeTheNormalScan() {
        val filler = "[12:00:00] [Server thread/INFO]: Player moved too quickly! 12.3,0.0,4.5\n"
        val sb = StringBuilder()
        sb.append("[11:00:00] [main/INFO]: Initializing LiquidBounce at the very start\n") // far outside the window
        repeat(120_000) { sb.append(filler) }
        sb.append("[13:00:00] [Render thread/INFO]: Loaded meteorclient late in the session\n")
        repeat(100) { sb.append(filler) }
        val bytes = sb.toString().toByteArray()
        assertTrue(bytes.size > 8 * 1024 * 1024)
        val n = normalScan(bytes)
        val manual = manualScan(bytes, modified = n.modified).filter { isLogFinding(it) }
        assertEquals(shape(n.findings, n.path), shape(manual))
        assertTrue(manual.any { it.title.contains("meteor") })
        assertFalse("the first line is far outside the last 512 KB window", manual.any { it.title.contains("liquidbounce") })
        // and the same when the provider cannot seek or report a size
        val noSeek = ManualLog.run(FakeLogSource("latest.log", bytes, sizeBytes = -1L, modifiedMs = n.modified, canSkip = false)) as LogScan.Done
        assertEquals(shape(manual), shape(noSeek.findings.filter { isLogFinding(it) }))
    }

    @Test fun unusualCharactersAndEncodingsBehaveLikeTheNormalScan() {
        val text = "😀 start\r\n[12:00:03] שלום Initializing LiquidBounce İstanbul\r\nkill​aura is split and never matches\r\n"
        val utf8 = text.toByteArray()
        assertSameAsNormal(utf8)
        // invalid UTF-8 (a Windows-1252 e-acute) around the client name
        val latin = "Caf".toByteArray() + byteArrayOf(0xE9.toByte()) + " Initializing LiquidBounce\n".toByteArray()
        assertSameAsNormal(latin)
        // UTF-8 with a BOM
        assertSameAsNormal(byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte()) + utf8)
        // UTF-16 (BOM) is converted, so it gives what the same text gives as UTF-8
        val utf16 = byteArrayOf(0xFF.toByte(), 0xFE.toByte()) + text.toByteArray(Charsets.UTF_16LE)
        assertEquals(shape(manualScan(utf8).filter { isLogFinding(it) }), shape(manualScan(utf16).filter { isLogFinding(it) }))
        assertTrue(manualScan(utf16).any { it.title == "Game log mentions a cheat client (liquidbounce)" })
    }

    // ---- files that cannot be scanned give a reason, never a fake result ------------------------

    @Test fun emptyMalformedAndUnreadableFilesGiveAReasonNotAVerdict() {
        assertTrue(ManualLog.run(FakeLogSource("latest.log", ByteArray(0))) is LogScan.Failed)
        assertTrue(ManualLog.run(FakeLogSource("latest.log", ByteArray(500) { 0 })) is LogScan.Failed)
        assertTrue(ManualLog.run(FakeLogSource("latest.log", byteArrayOf(0x50, 0x4B, 0x03, 0x04, 1, 2, 3))) is LogScan.Failed)
        assertTrue(ManualLog.run(FakeLogSource("latest.log", null)) is LogScan.Failed)
        for (r in listOf(ByteArray(0), ByteArray(500) { 0 })) {
            val reason = (ManualLog.run(FakeLogSource("latest.log", r)) as LogScan.Failed).reason
            assertTrue(reason.isNotBlank())
        }
    }

    @Test fun theCoverageNoteIsHonestAboutWhatWasRead() {
        val note = manualScan(cleanLog.toByteArray()).first { it.title == ManualLog.COVERAGE_TITLE }
        assertEquals("INFO", note.severity)
        assertTrue(note.detail.contains("latest.log"))
        assertTrue(note.detail.contains("5 line(s)") || note.detail.contains("6 line(s)")) // trailing newline counts an empty last line
        assertTrue(note.detail.contains("Only this log was inspected"))
        assertTrue(note.detail.contains("not uploaded"))
    }

    @Test fun theFileNameInTheReportIsCleanedAndNeverAPath() {
        val findings = manualScan(redFlagLog.toByteArray(), name = "/storage/emulated/0/Download/ev\u0000il\n.log")
        assertTrue(findings.all { !it.detail.contains("/storage/") && !it.detail.contains('\u0000') && !it.detail.contains('\n') })
        assertTrue(findings.any { it.detail.contains("evil.log") })
    }

    @Test fun theOriginalSourceIsOnlyEverRead() {
        // The source interface has no way to write; a read-only stream is all the scan ever asks for.
        val bytes = redFlagLog.toByteArray()
        val before = bytes.copyOf()
        manualScan(bytes)
        assertTrue(before.contentEquals(bytes))
    }
}
