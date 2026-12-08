package com.khahish.app.crypto

import android.content.Context
import android.content.SharedPreferences
import android.util.Base64
import com.khahish.app.KhahishKeyVault
import org.json.JSONArray
import org.json.JSONObject
import java.security.MessageDigest

/**
 * Keystore-encrypted local queue for already-created Olm envelopes.
 *
 * Retries read and resend the exact stored ciphertext; they must never invoke
 * the Olm ratchet again for the same logical message. Live send paths commit
 * this encrypted record in the same local transaction as the advanced ratchet.
 */
class E2eePendingMessageStore(
    context: Context,
    private val preferenceFile: String = "khahish_e2ee_pending_messages"
) {
    data class PendingMessage(
        val messageId: String,
        val chatId: String,
        val createdAtMillis: Long,
        val envelopes: List<E2eeMessageEnvelope>,
        val localPlaintext: String? = null,
        val expiresAtMillis: Long? = null,
        /** Monotonic durable order assigned when the ratchet/outbox transaction is staged. */
        val queueSequence: Long = 0L
    )

    private val appContext = context.applicationContext
    private val vault = KhahishKeyVault(appContext)
    private val preferences = appContext.getSharedPreferences(preferenceFile, Context.MODE_PRIVATE)

    /** Inserts once. Reusing an ID never replaces ciphertext that may already have been sent. */
    @Synchronized
    fun enqueue(accountScope: String, message: PendingMessage): Boolean {
        validateScope(accountScope)
        validateMessage(message)
        val editor = preferences.edit()
        if (!stageEnqueue(editor, accountScope, message)) return false
        check(editor.commit()) { "Could not durably enqueue encrypted message" }
        return true
    }

    /**
     * Adds an already-encrypted message to a caller-owned SharedPreferences
     * transaction. The caller must use the same preference file and commit
     * this editor together with the corresponding updated Olm ratchet pickle.
     *
     * This method deliberately does not commit: splitting the two writes
     * would reintroduce the crash window this API is intended to close.
     */
    @Synchronized
    internal fun stageEnqueue(
        editor: SharedPreferences.Editor,
        accountScope: String,
        message: PendingMessage
    ): Boolean {
        validateScope(accountScope)
        validateMessage(message)
        val ids = readIds(accountScope)
        if (message.messageId in ids) return false
        val sequenceKey = sequenceKey(accountScope)
        val storedSequence = preferences.getLong(sequenceKey, -1L)
        val nextSequence = if (storedSequence >= 0L) storedSequence else {
            ids.mapNotNull { get(accountScope, it)?.queueSequence }.maxOrNull()?.let { it + 1L } ?: 0L
        }
        check(nextSequence < Long.MAX_VALUE) { "Encrypted outbox sequence exhausted" }

        val payload = JSONObject()
            .put("schema", SCHEMA)
            .put("messageId", message.messageId)
            .put("chatId", message.chatId)
            .put("createdAtMillis", message.createdAtMillis)
            .put("localPlaintext", message.localPlaintext ?: JSONObject.NULL)
            .put("expiresAtMillis", message.expiresAtMillis ?: JSONObject.NULL)
            .put("queueSequence", nextSequence)
            .put("envelopes", JSONArray().apply {
                message.envelopes.forEach { envelope ->
                    put(JSONObject()
                        .put("senderDeviceId", envelope.senderDeviceId)
                        .put("recipientDeviceId", envelope.recipientDeviceId)
                        .put("sessionId", envelope.sessionId)
                        .put("olmMessageJson", envelope.olmMessageJson))
                }
            })
            .toString()
            .toByteArray(Charsets.UTF_8)

        val aad = associatedData(accountScope, message.messageId)
        val blob = vault.encrypt(keyAlias(accountScope), payload, aad)
        val encoded = JSONObject()
            .put("v", blob.version)
            .put("iv", Base64.encodeToString(blob.iv, Base64.NO_WRAP))
            .put("ct", Base64.encodeToString(blob.ciphertext, Base64.NO_WRAP))
            .toString()

        val updatedIds = (ids + message.messageId).sorted()
        editor.putString(recordKey(accountScope, message.messageId), encoded)
            .putString(indexKey(accountScope), JSONArray(updatedIds).toString())
            .putLong(sequenceKey, nextSequence + 1L)
        return true
    }

    /** Returns the exact persisted ciphertext envelope for safe retry. */
    @Synchronized
    fun get(accountScope: String, messageId: String): PendingMessage? {
        validateScope(accountScope)
        validateMessageId(messageId)
        if (messageId !in readIds(accountScope)) return null
        val encoded = preferences.getString(recordKey(accountScope, messageId), null)
            ?: throw IllegalStateException("Pending-message index references a missing record")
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
        check(payload.getInt("schema") == SCHEMA) { "Unsupported pending-message schema" }
        val envelopesJson = payload.getJSONArray("envelopes")
        val envelopes = (0 until envelopesJson.length()).map { index ->
            val item = envelopesJson.getJSONObject(index)
            E2eeMessageEnvelope(
                senderDeviceId = item.getString("senderDeviceId"),
                recipientDeviceId = item.getString("recipientDeviceId"),
                sessionId = item.getString("sessionId"),
                olmMessageJson = item.getString("olmMessageJson")
            )
        }
        val result = PendingMessage(
            messageId = payload.getString("messageId"),
            chatId = payload.getString("chatId"),
            createdAtMillis = payload.getLong("createdAtMillis"),
            envelopes = envelopes,
            localPlaintext = if (payload.isNull("localPlaintext")) null else payload.getString("localPlaintext"),
            expiresAtMillis = if (payload.isNull("expiresAtMillis")) null else payload.getLong("expiresAtMillis"),
            // Old records predate explicit ordering; preserve their timestamp as a stable migration key.
            queueSequence = payload.optLong("queueSequence", payload.getLong("createdAtMillis"))
        )
        check(result.messageId == messageId) { "Pending-message identity mismatch" }
        validateMessage(result)
        return result
    }

    @Synchronized
    fun list(accountScope: String): List<PendingMessage> {
        validateScope(accountScope)
        return readIds(accountScope).mapNotNull { get(accountScope, it) }
            .sortedWith(compareBy<PendingMessage> { it.queueSequence }
                .thenBy { it.createdAtMillis }
                .thenBy { it.messageId })
    }

    /** Remove only after the server has acknowledged the exact queued message. */
    @Synchronized
    fun remove(accountScope: String, messageId: String): Boolean {
        validateScope(accountScope)
        validateMessageId(messageId)
        val ids = readIds(accountScope)
        if (messageId !in ids) return false
        check(preferences.edit()
            .remove(recordKey(accountScope, messageId))
            .putString(indexKey(accountScope), JSONArray(ids.filterNot { it == messageId }).toString())
            .commit()) { "Could not remove acknowledged encrypted message" }
        return true
    }

    @Synchronized
    fun deleteAccountQueue(accountScope: String) {
        validateScope(accountScope)
        val editor = preferences.edit().remove(indexKey(accountScope)).remove(sequenceKey(accountScope))
        readIds(accountScope).forEach { editor.remove(recordKey(accountScope, it)) }
        check(editor.commit()) { "Could not clear encrypted pending-message queue" }
        vault.deleteKey(keyAlias(accountScope))
    }

    private fun validateMessage(message: PendingMessage) {
        validateMessageId(message.messageId)
        require(message.chatId.isNotBlank() && message.chatId.length <= 256) { "Invalid chat ID" }
        require(message.createdAtMillis >= 0) { "Invalid pending-message timestamp" }
        require(message.envelopes.isNotEmpty() && message.envelopes.size <= 100) {
            "Pending message must contain 1..100 encrypted device envelopes"
        }
        require(message.localPlaintext == null ||
            (message.localPlaintext.isNotEmpty() &&
                message.localPlaintext.toByteArray(Charsets.UTF_8).size <= 64 * 1024)) {
            "Invalid local-only plaintext cache size"
        }
        require(message.expiresAtMillis == null || message.expiresAtMillis > message.createdAtMillis) {
            "Encrypted message expiry must be later than its creation time"
        }
        require(message.envelopes.map { it.recipientDeviceId }.distinct().size == message.envelopes.size) {
            "Pending message contains duplicate recipient devices"
        }
        require(message.envelopes.map { it.senderDeviceId }.distinct().size == 1) {
            "Pending message envelopes must share one sender device"
        }
    }

    private fun readIds(scope: String): Set<String> {
        val raw = preferences.getString(indexKey(scope), null) ?: return emptySet()
        val array = JSONArray(raw)
        return (0 until array.length()).map { array.getString(it) }.onEach(::validateMessageId).toSet()
    }

    private fun validateScope(scope: String) {
        require(scope.isNotBlank() && scope.length <= 256) { "Invalid local account scope" }
    }

    private fun validateMessageId(id: String) {
        require(id.matches(Regex("^[A-Za-z0-9_-]{8,128}$"))) { "Invalid pending-message ID" }
    }

    private fun digest(value: String): String = MessageDigest.getInstance("SHA-256")
        .digest(value.toByteArray(Charsets.UTF_8))
        .joinToString("") { "%02x".format(it) }

    private fun indexKey(scope: String) = "outbox_index_" + digest(scope)
    private fun sequenceKey(scope: String) = "outbox_next_sequence_" + digest(scope)
    private fun recordKey(scope: String, id: String) = "outbox_record_" + digest("$scope:$id")
    private fun keyAlias(scope: String) = "e2ee.outbox." + digest(scope).take(40)
    private fun associatedData(scope: String, id: String) =
        ("khahish:e2ee-outbox:$SCHEMA:" + digest(scope) + ":" + digest(id)).toByteArray(Charsets.UTF_8)

    private companion object {
        const val SCHEMA = 1
    }
}
