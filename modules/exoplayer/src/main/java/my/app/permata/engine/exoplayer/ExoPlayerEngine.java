package my.app.permata.engine.exoplayer;

import static java.util.Collections.emptyList;
import static java.util.Objects.requireNonNull;
import static my.app.utils.async.Completed.completed;
import static my.app.utils.async.Completed.completedNull;
import static my.app.utils.async.Completed.completedVoid;
import static my.app.utils.misc.Assert.assertMainThread;

import android.annotation.SuppressLint;
import android.content.Context;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.media3.common.C;
import androidx.media3.common.Format;
import androidx.media3.common.ParserException;
import androidx.media3.common.PlaybackException;
import androidx.media3.common.PlaybackParameters;
import androidx.media3.common.Player;
import androidx.media3.common.Timeline;
import androidx.media3.common.VideoSize;
import androidx.media3.common.util.HandlerWrapper;
import androidx.media3.common.util.UnstableApi;
import androidx.media3.common.util.Util;
import androidx.media3.datasource.DataSource;
import androidx.media3.datasource.DefaultDataSource;
import androidx.media3.datasource.DefaultHttpDataSource;
import androidx.media3.datasource.HttpDataSource;
import androidx.media3.datasource.cronet.CronetDataSource;
import androidx.media3.datasource.cronet.CronetUtil;
import androidx.media3.exoplayer.DefaultLivePlaybackSpeedControl;
import androidx.media3.exoplayer.DefaultLoadControl;
import androidx.media3.exoplayer.DefaultRenderersFactory;
import androidx.media3.exoplayer.ExoPlayer;
import androidx.media3.exoplayer.ExoTimeoutException;
import androidx.media3.exoplayer.audio.AudioSink;
import androidx.media3.exoplayer.audio.DefaultAudioSink;
import androidx.media3.exoplayer.hls.DefaultHlsExtractorFactory;
import androidx.media3.exoplayer.hls.HlsMediaSource;
import androidx.media3.exoplayer.hls.SampleQueueMappingException;
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory;
import androidx.media3.exoplayer.source.UnrecognizedInputFormatException;
import androidx.media3.exoplayer.upstream.DefaultBandwidthMeter;
import androidx.media3.exoplayer.upstream.DefaultLoadErrorHandlingPolicy;
import androidx.media3.exoplayer.upstream.LoadErrorHandlingPolicy;
import androidx.media3.extractor.DefaultExtractorsFactory;
import androidx.media3.extractor.ts.DefaultTsPayloadReaderFactory;

import org.chromium.net.CronetEngine;

import java.lang.ref.WeakReference;
import java.lang.reflect.Field;
import java.net.CookieHandler;
import java.net.CookieManager;
import java.net.CookiePolicy;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import my.app.permata.BuildConfig;
import my.app.permata.PermataApplication;
import my.app.permata.addon.SubGenAddon;
import my.app.permata.addon.TranslateAddon;
import my.app.permata.addon.TranslateAddon.Translator;
import my.app.permata.media.engine.AudioEffects;
import my.app.permata.media.engine.IptvStreamProfile;
import my.app.permata.media.engine.AudioStreamInfo;
import my.app.permata.media.engine.MediaEngine;
import my.app.permata.media.engine.MediaEngineBase;
import my.app.permata.media.engine.SubtitleStreamInfo;
import my.app.permata.media.lib.MediaLib.PlayableItem;
import my.app.permata.media.service.MediaSessionCallback;
import my.app.permata.media.sub.SubGrid;
import my.app.permata.media.sub.Subtitles;
import my.app.permata.ui.view.VideoView;
import my.app.utils.async.FutureSupplier;
import my.app.utils.log.Log;
import my.app.utils.text.SharedTextBuilder;

@UnstableApi
public class ExoPlayerEngine extends MediaEngineBase implements Player.Listener {
    @Override
    public int getId() {
        return 1;
    }

    private static final long SUB_DRAIN_COALESCE_MS = 100L;
    private static final long TRACK_AUDIT_DELAY_MS = 1200L;
    private static final long FIRST_FRAME_WATCHDOG_MS = 4500L;
    private static final int MAX_BEHIND_LIVE_RECOVERIES = 3;
    private static final Handler MAIN_HANDLER = new Handler(Looper.getMainLooper());
    @Nullable private static final DataSource.Factory cronetDsFactory;
    private static final DataSource.Factory http11DsFactory;
    private static final ExecutorService asyncIoExecutor = Executors.newFixedThreadPool(3);

    static {
        // Global CookieManager for HTTP/1.1 IPTV relays & tokenized redirect chains
        try {
            CookieManager cookieManager = new CookieManager();
            cookieManager.setCookiePolicy(CookiePolicy.ACCEPT_ALL);
            CookieHandler.setDefault(cookieManager);
        } catch (Exception ignored) {}

        String standardUserAgent = IptvStreamProfile.resolveBrowserUserAgent();

        // CRITICAL: Leave userAgent=null and defaultRequestProperties empty on DefaultHttpDataSource!
        // Media3 DefaultHttpDataSource.makeConnection() applies non-null userAgent AFTER
        // dataSpec.httpRequestHeaders, which would clobber per-stream/negotiated User-Agent.
        http11DsFactory = new DefaultHttpDataSource.Factory()
                .setUserAgent(null)
                .setAllowCrossProtocolRedirects(true)
                .setConnectTimeoutMs(10_000)
                .setReadTimeoutMs(15_000);

        CronetEngine cre = null;
        try {
            cre = CronetUtil.buildCronetEngine(PermataApplication.get(), standardUserAgent, true);
        } catch (Exception e) {
            Log.e(e, "Cronet engine initialization failed safely falling back to HTTP/1.1.");
        }

        if (cre != null) {
            // Omit RFC 9113-forbidden HTTP/2 'Connection: keep-alive' header
            cronetDsFactory = new CronetDataSource.Factory(cre, asyncIoExecutor)
                    .setConnectionTimeoutMs(10_000)
                    .setReadTimeoutMs(15_000);
        } else {
            cronetDsFactory = null;
        }
    }

    private final Accessor accessor = new Accessor(this);
    private final Timeline.Period period = new Timeline.Period();
    private final PendingLoadAudioProcessor audioProc = new PendingLoadAudioProcessor(accessor);

    private ExoPlayer player;
    private AudioEffects audioEffects;
    private int activeAudioSessionId = C.AUDIO_SESSION_ID_UNSET;
    @Nullable private String lastSyncedAudioChannelId;
    private final DefaultMediaSourceFactory mediaSourceFactory;
    private final HlsMediaSource.Factory tolerantHlsMediaSourceFactory;
    private final Context appCtx;
    private final DefaultBandwidthMeter bandwidthMeter;
    private final DefaultDataSource.Factory dsFactory;

    private volatile PlayableItem source;
    @Nullable private volatile IptvStreamProfile.ParsedRequest activeRequest;
    @NonNull private volatile List<String> activeSiblingMirrors = emptyList();
    @NonNull private volatile java.util.Map<String, String> activeHeaders = java.util.Collections.emptyMap();
    private volatile int activeProfileIndex = IptvStreamProfile.PROFILE_BROWSER_CHROME;
    private volatile boolean activeUseHttp11;
    private volatile boolean usingLearnedMirror;
    private volatile boolean headerNegotiationAttempted;
    private volatile boolean mirrorFallbackAttempted;
    private volatile boolean tolerantHlsAttempted;
    private volatile boolean formatSniffAttempted;
    private volatile int behindLiveRecoveryCount;
    private volatile boolean preparing;
    private volatile boolean buffering;
    private volatile boolean isHls;
    private volatile boolean hasSuccessfullyRendered;
    private volatile boolean firstFrameRendered;
    private volatile boolean avGuardScheduled;
    private volatile boolean avFailoverTriggered;
    private volatile boolean hasVideoView;
    private volatile boolean detachRecovered;
    private volatile boolean subSyncNeeded;
    private volatile Runnable drainBuffer;
    @Nullable private Runnable trackAuditRunnable;
    @Nullable private Runnable firstFrameWatchdogRunnable;

    private final AtomicLong activeStreamId = new AtomicLong(0);

    // Lock-free lipsync and subtitle drain controls (never acquire engineLock on ExoPlayer playback thread)
    private final AtomicInteger audioDelayMs = new AtomicInteger(0);
    private final AtomicLong pendingDelayBytes = new AtomicLong(0L);
    private final AtomicBoolean drainScheduled = new AtomicBoolean(false);
    private volatile long lastDrainUptimeMs = 0L;

