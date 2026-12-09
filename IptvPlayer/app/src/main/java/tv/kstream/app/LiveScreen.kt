package tv.kstream.app

import android.os.SystemClock
import android.view.KeyEvent as AKey
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.Tracks
import androidx.media3.exoplayer.ExoPlaybackException
import androidx.media3.exoplayer.analytics.AnalyticsListener
import androidx.media3.exoplayer.video.MediaCodecVideoDecoderException
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import tv.kstream.app.kululu.AppLog // Kululu edition
import tv.kstream.app.kululu.VideoRescue // Kululu edition
import tv.kstream.app.kululu.playback.PlaybackMeasure // Kululu edition

private val PreviewW = 360.dp
private val PreviewH = 202.dp
private val PadH = 24.dp
private val PadV = 20.dp

@Composable
fun LiveScreen(radio: Boolean, play: Int = 0) = SectionLoader(if (radio) "radio" else "live") { LiveContent(it, radio, play) }

/** [play]: a channel to tune full screen on entry, [LAST_CHANNEL] for the one watched last, 0 for none. */
@Composable
private fun LiveContent(sec: Repo.Section, radio: Boolean, play: Int) {
    val type = if (radio) "radio" else "live"
    val ctx = LocalContext.current
    val nav = LocalNav.current
    val scope = rememberCoroutineScope()
    val back = backKey()
    val fwd = fwdKey()

    val locked = Parental.locked
    val recent = remember { Store.recent(type) } // frozen while the screen is open, or rows would move as channels are tuned
    val favorites = remember(Store.favorites) { Store.favoriteIds(type) }
    // Live TV has no "All" row, radio keeps it. Then the viewer's own order and hidden categories (Settings > Categories).
    // If that leaves nothing, for a panel without categories or a viewer who hid them all, everything is shown.
    val own = remember(sec, Store.catsVersion) {
        val base = if (radio) sec.categories else sec.categories.filter { it.id != ALL }
        arrangeCategories(base, Store.catOrder(type), Store.catHidden(type)).ifEmpty { sec.categories }
    }
    val cats = remember(own, recent) {
        listOf(Category(SEARCH, ""), Category(FAVORITES, "")) + (if (recent.isEmpty()) emptyList() else listOf(Category(RECENT, ""))) + own
    }
    var catId by rememberSaveable { mutableStateOf(own.firstOrNull()?.id ?: ALL) }
    var chanIdx by rememberSaveable { mutableIntStateOf(0) }   // row the cursor is (or was last) on
    var pane by rememberSaveable { mutableIntStateOf(1) }      // 0 categories, 1 channels
    // The playing channel is tracked by id, not row: search and favourites lists change under an index
    var playCat by rememberSaveable { mutableStateOf(ALL) }
    var playId by rememberSaveable { mutableIntStateOf(0) }
    var prevCat by rememberSaveable { mutableStateOf(ALL) }
    var prevId by rememberSaveable { mutableIntStateOf(0) }
    var fullscreen by rememberSaveable { mutableStateOf(false) }
    var overlay by remember { mutableStateOf(false) }           // the channel list is open over the full-screen picture
    var query by rememberSaveable { mutableStateOf("") }
    var typing by remember { mutableStateOf(false) }
    var digits by remember { mutableStateOf("") }
    var bump by remember { mutableIntStateOf(0) }              // raise to show the full-screen banner again

    fun list(cat: String) = sec.list(cat, locked, query, favorites, recent)
    val catIdx = cats.indexOfFirst { it.id == catId }.coerceAtLeast(0)
    val channels = remember(catId, locked, query, favorites) { list(catId) }
    val playing = sec.byId[playId]
    val sealed = locked && catId in sec.adult

    val catState = rememberLazyListState()
    val chanState = rememberLazyListState()
    val catReq = remember { FocusRequester() }
    val chanReq = remember { FocusRequester() }
    val searchReq = remember { FocusRequester() }
    val noReq = remember { FocusRequester() }

    val player = remember { buildPlayer(ctx, rescue = true) }
    var buffering by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf<String?>(null) }
    var hung by remember { mutableStateOf(false) }             // Kululu edition: the player's thread does not answer (HungWatch)
    // Kululu edition: this portal's radio stations carry a picture (a fireplace film), shown like a channel's. Without a
    // surface the decoder watchdog below took the undrawn frames for a frozen decoder and stopped every station after 16 s.
    var hasVideo by remember { mutableStateOf(false) }
    val picture = !radio || hasVideo
    val retries = remember { intArrayOf(0) }
    val reopened = remember { longArrayOf(0L) }
    val gaps = remember { Burst(4, 10_000) }

    /** Reopens the playing channel with a fresh connection and decoder, at most once a minute. False when that is used up. */
    fun reopen(): Boolean {
        val now = SystemClock.elapsedRealtime()
        if (reopened[0] != 0L && now - reopened[0] < 60_000) return false
        reopened[0] = now
        if (BuildConfig.DEBUG) android.util.Log.d("Kstream", "reopening the channel")
        player.stop()
        player.prepare()
        player.play()
        return true
    }

    /** Kululu edition: the picture froze or the video decoder failed, see [VideoRescue]. False when nothing is left to try. */
    fun rescue(why: String, lines: Int = player.videoFormat?.height ?: 0): Boolean {
        val step = VideoRescue.next(SystemClock.elapsedRealtime(), lines = lines)
        AppLog.line("Player", "picture trouble: $why at $lines lines -> $step")
        VideoRescue.report(ctx, step)
        return step != VideoRescue.Step.GIVE_UP
    }

    /**
     * Kululu edition (owner, 9 Dec 2026): picture trouble the rescue cannot end, or a format error, on MPEG-TS moves live
     * TV to HLS for good, as if chosen in the settings, instead of the unsupported-format text. HLS reads its TS without
     * FLAG_DETECT_ACCESS_UNITS, and viewers who switched by hand on 2.0.4 played on. False when already on HLS.
     */
    fun toHls(why: String): Boolean {
        if (radio || playId == 0 || Store.liveFormat != "ts") return false
        Store.liveFormat = "m3u8"
        AppLog.line("Player", "live format -> HLS for good: $why")
        VideoRescue.tuned() // the HLS stream starts on the hardware decoder again
        retries[0] = 0
        reopened[0] = 0L
        failed = null
        PlaybackMeasure.begin(player, radio, playId, sec.byId[playId]?.name)
        player.stop()
        player.setMediaItem(MediaItem.fromUri(Xtream.liveUrl(playId)))
        player.prepare()
        player.play()
        return true
    }

    DisposableEffect(Unit) {
        // A stream that arrives with holes shows up as audio timestamp jumps, several a second. Seen for minutes on one
        // connection of beIN SPORTS 2 HD and gone after tuning again, so the channel is reopened instead of left broken.
        player.addAnalyticsListener(object : AnalyticsListener {
            // Kululu edition: which decoder a channel ends up on, for the reports of a stick nobody can attach to
            override fun onVideoDecoderInitialized(eventTime: AnalyticsListener.EventTime, decoderName: String, initializedTimestampMs: Long, initializationDurationMs: Long) {
                AppLog.line("Player", "video decoder $decoderName")
            }

            override fun onAudioDecoderInitialized(eventTime: AnalyticsListener.EventTime, decoderName: String, initializedTimestampMs: Long, initializationDurationMs: Long) {
                AppLog.line("Player", "audio decoder $decoderName") // Kululu edition: shows whether FFmpeg took the sound
            }

            override fun onAudioSinkError(eventTime: AnalyticsListener.EventTime, audioSinkError: Exception) {
                if (PlaybackMeasure.audioBurst(player, gaps.hit(SystemClock.elapsedRealtime()))) reopen() // Kululu edition: audioBurst hands the answer through
            }
        })
        player.addListener(object : Player.Listener {
            override fun onPlaybackStateChanged(state: Int) {
                buffering = state == Player.STATE_BUFFERING
                if (state == Player.STATE_READY) { retries[0] = 0; failed = null }
                // a plain .ts stream "ends" when the server drops the connection: reconnect
                if (state == Player.STATE_ENDED) player.seekToDefaultPosition()
            }

            override fun onTracksChanged(tracks: Tracks) { hasVideo = tracks.isTypeSelected(C.TRACK_TYPE_VIDEO) }

            override fun onPlayerError(error: PlaybackException) {
                // Kululu edition: what failed, for the reports; no address, only the code and the innermost cause
                AppLog.line("Player", "error ${error.errorCodeName} ${generateSequence<Throwable>(error) { it.cause }.last().javaClass.name}")
                if (hung) return // a hung player times out on every command: the restart text stays
                // Kululu edition: a failed video decoder is picture trouble; the retry below starts the decoder VideoRescue chose
                val decoder = error.cause as? MediaCodecVideoDecoderException
                // the player has dropped its video format by now (2.0.2 logged 0 lines): the failed renderer's format has the height
                val lost = decoder != null && !rescue("decoder error ${error.errorCode} ${decoder.codecInfo?.name} ${decoder.diagnosticInfo} ${decoder.cause?.javaClass?.simpleName}", (error as? ExoPlaybackException)?.rendererFormat?.height ?: 0)
                // Kululu edition: PlaybackMeasure.fatal hands the text through
                if (!lost && retries[0]++ < 3) scope.launch { delay(1500); player.prepare() }
                else if (!(error.errorCode in 3000..4999 && toHls("error ${error.errorCodeName}"))) failed = PlaybackMeasure.fatal(player, playbackErrorText(error))
            }
        })
        onDispose { player.release() }
    }
    LaunchedEffect(playId) {
        if (playId == 0) return@LaunchedEffect
        retries[0] = 0
        reopened[0] = 0L
        VideoRescue.tuned() // Kululu edition
        AppLog.line("Player", "tune $playId") // Kululu edition
        failed = if (hung) t("err_device_restart") else null // Kululu edition: a hung player opens nothing
        if (BuildConfig.DEBUG) android.util.Log.d("Kstream", "play ${sec.byId[playId]?.name}")
        PlaybackMeasure.begin(player, radio, playId, sec.byId[playId]?.name) // Kululu edition
        // stop() releases the video decoder. Without it the decoder is reused for the next channel, and Amlogic
        // decoders (Mi TV Stick 4K) then keep the previous channel's frame duration: a 25 fps channel opened after a
        // 50 fps one gets its frames stamped 20 ms apart with a 0.4 s jump every 20 frames, which shows as stutter.
        player.stop()
        player.setMediaItem(MediaItem.fromUri(Xtream.liveUrl(playId)))
        player.prepare()
        player.play()
    }
    PlayerLifecycle(player, live = true)
    DecoderStats(player)
    // A frozen decoder gets the channel reopened, then the software decoder (VideoRescue); if that freezes too the viewer is told why
    DecoderWatchdog(player) { // Kululu edition: rescue, fatal
        val lines = player.videoFormat?.height ?: 0 // before stop(), which drops the format
        player.stop()
        if (rescue("no frame for 8 s", lines)) { player.prepare(); player.play() }
        else if (!toHls("no frame for 8 s")) failed = PlaybackMeasure.fatal(player, t("err_format"))
    }
    // Kululu edition: a software decoder that cannot keep up shows a few frames a second (1080 lines at 30 and 60 frames on
    // a Fire TV Stick 4K Max: 7 a second, 2.0.1). Ten such seconds hand the channel back to the hardware decoder.
    LaunchedEffect(player) {
        var shown = 0; var dropped = 0
        while (true) {
            delay(10_000)
            val c = player.videoDecoderCounters?.also { it.ensureUpdated() } ?: continue
            val lines = player.videoFormat?.height ?: 0
            val slow = decoderSlow(c.renderedOutputBufferCount - shown, c.droppedBufferCount - dropped)
            shown = c.renderedOutputBufferCount; dropped = c.droppedBufferCount // a new decoder counts from zero: one window lost
            if (slow && VideoRescue.softwareFor(lines)) {
                VideoRescue.slow(lines)
                AppLog.line("Player", "software decoder too slow at $lines lines -> hardware")
                player.stop(); player.prepare(); player.play()
            }
        }
    }
    // Kululu edition: a device decoder call that never returns blocks the player for good. Up to 2.0.1 that was a loading
    // circle on every channel with no end; now the viewer is told what helps.
    // shortcut: no second player on the software decoder is tried, on Android 9 that decoder lives in the same system
    // service; try it if the automatic reports show the hang on newer devices.
    HungWatch(player) { stack ->
        hung = stack != null
        if (stack == null) { AppLog.line("Player", "player thread answers again"); return@HungWatch }
        AppLog.line("Player", "picture trouble: player thread hung at $stack")
        VideoRescue.report(ctx, VideoRescue.Step.GIVE_UP, hung = true)
        failed = PlaybackMeasure.fatal(player, t("err_device_restart"))
    }
    // Kululu edition: no screensaver over a channel that plays, full screen or in the preview. Radio without a picture gets one: its logo stands still
    tv.kstream.app.kululu.Screensaver.Playing(picture && playId != 0 && failed == null)

    fun tune(cat: String, id: Int) {
        if (id != playId) {
            if (playId != 0) { prevCat = playCat; prevId = playId }
            Store.addRecent(type, id)
        }
        playCat = cat
        playId = id
    }

    fun zap(step: Int) {
        val l = list(playCat)
        if (l.isEmpty()) return
        tune(playCat, l[(l.indexOfFirst { it.id == playId } + step).mod(l.size)].id)
        bump++
    }

    // Number keys: digits collect for 1.5 s, then the channel with that number in the current list is tuned
    LaunchedEffect(digits) {
        if (digits.isEmpty()) return@LaunchedEffect
        delay(1500)
        val cat = if (fullscreen) playCat else catId
        val n = digits.toInt()
        digits = ""
        val channel = list(cat).getOrNull(n - 1) ?: return@LaunchedEffect
        tune(cat, channel.id)
        bump++
        if (!fullscreen) {
            chanIdx = n - 1
            pane = 1
            chanState.scrollToItem((n - 4).coerceAtLeast(0))
            chanReq.safeFocus()
        }
    }

    // Opened on a channel (the one watched last, at startup, or one picked in the TV's search): tune it full screen, once
    var opened by rememberSaveable { mutableStateOf(play == 0) }
    LaunchedEffect(Unit) {
        if (opened) return@LaunchedEffect
        opened = true
        val ch = sec.byId[if (play == LAST_CHANNEL) recent.firstOrNull() ?: 0 else play] ?: return@LaunchedEffect
        if (locked && ch.categoryId in sec.adult) return@LaunchedEffect // behind the PIN: the list opens instead
        val cat = if (own.none { it.id == ch.categoryId } && ch.id in recent) RECENT else ch.categoryId
        catId = cat
        chanIdx = list(cat).indexOfFirst { it.id == ch.id }.coerceAtLeast(0)
        tune(cat, ch.id)
        fullscreen = !radio
    }

    // Guide follows the cursor in the channel list, otherwise the channel that is playing
    val epgFor = if (fullscreen || pane == 0) playing else channels.getOrNull(chanIdx) ?: playing
    val epg by produceState<List<Epg>?>(null, epgFor?.id, radio) {
        val id = epgFor?.id
        if (id == null || radio) { value = emptyList(); return@produceState }
        value = Xtream.cachedEpg(id)
        if (value == null) {
            delay(350) // let the cursor settle before asking the server
            value = runCatching { Xtream.shortEpg(id) }.getOrDefault(emptyList())
        }
    }
    val now by produceState(System.currentTimeMillis()) { while (true) { delay(20_000); value = System.currentTimeMillis() } }

    // Entering the screen, and coming back from full screen, the cursor needs a home
    LaunchedEffect(fullscreen) {
        if (fullscreen) return@LaunchedEffect
        if (playId != 0) chanState.scrollToItem((chanIdx - 3).coerceAtLeast(0))
        (if (pane == 1 && channels.isNotEmpty()) chanReq else catReq).safeFocus()
    }

    Box(
        Modifier.fillMaxSize().onPreviewKeyEvent { e ->
            // number keys work anywhere on this screen, except while a search is being typed
            val d = if (typing) null else e.digit()
            if (d != null && e.nativeKeyEvent.action == AKey.ACTION_DOWN && digits.length < 4) digits += d
            d != null
        },
    ) {
        // The category and channel columns. They are the whole screen in list mode, and open over the picture in full screen.
        val lists = @Composable {
            Row(Modifier.fillMaxSize().padding(horizontal = PadH, vertical = PadV)) {
                Categories(
                    if (radio) t("radio") else t("live"), if (radio) Ic.Radio else Ic.Live, cats, catIdx, catState, catReq,
                    locked = if (locked) sec.adult else emptySet(),
                    count = { if (it.id == catId) channels.size else list(it.id).size },
                    onForward = {
                        if (catId == SEARCH) scope.launch { searchReq.safeFocus() }
                        else if (channels.isNotEmpty()) scope.launch { chanReq.safeFocus() }
                    },
                    onFocus = {
                        pane = 0
                        if (catId != it.id) { catId = it.id; chanIdx = 0; scope.launch { chanState.scrollToItem(0) } }
                    },
                    onOk = {
                        when {
                            locked && it.id in sec.adult -> nav.askPin(t("pin_enter"), catReq) { ok -> if (ok) Parental.unlocked = true }
                            it.id == SEARCH -> typing = true
                            channels.isNotEmpty() -> scope.launch { chanReq.safeFocus() }
                        }
                    },
                )
                Spacer(Modifier.width(14.dp))
                // Start-edge key returns to the open category from anywhere in this column
                Column(
                    Modifier.weight(1f).fillMaxHeight().onPreviewKeyEvent { e ->
                        when {
                            typing -> false
                            e.down(back) -> { scope.launch { catReq.safeFocus() }; true }
                            // Forward goes nowhere here, except on a channel with an archive: its row opens the past programmes
                            e.down(fwd) -> pane != 1 || (channels.getOrNull(chanIdx)?.archive ?: 0) == 0
                            else -> false
                        }
                    }.verticalTrap(),
                ) {
                    if (catId == SEARCH) Field(
                        query, { query = it; chanIdx = 0 }, t("search_hint"), Ic.Search, typing, { typing = it },
                        {
                            typing = false
                            scope.launch { (if (channels.isNotEmpty()) chanReq else searchReq).safeFocus() }
                        },
                        Modifier.padding(bottom = 8.dp).focusRequester(searchReq), last = true,
                    )
                    else Row(Modifier.height(52.dp).padding(horizontal = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                        T(catLabel(cats[catIdx]), 17, weight = FontWeight.SemiBold, modifier = Modifier.weight(1f))
                        if (!sealed) T("${channels.size}", 13, Ui.Text3)
                    }
                    if (sealed) LockedPane()
                    else LazyColumn(Modifier.weight(1f), chanState, verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        itemsIndexed(channels) { i, ch ->
                            val isPlaying = playId == ch.id
                            ListRow(
                                {
                                    // first OK tunes the preview, OK on the tuned channel goes full screen;
                                    // in the list opened over the picture, OK tunes and closes the list
                                    if (overlay) { overlay = false; bump++ } else if (isPlaying && picture) fullscreen = true
                                    tune(catId, ch.id)
                                },
                                // Forward on a channel that has an archive opens its past programmes
                                Modifier.focusRequester(if (i == chanIdx) chanReq else noReq).onPreviewKeyEvent { e ->
                                    if (ch.archive > 0 && e.down(fwd)) { nav.push(Screen.Archive(ch)); true } else false
                                },
                                height = 46.dp,
                                onFocus = { pane = 1; chanIdx = i },
                                onLongClick = { Store.toggleFavorite(type, ch.id) },
                            ) { fg, focused ->
                                T("${i + 1}", 12, fg.copy(alpha = 0.55f), modifier = Modifier.width(30.dp))
                                NetImage(
                                    ch.icon, ch.name,
                                    Modifier.size(34.dp).clip(RoundedCornerShape(8.dp)).background(if (focused) Color(0x14000000) else Ui.PanelHi).padding(3.dp),
                                    ContentScale.Fit, 14,
                                )
                                T(ch.name, 15, if (isPlaying && !focused) Ui.Rose else fg, if (isPlaying) FontWeight.SemiBold else FontWeight.Normal, Modifier.weight(1f))
                                if (ch.archive > 0) Icon(Ic.History, null, Modifier.size(15.dp), tint = fg.copy(alpha = 0.7f))
                                if (ch.id in favorites) Icon(Ic.Star, null, Modifier.size(14.dp), tint = if (focused) Ui.Ink else Ui.Amber)
                                if (isPlaying) Equalizer(if (focused) Ui.Ink else Ui.Rose)
                            }
                        }
                    }
                }
                Spacer(Modifier.width(14.dp))
                Column(Modifier.width(PreviewW).fillMaxHeight()) {
                    Spacer(Modifier.height(PreviewH + 12.dp)) // the preview itself is laid over this gap, see below
                    if (!overlay) { if (radio) RadioPanel(playing, hasVideo) else EpgPanel(epgFor, epg, now, playing != null) }
                }
            }
        }
        if (!fullscreen) lists()

        // One video view for both modes: it is resized, never recreated, so going full screen does not restart the stream
        val frame = if (fullscreen) Modifier.fillMaxSize()
        else Modifier.align(Alignment.TopEnd).padding(top = PadV, end = PadH).size(PreviewW, PreviewH)
        VideoSurface(player, frame)
        if (!fullscreen) Box(frame.roundedFrame(), Alignment.Center) {
            when {
                radio && !hasVideo && failed == null -> RadioArt(playing, buffering)
                playing == null -> Column(
                    Modifier.fillMaxSize().background(Ui.Panel), Arrangement.Center, Alignment.CenterHorizontally,
                ) {
                    Icon(Ic.Live, null, Modifier.size(40.dp), tint = Ui.Text3)
                    Spacer(Modifier.height(8.dp))
                    T(t("ok_watch"), 13, Ui.Text3)
                }
                failed != null -> T(failed ?: "", 13, Ui.Text, maxLines = 4, align = TextAlign.Center, modifier = Modifier.background(Color(0xB3000000)).padding(16.dp))
                buffering -> CircularProgressIndicator(Modifier.size(32.dp), Color.White, 3.dp)
            }
        }

        if (fullscreen) {
            val req = remember { FocusRequester() }
            var banner by remember { mutableStateOf(true) }
            LaunchedEffect(bump) { banner = true; delay(5000); banner = false }
            // Opening the list puts the cursor on the playing channel; closing it gives the keys back to zapping
            LaunchedEffect(overlay) {
                if (overlay) { chanState.scrollToItem((chanIdx - 3).coerceAtLeast(0)); chanReq.safeFocus() } else req.safeFocus()
            }
            // Set the cursor before the lists come back, so it lands on the channel zapped to, not the one left from
            BackHandler {
                catId = playCat
                chanIdx = list(playCat).indexOfFirst { it.id == playId }.coerceAtLeast(0)
                pane = 1
                fullscreen = false
            }
            Box(
                Modifier.fillMaxSize().focusRequester(req).onKeyEvent { e ->
                    val code = e.nativeKeyEvent.keyCode
                    val ok = code == AKey.KEYCODE_DPAD_CENTER || code == AKey.KEYCODE_ENTER || code == AKey.KEYCODE_MENU
                    // The list opens when OK is let go. Opened on the press, the release would land on a channel row and act as its OK.
                    if (ok && e.nativeKeyEvent.action == AKey.ACTION_UP) {
                        catId = playCat
                        chanIdx = list(playCat).indexOfFirst { it.id == playId }.coerceAtLeast(0)
                        pane = 1
                        overlay = true
                        return@onKeyEvent true
                    }
                    if (e.nativeKeyEvent.action != AKey.ACTION_DOWN) return@onKeyEvent false
                    when (code) {
                        AKey.KEYCODE_CHANNEL_UP, AKey.KEYCODE_DPAD_UP -> { zap(1); true }
                        AKey.KEYCODE_CHANNEL_DOWN, AKey.KEYCODE_DPAD_DOWN -> { zap(-1); true }
                        // back to the channel watched before this one
                        AKey.KEYCODE_LAST_CHANNEL, AKey.KEYCODE_DPAD_LEFT -> {
                            if (prevId != 0 && sec.byId[prevId] != null) { tune(prevCat, prevId); bump++ }
                            true
                        }
                        AKey.KEYCODE_INFO -> { bump++; true }
                        // Kululu edition: right reports "this channel stutters" to the support desk (the banner says so)
                        AKey.KEYCODE_DPAD_RIGHT -> { playing?.let { tv.kstream.app.kululu.ProblemReport.open(nav, it.name, returnTo = req) }; true }
                        else -> ok
                    }
                }.focusable(),
            ) {
                if (failed != null) T(failed ?: "", 18, Ui.Text, maxLines = 3, align = TextAlign.Center, modifier = Modifier.align(Alignment.Center).padding(60.dp))
                else if (radio && !hasVideo) RadioArt(playing, buffering)
                else if (buffering) CircularProgressIndicator(Modifier.align(Alignment.Center), Color.White, strokeWidth = 3.dp)
                AnimatedVisibility(
                    banner && !overlay, Modifier.align(Alignment.BottomCenter),
                    enter = fadeIn() + slideInVertically { it / 3 }, exit = fadeOut(),
                ) { if (playing != null) Banner(playing, list(playCat).indexOfFirst { it.id == playId } + 1, epg, now, guide = !radio) }
            }
            if (overlay) {
                BackHandler { overlay = false }
                Box(
                    Modifier.fillMaxSize().background(Brush.horizontalGradient(0f to Color(0xF207090F), 0.6f to Color(0xD907090F), 1f to Color(0x0007090F))),
                ) { lists() }
            }
        }

        if (digits.isNotEmpty()) T(
            digits, 44, weight = FontWeight.Bold,
            modifier = Modifier.align(Alignment.TopStart).padding(36.dp).clip(RoundedCornerShape(14.dp)).background(Color(0xE610141D)).padding(horizontal = 22.dp, vertical = 6.dp),
        )
    }
}

