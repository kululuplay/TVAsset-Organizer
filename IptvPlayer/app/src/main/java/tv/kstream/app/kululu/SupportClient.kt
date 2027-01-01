package tv.kstream.app.kululu

import android.annotation.SuppressLint
import android.content.Context
import android.content.SharedPreferences
import android.os.Build
import android.util.Base64
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Call
import okhttp3.Callback
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.json.JSONArray
import org.json.JSONObject
import tv.kstream.app.BuildConfig
import tv.kstream.app.R
import tv.kstream.app.Store
import java.io.IOException
import java.io.InterruptedIOException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.security.KeyStore
import java.security.SecureRandom
import java.security.cert.CertificateException
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.util.UUID
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLException
import javax.net.ssl.SSLSocketFactory
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509TrustManager
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * The connection to the owner's support desk (support-desk/ on the server side): requests and complaints, diagnostic
 * reports, playback problems and playback measurements. Same wire contract and same stored identity as the old Kululu
 * app (util/SupportClient there), so an updated installation is the same device to the desk.
 *
 * Each installation has its own random id and secret; no key is shared between devices. The account's user name is
 * sent as "account", so the desk can show whose device this is; the password and every URL are removed before anything
 * is sent, and so is the user name wherever else it appears (messages, logs, titles). Redirects are off, so the bearer
 * token cannot be led to another host. All disk, crypto and network work runs on IO, and cancelling the caller cancels
 * the HTTP call.
 */
object SupportClient {
    private const val BASE_URL = "https://212.95.41.130:8443"
    private const val PREFS = "support_installation_v1"
    private const val MAX_RESPONSE_BYTES = 256 * 1024L
    private const val MAX_PENDING_IDS = 256
    private const val PENDING_PREFIX = "pending_"
    private const val RECEIPT_PREFIX = "receipt_"
    private const val MAX_CACHED_RECEIPTS = 100
    private val jsonMediaType = "application/json; charset=utf-8".toMediaType()
    private val prefsLock = Any()
    private val registrationMutex = Mutex()
    @Volatile private var client: OkHttpClient? = null

    /** The code the desk lists this device under. The secret that goes with it never leaves this object. */
    suspend fun installationId(context: Context): String = withContext(Dispatchers.IO) {
        installation(preferences(context.applicationContext)).id
    }

    /** True once the desk knows this installation. Before that it cannot have requests, so there is nothing to ask for. */
    fun registered(context: Context): Boolean = preferences(context.applicationContext).getBoolean("registered", false)

    /** [acknowledgedId] is set only when the desk confirmed exactly this sample; [rejected] means it will never take it. */
    data class PlaybackUploadResult(val acknowledgedId: String? = null, val rejected: Boolean = false)

    /** One envelope of playback measurements. Cancelling leaves the caller's queue as it was. */
    suspend fun uploadPlayback(context: Context, sampleId: String, body: String): PlaybackUploadResult =
        withContext(Dispatchers.IO) {
            if (body.toByteArray(Charsets.UTF_8).size > 32 * 1024) return@withContext PlaybackUploadResult(rejected = true)
            try {
                withTimeoutOrNull(25_000L) {
                    val app = context.applicationContext
                    val prefs = preferences(app)
                    val response = authorized(app, prefs, installation(prefs)) {
                        Request.Builder().url("$BASE_URL/api/v1/playback").post(body.toRequestBody(jsonMediaType))
                    }
                    if (response.opt("ok") == true && response.opt("ackedSampleId") == sampleId) {
                        PlaybackUploadResult(acknowledgedId = sampleId)
                    } else {
                        PlaybackUploadResult()
                    }
                } ?: PlaybackUploadResult()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: SupportFailure) {
                PlaybackUploadResult(rejected = error.reason.httpStatus in setOf(400, 413, 422))
            } catch (_: Exception) {
                PlaybackUploadResult()
            }
        }

    /** What is removed from the titles and log lines of a measurement: the account's user name and password. */
    fun playbackSecrets(): List<String> = knownSecrets()

