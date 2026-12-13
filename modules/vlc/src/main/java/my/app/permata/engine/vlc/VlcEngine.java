package my.app.permata.engine.vlc;
// [PERMATA_VER] VLC-v4.2 | 2026-12-13 | Universal CarSmartRender + Car clock/time-stretch pacing + local file boost (preserves audioDelay)

import static android.view.ViewGroup.LayoutParams.MATCH_PARENT;
import static java.util.Collections.emptyList;
import static my.app.permata.media.pref.MediaPrefs.HW_ACCEL_DECODING;
import static my.app.permata.media.pref.MediaPrefs.HW_ACCEL_DISABLED;
import static my.app.permata.media.pref.MediaPrefs.HW_ACCEL_FULL;
import static my.app.permata.media.pref.MediaPrefs.SCALE_16_9;
import static my.app.permata.media.pref.MediaPrefs.SCALE_4_3;
import static my.app.permata.media.pref.MediaPrefs.SCALE_BEST;
import static my.app.permata.media.pref.MediaPrefs.SCALE_FILL;
import static my.app.permata.media.pref.MediaPrefs.SCALE_ORIGINAL;
import static my.app.utils.async.Completed.completed;
import static my.app.utils.async.Completed.completedEmptyList;

import android.content.ContentResolver;
import android.content.Context;
import android.media.AudioManager;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.os.ParcelFileDescriptor;
import android.os.SystemClock;
import android.view.SurfaceView;
import android.view.ViewGroup;

import androidx.annotation.CallSuper;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import org.videolan.libvlc.LibVLC;
import org.videolan.libvlc.Media;
import org.videolan.libvlc.MediaPlayer;
import org.videolan.libvlc.interfaces.IMedia;
import org.videolan.libvlc.interfaces.IVLCVout;

import java.io.Closeable;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

import my.app.permata.BuildConfig;
import my.app.permata.media.engine.AudioEffects;
import my.app.permata.media.engine.IptvStreamProfile;
import my.app.permata.media.engine.LocalStreamHealerProxy;
import my.app.permata.media.engine.PlaybackBrain;
import my.app.permata.media.engine.AudioStreamInfo;
import my.app.permata.media.engine.MediaEngine;
import my.app.permata.media.engine.MediaEngineBase;
import my.app.permata.media.engine.MediaEngineException;
import my.app.permata.media.engine.SubtitleStreamInfo;
import my.app.permata.media.lib.MediaLib.PlayableItem;
import my.app.permata.media.pref.MediaPrefs;
import my.app.permata.media.pref.PlayableItemPrefs;
import my.app.permata.ui.activity.CarSmartRenderEngine;
import my.app.permata.ui.activity.MainActivityDelegate;
import my.app.permata.ui.view.VideoView;
import my.app.utils.async.FutureSupplier;
import my.app.utils.collection.CollectionUtils;
import my.app.utils.io.IoUtils;
import my.app.utils.log.Log;

/**
 * Enterprise-Grade Robust LibVLC Execution Engine for Permata Auto.
 * Section 1: Core Definitions & Context-Aware Initialisation.
 * Fully optimized with thread-safe dynamic channel switching profile synchronization
 * and non-blocking off-main-thread native LibVLC teardown.
 *
 * @author sklchan77
 */
