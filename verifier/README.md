# Verifier

This module requests a Verification Token from the Verifier server using Google Play Integrity. The token is bound to an Android Keystore key pair and can be reused for up to an hour. The module signs a fresh proof for each access request. The receiving service decides whether to grant access.

ScreenStream currently uses this module only for a PlayStore pilot. When configured, the pilot prefetches a token at most once per process. On success it signs a local challenge and discards the proof. No streaming mode uses the token or proof.

## Sign a proof for a service

If you add a service integration, use a fresh challenge from the service.

On Android 11 and earlier, the PlayStore app must wait for the TLS provider before creating the verifier. If installation fails, defer requests that need a proof until the app process restarts.

Before requesting a challenge, record the intended action and call `acquireToken()` within the request’s remaining time budget. If the wait times out, defer the request. Authenticate the service and check its response against the intended action. Build the fields locally and call `token.prove(fields)` once per challenge. Follow the [v1 contract](https://github.com/dkrivoruchko/ScreenStreamVerifier/blob/main/contracts/v1/README.md) to send the proof.

## Run local checks

From the repository root, run

```shell
./gradlew :verifier:testDebugUnitTest
```

The tests use synthetic Play evidence and require no device or deployed server.
