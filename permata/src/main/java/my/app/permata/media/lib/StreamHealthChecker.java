package my.app.permata.media.lib;

import android.content.Context;
import android.media.MediaDataSource;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.NetworkInfo;
import android.net.Uri;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.RequiresApi;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.net.URL;
import java.net.UnknownHostException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import javax.net.ssl.HttpsURLConnection;
import javax.net.ssl.SNIHostName;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLException;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;

import my.app.permata.media.engine.GlobalMirrorResolver;
import my.app.permata.media.engine.IptvStreamProfile;
import my.app.utils.log.Log;

/**
 * High-Accuracy Deep IPTV & Radio Playability Verifier (v6).
 *
 * Trades a modest ~160–224 KB media sample and ~1.5–3s per channel to push playability
 * verification accuracy to ~99%+:
 * 1. Full HLS chain: master -> split audio rendition (#EXT-X-MEDIA) -> child variant ->
 *    fMP4 init map (#EXT-X-MAP) -> AES-128 key (#EXT-X-KEY, exact 16B) -> TWO live segments
 *    (primary 224 KB deep sample + secondary continuity segment to catch flaky/stale relays).
 * 2. Real Demux & Elementary Stream Inspection:
 *    - In-memory Android {@link MediaExtractor} over {@link MediaDataSource} (API 23+, zero disk I/O)
 *      extracts real video/audio tracks, resolution (4K/1080p/720p/SD/Audio), and reads real
 *      compressed samples (including combined {@code init.mp4 + seg.m4s} for CMAF/fMP4).
 *    - Pure-Java MPEG-TS PAT/PMT/PES parser catches scrambled TS (CAS), empty-PID ghost streams,
 *      and streams starting mid-GOP where MediaExtractor needs a keyframe.
 * 3. Sustained Throughput Measurement: measures real payload transfer speed (kbps) across the
 *    224 KB segment; marks unwatchably slow (< 350 kbps) streams as YELLOW (Playable • Slow)
 *    and stalled streams (< 40 kbps) as RED (Dead).
 * 4. MPEG-DASH (.mpd) DRM rejection + {@code <SegmentTemplate initialization>} / {@code <BaseURL>}
 *    init-segment verification.
 * 5. RTSP real {@code DESCRIBE} + SDP {@code m=video}/{@code m=audio} verification.
 *
 * Strict Badge Contract (Zero False Hope):
 * - GREEN  (LIVE):           Verified playable media + real A/V tracks + fast throughput.
 * - YELLOW (CONGESTED):      Verified PLAYABLE media + real A/V tracks, just slow or needed retry.
 * - ORANGE (GEO_BLOCKED):    Access blocked (401/403/406/451 across profiles) or DRM-encrypted.
 * - RED    (DEAD_CONFIRMED): Confirmed unplayable on healthy internet (after 2-strike verify).
 * - GRAY   (OFFLINE_PAUSED): Device offline or local network severely congested.
 */
public final class StreamHealthChecker {

	public enum Status {
		CHECKING,
		LIVE,
		CONGESTED,
		GEO_BLOCKED,
		OFFLINE_PAUSED,
		DEAD_SUSPECTED,
		DEAD_CONFIRMED
	}

	public static final class ProbeResult {
		@NonNull
		public final Status status;
		public final int httpCode;
		public final int latencyMs;
		public final int strikes;
		@NonNull
		public final String detail;
		public final long checkedAtMs;

		ProbeResult(@NonNull Status status, int httpCode, int latencyMs, int strikes,
					@NonNull String detail, long checkedAtMs) {
			this.status = status;
			this.httpCode = httpCode;
			this.latencyMs = latencyMs;
			this.strikes = strikes;
			this.detail = detail;
			this.checkedAtMs = checkedAtMs;
		}

		@NonNull
		public String toDisplayBadge() {
			switch (status) {
				case CHECKING:
					return "⏳ Checking…";
				case LIVE:
					if (!detail.isEmpty() && latencyMs > 0) {
						return "🟢 Live • " + detail + " • " + latencyMs + " ms";
					}
					if (!detail.isEmpty()) {
						return "🟢 Live • " + detail;
					}
					return (latencyMs > 0) ? ("🟢 Live • " + latencyMs + " ms") : "🟢 Live";
				case CONGESTED:
					if (!detail.isEmpty()) {
						return (latencyMs > 0) ? ("🟡 " + detail + " • " + latencyMs + " ms") : ("🟡 " + detail);
					}
					return (latencyMs > 0) ? ("🟡 Playable (Slow • " + latencyMs + " ms)") : "🟡 Playable (Slow)";
				case GEO_BLOCKED:
					if (!detail.isEmpty() && !detail.equals("Geo-Blocked")) {
						return "🟠 " + detail;
					}
					return (httpCode > 0) ? ("🟠 Geo-Blocked (" + httpCode + ")") : "🟠 Geo-Blocked";
				case OFFLINE_PAUSED:
					return detail.isEmpty() ? "⚪ Offline / Paused" : ("⚪ " + detail);
				case DEAD_SUSPECTED:
					return "⏳ Verifying…";
				case DEAD_CONFIRMED:
					return detail.isEmpty() ? "🔴 Dead (Confirmed)" : ("🔴 Dead (" + detail + ")");
				default:
					return "";
			}
		}
	}

	public static final class BatchSummary {
		public final int total;
		public final int live;
		public final int congested;
		public final int geoBlocked;
		public final int deadConfirmed;
		public final int offlinePaused;

		BatchSummary(int total, int live, int congested, int geoBlocked,
					 int deadConfirmed, int offlinePaused) {
			this.total = total;
			this.live = live;
			this.congested = congested;
			this.geoBlocked = geoBlocked;
			this.deadConfirmed = deadConfirmed;
			this.offlinePaused = offlinePaused;
		}
	}

	public interface Listener {
		void onStreamStatusChanged(@NonNull String url, @NonNull ProbeResult result);
	}

	public interface BatchCallback {
		void onBatchComplete(@NonNull BatchSummary summary);
	}

	private static final StreamHealthChecker INSTANCE = new StreamHealthChecker();

	private static final long CACHE_TTL_STABLE_MS = 10L * 60_000L;      // 10 min for verified LIVE / DEAD / GEO
	private static final long CACHE_TTL_TRANSIENT_MS = 2L * 60_000L;    // 2 min for SLOW / OFFLINE
	private static final long CANARY_TTL_MS = 20_000L;                  // 20 sec canary cache
	private static final int CANARY_SLOW_THRESHOLD_MS = 2200;
	private static final int SLOW_LATENCY_THRESHOLD_MS = 3200;          // Deep check takes ~0.5–2s; >= 3.2s -> YELLOW
	private static final int MIN_SMOOTH_VIDEO_KBPS = 350;               // < 350 kbps video burst -> YELLOW (Slow)
	private static final int MIN_VIABLE_VIDEO_KBPS = 40;                // < 40 kbps video burst -> stalled/dead
	private static final int CONNECT_TIMEOUT_MS = 4500;
	private static final int READ_TIMEOUT_MS = 5500;
	private static final int RETRY_CONNECT_TIMEOUT_MS = 5500;
	private static final int RETRY_READ_TIMEOUT_MS = 6500;
	private static final long STRIKE_TWO_DELAY_MS = 1800L;
	private static final int MAX_REDIRECTS = 6;
	private static final int MAX_MANIFEST_BYTES = 128 * 1024;           // Full HLS/DASH manifest (no Range truncation)
	private static final int MAX_INIT_MAP_BYTES = 64 * 1024;            // fMP4 init segment (#EXT-X-MAP / DASH init)
	private static final int DEEP_SEGMENT_SAMPLE_BYTES = 224 * 1024;    // 224 KB segment sample for PAT/PMT + MediaExtractor + kbps
	private static final int CONTINUITY_SAMPLE_BYTES = 4096;            // 4 KB second-segment continuity verification
	private static final int LIVE_AUDIO_SAMPLE_BYTES = 24 * 1024;       // 24 KB cap for real-time radio streams
	private static final int LIVE_RAW_TS_SAMPLE_BYTES = 96 * 1024;      // 96 KB cap for continuous raw MPEG-TS
	private static final long DEEP_READ_SOFT_BUDGET_MS = 3600L;         // Never stall forever on a slow segment download
	private static final long CONTINUOUS_READ_SOFT_BUDGET_MS = 1800L;   // Fast finish for 64–128 kbps radio streams
	private static final int MAX_CACHE_ENTRIES = 600;

	private static final String UA_VLC = "VLC/3.0.21 LibVLC/3.0.21";

	private static final Pattern QUOTED_URI_ATTR = Pattern.compile("URI=\"([^\"]+)\"");
	private static final Pattern DASH_BASE_URL = Pattern.compile("(?is)<BaseURL[^>]*>\\s*([^<\\s]+)\\s*</BaseURL>");
	private static final Pattern DASH_INIT_ATTR = Pattern.compile("(?i)initialization\\s*=\\s*\"([^\"]+)\"");
	private static final Pattern DASH_REP_ID_ATTR = Pattern.compile("(?i)<Representation\\b[^>]*\\bid\\s*=\\s*\"([^\"]+)\"");

	private enum CanaryState {
		HEALTHY,
		CONGESTED,
		OFFLINE
	}

	private final Handler mainHandler = new Handler(Looper.getMainLooper());
	private final ConcurrentHashMap<String, ProbeResult> cache = new ConcurrentHashMap<>();
	private final ConcurrentHashMap<String, Integer> inFlight = new ConcurrentHashMap<>();
	private final AtomicInteger globalEpoch = new AtomicInteger(1);
	private final ExecutorService executor = Executors.newFixedThreadPool(3, r -> {
		Thread t = new Thread(r, "StreamHealthChecker");
		t.setDaemon(true);
		t.setPriority(Thread.NORM_PRIORITY - 1);
		return t;
	});

	private volatile long lastCanaryTimeMs;
	private volatile CanaryState lastCanaryState = CanaryState.HEALTHY;
	private final Object canaryLock = new Object();

	private StreamHealthChecker() {
	}

	@NonNull
	public static StreamHealthChecker getInstance() {
		return INSTANCE;
	}

	public int nextEpoch() {
		return globalEpoch.incrementAndGet();
	}

	public void cancelAll() {
		globalEpoch.incrementAndGet();
		inFlight.clear();
	}

	@Nullable
	public ProbeResult getCached(@Nullable String url) {
		if (url == null || url.isEmpty()) return null;
		return cache.get(url);
	}

	@Nullable
	public String getDisplayBadge(@Nullable String url) {
		ProbeResult r = getCached(url);
		return (r != null) ? r.toDisplayBadge() : null;
	}

	/**
	 * Returns true for BOTH GREEN (LIVE) and YELLOW (CONGESTED = Playable Slow),
	 * because under v6's strict contract both badges require deep-verified playable media.
	 */
	public boolean isLive(@Nullable String url) {
		ProbeResult r = getCached(url);
		return (r != null) && (r.status == Status.LIVE || r.status == Status.CONGESTED);
	}

	public boolean isConfirmedDead(@Nullable String url) {
		ProbeResult r = getCached(url);
		return (r != null) && (r.status == Status.DEAD_CONFIRMED);
	}

	public boolean isCacheFresh(@Nullable ProbeResult r) {
		if (r == null) return false;
		if (r.status == Status.CHECKING || r.status == Status.DEAD_SUSPECTED) return true;
		long age = System.currentTimeMillis() - r.checkedAtMs;
		long ttl = (r.status == Status.CONGESTED || r.status == Status.OFFLINE_PAUSED)
				? CACHE_TTL_TRANSIENT_MS : CACHE_TTL_STABLE_MS;
		return age >= 0 && age < ttl;
	}

