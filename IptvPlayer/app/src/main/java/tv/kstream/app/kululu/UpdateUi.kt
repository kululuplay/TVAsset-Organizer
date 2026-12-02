package tv.kstream.app.kululu

import android.os.Build
import android.os.SystemClock
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import tv.kstream.app.Chip
import tv.kstream.app.ListRow
import tv.kstream.app.LocalNav
import tv.kstream.app.Modal
import tv.kstream.app.Pill
import tv.kstream.app.ProgressBar
import tv.kstream.app.T
import tv.kstream.app.Ui
import tv.kstream.app.close
import tv.kstream.app.logFailure
import tv.kstream.app.safeFocus
import tv.kstream.app.t
import java.io.File
import java.util.Locale

/**
 * Called once by the home screen, as the old app asked on its dashboard: looks for an update without a word and offers
 * it when there is one. Nothing is shown when there is none or the check fails. [returnTo] gets the cursor back.
 */
@Composable
fun UpdatePrompt(returnTo: FocusRequester) {
    val nav = LocalNav.current
    val ctx = LocalContext.current
    LaunchedEffect(Unit) {
        if (!Updater.autoCheckDue()) return@LaunchedEffect
        val result = Updater.check(ctx)
        if (result == UpdateResult.Failed) return@LaunchedEffect
        val info = (result as? UpdateResult.Available)?.info?.takeIf { Updater.mayPrompt(ctx, it) }
        if (info != null) {
            snapshotFlow { nav.dialog }.first { it == null } // not on top of the "exit?" question
            nav.dialog = { UpdateDialog(info, fromPrompt = true) { nav.close(returnTo) } }
        }
        Updater.autoCheckDone()
    }
}

/** Settings > Account: looks for an update when asked, says what it found, and offers a found one at once. */
@Composable
fun UpdateRow() {
    val nav = LocalNav.current
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val row = remember { FocusRequester() }
    var checking by remember { mutableStateOf(false) }
    var result by remember { mutableStateOf<UpdateResult?>(null) }
    ListRow(
        {
            if (!checking) scope.launch {
                checking = true
                val found = try { Updater.check(ctx) } finally { checking = false }
                result = found
                if (found is UpdateResult.Available) nav.dialog = { UpdateDialog(found.info, fromPrompt = false) { nav.close(row) } }
            }
        },
        Modifier.focusRequester(row),
    ) { fg, _ -> T(t("upd_check"), 15, fg) }
    val found = result
    val (text, color) = when {
        checking -> t("upd_checking") to Ui.Text2
        found is UpdateResult.Available -> t("upd_available").replace("%s", found.info.versionName) to Ui.Amber
        found is UpdateResult.Deferred -> t("upd_staged").replace("%s", found.targetVersion) to Ui.Text2
        found == UpdateResult.UpToDate -> t("upd_latest") to Ui.Text2
        found == UpdateResult.Failed -> t("upd_check_failed") to Ui.Rose
        else -> return
    }
    T(text, 13, color, modifier = Modifier.padding(start = 12.dp, top = 4.dp, end = 12.dp), maxLines = 3)
}

private sealed interface Step {
    data object Offer : Step
    data object Permission : Step
    data class Loading(val done: Long = 0, val total: Long = -1, val verifying: Boolean = false) : Step

    /** A translation key and what stands in for its %s. Without [retry] there is only "Close". */
    data class Note(val key: String, val arg: String = "", val retry: (() -> Unit)? = null) : Step
}

/**
 * The update from offer to installer in one dialog. The last button is the same one through every step and keeps the
 * cursor, so nothing has to be re-focused while the dialog changes under it. Closing the dialog stops a download.
 * Only "Later" (or Back) on an offer the home screen made keeps the version quiet for a day; a manual check never does,
 * and neither does a download the viewer breaks off.
 */
