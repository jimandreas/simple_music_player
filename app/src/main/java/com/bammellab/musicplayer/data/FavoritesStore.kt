package com.bammellab.musicplayer.data

import android.content.Context
import android.content.SharedPreferences

/**
 * Persists favorited tracks and their notes in SharedPreferences.
 *
 * Keyed by "folderPath/displayName" rather than the MediaStore content URI,
 * because MediaStore _ID values are not stable across rescans.
 *
 * Serialization lives in pure companion functions (Android-free) so it can be
 * unit tested on the JVM, mirroring the AudioFile parsing helpers.
 */
class FavoritesStore(context: Context) {

    private val prefs: SharedPreferences = context.getSharedPreferences(
        PREFS_NAME, Context.MODE_PRIVATE
    )

    private val favorites: MutableMap<String, String> =
        decode(prefs.getString(KEY_FAVORITES, "") ?: "").toMutableMap()

    fun all(): Map<String, String> = favorites.toMap()

    fun contains(key: String): Boolean = favorites.containsKey(key)

    fun set(key: String, note: String) {
        favorites[key] = sanitizeNote(note)
        saveState()
    }

    fun remove(key: String) {
        favorites.remove(key)
        saveState()
    }

    private fun saveState() {
        prefs.edit()
            .putString(KEY_FAVORITES, encode(favorites))
            .apply()
    }

    companion object {
        private const val PREFS_NAME = "favorites_store"
        private const val KEY_FAVORITES = "favorites"

        // ASCII record/unit separators: safe because sanitizeNote strips them
        // and file paths never contain them, so no escaping is needed.
        private val RECORD_SEP: Char = 30.toChar() // ASCII Record Separator (U+001E)
        private val FIELD_SEP: Char = 31.toChar()  // ASCII Unit Separator (U+001F)

        /** Durable identity for a track: survives MediaStore rescans, unlike the _ID URI. */
        fun keyFor(folderPath: String, displayName: String): String = "$folderPath/$displayName"

        /** Splits a favorite key back into (folderPath, displayName) at the last '/'. */
        fun splitKey(key: String): Pair<String, String> {
            val slash = key.lastIndexOf('/')
            if (slash < 0) return "" to key
            return key.substring(0, slash) to key.substring(slash + 1)
        }

        /** Notes are single-line free text; strip separators and line breaks (paste defense). */
        fun sanitizeNote(note: String): String =
            note.filterNot { it == RECORD_SEP || it == FIELD_SEP || it == '\n' || it == '\r' }.trim()

        fun encode(favorites: Map<String, String>): String =
            favorites.entries.joinToString(RECORD_SEP.toString()) { "${it.key}$FIELD_SEP${it.value}" }

        fun decode(encoded: String): Map<String, String> {
            if (encoded.isEmpty()) return emptyMap()
            return encoded.split(RECORD_SEP)
                .filter { it.isNotEmpty() }
                .associate { record ->
                    val parts = record.split(FIELD_SEP, limit = 2)
                    parts[0] to parts.getOrElse(1) { "" }
                }
        }
    }
}
