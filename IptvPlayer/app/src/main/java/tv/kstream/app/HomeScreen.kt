package tv.kstream.app

import android.app.Activity
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay

@Composable
fun HomeScreen() {
    val nav = LocalNav.current
    var last by rememberSaveable { mutableIntStateOf(0) } // tile that was opened, so Back returns the cursor to it
    val lastReq = remember { FocusRequester() }
    val noReq = remember { FocusRequester() }
    LaunchedEffect(Unit) { lastReq.safeFocus() }
    fun req(i: Int) = if (i == last) lastReq else noReq
    fun open(i: Int, screen: Screen) { last = i; nav.push(screen) }
    val activity = LocalContext.current as? Activity
    // Back at the top of the app asks first, so one stray press does not close it
    BackHandler {
        nav.dialog = {
            ConfirmDialog(
                t("exit_title"), t("exit"),
                onConfirm = { nav.dialog = null; activity?.finish() },
                onDismiss = { nav.close(lastReq) },
            )
        }
    }
    // Coming back to the home screen re-arms the parental lock
    LaunchedEffect(Unit) { Parental.unlocked = false }
    tv.kstream.app.kululu.UpdatePrompt(lastReq) // Kululu edition: offers a newer version of the app when there is one
    tv.kstream.app.kululu.ResolvedNotice(lastReq) // Kululu edition: tells the viewer once that the support desk has finished a request
    val info by produceState<AccountInfo?>(null) { value = Store.account?.let { runCatching { Xtream.login(it) }.getOrNull() } }
    tv.kstream.app.kululu.SubscriptionNotice(info, lastReq) // Kululu edition: says that the subscription ends within three days, has ended or was closed
    val now by produceState(System.currentTimeMillis()) { while (true) { delay(15_000); value = System.currentTimeMillis() } }

    Column(Modifier.fillMaxSize().padding(horizontal = 48.dp, vertical = 32.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Logo()
            Spacer(Modifier.weight(1f))
            info?.takeIf { it.auth }?.let {
                Chip("${t("expires")}: ${if (it.expiry > 0) dmy(it.expiry * 1000) else t("unlimited")}")
                Spacer(Modifier.width(16.dp))
            }
            T(hm(now), 26, weight = FontWeight.Light)
        }
        Spacer(Modifier.weight(1f))
        Row(Modifier.fillMaxWidth().height(310.dp), horizontalArrangement = Arrangement.spacedBy(18.dp)) {
            Tile(t("live"), t("live_sub"), Ic.Live, Ui.Rose, Ui.Amber, Modifier.weight(1.35f).focusRequester(req(0)), big = true) { open(0, Screen.Live(false)) }
            Tile(t("movies"), t("movies_sub"), Ic.Movie, Color(0xFF9B6BFF), Color(0xFF5B5BF7), Modifier.weight(1f).focusRequester(req(1))) { open(1, Screen.Browse(false)) }
            Tile(t("series"), t("series_sub"), Ic.Series, Color(0xFF29B6F6), Color(0xFF2962FF), Modifier.weight(1f).focusRequester(req(2))) { open(2, Screen.Browse(true)) }
            Column(Modifier.weight(0.95f), verticalArrangement = Arrangement.spacedBy(18.dp)) {
                Tile(t("radio"), t("radio_sub"), Ic.Radio, Color(0xFF2DD4A7), Color(0xFF0E9AA0), Modifier.weight(1f).focusRequester(req(3))) { open(3, Screen.Live(true)) }
                Tile(t("settings"), t("settings_sub"), Ic.Settings, Color(0xFF8792A8), Color(0xFF4A5268), Modifier.weight(1f).focusRequester(req(4))) { open(4, Screen.Settings) }
            }
        }
        Spacer(Modifier.height(16.dp)) // Kululu edition: "İstek & Şikayet" sits under the tiles
        tv.kstream.app.kululu.RequestsTile(Modifier.focusRequester(req(5))) { open(5, Screen.Requests) } // Kululu edition
        Spacer(Modifier.weight(1f))
        Store.account?.let { T("${it.user}  ·  ${it.host.substringAfter("://")}", 13, Ui.Text3) }
    }
}

/** Calm glass card at rest, filled with its own colour when the remote lands on it. */
@Composable
private fun Tile(title: String, sub: String, icon: ImageVector, c1: Color, c2: Color, modifier: Modifier, big: Boolean = false, onClick: () -> Unit) {
    Focusable(onClick, modifier.fillMaxHeight(), scale = 1.05f) { focused ->
        val shape = RoundedCornerShape(22.dp)
        Box(
            Modifier.fillMaxSize().clip(shape)
                .background(if (focused) Brush.linearGradient(listOf(c1, c2)) else SolidColor(Ui.Panel))
                .drawBehind {
                    if (!focused) drawRect(Brush.radialGradient(listOf(c1.copy(alpha = 0.32f), Color.Transparent), Offset(size.width, 0f), size.maxDimension * 0.8f))
                }
                .border(if (focused) 2.dp else 1.dp, if (focused) Color.White else Ui.Line, shape)
                .padding(if (big) 24.dp else 18.dp),
        ) {
            val box = if (big) 64.dp else 44.dp
            Box(
                Modifier.size(box).clip(RoundedCornerShape(box * 0.3f))
                    .background(if (focused) SolidColor(Color(0x38FFFFFF)) else Brush.linearGradient(listOf(c1, c2))),
                Alignment.Center,
            ) { Icon(icon, null, Modifier.size(box * 0.55f), tint = Color.White) }
            Column(Modifier.align(Alignment.BottomStart)) {
                T(title, if (big) 30 else 21, weight = FontWeight.Bold)
                T(sub, 13, if (focused) Color(0xE6FFFFFF) else Ui.Text2, maxLines = 2)
            }
        }
    }
}
