package com.example.deepseekclient.data

import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** In-memory multi-account store used to exercise rotation and per-account token resolution. */
private class FakeAccountStore : DeepSeekAuthSessionStore {
    private val sessions = LinkedHashMap<String, DeepSeekAuthSession>()
    private var activeId: String? = null

    override fun save(session: DeepSeekAuthSession) {
        sessions[session.userId] = session
        if (activeId == null) activeId = session.userId
    }

    override fun read(): DeepSeekAuthSession? = activeId?.let { sessions[it] }

    override fun clear() {
        activeId?.let { sessions.remove(it) }
        activeId = sessions.keys.firstOrNull()
    }

    override fun accounts(): List<DeepSeekAuthSession> = sessions.values.toList()

    override fun activeAccountId(): String? = activeId

    override fun selectAccount(userId: String): Boolean {
        if (!sessions.containsKey(userId)) return false
        activeId = userId
        return true
    }

    override fun removeAccount(userId: String): Boolean {
        if (sessions.remove(userId) == null) return false
        if (activeId == userId) activeId = sessions.keys.firstOrNull()
        return true
    }
}

class MultiAccountTest {
    private fun session(id: String, token: String? = "tok-$id", ticket: String? = null) =
        DeepSeekAuthSession(token = token, userId = id, email = "$id@example.com", mobileNumber = null, mfaTicket = ticket)

    @Test
    fun rotatorCyclesRoundRobinOverAuthenticatedAccountsOnly() {
        val store = FakeAccountStore()
        store.save(session("a"))
        store.save(session("b"))
        store.save(session("pending", token = null, ticket = "mfa"))
        val rotator = AccountRotator(store)

        assertEquals(listOf("a", "b"), rotator.available())
        assertEquals(listOf("a", "b", "a", "b"), List(4) { rotator.next() })
        assertEquals("b", rotator.next(excluding = listOf("a")))
        assertNull(rotator.next(excluding = listOf("a", "b")))
    }

    @Test
    fun clearingActiveAccountActivatesNextStoredOne() {
        val store = FakeAccountStore()
        store.save(session("a"))
        store.save(session("b"))
        assertEquals("a", store.activeAccountId())
        assertEquals("tok-a", store.bearerToken())

        store.clear()
        assertEquals("b", store.activeAccountId())
        assertEquals("tok-b", store.bearerToken())
        assertEquals(1, store.accounts().size)

        store.clear()
        assertNull(store.read())
        assertNull(store.bearerToken())
    }

    @Test
    fun bearerTokenForSpecificAccountIgnoresPendingMfaSessions() {
        val store = FakeAccountStore()
        store.save(session("a"))
        store.save(session("pending", token = "raw", ticket = "mfa"))
        assertEquals("tok-a", store.bearerTokenFor("a"))
        assertNull(store.bearerTokenFor("pending"))
        assertNull(store.bearerTokenFor("missing"))
        assertEquals("tok-a", store.bearerTokenFor(null))
    }

    @Test
    fun transportAttachesTheTokenOfTheRequestedAccount() {
        val tokens = mapOf("a" to "token-a", "b" to "token-b")
        val transport = DeepSeekTransport(authTokenProvider = { id -> tokens[id] })
        val request = Request.Builder().url("https://chat.deepseek.com/api/v0/chat_session/create").post(ByteArray(0).toRequestBody()).build()

        assertEquals("Bearer token-a", transport.authenticatedRequest(request, "a").header("Authorization"))
        assertEquals("Bearer token-b", transport.authenticatedRequest(request, "b").header("Authorization"))
        assertNull(transport.authenticatedRequest(request, "c").header("Authorization"))
    }

    @Test
    fun subagentToolIsParsedListedAsMutatingAndDescribed() {
        val raw = """
            Запускаю два субагента.
            ```json:tool
            {"tool":"subagent","task":"Посчитай строки в /app_files/a.txt","title":"Строки"}
            ```
            ```json:tool
            {"tool":"sub_agent","task":"Найди TODO в /app_files/b.txt"}
            ```
        """.trimIndent()
        val calls = DeepSeekToolParser.extractToolCalls(raw, DeepSeekToolParser.ALLOWED_TOOLS + DeepSeekToolParser.SUBAGENT_TOOLS)

        assertEquals(2, calls.size)
        assertEquals("subagent", calls[0].tool)
        assertEquals("subagent", calls[1].tool)
        assertEquals("Строки", calls[0].args.getString("title"))
        assertEquals("Найди TODO в /app_files/b.txt", calls[1].args.getString("task"))

        val executor = AgentToolExecutor()
        assertTrue(executor.isMutatingTool("subagent"))
        assertFalse(executor.isMutatingTool("skill.load"))
        assertEquals("Субагент: Строки", executor.describeTool("subagent", calls[0].args))
        assertEquals("Субагент: Найди TODO в /app_files/b.txt", executor.describeTool("subagent", calls[1].args))
        assertTrue(executor.formatApprovalDetail("subagent", JSONObject("{\"task\":\"сделай x\"}")).contains("сделай x"))
    }

    @Test
    fun directiveMentionsSubagentsOnlyWhenEnabled() {
        val executor = AgentToolExecutor()
        val off = executor.buildDirective(hasStoragePermission = false)
        val on = executor.buildDirective(hasStoragePermission = false, subAgentsEnabled = true)
        assertFalse(off.contains("subagent("))
        assertTrue(on.contains("subagent(task,title?,count?)"))
        assertTrue(executor.buildSubAgentDirective(hasStoragePermission = false).contains("[SUBAGENT]"))
    }
}
