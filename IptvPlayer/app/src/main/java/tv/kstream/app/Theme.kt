package tv.kstream.app

import android.view.KeyEvent as AKey
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.focus.FocusDirection
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathFillType
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.zIndex
import coil.compose.AsyncImage
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

object Ui {
    val Bg = Color(0xFF07090F)
    val Panel = Color(0xFF10141D)
    val PanelHi = Color(0xFF1B2130)
    val Line = Color(0x1FFFFFFF)
    val Text = Color(0xFFF3F5F9)
    val Text2 = Color(0xFFA3ABBB)
    val Text3 = Color(0xFF687185)
    val Ink = Color(0xFF0B0D13)
    val Rose = Color(0xFFFF4D6D)
    val Amber = Color(0xFFFF9A3D)
    val Brand get() = Brush.linearGradient(listOf(Rose, Amber))
}

// A TV screen is always 960x540dp, so sizes below are tuned for that canvas.

@Composable
fun AppBackground(content: @Composable BoxScope.() -> Unit) {
    Box(
        Modifier.fillMaxSize().background(Ui.Bg).drawBehind {
            drawRect(Brush.radialGradient(listOf(Color(0x30FF4D6D), Color.Transparent), Offset(size.width * 0.08f, 0f), size.width * 0.55f))
            drawRect(Brush.radialGradient(listOf(Color(0x263B5BFF), Color.Transparent), Offset(size.width, size.height), size.width * 0.6f))
        },
        content = content,
    )
}

@Composable
fun T(
    text: String, size: Int = 14, color: Color = Ui.Text, weight: FontWeight = FontWeight.Normal,
    modifier: Modifier = Modifier, maxLines: Int = 1, align: TextAlign? = null,
) = Text(
    text, modifier, color, size.sp, fontWeight = weight, textAlign = align,
    lineHeight = (size * 1.35f).sp, overflow = TextOverflow.Ellipsis, maxLines = maxLines,
)

/** Base for everything the remote can land on. Put key handlers and focus requesters in [modifier]; they must sit before the focus target. */
@Composable
fun Focusable(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    scale: Float = 1f,
    onFocus: () -> Unit = {},
    onLongClick: (() -> Unit)? = null,
    content: @Composable BoxScope.(focused: Boolean) -> Unit,
) {
    var focused by remember { mutableStateOf(false) }
    var held by remember { mutableStateOf(false) } // a long press has fired and OK is still down
    // Holding OK: the system flags the first repeat as a long press. Its release is swallowed, or it would count as a click.
    val longPress = if (onLongClick == null) Modifier else Modifier.onPreviewKeyEvent { e ->
        val n = e.nativeKeyEvent
        if (n.keyCode != AKey.KEYCODE_DPAD_CENTER && n.keyCode != AKey.KEYCODE_ENTER) return@onPreviewKeyEvent false
        when {
            n.action == AKey.ACTION_DOWN && n.isLongPress -> { held = true; onLongClick(); true }
            n.action == AKey.ACTION_DOWN -> held
            held -> { held = false; true }
            else -> false
        }
    }
    // The grow-on-focus animation is started from the focus callback, and rows that do not grow have none at all.
    // animateFloatAsState launched a coroutine for every item composed: six posters per scroll step on a TV stick.
    val grow = if (scale == 1f) null else remember { Animatable(1f) }
    val scope = if (grow == null) null else rememberCoroutineScope()
    Box(
        modifier
            .zIndex(if (focused) 1f else 0f)
            .onFocusChanged {
                if (it.isFocused != focused) {
                    focused = it.isFocused
                    if (focused) onFocus()
                    if (grow != null) scope?.launch { grow.animateTo(if (focused) scale else 1f, tween(160)) }
                }
            }
            .then(if (grow == null) Modifier else Modifier.graphicsLayer { scaleX = grow.value; scaleY = grow.value })
            .then(longPress)
            .clickable(remember { MutableInteractionSource() }, indication = null, onClick = onClick),
    ) { content(focused) }
}

