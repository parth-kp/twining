# Twining

Copy on your Mac, paste on your Android phone, and the other way round. Text, images and files go straight between the two over your own Wi-Fi, encrypted, with no server and no account.

## Install

**Mac** (macOS 14 or later): open `Twining.dmg` and drag Twining to Applications. The app is not notarized, so if macOS blocks it, go to System Settings, Privacy & Security, and choose Open Anyway. It lives in the menu bar. Right-click the icon to quit.

**Android** (10 or later): open `twining.apk` on the phone and allow installing from that source.

**Pair**: click the Twining icon on the Mac, then tap Scan code on the phone.

## Use

- **Mac to phone**: just copy. Images are also saved in Pictures/Twining. Files go to Download/Twining. Copied files over 25 MB wait for you to click Send. You can also drag files onto the panel or the menu bar icon.
- **Phone to Mac**: Android doesn't let apps read the clipboard in the background, so sending takes one tap: the Quick Settings tile, the notification button, "Send to Mac" on selected text, or the Share sheet.
- Items that password managers mark as secret are never sent. Pause covers everything else.

Both devices must be on the same network. Some office and guest networks block devices from reaching each other. A phone hotspot works instead.

## Build

```sh
mac/scripts/build-dmg.sh                       # dist/Twining.dmg
cd android && ./gradlew :app:assembleRelease   # needs keystore.properties for signing
```

## Test

```sh
cd mac && swift build && swift test
cd android && ./gradlew :core:test -PtwiningPeer=$PWD/../mac/.build/debug/TwiningPeer
```

`mac/Tests/TwiningLiveTests` drives the real Mac app against a phone or emulator. The wire format is in [docs/protocol.md](docs/protocol.md).
