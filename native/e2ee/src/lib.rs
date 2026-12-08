use jni::EnvUnowned;
use jni::errors::ThrowRuntimeExAndDefault;
use jni::objects::JClass;
use jni::objects::JString;
use jni::sys::jstring;

/// JNI load smoke test only; no message encryption or session is implemented.
#[unsafe(no_mangle)]
pub extern "system" fn Java_com_khahish_app_crypto_NativeE2eeBridge_nativeBuildInfo<'caller>(
    mut unowned_env: EnvUnowned<'caller>,
    _class: JClass<'caller>,
) -> jstring {
    unowned_env
        .with_env(|env| -> jni::errors::Result<jstring> {
            let message = JString::from_str(
                env,
                "Khahish native E2EE feasibility build; encryption inactive",
            )?;
            Ok(message.into_raw())
        })
        .resolve::<ThrowRuntimeExAndDefault>()
}

#[cfg(test)]
mod account_lifecycle_tests;
#[cfg(test)]
mod session_lifecycle_tests;
mod jni_account;
mod jni_session;
