package com.bammellab.musicplayer.data.repository

import android.Manifest
import android.content.ContentUris
import android.content.Context
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import android.os.Process
import android.os.UserManager
import android.provider.MediaStore
import androidx.annotation.RequiresPermission
import com.bammellab.musicplayer.data.model.AudioFile
import com.bammellab.musicplayer.data.model.FolderNode
import com.bammellab.musicplayer.data.model.MusicFolder
import com.bammellab.musicplayer.data.model.SingleTrackItem
import java.io.File
import java.text.Normalizer

class MediaStoreRepository(private val context: Context) {

    data class MediaStoreResult(
        val folders: List<MusicFolder>,
        val allFiles: Map<String, List<AudioFile>>,
        val folderTree: FolderNode?
    )

    fun queryAudioFiles(): MediaStoreResult {
        val filesMap = mutableMapOf<String, MutableList<AudioFile>>()

        val collection = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            MediaStore.Audio.Media.getContentUri(MediaStore.VOLUME_EXTERNAL)
        } else {
            MediaStore.Audio.Media.EXTERNAL_CONTENT_URI
        }

        val projection = arrayOf(
            MediaStore.Audio.Media._ID,
            MediaStore.Audio.Media.DISPLAY_NAME,
            MediaStore.Audio.Media.MIME_TYPE,
            MediaStore.Audio.Media.SIZE,
            MediaStore.Audio.Media.DURATION,
            MediaStore.Audio.Media.ALBUM_ID,
            MediaStore.Audio.Media.ARTIST,
            MediaStore.Audio.Media.ALBUM,
            MediaStore.Audio.Media.DATA
        )

        val selection = "${MediaStore.Audio.Media.IS_MUSIC} != 0"
        val sortOrder = "${MediaStore.Audio.Media.DISPLAY_NAME} ASC"

