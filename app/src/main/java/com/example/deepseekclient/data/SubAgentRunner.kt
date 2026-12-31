package com.example.deepseekclient.data

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

/** Marks a coroutine as running inside a subagent; the `subagent` tool refuses nested calls. */
class SubAgentScope(val marker: String) : AbstractCoroutineContextElement(SubAgentScope) {
    companion object Key : CoroutineContext.Key<SubAgentScope>
}

/** Per-turn inputs the main agent hands to every subagent it spawns. */
data class SubAgentContext(
    /** System directive for the subagent (environment + tools); the task text is appended by the runner. */
    val directive: String,
    val allowedTools: Set<String>,
    val thinkingEnabled: Boolean,
    val searchEnabled: Boolean,
    val rotationEnabled: Boolean
)

/** Live progress of a running subagent (surfaced in the parent's tool block). */
data class SubAgentProgress(val step: Int, val tool: String?, val title: String)

/**
 * Runs a task in its own server chat session with full agent tools and no step cap, returning the final answer.
 *
 * Chats never depend on the number of accounts: every call creates its own chat session. Sessions are spread
 * round-robin over all stored accounts when rotation is enabled (a single account simply hosts all chats),
 * otherwise they use the active account. When the chosen account answers with a quota/auth error the task is
 * retried on the next account with a fresh session. At most [MAX_PARALLEL] subagents run at once; extra ones wait.
 */
