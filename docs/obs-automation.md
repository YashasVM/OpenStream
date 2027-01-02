# OBS automation

## Hotkeys

In **Settings → Hotkeys**, search for **OpenStream**. OBS stores these frontend
bindings in the current profile. All start unbound and fire on press. Camera
actions target the source selected in **OpenStream Camera Control**.

| Name after “OpenStream:” | Action |
| --- | --- |
| Next lens | Cycle through reported lens labels |
| Switch front/back | Switch between Front and 1× when available |
| Zoom in / Zoom out | Step by 0.1× within the reported range |
| Toggle torch | Invert the reported torch state |
| Toggle AF/AE lock | Lock both, or unlock if both were locked |
| Identify phone | Display OBS on the phone |
| Toggle ISO recording | Stop all if any are recording, otherwise start selected cameras |

## Batch WB & exposure matching

In the dock's **All cameras** tab (or **Match All** in the **Camera** tab, or
`MatchCameras` over obs-websocket), choose a connected reference camera—use
**Identify** to flash OBS on the phone if needed—and click **Match WB & Exposure**.

- **Copies settings, does not calibrate colour.** Different phone lenses and
  sensors still render colour and exposure differently even at identical settings.
- **Per-phone limits and frame rate.** ISO, EV compensation, shutter speed, and
  white balance modes are clamped to each phone's reported ranges. Exposure time
  is also capped at each camera's frame period (`1 / fps`), so a 1/30 s shutter
  from a 30 fps camera is clamped to 1/60 s on a 60 fps camera.
- **Unsupported controls are skipped.** Cameras that lack manual white balance
  and exposure controls (and manual SRT sources or offline cameras) are skipped
  rather than failing the batch. The overview reports per camera what was
  applied, clamped, partially applied, skipped, or failed.
- **Reference in auto mode.** When the reference camera is in auto exposure
  and/or auto white balance, matching switches targets to auto exposure/WB and
  copies the reference's exposure compensation, AE lock, and AWB lock states
  instead of fixed manual ISO/shutter values.

## Scene-bound camera presets

Link a saved preset to the active program scene in the dock's **Camera presets**
section (or with `LinkScenePreset`).

- **Fast scene changes.** Each scene change invalidates earlier in-flight
  recalls immediately, so only the latest scene's settings take effect and stale
  results are dropped.
- **Cameras offline at scene change.** If a linked camera is disconnected when
  the scene goes live, OpenStream queues a pending recall for that scene and
  applies the preset once the camera comes online—unless you switched scenes or
  adjusted that camera manually first.
- **Renamed and deleted scenes.** Linked scenes are tracked by OBS scene UUID so
  renaming a scene migrates its preset links automatically. Deleting a scene
  cleans up its links within the active scene collection without affecting other
  scene collections; deleted links stay cached in memory until the scene
  collection changes or OBS restarts so OBS Undo restores them automatically.
  Scene names are matched verbatim, including any leading or trailing spaces.
- **A camera in several scenes.** A camera can link different presets in
  different scenes. Entering a scene with no link for that camera leaves its
  current settings untouched.
- **Manual changes after recall are kept.** Any manual change made in the dock,
  via hotkeys, via batch matching, or over obs-websocket stays in effect for the
  remainder of the active scene and cancels any pending scene recall for that
  camera. Saved presets are not modified. Leaving the scene and switching back
  later recalls the linked preset again.

## obs-websocket 5.x

Enable the OBS WebSocket server and connect an authenticated client. The plugin
registers vendor `openstream` when obs-websocket is present. Hotkeys work independently.
Send `CallVendorRequest` with the following OBS request data, replacing the example
UUID with one from `ListCameras`.

```json
{
  "vendorName": "openstream",
  "requestType": "SetExposure",
  "requestData": {
    "sourceUuid": "11111111-1111-4111-8111-111111111111",
    "mode": "manual",
    "exposureTimeNs": 16666666,
    "sensitivityIso": 400
  }
}
```

### Example: list presets, match cameras, and adjust white balance

```json
{
  "vendorName": "openstream",
  "requestType": "ListPresets",
  "requestData": {}
}
```

```json
{
  "vendorName": "openstream",
  "requestType": "SetWhiteBalance",
  "requestData": {
    "sourceUuid": "11111111-1111-4111-8111-111111111111",
    "mode": 5,
    "awbLocked": true
  }
}
```

```json
{
  "vendorName": "openstream",
  "requestType": "ApplyPreset",
  "requestData": {
    "sourceUuid": "11111111-1111-4111-8111-111111111111",
    "preset": "Interview"
  }
}
```

The vendor result is inside `responseData`. Check `ok` even when OBS reports
success. Failures include an `error` string. Unknown parameters, wrong types,
non-finite numbers, and out-of-range values are rejected before anything is sent
to the phone. Camera requests require the OBS source UUID, which stays stable
across renames. Responses never include pairing URLs, reservation tokens, or
network credentials.