@Composable
private fun UpdateDialog(info: UpdateInfo, fromPrompt: Boolean, close: () -> Unit) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var step by remember { mutableStateOf<Step>(Step.Offer) }
    var job by remember { mutableStateOf<Job?>(null) }
    var startedAt by remember { mutableLongStateOf(0L) }
    val main = remember { FocusRequester() }
    LaunchedEffect(Unit) { main.safeFocus() }

    fun leave() {
        if (fromPrompt && step == Step.Offer) Updater.recordLater(ctx, info.versionName)
        job?.cancel()
        close()
    }

    fun start() {
        if (job?.isActive == true) return
        if (!ApkInstaller.canRequestInstall(ctx)) { step = Step.Permission; return }
        // Hands the checked file over. "Try again" opens the installer once more without a second download. Off the
        // main thread: Android 6 copies the file to shared storage first.
        fun hand(file: File) {
            step = Step.Loading(verifying = true)
            startedAt = SystemClock.elapsedRealtime()
            job = scope.launch {
                val opened = withContext(Dispatchers.IO) { file.isFile && ApkInstaller.install(ctx, file) }
                step = when {
                    opened -> Step.Note("upd_installer") { hand(file) }
                    file.isFile -> Step.Note("upd_installer_failed") { hand(file) }
                    else -> Step.Note(ApkValidationFailure.MISSING.text) { start() }
                }
            }
        }
        step = Step.Loading()
        startedAt = SystemClock.elapsedRealtime()
        job = scope.launch {
            try {
                if (!Updater.hasRoom(ctx, info)) { step = Step.Note(ApkValidationFailure.INSUFFICIENT_STORAGE.text) { start() }; return@launch }
                val (file, size) = Updater.download(ctx, info) { done, total -> step = Step.Loading(done, total) }
                step = Step.Loading(verifying = true)
                val rejection = withContext(Dispatchers.IO) { ApkInstallValidator.validate(ctx, file, size, info.apkSha256, info.minAndroidApi) }
                if (rejection == null) hand(file)
                else {
                    file.delete()
                    // Every verdict is worth another try but this one: the system refuses the package however often it is fetched.
                    step = if (rejection.failure == ApkValidationFailure.INCOMPATIBLE_ANDROID) {
                        Step.Note(rejection.failure.text, ReleaseCompatibilityPolicy.androidVersion(rejection.requiredAndroidApi ?: (Build.VERSION.SDK_INT + 1)).toString())
                    } else {
                        Step.Note(rejection.failure.text) { start() }
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                logFailure("update download", e)
                step = Step.Note("upd_download_failed") { start() }
            }
        }
    }

    // Back from the system's settings page with the permission given: go on without another key press.
    val owner = LocalLifecycleOwner.current
    DisposableEffect(owner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME && step == Step.Permission && ApkInstaller.canRequestInstall(ctx)) start()
        }
        owner.lifecycle.addObserver(observer)
        onDispose { owner.lifecycle.removeObserver(observer) }
    }

    Modal(onDismiss = { leave() }) {
        Column(Modifier.width(440.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            T(t("upd_title"), 20, weight = FontWeight.Bold)
            Spacer(Modifier.height(8.dp))
            Chip("${t("version")} ${info.versionName}")
            Spacer(Modifier.height(16.dp))
            when (val s = step) {
                // at most six lines, so the buttons stay on the screen whatever the release text holds
                Step.Offer -> T(info.notes ?: t("upd_notes_default"), 14, Ui.Text2, modifier = Modifier.fillMaxWidth(), maxLines = 6)
                Step.Permission -> T(t("upd_permission"), 15, Ui.Text2, maxLines = 6, align = TextAlign.Center)
                is Step.Loading -> {
                    T(t(if (s.verifying) "upd_verifying" else "upd_downloading"), 15, Ui.Text2, maxLines = 2, align = TextAlign.Center)
                    Spacer(Modifier.height(12.dp))
                    ProgressBar(if (s.verifying) 1f else if (s.total > 0) s.done.toFloat() / s.total else 0f, Modifier.fillMaxWidth().height(6.dp))
                    Spacer(Modifier.height(8.dp))
                    T(if (s.verifying) "" else progressText(s.done, s.total), 13, Ui.Text3)
                }
                is Step.Note -> T(t(s.key).replace("%s", s.arg), 15, Ui.Text2, maxLines = 6, align = TextAlign.Center)
            }
            Spacer(Modifier.height(22.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                when (val s = step) {
                    Step.Offer -> Pill(t("upd_later"), { leave() })
                    Step.Permission -> Pill(t("cancel"), { leave() })
                    is Step.Note -> if (s.retry != null) Pill(t("upd_close"), { leave() })
                    is Step.Loading -> {}
                }
                Pill(
                    when (val s = step) {
                        Step.Offer -> t("upd_now")
                        Step.Permission -> t("upd_open_settings")
                        is Step.Loading -> t("cancel")
                        is Step.Note -> if (s.retry != null) t("retry") else t("upd_close")
                    },
                    {
                        when (val s = step) {
                            Step.Offer -> start()
                            Step.Permission -> if (!ApkInstaller.openInstallPermissionSettings(ctx)) step = Step.Note("upd_permission_manual") { start() }
                            // "Update now" turns into "Cancel" under the cursor: a double press must not stop what it just started
                            is Step.Loading -> if (SystemClock.elapsedRealtime() - startedAt > 800) leave()
                            is Step.Note -> s.retry?.invoke() ?: leave()
                        }
                    },
                    Modifier.focusRequester(main), primary = true,
                )
            }
        }
    }
}

/** "41 %  ·  12.3 MB / 30.1 MB", wrapped in a left-to-right isolate (U+2066, U+2069) so Arabic around it does not reorder the figures. */
private fun progressText(done: Long, total: Long): String {
    fun mb(bytes: Long) = String.format(Locale.US, "%.1f MB", bytes / 1_048_576.0)
    val line = if (total > 0) "${(done * 100 / total).coerceIn(0, 100)} %  ·  ${mb(done)} / ${mb(total)}" else mb(done)
    return "\u2066$line\u2069"
}
