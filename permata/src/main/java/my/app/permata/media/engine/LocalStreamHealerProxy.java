package my.app.permata.media.engine;
// [PERMATA_VER] LSHP-v5.1 | 2026-12-13 | Phoenix IPv4 loopback IPTV healer, prewarm, DoH & hardware power saver

import android.content.Context;
import android.net.ConnectivityManager;
import android.net.Uri;
import android.os.BatteryManager;
import android.os.Build;
import android.os.SystemClock;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URL;
import javax.net.ssl.HttpsURLConnection;
import javax.net.ssl.SNIHostName;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import my.app.permata.PermataApplication;
import my.app.utils.log.Log;

/**
 * Autonomous In-Process Self-Healing Loopback Stream Proxy ("Phoenix Healer").
 *
 * Sits transparently on {@code 127.0.0.1:<ephemeral-port>} between the internet and
 * ExoPlayer / LibVLC to fix stream-level defects before the decoder ever sees them:
 * 1. Full Header & Cookie Preservation across cross-scheme redirects, child playlists,
 *    AES-128 keys, fMP4 init maps, and media segments (fixes LibVLC dropping cookies/Origin).
 * 2. HLS Manifest Sanitization: strips corrupt/lying {@code CODECS="..."} and
 *    {@code CLOSED-CAPTIONS=...} attributes on {@code #EXT-X-STREAM-INF} that trigger
 *    Media3 {@code SampleQueueMappingException} on Wowza/OSMF/broadcast streams.
 * 3. Background RAM Segment Prefetcher (16 MB bounded LRU + in-flight deduplication):
 *    pre-downloads upcoming live HLS segments in parallel so ExoPlayer and LibVLC receive
 *    segments in < 2 ms from localhost RAM, eliminating periodic international HLS pauses.
 * 4. Inline Auto-Healing: transparently retries dropped segments, heals 401/403/406/451 WAF
 *    blocks via {@link IptvStreamProfile#negotiate}, rotates multi-ISP mirrors & pins verified
 *    round-robin edge IPs, and auto-unwraps nested multi-channel M3U files.
 */
public final class LocalStreamHealerProxy {
	public static final String MODULE_VER = "LSHP-v5.1";

	static {
		// Pillar 6: Maximize HTTP/1.1 Keep-Alive connection pooling across consecutive segments
		try {
			System.setProperty("http.keepAlive", "true");
			System.setProperty("http.maxConnections", "16");
		} catch (Throwable ignored) {
		}
	}

	private static final LocalStreamHealerProxy INSTANCE = new LocalStreamHealerProxy();

	// Keep primary connect crisp (4.5s) so DoH + alt-IP + HTTP + Global Mirror healing completes
	// well inside ExoPlayer's 20s localhost read timeout without premature socket abort.
	private static final int CONNECT_TIMEOUT_MS = 4500;
	private static final int READ_TIMEOUT_MS = 9000;
	private static final int MAX_REDIRECTS = 6;
	private static final int MAX_MANIFEST_BYTES = 512 * 1024;
	private static final int MAX_PREFETCH_SEGMENT_BYTES = 16 * 1024 * 1024;
	private static final long MAX_CACHE_TOTAL_BYTES = 48L * 1024L * 1024L;
	private static final long SEGMENT_CACHE_TTL_MS = 60_000L;
	private static final long FRESH_PLAYLIST_SERVE_WINDOW_MS = 2200L;
	private static final long POLLER_IDLE_STOP_MS = 22_000L;
	private static final long SESSION_IDLE_TTL_MS = 10L * 60_000L;
	private static final long PREWARM_TTL_MS = 90_000L;
	private static final int MAX_ACTIVE_SESSIONS = 8;
	private static final int MAX_URLS_PER_SESSION = 512;
	private static final int MAX_CACHED_SNI_FACTORIES = 128;

	private static final Pattern QUOTED_URI_ATTR = Pattern.compile("URI=\"([^\"]+)\"");
	private static final Pattern CODECS_ATTR = Pattern.compile("(?:^|,)\\s*CODECS=\"[^\"]*\"");
	private static final Pattern CC_ATTR = Pattern.compile("(?:^|,)\\s*CLOSED-CAPTIONS=(?:\"[^\"]*\"|[^,\\s]+)");
	private static final Pattern TARGET_DURATION_TAG = Pattern.compile("#EXT-X-TARGETDURATION:(\\d+)");
	private static final Pattern MEDIA_SEQUENCE_TAG = Pattern.compile("#EXT-X-MEDIA-SEQUENCE:(\\d+)");
	private static final Pattern BANDWIDTH_ATTR = Pattern.compile("\\bBANDWIDTH=(\\d+)");
	private static final Pattern CODECS_VALUE_ATTR = Pattern.compile("\\bCODECS=\"([^\"]*)\"");
	private static final Pattern DASH_BASE_URL_TAG = Pattern.compile("(?is)<BaseURL([^>]*)>\\s*([^<]+?)\\s*</BaseURL>");
	private static final Pattern DASH_MPD_OPEN_TAG = Pattern.compile("(?is)(<MPD\\b[^>]*>)");

	private final Object serverLock = new Object();
	@Nullable private ServerSocket serverSocket;
	private volatile int port = -1;
	private volatile boolean running = false;

	private final ConcurrentHashMap<String, ProxySession> sessions = new ConcurrentHashMap<>();
	private final ConcurrentHashMap<String, VerifiedChildEntry> verifiedAvChildCache = new ConcurrentHashMap<>();
	private final ConcurrentHashMap<String, CompletableFuture<CachedPayload>> inFlightPrefetches =
			new ConcurrentHashMap<>();

	private final Object cacheLock = new Object();
	private final LinkedHashMap<String, CachedPayload> segmentCache = new LinkedHashMap<>(32, 0.75f, true);
	private long totalCachedBytes = 0L;

	// Non-blocking rejection (AbortPolicy caught in acceptLoop) prevents acceptThread deadlock under load
	private final ExecutorService requestPool = new ThreadPoolExecutor(
			4, 32, 30L, TimeUnit.SECONDS,
			new LinkedBlockingQueue<>(96),
			r -> {
				Thread t = new Thread(r, "Permata-HealerReq");
				t.setDaemon(true);
				return t;
			},
			new ThreadPoolExecutor.AbortPolicy());

	private final ExecutorService prefetchPool = Executors.newFixedThreadPool(4, r -> {
		Thread t = new Thread(r, "Permata-HealerPrefetch");
		t.setDaemon(true);
		t.setPriority(Thread.NORM_PRIORITY - 1);
		return t;
	});

	private final ScheduledExecutorService pollerScheduler = Executors.newScheduledThreadPool(2, r -> {
		Thread t = new Thread(r, "Permata-HealerPoller");
		t.setDaemon(true);
		t.setPriority(Thread.NORM_PRIORITY - 1);
		return t;
	});

	// Single low-priority background worker for predictive next-channel pre-warming (never competes with playback)
	private final ExecutorService prewarmExecutor = Executors.newSingleThreadExecutor(r -> {
		Thread t = new Thread(r, "Permata-HealerPrewarm");
		t.setDaemon(true);
		t.setPriority(Thread.MIN_PRIORITY + 1);
		return t;
	});

	private final Object prewarmLock = new Object();
	@Nullable private volatile ProxySession prewarmedSession;

	private static volatile SSLContext sharedTlsContext;
	private static final ConcurrentHashMap<String, SSLSocketFactory> SNI_SOCKET_FACTORIES = new ConcurrentHashMap<>();

	private LocalStreamHealerProxy() {
	}

	@NonNull
	public static LocalStreamHealerProxy getInstance() {
		return INSTANCE;
	}

	public static final class ProxySession {
		@NonNull public final String id;
		@NonNull public final Uri proxyUri;
		@NonNull public final Uri stitchUri;
		@NonNull public final String originalUrl;
		@Nullable public final String channelName;
		@Nullable public final String itemUserAgent;
		@NonNull public final List<String> siblingMirrors;
		public final boolean sanitizeManifest;
		public volatile boolean enablePrefetch;

		final Object healLock = new Object();
		volatile String activeMasterUrl;
		@NonNull volatile Map<String, String> activeHeaders;
		volatile int activeProfileIndex;
		volatile long lastHealUptimeMs;
		volatile boolean lastHealSucceeded;
		volatile boolean dohTried;
		volatile boolean mirrorHealTried;
		volatile boolean httpFallbackTried;
		volatile boolean upstreamDead;
		final ConcurrentHashMap<String, String> hostPinnedIp = new ConcurrentHashMap<>();
		final java.util.Set<String> failedPinnedIps = Collections.synchronizedSet(new java.util.HashSet<>());
		// Per-rendition live playlist state (supports demuxed Video + Audio + Subs simultaneously
		// without killing each other's background pollers or cross-cushioning playlists!)
		final ConcurrentHashMap<String, LivePlaylistTrack> liveTracks = new ConcurrentHashMap<>();
		@Nullable volatile byte[] prewarmedMasterBody;
		@Nullable volatile String prewarmedMasterContentType;
		volatile boolean prewarmedMasterIsLiveMedia;
		volatile long prewarmedAtMs;
		volatile boolean isPrewarmStandby;
		@Nullable volatile String lastError;
		volatile long lastAccessMs;
		volatile boolean closed;

		final Map<String, String> cookies = Collections.synchronizedMap(new LinkedHashMap<>());
		final AtomicInteger urlSeq = new AtomicInteger(1);
		final Object urlMapLock = new Object();
		final LinkedHashMap<String, String> idToUrl = new LinkedHashMap<>(64, 0.75f, true);
		final LinkedHashMap<String, String> urlToId = new LinkedHashMap<>(64, 0.75f, true);
		final ConcurrentHashMap<String, String> baseIdToUrl = new ConcurrentHashMap<>();
		final ConcurrentHashMap<String, String> baseUrlToId = new ConcurrentHashMap<>();
		final java.util.Set<String> aesKeyUrls = Collections.synchronizedSet(new java.util.HashSet<>());
		final java.util.Set<String> hlsSegmentUrls = Collections.synchronizedSet(new java.util.HashSet<>());
		final Map<Integer, byte[]> knownPmtEsEntries = Collections.synchronizedMap(new LinkedHashMap<>());
		final Map<String, SegmentClockInfo> segmentClockCache = Collections.synchronizedMap(
				new LinkedHashMap<String, SegmentClockInfo>(64, 0.75f, false) {
					@Override
					protected boolean removeEldestEntry(Map.Entry<String, SegmentClockInfo> eldest) {
						return size() > 64;
					}
				});
		volatile boolean loggedPmtHeal;
		volatile int loggedDiscontinuityCount;

		ProxySession(@NonNull String id, @NonNull Uri proxyUri, @NonNull Uri stitchUri, @NonNull String originalUrl,
					 @NonNull String initialUpstreamUrl,
					 @Nullable String channelName,
					 @Nullable String itemUserAgent, @NonNull Map<String, String> initialHeaders,
					 int initialProfile, @NonNull List<String> siblingMirrors,
					 boolean sanitizeManifest, boolean enablePrefetch) {
			this.id = id;
			this.proxyUri = proxyUri;
			this.stitchUri = stitchUri;
			this.originalUrl = originalUrl;
			this.channelName = channelName;
			this.activeMasterUrl = initialUpstreamUrl;
			this.itemUserAgent = itemUserAgent;
			this.activeHeaders = new LinkedHashMap<>(initialHeaders);
			this.activeProfileIndex = initialProfile;
			this.siblingMirrors = siblingMirrors;
			this.sanitizeManifest = sanitizeManifest;
			this.enablePrefetch = enablePrefetch;
			this.lastAccessMs = SystemClock.elapsedRealtime();

			String initCookie = initialHeaders.get("Cookie");
			if (initCookie != null && !initCookie.isEmpty()) {
				mergeCookies(initCookie, cookies);
			}
		}

		@NonNull
		String registerUrl(@NonNull String upstreamUrl) {
			synchronized (urlMapLock) {
				String existing = urlToId.get(upstreamUrl);
				if (existing != null) return existing;
				if (idToUrl.size() >= MAX_URLS_PER_SESSION) {
					Iterator<Map.Entry<String, String>> it = idToUrl.entrySet().iterator();
					if (it.hasNext()) {
						Map.Entry<String, String> oldest = it.next();
						it.remove();
						urlToId.remove(oldest.getValue());
					}
				}
				String nid = Integer.toHexString(urlSeq.getAndIncrement());
				idToUrl.put(nid, upstreamUrl);
				urlToId.put(upstreamUrl, nid);
				return nid;
			}
		}

		@Nullable
		String lookupUrl(@NonNull String uid) {
			synchronized (urlMapLock) {
				return idToUrl.get(uid);
			}
		}

		@NonNull
		String registerBaseUrl(@NonNull String baseDirUrl) {
			String normalized = baseDirUrl.endsWith("/") ? baseDirUrl : (baseDirUrl + "/");
			String existing = baseUrlToId.get(normalized);
			if (existing != null) return existing;
			String bid = "b" + Integer.toHexString(urlSeq.getAndIncrement());
			baseIdToUrl.put(bid, normalized);
			baseUrlToId.put(normalized, bid);
			return bid;
		}

		@Nullable
		String lookupBaseUrl(@NonNull String bid) {
			return baseIdToUrl.get(bid);
		}

		public boolean isUpstreamDead() {
			return upstreamDead;
		}

		@Nullable
		public String getLastError() {
			return lastError;
		}
	}

	private static final class LivePlaylistTrack {
		@NonNull final String playerRequestedUrl;
		@NonNull volatile String activeUpstreamUrl;
		@Nullable volatile byte[] lastGoodBody;
		@Nullable volatile String lastPolledSig;
		@Nullable volatile String lastServedSig;
		volatile long lastGoodUptimeMs;
		volatile int consecutiveCushions;
		final AtomicInteger pollerGen = new AtomicInteger(0);
		@Nullable volatile ScheduledFuture<?> pollerFuture;

		LivePlaylistTrack(@NonNull String playerRequestedUrl, @NonNull String activeUpstreamUrl) {
			this.playerRequestedUrl = playerRequestedUrl;
			this.activeUpstreamUrl = activeUpstreamUrl;
		}

		void cancelPoller() {
			pollerGen.incrementAndGet();
			ScheduledFuture<?> pf = pollerFuture;
			pollerFuture = null;
			if (pf != null) pf.cancel(false);
		}
	}

	private static final class SegmentClockInfo {
		final long firstPts;
		final long lastPts;
		final int pmtSig;

		SegmentClockInfo(long firstPts, long lastPts, int pmtSig) {
			this.firstPts = firstPts;
			this.lastPts = lastPts;
			this.pmtSig = pmtSig;
		}
	}

	private static final class VerifiedChildEntry {
		@NonNull final String childUrl;
		@NonNull final List<String> backupChildUrls;
		final long storedAtMs;

		VerifiedChildEntry(@NonNull String childUrl, @NonNull List<String> backupChildUrls, long storedAtMs) {
			this.childUrl = childUrl;
			this.backupChildUrls = backupChildUrls;
			this.storedAtMs = storedAtMs;
		}
	}

	private static final class CachedPayload {
		final byte[] data;
		final String contentType;
		final long storedAtMs;

		CachedPayload(byte[] data, String contentType, long storedAtMs) {
			this.data = data;
			this.contentType = contentType;
			this.storedAtMs = storedAtMs;
		}
	}

	private boolean ensureStarted() {
		if (running && port > 0 && serverSocket != null && !serverSocket.isClosed()) return true;
		synchronized (serverLock) {
			if (running && port > 0 && serverSocket != null && !serverSocket.isClosed()) return true;
			try {
				// CRITICAL ANDROID FIX: InetAddress.getLoopbackAddress() returns IPv6 ::1 on Android,
				// causing ConnectException on http://127.0.0.1:<port>! Bind explicitly to IPv4 127.0.0.1.
				InetAddress ipv4Loopback = InetAddress.getByAddress(new byte[]{127, 0, 0, 1});
				ServerSocket ss = new ServerSocket(0, 64, ipv4Loopback);
				this.serverSocket = ss;
				this.port = ss.getLocalPort();
				this.running = true;
				Thread acceptThread = new Thread(() -> acceptLoop(ss), "Permata-HealerAccept");
				acceptThread.setDaemon(true);
				acceptThread.start();
				Log.i("[PHOENIX_PROXY][" + MODULE_VER + "] IPv4 Loopback Stream Healer started on ",
						ss.getInetAddress().getHostAddress(), ":", port);
				return true;
			} catch (Throwable ex) {
				Log.e(ex, "[PHOENIX_PROXY] Failed to start IPv4 loopback proxy");
				this.running = false;
				this.port = -1;
				return false;
			}
		}
	}

	private void acceptLoop(@NonNull ServerSocket ss) {
		while (running && !ss.isClosed()) {
			Socket client = null;
			try {
				client = ss.accept();
				client.setSoTimeout(15_000);
				client.setTcpNoDelay(true);
				final Socket accepted = client;
				requestPool.execute(() -> handleClient(accepted));
			} catch (Throwable ex) {
				if (client != null) {
					try { client.close(); } catch (Throwable ignored) {}
				}
				if (running && !ss.isClosed()) {
					Log.w("[PHOENIX_PROXY] Accept/dispatch error: ", ex.getMessage());
				}
			}
		}
	}

	@Nullable
	public ProxySession createSession(
			@NonNull String rawOrCleanUrl,
			@Nullable String channelName,
			@Nullable String itemUserAgent,
			@NonNull Map<String, String> initialHeaders,
			int initialProfile,
			@NonNull List<String> siblingMirrors,
			boolean sanitizeManifest,
			boolean enablePrefetch) {
		return createSession(rawOrCleanUrl, rawOrCleanUrl, null, channelName, itemUserAgent,
				initialHeaders, initialProfile, siblingMirrors, sanitizeManifest, enablePrefetch);
	}

	@Nullable
	public ProxySession createSession(
			@NonNull String canonicalOriginUrl,
			@NonNull String initialUpstreamUrl,
			@Nullable String forcedMimeHint,
			@Nullable String channelName,
			@Nullable String itemUserAgent,
			@NonNull Map<String, String> initialHeaders,
			int initialProfile,
			@NonNull List<String> siblingMirrors,
			boolean sanitizeManifest,
			boolean enablePrefetch) {
		if (!ensureStarted()) return null;

		pruneIdleSessions();

		String cleanOrigin = IptvStreamProfile.parse(canonicalOriginUrl).cleanUrl;
		String cleanUpstream = IptvStreamProfile.parse(initialUpstreamUrl).cleanUrl;
		GlobalMirrorResolver.indexLocalChannel(channelName, cleanOrigin);

		// Pillar 3 Fast-Path: claim an already pre-warmed, pre-healed session for instant ~200ms zapping!
		ProxySession claimed = claimPrewarmedSession(cleanOrigin, sanitizeManifest, enablePrefetch);
		if (claimed != null) {
			Log.i("[PHOENIX_PREWARM] Instant HIT for ", cleanOrigin, " (session=", claimed.id, ")");
			return claimed;
		}

		String id = UUID.randomUUID().toString().replace("-", "").substring(0, 12);
		String ext = inferCleanExtension(cleanUpstream);
		if (".bin".equals(ext) && IptvStreamProfile.MIME_HLS.equals(forcedMimeHint)) {
			ext = ".m3u8";
		} else if (".bin".equals(ext) && IptvStreamProfile.MIME_DASH.equals(forcedMimeHint)) {
			ext = ".mpd";
		}
		Uri proxyUri = Uri.parse("http://127.0.0.1:" + port + "/s/" + id + "/master" + ext);
		Uri stitchUri = Uri.parse("http://127.0.0.1:" + port + "/s/" + id + "/live.ts");

		ProxySession session = new ProxySession(
				id, proxyUri, stitchUri, cleanOrigin, cleanUpstream, channelName, itemUserAgent, initialHeaders,
				initialProfile, siblingMirrors, sanitizeManifest, enablePrefetch);
		sessions.put(id, session);
		return session;
	}

	/**
	 * Pillar 3: Predictive Next-Channel Pre-Warmer.
	 * Silently pre-resolves DNS, TLS, edge-pool/mirrors, and master+child manifests for Channel N+1
	 * while the user watches Channel N. Prefetches 2 segments on unmetered Wi-Fi, or manifests-only
	 * (<4 KB) on metered cellular so zero mobile data is wasted.
	 */
	public void preWarmChannel(@NonNull String rawOrCleanUrl,
							   @Nullable String channelName,
							   @Nullable String itemUserAgent,
							   @NonNull List<String> siblingMirrors) {
		if (!ensureStarted()) return;
		IptvStreamProfile.ParsedRequest parsed = IptvStreamProfile.parse(rawOrCleanUrl);
		if (!IptvStreamProfile.isHttpScheme(parsed.cleanUri)) return;
		final String cleanOrigin = parsed.cleanUrl;

		synchronized (prewarmLock) {
			ProxySession cur = prewarmedSession;
			if (cur != null && !cur.closed && cleanOrigin.equals(cur.originalUrl)
					&& (SystemClock.elapsedRealtime() - cur.prewarmedAtMs) < PREWARM_TTL_MS) {
				return; // Already warm!
			}
		}

		prewarmExecutor.execute(() -> {
			try {
				boolean isMetered = isNetworkMeteredSafe();
				boolean isCharging = isDeviceChargingSafe();
				// Battery-aware standby pre-warm: always pre-resolve DNS/TLS/manifests (<4 KB) for instant zap;
				// only download multi-MB standby video segments when plugged in on unmetered Wi-Fi.
				boolean allowStandbySegPrefetch = !isMetered && isCharging;
				IptvStreamProfile.MirrorResolution learned = IptvStreamProfile.getLearnedMirror(cleanOrigin);
				String upstreamUrl = (learned != null) ? learned.mirrorUrl : cleanOrigin;
				Map<String, String> hdrs = (learned != null)
						? learned.headers
						: IptvStreamProfile.resolveInitialHeaders(parsed, itemUserAgent);
				IptvStreamProfile.HostPolicy pol = IptvStreamProfile.getHostPolicy(parsed.cleanUri);
				int prof = (learned != null) ? learned.profileIndex
						: ((pol != null) ? pol.profileIndex : IptvStreamProfile.PROFILE_BROWSER_CHROME);

				String id = UUID.randomUUID().toString().replace("-", "").substring(0, 12);
				String ext = inferCleanExtension(upstreamUrl);
				Uri proxyUri = Uri.parse("http://127.0.0.1:" + port + "/s/" + id + "/master" + ext);
				Uri stitchUri = Uri.parse("http://127.0.0.1:" + port + "/s/" + id + "/live.ts");
				// Match Rung #1 (sanitizeManifest=false) so claimPrewarmedSession() gets instant HITs!
				ProxySession warm = new ProxySession(
						id, proxyUri, stitchUri, cleanOrigin, upstreamUrl, channelName, itemUserAgent,
						hdrs, prof, siblingMirrors, false, allowStandbySegPrefetch);
				warm.isPrewarmStandby = true;

				// Perform 1-shot master fetch + heal + manifest rewrite (no continuous poller until claimed)
				String target = upstreamUrl;
				for (int attempt = 0; attempt < 2 && !warm.closed; attempt++) {
					HttpURLConnection conn = null;
					try {
						OpenResult open = openUpstreamConnection(warm, target, null, true);
						conn = open.conn;
						int code = open.statusCode;
						if (code >= 200 && code < 300) {
							String ct = open.contentType;
							if (!looksLikeManifestResponse(open.finalUrl, ct) && isClearlyBinaryContentType(ct)) {
								conn.disconnect();
								return;
							}
							byte[] body = readBoundedBytes(conn.getInputStream(), MAX_MANIFEST_BYTES);
							conn.disconnect();
							conn = null;
							String trimmed = stripBom(new String(body, StandardCharsets.UTF_8)).trim();
							if (trimmed.startsWith("#EXTM3U") && !isChannelListM3u(trimmed)) {
								byte[] rewritten = rewriteAndSanitizeHls(warm, open.finalUrl, trimmed);
								warm.prewarmedMasterBody = rewritten;
								warm.prewarmedMasterContentType = "application/vnd.apple.mpegurl";
								warm.prewarmedMasterIsLiveMedia = trimmed.contains("#EXTINF") && !trimmed.contains("#EXT-X-ENDLIST");
								warm.prewarmedAtMs = SystemClock.elapsedRealtime();
								// If master has variants, also warm the first child media playlist!
								if (trimmed.contains("#EXT-X-STREAM-INF")) {
									String childUrl = extractFirstVariantUri(open.finalUrl, trimmed);
									if (childUrl != null) {
										OpenResult cOpen = openUpstreamConnection(warm, childUrl, null, true);
										conn = cOpen.conn;
										if (cOpen.statusCode >= 200 && cOpen.statusCode < 300) {
											byte[] cb = readBoundedBytes(conn.getInputStream(), MAX_MANIFEST_BYTES);
											String cTrim = stripBom(new String(cb, StandardCharsets.UTF_8)).trim();
											if (cTrim.startsWith("#EXTM3U") && cTrim.contains("#EXTINF")) {
												LivePlaylistTrack trk = new LivePlaylistTrack(childUrl, cOpen.finalUrl);
												trk.lastGoodBody = rewriteAndSanitizeHls(warm, cOpen.finalUrl, cTrim);
												trk.lastPolledSig = computeLivePlaylistSignature(cTrim);
												trk.lastGoodUptimeMs = SystemClock.elapsedRealtime();
												warm.liveTracks.put(childUrl, trk);
											}
										}
									}
								}
								storePrewarmedSession(warm);
								Log.i("[PHOENIX_PREWARM] Ready for instant zap -> ", channelName != null ? channelName : cleanOrigin,
										" (wifiSegPrefetch=", allowStandbySegPrefetch, ", charging=", isCharging, ")");
								return;
							} else if (isDashManifestText(trimmed)) {
								byte[] rewrittenMpd = rewriteDashMpd(warm, open.finalUrl, trimmed);
								warm.prewarmedMasterBody = rewrittenMpd;
								warm.prewarmedMasterContentType = "application/dash+xml";
								warm.prewarmedAtMs = SystemClock.elapsedRealtime();
								storePrewarmedSession(warm);
								Log.i("[PHOENIX_PREWARM] DASH Ready for instant zap -> ", channelName != null ? channelName : cleanOrigin);
								return;
							}
							return;
						} else if (attempt == 0 && (code == 401 || code == 403 || code == 406 || code == 451)) {
							conn.disconnect();
							conn = null;
							if (tryHealSession(warm, code, "Prewarm HTTP " + code)) {
								target = warm.activeMasterUrl;
								continue;
							}
						}
						return;
					} finally {
						if (conn != null) try { conn.disconnect(); } catch (Throwable ignored) {}
					}
				}
			} catch (Throwable ignored) {
			}
		});
	}

