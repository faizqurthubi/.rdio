package com.otoradio.app.playback

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.media.AudioManager
import android.os.Bundle
import android.view.KeyEvent
import androidx.media3.session.CommandButton
import androidx.media3.session.DefaultMediaNotificationProvider
import androidx.media3.session.SessionCommand
import androidx.media3.session.SessionResult
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Shader
import android.net.Uri
import android.os.SystemClock
import android.util.Log
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.datasource.HttpDataSource
import androidx.media3.exoplayer.source.LoadEventInfo
import androidx.media3.exoplayer.source.MediaLoadData
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.analytics.AnalyticsListener
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.common.Metadata
import androidx.media3.extractor.metadata.icy.IcyInfo
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaSessionService
import com.otoradio.app.MainActivity
import com.otoradio.app.audio.EqualizerController
import com.otoradio.app.data.RadioRepository
import com.otoradio.app.data.local.SettingsStore
import com.otoradio.app.data.model.Station
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import kotlin.math.min
import kotlin.random.Random

@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
@AndroidEntryPoint
class RadioPlayerService : MediaSessionService() {

    @Inject lateinit var equalizer: EqualizerController
    @Inject lateinit var repository: RadioRepository
    @Inject lateinit var logoStore: com.otoradio.app.data.local.LogoStore
    @Inject lateinit var settingsStore: SettingsStore

    private var player: ExoPlayer? = null
    private var mediaSession: MediaSession? = null
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    private var currentStation: Station? = null
    private var urlIndex = 0
    private var softRetry = 0
    private var reconnectJob: Job? = null
    private var sleepJob: Job? = null
    private var autoReconnect = true
    private var dataSaver = false

    // Volume lewat tahan-tombol headset: AudioManager sistem (STREAM_MUSIC).
    private val audioManager by lazy { getSystemService(Context.AUDIO_SERVICE) as AudioManager }
    // Throttle langkah volume saat tombol ditahan (event repeat datang rapat).
    private var lastVolumeAdjustMs = 0L

    private val httpClient = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(45, TimeUnit.SECONDS)
        .followRedirects(true)
        .followSslRedirects(true)
        .retryOnConnectionFailure(true)
        .build()

    override fun onCreate() {
        super.onCreate()
        val dataSourceFactory = OkHttpDataSource.Factory(httpClient)
            .setUserAgent(USER_AGENT)
            .setDefaultRequestProperties(mapOf("Icy-MetaData" to "1"))

        val loadControl = DefaultLoadControl.Builder()
            .setBufferDurationsMs(
                MIN_BUFFER_MS, MAX_BUFFER_MS,
                BUFFER_FOR_PLAYBACK_MS, BUFFER_FOR_PLAYBACK_AFTER_REBUFFER_MS
            )
            .build()

        // Sadap PCM di pipeline audio untuk spektrum sungguhan (tanpa izin RECORD_AUDIO).
        val renderersFactory = object : androidx.media3.exoplayer.DefaultRenderersFactory(this) {
            override fun buildAudioSink(
                context: android.content.Context,
                enableFloatOutput: Boolean,
                enableAudioTrackPlaybackParams: Boolean
            ): androidx.media3.exoplayer.audio.AudioSink {
                return androidx.media3.exoplayer.audio.DefaultAudioSink.Builder(context)
                    .setAudioProcessorChain(
                        androidx.media3.exoplayer.audio.DefaultAudioSink.DefaultAudioProcessorChain(
                            com.otoradio.app.audio.SpectrumAudioProcessor()
                        )
                    )
                    .setEnableFloatOutput(enableFloatOutput)
                    .setEnableAudioTrackPlaybackParams(enableAudioTrackPlaybackParams)
                    .build()
            }
        }

        val exo = ExoPlayer.Builder(this, renderersFactory)
            .setMediaSourceFactory(DefaultMediaSourceFactory(dataSourceFactory))
            .setLoadControl(loadControl)
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(C.USAGE_MEDIA)
                    .setContentType(C.AUDIO_CONTENT_TYPE_MUSIC)
                    .build(),
                /* handleAudioFocus = */ true
            )
            .setHandleAudioBecomingNoisy(true)
            .setWakeMode(C.WAKE_MODE_NETWORK)
            .build()

