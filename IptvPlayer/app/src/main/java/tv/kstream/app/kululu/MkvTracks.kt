@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)

package tv.kstream.app.kululu

import android.net.Uri
import androidx.media3.extractor.Extractor
import androidx.media3.extractor.ExtractorInput
import androidx.media3.extractor.ExtractorOutput
import androidx.media3.extractor.ExtractorsFactory
import androidx.media3.extractor.ForwardingExtractorInput
import androidx.media3.extractor.ForwardingExtractorsFactory
import androidx.media3.extractor.PositionHolder
import androidx.media3.extractor.mkv.MatroskaExtractor
import java.io.EOFException

/*
 * Kululu edition: a Matroska film whose subtitle track is stored compressed and says so ("ContentCompAlgo = 0", zlib:
 * what older mkvmerge versions wrote for DVD and Blu-ray picture subtitles) did not open at all. media3's
 * MatroskaExtractor knows only "header stripping" (3) and throws "ContentCompAlgo 0 not supported" as a malformed
 * container while it reads the track list: player error 3001 before the first picture (Shrek 2 and Shrek der Dritte on
 * a Fire TV stick, 1 Jan 2027; VLC plays both; 28 films and 53 episodes of the catalogue were built this way).
 * A file that leaves the element out (zlib is the format's default then) never reaches that check and plays.
 * Here the track list is read ahead and such a subtitle track is handed to the extractor as an EBML Void element: one
 * byte changes, nothing moves. The extractor steps over it and over the track's blocks (it skips blocks of a track it
 * does not know), and the film plays without that subtitle track.
 * shortcut: the compressed subtitles are dropped, not shown; showing them means inflating every block inside the
 * extractor. A refused video or sound track is left alone: such a file still ends in the error text.
 */

/** What [refusedSubtitleTracks] needs of a file: its next [n] bytes (null at its end), and stepping over [n] bytes. */
interface MkvHead {
    fun take(n: Int): ByteArray?
    fun skip(n: Long): Boolean
}

private const val SEGMENT = 0x18538067L
private const val CLUSTER = 0x1F43B675L
private const val TRACKS = 0x1654AE6BL
private const val TRACK_ENTRY = 0xAEL
private const val TRACK_TYPE = 0x83L
private const val CONTENT_ENCODINGS = 0x6D80L
private const val CONTENT_ENCODING = 0x6240L
private const val CONTENT_ENCODING_ORDER = 0x5031L
private const val CONTENT_ENCODING_SCOPE = 0x5032L
private const val CONTENT_COMPRESSION = 0x5034L
private const val CONTENT_COMP_ALGO = 0x4254L
private const val SUBTITLE = 17L
private const val HEADER_STRIPPING = 3L
private const val UNKNOWN_SIZE = -1L
private const val VOID = 0xEC.toByte()
private const val MAX_REFUSED = 64

/**
 * File offsets of the subtitle track entries media3's MatroskaExtractor refuses (the same three checks it makes:
 * compression other than header stripping, an encoding order other than 0, a scope other than 1). Reads the track
 * list and nothing after it; gives up without a result at the first cluster, at [limit] or at a broken element.
 */
fun refusedSubtitleTracks(head: MkvHead, limit: Long = 4L shl 20): List<Long> {
    class Track { var type = 0L; var refused = false }
    val found = ArrayList<Long>()
    var pos = 0L

    fun number(maxLength: Int, id: Boolean): Long? { // an element id (marker bits kept) or an element size
        val first = (head.take(1) ?: return null)[0].toInt() and 0xFF
        val length = Integer.numberOfLeadingZeros(first) - 23
        if (length > maxLength) return null
        var value = (if (id) first else first and (0xFF shr length)).toLong()
        if (length > 1) for (b in head.take(length - 1) ?: return null) value = (value shl 8) or (b.toLong() and 0xFF)
        pos += length
        return if (!id && value == (1L shl (7 * length)) - 1) UNKNOWN_SIZE else value
    }

    // false: stop reading for good
    fun walk(end: Long, track: Track?, depth: Int): Boolean {
        while (pos < end) {
            if (pos >= limit || depth > 8) return false
            val at = pos
            val id = number(4, true) ?: return false
            val size = number(8, false) ?: return false
            val stop = if (size == UNKNOWN_SIZE) Long.MAX_VALUE else pos + size
            when (id) {
                SEGMENT, CONTENT_ENCODINGS, CONTENT_ENCODING, CONTENT_COMPRESSION -> if (!walk(stop, track, depth + 1)) return false
                TRACKS -> { walk(stop, null, depth + 1); return false }
                TRACK_ENTRY -> {
                    val entry = Track()
                    if (!walk(stop, entry, depth + 1)) return false
                    if (entry.refused && entry.type == SUBTITLE) found += at
                }
                TRACK_TYPE, CONTENT_COMP_ALGO, CONTENT_ENCODING_ORDER, CONTENT_ENCODING_SCOPE -> {
                    if (size !in 1..8) return false
                    var value = 0L
                    for (b in head.take(size.toInt()) ?: return false) value = (value shl 8) or (b.toLong() and 0xFF)
                    pos += size
                    when {
                        track == null -> {}
                        id == TRACK_TYPE -> track.type = value
                        id == CONTENT_COMP_ALGO -> if (value != HEADER_STRIPPING) track.refused = true
                        id == CONTENT_ENCODING_ORDER -> if (value != 0L) track.refused = true
                        else -> if (value != 1L) track.refused = true
                    }
                }
                CLUSTER -> return false
                else -> {
                    if (size == UNKNOWN_SIZE || pos + size > limit || !head.skip(size)) return false
                    pos += size
                }
            }
        }
        return true
    }
    walk(Long.MAX_VALUE, null, 0)
    // every read of the film is checked against this list: a file made to hold thousands of such tracks stays as it is (and fails as before)
    return if (found.size > MAX_REFUSED) emptyList() else found
}

