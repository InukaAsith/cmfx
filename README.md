# CMFX

The phone companion for the **CMF Watch Pro 2** with the patched app-loader firmware, for **iPhone** and
**Android**. It runs next to Nothing X, which keeps the watch's connection and health sync, and it can run next to
FMC Companion too.

CMFX starts from [FMC Companion](https://github.com/fmctools/companion) (watch faces, the app store, firmware and
App Loader updates, the phone services store apps use) and adds a phone half for a set of watch apps made for it:
Spotify, YouTube Music, Gemini, Maps, Navigation, Offline Maps, Photos, Mail, Notes, WhatsApp, Browser and Recorder.
The watch apps, the App Loader and their protocols come from
**[InukaAsith/cmf-watch-sdk](https://github.com/InukaAsith/cmf-watch-sdk)**, based on
[fmctools/cmf-watch-sdk](https://github.com/fmctools/cmf-watch-sdk).

## What it does

**Watch faces, apps, firmware** (from FMC Companion)

- The fmc.tools watch-face catalogue, with your FMC account for likes and your own uploads.
- The FMC app store: install, update, reorder and remove watch apps, and allow what each may use.
- The patched firmware and the App Loader, installed and updated from the phone.
- The phone services store apps use: calendar, reminders, location, weather, notifications, web requests.

**Setup** (Watch tab, and a card on Overview while a step is left)

What a watch still needs for CMFX, in order, each with its button: 1. the patched firmware, 2. the App Loader that
comes with CMFX, 3. the watch apps that come with CMFX, 4. their updates. It disappears once all four are done.

**The Hub** (Overview and More): the phone half of the watch apps. A page shows only while its app is on the watch.

| Watch app | What the phone does |
|---|---|
| **Spotify Control** | Now playing with art, play/pause/skip, crown volume, like, playlists, search, Spotify Connect device. Your own Spotify developer app; control needs Premium. |
| **Spotify** | Spotify's catalogue and your playlists, each song played on the watch's speaker from YouTube Music. |
| **YouTube Music** | Search, radio, history and your mixes, streamed to the watch's speaker. Sign in to YouTube for VPNs and your account. |
| **Recorder** | Recordings from the watch's microphone, kept on the phone with their words; played back on the watch. |
| **Gemini** | Streamed answers in chat bubbles, with your own API key; model and thinking level to pick. |
| **Maps** | A map the watch draws from OpenStreetMap data: search, places by kind, routes by car, bike and on foot, turn by turn. |
| **Navigation** | Turn by turn on the watch from a route planned in CMFX. On Android it can also follow **Google Maps'** own navigation. |
| **Offline Maps** | Pick an area; it is cut from OpenStreetMap and saved on the watch, which then needs no phone. |
| **Photos** | Your newest photos as a grid and full screen on the round panel. |
| **Mail** | Gmail (Google sign-in) or any IMAP mailbox: the newest emails, read, reply, archive, a buzz on new mail. |
| **Notes** | Notes, to-do lists and reminders, written on the watch or in CMFX. |
| **WhatsApp** | CMFX as a linked device (like WhatsApp Web): chats, replies, reactions, voice notes both ways, stickers and photos. |
| **Browser** | The web on the watch: a reader view and a page view, Google or a private search; sign in to sites in CMFX. |
| **Watch Replies** (Android) | The FMC store's Watch Replies app, answered from your chat apps' notifications. |

**Battery**: nothing polls. A service works only while its watch app is open, or while you use it in CMFX.
WhatsApp is online only while its watch app is open.

**Privacy**: no analytics, no accounts of ours. Keys, tokens and passwords stay on the phone, encrypted.
See [PRIVACY.md](PRIVACY.md).

## Install

You need a **CMF Watch Pro 2** paired with **Nothing X** (keep Nothing X: it does pairing and health sync).

### Android (12 or later)

1. Download **`CMFX-<n>.apk`** from the [latest release](../../releases/latest) and open it. Allow installs from
   your browser or files app when Android asks.
2. Open CMFX and allow **Bluetooth**. **Settings › Watch services** keeps the watch apps' phone half running.
3. For Watch Replies and Google Maps' turns: **notification access**. A sideloaded APK first needs **App info › ⋮ ›
   Allow restricted settings**.

Updates come inside the app from this repository's releases.

### iPhone (iOS 17 or later)

Download **`CMFX.ipa`** from the [latest release](../../releases/latest). The IPA is unsigned: a sideloading tool
signs it with your free Apple ID as it installs it.

#### Sideload it (pick one tool)

**AltStore** (Mac or Windows):

1. Install **AltServer** on the computer from [altstore.io](https://altstore.io) and start it.
2. Plug the iPhone in with a cable, unlock it and tap **Trust**. On Windows, iTunes and iCloud must be the versions
   from apple.com, not the Microsoft Store.
3. From AltServer's menu (the ◇ in the menu bar or tray): **Install AltStore › your iPhone**, and sign in with your
   Apple ID.
4. On the iPhone: **Settings › General › VPN & Device Management**, tap your Apple ID and **Trust** it.
5. Open **AltStore › My Apps › +**, pick `CMFX.ipa` (save it to Files first) and wait for it to install.

**SideStore** (no computer after setup): install SideStore as [sidestore.io](https://sidestore.io) explains, then
**My Apps › +** and pick `CMFX.ipa`.

**Sideloadly** (Mac or Windows): drop `CMFX.ipa` on Sideloadly with the iPhone plugged in, enter your Apple ID and
press **Start**.

Then, on iOS 16 or later:

- **Developer Mode**: **Settings › Privacy & Security › Developer Mode** on. The iPhone restarts; confirm with
  **Turn On**.
- If CMFX says "Untrusted Developer": **Settings › General › VPN & Device Management ›** your Apple ID **› Trust**.

With a free Apple ID an app stays signed for **7 days**, and at most 3 sideloaded apps can be active. AltStore and
SideStore refresh CMFX by themselves when they can (AltServer running on the same Wi-Fi for AltStore). If CMFX stops
opening, refresh it in **My Apps**. Your settings stay.

## First launch

1. Open CMFX. Allow **Bluetooth** (needed) and **notifications** (watch apps ask through them).
2. **Watch** tab: CMFX finds the watch Nothing X is connected to and reads it.
3. Follow **Setup** on the Watch tab: firmware, App Loader, apps, updates. Keep the watch on its **watch face** while
   apps install, and **close Nothing X** while the firmware goes out.
4. Location, Calendars, Reminders, Photos and the microphone are asked for only when something needs them.

### Firmware by hand

Setup's first step opens **Watch › Firmware & App Loader**:

- **From fmc.tools**: **Check for updates**, then **Install** (or **Update**). It is about 57 MB.
- **From a file**: **Install firmware from a file…** and pick an OTA image for the CMF Watch Pro 2 (the patched
  firmware from fmc.tools, or one built with [cmf-watch-sdk](https://github.com/InukaAsith/cmf-watch-sdk)'s `make fw-ota`). CMFX checks it before anything goes out.
- **Reinstall**: the same image again, for a watch that misbehaves after an update.

Before you start: charge the watch, keep the phone next to it, and **close Nothing X** (swipe it away). Keep CMFX
open until it says the firmware was sent. The watch then installs it and restarts by itself, which takes a few minutes.
If Nothing X can't see the watch afterwards, forget the watch in iOS Bluetooth settings and add it again in Nothing X.

### FMC account

**More › FMC account › Sign in** with your fmc.tools account (email, or Google/GitHub where offered) for watch faces
on your watch and your uploads. CMFX works without it.

### Next to FMC Companion

CMFX and FMC Companion can both be installed. Both hear the watch, and only one may answer the watch apps'
service requests (weather, calendar, notifications, web), or the watch gets two answers:

- **Android**: when FMC Companion is installed, CMFX leaves those requests to it by itself (**Settings › FMC
  Companion** to change it).
- **iPhone**: turn on **Settings › FMC Companion answers the watch apps** if FMC Companion runs on the same iPhone.

CMFX always keeps its own apps (the Hub and Watch Replies).

### The CMFX apps in the FMC store

The watch apps are also in the FMC store, as **cmfx-notes**, **cmfx-maps** and so on, built for the store's SDK
and App Loader, which are older than CMFX's: some things (dragging lists and maps, the status bar, bigger map caches)
are left out there. They need CMFX on the phone. CMFX comes with the full, newer builds: **Setup** puts them in place
of the store ones, and CMFX's app list doesn't offer the store builds.

### Permissions (Calendar, Reminders, Location …)

Store apps such as Calendar and Reminders read your phone's data through CMFX. Open **Watch › Apps ›** the app:

- **Allow <app> to access** lists Calendars, Reminders, Location, Weather and Send Notifications for every app on
  the watch, so you can allow them **before** the app first asks. Turning one on also asks iOS for its permission.
- **Show text on the watch** must be on for calendar titles and notification text to show; it's off by default.
- An app that asks for something you haven't answered sends a notification "‹app› wants …": tap it to answer.
- If iOS permission is off, the row says **Off in iOS Settings**: **Settings › CMFX** and turn it on.

## Troubleshooting

| What you see | What to do |
|---|---|
| "Close Nothing X first" | Swipe Nothing X away, then try again |
| An install says the app or Apps menu is open | Go back to the watch face, then try again |
| The watch isn't found | Bluetooth on, the watch close by and connected in Nothing X; check again on the Watch tab |
| A watch app waits for the phone | Open CMFX once; keep Bluetooth on (Android: Settings › Watch services on) |
| Weather or calendar on the watch answer twice or not at all | Check the FMC Companion switch in Settings |
| CMFX (iPhone) won't open after a week | Refresh it in AltStore / SideStore (free signing lasts 7 days) |

## Build

```bash
# iPhone
brew install xcodegen
ios/fetch-loader.sh && ios/fetch-apps.sh   # the bundled App Loader and watch apps
ios/build.sh                               # → ios/dist/CMFX.ipa, unsigned
(cd ios/HubKit && swift test)              # the watch protocols, byte for byte against cmf-watch-sdk's hosts

# Android
cd android
./fetch-watch.sh                           # the bundled loader and watch apps (GH_REPO=InukaAsith/cmf-watch-sdk)
./gradlew testDebugUnitTest assembleDebug
```

WhatsApp's bridge (whatsmeow, `ios/WABridge`) is built by CI: gomobile for iOS, and `android/wabridge.sh` for
Android (it needs the Android NDK). A local Android build without it shows WhatsApp as not in the build.
Android uses Gradle 9.8.1 and AGP 9.4.1 on the JDK at hand (17 to 27).

## Licence

GPL-3.0 (see LICENSE). Contains code from FMC Companion (MIT, THIRD_PARTY_FMC_LICENSE) and TwinDesk (GPL-3.0).
WhatsApp support uses whatsmeow (MPL-2.0); CMFX is an unofficial WhatsApp client, which WhatsApp's terms don't allow:
use it at your own risk. Map data © OpenStreetMap contributors.