    public ExoPlayerEngine(@NonNull Context ctx, @NonNull Listener listener) {
        super(listener);
        this.appCtx = ctx.getApplicationContext();

        // SMART NETWORK METERING: Assess the active network environment
        android.net.ConnectivityManager cm = (android.net.ConnectivityManager) appCtx.getSystemService(Context.CONNECTIVITY_SERVICE);
        boolean isMetered = cm != null && cm.isActiveNetworkMetered();

        // Dynamic Bandwidth Estimation
        long initialBitrate = isMetered ? 1_000_000L : 5_000_000L; // 1 Mbps (Cellular) vs 5 Mbps (Wi-Fi)
        this.bandwidthMeter = new DefaultBandwidthMeter.Builder(appCtx)
                .setInitialBitrateEstimate(initialBitrate)
                .build();

        DataSource.Factory routingHttpFactory = () -> {
            boolean useHttp11 = this.activeUseHttp11 || (cronetDsFactory == null);
            return useHttp11 ? http11DsFactory.createDataSource() : cronetDsFactory.createDataSource();
        };

        DataSource.Factory wrappingFactory = new androidx.media3.datasource.ResolvingDataSource.Factory(
                routingHttpFactory,
                dataSpec -> {
                    String scheme = dataSpec.uri.getScheme();
                    if (scheme != null && ("p2p".equalsIgnoreCase(scheme) || "p3p".equalsIgnoreCase(scheme))) {
                        Uri localProxyUri = Uri.parse("http://127.0.0.1:8080/stream?url=" + Uri.encode(dataSpec.uri.toString()));
                        return dataSpec.withUri(localProxyUri);
                    }
                    if (scheme != null && scheme.toLowerCase(java.util.Locale.ROOT).startsWith("http")) {
                        java.util.Map<String, String> headers = new java.util.HashMap<>(dataSpec.httpRequestHeaders);
                        java.util.Map<String, String> curHeaders = this.activeHeaders;
                        if (curHeaders != null && !curHeaders.isEmpty()) {
                            headers.putAll(curHeaders);
                        }
                        if (!headers.containsKey("User-Agent")) {
                            headers.put("User-Agent", IptvStreamProfile.resolveBrowserUserAgent());
                        }
                        if (!headers.containsKey("Accept")) {
                            headers.put("Accept", "*/*");
                        }
                        return dataSpec.buildUpon().setHttpRequestHeaders(headers).build();
                    }
                    return dataSpec;
                }
        );

        this.dsFactory = new DefaultDataSource.Factory(appCtx, wrappingFactory);

        // Smart IPTV Error Policy: fail fast on 401/403/406/410/451/HTTP2/SampleQueue so adaptive
        // negotiation kicks in immediately, while resiliently retrying transient live-segment glitches.
        LoadErrorHandlingPolicy iptvErrorPolicy = new IptvLoadErrorHandlingPolicy();

        // Permissive MPEG-TS flags for quirky broadcast/IPTV encoders
        int permissiveTsFlags = DefaultTsPayloadReaderFactory.FLAG_DETECT_ACCESS_UNITS
                | DefaultTsPayloadReaderFactory.FLAG_ALLOW_NON_IDR_KEYFRAMES
                | DefaultTsPayloadReaderFactory.FLAG_IGNORE_SPLICE_INFO_STREAM;

        DefaultExtractorsFactory extractorsFactory = new DefaultExtractorsFactory()
                .setTsExtractorFlags(permissiveTsFlags);

        // RAM buffering only, ensuring time-travel cache trap doesn't hit live streams
        this.mediaSourceFactory = new DefaultMediaSourceFactory(appCtx, extractorsFactory)
                .setDataSourceFactory(this.dsFactory)
                .setLoadErrorHandlingPolicy(iptvErrorPolicy);

        // Tolerant HLS factory (chunkless prep disabled + permissive TS extractor) resolves
        // SampleQueueMappingException on malformed Asian/broadcast HLS manifests.
        DefaultHlsExtractorFactory tolerantHlsExtractorFactory =
                new DefaultHlsExtractorFactory(permissiveTsFlags, true);
        this.tolerantHlsMediaSourceFactory = new HlsMediaSource.Factory(this.dsFactory)
                .setExtractorFactory(tolerantHlsExtractorFactory)
                .setAllowChunklessPreparation(false)
                .setLoadErrorHandlingPolicy(iptvErrorPolicy);

        // RENDERER UPGRADES: Hardware Fallbacks & Audio Advances
        DefaultRenderersFactory renderersFactory = new DefaultRenderersFactory(appCtx) {
            @Override
            protected void buildVideoRenderers(
                    @NonNull Context context, int extensionRendererMode,
                    @NonNull androidx.media3.exoplayer.mediacodec.MediaCodecSelector mediaCodecSelector,
                    boolean enableDecoderFallback, @NonNull android.os.Handler eventHandler,
                    @NonNull androidx.media3.exoplayer.video.VideoRendererEventListener eventListener,
                    long allowedVideoJoiningTimeMs, @NonNull ArrayList<androidx.media3.exoplayer.Renderer> out) {

                super.buildVideoRenderers(context, extensionRendererMode, mediaCodecSelector,
                        enableDecoderFallback, eventHandler, eventListener, 5000L, out);

                for (int i = 0; i < out.size(); i++) {
                    if (out.get(i).getClass() == androidx.media3.exoplayer.video.MediaCodecVideoRenderer.class) {
                        out.set(i, new androidx.media3.exoplayer.video.MediaCodecVideoRenderer(
                                context, mediaCodecSelector, allowedVideoJoiningTimeMs,
                                enableDecoderFallback, eventHandler, eventListener, 50) {

                            @Override
                            protected boolean processOutputBuffer(
                                    long positionUs, long elapsedRealtimeUs, @Nullable androidx.media3.exoplayer.mediacodec.MediaCodecAdapter codec,
                                    @Nullable java.nio.ByteBuffer buffer, int bufferIndex, int bufferFlags,
                                    int sampleCount, long bufferPresentationTimeUs,
                                    boolean isDecodeOnlyBuffer, boolean isLastBuffer,
                                    @NonNull Format format) throws androidx.media3.exoplayer.ExoPlaybackException {

                                long adjustedPositionUs = positionUs;
                                int currentDelayMs = audioDelayMs.get();

                                if (currentDelayMs < 0) {
                                    adjustedPositionUs = positionUs - (Math.abs(currentDelayMs) * 1000L);
                                }

                                return super.processOutputBuffer(
                                        adjustedPositionUs, elapsedRealtimeUs, codec, buffer, bufferIndex,
                                        bufferFlags, sampleCount, bufferPresentationTimeUs,
                                        isDecodeOnlyBuffer, isLastBuffer, format);
                            }
                        });
                        break;
                    }
                }
            }

            @Override
            protected AudioSink buildAudioSink(@NonNull Context context, boolean enableFloatOutput, boolean enableAudioTrackPlaybackParams) {
                DefaultAudioSink sink = new DefaultAudioSink.Builder(context)
                        .setEnableAudioTrackPlaybackParams(true)
                        .setAudioProcessorChain(new DefaultAudioSink.DefaultAudioProcessorChain(audioProc))
                        .build();

                sink.setListener(new AudioSink.Listener() {
                    @Override
                    public void onAudioSessionIdChanged(int audioSessionId) {
                        handleAudioSessionInitialization(audioSessionId);
                    }

                    @Override
                    public void onPositionDiscontinuity() {}
                    @Override
                    public void onUnderrun(int bufferSize, long bufferSizeMs, long elapsedSinceLastFeedMs) {}
                    @Override
                    public void onSkipSilenceEnabledChanged(boolean skipSilenceEnabled) {}
                    @Override
                    public void onAudioSinkError(@NonNull Exception audioSinkError) {}
                });

                return sink;
            }
        }.setExtensionRendererMode(DefaultRenderersFactory.EXTENSION_RENDERER_MODE_ON)
         .setEnableDecoderFallback(true);

        // Fast-zapping adaptive live IPTV buffer control
        int minBufferMs = isMetered ? 2500 : 4000;
        int maxBufferMs = isMetered ? 30000 : 50000;
        int bufferForPlaybackMs = isMetered ? 1000 : 1500;
        int bufferForPlaybackAfterRebufferMs = isMetered ? 2000 : 3500;

        DefaultLoadControl loadControl = new DefaultLoadControl.Builder()
                .setBufferDurationsMs(minBufferMs, maxBufferMs, bufferForPlaybackMs, bufferForPlaybackAfterRebufferMs)
                .setPrioritizeTimeOverSizeThresholds(true)
                .build();

        DefaultLivePlaybackSpeedControl liveSpeedControl = new DefaultLivePlaybackSpeedControl.Builder()
                .setFallbackMinPlaybackSpeed(0.94f)
                .setFallbackMaxPlaybackSpeed(1.06f)
                .build();

        // Tolerant IPTV Track Selector (accepts non-standard resolutions/profiles safely)
        androidx.media3.exoplayer.trackselection.DefaultTrackSelector trackSelector =
                new androidx.media3.exoplayer.trackselection.DefaultTrackSelector(appCtx);

        androidx.media3.exoplayer.trackselection.DefaultTrackSelector.Parameters.Builder tsBuilder =
                trackSelector.buildUponParameters()
                        .setExceedVideoConstraintsIfNecessary(true)
                        .setExceedAudioConstraintsIfNecessary(true)
                        .setExceedRendererCapabilitiesIfNecessary(true)
                        .setTunnelingEnabled(false);
        if (isMetered) {
            tsBuilder.setMaxVideoBitrate(3_000_000)
                     .setForceHighestSupportedBitrate(false);
        }
        trackSelector.setParameters(tsBuilder);

        // AUDIO FOCUS UPGRADES
        androidx.media3.common.AudioAttributes audioAttributes = new androidx.media3.common.AudioAttributes.Builder()
                .setUsage(C.USAGE_MEDIA)
                .setContentType(C.AUDIO_CONTENT_TYPE_MUSIC)
                .build();

        this.player = new ExoPlayer.Builder(appCtx, renderersFactory)
                .setMediaSourceFactory(mediaSourceFactory)
                .setLoadControl(loadControl)
                .setLivePlaybackSpeedControl(liveSpeedControl)
                .setBandwidthMeter(bandwidthMeter)
                .setTrackSelector(trackSelector)
                .setAudioAttributes(audioAttributes, false)
                .setHandleAudioBecomingNoisy(true)
                .setWakeMode(C.WAKE_MODE_NETWORK)
                .build();

        this.player.addListener(this);

        asyncIoExecutor.execute(() -> {
            synchronized (engineLock) {
                if (player == null) return;
                try {
                    Field f = player.getClass().getDeclaredField("internalPlayer");
                    f.setAccessible(true);
                    Object internal = requireNonNull(f.get(player));
                    Field fq = internal.getClass().getDeclaredField("handler");
                    fq.setAccessible(true);
                    HandlerWrapper handler = (HandlerWrapper) requireNonNull(fq.get(internal));

                    this.drainBuffer = () -> {
                        try {
                            handler.sendEmptyMessage(2);
                        } catch (Exception err) {
                            Log.w("ExoPlayerEngine: Reflection internal pipeline handling anomaly detected.", err);
                        }
                    };
                } catch (Exception err) {
                    Log.w("ExoPlayerEngine: Reflection context failed setting up internal controller targets.", err);
                }
            }
        });
    }

