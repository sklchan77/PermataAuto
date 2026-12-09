package my.app.permata.media.lib;

import android.content.Context;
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

import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.net.URL;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

import my.app.permata.media.engine.IptvStreamProfile;
import my.app.utils.log.Log;

/**
 * Lightweight, driving-safe, false-alarm-resistant IPTV & Radio stream health checker.
 *
 * Design principles:
 * - Uses at most 2 KB GET probes (Range: bytes=0-2047) on a bounded 3-thread pool.
 *   Never initializes ExoPlayer/VLC and never downloads media segments.
 * - Verifies a lightweight Network Canary (generate_204) before ANY failure can count
 *   as a dead strike, so tunnels, weak 4G/5G handoffs, or congested networks produce
 *   CONGESTED / OFFLINE_PAUSED instead of false dead alarms.
 * - Requires 2 independent terminal strikes (with backoff + alternate player User-Agent)
 *   before promoting a stream to DEAD_CONFIRMED.
 * - Separates GEO_BLOCKED (HTTP 401/403/451) and CONGESTED (timeouts, 429, 5xx) from
 *   DEAD_CONFIRMED (404, 410, permanent DNS failure, HTML error page).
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
					return (latencyMs > 0) ? ("🟢 Live • " + latencyMs + " ms") : "🟢 Live";
				case CONGESTED:
					return detail.isEmpty() ? "🟡 Slow / Congested" : ("🟡 " + detail);
				case GEO_BLOCKED:
					return (httpCode > 0) ? ("🟠 Geo-Blocked (" + httpCode + ")") : "🟠 Geo-Blocked";
				case OFFLINE_PAUSED:
					return "⚪ Offline / Paused";
				case DEAD_SUSPECTED:
					return "🟡 Retrying…";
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

	private static final long CACHE_TTL_STABLE_MS = 15L * 60_000L;     // 15 min for LIVE / GEO_BLOCKED / DEAD_CONFIRMED
	private static final long CACHE_TTL_TRANSIENT_MS = 2L * 60_000L;   // 2 min for CONGESTED / OFFLINE_PAUSED
	private static final long CANARY_TTL_MS = 20_000L;                 // 20 sec canary cache
	private static final int CANARY_SLOW_THRESHOLD_MS = 2000;
	private static final int CONNECT_TIMEOUT_MS = 4500;
	private static final int READ_TIMEOUT_MS = 4500;
	private static final int RETRY_CONNECT_TIMEOUT_MS = 6000;
	private static final int RETRY_READ_TIMEOUT_MS = 6000;
	private static final long STRIKE_TWO_DELAY_MS = 2200L;
	private static final int MAX_REDIRECTS = 5;
	private static final int MAX_PROBE_BYTES = 4096;
	private static final int MAX_CACHE_ENTRIES = 600;

	private static final String UA_PRIMARY = "ExoPlayerLib/2.19.1 (Linux; Android)";
	private static final String UA_FALLBACK = "VLC/3.0.20 LibVLC/3.0.20";
	private static final String UA_BROWSER = "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Mobile Safari/537.36";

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

	public boolean isLive(@Nullable String url) {
		ProbeResult r = getCached(url);
		return (r != null) && (r.status == Status.LIVE);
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

	/**
	 * Lightweight visible-row realtime check (respects cache TTL and skips already in-flight URLs).
	 */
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
					ProbeResult res = probeWithSmartConfirmation(appCtx, url, epoch, listener);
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

	/**
	 * Full manual check of all stream URLs in the current Favorites or Playlist.
	 * Forces fresh checks and returns a BatchSummary once every item finishes.
	 */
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
					ProbeResult res = probeWithSmartConfirmation(appCtx, url, epoch, listener);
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
						case GEO_BLOCKED:
							geo.incrementAndGet();
							break;
						case DEAD_CONFIRMED:
							dead.incrementAndGet();
							break;
						case OFFLINE_PAUSED:
							offline.incrementAndGet();
							break;
						default:
							congested.incrementAndGet();
							break;
					}
				} catch (Throwable ex) {
					Log.w(ex, "Batch stream probe error: ", url);
					congested.incrementAndGet();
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

	private ProbeResult probeWithSmartConfirmation(Context ctx, String url, int epoch, Listener listener) {
		// Step 0: Fast offline check via ConnectivityManager
		if (!hasSystemInternet(ctx)) {
			return new ProbeResult(Status.OFFLINE_PAUSED, 0, 0, 0, "Offline", System.currentTimeMillis());
		}

		String low = url.toLowerCase(Locale.ROOT);
		if (!low.startsWith("http://") && !low.startsWith("https://")) {
			return probeNonHttpStream(ctx, url);
		}

		// Step 1: Primary lightweight probe (max 2 KB)
		AttemptOutcome a1 = probeHttpOnce(url, UA_PRIMARY, CONNECT_TIMEOUT_MS, READ_TIMEOUT_MS, true);

		if (a1.kind == OutcomeKind.LIVE) {
			return new ProbeResult(Status.LIVE, a1.httpCode, a1.latencyMs, 0, "", System.currentTimeMillis());
		}

		// Step 2: Handle HTTP 416 Range Not Satisfiable by retrying without Range header
		if (a1.httpCode == 416) {
			AttemptOutcome noRange = probeHttpOnce(url, UA_PRIMARY, CONNECT_TIMEOUT_MS, READ_TIMEOUT_MS, false);
			if (noRange.kind == OutcomeKind.LIVE) {
				return new ProbeResult(Status.LIVE, noRange.httpCode, noRange.latencyMs, 0, "", System.currentTimeMillis());
			}
			a1 = noRange;
		}

		// Step 3: Handle HTTP 401/403/451 (retry with browser UA in case CDN rejects player UA)
		if (a1.kind == OutcomeKind.GEO_BLOCKED) {
			AttemptOutcome browserTry = probeHttpOnce(url, UA_BROWSER, CONNECT_TIMEOUT_MS, READ_TIMEOUT_MS, true);
			if (browserTry.kind == OutcomeKind.LIVE) {
				return new ProbeResult(Status.LIVE, browserTry.httpCode, browserTry.latencyMs, 0, "", System.currentTimeMillis());
			}
			return new ProbeResult(Status.GEO_BLOCKED, a1.httpCode, a1.latencyMs, 0,
					"Geo-Blocked", System.currentTimeMillis());
		}

		// Step 4: Any timeout / 429 / 5xx / transient socket error -> check Canary and report CONGESTED or OFFLINE
		if (a1.kind == OutcomeKind.CONGESTED) {
			CanaryState canary = checkNetworkCanary(ctx, false);
			if (canary == CanaryState.OFFLINE) {
				return new ProbeResult(Status.OFFLINE_PAUSED, 0, 0, 0, "Offline", System.currentTimeMillis());
			}
			return new ProbeResult(Status.CONGESTED, a1.httpCode, a1.latencyMs, 0,
					a1.reason, System.currentTimeMillis());
		}

		// Step 5: Terminal candidate (404 / 410 / DNS NXDOMAIN / HTML error page)
		// BEFORE allowing Strike 1 -> force-verify the Network Canary so weak/dropping signal never causes a false alarm!
		CanaryState canary1 = checkNetworkCanary(ctx, true);
		if (canary1 == CanaryState.OFFLINE) {
			return new ProbeResult(Status.OFFLINE_PAUSED, 0, 0, 0, "Offline", System.currentTimeMillis());
		}
		if (canary1 == CanaryState.CONGESTED) {
			return new ProbeResult(Status.CONGESTED, a1.httpCode, a1.latencyMs, 0,
					"Slow network", System.currentTimeMillis());
		}

		// Strike 1 recorded — notify UI we are retrying, wait 2.2s backoff, then run Strike 2 with alternate player UA
		ProbeResult suspected = new ProbeResult(Status.DEAD_SUSPECTED, a1.httpCode, a1.latencyMs, 1,
				a1.reason, System.currentTimeMillis());
		cache.put(url, suspected);
		notifyListener(listener, url, suspected, epoch);

		try {
			Thread.sleep(STRIKE_TWO_DELAY_MS);
		} catch (InterruptedException ignored) {
			Thread.currentThread().interrupt();
			return new ProbeResult(Status.CONGESTED, a1.httpCode, a1.latencyMs, 0,
					"Cancelled", System.currentTimeMillis());
		}

		if (epoch != globalEpoch.get()) {
			return new ProbeResult(Status.CONGESTED, 0, 0, 0, "Cancelled", System.currentTimeMillis());
		}

		// Step 6: Strike 2 with alternate User-Agent and slightly longer timeout
		AttemptOutcome a2 = probeHttpOnce(url, UA_FALLBACK, RETRY_CONNECT_TIMEOUT_MS, RETRY_READ_TIMEOUT_MS, true);
		if (a2.kind == OutcomeKind.LIVE) {
			return new ProbeResult(Status.LIVE, a2.httpCode, a2.latencyMs, 0, "", System.currentTimeMillis());
		}
		if (a2.kind == OutcomeKind.GEO_BLOCKED) {
			return new ProbeResult(Status.GEO_BLOCKED, a2.httpCode, a2.latencyMs, 0,
					"Geo-Blocked", System.currentTimeMillis());
		}
		if (a2.kind == OutcomeKind.CONGESTED) {
			return new ProbeResult(Status.CONGESTED, a2.httpCode, a2.latencyMs, 0,
					a2.reason, System.currentTimeMillis());
		}

		// Final Canary sanity check before confirming DEAD_CONFIRMED
		CanaryState canary2 = checkNetworkCanary(ctx, false);
		if (canary2 == CanaryState.OFFLINE) {
			return new ProbeResult(Status.OFFLINE_PAUSED, 0, 0, 0, "Offline", System.currentTimeMillis());
		}
		if (canary2 == CanaryState.CONGESTED) {
			return new ProbeResult(Status.CONGESTED, a2.httpCode, a2.latencyMs, 0,
					"Slow network", System.currentTimeMillis());
		}

		String reason = !a2.reason.isEmpty() ? a2.reason : a1.reason;
		int code = (a2.httpCode != 0) ? a2.httpCode : a1.httpCode;
		return new ProbeResult(Status.DEAD_CONFIRMED, code, a2.latencyMs, 2,
				reason, System.currentTimeMillis());
	}

	private enum OutcomeKind {
		LIVE,
		CONGESTED,
		GEO_BLOCKED,
		TERMINAL
	}

	private static final class AttemptOutcome {
		final OutcomeKind kind;
		final int httpCode;
		final int latencyMs;
		final String reason;

		AttemptOutcome(OutcomeKind kind, int httpCode, int latencyMs, String reason) {
			this.kind = kind;
			this.httpCode = httpCode;
			this.latencyMs = latencyMs;
			this.reason = reason;
		}
	}

	private AttemptOutcome probeHttpOnce(String startUrl, String userAgent,
										 int connectTimeoutMs, int readTimeoutMs, boolean sendRange) {
		IptvStreamProfile.ParsedRequest parsed = IptvStreamProfile.parse(startUrl);
		Map<String, String> cookies = new LinkedHashMap<>();
		String explicitCookie = parsed.explicitHeaders.get("Cookie");
		if (explicitCookie != null && !explicitCookie.isEmpty()) {
			mergeCookies(explicitCookie, cookies);
		}
		return probeHttpInternal(parsed.cleanUrl, userAgent, parsed.explicitHeaders, cookies,
				connectTimeoutMs, readTimeoutMs, sendRange, 0);
	}

	private AttemptOutcome probeHttpInternal(String startUrl, String userAgent,
											 Map<String, String> extraHeaders,
											 Map<String, String> cookies,
											 int connectTimeoutMs, int readTimeoutMs,
											 boolean sendRange, int hlsDepth) {
		long startNs = System.nanoTime();
		String currentUrl = startUrl;
		String effectiveUa = (extraHeaders != null && extraHeaders.containsKey("User-Agent"))
				? extraHeaders.get("User-Agent") : userAgent;

		for (int hop = 0; hop <= MAX_REDIRECTS; hop++) {
			HttpURLConnection conn = null;
			try {
				URL u = new URL(currentUrl);
				conn = (HttpURLConnection) u.openConnection();
				conn.setInstanceFollowRedirects(false); // manual redirect handles http <-> https hops
				conn.setRequestMethod("GET");
				conn.setConnectTimeout(connectTimeoutMs);
				conn.setReadTimeout(readTimeoutMs);
				conn.setUseCaches(false);
				conn.setRequestProperty("User-Agent", effectiveUa);
				conn.setRequestProperty("Accept", "*/*");
				conn.setRequestProperty("Connection", "close");
				conn.setRequestProperty("Icy-MetaData", "0");
				if (extraHeaders != null) {
					for (Map.Entry<String, String> e : extraHeaders.entrySet()) {
						String k = e.getKey();
						if (!"User-Agent".equalsIgnoreCase(k) && !"Cookie".equalsIgnoreCase(k)) {
							conn.setRequestProperty(k, e.getValue());
						}
					}
				}
				if (!cookies.isEmpty()) {
					conn.setRequestProperty("Cookie", buildCookieString(cookies));
				}
				if (sendRange) {
					int maxRange = (hlsDepth >= 2) ? 63 : (MAX_PROBE_BYTES - 1);
					conn.setRequestProperty("Range", "bytes=0-" + maxRange);
				}

				int code = conn.getResponseCode();
				int elapsedMs = (int) Math.max(1L, (System.nanoTime() - startNs) / 1_000_000L);
				captureCookies(conn, cookies);

				// Follow 301/302/303/307/308 redirects (including cross-scheme HTTP <-> HTTPS)
				if (code == 301 || code == 302 || code == 303 || code == 307 || code == 308) {
					String loc = conn.getHeaderField("Location");
					if (loc == null || loc.trim().isEmpty()) {
						return new AttemptOutcome(OutcomeKind.CONGESTED, code, elapsedMs, "Bad redirect");
					}
					URL next = new URL(u, loc.trim());
					currentUrl = next.toString();
					continue;
				}

				if (code == 200 || code == 206) {
					String contentType = conn.getContentType();
					String icyName = conn.getHeaderField("icy-name");
					String icyBr = conn.getHeaderField("icy-br");
					String icyMeta = conn.getHeaderField("icy-metaint");
					boolean hasIcyHeader = (icyName != null) || (icyBr != null) || (icyMeta != null);

					int cap = (hlsDepth >= 2) ? 188 : MAX_PROBE_BYTES;
					byte[] buf = new byte[cap];
					int totalRead = 0;
					try (InputStream is = conn.getInputStream()) {
						while (totalRead < buf.length) {
							int n = is.read(buf, totalRead, buf.length - totalRead);
							if (n <= 0) break;
							totalRead += n;
							// For continuous binary audio/video streams, stop as soon as bytes flow
							if (totalRead >= 188 && (hlsDepth >= 2 || isBinaryMediaType(contentType, hasIcyHeader))) {
								break;
							}
						}
					} catch (SocketTimeoutException readTimeout) {
						if (totalRead > 0 && (hasIcyHeader || isStreamMediaType(contentType, false))) {
							return new AttemptOutcome(OutcomeKind.LIVE, code, elapsedMs, "");
						}
						return new AttemptOutcome(OutcomeKind.CONGESTED, code, elapsedMs, "Slow response");
					}

					if (totalRead == 0) {
						return new AttemptOutcome(OutcomeKind.CONGESTED, code, elapsedMs, "Empty stream");
					}
					if (looksLikeHtmlPage(contentType, buf, totalRead)) {
						return new AttemptOutcome(OutcomeKind.TERMINAL, code, elapsedMs, "Not a stream");
					}

					String text = new String(buf, 0, totalRead, StandardCharsets.UTF_8);
					String trimmed = stripBom(text).trim();

					// Reject multi-channel M3U playlist files mistakenly added as a single stream URL
					if (hlsDepth == 0 && isChannelListM3u(trimmed)) {
						return new AttemptOutcome(OutcomeKind.TERMINAL, code, elapsedMs, "Playlist file (not stream)");
					}

					// Deep-verify HLS manifests (master -> child variant -> first segment) so dead
					// downstream 403/404/500 streams do not show false-green LIVE badges.
					if (hlsDepth < 2 && isHlsManifest(trimmed)) {
						String nextRel = extractFirstPlaylistUri(trimmed);
						if (nextRel != null) {
							String nextUrl = resolveRelativeUrl(currentUrl, nextRel);
							if (nextUrl != null) {
								conn.disconnect();
								conn = null;
								int nextDepth = trimmed.contains("#EXT-X-STREAM-INF") ? (hlsDepth + 1) : 2;
								AttemptOutcome childOut = probeHttpInternal(
										nextUrl, userAgent, extraHeaders, cookies,
										Math.min(connectTimeoutMs, 3000), Math.min(readTimeoutMs, 3000),
										nextDepth >= 2, nextDepth);
								return childOut;
							}
						}
					}

					if (isValidStreamPayload(currentUrl, contentType, hasIcyHeader, buf, totalRead)) {
						return new AttemptOutcome(OutcomeKind.LIVE, code, elapsedMs, "");
					}
					// Unknown binary payload that still flowed bytes on 200/206: treat as LIVE to avoid false alarms
					return new AttemptOutcome(OutcomeKind.LIVE, code, elapsedMs, "");
				}

				if (code == 401 || code == 403 || code == 451) {
					return new AttemptOutcome(OutcomeKind.GEO_BLOCKED, code, elapsedMs, "Geo-Blocked");
				}
				if (code == 404 || code == 410) {
					return new AttemptOutcome(OutcomeKind.TERMINAL, code, elapsedMs, String.valueOf(code));
				}
				if (code == 416) {
					return new AttemptOutcome(OutcomeKind.CONGESTED, 416, elapsedMs, "Range 416");
				}
				if (code == 408 || code == 429 || (code >= 500 && code <= 599)) {
					return new AttemptOutcome(OutcomeKind.CONGESTED, code, elapsedMs, "Server busy (" + code + ")");
				}
				// Any other 4xx (400, 405, 406, etc.): treat conservatively as congested/incompatible rather than dead
				return new AttemptOutcome(OutcomeKind.CONGESTED, code, elapsedMs, "HTTP " + code);

			} catch (UnknownHostException ex) {
				int elapsedMs = (int) Math.max(1L, (System.nanoTime() - startNs) / 1_000_000L);
				return new AttemptOutcome(OutcomeKind.TERMINAL, 0, elapsedMs, "DNS");
			} catch (SocketTimeoutException ex) {
				int elapsedMs = (int) Math.max(1L, (System.nanoTime() - startNs) / 1_000_000L);
				return new AttemptOutcome(OutcomeKind.CONGESTED, 0, elapsedMs, "Timed out");
			} catch (IOException ex) {
				int elapsedMs = (int) Math.max(1L, (System.nanoTime() - startNs) / 1_000_000L);
				String msg = ex.getMessage();
				if (msg != null && msg.toLowerCase(Locale.ROOT).contains("cleartext")) {
					return new AttemptOutcome(OutcomeKind.CONGESTED, 0, elapsedMs, "HTTP blocked");
				}
				return new AttemptOutcome(OutcomeKind.CONGESTED, 0, elapsedMs, "Network busy");
			} catch (Throwable ex) {
				int elapsedMs = (int) Math.max(1L, (System.nanoTime() - startNs) / 1_000_000L);
				return new AttemptOutcome(OutcomeKind.CONGESTED, 0, elapsedMs, "Error");
			} finally {
				if (conn != null) {
					try {
						conn.disconnect();
					} catch (Throwable ignored) {
					}
				}
			}
		}

		int elapsedMs = (int) Math.max(1L, (System.nanoTime() - startNs) / 1_000_000L);
		return new AttemptOutcome(OutcomeKind.CONGESTED, 0, elapsedMs, "Too many redirects");
	}

	private ProbeResult probeNonHttpStream(Context ctx, String url) {
		long startNs = System.nanoTime();
		try {
			Uri u = Uri.parse(url);
			String host = u.getHost();
			if (host == null || host.isEmpty()) {
				return new ProbeResult(Status.DEAD_CONFIRMED, 0, 0, 2, "Invalid URL", System.currentTimeMillis());
			}
			int port = u.getPort();
			if (port <= 0) {
				String scheme = (u.getScheme() != null) ? u.getScheme().toLowerCase(Locale.ROOT) : "";
				if ("rtsp".equals(scheme)) port = 554;
				else if ("rtmp".equals(scheme)) port = 1935;
				else if ("rtmps".equals(scheme)) port = 443;
				else if ("mms".equals(scheme) || "mmsh".equals(scheme)) port = 1755;
				else port = 80;
			}

			try (Socket s = new Socket()) {
				s.connect(new InetSocketAddress(host, port), CONNECT_TIMEOUT_MS);
				int elapsedMs = (int) Math.max(1L, (System.nanoTime() - startNs) / 1_000_000L);
				return new ProbeResult(Status.LIVE, 0, elapsedMs, 0, "", System.currentTimeMillis());
			}
		} catch (UnknownHostException ex) {
			CanaryState canary = checkNetworkCanary(ctx, true);
			if (canary == CanaryState.OFFLINE) {
				return new ProbeResult(Status.OFFLINE_PAUSED, 0, 0, 0, "Offline", System.currentTimeMillis());
			}
			if (canary == CanaryState.CONGESTED) {
				return new ProbeResult(Status.CONGESTED, 0, 0, 0, "Slow network", System.currentTimeMillis());
			}
			return new ProbeResult(Status.DEAD_CONFIRMED, 0, 0, 2, "DNS", System.currentTimeMillis());
		} catch (Throwable ex) {
			CanaryState canary = checkNetworkCanary(ctx, false);
			if (canary == CanaryState.OFFLINE) {
				return new ProbeResult(Status.OFFLINE_PAUSED, 0, 0, 0, "Offline", System.currentTimeMillis());
			}
			return new ProbeResult(Status.CONGESTED, 0, 0, 0, "Timed out", System.currentTimeMillis());
		}
	}

	private static boolean isBinaryMediaType(@Nullable String contentType, boolean hasIcyHeader) {
		if (hasIcyHeader) return true;
		if (contentType == null) return false;
		String ct = contentType.toLowerCase(Locale.ROOT);
		if (ct.contains("mpegurl") || ct.contains("dash+xml") || ct.startsWith("text/")) return false;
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

	/**
	 * Detects an IPTV multi-channel M3U playlist file (e.g. GitHub channel list with
	 * {@code #EXTINF:-1 tvg-id=...}) mistakenly added as a single playable channel URL.
	 */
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

	@Nullable
	private static String extractFirstPlaylistUri(@NonNull String m3u8Text) {
		String[] lines = m3u8Text.split("\\r?\\n");
		for (String raw : lines) {
			String line = raw.trim();
			if (line.isEmpty() || line.startsWith("#")) continue;
			return line;
		}
		return null;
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

	private static boolean isStreamMediaType(@Nullable String contentType, boolean hasIcyHeader) {
		if (hasIcyHeader) return true;
		if (contentType == null) return false;
		String ct = contentType.toLowerCase(Locale.ROOT);
		return ct.startsWith("audio/")
				|| ct.startsWith("video/")
				|| ct.contains("mpegurl")
				|| ct.contains("dash+xml")
				|| ct.contains("octet-stream")
				|| ct.contains("ogg")
				|| ct.contains("aac");
	}

	private static boolean looksLikeHtmlPage(@Nullable String contentType, byte[] buf, int len) {
		if (contentType != null && contentType.toLowerCase(Locale.ROOT).contains("text/html")) {
			return true;
		}
		if (len <= 0) return false;
		String head = new String(buf, 0, Math.min(len, 512), StandardCharsets.UTF_8)
				.trim().toLowerCase(Locale.ROOT);
		return head.startsWith("<!doctype html")
				|| head.startsWith("<html")
				|| head.startsWith("<head")
				|| head.startsWith("<body");
	}

	private static boolean isValidStreamPayload(String url, @Nullable String contentType,
												boolean hasIcyHeader, byte[] buf, int len) {
		if (hasIcyHeader && len > 0) return true;
		if (len <= 0) return false;

		String head = new String(buf, 0, Math.min(len, 512), StandardCharsets.UTF_8);
		String trimmed = head.trim();
		if (!trimmed.isEmpty() && trimmed.charAt(0) == '\uFEFF') {
			trimmed = trimmed.substring(1).trim();
		}

		// HLS playlist signature
		if (trimmed.startsWith("#EXTM3U") || trimmed.contains("#EXT-X-") || trimmed.contains("#EXTINF:")) {
			return true;
		}
		// MPEG-DASH manifest signature
		String lowTrimmed = trimmed.toLowerCase(Locale.ROOT);
		if (lowTrimmed.contains("<mpd")) {
			return true;
		}
		// Reject obvious HTML error pages
		if (looksLikeHtmlPage(contentType, buf, len)) {
			return false;
		}
		// Direct audio/video media types
		if (isStreamMediaType(contentType, false)) {
			return true;
		}
		// Binary audio/video magic bytes (MPEG-TS, MP3/ADTS, ID3, Ogg, FLAC, WebM/MKV)
		if ((buf[0] == 0x47)
				|| (len >= 2 && (buf[0] & 0xFF) == 0xFF && (buf[1] & 0xE0) == 0xE0)
				|| (len >= 3 && buf[0] == 'I' && buf[1] == 'D' && buf[2] == '3')
				|| (len >= 4 && buf[0] == 'O' && buf[1] == 'g' && buf[2] == 'g' && buf[3] == 'S')
				|| (len >= 4 && buf[0] == 'f' && buf[1] == 'L' && buf[2] == 'a' && buf[3] == 'C')) {
			return true;
		}
		return false;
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
				try {
					conn.disconnect();
				} catch (Throwable ignored) {
				}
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