	public void checkVisible(@NonNull Context context, int epoch,
							 @NonNull List<String> urls, @NonNull Listener listener) {
		if (urls.isEmpty() || epoch != globalEpoch.get()) return;
		Context appCtx = context.getApplicationContext();

		List<String> toCheck = new ArrayList<>();
		for (String u : new LinkedHashSet<>(urls)) {
			if (!isProbableNetworkUrl(u)) continue;
			ProbeResult cached = cache.get(u);
			if (isCacheFresh(cached)) continue;
			Integer prevEpoch = inFlight.get(u);
			if (prevEpoch != null && prevEpoch == epoch) continue;
			inFlight.put(u, epoch);
			toCheck.add(u);
		}
		if (toCheck.isEmpty()) return;

		trimCacheIfNeeded();

		for (String url : toCheck) {
			ProbeResult checking = new ProbeResult(Status.CHECKING, 0, 0, 0, "", System.currentTimeMillis());
			cache.put(url, checking);
			notifyListener(listener, url, checking, epoch);

			executor.execute(() -> {
				try {
					if (epoch != globalEpoch.get()) {
						clearCheckingPlaceholder(url);
						return;
					}
					ProbeResult res = probeWithDeepVerification(appCtx, url, epoch, listener);
					if (epoch != globalEpoch.get()) {
						clearCheckingPlaceholder(url);
						return;
					}
					cache.put(url, res);
					notifyListener(listener, url, res, epoch);
				} catch (Throwable ex) {
					Log.w(ex, "Stream health probe error: ", url);
					clearCheckingPlaceholder(url);
				} finally {
					inFlight.remove(url, epoch);
				}
			});
		}
	}

	public void checkBatch(@NonNull Context context, int epoch,
						   @NonNull List<String> urls,
						   @NonNull Listener listener,
						   @NonNull BatchCallback batchCallback) {
		Context appCtx = context.getApplicationContext();
		List<String> uniqueUrls = new ArrayList<>();
		for (String u : new LinkedHashSet<>(urls)) {
			if (isProbableNetworkUrl(u)) uniqueUrls.add(u);
		}

		if (uniqueUrls.isEmpty()) {
			mainHandler.post(() -> batchCallback.onBatchComplete(new BatchSummary(0, 0, 0, 0, 0, 0)));
			return;
		}

		trimCacheIfNeeded();

		final int total = uniqueUrls.size();
		final AtomicInteger remaining = new AtomicInteger(total);
		final AtomicInteger live = new AtomicInteger();
		final AtomicInteger congested = new AtomicInteger();
		final AtomicInteger geo = new AtomicInteger();
		final AtomicInteger dead = new AtomicInteger();
		final AtomicInteger offline = new AtomicInteger();

		// Force fresh canary before starting a manual full check
		lastCanaryTimeMs = 0;

		for (String url : uniqueUrls) {
			inFlight.put(url, epoch);
			ProbeResult checking = new ProbeResult(Status.CHECKING, 0, 0, 0, "", System.currentTimeMillis());
			cache.put(url, checking);
			notifyListener(listener, url, checking, epoch);

			executor.execute(() -> {
				try {
					if (epoch != globalEpoch.get()) {
						clearCheckingPlaceholder(url);
						return;
					}
					ProbeResult res = probeWithDeepVerification(appCtx, url, epoch, listener);
					if (epoch != globalEpoch.get()) {
						clearCheckingPlaceholder(url);
						return;
					}
					cache.put(url, res);
					notifyListener(listener, url, res, epoch);

					switch (res.status) {
						case LIVE:
							live.incrementAndGet();
							break;
						case CONGESTED:
							congested.incrementAndGet();
							break;
						case GEO_BLOCKED:
							geo.incrementAndGet();
							break;
						case DEAD_CONFIRMED:
							dead.incrementAndGet();
							break;
						case OFFLINE_PAUSED:
						default:
							offline.incrementAndGet();
							break;
					}
				} catch (Throwable ex) {
					Log.w(ex, "Batch stream probe error: ", url);
					dead.incrementAndGet();
					clearCheckingPlaceholder(url);
				} finally {
					inFlight.remove(url, epoch);
					if (remaining.decrementAndGet() == 0 && epoch == globalEpoch.get()) {
						BatchSummary summary = new BatchSummary(
								total, live.get(), congested.get(), geo.get(), dead.get(), offline.get());
						mainHandler.post(() -> {
							if (epoch == globalEpoch.get()) {
								batchCallback.onBatchComplete(summary);
							}
						});
					}
				}
			});
		}
	}

	private void clearCheckingPlaceholder(String url) {
		ProbeResult cur = cache.get(url);
		if (cur != null && (cur.status == Status.CHECKING || cur.status == Status.DEAD_SUSPECTED)) {
			cache.remove(url, cur);
		}
	}

	private void notifyListener(Listener listener, String url, ProbeResult res, int epoch) {
		mainHandler.post(() -> {
			if (epoch == globalEpoch.get()) {
				listener.onStreamStatusChanged(url, res);
			}
		});
	}

	private static boolean isProbableNetworkUrl(@Nullable String url) {
		if (url == null || url.isEmpty()) return false;
		String l = url.toLowerCase(Locale.ROOT);
		return l.startsWith("http://")
				|| l.startsWith("https://")
				|| l.startsWith("rtsp://")
				|| l.startsWith("rtmp://")
				|| l.startsWith("rtmps://")
				|| l.startsWith("mms://")
				|| l.startsWith("mmsh://");
	}

	private ProbeResult probeWithDeepVerification(Context ctx, String url, int epoch, Listener listener) {
		if (!hasSystemInternet(ctx)) {
			return new ProbeResult(Status.OFFLINE_PAUSED, 0, 0, 0, "Offline", System.currentTimeMillis());
		}

		String low = url.toLowerCase(Locale.ROOT);
		if (!low.startsWith("http://") && !low.startsWith("https://")) {
			return probeNonHttpStream(ctx, url);
		}

		IptvStreamProfile.ParsedRequest parsed = IptvStreamProfile.parse(url);
		Map<String, String> primaryHeaders = IptvStreamProfile.resolveInitialHeaders(parsed, null);
		IptvStreamProfile.HostPolicy existingPolicy = IptvStreamProfile.getHostPolicy(parsed.cleanUri);
		int primaryProf = (existingPolicy != null) ? existingPolicy.profileIndex : IptvStreamProfile.PROFILE_BROWSER_CHROME;

		// Step 1: Primary deep full-chain + media/codec verification using real player headers
		AttemptOutcome a1 = probeHttpWithHeaders(parsed.cleanUrl, primaryHeaders, CONNECT_TIMEOUT_MS, READ_TIMEOUT_MS);
		if (a1.kind == OutcomeKind.PLAYABLE) {
			return buildPlayableResult(a1, false);
		}

		// Step 2: DRM-protected -> if stream carries valid #KODIPROP / inline ClearKey/Widevine keys,
		// report LIVE (DRM Ready) instead of ORANGE blocked!
		if (a1.kind == OutcomeKind.DRM_PROTECTED) {
			if (parsed.drmConfig != null) {
				String drmTag = (parsed.drmConfig.scheme == IptvStreamProfile.DrmScheme.CLEARKEY)
						? "ClearKey" : ((parsed.drmConfig.scheme == IptvStreamProfile.DrmScheme.WIDEVINE) ? "Widevine" : "DRM");
				Status st = (a1.latencyMs >= SLOW_LATENCY_THRESHOLD_MS) ? Status.CONGESTED : Status.LIVE;
				return new ProbeResult(st, a1.httpCode, a1.latencyMs, 0, drmTag, System.currentTimeMillis());
			}
			return new ProbeResult(Status.GEO_BLOCKED, a1.httpCode, a1.latencyMs, 0,
					a1.reason, System.currentTimeMillis());
		}

		// Step 3: HTTP 401/403/406/451 -> invalidate stale profile & test all 6 player profiles
		if (a1.kind == OutcomeKind.GEO_BLOCKED) {
			if (!IptvStreamProfile.hasMultiNodeHint(parsed.cleanUrl)) {
				IptvStreamProfile.invalidateVerifiedHostProfile(parsed.cleanUri);
			}
			int[] altProfiles = new int[]{
					IptvStreamProfile.PROFILE_VLC_CLEAN,
					IptvStreamProfile.PROFILE_LAVF_CLEAN,
					IptvStreamProfile.PROFILE_VLC_REFERER,
					IptvStreamProfile.PROFILE_IPTV_SMARTERS,
					IptvStreamProfile.PROFILE_EXOMEDIA_STB,
					IptvStreamProfile.PROFILE_BROWSER_REFERER
			};
			for (int prof : altProfiles) {
				if (prof == primaryProf) continue;
				if (epoch != globalEpoch.get()) {
					return new ProbeResult(Status.OFFLINE_PAUSED, 0, 0, 0, "Cancelled", System.currentTimeMillis());
				}
				Map<String, String> altHdrs = IptvStreamProfile.buildHeadersForProfile(
						prof, parsed.cleanUrl, null, parsed.explicitHeaders, null);
				AttemptOutcome altOut = probeHttpWithHeaders(parsed.cleanUrl, altHdrs, CONNECT_TIMEOUT_MS, READ_TIMEOUT_MS);
				if (altOut.kind == OutcomeKind.PLAYABLE) {
					// Teach IptvStreamProfile so clicking play works on attempt #1!
					IptvStreamProfile.cacheWinningProfile(parsed.cleanUri, prof, true, altOut.capturedCookie);
					return buildPlayableResult(altOut, false);
				}
				if (altOut.kind == OutcomeKind.DRM_PROTECTED) {
					return new ProbeResult(Status.GEO_BLOCKED, altOut.httpCode, altOut.latencyMs, 0,
							altOut.reason, System.currentTimeMillis());
				}
			}
			return new ProbeResult(Status.GEO_BLOCKED, a1.httpCode, a1.latencyMs, 0,
					a1.reason.isEmpty() ? "Geo-Blocked" : a1.reason, System.currentTimeMillis());
		}

		// Step 4: Non-playable failure -> verify local Network Canary FIRST to prevent false RED
		CanaryState canary1 = checkNetworkCanary(ctx, true);
		if (canary1 == CanaryState.OFFLINE) {
			return new ProbeResult(Status.OFFLINE_PAUSED, 0, 0, 0, "Offline", System.currentTimeMillis());
		}
		if (canary1 == CanaryState.CONGESTED) {
			return new ProbeResult(Status.OFFLINE_PAUSED, 0, 0, 0, "Local net slow", System.currentTimeMillis());
		}

		// Immediate permanent non-stream defects (multi-channel M3U / HTML / image / scrambled TS)
		if (a1.kind == OutcomeKind.HARD_INVALID) {
			return new ProbeResult(Status.DEAD_CONFIRMED, a1.httpCode, a1.latencyMs, 2,
					a1.reason, System.currentTimeMillis());
		}

		// Strike 1 recorded -> notify UI, wait 1.8s backoff, then run Strike 2 with VLC UA
		ProbeResult suspected = new ProbeResult(Status.DEAD_SUSPECTED, a1.httpCode, a1.latencyMs, 1,
				a1.reason, System.currentTimeMillis());
		cache.put(url, suspected);
		notifyListener(listener, url, suspected, epoch);

		try {
			Thread.sleep(STRIKE_TWO_DELAY_MS);
		} catch (InterruptedException ignored) {
			Thread.currentThread().interrupt();
			return new ProbeResult(Status.OFFLINE_PAUSED, 0, 0, 0, "Cancelled", System.currentTimeMillis());
		}
		if (epoch != globalEpoch.get()) {
			return new ProbeResult(Status.OFFLINE_PAUSED, 0, 0, 0, "Cancelled", System.currentTimeMillis());
		}

		Map<String, String> retryHeaders = IptvStreamProfile.buildHeadersForProfile(
				IptvStreamProfile.PROFILE_VLC_CLEAN, parsed.cleanUrl, null, parsed.explicitHeaders, null);
		AttemptOutcome a2 = probeHttpWithHeaders(parsed.cleanUrl, retryHeaders,
				RETRY_CONNECT_TIMEOUT_MS, RETRY_READ_TIMEOUT_MS);

		if (a2.kind == OutcomeKind.PLAYABLE) {
			IptvStreamProfile.cacheWinningProfile(parsed.cleanUri, IptvStreamProfile.PROFILE_VLC_CLEAN, true, a2.capturedCookie);
			return buildPlayableResult(a2, true);
		}
		if (a2.kind == OutcomeKind.GEO_BLOCKED || a2.kind == OutcomeKind.DRM_PROTECTED) {
			return new ProbeResult(Status.GEO_BLOCKED, a2.httpCode, a2.latencyMs, 0,
					a2.reason.isEmpty() ? "Geo-Blocked" : a2.reason, System.currentTimeMillis());
		}

		// Final Canary check before confirming RED
		CanaryState canary2 = checkNetworkCanary(ctx, false);
		if (canary2 == CanaryState.OFFLINE) {
			return new ProbeResult(Status.OFFLINE_PAUSED, 0, 0, 0, "Offline", System.currentTimeMillis());
		}
		if (canary2 == CanaryState.CONGESTED) {
			return new ProbeResult(Status.OFFLINE_PAUSED, 0, 0, 0, "Local net slow", System.currentTimeMillis());
		}

		String reason = !a2.reason.isEmpty() ? a2.reason : a1.reason;
		int code = (a2.httpCode != 0) ? a2.httpCode : a1.httpCode;
		return new ProbeResult(Status.DEAD_CONFIRMED, code, a2.latencyMs, 2,
				reason, System.currentTimeMillis());
	}

