package com.bammellab.musicplayer.viewmodel

import android.app.Application
import android.content.Context
import android.media.AudioManager
import android.util.Log
import com.bammellab.musicplayer.cast.AudioStreamServer
import com.bammellab.musicplayer.cast.CastKeepAliveService
import com.bammellab.musicplayer.cast.CastRemotePlayer
import com.bammellab.musicplayer.cast.CastSessionManager
import com.bammellab.musicplayer.cast.CastUiState
import com.bammellab.musicplayer.data.FavoritesStore
import com.bammellab.musicplayer.data.model.AudioFile
import com.bammellab.musicplayer.data.model.FavoriteItem
import com.bammellab.musicplayer.data.model.FolderNode
import com.bammellab.musicplayer.data.model.MusicFolder
import com.bammellab.musicplayer.data.model.SingleTrackItem
import com.bammellab.musicplayer.data.repository.MediaStoreRepository
import com.bammellab.musicplayer.player.AudioPlayerManager
import com.bammellab.musicplayer.player.PlaybackState
import com.bammellab.musicplayer.player.PlayerController
import com.bammellab.musicplayer.player.ShuffleTracker
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

data class MusicPlayerUiState(
    val audioFiles: List<AudioFile> = emptyList(),
    val currentTrackIndex: Int = -1,
    val shuffleEnabled: Boolean = false,
    val volume: Float = 0.5f,
    val selectedFolderPath: String? = null,
    val selectedFolderName: String = "No folder selected",
    val isLoading: Boolean = false,
    val isRefreshing: Boolean = false,
    val errorMessage: String? = null,
    val allFolders: List<MusicFolder> = emptyList(),
    val showFolderBrowser: Boolean = true,
    val hasPermission: Boolean = false,
    // Hierarchical folder navigation
    val folderTree: FolderNode? = null,
    val currentBrowsePath: String? = null,
    val currentFolderChildren: List<FolderNode> = emptyList(),
    // Singles collection: non-empty when current subtree has >= SINGLES_THRESHOLD single-track leaf folders
    val singlesCollection: List<SingleTrackItem> = emptyList(),
    // Search: scoped to the current browse subtree, ephemeral (not persisted)
    val isSearchActive: Boolean = false,
    val searchQuery: String = "",
    val searchResults: List<SingleTrackItem> = emptyList(),
    // Favorites: favoriteKey (folderPath/displayName) -> note ("" = no note)
    val favorites: Map<String, String> = emptyMap(),
    // False when casting to a device that doesn't support volume control
    val volumeControlEnabled: Boolean = true
) {
    fun isFavorite(track: AudioFile?): Boolean =
        track != null && favorites.containsKey(FavoritesStore.keyFor(track.folderPath, track.displayName))

    val currentTrack: AudioFile?
        get() = if (currentTrackIndex in audioFiles.indices) audioFiles[currentTrackIndex] else null

    val hasFiles: Boolean
        get() = audioFiles.isNotEmpty()

    val canNavigateUp: Boolean
        get() = currentBrowsePath != null && folderTree != null && currentBrowsePath != folderTree.path

    /**
     * Human-friendly display path for the current browse location.
     * Uses the friendly names from FolderNode (e.g., "Internal Storage > Jim > Music")
     * instead of raw path segments (e.g., "emulated/0/Music").
     */
    val currentBrowseDisplayPath: String
        get() {
            if (currentBrowsePath == null) return "Music"
            val tree = folderTree ?: return java.io.File(currentBrowsePath).name

            // If at the root, just return its name
            if (currentBrowsePath == tree.path) return tree.name

            // Build display path by collecting friendly names from root to current
            val rootPath = tree.path
            if (!currentBrowsePath.startsWith(rootPath)) {
                return java.io.File(currentBrowsePath).name
            }

            val relativePath = currentBrowsePath.removePrefix(rootPath).trimStart(java.io.File.separatorChar)
            val segments = relativePath.split(java.io.File.separator)

            // Traverse the tree to get friendly names for each segment
            val friendlyNames = mutableListOf<String>()
            var currentNode: FolderNode? = tree

            for (segment in segments) {
                val targetPath = (currentNode?.path ?: "") + java.io.File.separator + segment
                val childNode = currentNode?.children?.find { it.path == targetPath }
                if (childNode != null) {
                    friendlyNames.add(childNode.name)
                    currentNode = childNode
                } else {
                    // Node not found in tree, use raw segment name
                    friendlyNames.add(segment)
                }
            }

            return friendlyNames.joinToString(" > ")
        }
}

class MusicPlayerViewModel(application: Application) : AndroidViewModel(application) {

    private val audioManager = application.getSystemService(Context.AUDIO_SERVICE) as AudioManager

    // Local player
    private val localPlayer = AudioPlayerManager(application)

    // Cast components
    val castSessionManager = CastSessionManager(application)
    private val audioStreamServer = AudioStreamServer(application)
    private val castPlayer = CastRemotePlayer(castSessionManager, audioStreamServer)

    // Cast state for UI
    val castState: StateFlow<CastUiState> = castSessionManager.castState

