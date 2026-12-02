package tv.kstream.app.kululu

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.view.KeyEvent as AKey
import android.webkit.ConsoleMessage
import android.webkit.WebChromeClient
import android.webkit.WebView
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.net.toUri
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import tv.kstream.app.I18n
import tv.kstream.app.Ic
import tv.kstream.app.LocalNav
import tv.kstream.app.Pill
import tv.kstream.app.T
import tv.kstream.app.Ui
import tv.kstream.app.close
import tv.kstream.app.safeFocus
import tv.kstream.app.t

private val BARE_ID = Regex("^[A-Za-z0-9_-]{11}$")
private val YOUTUBE_HOST = Regex("(?i)://(?:www\\.|m\\.)?(?:youtube\\.com|youtube-nocookie\\.com|youtu\\.be)/")
private val ID_IN_URL = Regex("(?:v=|/embed/|youtu\\.be/|/v/|/shorts/)([A-Za-z0-9_-]{11})")

/**
 * The video id in what the portal sends as youtube_trailer: a bare id or a YouTube address. null when there is none, or
 * when it is something else. An address must be on a YouTube host: a file link that merely holds "v=..." is not a trailer id.
 */
fun youtubeId(raw: String?): String? {
    val s = raw?.trim().orEmpty()
    if (BARE_ID.matches(s)) return s
    if (!YOUTUBE_HOST.containsMatchIn(s)) return null
    return ID_IN_URL.find(s)?.groupValues?.get(1)
}

/**
 * The "Trailer" action on a film or series page. Draws nothing when the portal gave no YouTube trailer. The trailer
 * opens over the page, which stays as it is underneath; closing it puts the cursor back on this action.
 */
@Composable
fun TrailerPill(trailer: String?, modifier: Modifier = Modifier) {
    val id = remember(trailer) { youtubeId(trailer) } ?: return
    val nav = LocalNav.current
    val req = remember { FocusRequester() }
    Pill(t("trailer"), { nav.dialog = { TrailerPlayer(id) { nav.close(req) } } }, modifier.focusRequester(req), Ic.Movie)
}

/**
 * Plays inside the app, as the old app did: YouTube's embedded player in a WebView, so the YouTube app is not needed.
 * OK pauses and resumes, left and right skip 10 seconds, Back closes; the end of the trailer closes it too.
 * When the device has no WebView, or the player reports an error (a video its owner does not allow to be embedded),
 * the link is handed to the YouTube app or a browser once. With neither on the device, a line of text says so.
 */
@Composable
private fun TrailerPlayer(id: String, onClose: () -> Unit) {
    val ctx = LocalContext.current
    var playing by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf(false) }
    val hold = remember { FocusRequester() }

    fun giveUp() {
        if (failed) return
        if (runCatching { ctx.startActivity(Intent(Intent.ACTION_VIEW, "https://www.youtube.com/watch?v=$id".toUri())) }.isSuccess) onClose()
        else failed = true
    }

    // Creating a WebView throws where the system's WebView is missing or switched off
    val web = remember {
        runCatching {
            trailerView(ctx, id) { event ->
                when (event) {
                    "trailer:playing" -> playing = true
                    "trailer:ended" -> onClose()
                    "trailer:error" -> giveUp()
                }
            }
        }.getOrNull()
    }
    LaunchedEffect(Unit) {
        hold.safeFocus()
        if (web == null) giveUp()
    }
    BackHandler(onBack = onClose)
    Screensaver.Playing(true)
    // Leaving the app ends the trailer: a WebView left alone goes on playing its sound in the background
    LifecycleEventEffect(Lifecycle.Event.ON_STOP) { onClose() }

    Box(
        Modifier.fillMaxSize().background(Color.Black).onPreviewKeyEvent { e ->
            val n = e.nativeKeyEvent
            val act = when (n.keyCode) {
                AKey.KEYCODE_DPAD_CENTER, AKey.KEYCODE_ENTER, AKey.KEYCODE_NUMPAD_ENTER, AKey.KEYCODE_MEDIA_PLAY_PAUSE -> "'toggle'"
                AKey.KEYCODE_MEDIA_PLAY -> "'play'"
                AKey.KEYCODE_MEDIA_PAUSE -> "'pause'"
                AKey.KEYCODE_DPAD_LEFT, AKey.KEYCODE_MEDIA_REWIND -> "-10"
                AKey.KEYCODE_DPAD_RIGHT, AKey.KEYCODE_MEDIA_FAST_FORWARD -> "10"
                AKey.KEYCODE_DPAD_UP, AKey.KEYCODE_DPAD_DOWN -> null // taken, so the cursor cannot wander onto the page underneath
                else -> return@onPreviewKeyEvent false // Back, volume
            }
            if (act != null && !failed && n.action == AKey.ACTION_DOWN && n.repeatCount == 0) web?.evaluateJavascript("act($act)", null)
            true
        },
    ) {
        if (web != null && !failed) AndroidView({ web }, Modifier.fillMaxSize(), onRelease = { it.destroy() })
        // Holds the focus so the keys arrive above; a sibling of the video, as in PlayerScreen
        Box(Modifier.fillMaxSize().focusRequester(hold).focusable())
        if (failed) T(t("trailer_failed"), 18, Ui.Text2, maxLines = 3, align = TextAlign.Center, modifier = Modifier.align(Alignment.Center).padding(60.dp))
        else if (!playing) CircularProgressIndicator(Modifier.align(Alignment.Center), Color.White, strokeWidth = 3.dp)
    }
}

