<div align="center">

<img src="docs/assets/banner.svg" alt="Twining: copy on your Mac, paste on your phone" width="100%">

<br>

**A shared clipboard for your Mac and Android phone.**
<br>
Text, images and files travel straight between them over your own Wi-Fi. Encrypted, with no server and no account.

<br>

![Tests](https://img.shields.io/badge/tests-20_passing-2F7A4C?style=flat-square)
![TLS](https://img.shields.io/badge/mutual_TLS-1.3-2746E8?style=flat-square)
![Mac](https://img.shields.io/badge/Mac_download-under_1_MB-2746E8?style=flat-square&logo=apple&logoColor=white)
![Android](https://img.shields.io/badge/APK-2_MB-F0522B?style=flat-square&logo=android&logoColor=white)
![Idle](https://img.shields.io/badge/idle_CPU-0.05%25-555A7C?style=flat-square)

[Install](#-install) ·
[Features](#-features) ·
[Screenshots](#-screenshots) ·
[How it works](#-how-it-works) ·
[Security](#-security) ·
[Build and test](#-build-and-test)

</div>

---

<div align="center">
<img src="docs/screenshots/hero.png" alt="The Twining panel on a Mac and the Twining app on a phone, both showing the same 315 MB video in transit" width="100%">
<br>
<sub>A 315 MB video on its way from phone to Mac. The dot sits at the same point on both screens, because both show the real position of the transfer.</sub>
</div>

## 📦 Install

| | Needs | How |
|---|---|---|
| **Mac** | macOS 14 or later | Open `Twining.dmg` and drag Twining to Applications. If macOS blocks it, go to **System Settings → Privacy & Security → Open Anyway**. The app isn't notarized, so this happens once. |
| **Phone** | Android 10 or later, with Google Play services for the scanner | Open `twining.apk` and allow installing from that source. |

**Then pair:** click the Twining icon in the Mac menu bar and tap **Scan code** on the phone. You do this once.

> The phone needs internet the first time you scan, so Google Play services can fetch its QR scanner. Everything you copy or send stays on your own network.

## ✨ Features

<table>
<tr>
<td width="50%" valign="top">

### 💻 Mac to phone: just copy
- **Text** is ready to paste on the phone.
- **Images** are ready to paste and saved to Pictures, because many Android apps refuse pasted images.
- **Files** land in Downloads with a notification.
- Copied files over 25 MB wait for a click, so copying a huge video never sends it by accident.

</td>
<td width="50%" valign="top">

### 📱 Phone to Mac: one tap
- Quick Settings tile, notification button, **Send to Mac** on selected text, or the Share sheet.
- Android doesn't let apps read the clipboard in the background, so one tap is the minimum.
- Files arrive in Downloads and on the clipboard, so Cmd+V works in Finder.

</td>
</tr>
<tr>
<td width="50%" valign="top">

### 📂 Files of any size
- Drag files onto the panel or the menu bar icon.
- Live progress, speed and cancel on both devices.
- A dropped connection resumes where it stopped.
- Every file is checked with SHA-256 before it counts as received.

</td>
<td width="50%" valign="top">

### 🔒 Private by default
- Only the paired device can connect.
- Items that password managers mark as secret are never sent.
- Pause for everything else. A copy made while paused stays put, even after you resume.
- No clipboard history is kept.

</td>
</tr>
<tr>
<td width="50%" valign="top">

### 🪶 Light
- Native Swift and Kotlin, with no web view or bundled runtime.
- The Mac app checks only a change counter, and reads the clipboard once per copy.
- The phone backs off when the Mac is away, and searches only while disconnected.

</td>
<td width="50%" valign="top">

### 🧵 Two strands that tell you the state
- Twined when connected, relaxed when paused, broken when the other device is missing.
- Real glass on macOS 26, and light and dark throughout.
- Turns motion off when the system asks for less of it.

</td>
</tr>
</table>

## 📸 Screenshots

<table>
<tr>
<td width="50%" align="center"><img src="docs/screenshots/mac-pairing.png" alt="Mac panel with a pairing code" width="380"><br><sub><b>Pair:</b> the code works once and expires after 2 minutes</sub></td>
<td width="50%" align="center"><img src="docs/screenshots/mac-connected.png" alt="Mac panel, connected to a Pixel 8" width="380"><br><sub><b>Connected:</b> text copied on the Mac, already on the phone</sub></td>
</tr>
<tr>
<td width="50%" align="center"><img src="docs/screenshots/phone-connected.png" alt="Phone with the address copied on the Mac in its clipboard" width="260"><br><sub><b>Received:</b> Android's own clipboard bubble shows the address copied on the Mac</sub></td>
<td width="50%" align="center"><img src="docs/screenshots/phone-dark.png" alt="Phone app in dark mode after receiving a file" width="260"><br><sub><b>Dark:</b> a file from the Mac, saved to Downloads</sub></td>
</tr>
</table>

<div align="center">
<img src="docs/screenshots/phone-notification.png" alt="Android notification: Boarding pass.pdf received" width="520">
<br>
<sub>Files arrive with Open and Share, even when the app is closed on screen.</sub>
</div>

## 🏗 How it works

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

The Mac listens and the phone connects. Files get a connection of their own, so a large video never holds up a line of text.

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

The full wire format is in [docs/protocol.md](docs/protocol.md).

## 🔐 Security

| Risk | What stops it |
|---|---|
| Someone on the same Wi-Fi reads the traffic | TLS 1.3 only, with keys that never leave each device |
| A stranger connects to your Mac | Unknown certificates are refused during the handshake unless a pairing code is on screen |
| Someone reuses an old pairing code | It works once, expires after 2 minutes, and stops working when the panel closes |
| Another machine pretends to be your Mac | The phone checks the certificate fingerprint it got from the code |
| A file is named `../../something` | Names are cleaned, and existing files are never overwritten |

**Good to know**
- The phone's key is in the Android keystore. The Mac's is in a file only your user account can read, because the keychain would ask for your password after every update of an app without a developer certificate.
- Twining can only skip secrets that apps mark as secret. Most password managers do. Use Pause for anything else.

## ⚡ Measured

| | Result | Target |
|---|---:|---:|
| Mac app, installed | 1.4 MB | 10 MB |
| Android APK | 2.0 MB | 8 MB |
| Mac CPU while connected and idle | 0.05% | 0.5% |
| Mac memory | 25 MB | |
| Copy on the Mac until the phone confirms | 206 to 251 ms | 300 ms |

<sub>Release builds on an Apple silicon Mac with an Android 16 emulator on the same machine. Real Wi-Fi will differ.</sub>

## 🧰 Tech stack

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

## 🛠 Build and test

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

```bash
cd mac && swift build && swift test
cd ../android && ./gradlew :core:test -PtwiningPeer=$PWD/../mac/.build/debug/TwiningPeer
```

| Tests | | What they cover |
|---|---:|---|
| Mac unit | 8 | Frames and limits, pairing rules, file names, key storage |
| Android unit | 3 | Pairing codes, file names |
| Interop | 8 | The Kotlin side against the real Swift side: strangers, reused codes, impostors, resume both ways, cancel, pause |
| Live | 1 | The real Mac app and a real APK: scan, copy, files, pause, disconnect and catch up |

The live test needs a phone or emulator. Setup is at the top of [LiveTests.swift](mac/Tests/TwiningLiveTests/LiveTests.swift).

## 📁 Project structure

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

## 🚧 Limits

- Both devices must be on the same network. Some office and guest networks keep devices apart. A phone hotspot works instead.
- One Mac with one phone.
- So far tested on an Android 16 emulator, not yet on a physical phone.
- Folders can't be sent yet. Zip them first.
