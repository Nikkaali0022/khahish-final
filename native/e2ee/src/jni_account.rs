//! JNI boundary for creating and restoring a single vodozemac Olm account.
//! The caller must encrypt the returned pickle with Android Keystore before persistence.
use jni::EnvUnowned;
use jni::errors::ThrowRuntimeExAndDefault;
use jni::objects::{JClass, JString};
use jni::sys::jstring;
use vodozemac::olm::{Account, AccountPickle};

fn parse_pickle_key(hex: &str) -> Result<[u8; 32], String> {
    if hex.len() != 64 { return Err("Pickle key must be 32 bytes encoded as 64 hex characters".into()); }
    let mut key = [0u8; 32];
    for (i, slot) in key.iter_mut().enumerate() {
        *slot = u8::from_str_radix(&hex[i * 2..i * 2 + 2], 16)
            .map_err(|_| "Invalid pickle key encoding".to_string())?;
    }
    Ok(key)
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_khahish_app_crypto_NativeE2eeBridge_nativeCreateAccount<'caller>(
    mut unowned_env: EnvUnowned<'caller>, _class: JClass<'caller>, key_hex: JString<'caller>,
) -> jstring {
    unowned_env.with_env(|env| -> jni::errors::Result<jstring> {
        let key_text = key_hex.try_to_string(env)?;
        let key = parse_pickle_key(&key_text).map_err(|e| jni::errors::Error::JavaException)?;
        let mut account = Account::new();
        account.generate_one_time_keys(8);
        account.generate_fallback_key();
        let pickle = account.pickle().encrypt(&key);
        let result = JString::from_str(env, &pickle)?;
        Ok(result.into_raw())
    }).resolve::<ThrowRuntimeExAndDefault>()
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_khahish_app_crypto_NativeE2eeBridge_nativeRestoreAccountIdentity<'caller>(
    mut unowned_env: EnvUnowned<'caller>, _class: JClass<'caller>,
    encrypted_pickle: JString<'caller>, key_hex: JString<'caller>,
) -> jstring {
    unowned_env.with_env(|env| -> jni::errors::Result<jstring> {
        let pickle_text = encrypted_pickle.try_to_string(env)?;
        let key_text = key_hex.try_to_string(env)?;
        let key = parse_pickle_key(&key_text).map_err(|_| jni::errors::Error::JavaException)?;
        let pickle = AccountPickle::from_encrypted(&pickle_text, &key)
            .map_err(|_| jni::errors::Error::JavaException)?;
        let account: Account = pickle.into();
        let identity = account.identity_keys();
        let json = format!("{{\"curve25519\":\"{}\",\"ed25519\":\"{}\"}}",
            identity.curve25519.to_base64(), identity.ed25519.to_base64());
        let result = JString::from_str(env, &json)?;
        Ok(result.into_raw())
    }).resolve::<ThrowRuntimeExAndDefault>()
}
