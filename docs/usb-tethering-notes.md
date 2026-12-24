# USB Tethering (`TETHERING_NCM`) — Parked

Status: **Parked** (not implemented). Tested on Samsung Galaxy S24 (`SM-S921E`), Android 17 (SDK 37), One UI 9.0, on 2026-12-24.

## Verified constants on S24
- `TETHERING_WIFI = 0`
- `TETHERING_USB = 1`
- `TETHERING_NCM = 4`
- `dumpsys tethering`:
  - `tetherableUsbRegexs: [usb\d, rndis\d]`
  - `tetherableNcmRegexs: [ncm\d]`
  - `mUsbTetheringFunction: RNDIS`

## Why it failed (two blockers)

### 1. `TETHERING_NCM` cannot enable `IpServer` on Samsung's `usb0` interface
Calling `startTethering(TetheringRequest.Builder(4).setShouldShowEntitlementUi(false))` as UID 2000 returned `RESULT_CODE=0` initially and switched USB to `ncm,adb` (macOS showed `SAMSUNG_Android (en5)`). However, the S24 kernel created `usb0` instead of `ncm0`. Because `tetherableNcmRegexs` only matches `ncm\d`, Android failed to tether it:

```text
startTethering: TetheringRequest[ TETHERING_NCM, CONNECTIVITY_SCOPE_LOCAL, uid=2000, packageName=com.android.shell ]
UsbDeviceManager: setUsbConfig(ncm,adb)
NetdWrapper: NetdWrapper interface add, iface= usb0
Tethering: USB bcast connected:true configured:true rndis:false ncm:true
Tethering: ERROR could not enable IpServer for function NCM
```

`usb0` remained `DOWN` with no IP address, and Mac `en5` remained `status: inactive`.

(`TETHERING_USB` / `rndis0` is the phone's default USB tether mode, but macOS does not natively support RNDIS without third-party drivers.)

### 2. Switching USB gadget mode restarted `adbd` and killed the helper
Both `adbd` and `HotspotHelperMain` lived in the same cgroup (`0::/system/uid_0/pid_<adbd_pid>`). When `UsbDeviceManager` called `setUsbConfig(none)` → `setUsbConfig(ncm,adb)`, `init` restarted `adbd` and killed the entire cgroup — taking down both `HotspotHelperMain` (`PID 18221`) and the detached probe script (`PID 23900`), even with `nohup` and `PPID=1`.

The Wi-Fi hotspot (`swlan0`) stayed `UP` throughout because it runs inside the system `Tethering` service.

## Branch
- Baseline commit on `main`: `4bd1991`
- Parked branch `feat/usb-tethering-ncm` remains untouched at `4bd1991` with no USB tethering code.