        exo.addAnalyticsListener(object : AnalyticsListener {
            override fun onAudioSessionIdChanged(eventTime: AnalyticsListener.EventTime, audioSessionId: Int) {
                Log.d(TAG, "audioSessionId=$audioSessionId")
                equalizer.attach(audioSessionId)
            }

            override fun onLoadCompleted(
                eventTime: AnalyticsListener.EventTime,
                loadEventInfo: LoadEventInfo,
                mediaLoadData: MediaLoadData
            ) {
                // Hitung semua byte yang benar-benar turun (audio + playlist HLS).
                PlaybackBus.addBytesLoaded(loadEventInfo.bytesLoaded)
            }

            override fun onMetadata(eventTime: AnalyticsListener.EventTime, metadata: Metadata) {
                for (i in 0 until metadata.length()) {
                    val entry = metadata.get(i)
                    if (entry is IcyInfo && !entry.title.isNullOrBlank()) {
                        PlaybackBus.icyTitle.value = entry.title
                        PlaybackBus.icyStation.value = entry.url
                    }
                }
            }

        })

        exo.addListener(object : Player.Listener {
            override fun onPlayerError(error: PlaybackException) {
                Log.w(TAG, "player error ${error.errorCode} ${error.message}")
                PlaybackBus.lastError.value = describe(error)
                handlePlaybackFailure(error)
            }

            override fun onPlaybackStateChanged(playbackState: Int) {
                if (playbackState == Player.STATE_READY) {
                    softRetry = 0
                    PlaybackBus.lastError.value = null
                    PlaybackBus.reconnectAttempt.value = 0
                }
            }

            override fun onIsPlayingChanged(isPlaying: Boolean) {
                if (isPlaying) PlaybackBus.lastError.value = null
            }
        })

