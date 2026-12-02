package tv.kstream.app.kululu.playback

import org.junit.Assert.*
import org.junit.Test

/** The label rules of the old app, on the part of its policy this app carries. */
class SupportPayloadPolicyTest {
    @Test fun `URLs bearer material JSON secrets and account labels are removed`() {
        val original = "https://tv.example/custom-path/alice/s3cr3t/123\n" +
            "username=alice password=s3cr3t secret=top-secret\n" +
            "Bearer abc.def_0123\n{\"secret\":\"private-value\"}\n" +
            "last account alice streaming"
        val safe = SupportPayloadPolicy.sanitize(original, listOf("alice", "s3cr3t"))
        listOf("tv.example", "alice", "s3cr3t", "top-secret", "abc.def_0123", "private-value")
            .forEach { assertFalse("Leaked $it", safe.contains(it)) }
        assertTrue(safe.contains("last account"))
    }

    @Test fun `control and direction characters cannot spoof UI or logs`() {
        assertEquals("one\ntwothree", SupportPayloadPolicy.sanitize("one\r\ntwo\u202E\u0000three"))
    }

    @Test fun `playback labels omit private addresses and secrets before display or upload`() {
        val label = SupportPayloadPolicy.playbackLabel(
            "Channel\nrtsp://private.example/path www.example.test/movie user@example.test " +
                "secret-account \u202E" + "x".repeat(200),
            listOf("secret-account"),
        )
        listOf("rtsp://", "private.example", "www.example", "user@example", "secret-account")
            .forEach { assertFalse("Leaked $it", label.contains(it)) }
        assertFalse(label.contains('\n'))
        assertFalse(label.contains('\u202E'))
        assertTrue(label.length <= 160)
        assertTrue(label.startsWith("Channel "))
    }
}
