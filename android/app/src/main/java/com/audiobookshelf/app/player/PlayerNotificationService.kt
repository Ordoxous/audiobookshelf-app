package com.audiobookshelf.app.player

import android.annotation.SuppressLint
import android.app.*
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.ImageDecoder
import android.hardware.Sensor
import android.hardware.SensorManager
import android.net.*
import android.os.*
import android.provider.MediaStore
import android.provider.Settings
import android.support.v4.media.MediaBrowserCompat
import android.support.v4.media.MediaDescriptionCompat
import android.support.v4.media.MediaMetadataCompat
import android.support.v4.media.session.MediaControllerCompat
import android.support.v4.media.session.MediaSessionCompat
import androidx.media.VolumeProviderCompat
import android.media.AudioManager
import android.support.v4.media.session.PlaybackStateCompat
import android.util.Log
import androidx.annotation.RequiresApi
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import androidx.media.MediaBrowserServiceCompat
import androidx.media.utils.MediaConstants
import com.audiobookshelf.app.BuildConfig
import com.audiobookshelf.app.R
import com.audiobookshelf.app.data.*
import com.audiobookshelf.app.data.DeviceInfo
import com.audiobookshelf.app.device.DeviceManager
import com.audiobookshelf.app.managers.DbManager
import com.audiobookshelf.app.managers.SleepTimerManager
import com.audiobookshelf.app.media.AutoProgressText
import com.audiobookshelf.app.media.DownloadGrouping
import com.audiobookshelf.app.media.LocalAutoMedia
import com.audiobookshelf.app.media.LocalProgressSync
import com.audiobookshelf.app.media.MediaManager
import com.audiobookshelf.app.media.MediaSearchMatcher
import com.audiobookshelf.app.media.MediaProgressSyncer
import com.audiobookshelf.app.media.getUriToAbsIconDrawable
import com.audiobookshelf.app.media.getUriToDrawable
import com.audiobookshelf.app.plugins.AbsLogger
import com.audiobookshelf.app.server.ApiHandler
import com.google.android.exoplayer2.*
import com.google.android.exoplayer2.audio.AudioAttributes
import com.google.android.exoplayer2.ext.mediasession.MediaSessionConnector
import com.google.android.exoplayer2.ext.mediasession.MediaSessionConnector.CustomActionProvider
import com.google.android.exoplayer2.ext.mediasession.TimelineQueueNavigator
import com.google.android.exoplayer2.extractor.DefaultExtractorsFactory
import com.google.android.exoplayer2.extractor.mp3.Mp3Extractor
import com.google.android.exoplayer2.source.MediaSource
import com.google.android.exoplayer2.source.ProgressiveMediaSource
import com.google.android.exoplayer2.source.hls.HlsMediaSource
import com.google.android.exoplayer2.ui.PlayerNotificationManager
import com.google.android.exoplayer2.upstream.*
import java.util.*
import kotlin.concurrent.schedule
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicBoolean
import androidx.car.app.connection.CarConnection
import androidx.lifecycle.Observer
import kotlin.math.abs
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull

const val SLEEP_TIMER_WAKE_UP_EXPIRATION = 120000L // 2m
const val PLAYER_CAST = "cast-player"
const val PLAYER_EXO = "exo-player"

class PlayerNotificationService : MediaBrowserServiceCompat() {

  companion object {
    var isStarted = false
    var isClosed = false
    var isUnmeteredNetwork = false
    var hasNetworkConnectivity = false // Not 100% reliable has internet
    var isSwitchingPlayer = false // Used when switching between cast player and exoplayer
  }

  private val tag = "PlayerNotificationServ"

  interface ClientEventEmitter {
    fun onPlaybackSession(playbackSession: PlaybackSession)
    fun onPlaybackClosed()
    fun onPlayingUpdate(isPlaying: Boolean)
    fun onMetadata(metadata: PlaybackMetadata)
    fun onSleepTimerEnded(currentPosition: Long)
    fun onSleepTimerSet(sleepTimeRemaining: Int, isAutoSleepTimer: Boolean)
    fun onLocalMediaProgressUpdate(localMediaProgress: LocalMediaProgress)
    fun onPlaybackFailed(errorMessage: String)
    fun onMediaPlayerChanged(mediaPlayer: String)
    fun onProgressSyncFailing()
    fun onProgressSyncSuccess()
    fun onNetworkMeteredChanged(isUnmetered: Boolean)
    fun onMediaItemHistoryUpdated(mediaItemHistory: MediaItemHistory)
    fun onPlaybackSpeedChanged(playbackSpeed: Float)
  }
  private val binder = LocalBinder()

  var clientEventEmitter: ClientEventEmitter? = null

  private lateinit var ctx: Context
  private lateinit var mediaSessionConnector: MediaSessionConnector
  private lateinit var playerNotificationManager: PlayerNotificationManager
  lateinit var mediaSession: AutoMediaSession
  private var remoteVolumeProvider: VolumeProviderCompat? = null
  private lateinit var transportControls: MediaControllerCompat.TransportControls

  lateinit var mediaManager: MediaManager
  lateinit var apiHandler: ApiHandler

  lateinit var mPlayer: ExoPlayer
  lateinit var currentPlayer: Player
  var castPlayer: CastPlayer? = null

  lateinit var sleepTimerManager: SleepTimerManager
  lateinit var mediaProgressSyncer: MediaProgressSyncer

  private var notificationId = 10
  private var channelId = "audiobookshelf_channel"
  private var channelName = "Audiobookshelf Channel"

  var currentPlaybackSession: PlaybackSession? = null
  private var initialPlaybackRate: Float? = null

  private val metadataScope = CoroutineScope(Dispatchers.Main + SupervisorJob())
  private var metadataArtJob: Job? = null

  private var isAndroidAuto = false

  // The following are used for the shake detection
  private var isShakeSensorRegistered: Boolean = false
  private var mSensorManager: SensorManager? = null
  private var mAccelerometer: Sensor? = null
  private var mShakeDetector: ShakeDetector? = null
  private var shakeSensorUnregisterTask: TimerTask? = null

  // These are used to trigger reloading if
  private var forceReloadingAndroidAuto: Boolean = false
  private var firstLoadDone: Boolean = false

  fun isBrowseTreeInitialized(): Boolean {
    return this::browseTree.isInitialized
  }

  // Cache latest search so it wont trigger again when returning from series for example
  private var cachedSearch: String = ""
  private var cachedSearchResults: MutableList<MediaBrowserCompat.MediaItem> = mutableListOf()

  /*
     Service related stuff
  */
  override fun onBind(intent: Intent): IBinder? {
    Log.d(tag, "onBind")

    // Android Auto Media Browser Service
    if (SERVICE_INTERFACE == intent.action) {
      Log.d(tag, "Is Media Browser Service")
      return super.onBind(intent)
    }
    return binder
  }

  inner class LocalBinder : Binder() {
    // Return this instance of LocalService so clients can call public methods
    fun getService(): PlayerNotificationService = this@PlayerNotificationService
  }

  // onStartCommand has run. When only bound (Android Auto starts us by binding), Android destroys
  // the service as soon as the car disconnects and unbinds, taking the paused book with it.
  internal var receivedStartCommand = false

  /**
   * Called once the service is in the foreground, where starting it is allowed even from the
   * background, so it outlives the clients bound to it.
   */
  fun ensureStarted() {
    if (receivedStartCommand) return
    try {
      startService(Intent(this, PlayerNotificationService::class.java))
      receivedStartCommand = true
    } catch (e: Exception) {
      AbsLogger.error(tag, "ensureStarted: Could not start service ($e)")
    }
  }

  override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
    isStarted = true
    receivedStartCommand = true
    Log.d(tag, "onStartCommand $startId")

    // A null intent means the system restarted this sticky service after killing it (low memory,
    // nightly maintenance, WebView update, #2115). Restore the book that was playing, paused, so the
    // notification, lock screen and car controls can resume it. Starting playback by itself isn't
    // allowed from the background on newer Android versions, and could surprise the listener anyway.
    if (intent == null && currentPlaybackSession == null) {
      mainHandler.post {
        if (currentPlaybackSession == null && wasListeningRecently(RESTORE_AFTER_KILL_MAX_AGE_MS)) {
          AbsLogger.info(tag, "onStartCommand: Restarted by the system, restoring last session paused")
          prepareLastSession(false)
        }
      }
    }

