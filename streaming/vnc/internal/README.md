# Maintaining VNC mode

[Mode](../README.md) · [Settings](../docs/settings.md) · [Architecture](../docs/architecture.md) · [VNC server](../docs/server.md) · [Testing](testing.md)

## Find the owner of a change

| Symptom or task | Where to look | First check |
| --- | --- | --- |
| Closing stalls or an old Stop affects a new capture | [Command admission](controller.md#admit-a-command) and [shutdown](controller.md#close-an-instance) | [Deliver an old notification action](../src/test/kotlin/io/screenstream/vnc/VncStreamingModuleControllerGatesTest.kt) or [delay discovery cleanup](../src/test/kotlin/io/screenstream/vnc/VncStreamingModuleControllerTest.kt) |
| A capture error persists or **Restart mode** appears | [Status and recovery](controller.md#status-and-statistics) | [Delay engine shutdown or fail startup twice](../src/test/kotlin/io/screenstream/vnc/VncStreamingModuleControllerCaptureTest.kt) |
| Traffic or FPS looks wrong | [Sampling](controller.md#status-and-statistics) and [capture timing](capture.md#live-changes-and-power) | [Disconnect a viewer](../src/test/kotlin/io/screenstream/vnc/VncStatisticsTest.kt) or [resume after suspension](../src/test/kotlin/io/screenstream/vnc/VncCaptureSessionTest.kt) |
| Start is disabled, a stale address returns or a port stays busy | [Listener readiness](listeners.md#check-listener-readiness) and [bind retries](listeners.md#bind-and-retry) | [Retry a stale row](../src/test/kotlin/io/screenstream/vnc/VncListenerCoordinatorTest.kt) or [free an occupied port](../src/test/kotlin/io/screenstream/vnc/server/VncServerTest.kt) |
| The countdown starts with a viewer connected | [Loss of usable addresses](listeners.md#network-loss-deadline) | [Simulate an unavailable TLS key or recovery at the deadline](../src/test/kotlin/io/screenstream/vnc/VncListenerCoordinatorLossTest.kt) |
| A password changes or an editor closes before a save takes effect | [Password policy](settings.md#open-the-mode) and [save acknowledgement](settings.md#save-and-acknowledge) | [Check password rotation](../src/test/kotlin/io/screenstream/vnc/settings/VncSettingsPolicyTest.kt) or [delay a save across Start](../src/test/kotlin/io/screenstream/vnc/VncStreamingModuleControllerGatesTest.kt) |
| Consent, suspension or Stop leaves the mode busy | [Capture handoff](capture.md#transfer-ownership-once) and [cleanup](capture.md#stop-and-release) | [Stop during projection creation](../src/test/kotlin/io/screenstream/vnc/VncCaptureAttemptTest.kt) or [fail engine shutdown](../src/test/kotlin/io/screenstream/vnc/VncCaptureSessionTest.kt) |
| A viewer cannot sign in or stays connected after an access change | [RFB admission](rfb.md#listeners-and-admission) and [login](rfb.md#login-and-parsing) | [Reject a handshake](../src/test/kotlin/io/screenstream/vnc/server/RfbHandshakeTest.kt) or [change the active password](../src/test/kotlin/io/screenstream/vnc/server/VncServerTest.kt) |
| A picture update stalls, repeats or ends early | [Write completion and deadlines](rfb.md#finish-each-claim-once) | [Check a partial update and its final bytes](../src/test/kotlin/io/screenstream/vnc/server/RfbConnectionWriteTest.kt) |
| TLS becomes unavailable or the certificate changes | [Identity recovery](tls-identity.md) | [Send a stale or duplicate failure report](../src/test/kotlin/io/screenstream/vnc/access/VncIdentityRecoveryTest.kt) |

## Lifetimes and identities

1. **Open mode.** The [controller](../src/main/kotlin/io/screenstream/vnc/VncStreamingModuleController.kt)
   stays with its original Service and Core manager handle. The [server](../src/main/kotlin/io/screenstream/vnc/server/VncServer.kt)
   and encoder belong to that opening. A viewer can sign in before capture and stay connected
   across several encoder runs.
2. **Listener.** A revision identifies a server configuration. Before Start, check the effective settings,
   the applied revision and a [currently usable endpoint](../src/main/kotlin/io/screenstream/vnc/VncListenerCoordinator.kt).
   For Retry, match the endpoint, revision, displayed row and exact failure. A new failure can share the same revision.
3. **Capture.** The controller reserves one encoder run per [attempt](../src/main/kotlin/io/screenstream/vnc/VncCaptureAttempt.kt)
   before consent. Match Stop by attempt ID and cleanup by the attempt object.
   Record the time of the first accepted Stop. Request engine shutdown before stopping the run.
   Pass outstanding writes and the original timestamp to the server so cleanup delays cannot
   extend write deadlines. Capture cleanup can finish while the socket is still writing.
4. **TLS identity.** A stored certificate can outlive the mode. A new key handle can represent the
   same certificate. Accept a failure report only from the
   [handle still designated to report it](../src/main/kotlin/io/screenstream/vnc/access/VncIdentityRecovery.kt),
   and only once. That handle is already retired when its report arrives, so neither its availability
   nor a matching certificate is enough to identify it.

## Where this module ends

- [Core](../../core/internal/README.md) hosts the Service, coordinates consent and discovers addresses.
  VNC decides which listeners can serve viewers and when to admit Start.
- [Capture Engine](../../../capture/engine/docs/architecture.md) owns the projection after handoff and transforms the pixels.
- The [VNC encoder](../../../capture/encoder-vnc/docs/architecture.md) owns dirty regions, compression history,
  resize updates and output leases. If the viewer decodes the wrong picture, check that
  [VNC transport](../src/main/kotlin/io/screenstream/vnc/server/RfbConnection.kt) sent the expected bytes
  in order before tracing the encoder.

## Verify the change

Keep the failure case and regression check together in the owning guide. For viewer-visible changes,
compare the code and tests with the public guides. Update setup and troubleshooting in the mode README,
controls in Settings, ownership in Architecture and wire behavior and limits in the server reference.

1. Start with the [local tests](testing.md#run-local-tests) for the decision you changed.
2. Run Keystore identity fixtures only in the [standalone VNC test APK](testing.md#keystore-safeguards-for-identity-and-tls-tests).
   They create and delete a fixed alias.
3. For delivery changes, check the [packaged app](testing.md#check-the-packaged-app) from another device.
   After Stop, request a fresh picture and confirm the standby logo. Restart with different content
   and verify the new image. Report what ran and what remains unverified.
