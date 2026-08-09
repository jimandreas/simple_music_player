/*
 *  Copyright 2026 Bammellab / James Andreas
 *  Licensed under the Apache License, Version 2.0 (the "License");
 *  you may not use this file except in compliance with the License.
 *  You may obtain a copy of the License at
 *       http://www.apache.org/licenses/LICENSE-2.0
 *  Unless required by applicable law or agreed to in writing, software
 *  distributed under the License is distributed on an "AS IS" BASIS,
 *  WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 *  See the License for the specific language governing permissions and
 *  limitations under the License
 */

package com.bammellab.musicplayer.data

import com.google.common.truth.Truth.assertThat
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test

/**
 * Tests for the pure favorites serialization helpers on [FavoritesStore]'s companion.
 * Kept Android-free (no SharedPreferences) since this repo has no Robolectric/Mockito,
 * so the store itself can't be constructed in a plain JVM unit test.
 */
class FavoritesStoreCodecTest {

    private val recordSep = 30.toChar()
    private val fieldSep = 31.toChar()

    @Test
    @DisplayName("Empty map encodes to empty string and back")
    fun emptyMapRoundTrip() {
        assertThat(FavoritesStore.encode(emptyMap())).isEmpty()
        assertThat(FavoritesStore.decode("")).isEmpty()
    }

    @Test
    @DisplayName("Single entry with empty note round-trips")
    fun singleEntryEmptyNoteRoundTrip() {
        val favorites = mapOf("/storage/emulated/0/Music/song.mp3" to "")
        val decoded = FavoritesStore.decode(FavoritesStore.encode(favorites))
        assertThat(decoded).isEqualTo(favorites)
    }

    @Test
    @DisplayName("Multiple entries with notes round-trip")
    fun multipleEntriesRoundTrip() {
        val favorites = mapOf(
            "/storage/emulated/0/Music/a.mp3" to "great bassline",
            "/storage/emulated/0/Music/b.mp3" to "",
            "/storage/1234-5678/dance/c.flac" to "wedding playlist"
        )
        val decoded = FavoritesStore.decode(FavoritesStore.encode(favorites))
        assertThat(decoded).isEqualTo(favorites)
    }

    @Test
    @DisplayName("Notes with commas, equals signs, quotes, and unicode survive round-trip")
    fun trickyNotesRoundTrip() {
        val favorites = mapOf(
            "/music/a.mp3" to "loud, proud, = \"the best\"",
            "/music/b.mp3" to "日本語のメモ • émotions"
        )
        val decoded = FavoritesStore.decode(FavoritesStore.encode(favorites))
        assertThat(decoded).isEqualTo(favorites)
    }

    @Test
    @DisplayName("sanitizeNote strips separators and line breaks, and trims")
    fun sanitizeNoteStripsUnsafeCharacters() {
        val dirty = "  a${recordSep}b${fieldSep}c\nd\re  "
        assertThat(FavoritesStore.sanitizeNote(dirty)).isEqualTo("abcde")
        assertThat(FavoritesStore.sanitizeNote("clean note")).isEqualTo("clean note")
    }

    @Test
    @DisplayName("Record without a field separator decodes with an empty note")
    fun recordWithoutFieldSeparatorDecodes() {
        assertThat(FavoritesStore.decode("/music/a.mp3"))
            .isEqualTo(mapOf("/music/a.mp3" to ""))
    }

    @Test
    @DisplayName("Blank records are skipped when decoding")
    fun blankRecordsSkipped() {
        val encoded = "/music/a.mp3${fieldSep}note$recordSep$recordSep"
        assertThat(FavoritesStore.decode(encoded))
            .isEqualTo(mapOf("/music/a.mp3" to "note"))
    }

    @Test
    @DisplayName("keyFor and splitKey round-trip, splitting at the last slash")
    fun keyRoundTrip() {
        val key = FavoritesStore.keyFor("/storage/emulated/0/Music/dance", "Artist - Song.mp3")
        assertThat(key).isEqualTo("/storage/emulated/0/Music/dance/Artist - Song.mp3")

        val (folderPath, displayName) = FavoritesStore.splitKey(key)
        assertThat(folderPath).isEqualTo("/storage/emulated/0/Music/dance")
        assertThat(displayName).isEqualTo("Artist - Song.mp3")
    }

    @Test
    @DisplayName("splitKey with no slash treats the whole key as the display name")
    fun splitKeyNoSlash() {
        val (folderPath, displayName) = FavoritesStore.splitKey("orphan.mp3")
        assertThat(folderPath).isEmpty()
        assertThat(displayName).isEqualTo("orphan.mp3")
    }
}
