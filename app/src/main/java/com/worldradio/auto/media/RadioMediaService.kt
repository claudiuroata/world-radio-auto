package com.worldradio.auto.media

import android.app.ForegroundServiceStartNotAllowedException
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.media.AudioManager
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import androidx.annotation.OptIn
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.session.CommandButton
import androidx.media3.session.LibraryResult
import androidx.media3.session.MediaLibraryService
import androidx.media3.session.MediaSession
import androidx.media3.session.SessionCommand
import androidx.media3.session.SessionCommands
import androidx.media3.session.SessionResult
import com.google.common.collect.ImmutableList
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import com.google.common.util.concurrent.SettableFuture
import com.worldradio.auto.R
import com.worldradio.auto.RadioApp
import com.worldradio.auto.data.local.AppPreferences
import com.worldradio.auto.data.local.PlaybackQueueStore
import com.worldradio.auto.data.model.CuratedStations
import com.worldradio.auto.ui.MainActivity
import com.worldradio.auto.util.DiagnosticLogger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@OptIn(UnstableApi::class)
class RadioMediaService : MediaLibraryService() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var mediaLibrarySession: MediaLibrarySession? = null
    private lateinit var exoPlayer: ExoPlayer
    private lateinit var player: ResumableRadioPlayer

    private val playlistCache = java.util.concurrent.ConcurrentHashMap<String, List<MediaItem>>()
    private val cachedFavoriteIds = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
    private val cachedHiddenIds = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
    @Volatile private var lastSearchResults: List<MediaItem> = emptyList()
    @Volatile private var isRestoringQueue: Boolean = false
    @Volatile private var activeQueueParentId: String? = null
    @Volatile private var autoPlayTriggeredForCarSession: Boolean = false
    @Volatile private var userPausedExplicitly: Boolean = false
    @Volatile private var wantsPlaybackOnReconnect: Boolean = false
    private var autoPlayJob: Job? = null
    private var reconnectJob: Job? = null
    private var networkWaitTimeoutJob: Job? = null
    private var activeNetworkCallback: ConnectivityManager.NetworkCallback? = null
    private var networkRetryAttempt: Int = 0

    companion object {
        private const val ANDROID_AUTO_PACKAGE = "com.google.android.projection.gearhead"
        private const val AUTO_PLAY_CONNECT_DELAY_MS = 450L
        private const val GARAGE_NETWORK_WAIT_TIMEOUT_MS = 180_000L

        const val ACTION_TOGGLE_FAVORITE = "com.worldradio.auto.ACTION_TOGGLE_FAVORITE"
        val COMMAND_TOGGLE_FAVORITE = SessionCommand(ACTION_TOGGLE_FAVORITE, Bundle.EMPTY)

        const val ACTION_TOGGLE_SHUFFLE = "com.worldradio.auto.ACTION_TOGGLE_SHUFFLE"
        val COMMAND_TOGGLE_SHUFFLE = SessionCommand(ACTION_TOGGLE_SHUFFLE, Bundle.EMPTY)

        const val ACTION_TOGGLE_HIDE = "com.worldradio.auto.ACTION_TOGGLE_HIDE"
        val COMMAND_TOGGLE_HIDE = SessionCommand(ACTION_TOGGLE_HIDE, Bundle.EMPTY)

        /**
         * Builds Android Auto's custom playback actions in display priority order:
         * Favorite, Hide, then Shuffle. Compact Coolwalk cards show only the first two
         * custom actions, while wide/expanded views render all three.
         */
        internal fun buildCustomLayoutButtons(
            isFavorite: Boolean,
            isHidden: Boolean,
            isShuffled: Boolean
        ): ImmutableList<CommandButton> {
            val favoriteButton = CommandButton.Builder()
                .setDisplayName(if (isFavorite) "Favorited" else "Favorite")
                .setIconResId(if (isFavorite) R.drawable.ic_star_on else R.drawable.ic_star_off)
                .setSessionCommand(COMMAND_TOGGLE_FAVORITE)
                .build()

            val hideButton = CommandButton.Builder()
                .setDisplayName(if (isHidden) "Unhide" else "Hide")
                .setIconResId(if (isHidden) R.drawable.ic_hide_on else R.drawable.ic_hide_off)
                .setSessionCommand(COMMAND_TOGGLE_HIDE)
                .build()

            val shuffleButton = CommandButton.Builder()
                .setDisplayName(if (isShuffled) "Shuffle: ON" else "Shuffle: OFF")
                .setIconResId(if (isShuffled) R.drawable.ic_shuffle_on else R.drawable.ic_shuffle_off)
                .setSessionCommand(COMMAND_TOGGLE_SHUFFLE)
                .build()

            return ImmutableList.of(favoriteButton, hideButton, shuffleButton)
        }
    }

    override fun onCreate() {
        super.onCreate()
        DiagnosticLogger.log("RadioMediaService", "onCreate() MediaLibraryService initialized")
        initializePlayer()
        restoreSavedQueueSync()
        initializeSession()
        reconcileRestoredQueueWithHiddenStations()

        // Observe all favorite IDs (including hidden) to keep Android Auto custom layout Star button accurately updated
        serviceScope.launch {
            RadioApp.instance.repository.getAllFavoriteStationIds().collect { ids ->
                cachedFavoriteIds.clear()
                cachedFavoriteIds.addAll(ids)
                updateCustomLayoutGlobally()
            }
        }

        // Observe hidden stations so Android Auto queues & custom layout Hide button stay synchronized
        serviceScope.launch {
            var initialized = false
            RadioApp.instance.repository.getHiddenStations().collect { list ->
                val nextIds = list.map { it.id }.toSet()
                val changed = cachedHiddenIds.toSet() != nextIds
                cachedHiddenIds.clear()
                cachedHiddenIds.addAll(nextIds)
                if (initialized && changed) {
                    invalidateAllBrowseCaches()
                }
                initialized = true
                updateCustomLayoutGlobally()
            }
        }
    }

    private fun invalidateAllBrowseCaches() {
        val keys = playlistCache.keys.toList()
        playlistCache.clear()
        mediaLibrarySession?.notifyChildrenChanged(MediaItemConverter.TAB_RECENT, 30, null)
        mediaLibrarySession?.notifyChildrenChanged(MediaItemConverter.TAB_FAVORITES, 100, null)
        mediaLibrarySession?.notifyChildrenChanged(MediaItemConverter.TAB_LOCAL, 100, null)
        mediaLibrarySession?.notifyChildrenChanged(MediaItemConverter.TAB_SUGGESTED, 25, null)
        mediaLibrarySession?.notifyChildrenChanged(MediaItemConverter.TAB_POPULAR, 400, null)
        mediaLibrarySession?.notifyChildrenChanged(MediaItemConverter.TAB_HIDDEN, 100, null)
        keys.filter { it.startsWith(MediaItemConverter.PREFIX_COUNTRY) }.forEach { countryKey ->
            mediaLibrarySession?.notifyChildrenChanged(countryKey, 100, null)
        }
    }

    private fun removeStationFromPlayerQueue(stationId: String) {
        if (!::player.isInitialized || player.mediaItemCount == 0) return
        val mediaIds = (0 until player.mediaItemCount).map { player.getMediaItemAt(it).mediaId }
        val indicesToRemove = PlaylistQueueHelper.descendingIndicesMatchingStationId(mediaIds, stationId)
        for (index in indicesToRemove) {
            player.removeMediaItem(index)
        }
        persistCurrentPlayerQueue()
    }

    private fun persistCurrentPlayerQueue() {
        if (!::player.isInitialized) return
        val count = player.mediaItemCount
        val shuffleEnabled = player.shuffleModeEnabled
        if (count == 0) {
            serviceScope.launch(Dispatchers.IO) {
                PlaybackQueueStore.updateShuffleState(applicationContext, shuffleEnabled)
            }
            return
        }

        val items = (0 until count).map { player.getMediaItemAt(it) }
        val stations = items.map { MediaItemConverter.mediaItemToStation(it) }
        val currentItem = player.currentMediaItem
        val currentId = currentItem?.let { MediaItemConverter.parseMediaId(it.mediaId).second }
        val parentId = activeQueueParentId
            ?: currentItem?.let { MediaItemConverter.parseMediaId(it.mediaId).first }

        serviceScope.launch(Dispatchers.IO) {
            PlaybackQueueStore.save(
                context = applicationContext,
                stations = stations,
                currentStationId = currentId,
                parentId = parentId,
                shuffleEnabled = shuffleEnabled
            )
        }
    }

    private fun restoreSavedQueueSync() {
        val snapshot = PlaybackQueueStore.load(applicationContext) ?: return
        if (snapshot.stations.isEmpty()) return

        isRestoringQueue = true
        try {
            exoPlayer.shuffleModeEnabled = snapshot.shuffleEnabled
            activeQueueParentId = snapshot.parentId
            val items = snapshot.stations.map {
                MediaItemConverter.stationToMediaItem(it, snapshot.parentId)
            }
            val startIndex = snapshot.stations.indexOfFirst {
                it.id == snapshot.currentStationId
            }.coerceAtLeast(0)
            exoPlayer.setMediaItems(items, startIndex, C.TIME_UNSET)
            player.enterColdResumeState()
            DiagnosticLogger.log(
                "RadioMediaService",
                "restoreSavedQueueSync() loaded ${items.size} items (parent=${snapshot.parentId}, shuffle=${snapshot.shuffleEnabled}, startIndex=$startIndex, coldResume=${player.isAwaitingColdResume})"
            )
        } finally {
            isRestoringQueue = false
        }
    }

    private fun reconcileRestoredQueueWithHiddenStations() {
        serviceScope.launch(Dispatchers.IO) {
            val hiddenIds = RadioApp.instance.repository.getHiddenStationIdsSync()
                .union(cachedHiddenIds)
            if (hiddenIds.isEmpty()) return@launch
            withContext(Dispatchers.Main) {
                if (!::player.isInitialized || player.playWhenReady || activeQueueParentId == MediaItemConverter.TAB_HIDDEN) {
                    return@withContext
                }
                val mediaIds = (0 until player.mediaItemCount).map { player.getMediaItemAt(it).mediaId }
                val indicesToRemove = hiddenIds.flatMap { hiddenId ->
                    PlaylistQueueHelper.descendingIndicesMatchingStationId(mediaIds, hiddenId)
                }.distinct().sortedDescending()
                if (indicesToRemove.isNotEmpty()) {
                    isRestoringQueue = true
                    try {
                        for (index in indicesToRemove) {
                            exoPlayer.removeMediaItem(index)
                        }
                        if (exoPlayer.mediaItemCount == 0) {
                            player.clearColdResumeState()
                        }
                    } finally {
                        isRestoringQueue = false
                    }
                    updateCustomLayoutGlobally()
                }
            }
        }
    }

    private fun initializePlayer() {
        val audioAttributes = AudioAttributes.Builder()
            .setContentType(C.AUDIO_CONTENT_TYPE_MUSIC)
            .setUsage(C.USAGE_MEDIA)
            .build()

        val dataSourceFactory = androidx.media3.datasource.DefaultHttpDataSource.Factory()
            .setUserAgent("WorldRadioAuto/1.0 (AndroidAuto; ExoPlayer)")
            .setConnectTimeoutMs(20_000)
            .setReadTimeoutMs(20_000)
            .setAllowCrossProtocolRedirects(true)
        val mediaSourceFactory = DefaultMediaSourceFactory(this)
            .setDataSourceFactory(dataSourceFactory)

        val loadControl = DefaultLoadControl.Builder()
            .setBufferDurationsMs(
                /* minBufferMs = */ 15_000,
                /* maxBufferMs = */ 60_000,
                /* bufferForPlaybackMs = */ 1_500,
                /* bufferForPlaybackAfterRebufferMs = */ 3_000
            )
            .build()

        exoPlayer = ExoPlayer.Builder(this)
            .setRenderersFactory(DefaultRenderersFactory(this))
            .setMediaSourceFactory(mediaSourceFactory)
            .setLoadControl(loadControl)
            .setAudioAttributes(audioAttributes, /* handleAudioFocus = */ true)
            .setHandleAudioBecomingNoisy(true)
            .setWakeMode(C.WAKE_MODE_NETWORK)
            .build()
        exoPlayer.repeatMode = Player.REPEAT_MODE_ALL

        exoPlayer.addListener(object : Player.Listener {
            override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
                if (mediaItem != null) {
                    if (!isRestoringQueue) {
                        val station = MediaItemConverter.mediaItemToStation(mediaItem)
                        serviceScope.launch(Dispatchers.IO) {
                            RadioApp.instance.repository.recordPlayed(station)
                            // Invalidate Recents and Suggested cache so next browse loads fresh
                            playlistCache.remove(MediaItemConverter.TAB_RECENT)
                            playlistCache.remove(MediaItemConverter.TAB_SUGGESTED)
                            // Invalidate Recents and For You suggestions in Android Auto
                            mediaLibrarySession?.notifyChildrenChanged(MediaItemConverter.TAB_RECENT, 30, null)
                            mediaLibrarySession?.notifyChildrenChanged(MediaItemConverter.TAB_SUGGESTED, 25, null)
                        }
                        persistCurrentPlayerQueue()
                    }
                    updateCustomLayoutGlobally()
                }
            }

            override fun onShuffleModeEnabledChanged(shuffleModeEnabled: Boolean) {
                updateCustomLayoutGlobally()
                if (!isRestoringQueue) {
                    persistCurrentPlayerQueue()
                }
            }

            override fun onPlaybackStateChanged(playbackState: Int) {
                if (playbackState == Player.STATE_READY && exoPlayer.playWhenReady) {
                    networkRetryAttempt = 0
                    wantsPlaybackOnReconnect = false
                    cancelNetworkRecovery(clearIntent = false)
                }
            }

            override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
                if (!isRestoringQueue && !playWhenReady && reason == Player.PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST) {
                    userPausedExplicitly = true
                    cancelNetworkRecovery(clearIntent = true)
                }
            }

            override fun onPlayerError(error: PlaybackException) {
                DiagnosticLogger.log(
                    "RadioMediaService",
                    "onPlayerError() code=${error.errorCodeName}, msg=${error.message}, wantsReconnect=$wantsPlaybackOnReconnect"
                )
                if (wantsPlaybackOnReconnect && StreamRecoveryHelper.isRecoverableNetworkError(error)) {
                    exoPlayer.stop()
                    player.enterColdResumeState()
                    updateCustomLayoutGlobally()
                    scheduleStreamReconnect()
                } else {
                    exoPlayer.playWhenReady = false
                }
            }
        })

        player = ResumableRadioPlayer(
            delegate = exoPlayer,
            onBeforePlay = ::onBeforePlayAttempt,
            onPlaybackStoppedByUser = {
                userPausedExplicitly = true
                cancelNetworkRecovery(clearIntent = true)
            }
        )
    }

    private fun onBeforePlayAttempt(): Boolean {
        wantsPlaybackOnReconnect = true
        userPausedExplicitly = false
        networkRetryAttempt = 0
        reconnectJob?.cancel()
        if (!isNetworkPossiblyOnline()) {
            DiagnosticLogger.log(
                "RadioMediaService",
                "Play requested while offline; keeping resumable paused state and awaiting network"
            )
            startAwaitingNetworkForPlayback()
            return false
        }
        return true
    }

    private fun scheduleAutoPlayOnCarConnect() {
        autoPlayJob?.cancel()
        autoPlayJob = serviceScope.launch {
            delay(AUTO_PLAY_CONNECT_DELAY_MS)
            if (!::player.isInitialized) return@launch
            val am = getSystemService(Context.AUDIO_SERVICE) as? AudioManager
            val shouldAutoPlay = StreamRecoveryHelper.shouldAutoPlayOnCarConnect(
                autoPlayEnabled = AppPreferences.isAutoPlayOnAndroidAutoEnabled(applicationContext),
                hasQueueItems = player.mediaItemCount > 0,
                isAlreadyPlaying = player.isPlaying || player.playWhenReady,
                userPausedExplicitly = userPausedExplicitly,
                audioModeNormal = am == null || am.mode == AudioManager.MODE_NORMAL,
                otherMusicActive = am?.isMusicActive == true,
                alreadyTriggeredForSession = autoPlayTriggeredForCarSession
            )
            if (shouldAutoPlay) {
                autoPlayTriggeredForCarSession = true
                DiagnosticLogger.log("RadioMediaService", "Auto-starting saved station on Android Auto connect")
                player.play()
            }
        }
    }

    private fun scheduleStreamReconnect() {
        startAwaitingNetworkForPlayback()
        val delayMs = StreamRecoveryHelper.nextRetryDelayMs(networkRetryAttempt++) ?: return
        reconnectJob?.cancel()
        reconnectJob = serviceScope.launch {
            delay(delayMs)
            if (wantsPlaybackOnReconnect && isNetworkPossiblyOnline()) {
                attemptResumePlayIfReady()
            }
        }
    }

    private fun startAwaitingNetworkForPlayback() {
        registerNetworkRecoveryCallback()
        networkWaitTimeoutJob?.cancel()
        networkWaitTimeoutJob = serviceScope.launch {
            delay(GARAGE_NETWORK_WAIT_TIMEOUT_MS)
            cancelNetworkRecovery(clearIntent = true)
        }
    }

    private fun registerNetworkRecoveryCallback() {
        if (activeNetworkCallback != null) return
        val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return
        val request = NetworkRequest.Builder()
            .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .build()
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                serviceScope.launch {
                    delay(600L)
                    if (wantsPlaybackOnReconnect && isNetworkPossiblyOnline()) {
                        attemptResumePlayIfReady()
                    }
                }
            }

            override fun onCapabilitiesChanged(network: Network, networkCapabilities: NetworkCapabilities) {
                if (networkCapabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)) {
                    serviceScope.launch {
                        if (wantsPlaybackOnReconnect) {
                            attemptResumePlayIfReady()
                        }
                    }
                }
            }
        }
        activeNetworkCallback = callback
        runCatching { cm.registerNetworkCallback(request, callback) }
            .onFailure { activeNetworkCallback = null }
    }

    private fun isNetworkPossiblyOnline(): Boolean {
        val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            ?: return true
        @Suppress("DEPRECATION")
        return cm.allNetworks.any { network ->
            val caps = cm.getNetworkCapabilities(network) ?: return@any false
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        }
    }

    private fun attemptResumePlayIfReady() {
        if (!::player.isInitialized || !wantsPlaybackOnReconnect || userPausedExplicitly) return
        if (player.isPlaying || player.mediaItemCount == 0) return
        DiagnosticLogger.log("RadioMediaService", "Network available; resuming saved station playback")
        player.clearColdResumeState()
        exoPlayer.prepare()
        exoPlayer.play()
    }

    private fun cancelNetworkRecovery(clearIntent: Boolean) {
        if (clearIntent) {
            wantsPlaybackOnReconnect = false
            networkRetryAttempt = 0
        }
        reconnectJob?.cancel()
        reconnectJob = null
        networkWaitTimeoutJob?.cancel()
        networkWaitTimeoutJob = null
        val callback = activeNetworkCallback ?: return
        activeNetworkCallback = null
        val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return
        runCatching { cm.unregisterNetworkCallback(callback) }
    }

    private fun updateCustomLayoutGlobally() {
        val layout = buildCustomLayout()
        mediaLibrarySession?.setCustomLayout(layout)
        mediaLibrarySession?.connectedControllers?.forEach { controller ->
            mediaLibrarySession?.setCustomLayout(controller, layout)
        }
    }

    private fun buildCustomLayout(): ImmutableList<CommandButton> {
        val currentMediaItem = if (::player.isInitialized) player.currentMediaItem else null
        val pureStationId = currentMediaItem?.let {
            MediaItemConverter.parseMediaId(it.mediaId).second
        }
        val isFav = pureStationId != null && cachedFavoriteIds.contains(pureStationId)
        val isHidden = pureStationId != null && cachedHiddenIds.contains(pureStationId)
        val isShuffled = if (::player.isInitialized) player.shuffleModeEnabled else false
        return buildCustomLayoutButtons(
            isFavorite = isFav,
            isHidden = isHidden,
            isShuffled = isShuffled
        )
    }

    private fun initializeSession() {
        val intent = Intent(this, MainActivity::class.java)
        val pendingIntent = PendingIntent.getActivity(
            this,
            0,
            intent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        mediaLibrarySession = MediaLibrarySession.Builder(this, player, LibrarySessionCallback())
            .setSessionActivity(pendingIntent)
            .setCustomLayout(buildCustomLayout())
            .build()
    }

    override fun onBind(intent: Intent?): IBinder? {
        DiagnosticLogger.log("RadioMediaService", "onBind() action='${intent?.action}'")
        return super.onBind(intent)
    }

    override fun onUnbind(intent: Intent?): Boolean {
        DiagnosticLogger.log("RadioMediaService", "onUnbind() action='${intent?.action}'")
        return super.onUnbind(intent)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent == null) {
            val activePlayback = isPlaybackOngoing
            DiagnosticLogger.log(
                "RadioMediaService",
                "onStartCommand() sticky restart (intent=null, isPlaybackOngoing=$activePlayback, startId=$startId)"
            )
            if (!activePlayback) {
                stopSelf(startId)
                return START_NOT_STICKY
            }
            return START_STICKY
        }

        if (intent.action != null || !isPlaybackOngoing) {
            DiagnosticLogger.log(
                "RadioMediaService",
                "onStartCommand() action='${intent.action}', flags=$flags, startId=$startId"
            )
        }
        return super.onStartCommand(intent, flags, startId)
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        val isPlaying = ::player.isInitialized && player.isPlaying
        DiagnosticLogger.log("RadioMediaService", "onTaskRemoved() isPlaying=$isPlaying")
        super.onTaskRemoved(rootIntent)
    }

    override fun onUpdateNotification(session: MediaSession, startInForegroundRequired: Boolean) {
        try {
            super.onUpdateNotification(session, startInForegroundRequired)
        } catch (e: IllegalStateException) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                e is ForegroundServiceStartNotAllowedException &&
                startInForegroundRequired
            ) {
                DiagnosticLogger.log(
                    "RadioMediaService",
                    "Foreground start restricted from background; falling back to non-foreground notification"
                )
                super.onUpdateNotification(session, false)
            } else {
                throw e
            }
        }
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaLibrarySession? {
        DiagnosticLogger.log("RadioMediaService", "onGetSession() package='${controllerInfo.packageName}'")
        return mediaLibrarySession
    }

    private inner class LibrarySessionCallback : MediaLibrarySession.Callback {

        override fun onConnect(
            session: MediaSession,
            controller: MediaSession.ControllerInfo
        ): MediaSession.ConnectionResult {
            DiagnosticLogger.log(
                "RadioMediaService",
                "onConnect() from package='${controller.packageName}', uid=${controller.uid}"
            )
            val connectionResult = super.onConnect(session, controller)
            val sessionCommands = connectionResult.availableSessionCommands.buildUpon()
                .add(COMMAND_TOGGLE_FAVORITE)
                .add(COMMAND_TOGGLE_SHUFFLE)
                .add(COMMAND_TOGGLE_HIDE)
                .build()

            val playerCommands = connectionResult.availablePlayerCommands.buildUpon()
                .add(Player.COMMAND_SEEK_TO_NEXT)
                .add(Player.COMMAND_SEEK_TO_PREVIOUS)
                .add(Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM)
                .add(Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM)
                .add(Player.COMMAND_SET_SHUFFLE_MODE)
                .add(Player.COMMAND_SET_REPEAT_MODE)
                .build()

            return MediaSession.ConnectionResult.AcceptedResultBuilder(session)
                .setAvailableSessionCommands(sessionCommands)
                .setAvailablePlayerCommands(playerCommands)
                .setCustomLayout(buildCustomLayout())
                .build()
        }

        override fun onPostConnect(
            session: MediaSession,
            controller: MediaSession.ControllerInfo
        ) {
            super.onPostConnect(session, controller)
            session.setCustomLayout(controller, buildCustomLayout())
            if (controller.packageName == ANDROID_AUTO_PACKAGE) {
                scheduleAutoPlayOnCarConnect()
            }
        }

        override fun onDisconnected(
            session: MediaSession,
            controller: MediaSession.ControllerInfo
        ) {
            super.onDisconnected(session, controller)
            if (controller.packageName == ANDROID_AUTO_PACKAGE) {
                val stillConnected = session.connectedControllers.any {
                    it.packageName == ANDROID_AUTO_PACKAGE && it != controller
                }
                if (!stillConnected) {
                    autoPlayJob?.cancel()
                    autoPlayTriggeredForCarSession = false
                    userPausedExplicitly = false
                    if (!player.isPlaying) {
                        cancelNetworkRecovery(clearIntent = true)
                    }
                }
            }
        }

        override fun onCustomCommand(
            session: MediaSession,
            controller: MediaSession.ControllerInfo,
            customCommand: SessionCommand,
            args: Bundle
        ): ListenableFuture<SessionResult> {
            if (customCommand.customAction == ACTION_TOGGLE_FAVORITE) {
                val currentMediaItem = player.currentMediaItem
                if (currentMediaItem != null) {
                    val station = MediaItemConverter.mediaItemToStation(currentMediaItem)
                    serviceScope.launch(Dispatchers.IO) {
                        RadioApp.instance.repository.toggleFavorite(station)
                        playlistCache.remove(MediaItemConverter.TAB_FAVORITES)
                        playlistCache.remove(MediaItemConverter.TAB_SUGGESTED)
                        mediaLibrarySession?.notifyChildrenChanged(MediaItemConverter.TAB_FAVORITES, 100, null)
                        mediaLibrarySession?.notifyChildrenChanged(MediaItemConverter.TAB_SUGGESTED, 25, null)
                        withContext(Dispatchers.Main) {
                            updateCustomLayoutGlobally()
                            val isNowFav = cachedFavoriteIds.contains(station.id)
                            android.widget.Toast.makeText(
                                applicationContext,
                                if (isNowFav) "★ Added to Favorites" else "Removed from Favorites",
                                android.widget.Toast.LENGTH_SHORT
                            ).show()
                        }
                    }
                }
                return Futures.immediateFuture(SessionResult(SessionResult.RESULT_SUCCESS))
            } else if (customCommand.customAction == ACTION_TOGGLE_SHUFFLE) {
                player.shuffleModeEnabled = !player.shuffleModeEnabled
                val isShuffled = player.shuffleModeEnabled
                updateCustomLayoutGlobally()
                serviceScope.launch(Dispatchers.Main) {
                    android.widget.Toast.makeText(
                        applicationContext,
                        if (isShuffled) "🔀 Shuffle ON" else "Shuffle OFF",
                        android.widget.Toast.LENGTH_SHORT
                    ).show()
                }
                return Futures.immediateFuture(SessionResult(SessionResult.RESULT_SUCCESS))
            } else if (customCommand.customAction == ACTION_TOGGLE_HIDE) {
                val currentMediaItem = player.currentMediaItem
                if (currentMediaItem != null) {
                    val station = MediaItemConverter.mediaItemToStation(currentMediaItem)
                    val (_, pureStationId) = MediaItemConverter.parseMediaId(currentMediaItem.mediaId)
                    serviceScope.launch(Dispatchers.IO) {
                        val isNowHidden = RadioApp.instance.repository.toggleHidden(station)
                        withContext(Dispatchers.Main) {
                            if (isNowHidden) {
                                cachedHiddenIds.add(pureStationId)
                                removeStationFromPlayerQueue(pureStationId)
                            } else {
                                cachedHiddenIds.remove(pureStationId)
                            }
                            invalidateAllBrowseCaches()
                            updateCustomLayoutGlobally()
                            android.widget.Toast.makeText(
                                applicationContext,
                                if (isNowHidden) "Station hidden" else "Restored from Hidden",
                                android.widget.Toast.LENGTH_SHORT
                            ).show()
                        }
                    }
                }
                return Futures.immediateFuture(SessionResult(SessionResult.RESULT_SUCCESS))
            }
            return super.onCustomCommand(session, controller, customCommand, args)
        }

        override fun onGetLibraryRoot(
            session: MediaLibrarySession,
            browser: MediaSession.ControllerInfo,
            params: LibraryParams?
        ): ListenableFuture<LibraryResult<MediaItem>> {
            val isSuggested = params?.isSuggested == true ||
                params?.extras?.getBoolean("android.service.media.extra.SUGGESTED") == true

            DiagnosticLogger.log(
                "RadioMediaService",
                "onGetLibraryRoot() browser='${browser.packageName}', isSuggested=$isSuggested"
            )

            val rootExtras = Bundle().apply {
                putBoolean(MediaItemConverter.CONTENT_STYLE_SUPPORTED, true)
                putInt(MediaItemConverter.CONTENT_STYLE_BROWSABLE_HINT, MediaItemConverter.CONTENT_STYLE_LIST)
                putInt(MediaItemConverter.CONTENT_STYLE_PLAYABLE_HINT, MediaItemConverter.CONTENT_STYLE_LIST)
            }

            if (isSuggested) {
                rootExtras.putBoolean("android.service.media.extra.SUGGESTED", true)
                val libraryParams = LibraryParams.Builder()
                    .setExtras(rootExtras)
                    .setSuggested(true)
                    .build()
                return Futures.immediateFuture(
                    LibraryResult.ofItem(MediaItemConverter.buildSuggestedRootItem(), libraryParams)
                )
            }

            val libraryParams = LibraryParams.Builder()
                .setExtras(rootExtras)
                .build()

            return Futures.immediateFuture(
                LibraryResult.ofItem(MediaItemConverter.buildRootItem(), libraryParams)
            )
        }

        private suspend fun getOrLoadPlaylist(parentId: String): List<MediaItem> {
            val cached = playlistCache[parentId]
            if (!cached.isNullOrEmpty()) {
                return cached
            }

            val hiddenIds = RadioApp.instance.repository.getHiddenStationIdsSync()
                .union(cachedHiddenIds)
            var shouldCache = true

            val items: List<MediaItem> = when {
                parentId == MediaItemConverter.TAB_HIDDEN -> {
                    RadioApp.instance.repository.getHiddenStationsSync()
                        .map { MediaItemConverter.stationToMediaItem(it, MediaItemConverter.TAB_HIDDEN) }
                }
                parentId == MediaItemConverter.TAB_SUGGESTED || parentId == "SUGGESTED" || parentId == "android.media.extra.SUGGESTED" -> {
                    // Instant For You blend (<10ms from local Room DB + memory cache, zero blocking network calls during car startup!)
                    val favorites = RadioApp.instance.repository.getFavoriteStationsSync()
                    val recents = RadioApp.instance.repository.getRecentStationsSync(15)
                    val cachedLocalStations = playlistCache[MediaItemConverter.TAB_LOCAL]
                        ?.map { MediaItemConverter.mediaItemToStation(it) }
                    val local = if (!cachedLocalStations.isNullOrEmpty()) {
                        cachedLocalStations
                    } else {
                        // Trigger non-blocking background warm-up of local stations only when network is available
                        if (isNetworkPossiblyOnline()) {
                            serviceScope.launch(Dispatchers.IO) {
                                try {
                                    val countryCode = com.worldradio.auto.util.CountryDetector.detectCountryCode(this@RadioMediaService)
                                    val loaded = PlaylistQueueHelper.fetchRemoteWithFallback(
                                        isOnline = true,
                                        remoteFetch = { RadioApp.instance.repository.getLocalStations(countryCode) },
                                        fallback = { emptyList() }
                                    )
                                    if (loaded.fromRemote && loaded.items.isNotEmpty()) {
                                        playlistCache[MediaItemConverter.TAB_LOCAL] = loaded.items.map {
                                            MediaItemConverter.stationToMediaItem(it, MediaItemConverter.TAB_LOCAL)
                                        }
                                        playlistCache.remove(MediaItemConverter.TAB_SUGGESTED)
                                        mediaLibrarySession?.notifyChildrenChanged(MediaItemConverter.TAB_SUGGESTED, 25, null)
                                    }
                                } catch (_: Exception) {}
                            }
                        }
                        CuratedStations.ROMANIA_STARTER_STATIONS
                    }

                    val combined = PlaylistQueueHelper.buildSuggestedStations(
                        favorites = favorites,
                        recents = recents,
                        localOrFallback = local,
                        hiddenIds = hiddenIds,
                        limit = 25
                    )

                    combined.map { MediaItemConverter.stationToMediaItem(it, MediaItemConverter.TAB_SUGGESTED) }
                }
                parentId == MediaItemConverter.TAB_RECENT -> {
                    val recents = RadioApp.instance.repository.getRecentStationsSync(30)
                    val stations = if (recents.isNotEmpty()) {
                        recents
                    } else {
                        PlaylistQueueHelper.filterStationsForQueue(CuratedStations.ROMANIA_STARTER_STATIONS, hiddenIds)
                    }
                    stations.map { MediaItemConverter.stationToMediaItem(it, MediaItemConverter.TAB_RECENT) }
                }
                parentId == MediaItemConverter.TAB_FAVORITES -> {
                    val favorites = RadioApp.instance.repository.getFavoriteStationsSync()
                    val stations = if (favorites.isNotEmpty()) {
                        favorites
                    } else {
                        PlaylistQueueHelper.filterStationsForQueue(CuratedStations.ROMANIA_STARTER_STATIONS, hiddenIds)
                    }
                    stations.sortedBy { it.name.lowercase() }.map { MediaItemConverter.stationToMediaItem(it, MediaItemConverter.TAB_FAVORITES) }
                }
                parentId == MediaItemConverter.TAB_LOCAL -> {
                    val countryCode = com.worldradio.auto.util.CountryDetector.detectCountryCode(this@RadioMediaService)
                    val loaded = PlaylistQueueHelper.fetchRemoteWithFallback(
                        isOnline = isNetworkPossiblyOnline(),
                        remoteFetch = { RadioApp.instance.repository.getLocalStations(countryCode) },
                        fallback = {
                            PlaylistQueueHelper.filterStationsForQueue(CuratedStations.ROMANIA_STARTER_STATIONS, hiddenIds)
                        }
                    )
                    shouldCache = loaded.fromRemote
                    loaded.items.map { MediaItemConverter.stationToMediaItem(it, MediaItemConverter.TAB_LOCAL) }
                }
                parentId == MediaItemConverter.TAB_POPULAR -> {
                    val loaded = PlaylistQueueHelper.fetchRemoteWithFallback(
                        isOnline = isNetworkPossiblyOnline(),
                        remoteFetch = { RadioApp.instance.repository.getPopularStations() },
                        fallback = {
                            PlaylistQueueHelper.filterStationsForQueue(CuratedStations.GLOBAL_POPULAR_STATIONS, hiddenIds)
                        }
                    )
                    shouldCache = loaded.fromRemote
                    loaded.items.map { MediaItemConverter.stationToMediaItem(it, MediaItemConverter.TAB_POPULAR) }
                }
                parentId.startsWith(MediaItemConverter.PREFIX_COUNTRY) -> {
                    val countryCode = parentId.removePrefix(MediaItemConverter.PREFIX_COUNTRY)
                    val loaded = PlaylistQueueHelper.fetchRemoteWithFallback(
                        isOnline = isNetworkPossiblyOnline(),
                        remoteFetch = { RadioApp.instance.repository.getStationsByCountry(countryCode) },
                        fallback = {
                            if (countryCode.equals("RO", ignoreCase = true)) {
                                PlaylistQueueHelper.filterStationsForQueue(CuratedStations.ROMANIA_STARTER_STATIONS, hiddenIds)
                            } else {
                                emptyList()
                            }
                        }
                    )
                    shouldCache = loaded.fromRemote
                    loaded.items.map { MediaItemConverter.stationToMediaItem(it, parentId) }
                }
                parentId == "search" -> {
                    PlaylistQueueHelper.filterMediaItemsForQueue(lastSearchResults, hiddenIds)
                }
                else -> emptyList()
            }

            if (shouldCache && items.isNotEmpty()) {
                playlistCache[parentId] = items
            }
            return items
        }

        override fun onGetChildren(
            session: MediaLibrarySession,
            browser: MediaSession.ControllerInfo,
            parentId: String,
            page: Int,
            pageSize: Int,
            params: LibraryParams?
        ): ListenableFuture<LibraryResult<ImmutableList<MediaItem>>> {
            DiagnosticLogger.log(
                "RadioMediaService",
                "onGetChildren() parentId='$parentId' from browser='${browser.packageName}'"
            )
            // Root tabs returned immediately and synchronously without IPC delay
            if (parentId == MediaItemConverter.ROOT_ID || parentId == "/" || parentId.isEmpty()) {
                val isSuggested = params?.isSuggested == true ||
                    params?.extras?.getBoolean("android.service.media.extra.SUGGESTED") == true

                if (isSuggested) {
                    val future = SettableFuture.create<LibraryResult<ImmutableList<MediaItem>>>()
                    serviceScope.launch {
                        try {
                            val items = getOrLoadPlaylist(MediaItemConverter.TAB_SUGGESTED)
                            future.set(LibraryResult.ofItemList(ImmutableList.copyOf(items), params))
                        } catch (e: Exception) {
                            val hiddenIds = cachedHiddenIds.toSet()
                            val fallback = PlaylistQueueHelper
                                .filterStationsForQueue(CuratedStations.ROMANIA_STARTER_STATIONS, hiddenIds)
                                .map { MediaItemConverter.stationToMediaItem(it, MediaItemConverter.TAB_SUGGESTED) }
                            future.set(LibraryResult.ofItemList(ImmutableList.copyOf(fallback), params))
                        }
                    }
                    return future
                }

                val tabs = MediaItemConverter.buildTopLevelTabs()
                return Futures.immediateFuture(
                    LibraryResult.ofItemList(ImmutableList.copyOf(tabs), params)
                )
            }

            if (parentId == MediaItemConverter.TAB_WORLD) {
                val future = SettableFuture.create<LibraryResult<ImmutableList<MediaItem>>>()
                serviceScope.launch {
                    try {
                        val loaded = PlaylistQueueHelper.fetchRemoteWithFallback(
                            isOnline = isNetworkPossiblyOnline(),
                            remoteFetch = { RadioApp.instance.repository.getCountries() },
                            fallback = { CuratedStations.FALLBACK_COUNTRIES }
                        )
                        val list = loaded.items.sortedBy { it.name.lowercase() }
                            .map { MediaItemConverter.countryToMediaItem(it) }
                        future.set(LibraryResult.ofItemList(ImmutableList.copyOf(list), params))
                    } catch (e: Exception) {
                        val fallback = CuratedStations.FALLBACK_COUNTRIES.map { MediaItemConverter.countryToMediaItem(it) }
                        future.set(LibraryResult.ofItemList(ImmutableList.copyOf(fallback), params))
                    }
                }
                return future
            }

            val future = SettableFuture.create<LibraryResult<ImmutableList<MediaItem>>>()
            serviceScope.launch {
                try {
                    val items = getOrLoadPlaylist(parentId)
                    future.set(LibraryResult.ofItemList(ImmutableList.copyOf(items), params))
                } catch (e: Exception) {
                    if (parentId == MediaItemConverter.TAB_HIDDEN) {
                        future.set(LibraryResult.ofItemList(ImmutableList.of(), params))
                    } else {
                        val hiddenIds = cachedHiddenIds.toSet()
                        val fallback = PlaylistQueueHelper
                            .filterStationsForQueue(CuratedStations.ROMANIA_STARTER_STATIONS, hiddenIds)
                            .map { MediaItemConverter.stationToMediaItem(it, parentId) }
                        future.set(LibraryResult.ofItemList(ImmutableList.copyOf(fallback), params))
                    }
                }
            }
            return future
        }

        override fun onGetItem(
            session: MediaLibrarySession,
            browser: MediaSession.ControllerInfo,
            mediaId: String
        ): ListenableFuture<LibraryResult<MediaItem>> {
            if (mediaId == MediaItemConverter.ROOT_ID) {
                return Futures.immediateFuture(LibraryResult.ofItem(MediaItemConverter.buildRootItem(), null))
            }
            val tab = MediaItemConverter.buildTopLevelTabs().firstOrNull { it.mediaId == mediaId }
            if (tab != null) {
                return Futures.immediateFuture(LibraryResult.ofItem(tab, null))
            }
            val (parentId, pureId) = MediaItemConverter.parseMediaId(mediaId)
            val future = SettableFuture.create<LibraryResult<MediaItem>>()
            serviceScope.launch {
                val dbStation = RadioApp.instance.repository.getStationById(pureId)
                val station = dbStation
                    ?: CuratedStations.ROMANIA_STARTER_STATIONS.firstOrNull { it.id == pureId }
                    ?: CuratedStations.GLOBAL_POPULAR_STATIONS.firstOrNull { it.id == pureId }
                if (station != null) {
                    future.set(LibraryResult.ofItem(MediaItemConverter.stationToMediaItem(station, parentId), null))
                } else {
                    future.set(LibraryResult.ofError(LibraryResult.RESULT_ERROR_BAD_VALUE))
                }
            }
            return future
        }

        override fun onSearch(
            session: MediaLibrarySession,
            browser: MediaSession.ControllerInfo,
            query: String,
            params: LibraryParams?
        ): ListenableFuture<LibraryResult<Void>> {
            serviceScope.launch {
                val results = RadioApp.instance.repository.searchStations(query).getOrDefault(emptyList())
                session.notifySearchResultChanged(browser, query, results.size, params)
            }
            return Futures.immediateFuture(LibraryResult.ofVoid(params))
        }

        override fun onGetSearchResult(
            session: MediaLibrarySession,
            browser: MediaSession.ControllerInfo,
            query: String,
            page: Int,
            pageSize: Int,
            params: LibraryParams?
        ): ListenableFuture<LibraryResult<ImmutableList<MediaItem>>> {
            val future = SettableFuture.create<LibraryResult<ImmutableList<MediaItem>>>()
            serviceScope.launch {
                val stations = RadioApp.instance.repository.searchStations(query).getOrDefault(emptyList())
                val items = stations.map { MediaItemConverter.stationToMediaItem(it, "search") }
                playlistCache["search"] = items
                lastSearchResults = items
                future.set(LibraryResult.ofItemList(ImmutableList.copyOf(items), params))
            }
            return future
        }

        private suspend fun resolveMediaItem(item: MediaItem): MediaItem {
            val (parentId, pureId) = MediaItemConverter.parseMediaId(item.mediaId)
            if (item.requestMetadata.mediaUri != null && item.requestMetadata.mediaUri.toString().isNotBlank()) {
                return item
            }

            val extras = item.mediaMetadata.extras
            val streamUrl = extras?.getString("stream_url")
            if (!streamUrl.isNullOrBlank()) {
                return item.buildUpon().setUri(android.net.Uri.parse(streamUrl)).build()
            }

            val station = CuratedStations.ROMANIA_STARTER_STATIONS.firstOrNull { it.id == pureId }
                ?: CuratedStations.GLOBAL_POPULAR_STATIONS.firstOrNull { it.id == pureId }
                ?: RadioApp.instance.repository.getStationById(pureId)

            return if (station != null) {
                MediaItemConverter.stationToMediaItem(station, parentId)
            } else {
                item
            }
        }

        override fun onAddMediaItems(
            session: MediaSession,
            controller: MediaSession.ControllerInfo,
            mediaItems: MutableList<MediaItem>
        ): ListenableFuture<MutableList<MediaItem>> {
            val future = SettableFuture.create<MutableList<MediaItem>>()
            serviceScope.launch {
                val resolved = mediaItems.map { resolveMediaItem(it) }.toMutableList()
                future.set(resolved)
            }
            return future
        }

        override fun onSetMediaItems(
            mediaSession: MediaSession,
            controller: MediaSession.ControllerInfo,
            mediaItems: MutableList<MediaItem>,
            startIndex: Int,
            startPositionMs: Long
        ): ListenableFuture<MediaSession.MediaItemsWithStartPosition> {
            val future = SettableFuture.create<MediaSession.MediaItemsWithStartPosition>()
            serviceScope.launch {
                val hiddenIds = RadioApp.instance.repository.getHiddenStationIdsSync()
                    .union(cachedHiddenIds)

                // If a single item is passed (typical when Android Auto selects an item from a browse folder):
                if (mediaItems.size == 1) {
                    val targetItem = mediaItems[0]
                    val (extractedParentId, pureTargetId) = MediaItemConverter.parseMediaId(targetItem.mediaId)
                    val parentFromExtra = targetItem.mediaMetadata.extras?.getString("parent_id")
                    val effectiveParent = extractedParentId?.ifBlank { null } ?: parentFromExtra?.ifBlank { null }
                    val isHiddenTabPlayback = effectiveParent == MediaItemConverter.TAB_HIDDEN

                    var matchedPlaylist: List<MediaItem>? = null

                    // 1. Primary: Use parentId encoded in mediaId (e.g. "[TAB_LOCAL]||uuid")
                    if (!extractedParentId.isNullOrBlank()) {
                        matchedPlaylist = getOrLoadPlaylist(extractedParentId)
                    }

                    // 2. Fallback: Check parent_id in extras
                    if (matchedPlaylist.isNullOrEmpty() && !parentFromExtra.isNullOrBlank()) {
                        matchedPlaylist = getOrLoadPlaylist(parentFromExtra)
                    }

                    // 3. Fallback: Search active non-hidden playlist caches for this station ID
                    if (matchedPlaylist.isNullOrEmpty()) {
                        matchedPlaylist = playlistCache.entries
                            .firstOrNull { (key, list) ->
                                (isHiddenTabPlayback || key != MediaItemConverter.TAB_HIDDEN) &&
                                    list.any { MediaItemConverter.parseMediaId(it.mediaId).second == pureTargetId }
                            }?.value
                    }

                    if (!matchedPlaylist.isNullOrEmpty()) {
                        val filteredPlaylist = PlaylistQueueHelper.filterMediaItemsForQueue(
                            matchedPlaylist,
                            hiddenIds,
                            allowHidden = isHiddenTabPlayback
                        )
                        if (filteredPlaylist.isNotEmpty()) {
                            val targetIndex = filteredPlaylist.indexOfFirst {
                                MediaItemConverter.parseMediaId(it.mediaId).second == pureTargetId
                            }.coerceAtLeast(0)

                            val resolvedPlaylist = filteredPlaylist.map { resolveMediaItem(it) }
                            activeQueueParentId = effectiveParent
                            val shuffleSnapshot = player.shuffleModeEnabled
                            serviceScope.launch(Dispatchers.IO) {
                                PlaybackQueueStore.save(
                                    context = applicationContext,
                                    stations = resolvedPlaylist.map { MediaItemConverter.mediaItemToStation(it) },
                                    currentStationId = pureTargetId,
                                    parentId = effectiveParent,
                                    shuffleEnabled = shuffleSnapshot
                                )
                            }
                            future.set(
                                MediaSession.MediaItemsWithStartPosition(
                                    resolvedPlaylist,
                                    targetIndex,
                                    startPositionMs
                                )
                            )
                            return@launch
                        }
                    }
                }

                // If multiple items are passed (from phone UI) or fallback
                val allowHidden = mediaItems.isNotEmpty() && mediaItems.all {
                    MediaItemConverter.parseMediaId(it.mediaId).first == MediaItemConverter.TAB_HIDDEN ||
                        it.mediaMetadata.extras?.getBoolean("is_hidden", false) == true
                }
                val filtered = PlaylistQueueHelper.filterMediaItemsForQueue(mediaItems, hiddenIds, allowHidden)
                val resolved = filtered.map { resolveMediaItem(it) }
                val safeIndex = if (resolved.isEmpty()) 0 else startIndex.coerceIn(0, resolved.size - 1)
                val inferredParent = resolved.firstOrNull()?.let {
                    MediaItemConverter.parseMediaId(it.mediaId).first
                }
                activeQueueParentId = inferredParent
                if (resolved.isNotEmpty()) {
                    val currentId = MediaItemConverter.parseMediaId(resolved[safeIndex].mediaId).second
                    val shuffleSnapshot = player.shuffleModeEnabled
                    serviceScope.launch(Dispatchers.IO) {
                        PlaybackQueueStore.save(
                            context = applicationContext,
                            stations = resolved.map { MediaItemConverter.mediaItemToStation(it) },
                            currentStationId = currentId,
                            parentId = inferredParent,
                            shuffleEnabled = shuffleSnapshot
                        )
                    }
                }
                future.set(MediaSession.MediaItemsWithStartPosition(resolved, safeIndex, startPositionMs))
            }
            return future
        }

        override fun onPlaybackResumption(
            mediaSession: MediaSession,
            controller: MediaSession.ControllerInfo
        ): ListenableFuture<MediaSession.MediaItemsWithStartPosition> {
            val future = SettableFuture.create<MediaSession.MediaItemsWithStartPosition>()

            serviceScope.launch {
                val hiddenIds = RadioApp.instance.repository.getHiddenStationIdsSync()
                    .union(cachedHiddenIds)
                val snapshot = withContext(Dispatchers.IO) {
                    PlaybackQueueStore.load(applicationContext)
                }

                val restoredStations = if (snapshot != null && snapshot.stations.isNotEmpty()) {
                    val allowHidden = snapshot.parentId == MediaItemConverter.TAB_HIDDEN
                    PlaylistQueueHelper.filterStationsForQueue(
                        snapshot.stations,
                        hiddenIds,
                        allowHidden = allowHidden
                    )
                } else {
                    emptyList()
                }

                if (snapshot != null && restoredStations.isNotEmpty()) {
                    isRestoringQueue = true
                    try {
                        player.shuffleModeEnabled = snapshot.shuffleEnabled
                    } finally {
                        isRestoringQueue = false
                    }
                    activeQueueParentId = snapshot.parentId
                    val items = restoredStations.map {
                        MediaItemConverter.stationToMediaItem(it, snapshot.parentId)
                    }
                    val startIndex = restoredStations.indexOfFirst {
                        it.id == snapshot.currentStationId
                    }.coerceAtLeast(0)
                    val resolved = items.map { resolveMediaItem(it) }
                    DiagnosticLogger.log(
                        "RadioMediaService",
                        "onPlaybackResumption() restored ${resolved.size} items (parent=${snapshot.parentId}, shuffle=${snapshot.shuffleEnabled}, startIndex=$startIndex)"
                    )
                    future.set(
                        MediaSession.MediaItemsWithStartPosition(
                            resolved,
                            startIndex,
                            C.TIME_UNSET
                        )
                    )
                    return@launch
                }

                // Fallback when no prior playback queue was saved yet
                val recents = RadioApp.instance.repository.getRecentStationsSync(30)
                val items = if (recents.isNotEmpty()) {
                    recents.map { MediaItemConverter.stationToMediaItem(it, MediaItemConverter.TAB_RECENT) }
                } else {
                    PlaylistQueueHelper.filterStationsForQueue(CuratedStations.ROMANIA_STARTER_STATIONS, hiddenIds)
                        .map { MediaItemConverter.stationToMediaItem(it, MediaItemConverter.TAB_RECENT) }
                }
                playlistCache[MediaItemConverter.TAB_RECENT] = items
                val resolved = items.map { resolveMediaItem(it) }
                future.set(
                    MediaSession.MediaItemsWithStartPosition(
                        resolved,
                        /* startIndex = */ 0,
                        /* startPositionMs = */ C.TIME_UNSET
                    )
                )
            }
            return future
        }
    }

    override fun onDestroy() {
        DiagnosticLogger.log("RadioMediaService", "onDestroy() service stopping")
        autoPlayJob?.cancel()
        cancelNetworkRecovery(clearIntent = true)
        mediaLibrarySession?.run {
            player.release()
            release()
            mediaLibrarySession = null
        }
        serviceScope.cancel()
        super.onDestroy()
    }
}