    return START_STICKY
  }

  // Restore only if listening stopped at most this long ago, to avoid a stale paused notification
  private val RESTORE_AFTER_KILL_MAX_AGE_MS = 60L * 60 * 1000

  /** Something was played here within [maxAgeMs] (last session or downloaded item progress) */
  private fun wasListeningRecently(maxAgeMs: Long): Boolean {
    val lastSessionAt = DeviceManager.deviceData.lastPlaybackSession?.updatedAt ?: 0L
    val lastLocalAt = DeviceManager.dbManager.getAllLocalMediaProgress().maxOfOrNull { it.lastUpdate } ?: 0L
    return System.currentTimeMillis() - maxOf(lastSessionAt, lastLocalAt) <= maxAgeMs
  }

  @Deprecated("Deprecated in Java")
  override fun onStart(intent: Intent?, startId: Int) {
    Log.d(tag, "onStart $startId")
  }

  @RequiresApi(Build.VERSION_CODES.O)
  private fun createNotificationChannel(channelId: String, channelName: String): String {
    val chan = NotificationChannel(channelId, channelName, NotificationManager.IMPORTANCE_LOW)
    chan.lightColor = Color.DKGRAY
    chan.lockscreenVisibility = Notification.VISIBILITY_PUBLIC
    val service = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
    service.createNotificationChannel(chan)
    return channelId
  }

  // detach player
  override fun onDestroy() {
    try {
      val connectivityManager =
              getSystemService(ConnectivityManager::class.java) as ConnectivityManager
      connectivityManager.unregisterNetworkCallback(networkCallback)
    } catch (error: Exception) {
      Log.e(tag, "Error unregistering network listening callback $error")
    }

    Log.d(tag, "onDestroy")
    isStarted = false
    isClosed = true
    DeviceManager.widgetUpdater?.onPlayerChanged(this)

    chapterWatchHandler.removeCallbacksAndMessages(null)
    carConnection?.type?.removeObserver(carConnectionObserver)
    playerNotificationManager.setPlayer(null)
    mPlayer.release()
    castPlayer?.release()
    mediaSession.release()
    mediaProgressSyncer.reset()
    metadataScope.cancel()
    browseScope.cancel()

    super.onDestroy()
  }

  // removing service when user swipe out our app
  override fun onTaskRemoved(rootIntent: Intent?) {
    super.onTaskRemoved(rootIntent)
    Log.d(tag, "onTaskRemoved")

    receivedStartCommand = false
    stopSelf()
  }

  override fun onCreate() {
    Log.d(tag, "onCreate")
    super.onCreate()
    ctx = this

    // Initialize Paper
    DbManager.initialize(ctx)

    // Initialize widget
    DeviceManager.initializeWidgetUpdater(ctx)

    // To listen for network change from metered to unmetered
    val networkRequest =
            NetworkRequest.Builder()
                    .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                    .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
                    .addCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
                    .build()
    val connectivityManager =
            getSystemService(ConnectivityManager::class.java) as ConnectivityManager
    connectivityManager.registerNetworkCallback(networkRequest, networkCallback)

    DbManager.initialize(ctx)

    // Initialize API
    apiHandler = ApiHandler(ctx)

    // Initialize sleep timer
    sleepTimerManager = SleepTimerManager(this)

    // Initialize Media Progress Syncer
    mediaProgressSyncer = MediaProgressSyncer(this, apiHandler)

    // Initialize shake sensor
    Log.d(tag, "onCreate Register sensor listener ${mAccelerometer?.isWakeUpSensor}")
    initSensor()

    // Initialize media manager
    mediaManager = MediaManager(apiHandler, ctx)

    channelId =
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
              createNotificationChannel(channelId, channelName)
            } else ""

    val sessionActivityPendingIntent =
            packageManager?.getLaunchIntentForPackage(packageName)?.let { sessionIntent ->
              PendingIntent.getActivity(this, 0, sessionIntent, PendingIntent.FLAG_IMMUTABLE)
            }

    mediaSession =
            AutoMediaSession(this, tag).apply {
              setSessionActivity(sessionActivityPendingIntent)
              isActive = true
              // Keep the previous/next slots for skip buttons even when a book has no chapters, so
              // the jump and speed buttons don't move between books
              setExtras(Bundle().apply {
                putBoolean(MediaConstants.SESSION_EXTRAS_KEY_SLOT_RESERVATION_SKIP_TO_PREV, true)
                putBoolean(MediaConstants.SESSION_EXTRAS_KEY_SLOT_RESERVATION_SKIP_TO_NEXT, true)
              })
            }

    val mediaController = MediaControllerCompat(ctx, mediaSession.sessionToken)

    // This is for Media Browser
    sessionToken = mediaSession.sessionToken

    val builder = PlayerNotificationManager.Builder(ctx, notificationId, channelId)

    builder.setMediaDescriptionAdapter(AbMediaDescriptionAdapter(mediaController, this))
    builder.setNotificationListener(PlayerNotificationListener(this))

    playerNotificationManager = builder.build()
    playerNotificationManager.setMediaSessionToken(mediaSession.sessionToken)
    playerNotificationManager.setUsePlayPauseActions(true)
    playerNotificationManager.setUseNextAction(false)
    playerNotificationManager.setUsePreviousAction(false)
    playerNotificationManager.setUseChronometer(false)
    playerNotificationManager.setUseStopAction(false)
    playerNotificationManager.setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
    playerNotificationManager.setPriority(NotificationCompat.PRIORITY_MAX)
    playerNotificationManager.setUseFastForwardActionInCompactView(true)
    playerNotificationManager.setUseRewindActionInCompactView(true)
    playerNotificationManager.setSmallIcon(R.drawable.icon_monochrome)

    // Unknown action
    playerNotificationManager.setBadgeIconType(NotificationCompat.BADGE_ICON_LARGE)

    transportControls = mediaController.transportControls

    mediaSessionConnector = MediaSessionConnector(mediaSession)
    // Without this, the connector's default metadata provider rebuilds metadata from the
    // player's own state on media item transitions/timeline changes, dropping the cover art
    // bitmap that PlaybackSession.resolveCoverBitmapAsync resolves separately.
    mediaSessionConnector.setMediaMetadataProvider { _ ->
      val meta = currentPlaybackSession?.getMediaMetadataCompat(ctx)
        ?: return@setMediaMetadataProvider MediaMetadataCompat.Builder().build()
      val ch = getCurrentBookChapter() ?: return@setMediaMetadataProvider meta
      // Report the chapter (not the whole book) to Android Auto and show its title
      val author = currentPlaybackSession?.displayAuthor ?: ""
      val chapterLine = if (ch.title.isNullOrBlank()) author else "${ch.title} \u2022 $author"
      MediaMetadataCompat.Builder(meta)
        .putLong(MediaMetadataCompat.METADATA_KEY_DURATION, ch.endMs - ch.startMs)
        .putString(MediaMetadataCompat.METADATA_KEY_ARTIST, chapterLine)
        .putString(MediaMetadataCompat.METADATA_KEY_DISPLAY_SUBTITLE, chapterLine)
        .build()
    }
    val queueNavigator = ChapterQueueNavigator()

    setMediaSessionConnectorPlaybackActions()
    mediaSessionConnector.setQueueNavigator(queueNavigator)
    mediaSessionConnector.setPlaybackPreparer(MediaSessionPlaybackPreparer(this))

    mediaSession.setCallback(MediaSessionCallback(this))

    initializeMPlayer()
    currentPlayer = mPlayer

    carConnection = CarConnection(this).also { it.type.observeForever(carConnectionObserver) }
  }

  private var carConnection: CarConnection? = null
  /** Connected to Android Auto (projection) or running on Android Automotive */
  var isCarConnected = false
    private set
  private val carConnectionObserver = Observer<Int> { type ->
    val connected = type == CarConnection.CONNECTION_TYPE_PROJECTION || type == CarConnection.CONNECTION_TYPE_NATIVE
    if (connected == isCarConnected) return@Observer
    isCarConnected = connected
    AbsLogger.info(tag, "Car connection changed: connected=$connected (type=$type)")
    // Voice seeks ("rewind 30 seconds") need ACTION_SEEK_TO
    setMediaSessionConnectorPlaybackActions()
  }

  private fun initializeMPlayer() {
    val customLoadControl: LoadControl =
            DefaultLoadControl.Builder()
                    .setBufferDurationsMs(
                            1000 * 20, // 20s min buffer
                            1000 * 45, // 45s max buffer
                            1000 * 5, // 5s playback start
                            1000 * 20 // 20s playback rebuffer
                    )
                    .build()

    mPlayer =
            ExoPlayer.Builder(this)
                    .setLoadControl(customLoadControl)
                    .setSeekBackIncrementMs(deviceSettings.jumpBackwardsTimeMs)
                    .setSeekForwardIncrementMs(deviceSettings.jumpForwardTimeMs)
                    .build()
    mPlayer.setHandleAudioBecomingNoisy(true)
    mPlayer.addListener(PlayerListener(this))
    val audioAttributes: AudioAttributes =
            AudioAttributes.Builder()
                    .setUsage(C.USAGE_MEDIA)
                    .setContentType(C.AUDIO_CONTENT_TYPE_SPEECH)
                    .build()
    mPlayer.setAudioAttributes(audioAttributes, true)

    // attach player to playerNotificationManager
    playerNotificationManager.setPlayer(mPlayer)

    mediaSessionConnector.setPlayer(chapterAware(mPlayer))
  }

  /*
    User callable methods
  */
  fun preparePlayer(
          playbackSession: PlaybackSession,
          playWhenReady: Boolean,
          playbackRate: Float?
  ) {
    if (!isStarted) {
      Log.i(tag, "preparePlayer: foreground service not started - Starting service --")
      Intent(ctx, PlayerNotificationService::class.java).also { intent ->
        ContextCompat.startForegroundService(ctx, intent)
      }
    }

    // TODO: When an item isFinished the currentTime should be reset to 0
    //        will reset the time if currentTime is within 5s of duration (for android auto)
    Log.d(
            tag,
            "Prepare Player Session Current Time=${playbackSession.currentTime}, Duration=${playbackSession.duration}"
    )
    if (playbackSession.duration - playbackSession.currentTime < 5) {
      Log.d(tag, "Prepare Player Session is finished, so restart it")
      playbackSession.currentTime = 0.0
    }

    isClosed = false

    val mediaItems = playbackSession.getMediaItems(ctx)
    val playbackRateToUse = playbackRate ?: initialPlaybackRate ?: 1f
    initialPlaybackRate = playbackRate

    // Set actions on Android Auto like jump forward/backward
    setMediaSessionConnectorCustomActions(playbackSession)

    playbackSession.mediaPlayer = getMediaPlayer()

    if (playbackSession.mediaPlayer == PLAYER_CAST && playbackSession.isLocal) {
      Log.w(tag, "Cannot cast local media item - switching player")
      currentPlaybackSession = null
      switchToPlayer(false)
      playbackSession.mediaPlayer = getMediaPlayer()
    }

    if (playbackSession.mediaPlayer == PLAYER_CAST) {
      // If cast-player is the first player to be used
      mediaSessionConnector.setPlayer(chapterAware(castPlayer))
      playerNotificationManager.setPlayer(castPlayer)
    }

    currentPlaybackSession = playbackSession
    DeviceManager.setLastPlaybackSession(
            playbackSession
    ) // Save playback session to use when app is closed

    metadataArtJob?.cancel()
    metadataArtJob =
            playbackSession.resolveCoverBitmapAsync(ctx, metadataScope) {
              mediaSessionConnector.invalidateMediaSessionMetadata()
            }
    mediaSessionConnector.invalidateMediaSessionMetadata()
    mediaSession.playingMediaId = browseMediaId(playbackSession)
    mediaSessionConnector.setCustomErrorMessage(null) // Clear a previous "no search match" error
    publishQueue()
    preparedStartMs = playbackSession.currentTimeMs
    preparedLocalProgressUpdate = if (playbackSession.isLocal) {
      DeviceManager.dbManager.getLocalMediaProgress(playbackSession.localMediaProgressId)?.lastUpdate ?: 0L
    } else 0L

    AbsLogger.info("PlayerNotificationService", "preparePlayer: Started playback session for item ${currentPlaybackSession?.mediaItemId}. MediaPlayer ${currentPlaybackSession?.mediaPlayer}")
    // Notify client
    clientEventEmitter?.onPlaybackSession(playbackSession)

    // Update widget
    DeviceManager.widgetUpdater?.onPlayerChanged(this)

    if (mediaItems.isEmpty()) {
      Log.e(tag, "Invalid playback session no media items to play")
      currentPlaybackSession = null
      return
    }

    if (mPlayer == currentPlayer) {
      val mediaSource: MediaSource

      if (playbackSession.isLocal) {
        AbsLogger.info("PlayerNotificationService", "preparePlayer: Playing local item ${currentPlaybackSession?.mediaItemId}.")
        val dataSourceFactory = DefaultDataSource.Factory(ctx)

        val extractorsFactory = DefaultExtractorsFactory()
        extractorsFactory.setConstantBitrateSeekingEnabled(true)

        if (DeviceManager.deviceData.deviceSettings?.enableMp3IndexSeeking == true) {
          // @see
          // https://exoplayer.dev/troubleshooting.html#why-is-seeking-inaccurate-in-some-mp3-files
          extractorsFactory.setMp3ExtractorFlags(Mp3Extractor.FLAG_ENABLE_INDEX_SEEKING)
        }

        mediaSource =
                ProgressiveMediaSource.Factory(dataSourceFactory, extractorsFactory)
                        .createMediaSource(mediaItems[0])
      } else if (!playbackSession.isHLS) {
        AbsLogger.info("PlayerNotificationService", "preparePlayer: Direct playing item ${currentPlaybackSession?.mediaItemId}.")
        val dataSourceFactory = DefaultHttpDataSource.Factory()

        val extractorsFactory = DefaultExtractorsFactory()
        extractorsFactory.setConstantBitrateSeekingEnabled(true)

        if (DeviceManager.deviceData.deviceSettings?.enableMp3IndexSeeking == true) {
          // @see
          // https://exoplayer.dev/troubleshooting.html#why-is-seeking-inaccurate-in-some-mp3-files
          extractorsFactory.setMp3ExtractorFlags(Mp3Extractor.FLAG_ENABLE_INDEX_SEEKING)
        }

        dataSourceFactory.setUserAgent(channelId)
        mediaSource =
                ProgressiveMediaSource.Factory(dataSourceFactory, extractorsFactory)
                        .createMediaSource(mediaItems[0])
      } else {
        AbsLogger.info("PlayerNotificationService", "preparePlayer: Playing HLS stream of item ${currentPlaybackSession?.mediaItemId}.")
        val dataSourceFactory = DefaultHttpDataSource.Factory()
        dataSourceFactory.setUserAgent(channelId)
        dataSourceFactory.setDefaultRequestProperties(
                hashMapOf("Authorization" to "Bearer ${DeviceManager.token}")
        )
        mediaSource = HlsMediaSource.Factory(dataSourceFactory).createMediaSource(mediaItems[0])
      }
      mPlayer.setMediaSource(mediaSource)

      // Add remaining media items if multi-track
      if (mediaItems.size > 1) {
        currentPlayer.addMediaItems(mediaItems.subList(1, mediaItems.size))
        Log.d(tag, "currentPlayer total media items ${currentPlayer.mediaItemCount}")

        val currentTrackIndex = playbackSession.getCurrentTrackIndex()
        val currentTrackTime = playbackSession.getCurrentTrackTimeMs()
        Log.d(
                tag,
                "currentPlayer current track index $currentTrackIndex & current track time $currentTrackTime"
        )
        currentPlayer.seekTo(currentTrackIndex, currentTrackTime)
      } else {
        currentPlayer.seekTo(playbackSession.currentTimeMs)
      }

      Log.d(
              tag,
              "Prepare complete for session ${currentPlaybackSession?.displayTitle} | ${currentPlayer.mediaItemCount}"
      )
      currentPlayer.playWhenReady = playWhenReady
      currentPlayer.setPlaybackSpeed(playbackRateToUse)

      currentPlayer.prepare()
    } else if (castPlayer != null) {
      val currentTrackIndex = playbackSession.getCurrentTrackIndex()
      val currentTrackTime = playbackSession.getCurrentTrackTimeMs()
      val mediaType = playbackSession.mediaType
      Log.d(tag, "Loading cast player $currentTrackIndex $currentTrackTime $mediaType")

      castPlayer?.load(
              mediaItems,
              currentTrackIndex,
              currentTrackTime,
              playWhenReady,
              playbackRateToUse,
              mediaType
      )
    }
  }

  private fun setMediaSessionConnectorCustomActions(playbackSession: PlaybackSession) {
    val mediaItems = playbackSession.getMediaItems(ctx)
    val customActionProviders =
            mutableListOf(
                    JumpBackwardCustomActionProvider(),
                    JumpForwardCustomActionProvider(),
                    ChangePlaybackSpeedCustomActionProvider() // Will be pushed to far left
            )
    if (playbackSession.mediaPlayer != PLAYER_CAST && mediaItems.size > 1) {
      customActionProviders.addAll(
              listOf(
                      SkipBackwardCustomActionProvider(),
                      SkipForwardCustomActionProvider(),
              )
      )
    }
    mediaSessionConnector.setCustomActionProviders(*customActionProviders.toTypedArray())
  }

  fun setMediaSessionConnectorPlaybackActions() {
    var playbackActions =
            PlaybackStateCompat.ACTION_PLAY_PAUSE or
                    PlaybackStateCompat.ACTION_PLAY or
                    PlaybackStateCompat.ACTION_PAUSE or
                    PlaybackStateCompat.ACTION_FAST_FORWARD or
                    PlaybackStateCompat.ACTION_REWIND or
                    PlaybackStateCompat.ACTION_STOP

    // In the car, seeking is always on so voice commands like "rewind 30 seconds" work
    // (positions are chapter-relative, see ChapterAwarePlayer)
    if (deviceSettings.allowSeekingOnMediaControls || isCarConnected) {
      playbackActions = playbackActions or PlaybackStateCompat.ACTION_SEEK_TO
    }
    mediaSessionConnector.setEnabledPlaybackActions(playbackActions)
  }

  fun handlePlayerPlaybackError(errorMessage: String) {
    // On error and was attempting to direct play - fallback to transcode
    currentPlaybackSession?.let { playbackSession ->
      if (playbackSession.isDirectPlay) {
        val playItemRequestPayload = getPlayItemRequestPayload(true)
        Log.d(tag, "Fallback to transcode $playItemRequestPayload.mediaPlayer")

        val libraryItemId = playbackSession.libraryItemId ?: "" // Must be true since direct play
        val episodeId = playbackSession.episodeId
        mediaProgressSyncer.stop(false) {
          apiHandler.playLibraryItem(libraryItemId, episodeId, playItemRequestPayload) {
            if (it == null) { // Play request failed
              clientEventEmitter?.onPlaybackFailed(errorMessage)
              closePlayback(true)
            } else {
              Handler(Looper.getMainLooper()).post { preparePlayer(it, true, null) }
            }
          }
        }
      } else {
        clientEventEmitter?.onPlaybackFailed(errorMessage)
        closePlayback(true)
      }
    }
  }

  fun handlePlaybackEnded() {
    Log.d(tag, "handlePlaybackEnded")
    if (isCarConnected && currentPlaybackSession?.isPodcastEpisode == true) {
      Log.d(tag, "Podcast playback ended on android auto")
      val libraryItem = currentPlaybackSession?.libraryItem ?: return

      // Need to sync with server to set as finished
      mediaProgressSyncer.finished {
        // Need to reload media progress
        mediaManager.loadServerUserMediaProgress {
          val podcast = libraryItem.media as Podcast
          val nextEpisode = podcast.getNextUnfinishedEpisode(libraryItem.id, mediaManager)
          Log.d(tag, "handlePlaybackEnded nextEpisode=$nextEpisode")
          nextEpisode?.let { podcastEpisode ->
            mediaManager.play(libraryItem, podcastEpisode, getPlayItemRequestPayload(false)) {
              if (it == null) {
                Log.e(tag, "Failed to play library item")
              } else {
                val playbackRate = mediaManager.getSavedPlaybackRate()
                Handler(Looper.getMainLooper()).post { preparePlayer(it, true, playbackRate) }
              }
            }
          }
        }
      }
    }
  }

  fun startNewPlaybackSession() {
    currentPlaybackSession?.let { playbackSession ->
      Log.i(tag, "Starting new playback session for ${playbackSession.displayTitle}")

      val forceTranscode = playbackSession.isHLS // If already HLS then force
      val playItemRequestPayload = getPlayItemRequestPayload(forceTranscode)

      val libraryItemId = playbackSession.libraryItemId ?: "" // Must be true since direct play
      val episodeId = playbackSession.episodeId
      mediaProgressSyncer.stop(false) {
        apiHandler.playLibraryItem(libraryItemId, episodeId, playItemRequestPayload) {
          if (it == null) {
            Log.e(tag, "Failed to start new playback session")
          } else {
            Log.d(
                    tag,
                    "New playback session response from server with session id ${it.id} for \"${it.displayTitle}\""
            )
            Handler(Looper.getMainLooper()).post { preparePlayer(it, true, null) }
          }
        }
      }
    }
  }

  fun switchToPlayer(useCastPlayer: Boolean) {
    val wasPlaying = currentPlayer.isPlaying
    if (useCastPlayer) {
      if (currentPlayer == castPlayer) {
        Log.d(tag, "switchToPlayer: Already using Cast Player " + castPlayer?.deviceInfo)
        return
      } else {
        Log.d(tag, "switchToPlayer: Switching to cast player from exo player stop exo player")
        mPlayer.stop()
      }
    } else {
      if (currentPlayer == mPlayer) {
        Log.d(tag, "switchToPlayer: Already using Exo Player " + mPlayer.deviceInfo)
        return
      } else if (castPlayer != null) {
        Log.d(tag, "switchToPlayer: Switching to exo player from cast player stop cast player")
        castPlayer?.stop()
      }
    }

    if (currentPlaybackSession == null) {
      Log.e(tag, "switchToPlayer: No Current playback session")
    } else {
      isSwitchingPlayer = true
    }

    // Playback session in progress syncer is a copy that is up-to-date so replace current here with
    // that
    //  TODO: bad design here implemented to prevent the session in MediaProgressSyncer from
    // changing while syncing
    if (mediaProgressSyncer.currentPlaybackSession != null) {
      currentPlaybackSession = mediaProgressSyncer.currentPlaybackSession?.clone()
    }

    currentPlayer =
            if (useCastPlayer) {
              Log.d(tag, "switchToPlayer: Using Cast Player " + castPlayer?.deviceInfo)
              mediaSessionConnector.setPlayer(chapterAware(castPlayer))
              playerNotificationManager.setPlayer(castPlayer)
              setMediaSessionToCastVolume()
              castPlayer as CastPlayer
            } else {
              Log.d(tag, "switchToPlayer: Using ExoPlayer")
              mediaSessionConnector.setPlayer(chapterAware(mPlayer))
              playerNotificationManager.setPlayer(mPlayer)
              setMediaSessionToLocalVolume()
              mPlayer
            }

    clientEventEmitter?.onMediaPlayerChanged(getMediaPlayer())

    currentPlaybackSession?.let {
      Log.d(tag, "switchToPlayer: Starting new playback session ${it.displayTitle}")
      if (wasPlaying) { // media is paused when switching players
        clientEventEmitter?.onPlayingUpdate(false)
      }

      // TODO: Start a new playback session here instead of using the existing
      preparePlayer(it, false, null)
    }
  }

  private fun setMediaSessionToCastVolume() {
    val currentVol = try { castPlayer?.getDeviceVolume() ?: 0 } catch (_: Exception) { 0 }
    val provider = object : VolumeProviderCompat(VolumeProviderCompat.VOLUME_CONTROL_ABSOLUTE, 100, currentVol) {
      override fun onSetVolumeTo(volume: Int) {
        // Clamp, update UI immediately, then send to device
        val clamped = volume.coerceIn(0, 100)
        setCurrentVolume(clamped)
        try { castPlayer?.setDeviceVolume(clamped) } catch (_: Exception) {}
      }

      override fun onAdjustVolume(direction: Int) {
        // Use Android-provided step (−1, 0, +1). Clamp, update UI immediately, then send.
        val current = currentVolume
        val target = (current + direction).coerceIn(0, 100)
        setCurrentVolume(target)
        try { castPlayer?.setDeviceVolume(target) } catch (_: Exception) {}
      }
    }
    remoteVolumeProvider = provider
    mediaSession.setPlaybackToRemote(provider)
  }

  private fun setMediaSessionToLocalVolume() {
    mediaSession.setPlaybackToLocal(AudioManager.STREAM_MUSIC)
    remoteVolumeProvider = null
  }

  fun getCurrentTrackStartOffsetMs(): Long {
    return if (currentPlayer.mediaItemCount > 1) {
      val windowIndex = currentPlayer.currentMediaItemIndex
      val currentTrackStartOffset = currentPlaybackSession?.getTrackStartOffsetMs(windowIndex) ?: 0L
      currentTrackStartOffset
    } else {
      0
    }
  }

  fun getCurrentTime(): Long {
    return currentPlayer.currentPosition + getCurrentTrackStartOffsetMs()
  }

  fun getCurrentTimeSeconds(): Double {
    return getCurrentTime() / 1000.0
  }

  private fun getBufferedTime(): Long {
    return if (currentPlayer.mediaItemCount > 1) {
      val windowIndex = currentPlayer.currentMediaItemIndex
      val currentTrackStartOffset = currentPlaybackSession?.getTrackStartOffsetMs(windowIndex) ?: 0L
      currentPlayer.bufferedPosition + currentTrackStartOffset
    } else {
      currentPlayer.bufferedPosition
    }
  }

  fun getBufferedTimeSeconds(): Double {
    return getBufferedTime() / 1000.0
  }

  fun getDuration(): Long {
    return currentPlaybackSession?.totalDurationMs ?: 0L
  }

  fun getCurrentPlaybackSessionCopy(): PlaybackSession? {
    return currentPlaybackSession?.clone()
  }

  fun getCurrentBookChapter(): BookChapter? {
    return currentPlaybackSession?.getChapterForTime(this.getCurrentTime())
  }

  fun getEndTimeOfChapterOrTrack(): Long? {
    return getCurrentBookChapter()?.endMs ?: currentPlaybackSession?.getCurrentTrackEndTime()
  }

  private fun getNextBookChapter(): BookChapter? {
    return currentPlaybackSession?.getNextChapterForTime(this.getCurrentTime())
  }

  fun getEndTimeOfNextChapterOrTrack(): Long? {
    return getNextBookChapter()?.endMs ?: currentPlaybackSession?.getNextTrackEndTime()
  }

  // Called from PlayerListener play event
  // check with server if progress has updated since last play and sync progress update
  fun checkCurrentSessionProgress(seekBackTime: Long): Boolean {
    if (currentPlaybackSession == null) return true

    mediaProgressSyncer.currentPlaybackSession?.let { playbackSession ->
      if (!DeviceManager.checkConnectivity(ctx)) {
        return true // carry on
      }

      if (playbackSession.isLocal) {

        // Make sure this connection config exists
        val serverConnectionConfig =
                DeviceManager.getServerConnectionConfig(playbackSession.serverConnectionConfigId)
        if (serverConnectionConfig == null) {
          Log.d(
                  tag,
                  "checkCurrentSessionProgress: Local library item server connection config is not saved ${playbackSession.serverConnectionConfigId}"
          )
          return true // carry on
        }

        // Local playback session check if server has updated media progress
        Log.d(
                tag,
                "checkCurrentSessionProgress: Checking if local media progress was updated on server"
        )
        apiHandler.getMediaProgress(
                playbackSession.libraryItemId!!,
                playbackSession.episodeId,
                serverConnectionConfig
        ) { mediaProgress ->
          if (mediaProgress != null &&
                          mediaProgress.lastUpdate > playbackSession.updatedAt &&
                          mediaProgress.currentTime != playbackSession.currentTime
          ) {
            Log.d(
                    tag,
                    "checkCurrentSessionProgress: Media progress was updated since last play time updating from ${playbackSession.currentTime} to ${mediaProgress.currentTime}"
            )
            mediaProgressSyncer.syncFromServerProgress(mediaProgress)

            // Update current playback session stored in PNS since MediaProgressSyncer version is a
            // copy
            mediaProgressSyncer.currentPlaybackSession?.let { updatedPlaybackSession ->
              currentPlaybackSession = updatedPlaybackSession
            }

            Handler(Looper.getMainLooper()).post {
              seekPlayer(playbackSession.currentTimeMs)
              // Should already be playing
              currentPlayer.volume = 1F // Volume on sleep timer might have decreased this
              currentPlaybackSession?.let { mediaProgressSyncer.play(it) }
              clientEventEmitter?.onPlayingUpdate(true)
            }
          } else {
            Handler(Looper.getMainLooper()).post {
              if (seekBackTime > 0L) {
                seekBackward(seekBackTime)
              }

              // Should already be playing
              currentPlayer.volume = 1F // Volume on sleep timer might have decreased this
              mediaProgressSyncer.currentPlaybackSession?.let { playbackSession ->
                mediaProgressSyncer.play(playbackSession)
              }
              clientEventEmitter?.onPlayingUpdate(true)
            }
          }
        }
      } else {
        // Streaming from server so check if playback session still exists on server
        Log.d(
                tag,
                "checkCurrentSessionProgress: Checking if playback session ${playbackSession.id} for server stream is still available"
        )
        apiHandler.getPlaybackSession(playbackSession.id) {
          if (it == null) {
            Log.d(
                    tag,
                    "checkCurrentSessionProgress: Playback session does not exist on server - start new playback session"
            )

            Handler(Looper.getMainLooper()).post {
              currentPlayer.pause()
              startNewPlaybackSession()
            }
          } else {
            Log.d(tag, "checkCurrentSessionProgress: Playback session still available on server")
            Handler(Looper.getMainLooper()).post {
              if (seekBackTime > 0L) {
                seekBackward(seekBackTime)
              }

              currentPlayer.volume = 1F // Volume on sleep timer might have decreased this
              mediaProgressSyncer.currentPlaybackSession?.let { playbackSession ->
                mediaProgressSyncer.play(playbackSession)
              }

              clientEventEmitter?.onPlayingUpdate(true)
            }
          }
        }
      }
    }
    return false
  }

  fun play() {
    if (currentPlayer.isPlaying) {
      Log.d(tag, "Already playing")
      return
    }
    currentPlayer.volume = 1F
    currentPlayer.play()
  }

  fun pause() {
    currentPlayer.pause()
  }

  fun playPause(): Boolean {
    return if (currentPlayer.isPlaying) {
      pause()
      false
    } else {
      play()
      true
    }
  }

  fun seekPlayer(time: Long) {
    var timeToSeek = time
    Log.d(tag, "seekPlayer mediaCount = ${currentPlayer.mediaItemCount} | $timeToSeek")
    if (timeToSeek < 0) {
      Log.w(tag, "seekPlayer invalid time $timeToSeek - setting to 0")
      timeToSeek = 0L
    } else if (timeToSeek > getDuration()) {
      Log.w(tag, "seekPlayer invalid time $timeToSeek - setting to MAX - 2000")
      timeToSeek = getDuration() - 2000L
    }

    if (currentPlayer.mediaItemCount > 1) {
      currentPlaybackSession?.currentTime = timeToSeek / 1000.0
      val newWindowIndex = currentPlaybackSession?.getCurrentTrackIndex() ?: 0
      val newTimeOffset = currentPlaybackSession?.getCurrentTrackTimeMs() ?: 0
      Log.d(tag, "seekPlayer seekTo $newWindowIndex | $newTimeOffset")
      currentPlayer.seekTo(newWindowIndex, newTimeOffset)
    } else {
      currentPlayer.seekTo(timeToSeek)
    }
  }

  fun skipToPrevious() {
    if (deviceSettings.skipButtonsJump) {
      jumpBackward()
      return
    }
    val session = currentPlaybackSession
    val now = getCurrentTime()
    val ch = session?.getChapterForTime(now)
    if (session == null || ch == null) {
      currentPlayer.seekToPrevious()
      return
    }
    // More than 3s into the chapter: restart it. Otherwise go to the previous chapter.
    if (now - ch.startMs > 3000L) {
      seekPlayer(ch.startMs)
    } else {
      val prev = session.chapters.filter { it.startMs < ch.startMs }.maxByOrNull { it.startMs }
      seekPlayer(prev?.startMs ?: ch.startMs)
    }
  }

  fun skipToNext() {
    if (deviceSettings.skipButtonsJump) {
      jumpForward()
      return
    }
    val next = currentPlaybackSession?.getNextChapterForTime(getCurrentTime())
    if (next != null) {
      seekPlayer(next.startMs)
    } else if (currentPlaybackSession?.chapters.isNullOrEmpty()) {
      currentPlayer.seekToNext()
    }
  }

  private fun chapterAware(player: Player?): Player? {
    return player?.let { ChapterAwarePlayer(it, this) }
  }

  // Android Auto extrapolates the progress bar from the last playback state, so when the
  // chapter changes (or the user seeks into another chapter) the session state and metadata
  // (duration, chapter title) must be refreshed.
  private var lastChapterId: Int? = null
  private val chapterWatchHandler = Handler(Looper.getMainLooper())
  private val chapterWatchRunnable = object : Runnable {
    override fun run() {
      refreshChapterState()
      if (!isClosed && currentPlayer.isPlaying) chapterWatchHandler.postDelayed(this, 1000)
    }
  }

  fun refreshChapterState(force: Boolean = false) {
    val id = getCurrentBookChapter()?.id
    if (force || id != lastChapterId) {
      lastChapterId = id
      mediaSessionConnector.invalidateMediaSessionMetadata()
      mediaSessionConnector.invalidateMediaSessionPlaybackState()
    }
  }

  fun startChapterWatch() {
    chapterWatchHandler.removeCallbacks(chapterWatchRunnable)
    chapterWatchHandler.post(chapterWatchRunnable)
  }

  //
  // QUEUE (Android Auto "Up next" list shows chapters, or audio tracks when there are none)
  //
  private fun formatQueueDuration(seconds: Double): String {
    val total = seconds.toLong().coerceAtLeast(0L)
    val h = total / 3600
    val m = (total % 3600) / 60
    val s = total % 60
    return if (h > 0) String.format(Locale.US, "%d:%02d:%02d", h, m, s)
    else String.format(Locale.US, "%d:%02d", m, s)
  }

  fun publishQueue() {
    val session = currentPlaybackSession
    if (session == null) {
      mediaSession.setQueue(null)
      return
    }

    val queueItems: List<MediaSessionCompat.QueueItem> =
      if (session.chapters.isNotEmpty()) {
        session.chapters.mapIndexed { index, chapter ->
          val description = MediaDescriptionCompat.Builder()
            .setMediaId("${session.mediaItemId}__chapter__$index")
            .setTitle(chapter.title?.takeIf { it.isNotBlank() } ?: getString(R.string.auto_chapter_number, index + 1))
            .setSubtitle(formatQueueDuration(chapter.end - chapter.start))
            .build()
          MediaSessionCompat.QueueItem(description, index.toLong())
        }
      } else if (session.audioTracks.size > 1) {
        session.audioTracks.mapIndexed { index, track ->
          val description = MediaDescriptionCompat.Builder()
            .setMediaId("${session.mediaItemId}__track__$index")
            .setTitle(track.title.takeIf { it.isNotBlank() } ?: getString(R.string.auto_track_number, index + 1))
            .setSubtitle(formatQueueDuration(track.duration))
            .build()
          MediaSessionCompat.QueueItem(description, index.toLong())
        }
      } else {
        emptyList()
      }

    // Fix for local images crashing on Android 11 for specific devices
    // https://stackoverflow.com/questions/64186578/android-11-mediastyle-notification-crash/64232958#64232958
    try {
      ctx.grantUriPermission("com.android.systemui", session.getCoverUri(ctx), Intent.FLAG_GRANT_READ_URI_PERMISSION)
    } catch (error: Exception) {
      Log.e(tag, "Grant uri permission error $error")
    }

    mediaSession.setQueueTitle(session.displayTitle)
    mediaSession.setQueue(queueItems.ifEmpty { null })
  }

  fun getActiveQueueItemId(): Long {
    val session = currentPlaybackSession ?: return MediaSessionCompat.QueueItem.UNKNOWN_ID.toLong()
    return if (session.chapters.isNotEmpty()) {
      val now = getCurrentTime()
      val index = session.chapters.indexOfFirst { now >= it.startMs && now < it.endMs }
      if (index >= 0) index.toLong() else MediaSessionCompat.QueueItem.UNKNOWN_ID.toLong()
    } else if (session.audioTracks.size > 1) {
      currentPlayer.currentMediaItemIndex.toLong()
    } else {
      MediaSessionCompat.QueueItem.UNKNOWN_ID.toLong()
    }
  }

  fun skipToQueueItem(id: Long) {
    val session = currentPlaybackSession ?: return
    val index = id.toInt()
    if (session.chapters.isNotEmpty()) {
      val chapter = session.chapters.getOrNull(index) ?: return
      seekPlayer(chapter.startMs)
    } else {
      if (index < 0 || index >= session.audioTracks.size) return
      seekPlayer(session.getTrackStartOffsetMs(index))
    }
    refreshChapterState(true)
    if (!currentPlayer.isPlaying) play()
  }

  inner class ChapterQueueNavigator : MediaSessionConnector.QueueNavigator {
    override fun getSupportedQueueNavigatorActions(player: Player): Long {
      var actions = PlaybackStateCompat.ACTION_PLAY_PAUSE or
              PlaybackStateCompat.ACTION_PLAY or
              PlaybackStateCompat.ACTION_PAUSE
      val session = currentPlaybackSession
      // Previous/next chapter buttons (Android Auto, Bluetooth, lock screen), or jump buttons
      if (session != null && (deviceSettings.skipButtonsJump || session.chapters.isNotEmpty())) {
        actions = actions or
                PlaybackStateCompat.ACTION_SKIP_TO_PREVIOUS or
                PlaybackStateCompat.ACTION_SKIP_TO_NEXT
      }
      if (session != null && (session.chapters.isNotEmpty() || session.audioTracks.size > 1)) {
        actions = actions or PlaybackStateCompat.ACTION_SKIP_TO_QUEUE_ITEM
      }
      return actions
    }

    override fun onTimelineChanged(player: Player) {
      publishQueue()
    }

    override fun onCurrentMediaItemIndexChanged(player: Player) {}

    override fun getActiveQueueItemId(player: Player?): Long = this@PlayerNotificationService.getActiveQueueItemId()

    override fun onSkipToPrevious(player: Player) {
      skipToPrevious()
    }

    override fun onSkipToQueueItem(player: Player, id: Long) {
      skipToQueueItem(id)
    }

    override fun onSkipToNext(player: Player) {
      skipToNext()
    }

    override fun onCommand(player: Player, command: String, extras: Bundle?, cb: ResultReceiver?): Boolean = false
  }

  //
  // RESUME AND VOICE SEARCH (Android Auto, Google Assistant, Bluetooth)
  //
  private var isResumingLastSession = false
  private var resumePlayWhenReady = false

  /** The media ID this item has in browse lists (downloads use their local ID) */
  private fun browseMediaId(session: PlaybackSession): String? =
    if (session.isLocal) session.localEpisodeId?.ifEmpty { null } ?: session.localLibraryItemId
    else session.episodeId?.ifEmpty { null } ?: session.libraryItemId

  private fun startLocalTarget(target: LocalAutoMedia.Target, playWhenReady: Boolean, isResume: Boolean = false) {
    val session = target.item.getPlaybackSession(target.episode, getDeviceInfo())
    preparePlayer(session, playWhenReady, mediaManager.getSavedPlaybackRate())
    if (isResume) {
      DeviceManager.dbManager.getLocalMediaProgress(target.progressId)?.let { progress ->
        // Rewind from when playback was paused on this phone. If the progress last came from the
        // server (another device), its time is when listening stopped there.
        val pausedHere = getRememberedPause(target.progressId)
        val anchor = if (progress.updatedByDevice == false || pausedHere == null) progress.lastUpdate else pausedHere
        armResumeRewind(anchor)
      }
    }
  }

  private val pausePrefs by lazy { getSharedPreferences("abs_auto_resume", Context.MODE_PRIVATE) }

  /** Persists the pause time (auto-rewind's in-memory pause time is lost when the service stops) */
  fun rememberPause(time: Long) {
    val id = currentPlaybackSession?.let { if (it.isLocal) it.localMediaProgressId else it.mediaItemId } ?: return
    pausePrefs.edit().putString("itemId", id).putLong("pausedAt", time).apply()
  }

  private fun getRememberedPause(progressId: String): Long? =
    if (pausePrefs.getString("itemId", null) == progressId) pausePrefs.getLong("pausedAt", 0L).takeIf { it > 0L } else null

  /**
   * Auto-rewind normally uses the in-memory pause time, which is lost when the service stops (e.g. the
   * car was switched off). When resuming the last session, treat the last progress save as the pause
   * so the first play rewinds by the usual amount (clamped to the chapter start, respects the
   * disable auto-rewind setting).
   */
  private fun armResumeRewind(lastUpdate: Long) {
    if (lastUpdate in 1 until System.currentTimeMillis()) {
      PlayerListener.lastPauseTime = lastUpdate
    }
  }

  private val isSyncingLocalProgress = AtomicBoolean(false)
  @Volatile private var lastLocalProgressSyncAt = 0L
  // Local progress of the prepared download when it was loaded, used to tell whether a sync brought newer progress
  @Volatile private var preparedLocalProgressUpdate = 0L
  @Volatile private var preparedStartMs = 0L

  /**
   * Sends listening done offline (saved local sessions) to the server and pulls newer server progress
   * into downloads, the same as the app UI does when it connects. Lets car-only listening reach the
   * server without opening the app. Runs at most once a minute.
   */
  fun syncLocalProgressWithServer() {
    if (DeviceManager.serverConnectionConfig == null) return
    if (System.currentTimeMillis() - lastLocalProgressSyncAt < 60_000L) return
    if (!isSyncingLocalProgress.compareAndSet(false, true)) return
    lastLocalProgressSyncAt = System.currentTimeMillis()
    AbsLogger.info(tag, "syncLocalProgressWithServer: Syncing local progress with ${DeviceManager.serverConnectionConfigName}")

    browseScope.launch {
      try {
        val sent = LocalProgressSync.sync(apiHandler)
        mainHandler.post { applySyncedProgressToPreparedSession() }
        if (!sent) LocalProgressSync.schedule(ctx) // retry in the background
      } catch (e: Exception) {
        AbsLogger.error(tag, "syncLocalProgressWithServer: $e")
      } finally {
        isSyncingLocalProgress.set(false)
      }
    }
  }

  /**
   * If a sync pulled newer progress (e.g. listened on another device) for the download that is loaded
   * but hasn't been played or moved yet, move to the new position. Otherwise the next progress save
   * would write the old position back over it.
   */
  private fun applySyncedProgressToPreparedSession() {
    val session = currentPlaybackSession ?: return
    if (!session.isLocal || currentPlayer.isPlaying) return
    if (abs(getCurrentTime() - preparedStartMs) > 2000L) return // already played or moved
    val progress = DeviceManager.dbManager.getLocalMediaProgress(session.localMediaProgressId) ?: return
    if (progress.lastUpdate <= preparedLocalProgressUpdate || progress.isFinishedForPlayback) return
    val newTimeMs = (progress.currentTime * 1000).toLong()
    if (abs(newTimeMs - preparedStartMs) < 2000L) return

    AbsLogger.info(tag, "applySyncedProgressToPreparedSession: Server progress is newer, moving \"${session.displayTitle}\" from ${preparedStartMs}ms to ${newTimeMs}ms")
    session.currentTime = progress.currentTime
    mediaProgressSyncer.currentPlaybackSession?.currentTime = progress.currentTime
    preparedLocalProgressUpdate = progress.lastUpdate
    preparedStartMs = newTimeMs
    seekPlayer(newTimeMs)
    // The seek reset auto-rewind; base it on when that progress was saved
    armResumeRewind(progress.lastUpdate)
  }

  /**
   * Called when a controller asks to prepare/play without naming an item (connecting to Android Auto,
   * "Hey Google, play Audiobookshelf", the play button with nothing loaded).
   *
   * Picks, in order: the downloaded copy of the last played item, the last streamed item (when
   * connected to that server), the most recently played unfinished download, then the first
   * server item in progress. Never a random download.
   */
  fun prepareLastSession(playWhenReady: Boolean) {
    if (currentPlaybackSession != null) {
      if (playWhenReady) play()
      return
    }
    if (isResumingLastSession) {
      // e.g. play arrives while the prepare from connecting is still loading
      resumePlayWhenReady = resumePlayWhenReady || playWhenReady
      return
    }

    val lastSessionTarget = LocalAutoMedia.getLastSessionTarget()
    if (lastSessionTarget != null) {
      AbsLogger.info(tag, "prepareLastSession: Resuming downloaded item ${lastSessionTarget.item.title} (playWhenReady=$playWhenReady)")
      startLocalTarget(lastSessionTarget, playWhenReady, isResume = true)
      return
    }

    isResumingLastSession = true
    resumePlayWhenReady = playWhenReady
    val finish = { session: PlaybackSession? ->
      Handler(Looper.getMainLooper()).post {
        isResumingLastSession = false
        if (currentPlaybackSession != null) {
          Log.d(tag, "prepareLastSession: Another item started while resuming")
          if (resumePlayWhenReady) play()
        } else if (session != null) {
          preparePlayer(session, resumePlayWhenReady, mediaManager.getSavedPlaybackRate())
        } else {
          val fallback = LocalAutoMedia.getItemsInProgress().firstOrNull()?.target
          if (fallback != null) {
            AbsLogger.info(tag, "prepareLastSession: Resuming most recent download in progress ${fallback.item.title}")
            startLocalTarget(fallback, resumePlayWhenReady, isResume = true)
          } else {
            Log.w(tag, "prepareLastSession: Nothing to resume")
          }
        }
      }
    }

    val last = DeviceManager.deviceData.lastPlaybackSession
    val canResumeStream = last != null && !last.isLocal && !last.libraryItemId.isNullOrEmpty() &&
            last.serverConnectionConfigId != null &&
            last.serverConnectionConfigId == DeviceManager.serverConnectionConfigId &&
            DeviceManager.checkConnectivity(ctx)
    if (canResumeStream) {
      AbsLogger.info(tag, "prepareLastSession: Resuming streamed item ${last!!.displayTitle}")
      apiHandler.playLibraryItem(last.libraryItemId!!, last.episodeId ?: "", getPlayItemRequestPayload(false)) { session ->
        finish(session)
      }
      return
    }

    // No local candidate yet: fall back to downloads in progress, then the server's first item in progress
    if (LocalAutoMedia.getItemsInProgress().isNotEmpty()) {
      finish(null)
      return
    }
    val serverItem = mediaManager.getFirstItem() as? LibraryItem
    if (serverItem == null) {
      finish(null)
      return
    }
    mediaManager.play(serverItem, null, getPlayItemRequestPayload(false)) { finish(it) }
  }

  /**
   * Voice search ("Hey Google, play <title> on Audiobookshelf"). Downloaded items are searched first
   * with fuzzy matching (title, author, series, "<title> by <author>"); then server items already loaded.
   */
  fun playFromSearch(query: String?, extras: Bundle?, playWhenReady: Boolean) {
    val hasQuery = !query.isNullOrBlank() ||
            !extras?.getString(MediaStore.EXTRA_MEDIA_TITLE).isNullOrBlank() ||
            !extras?.getString(MediaStore.EXTRA_MEDIA_ARTIST).isNullOrBlank()
    if (!hasQuery) {
      // "Play Audiobookshelf" with no title means resume
      prepareLastSession(playWhenReady)
      return
    }

    val parsed = LocalAutoMedia.parse(query, extras)
    val localBest = LocalAutoMedia.rank(parsed).firstOrNull()

    // Offline (no server libraries loaded) or a near-certain download match: no need to ask the server
    if (mediaManager.serverLibraries.isEmpty() || (localBest != null && localBest.score >= 0.95)) {
      if (localBest != null) playSearchLocal(query, localBest.candidate.value, playWhenReady) else showSearchNoMatch(query)
      return
    }

    // Online: score server results alongside downloads, so an exact server title beats a weak
    // download match ("dresden files book 2" with only book 1 downloaded). Ties go to the download.
    browseScope.launch {
      val serverBest = try {
        withTimeoutOrNull(6000L) {
          val serverQuery = listOfNotNull(parsed.title.ifEmpty { null }, parsed.author).joinToString(" ")
          val candidates = mediaManager.searchServerBooks(serverQuery).map { item ->
            val bookMeta = item.media.metadata as? BookMetadata
            val series = bookMeta?.series?.firstOrNull()
            MediaSearchMatcher.Candidate(item, item.title, item.authorName, series?.name ?: bookMeta?.seriesName,
                    sequence = series?.sequence)
          }
          MediaSearchMatcher.rank(candidates, parsed).firstOrNull()
        }
      } catch (e: Exception) {
        AbsLogger.error(tag, "playFromSearch: Server search failed: $e")
        null
      }
      mainHandler.post {
        val useServer = serverBest != null && (localBest == null || serverBest.score > localBest.score + 0.05)
        when {
          useServer -> {
            val item = serverBest!!.candidate.value
            val local = LocalAutoMedia.targetForServerItem(item.id)
            if (local != null) {
              playSearchLocal(query, local, playWhenReady)
            } else {
              AbsLogger.info(tag, "playFromSearch: \"$query\" matched server item ${item.title} (score ${serverBest.score})")
              mediaManager.play(item, null, getPlayItemRequestPayload(false)) {
                if (it == null) {
                  Log.e(tag, "playFromSearch: Failed to play library item")
                } else {
                  mainHandler.post { preparePlayer(it, playWhenReady, mediaManager.getSavedPlaybackRate()) }
                }
              }
            }
          }
          localBest != null -> playSearchLocal(query, localBest.candidate.value, playWhenReady)
          else -> showSearchNoMatch(query)
        }
      }
    }
  }

  private fun playSearchLocal(query: String?, target: LocalAutoMedia.Target, playWhenReady: Boolean) {
    AbsLogger.info(tag, "playFromSearch: \"$query\" matched download ${target.item.title}")
    startLocalTarget(target, playWhenReady)
  }

  private fun showSearchNoMatch(query: String?) {
    Log.w(tag, "playFromSearch: No match for \"$query\"")
    mainHandler.removeCallbacks(clearSearchErrorRunnable)
    mediaSessionConnector.setCustomErrorMessage(
            getString(R.string.auto_search_no_match, query ?: ""),
            PlaybackStateCompat.ERROR_CODE_UNKNOWN_ERROR
    )
    // The error state replaces the playback controls, so when something is already loaded only
    // show it briefly; the player keeps playing underneath
    if (currentPlaybackSession != null) {
      mainHandler.postDelayed(clearSearchErrorRunnable, SEARCH_ERROR_DISPLAY_MS)
    }
  }

  /**
   * Whether to load the last book when Android Auto connects. Not when another app is already
   * playing (e.g. a music app that resumed on connect), and not when nothing was listened to here
   * recently, so a driver who uses another app isn't handed an Audiobookshelf card and notification.
   */
  private fun shouldPrepareOnConnect(): Boolean {
    val audioManager = getSystemService(Context.AUDIO_SERVICE) as? AudioManager
    if (audioManager?.isMusicActive == true) {
      AbsLogger.info(tag, "shouldPrepareOnConnect: Other audio is playing, not preparing")
      return false
    }
    if (!wasListeningRecently(PREPARE_ON_CONNECT_MAX_AGE_MS)) {
      AbsLogger.info(tag, "shouldPrepareOnConnect: Nothing listened to in the last 7 days, not preparing")
      return false
    }
    return true
  }
  private val PREPARE_ON_CONNECT_MAX_AGE_MS = 7L * 24 * 60 * 60 * 1000

  private val clearSearchErrorRunnable = Runnable { mediaSessionConnector.setCustomErrorMessage(null) }
  private val SEARCH_ERROR_DISPLAY_MS = 4000L

  fun jumpForward() {
    seekForward(deviceSettings.jumpForwardTimeMs)
  }

  fun jumpBackward() {
    seekBackward(deviceSettings.jumpBackwardsTimeMs)
  }

  fun seekForward(amount: Long) {
    seekPlayer(getCurrentTime() + amount)
  }

  fun seekBackward(amount: Long) {
    seekPlayer(getCurrentTime() - amount)
  }

  fun setPlaybackSpeed(speed: Float) {
    mediaManager.userSettingsPlaybackRate = speed
    currentPlayer.setPlaybackSpeed(speed)

    // Refresh Android Auto actions
    mediaProgressSyncer.currentPlaybackSession?.let { setMediaSessionConnectorCustomActions(it) }
  }

  fun closePlayback(calledOnError: Boolean? = false) {
    Log.d(tag, "closePlayback")
    val config = DeviceManager.serverConnectionConfig

    val isLocal = mediaProgressSyncer.currentIsLocal
    val currentSessionId = mediaProgressSyncer.currentSessionId
    if (mediaProgressSyncer.listeningTimerRunning) {
      Log.i(tag, "About to close playback so stopping media progress syncer first")

      mediaProgressSyncer.stop(
              calledOnError == false
      ) { // If closing on error then do not sync progress (causes exception)
        Log.d(tag, "Media Progress syncer stopped")
        // If not local session then close on server
        if (!isLocal && currentSessionId != "") {
          apiHandler.closePlaybackSession(currentSessionId, config) {
            Log.d(tag, "Closed playback session $currentSessionId")
          }
        }
      }
    } else {
      // If not local session then close on server
      if (!isLocal && currentSessionId != "") {
        apiHandler.closePlaybackSession(currentSessionId, config) {
          Log.d(tag, "Closed playback session $currentSessionId")
        }
      }
    }

    try {
      currentPlayer.stop()
      currentPlayer.clearMediaItems()
    } catch (e: Exception) {
      Log.e(tag, "Exception clearing exoplayer $e")
    }

    currentPlaybackSession = null
    mediaSession.setQueue(null)
    mediaSession.playingMediaId = null
    mediaProgressSyncer.reset()
    clientEventEmitter?.onPlaybackClosed()

    PlayerListener.lastPauseTime = 0
    isClosed = true
    DeviceManager.widgetUpdater?.onPlayerClosed()
    stopForeground(Service.STOP_FOREGROUND_REMOVE)
    receivedStartCommand = false
    stopSelf()
  }

  fun sendClientMetadata(playerState: PlayerState) {
    val duration = currentPlaybackSession?.getTotalDuration() ?: 0.0
    clientEventEmitter?.onMetadata(PlaybackMetadata(duration, getCurrentTimeSeconds(), playerState))
  }

  fun getMediaPlayer(): String {
    return if (currentPlayer == castPlayer) PLAYER_CAST else PLAYER_EXO
  }

  @SuppressLint("HardwareIds")
  fun getDeviceInfo(): DeviceInfo {
    /* EXAMPLE
     manufacturer: Google
     model: Pixel 6
     brand: google
     sdkVersion: 32
     appVersion: 0.9.46-beta
    */
    val deviceId = Settings.Secure.getString(ctx.contentResolver, Settings.Secure.ANDROID_ID)
    return DeviceInfo(
            deviceId,
            Build.MANUFACTURER,
            Build.MODEL,
            Build.VERSION.SDK_INT,
            BuildConfig.VERSION_NAME
    )
  }

  private val deviceSettings
    get() = DeviceManager.deviceData.deviceSettings ?: DeviceSettings.default()

  fun getPlayItemRequestPayload(forceTranscode: Boolean): PlayItemRequestPayload {
    return PlayItemRequestPayload(
            getMediaPlayer(),
            !forceTranscode,
            forceTranscode,
            getDeviceInfo()
    )
  }

  fun getContext(): Context {
    return ctx
  }

  fun alertSyncFailing() {
    clientEventEmitter?.onProgressSyncFailing()
  }

  fun alertSyncSuccess() {
    clientEventEmitter?.onProgressSyncSuccess()
  }

  //
  // MEDIA BROWSER STUFF (ANDROID AUTO)
  //
  private val VALID_MEDIA_BROWSERS =
          mutableListOf(
                  "com.audiobookshelf.app",
                  "com.audiobookshelf.app.debug",
                  ANDROID_AUTO_PKG_NAME,
                  ANDROID_AUTO_SIMULATOR_PKG_NAME,
                  ANDROID_WEARABLE_PKG_NAME,
                  ANDROID_GSEARCH_PKG_NAME,
                  ANDROID_AUTOMOTIVE_PKG_NAME
          )

  private val AUTO_MEDIA_ROOT = "/"
  private val LIBRARIES_ROOT = "__LIBRARIES__"
  private val RECENTLY_ROOT = "__RECENTLY__"
  private val DOWNLOADS_ROOT = "__DOWNLOADS__"
  private val CONTINUE_ROOT = "__CONTINUE__"
  private lateinit var browseTree: BrowseTree
  private val browseTreeInitListeners = mutableListOf<() -> Unit>()

  private fun waitForBrowseTree(cb: () -> Unit)
  {
    if (this::browseTree.isInitialized)
    {
      cb()
    }
    else
    {
      browseTreeInitListeners += cb
    }
  }

  private fun onBrowseTreeInitialized()
  {
    // Called after browseTree is assigned for the first time
    browseTreeInitListeners.forEach { it.invoke() }
    browseTreeInitListeners.clear()
  }

  // Only allowing android auto or similar to access media browser service
  //  normal loading of audiobooks is handled in webview (not natively)
  private fun isValid(packageName: String, uid: Int): Boolean {
    Log.d(tag, "onGetRoot: Checking package $packageName with uid $uid")
    if (!VALID_MEDIA_BROWSERS.contains(packageName)) {
      Log.d(tag, "onGetRoot: package $packageName not valid for the media browser service")
      return false
    }
    return true
  }

  override fun onGetRoot(
          clientPackageName: String,
          clientUid: Int,
          rootHints: Bundle?
  ): BrowserRoot? {
    // Android's media resumption (System UI media controls after a restart, some head units) asks for
    // just the most recent item. Answer it from local data without loading the player.
    if (rootHints?.getBoolean(BrowserRoot.EXTRA_RECENT) == true &&
            (clientPackageName == SYSTEM_UI_PKG_NAME || isValid(clientPackageName, clientUid))) {
      AbsLogger.info(tag, "onGetRoot: Recent (media resumption) root for $clientPackageName")
      return BrowserRoot(RECENT_RESUME_ROOT, Bundle().apply { putBoolean(BrowserRoot.EXTRA_RECENT, true) })
    }

    // Verify that the specified package is allowed to access your content
    return if (!isValid(clientPackageName, clientUid)) {
      // No further calls will be made to other media browsing methods.
      null
    } else {
      AbsLogger.info(tag, "onGetRoot: clientPackageName: $clientPackageName, clientUid: $clientUid")
      isStarted = true
      applyRootHints(rootHints)

      // Reset cache if no longer connected to server or server changed
      if (mediaManager.checkResetServerItems()) {
        AbsLogger.info(tag, "onGetRoot: Reset Android Auto server items cache (${DeviceManager.serverConnectionConfigString})")
        forceReloadingAndroidAuto = true
      }

      isAndroidAuto = true

      // Android Auto only enables the media card's play button once the session has something
      // loaded, and it doesn't call onPrepare by itself. Load the last book paused so that
      // play on the card or steering wheel resumes it, but only when we're likely the app the
      // driver will use (see shouldPrepareOnConnect).
      if (clientPackageName == ANDROID_AUTO_PKG_NAME && currentPlaybackSession == null) {
        mainHandler.post {
          if (currentPlaybackSession == null && shouldPrepareOnConnect()) {
            AbsLogger.info(tag, "onGetRoot: Android Auto connected, preparing last session")
            prepareLastSession(false)
          }
        }
      }

      val extras = Bundle()
      extras.putBoolean(MediaConstants.BROWSER_SERVICE_EXTRAS_KEY_SEARCH_SUPPORTED, true)
      extras.putInt(
              MediaConstants.DESCRIPTION_EXTRAS_KEY_CONTENT_STYLE_BROWSABLE,
              MediaConstants.DESCRIPTION_EXTRAS_VALUE_CONTENT_STYLE_LIST_ITEM
      )
      extras.putInt(
              MediaConstants.DESCRIPTION_EXTRAS_KEY_CONTENT_STYLE_PLAYABLE,
              MediaConstants.DESCRIPTION_EXTRAS_VALUE_CONTENT_STYLE_LIST_ITEM
      )

      BrowserRoot(AUTO_MEDIA_ROOT, extras)
    }
  }

  private val SYSTEM_UI_PKG_NAME = "com.android.systemui"
  private val RECENT_RESUME_ROOT = "__RECENT_RESUME__"

  // Root tabs the head unit can show (Android Auto allows 4, some cars fewer)
  @Volatile private var rootChildrenLimit = Int.MAX_VALUE

  /** Head unit limits: number of root tabs and the size it draws media art at */
  private fun applyRootHints(rootHints: Bundle?) {
    if (rootHints == null) return
    AbsLogger.info(tag, "onGetRoot: root hints ${rootHints.keySet().joinToString { "$it=${rootHints.get(it)}" }}")
    rootHints.getInt(MediaConstants.BROWSER_ROOT_HINTS_KEY_ROOT_CHILDREN_LIMIT, 0).takeIf { it > 0 }?.let { rootChildrenLimit = it }
    // Android Auto sends its own icon size instead of the standard media art size hint
    val artSize = rootHints.getInt(MediaConstants.BROWSER_ROOT_HINTS_KEY_MEDIA_ART_SIZE_PIXELS, 0).takeIf { it > 0 }
            ?: rootHints.getInt("com.google.android.gms.car.media.BrowserIconSize", 0).takeIf { it > 0 }
    artSize?.let { LocalLibraryItem.browseCoverMaxPx = it.coerceIn(256, 1024) }
  }

  /** Root tabs within the head unit's limit; drops the server-only tabs first (Recent, then Libraries) */
  private fun limitRootItems(items: List<MediaBrowserCompat.MediaItem>): MutableList<MediaBrowserCompat.MediaItem> {
    if (items.size <= rootChildrenLimit) return items.toMutableList()
    val priority = listOf(CONTINUE_ROOT, DOWNLOADS_ROOT, LIBRARIES_ROOT, RECENTLY_ROOT)
    val keep = items.sortedBy { priority.indexOf(it.mediaId).let { i -> if (i < 0) priority.size else i } }
            .take(rootChildrenLimit).toSet()
    return items.filter { it in keep }.toMutableList()
  }

  /** Media resumption: the item that resuming would play, as a single playable item */
  private fun buildRecentResumeItems(): MutableList<MediaBrowserCompat.MediaItem> {
    val target = LocalAutoMedia.getResumeTarget() ?: return mutableListOf()
    val progress = DeviceManager.dbManager.getLocalMediaProgress(target.progressId)
    val description = target.episode?.getMediaDescription(target.item, progress, ctx)
            ?: target.item.getMediaDescription(progress, ctx)
    return mutableListOf(MediaBrowserCompat.MediaItem(description, MediaBrowserCompat.MediaItem.FLAG_PLAYABLE))
  }

  private val browseScope = CoroutineScope(Dispatchers.IO + SupervisorJob())
  private val mainHandler = Handler(Looper.getMainLooper())

  /** Downloads: books in progress first (most recent), then not started, then finished; then podcasts */
  private fun buildDownloadsBrowseItems(): MutableList<MediaBrowserCompat.MediaItem> {
    val localBooks = DeviceManager.dbManager.getLocalLibraryItems("book")
            .filter { it.media.getAudioTracks().isNotEmpty() }
    val localPodcasts = DeviceManager.dbManager.getLocalLibraryItems("podcast")
    val items: MutableList<MediaBrowserCompat.MediaItem> = mutableListOf()
    val sortedBooks = LocalAutoMedia.sortBooks(localBooks)

    // Group past 15 books (or the alphabetical drawdown limit, if set lower)
    if (sortedBooks.size <= minOf(deviceSettings.androidAutoBrowseLimitForGrouping, DOWNLOADS_GROUPING_THRESHOLD)) {
      sortedBooks.forEach { items += playableDownload(it) }
    } else {
      // Many downloads: books in progress, then folders to browse by series, author or A–Z
      val inProgressTitle = getString(R.string.auto_group_in_progress)
      sortedBooks.filter { LocalAutoMedia.isInProgress(it) }.forEach { items += playableDownload(it, inProgressTitle) }
      if (sortedBooks.any { LocalAutoMedia.seriesOf(it).isNotEmpty() }) {
        items += downloadsFolder(DOWNLOADS_SERIES_ROOT, getString(R.string.auto_downloads_series), null,
                getUriToAbsIconDrawable(ctx, "columns"))
      }
      items += downloadsFolder(DOWNLOADS_AUTHORS_ROOT, getString(R.string.auto_downloads_authors), null,
              getUriToAbsIconDrawable(ctx, "authors"))
      items += downloadsFolder(DOWNLOADS_ALL_ROOT, getString(R.string.auto_downloads_all), bookCount(sortedBooks.size),
              getUriToAbsIconDrawable(ctx, "books_1"))
    }
    LocalAutoMedia.sortPodcasts(localPodcasts).forEach { localLibraryItem ->
      items += MediaBrowserCompat.MediaItem(
              localLibraryItem.getMediaDescription(null, ctx),
              MediaBrowserCompat.MediaItem.FLAG_BROWSABLE
      )
    }
    return items
  }

  private val DOWNLOADS_GROUPING_THRESHOLD = 15
  private val DOWNLOADS_SERIES_ROOT = "__DOWNLOADS__SERIES"
  private val DOWNLOADS_AUTHORS_ROOT = "__DOWNLOADS__AUTHORS"
  private val DOWNLOADS_ALL_ROOT = "__DOWNLOADS__ALL"

  private fun bookCount(n: Int) = resources.getQuantityString(R.plurals.auto_book_count, n, n)

  private fun playableDownload(item: LocalLibraryItem, groupTitle: String? = null): MediaBrowserCompat.MediaItem {
    val progress = DeviceManager.dbManager.getLocalMediaProgress(item.id)
    return MediaBrowserCompat.MediaItem(item.getMediaDescription(progress, ctx, groupTitle), MediaBrowserCompat.MediaItem.FLAG_PLAYABLE)
  }

  private fun downloadsFolder(mediaId: String, title: String, subtitle: String?, iconUri: Uri?, iconBitmap: Bitmap? = null): MediaBrowserCompat.MediaItem {
    val description = MediaDescriptionCompat.Builder()
            .setMediaId(mediaId)
            .setTitle(title)
            .setSubtitle(subtitle)
            .setIconUri(iconUri)
            .setIconBitmap(iconBitmap)
            .build()
    return MediaBrowserCompat.MediaItem(description, MediaBrowserCompat.MediaItem.FLAG_BROWSABLE)
  }

  /** Downloads → Series / Authors / All books, and the books in one series or by one author */
  private fun buildDownloadsSubItems(parentMediaId: String): MutableList<MediaBrowserCompat.MediaItem> {
    val books = LocalAutoMedia.sortBooks(
            DeviceManager.dbManager.getLocalLibraryItems("book").filter { it.media.getAudioTracks().isNotEmpty() })
    val bySeries = { DownloadGrouping.bySeries(books, LocalAutoMedia::seriesOf) { it.title } }
    val byAuthor = { DownloadGrouping.byAuthor(books, LocalAutoMedia::authorsOf) { it.title } }
    // A group's icon is the cover of its first book
    fun groupFolder(mediaId: String, name: String, groupBooks: List<LocalLibraryItem>): MediaBrowserCompat.MediaItem {
      val cover = groupBooks.firstOrNull()?.getMediaDescription(null, ctx)
      return downloadsFolder(mediaId, name, bookCount(groupBooks.size), cover?.iconUri, cover?.iconBitmap)
    }

    return when {
      parentMediaId == DOWNLOADS_ALL_ROOT -> books.map { playableDownload(it) }
      parentMediaId == DOWNLOADS_SERIES_ROOT ->
        bySeries().map { (name, groupBooks) -> groupFolder("${DOWNLOADS_SERIES_ROOT}__$name", name, groupBooks) }
      parentMediaId == DOWNLOADS_AUTHORS_ROOT ->
        byAuthor().map { (name, groupBooks) -> groupFolder("${DOWNLOADS_AUTHORS_ROOT}__$name", name, groupBooks) }
      parentMediaId.startsWith("${DOWNLOADS_SERIES_ROOT}__") -> {
        val name = parentMediaId.removePrefix("${DOWNLOADS_SERIES_ROOT}__")
        bySeries().firstOrNull { it.first == name }?.second.orEmpty().map { playableDownload(it) }
      }
      parentMediaId.startsWith("${DOWNLOADS_AUTHORS_ROOT}__") -> {
        val name = parentMediaId.removePrefix("${DOWNLOADS_AUTHORS_ROOT}__")
        byAuthor().firstOrNull { it.first == name }?.second.orEmpty().map { playableDownload(it) }
      }
      else -> emptyList()
    }.toMutableList()
  }

  /**
   * Continue: downloaded items in progress (from local progress, works offline) merged with the
   * server's items in progress, most recently played first. Server items with a downloaded copy
   * already in the list are skipped so the downloaded copy is played.
   */
  private fun buildContinueBrowseItems(): MutableList<MediaBrowserCompat.MediaItem> {
    val entries = mutableListOf<Pair<Long, MediaBrowserCompat.MediaItem>>()

    val localInProgress = LocalAutoMedia.getItemsInProgress()
    val coveredServerIds = mutableSetOf<String>()
    localInProgress.forEach { entry ->
      val item = entry.target.item
      val episode = entry.target.episode
      item.libraryItemId?.let { libraryItemId ->
        coveredServerIds += if (episode == null) libraryItemId else "$libraryItemId-${episode.serverEpisodeId}"
      }
      val description = episode?.getMediaDescription(item, entry.progress, ctx)
              ?: item.getMediaDescription(entry.progress, ctx)
      entries += entry.progress.lastUpdate to MediaBrowserCompat.MediaItem(description, MediaBrowserCompat.MediaItem.FLAG_PLAYABLE)
    }

    mediaManager.serverItemsInProgress.forEach { itemInProgress ->
      val serverId = itemInProgress.libraryItemWrapper.id
      val key = if (itemInProgress.episode != null) "$serverId-${itemInProgress.episode.id}" else serverId
      if (!itemInProgress.isLocal && key in coveredServerIds) return@forEach

      val progress: MediaProgressWrapper?
      val mediaDescription: MediaDescriptionCompat
      if (itemInProgress.episode != null) {
        if (itemInProgress.isLocal) {
          progress = DeviceManager.dbManager.getLocalMediaProgress("$serverId-${itemInProgress.episode.id}")
        } else {
          progress = mediaManager.serverUserMediaProgress.find {
            it.libraryItemId == serverId && it.episodeId == itemInProgress.episode.id
          }
          // to show download icon
          DeviceManager.dbManager.getLocalLibraryItemByLId(serverId)?.let { lli ->
            val localEpisode = (lli.media as Podcast).episodes?.find {
              it.serverEpisodeId == itemInProgress.episode.id
            }
            itemInProgress.episode.localEpisodeId = localEpisode?.id
          }
        }
        mediaDescription = itemInProgress.episode.getMediaDescription(itemInProgress.libraryItemWrapper, progress, ctx)
      } else {
        if (itemInProgress.isLocal) {
          progress = DeviceManager.dbManager.getLocalMediaProgress(serverId)
        } else {
          progress = mediaManager.serverUserMediaProgress.find { it.libraryItemId == serverId }
          (itemInProgress.libraryItemWrapper as LibraryItem).localLibraryItemId =
                  DeviceManager.dbManager.getLocalLibraryItemByLId(serverId)?.id // To show downloaded icon
        }
        mediaDescription = itemInProgress.libraryItemWrapper.getMediaDescription(progress, ctx)
      }
      entries += itemInProgress.progressLastUpdate to MediaBrowserCompat.MediaItem(mediaDescription, MediaBrowserCompat.MediaItem.FLAG_PLAYABLE)
    }

    return entries.sortedByDescending { it.first }.map { it.second }.toMutableList()
  }

  override fun onLoadChildren(
          parentMediaId: String,
          result: Result<MutableList<MediaBrowserCompat.MediaItem>>
  ) {
    AbsLogger.info(tag, "onLoadChildren: parentMediaId: $parentMediaId (${DeviceManager.serverConnectionConfigString})")
    AutoProgressText.playbackRate = mediaManager.getSavedPlaybackRate() // "time left" in lists

    result.detach()

    if (parentMediaId == RECENT_RESUME_ROOT) {
      browseScope.launch {
        val items = try { buildRecentResumeItems() } catch (e: Exception) { mutableListOf() }
        mainHandler.post { result.sendResult(items) }
      }
      return
    }

    // Prevent crashing if app is restarted while browsing.
    // Downloads and Continue can be built from local data, so they don't need the server load.
    if ((!parentMediaId.startsWith(DOWNLOADS_ROOT) && parentMediaId != AUTO_MEDIA_ROOT && parentMediaId != CONTINUE_ROOT) && !firstLoadDone) {
      result.sendResult(null)
      return
    }

    if (parentMediaId.startsWith(DOWNLOADS_ROOT)) { // Load downloads (and its series/author/all folders)
      // Built off the main thread: reads the local database and decodes cover art
      browseScope.launch {
        val items = try {
          if (parentMediaId == DOWNLOADS_ROOT) buildDownloadsBrowseItems() else buildDownloadsSubItems(parentMediaId)
        } catch (e: Exception) {
          AbsLogger.error(tag, "onLoadChildren: Failed to load downloads: $e")
          mutableListOf()
        }
        mainHandler.post { result.sendResult(items) }
      }
    } else if (parentMediaId == CONTINUE_ROOT) {
      browseScope.launch {
        val items = try {
          buildContinueBrowseItems()
        } catch (e: Exception) {
          AbsLogger.error(tag, "onLoadChildren: Failed to load continue items: $e")
          mutableListOf()
        }
        mainHandler.post { result.sendResult(items) }
      }
    } else if (parentMediaId == AUTO_MEDIA_ROOT) {
      Log.d(tag, "Trying to initialize browseTree.")
      if (!this::browseTree.isInitialized || forceReloadingAndroidAuto) {
        forceReloadingAndroidAuto = false
        // Answer straight away from local data (Continue, Downloads and any server data already
        // loaded). Checking the server takes up to a few seconds per saved server when it can't be
        // reached (e.g. a home server while on mobile data); server menus are added once loaded.
        browseTree =
                BrowseTree(
                        this,
                        mediaManager.serverItemsInProgress,
                        mediaManager.serverLibraries,
                        mediaManager.allLibraryPersonalizationsDone,
                        LocalAutoMedia.getItemsInProgress().isNotEmpty()
                )
        onBrowseTreeInitialized()
        val localChildren =
                browseTree[parentMediaId]?.map { item ->
                  MediaBrowserCompat.MediaItem(item.description, MediaBrowserCompat.MediaItem.FLAG_BROWSABLE)
                }
        result.sendResult(localChildren?.let { limitRootItems(it) })

        AbsLogger.info(tag, "onLoadChildren: Sent local root, loading Android Auto server items")
        mediaManager.loadAndroidAutoItems {
          AbsLogger.info(tag, "onLoadChildren: Loaded Android Auto data, refreshing root")
          firstLoadDone = true
          // The refresh rebuilds browseTree from the loaded server data (else branch below)
          notifyChildrenChanged("/")
          if (mediaManager.serverLibraries.isNotEmpty()) syncLocalProgressWithServer()
          if (mediaManager.serverLibraries.isNotEmpty()) {
            AbsLogger.info(tag, "onLoadChildren: Android Auto fetching personalized data for all libraries")
            mediaManager.populatePersonalizedDataForAllLibraries {
              AbsLogger.info(tag, "onLoadChildren: Android Auto loaded personalized data for all libraries")
              notifyChildrenChanged("/")
            }

            AbsLogger.info(tag, "onLoadChildren: Android Auto fetching in progress items")
            mediaManager.initializeInProgressItems {
              AbsLogger.info(tag, "onLoadChildren: Android Auto loaded in progress items")
              notifyChildrenChanged("/")
            }
          }
        }
      } else {
        Log.d(tag, "Starting browseTree refresh")
        browseTree =
                BrowseTree(
                        this,
                        mediaManager.serverItemsInProgress,
                        mediaManager.serverLibraries,
                        mediaManager.allLibraryPersonalizationsDone,
                        LocalAutoMedia.getItemsInProgress().isNotEmpty()
                )
        onBrowseTreeInitialized()
        val children =
                browseTree[parentMediaId]?.map { item ->
                  Log.d(tag, "Found top menu item: ${item.description.title}")
                  MediaBrowserCompat.MediaItem(
                          item.description,
                          MediaBrowserCompat.MediaItem.FLAG_BROWSABLE
                  )
                }

        AbsLogger.info(tag, "onLoadChildren: Android auto data loaded")
        result.sendResult(children?.let { limitRootItems(it) })
      }
    } else if (parentMediaId == LIBRARIES_ROOT || parentMediaId == RECENTLY_ROOT)
    {
      Log.d(tag, "First load done: $firstLoadDone")
      if (!firstLoadDone)
      {
        result.sendResult(null)
        return
      }

      if (!this::browseTree.isInitialized)
      {
        // ✅ good: detach and wait for init
        result.detach()
        waitForBrowseTree {
          val children = browseTree[parentMediaId]?.map { item ->
            Log.d(tag, "[MENU: $parentMediaId] Showing list item ${item.description.title}")
            MediaBrowserCompat.MediaItem(
              item.description,
              MediaBrowserCompat.MediaItem.FLAG_BROWSABLE
            )
          }
          result.sendResult(children as MutableList<MediaBrowserCompat.MediaItem>?)
        }
        return
      }

      // Already initialized: just return
      val children = browseTree[parentMediaId]?.map { item ->
        Log.d(tag, "[MENU: $parentMediaId] Showing list item ${item.description.title}")
        MediaBrowserCompat.MediaItem(
          item.description,
          MediaBrowserCompat.MediaItem.FLAG_BROWSABLE
        )
      }
      result.sendResult(children as MutableList<MediaBrowserCompat.MediaItem>?)
    } else if (mediaManager.getIsLibrary(parentMediaId)) { // Load library items for library
      Log.d(tag, "Loading items for library $parentMediaId")
      val selectedLibrary = mediaManager.getLibrary(parentMediaId)
      if (selectedLibrary?.mediaType == "podcast") { // Podcasts are browseable
        mediaManager.loadLibraryPodcasts(parentMediaId) { libraryItems ->
          val children =
                  libraryItems?.map { libraryItem ->
                    val mediaDescription = libraryItem.getMediaDescription(null, ctx)
                    MediaBrowserCompat.MediaItem(
                            mediaDescription,
                            MediaBrowserCompat.MediaItem.FLAG_BROWSABLE
                    )
                  }
          result.sendResult(children as MutableList<MediaBrowserCompat.MediaItem>?)
        }
      } else {
        val children =
                mutableListOf(
                        MediaBrowserCompat.MediaItem(
                                MediaDescriptionCompat.Builder()
                                        .setTitle("Authors")
                                        .setMediaId("__LIBRARY__${parentMediaId}__AUTHORS")
                                        .setIconUri(getUriToAbsIconDrawable(ctx, "authors"))
                                        .build(),
                                MediaBrowserCompat.MediaItem.FLAG_BROWSABLE
                        ),
                        MediaBrowserCompat.MediaItem(
                                MediaDescriptionCompat.Builder()
                                        .setTitle("Series")
                                        .setMediaId("__LIBRARY__${parentMediaId}__SERIES_LIST")
                                        .setIconUri(getUriToAbsIconDrawable(ctx, "columns"))
                                        .build(),
                                MediaBrowserCompat.MediaItem.FLAG_BROWSABLE
                        ),
                        MediaBrowserCompat.MediaItem(
                                MediaDescriptionCompat.Builder()
                                        .setTitle("Collections")
                                        .setMediaId("__LIBRARY__${parentMediaId}__COLLECTIONS")
                                        .setIconUri(
                                                getUriToDrawable(
                                                        ctx,
                                                        R.drawable.md_book_multiple_outline
                                                )
                                        )
                                        .build(),
                                MediaBrowserCompat.MediaItem.FLAG_BROWSABLE
                        )
                )
        if (mediaManager.getHasDiscovery(parentMediaId)) {
          children.add(
                  MediaBrowserCompat.MediaItem(
                          MediaDescriptionCompat.Builder()
                                  .setTitle("Discovery")
                                  .setMediaId("__LIBRARY__${parentMediaId}__DISCOVERY")
                                  .setIconUri(getUriToDrawable(ctx, R.drawable.md_telescope))
                                  .build(),
                          MediaBrowserCompat.MediaItem.FLAG_BROWSABLE
                  )
          )
        }
        result.sendResult(children as MutableList<MediaBrowserCompat.MediaItem>?)
      }
    } else if (parentMediaId.startsWith(RECENTLY_ROOT)) {
      Log.d(tag, "Browsing recently $parentMediaId")
      val mediaIdParts = parentMediaId.split("__")
      if (!mediaManager.getIsLibrary(mediaIdParts[2])) {
        Log.d(tag, "${mediaIdParts[2]} is not library")
        result.sendResult(null)
        return
      }
      Log.d(tag, "Mediaparts: ${mediaIdParts.size} | $mediaIdParts")
      if (mediaIdParts.size == 3) {
        mediaManager.getLibraryRecentShelfs(mediaIdParts[2]) { availableShelfs ->
          Log.d(tag, "Found ${availableShelfs.size} shelfs")
          val children: MutableList<MediaBrowserCompat.MediaItem> = mutableListOf()
          for (shelf in availableShelfs) {
            if (shelf.type == "book") {
              children.add(
                      MediaBrowserCompat.MediaItem(
                              MediaDescriptionCompat.Builder()
                                      .setTitle("Books")
                                      .setMediaId("${parentMediaId}__BOOK")
                                      .setIconUri(
                                              getUriToDrawable(
                                                      ctx,
                                                      R.drawable.md_book_open_blank_variant_outline
                                              )
                                      )
                                      .build(),
                              MediaBrowserCompat.MediaItem.FLAG_BROWSABLE
                      )
              )
            } else if (shelf.type == "series") {
              children.add(
                      MediaBrowserCompat.MediaItem(
                              MediaDescriptionCompat.Builder()
                                      .setTitle("Series")
                                      .setMediaId("${parentMediaId}__SERIES")
                                      .setIconUri(getUriToAbsIconDrawable(ctx, "columns"))
                                      .build(),
                              MediaBrowserCompat.MediaItem.FLAG_BROWSABLE
                      )
              )
            } else if (shelf.type == "episode") {
              children.add(
                      MediaBrowserCompat.MediaItem(
                              MediaDescriptionCompat.Builder()
                                      .setTitle("Episodes")
                                      .setMediaId("${parentMediaId}__EPISODE")
                                      .setIconUri(getUriToAbsIconDrawable(ctx, "microphone_2"))
                                      .build(),
                              MediaBrowserCompat.MediaItem.FLAG_BROWSABLE
                      )
              )
            } else if (shelf.type == "podcast") {
              children.add(
                      MediaBrowserCompat.MediaItem(
                              MediaDescriptionCompat.Builder()
                                      .setTitle("Podcast")
                                      .setMediaId("${parentMediaId}__PODCAST")
                                      .setIconUri(getUriToAbsIconDrawable(ctx, "podcast"))
                                      .build(),
                              MediaBrowserCompat.MediaItem.FLAG_BROWSABLE
                      )
              )
            } else if (shelf.type == "authors") {
              children.add(
                      MediaBrowserCompat.MediaItem(
                              MediaDescriptionCompat.Builder()
                                      .setTitle("Authors")
                                      .setMediaId("${parentMediaId}__AUTHORS")
                                      .setIconUri(getUriToAbsIconDrawable(ctx, "authors"))
                                      .build(),
                              MediaBrowserCompat.MediaItem.FLAG_BROWSABLE
                      )
              )
            }
          }
          result.sendResult(children as MutableList<MediaBrowserCompat.MediaItem>?)
        }
      } else if (mediaIdParts.size == 4) {
        mediaManager.getLibraryRecentShelfByType(mediaIdParts[2], mediaIdParts[3]) { shelf ->
          if (shelf === null) {
            result.sendResult(mutableListOf())
          } else {
            if (shelf.type == "book") {
              val children =
                      (shelf as LibraryShelfBookEntity).entities?.map { libraryItem ->
                        val progress =
                                mediaManager.serverUserMediaProgress.find {
                                  it.libraryItemId == libraryItem.id
                                }
                        val localLibraryItem =
                                DeviceManager.dbManager.getLocalLibraryItemByLId(libraryItem.id)
                        libraryItem.localLibraryItemId = localLibraryItem?.id
                        val description =
                                libraryItem.getMediaDescription(progress, ctx, null, false)
                        MediaBrowserCompat.MediaItem(
                                description,
                                MediaBrowserCompat.MediaItem.FLAG_PLAYABLE
                        )
                      }
              result.sendResult(children as MutableList<MediaBrowserCompat.MediaItem>?)
            } else if (shelf.type == "episode") {
              val episodesWithRecentEpisode =
                      (shelf as LibraryShelfEpisodeEntity).entities?.filter { libraryItem ->
                        libraryItem.recentEpisode !== null
                      }
              val children =
                      episodesWithRecentEpisode?.map { libraryItem ->
                        val podcast = libraryItem.media as Podcast
                        val progress =
                                mediaManager.serverUserMediaProgress.find {
                                  it.libraryItemId == libraryItem.libraryId &&
                                          it.episodeId == libraryItem.recentEpisode?.id
                                }

                        // to show download icon
                        val localLibraryItem =
                                DeviceManager.dbManager.getLocalLibraryItemByLId(
                                        libraryItem.recentEpisode!!.id
                                )
                        localLibraryItem?.let { lli ->
                          val localEpisode =
                                  (lli.media as Podcast).episodes?.find {
                                    it.serverEpisodeId == libraryItem.recentEpisode.id
                                  }
                          libraryItem.recentEpisode.localEpisodeId = localEpisode?.id
                        }

                        val description =
                                libraryItem.recentEpisode.getMediaDescription(
                                        libraryItem,
                                        progress,
                                        ctx
                                )
                        MediaBrowserCompat.MediaItem(
                                description,
                                MediaBrowserCompat.MediaItem.FLAG_PLAYABLE
                        )
                      }
              result.sendResult(children as MutableList<MediaBrowserCompat.MediaItem>?)
            } else if (shelf.type == "podcast") {
              val children =
                      (shelf as LibraryShelfPodcastEntity).entities?.map { libraryItem ->
                        val mediaDescription = libraryItem.getMediaDescription(null, ctx)
                        MediaBrowserCompat.MediaItem(
                                mediaDescription,
                                MediaBrowserCompat.MediaItem.FLAG_BROWSABLE
                        )
                      }
              result.sendResult(children as MutableList<MediaBrowserCompat.MediaItem>?)
            } else if (shelf.type == "series") {
              val children =
                      (shelf as LibraryShelfSeriesEntity).entities?.map { librarySeriesItem ->
                        val description = librarySeriesItem.getMediaDescription(null, ctx)
                        MediaBrowserCompat.MediaItem(
                                description,
                                MediaBrowserCompat.MediaItem.FLAG_BROWSABLE
                        )
                      }
              result.sendResult(children as MutableList<MediaBrowserCompat.MediaItem>?)
            } else if (shelf.type == "authors") {
              val children =
                      (shelf as LibraryShelfAuthorEntity).entities?.map { authorItem ->
                        val description = authorItem.getMediaDescription(null, ctx)
                        MediaBrowserCompat.MediaItem(
                                description,
                                MediaBrowserCompat.MediaItem.FLAG_BROWSABLE
                        )
                      }
              result.sendResult(children as MutableList<MediaBrowserCompat.MediaItem>?)
            } else {
              result.sendResult(mutableListOf())
            }
          }
        }
      }
    } else if (parentMediaId.startsWith("__LIBRARY__")) {
      Log.d(tag, "Browsing library $parentMediaId")
      val mediaIdParts = parentMediaId.split("__")
      /*
       MediaIdParts for Library
       1: LIBRARY
       2: mediaId for library
       3: Browsing style (AUTHORS, AUTHOR, AUTHOR_SERIES, SERIES_LIST, SERIES, COLLECTION, COLLECTIONS, DISCOVERY)
       4:
         - Paging: SERIES_LIST, AUTHORS
         - SeriesId: SERIES
         - AuthorId: AUTHOR, AUTHOR_SERIES
         - CollectionId: COLLECTIONS
       5: SeriesId: AUTHOR_SERIES
      */
      if (!mediaManager.getIsLibrary(mediaIdParts[2])) {
        Log.d(tag, "${mediaIdParts[2]} is not library")
        result.sendResult(null)
        return
      }
      Log.d(tag, "$mediaIdParts")
      if (mediaIdParts[3] == "SERIES_LIST" && mediaIdParts.size == 5) {
        Log.d(tag, "Loading series from library ${mediaIdParts[2]} with paging ${mediaIdParts[4]}")
        mediaManager.loadLibrarySeriesWithAudio(mediaIdParts[2], mediaIdParts[4]) { seriesItems ->
          Log.d(tag, "Received ${seriesItems.size} series")

          val seriesLetters =
                  seriesItems
                          .groupingBy { iwb ->
                            iwb.title.substring(0, mediaIdParts[4].length + 1).uppercase()
                          }
                          .eachCount()
          if (seriesItems.size >
                          DeviceManager.deviceData.deviceSettings!!
                                  .androidAutoBrowseLimitForGrouping &&
                          seriesItems.size > 1 &&
                          seriesLetters.size > 1
          ) {
            val children =
                    seriesLetters.map { (seriesLetter, seriesCount) ->
                      MediaBrowserCompat.MediaItem(
                              MediaDescriptionCompat.Builder()
                                      .setTitle(seriesLetter)
                                      .setMediaId("${parentMediaId}${seriesLetter.last()}")
                                      .setSubtitle("$seriesCount series")
                                      .build(),
                              MediaBrowserCompat.MediaItem.FLAG_BROWSABLE
                      )
                    }
            result.sendResult(children as MutableList<MediaBrowserCompat.MediaItem>?)
          } else {
            val children =
                    seriesItems.map { seriesItem ->
                      val description = seriesItem.getMediaDescription(null, ctx)
                      MediaBrowserCompat.MediaItem(
                              description,
                              MediaBrowserCompat.MediaItem.FLAG_BROWSABLE
                      )
                    }
            result.sendResult(children as MutableList<MediaBrowserCompat.MediaItem>?)
          }
        }
      } else if (mediaIdParts[3] == "SERIES_LIST") {
        Log.d(tag, "Loading series from library ${mediaIdParts[2]}")
        mediaManager.loadLibrarySeriesWithAudio(mediaIdParts[2]) { seriesItems ->
          Log.d(tag, "Received ${seriesItems.size} series")
          if (seriesItems.size >
                          DeviceManager.deviceData.deviceSettings!!
                                  .androidAutoBrowseLimitForGrouping && seriesItems.size > 1
          ) {
            val seriesLetters =
                    seriesItems.groupingBy { iwb -> iwb.title.first().uppercaseChar() }.eachCount()
            val children =
                    seriesLetters.map { (seriesLetter, seriesCount) ->
                      MediaBrowserCompat.MediaItem(
                              MediaDescriptionCompat.Builder()
                                      .setTitle(seriesLetter.toString())
                                      .setSubtitle("$seriesCount series")
                                      .setMediaId("${parentMediaId}__${seriesLetter}")
                                      .build(),
                              MediaBrowserCompat.MediaItem.FLAG_BROWSABLE
                      )
                    }
            result.sendResult(children as MutableList<MediaBrowserCompat.MediaItem>?)
          } else {
            val children =
                    seriesItems.map { seriesItem ->
                      val description = seriesItem.getMediaDescription(null, ctx)
                      MediaBrowserCompat.MediaItem(
                              description,
                              MediaBrowserCompat.MediaItem.FLAG_BROWSABLE
                      )
                    }
            result.sendResult(children as MutableList<MediaBrowserCompat.MediaItem>?)
          }
        }
      } else if (mediaIdParts[3] == "SERIES") {
        Log.d(tag, "Loading items for serie ${mediaIdParts[4]} from library ${mediaIdParts[2]}")
        mediaManager.loadLibrarySeriesItemsWithAudio(mediaIdParts[2], mediaIdParts[4]) {
                libraryItems ->
          Log.d(tag, "Received ${libraryItems.size} library items")
          var items = libraryItems
          if (DeviceManager.deviceData.deviceSettings!!.androidAutoBrowseSeriesSequenceOrder ===
                          AndroidAutoBrowseSeriesSequenceOrderSetting.DESC
          ) {
            items = libraryItems.reversed()
          }
          val children =
                  items.map { libraryItem ->
                    val progress =
                            mediaManager.serverUserMediaProgress.find {
                              it.libraryItemId == libraryItem.id
                            }
                    val localLibraryItem =
                            DeviceManager.dbManager.getLocalLibraryItemByLId(libraryItem.id)
                    libraryItem.localLibraryItemId = localLibraryItem?.id
                    val description = libraryItem.getMediaDescription(progress, ctx, null, true)
                    MediaBrowserCompat.MediaItem(
                            description,
                            MediaBrowserCompat.MediaItem.FLAG_PLAYABLE
                    )
                  }
          result.sendResult(children as MutableList<MediaBrowserCompat.MediaItem>?)
        }
      } else if (mediaIdParts[3] == "AUTHORS" && mediaIdParts.size == 5) {
        Log.d(tag, "Loading authors from library ${mediaIdParts[2]} with paging ${mediaIdParts[4]}")
        mediaManager.loadAuthorsWithBooks(mediaIdParts[2], mediaIdParts[4]) { authorItems ->
          Log.d(tag, "Received ${authorItems.size} authors")

          val authorLetters =
                  authorItems
                          .groupingBy { iwb ->
                            iwb.name.substring(0, mediaIdParts[4].length + 1).uppercase()
                          }
                          .eachCount()
          if (authorItems.size >
                          DeviceManager.deviceData.deviceSettings!!
                                  .androidAutoBrowseLimitForGrouping &&
                          authorItems.size > 1 &&
                          authorLetters.size > 1
          ) {
            val children =
                    authorLetters.map { (authorLetter, authorCount) ->
                      MediaBrowserCompat.MediaItem(
                              MediaDescriptionCompat.Builder()
                                      .setTitle(authorLetter)
                                      .setMediaId("${parentMediaId}${authorLetter.last()}")
                                      .setSubtitle("$authorCount authors")
                                      .build(),
                              MediaBrowserCompat.MediaItem.FLAG_BROWSABLE
                      )
                    }
            result.sendResult(children as MutableList<MediaBrowserCompat.MediaItem>?)
          } else {
            val children =
                    authorItems.map { authorItem ->
                      val description = authorItem.getMediaDescription(null, ctx)
                      MediaBrowserCompat.MediaItem(
                              description,
                              MediaBrowserCompat.MediaItem.FLAG_BROWSABLE
                      )
                    }
            result.sendResult(children as MutableList<MediaBrowserCompat.MediaItem>?)
          }
        }
      } else if (mediaIdParts[3] == "AUTHORS") {
        Log.d(tag, "Loading authors from library ${mediaIdParts[2]}")
        mediaManager.loadAuthorsWithBooks(mediaIdParts[2]) { authorItems ->
          Log.d(tag, "Received ${authorItems.size} authors")
          if (authorItems.size >
                          DeviceManager.deviceData.deviceSettings!!
                                  .androidAutoBrowseLimitForGrouping && authorItems.size > 1
          ) {
            val authorLetters =
                    authorItems.groupingBy { iwb -> iwb.name.first().uppercaseChar() }.eachCount()
            val children =
                    authorLetters.map { (authorLetter, authorCount) ->
                      MediaBrowserCompat.MediaItem(
                              MediaDescriptionCompat.Builder()
                                      .setTitle(authorLetter.toString())
                                      .setSubtitle("$authorCount authors")
                                      .setMediaId("${parentMediaId}__${authorLetter}")
                                      .build(),
                              MediaBrowserCompat.MediaItem.FLAG_BROWSABLE
                      )
                    }
            result.sendResult(children as MutableList<MediaBrowserCompat.MediaItem>?)
          } else {
            val children =
                    authorItems.map { authorItem ->
                      val description = authorItem.getMediaDescription(null, ctx)
                      MediaBrowserCompat.MediaItem(
                              description,
                              MediaBrowserCompat.MediaItem.FLAG_BROWSABLE
                      )
                    }
            result.sendResult(children as MutableList<MediaBrowserCompat.MediaItem>?)
          }
        }
      } else if (mediaIdParts[3] == "AUTHOR") {
        mediaManager.loadAuthorBooksWithAudio(mediaIdParts[2], mediaIdParts[4]) { libraryItems ->
          val children =
                  libraryItems.map { libraryItem ->
                    val progress =
                            mediaManager.serverUserMediaProgress.find {
                              it.libraryItemId == libraryItem.id
                            }
                    val localLibraryItem =
                            DeviceManager.dbManager.getLocalLibraryItemByLId(libraryItem.id)
                    libraryItem.localLibraryItemId = localLibraryItem?.id
                    if (libraryItem.collapsedSeries != null) {
                      val description =
                              libraryItem.getMediaDescription(progress, ctx, mediaIdParts[4])
                      MediaBrowserCompat.MediaItem(
                              description,
                              MediaBrowserCompat.MediaItem.FLAG_BROWSABLE
                      )
                    } else {
                      val description = libraryItem.getMediaDescription(progress, ctx)
                      MediaBrowserCompat.MediaItem(
                              description,
                              MediaBrowserCompat.MediaItem.FLAG_PLAYABLE
                      )
                    }
                  }
          result.sendResult(children as MutableList<MediaBrowserCompat.MediaItem>?)
        }
      } else if (mediaIdParts[3] == "AUTHOR_SERIES") {
        mediaManager.loadAuthorSeriesBooksWithAudio(
                mediaIdParts[2],
                mediaIdParts[4],
                mediaIdParts[5]
        ) { libraryItems ->
          var items = libraryItems
          if (DeviceManager.deviceData.deviceSettings!!.androidAutoBrowseSeriesSequenceOrder ===
                          AndroidAutoBrowseSeriesSequenceOrderSetting.DESC
          ) {
            items = libraryItems.reversed()
          }
          val children =
                  items.map { libraryItem ->
                    val progress =
                            mediaManager.serverUserMediaProgress.find {
                              it.libraryItemId == libraryItem.id
                            }
                    val localLibraryItem =
                            DeviceManager.dbManager.getLocalLibraryItemByLId(libraryItem.id)
                    libraryItem.localLibraryItemId = localLibraryItem?.id
                    val description = libraryItem.getMediaDescription(progress, ctx, null, true)
                    if (libraryItem.collapsedSeries != null) {
                      MediaBrowserCompat.MediaItem(
                              description,
                              MediaBrowserCompat.MediaItem.FLAG_BROWSABLE
                      )
                    } else {
                      MediaBrowserCompat.MediaItem(
                              description,
                              MediaBrowserCompat.MediaItem.FLAG_PLAYABLE
                      )
                    }
                  }
          result.sendResult(children as MutableList<MediaBrowserCompat.MediaItem>?)
        }
      } else if (mediaIdParts[3] == "COLLECTIONS") {
        Log.d(tag, "Loading collections from library ${mediaIdParts[2]}")
        mediaManager.loadLibraryCollectionsWithAudio(mediaIdParts[2]) { collectionItems ->
          Log.d(tag, "Received ${collectionItems.size} collections")
          val children =
                  collectionItems.map { collectionItem ->
                    val description = collectionItem.getMediaDescription(null, ctx)
                    MediaBrowserCompat.MediaItem(
                            description,
                            MediaBrowserCompat.MediaItem.FLAG_BROWSABLE
                    )
                  }
          result.sendResult(children as MutableList<MediaBrowserCompat.MediaItem>?)
        }
      } else if (mediaIdParts[3] == "COLLECTION") {
        Log.d(tag, "Loading collection ${mediaIdParts[4]} books from library ${mediaIdParts[2]}")
        mediaManager.loadLibraryCollectionBooksWithAudio(mediaIdParts[2], mediaIdParts[4]) {
                libraryItems ->
          Log.d(tag, "Received ${libraryItems.size} collections")
          val children =
                  libraryItems.map { libraryItem ->
                    val progress =
                            mediaManager.serverUserMediaProgress.find {
                              it.libraryItemId == libraryItem.id
                            }
                    val localLibraryItem =
                            DeviceManager.dbManager.getLocalLibraryItemByLId(libraryItem.id)
                    libraryItem.localLibraryItemId = localLibraryItem?.id
                    val description = libraryItem.getMediaDescription(progress, ctx)
                    MediaBrowserCompat.MediaItem(
                            description,
                            MediaBrowserCompat.MediaItem.FLAG_PLAYABLE
                    )
                  }
          result.sendResult(children as MutableList<MediaBrowserCompat.MediaItem>?)
        }
      } else if (mediaIdParts[3] == "DISCOVERY") {
        Log.d(tag, "Loading discovery from library ${mediaIdParts[2]}")
        mediaManager.loadLibraryDiscoveryBooksWithAudio(mediaIdParts[2]) { libraryItems ->
          Log.d(tag, "Received ${libraryItems.size} libraryItems for discovery")
          val children =
                  libraryItems.map { libraryItem ->
                    val progress =
                            mediaManager.serverUserMediaProgress.find {
                              it.libraryItemId == libraryItem.id
                            }
                    val localLibraryItem =
                            DeviceManager.dbManager.getLocalLibraryItemByLId(libraryItem.id)
                    libraryItem.localLibraryItemId = localLibraryItem?.id
                    val description = libraryItem.getMediaDescription(progress, ctx)
                    MediaBrowserCompat.MediaItem(
                            description,
                            MediaBrowserCompat.MediaItem.FLAG_PLAYABLE
                    )
                  }
          result.sendResult(children as MutableList<MediaBrowserCompat.MediaItem>?)
        }
      } else {
        result.sendResult(null)
      }
    } else {
      Log.d(tag, "Loading podcast episodes for podcast $parentMediaId")
      mediaManager.loadPodcastEpisodeMediaBrowserItems(parentMediaId, ctx) { result.sendResult(it) }
    }
  }

  override fun onSearch(
          query: String,
          extras: Bundle?,
          result: Result<MutableList<MediaBrowserCompat.MediaItem>>
  ) {
    result.detach()
    // Cache is per server/library state so it isn't stale after connecting or switching servers
    val cacheKey = "$query|${DeviceManager.serverConnectionConfigId}|${mediaManager.serverLibraries.size}"
    if (cachedSearch == cacheKey) {
      result.sendResult(cachedSearchResults)
      return
    }

    // Runs off the main thread: server searches are network calls (previously runBlocking here risked ANRs)
    browseScope.launch {
      Log.d(tag, "Search bundle: $extras")
      val found: MutableList<MediaBrowserCompat.MediaItem> = mutableListOf()

      // Downloaded items first, searchable offline
      try {
        val downloadsTitle = getString(R.string.auto_group_downloads)
        LocalAutoMedia.search(query).forEach { target ->
          val item = target.item
          val description = item.getMediaDescription(DeviceManager.dbManager.getLocalMediaProgress(item.id), ctx, downloadsTitle)
          val flag = if (item.isPodcast) MediaBrowserCompat.MediaItem.FLAG_BROWSABLE else MediaBrowserCompat.MediaItem.FLAG_PLAYABLE
          found += MediaBrowserCompat.MediaItem(description, flag)
        }
      } catch (e: Exception) {
        AbsLogger.error(tag, "onSearch: Local search failed: $e")
      }

      val foundBooks: MutableList<MediaBrowserCompat.MediaItem> = mutableListOf()
      val foundSeries: MutableList<MediaBrowserCompat.MediaItem> = mutableListOf()
      val foundAuthors: MutableList<MediaBrowserCompat.MediaItem> = mutableListOf()
      mediaManager.serverLibraries.forEach { serverLibrary ->
        // Skip searching library if it doesn't have any audio files
        if (serverLibrary.stats?.numAudioFiles == 0) return@forEach
        try {
          val searchResult = mediaManager.doSearch(serverLibrary.id, query)
          searchResult["book"]?.let { foundBooks.addAll(it) }
          searchResult["series"]?.let { foundSeries.addAll(it) }
          searchResult["authors"]?.let { foundAuthors.addAll(it) }
        } catch (e: Exception) {
          AbsLogger.error(tag, "onSearch: Server search failed for library ${serverLibrary.id}: $e")
        }
      }
      found.addAll(foundBooks)
      found.addAll(foundSeries)
      found.addAll(foundAuthors)

      mainHandler.post {
        cachedSearch = cacheKey
        cachedSearchResults = found
        result.sendResult(found)
        Log.d(tag, "onSearch: Done (${found.size} results)")
      }
    }
  }

  //
  // SHAKE SENSOR
  //
  private fun initSensor() {
    // ShakeDetector initialization
    mSensorManager = getSystemService(SENSOR_SERVICE) as SensorManager
    mAccelerometer = mSensorManager!!.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)

    mShakeDetector = ShakeDetector()
    mShakeDetector!!.setOnShakeListener(
            object : ShakeDetector.OnShakeListener {
              override fun onShake(count: Int) {
                Log.d(tag, "PHONE SHAKE! $count")
                sleepTimerManager.handleShake()
              }
            }
    )
  }

  // Shake sensor used for sleep timer
  fun registerSensor() {
    if (isShakeSensorRegistered) {
      Log.i(tag, "Shake sensor already registered")
      return
    }
    shakeSensorUnregisterTask?.cancel()

    Log.d(tag, "Registering shake SENSOR ${mAccelerometer?.isWakeUpSensor}")
    val success =
            mSensorManager!!.registerListener(
                    mShakeDetector,
                    mAccelerometer,
                    SensorManager.SENSOR_DELAY_UI
            )
    if (success) isShakeSensorRegistered = true
  }

  fun unregisterSensor() {
    if (!isShakeSensorRegistered) return

    // Unregister shake sensor after wake up expiration
    shakeSensorUnregisterTask?.cancel()
    shakeSensorUnregisterTask =
            Timer("ShakeUnregisterTimer", false).schedule(SLEEP_TIMER_WAKE_UP_EXPIRATION) {
              Handler(Looper.getMainLooper()).post {
                Log.d(tag, "wake time expired: Unregistering shake sensor")
                mSensorManager!!.unregisterListener(mShakeDetector)
                isShakeSensorRegistered = false
              }
            }
  }

  private val networkCallback =
          object : ConnectivityManager.NetworkCallback() {
            // Network capabilities have changed for the network
            override fun onCapabilitiesChanged(
                    network: Network,
                    networkCapabilities: NetworkCapabilities
            ) {
              super.onCapabilitiesChanged(network, networkCapabilities)

              isUnmeteredNetwork =
                      networkCapabilities.hasCapability(
                              NetworkCapabilities.NET_CAPABILITY_NOT_METERED
                      )
              hasNetworkConnectivity =
                      networkCapabilities.hasCapability(
                              NetworkCapabilities.NET_CAPABILITY_VALIDATED
                      ) &&
                              networkCapabilities.hasCapability(
                                      NetworkCapabilities.NET_CAPABILITY_INTERNET
                              )
              Log.i(
                      tag,
                      "Network capabilities changed. hasNetworkConnectivity=$hasNetworkConnectivity | isUnmeteredNetwork=$isUnmeteredNetwork"
              )
              clientEventEmitter?.onNetworkMeteredChanged(isUnmeteredNetwork)
              if (hasNetworkConnectivity) {
                // Force android auto loading if libraries are empty.
                // Lack of network connectivity is most likely reason for libraries being empty
                if (isBrowseTreeInitialized() &&
                                firstLoadDone &&
                                mediaManager.serverLibraries.isEmpty()
                ) {
                  forceReloadingAndroidAuto = true
                  notifyChildrenChanged("/")
                } else if (isUnmeteredNetwork) {
                  // e.g. arriving home: send listening done offline to the server (throttled)
                  syncLocalProgressWithServer()
                }
              }
            }
          }

  inner class JumpBackwardCustomActionProvider : CustomActionProvider {
    override fun onCustomAction(player: Player, action: String, extras: Bundle?) {
      /*
      This does not appear to ever get called. Instead, MediaSessionCallback.onCustomAction() is
      responsible to reacting to a custom action.
       */
    }

    override fun getCustomAction(player: Player): PlaybackStateCompat.CustomAction? {
      return PlaybackStateCompat.CustomAction.Builder(
                      CUSTOM_ACTION_JUMP_BACKWARD,
                      getContext().getString(R.string.action_jump_backward),
                      R.drawable.exo_icon_rewind
              )
              .build()
    }
  }

  inner class JumpForwardCustomActionProvider : CustomActionProvider {
    override fun onCustomAction(player: Player, action: String, extras: Bundle?) {
      /*
      This does not appear to ever get called. Instead, MediaSessionCallback.onCustomAction() is
      responsible to reacting to a custom action.
       */
    }

    override fun getCustomAction(player: Player): PlaybackStateCompat.CustomAction? {
      return PlaybackStateCompat.CustomAction.Builder(
                      CUSTOM_ACTION_JUMP_FORWARD,
                      getContext().getString(R.string.action_jump_forward),
                      R.drawable.exo_icon_fastforward
              )
              .build()
    }
  }

  inner class SkipForwardCustomActionProvider : CustomActionProvider {
    override fun onCustomAction(player: Player, action: String, extras: Bundle?) {
      /*
      This does not appear to ever get called. Instead, MediaSessionCallback.onCustomAction() is
      responsible to reacting to a custom action.
       */
    }

    override fun getCustomAction(player: Player): PlaybackStateCompat.CustomAction? {
      return PlaybackStateCompat.CustomAction.Builder(
                      CUSTOM_ACTION_SKIP_FORWARD,
                      getContext().getString(R.string.action_skip_forward),
                      R.drawable.skip_next_24
              )
              .build()
    }
  }

  inner class SkipBackwardCustomActionProvider : CustomActionProvider {
    override fun onCustomAction(player: Player, action: String, extras: Bundle?) {
      /*
      This does not appear to ever get called. Instead, MediaSessionCallback.onCustomAction() is
      responsible to reacting to a custom action.
       */
    }

    override fun getCustomAction(player: Player): PlaybackStateCompat.CustomAction? {
      return PlaybackStateCompat.CustomAction.Builder(
                      CUSTOM_ACTION_SKIP_BACKWARD,
                      getContext().getString(R.string.action_skip_backward),
                      R.drawable.skip_previous_24
              )
              .build()
    }
  }

  inner class ChangePlaybackSpeedCustomActionProvider : CustomActionProvider {
    override fun onCustomAction(player: Player, action: String, extras: Bundle?) {
      /*
      This does not appear to ever get called. Instead, MediaSessionCallback.onCustomAction() is
      responsible to reacting to a custom action.
       */
    }

    override fun getCustomAction(player: Player): PlaybackStateCompat.CustomAction? {
      val playbackRate = mediaManager.getSavedPlaybackRate()

      // Show the icon of the closest preset when a non preset speed is set in the phone app
      val drawable: Int =
              when (PlaybackSpeedCycle.nearest(playbackRate)) {
                0.5f -> R.drawable.ic_play_speed_0_5x
                1.0f -> R.drawable.ic_play_speed_1_0x
                1.2f -> R.drawable.ic_play_speed_1_2x
                1.5f -> R.drawable.ic_play_speed_1_5x
                2.0f -> R.drawable.ic_play_speed_2_0x
                else -> R.drawable.ic_play_speed_3_0x
              }
      val customActionExtras = Bundle()
      customActionExtras.putFloat("speed", playbackRate)
      return PlaybackStateCompat.CustomAction.Builder(
                      CUSTOM_ACTION_CHANGE_SPEED,
                      getContext().getString(R.string.action_change_speed),
                      drawable
              )
              .setExtras(customActionExtras)
              .build()
    }
  }
}