    private void syncAudioEffectsForSource(@Nullable PlayableItem currentSrc, final long currentGeneration) {
        if (currentSrc == null || currentSrc.getLocation() == null) return;
        final String channelIdentifier = currentSrc.getLocation().toString();
        final AudioEffects fx;
        synchronized (engineLock) {
            fx = audioEffects;
            if (fx == null || channelIdentifier.equals(lastSyncedAudioChannelId)) return;
            lastSyncedAudioChannelId = channelIdentifier;
        }
        asyncIoExecutor.execute(() -> {
            if (currentGeneration != activeStreamId.get()) return;
            fx.loadAndApplyPersistedSettingsForChannel(my.app.utils.app.App.get(), channelIdentifier);
        });
    }

    private void handleAudioSessionInitialization(int audioSessionId) {
        synchronized (engineLock) {
            if (player == null || audioSessionId == C.AUDIO_SESSION_ID_UNSET || audioSessionId == 0) return;
            if (audioEffects != null && audioSessionId == activeAudioSessionId) return;
            if (audioEffects != null) {
                audioEffects.release();
            }
            PlayableItem curSrc = source;
            String initialChannelId = (curSrc != null && curSrc.getLocation() != null)
                    ? curSrc.getLocation().toString() : null;
            audioEffects = AudioEffects.create(appCtx, 1, audioSessionId, initialChannelId);
            activeAudioSessionId = (audioEffects != null) ? audioSessionId : C.AUDIO_SESSION_ID_UNSET;
            lastSyncedAudioChannelId = initialChannelId;
            Log.i("ExoPlayerEngine", "Audio Effects pipeline re-anchored successfully to audio session: " + audioSessionId);
        }
    }

    @Override
    public void onAudioSessionIdChanged(int audioSessionId) {
        handleAudioSessionInitialization(audioSessionId);
    }

    private void universallyResolveAndPrepare(@NonNull PlayableItem sourceItem, @NonNull Uri rawUri, final long generation) {
        if (generation != activeStreamId.get()) return;

        IptvStreamProfile.ParsedRequest parsed = IptvStreamProfile.parse(rawUri);
        Uri uri = parsed.cleanUri;
        this.activeRequest = parsed;

        String rawScheme = uri.getScheme();
        final String scheme = (rawScheme == null)
                ? "http" : rawScheme.toLowerCase(java.util.Locale.ROOT).trim();

        Log.d("ExoPlayerEngine", "Routing stream: [" + uri.toString() + "]");

        // Fast handoff for LibVLC-native protocols (RTMP/UDP/RTP/MMS/SMB/FTP) OR hosts learned
        // to carry non-MediaCodec video/audio codecs (e.g. broken HLS video/avc, AC-3, MP2, LATM).
        if (IptvStreamProfile.isVlcPreferredProtocol(uri) || IptvStreamProfile.hostPrefersVlc(uri)) {
            final String reason = IptvStreamProfile.isVlcPreferredProtocol(uri)
                    ? ("Protocol requires VLC: " + scheme)
                    : ("Host requires FFmpeg/VLC decoder: " + IptvStreamProfile.hostKey(uri));
            Log.i("ExoPlayerEngine", "Fast handoff to VlcEngine | " + reason);
            my.app.utils.app.App.get().run(() -> {
                synchronized (engineLock) {
                    if (generation != activeStreamId.get() || this.source != sourceItem) return;
                    this.preparing = false;
                    this.buffering = false;
                    Optional.ofNullable(listener).ifPresent(l -> l.onEngineError(
                            this, new UnsupportedOperationException(reason)));
                }
            });
            return;
        }

        // Handle P2P proxy routing
        if (scheme.equals("p2p") || scheme.equals("p3p")) {
            this.activeUseHttp11 = true;
            applyMediaSource(sourceItem, uri, androidx.media3.common.MimeTypes.APPLICATION_M3U8, false, generation);
            return;
        }

        // Handle local files explicitly
        if (scheme.equals("file") || scheme.equals("content")) {
            this.activeUseHttp11 = false;
            String path = uri.getPath() != null ? uri.getPath().toLowerCase(java.util.Locale.ROOT) : "";
            if (path.contains(".m3u8")) {
                applyMediaSource(sourceItem, uri, androidx.media3.common.MimeTypes.APPLICATION_M3U8, true, generation);
            } else if (path.contains(".mpd")) {
                applyMediaSource(sourceItem, uri, androidx.media3.common.MimeTypes.APPLICATION_MPD, false, generation);
            } else {
                applyMediaSource(sourceItem, uri, null, false, generation);
            }
            return;
        }

        // Handle RTSP/RTSPS natively
        if (scheme.equals("rtsp") || scheme.equals("rtsps")) {
            applyMediaSource(sourceItem, uri, androidx.media3.common.MimeTypes.APPLICATION_RTSP, false, generation);
            return;
        }

        // HTTP/HTTPS: check learned working mirror first, otherwise apply learned host policy
        IptvStreamProfile.MirrorResolution learnedMirror = IptvStreamProfile.getLearnedMirror(parsed.cleanUrl);
        final Uri playUri;
        final String initialMime;
        if (learnedMirror != null && !learnedMirror.preferVlc) {
            playUri = learnedMirror.mirrorUri;
            initialMime = learnedMirror.detectedMimeType;
            this.usingLearnedMirror = true;
            this.activeProfileIndex = learnedMirror.profileIndex;
            this.activeHeaders = learnedMirror.headers;
            this.activeUseHttp11 = true;
            this.isHls = IptvStreamProfile.MIME_HLS.equals(initialMime)
                    || (Util.inferContentType(playUri) == C.CONTENT_TYPE_HLS);
            Log.i("[IPTV_MIRROR] Reusing cached mirror for ", parsed.cleanUrl, " -> ", playUri);
        } else {
            playUri = uri;
            this.usingLearnedMirror = false;
            IptvStreamProfile.HostPolicy policy = IptvStreamProfile.getHostPolicy(uri);
            this.activeProfileIndex = (policy != null) ? policy.profileIndex : IptvStreamProfile.PROFILE_BROWSER_CHROME;
            this.activeHeaders = IptvStreamProfile.resolveInitialHeaders(parsed, sourceItem.getUserAgent());
            this.activeUseHttp11 = (this.activeProfileIndex != IptvStreamProfile.PROFILE_BROWSER_CHROME)
                    || IptvStreamProfile.shouldPreferHttp11(uri)
                    || !parsed.explicitHeaders.isEmpty()
                    || this.activeHeaders.containsKey("Cookie")
                    || this.activeHeaders.containsKey("Referer")
                    || this.activeHeaders.containsKey("Origin");
            initialMime = null;
        }

        final boolean useTolerantHls = IptvStreamProfile.hostNeedsTolerantHls(playUri)
                && (Util.inferContentType(playUri) == C.CONTENT_TYPE_HLS);
        if (useTolerantHls) {
            this.tolerantHlsAttempted = true;
        }
        final String resolvedMime = useTolerantHls
                ? androidx.media3.common.MimeTypes.APPLICATION_M3U8 : initialMime;

        my.app.utils.app.App.get().run(() -> {
            if (generation == activeStreamId.get()) {
                applyMediaSource(sourceItem, playUri, resolvedMime, useTolerantHls, generation);
            }
        });
    }

