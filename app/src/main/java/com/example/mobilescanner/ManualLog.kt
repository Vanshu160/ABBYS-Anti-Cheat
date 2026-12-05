package com.example.mobilescanner

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.OpenableColumns
import java.io.File
import java.io.InputStream

/** The outcome of scanning a hand-picked log: findings in the normal format, or a reason nothing could be scanned. */
internal sealed class LogScan {
    class Done(val findings: List<ScanFinding>) : LogScan()
    class Failed(val reason: String) : LogScan()
}

/**
 * A log read from a [LogSource], presented to the log rules as if it were the latest.log of a game folder.
 * It is a directory-less, read-only entry holding bytes already converted to UTF-8.
 */
internal class PickedLogEntry(
    override val name: String,
    private val utf8: ByteArray,
    override val modified: Long,
    override val size: Long
) : McEntry {
    override val path: String get() = name
    override val isDir: Boolean get() = false
    override fun children(): List<McEntry>? = null
    override fun readTail(maxBytes: Int): ByteArray? = if (utf8.size <= maxBytes) utf8 else utf8.copyOfRange(utf8.size - maxBytes, utf8.size)
    override fun readHead(maxBytes: Int): ByteArray? = utf8.copyOf(minOf(maxBytes, utf8.size))
    override fun <T> withFile(block: (File) -> T): T? = null
    override fun asFile(): File? = null
}

/**
 * Scanning of a log the player picked by hand. File selection ([LogPicker]) and reading ([LogImport]) are separate
 * from detection: the bytes are handed to [MinecraftScanner.scanPickedLog], which is the same log routine the normal
 * Minecraft scan uses, so the same lines give the same findings, severities, titles and verdict.
 */
internal object ManualLog {
    const val COVERAGE_TITLE = "Log scan coverage"

    fun run(source: LogSource, onProgress: (Float) -> Unit = {}): LogScan {
        return when (val r = LogImport.read(source, MinecraftScanner.LOG_BYTES, onProgress)) {
            is LogRead.Empty -> LogScan.Failed("The selected file is empty, so there is nothing to scan.")
            is LogRead.NotText -> LogScan.Failed("The selected file does not look like a text log (${r.reason}).")
            is LogRead.Unreadable -> LogScan.Failed(r.reason)
            is LogRead.Ok -> {
                val name = LogImport.cleanName(source.displayName)
                val entry = PickedLogEntry(name, r.utf8, source.modifiedMs, r.totalBytes)
                val findings = ArrayList(MinecraftScanner.scanPickedLog(entry))
                findings.add(coverage(name, r, MinecraftScanner.logLines(r.utf8).size))
                LogScan.Done(CheatScanner.capFindings(findings))
            }
        }
    }

    private fun coverage(name: String, r: LogRead.Ok, lines: Int): ScanFinding {
        val size = LogImport.formatSize(r.totalBytes)
        val window = if (r.truncated) "the last part of the file (the file is larger than the ${MinecraftScanner.LOG_BYTES / 1024} KB window the normal scan reads from latest.log)" else "the whole file"
        return ScanFinding(
            "INFO", ManualLog.COVERAGE_TITLE,
            "Read $name ($size, ${r.encoding}): $window, then the last $lines line(s) were checked with the same rules as a normal Minecraft scan. " +
                "Only this log was inspected; mods, configs, launcher folders and other files were not, so this result says nothing about them. " +
                "The log file itself is not uploaded."
        )
    }
}

/** Reads a document the player picked with Android's system file picker (content:// URI) without needing storage permissions. */
internal class ContentLogSource(private val context: Context, private val uri: Uri) : LogSource {
    private class Meta(val name: String?, val size: Long, val modified: Long)

    private val meta: Meta by lazy { query() }

    override val displayName: String get() = meta.name ?: uri.lastPathSegment ?: ""
    override val sizeBytes: Long get() = meta.size
    override val modifiedMs: Long get() = meta.modified

    val mimeType: String? by lazy {
        try {
            context.contentResolver.getType(uri)
        } catch (e: Exception) {
            null
        }
    }

    override fun open(): InputStream? = try {
        // Only documents handed over by the system picker; never a path on disk.
        if (uri.scheme != "content") null else context.contentResolver.openInputStream(uri)
    } catch (e: Exception) {
        null
    }

    private fun query(): Meta {
        var name: String? = null
        var size = -1L
        var modified = 0L
        try {
            context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)?.use { c ->
                if (c.moveToFirst()) {
                    val ni = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    val si = c.getColumnIndex(OpenableColumns.SIZE)
                    if (ni >= 0 && !c.isNull(ni)) name = c.getString(ni)
                    if (si >= 0 && !c.isNull(si)) size = c.getLong(si)
                }
            }
        } catch (e: Exception) {
            // the provider does not answer; the name and size stay unknown
        }
        try {
            context.contentResolver.query(uri, arrayOf(DocumentsContract.Document.COLUMN_LAST_MODIFIED), null, null, null)?.use { c ->
                if (c.moveToFirst() && !c.isNull(0)) modified = c.getLong(0)
            }
        } catch (e: Exception) {
            // not a documents provider: the modified time stays unknown
        }
        return Meta(name, size, modified)
    }
}

/** The selection step for the UI: turns a picked URI into what the player sees and a source the scanner can read. */
internal object LogPicker {
    fun source(context: Context, uri: Uri): ContentLogSource = ContentLogSource(context, uri)

    fun inspect(context: Context, uri: Uri): LogPick {
        if (uri.scheme != "content") {
            return LogPick(LogImport.cleanName(uri.lastPathSegment), -1, "Unsupported location", "Android did not hand over this file through the file picker.")
        }
        val src = ContentLogSource(context, uri)
        return LogImport.inspect(src, src.mimeType)
    }
}
