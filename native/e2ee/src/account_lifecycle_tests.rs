//! Host-runnable contract tests for vodozemac account lifecycle.
//!
//! Test-only pickle keys are fixed fixtures. Production keys must be generated
//! and protected by the Android app's keystore-backed key vault; never reuse
//! these fixture values in the application.

#[cfg(test)]
mod tests {
    use vodozemac::olm::{Account, AccountPickle};

    const TEST_PICKLE_KEY: [u8; 32] = [0xA5; 32];

    #[test]
    fn account_identity_and_prekeys_survive_encrypted_pickle_roundtrip() {
        let mut account = Account::new();
        let identity_before = account.identity_keys();

        let generated = account.generate_one_time_keys(8);
        assert_eq!(generated.created.len(), 8);
        assert_eq!(account.stored_one_time_key_count(), 8);

        account.generate_fallback_key();
        assert_eq!(account.fallback_key().len(), 1);

        let encrypted_pickle = account.pickle().encrypt(&TEST_PICKLE_KEY);
        assert!(!encrypted_pickle.is_empty());

        let restored_pickle =
            AccountPickle::from_encrypted(&encrypted_pickle, &TEST_PICKLE_KEY)
                .expect("valid account pickle decrypts");
        let restored: Account = restored_pickle.into();

        assert_eq!(restored.identity_keys(), identity_before);
        assert_eq!(restored.stored_one_time_key_count(), 8);
        assert_eq!(restored.one_time_keys().len(), 8);
        assert_eq!(restored.fallback_key().len(), 1);
    }

    #[test]
    fn account_pickle_rejects_wrong_key() {
        let account = Account::new();
        let encrypted_pickle = account.pickle().encrypt(&TEST_PICKLE_KEY);
        let wrong_key = [0x5A; 32];

        assert!(AccountPickle::from_encrypted(&encrypted_pickle, &wrong_key).is_err());
    }
}
