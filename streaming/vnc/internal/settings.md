# VNC settings

[Maintainer guide](README.md) · [User settings](../docs/settings.md) · [Controller](controller.md) · [Listeners](listeners.md) · [Capture](capture.md) · [VNC server](rfb.md) · [Testing](testing.md)

[Validation](#validation) · [Credentials](#password-generation-and-edits) · [Saving](#save-and-acknowledge) · [Recovery](#storage-and-recovery) · [Add a field](#add-or-change-a-field) · [Verification](#verify-a-change)

If an edit appears to be lost, compare the saved value, the controller’s latest observation, the value
in use and the one on screen. A live save can finish before the server applies the change. A setup
change can reach storage while the screen still shows the previous value.

## Open the mode

[VncSettings](../src/main/kotlin/io/screenstream/vnc/settings/VncSettings.kt) owns one Preferences
DataStore per process. A new controller can open while the previous one is closing. Serialize writes
in the shared store and recheck the calling instance’s admission inside each transaction.

In [initializeSettings](../src/main/kotlin/io/screenstream/vnc/VncStreamingModuleController.kt), run
activation before collecting settings. Rotate **both** passwords set to **New on open**, even for
the inactive profile. Preserve existing **Permanent** passwords. Starting capture never rotates them.
If activation fails while the controller is still admitted, fail the mode before address discovery.

## Validation

Check the [saved models](../src/main/kotlin/io/screenstream/vnc/settings/VncSettingsModels.kt) even
when a choice is inactive. An invalid dormant value can invalidate the [whole snapshot](#storage-and-recovery).

| Value | Saved model | Editor |
| --- | --- | --- |
| Crop | Four nonnegative pixel counts. Disabling crop applies zero insets and keeps the saved values. | Submit all four together. Editing insets leaves the switch alone. Only the capture engine can check fit against the live area. |
| Image size | Scale from 0.01% to 200%. Target dimensions must each be 1–8192 px. A target is required when selected. | Save the selected method and keep the inactive choice. Closing an unchanged rounded scale must preserve its precision. |
| Frame rate | `Auto`, `MaxFps` (1–120) or `SamplingInterval` (1–3600 seconds, including fractions). | Start an unset manual draft at 30 FPS or one second. Keep the exact saved interval if the displayed text is unchanged. |
| Network | Port 1024–65535. Families, interface types and categories must each be nonempty. | Reject an invalid or newly locked port. Keep the last choice in each filter group selected. |
| Stream name | Up to 64 UTF-16 code units. Empty is valid. | Use `Data.normalizeName` to truncate, drop a trailing high surrogate and replace line breaks with spaces. |
| Time limits | Address loss 10–1800 seconds. Login block 1–60 minutes. | The first is live. Discard a pending block duration if setup locks. |
| Passwords | Optional for each profile. If present, require ASCII letters or digits, exactly 8 for VncAuth and 8–16 for X509Plain. | Treat an empty draft as a request to generate a password. Discard invalid nonempty input. |

## Password generation and edits

`AccessSettings` keeps a password and policy per profile. During an allowed `EditPolicy.All`
transaction, generate a missing active password after validation. This also covers selecting a
profile with no password. Reads and live edits leave it missing, so recovery defaults alone cannot
authorize a viewer. `AccessProfile.generatePassword` uses `SecureRandom` at the profile’s maximum
length and retries if it repeats the previous value.

In the [password editor](../src/main/kotlin/io/screenstream/vnc/ui/settings/access/Password.kt),
stage generation until dismissal. Only **Permanent** accepts typed text. **New on open** uses the
saved or staged password. Submit the password and policy together. In `replaceActivePassword`,
compare the expected profile and its prior password settings with the latest stored values.
Reject a stale replacement so it cannot overwrite a newer credential.

Changing the active password or profile [revokes viewer sessions](rfb.md#listeners-and-admission).
Changing the block duration affects future blocks. Disabling the limit clears current blocks.
[Certificate replacement](tls-identity.md#decide-whether-replacement-is-safe) reserves setup
separately and writes outside the settings store.

Keep [password visibility](../src/main/kotlin/io/screenstream/vnc/ui/main/StreamAccess.kt) separate.
A profile or password change hides the value. A new capture attempt ID hides it when automatic
hiding is enabled. Capture can start before Compose redraws. Keep credentials out of copied,
shared and QR-encoded addresses.

## Edit policy and effective settings

Use the same `EditPolicy.resolveForStream` mapping to check writes and to select the effective
settings from Start admission through consent, capture and cleanup.

| Edit | When it takes effect |
| --- | --- |
| Port or Access except **Hide password when starting a stream** | In editable standby. While an attempt exists, preserve the current setup. Apply the latest observed setup after successful cleanup. |
| Image, network filter, stream name, Automation or password hiding | On application of the observed snapshot, including during capture. Password hiding affects only the UI. |

Follow image changes to [capture](capture.md#live-changes-and-power). A filter edit can remove
the last [selected address](listeners.md#select-addresses). A name change affects future ServerInit
messages.

### Editor drafts

List switches and menus submit directly. For value editors, use `retain` across supported UI
recreation. On dismissal, compare a valid draft with its opening value and transform only the edited
fields on the latest snapshot. Keep the [number format](../src/main/kotlin/io/screenstream/vnc/ui/settings/Components.kt)
consistent for formatting and parsing. Reject invalid pastes and overflow as a whole.

Keep password drafts, reveal state and undo history in ordinary `remember` keyed by the capture
attempt. Recreation or a capture transition must discard the draft. In the
[certificate editor](../src/main/kotlin/io/screenstream/vnc/ui/settings/access/Certificate.kt),
invalidate confirmation if the certificate changes or setup locks.

## Save and acknowledge

[VncContent](../src/main/kotlin/io/screenstream/vnc/ui/VncContent.kt) enqueues edits in input order
before dismissal can dispose the editor. It shows a Toast if the call returns false. Trace
`editLive` and `editSetup` from [UiController](../src/main/kotlin/io/screenstream/vnc/ui/UiController.kt)
through `beginEdit`, `saveSettings`, `applySettings` and `refresh` in the controller.

1. **Reserve.** Check [command admission](controller.md#admit-a-command). Setup needs exclusive
   access in editable standby, even if no listener bound successfully. Count pending live saves.
   They block Start while setup and Stop keep their own checks.
2. **Write in order.** Launch undispatched to enter the store mutex in UI order before switching
   to IO. Apply the transform to the latest snapshot, then recheck admission and policy. Only the
   current setup reservation may change locked fields. Reject the whole write if a live edit also
   changes a locked field.
3. **Observe again.** Restart collection after each setup save and the last outstanding live save,
   even on failure. Ignore events from older generations. One current observation can clear both
   waits. A live caller can already have its result, but Start still needs fresh settings and a
   [usable listener](listeners.md#check-listener-readiness).
4. **Publish.** While the server applies a revision, show previous setup alongside newer live fields.
   For a setup save, wait for fresh settings and the applied revision. Clear the reservation before
   computing editability. Publish the acknowledged UI state before resuming the editor. An applied
   revision can include failed binds.

Dismissing the editor or cancelling its caller leaves an accepted save with the module.
[Shutdown](controller.md#close-an-instance) cancels pending waits. Cancellation or a failed result
alone cannot prove that a write never committed.

## Storage and recovery

[JsonPreferencesStore](../../../shared/src/main/kotlin/io/screenstream/shared/settings/JsonPreferencesStore.kt)
stores `VncSettings.Data` as the JSON string preference `DATA` in `vnc.preferences_pb`.
`SecretValue.toString()` redacts passwords. The serialized values are plaintext. Keep settings
payloads, passwords and clipboard contents out of diagnostics, examples and failure messages.

VNC registers no migration. Decoding ignores unknown keys and uses declared defaults for omitted
optional fields. For example, a target without a content mode uses `AspectFit`. Encoding omits
defaults except the stream name. Always save the chosen name, even when it matches the
device-derived default, so a later metadata change cannot rename the stream.

- **Missing or corrupt file.** An absent `DATA` yields defaults. DataStore replaces a corrupt
  Preferences file with empty preferences.
- **Read or decode failure.** For a recoverable failure, the observer gets one repair attempt
  before the next successful read. Recheck the current payload inside the edit. Remove only
  `DATA` if it is still invalid, preserving other preferences and any concurrent valid replacement.
  A failed recoverable repair emits defaults until a normally completed update or a new collection.
- **Write after damage.** Use defaults as input for a missing or invalid payload. Replace invalid
  data with the encoded result even if it equals the defaults. Let cancellation and unrelated
  failures propagate from the store.

> [!WARNING]
> If recovery replaces invalid settings with defaults, opening VNC mode can generate
> a new password and enable VncAuth even if the previous profile was X509Plain.
> VncAuth sends screen images without encryption. Check the active profile before sharing.
> After a temporary read failure, the observer can receive defaults while the saved profile
> remains intact. Those defaults have no password and cannot authorize a viewer.

## Add or change a field

1. Choose a default and validate older snapshots. Changing an omitted default affects existing
   installs. A new required field or stricter validation can discard every VNC setting, including
   both passwords. Test inactive choices and custom serializers.
2. Choose live or setup behavior. Match the event, editor lock and `resolveForStream` mapping.
   Trace the value through the controller to the component that applies it.
3. Register the row, group, resources and edit callback in
   [SettingsGroup](../src/main/kotlin/io/screenstream/vnc/ui/settings/SettingsGroup.kt).
   Keep localized labels and extra [search terms](../src/main/kotlin/io/screenstream/vnc/ui/settings/Search.kt)
   together. All query tokens must match one row. Never index user values.
4. Update the [user settings guide](../docs/settings.md) for visible changes. Check the saved
   result, the next admitted action and the effect on a viewer.

## Verify a change

Start with the [local tests](testing.md#run-local-tests). For the Android store, copy the file
only after a completed write and give each store its own path in the
[VNC library test APK](testing.md#run-device-tests).
Check [packaged behavior](testing.md#check-the-packaged-app) separately.

| Check | Expected result |
| --- | --- |
| [Open overlapping instances](../src/test/kotlin/io/screenstream/vnc/VncKoinModuleTest.kt) and [cancel activation](../src/test/kotlin/io/screenstream/vnc/VncStreamingModuleControllerFailureTest.kt) | Openings share the store. Unexpected activation cancellation fails the admitted mode before discovery. |
| [Decode old and inactive choices](../src/test/kotlin/io/screenstream/vnc/settings/VncSettingsModelsTest.kt) | Missing optional fields take defaults. An invalid inactive password or target rejects the snapshot. |
| [Rotate and replace passwords](../src/test/kotlin/io/screenstream/vnc/settings/VncSettingsPolicyTest.kt) | Only automatic passwords rotate. A stale editor cannot overwrite another profile or a newer password. |
| [Damage the payload and queue edits](../src/test/kotlin/io/screenstream/vnc/settings/VncSettingsStoreTest.kt) | Repair preserves unrelated preferences. A live edit cannot create access. A rejected mixed edit leaves saved data unchanged. |
| [Delay or cancel saves](../src/test/kotlin/io/screenstream/vnc/VncStreamingModuleControllerGatesTest.kt) | Start waits for both live saves and a fresh read. A cancelled setup save keeps setup locked until the committed password takes effect. |
| [Edit image values](../src/test/kotlin/io/screenstream/vnc/ui/settings/images/ImageEditorsTest.kt) and [localized numbers](../src/test/kotlin/io/screenstream/vnc/ui/settings/SettingNumberFormatTest.kt) | Unchanged rounded values retain precision. Incomplete crops and invalid pastes cannot partially apply. |
| [Lock setup mid-edit](../src/test/kotlin/io/screenstream/vnc/ui/settings/access/AccessEditorsTest.kt) and [start with a revealed password](../src/test/kotlin/io/screenstream/vnc/ui/main/StreamAccessTest.kt) | Capture discards the password draft. The access card respects the hiding policy. |
| [Search settings](../src/test/kotlin/io/screenstream/vnc/ui/settings/SearchTest.kt) and [clear the query](../src/test/kotlin/io/screenstream/vnc/ui/VncContentTest.kt) | Localized terms match within a row. Clearing search restores expanded groups. Private values stay out of results. |
| [Reopen a copy of the Android store](../src/androidTest/kotlin/io/screenstream/vnc/settings/VncSettingsDeviceTest.kt) | A fresh store on a separate path restores both passwords, inactive choices and the fractional interval. |
