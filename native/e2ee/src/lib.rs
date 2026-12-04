use jni::JNIEnv;
use jni::objects::JClass;
use jni::sys::jstring;

/// JNI load smoke test only; no message encryption or session is implemented.
#[unsafe(no_mangle)]
pub extern "system" fn Java_com_khahish_app_crypto_NativeE2eeBridge_nativeBuildInfo(
    mut env: JNIEnv,
    _class: JClass,
) -> jstring {
    let message = env
        .new_string("Khahish native E2EE feasibility build; encryption inactive")
        .expect("JNI string allocation failed");
    message.into_raw()
}
