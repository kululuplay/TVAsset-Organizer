package tv.kstream.app.kululu.playback

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The desk refuses a whole sample for one key or value outside its contract, so the limits are pinned here. */
class PlaybackDeviceFactsTest {
    private fun specs(vararg facts: Pair<String, Any?>) = PlaybackDeviceFacts.specs(mapOf(*facts))
    private fun keys(json: JSONObject) = json.keys().asSequence().toSet()

    @Test fun `texts are cut to the desk's limits and empty or unknown ones are left out`() {
        val specs = specs(
            "brand" to "  Contract\u0000\n ", "device" to "d".repeat(100), "product" to "", "board" to "unknown", "hardware" to 7,
            "socManufacturer" to "Contract Silicon", "socModel" to "UNKNOWN", "osBuild" to "b".repeat(200),
            "serial" to "not a key of the desk", "model" to null,
        )
        assertEquals("Contract", specs.getString("brand"))
        assertEquals(64, specs.getString("device").length)
        assertEquals(128, specs.getString("osBuild").length)
        assertEquals(setOf("brand", "device", "socManufacturer", "osBuild"), keys(specs))
        assertEquals(0, specs().length())
    }

    @Test fun `numbers outside the desk's limits and values of the wrong kind are left out`() {
        val specs = specs(
            "cpuCores" to 0, "memoryClassMb" to 192, "storageTotalMb" to 5_000L, "storageFreeMb" to -1L,
            "densityDpi" to 10_001, "audioMaxChannels" to "8", "lowRamDevice" to true, "television" to "yes",
        )
        assertEquals(setOf("memoryClassMb", "storageTotalMb", "lowRamDevice"), keys(specs))
        assertEquals(192, specs.getInt("memoryClassMb"))
        assertEquals(5_000, specs.getInt("storageTotalMb"))
        assertTrue(specs.getBoolean("lowRamDevice"))
        // The limits themselves are inside
        assertEquals(6, specs("cpuCores" to 1, "memoryClassMb" to 0, "storageTotalMb" to 0L, "storageFreeMb" to 0L, "densityDpi" to 0, "audioMaxChannels" to 0).length())
        assertEquals(6, specs("cpuCores" to 1024, "memoryClassMb" to 1_048_576, "storageTotalMb" to 1_073_741_824L,
            "storageFreeMb" to 1_073_741_824L, "densityDpi" to 10_000, "audioMaxChannels" to 64).length())
        assertEquals(0, specs("cpuCores" to 1025, "memoryClassMb" to 1_048_577, "storageTotalMb" to 1_073_741_825L,
            "storageFreeMb" to 1_073_741_825L, "densityDpi" to -1, "audioMaxChannels" to 65).length())
    }

    @Test fun `display modes are distinct, largest first and at most 24`() {
        val specs = specs(
            "display" to DisplayModeFact(1920, 1080, 59.94f),
            "displayModes" to listOf(
                DisplayModeFact(1280, 720, 60f), DisplayModeFact(3840, 2160, 59.94f), DisplayModeFact(3840, 2160, 60f),
                DisplayModeFact(1920, 1080, 50f), DisplayModeFact(1920, 1080, 23.976f), DisplayModeFact(0, 1080, 60f),
                DisplayModeFact(1920, 1080, Float.NaN), "1920x1080@60",
            ),
        )
        assertEquals("1920x1080@60", specs.getString("display"))
        assertEquals("3840x2160@60,1920x1080@50,1920x1080@24,1280x720@60", specs.getString("displayModes"))
        assertFalse(specs("display" to DisplayModeFact(20_000, 1080, 60f)).has("display"))
        assertFalse(specs("display" to "1920x1080@60", "displayModes" to emptyList<DisplayModeFact>()).has("displayModes"))

        val many = specs("displayModes" to (1..40).map { DisplayModeFact(16_000 + it, 16_000, 1000f) }).getString("displayModes")
        assertEquals(24, many.split(",").size)
        assertTrue(many.startsWith("16040x16000@1000,16039x16000@1000"))
        assertTrue(many.length <= 512)
    }

    @Test fun `lists keep whole entries inside their limit`() {
        assertEquals("arm64-v8a,armeabi-v7a,armeabi", specs("abis" to listOf("arm64-v8a", "armeabi-v7a", "armeabi", "arm64-v8a")).getString("abis"))
        val abis = specs("abis" to (1..9).map { "abi-$it-" + "x".repeat(20) } + "a,b").getString("abis")
        assertTrue(abis.length <= 128)
        assertEquals((1..4).map { "abi-$it-" + "x".repeat(20) }, abis.split(","))
        assertFalse(specs("abis" to "arm64-v8a").has("abis"))
    }

