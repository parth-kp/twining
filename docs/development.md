# Development

For anyone building Twining from source. The wire format is in [protocol.md](protocol.md).

## How it works

```mermaid
flowchart LR
    subgraph PHONE["Android: Kotlin"]
        direction TB
        E["Tile, share, selection"] --> L["Link"]
        S["Foreground service"] --> L
    end
    subgraph MAC["Mac: Swift"]
        direction TB
        P["Menu bar panel"] --> H["Hub"]
        C["Clipboard watcher"] --> H
    end
    PHONE == "clipboard, always open" ==> MAC
    PHONE -- "files, only when needed" --> MAC
```

Computers listen and phones connect. Between two computers, the one that picked the other from its list connects. Between two phones, the one that scanned connects and the one that showed the code listens. The diagrams show one computer and one phone; any device can have several links, and each copy is [passed on](protocol.md#passing-copies-on) once. Files get a connection of their own, so a large video never holds up a line of text.

```mermaid
sequenceDiagram
    autonumber
    participant M as Mac
    participant P as Phone
    Note over M,P: Pairing, once
    M->>M: Show code with address, fingerprint and one-time secret
    P->>M: TLS 1.3, check the Mac's fingerprint, send the secret
    M->>P: Welcome, and remember this phone's certificate
    Note over M,P: Every day
    M->>P: Copied text or image
    P-->>M: Received
    M->>P: Files are waiting
    P->>M: Open a file connection
    M->>P: Offer the file
    P-->>M: Accept, starting at byte N
    M->>P: Data, then SHA-256
    P-->>M: Matches
```

<details>
<summary><b>What happens when the connection drops</b></summary>

```mermaid
stateDiagram-v2
    [*] --> Unpaired
    Unpaired --> Connected: scan the code
    Connected --> Searching: Wi-Fi lost, Mac asleep
    Searching --> Connected: found again
    Connected --> Paused: pause
    Paused --> Connected: resume
    Connected --> Unpaired: unpair
    Searching --> Unpaired: unpair
```

The phone retries after 1, 2, 5, 10, 30, 60 and then every 300 seconds. It tries at once when the network changes, the screen turns on, or the Mac appears on the network, and at least every 3 seconds while the app is open. Something copied on the Mac in the last 10 minutes is sent on reconnecting.

</details>

## Security

| Risk | What stops it |
|---|---|
| Someone on the same Wi-Fi reads the traffic | TLS 1.3 only, with keys that never leave each device |
| A stranger connects to your Mac | Unknown certificates are refused during the handshake unless a pairing code is on screen |
| Someone in the middle while two computers pair | Both show six digits made from both certificates and random numbers each side committed to first, so a match can't be prepared |
| Someone reuses an old pairing code | It works once, expires after 2 minutes, and stops working when the pairing screen closes |
| Another machine pretends to be your Mac | The phone checks the certificate fingerprint it got from the code |
| A file is named `../../something` | Names are cleaned, and existing files are never overwritten |

**Good to know**
- The phone's key is in the Android keystore. The Mac's is in a file only your user account can read, because the keychain would ask for your password after every update of an app without a developer certificate.
- Twining can only skip secrets that apps mark as secret. Most password managers do. Use Pause for anything else.

**Updates**

Each release has an `update.json` that names the newest version of each app with its SHA-256. The Mac app only trusts it when it is signed with the Ed25519 key whose public half is in [Updater.swift](../mac/Sources/Twining/Updater.swift), then checks the download against the hash. On Android the system refuses any APK signed with another key.

## Measured

| | Result | Target |
|---|---:|---:|
| Mac app, installed | 1.9 MB | 10 MB |
| Android APK | 2.4 MB | 8 MB |
| Mac CPU while connected and idle | 0.05% | 0.5% |
| Mac memory | 25 MB | |
| Copy on the Mac until the phone confirms | 156 to 392 ms | 300 ms |

<sub>Release builds on an Apple silicon Mac with an Android 16 emulator on the same machine. Real Wi-Fi will differ.</sub>

## Tech stack

<table>
<tr><td width="120"><b>Mac</b></td><td>
<img src="https://img.shields.io/badge/Swift-6.2-F05138?style=for-the-badge&logo=swift&logoColor=white" alt="Swift 6.2">
<img src="https://img.shields.io/badge/SwiftUI-panel-2746E8?style=for-the-badge&logo=swift&logoColor=white" alt="SwiftUI">
<img src="https://img.shields.io/badge/Network.framework-TLS_1.3-111111?style=for-the-badge&logo=apple&logoColor=white" alt="Network.framework">
</td></tr>
<tr><td><b>Android</b></td><td>
<img src="https://img.shields.io/badge/Kotlin-2.5-7F52FF?style=for-the-badge&logo=kotlin&logoColor=white" alt="Kotlin 2.5">
<img src="https://img.shields.io/badge/Compose-screen-4285F4?style=for-the-badge&logo=jetpackcompose&logoColor=white" alt="Jetpack Compose">
<img src="https://img.shields.io/badge/Android-10_to_16-34A853?style=for-the-badge&logo=android&logoColor=white" alt="Android 10 to 16">
</td></tr>
<tr><td><b>Build</b></td><td>
<img src="https://img.shields.io/badge/SwiftPM-Mac-F05138?style=for-the-badge&logo=swift&logoColor=white" alt="Swift Package Manager">
<img src="https://img.shields.io/badge/Gradle-9.9-02303A?style=for-the-badge&logo=gradle&logoColor=white" alt="Gradle 9.9">
</td></tr>
</table>

The Mac app has no third-party dependencies.

## Build and test

Needs Xcode 26, JDK 17, and the Android SDK with platform 37.1.

```bash
mac/scripts/build-dmg.sh                          # dist/Twining.dmg
(cd android && ./gradlew :app:assembleRelease)    # android/app/build/outputs/apk/release
```

<details>
<summary><b>Signing the APK</b></summary>

Create `android/keystore.properties`, which git ignores:

```properties
storeFile=/path/to/release.jks
storePassword=...
keyAlias=twining
```

Back up the keystore. Android won't install an update signed with a different key.

</details>

<details>
<summary><b>Making a release</b></summary>

`$KEYS` is a private folder with `update-key.txt`, `mac-signing.p12` and `mac-signing-password.txt`. Losing the first means installed Mac apps can no longer update themselves. Losing the certificate means macOS asks for permissions again after an update.

1. Raise the version and build number in `build-dmg.sh`, `app/build.gradle.kts` and `windows/app/Cargo.toml`.
2. Build both, with `TWINING_KEYS="$KEYS" mac/scripts/build-dmg.sh` for the Mac.
3. Sign the update file, then upload all four files to the release.

```bash
swift scripts/update-manifest.swift "$KEYS/update-key.txt" v1.4.1 dist/Twining.dmg 1.3.1 6 dist/twining.apk 1.4.1 7 dist/update.json dist/Twining-Setup.exe 1.3.1
```

The installer is built on GitHub: take `installer` from the latest run of the Windows workflow.

</details>

```bash
cd mac && swift build && swift test
cd ../android && ./gradlew :core:test -PtwiningPeer=$PWD/../mac/.build/debug/TwiningPeer
```

| Tests | | What they cover |
|---|---:|---|
| Mac unit | 12 | Frames and limits, pairing rules, file names, key storage, update signatures |
| Android and interop | 41 | The Kotlin side against the real Swift side and against itself: strangers, reused codes, impostors, resume both ways, cancel, pause, clearing leftovers, two phones and a computer in a triangle |
| Onboarding | 3 | The Mac intro ends on a code that scans, and finishing it opens the menu bar panel |
| Several computers | 36 | `scripts/mesh-test.py` with a Mac and a Windows peer: pairing by number and from the nearby list, chains, triangles, large copies crossing, files, a frozen device, computers that quit or crash leaving the list |
| Two phones | 1 | `scripts/phones-test.py` with two emulators: scan the drawn code, copies, files both ways, a cut transfer, cancel, pause, a notification only while a file moves, receiving with the background notice switched off, restarts, a sleeping phone, finding each other after an address change, swapped roles, unpairing from either side |
| Live | 1 | The real Mac app and a real APK: scan, copy, picking a photo on the phone, files, pause, disconnect and catch up |

The two-phone test needs two Android 16 emulators (`-port 5554` and `-port 5556`) with a build made with `-PadbPairing`. Never publish that build. The live test needs a phone or emulator. Setup is at the top of [LiveTests.swift](../mac/Tests/TwiningLiveTests/LiveTests.swift).

## Project structure

```
twining/
├── mac/
│   ├── Sources/TwiningCore/     protocol, pairing, transfers
│   ├── Sources/Twining/         menu bar app
│   ├── Sources/TwiningPeer/     headless Mac side for interop tests
│   └── scripts/                 DMG and icon
├── android/
│   ├── core/                    the same protocol in plain Kotlin
│   └── app/                     service, tile, share target, screen
└── docs/                        protocol, design, plan
```

## Not tested yet

Everything so far ran on Android 16 emulators. A physical phone, real Wi-Fi speed, camera scanning and overnight battery use are still to be checked.
