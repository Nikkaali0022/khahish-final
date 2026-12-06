package com.khahish.app.crypto

/**
 * JNI entry points for the pinned vodozemac Olm account.
 * Account pickle returned here is sensitive: encrypt it with KhahishKeyVault
 * before writing to persistent storage. This API does not encrypt chat messages.
 */
object NativeE2eeBridge {
    init { System.loadLibrary("khahish_e2ee") }

    external fun nativeBuildInfo(): String
    external fun nativeCreateAccount(pickleKeyHex: String): String
    external fun nativeRestoreAccountIdentity(encryptedPickle: String, pickleKeyHex: String): String
    external fun nativeExportSignedKeyBundle(encryptedPickle: String, pickleKeyHex: String, ownerUid: String, deviceId: String): String
    external fun nativeEnsureOneTimeKeys(encryptedPickle: String, pickleKeyHex: String, targetCount: Int): String
    external fun nativeMarkKeysAsPublished(encryptedPickle: String, pickleKeyHex: String): String
    external fun nativeVerifyEd25519Signature(publicKey: String, payload: String, signature: String): Boolean

    // Serialized Olm envelope and encrypted pickles are protocol state, not app-level plaintext storage.
    external fun nativeCreateOutboundSession(accountPickle: String, pickleKeyHex: String, peerCurveKey: String, peerOneTimeKey: String, plaintext: String): String
    external fun nativeAcceptPreKeyMessage(accountPickle: String, pickleKeyHex: String, expectedPeerCurveKey: String, envelopeJson: String): String
    external fun nativeEncryptOlmMessage(sessionPickle: String, pickleKeyHex: String, plaintext: String): String
    external fun nativeDecryptOlmMessage(sessionPickle: String, pickleKeyHex: String, envelopeJson: String): String
}
