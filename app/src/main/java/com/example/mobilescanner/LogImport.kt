package com.example.mobilescanner

import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.util.Locale

/**
 * A log the player picked by hand. Android's content:// plumbing lives behind this interface, so the rules for
 * reading an untrusted file can be tested on the JVM and the scanner never sees a Uri.
 */
internal interface LogSource {
    val displayName: String

    /** Size in bytes, or -1 when the provider does not say. */
    val sizeBytes: Long

    /** Last-modified time in milliseconds, or 0 when the provider does not say. */
    val modifiedMs: Long

    /** A fresh stream over the whole file (it is opened more than once), or null when it cannot be opened. */
    fun open(): InputStream?
}

internal sealed class LogRead {
    /** [utf8] is the last part of the file, already converted to UTF-8, ready for the log rules. */
    class Ok(val utf8: ByteArray, val totalBytes: Long, val truncated: Boolean, val encoding: String) : LogRead()
    object Empty : LogRead()
    class NotText(val reason: String) : LogRead()
    class Unreadable(val reason: String) : LogRead()
}

/** What the player sees about the file they picked, before scanning it. */
internal data class LogPick(val name: String, val sizeBytes: Long, val type: String, val problem: String?) {
    val ok: Boolean get() = problem == null
    val sizeLabel: String get() = LogImport.formatSize(sizeBytes)
    val status: String get() = problem ?: "Ready to scan"
}

/**
 * Reads a log file that someone else may have written, shared or tampered with. It is untrusted: nothing in it is
 * executed or followed, only its last bytes are read (the same window the normal scan reads from latest.log),
 * the read is bounded in bytes and time, and the original file is only ever opened for reading.
 */
internal object LogImport {
    private const val SAMPLE_BYTES = 8192

    /** Reading and throwing away more than this to reach the end of a file that cannot seek gives up. */
    private const val MAX_SEQUENTIAL = 512L * 1024 * 1024
    private const val DEFAULT_MAX_MS = 60_000L
    private const val NAME_MAX = 100

    private enum class Enc(val label: String, val charset: java.nio.charset.Charset?) {
        UTF8("UTF-8", null),
        UTF16LE("UTF-16 LE", Charsets.UTF_16LE),
        UTF16BE("UTF-16 BE", Charsets.UTF_16BE)
    }

    private sealed class Head {
        class Text(val enc: Enc, val bom: Int) : Head()
        object Empty : Head()
        class Binary(val reason: String) : Head()
    }

    private class Stop(val result: LogRead) : RuntimeException()

    // ---- names ----------------------------------------------------------------------------------

    /** Only plain-text logs are scanned: `.log` (latest.log, rotated logs) and `.txt` (some shares rename logs). */
    fun hasSupportedName(name: String): Boolean {
        val n = name.trim().lowercase(Locale.ROOT)
        return n.endsWith(".log") || n.endsWith(".txt")
    }

    /** A file name safe to show and to put in a report: no folders, no control characters, bounded length. */
    fun cleanName(raw: String?): String {
        val last = (raw ?: "").substringAfterLast('/').substringAfterLast('\\')
        val cleaned = last.filter { it.code >= 0x20 && it.code != 0x7F }.trim()
        val short = if (cleaned.length > NAME_MAX) cleaned.takeLast(NAME_MAX) else cleaned
        return short.ifEmpty { "selected file" }
    }

    fun formatSize(bytes: Long): String {
        if (bytes < 0) return "unknown"
        if (bytes < 1024) return "$bytes B"
        val kb = bytes / 1024.0
        if (kb < 1024) return String.format(Locale.US, "%.1f KB", kb)
        val mb = kb / 1024.0
        if (mb < 1024) return String.format(Locale.US, "%.1f MB", mb)
        return String.format(Locale.US, "%.2f GB", mb / 1024.0)
    }

    // ---- looking at the file before scanning ----------------------------------------------------

