# Test the Android verifier

Run commands from the repository root. The JVM and device tests use synthetic Play evidence. Neither requires a deployed server.

**On this page**

- [Build and run JVM tests](#build-and-run-jvm-tests)
  - [Choose a check](#choose-a-check)
  - [Compare v1 vectors](#compare-v1-vectors)
- [Check Android Keystore](#check-android-keystore)
  - [Verify device signatures offline](#verify-device-signatures-offline)
- [Coverage limits](#coverage-limits)

## Build and run JVM tests

```shell
./gradlew :verifier:assembleDebug
./gradlew :verifier:testDebugUnitTest
```

Expect `verifier/build/outputs/aar/verifier-debug.aar` and passing tests. Inspect the XML in `verifier/build/test-results/testDebugUnitTest/`.

### Choose a check

To run one suite, replace the filter in this example.

```shell
./gradlew :verifier:testDebugUnitTest --tests VerifierReplyTest
```

| Change | Suite | Expected behavior |
| --- | --- | --- |
| Input validation | `VerifierInputTest` | Invalid origins and project numbers fail at construction. Unsafe numbers and raw JSON fragments fail before signing. |
| Wire format | `VerifierProtocolTest` | Both vectors match the exact POST and proof inputs. Fresh ES256 signatures verify. Changes to nested fields after suspension leave the proof unchanged. |
| Server replies | `VerifierReplyTest` | An incomplete HTTP 403 neither blocks prefetch nor triggers a retry. Malformed credentials fail even when only unused base64url bits differ. |
| Cancellation or replacement | `VerifierLifecycleTest` | Cancelling a waiter leaves shared issuance running. Late denials spare newer tokens. Replacement invalidates old tokens across clients. |
| Retries or key recovery | `VerifierRecoveryTest` | Late Play results are ignored. Callers share one retry budget. Temporary signing failures preserve the pair. Only an unused candidate can fall back to P-256. |
| HTTPS transport | `VerifierHttpsTest` | HTTP 503 with `Retry-After: 0` causes no immediate replay. After five seconds of virtual time, the next POST carries fresh evidence, request ID and signature. |

For deadline checks, advance the coroutine scheduler and Android elapsed clock together to the next event. To simulate deep sleep, advance only elapsed time. The client can send evidence aged 99,999 ms. At 100,000 ms it must obtain fresh evidence.

### Compare v1 vectors

The JVM tests read local copies of the [public v1 vectors](https://github.com/dkrivoruchko/ScreenStreamVerifier/blob/main/contracts/v1/README.md#test-vectors). After a protocol change, refresh both copies from the originals. Set `VERIFIER_ROOT` to the absolute path of your [ScreenStreamVerifier checkout](https://github.com/dkrivoruchko/ScreenStreamVerifier/tree/main) for this comparison and the optional offline check.

```shell
cmp "$VERIFIER_ROOT/test/protocol/vectors/ES256.json" verifier/src/test/resources/v1/ES256.json
cmp "$VERIFIER_ROOT/test/protocol/vectors/ML-DSA-65.json" verifier/src/test/resources/v1/ML-DSA-65.json
```

Both commands should succeed silently. The tests reuse the supplied request IDs and signatures. They compare both flat and nested proof inputs byte for byte.

## Check Android Keystore

Use one authorized device. The standalone `io.screenstream.verifier.test` APK requires an exclusive UID and an unused client key alias. If a guard fails, check the installed test package and its Keystore entries before retrying. Preserve existing keys.

```shell
./gradlew :verifier:assembleDebugAndroidTest
./gradlew :verifier:connectedDebugAndroidTest
```

The test compares the transmitted public key with the Keystore certificate and verifies both the POST and proof signatures. Two clients must share a pair. Replacing it invalidates both old tokens. Both clients must use the same new pair. Deleting the alias then exercises recovery from a missing entry. The test removes its own key on exit.

Check `verifier/build/outputs/androidTest-results/connected/`. Instrumentation reports `initialAlgorithm` and `replacementAlgorithm`, which saved Gradle reports may omit. Claim coverage only for observed algorithms.

### Verify device signatures offline

Use the [Node.js version required by ScreenStreamVerifier](https://github.com/dkrivoruchko/ScreenStreamVerifier/blob/main/docs/development.md) and set `VERIFIER_ROOT` as described above. Build the standalone test APK from the current sources. With one authorized device connected, pipe the synthetic samples directly to the verifier. Keep them out of files and logs.

```shell
adb install -r verifier/build/outputs/apk/androidTest/debug/verifier-debug-androidTest.apk
adb shell am instrument -r -w -e verifierSample true \
  -e class io.screenstream.verifier.VerifierKeyDeviceTest \
  io.screenstream.verifier.test/androidx.test.runner.AndroidJUnitRunner \
  | node "$VERIFIER_ROOT/test/protocol/verify-device.mjs"
```

Expect a successful instrumentation run and five verified POST and proof pairs with distinct request IDs. For each pair, the script verifies both signatures with the same public key. The mock credential cannot establish admission.

## Coverage limits

The JVM tests simulate Keystore operations with P-256 keys, including fallback tests. The ML-DSA-65 vector checks encoding without signing or verifying signatures. Device tests use Android Keystore. Reported key loss and deletion failures are simulated only on the JVM.

Only the loopback test sends HTTPS requests. Its client trusts a temporary certificate for that test. These checks do not cover production TLS, network timeouts, connection retries, redirects, gzip handling, the project number sent to Play, real Play verdicts, pilot success or service admission.
