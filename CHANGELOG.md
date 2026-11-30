# Changelog

All notable changes to MiruRoll will be documented in this file.

## [v18.0.2] - 2026-11-30
### Fixed
- Align `versionName` (`18.0.2`, `versionCode = 3`) with `extensionLib = 18` so legacy `index.min.json` extension repos clear the Update prompt after installing

## [v18.1.0] - 2026-11-29
### Added
- Add Crunchyroll Watchlist filter with batch series poster resolution via `/content/v2/cms/objects`
- Store `series_launch_year` and `maturity_rating` in `SAnime.memo` and append content advisories to series descriptions
- Map Crunchyroll `content_provider` (studio/licensor) to `author` and parse top-level `is_simulcast`
- Sync Crunchyroll playback session token lifecycle for Discord Rich Presence activity

### Fixed
- Save episode playheads under the active audio version GUID

## [v18.0.1] - 2026-11-23
- Initial `extensions-lib:18` release
