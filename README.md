# ePlayHD Android App — v1

Native Android shell (Kotlin + WebView) for https://eplayhd.net, with
Firebase push notifications, device registration, in-app update /
force-update, and maintenance mode. The server side lives in the PHP
package: `api/app/`, `admin/app-manager.php`, `database/app-schema.sql`.

## What the app includes (v1.0.7)

- v1.0.7 (Phase 2 player, scoped): tapping a match, event or channel
  card now opens the native player (`StreamPlayerActivity`), like
  Network Stream — NOT the iframe/WebView player. Playback is
  DIRECT ONLY: the app plays the real origin URL itself with the
  header values saved on the server row (Referer / Origin /
  User-Agent, from the feed's new `direct` field in
  `match-servers.php`), so no video load lands on eplayhd.net and no
  proxy is used by the app. Iframe pages are fetched directly
  in-app and their .m3u8/.mpd URLs extracted (quoted URLs +
  base64/atob candidates, as the website proxy does); fawnews-family
  pages fall back to Referer `http://www.fawanews.sc` when the feed
  gave no Referer. Servers with cookies or DRM material have no
  `direct` field and fall back to the website player in the WebView,
  as do zero-server and total-failure cases (via the
  ActivityResultLauncher fallback) and old feeds without the field.
  Server chips switch servers without leaving; errors cascade to
  the next attempt, then the next server, then Retry / "Open in web
  view". Fullscreen toggles landscape; back exits fullscreen first.
  No new dependencies (Media3 1.4.1 already present). The feed patch
  ships separately as `eplayhd-feed-v2.zip` (api/feed/_common.php
  only) and must be deployed + verified live before this build is
  installed, or every tap falls back to the WebView.

## What the app includes (v1.0.6)

