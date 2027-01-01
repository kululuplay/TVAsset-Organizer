@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)

package tv.kstream.app

import android.content.Context
import android.os.Handler
import android.os.SystemClock
import android.view.KeyEvent as AKey
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.common.Tracks
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.datasource.HttpDataSource
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.Renderer
import androidx.media3.exoplayer.mediacodec.MediaCodecInfo
import androidx.media3.exoplayer.mediacodec.MediaCodecSelector
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.video.MediaCodecVideoRenderer
import androidx.media3.exoplayer.video.VideoRendererEventListener
import androidx.media3.extractor.DefaultExtractorsFactory
import androidx.media3.extractor.ts.DefaultTsPayloadReaderFactory
import androidx.media3.extractor.ts.TsExtractor
import androidx.media3.ui.PlayerView
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import tv.kstream.app.kululu.AppLog // Kululu edition
import tv.kstream.app.kululu.VideoRescue // Kululu edition
import tv.kstream.app.kululu.mkvSubtitleSafe // Kululu edition
import tv.kstream.app.kululu.playback.PlaybackMeasure // Kululu edition
import java.util.Locale

/** [next] builds the request for the following episode, when there is one. [fix]: what a frozen picture made this player change ([filmStuckStep]). */
class PlayRequest(
    val url: String, val title: String, val sub: String, val start: Long, val resume: Store.Resume,
    val next: (() -> PlayRequest)? = null, val fix: FilmStep? = null,
)

/**
 * Why playback stopped, in the viewer's language. For catch-up ([archive]) any HTTP error means the programme is not in
 * the archive: the panel answers those with 403, which would otherwise read as "access denied".
 */
fun playbackErrorText(e: PlaybackException, archive: Boolean = false): String {
    val http = generateSequence<Throwable>(e) { it.cause }.filterIsInstance<HttpDataSource.InvalidResponseCodeException>().firstOrNull()
    val status = http?.responseCode
    val code = serverCode(http?.responseBody?.let { String(it, 0, minOf(it.size, 2048), Charsets.UTF_8) })
    // Kululu edition: a refusal with a text of its own (connection limit, expired...) is said as such in the archive too
    val key = if (archive && status != null && serverCodeKey(code, status) == null) "err_no_archive" else playbackErrorKey(status, e.errorCode, e.cause, code)
    return t(key) + codeSuffix(status ?: e.errorCode, code)
}

private val factories = java.util.WeakHashMap<ExoPlayer, Renderers>() // main thread only

/**
 * One player setup for live TV, radio, movies and episodes. [rescue]: the live player, whose H.264 decoder [VideoRescue] may move to software.
 * [fix]: a film whose picture froze twice plays with its sound decoded in the app, or on the software video decoder.
 */
fun buildPlayer(ctx: Context, rescue: Boolean = false, fix: FilmStep? = null): ExoPlayer {
    val http = DefaultHttpDataSource.Factory()
        .setUserAgent(USER_AGENT)
        .setAllowCrossProtocolRedirects(true) // panels redirect to load balancers, sometimes http -> https
        .setConnectTimeoutMs(15_000)
        .setReadTimeoutMs(20_000)
    // EXTENSION_RENDERER_MODE_ON: device decoders (and AC3/DTS passthrough) first, bundled FFmpeg when the
    // device has none. This is what makes MP2, AC3, E-AC3 and DTS audio play on sticks that lack those codecs.
    val renderers = Renderers(ctx, rescue, fix)
    renderers
        .setExtensionRendererMode(DefaultRenderersFactory.EXTENSION_RENDERER_MODE_ON)
        .setEnableDecoderFallback(true)
        // The Android emulator's own H.264 decoder ("goldfish") locks up on field-coded 1080i broadcasts, so for H.264 it
        // goes last. Only H.264: for HEVC the emulator decoder is the one that handles 10-bit, the software one fails.
        // Real devices have no such decoders; there this changes nothing.
        .setMediaCodecSelector { mime, secure, tunneling ->
            val decoders = MediaCodecSelector.DEFAULT.getDecoderInfos(mime, secure, tunneling)
            if (mime == MimeTypes.VIDEO_H264) decoders.sortedBy { it.name.contains("goldfish") } else decoders
        }
    return ExoPlayer.Builder(ctx, renderers)
        // Kululu edition: 1.6.5's TS reading on the four freezing sticks only; elsewhere media3's defaults, as up to 2.0.3
        .setMediaSourceFactory(
            DefaultMediaSourceFactory(
                DefaultDataSource.Factory(ctx, http),
                // a film with a compressed subtitle track media3 refuses the whole file for still plays (MkvTracks.kt)
                mkvSubtitleSafe(if (VideoRescue.freezing()) tsLikeApp165() else DefaultExtractorsFactory()),
            ),
        )
        // Playback starts with 2 s buffered instead of the default 1 s. A channel the server has only just started arrives
        // in bursts about 1 s apart; with 1 s in hand the buffer ran dry once in the first half minute (beIN SPORTS 2 HD).
        .setLoadControl(
            DefaultLoadControl.Builder().setBufferDurationsMs(
                DefaultLoadControl.DEFAULT_MIN_BUFFER_MS, DefaultLoadControl.DEFAULT_MAX_BUFFER_MS,
                2_000, DefaultLoadControl.DEFAULT_BUFFER_FOR_PLAYBACK_AFTER_REBUFFER_MS,
            ).build(),
        )
        .setAudioAttributes(AudioAttributes.Builder().setUsage(C.USAGE_MEDIA).setContentType(C.AUDIO_CONTENT_TYPE_MOVIE).build(), true)
        .build().apply {
            factories[this] = renderers
            PlaybackMeasure.attach(this, http) // Kululu edition: playback measurements for the support desk
            // debug builds log which decoder each stream ends up on (adb logcat -s EventLogger)
            if (BuildConfig.DEBUG) addAnalyticsListener(androidx.media3.exoplayer.util.EventLogger())
            trackSelectionParameters = trackSelectionParameters.buildUpon().setPreferredAudioLanguage(I18n.lang).build()
            playWhenReady = true
        }
}

