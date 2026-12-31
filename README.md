<div align="center">

<img src="docs/assets/banner.svg" alt="Twining: copy on your Mac, paste on your phone" width="100%">

<br>

**One clipboard for your computers, Android phones and tablets.**
<br>
Text, images and files travel straight between them over your own Wi-Fi. Encrypted, with no server and no account.

<br>

![Mac](https://img.shields.io/badge/macOS-14_or_later-2746E8?style=flat-square&logo=apple&logoColor=white)
![Windows](https://img.shields.io/badge/Windows-10_or_later-2746E8?style=flat-square)
![Android](https://img.shields.io/badge/Android-10_or_later-F0522B?style=flat-square&logo=android&logoColor=white)
![Size](https://img.shields.io/badge/every_download-under_4_MB-555A7C?style=flat-square)

**[Download](https://github.com/parth-kp/twining/releases/latest)** ·
[Get started](#-get-started) ·
[What it does](#-what-it-does) ·
[Screenshots](#-screenshots) ·
[Privacy](#-your-stuff-stays-yours) ·
[Questions](#-questions)

</div>

---

<div align="center">
<img src="docs/screenshots/hero.png" alt="The Twining panel on a Mac and the Twining app on a phone, both showing the same 315 MB video in transit" width="100%">
<br>
<sub>A 315 MB video on its way from phone to Mac. The dot sits at the same point on both screens, because both show the real position of the transfer.</sub>
</div>

## 📦 Get started

**1. On your Mac.** Download [**Twining.dmg**](https://github.com/parth-kp/twining/releases/latest/download/Twining.dmg), open it and drag Twining to Applications, then open it. It lives in the menu bar at the top of your screen.

**Or on your PC.** Download [**Twining-Setup.exe**](https://github.com/parth-kp/twining/releases/latest/download/Twining-Setup.exe) and open it. Twining sits by the clock; if you can't see it, click the small arrow there. The Windows app is new, so please [tell us](https://github.com/parth-kp/twining/issues) if something goes wrong.

**2. On your phone.** Download [**twining.apk**](https://github.com/parth-kp/twining/releases/latest/download/twining.apk), open it and allow the install when Android asks.

**3. Pair them.** A 10-second intro plays on both, then your computer shows a code. Tap **Scan code** on your phone and point it at the screen. You only do this once.

**4. Add the rest.** Pair as many phones, tablets, Macs and PCs as you like: [here's how](#add-more-devices).

### Add more devices

- **A phone or tablet:** on your computer, open **Settings → Add a device**, then scan the code with Twining on the phone. If that phone is already paired with something, use **Settings → Add a device** to scan.
- **Two phones, no computer needed:** open **Settings → Add a device** on one (or **Show a code** if it's new), then scan that code with Twining on the other.
- **Another computer:** open **Settings → Add a device** on both. On one of them, pick the other from the list. If both show the same number, press **They match** on each.

Every device needs Twining 1.3 or later for this, and pairing two phones needs 1.4 on both.

### If macOS blocks the app

Twining isn't notarized by Apple, so macOS may stop it the first time. Drag it to Applications first, then do **one** of these. You only need to once.

- **In System Settings:** open Twining and close the warning. Then go to **System Settings → Privacy & Security** and click **Open Anyway**.
- **In Terminal:** paste this and press Return. It does the same thing.

```bash
xattr -dr com.apple.quarantine /Applications/Twining.app && open /Applications/Twining.app
```

### If your Samsung phone blocks the app

Samsung's **Auto Blocker** only allows apps from the Play Store and Galaxy Store, and it's on by default on many newer phones.

1. Open your phone's **Settings → Security and privacy → Auto Blocker** and turn it off.
2. Open **twining.apk** again and install it.
3. Turn Auto Blocker back on if you like. It also blocks Twining's updates, so you'll need to turn it off again to install a new version.

### If Windows warns you

Windows doesn't know Twining's publisher yet, so it may show a blue warning. Choose **More info**, then **Run anyway**.

## ✨ What it does

<table>
<tr>
<td width="50%" valign="top">

### 💻 Computer to phone: just copy
Copy text or an image on your computer and paste it on your phone. Files land in Downloads with a notification.

</td>
<td width="50%" valign="top">

### 📱 Phone to computer: one tap
For text, tap the **Twining** tile in Quick Settings, or **Send with Twining** on selected text, then paste on your computer. For photos and files, tap **Send files** in the app or use the Share menu. They're saved in Downloads, and ready to paste too.

</td>
</tr>
<tr>
<td width="50%" valign="top">

### 📂 Files of any size
Drag a file onto the Twining panel, or tap **Send files** on your phone. If your Wi-Fi drops halfway, it carries on from where it stopped.

</td>
<td width="50%" valign="top">

### 🧵 One look tells you
The two strands twine when you're connected, relax when you pause, and part when the other device is away.

</td>
</tr>
<tr>
<td width="50%" valign="top">

### 🔗 Copy once, paste anywhere
Pair several devices and a copy reaches all of them, even when it has to pass through one to reach another. A device that was away for a few minutes catches up.

</td>
<td width="50%" valign="top">

### 🎯 Files go where you choose
With more than one device connected, Twining asks where a file should go. Tick one or several. You can give each device its own name and icon, so it's easy to tell them apart.

</td>
</tr>
</table>

## 📸 Screenshots

### On your phone

<table>
<tr>
<td width="33%" align="center" valign="top"><img src="docs/screenshots/phone-intro.png" alt="Phone showing the Twining intro, with two threads twined together" width="100%"><br><sub><b>Hello:</b> a 10-second intro, with music</sub></td>
<td width="33%" align="center" valign="top"><img src="docs/screenshots/phone-received.png" alt="Phone with the address copied on the Mac in its clipboard" width="100%"><br><sub><b>Received:</b> an address copied on the Mac, ready to paste</sub></td>
<td width="33%" align="center" valign="top"><img src="docs/screenshots/phone-tile.png" alt="Android Quick Settings with a Twining tile" width="100%"><br><sub><b>One tap:</b> send your clipboard, from Quick Settings</sub></td>
</tr>
<tr>
<td width="33%" align="center" valign="top"><img src="docs/screenshots/phone-sending.png" alt="Phone sending a 315 MB video to the Mac" width="100%"><br><sub><b>Sending:</b> a big video, with live progress</sub></td>
<td width="33%" align="center" valign="top"><img src="docs/screenshots/phone-notification.png" alt="Android notification saying Boarding pass.pdf was received" width="100%"><br><sub><b>Files:</b> saved to Downloads, with Open and Share</sub></td>
<td width="33%" align="center" valign="top"><img src="docs/screenshots/phone-dark.png" alt="Phone app in dark mode after receiving a file" width="100%"><br><sub><b>Dark:</b> follows your phone's theme</sub></td>
</tr>
</table>

### On your Mac

<table>
<tr>
<td width="50%" align="center" valign="top"><img src="docs/screenshots/mac-pairing.png" alt="Mac panel with a pairing code" width="100%"><br><sub><b>Pair:</b> the code works once and expires after 2 minutes</sub></td>
<td width="50%" align="center" valign="top"><img src="docs/screenshots/mac-connected.png" alt="Mac panel, connected to a phone" width="100%"><br><sub><b>Connected:</b> text copied on the Mac, already on the phone</sub></td>
</tr>
</table>

## 🔒 Your stuff stays yours

- **It never leaves your network.** Everything goes straight from one device to the other over your own Wi-Fi.
- **It's encrypted**, and only devices you paired can connect.
- **There's no account and no cloud.** Twining keeps no history of what you copy. Only the latest copy is held in memory, for 10 minutes at most, so a device that was away can catch up.
- **Passwords are skipped** when your password manager marks them as private, as most do.
- **Updates are checked.** Once a day Twining asks GitHub whether there's a new version. Nothing about you or your files is sent, and you can switch it off in Settings.
- **Pause any time.** Anything you copy while paused is never sent. Pausing only affects the device you pause.

## 💬 Questions

**Why do I need to tap on the phone?**
Android doesn't let apps read what you copy in the background. One tap is the least it allows.

**They won't connect. What should I check?**
Make sure both are on the same Wi-Fi. Some office, hotel and guest networks keep devices apart. Your phone's hotspot works instead.

**Where do my files go?**
To Downloads, on both devices. You can pick another folder in Settings.

**Why does my phone say Twining is running in the background?**
Android shows that for any app that stays connected while it's closed. To hide it, open Twining, go to Settings and tap **Hide** next to **Background notification**, then switch it off. You'll still get a notification for files.

**How do updates work?**
On a Mac and a phone, Twining updates itself when you aren't using it. On Windows, click **Update** in Settings when a new version is ready. Your phone asks once for permission to install, and phones older than Android 12 ask every time. On a Samsung phone, [Auto Blocker](#if-your-samsung-phone-blocks-the-app) stops updates while it's on. If you have version 1.0, install this one by hand first.

**How do I unpair?**
Open Settings in the app, choose the device, then Unpair. If the other device is off or away, unpair on that one too.

**I copied a big file and it didn't send.**
Open the Twining panel and it's waiting there. Files over 25 MB wait for you to click Send, so a large video never goes by accident. With several devices connected, every file waits until you choose where it goes.

**Does it need the internet?**
Not for sharing. That only needs Wi-Fi. Your phone goes online the first time you scan, to fetch its code scanner, and both apps check for updates once a day unless you switch that off.

**Can I send a folder?**
Not yet. Compress it to a zip first.

**Can I pair two phones directly?**
Yes, from version 1.4: [here's how](#add-more-devices). Copy something, tap the **Twining** tile, and paste it on the other phone. Files work too. If one phone was away and they don't reconnect, open Twining on both.
