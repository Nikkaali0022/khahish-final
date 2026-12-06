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

    #[test]
    fn publication_state_only_changes_after_explicit_mark_and_keeps_private_keys() {
        let mut account = Account::new();
        account.generate_one_time_keys(8);
        account.generate_fallback_key();

        // Before the server confirms publication, all generated public keys
        // are returned for upload and remain unpublished in the local pickle.
        assert_eq!(account.one_time_keys().len(), 8);
        assert_eq!(account.fallback_key().len(), 1);

        let first_pickle = account.pickle().encrypt(&TEST_PICKLE_KEY);
        let restored: Account = AccountPickle::from_encrypted(
            &first_pickle, &TEST_PICKLE_KEY
        ).expect("pre-publication state roundtrips").into();
        assert_eq!(restored.one_time_keys().len(), 8);
        assert_eq!(restored.fallback_key().len(), 1);

        // Only the caller's post-server-ack action marks keys published.
        account.mark_keys_as_published();
        assert!(account.one_time_keys().is_empty());
        assert!(account.fallback_key().is_empty());
        assert_eq!(account.stored_one_time_key_count(), 8);

        let published_pickle = account.pickle().encrypt(&TEST_PICKLE_KEY);
        let restored: Account = AccountPickle::from_encrypted(
            &published_pickle, &TEST_PICKLE_KEY
        ).expect("published state roundtrips").into();
        assert!(restored.one_time_keys().is_empty());
        assert_eq!(restored.stored_one_time_key_count(), 8);

        // Replenishment creates a distinct unpublished batch without
        // re-advertising the already-published keys.
        account.generate_one_time_keys(4);
        assert_eq!(account.one_time_keys().len(), 4);
        assert_eq!(account.stored_one_time_key_count(), 12);
    }

    #[test]
    fn otk_pool_replenishment_is_idempotent_and_survives_pickle() {
        let mut account = Account::new();
        account.generate_one_time_keys(3);
        assert_eq!(account.stored_one_time_key_count(), 3);

        // Top up to a target pool size; the operation must not over-generate.
        account.generate_one_time_keys(5 - account.stored_one_time_key_count());
        assert_eq!(account.stored_one_time_key_count(), 5);
        assert_eq!(account.one_time_keys().len(), 5);

        // Running the same target calculation again is a no-op.
        let missing = 5usize.saturating_sub(account.stored_one_time_key_count());
        if missing > 0 {
            account.generate_one_time_keys(missing);
        }
        assert_eq!(account.stored_one_time_key_count(), 5);

        let encrypted_pickle = account.pickle().encrypt(&TEST_PICKLE_KEY);
        let restored: Account = AccountPickle::from_encrypted(
            &encrypted_pickle, &TEST_PICKLE_KEY
        ).expect("replenished pool persists").into();
        assert_eq!(restored.stored_one_time_key_count(), 5);
        assert_eq!(restored.one_time_keys().len(), 5);
    }

}