    /** The selection step: name, size and type, and whether the file can be scanned at all. */
    fun inspect(src: LogSource, mimeType: String?): LogPick {
        val name = cleanName(src.displayName)
        val ext = name.substringAfterLast('.', "").lowercase(Locale.ROOT)
        val type = (if (ext.isEmpty()) "No extension" else ".$ext file") + " (" + (mimeType?.takeIf { it.isNotBlank() } ?: "type not reported") + ")"
        if (!hasSupportedName(name)) {
            return LogPick(name, src.sizeBytes, type, "Only .log and .txt files can be scanned. Pick latest.log or another plain-text log.")
        }
        val sample = readSample(src) ?: return LogPick(name, src.sizeBytes, type, UNREADABLE)
        val problem = when (val h = checkHead(sample)) {
            is Head.Empty -> "This file is empty, so there is nothing to scan."
            is Head.Binary -> "This does not look like a text log (${h.reason}). Pick the plain-text latest.log."
            is Head.Text -> null
        }
        return LogPick(name, src.sizeBytes, type, problem)
    }

    private const val UNREADABLE =
        "Android could not open this file. It may have been moved or deleted, or the app that shared it no longer allows access."

    private fun readSample(src: LogSource): ByteArray? = try {
        src.open()?.use { readUpTo(it, SAMPLE_BYTES) }
    } catch (e: Exception) {
        null
    }

    private fun readUpTo(ins: InputStream, max: Int): ByteArray {
        val b = ByteArray(max)
        var n = 0
        while (n < max) {
            val r = ins.read(b, n, max - n)
            if (r < 0) break
            n += r
        }
        return b.copyOf(n)
    }

    private fun starts(s: ByteArray, vararg prefix: Int): Boolean {
        if (s.size < prefix.size) return false
        for (i in prefix.indices) if ((s[i].toInt() and 0xFF) != prefix[i]) return false
        return true
    }

    private fun checkHead(sample: ByteArray): Head {
        if (sample.isEmpty()) return Head.Empty
        val bom: Pair<Enc, Int>? = when {
            starts(sample, 0xFF, 0xFE) -> Enc.UTF16LE to 2
            starts(sample, 0xFE, 0xFF) -> Enc.UTF16BE to 2
            starts(sample, 0xEF, 0xBB, 0xBF) -> Enc.UTF8 to 3
            else -> null
        }
        if (bom != null) return if (sample.size <= bom.second) Head.Empty else Head.Text(bom.first, bom.second)

        when {
            starts(sample, 0x50, 0x4B, 0x03, 0x04) -> return Head.Binary("it is a ZIP/JAR archive")
            starts(sample, 0x1F, 0x8B) -> return Head.Binary("it is compressed (.gz); extract it first")
            starts(sample, 0x4D, 0x5A) -> return Head.Binary("it is a program file")
            starts(sample, 0x7F, 0x45, 0x4C, 0x46) -> return Head.Binary("it is a program file")
        }
        var control = 0
        for (b in sample) {
            val v = b.toInt() and 0xFF
            if (v == 0) return Head.Binary("it contains binary data")
            // Tab, line feeds, form feed and ESC (colored console output) are normal in logs.
            if (v < 0x20 && v != 9 && v != 10 && v != 12 && v != 13 && v != 27) control++
        }
        if (control * 100 > sample.size * 5) return Head.Binary("it contains binary data")
        return Head.Text(Enc.UTF8, 0)
    }

    // ---- reading ---------------------------------------------------------------------------------