    /** A report with the app's log. [message] at most 5000 characters; the log is cut to its newest 128 KiB. */
    suspend fun uploadDiagnostic(context: Context, message: String, log: String, metadata: Map<String, Any?> = emptyMap()): SupportResult =
        send(context, "diagnostic", message, log, metadata)

    /** "This is not playing well", sent by the viewer from a player. A title and linked measurement ids, never a log. */
    suspend fun uploadPlaybackProblem(context: Context, issue: String, label: String, metadata: Map<String, Any?>): SupportResult =
        withContext(Dispatchers.IO) {
            send(context, "diagnostic", "$issue\n${SupportPayloadPolicy.playbackLabel(label, knownSecrets())}", null, metadata)
        }

    /** A request or complaint. [type]: channel, movie, series or complaint. */
    suspend fun sendRequest(context: Context, type: String, message: String): SupportResult =
        send(context, type, message, null, emptyMap())

    private suspend fun send(context: Context, type: String, message: String, log: String?, metadata: Map<String, Any?>): SupportResult =
        withContext(Dispatchers.IO) {
            val result = try {
                withTimeoutOrNull(65_000L) {
                    val app = context.applicationContext
                    val payload = SupportPayloadPolicy.prepare(type, message, log, deviceMetadata() + metadata, knownSecrets())
                        ?: return@withTimeoutOrNull SupportResult.Failure(SupportFailureKind.INVALID_INPUT)
                    val prefs = preferences(app)
                    val fingerprint = payload.fingerprint()
                    // The screen can go away after the desk said yes and before the viewer saw it. Sending the same
                    // payload again then finds the receipt instead of opening a second ticket.
                    cachedReceipt(prefs, fingerprint)?.let { return@withTimeoutOrNull it }
                    val installation = installation(prefs)
                    // Stored before the first POST: a timeout, a cancel or an unreadable answer keeps the SAME request id
                    // for the next try, also after the app was closed, and the desk answers a known id with its ticket.
                    val requestId = pendingRequestId(prefs, fingerprint)
                    val body = JSONObject().apply {
                        put("requestId", requestId)
                        put("type", payload.type)
                        put("message", payload.message)
                        if (payload.log != null) put("log", payload.log)
                        put("metadata", JSONObject(payload.metadata))
                    }
                    val response = authorized(app, prefs, installation) {
                        Request.Builder().url("$BASE_URL/api/v1/tickets").post(body.toString().toRequestBody(jsonMediaType))
                    }
                    val receipt = SupportPayloadPolicy.receipt(response.opt("ok"), response.opt("id"), response.opt("code"))
                        ?: return@withTimeoutOrNull SupportResult.Failure(SupportFailureKind.INVALID_RESPONSE)
                    rememberReceipt(prefs, fingerprint, requestId, receipt)
                    receipt
                } ?: SupportResult.Failure(SupportFailureKind.TIMEOUT)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                failure(error)
            }
            AppLog.line("Support", "$type: " + if (result is SupportResult.Failure) "${result.kind} ${result.httpStatus ?: ""}" else "sent")
            result
        }

    sealed interface Requests {
        data class Loaded(val items: List<SupportRequest>) : Requests
        data class Failed(val reason: SupportResult.Failure) : Requests
    }

    /** This installation's own requests and complaints, newest first, at most twenty. Reports are not in the list. */
    suspend fun requests(context: Context): Requests = withContext(Dispatchers.IO) {
        try {
            withTimeoutOrNull(65_000L) {
                val app = context.applicationContext
                val prefs = preferences(app)
                // An installation the desk has never seen has no requests: nothing is registered just to look.
                if (!prefs.getBoolean("registered", false)) return@withTimeoutOrNull Requests.Loaded(emptyList())
                val response = authorized(app, prefs, installation(prefs)) { Request.Builder().url("$BASE_URL/api/v1/tickets").get() }
                SupportRequests.parse(response)?.let { Requests.Loaded(it) }
                    ?: Requests.Failed(SupportResult.Failure(SupportFailureKind.INVALID_RESPONSE))
            } ?: Requests.Failed(SupportResult.Failure(SupportFailureKind.TIMEOUT))
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            Requests.Failed(failure(error))
        }
    }

