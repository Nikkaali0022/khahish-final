use jni::EnvUnowned;
use jni::errors::ThrowRuntimeExAndDefault;
use jni::objects::{JClass, JString};
use jni::sys::jstring;
use vodozemac::olm::{Account, AccountPickle, OlmMessage, Session, SessionConfig, SessionPickle};
use vodozemac::Curve25519PublicKey;

fn key_from_hex(hex: &str) -> Result<[u8; 32], String> {
    if hex.len() != 64 { return Err("Pickle key must be 32 bytes".into()); }
    let mut key = [0u8; 32];
    for (i, slot) in key.iter_mut().enumerate() {
        *slot = u8::from_str_radix(&hex[i * 2..i * 2 + 2], 16)
            .map_err(|_| "Invalid pickle key".to_string())?;
    }
    Ok(key)
}
fn jstr<'a>(env: &mut jni::Env<'a>, value: String) -> jni::errors::Result<jstring> {
    Ok(JString::from_str(env, &value)?.into_raw())
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_khahish_app_crypto_NativeE2eeBridge_nativeCreateOutboundSession<'caller>(
    mut unowned_env: EnvUnowned<'caller>, _class: JClass<'caller>,
    account_pickle: JString<'caller>, pickle_key_hex: JString<'caller>,
    peer_curve_key: JString<'caller>, peer_one_time_key: JString<'caller>,
    plaintext: JString<'caller>,
) -> jstring {
    unowned_env.with_env(|env| -> jni::errors::Result<jstring> {
        let pickle_text = account_pickle.try_to_string(env)?;
        let key_text = pickle_key_hex.try_to_string(env)?;
        let peer_curve = peer_curve_key.try_to_string(env)?;
        let peer_otk = peer_one_time_key.try_to_string(env)?;
        let clear = plaintext.try_to_string(env)?;
        let key = key_from_hex(&key_text).map_err(|_| jni::errors::Error::JavaException)?;
        let account: Account = AccountPickle::from_encrypted(&pickle_text, &key)
            .map_err(|_| jni::errors::Error::JavaException)?.into();
        let curve = Curve25519PublicKey::from_base64(&peer_curve)
            .map_err(|_| jni::errors::Error::JavaException)?;
        let otk = Curve25519PublicKey::from_base64(&peer_otk)
            .map_err(|_| jni::errors::Error::JavaException)?;
        let mut session = account.create_outbound_session(SessionConfig::version_1(), curve, otk)
            .map_err(|_| jni::errors::Error::JavaException)?;
        let message = session.encrypt(clear.as_bytes())
            .map_err(|_| jni::errors::Error::JavaException)?;
        let envelope = serde_json::to_string(&message)
            .map_err(|_| jni::errors::Error::JavaException)?;
        let response = serde_json::json!({
            "sessionId": session.session_id(),
            "message": envelope,
            "sessionPickle": session.pickle().encrypt(&key)
        }).to_string();
        jstr(env, response)
    }).resolve::<ThrowRuntimeExAndDefault>()
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_khahish_app_crypto_NativeE2eeBridge_nativeAcceptPreKeyMessage<'caller>(
    mut unowned_env: EnvUnowned<'caller>, _class: JClass<'caller>,
    account_pickle: JString<'caller>, pickle_key_hex: JString<'caller>,
    expected_peer_curve_key: JString<'caller>, envelope_json: JString<'caller>,
) -> jstring {
    unowned_env.with_env(|env| -> jni::errors::Result<jstring> {
        let pickle_text = account_pickle.try_to_string(env)?;
        let key_text = pickle_key_hex.try_to_string(env)?;
        let peer_text = expected_peer_curve_key.try_to_string(env)?;
        let wire = envelope_json.try_to_string(env)?;
        let key = key_from_hex(&key_text).map_err(|_| jni::errors::Error::JavaException)?;
        let mut account: Account = AccountPickle::from_encrypted(&pickle_text, &key)
            .map_err(|_| jni::errors::Error::JavaException)?.into();
        let peer = Curve25519PublicKey::from_base64(&peer_text)
            .map_err(|_| jni::errors::Error::JavaException)?;
        let message: OlmMessage = serde_json::from_str(&wire)
            .map_err(|_| jni::errors::Error::JavaException)?;
        let prekey = match message {
            OlmMessage::PreKey(value) => value,
            OlmMessage::Normal(_) => return Err(jni::errors::Error::JavaException),
        };
        let result = account.create_inbound_session(SessionConfig::version_1(), peer, &prekey)
            .map_err(|_| jni::errors::Error::JavaException)?;
        let plaintext = String::from_utf8(result.plaintext)
            .map_err(|_| jni::errors::Error::JavaException)?;
        let response = serde_json::json!({
            "sessionId": result.session.session_id(),
            "plaintext": plaintext,
            "sessionPickle": result.session.pickle().encrypt(&key),
            "accountPickle": account.pickle().encrypt(&key)
        }).to_string();
        jstr(env, response)
    }).resolve::<ThrowRuntimeExAndDefault>()
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_khahish_app_crypto_NativeE2eeBridge_nativeEncryptOlmMessage<'caller>(
    mut unowned_env: EnvUnowned<'caller>, _class: JClass<'caller>,
    session_pickle: JString<'caller>, pickle_key_hex: JString<'caller>,
    plaintext: JString<'caller>,
) -> jstring {
    unowned_env.with_env(|env| -> jni::errors::Result<jstring> {
        let pickle_text = session_pickle.try_to_string(env)?;
        let key_text = pickle_key_hex.try_to_string(env)?;
        let clear = plaintext.try_to_string(env)?;
        let key = key_from_hex(&key_text).map_err(|_| jni::errors::Error::JavaException)?;
        let pickle = SessionPickle::from_encrypted(&pickle_text, &key)
            .map_err(|_| jni::errors::Error::JavaException)?;
        let mut session: Session = pickle.into();
        let message = session.encrypt(clear.as_bytes())
            .map_err(|_| jni::errors::Error::JavaException)?;
        let envelope = serde_json::to_string(&message)
            .map_err(|_| jni::errors::Error::JavaException)?;
        let response = serde_json::json!({
            "sessionId": session.session_id(),
            "message": envelope,
            "sessionPickle": session.pickle().encrypt(&key)
        }).to_string();
        jstr(env, response)
    }).resolve::<ThrowRuntimeExAndDefault>()
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_khahish_app_crypto_NativeE2eeBridge_nativeDecryptOlmMessage<'caller>(
    mut unowned_env: EnvUnowned<'caller>, _class: JClass<'caller>,
    session_pickle: JString<'caller>, pickle_key_hex: JString<'caller>,
    envelope_json: JString<'caller>,
) -> jstring {
    unowned_env.with_env(|env| -> jni::errors::Result<jstring> {
        let pickle_text = session_pickle.try_to_string(env)?;
        let key_text = pickle_key_hex.try_to_string(env)?;
        let wire = envelope_json.try_to_string(env)?;
        let key = key_from_hex(&key_text).map_err(|_| jni::errors::Error::JavaException)?;
        let pickle = SessionPickle::from_encrypted(&pickle_text, &key)
            .map_err(|_| jni::errors::Error::JavaException)?;
        let mut session: Session = pickle.into();
        let message: OlmMessage = serde_json::from_str(&wire)
            .map_err(|_| jni::errors::Error::JavaException)?;
        let plaintext = session.decrypt(&message)
            .map_err(|_| jni::errors::Error::JavaException)?;
        let plaintext = String::from_utf8(plaintext)
            .map_err(|_| jni::errors::Error::JavaException)?;
        let response = serde_json::json!({
            "sessionId": session.session_id(),
            "plaintext": plaintext,
            "sessionPickle": session.pickle().encrypt(&key)
        }).to_string();
        jstr(env, response)
    }).resolve::<ThrowRuntimeExAndDefault>()
}
