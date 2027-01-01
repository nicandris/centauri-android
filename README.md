# Centauri

A native Android app to watch and control an **Elegoo Centauri Carbon** 3D printer over your local
network. No cloud, no account, no WebView: the app talks to the printer directly using the same
local protocol (SDCP) the printer's own web interface uses.

> Unofficial app, not affiliated with or endorsed by Elegoo. "Elegoo" and "Centauri Carbon" are
> trademarks of their owner.

<!-- Light or dark screenshots, following the reader's GitHub theme. -->
| Status | Prints | Start a print | Spool tags |
|---|---|---|---|
| <picture><source media="(prefers-color-scheme: dark)" srcset="docs/screenshots/status.png"><img alt="Status" src="docs/screenshots/status-light.png"></picture> | <picture><source media="(prefers-color-scheme: dark)" srcset="docs/screenshots/prints.png"><img alt="Prints" src="docs/screenshots/prints-light.png"></picture> | <picture><source media="(prefers-color-scheme: dark)" srcset="docs/screenshots/start.png"><img alt="Start a print" src="docs/screenshots/start-light.png"></picture> | <picture><source media="(prefers-color-scheme: dark)" srcset="docs/screenshots/tags.png"><img alt="Spool tags" src="docs/screenshots/tags-light.png"></picture> |

Screenshots are from the built-in demo mode, so you can try the app without a printer too.

## Features

- **Status and camera**: progress, finish time, layer, temperatures, live view and fullscreen, chamber light
- **Pause, resume and stop**, with confirmation
- **Control**: nozzle and bed targets, speed modes, fans, presets, homing, moving the axes
- **Prints**: Files and History under one tab
  - Files: search, sort, thumbnails; start a print (plate side, auto-leveling, timelapse, Canvas tray); delete
  - History: how each print ended and why one failed; print again, remove entries
- **Canvas**: each tray's filament and colour, which one is feeding, which tray a print uses
- **Spool tags**: write NTAG213/215/216 Canvas filament tags over NFC, from a tray or by hand, or copy
  one from another spool; pick the colour with the camera or sliders; optionally as its own tab
- **Notifications**: progress with Pause/Resume and Stop; alerts with a camera photo and a Camera
  button (Pause on errors, the empty Canvas tray on a runout); a first-layer snapshot; a reminder
  before the end; lost contact
- **Widgets**, a chamber light tile, launcher shortcuts, an alarm for when a print ends
- **Printer details**: rename, firmware, free space, network, printer clock
- **Demo mode**: try it without a printer
- **Update banner**: when the app opens it asks GitHub once for a newer release (Settings can turn that off)
- Phones, tablets and foldables; light and dark; English, Dutch and Greek
- **Labs**, off by default until tried on a real printer: skip preheating and stop filament feed,
  USB drive in Files, timelapses in History, Spoolman or FilaMan (choose the spool in each Canvas tray, fill in spool tags,
  link NFC stickers)
- **Klipper printers** (experimental, a switch in Settings): a Centauri Carbon running OpenCentauri COSMOS,
  by its IP address; so far tested against a simulated Klipper printer only

## Requirements

- Android 13 (API 33) or newer
- A Centauri Carbon (the original; the Centauri Carbon 2 uses a different protocol) on the same
  network as the phone. Away from home, a VPN into your network works.

Spool tags need a phone with NFC; the rest of the app doesn't.

On Android 17 and newer the app asks for **local network access** on first launch; it needs it to
reach the printer.

## Install

Download the APK from [Releases](../../releases) and open it on your phone. The app isn't on
F-Droid or IzzyOnDroid yet; the store texts for those are ready in `fastlane/metadata/android/`.

When it opens, the app asks GitHub once whether a newer release is out and shows a banner if so;
Settings → **Check for updates at start** turns that off. Apart from that, the links you tap and the
Spoolman or FilaMan server you may enter yourself, nothing leaves your network.

## Build

Needs JDK 21 and the Android SDK (platform 37.2).

```sh
./gradlew assembleDebug                       # app/build/outputs/apk/debug/app-debug.apk
./gradlew testDebugUnitTest lintDebug         # unit tests (JVM + Robolectric) and lint
./gradlew verifyDebugUnitTestCoverage         # CI's 100% line gate (Compose screen files excluded)
./gradlew assembleRelease -PnoUpdateCheck     # no GitHub update check, for F-Droid
```

Release builds are unsigned unless an untracked `keystore.properties` provides `storeFile`,
`storePassword`, `keyAlias` and `keyPassword`.

**Dependency verification.** Dependencies are checked against `gradle/verification-metadata.xml`
(PGP where signed, SHA-256 otherwise). After changing one, including on a Dependabot PR, regenerate
and commit the result:

```sh
./gradlew --write-verification-metadata pgp,sha256 --export-keys testDebugUnitTest lintDebug assembleDebug assembleRelease
rm gradle/verification-keyring.gpg   # keep only the .keys file
```

Key servers are off, so a new signing key needs `<key-servers enabled="true"/>` for that one run.
Robolectric's own runtime jars are downloaded outside this check.

## Release

`main` always holds the next unreleased version, and a merge is released only when it ships notes:

1. In the PR, add `fastlane/metadata/android/en-US/changelogs/<versionCode>.txt` for `main`'s
   `versionCode`. No notes, no release (docs, CI and dependency bumps wait for the next one).
2. Merge. The workflow tests and builds unsigned, signs in a separate job that runs no build code,
   publishes `v<versionName>`, then pushes the next patch version to `main` with `[skip ci]` (and records the
   released `versionCode=versionName` in `app/versions.properties` for the in-app release notes, and the notes
   in [CHANGELOG.md](CHANGELOG.md)). For a
   minor or major release, bump `versionName` in the PR.
3. Let it finish before merging the next PR with notes.

Repository settings this relies on (GitHub, not code):

- **Environment `release`**: required reviewers, `main` only, and the `KEYSTORE_*`/`KEY_*` secrets.
- **Protected `main`** (optional): store a token on the ruleset's bypass list as `BUMP_TOKEN` in the
  `release` environment; the bump push uses it. Then require a PR and the `CI / build` check.

## How it works

| What | How |
|---|---|
| Discovery | UDP `M99999` to port 3000 (subnet broadcast, or a typed IP) |
| Status and commands | JSON over a WebSocket on port 3030 |
| Camera | MJPEG over HTTP on port 3031, enabled on demand (the printer has few video slots) |
| Thumbnails | PNGs served by the printer over HTTP |
| Spool tags | NFC: pages 16–24 of an NTAG213, laid out as on Elegoo's own spools |

Command payloads follow the
[elegoo-homeassistant](https://github.com/danielcherubini/elegoo-homeassistant) integration; start
print, file list and file info follow the printer's own web interface; Canvas trays and the tray
to print from (`slot_map`) follow Elegoo's own
[elegoo-link](https://github.com/elegooofficial/elegoo-link) client. The spool tag layout matches tag dumps in
[OpenCentauri/Elegoo-Tag-Library](https://github.com/OpenCentauri/Elegoo-Tag-Library); material
codes come from [Savion/elegoo-rfid-editor](https://github.com/Savion/elegoo-rfid-editor) (MIT).

## License

[MIT](LICENSE)
