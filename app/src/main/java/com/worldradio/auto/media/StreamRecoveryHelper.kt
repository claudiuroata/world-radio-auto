package com.worldradio.auto.media

import androidx.media3.common.PlaybackException

object StreamRecoveryHelper {

    private val RETRY_DELAYS_MS = longArrayOf(4_000L, 8_000L, 15_000L, 25_000L)

    fun isRecoverableNetworkError(error: PlaybackException): Boolean {
        return error.errorCode in 2000..2099 ||
            error.errorCode == PlaybackException.ERROR_CODE_TIMEOUT
    }

    fun nextRetryDelayMs(attemptIndex: Int): Long? {
        if (attemptIndex < 0 || attemptIndex >= RETRY_DELAYS_MS.size) return null
        return RETRY_DELAYS_MS[attemptIndex]
    }

    fun shouldAutoPlayOnCarConnect(
        autoPlayEnabled: Boolean,
        hasQueueItems: Boolean,
        isAlreadyPlaying: Boolean,
        userPausedExplicitly: Boolean,
        audioModeNormal: Boolean,
        otherMusicActive: Boolean,
        alreadyTriggeredForSession: Boolean
    ): Boolean {
        return autoPlayEnabled &&
            hasQueueItems &&
            !isAlreadyPlaying &&
            !userPausedExplicitly &&
            audioModeNormal &&
            !otherMusicActive &&
            !alreadyTriggeredForSession
    }
}