        player = exo
        runCatching {
            setMediaNotificationProvider(
                androidx.media3.session.DefaultMediaNotificationProvider.Builder(this).build()
                    .also { it.setSmallIcon(com.otoradio.app.R.drawable.ic_stat_radio) }
            )
        }
        mediaSession = MediaSession.Builder(this, exo)
            .setCallback(object : MediaSession.Callback {
                override fun onConnect(
                    session: MediaSession,
                    controller: MediaSession.ControllerInfo
                ): MediaSession.ConnectionResult {
                    val available = MediaSession.ConnectionResult.DEFAULT_SESSION_AND_LIBRARY_COMMANDS.buildUpon()
                        .add(SessionCommand(ACTION_PLAY_STATION, Bundle.EMPTY))
                        .add(SessionCommand(ACTION_SLEEP_TIMER, Bundle.EMPTY))
                        .add(SessionCommand(ACTION_CANCEL_SLEEP, Bundle.EMPTY))
                        .add(SessionCommand(ACTION_STOP, Bundle.EMPTY))
                        .add(SessionCommand(ACTION_NEXT_STATION, Bundle.EMPTY))
                        .add(SessionCommand(ACTION_PREV_STATION, Bundle.EMPTY))
                        .build()
                    return MediaSession.ConnectionResult.accept(available, MediaSession.ConnectionResult.DEFAULT_PLAYER_COMMANDS)
                }

                override fun onCustomCommand(
                    session: MediaSession,
                    controller: MediaSession.ControllerInfo,
                    customCommand: SessionCommand,
                    args: Bundle
                ): ListenableFuture<SessionResult> {
                    when (customCommand.customAction) {
                        ACTION_PLAY_STATION -> {
                            val name = args.getString("name") ?: return immediate(SessionResult.RESULT_ERROR_BAD_VALUE)
                            val url = args.getString("url") ?: return immediate(SessionResult.RESULT_ERROR_BAD_VALUE)
                            val id = args.getString("id") ?: name
                            val alt = args.getStringArrayList("alts") ?: arrayListOf()
                            val station = repository.stationById(id) ?: Station(
                                id = id,
                                name = name,
                                streamUrl = url,
                                altUrls = alt,
                                frequency = args.getString("frequency"),
                                city = args.getString("city"),
                                website = args.getString("website"),
                                source = "session"
                            )
                            playStation(station)
                            return immediate(SessionResult.RESULT_SUCCESS)
                        }
                        ACTION_SLEEP_TIMER -> {
                            startSleepTimer(args.getInt("minutes", 30))
                            return immediate(SessionResult.RESULT_SUCCESS)
                        }
                        ACTION_CANCEL_SLEEP -> {
                            cancelSleepTimer()
                            return immediate(SessionResult.RESULT_SUCCESS)
                        }
                        ACTION_NEXT_STATION -> {
                            skipToNextStation()
                            return immediate(SessionResult.RESULT_SUCCESS)
                        }
                        ACTION_PREV_STATION -> {
                            skipToPreviousStation()
                            return immediate(SessionResult.RESULT_SUCCESS)
                        }
                    }
                    return super.onCustomCommand(session, controller, customCommand, args)
                }

                /**
                 * Titik intersepsi tombol headset Bluetooth (Media3 1.4.1).
                 *
                 * MediaSessionImpl memanggil callback ini DULU untuk setiap ACTION_MEDIA_BUTTON,
                 * sebelum penanganan internalnya. Tanpa override ini, KEYCODE_MEDIA_NEXT /
                 * KEYCODE_MEDIA_PREVIOUS diteruskan ke Player.seekToNext()/seekToPrevious()
                 * yang pada timeline 1 item tidak mengganti stasiun (next hanya re-sync ke
                 * live edge; previous tidak tersedia sama sekali untuk stream live).
                 *
                 * - Tekan sekali (repeatCount == 0): pindah stasiun (next/prev dalam antrean).
                 * - Tahan (repeatCount > 0, event ACTION_DOWN berulang): naik/turunkan volume
                 *   STREAM_MUSIC selangkah, dengan throttle. Ini untuk headset yang memetakan
                 *   tahan-tombol-next/prev ke volume. Headset yang memakai AVRCP absolute
                 *   volume (tombol volume khusus) ditangani OS, bukan di sini.
                 * - Tombol lain (play/pause dsb.): kembalikan false agar penanganan default
                 *   Media3 jalan, termasuk deteksi double-tap play/pause -> next.
                 */
                @Suppress("DEPRECATION")
                override fun onMediaButtonEvent(
                    session: MediaSession,
                    controller: MediaSession.ControllerInfo,
                    intent: Intent
                ): Boolean {
                    val keyEvent =
                        intent.getParcelableExtra<KeyEvent>(Intent.EXTRA_KEY_EVENT) ?: return false
                    if (keyEvent.action != KeyEvent.ACTION_DOWN) return false
                    return when (keyEvent.keyCode) {
                        KeyEvent.KEYCODE_MEDIA_NEXT -> {
                            if (keyEvent.repeatCount > 0) adjustVolumeForHold(raise = true)
                            else {
                                skipToNextStation()
                                true
                            }
                        }
                        KeyEvent.KEYCODE_MEDIA_PREVIOUS -> {
                            if (keyEvent.repeatCount > 0) adjustVolumeForHold(raise = false)
                            else {
                                skipToPreviousStation()
                                true
                            }
                        }
                        else -> false
                    }
                }

                /**
                 * Intersepsi perintah seek dari controller (tombol Next di notifikasi,
                 * double-tap play/pause headset, Android Auto, MediaController lain).
                 * Dipanggil Media3 SEBELUM perintah dieksekusi; kembalikan RESULT_SUCCESS
                 * agar perintah tetap jalan (seek hasil akhirnya jadi no-op / re-sync live
                 * edge yang tidak berbahaya setelah stasiun diganti).
                 *
                 * Catatan: COMMAND_SEEK_TO_PREVIOUS tidak pernah sampai ke sini untuk stream
                 * live non-seekable karena player tidak mengiklankannya sebagai available
                 * command (Util.getAvailableCommands) — previous dari controller hanya bisa
                 * lewat onMediaButtonEvent / ACTION_PREV_STATION di atas.
                 */
                @Suppress("DEPRECATION")
                override fun onPlayerCommandRequest(
                    session: MediaSession,
                    controller: MediaSession.ControllerInfo,
                    @androidx.media3.common.Player.Command playerCommand: Int
                ): Int {
                    when (playerCommand) {
                        androidx.media3.common.Player.COMMAND_SEEK_TO_NEXT -> skipToNextStation()
                        androidx.media3.common.Player.COMMAND_SEEK_TO_PREVIOUS ->
                            skipToPreviousStation()
                    }
                    return super.onPlayerCommandRequest(session, controller, playerCommand)
                }
            })
            .setSessionActivity(
                PendingIntent.getActivity(
                    this, 0,
                    Intent(this, MainActivity::class.java),
                    PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
                )
            )
            .build()

