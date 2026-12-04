package tv.kstream.app

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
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
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import coil.compose.AsyncImage
import tv.kstream.app.kululu.TrailerPill // Kululu edition

@Composable
fun DetailScreen(item: Stream, series: Boolean) = if (series) SeriesDetail(item) else MovieDetail(item)

@Composable
private fun Backdrop(url: String) {
    if (url.isNotBlank()) AsyncImage(sized(url, 1280), null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop, alpha = 0.5f)
    Box(Modifier.fillMaxSize().background(Brush.horizontalGradient(listOf(Ui.Bg, Ui.Bg.copy(alpha = 0.35f)))))
    Box(Modifier.fillMaxSize().background(Brush.verticalGradient(listOf(Color.Transparent, Ui.Bg))))
}

/** Rating, year, runtime and genre as a row of chips; empty values are skipped. */
@Composable
private fun Facts(rating: String, info: Info?) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        val score = (info?.rating?.toFloatOrNull() ?: rating.toFloatOrNull() ?: 0f)
        if (score > 0f) Row(
            Modifier.clip(RoundedCornerShape(6.dp)).background(Ui.PanelHi).padding(horizontal = 8.dp, vertical = 3.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Icon(Ic.Star, null, Modifier.size(12.dp), tint = Ui.Amber)
            T("%.1f".format(score), 12, weight = FontWeight.SemiBold)
        }
        info?.release?.take(4)?.takeIf { it.length == 4 && it.all(Char::isDigit) }?.let { Chip(it) }
        info?.duration?.takeIf { it.isNotBlank() && it != "00:00:00" }?.let { Chip(it) }
        info?.genre?.takeIf { it.isNotBlank() }?.let { Chip(it.take(40)) }
    }
}

@Composable
private fun Credit(label: String, value: String?) {
    if (value.isNullOrBlank()) return
    Row(Modifier.padding(top = 4.dp)) {
        T("$label  ", 13, Ui.Text3)
        T(value, 13, Ui.Text2, modifier = Modifier.weight(1f))
    }
}

@Composable
private fun FavoritePill(type: String, id: Int) {
    Pill(if (Store.isFavorite(type, id)) t("fav_remove") else t("fav_add"), { Store.toggleFavorite(type, id) }, icon = Ic.Star)
}

