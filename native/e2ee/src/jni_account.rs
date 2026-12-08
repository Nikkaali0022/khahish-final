//! JNI boundary for creating and restoring a single vodozemac Olm account.
//! The caller must encrypt the returned pickle with Android Keystore before persistence.
use jni::EnvUnowned;
use jni::errors::ThrowRuntimeExAndDefault;
use jni::objects::{JClass, JString};
use jni::sys::jint;
use jni::sys::{jboolean, jstring, JNI_FALSE, JNI_TRUE};
use vodozemac::{Ed25519PublicKey, Ed25519Signature};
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

/// Export a deterministic public Olm key bundle with an Ed25519 signature.
/// The caller must publish it only through an authenticated key-directory transaction.
#[unsafe(no_mangle)]
pub extern "system" fn Java_com_khahish_app_crypto_NativeE2eeBridge_nativeExportSignedKeyBundle<'caller>(
    mut unowned_env: EnvUnowned<'caller>, _class: JClass<'caller>,
    encrypted_pickle: JString<'caller>, key_hex: JString<'caller>,
    owner_uid: JString<'caller>, device_id: JString<'caller>,
) -> jstring {
    unowned_env.with_env(|env| -> jni::errors::Result<jstring> {
        let pickle_text = encrypted_pickle.try_to_string(env)?;
        let key_text = key_hex.try_to_string(env)?;
        let owner_uid_text = owner_uid.try_to_string(env)?;
        let device_id_text = device_id.try_to_string(env)?;
        if owner_uid_text.is_empty() || owner_uid_text.len() > 128
            || !owner_uid_text.bytes().all(|b| b.is_ascii_alphanumeric() || b == b'_' || b == b'-')
            || device_id_text.len() < 8 || device_id_text.len() > 80
            || !device_id_text.bytes().all(|b| b.is_ascii_alphanumeric() || b == b'_' || b == b'-') {
            return Err(jni::errors::Error::JavaException);
        }
        let key = parse_pickle_key(&key_text).map_err(|_| jni::errors::Error::JavaException)?;
        let pickle = AccountPickle::from_encrypted(&pickle_text, &key)
            .map_err(|_| jni::errors::Error::JavaException)?;
        let account: Account = pickle.into();
        let identity = account.identity_keys();
        let mut otks: Vec<String> = account.one_time_keys().values()
            .map(|value| value.to_base64()).collect();
        otks.sort();
        let fallback = account.fallback_key().values()
            .next().map(|value| value.to_base64());
        // Sign the exact compact JSON bytes. The server must retain these bytes
        // verbatim and clients must verify them with this bundle's Ed25519 key.
        let payload = serde_json::json!({
            "ownerUid": owner_uid_text,
            "deviceId": device_id_text,
            "curve25519": identity.curve25519.to_base64(),
            "ed25519": identity.ed25519.to_base64(),
            "oneTimeKeys": otks,
            "fallbackKey": fallback,
            "algorithm": "m.olm.v1"
        }).to_string();
        let signature = account.sign(payload.as_bytes()).to_base64();
        let result_json = serde_json::json!({
            "signedPayload": payload,
            "signature": signature
        }).to_string();
        let result = JString::from_str(env, &result_json)?;
        Ok(result.into_raw())
    }).resolve::<ThrowRuntimeExAndDefault>()
}


/// Verify a signature over the exact payload bytes. Invalid input fails closed.
#[unsafe(no_mangle)]
pub extern "system" fn Java_com_khahish_app_crypto_NativeE2eeBridge_nativeVerifyEd25519Signature<'caller>(
    mut unowned_env: EnvUnowned<'caller>, _class: JClass<'caller>,
    public_key: JString<'caller>, payload: JString<'caller>, signature: JString<'caller>,
) -> jboolean {
    unowned_env.with_env(|env| -> jni::errors::Result<jboolean> {
        let key_text = public_key.try_to_string(env)?;
        let payload_text = payload.try_to_string(env)?;
        let signature_text = signature.try_to_string(env)?;
        let valid = match Ed25519PublicKey::from_base64(&key_text) {
            Ok(key) => match Ed25519Signature::from_base64(&signature_text) {
                Ok(sig) => key.verify(payload_text.as_bytes(), &sig).is_ok(),
                Err(_) => false,
            },
            Err(_) => false,
        };
        Ok(if valid { JNI_TRUE } else { JNI_FALSE })
    }).resolve::<ThrowRuntimeExAndDefault>()
}

/// Mark the currently exported one-time/fallback keys as published.
/// Call only after the signed public bundle has been durably accepted by the directory.
#[unsafe(no_mangle)]
pub extern "system" fn Java_com_khahish_app_crypto_NativeE2eeBridge_nativeMarkKeysAsPublished<'caller>(
    mut unowned_env: EnvUnowned<'caller>, _class: JClass<'caller>,
    encrypted_pickle: JString<'caller>, key_hex: JString<'caller>,
) -> jstring {
    unowned_env.with_env(|env| -> jni::errors::Result<jstring> {
        let pickle_text = encrypted_pickle.try_to_string(env)?;
        let key_text = key_hex.try_to_string(env)?;
        let key = parse_pickle_key(&key_text).map_err(|_| jni::errors::Error::JavaException)?;
        let pickle = AccountPickle::from_encrypted(&pickle_text, &key)
            .map_err(|_| jni::errors::Error::JavaException)?;
        let mut account: Account = pickle.into();
        account.mark_keys_as_published();
        let updated_pickle = account.pickle().encrypt(&key);
        let result = JString::from_str(env, &updated_pickle)?;
        Ok(result.into_raw())
    }).resolve::<ThrowRuntimeExAndDefault>()
}

/// Ensure the local account has a bounded pool of stored OTKs.
/// The updated pickle is encrypted with the account pickle key and must still
/// be wrapped by Android Keystore before persistence.
#[unsafe(no_mangle)]
pub extern "system" fn Java_com_khahish_app_crypto_NativeE2eeBridge_nativeEnsureOneTimeKeys<'caller>(
    mut unowned_env: EnvUnowned<'caller>, _class: JClass<'caller>,
    encrypted_pickle: JString<'caller>, key_hex: JString<'caller>, target_count: jint,
) -> jstring {
    unowned_env.with_env(|env| -> jni::errors::Result<jstring> {
        if target_count < 1 || target_count > 100 {
            return Err(jni::errors::Error::JavaException);
        }
        let pickle_text = encrypted_pickle.try_to_string(env)?;
        let key_text = key_hex.try_to_string(env)?;
        let key = parse_pickle_key(&key_text).map_err(|_| jni::errors::Error::JavaException)?;
        let pickle = AccountPickle::from_encrypted(&pickle_text, &key)
            .map_err(|_| jni::errors::Error::JavaException)?;
        let mut account: Account = pickle.into();
        // Refill the server-facing pool based on unpublished keys. Published
        // private OTKs remain in the local account until consumed, so stored
        // count alone would incorrectly prevent replenishment after upload.
        let unpublished_before = account.one_time_keys().len();
        if unpublished_before < target_count as usize {
            account.generate_one_time_keys(target_count as usize - unpublished_before);
        }
        let updated_pickle = account.pickle().encrypt(&key);
        let json = serde_json::json!({
            "pickle": updated_pickle,
            "storedCount": account.stored_one_time_key_count(),
            "unpublishedCount": account.one_time_keys().len()
        }).to_string();
        let result = JString::from_str(env, &json)?;
        Ok(result.into_raw())
    }).resolve::<ThrowRuntimeExAndDefault>()
}