private fun current(epg: List<Epg>?, now: Long) = epg?.firstOrNull { now >= it.start && now < it.end }
private fun progress(e: Epg, now: Long) = (now - e.start).toFloat() / (e.end - e.start)

/** Bottom strip shown on every channel change in full screen: logo, number, what is on now and next. */
@Composable
private fun Banner(ch: Stream, number: Int, epg: List<Epg>?, now: Long, guide: Boolean) {
    val cur = current(epg, now)
    val next = epg?.firstOrNull { it.start > now }
    Box(
        Modifier.fillMaxWidth().background(Brush.verticalGradient(listOf(Color.Transparent, Color(0xF0000000))))
            .padding(start = 44.dp, end = 44.dp, top = 70.dp, bottom = 34.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(22.dp)) {
            NetImage(
                ch.icon, ch.name,
                Modifier.size(88.dp).clip(RoundedCornerShape(20.dp)).background(Color(0x40FFFFFF)).padding(10.dp),
                ContentScale.Fit, 34,
            )
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    if (number > 0) T("$number", 16, Ui.Amber, FontWeight.Bold)
                    T(ch.name, 24, weight = FontWeight.Bold)
                }
                if (cur != null) {
                    T(cur.title, 17, weight = FontWeight.Medium)
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        T(timeRange(cur.start, cur.end), 13, Ui.Text2)
                        ProgressBar(progress(cur, now), Modifier.width(260.dp).height(4.dp))
                    }
                } else if (guide) T(t("no_epg"), 15, Ui.Text2)
                if (next != null) T("${t("next")}  ${hm(next.start)}  ${next.title}", 14, Ui.Text2)
            }
            Column(horizontalAlignment = Alignment.End) {
                T(hm(now), 28, weight = FontWeight.Light)
                T(t("ok_list"), 11, Ui.Text3)
                T("▶  ${t("sup_problem_live")}", 11, Ui.Text3) // Kululu edition: the right key opens the problem report
            }
        }
    }
}

