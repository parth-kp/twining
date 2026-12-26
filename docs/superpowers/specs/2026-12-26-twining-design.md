# Twining: design

Status: approved 2026-12-26.

## Intent

Copy on the Mac, paste on Android, and the reverse. Peer to peer on local Wi-Fi, no server, encrypted.

Asked for: text, images and files; an excellent design; as lightweight as possible; Mac app living in the menu bar; delivered as a `.dmg` and an `.apk`.

## Goals

- Pair once by QR, then forget about it.
- Mac to phone needs no action beyond copying.
- Phone to Mac needs one tap.
- Only the paired device can read or send anything.

## Non-goals for v1

More than one phone or Mac, syncing across different networks, Bluetooth, clipboard history, Play Store or App Store release.

## What would make it a failure

Draining the phone battery, silently failing to sync, leaking a password, or pushing a huge file nobody meant to send.

## Approaches

| | Trade-off | |
|---|---|---|
| Local Wi-Fi | Fast, handles files; both devices must reach each other on one network | **Picked by the user** |
| Bluetooth | Works without Wi-Fi; too slow for files | Possible later fallback |
| WebRTC | Works across networks; needs an introduction server | Conflicts with "no server" |

Native Swift and Kotlin were chosen over Electron or Flutter for size and idle cost (builder's call).

## Behaviour

### Mac to phone

| Copied | On the phone |
|---|---|
| Text, links | On the clipboard, ready to paste |
| Image | On the clipboard, and saved to Pictures/Twining, because many Android apps refuse pasted images |
| Files | Saved to Downloads/Twining with a notification (Open, Share), because almost no Android app accepts a pasted file |

Files copied in Finder send automatically up to 25 MB in total. Larger ones show a "Send" button in the panel. Dragging files onto the panel always sends. Folders are out of scope for v1.

### File transfers

Reference: the user loves how Blip handles file sharing. Proposed from that:

- No size limit on anything sent deliberately (drag, Send button, share sheet).
- Live progress, speed and cancel on both devices.
- A transfer interrupted by a dropped connection resumes where it stopped, and is checked against a SHA-256 hash before it is marked complete.
- Clipboard items use a separate connection, so a large file never delays a copied line of text.

### Phone to Mac

Android blocks background clipboard reads for everything except the focused app and the keyboard, so one tap is required. Entry points:

- Quick Settings tile and a notification button: send the current clipboard
- "Send to Mac" in the text selection menu
- Share sheet, for text, images and files

On the Mac, text and images go on the clipboard. Files are saved to Downloads/Twining and placed on the clipboard as files, so Cmd+V in Finder works.

### Privacy

- Mac items marked concealed or transient (the convention password managers use) are never sent. Apps that do not mark secrets cannot be detected; the pause button covers those.
- No history. The last item's type, size and time are held in memory only, never its content.
- Text received on the phone is not shown in the notification.

## Look

Quiet, native, one accent colour. System fonts, light and dark. One signature motion: an item travels along the line between the two devices when it transfers, replaced by a fade under reduced motion.

Mac panel, about 300 pt wide:

```
┌────────────────────────────────┐
│  Twining                    ⏸  │
│                                │
│     Mac  ●───────────●  Pixel  │
│            Connected           │
│                                │
│  ┌──────────────────────────┐  │
│  │  Image · 1.2 MB          │  │
│  │  Sent just now         ✓ │  │
│  └──────────────────────────┘  │
│                                │
│  ┌ ─ ─ ─ ─ ─ ─ ─ ─ ─ ─ ─ ─ ┐  │
│        Drop files to send      │
│  └ ─ ─ ─ ─ ─ ─ ─ ─ ─ ─ ─ ─ ┘  │
│                                │
│  Open at login  ◉     Unpair   │
└────────────────────────────────┘
```

Phone, a single screen:

```
┌──────────────────────┐
│ Twining           ⏸  │
│                      │
│    Mac ●─────● Phone │
│       Connected      │
│                      │
│  Image · 1.2 MB      │
│  Received just now ✓ │
│                      │
│ ╭──────────────────╮ │
│ │ Send clipboard   │ │
│ ╰──────────────────╯ │
│  Add quick tile      │
└──────────────────────┘
```

Before pairing, the Mac panel shows only the QR code and one line of instruction; the phone shows only "Scan code".

The menu bar icon distinguishes connected, disconnected and paused. Failures are stated in plain words with a next step, for example "Can't find your Mac. Check both are on the same Wi-Fi."

## How it works

### Connection

- The Mac listens and advertises over Bonjour (`_twining._tcp`). The phone connects, and reconnects on network changes with backoff.
- One persistent TLS connection for clipboard items, plus a second opened on demand for file transfers. Each carries length-prefixed frames: a small JSON header, then raw bytes. Files stream to and from disk.
- The QR contains the Mac's IPs, port, certificate fingerprint and a one-time secret, so pairing works even where Bonjour is blocked.

### Security

- Mutual TLS 1.3 using platform libraries. Each device has its own key, and each pins the other's certificate at pairing.
- The Mac accepts an unknown device only while the QR is on screen, with a single-use secret that expires after 2 minutes.
- Unpairing deletes the pin.
- Received filenames are sanitised. Files are written to a temporary name and renamed on completion.

### Mac

- Swift, SwiftUI `MenuBarExtra`, no Dock icon. macOS 14 or later.
- Polls the pasteboard `changeCount`, which does not read content. Reads in the order files, image, text.
- Ignores changes caused by its own writes, so items do not bounce back.
- Handles every pasteboard `accessBehavior` state. Sources disagree on whether macOS 26 enforces the prompt, so it is tested with the prompt forced on.

### Android

- Kotlin, Jetpack Compose. Android 10 or later. Compile and target SDK 36, which avoids the local network runtime permission that applies from target 37.
- Foreground service of type `connectedDevice` with `CHANGE_NETWORK_STATE`. Not `dataSync`, which is limited to 6 hours a day in the background.
- The tile and notification button open a transparent activity that reads the clipboard once it has focus, sends, and closes.

## Budgets

Measured on release builds and reported as measured.

| | Target |
|---|---|
| Mac app size | under 10 MB |
| APK size | under 8 MB |
| Mac idle CPU | under 0.5% |
| Text transfer on the same Wi-Fi | under 300 ms |

## Delivery

- `Twining.dmg`: ad-hoc signed, because this Mac has no Apple Developer certificate. A copy downloaded on another Mac needs Privacy & Security, then Open Anyway. Removing that step needs a paid Apple Developer account.
- `twining.apk`: signed with a dedicated release key kept outside git. The key must be backed up, or later versions will not install over earlier ones. Installing needs "install unknown apps" allowed.

## Build order

1. Risk check: a pinned mutual TLS round trip between Swift and Kotlin, including how the Mac creates its certificate and whether that causes keychain prompts. Also confirm on an emulator that a background service can set the Android clipboard.
2. Pairing and text in both directions.
3. Images and files.
4. Visual design and motion.
5. Packaging and measurement.

If step 1 disproves an assumption here, work stops and this document is revised.

## Testing

Automated tests cover framing, pairing rules, rejection of unpaired devices, filename sanitising and echo suppression. The emulator covers most of the Android app through a direct address. Discovery, reconnection and overnight survival need a real phone, and are not claimed as working until tested on one.

## Builder's calls to check

- Location at `~/Documents/twining`
- Personal git identity, not the work one
- 25 MB automatic limit
- Images also saved to Pictures/Twining
- One Mac with one phone
