package com.worldradio.auto.media

import android.app.Application
import android.os.Looper
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.SimpleBasePlayer
import androidx.media3.exoplayer.ExoPlayer
import androidx.test.core.app.ApplicationProvider
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ResumableRadioPlayerTest {

    private class TrackingDelegatePlayer : SimpleBasePlayer(Looper.getMainLooper()) {
        var prepareCalls = 0
        var playCalls = 0
        var setPlayWhenReadyTrueCalls = 0
        var fakePlaybackState = STATE_IDLE
        var fakePlayWhenReady = false
        var fakeError: PlaybackException? = null
        var fakeItems: List<MediaItem> = emptyList()
        var fakeCurrentIndex = 0
        var fakeShuffle = false

        override fun getState(): State {
            val playlist = fakeItems.mapIndexed { idx, item ->
                MediaItemData.Builder("item_$idx")
                    .setMediaItem(item)
                    .setIsDynamic(true)
                    .build()
            }
            val commands = Player.Commands.Builder()
                .addAll(
                    COMMAND_PLAY_PAUSE,
                    COMMAND_PREPARE,
                    COMMAND_STOP,
                    COMMAND_SET_SHUFFLE_MODE,
                    COMMAND_SET_REPEAT_MODE,
                    COMMAND_GET_CURRENT_MEDIA_ITEM,
                    COMMAND_GET_TIMELINE,
                    COMMAND_GET_METADATA,
                    COMMAND_CHANGE_MEDIA_ITEMS
                )
                .apply {
                    if (fakeItems.size > 1) {
                        addAll(
                            COMMAND_SEEK_TO_NEXT,
                            COMMAND_SEEK_TO_NEXT_MEDIA_ITEM,
                            COMMAND_SEEK_TO_PREVIOUS,
                            COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM,
                            COMMAND_SEEK_TO_MEDIA_ITEM
                        )
                    }
                }
                .build()
            return State.Builder()
                .setAvailableCommands(commands)
                .setPlaybackState(fakePlaybackState)
                .setPlayWhenReady(fakePlayWhenReady, PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST)
                .setPlayerError(fakeError)
                .setShuffleModeEnabled(fakeShuffle)
                .setRepeatMode(REPEAT_MODE_ALL)
                .setPlaylist(playlist)
                .setCurrentMediaItemIndex(
                    if (playlist.isEmpty()) C.INDEX_UNSET else fakeCurrentIndex.coerceIn(0, playlist.lastIndex)
                )
                .build()
        }

        fun simulateError(error: PlaybackException) {
            fakeError = error
            invalidateState()
        }

        override fun handlePrepare(): ListenableFuture<*> {
            prepareCalls++
            fakeError = null
            fakePlaybackState = STATE_BUFFERING
            invalidateState()
            return Futures.immediateVoidFuture()
        }

        override fun handleSetPlayWhenReady(playWhenReady: Boolean): ListenableFuture<*> {
            if (playWhenReady) {
                setPlayWhenReadyTrueCalls++
                if (fakePlaybackState == STATE_IDLE && fakeItems.isNotEmpty()) {
                    // Forwarded play() / setPlayWhenReady(true) calls prepare() before play()
                }
            }
            fakePlayWhenReady = playWhenReady
            invalidateState()
            return Futures.immediateVoidFuture()
        }

        override fun handleSetMediaItems(
            mediaItems: MutableList<MediaItem>,
            startIndex: Int,
            startPositionMs: Long
        ): ListenableFuture<*> {
            fakeItems = mediaItems.toList()
            fakeCurrentIndex = startIndex.coerceAtLeast(0)
            invalidateState()
            return Futures.immediateVoidFuture()
        }
    }

    private fun testItem(id: String): MediaItem = MediaItem.Builder()
        .setMediaId("[TAB_POPULAR]||$id")
        .setUri("https://stream.example.com/$id")
        .build()

    @Test
    fun coldResume_exposesReadyPausedWithoutPreparingDelegate_thenPreparesOnPlay() {
        val delegate = TrackingDelegatePlayer()
        delegate.setMediaItems(mutableListOf(testItem("s1"), testItem("s2")), 0, C.TIME_UNSET)
        shadowOf(Looper.getMainLooper()).idle()

        val resumable = ResumableRadioPlayer(delegate)
        assertTrue(resumable.enterColdResumeState())

        // Delegate stays IDLE with zero prepare calls, while ResumableRadioPlayer reports READY (paused)
        assertEquals(Player.STATE_IDLE, delegate.playbackState)
        assertEquals(0, delegate.prepareCalls)
        assertEquals(Player.STATE_READY, resumable.playbackState)
        assertFalse(resumable.playWhenReady)
        assertFalse(resumable.isPlaying)
        assertFalse(resumable.isLoading)
        assertTrue(resumable.availableCommands.contains(Player.COMMAND_PLAY_PAUSE))
        assertTrue(resumable.availableCommands.contains(Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM))
        assertTrue(resumable.availableCommands.contains(Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM))

        // Pressing Play exits cold resume and calls both prepare() and play()
        resumable.play()
        shadowOf(Looper.getMainLooper()).idle()

        assertFalse(resumable.isAwaitingColdResume)
        assertEquals(1, delegate.prepareCalls)
        assertEquals(1, delegate.setPlayWhenReadyTrueCalls)
        assertEquals(Player.STATE_BUFFERING, resumable.playbackState)
    }

    @Test
    fun coldResume_declinedWhenQueueIsEmpty() {
        val delegate = TrackingDelegatePlayer()
        val resumable = ResumableRadioPlayer(delegate)
        assertFalse(resumable.enterColdResumeState())
        assertEquals(Player.STATE_IDLE, resumable.playbackState)
    }

    @Test
    fun offlineErrorThenPlay_retriesPrepareAndClearsError() {
        val delegate = TrackingDelegatePlayer()
        delegate.setMediaItems(mutableListOf(testItem("s1")), 0, C.TIME_UNSET)
        delegate.simulateError(
            PlaybackException("Offline", null, PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED)
        )
        shadowOf(Looper.getMainLooper()).idle()

        val resumable = ResumableRadioPlayer(delegate)
        assertFalse(resumable.enterColdResumeState())
        assertEquals(Player.STATE_IDLE, resumable.playbackState)

        resumable.setPlayWhenReady(true)
        shadowOf(Looper.getMainLooper()).idle()

        assertEquals(1, delegate.prepareCalls)
        assertEquals(1, delegate.setPlayWhenReadyTrueCalls)
        assertEquals(Player.STATE_BUFFERING, resumable.playbackState)
    }

    @Test
    fun realExoPlayer_restoresIdleQueueAndTransitionsNextWhilePaused() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val exoPlayer = ExoPlayer.Builder(app).build()
        try {
            exoPlayer.repeatMode = Player.REPEAT_MODE_ALL
            exoPlayer.setMediaItems(listOf(testItem("s1"), testItem("s2")), 0, C.TIME_UNSET)

            val resumable = ResumableRadioPlayer(exoPlayer)
            assertTrue(resumable.enterColdResumeState())
            assertEquals(Player.STATE_IDLE, exoPlayer.playbackState)
            assertEquals(Player.STATE_READY, resumable.playbackState)
            assertFalse(resumable.playWhenReady)
            assertEquals("[TAB_POPULAR]||s1", resumable.currentMediaItem?.mediaId)

            // Next/Previous navigation works on paused cold-resumed queue without network calls
            resumable.seekToNextMediaItem()
            assertEquals("[TAB_POPULAR]||s2", resumable.currentMediaItem?.mediaId)
            assertEquals(Player.STATE_READY, resumable.playbackState)
        } finally {
            exoPlayer.release()
        }
    }

    @Test
    fun offlineGate_keepsColdResumeReadyPausedAndCancelsOnPause() {
        val delegate = TrackingDelegatePlayer()
        delegate.setMediaItems(mutableListOf(testItem("s1")), 0, C.TIME_UNSET)
        shadowOf(Looper.getMainLooper()).idle()

        var stopCallbacks = 0
        val resumable = ResumableRadioPlayer(
            delegate = delegate,
            onBeforePlay = { false },
            onPlaybackStoppedByUser = { stopCallbacks++ }
        )
        assertTrue(resumable.enterColdResumeState())

        resumable.play()
        shadowOf(Looper.getMainLooper()).idle()

        // Did not call prepare/play while offline gate blocked; stays cleanly paused
        assertEquals(0, delegate.prepareCalls)
        assertEquals(0, delegate.setPlayWhenReadyTrueCalls)
        assertTrue(resumable.isAwaitingColdResume)
        assertEquals(Player.STATE_READY, resumable.playbackState)

        resumable.pause()
        assertEquals(1, stopCallbacks)
    }
}
