@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)

package tv.kstream.app.kululu.playback

import android.app.Activity
import android.app.Application
import android.os.Bundle
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.exoplayer.ExoPlayer
import tv.kstream.app.PlayRequest
import tv.kstream.app.Xtream
import tv.kstream.app.kululu.SupportClient
import tv.kstream.app.kululu.playback.core.PlaybackContentIdentity
import tv.kstream.app.kululu.playback.core.PlaybackContentKind
import tv.kstream.app.kululu.playback.core.PlaybackEndReason

/**
 * Playback measurements for the support desk, in the format the old Kululu app sent: one session per play request, a
 * snapshot every 30 seconds while something plays, and a short window of samples around a stall or failure.
 *
 * This object is all the copied player calls (each call there is marked "Kululu edition"). Every call is on the main
 * thread and none of them changes what the player does. Nothing leaves the device from here: snapshots are queued on
 * disk and handed to [PlaybackSupportReporter.uploader] while the app is on screen.
 *
 * The preview on the channel list and the full-screen picture are one player in this app, so a channel tuned in the
 * preview is a session, as it was in the old app, and going full screen continues it.
 */
object PlaybackMeasure {
    private val runtime = PlaybackQoeRuntime { rows, incident -> PlaybackSupportReporter.capture(rows, incident = incident) }
    private val probes = HashMap<ExoPlayer, PlayerProbe>()

    private inline fun fenced(block: () -> Unit) {
        try { block() } catch (_: Exception) { /* Measuring must never affect playback. */ }
    }

    /** Once, from the application class. Whatever goes wrong in here, the app starts. */
    fun init(app: Application) = fenced {
        PlaybackSupportReporter.init(app, runtime)
        // The snapshots leave through the support desk client, with this installation's identity.
        PlaybackSupportReporter.uploader = PlaybackUploader { context, sampleId, body ->
            SupportClient.uploadPlayback(context, sampleId, body).let { UploadResult(it.acknowledgedId, it.rejected) }
        }
        runtime.init(app.filesDir)
        app.registerActivityLifecycleCallbacks(object : Application.ActivityLifecycleCallbacks {
            private var started = 0
            override fun onActivityStarted(activity: Activity) {
                if (started++ == 0) PlaybackSupportReporter.start()
            }
            override fun onActivityStopped(activity: Activity) {
                started = (started - 1).coerceAtLeast(0)
                if (started > 0) return
                // The app left the screen: what was playing ends here, and nothing is sent until it is back
                probes.values.toList().forEach { it.end(PlaybackEndReason.BACKGROUND) }
                PlaybackSupportReporter.stop()
            }
            override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) = Unit
            override fun onActivityResumed(activity: Activity) = Unit
            override fun onActivityPaused(activity: Activity) = Unit
            override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit
            override fun onActivityDestroyed(activity: Activity) = Unit
        })
    }

    /** Where the player is built: listens to it, and to the requests of [http], until the player is released. */
    fun attach(player: ExoPlayer, http: DefaultHttpDataSource.Factory) = fenced {
        val probe = PlayerProbe(player, runtime) { probes.remove(player) }
        probes[player] = probe
        player.addAnalyticsListener(probe)
        http.setTransferListener(probe)
    }

    /** A channel or radio station is tuned. Call before the player is told to load it. */
    fun begin(player: ExoPlayer, radio: Boolean, id: Int, title: String?) = begin(
        player, if (radio) PlaybackContentKind.RADIO else PlaybackContentKind.LIVE_TV, runCatching { Xtream.liveUrl(id) }.getOrNull(), title,
    )

    /** A film, an episode or a catch-up programme is opened. Call before the player is told to load it. */
    fun begin(player: ExoPlayer, req: PlayRequest) = begin(
        player,
        when (req.resume.type) {
            "series" -> PlaybackContentKind.VOD_EPISODE
            "arc" -> PlaybackContentKind.CATCH_UP
            else -> PlaybackContentKind.VOD_MOVIE
        },
        req.url, listOf(req.title, req.sub).filter { it.isNotBlank() }.joinToString(" · "),
    )

    /** The address is used for two things only and kept nowhere: its file extension, and the content key (host, kind and stream number, hashed). */
    private fun begin(player: ExoPlayer, kind: PlaybackContentKind, url: String?, title: String?) = fenced {
        probes[player]?.begin(PlayContent(kind, transportOf(url), title, runCatching { PlaybackContentIdentity.forStream(url, kind) }.getOrNull()))
    }

    /** The app gives up and shows [text] instead of a picture. Returns [text], so the call wraps the assignment. */
    fun fatal(player: ExoPlayer, text: String): String {
        probes[player]?.end(PlaybackEndReason.FATAL_FAILURE)
        return text
    }

    /** The decoder watchdog fired; the app reopens the stream or gives up next. */
    fun decoderStuck(player: ExoPlayer, clockStood: Boolean) { probes[player]?.decoderStuck(clockStood) }

    /** [burst]: the app's counter of audio output errors has just filled and the channel is about to be reopened. Returns [burst]. */
    fun audioBurst(player: ExoPlayer, burst: Boolean): Boolean {
        if (burst) probes[player]?.audioBurst()
        return burst
    }
}
