package com.example.deepseekclient.data

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import okhttp3.CookieJar
import org.json.JSONObject
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

interface ClearableCookieJar : CookieJar {
    fun clear()
}

data class DeepSeekAuthSession(
    val token: String?,
    val userId: String,
    val email: String?,
    val mobileNumber: String?,
    val mfaTicket: String?
) {
    val isAuthenticated: Boolean get() = !token.isNullOrBlank() && mfaTicket.isNullOrBlank()
}

/**
 * Session storage with multi-account support.
 *
 * The classic single-account contract (`save` / `read` / `bearerToken` / `clear`) always operates on the
 * *active* account. The extended members list every stored account, switch the active one and resolve a
 * bearer token for an arbitrary account so that parallel requests can run under different accounts.
 */
interface DeepSeekAuthSessionStore {
    /** Upserts the account identified by `session.userId`; the active account is kept unless none exists yet. */
    fun save(session: DeepSeekAuthSession)
    fun read(): DeepSeekAuthSession?
    fun bearerToken(): String? = read()?.takeIf { it.isAuthenticated }?.token
    /** Signs out the active account; the next stored account (if any) becomes active. */
    fun clear()

    /** All stored accounts in insertion order. */
    fun accounts(): List<DeepSeekAuthSession> = listOfNotNull(read())
    fun activeAccountId(): String? = read()?.userId
    /** Bearer token for a specific account; `null`/blank resolves the active account. */
    fun bearerTokenFor(accountId: String?): String? =
        if (accountId.isNullOrBlank()) {
            bearerToken()
        } else {
            accounts().firstOrNull { it.userId == accountId }?.takeIf { it.isAuthenticated }?.token
        }
    /** Upserts the account and makes it active when [activate] is true. */
    fun saveAccount(session: DeepSeekAuthSession, activate: Boolean) {
        save(session)
        if (activate) selectAccount(session.userId)
    }
    /** Makes a stored account active. Returns false when it is not stored. */
    fun selectAccount(userId: String): Boolean = false
    /** Removes a stored account (signing it out). Returns false when it is not stored. */
    fun removeAccount(userId: String): Boolean {
        if (activeAccountId() != userId) return false
        clear()
        return true
    }
}

/** AES-256-GCM encrypted SharedPreferences payload; key material remains in Android Keystore. */
class EncryptedAuthSessionStore(context: Context) : DeepSeekAuthSessionStore {
    private val prefs = context.applicationContext.getSharedPreferences("deepseek_auth_session", Context.MODE_PRIVATE)
    private val alias = "deepseek.mobile.auth.session.v1"
    private val lock = Any()

    override fun save(session: DeepSeekAuthSession) = saveAccount(session, activate = false)

    override fun saveAccount(session: DeepSeekAuthSession, activate: Boolean) {
        require(session.userId.isNotBlank()) { "Account id is blank" }
        synchronized(lock) {
            migrateLegacyBlobLocked()
            writeSessionLocked(session)
            val ids = readIdsLocked().toMutableSet()
            ids += session.userId
            prefs.edit().putString(KEY_IDS, ids.joinToString("\n")).commit()
            val current = prefs.getString(KEY_ACTIVE, null)
            val nextActive = when {
                activate -> session.userId
                current.isNullOrBlank() -> session.userId
                !readIdsLocked().contains(current) -> session.userId
                else -> current
            }
            check(prefs.edit().putString(KEY_ACTIVE, nextActive).commit())
        }
    }

    override fun read(): DeepSeekAuthSession? = synchronized(lock) {
        migrateLegacyBlobLocked()
        val active = prefs.getString(KEY_ACTIVE, null)?.takeIf { it.isNotBlank() } ?: return null
        readSessionLocked(active)
    }

    override fun accounts(): List<DeepSeekAuthSession> = synchronized(lock) {
        migrateLegacyBlobLocked()
        readIdsLocked().mapNotNull { readSessionLocked(it) }
    }

    override fun activeAccountId(): String? = synchronized(lock) {
        migrateLegacyBlobLocked()
        prefs.getString(KEY_ACTIVE, null)?.takeIf { it.isNotBlank() && readIdsLocked().contains(it) }
    }