    @SuppressLint("SwitchIntDef")
    @Override
    public void prepare(@NonNull PlayableItem source) {
        final long currentGeneration = activeStreamId.incrementAndGet();

        synchronized (engineLock) {
            if (player != null) {
                player.setPlayWhenReady(false);
                player.stop();
                player.setVolume(1f);
            }
            this.source = source;
            accessor.sourceChanged(source);
            cancelAvGuards();
            this.preparing = true;
            this.buffering = false;
            this.hasSuccessfullyRendered = false;
            this.firstFrameRendered = false;
            this.avGuardScheduled = false;
            this.avFailoverTriggered = false;
            this.detachRecovered = false;
            this.usingLearnedMirror = false;
            this.headerNegotiationAttempted = false;
            this.mirrorFallbackAttempted = false;
            this.tolerantHlsAttempted = false;
            this.formatSniffAttempted = false;
            this.activeSiblingMirrors = IptvStreamProfile.collectSiblingMirrors(source);
            this.behindLiveRecoveryCount = 0;
            this.subSyncNeeded = source.getPrefs().getBooleanPref(SubGenAddon.ENABLED);

            this.pendingDelayBytes.set(0L);
            this.drainScheduled.set(false);

            Uri uri = source.getLocation();
            this.isHls = Util.inferContentType(IptvStreamProfile.parse(uri).cleanUri) == C.CONTENT_TYPE_HLS;

            syncAudioEffectsForSource(source, currentGeneration);
            universallyResolveAndPrepare(source, uri, currentGeneration);
        }
    }

    @Override
    public void start() {
        synchronized (engineLock) {
            if (player != null) {
                player.setPlayWhenReady(true);
            }
            Optional.ofNullable(listener).ifPresent(l -> l.onEngineStarted(this));
            started();
        }
    }

    @Override
    public void stop() {
        synchronized (engineLock) {
            activeStreamId.incrementAndGet();
            cancelAvGuards();
            stopped(false);
            if (player != null) {
                player.setPlayWhenReady(false);
                player.stop();
            }
            this.source = null;
            this.subSyncNeeded = false;
            this.pendingDelayBytes.set(0L);
            this.drainScheduled.set(false);
            accessor.sourceChanged(null);
        }
    }

    @Override
    public void pause() {
        synchronized (engineLock) {
            stopped(true);
            if (player != null) {
                player.setPlayWhenReady(false);
            }
        }
    }

    @Override
    public PlayableItem getSource() {
        return source;
    }

    @Override
    public FutureSupplier<Long> getDuration() {
        synchronized (engineLock) {
            if (player == null) return completed(0L);
            long dur = (!isHls && source != null) ? player.getDuration() : 0L;
            return completed(dur < 0 ? 0L : dur);
        }
    }

    @Override
    public FutureSupplier<Long> getPosition() {
        return completed(pos());
    }

    @Override
    protected FutureSupplier<Long> getSubtitlePosition() {
        return completed(pos());
    }

    private long pos() {
        synchronized (engineLock) {
            if (source == null || player == null) return 0L;
            long pos = player.getCurrentPosition();
            if (isHls) {
                Timeline tl = player.getCurrentTimeline();
                if (!tl.isEmpty()) {
                    pos -= tl.getPeriod(player.getCurrentPeriodIndex(), period).getPositionInWindowMs();
                }
            }
            long offsetPos = pos - source.getOffset();
            return Math.max(offsetPos, 0L);
        }
    }

    @Override
    protected long subSchedulerClock() {
        return pos();
    }

    void syncSub(boolean restart) {
        syncSub(subSchedulerClock(), speed(), restart);
    }

    @Override
    public void setPosition(long position) {
        synchronized (engineLock) {
            if (source == null || player == null) return;
            long pos = source.getOffset() + position;
            player.seekTo(pos);
            accessor.setSubGenTimeOffset(this);
            syncSub(true);
        }
    }

    @Override
    public FutureSupplier<Float> getSpeed() {
        return completed(speed());
    }

    private float speed() {
        synchronized (engineLock) {
            if (player == null) return 1f;
            try {
                return player.getPlaybackParameters().speed;
            } catch (Exception ex) {
                return 1f;
            }
        }
    }

    @Override
    public void setSpeed(float speed) {
        synchronized (engineLock) {
            if (player != null) {
                player.setPlaybackParameters(new PlaybackParameters(speed));
            }
            syncSub(true);
        }
    }

    @Override
    public void setVideoView(@Nullable VideoView view) {
        synchronized (engineLock) {
            super.setVideoView(view);
            this.hasVideoView = (view != null);
            if (view != null) {
                this.detachRecovered = false;
            }
            if (player != null) {
                if (view == null) {
                    player.clearVideoSurface();
                } else {
                    player.setVideoSurfaceHolder(view.getVideoSurface().getHolder());
                }
            }
        }
    }

    @Override
    public float getVideoWidth() {
        synchronized (engineLock) {
            if (player == null) return 0f;
            Format f = player.getVideoFormat();
            return f == null ? 0f : f.width;
        }
    }

    @Override
    public float getVideoHeight() {
        synchronized (engineLock) {
            if (player == null) return 0f;
            Format f = player.getVideoFormat();
            return f == null ? 0f : f.height;
        }
    }

    @Nullable
    @Override
    public AudioEffects getAudioEffects() {
        synchronized (engineLock) {
            return audioEffects;
        }
    }

    @Override
    public List<AudioStreamInfo> getAudioStreamInfo() {
        synchronized (engineLock) {
            if (player == null) return emptyList();
            try {
                var groups = player.getCurrentTracks().getGroups();
                var streams = new ArrayList<AudioStreamInfo>();
                for (int i = 0; i < groups.size(); i++) {
                    var group = groups.get(i);
                    if (group.getType() != C.TRACK_TYPE_AUDIO) continue;
                    for (int j = 0; j < group.length; j++) {
                        var fmt = group.getTrackFormat(j);
                        streams.add(new AudioStreamInfo(i * 1000L + j, fmt.language, fmt.label));
                    }
                }
                return streams;
            } catch (Exception ex) {
                return emptyList();
            }
        }
    }

    @Nullable
    @Override
    public AudioStreamInfo getCurrentAudioStreamInfo() {
        synchronized (engineLock) {
            if (player == null) return null;
            try {
                var groups = player.getCurrentTracks().getGroups();
                for (int i = 0; i < groups.size(); i++) {
                    var group = groups.get(i);
                    if (group.getType() != C.TRACK_TYPE_AUDIO) continue;
                    for (int j = 0; j < group.length; j++) {
                        if (group.isTrackSelected(j)) {
                            var fmt = group.getTrackFormat(j);
                            return new AudioStreamInfo(i * 1000L + j, fmt.language, fmt.label);
                        }
                    }
                }
                return null;
            } catch (Exception ex) {
                return null;
            }
        }
    }

    @Override
    public void setCurrentAudioStream(@Nullable AudioStreamInfo info) {
        if (info == null) return;
        synchronized (engineLock) {
            if (player == null) return;
            try {
                var groups = player.getCurrentTracks().getGroups();
                for (int i = 0; i < groups.size(); i++) {
                    var group = groups.get(i);
                    if (group.getType() != C.TRACK_TYPE_AUDIO) continue;
                    for (int j = 0; j < group.length; j++) {
                        if (info.getId() != (i * 1000L + j)) continue;

                        player.setTrackSelectionParameters(player.getTrackSelectionParameters().buildUpon()
                                .setOverrideForType(new androidx.media3.common.TrackSelectionOverride(
                                        group.getMediaTrackGroup(), j))
                                .build());

                        syncAudioEffectsForSource(source, activeStreamId.get());
                        return;
                    }
                }
            } catch (Exception ex) {
                Log.e(ex, "Failed setting active exoplayer audio track target override.");
            }
        }
    }

    @NonNull
    @Override
    public FutureSupplier<Void> selectSubtitleStream() {
        var src = getSource();
        if (src == null) return completedVoid();
        var ps = src.getPrefs();
        if (!ps.getBooleanPref(SubGenAddon.ENABLED)) {
            return super.selectSubtitleStream();
        }
        this.subSyncNeeded = true;
        setCurrentSubtitleStream(new SubtitleStreamInfo.Generated(ps.getStringPref(SubGenAddon.LANG)));
        if (BuildConfig.AUTO && !src.isVideo() && (listener instanceof MediaSessionCallback)) {
            MediaSessionCallback cb = (MediaSessionCallback) listener;
            addSubtitleConsumer(cb);
        }
        return completedVoid();
    }

    @Override
    public FutureSupplier<SubGrid> getCurrentSubtitles() {
        var cur = super.getCurrentSubtitles();
        if (cur != NO_SUBTITLES) return cur;
        var src = getSource();
        if (src == null) return cur;
        var ps = src.getPrefs();
        if (!ps.getBooleanPref(SubGenAddon.ENABLED)) return cur;
        this.subSyncNeeded = true;
        setCurrentSubtitleStream(new SubtitleStreamInfo.Generated(ps.getStringPref(SubGenAddon.LANG)));
        return super.getCurrentSubtitles();
    }

    @Override
    public FutureSupplier<List<SubtitleStreamInfo>> getSubtitleStreamInfo() {
        return super.getSubtitleStreamInfo().main().map(subFiles -> {
            var src = getSource();
            if (src == null) return emptyList();
            var ps = src.getPrefs();
            if (ps.getBooleanPref(SubGenAddon.ENABLED)) {
                var streams = new ArrayList<SubtitleStreamInfo>(subFiles.size() + 1);
                streams.add(new SubtitleStreamInfo.Generated(ps.getStringPref(SubGenAddon.LANG)));
                streams.addAll(subFiles);
                return streams;
            }
            return subFiles;
        });
    }

    @Override
    public boolean isAudioDelaySupported() {
        return true;
    }

    @Override
    public int getAudioDelay() {
        return audioDelayMs.get();
    }