    /** Tells the desk the viewer has seen that these requests are done. At most twenty ids; false when it did not arrive. */
    suspend fun acknowledge(context: Context, ids: List<Long>): Boolean = withContext(Dispatchers.IO) {
        val safeIds = ids.filter { it > 0L }.distinct().take(20)
        if (safeIds.isEmpty()) return@withContext true
        try {
            withTimeoutOrNull(30_000L) {
                val app = context.applicationContext
                val prefs = preferences(app)
                val body = JSONObject().put("ids", JSONArray(safeIds)).toString()
                authorized(app, prefs, installation(prefs)) {
                    Request.Builder().url("$BASE_URL/api/v1/tickets/ack").post(body.toRequestBody(jsonMediaType))
                }
                true
            } ?: false
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            false
        }
    }

    private suspend fun authorized(app: Context, prefs: SharedPreferences, installation: Installation, request: () -> Request.Builder): JSONObject {
        register(app, prefs, installation, force = false)
        fun build() = request().header("Authorization", "Bearer ${installation.id}.${installation.secret}")
            .header("Accept", "application/json").build()
        var response = execute(httpClient(app), build())
        // A desk whose database was reset has forgotten this installation. Register once more with the same identity
        // and try once more with the same request. No other error is retried here.
        if (response.status == 401) {
            register(app, prefs, installation, force = true)
            response = execute(httpClient(app), build())
        }
        return checkedJson(response)
    }

    private suspend fun register(app: Context, prefs: SharedPreferences, installation: Installation, force: Boolean): Unit =
        registrationMutex.withLock {
            if (!force && prefs.getBoolean("registered", false)) return@withLock
            val payload = JSONObject().put("installationId", installation.id).put("secret", installation.secret)
            val response = execute(
                httpClient(app),
                Request.Builder().url("$BASE_URL/api/v1/installations").header("Accept", "application/json")
                    .post(payload.toString().toRequestBody(jsonMediaType)).build(),
            )
            checkedJson(response)
            if (!prefs.store { putBoolean("registered", true) }) throw StorageFailure()
        }

    private fun preferences(app: Context): SharedPreferences = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    /** Writes at once and says whether it reached the disk. The KTX edit { } cannot say that, and a send depends on it. */
    @SuppressLint("ApplySharedPref", "UseKtx")
    private fun SharedPreferences.store(change: SharedPreferences.Editor.() -> Unit): Boolean = edit().apply(change).commit()

    private class Installation(val id: String, val secret: String)

    /** The stored identity; a new one on a fresh installation. A damaged one is an error, never silently replaced. */
    private fun installation(prefs: SharedPreferences): Installation = synchronized(prefsLock) {
        val id = prefs.getString("id", null)
        val secret = prefs.getString("secret", null)
        if (id != null || secret != null) {
            if (id == null || secret == null ||
                !Regex("[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}").matches(id) ||
                !Regex("[A-Za-z0-9_-]{43}").matches(secret)
            ) throw StorageFailure()
            return@synchronized Installation(id, secret)
        }
        val created = Installation(
            UUID.randomUUID().toString(),
            Base64.encodeToString(ByteArray(32).also { SecureRandom().nextBytes(it) }, Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING),
        )
        if (!prefs.store { putString("id", created.id).putString("secret", created.secret).putBoolean("registered", false) }) throw StorageFailure()
        created
    }

    private fun pendingRequestId(prefs: SharedPreferences, fingerprint: String): String = synchronized(prefsLock) {
        val key = PENDING_PREFIX + fingerprint
        prefs.getString(key, null)?.let { return@synchronized it }
        // Sends whose outcome is unknown are never dropped to make room: the desk could then file one twice.
        if (prefs.all.keys.count { it.startsWith(PENDING_PREFIX) } >= MAX_PENDING_IDS) throw StorageFailure()
        UUID.randomUUID().toString().also { id -> if (!prefs.store { putString(key, id) }) throw StorageFailure() }
    }