@Composable
private fun Panel(content: @Composable ColumnScope.() -> Unit) {
    val shape = RoundedCornerShape(14.dp)
    Column(Modifier.fillMaxSize().clip(shape).background(Ui.Panel).border(1.dp, Ui.Line, shape).padding(14.dp), content = content)
}

@Composable
private fun EpgPanel(ch: Stream?, epg: List<Epg>?, now: Long, tuned: Boolean) = Panel {
    if (ch != null) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            NetImage(ch.icon, ch.name, Modifier.size(30.dp).clip(RoundedCornerShape(8.dp)).background(Ui.PanelHi).padding(3.dp), ContentScale.Fit, 13)
            T(ch.name, 15, weight = FontWeight.SemiBold)
        }
        Spacer(Modifier.height(12.dp))
        val cur = current(epg, now)
        val upcoming = epg.orEmpty().filter { it.start > now }.take(if (ch.archive > 0) 2 else 3) // one line goes to the catch-up hint
        when {
            epg == null -> T("…", 14, Ui.Text3)
            cur == null && upcoming.isEmpty() -> T(t("no_epg"), 13, Ui.Text3)
            else -> {
                if (cur != null) {
                    T(cur.title, 16, weight = FontWeight.SemiBold, maxLines = 2)
                    Spacer(Modifier.height(6.dp))
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        T(timeRange(cur.start, cur.end), 12, Ui.Amber, FontWeight.Medium)
                        ProgressBar(progress(cur, now), Modifier.weight(1f).height(4.dp))
                    }
                    if (cur.desc.isNotBlank()) {
                        Spacer(Modifier.height(6.dp))
                        T(cur.desc, 12, Ui.Text2, maxLines = 3)
                    }
                    Spacer(Modifier.height(12.dp))
                }
                if (upcoming.isNotEmpty()) T(t("next").uppercase(), 10, Ui.Text3, FontWeight.Bold)
                upcoming.forEach {
                    Row(Modifier.padding(top = 5.dp), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        T(hm(it.start), 12, Ui.Text3, FontWeight.Medium)
                        T(it.title, 13, Ui.Text2, modifier = Modifier.weight(1f))
                    }
                }
            }
        }
    }
    Spacer(Modifier.weight(1f))
    if ((ch?.archive ?: 0) > 0) T("▶  ${t("archive")}", 11, Ui.Amber, FontWeight.Medium, Modifier.padding(bottom = 2.dp))
    T("${if (tuned) t("ok_fullscreen") else t("ok_watch")}  ·  ${t("fav_hint")}", 11, Ui.Text3, maxLines = 2)
}

