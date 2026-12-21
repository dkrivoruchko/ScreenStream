# MJPEG settings

[Maintainer guide](README.md) · [User settings](../docs/settings.md) · [Controller](controller.md) · [Listeners](listeners.md) · [Capture](capture.md) · [HTTP server](http.md) · [Testing](testing.md)

[Validation](#validation) · [Credentials](#pin-generation-and-edits) · [Saving](#save-and-acknowledge) · [Recovery](#storage-and-recovery) · [Add a field](#add-or-change-a-field) · [Verification](#verify-a-change)

When a change appears late, compare the editor draft, the last saved snapshot and the values
[applied by the controller](controller.md#effective-settings-and-saves). A successful write confirms
only the saved snapshot.

## Open the mode

The [screen](../src/main/kotlin/io/screenstream/mjpeg/ui/MjpegContent.kt) and controller independently
observe the process-wide [MjpegSettings](../src/main/kotlin/io/screenstream/mjpeg/settings/MjpegSettings.kt).
The store checks for [older preferences](#importing-older-preferences) before first access.
Before collecting settings, the [controller](../src/main/kotlin/io/screenstream/mjpeg/MjpegStreamingModuleController.kt)
checks admission and prepares the PIN. This is its only write. Failure closes the instance.
[Shutdown](controller.md#cleanup-ordering) waits for an opening write that has already started.

`Data` holds five [settings groups](../src/main/kotlin/io/screenstream/mjpeg/settings/MjpegSettingsModels.kt)
in one snapshot. The required `web` group defaults its title to the device manufacturer and model,
avoiding a repeated manufacturer prefix and falling back to “Android device”. A normal write always
includes the title, even when empty. Saving the first PIN usually records the device name.

## Validation

Validate on construction and decode. A single invalid field can invalidate the whole snapshot,
even if crop is disabled or a different sizing mode is selected. Require dimensions for a selected
target, JPEG quality in 0–100 and at least one entry in each of the three network filter sets.

| Value | Saved model | Editor |
| --- | --- | --- |
| Scale | Finite percentage still positive after division by 100 | 0.01%–200% |
| Target width and height | Positive pixels | 1–8192 px each |
| Stream name | Any string | One line, up to 64 UTF-16 code units |
| PIN block duration | At least one minute | 1–60 minutes |

The [name editor](../src/main/kotlin/io/screenstream/mjpeg/ui/settings/webpage/StreamName.kt)
truncates on opening and on each edit, drops trailing high surrogates and replaces line breaks with
spaces. Dismissal saves a normalized name if it differs from the original, even without typing.
Unrelated edits leave the name alone.

The model and editor accept Auto, 1–120 FPS or a sampling interval of 1–3600 seconds.
Both restrict ports to 1024–65535 and the automatic stop delay to 10–1800 seconds.
HTTP delivery accepts ports 1–65535.

The [size estimate](../src/main/kotlin/io/screenstream/mjpeg/ui/settings/images/Size.kt) uses the
maximum window size. Single-app sharing or rotation can change the actual geometry. Only the
[Engine](../../../capture/engine/docs/settings.md#change-settings-and-recover) can check whether
content remains visible and output is feasible. An invalid request before the first Active can
fail startup. A later geometry change can suspend capture even before startup confirmation.

## PIN generation and edits

On opening, fill a missing PIN under either policy, even with protection off. Replace an existing PIN
only when protection is on and the policy is **New on open**. Start, Stop and returning to the screen
keep the PIN. If the proposed snapshot enables or keeps protection on, fill a missing PIN in the
same transaction.
Turning protection off keeps the saved code.

Generate six ASCII digits with `SecureRandom`, preserving leading zeros and excluding the saved PIN.
In the [PIN editor](../src/main/kotlin/io/screenstream/mjpeg/ui/settings/access/Pin.kt), keep policy
and code in one draft.

- **Generate new PIN** changes only the draft. Also exclude the previous generated draft and the
  current manual entry. Earlier codes remain eligible.
- **Permanent** accepts six typed ASCII digits. Switching to **New on open** keeps the typed text
  for switching back but uses the last generated PIN or, failing that, the saved PIN.
- **Dismissal while editable** queues one save for a valid change. An empty field generates a PIN
  even with protection off. A nonempty invalid entry shows an inline error and saves neither field.

Changing only the policy keeps viewers connected. When HTTP applies a protection toggle or a changed
PIN under protection, it revokes the [previous credentials](http.md#what-rotation-does-to-open-requests)
and disconnects viewers. An image already acquired for delivery can still finish.

`SecretValue` redacts string representations. Private storage contains the digits in plain text.
Only [Stream addresses](../src/main/kotlin/io/screenstream/mjpeg/ui/main/StreamPin.kt) can copy the
effective PIN. Mask both displays when the hide-on-capture condition changes. Also mask the address
PIN when its value changes and the editor when its policy changes. Generation preserves draft
visibility. Capture can precede the repaint.

## Edit policy and effective settings

Use `All` while [idle](controller.md#capture-availability-and-command-admission), even without a
listener. Use `LiveOnly` before initial settings, from attempt admission through cleanup, after
failed cleanup and during shutdown.

| Edit | When it takes effect |
| --- | --- |
| JPEG backend, HTTP port or Access except **Hide PIN when starting a stream** | While idle. Under `LiveOnly`, keep the previous effective values until successful cleanup. |
| Other image settings, address filter, Automation, Web page and PIN visibility | On application of the observed snapshot, including during capture. PIN visibility affects only the UI. |

Apply `resolveUiEdit` to a proposed transform of the latest saved snapshot. Silently reject the whole
edit if it would change a locked field. Unchanged setup values do not block a live edit.
The UI can learn about a lock late. Independently use `resolveForStream` in the controller to freeze
only setup fields. Reapply the latest observation after successful cleanup.

### Editor drafts

Most [editors](../src/main/kotlin/io/screenstream/mjpeg/ui/settings/) keep the opening value for
comparison across later observations. On dismissal, save only valid changes. Seed missing manual
choices with 30 FPS, a one-second interval or `AspectFit` at half the maximum window dimensions,
rounded up. Seeding alone writes nothing. Preserve disabled insets and unselected sizing values.
The [attempt](capture.md#image-parameters) chooses what reaches the Engine.

Keep editor visibility and drafts with their section as panes change. Most use Compose `retain`
across supported UI recreation. The screen keeps the latest snapshot without its PIN for the first
frame. Process death ends retention.

The PIN editor uses `remember` for visibility, policy, code and reveal state. Activity recreation
or an observed change to the saved PIN or policy closes it without saving. Locking setup discards
the PIN draft and undo history. A queued PIN edit compares both original fields again inside the
transaction and skips the edit if either changed.

## Save and acknowledge

Launch [saves](../src/main/kotlin/io/screenstream/mjpeg/ui/settings/Components.kt) undispatched.
`updateData` acquires the mutex before dispatch to IO. Keep the wait, transform, missing-PIN
generation and write under `NonCancellable` to preserve admission order across screen departure.

Transform the latest saved snapshot. Save all four crop insets together, target dimensions with
content mode, and PIN with policy. Change only edited placement properties. A filter edit must
preserve the current port. Switches flip the latest saved value. Transform and storage failures
propagate. Show the group-specific Toast only while the originating group is composed.
Cancellation stays silent and validation errors stay inline.

Only [PIN, policy and protection saves](../src/main/kotlin/io/screenstream/mjpeg/ui/settings/access/AccessSettingsGroup.kt)
coordinate with [Start admission](controller.md#when-a-pin-edit-blocks-start).

1. Queue `AccessSaveChanged` before another Start tap. The controller sets `accessSaveBlocked`
   when it processes the first begin event and counts overlapping saves.
2. Send the end event in `finally`. After the last save, restart collection without preparing the
   PIN again. A failed or unchanged write may emit nothing.
3. Ignore queued snapshots from older collection generations. Clear the block only after applying
   a current snapshot, including any HTTP update, with no saves pending.

If Start came first, or the edit affects the port, backend or wrong-PIN limiter, a write can
finish after admission. The active attempt still uses its previous setup.

## Importing older preferences

[MjpegSettingsMigration](../src/main/kotlin/io/screenstream/mjpeg/settings/MjpegSettingsMigration.kt)
checks `MJPEG_settings.preferences_pb`. An existing destination `DATA` key wins even if its type or
JSON needs repair. A corrupt source or an import yielding only defaults leaves the destination unchanged.

Legacy targets swap dimensions at 90° and 270°. A legacy `MAX_FPS` of zero means Auto and values
from −3600 to −1 encode a sampling interval in seconds by magnitude. The source has no stream name.
Keep the required `web` object but omit `title` until a normal write records the device default.

Migration attempts to delete the source even on failure, before DataStore commits the result.
If deletion succeeds and commit fails, no source remains for another attempt. If deletion fails
and the file remains, the error propagates or accompanies the original failure as a suppressed
exception. A later initialization can then retry.

## Storage and recovery

Preferences DataStore holds one JSON string under `DATA` in `mjpeg.preferences_pb`. Keep this name
independent of the Gradle module name. Persist `pin.value` as text, background as `#RRGGBB` and
frame rate as `Auto`, `MaxFps` with `fps` or `SamplingInterval` with an ISO-8601 duration.
Store all three filter sets and omit the default `AspectFit` for a target. Keep tokens, cookies,
reveal state, drafts, edit policy, listener state and statistics out of storage.

The [shared store](../../../shared/src/main/kotlin/io/screenstream/shared/settings/JsonPreferencesStore.kt)
owns decoding and recovery.

1. Emit after the first read and suppress equal values. Ignore unknown keys. Missing data supplies
   defaults. An equal transform preserves valid JSON or absence. Invalid data supplies defaults for
   the transform and is replaced on save.
2. On a recoverable read or decode failure, one repair may remove a still-invalid payload.
   A successful read renews that allowance. Failed repair or another failure before success can
   yield defaults and stop observation until a successful save or fresh collection.
3. A corrupt file can be replaced with empty Preferences. A corruption exception reaching the
   flow falls back without repair. Other failures propagate. A failed controller subscription ends
   the instance.

**Recovery defaults leave protection off.** Preparing a PIN does not enable it. If the controller
applies these defaults while idle, anyone who can reach the server can watch without signing in.
During an attempt the previous protection remains until successful cleanup.

## Add or change a field

1. Choose the owning group, default and validation. Older snapshots can omit a new defaulted field.
   Normal writes omit most default values, so changing a default can also affect existing users.
   A rewrite can drop unknown fields. Check older JSON and legacy import separately.
2. Decide whether the field is live or requires idle setup. Check both policy functions and
   [controller application](controller.md#effective-settings-and-saves). Trace the value to its
   consumer and check whether it affects credentials or Start.
3. Add the editor and its [localized strings](../src/main/res/values/strings.xml). Follow the
   [image group](../src/main/kotlin/io/screenstream/mjpeg/ui/settings/images/ImageSettingsGroup.kt)
   for the matching `SettingSearchInfo` entry and row. [Search](../src/main/kotlin/io/screenstream/mjpeg/ui/settings/Search.kt)
   matches every query token against the group, label, summary and extra terms.
4. Update the [user guide](../docs/settings.md#change-settings) and verify the saved and effective
   values separately.

## Verify a change

Use [local tests](testing.md#run-local-tests) with [isolated storage](testing.md#control-clocks-and-callbacks).
Await the write and inspect the payload. Displayed defaults alone cannot establish what remains on disk.

| Check | Expected result |
| --- | --- |
| [Decode older and invalid snapshots](../src/test/kotlin/io/screenstream/mjpeg/settings/MjpegSettingsModelsTest.kt) | Missing optional values default. Invalid dormant values still fail validation. |
| [Mix locked and live changes](../src/test/kotlin/io/screenstream/mjpeg/settings/MjpegSettingsTest.kt) | The UI rejects the whole edit. Given the same proposed snapshot, the controller applies only the live fields. |
| [Queue writes and interrupt recovery](../src/test/kotlin/io/screenstream/mjpeg/settings/MjpegSettingsTest.kt) | Admitted writes commit in order even after cancellation. After failed repair, a successful save resumes observation. |
| [Fail migration commit](../src/test/kotlin/io/screenstream/mjpeg/settings/MjpegSettingsMigrationsTest.kt) | A source already deleted cannot be reimported. |
| [Change the saved PIN during editing](../src/test/kotlin/io/screenstream/mjpeg/ui/settings/access/PinTest.kt) | A stale draft cannot overwrite the new PIN. Recreation discards an unsaved draft. |
| [Leave a group during a failed save](../src/test/kotlin/io/screenstream/mjpeg/ui/settings/ComponentsTest.kt) | The departed group shows no Toast. |
| [Search translated settings](../src/test/kotlin/io/screenstream/mjpeg/ui/settings/SearchTest.kt) | All query tokens must match. Searching for a PIN policy finds just the PIN row. |
| [Delay HTTP or fail a PIN save](../src/test/kotlin/io/screenstream/mjpeg/MjpegControllerSettingsTest.kt) | A stale Start never replays. After a failed save and a fresh snapshot, a new Start can use the previous access settings. |

The controller tests cover a single pending access save. They do not establish the outcome of two
overlapping access saves.
