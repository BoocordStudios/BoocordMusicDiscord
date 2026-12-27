# Changelog

All notable changes to this project are documented here. The project follows [Semantic Versioning](https://semver.org/).

## [Unreleased]

## [5.1.1] - 2026-12-27

### Changed

- Updated the Discord client to JDA 6.7.0 and the DAVE voice libraries to 0.2.0.
- Updated MySQL Connector/J, JSON and media processing dependencies, and the build and test tools.

### Fixed

- Aligned the SLF4J API and logging provider at 2.0.20 to resolve a build conflict during dependency updates.

## [5.1.0] - 2026-12-25

### Added

- Measure process, cgroup and Java thread CPU, garbage collection and Discord activity with `diag` in the server console. Use `diag status` to inspect voice connections, players and startup restoration.

### Changed

- Subscribe only to guild and voice state events and keep the voice cache needed for playback. Set the bot's activity at login instead of sending it every five minutes.
- Initialize Lavaplayer on the first playback request or session restore. Keep one database connection ready when idle and allow up to ten under load.

## [5.0.3] - 2026-12-25

### Fixed

- Reject late playlist replacements that would erase newer requests. Cancel pending automatic repeats when favorites take over.
- Reset pause when the queue becomes idle and exclude failed streams from automatic shuffle refills for the session.
- Follow permitted voice channel moves, stop on disconnect, and count listening time up to the track end even when Discord replies are delayed.
- Recover valid tracks surrounding malformed entries in saved queues and remember which tracks were queued automatically.
- Cancel pending song searches on stop, preserve later requests across delayed Discord acknowledgements and reject stale voice-channel selections.
- Queue overlapping shuffle requests ahead of catalog tracks and prevent empty streams from looping.
- Keep voice joins and leaves synchronized with pause and stop when counting listening time.
- Keep queued requests in order while a track loads. Stop and skip invalidate outstanding loads, and track-end callbacks no longer block on playback commands.
- Skip broken tracks instead of retrying them indefinitely in repeat mode.
- Preserve loading tracks across restarts, restore paused playback silently and isolate invalid saved sessions by server.
- Keep lyrics lookups from changing the current track. Shuffle favorites once without switching to the full catalog.
- Make repeated `/pause` and `/resume` commands keep the requested state.

## [5.0.2] - 2026-12-21

### Fixed

- Skip saved sessions when the bot lacks voice permissions so startup can continue for other servers.
- Explain missing Connect or Speak permissions before queuing music.
- Avoid a shutdown error in the unused Twitch client by registering only the HTTP source for Boocord streams.

### Changed

- Use English for application logs and internal errors while keeping Discord replies in German and English.

## [5.0.1] - 2026-11-09

### Changed

- Increased the playlist request limit to 10,000 songs for playlist browsing, search, `/play` matching, and shuffle while keeping favorites restricted to 1,000 distinct song IDs per command

## [5.0.0] - 2026-09-01

### Added

- Native Java 17 application built with JDA and Lavaplayer
- Discord Components V2 layouts for all commands and playback controls
- Discord DAVE voice-encryption support
- German and English user interfaces
- Track loop, queue repeat, volume controls, favorites, lyrics, pagination, and listening statistics
- Playback-session persistence and restoration
- API caching, request retries, timeouts, and safer user-facing string handling
- Automated tests, static analysis, dependency checks, license inventory, and GitHub Actions CI

### Changed

- Replaced the Node.js runtime and Discord.js implementation
- Moved configuration to a root `.env` file and expanded the available player/API settings
- Replaced FFmpeg subprocess playback with in-process Lavaplayer playback
- Updated the database schema while retaining compatible existing data

### Security

- Updated direct dependencies and constrained vulnerable transitive dependencies to patched versions
- Added private vulnerability-reporting guidance and automated dependency updates

[Unreleased]: https://github.com/BoocordStudios/BoocordMusicDiscord/compare/v5.1.1...HEAD
[5.1.1]: https://github.com/BoocordStudios/BoocordMusicDiscord/releases/tag/v5.1.1
[5.1.0]: https://github.com/BoocordStudios/BoocordMusicDiscord/releases/tag/v5.1.0
[5.0.3]: https://github.com/BoocordStudios/BoocordMusicDiscord/releases/tag/v5.0.3
[5.0.2]: https://github.com/BoocordStudios/BoocordMusicDiscord/releases/tag/v5.0.2
[5.0.1]: https://github.com/BoocordStudios/BoocordMusicDiscord/releases/tag/v5.0.1
[5.0.0]: https://github.com/BoocordStudios/BoocordMusicDiscord/releases/tag/v5.0.0
