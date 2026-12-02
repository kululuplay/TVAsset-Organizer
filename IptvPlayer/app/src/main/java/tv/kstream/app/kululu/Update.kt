package tv.kstream.app.kululu

import android.annotation.SuppressLint
import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.StatFs
import android.os.SystemClock
import android.provider.Settings
import androidx.core.content.FileProvider
import androidx.core.content.edit
import androidx.core.net.toUri
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.Callback
import okhttp3.ConnectionSpec
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import tv.kstream.app.BuildConfig
import tv.kstream.app.logFailure
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * The device side of the in-app updater: asks GitHub, downloads, checks the file and hands it to the system installer.
 * The player this app is copied from has no updater; without one, nobody who takes the update from the old Kululu IPTV
 * app would ever get another. Every decision is in UpdatePolicy.kt. The screens are in UpdateUi.kt.
 */
object Updater {
    private const val PREFS = "kululu_update"

    /** cacheDir/updates and its twins on shared storage: the paths of res/xml/file_paths.xml, also used by the old app. */
    const val DIR = "updates"
    private const val POLICY_CACHE_WINDOW_MS = 5L * 60L * 1_000L
    private const val AUTO_CHECK_EVERY_MS = 6L * 60L * 60L * 1_000L

    private val http: OkHttpClient by lazy { updateHttpClient() }

    private fun prefs(ctx: Context) = ctx.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    /** Looks for a release this device may have. Never throws, except to pass a cancellation on. */
    suspend fun check(ctx: Context): UpdateResult = withContext(Dispatchers.IO) {
        try {
            purge(ctx)
            val request = Request.Builder().url(UpdateConfig.RELEASES_API)
                .header("Accept", "application/vnd.github+json").header("X-GitHub-Api-Version", "2022-11-28").build()
            val list = http.newCall(request).awaitText()
            val published = if (list.isSuccessful) list.body?.let(UpdateReleases::published).orEmpty() else emptyList()
            if (published.isEmpty()) return@withContext UpdateResult.Failed
            val installable = UpdateCandidatePolicy.installable(published, Build.VERSION.SDK_INT)
            val candidate = UpdateReleases.candidate(installable, BuildConfig.VERSION_NAME) ?: return@withContext UpdateResult.UpToDate
            UpdateReleases.afterGate(installable, candidate, BuildConfig.VERSION_NAME, gate(ctx, candidate.versionName))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logFailure("update check", e)
            UpdateResult.Failed
        }
    }

    /** Fails closed: whatever goes wrong while the policy is read, the candidate is held. */
    private suspend fun gate(ctx: Context, candidate: String): UpdateRolloutGatePolicy.Outcome = try {
        // The file comes through a cache; a new address every five minutes keeps a pause from arriving late.
        val slot = System.currentTimeMillis() / POLICY_CACHE_WINDOW_MS
        val request = Request.Builder().url("${UpdateConfig.ROLLOUT_POLICY_URL}?candidate=$candidate&slot=$slot")
            .header("Accept", "application/json").header("Cache-Control", "no-cache").build()
        val answer = http.newCall(request).awaitText()
        UpdateRolloutGatePolicy.decide(answer.code, answer.body, candidate, deviceId(ctx))
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        logFailure("update policy", e)
        UpdateRolloutGatePolicy.Outcome.Hold(null)
    }

    /** One random id per installation. It only places the device in a rollout below 100 % and is never sent anywhere. */
    private fun deviceId(ctx: Context): String {
        val p = prefs(ctx)
        return p.getString("device_id", null) ?: UUID.randomUUID().toString().also { id -> p.edit { putString("device_id", id) } }
    }

    // The home screen asks GitHub when it appears, but not on every return to it: unsigned requests are limited to 60 an
    // hour per address. A failed check does not count, so the next visit tries again.
    private var nextAutoCheck = 0L
    fun autoCheckDue(): Boolean = SystemClock.elapsedRealtime() >= nextAutoCheck
    fun autoCheckDone() { nextAutoCheck = SystemClock.elapsedRealtime() + AUTO_CHECK_EVERY_MS }

    /** Whether the home screen may ask about [info] now; "Later" keeps a version quiet for a day. */
    fun mayPrompt(ctx: Context, info: UpdateInfo): Boolean {
        val p = prefs(ctx)
        val dismissal = p.getString("dismissed_version", null)?.let { UpdatePromptPolicy.Dismissal(it, p.getLong("dismissed_at", 0L)) }
        return UpdatePromptPolicy.shouldPrompt(info, Build.VERSION.SDK_INT, dismissal, System.currentTimeMillis())
    }