    override fun selectAccount(userId: String): Boolean = synchronized(lock) {
        migrateLegacyBlobLocked()
        if (!readIdsLocked().contains(userId)) return false
        prefs.edit().putString(KEY_ACTIVE, userId).commit()
        true
    }

    override fun removeAccount(userId: String): Boolean = synchronized(lock) {
        migrateLegacyBlobLocked()
        val ids = readIdsLocked()
        if (!ids.contains(userId)) return false
        val remaining = ids.filter { it != userId }
        val wasActive = prefs.getString(KEY_ACTIVE, null) == userId
        val editor = prefs.edit().remove(accountKey(userId)).putString(KEY_IDS, remaining.joinToString("\n"))
        if (wasActive) {
            if (remaining.isEmpty()) editor.remove(KEY_ACTIVE) else editor.putString(KEY_ACTIVE, remaining.first())
        }
        editor.commit()
        true
    }

    override fun clear() {
        synchronized(lock) {
            migrateLegacyBlobLocked()
            val active = prefs.getString(KEY_ACTIVE, null)?.takeIf { it.isNotBlank() }
            if (active != null && removeAccountLocked(active)) return
            // No multi-account state: fall back to wiping the legacy single-account blob.
            prefs.edit().remove(KEY_LEGACY_BLOB).commit()
        }
    }

    private fun removeAccountLocked(userId: String): Boolean {
        val ids = readIdsLocked()
        if (!ids.contains(userId)) return false
        val remaining = ids.filter { it != userId }
        val editor = prefs.edit().remove(accountKey(userId)).putString(KEY_IDS, remaining.joinToString("\n"))
        if (remaining.isEmpty()) editor.remove(KEY_ACTIVE) else editor.putString(KEY_ACTIVE, remaining.first())
        editor.commit()
        return true
    }

    /** Moves the pre-multi-account `blob` into the per-account layout exactly once. */
    private fun migrateLegacyBlobLocked() {
        if (prefs.contains(KEY_IDS)) {
            if (!prefs.contains(KEY_LEGACY_BLOB)) return
            // Both layouts present: the legacy blob is stale once ids exist.
            prefs.edit().remove(KEY_LEGACY_BLOB).commit()
            return
        }
        val legacy = prefs.getString(KEY_LEGACY_BLOB, null) ?: return
        val session = runCatching { decryptSession(legacy) }.getOrNull()
        val editor = prefs.edit().remove(KEY_LEGACY_BLOB)
        if (session != null) {
            writeSessionLocked(session)
            editor.putString(KEY_IDS, session.userId).putString(KEY_ACTIVE, session.userId)
        }
        editor.commit()
    }

    private fun readIdsLocked(): List<String> =
        prefs.getString(KEY_IDS, null).orEmpty().split('\n').map { it.trim() }.filter { it.isNotBlank() }

    private fun accountKey(userId: String): String = KEY_ACCOUNT_PREFIX + userId

    private fun writeSessionLocked(session: DeepSeekAuthSession) {
        val json = JSONObject().apply {
            put("token", session.token ?: JSONObject.NULL)
            put("user_id", session.userId)
            put("email", session.email ?: JSONObject.NULL)
            put("mobile_number", session.mobileNumber ?: JSONObject.NULL)
            put("mfa_ticket", session.mfaTicket ?: JSONObject.NULL)
        }.toString().toByteArray(Charsets.UTF_8)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, secretKey())
        val encrypted = cipher.iv + cipher.doFinal(json)
        check(prefs.edit().putString(accountKey(session.userId), Base64.encodeToString(encrypted, Base64.NO_WRAP)).commit())
    }

    private fun readSessionLocked(userId: String): DeepSeekAuthSession? {
        val blob = prefs.getString(accountKey(userId), null) ?: return null
        val session = runCatching { decryptSession(blob) }.getOrNull()
        if (session == null) prefs.edit().remove(accountKey(userId)).commit()
        return session
    }

    private fun decryptSession(blob: String): DeepSeekAuthSession {
        val encrypted = Base64.decode(blob, Base64.NO_WRAP)
        require(encrypted.size > 12)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, secretKey(), GCMParameterSpec(128, encrypted.copyOfRange(0, 12)))
        val json = JSONObject(String(cipher.doFinal(encrypted.copyOfRange(12, encrypted.size)), Charsets.UTF_8))
        return DeepSeekAuthSession(
            token = json.optString("token").takeUnless { it.isBlank() || it == "null" },
            userId = json.getString("user_id"),
            email = json.optString("email").takeUnless { it.isBlank() || it == "null" },
            mobileNumber = json.optString("mobile_number").takeUnless { it.isBlank() || it == "null" },
            mfaTicket = json.optString("mfa_ticket").takeUnless { it.isBlank() || it == "null" }
        )
    }

    private fun secretKey(): SecretKey {
        val keyStore = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        try {
            (keyStore.getKey(alias, null) as? SecretKey)?.let { return it }
        } catch (_: Exception) {
            keyStore.deleteEntry(alias)
        }
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        generator.init(
            KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build()
        )
        return generator.generateKey()
    }

    private companion object {
        const val KEY_LEGACY_BLOB = "blob"
        const val KEY_IDS = "account_ids"
        const val KEY_ACTIVE = "active_user_id"
        const val KEY_ACCOUNT_PREFIX = "acct_"
    }
}