/**
 * Kululu edition: live TS is read as app 1.6.5 reads it (LiveTsExtractorPolicy there). On 6 Dec 2026 the four MediaTek Fire
 * TV models played 1080 lines on their hardware decoder for 7 hours in 1.6.5 without one error, while 2.0.x on media3
 * 1.9.4 with the default flags failed there every few minutes (decoder IllegalStateException, frozen picture).
 * FLAG_DETECT_ACCESS_UNITS also cuts samples at detected picture starts: on the emulator (8 Dec 2026) beIN SPORTS 1 HD
 * got 2 and DAZN 1 HD 3 input buffers per shown picture, clean picture; 1.6.5 feeds the same (same media3, same flags).
 * Recovery-point I-frames count as keyframes, SCTE-35 splice sections are no track, HDMV DTS audio is read, and the
 * timestamp search covers 1500 packets for sparse-PCR streams. Films (mp4, mkv) and HLS do not use the TS extractor.
 * 2.0.4 in the field (8-9 Dec 2026, DAZN Champions League night): the four models had fewer decoder troubles than on
 * 2.0.3 (AFTKM 7.4 to 0.5 an hour, AFTKRT 0.8 to 0.3, AFTMA08C15 0.2 to 0.07), but the older MediaTek sticks AFTMM,
 * AFTSS and AFTSSS went from 0.04-0.07 to 2-6 an hour, 90 sessions ending in the unsupported-format text; on HLS,
 * whose TS reader never sets FLAG_DETECT_ACCESS_UNITS, the same sticks had none (16 hours). Other devices: unchanged.
 * So only the four models read live TS this way (VideoRescue.freezing).
 */
private fun tsLikeApp165() = DefaultExtractorsFactory()
    .setTsExtractorFlags(
        DefaultTsPayloadReaderFactory.FLAG_ALLOW_NON_IDR_KEYFRAMES or
            DefaultTsPayloadReaderFactory.FLAG_DETECT_ACCESS_UNITS or
            DefaultTsPayloadReaderFactory.FLAG_IGNORE_SPLICE_INFO_STREAM or
            DefaultTsPayloadReaderFactory.FLAG_ENABLE_HDMV_DTS_AUDIO_STREAMS,
    )
    .setTsExtractorTimestampSearchBytes(1500 * TsExtractor.TS_PACKET_SIZE)

/**
 * The stock video renderer counts as ready while a sample waits in the queue or a decoded frame is in hand. Amlogic
 * decoders (Mi TV Stick 4K) take 2-3 s of video in at once, which empties the queue, and on interlaced channels hand
 * frames back only about 50 ms ahead of time. Between two frames the renderer then has neither, so the player dropped
 * to BUFFERING, paused sound and clock, and resumed 20 ms later: 25 times a second on beIN SPORTS 2 HD, shown as constant
 * stutter. Here the renderer also counts as ready while the decoder still holds video it has not given back.
 */
private class Renderers(ctx: Context, private val rescue: Boolean, private val fix: FilmStep?) : DefaultRenderersFactory(ctx) {
    /** Video the decoder has taken in and not given back, in media time. Written on the playback thread, read by [DecoderWatchdog]. */
    @Volatile var heldUs = 0L