    fun recordLater(ctx: Context, versionName: String) {
        prefs(ctx).edit { putString("dismissed_version", versionName).putLong("dismissed_at", System.currentTimeMillis()) }
    }

    /**
     * Room for the download plus what [ApkInstallPolicy] asks for once it is there, looked at before tens of megabytes
     * are fetched for nothing. Not in the old app, which only found out afterwards.
     */
    fun hasRoom(ctx: Context, info: UpdateInfo): Boolean =
        info.apkSize <= 0L || runCatching { StatFs(ctx.cacheDir.path).availableBytes >= info.apkSize * 3L }.getOrDefault(true)

    /**
     * Streams the release's APK into the app's private cache and returns it with the size it must have. Private and not
     * shared storage: there another app could swap the file between the check and the installer. Throws when the
     * download fails; a partial file is removed. [onProgress] is called on a background thread.
     */
    suspend fun download(ctx: Context, info: UpdateInfo, onProgress: (done: Long, total: Long) -> Unit): Pair<File, Long> {
        val url = info.apkUrl ?: throw IOException("the release has no APK")
        val file = withContext(Dispatchers.IO) {
            purge(ctx)
            File(File(ctx.cacheDir, DIR).apply { mkdirs() }, "update-${System.currentTimeMillis()}.apk")
        }
        val request = Request.Builder().url(url).header("Accept", "application/octet-stream").build()
        val expected = http.newCall(request).await { answer ->
            try {
                if (!answer.isSuccessful) throw IOException("HTTP ${answer.code}")
                val body = answer.body ?: throw IOException("no content")
                val total = info.apkSize.takeIf { it > 0L } ?: body.contentLength()
                FileOutputStream(file).use { out ->
                    val input = body.byteStream()
                    val buffer = ByteArray(64 * 1024)
                    var done = 0L
                    var shown = 0L
                    while (true) {
                        val n = input.read(buffer)
                        if (n < 0) break
                        out.write(buffer, 0, n)
                        done += n
                        val now = SystemClock.elapsedRealtime()
                        if (now - shown >= 200) { shown = now; onProgress(done, total) }
                    }
                    out.flush()
                    runCatching { out.fd.sync() } // on the disk before the system reads it
                }
                // A clean end can still be a cut-off or replaced answer. The file stays for the validator, which names the fault.
                total
            } catch (e: Exception) {
                file.delete()
                throw e
            }
        }
        return file to expected
    }

    /**
     * Removes update files of earlier runs, those the old app left included (same folders). Each is tens of megabytes
     * on a stick with little room, and nothing reads one again: a new attempt downloads anew.
     */
    private fun purge(ctx: Context) {
        runCatching {
            listOfNotNull(File(ctx.cacheDir, DIR), ctx.externalCacheDir?.let { File(it, DIR) }, ctx.externalCacheDir, ctx.getExternalFilesDir(null))
                .forEach { dir -> dir.listFiles { f -> f.name.startsWith("update-") && f.name.endsWith(".apk") }?.forEach { it.delete() } }
        }
    }
}

/**
 * The updater's own client. HTTPS only: without the clear-text spec OkHttp refuses every http address before it
 * connects, a redirect to one included. Android 6 ignores res/xml/network_security_config.xml, so the rule cannot live
 * there alone.
 */
internal fun updateHttpClient(): OkHttpClient = OkHttpClient.Builder()
    .connectTimeout(15, TimeUnit.SECONDS)
    .readTimeout(20, TimeUnit.SECONDS)
    .connectionSpecs(listOf(ConnectionSpec.MODERN_TLS))
    .build()

internal data class UpdateHttpResponse(val code: Int, val body: String?) {
    val isSuccessful: Boolean get() = code in 200..299
}

internal suspend fun Call.awaitText(): UpdateHttpResponse = await { UpdateHttpResponse(it.code, it.body?.string()) }

/**
 * Runs the request and [read]s its answer on OkHttp's own thread. Cancelling the coroutine cancels the call, which also
 * breaks off a read that is under way: closing the dialog stops the download. An answer that arrives after that is
 * closed unread.
 */