        // Tombol Previous di notifikasi. COMMAND_SEEK_TO_PREVIOUS tidak tersedia untuk
        // stream live (Util.getAvailableCommands), sehingga notifikasi bawaan tidak pernah
        // menampilkan tombol Previous — sediakan sebagai custom layout. Tombol Next tidak
        // perlu custom: tombol standar sudah muncul (live+dynamic) dan dialihkan ke
        // skipToNextStation() lewat onPlayerCommandRequest.
        mediaSession?.setCustomLayout(
            listOf(
                CommandButton.Builder(CommandButton.ICON_PREVIOUS)
                    .setSessionCommand(SessionCommand(ACTION_PREV_STATION, Bundle.EMPTY))
                    .setDisplayName("Sebelumnya")
                    .setExtras(
                        Bundle().apply {
                            putInt(
                                DefaultMediaNotificationProvider.COMMAND_KEY_COMPACT_VIEW_INDEX, 0
                            )
                        }
                    )
                    .build()
            )
        )

        scope.launch {
            val s0 = settingsStore.settings.first()
            autoReconnect = s0.autoReconnect
            dataSaver = s0.dataSaver
            applyDataSaver()
            settingsStore.settings.collect {
                autoReconnect = it.autoReconnect
                if (it.dataSaver != dataSaver) {
                    dataSaver = it.dataSaver
                    applyDataSaver()
                }
            }
        }
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaSession? = mediaSession

    override fun onTaskRemoved(rootIntent: Intent?) {
        val p = player
        if (p == null || !p.playWhenReady || p.mediaItemCount == 0) {
            stopSelf()
        }
    }

    override fun onDestroy() {
        sleepJob?.cancel()
        reconnectJob?.cancel()
        mediaSession?.run {
            player.release()
            release()
        }
        mediaSession = null
        equalizer.release()
        player = null
        scope.cancel()
        super.onDestroy()
    }

    // ---------------------------------------------------------------- playback

    /** Dipanggil dari MediaSession custom command maupun dari UI lewat controller. */
    fun playStation(station: Station) {
        val p = player ?: return
        currentStation = station
        urlIndex = 0
        softRetry = 0
        PlaybackBus.currentStation.value = station
        PlaybackBus.icyTitle.value = null
        PlaybackBus.lastError.value = null
        p.setMediaItem(buildItem(station, station.preferredUrl(dataSaver)))
        p.prepare()
        p.playWhenReady = true
        scope.launch {
            repository.recordHistory(station)
            settingsStore.setLastStation(station.id)
        }
    }

    // ------------------------------------------------- next / previous station

    /**
     * Definisi next/previous untuk RADIO: pindah ke stasiun berikutnya/sebelumnya
     * dalam antrean konteks yang sedang aktif (Favorit / playlist / hasil cari /
     * katalog — sama seperti tombol next/prev di UI), melingkar (wrap-around).
     * Dipakai tombol headset Bluetooth, tombol notifikasi, dan double-tap.
     */
    fun skipToNextStation() = skipStation(+1)

    fun skipToPreviousStation() = skipStation(-1)

    private fun skipStation(delta: Int) {
        val current = currentStation ?: return
        // Antrean dari UI (dipublikasikan MainViewModel.play); fallback katalog penuh
        // bila service belum pernah menerima antrean (mis. resume setelah restart).
        val list = PlaybackBus.queue.value.ifEmpty { repository.allStations() }
        if (list.size < 2) {
            Log.d(TAG, "skip diabaikan: antrean hanya ${list.size} stasiun")
            return
        }
        val index = list.indexOfFirst { it.id == current.id }
        if (index < 0) {
            // Stasiun saat ini tidak ada di antrean (mis. antrean berubah): mulai dari awal.
            Log.i(TAG, "skip: ${current.name} tidak ada di antrean, mainkan ${list.first().name}")
            playStation(list.first())
            return
        }
        val nextIndex = ((index + delta) % list.size + list.size) % list.size
        Log.i(TAG, "skip ${if (delta > 0) "next" else "prev"}: ${current.name} -> ${list[nextIndex].name}")
        playStation(list[nextIndex])
    }