	private void storePrewarmedSession(@NonNull ProxySession warm) {
		ProxySession prev;
		synchronized (prewarmLock) {
			prev = prewarmedSession;
			prewarmedSession = warm;
			sessions.put(warm.id, warm);
		}
		if (prev != null && prev != warm && prev.isPrewarmStandby) {
			closeSession(prev);
		}
	}

	@Nullable
	private ProxySession claimPrewarmedSession(@NonNull String cleanOrigin,
											   boolean sanitizeManifest,
											   boolean enablePrefetch) {
		synchronized (prewarmLock) {
			ProxySession s = prewarmedSession;
			if (s == null || s.closed || !cleanOrigin.equals(s.originalUrl)) return null;
			long ageMs = SystemClock.elapsedRealtime() - s.prewarmedAtMs;
			if (ageMs < 0L || ageMs > PREWARM_TTL_MS || s.sanitizeManifest != sanitizeManifest) {
				return null;
			}
			prewarmedSession = null;
			s.isPrewarmStandby = false;
			s.enablePrefetch = enablePrefetch;
			s.lastAccessMs = SystemClock.elapsedRealtime();
			sessions.putIfAbsent(s.id, s);
			return s;
		}
	}

	public void clearPrewarmStandby() {
		ProxySession old;
		synchronized (prewarmLock) {
			old = prewarmedSession;
			prewarmedSession = null;
		}
		if (old != null && old.isPrewarmStandby) {
			closeSession(old);
		}
	}

	private static volatile long lastChargingCheckMs = 0L;
	private static volatile boolean cachedDeviceCharging = false;

	private static boolean isDeviceChargingSafe() {
		long now = SystemClock.elapsedRealtime();
		if (lastChargingCheckMs > 0L && (now - lastChargingCheckMs) < 15_000L) {
			return cachedDeviceCharging;
		}
		boolean charging = false;
		try {
			Context app = PermataApplication.get();
			if (app != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
				BatteryManager bm = (BatteryManager) app.getSystemService(Context.BATTERY_SERVICE);
				if (bm != null) charging = bm.isCharging();
			}
		} catch (Throwable ignored) {
		}
		cachedDeviceCharging = charging;
		lastChargingCheckMs = now;
		return charging;
	}

	private static boolean isNetworkMeteredSafe() {
		try {
			Context app = PermataApplication.get();
			if (app == null) return false;
			ConnectivityManager cm = (ConnectivityManager) app.getSystemService(Context.CONNECTIVITY_SERVICE);
			return cm != null && cm.isActiveNetworkMetered();
		} catch (Throwable ignored) {
			return false;
		}
	}

	public void closeSession(@Nullable ProxySession session) {
		if (session == null) return;
		session.closed = true;
		for (LivePlaylistTrack trk : session.liveTracks.values()) {
			trk.cancelPoller();
		}
		session.liveTracks.clear();
		sessions.remove(session.id);
	}

	private void pruneIdleSessions() {
		long now = SystemClock.elapsedRealtime();
		for (Map.Entry<String, ProxySession> e : sessions.entrySet()) {
			ProxySession s = e.getValue();
			if (s.closed || (now - s.lastAccessMs) > SESSION_IDLE_TTL_MS) {
				closeSession(s);
			}
		}
		if (sessions.size() >= MAX_ACTIVE_SESSIONS) {
			ProxySession oldest = null;
			long oldestTs = Long.MAX_VALUE;
			for (Map.Entry<String, ProxySession> e : sessions.entrySet()) {
				if (e.getValue().lastAccessMs < oldestTs) {
					oldestTs = e.getValue().lastAccessMs;
					oldest = e.getValue();
				}
			}
			if (oldest != null) {
				closeSession(oldest);
			}
		}
	}

	private void handleClient(@NonNull Socket client) {
		try (Socket s = client;
			 InputStream rawIn = new BufferedInputStream(s.getInputStream(), 4096);
			 OutputStream rawOut = new BufferedOutputStream(s.getOutputStream(), 32768)) {

			String requestLine = readHttpLine(rawIn);
			if (requestLine == null || requestLine.isEmpty()) return;

			String[] parts = requestLine.split(" ");
			if (parts.length < 2) {
				sendError(rawOut, 400, "Bad Request");
				return;
			}
			String method = parts[0].trim().toUpperCase(Locale.ROOT);
			String rawTarget = parts[1].trim();
			String path = rawTarget;
			String rawQuery = "";
			int q = rawTarget.indexOf('?');
			if (q >= 0) {
				path = rawTarget.substring(0, q);
				rawQuery = rawTarget.substring(q);
			}

			String rangeHeader = null;
			String hdrLine;
			while ((hdrLine = readHttpLine(rawIn)) != null && !hdrLine.isEmpty()) {
				int colon = hdrLine.indexOf(':');
				if (colon > 0) {
					String k = hdrLine.substring(0, colon).trim();
					if ("Range".equalsIgnoreCase(k)) {
						rangeHeader = hdrLine.substring(colon + 1).trim();
					}
				}
			}

			boolean headOnly = "HEAD".equals(method);
			if (!"GET".equals(method) && !headOnly) {
				sendError(rawOut, 405, "Method Not Allowed");
				return;
			}

			if ("/ping".equals(path)) {
				writeBufferedResponse(rawOut, "OK".getBytes(StandardCharsets.US_ASCII),
						"text/plain", null, headOnly);
				return;
			}

			// Route: /s/<sessionId>/master.<ext> OR /s/<sessionId>/r/<urlId>.<ext>
			if (!path.startsWith("/s/")) {
				sendError(rawOut, 404, "Not Found");
				return;
			}
			String rest = path.substring(3);
			int slash = rest.indexOf('/');
			if (slash <= 0) {
				sendError(rawOut, 404, "Not Found");
				return;
			}
			String sessionId = rest.substring(0, slash);
			String sub = rest.substring(slash + 1);

			ProxySession session = sessions.get(sessionId);
			if (session == null || session.closed) {
				sendError(rawOut, 410, "Session Closed");
				return;
			}
			session.lastAccessMs = SystemClock.elapsedRealtime();

			if ("live.ts".equals(sub)) {
				// Broadcast-grade Continuous MPEG-TS Stitcher: converts choppy/lying HLS
				// into a single unbroken, CC+PCR+PTS-healed video/mp2t stream!
				serveContinuousTsStitch(session, headOnly, rawOut);
				return;
			}

			boolean isMaster = sub.startsWith("master");
			String upstreamUrl;
			if (isMaster) {
				upstreamUrl = session.activeMasterUrl;
			} else if (sub.startsWith("r/")) {
				String tail = sub.substring(2);
				int dot = tail.indexOf('.');
				String uid = (dot > 0) ? tail.substring(0, dot) : tail;
				upstreamUrl = session.lookupUrl(uid);
				if (upstreamUrl == null) {
					sendError(rawOut, 404, "Unknown Resource");
					return;
				}
			} else if (sub.startsWith("b/")) {
				// Pillar 4: MPEG-DASH BaseURL relative segment route (/s/<id>/b/<baseId>/<relPath>?<query>)
				String bRest = sub.substring(2);
				int bSlash = bRest.indexOf('/');
				if (bSlash <= 0 || bSlash + 1 >= bRest.length()) {
					sendError(rawOut, 404, "Unknown DASH Base");
					return;
				}
				String bid = bRest.substring(0, bSlash);
				String relPath = bRest.substring(bSlash + 1) + rawQuery;
				String baseDir = session.lookupBaseUrl(bid);
				if (baseDir == null) {
					sendError(rawOut, 404, "Unknown DASH Base");
					return;
				}
				upstreamUrl = resolveUrl(baseDir, relPath);
				if (upstreamUrl == null) {
					sendError(rawOut, 400, "Bad DASH Segment URL");
					return;
				}
			} else {
				sendError(rawOut, 404, "Not Found");
				return;
			}

			serveUpstream(session, upstreamUrl, isMaster, headOnly, rangeHeader, rawOut);
		} catch (Throwable ignored) {
			// Client closed socket (normal on channel zap)
		}
	}

	private void serveUpstream(
			@NonNull ProxySession session,
			@NonNull String upstreamUrl,
			boolean isMaster,
			boolean headOnly,
			@Nullable String rangeHeader,
			@NonNull OutputStream out) throws IOException {

		// Fast path 0 (Pillar 3): serve pre-warmed master manifest from localhost RAM in <1ms!
		if (isMaster && session.prewarmedMasterBody != null) {
			byte[] warmBody = session.prewarmedMasterBody;
			String warmCt = (session.prewarmedMasterContentType != null)
					? session.prewarmedMasterContentType : "application/vnd.apple.mpegurl";
			long warmAgeMs = SystemClock.elapsedRealtime() - session.prewarmedAtMs;
			long maxFreshMs = session.prewarmedMasterIsLiveMedia ? 4_500L : 60_000L;
			session.prewarmedMasterBody = null; // consume once so future refreshes hit live origin
			if (warmAgeMs >= 0L && warmAgeMs <= maxFreshMs) {
				Log.i("[PHOENIX_PREWARM] Served pre-warmed master (", warmBody.length, "B, age=", warmAgeMs, "ms)");
				writeBufferedResponse(out, warmBody, warmCt, rangeHeader, headOnly);
				return;
			}
		}

		// Fast path A: serve our background-polled live media playlist from RAM ONLY when it
		// contains NEWER segments than what the player already received! Serving a stale duplicate
		// triggers RFC 8216 targetDuration/2 backoff (~3s pause every 6s segment boundary).
		// Supports BOTH child playlists (!isMaster) AND single-level live playlists (isMaster).
		String effectiveUpstreamUrl = upstreamUrl;
		LivePlaylistTrack liveTrack = looksLikePlaylistUrl(upstreamUrl)
				? session.liveTracks.get(upstreamUrl) : null;
		if (liveTrack != null) {
			if (session.enablePrefetch) {
				byte[] freshPlaylist = liveTrack.lastGoodBody;
				String polledSig = liveTrack.lastPolledSig;
				String servedSig = liveTrack.lastServedSig;
				long ageMs = SystemClock.elapsedRealtime() - liveTrack.lastGoodUptimeMs;
				boolean hasNewerSegments = (polledSig != null) && !polledSig.equals(servedSig);
				if (freshPlaylist != null && hasNewerSegments && ageMs >= 0L && ageMs <= 8_000L) {
					liveTrack.lastServedSig = polledSig;
					writeBufferedResponse(out, freshPlaylist, "application/vnd.apple.mpegurl", rangeHeader, headOnly);
					return;
				}
			}
			// Stick to this rendition's resolved live edge URL (avoids re-hitting GSLB redirectors
			// on every reload and honors mid-stream renewed tokens independently per track).
			String activeLive = liveTrack.activeUpstreamUrl;
			if (!activeLive.isEmpty()) {
				effectiveUpstreamUrl = activeLive;
			}
		}

		// Fast path B: check RAM prefetch cache or in-flight prefetch future for media segments
		if (!isMaster && session.enablePrefetch && !looksLikePlaylistUrl(upstreamUrl)) {
			CachedPayload hit = getCachedSegment(upstreamUrl);
			if (hit != null) {
				writeBufferedResponse(out, hit.data, hit.contentType, rangeHeader, headOnly);
				return;
			}
			CompletableFuture<CachedPayload> inflight = inFlightPrefetches.get(upstreamUrl);
			if (inflight != null) {
				try {
					CachedPayload joined = inflight.get(9500, TimeUnit.MILLISECONDS);
					if (joined != null && joined.data.length > 0) {
						writeBufferedResponse(out, joined.data, joined.contentType, rangeHeader, headOnly);
						return;
					}
				} catch (Throwable ignored) {
				}
			}
		}

		// Multi-stage self-healing loop (up to 4 distinct bounded stages: Primary -> DoH -> Mirrors -> HTTP fallback)
		String targetUrl = effectiveUpstreamUrl;
		boolean healedToChildExpected = false;
		for (int healAttempt = 0; healAttempt < 4; healAttempt++) {
			if (session.closed) {
				sendError(out, 410, "Session Closed");
				return;
			}

			HttpURLConnection conn = null;
			try {
				OpenResult open = openUpstreamConnection(session, targetUrl, rangeHeader, false);
				conn = open.conn;
				int code = open.statusCode;

				if (code >= 200 && code < 300) {
					String ct = open.contentType;
					BufferedInputStream bin = new BufferedInputStream(conn.getInputStream(), 65536);
					boolean shouldInspectText = looksLikeManifestResponse(open.finalUrl, ct)
							|| (isMaster && !isClearlyBinaryContentType(ct));
					boolean isTextManifest = false;
					if (shouldInspectText) {
						bin.mark(512);
						byte[] peek = new byte[512];
						int pLen = bin.read(peek, 0, peek.length);
						bin.reset();
						if (pLen > 0) {
							String pHead = stripBom(new String(peek, 0, pLen, StandardCharsets.UTF_8)).trim();
							if (pHead.startsWith("#EXTM3U") || isDashManifestText(pHead) || isHtmlError(pHead)) {
								isTextManifest = true;
							}
						}
					}

					if (isTextManifest) {
						byte[] body = readBoundedBytes(bin, MAX_MANIFEST_BYTES);
						conn.disconnect();
						conn = null;

						String text = stripBom(new String(body, StandardCharsets.UTF_8));
						String trimmed = text.trim();

						if (isHtmlError(trimmed)) {
							if (healAttempt == 0 && tryHealSession(session, code, "HTML error body")) {
								targetUrl = session.activeMasterUrl;
								continue;
							}
							session.upstreamDead = true;
							session.lastError = "Upstream returned HTML page";
							sendError(out, 502, "Upstream Not Stream");
							return;
						}

						// Pillar 4: Rewrite MPEG-DASH (.mpd) manifests so all segments inherit cookies/DoH/healing
						if (isDashManifestText(trimmed)) {
							byte[] rewrittenMpd = rewriteDashMpd(session, open.finalUrl, trimmed);
							if (isMaster) {
								Log.i("[PHOENIX_PROXY] Served healed DASH MPD (", rewrittenMpd.length,
										"B) for ", open.finalUrl);
							}
							writeBufferedResponse(out, rewrittenMpd, "application/dash+xml", rangeHeader, headOnly);
							return;
						}

						// Auto-unwrap multi-channel M3U playlist mistakenly played as a single channel
						if (isMaster && isChannelListM3u(trimmed)) {
							String unwrapped = tryUnwrapChannelListM3u(session, trimmed);
							if (unwrapped != null) {
								session.activeMasterUrl = unwrapped;
								targetUrl = unwrapped;
								continue;
							}
							session.upstreamDead = true;
							session.lastError = "Multi-channel M3U playlist has no live inner streams";
							sendError(out, 502, "Playlist File Dead");
							return;
						}

						// If player requested a child media playlist (!isMaster) and healing redirected us
						// to a MASTER playlist (#EXT-X-STREAM-INF), unwrap 1 level to child media playlist!
						if (!isMaster && healedToChildExpected && trimmed.contains("#EXT-X-STREAM-INF")) {
							String firstChild = extractFirstVariantUri(open.finalUrl, trimmed);
							if (firstChild != null) {
								healedToChildExpected = false;
								targetUrl = firstChild;
								continue;
							}
						}
						byte[] rewritten = rewriteAndSanitizeHls(session, open.finalUrl, trimmed);
						if (trimmed.contains("#EXTINF") && !trimmed.contains("#EXT-X-ENDLIST")) {
							LivePlaylistTrack trk = getOrCreateLiveTrack(session, upstreamUrl, open.finalUrl);
							String sig = computeLivePlaylistSignature(trimmed);
							trk.activeUpstreamUrl = open.finalUrl;
							trk.lastGoodBody = rewritten;
							trk.lastPolledSig = sig;
							trk.lastServedSig = sig;
							trk.lastGoodUptimeMs = SystemClock.elapsedRealtime();
							trk.consecutiveCushions = 0;
							if (session.enablePrefetch) {
								ensureLivePlaylistPollerRunning(session, trk, trimmed);
							}
						}
						if (isMaster) {
							Log.i("[PHOENIX_PROXY][" + MODULE_VER + "] Served master HLS (", rewritten.length, "B, sanitized=",
									session.sanitizeManifest, ") for ", open.finalUrl);
						}
						writeBufferedResponse(out, rewritten, "application/vnd.apple.mpegurl", rangeHeader, headOnly);
						return;
					}

					// Guard AES-128 keys: valid AES-128 key MUST be exactly 16 bytes (reject HTML/JSON error payloads)
					if (!isMaster && session.aesKeyUrls.contains(upstreamUrl)) {
						byte[] keyBytes = readBoundedBytes(bin, 1024);
						conn.disconnect();
						conn = null;
						if (keyBytes.length != 16) {
							Log.w("[PHOENIX_PROXY] Rejecting invalid AES-128 key (", keyBytes.length, "B != 16B) from ", open.finalUrl);
							sendError(out, 502, "Invalid AES Key Size");
							return;
						}
						writeBufferedResponse(out, keyBytes, "application/octet-stream", rangeHeader, headOnly);
						return;
					}

					// Continuous binary media (live MPEG-TS, radio MP3/AAC, FLV, MP4) or HLS segment stream-through
					long contentLen = conn.getContentLengthLong();
					String respCt = (ct != null && !ct.isEmpty()) ? ct : "video/mp2t";

					// Discrete HLS MPEG-TS segment fast-heal path: inspect & heal split/partial PMTs
					// (e.g. Adobe Media Server / OSMF video-only or audio-only first PMT) before ExoPlayer sees it!
					boolean isDiscreteHlsSeg = !isMaster && !headOnly && code == 200 && rangeHeader == null
							&& session.hlsSegmentUrls.contains(upstreamUrl)
							&& (contentLen <= MAX_PREFETCH_SEGMENT_BYTES);
					if (isDiscreteHlsSeg) {
						byte[] segData = readBoundedBytes(bin, MAX_PREFETCH_SEGMENT_BYTES + 1);
						conn.disconnect();
						conn = null;
						if (segData.length <= MAX_PREFETCH_SEGMENT_BYTES) {
							byte[] healed = healPartialMpegTsPmt(session, segData);
							recordSegmentClockInfo(session, upstreamUrl, healed);
							if (session.enablePrefetch && healed.length > 0
									&& (contentLen < 0 || segData.length == contentLen)) {
								putCachedSegment(upstreamUrl, healed, respCt);
							}
							writeBufferedResponse(out, healed, respCt, null, false);
							return;
						}
						// Unusually large segment (>4MB) ��� write what was read without PMT rewrite
						writeBufferedResponse(out, segData, respCt, null, false);
						return;
					}

					StringBuilder hdr = new StringBuilder(256);
					hdr.append("HTTP/1.1 ").append(code == 206 ? "206 Partial Content" : "200 OK").append("\r\n");
					hdr.append("Content-Type: ").append(respCt).append("\r\n");
					if (contentLen >= 0) {
						hdr.append("Content-Length: ").append(contentLen).append("\r\n");
					}
					String contentRange = conn.getHeaderField("Content-Range");
					if (code == 206 && contentRange != null) {
						hdr.append("Content-Range: ").append(contentRange).append("\r\n");
					}
					hdr.append("Accept-Ranges: bytes\r\n");
					hdr.append("Connection: close\r\n\r\n");
					out.write(hdr.toString().getBytes(StandardCharsets.US_ASCII));
					out.flush();

					if (!headOnly) {
						boolean shouldCache = !isMaster && session.enablePrefetch
								&& code == 200 && rangeHeader == null
								&& (contentLen <= MAX_PREFETCH_SEGMENT_BYTES);
						ByteArrayOutputStream cacheBuf = shouldCache
								? new ByteArrayOutputStream((contentLen > 0) ? (int) contentLen : 65536) : null;
						byte[] buf = new byte[32768];
						try (InputStream in = bin) {
							int n;
							while ((n = in.read(buf)) > 0) {
								out.write(buf, 0, n);
								if (cacheBuf != null) {
									if (cacheBuf.size() + n <= MAX_PREFETCH_SEGMENT_BYTES) {
										cacheBuf.write(buf, 0, n);
									} else {
										cacheBuf = null;
									}
								}
							}
							out.flush();
						}
						if (cacheBuf != null && cacheBuf.size() > 0
								&& (contentLen < 0 || cacheBuf.size() == contentLen)) {
							putCachedSegment(upstreamUrl, healPartialMpegTsPmt(session, cacheBuf.toByteArray()), respCt);
						}
					} else {
						try { bin.close(); } catch (Throwable ignored) {}
					}
					return;
				}

				if (conn != null) {
					conn.disconnect();
					conn = null;
				}

				// Upstream rejected (401/403/404/410/5xx) -> heal transparently!
				if (healAttempt < 2 && (code == 401 || code == 403 || code == 406 || code == 451
						|| code == 404 || code == 410 || code >= 500)) {
					if (isMaster || code == 401 || code == 403 || (looksLikePlaylistUrl(upstreamUrl) && code == 410)) {
						if (tryHealSession(session, code, "HTTP " + code)) {
							if (isMaster) {
								targetUrl = session.activeMasterUrl;
							} else if (looksLikePlaylistUrl(upstreamUrl)) {
								targetUrl = session.activeMasterUrl;
								healedToChildExpected = true;
							}
							continue;
						}
					} else if (healAttempt == 0) {
						// Transient segment glitch: brief pause and single retry
						try { Thread.sleep(200L); } catch (InterruptedException ignored) {
							Thread.currentThread().interrupt();
						}
						continue;
					}
				}

				// Cushion transient mid-stream live playlist glitches on THIS exact rendition
				if (looksLikePlaylistUrl(upstreamUrl) && code >= 500
						&& tryServeCachedPlaylistCushion(session, upstreamUrl, out, rangeHeader, headOnly, "HTTP " + code)) {
					return;
				}
				if (isMaster || (looksLikePlaylistUrl(upstreamUrl) && (code == 401 || code == 403 || code == 404))) {
					session.upstreamDead = true;
					session.lastError = "Upstream HTTP " + code;
				}
				sendError(out, (code >= 400 && code < 600) ? code : 502, "Upstream HTTP " + code);
				return;
			} catch (IOException ioe) {
				if (conn != null) {
					try { conn.disconnect(); } catch (Throwable ignored) {}
				}
				if (isMaster) {
					Log.w("[PHOENIX_PROXY] Upstream IO error (attempt ", healAttempt, ") on ",
							targetUrl, ": ", ioe.getClass().getSimpleName(), " - ", ioe.getMessage());
				}
				// Evict any pinned DoH IP that just failed so we never stay stuck on a bad IP!
				evictFailedPinnedIp(session, targetUrl);
				if (!session.closed) {
					// Stage 1: Try DoH alternate IPv4/IPv6 bypass (never blocks Stage 2 or 3!)
					if (isMaster && !session.dohTried && tryPinAlternateIpViaDoH(session, targetUrl, ioe)) {
						continue;
					}
					// Stage 2: Try full mirror healing (edge-pool + siblings + multi-CDN + global iptv-org)
					if (isMaster && !session.mirrorHealTried) {
						session.mirrorHealTried = true;
						if (tryHealSession(session, -1, ioe.getClass().getSimpleName())) {
							targetUrl = session.activeMasterUrl;
							continue;
						}
					}
					// Stage 3: If HTTPS timed out/TLS failed, try cleartext HTTP fallback before marking dead
					if (isMaster && !session.httpFallbackTried
							&& targetUrl.toLowerCase(Locale.ROOT).startsWith("https://")) {
						session.httpFallbackTried = true;
						session.upstreamDead = false;
						String httpFallback = "http://" + targetUrl.substring(8);
						Log.i("[PHOENIX_PROXY] Retrying via HTTP fallback: ", httpFallback);
						session.activeMasterUrl = httpFallback;
						targetUrl = httpFallback;
						continue;
					}
					if (!isMaster && healAttempt == 0) {
						try { Thread.sleep(200L); } catch (InterruptedException ignored) {
							Thread.currentThread().interrupt();
						}
						continue;
					}
				}
				if (looksLikePlaylistUrl(upstreamUrl)
						&& tryServeCachedPlaylistCushion(session, upstreamUrl, out, rangeHeader, headOnly, ioe.getClass().getSimpleName())) {
					return;
				}
				if (isMaster) {
					session.upstreamDead = true;
					session.lastError = (ioe.getMessage() != null && !ioe.getMessage().isEmpty())
							? ioe.getMessage() : ioe.getClass().getSimpleName();
					IptvStreamProfile.markHostUnreachableBriefly(Uri.parse(session.originalUrl));
					sendError(out, 504, "Upstream Unreachable");
					return;
				}
				throw ioe;
			} finally {
				if (conn != null) {
					try { conn.disconnect(); } catch (Throwable ignored) {}
				}
			}
		}
	}

