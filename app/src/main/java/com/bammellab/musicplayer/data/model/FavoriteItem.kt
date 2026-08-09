package com.bammellab.musicplayer.data.model

/**
 * A favorited track resolved against the loaded library: the persistent favorite
 * key, its user note ("" when none), and the track/folder pair for display and
 * playback via the singles-playback path.
 */
data class FavoriteItem(
    val key: String,
    val note: String,
    val item: SingleTrackItem
)
