## Current implementation status (2026-12-06)

The following gated Phase 1 text path has now been connected behind the chat document's explicit `e2eeEnabled` flag:

- Composer routes eligible one-to-one text through the Olm repository; it refuses plaintext fallback when the flag is set.
- Incoming ciphertext is authenticated/decrypted through the E2EE listener path; local message copies are encrypted at rest.
- The sender's encrypted outbox stores the exact envelope and retry re-uploads that same ciphertext; sender-local history is reconstructed from its protected local cache.
- Generic chat preview and push routing avoid message-body text. Disappearing-message expiry is carried into the ciphertext document and expired local copies are removed.
- Plaintext reply excerpts, forwarding/editing of encrypted messages, and media attachments are intentionally blocked for encrypted chats until their secure implementations are complete. The media picker/send path and durable media worker both refuse upload for an E2EE-enabled chat; this prevents accidental plaintext attachment delivery.
- Current CI is green for Android APK compilation, Firestore rules tests, native Olm host lifecycle tests, and the configured Android JNI ABIs.

**Still blocking merge/activation:** multi-device recipient fan-out and secure retry reconciliation need further validation; full search/privacy audit, identity/key-loss recovery, receipt lifecycle, backup/export handling, push-worker verification, adversarial protocol tests and real-device two-account/offline testing remain. Keep the feature disabled for normal chats and do not treat green CI alone as production-ready E2EE.
# E2EE Phase 1 — One-to-One Text Messaging

Status: protocol foundation in progress. **End-to-end encryption is not active in Khahish yet.** This document is not a claim that messages are encrypted.

## Native protocol adapter progress (not yet enabled)

- Pinned vodozemac Olm account creation/restoration and encrypted account pickle.
- Android Keystore-wrapped local account bundle and per-session pickle persistence, scoped with authenticated associated data; deleting the account removes indexed session records and their Keystore aliases.
- JNI operations now create an outbound Olm pre-key message, accept an inbound pre-key message (including local OTK consumption), and decrypt an established-session message. The native adapter returns the advanced session pickle; Android storage commits it before returning plaintext/ciphertext to its caller. A new adapter exports the public identity + sorted unpublished OTKs + fallback key as an exact compact JSON payload signed by the account Ed25519 key; Android can request this payload without exposing private account material.
- Host tests cover two-party Olm handshake, canonical serde envelope roundtrip, reply decryption, encrypted session-pickle restoration/ratchet continuity, and wrong-pickle-key rejection.
- The app's current send/listener/Firestore schema is still plaintext and is **not connected** to these adapter methods. Signed device publication/fetch, explicit fingerprint pinning and changed-key re-verification, atomic OTK claim reservations, ciphertext-only envelope validation, and strict encrypted-message create/update rules now exist. Safe OTK replenishment is now implemented: the publisher rotates a signed bundle only after every currently advertised OTK has an atomic claim, and claim transactions re-check the live directory to serialize against rotation. Interrupted publication acknowledgement is retryable. Key-loss recovery, live composer/receiver integration, and E2EE-aware previews, push, search, forwarding, backup/export and offline outbox handling remain incomplete. Therefore E2EE remains disabled and this branch is not ready to merge.

## Existing groundwork inspected

- Android app: Kotlin, Compose, Firebase Authentication, Cloud Firestore; minSdk 24, Java/Kotlin 17.
- `app/src/main/java/com/khahish/app/KhahishKeyVault.kt` provides Android Keystore-backed AES-256-GCM protection for bytes explicitly passed to it. It protects local protocol state only; it is not a messaging protocol and does not encrypt Firestore messages.
- The repository README already marks E2EE as pending and identifies legacy history, media, search, backups and key lifecycle as separate work.

## Phase 1 scope

Implement authenticated, asynchronous E2EE for **one-to-one text messages only**, using an established and independently reviewed protocol implementation. Do not implement a home-grown key agreement or ratchet.

### Protocol/library decision (recorded)

Phase 1 is using the pinned `vodozemac = =0.12.0` Rust crate through the Android JNI bridge, implementing Matrix Olm (one-to-one Double Ratchet). The upstream project is Apache-2.0 and has a published security audit; its protocol implementation is used rather than a home-grown cipher. Native host tests and Android ABI compile checks are required on every change. This decision does not mean the app's chat pipeline is integrated or E2EE enabled.

## Intended client/server boundary

- Generate and hold identity/private/session keys on the user's device.
- Use the existing local key vault to protect serialized protocol state where its API and Android Keystore lifecycle fit; never upload private keys or raw session secrets.
- Publish only protocol-required public identity/prekey material and signatures through an authenticated Firestore key directory. Validate signatures and identity changes; handle one-time-prekey consumption atomically and replenish safely.
- Encrypt before the message enters Firestore or any durable outgoing queue. Decrypt only on the receiving device after protocol authentication succeeds.
- Firestore stores an opaque versioned encrypted envelope plus the minimum routing/receipt fields required by the existing app. No plaintext body, plaintext last-message preview, plaintext push payload, or plaintext server-side search index.
- Keep message IDs, ordering, pending/sent/delivered/seen receipts and offline retries compatible with current behavior. Retries must resend the same ciphertext envelope, not encrypt the same message into a new duplicate.
- Show a clear security/identity-verification state. Identity-key changes must be visible and fail safely; no silent trust reset.