	@NonNull
	private LivePlaylistTrack getOrCreateLiveTrack(@NonNull ProxySession session,
												   @NonNull String playerRequestedUrl,
												   @NonNull String upstreamFinalUrl) {
		LivePlaylistTrack existing = session.liveTracks.get(playerRequestedUrl);
		if (existing != null) return existing;
		synchronized (session) {
			existing = session.liveTracks.get(playerRequestedUrl);
			if (existing != null) return existing;
			// Cap at 4 concurrent live renditions (video + audio + subs) per session
			if (session.liveTracks.size() >= 4) {
				String oldestKey = null;
				long oldestTs = Long.MAX_VALUE;
				for (Map.Entry<String, LivePlaylistTrack> e : session.liveTracks.entrySet()) {
					if (e.getValue().lastGoodUptimeMs < oldestTs) {
						oldestTs = e.getValue().lastGoodUptimeMs;
						oldestKey = e.getKey();
					}
				}
				if (oldestKey != null) {
					LivePlaylistTrack evicted = session.liveTracks.remove(oldestKey);
					if (evicted != null) evicted.cancelPoller();
				}
			}
			LivePlaylistTrack created = new LivePlaylistTrack(playerRequestedUrl, upstreamFinalUrl);
			session.liveTracks.put(playerRequestedUrl, created);
			return created;
		}
	}

	private void ensureLivePlaylistPollerRunning(@NonNull ProxySession session,
												 @NonNull LivePlaylistTrack track,
												 @NonNull String m3u8Text) {
		if (session.closed) return;
		if (track.pollerFuture != null && !track.pollerFuture.isDone()) return;
		synchronized (track) {
			if (session.closed) return;
			if (track.pollerFuture != null && !track.pollerFuture.isDone()) return;
			final int myGen = track.pollerGen.incrementAndGet();
			long targetSec = 5L;
			Matcher m = TARGET_DURATION_TAG.matcher(m3u8Text);
			if (m.find()) {
				try { targetSec = Math.max(2L, Math.min(12L, Long.parseLong(m.group(1)))); }
				catch (NumberFormatException ignored) {}
			}
			// Poll at ~half target duration independently per rendition (2.0s���3.5s charging, 2.5s���4.5s on battery)
			boolean charging = isDeviceChargingSafe();
			long minPollMs = charging ? 2000L : 2500L;
			long maxPollMs = charging ? 3500L : 4500L;
			long periodMs = Math.max(minPollMs, Math.min(maxPollMs, (targetSec * 1000L) / 2L));
			track.pollerFuture = pollerScheduler.scheduleWithFixedDelay(
					() -> pollLiveMediaPlaylistOnce(session, track, myGen),
					periodMs, periodMs, TimeUnit.MILLISECONDS);
		}
	}

	private void pollLiveMediaPlaylistOnce(@NonNull ProxySession session,
										   @NonNull LivePlaylistTrack track,
										   int myGen) {
		if (myGen != track.pollerGen.get()) return;
		if (session.closed || (SystemClock.elapsedRealtime() - session.lastAccessMs) > POLLER_IDLE_STOP_MS) {
			synchronized (track) {
				if (myGen == track.pollerGen.get()) {
					track.cancelPoller();
				}
			}
			return;
		}
		String currentUpstreamUrl = track.activeUpstreamUrl;
		if (currentUpstreamUrl.isEmpty()) return;

		HttpURLConnection conn = null;
		try {
			OpenResult open = openUpstreamConnection(session, currentUpstreamUrl, null, true);
			conn = open.conn;
			int code = open.statusCode;
			if (code >= 200 && code < 300 && !session.closed && myGen == track.pollerGen.get()) {
				byte[] body = readBoundedBytes(conn.getInputStream(), MAX_MANIFEST_BYTES);
				String trimmed = stripBom(new String(body, StandardCharsets.UTF_8)).trim();
				if (trimmed.startsWith("#EXTM3U") && trimmed.contains("#EXTINF")) {
					byte[] rewritten = rewriteAndSanitizeHls(session, open.finalUrl, trimmed);
					track.lastGoodBody = rewritten;
					track.lastPolledSig = computeLivePlaylistSignature(trimmed);
					track.lastGoodUptimeMs = SystemClock.elapsedRealtime();
					track.consecutiveCushions = 0;
				}
			} else if ((code == 401 || code == 403 || code == 410) && !session.closed && myGen == track.pollerGen.get()) {
				// Proactive mid-stream expired-token renewal (e.g. 15���30 min Akamai/Tonton/Pluto tokens)
				conn.disconnect();
				conn = null;
				Log.i("[PHOENIX_PROXY] Mid-stream playlist HTTP ", code, "; proactively renewing token/edge...");
				if (tryHealSession(session, code, "Mid-stream HTTP " + code)) {
					OpenResult renewed = openUpstreamConnection(session, session.activeMasterUrl, null, true);
					conn = renewed.conn;
					if (renewed.statusCode >= 200 && renewed.statusCode < 300) {
						byte[] body = readBoundedBytes(conn.getInputStream(), MAX_MANIFEST_BYTES);
						String trimmed = stripBom(new String(body, StandardCharsets.UTF_8)).trim();
						if (trimmed.contains("#EXT-X-STREAM-INF")) {
							String child = extractFirstVariantUri(renewed.finalUrl, trimmed);
							if (child != null) {
								conn.disconnect();
								conn = null;
								OpenResult childOpen = openUpstreamConnection(session, child, null, true);
								conn = childOpen.conn;
								if (childOpen.statusCode >= 200 && childOpen.statusCode < 300) {
									byte[] cb = readBoundedBytes(conn.getInputStream(), MAX_MANIFEST_BYTES);
									String ct = stripBom(new String(cb, StandardCharsets.UTF_8)).trim();
									if (ct.startsWith("#EXTM3U") && ct.contains("#EXTINF")) {
										track.activeUpstreamUrl = childOpen.finalUrl;
										track.lastGoodBody = rewriteAndSanitizeHls(session, childOpen.finalUrl, ct);
										track.lastPolledSig = computeLivePlaylistSignature(ct);
										track.lastGoodUptimeMs = SystemClock.elapsedRealtime();
										track.consecutiveCushions = 0;
									}
								}
							}
						} else if (trimmed.startsWith("#EXTM3U") && trimmed.contains("#EXTINF")) {
							track.activeUpstreamUrl = renewed.finalUrl;
							track.lastGoodBody = rewriteAndSanitizeHls(session, renewed.finalUrl, trimmed);
							track.lastPolledSig = computeLivePlaylistSignature(trimmed);
							track.lastGoodUptimeMs = SystemClock.elapsedRealtime();
							track.consecutiveCushions = 0;
						}
					}
				}
			}
		} catch (Throwable ignored) {
		} finally {
			if (conn != null) {
				try { conn.disconnect(); } catch (Throwable ignored) {}
			}
		}
	}

	private static boolean tryServeCachedPlaylistCushion(
			@NonNull ProxySession session,
			@NonNull String playerRequestedUrl,
			@NonNull OutputStream out,
			@Nullable String rangeHeader,
			boolean headOnly,
			@NonNull String glitchReason) throws IOException {
		LivePlaylistTrack track = session.liveTracks.get(playerRequestedUrl);
		if (track == null) return false;
		byte[] cached = track.lastGoodBody;
		long ageMs = SystemClock.elapsedRealtime() - track.lastGoodUptimeMs;
		if (cached != null && ageMs >= 0L && ageMs <= 14_000L && track.consecutiveCushions < 2) {
			track.consecutiveCushions++;
			Log.w("[PHOENIX_PROXY] Cushioned transient live playlist glitch (", glitchReason,
					") with last-good playlist #", track.consecutiveCushions);
			writeBufferedResponse(out, cached, "application/vnd.apple.mpegurl", rangeHeader, headOnly);
			return true;
		}
		return false;
	}

	private static void evictFailedPinnedIp(@NonNull ProxySession session, @NonNull String targetUrl) {
		try {
			String host = new URL(targetUrl).getHost();
			if (host == null) return;
			String removed = session.hostPinnedIp.remove(host.toLowerCase(Locale.ROOT));
			if (removed != null) session.failedPinnedIps.add(removed);
		} catch (Throwable ignored) {
		}
	}

	private boolean tryPinAlternateIpViaDoH(@NonNull ProxySession session,
											@NonNull String targetUrl,
											@NonNull IOException ioe) {
		try {
			URL u = new URL(targetUrl);
			String host = u.getHost();
			if (host == null || GlobalMirrorResolver.isIpLiteral(host)) {
				session.dohTried = true;
				return false;
			}
			String failedIp = GlobalMirrorResolver.extractFailedIpFromError(ioe);
			if (failedIp != null) session.failedPinnedIps.add(failedIp);
			List<String> altIps = GlobalMirrorResolver.resolveAlternateIpsViaDoH(host, failedIp);
			for (String altIp : altIps) {
				if (session.closed) return false;
				if (session.failedPinnedIps.contains(altIp)) continue;
				Log.i("[PHOENIX_DOH] Testing DoH alternate IP ", altIp, " for ", host);
				session.hostPinnedIp.put(host.toLowerCase(Locale.ROOT), altIp);
				session.dohTried = true;
				return true;
			}
			session.dohTried = true;
		} catch (Throwable ignored) {
			session.dohTried = true;
		}
		return false;
	}

	private boolean tryHealSession(@NonNull ProxySession session, int httpCode, @NonNull String reason) {
		// Synchronize on session.healLock so concurrent 403 requests WAIT for Thread 1's heal
		// and reuse the winning mirror/headers instead of racing and falsely killing the session!
		synchronized (session.healLock) {
			if (session.closed) return false;
			long now = SystemClock.elapsedRealtime();
			if (session.lastHealUptimeMs > 0L && (now - session.lastHealUptimeMs) < 12_000L) {
				return session.lastHealSucceeded;
			}
			session.lastHealUptimeMs = now;
			session.lastHealSucceeded = false;

			Log.i("[PHOENIX_PROXY] Healing ", session.originalUrl, " after ", reason);
			IptvStreamProfile.ParsedRequest req = IptvStreamProfile.parse(session.originalUrl);

			IptvStreamProfile.NegotiationResult res = null;
			if (httpCode == 401 || httpCode == 403 || httpCode == 406 || httpCode == 451) {
				// If a previously cached profile got rejected, unlock profile re-negotiation
				if (!IptvStreamProfile.hasMultiNodeHint(req.cleanUrl)) {
					IptvStreamProfile.invalidateVerifiedHostProfile(req.cleanUri);
				}
				if (!IptvStreamProfile.hasVerifiedHostProfile(req.cleanUri)) {
					res = IptvStreamProfile.negotiate(req, session.itemUserAgent, session.activeProfileIndex);
				}
			}
			if (res == null || !res.success) {
				res = IptvStreamProfile.negotiateMirrorsWithGlobal(
						req, session.channelName, session.itemUserAgent, session.siblingMirrors);
			}
			if (res != null && res.success) {
				session.upstreamDead = false;
				session.lastHealSucceeded = true;
				session.activeMasterUrl = res.resolvedUri.toString();
				session.activeHeaders = new LinkedHashMap<>(res.headers);
				session.activeProfileIndex = res.profileIndex;
				String cookie = res.headers.get("Cookie");
				if (cookie != null && !cookie.isEmpty()) {
					mergeCookies(cookie, session.cookies);
				}
				Log.i("[PHOENIX_PROXY] Healed session ", session.id, " -> ", session.activeMasterUrl,
						" (", res.summary, ")");
				return true;
			}
			session.lastError = "All profiles & mirrors failed (" + reason + ")";
			return false;
		}
	}

	// =========================================================================
	// Phoenix v7.3: Binary A/V Variant Inspector + Continuous MPEG-TS Stitcher
	// =========================================================================

	private static final class MasterVariant {
		@NonNull final String streamInfLine;
		@NonNull final String uriLine;
		@NonNull final String resolvedUrl;
		final long bandwidth;

		MasterVariant(@NonNull String streamInfLine, @NonNull String uriLine,
					  @NonNull String resolvedUrl, long bandwidth) {
			this.streamInfLine = streamInfLine;
			this.uriLine = uriLine;
			this.resolvedUrl = resolvedUrl;
			this.bandwidth = bandwidth;
		}
	}

	private static final class TsAvSummary {
		final boolean isMpegTs;
		final boolean hasVideo;
		final boolean hasAudio;
		@NonNull final String codecsDesc;

		TsAvSummary(boolean isMpegTs, boolean hasVideo, boolean hasAudio, @NonNull String codecsDesc) {
			this.isMpegTs = isMpegTs;
			this.hasVideo = hasVideo;
			this.hasAudio = hasAudio;
			this.codecsDesc = codecsDesc;
		}
	}

	@NonNull
	private static List<MasterVariant> parseMasterVariants(@NonNull String baseUrl, @NonNull String[] lines) {
		List<MasterVariant> out = new ArrayList<>();
		for (int i = 0; i < lines.length; i++) {
			String line = lines[i].trim();
			if (!line.startsWith("#EXT-X-STREAM-INF:")) continue;
			String uriLine = findNextNonCommentLine(lines, i + 1);
			if (uriLine == null) continue;
			String abs = resolveUrl(baseUrl, uriLine);
			if (abs == null) continue;
			long bw = 0L;
			Matcher bm = BANDWIDTH_ATTR.matcher(line);
			if (bm.find()) {
				try { bw = Long.parseLong(bm.group(1)); } catch (NumberFormatException ignored) {}
			}
			out.add(new MasterVariant(line, uriLine, abs, bw));
		}
		return out;
	}

	@NonNull
	private static List<String> collectBackupVariantUrls(@NonNull List<MasterVariant> variants,
														 @NonNull MasterVariant primary) {
		List<MasterVariant> others = new ArrayList<>(variants.size());
		for (MasterVariant v : variants) {
			if (!v.resolvedUrl.equals(primary.resolvedUrl) && v.bandwidth >= 350_000L) {
				others.add(v);
			}
		}
		others.sort((a, b) -> Long.compare(b.bandwidth, a.bandwidth));
		List<String> urls = new ArrayList<>(Math.min(3, others.size()));
		for (int i = 0; i < others.size() && urls.size() < 3; i++) {
			urls.add(others.get(i).resolvedUrl);
		}
		return urls;
	}

	private static void recordSegmentClockInfo(@NonNull ProxySession session,
											   @NonNull String segUrl,
											   @NonNull byte[] segBytes) {
		int len = segBytes.length;
		int start = findMpegTsSyncOffset(segBytes, len);
		if (start < 0) return;
		long firstPts = -1L;
		long lastPts = -1L;
		int pmtSig = 1;
		int headEnd = Math.min(len, start + 188 * 48);
		for (int off = start; off + 188 <= headEnd; off += 188) {
			if (segBytes[off] != 0x47) continue;
			boolean pusi = (segBytes[off + 1] & 0x40) != 0;
			if (!pusi) continue;
			int pid = ((segBytes[off + 1] & 0x1F) << 8) | (segBytes[off + 2] & 0xFF);
			int afc = (segBytes[off + 3] & 0x30) >>> 4;
			if (afc != 1 && afc != 3) continue;
			int pOff = off + 4 + ((afc == 3) ? (1 + (segBytes[off + 4] & 0xFF)) : 0);
			if (pOff + 14 <= off + 188 && segBytes[pOff] == 0x00 && segBytes[pOff + 1] == 0x00
					&& segBytes[pOff + 2] == 0x01) {
				int sid = segBytes[pOff + 3] & 0xFF;
				if (sid >= 0xC0 && sid <= 0xEF && (segBytes[pOff + 6] & 0xC0) == 0x80) {
					int flags = (segBytes[pOff + 7] >>> 6) & 0x03;
					int hLen = segBytes[pOff + 8] & 0xFF;
					if ((flags == 0x02 || flags == 0x03) && hLen >= 5
							&& TsPacketStitcher.hasValidPtsMarkers(segBytes, pOff + 9)) {
						firstPts = TsPacketStitcher.decodePts(segBytes, pOff + 9);
						pmtSig = 31 * pmtSig + pid;
						break;
					}
				}
			}
		}
		int tailStart = Math.max(start, len - ((len - start) % 188) - 188 * 64);
		for (int off = tailStart; off + 188 <= len; off += 188) {
			if (segBytes[off] != 0x47) continue;
			boolean pusi = (segBytes[off + 1] & 0x40) != 0;
			if (!pusi) continue;
			int afc = (segBytes[off + 3] & 0x30) >>> 4;
			if (afc != 1 && afc != 3) continue;
			int pOff = off + 4 + ((afc == 3) ? (1 + (segBytes[off + 4] & 0xFF)) : 0);
			if (pOff + 14 <= off + 188 && segBytes[pOff] == 0x00 && segBytes[pOff + 1] == 0x00
					&& segBytes[pOff + 2] == 0x01) {
				int sid = segBytes[pOff + 3] & 0xFF;
				if (sid >= 0xC0 && sid <= 0xEF && (segBytes[pOff + 6] & 0xC0) == 0x80) {
					int flags = (segBytes[pOff + 7] >>> 6) & 0x03;
					int hLen = segBytes[pOff + 8] & 0xFF;
					if ((flags == 0x02 || flags == 0x03) && hLen >= 5
							&& TsPacketStitcher.hasValidPtsMarkers(segBytes, pOff + 9)) {
						lastPts = TsPacketStitcher.decodePts(segBytes, pOff + 9);
					}
				}
			}
		}
		if (firstPts >= 0L) {
			if (lastPts < 0L) lastPts = firstPts;
			session.segmentClockCache.put(segmentIdentityKey(segUrl),
					new SegmentClockInfo(firstPts, lastPts, pmtSig));
		}
	}

	@Nullable
	private String buildBinaryVerifiedSingleVariantMaster(@NonNull ProxySession session,
														  @NonNull String baseUrl,
														  @NonNull String[] lines) {
		List<MasterVariant> variants = parseMasterVariants(baseUrl, lines);
		if (variants.size() <= 1) return null;

		MasterVariant best = selectBestAvVariantBinary(session, baseUrl, variants);
		if (best == null) return null;
		List<String> backups = collectBackupVariantUrls(variants, best);
		verifiedAvChildCache.put(session.originalUrl,
				new VerifiedChildEntry(best.resolvedUrl, backups, SystemClock.elapsedRealtime()));

		StringBuilder sb = new StringBuilder(256);
		sb.append("#EXTM3U\n#EXT-X-VERSION:3\n");
		sb.append(best.streamInfLine).append('\n');
		sb.append(best.uriLine).append('\n');
		return sb.toString();
	}

	@Nullable
	private MasterVariant selectBestAvVariantBinary(@NonNull ProxySession session,
													@NonNull String baseUrl,
													@NonNull List<MasterVariant> variants) {
		List<MasterVariant> sorted = new ArrayList<>(variants);
		// Probe highest-bandwidth variants first (video+audio HD renditions sit at the top)
		sorted.sort((a, b) -> Long.compare(b.bandwidth, a.bandwidth));

		StringBuilder diag = new StringBuilder();
		MasterVariant fallbackVideoOnly = null;
		int tested = 0;
		for (MasterVariant v : sorted) {
			if (session.closed || tested >= 4) break;
			tested++;
			TsAvSummary av = probeVariantFirstSegmentAv(session, v.resolvedUrl);
			if (diag.length() > 0) diag.append("; ");
			diag.append("bw=").append(v.bandwidth).append("[ts=").append(av.isMpegTs)
					.append(",V=").append(av.hasVideo).append(",A=").append(av.hasAudio)
					.append(',').append(av.codecsDesc).append(']');
			if (av.hasVideo && av.hasAudio) {
				Log.i("[PHOENIX_TS_PROBE] Verified A/V variant bw=", v.bandwidth,
						" (", av.codecsDesc, ") for ", baseUrl, " | probed=[", diag, "]");
				return v;
			}
			if (av.hasVideo && fallbackVideoOnly == null) {
				fallbackVideoOnly = v;
			}
		}
		Log.w("[PHOENIX_TS_PROBE] No variant had both V+A for ", baseUrl, " | probed=[", diag, "]");
		return fallbackVideoOnly;
	}

	@NonNull
	private TsAvSummary probeVariantFirstSegmentAv(@NonNull ProxySession session, @NonNull String childPlaylistUrl) {
		HttpURLConnection conn = null;
		try {
			OpenResult open = openUpstreamConnection(session, childPlaylistUrl, null, true);
			conn = open.conn;
			if (open.statusCode < 200 || open.statusCode >= 300) {
				return new TsAvSummary(false, false, false, "http" + open.statusCode);
			}
			byte[] body = readBoundedBytes(conn.getInputStream(), MAX_MANIFEST_BYTES);
			conn.disconnect();
			conn = null;
			String trimmed = stripBom(new String(body, StandardCharsets.UTF_8)).trim();
			if (trimmed.contains("#EXT-X-MAP:")) {
				return new TsAvSummary(false, true, true, "fmp4");
			}
			if (trimmed.contains("METHOD=AES-128") || trimmed.contains("METHOD=SAMPLE-AES")) {
				return new TsAvSummary(false, true, true, "aes");
			}
			List<String> segs = extractAllMediaSegmentUris(open.finalUrl, trimmed);
			if (segs.isEmpty()) return new TsAvSummary(false, false, false, "empty");
			String segUrl = segs.get(Math.max(0, segs.size() - 2));
			OpenResult sOpen = openUpstreamConnection(session, segUrl, "bytes=0-65535", true);
			conn = sOpen.conn;
			if (sOpen.statusCode == 416) {
				conn.disconnect();
				sOpen = openUpstreamConnection(session, segUrl, null, true);
				conn = sOpen.conn;
			}
			if (sOpen.statusCode < 200 || sOpen.statusCode >= 300) {
				return new TsAvSummary(false, false, false, "segHttp" + sOpen.statusCode);
			}
			byte[] sample = readBoundedBytes(conn.getInputStream(), 65536);
			return inspectTsAvPresence(sample, sample.length);
		} catch (Throwable ex) {
			return new TsAvSummary(false, false, false, ex.getClass().getSimpleName());
		} finally {
			if (conn != null) try { conn.disconnect(); } catch (Throwable ignored) {}
		}
	}

	@NonNull
	private static List<String> extractAllMediaSegmentUris(@NonNull String baseUrl, @NonNull String m3u8Text) {
		List<String> out = new ArrayList<>();
		for (String raw : m3u8Text.split("\r?\n")) {
			String line = raw.trim();
			if (line.isEmpty() || line.startsWith("#")) continue;
			String abs = resolveUrl(baseUrl, line);
			if (abs != null) out.add(abs);
		}
		return out;
	}

	private static int findMpegTsSyncOffset(@NonNull byte[] buf, int len) {
		return findMpegTsSyncOffsetFrom(buf, 0, len);
	}

