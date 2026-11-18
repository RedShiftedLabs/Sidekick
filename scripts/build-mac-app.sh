#!/usr/bin/env bash
# Build MirrorGuard.app native macOS bundle
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
ROOT_DIR="$(cd "${SCRIPT_DIR}/.." && pwd)"
APP_DIR="${ROOT_DIR}/MirrorGuardApp"
BUILD_DIR="${APP_DIR}/.build/debug"
BUNDLE_DIR="${ROOT_DIR}/MirrorGuard.app"

echo "==> Building MirrorGuard macOS app with swift build..."
cd "${APP_DIR}"
swift build

echo "==> Packaging ${BUNDLE_DIR}..."
rm -rf "${BUNDLE_DIR}"
mkdir -p "${BUNDLE_DIR}/Contents/MacOS"
mkdir -p "${BUNDLE_DIR}/Contents/Resources"

cp "${BUILD_DIR}/MirrorGuard" "${BUNDLE_DIR}/Contents/MacOS/MirrorGuard"
chmod +x "${BUNDLE_DIR}/Contents/MacOS/MirrorGuard"

cat << 'EOF' > "${BUNDLE_DIR}/Contents/Info.plist"
<?xml version="1.0" encoding="UTF-8"?>
<!DOCTYPE plist PUBLIC "-//Apple//DTD PLIST 1.0//EN" "http://www.apple.com/DTDs/PropertyList-1.0.dtd">
<plist version="1.0">
<dict>
    <key>CFBundleDevelopmentRegion</key>
    <string>en</string>
    <key>CFBundleExecutable</key>
    <string>MirrorGuard</string>
    <key>CFBundleIdentifier</key>
    <string>com.mirrorguard.mac</string>
    <key>CFBundleInfoDictionaryVersion</key>
    <string>6.0</string>
    <key>CFBundleName</key>
    <string>MirrorGuard</string>
    <key>CFBundleDisplayName</key>
    <string>MirrorGuard</string>
    <key>CFBundlePackageType</key>
    <string>APPL</string>
    <key>CFBundleShortVersionString</key>
    <string>1.0.0</string>
    <key>CFBundleVersion</key>
    <string>1</string>
    <key>LSMinimumSystemVersion</key>
    <string>14.0</string>
    <key>LSUIElement</key>
    <true/>
    <key>NSHighResolutionCapable</key>
    <true/>
    <key>NSPrincipalClass</key>
    <string>NSApplication</string>
    <key>NSBluetoothAlwaysUsageDescription</key>
    <string>MirrorGuard uses Bluetooth LE to discover and wake paired Android devices for secure routerless screen mirroring.</string>
    <key>NSLocalNetworkUsageDescription</key>
    <string>MirrorGuard connects to paired Android devices over local Wi-Fi and Wi-Fi Direct.</string>
</dict>
</plist>
EOF

echo "==> MirrorGuard.app bundle created at ${BUNDLE_DIR}"