## Proposed envelope (adapter-level; exact protocol serialization belongs to the selected library)

- `encryptionVersion`
- `protocol` / cipher-suite identifier
- `senderDeviceId`
- `sessionId` (opaque)
- `ciphertext` (opaque bytes encoded for Firestore)
- protocol-required authenticated header / initial-session payload

Do not store message plaintext or a hand-rolled nonce/key format in this envelope. Use the library's canonical serialization and authentication.

## Compatibility and non-regression

- Existing unencrypted history remains explicitly legacy/plaintext; do not label it encrypted or silently rewrite it. Provide an explicit, tested migration/transition design before any rollout.
- E2EE must not break chats, message requests, replies, edits, forwards, receipts, offline outbox, search, backup/restore, media, notifications, admin tools or Firebase Spark compatibility.
- Phase 1 does not claim group encryption, encrypted attachments, encrypted backups, multi-device key synchronization, or full-history encryption. These require separate phases.
- Never include message text in logs, crash reports, analytics, push notifications or admin tooling.

## Acceptance gates before enabling or merging

1. Protocol/license decision recorded (pinned vodozemac 0.12.0, Apache-2.0); required Android ABIs verified against minSdk 24 and current toolchain.
2. Protocol state/key persistence and device reinstall/key-loss/recovery behavior designed and tested.
3. Key directory rules and authenticated key publication/retrieval reviewed; no server-trusted plaintext fallback.
4. Two real Android accounts/devices can exchange initial and subsequent encrypted messages while one recipient is offline.
5. Tests cover tampered ciphertext/header, invalid signatures, replay, duplicate/out-of-order delivery, identity-key change, skipped/lost prekeys, reinstall, offline retries and receipt reconciliation.
6. Inspect Firestore documents, FCM payloads, local durable queue, backup exports and logs to verify no plaintext leakage.
7. GitHub Actions build/tests green and real-device regression testing completed before merge or user-facing activation.

## Rollout rule

Keep E2EE behind an explicit, fail-closed feature gate until all acceptance gates pass. If a recipient has no valid key bundle/session, do not silently send plaintext as a fallback. Communicate the incompatibility clearly and preserve the unsent message securely.

## Implementation map from current source (audit commit)

Before changing the live pipeline, the current main-branch code paths have been located:

- **Outgoing message body and reply snippet:** `MainActivity.kt`, `sendChatMessage()` (around line 5606). It currently writes `text` and optional `replyToText` to the message document. Firestore's offline persistence queues that same map, so encryption must happen **before** this write.
- **Chat list preview:** the same function updates chat `lastMessage` with the body for text messages. This must become a generic encrypted-message preview (e.g. "Encrypted message") and must not expose the body.
- **Incoming rendering:** message listener around line 3463 maps Firestore `text` directly to UI `MessageItem.text`. The decrypt/session operation must be asynchronous and per-message, while receipt updates and ordering remain independent of plaintext.
- **Client-side search:** message search around lines 2183 and 2233 searches Firestore `text` and `replyToText`. Server-side plaintext search cannot continue for E2EE; a local decrypted index must be designed with encrypted-at-rest storage, privacy and offline behavior, or search must be explicitly unavailable for encrypted chats.
- **Push delivery:** after message document creation, `KhahishPushClient.notifyMessage(chatId, messageId)` is invoked. Push must carry only a generic notification and opaque IDs; never body text or reply excerpts.
- **Firestore rules:** `firestore.rules` retains a legacy plaintext allowlist that rejects `e2ee: true`, plus a separate strict ciphertext-only Olm create allowlist. Encrypted envelope fields are immutable on update; only receipts, per-user hide/star markers and reactions may change. Rule tests cover plaintext rejection and safe metadata updates.
- **Existing compatibility:** message model, receipts, disappearing messages, message edits/forwards, backup/restore and media paths are not covered by this text-only audit. Each must be explicitly audited and tested before a rollout. The current schema includes historical plaintext, so legacy and encrypted messages need distinct, unambiguous types.

This audit is preparatory—not encryption. The next code change must be made only after a protocol library and licensing/distribution choice are confirmed. The official Signal library is a technically credible candidate but upstream explicitly says third-party use is unsupported and its AGPLv3 license has distribution obligations; this needs a deliberate project decision, not a silent dependency.


## Additional send-path audit (current main)

A focused read of the live `sendChatMessage()` implementation confirms the risk is broader than a Firestore field rename:

- The text/reply snippet is put in the Firestore map **before** `.add(data)`; Firestore's local persistence therefore queues plaintext on-device and then syncs it. Encryption must run before constructing this map, not in a later listener or server function.
- The function immediately calls `completeOnce()` after the write is queued. An asynchronous protocol/session operation must be integrated with the existing pending-message UI carefully; do not mark a message as queued/sent until a valid ciphertext envelope is durably stored.
- On successful message creation, the chat document is updated with `lastMessage`; for text it currently uses the raw body. E2EE must use a constant/generic preview and keep plaintext out of the chat-list document.
- The current push client sends only `chatId` and `messageId` to the authenticated worker. This is a good routing boundary to preserve; the downstream worker/FCM implementation still needs verification that notification text is generic and does not fetch or inject plaintext.
- The project currently targets minSdk 24 / Java 17 and has no Signal/libsignal dependency in Gradle. A protocol adapter cannot be compiled or tested until the exact library, license and supported API are deliberately selected.

**Implementation blocker:** a real protocol library decision is still required. I will not label an AES wrapper or a custom scheme as E2EE, and I will not silently introduce a dependency with licensing/distribution obligations. Until that gate is resolved, this branch remains a safe audit/test foundation and must not be merged as an encryption feature.


## Protocol integration research update (2026-12-05)

A license-compatible candidate now has a clearer status:

- **vodozemac** (Matrix.org) is an actively updated Rust Olm/Megolm implementation under Apache-2.0, and its project reports a Least Authority security audit. This is a stronger license fit than AGPL Signal libraries for the current app.
- **Android integration is not plug-and-play:** the separate `matrix-org/vodozemac-bindings` repository is explicitly marked unmaintained and contains no Android/JNI binding. The core crate is Rust (current main uses Rust edition 2024 and a recent compiler), so adding it to this Kotlin app requires a maintained JNI/UniFFI bridge, native builds for Android ABIs, and a carefully audited adapter. This has not been built or tested in this repository.
- The Matrix Rust SDK has Android/Kotlin integration and E2EE, but adopting its full Matrix client stack into Khahish's Firebase/Firestore messaging architecture would be a major architectural change, not a drop-in crypto dependency.

**Decision and implementation:** the branch now pins vodozemac 0.12.0 behind a project-owned Rust JNI adapter, with Android ABI feasibility CI and protocol host tests. The Kotlin account store, signed bundle verifier, directory publisher/fetcher and Firestore public-device rules are implemented and the latest checks passed. This does not yet connect the live send/listener pipeline; E2EE must remain disabled.


## Execution gate (do not bypass)

This phase is **not active** until all of the following are implemented in the app and proven by CI/device tests:

- A pinned, supported protocol implementation is compiled for every Android ABI shipped by Khahish (arm64-v8a at minimum; include other configured ABIs after inspecting release configuration).
- Kotlin calls the protocol implementation through a maintained, tested JNI/UniFFI boundary; no Kotlin/JCA custom key-agreement or ratchet is permitted.
- A per-account/device identity, signed public bundle and authenticated directory publication/fetch validation are implemented. Private identity/session state remains local and is encrypted with the Android Keystore vault. Stable device registration, explicit first-contact pinning and changed-key re-verification, atomic OTK claim reservation, exhaustion-aware signed-bundle rotation and crash-recoverable publication acknowledgement are implemented. Key-loss recovery and real-device lifecycle validation remain required.
- A versioned ciphertext envelope is produced and consumed by the actual chat composer/listener. The Firestore write map is created only after encryption succeeds; decryption errors render a safe failure state and never fall back to plaintext.
- Chat previews, reply snippets, message edits/forwarding, search, local outbox, push-worker payloads, export/restore, and logs have been reviewed and do not leak plaintext for encrypted conversations.
- Firestore public-device rules and the separate encrypted-message envelope allowlist/legacy compatibility rules are implemented and covered by rule tests. Encrypted-message updates now reject plaintext body/reply injection while preserving safe receipts/reactions.
- CI includes native compilation and protocol adapter tests; two real accounts exchange ciphertext, including offline/retry and tamper cases.

A native protocol bridge, key directory, trust UI, OTK claim/replenishment flow, strict Firestore rules and passing foundation CI are **not** E2EE activation. Actual chat send/receive integration, key-loss recovery and privacy leak audits remain blocking. Keep the feature disabled and do not change the stable branch or claim encrypted delivery.


## First-contact coordinator implementation

`E2eeFirstContactCoordinator.encryptInitialMessage()` now provides a fail-closed coordinator for the initial Olm PreKey message. It requires the current Firebase UID to match the local Olm account scope, rejects self-chat, checks that the recipient fingerprint is already pinned as `TRUSTED` (first-contact and changed-key states both block), atomically claims the exact signed OTK, then creates and durably persists the sender session before returning its ciphertext. The coordinator relies on the existing security dialog to display and explicitly pin the fingerprint before sending. It does not yet connect to `sendChatMessage()` or the listener, and the caller must persist/retry the exact same envelope rather than bootstrap a new session for a retry. This milestone is protocol plumbing only; E2EE remains inactive until full chat-flow integration and privacy/rules/device gates pass.