public class VlcEngine extends MediaEngineBase
		implements MediaPlayer.EventListener, IVLCVout.OnNewVideoLayoutListener {
    public static final String MODULE_VER = "VLC-v4.2";

	private static final Handler MAIN_HANDLER = new Handler(Looper.getMainLooper());
	private static final ExecutorService VLC_RELEASE_EXECUTOR = Executors.newSingleThreadExecutor(r -> {
		Thread t = new Thread(r, "Permata-VlcRelease");
		t.setDaemon(true);
		return t;
	});

	private final VlcEngineProvider provider;
	private final LibVLC vlc;
	@Nullable private MediaPlayer player;
	@Nullable private final AudioEffects effects;

	private final Object engineLock = new Object();
	@NonNull private Source source = Source.NULL;
	private long pendingPosition = -1;
	@Nullable private VideoView videoView;
	private boolean closed = false;
	private long prepareGeneration = 0;
	private static final long VLC_STALL_TIMEOUT_MS = 16_000L;
	private static final long VLC_PARSE_TIMEOUT_MS = 3_500L;
	private static final long STABILITY_REWARD_DELAY_MS = 10_000L;
	private static final long REBUFFER_WINDOW_MS = 60_000L;
	private static final long REBUFFER_GRACE_AFTER_START_MS = 4_000L;
	private static final int REBUFFER_ESCALATION_THRESHOLD = 3;
	private static final long LIVE_RECONNECT_WINDOW_MS = 120_000L;
	private static final int MAX_LIVE_RECONNECTS_IN_WINDOW = 5;
	private PlaybackBrain.Strategy activeStrategy = PlaybackBrain.Strategy.VLC_PROXY_HW_FULL;
	@Nullable private LocalStreamHealerProxy.ProxySession activeProxySession;
	@NonNull private final java.util.Set<PlaybackBrain.Strategy> attemptedStrategies = PlaybackBrain.newSessionAttemptSet();
	private boolean usingLearnedMirror = false;
	private boolean deepBufferBoost = false;
	private boolean renderedCurrentSource = false;
	private boolean initialTracksConfigured = false;
	private boolean voutReady = false;
	private boolean inRebufferPause = false;
	private long firstPlayingUptimeMs = 0L;
	private long rebufferWindowStartMs = 0L;
	private int rebufferCountInWindow = 0;
	private long liveReconnectWindowStartMs = 0L;
	private int liveReconnectCountInWindow = 0;
	private int currentProfileIndex = IptvStreamProfile.PROFILE_BROWSER_CHROME;
	@Nullable private Uri activeOriginalUri;
	@Nullable private Uri activePlayUri;
	@NonNull private Map<String, String> activeHeaders = java.util.Collections.emptyMap();
	@NonNull private List<String> activeSiblingMirrors = emptyList();
	@Nullable private Runnable parseWatchdog;
	@Nullable private Runnable stallWatchdog;
	@Nullable private Runnable stabilityRewardRunnable;

	public VlcEngine(@NonNull VlcEngineProvider provider, @NonNull Listener listener) {
		super(listener);
		this.provider = provider;
		this.vlc = provider.getVlc();
		this.player = new MediaPlayer(vlc);
		this.player.setEventListener(this);

		int sessionId = provider.getAudioSessionId();
		Context appCtx = vlc.getAppContext().getApplicationContext();

		this.effects = (sessionId != AudioManager.ERROR) ? AudioEffects.create(appCtx, 0, sessionId) : null;
		Log.i("[VLC][VER] VlcEngine=" + MODULE_VER);
	}

	@Nullable
	private MediaPlayer ensurePlayerLocked() {
		if (closed) return null;
		if (player == null) {
			MediaPlayer mp = new MediaPlayer(vlc);
			mp.setEventListener(this);
			player = mp;
			if (videoView != null && Looper.myLooper() == Looper.getMainLooper()) {
				IVLCVout out = mp.getVLCVout();
				out.setVideoView(videoView.getVideoSurface());
				out.setSubtitlesView(videoView.getSubtitleSurface());
				out.attachViews(this);
				setSurfaceSize(videoView);
			}
		}
		return player;
	}

	private static void retireAsync(@Nullable MediaPlayer retiredPlayer, @Nullable Source retiredSource) {
		if (retiredPlayer == null && (retiredSource == null || retiredSource == Source.NULL)) {
			return;
		}
		if (retiredPlayer != null) {
			try {
				retiredPlayer.setEventListener(null);
			} catch (Throwable ignored) {}

			if (Looper.myLooper() == Looper.getMainLooper()) {
				try {
					retiredPlayer.getVLCVout().detachViews();
				} catch (Throwable ignored) {}
				VLC_RELEASE_EXECUTOR.execute(() -> releaseNativeResources(retiredPlayer, retiredSource));
			} else {
				MAIN_HANDLER.post(() -> {
					try {
						retiredPlayer.getVLCVout().detachViews();
					} catch (Throwable ignored) {}
					VLC_RELEASE_EXECUTOR.execute(() -> releaseNativeResources(retiredPlayer, retiredSource));
				});
			}
		} else {
			VLC_RELEASE_EXECUTOR.execute(() -> releaseNativeResources(null, retiredSource));
		}
	}

	private static void releaseNativeResources(@Nullable MediaPlayer retiredPlayer, @Nullable Source retiredSource) {
		if (retiredPlayer != null) {
			try {
				retiredPlayer.stop();
			} catch (Throwable ex) {
				Log.w(ex, "VlcEngine: Exception during async MediaPlayer.stop()");
			}
			try {
				retiredPlayer.release();
			} catch (Throwable ex) {
				Log.w(ex, "VlcEngine: Exception during async MediaPlayer.release()");
			}
		}
		if (retiredSource != null && retiredSource != Source.NULL) {
			try {
				retiredSource.close();
			} catch (Throwable ignored) {}
		}
	}

	@Override
	public int getId() {
		return MediaPrefs.MEDIA_ENG_VLC;
	}

	private void closeActiveProxySessionLocked() {
		LocalStreamHealerProxy.ProxySession old = this.activeProxySession;
		this.activeProxySession = null;
		if (old != null) {
			LocalStreamHealerProxy.getInstance().closeSession(old);
		}
	}

	@Override
	public void prepare(@NonNull PlayableItem sourceItem) {
		IptvStreamProfile.ParsedRequest parsed = IptvStreamProfile.parse(sourceItem.getLocation());
		// LibVLC cannot decrypt Widevine/PlayReady/ClearKey DRM; fail fast instead of spinning.
		if (parsed.drmConfig != null) {
			Log.w("[PHOENIX_VLC] DRM stream requires Media3 ExoPlayer (", parsed.drmConfig.scheme, "): ", parsed.cleanUrl);
			synchronized (engineLock) {
				cancelWatchdogsLocked();
				closeActiveProxySessionLocked();
				this.source = new Source(sourceItem, null);
			}
			MAIN_HANDLER.post(() -> Optional.ofNullable(listener).ifPresent(l -> l.onEngineError(
					this, new MediaEngineException("DRM playback failed on ExoPlayer (" + parsed.drmConfig.scheme + ")"))));
			return;
		}
		// If ExoPlayer's Phoenix Healer Proxy just confirmed this host/URL + DoH + all global mirrors
		// are unreachable or dead within the last few seconds, skip duplicating a 16s timeout in VLC.
		boolean hostDown = IptvStreamProfile.isHostRecentlyUnreachable(parsed.cleanUri);
		boolean urlExhausted = IptvStreamProfile.isRecentlyExhausted(parsed.cleanUrl);
		if (IptvStreamProfile.isHttpScheme(parsed.cleanUri)
				&& (hostDown || urlExhausted)
				&& IptvStreamProfile.getLearnedMirror(parsed.cleanUrl) == null) {
			String why = hostDown ? "Stream server unreachable (connection timed out)"
					: "All stream profiles and mirrors failed";
			Log.w("[PHOENIX_VLC] Skipping duplicate dead-origin connect (", why, ") for ", parsed.cleanUrl);
			synchronized (engineLock) {
				cancelWatchdogsLocked();
				closeActiveProxySessionLocked();
				this.source = new Source(sourceItem, null);
			}
			MAIN_HANDLER.post(() -> Optional.ofNullable(listener).ifPresent(l -> l.onEngineError(
					this, new MediaEngineException(why))));
			return;
		}
		List<String> siblings = IptvStreamProfile.collectSiblingMirrors(sourceItem);
		PlaybackBrain.Strategy initialStrategy =
				PlaybackBrain.selectInitialStrategy(PlaybackBrain.EngineKind.VLC, parsed.cleanUri);
		synchronized (engineLock) {
			cancelWatchdogsLocked();
			closeActiveProxySessionLocked();
			attemptedStrategies.clear();
			deepBufferBoost = false;
			liveReconnectWindowStartMs = 0L;
			liveReconnectCountInWindow = 0;
			activeOriginalUri = parsed.cleanUri;
			activeSiblingMirrors = siblings;
		}
		launchVlcStrategy(sourceItem, parsed, initialStrategy);
	}

	private void launchVlcStrategy(@NonNull PlayableItem sourceItem,
								   @NonNull IptvStreamProfile.ParsedRequest parsed,
								   @NonNull PlaybackBrain.Strategy strategy) {
		IptvStreamProfile.MirrorResolution learned = IptvStreamProfile.getLearnedMirror(parsed.cleanUrl);
		final Uri upstreamUri;
		final String learnedMime;
		final Map<String, String> headers;
		final int prof;
		final boolean usedMirror;
		if (learned != null) {
			upstreamUri = learned.mirrorUri;
			learnedMime = learned.detectedMimeType;
			headers = learned.headers;
			prof = learned.profileIndex;
			usedMirror = true;
		} else {
			upstreamUri = parsed.cleanUri;
			learnedMime = null;
			headers = IptvStreamProfile.resolveInitialHeaders(parsed, sourceItem.getUserAgent());
			IptvStreamProfile.HostPolicy policy = IptvStreamProfile.getHostPolicy(parsed.cleanUri);
			prof = (policy != null) ? policy.profileIndex : IptvStreamProfile.PROFILE_BROWSER_CHROME;
			usedMirror = false;
		}

		LocalStreamHealerProxy.ProxySession newSession = null;
		Uri playUri = upstreamUri;
		if (strategy.useProxy && IptvStreamProfile.isHttpScheme(upstreamUri)) {
			newSession = LocalStreamHealerProxy.getInstance().createSession(
					parsed.cleanUrl,
					upstreamUri.toString(),
					learnedMime,
					sourceItem.getName(),
					sourceItem.getUserAgent(),
					headers,
					prof,
					activeSiblingMirrors,
					strategy.sanitizeManifest,
					true);
			if (newSession != null) {
				playUri = strategy.tsStitch ? newSession.stitchUri : newSession.proxyUri;
			}
		}

		final Source prevSource;
		synchronized (engineLock) {
			if (closed) {
				if (newSession != null) LocalStreamHealerProxy.getInstance().closeSession(newSession);
				return;
			}
			cancelWatchdogsLocked();
			closeActiveProxySessionLocked();
			activeProxySession = newSession;
			activeStrategy = strategy;
			attemptedStrategies.add(strategy);
			usingLearnedMirror = usedMirror;
			currentProfileIndex = prof;
			activePlayUri = playUri;
			activeHeaders = headers;
			renderedCurrentSource = false;
			initialTracksConfigured = false;
			voutReady = false;
			inRebufferPause = false;
			firstPlayingUptimeMs = 0L;
			rebufferWindowStartMs = 0L;
			rebufferCountInWindow = 0;
			prepareGeneration++;
			stopped(false);
			prevSource = this.source;
			this.source = Source.NULL;
			ensurePlayerLocked();
		}
		retireAsync(null, prevSource);

		Log.i("[PHOENIX_VLC][" + MODULE_VER + "] Launching strategy ", strategy, " | proxy=", (newSession != null),
				", tsStitch=", (strategy.tsStitch && newSession != null), " -> ", parsed.cleanUrl);

		Media media = null;
		ParcelFileDescriptor fd = null;
		String scheme = playUri.getScheme();

		try {
			if ("content".equals(scheme)) {
				ContentResolver cr = vlc.getAppContext().getContentResolver();
				fd = cr.openFileDescriptor(playUri, "r");
				media = (fd != null) ? new Media(vlc, fd.getFileDescriptor()) : new Media(vlc, playUri);
			} else {
				media = new Media(vlc, playUri);
			}

			boolean isNetwork = (scheme != null) && !"file".equalsIgnoreCase(scheme) && !"content".equalsIgnoreCase(scheme);
			if (scheme != null && ("http".equalsIgnoreCase(scheme) || "https".equalsIgnoreCase(scheme))) {
				if (newSession == null) {
					String agent = headers.get("User-Agent");
					if (agent == null || agent.trim().isEmpty()) {
						agent = IptvStreamProfile.resolveBrowserUserAgent();
					}
					media.addOption(":http-user-agent=" + agent.trim());
					String referer = headers.get("Referer");
					if (referer != null && !referer.trim().isEmpty()) {
						media.addOption(":http-referrer=" + referer.trim());
					}
				}
				media.addOption(":http-reconnect");
			} else if (scheme != null && ("rtsp".equalsIgnoreCase(scheme) || "rtsps".equalsIgnoreCase(scheme))) {
				media.addOption(":rtsp-tcp");
			}

			// Universal Car & local A/V pacing optimizations (strictly additive on top of per-item audioDelay)
			media.addOption(":audio-time-stretch");
			if (CarSmartRenderEngine.get().isCarSessionActive() || BuildConfig.AUTO) {
				media.addOption(":clock-jitter=0");
				media.addOption(":clock-synchro=0");
			}

			if (isNetwork || sourceItem.isStream()) {
				// Exceed 8-second HLS chunk duration (8.5s/8.0s base, 11.0s/10.0s boost) on BOTH
				// HLS and continuous TS stitch so LibVLC never starves or drops frames between chunks.
				int netCacheMs = deepBufferBoost ? 11000 : 8500;
				int liveCacheMs = deepBufferBoost ? 10000 : 8000;
				media.addOption(":network-caching=" + netCacheMs);
				media.addOption(":live-caching=" + liveCacheMs);
				media.addOption(":file-caching=2500");
				if (!strategy.tsStitch) {
					media.addOption(":drop-late-frames");
				}
				if (CarSmartRenderEngine.get().isUltraSmoothRecommended()) {
					media.addOption(":avcodec-fast");
				}
				// Prevent LibVLC ABR bitrate ping-ponging when reading from localhost RAM cache
				// (cached hits look like 500 Mbps vs misses at 2 Mbps, causing 6s MediaCodec flushes)
				if (newSession != null && !strategy.tsStitch) {
					android.net.ConnectivityManager cm = (android.net.ConnectivityManager)
							vlc.getAppContext().getSystemService(Context.CONNECTIVITY_SERVICE);
					boolean isMetered = (cm != null) && cm.isActiveNetworkMetered();
					media.addOption(":adaptive-logic=highest");
					media.addOption(":adaptive-maxwidth=" + (isMetered ? 1280 : 1920));
				}
			} else {
				// Fast local file caching & low-overhead decode for local MP4/MKV/FLAC/MP3 playback
				media.addOption(":file-caching=1500");
				media.addOption(":avcodec-fast");
			}

			if (sourceItem.isSeekable()) {
				media.addOption(":input-fast-seek");
			}

			switch (strategy) {
				case VLC_PROXY_SW_FFMPEG -> media.setHWDecoderEnabled(false, false);
				case VLC_PROXY_HW_NODR -> {
					media.setHWDecoderEnabled(true, true);
					media.addOption(":no-mediacodec-dr");
					media.addOption(":no-omxil-dr");
				}
				case VLC_PROXY_TS_STITCH,
				     VLC_PROXY_HW_FULL -> media.setHWDecoderEnabled(true, true);
				default -> {
					switch (sourceItem.getPrefs().getHwAccelPref()) {
						case HW_ACCEL_DECODING -> {
							media.setHWDecoderEnabled(true, true);
							media.addOption(":no-mediacodec-dr");
							media.addOption(":no-omxil-dr");
						}
						case HW_ACCEL_FULL -> media.setHWDecoderEnabled(true, true);
						case HW_ACCEL_DISABLED -> media.setHWDecoderEnabled(false, false);
					}
				}
			}

			final PendingSource pending = new PendingSource(sourceItem, media, fd);
			synchronized (engineLock) {
				if (closed) {
					retireAsync(null, pending);
					return;
				}
				this.source = pending;
			}

			if (media.isParsed() || sourceItem.isStream()) {
				// Live network streams do not need blocking pre-parse; bind & play immediately so
				// MediaPlayer + stallWatchdog own the full lifecycle with zero parseAsync() hangs!
				prepared(pending);
			} else {
				final Media finalMedia = media;
				final long parseGen;
				synchronized (engineLock) {
					parseGen = prepareGeneration;
					Runnable pw = () -> {
						boolean stillPending;
						synchronized (engineLock) {
							stillPending = !closed && parseGen == prepareGeneration && this.source == pending;
						}
						if (stillPending) {
							finalMedia.setEventListener(null);
							prepared(pending);
						}
					};
					parseWatchdog = pw;
					MAIN_HANDLER.postDelayed(pw, VLC_PARSE_TIMEOUT_MS);
				}
				finalMedia.setEventListener(e -> {
					if (e.type == IMedia.Event.ParsedChanged || finalMedia.isParsed()) {
						finalMedia.setEventListener(null);
						prepared(pending);
					}
				});
				finalMedia.parseAsync();
			}
		} catch (Throwable ex) {
			IoUtils.close(fd);
			if (media != null) {
				media.setEventListener(null);
				media.release();
			}
			final Source stale;
			synchronized (engineLock) {
				if (this.source == Source.NULL) {
					this.source = new Source(sourceItem, null);
					stale = null;
				} else {
					stale = this.source;
					this.source = new Source(sourceItem, null);
				}
			}
			retireAsync(null, stale);
			Optional.ofNullable(listener).ifPresent(l -> l.onEngineError(this, ex));
		}
	}

	private void prepared(@NonNull PendingSource pendingSource) {
		final MediaPlayer mp;
		synchronized (engineLock) {
			if (closed || pendingSource != this.source) {
				retireAsync(null, pendingSource);
				return;
			}
			mp = ensurePlayerLocked();
			if (mp == null) {
				this.source = Source.NULL;
				retireAsync(null, pendingSource);
				return;
			}
			if (parseWatchdog != null) {
				MAIN_HANDLER.removeCallbacks(parseWatchdog);
				parseWatchdog = null;
			}
			this.source = pendingSource.prepare();
			this.pendingPosition = -1;
		}

		IMedia media = pendingSource.getMedia();
		long off = pendingSource.getItem().getOffset();
		mp.setMedia(media);
		pendingSource.release();

		// --- Dynamic Per-File Channel Profile Sync Sequence ---
		if (effects != null) {
			String channelIdentifier = "vlc_file_" + pendingSource.getItem().getLocation().hashCode();
			effects.loadAndApplyPersistedSettingsForChannel(vlc.getAppContext(), channelIdentifier);
		}
		// ------------------------------------------------------

		if (off > 0) {
			mp.setTime(off);
		}
		Optional.ofNullable(listener).ifPresent(l -> l.onEnginePrepared(this));
	}

	private void cancelWatchdogsLocked() {
		if (parseWatchdog != null) {
			MAIN_HANDLER.removeCallbacks(parseWatchdog);
			parseWatchdog = null;
		}
		if (stallWatchdog != null) {
			MAIN_HANDLER.removeCallbacks(stallWatchdog);
			stallWatchdog = null;
		}
		if (stabilityRewardRunnable != null) {
			MAIN_HANDLER.removeCallbacks(stabilityRewardRunnable);
			stabilityRewardRunnable = null;
		}
	}

	private void scheduleStallWatchdogLocked() {
		if (stallWatchdog != null) {
			MAIN_HANDLER.removeCallbacks(stallWatchdog);
			stallWatchdog = null;
		}
		PlayableItem item = source.getItem();
		if (item == null || !item.isStream()) return;
		final long gen = prepareGeneration;
		Runnable r = () -> {
			boolean stalled;
			synchronized (engineLock) {
				if (closed || gen != prepareGeneration || source == Source.NULL) return;
				PlayableItem cur = source.getItem();
				boolean needsVideo = (cur != null) && cur.isVideo() && (videoView != null);
				stalled = !renderedCurrentSource || (needsVideo && !voutReady);
			}
			if (stalled) {
				Log.w("[PHOENIX_VLC] Strategy ", activeStrategy, " stalled >", VLC_STALL_TIMEOUT_MS,
						"ms (rendered=", renderedCurrentSource, ", vout=", voutReady, "); escalating.");
				escalateVlcStrategy(PlaybackBrain.FailureCause.VIDEO_DECODE_OR_BLACK,
						"VLC stream stalled without video/audio output");
			}
		};
		stallWatchdog = r;
		MAIN_HANDLER.postDelayed(r, VLC_STALL_TIMEOUT_MS);
	}

	private void scheduleStabilityRewardLocked() {
		if (stabilityRewardRunnable != null) return;
		final long gen = prepareGeneration;
		Runnable r = () -> {
			final Uri winUri;
			final PlaybackBrain.Strategy winStrategy;
			synchronized (engineLock) {
				if (closed || gen != prepareGeneration || source == Source.NULL) return;
				PlayableItem cur = source.getItem();
				if (cur == null || !renderedCurrentSource) return;
				if (cur.isVideo() && videoView != null && !voutReady) return;
				if (rebufferCountInWindow >= 2) return;
				winUri = (activeOriginalUri != null) ? activeOriginalUri : cur.getLocation();
				winStrategy = activeStrategy;
			}
			PlaybackBrain.recordStableSuccess(winUri, winStrategy);
		};
		stabilityRewardRunnable = r;
		MAIN_HANDLER.postDelayed(r, STABILITY_REWARD_DELAY_MS);
	}

	@Override
	public void start() {
		synchronized (engineLock) {
			if (player != null) {
				player.play();
				scheduleStallWatchdogLocked();
			}
		}
	}

	@Override
	public void stop() {
		final MediaPlayer retiredPlayer;
		final Source retiredSource;
		synchronized (engineLock) {
			cancelWatchdogsLocked();
			closeActiveProxySessionLocked();
			stopped(false);
			pendingPosition = -1;
			retiredPlayer = this.player;
			this.player = null;
			retiredSource = this.source;
			this.source = Source.NULL;
		}
		MAIN_HANDLER.post(() -> CarSmartRenderEngine.get().setVideoPlaybackActive(false, "vlc_video"));
		retireAsync(retiredPlayer, retiredSource);
	}

	@Override
	public void pause() {
		synchronized (engineLock) {
			stopped(true);
			if (player != null) {
				player.pause();
			}
		}
		MAIN_HANDLER.post(() -> CarSmartRenderEngine.get().setVideoPlaybackActive(false, "vlc_video"));
	}

	@Override
	public PlayableItem getSource() {
		synchronized (engineLock) {
			return source.getItem();
		}
	}

	@NonNull
	@Override
	public FutureSupplier<Long> getDuration() {
		synchronized (engineLock) {
			if (!source.isSeekable()) {
				return completed(0L);
			}
			long dur = source.getDuration();
			if (dur <= 0 && player != null) {
				dur = player.getLength();
				if (dur > 0) {
					source.setDuration(dur);
					return completed(dur);
				} else {
					return completed(0L);
				}
			}
			return completed(Math.max(dur, 0L));
		}
	}

	@NonNull
	@Override
	public FutureSupplier<Long> getPosition() {
		final long pos;
		final float rate;
		synchronized (engineLock) {
			pos = pos();
			rate = (player != null) ? player.getRate() : 1.0f;
		}
		syncSub(pos, rate, false);
		return completed(pos);
	}

	@NonNull
	@Override
	protected FutureSupplier<Long> getSubtitlePosition() {
		return completed(pos());
	}

	private long pos() {
		synchronized (engineLock) {
			Source src = source;
			if (src == Source.NULL || !src.isSeekable()) {
				return 0L;
			}
			long current = (pendingPosition == -1)
					? ((player != null) ? player.getTime() : 0L)
					: pendingPosition;
			return Math.max(current - src.getItem().getOffset(), 0L);
		}
	}

	@Override
	public void setPosition(long position) {
		synchronized (engineLock) {
			Source src = source;
			if (src == Source.NULL) return;

			long pos = src.getItem().getOffset() + position;
			if ((isPlaying() || isPaused()) && player != null) {
				player.setTime(pos);
				syncSub(position, player.getRate(), true);
			} else {
				pendingPosition = pos;
			}
		}
	}

	@NonNull
	@Override
	public FutureSupplier<Float> getSpeed() {
		synchronized (engineLock) {
			return completed((player != null) ? player.getRate() : 1.0f);
		}
	}

	@Override
	public void setSpeed(float speed) {
		synchronized (engineLock) {
			if (player != null) {
				player.setRate(speed);
			}
			syncSub(pos(), speed, true);
		}
	}

	@Override
	public void mute(Context ctx) {
		synchronized (engineLock) {
			if (player != null) {
				player.setVolume(0);
			}
		}
	}

	@Override
	public void unmute(Context ctx) {
		synchronized (engineLock) {
			if (player != null) {
				player.setVolume(100);
			}
		}
	}

	@Override
	public void setVideoView(@Nullable VideoView view) {
		synchronized (engineLock) {
			super.setVideoView(view);
			this.videoView = view;
			if (player == null) return;
			IVLCVout out = player.getVLCVout();
			out.detachViews();

			if (view != null) {
				out.setVideoView(view.getVideoSurface());
				out.setSubtitlesView(view.getSubtitleSurface());
				out.attachViews(this);
				setSurfaceSize(view);
			}
		}
	}

	@Override
	public float getVideoWidth() {
		synchronized (engineLock) {
			float w = source.getVideoWidth();
			if ((int) w == 0 && player != null) {
				MediaPlayer.TrackDescription[] tracks = player.getVideoTracks();
				if (tracks != null && tracks.length > 0) {
					return tracks[0].id;
				}
			}
			return w;
		}
	}

	@Override
	public float getVideoHeight() {
		synchronized (engineLock) {
			float h = source.getVideoHeight();
			if ((int) h == 0 && player != null) {
				MediaPlayer.TrackDescription[] tracks = player.getVideoTracks();
				if (tracks != null && tracks.length > 0) {
					return tracks[0].id;
				}
			}
			return h;
		}
	}

	@Nullable
	@Override
	public AudioEffects getAudioEffects() {
		return effects;
	}

	@NonNull
	@Override
	public List<AudioStreamInfo> getAudioStreamInfo() {
		synchronized (engineLock) {
			if (source == Source.NULL || player == null) return emptyList();
			MediaPlayer.TrackDescription[] tracks = player.getAudioTracks();
			if (tracks == null || tracks.length == 0) return emptyList();

			IMedia m = player.getMedia();
			if (m == null) return emptyList();

			try {
				List<AudioStreamInfo> streams = new ArrayList<>(tracks.length);
				for (MediaPlayer.TrackDescription td : tracks) {
					if (td.id == -1) continue;
					IMedia.Track track = m.getTrack(td.id);
					if (track instanceof IMedia.AudioTrack audioTrack) {
						streams.add(new AudioStreamInfo(td.id, audioTrack.language, td.name));
					}
				}
				return streams;
			} finally {
				m.release();
			}
		}
	}

	@Nullable
	@Override
	public AudioStreamInfo getCurrentAudioStreamInfo() {
		synchronized (engineLock) {
			if (player == null) return null;
			int id = player.getAudioTrack();
			return CollectionUtils.find(getAudioStreamInfo(), s -> s.getId() == id);
		}
	}

	@Override
	public void setCurrentAudioStream(@Nullable AudioStreamInfo info) {
		synchronized (engineLock) {
			if (player == null) return;
			int targetId = (info != null) ? (int) info.getId() : -1;
			// Avoid redundant setAudioTrack() calls on already-active tracks (prevents ES pipeline flush)
			if (player.getAudioTrack() != targetId) {
				player.setAudioTrack(targetId);
			}

			// --- Audio Stream Track Switch Presets Migration Loop ---
			if (info != null && effects != null && source != Source.NULL) {
				String streamTrackIdentifier = "vlc_file_" + source.getItem().getLocation().hashCode() + "_track_" + info.getId();
				effects.loadAndApplyPersistedSettingsForChannel(vlc.getAppContext(), streamTrackIdentifier);
			}
			// --------------------------------------------------------
		}
	}

	@Override
	public boolean isAudioDelaySupported() {
		return true;
	}

	@Override
	public int getAudioDelay() {
		synchronized (engineLock) {
			return (player != null) ? (int) (player.getAudioDelay() / 1000) : 0;
		}
	}

	@Override
	public void setAudioDelay(int milliseconds) {
		synchronized (engineLock) {
			if (player != null) {
				player.setAudioDelay(milliseconds * 1000L);
			}
		}
	}

	@Override
	public boolean isSubtitlesSupported() {
		synchronized (engineLock) {
			if (super.isSubtitlesSupported()) return true;
			if (player == null) return false;
			MediaPlayer.TrackDescription[] tracks = player.getSpuTracks();
			return tracks != null && tracks.length > 0;
		}
	}

	@NonNull
	@Override
	public FutureSupplier<List<SubtitleStreamInfo>> getSubtitleStreamInfo() {
		synchronized (engineLock) {
			if (source == Source.NULL || player == null) return completedEmptyList();
		}

		return super.getSubtitleStreamInfo().map(subFiles -> {
			final MediaPlayer mp;
			synchronized (engineLock) {
				if (source == Source.NULL || player == null) return subFiles;
				mp = player;
			}
			MediaPlayer.TrackDescription[] tracks = mp.getSpuTracks();
			if (tracks == null || tracks.length == 0) return subFiles;

			IMedia m = mp.getMedia();
			if (m == null) return subFiles;

			try {
				List<SubtitleStreamInfo> streams = new ArrayList<>(subFiles.size() + tracks.length);
				streams.addAll(subFiles);
				for (MediaPlayer.TrackDescription td : tracks) {
					if (td.id == -1) continue;
					IMedia.Track track = m.getTrack(td.id);
					if (track instanceof IMedia.SubtitleTrack subTrack) {
						streams.add(new SubtitleStreamInfo(td.id, subTrack.language, td.name));
					}
				}
				return streams;
			} finally {
				m.release();
			}
		});
	}

	@Nullable
	@Override
	public SubtitleStreamInfo getCurrentSubtitleStreamInfo() {
		SubtitleStreamInfo currentSuper = super.getCurrentSubtitleStreamInfo();
		if (currentSuper != null) return currentSuper;

		final MediaPlayer mp;
		synchronized (engineLock) {
			mp = player;
		}
		if (mp == null) return null;

		IMedia m = mp.getMedia();
		if (m == null) return null;

		try {
			int id = mp.getSpuTrack();
			if (id == -1) return null;
			MediaPlayer.TrackDescription[] tracks = mp.getSpuTracks();
			if (tracks == null || tracks.length == 0) return null;

			for (MediaPlayer.TrackDescription td : tracks) {
				if (td.id != id) continue;
				IMedia.Track track = m.getTrack(id);
				if (track instanceof IMedia.SubtitleTrack subTrack) {
					return new SubtitleStreamInfo(id, subTrack.language, td.name);
				}
			}
			return null;
		} finally {
			m.release();
		}
	}

	@Override
	public void setCurrentSubtitleStream(@Nullable SubtitleStreamInfo info) {
		synchronized (engineLock) {
			if (info == null) {
				if (player != null) player.setSpuTrack(-1);
				super.setCurrentSubtitleStream(null);
			} else if (info.getFiles().isEmpty()) {
				if (player != null) player.setSpuTrack((int) info.getId());
				super.setCurrentSubtitleStream(null);
			} else {
				if (player != null) player.setSpuTrack(-1);
				super.setCurrentSubtitleStream(info);
			}
		}
	}

	@Override
	public void setSubtitleDelay(int milliseconds) {
		super.setSubtitleDelay(milliseconds);
		synchronized (engineLock) {
			if (player != null) {
				player.setSpuDelay(milliseconds * 1000L);
			}
		}
	}

	@Override
	public void close() {
		final MediaPlayer retiredPlayer;
		final Source retiredSource;
		synchronized (engineLock) {
			closed = true;
			cancelWatchdogsLocked();
			closeActiveProxySessionLocked();
			stopped(false);
			pendingPosition = -1;
			this.videoView = null;
			retiredPlayer = this.player;
			this.player = null;
			retiredSource = this.source;
			this.source = Source.NULL;
			super.close();
		}
		MAIN_HANDLER.post(() -> CarSmartRenderEngine.get().setVideoPlaybackActive(false, "vlc_video"));
		retireAsync(retiredPlayer, retiredSource);
		Optional.ofNullable(effects).ifPresent(AudioEffects::release);
	}

	@Override
	public void onEvent(@NonNull MediaPlayer.Event event) {
		final MediaPlayer mp;
		synchronized (engineLock) {
			mp = this.player;
			if (closed || mp == null || this.source == Source.NULL) {
				return;
			}
		}

		switch (event.type) {
			case MediaPlayer.Event.Buffering -> {
				float percent = event.getBuffering();
				if (percent >= 100F) {
					synchronized (engineLock) {
						inRebufferPause = false;
					}
					Optional.ofNullable(listener).ifPresent(l -> l.onEngineBufferingCompleted(this));
				} else {
					boolean shouldEscalateJitter = false;
					synchronized (engineLock) {
						if (renderedCurrentSource && !inRebufferPause && source != Source.NULL) {
							long now = SystemClock.elapsedRealtime();
							if (firstPlayingUptimeMs > 0L && (now - firstPlayingUptimeMs) >= REBUFFER_GRACE_AFTER_START_MS) {
								inRebufferPause = true;
								if (rebufferWindowStartMs == 0L || (now - rebufferWindowStartMs) > REBUFFER_WINDOW_MS) {
									rebufferWindowStartMs = now;
									rebufferCountInWindow = 1;
								} else {
									rebufferCountInWindow++;
								}
								PlayableItem cur = source.getItem();
								if (cur != null && cur.isStream()
										&& rebufferCountInWindow >= REBUFFER_ESCALATION_THRESHOLD) {
									rebufferCountInWindow = 0;
									shouldEscalateJitter = true;
								}
							}
						}
					}
					if (shouldEscalateJitter) {
						final PlayableItem boostItem;
						final PlaybackBrain.Strategy boostStrat;
						final long boostGen;
						boolean doBufferBoost = false;
						synchronized (engineLock) {
							boostItem = source.getItem();
							boostStrat = activeStrategy;
							boostGen = prepareGeneration;
							if (!deepBufferBoost && boostItem != null) {
								deepBufferBoost = true;
								doBufferBoost = true;
							}
						}
						if (doBufferBoost && boostItem != null) {
							Log.i("[PHOENIX_VLC] Boosting jitter cache (6.5s) on ", boostStrat,
									" after repeated mid-stream pauses for ", boostItem.getLocation());
							IptvStreamProfile.ParsedRequest p = IptvStreamProfile.parse(boostItem.getLocation());
							MAIN_HANDLER.post(() -> {
								synchronized (engineLock) {
									if (closed || boostGen != prepareGeneration) return;
								}
								launchVlcStrategy(boostItem, p, boostStrat);
							});
							break;
						}
						MAIN_HANDLER.post(() -> escalateVlcStrategy(
								PlaybackBrain.FailureCause.BUFFER_STALL_JITTER,
								"Repeated mid-stream pauses in VLC"));
						break;
					}
					Optional.ofNullable(listener).ifPresent(l -> l.onEngineBuffering(this, (int) percent));
				}
			}
			case MediaPlayer.Event.Playing -> {
				synchronized (engineLock) {
					if (closed || this.player == null) return;
					inRebufferPause = false;
					// Configure audio/subtitle tracks ONCE per item so mid-stream HLS segment
					// resumes do not call setAudioTrack/setSpuTrack and flush VLC's ES pipeline.
					if (!initialTracksConfigured) {
						initialTracksConfigured = true;
						if (this.source instanceof VideoSource vs) {
							PlayableItemPrefs prefs = vs.getItem().getPrefs();
							MediaEngine.selectMediaStream(
									prefs::getAudioIdPref,
									prefs::getAudioLangPref,
									prefs::getAudioKeyPref,
									() -> completed(getAudioStreamInfo()),
									this::setCurrentAudioStream
							);

							if (BuildConfig.AUTO && (videoView != null)) {
								MainActivityDelegate.getActivityDelegate(videoView.getContext()).onSuccess(a -> {
									synchronized (engineLock) {
										if (this.player != null) {
											int delay = prefs.getAudioDelayPref(a.isCarActivity());
											if (delay != 0) this.player.setAudioDelay(delay * 1000L);
										}
									}
								});
							} else {
								int delay = prefs.getAudioDelayPref(false);
								if (delay != 0) this.player.setAudioDelay(delay * 1000L);
							}
						} else {
							this.player.setAudioDelay(0);
						}

						if (!isPaused()) {
							this.player.setSpuTrack(-1);
						}
					}

					if (pendingPosition != -1) {
						this.player.setTime(pendingPosition);
						pendingPosition = -1;
					}
					if (firstPlayingUptimeMs == 0L) {
						firstPlayingUptimeMs = SystemClock.elapsedRealtime();
					}
					renderedCurrentSource = true;
					scheduleStabilityRewardLocked();
					started();
				}
				final boolean isVlcVideo = (this.source instanceof VideoSource);
				MAIN_HANDLER.post(() -> CarSmartRenderEngine.get().setVideoPlaybackActive(isVlcVideo, "vlc_video"));
				Optional.ofNullable(listener).ifPresent(l -> l.onEngineStarted(this));
			}
			case MediaPlayer.Event.EndReached -> {
				final PlayableItem endedItem;
				final boolean isStreamUrl;
				final boolean wasPlaying;
				final long gen;
				final PlaybackBrain.Strategy curStrat;
				boolean doSeamlessReconnect = false;
				int reconnectAttempt = 0;
				float pos = mp.getTime();
				long rawDur = mp.getLength();

				synchronized (engineLock) {
					if (closed || this.player == null) return;
					endedItem = getSource();
					wasPlaying = renderedCurrentSource;
					gen = prepareGeneration;
					curStrat = activeStrategy;
					boolean streamFlag = false;
					if (endedItem != null) {
						if (endedItem.isStream()) {
							streamFlag = true;
						} else {
							String scheme = endedItem.getLocation().getScheme();
							if (scheme != null && scheme.startsWith("http")) streamFlag = true;
						}
					}
					isStreamUrl = streamFlag;

					// CRITICAL LIVE-TV FIX: A live IPTV/radio stream (rawDur <= 0) NEVER naturally
					// finishes like an MP3 file! Auto-reconnect on EndReached ONLY when the stream
					// genuinely played real media (pos > 3s OR video rendered for > 4s) AND the
					// proxy did not confirm upstream is dead (prevents 5x reconnect loops on 403 at pos=0ms).
					long nowMono = SystemClock.elapsedRealtime();
					boolean proxyDead = (activeProxySession != null && activeProxySession.isUpstreamDead());
					boolean playedRealMedia = (endedItem != null) && ((pos > 3000F)
							|| (voutReady && firstPlayingUptimeMs > 0L && (nowMono - firstPlayingUptimeMs) > 4000L)
							|| (!endedItem.isVideo() && wasPlaying && firstPlayingUptimeMs > 0L && (nowMono - firstPlayingUptimeMs) > 4000L));
					if (isStreamUrl && rawDur <= 0 && wasPlaying && playedRealMedia && !proxyDead) {
						if (liveReconnectWindowStartMs == 0L
								|| (nowMono - liveReconnectWindowStartMs) > LIVE_RECONNECT_WINDOW_MS) {
							liveReconnectWindowStartMs = nowMono;
							liveReconnectCountInWindow = 1;
						} else {
							liveReconnectCountInWindow++;
						}
						reconnectAttempt = liveReconnectCountInWindow;
						if (liveReconnectCountInWindow <= MAX_LIVE_RECONNECTS_IN_WINDOW) {
							doSeamlessReconnect = true;
							if (liveReconnectCountInWindow >= 2) {
								deepBufferBoost = true;
							}
						}
					}

					if (!doSeamlessReconnect) {
						stopped(false);
						MAIN_HANDLER.post(() -> CarSmartRenderEngine.get().setVideoPlaybackActive(false, "vlc_video"));
						if (effects != null) {
							effects.resetToGlobalSettings(vlc.getAppContext());
						}
					}
				}

				if (doSeamlessReconnect && endedItem != null) {
					Log.w("[PHOENIX_VLC] Live stream dropped mid-session (pos=", (long) pos,
							"ms); seamless reconnect #", reconnectAttempt, " on ", curStrat,
							" for ", endedItem.getLocation());
					IptvStreamProfile.ParsedRequest p = IptvStreamProfile.parse(endedItem.getLocation());
					MAIN_HANDLER.postDelayed(() -> {
						synchronized (engineLock) {
							if (closed || gen != prepareGeneration) return;
						}
						launchVlcStrategy(endedItem, p, curStrat);
					}, 350L);
					break;
				}

				if (isStreamUrl) {
					float dur = rawDur * 0.9F;
					if ((dur > 0 && pos < dur) || rawDur <= 0) {
						Log.d("Stream ended prematurely: pos=", pos, ", dur=", rawDur);
						escalateVlcStrategy(PlaybackBrain.FailureCause.NETWORK_OR_WAF, "Failed to read stream");
						break;
					}
				}
				Optional.ofNullable(listener).ifPresent(l -> l.onEngineEnded(this));
			}
			case MediaPlayer.Event.Paused, MediaPlayer.Event.Stopped -> {
				MAIN_HANDLER.post(() -> CarSmartRenderEngine.get().setVideoPlaybackActive(false, "vlc_video"));
			}
			case MediaPlayer.Event.EncounteredError -> {
				MAIN_HANDLER.post(() -> CarSmartRenderEngine.get().setVideoPlaybackActive(false, "vlc_video"));
				escalateVlcStrategy(PlaybackBrain.FailureCause.VIDEO_DECODE_OR_BLACK,
						"VLC Engine Intercepted Critical Playback Exception");
			}
		}
	}

	private void escalateVlcStrategy(@NonNull PlaybackBrain.FailureCause cause, @NonNull String reason) {
		final PlayableItem item;
		final long gen;
		final PlaybackBrain.Strategy nextStrategy;
		final String finalErrorMsg;
		MediaPlayer retiredWedgedPlayer = null;
		synchronized (engineLock) {
			if (closed || source == Source.NULL) return;
			item = source.getItem();
			if (item == null) return;
			gen = prepareGeneration;
			Uri origUri = (activeOriginalUri != null) ? activeOriginalUri : item.getLocation();

			if (usingLearnedMirror) {
				usingLearnedMirror = false;
				IptvStreamProfile.invalidateLearnedMirror(origUri.toString());
			}

			// If LocalStreamHealerProxy already verified origin + all mirrors are offline, abort fast
			LocalStreamHealerProxy.ProxySession ps = this.activeProxySession;
			if (ps != null && ps.isUpstreamDead()) {
				PlaybackBrain.recordFailureAndSelectNext(
						origUri, activeStrategy, PlaybackBrain.FailureCause.UPSTREAM_DEAD, attemptedStrategies);
				nextStrategy = null;
				finalErrorMsg = (ps.getLastError() != null) ? ps.getLastError() : reason;
			} else {
				nextStrategy = PlaybackBrain.recordFailureAndSelectNext(
						origUri, activeStrategy, cause, attemptedStrategies);
				finalErrorMsg = reason;
				if (nextStrategy == null) {
					// All VLC rungs exhausted on a non-dead stream -> reset host memory to neutral
					// so this channel is never permanently trapped in VLC on future launches.
					PlaybackBrain.resetKeyToNeutral(origUri);
				} else if (cause == PlaybackBrain.FailureCause.VIDEO_DECODE_OR_BLACK && this.player != null) {
					// Retire potentially wedged native MediaCodec/VLC decoder cleanly before relaunching
					retiredWedgedPlayer = this.player;
					this.player = null;
				}
			}
		}
		if (retiredWedgedPlayer != null) {
			retireAsync(retiredWedgedPlayer, null);
		}

		if (nextStrategy != null) {
			IptvStreamProfile.ParsedRequest parsed = IptvStreamProfile.parse(item.getLocation());
			MAIN_HANDLER.post(() -> {
				synchronized (engineLock) {
					if (closed || gen != prepareGeneration) return;
				}
				launchVlcStrategy(item, parsed, nextStrategy);
			});
			return;
		}

		Optional.ofNullable(listener).ifPresent(l -> l.onEngineError(
				this, new MediaEngineException(finalErrorMsg)));
	}

	@Override
	public void onNewVideoLayout(IVLCVout vlcVout, int width, int height, int visibleWidth, int visibleHeight, int sarNum, int sarDen) {
		synchronized (engineLock) {
			if (width > 0 && height > 0) {
				voutReady = true;
				if (stallWatchdog != null) {
					MAIN_HANDLER.removeCallbacks(stallWatchdog);
					stallWatchdog = null;
				}
			}
			if (player == null || videoView == null || !(source instanceof VideoSource src)) return;
			src.videoWidth = width;
			src.videoHeight = height;
			src.visibleVideoWidth = visibleWidth;
			src.visibleVideoHeight = visibleHeight;
			src.videoSarNum = sarNum;
			src.videoSarDen = sarDen;
			setSurfaceSize(videoView, src);
		}
	}

	@Override
	public boolean setSurfaceSize(VideoView view) {
		synchronized (engineLock) {
			if (player != null && source instanceof VideoSource src) {
				setSurfaceSize(view, src);
				return true;
			}
			return false;
		}
	}

	private void setSurfaceSize(VideoView view, VideoSource src) {
		if (player == null) return;
		int sw = view.getWidth();
		int sh = view.getHeight();
		if (sw == 0 || sh == 0) return;

		int scaleType = src.getItem().getPrefs().getVideoScalePref();
		player.getVLCVout().setWindowSize(sw, sh);

		if (src.videoWidth == 0 || src.videoHeight == 0) {
			setPlayerLayout(sw, sh, scaleType);
			setSurfaceLayout(view, MATCH_PARENT, MATCH_PARENT);
			return;
		}

		ViewGroup.LayoutParams lp = view.getVideoSurface().getLayoutParams();
		if (lp.width == MATCH_PARENT && lp.height == MATCH_PARENT) {
			player.setScale(0);
			player.setAspectRatio(null);
		}

		double dw = sw;
		double dh = sh;
		double ar;
		double vw;

		if (src.videoSarDen == src.videoSarNum) {
			vw = src.visibleVideoWidth;
			ar = (double) src.visibleVideoWidth / (double) src.visibleVideoHeight;
		} else {
			vw = src.visibleVideoWidth * ((double) src.videoSarNum / (double) src.videoSarDen);
			ar = vw / src.visibleVideoHeight;
		}

		double dar = dw / dh;
		switch (scaleType) {
			case SCALE_BEST:
			default:
				if (dar < ar) dh = dw / ar;
				else dw = dh * ar;
				break;
			case SCALE_FILL:
				if (dar >= ar) dh = dw / ar;
				else dw = dh * ar;
				break;
			case SCALE_ORIGINAL:
				dh = src.visibleVideoHeight;
				dw = vw;
				break;
			case SCALE_4_3:
				ar = 4.0 / 3.0;
				if (dar < ar) dh = dw / ar;
				else dw = dh * ar;
				break;
			case SCALE_16_9:
				ar = 16.0 / 9.0;
				if (dar < ar) dh = dw / ar;
				else dw = dh * ar;
				break;
		}

		int targetSw = (int) Math.ceil(dw * src.videoWidth / src.visibleVideoWidth);
		int targetSh = (int) Math.ceil(dh * src.videoHeight / src.visibleVideoHeight);
		setSurfaceLayout(view, targetSw, targetSh);
	}

	private void setPlayerLayout(int surfaceW, int surfaceH, int scaleType) {
		if (player == null) return;
		switch (scaleType) {
			case SCALE_BEST:
			default:
				player.setScale(0);
				player.setAspectRatio(null);
				break;
			case SCALE_FILL:
				player.setScale(0);
				player.setAspectRatio(null);
				break;
			case SCALE_ORIGINAL:
				player.setScale(1);
				player.setAspectRatio(null);
				break;
		}
	}

	private void setSurfaceLayout(VideoView view, int width, int height) {
		SurfaceView surface = view.getVideoSurface();
		ViewGroup.LayoutParams lp = surface.getLayoutParams();
		if (lp.width != width || lp.height != height) {
			lp.width = width;
			lp.height = height;
			surface.setLayoutParams(lp);
		}
		SurfaceView subtitles = view.getSubtitleSurface();
		if (subtitles != null) {
			ViewGroup.LayoutParams slp = subtitles.getLayoutParams();
			if (slp.width != width || slp.height != height) {
				slp.width = width;
				slp.height = height;
				subtitles.setLayoutParams(slp);
			}
		}
	}

	private static class Source implements Closeable {
		static final Source NULL = new Source(null, null);
		private final PlayableItem item;
		final ParcelFileDescriptor fd;
		private final AtomicBoolean closed = new AtomicBoolean(false);

		Source(PlayableItem item, ParcelFileDescriptor fd) {
			this.item = item;
			this.fd = fd;
		}

		PlayableItem getItem() { return item; }
		long getDuration() { return 0; }
		boolean isSeekable() { return false; }
		void setDuration(long duration) {}
		int getVideoWidth() { return 0; }
		int getVideoHeight() { return 0; }

		@Override
		@CallSuper
		public void close() {
			if (this == NULL) return;
			if (closed.compareAndSet(false, true) && fd != null) {
				IoUtils.close(fd);
			}
		}
	}

	private static class PendingSource extends Source {
		private final Media media;
		private final AtomicBoolean mediaReleased = new AtomicBoolean(false);

		PendingSource(PlayableItem item, Media media, ParcelFileDescriptor fd) {
			super(item, fd);
			this.media = media;
		}

		Media getMedia() { return media; }

		PreparedSource prepare() {
			PlayableItem pi = getItem();
			boolean seekable = pi.isSeekable();
			long dur = media.getDuration();
			if (dur == -1) {
				Long itemDur = getItem().getDuration().peek();
				if (itemDur != null) dur = itemDur;
			}
			return (pi.isVideo()) ? new VideoSource(pi, fd, dur, seekable) : new PreparedSource(pi, fd, dur, seekable);
		}

		@Override
		public void close() {
			super.close();
			release();
		}

		void release() {
			if (media != null && mediaReleased.compareAndSet(false, true)) {
				media.setEventListener(null);
				media.release();
			}
		}
	}

	private static class PreparedSource extends Source {
		private long duration;
		private final boolean seekable;

		PreparedSource(PlayableItem item, ParcelFileDescriptor fd, long duration, boolean seekable) {
			super(item, fd);
			this.duration = duration;
			this.seekable = seekable;
		}

		@Override long getDuration() { return duration; }
		@Override public boolean isSeekable() { return seekable; }
		@Override void setDuration(long duration) { this.duration = duration; }
	}

	private static final class VideoSource extends PreparedSource {
		int videoWidth;
		int videoHeight;
		int visibleVideoWidth;
		int visibleVideoHeight;
		int videoSarNum;
		int videoSarDen;

		VideoSource(PlayableItem item, ParcelFileDescriptor fd, long duration, boolean seekable) {
			super(item, fd, duration, seekable);
		}

		@Override int getVideoWidth() { return videoWidth; }
		@Override int getVideoHeight() { return videoHeight; }
	}
}
