package tv.kstream.app.kululu

import android.content.Context
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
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
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.addPathNodes
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.core.content.edit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import tv.kstream.app.Chip
import tv.kstream.app.Field
import tv.kstream.app.Focusable
import tv.kstream.app.I18n
import tv.kstream.app.ListRow
import tv.kstream.app.LocalNav
import tv.kstream.app.Modal
import tv.kstream.app.Nav
import tv.kstream.app.Pill
import tv.kstream.app.Screen
import tv.kstream.app.ScreenTitle
import tv.kstream.app.Store
import tv.kstream.app.T
import tv.kstream.app.Ui
import tv.kstream.app.close
import tv.kstream.app.safeFocus
import tv.kstream.app.t
import tv.kstream.app.verticalTrap
import java.util.TimeZone

// What the viewer sees of the support desk: "İstek & Şikayet" (requests and complaints, with the state of earlier
// ones), the notice that a request was dealt with, the playback problem report of the players and the diagnostic
// report in Settings. Everything is sent by SupportClient; the sentences are in SupportText.kt.

private val Good = Color(0xFF2DD4A7)
private val Warm1 = Color(0xFFE9A23B)
private val Warm2 = Color(0xFFD9682B)

/** Material "feedback": a speech bubble with an exclamation mark. */
internal val FeedbackIcon: ImageVector by lazy {
    ImageVector.Builder(defaultWidth = 24.dp, defaultHeight = 24.dp, viewportWidth = 24f, viewportHeight = 24f).addPath(
        pathData = addPathNodes("M20,2L4,2c-1.1,0 -1.99,0.9 -1.99,2L2,22l4,-4h14c1.1,0 2,-0.9 2,-2L22,4c0,-1.1 -0.9,-2 -2,-2zM13,14h-2v-2h2v2zM13,10h-2L11,6h2v4z"),
        fill = SolidColor(Color.White),
    ).build()
}

/** What a send came to, in the viewer's language. The support number stays left-to-right inside Arabic text. */
fun supportText(result: SupportResult): String = when (result) {
    is SupportResult.Success -> t("sup_sent").replace("%s", "\u2066${result.code}\u2069")
    is SupportResult.Failure -> (if (result.kind == SupportFailureKind.HTTP) "HTTP ${result.httpStatus ?: "–"}: " else "") + t(result.textKey)
}

private fun kindLabel(type: String): String = if (type in SupportRequests.KINDS) t("sup_kind_$type") else ""