internal suspend fun <T> Call.await(read: (Response) -> T): T = suspendCancellableCoroutine { continuation ->
    continuation.invokeOnCancellation { cancel() }
    enqueue(object : Callback {
        override fun onFailure(call: Call, e: IOException) {
            if (continuation.isActive) continuation.resumeWithException(e)
        }

        override fun onResponse(call: Call, response: Response) {
            if (!continuation.isActive) return response.close()
            try {
                val result = response.use(read)
                if (continuation.isActive) continuation.resume(result)
            } catch (e: Exception) {
                if (continuation.isActive) continuation.resumeWithException(e)
            }
        }
    })
}

/** Why a downloaded file is not handed to the installer. [requiredAndroidApi] comes with [ApkValidationFailure.INCOMPATIBLE_ANDROID]. */
data class ApkRejection(val failure: ApkValidationFailure, val requiredAndroidApi: Int? = null)

/** Collects the facts about a downloaded file for [ApkInstallPolicy], before any installer of a TV maker sees it. */
object ApkInstallValidator {
    /** null: the file may be installed. Reads the whole file, so call it off the main thread. */
    @Suppress("DEPRECATION")
    fun validate(context: Context, file: File, expectedSize: Long, expectedSha256: String?, releaseMinAndroidApi: Int?): ApkRejection? {
        if (!file.isFile || file.length() <= 0L) return ApkRejection(ApkValidationFailure.MISSING)
        if (expectedSize > 0L && file.length() != expectedSize) return ApkRejection(ApkValidationFailure.INCOMPLETE)
        val digestVerified = !expectedSha256.isNullOrBlank()
        if (digestVerified) {
            val expected = ApkIntegrityPolicy.normalizeSha256(expectedSha256)
            if (expected == null || runCatching { file.sha256() }.getOrNull() != expected) return ApkRejection(ApkValidationFailure.CHECKSUM_MISMATCH)
        }

        val packages = context.packageManager
        val archive = withSigners { flags -> packages.getPackageArchiveInfo(file.absolutePath, flags) }
        val installed = withSigners { flags -> packages.getPackageInfo(context.packageName, flags) }
        val archiveMinSdk = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) archive?.applicationInfo?.minSdkVersion?.takeIf { it > 0 } else null
        val failure = ApkInstallPolicy.evaluate(
            fileSize = file.length(),
            expectedSize = expectedSize,
            availableBytes = runCatching { StatFs(file.parentFile?.absolutePath ?: file.absolutePath).availableBytes }.getOrDefault(-1L),
            packageMatches = archive?.packageName?.let { it == context.packageName },
            archiveVersionCode = archive?.versionCodeCompat(),
            installedVersionCode = installed?.versionCodeCompat(),
            archiveSigners = archive?.signerDigests(),
            installedSigners = installed?.signerDigests(),
            artifactDigestVerified = digestVerified,
            archiveMinSdk = archiveMinSdk,
            releaseMinSdk = releaseMinAndroidApi,
            deviceSdkInt = Build.VERSION.SDK_INT,
        ) ?: return null
        return ApkRejection(failure, (archiveMinSdk ?: releaseMinAndroidApi).takeIf { failure == ApkValidationFailure.INCOMPATIBLE_ANDROID })
    }

    /**
     * Package data with certificates. Asked a second time with the old flag alone where the first answer has none: some
     * firmware only fills them in that way. The certificates are then compared as whole sets, never one taken on trust.
     */
    @Suppress("DEPRECATION")
    private fun withSigners(query: (flags: Int) -> PackageInfo?): PackageInfo? {
        val primary = runCatching { query(ApkPackageInfoQueryPolicy.signingFlags(Build.VERSION.SDK_INT)) }.getOrNull()
        if (primary != null && primary.signerDigests().isNotEmpty()) return primary
        return runCatching { query(PackageManager.GET_SIGNATURES) }.getOrNull() ?: primary
    }

    @Suppress("DEPRECATION")
    private fun PackageInfo.versionCodeCompat(): Long = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) longVersionCode else versionCode.toLong()

    @Suppress("DEPRECATION")
    private fun PackageInfo.signerDigests(): Set<String> {
        val modern = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            runCatching {
                signingInfo?.let { if (it.hasMultipleSigners()) it.apkContentsSigners else it.signingCertificateHistory }
            }.getOrNull().orEmpty()
        } else {
            emptyArray()
        }
        return (modern.takeIf { it.isNotEmpty() } ?: signatures.orEmpty())
            .mapTo(linkedSetOf()) { MessageDigest.getInstance("SHA-256").digest(it.toByteArray()).hex() }
    }

    private fun File.sha256(): String {
        val digest = MessageDigest.getInstance("SHA-256")
        inputStream().use { input ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val n = input.read(buffer)
                if (n < 0) break
                digest.update(buffer, 0, n)
            }
        }
        return digest.digest().hex()
    }

    private fun ByteArray.hex(): String = joinToString("") { "%02x".format(it) }
}

