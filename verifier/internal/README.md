# Maintaining the Android verifier

ScreenStream’s PlayStore pilot exercises token issuance and local signing. No streaming mode uses the token or proof. Only a service can grant access.

**On this page**

- [PlayStore pilot](#playstore-pilot)
- [Service integration](#service-integration)
  - [Sign a proof for a service](#sign-a-proof-for-a-service)
  - [Encode proof fields](#encode-proof-fields)
- [Recovery](#recovery)
  - [Handle late replies](#handle-late-replies)
  - [Replace the client key pair](#replace-the-client-key-pair)
- [Issuance](#issuance)
  - [Client key pair](#client-key-pair)
  - [Deadlines and token lifetime](#deadlines-and-token-lifetime)
  - [HTTP retries and replies](#http-retries-and-replies)
  - [Diagnostics](#diagnostics)

## PlayStore pilot

A blank issuer disables the pilot. Otherwise the issuer must trust the installed app’s package and signing certificate. App review and process-wide TLS provider installation are independent of the pilot.

On Android 11 and earlier, the app starts installing the Google Play services security provider at process startup. Only the pilot waits. Other SDKs may create TLS clients before installation finishes. If installation fails, the app skips the pilot for the rest of the process.

Once the activity resumes and the provider is ready, the first call with a nonblank issuer consumes the process’s only attempt, even on configuration failure. The pilot survives activity recreation. It calls `prefetchToken()` once and leaves retries to the client. On success, it signs a fresh local challenge and discards the proof without requesting admission.

The pilot reports at most one failure and no successes. Neither silence nor aggregate issuer metrics confirm local signing on a device.

## Service integration

When adding a service integration, supply a trusted [issuer origin](https://github.com/dkrivoruchko/ScreenStreamVerifier/blob/main/contracts/v1/README.md#issuers) and the issuer’s Play Integrity project number.

On Android 11 and earlier, wait for TLS provider installation before creating the verifier. An HTTP client created too early can retain the old provider. If installation fails, skip prefetch and defer verification until the process restarts.

### Sign a proof for a service

1. Share one `Verifier` per process. Prefetch silently on foreground entry.
2. Even after prefetch, call `withTimeoutOrNull(remainingTime) { verifier.acquireToken() }` for each explicit request. On timeout, defer without requesting a challenge. Shared issuance continues.
3. With a token, record the intended service, operation and context before requesting a challenge. Authenticate the service independently. Check every returned field, including nested values and types, against local intent. Require a fresh 32-byte challenge. Stop on any mismatch.
4. Build the fields locally. Call `token.prove(fields)` once per challenge. After failure or cancellation, request a fresh challenge for the next attempt.
5. Send the [admission package](https://github.com/dkrivoruchko/ScreenStreamVerifier/blob/main/contracts/v1/03-admission.md#admission-package) once over HTTPS without early data. The service enforces single use and a 30-second lifetime from challenge creation.

Keep tokens, Play evidence, service fields and proof packages out of logs, URLs and persistent storage. Never use the public key or its thumbprint for tracking.

### Encode proof fields

Never pass a received object directly to `prove`. If the intended resource ID is `"9007199254740993"`, reject both `"9007199254740992"` and a JSON number.

Android writes `v`, `aud`, the supplied fields in iteration order, then `ath`. Apply the [Android encoding rules](https://github.com/dkrivoruchko/ScreenStreamVerifier/blob/main/contracts/v1/03-admission.md#proof) at every depth. Before suspension, the client validates and encodes the fields and reserves space for the current key’s signature within the 8 KiB proof.

## Recovery

### Handle late replies

Report verifier rejections on the signed result you sent. Reporting expiry or revocation discards only that token. Keep the token on a service policy refusal or an unavailable decision. Never retry a denial automatically.

Issuance denial blocks new prefetch requests until issuance succeeds. If prefetch stops after a late admission denial, check whether the denied token was the latest one on the current key. Admission denial has the same effect only for that token, even after expiry or eviction. Late reports cannot invalidate a successor. Explicit requests can still start issuance.

### Replace the client key pair

A verifier rejection never calls for key replacement. If you suspect compromise, call `replaceClientKeyPair()` and discard old tokens and proofs. The client retires the pair before deletion. Failed replacement blocks signing across clients until explicit replacement succeeds or the process ends. If deletion failed, the old pair may work after restart.

- **Replacement while waiting for Play** can cause issuance to return `SigningUnavailable` even to callers that joined after replacement.
- **Replacement during a POST** makes the client discard a credential for the retired pair. While the new pair remains current, callers that joined after replacement can reuse a cached token or share the first subsequent issuance, even if it finished before they resumed. A late POST failure still follows normal retry and denial rules.

## Issuance

### Client key pair

Keep one pair per installation across renewals and OS updates. Recheck it on first use in each process and on first use after a year. Reuse cached public key data only when the encoded key still matches byte for byte.

1. Prefer ML-DSA-65 on Android devices with API 37 or later and TEE KeyMint 5 or later. Otherwise use P-256 with ES256. Verify a trial signature before activating a pair.
2. Only the process that generated an unused ML-DSA-65 candidate can replace it with P-256 after confirmed incompatibility. Preserve it on temporary failure. Never downgrade an active or unrecognized stored pair.
3. If an entry appears absent, reopen Keystore and check again. A partial read or a nontransient error alone cannot establish loss. On confirmed permanent loss, retire the pair before deletion. Report deletion errors. A later issuance can recover.

Keystore errors end the attempt. Never retry proof signing automatically or send an unsigned request.

### Deadlines and token lifetime

Measure elapsed time including deep sleep. Ignore late Play results and errors. If 100 seconds or more have elapsed since the Play token request, discard the evidence and retry only within the existing budget. This reserves the 20-second POST timeout within the issuer’s 120-second freshness window. Evidence can still expire in transit.

Cache the exact credential in memory. Count `expiresIn` from the start of the POST. This timer guides local renewal. The issuer enforces expiry.

### HTTP retries and replies

Disable redirects and automatic connection retries. A one-shot body prevents an immediate replay on HTTP 503 with `Retry-After: 0`. Each [issuance retry](https://github.com/dkrivoruchko/ScreenStreamVerifier/blob/main/contracts/v1/02-issuance.md#acquisition-and-renewal) needs a fresh request ID, Play token and signature.

Read only HTTP 200 and 403 bodies. Limit decoded replies to 9 KiB and check every visible `Content-Length`. Transparent gzip decoding removes the compressed length. Reject unknown or duplicate fields and malformed credentials.

| Response | Action |
| --- | --- |
| Valid HTTP 403 `denied` | Block new prefetch requests. |
| Invalid or incomplete HTTP 403 | Defer without recording denial or retrying. |
| Malformed HTTP 200 or HTTP 200 read failure with `ProtocolException` | Defer without retrying. |
| Transient I/O error, timeout or `SSLProtocolException` while reading HTTP 200, or any HTTP 429 or 5xx | Retry within the shared budget. |

### Diagnostics

The issuance worker calls `onFailure` outside the state lock once after a failed issuance, even if every caller stopped waiting. Joining an issuance, using the cache or blocking prefetch produces no extra report. Check proof results separately. Keep original exceptions, messages and request or response data out of diagnostics.
