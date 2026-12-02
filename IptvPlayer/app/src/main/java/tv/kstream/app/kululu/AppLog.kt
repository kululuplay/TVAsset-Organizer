package tv.kstream.app.kululu

import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.content.Context
import android.os.Build
import android.util.Log
import androidx.annotation.RequiresApi
import androidx.core.content.edit
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import tv.kstream.app.BuildConfig
import java.io.File
import java.io.FileWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * A small log of what went wrong, for the reports that go to the support desk: two files of at most 96 KiB in the
 * app's own folder, the older one dropped when the newer is full. Every line is stripped of URLs and of the account's
 * user name and password before it is written. It also catches a crash: the uncaught-exception handler writes the
 * stack trace and a marker, then lets the platform handler end the process; [CrashReporter] sends it on the next start.
 * Nothing here can throw: a log must not crash the app it describes. (The old app's util/Logger, cut down.)
 */
object AppLog {
    private const val FILE = "app-log.txt"
    private const val FILE_OLD = "app-log.1.txt"
    private const val MARKER = "crash-pending.txt" // written by a crash, read and removed on the next start
    private const val MAX_BYTES = 96 * 1024

    private val lock = Any()
    private val stamp = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSSZ", Locale.US)
    private val writer = Executors.newSingleThreadExecutor { task -> Thread(task, "app-log").apply { isDaemon = true } }

    @Volatile private var dir: File? = null
    @Volatile private var handlerInstalled = false

    /** Called first thing at process start. Lines logged before it are lost. */
    fun start(context: Context) {
        open(File(context.applicationContext.filesDir, "support"))
        if (!handlerInstalled) {
            handlerInstalled = true
            val previous = Thread.getDefaultUncaughtExceptionHandler()
            Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
                runCatching { writeCrash(thread, throwable) }
                previous?.uncaughtException(thread, throwable)
            }
        }
        line("App", "start ${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE}) on ${Build.MANUFACTURER} ${Build.MODEL}, Android ${Build.VERSION.RELEASE}")
    }

    internal fun open(directory: File) {
        dir = directory.apply { runCatching { mkdirs() } }
    }

    fun line(tag: String, message: String) {
        val d = dir ?: return
        val safe = safe(message, SupportClient.knownSecrets())
        // The file is written on one background thread: storage on a TV stick can take its time, callers are on the main thread
        runCatching { writer.execute { synchronized(lock) { runCatching { append(d, tag, safe) } } } }
    }

    /** A failure the player already handles (see logFailure in Xtream.kt): what was being done and the kind of error. */
    fun failure(what: String, e: Throwable?) {
        if (e != null) line("Fail", "$what: ${e.javaClass.simpleName}: ${e.message.orEmpty()}")
    }

    /** One log entry as it may be stored: no URL, no credential, no control characters, bounded. */
    internal fun safe(text: String, secrets: List<String>, max: Int = 4_000): String = SupportPayloadPolicy.sanitize(text, secrets).take(max)

    /** The newest [maxChars] of the log, whole lines only. Blocking: not for the main thread. */
    fun recentText(maxChars: Int = 128_000): String {
        val d = dir ?: return ""
        runCatching { writer.submit { }.get(2, TimeUnit.SECONDS) } // lines still waiting are written first
        return synchronized(lock) {
            runCatching {
                val all = listOf(FILE_OLD, FILE).joinToString("") { name -> File(d, name).takeIf { it.exists() }?.readText().orEmpty() }
                if (all.length <= maxChars) all else all.takeLast(maxChars).substringAfter('\n', "")
            }.getOrDefault("")
        }
    }

    /** Caller holds [lock]. */
    private fun append(d: File, tag: String, text: String) {
        val file = File(d, FILE)
        if (file.length() > MAX_BYTES) {
            val old = File(d, FILE_OLD)
            old.delete()
            file.renameTo(old)
        }
        FileWriter(file, true).use { it.append(stamp.format(Date())).append(' ').append(tag).append(": ").append(text).append('\n') }
    }

    /**
     * A dying process cannot count on the writer thread: the stack trace and the marker are written here, on the
     * crashing thread. Waiting for the disk does not matter any more.
     */
    private fun writeCrash(thread: Thread, throwable: Throwable) {
        val d = dir ?: return
        val secrets = SupportClient.knownSecrets()
        val stack = safe(Log.getStackTraceString(throwable), secrets, 12_000)
        synchronized(lock) {
            runCatching { append(d, "FATAL", "Uncaught exception on thread '${thread.name}'\n$stack") }
            runCatching {
                File(d, MARKER).writeText("${System.currentTimeMillis()}\n" + safe("${throwable.javaClass.name}: ${throwable.message.orEmpty()}", secrets).take(500))
            }
        }
    }

    /** The marker of a crash in the last run ("<time in ms>\n<what>"), or null. */
    internal fun crashSummary(): String? {
        val d = dir ?: return null
        return synchronized(lock) { runCatching { File(d, MARKER).takeIf { it.exists() }?.readText() }.getOrNull() }
    }

    internal fun clearCrash() {
        val d = dir ?: return
        synchronized(lock) { runCatching { File(d, MARKER).delete() } }
    }
}

