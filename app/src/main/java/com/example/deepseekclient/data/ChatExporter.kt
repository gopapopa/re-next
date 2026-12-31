package com.example.deepseekclient.data

import org.json.JSONArray
import org.json.JSONObject

/** Supported chat export formats (the "Export chat" request from ChatGPT/DeepSeek communities). */
enum class ChatExportFormat(val id: String, val extension: String) {
    MARKDOWN("markdown", "md"),
    JSON("json", "json"),
    HTML("html", "html"),
    TEXT("text", "txt");

    companion object {
        fun fromId(raw: String?): ChatExportFormat = entries.firstOrNull { it.id == raw || it.extension == raw } ?: MARKDOWN
    }
}

data class ChatExportTool(val tool: String, val title: String, val ok: Boolean, val detail: String)

data class ChatExportMessage(
    val role: String,
    val text: String,
    val thinking: String = "",
    val tools: List<ChatExportTool> = emptyList()
)

data class ChatExportDocument(
    val title: String,
    val sessionId: String?,
    val exportedAtMs: Long,
    val messages: List<ChatExportMessage>
)

/**
 * Renders a chat as Markdown, JSON, HTML or plain text. Pure Kotlin (no Android deps) so it is unit-tested;
 * the result is written to Downloads by [CodeDownloader].
 */
object ChatExporter {
    fun render(format: ChatExportFormat, doc: ChatExportDocument): String = when (format) {
        ChatExportFormat.MARKDOWN -> markdown(doc)
        ChatExportFormat.JSON -> json(doc)
        ChatExportFormat.HTML -> html(doc)
        ChatExportFormat.TEXT -> text(doc)
    }

    fun markdown(doc: ChatExportDocument): String = buildString {
        appendLine("# ${doc.title.ifBlank { "Чат" }}")
        appendLine()
        appendLine("_Экспортировано ${formatTimestamp(doc.exportedAtMs)} · Re:seek_")
        appendLine()
        if (doc.messages.isEmpty()) {
            appendLine("_(пустой чат)_")
            return@buildString
        }
        doc.messages.forEach { msg ->
            appendLine(if (msg.role == ROLE_USER) "**Вы:**" else "**DeepSeek:**")
            appendLine()
            if (msg.thinking.isNotBlank()) {
                appendLine("<details><summary>Размышления</summary>")
                appendLine()
                appendLine(msg.thinking.trim())
                appendLine()
                appendLine("</details>")
                appendLine()
            }
            msg.tools.forEach { tool ->
                val mark = if (tool.ok) "✅" else "❌"
                appendLine("> $mark `${tool.tool}` — ${tool.title}")
                tool.detail.takeIf { it.isNotBlank() }?.let { detail ->
                    detail.lines().take(8).forEach { appendLine("> ").appendLine(it) }
                }
            }
            if (msg.tools.isNotEmpty()) appendLine()
            appendLine(msg.text.ifBlank { if (msg.tools.isEmpty()) "_(пусто)_" else "" })
            appendLine()
        }
    }.trimEnd() + "\n"

    fun text(doc: ChatExportDocument): String = buildString {
        appendLine(doc.title.ifBlank { "Чат" })
        appendLine("Экспортировано ${formatTimestamp(doc.exportedAtMs)}")
        appendLine("=".repeat(60))
        doc.messages.forEach { msg ->
            appendLine(if (msg.role == ROLE_USER) "Вы:" else "DeepSeek:")
            if (msg.thinking.isNotBlank()) {
                appendLine("[Размышления]")
                appendLine(msg.thinking.trim())
            }
            msg.tools.forEach { tool ->
                appendLine("[${tool.tool}] ${tool.title}${if (tool.ok) "" else " (ошибка)"}")
            }
            appendLine(msg.text)
            appendLine("-".repeat(60))
        }
    }.trimEnd() + "\n"

