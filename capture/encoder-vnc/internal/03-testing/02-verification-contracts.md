# VNC Capture verification contracts

[Internals](../README.md) · [Testing](01-testing.md)

Use the observable outcome and covering test to find the affected history. The linked behavior
guides define the contract. [Testing](01-testing.md) describes the evidence boundaries and how
to inspect execution results.

## Capture input and frame availability

[Capture input](../01-capture/01-capture-input.md) defines layout, loan and revision behavior.
[VncCaptureInputTest] covers attachment, preparation and handback. [VncFrameAvailabilityTest]
covers publication and frame authority.

| History | Observable outcome | Host JVM test |
| --- | --- | --- |
| Attachment and handback | A second attachment fails before and after close. The prepared loan is direct and writable, at position zero with the requested capacity and limit. Submission offers the applied metadata and pixels. Discard preserves the current image. | `singleEngineAttachmentPublishesSubmittedPixelsAndPreservesThemOnDiscard` |
| Cutoff before preparation work | The exact request reports one failure. Borrowing stays busy, with no availability wake or frame. | `cutoffFailsPendingPreparationAndClosesInputAdmission` |
| Cutoff during preparation work | An entered allocation cannot make input lendable after cutoff. | `cutoffDuringPreparationCannotAuthorizeInput` |
| Oversized layout | Either framebuffer dimension above 65535 reports `InvalidRequest`. | `preparationRejectsEitherFramebufferDimensionOutsideTheRfbRange` |
| Allocation failures | Injected allocation failures report `InternalFailure` or `ResourceExhausted` with the original cause. The frame flow remains empty. | `allocationFailuresReportTheProblemAndCauseWithoutPublishingAFrame` |
| Recovery from busy input | A replacement preparation for the same layout receives no wake from the original request. After it reports `Busy`, it receives one wake and lends again. | `inputRecoveryWakesOnlyTheCurrentPreparationAfterBusy` |
| Availability publication | A filled loan settles synchronously. The availability observer runs outside the submit call stack. | `engineHandbackDoesNotInvokeAvailabilityObserversInline` |
| Rate-only resume | A fresh notice authorizes access to the original pixels and carries their metadata. The old notice is stale. The next submission has a higher sequence in the same generation. | `rateOnlyResumeReoffersAppliedFrameMetadataAndUnchangedPixels` |
| Conflated rate-only reoffer | The flow can still hold the previous notice after it loses authority. After publication, a fresh instance authorizes access to the original pixels and carries their metadata. | `rateOnlyResumeBeforePublicationReplacesTheStaleNotice` |
| Same-size image change | An image change followed by a rate-only pause still invalidates the old pixels. Fresh input has a higher sequence and a new continuity generation. | `equalSizeImageChangeWithdrawsOldPixelsUntilFreshInputArrives` |
| Live authority | Unannounced, obsolete and late handbacks settle without authorizing replacement pixels. Live revision and admission changes can fence reads before the flow is updated. | `inactiveRevisionAndLateHandbackDoNotAuthorizeNewPixels` |

## Overlapping reads

