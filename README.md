<div align="center">

<img src="android/app/src/main/res/mipmap-xxxhdpi/ic_launcher.png" width="96" height="96" alt="Archē" />

# Archē

### Your Android phone & tablet, feeling right at home on your Mac.

One app on your Mac. One app on your phone & tablet.
**No root. No accounts. No cloud.**

![macOS](https://img.shields.io/badge/Mac-macOS%2014%2B-111827?style=flat-square&logo=apple&logoColor=white)
![Android](https://img.shields.io/badge/Android-Phone%20%26%20Tablet-16a34a?style=flat-square&logo=android&logoColor=white)
![Private](https://img.shields.io/badge/Private-Local%20%26%20Encrypted-0284c7?style=flat-square)

</div>

---

## ✨ What it does

<table>
  <tr>
    <td align="center" width="33%">
      <h3>📶<br/>Instant Hotspot</h3>
      Turn your phone's hotspot on or off from your Mac — or connect your Mac straight from your phone.
    </td>
    <td align="center" width="33%">
      <h3>📱<br/>Screen Mirroring</h3>
      Use your phone or tablet on your Mac in a borderless window, with sound, smooth gestures, and screen-off mode.
    </td>
    <td align="center" width="33%">
      <h3>📋<br/>Shared Clipboard</h3>
      Copy text or images on one device. Paste on any of the others — Mac, phone, or tablet.
    </td>
  </tr>
  <tr>
    <td align="center" width="33%">
      <h3>🖱️<br/>Phone as Trackpad</h3>
      Control your Mac with your phone or tablet screen — cursor, typing, scrolling, and multi-finger gestures.
    </td>
    <td align="center" width="33%">
      <h3>🔔<br/>Notifications</h3>
      Pick only the apps you want mirrored to your Mac. Dismiss on one side, gone on both.
    </td>
    <td align="center" width="33%">
      <h3>📷<br/>Phone Webcam</h3>
      Stream your phone's camera straight to your Mac preview or OBS for calls and streams.
    </td>
  </tr>
</table>

---

## 🧭 How it works

```mermaid
flowchart LR
    M["💻 Mac<br/>Menu Bar App"]
    B["🔵 Bluetooth<br/>(Pair once)"]
    P["📱 Phone / Tablet<br/>Same Wi-Fi or USB-C"]

    M <--> B <--> P
    M <-.->|"Direct & Encrypted"| P
```

1. **Pair once** — match a 6-digit code over Bluetooth.
2. **Stays local** — everything travels straight between your devices (Wi-Fi, hotspot, or optional USB-C cable).
3. **Nothing leaves your desk** — no login, no servers, no tracking.

---

## 🖐️ Mirroring Gestures

```
┌──────────────────────────────────────────────────────────┐
│  2 fingers  ↕ ↔     Scroll & swipe smoothly              │
│  2 fingers  🤏      Pinch to zoom in & out               │
│  3 fingers  ↑       Go Home                              │
│  3 fingers  ↑ hold  Open Recents                         │
│  3 fingers  ← →     Edge Back arrow (release to go back) │
│  Home bar   click   Go Home  ·  Hold / 2× click Recents  │
└──────────────────────────────────────────────────────────┘
```

<div align="center">

| Top Bar *(hover top edge)* | Bottom Bar *(hover bottom edge)* |
| :---: | :---: |
| ☀️ Brightness · 🔊 Volume · Size (**Small / Exact / Large**) | Back · Home · Recents · Wake · 🌙 Screen Off · 📌 Pin on top |

<sub>Close the window (`×` or `Cmd+W`) to stop mirroring immediately and save battery.</sub>

</div>

---

## 🚀 Getting Started

1. **Install** the app on your **Mac** and your **Android** phone or tablet.
2. **One-time setup** on Android — follow the in-app Wireless debugging step *(you can turn it off right after)*.
3. **Pair** — tap **Enable Pairing** on Android, pick **Pair** on Mac, and confirm the 6-digit code.

> **Optional USB-C mode:** Plug in your phone, toggle **USB-C mode** on the phone, click **USB-C** on the Mac, and hit **Start Mirror** for ultra-smooth wired mirroring.

---

## ⚠️ Good to Know

| | |
| :--- | :--- |
| **Password & banking apps** | Android hides protected screens as black — you can still unlock them on the phone or type blind from your Mac. |
| **Calls & earpiece audio** | Media audio (YouTube, music, games) plays on your Mac; phone call audio stays on the phone. |
| **Screen Off** | Turns your phone's screen dark while mirroring to save battery, and turns it back on when you stop. |

---

<details>
<summary><b>🛠️ Build from source (for developers)</b></summary>

<br/>

**Mac** *(macOS 14+, Apple Silicon, `swiftc`)*
```bash
./mac/install.sh   # builds, installs to /Applications, and launches
```

**Android** *(API 26+, JDK 17, Android SDK)*
```bash
cd android
./gradlew :app:assembleDebug
adb install -r -t app/build/outputs/apk/debug/app-debug.apk
```

*Layout:* `mac/` (SwiftUI menu bar app) · `android/` (Compose app, BLE service, helper) · `docs/` (extra notes)

</details>

<div align="center">
  <br />
  <sub>Made for a simpler Mac + Android ecosystem.</sub>
</div>
