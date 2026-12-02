package tv.kstream.app

import android.view.KeyEvent as AKey
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Icon
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusDirection
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

fun catLabel(c: Category): String = when (c.id) {
    ALL -> t("all")
    SEARCH -> t("search")
    FAVORITES -> t("favorites")
    RECENT -> t("recent")
    CONTINUE -> t("continue_watching")
    else -> c.name
}

/** 0..9 for the number keys of a remote or keyboard, else null. */
fun KeyEvent.digit(): Int? = when (val code = nativeKeyEvent.keyCode) {
    in AKey.KEYCODE_0..AKey.KEYCODE_9 -> code - AKey.KEYCODE_0
    in AKey.KEYCODE_NUMPAD_0..AKey.KEYCODE_NUMPAD_9 -> code - AKey.KEYCODE_NUMPAD_0
    else -> null
}

/** Left column of Live TV, Radio, Movies and Series: the app's own rows (search, favourites...) above the panel's categories. */
@Composable
fun Categories(
    title: String, icon: ImageVector, cats: List<Category>, selected: Int, state: LazyListState, requester: FocusRequester,
    locked: Set<String>, count: (Category) -> Int, onForward: () -> Unit, onFocus: (Category) -> Unit, onOk: (Category) -> Unit,
) {
    val fwd = fwdKey()
    val noReq = remember { FocusRequester() }
    Column(Modifier.width(200.dp).fillMaxHeight()) {
        ScreenTitle(title, icon)
        LazyColumn(
            Modifier.weight(1f).onPreviewKeyEvent { e -> if (e.down(fwd)) { onForward(); true } else false }.verticalTrap(),
            state, verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            itemsIndexed(cats) { i, c ->
                ListRow(
                    { onOk(c) }, Modifier.focusRequester(if (i == selected) requester else noReq),
                    selected = i == selected, height = 40.dp, onFocus = { onFocus(c) },
                ) { fg, _ ->
                    val mark = when (c.id) { SEARCH -> Ic.Search; FAVORITES -> Ic.Star; RECENT, CONTINUE -> Ic.History; else -> null }
                        ?: tv.kstream.app.kululu.Recommend.Icon.takeIf { c.id == tv.kstream.app.kululu.RECOMMENDED } // Kululu edition
                    if (mark != null) Icon(mark, null, Modifier.size(15.dp), tint = fg)
                    T(catLabel(c), 14, fg, if (i == selected) FontWeight.SemiBold else FontWeight.Normal, Modifier.weight(1f))
                    if (c.id in locked) Icon(Ic.Lock, null, Modifier.size(13.dp), tint = fg.copy(alpha = 0.6f))
                    else if (c.id != SEARCH) T("${count(c)}", 11, fg.copy(alpha = 0.6f))
                }
            }
        }
    }
}

/** Shown instead of the list while a category is behind the parental PIN. */
@Composable
fun LockedPane() = Column(Modifier.fillMaxSize(), Arrangement.Center, Alignment.CenterHorizontally) {
    Icon(Ic.Lock, null, Modifier.size(44.dp), tint = Ui.Text3)
    Spacer(Modifier.height(12.dp))
    T(t("locked"), 18, Ui.Text2, FontWeight.SemiBold)
    T(t("locked_hint"), 13, Ui.Text3)
}

/**
 * TV text field: the remote lands on the frame, OK opens the keyboard. The inner field is only
 * focusable while editing, otherwise moving across the screen would pop the keyboard on every field.
 */