	private static int findMpegTsSyncOffsetFrom(@NonNull byte[] buf, int fromOff, int len) {
		int scanMax = Math.min(len - 189, fromOff + 2048);
		for (int off = fromOff; off < scanMax; off++) {
			if (buf[off] == 0x47 && buf[off + 188] == 0x47) {
				if (off + 376 >= len || buf[off + 376] == 0x47) return off;
			}
		}
		return -1;
	}

	@NonNull
	private static TsAvSummary inspectTsAvPresence(@NonNull byte[] buf, int len) {
		int start = findMpegTsSyncOffset(buf, len);
		if (start < 0) return new TsAvSummary(false, false, false, "non-ts");

		java.util.Set<Integer> pmtPids = new java.util.HashSet<>();
		java.util.Set<Integer> videoPids = new java.util.HashSet<>();
		java.util.Set<Integer> audioPids = new java.util.HashSet<>();
		boolean hasVideoPes = false;
		boolean hasAudioPes = false;
		String vLabel = "";
		String aLabel = "";

		for (int off = start; off + 188 <= len; off += 188) {
			if (buf[off] != 0x47) continue;
			boolean pusi = (buf[off + 1] & 0x40) != 0;
			int pid = ((buf[off + 1] & 0x1F) << 8) | (buf[off + 2] & 0xFF);
			int afc = (buf[off + 3] & 0x30) >>> 4;
			if (afc == 0 || afc == 2) continue;
			int pOff = off + 4;
			if (afc == 3) pOff += 1 + (buf[pOff] & 0xFF);
			if (pOff >= off + 188) continue;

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
			if (pmtPids.contains(pid) && pusi) {
				int ptr = buf[pOff] & 0xFF;
				int sec = pOff + 1 + ptr;
				if (sec + 12 < off + 188 && (buf[sec] & 0xFF) == 0x02) {
					int secLen = ((buf[sec + 1] & 0x0F) << 8) | (buf[sec + 2] & 0xFF);
					int progInfoLen = ((buf[sec + 10] & 0x0F) << 8) | (buf[sec + 11] & 0xFF);
					int end = Math.min(off + 188, sec + 3 + secLen - 4);
					int pos = sec + 12 + progInfoLen;
					while (pos + 5 <= end) {
						int st = buf[pos] & 0xFF;
						int esPid = ((buf[pos + 1] & 0x1F) << 8) | (buf[pos + 2] & 0xFF);
						int esInfoLen = ((buf[pos + 3] & 0x0F) << 8) | (buf[pos + 4] & 0xFF);
						if (st == 0x1B) { videoPids.add(esPid); vLabel = "H264"; }
						else if (st == 0x24) { videoPids.add(esPid); vLabel = "HEVC"; }
						else if (st == 0x01 || st == 0x02 || st == 0x10) { videoPids.add(esPid); if (vLabel.isEmpty()) vLabel = "MPEGV"; }
						else if (st == 0x0F) { audioPids.add(esPid); aLabel = "AAC"; }
						else if (st == 0x11) { audioPids.add(esPid); aLabel = "LATM"; }
						else if (st == 0x03 || st == 0x04) { audioPids.add(esPid); if (aLabel.isEmpty()) aLabel = "MP2/3"; }
						else if (st == 0x81 || st == 0x87) { audioPids.add(esPid); if (aLabel.isEmpty()) aLabel = "AC3"; }
						pos += 5 + esInfoLen;
					}
				}
				continue;
			}
			if (videoPids.contains(pid)) hasVideoPes = true;
			if (audioPids.contains(pid)) hasAudioPes = true;
			if (pusi && pOff + 4 <= off + 188 && buf[pOff] == 0x00 && buf[pOff + 1] == 0x00 && buf[pOff + 2] == 0x01) {
				int sid = buf[pOff + 3] & 0xFF;
				if (sid >= 0xE0 && sid <= 0xEF) hasVideoPes = true;
				else if ((sid >= 0xC0 && sid <= 0xDF) || sid == 0xBD) hasAudioPes = true;
			}
		}
		boolean hasV = !videoPids.isEmpty() || hasVideoPes;
		boolean hasA = !audioPids.isEmpty() || hasAudioPes;
		String desc = (vLabel.isEmpty() ? (hasV ? "V" : "-") : vLabel) + "+" + (aLabel.isEmpty() ? (hasA ? "A" : "-") : aLabel);
		return new TsAvSummary(true, hasV, hasA, desc);
	}

	// =========================================================================
	// Phoenix v7.5: ISO/IEC 13818-1 Inline MPEG-TS Split/Partial PMT Healer
	// Fixes Adobe Media Server / OSMF / Wowza streams where the first PMT in a
	// .ts segment declares ONLY Video OR ONLY Audio (google/ExoPlayer#4167),
	// causing Media3 TsExtractor to lock out the missing track permanently!
	// =========================================================================

	private static int computeMpeg2Crc32(@NonNull byte[] data, int off, int len) {
		int crc = 0xFFFFFFFF;
		for (int i = off; i < off + len; i++) {
			crc ^= (data[i] & 0xFF) << 24;
			for (int b = 0; b < 8; b++) {
				if ((crc & 0x80000000) != 0) {
					crc = (crc << 1) ^ 0x04C11DB7;
				} else {
					crc <<= 1;
				}
			}
		}
		return crc;
	}

	private static int esStreamCategory(int streamType) {
		// 0 = Video, 1 = Audio, 2 = Other/Metadata (deterministic canonical PMT ordering!)
		if (streamType == 0x1B || streamType == 0x24 || streamType == 0x01
				|| streamType == 0x02 || streamType == 0x10) {
			return 0;
		}
		if (streamType == 0x0F || streamType == 0x11 || streamType == 0x03
				|| streamType == 0x04 || streamType == 0x81 || streamType == 0x87) {
			return 1;
		}
		return 2;
	}

	@NonNull
	private static byte[] healPartialMpegTsPmt(@NonNull ProxySession session, @NonNull byte[] rawSeg) {
		int len = rawSeg.length;
		int start = findMpegTsSyncOffset(rawSeg, len);
		if (start < 0) return rawSeg; // Non-TS (fMP4 / raw AAC / MP3) -> zero-copy passthrough

		java.util.Set<Integer> pmtPids = new java.util.HashSet<>();
		List<Integer> pmtOffsets = new ArrayList<>(8);
		List<List<Integer>> perPmtOrderedPids = new ArrayList<>(8);
		LinkedHashMap<Integer, byte[]> mergedEs = new LinkedHashMap<>();
		LinkedHashMap<Integer, Integer> inferredPesTypes = new LinkedHashMap<>();

		int progNum = 1;
		int pcrPid = 0x1FFF;
		int observedPcrPid = 0x1FFF;
		byte versionByte = (byte) 0xC1;
		byte[] progInfoBytes = new byte[0];

		for (int off = start; off + 188 <= len; off += 188) {
			if (rawSeg[off] != 0x47) continue;
			boolean pusi = (rawSeg[off + 1] & 0x40) != 0;
			int pid = ((rawSeg[off + 1] & 0x1F) << 8) | (rawSeg[off + 2] & 0xFF);
			if (pid == 0x1FFF) continue;
			int afc = (rawSeg[off + 3] & 0x30) >>> 4;
			if ((afc == 2 || afc == 3) && observedPcrPid == 0x1FFF) {
				int aLen = rawSeg[off + 4] & 0xFF;
				if (aLen >= 7 && (rawSeg[off + 5] & 0x10) != 0) {
					observedPcrPid = pid;
				}
			}
			if (afc != 1 && afc != 3) continue;
			int pOff = off + 4;
			if (afc == 3) pOff += 1 + (rawSeg[off + 4] & 0xFF);
			if (pOff >= off + 188) continue;

			if (pid == 0x0000 && pusi) {
				int ptr = rawSeg[pOff] & 0xFF;
				int sec = pOff + 1 + ptr;
				if (sec + 8 < off + 188 && (rawSeg[sec] & 0xFF) == 0x00) {
					int secLen = ((rawSeg[sec + 1] & 0x0F) << 8) | (rawSeg[sec + 2] & 0xFF);
					int end = Math.min(off + 188, sec + 3 + secLen - 4);
					for (int pos = sec + 8; pos + 4 <= end; pos += 4) {
						int pn = ((rawSeg[pos] & 0xFF) << 8) | (rawSeg[pos + 1] & 0xFF);
						int pPid = ((rawSeg[pos + 2] & 0x1F) << 8) | (rawSeg[pos + 3] & 0xFF);
						if (pn != 0) pmtPids.add(pPid);
					}
				}
				continue;
			}

			if (pmtPids.contains(pid) && pusi) {
				int ptr = rawSeg[pOff] & 0xFF;
				int sec = pOff + 1 + ptr;
				if (sec + 12 < off + 188 && (rawSeg[sec] & 0xFF) == 0x02) {
					int secLen = ((rawSeg[sec + 1] & 0x0F) << 8) | (rawSeg[sec + 2] & 0xFF);
					if (sec + 3 + secLen <= off + 188 && secLen >= 13) {
						pmtOffsets.add(off);
						int curPn = ((rawSeg[sec + 3] & 0xFF) << 8) | (rawSeg[sec + 4] & 0xFF);
						int curPcr = ((rawSeg[sec + 8] & 0x1F) << 8) | (rawSeg[sec + 9] & 0xFF);
						int progInfoLen = ((rawSeg[sec + 10] & 0x0F) << 8) | (rawSeg[sec + 11] & 0xFF);
						if (curPn != 0) progNum = curPn;
						if (curPcr != 0x1FFF) pcrPid = curPcr;
						versionByte = (byte) (rawSeg[sec + 5] | 0xC1);
						int end = sec + 3 + secLen - 4;
						if (progInfoBytes.length == 0 && progInfoLen > 0 && sec + 12 + progInfoLen <= end) {
							progInfoBytes = new byte[progInfoLen];
							System.arraycopy(rawSeg, sec + 12, progInfoBytes, 0, progInfoLen);
						}
						int pos = sec + 12 + progInfoLen;
						List<Integer> thisPmtPids = new ArrayList<>(4);
						while (pos + 5 <= end) {
							int esPid = ((rawSeg[pos + 1] & 0x1F) << 8) | (rawSeg[pos + 2] & 0xFF);
							int esInfoLen = ((rawSeg[pos + 3] & 0x0F) << 8) | (rawSeg[pos + 4] & 0xFF);
							int entryLen = 5 + esInfoLen;
							if (pos + entryLen > end) break;
							byte[] entry = new byte[entryLen];
							System.arraycopy(rawSeg, pos, entry, 0, entryLen);
							thisPmtPids.add(esPid);
							if (!mergedEs.containsKey(esPid) || entryLen > mergedEs.get(esPid).length) {
								mergedEs.put(esPid, entry);
							}
							pos += entryLen;
						}
						perPmtOrderedPids.add(thisPmtPids);
					}
				}
				continue;
			}

			// Also detect unannounced Video/Audio PES PIDs (e.g. audio or video present before its PMT arrives)
			if (pusi && !inferredPesTypes.containsKey(pid) && pOff + 9 <= off + 188
					&& rawSeg[pOff] == 0x00 && rawSeg[pOff + 1] == 0x00 && rawSeg[pOff + 2] == 0x01) {
				int sid = rawSeg[pOff + 3] & 0xFF;
				if (sid >= 0xE0 && sid <= 0xEF) {
					inferredPesTypes.put(pid, 0x1B); // H.264 AVC default
				} else if (sid >= 0xC0 && sid <= 0xDF) {
					int pesHdrLen = ((rawSeg[pOff + 6] & 0xC0) == 0x80) ? (9 + (rawSeg[pOff + 8] & 0xFF)) : 9;
					int esStart = pOff + pesHdrLen;
					int audioType = 0x0F; // AAC-ADTS default
					if (esStart + 2 <= off + 188 && (rawSeg[esStart] & 0xFF) == 0xFF) {
						int b1 = rawSeg[esStart + 1] & 0xFF;
						if ((b1 & 0xF6) == 0xF0) audioType = 0x0F; // ADTS sync 1111 1111 1111 x00x
						else if ((b1 & 0xE0) == 0xE0) audioType = 0x03; // MPEG-1/2 Layer 1/2/3 audio
					}
					inferredPesTypes.put(pid, audioType);
				}
			}
		}

		if (pmtOffsets.isEmpty() || perPmtOrderedPids.isEmpty()) return rawSeg;

		// Merge any PES PIDs observed in this segment that were omitted from the PMT(s)
		for (Map.Entry<Integer, Integer> inf : inferredPesTypes.entrySet()) {
			int esPid = inf.getKey();
			if (esPid == 0 || pmtPids.contains(esPid)) continue;
			if (!mergedEs.containsKey(esPid)) {
				int st = inf.getValue();
				mergedEs.put(esPid, new byte[]{
						(byte) st,
						(byte) (0xE0 | ((esPid >>> 8) & 0x1F)),
						(byte) (esPid & 0xFF),
						(byte) 0xF0,
						(byte) 0x00
				});
			}
		}

		// Merge with previously observed complete A/V ES entries in this session (cross-segment continuity)
		synchronized (session.knownPmtEsEntries) {
			for (Map.Entry<Integer, byte[]> e : mergedEs.entrySet()) {
				session.knownPmtEsEntries.putIfAbsent(e.getKey(), e.getValue());
			}
			for (Map.Entry<Integer, byte[]> e : session.knownPmtEsEntries.entrySet()) {
				mergedEs.putIfAbsent(e.getKey(), e.getValue());
			}
		}

		// Deterministic canonical ES ordering: Video first (ascending PID), Audio second, Others third.
		// Prevents HlsMediaSource SampleQueueMappingException when segments flip [Audio,Video] vs [Video,Audio]!
		List<Map.Entry<Integer, byte[]>> sortedEs = new ArrayList<>(mergedEs.entrySet());
		sortedEs.sort((a, b) -> {
			int ca = esStreamCategory(a.getValue()[0] & 0xFF);
			int cb = esStreamCategory(b.getValue()[0] & 0xFF);
			if (ca != cb) return Integer.compare(ca, cb);
			return Integer.compare(a.getKey(), b.getKey());
		});
		List<Integer> canonicalPidOrder = new ArrayList<>(sortedEs.size());
		for (Map.Entry<Integer, byte[]> e : sortedEs) canonicalPidOrder.add(e.getKey());

		// Fast zero-copy path: touch nothing ONLY if EVERY PMT in the segment already declares
		// ALL ES PIDs cleanly (never skip healing when PMT #2 mid-segment is partial!).
		boolean allPmtsComplete = true;
		for (List<Integer> pmtList : perPmtOrderedPids) {
			if (!pmtList.containsAll(canonicalPidOrder)) {
				allPmtsComplete = false;
				break;
			}
		}
		if (allPmtsComplete) {
			return rawSeg;
		}

		// Build complete merged canonical single-packet PMT section
		int esTotalBytes = 0;
		for (Map.Entry<Integer, byte[]> e : sortedEs) esTotalBytes += e.getValue().length;
		int sectionLen = 9 + progInfoBytes.length + esTotalBytes + 4;
		int fullSecLen = 3 + sectionLen;
		if (fullSecLen > 183) return rawSeg; // Multi-packet PMT (rare); leave untouched

		// Use actual PCR-carrying PID observed in this segment so clock sync never drifts across segments
		if (observedPcrPid != 0x1FFF) {
			pcrPid = observedPcrPid;
		} else if (pcrPid == 0x1FFF && !canonicalPidOrder.isEmpty()) {
			pcrPid = canonicalPidOrder.get(0);
		}

		byte[] sec = new byte[fullSecLen];
		sec[0] = 0x02; // table_id = PMT
		sec[1] = (byte) (0xB0 | ((sectionLen >>> 8) & 0x0F));
		sec[2] = (byte) (sectionLen & 0xFF);
		sec[3] = (byte) ((progNum >>> 8) & 0xFF);
		sec[4] = (byte) (progNum & 0xFF);
		sec[5] = versionByte;
		sec[6] = 0x00;
		sec[7] = 0x00;
		sec[8] = (byte) (0xE0 | ((pcrPid >>> 8) & 0x1F));
		sec[9] = (byte) (pcrPid & 0xFF);
		sec[10] = (byte) (0xF0 | ((progInfoBytes.length >>> 8) & 0x0F));
		sec[11] = (byte) (progInfoBytes.length & 0xFF);
		int wPos = 12;
		if (progInfoBytes.length > 0) {
			System.arraycopy(progInfoBytes, 0, sec, wPos, progInfoBytes.length);
			wPos += progInfoBytes.length;
		}
		for (Map.Entry<Integer, byte[]> e : sortedEs) {
			byte[] entry = e.getValue();
			System.arraycopy(entry, 0, sec, wPos, entry.length);
			wPos += entry.length;
		}
		int crc = computeMpeg2Crc32(sec, 0, wPos);
		sec[wPos]     = (byte) ((crc >>> 24) & 0xFF);
		sec[wPos + 1] = (byte) ((crc >>> 16) & 0xFF);
		sec[wPos + 2] = (byte) ((crc >>> 8) & 0xFF);
		sec[wPos + 3] = (byte) (crc & 0xFF);

		byte[] healed = rawSeg.clone();
		boolean replacedAny = false;
		for (int pmtOff : pmtOffsets) {
			int afc = (healed[pmtOff + 3] & 0x30) >>> 4;
			if (afc == 3 && (healed[pmtOff + 4] & 0xFF) >= 7 && (healed[pmtOff + 5] & 0x10) != 0) {
				continue;
			}
			int cc = healed[pmtOff + 3] & 0x0F;
			healed[pmtOff + 1] = (byte) (healed[pmtOff + 1] | 0x40); // PUSI = 1
			healed[pmtOff + 3] = (byte) (0x10 | cc);                 // payload only, preserve CC
			healed[pmtOff + 4] = 0x00;                               // pointer_field = 0
			System.arraycopy(sec, 0, healed, pmtOff + 5, fullSecLen);
			for (int k = pmtOff + 5 + fullSecLen; k < pmtOff + 188; k++) {
				healed[k] = (byte) 0xFF;
			}
			replacedAny = true;
		}

		if (replacedAny && !session.loggedPmtHeal) {
			session.loggedPmtHeal = true;
			StringBuilder esDesc = new StringBuilder();
			for (Map.Entry<Integer, byte[]> e : sortedEs) {
				if (esDesc.length() > 0) esDesc.append(", ");
				esDesc.append("pid=0x").append(Integer.toHexString(e.getKey()))
						.append("(type=0x").append(Integer.toHexString(e.getValue()[0] & 0xFF)).append(')');
			}
			Log.i("[PHOENIX_PMT_HEAL] Healed split/partial PMT for ", session.originalUrl,
					" | firstPmtPids=", perPmtOrderedPids.get(0), " -> canonical=[", esDesc,
					"], pcrPid=0x", Integer.toHexString(pcrPid));
		}
		return replacedAny ? healed : rawSeg;
	}

	/**
	 * Phoenix v7.6 Broadcast-Grade H.264 / MPEG-TS Visual Frame Seam Splicer.
	 * Eliminates 6���8s HLS segment-boundary macroblocks & visual artifacts via:
	 *  1. True ISO/IEC 13818-1 duplicate-CC detection (payload FNV-1a hash verify ��� never drops
	 *     real video packets when an encoder resets CC=0 mid-segment after a second PMT!).
	 *  2. Orphan PUSI=0 packet dropping at every segment seam (never glues stray bytes onto
	 *     Segment N's last frame).
	 *  3. H.264 Annex-B video PES frame-boundary analyzer:
	 *     - Trims incomplete/truncated trailing video PES at Segment N EOF.
	 *     - Deduplicates overlapping/repeated boundary video & audio PES (DTS/PTS <= last emitted).
	 *     - Skips broken leading open-GOP / pre-IDR non-IDR slices before a clean IDR keyframe.
	 *     - Injects a clean 188-byte H.264 AUD (00 00 00 01 09 F0) flush before Segment N+1's first
	 *       video PES when missing, plus cached SPS+PPS if an IDR omits parameter sets.
	 *  4. Canonical PAT/PMT stabilization (re-emits Segment 0's verified PAT+PMT with zero drift).
	 */
	private static final class TsPacketStitcher {
		private static final long PTS_MASK = 0x1FFFFFFFFL;
		private static final long TICKS_90K_2S = 2L * 90_000L;
		private static final long TICKS_90K_5S = 5L * 90_000L;
		private static final long TICKS_90K_30S = 30L * 90_000L;
		private static final long TICKS_90K_100MS = 9_000L;
		private static final long TICKS_90K_750MS = 750L * 90L;
		private static final long TICKS_90K_85MS = 7_650L;
		private static final long TICKS_90K_500MS = 45_000L;
		private static final long FRAME_STEP_TICKS = 3_600L; // 40ms safe join delta
		private static final int[] ADTS_SAMPLE_RATES = {
				96000, 88200, 64000, 48000, 44100, 32000, 24000, 22050, 16000, 12000, 11025, 8000, 7350
		};
		// Spec-verified ISO/IEC 14496-3 AAC-LC zero-spectral silent raw_data_blocks (1024 zero PCM samples)
		private static final byte[] AAC_LC_SILENT_MONO = {0x00, 0x00, 0x00, 0x07};
		private static final byte[] AAC_LC_SILENT_STEREO = {0x21, 0x00, 0x00, 0x00, 0x00, 0x1C};

		private final int[] nextCc = new int[8192];
		private final int[] prevRawCcInSeg = new int[8192];
		private final long[] prevRawHashInSeg = new long[8192];
		private final boolean[] seenPid = new boolean[8192];
		private final boolean[] seenFirstPusiInSeg = new boolean[8192];
		private final java.util.Set<Integer> pmtPids = new java.util.HashSet<>();
		private final java.util.Set<Integer> videoPids = new java.util.HashSet<>();
		private final java.util.Set<Integer> audioPids = new java.util.HashSet<>();
		private int primaryVideoPid = -1;
		private boolean primaryVideoIsH264 = false;
		private int primaryAudioPid = -1;

		// Learned H.264 SPS frame_num width & AAC-LC ADTS parameters for zero-glitch genlock
		private int spsFrameNumBits = 0;
		private int lastEmittedFrameNum = -1;
		private int learnedAacFreqIdx = -1;
		private int learnedAacChanCfg = -1;

		@Nullable private byte[] canonicalPatPacket;
		@Nullable private byte[] canonicalPmtPacket;
		@Nullable private byte[] cachedH264Sps;
		@Nullable private byte[] cachedH264Pps;

		private boolean hasLastEmittedPts = false;
		private long lastEmittedPts = 0L;
		private boolean hasLastVideoDts = false;
		private long lastEmittedVideoDts = 0L;
		private boolean hasLastAudioPts = false;
		private long lastEmittedAudioPts = 0L;
		private boolean prevSegmentTrimmedTail = false;
		private boolean lastSeamHadBreak = false;
		private long lastWriteElapsedMs = 0L;
		private long activeTimestampOffset = 0L;
		private int segmentsStitched = 0;
		private int timestampRebases = 0;
		private int seamLogsEmitted = 0;

		private static final class VideoPesUnit {
			final int startOff;
			int endOff;
			final long rawPts;
			final long rawDts;
			final int declaredPesLen;
			int actualEsBytes;
			boolean hasAud;
			boolean startsWithAud;
			boolean hasSps;
			boolean hasPps;
			boolean hasIdr;
			boolean hasRecoveryPointSei;
			boolean isISlice;
			boolean hasNonIdrSlice;
			int frameNum = -1;
			@NonNull String nalSummary = "";

			VideoPesUnit(int startOff, int endOff, long rawPts, long rawDts, int declaredPesLen) {
				this.startOff = startOff;
				this.endOff = endOff;
				this.rawPts = rawPts;
				this.rawDts = rawDts;
				this.declaredPesLen = declaredPesLen;
			}

			long sortTime() {
				return (rawDts >= 0L) ? rawDts : rawPts;
			}

			boolean isCleanRefresh() {
				return hasIdr || hasRecoveryPointSei || isISlice;
			}
		}

