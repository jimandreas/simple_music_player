# AGENTS.md

Guidance for coding agents working in **Simple Music Player** (`com.bammellab.musicplayer`), a single-module Android music player built with Kotlin, Jetpack Compose, Material 3, and Google Cast.

## 1. Build, Run, and Test Commands

Use `./gradlew` on macOS/Linux or `.\gradlew.bat` on Windows (JDK 17 required; Gradle configuration cache is enabled).

```bash
# Build APKs / Play Store bundle
./gradlew assembleDebug
./gradlew assembleRelease
./gradlew bundleRelease

# Install and run on a connected device/emulator
./gradlew installDebug

# Unit tests (JVM, JUnit Jupiter via useJUnitPlatform)
./gradlew test
./gradlew testDebugUnitTest --tests "com.bammellab.musicplayer.data.FavoritesStoreCodecTest"

# Verify release AAB R8 minification & embedded proguard.map (requires bundleRelease first)
./gradlew testDebugUnitTest --tests "com.bammellab.musicplayer.release.ReleaseBuildTest"

# Instrumented Compose UI tests (requires connected device/emulator)
./gradlew connectedAndroidTest

# Lint & clean build
./gradlew lint
./gradlew clean assembleDebug
```

**Release signing** (`app/build.gradle.kts`) resolves credentials in priority order:
1. Env vars (CI): `KEYSTORE_FILE`, `KEYSTORE_PASSWORD`, `KEY_ALIAS`, `KEY_PASSWORD`
2. Local file `gradle/signing.properties`: `STORE_FILE`, `STORE_PASSWORD`, `KEY_ALIAS`, `KEY_PASSWORD`

## 2. Directory Layout & Architecture

```text
app/src/
├── main/
│   ├── AndroidManifest.xml          # Permissions, CastOptionsProvider, MainActivity
│   ├── java/com/bammellab/musicplayer/
│   │   ├── MainActivity.kt          # AppCompatActivity host, runtime audio permission
│   │   ├── MusicPlayerApplication.kt# Background CastContext init, Coil ImageLoaderFactory
│   │   ├── viewmodel/               # MusicPlayerViewModel + MusicPlayerUiState (StateFlow)
│   │   ├── data/
│   │   │   ├── repository/          # MediaStoreRepository (tree, search, singles detection)
│   │   │   ├── model/               # AudioFile, FolderNode, MusicFolder, SingleTrackItem, FavoriteItem
│   │   │   ├── AlbumArtFetcher.kt   # Coil fetcher: MediaStore URI -> embedded art -> fallback
│   │   │   └── FavoritesStore.kt    # SharedPreferences store with ASCII sep (30/31) codec
│   │   ├── player/                  # PlayerController, AudioPlayerManager, ShuffleTracker
│   │   ├── cast/                    # CastSessionManager, CastRemotePlayer, CastLoadTracker, AudioStreamServer, CastKeepAliveService, CastOptionsProvider
│   │   └── ui/
│   │       ├── screens/             # MusicPlayerScreen (permissions, browser, search, player, landscape)
│   │       ├── components/          # NowPlayingView, PlayerControls, FolderListView, FileListView, SinglesListView, FavoritesView, CastButton, AboutDialog, AlbumArtImage, MusicLoadingIndicator
│   │       └── theme/               # Material 3 Color, Theme, Type
│   └── res/                         # Strings localized in values (en), de, fr, it, ja, pt
├── test/java/...                    # Plain JVM unit tests (JUnit Jupiter + Truth)
└── androidTest/java/...             # Instrumented Compose UI tests (AndroidJUnit4)
gradle/libs.versions.toml            # Version catalog (AGP 9.2.1, Kotlin 2.3.10, Compose BOM 2026.02.00)
.github/workflows/release.yml        # Tag-triggered (v*) release APK build & GitHub Release
```

