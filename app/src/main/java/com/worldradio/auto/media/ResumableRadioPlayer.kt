package com.worldradio.auto.media

import androidx.annotation.OptIn
import androidx.media3.common.ForwardingPlayer
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi

/**
 * Wraps [ExoPlayer] so a queue restored from disk at cold startup reports [Player.STATE_READY]
 * (paused) instead of [Player.STATE_IDLE] ([android.support.v4.media.session.PlaybackStateCompat.STATE_NONE]).
 *
 * This lets Android Auto's Coolwalk media card show the last station with enabled Play/Prev/Next
 * controls immediately on car connect without opening a network stream in an offline garage, and
 * seamlessly triggers [prepare] when playback or navigation begins.
 */
@OptIn(UnstableApi::class)
internal class ResumableRadioPlayer(
    delegate: Player,
    private val onBeforePlay: () -> Boolean = { true },
    private val onPlaybackStoppedByUser: () -> Unit = {}
) : ForwardingPlayer(delegate) {

    @Volatile
    var isAwaitingColdResume: Boolean = false
        private set

    fun enterColdResumeState(): Boolean {
        val eligible = super.getMediaItemCount() > 0 &&
            super.getPlaybackState() == Player.STATE_IDLE &&
            !super.getPlayWhenReady() &&
            super.getPlayerError() == null
        isAwaitingColdResume = eligible
        return eligible
    }

    fun clearColdResumeState() {
        isAwaitingColdResume = false
    }

    private fun isColdResumeActive(): Boolean =
        isAwaitingColdResume &&
            super.getMediaItemCount() > 0 &&
            super.getPlaybackState() == Player.STATE_IDLE &&
            !super.getPlayWhenReady() &&
            super.getPlayerError() == null

    override fun getPlaybackState(): Int {
        return if (isColdResumeActive()) {
            Player.STATE_READY
        } else {
            super.getPlaybackState()
        }
    }

    override fun isLoading(): Boolean {
        return if (isColdResumeActive()) false else super.isLoading()
    }

    override fun getAvailableCommands(): Player.Commands {
        val base = super.getAvailableCommands()
        if (!isColdResumeActive()) return base
        val builder = base.buildUpon()
            .add(Player.COMMAND_PLAY_PAUSE)
            .add(Player.COMMAND_PREPARE)
            .add(Player.COMMAND_GET_CURRENT_MEDIA_ITEM)
            .add(Player.COMMAND_GET_TIMELINE)
            .add(Player.COMMAND_GET_METADATA)
            .add(Player.COMMAND_SET_SHUFFLE_MODE)
            .add(Player.COMMAND_SET_REPEAT_MODE)
            .add(Player.COMMAND_SEEK_TO_DEFAULT_POSITION)
        if (super.getMediaItemCount() > 1) {
            builder
                .add(Player.COMMAND_SEEK_TO_NEXT)
                .add(Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM)
                .add(Player.COMMAND_SEEK_TO_PREVIOUS)
                .add(Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM)
                .add(Player.COMMAND_SEEK_TO_MEDIA_ITEM)
        }
        return builder.build()
    }

    override fun prepare() {
        isAwaitingColdResume = false
        super.prepare()
    }

    override fun play() {
        if (!onBeforePlay()) {
            return
        }
        val needsPrepare = isAwaitingColdResume ||
            super.getPlaybackState() == Player.STATE_IDLE ||
            super.getPlayerError() != null
        isAwaitingColdResume = false
        if (needsPrepare) {
            super.prepare()
        }
        super.play()
    }

    override fun pause() {
        onPlaybackStoppedByUser()
        super.pause()
    }

    override fun setPlayWhenReady(playWhenReady: Boolean) {
        if (playWhenReady) {
            if (!onBeforePlay()) {
                return
            }
            val needsPrepare = isAwaitingColdResume ||
                super.getPlaybackState() == Player.STATE_IDLE ||
                super.getPlayerError() != null
            isAwaitingColdResume = false
            if (needsPrepare) {
                super.prepare()
            }
        } else {
            onPlaybackStoppedByUser()
        }
        super.setPlayWhenReady(playWhenReady)
    }

    override fun stop() {
        onPlaybackStoppedByUser()
        isAwaitingColdResume = false
        super.stop()
    }

    override fun clearMediaItems() {
        isAwaitingColdResume = false
        super.clearMediaItems()
    }

    override fun setMediaItem(mediaItem: MediaItem) {
        isAwaitingColdResume = false
        super.setMediaItem(mediaItem)
    }

    override fun setMediaItem(mediaItem: MediaItem, startPositionMs: Long) {
        isAwaitingColdResume = false
        super.setMediaItem(mediaItem, startPositionMs)
    }

    override fun setMediaItem(mediaItem: MediaItem, resetPosition: Boolean) {
        isAwaitingColdResume = false
        super.setMediaItem(mediaItem, resetPosition)
    }

    override fun setMediaItems(mediaItems: List<MediaItem>) {
        isAwaitingColdResume = false
        super.setMediaItems(mediaItems)
    }

    override fun setMediaItems(mediaItems: List<MediaItem>, resetPosition: Boolean) {
        isAwaitingColdResume = false
        super.setMediaItems(mediaItems, resetPosition)
    }

    override fun setMediaItems(mediaItems: List<MediaItem>, startIndex: Int, startPositionMs: Long) {
        isAwaitingColdResume = false
        super.setMediaItems(mediaItems, startIndex, startPositionMs)
    }
}
