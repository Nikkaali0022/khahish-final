package com.khahish.app.crypto

import android.content.Context
import android.util.Base64
import com.khahish.app.KhahishKeyVault
import org.json.JSONArray
import org.json.JSONObject
import java.security.MessageDigest
import java.security.SecureRandom

/** Keystore-protected persistence for one vodozemac account. This does not encrypt chat messages. */
class KhahishOlmAccountStore(
    context: Context,
    private val preferenceFile: String = "khahish_olm_account_state"
) {
    data class Identity(val curve25519: String, val ed25519: String)

    private val appContext = context.applicationContext
    private val vault = KhahishKeyVault(appContext)
    private val preferences = appContext.getSharedPreferences(preferenceFile, Context.MODE_PRIVATE)

    @Synchronized
    fun loadOrCreate(accountScope: String): Identity {
        validateScope(accountScope)
        val storageKey = storageKey(accountScope)
        val alias = keyAlias(accountScope)
        val aad = associatedData(accountScope)
        val encoded = preferences.getString(storageKey, null)
        if (encoded != null) {
            val outer = JSONObject(String(Base64.decode(encoded, Base64.NO_WRAP), Charsets.UTF_8))
            val blob = KhahishKeyVault.EncryptedBlob(
                outer.getInt("v"),
                Base64.decode(outer.getString("iv"), Base64.NO_WRAP),
                Base64.decode(outer.getString("ct"), Base64.NO_WRAP)
            )
            val bundle = JSONObject(String(vault.decrypt(alias, blob, aad), Charsets.UTF_8))
            return parseIdentity(NativeE2eeBridge.nativeRestoreAccountIdentity(
                bundle.getString("pickle"), bundle.getString("pickleKey")
            ))
        }

        val pickleKey = ByteArray(32).also { SecureRandom().nextBytes(it) }
        val pickleKeyHex = pickleKey.joinToString("") { String.format("%02x", it) }
        val encryptedPickle = NativeE2eeBridge.nativeCreateAccount(pickleKeyHex)
        val clearBundle = JSONObject()
            .put("schema", BUNDLE_SCHEMA)
            .put("pickleKey", pickleKeyHex)
            .put("pickle", encryptedPickle)
            .toString().toByteArray(Charsets.UTF_8)

        val blob = vault.encrypt(alias, clearBundle, aad)
        val outer = JSONObject()
            .put("v", blob.version)
            .put("iv", Base64.encodeToString(blob.iv, Base64.NO_WRAP))
            .put("ct", Base64.encodeToString(blob.ciphertext, Base64.NO_WRAP))
        val persisted = Base64.encodeToString(outer.toString().toByteArray(Charsets.UTF_8), Base64.NO_WRAP)
        check(preferences.edit().putString(storageKey, persisted).commit()) {
            "Could not persist encrypted Olm account state"
        }
        return parseIdentity(NativeE2eeBridge.nativeRestoreAccountIdentity(encryptedPickle, pickleKeyHex))
    }

    @Synchronized
    fun deleteAccount(accountScope: String) {
        validateScope(accountScope)
        val sessionIds = readSessionIndex(accountScope)
        val editor = preferences.edit().remove(storageKey(accountScope)).remove(sessionIndexKey(accountScope))
        val peerPrefix = "peer_session_" + digest(accountScope) + "_"
        preferences.all.keys.filter { it.startsWith(peerPrefix) }.forEach(editor::remove)
        sessionIds.forEach { id ->
            editor.remove(sessionStorageKey(accountScope, id))
            vault.deleteKey(sessionAlias(accountScope, id))
        }
        check(editor.commit()) { "Could not remove local Olm account/session records" }
        // Account reset must not leave retryable ciphertext from the previous identity.
        pendingMessageStore().deleteAccountQueue(accountScope)
        E2eeIncomingMessageStore(appContext, preferenceFile).deleteAccountInbox(accountScope)
        vault.deleteKey(keyAlias(accountScope))
    }


    /** Returns the outbox view backed by the same preference file as ratchet state. */
    fun pendingMessageStore(): E2eePendingMessageStore =
        E2eePendingMessageStore(appContext, preferenceFile)

    data class OneTimeKeyPool(val storedCount: Int, val unpublishedCount: Int)

    /**
     * Replenishes the locally retained Olm OTK pool before publishing the signed
     * directory bundle. The account pickle is durably saved first, so a failed
     * network upload can safely retry with the same generated public keys.
     */
    @Synchronized
    fun ensureOneTimeKeyPool(accountScope: String, targetCount: Int = 8): OneTimeKeyPool {
        validateScope(accountScope)
        require(targetCount in 1..100) { "Invalid one-time-key pool target" }
        val bundle = readAccountBundle(accountScope)
        val result = JSONObject(NativeE2eeBridge.nativeEnsureOneTimeKeys(
            bundle.getString("pickle"), bundle.getString("pickleKey"), targetCount
        ))
        bundle.put("pickle", result.getString("pickle"))
        persistAccountBundle(accountScope, bundle)
        val stored = result.getInt("storedCount")
        val unpublished = result.getInt("unpublishedCount")
        check(stored >= targetCount && unpublished <= stored) {
            "Native Olm account returned an inconsistent OTK pool"
        }
        return OneTimeKeyPool(stored, unpublished)
    }

    /**
     * Acknowledge public OTK publication only after the directory write succeeds.
     * vodozemac updates its account pickle; persist that new ratchet/account state
     * under Android Keystore immediately so published keys are not re-advertised.
     */
    @Synchronized
    fun markOneTimeKeysPublished(accountScope: String) {
        validateScope(accountScope)
        val bundle = readAccountBundle(accountScope)
        val updatedPickle = NativeE2eeBridge.nativeMarkKeysAsPublished(
            bundle.getString("pickle"), bundle.getString("pickleKey")
        )
        bundle.put("pickle", updatedPickle)
        persistAccountBundle(accountScope, bundle)
    }

    /** Public, identity-signed bundle for authenticated directory publication; private keys never leave the encrypted account pickle. */
    @Synchronized
    fun exportSignedPublicKeyBundle(accountScope: String, deviceId: String): String {
        validateScope(accountScope)
        val bundle = readAccountBundle(accountScope)
        return NativeE2eeBridge.nativeExportSignedKeyBundle(
            bundle.getString("pickle"), bundle.getString("pickleKey"),
            accountScope, deviceId
        )
    }

    data class EncryptedText(val sessionId: String, val olmEnvelopeJson: String)

    /** Creates a protocol ciphertext and persists its ratchet state before returning it. */
    @Synchronized
    fun encryptText(
        accountScope: String,
        peerCurveKey: String,
        peerOneTimeKey: String,
        plaintext: String,
        peerOwnerUid: String? = null,
        peerDeviceId: String? = null,
        pendingMessageFactory: ((EncryptedText) -> E2eePendingMessageStore.PendingMessage)? = null
    ): EncryptedText {
        validateScope(accountScope)
        require(plaintext.isNotEmpty() && plaintext.length <= 64 * 1024) { "Invalid text payload size" }
        val bundle = readAccountBundle(accountScope)
        val result = JSONObject(NativeE2eeBridge.nativeCreateOutboundSession(
            bundle.getString("pickle"), bundle.getString("pickleKey"),
            peerCurveKey, peerOneTimeKey, plaintext
        ))
        val sessionId = result.getString("sessionId")
        val encrypted = EncryptedText(sessionId, result.getString("message"))
        val pendingMessage = pendingMessageFactory?.invoke(encrypted)
        saveSession(
            accountScope,
            sessionId,
            result.getString("sessionPickle"),
            peerOwnerUid = peerOwnerUid,
            peerDeviceId = peerDeviceId,
            pendingMessage = pendingMessage
        )
        return encrypted
    }

    /**
     * Encrypts a subsequent message on an already-established Olm session.
     * The updated ratchet pickle is committed before ciphertext is returned.
     * Retries must persist and resend this exact returned envelope, not call
     * this method again for the same logical message.
     */
    @Synchronized
    fun encryptTextInSession(accountScope: String, sessionId: String, plaintext: String): EncryptedText {
        validateScope(accountScope)
        require(sessionId.isNotBlank() && sessionId.length <= 256) { "Invalid Olm session ID" }
        require(plaintext.isNotEmpty() && plaintext.length <= 64 * 1024) { "Invalid text payload size" }
        val bundle = readAccountBundle(accountScope)
        val session = readSession(accountScope, sessionId)
        val result = JSONObject(NativeE2eeBridge.nativeEncryptOlmMessage(
            session, bundle.getString("pickleKey"), plaintext
        ))
        check(result.getString("sessionId") == sessionId) {
            "Native Olm ratchet returned a different session ID"
        }
        saveSession(accountScope, sessionId, result.getString("sessionPickle"))
        return EncryptedText(sessionId, result.getString("message"))
    }

    /**
     * Encrypts one established-session message and atomically commits the
     * advanced ratchet pickle plus the exact retryable ciphertext envelope.
     * The caller must upload/retry the returned logical message from the
     * pending queue; it must never encrypt the same message ID again.
     */
    @Synchronized
    fun encryptTextInSessionAndEnqueue(
        accountScope: String,
        sessionId: String,
        plaintext: String,
        senderDeviceId: String,
        recipientDeviceId: String,
        messageId: String,
        chatId: String,
        createdAtMillis: Long,
        expiresAtMillis: Long? = null
    ): EncryptedText {
        validateScope(accountScope)
        require(sessionId.isNotBlank() && sessionId.length <= 256) { "Invalid Olm session ID" }
        require(plaintext.isNotEmpty() && plaintext.length <= 64 * 1024) { "Invalid text payload size" }

        val bundle = readAccountBundle(accountScope)
        val session = readSession(accountScope, sessionId)
        val result = JSONObject(NativeE2eeBridge.nativeEncryptOlmMessage(
            session, bundle.getString("pickleKey"), plaintext
        ))
        check(result.getString("sessionId") == sessionId) {
            "Native Olm ratchet returned a different session ID"
        }
        val encrypted = EncryptedText(sessionId, result.getString("message"))
        val envelope = E2eeMessageEnvelope.fromEncryptedText(
            senderDeviceId = senderDeviceId,
            recipientDeviceId = recipientDeviceId,
            encrypted = encrypted
        )
        val pending = E2eePendingMessageStore.PendingMessage(
            messageId = messageId,
            chatId = chatId,
            createdAtMillis = createdAtMillis,
            envelopes = listOf(envelope),
            localPlaintext = plaintext,
            expiresAtMillis = expiresAtMillis
        )
        saveSession(
            accountScope,
            sessionId,
            result.getString("sessionPickle"),
            pendingMessage = pending
        )
        return encrypted
    }

    data class DeviceEncryptionTarget(
        val ownerUid: String,
        val deviceId: String,
        val curve25519: String,
        val oneTimeKey: String? = null,
        val existingSessionId: String? = null
    )

    /**
     * Encrypts for several recipient devices and commits every advanced/new
     * session pickle plus the complete exact-ciphertext envelope set in one
     * SharedPreferences transaction. Each device has its own Olm session.
     * First-contact OTK claims must already have succeeded atomically.
     */
    @Synchronized
    fun encryptForDevicesAndEnqueue(
        accountScope: String,
        senderDeviceId: String,
        targets: List<DeviceEncryptionTarget>,
        messageId: String,
        chatId: String,
        createdAtMillis: Long,
        plaintext: String,
        expiresAtMillis: Long? = null
    ): List<E2eeMessageEnvelope> {
        validateScope(accountScope)
        require(senderDeviceId.matches(Regex("^[A-Za-z0-9_-]{8,80}$")))
        require(targets.isNotEmpty() && targets.size <= 100)
        require(targets.map { it.deviceId }.distinct().size == targets.size)
        require(targets.map { it.ownerUid }.distinct().size == 1)
        require(targets.all { it.ownerUid.isNotBlank() && it.ownerUid != accountScope })
        require(targets.all { it.deviceId.matches(Regex("^[A-Za-z0-9_-]{8,80}$")) })
        require(targets.all { (it.oneTimeKey == null) xor (it.existingSessionId == null) }) {
            "Each device target must specify exactly one OTK or existing session"
        }
        require(targets.mapNotNull { it.existingSessionId }.distinct().size ==
            targets.count { it.existingSessionId != null }) {
            "Device fan-out contains duplicate Olm session IDs"
        }
        require(messageId.matches(Regex("^[A-Za-z0-9_-]{8,128}$")))
        require(chatId.isNotBlank() && chatId.length <= 256)
        require(createdAtMillis >= 0)
        require(plaintext.isNotEmpty() && plaintext.toByteArray(Charsets.UTF_8).size <= 64 * 1024)
        require(expiresAtMillis == null || expiresAtMillis > createdAtMillis)

        val account = readAccountBundle(accountScope)
        val pickleKey = account.getString("pickleKey")
        val accountPickle = account.getString("pickle")
        val created = targets.map { target ->
            val response = if (target.existingSessionId != null) {
                val current = readSession(accountScope, target.existingSessionId)
                JSONObject(NativeE2eeBridge.nativeEncryptOlmMessage(current, pickleKey, plaintext))
            } else {
                JSONObject(NativeE2eeBridge.nativeCreateOutboundSession(
                    accountPickle, pickleKey, target.curve25519,
                    target.oneTimeKey!!, plaintext
                ))
            }
            val sessionId = response.getString("sessionId")
            target.existingSessionId?.let { check(it == sessionId) {
                "Native Olm ratchet returned an unexpected session ID"
            } }
            Triple(target, sessionId, response)
        }
        val envelopes = created.map { (target, sessionId, response) ->
            E2eeMessageEnvelope.fromEncryptedText(
                senderDeviceId = senderDeviceId,
                recipientDeviceId = target.deviceId,
                encrypted = EncryptedText(sessionId, response.getString("message"))
            )
        }
        val pending = E2eePendingMessageStore.PendingMessage(
            messageId = messageId,
            chatId = chatId,
            createdAtMillis = createdAtMillis,
            envelopes = envelopes,
            localPlaintext = plaintext,
            expiresAtMillis = expiresAtMillis
        )

        val editor = preferences.edit()
        val sessionIds = readSessionIndex(accountScope).toMutableSet()
        created.forEach { (target, sessionId, response) ->
            val alias = sessionAlias(accountScope, sessionId)
            val blob = vault.encrypt(alias, response.getString("sessionPickle")
                .toByteArray(Charsets.UTF_8), sessionAad(accountScope, sessionId))
            val encoded = JSONObject()
                .put("v", blob.version)
                .put("iv", Base64.encodeToString(blob.iv, Base64.NO_WRAP))
                .put("ct", Base64.encodeToString(blob.ciphertext, Base64.NO_WRAP))
            editor.putString(sessionStorageKey(accountScope, sessionId),
                Base64.encodeToString(encoded.toString().toByteArray(Charsets.UTF_8), Base64.NO_WRAP))
            editor.putString(peerSessionKey(accountScope, target.ownerUid, target.deviceId), sessionId)
            sessionIds.add(sessionId)
        }
        editor.putString(sessionIndexKey(accountScope), JSONArray(sessionIds.sorted()).toString())
        check(E2eePendingMessageStore(appContext, preferenceFile)
            .stageEnqueue(editor, accountScope, pending)) {
            "Pending message ID already exists; refusing to replace ciphertext"
        }
        check(editor.commit()) {
            "Could not atomically commit multi-device Olm sessions and ciphertext outbox"
        }
        return envelopes
    }

    /** Establishes a receive session; account OTK consumption and session state are stored encrypted. */
    @Synchronized
    fun acceptPreKeyMessage(
        accountScope: String,
        peerCurveKey: String,
        olmEnvelopeJson: String,
        peerOwnerUid: String? = null,
        peerDeviceId: String? = null
    ): Pair<String, String> {
        validateScope(accountScope)
        require((peerOwnerUid == null) == (peerDeviceId == null)) {
            "Peer UID and device ID must be supplied together"
        }
        if (peerOwnerUid != null) {
            require(peerOwnerUid.isNotBlank() && peerOwnerUid.length <= 128)
            require(peerDeviceId!!.matches(Regex("^[A-Za-z0-9_-]{8,80}$")))
            require(peerOwnerUid != accountScope) { "Incoming Olm peer must be another account" }
        }
        val bundle = readAccountBundle(accountScope)
        val result = JSONObject(NativeE2eeBridge.nativeAcceptPreKeyMessage(
            bundle.getString("pickle"), bundle.getString("pickleKey"), peerCurveKey, olmEnvelopeJson
        ))
        bundle.put("pickle", result.getString("accountPickle"))
        persistAccountBundle(accountScope, bundle)
        val sessionId = result.getString("sessionId")
        saveSession(
            accountScope,
            sessionId,
            result.getString("sessionPickle"),
            peerOwnerUid = peerOwnerUid,
            peerDeviceId = peerDeviceId
        )
        return sessionId to result.getString("plaintext")
    }

    /**
     * Accepts a first-contact PreKey envelope and atomically commits the
     * consumed account OTK, receive-session pickle, peer route and encrypted
     * local plaintext. Duplicate snapshots return the stored plaintext.
     */
    @Synchronized
    fun acceptPreKeyMessageAndStoreIncoming(
        accountScope: String,
        peerCurveKey: String,
        olmEnvelopeJson: String,
        peerOwnerUid: String,
        peerDeviceId: String,
        expectedSessionId: String,
        messageId: String,
        chatId: String,
        receivedAtMillis: Long
    ): Pair<String, String> {
        validateScope(accountScope)
        require(expectedSessionId.isNotBlank() && expectedSessionId.length <= 256)
        require(peerOwnerUid.isNotBlank() && peerOwnerUid.length <= 128)
        require(peerOwnerUid != accountScope) { "Incoming Olm peer must be another account" }
        require(peerDeviceId.matches(Regex("^[A-Za-z0-9_-]{8,80}$")))
        val ciphertextHash = MessageDigest.getInstance("SHA-256")
            .digest(olmEnvelopeJson.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
        val inbox = E2eeIncomingMessageStore(appContext, preferenceFile)
        val previous = inbox.get(accountScope, messageId)
        if (previous != null) {
            check(previous.chatId == chatId && previous.senderUid == peerOwnerUid &&
                previous.senderDeviceId == peerDeviceId &&
                previous.ciphertextSha256 == ciphertextHash) {
                "Incoming message ID was reused with different authenticated ciphertext"
            }
            return previous.sessionId to previous.plaintext
        }

        val bundle = readAccountBundle(accountScope)
        val result = JSONObject(NativeE2eeBridge.nativeAcceptPreKeyMessage(
            bundle.getString("pickle"), bundle.getString("pickleKey"), peerCurveKey, olmEnvelopeJson
        ))
        val sessionId = result.getString("sessionId")
        check(sessionId == expectedSessionId) {
            "Olm pre-key message session does not match its authenticated envelope"
        }
        val plaintext = result.getString("plaintext")
        require(plaintext.isNotEmpty() && plaintext.toByteArray(Charsets.UTF_8).size <= 64 * 1024) {
            "Decrypted Olm payload has an invalid text size"
        }
        bundle.put("pickle", result.getString("accountPickle"))
        val incoming = E2eeIncomingMessageStore.IncomingMessage(
            messageId = messageId,
            chatId = chatId,
            senderUid = peerOwnerUid,
            senderDeviceId = peerDeviceId,
            sessionId = sessionId,
            ciphertextSha256 = ciphertextHash,
            plaintext = plaintext,
            receivedAtMillis = receivedAtMillis
        )
        saveSession(
            scope = accountScope,
            sessionId = sessionId,
            encryptedPickle = result.getString("sessionPickle"),
            peerOwnerUid = peerOwnerUid,
            peerDeviceId = peerDeviceId,
            incomingMessage = incoming,
            updatedAccountBundle = bundle
        )
        return sessionId to plaintext
    }

    /** Advances and durably saves the ratchet before the caller commits delivery/read state. */
    @Synchronized
    fun decryptText(accountScope: String, sessionId: String, olmEnvelopeJson: String): String {
        validateScope(accountScope)
        require(sessionId.isNotBlank() && sessionId.length <= 256)
        val session = readSession(accountScope, sessionId)
        val bundle = readAccountBundle(accountScope)
        val result = JSONObject(NativeE2eeBridge.nativeDecryptOlmMessage(
            session, bundle.getString("pickleKey"), olmEnvelopeJson
        ))
        check(result.getString("sessionId") == sessionId) {
            "Native Olm ratchet returned a different session ID"
        }
        val plaintext = result.getString("plaintext")
        require(plaintext.toByteArray(Charsets.UTF_8).size <= 64 * 1024) {
            "Decrypted Olm payload exceeds the supported text size"
        }
        saveSession(accountScope, sessionId, result.getString("sessionPickle"))
        return plaintext
    }

    /**
     * Decrypts a normal ratchet message exactly once and atomically stores the
     * advanced receive session plus its Keystore-encrypted local plaintext.
     * Duplicate Firestore snapshots return the previously stored plaintext
     * without advancing the Olm ratchet a second time.
     */
    @Synchronized
    fun decryptTextAndStoreIncoming(
        accountScope: String,
        sessionId: String,
        olmEnvelopeJson: String,
        messageId: String,
        chatId: String,
        senderUid: String,
        senderDeviceId: String,
        receivedAtMillis: Long
    ): String {
        validateScope(accountScope)
        require(sessionId.isNotBlank() && sessionId.length <= 256)
        val ciphertextHash = MessageDigest.getInstance("SHA-256")
            .digest(olmEnvelopeJson.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
        val inbox = E2eeIncomingMessageStore(appContext, preferenceFile)
        val previous = inbox.get(accountScope, messageId)
        if (previous != null) {
            check(previous.chatId == chatId && previous.senderUid == senderUid &&
                previous.senderDeviceId == senderDeviceId && previous.sessionId == sessionId &&
                previous.ciphertextSha256 == ciphertextHash) {
                "Incoming message ID was reused with different authenticated ciphertext"
            }
            return previous.plaintext
        }

        val session = readSession(accountScope, sessionId)
        val bundle = readAccountBundle(accountScope)
        val result = JSONObject(NativeE2eeBridge.nativeDecryptOlmMessage(
            session, bundle.getString("pickleKey"), olmEnvelopeJson
        ))
        check(result.getString("sessionId") == sessionId) {
            "Native Olm ratchet returned a different session ID"
        }
        val plaintext = result.getString("plaintext")
        require(plaintext.isNotEmpty() && plaintext.toByteArray(Charsets.UTF_8).size <= 64 * 1024) {
            "Decrypted Olm payload has an invalid text size"
        }
        val incoming = E2eeIncomingMessageStore.IncomingMessage(
            messageId = messageId,
            chatId = chatId,
            senderUid = senderUid,
            senderDeviceId = senderDeviceId,
            sessionId = sessionId,
            ciphertextSha256 = ciphertextHash,
            plaintext = plaintext,
            receivedAtMillis = receivedAtMillis
        )
        saveSession(
            accountScope,
            sessionId,
            result.getString("sessionPickle"),
            incomingMessage = incoming
        )
        return plaintext
    }

    private fun readAccountBundle(scope: String): JSONObject {
        val encoded = preferences.getString(storageKey(scope), null)
            ?: throw IllegalStateException("Olm account is not initialized")
        val outer = JSONObject(String(Base64.decode(encoded, Base64.NO_WRAP), Charsets.UTF_8))
        val blob = KhahishKeyVault.EncryptedBlob(
            outer.getInt("v"),
            Base64.decode(outer.getString("iv"), Base64.NO_WRAP),
            Base64.decode(outer.getString("ct"), Base64.NO_WRAP)
        )
        return JSONObject(String(vault.decrypt(keyAlias(scope), blob, associatedData(scope)), Charsets.UTF_8))
    }

    private fun persistAccountBundle(scope: String, bundle: JSONObject) {
        val editor = preferences.edit()
        stageAccountBundle(editor, scope, bundle)
        check(editor.commit()) {
            "Could not persist encrypted Olm account state"
        }
    }

    /** Adds an encrypted account pickle to a caller-owned atomic editor. */
    private fun stageAccountBundle(
        editor: android.content.SharedPreferences.Editor,
        scope: String,
        bundle: JSONObject
    ) {
        val blob = vault.encrypt(
            keyAlias(scope),
            bundle.toString().toByteArray(Charsets.UTF_8),
            associatedData(scope)
        )
        val outer = JSONObject()
            .put("v", blob.version)
            .put("iv", Base64.encodeToString(blob.iv, Base64.NO_WRAP))
            .put("ct", Base64.encodeToString(blob.ciphertext, Base64.NO_WRAP))
        val encoded = Base64.encodeToString(outer.toString().toByteArray(Charsets.UTF_8), Base64.NO_WRAP)
        editor.putString(storageKey(scope), encoded)
    }

    private fun sessionIndexKey(scope: String) = "sessions_" + digest(scope)
    private fun readSessionIndex(scope: String): Set<String> {
        val raw = preferences.getString(sessionIndexKey(scope), null) ?: return emptySet()
        return JSONArray(raw).let { array -> (0 until array.length()).map { array.getString(it) }.toSet() }
    }
    private fun sessionStorageKey(scope: String, sessionId: String) = "session_" + digest(scope + ":" + sessionId)
    private fun sessionAlias(scope: String, sessionId: String) = "os." + digest(scope + ":" + sessionId).take(60)
    private fun sessionAad(scope: String, sessionId: String) =
        ("khahish:olm-session:1:" + digest(scope) + ":" + digest(sessionId)).toByteArray(Charsets.UTF_8)

    private fun saveSession(
        scope: String,
        sessionId: String,
        encryptedPickle: String,
        peerOwnerUid: String? = null,
        peerDeviceId: String? = null,
        pendingMessage: E2eePendingMessageStore.PendingMessage? = null,
        incomingMessage: E2eeIncomingMessageStore.IncomingMessage? = null,
        updatedAccountBundle: JSONObject? = null
    ) {
        require((peerOwnerUid == null) == (peerDeviceId == null)) {
            "Peer UID and device ID must be supplied together"
        }
        if (peerOwnerUid != null) {
            require(peerOwnerUid.isNotBlank() && peerOwnerUid.length <= 128)
            require(peerDeviceId!!.matches(Regex("^[A-Za-z0-9_-]{8,80}$")))
        }
        val alias = sessionAlias(scope, sessionId)
        val aad = sessionAad(scope, sessionId)
        val blob = vault.encrypt(alias, encryptedPickle.toByteArray(Charsets.UTF_8), aad)
        val outer = JSONObject()
            .put("v", blob.version)
            .put("iv", Base64.encodeToString(blob.iv, Base64.NO_WRAP))
            .put("ct", Base64.encodeToString(blob.ciphertext, Base64.NO_WRAP))
        val value = Base64.encodeToString(outer.toString().toByteArray(Charsets.UTF_8), Base64.NO_WRAP)
        val ids = readSessionIndex(scope) + sessionId
        val index = JSONArray(ids.sorted())
        val editor = preferences.edit()
            .putString(sessionStorageKey(scope, sessionId), value)
            .putString(sessionIndexKey(scope), index.toString())
        if (updatedAccountBundle != null) {
            stageAccountBundle(editor, scope, updatedAccountBundle)
        }
        if (peerOwnerUid != null && peerDeviceId != null) {
            // Session pickle and its peer routing index commit together.
            editor.putString(peerSessionKey(scope, peerOwnerUid, peerDeviceId), sessionId)
        }
        if (pendingMessage != null) {
            // The pending ciphertext record and ratchet pickle share this exact
            // SharedPreferences editor/commit; neither can survive alone.
            val outbox = E2eePendingMessageStore(appContext, preferenceFile)
            check(outbox.stageEnqueue(editor, scope, pendingMessage)) {
                "Pending message ID already exists; refusing to replace ciphertext"
            }
        }
        if (incomingMessage != null) {
            // Persist encrypted local plaintext and the advanced receive ratchet
            // in one commit, preventing duplicate snapshot decrypts after crashes.
            val inbox = E2eeIncomingMessageStore(appContext, preferenceFile)
            check(inbox.stageStore(editor, scope, incomingMessage)) {
                "Incoming message ID already exists; refusing to advance ratchet again"
            }
        }
        check(editor.commit()) { "Could not persist encrypted Olm session and message state" }
    }

    /** Returns the durable outbound session bound to this exact peer device. */
    @Synchronized
    fun findOutboundSession(accountScope: String, peerOwnerUid: String, peerDeviceId: String): String? {
        validateScope(accountScope)
        require(peerOwnerUid.isNotBlank() && peerOwnerUid.length <= 128)
        require(peerDeviceId.matches(Regex("^[A-Za-z0-9_-]{8,80}$")))
        val id = preferences.getString(peerSessionKey(accountScope, peerOwnerUid, peerDeviceId), null)
            ?: return null
        // Do not return a stale index that points at a missing session pickle.
        if (!preferences.contains(sessionStorageKey(accountScope, id))) return null
        return id
    }

    private fun peerSessionKey(scope: String, peerUid: String, peerDeviceId: String) =
        "peer_session_" + digest(scope) + "_" + digest("$peerUid:$peerDeviceId")

    private fun readSession(scope: String, sessionId: String): String {
        val encoded = preferences.getString(sessionStorageKey(scope, sessionId), null)
            ?: throw IllegalStateException("Olm session is unavailable; refusing plaintext fallback")
        val outer = JSONObject(String(Base64.decode(encoded, Base64.NO_WRAP), Charsets.UTF_8))
        val blob = KhahishKeyVault.EncryptedBlob(
            outer.getInt("v"),
            Base64.decode(outer.getString("iv"), Base64.NO_WRAP),
            Base64.decode(outer.getString("ct"), Base64.NO_WRAP)
        )
        return String(vault.decrypt(sessionAlias(scope, sessionId), blob, sessionAad(scope, sessionId)), Charsets.UTF_8)
    }

    private fun parseIdentity(json: String): Identity {
        val value = JSONObject(json)
        return Identity(value.getString("curve25519"), value.getString("ed25519"))
    }

    private fun storageKey(scope: String) = "account_" + digest(scope)
    private fun keyAlias(scope: String) = "olm." + digest(scope).take(60)
    private fun associatedData(scope: String) =
        ("khahish:olm-account:" + BUNDLE_SCHEMA + ":" + digest(scope)).toByteArray(Charsets.UTF_8)

    private fun digest(value: String): String = MessageDigest.getInstance("SHA-256")
        .digest(value.toByteArray(Charsets.UTF_8))
        .joinToString("") { String.format("%02x", it) }

    private fun validateScope(scope: String) {
        require(scope.isNotBlank() && scope.length <= 256) { "Invalid local account scope" }
    }

    private companion object {
        const val BUNDLE_SCHEMA = 1
    }
}
