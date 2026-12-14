package tv.kstream.app.kululu

import android.content.Context
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.core.content.edit
import java.util.TimeZone
import kotlinx.coroutines.flow.first
import tv.kstream.app.AccountInfo
import tv.kstream.app.LocalNav
import tv.kstream.app.Modal
import tv.kstream.app.Pill
import tv.kstream.app.Screen
import tv.kstream.app.T
import tv.kstream.app.Ui
import tv.kstream.app.close
import tv.kstream.app.dmy
import tv.kstream.app.hm
import tv.kstream.app.safeFocus
import tv.kstream.app.t

/** What the home screen says about the subscription: it ends within [WARN_DAYS] days, has ended, or was closed. */
internal object Subscription {
    const val WARN_DAYS = 3
    private const val DAY = 86_400_000L

    private fun day(ms: Long, zone: TimeZone) = (ms + zone.getOffset(ms)).floorDiv(DAY)

    /** Days from now to the end on the device's calendar: 0 = it ends today. */
    fun daysLeft(expirySec: Long, nowMs: Long, zone: TimeZone = TimeZone.getDefault()): Int =
        (day(expirySec * 1000, zone) - day(nowMs, zone)).toInt()

    /** "soon", "expired", "disabled", or null when there is nothing to say. */
    fun notice(info: AccountInfo, nowMs: Long, zone: TimeZone = TimeZone.getDefault()): String? = when {
        !info.auth -> null
        info.status.equals("Expired", true) -> "expired"
        info.status.equals("Banned", true) || info.status.equals("Disabled", true) -> "disabled"
        // an active line whose end has passed on this device: its clock is ahead, so nothing is said
        info.expiry > 0 && info.expiry * 1000 > nowMs && daysLeft(info.expiry, nowMs, zone) <= WARN_DAYS -> "soon"
        else -> null
    }

    /** The same mark for a whole day: the notice comes once a day, and again when a renewal moved the end. */
    fun mark(kind: String, expirySec: Long, nowMs: Long, zone: TimeZone = TimeZone.getDefault()): String = "$kind:$expirySec:${day(nowMs, zone)}"
}

/**
 * On the home screen: tells the viewer once a day that the subscription ends within three days, has ended or was
 * closed (owner's request, 14 Dec 2026). [info] is the sign-in answer the home screen asks for anyway. [returnTo] gets
 * the cursor back.
 */
@Composable
fun SubscriptionNotice(info: AccountInfo?, returnTo: FocusRequester) {
    val nav = LocalNav.current
    val ctx = LocalContext.current.applicationContext
    LaunchedEffect(info) {
        val now = System.currentTimeMillis()
        val kind = info?.let { Subscription.notice(it, now) } ?: return@LaunchedEffect
        val prefs = ctx.getSharedPreferences("kululu_subscription", Context.MODE_PRIVATE)
        val mark = Subscription.mark(kind, info.expiry, now)
        if (prefs.getString("told", "") == mark) return@LaunchedEffect
        snapshotFlow { nav.dialog }.first { it == null } // not on top of the update offer or the "exit?" question
        if (nav.stack.last().screen != Screen.Home) return@LaunchedEffect // the viewer went on: the next look at home says it
        nav.dialog = { SubscriptionDialog(kind, info.expiry, Subscription.daysLeft(info.expiry, now)) { nav.close(returnTo) } }
        prefs.edit { putString("told", mark) }
        AppLog.line("Subscription", "notice $kind")
    }
}

@Composable
private fun SubscriptionDialog(kind: String, expirySec: Long, days: Int, onClose: () -> Unit) = Modal(onClose) {
    val ok = remember { FocusRequester() }
    LaunchedEffect(Unit) { ok.safeFocus() }
    val title = when (kind) {
        "expired" -> "err_expired"
        "disabled" -> "err_disabled"
        else -> if (days <= 0) "sub_today_title" else "sub_soon_title"
    }
    T(t(title), 20, weight = FontWeight.Bold)
    if (expirySec > 0 && kind != "disabled") {
        Spacer(Modifier.height(10.dp))
        val end = expirySec * 1000
        T("${t("expires")}: ${dmy(end)} ${hm(end)}" + if (kind == "soon" && days > 0) "  ·  ${t("sub_days_left")}: $days" else "", 16)
    }
    Spacer(Modifier.height(10.dp))
    T(t(if (kind == "soon") "sub_renew" else "sub_contact"), 15, Ui.Text2, maxLines = 3, align = TextAlign.Center, modifier = Modifier.width(440.dp))
    Spacer(Modifier.height(22.dp))
    Pill(t("sup_close"), onClose, Modifier.focusRequester(ok), primary = true)
}
