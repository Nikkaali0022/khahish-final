package com.khahish.app.crypto

import android.content.Context
import android.content.SharedPreferences
import android.util.Base64
import com.khahish.app.KhahishKeyVault
import org.json.JSONArray
import org.json.JSONObject
import java.security.MessageDigest

/**
 * Keystore-encrypted local cache for successfully decrypted incoming and
 * locally-authored E2EE messages. Plaintext is never written to Firestore.
 * Incoming records are staged atomically with the receive ratchet; sender-side
 * copies can be rebuilt from the encrypted durable outbox after process death.
 */
class E2eeIncomingMessageStore(
    context: Context,
    private val preferenceFile: String = "khahish_olm_account_state"
) {
    data class IncomingMessage(
        val messageId: String,
        val chatId: String,
        val senderUid: String,
        val senderDeviceId: String,
        val sessionId: String,
        val ciphertextSha256: String,
        val plaintext: String,
        val receivedAtMillis: Long
    )

    private val appContext = context.applicationContext
    private val vault = KhahishKeyVault(appContext)
    private val preferences = appContext.getSharedPreferences(preferenceFile, Context.MODE_PRIVATE)

    @Synchronized
    fun get(accountScope: String, messageId: String): IncomingMessage? {
        validateScope(accountScope)
        validateMessageId(messageId)
        if (messageId !in readIds(accountScope)) return null
        val encoded = preferences.getString(recordKey(accountScope, messageId), null)
            ?: throw IllegalStateException("Incoming-message index references a missing record")
        val outer = JSONObject(encoded)
        val blob = KhahishKeyVault.EncryptedBlob(
            outer.getInt("v"),
            Base64.decode(outer.getString("iv"), Base64.NO_WRAP),
            Base64.decode(outer.getString("ct"), Base64.NO_WRAP)
        )
        val payload = JSONObject(String(
            vault.decrypt(keyAlias(accountScope), blob, associatedData(accountScope, messageId)),
            Charsets.UTF_8
        ))
        check(payload.getInt("schema") == SCHEMA) { "Unsupported incoming-message schema" }
        val message = IncomingMessage(
            messageId = payload.getString("messageId"),
            chatId = payload.getString("chatId"),
            senderUid = payload.getString("senderUid"),
            senderDeviceId = payload.getString("senderDeviceId"),
            sessionId = payload.getString("sessionId"),
            ciphertextSha256 = payload.getString("ciphertextSha256"),
            plaintext = payload.getString("plaintext"),
            receivedAtMillis = payload.getLong("receivedAtMillis")
        )
        check(message.messageId == messageId) { "Incoming-message identity mismatch" }
        validateMessage(message)
        return message
    }

    /** Persist an encrypted local plaintext copy for a successfully sent or received E2EE message. */
    @Synchronized
    fun store(accountScope: String, message: IncomingMessage): Boolean {
        validateScope(accountScope)
        validateMessage(message)
        val editor = preferences.edit()
        if (!stageStore(editor, accountScope, message)) return false
        check(editor.commit()) { "Could not persist encrypted local message copy" }
        return true
    }

    /** Stages an encrypted local plaintext record in a caller-owned atomic editor. */
    @Synchronized
    internal fun stageStore(
        editor: SharedPreferences.Editor,
        accountScope: String,
        message: IncomingMessage
    ): Boolean {
        validateScope(accountScope)
        validateMessage(message)
        val ids = readIds(accountScope)
        if (message.messageId in ids) return false
        val payload = JSONObject()
            .put("schema", SCHEMA)
            .put("messageId", message.messageId)
            .put("chatId", message.chatId)
            .put("senderUid", message.senderUid)
            .put("senderDeviceId", message.senderDeviceId)
            .put("sessionId", message.sessionId)
            .put("ciphertextSha256", message.ciphertextSha256)
            .put("plaintext", message.plaintext)
            .put("receivedAtMillis", message.receivedAtMillis)
            .toString().toByteArray(Charsets.UTF_8)
        val blob = vault.encrypt(keyAlias(accountScope), payload, associatedData(accountScope, message.messageId))
        val encoded = JSONObject()
            .put("v", blob.version)
            .put("iv", Base64.encodeToString(blob.iv, Base64.NO_WRAP))
            .put("ct", Base64.encodeToString(blob.ciphertext, Base64.NO_WRAP))
            .toString()
        editor.putString(recordKey(accountScope, message.messageId), encoded)
            .putString(indexKey(accountScope), JSONArray((ids + message.messageId).sorted()).toString())
        return true
    }

    @Synchronized
    fun list(accountScope: String): List<IncomingMessage> {
        validateScope(accountScope)
        return readIds(accountScope).mapNotNull { get(accountScope, it) }
            .sortedBy { it.receivedAtMillis }
    }

    @Synchronized
    fun remove(accountScope: String, messageId: String): Boolean {
        validateScope(accountScope)
        validateMessageId(messageId)
        val ids = readIds(accountScope)
        if (messageId !in ids) return false
        check(preferences.edit()
            .remove(recordKey(accountScope, messageId))
            .putString(indexKey(accountScope), JSONArray(ids.filterNot { it == messageId }).toString())
            .commit()) { "Could not remove local encrypted message copy" }
        return true
    }

    @Synchronized
    fun deleteAccountInbox(accountScope: String) {
        validateScope(accountScope)
        val editor = preferences.edit().remove(indexKey(accountScope))
        readIds(accountScope).forEach { editor.remove(recordKey(accountScope, it)) }
        check(editor.commit()) { "Could not clear encrypted incoming-message inbox" }
        vault.deleteKey(keyAlias(accountScope))
    }

    private fun validateMessage(message: IncomingMessage) {
        validateMessageId(message.messageId)
        require(message.chatId.isNotBlank() && message.chatId.length <= 256)
        require(message.senderUid.isNotBlank() && message.senderUid.length <= 128)
        require(message.senderDeviceId.matches(DEVICE_ID_PATTERN))
        require(message.sessionId.isNotBlank() && message.sessionId.length <= 256)
        require(message.ciphertextSha256.matches(Regex("^[a-f0-9]{64}$")))
        require(message.plaintext.isNotEmpty() && message.plaintext.toByteArray(Charsets.UTF_8).size <= 64 * 1024)
        require(message.receivedAtMillis >= 0)
    }

    private fun readIds(scope: String): Set<String> {
        val raw = preferences.getString(indexKey(scope), null) ?: return emptySet()
        val array = JSONArray(raw)
        return (0 until array.length()).map { array.getString(it) }.onEach(::validateMessageId).toSet()
    }

    private fun validateScope(scope: String) {
        require(scope.isNotBlank() && scope.length <= 256)
    }

    private fun validateMessageId(id: String) {
        require(id.matches(Regex("^[A-Za-z0-9_-]{8,128}$")))
    }

    private fun digest(value: String): String = MessageDigest.getInstance("SHA-256")
        .digest(value.toByteArray(Charsets.UTF_8))
        .joinToString("") { "%02x".format(it) }

    private fun indexKey(scope: String) = "inbox_index_" + digest(scope)
    private fun recordKey(scope: String, id: String) = "inbox_record_" + digest("$scope:$id")
    private fun keyAlias(scope: String) = "e2ee.inbox." + digest(scope).take(40)
    private fun associatedData(scope: String, id: String) =
        ("khahish:e2ee-inbox:$SCHEMA:" + digest(scope) + ":" + digest(id)).toByteArray(Charsets.UTF_8)

    private companion object {
        const val SCHEMA = 1
        val DEVICE_ID_PATTERN = Regex("^[A-Za-z0-9_-]{8,80}$")
    }
}
