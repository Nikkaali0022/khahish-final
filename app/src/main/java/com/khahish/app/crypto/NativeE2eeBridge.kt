package com.khahish.app.crypto

/**
 * Native library loading/build smoke bridge.
 *
 * This only verifies that the Rust/JNI library is packaged and callable.
 * It does not encrypt messages or establish E2EE sessions.
 */
object NativeE2eeBridge {
    init {
        System.loadLibrary("khahish_e2ee")
    }

    external fun nativeBuildInfo(): String
}
