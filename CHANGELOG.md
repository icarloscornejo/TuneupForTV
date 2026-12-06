# Changelog

All notable changes to this project are written here. The format follows
[Keep a Changelog](https://keepachangelog.com/en/1.1.0/) and the project uses
[Semantic Versioning](https://semver.org/).

## [Unreleased]

### Added

- The result of a speed test shows the top speed reached with each request size, download and upload, and the speed
  of the TV's own Wi-Fi or Ethernet link when Android tells it.
- The M-Lab and fast.com screens say why their figures can read lower than your line.

### Changed

- The Cloudflare test sends a fixed, short list of requests of growing sizes (1 to 50 MB) over 4 connections, instead
  of repeating 25 MB requests over 6, so it asks for far less and moves less data.
- fast.com is set to 8 parallel connections and a test of at least 15 seconds.
- Two new permissions, granted at install: reading the network and Wi-Fi state, for the link speed.

### Fixed

- With the remote, every screen now opens with one control focused: Debloat after Back from the confirmation, the
  Launcher step of the cleanup, and Health (which was waiting for its first reading).
- Back to Home puts the focus on the card that was opened, not always on Packages.
- Packages: after "Select several" and Back, the focus is on "Select several"; "Select all" and "Clear" keep the
  focus when they swap.
- The search box leaves edit mode when Back closes the keyboard, so the arrows move to the next control again.
- A package's page opens with a harmless button focused (Restore or Force stop), never Disable or Uninstall.
- On a fast line Cloudflare answered that the request limit was reached and no test finished. If the limit still comes
  in the middle of a test, what was measured is shown as "test cut short".
- The wait after a limit is shown in minutes or hours instead of seconds.
- When Cloudflare is limiting requests, fast.com is offered first and M-Lab after it, since M-Lab reads far below a
  fast line.
- Debloat: a row that is not ticked no longer says "Will disable" (it says "Not selected"), and the header, the tab,
  the footer and Home count the same apps. The screen reader is no longer counted as something to disable.
- Debloat: a group explanation written on several lines of a list is shown whole, not only its last line.
- Debloat: the cleanup confirmation names the apps about to be disabled.
- Home: the facts under each card wrap to up to 3 lines instead of being cut with an ellipsis.
- Packages and Processes say how many there are in all when their filter hides some, so the numbers match Home.
- Packages and Processes open with an empty search when you come from Home.
- A count of 1 reads in the singular ("1 app", "1 package") in English and Spanish.

## [1.2.0] - 2026-12-05

### Added

- A speed test screen, on a card on Home: download, upload, ping and jitter measured against speed.cloudflare.com,
  with live values, Cancel, and a line saying what the download rate is enough to stream (4K, 1080p, 720p or not
  enough for HD). It works without an ADB connection, so it also opens from the screens shown when the TV has not
  let Tuneup in.
- M-Lab (NDT7) as a second speed test service, picked on the screen or offered when Cloudflare fails. M-Lab
  publishes every result, including the IP address, so nothing is sent to it until you accept, and the answer can be
  changed.
- fast.com as the last speed test option, picked on the screen or offered when M-Lab fails: its page opens inside the
  app, limited to fast.com, with no cookies kept, and Back returns. Its result is fast.com's, not measured by Tuneup.

## [1.1.0] - 2026-11-02

### Added

- Settings has a "Check for updates": it reads the latest Tuneup release on GitHub, downloads it, checks it against the
  `.sha256` published with it and hands it to the system installer, which asks you to confirm. Tuneup also looks once
  when it starts, in silence, and says on the Settings card on Home when a newer version is out. It is not installed
  while a change to the TV is running.
- A release can be signed with a fixed key from a `keystore.properties` file that is never committed, so every
  release installs over the previous one.

### Changed

- The bundled debloat lists are refreshed from cleanyourtv at commit `a1e948c` (2026-11-02): 109 new lists, 112
  updated, none removed (416 in all).

### Fixed

- A TV that never shows "Allow USB debugging?" no longer leaves Tuneup on "Connecting to the device…" for good. The
  prompt is a window of its own, so Tuneup knows it is up when it loses the focus; if it keeps the focus for 8 seconds
  before the TV lets it in, it says the TV did not show the prompt and asks for a restart of the TV, which is the only
  thing that clears an ADB stuck on a lost prompt. The connection keeps waiting meanwhile, so a late prompt still works.
- To tell the wait for the prompt apart from the long first read, the connection now starts with a tiny probe; the
  screen says "Loading…" once the TV has let Tuneup in.
- A package the TV refuses no longer stops the cleanup assistant or a batch on the Packages screen: it is skipped, the
  run goes on, and the report shows what the TV said. A run only stops at a change that leaves something for you to
  decide. The report then offers to undo only the ones that failed, to undo everything, and to continue with the
  packages that were not reached (also those left pending by a lost connection). Undo works for disable, uninstall
  and restore batches.
- An uninstall batch no longer counts every package as not clean.
- Force stop now checks afterwards whether the app stayed closed. If Android opened it again right away, or the same
  process is still running, it says so (and suggests disabling the app) instead of reporting it closed. "Force stop
  all" and batches count how many came back.

## [1.0.0] - 2026-10-27

First release.

[Unreleased]: https://github.com/icarloscornejo/TuneupForTV/compare/v1.2.0...HEAD
[1.2.0]: https://github.com/icarloscornejo/TuneupForTV/compare/v1.1.0...v1.2.0
[1.1.0]: https://github.com/icarloscornejo/TuneupForTV/compare/v1.0.0...v1.1.0
[1.0.0]: https://github.com/icarloscornejo/TuneupForTV/releases/tag/v1.0.0