        context.contentResolver.query(
            collection,
            projection,
            selection,
            null,
            sortOrder
        )?.use { cursor ->
            val idColumn = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media._ID)
            val displayNameColumn = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.DISPLAY_NAME)
            val mimeTypeColumn = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.MIME_TYPE)
            val sizeColumn = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.SIZE)
            val durationColumn = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.DURATION)
            val albumIdColumn = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.ALBUM_ID)
            val artistColumn = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.ARTIST)
            val albumColumn = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.ALBUM)
            val dataColumn = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.DATA)

            var durationRecoveries = 0
            while (cursor.moveToNext()) {
                val id = cursor.getLong(idColumn)
                val displayName = cursor.getString(displayNameColumn) ?: "Unknown"
                val mimeType = cursor.getString(mimeTypeColumn) ?: "audio/*"
                val size = cursor.getLong(sizeColumn)
                var duration = cursor.getLong(durationColumn)
                val albumId = cursor.getLong(albumIdColumn)
                val artist = cursor.getString(artistColumn) ?: ""
                val album = cursor.getString(albumColumn) ?: ""
                val data = cursor.getString(dataColumn) ?: ""

                val contentUri = ContentUris.withAppendedId(
                    MediaStore.Audio.Media.EXTERNAL_CONTENT_URI,
                    id
                )

                // MediaStore sometimes has no duration for a file its scanner couldn't
                // parse (e.g. VBR MP3s without a Xing header). Those rows report 0 and
                // give the UI a dead 00:00 seek bar, so recover the real value directly
                // from the file — capped per scan so a library full of such rows can't
                // stall loading.
                if (duration <= 0 && durationRecoveries < MAX_DURATION_RECOVERIES) {
                    durationRecoveries++
                    duration = recoverDurationMs(contentUri)
                }

                val albumArtUri = if (albumId > 0) {
                    ContentUris.withAppendedId(
                        Uri.parse("content://media/external/audio/albumart"),
                        albumId
                    )
                } else null

                val folderPath = File(data).parent ?: ""

                val audioFile = AudioFile(
                    uri = contentUri,
                    displayName = displayName,
                    mimeType = mimeType,
                    size = size,
                    duration = duration,
                    albumId = albumId,
                    albumArtUri = albumArtUri,
                    artist = artist,
                    album = album,
                    folderPath = folderPath
                )

                filesMap.getOrPut(folderPath) { mutableListOf() }.add(audioFile)
            }
        }

        // Build folder list from the grouped files
        val folders = filesMap.map { (path, files) ->
            val displayName = File(path).name.ifEmpty { path }
            // Use the album art from the first file that has one
            val albumArtUri = files.firstNotNullOfOrNull { it.albumArtUri }

            MusicFolder(
                path = path,
                displayName = displayName,
                trackCount = files.size,
                albumArtUri = albumArtUri
            )
        }.sortedBy { it.displayName.lowercase() }

        // Build folder tree
        val folderTree = buildFolderTree(filesMap)

        return MediaStoreResult(folders, filesMap, folderTree)
    }

    /**
     * Files in the folder, sorted for display. When every file's name parses as
     * "artist - album - song", sorts by artist then album then song rather than by raw
     * filename, since folder order in that case is often just import/scan order.
     */
    fun getFilesForFolder(folderPath: String, allFiles: Map<String, List<AudioFile>>): List<AudioFile> {
        val files = allFiles[folderPath] ?: return emptyList()
        return if (files.isNotEmpty() && files.all { it.isArtistAlbumSongFormat }) {
            files.sortedWith(
                compareBy(
                    { it.displayArtist?.lowercase() ?: "" },
                    { it.displayAlbum?.lowercase() ?: "" },
                    { it.songTitle.lowercase() }
                )
            )
        } else {
            files.sortedBy { it.displayName.lowercase() }
        }
    }

    /**
     * Build a hierarchical folder tree from flat folder paths.
     * Finds the common root and creates intermediate nodes as needed.
     */
    private fun buildFolderTree(filesMap: Map<String, List<AudioFile>>): FolderNode? {
        if (filesMap.isEmpty()) return null

        val folderPaths = filesMap.keys.toList()

        // Find common root path
        val commonRoot = findCommonRoot(folderPaths)
        if (commonRoot.isEmpty()) return null

        // Build tree structure recursively
        return buildNodeRecursive(commonRoot, filesMap)
    }

    /**
     * Find the longest common prefix path among all folder paths.
     */
    private fun findCommonRoot(paths: List<String>): String {
        if (paths.isEmpty()) return ""
        if (paths.size == 1) {
            // Single folder - use its parent as root
            return File(paths.first()).parent ?: paths.first()
        }

        // Split paths into segments
        val pathSegments = paths.map { it.split(File.separator) }
        val minLength = pathSegments.minOf { it.size }

        val commonSegments = mutableListOf<String>()
        for (i in 0 until minLength) {
            val segment = pathSegments[0][i]
            if (pathSegments.all { it[i] == segment }) {
                commonSegments.add(segment)
            } else {
                break
            }
        }

        return commonSegments.joinToString(File.separator)
    }

    /**
     * Convert storage folder names to human-friendly display names.
     * - "emulated" -> "Internal Storage"
     * - "0" -> Primary user's name
     * - "10", "11", etc. -> Secondary user's name
     * - "XXXX-XXXX" (SD card volume ID pattern) -> "SD Card"
     */
    private fun getHumanFriendlyName(path: String): String {
        val rawName = File(path).name.ifEmpty { path }

        // Check for internal storage
        if (rawName == "emulated") {
            return "Internal Storage"
        }

        // Check for user ID folder (0 for primary, 10+ for secondary users)
        val userId = rawName.toIntOrNull()
        if (userId != null && (userId == 0 || userId >= 10)) {
            return getUserDisplayName(userId)
        }

        // Check for SD card pattern (4 hex digits, dash, 4 hex digits like "51ED-A7DC")
        val sdCardPattern = Regex("^[0-9A-Fa-f]{4}-[0-9A-Fa-f]{4}$")
        if (sdCardPattern.matches(rawName)) {
            return "SD Card"
        }

        return rawName
    }

    /**
     * Get the display name for a user ID.
     * Uses UserManager.userName on API 31+ for the current user,
     * falls back to a default label otherwise.
     */
    @RequiresPermission(anyOf = ["android.permission.QUERY_USERS", Manifest.permission.GET_ACCOUNTS_PRIVILEGED, "android.permission.CREATE_USERS", "android.permission.MANAGE_USERS"])
    private fun getUserDisplayName(userId: Int): String {
        return try {
            val userManager = context.getSystemService(Context.USER_SERVICE) as? UserManager
            // getUserName() returns the current user's name (API 31+)
            // We can only get the name for the current user without special permissions
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                // Get current user ID from the process UID (user ID is in the upper bits)
                val currentUserId = Process.myUid() / 100000
                if (userId == currentUserId) {
                    userManager?.userName?.takeIf { it.isNotBlank() } ?: getDefaultUserLabel(userId)
                } else {
                    getDefaultUserLabel(userId)
                }
            } else {
                getDefaultUserLabel(userId)
            }
        } catch (e: Exception) {
            getDefaultUserLabel(userId)
        }
    }

    /**
     * Get a default label for a user ID when the actual name is not available.
     */
    private fun getDefaultUserLabel(userId: Int): String {
        return when (userId) {
            0 -> "Primary User"
            else -> "User ${userId - 9}"  // User 10 → "User 1", User 11 → "User 2"
        }
    }

    /**
     * Recursively build a FolderNode for a given path.
     */
    private fun buildNodeRecursive(
        path: String,
        filesMap: Map<String, List<AudioFile>>
    ): FolderNode {
        val name = getHumanFriendlyName(path)
        val directFiles = filesMap[path] ?: emptyList()
        val directTrackCount = directFiles.size
        val directAlbumArt = directFiles.firstNotNullOfOrNull { it.albumArtUri }

        // Find immediate children folders
        val childPaths = findImmediateChildren(path, filesMap.keys)
        val children = childPaths
            .map { buildNodeRecursive(it, filesMap) }
            .sortedBy { it.name.lowercase() }

        // Calculate total track count (direct + all descendants)
        val totalTrackCount = directTrackCount + children.sumOf { it.totalTrackCount }

        // Album art: use direct art if available, otherwise inherit from first child
        val albumArtUri = directAlbumArt ?: children.firstNotNullOfOrNull { it.albumArtUri }

        return FolderNode(
            path = path,
            name = name,
            directTrackCount = directTrackCount,
            totalTrackCount = totalTrackCount,
            albumArtUri = albumArtUri,
            children = children
        )
    }

    /**
     * Find immediate child folder paths for a given parent path.
     * This includes both folders with direct music and intermediate folders.
     */
    private fun findImmediateChildren(parentPath: String, allFolderPaths: Set<String>): List<String> {
        val immediateChildren = mutableSetOf<String>()
        val parentNormalized = if (parentPath.endsWith(File.separator)) parentPath else parentPath + File.separator

        for (folderPath in allFolderPaths) {
            if (!folderPath.startsWith(parentNormalized)) continue
            if (folderPath == parentPath) continue

            // Get the relative path after the parent
            val relativePath = folderPath.removePrefix(parentNormalized)
            val segments = relativePath.split(File.separator)

            if (segments.isNotEmpty()) {
                // The immediate child is the first segment
                val immediateChildPath = parentPath + File.separator + segments[0]
                immediateChildren.add(immediateChildPath)
            }
        }

        return immediateChildren.toList()
    }

    /**
     * Get children of a folder at a specific path from the tree.
     */
    fun getChildrenAtPath(folderTree: FolderNode?, path: String): List<FolderNode> {
        if (folderTree == null) return emptyList()

        // If at the root
        if (folderTree.path == path) {
            return folderTree.children
        }

        // Search recursively
        return findNodeAtPath(folderTree, path)?.children ?: emptyList()
    }

    /**
     * Find a node at a specific path in the tree.
     */
    fun findNodeAtPath(root: FolderNode?, path: String): FolderNode? {
        if (root == null) return null
        if (root.path == path) return root

        for (child in root.children) {
            val found = findNodeAtPath(child, path)
            if (found != null) return found
        }

        return null
    }

    /**
     * Get the parent path of a given path.
     */
    fun getParentPath(path: String): String? {
        return File(path).parent
    }

    /**
     * Scans the subtree for leaf folders (no children).  If at least [minSingleLeafCount] of
     * those leaves contain exactly one track, returns ALL tracks from ALL leaf folders sorted by
     * artist then track name.  Otherwise returns empty, so the flat view is not shown.
     *
     * Detection is based on single-track leaves (the "iTunes singles" signal), but the returned
     * list includes every track from every leaf — albums and singles alike — so the count matches
     * the total shown in the folder browser.
     */
    fun collectLeafTracksIfSinglesThresholdMet(
        node: FolderNode,
        allFiles: Map<String, List<AudioFile>>,
        minSingleLeafCount: Int
    ): List<SingleTrackItem> {
        val tracks = mutableListOf<SingleTrackItem>()
        var singleLeafCount = 0

        fun traverse(n: FolderNode) {
            if (!n.hasChildren) {
                val files = allFiles[n.path] ?: emptyList()
                files.forEach { tracks.add(SingleTrackItem(it, n)) }
                if (n.directTrackCount == 1) singleLeafCount++
            } else {
                n.children.forEach { traverse(it) }
            }
        }
        node.children.forEach { traverse(it) }

        return if (singleLeafCount >= minSingleLeafCount) {
            tracks.sortedWith(
                compareBy(
                    { val a = it.audioFile.artist.trim(); if (a.isBlank() || a.startsWith("<")) "￿${it.folderNode.name.lowercase()}" else a.lowercase() },
                    { it.audioFile.displayName.lowercase() }
                )
            )
        } else {
            emptyList()
        }
    }

    /**
     * Search [node]'s subtree (the node itself plus all descendants) for tracks whose display
     * name, artist, or album contains [query] (case-insensitive substring match). Unlike
     * [collectLeafTracksIfSinglesThresholdMet], this visits every node in the subtree - not just
     * leaves - so tracks placed directly in a folder that also has subfolders are still found.
     * Returns emptyList() for a blank query.
     */
    fun searchTracks(
        node: FolderNode,
        allFiles: Map<String, List<AudioFile>>,
        query: String
    ): List<SingleTrackItem> {
        val normalizedQuery = query.trim()
        if (normalizedQuery.isBlank()) return emptyList()

        val tracks = mutableListOf<SingleTrackItem>()

        fun traverse(n: FolderNode) {
            (allFiles[n.path] ?: emptyList())
                .filter { matchesSearchQuery(it.displayName, it.artist, it.album, normalizedQuery) }
                .forEach { tracks.add(SingleTrackItem(it, n)) }
            n.children.forEach { traverse(it) }
        }
        traverse(node)

        return tracks.sortedWith(
            compareBy(
                { val a = it.audioFile.artist.trim(); if (a.isBlank() || a.startsWith("<")) "￿${it.folderNode.name.lowercase()}" else a.lowercase() },
                { it.audioFile.displayName.lowercase() }
            )
        )
    }

    /**
     * Extract the duration straight from the audio file for rows where MediaStore
     * reports none. Returns 0 if the file can't be parsed either.
     */
    private fun recoverDurationMs(uri: Uri): Long {
        val retriever = MediaMetadataRetriever()
        return try {
            retriever.setDataSource(context, uri)
            retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)
                ?.toLongOrNull() ?: 0L
        } catch (e: Exception) {
            0L
        } finally {
            try {
                retriever.release()
            } catch (e: Exception) {
                // ignore
            }
        }
    }

    companion object {
        private val COMBINING_MARKS = Regex("\\p{Mn}+")
        // Upper bound on per-scan MediaMetadataRetriever duration recoveries
        private const val MAX_DURATION_RECOVERIES = 50

        /**
         * Folds accented characters to their base form ("Ragús" -> "Ragus") by decomposing
         * to NFD and stripping the combining marks, so search is accent-insensitive.
         */
        internal fun foldDiacritics(text: String): String =
            Normalizer.normalize(text, Normalizer.Form.NFD).replace(COMBINING_MARKS, "")

        /** Pure string match used by [searchTracks] - kept Android-free so it's unit testable. */
        internal fun matchesSearchQuery(displayName: String, artist: String, album: String, query: String): Boolean {
            val foldedQuery = foldDiacritics(query)
            return foldDiacritics(displayName).contains(foldedQuery, ignoreCase = true) ||
                foldDiacritics(artist).contains(foldedQuery, ignoreCase = true) ||
                foldDiacritics(album).contains(foldedQuery, ignoreCase = true)
        }
    }
}
