package io.github.kipavy.lossless_sources

import io.github.kipavy.lossless_sources.audio.FallbackAudioAPI
import io.github.kipavy.lossless_sources.audio.LOSSLESS_STAGE_MS
import io.github.kipavy.lossless_sources.audio.NewPipeYouTube
import io.github.kipavy.lossless_sources.core.Net
import io.github.kipavy.lossless_sources.core.REQUEST_TIMEOUT_MS
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import org.spotube.plugin_interfaces.host_apis.HttpClientAPI
import org.spotube.plugin_interfaces.host_apis.HttpMethod
import org.spotube.plugin_interfaces.host_apis.HttpResponse
import org.spotube.plugin_interfaces.host_apis.NewPipeAPI
import org.spotube.plugin_interfaces.host_apis.NewPipeSearchKind
import org.spotube.plugin_interfaces.host_apis.NewPipeVideoInfo
import org.spotube.plugin_interfaces.host_apis.NewPipeVideoSearchResult
import org.spotube.plugin_interfaces.plugin_apis.audio.AudioAPI
import org.spotube.plugin_interfaces.plugin_apis.audio.AudioFormat
import org.spotube.plugin_interfaces.plugin_apis.audio.AudioSource
import org.spotube.plugin_interfaces.plugin_apis.audio.AudioStream
import org.spotube.plugin_interfaces.plugin_apis.metadata.track.MetadataTrack
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

private class FakeAudio(private val answer: suspend (MetadataTrack) -> List<AudioSource>) : AudioAPI {
    var calls = 0
    val savedLookups = mutableListOf<String>()
    override val supportedQualities: List<AudioFormat> = emptyList()
    override suspend fun getStreamsByTrack(track: MetadataTrack): List<AudioSource> { calls++; return answer(track) }
    override suspend fun getStreamsOfAudioSource(source: AudioSource.Basic): List<AudioSource.Streamed> {
        savedLookups.add(source.id); return emptyList()
    }
}

private fun basic(id: String) = AudioSource.Basic(id, "t", "a", null, emptyList(), null, 0.8f)
private fun streamed(id: String) = AudioSource.Streamed(
    id, "t", "a", null, emptyList(), null, 1f,
    listOf(AudioStream.Lossless("https://x/f.flac", "flac", "flac", sampleRate = 44_100, channels = 2)),
)

class FallbackTest {
    private val song = track("Song", "Artist", durationMs = 200_000)

    @Test // 1 and 3: lossless hit wins, YouTube never called
    fun losslessHitSkipsYouTube() = runTest {
        val yt = FakeAudio { listOf(basic("dQw4w9WgXcQ")) }
        val result = FallbackAudioAPI(FakeAudio { listOf(streamed("v3:monochrome:1:200000")) }, yt).getStreamsByTrack(song)
        assertEquals("v3:monochrome:1:200000", result.single().id)
        assertEquals(0, yt.calls)
    }

    @Test // 2: lossless empty -> YouTube
    fun losslessMissFallsBack() = runTest {
        val result = FallbackAudioAPI(FakeAudio { emptyList() }, FakeAudio { listOf(basic("dQw4w9WgXcQ")) })
            .getStreamsByTrack(song)
        assertEquals("dQw4w9WgXcQ", result.single().id)
    }

    @Test // 2: a lossless exception also falls back
    fun losslessErrorFallsBack() = runTest {
        val result = FallbackAudioAPI(FakeAudio { error("boom") }, FakeAudio { listOf(basic("dQw4w9WgXcQ")) })
            .getStreamsByTrack(song)
        assertEquals(1, result.size)
    }

    @Test // 4: both empty or failing -> empty, no throw
    fun bothEmptyOrFailingIsEmpty() = runTest {
        assertTrue(FallbackAudioAPI(FakeAudio { emptyList() }, FakeAudio { emptyList() }).getStreamsByTrack(song).isEmpty())
        assertTrue(FallbackAudioAPI(FakeAudio { error("a") }, FakeAudio { error("b") }).getStreamsByTrack(song).isEmpty())
    }

    @Test // 5: dead lossless source -> fallback fires at the stage cap
    fun hungLosslessTimesOutThenFallsBack() = runTest {
        val result = FallbackAudioAPI(FakeAudio { awaitCancellation() }, FakeAudio { listOf(basic("dQw4w9WgXcQ")) })
            .getStreamsByTrack(song)
        assertEquals(1, result.size)
        assertEquals(LOSSLESS_STAGE_MS, currentTime)
    }

    @Test
    fun savedMatchesGoBackToTheirProvider() = runTest {
        val lossless = FakeAudio { emptyList() }
        val yt = FakeAudio { emptyList() }
        val api = FallbackAudioAPI(lossless, yt)
        api.getStreamsOfAudioSource(basic("dQw4w9WgXcQ"))
        api.getStreamsOfAudioSource(basic("v3:monochrome:1:200000"))
        assertEquals(listOf("dQw4w9WgXcQ"), yt.savedLookups)
        assertEquals(listOf("v3:monochrome:1:200000"), lossless.savedLookups)
    }

    @Test // per-request cap: one dead host costs at most REQUEST_TIMEOUT_MS and counts as a failure
    fun netRequestTimesOut() = runTest {
        val hung = object : HttpClientAPI {
            override suspend fun request(method: HttpMethod, url: String, requestHeaders: Map<String, String>?, body: String?): HttpResponse =
                awaitCancellation()
        }
        val net = Net(hung)
        assertNull(net.get("https://dead.test"))
        assertEquals(REQUEST_TIMEOUT_MS, currentTime)
        assertEquals(1, net.failures)
    }
}

private class FakeNewPipe(private val results: List<NewPipeVideoSearchResult>) : NewPipeAPI {
    val queries = mutableListOf<String>()
    override suspend fun searchVideos(query: String, kind: NewPipeSearchKind): List<NewPipeVideoSearchResult> {
        queries.add(query); return results
    }
    override suspend fun getVideoInfo(id: String) = NewPipeVideoInfo(id, "t", "u", "up", 0, "", emptyList(), emptyList())
}

private fun video(id: String, title: String, uploader: String, durationMs: Long) =
    NewPipeVideoSearchResult(id, title, "https://www.youtube.com/watch?v=$id", uploader, durationMs, "")

class NewPipeYouTubeTest {
    @Test
    fun topicUploadOutranksCover() = runTest {
        val np = FakeNewPipe(listOf(
            video("cover000001", "Song (cover)", "Someone Else", 230_000),
            video("topic000001", "Song", "Artist - Topic", 200_500),
        ))
        val result = NewPipeYouTube(np).getStreamsByTrack(track("Song", "Artist", durationMs = 200_000, isrc = "USABC2400001"))
        assertEquals("topic000001", result.first().id)
        assertEquals("USABC2400001", np.queries.first()) // ISRC searched first when present
    }

    @Test // user choice: play YouTube's best guess rather than nothing
    fun weakMatchStillReturnsBestGuess() = runTest {
        val np = FakeNewPipe(listOf(video("other000001", "Unrelated", "Nobody", 0)))
        assertEquals("other000001", NewPipeYouTube(np).getStreamsByTrack(track("Nonexistent", "Ghost")).single().id)
    }
}