class SubAgentRunner(
    private val chatRepo: ChatRepository,
    private val toolExecutor: AgentToolExecutor,
    private val sessions: DeepSeekAuthSessionStore?,
    private val rotator: AccountRotator,
    private val sessionAccounts: SessionAccountMap
) {
    private val gate = Semaphore(MAX_PARALLEL)

    data class Outcome(
        val ok: Boolean,
        val answer: String,
        val steps: Int,
        val toolCalls: Int,
        val accountLabel: String,
        val note: String? = null
    )

    suspend fun run(
        task: String,
        title: String,
        context: SubAgentContext,
        defaultTimeoutSec: Int,
        maxOutputChars: Int?,
        totalTimeoutMs: Long = DEFAULT_TOTAL_TIMEOUT_MS,
        onProgress: ((SubAgentProgress) -> Unit)? = null
    ): Outcome {
        val cleanTask = task.trim()
        if (cleanTask.isBlank()) return Outcome(false, "", 0, 0, "-", "пустая задача")
        gate.acquire()
        try {
            val excluded = LinkedHashSet<String>()
            val attempts = (sessions?.accounts()?.size ?: 0) + 1
            var lastError: Exception? = null
            for (attempt in 0 until attempts.coerceAtLeast(1)) {
                val accountId = pickAccount(excluded, context.rotationEnabled)
                if (attempt > 0 && accountId == null) break
                try {
                    val outcome = withTimeoutOrNull(totalTimeoutMs) {
                        withContext(AccountScope(accountId) + SubAgentScope(accountId ?: "active")) {
                            runOnce(cleanTask, context, accountId, defaultTimeoutSec, maxOutputChars, onProgress)
                        }
                    }
                    if (outcome != null) return outcome
                    return Outcome(
                        false, "", 0, 0, label(accountId),
                        "превышено время ожидания (${totalTimeoutMs / 1000} с)"
                    )
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    if (!isFailoverWorthy(e) || accountId == null) {
                        return Outcome(false, "", 0, 0, label(accountId), e.message ?: e.javaClass.simpleName)
                    }
                    lastError = e
                    excluded += accountId
                }
            }
            return Outcome(
                false, "", 0, 0, "-",
                lastError?.message ?: "нет доступного аккаунта для субагента"
            )
        } finally {
            gate.release()
        }
    }

    private fun pickAccount(excluded: Set<String>, rotationEnabled: Boolean): String? {
        val active = sessions?.activeAccountId()
        return when {
            !rotationEnabled -> active
            else -> rotator.next(excluding = excluded) ?: active?.takeIf { it !in excluded }
        }
    }

    private suspend fun runOnce(
        task: String,
        context: SubAgentContext,
        accountId: String?,
        defaultTimeoutSec: Int,
        maxOutputChars: Int?,
        onProgress: ((SubAgentProgress) -> Unit)?
    ): Outcome {
        val session = chatRepo.createSession()
        val subAgentLabel = sessionAccounts.markSubAgent(session.id)
        sessionAccounts.put(session.id, accountId ?: sessions?.activeAccountId().orEmpty())
        var current = session.copy(title = subAgentLabel)
        var outgoing = context.directive + "\n\n[Запрос пользователя]\n" + task
        val guard = AgentLoopGuard(maxDuplicateSteps = MAX_DUPLICATE_STREAK)
        var steps = 0
        var toolCalls = 0
        val resultCap = (maxOutputChars ?: TokenEconomy.DEFAULT_MAX_TOOL_OUTPUT_CHARS).coerceAtLeast(MIN_RESULT_CHARS)

        while (true) {
            steps++
            onProgress?.invoke(SubAgentProgress(step = steps, tool = null, title = "$subAgentLabel · шаг $steps"))
            var raw = ""
            var responseId: Int? = null
            chatRepo.sendReduced(
                session = current,
                prompt = outgoing,
                thinkingEnabled = context.thinkingEnabled,
                searchEnabled = context.searchEnabled
            ) { event, snapshot ->
                if (event is DeepSeekChatEvent.Ready) {
                    responseId = event.responseMessageId ?: responseId
                }
                if (event is DeepSeekChatEvent.Delta || event is DeepSeekChatEvent.Finished) {
                    raw = snapshot.responseText
                }
            }
            responseId?.let { current = current.copy(currentMessageId = it) }

            val calls = DeepSeekToolParser.extractToolCalls(raw, context.allowedTools)
                .distinctBy { it.tool + "\u0000" + it.args.toString() }
            val answer = DeepSeekToolParser.stripMarkup(raw, isStreaming = false).trim()
            if (calls.isEmpty()) {
                if (answer.isBlank()) return Outcome(false, "", steps, toolCalls, label(accountId), "пустой ответ")
                return Outcome(true, clamp(answer, resultCap), steps, toolCalls, label(accountId))
            }

            toolCalls += calls.size
            onProgress?.invoke(
                SubAgentProgress(
                    step = steps,
                    tool = calls.firstOrNull()?.tool,
                    title = calls.firstOrNull()?.let { toolExecutor.describeTool(it.tool, it.args) } ?: ""
                )
            )
            val outputs = calls.map { call ->
                toolExecutor.execute(
                    tool = call.tool,
                    args = call.args,
                    defaultTimeoutSec = defaultTimeoutSec,
                    maxOutputChars = maxOutputChars,
                    thinkingEnabled = context.thinkingEnabled
                ).outputForModel
            }
            if (guard.record(outputs)) {
                val note = "субагент остановлен: одинаковые вызовы инструментов повторяются без результата"
                return Outcome(true, clamp(answer.ifBlank { note }, resultCap), steps, toolCalls, label(accountId), note)
            }
            outgoing = "[TOOL OUTPUT]\n${outputs.joinToString("\n\n")}\n\n" +
                "[Next tool call: ONLY ```json:tool, never <invoke>/XML/DSML]. Finish with the final result without a tool."
        }
    }

    private fun label(accountId: String?): String {
        val id = accountId ?: return "-"
        val session = sessions?.accounts()?.firstOrNull { it.userId == id }
        return session?.email ?: session?.mobileNumber ?: id
    }

    private fun isFailoverWorthy(e: Exception): Boolean =
        ServerLimitErrorParser.parseException(e) != null ||
            (e is HttpStatusException && e.statusCode in FAILOVER_STATUS)

    private fun clamp(text: String, cap: Int): String =
        if (text.length <= cap) text else text.take(cap) + "\n…[обрезано ${text.length - cap} симв.]"

    companion object {
        const val MAX_PARALLEL = 8
        const val MAX_DUPLICATE_STREAK = 4
        const val MIN_RESULT_CHARS = 2_000
        const val DEFAULT_TOTAL_TIMEOUT_MS = 20 * 60_000L
        val FAILOVER_STATUS = setOf(401, 403, 429)
    }
}
