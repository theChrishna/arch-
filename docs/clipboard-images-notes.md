# Clipboard Image Sync — Feasibility Proof (Parked)

Status: **Proven on S24, not built yet.** Tested on Samsung Galaxy S24 (`SM-S921E`), Android 17 (SDK 37), One UI 9.0, on 2026-12-28.

## Test setup
- Tested unlocked (`showing=false`) with the Instant Hotspot app Activity closed, running as `com.android.shell` (`UID 2000`).
- No image contents, filenames from copied sources, or URLs were logged.
- `com.android.shell` holds `READ_CLIPBOARD_IN_BACKGROUND`, `MANAGE_EXTERNAL_STORAGE`, `READ_EXTERNAL_STORAGE`, `WRITE_EXTERNAL_STORAGE`, and `READ_MEDIA_VISUAL_USER_SELECTED`.

## Read results (all passed)

| Source | Status | URI scheme & authority | MIME / Format | Size |
| --- | --- | --- | --- | --- |
| Samsung Screenshot (`com.samsung.android.app.smartcapture`) | OK | `content://` `com.samsung.android.app.smartcapture.fileprovider` | `image/jpeg` (`JPEG`) | `450,101` B, `512,432` B |
| Chrome (`com.android.chrome`) | OK | `content://` `com.android.chrome.FileProvider` | `image/jpeg` (`JPEG`) | `17,473` B |
| Samsung Gallery (`com.sec.android.gallery3d`) | OK | `content://` `media` (`MediaStore`) | `image/jpeg` (`JPEG`) | `701,418` B |

## Write + paste result (passed)
- Inserted a synthetic 200×200 PNG (`590` B) into `MediaStore` (`content://media/external/images/media`), cleared `is_pending`, and set it on the clipboard via `IClipboard.setPrimaryClip` (`image/png`).
- User confirmed pasting the image worked cleanly in **Samsung Notes**, **Messages**, and **WhatsApp**.
- Synthetic test image, folder, and clipboard entry were deleted afterward (`No result found.`, `CLEAR_OK`).

## Why not built yet
- Real screenshots (`440–500 KB`) and Gallery images (`685 KB`) are too large for fast/reliable BLE sync.
- Build image clipboard sync over **Wi-Fi / Tailscale** in a later phase, keeping BLE strictly for hotspot control and short text clips (`<= 4 KB`).