    // MediaStore repository
    private val mediaStoreRepository = MediaStoreRepository(application)
    private var allFilesMap: Map<String, List<AudioFile>> = emptyMap()

    private val shuffleTracker = ShuffleTracker(application)
    private val favoritesStore = FavoritesStore(application)
    private val prefs = application.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    private val _uiState = MutableStateFlow(MusicPlayerUiState())
    val uiState: StateFlow<MusicPlayerUiState> = _uiState.asStateFlow()

    // Active player switches between local and cast
    private val activePlayer: PlayerController
        get() = if (castState.value.isCasting) castPlayer else localPlayer

    // Playback state from active player
    private val _playbackState = MutableStateFlow(PlaybackState.IDLE)
    val playbackState: StateFlow<PlaybackState> = _playbackState.asStateFlow()

    private val _currentPosition = MutableStateFlow(0)
    val currentPosition: StateFlow<Int> = _currentPosition.asStateFlow()

    private val _duration = MutableStateFlow(0)
    val duration: StateFlow<Int> = _duration.asStateFlow()

    private var positionUpdateJob: Job? = null
    private var castStateObserverJob: Job? = null
    private var searchJob: Job? = null
    private var consecutiveCastErrors: Int = 0

    init {
        // Set completion and error listeners for players
        localPlayer.setOnCompletionListener { playNext(reason = "local_completion") }
        castPlayer.setOnCompletionListener { playNext(reason = "cast_completion") }
        castPlayer.setOnErrorListener { reason -> handleCastError(reason) }
        castPlayer.setOnPlaybackConfirmedListener {
            if (consecutiveCastErrors > 0) {
                Log.i(TAG, "Cast playback confirmed; resetting consecutiveCastErrors from $consecutiveCastErrors to 0")
                consecutiveCastErrors = 0
            }
        }

        // Sync displayed volume with actual system music volume
        _uiState.value = _uiState.value.copy(
            volume = getSystemVolume(),
            favorites = favoritesStore.all()
        )

        // Observe cast state changes
        startCastStateObserver()
    }

