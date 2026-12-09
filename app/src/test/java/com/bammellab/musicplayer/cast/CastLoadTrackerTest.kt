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

import com.bammellab.musicplayer.cast.CastLoadTracker.StatusDecision
import com.google.common.truth.Truth.assertThat
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test

/**
 * Unit tests for [CastLoadTracker], the pure state machine that prevents duplicate
 * IDLE_REASON_FINISHED cascades and superseded load() error callbacks on Chromecast.
 */
class CastLoadTrackerTest {

    @Test
    @DisplayName("Duplicate IDLE_REASON_FINISHED callbacks fire completion only once")
    fun duplicateFinishedFiresOnlyOnce() {
        val tracker = CastLoadTracker()
        val url1 = "http://192.168.1.10:8080/audio/tok/track1"
        tracker.onLoadStarted(url1)

        // Track 1 enters PLAYING with mediaSessionId = 10
        val playing = tracker.onStatusUpdate(
            mediaSessionId = 10L,
            contentId = url1,
            isIdle = false,
            isFinished = false,
            isError = false,
            isActivePlaybackState = true
        )
        assertThat(playing.decision).isEqualTo(StatusDecision.UPDATE_STATE)

        // Track 1 finishes — first FINISHED is accepted
        val firstFinish = tracker.onStatusUpdate(
            mediaSessionId = 10L,
            contentId = url1,
            isIdle = true,
            isFinished = true,
            isError = false,
            isActivePlaybackState = false
        )
        assertThat(firstFinish.decision).isEqualTo(StatusDecision.TRACK_FINISHED)

        // Repeated status ticks (e.g. from keepAlive requestStatus or SDK rebroadcast) are ignored
        val secondFinish = tracker.onStatusUpdate(
            mediaSessionId = 10L,
            contentId = null,
            isIdle = true,
            isFinished = true,
            isError = false,
            isActivePlaybackState = false
        )
        assertThat(secondFinish.decision).isEqualTo(StatusDecision.IGNORE_STALE)
    }

    @Test
    @DisplayName("Stale FINISHED from track 1 while track 2 is loading does not trigger track 3")
    fun staleFinishedDuringNextTrackLoadIsIgnored() {
        val tracker = CastLoadTracker()
        val url1 = "http://192.168.1.10:8080/audio/tok/track1"
        val url2 = "http://192.168.1.10:8080/audio/tok/track2"

        tracker.onLoadStarted(url1)
        tracker.onStatusUpdate(10L, url1, isIdle = false, isFinished = false, isError = false, isActivePlaybackState = true)

        // Track 1 finishes -> ViewModel starts loading Track 2
        val finish1 = tracker.onStatusUpdate(10L, url1, isIdle = true, isFinished = true, isError = false, isActivePlaybackState = false)
        assertThat(finish1.decision).isEqualTo(StatusDecision.TRACK_FINISHED)

        val gen2 = tracker.onLoadStarted(url2)
        assertThat(tracker.isLoadInFlight).isTrue()

        // Stale FINISHED for sessionId 10 arrives while Track 2 is still loading (with or without contentId)
        assertThat(
            tracker.onStatusUpdate(10L, null, isIdle = true, isFinished = true, isError = false, isActivePlaybackState = false).decision
        ).isEqualTo(StatusDecision.IGNORE_STALE)
        assertThat(
            tracker.onStatusUpdate(10L, url1, isIdle = true, isFinished = true, isError = false, isActivePlaybackState = false).decision
        ).isEqualTo(StatusDecision.IGNORE_STALE)

        // Even after load() result succeeds, a late sessionId 10 FINISHED must still be ignored
        assertThat(tracker.onLoadSucceeded(gen2)).isTrue()
        assertThat(
            tracker.onStatusUpdate(10L, null, isIdle = true, isFinished = true, isError = false, isActivePlaybackState = false).decision
        ).isEqualTo(StatusDecision.IGNORE_STALE)

        // Track 2 begins playing on sessionId 11 and later completes normally
        assertThat(
            tracker.onStatusUpdate(11L, url2, isIdle = false, isFinished = false, isError = false, isActivePlaybackState = true).decision
        ).isEqualTo(StatusDecision.UPDATE_STATE)
        assertThat(
            tracker.onStatusUpdate(11L, url2, isIdle = true, isFinished = true, isError = false, isActivePlaybackState = false).decision
        ).isEqualTo(StatusDecision.TRACK_FINISHED)
    }

