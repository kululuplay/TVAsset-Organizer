package tv.kstream.app.kululu

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Test
import tv.kstream.app.AccountInfo
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone

class SubscriptionTest {
    private val zone = TimeZone.getTimeZone("Europe/Istanbul")
    private fun ms(text: String) = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.ROOT).apply { timeZone = zone }.parse(text)!!.time
    private fun sec(text: String) = ms(text) / 1000
    private val now = ms("2026-12-14 20:00")
    private fun active(end: String) = AccountInfo(true, "Active", sec(end))

    @Test fun daysAreCountedOnTheCalendarOfTheDevice() {
        assertEquals(0, Subscription.daysLeft(sec("2026-12-14 23:30"), now, zone))
        assertEquals(1, Subscription.daysLeft(sec("2026-12-15 00:10"), now, zone))
        assertEquals(3, Subscription.daysLeft(sec("2026-12-17 03:00"), now, zone))
        assertEquals(-1, Subscription.daysLeft(sec("2026-12-13 23:00"), now, zone))
    }

    @Test fun aSubscriptionThatEndsWithinThreeDaysIsAnnounced() {
        assertEquals("soon", Subscription.notice(active("2026-12-14 23:30"), now, zone))
        assertEquals("soon", Subscription.notice(active("2026-12-17 23:59"), now, zone))
        assertNull(Subscription.notice(active("2026-12-18 00:01"), now, zone))
        assertNull(Subscription.notice(AccountInfo(true, "Active", 0), now, zone)) // no end date
        assertNull(Subscription.notice(active("2026-12-14 19:00"), now, zone)) // active with a past end: the device clock is ahead
    }

    @Test fun anEndedOrClosedSubscriptionIsSaidAsSuch() {
        assertEquals("expired", Subscription.notice(AccountInfo(true, "Expired", sec("2026-12-10 03:00")), now, zone))
        assertEquals("disabled", Subscription.notice(AccountInfo(true, "Banned", sec("2027-07-31 03:00")), now, zone))
        assertEquals("disabled", Subscription.notice(AccountInfo(true, "Disabled"), now, zone))
        assertNull(Subscription.notice(AccountInfo(false), now, zone)) // not signed in: the sign-in screen says why
    }

    @Test fun theNoticeComesOnceADay() {
        val end = sec("2026-12-17 03:00")
        assertEquals(Subscription.mark("soon", end, now, zone), Subscription.mark("soon", end, ms("2026-12-14 23:59"), zone))
        assertNotEquals(Subscription.mark("soon", end, now, zone), Subscription.mark("soon", end, ms("2026-12-15 00:01"), zone))
        assertNotEquals(Subscription.mark("soon", end, now, zone), Subscription.mark("expired", end, now, zone))
        assertNotEquals(Subscription.mark("soon", end, now, zone), Subscription.mark("soon", end + 86_400, now, zone)) // renewed
    }
}