- v1.0.6 (Phase 1.1 polish, from Sharif's phone screenshots of v1.0.5):
  the native home list is now single-column — one match/event/channel/
  tournament card per full-width row, like the site's mobile home —
  and team names wrap at word boundaries only (the squeezed half-width
  grid had split words mid-word, "Totte/nham"). Tapping a match no
  longer shows a black screen: the WebView is warmed at launch in the
  background (home URL loaded while the native home stays visible, as
  in v1.0.4) and a spinner + "Loading…" state covers the WebView area
  while a tapped page loads. The banner slide reserves its height with
  the dark background and shows its title/badge immediately; the
  artwork fades in when downloaded, shown whole (no top clipping).

## What is already built

- `MainActivity`: full-screen WebView, native loading bar, pull-to-refresh,
  offline/retry screen, fullscreen video, back-button handling, outside
  links open in the browser. No address bar — nothing says "WebView".
- Native home screen (v1.0.5, Phase 1): the launch/Home screen is now
  native, fed by `GET https://my.eplayhd.net/api/feed/home.php?q=` —
  banner carousel (auto-advance, dots, arrows, LIVE/Watch Now/countdown
  badges), sport chips + status pills with counts, the match/event list
  (events first, then matches, as on the site; single-column since
  v1.0.6), Sports Channels and Live
  Tournaments previews. Match cards mirror the site card (format badges
  with the site's colours, TEST Day N, match-label badge, Lineup
  Announced, football big-score + minute clock with frozen HT, cricket
  innings/toss/result lines, countdowns ticking once a second). Since
  v1.0.7, tapping a match/event/channel card opens the native player
  (direct playback, WebView fallback when nothing plays natively);
  tournament cards, banners and View All still open the WebView.
  Channels/Tournaments
  bottom-nav, the drawer, back behaviour (a page opened from home
  returns to the native home), splash and maintenance handling are
  unchanged apart from the stated additions. Images load with a tiny
  built-in loader (`ImageLoader.kt`, no Coil/Glide); JSON parses with
  `org.json` (`HomeFeed.kt`); the only new dependency is
  `androidx.recyclerview:recyclerview:1.3.2`. Feed maintenance mode
  shows the existing maintenance view. Theme toggle is deferred to
  Phase 5 and is not built.
- `PushService` + `EPlayHDApp`: Firebase Messaging, notification channel
  `eplayhd_live`, tap opens the pushed match/page inside the app.
- `DeviceRegistration`: random device UUID, model / Android version /
  app version / FCM token are POSTed to `api/app/register-device.php`.
  No phone number, IMEI or contacts are ever collected.
- `AppUpdate`: on launch it calls `api/app/check-update.php`. Force
  update = non-cancellable dialog; optional update = Later button;
  Update downloads the APK and opens the installer. Maintenance mode
  blocks browsing with the admin's message. Any server failure is
  silent — the app never blocks because the update check failed.

## What the app includes (v1.0.4)

- v1.0.4: real Firebase config (`google-services.json` from Sharif's
  Firebase project, package `net.eplayhd.app`). The app API
  (device registration, update checks) now calls
  `https://my.eplayhd.net/api/app/` — the endpoints live there and
  eplayhd.net is not touched. Push notifications can carry an image
  (big-picture style, downloaded with a plain HttpURLConnection, no
  new libraries). Server side: scheduled pushes + match reminders
  with editable message templates (`{team_a} {team_b} {time}
  {tournament}`) in the App Manager on my.eplayhd.net. Top-bar
  icons fixed: the hamburger menu drawable had a hardcoded black
  stroke on the near-black bar (invisible) — now white, with an
  explicit white tint on both the menu and bell buttons.

## What the app includes (v1.0.3)

- v1.0.3: WebView styling fix — mixed content allowed (the site's
  Tailwind Play CDN / http assets were blocked in the WebView while
  Chrome looked fine), WebView cache cleared once per version, and
  the site-chrome hiding re-applied after the design script runs.

## What the app includes (v1.0.2)

- v1.0.2: native top bar — menu button top-left opens the drawer,
  notification bell top-right opens the push inbox (saved FCM messages,
  unread badge). The website's own header and bottom bar are hidden
  inside the app (JS injection + server-side `ePlayHD-App` user-agent
  check in `index.php`), so there is only one bottom bar. Bottom nav
  is Home / Channels / Tournaments only.

## What the app includes (v1.0.1)

- Branded splash screen (TV logo, name, tagline, loading bar) + native
  splash API, so launch never shows a bare black screen.
- Native bottom navigation: Home / Channels / Tournaments / Menu, synced
  with the page shown in the WebView.
- Native drawer menu: Network Stream, Share Our App, Update App,
  Floating Player (picture-in-picture for fullscreen video), Refresh,
  Open in Browser, Exit.
- Network Stream: a native ExoPlayer screen that plays an HLS/DASH URL
  with Cookie / Referer / Origin headers and optional ClearKey DRM.
- Launcher icon and splash icon: the TV icon cut from the official
  ePlayHD logo. Play Protect still warns on first install of any
  sideloaded APK (also true for Sportzfy/CricFy); tap Scan app, then
  More details > Install anyway. The APK is a small R8-shrunk build
  (v1.0.0 was 1.58 MB on device).

## Build the APK — no PC needed (GitHub Actions)

Push this folder to a GitHub repository (see below). Every push to
`main` runs `.github/workflows/build-apk.yml` on GitHub's own runner:
JDK 17 + Android SDK, `./gradlew assembleDebug`, and the APK is saved
as the `eplayhd-debug-apk` artifact (Actions tab → latest run →
Artifacts, download the zip, unzip, install the APK on a phone).
No PC and no Android Studio are needed — only a phone browser logged
in to the same GitHub account.

## Build the APK on a PC (needs JDK 17 + Android SDK)

```bash
cd eplayhd-app
# first run only: accept SDK licences
#   $ANDROID_HOME/cmdline-tools/latest/bin/sdkmanager --licenses
./gradlew assembleDebug
# APK: app/build/outputs/apk/debug/app-debug.apk
```

For a release APK, create a keystore ONCE on a trusted machine, keep
its password private, sign with it, and reuse the SAME keystore for
every later release (a different keystore = users must uninstall first):

```bash
keytool -genkeypair -v -keystore eplayhd-release.keystore \
  -alias eplayhd -keyalg RSA -keysize 2048 -validity 10000
./gradlew assembleRelease   # after signing config is added in app/build.gradle.kts
```

## Before push notifications work (Sharif, in his own browser)

Push needs a real Firebase project — it cannot be created from chat:

1. Go to Firebase Console (console.firebase.google.com), create a
   project, add an Android app with package `net.eplayhd.app`.
2. Download `google-services.json` and replace
   `eplayhd-app/app/google-services.json` (the file in this repo is a
   TEMPLATE with placeholder values — the app builds with it, push
   simply stays off). Rebuild the APK.
3. In Firebase: Project settings → Service accounts → Generate new
   private key. Open `config/config.php` on the server in cPanel File
   Manager and paste the whole JSON as the value of
   `firebase_service_account_json`. Never paste it in chat.
4. Import `database/app-schema.sql` once in phpMyAdmin, upload
   `api/app/`, `admin/app-manager.php`, and the updated config.
5. Open https://eplayhd.net/admin/app-manager.php — Firebase should
   say "Configured". Install the APK on a phone, open it once, reload
   App Manager: the device should appear.

## Publishing a new version

1. Bump `versionCode` (+1) and `versionName` in `app/build.gradle.kts`.
2. Build the APK, upload it to `public_html/app/` on cPanel, e.g.
   `https://eplayhd.net/app/eplayhd-1.1.0.apk`.
3. In App Manager → New app version, enter the version name, code and
   APK URL. Tick "Force update" only when old versions must stop.
   The app checks on every launch; users on older versions get the
   dialog automatically.

## First APK without Firebase

The template `google-services.json` lets the first APK build and run
today: WebView, update check, device list (without push tokens) and
App Manager all work. Push activates only after steps 1–3 above.
