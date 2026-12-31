package com.example.deepseekclient.data

/** Result of shrinking text before it is sent back to the model. */
data class CompactedText(
    val text: String,
    val savedChars: Int,
    val truncated: Boolean
)

/**
 * Helpers that reduce the amount of text (and therefore tokens) sent to the model
 * without losing the important head/tail of tool output.
 */
object TokenEconomy {
    const val DEFAULT_MAX_TOOL_OUTPUT_CHARS = 16_000
    const val ECONOMY_MAX_TOOL_OUTPUT_CHARS = 3_600
    const val ECONOMY_MAX_CONNECTOR_OUTPUT_CHARS = 3_200
    const val MAX_USER_MEMORY_CHARS = 1_500
    const val MAX_WORKSPACE_INSTRUCTIONS_CHARS = 1_500
    const val MAX_PROMPT_TEXT_CHARS = 1_500
    const val DEFAULT_TOKEN_LIMIT_5H = 300_000L
    const val DEFAULT_TOKEN_LIMIT_DAILY = 1_000_000L
    const val DEFAULT_TOKEN_LIMIT_MONTHLY = 10_000_000L
    const val MIN_TOKEN_LIMIT = 1_000L
    const val MAX_TOKEN_LIMIT = 10_000_000_000L
    const val DEFAULT_TOOL_RESULT_DELAY_MS = 1_000
    const val MAX_TOOL_RESULT_DELAY_MS = 30_000

    /** Trims prompt text and softly caps its length so user fields cannot bloat every chat. */
    fun clampPromptText(raw: String, maxChars: Int): String {
        val clean = raw.trim()
        if (maxChars <= 0 || clean.length <= maxChars) return clean
        return clean.take(maxChars).trimEnd() + "…"
    }

    private val ANSI_ESCAPE_RE = Regex("\u001B\\[[0-9;?]*[ -/]*[@-~]")
    private val EXTRA_BLANK_LINES_RE = Regex("\n{3,}")

    /**
     * Strips ANSI control sequences, normalizes line endings and squeezes runs of blank lines.
     * When the text is still longer than [maxChars], keeps whole leading and trailing lines and
     * replaces the middle with a footer that says how many lines were omitted, where the full output
     * lives ([artifactPath]) and how to narrow the command — so the model does not re-run it blindly.
     */
    fun compactText(raw: String, maxChars: Int, artifactPath: String? = null): CompactedText {
        val limit = maxChars.coerceAtLeast(128)
        val sanitized = sanitize(raw)
        if (sanitized.length <= limit) {
            return CompactedText(
                text = sanitized,
                savedChars = (raw.length - sanitized.length).coerceAtLeast(0),
                truncated = false
            )
        }
        val lines = sanitized.split('\n')
        val totalLines = lines.size
        val headBudget = (limit * 0.62f).toInt().coerceAtLeast(1)
        val tailBudget = (limit - headBudget).coerceAtLeast(1)

        // Whole lines from the start...
        val head = StringBuilder()
        var headCount = 0
        for (line in lines) {
            if (head.isNotEmpty() && head.length + line.length + 1 > headBudget) break
            if (head.isEmpty() && line.length > headBudget) {
                // A single oversized line (minified JSON, base64...): keep its beginning and mark the cut.
                head.append(line, 0, headBudget).append("…")
                headCount++
                break
            }
            if (head.isNotEmpty()) head.append('\n')
            head.append(line)
            headCount++
        }
        // ...and whole lines from the end, never overlapping the head part.
        val tail = StringBuilder()
        var tailCount = 0
        var index = lines.size - 1
        while (index >= headCount && tail.length < tailBudget) {
            val line = lines[index]
            if (tail.isNotEmpty() && tail.length + line.length + 1 > tailBudget) break
            if (tail.isEmpty() && line.length > tailBudget) {
                tail.insert(0, "…" + line.substring(line.length - tailBudget))
                tailCount++
                index--
                break
            }
            if (tail.isNotEmpty()) tail.insert(0, '\n')
            tail.insert(0, line)
            tailCount++
            index--
        }
        val omittedLines = (totalLines - headCount - tailCount).coerceAtLeast(0)
        val shownChars = head.length + tail.length
        val marker = buildString {
            append("\n...[сокращено: показано ").append(headCount + tailCount).append(" из ").append(totalLines).append(" строк")
            if (artifactPath != null) {
                append("; полный вывод: ").append(artifactPath)
                append(" — читай кусками через read_output или ищи через grep_output")
            } else {
                append("; сузь команду: grep -m / head -n / tail -n")
            }
            if (shownChars > 0 && omittedLines == 0) append(" (обрезаны слишком длинные строки)")
            append("]...\n")
        }
        val compacted = head.toString() + marker + tail.toString()
        return CompactedText(
            text = compacted,
            savedChars = (raw.length - compacted.length).coerceAtLeast(0),
            truncated = true
        )
    }

    fun sanitize(raw: String): String {
        val noAnsi = ANSI_ESCAPE_RE.replace(raw, "")
        val normalized = noAnsi.replace("\r\n", "\n").replace('\r', '\n').trimEnd()
        return EXTRA_BLANK_LINES_RE.replace(normalized, "\n\n")
    }
}