    // Kululu edition: the bundled FFmpeg decodes the sound and the device gets PCM, as from the old app's second player:
    // no passthrough and no device audio decoder, whose output took no sound on a Sony TV (filmStuckStep). Video is not touched.
    override fun buildAudioRenderers(
        context: Context, extensionRendererMode: Int, mediaCodecSelector: MediaCodecSelector, enableDecoderFallback: Boolean,
        audioSink: androidx.media3.exoplayer.audio.AudioSink, eventHandler: Handler,
        eventListener: androidx.media3.exoplayer.audio.AudioRendererEventListener, out: ArrayList<Renderer>,
    ) = super.buildAudioRenderers(
        context, if (fix == FilmStep.PCM_AUDIO) EXTENSION_RENDERER_MODE_PREFER else extensionRendererMode,
        mediaCodecSelector, enableDecoderFallback, audioSink, eventHandler, eventListener, out,
    )

    override fun buildVideoRenderers(
        context: Context, extensionRendererMode: Int, mediaCodecSelector: MediaCodecSelector, enableDecoderFallback: Boolean,
        eventHandler: Handler, eventListener: VideoRendererEventListener, allowedVideoJoiningTimeMs: Long, out: ArrayList<Renderer>,
    ) {
        super.buildVideoRenderers(context, extensionRendererMode, mediaCodecSelector, enableDecoderFallback, eventHandler, eventListener, allowedVideoJoiningTimeMs, out)
        val i = out.indexOfFirst { it is MediaCodecVideoRenderer }
        if (i >= 0) out[i] = object : MediaCodecVideoRenderer(
            context, codecAdapterFactory, mediaCodecSelector, allowedVideoJoiningTimeMs, enableDecoderFallback, eventHandler, eventListener, 50,
        ) {
            var lastOutUs = C.TIME_UNSET // timestamp of the newest frame the decoder gave back since the last start or seek

            // Kululu edition: software first for the live player's H.264 when VideoRescue asks for it at this picture size
            override fun getDecoderInfos(mediaCodecSelector: MediaCodecSelector, format: Format, requiresSecureDecoder: Boolean): List<MediaCodecInfo> {
                val decoders = super.getDecoderInfos(mediaCodecSelector, format, requiresSecureDecoder)
                val software = fix == FilmStep.SOFTWARE_VIDEO ||
                    rescue && format.sampleMimeType == MimeTypes.VIDEO_H264 && VideoRescue.softwareFor(format.height)
                return if (software) decoders.sortedBy { !it.softwareOnly } else decoders
            }

            override fun onPositionReset(positionUs: Long, joining: Boolean, sampleStreamIsResetToKeyFrame: Boolean) {
                lastOutUs = C.TIME_UNSET
                super.onPositionReset(positionUs, joining, sampleStreamIsResetToKeyFrame)
            }

            override fun onProcessedOutputBuffer(presentationTimeUs: Long) {
                // Frames before the seek target are decoded but never shown: counting them let sound start ahead of the picture
                if (presentationTimeUs >= lastResetPositionUs) lastOutUs = presentationTimeUs
                super.onProcessedOutputBuffer(presentationTimeUs)
            }

            override fun isReady(): Boolean {
                val queuedUs = largestQueuedPresentationTimeUs
                val held = if (lastOutUs != C.TIME_UNSET && queuedUs != C.TIME_UNSET) queuedUs - lastOutUs else 0L
                heldUs = held
                // Half a second of video still inside the decoder is far more than frame reordering can account for
                return super.isReady() || held > 500_000
            }
        }
    }
}

@Composable
fun VideoSurface(player: ExoPlayer, modifier: Modifier) {
    AndroidView(
        factory = {
            PlayerView(it).apply {
                useController = false // controls are drawn in Compose; PlayerView is kept for the surface and subtitle rendering
                keepScreenOn = true
                this.player = player
            }
        },
        modifier = modifier,
        onRelease = { it.player = null },
    )
}

/** Stops playback when the app goes to the background; live streams reconnect on return. */
@Composable
fun PlayerLifecycle(player: ExoPlayer, live: Boolean, onStop: () -> Unit = {}) {
    val owner = LocalLifecycleOwner.current
    DisposableEffect(owner) {
        var stopped = false
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_STOP) { stopped = true; player.pause(); onStop() }
            if (event == Lifecycle.Event.ON_START && stopped && live && player.mediaItemCount > 0) {
                player.seekToDefaultPosition()
                player.prepare()
                player.play()
            }
        }
        owner.lifecycle.addObserver(observer)
        onDispose { owner.lifecycle.removeObserver(observer) }
    }
}

