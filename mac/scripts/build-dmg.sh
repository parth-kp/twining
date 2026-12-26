#!/bin/bash
# Builds dist/Twining.dmg, ad-hoc signed, for Apple silicon and Intel.
set -euo pipefail
cd "$(dirname "$0")/.."
version=1.0.1
work=$(mktemp -d)
trap 'rm -rf "$work"' EXIT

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
<key>CFBundleVersion</key><string>2</string>
<key>LSMinimumSystemVersion</key><string>14.0</string>
<key>LSUIElement</key><true/>
<key>NSBonjourServices</key><array><string>_twining._tcp</string></array>
<key>NSLocalNetworkUsageDescription</key><string>Twining connects directly to your phone over your local network.</string>
<key>NSDownloadsFolderUsageDescription</key><string>Files from your phone are saved in Downloads.</string>
</dict></plist>
PLIST
codesign --force --sign - --identifier app.twining.mac "$app"
codesign --verify --strict "$app"
ln -s /Applications "$work/dmg/Applications"
cp "dmg/If macOS blocks Twining.txt" "$work/dmg/"
cp dmg/DS_Store "$work/dmg/.DS_Store"
cp dmg/background.tiff "$work/dmg/.background.tiff"
hdiutil create -quiet -volname Twining -srcfolder "$work/dmg" -format ULFO -ov ../dist/Twining.dmg
du -sh "$app" ../dist/Twining.dmg
