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

## obs-websocket 5.x

Enable the OBS WebSocket server and connect an authenticated client. The plugin
registers vendor `openstream` when obs-websocket is present. Hotkeys work independently.
Send `CallVendorRequest` with the following OBS request data, replacing the example
UUID with one from `ListCameras`.

```json
{
  "vendorName": "openstream",
  "requestType": "SetZoom",
  "requestData": {
    "sourceUuid": "11111111-1111-4111-8111-111111111111",
    "zoom": 1.5
  }
}
```

The vendor result is inside `responseData`. Check `ok` even when OBS reports
success. Failures include an `error` string. Supply only the fields below.
Camera requests require the OBS source UUID, which stays stable across renames.

| Request | requestData | Result or effect |
| --- | --- | --- |
| `ListCameras` | `{}` | `cameras` array of objects with `sourceUuid` and `name` |
| `GetStatus` | `sourceUuid` | Cached camera state, also schedules a refresh |
| `SetLens` | `sourceUuid`, `lens` string | Exact label from status |
| `SetZoom` | `sourceUuid`, `zoom` number | Ratio within zoomMin and zoomMax |
| `SetTorch` | `sourceUuid`, `enabled` boolean | Set torch on a supported lens |
| `SetFocusExposureLock` | `sourceUuid`, `enabled` boolean | Set both locks if both supported |
| `IdentifyCamera` | `sourceUuid` | Display OBS on the phone |
| `StartIsoRecording` | `{}` | Arm selected sources using the dock recording settings |
| `StopIsoRecording` | `{}` | Stop all OpenStream ISO recorders |

Status includes `sourceUuid`, `name`, `receiving`, `recording`, `lens`, `lenses`
(an array of objects with a `label` string), `zoom`, `zoomMin`, `zoomMax`,
`torchAvailable`, `torch`, capability flags `focusLock` and `aeLock`, and current
values `focusLocked` and `aeLocked`.

For commands, `ok: true` means queued. Poll status to confirm changes, especially
after connecting or switching lenses. The phone processes focus and exposure as
two separate commands, so one can take effect even if the other fails. ISO
commands run on the OBS UI thread and leave OBS program recording unchanged.
