package com.example.deepseekclient.data

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class AgentImprovementsTest {
    @get:Rule
    val temp = TemporaryFolder()

    // ---- Token economy: line-boundary truncation with footer (issue "truncate at line boundary") ----

    @Test
    fun compactTextCutsOnLineBoundariesAndReportsOmittedLines() {
        val lines = (1..400).map { "line $it: some fairly long content to fill the budget quickly" }
        val result = TokenEconomy.compactText(lines.joinToString("\n"), 600)
        assertTrue(result.truncated)
        assertTrue(result.text.startsWith("line 1:"))
        assertTrue(result.text.endsWith("line 400: some fairly long content to fill the budget quickly"))
        assertTrue(result.text.contains("показано"))
        assertTrue(result.text.contains("из 400 строк"))
        assertTrue(result.text.contains("grep -m / head -n / tail -n"))
        // Every kept line is whole: no line is cut in the middle.
        result.text.lineSequence().filter { it.startsWith("line ") }.forEach { whole ->
            assertTrue(whole.endsWith("budget quickly"))
        }
    }

    @Test
    fun compactTextPointsAtSavedArtifact() {
        val lines = (1..200).map { "row $it" }
        val result = TokenEconomy.compactText(lines.joinToString("\n"), 300, artifactPath = "/app_files/tool_out/20260101/1_ls.txt")
        assertTrue(result.text.contains("/app_files/tool_out/20260101/1_ls.txt"))
        assertTrue(result.text.contains("read_output"))
        val small = TokenEconomy.compactText("short", 300, artifactPath = "/x")
        assertFalse(small.truncated)
        assertFalse(small.text.contains("/x"))
    }

    @Test
    fun compactTextHandlesSingleOversizedLine() {
        val result = TokenEconomy.compactText("a".repeat(5_000), 300)
        assertTrue(result.truncated)
        assertTrue(result.text.length < 700)
    }

    // ---- Reasoning leak stripping (issue "Strip leaked think blocks") ----

    @Test
    fun stripsCompleteThinkBlocksInMiddleAndAtStart() {
        val middle = "Answer part one <think>secret reasoning</think> and part two"
        assertEquals("Answer part one  and part two", DeepSeekToolParser.stripReasoningLeak(middle, isStreaming = false))
        val start = "<think>\nplanning\n</think>\nVisible answer"
        assertEquals("\nVisible answer", DeepSeekToolParser.stripReasoningLeak(start, isStreaming = false))
    }

    @Test
    fun streamingHidesUnclosedThinkTailUntilItCloses() {
        val partial = "Thinking out loud <think>still reasoning"
        assertEquals("Thinking out loud ", DeepSeekToolParser.stripReasoningLeak(partial, isStreaming = true))
        // Non-streaming keeps the text as is when the block never closed (nothing to strip safely).
        assertEquals(partial, DeepSeekToolParser.stripReasoningLeak(partial, isStreaming = false))
        val closed = "Answer <think>reasoning</think> final"
        assertEquals("Answer  final", DeepSeekToolParser.stripReasoningLeak(closed, isStreaming = true))
    }

    @Test
    fun thinkTagsInsideCodeFencesArePreserved() {
        val code = "Example:\n```html\n<think>not reasoning</think>\n```\nafter"
        assertEquals(code, DeepSeekToolParser.stripReasoningLeak(code, isStreaming = false))
    }

    @Test
    fun stripMarkupAppliesReasoningLeakStripping() {
        val raw = "<think>hidden</think>Hello"
        assertEquals("Hello", DeepSeekToolParser.stripMarkup(raw, isStreaming = false))
    }

    // ---- Artifact store + read_output / grep_output ----

    @Test
    fun toolOutputStoreSavesReadsAndGreps() {
        val root = temp.newFolder("files")
        val store = ToolOutputStore(root)
        val content = (1..500).joinToString("\n") { "line $it" }
        val path = store.save("ls -la", content)
        assertTrue(path.startsWith("/app_files/tool_out/"))
        assertTrue(path.endsWith(".txt"))
        assertNotNull(store.resolve(path))

        val first = store.read(path, offset = 1, limit = 120)!!
        assertEquals(500, first.totalLines)
        assertEquals(120, first.lines.size)
        assertEquals("line 1", first.lines.first())
        val last = store.read(path, offset = 495, limit = 120)!!
        assertEquals("line 500", last.lines.last())
        assertEquals(6, last.lines.size)

        val grep = store.grep(path, "^line 1[0-9]$", context = 1)
        assertNull(grep.error)
        assertEquals(10, grep.matches.size)
        assertEquals(10, grep.matches.first().line)
        assertTrue(grep.matches.first().text.contains("9- line 9"))
        assertTrue(grep.matches.first().text.contains("10: line 10"))

        val bad = store.grep(path, "(")
        assertNotNull(bad.error)
        assertNull(store.read("/app_files/../../etc/passwd"))
        assertNull(store.resolve("/sdcard/x"))
    }

    @Test
    fun outputToolsAreParsedAndRouted() {
        val raw = """
            ```json:tool
            {"tool":"read_output","path":"/app_files/tool_out/a.txt","offset":200,"limit":50}
            ```
        """.trimIndent()
        val calls = DeepSeekToolParser.extractToolCalls(raw)
        assertEquals(1, calls.size)
        assertEquals("read_output", calls[0].tool)
        assertEquals(200, calls[0].args.getInt("offset"))

        val executor = AgentToolExecutor(outputStore = ToolOutputStore(temp.newFolder("files")))
        assertTrue(executor.hasOutputStore)
        assertFalse(executor.isMutatingTool("read_output"))
        assertFalse(executor.isMutatingTool("grep_output"))
        val missing = executor.execReadOutput(JSONObject("""{"path":"/app_files/tool_out/missing.txt"}"""), null)
        assertFalse(missing.ok)
        assertTrue(missing.outputForModel.contains("не найден"))
        assertTrue(executor.buildDirective(hasStoragePermission = false).contains("read_output(path"))
        assertFalse(AgentToolExecutor().buildDirective(hasStoragePermission = false).contains("read_output(path"))
    }

    // ---- Shared loop guard ----

    @Test
    fun loopGuardStopsAfterConsecutiveDuplicateSteps() {
        val guard = AgentLoopGuard(maxDuplicateSteps = 3)
        assertFalse(guard.record(listOf("a")))
        assertFalse(guard.record(listOf("a")))
        assertFalse(guard.record(listOf("a", "b")))
        assertFalse(guard.record(listOf("a", "b")))
        assertFalse(guard.record(listOf("a", "b")))
        assertTrue(guard.record(listOf("a", "b")))
    }

    // ---- Chat export ----

    @Test
    fun chatExporterRendersAllFormats() {
        val doc = ChatExportDocument(
            title = "Plan <b>",
            sessionId = "s1",
            exportedAtMs = 1_700_000_000_000L,
            messages = listOf(
                ChatExportMessage(role = "user", text = "Привет"),
                ChatExportMessage(
                    role = "assistant",
                    text = "Ответ",
                    thinking = "думаю",
                    tools = listOf(ChatExportTool("shell", "ls", ok = true, detail = "a.txt"))
                )
            )
        )
        val md = ChatExporter.render(ChatExportFormat.MARKDOWN, doc)
        assertTrue(md.contains("# Plan <b>"))
        assertTrue(md.contains("**Вы:**"))
        assertTrue(md.contains("**DeepSeek:**"))
        assertTrue(md.contains("`shell` — ls"))
        assertTrue(md.contains("<details>"))
        val json = JSONObject(ChatExporter.render(ChatExportFormat.JSON, doc))
        assertEquals("renext-chat-export", json.getString("format"))
        assertEquals(2, json.getJSONArray("messages").length())
        assertEquals("shell", json.getJSONArray("messages").getJSONObject(1).getJSONArray("tools").getJSONObject(0).getString("tool"))
        val html = ChatExporter.render(ChatExportFormat.HTML, doc)
        assertTrue(html.contains("&lt;b&gt;"))
        assertFalse(html.contains("Plan <b>"))
        assertTrue(ChatExporter.render(ChatExportFormat.TEXT, doc).contains("DeepSeek:"))
        assertEquals(ChatExportFormat.JSON, ChatExportFormat.fromId("json"))
        assertEquals(ChatExportFormat.MARKDOWN, ChatExportFormat.fromId("unknown"))
    }
}