/** Hands a checked file to the system installer, and knows whether the device lets this app do that. */
object ApkInstaller {
    private const val MIME_APK = "application/vnd.android.package-archive"

    /** From Android 8 on the viewer has to allow "install unknown apps" for this app once. */
    fun canRequestInstall(context: Context): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.O || context.packageManager.canRequestPackageInstalls()

    /** Opens the system page with that switch. False when the device has no such page. */
    fun openInstallPermissionSettings(context: Context): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return false
        val list = Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        // This app's own switch first; firmware that does not know that page may still have the list of all apps.
        return listOf(Intent(list).setData("package:${context.packageName}".toUri()), list)
            .any { runCatching { context.startActivity(it) }.isSuccess }
    }

    /** Opens the installer for [file]. False when none could be started. */
    fun install(context: Context, file: File): Boolean = runCatching {
        val legacy = ApkInstallerUriPolicy.useFileUri(Build.VERSION.SDK_INT)
        val uri = if (legacy) Uri.fromFile(stageForLegacyInstaller(context, file))
        else FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)

        // ACTION_INSTALL_PACKAGE is the installer's own door; where nothing answers it, the plain "view this file" does.
        @Suppress("DEPRECATION")
        val install = installerIntent(Intent.ACTION_INSTALL_PACKAGE, uri, legacy)
        val view = installerIntent(Intent.ACTION_VIEW, uri, legacy)
        val installHandlers = handlers(context.packageManager, install)
        if (!legacy) {
            (ApkInstallerUriPolicy.KNOWN_INSTALLER_PACKAGES + installHandlers + handlers(context.packageManager, view)).forEach { pkg ->
                runCatching { context.grantUriPermission(pkg, uri, Intent.FLAG_GRANT_READ_URI_PERMISSION) }
            }
        }
        context.startActivity(if (installHandlers.isNotEmpty()) install else view)
        true
    }.getOrDefault(false)

    private fun installerIntent(action: String, uri: Uri, legacy: Boolean): Intent = Intent(action).apply {
        setDataAndType(uri, MIME_APK)
        putExtra(Intent.EXTRA_NOT_UNKNOWN_SOURCE, true)
        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if (!legacy) {
            // Several Fire TV and Android TV installers read the file only when its address is in the clip data as well.
            clipData = ClipData.newRawUri("Kululu IPTV update", uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
    }

    /** Asked with and without the default-only filter: firmware that routes through a chooser hides the real installer from one of them. */
    @Suppress("DEPRECATION")
    private fun handlers(packages: PackageManager, intent: Intent): Set<String> =
        listOf(PackageManager.MATCH_DEFAULT_ONLY, 0).flatMapTo(linkedSetOf()) { flags ->
            runCatching { packages.queryIntentActivities(intent, flags).mapNotNull { it.activityInfo?.packageName } }.getOrDefault(emptyList())
        }

    /**
     * Android 6 only (file:// address): the installer runs as another user and may not reach this app's private cache.
     * The checked file is copied to the app's folder on shared storage where there is one and made readable for
     * everyone; the folders above it get the pass-through bit, never the read bit, so they stay unlistable. From
     * Android 7 on the FileProvider is used and no file mode is touched: a mode set here would outlive the update.
     */
    @SuppressLint("SetWorldReadable")
    private fun stageForLegacyInstaller(context: Context, source: File): File {
        val root = runCatching { context.externalCacheDir ?: context.getExternalFilesDir(null) }.getOrNull()
        val staged = root?.let { File(it, Updater.DIR) }?.takeIf { it.isDirectory || it.mkdirs() }?.let { File(it, source.name) }
        val target = staged?.takeIf {
            runCatching { source.copyTo(it, overwrite = true); it.length() == source.length() }.getOrDefault(false)
        } ?: source
        runCatching {
            target.setReadable(true, false)
            generateSequence(target.parentFile) { it.parentFile }.take(4).forEach { it.setExecutable(true, false) }
        }
        return target
    }
}
