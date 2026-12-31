package com.kruxsys.klex.playback

import android.content.Context
import android.media.MediaFormat
import android.net.Uri
import android.os.Build
import android.os.SystemClock
import android.util.Log
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.ForwardingPlayer
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.common.Tracks
import androidx.media3.common.util.UnstableApi
import androidx.media3.common.util.Util
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.ResolvingDataSource
import androidx.media3.datasource.DefaultHttpDataSource
import com.kruxsys.klex.downloads.KlexDownloads
import com.kruxsys.klex.downloads.LocalSource
import androidx.media3.common.Format
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.analytics.AnalyticsListener
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.ForwardingAudioSink
import android.os.Handler
import androidx.media3.exoplayer.Renderer
import androidx.media3.exoplayer.audio.DefaultAudioSink
import androidx.media3.exoplayer.mediacodec.MediaCodecInfo
import androidx.media3.exoplayer.mediacodec.MediaCodecSelector
import androidx.media3.exoplayer.video.MediaCodecVideoRenderer
import androidx.media3.exoplayer.video.VideoRendererEventListener
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.source.LoadEventInfo
import androidx.media3.exoplayer.source.MediaLoadData
import androidx.media3.exoplayer.upstream.DefaultAllocator
import androidx.media3.common.MimeTypes
import com.kruxsys.klex.DeviceProfile
import com.kruxsys.klex.NetworkClass
import com.kruxsys.klex.AppPrefs
import com.kruxsys.klex.BuildConfig
import com.kruxsys.klex.LibraryApi
import com.kruxsys.klex.PlexApi
import com.kruxsys.klex.jellyfin.JellyfinApi
import com.kruxsys.klex.jellyfin.JellyfinClient
import com.kruxsys.klex.jellyfin.JellyfinDecision
import com.kruxsys.klex.jellyfin.JellyfinProfile
import com.kruxsys.klex.jellyfin.JellyfinReports
import com.kruxsys.klex.jellyfin.MbDialect
import com.kruxsys.klex.sources.ServerDirectory
import com.kruxsys.klex.sources.SourceRouter
import com.kruxsys.klex.sources.plexApiFor
import com.kruxsys.klex.link.LinkHttp
import com.kruxsys.klex.ui.common.ErrorText
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.SupervisorJob
import com.kruxsys.klex.PlexPlayback
import com.kruxsys.klex.PlexPlaybackMeta
import com.kruxsys.klex.PlexServer
import com.kruxsys.klex.PlexStream
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.IOException
import kotlin.math.abs

/**
 * Owns the ExoPlayer and what Plex needs to hear about playback: /:/timeline progress reports and
 * the transcode session's lifecycle (stopped when leaving an item, kept alive while paused).
 */