    /**
     * Volume saat tombol headset DITAHAN (long-press next/prev). Mengubah volume
     * STREAM_MUSIC sistem selangkah; event repeat yang datang rapat di-throttle
     * supaya volume tidak langsung lompat ke maksimum.
     */
    private fun adjustVolumeForHold(raise: Boolean): Boolean {
        val now = SystemClock.elapsedRealtime()
        if (now - lastVolumeAdjustMs < VOLUME_HOLD_STEP_MIN_MS) return true
        lastVolumeAdjustMs = now
        audioManager.adjustStreamVolume(
            AudioManager.STREAM_MUSIC,
            if (raise) AudioManager.ADJUST_RAISE else AudioManager.ADJUST_LOWER,
            AudioManager.FLAG_SHOW_UI
        )
        return true
    }

    private fun buildItem(station: Station, url: String): MediaItem {
        val mime = when {
            Station.isHls(url) -> MimeTypes.APPLICATION_M3U8
            url.contains(".mpd", true) -> MimeTypes.APPLICATION_MPD
            else -> MimeTypes.BASE_TYPE_AUDIO
        }
        return MediaItem.Builder()
            .setUri(Uri.parse(url))
            .setMimeType(mime)
            .setMediaId(station.id)
            .setMediaMetadata(
                MediaMetadata.Builder()
                    .setTitle(station.name)
                    .setArtist(station.subtitle)
                    .setIsBrowsable(false)
                    .setIsPlayable(true)
                    .setArtworkData(artworkFor(station), MediaMetadata.PICTURE_TYPE_FRONT_COVER)
                    .build()
            )
            .build()
    }

    private fun handlePlaybackFailure(error: PlaybackException? = null) {
        val station = currentStation ?: return
        val p = player ?: return
        // HTTP 4xx (mis. stream dihapus / URL salah) tidak akan sembuh dengan
        // retry — langsung berhenti, jangan buang data seluler.
        val httpCode = (error?.cause as? HttpDataSource.InvalidResponseCodeException)?.responseCode
        if (httpCode != null && httpCode in 400..499) {
            PlaybackBus.lastError.value = "Server menolak (HTTP $httpCode). Coba stasiun lain."
            return
        }
        val urls = station.orderedUrls(dataSaver)
        if (urlIndex + 1 < urls.size) {
            urlIndex++
            Log.i(TAG, "fallback URL #${urlIndex + 1} untuk ${station.name}")
            PlaybackBus.reconnectAttempt.value = urlIndex
            p.setMediaItem(buildItem(station, urls[urlIndex]))
            p.prepare()
            p.playWhenReady = true
            return
        }
        // Hemat Data: cukup 1x percobaan ulang, jangan 3x.
        val maxRetries = if (dataSaver) 1 else MAX_SOFT_RETRIES
        if (!autoReconnect || softRetry >= maxRetries) {
            PlaybackBus.lastError.value = "Stream tidak dapat diputar. Coba stasiun lain."
            return
        }
        softRetry++
        urlIndex = 0
        val waitMs = min(2_000L * softRetry, 12_000L) + Random.nextLong(0, 500)
        PlaybackBus.reconnectAttempt.value = softRetry
        PlaybackBus.lastError.value = "Menyambung ulang (${softRetry}/${maxRetries})…"
        reconnectJob?.cancel()
        reconnectJob = scope.launch {
            delay(waitMs)
            val s = currentStation ?: return@launch
            p.setMediaItem(buildItem(s, s.preferredUrl(dataSaver)))
            p.prepare()
            p.playWhenReady = true
        }
    }

    /** Terapkan batas bitrate Hemat Data ke track selection (berlaku untuk
     *  stream adaptif HLS/DASH; stream MP3/AAC progresif tidak punya varian
     *  bitrate sehingga tidak terpengaruh — untuk itu lihat orderedUrls()). */
    private fun applyDataSaver() {
        val p = player ?: return
        p.trackSelectionParameters = p.trackSelectionParameters.buildUpon()
            .setMaxAudioBitrate(if (dataSaver) MAX_AUDIO_BITRATE_DATA_SAVER else Int.MAX_VALUE)
            .build()
    }

