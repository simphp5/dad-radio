package com.fmbox.radio

import android.util.Log
import org.schabi.newpipe.extractor.NewPipe
import org.schabi.newpipe.extractor.ServiceList
import org.schabi.newpipe.extractor.downloader.Downloader
import org.schabi.newpipe.extractor.downloader.Request
import org.schabi.newpipe.extractor.downloader.Response
import org.schabi.newpipe.extractor.exceptions.ReCaptchaException
import org.schabi.newpipe.extractor.localization.ContentCountry
import org.schabi.newpipe.extractor.localization.Localization
import org.schabi.newpipe.extractor.services.youtube.YoutubeParsingHelper
import org.schabi.newpipe.extractor.stream.DeliveryMethod
import org.schabi.newpipe.extractor.stream.StreamInfo
import org.schabi.newpipe.extractor.stream.StreamInfoItem
import org.schabi.newpipe.extractor.stream.StreamType
import java.net.HttpURLConnection
import java.net.URL

/**
 * YouTube search and stream links through NewPipeExtractor (the library behind the NewPipe app).
 * Runs on a background thread only (network).
 * Note: playing YouTube outside YouTube's own apps is against YouTube's terms. Fine for family use,
 * but it can break when YouTube changes: then update NewPipeExtractor in app/build.gradle.kts.
 */
object Media {
    private const val TAG = "media"
    const val BROWSER_UA = "Mozilla/5.0 (Windows NT 10.0; Win64; x64; rv:128.0) Gecko/20100101 Firefox/128.0"
    private var ready = false

    /** A playable link: url plus the user agent the player must send. */
    data class Playable(val url: String, val userAgent: String, val live: Boolean,
                        val title: String = "", val description: String = "", val uploader: String = "", val seconds: Long = 0)

    @Synchronized
    fun init() {
        if (ready) return
        NewPipe.init(HttpDownloader, Localization("ta", "IN"), ContentCountry("IN"))
        ready = true
    }

    /** YouTube search, skipping shorts (under 60 s). */
    fun search(query: String, n: Int = 8, liveOnly: Boolean = false): List<YtItem> = runCatching {
        init()
        val ex = ServiceList.YouTube.getSearchExtractor(query, listOf("videos"), "")
        ex.fetchPage()
        ex.initialPage.items.filterIsInstance<StreamInfoItem>()
            .filter { if (liveOnly) it.streamType == StreamType.LIVE_STREAM else (it.duration <= 0 || it.duration >= 60) }
            .take(n)
            .map { YtItem(it.name, it.url) }
            .also { Log.i(TAG, "search '$query': ${it.size} results") }
    }.getOrElse { Log.w(TAG, "search failed", it); emptyList() }

    /** Find a running live stream for a TV channel. */
    fun findLive(name: String): YtItem? {
        val live = search("$name live", 10, liveOnly = true)
        if (live.isNotEmpty()) return live[0]
        return search("$name live", 10).firstOrNull { r ->
            listOf("live", "லைவ்", "நேரலை").any { r.title.lowercase().contains(it) }
        }
    }

    /** Turn a YouTube page URL into an audio link the player can open. */
    fun resolve(pageUrl: String): Playable? = runCatching {
        init()
        val info = StreamInfo.getInfo(ServiceList.YouTube, pageUrl)
        val live = info.streamType == StreamType.LIVE_STREAM || info.streamType == StreamType.AUDIO_LIVE_STREAM
        val hls: String = info.hlsUrl ?: ""
        val progressive: String? = info.audioStreams
            .filter { it.isUrl && it.deliveryMethod == DeliveryMethod.PROGRESSIVE_HTTP }
            .minByOrNull { kotlin.math.abs(it.averageBitrate - 128) }   // about 128 kbps is plenty
            ?.content
        val url: String = when {
            live && hls.isNotEmpty() -> hls
            progressive != null -> progressive
            hls.isNotEmpty() -> hls
            else -> return null
        }
        Playable(url, userAgentFor(url), live, info.name ?: "", runCatching { info.description?.content ?: "" }.getOrDefault(""),
            info.uploaderName ?: "", info.duration)
    }.getOrElse { Log.w(TAG, "resolve failed $pageUrl", it); null }

    /** YouTube checks that the player sends the same app name that NewPipe used to get the link. */
    private fun userAgentFor(url: String): String = runCatching {
        if (YoutubeParsingHelper.isVisionOsStreamingUrl(url)) YoutubeParsingHelper.getVisionOsUserAgent(null) else BROWSER_UA
    }.getOrDefault(BROWSER_UA)

    /** Plain HTTP for NewPipeExtractor. */
    object HttpDownloader : Downloader() {
        override fun execute(request: Request): Response {
            val c = URL(request.url()).openConnection() as HttpURLConnection
            c.connectTimeout = 15000
            c.readTimeout = 20000
            c.instanceFollowRedirects = true
            c.requestMethod = request.httpMethod()
            c.setRequestProperty("User-Agent", BROWSER_UA)
            request.headers().forEach { (k, vs) -> vs.forEach { v -> c.addRequestProperty(k, v) } }
            request.dataToSend()?.let { body ->
                c.doOutput = true
                c.outputStream.use { it.write(body) }
            }
            val code = c.responseCode
            if (code == 429) throw ReCaptchaException("reCaptcha Challenge requested", request.url())
            val body = (if (code >= 400) c.errorStream else c.inputStream)?.use { it.readBytes().decodeToString() } ?: ""
            val headers = c.headerFields.filterKeys { it != null }
            return Response(code, c.responseMessage, headers, body, c.url.toString())
        }
    }
}