/** How often a crash report may be tried: a desk that keeps refusing one report must not be asked on every start for ever. */
internal object CrashReportRetryPolicy {
    const val MAX_ATTEMPTS = 3

    /** Uploads per device per day: a crash loop must not use up the report budget all devices share at the desk. */
    const val MAX_UPLOADS_PER_DAY = 4
    const val DAY_MS = 24L * 60L * 60L * 1_000L

    /** True when a report that already failed [attempts] times may be sent again. */
    fun shouldAttempt(attempts: Int): Boolean = attempts in 0 until MAX_ATTEMPTS

    /** Upload times of the last day; a clock that was set back cannot keep an old entry alive. */
    fun recentUploads(sentAtMs: List<Long>, nowMs: Long): List<Long> = sentAtMs.filter { it in (nowMs - DAY_MS + 1)..nowMs }

    /** Only exits the system itself calls a crash; being closed by the viewer or for memory is no report. */
    fun osExitKind(reason: Int): String? = when (reason) {
        ApplicationExitInfo.REASON_CRASH_NATIVE -> "native_crash"
        ApplicationExitInfo.REASON_ANR -> "anr"
        else -> null
    }
}

/**
 * Sends a crash to the support desk on the NEXT start, as a diagnostic report: a dying process cannot upload reliably.
 * A crash in native code or a frozen app (ANR) never reaches the exception handler, so on Android 11 and later the
 * system's list of process exits is read as well. No one has to do anything, nothing blocks the start, nothing throws.
 * (The old app's util/CrashReporter; file and preference names are kept, so a report it left behind still goes out.)
 */
object CrashReporter {
    /**
     * The report as taken on the first start after the crash (what happened, the log at that moment) plus the number of
     * tries. Frozen, so every retry sends the same bytes and the desk files it once.
     */
    private const val REPORT_FILE = "crash-report-pending.json"

    /** The same for a native crash or ANR from the system's exit list. */
    private const val EXIT_REPORT_FILE = "exit-report-pending.json"
    private const val KEY_ATTEMPTS = "uploadAttempts"
    private const val KEY_KIND = "kind"
    private const val PREFS = "crash_reporter"
    private const val KEY_SENT_AT = "sent_at"
    private const val KEY_LAST_EXIT_TS = "last_exit_ts"

    /** Safe to call on every start. The marker is used up at once; the frozen report is tried at most three times. */
    fun uploadPendingIfAny(context: Context) {
        val app = context.applicationContext
        Thread {
            if (AppLog.crashSummary() != null) {
                runCatching { freezePendingCrash(app) }.onFailure { AppLog.failure("crash report capture", it) }
                AppLog.clearCrash()
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                runCatching { freezeSystemExit(app) }.onFailure { AppLog.failure("exit report capture", it) }
            }
            for (name in listOf(REPORT_FILE, EXIT_REPORT_FILE)) {
                runCatching { uploadFrozen(app, File(app.filesDir, name)) }.onFailure { AppLog.failure("crash upload", it) }
            }
        }.apply {
            isDaemon = true
            name = "crash-upload"
            start()
        }
    }

    private fun prefs(context: Context) = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    private fun freezePendingCrash(context: Context) {
        val parts = AppLog.crashSummary().orEmpty().split('\n', limit = 2)
        // A newer crash replaces an older frozen report that never got through.
        writeReport(File(context.filesDir, REPORT_FILE), report("crash", parts.getOrNull(0)?.trim()?.toLongOrNull(), parts.getOrNull(1)?.trim().orEmpty()))
    }