    private fun cachedReceipt(prefs: SharedPreferences, fingerprint: String): SupportResult.Success? = synchronized(prefsLock) {
        SupportPayloadPolicy.cachedReceipt(prefs.getString(RECEIPT_PREFIX + fingerprint, null), System.currentTimeMillis())?.receipt
    }

    private fun rememberReceipt(prefs: SharedPreferences, fingerprint: String, requestId: String, receipt: SupportResult.Success): Unit =
        synchronized(prefsLock) {
            val now = System.currentTimeMillis()
            val key = RECEIPT_PREFIX + fingerprint
            val entries = prefs.all.filterKeys { it.startsWith(RECEIPT_PREFIX) }
            val live = entries.mapNotNull { (entryKey, value) ->
                SupportPayloadPolicy.cachedReceipt(value as? String, now)?.let { entryKey to it.recordedAt }
            }.filter { it.first != key }.sortedByDescending { it.second }
            val keep = live.take(MAX_CACHED_RECEIPTS - 1).map { it.first }.toSet()
            val stored = prefs.store {
                entries.keys.filter { it !in keep && it != key }.forEach { remove(it) }
                putString(key, SupportPayloadPolicy.CachedReceipt(now, receipt).encode())
            }
            // Two writes on purpose: if the receipt cannot be stored, the pending id stays, so a retry whose outcome
            // is unknown still cannot open a second ticket.
            if (stored && prefs.getString(PENDING_PREFIX + fingerprint, null) == requestId) prefs.store { remove(PENDING_PREFIX + fingerprint) }
        }

    private fun deviceMetadata(): Map<String, Any?> = mapOf(
        "manufacturer" to Build.MANUFACTURER, "model" to Build.MODEL,
        "androidVersion" to Build.VERSION.RELEASE, "apiLevel" to Build.VERSION.SDK_INT,
        "appVersion" to BuildConfig.VERSION_NAME, "versionCode" to BuildConfig.VERSION_CODE,
        "account" to runCatching { Store.account?.let { SupportPayloadPolicy.account(it.user, it.pass) } }.getOrNull(),
    )

    /** Empty before the store is ready (a crash at the very start); URL and path redaction do not depend on it. */
    internal fun knownSecrets(): List<String> = runCatching { Store.account?.let { listOf(it.user, it.pass) } }.getOrNull().orEmpty()

    private fun httpClient(app: Context): OkHttpClient = client ?: synchronized(this) {
        client ?: OkHttpClient.Builder()
            // System trust first, the bundled ISRG Root X1 as the fallback. Host name checks stay OkHttp's own.
            .sslSocketFactory(BundledRootTrust.socketFactory(app), BundledRootTrust.trustManager(app))
            .followRedirects(false).followSslRedirects(false).retryOnConnectionFailure(false)
            .connectTimeout(12, TimeUnit.SECONDS).readTimeout(20, TimeUnit.SECONDS)
            .writeTimeout(20, TimeUnit.SECONDS).callTimeout(25, TimeUnit.SECONDS)
            .build().also { client = it }
    }

    private class HttpResult(val status: Int, val json: Boolean, val body: String?)

    private suspend fun execute(client: OkHttpClient, request: Request): HttpResult = suspendCancellableCoroutine { continuation ->
        val call = client.newCall(request)
        continuation.invokeOnCancellation { call.cancel() }
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                if (continuation.isActive) continuation.resumeWithException(e)
            }