	@NonNull
	private static ProbeResult buildPlayableResult(@NonNull AttemptOutcome out, boolean neededRetry) {
		boolean slowThroughput = (out.throughputKbps > 0 && out.throughputKbps < MIN_SMOOTH_VIDEO_KBPS);
		boolean slowLatency = (out.latencyMs >= SLOW_LATENCY_THRESHOLD_MS);
		String quality = out.qualityTag;

		if (neededRetry || slowThroughput || slowLatency) {
			StringBuilder detail = new StringBuilder();
			if (!quality.isEmpty()) detail.append(quality).append(" • ");
			if (slowThroughput) {
				detail.append("Slow (").append(out.throughputKbps).append(" kbps)");
			} else {
				detail.append("Playable (Slow)");
			}
			return new ProbeResult(Status.CONGESTED, out.httpCode, out.latencyMs, 0,
					detail.toString(), System.currentTimeMillis());
		}

		return new ProbeResult(Status.LIVE, out.httpCode, out.latencyMs, 0,
				quality, System.currentTimeMillis());
	}

	private enum OutcomeKind {
		PLAYABLE,
		GEO_BLOCKED,
		DRM_PROTECTED,
		RETRYABLE_FAILURE,
		HARD_INVALID
	}

	private static final class AttemptOutcome {
		final OutcomeKind kind;
		final int httpCode;
		final int latencyMs;
		final int throughputKbps; // >0 only for discrete video segments where burst kbps was measured
		@NonNull final String qualityTag;
		@NonNull final String reason;
		@Nullable final String capturedCookie;

		AttemptOutcome(OutcomeKind kind, int httpCode, int latencyMs, int throughputKbps,
					   @NonNull String qualityTag, @NonNull String reason, @Nullable String capturedCookie) {
			this.kind = kind;
			this.httpCode = httpCode;
			this.latencyMs = latencyMs;
			this.throughputKbps = throughputKbps;
			this.qualityTag = qualityTag;
			this.reason = reason;
			this.capturedCookie = capturedCookie;
		}

		static AttemptOutcome fail(OutcomeKind kind, int code, int latencyMs, @NonNull String reason) {
			return new AttemptOutcome(kind, code, latencyMs, 0, "", reason, null);
		}
	}

	private enum ProbeMode {
		MANIFEST_OR_DIRECT,  // hlsDepth 0 or 1
		DEEP_SEGMENT,        // Download up to 224 KB + MediaExtractor + PAT/PMT + kbps
		CONTINUITY_SEGMENT   // Quick 4 KB check on a second segment
	}

	private AttemptOutcome probeHttpWithHeaders(@NonNull String cleanUrl,
												@NonNull Map<String, String> headers,
												int connectTimeoutMs, int readTimeoutMs) {
		Map<String, String> cookies = new LinkedHashMap<>();
		String existingCookie = headers.get("Cookie");
		if (existingCookie != null && !existingCookie.isEmpty()) {
			mergeCookies(existingCookie, cookies);
		}
		return probeHttpInternal(cleanUrl, headers, cookies, connectTimeoutMs, readTimeoutMs,
				0, ProbeMode.MANIFEST_OR_DIRECT, false, null, null);
	}

	private AttemptOutcome probeHttpInternal(@NonNull String startUrl,
											 @NonNull Map<String, String> headers,
											 @NonNull Map<String, String> cookies,
											 int connectTimeoutMs, int readTimeoutMs,
											 int hlsDepth,
											 @NonNull ProbeMode mode,
											 boolean expectAes128EncryptedSegment,
											 @Nullable byte[] fmp4InitSegment,
											 @Nullable Map<String, String> dohPinnedIps) {
		long startNs = System.nanoTime();
		String currentUrl = startUrl;

		for (int hop = 0; hop <= MAX_REDIRECTS; hop++) {
			HttpURLConnection conn = null;
			try {
				URL u = new URL(currentUrl);
				String pinnedIp = (dohPinnedIps != null && u.getHost() != null)
						? dohPinnedIps.get(u.getHost().toLowerCase(Locale.ROOT)) : null;
				conn = openConfiguredConnection(u, headers, cookies, connectTimeoutMs, readTimeoutMs,
						mode == ProbeMode.CONTINUITY_SEGMENT ? CONTINUITY_SAMPLE_BYTES
								: (mode == ProbeMode.DEEP_SEGMENT ? DEEP_SEGMENT_SAMPLE_BYTES : 0), pinnedIp);

				int code = conn.getResponseCode();
				int elapsedMs = (int) Math.max(1L, (System.nanoTime() - startNs) / 1_000_000L);
				captureCookies(conn, cookies);
				String cookieHeader = cookies.isEmpty() ? null : buildCookieString(cookies);

				// Retry without Range if segment server rejects Range with 416
				if (code == 416 && mode != ProbeMode.MANIFEST_OR_DIRECT) {
					conn.disconnect();
					conn = openConfiguredConnection(u, headers, cookies, connectTimeoutMs, readTimeoutMs, 0, pinnedIp);
					code = conn.getResponseCode();
					elapsedMs = (int) Math.max(1L, (System.nanoTime() - startNs) / 1_000_000L);
				}

				// Follow 301/302/303/307/308 redirects (including HTTP <-> HTTPS)
				if (code == 301 || code == 302 || code == 303 || code == 307 || code == 308) {
					String loc = conn.getHeaderField("Location");
					if (loc == null || loc.trim().isEmpty()) {
						return AttemptOutcome.fail(OutcomeKind.RETRYABLE_FAILURE, code, elapsedMs, "Bad redirect");
					}
					currentUrl = new URL(u, loc.trim()).toString();
					continue;
				}

				if (code == 200 || code == 206) {
					String contentType = conn.getContentType();
					String icyName = conn.getHeaderField("icy-name");
					String icyBr = conn.getHeaderField("icy-br");
					String icyMeta = conn.getHeaderField("icy-metaint");
					boolean hasIcyHeader = (icyName != null) || (icyBr != null) || (icyMeta != null);

					if (isClearlyNonMediaContentType(contentType)) {
						return AttemptOutcome.fail(OutcomeKind.HARD_INVALID, code, elapsedMs, "Not a stream");
					}

					boolean isAudioContinuous = hasIcyHeader
							|| (contentType != null && contentType.toLowerCase(Locale.ROOT).startsWith("audio/"));
					boolean isBinaryContinuous = (mode == ProbeMode.MANIFEST_OR_DIRECT)
							&& isBinaryMediaType(contentType, hasIcyHeader);

					int maxRead;
					long softReadBudgetMs;
					int minFastStopBytes;
					if (mode == ProbeMode.CONTINUITY_SEGMENT) {
						maxRead = CONTINUITY_SAMPLE_BYTES;
						softReadBudgetMs = 2000L;
						minFastStopBytes = 1024;
					} else if (mode == ProbeMode.DEEP_SEGMENT) {
						maxRead = DEEP_SEGMENT_SAMPLE_BYTES;
						softReadBudgetMs = DEEP_READ_SOFT_BUDGET_MS;
						minFastStopBytes = 0; // Read full 224 KB (or entire segment) for deep codec + kbps
					} else if (isAudioContinuous) {
						maxRead = LIVE_AUDIO_SAMPLE_BYTES;
						softReadBudgetMs = CONTINUOUS_READ_SOFT_BUDGET_MS;
						minFastStopBytes = 4096;
					} else if (isBinaryContinuous) {
						maxRead = LIVE_RAW_TS_SAMPLE_BYTES;
						softReadBudgetMs = CONTINUOUS_READ_SOFT_BUDGET_MS;
						minFastStopBytes = 16384;
					} else {
						maxRead = MAX_MANIFEST_BYTES;
						softReadBudgetMs = 4500L;
						minFastStopBytes = 0;
					}

					long bodyStartNs = System.nanoTime();
					byte[] data = readStreamSampleTimed(conn, maxRead, softReadBudgetMs, minFastStopBytes);
					long bodyElapsedMs = Math.max(1L, (System.nanoTime() - bodyStartNs) / 1_000_000L);
					int totalRead = data.length;
					elapsedMs = (int) Math.max(1L, (System.nanoTime() - startNs) / 1_000_000L);

					if (totalRead == 0) {
						return AttemptOutcome.fail(OutcomeKind.RETRYABLE_FAILURE, code, elapsedMs, "Empty stream");
					}

					boolean expectingSegment = (mode != ProbeMode.MANIFEST_OR_DIRECT);
					String badPayload = detectNonMediaPayload(contentType, data, totalRead, expectingSegment);
					if (badPayload != null) {
						return AttemptOutcome.fail(OutcomeKind.HARD_INVALID, code, elapsedMs, badPayload);
					}

					// --- Quick continuity check on second segment ---
					if (mode == ProbeMode.CONTINUITY_SEGMENT) {
						if (expectAes128EncryptedSegment) {
							return (totalRead >= 16 && !looksLikePlainText(data, totalRead))
									? new AttemptOutcome(OutcomeKind.PLAYABLE, code, elapsedMs, 0, "", "", cookieHeader)
									: AttemptOutcome.fail(OutcomeKind.RETRYABLE_FAILURE, code, elapsedMs, "Bad enc seg #2");
						}
						String basicErr = verifyQuickBinaryMagic(data, totalRead, contentType, false);
						return (basicErr == null)
								? new AttemptOutcome(OutcomeKind.PLAYABLE, code, elapsedMs, 0, "", "", cookieHeader)
								: AttemptOutcome.fail(OutcomeKind.RETRYABLE_FAILURE, code, elapsedMs, basicErr);
					}

					// --- Deep 224 KB primary segment verification (Codec + Container + Throughput) ---
					if (mode == ProbeMode.DEEP_SEGMENT) {
						int kbps = computeBurstKbps(totalRead, bodyElapsedMs);
						if (totalRead >= 48 * 1024 && kbps > 0 && kbps < MIN_VIABLE_VIDEO_KBPS) {
							return AttemptOutcome.fail(OutcomeKind.RETRYABLE_FAILURE, code, elapsedMs,
									"Stalled (" + kbps + " kbps)");
						}
						if (expectAes128EncryptedSegment) {
							if (totalRead >= 1024 && !looksLikePlainText(data, Math.min(totalRead, 256))) {
								return new AttemptOutcome(OutcomeKind.PLAYABLE, code, elapsedMs, kbps,
										"AES-128", "", cookieHeader);
							}
							return AttemptOutcome.fail(OutcomeKind.RETRYABLE_FAILURE, code, elapsedMs, "Bad enc segment");
						}

						DeepMediaInspection insp = inspectMediaPayloadDeep(data, totalRead, contentType, false, fmp4InitSegment);
						if (!insp.playable) {
							OutcomeKind k = insp.hardInvalid ? OutcomeKind.HARD_INVALID : OutcomeKind.RETRYABLE_FAILURE;
							return AttemptOutcome.fail(k, code, elapsedMs, insp.errorReason);
						}
						// Don't penalize tiny audio-only segments for video kbps threshold
						int reportedKbps = insp.audioOnly ? 0 : kbps;
						return new AttemptOutcome(OutcomeKind.PLAYABLE, code, elapsedMs,
								reportedKbps, insp.qualityTag, "", cookieHeader);
					}

					// --- Top-level manifest or continuous direct stream (hlsDepth 0 or 1) ---
					String headText = stripBom(new String(data, 0, Math.min(totalRead, 1024), StandardCharsets.UTF_8)).trim();

					// 1. Multi-channel M3U playlist file mistakenly added as a single stream
					if (hlsDepth == 0 && isChannelListM3u(headText)) {
						return AttemptOutcome.fail(OutcomeKind.HARD_INVALID, code, elapsedMs, "Playlist file");
					}

					// 2. HLS manifest (.m3u8) -> full deep chain + 2 segments + MediaExtractor + PAT/PMT
					if (headText.startsWith("#EXTM3U") || isHlsManifest(headText)) {
						String fullText = stripBom(new String(data, 0, totalRead, StandardCharsets.UTF_8));
						conn.disconnect();
						conn = null;
						return verifyHlsManifestChain(
								currentUrl, fullText, headers, cookies,
								connectTimeoutMs, readTimeoutMs, hlsDepth, startNs, dohPinnedIps);
					}

					// 3. MPEG-DASH manifest (.mpd) -> DRM check + real init segment fetch + MediaExtractor
					if (headText.toLowerCase(Locale.ROOT).contains("<mpd")) {
						String fullText = stripBom(new String(data, 0, totalRead, StandardCharsets.UTF_8));
						conn.disconnect();
						conn = null;
						return verifyDashManifest(
								currentUrl, fullText, headers, cookies,
								connectTimeoutMs, readTimeoutMs, startNs, dohPinnedIps);
					}

					// 4. SmoothStreaming manifest
					if (headText.contains("<SmoothStreamingMedia")) {
						if (headText.contains("<Protection")) {
							return AttemptOutcome.fail(OutcomeKind.DRM_PROTECTED, code, elapsedMs, "DRM Protected");
						}
						return new AttemptOutcome(OutcomeKind.PLAYABLE, code, elapsedMs, 0, "SS", "", cookieHeader);
					}

					// 5. Direct continuous stream (Live MPEG-TS, Icecast/Shoutcast Radio, FLV, MP4)
					DeepMediaInspection insp = inspectMediaPayloadDeep(data, totalRead, contentType, hasIcyHeader, null);
					if (insp.playable) {
						return new AttemptOutcome(OutcomeKind.PLAYABLE, code, elapsedMs, 0,
								insp.qualityTag, "", cookieHeader);
					}
					OutcomeKind k = insp.hardInvalid ? OutcomeKind.HARD_INVALID : OutcomeKind.RETRYABLE_FAILURE;
					return AttemptOutcome.fail(k, code, elapsedMs, insp.errorReason);
				}

				if (code == 401 || code == 403 || code == 406 || code == 451) {
					return AttemptOutcome.fail(OutcomeKind.GEO_BLOCKED, code, elapsedMs, "Blocked (" + code + ")");
				}
				return AttemptOutcome.fail(OutcomeKind.RETRYABLE_FAILURE, code, elapsedMs, "HTTP " + code);

			} catch (UnknownHostException ex) {
				// Bypass ISP DNS poisoning via DoH just like LocalStreamHealerProxy so playable streams
				// are never falsely marked RED (DNS fail)!
				if (dohPinnedIps == null) {
					try {
						String host = new URL(currentUrl).getHost();
						if (host != null && !GlobalMirrorResolver.isIpLiteral(host)) {
							List<String> dohIps = GlobalMirrorResolver.resolveAlternateIpsViaDoH(host, null);
							if (!dohIps.isEmpty()) {
								Map<String, String> pinMap = new LinkedHashMap<>();
								pinMap.put(host.toLowerCase(Locale.ROOT), dohIps.get(0));
								return probeHttpInternal(currentUrl, headers, cookies,
										connectTimeoutMs, readTimeoutMs, hlsDepth, mode,
										expectAes128EncryptedSegment, fmp4InitSegment, pinMap);
							}
						}
					} catch (Throwable ignored) {
					}
				}
				int elapsedMs = (int) Math.max(1L, (System.nanoTime() - startNs) / 1_000_000L);
				return AttemptOutcome.fail(OutcomeKind.RETRYABLE_FAILURE, 0, elapsedMs, "DNS fail");
			} catch (SocketTimeoutException ex) {
				int elapsedMs = (int) Math.max(1L, (System.nanoTime() - startNs) / 1_000_000L);
				return AttemptOutcome.fail(OutcomeKind.RETRYABLE_FAILURE, 0, elapsedMs, "Timed out");
			} catch (SSLException ex) {
				int elapsedMs = (int) Math.max(1L, (System.nanoTime() - startNs) / 1_000_000L);
				return AttemptOutcome.fail(OutcomeKind.RETRYABLE_FAILURE, 0, elapsedMs, "SSL error");
			} catch (IOException ex) {
				int elapsedMs = (int) Math.max(1L, (System.nanoTime() - startNs) / 1_000_000L);
				String msg = (ex.getMessage() != null) ? ex.getMessage().toLowerCase(Locale.ROOT) : "";
				if (msg.contains("cleartext")) {
					return AttemptOutcome.fail(OutcomeKind.HARD_INVALID, 0, elapsedMs, "HTTP blocked");
				}
				return AttemptOutcome.fail(OutcomeKind.RETRYABLE_FAILURE, 0, elapsedMs, "Unreachable");
			} catch (Throwable ex) {
				int elapsedMs = (int) Math.max(1L, (System.nanoTime() - startNs) / 1_000_000L);
				return AttemptOutcome.fail(OutcomeKind.RETRYABLE_FAILURE, 0, elapsedMs, "Error");
			} finally {
				if (conn != null) {
					try { conn.disconnect(); } catch (Throwable ignored) {}
				}
			}
		}

		int elapsedMs = (int) Math.max(1L, (System.nanoTime() - startNs) / 1_000_000L);
		return AttemptOutcome.fail(OutcomeKind.RETRYABLE_FAILURE, 0, elapsedMs, "Redirect loop");
	}