		boolean writeSegment(@NonNull ProxySession session, @NonNull byte[] rawSeg,
							 long targetDurSec, boolean backlogged,
							 @NonNull OutputStream out) throws IOException {
			long writeStartMs = SystemClock.elapsedRealtime();
			lastSeamHadBreak = false;
			byte[] seg = healPartialMpegTsPmt(session, rawSeg);
			int start = findMpegTsSyncOffset(seg, seg.length);
			if (start < 0) return false;
			rawSeg = seg;

			// 1. Discover PAT/PMT/Video/Audio PIDs early so seam analysis works on Segment 0 too
			discoverPidsFromSegment(rawSeg, start, rawSeg.length);

			// 2. Check for true upstream encoder clock reset (< -5s or > +30s)
			if (segmentsStitched > 0 && hasLastEmittedPts) {
				long firstRawPts = findFirstMediaPts(rawSeg, start, rawSeg.length);
				if (firstRawPts >= 0L) {
					long projected = (firstRawPts + activeTimestampOffset) & PTS_MASK;
					long signedDelta = signedPtsDiff(projected, lastEmittedPts);
					if (signedDelta < -TICKS_90K_5S || signedDelta > TICKS_90K_30S) {
						activeTimestampOffset = (lastEmittedPts + FRAME_STEP_TICKS - firstRawPts) & PTS_MASK;
						timestampRebases++;
					}
				}
			}

			// 3. H.264 Visual Frame Seam Analysis (Open-GOP Recovery SEI + Slice Header + frame_num!)
			int firstKeptVideoOff = -1;
			int stopVideoAtOff = Integer.MAX_VALUE;
			boolean needAudFlushBeforeVideo = false;
			boolean needSpsPpsBeforeVideo = false;
			long firstKeptVideoPts = -1L;
			long firstKeptVideoDts = -1L;
			long genlockAudioFloorPts = -1L;
			int droppedDupVideoPes = 0;
			int droppedPreIdrPes = 0;
			boolean trimmedTailPes = false;
			boolean frameNumGapDetected = false;
			long seamDtsGapMs = 0L;
			long segMediaDurationMs = Math.max(2000L, Math.min(12_000L, targetDurSec * 1000L));
			int videoUnitCount = 0;
			String firstKeptNalSummary = "";
			boolean firstKeptCleanRefresh = false;

			if (primaryVideoPid >= 0) {
				List<VideoPesUnit> units = scanVideoPesUnits(rawSeg, start, rawSeg.length, primaryVideoPid, primaryVideoIsH264);
				videoUnitCount = units.size();
				if (!units.isEmpty()) {
					int firstIdx = 0;
					int lastIdx = units.size() - 1;

					// Measure actual segment media duration for accurate PCR Leaky-Bucket pacing
					long tFirst = units.get(0).sortTime();
					long tLast = units.get(lastIdx).sortTime();
					if (tFirst >= 0L && tLast >= 0L) {
						long spanMs = signedPtsDiff(tLast, tFirst) / 90L;
						if (spanMs >= 1500L && spanMs <= 15_000L) {
							segMediaDurationMs = spanMs;
						}
					}

					// 3a. Tail guard: drop incomplete/dangling last video PES (truncated or 0 VCL slices)
					if (lastIdx > 0) {
						VideoPesUnit tail = units.get(lastIdx);
						boolean truncated = (tail.declaredPesLen > 0 && tail.actualEsBytes + 16 < tail.declaredPesLen);
						boolean noVcl = primaryVideoIsH264 && !tail.hasIdr && !tail.hasNonIdrSlice;
						if (truncated || noVcl) {
							stopVideoAtOff = tail.startOff;
							lastIdx--;
							trimmedTailPes = true;
						}
					}

					// 3b. Head seam alignment on Segment 1+ (dedup overlapping frames & Open-GOP/IDR recovery)
					if (segmentsStitched > 0 && hasLastVideoDts) {
						while (firstIdx <= lastIdx) {
							VideoPesUnit u = units.get(firstIdx);
							long t = u.sortTime();
							if (t < 0L) break;
							long proj = (t + activeTimestampOffset) & PTS_MASK;
							long diff = signedPtsDiff(proj, lastEmittedVideoDts);
							if (diff <= 0L && diff > -TICKS_90K_2S) {
								droppedDupVideoPes++;
								firstIdx++;
							} else {
								break;
							}
						}

						if (firstIdx <= lastIdx && primaryVideoIsH264) {
							VideoPesUnit firstU = units.get(firstIdx);
							long firstT = firstU.sortTime();
							long gapTicks = (firstT >= 0L)
									? signedPtsDiff((firstT + activeTimestampOffset) & PTS_MASK, lastEmittedVideoDts)
									: 0L;
							seamDtsGapMs = gapTicks / 90L;

							// Check H.264 frame_num continuity (catches silent mid-GOP ref drops!)
							if (!firstU.hasIdr && spsFrameNumBits >= 4 && spsFrameNumBits <= 16
									&& lastEmittedFrameNum >= 0 && firstU.frameNum >= 0) {
								int maxFn = 1 << spsFrameNumBits;
								int fnDelta = (firstU.frameNum - lastEmittedFrameNum) & (maxFn - 1);
								if (fnDelta > 2 && fnDelta < (maxFn - 2)) {
									frameNumGapDetected = true;
								}
							}

							// Snap forward ONLY when seam is genuinely broken AND a clean refresh frame
							// (IDR, Recovery Point SEI, or non-IDR I-slice) arrives within 750ms!
							boolean seamBroken = (gapTicks > TICKS_90K_100MS) || prevSegmentTrimmedTail || frameNumGapDetected;
							if (seamBroken) lastSeamHadBreak = true;
							if (!firstU.isCleanRefresh() && seamBroken) {
								int refreshIdx = -1;
								for (int k = firstIdx + 1; k <= lastIdx; k++) {
									VideoPesUnit cand = units.get(k);
									if (firstT >= 0L && cand.sortTime() >= 0L) {
										long span = signedPtsDiff(cand.sortTime(), firstT);
										if (span > TICKS_90K_750MS) break;
									}
									if (cand.isCleanRefresh()) {
										refreshIdx = k;
										break;
									}
								}
								if (refreshIdx > firstIdx) {
									droppedPreIdrPes = refreshIdx - firstIdx;
									firstIdx = refreshIdx;
								}
							}
						}
					}

					if (firstIdx <= lastIdx) {
						VideoPesUnit kept = units.get(firstIdx);
						VideoPesUnit lastKept = units.get(lastIdx);
						if (lastKept.frameNum >= 0) {
							lastEmittedFrameNum = lastKept.frameNum;
						}
						firstKeptVideoOff = kept.startOff;
						firstKeptNalSummary = kept.nalSummary;
						firstKeptCleanRefresh = kept.isCleanRefresh();
						firstKeptVideoPts = (kept.rawPts >= 0L) ? ((kept.rawPts + activeTimestampOffset) & PTS_MASK) : -1L;
						firstKeptVideoDts = (kept.rawDts >= 0L) ? ((kept.rawDts + activeTimestampOffset) & PTS_MASK) : -1L;
						// A/V Genlock: when video snaps forward across droppedPreIdrPes frames, align audio trim floor!
						if (droppedPreIdrPes > 0 && firstKeptVideoPts >= 0L) {
							genlockAudioFloorPts = (firstKeptVideoPts - 4_500L) & PTS_MASK;
						}
						if (segmentsStitched > 0 && primaryVideoIsH264) {
							needAudFlushBeforeVideo = !kept.startsWithAud;
							if (kept.isCleanRefresh() && (!kept.hasSps || !kept.hasPps)
									&& cachedH264Sps != null && cachedH264Pps != null) {
								needSpsPpsBeforeVideo = true;
							}
						}
					} else {
						firstKeptVideoOff = Integer.MAX_VALUE;
					}
				}
			}

			java.util.Arrays.fill(prevRawCcInSeg, -1);
			java.util.Arrays.fill(prevRawHashInSeg, 0L);
			java.util.Arrays.fill(seenFirstPusiInSeg, false);

			// Re-emit canonical Segment 0 PAT+PMT cleanly once at the start of Segment N+1 (0% table drift)
			if (segmentsStitched > 0 && canonicalPatPacket != null && canonicalPmtPacket != null) {
				emitSinglePacketWithCc(canonicalPatPacket.clone(), out);
				emitSinglePacketWithCc(canonicalPmtPacket.clone(), out);
			}

			// PCR-Paced Adaptive Leaky-Bucket target delivery duration:
			// - Startup burst (seg 0 & 1): 0ms pacing (full wire speed for instant lock-on!)
			// - Steady state: ~1.6x real-time (8s chunk paced smoothly over ~5.0s, leaving 3s headroom)
			// - Catch-up (backlogged): 3.0x real-time
			long totalSegBytes = Math.max(188L, rawSeg.length - start);
			long targetDeliveryMs = (segmentsStitched < 2)
					? 0L
					: (backlogged ? (segMediaDurationMs / 3L) : ((segMediaDurationMs * 5L) / 8L));
			long pacerStartMs = SystemClock.elapsedRealtime();

			byte[] pkt = new byte[188];
			int emitted = 0;
			int droppedOrphanPusi0 = 0;
			int droppedDupAudioPes = 0;
			int silentAacInjected = 0;
			int ccResetsHealed = 0;
			boolean skippingAudioPes = false;
			boolean checkedAudioGapInSeg = false;
			boolean emittedSeamInjections = false;

			for (int off = start; off + 188 <= rawSeg.length; off += 188) {
				if (rawSeg[off] != 0x47) {
					int resync = findMpegTsSyncOffsetFrom(rawSeg, off + 1, rawSeg.length);
					if (resync < 0) break;
					off = resync - 188;
					continue;
				}
				System.arraycopy(rawSeg, off, pkt, 0, 188);

				int pid = ((pkt[1] & 0x1F) << 8) | (pkt[2] & 0xFF);
				if (pid == 0x1FFF) {
					out.write(pkt, 0, 188);
					emitted++;
					continue;
				}

				boolean pusi = (pkt[1] & 0x40) != 0;
				int afc = (pkt[3] & 0x30) >>> 4;
				int rawCc = pkt[3] & 0x0F;
				boolean hasPayload = (afc == 1 || afc == 3);
				boolean hasAdapt = (afc == 2 || afc == 3);
				boolean isPatOrPmt = (pid == 0x0000 || pmtPids.contains(pid));

				if (isPatOrPmt) {
					if (segmentsStitched == 0) {
						if (pid == 0x0000 && pusi && canonicalPatPacket == null) {
							canonicalPatPacket = pkt.clone();
						} else if (pmtPids.contains(pid) && pusi && canonicalPmtPacket == null) {
							canonicalPmtPacket = pkt.clone();
						}
					} else if (canonicalPatPacket != null && canonicalPmtPacket != null) {
						continue;
					}
				}

				if (pid == primaryVideoPid) {
					if (firstKeptVideoOff >= 0 && off < firstKeptVideoOff) {
						continue;
					}
					if (off >= stopVideoAtOff) {
						continue;
					}
					if (segmentsStitched > 0 && !emittedSeamInjections && off == firstKeptVideoOff) {
						emittedSeamInjections = true;
						if (needAudFlushBeforeVideo) {
							emitAudFlushPacket(primaryVideoPid, out);
						}
						if (needSpsPpsBeforeVideo && cachedH264Sps != null && cachedH264Pps != null) {
							emitSpsPpsPesPacket(primaryVideoPid, cachedH264Sps, cachedH264Pps,
									firstKeptVideoPts, firstKeptVideoDts, out);
						}
					}
				}

				if (segmentsStitched > 0 && !isPatOrPmt && hasPayload) {
					if (pusi) {
						seenFirstPusiInSeg[pid] = true;
					} else if (!seenFirstPusiInSeg[pid]) {
						droppedOrphanPusi0++;
						continue;
					}
				}

				int pOff = 4;
				if (hasAdapt) {
					int adaptLen = pkt[4] & 0xFF;
					if (adaptLen >= 1 && 5 < 188) {
						if (segmentsStitched > 0) {
							pkt[5] = (byte) (pkt[5] & 0x7F);
						}
						if (activeTimestampOffset != 0L && adaptLen >= 7 && (pkt[5] & 0x10) != 0) {
							long pcr = decodePcrBase(pkt, 6);
							encodePcrBase(pkt, 6, (pcr + activeTimestampOffset) & PTS_MASK);
						}
					}
					pOff = 5 + adaptLen;
				}

				// Audio A/V Genlock trim + overlapping audio dedup + silent AAC-ADTS gap cushioning
				if (audioPids.contains(pid) && hasPayload) {
					if (pusi && pOff + 14 <= 188 && pkt[pOff] == 0x00 && pkt[pOff + 1] == 0x00
							&& pkt[pOff + 2] == 0x01 && (pkt[pOff + 6] & 0xC0) == 0x80) {
						learnAdtsConfigIfPresent(pid, pkt, pOff);
						skippingAudioPes = false;
						if (segmentsStitched > 0) {
							int flags = (pkt[pOff + 7] >>> 6) & 0x03;
							int hdrLen = pkt[pOff + 8] & 0xFF;
							if ((flags == 0x02 || flags == 0x03) && hdrLen >= 5 && hasValidPtsMarkers(pkt, pOff + 9)) {
								long outPts = (decodePts(pkt, pOff + 9) + activeTimestampOffset) & PTS_MASK;
								// 1) A/V Genlock: drop audio predating the video keyframe snap point
								if (genlockAudioFloorPts >= 0L) {
									long gDiff = signedPtsDiff(outPts, genlockAudioFloorPts);
									if (gDiff < 0L && gDiff > -TICKS_90K_2S) {
										skippingAudioPes = true;
										droppedDupAudioPes++;
										continue;
									}
								}
								// 2) Dedup overlapping audio PES at segment boundary
								if (hasLastAudioPts) {
									long diff = signedPtsDiff(outPts, lastEmittedAudioPts);
									if (diff <= 0L && diff > -TICKS_90K_2S) {
										skippingAudioPes = true;
										droppedDupAudioPes++;
										continue;
									}
									// 3) Silent AAC-ADTS gap cushion (85ms..500ms missing audio gap)
									if (!checkedAudioGapInSeg && genlockAudioFloorPts < 0L
											&& pid == primaryAudioPid
											&& diff > TICKS_90K_85MS && diff <= TICKS_90K_500MS) {
										checkedAudioGapInSeg = true;
										silentAacInjected += emitSilentAacGapBridge(
												pid, lastEmittedAudioPts, outPts, out);
									} else {
										checkedAudioGapInSeg = true;
									}
								}
							}
						}
					} else if (segmentsStitched > 0 && skippingAudioPes) {
						continue;
					}
				}

				// TRUE ISO/IEC 13818-1 Continuity Counter management (FNV-1a body verify)
				long bodyHash = hasPayload ? fnv1a64(pkt, 4, 184) : 0L;
				int cc;
				if (!seenPid[pid]) {
					seenPid[pid] = true;
					cc = rawCc;
					nextCc[pid] = hasPayload ? ((cc + 1) & 0x0F) : cc;
				} else if (hasPayload) {
					if (prevRawCcInSeg[pid] == rawCc) {
						if (prevRawHashInSeg[pid] == bodyHash) {
							cc = (nextCc[pid] - 1) & 0x0F;
						} else {
							ccResetsHealed++;
							cc = nextCc[pid];
							nextCc[pid] = (cc + 1) & 0x0F;
						}
					} else {
						cc = nextCc[pid];
						nextCc[pid] = (cc + 1) & 0x0F;
					}
				} else {
					cc = (nextCc[pid] - 1) & 0x0F;
				}
				if (hasPayload) {
					prevRawCcInSeg[pid] = rawCc;
					prevRawHashInSeg[pid] = bodyHash;
				}
				pkt[3] = (byte) ((pkt[3] & 0xF0) | cc);

				if (hasPayload && pusi && pOff < 188) {
					if (pid == 0x0000) {
						recordPmtPids(pkt, pOff);
					} else if (!pmtPids.contains(pid) && pOff + 14 <= 188
							&& pkt[pOff] == 0x00 && pkt[pOff + 1] == 0x00 && pkt[pOff + 2] == 0x01) {
						int sid = pkt[pOff + 3] & 0xFF;
						boolean isAvPes = (sid >= 0xC0 && sid <= 0xEF);
						if ((isAvPes || sid == 0xBD) && (pkt[pOff + 6] & 0xC0) == 0x80) {
							int flags = (pkt[pOff + 7] >>> 6) & 0x03;
							int hdrDataLen = pkt[pOff + 8] & 0xFF;
							if ((flags == 0x02 || flags == 0x03) && hdrDataLen >= 5 && hasValidPtsMarkers(pkt, pOff + 9)) {
								long pts = decodePts(pkt, pOff + 9);
								long outPts = (pts + activeTimestampOffset) & PTS_MASK;
								if (activeTimestampOffset != 0L) {
									encodePts(pkt, pOff + 9, outPts);
								}
								if (isAvPes && (!hasLastEmittedPts || signedPtsDiff(outPts, lastEmittedPts) > 0L)) {
									lastEmittedPts = outPts;
									hasLastEmittedPts = true;
								}
								long outDts = outPts;
								if (flags == 0x03 && hdrDataLen >= 10 && pOff + 19 <= 188
										&& hasValidPtsMarkers(pkt, pOff + 14)) {
									long dts = decodePts(pkt, pOff + 14);
									outDts = (dts + activeTimestampOffset) & PTS_MASK;
									if (activeTimestampOffset != 0L) {
										encodePts(pkt, pOff + 14, outDts);
									}
								}
								if (pid == primaryVideoPid) {
									if (!hasLastVideoDts || signedPtsDiff(outDts, lastEmittedVideoDts) > 0L) {
										lastEmittedVideoDts = outDts;
										hasLastVideoDts = true;
									}
								} else if (audioPids.contains(pid)) {
									if (!hasLastAudioPts || signedPtsDiff(outPts, lastEmittedAudioPts) > 0L) {
										lastEmittedAudioPts = outPts;
										hasLastAudioPts = true;
									}
								}
							}
						}
					}
				}

				out.write(pkt, 0, 188);
				emitted++;

				// Adaptive Leaky-Bucket Shaper: smooth 1.6x delivery (no 4MB burst/idle swings),
				// interruptible in <=40ms slices so channel zaps remain instantaneous!
				if (targetDeliveryMs > 0L && (emitted & 0xFF) == 0) {
					out.flush();
					if (session.closed) break;
					long bytesDone = (long) emitted * 188L;
					long idealElapsed = (targetDeliveryMs * bytesDone) / totalSegBytes;
					long actualElapsed = SystemClock.elapsedRealtime() - pacerStartMs;
					long sleepBudget = idealElapsed - actualElapsed;
					while (sleepBudget > 4L && !session.closed) {
						long step = Math.min(40L, sleepBudget);
						try {
							Thread.sleep(step);
						} catch (InterruptedException ie) {
							Thread.currentThread().interrupt();
							break;
						}
						sleepBudget = idealElapsed - (SystemClock.elapsedRealtime() - pacerStartMs);
					}
				}
			}
			out.flush();
			lastWriteElapsedMs = SystemClock.elapsedRealtime() - writeStartMs;

			int tailRem = (rawSeg.length - start) % 188;
			if (tailRem != 0) lastSeamHadBreak = true;
			if (segmentsStitched > 0 && (seamLogsEmitted < 3
					|| seamDtsGapMs > 100L || tailRem != 0 || frameNumGapDetected || silentAacInjected > 0
					|| droppedDupVideoPes > 0 || droppedPreIdrPes > 0 || droppedOrphanPusi0 > 0
					|| trimmedTailPes || ccResetsHealed > 0 || needAudFlushBeforeVideo || needSpsPpsBeforeVideo)) {
				seamLogsEmitted++;
				Log.i("[PHOENIX_TS_SEAM] seg#", segmentsStitched,
						" | segLen=", rawSeg.length, "B(rem=", tailRem, "), dur=", segMediaDurationMs, "ms",
						", pace=", lastWriteElapsedMs, "ms, units=", videoUnitCount,
						", vPid=0x", Integer.toHexString(Math.max(0, primaryVideoPid)),
						", dtsGap=", seamDtsGapMs, "ms, fnGap=", frameNumGapDetected,
						", refresh=", firstKeptCleanRefresh, ", nals=[", firstKeptNalSummary, "]",
						", audInj=", needAudFlushBeforeVideo, ", spsInj=", needSpsPpsBeforeVideo,
						", silAac=", silentAacInjected, ", dropPreIdr=", droppedPreIdrPes,
						", dropDupA=", droppedDupAudioPes, ", ccResets=", ccResetsHealed);
			}

			prevSegmentTrimmedTail = trimmedTailPes;
			if (emitted > 0) segmentsStitched++;
			return emitted > 0;
		}

		private void learnAdtsConfigIfPresent(int pid, @NonNull byte[] pkt, int pOff) {
			int hdrLen = pkt[pOff + 8] & 0xFF;
			int esStart = pOff + 9 + hdrLen;
			if (esStart + 7 > 188) return;
			if ((pkt[esStart] & 0xFF) == 0xFF && (pkt[esStart + 1] & 0xF6) == 0xF0) {
				int profile = (pkt[esStart + 2] >>> 6) & 0x03; // 1 == AAC-LC
				int freqIdx = (pkt[esStart + 2] >>> 2) & 0x0F;
				int chanCfg = ((pkt[esStart + 2] & 0x01) << 2) | ((pkt[esStart + 3] >>> 6) & 0x03);
				if (profile == 1 && freqIdx < ADTS_SAMPLE_RATES.length && (chanCfg == 1 || chanCfg == 2)) {
					primaryAudioPid = pid;
					learnedAacFreqIdx = freqIdx;
					learnedAacChanCfg = chanCfg;
				}
			}
		}

		private int emitSilentAacGapBridge(int audioPid, long prevAudioPts, long nextAudioPts,
										   @NonNull OutputStream out) throws IOException {
			if (learnedAacFreqIdx < 0 || learnedAacFreqIdx >= ADTS_SAMPLE_RATES.length
					|| (learnedAacChanCfg != 1 && learnedAacChanCfg != 2)) {
				return 0;
			}
			int sr = ADTS_SAMPLE_RATES[learnedAacFreqIdx];
			long frameTicks = (1024L * 90_000L) / sr;
			if (frameTicks < 900L) return 0;
			long gapTicks = signedPtsDiff(nextAudioPts, prevAudioPts);
			int framesToEmit = (int) ((gapTicks / frameTicks) - 1L);
			if (framesToEmit <= 0) return 0;
			if (framesToEmit > 16) framesToEmit = 16;

			byte[] rawBlock = (learnedAacChanCfg == 1) ? AAC_LC_SILENT_MONO : AAC_LC_SILENT_STEREO;
			int frameLen = 7 + rawBlock.length;
			byte[] adts = new byte[frameLen];
			adts[0] = (byte) 0xFF;
			adts[1] = (byte) 0xF1; // MPEG-4, Layer 0, no CRC
			adts[2] = (byte) ((1 << 6) | ((learnedAacFreqIdx & 0x0F) << 2) | ((learnedAacChanCfg >>> 2) & 0x01));
			adts[3] = (byte) (((learnedAacChanCfg & 0x03) << 6) | ((frameLen >>> 11) & 0x03));
			adts[4] = (byte) ((frameLen >>> 3) & 0xFF);
			adts[5] = (byte) (((frameLen & 0x07) << 5) | 0x1F);
			adts[6] = (byte) 0xFC;
			System.arraycopy(rawBlock, 0, adts, 7, rawBlock.length);

			int emittedFrames = 0;
			long curPts = (prevAudioPts + frameTicks) & PTS_MASK;
			for (int i = 0; i < framesToEmit; i++) {
				if (signedPtsDiff(nextAudioPts, curPts) < (frameTicks / 2L)) break;
				emitSingleAudioPesPacket(audioPid, adts, curPts, out);
				lastEmittedAudioPts = curPts;
				curPts = (curPts + frameTicks) & PTS_MASK;
				emittedFrames++;
			}
			return emittedFrames;
		}

		private void emitSingleAudioPesPacket(int audioPid, @NonNull byte[] adtsFrame, long pts,
											  @NonNull OutputStream out) throws IOException {
			int totalPayload = 14 + adtsFrame.length; // 9B PES hdr + 5B PTS + ADTS
			int padTotal = 184 - totalPayload;
			if (padTotal < 2) return;
			byte[] pkt = new byte[188];
			pkt[0] = 0x47;
			pkt[1] = (byte) (0x40 | ((audioPid >>> 8) & 0x1F)); // PUSI = 1
			pkt[2] = (byte) (audioPid & 0xFF);
			pkt[3] = 0x30;
			pkt[4] = (byte) (padTotal - 1);
			pkt[5] = 0x00;
			for (int k = 6; k < 4 + padTotal; k++) pkt[k] = (byte) 0xFF;
			int pOff = 4 + padTotal;
			pkt[pOff] = 0x00; pkt[pOff + 1] = 0x00; pkt[pOff + 2] = 0x01; pkt[pOff + 3] = (byte) 0xC0;
			int pesLen = 8 + adtsFrame.length;
			pkt[pOff + 4] = (byte) ((pesLen >>> 8) & 0xFF);
			pkt[pOff + 5] = (byte) (pesLen & 0xFF);
			pkt[pOff + 6] = (byte) 0x80;
			pkt[pOff + 7] = (byte) 0x80; // PTS only
			pkt[pOff + 8] = 0x05;
			pkt[pOff + 9] = 0x21;
			encodePts(pkt, pOff + 9, pts);
			System.arraycopy(adtsFrame, 0, pkt, pOff + 14, adtsFrame.length);
			emitSinglePacketWithCc(pkt, out);
		}

