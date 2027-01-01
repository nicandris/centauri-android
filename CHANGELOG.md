# Changelog

The release workflow adds each release here, from its notes in `fastlane/metadata/android/en-US/changelogs/`.

## 1.1.5 - 2027-01-01

- Labs: spool manager. Connect Spoolman or FilaMan in Settings, then choose which spool is in each Canvas tray, fill in spool tags from a spool, and link NFC stickers to it

## 1.1.4 - 2026-12-28

- Spool tags: take a photo of the filament and tap it to pick its color, or mix one with sliders

## 1.1.3 - 2026-12-24

- A print no longer stays on "Preheating done" when the printer keeps reporting it: progress, Pause and the first-layer and time-left alerts work again

## 1.1.2 - 2026-12-23

- Home and jog are no longer sent once a print has started (from a dialog left open)
- The camera stream stops while the app is in the background, saving battery
- No "Print paused" alert for a print you stopped right after pausing it

## 1.1.1 - 2026-12-09

- What's new (Settings → About) shows the release notes in the app, no browser needed

## 1.1.0 - 2026-12-07

- Experimental: connect to a Centauri Carbon running OpenCentauri COSMOS (Klipper and Moonraker). Switch it on in Settings, then enter the printer's IP address

## 1.0.2 - 2026-12-06

- Spool tags: writes to NTAG213 stickers whose chip doesn't answer NXP's version query (common on cheap NFC stickers)
- A failed tag write now says why
- Spool tags: Copy a tag reads any Canvas spool tag into the form, ready to write to a blank sticker
- Spool tags are out of Labs: write a tag from a tray's details or Settings, or add the Tags tab

## 1.0.1 - 2026-12-03

- Spool tags: a new look. The tag is drawn as an Elegoo spool in your filament's colour, with its type, temperatures and weight on it
- Tap the spool, then hold a tag to the phone: one tap writes one tag, so no tag gets overwritten by accident
- Color swatches next to the hex field; material and type side by side

## 1.0.0 - 2026-12-03

- Version 1.0
- Camera: says so when the stream stops, instead of freezing on the last frame
- Rotating, folding, switching tabs or a short reconnect keeps dialogs, the camera, search and scroll position
- Notifications: "lost contact" arrives on time with the screen off; a dismissed alert stays dismissed; "minutes left" goes once it no longer applies
- A printer found at a new address is used only after you confirm; other apps can't trigger Stop
- Spool tags: only NTAG213/215/216 tags are written, after checking the tag
- Many smaller fixes: finish time, bulk delete (ticks survive a search), history durations, larger touch targets, widgets after a restart

## 0.9.15 - 2026-12-03

- Alerts get a Camera button; error alerts also get Pause
- A pause that ends within 15 seconds no longer alerts; a runout pause names the empty Canvas tray
- The first-layer snapshot is on by default; the chamber light switched on for a photo goes off after 2 minutes

## 0.9.14 - 2026-12-03

- Files and History share one Prints tab, with a Files | History switch at the top

## 0.9.13 - 2026-12-03

- A banner at the top when a newer version is out: the app asks GitHub once when it opens (Settings → Check for updates at start turns it off)

## 0.9.12 - 2026-12-03

- Spool tags (Labs): optional tab in the bottom bar (Settings → Spool tags in the bottom bar)

## 0.9.11 - 2026-12-03

- Labs: write Canvas spool tags (NTAG213/215/216 stickers) from a tray's details or from Settings
- Canvas: choosing the tray a print uses is out of Labs (tried on a real Canvas)

## 0.9.10 - 2026-11-27

- Dependency updates

## 0.9.9 - 2026-11-20

- Dependency updates

## 0.9.8 - 2026-11-15

- Canvas: the tray feeding the nozzle no longer shows as "Empty"

## 0.9.7 - 2026-11-13

- Dependency updates

## 0.9.6 - 2026-10-30

- Dependency updates

## 0.9.5 - 2026-10-27

- Shorter README and new screenshots

## 0.9.4 - 2026-10-27

- Paused-print alert: lights the chamber for its photo, has a Resume button, and clears itself once the print resumes
- "Lost contact with the printer" now comes after 2 minutes instead of 5

## 0.9.3 - 2026-10-25

- The first-layer photo switches the chamber light on first, like the finish photo

## 0.9.2 - 2026-10-23

- Settings → Notifications: switch off the time left chip in the status bar (Android 16)

## 0.9.1 - 2026-10-23

