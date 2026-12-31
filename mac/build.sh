#!/bin/zsh
set -euo pipefail

DIR="$(cd "$(dirname "$0")" && pwd)"
APP="$DIR/build/InstantHotspot.app"
ICON_SRC="$DIR/Resources/AppIcon.icns"
SIGN_CONFIG="$HOME/.config/instanthotspot/sign_identity"

rm -rf "$APP"
mkdir -p "$APP/Contents/MacOS" "$APP/Contents/Resources"

swiftc \
  -O \
  -target arm64-apple-macosx14.0 \
  -framework SwiftUI \
  -framework AppKit \
  -framework CoreBluetooth \
  -framework CoreWLAN \
  -framework CoreLocation \
  -framework Network \
  -framework ApplicationServices \
  -framework VideoToolbox \
  -framework CoreMedia \
  -framework CoreVideo \
  -framework CoreImage \
  -framework AVFoundation \
  -framework UserNotifications \
  -framework ServiceManagement \
  -framework CryptoKit \
  -framework Security \
  -o "$APP/Contents/MacOS/InstantHotspot" \
  "$DIR/Sources/BleProtocol.swift" \
  "$DIR/Sources/KeychainStore.swift" \
  "$DIR/Sources/WifiJoiner.swift" \
  "$DIR/Sources/BleManager.swift" \
  "$DIR/Sources/ClipboardSyncManager.swift" \
  "$DIR/Sources/UniversalClipboardHub.swift" \
  "$DIR/Sources/MultiPinchGestureHandler.swift" \
  "$DIR/Sources/RemoteInputServer.swift" \
  "$DIR/Sources/WebcamReceiver.swift" \
  "$DIR/Sources/WebcamPreviewWindow.swift" \
  "$DIR/Sources/NotificationSyncReceiver.swift" \
  "$DIR/Sources/ScreenMirrorReceiver.swift" \
  "$DIR/Sources/ScreenMirrorAudioPlayer.swift" \
  "$DIR/Sources/MirrorTrackpadGestures.swift" \
  "$DIR/Sources/ScreenMirrorWindow.swift" \
  "$DIR/Sources/LaunchAtLogin.swift" \
  "$DIR/Sources/InstantHotspotApp.swift"

if [[ -f "$ICON_SRC" ]]; then
  cp "$ICON_SRC" "$APP/Contents/Resources/AppIcon.icns"
fi

cat > "$APP/Contents/Info.plist" <<'PLIST'
<?xml version="1.0" encoding="UTF-8"?>
<!DOCTYPE plist PUBLIC "-//Apple//DTD PLIST 1.0//EN" "http://www.apple.com/DTDs/PropertyList-1.0.dtd">
<plist version="1.0">
<dict>
    <key>CFBundleExecutable</key>
    <string>InstantHotspot</string>
    <key>CFBundleIdentifier</key>
    <string>com.instanthotspot.mac</string>
    <key>CFBundleName</key>
    <string>Instant Hotspot</string>
    <key>CFBundleDisplayName</key>
    <string>Instant Hotspot</string>
    <key>CFBundleIconFile</key>
    <string>AppIcon</string>
    <key>CFBundlePackageType</key>
    <string>APPL</string>
    <key>CFBundleShortVersionString</key>
    <string>0.4.0</string>
    <key>CFBundleVersion</key>
    <string>1</string>
    <key>LSMinimumSystemVersion</key>
    <string>14.0</string>
    <key>LSUIElement</key>
    <true/>
    <key>NSBluetoothAlwaysUsageDescription</key>
    <string>Instant Hotspot uses Bluetooth LE to turn your paired Android phone's hotspot on and off without needing internet.</string>
    <key>NSLocationUsageDescription</key>
    <string>Instant Hotspot needs Location access so macOS allows scanning for and automatically joining your phone's Wi-Fi hotspot.</string>
    <key>NSLocationWhenInUseUsageDescription</key>
    <string>Instant Hotspot needs Location access so macOS allows scanning for and automatically joining your phone's Wi-Fi hotspot.</string>
</dict>
</plist>
PLIST

# Resolve a stable code-signing identity so macOS keeps Keychain, Location, and Bluetooth
# permissions across rebuilds.
IDENTITY="${SIGN_IDENTITY:-}"
if [[ -z "$IDENTITY" && -f "$SIGN_CONFIG" ]]; then
  IDENTITY="$(head -n 1 "$SIGN_CONFIG" | sed 's/^[[:space:]]*//;s/[[:space:]]*$//')"
fi

if [[ -z "$IDENTITY" ]]; then
  VALID_IDS="$(security find-identity -v -p codesigning 2>/dev/null || true)"
  IDENTITY="$(echo "$VALID_IDS" | sed -n 's/.*"\(Instant Hotspot[^"]*\)".*/\1/p' | head -n 1)"
  if [[ -z "$IDENTITY" ]]; then
    IDENTITY="$(echo "$VALID_IDS" | sed -n 's/.*"\(Apple Development:[^"]*\)".*/\1/p' | head -n 1)"
  fi
  if [[ -z "$IDENTITY" ]]; then
    IDENTITY="$(echo "$VALID_IDS" | sed -n 's/.*"\(Developer ID Application:[^"]*\)".*/\1/p' | head -n 1)"
  fi
fi

if [[ -n "$IDENTITY" ]]; then
  codesign --force --sign "$IDENTITY" --timestamp=none "$APP"
  codesign --verify --strict "$APP"
  echo "Signed with identity: $IDENTITY"
else
  echo "WARNING: No code-signing identity found — falling back to ad-hoc signing ('-')." >&2
  echo "WARNING: Create a self-signed Code Signing certificate named 'Instant Hotspot Local Signing'" >&2
  echo "WARNING: in Keychain Access (or set SIGN_IDENTITY) so macOS stops re-prompting on rebuild." >&2
  codesign --force --sign - "$APP"
fi

echo "Built $APP"