		private void emitSinglePacketWithCc(@NonNull byte[] pkt, @NonNull OutputStream out) throws IOException {
			int pid = ((pkt[1] & 0x1F) << 8) | (pkt[2] & 0xFF);
			int afc = (pkt[3] & 0x30) >>> 4;
			boolean hasPayload = (afc == 1 || afc == 3);
			int cc;
			if (!seenPid[pid]) {
				seenPid[pid] = true;
				cc = pkt[3] & 0x0F;
				nextCc[pid] = hasPayload ? ((cc + 1) & 0x0F) : cc;
			} else if (hasPayload) {
				cc = nextCc[pid];
				nextCc[pid] = (cc + 1) & 0x0F;
			} else {
				cc = (nextCc[pid] - 1) & 0x0F;
			}
			pkt[3] = (byte) ((pkt[3] & 0xF0) | cc);
			out.write(pkt, 0, 188);
		}

		private void emitAudFlushPacket(int videoPid, @NonNull OutputStream out) throws IOException {
			byte[] pkt = new byte[188];
			pkt[0] = 0x47;
			pkt[1] = (byte) ((videoPid >>> 8) & 0x1F); // PUSI = 0
			pkt[2] = (byte) (videoPid & 0xFF);
			pkt[3] = 0x30;
			pkt[4] = (byte) 177;
			pkt[5] = 0x00;
			for (int k = 6; k < 182; k++) pkt[k] = (byte) 0xFF;
			pkt[182] = 0x00; pkt[183] = 0x00; pkt[184] = 0x00;
			pkt[185] = 0x01; pkt[186] = 0x09; pkt[187] = (byte) 0xF0;
			emitSinglePacketWithCc(pkt, out);
		}

		private void emitSpsPpsPesPacket(int videoPid, @NonNull byte[] sps, @NonNull byte[] pps,
										 long pts, long dts, @NonNull OutputStream out) throws IOException {
			boolean hasPts = (pts >= 0L);
			boolean hasDts = hasPts && (dts >= 0L);
			int pesHdrLen = 9 + (hasPts ? (hasDts ? 10 : 5) : 0);
			int totalPayload = pesHdrLen + sps.length + pps.length;
			if (totalPayload > 182) return;

			byte[] pkt = new byte[188];
			pkt[0] = 0x47;
			pkt[1] = (byte) (0x40 | ((videoPid >>> 8) & 0x1F)); // PUSI = 1
			pkt[2] = (byte) (videoPid & 0xFF);
			int padTotal = 184 - totalPayload;
			int pOff;
			if (padTotal == 0) {
				pkt[3] = 0x10;
				pOff = 4;
			} else if (padTotal == 1) {
				pkt[3] = 0x30;
				pkt[4] = 0x00;
				pOff = 5;
			} else {
				pkt[3] = 0x30;
				pkt[4] = (byte) (padTotal - 1);
				pkt[5] = 0x00;
				for (int k = 6; k < 4 + padTotal; k++) pkt[k] = (byte) 0xFF;
				pOff = 4 + padTotal;
			}
			pkt[pOff] = 0x00; pkt[pOff + 1] = 0x00; pkt[pOff + 2] = 0x01; pkt[pOff + 3] = (byte) 0xE0;
			int pesLenField = (pesHdrLen - 6) + sps.length + pps.length;
			pkt[pOff + 4] = (byte) ((pesLenField >>> 8) & 0xFF);
			pkt[pOff + 5] = (byte) (pesLenField & 0xFF);
			pkt[pOff + 6] = (byte) 0x80;
			pkt[pOff + 7] = (byte) (hasDts ? 0xC0 : (hasPts ? 0x80 : 0x00));
			pkt[pOff + 8] = (byte) (hasDts ? 10 : (hasPts ? 5 : 0));
			int w = pOff + 9;
			if (hasPts) {
				pkt[w] = (byte) (hasDts ? 0x31 : 0x21);
				encodePts(pkt, w, pts);
				w += 5;
				if (hasDts) {
					pkt[w] = 0x11;
					encodePts(pkt, w, dts);
					w += 5;
				}
			}
			System.arraycopy(sps, 0, pkt, w, sps.length);
			w += sps.length;
			System.arraycopy(pps, 0, pkt, w, pps.length);
			emitSinglePacketWithCc(pkt, out);
		}

		private void discoverPidsFromSegment(@NonNull byte[] buf, int start, int len) {
			int limit = Math.min(len, start + 188 * 256);
			for (int off = start; off + 188 <= limit; off += 188) {
				if (buf[off] != 0x47) continue;
				boolean pusi = (buf[off + 1] & 0x40) != 0;
				if (!pusi) continue;
				int pid = ((buf[off + 1] & 0x1F) << 8) | (buf[off + 2] & 0xFF);
				int afc = (buf[off + 3] & 0x30) >>> 4;
				if (afc != 1 && afc != 3) continue;
				int pOff = off + 4 + ((afc == 3) ? (1 + (buf[off + 4] & 0xFF)) : 0);
				if (pOff >= off + 188) continue;

				if (pid == 0x0000) {
					int ptr = buf[pOff] & 0xFF;
					int sec = pOff + 1 + ptr;
					if (sec + 8 < off + 188 && (buf[sec] & 0xFF) == 0x00) {
						int secLen = ((buf[sec + 1] & 0x0F) << 8) | (buf[sec + 2] & 0xFF);
						int end = Math.min(off + 188, sec + 3 + secLen - 4);
						for (int pos = sec + 8; pos + 4 <= end; pos += 4) {
							int pn = ((buf[pos] & 0xFF) << 8) | (buf[pos + 1] & 0xFF);
							int pmtPid = ((buf[pos + 2] & 0x1F) << 8) | (buf[pos + 3] & 0xFF);
							if (pn != 0) pmtPids.add(pmtPid);
						}
					}
				} else if (pmtPids.contains(pid)) {
					int ptr = buf[pOff] & 0xFF;
					int sec = pOff + 1 + ptr;
					if (sec + 12 < off + 188 && (buf[sec] & 0xFF) == 0x02) {
						int secLen = ((buf[sec + 1] & 0x0F) << 8) | (buf[sec + 2] & 0xFF);
						int progInfoLen = ((buf[sec + 10] & 0x0F) << 8) | (buf[sec + 11] & 0xFF);
						int end = Math.min(off + 188, sec + 3 + secLen - 4);
						int pos = sec + 12 + progInfoLen;
						while (pos + 5 <= end) {
							int st = buf[pos] & 0xFF;
							int esPid = ((buf[pos + 1] & 0x1F) << 8) | (buf[pos + 2] & 0xFF);
							int esInfoLen = ((buf[pos + 3] & 0x0F) << 8) | (buf[pos + 4] & 0xFF);
							if (esStreamCategory(st) == 0) {
								videoPids.add(esPid);
								if (primaryVideoPid < 0) {
									primaryVideoPid = esPid;
									primaryVideoIsH264 = (st == 0x1B);
								}
							} else if (esStreamCategory(st) == 1) {
								audioPids.add(esPid);
								if (primaryAudioPid < 0) primaryAudioPid = esPid;
							}
							pos += 5 + esInfoLen;
						}
					}
				}
			}
		}

		@NonNull
		private List<VideoPesUnit> scanVideoPesUnits(@NonNull byte[] buf, int start, int len,
													 int vPid, boolean isH264) {
			List<VideoPesUnit> units = new ArrayList<>(64);
			VideoPesUnit cur = null;
			ByteArrayOutputStream headEsBuf = new ByteArrayOutputStream(1024);

			for (int off = start; off + 188 <= len; off += 188) {
				if (buf[off] != 0x47) continue;
				int pid = ((buf[off + 1] & 0x1F) << 8) | (buf[off + 2] & 0xFF);
				if (pid != vPid) continue;
				int afc = (buf[off + 3] & 0x30) >>> 4;
				if (afc != 1 && afc != 3) continue;
				int pOff = off + 4 + ((afc == 3) ? (1 + (buf[off + 4] & 0xFF)) : 0);
				int pEnd = off + 188;
				if (pOff >= pEnd) continue;
				boolean pusi = (buf[off + 1] & 0x40) != 0;

				if (pusi) {
					if (cur != null) {
						if (isH264) analyzeH264PesPrefix(cur, headEsBuf.toByteArray());
						units.add(cur);
					}
					headEsBuf.reset();
					long pts = -1L;
					long dts = -1L;
					int declLen = 0;
					int esStart = pOff;
					if (pOff + 9 <= pEnd && buf[pOff] == 0x00 && buf[pOff + 1] == 0x00 && buf[pOff + 2] == 0x01) {
						int pesLenField = ((buf[pOff + 4] & 0xFF) << 8) | (buf[pOff + 5] & 0xFF);
						int hdrDataLen = buf[pOff + 8] & 0xFF;
						if (pesLenField > 0) declLen = Math.max(0, pesLenField - 3 - hdrDataLen);
						if ((buf[pOff + 6] & 0xC0) == 0x80) {
							int flags = (buf[pOff + 7] >>> 6) & 0x03;
							if ((flags == 0x02 || flags == 0x03) && hdrDataLen >= 5
									&& pOff + 14 <= pEnd && hasValidPtsMarkers(buf, pOff + 9)) {
								pts = decodePts(buf, pOff + 9);
								if (flags == 0x03 && hdrDataLen >= 10
										&& pOff + 19 <= pEnd && hasValidPtsMarkers(buf, pOff + 14)) {
									dts = decodePts(buf, pOff + 14);
								}
							}
						}
						esStart = Math.min(pEnd, pOff + 9 + hdrDataLen);
					}
					cur = new VideoPesUnit(off, pEnd, pts, dts, declLen);
					int esChunk = pEnd - esStart;
					if (esChunk > 0) {
						cur.actualEsBytes += esChunk;
						if (isH264) headEsBuf.write(buf, esStart, Math.min(esChunk, 1024));
					}
				} else if (cur != null) {
					cur.endOff = pEnd;
					int esChunk = pEnd - pOff;
					cur.actualEsBytes += esChunk;
					if (isH264 && headEsBuf.size() < 1024) {
						headEsBuf.write(buf, pOff, Math.min(esChunk, 1024 - headEsBuf.size()));
					}
				}
			}
			if (cur != null) {
				if (isH264) analyzeH264PesPrefix(cur, headEsBuf.toByteArray());
				units.add(cur);
			}
			return units;
		}

		private void analyzeH264PesPrefix(@NonNull VideoPesUnit u, @NonNull byte[] es) {
			int n = es.length;
			StringBuilder sb = new StringBuilder(24);
			boolean firstNal = true;
			int i = 0;
			while (i + 3 < n) {
				int scLen = 0;
				if (es[i] == 0x00 && es[i + 1] == 0x00) {
					if (es[i + 2] == 0x01) {
						scLen = 3;
					} else if (es[i + 2] == 0x00 && i + 4 < n && es[i + 3] == 0x01) {
						scLen = 4;
					}
				}
				if (scLen == 0) {
					i++;
					continue;
				}
				int nalHdrIdx = i + scLen;
				int nalType = es[nalHdrIdx] & 0x1F;
				int nalEnd = findNextStartCode(es, nalHdrIdx + 1, n);
				if (sb.length() > 0) sb.append(',');
				sb.append(nalType);
				if (firstNal) {
					firstNal = false;
					if (nalType == 9) u.startsWithAud = true;
				}
				if (nalType == 9) {
					u.hasAud = true;
				} else if (nalType == 6) {
					if (hasH264RecoveryPointSei(es, nalHdrIdx + 1, nalEnd)) {
						u.hasRecoveryPointSei = true;
					}
				} else if (nalType == 7) {
					u.hasSps = true;
					int nalLen = nalEnd - i;
					if (nalLen >= 6 && nalLen <= 128) {
						byte[] copy = new byte[nalLen];
						System.arraycopy(es, i, copy, 0, nalLen);
						cachedH264Sps = copy;
						int fnBits = parseH264SpsFrameNumBits(es, nalHdrIdx + 1, nalEnd);
						if (fnBits >= 4 && fnBits <= 16) spsFrameNumBits = fnBits;
					}
				} else if (nalType == 8) {
					u.hasPps = true;
					int nalLen = nalEnd - i;
					if (nalLen >= 5 && nalLen <= 64) {
						byte[] copy = new byte[nalLen];
						System.arraycopy(es, i, copy, 0, nalLen);
						cachedH264Pps = copy;
					}
				} else if (nalType == 5) {
					u.hasIdr = true;
					parseH264SliceHeader(u, es, nalHdrIdx + 1, nalEnd);
				} else if (nalType == 1) {
					u.hasNonIdrSlice = true;
					parseH264SliceHeader(u, es, nalHdrIdx + 1, nalEnd);
				}
				i = nalEnd;
			}
			u.nalSummary = sb.toString();
		}

		private static final class ExpGolombReader {
			private final byte[] rbsp;
			private final int totalBits;
			private int bitPos = 0;

			ExpGolombReader(@NonNull byte[] rbsp, int len) {
				this.rbsp = rbsp;
				this.totalBits = len * 8;
			}

			int readBit() {
				if (bitPos >= totalBits) return -1;
				int v = (rbsp[bitPos >>> 3] >>> (7 - (bitPos & 7))) & 1;
				bitPos++;
				return v;
			}

			int readBits(int n) {
				int v = 0;
				for (int i = 0; i < n; i++) {
					int b = readBit();
					if (b < 0) return -1;
					v = (v << 1) | b;
				}
				return v;
			}

			int readUe() {
				int zeros = 0;
				while (true) {
					int b = readBit();
					if (b < 0) return -1;
					if (b == 0) {
						zeros++;
						if (zeros > 20) return -1;
					} else {
						break;
					}
				}
				if (zeros == 0) return 0;
				int suffix = readBits(zeros);
				return (suffix < 0) ? -1 : ((1 << zeros) - 1 + suffix);
			}

			int readSe() {
				int ue = readUe();
				if (ue < 0) return Integer.MIN_VALUE;
				int mag = (ue + 1) >>> 1;
				return ((ue & 1) == 0) ? -mag : mag;
			}

			boolean skipScalingList(int size) {
				int lastScale = 8;
				int nextScale = 8;
				for (int j = 0; j < size; j++) {
					if (nextScale != 0) {
						int delta = readSe();
						if (delta == Integer.MIN_VALUE) return false;
						nextScale = (lastScale + delta + 256) & 0xFF;
					}
					lastScale = (nextScale == 0) ? lastScale : nextScale;
				}
				return true;
			}
		}

		private static int unescapeRbsp(@NonNull byte[] src, int from, int to, @NonNull byte[] dst) {
			int out = 0;
			int zeros = 0;
			for (int i = from; i < to && out < dst.length; i++) {
				int b = src[i] & 0xFF;
				if (zeros == 2 && b == 0x03) {
					zeros = 0;
					continue;
				}
				dst[out++] = (byte) b;
				zeros = (b == 0) ? (zeros + 1) : 0;
			}
			return out;
		}

		private static boolean hasH264RecoveryPointSei(@NonNull byte[] es, int from, int to) {
			byte[] rbsp = new byte[Math.min(128, Math.max(0, to - from))];
			int len = unescapeRbsp(es, from, to, rbsp);
			int pos = 0;
			while (pos < len) {
				if ((rbsp[pos] & 0xFF) == 0x80) break; // RBSP trailing bits
				int payloadType = 0;
				while (pos < len && (rbsp[pos] & 0xFF) == 0xFF) {
					payloadType += 255;
					pos++;
				}
				if (pos >= len) break;
				payloadType += (rbsp[pos++] & 0xFF);

				int payloadSize = 0;
				while (pos < len && (rbsp[pos] & 0xFF) == 0xFF) {
					payloadSize += 255;
					pos++;
				}
				if (pos >= len) break;
				payloadSize += (rbsp[pos++] & 0xFF);

				if (payloadType == 6) return true; // ISO/IEC 14496-10 Recovery Point SEI!
				if (payloadSize < 0 || pos + payloadSize > len) break;
				pos += payloadSize;
			}
			return false;
		}

		private static int parseH264SpsFrameNumBits(@NonNull byte[] es, int from, int to) {
			byte[] rbsp = new byte[Math.min(128, Math.max(0, to - from))];
			int len = unescapeRbsp(es, from, to, rbsp);
			if (len < 4) return 0;
			int profileIdc = rbsp[0] & 0xFF;
			ExpGolombReader br = new ExpGolombReader(rbsp, len);
			if (br.readBits(24) < 0) return 0; // profile_idc, constraints, level_idc
			if (br.readUe() < 0) return 0;     // seq_parameter_set_id
			if (profileIdc == 100 || profileIdc == 110 || profileIdc == 122 || profileIdc == 244
					|| profileIdc == 44 || profileIdc == 83 || profileIdc == 86 || profileIdc == 118
					|| profileIdc == 128 || profileIdc == 138 || profileIdc == 139 || profileIdc == 134) {
				int chromaFmt = br.readUe();
				if (chromaFmt < 0) return 0;
				if (chromaFmt == 3 && br.readBit() < 0) return 0; // separate_colour_plane_flag
				if (br.readUe() < 0 || br.readUe() < 0 || br.readBit() < 0) return 0;
				int scalingPresent = br.readBit();
				if (scalingPresent < 0) return 0;
				if (scalingPresent == 1) {
					int listCount = (chromaFmt != 3) ? 8 : 12;
					for (int idx = 0; idx < listCount; idx++) {
						int flag = br.readBit();
						if (flag < 0) return 0;
						if (flag == 1 && !br.skipScalingList(idx < 6 ? 16 : 64)) return 0;
					}
				}
			}
			int log2Minus4 = br.readUe();
			return (log2Minus4 >= 0 && log2Minus4 <= 12) ? (log2Minus4 + 4) : 0;
		}

		private void parseH264SliceHeader(@NonNull VideoPesUnit u, @NonNull byte[] es, int from, int to) {
			byte[] rbsp = new byte[Math.min(16, Math.max(0, to - from))];
			int len = unescapeRbsp(es, from, to, rbsp);
			if (len < 2) return;
			ExpGolombReader br = new ExpGolombReader(rbsp, len);
			int firstMb = br.readUe();
			int sliceType = br.readUe();
			int ppsId = br.readUe();
			if (firstMb < 0 || sliceType < 0 || ppsId < 0) return;
			int stMod = sliceType % 5;
			if (stMod == 2 || stMod == 4) {
				u.isISlice = true; // Intra-coded I/SI slice (clean Open-GOP refresh!)
			}
			if (spsFrameNumBits >= 4 && spsFrameNumBits <= 16 && u.frameNum < 0) {
				int fn = br.readBits(spsFrameNumBits);
				if (fn >= 0) u.frameNum = fn;
			}
		}

		private static int findNextStartCode(@NonNull byte[] es, int from, int len) {
			for (int i = from; i + 3 < len; i++) {
				if (es[i] == 0x00 && es[i + 1] == 0x00) {
					if (es[i + 2] == 0x01 || (es[i + 2] == 0x00 && es[i + 3] == 0x01)) {
						return i;
					}
				}
			}
			return len;
		}

		private static long fnv1a64(@NonNull byte[] data, int off, int len) {
			long h = 0xcbf29ce484222325L;
			for (int i = off; i < off + len; i++) {
				h ^= (data[i] & 0xFFL);
				h *= 0x100000001b3L;
			}
			return h;
		}

		static boolean hasValidPtsMarkers(@NonNull byte[] b, int off) {
			return ((b[off] & 0x01) == 0x01)
					&& ((b[off + 2] & 0x01) == 0x01)
					&& ((b[off + 4] & 0x01) == 0x01);
		}

		private void recordPmtPids(@NonNull byte[] pkt, int pOff) {
			int ptr = pkt[pOff] & 0xFF;
			int sec = pOff + 1 + ptr;
			if (sec + 8 < 188 && (pkt[sec] & 0xFF) == 0x00) {
				int secLen = ((pkt[sec + 1] & 0x0F) << 8) | (pkt[sec + 2] & 0xFF);
				int end = Math.min(188, sec + 3 + secLen - 4);
				for (int pos = sec + 8; pos + 4 <= end; pos += 4) {
					int progNum = ((pkt[pos] & 0xFF) << 8) | (pkt[pos + 1] & 0xFF);
					int pmtPid = ((pkt[pos + 2] & 0x1F) << 8) | (pkt[pos + 3] & 0xFF);
					if (progNum != 0) pmtPids.add(pmtPid);
				}
			}
		}

		private long findFirstMediaPts(@NonNull byte[] buf, int start, int len) {
			for (int off = start; off + 188 <= len; off += 188) {
				if (buf[off] != 0x47) continue;
				boolean pusi = (buf[off + 1] & 0x40) != 0;
				if (!pusi) continue;
				int pid = ((buf[off + 1] & 0x1F) << 8) | (buf[off + 2] & 0xFF);
				if (pid == 0x0000 || pid == 0x1FFF || pmtPids.contains(pid)) continue;
				int afc = (buf[off + 3] & 0x30) >>> 4;
				if (afc != 1 && afc != 3) continue;
				int pOff = off + 4 + ((afc == 3) ? (1 + (buf[off + 4] & 0xFF)) : 0);
				if (pOff + 14 <= off + 188 && buf[pOff] == 0x00 && buf[pOff + 1] == 0x00 && buf[pOff + 2] == 0x01) {
					int sid = buf[pOff + 3] & 0xFF;
					if (sid >= 0xC0 && sid <= 0xEF && (buf[pOff + 6] & 0xC0) == 0x80) {
						int flags = (buf[pOff + 7] >>> 6) & 0x03;
						int hdrDataLen = buf[pOff + 8] & 0xFF;
						if ((flags == 0x02 || flags == 0x03) && hdrDataLen >= 5 && hasValidPtsMarkers(buf, pOff + 9)) {
							return decodePts(buf, pOff + 9);
						}
					}
				}
			}
			return -1L;
		}

		static long signedPtsDiff(long a, long b) {
			long d = (a - b) & PTS_MASK;
			return (d >= (1L << 32)) ? (d - (1L << 33)) : d;
		}

		private static long decodePcrBase(@NonNull byte[] b, int off) {
			return ((b[off] & 0xFFL) << 25) | ((b[off + 1] & 0xFFL) << 17)
					| ((b[off + 2] & 0xFFL) << 9) | ((b[off + 3] & 0xFFL) << 1)
					| ((b[off + 4] & 0x80L) >>> 7);
		}

		private static void encodePcrBase(@NonNull byte[] b, int off, long val) {
			long m = val & PTS_MASK;
			b[off]     = (byte) (m >>> 25);
			b[off + 1] = (byte) (m >>> 17);
			b[off + 2] = (byte) (m >>> 9);
			b[off + 3] = (byte) (m >>> 1);
			b[off + 4] = (byte) (((m & 1L) << 7) | (b[off + 4] & 0x7F));
		}

		static long decodePts(@NonNull byte[] b, int off) {
			return (((b[off] & 0x0EL) << 29) | ((b[off + 1] & 0xFFL) << 22)
					| ((b[off + 2] & 0xFEL) << 14) | ((b[off + 3] & 0xFFL) << 7)
					| ((b[off + 4] & 0xFEL) >>> 1));
		}

		private static void encodePts(@NonNull byte[] b, int off, long val) {
			long m = val & PTS_MASK;
			b[off]     = (byte) ((b[off] & 0xF0) | ((m >>> 29) & 0x0E) | 0x01);
			b[off + 1] = (byte) ((m >>> 22) & 0xFF);
			b[off + 2] = (byte) (((m >>> 14) & 0xFE) | 0x01);
			b[off + 3] = (byte) ((m >>> 7) & 0xFF);
			b[off + 4] = (byte) (((m << 1) & 0xFE) | 0x01);
		}
	}

