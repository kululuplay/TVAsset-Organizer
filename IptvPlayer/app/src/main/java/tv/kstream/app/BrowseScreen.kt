package tv.kstream.app

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.itemsIndexed
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import coil.imageLoader
import coil.request.ImageRequest
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import tv.kstream.app.kululu.NEWEST // Kululu edition
import tv.kstream.app.kululu.Newest // Kululu edition
import tv.kstream.app.kululu.RECOMMENDED // Kululu edition
import tv.kstream.app.kululu.Recommend // Kululu edition

private const val COLUMNS = 6
private val SORTS = listOf("new", "az", "rating")

/** Movies and series share this screen: categories on the left like Live TV, posters on the right, newest first. */
@Composable
fun BrowseScreen(series: Boolean) = SectionLoader(if (series) "series" else "vod") { BrowseContent(it, series) }

@Composable
private fun BrowseContent(sec: Repo.Section, series: Boolean) {
    val type = if (series) "series" else "vod"
    val nav = LocalNav.current
    val scope = rememberCoroutineScope()
    val back = backKey()

    val locked = Parental.locked
    // Read again every time the screen comes back, so a film just watched shows up under "Continue watching"
    val resumes = remember { Store.resumeList(type) }
    val resumeIds = remember(resumes) { resumes.map { it.id } }
    val progress = remember(resumes) { resumes.associate { it.id to if (it.dur > 0) it.pos.toFloat() / it.dur else 0f } }
    val favorites = remember(Store.favorites) { Store.favoriteIds(type) }
    // No "All" row, and the viewer's own order and hidden categories (Settings > Categories). If that leaves nothing,
    // for a panel without categories or a viewer who hid them all, everything is shown, or nothing could be browsed.
    val own = remember(sec, Store.catsVersion) {
        arrangeCategories(sec.categories.filter { it.id != ALL }, Store.catOrder(type), Store.catHidden(type)).ifEmpty { sec.categories }
    }
    // Kululu edition: the "Recommended" row. Worked out once per visit, so it does not change under the cursor when a title is marked as favourite
    val picks = remember(sec, locked) { Recommend.forViewer(sec, type, locked) }
    // Kululu edition: the "Latest additions" row, the newest 25 titles of all categories
    val newest = remember(sec, locked, Store.catsVersion) { Newest.forViewer(sec, type, locked) }
    val cats = remember(own, resumes, picks, newest) { // Kululu edition: picks, Recommend.row, newest, Newest.row
        listOf(Category(SEARCH, ""), Category(FAVORITES, "")) + (if (resumes.isEmpty()) emptyList() else listOf(Category(CONTINUE, ""))) +
            Newest.row(newest) + Recommend.row(picks) + own
    }

    // Selection is kept by id: the "Continue watching" row can appear between visits and would shift indexes
    // Kululu edition: the screen opens on the latest additions when the panel dates its titles
    var catId by rememberSaveable { mutableStateOf(if (newest.isNotEmpty()) NEWEST else own.firstOrNull()?.id ?: ALL) }
    var gridIdx by rememberSaveable { mutableIntStateOf(0) }
    var pane by rememberSaveable { mutableIntStateOf(1) }
    var inGrid by remember { mutableStateOf(true) } // cursor is on a poster, not on the sort button or search field above
    var query by rememberSaveable { mutableStateOf("") }
    var typing by remember { mutableStateOf(false) }
    var sort by remember { mutableStateOf(Store.sort) }

    fun list(cat: String) = when (cat) { // Kululu edition: RECOMMENDED, NEWEST
        RECOMMENDED -> picks
        NEWEST -> newest
        else -> sec.list(cat, locked, query, favorites, resumeIds)
    }
    val catIdx = cats.indexOfFirst { it.id == catId }.coerceAtLeast(0)
    val unsorted = remember(catId, locked, query, favorites, newest) { list(catId) }
    val items = remember(unsorted, sort, catId) {
        when {
            catId == CONTINUE -> unsorted // most recently watched first, whatever the sort
            catId == RECOMMENDED -> unsorted // Kululu edition: best first, whatever the sort
            catId == NEWEST -> unsorted // Kululu edition: newest first, whatever the sort
            sort == "az" -> unsorted.map { fold(it.name) to it }.sortedBy { it.first }.map { it.second }
            sort == "rating" -> unsorted.sortedByDescending { it.rating.toFloatOrNull() ?: 0f }
            else -> unsorted // the catalogue is already newest first
        }
    }
    val sealed = locked && catId in sec.adult

    val catState = rememberLazyListState()
    val gridState = rememberLazyGridState()
    val catReq = remember { FocusRequester() }
    val gridReq = remember { FocusRequester() }
    val searchReq = remember { FocusRequester() }
    val noReq = remember { FocusRequester() }
    val lastMove = remember { longArrayOf(0L) }
    // Whenever the cursor rests, the posters of the next three rows are fetched, so they are there before they scroll in
    val ctx = LocalContext.current
    LaunchedEffect(items) {
        snapshotFlow { gridState.layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: -1 }.collectLatest { last ->
            delay(250)
            for (i in last + 1..(last + 3 * COLUMNS).coerceAtMost(items.lastIndex)) {
                val url = sized(items[i].icon, 342)
                if (url.isNotBlank()) ctx.imageLoader.enqueue(ImageRequest.Builder(ctx).data(url).size(342, 513).build())
            }
        }
    }
    LaunchedEffect(Unit) {
        if (catIdx > 6) catState.scrollToItem(catIdx - 3)
        (if (pane == 1 && items.isNotEmpty()) gridReq else catReq).safeFocus()
    }

    Row(Modifier.fillMaxSize().padding(horizontal = 24.dp, vertical = 20.dp)) {
        Categories(
            if (series) t("series") else t("movies"), if (series) Ic.Series else Ic.Movie, cats, catIdx, catState, catReq,
            locked = if (locked) sec.adult else emptySet(),
            count = { if (it.id == catId) items.size else list(it.id).size },
            onForward = {
                if (catId == SEARCH) scope.launch { searchReq.safeFocus() }
                else if (items.isNotEmpty()) scope.launch { gridReq.safeFocus() }
            },
            onFocus = {
                pane = 0
                if (catId != it.id) { catId = it.id; gridIdx = 0; scope.launch { gridState.scrollToItem(0) } }
            },
            onOk = {
                when {
                    locked && it.id in sec.adult -> nav.askPin(t("pin_enter"), catReq) { ok -> if (ok) Parental.unlocked = true }
                    it.id == SEARCH -> typing = true
                    items.isNotEmpty() -> scope.launch { gridReq.safeFocus() }
                }
            },
        )
        Spacer(Modifier.width(16.dp))
        // From the first poster column, or from the header, the start-edge key returns to the open category
        Column(
            Modifier.weight(1f).fillMaxHeight().onPreviewKeyEvent { e ->
                if (!typing && e.down(back) && (!inGrid || gridIdx % COLUMNS == 0)) { scope.launch { catReq.safeFocus() }; true } else false
            }.verticalTrap(),
        ) {
            if (catId == SEARCH) Field(
                query, { query = it; gridIdx = 0 }, t("search_hint"), Ic.Search, typing, { typing = it },
                {
                    typing = false
                    scope.launch { (if (items.isNotEmpty()) gridReq else searchReq).safeFocus() }
                },
                Modifier.padding(start = 8.dp, end = 8.dp, bottom = 6.dp).focusRequester(searchReq).onFocusChanged { if (it.hasFocus) inGrid = false },
                last = true,
            )
            else Row(Modifier.height(52.dp).padding(horizontal = 8.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                T(catLabel(cats[catIdx]), 17, weight = FontWeight.SemiBold, modifier = Modifier.weight(1f))
                if (!sealed) T("${items.size}", 13, Ui.Text3)
                if (!sealed && catId != CONTINUE && catId != RECOMMENDED && catId != NEWEST) Focusable( // Kululu edition: RECOMMENDED, NEWEST
                    {
                        sort = SORTS[(SORTS.indexOf(sort) + 1) % SORTS.size]
                        Store.sort = sort
                        gridIdx = 0
                        scope.launch { gridState.scrollToItem(0) }
                    },
                    onFocus = { inGrid = false },
                ) { focused ->
                    val fg = if (focused) Ui.Ink else Ui.Text2
                    Row(
                        Modifier.clip(CircleShape).background(if (focused) Color.White else Ui.PanelHi).padding(horizontal = 12.dp, vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Icon(Ic.Sort, null, Modifier.size(14.dp), tint = fg)
                        T("${t("sort")}: ${t("sort_$sort")}", 12, fg, FontWeight.Medium)
                    }
                }
            }
            if (sealed) LockedPane()
            else LazyVerticalGrid(
                GridCells.Fixed(COLUMNS), Modifier.weight(1f).onPreviewKeyEvent { tooSoon(it, lastMove) }, gridState,
                contentPadding = PaddingValues(8.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                itemsIndexed(items, key = { _, it -> it.id }, contentType = { _, _ -> 0 }) { i, item ->
                    Poster(
                        item, if (catId == CONTINUE) progress[item.id] else null, item.id in favorites,
                        Modifier.focusRequester(if (i == gridIdx) gridReq else noReq),
                        onFocus = { pane = 1; inGrid = true; gridIdx = i },
                        onLongClick = { Store.toggleFavorite(type, item.id) },
                    ) { nav.push(Screen.Detail(item, series)) }
                }
            }
        }
    }
}

@Composable
private fun Poster(
    item: Stream, progress: Float?, favorite: Boolean, modifier: Modifier,
    onFocus: () -> Unit, onLongClick: () -> Unit, onClick: () -> Unit,
) {
    Focusable(onClick, modifier, scale = 1.08f, onFocus = onFocus, onLongClick = onLongClick) { focused ->
        val shape = RoundedCornerShape(10.dp)
        Column {
            Box(
                Modifier.fillMaxWidth().aspectRatio(2f / 3f).clip(shape).background(Ui.PanelHi)
                    .then(if (focused) Modifier.border(2.dp, Color.White, shape) else Modifier),
            ) {
                NetImage(sized(item.icon, 342), item.name, Modifier.fillMaxSize(), letter = 30) // the cell is about 210 px wide
                val rating = item.rating.toFloatOrNull() ?: 0f
                if (rating > 0f) Row(
                    Modifier.padding(6.dp).clip(RoundedCornerShape(6.dp)).background(Color(0xCC000000)).padding(horizontal = 5.dp, vertical = 2.dp),
                    verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(3.dp),
                ) {
                    Icon(Ic.Star, null, Modifier.size(10.dp), tint = Ui.Amber)
                    val tenths = (rating * 10 + 0.5f).toInt() // String.format is slow, and this runs for every poster
                    T("${tenths / 10}.${tenths % 10}", 10, weight = FontWeight.SemiBold)
                }
                if (favorite) Icon(
                    Ic.Star, null,
                    Modifier.align(Alignment.TopEnd).padding(6.dp).clip(CircleShape).background(Ui.Amber).padding(3.dp).size(11.dp), tint = Ui.Ink,
                )
                if (progress != null) ProgressBar(progress, Modifier.align(Alignment.BottomCenter).fillMaxWidth().padding(6.dp).height(3.dp))
            }
            T(item.name, 11, if (focused) Ui.Text else Ui.Text2, maxLines = 2, modifier = Modifier.padding(top = 5.dp, start = 2.dp, end = 2.dp).height(30.dp))
        }
    }
}
