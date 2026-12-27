#!/bin/zsh
set -euo pipefail

DIR="$(cd "$(dirname "$0")" && pwd)"
BUILD_APP="$DIR/build/InstantHotspot.app"
DEST_APP="/Applications/InstantHotspot.app"
BUNDLE_ID="com.instanthotspot.mac"

# 1. Build the latest app bundle (uses stable signing identity if available).
"$DIR/build.sh"

# 2. Quit any running copy (from /Applications or build/).
if pgrep -x InstantHotspot >/dev/null 2>&1; then
  echo "Quitting running Instant Hotspot..."
  osascript -e "tell application id \"$BUNDLE_ID\" to quit" >/dev/null 2>&1 || true
  for _ in {1..15}; do
    if ! pgrep -x InstantHotspot >/dev/null 2>&1; then
      break
    fi
    sleep 0.2
  done
  if pgrep -x InstantHotspot >/dev/null 2>&1; then
    pkill -x InstantHotspot || true
    sleep 0.5
  fi
fi

# 3. Replace /Applications/InstantHotspot.app cleanly, preserving signature and metadata.
if [[ ! -w "/Applications" ]]; then
  echo "ERROR: /Applications is not writable by $(whoami)." >&2
  exit 1
fi
rm -rf "$DEST_APP"
ditto "$BUILD_APP" "$DEST_APP"
codesign --verify --strict "$DEST_APP"

# 4. Launch the installed copy.
open "$DEST_APP"
echo "Installed and launched $DEST_APP"