/** Debug builds only: decoder throughput every 5 s (adb logcat -s Kstream). Separates a slow decoder from a slow network. */
@Composable
fun DecoderStats(player: ExoPlayer) {
    if (!BuildConfig.DEBUG) return
    LaunchedEffect(player) {
        var lastIn = 0; var lastShown = 0; var lastDropped = 0
        // Per frame: step in stream timestamps against step in release times. Uneven timestamps mean a bad stream,
        // even timestamps with uneven release mean the playback clock (audio) is not advancing steadily.
        var pts = 0L; var rel = 0L; var maxPts = 0L; var maxRel = 0L; var ptsGaps = 0; var relGaps = 0
        player.setVideoFrameMetadataListener { p, r, _, _ ->
            if (pts != 0L) {
                val dp = (p - pts) / 1000; val dr = (r - rel) / 1_000_000
                if (dp > maxPts) maxPts = dp
                if (dr > maxRel) maxRel = dr
                if (dp > 100) ptsGaps++
                if (dr > 100) relGaps++
            }
            pts = p; rel = r
        }
        while (true) {
            delay(5000)
            android.util.Log.d("Kstream", "frames: timestamp step max $maxPts ms (>100 ms: $ptsGaps), release step max $maxRel ms (>100 ms: $relGaps)")
            maxPts = 0; maxRel = 0; ptsGaps = 0; relGaps = 0
            val c = player.videoDecoderCounters ?: continue
            c.ensureUpdated()
            android.util.Log.d(
                "Kstream",
                "video ${player.videoFormat?.width}x${player.videoFormat?.height}: in ${(c.queuedInputBufferCount - lastIn) / 5f}/s," +
                    " shown ${(c.renderedOutputBufferCount - lastShown) / 5f}/s, dropped ${c.droppedBufferCount - lastDropped}," +
                    " buffered ${player.totalBufferedDuration} ms | totals in ${c.queuedInputBufferCount} shown ${c.renderedOutputBufferCount}" +
                    " skippedIn ${c.skippedInputBufferCount} skippedOut ${c.skippedOutputBufferCount} toKeyframe ${c.droppedToKeyframeCount}" +
                    " pos ${player.currentPosition} state ${player.playbackState} playing ${player.isPlaying} ${scanType(player.videoFormat)}",
            )
            lastIn = c.queuedInputBufferCount; lastShown = c.renderedOutputBufferCount; lastDropped = c.droppedBufferCount
        }
    }
}

/**
 * Calls [onStuck] when the decoder has shown no new frame for 8 s although it holds frames and there is data to play
 * ([decoderStuck]). The caller reopens the stream once, since a fresh decoder often cures it, and says so if that fails too.
 * Without this such a film stays on the loading spinner with no explanation.
 * [onStuck] is told whether the playback clock stood too ([clockStood]): then the sound output is at fault, not the decoder.
 */
@Composable
fun DecoderWatchdog(player: ExoPlayer, onStuck: (clockStood: Boolean) -> Unit) {
    LaunchedEffect(player) {
        var shown = -1; var flat = 0
        var from = 0L; var playing = true // position at the first frozen second, and whether the player said "playing" ever since
        while (true) {
            delay(1000)
            val c = player.videoDecoderCounters?.also { it.ensureUpdated() }
            val stuck = c != null && player.playWhenReady && c.renderedOutputBufferCount == shown && decoderStuck(
                player.isPlaying, player.playbackState == Player.STATE_BUFFERING && player.totalBufferedDuration >= 3_000,
                c.queuedInputBufferCount, c.renderedOutputBufferCount + c.droppedBufferCount + c.skippedOutputBufferCount,
                factories[player]?.heldUs ?: 0,
            )
            shown = c?.renderedOutputBufferCount ?: -1
            flat = if (stuck) flat + 1 else 0
            if (flat == 1) { from = player.currentPosition; playing = true }
            if (!player.isPlaying) playing = false
            if (flat >= 8) {
                flat = 0
                val stood = clockStood(playing, player.currentPosition - from)
                PlaybackMeasure.decoderStuck(player, stood) // Kululu edition
                onStuck(stood)
            }
        }
    }
}

/**
 * Kululu edition: tells the caller when the player's own thread has not answered for 10 s, and when it answers again.
 * A device decoder call that never returns blocks that thread: no channel and no film opens any more, with no error and
 * no end (Fire TV Stick AFTSS, 5 Dec 2026; restarting the app did not help, the decoder hangs in the system).
 * [onChange] gets where the thread stands on the way in, null on the way out. Seconds are counted, not the clock, so a
 * device that slept is not taken for a hung player.
 */
