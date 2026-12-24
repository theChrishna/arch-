#!/bin/zsh
set -euo pipefail

DIR="$(cd "$(dirname "$0")" && pwd)"
APP="$DIR/build/InstantHotspot.app"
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
  -framework CryptoKit \
  -framework Security \
  -o "$APP/Contents/MacOS/InstantHotspot" \
  "$DIR/Sources/BleProtocol.swift" \
  "$DIR/Sources/KeychainStore.swift" \
  "$DIR/Sources/WifiJoiner.swift" \
  "$DIR/Sources/BleManager.swift" \
  "$DIR/Sources/InstantHotspotApp.swift"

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
    <key>CFBundlePackageType</key>
    <string>APPL</string>
    <key>CFBundleShortVersionString</key>
    <string>0.3.0</string>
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

codesign --force --sign - "$APP"
echo "Built $APP"