    @Test
    @DisplayName("Superseded load() failure callbacks (REPLACED/CANCELED) are ignored")
    fun supersededLoadFailureIgnored() {
        val tracker = CastLoadTracker()
        val gen1 = tracker.onLoadStarted("http://192.168.1.10:8080/audio/tok/track1")
        val gen2 = tracker.onLoadStarted("http://192.168.1.10:8080/audio/tok/track2")

        // Track 1's load fails because Track 2 replaced it
        assertThat(tracker.onLoadFailed(gen1)).isFalse()
        assertThat(tracker.isLoadInFlight).isTrue()

        // Track 2's load failure IS reported, and only once
        assertThat(tracker.onLoadFailed(gen2)).isTrue()
        assertThat(tracker.onLoadFailed(gen2)).isFalse()
        assertThat(tracker.onMediaError()).isFalse()
    }

    @Test
    @DisplayName("Transient IDLE_REASON_INTERRUPTED while manually skipping is ignored")
    fun manualSkipInterruptedIdleIgnored() {
        val tracker = CastLoadTracker()
        val url1 = "http://192.168.1.10:8080/audio/tok/track1"
        val url2 = "http://192.168.1.10:8080/audio/tok/track2"

        tracker.onLoadStarted(url1)
        tracker.onStatusUpdate(20L, url1, isIdle = false, isFinished = false, isError = false, isActivePlaybackState = true)

        // User taps Next -> load track 2
        tracker.onLoadStarted(url2)

        // Receiver emits IDLE + INTERRUPTED for sessionId 20
        val interrupted = tracker.onStatusUpdate(
            mediaSessionId = 20L,
            contentId = null,
            isIdle = true,
            isFinished = false,
            isError = false,
            isActivePlaybackState = false
        )
        assertThat(interrupted.decision).isEqualTo(StatusDecision.IGNORE_STALE)
    }

    @Test
    @DisplayName("IDLE_REASON_ERROR on the active load fires TRACK_ERROR once and deduplicates onMediaError")
    fun activeTrackErrorReportedOnce() {
        val tracker = CastLoadTracker()
        val url = "http://192.168.1.10:8080/audio/tok/badtrack"
        val gen = tracker.onLoadStarted(url)

        val err = tracker.onStatusUpdate(
            mediaSessionId = 30L,
            contentId = url,
            isIdle = true,
            isFinished = false,
            isError = true,
            isActivePlaybackState = false
        )
        assertThat(err.decision).isEqualTo(StatusDecision.TRACK_ERROR)

        // Follow-up onMediaError / loadFailed for the same generation must not double-fire
        assertThat(tracker.onMediaError()).isFalse()
        assertThat(tracker.onLoadFailed(gen)).isFalse()
    }

    @Test
    @DisplayName("onStoppedOrReleased ignores all subsequent receiver statuses until next load")
    fun stoppedIgnoresSubsequentStatuses() {
        val tracker = CastLoadTracker()
        val url = "http://192.168.1.10:8080/audio/tok/track1"
        tracker.onLoadStarted(url)
        tracker.onStatusUpdate(40L, url, isIdle = false, isFinished = false, isError = false, isActivePlaybackState = true)

        tracker.onStoppedOrReleased()

        val afterStop = tracker.onStatusUpdate(
            mediaSessionId = 40L,
            contentId = url,
            isIdle = true,
            isFinished = true,
            isError = false,
            isActivePlaybackState = false
        )
        assertThat(afterStop.decision).isEqualTo(StatusDecision.IGNORE_STALE)
    }

    @Test
    @DisplayName("Unconfirmed FINISHED with missing sessionId and contentId is ignored before active playback")
    fun unconfirmedFinishedWithoutIdsIgnored() {
        val tracker = CastLoadTracker()
        val url = "http://192.168.1.10:8080/audio/tok/track2"
        val gen = tracker.onLoadStarted(url)
        assertThat(tracker.onLoadSucceeded(gen)).isTrue()

        // No active playback seen yet, and status carries neither sessionId nor contentId
        val stale = tracker.onStatusUpdate(
            mediaSessionId = 0L,
            contentId = null,
            isIdle = true,
            isFinished = true,
            isError = false,
            isActivePlaybackState = false
        )
        assertThat(stale.decision).isEqualTo(StatusDecision.IGNORE_STALE)
    }
}