@Composable
fun HungWatch(player: ExoPlayer, onChange: (stack: String?) -> Unit) {
    LaunchedEffect(player) {
        val answers = java.util.concurrent.atomic.AtomicInteger()
        var seen = 0; var missed = 0
        while (true) {
            player.createMessage { _, _ -> answers.incrementAndGet() }.send() // runs on the player's thread
            delay(1000)
            val now = answers.get()
            val was = missed >= 10
            missed = if (now == seen) missed + 1 else 0
            seen = now
            if ((missed >= 10) != was) {
                onChange(if (was) null else player.playbackLooper.thread.stackTrace.take(12).joinToString(" < ") { "${it.className}.${it.methodName}" })
            }
        }
    }
}

/** "progressive" or "interlaced" from the H.264 SPS (frame_mbs_only_flag); empty for other codecs. */
private fun scanType(f: Format?): String {
    val sps = f?.takeIf { it.sampleMimeType == MimeTypes.VIDEO_H264 }?.initializationData?.firstOrNull() ?: return ""
    val start = sps.indexOf(1.toByte()) + 1 // skip the 00 00 01 start code
    return runCatching {
        if (androidx.media3.container.NalUnitUtil.parseSpsNalUnit(sps, start, sps.size).frameMbsOnlyFlag) "progressive" else "interlaced"
    }.getOrDefault("")
}

class TrackOption(val group: Tracks.Group, val index: Int, val label: String, val selected: Boolean)

fun trackOptions(tracks: Tracks, type: Int): List<TrackOption> = tracks.groups.filter { it.type == type }.flatMap { g ->
    (0 until g.length).filter { g.isTrackSupported(it) }.map { TrackOption(g, it, trackLabel(g.getTrackFormat(it)), g.isTrackSelected(it)) }
}

private fun trackLabel(f: Format): String {
    val lang = f.language?.takeIf { it != "und" }?.let { code ->
        Locale.forLanguageTag(code).getDisplayLanguage(Locale.forLanguageTag(I18n.lang)).replaceFirstChar { it.uppercase() }
    }?.takeIf { it.isNotBlank() }
    val codec = when (f.sampleMimeType) {
        MimeTypes.AUDIO_AAC -> "AAC"
        MimeTypes.AUDIO_AC3 -> "AC3"
        MimeTypes.AUDIO_E_AC3, MimeTypes.AUDIO_E_AC3_JOC -> "E-AC3"
        MimeTypes.AUDIO_DTS, MimeTypes.AUDIO_DTS_HD, MimeTypes.AUDIO_DTS_EXPRESS -> "DTS"
        MimeTypes.AUDIO_MPEG_L2 -> "MP2"
        MimeTypes.AUDIO_MPEG -> "MP3"
        MimeTypes.AUDIO_TRUEHD -> "TrueHD"
        MimeTypes.AUDIO_OPUS -> "Opus"
        MimeTypes.AUDIO_VORBIS -> "Vorbis"
        MimeTypes.AUDIO_FLAC -> "FLAC"
        else -> null
    }
    val channels = when (f.channelCount) { 1 -> "1.0"; 2 -> "2.0"; 6 -> "5.1"; 8 -> "7.1"; else -> null }
    // codec and channels before the file's own label: real files carry long labels, and what gets cut off must not be the 5.1
    return listOfNotNull(lang ?: f.label ?: t("unknown"), codec, channels, f.label?.takeIf { lang != null && !it.equals(lang, true) }).joinToString(" · ")
}

