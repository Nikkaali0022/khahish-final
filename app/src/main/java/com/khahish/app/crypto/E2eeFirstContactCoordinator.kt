package com.khahish.app.crypto

import android.content.Context
import com.google.android.gms.tasks.Task
import com.google.android.gms.tasks.Tasks
import com.google.firebase.auth.FirebaseAuth

/**
 * Fail-closed first-contact bootstrap. It reserves the recipient's signed OTK
 * only after the recipient identity is already pinned locally, then persists
 * the sender's Olm session before exposing the initial ciphertext.
 *
 * This is a protocol coordinator, not yet the chat composer integration.
 * It creates an initial Olm PreKey message; callers must retain its exact
 * envelope for retry and must not invoke this again for the same logical send.
 */
class E2eeFirstContactCoordinator(
    context: Context,
    private val auth: FirebaseAuth = FirebaseAuth.getInstance(),
    private val claimStore: E2eeOneTimeKeyClaim = E2eeOneTimeKeyClaim(auth),
    private val accountStore: KhahishOlmAccountStore = KhahishOlmAccountStore(context),
    private val trustStore: E2eeIdentityTrustStore = E2eeIdentityTrustStore(context, auth)
) {
    /**
     * Atomically reserves one OTK per device. If a published OTK was already
     * consumed, retry the whole transaction with the next key index; never
     * continue with a partially reserved device set.
     */
    fun reserveDeviceKeys(
        recipientDevices: List<SignedOlmKeyBundle.Verified>,
        chatId: String
    ): Task<List<String>> {
        require(recipientDevices.isNotEmpty())
        val devices = recipientDevices.map(SignedOlmKeyBundle::revalidateSnapshot)
        require(devices.map { it.ownerUid }.distinct().size == 1)
        require(devices.map { it.deviceId }.distinct().size == devices.size)
        val availableAttempts = devices.minOf { it.oneTimeKeys.size }
        val completion = com.google.android.gms.tasks.TaskCompletionSource<List<String>>()
        fun tryKeyIndex(index: Int) {
            if (index >= availableAttempts) {
                completion.trySetException(IllegalStateException(
                    "No common unclaimed OTK index remains for recipient-device fan-out; refresh published keys"
                ))
                return
            }
            val batch = devices.map { device ->
                E2eeOneTimeKeyClaim.ClaimTarget(device, device.oneTimeKeys[index])
            }
            claimStore.claimBatch(batch, chatId)
                .addOnSuccessListener { completion.trySetResult(batch.map { it.oneTimeKey }) }
                .addOnFailureListener { error ->
                    val duplicateClaim = generateSequence(error as Throwable?) { it.cause }
                        .mapNotNull { it.message }
                        .any { it.contains("already been claimed", ignoreCase = true) }
                    if (duplicateClaim) tryKeyIndex(index + 1)
                    else completion.trySetException(error)
                }
        }
        tryKeyIndex(0)
        return completion.task
    }
    fun encryptInitialMessage(
        accountScope: String,
        recipient: SignedOlmKeyBundle.Verified,
        oneTimeKey: String,
        chatId: String,
        plaintext: String,
        senderDeviceId: String? = null,
        pendingMessageId: String? = null,
        createdAtMillis: Long? = null,
        expiresAtMillis: Long? = null
    ): Task<KhahishOlmAccountStore.EncryptedText> {
        val senderUid = auth.currentUser?.uid
            ?: throw IllegalStateException("Sign in before starting an encrypted session")
        require(accountScope == senderUid) {
            "Olm account scope must match the authenticated sender"
        }
        require(senderUid != recipient.ownerUid) {
            "Cannot create a one-to-one session with this account's own device"
        }
        val checkedRecipient = SignedOlmKeyBundle.revalidateSnapshot(recipient)
        require(plaintext.isNotEmpty() && plaintext.length <= 64 * 1024) {
            "Invalid encrypted text size"
        }
        val enqueueRequested = senderDeviceId != null || pendingMessageId != null || createdAtMillis != null || expiresAtMillis != null
        if (enqueueRequested) {
            require(senderDeviceId != null && senderDeviceId.matches(Regex("^[A-Za-z0-9_-]{8,80}$")))
            require(pendingMessageId != null && pendingMessageId.matches(Regex("^[A-Za-z0-9_-]{8,128}$")))
            require(createdAtMillis != null && createdAtMillis >= 0)
            require(expiresAtMillis == null || expiresAtMillis > createdAtMillis)
        }

        val trust = trustStore.inspect(
            checkedRecipient.ownerUid, checkedRecipient.deviceId, checkedRecipient.identityFingerprint
        )
        check(trust.state == E2eeIdentityTrustStore.State.TRUSTED) {
            when (trust.state) {
                E2eeIdentityTrustStore.State.FIRST_CONTACT ->
                    "Recipient identity must be explicitly verified and pinned first"
                E2eeIdentityTrustStore.State.KEY_CHANGED ->
                    "Recipient identity changed; block encryption until re-verified"
                E2eeIdentityTrustStore.State.TRUSTED -> "Trusted"
            }
        }

        return claimStore.claim(checkedRecipient, oneTimeKey, chatId).onSuccessTask {
            // encryptText commits the encrypted session pickle before returning.
            Tasks.forResult(accountStore.encryptText(
                accountScope,
                checkedRecipient.curve25519,
                oneTimeKey,
                plaintext,
                peerOwnerUid = checkedRecipient.ownerUid,
                peerDeviceId = checkedRecipient.deviceId,
                pendingMessageFactory = if (enqueueRequested) { encrypted ->
                    val envelope = E2eeMessageEnvelope.fromEncryptedText(
                        senderDeviceId = senderDeviceId!!,
                        recipientDeviceId = checkedRecipient.deviceId,
                        encrypted = encrypted
                    )
                    E2eePendingMessageStore.PendingMessage(
                        messageId = pendingMessageId!!,
                        chatId = chatId,
                        createdAtMillis = createdAtMillis!!,
                        envelopes = listOf(envelope),
                        localPlaintext = plaintext,
                        expiresAtMillis = expiresAtMillis
                    )
                } else null
            ))
        }
    }
    /**
     * Tries OTKs from the verified signed bundle in order. A claim collision
     * means that public key was already consumed by another initiator; only
     * that specific failure advances to the next candidate. Network, auth,
     * rules, or malformed-data errors fail closed rather than being swallowed.
     */
    fun encryptInitialMessageWithKeyFallback(
        accountScope: String,
        recipient: SignedOlmKeyBundle.Verified,
        chatId: String,
        plaintext: String,
        senderDeviceId: String? = null,
        pendingMessageId: String? = null,
        createdAtMillis: Long? = null,
        expiresAtMillis: Long? = null
    ): Task<KhahishOlmAccountStore.EncryptedText> {
        val checked = SignedOlmKeyBundle.revalidateSnapshot(recipient)
        require(checked.oneTimeKeys.isNotEmpty()) {
            "Recipient bundle has no available OTK; refresh or replenish the directory"
        }
        val completion = com.google.android.gms.tasks.TaskCompletionSource<KhahishOlmAccountStore.EncryptedText>()

        fun tryCandidate(index: Int) {
            if (index >= checked.oneTimeKeys.size) {
                completion.setException(IllegalStateException(
                    "All published OTKs are already claimed; recipient must republish fresh keys"
                ))
                return
            }
            encryptInitialMessage(
                accountScope, checked, checked.oneTimeKeys[index], chatId, plaintext,
                senderDeviceId, pendingMessageId, createdAtMillis, expiresAtMillis
            )
                .addOnSuccessListener { encrypted ->
                    completion.trySetResult(encrypted)
                }
                .addOnFailureListener { error ->
                    val duplicateClaim = generateSequence(error as Throwable?) { it.cause }
                        .mapNotNull { it.message }
                        .any { it.contains("already been claimed", ignoreCase = true) }
                    if (duplicateClaim) tryCandidate(index + 1)
                    else completion.trySetException(error)
                }
        }

        tryCandidate(0)
        return completion.task
    }

}