            override fun onResponse(call: Call, response: Response) {
                try {
                    val result = response.use {
                        val body = it.body
                        val subtype = body?.contentType()?.subtype.orEmpty()
                        val isJson = subtype == "json" || subtype.endsWith("+json")
                        if (it.code !in 200..299) return@use HttpResult(it.code, isJson, null)
                        if (!isJson || body == null || body.contentLength() > MAX_RESPONSE_BYTES) return@use HttpResult(it.code, false, null)
                        val source = body.source()
                        source.request(MAX_RESPONSE_BYTES + 1)
                        if (source.buffer.size > MAX_RESPONSE_BYTES) HttpResult(it.code, false, null) else HttpResult(it.code, true, source.readUtf8())
                    }
                    if (continuation.isActive) continuation.resume(result)
                } catch (error: Exception) {
                    if (continuation.isActive) continuation.resumeWithException(error)
                }
            }
        })
    }

    private fun checkedJson(response: HttpResult): JSONObject {
        if (response.status !in 200..299) throw SupportFailure(SupportResult.Failure(SupportFailureKind.HTTP, response.status))
        val json = if (response.json) runCatching { JSONObject(response.body.orEmpty()) }.getOrNull() else null
        if (json == null || json.opt("ok") != true) throw SupportFailure(SupportResult.Failure(SupportFailureKind.INVALID_RESPONSE))
        return json
    }

    private class StorageFailure : IOException()
    private class SupportFailure(val reason: SupportResult.Failure) : IOException()

    private fun failure(error: Exception): SupportResult.Failure = when (error) {
        is SupportFailure -> error.reason
        is StorageFailure -> SupportResult.Failure(SupportFailureKind.STORAGE)
        is SSLException, is CertificateException -> SupportResult.Failure(SupportFailureKind.TLS)
        is UnknownHostException -> SupportResult.Failure(SupportFailureKind.DNS)
        is SocketTimeoutException, is InterruptedIOException -> SupportResult.Failure(SupportFailureKind.TIMEOUT)
        is IOException -> SupportResult.Failure(SupportFailureKind.NETWORK)
        else -> SupportResult.Failure(SupportFailureKind.UNKNOWN)
    }
}

/**
 * Trust for the support desk connection: the device's own certificate store first, and ISRG Root X1 (Let's Encrypt,
 * res/raw/isrg_root_x1.pem) for chains the device cannot anchor itself. The desk's certificate chains to that root,
 * which Android only ships since 7.1.1; Android 6 has no network security config that could add it, so it is wired in
 * here in code, as in the old app. Only the anchor is added: chain and host name are checked as always.
 */
internal object BundledRootTrust {
    @Volatile private var material: Pair<X509TrustManager, SSLSocketFactory>? = null

    fun trustManager(context: Context): X509TrustManager = material(context).first
    fun socketFactory(context: Context): SSLSocketFactory = material(context).second

    private fun material(context: Context): Pair<X509TrustManager, SSLSocketFactory> =
        material ?: synchronized(this) { material ?: build(context.applicationContext).also { material = it } }

    private fun build(app: Context): Pair<X509TrustManager, SSLSocketFactory> {
        val system = platformTrustManager(null)
        val root = app.resources.openRawResource(R.raw.isrg_root_x1).use { CertificateFactory.getInstance("X.509").generateCertificate(it) }
        val anchors = KeyStore.getInstance(KeyStore.getDefaultType()).apply {
            load(null, null)
            setCertificateEntry("isrg-root-x1", root)
        }
        val trust = FallbackTrustManager(system, platformTrustManager(anchors))
        return trust to SSLContext.getInstance("TLS").apply { init(null, arrayOf(trust), null) }.socketFactory
    }

    private fun platformTrustManager(anchors: KeyStore?): X509TrustManager =
        TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply { init(anchors) }
            .trustManagers.filterIsInstance<X509TrustManager>().first()
}

/**
 * Accepts a server chain when [system] does, or else when [bundled] does. When both refuse, the system's reason is
 * reported. It decides nothing itself: both are trust managers of the platform, which is why the lint warning about
 * hand-written trust managers does not apply.
 */
@SuppressLint("CustomX509TrustManager")
internal class FallbackTrustManager(private val system: X509TrustManager, private val bundled: X509TrustManager) : X509TrustManager {
    override fun checkClientTrusted(chain: Array<X509Certificate>, authType: String) = system.checkClientTrusted(chain, authType)

    override fun checkServerTrusted(chain: Array<X509Certificate>, authType: String) {
        try {
            system.checkServerTrusted(chain, authType)
        } catch (original: CertificateException) {
            try {
                bundled.checkServerTrusted(chain, authType)
            } catch (secondary: CertificateException) {
                original.addSuppressed(secondary)
                throw original
            }
        }
    }

    override fun getAcceptedIssuers(): Array<X509Certificate> = system.acceptedIssuers + bundled.acceptedIssuers
}
