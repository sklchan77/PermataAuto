package my.app.permata.media.engine;

import android.content.Context;
import android.net.ConnectivityManager;
import android.net.Uri;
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
	private static final int MAX_PREFETCH_SEGMENT_BYTES = 4 * 1024 * 1024;
	private static final long MAX_CACHE_TOTAL_BYTES = 24L * 1024L * 1024L;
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

		ProxySession(@NonNull String id, @NonNull Uri proxyUri, @NonNull String originalUrl,
					 @NonNull String initialUpstreamUrl,
					 @Nullable String channelName,
					 @Nullable String itemUserAgent, @NonNull Map<String, String> initialHeaders,
					 int initialProfile, @NonNull List<String> siblingMirrors,
					 boolean sanitizeManifest, boolean enablePrefetch) {
			this.id = id;
			this.proxyUri = proxyUri;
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
				Log.i("[PHOENIX_PROXY] IPv4 Loopback Stream Healer started on ",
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

		ProxySession session = new ProxySession(
				id, proxyUri, cleanOrigin, cleanUpstream, channelName, itemUserAgent, initialHeaders,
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
				// Match Rung #1 (sanitizeManifest=false) so claimPrewarmedSession() gets instant HITs!
				ProxySession warm = new ProxySession(
						id, proxyUri, cleanOrigin, upstreamUrl, channelName, itemUserAgent,
						hdrs, prof, siblingMirrors, false, !isMetered);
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
										" (wifiSegPrefetch=", !isMetered, ")");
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
							Log.i("[PHOENIX_PROXY] Served master HLS (", rewritten.length, "B, sanitized=",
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
						// Cache discrete HLS segments (both known Content-Length AND Transfer-Encoding: chunked)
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
							putCachedSegment(upstreamUrl, cacheBuf.toByteArray(), respCt);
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
			// Poll at ~half target duration (2.0s���3.5s) independently per rendition (video + audio)
			long periodMs = Math.max(2000L, Math.min(3500L, (targetSec * 1000L) / 2L));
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

	@NonNull
	private byte[] rewriteAndSanitizeHls(@NonNull ProxySession session,
										 @NonNull String baseUrl,
										 @NonNull String m3u8Text) {
		String[] lines = m3u8Text.split("\\r?\\n");
		StringBuilder sb = new StringBuilder(m3u8Text.length() + 512);
		boolean isMediaPlaylist = m3u8Text.contains("#EXTINF");
		boolean isMasterPlaylist = !isMediaPlaylist && m3u8Text.contains("#EXT-X-STREAM-INF:");
		boolean masterHasExplicitRes = isMasterPlaylist && masterContainsExplicitResolution(lines);
		boolean masterHasVideoVariant = isMasterPlaylist && masterContainsVideoVariant(lines, masterHasExplicitRes);
		List<String> segmentUpstreamUrls = isMediaPlaylist ? new ArrayList<>() : null;
		boolean skipNextVariantUri = false;
		int keptVariants = 0;
		int droppedAudioVariants = 0;

		for (int idx = 0; idx < lines.length; idx++) {
			String line = lines[idx].trim();
			if (line.isEmpty()) continue;

			if (line.startsWith("#")) {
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
				// Live HLS: prefetch the last 4 segments into RAM for seamless zero-pause playback
				int start = Math.max(0, count - 4);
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
					if (data.length > 0 && !session.closed) {
						String ct = (open.contentType != null) ? open.contentType : "video/mp2t";
						CachedPayload payload = new CachedPayload(data, ct, SystemClock.elapsedRealtime());
						putCachedSegment(segUrl, data, ct);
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
