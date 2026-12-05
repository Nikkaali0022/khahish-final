package com.khahish.app.crypto

import org.json.JSONObject

/**
 * Ciphertext-only wire envelope for a one-to-one Olm text message.
 *
 * This type deliberately does not contain plaintext, previews, reply snippets,
 * or a fallback text field. The caller must persist the exact serialized Olm
 * message returned by the ratchet operation and retry that same envelope.
 *
 * Not yet connected to MainActivity's legacy send/listener; E2EE activation
 * remains blocked until the full live pipeline and Firestore rules are wired.
 */
data class E2eeMessageEnvelope(
    val senderDeviceId: String,
    val recipientDeviceId: String,
    val sessionId: String,
    val olmMessageJson: String
) {
    init {
        require(senderDeviceId.matches(DEVICE_ID_PATTERN)) { "Invalid sender device ID" }
        require(recipientDeviceId.matches(DEVICE_ID_PATTERN)) { "Invalid recipient device ID" }
        require(senderDeviceId != recipientDeviceId) { "Sender and recipient device IDs must differ" }
        require(sessionId.isNotBlank() && sessionId.length <= 256) { "Invalid Olm session ID" }
        require(olmMessageJson.isNotBlank() && olmMessageJson.toByteArray(Charsets.UTF_8).size <= MAX_ENVELOPE_BYTES) {
            "Invalid Olm ciphertext envelope size"
        }

        val wire = JSONObject(olmMessageJson)
        require(wire.length() == 2 && wire.has("type") && wire.has("body")) {
            "Olm envelope must contain only protocol type and ciphertext body"
        }
        require(wire.optInt("type", -1) in OLM_MESSAGE_TYPES) {
            "Unsupported Olm message type"
        }
        require(wire.optString("body").isNotBlank()) { "Empty Olm ciphertext body" }
    }

    /** Fields that can be safely added to a chat-message document. */
    fun toFirestoreFields(): Map<String, Any> = mapOf(
        "e2ee" to true,
        "e2eeVersion" to 1,
        "e2eeProtocol" to "m.olm.v1",
        "senderDeviceId" to senderDeviceId,
        "recipientDeviceId" to recipientDeviceId,
        "olmSessionId" to sessionId,
        "olmCiphertext" to olmMessageJson
    )

    companion object {
        /**
         * Converts the exact ratchet output into the validated wire envelope.
         * This helper intentionally accepts no plaintext, reply text, or preview.
         */
        fun fromEncryptedText(
            senderDeviceId: String,
            recipientDeviceId: String,
            encrypted: KhahishOlmAccountStore.EncryptedText
        ): E2eeMessageEnvelope = E2eeMessageEnvelope(
            senderDeviceId = senderDeviceId,
            recipientDeviceId = recipientDeviceId,
            sessionId = encrypted.sessionId,
            olmMessageJson = encrypted.olmEnvelopeJson
        )

        /** Strict decoder; encrypted records must never carry plaintext body or reply excerpts. */
        fun fromFirestoreFields(fields: Map<String, Any?>): E2eeMessageEnvelope {
            check(fields["e2ee"] == true) { "Message is not explicitly marked encrypted" }
            check((fields["e2eeVersion"] as? Number)?.toInt() == 1) {
                "Unsupported E2EE message version"
            }
            check(fields["e2eeProtocol"] == "m.olm.v1") { "Unsupported E2EE protocol" }
            check(!fields.containsKey("text") && !fields.containsKey("replyToText")) {
                "Encrypted message document must not contain plaintext or reply snippets"
            }
            return E2eeMessageEnvelope(
                senderDeviceId = fields["senderDeviceId"] as? String
                    ?: throw IllegalArgumentException("Missing sender device ID"),
                recipientDeviceId = fields["recipientDeviceId"] as? String
                    ?: throw IllegalArgumentException("Missing recipient device ID"),
                sessionId = fields["olmSessionId"] as? String
                    ?: throw IllegalArgumentException("Missing Olm session ID"),
                olmMessageJson = fields["olmCiphertext"] as? String
                    ?: throw IllegalArgumentException("Missing Olm ciphertext")
            )
        }

        private const val MAX_ENVELOPE_BYTES = 48 * 1024
        private val DEVICE_ID_PATTERN = Regex("^[A-Za-z0-9_-]{8,80}$")
        private val OLM_MESSAGE_TYPES = setOf(0, 1)
    }
}


/**
 * Validates the protocol message kind before handing ciphertext to the durable
 * Olm account/session store. Caller must also enforce sender/recipient chat
 * membership and the pinned identity fingerprint; this class never falls back
 * to legacy plaintext.
 */