/** [onEvent] gets "trailer:playing", "trailer:ended" or "trailer:error" from the page below (and whatever else the player logs). */
@SuppressLint("SetJavaScriptEnabled") // YouTube's player is a script, and the only page ever loaded is the one written here
private fun trailerView(ctx: Context, id: String, onEvent: (String) -> Unit) = WebView(ctx).apply {
    setBackgroundColor(android.graphics.Color.BLACK)
    isFocusable = false // the remote stays with the app; nothing in the page needs the cursor
    settings.javaScriptEnabled = true
    settings.domStorageEnabled = true
    settings.mediaPlaybackRequiresUserGesture = false // it starts by itself: a remote has nothing to tap with
    webChromeClient = object : WebChromeClient() {
        override fun onConsoleMessage(message: ConsoleMessage): Boolean { onEvent(message.message()); return true }
    }
    // YouTube refuses an embedded player that does not say who embeds it ("error 153"): the page gets the app's id as
    // its address, which the player then sends as referrer.
    val origin = "https://${ctx.packageName}"
    loadDataWithBaseURL(origin, trailerPage(id, origin, I18n.lang), "text/html", "utf-8", null)
}

/** YouTube's IFrame player filling the page. [id] is checked by [youtubeId], so nothing foreign gets into the script. */
private fun trailerPage(id: String, origin: String, lang: String) = """
<!DOCTYPE html><html><head><meta name="viewport" content="width=device-width,initial-scale=1">
<style>html,body{margin:0;height:100%;background:#000;overflow:hidden}</style></head><body>
<div id="p"></div>
<script>
var player, ready = false;
function onYouTubeIframeAPIReady() {
  player = new YT.Player('p', {width: '100%', height: '100%', videoId: '$id',
    playerVars: {autoplay: 1, controls: 0, disablekb: 1, fs: 0, iv_load_policy: 3, playsinline: 1, rel: 0, hl: '$lang', origin: '$origin'},
    events: {
      onReady: function(e) { ready = true; e.target.playVideo(); },
      onStateChange: function(e) { if (e.data === 1) console.log('trailer:playing'); if (e.data === 0) console.log('trailer:ended'); },
      onError: function() { console.log('trailer:error'); }
    }});
}
function act(a) {
  if (!ready) return;
  var on = player.getPlayerState() === 1;
  if (a === 'play' || (a === 'toggle' && !on)) player.playVideo();
  else if (a === 'pause' || a === 'toggle') player.pauseVideo();
  else player.seekTo(Math.max(0, player.getCurrentTime() + a), true);
}
</script>
<script src="https://www.youtube.com/iframe_api" onerror="console.log('trailer:error')"></script>
</body></html>
"""
