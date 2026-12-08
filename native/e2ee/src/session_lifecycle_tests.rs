//! Host tests proving vodozemac Olm session establishment, ratchet continuity,
//! and encrypted session-state restoration. Test keys are fixed fixtures only.

use vodozemac::olm::{Account, OlmMessage, Session, SessionConfig, SessionPickle};

const PICKLE_KEY: [u8; 32] = [0x3C; 32];

#[test]
fn two_accounts_establish_olm_and_resume_ratchet_after_pickle_restore() {
    let alice = Account::new();
    let mut bob = Account::new();
    bob.generate_one_time_keys(1);
    let bob_otk = *bob.one_time_keys().values().next().expect("Bob publishes an OTK");

    let mut alice_session = alice
        .create_outbound_session(
            SessionConfig::version_1(),
            bob.curve25519_key(),
            bob_otk,
        )
        .expect("Alice creates outbound Olm session");

    let first = alice_session.encrypt("phase-one handshake").expect("encrypt");
    // Exercise the same serde envelope transport will persist; do not invent a custom cipher format.
    let wire_json = serde_json::to_string(&first).expect("Olm message serializes");
    let received: OlmMessage = serde_json::from_str(&wire_json).expect("Olm message deserializes");
    let prekey = match received {
        OlmMessage::PreKey(message) => message,
        OlmMessage::Normal(_) => panic!("initial Olm message must be a pre-key message"),
    };
    let inbound = bob
        .create_inbound_session(
            SessionConfig::version_1(),
            alice.curve25519_key(),
            &prekey,
        )
        .expect("Bob authenticates and creates matching session");
    let mut bob_session = inbound.session;

    assert_eq!(alice_session.session_id(), bob_session.session_id());
    assert_eq!(inbound.plaintext, b"phase-one handshake");

    let reply = bob_session.encrypt("authenticated reply").expect("encrypt reply").into();
    assert_eq!(
        alice_session.decrypt(&reply).expect("Alice decrypts reply"),
        b"authenticated reply"
    );

    let saved = bob_session.pickle().encrypt(&PICKLE_KEY);
    let restored_pickle =
        SessionPickle::from_encrypted(&saved, &PICKLE_KEY).expect("session pickle decrypts");
    let mut restored_bob: Session = restored_pickle.into();
    assert_eq!(restored_bob.session_id(), bob_session.session_id());

    let resumed = restored_bob
        .encrypt("ratchet resumed after secure persistence")
        .expect("restored session encrypts")
        .into();
    assert_eq!(
        alice_session.decrypt(&resumed).expect("Alice decrypts after restore"),
        b"ratchet resumed after secure persistence"
    );
}

#[test]
fn session_pickle_rejects_wrong_local_key() {
    let account = Account::new();
    let mut peer = Account::new();
    peer.generate_one_time_keys(1);
    let key = *peer.one_time_keys().values().next().unwrap();
    let session = account
        .create_outbound_session(SessionConfig::version_1(), peer.curve25519_key(), key)
        .expect("create session");
    let encrypted = session.pickle().encrypt(&PICKLE_KEY);
    assert!(SessionPickle::from_encrypted(&encrypted, &[0xC7; 32]).is_err());
}


#[test]
fn identity_signature_verifies_exact_bundle_bytes_and_rejects_tampering() {
    let account = Account::new();
    let payload = br#"{"algorithm":"m.olm.v1","ownerUid":"firebase-user-123","deviceId":"khahish-device-01","curve25519":"fixture","ed25519":"fixture","oneTimeKeys":[],"fallbackKey":null}"#;
    let signature = account.sign(payload);
    let identity = account.identity_keys();
    assert!(identity.ed25519.verify(payload, &signature).is_ok());
    let changed = br#"{"algorithm":"m.olm.v1","ownerUid":"firebase-user-123","deviceId":"khahish-device-01","curve25519":"changed","ed25519":"fixture","oneTimeKeys":[],"fallbackKey":null}"#;
    assert!(identity.ed25519.verify(changed, &signature).is_err());
    let changed_owner = br#"{"algorithm":"m.olm.v1","ownerUid":"other-user","deviceId":"khahish-device-01","curve25519":"fixture","ed25519":"fixture","oneTimeKeys":[],"fallbackKey":null}"#;
    assert!(identity.ed25519.verify(changed_owner, &signature).is_err());
    let changed_device = br#"{"algorithm":"m.olm.v1","ownerUid":"firebase-user-123","deviceId":"different-device","curve25519":"fixture","ed25519":"fixture","oneTimeKeys":[],"fallbackKey":null}"#;
    assert!(identity.ed25519.verify(changed_device, &signature).is_err());
}