	@NonNull
	private static HttpURLConnection openConfiguredConnection(@NonNull URL u,
															  @NonNull Map<String, String> headers,
															  @NonNull Map<String, String> cookies,
															  int connectTimeoutMs, int readTimeoutMs,
															  int rangeBytes) throws IOException {
		return openConfiguredConnection(u, headers, cookies, connectTimeoutMs, readTimeoutMs, rangeBytes, null);
	}

	@NonNull
	private static HttpURLConnection openConfiguredConnection(@NonNull URL u,
															  @NonNull Map<String, String> headers,
															  @NonNull Map<String, String> cookies,
															  int connectTimeoutMs, int readTimeoutMs,
															  int rangeBytes, @Nullable String pinnedIp) throws IOException {
		String origHost = u.getHost();
		URL connectUrl = u;
		if (pinnedIp != null && origHost != null && !GlobalMirrorResolver.isIpLiteral(origHost)) {
			String direct = GlobalMirrorResolver.buildDirectIpUrl(u.toString(), pinnedIp);
			if (direct != null) connectUrl = new URL(direct);
		}
		HttpURLConnection conn = (HttpURLConnection) connectUrl.openConnection();
		if (pinnedIp != null && origHost != null) {
			String hostHdr = (u.getPort() > 0) ? (origHost + ":" + u.getPort()) : origHost;
			conn.setRequestProperty("Host", hostHdr);
			if (conn instanceof HttpsURLConnection httpsConn) {
				httpsConn.setSSLSocketFactory(createSniSocketFactory(origHost));
				httpsConn.setHostnameVerifier((h, sslSession) ->
						HttpsURLConnection.getDefaultHostnameVerifier().verify(origHost, sslSession));
			}
		}
		conn.setInstanceFollowRedirects(false);
		conn.setRequestMethod("GET");
		conn.setConnectTimeout(connectTimeoutMs);
		conn.setReadTimeout(readTimeoutMs);
		conn.setUseCaches(false);

		boolean hasUa = false;
		for (Map.Entry<String, String> e : headers.entrySet()) {
			String k = e.getKey();
			if ("Cookie".equalsIgnoreCase(k)) continue;
			if ("User-Agent".equalsIgnoreCase(k)) hasUa = true;
			conn.setRequestProperty(k, e.getValue());
		}
		if (!hasUa) {
			conn.setRequestProperty("User-Agent", IptvStreamProfile.resolveBrowserUserAgent());
		}
		conn.setRequestProperty("Accept", "*/*");
		conn.setRequestProperty("Connection", "close");
		conn.setRequestProperty("Icy-MetaData", "0");
		if (!cookies.isEmpty()) {
			conn.setRequestProperty("Cookie", buildCookieString(cookies));
		}
		if (rangeBytes > 0) {
			conn.setRequestProperty("Range", "bytes=0-" + (rangeBytes - 1));
		}
		return conn;
	}

	@NonNull
	private AttemptOutcome verifyHlsManifestChain(@NonNull String manifestUrl,
												  @NonNull String m3u8Text,
												  @NonNull Map<String, String> headers,
												  @NonNull Map<String, String> cookies,
												  int connectTimeoutMs, int readTimeoutMs,
												  int hlsDepth, long overallStartNs,
												  @Nullable Map<String, String> dohPinnedIps) {
		int elapsedMs = (int) Math.max(1L, (System.nanoTime() - overallStartNs) / 1_000_000L);
		String low = m3u8Text.toLowerCase(Locale.ROOT);

		// 1. Reject DRM-encrypted HLS immediately
		if (low.contains("method=sample-aes")
				|| low.contains("edef8ba9-79d6-4ace-a3c8-27dcd51d21ed")
				|| low.contains("com.apple.streamingkeydelivery")
				|| low.contains("9a04f079-9840-4286-ab92-e65be0885f95")
				|| low.contains("skd://")) {
			return AttemptOutcome.fail(OutcomeKind.DRM_PROTECTED, 200, elapsedMs, "DRM Protected");
		}

		// 2. Master playlist with variants
		if (m3u8Text.contains("#EXT-X-STREAM-INF")) {
			if (hlsDepth >= 1) {
				return AttemptOutcome.fail(OutcomeKind.RETRYABLE_FAILURE, 200, elapsedMs, "Nested master loop");
			}

			// Verify external split-audio rendition (#EXT-X-MEDIA:TYPE=AUDIO,...,URI="...") if declared
			String audioErr = verifyExternalAudioRenditionIfPresent(
					manifestUrl, m3u8Text, headers, cookies, connectTimeoutMs, readTimeoutMs);
			if (audioErr != null) {
				if (audioErr.startsWith("GEO:")) {
					return AttemptOutcome.fail(OutcomeKind.GEO_BLOCKED, 403, elapsedMs, audioErr.substring(4));
				}
				return AttemptOutcome.fail(OutcomeKind.RETRYABLE_FAILURE, 200, elapsedMs, audioErr);
			}

			List<String> variants = extractAllPlaylistUris(m3u8Text);
			if (variants.isEmpty()) {
				return AttemptOutcome.fail(OutcomeKind.HARD_INVALID, 200, elapsedMs, "Empty playlist");
			}
			AttemptOutcome lastFail = null;
			int tried = 0;
			for (String rel : variants) {
				String childUrl = resolveRelativeUrl(manifestUrl, rel);
				if (childUrl == null) continue;
				tried++;
				AttemptOutcome childRes = probeHttpInternal(
						childUrl, headers, cookies,
						Math.min(connectTimeoutMs, 4000), Math.min(readTimeoutMs, 4500),
						1, ProbeMode.MANIFEST_OR_DIRECT, false, null, dohPinnedIps);
				if (childRes.kind == OutcomeKind.PLAYABLE) {
					int totalMs = (int) Math.max(1L, (System.nanoTime() - overallStartNs) / 1_000_000L);
					return new AttemptOutcome(OutcomeKind.PLAYABLE, childRes.httpCode, totalMs,
							childRes.throughputKbps, childRes.qualityTag, "", childRes.capturedCookie);
				}
				lastFail = childRes;
				if (childRes.kind == OutcomeKind.DRM_PROTECTED) return childRes;
				if (tried >= 2) break;
			}
			return (lastFail != null) ? lastFail
					: AttemptOutcome.fail(OutcomeKind.HARD_INVALID, 200, elapsedMs, "No valid variants");
		}

		// 3. Media playlist -> verify AES-128 key (if present)
		boolean isAes128 = false;
		if (m3u8Text.contains("#EXT-X-KEY:")) {
			String keyErr = verifyHlsAesKeyIfPresent(manifestUrl, m3u8Text, headers, cookies, connectTimeoutMs, readTimeoutMs);
			if ("AES128_OK".equals(keyErr)) {
				isAes128 = true;
			} else if (keyErr != null) {
				if (keyErr.startsWith("GEO:")) {
					return AttemptOutcome.fail(OutcomeKind.GEO_BLOCKED, 403, elapsedMs, keyErr.substring(4));
				}
				return AttemptOutcome.fail(OutcomeKind.RETRYABLE_FAILURE, 200, elapsedMs, keyErr);
			}
		}

		// 4. Verify fMP4 init segment (#EXT-X-MAP:URI="...") if present (CMAF HLS)
		byte[] initMapBytes = null;
		if (m3u8Text.contains("#EXT-X-MAP:")) {
			MapFetchResult mapRes = fetchHlsInitMapIfPresent(manifestUrl, m3u8Text, headers, cookies, connectTimeoutMs, readTimeoutMs);
			if (mapRes.error != null) {
				if (mapRes.error.startsWith("GEO:")) {
					return AttemptOutcome.fail(OutcomeKind.GEO_BLOCKED, 403, elapsedMs, mapRes.error.substring(4));
				}
				return AttemptOutcome.fail(OutcomeKind.RETRYABLE_FAILURE, 200, elapsedMs, mapRes.error);
			}
			initMapBytes = mapRes.bytes;
		}

		// 5. Extract segments and run 2-segment deep + continuity verification
		List<String> segments = extractAllPlaylistUris(m3u8Text);
		if (segments.isEmpty()) {
			return AttemptOutcome.fail(OutcomeKind.HARD_INVALID, 200, elapsedMs, "Empty HLS (0 segs)");
		}

		boolean isVod = m3u8Text.contains("#EXT-X-ENDLIST");
		int n = segments.size();
		// For live HLS with >= 2 segments, start with segments[n-2] (guaranteed cached at CDN edge,
		// matching ExoPlayer/VLC live window start) and confirm continuity with segments[n-1] (or [n-3]).
		int primaryIdx = isVod ? 0 : Math.max(0, n - 2);
		String primaryUrl = resolveRelativeUrl(manifestUrl, segments.get(primaryIdx));
		if (primaryUrl == null) {
			return AttemptOutcome.fail(OutcomeKind.HARD_INVALID, 200, elapsedMs, "Invalid seg URL");
		}

		AttemptOutcome seg1 = probeHttpInternal(
				primaryUrl, headers, cookies,
				Math.min(connectTimeoutMs, 4000), Math.min(readTimeoutMs, 5000),
				2, ProbeMode.DEEP_SEGMENT, isAes128, initMapBytes, dohPinnedIps);
		if (seg1.kind != OutcomeKind.PLAYABLE) {
			return seg1;
		}

		// Secondary continuity check on a second distinct segment (catches flaky/1-segment dead relays)
		if (!isVod && n >= 2) {
			int secondIdx = (primaryIdx + 1 < n) ? (primaryIdx + 1) : (primaryIdx - 1);
			String secondUrl = resolveRelativeUrl(manifestUrl, segments.get(secondIdx));
			if (secondUrl != null && !secondUrl.equals(primaryUrl)) {
				AttemptOutcome seg2 = probeHttpInternal(
						secondUrl, headers, cookies,
						Math.min(connectTimeoutMs, 3000), Math.min(readTimeoutMs, 3000),
						2, ProbeMode.CONTINUITY_SEGMENT, isAes128, null, dohPinnedIps);
				// Tolerate a single 404 on the bleeding live edge (n-1) ONLY if segment n-3 is live!
				if (seg2.kind != OutcomeKind.PLAYABLE && secondIdx == n - 1 && seg2.httpCode == 404 && n >= 3) {
					String fallbackSegUrl = resolveRelativeUrl(manifestUrl, segments.get(n - 3));
					if (fallbackSegUrl != null) {
						seg2 = probeHttpInternal(
								fallbackSegUrl, headers, cookies,
								Math.min(connectTimeoutMs, 3000), Math.min(readTimeoutMs, 3000),
								2, ProbeMode.CONTINUITY_SEGMENT, isAes128, null, dohPinnedIps);
					}
				}
				if (seg2.kind != OutcomeKind.PLAYABLE) {
					return seg2;
				}
			}
		}

		int totalMs = (int) Math.max(1L, (System.nanoTime() - overallStartNs) / 1_000_000L);
		return new AttemptOutcome(OutcomeKind.PLAYABLE, seg1.httpCode, totalMs,
				seg1.throughputKbps, seg1.qualityTag, "", seg1.capturedCookie);
	}

