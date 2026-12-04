package tv.kstream.app.kululu

import android.app.ApplicationExitInfo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Carried over from the old app's test of the same name. */
class CrashReportRetryPolicyTest {
    @Test fun aFreshReportAndEarlyFailuresAreRetried() {
        assertTrue(CrashReportRetryPolicy.shouldAttempt(0))
        assertTrue(CrashReportRetryPolicy.shouldAttempt(CrashReportRetryPolicy.MAX_ATTEMPTS - 1))
    }

    @Test fun retriesStopAtTheBound() {
        assertFalse(CrashReportRetryPolicy.shouldAttempt(CrashReportRetryPolicy.MAX_ATTEMPTS))
        assertFalse(CrashReportRetryPolicy.shouldAttempt(CrashReportRetryPolicy.MAX_ATTEMPTS + 5))
        assertFalse(CrashReportRetryPolicy.shouldAttempt(-1))
    }

    @Test fun onlyUploadsOfTheLastDayCountAgainstTheBudget() {
        val now = 10 * CrashReportRetryPolicy.DAY_MS
        val sent = listOf(now - CrashReportRetryPolicy.DAY_MS, now - 1_000L, now, now + 5_000L)
        // Older than a day, and an entry from a clock that was ahead, both drop out.
        assertEquals(listOf(now - 1_000L, now), CrashReportRetryPolicy.recentUploads(sent, now))
        assertTrue(CrashReportRetryPolicy.recentUploads(List(4) { now - it }, now).size >= CrashReportRetryPolicy.MAX_UPLOADS_PER_DAY)
    }

    @Test fun onlyANativeCrashOrAnAnrIsASystemExitWorthAReport() {
        assertEquals("native_crash", CrashReportRetryPolicy.osExitKind(ApplicationExitInfo.REASON_CRASH_NATIVE))
        assertEquals("anr", CrashReportRetryPolicy.osExitKind(ApplicationExitInfo.REASON_ANR))
        // A Java crash already has its own report with the stack trace.
        assertNull(CrashReportRetryPolicy.osExitKind(ApplicationExitInfo.REASON_CRASH))
        assertNull(CrashReportRetryPolicy.osExitKind(ApplicationExitInfo.REASON_LOW_MEMORY))
        assertNull(CrashReportRetryPolicy.osExitKind(ApplicationExitInfo.REASON_USER_REQUESTED))
    }
}
