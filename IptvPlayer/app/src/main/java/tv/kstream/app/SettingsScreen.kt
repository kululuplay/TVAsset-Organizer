package tv.kstream.app

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch

@Composable
fun SettingsScreen() {
    val nav = LocalNav.current
    val scope = rememberCoroutineScope()
    val back = backKey()
    var section by rememberSaveable { mutableIntStateOf(0) }
    var langPref by remember { mutableStateOf(Store.langPref) }
    var format by remember { mutableStateOf(Store.liveFormat) }
    var lockAdult by remember { mutableStateOf(Store.lockAdult) }
    var autoStart by remember { mutableStateOf(Store.autoStart) }
    var pinChanged by remember { mutableStateOf(false) }
    var reloaded by remember { mutableStateOf(false) }
    val sectionReq = remember { FocusRequester() }
    val lockReq = remember { FocusRequester() }
    val pinReq = remember { FocusRequester() }
    val noReq = remember { FocusRequester() }
    val info by produceState<AccountInfo?>(null) { value = Store.account?.let { runCatching { Xtream.login(it) }.getOrNull() } }
    LaunchedEffect(Unit) { sectionReq.safeFocus() }

    Row(Modifier.fillMaxSize().padding(horizontal = 40.dp, vertical = 24.dp)) {
        Column(Modifier.width(250.dp).verticalTrap(), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            ScreenTitle(t("settings"), Ic.Settings)
            listOf(t("language") to Ic.Language, t("playback") to Ic.Play, t("parental") to Ic.Lock, t("categories") to Ic.Sort, t("account") to Ic.Person).forEachIndexed { i, (name, icon) ->
                ListRow({}, Modifier.focusRequester(if (i == section) sectionReq else noReq), selected = i == section, onFocus = { section = i }) { fg, _ ->
                    Icon(icon, null, Modifier.size(18.dp), tint = fg)
                    T(name, 15, fg, FontWeight.Medium)
                }
            }
        }
        Spacer(Modifier.width(28.dp))
        // Start-edge key always returns to the section that is open, not to whichever row is level with the cursor
        Column(
            Modifier.weight(1f).fillMaxHeight().padding(top = 52.dp)
                .onPreviewKeyEvent { e -> if (e.down(back)) { scope.launch { sectionReq.safeFocus() }; true } else false }
                .verticalTrap()
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            when (section) {
                0 -> {
                    Option(t("auto_lang"), langPref == "auto") {
                        langPref = "auto"
                        I18n.setPref("auto")
                        scope.launch { I18n.autoDetect() }
                    }
                    I18n.languages.forEach { (code, name) ->
                        Option(name, langPref == code) { langPref = code; I18n.setPref(code) }
                    }
                }
                1 -> {
                    T(t("stream_format"), 13, Ui.Text3, FontWeight.Bold, Modifier.padding(start = 12.dp, bottom = 6.dp))
                    Option("MPEG-TS", format == "ts") { format = "ts"; Store.liveFormat = "ts" }
                    Option("HLS (m3u8)", format == "m3u8") { format = "m3u8"; Store.liveFormat = "m3u8" }
                    Spacer(Modifier.height(12.dp))
                    ListRow({ autoStart = !autoStart; Store.autoStart = autoStart }) { fg, _ ->
                        T(t("autostart"), 15, fg, modifier = Modifier.weight(1f))
                        T(if (autoStart) t("on") else t("off"), 15, fg, FontWeight.SemiBold)
                    }
                    tv.kstream.app.kululu.Screensaver.Setting() // Kululu edition
                }
                2 -> {
                    // Turning the lock off and changing the PIN both ask for the current PIN first
                    ListRow(
                        {
                            if (!lockAdult) { lockAdult = true; Store.lockAdult = true }
                            else nav.askPin(t("pin_enter"), lockReq) { ok -> if (ok) { lockAdult = false; Store.lockAdult = false } }
                        },
                        Modifier.focusRequester(lockReq),
                    ) { fg, _ ->
                        T(t("lock_adult"), 15, fg, modifier = Modifier.weight(1f))
                        T(if (lockAdult) t("on") else t("off"), 15, fg, FontWeight.SemiBold)
                    }
                    ListRow(
                        {
                            nav.askPin(t("pin_current"), pinReq) { ok ->
                                if (ok) nav.dialog = {
                                    PinDialog(t("pin_new"), { Store.pin = it; true }) { saved -> nav.close(pinReq); pinChanged = saved }
                                }
                            }
                        },
                        Modifier.focusRequester(pinReq),
                    ) { fg, _ -> T(t("change_pin"), 15, fg) }
                    if (pinChanged) T(t("pin_changed"), 13, Ui.Amber, modifier = Modifier.padding(start = 12.dp, top = 8.dp))
                }
                3 -> listOf("live" to "live", "vod" to "movies", "series" to "series", "radio" to "radio").forEach { (type, label) ->
                    ListRow({ nav.push(Screen.Categories(type)) }) { fg, _ -> T(t(label), 15, fg) }
                }
                else -> {
                    val acc = Store.account
                    Line(t("username"), acc?.user ?: "")
                    info?.takeIf { it.auth }?.let {
                        Line(t("status"), it.status)
                        Line(t("expires"), if (it.expiry > 0) dmy(it.expiry * 1000) else t("unlimited"))
                        Line(t("connections"), "${it.activeConnections.ifEmpty { "0" }} / ${it.maxConnections.ifEmpty { "-" }}")
                    }
                    Line(t("version"), BuildConfig.VERSION_NAME)
                    tv.kstream.app.kululu.UpdateRow() // Kululu edition: "check for updates" and what it found
                    Spacer(Modifier.height(14.dp))
                    Row(Modifier.padding(start = 12.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        Pill(if (reloaded) t("reloaded") else t("reload"), { Repo.clear(); reloaded = true }, icon = Ic.Replay)
                        Pill(t("sign_out"), { Store.signOut(); nav.reset(Screen.Login) }, icon = Ic.Logout)
                    }
                    tv.kstream.app.kululu.DiagnosticReportButton() // Kululu edition: sends the app's log to the support desk
                }
            }
        }
    }
}

@Composable
private fun Option(text: String, selected: Boolean, onClick: () -> Unit) {
    ListRow(onClick, selected = selected) { fg, _ ->
        T(text, 15, fg, if (selected) FontWeight.SemiBold else FontWeight.Normal, Modifier.weight(1f))
        if (selected) Icon(Ic.Check, null, Modifier.size(18.dp), tint = fg)
    }
}

@Composable
private fun Line(label: String, value: String) {
    Row(Modifier.fillMaxWidth().height(38.dp).padding(horizontal = 12.dp), verticalAlignment = Alignment.CenterVertically) {
        T(label, 14, Ui.Text3, modifier = Modifier.width(170.dp))
        T(value, 15, Ui.Text, FontWeight.Medium)
    }
}
