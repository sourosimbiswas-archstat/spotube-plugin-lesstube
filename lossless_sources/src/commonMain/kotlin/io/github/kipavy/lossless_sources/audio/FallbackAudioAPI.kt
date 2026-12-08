package io.github.kipavy.lossless_sources.audio

import kotlinx.coroutines.withTimeoutOrNull
import kotlin.time.Clock
import kotlin.time.ExperimentalTime
import kotlin.time.TimeSource
import org.spotube.plugin_interfaces.extras.logger.Logger
import org.spotube.plugin_interfaces.host_apis.PersistedStorageAPI
import org.spotube.plugin_interfaces.plugin_apis.audio.AudioAPI
import org.spotube.plugin_interfaces.plugin_apis.audio.AudioFormat
import org.spotube.plugin_interfaces.plugin_apis.audio.AudioSource
import org.spotube.plugin_interfaces.plugin_apis.metadata.track.MetadataTrack

/** Whole lossless stage, however many sources it tries (user choice: 10s). */
const val LOSSLESS_STAGE_MS = 10_000L

/** Guard against a hung YouTube lookup only; generous so slow lookups still play (user choice). */
const val YOUTUBE_STAGE_MS = 20_000L

/** A track that only YouTube had gets lossless searched again at most this often (user choice: daily). */
const val LOSSLESS_RECHECK_MS = 24L * 60 * 60 * 1000

/**
 * Prefix of a YouTube candidate the user may pick by hand (alternatives, manual search).
 * The one YouTube match picked automatically keeps a bare video id, so a saved bare id
 * means "automatic" and gets lossless re-checked, while a pick by hand sticks.
 */
const val YOUTUBE_PICK = "yt-pick:"

private const val CHECKED_KEY = "lossless-checked:"

/**
 * Lossless first, YouTube only when lossless has nothing playable. Spotube calls one
 * audio plugin per track, so the order is enforced here. Never throws to the host.
 */
@OptIn(ExperimentalTime::class)
class FallbackAudioAPI(
    private val lossless: AudioAPI,
    private val youtube: AudioAPI,
    /** When lossless last came up empty for a YouTube match, by video id. */
    private val storage: PersistedStorageAPI,
    /** Lossless transport failures so far (Net.failures), to log network trouble distinctly. */
    private val losslessFailures: () -> Int = { 0 },
    private val losslessStageMs: Long = LOSSLESS_STAGE_MS,
    private val youtubeStageMs: Long = YOUTUBE_STAGE_MS,
    private val now: () -> Long = { Clock.System.now().toEpochMilliseconds() },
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
            }.let { found ->
                // Only the first is played automatically; the rest are choices the user may make.
                found.firstOrNull()?.let { markChecked(it.id) }
                found.mapIndexed { i, source -> if (i == 0) source else source.withId(YOUTUBE_PICK + source.id) }
            }
            is Stage.TimedOut -> emptyList<AudioSource>()
                .also { logger.w { "$ytName: YouTube timed out after ${youtubeStageMs}ms, both providers empty" } }
            is Stage.Failed -> emptyList<AudioSource>()
                .also { logger.e({ "$ytName: YouTube error, both providers empty" }, fromYouTube.error) }
        }
    }

    /**
     * Saved matches go back to the provider that made them; YouTube ids are video ids. An empty
     * answer makes Spotube match the track again, which starts with lossless: done for an
     * automatic YouTube match once its daily re-check is due, so lossless gets the track
     * back once a source has it.
     */
    override suspend fun getStreamsOfAudioSource(source: AudioSource.Basic): List<AudioSource.Streamed> {
        val picked = source.id.startsWith(YOUTUBE_PICK)
        val videoId = source.id.removePrefix(YOUTUBE_PICK)
        if (!videoId.matches(YOUTUBE_ID)) return saved(source, lossless, losslessStageMs, source)

        if (!picked && recheckDue(videoId)) {
            logger.i { "saved YouTube match $videoId: lossless re-check due, asking Spotube to match again" }
            return emptyList()
        }
        return saved(source.withId(videoId), youtube, youtubeStageMs, source)
            .map { it.copy(id = source.id) }
    }

    private suspend fun saved(
        ask: AudioSource.Basic,
        provider: AudioAPI,
        timeoutMs: Long,
        original: AudioSource.Basic,
    ): List<AudioSource.Streamed> = when (val result = stage(timeoutMs) { provider.getStreamsOfAudioSource(ask) }) {
        is Stage.Found -> result.sources
        is Stage.TimedOut -> emptyList<AudioSource.Streamed>().also { logger.w { "saved match ${original.id}: timed out" } }
        is Stage.Failed -> emptyList<AudioSource.Streamed>().also { logger.e({ "saved match ${original.id}: error" }, result.error) }
    }

    /** Manual search in Spotube's "alternative sources" goes to YouTube, which can search freely. */
    override suspend fun search(query: String): List<AudioSource> =
        (stage(youtubeStageMs) { youtube.search(query) } as? Stage.Found)?.sources.orEmpty()
            .map { it.withId(YOUTUBE_PICK + it.id) }

    private suspend fun recheckDue(videoId: String): Boolean {
        val last = runCatching { storage.getString(CHECKED_KEY + videoId) }.getOrNull()?.toLongOrNull()
            ?: return true
        return now() - last !in 0 until LOSSLESS_RECHECK_MS
    }

    // shortcut: one small storage key per YouTube-only track, never pruned; prune if libraries reach tens of thousands.
    private suspend fun markChecked(videoId: String) {
        if (!videoId.matches(YOUTUBE_ID)) return
        runCatching { storage.putString(CHECKED_KEY + videoId, now().toString()) }
    }

    private fun AudioSource.withId(id: String): AudioSource = when (this) {
        is AudioSource.Basic -> copy(id = id)
        is AudioSource.Streamed -> copy(id = id)
    }

    private fun AudioSource.Basic.withId(id: String) = copy(id = id)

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