class E2eeIncomingMessageProcessor(
    private val accountStore: KhahishOlmAccountStore,
    private val trustStore: E2eeIdentityTrustStore,
    private val auth: com.google.firebase.auth.FirebaseAuth = com.google.firebase.auth.FirebaseAuth.getInstance()
) {
    fun decrypt(
        authenticatedRecipientUid: String,
        currentDeviceId: String,
        authenticatedSenderUid: String,
        senderBundleSnapshot: SignedOlmKeyBundle.Verified,
        envelope: E2eeMessageEnvelope
    ): String {
        require(authenticatedRecipientUid.isNotBlank()) { "Missing authenticated recipient" }
        require(auth.currentUser?.uid == authenticatedRecipientUid) {
            "Encrypted message recipient does not match the authenticated Firebase account"
        }
        require(authenticatedSenderUid.isNotBlank() && authenticatedSenderUid != authenticatedRecipientUid) {
            "Invalid authenticated sender"
        }
        val senderBundle = SignedOlmKeyBundle.revalidateSnapshot(senderBundleSnapshot)
        require(senderBundle.ownerUid == authenticatedSenderUid &&
            senderBundle.deviceId == envelope.senderDeviceId) {
            "Encrypted message sender device does not match its verified signed identity"
        }
        require(currentDeviceId.matches(DEVICE_ID_PATTERN) &&
            currentDeviceId == envelope.recipientDeviceId) {
            "Encrypted message targets another device"
        }
        val trust = trustStore.inspect(
            senderBundle.ownerUid, senderBundle.deviceId, senderBundle.identityFingerprint
        )
        check(trust.state == E2eeIdentityTrustStore.State.TRUSTED) {
            when (trust.state) {
                E2eeIdentityTrustStore.State.FIRST_CONTACT ->
                    "Sender identity must be explicitly verified and pinned before decryption"
                E2eeIdentityTrustStore.State.KEY_CHANGED ->
                    "Sender identity changed; incoming encrypted message is blocked"
                E2eeIdentityTrustStore.State.TRUSTED -> "Trusted"
            }
        }
        val kind = envelope.messageKind()
        return if (kind == PREKEY_MESSAGE) {
            val accepted = accountStore.acceptPreKeyMessage(
                authenticatedRecipientUid,
                senderBundle.curve25519,
                envelope.olmMessageJson,
                peerOwnerUid = senderBundle.ownerUid,
                peerDeviceId = senderBundle.deviceId
            )
            check(accepted.first == envelope.sessionId) {
                "Olm pre-key message session does not match its authenticated envelope"
            }
            accepted.second
        } else {
            accountStore.decryptText(
                authenticatedRecipientUid, envelope.sessionId, envelope.olmMessageJson
            )
        }
    }

    /**
     * Idempotent receive path for both first-contact PreKey and established Olm ratchet messages.
     * It persists the updated ratchet and encrypted local plaintext together;
     * repeated Firestore snapshots return the stored plaintext without
     * consuming the same ciphertext twice. First-contact PreKey envelopes
     * intentionally remain on the older path until account-pickle, session,
     * and inbox persistence can be committed as one transaction.
     */
    fun decryptAndStore(
        authenticatedRecipientUid: String,
        currentDeviceId: String,
        authenticatedSenderUid: String,
        senderBundleSnapshot: SignedOlmKeyBundle.Verified,
        envelope: E2eeMessageEnvelope,
        messageId: String,
        chatId: String,
        receivedAtMillis: Long
    ): String {
        require(authenticatedRecipientUid.isNotBlank() &&
            auth.currentUser?.uid == authenticatedRecipientUid) {
            "Encrypted message recipient does not match the authenticated Firebase account"
        }
        require(authenticatedSenderUid.isNotBlank() && authenticatedSenderUid != authenticatedRecipientUid) {
            "Invalid authenticated sender"
        }
        val senderBundle = SignedOlmKeyBundle.revalidateSnapshot(senderBundleSnapshot)
        require(senderBundle.ownerUid == authenticatedSenderUid &&
            senderBundle.deviceId == envelope.senderDeviceId) {
            "Encrypted message sender device does not match its verified signed identity"
        }
        require(currentDeviceId.matches(DEVICE_ID_PATTERN) &&
            currentDeviceId == envelope.recipientDeviceId) {
            "Encrypted message targets another device"
        }
        val trust = trustStore.inspect(
            senderBundle.ownerUid, senderBundle.deviceId, senderBundle.identityFingerprint
        )
        check(trust.state == E2eeIdentityTrustStore.State.TRUSTED) {
            when (trust.state) {
                E2eeIdentityTrustStore.State.FIRST_CONTACT ->
                    "Sender identity must be explicitly verified and pinned before decryption"
                E2eeIdentityTrustStore.State.KEY_CHANGED ->
                    "Sender identity changed; incoming encrypted message is blocked"
                E2eeIdentityTrustStore.State.TRUSTED -> "Trusted"
            }
        }
        return if (envelope.messageKind() == PREKEY_MESSAGE) {
            val accepted = accountStore.acceptPreKeyMessageAndStoreIncoming(
                accountScope = authenticatedRecipientUid,
                peerCurveKey = senderBundle.curve25519,
                olmEnvelopeJson = envelope.olmMessageJson,
                peerOwnerUid = senderBundle.ownerUid,
                peerDeviceId = senderBundle.deviceId,
                messageId = messageId,
                chatId = chatId,
                receivedAtMillis = receivedAtMillis
            )
            check(accepted.first == envelope.sessionId) {
                "Olm pre-key message session does not match its authenticated envelope"
            }
            accepted.second
        } else {
            accountStore.decryptTextAndStoreIncoming(
                accountScope = authenticatedRecipientUid,
                sessionId = envelope.sessionId,
                olmEnvelopeJson = envelope.olmMessageJson,
                messageId = messageId,
                chatId = chatId,
                senderUid = senderBundle.ownerUid,
                senderDeviceId = senderBundle.deviceId,
                receivedAtMillis = receivedAtMillis
            )
        }
    }

    private companion object {
        const val PREKEY_MESSAGE = 0
        private val DEVICE_ID_PATTERN = Regex("^[A-Za-z0-9_-]{8,80}$")
    }
}

/** Returns Olm's authenticated wire type (0=pre-key, 1=ratchet); rejects unknown types. */
fun E2eeMessageEnvelope.messageKind(): Int {
    val type = JSONObject(olmMessageJson).optInt("type", -1)
    require(type == 0 || type == 1) { "Unsupported Olm message type" }
    return type
}
