/*
 * Ported from Spotube's built-in NewPipe audio source
 * (team-spotube/spotube, composeApp/.../plugin_apis/newpipe_yt/RealNewPipeAudioAPI.kt @ 8fbb86ea).
 * Copyright (C) 2026 Kingkor Roy Tirtho and Spotube Contributors. AGPL-3.0-or-later.
 *
 * Changes from upstream: calls the host's NewPipeAPI instead of NewPipeService, uses the
 * plugin Logger, and drops the third-party ISRC lookup (only the track's own ISRC is used).
 */
package io.github.kipavy.lossless_sources.audio

import org.spotube.plugin_interfaces.extras.logger.Logger
import org.spotube.plugin_interfaces.host_apis.NewPipeAPI
import org.spotube.plugin_interfaces.host_apis.NewPipeSearchKind
import org.spotube.plugin_interfaces.host_apis.NewPipeVideoInfo
import org.spotube.plugin_interfaces.host_apis.NewPipeVideoSearchResult
import org.spotube.plugin_interfaces.plugin_apis.audio.AudioAPI
import org.spotube.plugin_interfaces.plugin_apis.audio.AudioFormat
import org.spotube.plugin_interfaces.plugin_apis.audio.AudioQuality
import org.spotube.plugin_interfaces.plugin_apis.audio.AudioSource
import org.spotube.plugin_interfaces.plugin_apis.metadata.common.Thumbnail
import org.spotube.plugin_interfaces.plugin_apis.metadata.track.MetadataTrack

/** A YouTube video id: what the host hands back for a match this module made. */
val YOUTUBE_ID = Regex("^[a-zA-Z0-9_-]{11}$")

class NewPipeYouTube(private val newPipe: NewPipeAPI) : AudioAPI {
    private val logger = Logger("NewPipeYouTube")

    companion object {
        private val isrcRegex = Regex("^[A-Z]{2}[A-Z0-9]{3}\\d{7}$")
        private const val minConfidence = 0.3f
        private const val confidentMatch = 0.6f
    }

    private fun normalize(value: String): String =
        value.lowercase()
            .replace(Regex("[^\\p{L}\\p{N}]+"), " ")
            .trim()

    /** Drops "(feat. X)", "[Remastered]" style suffixes so the core title can be matched. */
    private fun coreTitle(title: String): String =
        normalize(title.replace(Regex("[(\\[].*?[)\\]]"), " "))

    private fun transformVideo(track: MetadataTrack, video: NewPipeVideoSearchResult): AudioSource.Basic {
        var confidence = 0f

        val videoTitle = normalize(video.title)
        val isTopicChannel = video.uploader.trim().endsWith("- Topic", ignoreCase = true)
        val uploader = normalize(video.uploader.replace(Regex("(?i)\\s*-\\s*topic$"), ""))
        val artistNames = track.artists.map { normalize(it.name) }.filter { it.isNotEmpty() }
        val title = coreTitle(track.title)

        val videoTokens = videoTitle.split(' ').toSet()
        val isTitleMatch = title.isNotEmpty() &&
            (title in videoTitle || title.split(' ').all { it in videoTokens })
        val isArtistInTitle = artistNames.any { it in videoTitle }
        val isAlbumInTitle = track.album?.title?.let { normalize(it) }
            ?.takeIf { it.isNotEmpty() }?.let { it in videoTitle } ?: false
        val isUploaderMatch = uploader.isNotEmpty() && artistNames.any { it in uploader || uploader in it }
        // Unknown duration (0) must neither reward nor punish
        val durationDiff = if (video.durationMs > 0) kotlin.math.abs(video.durationMs - track.durationMs) else Long.MAX_VALUE

        if (isTitleMatch) confidence += 0.3f
        if (isUploaderMatch) confidence += 0.3f
        if (durationDiff <= 10_000) confidence += 0.2f
        else if (durationDiff <= 30_000) confidence += 0.1f
        if (isArtistInTitle) confidence += 0.1f
        if (isAlbumInTitle) confidence += 0.1f
        // Auto-generated "Artist - Topic" uploads are the studio audio, preferred over videos
        if (isTopicChannel && isUploaderMatch) confidence += 0.1f
        confidence = confidence.coerceAtMost(1f)

        logger.i {
            "[Match] video id=${video.id} title='${video.title}' uploader='${video.uploader}' " +
                "durationMs=${video.durationMs} vs track '${track.title}' ${track.artists.map { it.name }} " +
                "durationMs=${track.durationMs}: titleMatch=$isTitleMatch uploaderMatch=$isUploaderMatch " +
                "topic=$isTopicChannel artistInTitle=$isArtistInTitle albumInTitle=$isAlbumInTitle " +
                "durationDiffMs=$durationDiff => confidence=$confidence"
        }

        return AudioSource.Basic(
            id = video.id,
            title = video.title,
            artist = video.uploader,
            album = null,
            thumbnails = listOf(Thumbnail(url = video.thumbnailUrl, width = 300, height = 300)),
            externalUri = "https://www.youtube.com/watch?v=${video.id}",
            confidence = confidence,
        )
    }

    override val supportedQualities: List<AudioFormat> = listOf(
        AudioFormat(
            codec = "opus", container = "webm", qualities = listOf(
                AudioQuality.Lossy(bitrate = 44_000),
                AudioQuality.Lossy(bitrate = 96_000),
                AudioQuality.Lossy(bitrate = 128_000),
                AudioQuality.Lossy(bitrate = 256_000),
            )
        ),
        AudioFormat(
            codec = "aac", container = "mp4", qualities = listOf(
                AudioQuality.Lossy(bitrate = 44_000),
                AudioQuality.Lossy(bitrate = 96_000),
                AudioQuality.Lossy(bitrate = 128_000),
                AudioQuality.Lossy(bitrate = 256_000),
            )
        ),
    )

