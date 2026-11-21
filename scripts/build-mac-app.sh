#!/usr/bin/env bash
# Build MirrorGuard.app native macOS bundle
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
ROOT_DIR="$(cd "${SCRIPT_DIR}/.." && pwd)"
APP_DIR="${ROOT_DIR}/MirrorGuardApp"
BUILD_DIR="${APP_DIR}/.build/debug"

DEVICE_NAME="$(cat "${HOME}/.config/scrcpy-tls/model" 2>/dev/null | tr -d '\r\n' || echo "Pixel 6a")"
if [[ -z "${DEVICE_NAME}" ]]; then
    DEVICE_NAME="Pixel 6a"
fi
BUNDLE_DIR="${ROOT_DIR}/${DEVICE_NAME}.app"

echo "==> Building scrcpy native engine with ninja..."
ninja -C "${ROOT_DIR}/build"

echo "==> Packaging ${BUNDLE_DIR}..."
rm -rf "${BUNDLE_DIR}" "${ROOT_DIR}/MirrorGuard.app"
mkdir -p "${BUNDLE_DIR}/Contents/MacOS"
mkdir -p "${BUNDLE_DIR}/Contents/Resources"

echo "==> Packaging native scrcpy engine as ${DEVICE_NAME}..."
cp "${ROOT_DIR}/build/app/scrcpy" "${BUNDLE_DIR}/Contents/MacOS/${DEVICE_NAME}"
chmod +x "${BUNDLE_DIR}/Contents/MacOS/${DEVICE_NAME}"
ln -sf "${DEVICE_NAME}" "${BUNDLE_DIR}/Contents/MacOS/MirrorGuard"
ln -sf "${DEVICE_NAME}" "${BUNDLE_DIR}/Contents/MacOS/scrcpy"

# Symlink MirrorGuard.app -> ${DEVICE_NAME}.app for backwards compatibility
ln -sfn "${DEVICE_NAME}.app" "${ROOT_DIR}/MirrorGuard.app"

if [[ -f "${ROOT_DIR}/build/server/scrcpy-server" ]]; then
    echo "==> Bundling scrcpy-server into ${BUNDLE_DIR}/Contents/Resources/scrcpy-server..."
    cp "${ROOT_DIR}/build/server/scrcpy-server" "${BUNDLE_DIR}/Contents/Resources/scrcpy-server"
fi

# Copy MacOSside.icns / AppIcon.icns
if [[ -f "${ROOT_DIR}/app/data/MacOSside.icns" ]]; then
    echo "==> Using custom MacOSside.icns for ${DEVICE_NAME}..."
    cp "${ROOT_DIR}/app/data/MacOSside.icns" "${BUNDLE_DIR}/Contents/Resources/AppIcon.icns"
    cp "${ROOT_DIR}/app/data/MacOSside.icns" "${BUNDLE_DIR}/Contents/Resources/MacOSside.icns"
elif [[ -f "${ROOT_DIR}/app/data/AppIcon.icns" ]]; then
    echo "==> Using custom AppIcon.icns from app/data/AppIcon.icns..."
    cp "${ROOT_DIR}/app/data/AppIcon.icns" "${BUNDLE_DIR}/Contents/Resources/AppIcon.icns"
fi

cat << EOF > "${BUNDLE_DIR}/Contents/Info.plist"
<?xml version="1.0" encoding="UTF-8"?>
<!DOCTYPE plist PUBLIC "-//Apple//DTD PLIST 1.0//EN" "http://www.apple.com/DTDs/PropertyList-1.0.dtd">
<plist version="1.0">
<dict>
    <key>CFBundleDevelopmentRegion</key>
    <string>en</string>
    <key>CFBundleExecutable</key>
    <string>${DEVICE_NAME}</string>
    <key>CFBundleIdentifier</key>
    <string>com.mirrorguard.mac</string>
    <key>CFBundleInfoDictionaryVersion</key>
    <string>6.0</string>
    <key>CFBundleName</key>
    <string>${DEVICE_NAME}</string>
    <key>CFBundleDisplayName</key>
    <string>${DEVICE_NAME}</string>
    <key>CFBundlePackageType</key>
    <string>APPL</string>
    <key>CFBundleShortVersionString</key>
    <string>1.0.0</string>
    <key>CFBundleVersion</key>
    <string>1</string>
    <key>CFBundleIconFile</key>
    <string>AppIcon</string>
    <key>LSMinimumSystemVersion</key>
    <string>14.0</string>
    <key>LSUIElement</key>
    <false/>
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
