#!/usr/bin/env bash
# Build Sidekick.app native macOS bundle
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
ROOT_DIR="$(cd "${SCRIPT_DIR}/.." && pwd)"

BUNDLE_NAME="Sidekick"
BUNDLE_DIR="${ROOT_DIR}/${BUNDLE_NAME}.app"

if [[ -z "${JAVA_HOME:-}" ]] || [[ ! -d "${JAVA_HOME:-}" ]]; then
    if /usr/libexec/java_home &>/dev/null; then
        export JAVA_HOME="$(/usr/libexec/java_home)"
    fi
fi

echo "==> Building scrcpy native engine with ninja..."
ninja -C "${ROOT_DIR}/build"

echo "==> Cleaning old app bundles..."
rm -rf "${ROOT_DIR}/MirrorGuard.app" "${ROOT_DIR}/Pixel 6a.app" "${BUNDLE_DIR}"

mkdir -p "${BUNDLE_DIR}/Contents/MacOS"
mkdir -p "${BUNDLE_DIR}/Contents/Resources"

echo "==> Packaging native scrcpy engine as ${BUNDLE_NAME}..."
cp "${ROOT_DIR}/build/app/scrcpy" "${BUNDLE_DIR}/Contents/MacOS/${BUNDLE_NAME}"
chmod +x "${BUNDLE_DIR}/Contents/MacOS/${BUNDLE_NAME}"
ln -sf "${BUNDLE_NAME}" "${BUNDLE_DIR}/Contents/MacOS/scrcpy"

if [[ -f "${ROOT_DIR}/build/server/scrcpy-server" ]]; then
    echo "==> Bundling scrcpy-server into ${BUNDLE_DIR}/Contents/Resources/scrcpy-server..."
    cp "${ROOT_DIR}/build/server/scrcpy-server" "${BUNDLE_DIR}/Contents/Resources/scrcpy-server"
    mkdir -p "${ROOT_DIR}/companion/src/main/assets"
    cp "${ROOT_DIR}/build/server/scrcpy-server" "${ROOT_DIR}/companion/src/main/assets/scrcpy-server.jar"
fi

# Copy MacOSside.icns / AppIcon.icns
if [[ -f "${ROOT_DIR}/app/data/MacOSside.icns" ]]; then
    echo "==> Using custom MacOSside.icns for ${BUNDLE_NAME}..."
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
    <string>${BUNDLE_NAME}</string>
    <key>CFBundleIdentifier</key>
    <string>com.sidekick.mac</string>
    <key>CFBundleInfoDictionaryVersion</key>
    <string>6.0</string>
    <key>CFBundleName</key>
    <string>${BUNDLE_NAME}</string>
    <key>CFBundleDisplayName</key>
    <string>${BUNDLE_NAME}</string>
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
    <string>Sidekick uses Bluetooth LE to discover and wake paired Android devices for secure routerless screen mirroring.</string>
    <key>NSLocalNetworkUsageDescription</key>
    <string>Sidekick connects to paired Android devices over local Wi-Fi and Wi-Fi Direct.</string>
</dict>
</plist>
EOF

codesign --force --sign - "${BUNDLE_DIR}" 2>/dev/null || true
ln -sf "${BUNDLE_NAME}.app" "${ROOT_DIR}/Pixel 6a.app"

echo "==> ${BUNDLE_NAME}.app bundle created at ${BUNDLE_DIR}"