/** Writes the Void id over each of [voids] that lies in the [count] bytes read into [buffer] at [offset] from file position [at]. */
fun voidTracks(buffer: ByteArray, offset: Int, at: Long, count: Int, voids: LongArray) {
    for (v in voids) if (v >= at && v < at + count) buffer[offset + (v - at).toInt()] = VOID
}

/** [factory] with a Matroska extractor that steps over the subtitle tracks it would refuse the whole file for. */
fun mkvSubtitleSafe(factory: ExtractorsFactory): ExtractorsFactory = object : ForwardingExtractorsFactory(factory) {
    override fun createExtractors(): Array<Extractor> = guard(super.createExtractors())
    override fun createExtractors(uri: Uri, responseHeaders: Map<String, List<String>>): Array<Extractor> =
        guard(super.createExtractors(uri, responseHeaders))
}

private fun guard(all: Array<Extractor>): Array<Extractor> =
    Array(all.size) { i -> all[i].let { if (it.underlyingImplementation is MatroskaExtractor) GuardedMkv(it) else it } }

private class GuardedMkv(private val mkv: Extractor) : Extractor {
    private var voids: LongArray? = null
    private var patched: Patched? = null

    override fun sniff(input: ExtractorInput): Boolean = mkv.sniff(input)
    override fun getSniffFailureDetails() = mkv.sniffFailureDetails
    override fun init(output: ExtractorOutput) = mkv.init(output)
    override fun seek(position: Long, timeUs: Long) = mkv.seek(position, timeUs)
    override fun release() = mkv.release()
    override fun getUnderlyingImplementation(): Extractor = mkv.underlyingImplementation

    override fun read(input: ExtractorInput, seekPosition: PositionHolder): Int {
        val at = voids ?: scan(input).also { voids = it }
        if (at.isEmpty()) return mkv.read(input, seekPosition)
        val source = patched?.takeIf { it.source === input } ?: Patched(input, at).also { patched = it }
        return mkv.read(source, seekPosition)
    }

    /** The first read starts at the file's beginning, where the track list is; the look ahead costs no second download. */
    private fun scan(input: ExtractorInput): LongArray {
        if (input.position != 0L) return LongArray(0)
        val found = try {
            refusedSubtitleTracks(object : MkvHead {
                override fun take(n: Int) = ByteArray(n).takeIf { input.peekFully(it, 0, n, true) }
                override fun skip(n: Long) = input.advancePeekPosition(n.toInt(), true)
            })
        } catch (e: EOFException) {
            emptyList()
        } finally {
            input.resetPeekPosition()
        }
        if (found.isNotEmpty()) AppLog.line("Player", "mkv: ${found.size} compressed subtitle track(s) left out")
        return found.toLongArray()
    }
}

private class Patched(val source: ExtractorInput, private val voids: LongArray) : ForwardingExtractorInput(source) {
    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        val at = position
        return super.read(buffer, offset, length).also { voidTracks(buffer, offset, at, it, voids) }
    }

    override fun readFully(buffer: ByteArray, offset: Int, length: Int, allowEndOfInput: Boolean): Boolean {
        val at = position
        return super.readFully(buffer, offset, length, allowEndOfInput).also { if (it) voidTracks(buffer, offset, at, length, voids) }
    }

    override fun readFully(buffer: ByteArray, offset: Int, length: Int) {
        val at = position
        super.readFully(buffer, offset, length)
        voidTracks(buffer, offset, at, length, voids)
    }

    override fun peek(buffer: ByteArray, offset: Int, length: Int): Int {
        val at = peekPosition
        return super.peek(buffer, offset, length).also { voidTracks(buffer, offset, at, it, voids) }
    }

    override fun peekFully(buffer: ByteArray, offset: Int, length: Int, allowEndOfInput: Boolean): Boolean {
        val at = peekPosition
        return super.peekFully(buffer, offset, length, allowEndOfInput).also { if (it) voidTracks(buffer, offset, at, length, voids) }
    }

    override fun peekFully(buffer: ByteArray, offset: Int, length: Int) {
        val at = peekPosition
        super.peekFully(buffer, offset, length)
        voidTracks(buffer, offset, at, length, voids)
    }
}
