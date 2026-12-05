# E2EE Public Device Directory — Phase 1 groundwork

This directory is public-key-only groundwork. It does **not** activate message
encryption or establish a trusted contact by itself.

## Path and document

`users/{authenticatedUid}/e2eeDevices/{deviceId}`

Allowed fields only:

- `deviceId`: path-bound client-generated ID, 8–80 URL-safe characters
- `protocol`: exactly `m.olm.v1`
- `signedPayload`: compact exact JSON bytes signed by the Olm Ed25519 identity
- `signature`: base64 Ed25519 signature
- `identityFingerprint`: SHA-256 fingerprint of the identity public keys
- `createdAt`, `updatedAt`: Firestore timestamps

The document must never contain private identity keys, account/session pickles,
pickle keys, message plaintext, or ratchet secrets.

## Rules implemented

- Authenticated clients can read public directory documents.
- Only the matching authenticated UID can create, update, or delete a device.
- Device path and document ID must match.
- Schema is allowlisted and bounded.
- A device's identity fingerprint and creation time cannot be silently changed
  during an update. Register a new device ID for a new identity and require an
  explicit client-side trust/reverification flow.
- OTK claims are stored at `e2eeDevices/{deviceId}/oneTimeKeyClaims/{sha256Hex}`.
  A signed-in claimant can create a claim only once; claims are immutable and
  cannot be deleted/released. The transaction uses a deterministic key ID so
  concurrent claim attempts race on the same document and only one can win.
- Client claim code verifies that the selected OTK is in the cryptographically
  verified bundle. It must also be called only after the local identity-trust
  gate. Firestore rules enforce append-only ownership/path fields, but cannot
  verify the Olm signature or membership of the key in the signed bundle.
- After a signed bundle transaction commits, the client marks the included
  unpublished Olm OTK/fallback material as published in its encrypted account
  pickle. Failed uploads do not mark keys published; native lifecycle tests
  cover the unpublished → published → replenish state transition.
- Server rules validate shape and ownership; they cannot verify Ed25519
  signatures. The client must call `SignedOlmKeyBundle.verify()` on the exact
  signed payload before using any key.

## Not yet implemented

- Public publisher is implemented in `E2eeDeviceDirectory.publishOwnDevice()` and validates the local signature before writing; authenticated key fetch/trust UI and account/device lifecycle integration remain.
- OTK reservation primitive and append-only rules are implemented. Local
  unpublished-key replenishment and post-commit published-state persistence are
  implemented and covered by native lifecycle tests. Still required: wire
  reservation into the full outbound session flow, handle claim conflicts by
  fetching a fresh bundle, and validate the rules with the emulator suite.
- First-contact verification UI, authenticated identity pinning, and identity
  change warnings.
- Actual encryption before the Firestore message/outbox write and recipient
  decryption.
- Rules emulator/unit tests and full security review.

Do not enable E2EE or merge this branch as an E2EE release until these remaining
gates pass. The rules change is intentionally limited to a separate public-key
subcollection and does not alter existing chat/message permissions.