    /**
     * Reads the last [maxBytes] of the file and returns them as UTF-8. UTF-8 (with or without a BOM) is read as it is;
     * UTF-16 files with a BOM are converted; any other bytes are decoded as UTF-8 with replacement characters, exactly
     * like the normal scan, so the ASCII client names the rules look for are never lost. [onProgress] gets 0..1.
     */
    fun read(src: LogSource, maxBytes: Int, onProgress: (Float) -> Unit = {}, maxMs: Long = DEFAULT_MAX_MS): LogRead {
        val deadline = System.currentTimeMillis() + maxMs
        val sample = readSample(src) ?: return LogRead.Unreadable(UNREADABLE)
        val head = when (val h = checkHead(sample)) {
            is Head.Empty -> return LogRead.Empty
            is Head.Binary -> return LogRead.NotText(h.reason)
            is Head.Text -> h
        }
        return try {
            val ins = src.open() ?: return LogRead.Unreadable(UNREADABLE)
            ins.use { readTail(it, src.sizeBytes, maxBytes, head, deadline, onProgress) }
        } catch (s: Stop) {
            s.result
        } catch (e: Exception) {
            LogRead.Unreadable("The file could not be read to the end (${e.javaClass.simpleName}).")
        }
    }

    private fun readTail(ins: InputStream, size: Long, max: Int, head: Head.Text, deadline: Long, onProgress: (Float) -> Unit): LogRead {
        val scratch = ByteArray(16 * 1024)
        var consumed = 0L
        fun check() {
            if (System.currentTimeMillis() > deadline) throw Stop(LogRead.Unreadable("Reading the file took too long, so it was stopped."))
        }
        fun progress() {
            if (size > 0) onProgress((consumed.toFloat() / size).coerceIn(0f, 1f))
        }

        // When the size is known, jump to the last part instead of reading everything.
        if (size > max) {
            var toSkip = size - max
            // UTF-16 code units are two bytes: keep the window on an even offset.
            if (head.enc != Enc.UTF8 && toSkip % 2L != 0L) toSkip--
            while (toSkip > 0) {
                check()
                val s = ins.skip(toSkip)
                if (s > 0) {
                    consumed += s
                    toSkip -= s
                } else {
                    // Some providers cannot seek: read and discard instead.
                    val n = ins.read(scratch, 0, minOf(scratch.size.toLong(), toSkip).toInt())
                    if (n < 0) break
                    consumed += n
                    toSkip -= n
                    if (consumed > MAX_SEQUENTIAL) throw Stop(LogRead.Unreadable("The file is too large to reach its end on this device."))
                }
                progress()
            }
        }

        val startOffset = consumed
        var acc = ByteArrayOutputStream()
        var dropped = 0L
        while (true) {
            check()
            val n = ins.read(scratch)
            if (n < 0) break
            acc.write(scratch, 0, n)
            consumed += n
            if (acc.size() > 2 * max) {
                val all = acc.toByteArray()
                val keep = all.copyOfRange(all.size - max, all.size)
                dropped += (all.size - max)
                acc = ByteArrayOutputStream().also { it.write(keep) }
            }
            if (consumed > MAX_SEQUENTIAL * 2) throw Stop(LogRead.Unreadable("The file is too large to read on this device."))
            progress()
        }
        var bytes = acc.toByteArray()
        var offset = startOffset + dropped // file offset of bytes[0]
        if (bytes.size > max) {
            offset += bytes.size - max
            bytes = bytes.copyOfRange(bytes.size - max, bytes.size)
        }
        if (head.enc != Enc.UTF8 && offset % 2L != 0L && bytes.isNotEmpty()) {
            bytes = bytes.copyOfRange(1, bytes.size)
            offset++
        }
        // Never hand the byte-order mark to the rules.
        if (offset < head.bom) {
            val cut = minOf((head.bom - offset).toInt(), bytes.size)
            bytes = bytes.copyOfRange(cut, bytes.size)
            offset += cut
        }
        val truncated = offset > head.bom
        val utf8 = when (head.enc) {
            Enc.UTF8 -> bytes
            else -> {
                val even = if (bytes.size % 2 == 1) bytes.copyOf(bytes.size - 1) else bytes
                String(even, head.enc.charset!!).toByteArray(Charsets.UTF_8)
            }
        }
        onProgress(1f)
        return LogRead.Ok(utf8, maxOf(size, consumed), truncated, head.enc.label)
    }
}
