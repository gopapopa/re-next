package com.example.deepseekclient.data

import android.content.Context
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicInteger

/**
 * Coroutine-context element that selects the stored account every DeepSeek request in this scope belongs to.
 * Requests issued without an explicit account tag fall back to this value, then to the active account.
 */
class AccountScope(val accountId: String?) : AbstractCoroutineContextElement(AccountScope) {
    companion object Key : CoroutineContext.Key<AccountScope>
}

/** Runs [block] with every DeepSeek request routed to [accountId] (`null` = active account). */
suspend fun <T> withAccount(accountId: String?, block: suspend () -> T): T =
    withContext(AccountScope(accountId)) { block() }

/** Account id of the current coroutine scope, if any. */
suspend fun currentAccountId(): String? = kotlin.coroutines.coroutineContext[AccountScope]?.accountId

/** Round-robin cursor over all authenticated stored accounts. */
class AccountRotator(private val sessions: DeepSeekAuthSessionStore) {
    private val cursor = AtomicInteger(0)

    /** Authenticated account ids in storage order. */
    fun available(): List<String> = sessions.accounts().filter { it.isAuthenticated }.map { it.userId }

    /**
     * Next account id in round-robin order, skipping [excluding]. Returns null when the pool is empty so the
     * caller can fall back to the active account.
     */
    fun next(excluding: Collection<String> = emptyList()): String? {
        val pool = available().filter { it !in excluding }
        if (pool.isEmpty()) return null
        val raw = cursor.getAndIncrement()
        val index = ((raw % pool.size) + pool.size) % pool.size
        return pool[index]
    }
}

/** Plain (non-secret) map `chat session id -> account id` so a chat keeps running under the account that owns it. */
class SessionAccountMap(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences("deepseek_session_accounts", Context.MODE_PRIVATE)
    private val subAgentPrefs = context.applicationContext.getSharedPreferences("deepseek_subagent_sessions", Context.MODE_PRIVATE)
    private val lock = Any()

    /** Marks a server session as a subagent chat and assigns a stable label like `SUBAGENT 1`. */
    fun markSubAgent(sessionId: String): String {
        if (sessionId.isBlank()) return "SUBAGENT"
        synchronized(lock) {
            subAgentPrefs.getString(sessionId, null)?.let { return it }
            val next = (subAgentPrefs.getInt(KEY_SUBAGENT_COUNTER, 0) + 1).coerceAtLeast(1)
            val label = "SUBAGENT $next"
            val editor = subAgentPrefs.edit()
                .putInt(KEY_SUBAGENT_COUNTER, next)
                .putString(sessionId, label)
            val keys = subAgentPrefs.all.keys.filter { it != KEY_SUBAGENT_COUNTER }
            if (keys.size > MAX_ENTRIES) {
                keys.take(keys.size - MAX_ENTRIES + 1).forEach { if (it != sessionId) editor.remove(it) }
            }
            editor.apply()
            return label
        }
    }

    fun isSubAgentSession(sessionId: String): Boolean = synchronized(lock) {
        sessionId.isNotBlank() && subAgentPrefs.contains(sessionId)
    }

    fun subAgentLabel(sessionId: String): String? = synchronized(lock) {
        sessionId.takeIf { it.isNotBlank() }?.let { subAgentPrefs.getString(it, null) }
    }

    fun get(sessionId: String): String? = synchronized(lock) {
        sessionId.takeIf { it.isNotBlank() }?.let { prefs.getString(it, null) }
    }

    fun put(sessionId: String, accountId: String) {
        if (sessionId.isBlank() || accountId.isBlank()) return
        synchronized(lock) {
            val editor = prefs.edit().putString(sessionId, accountId)
            val all = prefs.all
            if (all.size > MAX_ENTRIES) {
                // Keys are session ids; drop arbitrary oldest-looking entries to keep the map bounded.
                all.keys.take(all.size - MAX_ENTRIES + 1).forEach { if (it != sessionId) editor.remove(it) }
            }
            editor.apply()
        }
    }

    fun remove(sessionId: String) {
        if (sessionId.isBlank()) return
        synchronized(lock) {
            prefs.edit().remove(sessionId).apply()
            subAgentPrefs.edit().remove(sessionId).apply()
        }
    }

    fun removeAccount(accountId: String) {
        synchronized(lock) {
            val editor = prefs.edit()
            prefs.all.forEach { (key, value) -> if (value == accountId) editor.remove(key) }
            editor.apply()
        }
    }

    fun clear() {
        synchronized(lock) { prefs.edit().clear().apply() }
    }

    private companion object {
        const val MAX_ENTRIES = 2_000
        const val KEY_SUBAGENT_COUNTER = "__subagent_counter__"
    }
}
