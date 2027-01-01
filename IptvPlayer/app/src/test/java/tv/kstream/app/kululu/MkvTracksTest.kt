package tv.kstream.app.kululu

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class MkvTracksTest {
    private val video = 1
    private val sound = 2
    private val subtitle = 17

    private fun id(id: Long): ByteArray =
        generateSequence(id) { it ushr 8 }.takeWhile { it != 0L }.map { it.toByte() }.toList().reversed().toByteArray()

    private fun el(id: Long, vararg parts: ByteArray): ByteArray {
        val body = parts.fold(ByteArray(0)) { all, part -> all + part }
        val size = if (body.size < 127) byteArrayOf((0x80 or body.size).toByte()) else byteArrayOf((0x40 or (body.size shr 8)).toByte(), body.size.toByte())
        return id(id) + size + body
    }

    private fun uint(id: Long, value: Int) = el(id, byteArrayOf(value.toByte()))

    /** ContentEncodings as mkvmerge writes them; [algo] null leaves ContentCompAlgo out (zlib is the default then). */
    private fun compressed(algo: Int?, order: Int = 0, scope: Int = 1) = el(
        0x6D80, el(0x6240, uint(0x5031, order), uint(0x5032, scope), uint(0x5033, 0), el(0x5034, *(if (algo == null) emptyArray<ByteArray>() else arrayOf(uint(0x4254, algo))))),
    )

    private fun track(number: Int, type: Int, codec: String, vararg more: ByteArray) =
        el(0xAE, uint(0xD7, number), uint(0x83, type), el(0x86, codec.toByteArray()), *more)

    private val start = el(0x1A45DFA3, uint(0x4286, 1), el(0x4282, "matroska".toByteArray())) +
        id(0x18538067) + byteArrayOf(0x01, -1, -1, -1, -1, -1, -1, -1) + // a Segment of unknown size
        el(0x114D9B74, ByteArray(40)) + el(0xEC, ByteArray(200)) + el(0x1549A966, uint(0x2AD7B1, 1))
    private val cluster = el(0x1F43B675, uint(0xE7, 0), el(0xA3, byteArrayOf(0x84.toByte(), 0, 0, 0x80.toByte(), 1, 2, 3)))

    /** A file with these tracks, and the offsets of each track entry in it. */
    private fun file(vararg tracks: ByteArray): Pair<ByteArray, List<Long>> {
        val list = el(0x1654AE6B, *tracks)
        var at = start.size + list.size - tracks.sumOf { it.size }
        val offsets = tracks.map { t -> at.toLong().also { at += t.size } }
        return start + list + cluster to offsets
    }

    private class Head(private val bytes: ByteArray) : MkvHead {
        var read = 0
        override fun take(n: Int) = if (read + n > bytes.size) null else bytes.copyOfRange(read, read + n).also { read += n }
        override fun skip(n: Long) = (read + n <= bytes.size).also { if (it) read += n.toInt() }
    }

    private fun refused(bytes: ByteArray) = refusedSubtitleTracks(Head(bytes))

    @Test fun aSubtitleTrackThatNamesZlibIsFound() { // Shrek 2 and Shrek der Dritte, 1 Jan 2027: player error 3001
        val (bytes, at) = file(
            track(1, video, "V_MPEG4/ISO/AVC"), track(2, sound, "A_AC3"), track(3, sound, "A_AC3"),
            track(4, subtitle, "S_VOBSUB", el(0x63A2, ByteArray(348)), compressed(0)),
        )
        assertEquals(listOf(at[3]), refused(bytes))
        assertEquals(0xAE.toByte(), bytes[at[3].toInt()])
    }

    @Test fun tracksThePlayerReadsAreLeftAlone() {
        val (bytes, _) = file(
            track(1, video, "V_MPEGH/ISO/HEVC", compressed(3)), // header stripping: the one kind media3 reads
            track(2, sound, "A_AC3", compressed(3)),
            track(3, subtitle, "S_VOBSUB", compressed(null)), // zlib by default, not named: media3 never checks it, the film plays
            track(4, subtitle, "S_TEXT/UTF8"),
        )
        assertEquals(emptyList<Long>(), refused(bytes))
    }

    @Test fun onlySubtitleTracksAreTakenOut() {
        val (bytes, at) = file(
            track(1, video, "V_MPEG4/ISO/AVC", compressed(0)), track(2, sound, "A_AC3", compressed(1)),
            track(3, subtitle, "S_HDMV/PGS", compressed(0)), track(4, subtitle, "S_TEXT/UTF8"),
            track(5, subtitle, "S_VOBSUB", compressed(3, order = 1)), track(6, subtitle, "S_VOBSUB", compressed(3, scope = 2)),
        )
        assertEquals(listOf(at[2], at[4], at[5]), refused(bytes))
    }

    @Test fun aFileMadeOfSuchTracksIsLeftAsItIs() { // each read of the film is checked against the list: it must stay short
        fun many(n: Int) = file(*Array(n) { track(it + 1, subtitle, "S_VOBSUB", compressed(0)) }).first
        assertEquals(64, refused(many(64)).size)
        assertEquals(emptyList<Long>(), refused(many(65)))
    }

    @Test fun nothingIsReadBehindTheTrackList() {
        val (bytes, _) = file(track(1, video, "V_MPEG4/ISO/AVC"), track(2, subtitle, "S_VOBSUB", compressed(0)))
        val head = Head(bytes)
        refusedSubtitleTracks(head)
        assertEquals(bytes.size - cluster.size, head.read)
        // a track list behind the first cluster is not looked for, and a small limit ends the search
        assertEquals(emptyList<Long>(), refused(start + cluster + el(0x1654AE6B, track(1, subtitle, "S_VOBSUB", compressed(0)))))
        assertEquals(emptyList<Long>(), refusedSubtitleTracks(Head(bytes), limit = 100))
    }

    @Test fun aBrokenOrCutFileGivesNoResultAndNoError() {
        val (bytes, at) = file(track(1, video, "V_MPEG4/ISO/AVC"), track(2, subtitle, "S_VOBSUB", compressed(0)))
        for (length in 0..bytes.size) assertTrue(refused(bytes.copyOf(length)).all { it == at[1] })
        val noise = java.util.Random(1)
        repeat(2_000) { refused(ByteArray(64).also(noise::nextBytes)) }
        repeat(200) { n -> refused(bytes.clone().also { it[start.size + n % (bytes.size - start.size)] = noise.nextInt().toByte() }) }
        val nested = byteArrayOf(0x6D, 0x80.toByte(), -1) // ContentEncodings of unknown size, holding itself again and again
        assertEquals(emptyList<Long>(), refused(ByteArray(3_000) { nested[it % 3] }))
    }

    @Test fun theTrackIsBlankedInWhateverPieceIsRead() {
        val voids = longArrayOf(10, 19, 40)
        fun film(size: Int) = ByteArray(size) { 7 } // any other byte of the film must come through as it was
        fun read(at: Long, count: Int, offset: Int = 0) = film(offset + 10).also { voidTracks(it, offset, at, count, voids) }
        val void = 0xEC.toByte()
        assertArrayEquals(byteArrayOf(void, 7, 7, 7, 7, 7, 7, 7, 7, void), read(10, 10)) // first and last byte of the piece
        assertArrayEquals(film(10), read(0, 10)) // 10 is the byte after this piece
        assertArrayEquals(film(10), read(20, 10))
        assertArrayEquals(film(10), read(10, -1)) // the end of the file was reached: nothing was read
        assertArrayEquals(film(10), read(10, 0))
        assertArrayEquals(film(13).also { it[5] = void }, read(38, 10, offset = 3)) // written behind the buffer's offset
    }
}