| Request | requestData | Result or effect |
| --- | --- | --- |
| `ListCameras` | `{}` | `cameras` array of objects with `sourceUuid` and `name` |
| `GetStatus` | `sourceUuid` | Cached camera state (including exposure, WB, orientation, connection), also schedules a refresh |
| `SetLens` | `sourceUuid`, `lens` string | Exact label from status |
| `SetZoom` | `sourceUuid`, `zoom` number | Ratio within `zoomMin` and `zoomMax` |
| `SetTorch` | `sourceUuid`, `enabled` boolean | Set torch on a supported lens |
| `SetFocusExposureLock` | `sourceUuid`, `enabled` boolean | Set both locks if both supported |
| `SetExposure` | `sourceUuid`, plus one or more of `mode` (`"auto"` \| `"manual"`), `exposureCompensation` int, `exposureTimeNs` int, `sensitivityIso` int, `aeLocked` bool | Set auto/manual exposure, EV steps, or AE lock within the phone's reported ranges and frame-rate shutter cap (`1 / fps`, reflected in `GetStatus`'s `exposureTimeMaxNs`; `manual` requires both `exposureTimeNs` and `sensitivityIso`; `aeLocked: true` is rejected in manual mode). Saved full-preset recall (`ApplyPreset` / scene recall) keeps each phone's full sensor range without applying an extra FPS cap. |
| `SetWhiteBalance` | `sourceUuid`, plus one or both of `mode` int, `awbLocked` bool | Set white balance mode from `whiteBalanceModes` and/or AWB lock |
| `SetOrientation` | `sourceUuid`, plus one or both of `orientationLock` (`"auto"`, `"0"`, `"90"`, `"180"`, `"270"`), `mirror` bool | Set remote orientation lock and horizontal mirror when `frameTransformSupported` is true |
| `ConnectCamera` | `sourceUuid` | Connect the camera source using the same persisted path as the dock Connect button |
| `DisconnectCamera` | `sourceUuid` | Disconnect the camera source and release the phone using the same persisted path as the dock Disconnect button |
| `IdentifyCamera` | `sourceUuid` | Display OBS on the phone |
| `ListPresets` | `{}` | `presets` array of saved preset objects and `sceneLinks` array of `{scene, sourceUuid, preset}` objects |
| `ApplyPreset` | `sourceUuid`, `preset` string | Queue a saved preset on a connected non-manual camera (overrides any pending scene recall for that camera) |
| `SavePreset` | `sourceUuid`, `preset` string | Capture current settings from a connected non-manual camera and save under `preset` |
| `DeletePreset` | `preset` string | Delete a saved preset and all of its scene links |
| `LinkScenePreset` | `scene` string, `sourceUuid`, `preset` string | Link a saved preset to a camera in the named OBS scene |
| `UnlinkScenePreset` | `scene` string, `sourceUuid` | Remove the scene link for a camera |
| `MatchCameras` | `sourceUuid` | Copy white balance and exposure settings from `sourceUuid` to all other connected non-manual cameras (same logic as **Match WB & Exposure**; does not calibrate colour) |
| `StartIsoRecording` | `{}` | Arm selected sources using the dock recording settings |
| `StopIsoRecording` | `{}` | Stop all OpenStream ISO recorders |

### `GetStatus` fields

`GetStatus` returns:
- Identity & connection: `sourceUuid`, `name`, `enabled`, `receiving`, `recording`, optional `fps`
- Lens, zoom & torch: `lens`, `lenses` (`[{"label": ...}]`), `zoom`, `zoomMin`, `zoomMax`, `torchAvailable`, `torch`
- Locks: capability flags `focusLock`, `aeLock`, `awbLock`, and current values `focusLocked`, `aeLocked`, `awbLocked`
- Exposure: `exposureCompensation`, `exposureMin`, `exposureMax`, `exposureStep`, `manualExposureSupported`, `manualExposure`, `exposureTimeMinNs`, `exposureTimeMaxNs` (capped for the camera's FPS), `isoMin`, `isoMax`, plus `exposureTimeNs` and `sensitivityIso` when `manualExposure` is `true`
- White balance: `whiteBalanceMode`, `whiteBalanceModeName`, `whiteBalanceModes` (`[{"mode": 1, "name": "Auto"}, ...]`)
- Orientation: `frameTransformSupported`, `orientationLock`, `mirror`

For commands, `ok: true` means validated and queued—websocket callbacks never
block on phone network I/O or the OBS UI thread. Poll `GetStatus` or
`ListPresets` to confirm changes, especially after connecting, switching lenses,
or saving presets. The phone processes multi-step controls as separate commands,
so one can take effect even if a later one fails. Dock/UI actions (`StartIsoRecording`,
`StopIsoRecording`, `ConnectCamera`, `DisconnectCamera`, `SavePreset`,
`DeletePreset`, `LinkScenePreset`, `UnlinkScenePreset`, `MatchCameras`) run on
the OBS UI thread and reject requests arriving during OBS shutdown.