- The chamber light comes on for 3 minutes for the finished or error alert's camera photo

## 0.9.0 - 2026-10-23

- Control tab, clearer Paused/Error states with the reason, Print again from Status and History
- Notification actions (Pause, Light, Stop), Android 16 Live Update, a switch per notification type
- Start-print sheet that remembers your options; History details, filters and totals
- Widgets, Quick Settings tile, shortcuts; finds the printer again after an IP change
- Language picker, Material You, check for updates; many fixes

## 0.8.1 - 2026-10-23

- Files and History: search by name, sort by newest, oldest or name, and choose whether prints with an unknown date go first or last
- Status screen warns while the printer's clock is out of sync (stuck at 1970); switch it off in Settings → Notifications

## 0.8.0 - 2026-10-23

- Print alerts name the job and show a camera snapshot
- Move axes is out of Labs: an Elegoo-style round pad for X/Y with home in the centre (it asks first) and a Z rocker
- Printer settings → Details: model, firmware, printer clock, build volume, network, MAC, free space and more
- History and Files: prints the printer dated 1970 (its clock wasn't set) now list first as "Date unknown"
- No "Choose a file" while the printer is already starting a job

## 0.7.1 - 2026-10-21

- New Labs page (⋮ → Labs): features not yet tried on a real printer are off until you switch them on there
- Move axes, skip preheating / stop filament feed and the Canvas tray choice now live in Labs

## 0.7.0 - 2026-10-21

- Move axes: nudge X, Y or Z by 0.1, 1 or 10 mm from Printer settings (when idle)
- Skip preheating, or stop the filament feed, from the status screen while the printer is doing either
- Canvas: a picked tray stays picked when the printer re-reads it, and resets if the Canvas goes away

## 0.6.0 - 2026-10-21

- Canvas: see each tray's colour and filament and which one is feeding, and pick the tray to print from
- GitHub colours in light and dark, with outlined status cards
- Demo mode now has a Canvas

## 0.5.1 - 2026-10-20

- About screen: version, licence and the open-source libraries the app uses

Installs over 0.2.0 and later.

## 0.5.0 - 2026-10-20

- New pixel-art icon, also in notifications
- Alerts say why a print stopped or paused when the printer reports it: filament ran out, jam, print came loose, homing failed…
- An alert when the app loses contact with the printer during a print
- Store listings prepared for F-Droid and IzzyOnDroid (English, Dutch, Greek)

Installs over 0.2.0 and later. Coming from 0.1.0: uninstall once first (new signing key).

## 0.4.0 - 2026-10-20

- Tablets, foldables and landscape: navigation rail, camera beside the status, files and history as list and detail side by side
- Dutch and Greek translations; pick the app's language in Android settings (13+)
- TalkBack: file and history rows say what a tap does
- Fix: when the printer closed the connection itself, the app kept showing "connected" instead of reconnecting
- Unit tests for all non-UI code, and checksum verification of every build dependency

Installs over 0.2.0 and 0.3.0. Coming from 0.1.0 or earlier: uninstall once first (new signing key).

## 0.3.0 - 2026-10-20

- History: **Print again** from any entry, and remove entries
- Files: delete files from the printer (with confirmation)
- Printer settings: rename the printer

Installs over 0.2.0. Coming from 0.1.0 or earlier: uninstall once first (new signing key).

## 0.2.0 - 2026-10-20

**Signed with a new release key.** If you installed 0.1.0 or earlier, uninstall it once before installing this; future updates will install over it.

- Demo mode: try every screen with a simulated printer ("Try the demo" on the welcome screen)
- Printer settings: built-in presets (PLA, PETG, ABS, Cool down) and saving your current settings as a preset
- Welcome screen finds the printer automatically, with an IP fallback; Android 17 local-network permission
- Video pause is instant; fullscreen keeps the pause state
- Clearer errors when the printer is offline or slow, and commands tell you when they weren't sent
- Many reliability fixes from code review (connection handling, thumbnails, notifications)

## 0.1.0 - 2026-10-20

Stock Material 3 redesign.

- Welcome screen that finds the printer automatically
- Status: live camera, finish time, progress, pause/stop with confirmation, temperatures, chamber light
- Files (start a print) and History tabs
- Printer settings: temperature targets, print speed, fans, homing
- Print progress notification and alerts on finish, pause, stop or error
- Fullscreen camera fix; Android 17 local-network permission

New package id (app.centauri.remote): uninstall the 0.0.x app before installing.
