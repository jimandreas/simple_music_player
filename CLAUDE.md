# CLAUDE.md

This file provides guidance to Claude Code (claude.ai/code) when working with code in this repository.

## Build Commands

```bash
# Build debug APK
./gradlew assembleDebug

# Build release APK
./gradlew assembleRelease

# Build release AAB (for Play Store)
./gradlew bundleRelease

# Run unit tests (JUnit 5 via Jupiter)
./gradlew test

# Run specific unit test class
./gradlew testDebugUnitTest --tests "com.bammellab.musicplayer.release.ReleaseBuildTest"

# Run instrumented tests (requires connected device/emulator)
./gradlew connectedAndroidTest

# Lint
./gradlew lint

# Clean and rebuild
./gradlew clean assembleDebug
```

## Release Signing

Release builds read signing config from two sources (in priority order):
1. Environment variables: `KEYSTORE_FILE`, `KEYSTORE_PASSWORD`, `KEY_ALIAS`, `KEY_PASSWORD` (used in CI)
2. `gradle/signing.properties` with keys `STORE_FILE`, `STORE_PASSWORD`, `KEY_ALIAS`, `KEY_PASSWORD` (used locally)

## Architecture Overview

This is an Android music player app using Jetpack Compose and MVVM architecture with Chromecast support.

### Key Layers

- **ViewModel** (`MusicPlayerViewModel`): Central business logic hub. Manages UI state via `MusicPlayerUiState` data class and `StateFlow`. Handles hierarchical folder browsing, track playback, shuffle logic, volume control, and player switching between local and cast playback.

