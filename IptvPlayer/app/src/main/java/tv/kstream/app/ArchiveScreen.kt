package tv.kstream.app

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp

/**
 * Catch-up: the programmes a channel's archive on the server still holds, newest first. OK plays one from its start in the
 * film player. Opened from the channel list with the forward key.
 */
@Composable
fun ArchiveScreen(ch: Stream) {
    val nav = LocalNav.current
    val loaded by produceState<Result<List<Epg>>?>(null) { value = runCatching { Xtream.archiveEpg(ch.id, ch.archive) } }
    var idx by rememberSaveable { mutableIntStateOf(0) }
    val req = remember { FocusRequester() }
    val noReq = remember { FocusRequester() }
    val now = remember { System.currentTimeMillis() }
    val items = loaded?.getOrNull().orEmpty()
    LaunchedEffect(items.isNotEmpty()) { if (items.isNotEmpty()) req.safeFocus() }

    fun play(e: Epg) {
        val key = "arc:${ch.id}:${e.start / 1000}"
        // 1 ms, not 0: with no position asked for, a programme still on air opens at its live end instead of its start
        nav.push(Screen.Player(PlayRequest(
            Xtream.archiveUrl(ch.id, e), ch.name, "${dmy(e.start)}  ${hm(e.start)}  ·  ${e.title}", Store.resume(key)?.pos ?: 1,
            Store.Resume(key, "arc", ch.id, ch.name, ch.icon, "m3u8", e.title),
        )))
    }

    Column(Modifier.fillMaxSize().padding(horizontal = 40.dp, vertical = 24.dp)) {
        ScreenTitle("${t("archive")}  ·  ${ch.name}", Ic.History)
        val state = loaded
        when {
            state == null -> Loading()
            state.isFailure -> Message(errorText(state.exceptionOrNull()))
            items.isEmpty() -> Message(t("no_epg"))
            else -> LazyColumn(Modifier.width(720.dp).weight(1f).verticalTrap(), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                itemsIndexed(items) { i, e ->
                    ListRow({ play(e) }, Modifier.focusRequester(if (i == idx) req else noReq), onFocus = { idx = i }) { fg, _ ->
                        T(dmy(e.start).take(5), 12, fg.copy(alpha = 0.55f), modifier = Modifier.width(44.dp))
                        T(timeRange(e.start, e.end), 13, fg.copy(alpha = 0.75f), FontWeight.Medium, Modifier.width(104.dp))
                        T(e.title, 15, fg, modifier = Modifier.weight(1f))
                        if (e.end > now) T(t("now"), 11, fg.copy(alpha = 0.75f), FontWeight.Bold)
                    }
                }
            }
        }
    }
}
