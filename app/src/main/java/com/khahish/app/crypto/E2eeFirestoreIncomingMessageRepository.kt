package com.khahish.app.crypto

import com.google.android.gms.tasks.Task
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.firestore.DocumentSnapshot
import com.google.firebase.firestore.FirebaseFirestore

/**
 * Firestore boundary for incoming one-to-one E2EE text records.
 *
 * It validates chat membership and recipient device targeting before looking
 * up the sender's signed device bundle. Encrypted records fail closed: they
 * are never returned to the legacy plaintext mapper.
 */
class E2eeFirestoreIncomingMessageRepository(
    private val auth: FirebaseAuth = FirebaseAuth.getInstance(),
    private val firestore: FirebaseFirestore = FirebaseFirestore.getInstance(),
    private val directory: E2eeDeviceDirectory = E2eeDeviceDirectory(auth, firestore),
    private val processorFactory: (String) -> E2eeIncomingMessageProcessor
) {
    data class DecryptedIncomingMessage(
        val messageId: String,
        val chatId: String,
        val senderUid: String,
        val plaintext: String,
        val timestamp: Long
    )

    /**
     * Returns null only for a genuine legacy plaintext record.
     * A record marked e2ee=true must pass all checks and decrypt successfully.
     */
    fun decryptIfEncrypted(
        chat: DocumentSnapshot,
        message: DocumentSnapshot,
        currentDeviceId: String
    ): Task<DecryptedIncomingMessage?> {
        val uid = auth.currentUser?.uid
            ?: throw IllegalStateException("Sign in before receiving encrypted messages")
        require(chat.exists() && message.exists())
        val chatId = chat.id
        require(chatId.isNotBlank() && chatId.length <= 256)
        val members = (chat.get("members") as? List<*>)?.filterIsInstance<String>()
            ?: throw IllegalStateException("Chat membership is missing")
        require(uid in members) { "Authenticated user is not a member of this chat" }

        val fields = message.data ?: throw IllegalStateException("Message document is missing")
        if (fields["e2ee"] != true) {
            check(!fields.containsKey("olmCiphertext") &&
                !fields.containsKey("olmSessionId") &&
                !fields.containsKey("senderDeviceId") &&
                !fields.containsKey("recipientDeviceId")) {
                "Malformed encrypted message marker; refusing legacy plaintext interpretation"
            }
            return com.google.android.gms.tasks.Tasks.forResult(null)
        }

        require(members.size == 2) { "Olm v1 messages are supported only in one-to-one chats" }
        val senderUid = fields["senderId"] as? String
            ?: throw IllegalArgumentException("Encrypted message sender is missing")
        require(senderUid in members && senderUid != uid) {
            "Encrypted message sender is not the other authenticated chat member"
        }
        val envelope = E2eeMessageEnvelope.fromFirestoreFields(fields)
        require(currentDeviceId.matches(DEVICE_ID_PATTERN) &&
            envelope.recipientDeviceId == currentDeviceId) {
            "Encrypted message is addressed to another local device"
        }
        val timestamp = (fields["timestamp"] as? Number)?.toLong()
            ?: throw IllegalArgumentException("Encrypted message timestamp is missing")
        require(timestamp >= 0)
        val processor = processorFactory(uid)

        return directory.fetchDeviceBundle(senderUid, envelope.senderDeviceId)
            .continueWith { completed ->
                val verifiedSender = completed.getResult(Exception::class.java)
                    ?: throw IllegalStateException("Sender device bundle is unavailable")
                val plaintext = processor.decryptAndStore(
                    authenticatedRecipientUid = uid,
                    currentDeviceId = currentDeviceId,
                    authenticatedSenderUid = senderUid,
                    senderBundleSnapshot = verifiedSender,
                    envelope = envelope,
                    messageId = message.id,
                    chatId = chatId,
                    receivedAtMillis = timestamp
                )
                DecryptedIncomingMessage(
                    messageId = message.id,
                    chatId = chatId,
                    senderUid = senderUid,
                    plaintext = plaintext,
                    timestamp = timestamp
                )
            }
    }

    private companion object {
        val DEVICE_ID_PATTERN = Regex("^[A-Za-z0-9_-]{8,80}$")
    }
}