    fun json(doc: ChatExportDocument): String {
        val root = JSONObject()
            .put("format", "reseek-chat-export")
            .put("version", 1)
            .put("title", doc.title)
            .put("session_id", doc.sessionId ?: JSONObject.NULL)
            .put("exported_at", doc.exportedAtMs)
        val array = JSONArray()
        doc.messages.forEach { msg ->
            val tools = JSONArray()
            msg.tools.forEach { tool ->
                tools.put(
                    JSONObject().put("tool", tool.tool).put("title", tool.title).put("ok", tool.ok).put("detail", tool.detail)
                )
            }
            array.put(
                JSONObject()
                    .put("role", msg.role)
                    .put("text", msg.text)
                    .put("thinking", msg.thinking)
                    .put("tools", tools)
            )
        }
        root.put("messages", array)
        return root.toString(2)
    }

    fun html(doc: ChatExportDocument): String {
        val esc = { raw: String -> raw.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;") }
        val body = buildString {
            doc.messages.forEach { msg ->
                val cls = if (msg.role == ROLE_USER) "user" else "assistant"
                append("<article class=\"msg ").append(cls).append("\">")
                append("<div class=\"who\">").append(if (msg.role == ROLE_USER) "Вы" else "DeepSeek").append("</div>")
                if (msg.thinking.isNotBlank()) {
                    append("<details><summary>Размышления</summary><pre>").append(esc(msg.thinking.trim())).append("</pre></details>")
                }
                if (msg.tools.isNotEmpty()) {
                    append("<ul class=\"tools\">")
                    msg.tools.forEach { tool ->
                        append("<li class=\"").append(if (tool.ok) "ok" else "err").append("\"><code>")
                            .append(esc(tool.tool)).append("</code> — ").append(esc(tool.title))
                        tool.detail.takeIf { it.isNotBlank() }?.let { append("<pre>").append(esc(it.take(2000))).append("</pre>") }
                        append("</li>")
                    }
                    append("</ul>")
                }
                append("<pre class=\"text\">").append(esc(msg.text)).append("</pre>")
                append("</article>")
            }
        }
        return """<!doctype html>
<html lang="ru"><head><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1">
<title>${esc(doc.title.ifBlank { "Чат" })}</title>
<style>
body{font-family:-apple-system,Roboto,"Segoe UI",sans-serif;max-width:760px;margin:24px auto;padding:0 16px;line-height:1.5;background:#fafafa;color:#111}
h1{font-size:1.3rem;margin:0 0 4px}.meta{color:#666;font-size:.85rem;margin-bottom:20px}
.msg{background:#fff;border:1px solid #e5e5e5;border-radius:12px;padding:12px 14px;margin:12px 0}
.msg.user{background:#f1f5ff}.who{font-weight:600;font-size:.85rem;color:#555;margin-bottom:6px}
pre.text{white-space:pre-wrap;word-break:break-word;font:inherit;margin:0}
details summary{cursor:pointer;color:#666;font-size:.85rem}details pre{white-space:pre-wrap;background:#f5f5f5;padding:8px;border-radius:8px;font-size:.85rem}
ul.tools{list-style:none;padding:0;margin:6px 0}ul.tools li{font-size:.85rem;color:#444;margin:4px 0}ul.tools li.err{color:#b00}ul.tools pre{white-space:pre-wrap;background:#f7f7f7;padding:6px;border-radius:6px;font-size:.78rem}
</style></head><body>
<h1>${esc(doc.title.ifBlank { "Чат" })}</h1>
<div class="meta">Экспортировано ${formatTimestamp(doc.exportedAtMs)} · Re:seek</div>
$body
</body></html>
"""
    }

    private fun formatTimestamp(ms: Long): String {
        val fmt = java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss", java.util.Locale.US)
        return fmt.format(java.util.Date(ms)) + " (UTC" + utcOffset(ms) + ")"
    }

    private fun utcOffset(ms: Long): String {
        val offsetMinutes = java.util.TimeZone.getDefault().getOffset(ms) / 60_000
        val sign = if (offsetMinutes < 0) "-" else "+"
        val abs = kotlin.math.abs(offsetMinutes)
        return "$sign${abs / 60}:${(abs % 60).toString().padStart(2, '0')}"
    }

    const val ROLE_USER = "user"
    const val ROLE_ASSISTANT = "assistant"
}