    @Override
    public void setAudioDelay(int milliseconds) {
        synchronized (engineLock) {
            int currentDelay = audioDelayMs.get();
            if (currentDelay == milliseconds) return;

            audioDelayMs.set(milliseconds);

            if (player != null && source != null) {
                if (milliseconds > 0) {
                    long bytesPerMs = audioProc.getEstimatedBytesPerMs();
                    int positiveDelta = milliseconds - Math.max(0, currentDelay);
                    if (positiveDelta > 0) {
                        this.pendingDelayBytes.addAndGet(positiveDelta * bytesPerMs);
                    }
                } else {
                    this.pendingDelayBytes.set(0L);
                }

                long currentPosition = player.getCurrentPosition();
                player.seekTo(currentPosition);
            }
        }
    }

    @Override
    public void close() {
        synchronized (engineLock) {
            stop();
            super.close();
            this.hasVideoView = false;
            this.detachRecovered = false;
            this.subSyncNeeded = false;
            this.drainBuffer = null;
            accessor.releasePlayerEngineReference();
            if (player != null) {
                player.removeListener(this);
                player.release();
                player = null;
            }
            this.source = null;
            Optional.ofNullable(audioEffects).ifPresent(AudioEffects::release);
            audioEffects = null;
            activeAudioSessionId = C.AUDIO_SESSION_ID_UNSET;
            lastSyncedAudioChannelId = null;
        }
    }

    @Override
    public void mute(@NonNull Context ctx) {
        synchronized (engineLock) {
            if (player != null) player.setVolume(0f);
        }
    }

    @Override
    public void unmute(@NonNull Context ctx) {
        synchronized (engineLock) {
            if (player != null) player.setVolume(1f);
        }
    }

    @Override
    public void onPlaybackStateChanged(int playbackState) {
        synchronized (engineLock) {
            if (player == null) return;
            if (playbackState == Player.STATE_BUFFERING) {
                this.buffering = true;
                Optional.ofNullable(listener).ifPresent(l -> l.onEngineBuffering(this, player.getBufferedPercentage()));
            } else if (playbackState == Player.STATE_READY) {
                if (buffering) {
                    this.buffering = false;
                    Optional.ofNullable(listener).ifPresent(l -> l.onEngineBufferingCompleted(this));
                }
                if (preparing) {
                    this.preparing = false;
                    this.hasSuccessfullyRendered = true;
                    long off = source != null ? source.getOffset() : 0L;
                    if (off > 0) player.seekTo(off);
                    accessor.setSubGenTimeOffset(this);
                    Optional.ofNullable(listener).ifPresent(l -> l.onEnginePrepared(this));

                    PlayableItem srcAfterPrepare = source;
                    if (srcAfterPrepare != null) {
                        var prefs = srcAfterPrepare.getPrefs();
                        MediaEngine.selectMediaStream(
                                prefs::getAudioIdPref,
                                prefs::getAudioLangPref,
                                prefs::getAudioKeyPref,
                                () -> completed(getAudioStreamInfo()),
                                this::setCurrentAudioStream
                        );
                    }
                }
                scheduleAvGuardsLocked(activeStreamId.get());
            } else if (playbackState == Player.STATE_ENDED) {
                final long endedGen = activeStreamId.get();
                stopped(false);
                AudioEffects fx = audioEffects;
                lastSyncedAudioChannelId = null;
                if (fx != null) {
                    asyncIoExecutor.execute(() -> {
                        if (endedGen != activeStreamId.get()) return;
                        fx.resetToGlobalSettings(my.app.utils.app.App.get());
                    });
                }
                Optional.ofNullable(listener).ifPresent(l -> l.onEngineEnded(this));
            }
        }
    }

    @Override
    public void onRenderedFirstFrame() {
        this.firstFrameRendered = true;
        Runnable w = this.firstFrameWatchdogRunnable;
        if (w != null) {
            MAIN_HANDLER.removeCallbacks(w);
            this.firstFrameWatchdogRunnable = null;
        }
    }

    private void cancelAvGuards() {
        Runnable r1 = this.trackAuditRunnable;
        if (r1 != null) {
            MAIN_HANDLER.removeCallbacks(r1);
            this.trackAuditRunnable = null;
        }
        Runnable r2 = this.firstFrameWatchdogRunnable;
        if (r2 != null) {
            MAIN_HANDLER.removeCallbacks(r2);
            this.firstFrameWatchdogRunnable = null;
        }
        this.avGuardScheduled = false;
    }

    private void scheduleAvGuardsLocked(final long gen) {
        if (avGuardScheduled || avFailoverTriggered || source == null || !source.isVideo()) return;
        avGuardScheduled = true;

        Runnable audit = () -> auditTracksForAvIntegrity(gen);
        this.trackAuditRunnable = audit;
        MAIN_HANDLER.postDelayed(audit, TRACK_AUDIT_DELAY_MS);

        if (!firstFrameRendered) {
            Runnable watchdog = () -> checkFirstFrameRendered(gen);
            this.firstFrameWatchdogRunnable = watchdog;
            MAIN_HANDLER.postDelayed(watchdog, FIRST_FRAME_WATCHDOG_MS);
        }
    }

    private void auditTracksForAvIntegrity(final long gen) {
        final String failReason;
        final Uri failUri;
        synchronized (engineLock) {
            if (gen != activeStreamId.get() || player == null || source == null || avFailoverTriggered) return;
            if (!source.isVideo() || player.getPlaybackState() != Player.STATE_READY) return;

            var groups = player.getCurrentTracks().getGroups();
            int videoTotal = 0, videoSelected = 0, audioTotal = 0, audioSelected = 0;
            StringBuilder diag = new StringBuilder();
            for (int i = 0; i < groups.size(); i++) {
                var g = groups.get(i);
                int type = g.getType();
                boolean sel = g.isSelected();
                boolean sup = g.isSupported();
                Format fmt = (g.length > 0) ? g.getTrackFormat(0) : null;
                String mime = (fmt != null && fmt.sampleMimeType != null) ? fmt.sampleMimeType : "?";
                if (diag.length() > 0) diag.append(", ");
                diag.append(type == C.TRACK_TYPE_VIDEO ? "V:" : (type == C.TRACK_TYPE_AUDIO ? "A:" : "O:"))
                    .append(mime).append("(sel=").append(sel).append(",sup=").append(sup).append(')');
                if (type == C.TRACK_TYPE_VIDEO) {
                    videoTotal++;
                    if (sel) videoSelected++;
                } else if (type == C.TRACK_TYPE_AUDIO) {
                    audioTotal++;
                    if (sel) audioSelected++;
                }
            }

            if (videoSelected == 0) {
                failReason = "No playable video track selected on ExoPlayer [" + diag + "]";
                failUri = (activeRequest != null) ? activeRequest.cleanUri : source.getLocation();
                avFailoverTriggered = true;
            } else if (audioTotal > 0 && audioSelected == 0) {
                failReason = "Audio track unsupported/unselected on ExoPlayer [" + diag + "]";
                failUri = (activeRequest != null) ? activeRequest.cleanUri : source.getLocation();
                avFailoverTriggered = true;
            } else {
                return;
            }
        }
        triggerAvFailoverToVlc(gen, failUri, failReason);
    }

    private void checkFirstFrameRendered(final long gen) {
        final String failReason;
        final Uri failUri;
        synchronized (engineLock) {
            if (gen != activeStreamId.get() || player == null || source == null || avFailoverTriggered) return;
            if (!source.isVideo() || !hasVideoView || !player.getPlayWhenReady()) return;
            if (player.getPlaybackState() != Player.STATE_READY) return;
            if (firstFrameRendered) return;
            Format vf = player.getVideoFormat();
            String vdesc = (vf != null) ? (vf.sampleMimeType + " " + vf.width + "x" + vf.height) : "none";
            failReason = "Black screen: 0 video frames rendered in " + FIRST_FRAME_WATCHDOG_MS + "ms (videoFmt=" + vdesc + ")";
            failUri = (activeRequest != null) ? activeRequest.cleanUri : source.getLocation();
            avFailoverTriggered = true;
        }
        triggerAvFailoverToVlc(gen, failUri, failReason);
    }

    private void triggerAvFailoverToVlc(final long gen, @NonNull Uri uri, @NonNull String reason) {
        Log.w("[EXO_AV_GUARD] ", reason, " -> failing over to VlcEngine for ", uri);
        IptvStreamProfile.markHostPrefersVlc(uri);
        synchronized (engineLock) {
            if (gen != activeStreamId.get()) return;
            cancelAvGuards();
            this.preparing = false;
            this.buffering = false;
            if (player != null) {
                player.setPlayWhenReady(false);
                player.stop();
            }
            Optional.ofNullable(listener).ifPresent(l -> l.onEngineError(
                    this, new IllegalStateException(reason)));
        }
    }

    @Override
    public void onVideoSizeChanged(@NonNull VideoSize videoSize) {
        Optional.ofNullable(listener).ifPresent(l -> l.onVideoSizeChanged(this, videoSize.width, videoSize.height));
    }