@Composable
private fun MovieDetail(item: Stream) {
    val nav = LocalNav.current
    val info by produceState<Info?>(null) { value = runCatching { Xtream.vodInfo(item.id) }.getOrDefault(Info()) }
    val resume = remember { Store.resume("vod:${item.id}")?.takeIf { it.pos > 10_000 } }
    val first = remember { FocusRequester() }
    LaunchedEffect(Unit) { first.safeFocus() }

    fun play(from: Long) {
        val ext = info?.ext?.ifBlank { null } ?: item.ext
        nav.push(Screen.Player(PlayRequest(
            Xtream.vodUrl(item.id, ext), item.name, "", from,
            Store.Resume("vod:${item.id}", "vod", item.id, item.name, item.icon, ext),
        )))
    }

    Box(Modifier.fillMaxSize()) {
        Backdrop(info?.backdrop ?: "")
        Row(
            Modifier.fillMaxSize().padding(horizontal = 56.dp, vertical = 40.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(40.dp),
        ) {
            val shape = RoundedCornerShape(16.dp)
            NetImage(
                sized(info?.cover?.ifBlank { null } ?: item.icon, 500), item.name,
                Modifier.width(240.dp).aspectRatio(2f / 3f).clip(shape).background(Ui.PanelHi).border(1.dp, Ui.Line, shape), letter = 60,
            )
            Column(Modifier.weight(1f)) {
                T(item.name, 32, weight = FontWeight.Bold, maxLines = 2)
                Spacer(Modifier.height(10.dp))
                Facts(item.rating, info)
                Spacer(Modifier.height(14.dp))
                T(info?.plot ?: "", 15, Ui.Text2, maxLines = 6)
                Spacer(Modifier.height(8.dp))
                Credit(t("director"), info?.director)
                Credit(t("cast"), info?.cast)
                Spacer(Modifier.height(22.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    if (resume != null) {
                        Pill("${t("resume")}  ·  ${clock(resume.pos)}", { play(resume.pos) }, Modifier.focusRequester(first), Ic.Play, true)
                        Pill(t("restart"), { play(0) }, icon = Ic.Replay)
                    } else Pill(t("play"), { play(0) }, Modifier.focusRequester(first), Ic.Play, true)
                    FavoritePill("vod", item.id)
                }
                if (resume != null && resume.dur > 0) {
                    Spacer(Modifier.height(14.dp))
                    ProgressBar(resume.pos.toFloat() / resume.dur, Modifier.width(280.dp).height(4.dp))
                }
                TrailerPill(info?.trailer, Modifier.padding(top = 12.dp)) // Kululu edition: a row of its own, the one above is full
            }
        }
    }
}

@Composable
private fun SeriesDetail(item: Stream) {
    val nav = LocalNav.current
    val data by produceState<SeriesInfo?>(null) { value = runCatching { Xtream.seriesInfo(item.id) }.getOrDefault(SeriesInfo()) }
    // newest watched episode of this series, re-read whenever we return from the player
    val resume = remember { Store.resumeList("series").firstOrNull { it.id == item.id } }
    val seasons = data?.seasons.orEmpty()
    val all = remember(data) { data?.episodes?.values?.flatten().orEmpty() }
    val resumeEpisode = remember(all) { all.firstOrNull { it.id == resume?.episodeId } }
    val watched = Store.watched
    val seen = all.count { it.id in watched }
    // Nothing half-watched: the episode after the last one ticked is offered instead
    val upNext = if (resumeEpisode != null || seen == 0) null else all.getOrNull(all.indexOfLast { it.id in watched } + 1)
    val start = resumeEpisode ?: upNext
    var seasonPick by rememberSaveable { mutableIntStateOf(Int.MIN_VALUE) }
    val season = if (seasonPick in seasons) seasonPick else start?.season ?: seasons.firstOrNull() ?: 0
    val episodes = data?.episodes?.get(season).orEmpty()
    var epIdx by rememberSaveable { mutableIntStateOf(-1) }

    val resumeReq = remember { FocusRequester() }
    val epReq = remember { FocusRequester() }
    val noReq = remember { FocusRequester() }
    val epState = rememberLazyListState()
    LaunchedEffect(data != null) {
        if (data == null) return@LaunchedEffect
        when {
            epIdx >= 0 -> epReq.safeFocus()                 // back from the player: same episode
            start != null -> resumeReq.safeFocus()
            else -> { epIdx = 0; epReq.safeFocus() }
        }
    }

    fun label(e: Episode) = "S${e.season} E${e.num}" + if (e.title.isNotBlank()) "  ·  ${e.title}" else ""
    // Each request can build the one after it, so the player rolls from an episode into the next, across seasons
    fun request(e: Episode): PlayRequest {
        val key = "ep:${e.id}"
        val at = all.indexOfFirst { it.id == e.id }
        val following = if (at >= 0) all.getOrNull(at + 1) else null
        return PlayRequest(
            Xtream.episodeUrl(e.id, e.ext), item.name, label(e), Store.resume(key)?.pos ?: 0,
            Store.Resume(key, "series", item.id, item.name, item.icon, e.ext, label(e), e.id),
            next = following?.let { n -> { request(n) } },
        )
    }
    fun play(e: Episode) = nav.push(Screen.Player(request(e)))

    Box(Modifier.fillMaxSize()) {
        Backdrop(data?.info?.backdrop ?: "")
        Row(Modifier.fillMaxSize().padding(horizontal = 48.dp, vertical = 32.dp), horizontalArrangement = Arrangement.spacedBy(36.dp)) {
            Column(Modifier.weight(0.42f).fillMaxHeight(), verticalArrangement = Arrangement.Center) {
                val shape = RoundedCornerShape(12.dp)
                // Kululu edition: the trailer action stands beside the poster; this column has no height left for another row
                Row(verticalAlignment = Alignment.Bottom, horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                    NetImage(
                        sized(data?.info?.cover?.ifBlank { null } ?: item.icon, 342), item.name,
                        Modifier.width(110.dp).aspectRatio(2f / 3f).clip(shape).background(Ui.PanelHi).border(1.dp, Ui.Line, shape), letter = 34,
                    )
                    TrailerPill(data?.info?.trailer)
                }
                Spacer(Modifier.height(14.dp))
                T(item.name, 28, weight = FontWeight.Bold, maxLines = 2)
                Spacer(Modifier.height(8.dp))
                Facts(item.rating, data?.info)
                Spacer(Modifier.height(10.dp))
                T(data?.info?.plot ?: "", 14, Ui.Text2, maxLines = 5)
                Credit(t("cast"), data?.info?.cast?.take(120))
                if (seen > 0) Row(Modifier.padding(top = 12.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    ProgressBar(seen.toFloat() / all.size, Modifier.width(140.dp).height(4.dp))
                    T("$seen / ${all.size}  ${t("watched")}", 12, Ui.Text2)
                }
                Spacer(Modifier.height(18.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    if (start != null) {
                        Pill("${t(if (resumeEpisode != null) "resume" else "play")}  ·  S${start.season} E${start.num}", { play(start) }, Modifier.focusRequester(resumeReq), Ic.Play, true)
                    }
                    FavoritePill("series", item.id)
                }
            }
            Column(Modifier.weight(0.58f).fillMaxHeight()) {
                when {
                    data == null -> Loading()
                    seasons.isEmpty() -> Message(t("empty"))
                    else -> {
                        // A season opens on OK, not on focus: otherwise moving up from the episode list would switch season by accident
                        LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp), contentPadding = PaddingValues(vertical = 8.dp, horizontal = 4.dp)) {
                            items(seasons) { s ->
                                Focusable({ seasonPick = s; epIdx = 0 }, scale = 1.06f) { focused ->
                                    val inSeason = data?.episodes?.get(s).orEmpty()
                                    val done = inSeason.count { it.id in watched }
                                    T(
                                        "${t("season")} $s" + if (done > 0) "   $done/${inSeason.size}" else "", 14, if (focused) Ui.Ink else if (s == season) Color.White else Ui.Text2, FontWeight.SemiBold,
                                        Modifier.clip(CircleShape)
                                            .background(if (focused) Brush.linearGradient(listOf(Color.White, Color.White)) else if (s == season) Ui.Brand else Brush.linearGradient(listOf(Ui.PanelHi, Ui.PanelHi)))
                                            .padding(horizontal = 16.dp, vertical = 8.dp),
                                    )
                                }
                            }
                        }
                        Spacer(Modifier.height(6.dp))
                        LazyColumn(Modifier.weight(1f), epState, verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            itemsIndexed(episodes) { i, e ->
                                val saved = remember(e.id) { Store.resume("ep:${e.id}") }
                                val ticked = e.id in watched
                                ListRow(
                                    { play(e) }, Modifier.focusRequester(if (i == epIdx.coerceAtLeast(0)) epReq else noReq),
                                    height = 54.dp, onFocus = { epIdx = i }, onLongClick = { Store.setWatched(e.id, !ticked) },
                                ) { fg, focused ->
                                    T("${e.num}", 16, fg.copy(alpha = 0.6f), FontWeight.Bold, Modifier.width(30.dp))
                                    Column(Modifier.weight(1f)) {
                                        T(e.title.ifBlank { "${t("episode")} ${e.num}" }, 15, fg, FontWeight.Medium)
                                        if (!ticked && saved != null && saved.dur > 0) ProgressBar(saved.pos.toFloat() / saved.dur, Modifier.padding(top = 5.dp).width(160.dp).height(3.dp))
                                        else if (e.duration.isNotBlank()) T(e.duration, 11, fg.copy(alpha = 0.6f))
                                    }
                                    if (ticked) Icon(Ic.Check, null, Modifier.size(18.dp), tint = if (focused) Ui.Ink else Ui.Amber)
                                    else Icon(Ic.Play, null, Modifier.size(18.dp), tint = fg.copy(alpha = 0.7f))
                                }
                            }
                        }
                        T(t("watched_hint"), 11, Ui.Text3, modifier = Modifier.padding(start = 12.dp, top = 6.dp))
                    }
                }
            }
        }
    }
}
