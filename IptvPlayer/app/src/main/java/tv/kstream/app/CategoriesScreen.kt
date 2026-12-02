package tv.kstream.app

import android.view.KeyEvent as AKey
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.Icon
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.unit.dp

/** Settings > Categories. OK shows or hides a category; holding OK picks it up, then up and down move it. */
@Composable
fun CategoriesScreen(type: String) = SectionLoader(type) { ManageCategories(it, type) }

@Composable
private fun ManageCategories(sec: Repo.Section, type: String) {
    val order = remember {
        val base = if (type == "radio") sec.categories else sec.categories.filter { it.id != ALL }
        mutableStateListOf<Category>().apply { addAll(arrangeCategories(base, Store.catOrder(type))) }
    }
    var hidden by remember { mutableStateOf(Store.catHidden(type)) }
    var idx by rememberSaveable { mutableIntStateOf(0) }
    var moving by remember { mutableStateOf(false) }
    val state = rememberLazyListState()
    val req = remember { FocusRequester() }
    val noReq = remember { FocusRequester() }
    fun save() = Store.saveCats(type, order.map { it.id }, hidden)

    LaunchedEffect(Unit) { req.safeFocus() }
    // A row being moved can leave the screen; ordinary cursor moves scroll by themselves
    LaunchedEffect(idx) {
        val seen = state.layoutInfo.visibleItemsInfo
        if (moving && seen.isNotEmpty() && (idx <= seen.first().index || idx >= seen.last().index)) state.animateScrollToItem((idx - 4).coerceAtLeast(0))
    }
    BackHandler(moving) { moving = false }

    Column(Modifier.fillMaxSize().padding(horizontal = 40.dp, vertical = 24.dp)) {
        val section = when (type) { "live" -> "live"; "vod" -> "movies"; "series" -> "series"; else -> "radio" }
        ScreenTitle("${t("categories")}  ·  ${t(section)}", Ic.Sort)
        T(if (moving) t("cats_move") else t("cats_hint"), 13, if (moving) Ui.Amber else Ui.Text3, modifier = Modifier.padding(start = 4.dp, bottom = 10.dp))
        LazyColumn(
            Modifier.width(520.dp).weight(1f).onPreviewKeyEvent { e ->
                val code = e.nativeKeyEvent.keyCode
                if (!moving || (code != AKey.KEYCODE_DPAD_UP && code != AKey.KEYCODE_DPAD_DOWN)) return@onPreviewKeyEvent false
                // Rows are keyed by category, so the cursor travels with the row it is on
                val to = idx + if (code == AKey.KEYCODE_DPAD_UP) -1 else 1
                if (e.nativeKeyEvent.action == AKey.ACTION_DOWN && to in order.indices) {
                    order.add(to, order.removeAt(idx))
                    idx = to
                    save()
                }
                true
            }.verticalTrap(),
            state, verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            itemsIndexed(order, key = { _, c -> c.id }) { i, c ->
                val off = c.id in hidden
                val held = moving && i == idx
                ListRow(
                    {
                        if (moving) moving = false
                        else { hidden = if (off) hidden - c.id else hidden + c.id; save() }
                    },
                    Modifier.focusRequester(if (i == idx) req else noReq),
                    selected = held, onFocus = { idx = i }, onLongClick = { moving = !moving },
                ) { fg, _ ->
                    val tint = if (off) fg.copy(alpha = 0.45f) else fg
                    Icon(if (held) Ic.Move else if (off) Ic.Hidden else Ic.Visible, null, Modifier.size(18.dp), tint = tint)
                    T(catLabel(c), 15, tint, modifier = Modifier.weight(1f))
                    T("${sec.byCat[c.id]?.size ?: 0}", 12, fg.copy(alpha = 0.6f))
                }
            }
        }
    }
}
