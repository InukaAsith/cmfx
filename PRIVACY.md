# Privacy

CMFX has no servers and collects nothing. There is no analytics, no crash reporting and no account of ours.

**On the phone only**: your keys and sign-ins (Spotify, Google, YouTube, Gemini, mail passwords, the WhatsApp
session, your FMC account token) are stored on the phone, encrypted (iOS Keychain; Android Keystore). Notes,
recordings and the WhatsApp chat store stay in the app's own storage. Caches made while a watch app runs are deleted
when the app closes.

**What leaves the phone**, only when you use the feature, straight to that service and under its terms:

| Feature | Goes to |
|---|---|
| Watch faces, store apps, firmware, FMC account | fmc.tools |
| Spotify, Spotify player | Spotify's Web API (and YouTube Music for the songs' sound) |
| YouTube Music | YouTube |
| Gemini | Google's Gemini API, with your key |
| Mail | Gmail's API, or your IMAP/SMTP servers |
| WhatsApp | WhatsApp's servers, as a linked device |
| Maps, Navigation, Offline Maps | OpenStreetMap services: Photon (search), OSRM (routes), OpenFreeMap (map data); your position only for a route or search you start |
| Browser | the sites you open; DuckDuckGo, Wikipedia or Google for searches |
| Weather (store apps) | Open-Meteo, with a rounded position |
| App updates | GitHub (this repository's releases) |

**Permissions** are asked only when a feature needs them: Bluetooth (the watch), location (routes, weather),
photos, calendars and reminders (store apps you allow), microphone (Android's speech recognizer for the watch's own
audio), notifications and notification access (Watch Replies, Google Maps' turns).

Questions: open an issue on this repository.