    /**
     * A native crash (a decoder) or an ANR of the last run, as the system recorded it. Each exit is reported once: the
     * newest exit time seen is stored before the upload, so a failure here cannot loop.
     */
    @RequiresApi(Build.VERSION_CODES.R)
    private fun freezeSystemExit(context: Context) {
        val prefs = prefs(context)
        val lastSeen = prefs.getLong(KEY_LAST_EXIT_TS, 0L)
        val exits = context.getSystemService(ActivityManager::class.java).getHistoricalProcessExitReasons(context.packageName, 0, 8)
        val newest = exits.maxOfOrNull { it.timestamp } ?: return
        if (newest <= lastSeen) return
        prefs.edit { putLong(KEY_LAST_EXIT_TS, newest) }
        // First start with this code: every stored exit is older history, not a new event.
        if (lastSeen == 0L) return
        // An exit from before the last update was a crash of the version that is gone, not of this one.
        val updatedAt = runCatching { context.packageManager.getPackageInfo(context.packageName, 0).lastUpdateTime }.getOrDefault(0L)
        val exit = exits.filter { it.timestamp > lastSeen && it.timestamp > updatedAt }
            .firstOrNull { CrashReportRetryPolicy.osExitKind(it.reason) != null } ?: return
        val message = buildString {
            append(exit.description.orEmpty().take(300))
            append(" process=").append(exit.processName)
            append(" importance=").append(exit.importance)
            append(" status=").append(exit.status)
            append(" pssKb=").append(exit.pss).append(" rssKb=").append(exit.rss)
        }
        writeReport(File(context.filesDir, EXIT_REPORT_FILE), report(CrashReportRetryPolicy.osExitKind(exit.reason).orEmpty(), exit.timestamp, message))
    }

    private fun report(kind: String, occurredAtMillis: Long?, message: String) = JSONObject().apply {
        put(KEY_KIND, kind)
        put("appVersion", BuildConfig.VERSION_NAME)
        put("versionCode", BuildConfig.VERSION_CODE)
        if (occurredAtMillis != null) put("occurredAt", iso(occurredAtMillis))
        put("message", message)
        put("log", AppLog.recentText())
        put(KEY_ATTEMPTS, 0)
    }

    private fun writeReport(target: File, json: JSONObject) {
        val tmp = File(target.parentFile, "${target.name}.tmp")
        tmp.writeText(json.toString())
        if (!tmp.renameTo(target)) {
            target.writeText(json.toString())
            tmp.delete()
        }
    }

    private fun sentAt(context: Context): List<Long> = runCatching {
        val array = JSONArray(prefs(context).getString(KEY_SENT_AT, "[]"))
        List(array.length()) { array.getLong(it) }
    }.getOrDefault(emptyList())

    private fun uploadFrozen(context: Context, file: File) {
        if (!file.exists()) return
        val json = runCatching { JSONObject(file.readText()) }.getOrNull()
        if (json == null) {
            file.delete()
            return
        }
        val attempts = json.optInt(KEY_ATTEMPTS, 0)
        if (!CrashReportRetryPolicy.shouldAttempt(attempts)) {
            AppLog.line("Crash", "report dropped after $attempts failed uploads")
            file.delete()
            return
        }
        val now = System.currentTimeMillis()
        val sent = CrashReportRetryPolicy.recentUploads(sentAt(context), now)
        if (sent.size >= CrashReportRetryPolicy.MAX_UPLOADS_PER_DAY) {
            // Over the day's budget: the report stays frozen for a later start.
            AppLog.line("Crash", "report held: ${sent.size} reports already sent today")
            return
        }
        // The try is counted BEFORE the network call, so a crash in the middle of an upload cannot stop the counter.
        json.put(KEY_ATTEMPTS, attempts + 1)
        writeReport(file, json)

        // The desk takes 5000 characters of message; the stack trace is in the log as well, so the end of a long one can go.
        val message = buildString {
            append("Otomatik rapor: ").append(json.optString(KEY_KIND, "crash"))
            append("\nSürüm ").append(json.optString("appVersion"))
            append(" (").append(json.optInt("versionCode")).append(")")
            json.optString("occurredAt").takeIf { it.isNotEmpty() }?.let { append(" · ").append(it) }
            append('\n').append(json.optString("message"))
        }.take(4_000)
        // This is the crash-upload thread, so waiting here is fine.
        val result = runBlocking { SupportClient.uploadDiagnostic(context, message, json.optString("log")) }
        if (result is SupportResult.Success) {
            file.delete()
            prefs(context).edit { putString(KEY_SENT_AT, JSONArray(sent + now).toString()) }
        }
    }

    private fun iso(millis: Long): String =
        SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US).apply { timeZone = TimeZone.getTimeZone("UTC") }.format(Date(millis))
}