@Composable
private fun RadioPanel(playing: Stream?, picture: Boolean) = Panel {
    if (playing == null) T(t("ok_watch"), 13, Ui.Text3)
    else {
        T(t("now_playing").uppercase(), 10, Ui.Text3, FontWeight.Bold)
        Spacer(Modifier.height(6.dp))
        T(playing.name, 18, weight = FontWeight.SemiBold, maxLines = 2)
    }
    Spacer(Modifier.weight(1f))
    T(if (picture) t("ok_fullscreen") + "  ·  " + t("fav_hint") else t("fav_hint"), 11, Ui.Text3, maxLines = 2)
}

@Composable
private fun RadioArt(playing: Stream?, buffering: Boolean) {
    Column(
        Modifier.fillMaxSize().background(Brush.linearGradient(listOf(Color(0xFF123B3A), Ui.Panel))),
        Arrangement.Center, Alignment.CenterHorizontally,
    ) {
        if (playing == null) Icon(Ic.Radio, null, Modifier.size(48.dp), tint = Ui.Text3)
        else {
            NetImage(playing.icon, playing.name, Modifier.size(96.dp).clip(RoundedCornerShape(20.dp)).background(Color(0x33FFFFFF)).padding(8.dp), ContentScale.Fit, 36)
            Spacer(Modifier.height(14.dp))
            if (buffering) CircularProgressIndicator(Modifier.size(22.dp), Color.White, 2.dp) else Equalizer(Color(0xFF2DD4A7), Modifier.size(22.dp))
        }
    }
}
