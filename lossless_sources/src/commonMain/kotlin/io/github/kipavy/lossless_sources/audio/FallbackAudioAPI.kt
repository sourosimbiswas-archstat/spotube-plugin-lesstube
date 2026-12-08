package io.github.kipavy.lossless_sources.audio

import kotlinx.coroutines.withTimeoutOrNull
import kotlin.time.TimeSource
import org.spotube.plugin_interfaces.extras.logger.Logger
import org.spotube.plugin_interfaces.plugin_apis.audio.AudioAPI
import org.spotube.plugin_interfaces.plugin_apis.audio.AudioFormat
import org.spotube.plugin_interfaces.plugin_apis.audio.AudioSource
import org.spotube.plugin_interfaces.plugin_apis.metadata.track.MetadataTrack

/** Whole lossless stage, however many sources it tries (user choice: 10s). */
const val LOSSLESS_STAGE_MS = 10_000L

/** Guard against a hung YouTube lookup only; generous so slow lookups still play (user choice). */
const val YOUTUBE_STAGE_MS = 20_000L

/**
 * Lossless first, YouTube only when lossless has nothing playable. Spotube calls one
 * audio plugin per track, so the order is enforced here. Never throws to the host.
 */
class FallbackAudioAPI(
    private val lossless: AudioAPI,
    private val youtube: AudioAPI,
    /** Lossless transport failures so far (Net.failures), to log network trouble distinctly. */
    private val losslessFailures: () -> Int = { 0 },
    private val losslessStageMs: Long = LOSSLESS_STAGE_MS,
    private val youtubeStageMs: Long = YOUTUBE_STAGE_MS,
) : AudioAPI {
    private val logger = Logger("Fallback")

    // Union of both providers' formats, so Spotube offers FLAC and YouTube's lossy ones.
    override val supportedQualities: List<AudioFormat> =
        (lossless.supportedQualities + youtube.supportedQualities)
            .groupBy { it.codec to it.container }
            .map { (key, formats) -> AudioFormat(key.first, key.second, formats.flatMap { it.qualities }.distinct()) }

    override suspend fun getStreamsByTrack(track: MetadataTrack): List<AudioSource> {
        val title = "'${track.title}'"

        val failuresBefore = losslessFailures()
        val losslessStart = TimeSource.Monotonic.markNow()
        val fromLossless = stage(losslessStageMs) { lossless.getStreamsByTrack(track) }
        val name = "$title [lossless ${losslessStart.elapsedNow().inWholeMilliseconds}ms]"
        when {
            fromLossless is Stage.Found && fromLossless.sources.isNotEmpty() -> {
                logger.i { "$name: lossless hit, YouTube not called" }
                return fromLossless.sources
            }
            fromLossless is Stage.TimedOut ->
                logger.w { "$name: lossless timed out after ${losslessStageMs}ms, falling back to YouTube" }
            fromLossless is Stage.Failed ->
                logger.e({ "$name: lossless error, falling back to YouTube" }, fromLossless.error)
            losslessFailures() > failuresBefore ->
                logger.w { "$name: lossless network/timeout errors (${losslessFailures() - failuresBefore}), no match, falling back to YouTube" }
            else ->
                logger.i { "$name: lossless no match, falling back to YouTube" }
        }

        val youtubeStart = TimeSource.Monotonic.markNow()
        val fromYouTube = stage(youtubeStageMs) { youtube.getStreamsByTrack(track) }
        val ytName = "$name [youtube ${youtubeStart.elapsedNow().inWholeMilliseconds}ms]"
        return when (fromYouTube) {
            is Stage.Found -> fromYouTube.sources.also {
                if (it.isEmpty()) logger.w { "$ytName: YouTube no match, both providers empty" }
                else logger.i { "$ytName: YouTube fallback, ${it.size} candidate(s)" }
            }
            is Stage.TimedOut -> emptyList<AudioSource>()
                .also { logger.w { "$ytName: YouTube timed out after ${youtubeStageMs}ms, both providers empty" } }
            is Stage.Failed -> emptyList<AudioSource>()
                .also { logger.e({ "$ytName: YouTube error, both providers empty" }, fromYouTube.error) }
        }
    }

    /** Saved matches go back to the provider that made them: YouTube ids are 11-char video ids. */
    override suspend fun getStreamsOfAudioSource(source: AudioSource.Basic): List<AudioSource.Streamed> {
        val provider = if (source.id.matches(YOUTUBE_ID)) youtube else lossless
        return when (val result = stage(youtubeStageMs) { provider.getStreamsOfAudioSource(source) }) {
            is Stage.Found -> result.sources
            is Stage.TimedOut -> emptyList<AudioSource.Streamed>().also { logger.w { "saved match ${source.id}: timed out" } }
            is Stage.Failed -> emptyList<AudioSource.Streamed>().also { logger.e({ "saved match ${source.id}: error" }, result.error) }
        }
    }

    /** Manual search in Spotube's "alternative sources" goes to YouTube, which can search freely. */
    override suspend fun search(query: String): List<AudioSource> =
        (stage(youtubeStageMs) { youtube.search(query) } as? Stage.Found)?.sources.orEmpty()

    private sealed interface Stage<out T> {
        data class Found<T>(val sources: List<T>) : Stage<T>
        data object TimedOut : Stage<Nothing>
        data class Failed(val error: Exception) : Stage<Nothing>
    }

    private suspend fun <T> stage(timeoutMs: Long, block: suspend () -> List<T>): Stage<T> = try {
        withTimeoutOrNull(timeoutMs) { Stage.Found(block()) } ?: Stage.TimedOut
    } catch (error: Exception) {
        if (error is kotlin.coroutines.cancellation.CancellationException) throw error
        Stage.Failed(error)
    }
}
