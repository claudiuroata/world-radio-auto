package com.worldradio.auto.media

import android.app.Application
import androidx.media3.common.PlaybackException
import androidx.test.core.app.ApplicationProvider
import com.worldradio.auto.data.local.AppPreferences
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class StreamRecoveryHelperTest {

    @Test
    fun isRecoverableNetworkError_matchesIoAndTimeoutErrorsOnly() {
        val ioFailed = PlaybackException("fail", null, PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED)
        val ioTimeout = PlaybackException("timeout", null, PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT)
        val ioBadHttp = PlaybackException("http", null, PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS)
        val genericTimeout = PlaybackException("t", null, PlaybackException.ERROR_CODE_TIMEOUT)
        val decoderFailed = PlaybackException("codec", null, PlaybackException.ERROR_CODE_DECODER_INIT_FAILED)

        assertTrue(StreamRecoveryHelper.isRecoverableNetworkError(ioFailed))
        assertTrue(StreamRecoveryHelper.isRecoverableNetworkError(ioTimeout))
        assertTrue(StreamRecoveryHelper.isRecoverableNetworkError(ioBadHttp))
        assertTrue(StreamRecoveryHelper.isRecoverableNetworkError(genericTimeout))
        assertFalse(StreamRecoveryHelper.isRecoverableNetworkError(decoderFailed))
    }

    @Test
    fun nextRetryDelayMs_returnsBoundedBackoffAndStopsAfterMaxAttempts() {
        assertEquals(4_000L, StreamRecoveryHelper.nextRetryDelayMs(0))
        assertEquals(8_000L, StreamRecoveryHelper.nextRetryDelayMs(1))
        assertEquals(15_000L, StreamRecoveryHelper.nextRetryDelayMs(2))
        assertEquals(25_000L, StreamRecoveryHelper.nextRetryDelayMs(3))
        assertNull(StreamRecoveryHelper.nextRetryDelayMs(4))
        assertNull(StreamRecoveryHelper.nextRetryDelayMs(-1))
    }

    @Test
    fun shouldAutoPlayOnCarConnect_respectsAllSafetyGuards() {
        assertTrue(
            StreamRecoveryHelper.shouldAutoPlayOnCarConnect(
                autoPlayEnabled = true,
                hasQueueItems = true,
                isAlreadyPlaying = false,
                userPausedExplicitly = false,
                audioModeNormal = true,
                otherMusicActive = false,
                alreadyTriggeredForSession = false
            )
        )
        assertFalse(
            StreamRecoveryHelper.shouldAutoPlayOnCarConnect(
                autoPlayEnabled = false,
                hasQueueItems = true,
                isAlreadyPlaying = false,
                userPausedExplicitly = false,
                audioModeNormal = true,
                otherMusicActive = false,
                alreadyTriggeredForSession = false
            )
        )
        assertFalse(
            StreamRecoveryHelper.shouldAutoPlayOnCarConnect(
                autoPlayEnabled = true,
                hasQueueItems = true,
                isAlreadyPlaying = false,
                userPausedExplicitly = false,
                audioModeNormal = true,
                otherMusicActive = true,
                alreadyTriggeredForSession = false
            )
        )
        assertFalse(
            StreamRecoveryHelper.shouldAutoPlayOnCarConnect(
                autoPlayEnabled = true,
                hasQueueItems = true,
                isAlreadyPlaying = false,
                userPausedExplicitly = true,
                audioModeNormal = true,
                otherMusicActive = false,
                alreadyTriggeredForSession = false
            )
        )
        assertFalse(
            StreamRecoveryHelper.shouldAutoPlayOnCarConnect(
                autoPlayEnabled = true,
                hasQueueItems = true,
                isAlreadyPlaying = false,
                userPausedExplicitly = false,
                audioModeNormal = true,
                otherMusicActive = false,
                alreadyTriggeredForSession = true
            )
        )
    }

    @Test
    fun appPreferences_defaultsAutoPlayEnabledAndPersistsToggle() {
        val context = ApplicationProvider.getApplicationContext<Application>()
        assertTrue(AppPreferences.isAutoPlayOnAndroidAutoEnabled(context))
        AppPreferences.setAutoPlayOnAndroidAutoEnabled(context, false)
        assertFalse(AppPreferences.isAutoPlayOnAndroidAutoEnabled(context))
        AppPreferences.setAutoPlayOnAndroidAutoEnabled(context, true)
        assertTrue(AppPreferences.isAutoPlayOnAndroidAutoEnabled(context))
    }
}
