package com.khahish.app.crypto

import android.content.Context
import com.google.android.gms.tasks.Task
import com.google.android.gms.tasks.Tasks
import com.google.firebase.auth.FirebaseAuth

/**
 * Fail-closed outgoing-message crypto boundary.
 *
 * This class returns only validated ciphertext envelopes. It does not write
 * Firestore documents or update chat previews; the caller must durably retain
 * the exact envelope and must never attach plaintext to an E2EE record.
 */
class E2eeOutgoingMessageCoordinator(
    context: Context,
    private val auth: FirebaseAuth = FirebaseAuth.getInstance(),
    private val accountStore: KhahishOlmAccountStore = KhahishOlmAccountStore(context),
    private val trustStore: E2eeIdentityTrustStore = E2eeIdentityTrustStore(context, auth),
    private val firstContact: E2eeFirstContactCoordinator =
        E2eeFirstContactCoordinator(context, auth, accountStore = accountStore, trustStore = trustStore)
) {
    /**
     * Establishes the first Olm session using an OTK from the recipient's
     * verified signed bundle, then converts the exact ratchet output to an
     * envelope bound to the sender and recipient device IDs.
     */
    private fun encryptFirstContact(
        accountScope: String,
        senderDeviceId: String,
        recipientSnapshot: SignedOlmKeyBundle.Verified,
        chatId: String,
        plaintext: String
    ): Task<E2eeMessageEnvelope> {
        val senderUid = requireAuthenticatedSender(accountScope, senderDeviceId)
        val recipient = SignedOlmKeyBundle.revalidateSnapshot(recipientSnapshot)
        require(recipient.ownerUid != senderUid) { "Cannot send to this account's own device" }
        requireTrusted(recipient)
        return firstContact.encryptInitialMessageWithKeyFallback(
            accountScope = accountScope,
            recipient = recipient,
            chatId = chatId,
            plaintext = plaintext
        ).continueWith { completed ->
            val encrypted = completed.getResult(Exception::class.java)
                ?: throw IllegalStateException("Olm encryption returned no ciphertext")
            E2eeMessageEnvelope.fromEncryptedText(
                senderDeviceId = senderDeviceId,
                recipientDeviceId = recipient.deviceId,
                encrypted = encrypted
            )
        }
    }

    /**
     * First-contact variant that atomically stores the exact PreKey ciphertext
     * with its new sender session before returning the envelope to the caller.
     * A retry must load the pending record; it must not claim another OTK or
     * encrypt the same logical message again.
     */
    fun encryptFirstContactAndEnqueue(
        accountScope: String,
        senderDeviceId: String,
        recipientSnapshot: SignedOlmKeyBundle.Verified,
        messageId: String,
        chatId: String,
        createdAtMillis: Long,
        plaintext: String,
        expiresAtMillis: Long? = null
    ): Task<E2eeMessageEnvelope> {
        val senderUid = requireAuthenticatedSender(accountScope, senderDeviceId)
        val recipient = SignedOlmKeyBundle.revalidateSnapshot(recipientSnapshot)
        require(recipient.ownerUid != senderUid) { "Cannot send to this account's own device" }
        requireTrusted(recipient)
        return firstContact.encryptInitialMessageWithKeyFallback(
            accountScope = accountScope,
            recipient = recipient,
            chatId = chatId,
            plaintext = plaintext,
            senderDeviceId = senderDeviceId,
            pendingMessageId = messageId,
            createdAtMillis = createdAtMillis,
            expiresAtMillis = expiresAtMillis
        ).continueWith { completed ->
            val encrypted = completed.getResult(Exception::class.java)
                ?: throw IllegalStateException("Olm encryption returned no ciphertext")
            E2eeMessageEnvelope.fromEncryptedText(
                senderDeviceId = senderDeviceId,
                recipientDeviceId = recipient.deviceId,
                encrypted = encrypted
            )
        }
    }

    /**
     * Legacy-shaped discovery helper, deliberately restricted to one device.
     * Multi-device fan-out is disabled until every device's ratchet state and
     * exact ciphertext can be staged atomically in one durable outbox commit.
     * Use the durable first-contact enqueue API for an actual send; this
     * method must never be treated as a completed multi-device delivery.
     */
    fun encryptInitialMessageForDevices(
        accountScope: String,
        senderDeviceId: String,
        recipientSnapshots: List<SignedOlmKeyBundle.Verified>,
        chatId: String,
        plaintext: String
    ): Task<List<E2eeMessageEnvelope>> {
        require(recipientSnapshots.isNotEmpty()) { "Recipient has no published E2EE devices" }
        require(recipientSnapshots.size == 1) {
            "Multi-device fan-out is disabled until ratchets and ciphertexts can be committed atomically"
        }
        val senderUid = requireAuthenticatedSender(accountScope, senderDeviceId)
        require(plaintext.isNotEmpty() && plaintext.length <= 64 * 1024) {
            "Invalid encrypted text size"
        }
        val verified = recipientSnapshots.map(SignedOlmKeyBundle::revalidateSnapshot)
        val recipientUid = verified.first().ownerUid
        require(verified.all { it.ownerUid == recipientUid }) {
            "Multi-device fan-out must target one recipient account"
        }
        require(verified.map { it.deviceId }.distinct().size == verified.size) {
            "Recipient device list contains duplicate device IDs"
        }
        require(recipientUid != senderUid) {
            "Recipient device list must not contain the sender account"
        }
        // Check every device trust pin before consuming any OTK.
        verified.forEach(::requireTrusted)

        // Chain in deterministic device-list order. A failure rejects the
        // entire fan-out; callers must not publish a partial recipient set.
        var chain: Task<List<E2eeMessageEnvelope>> = Tasks.forResult(emptyList())
        verified.forEach { recipient ->
            chain = chain.continueWithTask { previous ->
                val accumulated = previous.getResult(Exception::class.java)
                    ?: throw IllegalStateException("Missing accumulated E2EE envelopes")
                encryptFirstContact(
                    accountScope = accountScope,
                    senderDeviceId = senderDeviceId,
                    recipientSnapshot = recipient,
                    chatId = chatId,
                    plaintext = plaintext
                ).continueWith { encrypted ->
                    accumulated + (encrypted.getResult(Exception::class.java)
                        ?: throw IllegalStateException("Device encryption returned no envelope"))
                }
            }
        }
        return chain
    }

    data class DeviceTarget(
        val recipient: SignedOlmKeyBundle.Verified,
        val existingSessionId: String? = null
    )

    /**
     * Multi-device text fan-out. Identity trust is checked for every device
     * before any OTK is reserved; first-contact reservations are atomic, and
     * the account store commits all ratchets and exact envelopes together.
     */
    fun encryptDeviceFanoutAndEnqueue(
        accountScope: String,
        senderDeviceId: String,
        devices: List<DeviceTarget>,
        messageId: String,
        chatId: String,
        createdAtMillis: Long,
        plaintext: String,
        expiresAtMillis: Long? = null
    ): Task<List<E2eeMessageEnvelope>> {
        require(devices.isNotEmpty() && devices.size <= 100)
        val verified = devices.map { SignedOlmKeyBundle.revalidateSnapshot(it.recipient) }
        val recipientUid = verified.first().ownerUid
        require(verified.all { it.ownerUid == recipientUid })
        require(verified.map { it.deviceId }.distinct().size == verified.size)
        require(recipientUid != auth.currentUser?.uid)
        verified.forEach(::requireTrusted)

        val firstContactDevices = devices.filter { it.existingSessionId == null }
        if (firstContactDevices.any { it.recipient.oneTimeKeys.isEmpty() }) {
            throw IllegalStateException("A recipient device has no available OTK; refresh its signed bundle")
        }
        val claims = firstContactDevices.map { device ->
            E2eeOneTimeKeyClaim.ClaimTarget(
                SignedOlmKeyBundle.revalidateSnapshot(device.recipient),
                device.recipient.oneTimeKeys.first()
            )
        }
        val reserveTask = if (claims.isEmpty()) Tasks.forResult<Void>(null)
            else firstContact.reserveDeviceKeys(claims, chatId)

        return reserveTask.continueWith { reserved ->
            reserved.getResult(Exception::class.java)
            val targets = devices.map { device ->
                val recipient = SignedOlmKeyBundle.revalidateSnapshot(device.recipient)
                val key = if (device.existingSessionId == null)
                    recipient.oneTimeKeys.first() else null
                KhahishOlmAccountStore.DeviceEncryptionTarget(
                    ownerUid = recipient.ownerUid,
                    deviceId = recipient.deviceId,
                    curve25519 = recipient.curve25519,
                    oneTimeKey = key,
                    existingSessionId = device.existingSessionId
                )
            }
            accountStore.encryptForDevicesAndEnqueue(
                accountScope = accountScope,
                senderDeviceId = senderDeviceId,
                targets = targets,
                messageId = messageId,
                chatId = chatId,
                createdAtMillis = createdAtMillis,
                plaintext = plaintext,
                expiresAtMillis = expiresAtMillis
            )
        }
    }

    /**
     * Encrypts a subsequent message on an existing session. A missing session,
     * changed recipient identity, or untrusted fingerprint fails closed.
     */
    private fun encryptEstablishedSession(
        accountScope: String,
        senderDeviceId: String,
        recipientSnapshot: SignedOlmKeyBundle.Verified,
        sessionId: String,
        plaintext: String
    ): E2eeMessageEnvelope {
        requireAuthenticatedSender(accountScope, senderDeviceId)
        val recipient = SignedOlmKeyBundle.revalidateSnapshot(recipientSnapshot)
        require(recipient.ownerUid != auth.currentUser?.uid) {
            "Cannot send to this account's own device"
        }
        requireTrusted(recipient)
        val encrypted = accountStore.encryptTextInSession(accountScope, sessionId, plaintext)
        return E2eeMessageEnvelope.fromEncryptedText(
            senderDeviceId = senderDeviceId,
            recipientDeviceId = recipient.deviceId,
            encrypted = encrypted
        )
    }

    /**
     * Encrypts and durably queues an established-session message in the same
     * local commit as its advanced ratchet state. The returned envelope is
     * already present in the account-scoped outbox and must be retried exactly
     * as stored rather than re-encrypted.
     */
    fun encryptEstablishedSessionAndEnqueue(
        accountScope: String,
        senderDeviceId: String,
        recipientSnapshot: SignedOlmKeyBundle.Verified,
        messageId: String,
        chatId: String,
        createdAtMillis: Long,
        plaintext: String,
        expiresAtMillis: Long? = null
    ): E2eeMessageEnvelope {
        requireAuthenticatedSender(accountScope, senderDeviceId)
        val recipient = SignedOlmKeyBundle.revalidateSnapshot(recipientSnapshot)
        require(recipient.ownerUid != auth.currentUser?.uid) {
            "Cannot send to this account's own device"
        }
        requireTrusted(recipient)
        val sessionId = accountStore.findOutboundSession(
            accountScope, recipient.ownerUid, recipient.deviceId
        ) ?: throw IllegalStateException(
            "No established Olm session exists for this recipient device; first contact is required"
        )
        val encrypted = accountStore.encryptTextInSessionAndEnqueue(
            accountScope = accountScope,
            sessionId = sessionId,
            plaintext = plaintext,
            senderDeviceId = senderDeviceId,
            recipientDeviceId = recipient.deviceId,
            messageId = messageId,
            chatId = chatId,
            createdAtMillis = createdAtMillis,
            expiresAtMillis = expiresAtMillis
        )
        return E2eeMessageEnvelope.fromEncryptedText(
            senderDeviceId = senderDeviceId,
            recipientDeviceId = recipient.deviceId,
            encrypted = encrypted
        )
    }

    /**
     * Resolves the established outbound session from the authenticated peer
     * device binding saved with the first-contact session pickle.
     */
    private fun encryptEstablishedSessionForDevice(
        accountScope: String,
        senderDeviceId: String,
        recipientSnapshot: SignedOlmKeyBundle.Verified,
        plaintext: String
    ): E2eeMessageEnvelope {
        val recipient = SignedOlmKeyBundle.revalidateSnapshot(recipientSnapshot)
        val sessionId = accountStore.findOutboundSession(
            accountScope, recipient.ownerUid, recipient.deviceId
        ) ?: throw IllegalStateException(
            "No established Olm session exists for this recipient device; first contact is required"
        )
        return encryptEstablishedSession(
            accountScope, senderDeviceId, recipient, sessionId, plaintext
        )
    }

    private fun requireAuthenticatedSender(accountScope: String, senderDeviceId: String): String {
        val uid = auth.currentUser?.uid
            ?: throw IllegalStateException("Sign in before encrypting a message")
        require(accountScope == uid) { "Olm account scope does not match signed-in account" }
        require(senderDeviceId.matches(DEVICE_ID_PATTERN)) { "Invalid local E2EE device ID" }
        return uid
    }

    private fun requireTrusted(recipient: SignedOlmKeyBundle.Verified) {
        val status = trustStore.inspect(
            recipient.ownerUid, recipient.deviceId, recipient.identityFingerprint
        )
        check(status.state == E2eeIdentityTrustStore.State.TRUSTED) {
            when (status.state) {
                E2eeIdentityTrustStore.State.FIRST_CONTACT ->
                    "Recipient identity must be verified before sending encrypted messages"
                E2eeIdentityTrustStore.State.KEY_CHANGED ->
                    "Recipient identity changed; encrypted sending is blocked"
                E2eeIdentityTrustStore.State.TRUSTED -> "Trusted"
            }
        }
    }

    private companion object {
        val DEVICE_ID_PATTERN = Regex("^[A-Za-z0-9_-]{8,80}$")
    }
}