    private fun NewPipeVideoInfo.toStreamed(confidence: Float) = AudioSource.Streamed(
        id = id,
        title = title,
        artist = uploader,
        album = null,
        thumbnails = listOf(Thumbnail(url = thumbnailUrl, width = 300, height = 300)),
        externalUri = "https://www.youtube.com/watch?v=$id",
        confidence = confidence,
        streams = audioStreams,
    )

    override suspend fun getStreamsByTrack(track: MetadataTrack): List<AudioSource> {
        val uri = track.externalUri
        val isYouTubeUrl = uri != null && (uri.contains("youtube.com") || uri.contains("youtu.be"))
        if (track.id.matches(YOUTUBE_ID) || isYouTubeUrl) {
            logger.i { "'${track.title}': track is a YouTube video, fetching it directly" }
            return listOf(newPipe.getVideoInfo(track.id).toStreamed(1.0f))
        }

        val isrcCode = track.isrcCode
            ?.trim()?.uppercase()?.replace("-", "")
            ?.takeIf { isrcRegex.matches(it) }
        val artistText = track.artists.joinToString(" ") { it.name }.trim()
        val firstArtist = track.artists.firstOrNull()?.name?.trim().orEmpty()
        val plainTitle = track.title.replace(Regex("[(\\[].*?[)\\]]"), " ").replace(Regex("\\s+"), " ").trim()

        // Ordered from most to least trusted. The ISRC is only a hint: a text search for it on
        // YouTube Music often returns unrelated songs, so every step is scored against the track
        // and the next step runs until one result clears [confidentMatch].
        val plan = buildList {
            if (isrcCode != null) add("isrc" to (isrcCode to NewPipeSearchKind.SONGS))
            add("songs: title+artist" to ("${track.title} $artistText".trim() to NewPipeSearchKind.SONGS))
            if (plainTitle.isNotEmpty() && firstArtist.isNotEmpty() && plainTitle != track.title) {
                add("songs: plain title+first artist" to ("$plainTitle $firstArtist" to NewPipeSearchKind.SONGS))
            }
            add("videos: title+artist" to ("${track.title} $artistText".trim() to NewPipeSearchKind.VIDEOS))
            add("songs: title only" to (plainTitle.ifEmpty { track.title } to NewPipeSearchKind.SONGS))
        }

        val sources = linkedMapOf<String, AudioSource.Basic>()
        val searched = mutableSetOf<Pair<String, NewPipeSearchKind>>()
        // Results of the text searches in YouTube's relevance order, used if nothing scores well
        val textSearchResults = linkedMapOf<String, AudioSource.Basic>()
        for ((stage, request) in plan) {
            if (sources.values.any { it.confidence >= confidentMatch }) break
            if (!searched.add(request)) continue
            val (query, kind) = request
            val raw = try {
                newPipe.searchVideos(query, kind)
            } catch (error: Exception) {
                if (error is kotlin.coroutines.cancellation.CancellationException) throw error
                logger.w { "[Search] stage '$stage' failed for '$query' ($kind): $error" }
                emptyList()
            }
            val scored = raw.map { transformVideo(track, it) }
            logger.i { "[Search] stage '$stage' query='$query' -> ${raw.size} results, best=${scored.maxOfOrNull { it.confidence }}" }
            if (stage != "isrc") scored.forEach { if (it.id !in textSearchResults) textSearchResults[it.id] = it }
            scored.forEach { s ->
                val existing = sources[s.id]
                if (existing == null || existing.confidence < s.confidence) sources[s.id] = s
            }
        }

        val ranked = sources.values.sortedByDescending { it.confidence }
        val matched = ranked.filter { it.confidence >= minConfidence }
        if (matched.isNotEmpty()) {
            logger.i { "[Search] '${track.title}': ${matched.size} match(es), best ${matched.first().id} conf=${matched.first().confidence}" }
            return matched.take(5)
        }

        // Nothing scored well. Playing YouTube's best text-search guess beats failing playback,
        // and ISRC results are skipped because an ISRC text search tends to return unrelated songs.
        val fallback = textSearchResults.values.toList()
            .sortedByDescending { it.confidence } // stable: ties keep YouTube's relevance order
            .take(5)
            .ifEmpty { ranked.take(5) }
        logger.w {
            "[Search] no confident match for '${track.title}'; best guesses: " +
                fallback.joinToString { "${it.id} conf=${it.confidence} '${it.title}'" }
        }
        return fallback
    }

    override suspend fun search(query: String): List<AudioSource> {
        val trimmed = query.trim()
        if (trimmed.isEmpty()) return emptyList()
        val results = linkedMapOf<String, AudioSource.Basic>()
        for (kind in listOf(NewPipeSearchKind.SONGS, NewPipeSearchKind.VIDEOS)) {
            val found = try {
                newPipe.searchVideos(trimmed, kind)
            } catch (error: Exception) {
                if (error is kotlin.coroutines.cancellation.CancellationException) throw error
                emptyList()
            }
            for (video in found) {
                if (video.id in results) continue
                results[video.id] = AudioSource.Basic(
                    id = video.id,
                    title = video.title,
                    artist = video.uploader,
                    album = null,
                    thumbnails = listOf(Thumbnail(url = video.thumbnailUrl, width = 300, height = 300)),
                    externalUri = "https://www.youtube.com/watch?v=${video.id}",
                    confidence = 1f,
                )
            }
        }
        return results.values.take(20)
    }

    override suspend fun getStreamsOfAudioSource(source: AudioSource.Basic): List<AudioSource.Streamed> =
        listOf(newPipe.getVideoInfo(source.id).toStreamed(source.confidence))
}