@Composable
fun PlayerScreen(req: PlayRequest) {
    val ctx = LocalContext.current
    val nav = LocalNav.current
    val player = remember {
        buildPlayer(ctx, fix = req.fix).apply {
            PlaybackMeasure.begin(this, req) // Kululu edition
            setMediaItem(MediaItem.fromUri(req.url))
            if (req.start > 0) seekTo(req.start)
            prepare()
        }
    }
    var playing by remember { mutableStateOf(true) }           // what the viewer asked for, not whether frames are flowing
    var buffering by remember { mutableStateOf(true) }
    var error by remember { mutableStateOf<String?>(null) }
    var tracks by remember { mutableStateOf(Tracks.EMPTY) }
    var pos by remember { mutableLongStateOf(req.start) }
    var dur by remember { mutableLongStateOf(0L) }
    var controls by remember { mutableStateOf(true) }
    var panel by remember { mutableStateOf(false) }            // audio / subtitle sheet
    var hint by remember { mutableStateOf(false) }
    var pending by remember { mutableStateOf<Long?>(null) }    // seek target while the viewer is still pressing left/right
    var touch by remember { mutableIntStateOf(0) }
    val audio = remember(tracks) { trackOptions(tracks, C.TRACK_TYPE_AUDIO) }
    val subs = remember(tracks) { trackOptions(tracks, C.TRACK_TYPE_TEXT) }
    val hasTracks = audio.size > 1 || subs.isNotEmpty()
    val rootReq = remember { FocusRequester() }
    val seekReq = remember { FocusRequester() }
    val panelReq = remember { FocusRequester() }
    val noReq = remember { FocusRequester() }

    val scope = rememberCoroutineScope()
    val retries = remember { intArrayOf(0) }
    val reopened = remember { longArrayOf(0L) }

    fun save() {
        val d = player.duration
        val p = player.currentPosition
        if (d <= 0) return
        if (p >= d * 0.95) {
            Store.removeResume(req.resume.key)
            if (req.resume.episodeId != 0) Store.setWatched(req.resume.episodeId, true)
        }
        else if (p > 10_000) Store.saveResume(req.resume.copy(pos = p, dur = d, time = System.currentTimeMillis()))
    }

    DisposableEffect(Unit) {
        var hinted = false
        player.addListener(object : Player.Listener {
            override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) { playing = playWhenReady }
            override fun onPlaybackStateChanged(state: Int) {
                buffering = state == Player.STATE_BUFFERING
                if (state == Player.STATE_READY) retries[0] = 0
                if (state == Player.STATE_ENDED) {
                    save()
                    // an episode rolls into the next one; a film, or the last episode, goes back
                    req.next?.let { nav.replace(Screen.Player(it())) } ?: nav.pop()
                }
            }

            override fun onTracksChanged(t: Tracks) {
                tracks = t
                // tell the viewer once, for 5 seconds, that this title has a choice of audio or subtitles
                if (!hinted && (trackOptions(t, C.TRACK_TYPE_AUDIO).size > 1 || trackOptions(t, C.TRACK_TYPE_TEXT).isNotEmpty())) {
                    hinted = true
                    hint = true
                }
            }

            override fun onPlayerError(e: PlaybackException) {
                // A dropped connection resumes where it stopped. Two tries, then the reason is shown.
                // A catch-up programme the server refuses is not in its archive: trying again would only delay saying so.
                val archive = req.resume.type == "arc"
                val refused = archive && e.errorCode == PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS
                // Kululu edition: PlaybackMeasure.fatal hands the text through
                if (!refused && retries[0]++ < 2) scope.launch { delay(1500); player.prepare() } else { error = PlaybackMeasure.fatal(player, playbackErrorText(e, archive)); controls = true }
            }
        })
        // save() also runs before every nav.pop() below: the screen underneath is composed, and reads the resume
        // position, before this onDispose fires
        onDispose { save(); player.release() }
    }
    LaunchedEffect(Unit) {
        while (true) {
            if (pending == null) pos = player.currentPosition
            dur = player.duration.coerceAtLeast(0)
            delay(500)
        }
    }
    LaunchedEffect(Unit) { while (true) { delay(10_000); save() } }
    LaunchedEffect(hint) { if (hint) { delay(5000); hint = false } }
    // Seek once the key presses stop, so holding left/right does not fire a request per repeat
    LaunchedEffect(pending) {
        val target = pending ?: return@LaunchedEffect
        delay(450)
        player.seekTo(target)
        pos = target
        pending = null
    }
    LaunchedEffect(controls, panel, playing, touch, error) {
        if (controls && !panel && playing && error == null) { delay(5000); controls = false }
    }
    LaunchedEffect(controls, panel) { (if (panel) panelReq else if (controls) seekReq else rootReq).safeFocus() }
    // Home pressed mid-film: the position is saved at once, so the home screen's "Continue watching" row has it
    PlayerLifecycle(player, live = false) { save() }
    DecoderStats(player)
    DecoderWatchdog(player) { clockStood ->
        // Reopened once at the same position; a second freeze within a minute opens the film again with what stood changed
        // (filmStuckStep), and only a freeze with that too means this device cannot play it
        // shortcut: the next film starts the device's own way again and pays the two freezes anew; remember the step
        // until the app is closed if the desk shows the same devices coming back
        val now = SystemClock.elapsedRealtime()
        val step = filmStuckStep(if (reopened[0] == 0L) null else now - reopened[0], clockStood, req.fix)
        AppLog.line("Player", "film: no frame for 8 s, clock ${if (clockStood) "stood" else "ran"} -> $step")
        val at = player.currentPosition // before stop(): the new player starts here
        player.stop()
        when (step) {
            FilmStep.REOPEN -> { reopened[0] = now; player.prepare() }
            FilmStep.GIVE_UP -> { error = PlaybackMeasure.fatal(player, t("err_format")); controls = true } // Kululu edition: fatal
            else -> { save(); nav.replace(Screen.Player(PlayRequest(req.url, req.title, req.sub, at, req.resume, req.next, step))) }
        }
    }
    HungWatch(player) { stack -> // Kululu edition: say what helps instead of loading for ever
        if (stack == null) return@HungWatch
        AppLog.line("Player", "film: player thread hung at $stack")
        VideoRescue.report(ctx, VideoRescue.Step.GIVE_UP, hung = true)
        error = PlaybackMeasure.fatal(player, t("err_device_restart")); controls = true
    }
    BackHandler {
        when {
            panel -> panel = false
            controls && playing && error == null -> controls = false
            else -> { save(); nav.pop() }
        }
    }

    fun toggle() { if (player.playWhenReady) player.pause() else player.play() }
    fun seekBy(ms: Long) {
        if (dur <= 0) return
        val target = ((pending ?: player.currentPosition) + ms).coerceIn(0, dur)
        pending = target
        pos = target
        controls = true
    }

    fun onKey(e: KeyEvent): Boolean {
        val code = e.nativeKeyEvent.keyCode
        val ok = code == AKey.KEYCODE_DPAD_CENTER || code == AKey.KEYCODE_ENTER || code == AKey.KEYCODE_NUMPAD_ENTER
        if (e.nativeKeyEvent.action != AKey.ACTION_DOWN) {
            // OK acts on release: if it acted on press, the release would land on the seek bar that just took focus and toggle again
            if (ok && !controls && !panel) { toggle(); controls = true; return true }
            return false
        }
        touch++
        when (code) {
            AKey.KEYCODE_MEDIA_PLAY_PAUSE -> { toggle(); controls = true; return true }
            AKey.KEYCODE_MEDIA_PLAY -> { player.play(); return true }
            AKey.KEYCODE_MEDIA_PAUSE -> { player.pause(); controls = true; return true }
            AKey.KEYCODE_MEDIA_FAST_FORWARD -> { seekBy(30_000); return true }
            AKey.KEYCODE_MEDIA_REWIND -> { seekBy(-30_000); return true }
        }
        if (controls || panel) return false // the focused control handles it
        return when (code) {
            AKey.KEYCODE_DPAD_LEFT -> { seekBy(-10_000); true }
            AKey.KEYCODE_DPAD_RIGHT -> { seekBy(10_000); true }
            AKey.KEYCODE_DPAD_UP -> { controls = true; true }
            AKey.KEYCODE_DPAD_DOWN, AKey.KEYCODE_MENU -> { if (hasTracks) panel = true else controls = true; true }
            else -> ok
        }
    }

    fun select(type: Int, option: TrackOption?) {
        val b = player.trackSelectionParameters.buildUpon()
        if (option == null) b.clearOverridesOfType(type).setTrackTypeDisabled(type, true)
        else b.setTrackTypeDisabled(type, false).setOverrideForType(TrackSelectionOverride(option.group.mediaTrackGroup, option.index))
        player.trackSelectionParameters = b.build()
    }

    // Player chrome keeps left-to-right even in Arabic: a timeline runs left to right
    CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
        Box(Modifier.fillMaxSize().background(Color.Black).onPreviewKeyEvent(::onKey)) {
            VideoSurface(player, Modifier.fillMaxSize())
            // Holds focus while nothing is on screen, so keys still reach onKey. It must be a sibling of the controls,
            // not their parent: Compose turns Back into "focus the parent", which would swallow Back before BackHandler.
            Box(Modifier.fillMaxSize().focusRequester(rootReq).focusable())
            if (error != null) T(error ?: "", 20, Ui.Text, maxLines = 3, align = TextAlign.Center, modifier = Modifier.align(Alignment.Center).padding(60.dp))
            else if (buffering) CircularProgressIndicator(Modifier.align(Alignment.Center), Color.White, strokeWidth = 3.dp)

            AnimatedVisibility(controls, enter = fadeIn(), exit = fadeOut()) {
                Box(
                    Modifier.fillMaxSize().background(
                        Brush.verticalGradient(0f to Color(0xC0000000), 0.3f to Color.Transparent, 0.55f to Color.Transparent, 1f to Color(0xF0000000)),
                    ),
                ) {
                    Column(Modifier.align(Alignment.TopStart).padding(horizontal = 44.dp, vertical = 32.dp)) {
                        T(req.title, 24, weight = FontWeight.Bold)
                        if (req.sub.isNotEmpty()) T(req.sub, 15, Ui.Text2)
                    }
                    Column(Modifier.align(Alignment.BottomCenter).fillMaxWidth().padding(horizontal = 44.dp, vertical = 28.dp)) {
                        SeekBar(pos, dur, Modifier.focusRequester(seekReq), ::toggle, ::seekBy)
                        Spacer(Modifier.height(10.dp))
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                            Pill(if (playing) "" else t("play"), ::toggle, icon = if (playing) Ic.Pause else Ic.Play, primary = true)
                            if (hasTracks) Pill(t("audio_subs"), { panel = true }, icon = Ic.Subtitles)
                            req.next?.let { next -> Pill(t("next_episode"), { save(); nav.replace(Screen.Player(next())) }, icon = Ic.Next) }
                            // Kululu edition: report a playback problem to the support desk; the controls step aside for the dialog
                            Pill(t("sup_problem_vod"), { controls = false; tv.kstream.app.kululu.ProblemReport.open(nav, "${req.title} ${req.sub}", returnTo = rootReq) })
                            Spacer(Modifier.weight(1f))
                            T("${clock(pos)}  /  ${clock(dur)}", 15, Ui.Text2, FontWeight.Medium)
                        }
                    }
                }
            }

            AnimatedVisibility(
                hint && !panel, Modifier.align(Alignment.TopEnd).padding(32.dp),
                enter = fadeIn() + slideInVertically { -it }, exit = fadeOut(),
            ) {
                Row(
                    Modifier.clip(CircleShape).background(Color(0xF010141D)).border(1.dp, Ui.Line, CircleShape).padding(horizontal = 18.dp, vertical = 11.dp),
                    verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Icon(Ic.Subtitles, null, Modifier.size(18.dp), tint = Ui.Amber)
                    T(t("track_hint"), 14, weight = FontWeight.Medium)
                }
            }

            AnimatedVisibility(
                panel, Modifier.align(Alignment.CenterEnd),
                enter = slideInHorizontally { it } + fadeIn(), exit = slideOutHorizontally { it } + fadeOut(),
            ) {
                Column(
                    Modifier.fillMaxHeight().width(340.dp).background(Color(0xFC0D1017)).padding(20.dp).verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    val start = audio.indexOfFirst { it.selected }.coerceAtLeast(0) // cursor opens on the current audio track
                    if (audio.isNotEmpty()) {
                        Heading(t("audio"), Ic.Audio)
                        audio.forEachIndexed { i, o ->
                            TrackRow(o.label, o.selected, Modifier.focusRequester(if (i == start) panelReq else noReq)) { select(C.TRACK_TYPE_AUDIO, o) }
                        }
                        Spacer(Modifier.height(14.dp))
                    }
                    Heading(t("subtitles"), Ic.Subtitles)
                    TrackRow(t("off"), subs.none { it.selected }, Modifier.focusRequester(if (audio.isEmpty()) panelReq else noReq)) { select(C.TRACK_TYPE_TEXT, null) }
                    subs.forEach { o -> TrackRow(o.label, o.selected) { select(C.TRACK_TYPE_TEXT, o) } }
                }
            }
        }
    }
}