@Composable
fun Field(
    value: String, onChange: (String) -> Unit, label: String, icon: ImageVector,
    editing: Boolean, onEditing: (Boolean) -> Unit, onIme: () -> Unit,
    modifier: Modifier = Modifier, password: Boolean = false, last: Boolean = false, keyboard: KeyboardType = KeyboardType.Text,
) {
    val inner = remember { FocusRequester() }
    val keyboardController = LocalSoftwareKeyboardController.current
    LaunchedEffect(editing) {
        if (editing) { inner.safeFocus(); keyboardController?.show() }
    }
    Focusable({ onEditing(true) }, modifier.fillMaxWidth().height(54.dp)) { focused ->
        val active = focused || editing
        val shape = RoundedCornerShape(14.dp)
        Row(
            Modifier.fillMaxSize().clip(shape).background(if (active) Ui.PanelHi else Ui.Bg)
                .border(if (active) 2.dp else 1.dp, if (active) Color.White else Ui.Line, shape).padding(horizontal = 16.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Icon(icon, null, Modifier.size(20.dp), tint = if (active) Ui.Text else Ui.Text3)
            Box(Modifier.weight(1f)) {
                if (value.isEmpty()) T(label, 16, Ui.Text3)
                BasicTextField(
                    value, onChange,
                    Modifier.fillMaxWidth().focusRequester(inner).focusProperties { canFocus = editing }
                        .onFocusChanged { if (!it.isFocused && editing) onEditing(false) },
                    singleLine = true,
                    textStyle = TextStyle(color = Ui.Text, fontSize = 16.sp),
                    cursorBrush = SolidColor(Ui.Rose),
                    visualTransformation = if (password) PasswordVisualTransformation() else VisualTransformation.None,
                    keyboardOptions = KeyboardOptions(
                        autoCorrectEnabled = false,
                        keyboardType = if (password) KeyboardType.Password else keyboard,
                        imeAction = if (last) ImeAction.Done else ImeAction.Next,
                    ),
                    keyboardActions = KeyboardActions(onNext = { onIme() }, onDone = { onIme() }),
                )
            }
        }
    }
}

/**
 * Dimmed layer over the whole screen, shown through [Nav.dialog]. The remote cannot steer out of it and Back closes it.
 * Only a direct focus request may leave: that is how [Nav.close] returns the cursor.
 */
@OptIn(ExperimentalComposeUiApi::class)
@Composable
fun Modal(onDismiss: () -> Unit, content: @Composable ColumnScope.() -> Unit) {
    BackHandler(onBack = onDismiss)
    Box(
        Modifier.fillMaxSize().background(Color(0xD9000000))
            .focusProperties { exit = { if (it == FocusDirection.Enter) FocusRequester.Default else FocusRequester.Cancel } }
            .focusGroup(),
        Alignment.Center,
    ) {
        val shape = RoundedCornerShape(24.dp)
        Column(
            Modifier.clip(shape).background(Ui.Panel).border(1.dp, Ui.Line, shape).padding(28.dp),
            horizontalAlignment = Alignment.CenterHorizontally, content = content,
        )
    }
}

@Composable
fun ConfirmDialog(title: String, confirm: String, onConfirm: () -> Unit, onDismiss: () -> Unit) = Modal(onDismiss) {
    val cancel = remember { FocusRequester() }
    LaunchedEffect(Unit) { cancel.safeFocus() } // the safe answer has the cursor
    T(title, 20, weight = FontWeight.Bold)
    Spacer(Modifier.height(22.dp))
    Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Pill(t("cancel"), onDismiss, Modifier.focusRequester(cancel))
        Pill(confirm, onConfirm, primary = true)
    }
}

/**
 * Four-digit PIN pad for the remote; number keys work as well. [accept] gets each complete entry and says
 * whether it is right. [onClose] reports true after an accepted PIN, false when the viewer backs out.
 */
@Composable
fun PinDialog(title: String, accept: (String) -> Boolean, onClose: (ok: Boolean) -> Unit) = Modal({ onClose(false) }) {
    var pin by remember { mutableStateOf("") }
    var wrong by remember { mutableStateOf(false) }
    val first = remember { FocusRequester() }
    LaunchedEffect(Unit) { first.safeFocus() }
    fun press(d: Int) {
        wrong = false
        pin += d
        if (pin.length == 4) {
            if (accept(pin)) onClose(true) else { wrong = true; pin = "" }
        }
    }
    T(title, 20, weight = FontWeight.Bold)
    Spacer(Modifier.height(16.dp))
    Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        repeat(4) { i -> Box(Modifier.size(16.dp).clip(CircleShape).background(if (i < pin.length) Ui.Text else Ui.PanelHi)) }
    }
    T(if (wrong) t("pin_wrong") else "", 13, Ui.Rose, modifier = Modifier.padding(vertical = 8.dp))
    CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
        Column(
            Modifier.onPreviewKeyEvent { e ->
                val d = e.digit()
                when {
                    d != null -> { if (e.nativeKeyEvent.action == AKey.ACTION_DOWN) press(d); true }
                    e.down(AKey.KEYCODE_DEL) -> { pin = pin.dropLast(1); true }
                    else -> false
                }
            },
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            listOf("123", "456", "789", " 0<").forEach { row ->
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    row.forEach { c ->
                        val size = Modifier.size(66.dp, 50.dp)
                        if (c == ' ') Spacer(size)
                        else Focusable(
                            { if (c == '<') pin = pin.dropLast(1) else press(c - '0') },
                            if (c == '1') size.focusRequester(first) else size, scale = 1.06f,
                        ) { focused ->
                            Box(Modifier.fillMaxSize().clip(RoundedCornerShape(14.dp)).background(if (focused) Color.White else Ui.PanelHi), Alignment.Center) {
                                T(if (c == '<') "⌫" else c.toString(), 22, if (focused) Ui.Ink else Ui.Text, FontWeight.SemiBold)
                            }
                        }
                    }
                }
            }
        }
    }
}

/**
 * Closes the dialog and puts the cursor on [returnTo]. The order matters: when a dialog disappears while it still
 * holds focus, focus falls to the first item on the screen, and lists whose selection follows the cursor would jump.
 */
fun Nav.close(returnTo: FocusRequester) {
    runCatching { returnTo.requestFocus() }
    dialog = null
}

/** Asks for the parental PIN, returns the cursor to [returnTo], then calls [then] with whether the PIN was right. */
fun Nav.askPin(title: String, returnTo: FocusRequester, then: (ok: Boolean) -> Unit) {
    dialog = { PinDialog(title, { it == Store.pin }) { ok -> close(returnTo); then(ok) } }
}
