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
}