@Composable
private fun Heading(text: String, icon: androidx.compose.ui.graphics.vector.ImageVector) {
    Row(Modifier.padding(start = 12.dp, bottom = 6.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Icon(icon, null, Modifier.size(16.dp), tint = Ui.Text3)
        T(text.uppercase(), 12, Ui.Text3, FontWeight.Bold)
    }
}

@Composable
private fun TrackRow(label: String, selected: Boolean, modifier: Modifier = Modifier, onClick: () -> Unit) {
    ListRow(onClick, modifier, selected) { fg, _ ->
        T(label, 15, fg, if (selected) FontWeight.SemiBold else FontWeight.Normal, Modifier.weight(1f))
        if (selected) Icon(Ic.Check, null, Modifier.size(18.dp), tint = fg)
    }
}

/** Timeline. Left/right scrub while it has focus, in steps that grow while the key is held; OK plays or pauses. */
@Composable
private fun SeekBar(pos: Long, dur: Long, modifier: Modifier, onClick: () -> Unit, onSeek: (Long) -> Unit) {
    fun step(e: KeyEvent) = 10_000L * (1 + e.nativeKeyEvent.repeatCount / 6).coerceAtMost(6)
    Focusable(
        onClick,
        modifier.fillMaxWidth().height(26.dp).onKeyEvent { e ->
            when {
                e.down(AKey.KEYCODE_DPAD_LEFT) -> { onSeek(-step(e)); true }
                e.down(AKey.KEYCODE_DPAD_RIGHT) -> { onSeek(step(e)); true }
                else -> false
            }
        },
    ) { focused ->
        Canvas(Modifier.fillMaxSize()) {
            val f = if (dur > 0) (pos.toFloat() / dur).coerceIn(0f, 1f) else 0f
            val h = (if (focused) 6.dp else 4.dp).toPx()
            val y = size.height / 2
            drawRoundRect(Color(0x55FFFFFF), Offset(0f, y - h / 2), Size(size.width, h), CornerRadius(h / 2))
            drawRoundRect(Ui.Brand, Offset(0f, y - h / 2), Size(size.width * f, h), CornerRadius(h / 2))
            if (focused) drawCircle(Color.White, 8.dp.toPx(), Offset(size.width * f, y))
        }
    }
}
