package io.github.kipavy.lossless_sources

import io.github.kipavy.lossless_sources.audio.HifiApi
import io.github.kipavy.lossless_sources.audio.Monochrome
import io.github.kipavy.lossless_sources.audio.RealAudioAPI
import io.github.kipavy.lossless_sources.core.SourceStore
import kotlinx.coroutines.test.runTest
import org.spotube.plugin_interfaces.host_apis.HttpMethod
import org.spotube.plugin_interfaces.host_apis.HttpResponse
import org.spotube.plugin_interfaces.plugin_apis.audio.AudioSource
import org.spotube.plugin_interfaces.plugin_apis.audio.AudioStream
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

class AudioRoutingTest {
    private val daftPunk = track("One More Time", "Daft Punk", durationMs = 320_000, isrc = "GBDUW0000053")

    /** Both sources published, no retry delays, everything else up to the test. */
    private fun api(http: FakeHttp): RealAudioAPI {
        http.json(HttpMethod.Get, LIST_URL, body = sourcesJson("monochrome" to MONO, "hifi-api" to HIFI))
        val net = net(http)
        val store = SourceStore(net, FakeStorage(), LIST_URL)
        return RealAudioAPI(net, store, listOf(Monochrome(net, emptyList()), HifiApi(net, emptyList())))
    }

    @Test
    fun monochromeServesFlacWithQualityFromFileSize() = runTest {
        val http = FakeHttp()
        http.json(
            HttpMethod.Get, "$MONO/search/tracks",
            body = """{"tracks":[${monochromeItem("7", "One More Time", "Daft Punk", 320_357, "GBDUW0000053")}]}""",
        )
        // ~2.4 Mbit/s average: beyond 24-bit/44.1, so reported as 96 kHz.
        http.status(HttpMethod.Get, "$MONO/track/7", 200, mapOf("Content-Length" to "96000000"))

        val result = api(http).getStreamsByTrack(daftPunk)

        val streamed = assertIs<AudioSource.Streamed>(result.single())
        assertEquals("v3:monochrome:7:320357", streamed.id)
        assertEquals(1.0f, streamed.confidence)
        val stream = assertIs<AudioStream.Lossless>(streamed.streams.single())
        assertEquals("$MONO/track/7", stream.url)
        assertEquals(96_000, stream.sampleRate)
        assertTrue(http.calls.none { it.startsWith("GET $HIFI") }, "hifi-api must not be asked")
    }

    @Test
    fun unservableMonochromeMatchFallsThroughToHifiApi() = runTest {
        val http = FakeHttp()
        http.json(
            HttpMethod.Get, "$MONO/search/tracks",
            body = """{"tracks":[${monochromeItem("7", "One More Time", "Daft Punk", 320_357)}]}""",
        )
        http.status(HttpMethod.Get, "$MONO/track/7", 404)
        http.json(HttpMethod.Get, "$HIFI/search/", body = """{"data":{"items":[${hifiItem(42, "One More Time", "Daft Punk", 320, "GBDUW0000053")}]}}""")
        http.json(HttpMethod.Get, "$HIFI/track/?id=42&quality=HI_RES_LOSSLESS", body = btsTrack("https://cdn.test/42.flac"))
        http.json(HttpMethod.Get, "$HIFI/track/?id=42&quality=LOSSLESS", body = btsTrack("https://cdn.test/42.flac"))
        http.json(HttpMethod.Get, "$HIFI/track/?id=42&quality=HIGH", body = btsTrack("https://cdn.test/42.m4a", codecs = "mp4a.40.2"))

        val result = api(http).getStreamsByTrack(daftPunk)

        val streamed = assertIs<AudioSource.Streamed>(result.first())
        assertEquals("v3:hifi-api:42:320000", streamed.id)
        assertEquals("https://resources.tidal.com/images/aa/bb/cc/640x640.jpg", streamed.thumbnails.single().url)
        // Same URL for two qualities is kept once; the AAC one is a separate stream.
        assertEquals(2, streamed.streams.size)
        assertIs<AudioStream.Lossless>(streamed.streams[0])
        val aac = assertIs<AudioStream.Lossy>(streamed.streams[1])
        assertEquals("mp4", aac.container)
    }

    @Test
    fun busyInstanceIsRetriedOn202() = runTest {
        val http = FakeHttp()
        http.json(HttpMethod.Get, "$HIFI/search/", body = """{"data":{"items":[${hifiItem(42, "One More Time", "Daft Punk", 320)}]}}""")
        var tries = 0
        http.on(HttpMethod.Get, "$HIFI/track/?id=42&quality=HI_RES_LOSSLESS") {
            tries++
            if (tries == 1) HttpResponse(202, emptyMap(), "") else HttpResponse(200, emptyMap(), btsTrack("https://cdn.test/42.flac"))
        }
        val net = net(http)
        http.json(HttpMethod.Get, LIST_URL, body = sourcesJson("hifi-api" to HIFI))
        val api = RealAudioAPI(net, SourceStore(net, FakeStorage(), LIST_URL), listOf(HifiApi(net, listOf(0L))))

        val result = api.getStreamsByTrack(daftPunk)

        assertEquals(2, tries)
        assertIs<AudioSource.Streamed>(result.first())
    }