    @Test fun `hdr and passthrough say NONE only when the device reported an empty list`() {
        assertEquals("NONE", specs("hdr" to emptyList<String>()).getString("hdr"))
        assertEquals("NONE", specs("audioPassthrough" to emptyList<String>()).getString("audioPassthrough"))
        // Not read, or only names the desk does not know: nothing is claimed
        assertFalse(specs().has("hdr"))
        assertFalse(specs("hdr" to listOf("OTHER")).has("hdr"))
        assertFalse(specs("audioPassthrough" to "AC3").has("audioPassthrough"))
        assertEquals("DOLBY_VISION,HDR10,HLG,HDR10_PLUS",
            specs("hdr" to listOf("HLG", "HDR10_PLUS", "HDR10", "DOLBY_VISION", "HDR10", "OTHER")).getString("hdr"))
        assertEquals("AC3,E_AC3,E_AC3_JOC,DTS,DTS_HD,TRUEHD",
            specs("audioPassthrough" to listOf("TRUEHD", "DTS_HD", "DTS", "E_AC3_JOC", "E_AC3", "AC3", "PCM")).getString("audioPassthrough"))
    }

    @Test fun `video decoders keep the desk's formats and limits`() {
        val decoders = specs("videoDecoders" to listOf(
            DecoderFact("video/avc", "OMX.contract.avc.decoder", true, 4096, 2176, 120),
            DecoderFact("video/avc", "OMX.contract.avc.decoder", true, 4096, 2176, 120), // listed twice
            DecoderFact("video/hevc", "c2.android.hevc.decoder", false, 4096, 4096, null), // 1920x1080 not supported
            DecoderFact("video/av01", "c2.android.av1.decoder", false, 2048, 2048, 5_000), // a rate the desk would refuse
            DecoderFact("video/x-vnd.on2.vp8", "OMX.google.vp8.decoder", false, 2048, 2048, 60), // not a format the desk lists
            DecoderFact("video/mpeg2", "OMX.contract.mpeg2.decoder", true, 0, 1088, 60), // no size: cannot be sent
            DecoderFact("video/x-vnd.on2.vp9", "n".repeat(120), true, 16_384, 16_384, 1),
            DecoderFact("audio/ac3", "OMX.contract.ac3.decoder", true),
        )).getJSONArray("videoDecoders")
        assertEquals(listOf("H264", "H265", "AV1", "VP9"), (0 until decoders.length()).map { decoders.getJSONObject(it).getString("codec") })
        val avc = decoders.getJSONObject(0)
        assertEquals(setOf("codec", "name", "hardware", "maxWidth", "maxHeight", "maxFps1080"), keys(avc))
        assertEquals("OMX.contract.avc.decoder", avc.getString("name"))
        assertTrue(avc.getBoolean("hardware"))
        assertEquals(4096, avc.getInt("maxWidth"))
        assertEquals(2176, avc.getInt("maxHeight"))
        assertEquals(120, avc.getInt("maxFps1080"))
        assertFalse(decoders.getJSONObject(1).has("maxFps1080"))
        assertFalse(decoders.getJSONObject(1).getBoolean("hardware"))
        assertFalse(decoders.getJSONObject(2).has("maxFps1080"))
        assertEquals(96, decoders.getJSONObject(3).getString("name").length)

        val many = specs("videoDecoders" to (1..40).map { DecoderFact("video/avc", "decoder-$it", true, 1920, 1088, 60) }).getJSONArray("videoDecoders")
        assertEquals(24, many.length())
        assertEquals("decoder-1", many.getJSONObject(0).getString("name"))
        assertFalse(specs("videoDecoders" to listOf(DecoderFact("video/x-vnd.on2.vp8", "vp8", false, 1920, 1080))).has("videoDecoders"))
    }

