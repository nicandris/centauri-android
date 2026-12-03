# Centauri

A native Android app to watch and control an **Elegoo Centauri Carbon** 3D printer over your local
network. No cloud, no account, no WebView: the app talks to the printer directly using the same
local protocol (SDCP) the printer's own web interface uses.

> Unofficial app, not affiliated with or endorsed by Elegoo. "Elegoo" and "Centauri Carbon" are
> trademarks of their owner.

<!-- Light or dark screenshots, following the reader's GitHub theme. -->
| Status | Files | Start a print |
|---|---|---|
| <picture><source media="(prefers-color-scheme: dark)" srcset="docs/screenshots/status.png"><img alt="Status" src="docs/screenshots/status-light.png"></picture> | <picture><source media="(prefers-color-scheme: dark)" srcset="docs/screenshots/files.png"><img alt="Files" src="docs/screenshots/files-light.png"></picture> | <picture><source media="(prefers-color-scheme: dark)" srcset="docs/screenshots/start.png"><img alt="Start a print" src="docs/screenshots/start-light.png"></picture> |

Screenshots are from the built-in demo mode, so you can try the app without a printer too.

## Features

- **Status and camera**: progress, finish time, layer, temperatures, live view and fullscreen, chamber light
- **Pause, resume and stop**, with confirmation
- **Control**: nozzle and bed targets, speed modes, fans, presets, homing, moving the axes
- **Files**: search, sort, thumbnails; start a print (plate side, auto-leveling, timelapse, Canvas tray); delete
- **History** (beside Files, under one Prints tab): how each print ended and why one failed; print again, remove entries
- **Canvas**: each tray's filament and colour, which one is feeding, which tray a print uses
- **Notifications**: progress with Pause/Resume and Stop, alerts with a camera photo, a first-layer
  snapshot, a reminder before the end, lost contact
- **Widgets**, a chamber light tile, launcher shortcuts, an alarm for when a print ends
- **Printer details**: rename, firmware, free space, network, printer clock
- **Demo mode**: try it without a printer
- **Update banner**: when the app opens it asks GitHub once for a newer release (Settings can turn that off)
- Phones, tablets and foldables; light and dark; English, Dutch and Greek
- **Labs**, off by default until tried on a real printer: skip preheating and stop filament feed,
  USB drive in Files, timelapses in History, **Canvas spool tags** (write NTAG213/215/216 filament
  tags over NFC, from a tray or by hand; optionally as its own tab)

## Requirements

- Android 13 (API 33) or newer
- A Centauri Carbon (the original; the Centauri Carbon 2 uses a different protocol) on the same
  network as the phone. Away from home, a VPN into your network works.

Spool tags (Labs) need a phone with NFC; the rest of the app doesn't.

On Android 17 and newer the app asks for **local network access** on first launch; it needs it to
reach the printer.

## Install

Download the APK from [Releases](../../releases) and open it on your phone. The app isn't on
F-Droid or IzzyOnDroid yet; the store texts for those are ready in `fastlane/metadata/android/`.

When it opens, the app asks GitHub once whether a newer release is out and shows a banner if so;
Settings → **Check for updates at start** turns that off. Apart from that and the links you tap,
nothing leaves your network.

## Build

```sh
./gradlew assembleDebug            # app/build/outputs/apk/debug/app-debug.apk
./gradlew testDebugUnitTest lintDebug
./gradlew createDebugUnitTestCoverageReport   # app/build/reports/coverage/test/debug/index.html
./gradlew verifyDebugUnitTestCoverage         # fails below 100% of lines outside the Compose screens (CI runs it)
```

Requires JDK 17 or newer and the Android SDK (platform 37). Unit tests run on the JVM, with
Robolectric where they need the Android framework; they cover all non-UI code.

Dependencies are checked against `gradle/verification-metadata.xml`: PGP signatures where the
artifact is signed (keys in `gradle/verification-keyring.keys`), SHA-256 otherwise. After changing a
dependency, regenerate both:

```sh
./gradlew --write-verification-metadata pgp,sha256 --export-keys testDebugUnitTest lintDebug assembleDebug assembleRelease
rm gradle/verification-keyring.gpg   # the .keys file is the one kept in git
```

Key servers are off in the metadata, so builds only use the committed keyring. For a dependency
signed with a key that isn't in it yet, set `<key-servers enabled="true"/>` for the regeneration
run and switch it back afterwards. Dependabot's Gradle PRs don't update these files: check the PR branch out, run
the command above, and push the result before merging, or CI fails verification.

Release builds are unsigned unless a `keystore.properties` file (not tracked) provides
`storeFile`, `storePassword`, `keyAlias` and `keyPassword`.

## Release

`main` always holds the next unreleased version.

1. In the PR, write `fastlane/metadata/android/en-US/changelogs/<versionCode>.txt` for `main`'s
   `versionCode` (release notes and F-Droid; without it the release gets generated notes).
2. Merge. CI tests, builds and signs the APK, publishes it as the `v<versionName>` release and tag
   (once F-Droid and IzzyOnDroid list the app, they pick the tag up from there), then commits the
   next patch version to `main` with `[skip ci]`. For a minor or major release, bump
   `versionName` in the PR instead.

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
