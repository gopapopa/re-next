package com.example.deepseekclient.data

import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicInteger

/**
 * Artifact store for large tool outputs (issue "Token economy: artifact store").
 *
 * When a tool output exceeds the inline budget the full text is written under
 * `/app_files/tool_out/<day>/...txt` (the app's `filesDir/app_files`, readable from Alpine) and the model
 * receives a short preview plus the path. `read_output` / `grep_output` fetch only the needed parts, so
 * the full output is never re-read on every later step.
 */
class ToolOutputStore(private val appFilesRoot: File) {
    data class Page(val path: String, val totalLines: Int, val startLine: Int, val lines: List<String>)
    data class Match(val line: Int, val text: String)
    data class GrepResult(val path: String, val matches: List<Match>, val truncated: Boolean, val error: String?)

    private val counter = AtomicInteger(0)

    /** Writes [content] and returns the Alpine-visible path. Very large outputs are capped at [MAX_ARTIFACT_BYTES]. */
    fun save(label: String, content: String): String {
        val day = SimpleDateFormat("yyyyMMdd", Locale.US).format(Date())
        val dir = File(File(appFilesRoot, ROOT_DIR), day)
        dir.mkdirs()
        val stamp = SimpleDateFormat("HHmmss", Locale.US).format(Date())
        val safeLabel = label.replace(Regex("[^A-Za-z0-9._-]+"), "_").trim('_').take(40).ifEmpty { "out" }
        var target: File
        do {
            target = File(dir, "${stamp}_${counter.incrementAndGet()}_$safeLabel.txt")
        } while (target.exists())
        val bytes = content.toByteArray(Charsets.UTF_8)
        target.outputStream().use { out ->
            if (bytes.size <= MAX_ARTIFACT_BYTES) {
                out.write(bytes)
            } else {
                out.write(bytes, 0, MAX_ARTIFACT_BYTES)
                out.write("\n[artifact capped at ${MAX_ARTIFACT_BYTES} bytes]".toByteArray(Charsets.UTF_8))
            }
        }
        prune(dir.parentFile)
        return "$APP_FILES_PREFIX/$ROOT_DIR/$day/${target.name}"
    }

    /** Resolves an Alpine `/app_files/...` path to a real file inside the app files root (no traversal). */
    fun resolve(alpinePath: String): File? {
        val cleaned = alpinePath.trim()
        if (!cleaned.startsWith("$APP_FILES_PREFIX/")) return null
        val rel = cleaned.removePrefix("$APP_FILES_PREFIX/")
        val root = appFilesRoot.canonicalFile
        val candidate = File(root, rel).canonicalFile
        if (!candidate.path.startsWith(root.path + File.separator)) return null
        return candidate.takeIf { it.isFile }
    }

    /** Lines [offset, offset + limit) (1-based [offset], default 1). */
    fun read(path: String, offset: Int = 1, limit: Int = DEFAULT_READ_LINES): Page? {
        val file = resolve(path) ?: return null
        val all = readLines(file)
        val start = offset.coerceAtLeast(1)
        val count = limit.coerceIn(1, MAX_READ_LINES)
        val fromIndex = (start - 1).coerceAtMost(all.size)
        val slice = all.drop(fromIndex).take(count)
        return Page(path = path, totalLines = all.size, startLine = start, lines = slice)
    }

    /** Regex search with [context] lines around each match. */
    fun grep(
        path: String,
        pattern: String,
        context: Int = 0,
        ignoreCase: Boolean = true,
        maxMatches: Int = MAX_GREP_MATCHES
    ): GrepResult {
        val file = resolve(path) ?: return GrepResult(path, emptyList(), truncated = false, error = "файл не найден: $path")
        val regex = try {
            Regex(pattern, if (ignoreCase) setOf(RegexOption.IGNORE_CASE) else emptySet())
        } catch (e: Exception) {
            return GrepResult(path, emptyList(), truncated = false, error = "неверный regex: ${e.message}")
        }
        val lines = readLines(file)
        val matches = ArrayList<Match>()
        var truncated = false
        for ((idx, line) in lines.withIndex()) {
            if (!regex.containsMatchIn(line)) continue
            if (matches.size >= maxMatches) {
                truncated = true
                break
            }
            if (context <= 0) {
                matches += Match(idx + 1, line)
                continue
            }
            val from = (idx - context).coerceAtLeast(0)
            val to = (idx + context).coerceAtMost(lines.size - 1)
            val block = buildString {
                for (i in from..to) {
                    if (i == idx) append("${i + 1}: ").appendLine(lines[i])
                    else append("${i + 1}- ").appendLine(lines[i])
                }
            }.trimEnd()
            matches += Match(idx + 1, block)
        }
        return GrepResult(path, matches, truncated, error = null)
    }

    private fun readLines(file: File): List<String> {
        if (file.length() > MAX_ARTIFACT_BYTES * 4) {
            // Guard against the model pointing us at huge unrelated files: read a bounded prefix.
            return file.inputStream().use { input ->
                val buffer = ByteArray(MAX_ARTIFACT_BYTES * 4)
                val read = input.read(buffer)
                String(buffer, 0, read.coerceAtLeast(0), Charsets.UTF_8).lines()
            }
        }
        return file.readLines(Charsets.UTF_8)
    }

    /** Keeps only the newest [MAX_DAY_DIRS] day folders so artifacts cannot grow without bound. */
    private fun prune(root: File?) {
        val dirs = root?.listFiles()?.filter { it.isDirectory } ?: return
        if (dirs.size <= MAX_DAY_DIRS) return
        dirs.sortedBy { it.name }.take(dirs.size - MAX_DAY_DIRS).forEach { it.deleteRecursively() }
    }

    companion object {
        const val APP_FILES_PREFIX = "/app_files"
        const val ROOT_DIR = "tool_out"
        const val DEFAULT_READ_LINES = 120
        const val MAX_READ_LINES = 400
        const val MAX_GREP_MATCHES = 60
        const val MAX_ARTIFACT_BYTES = 2 * 1024 * 1024
        const val MAX_DAY_DIRS = 14
    }
}