    @Test fun `audio decoders name the desk's formats first and stop at 16`() {
        val decoders = specs("audioDecoders" to listOf(
            DecoderFact("audio/vorbis", "OMX.google.vorbis.decoder", false),
            DecoderFact("audio/ac3", "OMX.contract.ac3.decoder", true),
            DecoderFact("audio/eac3-joc", "OMX.contract.eac3.decoder", true),
            DecoderFact("audio/mp4a-latm", "OMX.google.aac.decoder", false),
            DecoderFact("audio/mpeg", "OMX.google.mp3.decoder", false),
            DecoderFact("audio/mpeg-L2", "OMX.google.mp3.decoder", false), // one decoder, one desk format: listed once
            DecoderFact("audio/vnd.dts.hd", "OMX.contract.dts.decoder", true),
            DecoderFact("video/avc", "OMX.contract.avc.decoder", true, 1920, 1080),
        )).getJSONArray("audioDecoders")
        assertEquals(listOf("AC3", "E_AC3", "AAC", "MPEG_AUDIO", "DTS", "OTHER"),
            (0 until decoders.length()).map { decoders.getJSONObject(it).getString("codec") })
        assertEquals(setOf("codec", "name", "hardware"), keys(decoders.getJSONObject(0)))
        assertTrue(decoders.getJSONObject(0).getBoolean("hardware"))

        val many = specs("audioDecoders" to (1..30).map { DecoderFact("audio/opus", "other-$it", false) } + DecoderFact("audio/ac3", "ac3", true))
            .getJSONArray("audioDecoders")
        assertEquals(16, many.length())
        assertEquals("AC3", many.getJSONObject(0).getString("codec"))
    }

    @Test fun `the largest device facts stay far below the size of a sample`() {
        val largest = specs(
            "brand" to "b".repeat(99), "device" to "d".repeat(99), "product" to "p".repeat(99), "board" to "b".repeat(99),
            "hardware" to "h".repeat(99), "socManufacturer" to "s".repeat(99), "socModel" to "s".repeat(99), "osBuild" to "o".repeat(999),
            "abis" to (1..9).map { "abi-$it" }, "display" to DisplayModeFact(16_384, 16_384, 1000f),
            "displayModes" to (1..40).map { DisplayModeFact(16_000 + it, 16_000, 1000f) },
            "hdr" to listOf("DOLBY_VISION", "HDR10", "HLG", "HDR10_PLUS"),
            "audioPassthrough" to listOf("AC3", "E_AC3", "E_AC3_JOC", "DTS", "DTS_HD", "TRUEHD"),
            "cpuCores" to 1024, "memoryClassMb" to 1_048_576, "storageTotalMb" to 1_073_741_824L, "storageFreeMb" to 1_073_741_824L,
            "densityDpi" to 10_000, "audioMaxChannels" to 64, "lowRamDevice" to false, "television" to true,
            "videoDecoders" to (1..40).map { DecoderFact("video/x-vnd.on2.vp9", "v$it".padEnd(120, 'n'), false, 16_384, 16_384, 1000) },
            "audioDecoders" to (1..40).map { DecoderFact("audio/mpeg", "a$it".padEnd(120, 'n'), false) },
        )
        assertEquals(23, largest.length())
        assertTrue(largest.toString().toByteArray(Charsets.UTF_8).size < 12 * 1024)
    }

    @Test fun `device readings outside the desk's limits are left out`() {
        assertEquals(
            mapOf<String, Any>("account" to "contract-line", "wifiSignalDbm" to -61, "wifiLinkMbps" to 433, "wifiFrequencyMhz" to 5180,
                "thermalStatus" to 0, "uptimeMinutes" to 90L),
            PlaybackDeviceFacts.device(" contract-line ", -61, 433, 5180, 0, 90),
        )
        // The platform's "no reading" values, and nothing at all
        assertEquals(emptyMap<String, Any>(), PlaybackDeviceFacts.device(null, -127, -1, -1, null, null))
        assertEquals(emptyMap<String, Any>(), PlaybackDeviceFacts.device(" \t ", 1, 100_001, 0, 7, 10_000_001))
        assertEquals(emptyMap<String, Any>(), PlaybackDeviceFacts.device(null, -128, -2, 100_001, -1, -1))
        assertEquals(5, PlaybackDeviceFacts.device(null, -126, 0, 1, 6, 0).size)
        assertEquals(5, PlaybackDeviceFacts.device(null, 0, 100_000, 100_000, 0, 10_000_000).size)
    }

    @Test fun `formats get the desk's names`() {
        assertEquals("H264", PlaybackDeviceFacts.videoCodec("video/avc"))
        assertEquals("MPEG2", PlaybackDeviceFacts.videoCodec("video/mpeg2"))
        assertNull(PlaybackDeviceFacts.videoCodec("video/mp4v-es"))
        assertNull(PlaybackDeviceFacts.videoCodec("video/dolby-vision"))
        assertEquals("E_AC3", PlaybackDeviceFacts.audioToken("audio/eac3"))
        assertEquals("MPEG_AUDIO", PlaybackDeviceFacts.audioToken("audio/mpeg-L2"))
        assertEquals("DTS", PlaybackDeviceFacts.audioToken("audio/vnd.dts"))
        assertEquals("OTHER", PlaybackDeviceFacts.audioToken("audio/flac"))
        assertNull(PlaybackDeviceFacts.audioToken("video/avc"))
    }
}
