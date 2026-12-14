package tv.kstream.app

import androidx.compose.animation.core.animateDpAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Icon
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.launch
import tv.kstream.app.kululu.Edition

// Kululu edition: one fixed server (Edition.SERVER), so the form asks for user name and password only, and the
// store sentence about being a player without content is gone: this build belongs to one provider.

@Composable
fun LoginScreen() {
    val nav = LocalNav.current
    val scope = rememberCoroutineScope()
    val saved = remember { Store.account }
    var user by rememberSaveable { mutableStateOf(saved?.user ?: "") }
    var pass by rememberSaveable { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var editing by remember { mutableIntStateOf(-1) } // index of the field with the keyboard open
    val fields = remember { List(2) { FocusRequester() } }
    val button = remember { FocusRequester() }

    LaunchedEffect(Unit) { fields[0].safeFocus() }
    // Back while typing needs no handler: Compose moves focus from the inner field out to its frame, which ends editing.

    fun submit() {
        if (busy) return
        val acc = Account(Edition.SERVER, user.trim(), pass)
        if (acc.user.isEmpty() || acc.pass.isEmpty()) { error = t("err_fields"); return }
        busy = true
        error = null
        scope.launch {
            val result = runCatching { Xtream.login(acc) }.onFailure { logFailure("login", it) }
            busy = false
            val info = result.getOrNull()
            when {
                info == null -> error = errorText(result.exceptionOrNull())
                !info.auth -> error = t("err_auth")
                info.status.isNotEmpty() && !info.status.equals("Active", true) -> error = t(accountErrorKey(info.status)) + codeSuffix(null, info.status.lowercase())
                else -> {
                    Repo.clear()
                    Store.account = acc
                    nav.reset(Screen.Home)
                }
            }
        }
    }

    Row(Modifier.fillMaxSize().padding(horizontal = 72.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Logo(mark = 64.dp, text = 44)
            Spacer(Modifier.height(20.dp))
            T(t("login_sub"), 18, Ui.Text2, maxLines = 3, modifier = Modifier.width(340.dp))
        }
        // The TV keyboard covers the lower half of the screen (seen on a Mi TV Stick: the password field was under it).
        // Lift the card one field per step so the field being typed in sits where the first one is.
        val lift by animateDpAsState((-66 * editing.coerceAtLeast(0)).dp, label = "lift")
        Column(
            Modifier.offset(y = lift).width(400.dp).clip(RoundedCornerShape(24.dp)).background(Ui.Panel)
                .border(1.dp, Ui.Line, RoundedCornerShape(24.dp)).padding(28.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            T(t("login_title"), 24, weight = FontWeight.Bold)
            Spacer(Modifier.height(4.dp))
            val edit = { i: Int -> { on: Boolean -> if (on) editing = i else if (editing == i) editing = -1 } }
            Field(user, { user = it }, t("username"), Ic.Person, editing == 0, edit(0), { editing = 1 }, Modifier.focusRequester(fields[0]))
            Field(pass, { pass = it }, t("password"), Ic.Lock, editing == 1, edit(1), {
                editing = -1
                scope.launch { button.safeFocus() }
                submit()
            }, Modifier.focusRequester(fields[1]), password = true, last = true)
            Spacer(Modifier.height(4.dp))
            Focusable(::submit, Modifier.fillMaxWidth().height(52.dp).focusRequester(button), scale = 1.03f) { focused ->
                Box(
                    Modifier.fillMaxSize().clip(RoundedCornerShape(14.dp)).background(if (focused) SolidColor(Color.White) else Ui.Brand),
                    Alignment.Center,
                ) { T(if (busy) t("signing_in") else t("sign_in"), 16, if (focused) Ui.Ink else Color.White, FontWeight.Bold) }
            }
            T(error ?: "", 14, Ui.Rose, maxLines = 3, modifier = Modifier.heightIn(min = 56.dp))
        }
    }
}
