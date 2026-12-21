# VNC TLS identity

[Maintainer guide](README.md) · [Server certificate](../docs/settings.md#server-certificate) · [Controller](controller.md) · [Listeners](listeners.md) · [Settings](settings.md) · [VNC server](rfb.md) · [Testing](testing.md)

[Ownership](#separate-the-stored-key-loaded-handle-and-connection) · [Key checks](#load-and-check-the-key) · [Replacement](#decide-whether-replacement-is-safe) · [Recovery](#retry-without-blocking-shutdown) · [Verification](#verify-a-change)

If new X509Plain logins fail while an existing viewer still receives updates, check the loaded
handle before replacing the certificate. A temporary Keystore failure can interrupt admission.
Replacing the key changes what viewers must trust.

## Separate the stored key, loaded handle and connection

| Resource | Owner | Lifetime |
| --- | --- | --- |
| Stored signing key and leaf certificate | Android Keystore under the app’s `io.screenstream.vnc.server` alias | Can outlive the mode. The [settings store](settings.md#password-generation-and-edits) holds viewer passwords separately. |
| Loaded handle | [VncTlsIdentity](../src/main/kotlin/io/screenstream/vnc/access/VncTlsIdentity.kt) | Each load that returns a new handle creates a private TLS context and session cache. Retirement is permanent for that handle. |
| Pending handshake | [RfbConnection](../src/main/kotlin/io/screenstream/vnc/server/RfbConnection.kt) | Bound to the original handle. Retirement closes admission even if a replacement immediately loads the same certificate. |
| Admitted viewer | [VNC server](rfb.md#reconfigure-access) | A reload of the same certificate can preserve X509Plain sessions. A different certificate revokes them. Certificate replacement alone leaves VncAuth viewers connected. |

A retired handle can remain in `current` so established viewers keep their listener. The endpoint
can still be bound while [listener readiness](listeners.md#check-listener-readiness) fails.
Check the [network-loss deadline](listeners.md#network-loss-deadline) if a countdown starts.
While a TLS warning is visible, [StreamAccess](../src/main/kotlin/io/screenstream/vnc/ui/main/StreamAccess.kt)
hides the fingerprint and connection hint.

[CertificateDetails](../src/main/kotlin/io/screenstream/vnc/access/CertificateDetails.kt) compares
certificate values. The SHA-256 fingerprint covers the encoded certificate. The `sha256/` pin
covers the encoded public key. PEM carries the certificate. A usable signing key and the validity
dates shown in the editor are separate checks. Expiry alone never triggers automatic renewal.

## Load and check the key

The [controller](../src/main/kotlin/io/screenstream/vnc/VncStreamingModuleController.kt) schedules
Keystore work on IO. Keep `VncTlsIdentity.load` serialized across mode instances. An old controller
can still be finishing while its successor opens the same alias.

1. **Read the entry.** In `readEntry`, look up the key and leaf directly. Return missing only
   when both are absent and the store reports no alias. A partial entry or provider error needs
   separate classification. A null result from a combined lookup can hide a metadata failure.
2. **Check the pair.** Require a non-exportable EC private key and an X.509 leaf with subject and
   issuer `CN=ScreenStream VNC`. Check that the public key uses a 256-bit EC field.
3. **Verify the self-signature.** Treat the legacy empty DER sequence as invalid. For a
   `SignatureException` or `CertificateException` without a cause, require a separate negative
   signature check before declaring the self-signature invalid. An inconclusive provider failure
   must not authorize replacement.
4. **Prove signing.** In `verifySigningKey`, sign the SHA-256 digest of the encoded leaf with the
   Keystore private key and verify the result against the leaf’s public key. A readable certificate
   alone cannot establish this.

### Check a live handle

Before creating a TLS engine, reread the entry and compare the leaf with the handle’s certificate.
Offer supported TLS 1.3 and 1.2 versions in one negotiation. Never retry a failed handshake at a
lower version. After ClientInit, call `verifyCurrentKey()` before opening the encoder viewer.
A resumed TLS session may have skipped signing. [Start](controller.md#from-start-through-cleanup)
requires its own proof before consent.

The [transport](rfb.md#tls-ownership) reports worker failures to `onTlsFailure`. A local key error
can retire the handle. Peer alerts and malformed records must leave it available to other viewers.
A live check can observe a missing entry directly. Only a full load can classify a provider
exception as permanent loss.

## Decide whether replacement is safe

### Automatic creation and replacement

1. In [VncIdentityRecovery](../src/main/kotlin/io/screenstream/vnc/access/VncIdentityRecovery.kt),
   require **two consecutive matching loss observations**. Distinguish missing, invalidated,
   corrupted and invalid self-signature. For the last case, match the certificate fingerprint too.
   An inconclusive result interrupts the sequence. A retry signal in a provider exception’s cause
   chain makes apparent loss inconclusive.
2. In `checkIdentity`, allow automatic replacement under X509Plain only when there is no capture
   attempt or setup edit. VncAuth can provision a missing first key during capture when no setup
   edit owns the configuration. VncAuth Start can proceed while that key is being created.
3. In `load`, **reread under the shared lock**. Return a usable entry found in the meantime.
   Only the same confirmed loss on this read permits generation. Check admission again immediately
   before calling `generateKeyPair()`.
4. Read the new entry back and repeat the certificate and signing checks. Match the stored public
   key to the generated pair. When adopting a load, defer a change to an existing certificate
   during capture or another setup edit. A fresh handle for the same certificate can be adopted.

Generation requests a `secp256r1` signing key and a positive random serial. The certificate starts
one day before generation and spans 365 days. The allowed digests support both a digest supplied
by TLS and SHA-256 self-signing.

### Explicit renewal

The [certificate editor](../src/main/kotlin/io/screenstream/vnc/ui/settings/access/Certificate.kt)
discards confirmation if the certificate or setup editability changes. On admission, reserve setup,
retire the previous handle and clear its right to report failure and any earlier loss evidence.
An explicit renewal bypasses loss confirmation. It still needs admission before generation.

If generation or verification throws an ordinary exception, the write may already have reached
Keystore. While still admitted, perform one recovery read without repeating the write.
Cancellation propagates out of `load`. If the provider cancelled independently and the worker
is still active, the controller treats the result as unavailable.

| Readback | Decision |
| --- | --- |
| Verified original certificate, or a verified entry when there was no known certificate and no write attempt | Restore service through a fresh handle. Report renewal failure. |
| Verified replacement after the generator returned a pair | Require the stored public key to match the generated one. |
| Verified replacement after `generateKeyPair()` threw before returning a pair | Require the stored serial to match the random serial requested for that write. |
| Readback also fails | Preserve the read’s loss evidence, the larger delay hint and any stop policy. Keep the generation failure distinct from an ordinary read failure. |

When a previous certificate is known, reject a replacement that reuses **either** its fingerprint
or its public key pin. If generation was never attempted, a readback alone cannot establish renewal.
Return success to the editor only for `Loaded.renewed`. Wait for the server to apply the configuration
and publish the resulting UI state before completing the edit.

## Retry without blocking shutdown

### Reject stale signals

`reportUnavailable` retires the handle **before** it posts a failure. Accept the report only when
its source is the exact object still designated as `failureSource`. Clear that designation on
acceptance. Checking availability would discard the first legitimate report. Comparing certificates
could let a duplicate report confirm loss or replace a newer retry decision.

In `applyIdentityCheck`, match the outstanding request, original handle and renewal edit by identity.
A successful proof of the current handle must never reinstall it over a concurrent failure. To
continue Start, require the same effective settings object and observation generation, then repeat
[command admission](controller.md#admit-a-command).

Switching from VncAuth to X509Plain retires an available cached handle and triggers a reload.
The entry might have changed while TLS was inactive. A [manual listener retry](listeners.md#manual-retry)
can request a key check when its server revision still matches. It never starts capture.

### Schedule another check

Use elapsed realtime. For an inconclusive result, start at five seconds and double the delay up to
five minutes. A loss observation uses the initial delay without resetting the accumulated backoff.
Honor a larger provider hint without overflowing the deadline. Once replacement is eligible,
the controller can proceed directly to the locked reread. An accepted load clears the loss history
and resets backoff. An initially missing key can be ordinary provisioning.

| Retry policy | Controller behavior |
| --- | --- |
| `Backoff` | Check the deadline on refresh before scheduling another ordinary read. |
| `Unlock` | Observe user presence and check that the device is unlocked. |
| `Connectivity` | Observe the default network and require validated connectivity. |
| `Stop` | Suppress scheduled retries. An explicit renewal is a separate setup action. |

For unlock and connectivity, wait until the ordinary retry deadline, register the observer and
then recheck the condition. Callbacks only signal that it is worth checking again. Poll every
five minutes if registration or delivery fails. A renewal or profile change can supersede a
pending wait. Unregister in `finally`, including on cancellation.
Roll back an unlock receiver retained during failed registration. A failed release counts against
[module cleanup](controller.md#close-an-instance) even if Service destruction has already begun.
Keep the Service destruction request independent of TLS worker termination. Join the module job
before reporting the final cleanup result.

## Verify a change

Use the [local tests](testing.md#run-local-tests) for controller ordering and simulated failures.

> [!WARNING]
> Identity tests create, replace and delete a fixed Keystore alias. Use only the
> [standalone VNC library test APK](testing.md#keystore-safeguards-for-identity-and-tls-tests).
> Never run the fixture against a user’s installed app or remove an existing key to pass a guard.

[VncTestIdentity](../src/androidTest/kotlin/io/screenstream/vnc/access/VncTestIdentity.kt) requires
the instrumentation and target packages to be `io.screenstream.vnc.test`. Both must use the
process UID and no other package may share it.
The alias, key and certificate must all be absent before entry. Stop if a check fails. Finish all
worker use before returning. Cleanup deletes the test entry and verifies absence. If a server was
started and shutdown cannot be confirmed, the fixture fails, skips deletion and blocks reuse in
this process. Stop and investigate before another run.

| Check | Expected result |
| --- | --- |
| [Replay a failure or change the leaf](../src/test/kotlin/io/screenstream/vnc/access/VncIdentityRecoveryTest.kt) | A stale or duplicate report cannot confirm loss. Two different fingerprints cannot establish the same invalid self-signature. |
| [Delay a signing proof or renewal](../src/test/kotlin/io/screenstream/vnc/VncStreamingModuleControllerIdentityTest.kt) | A settings change invalidates a Start proof. Renewal blocks Start and conflicting setup until applied. A failed renewal can leave setup editable with TLS blocked. |
| [Interrupt a retry wait](../src/test/kotlin/io/screenstream/vnc/access/VncIdentityRetryPermissionTest.kt) | An unvalidated network cannot resume a retry. Cancellation releases the receiver. Failed unregistration marks cleanup failed. |
| [Change the certificate during confirmation](../src/test/kotlin/io/screenstream/vnc/ui/settings/access/AccessEditorsTest.kt) and [show a TLS warning](../src/test/kotlin/io/screenstream/vnc/ui/main/StreamAccessTest.kt) | Confirmation resets. The access card hides the stale fingerprint and connection hint. |
| [Create, reload and fail renewal on device](../src/androidTest/kotlin/io/screenstream/vnc/access/VncTlsIdentityDeviceTest.kt) | A stale missing-key observation cannot replace a usable entry. Failure before writing can restore the old certificate without claiming renewal. |
| [Retire the handle or replace the certificate on device](../src/androidTest/kotlin/io/screenstream/vnc/server/VncServerTlsDeviceTest.kt) | Pending logins on the retired handle close. An admitted viewer can survive a reload of the same certificate. Replacement disconnects it. |

The device tests cover a failure before writing. They do not simulate a successful Keystore write
followed by a generation exception. In the [packaged app](testing.md#check-the-packaged-app),
compare the displayed fingerprint or pin with the viewer’s value before signing in. Check expiry
behavior with the intended viewer. The signing proof cannot predict how it handles expiry.
