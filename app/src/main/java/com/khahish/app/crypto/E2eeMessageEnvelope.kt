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
