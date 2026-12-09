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

package com.bammellab.musicplayer.cast

import com.bammellab.musicplayer.cast.AudioStreamServer.ByteRangeResult
import com.google.common.truth.Truth.assertThat
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import java.io.ByteArrayInputStream
import java.io.InputStream

/**
 * Tests for the pure HTTP byte-range parser and stream-skipping helpers on
 * [AudioStreamServer]'s companion. Kept Android-free for plain JVM unit testing.
 */
class AudioStreamServerRangeTest {

    @Test
    @DisplayName("Standard closed byte range parses accurately")
    fun closedRange() {
        val result = AudioStreamServer.parseByteRange("bytes=0-1023", fileSize = 4096)
        assertThat(result).isEqualTo(ByteRangeResult.Valid(0L, 1023L))
        assertThat((result as ByteRangeResult.Valid).length).isEqualTo(1024L)
    }

    @Test
    @DisplayName("Open-ended byte range extends to end of file")
    fun openEndedRange() {
        val result = AudioStreamServer.parseByteRange("bytes=500-", fileSize = 1000)
        assertThat(result).isEqualTo(ByteRangeResult.Valid(500L, 999L))
        assertThat((result as ByteRangeResult.Valid).length).isEqualTo(500L)
    }

    @Test
    @DisplayName("End past EOF is clamped to fileSize - 1")
    fun endClampedToFileSize() {
        val result = AudioStreamServer.parseByteRange("bytes=0-999999", fileSize = 1000)
        assertThat(result).isEqualTo(ByteRangeResult.Valid(0L, 999L))
    }

    @Test
    @DisplayName("Suffix byte range resolves to the last N bytes")
    fun suffixRange() {
        val result = AudioStreamServer.parseByteRange("bytes=-256", fileSize = 1000)
        assertThat(result).isEqualTo(ByteRangeResult.Valid(744L, 999L))

        // Suffix larger than fileSize clamps start to 0
        val oversized = AudioStreamServer.parseByteRange("bytes=-5000", fileSize = 1000)
        assertThat(oversized).isEqualTo(ByteRangeResult.Valid(0L, 999L))
    }

    @Test
    @DisplayName("Out-of-bounds, inverted, and zero-suffix ranges are unsatisfiable (416)")
    fun unsatisfiableRanges() {
        assertThat(AudioStreamServer.parseByteRange("bytes=1000-", fileSize = 1000))
            .isEqualTo(ByteRangeResult.Unsatisfiable)
        assertThat(AudioStreamServer.parseByteRange("bytes=500-100", fileSize = 1000))
            .isEqualTo(ByteRangeResult.Unsatisfiable)
        assertThat(AudioStreamServer.parseByteRange("bytes=-0", fileSize = 1000))
            .isEqualTo(ByteRangeResult.Unsatisfiable)
        assertThat(AudioStreamServer.parseByteRange("bytes=0-10", fileSize = 0))
            .isEqualTo(ByteRangeResult.Unsatisfiable)
    }

    @Test
    @DisplayName("Multi-range header uses the first range spec cleanly")
    fun multiRangeUsesFirstSpec() {
        val result = AudioStreamServer.parseByteRange("bytes=0-99, 200-299", fileSize = 1000)
        assertThat(result).isEqualTo(ByteRangeResult.Valid(0L, 99L))
    }

    @Test
    @DisplayName("Malformed range headers return Malformed")
    fun malformedRangeHeaders() {
        assertThat(AudioStreamServer.parseByteRange("items=0-10", fileSize = 1000))
            .isEqualTo(ByteRangeResult.Malformed)
        assertThat(AudioStreamServer.parseByteRange("bytes=abc-def", fileSize = 1000))
            .isEqualTo(ByteRangeResult.Malformed)
        assertThat(AudioStreamServer.parseByteRange("bytes=100", fileSize = 1000))
            .isEqualTo(ByteRangeResult.Malformed)
    }

    @Test
    @DisplayName("skipFully advances to exact offset even when InputStream.skip returns 0")
    fun skipFullyFallsBackToReadWhenSkipReturnsZero() {
        val data = ByteArray(100) { it.toByte() }
        val stubbornStream = object : InputStream() {
            private val delegate = ByteArrayInputStream(data)
            override fun read(): Int = delegate.read()
            override fun read(b: ByteArray, off: Int, len: Int): Int = delegate.read(b, off, minOf(len, 7))
            override fun skip(n: Long): Long = 0L // Always declines to skip
        }

        val skipped = AudioStreamServer.skipFully(stubbornStream, 42L)
        assertThat(skipped).isEqualTo(42L)
        assertThat(stubbornStream.read()).isEqualTo(42)
    }

    @Test
    @DisplayName("skipFully returns actual bytes available if stream hits EOF early")
    fun skipFullyStopsAtEof() {
        val stream = ByteArrayInputStream(ByteArray(10))
        val skipped = AudioStreamServer.skipFully(stream, 50L)
        assertThat(skipped).isEqualTo(10L)
    }
}