    private static boolean isDetachSurfaceTimeout(@Nullable PlaybackException error) {
        Throwable cause = (error == null) ? null : error.getCause();
        for (int depth = 0; (cause != null) && (depth < 8); depth++, cause = cause.getCause()) {
            if ((cause instanceof ExoTimeoutException te)
                    && (te.timeoutOperation == ExoTimeoutException.TIMEOUT_OPERATION_DETACH_SURFACE)) {
                return true;
            }
        }
        return false;
    }

    private static boolean hasCause(@Nullable Throwable err, @NonNull Class<?> target) {
        Throwable c = err;
        for (int d = 0; c != null && d < 10; d++, c = c.getCause()) {
            if (target.isInstance(c)) return true;
        }
        return false;
    }

    private static int extractHttpStatusCode(@Nullable Throwable err) {
        Throwable c = err;
        for (int d = 0; c != null && d < 10; d++, c = c.getCause()) {
            if (c instanceof HttpDataSource.InvalidResponseCodeException ire) {
                return ire.responseCode;
            }
        }
        return -1;
    }

    @Nullable
    private static String extractHttpFailedUrl(@Nullable Throwable err) {
        Throwable c = err;
        for (int d = 0; c != null && d < 10; d++, c = c.getCause()) {
            if (c instanceof HttpDataSource.HttpDataSourceException hde && hde.dataSpec != null) {
                return String.valueOf(hde.dataSpec.uri);
            }
        }
        return null;
    }

    private static boolean isHttp2ProtocolError(@Nullable Throwable err) {
        Throwable c = err;
        for (int d = 0; c != null && d < 10; d++, c = c.getCause()) {
            String msg = c.getMessage();
            if (msg != null && (msg.contains("ERR_HTTP2_PROTOCOL_ERROR")
                    || msg.contains("ERR_QUIC_PROTOCOL_ERROR")
                    || msg.contains("ERR_SPDY_"))) {
                return true;
            }
        }
        return false;
    }

    private static final class IptvLoadErrorHandlingPolicy extends DefaultLoadErrorHandlingPolicy {
        @Override
        public long getRetryDelayMsFor(@NonNull LoadErrorInfo loadErrorInfo) {
            Throwable ex = loadErrorInfo.exception;
            int httpCode = extractHttpStatusCode(ex);
            // Fail fast on WAF/auth blocks so Adaptive Header Negotiation fires immediately
            if (httpCode == 401 || httpCode == 403 || httpCode == 406 || httpCode == 410 || httpCode == 451) {
                return C.TIME_UNSET;
            }
            if (httpCode == 404 && loadErrorInfo.mediaLoadData.dataType == C.DATA_TYPE_MANIFEST) {
                return C.TIME_UNSET;
            }
            if (isHttp2ProtocolError(ex) || hasCause(ex, SampleQueueMappingException.class)
                    || hasCause(ex, ParserException.class)) {
                return C.TIME_UNSET;
            }
            // Resilient fast retry for transient live-segment 404/5xx/socket blips
            if (loadErrorInfo.errorCount <= 4) {
                return Math.min(400L * (1L << Math.min(loadErrorInfo.errorCount - 1, 3)), 2000L);
            }
            return C.TIME_UNSET;
        }

        @Override
        public int getMinimumLoadableRetryCount(int dataType) {
            return (dataType == C.DATA_TYPE_MANIFEST) ? 2 : 4;
        }
    }

    @Override
    public void onPlayerError(@NonNull PlaybackException error) {
        final long currentGeneration = activeStreamId.get();

        // 1. Surface detach timeout recovery when backgrounded
        if (isDetachSurfaceTimeout(error)) {
            boolean recoverDetach = false;
            synchronized (engineLock) {
                if (!hasVideoView && (player != null) && (source != null) && !detachRecovered) {
                    detachRecovered = true;
                    this.preparing = false;
                    this.buffering = false;
                    recoverDetach = true;
                }
            }
            if (recoverDetach) {
                Log.w("ExoPlayerEngine", "Surface detach timed out while backgrounded; recovering pipeline without failover.");
                my.app.utils.app.App.get().run(() -> {
                    synchronized (engineLock) {
                        if ((currentGeneration != activeStreamId.get()) || (player == null) || (source == null)) {
                            return;
                        }
                        if (player.getPlaybackState() == Player.STATE_IDLE) {
                            player.prepare();
                        }
                    }
                });
                return;
            }
        }

        // 2. Seamless live-edge re-sync when cellular handoff falls behind live window
        if (error.errorCode == PlaybackException.ERROR_CODE_BEHIND_LIVE_WINDOW) {
            boolean canRecoverLive = false;
            synchronized (engineLock) {
                if ((player != null) && (source != null) && (behindLiveRecoveryCount < MAX_BEHIND_LIVE_RECOVERIES)) {
                    behindLiveRecoveryCount++;
                    canRecoverLive = true;
                }
            }
            if (canRecoverLive) {
                Log.i("ExoPlayerEngine", "Behind live window (attempt " + behindLiveRecoveryCount + "); re-syncing to live edge.");
                my.app.utils.app.App.get().run(() -> {
                    synchronized (engineLock) {
                        if ((currentGeneration != activeStreamId.get()) || (player == null) || (source == null)) return;
                        player.seekToDefaultPosition();
                        player.prepare();
                    }
                });
                return;
            }
        }

        // 3. HLS SampleQueueMappingException -> retry immediately with tolerant chunkless-disabled HLS factory
        if (hasCause(error, SampleQueueMappingException.class)) {
            final PlayableItem curSrc;
            final IptvStreamProfile.ParsedRequest req;
            synchronized (engineLock) {
                if (!tolerantHlsAttempted && (source != null) && (activeRequest != null)) {
                    tolerantHlsAttempted = true;
                    curSrc = source;
                    req = activeRequest;
                } else {
                    curSrc = null;
                    req = null;
                }
            }
            if (curSrc != null && req != null) {
                Log.i("ExoPlayerEngine", "SampleQueueMappingException on " + req.cleanUrl + "; retrying with tolerant HLS extractor.");
                IptvStreamProfile.markHostNeedsTolerantHls(req.cleanUri);
                this.isHls = true;
                applyMediaSource(curSrc, req.cleanUri, androidx.media3.common.MimeTypes.APPLICATION_M3U8, true, currentGeneration);
                return;
            }
        }

        // 4. HTTP/2 protocol error on Cronet -> downgrade host to HTTP/1.1 DefaultHttpDataSource immediately
        if (isHttp2ProtocolError(error)) {
            final PlayableItem curSrc;
            final IptvStreamProfile.ParsedRequest req;
            synchronized (engineLock) {
                if (!activeUseHttp11 && (source != null) && (activeRequest != null)) {
                    activeUseHttp11 = true;
                    curSrc = source;
                    req = activeRequest;
                } else {
                    curSrc = null;
                    req = null;
                }
            }
            if (curSrc != null && req != null) {
                Log.i("ExoPlayerEngine", "HTTP/2 protocol error on " + req.cleanUrl + "; switching host to HTTP/1.1 + Cookies.");
                IptvStreamProfile.markHostPrefersHttp11(req.cleanUri);
                applyMediaSource(curSrc, req.cleanUri, null, false, currentGeneration);
                return;
            }
        }

        // 5. HTTP 401/403/406/451 WAF/anti-leech -> negotiate 8 profiles on original URL,
        //    then seamlessly rotate multi-ISP / multi-mirror candidates if all profiles fail
        int httpCode = extractHttpStatusCode(error);
        if (httpCode == 401 || httpCode == 403 || httpCode == 406 || httpCode == 451) {
            String failedUrl = extractHttpFailedUrl(error);
            Log.w("[EXO_HTTP] HTTP ", httpCode, " on profile P", activeProfileIndex,
                    " (http11=", activeUseHttp11, ") url=", failedUrl);
            final PlayableItem curSrc;
            final IptvStreamProfile.ParsedRequest req;
            final List<String> siblings;
            final int failedProfile;
            final boolean tryHeaderFirst;
            final boolean tryMirrorsAfter;
            synchronized (engineLock) {
                if ((source != null) && (activeRequest != null)
                        && IptvStreamProfile.isHttpScheme(activeRequest.cleanUri)) {
                    if (usingLearnedMirror) {
                        usingLearnedMirror = false;
                        IptvStreamProfile.invalidateLearnedMirror(activeRequest.cleanUrl);
                    }
                    if (!headerNegotiationAttempted) {
                        headerNegotiationAttempted = true;
                        // If this host already has a verified winning profile, skip brute-forcing
                        // 7 User-Agents and jump straight to the learned/sibling mirror!
                        tryHeaderFirst = !IptvStreamProfile.hasVerifiedHostProfile(activeRequest.cleanUri);
                        tryMirrorsAfter = !mirrorFallbackAttempted;
                        if (tryMirrorsAfter) mirrorFallbackAttempted = true;
                        curSrc = source;
                        req = activeRequest;
                        siblings = activeSiblingMirrors;
                        failedProfile = activeProfileIndex;
                    } else if (!mirrorFallbackAttempted) {
                        mirrorFallbackAttempted = true;
                        tryHeaderFirst = false;
                        tryMirrorsAfter = true;
                        curSrc = source;
                        req = activeRequest;
                        siblings = activeSiblingMirrors;
                        failedProfile = activeProfileIndex;
                    } else {
                        curSrc = null; req = null; siblings = emptyList();
                        failedProfile = -1; tryHeaderFirst = false; tryMirrorsAfter = false;
                    }
                } else {
                    curSrc = null; req = null; siblings = emptyList();
                    failedProfile = -1; tryHeaderFirst = false; tryMirrorsAfter = false;
                }
            }
            if (curSrc != null && req != null) {
                asyncIoExecutor.execute(() -> {
                    if (currentGeneration != activeStreamId.get()) return;
                    IptvStreamProfile.NegotiationResult res = null;
                    if (tryHeaderFirst) {
                        res = IptvStreamProfile.negotiate(req, curSrc.getUserAgent(), failedProfile);
                        if (currentGeneration != activeStreamId.get()) return;
                    }
                    if ((res == null || !res.success) && tryMirrorsAfter) {
                        res = IptvStreamProfile.negotiateMirrors(req, curSrc.getUserAgent(), siblings);
                        if (currentGeneration != activeStreamId.get()) return;
                    }
                    if (res != null && res.success && !res.preferVlc) {
                        boolean isHlsMime = IptvStreamProfile.MIME_HLS.equals(res.detectedMimeType);
                        synchronized (engineLock) {
                            if (currentGeneration != activeStreamId.get() || this.source != curSrc) return;
                            this.activeProfileIndex = res.profileIndex;
                            this.activeHeaders = res.headers;
                            this.activeUseHttp11 = res.useHttp11;
                            this.isHls = isHlsMime || (Util.inferContentType(res.resolvedUri) == C.CONTENT_TYPE_HLS);
                        }
                        applyMediaSource(curSrc, res.resolvedUri, res.detectedMimeType, false, currentGeneration);
                        return;
                    }
                    reportTerminalError(error, currentGeneration);
                });
                return;
            }
        }

        // 5b. Dead/timed-out/5xx/404/malformed node -> rotate multi-ISP / multi-mirror candidates
        if ((httpCode == 404 || httpCode == 410 || httpCode >= 500
                || hasCause(error, HttpDataSource.HttpDataSourceException.class)
                || hasCause(error, ParserException.class))
                && !hasCause(error, UnrecognizedInputFormatException.class)) {
            final PlayableItem curSrc;
            final IptvStreamProfile.ParsedRequest req;
            final List<String> siblings;
            synchronized (engineLock) {
                if (!mirrorFallbackAttempted && (source != null) && (activeRequest != null)
                        && IptvStreamProfile.isHttpScheme(activeRequest.cleanUri)) {
                    if (usingLearnedMirror) {
                        usingLearnedMirror = false;
                        IptvStreamProfile.invalidateLearnedMirror(activeRequest.cleanUrl);
                    }
                    mirrorFallbackAttempted = true;
                    curSrc = source;
                    req = activeRequest;
                    siblings = activeSiblingMirrors;
                } else {
                    curSrc = null; req = null; siblings = emptyList();
                }
            }
            if (curSrc != null && req != null) {
                asyncIoExecutor.execute(() -> {
                    if (currentGeneration != activeStreamId.get()) return;
                    IptvStreamProfile.NegotiationResult res =
                            IptvStreamProfile.negotiateMirrors(req, curSrc.getUserAgent(), siblings);
                    if (currentGeneration != activeStreamId.get()) return;
                    if (res.success && !res.preferVlc) {
                        boolean isHlsMime = IptvStreamProfile.MIME_HLS.equals(res.detectedMimeType);
                        synchronized (engineLock) {
                            if (currentGeneration != activeStreamId.get() || this.source != curSrc) return;
                            this.activeProfileIndex = res.profileIndex;
                            this.activeHeaders = res.headers;
                            this.activeUseHttp11 = res.useHttp11;
                            this.isHls = isHlsMime || (Util.inferContentType(res.resolvedUri) == C.CONTENT_TYPE_HLS);
                        }
                        applyMediaSource(curSrc, res.resolvedUri, res.detectedMimeType, false, currentGeneration);
                        return;
                    }
                    reportTerminalError(error, currentGeneration);
                });
                return;
            }
        }

        // 6. UnrecognizedInputFormatException on extensionless HTTP stream -> sniff bytes & retry once
        if (hasCause(error, UnrecognizedInputFormatException.class)) {
            final PlayableItem curSrc;
            final IptvStreamProfile.ParsedRequest req;
            synchronized (engineLock) {
                if (!formatSniffAttempted && (source != null) && (activeRequest != null)
                        && IptvStreamProfile.isHttpScheme(activeRequest.cleanUri)) {
                    formatSniffAttempted = true;
                    curSrc = source;
                    req = activeRequest;
                } else {
                    curSrc = null;
                    req = null;
                }
            }
            if (curSrc != null && req != null) {
                asyncIoExecutor.execute(() -> {
                    if (currentGeneration != activeStreamId.get()) return;
                    IptvStreamProfile.NegotiationResult sniff =
                            IptvStreamProfile.sniffFormat(req, curSrc.getUserAgent());
                    if (currentGeneration != activeStreamId.get()) return;
                    if (sniff.success && sniff.detectedMimeType != null && !sniff.preferVlc) {
                        boolean useTolHls = IptvStreamProfile.MIME_HLS.equals(sniff.detectedMimeType);
                        synchronized (engineLock) {
                            if (currentGeneration != activeStreamId.get() || this.source != curSrc) return;
                            this.activeHeaders = sniff.headers;
                            this.activeUseHttp11 = true;
                            this.isHls = useTolHls;
                            if (useTolHls) this.tolerantHlsAttempted = true;
                        }
                        applyMediaSource(curSrc, sniff.resolvedUri, sniff.detectedMimeType, useTolHls, currentGeneration);
                        return;
                    }
                    reportTerminalError(error, currentGeneration);
                });
                return;
            }
        }

        asyncIoExecutor.execute(() -> {
            if (currentGeneration != activeStreamId.get()) return;
            reportTerminalError(error, currentGeneration);
        });
    }

