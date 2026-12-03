package dev.t2u.media

/**
 * A video to stream to a speaker. [format] is `adts` or `mp3` (ffmpeg pipes) or `direct` (a relay of YouTube's own
 * URL; then [ext] and [sourceMime] name the source container, e.g. `m4a` and `audio/mp4`). [startAt] is the offset in
 * seconds for streams the speaker cannot seek, [onRequest] runs once per GET (mediaServer.js `entry.onRequest`).
 * [onFailure] runs when a GET of this entry is answered with a 5xx (every ffmpeg attempt or the upstream fetch failed),
 * so the renderer can step to the next format without waiting out the start timeout.
 */
data class VideoEntry(
    val videoId: String,
    val format: String,
    val startAt: Int = 0,
    val ext: String? = null,
    val sourceMime: String? = null,
    val onRequest: (() -> Unit)? = null,
    val onFailure: (() -> Unit)? = null,
    /**
     * Runs when a GET of this entry is answered 503 because the server is at its ffmpeg limit. That is not a failure of the
     * format, so [onFailure] does not run; the renderer may try the same format again later.
     */
    val onBusy: (() -> Unit)? = null,
    /**
     * Runs with true when an attempt to produce this stream failed and the next one has begun (a refused URL, then a fresh
     * extraction that can take many seconds), and with false when a byte is on its way or the ladder is over. It also runs
     * with true while a bounded cold fill makes the part the speaker asked for, since nothing is sent until it ends. The
     * speaker is waiting on a stream that is still being made, so the renderer must not take its silence for a format it
     * cannot play.
     */
    val onRecovering: ((Boolean) -> Unit)? = null,
    /**
     * Runs, just before [onFailure], when every attempt failed because YouTube refused the stream (a 403 or 410). The format is
     * not at fault, so the renderer should end the cast instead of trying the same source in another format.
     */
    val onUpstreamRefused: (() -> Unit)? = null,
    /**
     * Runs when a GET of this stream has ended, with the number of bytes that went to the speaker. Zero means the server had
     * nothing to send (the audio source gave no data in time), which is not the speaker's doing.
     */
    val onResponseEnd: ((Long) -> Unit)? = null,
)

/** What the renderer side needs from the media server: hand a video over, get the path to give the speaker. */
interface MediaRegistrar {
    /**
     * Builds whatever [entry]'s format needs before the URL is handed to a speaker: the file formats (mp4)
     * are downloaded and converted here. The renderer calls it before [registerVideo], so the speaker's start clock
     * does not include the build. The default does nothing, so stubs that implement only [registerVideo] keep compiling.
     */
    suspend fun prepare(entry: VideoEntry) {}

    /** Registers before preparing so file ownership survives cancellation and concurrent requests. */
    suspend fun prepareAndRegister(entry: VideoEntry): String {
        prepare(entry)
        return registerVideo(entry)
    }

    /**
     * The file formats already built and cached for [videoId], best first. Auto mode plays one of these (when the speaker takes
     * it) instead of building the format the priority list would pick. The default is empty, for stubs.
     */
    fun cachedFormats(videoId: String): List<String> = emptyList()

    /** @return `/stream/<token>.<ext>`. @throws IllegalArgumentException for an invalid ID or a non-pipe format. */
    fun registerVideo(entry: VideoEntry): String

    /**
     * The renderer no longer needs the stream at [path] (a newer track replaced it, or the speaker was stopped or cleared):
     * whatever the server holds for it in memory can go. The token itself stays registered, so a speaker that
     * still asks for it is served. A file stream's file can be evicted by the cache from now on (the playing and the
     * prefetched file are pinned from [registerVideo] until this call). The default does nothing, so stubs that implement
     * only [registerVideo] keep compiling.
     */
    fun release(path: String) {}
}
