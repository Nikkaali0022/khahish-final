package com.khahish.app.crypto

import com.khahish.app.KhahishPushClient
import java.security.MessageDigest
import com.google.android.gms.tasks.Task
import com.google.android.gms.tasks.Tasks
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.firestore.DocumentReference
import com.google.firebase.firestore.FirebaseFirestore

/**
 * Idempotent Firestore uploader for the exact ciphertext already persisted in
 * the local Olm outbox. It never invokes encryption or advances a ratchet.
 *
 * All per-device message documents and the generic chat preview are committed
 * in one Firestore transaction. The local outbox record is removed only after
 * the transaction is acknowledged by the server.
 */
class E2eePendingMessageUploader(
    private val outbox: E2eePendingMessageStore,
    private val auth: FirebaseAuth = FirebaseAuth.getInstance(),
    private val firestore: FirebaseFirestore = FirebaseFirestore.getInstance(),
    private val localMessageStore: E2eeIncomingMessageStore? = null
) {
    data class UploadSummary(val acknowledgedMessages: Int)

    /**
     * Uploads queued messages in creation order. A failed item stops the pass;
     * it remains in the encrypted outbox and can be retried without re-encryption.
     */
    fun uploadPending(accountScope: String): Task<UploadSummary> {
        val uid = auth.currentUser?.uid
            ?: throw IllegalStateException("Sign in before uploading encrypted messages")
        require(accountScope == uid) { "Outbox scope does not match signed-in account" }

        var chain: Task<Int> = Tasks.forResult(0)
        outbox.list(accountScope).forEach { pending ->
            chain = chain.continueWithTask { previous ->
                val completedCount = previous.getResult(Exception::class.java) ?: 0
                uploadMessage(accountScope, pending.messageId).continueWith { uploaded ->
                    uploaded.getResult(Exception::class.java)
                    completedCount + 1
                }
            }
        }
        return chain.continueWith { completed ->
            UploadSummary(completed.getResult(Exception::class.java) ?: 0)
        }
    }

    /** Uploads one exact queued record; useful for a just-composed message. */
    fun uploadMessage(accountScope: String, messageId: String): Task<Void> {
        val uid = auth.currentUser?.uid
            ?: throw IllegalStateException("Sign in before uploading encrypted messages")
        require(accountScope == uid) { "Outbox scope does not match signed-in account" }
        val pending = outbox.get(accountScope, messageId)
            ?: throw IllegalArgumentException("Encrypted message is not present in the durable outbox")
        val oldestPending = outbox.list(accountScope).firstOrNull()
        check(oldestPending?.messageId == messageId) {
            "Encrypted outbox uploads must follow the durable ratchet sequence; drain earlier messages first"
        }
        persistLocalSentCopies(accountScope, pending)
        return uploadOne(uid, pending).continueWith { uploaded ->
            uploaded.getResult(Exception::class.java)
            // The push worker sends a generic notification body and never reads
            // plaintext from this ciphertext-only message document.
            // Dispatch each device's exact message document, not only the first envelope.
            notificationDocumentIds(messageId, pending.envelopes).forEach { documentId ->
                KhahishPushClient.notifyMessage(pending.chatId, documentId)
            }
            val removed = outbox.remove(accountScope, messageId)
            check(removed || outbox.get(accountScope, messageId) == null) {
                "Server acknowledged the encrypted message but its local queue record could not be removed"
            }
            null
        }
    }

    /**
     * Rebuild sender-side local message history from the encrypted outbox after
     * process death. The local plaintext remains encrypted by Android Keystore
     * and is never added to the Firestore document.
     */
    private fun persistLocalSentCopies(
        accountScope: String,
        pending: E2eePendingMessageStore.PendingMessage
    ) {
        val plaintext = pending.localPlaintext ?: return
        val store = localMessageStore
            ?: throw IllegalStateException("Local encrypted message cache is unavailable")
        pending.envelopes.forEach { envelope ->
            val documentId = "${pending.messageId}_${envelope.recipientDeviceId}"
            val ciphertextHash = MessageDigest.getInstance("SHA-256")
                .digest(envelope.olmMessageJson.toByteArray(Charsets.UTF_8))
                .joinToString("") { "%02x".format(it) }
            val existing = store.get(accountScope, documentId)
            if (existing != null) {
                check(existing.chatId == pending.chatId &&
                    existing.senderUid == accountScope &&
                    existing.senderDeviceId == envelope.senderDeviceId &&
                    existing.sessionId == envelope.sessionId &&
                    existing.ciphertextSha256 == ciphertextHash &&
                    existing.plaintext == plaintext) {
                    "Local sent-message cache conflicts with the durable ciphertext"
                }
            } else {
                store.store(
                    accountScope,
                    E2eeIncomingMessageStore.IncomingMessage(
                        messageId = documentId,
                        chatId = pending.chatId,
                        senderUid = accountScope,
                        senderDeviceId = envelope.senderDeviceId,
                        sessionId = envelope.sessionId,
                        ciphertextSha256 = ciphertextHash,
                        plaintext = plaintext,
                        receivedAtMillis = pending.createdAtMillis
                    )
                )
                val saved = store.get(accountScope, documentId)
                check(saved != null && saved.ciphertextSha256 == ciphertextHash &&
                    saved.plaintext == plaintext && saved.chatId == pending.chatId) {
                    "Could not verify persisted local sent-message cache"
                }
            }
        }
    }

    internal fun notificationDocumentIds(
        messageId: String,
        envelopes: List<E2eeMessageEnvelope>
    ): List<String> {
        require(messageId.matches(Regex("^[A-Za-z0-9_-]{8,128}$")))
        require(envelopes.isNotEmpty())
        require(envelopes.map { it.recipientDeviceId }.distinct().size == envelopes.size)
        return envelopes.map { "${messageId}_${it.recipientDeviceId}" }
    }
    private fun uploadOne(
        senderUid: String,
        pending: E2eePendingMessageStore.PendingMessage
    ): Task<Void> {
        val chatRef = firestore.collection("chats").document(pending.chatId)
        val senderDeviceId = pending.envelopes.first().senderDeviceId
        val senderDeviceRef = firestore.collection("users").document(senderUid)
            .collection("e2eeDevices").document(senderDeviceId)

        val messageRefs = pending.envelopes.map { envelope ->
            val documentId = "${pending.messageId}_${envelope.recipientDeviceId}"
            chatRef.collection("messages").document(documentId)
        }
        return firestore.runTransaction { transaction ->
            val chat = transaction.get(chatRef)
            check(chat.exists()) { "Encrypted message chat no longer exists" }
            val members = (chat.get("members") as? List<*>)?.filterIsInstance<String>()
                ?: throw IllegalStateException("Chat membership is missing")
            check(members.size == 2 && senderUid in members) {
                "Olm v1 outgoing messages require a one-to-one chat membership"
            }
            val recipientUid = members.single { it != senderUid }
            val senderDevice = transaction.get(senderDeviceRef)
            check(senderDevice.exists()
                && senderDevice.getString("deviceId") == senderDeviceId
                && senderDevice.getString("protocol") == E2eeDeviceDirectory.PROTOCOL) {
                "Sender device is not published in the authenticated E2EE directory"
            }

            // Resolve the recipient's published device records before any write.
            val resolvedRecipientRefs: List<DocumentReference> = pending.envelopes.map { envelope ->
                firestore.collection("users").document(recipientUid)
                    .collection("e2eeDevices").document(envelope.recipientDeviceId)
            }
            val recipientSnapshots = resolvedRecipientRefs.map { ref -> transaction.get(ref) }
            recipientSnapshots.forEachIndexed { index, snapshot ->
                val expectedId = pending.envelopes[index].recipientDeviceId
                check(snapshot.exists()
                    && snapshot.getString("deviceId") == expectedId
                    && snapshot.getString("protocol") == E2eeDeviceDirectory.PROTOCOL) {
                    "Recipient device $expectedId is not currently published"
                }
            }

            val existingMessages = messageRefs.map { ref -> transaction.get(ref) }
            existingMessages.forEachIndexed { index, existing ->
                if (existing.exists()) {
                    val envelope = pending.envelopes[index]
                    check(existing.getString("senderId") == senderUid
                        && existing.getString("e2eeProtocol") == E2eeDeviceDirectory.PROTOCOL
                        && existing.getString("senderDeviceId") == envelope.senderDeviceId
                        && existing.getString("recipientDeviceId") == envelope.recipientDeviceId
                        && existing.getString("olmSessionId") == envelope.sessionId
                        && existing.getString("olmCiphertext") == envelope.olmMessageJson
                        && existing.getBoolean("e2ee") == true) {
                        "An existing message ID is bound to different ciphertext; refusing retry"
                    }
                }
            }

            pending.envelopes.forEachIndexed { index, envelope ->
                if (!existingMessages[index].exists()) {
                    val fields = hashMapOf<String, Any>(
                        "senderId" to senderUid,
                        "imageUrl" to "",
                        "mediaType" to "text",
                        "timestamp" to pending.createdAtMillis,
                        "deliveredTo" to emptyList<String>(),
                        "readBy" to listOf(senderUid)
                    )
                    fields.putAll(envelope.toFirestoreFields())
                    // One stable sender-side row represents this logical message.
                    fields["e2eeFanoutPrimary"] = index == 0
                    pending.expiresAtMillis?.let { fields["expiresAt"] = it }
                    transaction.set(messageRefs[index], fields)
                }
            }

            // Uploads are serialized by the durable outbox sequence. Always set
            // the preview to this later queue item; device clock rollback must
            // not cause an older preview to remain visible. Keep the timestamp
            // monotonic for existing chat-list sorting.
            val currentLastMessageAt = chat.getLong("lastMessageAt") ?: 0L
            val monotonicTimestamp = maxOf(currentLastMessageAt, pending.createdAtMillis)
            transaction.update(chatRef, mapOf(
                "lastMessage" to "Encrypted message",
                "lastMessageAt" to monotonicTimestamp,
                "updatedAt" to monotonicTimestamp
            ))
            null
        }
    }
}