/** The home screen's way into requests and complaints: a low, wide card under the tiles, in their style. */
@Composable
fun RequestsTile(modifier: Modifier, onClick: () -> Unit) {
    Focusable(onClick, modifier.height(58.dp), scale = 1.03f) { focused ->
        val shape = RoundedCornerShape(18.dp)
        Row(
            Modifier.fillMaxHeight().clip(shape)
                .background(if (focused) Brush.linearGradient(listOf(Warm1, Warm2)) else SolidColor(Ui.Panel))
                .border(if (focused) 2.dp else 1.dp, if (focused) Color.White else Ui.Line, shape)
                .padding(horizontal = 14.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Box(
                Modifier.size(34.dp).clip(RoundedCornerShape(10.dp))
                    .background(if (focused) SolidColor(Color(0x38FFFFFF)) else Brush.linearGradient(listOf(Warm1, Warm2))),
                Alignment.Center,
            ) { Icon(FeedbackIcon, null, Modifier.size(19.dp), tint = Color.White) }
            T(t("sup_requests"), 17, weight = FontWeight.Bold)
            T(t("sup_requests_sub"), 13, if (focused) Color(0xE6FFFFFF) else Ui.Text2, modifier = Modifier.weight(1f, fill = false))
        }
    }
}

@Composable
fun RequestsScreen() {
    val nav = LocalNav.current
    val ctx = LocalContext.current.applicationContext
    val scope = rememberCoroutineScope()
    var kind by rememberSaveable { mutableIntStateOf(0) }
    var text by rememberSaveable { mutableStateOf("") }
    var editing by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var result by remember { mutableStateOf<SupportResult?>(null) }
    var missing by remember { mutableStateOf(false) }            // Send was pressed with nothing written
    var reload by remember { mutableIntStateOf(0) }
    val kindReq = remember { FocusRequester() }
    val fieldReq = remember { FocusRequester() }
    val sendReq = remember { FocusRequester() }
    val noReq = remember { FocusRequester() }
    LaunchedEffect(Unit) { kindReq.safeFocus() }

    val mine by produceState<SupportClient.Requests?>(null, reload) {
        value = null
        value = SupportClient.requests(ctx)
    }
    // A request the desk has finished since the last look is announced here too, once
    LaunchedEffect(mine) { (mine as? SupportClient.Requests.Loaded)?.let { announceDone(nav, ctx, it.items, kindReq) } }

    fun submit() {
        if (busy) return
        val message = SupportRequests.normalize(text)
        result = null
        missing = message == null
        if (message == null) { scope.launch { fieldReq.safeFocus() }; return }
        busy = true
        val written = text
        scope.launch {
            val r = SupportClient.sendRequest(ctx, SupportRequests.KINDS[kind], message)
            busy = false
            result = r
            if (r is SupportResult.Success) {
                if (text == written) text = "" // a new text begun while this one was on its way stays
                SupportInbox.opened(ctx)
                reload++
            }
        }
    }

    Row(Modifier.fillMaxSize().padding(horizontal = 40.dp, vertical = 24.dp)) {
        // The TV keyboard covers the lower half of the screen: while typing, the column moves up so the field stays in view
        val lift by animateDpAsState(if (editing) (-140).dp else 0.dp, label = "lift")
        Column(Modifier.width(400.dp).offset { IntOffset(0, lift.roundToPx()) }.verticalTrap()) {
            ScreenTitle(t("sup_requests"), FeedbackIcon)
            T(t("sup_requests_sub"), 13, Ui.Text2, maxLines = 2)
            Spacer(Modifier.height(10.dp))
            SupportRequests.KINDS.chunked(2).forEachIndexed { row, pair ->
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    pair.forEachIndexed { col, type ->
                        val i = row * 2 + col
                        ListRow(
                            { kind = i; result = null }, Modifier.weight(1f).focusRequester(if (i == kind) kindReq else noReq), selected = i == kind,
                        ) { fg, _ -> T(kindLabel(type), 15, fg, if (i == kind) FontWeight.SemiBold else FontWeight.Normal) }
                    }
                }
                Spacer(Modifier.height(2.dp))
            }
            Spacer(Modifier.height(8.dp))
            Field(
                text, { if (it.length <= SupportRequests.MAX_MESSAGE) { text = it; result = null; missing = false } },
                t("sup_text_hint"), FeedbackIcon, editing, { editing = it },
                { editing = false; scope.launch { sendReq.safeFocus() } },
                Modifier.focusRequester(fieldReq), last = true,
            )
            T("${text.length} / ${SupportRequests.MAX_MESSAGE}", 11, Ui.Text3, modifier = Modifier.align(Alignment.End).padding(top = 2.dp, end = 4.dp))
            Spacer(Modifier.height(6.dp))
            Focusable(::submit, Modifier.fillMaxWidth().height(50.dp).focusRequester(sendReq), scale = 1.02f) { focused ->
                Box(
                    Modifier.fillMaxSize().clip(RoundedCornerShape(14.dp)).background(if (focused) SolidColor(Color.White) else Ui.Brand),
                    Alignment.Center,
                ) {
                    val label = when { busy -> "sup_sending"; result is SupportResult.Failure -> "retry"; else -> "sup_send" }
                    T(t(label), 16, if (focused) Ui.Ink else Color.White, FontWeight.Bold)
                }
            }
            Spacer(Modifier.height(8.dp))
            val r = result
            when {
                missing -> T(t("sup_empty"), 14, Ui.Rose, maxLines = 2)
                r != null -> T(supportText(r), 14, if (r is SupportResult.Success) Good else Ui.Rose, maxLines = 4)
            }
        }
        Spacer(Modifier.width(28.dp))
        Column(Modifier.weight(1f).fillMaxHeight().verticalTrap()) {
            Row(Modifier.height(52.dp).padding(horizontal = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                T(t("sup_mine"), 17, weight = FontWeight.SemiBold)
            }
            when (val m = mine) {
                null -> Box(Modifier.fillMaxWidth().padding(top = 40.dp), Alignment.Center) { CircularProgressIndicator(Modifier.size(28.dp), Ui.Rose, 3.dp) }
                is SupportClient.Requests.Failed -> Column(Modifier.padding(horizontal = 12.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    T(t("sup_mine_failed"), 15, Ui.Text2, maxLines = 2)
                    T(supportText(m.reason), 13, Ui.Text3, maxLines = 4)
                    // the cursor moves first: this button goes away with the reload
                    Pill(t("retry"), { runCatching { kindReq.requestFocus() }; reload++ })
                }
                is SupportClient.Requests.Loaded ->
                    if (m.items.isEmpty()) T(t("sup_mine_empty"), 15, Ui.Text2, maxLines = 2, modifier = Modifier.padding(horizontal = 12.dp))
                    else LazyColumn(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        // Rows take the cursor only so the list can be scrolled with the remote; OK does nothing
                        items(m.items, key = { it.id }) { r ->
                            ListRow({}, height = 66.dp) { fg, focused ->
                                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                    val head = listOfNotNull(kindLabel(r.type).ifEmpty { null }, SupportRequests.date(r.createdAt), r.code.ifEmpty { null }?.let { "\u2066$it\u2069" })
                                    T(head.joinToString("  ·  "), 11, fg.copy(alpha = 0.7f))
                                    T(r.message, 14, fg, maxLines = 2)
                                }
                                val color = when (r.status) { "done" -> Good; "reviewing" -> Ui.Amber; else -> Ui.Text2 }
                                Chip(t("sup_state_${r.status}"), if (focused) Ui.Ink else color, if (focused) Color(0x14000000) else Ui.PanelHi)
                            }
                        }
                    }
            }
        }
    }
}

/**
 * What the viewer has been told about their requests, kept in its own small preferences file: which finished requests
 * were announced, whether any request is still open, and when the desk was last asked.
 */
internal object SupportInbox {
    private fun prefs(ctx: Context) = ctx.getSharedPreferences("kululu_support", Context.MODE_PRIVATE)
    private fun ids(ctx: Context, key: String): List<Long> = prefs(ctx).getString(key, "")!!.split(',').mapNotNull { it.toLongOrNull() }

    fun due(ctx: Context): Boolean = prefs(ctx).let { p ->
        SupportRequests.checkDue(SupportClient.registered(ctx), p.getBoolean("asked", false), p.getBoolean("open", false), p.getLong("last_check", 0L), System.currentTimeMillis())
    }

    /** Takes a fresh list from the desk and returns the finished requests the viewer has not been told about, newest first. */
    fun update(ctx: Context, items: List<SupportRequest>): List<SupportRequest> {
        val done = SupportRequests.newlyDone(items, ids(ctx, "told").toSet())
        prefs(ctx).edit {
            putBoolean("asked", true)
            putLong("last_check", System.currentTimeMillis())
            putBoolean("open", done.isNotEmpty() || items.any { it.status != "done" })
        }
        return done
    }

    /** The notice for [done] is on screen: it is never shown again, and the desk is told so (later again, if that fails). */
    suspend fun told(ctx: Context, done: List<SupportRequest>, stillOpen: Boolean) {
        val new = done.map { it.id }
        val told = (new + ids(ctx, "told")).distinct().take(100)
        val waiting = (new + ids(ctx, "unacked")).distinct().take(20)
        prefs(ctx).edit {
            putString("told", told.joinToString(","))
            putString("unacked", waiting.joinToString(","))
            putBoolean("open", stillOpen)
        }
        flush(ctx)
    }

    suspend fun flush(ctx: Context) {
        val waiting = ids(ctx, "unacked")
        if (waiting.isNotEmpty() && SupportClient.acknowledge(ctx, waiting)) prefs(ctx).edit { remove("unacked") }
    }

    /** A request was just sent: from now on the home screen asks the desk about it. */
    fun opened(ctx: Context) = prefs(ctx).edit { putBoolean("open", true) }
}

/** Shows the "your request is done" notice if [items] holds one the viewer has not seen. One notice, for the newest. */
internal suspend fun announceDone(nav: Nav, ctx: Context, items: List<SupportRequest>, returnTo: FocusRequester) {
    val done = SupportInbox.update(ctx, items)
    if (done.isEmpty() || nav.dialog != null) { SupportInbox.flush(ctx); return }
    nav.dialog = { DoneDialog(done.first()) { nav.close(returnTo) } }
    SupportInbox.told(ctx, done, items.any { it.status != "done" })
}

/**
 * On the home screen: asks the desk now and then whether a request that is still open was dealt with, and tells the
 * viewer once. Nothing is asked for an installation without open requests. [returnTo] gets the cursor back.
 */
@Composable
fun ResolvedNotice(returnTo: FocusRequester) {
    val nav = LocalNav.current
    val ctx = LocalContext.current.applicationContext
    LaunchedEffect(Unit) {
        if (!SupportInbox.due(ctx)) return@LaunchedEffect
        val loaded = SupportClient.requests(ctx) as? SupportClient.Requests.Loaded ?: return@LaunchedEffect
        // The answer can arrive in the very moment the viewer opens something: the notice then waits for the next look
        if (nav.stack.last().screen == Screen.Home) announceDone(nav, ctx, loaded.items, returnTo)
    }
}

@Composable
private fun DoneDialog(request: SupportRequest, onClose: () -> Unit) = Modal(onClose) {
    val ok = remember { FocusRequester() }
    LaunchedEffect(Unit) { ok.safeFocus() }
    val what = if (request.type == "complaint") "complaint" else "added"
    T(t("sup_done_${what}_title"), 20, weight = FontWeight.Bold)
    Spacer(Modifier.height(10.dp))
    T(t("sup_done_${what}_body"), 15, Ui.Text2, maxLines = 3, align = TextAlign.Center, modifier = Modifier.width(440.dp))
    Spacer(Modifier.height(16.dp))
    T(t("sup_done_label"), 12, Ui.Text3, FontWeight.Bold)
    T(request.message, 15, maxLines = 3, align = TextAlign.Center, modifier = Modifier.width(440.dp))
    Spacer(Modifier.height(22.dp))
    Pill(t("sup_close"), onClose, Modifier.focusRequester(ok), primary = true)
}

/**
 * Asks, sends, and shows the support number or why it did not work, with Retry. The cursor starts on Cancel, so a
 * stray OK sends nothing. If the screen underneath takes the cursor (a player hiding its controls), it is taken back.
 */
@Composable
private fun ReportDialog(title: String, label: String?, question: String, returnTo: FocusRequester?, send: suspend (Context) -> SupportResult) {
    val nav = LocalNav.current
    val ctx = LocalContext.current.applicationContext
    val scope = rememberCoroutineScope() // leaves with the dialog: closing it cancels the upload
    var busy by remember { mutableStateOf(false) }
    var result by remember { mutableStateOf<SupportResult?>(null) }
    var inside by remember { mutableStateOf(false) }
    var closing by remember { mutableStateOf(false) }           // sent and the cursor is on Close: Cancel can go
    val cancelReq = remember { FocusRequester() }
    val mainReq = remember { FocusRequester() }
    val sent = result is SupportResult.Success
    fun close() { if (returnTo != null) nav.close(returnTo) else nav.dialog = null }
    fun go() {
        if (busy) return
        busy = true
        result = null
        scope.launch {
            result = try {
                send(ctx)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                SupportResult.Failure(SupportFailureKind.UNKNOWN)
            }
            busy = false
        }
    }
    LaunchedEffect(inside) { if (!inside) (if (sent) mainReq else cancelReq).safeFocus() }
    // An answer puts the cursor on Retry or Close, and only then does Cancel leave: a button that disappears under the
    // cursor drops the cursor onto the screen underneath, where a list whose selection follows the cursor would jump.
    LaunchedEffect(result) { if (result != null) { mainReq.safeFocus(); closing = sent } }

    Modal(::close) {
        Column(Modifier.width(470.dp).onFocusChanged { inside = it.hasFocus }.focusGroup(), horizontalAlignment = Alignment.CenterHorizontally) {
            T(title, 20, weight = FontWeight.Bold)
            Spacer(Modifier.height(12.dp))
            if (label != null) {
                T(label, 16, weight = FontWeight.SemiBold, maxLines = 2, align = TextAlign.Center)
                Spacer(Modifier.height(6.dp))
            }
            val r = result
            when {
                busy -> T(t("sup_sending"), 15, Ui.Text2, maxLines = 2, align = TextAlign.Center)
                r != null -> T(supportText(r), 15, if (sent) Good else Ui.Rose, maxLines = 5, align = TextAlign.Center)
                else -> T(question, 15, Ui.Text2, maxLines = 6, align = TextAlign.Center)
            }
            Spacer(Modifier.height(22.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                if (!closing) Pill(t("cancel"), ::close, Modifier.focusRequester(cancelReq))
                // One button for Send, Retry and Close, for the same reason: it never leaves, so the cursor can stay on it
                Pill(
                    t(when { sent -> "sup_close"; r != null -> "retry"; else -> "sup_send" }), { if (sent) close() else go() },
                    Modifier.focusRequester(mainReq), primary = true,
                )
            }
        }
    }
}

/** The players' "this is not playing well" report. */
object ProblemReport {
    /**
     * Opens the report over a player: the viewer confirms, it is sent, and the support number is shown. [label] is the
     * title of what is playing (addresses and account names are cut out of it). The ids link the report to the playback
     * measurements at the desk once those exist: [sessionId] and [incidentId] are UUIDs, [contentKey] is 64 hex digits;
     * anything else is dropped. [returnTo] gets the cursor when the dialog closes.
     */
    fun open(
        nav: Nav, label: String, sessionId: String? = null, contentKey: String? = null, incidentId: String? = null,
        returnTo: FocusRequester? = null,
    ) {
        if (nav.dialog != null) return
        val safeLabel = SupportPayloadPolicy.playbackLabel(label, SupportClient.knownSecrets())
        val links = mapOf("engine" to "media3", "playback_session_id" to sessionId, "content_key" to contentKey, "playback_incident_id" to incidentId)
        nav.dialog = {
            val issue = t("sup_problem_issue")
            ReportDialog(t("sup_problem_title"), safeLabel, issue, returnTo) { ctx -> SupportClient.uploadPlaybackProblem(ctx, issue, safeLabel, links) }
        }
    }
}

/** Settings > Account: sends a diagnostic report with the app's log, after asking. */
@Composable
fun DiagnosticReportButton() {
    val nav = LocalNav.current
    val req = remember { FocusRequester() }
    Pill(
        t("sup_diag"),
        {
            // The log is read once per dialog, so Retry sends the same report and the desk files it once
            var log: String? = null
            nav.dialog = {
                val message = t("sup_diag_message")
                ReportDialog(t("sup_diag"), null, t("sup_diag_ask"), req) { ctx ->
                    val snapshot = log ?: withContext(Dispatchers.IO) { diagnosticLog() }.also { log = it }
                    SupportClient.uploadDiagnostic(ctx, message, snapshot, mapOf("engine" to "media3", "transport" to Store.liveFormat))
                }
            }
        },
        Modifier.padding(start = 12.dp, top = 12.dp).focusRequester(req), icon = FeedbackIcon,
    )
}

private fun diagnosticLog(): String = buildString {
    appendLine("deviceEpochMs=${System.currentTimeMillis()} timezone=${TimeZone.getDefault().id} language=${I18n.lang} liveFormat=${Store.liveFormat}")
    appendLine("=== App log ===")
    append(AppLog.recentText().ifBlank { "[App log is empty]" })
}