    private fun getSystemVolume(): Float {
        val current = audioManager.getStreamVolume(AudioManager.STREAM_MUSIC).toFloat()
        val max = audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC).toFloat()
        return if (max > 0f) current / max else 0.5f
    }

    private fun startCastStateObserver() {
        castStateObserverJob = viewModelScope.launch {
            // Deliberately starts false even if a session already exists, so the
            // first emission of an already-active session still starts the server.
            var wasCasting = false
            var wasSuspended = false
            castState.collect { state ->
                _uiState.value = _uiState.value.copy(
                    volumeControlEnabled = !state.isCasting || state.isVolumeControlSupported
                )
                if (state.isCasting && !wasCasting) {
                    Log.i(TAG, "Cast connected: device=${state.castDeviceName} shuffleEnabled=${_uiState.value.shuffleEnabled}")
                    consecutiveCastErrors = 0
                    startStreamServer()
                    CastKeepAliveService.startOrUpdate(
                        getApplication(),
                        state.castDeviceName,
                        _uiState.value.currentTrack?.songTitle
                    )
                    castPlayer.getSessionVolume()?.let { castVol ->
                        _uiState.value = _uiState.value.copy(volume = castVol)
                    }
                    transferPlaybackToCast()
                } else if (state.isCasting && wasSuspended && !state.isSuspended) {
                    Log.i(TAG, "Cast session resumed from suspension: device=${state.castDeviceName}")
                    startStreamServer()
                    CastKeepAliveService.startOrUpdate(
                        getApplication(),
                        state.castDeviceName,
                        _uiState.value.currentTrack?.songTitle
                    )
                    castPlayer.keepAlive()
                } else if (!state.isCasting && wasCasting) {
                    Log.i(TAG, "Cast disconnected")
                    consecutiveCastErrors = 0
                    transferPlaybackToLocal()
                    CastKeepAliveService.stop(getApplication())
                    stopStreamServer()
                    _uiState.value = _uiState.value.copy(volume = getSystemVolume())
                }
                wasCasting = state.isCasting
                wasSuspended = state.isSuspended
            }
        }
    }

    /**
     * Move in-progress local playback onto a newly connected Cast device.
     * Without this, connecting only flips [activePlayer]: the local MediaPlayer
     * keeps playing out of the phone while the Cast device stays silent — and a
     * subsequent play tap would start the cast on top of the still-running local
     * player.
     */
    private fun transferPlaybackToCast() {
        val track = _uiState.value.currentTrack ?: return
        val localState = localPlayer.playbackState.value
        if (localState != PlaybackState.PLAYING && localState != PlaybackState.PAUSED) return

        val positionMs = localPlayer.currentPosition.value
        Log.i(
            TAG,
            "transferPlaybackToCast: track=${track.displayName} localState=$localState pos=${positionMs}ms"
        )
        localPlayer.release()
        castPlayer.playAudioFile(
            track,
            startPositionMs = positionMs.toLong(),
            autoPlay = localState == PlaybackState.PLAYING
        )
        CastKeepAliveService.startOrUpdate(
            getApplication(),
            castState.value.castDeviceName,
            track.songTitle
        )
        if (localState == PlaybackState.PLAYING) {
            startPositionUpdates()
        } else {
            stopPositionUpdates()
            _playbackState.value = PlaybackState.PAUSED
            _currentPosition.value = positionMs
        }
    }

    /**
     * Bring playback back to the phone when the Cast session ends. The track is
     * prepared locally *paused* at the last cast position (rather than auto-playing)
     * so the phone speaker doesn't unexpectedly start blaring; play resumes from
     * that position on the next play tap.
     */
    private fun transferPlaybackToLocal() {
        val castPlaybackState = castPlayer.playbackState.value
        val positionMs = castPlayer.currentPosition.value
        Log.i(
            TAG,
            "transferPlaybackToLocal: castState=$castPlaybackState pos=${positionMs}ms " +
                "track=${_uiState.value.currentTrack?.displayName}"
        )
        castPlayer.release()
        stopPositionUpdates()

        val track = _uiState.value.currentTrack
        if (track != null &&
            (castPlaybackState == PlaybackState.PLAYING || castPlaybackState == PlaybackState.PAUSED)
        ) {
            localPlayer.play(
                track.uri,
                startPositionMs = positionMs,
                autoPlay = false,
                fallbackDurationMs = track.duration.toInt()
            )
            _playbackState.value = PlaybackState.PAUSED
            _currentPosition.value = positionMs
        } else {
            _playbackState.value = PlaybackState.IDLE
            _currentPosition.value = 0
            _duration.value = 0
        }
    }

    private fun startStreamServer() {
        audioStreamServer.ensureStarted()
    }

    private fun stopStreamServer() {
        try {
            audioStreamServer.stop()
            audioStreamServer.clearRegisteredFiles()
        } catch (e: Exception) {
            // Ignore
        }
    }

    fun onPermissionResult(granted: Boolean) {
        _uiState.value = _uiState.value.copy(hasPermission = granted)
        if (granted) {
            loadMediaStoreAudio()
        }
    }

    fun loadMediaStoreAudio() {
        viewModelScope.launch {
            _uiState.value = _uiState.value.copy(
                isLoading = true,
                errorMessage = null
            )

            try {
                val result = withContext(Dispatchers.IO) {
                    mediaStoreRepository.queryAudioFiles()
                }

                allFilesMap = result.allFiles

                val savedFolderPath = getSavedFolderPath()
                val savedBrowsePath = getSavedBrowsePath()
                val savedShuffleState = getSavedShuffleState()
                Log.i(TAG, "Loaded MediaStore: folders=${result.folders.size}, savedShuffle=$savedShuffleState, savedFolder=$savedFolderPath")

                // Check if saved folder still exists (for playback)
                val shouldRestoreFolder = savedFolderPath != null &&
                        result.folders.any { it.path == savedFolderPath }

                // Initialize tree navigation at root or saved browse path
                val folderTree = result.folderTree
                val initialBrowsePath = when {
                    savedBrowsePath != null && folderTree != null &&
                            mediaStoreRepository.findNodeAtPath(folderTree, savedBrowsePath) != null -> savedBrowsePath
                    folderTree != null -> folderTree.path
                    else -> null
                }
                val initialChildren = if (folderTree != null && initialBrowsePath != null) {
                    mediaStoreRepository.getChildrenAtPath(folderTree, initialBrowsePath)
                } else {
                    emptyList()
                }
                val initialSingles = computeSingles(folderTree, initialBrowsePath)

                _uiState.value = _uiState.value.copy(
                    allFolders = result.folders,
                    folderTree = folderTree,
                    currentBrowsePath = initialBrowsePath,
                    currentFolderChildren = initialChildren,
                    singlesCollection = initialSingles,
                    isLoading = false,
                    hasPermission = true,
                    showFolderBrowser = !shouldRestoreFolder,
                    shuffleEnabled = savedShuffleState
                )

                // Restore saved folder if it exists
                if (shouldRestoreFolder) {
                    val folder = result.folders.first { it.path == savedFolderPath }
                    selectFolder(folder, restoreState = true)
                }

            } catch (e: Exception) {
                _uiState.value = _uiState.value.copy(
                    isLoading = false,
                    errorMessage = "Failed to load music: ${e.message}"
                )
            }
        }
    }

    fun selectFolder(folder: MusicFolder, restoreState: Boolean = false) {
        viewModelScope.launch {
            // Stop current playback when changing folders
            stopPositionUpdates()
            activePlayer.stop()
            _playbackState.value = PlaybackState.IDLE
            _currentPosition.value = 0
            _duration.value = 0

            val files = mediaStoreRepository.getFilesForFolder(folder.path, allFilesMap)

            // Restore saved state if requested, otherwise select first track
            val savedTrackIndex = if (restoreState) getSavedTrackIndex() else -1
            val trackIndex = when {
                savedTrackIndex in files.indices -> savedTrackIndex
                files.isNotEmpty() -> 0
                else -> -1
            }

            _uiState.value = _uiState.value.copy(
                audioFiles = files,
                selectedFolderPath = folder.path,
                selectedFolderName = folder.displayName,
                currentTrackIndex = trackIndex,
                showFolderBrowser = false
            )

            // Save selected folder
            saveFolderPath(folder.path)

            // Initialize shuffle tracker for folder
            shuffleTracker.initialize(folder.path, files.size)
        }
    }

    fun showFolderBrowser() {
        // Stop playback when going back to folder browser
        stopPositionUpdates()
        activePlayer.stop()
        _playbackState.value = PlaybackState.IDLE
        _currentPosition.value = 0
        _duration.value = 0

        _uiState.value = _uiState.value.copy(
            showFolderBrowser = true,
            audioFiles = emptyList(),
            currentTrackIndex = -1
        )
    }

    /**
     * Navigate into a subfolder in the tree.
     */
    fun navigateToFolder(path: String) {
        val folderTree = _uiState.value.folderTree ?: return
        val node = mediaStoreRepository.findNodeAtPath(folderTree, path) ?: return

        // If the folder has direct music but no children, select it for playback
        if (node.hasDirectMusic && !node.hasChildren) {
            selectFolderForPlayback(node)
            return
        }

        // Navigate into the folder
        val children = mediaStoreRepository.getChildrenAtPath(folderTree, path)

        _uiState.value = _uiState.value.copy(
            currentBrowsePath = path,
            currentFolderChildren = children,
            singlesCollection = computeSingles(folderTree, path)
        )

        // Save browse path for persistence
        saveBrowsePath(path)
    }

    /**
     * Navigate up to the parent folder in the tree.
     */
    fun navigateUp() {
        val currentPath = _uiState.value.currentBrowsePath ?: return
        val folderTree = _uiState.value.folderTree ?: return

        // If at root, can't go up
        if (currentPath == folderTree.path) return

        val parentPath = mediaStoreRepository.getParentPath(currentPath) ?: return

        // Make sure parent is at or below the root
        if (!parentPath.startsWith(folderTree.path)) return

        val children = mediaStoreRepository.getChildrenAtPath(folderTree, parentPath)

        _uiState.value = _uiState.value.copy(
            currentBrowsePath = parentPath,
            currentFolderChildren = children,
            singlesCollection = computeSingles(folderTree, parentPath)
        )

        // Save browse path for persistence
        saveBrowsePath(parentPath)
    }

    /**
     * Select a folder with direct tracks for playback.
     */
    fun selectFolderForPlayback(node: FolderNode) {
        if (!node.hasDirectMusic) return

        viewModelScope.launch {
            // Stop current playback when changing folders
            stopPositionUpdates()
            activePlayer.stop()
            _playbackState.value = PlaybackState.IDLE
            _currentPosition.value = 0
            _duration.value = 0

            val files = mediaStoreRepository.getFilesForFolder(node.path, allFilesMap)

            val trackIndex = if (files.isNotEmpty()) 0 else -1

            _uiState.value = _uiState.value.copy(
                audioFiles = files,
                selectedFolderPath = node.path,
                selectedFolderName = node.name,
                currentTrackIndex = trackIndex,
                showFolderBrowser = false
            )

            // Save selected folder
            saveFolderPath(node.path)

            // Initialize shuffle tracker for folder
            shuffleTracker.initialize(node.path, files.size)
        }
    }

    /**
     * Handle back navigation - either go up in tree or go back to folder browser.
     */
    fun handleBackNavigation() {
        if (!_uiState.value.showFolderBrowser) {
            // Currently viewing tracks - go back to folder browser
            showFolderBrowser()
        } else if (_uiState.value.canNavigateUp) {
            // In folder browser and can go up - navigate up
            navigateUp()
        }
    }

    /**
     * Refresh the current view by re-querying MediaStore.
     * If in folder browser, refreshes the folder tree and stays at current path if it still exists.
     * If viewing tracks, refreshes the track list for the current folder.
     * If the current folder/path no longer exists, navigates up to the nearest existing parent.
     */
    fun refreshCurrentView() {
        viewModelScope.launch {
            _uiState.value = _uiState.value.copy(isRefreshing = true)

            try {
                val currentBrowsePath = _uiState.value.currentBrowsePath
                val selectedFolderPath = _uiState.value.selectedFolderPath
                val showFolderBrowser = _uiState.value.showFolderBrowser

                val result = withContext(Dispatchers.IO) {
                    mediaStoreRepository.queryAudioFiles()
                }

                allFilesMap = result.allFiles
                val folderTree = result.folderTree

                if (showFolderBrowser) {
                    // In folder browser mode - find the current browse path or nearest parent
                    val validPath = findValidPathOrParent(folderTree, currentBrowsePath)
                    val children = if (folderTree != null && validPath != null) {
                        mediaStoreRepository.getChildrenAtPath(folderTree, validPath)
                    } else {
                        emptyList()
                    }

                    _uiState.value = _uiState.value.copy(
                        allFolders = result.folders,
                        folderTree = folderTree,
                        currentBrowsePath = validPath,
                        currentFolderChildren = children,
                        singlesCollection = computeSingles(folderTree, validPath),
                        isRefreshing = false
                    )

                    // Save the new browse path
                    if (validPath != null) {
                        saveBrowsePath(validPath)
                    }
                } else {
                    // In track list mode - refresh tracks for current folder
                    val existingFolder = selectedFolderPath?.let { path ->
                        result.folders.find { it.path == path }
                    }

                    if (existingFolder != null) {
                        // Folder still exists - refresh tracks
                        val files = mediaStoreRepository.getFilesForFolder(existingFolder.path, allFilesMap)
                        val currentTrackIndex = _uiState.value.currentTrackIndex
                        val adjustedIndex = when {
                            files.isEmpty() -> -1
                            currentTrackIndex in files.indices -> currentTrackIndex
                            files.isNotEmpty() -> 0
                            else -> -1
                        }

                        _uiState.value = _uiState.value.copy(
                            allFolders = result.folders,
                            folderTree = folderTree,
                            audioFiles = files,
                            currentTrackIndex = adjustedIndex,
                            isRefreshing = false
                        )

                        // Re-initialize shuffle tracker if needed
                        if (_uiState.value.shuffleEnabled) {
                            shuffleTracker.initialize(existingFolder.path, files.size)
                        }
                    } else {
                        // Folder was removed - go back to folder browser at nearest valid parent
                        stopPositionUpdates()
                        activePlayer.stop()
                        _playbackState.value = PlaybackState.IDLE
                        _currentPosition.value = 0
                        _duration.value = 0

                        val validPath = findValidPathOrParent(folderTree, selectedFolderPath ?: currentBrowsePath)
                        val children = if (folderTree != null && validPath != null) {
                            mediaStoreRepository.getChildrenAtPath(folderTree, validPath)
                        } else {
                            emptyList()
                        }

                        _uiState.value = _uiState.value.copy(
                            allFolders = result.folders,
                            folderTree = folderTree,
                            currentBrowsePath = validPath,
                            currentFolderChildren = children,
                            singlesCollection = computeSingles(folderTree, validPath),
                            showFolderBrowser = true,
                            audioFiles = emptyList(),
                            currentTrackIndex = -1,
                            selectedFolderPath = null,
                            selectedFolderName = "No folder selected",
                            isRefreshing = false
                        )

                        // Clear saved folder since it no longer exists
                        clearSavedFolder()
                        if (validPath != null) {
                            saveBrowsePath(validPath)
                        }
                    }
                }
            } catch (e: Exception) {
                _uiState.value = _uiState.value.copy(
                    isRefreshing = false,
                    errorMessage = "Failed to refresh: ${e.message}"
                )
            }
        }
    }

    /**
     * Compute the singles collection for the given browse path.
     * Returns a non-empty list only when there are >= SINGLES_THRESHOLD single-track leaf folders.
     */
    private fun computeSingles(folderTree: FolderNode?, browsePath: String?): List<SingleTrackItem> {
        if (folderTree == null || browsePath == null) return emptyList()
        val node = mediaStoreRepository.findNodeAtPath(folderTree, browsePath) ?: return emptyList()
        return mediaStoreRepository.collectLeafTracksIfSinglesThresholdMet(node, allFilesMap, SINGLES_THRESHOLD)
    }

    /**
     * Load all singles as a playlist and start playing from startIndex.
     * [playlistLabel] overrides the header text (e.g. "Favorites"); defaults to the browse path.
     */
    fun playAllSinglesFrom(singles: List<SingleTrackItem>, startIndex: Int, playlistLabel: String? = null) {
        if (startIndex !in singles.indices) return
        viewModelScope.launch {
            stopPositionUpdates()
            activePlayer.stop()
            _playbackState.value = PlaybackState.IDLE
            _currentPosition.value = 0
            _duration.value = 0

            val files = singles.map { it.audioFile }
            val currentState = _uiState.value

            _uiState.value = currentState.copy(
                audioFiles = files,
                selectedFolderPath = currentState.currentBrowsePath,
                selectedFolderName = playlistLabel ?: currentState.currentBrowseDisplayPath,
                currentTrackIndex = startIndex,
                showFolderBrowser = false
            )

            if (currentState.currentBrowsePath != null) {
                saveFolderPath(currentState.currentBrowsePath)
            }
            val playlistKey = "playlist:${playlistLabel ?: currentState.currentBrowsePath}"
            shuffleTracker.initialize(playlistKey, files.size)
            playTrack(startIndex)
        }
    }

    /**
     * Toggle favorite status of the given track (new favorites start with no note).
     */
    fun toggleFavorite(track: AudioFile) {
        val key = FavoritesStore.keyFor(track.folderPath, track.displayName)
        if (favoritesStore.contains(key)) {
            favoritesStore.remove(key)
        } else {
            favoritesStore.set(key, "")
        }
        _uiState.value = _uiState.value.copy(favorites = favoritesStore.all())
    }

    /**
     * Remove a favorite by key; its note is deleted with it.
     */
    fun removeFavorite(key: String) {
        favoritesStore.remove(key)
        _uiState.value = _uiState.value.copy(favorites = favoritesStore.all())
    }

    /**
     * Set (or clear, with "") the note attached to an existing favorite.
     */
    fun setFavoriteNote(key: String, note: String) {
        favoritesStore.set(key, note)
        _uiState.value = _uiState.value.copy(favorites = favoritesStore.all())
    }

    /**
     * Resolve stored favorite keys against the loaded library. Favorites whose files
     * are missing (e.g. removed SD card) are skipped in display but kept in the store,
     * so they reappear if the files come back after a rescan.
     */
    fun resolveFavorites(): List<FavoriteItem> {
        val state = _uiState.value
        return state.favorites.mapNotNull { (key, note) ->
            val (folderPath, displayName) = FavoritesStore.splitKey(key)
            val file = allFilesMap[folderPath]?.firstOrNull { it.displayName == displayName }
                ?: return@mapNotNull null
            val node = state.folderTree?.let { mediaStoreRepository.findNodeAtPath(it, folderPath) }
                ?: FolderNode(folderPath, java.io.File(folderPath).name, 0, 0, null, emptyList())
            FavoriteItem(key, note, SingleTrackItem(file, node))
        }.sortedBy { it.item.audioFile.songTitle.lowercase() }
    }

    /**
     * Play the favorites list as the active playlist, starting at startIndex.
     */
    fun playFavorites(items: List<SingleTrackItem>, startIndex: Int) {
        playAllSinglesFrom(items, startIndex, playlistLabel = "Favorites")
    }

    /**
     * Activate search mode, scoped to the current browse subtree.
     */
    fun activateSearch() {
        _uiState.value = _uiState.value.copy(isSearchActive = true, searchQuery = "", searchResults = emptyList())
    }

    /**
     * Close search mode, cancelling any in-flight search and clearing its state.
     */
    fun deactivateSearch() {
        searchJob?.cancel()
        searchJob = null
        _uiState.value = _uiState.value.copy(isSearchActive = false, searchQuery = "", searchResults = emptyList())
    }

    /**
     * Debounced (~300ms) search over the folder subtree rooted at [MusicPlayerUiState.currentBrowsePath].
     */
    fun updateSearchQuery(query: String) {
        _uiState.value = _uiState.value.copy(searchQuery = query)
        searchJob?.cancel()

        val state = _uiState.value
        val scopeNode = state.currentBrowsePath
            ?.let { mediaStoreRepository.findNodeAtPath(state.folderTree, it) }
            ?: state.folderTree

        searchJob = viewModelScope.launch {
            delay(300)
            val results = if (scopeNode != null) {
                withContext(Dispatchers.Default) {
                    mediaStoreRepository.searchTracks(scopeNode, allFilesMap, query)
                }
            } else {
                emptyList()
            }
            _uiState.value = _uiState.value.copy(searchResults = results)
        }
    }

    /**
     * Play a search result by delegating to the existing singles-playback path, then close search.
     */
    fun playSearchResult(index: Int) {
        val results = _uiState.value.searchResults
        if (index !in results.indices) return
        playAllSinglesFrom(results, index)
        deactivateSearch()
    }

    /**
     * Find the given path in the folder tree, or the nearest existing parent.
     * Returns the root path if no valid ancestor is found.
     */
    private fun findValidPathOrParent(folderTree: FolderNode?, targetPath: String?): String? {
        if (folderTree == null) return null
        if (targetPath == null) return folderTree.path

        // Check if target path exists
        if (mediaStoreRepository.findNodeAtPath(folderTree, targetPath) != null) {
            return targetPath
        }

        // Walk up the path hierarchy to find nearest valid parent
        var path = targetPath
        while (path != null && path.isNotEmpty()) {
            val parentPath = mediaStoreRepository.getParentPath(path)
            if (parentPath != null && parentPath.startsWith(folderTree.path)) {
                if (mediaStoreRepository.findNodeAtPath(folderTree, parentPath) != null) {
                    return parentPath
                }
                path = parentPath
            } else {
                break
            }
        }

        // Fall back to root
        return folderTree.path
    }

    private fun saveFolderPath(path: String) {
        prefs.edit().putString(KEY_FOLDER_PATH, path).apply()
    }

    private fun getSavedFolderPath(): String? {
        return prefs.getString(KEY_FOLDER_PATH, null)
    }

    private fun clearSavedFolder() {
        prefs.edit()
            .remove(KEY_FOLDER_PATH)
            .remove(KEY_LAST_TRACK_INDEX)
            .apply()
    }

    private fun saveBrowsePath(path: String) {
        prefs.edit().putString(KEY_BROWSE_PATH, path).apply()
    }

    private fun getSavedBrowsePath(): String? {
        return prefs.getString(KEY_BROWSE_PATH, null)
    }

    private fun saveLastTrackIndex(index: Int) {
        prefs.edit().putInt(KEY_LAST_TRACK_INDEX, index).apply()
    }

    private fun getSavedTrackIndex(): Int {
        return prefs.getInt(KEY_LAST_TRACK_INDEX, -1)
    }

    private fun saveShuffleState(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_SHUFFLE_ENABLED, enabled).apply()
    }

    private fun getSavedShuffleState(): Boolean {
        return prefs.getBoolean(KEY_SHUFFLE_ENABLED, false)
    }

    fun playTrack(index: Int) {
        playTrackInternal(index, resetErrorCount = true)
    }

    private fun playTrackInternal(index: Int, resetErrorCount: Boolean) {
        val files = _uiState.value.audioFiles
        if (index !in files.indices) return

        if (resetErrorCount) {
            consecutiveCastErrors = 0
        }

        _uiState.value = _uiState.value.copy(currentTrackIndex = index)

        val audioFile = files[index]
        val isCasting = castState.value.isCasting
        Log.i(
            TAG,
            "playTrack: idx=$index/${files.size} track=${audioFile.displayName} " +
                "playable=${audioFile.isPlayable} cast=$isCasting shuffle=${_uiState.value.shuffleEnabled}"
        )

        if (isCasting) {
            // Play on Chromecast. Silence the local player first — both players
            // must never sound at once (e.g. local playback that predates the
            // cast session connecting).
            localPlayer.release()
            castPlayer.playAudioFile(audioFile)
            CastKeepAliveService.startOrUpdate(
                getApplication(),
                castState.value.castDeviceName,
                audioFile.songTitle
            )
        } else {
            // Play locally; MediaStore duration covers files where MediaPlayer
            // can't determine the duration itself.
            localPlayer.play(
                audioFile.uri,
                startPositionMs = 0,
                autoPlay = true,
                fallbackDurationMs = audioFile.duration.toInt()
            )
        }

        startPositionUpdates()

        // Save last played track for persistence
        saveLastTrackIndex(index)

        // Mark track as played for shuffle tracking
        if (_uiState.value.shuffleEnabled) {
            shuffleTracker.markPlayed(index)
        }
    }

    private fun handleCastError(reason: String) {
        consecutiveCastErrors++
        val state = _uiState.value
        Log.e(
            TAG,
            "handleCastError #$consecutiveCastErrors/$MAX_CONSECUTIVE_CAST_ERRORS: " +
                "idx=${state.currentTrackIndex} track=${state.currentTrack?.displayName} reason=$reason"
        )

        val hasOtherPlayableTracks = state.audioFiles.count { it.isPlayable } > 1
        if (castState.value.isCasting &&
            consecutiveCastErrors < MAX_CONSECUTIVE_CAST_ERRORS &&
            hasOtherPlayableTracks
        ) {
            Log.w(TAG, "Auto-skipping to next track after transient Cast error")
            playNext(reason = "cast_error_skip", resetErrorCount = false)
        } else {
            stopPositionUpdates()
            _playbackState.value = PlaybackState.ERROR
            _uiState.value = _uiState.value.copy(errorMessage = reason)
        }
    }

    fun togglePlayPause() {
        when (_playbackState.value) {
            PlaybackState.PLAYING -> {
                activePlayer.pause()
                stopPositionUpdates()
                _playbackState.value = PlaybackState.PAUSED
            }
            PlaybackState.PAUSED -> {
                activePlayer.resume()
                startPositionUpdates()
                _playbackState.value = PlaybackState.PLAYING
            }
            PlaybackState.STOPPED, PlaybackState.IDLE -> {
                val index = if (_uiState.value.currentTrackIndex >= 0) {
                    _uiState.value.currentTrackIndex
                } else {
                    0
                }
                if (_uiState.value.audioFiles.isNotEmpty()) {
                    playTrack(index)
                }
            }
            PlaybackState.ERROR -> {
                if (_uiState.value.currentTrackIndex >= 0) {
                    playTrack(_uiState.value.currentTrackIndex)
                }
            }
        }
    }

    fun playNext() {
        playNext(reason = "user", resetErrorCount = true)
    }

    private fun playNext(reason: String, resetErrorCount: Boolean = true) {
        val files = _uiState.value.audioFiles
        if (files.isEmpty()) return

        val currentIndex = _uiState.value.currentTrackIndex
        val shuffleEnabled = _uiState.value.shuffleEnabled

        val nextIndex = if (shuffleEnabled) {
            val playableCandidate = shuffleTracker.getNextUnplayedIndex { files[it].isPlayable }
            if (playableCandidate != null) {
                playableCandidate
            } else {
                // All playable tracks have been played — start a fresh shuffle round
                shuffleTracker.reset()
                if (currentIndex in files.indices && files.count { it.isPlayable } > 1) {
                    shuffleTracker.markPlayed(currentIndex)
                }
                shuffleTracker.getNextUnplayedIndex { files[it].isPlayable } ?: 0
            }
        } else {
            findNextPlayableSequentialIndex(files, currentIndex)
        }

        Log.i(
            TAG,
            "playNext($reason): shuffle=$shuffleEnabled from=$currentIndex -> to=$nextIndex " +
                "track=${files.getOrNull(nextIndex)?.displayName}"
        )
        playTrackInternal(nextIndex, resetErrorCount = resetErrorCount)
    }

    private fun findNextPlayableSequentialIndex(files: List<AudioFile>, currentIndex: Int): Int {
        for (offset in 1..files.size) {
            val candidate = (currentIndex + offset).mod(files.size)
            if (files[candidate].isPlayable) return candidate
        }
        return (currentIndex + 1).mod(files.size)
    }

    fun playPrevious() {
        val files = _uiState.value.audioFiles
        if (files.isEmpty()) return

        // Previous always goes sequentially (even in shuffle mode), skipping unplayable files
        val current = _uiState.value.currentTrackIndex
        var prevIndex = if (current > 0) current - 1 else files.size - 1
        for (offset in 1..files.size) {
            val candidate = (current - offset).mod(files.size)
            if (files[candidate].isPlayable) {
                prevIndex = candidate
                break
            }
        }

        Log.i(TAG, "playPrevious: from=$current -> to=$prevIndex track=${files[prevIndex].displayName}")
        playTrack(prevIndex)
    }

    fun toggleShuffle() {
        val newShuffleState = !_uiState.value.shuffleEnabled
        Log.i(TAG, "toggleShuffle: ${_uiState.value.shuffleEnabled} -> $newShuffleState")
        _uiState.value = _uiState.value.copy(shuffleEnabled = newShuffleState)

        // Save shuffle state for persistence
        saveShuffleState(newShuffleState)

        // Reset shuffle tracker when shuffle is turned on, and mark the current track as played
        // so it isn't immediately picked again on the very next track change.
        if (newShuffleState) {
            shuffleTracker.reset()
            val currentIdx = _uiState.value.currentTrackIndex
            if (currentIdx >= 0) {
                shuffleTracker.markPlayed(currentIdx)
            }
        }
    }

    fun volumeUp() {
        if (castState.value.isCasting) {
            if (!castState.value.isVolumeControlSupported) {
                showVolumeUnsupportedMessage()
                return
            }
            val newVolume = (_uiState.value.volume + 0.1f).coerceAtMost(1f)
            if (castPlayer.setVolume(newVolume)) {
                _uiState.value = _uiState.value.copy(volume = newVolume)
            } else {
                showVolumeUnsupportedMessage()
            }
        } else {
            audioManager.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_RAISE, AudioManager.FLAG_SHOW_UI)
            _uiState.value = _uiState.value.copy(volume = getSystemVolume())
        }
    }

    fun volumeDown() {
        if (castState.value.isCasting) {
            if (!castState.value.isVolumeControlSupported) {
                showVolumeUnsupportedMessage()
                return
            }
            val newVolume = (_uiState.value.volume - 0.1f).coerceAtLeast(0f)
            if (castPlayer.setVolume(newVolume)) {
                _uiState.value = _uiState.value.copy(volume = newVolume)
            } else {
                showVolumeUnsupportedMessage()
            }
        } else {
            audioManager.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_LOWER, AudioManager.FLAG_SHOW_UI)
            _uiState.value = _uiState.value.copy(volume = getSystemVolume())
        }
    }

    private fun showVolumeUnsupportedMessage() {
        _uiState.value = _uiState.value.copy(
            errorMessage = "This Cast device doesn't support volume control"
        )
    }

    fun seekTo(position: Int) {
        activePlayer.seekTo(position)
        // Update UI immediately (important when paused, since position updates aren't running)
        _currentPosition.value = position
    }

    fun clearError() {
        _uiState.value = _uiState.value.copy(errorMessage = null)
    }

    private fun startPositionUpdates() {
        stopPositionUpdates()
        positionUpdateJob = viewModelScope.launch {
            var keepAliveTick = 0
            while (isActive) {
                // Update from active player
                val player = activePlayer
                player.updateCurrentPosition()
                val state = player.playbackState.value
                _playbackState.value = state
                _currentPosition.value = player.currentPosition.value
                _duration.value = player.duration.value

                if (state == PlaybackState.ERROR) {
                    Log.d(TAG, "Stopping position updates due to PlaybackState.ERROR")
                    break
                }

                // Ping the Cast receiver every ~30 s only during active playback to signal
                // activity and discourage the Google TV screensaver from covering the album art.
                val castUi = castState.value
                if (castUi.isCasting && !castUi.isSuspended && state == PlaybackState.PLAYING) {
                    if (++keepAliveTick >= 60) {
                        keepAliveTick = 0
                        castPlayer.keepAlive()
                    }
                } else {
                    keepAliveTick = 0
                }
                delay(500)
            }
        }
    }

    private fun stopPositionUpdates() {
        positionUpdateJob?.cancel()
        positionUpdateJob = null
    }

    override fun onCleared() {
        super.onCleared()
        stopPositionUpdates()
        castStateObserverJob?.cancel()
        localPlayer.release()
        castPlayer.release()
        castSessionManager.release()
        CastKeepAliveService.stop(getApplication())
        stopStreamServer()
    }

    companion object {
        private const val TAG = "MusicPlayerVM"
        private const val MAX_CONSECUTIVE_CAST_ERRORS = 3
        private const val PREFS_NAME = "music_player_prefs"
        private const val KEY_FOLDER_PATH = "selected_folder_path"
        private const val KEY_LAST_TRACK_INDEX = "last_track_index"
        private const val KEY_SHUFFLE_ENABLED = "shuffle_enabled"
        private const val KEY_BROWSE_PATH = "browse_path"
        // Minimum number of single-track leaf folders needed to show the singles collection view
        private const val SINGLES_THRESHOLD = 5
    }
}