	private void serveContinuousTsStitch(@NonNull ProxySession session,
										 boolean headOnly,
										 @NonNull OutputStream out) throws IOException {
		// 1. Fetch & resolve master/child live HLS playlist (supporting full 4-stage healing!)
		String mediaPlaylistUrl = resolveLiveTsChildPlaylist(session);
		if (mediaPlaylistUrl == null) {
			sendError(out, 415, "Not Stitchable MPEG-TS HLS");
			return;
		}

		PlaylistSnapshot snap = fetchLivePlaylistSnapshot(session, mediaPlaylistUrl);
		if (snap == null || snap.segments.isEmpty() || snap.isNonRawTs) {
			sendError(out, 415, "Not Stitchable MPEG-TS HLS");
			return;
		}
		mediaPlaylistUrl = snap.finalUrl;

		// Start 2 segments behind live edge (12-16s instant RAM burst) for fast zap + rock-solid cushion
		int startIdx = snap.isVod ? 0 : Math.max(0, snap.segments.size() - 2);
		String firstSegUrl = snap.segments.get(startIdx);
		byte[] firstSegBytes = fetchOrWaitSegmentBytes(session, firstSegUrl);
		if (firstSegBytes == null || findMpegTsSyncOffset(firstSegBytes, firstSegBytes.length) < 0) {
			sendError(out, 415, "Segment Not Raw MPEG-TS");
			return;
		}

		Log.i("[PHOENIX_TS_STITCH] Starting continuous video/mp2t stream for ", session.originalUrl,
				" | child=", mediaPlaylistUrl, ", targetDur=", snap.targetDurSec, "s, seq=", snap.mediaSequence);

		String hdr = "HTTP/1.1 200 OK\r\n"
				+ "Content-Type: video/mp2t\r\n"
				+ "Cache-Control: no-cache\r\n"
				+ "Connection: close\r\n\r\n";
		out.write(hdr.getBytes(StandardCharsets.US_ASCII));
		out.flush();
		if (headOnly) return;

		TsPacketStitcher stitcher = new TsPacketStitcher();
		LinkedHashMap<String, Boolean> emitted = new LinkedHashMap<>(96, 0.75f, false) {
			@Override
			protected boolean removeEldestEntry(Map.Entry<String, Boolean> eldest) {
				return size() > 96;
			}
		};
		// CRITICAL: Mark ALL older skipped segments [0 .. startIdx-1] as already seen so the
		// poll loop NEVER replays past segments after the live edge!
		for (int i = 0; i < startIdx; i++) {
			emitted.put(segmentIdentityKey(snap.segments.get(i)), Boolean.TRUE);
		}
		long highestEmittedSeq = (snap.mediaSequence >= 0L) ? (snap.mediaSequence + startIdx - 1L) : -1L;

		// Emit initial pre-loaded segment + remaining queued segments in initial snapshot
		for (int i = startIdx + 1; i < snap.segments.size(); i++) {
			schedulePrefetch(session, snap.segments.get(i));
		}
		if (stitcher.writeSegment(session, firstSegBytes, snap.targetDurSec, false, out)) {
			emitted.put(segmentIdentityKey(firstSegUrl), Boolean.TRUE);
			if (snap.mediaSequence >= 0L) highestEmittedSeq = Math.max(highestEmittedSeq, snap.mediaSequence + startIdx);
			session.lastAccessMs = SystemClock.elapsedRealtime();
		}

		for (int i = startIdx + 1; i < snap.segments.size() && !session.closed; i++) {
			String segUrl = snap.segments.get(i);
			String segKey = segmentIdentityKey(segUrl);
			if (emitted.containsKey(segKey)) continue;
			byte[] segBytes = fetchOrWaitSegmentBytes(session, segUrl);
			if (segBytes != null && stitcher.writeSegment(session, segBytes, snap.targetDurSec, false, out)) {
				emitted.put(segKey, Boolean.TRUE);
				if (snap.mediaSequence >= 0L) highestEmittedSeq = Math.max(highestEmittedSeq, snap.mediaSequence + i);
				session.lastAccessMs = SystemClock.elapsedRealtime();
			}
		}

		if (snap.isVod) return;

		long pollIntervalMs = Math.max(1500L, Math.min(3000L, snap.targetDurSec * 400L));
		long lastNewSegmentMs = SystemClock.elapsedRealtime();
		long lastCycleWriteMs = 0L;
		int consecutiveRefreshFails = 0;
		int consecutiveBrokenSeams = 0;
		int backupVariantCursor = 0;

		while (!session.closed) {
			// Deduct leaky-bucket pacing time already elapsed so we never double-sleep past the live edge!
			long waitMs = (lastCycleWriteMs > 0L)
					? Math.max(400L, pollIntervalMs - lastCycleWriteMs)
					: pollIntervalMs;
			lastCycleWriteMs = 0L;
			long slept = 0L;
			while (slept < waitMs && !session.closed) {
				try {
					long step = Math.min(250L, waitMs - slept);
					Thread.sleep(step);
					slept += step;
				} catch (InterruptedException ie) {
					Thread.currentThread().interrupt();
					break;
				}
			}
			if (session.closed) break;
			session.lastAccessMs = SystemClock.elapsedRealtime();

			PlaylistSnapshot nextSnap = fetchLivePlaylistSnapshot(session, mediaPlaylistUrl);
			if (nextSnap == null || nextSnap.segments.isEmpty()) {
				consecutiveRefreshFails++;
				if (consecutiveRefreshFails >= 3) {
					verifiedAvChildCache.remove(session.originalUrl);
					String renewed = resolveLiveTsChildPlaylist(session);
					if (renewed != null) {
						mediaPlaylistUrl = renewed;
						consecutiveRefreshFails = 0;
						continue;
					}
				}
				if ((SystemClock.elapsedRealtime() - lastNewSegmentMs) > 45_000L) break;
				continue;
			}
			consecutiveRefreshFails = 0;
			mediaPlaylistUrl = nextSnap.finalUrl;

			// Guard against stale/lagging CDN edge nodes returning an older #EXT-X-MEDIA-SEQUENCE!
			if (highestEmittedSeq >= 0L && nextSnap.mediaSequence >= 0L) {
				long maxSeqInSnap = nextSnap.mediaSequence + nextSnap.segments.size() - 1L;
				if (maxSeqInSnap <= highestEmittedSeq) {
					if ((SystemClock.elapsedRealtime() - lastNewSegmentMs) > 45_000L) break;
					continue;
				}
			}

			List<Integer> unseenIndices = new ArrayList<>();
			for (int i = 0; i < nextSnap.segments.size(); i++) {
				long segSeq = (nextSnap.mediaSequence >= 0L) ? (nextSnap.mediaSequence + i) : -1L;
				if (highestEmittedSeq >= 0L && segSeq >= 0L && segSeq <= highestEmittedSeq) continue;
				String segKey = segmentIdentityKey(nextSnap.segments.get(i));
				if (!emitted.containsKey(segKey)) unseenIndices.add(i);
			}
			if (unseenIndices.isEmpty()) {
				if ((SystemClock.elapsedRealtime() - lastNewSegmentMs) > 45_000L) break;
				continue;
			}
			// Prefetch all newly discovered segments in parallel before writing them sequentially!
			for (int idx : unseenIndices) {
				schedulePrefetch(session, nextSnap.segments.get(idx));
			}
			boolean backlogged = unseenIndices.size() > 1;
			for (int idx : unseenIndices) {
				if (session.closed) break;
				String segUrl = nextSnap.segments.get(idx);
				byte[] segBytes = fetchOrWaitSegmentBytes(session, segUrl);
				if (segBytes != null && stitcher.writeSegment(session, segBytes, nextSnap.targetDurSec, backlogged, out)) {
					emitted.put(segmentIdentityKey(segUrl), Boolean.TRUE);
					if (nextSnap.mediaSequence >= 0L) {
						highestEmittedSeq = Math.max(highestEmittedSeq, nextSnap.mediaSequence + idx);
					}
					lastNewSegmentMs = SystemClock.elapsedRealtime();
					session.lastAccessMs = SystemClock.elapsedRealtime();
					lastCycleWriteMs += stitcher.lastWriteElapsedMs;
					if (stitcher.lastSeamHadBreak) {
						consecutiveBrokenSeams++;
					} else {
						consecutiveBrokenSeams = 0;
					}
				} else {
					consecutiveBrokenSeams++;
				}
			}

			// Sibling-Variant Shadow Failover: if primary encoder drops 3+ consecutive broken chunks,
			// seamlessly switch to a healthy backup A/V variant from the same master playlist!
			if (consecutiveBrokenSeams >= 3 && !session.closed) {
				VerifiedChildEntry cached = verifiedAvChildCache.get(session.originalUrl);
				if (cached != null && backupVariantCursor < cached.backupChildUrls.size()) {
					String backupUrl = cached.backupChildUrls.get(backupVariantCursor++);
					Log.w("[PHOENIX_TS_FAILOVER] Primary variant had ", consecutiveBrokenSeams,
							" consecutive broken seams; failing over to sibling variant -> ", backupUrl);
					mediaPlaylistUrl = backupUrl;
					highestEmittedSeq = -1L; // Sibling variant may use an independent media sequence
					consecutiveBrokenSeams = 0;
				}
			}
		}
		Log.i("[PHOENIX_TS_STITCH] Closed stream for ", session.originalUrl,
				" (stitchedSegs=", stitcher.segmentsStitched, ", ptsRebases=", stitcher.timestampRebases, ")");
	}

	@NonNull
	private static String segmentIdentityKey(@NonNull String segUrl) {
		int q = segUrl.indexOf('?');
		return (q > 0) ? segUrl.substring(0, q) : segUrl;
	}

	private static final class PlaylistSnapshot {
		@NonNull final String finalUrl;
		@NonNull final List<String> segments;
		final long targetDurSec;
		final long mediaSequence;
		final boolean isVod;
		final boolean isNonRawTs;

		PlaylistSnapshot(@NonNull String finalUrl, @NonNull List<String> segments,
						 long targetDurSec, long mediaSequence, boolean isVod, boolean isNonRawTs) {
			this.finalUrl = finalUrl;
			this.segments = segments;
			this.targetDurSec = targetDurSec;
			this.mediaSequence = mediaSequence;
			this.isVod = isVod;
			this.isNonRawTs = isNonRawTs;
		}
	}

	@Nullable
	private String resolveLiveTsChildPlaylist(@NonNull ProxySession session) {
		VerifiedChildEntry cachedChild = verifiedAvChildCache.get(session.originalUrl);
		if (cachedChild != null && (SystemClock.elapsedRealtime() - cachedChild.storedAtMs) < 300_000L) {
			return cachedChild.childUrl;
		}
		String targetUrl = session.activeMasterUrl;
		for (int attempt = 0; attempt < 3 && !session.closed; attempt++) {
			HttpURLConnection conn = null;
			try {
				OpenResult open = openUpstreamConnection(session, targetUrl, null, false);
				conn = open.conn;
				int code = open.statusCode;
				if (code >= 200 && code < 300) {
					byte[] body = readBoundedBytes(conn.getInputStream(), MAX_MANIFEST_BYTES);
					conn.disconnect();
					conn = null;
					String trimmed = stripBom(new String(body, StandardCharsets.UTF_8)).trim();
					if (!trimmed.startsWith("#EXTM3U") || isChannelListM3u(trimmed)) return null;
					if (trimmed.contains("#EXT-X-MEDIA:") && trimmed.toUpperCase(Locale.ROOT).contains("TYPE=AUDIO")) {
						// Demuxed external audio rendition cannot be single-TS stitched; fall back to standard HLS
						return null;
					}
					if (trimmed.contains("#EXT-X-STREAM-INF:")) {
						List<MasterVariant> variants = parseMasterVariants(open.finalUrl, trimmed.split("\r?\n"));
						if (variants.isEmpty()) return null;
						MasterVariant best = (variants.size() == 1)
								? variants.get(0)
								: selectBestAvVariantBinary(session, open.finalUrl, variants);
						if (best != null) {
							List<String> backups = collectBackupVariantUrls(variants, best);
							verifiedAvChildCache.put(session.originalUrl,
									new VerifiedChildEntry(best.resolvedUrl, backups, SystemClock.elapsedRealtime()));
							return best.resolvedUrl;
						}
						return null;
					}
					if (trimmed.contains("#EXTINF")) {
						return open.finalUrl;
					}
					return null;
				}
				if (conn != null) { conn.disconnect(); conn = null; }
				if (attempt == 0 && (code == 401 || code == 403 || code == 406 || code == 451 || code == 410)) {
					if (tryHealSession(session, code, "Stitch HTTP " + code)) {
						targetUrl = session.activeMasterUrl;
						continue;
					}
				}
				return null;
			} catch (IOException ioe) {
				if (conn != null) try { conn.disconnect(); } catch (Throwable ignored) {}
				evictFailedPinnedIp(session, targetUrl);
				if (!session.dohTried && tryPinAlternateIpViaDoH(session, targetUrl, ioe)) continue;
				if (!session.mirrorHealTried) {
					session.mirrorHealTried = true;
					if (tryHealSession(session, -1, ioe.getClass().getSimpleName())) {
						targetUrl = session.activeMasterUrl;
						continue;
					}
				}
				return null;
			} finally {
				if (conn != null) try { conn.disconnect(); } catch (Throwable ignored) {}
			}
		}
		return null;
	}

	@Nullable
	private PlaylistSnapshot fetchLivePlaylistSnapshot(@NonNull ProxySession session, @NonNull String childUrl) {
		HttpURLConnection conn = null;
		try {
			OpenResult open = openUpstreamConnection(session, childUrl, null, true);
			conn = open.conn;
			if (open.statusCode < 200 || open.statusCode >= 300) return null;
			byte[] body = readBoundedBytes(conn.getInputStream(), MAX_MANIFEST_BYTES);
			String trimmed = stripBom(new String(body, StandardCharsets.UTF_8)).trim();
			if (!trimmed.startsWith("#EXTM3U")) return null;
			boolean nonRawTs = trimmed.contains("#EXT-X-MAP:")
					|| trimmed.contains("METHOD=AES-128")
					|| trimmed.contains("METHOD=SAMPLE-AES");
			long targetSec = 6L;
			Matcher tm = TARGET_DURATION_TAG.matcher(trimmed);
			if (tm.find()) {
				try { targetSec = Math.max(2L, Math.min(15L, Long.parseLong(tm.group(1)))); }
				catch (NumberFormatException ignored) {}
			}
			long mediaSeq = -1L;
			Matcher sm = MEDIA_SEQUENCE_TAG.matcher(trimmed);
			if (sm.find()) {
				try { mediaSeq = Long.parseLong(sm.group(1)); }
				catch (NumberFormatException ignored) {}
			}
			List<String> segs = extractAllMediaSegmentUris(open.finalUrl, trimmed);
			return new PlaylistSnapshot(open.finalUrl, segs, targetSec, mediaSeq, trimmed.contains("#EXT-X-ENDLIST"), nonRawTs);
		} catch (Throwable ignored) {
			return null;
		} finally {
			if (conn != null) try { conn.disconnect(); } catch (Throwable ignored) {}
		}
	}

	@Nullable
	private byte[] fetchOrWaitSegmentBytes(@NonNull ProxySession session, @NonNull String segUrl) {
		CachedPayload hit = getCachedSegment(segUrl);
		if (hit != null && hit.data.length > 0) return hit.data;

		CompletableFuture<CachedPayload> inflight = inFlightPrefetches.get(segUrl);
		if (inflight != null) {
			try {
				CachedPayload joined = inflight.get(12_000, TimeUnit.MILLISECONDS);
				if (joined != null && joined.data.length > 0) return joined.data;
			} catch (Throwable ignored) {
			}
		}

		byte[] bestPartial = null;
		for (int attempt = 0; attempt < 2 && !session.closed; attempt++) {
			HttpURLConnection conn = null;
			try {
				OpenResult open = openUpstreamConnection(session, segUrl, null, false);
				conn = open.conn;
				if (open.statusCode >= 200 && open.statusCode < 300) {
					long expectedLen = conn.getContentLengthLong();
					int cap = (expectedLen > 0 && expectedLen <= 32L * 1024L * 1024L)
							? (int) expectedLen : MAX_PREFETCH_SEGMENT_BYTES;
					byte[] data = readBoundedBytes(conn.getInputStream(), cap);
					if (expectedLen > 0 && data.length < expectedLen) {
						Log.w("[PHOENIX_TS_WARN] Short segment read (attempt ", attempt + 1, "): got ",
								data.length, "B / expected ", expectedLen, "B for ", segUrl);
						if (bestPartial == null || data.length > bestPartial.length) {
							bestPartial = data;
						}
						if (attempt == 0) tryRotateEdgeIpForSegment(session, segUrl);
						continue;
					}
					if (data.length > 0) {
						byte[] healed = healPartialMpegTsPmt(session, data);
						recordSegmentClockInfo(session, segUrl, healed);
						String ct = (open.contentType != null) ? open.contentType : "video/mp2t";
						putCachedSegment(segUrl, healed, ct);
						return healed;
					}
				} else if (attempt == 0 && open.statusCode >= 500) {
					tryRotateEdgeIpForSegment(session, segUrl);
				}
			} catch (Throwable ex) {
				if (attempt == 0) tryRotateEdgeIpForSegment(session, segUrl);
			} finally {
				if (conn != null) try { conn.disconnect(); } catch (Throwable ignored) {}
			}
		}
		return (bestPartial != null && bestPartial.length > 0)
				? healPartialMpegTsPmt(session, bestPartial) : null;
	}

	private void tryRotateEdgeIpForSegment(@NonNull ProxySession session, @NonNull String segUrl) {
		try {
			String host = new URL(segUrl).getHost();
			if (host == null || GlobalMirrorResolver.isIpLiteral(host)) return;
			String prevIp = session.hostPinnedIp.remove(host.toLowerCase(Locale.ROOT));
			if (prevIp != null) session.failedPinnedIps.add(prevIp);
			List<String> altIps = GlobalMirrorResolver.resolveAlternateIpsViaDoH(host, prevIp);
			for (String altIp : altIps) {
				if (!session.failedPinnedIps.contains(altIp)) {
					session.hostPinnedIp.put(host.toLowerCase(Locale.ROOT), altIp);
					Log.i("[PHOENIX_TS_EDGE] Rotated segment edge IP for ", host, " -> ", altIp);
					return;
				}
			}
		} catch (Throwable ignored) {
		}
	}

	@NonNull
	private byte[] rewriteAndSanitizeHls(@NonNull ProxySession session,
										 @NonNull String baseUrl,
										 @NonNull String m3u8Text) {
		String[] lines = m3u8Text.split("\\r?\\n");
		StringBuilder sb = new StringBuilder(m3u8Text.length() + 512);
		boolean isMediaPlaylist = m3u8Text.contains("#EXTINF");
		boolean isMasterPlaylist = !isMediaPlaylist && m3u8Text.contains("#EXT-X-STREAM-INF:");
		// When sanitizeManifest==true on a multi-variant master playlist (escalated after Rung #1 failed),
		// inspect REAL .ts PAT/PMT bytes to drop lying audio-only / video-only variants!
		if (isMasterPlaylist && session.sanitizeManifest && !m3u8Text.contains("#EXT-X-MEDIA:")) {
			String pinnedMaster = buildBinaryVerifiedSingleVariantMaster(session, baseUrl, lines);
			if (pinnedMaster != null) {
				lines = pinnedMaster.split("\\r?\\n");
			}
		}
		boolean masterHasExplicitRes = isMasterPlaylist && masterContainsExplicitResolution(lines);
		boolean masterHasVideoVariant = isMasterPlaylist && masterContainsVideoVariant(lines, masterHasExplicitRes);
		List<String> segmentUpstreamUrls = isMediaPlaylist ? new ArrayList<>() : null;
		boolean skipNextVariantUri = false;
		int keptVariants = 0;
		int droppedAudioVariants = 0;
		boolean sawDiscontinuityBeforeNextSeg = false;
		SegmentClockInfo prevKnownClock = null;

		for (int idx = 0; idx < lines.length; idx++) {
			String line = lines[idx].trim();
			if (line.isEmpty()) continue;

			if (line.startsWith("#")) {
				if (isMediaPlaylist && line.startsWith("#EXT-X-DISCONTINUITY")) {
					sawDiscontinuityBeforeNextSeg = true;
				}
				// Virtual Healed HLS: auto-inject #EXT-X-DISCONTINUITY before #EXTINF when prefetched
				// segment telemetry reveals a genuine upstream PTS reset (< -2s or > +15s) or PMT flip!
				if (isMediaPlaylist && line.startsWith("#EXTINF:") && !sawDiscontinuityBeforeNextSeg && prevKnownClock != null) {
					String upcomingUri = findNextNonCommentLine(lines, idx + 1);
					String upcomingAbs = (upcomingUri != null) ? resolveUrl(baseUrl, upcomingUri) : null;
					if (upcomingAbs != null) {
						SegmentClockInfo curClock = session.segmentClockCache.get(segmentIdentityKey(upcomingAbs));
						if (curClock != null) {
							long delta = TsPacketStitcher.signedPtsDiff(curClock.firstPts, prevKnownClock.lastPts);
							boolean clockReset = (delta < -(2L * 90_000L)) || (delta > (15L * 90_000L));
							boolean pmtFlip = (curClock.pmtSig != prevKnownClock.pmtSig);
							if (clockReset || pmtFlip) {
								sb.append("#EXT-X-DISCONTINUITY\n");
								sawDiscontinuityBeforeNextSeg = true;
								if (session.loggedDiscontinuityCount < 2) {
									session.loggedDiscontinuityCount++;
									Log.i("[PHOENIX_HLS_HEAL] Auto-injected #EXT-X-DISCONTINUITY (clockReset=",
											clockReset, ", pmtFlip=", pmtFlip, ", deltaMs=", (delta / 90L), ")");
								}
							}
						}
					}
				}
				if (isMasterPlaylist && line.startsWith("#EXT-X-STREAM-INF:")) {
					String nextUriLine = findNextNonCommentLine(lines, idx + 1);
					// Drop audio-only variants from video master playlists BEFORE optional sanitization,
					// preventing ExoPlayer on cellular from dropping into an audio-only rendition!
					if (masterHasVideoVariant && isAudioOnlyStreamInf(line, nextUriLine, masterHasExplicitRes)) {
						skipNextVariantUri = true;
						droppedAudioVariants++;
						continue;
					}
					skipNextVariantUri = false;
					keptVariants++;
					if (session.sanitizeManifest) {
						line = sanitizeStreamInf(line);
					}
				}
				// Rewrite quoted URI="..." attributes (#EXT-X-KEY, #EXT-X-MAP, #EXT-X-MEDIA, etc.)
				if (line.contains("URI=\"")) {
					line = rewriteQuotedUriAttributes(session, baseUrl, line);
				}
				sb.append(line).append('\n');
			} else {
				if (skipNextVariantUri) {
					skipNextVariantUri = false;
					continue;
				}
				String absUrl = resolveUrl(baseUrl, line);
				if (absUrl == null) {
					sb.append(line).append('\n');
					continue;
				}
				String uid = session.registerUrl(absUrl);
				String ext = inferCleanExtension(absUrl);
				if (isMediaPlaylist && (ext.equals(".m3u8") || ext.equals(".bin"))) {
					ext = m3u8Text.contains("#EXT-X-MAP:") ? ".m4s" : ".ts";
				}
				sb.append("/s/").append(session.id).append("/r/").append(uid).append(ext).append('\n');
				if (segmentUpstreamUrls != null) {
					segmentUpstreamUrls.add(absUrl);
					if (session.hlsSegmentUrls.size() > 256) session.hlsSegmentUrls.clear();
					session.hlsSegmentUrls.add(absUrl);
					prevKnownClock = session.segmentClockCache.get(segmentIdentityKey(absUrl));
					sawDiscontinuityBeforeNextSeg = false;
				}
			}
		}

		// Proactively prefetch upcoming live segments into localhost RAM!
		if (session.enablePrefetch && segmentUpstreamUrls != null && !segmentUpstreamUrls.isEmpty()) {
			boolean isVod = m3u8Text.contains("#EXT-X-ENDLIST");
			int count = segmentUpstreamUrls.size();
			if (isVod) {
				for (int i = 0; i < Math.min(2, count); i++) {
					schedulePrefetch(session, segmentUpstreamUrls.get(i));
				}
			} else {
				// Live HLS: 2 segments on battery/metered or standby pre-warm (matches live edge, halves wasted radio);
				// 4 segments when plugged in on unmetered Wi-Fi.
				int prefetchDepth = (session.isPrewarmStandby || !isDeviceChargingSafe() || isNetworkMeteredSafe()) ? 2 : 4;
				int start = Math.max(0, count - prefetchDepth);
				for (int i = start; i < count; i++) {
					schedulePrefetch(session, segmentUpstreamUrls.get(i));
				}
			}
		}

		if (isMasterPlaylist && (droppedAudioVariants > 0 || m3u8Text.contains("#EXT-X-MEDIA:"))) {
			Log.i("[PHOENIX_PROXY] Master HLS structure: keptVariants=", keptVariants,
					", droppedAudioOnly=", droppedAudioVariants,
					", hasExtXMedia=", m3u8Text.contains("#EXT-X-MEDIA:"),
					", sanitized=", session.sanitizeManifest);
		}
		return sb.toString().getBytes(StandardCharsets.UTF_8);
	}

