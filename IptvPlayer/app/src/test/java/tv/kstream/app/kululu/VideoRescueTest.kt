package tv.kstream.app.kululu

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import tv.kstream.app.kululu.VideoRescue.Step

class VideoRescueTest {
    private val min = 60_000L

    @Before fun clean() = VideoRescue.forget()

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

    @Test fun aPictureTheSoftwareDecoderIsTooSlowForGoesBackToHardware() {
        assertEquals(Step.SOFTWARE, VideoRescue.next(100 * min, "AFTKRT", 1080))
        assertTrue(VideoRescue.softwareFor(1080))
        VideoRescue.slow(1080) // more frames dropped than shown
        assertFalse(VideoRescue.softwareFor(1080))
        assertTrue(VideoRescue.softwareFor(720)) // smaller pictures stay on software
        // the hardware decoder freezes again and again: reopened every time on such a stick, never given up
        assertEquals(Step.REOPEN, VideoRescue.next(101 * min, "AFTKRT", 1080))
        assertEquals(Step.REOPEN, VideoRescue.next(101 * min + 9_000, "AFTKRT", 1080))
        // any other device: reopened once, the second trouble within a minute ends it
        assertEquals(Step.REOPEN, VideoRescue.next(110 * min, "Other", 1080))
        assertEquals(Step.GIVE_UP, VideoRescue.next(110 * min + 20_000, "Other", 1080))
    }

    @Test fun aFreezingStickWhoseSoftwareDecoderFailsTooGoesBackToHardwareAndNeverGivesUp() {
        // 6 Dec 2026, DAZN 1 HD on a Fire TV Stick 4K Max: hardware decoder error, software decoder error 15 s later
        assertEquals(Step.SOFTWARE, VideoRescue.next(100 * min, "AFTKRT", 1080))
        assertEquals(Step.REOPEN, VideoRescue.next(100 * min + 15_000, "AFTKRT", 1080))
        assertFalse(VideoRescue.softwareFor(1080)) // that picture size goes back to the hardware decoder
        assertTrue(VideoRescue.softwareFor(720))
        assertEquals(Step.REOPEN, VideoRescue.next(100 * min + 40_000, "AFTKRT", 1080))
        assertEquals(Step.REOPEN, VideoRescue.next(100 * min + 50_000, "AFTKRT", 0)) // height not known: still reopened
    }

    @Test fun onlyTheFourFreezingSticksReadLiveTsTheOldAppsWay() {
        assertTrue(VideoRescue.freezing("AFTKM"))
        assertFalse(VideoRescue.freezing("AFTSS")) // an older MediaTek stick: 2.0.4's TS reading broke it
    }

    @Test fun aFreezingStickMovesToSoftwareAtOnceAndStaysThere() {
        try {
            assertEquals(Step.SOFTWARE, VideoRescue.next(100 * min, "AFTKRT"))
            VideoRescue.tuned("AFTKRT") // zapping does not bring the hardware decoder back
            assertTrue(VideoRescue.software)
            assertEquals(Step.REOPEN, VideoRescue.next(105 * min, "AFTKRT")) // trouble on software, a while later: reopen
            assertEquals(Step.REOPEN, VideoRescue.next(105 * min + 20_000, "AFTKRT")) // never given up on such a stick
        } finally {
            VideoRescue.forget()
        }
    }
}