- **Data Layer** (`data/`):
  - `MediaStoreRepository`: Queries MediaStore for all audio files, groups by folder path, and builds a `FolderNode` tree. Also provides `findNodeAtPath`, `getChildrenAtPath`, `getParentPath`, `collectLeafTracksIfSinglesThresholdMet`, and `searchTracks` helpers. Rows where MediaStore reports `DURATION ≤ 0` (scanner couldn't parse the file, e.g. VBR MP3s without a Xing header) get their duration recovered via `MediaMetadataRetriever`, capped at 50 recoveries per scan so a badly-scanned library can't stall loading. `getFilesForFolder` sorts tracks by filename by default, but when every file in the folder parses as "artist - album - song" (see `AudioFile.isArtistAlbumSongFormat`), it sorts by artist then album then song instead, since raw filename order in that case is usually just scan/import order.
  - `AudioFile`: Data class with uri, displayName, mimeType, duration, albumId, albumArtUri, artist, album, folderPath. Has computed `isPlayable` (returns false for WMA, ASF, M4P) and `formattedDuration`. Also parses "artist - album - song" filenames via pure companion functions (`parseSongTitle`, `parseArtist`, `parseAlbum`, `stripExtension`, `hasArtistAlbumSongFormat` — kept Android-free for JVM unit testing) exposed as cached instance properties `songTitle`, `displayArtist`, `displayAlbum`, `isArtistAlbumSongFormat`; parsing splits on `" - "` with limit 3 (extra " - " stays in the song title) and falls back to the extension-stripped name / MediaStore tags (`"<unknown>"` treated as absent).
  - `MusicFolder`: Flat folder model used alongside the tree for quick lookup.
  - `FolderNode`: Tree node for hierarchical browsing — has `path`, `name` (human-friendly), `directTrackCount`, `totalTrackCount`, `albumArtUri`, `children`. `hasDirectMusic` and `hasChildren` drive navigation decisions.
  - `SingleTrackItem`: Pairs an `AudioFile` with its `FolderNode`; used for the All Tracks flat view.
  - `AlbumArtFetcher`: Custom Coil fetcher for album art (MediaStore URIs and embedded art).

- **Player Abstraction** (`PlayerController` interface): Defines common playback operations (play, pause, resume, stop, seek, setVolume, updateCurrentPosition). Two implementations:
  - `AudioPlayerManager`: Local MediaPlayer wrapper. Besides the interface `play(uri)`, has `play(uri, startPositionMs, autoPlay, fallbackDurationMs)`: `startPositionMs` seeks before starting, `autoPlay = false` prepares in PAUSED (used for cast→local handback), and `fallbackDurationMs` (MediaStore duration) is used when `MediaPlayer.getDuration()` reports ≤ 0 (VBR MP3s without a Xing header). `stop()` tolerates being called while `prepareAsync()` is still in flight.
  - `CastRemotePlayer`: Chromecast playback via Google Cast SDK. `playAudioFile(file, startPositionMs, autoPlay)` supports mid-track loads for local→cast handoff; the load request carries `setCurrentTime`/`setAutoplay` and, when known, `setStreamDuration` from MediaStore so the receiver gets a working progress bar for files it can't parse a duration from. Load results are checked via `setResultCallback` (failure → `PlaybackState.ERROR`), and `IDLE_REASON_ERROR` maps to ERROR rather than IDLE.

- **Shuffle** (`ShuffleTracker`): Persists shuffle state in SharedPreferences. Tracks which indices have been played (as a comma-separated set) so all tracks play once before repeating. `initialize()` resets if the folder changes.

- **Cast System** (`cast/`): Components for Chromecast support:
  - `CastSessionManager`: Manages Cast sessions and device discovery; exposes `castState: StateFlow<CastUiState>`.
  - `CastRemotePlayer`: Implements `PlayerController` for remote playback.
  - `AudioStreamServer`: NanoHTTPD server that bridges content:// URIs to HTTP endpoints for Cast devices. Uses a session token for basic access control. Port is auto-assigned (0). `ensureStarted()` starts it on demand — `CastRemotePlayer.load` calls it before registering a file, because the ViewModel's cast-state observer starts the server asynchronously and a URL built before startup would carry an invalid port.
  - **Playback handoff** (`MusicPlayerViewModel.startCastStateObserver`): tracks `isCasting` edges. On connect, `transferPlaybackToCast()` releases the local player and reloads the current track on the Cast device at the captured position (preserving playing/paused) — without this the app *says* it's casting while audio keeps playing locally, and both players can end up sounding at once. On disconnect, `transferPlaybackToLocal()` prepares the track locally **paused** at the last cast position (no surprise audio from the phone speaker). `playTrack()` also releases the local player before any cast load as a belt-and-braces guard.

- **UI** (`ui/`): Jetpack Compose components that observe ViewModel state. `MusicPlayerScreen` is the main composable with four modes:
  - Permission request UI (first launch)
  - Loading indicator
  - Folder browser (`FolderBrowserContent` / `FolderListView`) — tree-based navigation; shows "All Tracks" / "Folders" toggle chips when a singles-heavy subtree is detected
  - Track list with `NowPlayingView`, `PlayerControls`, and `CastButton`
  - Supports landscape layouts (`LandscapeLayout`) with side-by-side file list and player panel; tablet detection via smallest-width ≥ 600dp.
  - `SinglesListView`: flat list composable showing artist + track name + duration for the All Tracks view; also reused to render song search results.
  - System back button is intercepted via `BackHandler` — navigates up the folder tree or back to the folder browser; exits the app only when at the tree root. A second `BackHandler` closes song search first when active.

### Hierarchical Folder Navigation

The folder browser operates on a `FolderNode` tree rather than a flat list:
- `folderTree`: root `FolderNode` built from all audio file paths.
- `currentBrowsePath`: the path currently being browsed.
- `currentFolderChildren`: the children of the current node, shown in the list.
- `currentBrowseDisplayPath`: computed human-friendly path string (e.g., "Internal Storage > Jim > Music") using friendly names from the tree.
- Navigation: `navigateToFolder(path)` goes deeper; `navigateUp()` goes to parent; `handleBackNavigation()` either goes up in the tree or exits to folder browser from track list. The Android system back button is wired to the same logic via `BackHandler`.
- Folder names are humanized: `"emulated"` → `"Internal Storage"`, numeric user IDs → username via `UserManager` (API 31+) or `"Primary User"`, SD card volume IDs (hex-hex pattern) → `"SD Card"`.
- If a `FolderNode` has direct music but no children, tapping it immediately starts playback. If it has children, it navigates into it.

### All Tracks Flat View

For libraries with many single-track leaf directories (e.g. iTunes singles collections):
- On each navigation, `collectLeafTracksIfSinglesThresholdMet` scans the subtree. If ≥ `SINGLES_THRESHOLD` (5) leaf folders contain exactly one track, the method returns **all** tracks from **all** leaf folders (albums and singles alike), sorted by artist then title.
- This list is stored in `singlesCollection` on `MusicPlayerUiState`.
- When non-empty, `FolderBrowserContent` shows "All Tracks (N)" and "Folders" filter chips. Default is Folders; the user opts into All Tracks.
- Tapping a track in the All Tracks view calls `playAllSinglesFrom()`, which loads the entire flat list as the active playlist and starts playback at the selected index. Normal shuffle/prev/next applies across the full list.

### Song Search

Search is scoped to the folder subtree currently being browsed (`currentBrowsePath`), not the whole library:
- A search icon in the `TopAppBar` (`MusicPlayerScreen`) swaps the title into a text field and opens the keyboard. A second `BackHandler`, registered after the folder-navigation one, closes search first on system back while it's active.
- `MediaStoreRepository.searchTracks(node, allFiles, query)` walks every node in the given subtree (not just leaves, unlike `collectLeafTracksIfSinglesThresholdMet`) and matches each track's `displayName`, `artist`, and `album` case- and accent-insensitively via the pure `matchesSearchQuery` helper ("Ragus" matches "Ragús"; diacritics are folded with `Normalizer` NFD + combining-mark stripping in `foldDiacritics`). Results are returned as `List<SingleTrackItem>` so they reuse `SinglesListView` for rendering and `playAllSinglesFrom` for playback.
- `MusicPlayerViewModel.updateSearchQuery()` debounces input (~300ms) and resolves the scope node from `currentBrowsePath` — not `selectedFolderPath`. Because tapping into a leaf folder with direct music jumps straight to playback without updating `currentBrowsePath`, search from a leaf's track list still covers the parent subtree the user was browsing, not just that one leaf.
- Search state (`isSearchActive`, `searchQuery`, `searchResults`) is ephemeral — not persisted to SharedPreferences — and playback already in progress continues uninterrupted while searching.

### Favorites

Tracks can be favorited via a star toggle on the Now Playing card (top-right; hollow `StarBorder` / filled yellow `Star`, same `Color(0xFFFFD600)` as the shuffle icon). Each favorite can carry a single-line free-text note:
- `FavoritesStore` (`data/`): SharedPreferences-backed store (`favorites_store` prefs file), modeled on `ShuffleTracker`. Holds favoriteKey → note (`""` = no note). Favorites are keyed by `folderPath + "/" + displayName` — **not** the MediaStore content URI, because `_ID` values are not stable across rescans. Serialization uses ASCII record/unit separators (chars 30/31) with pure companion functions (`keyFor`, `splitKey`, `sanitizeNote`, `encode`, `decode`) kept Android-free for JVM unit testing (`FavoritesStoreCodecTest`). `sanitizeNote` strips separators and line breaks, so no escaping is needed.
- `MusicPlayerUiState.favorites: Map<String, String>` mirrors the store; `isFavorite(track)` checks the current track. ViewModel functions: `toggleFavorite`, `removeFavorite`, `setFavoriteNote`, `resolveFavorites`, `playFavorites`.
- `resolveFavorites()` maps stored keys back to `FavoriteItem(key, note, SingleTrackItem)` via `allFilesMap` + `findNodeAtPath`. Favorites whose files are missing (e.g. removed SD card) are skipped in display but retained in the store so they reappear after a rescan.
- The About ("i") dialog has a "Favorites…" menu entry (localized `favorites_title`/`favorites_subtitle`) opening `FavoritesDialog` (`ui/components/FavoritesView.kt`): rows show art/title/artist plus the note in italics when present. **Tapping a row opens the single-line note editor** (`AlertDialog`, pre-filled); a `PlayArrow` icon plays the whole favorites list via `playFavorites` → `playAllSinglesFrom(..., playlistLabel = "Favorites")` (the optional label overrides the header text); the filled yellow star on a row unfavorites (deleting the note).
- The whole Now Playing card is a clickable `Surface` that opens `TrackDetailsDialog` (interactive children — slider, star — consume their own touches). In the compact (landscape) layout the star must stay a real `Row` element, not a `Box` overlay — an overlaid `IconButton`'s 48dp minimum touch target sits on top of the title and swallows the taps that open details.

### Data Flow

1. App requests `READ_MEDIA_AUDIO` (API 33+) or `READ_EXTERNAL_STORAGE` (older).
2. On permission grant → `loadMediaStoreAudio()` queries MediaStore, builds flat folder list + `FolderNode` tree.
3. User browses tree → taps leaf folder → `selectFolderForPlayback()` loads tracks.
4. User taps track → `playTrack()` → routes to `activePlayer` (local or cast) → state updates flow to UI.
5. Track completion triggers `onCompletionCallback` → `playNext()` respects shuffle state via `ShuffleTracker`.
6. For Chromecast: `AudioStreamServer` registers the file and returns an HTTP URL; Cast device fetches audio over the local network.

### State Management

- `MusicPlayerUiState` contains:
  - `allFolders`, `folderTree`, `currentBrowsePath`, `currentFolderChildren`, `currentBrowseDisplayPath`
  - `audioFiles`: tracks in selected folder; `currentTrackIndex`, `currentTrack`
  - `shuffleEnabled`, `volume`, `selectedFolderPath`, `selectedFolderName`
  - `showFolderBrowser`: folder browser vs track list
  - `hasPermission`, `isLoading`, `isRefreshing` (pull-to-refresh), `errorMessage`
  - `canNavigateUp`: true when not at tree root
  - `singlesCollection`: non-empty `List<SingleTrackItem>` when the current subtree has ≥ 5 single-track leaf folders; populated on every navigation
  - `isSearchActive`, `searchQuery`, `searchResults`: ephemeral song-search state, scoped to the current browse subtree (see "Song Search" above); not persisted
  - `favorites`: favoriteKey → note map mirroring `FavoritesStore` (see "Favorites" above)
- `CastUiState`: casting status, device name, connection state.
- `PlaybackState` enum: IDLE, PLAYING, PAUSED, STOPPED, ERROR.
- `activePlayer` property dynamically returns local or cast player based on `castState.isCasting`.
- Position updates run on a coroutine job every 500ms during playback.
- Persistence via three SharedPreferences files: `music_player_prefs` (folder path, browse path, track index, shuffle state), `shuffle_tracker` (played indices set), and `favorites_store` (favorite keys + notes).
- Shuffle icon tint: `Color(0xFFFFD600)` (bright yellow) when enabled, `Color(0xFF616161)` (dark grey) when disabled.
- Track list auto-scroll: uses `animateScrollToItem` only when the target is within 2 positions of the current viewport; uses instant `scrollToItem` for large jumps (shuffle) to avoid multi-pass layout jank.

### Track Titles and the Now Playing Details Dialog

Track titles shown in the UI use `AudioFile.songTitle` (song part parsed from "artist - album - song" filenames) rather than the raw filename:
- `NowPlayingView` (both portrait and compact layouts), `FileListView` rows, and `SinglesListView` rows all show `songTitle`; `SinglesListView` shows `displayArtist` (folder name fallback) on its artist line.
- Tapping the Now Playing title opens `TrackDetailsDialog` (private to `NowPlayingView.kt`): album art + song/artist/album lines, dismissed by tapping anywhere or automatically after 10s. Dialog state is keyed on the track URI so it closes when the track changes. Artist/album lines are omitted when unknown.
- Chromecast metadata (`CastRemotePlayer`) intentionally still sends the full `displayName` as the title.

### Album Art

Album art loading uses a priority chain:
1. MediaStore album art URI (`content://media/external/audio/albumart/<albumId>`)
2. Embedded art extracted via MediaMetadataRetriever
3. Fallback icon

`AlbumArtImage` composable handles this with `albumArtUri` and `uri` parameters.

## Tech Stack

- Kotlin 2.3, Compose BOM 2026.01, Material 3
- Target SDK 36, Min SDK 24
- Unit tests use **JUnit 5 (Jupiter)** via `useJUnitPlatform()` — not JUnit 4
- MediaStore API for audio file discovery and album art
- Android MediaPlayer for local audio playback
- Google Cast SDK + NanoHTTPD for Chromecast streaming
- Coil for album art loading with custom `AlbumArtFetcher`
