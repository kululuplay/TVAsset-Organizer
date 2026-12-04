package tv.kstream.app.kululu

import android.os.SystemClock
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.Window
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.VectorConverter
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.BiasAlignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.delay
import tv.kstream.app.I18n
import tv.kstream.app.ListRow
import tv.kstream.app.LocalNav
import tv.kstream.app.Screen
import tv.kstream.app.Store
import tv.kstream.app.T
import tv.kstream.app.Ui
import tv.kstream.app.hm
import tv.kstream.app.t
import java.text.DateFormat
import java.util.Date
import java.util.Locale
import kotlin.random.Random

/**
 * After a chosen time without a key press: a black screen with the clock and the date, which change their place every
 * few seconds so that nothing burns into the panel. Any key closes it, and that key press does nothing else.
 *
 * It never starts on the film player (films, episodes, catch-up, playing or paused), over a trailer, or while a live
 * channel plays, full screen or in the preview beside the channel list: the old app's rule. Radio is the exception to
 * that rule: it shows a still picture for hours, so the screensaver does start there, and the station goes on playing.
 *
 * While the setting is on, the app keeps the screen awake as the old app did. Otherwise the device's own screensaver
 * or its sleep timer, which are often set shorter, would come first.
 */
object Screensaver {
    /** Minutes the viewer can choose from in Settings; 0 is off. */
    val CHOICES = listOf(0, 5, 10, 30)

    private const val LOOK_AGAIN = 30_000L // the setting is read again at least this often

    var showing by mutableStateOf(false)
        internal set
    private var lastInput = 0L   // SystemClock.elapsedRealtime() of the last key press or touch
    private var closedBy = -1L   // KeyEvent.getDownTime() of the key press that closed the screensaver
    private var playing = 0      // screens that are playing something right now

    private fun touched() { lastInput = SystemClock.elapsedRealtime() }

    /**
     * MainActivity.onCreate. Puts this in front of the activity as the receiver of its window's input, so every key press,
     * touch and mouse movement counts as input before any screen or dialog sees it, whatever that screen does with it.
     * (An override of dispatchKeyEvent in the activity would do the same, but lint reports that as use of a restricted
     * androidx method.) Everything else goes on to the activity, except the two optional calls the interface has a
     * body for, the keyboard shortcut list and pointer capture: this app uses neither.
     */
    fun watch(window: Window) {
        val activity = window.callback
        window.callback = object : Window.Callback by activity {
            override fun dispatchKeyEvent(event: KeyEvent): Boolean { touched(); return takes(event.downTime) || activity.dispatchKeyEvent(event) }
            override fun dispatchTouchEvent(event: MotionEvent): Boolean { touched(); return activity.dispatchTouchEvent(event) }
            override fun dispatchGenericMotionEvent(event: MotionEvent): Boolean { touched(); return activity.dispatchGenericMotionEvent(event) }
        }
    }

    /**
     * True when the event belongs to the key press that closed the screensaver, and so must not reach the screen
     * underneath. Press, repeats and release of one key press carry the same [downTime], so all of them are taken.
     */
    internal fun takes(downTime: Long): Boolean {
        if (showing) { showing = false; closedBy = downTime }
        return downTime == closedBy
    }

    /** Milliseconds to wait before looking again; 0 when the screensaver is due. [idle]: milliseconds since the last input. */
    internal fun waitFor(minutes: Int, idle: Long): Long =
        if (minutes <= 0) LOOK_AGAIN else (minutes * 60_000L - idle).coerceIn(0, LOOK_AGAIN)

    /** A screen calls this with true while it plays something: the screensaver then stays away. */
    @Composable
    fun Playing(on: Boolean) {
        if (on) DisposableEffect(Unit) { playing++; onDispose { playing-- } }
    }

    /** The row in Settings > Playback. OK steps through off, 5, 10 and 30 minutes. */
    @Composable
    fun Setting() {
        var minutes by remember { mutableIntStateOf(Store.screensaverMin) }
        ListRow({ minutes = CHOICES[(CHOICES.indexOf(minutes) + 1) % CHOICES.size]; Store.screensaverMin = minutes }) { fg, _ ->
            T(t("screensaver"), 15, fg, modifier = Modifier.weight(1f))
            T(if (minutes <= 0) t("saver_off") else t("saver_after_$minutes"), 15, fg, FontWeight.SemiBold)
        }
    }

    /** Drawn by App() over every screen and dialog; it also keeps the idle clock. */
    @Composable
    fun Layer() {
        val nav = LocalNav.current
        val view = LocalView.current
        val owner = LocalLifecycleOwner.current
        LaunchedEffect(owner) {
            // Only while the app is in front. Coming back to it starts a full idle time, and never finds the screensaver up.
            owner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                touched()
                try {
                    while (true) {
                        val minutes = Store.screensaverMin
                        view.keepScreenOn = minutes > 0
                        val wait = if (showing) LOOK_AGAIN else waitFor(minutes, SystemClock.elapsedRealtime() - lastInput)
                        when {
                            wait > 0 -> delay(wait)
                            // Something plays: look again after another full idle time, as the old app did
                            playing > 0 || nav.stack.last().screen is Screen.Player -> touched()
                            else -> showing = true
                        }
                    }
                } finally {
                    showing = false
                }
            }
        }
        if (showing) Face()
    }

    @Composable
    private fun Face() {
        val now by produceState(System.currentTimeMillis()) { while (true) { delay(10_000); value = System.currentTimeMillis() } }
        // Latin digits in every language, like the clock above it and the rest of the app
        val date = remember(now / 60_000, I18n.lang) {
            DateFormat.getDateInstance(DateFormat.FULL, Locale.forLanguageTag("${I18n.lang}-u-nu-latn")).format(Date(now))
        }
        // Where the clock sits: -1..1 across and down. Every 8 seconds it glides to a new place.
        val spot = remember { Animatable(Offset.Zero, Offset.VectorConverter) }
        LaunchedEffect(Unit) {
            while (true) {
                delay(8_000)
                spot.animateTo(Offset(Random.nextFloat() * 2 - 1, Random.nextFloat() * 2 - 1), tween(3_000))
            }
        }
        Box(
            Modifier.fillMaxSize().background(Color.Black)
                // A click, a touch or a mouse movement closes it as well, and goes no further either. Not the "enter" that
                // Compose reports by itself for a pointer already resting where this layer appears.
                .pointerInput(Unit) {
                    awaitPointerEventScope {
                        while (true) {
                            val type = awaitPointerEvent().type
                            if (type == PointerEventType.Press || type == PointerEventType.Move) showing = false
                        }
                    }
                }
                .padding(40.dp),
        ) {
            Column(Modifier.align(BiasAlignment(spot.value.x, spot.value.y)), horizontalAlignment = Alignment.CenterHorizontally) {
                T(hm(now), 64, Ui.Text2, FontWeight.Light)
                T(date, 18, Ui.Text3)
            }
        }
    }
}