    private void reportTerminalError(@NonNull PlaybackException error, final long currentGeneration) {
        Log.e("ExoPlayerEngine", "Terminal stream breakdown exposed: " + error.getMessage());
        my.app.utils.app.App.get().run(() -> {
            synchronized (engineLock) {
                if (currentGeneration != activeStreamId.get()) return;
                this.preparing = false;
                this.buffering = false;
                Optional.ofNullable(listener).ifPresent(l -> l.onEngineError(this, error));
            }
        });
    }

    @Override
    protected SubGrid createSubStreamGrid() {
        this.subSyncNeeded = true;
        return accessor.createSubStreamGrid();
    }

    static class Accessor {
        private final WeakReference<ExoPlayerEngine> playerEngineRef;
        private volatile long subGenTimeOffset;
        private Subtitles.Stream subStream;
        private Subtitles.Stream subTransStream;
        private String transLang;
        private FutureSupplier<Translator> translator = completedNull();
        private boolean useBatchTranslate = true;

        private Accessor(ExoPlayerEngine player) {
            this.playerEngineRef = new WeakReference<>(player);
        }

        private void releasePlayerEngineReference() {
            this.playerEngineRef.clear();
        }

        void drainBuffer() {
            assertMainThread();
            ExoPlayerEngine p = playerEngineRef.get();
            if (p == null) return;
            if (p.drainBuffer != null) p.drainBuffer.run();
            p.syncSub(false);
        }

        @Nullable
        public PlayableItem getSource() {
            ExoPlayerEngine p = playerEngineRef.get();
            return p == null ? null : p.source;
        }

        public long getSubGenTimeOffset() {
            return subGenTimeOffset;
        }

        private void sourceChanged(@Nullable PlayableItem src) {
            if (subStream != null) subStream.clear();
            if (subTransStream != null) subTransStream.clear();
            if (src == null) {
                transLang = null;
                translator = completedNull();
                return;
            }
            var ps = src.getPrefs();
            var lang = ps.getBooleanPref(SubGenAddon.TRANSLATE) ? ps.getStringPref(SubGenAddon.TRANSLATE_LANG) : null;
            if (lang == null || !lang.equals(transLang)) {
                transLang = lang;
                translator = completedNull();
            }
        }

        void addSubtitles(String lang, @NonNull List<Subtitles.Text> subs) {
            if (subs.isEmpty()) return;
            my.app.utils.app.App.get().run(() -> {
                if (subStream == null) subStream = new Subtitles.Stream();
                var added = subStream.add(subs);
                if (transLang == null) return;
                var src = getSource();
                if (src == null) return;

                final String targetLang = transLang;
                if (translator.isDone() && translator.peek() == null) {
                    translator = TranslateAddon.get().then(a -> {
                        if (a == null || !targetLang.equals(transLang)) return completedNull();
                        return a.getTranslator(src.getPrefs(), lang, transLang);
                    });
                }

                translator.main().onSuccess(tr -> {
                    if (tr == null || !targetLang.equals(transLang)) return;
                    if (useBatchTranslate && tr.supportsBatch()) {
                        batchTranslate(tr, targetLang, added);
                    } else {
                        perItemTranslate(tr, targetLang, added);
                    }
                });
            });
        }