@UnstableApi
class PlaybackController(
    context: Context,
    private val scope: CoroutineScope,
    private val clientId: String,
    private val api: LibraryApi,
    private val prefs: AppPrefs,
    private val isPlayerVisible: () -> Boolean
) {
    private val appContext = context.applicationContext

    /** On-device audio effects; created before the player, whose audio output uses it. */
    private val audioEffects = AudioEffectsProcessor().apply {
        volumeBoostDb = prefs.volumeBoostDb
        vocalBoost = prefs.vocalBoost
        downmixToStereo = prefs.stereoDownmix
    }

    /** Audio sync for the current title, in ms: positive plays the sound later than the picture. */
    var audioDelayMs = 0
        private set

    // ✅ Audio sync moves the picture, not the clock: the video renderer is handed a shifted position, so
    // the player's position, seeks, markers, timeline reports and room sync all stay as they were.
    @Volatile private var videoOffsetUs = 0L

    /** The video playing is Dolby Vision Profile 7 shown on its HDR10 base layer (the stream info line says so). */
    @Volatile var dvBaseLayer = false
        private set

    /**
     * An HEVC copy of [format] when it is a Dolby Vision Profile 7 track this device shows on the HDR10 base layer
     * ([DolbyVision.p7Path] says BASE_LAYER), else null. HDR is allowed here: a P7 file only direct plays when it
     * is ([DirectPlay.blocker] returns "HDR off" first), and a converted stream is no longer Dolby Vision.
     */
    private fun p7BaseLayerFormat(format: Format): Format? {
        if (format.sampleMimeType != MimeTypes.VIDEO_DOLBY_VISION || DolbyVision.profileOf(format.codecs) != 7) return null
        val width = format.width.takeIf { it > 0 }
        val height = format.height.takeIf { it > 0 }
        val facts = DirectPlay.dvFacts(appContext, width, height)
        if (DolbyVision.p7Path(facts, hdrAllowed = true) != DolbyVision.Path.BASE_LAYER) return null
        return format.buildUpon().setSampleMimeType(MimeTypes.VIDEO_H265).setCodecs(null).build()
    }

    val player: ExoPlayer = buildPlayer(context)

    /**
     * The player as the player view sees it: its ⏪ / ⏩ buttons and the remote's rewind / fast-forward keys
     * skip by the Settings amounts (ExoPlayer's own increments are fixed when it's built).
     * ✅ While a stream is awaited [player] is empty; here it reads as loading at the place it will start from, so the
     * controls don't flicker to ▶ and grey skip buttons, and a skip in that moment moves the start. Everything else
     * passes straight through.
     */
    val viewPlayer: Player = object : ForwardingPlayer(player) {
        override fun getSeekBackIncrement(): Long = prefs.skipBackSec * 1000L

        override fun getSeekForwardIncrement(): Long = prefs.skipForwardSec * 1000L

        override fun seekBack() = seekTo((currentPosition - seekBackIncrement).coerceAtLeast(0L))

        override fun seekForward() {
            val target = currentPosition + seekForwardIncrement
            val end = duration
            seekTo(if (end != C.TIME_UNSET) target.coerceAtMost(end) else target)
        }

        override fun seekTo(positionMs: Long) {
            if (awaitingStream) pendingStartMs = positionMs
            super.seekTo(positionMs)
        }

        override fun getPlaybackState(): Int =
            if (awaitingStream) Player.STATE_BUFFERING else super.getPlaybackState()

        override fun getCurrentPosition(): Long = if (awaitingStream) pendingStartMs else super.getCurrentPosition()

        override fun getContentPosition(): Long = if (awaitingStream) pendingStartMs else super.getContentPosition()

        override fun isCommandAvailable(command: Int): Boolean =
            super.isCommandAvailable(command) || (currentMeta != null && command in SEEK_COMMANDS)
    }

    private var currentSpeed = 1f

    // Timeline target for the current item: set by startTimeline, cleared by stopTimeline.
    // ------------------- Jellyfin -------------------

    /**
     * The playing item's Jellyfin / Emby api (2.7.0: several sources at once, so it follows the item's
     * server through the router); null for a Plex item.
     */
    private val jellyfin: JellyfinApi?
        get() = currentServer?.takeIf { it.isMediaBrowser }?.let { mediaBrowserApiFor(it) }

    private fun mediaBrowserApiFor(server: PlexServer): JellyfinApi? =
        (api as? SourceRouter)?.mediaBrowserApi(server) ?: (api as? JellyfinApi)

    /** The PlaySessionId / MediaSourceId of the stream PlaybackInfo gave for [jfSessionItem]. */
    private var jfPlaySessionId: String? = null
    private var jfMediaSourceId: String? = null
    private var jfSessionItem: String? = null
    /** Why Jellyfin converts (its TranscodeReasons), for the stream description. */
    private var jfTranscodeReasons: String? = null
    /** The item `/Sessions/Playing` (start) was sent for. */
    private var jfStartedItem: String? = null
    private var jfTick = 0

    private var timelineBaseUrl: String? = null
    private var timelineToken: String? = null
    private var timelineSessionId: String? = null
    private var timelineRatingKey: String? = null
    private var timelineDurationMs: Long? = null

    private var timelineJob: Job? = null
    private var timelineSendJob: Job? = null
    private var timelineTrailingJob: Job? = null
    private var lastTimelineSentAtUptime = 0L
    private var lastTranscodePingAtUptime = 0L

    private fun buildPlayer(context: Context): ExoPlayer {
        // Plex identity headers so the server treats us as a real client.
        val httpFactory = DefaultHttpDataSource.Factory()
            .setAllowCrossProtocolRedirects(true)
            .setConnectTimeoutMs(10_000)
            .setReadTimeoutMs(10_000)
            .setDefaultRequestProperties(
                mapOf(
                    "X-Plex-Client-Identifier" to clientId,
                    "X-Plex-Product" to "Klex",
                    "X-Plex-Version" to "1.0",
                    "X-Plex-Platform" to "Android",
                    "X-Plex-Platform-Version" to (Build.VERSION.RELEASE ?: "0"),
                    "X-Plex-Device" to "AndroidTV",
                    "X-Plex-Model" to (Build.MODEL ?: "AndroidTV"),
                    "X-Plex-Device-Name" to (Build.MODEL ?: "AndroidTV"),
                    "Accept-Language" to "en-GB",
                    "User-Agent" to "Klex/2.1 (AndroidTV)"
                )
            )
        // ✅ Jellyfin / Emby want their auth header on every media request (streams, playlists, segments,
        // subtitles) and never a token in a URL: added per request, only for that server's own address.
        val authedFactory = ResolvingDataSource.Factory(httpFactory) { spec ->
            val headers = mediaBrowserHeadersFor(spec.uri)
            if (headers.isEmpty()) spec else spec.withAdditionalHeaders(headers)
        }

        // Settings > Playback buffer: Standard (tuned for constrained TV hardware) or Large, per stream.
        val loadControl = PlaybackBufferControl(useLarge = { prefs.largePlaybackBuffer })

        // ✅ Passthrough sends Dolby/DTS audio untouched over HDMI, and the device can't change the volume
        // of that (reported on a SHIELD with an HDR film). Unless the viewer turned passthrough on,
        // compressed audio is refused here, so it's decoded, or DirectPlay leaves it to Plex to convert.
        val renderers = object : DefaultRenderersFactory(context) {
            override fun buildAudioSink(context: Context, enableFloatOutput: Boolean, enableAudioOutputPlaybackParams: Boolean): AudioSink? {
                val sink = DefaultAudioSink.Builder(context)
                    .setEnableFloatOutput(enableFloatOutput)
                    .setEnableAudioOutputPlaybackParameters(enableAudioOutputPlaybackParams)
                    .setAudioProcessors(arrayOf(audioEffects))
                    .build()
                return object : ForwardingAudioSink(sink) {
                    override fun getFormatSupport(format: Format): Int =
                        if (!passthroughOn() && format.sampleMimeType != MimeTypes.AUDIO_RAW) AudioSink.SINK_FORMAT_UNSUPPORTED
                        else super.getFormatSupport(format)

                    override fun supportsFormat(format: Format): Boolean =
                        getFormatSupport(format) != AudioSink.SINK_FORMAT_UNSUPPORTED

                    override fun configure(audioSinkConfig: AudioSink.AudioSinkConfig) {
                        // Which speaker each channel is for; the processors only get the number of channels.
                        audioEffects.channelMask = audioSinkConfig.format.channelMask.takeIf { it != Format.NO_VALUE }
                        super.configure(audioSinkConfig)
                    }
                }
            }

            override fun buildVideoRenderers(
                context: Context,
                extensionRendererMode: Int,
                mediaCodecSelector: MediaCodecSelector,
                enableDecoderFallback: Boolean,
                eventHandler: Handler,
                eventListener: VideoRendererEventListener,
                allowedVideoJoiningTimeMs: Long,
                out: ArrayList<Renderer>
            ) {
                super.buildVideoRenderers(
                    context, extensionRendererMode, mediaCodecSelector, enableDecoderFallback,
                    eventHandler, eventListener, allowedVideoJoiningTimeMs, out
                )
                val index = out.indexOfFirst { it is MediaCodecVideoRenderer }
                if (index < 0) return
                // Rendering at position + offset shows the picture ahead of the sound (sound later), or behind it.
                out[index] = object : MediaCodecVideoRenderer(
                    Builder(context)
                        .setMediaCodecSelector(mediaCodecSelector)
                        .setAllowedJoiningTimeMs(allowedVideoJoiningTimeMs)
                        .setEnableDecoderFallback(enableDecoderFallback)
                        .setEventHandler(eventHandler)
                        .setEventListener(eventListener)
                        .setMaxDroppedFramesToNotify(MAX_DROPPED_VIDEO_FRAME_COUNT_TO_NOTIFY)
                ) {
                    override fun render(positionUs: Long, elapsedRealtimeUs: Long) =
                        super.render(positionUs + videoOffsetUs, elapsedRealtimeUs)

                    // ✅ Dolby Vision Profile 7 on the HDR10 base layer (DolbyVision.p7Path, the same call
                    // DirectPlay.blocker makes): Media3 falls back to HEVC for profiles 4 and 8 but not 7, so
                    // these three hand a P7 track to the plain HEVC decoder, configured as HEVC Main 10.
                    override fun supportsFormat(selector: MediaCodecSelector, format: Format): Int =
                        super.supportsFormat(selector, p7BaseLayerFormat(format) ?: format)

                    override fun getDecoderInfos(selector: MediaCodecSelector, format: Format, requiresSecureDecoder: Boolean): List<MediaCodecInfo> {
                        val hevc = p7BaseLayerFormat(format) ?: return super.getDecoderInfos(selector, format, requiresSecureDecoder)
                        dvBaseLayer = true
                        return super.getDecoderInfos(selector, hevc, requiresSecureDecoder)
                    }

                    override fun getMediaFormat(
                        format: Format, codecMimeType: String, codecMaxValues: CodecMaxValues,
                        codecOperatingRate: Float, deviceNeedsNoPostProcessWorkaround: Boolean, tunnelingAudioSessionId: Int
                    ): MediaFormat {
                        val mediaFormat = super.getMediaFormat(
                            format, codecMimeType, codecMaxValues, codecOperatingRate, deviceNeedsNoPostProcessWorkaround, tunnelingAudioSessionId
                        )
                        // Media3 copies the Dolby Vision profile (0x80) into the HEVC decoder's format; say Main 10.
                        if (codecMimeType == MimeTypes.VIDEO_H265 && format.sampleMimeType == MimeTypes.VIDEO_DOLBY_VISION) {
                            mediaFormat.setInteger(MediaFormat.KEY_PROFILE, android.media.MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10)
                        }
                        return mediaFormat
                    }
                }
            }
        }

        val builder = ExoPlayer.Builder(context, renderers)
            // http(s) through the Plex-header factory; file:// for a subtitle file moved by Subtitle sync.
            .setMediaSourceFactory(
                DefaultMediaSourceFactory(DefaultDataSource.Factory(appContext, authedFactory))
                    .setLoadErrorHandlingPolicy(StreamRetryPolicy())
            )
            .setLoadControl(loadControl)
            .setSeekBackIncrementMs(10_000)
            .setSeekForwardIncrementMs(30_000)

        // ✅ Phone manners, touch only. A TV is the only thing making noise in the room and has no
        // headphone socket to yank, and turning these on there would change long-settled behaviour.
        if (DeviceProfile.isTouch(context)) {
            builder.setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(C.USAGE_MEDIA)
                    .setContentType(C.AUDIO_CONTENT_TYPE_MOVIE)
                    .build(),
                /* handleAudioFocus = */ true
            )
            // Unplugging headphones pauses instead of playing out loud.
            builder.setHandleAudioBecomingNoisy(true)
        }
        return builder.build()
    }

    // ------------------- media -------------------

    /** How subtitles reach the picture for the current item (webui transcode.js subtitleMode). */
    sealed interface SubtitleChoice {
        val streamId: String?

        data object Off : SubtitleChoice {
            override val streamId: String? get() = null
        }

        /** Drawn into the video by the transcoder (any subtitle format; needs a new session). */
        data class Burn(override val streamId: String) : SubtitleChoice

        /** An external text file ExoPlayer loads beside the stream; the transcode itself carries none. */
        data class Sidecar(
            override val streamId: String,
            val url: String,
            val mimeType: String,
            val language: String?
        ) : SubtitleChoice
    }

    var subtitleChoice: SubtitleChoice = SubtitleChoice.Off
        private set

    /** The audio stream the transcode is built with; null lets Plex use the part's selection. */
    var audioStreamId: String? = null
        private set

    private var currentServer: PlexServer? = null
    private var currentMeta: PlexPlaybackMeta? = null

    /** True while the current item plays straight from the file, with no Plex transcoder. */
    var isDirectPlay = false
        private set

    /** Why the current item can't direct play although its quality allows it; null otherwise. */
    private var directPlayBlocker: String? = null
    private var transcodeDecision: PlexPlayback.TranscodeDecision? = null

    /** What Plex has saved as selected on the current file; null = not known (read again when needed). */
    @Volatile private var savedSelection: PartSelection.Saved? = null

    /** One selection request at a time, so an older load's can't arrive after a newer one's. */
    private val selectionLock = Mutex()

    /**
     * The subtitle on screen: the viewer's choice, or with subtitles off one that Plex still burns in (its saved
     * selection couldn't be changed). ✅ "Off" must not read as the current choice then, and has to be pickable.
     */
    val shownSubtitleId: String?
        get() = subtitleChoice.streamId ?: transcodeDecision?.burnedSubtitleId?.takeIf { !isDirectPlay && !isLocal }

    /** How Plex delivers the current stream: HLS, or DASH for TrueHD passthrough ([TrueHdDelivery]). */
    private var streamProtocol = TrueHdDelivery.HLS
    private var directPlayFailedFor: String? = null

    /** Why, for the stream info. */
    private var directPlayFailure = StreamInfo.FAILED

    /** The item whose DASH stream (TrueHD passthrough) failed: it streams as HLS until another item plays. */
    private var dashFailedFor: String? = null

    /** A TEST ONLY switch ([DebugOverrides]); always false in a release build. */
    private fun debugOverride(key: String): Boolean {
        if (!BuildConfig.DEBUG) return false
        return DebugOverrides.active(BuildConfig.DEBUG, appContext.getSharedPreferences("plex", Context.MODE_PRIVATE).getBoolean(key, false))
    }

    /**
     * The item direct playing with HDR although HDR is off in Settings, because Plex said it can't
     * convert it (DecisionCheck.DirectPlayInstead). Reset when the item changes.
     */
    private var hdrOverrideFor: String? = null

    /** A short note for the viewer about a change the controller made by itself. */
    var onNotice: ((String) -> Unit)? = null

    /** Plex can't make a stream for this item and the device can't play the file: nothing will start. */
    var onUnplayable: ((String) -> Unit)? = null

    /** A stream is about to load (a new item, another track, a retry): whatever was said about the last one is over. */
    var onLoading: (() -> Unit)? = null

    /** The server has been out of reach for longer than a viewer should wait ([StallWatch]); loading has stopped. */
    var onConnectionLost: (() -> Unit)? = null

    /** Called before the controller restarts the stream by itself (direct play fallback), so a room client can guard it. */
    var beforeAutomaticRestart: (() -> Unit)? = null

    /** The stream URL for [meta] (the file when the device can play it, else an HLS transcode) and a label for it. */
    fun streamFor(server: PlexServer, meta: PlexPlaybackMeta): Pair<Uri, String> {
        localSource = null
        beginItem(meta) { subtitleChoiceFor(it, server) }
        savedSelection = PartSelection.saved(meta.streams)
        currentServer = server
        currentMeta = meta
        return buildStreamUri(server, meta)
    }

    /**
     * The downloaded copy of [meta] ([local]): played from the download cache, with no part selection, decision
     * or transcode. [server] is the item's server when it can be reached (the timeline still reports to it),
     * null offline. Pass the result to [load].
     */
    fun localFor(server: PlexServer?, meta: PlexPlaybackMeta, local: LocalSource): Uri {
        localSource = local
        beginItem(meta) { localSubtitleChoice(it, local) }
        savedSelection = null // the details may be the ones saved with the download
        currentServer = server
        currentMeta = meta
        isDirectPlay = true
        directPlayBlocker = null
        transcodeDecision = null
        Log.i("PlexPlayback", "Playing the downloaded copy of ${meta.ratingKey}")
        return local.uri
    }

    /** Playing a downloaded copy rather than streaming. */
    val isLocal: Boolean get() = localSource != null

    private var localSource: LocalSource? = null

    /** Media sources for downloaded copies: read from the download cache only. Streams keep the player's own. */
    private val localMediaSources by lazy {
        DefaultMediaSourceFactory(KlexDownloads.get(appContext).readOnlyDataSourceFactory(appContext))
    }

    /** A new item starts from the viewer's remembered choices. */
    private inline fun beginItem(meta: PlexPlaybackMeta, subtitleChoiceOf: (PlexStream) -> SubtitleChoice) {
        if (meta.ratingKey != currentMeta?.ratingKey) {
            directPlayFailedFor = null
            dashFailedFor = null
            hdrOverrideFor = null
            // Audio sync is remembered per title.
            audioDelayMs = prefs.audioDelayMs(meta.ratingKey)
            videoOffsetUs = audioDelayMs * 1000L
            // ✅ A new item starts from the viewer's remembered choices, never Plex's automatic pick.
            audioStreamId = pickAudio(meta)?.id
            subtitleChoice = pickSubtitle(meta)?.let(subtitleChoiceOf) ?: SubtitleChoice.Off
        }
    }

    /**
     * A subtitle of a downloaded copy: the saved srt/vtt beside it, else a track inside the file (picked like
     * direct play does), else nothing (an external image subtitle wasn't downloaded).
     */
    private fun localSubtitleChoice(stream: PlexStream, local: LocalSource): SubtitleChoice {
        val file = local.subtitles[stream.id]
        val mime = sidecarMimeType(stream)
        if (file != null && mime != null) return SubtitleChoice.Sidecar(stream.id, Uri.fromFile(file).toString(), mime, stream.languageKey)
        return if (DirectPlay.isEmbeddedSubtitle(stream)) SubtitleChoice.Burn(stream.id) else SubtitleChoice.Off
    }

    /**
     * The quality actually used: the chosen one, held under the mobile cap while on metered data.
     * ✅ Original/Auto would otherwise direct play the source file over cellular.
     */
    fun effectiveQuality(): QualityOption {
        val chosen = Qualities.byId(prefs.qualityId)
        if (!prefs.limitOnMobile || !NetworkClass.isMetered(appContext)) return chosen
        return Qualities.capped(chosen, Qualities.byId(prefs.mobileQualityId))
    }

    /** True when [effectiveQuality] is being held down by the mobile cap rather than freely chosen. */
    fun cappedByMobile(): Boolean = effectiveQuality().id != prefs.qualityId

    private fun buildStreamUri(server: PlexServer, meta: PlexPlaybackMeta): Pair<Uri, String> {
        val quality = effectiveQuality()
        val canTryDirect = Qualities.allowsDirectPlay(quality)
        directPlayBlocker = when {
            !canTryDirect -> null
            !prefs.allowDirectPlay -> "off in Settings"
            directPlayFailedFor == meta.ratingKey -> directPlayFailure
            else -> DirectPlay.blocker(
                appContext, meta, streamById(meta, audioStreamId), streamById(meta, subtitleChoice.streamId), passthroughOn(),
                hdr = hdrAllowed(meta)
            )
        }
        isDirectPlay = canTryDirect && directPlayBlocker == null
        transcodeDecision = null
        Log.i(
            "PlexPlayback",
            if (isDirectPlay) "Direct play ${meta.ratingKey}"
            else "Transcoding ${meta.ratingKey} (${directPlayBlocker?.let { "can't direct play: $it" } ?: "quality ${quality.label}"})"
        )
        // Jellyfin: whether to ask for direct play is decided here, the same way; the URL itself comes from
        // PlaybackInfo when the stream loads (it needs the server's answer).
        streamProtocol = TrueHdDelivery.HLS
        if (server.isMediaBrowser) return Uri.parse("$JELLYFIN_SCHEME://${meta.ratingKey}") to (if (isDirectPlay) "Direct play" else "Transcode (HLS)")
        // TrueHD that may pass through: Plex's DASH stream carries it, its HLS (MPEG-TS) can't for Media3.
        val passthrough = passthroughOn()
        val audioCodec = streamById(meta, audioStreamId)?.codec ?: meta.audioCodec
        val trueHd = audioCodec.equals("truehd", ignoreCase = true)
        val canPass = trueHd && (DirectPlay.canPassTrueHd(appContext, passthrough) ||
            (BuildConfig.DEBUG && passthrough && debugOverride(DebugOverrides.KEY_FORCE_TRUEHD_PASS)))
        val videoInDash = !canPass || DirectPlay.videoPlaysInDash(appContext, meta, prefs.hdrEnabled)
        val dashFailed = dashFailedFor == meta.ratingKey
        streamProtocol = TrueHdDelivery.protocol(audioCodec, passthrough, canPass, isDirectPlay, videoInDash, dashFailed)
        if (trueHd && !isDirectPlay) {
            Log.i(
                "PlexPlayback",
                "TrueHD ${meta.ratingKey}: passthrough=$passthrough canPass=$canPass dvVideoOk=$videoInDash dashFailed=$dashFailed -> $streamProtocol"
            )
        }
        return PlexPlayback.chooseBestUri(
            serverBaseUrl = server.baseUrl,
            token = server.accessToken,
            meta = meta,
            clientId = clientId,
            audioStreamId = audioStreamId,
            // Only a burned subtitle is the transcoder's job; off and sidecar both mean "none".
            subtitleStreamId = (subtitleChoice as? SubtitleChoice.Burn)?.streamId ?: "0",
            subtitles = if (subtitleChoice is SubtitleChoice.Burn) "burn" else "none",
            subtitleSize = SubtitleSizes.burnPercent(prefs.subtitleSize, meta.sourceWidth, meta.sourceHeight),
            videoResolution = quality.videoResolution,
            maxVideoBitrateKbps = quality.maxVideoBitrateKbps,
            directPlay = isDirectPlay,
            profileExtra = if (isDirectPlay) null else DirectPlay.transcodeProfileExtra(
                appContext, meta, passthrough, hdr = prefs.hdrEnabled, dashTrueHd = streamProtocol == TrueHdDelivery.DASH
            ),
            protocol = streamProtocol
        )
    }

    /** HDR may reach the screen: on in Settings, or this item needs it because Plex can't convert it. */
    private fun hdrAllowed(meta: PlexPlaybackMeta): Boolean = prefs.hdrEnabled || hdrOverrideFor == meta.ratingKey

    /**
     * Whether only HDR off kept [meta] from direct playing: the device decodes it with HDR allowed,
     * at a quality that allows direct play, and it hasn't already failed here.
     */
    private fun directPlayableWithHdr(meta: PlexPlaybackMeta): Boolean {
        if (prefs.hdrEnabled || !meta.isHdr) return false
        if (!Qualities.allowsDirectPlay(effectiveQuality()) || !prefs.allowDirectPlay) return false
        if (directPlayFailedFor == meta.ratingKey) return false
        val blocker = DirectPlay.blocker(
            appContext, meta, streamById(meta, audioStreamId), streamById(meta, subtitleChoice.streamId), passthroughOn(),
            hdr = true
        )
        if (blocker != null) Log.i("PlexPlayback", "With HDR allowed ${meta.ratingKey} still can't direct play: $blocker")
        return blocker == null
    }

    private fun streamById(meta: PlexPlaybackMeta, id: String?): PlexStream? =
        id?.let { meta.streams.firstOrNull { s -> s.id == it } }

    /** How the current item reaches the screen, in plain words, for the stream info and the Quality row. */
    fun streamDescription(): String {
        val server = when {
            currentServer?.isEmby == true -> "Emby"
            currentServer?.isJellyfin == true -> "Jellyfin"
            else -> "Plex"
        }
        val how = StreamInfo.how(streamDelivery(), server, directPlayBlocker)
        return if (isDirectPlay && hdrOverrideFor == currentMeta?.ratingKey) "$how with HDR, as $server can't convert it" else how
    }

    private fun streamDelivery(): StreamInfo.Delivery = when {
        isLocal -> StreamInfo.Delivery.DOWNLOADED
        isDirectPlay -> StreamInfo.Delivery.ORIGINAL
        currentServer?.isMediaBrowser == true -> StreamInfo.mediaBrowserDelivery(jfTranscodeReasons)
        else -> StreamInfo.plexDelivery(transcodeDecision?.videoDecision, transcodeDecision?.audioDecision)
    }

    /** The rest of it, for the second line: how a server sends its stream, and Jellyfin's or Emby's own reasons. */
    fun streamNotes(): List<String> = if (playsOriginal) emptyList() else listOfNotNull(
        "DASH".takeIf { streamProtocol == TrueHdDelivery.DASH },
        jfTranscodeReasons?.replace(",", ", ")
    )

    /** The audio stream of the current item that plays (the one picked, else what the file marks). */
    fun playingAudioStream(): PlexStream? = currentMeta?.let { streamById(it, audioStreamId) ?: pickAudio(it) }

    /** Whether the original file reaches the player (direct play or a downloaded copy), not a server stream. */
    val playsOriginal: Boolean get() = isDirectPlay || isLocal

    /** Whether picking [stream] shows it without restarting the stream. */
    fun switchesInstantly(stream: PlexStream): Boolean =
        TrackNotes.switchesInstantly(original = isDirectPlay, fileAttached = attachedSidecar() != null, stream)

    /** What was picked for this show before, if it's an episode of one. */
    private fun showTracks(meta: PlexPlaybackMeta) = meta.grandparentRatingKey?.let(prefs::showTracks)

    /**
     * The show's remembered audio language, else the global one, if this file has it; otherwise what
     * Plex marks selected/default.
     */
    private fun pickAudio(meta: PlexPlaybackMeta): PlexStream? {
        val audio = meta.streams.filter { it.streamType == PlexStream.AUDIO }
        val show = showTracks(meta)?.audioLanguage
        val lang = prefs.audioLanguage
        return audio.firstOrNull { show != null && it.matchesLanguage(show) }
            ?: audio.firstOrNull { lang != null && it.matchesLanguage(lang) }
            ?: audio.firstOrNull { it.selected }
            ?: audio.firstOrNull { it.isDefault }
            ?: audio.firstOrNull()
    }

    /** Subtitles only when turned on (for this show, else globally), in that language; otherwise none. */
    private fun pickSubtitle(meta: PlexPlaybackMeta): PlexStream? {
        val show = showTracks(meta)
        if (!(show?.subtitlesOn ?: prefs.subtitlesOn)) return null
        val subs = meta.streams.filter { it.streamType == PlexStream.SUBTITLE }
        val lang = (if (show != null) show.subtitleLanguage else prefs.subtitleLanguage) ?: return subs.firstOrNull { !it.forced }
        val inLanguage = subs.filter { it.matchesLanguage(lang) }
        return inLanguage.firstOrNull { !it.forced } ?: inLanguage.firstOrNull()
    }

    /** How [stream] would be shown for the current item: a sidecar file when possible, else burned in. */
    fun subtitleChoiceFor(stream: PlexStream?): SubtitleChoice? {
        if (stream == null) return SubtitleChoice.Off
        localSource?.let { return localSubtitleChoice(stream, it) }
        return currentServer?.let { subtitleChoiceFor(stream, it) }
    }

    private fun subtitleChoiceFor(stream: PlexStream, server: PlexServer): SubtitleChoice {
        val key = stream.key
        val mime = sidecarMimeType(stream)
        if (key == null || mime == null) return SubtitleChoice.Burn(stream.id)
        val url = if (server.isMediaBrowser) (if (server.isEmby) MbDialect.EMBY else MbDialect.JELLYFIN).url(server.baseUrl, key)
        else server.baseUrl.trimEnd('/') + key + (if ('?' in key) "&" else "?") + "X-Plex-Token=" + server.accessToken
        return SubtitleChoice.Sidecar(stream.id, url, mime, stream.languageKey)
    }

    private var loadJob: Job? = null

    /** From [load] until the player has its stream: the player is empty, so its position says nothing. */
    private var awaitingStream = false
    private var pendingStartMs = 0L
    private var pendingPlayWhenReady = true

    /** Nothing to show yet: the server is still being asked for the stream. */
    val isAwaitingStream: Boolean get() = awaitingStream

    /**
     * Where the item is. ✅ Not the player's own position, which is 0 until it has its stream: closing the player or
     * changing a track in that moment told the server the title was back at the start.
     */
    val positionMs: Long get() = if (awaitingStream) pendingStartMs else player.currentPosition.coerceAtLeast(0L)

    /** The app went to the background: pause, and let nothing that is still loading start by itself. */
    fun pauseForBackground() {
        pendingPlayWhenReady = false
        player.pause()
    }

    /**
     * Start [uri] at [startPosMs]. The start position goes with the item, so there's no separate
     * seek (and no seek event to echo). Plex needs a transcode decision for the session first, so
     * the item is handed to the player once that request returns; a newer load replaces a pending one.
     */
    fun load(uri: Uri, startPosMs: Long, playWhenReady: Boolean) {
        val sidecar = attachedSidecar()
        val subtitleDelay = currentMeta?.let { prefs.subtitleDelayMs(it.ratingKey) } ?: 0
        val ratingKey = currentMeta?.ratingKey
        val direct = isDirectPlay
        val local = localSource
        // Direct play: the text track is chosen once the file's tracks are known (applyDirectPlayTracks).
        val textDisabled = direct || subtitleChoice !is SubtitleChoice.Sidecar

        // First, or stopping the player is reported to Plex as a pause.
        awaitingStream = true
        pendingStartMs = startPosMs
        pendingPlayWhenReady = playWhenReady
        // Stop what's playing now: its transcode may already be stopped, and it must not raise an
        // error (or keep talking) while the new stream is being prepared.
        player.stop()
        dvBaseLayer = false
        onLoading?.invoke()

        stall.reset()
        if (local == null) watchConnection()
        loadJob?.cancel()
        loadJob = scope.launch(Dispatchers.Main.immediate) {
            val server = currentServer
            // Jellyfin: PlaybackInfo instead of Plex's part selection + decision; then the same player setup.
            if (local == null && server != null && server.isMediaBrowser) {
                loadJellyfin(server, startPosMs, wantDirect = direct, subtitleDelay = subtitleDelay)
                return@launch
            }
            val convertedMeta = currentMeta
            val audioId = audioStreamId
            // Only a subtitle Plex should draw: a sidecar the player shows as well would come out twice.
            val burnId = (subtitleChoice as? SubtitleChoice.Burn)?.streamId
            val decision = withContext(Dispatchers.IO) {
                if (direct || local != null) null
                else {
                    // ✅ Before the decision: Plex fixes the tracks there, from what is saved on the file.
                    if (server != null && convertedMeta != null) saveSelection(server, convertedMeta, audioId, burnId)
                    PlexPlayback.requestDecision(uri, clientId)
                }
            }
            val item = buildMediaItem(uri, sidecar, subtitleDelay, ratingKey, local?.id)
            if (decision != null) {
                transcodeDecision = decision
                if (decision.httpCode !in 200..299) Log.w("PlexPlayback", "Transcode decision returned ${decision.httpCode}; starting anyway")
                if (decision.httpCode <= 0) stall.onFailure(SystemClock.elapsedRealtime())
                if (streamProtocol == TrueHdDelivery.DASH) Log.i("PlexPlayback", TrueHdDelivery.logLine(ratingKey ?: "?", streamProtocol, decision.audioDecision))
                val meta = currentMeta
                val outcome = DecisionCheck.outcome(
                    decision.httpCode, decision.generalCode, decision.transcodeCode, decision.reasonText,
                    directIfHdrAllowed = meta != null && directPlayableWithHdr(meta)
                )
                when (outcome) {
                    DecisionCheck.Outcome.Transcode -> Unit
                    DecisionCheck.Outcome.DirectPlayInstead -> {
                        // ✅ Plex can't convert it (e.g. Dolby Vision 5 to SDR): play the original rather than nothing.
                        Log.w("PlexPlayback", "Plex can't convert ${meta?.ratingKey} (${decision.reasonText}); direct playing with HDR")
                        hdrOverrideFor = meta?.ratingKey
                        onNotice?.invoke("Playing original – conversion unavailable")
                        beforeAutomaticRestart?.invoke()
                        // Last thing in this job: the restart replaces it with a new load.
                        restartStream(newSession = true)
                        return@launch
                    }
                    is DecisionCheck.Outcome.Fail -> {
                        Log.w("PlexPlayback", "Not starting ${meta?.ratingKey}: ${decision.reasonText}")
                        onUnplayable?.invoke(outcome.reason)
                        return@launch
                    }
                }
            }

            directTracksApplied = !direct
            player.trackSelectionParameters = player.trackSelectionParameters.buildUpon()
                .clearOverridesOfType(C.TRACK_TYPE_AUDIO)
                .clearOverridesOfType(C.TRACK_TYPE_TEXT)
                // In case a stereo change's audio reconfigure was still pending.
                .setTrackTypeDisabled(C.TRACK_TYPE_AUDIO, false)
                // Only a sidecar is a text track. Burned subtitles are part of the picture, and any text
                // rendition the transcoder still exposes must never show on its own.
                .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, textDisabled)
                .build()
            // ✅ Only a downloaded copy gets its own source (the download cache, read-only); streams go through
            // the player's factory exactly as before.
            if (local != null) player.setMediaSource(localMediaSources.createMediaSource(item), pendingStartMs)
            else player.setMediaItem(item, pendingStartMs)
            awaitingStream = false
            player.prepare()
            player.playWhenReady = pendingPlayWhenReady
        }
    }

    /**
     * Point Plex at the tracks of a stream it is about to convert ([PartSelection]). Playback starts anyway when
     * this fails; [shownSubtitleId] then tells what Plex made of it.
     */
    private suspend fun saveSelection(server: PlexServer, meta: PlexPlaybackMeta, audioId: String?, burnId: String?) {
        val partId = meta.partId ?: return
        val plex = api.plexApiFor(server) ?: return
        selectionLock.withLock {
            currentCoroutineContext().ensureActive() // a newer load took over while this one waited
            try {
                val saved = savedSelection
                    ?: PartSelection.saved(plex.fetchPlaybackMeta(server.baseUrl, server.accessToken, meta.ratingKey).streams)
                val update = PartSelection.update(converting = true, saved, audioId, burnId)
                if (update != null) plex.setPartStreams(server.baseUrl, server.accessToken, partId, update.audioStreamId, update.subtitleStreamId)
                if (currentMeta === meta) savedSelection = update?.let { PartSelection.after(saved, it) } ?: saved
                Log.i("PlexPlayback", "Track selection of ${meta.ratingKey}: ${update ?: "already right"}")
            } catch (c: CancellationException) {
                throw c
            } catch (t: Throwable) {
                // ✅ Only the kind of failure: the message can hold the server's address.
                Log.w("PlexPlayback", "Track selection of ${meta.ratingKey} not saved (${(t as? PlexApi.HttpStatusException)?.code ?: t.javaClass.simpleName}); starting anyway")
            }
        }
    }

    /**
     * A Jellyfin stream: `POST /Items/{id}/PlaybackInfo` with a DeviceProfile built from the same device
     * checks as direct play ([DirectPlay.jellyfinCaps]); the file itself when the player wanted it and
     * Jellyfin agrees, else Jellyfin's HLS conversion (its token taken out of the URL: the player sends
     * the Authorization header). A new PlaySessionId ends the previous conversion.
     */
    private suspend fun loadJellyfin(server: PlexServer, startPosMs: Long, wantDirect: Boolean, subtitleDelay: Int) {
        val jf = mediaBrowserApiFor(server) ?: return
        val dialect = jf.dialect
        val meta = currentMeta ?: return
        val quality = effectiveQuality()
        val maxBitrate = quality.maxVideoBitrateKbps?.let { it * 1000L }
        val caps = DirectPlay.jellyfinCaps(appContext, meta, passthroughOn(), maxBitrate, quality.height, hdr = hdrAllowed(meta))
        val audio = streamById(meta, audioStreamId)
        val profile = JellyfinProfile.deviceProfile(
            caps,
            directContainer = meta.mediaContainer.takeIf { wantDirect },
            directVideo = meta.videoCodec,
            directAudio = audio?.codec ?: meta.audioCodec,
            dialect = dialect
        )
        // Only a subtitle to burn in is Jellyfin's job; a text one is shown by the player.
        val burn = (subtitleChoice as? SubtitleChoice.Burn)?.streamId?.toIntOrNull()?.takeIf { !wantDirect }
        val body = JellyfinProfile.playbackInfoBody(
            userId = jf.userId,
            mediaSourceId = meta.partId,
            profile = profile,
            startMs = startPosMs,
            audioIndex = audio?.id?.toIntOrNull(),
            subtitleIndex = burn,
            allowDirect = wantDirect,
            maxBitrate = maxBitrate,
            dialect = dialect
        )
        val previous = jfPlaySessionId
        val decision = withContext(Dispatchers.IO) {
            try {
                JellyfinDecision.choose(jf.playbackInfo(server.baseUrl, server.accessToken, meta.ratingKey, body), meta.ratingKey, wantDirect, dialect)
            } catch (e: Exception) {
                Log.w("JellyfinPlayback", "PlaybackInfo for ${meta.ratingKey} failed: ${e.message}")
                JellyfinDecision.Fail("Couldn't reach ${server.name} (${ErrorText.describe(e)}).")
            }
        }
        if (currentMeta?.ratingKey != meta.ratingKey) return
        if (previous != null && previous != decision.playSessionId) stopJellyfinEncoding(server, previous)
        val path = when (decision) {
            is JellyfinDecision.Fail -> {
                Log.w("JellyfinPlayback", "Not starting ${meta.ratingKey}: ${decision.reason}")
                onUnplayable?.invoke(decision.reason)
                return
            }
            is JellyfinDecision.Direct -> {
                jfTranscodeReasons = null
                decision.path
            }
            is JellyfinDecision.Transcode -> {
                if (isDirectPlay) {
                    // The player could play the file but Jellyfin won't serve it as it is (e.g. a bitrate limit).
                    isDirectPlay = false
                    if (directPlayBlocker == null) directPlayBlocker = "the server converts it"
                }
                jfTranscodeReasons = decision.reasons?.takeIf { it.isNotBlank() }
                decision.path
            }
        }
        jfPlaySessionId = decision.playSessionId
        jfMediaSourceId = decision.mediaSourceId
        jfSessionItem = meta.ratingKey
        val url = Uri.parse(dialect.url(server.baseUrl, path))
        val direct = isDirectPlay
        Log.i("JellyfinPlayback", "${if (direct) "Direct play" else "Transcode"} ${meta.ratingKey}: ${LinkHttp.redactUrl(url.toString())}")

        val sidecar = attachedSidecar()
        val textDisabled = direct || subtitleChoice !is SubtitleChoice.Sidecar
        val item = buildMediaItem(url, sidecar, subtitleDelay, meta.ratingKey)
        directTracksApplied = !direct
        player.trackSelectionParameters = player.trackSelectionParameters.buildUpon()
            .clearOverridesOfType(C.TRACK_TYPE_AUDIO)
            .clearOverridesOfType(C.TRACK_TYPE_TEXT)
            .setTrackTypeDisabled(C.TRACK_TYPE_AUDIO, false)
            .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, textDisabled)
            .build()
        player.setMediaItem(item, pendingStartMs)
        awaitingStream = false
        player.prepare()
        player.playWhenReady = pendingPlayWhenReady
        // Jellyfin learns the session now (Sessions/Playing), with the PlaySessionId it just gave.
        reportTimelineNow()
    }

    /** Ends a Jellyfin conversion on the server, off the main thread (no-op for direct play). */
    private fun stopJellyfinEncoding(server: PlexServer, playSessionId: String) {
        val jf = mediaBrowserApiFor(server) ?: return
        val base = server.baseUrl
        val token = server.accessToken
        JELLYFIN_BACKGROUND.launch { runCatching { jf.stopEncoding(base, token, playSessionId) } }
    }

    /** The subtitle file attached beside the stream, if any. Direct play shows the file's own tracks from inside it. */
    private fun attachedSidecar(): SubtitleChoice.Sidecar? {
        val s = subtitleChoice as? SubtitleChoice.Sidecar ?: return null
        if (!isDirectPlay) return s
        val stream = currentMeta?.let { streamById(it, s.streamId) }
        return s.takeIf { stream?.let(DirectPlay::isEmbeddedSubtitle) != true }
    }

    /** Whether the subtitles showing can be moved in time (a subtitle file beside the video). */
    val canShiftSubtitles: Boolean get() = attachedSidecar() != null

    val subtitleDelayMs: Int get() = currentMeta?.let { prefs.subtitleDelayMs(it.ratingKey) } ?: 0

    /** Subtitle sync for this title; reloads at the same position with the moved file (same transcode session). */
    fun setSubtitleDelay(ms: Int) {
        val meta = currentMeta ?: return
        if (ms == prefs.subtitleDelayMs(meta.ratingKey)) return
        prefs.setSubtitleDelayMs(meta.ratingKey, ms)
        if (attachedSidecar() != null) restartStream(newSession = false)
    }

    /** [sidecar] as loaded: the file itself, or with a subtitle sync a moved copy of it (made here, on IO). */
    private suspend fun buildMediaItem(
        uri: Uri,
        sidecar: SubtitleChoice.Sidecar?,
        subtitleDelayMs: Int,
        ratingKey: String?,
        cacheKey: String? = null
    ): MediaItem {
        val builder = MediaItem.Builder().setUri(uri)
        // Plex's DASH stream (TrueHD passthrough): say so rather than rely on the URL's extension.
        if (uri.path?.endsWith("/start.mpd") == true) {
            builder.setMimeType(MimeTypes.APPLICATION_MPD)
            // TEST ONLY: a start URL Plex doesn't know, to check the HLS retry (the decision above used the real one).
            if (BuildConfig.DEBUG && debugOverride(DebugOverrides.KEY_BREAK_DASH)) builder.setUri(uri.toString().replace("/start.mpd?", "/start-broken.mpd?"))
        }
        // A download is stored under its id, not its (klex://) URI.
        if (cacheKey != null) builder.setCustomCacheKey(cacheKey)
        sidecar?.let { s ->
            val source = if (subtitleDelayMs == 0 || ratingKey == null) s.url else withContext(Dispatchers.IO) {
                val ext = if (s.mimeType == MimeTypes.TEXT_VTT) "vtt" else "srt"
                runCatching { Uri.fromFile(SubtitleShift.shiftedFile(appContext, s.url, "${ratingKey}_${s.streamId}", ext, subtitleDelayMs)).toString() }
                    .onFailure { Log.w("PlexPlayback", "Subtitle sync failed; showing them unmoved: ${it.message}") }
                    .getOrDefault(s.url)
            }
            builder.setSubtitleConfigurations(
                listOf(
                    MediaItem.SubtitleConfiguration.Builder(Uri.parse(source))
                        .setMimeType(s.mimeType)
                        .setLanguage(s.language)
                        .setSelectionFlags(C.SELECTION_FLAG_DEFAULT)
                        .build()
                )
            )
        }
        return builder.build()
    }

    /**
     * Switch audio and/or subtitles by reloading the current item at the current position.
     * Plex fixes the audio track and burned subtitles when a transcode session starts, so changing
     * either gets a fresh session (the old transcoder is stopped); off <-> sidecar keeps the session.
     */
    fun changeTracks(audioStreamId: String? = this.audioStreamId, choice: SubtitleChoice = subtitleChoice) {
        val newSession = audioStreamId != this.audioStreamId ||
                shownSubtitleId != subtitleChoice.streamId || // a subtitle Plex burns in although it is off
                choice is SubtitleChoice.Burn || subtitleChoice is SubtitleChoice.Burn
        val wasDirect = isDirectPlay
        val oldSidecar = attachedSidecar()
        this.audioStreamId = audioStreamId
        subtitleChoice = choice

        // Direct play switches between the file's own tracks in place. Only a subtitle file coming or
        // going, or a track this device can't play, rebuilds the stream.
        val meta = currentMeta
        if (wasDirect && meta != null && attachedSidecar() == oldSidecar &&
            DirectPlay.blocker(
                appContext, meta, streamById(meta, audioStreamId), streamById(meta, choice.streamId), passthroughOn(),
                hdr = hdrAllowed(meta)
            ) == null
        ) {
            // A load still waiting to start applies the new choice when its tracks arrive.
            if (loadJob?.isActive != true) applyDirectPlayTracks(player.currentTracks)
            return
        }
        restartStream(newSession || wasDirect)
    }

    /** Rebuild the stream at the quality now in prefs; Plex fixes quality when a session starts. */
    fun changeQuality() = restartStream(newSession = true)

    /** HDR on/off (prefs.hdrEnabled): rebuild the stream, so it direct plays again or Plex converts it to SDR. */
    fun changeHdr() = restartStream(newSession = true)

    /** Subtitle size changed: a burned-in subtitle gets its size when the transcode starts, so rebuild it; true if it restarts. */
    fun changeSubtitleSize(): Boolean {
        if (subtitleChoice !is SubtitleChoice.Burn) return false
        restartStream(newSession = true)
        return true
    }

    /**
     * What Klex can do about [error] by itself ([ErrorRecovery]): stream a broken download, convert a file that
     * doesn't play, or start a failed DASH stream as HLS. Returns what to tell the viewer, or null when it is up
     * to them ([retry]).
     */
    fun recoverFromError(error: PlaybackException): String? {
        endStallWatch()
        val meta = currentMeta ?: return null
        val cause = ErrorRecovery.cause(error.errorCode, PlaybackErrors.httpStatus(error))
        val action = ErrorRecovery.action(
            cause,
            isLocal = isLocal,
            serverThere = currentServer != null,
            isDirectPlay = isDirectPlay,
            dashCanRetry = TrueHdDelivery.retryWithHls(streamProtocol, dashFailedFor == meta.ratingKey)
        )
        Log.w("PlexPlayback", "Playing ${meta.ratingKey} failed (${error.errorCodeName}, $cause): $action")
        when (action) {
            ErrorRecovery.Action.SHOW -> return null
            ErrorRecovery.Action.STREAM_COPY -> {
                localSource = null
                beforeAutomaticRestart?.invoke()
                restartStream(newSession = true)
            }
            ErrorRecovery.Action.RETRY_HLS -> {
                dashFailedFor = meta.ratingKey
                beforeAutomaticRestart?.invoke()
                restartStream(newSession = true)
            }
            ErrorRecovery.Action.CONVERT -> fallBackToTranscode(
                error.errorCodeName,
                if (cause == ErrorRecovery.Cause.SERVER) StreamInfo.NOT_SENT else StreamInfo.FAILED
            )
        }
        return ErrorRecovery.notice(action, cause)
    }

    /** Try again: the same item at the same place, with a new session when the server converts it. */
    fun retry() {
        beforeAutomaticRestart?.invoke()
        restartStream(newSession = !isDirectPlay)
    }

    /** [reason] for the log, [failure] for the stream info. */
    private fun fallBackToTranscode(reason: String, failure: String = StreamInfo.FAILED) {
        val meta = currentMeta ?: return
        Log.w("PlexPlayback", "Direct play of ${meta.ratingKey} failed ($reason); switching to the transcoder")
        directPlayFailedFor = meta.ratingKey
        directPlayFailure = failure
        beforeAutomaticRestart?.invoke()
        restartStream(newSession = true)
    }

    // ------------------- lost connection -------------------

    private val stall = StallWatch()
    private var stallJob: Job? = null

    init {
        player.addAnalyticsListener(object : AnalyticsListener {
            override fun onLoadError(
                eventTime: AnalyticsListener.EventTime, loadEventInfo: LoadEventInfo, mediaLoadData: MediaLoadData,
                error: IOException, wasCanceled: Boolean
            ) {
                if (!isLocal && ErrorRecovery.isConnectionLoss(error)) stall.onFailure(SystemClock.elapsedRealtime())
            }

            override fun onLoadCompleted(eventTime: AnalyticsListener.EventTime, loadEventInfo: LoadEventInfo, mediaLoadData: MediaLoadData) =
                stall.onProgress()
        })
        player.addListener(object : Player.Listener {
            override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
                // ✅ Paused or played while the stream is awaited: the stream starts that way. It used to be forgotten.
                if (awaitingStream && reason == Player.PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST) pendingPlayWhenReady = playWhenReady
            }

            override fun onPlaybackStateChanged(playbackState: Int) {
                when (playbackState) {
                    Player.STATE_BUFFERING -> if (!isLocal) watchConnection()
                    Player.STATE_READY, Player.STATE_ENDED -> {
                        stall.onPlaying()
                        stallJob?.cancel()
                    }
                }
            }
        })
    }

    /** While nothing plays: give up on a server that stays out of reach, instead of a spinner without end. */
    private fun watchConnection() {
        stall.onWaiting(SystemClock.elapsedRealtime())
        if (stallJob?.isActive == true) return
        stallJob = scope.launch(Dispatchers.Main.immediate) {
            var buffered = player.bufferedPosition
            while (isActive) {
                delay(STALL_CHECK_MS)
                val now = player.bufferedPosition
                if (now > buffered) stall.onProgress()
                buffered = now
                if (!stall.isLost(SystemClock.elapsedRealtime())) continue
                Log.w("PlexPlayback", "Lost the connection while playing ${currentMeta?.ratingKey}")
                loadJob?.cancel()
                player.stop()
                stall.reset()
                onConnectionLost?.invoke()
                return@launch
            }
        }
    }

    private fun endStallWatch() {
        stallJob?.cancel()
        stallJob = null
        stall.reset()
    }

    private fun restartStream(newSession: Boolean) {
        val meta = currentMeta ?: return
        localSource?.let { local ->
            // A downloaded copy just reloads at the same place (tracks, subtitle sync); no session to renew.
            load(local.uri, positionMs, if (awaitingStream) pendingPlayWhenReady else player.playWhenReady)
            return
        }
        val server = currentServer ?: return
        // While a load waits for its decision (or never got a stream) the player is empty, so take the pending start.
        val position = positionMs
        val playWhenReady = if (awaitingStream) pendingPlayWhenReady else player.playWhenReady
        val wasTranscoding = !isDirectPlay

        if (newSession && !server.isMediaBrowser) {
            // Dropping the session id stops the old transcoder and makes chooseBestUri mint a new one.
            // (Jellyfin: the new PlaybackInfo in load ends the old conversion.)
            PlexPlayback.stopTranscode(server.baseUrl, server.accessToken, clientId, meta.ratingKey)
            timelineSessionId = PlexPlayback.sessionIdForRatingKey(meta.ratingKey)
        }
        val (uri, _) = buildStreamUri(server, meta)
        if (!newSession && wasTranscoding && isDirectPlay && !server.isMediaBrowser) {
            // Now playing the file itself: the transcoder is no longer needed.
            PlexPlayback.stopTranscode(server.baseUrl, server.accessToken, clientId, meta.ratingKey)
            timelineSessionId = PlexPlayback.sessionIdForRatingKey(meta.ratingKey)
        }
        load(uri, position, playWhenReady)
    }

    // ------------------- direct play tracks -------------------

    /** False until the tracks of a direct played file have been pointed at the viewer's choice. */
    private var directTracksApplied = true

    init {
        player.addListener(object : Player.Listener {
            override fun onTracksChanged(tracks: Tracks) {
                if (!isDirectPlay || directTracksApplied || tracks.groups.isEmpty()) return
                directTracksApplied = true
                applyDirectPlayTracks(tracks)
            }
        })
    }

    /**
     * Direct play leaves the track choice to ExoPlayer, which would take the file's default audio and
     * subtitles; select the viewer's instead. A track the device turns out not to support falls back
     * to the transcoder.
     */
    private fun applyDirectPlayTracks(tracks: Tracks) {
        val meta = currentMeta ?: return
        if (tracks.groups.isEmpty()) return
        val video = tracks.groups.filter { it.type == C.TRACK_TYPE_VIDEO }
        if (video.isNotEmpty() && video.none { it.isSupported }) return fallBackToTranscode("video not supported")

        val builder = player.trackSelectionParameters.buildUpon()
            .clearOverridesOfType(C.TRACK_TYPE_AUDIO)
            .clearOverridesOfType(C.TRACK_TYPE_TEXT)

        val audioGroups = tracks.groups.filter { it.type == C.TRACK_TYPE_AUDIO }
        val audio = matchGroup(meta, PlexStream.AUDIO, streamById(meta, audioStreamId), audioGroups)
        if (audio != null && !audio.isSupported) return fallBackToTranscode("audio track not supported")
        if (audioGroups.isNotEmpty() && audioGroups.none { it.isSupported }) return fallBackToTranscode("no playable audio")
        audio?.let { builder.setOverrideForType(TrackSelectionOverride(it.mediaTrackGroup, 0)) }

        val subtitle = streamById(meta, subtitleChoice.streamId)
        val textGroups = tracks.groups.filter { it.type == C.TRACK_TYPE_TEXT }
        val text = when {
            subtitle == null -> null
            // A subtitle file is merged in after the file's own tracks.
            attachedSidecar() != null -> textGroups.lastOrNull()
            else -> matchGroup(meta, PlexStream.SUBTITLE, subtitle, textGroups)
        }
        if (subtitle != null && text == null) Log.w("PlexPlayback", "Subtitle ${subtitle.id} not found in the file's tracks")
        builder.setTrackTypeDisabled(C.TRACK_TYPE_TEXT, text == null)
        text?.let { builder.setOverrideForType(TrackSelectionOverride(it.mediaTrackGroup, 0)) }
        player.trackSelectionParameters = builder.build()
    }

    /**
     * The player's track for a Plex stream inside the file. Both list a file's tracks in file order, so
     * the Nth audio stream is normally the Nth audio track; the language decides when they disagree
     * (the player leaves out tracks it can't read).
     */
    private fun matchGroup(meta: PlexPlaybackMeta, type: Int, stream: PlexStream?, groups: List<Tracks.Group>): Tracks.Group? {
        if (stream?.streamIndex == null) return null
        val inFile = meta.streams.filter { it.streamType == type && it.streamIndex != null }.sortedBy { it.streamIndex }
        val ordinal = inFile.indexOfFirst { it.id == stream.id }
        val byOrder = groups.getOrNull(ordinal)
        val lang = normalizeLanguage(stream.languageCode) ?: return byOrder
        if (byOrder != null && normalizeLanguage(byOrder.mediaTrackGroup.getFormat(0).language).let { it == null || it == lang }) {
            return byOrder
        }
        val ordinalInLanguage = inFile.filter { normalizeLanguage(it.languageCode) == lang }.indexOfFirst { it.id == stream.id }
        return groups.filter { normalizeLanguage(it.mediaTrackGroup.getFormat(0).language) == lang }
            .getOrNull(ordinalInLanguage) ?: byOrder
    }

    private fun normalizeLanguage(code: String?): String? =
        code?.takeIf { it.isNotBlank() && !it.equals("und", ignoreCase = true) }?.let { Util.normalizeLanguageCode(it) }

    // ------------------- audio effects -------------------

    /** Passthrough, unless stereo is wanted: the device can't fold down audio it only passes along. */
    private fun passthroughOn(): Boolean = prefs.audioPassthrough && !prefs.stereoDownmix

    /** Audio sync for the current title (remembered for it); takes effect on the next video frame. */
    fun setAudioDelay(ms: Int) {
        audioDelayMs = ms
        videoOffsetUs = ms * 1000L
        currentMeta?.let { prefs.setAudioDelayMs(it.ratingKey, ms) }
    }

    /** Where the current audio sync comes from, for the player panel. */
    fun audioDelaySource(): String =
        if (currentMeta?.let { prefs.hasTitleAudioDelay(it.ratingKey) } == true) "this title" else "default from Settings"

    /** Settings changed outside the player (e.g. a reset): pick the effect values up again. */
    fun reloadPrefs() {
        audioEffects.volumeBoostDb = prefs.volumeBoostDb
        audioEffects.vocalBoost = prefs.vocalBoost
        audioEffects.downmixToStereo = prefs.stereoDownmix
    }

    fun setVolumeBoost(db: Int) {
        prefs.volumeBoostDb = db
        audioEffects.volumeBoostDb = db
    }

    fun setVocalBoost(level: Int) {
        prefs.vocalBoost = level
        audioEffects.vocalBoost = level
    }

    /** With passthrough on, a stereo change rebuilds the stream (Plex converts the audio, or passthrough returns). */
    fun stereoChangeRestartsStream(): Boolean = prefs.audioPassthrough && currentMeta != null

    fun setStereoDownmix(on: Boolean) {
        val restart = stereoChangeRestartsStream()
        prefs.stereoDownmix = on
        audioEffects.downmixToStereo = on
        if (currentMeta == null) return
        if (restart) restartStream(newSession = true) else reconfigureAudio()
    }

    /**
     * The downmix changes the channel count, which the audio output only picks up when it's configured:
     * switching the audio track off and on does that, while the picture keeps playing.
     */
    private fun reconfigureAudio() {
        if (player.currentMediaItem == null || loadJob?.isActive == true) return
        player.trackSelectionParameters = player.trackSelectionParameters.buildUpon()
            .setTrackTypeDisabled(C.TRACK_TYPE_AUDIO, true)
            .build()
        scope.launch(Dispatchers.Main.immediate) {
            delay(100)
            player.trackSelectionParameters = player.trackSelectionParameters.buildUpon()
                .setTrackTypeDisabled(C.TRACK_TYPE_AUDIO, false)
                .build()
        }
    }

    /** A short summary for the playback settings row. */
    fun audioEffectsSummary(): String = listOfNotNull(
        "sync ${AudioEffects.delayLabel(audioDelayMs)}".takeIf { audioDelayMs != 0 },
        "volume ${AudioEffects.volumeLabel(prefs.volumeBoostDb)}".takeIf { prefs.volumeBoostDb > 0 },
        "vocals ${AudioEffects.VOCAL_LABELS[prefs.vocalBoost.coerceIn(0, 3)]}".takeIf { prefs.vocalBoost > 0 },
        "stereo".takeIf { prefs.stereoDownmix }
    ).joinToString(" · ").ifBlank { "Off" }

    /** Keep the up-to-date stream selection (e.g. after picking audio) for later rebuilds. */
    fun updateMeta(meta: PlexPlaybackMeta) {
        if (meta.ratingKey == currentMeta?.ratingKey) currentMeta = meta
    }

    fun stopAndClear() {
        loadJob?.cancel()
        loadJob = null
        awaitingStream = false
        endStallWatch()
        player.stop()
        player.clearMediaItems()
    }

    fun setSpeed(speed: Float) {
        if (abs(currentSpeed - speed) < 0.01f) return
        currentSpeed = speed
        try {
            player.playbackParameters = PlaybackParameters(speed)
        } catch (_: Throwable) {
            // ignore
        }
    }

    fun release() {
        loadJob?.cancel()
        try {
            player.stop()
            player.clearMediaItems()
            player.release()
        } catch (_: Throwable) {}
    }

    // ------------------- Plex timeline + transcode session -------------------

    fun startTimeline(server: PlexServer, meta: PlexPlaybackMeta) {
        val ratingKey = meta.ratingKey

        // Switching items: release the previous item's transcoder on the server.
        val prevKey = timelineRatingKey
        val prevBase = timelineBaseUrl
        val prevToken = timelineToken
        if (prevKey != null && prevKey != ratingKey && prevBase != null && prevToken != null && !server.isMediaBrowser) {
            PlexPlayback.stopTranscode(prevBase, prevToken, clientId, prevKey)
        }

        timelineBaseUrl = server.baseUrl
        timelineToken = server.accessToken
        timelineSessionId = PlexPlayback.sessionIdForRatingKey(ratingKey)
        timelineRatingKey = ratingKey
        timelineDurationMs = meta.durationMs

        startTicker()
    }

    /** ✅ onStop cancels the ticker; bring it back if an item is still showing. */
    fun resumeTimelineIfNeeded() {
        if (isPlayerVisible() && timelineRatingKey != null && timelineJob?.isActive != true) startTicker()
    }

    /** Backgrounded: stop the periodic reports (the item stays set). */
    fun pauseTimeline() {
        timelineJob?.cancel()
        timelineJob = null
        timelineSendJob?.cancel()
        timelineSendJob = null
    }

    /** The item is being left, whoever decided it: report where it stopped, and release the server's transcoder. */
    fun stopTimeline() {
        timelineJob?.cancel()
        timelineJob = null

        // ✅ The final report runs on a scope that outlives this screen. It used to be queued and
        // then cancelled straight away, so Plex never saved where playback stopped.
        sendStoppedTimeline()

        timelineSendJob?.cancel()
        timelineSendJob = null
        timelineTrailingJob?.cancel()
        timelineTrailingJob = null
        lastTimelineSentAtUptime = 0L

        // Release the transcoder; otherwise it runs on the server until Plex times it out.
        val base = timelineBaseUrl
        val token = timelineToken
        val ratingKey = timelineRatingKey
        if (jellyfin != null) {
            // Jellyfin: the Stopped report above ended the conversion.
            jfPlaySessionId = null
            jfSessionItem = null
            jfStartedItem = null
        } else if (base != null && token != null && ratingKey != null) {
            PlexPlayback.stopTranscode(base, token, clientId, ratingKey)
        }

        timelineBaseUrl = null
        timelineToken = null
        timelineSessionId = null
        timelineRatingKey = null
        timelineDurationMs = null
    }

    /** Report the current state to Plex now (rate-limited). */
    fun reportTimelineNow() {
        val base = timelineBaseUrl ?: return
        val token = timelineToken ?: return
        val sessionId = timelineSessionId ?: return
        val ratingKey = timelineRatingKey ?: return
        if (!isPlayerVisible()) return

        // ✅ throttle: don't spam Plex. A change inside the window is sent once the window ends
        // (it used to be dropped, e.g. buffering → playing at start, or a pause right after a
        // seek, leaving Plex on the wrong state until the next 5 s tick).
        val now = SystemClock.uptimeMillis()
        val wait = TIMELINE_MIN_INTERVAL_MS - (now - lastTimelineSentAtUptime)
        if (wait > 0) {
            if (timelineTrailingJob?.isActive != true) {
                timelineTrailingJob = scope.launch(Dispatchers.Main.immediate) {
                    // A little past the window, so PlexPlayback's own throttle (stamped on IO) lets it through.
                    delay(wait + TIMELINE_TRAILING_SLACK_MS)
                    timelineTrailingJob = null
                    reportTimelineNow()
                }
            }
            return
        }
        timelineTrailingJob?.cancel()
        timelineTrailingJob = null
        lastTimelineSentAtUptime = now

        // single-flight
        timelineSendJob?.cancel()
        timelineSendJob = scope.launch(Dispatchers.Main.immediate) {
            // ✅ Snapshot player state on the main thread only
            val playbackState = player.playbackState
            val isPlaying = player.isPlaying
            val timeMs = positionMs
            val duration = timelineDurationMs ?: player.duration.takeIf { it > 0L }
            val speed = try { player.playbackParameters.speed } catch (_: Throwable) { 1.0f }

            val state = when {
                awaitingStream || playbackState == Player.STATE_BUFFERING -> "buffering"
                isPlaying -> "playing"
                else -> "paused"
            }

            val jf = jellyfin
            if (jf != null) {
                // Jellyfin: Sessions/Playing once per stream, then Progress (ticks), once its PlaySessionId is known.
                val session = jfPlaySessionId?.takeIf { jfSessionItem == ratingKey } ?: return@launch
                val kind = if (jfStartedItem == ratingKey) JellyfinApi.ReportKind.PROGRESS else JellyfinApi.ReportKind.START
                jfStartedItem = ratingKey
                val body = JellyfinReports.body(
                    itemId = ratingKey,
                    mediaSourceId = jfMediaSourceId,
                    playSessionId = session,
                    positionMs = timeMs,
                    paused = !player.playWhenReady,
                    direct = isDirectPlay,
                    audioIndex = audioStreamId?.toIntOrNull(),
                    subtitleIndex = subtitleChoice.streamId?.toIntOrNull(),
                    event = if (kind == JellyfinApi.ReportKind.PROGRESS) "TimeUpdate" else null
                )
                withContext(Dispatchers.IO) {
                    runCatching { jf.report(base, token, kind, body) }
                        .onFailure { Log.w("JellyfinPlayback", "${kind.name} report failed: ${it.message}") }
                }
                return@launch
            }

            // ✅ Network on IO using only captured primitives
            withContext(Dispatchers.IO) {
                try {
                    PlexPlayback.sendTimeline(
                        serverBaseUrl = base,
                        token = token,
                        clientId = clientId,
                        sessionId = sessionId,
                        ratingKey = ratingKey,
                        state = state,
                        timeMs = timeMs,
                        durationMs = duration,
                        playbackRate = speed,
                        volume = 100,
                        isMuted = false
                    )
                } catch (_: Throwable) {
                    // ignore
                }
            }
        }
    }

    private fun startTicker() {
        timelineJob?.cancel()
        timelineJob = scope.launch(Dispatchers.Main.immediate) {
            while (isActive) {
                if (isPlayerVisible()) {
                    // Jellyfin's Progress about every 10 s (every other 5 s tick); pause/seek report at once.
                    if (jellyfin == null || jfTick++ % 2 == 0) reportTimelineNow()
                    keepTranscodeAliveIfPaused()
                }
                delay(5000)
            }
        }
    }

    private fun sendStoppedTimeline() {
        val base = timelineBaseUrl ?: return
        val token = timelineToken ?: return
        val sessionId = timelineSessionId ?: return
        val ratingKey = timelineRatingKey ?: return

        val jf = jellyfin
        if (jf != null) {
            val session = jfPlaySessionId?.takeIf { jfSessionItem == ratingKey } ?: return
            val body = JellyfinReports.body(
                itemId = ratingKey,
                mediaSourceId = jfMediaSourceId,
                playSessionId = session,
                positionMs = positionMs,
                paused = true,
                direct = isDirectPlay,
                audioIndex = audioStreamId?.toIntOrNull(),
                subtitleIndex = subtitleChoice.streamId?.toIntOrNull()
            )
            // ✅ Like Plex's stopped report: on a scope that outlives the screen, so the resume point is saved.
            JELLYFIN_BACKGROUND.launch {
                runCatching { jf.report(base, token, JellyfinApi.ReportKind.STOPPED, body) }
                    .onFailure { Log.w("JellyfinPlayback", "Stopped report failed: ${it.message}") }
                runCatching { jf.stopEncoding(base, token, session) }
            }
            return
        }

        PlexPlayback.sendTimelineInBackground(
            serverBaseUrl = base,
            token = token,
            clientId = clientId,
            sessionId = sessionId,
            ratingKey = ratingKey,
            state = "stopped",
            timeMs = positionMs,
            durationMs = timelineDurationMs ?: player.duration.takeIf { it > 0L }
        )
    }

    /** Plex reaps idle transcode sessions, which would kill playback for a paused viewer. */
    private fun keepTranscodeAliveIfPaused() {
        // Jellyfin keeps a conversion while Progress reports arrive (they continue while paused).
        if (player.playWhenReady || isDirectPlay || jellyfin != null) return
        val now = SystemClock.uptimeMillis()
        if (now - lastTranscodePingAtUptime < TRANSCODE_KEEPALIVE_MS) return
        lastTranscodePingAtUptime = now

        val base = timelineBaseUrl ?: return
        val token = timelineToken ?: return
        val ratingKey = timelineRatingKey ?: return
        PlexPlayback.pingTranscode(base, token, clientId, ratingKey)
    }

    private val mbClient by lazy { JellyfinClient.forDevice(appContext) }

    /**
     * The auth headers for a media request to a Jellyfin / Emby server signed in to ([ServerDirectory]),
     * matched by scheme, host and port; none for anything else (Plex carries its token its own way).
     */
    private fun mediaBrowserHeadersFor(uri: Uri): Map<String, String> {
        val server = ServerDirectory.all().firstOrNull { it.isMediaBrowser && sameOrigin(it.baseUrl, uri) } ?: return emptyMap()
        val dialect = if (server.isEmby) MbDialect.EMBY else MbDialect.JELLYFIN
        return dialect.headers(mbClient, server.accessToken).toMap()
    }

    private fun sameOrigin(baseUrl: String, uri: Uri): Boolean {
        val b = Uri.parse(baseUrl)
        fun port(u: Uri) = if (u.port > 0) u.port else if (u.scheme.equals("https", true)) 443 else 80
        return b.scheme.equals(uri.scheme, true) && b.host.equals(uri.host, true) && port(b) == port(uri)
    }

    companion object {
        private const val STALL_CHECK_MS = 500L
        /** Every title can be skipped through; Media3 only says so once the stream has been opened. */
        private val SEEK_COMMANDS = setOf(Player.COMMAND_SEEK_BACK, Player.COMMAND_SEEK_FORWARD, Player.COMMAND_SEEK_IN_CURRENT_MEDIA_ITEM)
        /** A Jellyfin item's stream before PlaybackInfo has given its URL. */
        private const val JELLYFIN_SCHEME = "jellyfin"

        /** Jellyfin's last reports and conversion stops, which must outlive the screen. */
        private val JELLYFIN_BACKGROUND = CoroutineScope(SupervisorJob() + Dispatchers.IO)

        private const val TIMELINE_MIN_INTERVAL_MS = 1200L
        private const val TIMELINE_TRAILING_SLACK_MS = 150L
        private const val TRANSCODE_KEEPALIVE_MS = 20_000L

        /**
         * A subtitle ExoPlayer can load as a file instead of the transcoder drawing it. Plain text
         * formats only, as in webui TEXT_SUBTITLE_CODECS: styled ASS/SSA and image subtitles burn in.
         */
        fun sidecarMimeType(stream: PlexStream): String? {
            if (stream.key == null) return null
            return when (stream.codec) {
                "srt", "subrip" -> MimeTypes.APPLICATION_SUBRIP
                "vtt", "webvtt" -> MimeTypes.TEXT_VTT
                else -> null
            }
        }
    }
}