    private fun describe(e: PlaybackException): String = when (e.errorCode) {
        PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS -> "Server menolak (HTTP). Coba lagi nanti."
        PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED,
        PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT -> "Jaringan bermasalah."
        PlaybackException.ERROR_CODE_IO_UNSPECIFIED -> "Stream terputus."
        else -> "Gagal memutar stream (${e.errorCodeName})."
    }

    // ------------------------------------------------------------- sleep timer

    fun startSleepTimer(minutes: Int) {
        sleepJob?.cancel()
        val deadline = SystemClock.elapsedRealtime() + minutes * 60_000L
        PlaybackBus.sleepDeadline.value = deadline
        sleepJob = scope.launch {
            delay(minutes * 60_000L)
            player?.pause()
            PlaybackBus.sleepDeadline.value = null
        }
    }

    fun cancelSleepTimer() {
        sleepJob?.cancel()
        sleepJob = null
        PlaybackBus.sleepDeadline.value = null
    }

    // ------------------------------------------------------------ notification

    private fun artworkFor(station: Station): ByteArray {
        // 1) logo asli stasiun (assets/logos) bila ada
        logoStore.loadBitmapBlocking(station.logoAsset)?.let { bmp ->
            runCatching {
                val out = java.io.ByteArrayOutputStream()
                bmp.compress(Bitmap.CompressFormat.PNG, 92, out)
                return out.toByteArray()
            }
        }
        // 2) fallback: tile gradien + inisial
        return generatedArtwork(station)
    }

    private fun generatedArtwork(station: Station): ByteArray = runCatching {
        val size = 512
        val bmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        val seed = station.accentSeed
        val c1 = Color.HSVToColor(floatArrayOf((seed % 360).toFloat(), 0.45f, 0.85f))
        val c2 = Color.HSVToColor(floatArrayOf(((seed / 7) % 360).toFloat(), 0.55f, 0.45f))
        val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        paint.shader = LinearGradient(0f, 0f, size.toFloat(), size.toFloat(), c1, c2, Shader.TileMode.CLAMP)
        canvas.drawRect(0f, 0f, size.toFloat(), size.toFloat(), paint)
        val text = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            textSize = 220f
            textAlign = Paint.Align.CENTER
            isFakeBoldText = true
        }
        val initials = station.name.split(" ").filter { it.isNotBlank() }.take(2)
            .joinToString("") { it.first().uppercase() }
        canvas.drawText(initials, size / 2f, size / 2f + 80f, text)
        val out = java.io.ByteArrayOutputStream()
        bmp.compress(Bitmap.CompressFormat.PNG, 90, out)
        bmp.recycle()
        out.toByteArray()
    }.getOrElse { ByteArray(0) }

    private fun immediate(result: Int): ListenableFuture<SessionResult> =
        Futures.immediateFuture(SessionResult(result))

    companion object {
        const val ACTION_PLAY_STATION = "com.otoradio.app.PLAY_STATION"
        const val ACTION_SLEEP_TIMER = "com.otoradio.app.SLEEP_TIMER"
        const val ACTION_CANCEL_SLEEP = "com.otoradio.app.CANCEL_SLEEP"
        const val ACTION_STOP = "com.otoradio.app.STOP"
        // Dipakai tombol Previous/Next di notifikasi (custom layout) — lihat diagnosis Bug 2:
        // COMMAND_SEEK_TO_PREVIOUS tidak tersedia untuk stream live, jadi Previous
        // notifikasi harus lewat custom command.
        const val ACTION_NEXT_STATION = "com.otoradio.app.NEXT_STATION"
        const val ACTION_PREV_STATION = "com.otoradio.app.PREV_STATION"

        // Jeda minimum antar langkah volume saat tombol headset ditahan.
        private const val VOLUME_HOLD_STEP_MIN_MS = 150L

        private const val TAG = "RadioPlayerService"
        const val USER_AGENT =
            "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Mobile Safari/537.36"

        private const val MIN_BUFFER_MS = 10_000
        private const val MAX_BUFFER_MS = 30_000
        private const val BUFFER_FOR_PLAYBACK_MS = 2_500
        private const val BUFFER_FOR_PLAYBACK_AFTER_REBUFFER_MS = 5_000
        private const val MAX_SOFT_RETRIES = 3
        /** Batas bitrate stream adaptif (HLS/DASH) saat Hemat Data aktif. */
        private const val MAX_AUDIO_BITRATE_DATA_SAVER = 96_000
    }
}
