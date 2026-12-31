<div align="center">

<img src="android/app/src/main/res/mipmap-xxxhdpi/ic_launcher.png" width="104" height="104" alt="Instant Hotspot icon" />

# Instant Hotspot

**Your Android phone & tablet, natively wired into macOS — no root, no Shizuku, no cloud.**

[![macOS](https://img.shields.io/badge/macOS-14%2B%20(Apple%20Silicon)-111827?style=for-the-badge&logo=apple&logoColor=white)](#mac-app)
[![Android](https://img.shields.io/badge/Android-8.0%2B%20(API%2026–37)-16a34a?style=for-the-badge&logo=android&logoColor=white)](#android-app)
[![Swift](https://img.shields.io/badge/Swift-Menu%20Bar%20App-f97316?style=for-the-badge&logo=swift&logoColor=white)](#project-layout)
[![Kotlin](https://img.shields.io/badge/Kotlin%20%2B%20Java-Gradle-7c3aed?style=for-the-badge&logo=kotlin&logoColor=white)](#project-layout)
[![Security](https://img.shields.io/badge/Crypto-P--256%20%2B%20AES--256--GCM-0284c7?style=for-the-badge)](#ports--encryption)
[![No Root](https://img.shields.io/badge/Root-Not%20Required-475569?style=for-the-badge)](#how-it-works)

<p>
  <a href="#features">Features</a> ·
  <a href="#how-it-works">Architecture</a> ·
  <a href="#ports--encryption">Ports &amp; Crypto</a> ·
  <a href="#screen-mirroring-controls">Gestures &amp; Controls</a> ·
  <a href="#quick-start">Quick Start</a> ·
  <a href="#known-platform-limits">Limits</a>
</p>

</div>

---

**Instant Hotspot** is a local-only, encrypted macOS + Android continuity suite built around a single app on each device. It pairs over Bluetooth LE once, then gives you one-tap hotspot control, iPhone-Mirroring-style Android screen mirroring (with audio, trackpad gestures, and physical screen-off), universal text & image clipboard sync, remote Mac trackpad/keyboard input, allowlist notification mirroring, and a phone webcam feed for OBS.

> Everything stays on your Bluetooth / LAN / USB-C link. No accounts, no relays, no root, no Shizuku.

---

## Features

<table>
  <tr>
    <td width="50%" valign="top">
      <h3>📶 Two-Way Instant Hotspot</h3>
      Turn your phone's hotspot ON/OFF from the Mac menu bar over authenticated BLE, sync encrypted Wi-Fi credentials into macOS Keychain, and auto-join. Also includes a <strong>Turn ON &amp; Connect Mac</strong> button right on the phone. Supports multi-device pairing with strict target locking.
    </td>
    <td width="50%" valign="top">
      <h3>📱 Screen Mirroring + Audio</h3>
      Hardware-accelerated H.264 mirroring up to 60 fps over encrypted UDP (or optional <code>16 Mbps</code> USB-C mode via <code>adb reverse</code>), rendered zero-copy with <code>IOSurface</code> + <code>VideoToolbox</code>. Borderless rounded window with retracting bars, size presets (Small / Exact / Large), PiP pin-on-top, <code>REMOTE_SUBMIX</code> audio output, and physical screen-off (with auto-restore).
    </td>
  </tr>
  <tr>
    <td width="50%" valign="top">
      <h3>📋 Universal Clipboard (Text &amp; Images)</h3>
      Encrypted multi-device clipboard hub linking your Mac, phone, and tablet. Syncs text and full-size PNG/TIFF images with source labels, loop protection, and FIFO queue processing. Falls back to BLE for short text when off LAN.
    </td>
    <td width="50%" valign="top">
      <h3>🖱️ Phone as Mac Trackpad &amp; Keyboard</h3>
      Low-latency encrypted UDP trackpad, scroll, keyboard, and multi-finger gestures — including live-state 3/4-finger spread &amp; pinch (Show Desktop / Apps in Spotlight) verified against real macOS window state.
    </td>
  </tr>
  <tr>
    <td width="50%" valign="top">
      <h3>🔔 Allowlist Notification Sync</h3>
      Mirrors Android notifications to macOS with two-way dismiss. Strict allowlist (nothing syncs until you pick an app), per-app "Hide message text" toggle, drops <code>VISIBILITY_SECRET</code>, and never backfills alerts from while sync was off.
    </td>
    <td width="50%" valign="top">
      <h3>📷 Phone Webcam (OBS Relay)</h3>
      Streams Camera2 H.264 (720p/1080p @ 30 fps, front/back) over encrypted TCP to a Mac preview window and a loopback relay (<code>127.0.0.1:49558</code>) for OBS Virtual Camera. Includes Start/Stop controls directly from the Mac menu bar.
    </td>
  </tr>
</table>

---

## How It Works

```mermaid
flowchart LR
    Mac["macOS Menu Bar App<br/>(SwiftUI + AppKit)"]
    Phone["Android App<br/>(Kotlin + Compose)"]
    Helper["Detached Shell Helper<br/>ih_helper.jar (UID 2000)"]
    OBS["OBS Virtual Camera<br/>(Optional Loopback)"]

    Mac <-->|"BLE GATT (P-256 + HMAC)<br/>Hotspot, Pair, Endpoint, Start/Stop"| Phone
    Phone <-->|"Local Binder IPC"| Helper
    Phone -.->|"UDP 49555 · Trackpad/Keys"| Mac
    Phone <-->|"TCP 49556 · Clipboard Hub"| Mac
    Phone -.->|"TCP 49557 · Webcam H.264"| Mac
    Mac -.->|"127.0.0.1:49558"| OBS
    Phone -.->|"TCP 49559 · Notifications"| Mac
    Helper <-->|"TCP 49560 · Control/USB Media<br/>UDP 49561 · Video + Audio"| Mac
```

The Android app bootstraps a detached `ih_helper.jar` process once via built-in **Wireless debugging** (no PC or Shizuku needed after setup). The helper runs under `UID 2000` (`shell`) to handle hotspot toggling, clipboard access, `VirtualDisplay` capture, input injection, `REMOTE_SUBMIX` audio capture, and `SurfaceControl` display power toggling.

---

## Ports & Encryption

Every device pairs once using **commit-then-reveal P-256 ECDH** with a 6-digit SAS code. Each subsystem derives its own **isolated AES-256-GCM key** via `HKDF-SHA256` from the paired device key, with monotonic sequence numbers and replay protection.

| Channel | Transport | HKDF Info Label | Purpose |
| :--- | :--- | :--- | :--- |
| **Control & Pairing** | BLE GATT | `IH-AP-CREDS-KEY-V1`, `IH-CLIP-KEY-V1` | Hotspot ON/OFF, Wi-Fi creds, live Mac IP, Start/Stop Mirror & Webcam, BLE clipboard fallback |
| **Trackpad & Keyboard** | `UDP 49555` | `IH-INPUT-KEY-V1` | Cursor, clicks, scroll, typing, 3/4-finger swipes & spread/pinch gestures |
| **Universal Clipboard** | `TCP 49556` | `IH-UCLIPS-KEY-V1` | Multi-device text & image clipboard sync hub |
| **Webcam Stream** | `TCP 49557` | `IH-WEBCAM-KEY-V1` | Camera2 H.264 feed from phone to Mac preview |
| **OBS Relay** | `127.0.0.1:49558` | *(loopback only)* | Local H.264 relay for OBS Virtual Camera |
| **Notification Sync** | `TCP 49559` | `IH-NOTIF-KEY-V1` | Allowlist-only Android → Mac alerts + two-way dismiss |
| **Screen Mirroring** | `TCP 49560` + `UDP 49561` | `IH-MIRROR-KEY-V1` | H.264 video, `REMOTE_SUBMIX` audio, touch/pinch/nav control (USB-C tunnels all over `127.0.0.1:49560`) |

**Privacy rules baked in:** no cloud servers, no telemetry, and logs never record screen pixels, audio samples, typed text, clipboard contents, notification text, Wi-Fi passwords, keys, or nonces.

---

## Screen Mirroring Controls

| Action | Gesture / Control |
| :--- | :--- |
| **Swipe / Scroll** | 2-finger trackpad drag (native direction, hard-flick anti-reversal filtering) |
| **Pinch to Zoom** | 2-finger trackpad pinch at cursor |
| **Home** | 3-finger swipe up **or** single-click the home bar |
| **Recents** | 3-finger swipe up & hold (`0.34s`) **or** double-click / hold the home bar |
| **Back** | 3-finger horizontal swipe — stretches an edge arrow pill; triggers only on release past the limit |
| **Top & Bottom Bars** | Hover top or bottom edge (configurable delay, default `0.25s`) to reveal both outside the screen |
| **Brightness / Volume** | Click the sun or speaker icon in the top bar to expand inline sliders |
| **Window Size** | Top-right dropdown: **Small**, **Exact**, **Large** (free resizing snaps near presets) |
| **Pin on Top (PiP)** | Bottom-right PiP icon floats the window above all apps and full-screen Spaces |
| **Device Screen OFF** | Moon icon turns the physical panel off while mirroring (remembered per device, auto-restores on stop/close/wake) |
| **Stop Mirroring** | Clicking `×` or pressing `Cmd+W` stops the stream, Mac audio, and device encoder immediately |

> **Optional USB-C mode:** Off by default. Enable **USB-C mode (wired, optional)** on the phone, click **USB-C** in the Mac menu bar (runs `adb reverse tcp:49560 tcp:49560`), then **Start Mirror** for `16 Mbps` low-latency wired mirroring.

---

## Quick Start

### Prerequisites

- **Mac:** macOS 14+ (Apple Silicon), Swift Command Line Tools (`swiftc`)
- **Android:** API 26+ (tested on Galaxy S24 / Android 17 and Galaxy Tab A9 / Android 16), Wireless debugging enabled once to bootstrap the helper
- **Build tools:** JDK 17, Gradle, Android SDK (`build-tools/36.0.0`, `platforms/android-36`)

### Mac App

```bash
# Build Mac app bundle -> mac/build/InstantHotspot.app
./mac/build.sh

# Build, install to /Applications/InstantHotspot.app, and launch
./mac/install.sh
```

> **Tip:** To avoid macOS re-prompting for Keychain/Bluetooth/Location permissions on rebuild, create a self-signed Code Signing certificate named `Instant Hotspot Local Signing` in Keychain Access (or pass `SIGN_IDENTITY="..."`).

### Android App

```bash
cd android
./gradlew :app:assembleDebug
adb install -r -t app/build/outputs/apk/debug/app-debug.apk
```

1. Open **Instant Hotspot** on the phone/tablet.
2. Follow the in-app **Wireless debugging** steps once to pair and start the helper (Wireless debugging can be turned off afterward).
3. Tap **Enable Pairing (2 min)**, choose **Pair** in the Mac menu bar, and verify the 6-digit code.

---

## Project Layout

```text
.
├── android/
│   ├── app/                  # Jetpack Compose UI, WebcamStreamer, NotificationSyncService, Screens
│   ├── ble-service/          # Foreground BLE GATT server, pairing, clipboard & universal clipboard client
│   ├── adb-engine/           # Built-in Wireless debugging pairing & helper bootstrap
│   ├── core-protocol/        # Shared Binder IPC constants & models
│   └── hotspot-helper/       # Detached UID-2000 Java helper (ih_helper.jar), Mirror server & audio
├── mac/
│   ├── Sources/              # Native SwiftUI/AppKit menu bar app, receivers, decoders & windowing
│   ├── Resources/            # AppIcon.icns
│   ├── build.sh              # swiftc + codesign build script
│   └── install.sh            # Installs & launches /Applications/InstantHotspot.app
└── docs/
    └── usb-tethering-notes.md # Parked research notes on TETHERING_NCM
```

---

## Known Platform Limits

- **Secure / password screens (`FLAG_SECURE`):** Unrooted Android 15–17 blacks out protected windows (banking, lock screens, password prompts) during screen capture. You can still type into a focused field from your Mac keyboard or unlock directly on the phone.
- **Audio capture (`REMOTE_SUBMIX`):** Captures media playback (`STREAM_MUSIC`). Voice-call/earpiece streams (`STREAM_VOICE_CALL`) remain on the phone.
- **Screen-off touch input:** Disabling the physical display via `SurfaceControl` leaves the digitizer active on unrooted devices so `FLAG_SECURE` prompts remain unlockable.
- **Virtual webcam direction:** Phone → Mac works via OBS loopback (`127.0.0.1:49558`). Native macOS `CMIOExtension` requires an Apple Developer account, and Mac → Android virtual camera requires root/custom camera HAL.
- **Self-signed Mac builds:** Rebuilding without a paid Developer ID (`TeamIdentifier`) triggers occasional Keychain prompts due to changed binary `cdhash`.

---

## Development History

Work is organized across focused feature branches (all pushed alongside `main`):

`feat/usb-tethering-ncm` (parked) → `feat/clipboard-sync` → `feat/remote-input` → `feat/universal-clipboard` *(tag: `pre-pinch-spread-gestures`)* → `feat/multi-pinch-gestures` → `feat/webcam` → `feat/notification-sync` → `feat/screen-mirroring` → `main`

<div align="center">
  <br />
  <sub>Built for fast, private, root-free Mac + Android continuity.</sub>
</div>