data class DeepSeekLoginPayload(
    val token: String,
    val userId: String,
    val email: String?,
    val mobileNumber: String?,
    val mfaTicket: String?
)

/** Parses login, user info, and MFA challenge payloads from server JSON responses. */
sealed interface DeepSeekParsedLogin {
    data class Authenticated(val payload: DeepSeekLoginPayload) : DeepSeekParsedLogin
    data class MfaChallenge(val mfaSessionId: String, val mfaChallenge: String?) : DeepSeekParsedLogin
    data class BizRejected(val bizCode: Int, val message: String?) : DeepSeekParsedLogin
}

object DeepSeekAuthResponseParser {
    fun parseLoginStep(responseBody: String): DeepSeekParsedLogin {
        val root = JSONObject(responseBody)
        val envelope = root.optJSONObject("data") ?: root
        val bizCode = if (envelope.has("biz_code") && !envelope.isNull("biz_code")) envelope.optInt("biz_code", 0) else 0
        val bizData = envelope.optJSONObject("biz_data") ?: envelope
        if (bizCode == 13 || bizCode == 14) {
            val mfaSessionId = bizData.optString("mfa_session_id").takeIf { it.isNotBlank() && it != "null" }
                ?: throw IllegalArgumentException("MFA response missing mfa_session_id")
            val challenge = bizData.optString("mfa_challenge").takeUnless { it.isBlank() || it == "null" }
            return DeepSeekParsedLogin.MfaChallenge(mfaSessionId, challenge)
        }
        if (bizCode != 0) {
            val msg = envelope.optString("biz_msg").takeUnless { it.isBlank() || it == "null" }
                ?: root.optString("msg").takeUnless { it.isBlank() || it == "null" }
            return DeepSeekParsedLogin.BizRejected(bizCode, msg)
        }
        return DeepSeekParsedLogin.Authenticated(parseLogin(responseBody))
    }

    fun parseLogin(responseBody: String): DeepSeekLoginPayload {
        val root = JSONObject(responseBody)
        val envelope = root.optJSONObject("data") ?: root
        val bizData = envelope.optJSONObject("biz_data") ?: envelope
        val user = bizData.optJSONObject("user") ?: envelope.optJSONObject("user")
            ?: throw IllegalArgumentException("Login response does not contain a user")
        val token = user.optString("token").takeIf { it.isNotBlank() && it != "null" }
            ?: throw IllegalArgumentException("Login response does not contain a session token")
        val userId = user.optString("id").takeIf { it.isNotBlank() && it != "null" }
            ?: throw IllegalArgumentException("Login response does not contain a user ID")
        return DeepSeekLoginPayload(
            token = token,
            userId = userId,
            email = user.optString("email").takeUnless { it.isBlank() || it == "null" },
            mobileNumber = user.optString("mobile_number").takeUnless { it.isBlank() || it == "null" },
            mfaTicket = bizData.optString("mfa_ticket").takeUnless { it.isBlank() || it == "null" }
        )
    }
}
