package tv.kstream.app

import android.app.Application
import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.unit.LayoutDirection
import coil.ImageLoader
import coil.ImageLoaderFactory
import coil.disk.DiskCache
import tv.kstream.app.kululu.Screensaver // Kululu edition

sealed interface Screen {
    data object Login : Screen
    data object Home : Screen
    data class Live(val radio: Boolean, val play: Int = 0) : Screen
    data class Browse(val series: Boolean) : Screen
    data class Detail(val item: Stream, val series: Boolean) : Screen
    data class Player(val req: PlayRequest) : Screen
    data object Settings : Screen
    data class Categories(val type: String) : Screen
    data class Archive(val channel: Stream) : Screen
    data object Requests : Screen // Kululu edition: "İstek & Şikayet", requests and complaints to the support desk

    /** A film or series asked for from outside, by the home screen's "Continue watching" row. */
    data class Open(val type: String, val id: Int) : Screen
}

/** [Screen.Live.play]: tune the channel watched last. */
const val LAST_CHANNEL = -1

/** Set by an incoming intent and picked up by [App], which may not be composed yet. */
private var pendingOpen by mutableStateOf<Screen.Open?>(null)

/** Back stack. Each entry keeps its scroll and selection state until it is popped. */
class Nav(start: Screen) {
    class Entry(val id: Int, val screen: Screen)

    private var nextId = 0
    val stack = mutableStateListOf(Entry(nextId++, start))
    var onRemoved: (Int) -> Unit = {}

    /** A dialog drawn over the current screen (PIN pad, confirmations). Set to null to close it. */
    var dialog by mutableStateOf<(@Composable () -> Unit)?>(null)

    fun push(s: Screen) { stack.add(Entry(nextId++, s)) }
    fun pop() { if (stack.size > 1) onRemoved(stack.removeAt(stack.lastIndex).id) }

    /** Swaps the top screen without showing the one underneath, e.g. episode to next episode. */
    fun replace(s: Screen) {
        onRemoved(stack.removeAt(stack.lastIndex).id)
        stack.add(Entry(nextId++, s))
    }
    fun reset(s: Screen) {
        stack.forEach { onRemoved(it.id) }
        stack.clear()
        stack.add(Entry(nextId++, s))
    }
}

val LocalNav = staticCompositionLocalOf<Nav> { error("no nav") }

/**
 * Posters come as full-size originals. Coil's default keeps up to 2 % of the disk; on a Mi TV Stick that reached
 * 58 MB in half an hour and pushed the device under its free-space limit, so the cache is capped here.
 */
class KstreamApp : Application(), ImageLoaderFactory {
    // Here, not in the activity: the TV's search can start the process through SearchProvider alone
    override fun onCreate() {
        super.onCreate()
        tv.kstream.app.kululu.AppLog.start(this) // Kululu edition: the app's log and crash capture, before anything can fail
        Store.init(this)
        I18n.init()
        tv.kstream.app.kululu.playback.PlaybackMeasure.init(this) // Kululu edition: playback measurements for the support desk
        tv.kstream.app.kululu.CrashReporter.uploadPendingIfAny(this) // Kululu edition: a crash of the last run goes to the support desk
    }

    override fun newImageLoader() = ImageLoader.Builder(this)
        .diskCache { DiskCache.Builder().directory(cacheDir.resolve("image_cache")).maxSizeBytes(24L shl 20).build() }
        .build()
}

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        open(intent)
        Screensaver.watch(window) // Kululu edition: it counts the time since the last input, and takes the key press that closes it
        setContent { App() }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        open(intent)
    }

    private fun open(intent: Intent?) {
        val id = intent?.getIntExtra(WatchNext.EXTRA_ID, 0) ?: 0
        if (id != 0) pendingOpen = Screen.Open(intent?.getStringExtra(WatchNext.EXTRA_TYPE) ?: "vod", id)
        // kstream://open/<type>/<id>: a result picked in the TV's search (SearchProvider)
        val link = intent?.data?.takeIf { it.scheme == "kstream" }?.pathSegments.orEmpty()
        if (link.size == 2) link[1].toIntOrNull()?.let { pendingOpen = Screen.Open(link[0], it) }
    }
}

/** Loads the catalogue if needed, then swaps itself for the detail page of the film or series, or for the channel. */
@Composable
private fun OpenScreen(type: String, id: Int) = SectionLoader(type) { sec ->
    val nav = LocalNav.current
    LaunchedEffect(Unit) {
        val item = sec.byId[id]
        when {
            item == null -> nav.pop()
            type == "live" -> nav.replace(Screen.Live(false, id))
            else -> nav.replace(Screen.Detail(item, type == "series"))
        }
    }
}

@Composable
private fun App() {
    val nav = remember {
        Nav(if (Store.account != null) Screen.Home else Screen.Login).also {
            // Settings > Playback: straight to the channel watched last. Back leads to the home screen.
            if (Store.account != null && Store.autoStart && Store.recent("live").isNotEmpty()) it.push(Screen.Live(false, LAST_CHANNEL))
        }
    }
    val holder = rememberSaveableStateHolder()
    nav.onRemoved = { holder.removeState(it) }
    LaunchedEffect(Unit) { I18n.autoDetect() }
    LaunchedEffect(pendingOpen) {
        val target = pendingOpen ?: return@LaunchedEffect
        pendingOpen = null
        if (Store.account != null) { nav.reset(Screen.Home); nav.push(target) }
    }

    val dir = if (I18n.lang == "ar") LayoutDirection.Rtl else LayoutDirection.Ltr
    MaterialTheme(colorScheme = darkColorScheme(primary = Ui.Rose, background = Ui.Bg, surface = Ui.Panel, onSurface = Ui.Text)) {
        CompositionLocalProvider(LocalNav provides nav, LocalLayoutDirection provides dir) {
            AppBackground {
                val entry = nav.stack.last()
                BackHandler(nav.stack.size > 1) { nav.pop() }
                holder.SaveableStateProvider(entry.id) {
                    Box(Modifier.fillMaxSize()) {
                        when (val s = entry.screen) {
                            Screen.Login -> LoginScreen()
                            Screen.Home -> HomeScreen()
                            is Screen.Live -> LiveScreen(s.radio, s.play)
                            is Screen.Browse -> BrowseScreen(s.series)
                            is Screen.Detail -> DetailScreen(s.item, s.series)
                            is Screen.Player -> PlayerScreen(s.req)
                            Screen.Settings -> SettingsScreen()
                            is Screen.Categories -> CategoriesScreen(s.type)
                            is Screen.Archive -> ArchiveScreen(s.channel)
                            Screen.Requests -> tv.kstream.app.kululu.RequestsScreen() // Kululu edition
                            is Screen.Open -> OpenScreen(s.type, s.id)
                        }
                    }
                }
                nav.dialog?.invoke()
                Screensaver.Layer() // Kululu edition
            }
        }
    }
}
