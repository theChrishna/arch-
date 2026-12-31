<div align="center">

<img src="android/app/src/main/res/mipmap-xxxhdpi/ic_launcher.png" width="84" height="84" alt="Archē" />

# Archē

*Android phone and tablet continuity for macOS.*

Local. Encrypted. No root, no accounts, no cloud.

![macOS 14+](https://img.shields.io/badge/macOS-14%2B-18181b?style=flat-square)
![Android 8+](https://img.shields.io/badge/Android-8%2B-18181b?style=flat-square)
![Local Only](https://img.shields.io/badge/Connection-Local%20Only-18181b?style=flat-square)

</div>

---

**Archē** pairs your Mac with your Android phone and tablet once over Bluetooth, then brings them together in a single lightweight app on each device.

### What it does

| Feature | Summary |
| :--- | :--- |
| **Instant Hotspot** | Toggle your phone's hotspot from the Mac menu bar, or connect your Mac directly from the phone. |
| **Screen Mirroring** | Control your phone or tablet in a borderless window with audio, smooth gestures, size presets, and optional USB-C mode. |
| **Shared Clipboard** | Copy text or images on one device and paste on any other. |
| **Remote Trackpad** | Use your phone or tablet screen as a trackpad and keyboard for your Mac. |
| **Notifications** | Mirror only the apps you choose, with two-way dismiss. |
| **Webcam** | Stream your phone camera to a Mac preview window or OBS. |

---

### How it works

```mermaid
flowchart LR
    M["Mac"] <-->|"Bluetooth — pair once"| P["Phone / Tablet"]
    M <-.->|"Direct Wi-Fi, Hotspot, or USB-C"| P
```

Pair once with a 6-digit code. Everything flows directly between your devices — no servers, no sign-in, nothing stored in the cloud.

---

### Mirroring controls

| Gesture | Action |
| :--- | :--- |
| Two-finger swipe | Scroll and navigate smoothly |
| Two-finger pinch | Zoom in and out |
| Three-finger swipe up | Home *(hold to open Recents)* |
| Three-finger horizontal swipe | Back *(release past the edge indicator)* |
| Home bar | Click for Home · Double-click or hold for Recents |

Hover the **top** or **bottom** edge to reveal the controls (brightness, volume, size presets, navigation, Screen Off, and pin on top). Close the window (`Cmd+W`) to stop mirroring and save battery.

---

### Getting started

1. Install **Archē** on your Mac and on your Android phone or tablet.
2. Complete the one-time **Wireless debugging** step inside the Android app *(it can be turned off afterward)*.
3. Tap **Enable Pairing** on Android, choose **Pair** in the Mac menu bar, and confirm the 6-digit code.

---

### Good to know

- **Protected screens:** Banking and password apps are kept black by Android for security; unlock them on the phone or type blind from your Mac keyboard.
- **Audio:** Media playback routes to your Mac's selected output. Phone call audio stays on the phone.
- **Screen Off:** Dims the physical display while mirroring and restores it automatically when you stop.

<br />

<details>
<summary>Build from source</summary>

<br />

**Mac** *(macOS 14+, Apple Silicon, `swiftc`)*
```bash
./mac/install.sh
```

**Android** *(API 26+, JDK 17, Android SDK)*
```bash
cd android
./gradlew :app:assembleDebug
adb install -r -t app/build/outputs/apk/debug/app-debug.apk
```

</details>

<div align="center">
  <br />
  <sub>Archē — built for quiet, private continuity.</sub>
</div>