	private void schedulePrefetch(@NonNull ProxySession session, @NonNull String segUrl) {
		if (session.closed || getCachedSegment(segUrl) != null) return;
		CompletableFuture<CachedPayload> existing = inFlightPrefetches.get(segUrl);
		if (existing != null) return;

		CompletableFuture<CachedPayload> future = new CompletableFuture<>();
		if (inFlightPrefetches.putIfAbsent(segUrl, future) != null) return;

		prefetchPool.execute(() -> {
			HttpURLConnection conn = null;
			try {
				if (session.closed) {
					future.complete(null);
					return;
				}
				OpenResult open = openUpstreamConnection(session, segUrl, null, true);
				conn = open.conn;
				if (open.statusCode >= 200 && open.statusCode < 300) {
					long cl = conn.getContentLengthLong();
					if (cl > MAX_PREFETCH_SEGMENT_BYTES) {
						future.complete(null);
						return;
					}
					byte[] data = readBoundedBytes(conn.getInputStream(), MAX_PREFETCH_SEGMENT_BYTES);
					if (cl > 0 && data.length < cl) {
						Log.w("[PHOENIX_TS_WARN] Discarding truncated prefetch: ", data.length, "B / ", cl, "B");
						future.complete(null);
						return;
					}
					if (data.length > 0 && !session.closed) {
						byte[] healed = healPartialMpegTsPmt(session, data);
						recordSegmentClockInfo(session, segUrl, healed);
						String ct = (open.contentType != null) ? open.contentType : "video/mp2t";
						CachedPayload payload = new CachedPayload(healed, ct, SystemClock.elapsedRealtime());
						putCachedSegment(segUrl, healed, ct);
						future.complete(payload);
						return;
					}
				}
				future.complete(null);
			} catch (Throwable ignored) {
				future.complete(null);
			} finally {
				inFlightPrefetches.remove(segUrl, future);
				if (conn != null) {
					try { conn.disconnect(); } catch (Throwable ignored) {}
				}
			}
		});
	}

	@NonNull
	private static String computeLivePlaylistSignature(@NonNull String m3u8Text) {
		String seq = "?";
		Matcher m = MEDIA_SEQUENCE_TAG.matcher(m3u8Text);
		if (m.find()) seq = m.group(1);
		String lastUri = "";
		for (String raw : m3u8Text.split("\\r?\\n")) {
			String t = raw.trim();
			if (!t.isEmpty() && !t.startsWith("#")) lastUri = t;
		}
		return seq + "|" + lastUri;
	}

	@Nullable
	private static String findNextNonCommentLine(@NonNull String[] lines, int startIdx) {
		for (int i = startIdx; i < lines.length; i++) {
			String t = lines[i].trim();
			if (t.isEmpty() || t.startsWith("#")) continue;
			return t;
		}
		return null;
	}

	private static boolean hasValidResolutionAttr(@NonNull String streamInfLine) {
		String upper = streamInfLine.toUpperCase(Locale.ROOT);
		return upper.contains("RESOLUTION=") && !upper.contains("RESOLUTION=0X0");
	}

	private static boolean masterContainsExplicitResolution(@NonNull String[] lines) {
		for (String raw : lines) {
			String line = raw.trim();
			if (line.startsWith("#EXT-X-STREAM-INF:") && hasValidResolutionAttr(line)) {
				return true;
			}
		}
		return false;
	}

	private static boolean masterContainsVideoVariant(@NonNull String[] lines, boolean masterHasExplicitRes) {
		for (int i = 0; i < lines.length; i++) {
			String line = lines[i].trim();
			if (line.startsWith("#EXT-X-STREAM-INF:")
					&& !isAudioOnlyStreamInf(line, findNextNonCommentLine(lines, i + 1), masterHasExplicitRes)) {
				return true;
			}
		}
		return false;
	}

	private static boolean isAudioOnlyStreamInf(@NonNull String streamInfLine,
												@Nullable String variantUri,
												boolean masterHasExplicitRes) {
		if (hasValidResolutionAttr(streamInfLine)) return false;
		Matcher cm = CODECS_VALUE_ATTR.matcher(streamInfLine);
		if (cm.find()) {
			String c = cm.group(1).toLowerCase(Locale.ROOT);
			boolean hasVideoCodec = c.contains("avc") || c.contains("hvc") || c.contains("hev")
					|| c.contains("vp09") || c.contains("vp9") || c.contains("av01") || c.contains("mp4v");
			boolean hasAudioCodec = c.contains("mp4a") || c.contains("ac-3") || c.contains("ec-3")
					|| c.contains("opus") || c.contains("mp3");
			if (hasAudioCodec && !hasVideoCodec) return true;
			if (hasVideoCodec) return false;
		}
		// If peer variants in this master playlist declare RESOLUTION=WxH and this variant omits it,
		// this is an Apple-HLS cellular audio-only fallback variant!
		if (masterHasExplicitRes) return true;
		if (variantUri != null) {
			String lowUri = variantUri.toLowerCase(Locale.ROOT);
			if (lowUri.contains("audio") || lowUri.contains("_ao.") || lowUri.contains("_ao_")) return true;
		}
		Matcher bm = BANDWIDTH_ATTR.matcher(streamInfLine);
		if (bm.find()) {
			try {
				long bw = Long.parseLong(bm.group(1));
				if (bw > 0 && bw < 260_000L) return true;
			} catch (NumberFormatException ignored) {
			}
		}
		return false;
	}

	@NonNull
	private static String sanitizeStreamInf(@NonNull String line) {
		String body = line.substring("#EXT-X-STREAM-INF:".length());
		body = CODECS_ATTR.matcher(body).replaceAll("");
		body = CC_ATTR.matcher(body).replaceAll("");
		body = body.trim();
		if (body.startsWith(",")) {
			body = body.substring(1).trim();
		}
		return "#EXT-X-STREAM-INF:" + body;
	}

	@NonNull
	private String rewriteQuotedUriAttributes(@NonNull ProxySession session,
											  @NonNull String baseUrl,
											  @NonNull String line) {
		boolean isAes128Key = line.startsWith("#EXT-X-KEY:") && line.toUpperCase(Locale.ROOT).contains("METHOD=AES-128");
		Matcher m = QUOTED_URI_ATTR.matcher(line);
		StringBuffer out = new StringBuffer(line.length() + 64);
		while (m.find()) {
			String rel = m.group(1);
			String abs = resolveUrl(baseUrl, rel);
			if (abs != null && abs.toLowerCase(Locale.ROOT).startsWith("http")) {
				String uid = session.registerUrl(abs);
				if (isAes128Key) session.aesKeyUrls.add(abs);
				String ext = isAes128Key ? ".key" : inferCleanExtension(abs);
				String replacement = "URI=\"/s/" + session.id + "/r/" + uid + ext + "\"";
				m.appendReplacement(out, Matcher.quoteReplacement(replacement));
			}
		}
		m.appendTail(out);
		return out.toString();
	}

	@Nullable
	private String tryUnwrapChannelListM3u(@NonNull ProxySession session, @NonNull String m3uText) {
		String[] lines = m3uText.split("\\r?\\n");
		int tested = 0;
		for (String raw : lines) {
			String line = raw.trim();
			if (line.isEmpty() || line.startsWith("#")) continue;
			if (!line.toLowerCase(Locale.ROOT).startsWith("http")) continue;
			tested++;
			IptvStreamProfile.ParsedRequest innerReq = IptvStreamProfile.parse(line);
			IptvStreamProfile.NegotiationResult sniff =
					IptvStreamProfile.sniffFormat(innerReq, session.itemUserAgent);
			if (sniff.success) {
				Log.i("[PHOENIX_PROXY] Auto-unwrapped live inner stream from M3U: ", sniff.resolvedUri);
				session.activeHeaders = new LinkedHashMap<>(sniff.headers);
				return sniff.resolvedUri.toString();
			}
			if (tested >= 4) break;
		}
		return null;
	}

	private static final class OpenResult {
		final HttpURLConnection conn;
		final int statusCode;
		final String finalUrl;
		@Nullable final String contentType;

		OpenResult(HttpURLConnection conn, int statusCode, String finalUrl, @Nullable String contentType) {
			this.conn = conn;
			this.statusCode = statusCode;
			this.finalUrl = finalUrl;
			this.contentType = contentType;
		}
	}

	@NonNull
	private OpenResult openUpstreamConnection(
			@NonNull ProxySession session,
			@NonNull String startUrl,
			@Nullable String rangeHeader,
			boolean prefetch) throws IOException {
		String currentUrl = startUrl;
		int connTimeout = prefetch ? 4500 : CONNECT_TIMEOUT_MS;
		int readTimeout = prefetch ? 10000 : READ_TIMEOUT_MS;

		for (int hop = 0; hop <= MAX_REDIRECTS; hop++) {
			URL url = new URL(currentUrl);
			String origHost = url.getHost();
			String pinnedIp = (origHost != null)
					? session.hostPinnedIp.get(origHost.toLowerCase(Locale.ROOT)) : null;
			URL connectUrl = url;
			if (pinnedIp != null && !GlobalMirrorResolver.isIpLiteral(origHost)) {
				String direct = GlobalMirrorResolver.buildDirectIpUrl(currentUrl, pinnedIp);
				if (direct != null) connectUrl = new URL(direct);
			}
			HttpURLConnection conn = (HttpURLConnection) connectUrl.openConnection();
			if (pinnedIp != null && origHost != null) {
				String hostHdr = (url.getPort() > 0) ? (origHost + ":" + url.getPort()) : origHost;
				conn.setRequestProperty("Host", hostHdr);
				if (conn instanceof HttpsURLConnection httpsConn) {
					httpsConn.setSSLSocketFactory(createSniSocketFactory(origHost));
					httpsConn.setHostnameVerifier((h, sslSession) ->
							HttpsURLConnection.getDefaultHostnameVerifier().verify(origHost, sslSession));
				}
			}
			conn.setInstanceFollowRedirects(false);
			conn.setConnectTimeout(connTimeout);
			conn.setReadTimeout(readTimeout);
			conn.setRequestMethod("GET");
			conn.setUseCaches(false);

			Map<String, String> hdrs = session.activeHeaders;
			boolean hasUa = false;
			for (Map.Entry<String, String> e : hdrs.entrySet()) {
				String k = e.getKey();
				if ("Cookie".equalsIgnoreCase(k)) continue;
				if ("User-Agent".equalsIgnoreCase(k)) hasUa = true;
				conn.setRequestProperty(k, e.getValue());
			}
			if (!hasUa) {
				conn.setRequestProperty("User-Agent", IptvStreamProfile.resolveBrowserUserAgent());
			}
			conn.setRequestProperty("Accept", "*/*");
			conn.setRequestProperty("Connection", "keep-alive");
			// Disable automatic gzip on binary segments/Range requests to prevent corrupt Content-Length
			if (!looksLikePlaylistUrl(currentUrl) || (rangeHeader != null && !rangeHeader.isEmpty())) {
				conn.setRequestProperty("Accept-Encoding", "identity");
			}
			if (rangeHeader != null && !rangeHeader.isEmpty()) {
				conn.setRequestProperty("Range", rangeHeader);
			}
			synchronized (session.cookies) {
				if (!session.cookies.isEmpty()) {
					conn.setRequestProperty("Cookie", buildCookieHeader(session.cookies));
				}
			}

			int code = conn.getResponseCode();
			captureSetCookies(conn, session.cookies);

			if (code == 301 || code == 302 || code == 303 || code == 307 || code == 308) {
				String loc = conn.getHeaderField("Location");
				conn.disconnect();
				if (loc == null || loc.trim().isEmpty()) {
					throw new IOException("Redirect without Location header");
				}
				currentUrl = new URL(url, loc.trim()).toString();
				continue;
			}
			return new OpenResult(conn, code, currentUrl, conn.getContentType());
		}
		throw new IOException("Too many redirects");
	}

	@NonNull
	private static SSLSocketFactory createSniSocketFactory(@NonNull String sniHost) {
		String key = sniHost.toLowerCase(Locale.ROOT);
		SSLSocketFactory cached = SNI_SOCKET_FACTORIES.get(key);
		if (cached != null) return cached;

		final SSLSocketFactory base;
		try {
			SSLContext ctx = sharedTlsContext;
			if (ctx == null) {
				ctx = SSLContext.getInstance("TLS");
				ctx.init(null, null, null);
				sharedTlsContext = ctx;
			}
			base = ctx.getSocketFactory();
		} catch (Exception ex) {
			return (SSLSocketFactory) SSLSocketFactory.getDefault();
		}
		SSLSocketFactory created = new SSLSocketFactory() {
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
		if (SNI_SOCKET_FACTORIES.size() >= MAX_CACHED_SNI_FACTORIES) {
			SNI_SOCKET_FACTORIES.clear();
		}
		SSLSocketFactory prev = SNI_SOCKET_FACTORIES.putIfAbsent(key, created);
		return (prev != null) ? prev : created;
	}

	@Nullable
	private CachedPayload getCachedSegment(@NonNull String url) {
		long now = SystemClock.elapsedRealtime();
		synchronized (cacheLock) {
			CachedPayload p = segmentCache.get(url);
			if (p == null) return null;
			if ((now - p.storedAtMs) > SEGMENT_CACHE_TTL_MS) {
				segmentCache.remove(url);
				totalCachedBytes = Math.max(0L, totalCachedBytes - p.data.length);
				return null;
			}
			return p;
		}
	}

	private void putCachedSegment(@NonNull String url, @NonNull byte[] data, @NonNull String contentType) {
		if (data.length == 0 || data.length > MAX_PREFETCH_SEGMENT_BYTES) return;
		long now = SystemClock.elapsedRealtime();
		synchronized (cacheLock) {
			CachedPayload old = segmentCache.remove(url);
			if (old != null) totalCachedBytes = Math.max(0L, totalCachedBytes - old.data.length);

			while ((totalCachedBytes + data.length) > MAX_CACHE_TOTAL_BYTES && !segmentCache.isEmpty()) {
				Iterator<Map.Entry<String, CachedPayload>> it = segmentCache.entrySet().iterator();
				if (!it.hasNext()) break;
				Map.Entry<String, CachedPayload> evict = it.next();
				it.remove();
				totalCachedBytes = Math.max(0L, totalCachedBytes - evict.getValue().data.length);
			}
			segmentCache.put(url, new CachedPayload(data, contentType, now));
			totalCachedBytes += data.length;
		}
	}

	private static void writeBufferedResponse(
			@NonNull OutputStream out,
			@NonNull byte[] data,
			@NonNull String contentType,
			@Nullable String rangeHeader,
			boolean headOnly) throws IOException {
		int total = data.length;
		int start = 0;
		int end = total - 1;
		boolean partial = false;

		if (rangeHeader != null && rangeHeader.startsWith("bytes=") && total > 0) {
			String spec = rangeHeader.substring(6).trim();
			int dash = spec.indexOf('-');
			if (dash >= 0) {
				try {
					String sPart = spec.substring(0, dash).trim();
					String ePart = spec.substring(dash + 1).trim();
					if (!sPart.isEmpty()) start = Integer.parseInt(sPart);
					if (!ePart.isEmpty()) end = Math.min(Integer.parseInt(ePart), total - 1);
					if (start >= 0 && start <= end && start < total) {
						partial = true;
					} else {
						start = 0;
						end = total - 1;
					}
				} catch (NumberFormatException ignored) {
				}
			}
		}

		int len = (total == 0) ? 0 : (end - start + 1);
		StringBuilder hdr = new StringBuilder(256);
		hdr.append("HTTP/1.1 ").append(partial ? "206 Partial Content" : "200 OK").append("\r\n");
		hdr.append("Content-Type: ").append(contentType).append("\r\n");
		hdr.append("Content-Length: ").append(len).append("\r\n");
		if (partial) {
			hdr.append("Content-Range: bytes ").append(start).append('-').append(end)
					.append('/').append(total).append("\r\n");
		}
		hdr.append("Accept-Ranges: bytes\r\n");
		hdr.append("Cache-Control: no-cache\r\n");
		hdr.append("Connection: close\r\n\r\n");
		out.write(hdr.toString().getBytes(StandardCharsets.US_ASCII));
		if (!headOnly && len > 0) {
			out.write(data, start, len);
		}
		out.flush();
	}

	private static void sendError(@NonNull OutputStream out, int code, @NonNull String msg) throws IOException {
		String resp = "HTTP/1.1 " + code + " " + msg + "\r\nContent-Length: 0\r\nConnection: close\r\n\r\n";
		out.write(resp.getBytes(StandardCharsets.US_ASCII));
		out.flush();
	}

	@Nullable
	private static String readHttpLine(@NonNull InputStream in) throws IOException {
		ByteArrayOutputStream baos = new ByteArrayOutputStream(128);
		int prev = -1, b;
		while ((b = in.read()) != -1) {
			if (b == '\n') break;
			if (b != '\r') baos.write(b);
			prev = b;
			if (baos.size() > 8192) break;
		}
		if (b == -1 && prev == -1 && baos.size() == 0) return null;
		return baos.toString("ISO-8859-1");
	}

	@NonNull
	private static byte[] readBoundedBytes(@NonNull InputStream in, int maxBytes) throws IOException {
		ByteArrayOutputStream baos = new ByteArrayOutputStream(8192);
		byte[] buf = new byte[16384];
		int total = 0;
		try (InputStream stream = in) {
			int n;
			while (total < maxBytes && (n = stream.read(buf, 0, Math.min(buf.length, maxBytes - total))) > 0) {
				baos.write(buf, 0, n);
				total += n;
			}
		}
		return baos.toByteArray();
	}

	private static boolean looksLikePlaylistUrl(@NonNull String url) {
		String low = url.toLowerCase(Locale.ROOT);
		int q = low.indexOf('?');
		String path = (q > 0) ? low.substring(0, q) : low;
		return path.endsWith(".m3u8") || path.endsWith(".m3u") || path.endsWith(".mpd");
	}

	private static boolean isClearlyBinaryContentType(@Nullable String contentType) {
		if (contentType == null) return false;
		String ct = contentType.toLowerCase(Locale.ROOT);
		if (ct.contains("mpegurl") || ct.contains("dash+xml") || ct.startsWith("text/")) return false;
		return ct.startsWith("audio/") || ct.startsWith("video/") || ct.contains("ogg") || ct.contains("aac");
	}

	private static boolean looksLikeManifestResponse(@NonNull String url, @Nullable String contentType) {
		if (looksLikePlaylistUrl(url)) return true;
		if (contentType == null) return false;
		String ct = contentType.toLowerCase(Locale.ROOT);
		return ct.contains("mpegurl") || ct.contains("vnd.apple.mpegurl") || ct.contains("dash+xml");
	}

	private static boolean isHtmlError(@NonNull String trimmed) {
		String low = trimmed.toLowerCase(Locale.ROOT);
		return low.startsWith("<!doctype html") || low.startsWith("<html")
				|| low.startsWith("<head") || low.contains("<title>403") || low.contains("<title>404");
	}

	private static boolean isChannelListM3u(@NonNull String trimmed) {
		if (!trimmed.startsWith("#EXTM3U")) return false;
		if (trimmed.contains("#EXT-X-TARGETDURATION") || trimmed.contains("#EXT-X-STREAM-INF")
				|| trimmed.contains("#EXT-X-MEDIA-SEQUENCE")) {
			return false;
		}
		return trimmed.contains("#EXTINF:-1") || trimmed.contains("tvg-id=")
				|| trimmed.contains("group-title=");
	}

	@NonNull
	private static String inferCleanExtension(@NonNull String url) {
		String low = url.toLowerCase(Locale.ROOT);
		int q = low.indexOf('?');
		String path = (q > 0) ? low.substring(0, q) : low;
		if (path.endsWith(".m3u8") || path.endsWith(".m3u")) return ".m3u8";
		if (path.endsWith(".mpd")) return ".mpd";
		if (path.endsWith(".m4s")) return ".m4s";
		if (path.endsWith(".mp4")) return ".mp4";
		if (path.endsWith(".aac")) return ".aac";
		if (path.endsWith(".mp3")) return ".mp3";
		if (path.endsWith(".key")) return ".key";
		if (path.endsWith(".ts")) return ".ts";
		return ".bin";
	}

	@NonNull
	private static String stripBom(@NonNull String s) {
		return (!s.isEmpty() && s.charAt(0) == '\uFEFF') ? s.substring(1) : s;
	}

	private static boolean isDashManifestText(@NonNull String text) {
		String low = text.toLowerCase(Locale.ROOT);
		return low.contains("<mpd") && (low.contains("urn:mpeg:dash") || low.contains("<period") || low.contains("<adaptationset"));
	}

	/**
	 * Rewrites MPEG-DASH {@code <MPD>} manifests so relative & absolute {@code <BaseURL>} targets
	 * resolve through {@code /s/<sessionId>/b/<baseId>/}, giving DASH full cookie, DoH, keep-alive,
	 * and mirror-healing support without touching {@code <ContentProtection>} DRM nodes.
	 */
	@NonNull
	private byte[] rewriteDashMpd(@NonNull ProxySession session,
								  @NonNull String finalMpdUrl,
								  @NonNull String mpdXml) {
		String defaultBaseDir = extractBaseDirectory(finalMpdUrl);
		Matcher bm = DASH_BASE_URL_TAG.matcher(mpdXml);
		StringBuffer sb = new StringBuffer(mpdXml.length() + 256);
		boolean rewroteAnyBase = false;
		while (bm.find()) {
			String attrs = bm.group(1);
			String rawBase = bm.group(2).trim();
			String absBase = resolveUrl(finalMpdUrl, rawBase);
			if (absBase != null && absBase.toLowerCase(Locale.ROOT).startsWith("http")) {
				// If BaseURL points directly to a media file (.mp4/.m4s), register as exact resource
				String low = absBase.toLowerCase(Locale.ROOT);
				int qIdx = low.indexOf('?');
				String pOnly = (qIdx > 0) ? low.substring(0, qIdx) : low;
				String replacementUrl;
				if (pOnly.endsWith(".mp4") || pOnly.endsWith(".m4s") || pOnly.endsWith(".m4a") || pOnly.endsWith(".m4v")) {
					String uid = session.registerUrl(absBase);
					replacementUrl = "/s/" + session.id + "/r/" + uid + inferCleanExtension(absBase);
				} else {
					String bid = session.registerBaseUrl(absBase);
					replacementUrl = "/s/" + session.id + "/b/" + bid + "/";
				}
				String repTag = "<BaseURL" + attrs + ">" + replacementUrl + "</BaseURL>";
				bm.appendReplacement(sb, Matcher.quoteReplacement(repTag));
				rewroteAnyBase = true;
			}
		}
		bm.appendTail(sb);
		String result = sb.toString();
		if (!rewroteAnyBase && defaultBaseDir != null) {
			String bid = session.registerBaseUrl(defaultBaseDir);
			String injected = "<BaseURL>/s/" + session.id + "/b/" + bid + "/</BaseURL>";
			Matcher openMpd = DASH_MPD_OPEN_TAG.matcher(result);
			if (openMpd.find()) {
				result = openMpd.replaceFirst(Matcher.quoteReplacement(openMpd.group(1) + "\n" + injected));
			}
		}
		return result.getBytes(StandardCharsets.UTF_8);
	}

	@Nullable
	private static String extractBaseDirectory(@NonNull String urlStr) {
		try {
			int q = urlStr.indexOf('?');
			String noQuery = (q > 0) ? urlStr.substring(0, q) : urlStr;
			int lastSlash = noQuery.lastIndexOf('/');
			return (lastSlash > 8) ? noQuery.substring(0, lastSlash + 1) : (noQuery + "/");
		} catch (Exception ignored) {
			return null;
		}
	}

	@Nullable
	private static String extractFirstVariantUri(@NonNull String baseUrl, @NonNull String masterM3u8) {
		for (String raw : masterM3u8.split("\\r?\\n")) {
			String line = raw.trim();
			if (line.isEmpty() || line.startsWith("#")) continue;
			return resolveUrl(baseUrl, line);
		}
		return null;
	}

	@Nullable
	private static String resolveUrl(@NonNull String baseUrl, @NonNull String rel) {
		try {
			return new URL(new URL(baseUrl), rel.trim()).toString();
		} catch (Exception ignored) {
			return null;
		}
	}

	private static void captureSetCookies(@NonNull HttpURLConnection conn,
										  @NonNull Map<String, String> cookies) {
		Map<String, List<String>> fields = conn.getHeaderFields();
		if (fields == null) return;
		synchronized (cookies) {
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
	}

	private static void mergeCookies(@NonNull String cookieStr, @NonNull Map<String, String> cookies) {
		synchronized (cookies) {
			for (String p : cookieStr.split(";")) {
				int eq = p.indexOf('=');
				if (eq > 0) cookies.put(p.substring(0, eq).trim(), p.substring(eq + 1).trim());
			}
		}
	}

	@NonNull
	private static String buildCookieHeader(@NonNull Map<String, String> cookies) {
		StringBuilder sb = new StringBuilder();
		for (Map.Entry<String, String> e : cookies.entrySet()) {
			if (sb.length() > 0) sb.append("; ");
			sb.append(e.getKey()).append('=').append(e.getValue());
		}
		return sb.toString();
	}
}