/** Row used by every list: white when focused, tinted when it is the current selection. */
@Composable
fun ListRow(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    selected: Boolean = false,
    height: Dp = 44.dp,
    onFocus: () -> Unit = {},
    onLongClick: (() -> Unit)? = null,
    content: @Composable RowScope.(fg: Color, focused: Boolean) -> Unit,
) {
    Focusable(onClick, modifier.fillMaxWidth().height(height), onFocus = onFocus, onLongClick = onLongClick) { focused ->
        val bg by animateColorAsState(
            when { focused -> Color.White; selected -> Ui.PanelHi; else -> Color.Transparent }, tween(120), label = "bg",
        )
        Row(
            Modifier.fillMaxSize().clip(RoundedCornerShape(10.dp)).background(bg).padding(horizontal = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) { content(if (focused) Ui.Ink else if (selected) Ui.Text else Ui.Text2, focused) }
    }
}

@Composable
fun Pill(text: String, onClick: () -> Unit, modifier: Modifier = Modifier, icon: ImageVector? = null, primary: Boolean = false) {
    Focusable(onClick, modifier, scale = 1.05f) { focused ->
        Row(
            Modifier.clip(CircleShape)
                .background(when { focused -> SolidColor(Color.White); primary -> Ui.Brand; else -> SolidColor(Ui.PanelHi) })
                .padding(horizontal = 22.dp, vertical = 11.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            val fg = if (focused) Ui.Ink else Ui.Text
            if (icon != null) Icon(icon, null, Modifier.size(18.dp), tint = fg)
            if (text.isNotEmpty()) T(text, 15, fg, FontWeight.SemiBold)
        }
    }
}

@Composable
fun Chip(text: String, color: Color = Ui.Text2, bg: Color = Ui.PanelHi) {
    T(text, 12, color, FontWeight.Medium, Modifier.clip(RoundedCornerShape(6.dp)).background(bg).padding(horizontal = 8.dp, vertical = 3.dp))
}

@Composable
fun ScreenTitle(text: String, icon: ImageVector) {
    Row(Modifier.height(52.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        Box(Modifier.size(30.dp).clip(RoundedCornerShape(9.dp)).background(Ui.Brand), Alignment.Center) {
            Icon(icon, null, Modifier.size(18.dp), tint = Color.White)
        }
        T(text, 20, weight = FontWeight.Bold)
    }
}

/** Remote image. The first letter of [name] stands in when there is no image or it fails; nothing is drawn while it loads. */
@Composable
fun NetImage(url: String, name: String, modifier: Modifier = Modifier, scale: ContentScale = ContentScale.Crop, letter: Int = 16) {
    var failed by remember(url) { mutableStateOf(url.isBlank()) }
    Box(modifier, Alignment.Center) {
        if (failed) T(name.trim().take(1).uppercase(), letter, Ui.Text3, FontWeight.Bold)
        else AsyncImage(url, null, Modifier.fillMaxSize(), contentScale = scale, onError = { failed = true })
    }
}

@Composable
fun ProgressBar(fraction: Float, modifier: Modifier = Modifier) {
    Box(modifier.clip(CircleShape).background(Color(0x33FFFFFF))) {
        Box(Modifier.fillMaxHeight().fillMaxWidth(fraction.coerceIn(0f, 1f)).background(Ui.Brand))
    }
}

@Composable
fun Equalizer(color: Color, modifier: Modifier = Modifier.size(14.dp)) {
    val tr = rememberInfiniteTransition(label = "eq")
    val a by tr.animateFloat(0.3f, 1f, infiniteRepeatable(tween(420), RepeatMode.Reverse), label = "a")
    val b by tr.animateFloat(1f, 0.35f, infiniteRepeatable(tween(560), RepeatMode.Reverse), label = "b")
    val c by tr.animateFloat(0.5f, 0.95f, infiniteRepeatable(tween(340), RepeatMode.Reverse), label = "c")
    Canvas(modifier) {
        val w = size.width / 5
        listOf(a, b, c).forEachIndexed { i, v ->
            val h = size.height * v
            drawRoundRect(color, Offset(i * 2 * w, size.height - h), Size(w, h), CornerRadius(w / 2))
        }
    }
}

@Composable
fun LogoMark(size: Dp) {
    Canvas(Modifier.size(size)) {
        val s = this.size.minDimension
        drawRoundRect(Ui.Brand, cornerRadius = CornerRadius(s * 0.28f))
        drawRoundRect(Color.White, Offset(s * 0.27f, s * 0.24f), Size(s * 0.13f, s * 0.52f), CornerRadius(s * 0.03f))
        drawPath(Path().apply { moveTo(s * 0.47f, s * 0.24f); lineTo(s * 0.77f, s * 0.5f); lineTo(s * 0.47f, s * 0.76f); close() }, Color.White)
    }
}

@Composable
fun Logo(mark: Dp = 34.dp, text: Int = 22) {
    // a brand name does not mirror in Arabic
    CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            LogoMark(mark)
            Spacer(Modifier.width(mark / 3))
            T("Kululu", text, weight = FontWeight.Bold) // Kululu edition
            T(" IPTV", text, Ui.Text2, FontWeight.Light)
        }
    }
}

@Composable
fun Loading() = Box(Modifier.fillMaxSize(), Alignment.Center) { CircularProgressIndicator(color = Ui.Rose, strokeWidth = 3.dp) }

@Composable
fun Message(text: String, action: String? = null, onAction: () -> Unit = {}) {
    val req = remember { FocusRequester() }
    LaunchedEffect(Unit) { if (action != null) req.safeFocus() }
    Column(Modifier.fillMaxSize(), Arrangement.Center, Alignment.CenterHorizontally) {
        T(text, 18, Ui.Text2)
        if (action != null) {
            Spacer(Modifier.height(18.dp))
            Pill(action, onAction, Modifier.focusRequester(req), primary = true)
        }
    }
}

/** Loads a catalogue section once (cached afterwards) and shows loading, error and empty states around [content]. */
@Composable
fun SectionLoader(type: String, content: @Composable (Repo.Section) -> Unit) {
    var attempt by remember { mutableIntStateOf(0) }
    val state by produceState(Repo.cached(type)?.let { Result.success(it) }, attempt) {
        if (value?.isSuccess != true) {
            value = null
            value = runCatching { Repo.section(type) }.onFailure { logFailure("load $type", it) }
        }
    }
    val s = state
    when {
        s == null -> Loading()
        s.isFailure -> Message(errorText(s.exceptionOrNull()), t("retry")) { attempt++ }
        s.getOrThrow().items.isEmpty() -> Message(t("empty"))
        else -> content(s.getOrThrow())
    }
}

/** Rounds the corners of whatever is underneath, including a video surface, by painting the corners in the page colour. */
fun Modifier.roundedFrame(radius: Dp = 14.dp) = drawWithContent {
    drawContent()
    val r = CornerRadius(radius.toPx())
    val box = Rect(Offset.Zero, size)
    drawPath(Path().apply { fillType = PathFillType.EvenOdd; addRect(box); addRoundRect(RoundRect(box, r)) }, Ui.Bg)
    drawRoundRect(Ui.Line, cornerRadius = r, style = Stroke(1.dp.toPx()))
}

/**
 * Keeps up/down inside one column. Without it, pressing down on the last row (or up on the first) lets focus search
 * pick whatever sits lower in the next column, and since the open category follows the cursor, the list would change.
 */
@OptIn(ExperimentalComposeUiApi::class)
fun Modifier.verticalTrap() = focusProperties {
    exit = { if (it == FocusDirection.Up || it == FocusDirection.Down) FocusRequester.Cancel else FocusRequester.Default }
}.focusGroup()

/** A requester on a lazy item is only attached once that item is laid out, so retry for a few frames. */
suspend fun FocusRequester.safeFocus() {
    repeat(12) {
        val r: Any? = runCatching<Any?> { requestFocus() }.getOrNull()
        if (r != null && r != false) return
        withFrameNanos { }
    }
}

/**
 * True when this D-pad press comes less than [ms] after the last one let through, and should be dropped. A held key
 * repeats every 50 ms, faster than a TV stick can lay out a new row of posters (about 30 ms of work plus a late frame,
 * measured on a Mi TV Stick 4K), so the grid stuttered. At this pace each row is prepared before the cursor needs it.
 */
fun tooSoon(e: KeyEvent, last: LongArray, ms: Long = 90): Boolean {
    val n = e.nativeKeyEvent
    if (n.action != AKey.ACTION_DOWN || n.keyCode !in AKey.KEYCODE_DPAD_UP..AKey.KEYCODE_DPAD_RIGHT) return false
    if (n.eventTime - last[0] < ms) return true
    last[0] = n.eventTime
    return false
}

fun KeyEvent.down(code: Int) = nativeKeyEvent.action == AKey.ACTION_DOWN && nativeKeyEvent.keyCode == code

/** D-pad key that moves towards the start edge (left, or right in Arabic). */
@Composable
fun backKey() = if (LocalLayoutDirection.current == LayoutDirection.Rtl) AKey.KEYCODE_DPAD_RIGHT else AKey.KEYCODE_DPAD_LEFT

@Composable
fun fwdKey() = if (LocalLayoutDirection.current == LayoutDirection.Rtl) AKey.KEYCODE_DPAD_LEFT else AKey.KEYCODE_DPAD_RIGHT

private val HM = SimpleDateFormat("HH:mm", Locale.US)
private val DMY = SimpleDateFormat("dd.MM.yyyy", Locale.US)
fun hm(ms: Long): String = HM.format(Date(ms))
fun dmy(ms: Long): String = DMY.format(Date(ms))

/** "09:00 – 09:45", wrapped in a left-to-right isolate so Arabic text around it does not swap the two times. */
fun timeRange(start: Long, end: Long): String = "⁦${hm(start)} – ${hm(end)}⁩"

/** 1:02:03 or 2:03 */
fun clock(ms: Long): String {
    val s = ms / 1000
    return if (s >= 3600) "%d:%02d:%02d".format(s / 3600, s % 3600 / 60, s % 60) else "%d:%02d".format(s / 60, s % 60)
}
