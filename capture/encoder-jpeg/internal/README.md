# JPEG Capture internals

The [public usage guide](../docs/usage.md) defines the caller contract. The [Capture Engine internals](../../engine/internal/README.md) cover projection, lifecycle, geometry, and RGBA readback.

| To work on | Read |
| --- | --- |
| Input settlement, commit cadence, output identity, cache, or statistics | [JPEG production](01-session/01-production.md) |
| Codec selection, carrier ownership, fallback, or payload storage | [JPEG encoding](02-output/01-encoding.md) |
| JNI registration, wire transfer, or native packaging | [Native ABI](02-output/02-native-abi.md) |
| Callback entry, frame borrowing, replacement, or unregister | [JPEG delivery](02-output/03-delivery.md) |
| Test selection, commands, or result inspection | [Testing](03-testing/01-testing.md) |
| Test contributors for a specific obligation | [Verification contracts](03-testing/02-verification-contracts.md) |
| Codec pixel bounds or real-projection checkpoints | [Image test oracles](03-testing/03-image-test-oracles.md) |