### Architecture Summary
- **MVVM + StateFlow**: `MusicPlayerViewModel` is the single source of truth via `MusicPlayerUiState`. It coordinates folder tree browsing (`FolderNode`), playback, shuffle, favorites, debounced subtree-scoped search, and local↔Cast handoff.
- **Player Abstraction**: `PlayerController` has two implementations — `AudioPlayerManager` (local `MediaPlayer`) and `CastRemotePlayer` (Google Cast SDK). `activePlayer` switches dynamically on `castState.isCasting`.
- **Chromecast Streaming**: `AudioStreamServer` (NanoHTTPD on port `0`) serves `content://` audio over local HTTP with a session token.
- **Browsing & Discovery**: `MediaStoreRepository` groups MediaStore audio into a `FolderNode` tree, recovers missing durations via `MediaMetadataRetriever` (capped at 50/scan), sorts folders by artist/album/song when all tracks match `"artist - album - song"`, enables an "All Tracks" flat view when a subtree has ≥ 5 single-track leaf folders, and supports case-/diacritic-insensitive subtree search.
- **Persistence**: Three `SharedPreferences` files — `music_player_prefs` (paths, track index, shuffle flag), `shuffle_tracker` (played indices), and `favorites_store` (`folderPath/displayName` → note). Search state is intentionally ephemeral.

## 3. Conventions & Strict "Do Not" Rules

### Conventions
- **Toolchain**: `minSdk = 24`, `compileSdk = 36`, `targetSdk = 36`, Java 17, `kotlin.code.style=official`, non-transitive `R` classes. Declare dependencies in `gradle/libs.versions.toml`.
- **Testable Pure Logic**: There is no Robolectric or Mockito in this repo. Keep parsing, codecs, and search helpers Android-free (e.g., companion methods on `AudioFile`, `FavoritesStore`, `MediaStoreRepository`) so they run under plain JVM JUnit Jupiter + Google Truth (`assertThat`).
- **UI & Titles**: Display `AudioFile.songTitle` (parsed from `"artist - album - song"`) in player/list UI; keep full `displayName` in Cast metadata (`CastRemotePlayer`). Update all 6 `values*/strings.xml` locales when adding user-facing strings.
- **Activity & Navigation**: `MainActivity` extends `AppCompatActivity` (required by MediaRouter/Cast) with `configChanges="orientation|screenSize"`. Back navigation is handled in Compose via ordered `BackHandler`s (search closes before folder navigation).
- **Scrolling & Styling**: Auto-scroll track lists with `animateScrollToItem` only within 2 positions of the viewport; use instant `scrollToItem` for larger jumps (e.g., shuffle). Active shuffle/favorite star tint is `Color(0xFFFFD600)`.

### Do Not
- **Do not** write JVM unit tests in `app/src/test` with JUnit 4 (`org.junit.Test`) — `useJUnitPlatform()` runs JUnit Jupiter (`org.junit.jupiter.api.Test`) only. Reserve JUnit 4 for `app/src/androidTest`.
- **Do not** key persisted favorites or tracks by MediaStore content URI or `_ID` (unstable across rescans); always use `FavoritesStore.keyFor(folderPath, displayName)`.
- **Do not** construct Cast media URLs before `AudioStreamServer.ensureStarted()`, and **do not** start Cast playback without releasing `AudioPlayerManager` first. On Cast disconnect, prepare local playback **paused** (never auto-play through the phone speaker).
- **Do not** overlay clickable buttons (like the favorite star `IconButton`) on top of the compact/landscape `NowPlayingView` title in a `Box`; keep them in a `Row` so 48dp touch targets do not intercept `TrackDetailsDialog` taps.
- **Do not** commit signing credentials or local configs (`gradle/signing.properties`, `*.keystore`, `*.jks`, `local.properties`).
- **Do not** disable R8 minification/resource shrinking on `release` builds or break `ReleaseBuildTest` (`proguard.map` must remain embedded in the AAB).