    @Test
    fun coverAndWrongLengthAreNeverPlayed() = runTest {
        val http = FakeHttp()
        http.json(
            HttpMethod.Get, "$MONO/search/tracks",
            body = """{"tracks":[${monochromeItem("1", "One More Time", "Some Cover Band", 320_000)},${monochromeItem("2", "One More Time", "Daft Punk", 600_000)}]}""",
        )
        http.status(HttpMethod.Get, "$MONO/track/", 200)

        assertTrue(api(http).getStreamsByTrack(daftPunk).isEmpty())
    }

    @Test
    fun hostsThatThrowOrAreDownGiveAnEmptyResult() = runTest {
        val http = FakeHttp()
        http.on(HttpMethod.Get, MONO) { throw RuntimeException("connection reset") }
        assertTrue(api(http).getStreamsByTrack(daftPunk).isEmpty())
    }

    @Test
    fun savedMatchIsResolvedAgainstItsSource() = runTest {
        val http = FakeHttp()
        http.status(HttpMethod.Get, "$MONO/track/7", 200, mapOf("content-length" to "40000000"))
        val saved = AudioSource.Basic("v3:monochrome:7:320357", "One More Time", "Daft Punk", null, emptyList(), null, 1f)

        val streamed = api(http).getStreamsOfAudioSource(saved).single()

        assertEquals(44_100, assertIs<AudioStream.Lossless>(streamed.streams.single()).sampleRate)
    }

    @Test
    fun matchFromAnUnknownSourceAsksSpotubeToRematch() = runTest {
        val http = FakeHttp()
        val saved = AudioSource.Basic("v3:napster:abc", "x", null, null, emptyList(), null, 1f)
        assertTrue(api(http).getStreamsOfAudioSource(saved).isEmpty())
    }

    @Test
    fun matchSavedByAnOlderReleaseIsRematched() = runTest {
        val http = FakeHttp()
        http.status(HttpMethod.Get, "$MONO/track/7", 200, mapOf("content-length" to "40000000"))
        val saved = AudioSource.Basic("monochrome:7:320357", "Monoco", "Lorien Testard", null, emptyList(), null, 1f)
        assertTrue(api(http).getStreamsOfAudioSource(saved).isEmpty())
        // 2.1.0 could still pair a YouTube-style title with the wrong song.
        val fromTwoOne = AudioSource.Basic("v2:monochrome:7:320357", "Clair-Obscur", "Lorien Testard", null, emptyList(), null, 1f)
        assertTrue(api(http).getStreamsOfAudioSource(fromTwoOne).isEmpty())
    }

    @Test
    fun anotherTrackByTheSameArtistIsNeverPlayed() = runTest {
        val http = FakeHttp()
        val wanted = track("Sirène - Rouge d'Iris", "Lorien Testard")
        http.json(
            HttpMethod.Get, "$MONO/search/tracks",
            body = """{"tracks":[${monochromeItem("1", "Sirène - Rouge d'Iris", "Lorien Testard", 199_000)},""" +
                """${monochromeItem("2", "Sirène - Robe de Jour", "Lorien Testard", 141_000)},""" +
                """${monochromeItem("3", "Monoco", "Lorien Testard", 190_000)}]}""",
        )
        // The right file is down: the others must not stand in for it.
        http.status(HttpMethod.Get, "$MONO/track/1", 404)
        http.status(HttpMethod.Get, "$MONO/track/", 200)

        assertTrue(api(http).getStreamsByTrack(wanted).isEmpty())
        assertTrue(http.calls.none { it == "GET $MONO/track/2" || it == "GET $MONO/track/3" })
    }

    @Test
    fun sampleRateComesFromTheFlacHeaderAndEveryAskIsLive() = runTest {
        val http = FakeHttp()
        // Bytes 18-19 of a real 24-bit/96 kHz Monochrome file (0x17 0x70); its average
        // bitrate alone (2.07 Mbit/s) reads as 44.1 kHz.
        http.on(HttpMethod.Get, "$MONO/track/7") {
            HttpResponse(206, mapOf("content-range" to "bytes 18-19/42572495"), "\u0017p")
        }
        val api = api(http)
        val saved = AudioSource.Basic("v3:monochrome:7:164318", "Shor-Gul", "Swanand Kirkire", null, emptyList(), null, 1f)

        repeat(3) {
            val stream = assertIs<AudioStream.Lossless>(api.getStreamsOfAudioSource(saved).single().streams.single())
            assertEquals(96_000, stream.sampleRate)
        }
        // Spotube keeps the link and asks again only after it failed: that must check live.
        assertEquals(3, http.calls.count { it.startsWith("GET $MONO/track/7") })
    }

    @Test
    fun headerBytesMangledByTextDecodingStillGiveTheRate() {
        // 44.1 kHz is 0x0A 0xC4: the host's UTF-8 decoding turns 0xC4 into U+FFFD.
        assertEquals(44_100, Monochrome.sampleRateFromHeader("\n\uFFFD"))
        assertEquals(48_000, Monochrome.sampleRateFromHeader("\u000B\uFFFD"))
        assertEquals(192_000, Monochrome.sampleRateFromHeader("\u002E\uFFFD"))
        // Not a FLAC header (byte 19 contradicts byte 18), or not 2 bytes: fall back to the guess.
        assertEquals(null, Monochrome.sampleRateFromHeader("\u0017x"))
        assertEquals(null, Monochrome.sampleRateFromHeader("\n"))
        assertEquals(null, Monochrome.sampleRateFromHeader(""))
    }
}
