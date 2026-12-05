package tv.kstream.app.kululu

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import tv.kstream.app.kululu.VideoRescue.Step

class VideoRescueTest {
    private val min = 60_000L

    @Before fun clean() = VideoRescue.tuned("Other")

    @Test fun anOrdinaryDeviceReopensFirstThenTriesSoftwareThenGivesUp() {
        assertEquals(Step.REOPEN, VideoRescue.next(100 * min, "Other"))
        assertFalse(VideoRescue.software)
        assertEquals(Step.SOFTWARE, VideoRescue.next(103 * min, "Other")) // again within ten minutes
        assertTrue(VideoRescue.software)
        assertEquals(Step.GIVE_UP, VideoRescue.next(103 * min + 9_000, "Other")) // the software decoder froze at once too
    }

    @Test fun troubleFarApartIsOnlyReopened() {
        assertEquals(Step.REOPEN, VideoRescue.next(100 * min, "Other"))
        assertEquals(Step.REOPEN, VideoRescue.next(111 * min, "Other"))
        assertFalse(VideoRescue.software)
    }

    @Test fun aNewChannelStartsOnTheHardwareDecoderAgain() {
        VideoRescue.next(100 * min, "Other")
        VideoRescue.next(101 * min, "Other")
        assertTrue(VideoRescue.software)
        VideoRescue.tuned("Other")
        assertFalse(VideoRescue.software)
        assertEquals(Step.REOPEN, VideoRescue.next(102 * min, "Other"))
    }

    @Test fun aFreezingStickMovesToSoftwareAtOnceAndStaysThere() {
        try {
            assertEquals(Step.SOFTWARE, VideoRescue.next(100 * min, "AFTKRT"))
            VideoRescue.tuned("AFTKRT") // zapping does not bring the hardware decoder back
            assertTrue(VideoRescue.software)
            assertEquals(Step.REOPEN, VideoRescue.next(105 * min, "AFTKRT")) // trouble on software, a while later: reopen
            assertEquals(Step.GIVE_UP, VideoRescue.next(105 * min + 20_000, "AFTKRT"))
        } finally {
            VideoRescue.tuned("Other")
        }
    }
}