        private void batchTranslate(Translator tr, String targetLang, List<Subtitles.Text> subs) {
            assertMainThread();
            boolean prependPrev = false;
            if (!subStream.isEmpty()) {
                var lastItem = subStream.get(subStream.size() - 1);
                if (lastItem != null) {
                    var last = lastItem.getText().trim();
                    char lastChar = last.isEmpty() ? '\0' : last.charAt(last.length() - 1);
                    prependPrev = lastChar != '.' && lastChar != ',' && lastChar != '!' && lastChar != '?';
                }
            }
            String concat;
            try (var tb = SharedTextBuilder.get()) {
                if (prependPrev) {
                    var prevItem = subStream.get(subStream.size() - 1);
                    if (prevItem != null) {
                        tb.append(prevItem.getText()).append("/");
                    }
                }
                for (var t : subs) {
                    if (t != null) tb.append(t.getText()).append("|");
                }
                if (tb.length() > 0) {
                    tb.setLength(tb.length() - 1);
                }
                concat = tb.toString();
            }
            boolean skipFirst = prependPrev;
            Log.d("Translating: ", concat);
            tr.translate(concat).onCompletion((r, err) -> {
                if (err != null) {
                    Log.e(err);
                    return;
                }
                Log.d("Translation: ", r);
                if (r == null) return;
                String[] parts = r.split("\\\\\\|", -1);
                int off = skipFirst ? 1 : 0;
                if (subs.size() != parts.length - off) {
                    Log.d("Fall back to per item translation");
                    useBatchTranslate = false;
                    perItemTranslate(tr, targetLang, subs);
                    return;
                }
                var translated = new ArrayList<Subtitles.Text>(subs.size());
                for (int i = 0; i < subs.size(); i++) {
                    var t = subs.get(i);
                    if (t != null && (off + i) < parts.length) {
                        t.setTranslation(parts[off + i].trim());
                        translated.add(new Subtitles.Text(t.getTranslation(), t.getTime(), t.getDuration()));
                    }
                }
                my.app.utils.app.App.get().run(() -> {
                    if (!targetLang.equals(transLang)) return;
                    if (subTransStream == null) subTransStream = new Subtitles.Stream();
                    subTransStream.add(translated);
                });
            });
        }

        private void perItemTranslate(Translator tr, String targetLang, List<Subtitles.Text> subs) {
            for (var t : subs) {
                if (t == null) continue;
                tr.translate(t.getText()).onCompletion((r, err) -> {
                    if (err != null) {
                        Log.e(err);
                        return;
                    }
                    if (r == null) return;
                    t.setTranslation(r.trim());
                    var translated = new Subtitles.Text(t.getTranslation(), t.getTime(), t.getDuration());
                    my.app.utils.app.App.get().run(() -> {
                        if (!targetLang.equals(transLang)) return;
                        if (subTransStream == null) subTransStream = new Subtitles.Stream();
                        subTransStream.add(List.of(translated));
                    });
                });
            }
        }

        private void setSubGenTimeOffset(ExoPlayerEngine eng) {
            this.subGenTimeOffset = eng.subSchedulerClock();
        }

        private SubGrid createSubStreamGrid() {
            assertMainThread();
            if (subStream == null) subStream = new Subtitles.Stream();
            if (transLang == null) return new SubGrid(subStream);
            if (subTransStream == null) subTransStream = new Subtitles.Stream();

            java.util.Map<SubGrid.Position, Subtitles> m = new EnumMap<>(SubGrid.Position.class);
            m.put(SubGrid.Position.BOTTOM_LEFT, subStream);
            m.put(SubGrid.Position.BOTTOM_RIGHT, subTransStream);
            return new SubGrid(m);
        }
    }

    private class PendingLoadAudioProcessor implements androidx.media3.common.audio.AudioProcessor {
        private final Accessor accessor;
        private androidx.media3.common.audio.AudioProcessor.AudioFormat inputAudioFormat;
        private androidx.media3.common.audio.AudioProcessor.AudioFormat outputAudioFormat;
        private java.nio.ByteBuffer buffer;
        private java.nio.ByteBuffer outputBuffer;
        private boolean inputEnded;
        private volatile long bytesPerMs = 192L;

        public PendingLoadAudioProcessor(Accessor accessor) {
            this.accessor = accessor;
            this.inputAudioFormat = androidx.media3.common.audio.AudioProcessor.AudioFormat.NOT_SET;
            this.outputAudioFormat = androidx.media3.common.audio.AudioProcessor.AudioFormat.NOT_SET;
            this.buffer = EMPTY_BUFFER;
            this.outputBuffer = EMPTY_BUFFER;
        }

        public long getEstimatedBytesPerMs() {
            return bytesPerMs;
        }

        @Override
        public androidx.media3.common.audio.AudioProcessor.AudioFormat configure(
                androidx.media3.common.audio.AudioProcessor.AudioFormat inputAudioFormat)
                throws androidx.media3.common.audio.AudioProcessor.UnhandledAudioFormatException {
            this.inputAudioFormat = inputAudioFormat;
            this.outputAudioFormat = inputAudioFormat;

            if (inputAudioFormat != androidx.media3.common.audio.AudioProcessor.AudioFormat.NOT_SET) {
                int bytesPerFrame = Util.getPcmFrameSize(inputAudioFormat.encoding, inputAudioFormat.channelCount);
                long computedBytesPerMs = (inputAudioFormat.sampleRate * (long) bytesPerFrame) / 1000L;
                long prevBpm = this.bytesPerMs;
                long newBpm = computedBytesPerMs > 0 ? computedBytesPerMs : 192L;
                if (prevBpm > 0 && newBpm != prevBpm) {
                    long curPending = pendingDelayBytes.get();
                    if (curPending > 0) {
                        pendingDelayBytes.set((curPending / prevBpm) * newBpm);
                    }
                }
                this.bytesPerMs = newBpm;
            }
            return inputAudioFormat;
        }

        @Override
        public boolean isActive() {
            return inputAudioFormat != androidx.media3.common.audio.AudioProcessor.AudioFormat.NOT_SET;
        }

        @Override
        public void queueInput(java.nio.ByteBuffer inputBuffer) {
            int remaining = inputBuffer.remaining();
            if (remaining == 0) return;

            // Completely lock-free: never acquire engineLock on ExoPlayer's playback thread
            long curPending = pendingDelayBytes.get();
            if (curPending > 0) {
                int bytesToInject = (int) Math.min(4096L, curPending);
                if (buffer.capacity() < bytesToInject) {
                    buffer = java.nio.ByteBuffer.allocateDirect(bytesToInject).order(java.nio.ByteOrder.nativeOrder());
                } else {
                    buffer.clear();
                }

                for (int i = 0; i < bytesToInject; i++) {
                    buffer.put((byte) 0);
                }
                buffer.flip();
                outputBuffer = buffer;
                pendingDelayBytes.addAndGet(-bytesToInject);
                return;
            }

            if (buffer.capacity() < remaining) {
                buffer = java.nio.ByteBuffer.allocateDirect(remaining).order(java.nio.ByteOrder.nativeOrder());
            } else {
                buffer.clear();
            }

            buffer.put(inputBuffer);
            buffer.flip();
            outputBuffer = buffer;

            if (subSyncNeeded && remaining >= 1024 && accessor != null && accessor.getSource() != null) {
                long now = SystemClock.uptimeMillis();
                if ((now - lastDrainUptimeMs) >= SUB_DRAIN_COALESCE_MS && drainScheduled.compareAndSet(false, true)) {
                    lastDrainUptimeMs = now;
                    my.app.utils.app.App.get().run(() -> {
                        drainScheduled.set(false);
                        accessor.drainBuffer();
                    });
                }
            }
        }

        @Override
        public void queueEndOfStream() {
            inputEnded = true;
        }

        @Override
        public java.nio.ByteBuffer getOutput() {
            java.nio.ByteBuffer output = outputBuffer;
            outputBuffer = EMPTY_BUFFER;
            return output;
        }

        @Override
        public boolean isEnded() {
            return inputEnded && outputBuffer == EMPTY_BUFFER;
        }

        @Override
        public void flush() {
            outputBuffer = EMPTY_BUFFER;
            inputEnded = false;
        }

        @Override
        public void reset() {
            flush();
            buffer = EMPTY_BUFFER;
            inputAudioFormat = androidx.media3.common.audio.AudioProcessor.AudioFormat.NOT_SET;
            outputAudioFormat = androidx.media3.common.audio.AudioProcessor.AudioFormat.NOT_SET;
        }
    }

    private void applyMediaSource(@NonNull PlayableItem sourceItem, @NonNull Uri uri,
                                  @androidx.annotation.Nullable String mimeType,
                                  boolean useTolerantHls, final long generation) {
        my.app.utils.app.App.get().run(() -> {
            synchronized (engineLock) {
                if ((player == null) || (generation != activeStreamId.get()) || (this.source != sourceItem)) return;

                androidx.media3.common.MediaItem.Builder mediaItemBuilder = new androidx.media3.common.MediaItem.Builder()
                        .setUri(uri);

                if (mimeType != null) {
                    mediaItemBuilder.setMimeType(mimeType);
                }

                androidx.media3.common.MediaItem mediaItem = mediaItemBuilder.build();

                androidx.media3.exoplayer.source.MediaSource mediaSource = useTolerantHls
                        ? this.tolerantHlsMediaSourceFactory.createMediaSource(mediaItem)
                        : this.mediaSourceFactory.createMediaSource(mediaItem);

                this.player.setMediaSource(mediaSource);
                this.player.prepare();
            }
        });
    }
}