[VncConcurrentFrameAccessTest] checks how [capture input](../01-capture/01-capture-input.md#handback-and-frame-authority)
settles while peers are encoding.

| History | Observable outcome | Host JVM test |
| --- | --- | --- |
| Two independent reads | Both admitted peers decode their original pixels as capture exercises backpressure. The current preparation receives one wake and a later borrow succeeds. | `independentPeerReadsPreserveOriginalPixelsUntilBothEncodesFinish` |
| Compatible preparation during a read | Continuity loss makes a slot lendable so same-size preparation can settle while an older reader is still entered. The stale notice is fenced and a fresh frame can be encoded. | `continuityLossAllowsCompatiblePreparationWhileOlderEncodesFinish` |
| New shape with equal byte count | The replacement stays pending while a read is held. The entered payload decodes with the old geometry. After the read exits, a new loan uses the replacement dimensions and the fresh frame encodes a rectangle in that geometry. | `sameByteCountShapeChangeWaitsForTheEnteredEncodeBeforeLendingNewGeometry` |
| Cutoff with readers | Cutoff rejects new reads and fails the pending preparation once. Two admitted peers still decode the original frame after capture closes. | `cutoffRefusesNewAccessButEnteredEncodesFinishWithOriginalPixels` |

## Rectangle bytes and peer lifetime

[RawRectangleEncodingTest] and [ZrleRectangleEncodingTest] cover
[rectangle encoding](../02-encoding/01-rectangle-encoding.md).
[RfbRequestValuesTest] covers the rectangle and pixel format value contracts.
[VncEncodingSessionTest] covers the [peer's ordering and closure contract](../../docs/usage.md#codec-lifetime-and-ordering).

| History | Observable outcome | Host JVM test |
| --- | --- | --- |
| Raw bytes | Cropped rows contain exact wire bytes for negotiated pixel widths, byte orders, scaled channels and unused bits, including 32-bit layouts with an unused byte between channels. | `rawPacksCroppedRowsInNegotiatedPixelWidthAndByteOrder`, `rawPacksCropped32BitPixelsWithZeroPaddingAndNegotiatedChannels` |
| Invalid fields | Out-of-range width, depth, maxima, shifts and rectangle fields, and overlapping masks throw `IllegalArgumentException`. | `rejectsInvalidNegotiatedFormatsAndRectangleFields` |
| Value semantics | Rectangle coordinates and dimensions determine equality, hashing and display. The internal pixel format copy preserves unspecified fields and compares by value. | `rectangleComparesAndPrintsItsCoordinatesAndDimensions`, `pixelFormatCopyPreservesUnchangedFieldsAndValueBehavior` |
| Frame bounds | Raw and ZRLE requests that exceed the admitted frame throw `IllegalArgumentException`. A later valid Raw request succeeds and the same decoder reads the next valid ZRLE payload. | `outOfFrameRectanglesAreRejectedAndThePeerStreamContinues` |
| Compact pixel width | Wire vectors cover both byte orders, the high and low three-byte windows, the low-window preference when both fit, and full-width pixels. | `zrleUsesTheCompactPixelWidthAndBytesFromEachNegotiatedFormat` |
| ZRLE tile order | The length matches the compressed body. Decoded wire pixels cover a rectangle with a nonzero origin and clipped tile edges. | `zrleDecodesClippedTilesInRasterOrderFromTheRequestedRectangle` |
| Quantized ZRLE pixels | Distinct source colors that pack identically decode to the same wire color. Decoded pixels match when a different packed color appears at the second pixel, a row boundary or the final pixel. | `zrlePreservesPixelsWhenQuantizedColorsMatchOrDiffer` |
| Mixed ZRLE payload sizes | One decoder reads alternating one-pixel payloads and payloads larger than 16 KiB. The first large array stays byte-for-byte intact. | `zrleDecodesMixedPayloadSizesInOrderAndPreservesEarlierBytes` |
| Stream and byte ownership | One decoder follows a peer across Raw, a foreign notice rejection, capture replacement and a format change. Another peer has independent history. Retaining or mutating a returned array leaves other payloads intact. | `eachPeerDecodesOneOrderedStreamAcrossCaptureRunsAndNegotiatedFormats` |
| Close | A worker signals before calling `close()`. The already-admitted encode returns a decodable payload. After close completes, that peer rejects new calls and another peer can still encode. | `closingOnePeerPreservesItsEnteredPayloadAndOnlyFencesThatPeer` |
| Compressor failure | The injected compressor failure propagates by identity. The failed peer rejects later calls. Another peer decodes a fresh frame and capture lends again. | `failureAfterCompressorInputRetiresOnlyThatPeerAndCaptureContinues` |

[VncCaptureInputTest]: ../../src/test/kotlin/io/screenstream/capture/vnc/capture/VncCaptureInputTest.kt
[VncFrameAvailabilityTest]: ../../src/test/kotlin/io/screenstream/capture/vnc/capture/VncFrameAvailabilityTest.kt
[VncConcurrentFrameAccessTest]: ../../src/test/kotlin/io/screenstream/capture/vnc/capture/VncConcurrentFrameAccessTest.kt
[RawRectangleEncodingTest]: ../../src/test/kotlin/io/screenstream/capture/vnc/encoding/RawRectangleEncodingTest.kt
[ZrleRectangleEncodingTest]: ../../src/test/kotlin/io/screenstream/capture/vnc/encoding/ZrleRectangleEncodingTest.kt
[RfbRequestValuesTest]: ../../src/test/kotlin/io/screenstream/capture/vnc/rfb/RfbRequestValuesTest.kt
[VncEncodingSessionTest]: ../../src/test/kotlin/io/screenstream/capture/vnc/encoding/VncEncodingSessionTest.kt