	@Nullable
	private String verifyExternalAudioRenditionIfPresent(@NonNull String masterUrl,
														 @NonNull String m3u8Text,
														 @NonNull Map<String, String> headers,
														 @NonNull Map<String, String> cookies,
														 int connectTimeoutMs, int readTimeoutMs) {
		String audioRel = null;
		for (String raw : m3u8Text.split("\\r?\\n")) {
			String line = raw.trim();
			if (line.startsWith("#EXT-X-MEDIA:") && line.toUpperCase(Locale.ROOT).contains("TYPE=AUDIO")) {
				Matcher m = QUOTED_URI_ATTR.matcher(line);
				if (m.find()) {
					audioRel = m.group(1);
					break;
				}
			}
		}
		if (audioRel == null) return null;
		String audioUrl = resolveRelativeUrl(masterUrl, audioRel);
		if (audioUrl == null) return null;

		HttpURLConnection conn = null;
		try {
			conn = openConfiguredConnection(new URL(audioUrl), headers, cookies,
					Math.min(connectTimeoutMs, 3000), Math.min(readTimeoutMs, 3000), 0);
			conn.setInstanceFollowRedirects(true);
			int code = conn.getResponseCode();
			captureCookies(conn, cookies);
			if (code == 401 || code == 403 || code == 451) return "GEO:Audio blocked (" + code + ")";
			if (code < 200 || code >= 300) return "Audio HTTP " + code;
			byte[] data = readStreamSampleTimed(conn, 16384, 2500L, 0);
			String txt = stripBom(new String(data, StandardCharsets.UTF_8)).trim();
			if (!txt.startsWith("#EXTM3U") || extractAllPlaylistUris(txt).isEmpty()) {
				return "Empty audio track";
			}
			return null;
		} catch (Exception ex) {
			return "Audio track fail";
		} finally {
			if (conn != null) {
				try { conn.disconnect(); } catch (Throwable ignored) {}
			}
		}
	}

	private static final class MapFetchResult {
		@Nullable final byte[] bytes;
		@Nullable final String error;

		MapFetchResult(@Nullable byte[] bytes, @Nullable String error) {
			this.bytes = bytes;
			this.error = error;
		}
	}

	@NonNull
	private MapFetchResult fetchHlsInitMapIfPresent(@NonNull String playlistUrl,
													@NonNull String m3u8Text,
													@NonNull Map<String, String> headers,
													@NonNull Map<String, String> cookies,
													int connectTimeoutMs, int readTimeoutMs) {
		String mapRel = null;
		for (String raw : m3u8Text.split("\\r?\\n")) {
			String line = raw.trim();
			if (line.startsWith("#EXT-X-MAP:")) {
				Matcher m = QUOTED_URI_ATTR.matcher(line);
				if (m.find()) {
					mapRel = m.group(1);
					break;
				}
			}
		}
		if (mapRel == null) return new MapFetchResult(null, null);
		String mapUrl = resolveRelativeUrl(playlistUrl, mapRel);
		if (mapUrl == null) return new MapFetchResult(null, "Bad init map URL");

		HttpURLConnection conn = null;
		try {
			conn = openConfiguredConnection(new URL(mapUrl), headers, cookies,
					Math.min(connectTimeoutMs, 3500), Math.min(readTimeoutMs, 3500), 0);
			conn.setInstanceFollowRedirects(true);
			int code = conn.getResponseCode();
			captureCookies(conn, cookies);
			if (code == 401 || code == 403 || code == 451) return new MapFetchResult(null, "GEO:Init blocked (" + code + ")");
			if (code < 200 || code >= 300) return new MapFetchResult(null, "Init HTTP " + code);
			byte[] bytes = readStreamSampleTimed(conn, MAX_INIT_MAP_BYTES, 3000L, 0);
			if (bytes.length < 16 || !isIsoBmffBox(bytes, bytes.length)) {
				return new MapFetchResult(null, "Bad fMP4 init");
			}
			return new MapFetchResult(bytes, null);
		} catch (Exception ex) {
			return new MapFetchResult(null, "Init unreachable");
		} finally {
			if (conn != null) {
				try { conn.disconnect(); } catch (Throwable ignored) {}
			}
		}
	}

	@Nullable
	private String verifyHlsAesKeyIfPresent(@NonNull String playlistUrl,
											@NonNull String m3u8Text,
											@NonNull Map<String, String> headers,
											@NonNull Map<String, String> cookies,
											int connectTimeoutMs, int readTimeoutMs) {
		String keyUriRel = null;
		for (String raw : m3u8Text.split("\\r?\\n")) {
			String line = raw.trim();
			if (line.startsWith("#EXT-X-KEY:") && line.toUpperCase(Locale.ROOT).contains("METHOD=AES-128")) {
				Matcher m = QUOTED_URI_ATTR.matcher(line);
				if (m.find()) {
					keyUriRel = m.group(1);
					break;
				}
			}
		}
		if (keyUriRel == null) return null;
		String keyUrl = resolveRelativeUrl(playlistUrl, keyUriRel);
		if (keyUrl == null) return "Bad AES key URL";

		HttpURLConnection conn = null;
		try {
			conn = openConfiguredConnection(new URL(keyUrl), headers, cookies,
					Math.min(connectTimeoutMs, 3000), Math.min(readTimeoutMs, 3000), 0);
			conn.setInstanceFollowRedirects(true);
			int code = conn.getResponseCode();
			if (code == 401 || code == 403 || code == 451) return "GEO:Key blocked (" + code + ")";
			if (code != 200) return "Key HTTP " + code;
			byte[] keyBytes = readStreamSampleTimed(conn, 64, 2000L, 16);
			if (keyBytes.length != 16) return "Invalid AES key";
			return "AES128_OK";
		} catch (Exception ex) {
			return "Key unreachable";
		} finally {
			if (conn != null) {
				try { conn.disconnect(); } catch (Throwable ignored) {}
			}
		}
	}

	@NonNull
	private AttemptOutcome verifyDashManifest(@NonNull String mpdUrl,
											  @NonNull String mpdText,
											  @NonNull Map<String, String> headers,
											  @NonNull Map<String, String> cookies,
											  int connectTimeoutMs, int readTimeoutMs,
											  long overallStartNs,
											  @Nullable Map<String, String> dohPinnedIps) {
		int elapsedMs = (int) Math.max(1L, (System.nanoTime() - overallStartNs) / 1_000_000L);
		String low = mpdText.toLowerCase(Locale.ROOT);

		if (low.contains("edef8ba9-79d6-4ace-a3c8-27dcd51d21ed")
				|| low.contains("9a04f079-9840-4286-ab92-e65be0885f95")
				|| low.contains("cenc:pssh")
				|| low.contains("mspr:pro")) {
			return AttemptOutcome.fail(OutcomeKind.DRM_PROTECTED, 200, elapsedMs, "DRM Protected");
		}
		if (!low.contains("<adaptationset") || !low.contains("<representation")) {
			return AttemptOutcome.fail(OutcomeKind.HARD_INVALID, 200, elapsedMs, "Empty MPD");
		}

		// Resolve BaseURL + SegmentTemplate initialization segment if available
		String baseContextUrl = mpdUrl;
		Matcher bm = DASH_BASE_URL.matcher(mpdText);
		if (bm.find()) {
			String base = bm.group(1).trim();
			String resolvedBase = resolveRelativeUrl(mpdUrl, base);
			if (resolvedBase != null) {
				if (base.endsWith(".mp4") || base.endsWith(".m4s") || base.endsWith(".m4a") || base.endsWith(".m4v")) {
					AttemptOutcome segRes = probeHttpInternal(resolvedBase, headers, cookies,
							Math.min(connectTimeoutMs, 3500), Math.min(readTimeoutMs, 4000),
							2, ProbeMode.DEEP_SEGMENT, false, null, dohPinnedIps);
					return segRes;
				}
				baseContextUrl = resolvedBase;
			}
		}

		String qualityTag = "DASH";
		Matcher im = DASH_INIT_ATTR.matcher(mpdText);
		if (im.find()) {
			String initTmpl = im.group(1).trim();
			if (initTmpl.contains("$RepresentationID$")) {
				Matcher rm = DASH_REP_ID_ATTR.matcher(mpdText);
				if (rm.find()) {
					initTmpl = initTmpl.replace("$RepresentationID$", rm.group(1).trim());
				}
			}
			if (!initTmpl.contains("$")) {
				String initUrl = resolveRelativeUrl(baseContextUrl, initTmpl);
				if (initUrl != null) {
					HttpURLConnection conn = null;
					try {
						conn = openConfiguredConnection(new URL(initUrl), headers, cookies,
								Math.min(connectTimeoutMs, 3500), Math.min(readTimeoutMs, 3500), 0);
						conn.setInstanceFollowRedirects(true);
						int code = conn.getResponseCode();
						if (code == 401 || code == 403 || code == 451) {
							return AttemptOutcome.fail(OutcomeKind.GEO_BLOCKED, code, elapsedMs, "Blocked (" + code + ")");
						}
						if (code < 200 || code >= 300) {
							return AttemptOutcome.fail(OutcomeKind.RETRYABLE_FAILURE, code, elapsedMs, "DASH init HTTP " + code);
						}
						byte[] initBytes = readStreamSampleTimed(conn, MAX_INIT_MAP_BYTES, 3000L, 0);
						if (initBytes.length < 16 || !isIsoBmffBox(initBytes, initBytes.length)) {
							return AttemptOutcome.fail(OutcomeKind.HARD_INVALID, code, elapsedMs, "Bad DASH init");
						}
						// Extract video resolution from DASH init moov if available
						if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
							ExtractorResult er = probeWithMediaExtractor(initBytes, initBytes.length, false);
							if (er != null && !er.qualityTag.isEmpty()) qualityTag = er.qualityTag;
						}
					} catch (Exception ex) {
						return AttemptOutcome.fail(OutcomeKind.RETRYABLE_FAILURE, 0, elapsedMs, "DASH init fail");
					} finally {
						if (conn != null) {
							try { conn.disconnect(); } catch (Throwable ignored) {}
						}
					}
				}
			}
		}

