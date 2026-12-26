#!/bin/bash
# Builds dist/Twining.dmg for Apple silicon and Intel.
# With TWINING_KEYS set, signs with the certificate in that folder instead of ad hoc. macOS then
# recognises an update as the same app and keeps its permissions.
set -euo pipefail
cd "$(dirname "$0")/.."
version=${TWINING_VERSION:-1.3.1}
build=${TWINING_BUILD:-6}
work=$(mktemp -d)
trap 'security delete-keychain "$work/k.keychain-db" 2>/dev/null || true; rm -rf "$work"' EXIT

swift build -c release --product Twining --arch arm64 --arch x86_64
bin=$(swift build -c release --product Twining --arch arm64 --arch x86_64 --show-bin-path)/Twining

app="$work/dmg/Twining.app"
mkdir -p "$app/Contents/MacOS" "$app/Contents/Resources" ../dist
cp "$bin" "$app/Contents/MacOS/Twining"
cp Resources/*.m4a "$app/Contents/Resources/"
strip -x "$app/Contents/MacOS/Twining"
swift scripts/icon.swift "$work/Twining.iconset"
iconutil -c icns "$work/Twining.iconset" -o "$app/Contents/Resources/Twining.icns"
cat > "$app/Contents/Info.plist" <<PLIST
<?xml version="1.0" encoding="UTF-8"?>
<!DOCTYPE plist PUBLIC "-//Apple//DTD PLIST 1.0//EN" "http://www.apple.com/DTDs/PropertyList-1.0.dtd">
<plist version="1.0"><dict>
<key>CFBundleIdentifier</key><string>app.twining.mac</string>
<key>CFBundleName</key><string>Twining</string>
<key>CFBundleExecutable</key><string>Twining</string>
<key>CFBundleIconFile</key><string>Twining</string>
<key>CFBundlePackageType</key><string>APPL</string>
<key>CFBundleShortVersionString</key><string>$version</string>
<key>CFBundleVersion</key><string>$build</string>
<key>LSMinimumSystemVersion</key><string>14.0</string>
<key>LSUIElement</key><true/>
<key>NSBonjourServices</key><array><string>_twining._tcp</string></array>
<key>NSLocalNetworkUsageDescription</key><string>Twining connects directly to your other devices over your local network.</string>
<key>NSDownloadsFolderUsageDescription</key><string>Received files are saved in Downloads.</string>
</dict></plist>
PLIST
if [ -n "${TWINING_KEYS:-}" ]; then
  k="$work/k.keychain-db"
  security create-keychain -p x "$k"
  security unlock-keychain -p x "$k"
  security import "$TWINING_KEYS/mac-signing.p12" -k "$k" -P "$(cat "$TWINING_KEYS/mac-signing-password.txt")" -T /usr/bin/codesign >/dev/null
  security set-key-partition-list -S apple-tool:,apple: -s -k x "$k" >/dev/null
  id=$(security find-identity "$k" | awk '/Twining Updates/{print $2; exit}')
  # codesign only looks in listed keychains. A home of its own keeps your list as it is.
  mkdir -p "$work/home/Library/Preferences"
  HOME="$work/home" security list-keychains -d user -s "$k"
  HOME="$work/home" codesign --force --sign "$id" --keychain "$k" --timestamp=none --identifier app.twining.mac "$app"
else
  codesign --force --sign - --identifier app.twining.mac "$app"
fi
codesign --verify --strict "$app"
ln -s /Applications "$work/dmg/Applications"
cp "dmg/If macOS blocks Twining.txt" "$work/dmg/"
cp dmg/DS_Store "$work/dmg/.DS_Store"
cp dmg/background.tiff "$work/dmg/.background.tiff"
hdiutil create -quiet -volname Twining -srcfolder "$work/dmg" -format ULFO -ov "${TWINING_OUT:-../dist/Twining.dmg}"
du -sh "$app" "${TWINING_OUT:-../dist/Twining.dmg}"