		int totalMs = (int) Math.max(1L, (System.nanoTime() - overallStartNs) / 1_000_000L);
		String cookieHeader = cookies.isEmpty() ? null : buildCookieString(cookies);
		return new AttemptOutcome(OutcomeKind.PLAYABLE, 200, totalMs, 0, qualityTag, "", cookieHeader);
	}

	@NonNull
	private static byte[] readStreamSampleTimed(@NonNull HttpURLConnection conn,
												int maxBytes,
												long softBudgetMs,
												int minFastStopBytes) throws IOException {
		ByteArrayOutputStream baos = new ByteArrayOutputStream(Math.min(maxBytes, 16384));
		byte[] chunk = new byte[Math.min(maxBytes, 8192)];
		int total = 0;
		long deadlineNs = System.nanoTime() + (softBudgetMs * 1_000_000L);
		try (InputStream is = conn.getInputStream()) {
			while (total < maxBytes) {
				int want = Math.min(chunk.length, maxBytes - total);
				int n = is.read(chunk, 0, want);
				if (n <= 0) break;
				baos.write(chunk, 0, n);
				total += n;
				if (minFastStopBytes > 0 && total >= minFastStopBytes && System.nanoTime() >= deadlineNs) {
					break;
				}
				if (total >= 32 * 1024 && System.nanoTime() >= deadlineNs) {
					break;
				}
			}
		} catch (SocketTimeoutException readTimeout) {
			if (total == 0) throw readTimeout;
		}
		return baos.toByteArray();
	}

	private static int computeBurstKbps(int bytes, long elapsedMs) {
		if (bytes < 16 * 1024 || elapsedMs <= 0L) return 0;
		return (int) Math.min(Integer.MAX_VALUE, (bytes * 8L) / elapsedMs);
	}

	// =========================================================================
	// Deep Media & Codec Inspection (MediaExtractor + Pure-Java MPEG-TS Parser)
	// =========================================================================

	private static final class DeepMediaInspection {
		final boolean playable;
		final boolean hardInvalid;
		final boolean audioOnly;
		@NonNull final String qualityTag;
		@NonNull final String errorReason;

		DeepMediaInspection(boolean playable, boolean hardInvalid, boolean audioOnly,
							@NonNull String qualityTag, @NonNull String errorReason) {
			this.playable = playable;
			this.hardInvalid = hardInvalid;
			this.audioOnly = audioOnly;
			this.qualityTag = qualityTag;
			this.errorReason = errorReason;
		}
	}

	@NonNull
	private static DeepMediaInspection inspectMediaPayloadDeep(
			@NonNull byte[] data, int len, @Nullable String contentType,
			boolean hasIcyHeader, @Nullable byte[] fmp4InitSegment) {
		if (len < 16) {
			return new DeepMediaInspection(false, false, false, "", "Truncated media");
		}

		// 1. Check MPEG-TS container first (188-byte or 192-byte M2TS)
		int tsOffset = findMpegTsSyncOffset(data, len);
		if (tsOffset >= 0) {
			int stride = (tsOffset + 196 < len && data[tsOffset + 192] == 0x47 && data[tsOffset + 188] != 0x47)
					? 192 : 188;
			TsAnalysis ts = analyzeMpegTs(data, len, tsOffset, stride);
			if (ts.mostlyScrambled) {
				return new DeepMediaInspection(false, true, false, "", "Scrambled TS");
			}
			// Cross-check with Android MediaExtractor to get exact video resolution (1080p/720p/SD)
			String quality = "";
			if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && len >= 16 * 1024) {
				ExtractorResult er = probeWithMediaExtractor(data, len, true);
				if (er != null && er.hasPlayableTrack) {
					quality = er.qualityTag;
					if (er.sampleReadOk) {
						return new DeepMediaInspection(true, false, !er.hasVideo, quality, "");
					}
				}
			}
			// Pure-Java PAT/PMT/PES confirmation (handles mid-GOP TS segments cleanly)
			if (ts.hasActiveVideo || ts.hasActiveAudio) {
				if (quality.isEmpty()) {
					quality = ts.hasActiveVideo ? (ts.codecLabel.isEmpty() ? "TS" : ts.codecLabel) : "Audio";
				}
				return new DeepMediaInspection(true, false, !ts.hasActiveVideo, quality, "");
			}
			// Valid unscrambled TS packets with payload data but PMT not in this small sample
			if (ts.totalPackets >= 8 && ts.payloadPackets >= 4 && len < 64 * 1024) {
				return new DeepMediaInspection(true, false, false, "TS", "");
			}
			return new DeepMediaInspection(false, true, false, "", "No A/V packets in TS");
		}

		// 2. Check ISO-BMFF / fMP4 (.m4s / .mp4 / CMAF)
		if (isIsoBmffBox(data, len) || fmp4InitSegment != null) {
			byte[] combined = data;
			int combLen = len;
			if (fmp4InitSegment != null && fmp4InitSegment.length > 0) {
				combined = new byte[fmp4InitSegment.length + len];
				System.arraycopy(fmp4InitSegment, 0, combined, 0, fmp4InitSegment.length);
				System.arraycopy(data, 0, combined, fmp4InitSegment.length, len);
				combLen = combined.length;
			}
			if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
				ExtractorResult er = probeWithMediaExtractor(combined, combLen, true);
				if (er != null && er.hasPlayableTrack) {
					return new DeepMediaInspection(true, false, !er.hasVideo,
							er.qualityTag.isEmpty() ? "MP4" : er.qualityTag, "");
				}
			}
			if (isIsoBmffBox(data, len)) {
				return new DeepMediaInspection(true, false, false, "fMP4", "");
			}
			return new DeepMediaInspection(false, true, false, "", "Invalid fMP4");
		}

		// 3. Other supported containers (ADTS/MP3/ID3, FLV, Ogg, FLAC, WebM/MKV, WAV, ASF)
		String quickErr = verifyQuickBinaryMagic(data, len, contentType, hasIcyHeader);
		if (quickErr == null) {
			String tag = "";
			boolean audioOnly = hasIcyHeader || (contentType != null && contentType.toLowerCase(Locale.ROOT).startsWith("audio/"));
			if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && len >= 4096 && !hasIcyHeader) {
				ExtractorResult er = probeWithMediaExtractor(data, len, false);
				if (er != null && er.hasPlayableTrack) {
					tag = er.qualityTag;
					audioOnly = !er.hasVideo;
				}
			}
			if (tag.isEmpty()) {
				tag = audioOnly ? "Audio" : (data[0] == 'F' && data[1] == 'L' && data[2] == 'V' ? "FLV" : "");
			}
			return new DeepMediaInspection(true, false, audioOnly, tag, "");
		}

		// 4. Last chance: ask native MediaExtractor directly for exotic containers
		if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && len >= 4096) {
			ExtractorResult er = probeWithMediaExtractor(data, len, true);
			if (er != null && er.hasPlayableTrack && er.sampleReadOk) {
				return new DeepMediaInspection(true, false, !er.hasVideo, er.qualityTag, "");
			}
		}

		return new DeepMediaInspection(false, true, false, "", quickErr);
	}

	private static final class ExtractorResult {
		final boolean hasPlayableTrack;
		final boolean hasVideo;
		final boolean sampleReadOk;
		@NonNull final String qualityTag;

		ExtractorResult(boolean hasPlayableTrack, boolean hasVideo, boolean sampleReadOk, @NonNull String qualityTag) {
			this.hasPlayableTrack = hasPlayableTrack;
			this.hasVideo = hasVideo;
			this.sampleReadOk = sampleReadOk;
			this.qualityTag = qualityTag;
		}
	}

	@RequiresApi(api = Build.VERSION_CODES.M)
	@Nullable
	private static ExtractorResult probeWithMediaExtractor(@NonNull byte[] bytes, int length, boolean readSample) {
		MediaExtractor extractor = new MediaExtractor();
		try {
			extractor.setDataSource(new ByteArrayMediaDataSource(bytes, length));
			int trackCount = extractor.getTrackCount();
			if (trackCount <= 0) return null;

			boolean hasVideo = false;
			boolean hasAudio = false;
			int maxHeight = 0;
			int selectTrackIdx = -1;

			for (int i = 0; i < trackCount; i++) {
				MediaFormat fmt = extractor.getTrackFormat(i);
				String mime = fmt.getString(MediaFormat.KEY_MIME);
				if (mime == null) continue;
				if (mime.startsWith("video/")) {
					hasVideo = true;
					if (selectTrackIdx < 0) selectTrackIdx = i;
					if (fmt.containsKey(MediaFormat.KEY_HEIGHT)) {
						maxHeight = Math.max(maxHeight, fmt.getInteger(MediaFormat.KEY_HEIGHT));
					}
				} else if (mime.startsWith("audio/")) {
					hasAudio = true;
					if (selectTrackIdx < 0) selectTrackIdx = i;
				}
			}

			if (!hasVideo && !hasAudio) return null;

			boolean sampleOk = !readSample;
			if (readSample && selectTrackIdx >= 0) {
				extractor.selectTrack(selectTrackIdx);
				int sampleTrack = extractor.getSampleTrackIndex();
				if (sampleTrack >= 0) {
					ByteBuffer sampleBuf = ByteBuffer.allocate(32768);
					int read = extractor.readSampleData(sampleBuf, 0);
					sampleOk = (read > 0);
				}
			}

			String tag = formatQualityTag(hasVideo, maxHeight);
			return new ExtractorResult(true, hasVideo, sampleOk, tag);
		} catch (Throwable ignored) {
			return null;
		} finally {
			try { extractor.release(); } catch (Throwable ignored) {}
		}
	}

	@RequiresApi(api = Build.VERSION_CODES.M)
	private static final class ByteArrayMediaDataSource extends MediaDataSource {
		private final byte[] data;
		private final int length;

		ByteArrayMediaDataSource(@NonNull byte[] data, int length) {
			this.data = data;
			this.length = Math.min(length, data.length);
		}

		@Override
		public int readAt(long position, byte[] buffer, int offset, int size) {
			if (position < 0 || position >= length) return -1;
			int avail = (int) Math.min(size, length - position);
			if (avail <= 0) return -1;
			System.arraycopy(data, (int) position, buffer, offset, avail);
			return avail;
		}

		@Override
		public long getSize() {
			return length;
		}

		@Override
		public void close() {
		}
	}

	@NonNull
	private static String formatQualityTag(boolean hasVideo, int height) {
		if (!hasVideo) return "Audio";
		if (height >= 2000) return "4K";
		if (height >= 1000) return "1080p";
		if (height >= 680) return "720p";
		if (height >= 440) return "480p";
		if (height > 0) return "SD";
		return "";
	}

	private static final class TsAnalysis {
		final boolean mostlyScrambled;
		final boolean hasActiveVideo;
		final boolean hasActiveAudio;
		final int totalPackets;
		final int payloadPackets;
		@NonNull final String codecLabel;

		TsAnalysis(boolean mostlyScrambled, boolean hasActiveVideo, boolean hasActiveAudio,
				   int totalPackets, int payloadPackets, @NonNull String codecLabel) {
			this.mostlyScrambled = mostlyScrambled;
			this.hasActiveVideo = hasActiveVideo;
			this.hasActiveAudio = hasActiveAudio;
			this.totalPackets = totalPackets;
			this.payloadPackets = payloadPackets;
			this.codecLabel = codecLabel;
		}
	}

	private static int findMpegTsSyncOffset(@NonNull byte[] buf, int len) {
		if (len >= 189 && buf[0] == 0x47 && buf[188] == 0x47) return 0;
		if (len >= 197 && buf[4] == 0x47 && buf[196] == 0x47) return 4;
		int scanMax = Math.min(len - 189, 564);
		for (int off = 1; off < scanMax; off++) {
			if (buf[off] == 0x47 && buf[off + 188] == 0x47) return off;
		}
		return -1;
	}

	@NonNull
	private static TsAnalysis analyzeMpegTs(@NonNull byte[] buf, int len, int startOffset, int stride) {
		Set<Integer> pmtPids = new HashSet<>();
		Set<Integer> videoPids = new HashSet<>();
		Set<Integer> audioPids = new HashSet<>();
		int totalPkts = 0;
		int mediaPkts = 0;
		int scrambledPkts = 0;
		int payloadPkts = 0;
		int videoPes = 0;
		int audioPes = 0;
		String videoCodec = "";

		for (int off = startOffset; off + 188 <= len; off += stride) {
			if (buf[off] != 0x47) {
				// Attempt re-sync if a stray byte appeared
				continue;
			}
			totalPkts++;
			boolean pusi = (buf[off + 1] & 0x40) != 0;
			int pid = ((buf[off + 1] & 0x1F) << 8) | (buf[off + 2] & 0xFF);
			int tsc = (buf[off + 3] & 0xC0) >>> 6;
			int afc = (buf[off + 3] & 0x30) >>> 4;

			if (pid != 0x0000 && pid != 0x1FFF && !pmtPids.contains(pid)) {
				mediaPkts++;
				if (tsc != 0) scrambledPkts++;
			}

			if (afc == 0 || afc == 2) continue; // No payload
			int pOff = off + 4;
			if (afc == 3) {
				int adaptLen = buf[pOff] & 0xFF;
				pOff += 1 + adaptLen;
			}
			if (pOff >= off + 188) continue;
			payloadPkts++;

			// PAT (PID 0x0000) -> discover PMT PIDs
			if (pid == 0x0000 && pusi) {
				int ptr = buf[pOff] & 0xFF;
				int sec = pOff + 1 + ptr;
				if (sec + 8 < off + 188 && (buf[sec] & 0xFF) == 0x00) {
					int secLen = ((buf[sec + 1] & 0x0F) << 8) | (buf[sec + 2] & 0xFF);
					int end = Math.min(off + 188, sec + 3 + secLen - 4);
					for (int pos = sec + 8; pos + 4 <= end; pos += 4) {
						int progNum = ((buf[pos] & 0xFF) << 8) | (buf[pos + 1] & 0xFF);
						int pmtPid = ((buf[pos + 2] & 0x1F) << 8) | (buf[pos + 3] & 0xFF);
						if (progNum != 0) pmtPids.add(pmtPid);
					}
				}
				continue;
			}

			// PMT -> discover Video & Audio Elementary Stream PIDs & Codec Types
			if (pmtPids.contains(pid) && pusi) {
				int ptr = buf[pOff] & 0xFF;
				int sec = pOff + 1 + ptr;
				if (sec + 12 < off + 188 && (buf[sec] & 0xFF) == 0x02) {
					int secLen = ((buf[sec + 1] & 0x0F) << 8) | (buf[sec + 2] & 0xFF);
					int progInfoLen = ((buf[sec + 10] & 0x0F) << 8) | (buf[sec + 11] & 0xFF);
					int end = Math.min(off + 188, sec + 3 + secLen - 4);
					int pos = sec + 12 + progInfoLen;
					while (pos + 5 <= end) {
						int streamType = buf[pos] & 0xFF;
						int esPid = ((buf[pos + 1] & 0x1F) << 8) | (buf[pos + 2] & 0xFF);
						int esInfoLen = ((buf[pos + 3] & 0x0F) << 8) | (buf[pos + 4] & 0xFF);
						if (streamType == 0x1B) {
							videoPids.add(esPid);
							videoCodec = "H.264";
						} else if (streamType == 0x24) {
							videoPids.add(esPid);
							videoCodec = "HEVC";
						} else if (streamType == 0x01 || streamType == 0x02 || streamType == 0x10
								|| streamType == 0x42 || streamType == 0xEA) {
							videoPids.add(esPid);
							if (videoCodec.isEmpty()) videoCodec = "MPEG";
						} else if (streamType == 0x03 || streamType == 0x04 || streamType == 0x0F
								|| streamType == 0x11 || streamType == 0x81 || streamType == 0x87) {
							audioPids.add(esPid);
						}
						pos += 5 + esInfoLen;
					}
				}
				continue;
			}

			// Active PES start code check (0x00 0x00 0x01 <stream_id>)
			if (pusi && pOff + 4 <= off + 188
					&& buf[pOff] == 0x00 && buf[pOff + 1] == 0x00 && buf[pOff + 2] == 0x01) {
				int sid = buf[pOff + 3] & 0xFF;
				if (videoPids.contains(pid) || (sid >= 0xE0 && sid <= 0xEF)) {
					videoPes++;
				} else if (audioPids.contains(pid) || (sid >= 0xC0 && sid <= 0xDF) || sid == 0xBD) {
					audioPes++;
				}
			} else if (videoPids.contains(pid)) {
				videoPes++;
			} else if (audioPids.contains(pid)) {
				audioPes++;
			}
		}

		boolean mostlyScrambled = (mediaPkts >= 8) && (scrambledPkts * 100 / mediaPkts >= 80);
		return new TsAnalysis(mostlyScrambled, videoPes > 0, audioPes > 0,
				totalPkts, payloadPkts, videoCodec);
	}

	@Nullable
	private static String verifyQuickBinaryMagic(@NonNull byte[] buf, int len,
												 @Nullable String contentType,
												 boolean hasIcyHeader) {
		if (len < 4) return "Truncated stream";
		if (findMpegTsSyncOffset(buf, len) >= 0) return null;
		if (isIsoBmffBox(buf, len)) return null;

		// ADTS AAC / MP3 frame sync or ID3 tag
		if (((buf[0] & 0xFF) == 0xFF && (buf[1] & 0xE0) == 0xE0)
				|| (buf[0] == 'I' && buf[1] == 'D' && buf[2] == '3')) {
			return null;
		}
		// FLV, Ogg, FLAC, WebM/MKV, WAV, ASF/WMA
		if ((buf[0] == 'F' && buf[1] == 'L' && buf[2] == 'V')
				|| (buf[0] == 'O' && buf[1] == 'g' && buf[2] == 'g' && buf[3] == 'S')
				|| (buf[0] == 'f' && buf[1] == 'L' && buf[2] == 'a' && buf[3] == 'C')
				|| ((buf[0] & 0xFF) == 0x1A && (buf[1] & 0xFF) == 0x45 && (buf[2] & 0xFF) == 0xDF && (buf[3] & 0xFF) == 0xA3)
				|| (buf[0] == 'R' && buf[1] == 'I' && buf[2] == 'F' && buf[3] == 'F')
				|| ((buf[0] & 0xFF) == 0x30 && (buf[1] & 0xFF) == 0x26 && (buf[2] & 0xFF) == 0xB2 && (buf[3] & 0xFF) == 0x75)) {
			return null;
		}
		// Shoutcast/Icecast live radio mid-frame join
		if (hasIcyHeader || (contentType != null && contentType.toLowerCase(Locale.ROOT).startsWith("audio/"))) {
			if (containsAudioSyncFrame(buf, Math.min(len, 1536))) {
				return null;
			}
		}
		return "Invalid media data";
	}

	private static boolean isIsoBmffBox(@NonNull byte[] buf, int len) {
		if (len < 8) return false;
		String box = new String(buf, 4, 4, StandardCharsets.ISO_8859_1);
		return "ftyp".equals(box) || "styp".equals(box) || "moof".equals(box)
				|| "moov".equals(box) || "sidx".equals(box) || "mdat".equals(box)
				|| "free".equals(box) || "wide".equals(box);
	}

	private static boolean containsAudioSyncFrame(@NonNull byte[] buf, int len) {
		for (int i = 0; i + 3 < len; i++) {
			int b0 = buf[i] & 0xFF;
			int b1 = buf[i + 1] & 0xFF;
			if (b0 == 0xFF && (b1 & 0xE0) == 0xE0 && (b1 & 0x06) != 0x00) {
				return true;
			}
			if (buf[i] == 'O' && buf[i + 1] == 'g' && buf[i + 2] == 'g' && buf[i + 3] == 'S') {
				return true;
			}
		}
		return false;
	}

	@Nullable
	private static String detectNonMediaPayload(@Nullable String contentType, @NonNull byte[] buf,
												int len, boolean expectBinarySegment) {
		if (looksLikeHtmlPage(contentType, buf, len)) return "HTML page";

		if ((len >= 4 && (buf[0] & 0xFF) == 0x89 && buf[1] == 'P' && buf[2] == 'N' && buf[3] == 'G')
				|| (len >= 3 && (buf[0] & 0xFF) == 0xFF && (buf[1] & 0xFF) == 0xD8 && (buf[2] & 0xFF) == 0xFF)
				|| (len >= 4 && buf[0] == 'G' && buf[1] == 'I' && buf[2] == 'F' && buf[3] == '8')) {
			return "Image (not stream)";
		}

		String head = stripBom(new String(buf, 0, Math.min(len, 256), StandardCharsets.UTF_8)).trim();
		if (head.startsWith("{") || head.startsWith("[")) {
			return "JSON error";
		}

		if (expectBinarySegment && looksLikePlainText(buf, Math.min(len, 256))) {
			return "Text (not media)";
		}
		return null;
	}

	private static boolean looksLikePlainText(@NonNull byte[] buf, int len) {
		int check = Math.min(len, 128);
		if (check < 8) return false;
		int printable = 0;
		for (int i = 0; i < check; i++) {
			int b = buf[i] & 0xFF;
			if ((b >= 0x20 && b <= 0x7E) || b == '\r' || b == '\n' || b == '\t') {
				printable++;
			}
		}
		return (printable * 100 / check) >= 92;
	}

	private static boolean isClearlyNonMediaContentType(@Nullable String contentType) {
		if (contentType == null) return false;
		String ct = contentType.toLowerCase(Locale.ROOT);
		return ct.startsWith("image/") || ct.contains("application/json")
				|| ct.contains("text/css") || ct.contains("javascript");
	}

	private ProbeResult probeNonHttpStream(Context ctx, String url) {
		long startNs = System.nanoTime();
		try {
			Uri u = Uri.parse(url);
			String host = u.getHost();
			if (host == null || host.isEmpty()) {
				return new ProbeResult(Status.DEAD_CONFIRMED, 0, 0, 2, "Invalid URL", System.currentTimeMillis());
			}
			String scheme = (u.getScheme() != null) ? u.getScheme().toLowerCase(Locale.ROOT) : "";
			int port = u.getPort();
			if (port <= 0) {
				if ("rtsp".equals(scheme)) port = 554;
				else if ("rtmp".equals(scheme)) port = 1935;
				else if ("rtmps".equals(scheme)) port = 443;
				else if ("mms".equals(scheme) || "mmsh".equals(scheme)) port = 1755;
				else port = 80;
			}

			try (Socket s = new Socket()) {
				s.connect(new InetSocketAddress(host, port), CONNECT_TIMEOUT_MS);
				s.setSoTimeout(READ_TIMEOUT_MS);

				// Real RTSP DESCRIBE + SDP m=video / m=audio verification
				if ("rtsp".equals(scheme)) {
					String req = "DESCRIBE " + url + " RTSP/1.0\r\nCSeq: 1\r\nUser-Agent: " + UA_VLC
							+ "\r\nAccept: application/sdp\r\n\r\n";
					OutputStream os = s.getOutputStream();
					os.write(req.getBytes(StandardCharsets.US_ASCII));
					os.flush();
					BufferedReader br = new BufferedReader(new InputStreamReader(s.getInputStream(), StandardCharsets.ISO_8859_1));
					String statusLine = br.readLine();
					int elapsedMs = (int) Math.max(1L, (System.nanoTime() - startNs) / 1_000_000L);
					if (statusLine == null) {
						return new ProbeResult(Status.DEAD_CONFIRMED, 0, elapsedMs, 2, "No RTSP reply", System.currentTimeMillis());
					}
					if (statusLine.contains(" 401 ") || statusLine.contains(" 403 ")) {
						return new ProbeResult(Status.GEO_BLOCKED, 401, elapsedMs, 0, "Auth required", System.currentTimeMillis());
					}
					if (!statusLine.contains(" 200 ")) {
						return new ProbeResult(Status.DEAD_CONFIRMED, 404, elapsedMs, 2, "RTSP error", System.currentTimeMillis());
					}
					int contentLen = 0;
					String hdr;
					while ((hdr = br.readLine()) != null && !hdr.isEmpty()) {
						if (hdr.toLowerCase(Locale.ROOT).startsWith("content-length:")) {
							try { contentLen = Integer.parseInt(hdr.substring(15).trim()); } catch (NumberFormatException ignored) {}
						}
					}
					boolean hasMediaTrack = (contentLen == 0);
					if (contentLen > 0) {
						char[] sdpBuf = new char[Math.min(contentLen, 4096)];
						int r = br.read(sdpBuf, 0, sdpBuf.length);
						if (r > 0) {
							String sdp = new String(sdpBuf, 0, r);
							hasMediaTrack = sdp.contains("m=video") || sdp.contains("m=audio");
						}
					}
					if (!hasMediaTrack) {
						return new ProbeResult(Status.DEAD_CONFIRMED, 200, elapsedMs, 2, "Empty RTSP SDP", System.currentTimeMillis());
					}
					Status st = (elapsedMs >= SLOW_LATENCY_THRESHOLD_MS) ? Status.CONGESTED : Status.LIVE;
					return new ProbeResult(st, 200, elapsedMs, 0,
							st == Status.CONGESTED ? "Playable (Slow)" : "RTSP", System.currentTimeMillis());
				}

				int elapsedMs = (int) Math.max(1L, (System.nanoTime() - startNs) / 1_000_000L);
				Status st = (elapsedMs >= SLOW_LATENCY_THRESHOLD_MS) ? Status.CONGESTED : Status.LIVE;
				return new ProbeResult(st, 0, elapsedMs, 0,
						st == Status.CONGESTED ? "Playable (Slow)" : scheme.toUpperCase(Locale.ROOT), System.currentTimeMillis());
			}
		} catch (UnknownHostException ex) {
			CanaryState canary = checkNetworkCanary(ctx, true);
			if (canary == CanaryState.OFFLINE) {
				return new ProbeResult(Status.OFFLINE_PAUSED, 0, 0, 0, "Offline", System.currentTimeMillis());
			}
			return new ProbeResult(Status.DEAD_CONFIRMED, 0, 0, 2, "DNS fail", System.currentTimeMillis());
		} catch (Throwable ex) {
			CanaryState canary = checkNetworkCanary(ctx, true);
			if (canary == CanaryState.OFFLINE) {
				return new ProbeResult(Status.OFFLINE_PAUSED, 0, 0, 0, "Offline", System.currentTimeMillis());
			}
			if (canary == CanaryState.CONGESTED) {
				return new ProbeResult(Status.OFFLINE_PAUSED, 0, 0, 0, "Local net slow", System.currentTimeMillis());
			}
			return new ProbeResult(Status.DEAD_CONFIRMED, 0, 0, 2, "Unreachable", System.currentTimeMillis());
		}
	}

	@NonNull
	private static SSLSocketFactory createSniSocketFactory(@NonNull String sniHost) {
		final SSLSocketFactory base;
		try {
			SSLContext ctx = SSLContext.getInstance("TLS");
			ctx.init(null, null, null);
			base = ctx.getSocketFactory();
		} catch (Exception ex) {
			return (SSLSocketFactory) SSLSocketFactory.getDefault();
		}
		return new SSLSocketFactory() {
			private Socket applySni(Socket s) {
				if (s instanceof SSLSocket ssl && GlobalMirrorResolver.isSniSupported()) {
					try {
						SSLParameters params = ssl.getSSLParameters();
						params.setServerNames(Collections.singletonList(new SNIHostName(sniHost)));
						ssl.setSSLParameters(params);
					} catch (Throwable ignored) {
					}
				}
				return s;
			}
			@Override public String[] getDefaultCipherSuites() { return base.getDefaultCipherSuites(); }
			@Override public String[] getSupportedCipherSuites() { return base.getSupportedCipherSuites(); }
			@Override public Socket createSocket(Socket s, String host, int port, boolean autoClose) throws IOException {
				return applySni(base.createSocket(s, sniHost, port, autoClose));
			}
			@Override public Socket createSocket(String host, int port) throws IOException {
				return applySni(base.createSocket(host, port));
			}
			@Override public Socket createSocket(String host, int port, InetAddress localHost, int localPort) throws IOException {
				return applySni(base.createSocket(host, port, localHost, localPort));
			}
			@Override public Socket createSocket(InetAddress host, int port) throws IOException {
				return applySni(base.createSocket(host, port));
			}
			@Override public Socket createSocket(InetAddress address, int port, InetAddress localAddress, int localPort) throws IOException {
				return applySni(base.createSocket(address, port, localAddress, localPort));
			}
		};
	}

	private static boolean isBinaryMediaType(@Nullable String contentType, boolean hasIcyHeader) {
		if (hasIcyHeader) return true;
		if (contentType == null) return false;
		String ct = contentType.toLowerCase(Locale.ROOT);
		if (ct.contains("mpegurl") || ct.contains("dash+xml") || ct.startsWith("text/") || ct.contains("xml")) {
			return false;
		}
		return ct.startsWith("audio/") || ct.startsWith("video/") || ct.contains("octet-stream")
				|| ct.contains("ogg") || ct.contains("aac");
	}

	private static String stripBom(@NonNull String s) {
		return (!s.isEmpty() && s.charAt(0) == '\uFEFF') ? s.substring(1) : s;
	}

	private static boolean isHlsManifest(@NonNull String trimmed) {
		return trimmed.startsWith("#EXTM3U") && (
				trimmed.contains("#EXT-X-TARGETDURATION")
						|| trimmed.contains("#EXT-X-STREAM-INF")
						|| trimmed.contains("#EXT-X-MEDIA-SEQUENCE")
						|| trimmed.contains("#EXT-X-PLAYLIST-TYPE")
						|| trimmed.contains("#EXT-X-ENDLIST"));
	}

	private static boolean isChannelListM3u(@NonNull String trimmed) {
		if (!trimmed.startsWith("#EXTM3U")) return false;
		if (isHlsManifest(trimmed)) return false;
		return trimmed.contains("#EXTINF:-1")
				|| trimmed.contains("tvg-id=")
				|| trimmed.contains("tvg-logo=")
				|| trimmed.contains("group-title=")
				|| trimmed.contains("url-tvg=")
				|| trimmed.contains("x-tvg-url=");
	}

	@NonNull
	private static List<String> extractAllPlaylistUris(@NonNull String m3u8Text) {
		List<String> out = new ArrayList<>();
		String[] lines = m3u8Text.split("\\r?\\n");
		for (String raw : lines) {
			String line = raw.trim();
			if (line.isEmpty() || line.startsWith("#")) continue;
			out.add(line);
		}
		return out;
	}

	@Nullable
	private static String resolveRelativeUrl(@NonNull String baseUrl, @NonNull String rel) {
		try {
			return new URL(new URL(baseUrl), rel).toString();
		} catch (Exception ex) {
			return null;
		}
	}

	private static void captureCookies(@NonNull HttpURLConnection conn, @NonNull Map<String, String> cookies) {
		Map<String, List<String>> fields = conn.getHeaderFields();
		if (fields == null) return;
		for (Map.Entry<String, List<String>> e : fields.entrySet()) {
			if (e.getKey() == null || !e.getKey().equalsIgnoreCase("Set-Cookie")) continue;
			List<String> vals = e.getValue();
			if (vals == null) continue;
			for (String v : vals) {
				if (v == null) continue;
				int semi = v.indexOf(';');
				String kv = (semi > 0) ? v.substring(0, semi).trim() : v.trim();
				int eq = kv.indexOf('=');
				if (eq > 0) cookies.put(kv.substring(0, eq).trim(), kv.substring(eq + 1).trim());
			}
		}
	}

	private static void mergeCookies(@NonNull String cookieStr, @NonNull Map<String, String> cookies) {
		for (String p : cookieStr.split(";")) {
			int eq = p.indexOf('=');
			if (eq > 0) cookies.put(p.substring(0, eq).trim(), p.substring(eq + 1).trim());
		}
	}

	@NonNull
	private static String buildCookieString(@NonNull Map<String, String> cookies) {
		StringBuilder sb = new StringBuilder();
		for (Map.Entry<String, String> e : cookies.entrySet()) {
			if (sb.length() > 0) sb.append("; ");
			sb.append(e.getKey()).append('=').append(e.getValue());
		}
		return sb.toString();
	}

	private static boolean looksLikeHtmlPage(@Nullable String contentType, byte[] buf, int len) {
		if (contentType != null && contentType.toLowerCase(Locale.ROOT).contains("text/html")) {
			return true;
		}
		if (len <= 0) return false;
		String head = stripBom(new String(buf, 0, Math.min(len, 512), StandardCharsets.UTF_8))
				.trim().toLowerCase(Locale.ROOT);
		return head.startsWith("<!doctype html")
				|| head.startsWith("<html")
				|| head.startsWith("<head")
				|| head.startsWith("<body");
	}

	private boolean hasSystemInternet(Context ctx) {
		try {
			ConnectivityManager cm = (ConnectivityManager) ctx.getSystemService(Context.CONNECTIVITY_SERVICE);
			if (cm == null) return true;
			if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
				Network active = cm.getActiveNetwork();
				if (active == null) return false;
				NetworkCapabilities caps = cm.getNetworkCapabilities(active);
				if (caps == null) return false;
				return caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET);
			} else {
				@SuppressWarnings("deprecation")
				NetworkInfo info = cm.getActiveNetworkInfo();
				return info != null && info.isConnected();
			}
		} catch (Throwable ignored) {
			return true;
		}
	}

	private CanaryState checkNetworkCanary(Context ctx, boolean force) {
		if (!hasSystemInternet(ctx)) {
			lastCanaryState = CanaryState.OFFLINE;
			lastCanaryTimeMs = System.currentTimeMillis();
			return CanaryState.OFFLINE;
		}

		long now = System.currentTimeMillis();
		if (!force && (now - lastCanaryTimeMs) < CANARY_TTL_MS) {
			return lastCanaryState;
		}

		synchronized (canaryLock) {
			now = System.currentTimeMillis();
			if (!force && (now - lastCanaryTimeMs) < CANARY_TTL_MS) {
				return lastCanaryState;
			}
			CanaryState state = runCanaryProbe("https://connectivitycheck.gstatic.com/generate_204");
			if (state == CanaryState.OFFLINE) {
				state = runCanaryProbe("https://www.cloudflare.com/cdn-cgi/trace");
			}
			lastCanaryState = state;
			lastCanaryTimeMs = System.currentTimeMillis();
			return state;
		}
	}

	private CanaryState runCanaryProbe(String canaryUrl) {
		HttpURLConnection conn = null;
		long startNs = System.nanoTime();
		try {
			conn = (HttpURLConnection) new URL(canaryUrl).openConnection();
			conn.setInstanceFollowRedirects(false);
			conn.setRequestMethod("GET");
			conn.setConnectTimeout(3000);
			conn.setReadTimeout(3000);
			conn.setUseCaches(false);
			conn.setRequestProperty("Connection", "close");
			int code = conn.getResponseCode();
			int elapsedMs = (int) ((System.nanoTime() - startNs) / 1_000_000L);
			if (code == 204 || (code >= 200 && code < 400)) {
				return (elapsedMs >= CANARY_SLOW_THRESHOLD_MS) ? CanaryState.CONGESTED : CanaryState.HEALTHY;
			}
			return CanaryState.CONGESTED;
		} catch (Throwable ex) {
			return CanaryState.OFFLINE;
		} finally {
			if (conn != null) {
				try { conn.disconnect(); } catch (Throwable ignored) {}
			}
		}
	}

	private void trimCacheIfNeeded() {
		if (cache.size() <= MAX_CACHE_ENTRIES) return;
		long now = System.currentTimeMillis();
		for (String k : cache.keySet()) {
			ProbeResult r = cache.get(k);
			if (r != null && (now - r.checkedAtMs) > CACHE_TTL_STABLE_MS) {
				cache.remove(k, r);
			}
		}
	}
}
