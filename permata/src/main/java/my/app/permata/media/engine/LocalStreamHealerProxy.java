package my.app.permata.media.engine;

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
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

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

	private static final LocalStreamHealerProxy INSTANCE = new LocalStreamHealerProxy();

	// Keep primary connect crisp (4.5s) so DoH + alt-IP + HTTP + Global Mirror healing completes
	// well inside ExoPlayer's 20s localhost read timeout without premature socket abort.
	private static final int CONNECT_TIMEOUT_MS = 4500;
	private static final int READ_TIMEOUT_MS = 9000;
	private static final int MAX_REDIRECTS = 6;
	private static final int MAX_MANIFEST_BYTES = 512 * 1024;
	private static final int MAX_PREFETCH_SEGMENT_BYTES = 4 * 1024 * 1024;
	private static final long MAX_CACHE_TOTAL_BYTES = 16L * 1024L * 1024L;
	private static final long SEGMENT_CACHE_TTL_MS = 45_000L;
	private static final long SESSION_IDLE_TTL_MS = 10L * 60_000L;
	private static final int MAX_ACTIVE_SESSIONS = 8;
	private static final int MAX_URLS_PER_SESSION = 512;

	private static final Pattern QUOTED_URI_ATTR = Pattern.compile("URI=\"([^\"]+)\"");
	private static final Pattern CODECS_ATTR = Pattern.compile("(?:^|,)\\s*CODECS=\"[^\"]*\"");
	private static final Pattern CC_ATTR = Pattern.compile("(?:^|,)\\s*CLOSED-CAPTIONS=(?:\"[^\"]*\"|[^,\\s]+)");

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

	private final ExecutorService requestPool = new ThreadPoolExecutor(
			2, 20, 30L, TimeUnit.SECONDS,
			new LinkedBlockingQueue<>(64),
			r -> {
				Thread t = new Thread(r, "Permata-HealerReq");
				t.setDaemon(true);
				return t;
			},
			new ThreadPoolExecutor.CallerRunsPolicy());

	private final ExecutorService prefetchPool = Executors.newFixedThreadPool(3, r -> {
		Thread t = new Thread(r, "Permata-HealerPrefetch");
		t.setDaemon(true);
		t.setPriority(Thread.NORM_PRIORITY - 1);
		return t;
	});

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
		public final boolean enablePrefetch;

		volatile String activeMasterUrl;
		@NonNull volatile Map<String, String> activeHeaders;
		volatile int activeProfileIndex;
		volatile long lastHealUptimeMs;
		volatile boolean httpFallbackTried;
		volatile boolean upstreamDead;
		final ConcurrentHashMap<String, String> hostPinnedIp = new ConcurrentHashMap<>();
		@Nullable volatile byte[] lastGoodMediaPlaylist;
		volatile long lastGoodPlaylistUptimeMs;
		volatile int consecutivePlaylistCushions;
		@Nullable volatile String lastError;
		volatile long lastAccessMs;
		volatile boolean closed;

		final Map<String, String> cookies = Collections.synchronizedMap(new LinkedHashMap<>());
		final AtomicInteger urlSeq = new AtomicInteger(1);
		final Object urlMapLock = new Object();
		final LinkedHashMap<String, String> idToUrl = new LinkedHashMap<>(64, 0.75f, true);
		final LinkedHashMap<String, String> urlToId = new LinkedHashMap<>(64, 0.75f, true);

		ProxySession(@NonNull String id, @NonNull Uri proxyUri, @NonNull String originalUrl,
					 @Nullable String channelName,
					 @Nullable String itemUserAgent, @NonNull Map<String, String> initialHeaders,
					 int initialProfile, @NonNull List<String> siblingMirrors,
					 boolean sanitizeManifest, boolean enablePrefetch) {
			this.id = id;
			this.proxyUri = proxyUri;
			this.originalUrl = originalUrl;
			this.channelName = channelName;
			this.activeMasterUrl = originalUrl;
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

		public boolean isUpstreamDead() {
			return upstreamDead;
		}

		@Nullable
		public String getLastError() {
			return lastError;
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
			try {
				Socket client = ss.accept();
				client.setSoTimeout(15_000);
				client.setTcpNoDelay(true);
				requestPool.execute(() -> handleClient(client));
			} catch (Throwable ex) {
				if (running && !ss.isClosed()) {
					Log.w("[PHOENIX_PROXY] Accept error: ", ex.getMessage());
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
		if (!ensureStarted()) return null;

		pruneIdleSessions();

		String cleanUrl = IptvStreamProfile.parse(rawOrCleanUrl).cleanUrl;
		GlobalMirrorResolver.indexLocalChannel(channelName, cleanUrl);
		String id = UUID.randomUUID().toString().replace("-", "").substring(0, 12);
		String ext = inferCleanExtension(cleanUrl);
		Uri proxyUri = Uri.parse("http://127.0.0.1:" + port + "/s/" + id + "/master" + ext);

		ProxySession session = new ProxySession(
				id, proxyUri, cleanUrl, channelName, itemUserAgent, initialHeaders, initialProfile,
				siblingMirrors, sanitizeManifest, enablePrefetch);
		sessions.put(id, session);
		return session;
	}

	public void closeSession(@Nullable ProxySession session) {
		if (session == null) return;
		session.closed = true;
		sessions.remove(session.id);
	}

	private void pruneIdleSessions() {
		long now = SystemClock.elapsedRealtime();
		for (Map.Entry<String, ProxySession> e : sessions.entrySet()) {
			ProxySession s = e.getValue();
			if (s.closed || (now - s.lastAccessMs) > SESSION_IDLE_TTL_MS) {
				s.closed = true;
				sessions.remove(e.getKey());
			}
		}
		if (sessions.size() >= MAX_ACTIVE_SESSIONS) {
			String oldestKey = null;
			long oldestTs = Long.MAX_VALUE;
			for (Map.Entry<String, ProxySession> e : sessions.entrySet()) {
				if (e.getValue().lastAccessMs < oldestTs) {
					oldestTs = e.getValue().lastAccessMs;
					oldestKey = e.getKey();
				}
			}
			if (oldestKey != null) {
				ProxySession removed = sessions.remove(oldestKey);
				if (removed != null) removed.closed = true;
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
			String path = parts[1].trim();
			int q = path.indexOf('?');
			if (q >= 0) path = path.substring(0, q);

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

		// Fast path: check RAM prefetch cache or in-flight prefetch future for non-master segments
		if (!isMaster && session.enablePrefetch && !looksLikePlaylistUrl(upstreamUrl)) {
			CachedPayload hit = getCachedSegment(upstreamUrl);
			if (hit != null) {
				writeBufferedResponse(out, hit.data, hit.contentType, rangeHeader, headOnly);
				return;
			}
			CompletableFuture<CachedPayload> inflight = inFlightPrefetches.get(upstreamUrl);
			if (inflight != null) {
				try {
					CachedPayload joined = inflight.get(5500, TimeUnit.MILLISECONDS);
					if (joined != null && joined.data.length > 0) {
						writeBufferedResponse(out, joined.data, joined.contentType, rangeHeader, headOnly);
						return;
					}
				} catch (Throwable ignored) {
				}
			}
		}

		// Try up to 2 attempts (attempt 0 normal, attempt 1 after inline healing if needed)
		String targetUrl = upstreamUrl;
		for (int healAttempt = 0; healAttempt < 2; healAttempt++) {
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
						byte[] peek = new byte[256];
						int pLen = bin.read(peek, 0, peek.length);
						bin.reset();
						if (pLen > 0) {
							String pHead = stripBom(new String(peek, 0, pLen, StandardCharsets.UTF_8)).trim();
							if (pHead.startsWith("#EXTM3U") || isHtmlError(pHead)) {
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

						byte[] rewritten = rewriteAndSanitizeHls(session, open.finalUrl, trimmed);
						if (trimmed.contains("#EXTINF") && !trimmed.contains("#EXT-X-ENDLIST")) {
							session.lastGoodMediaPlaylist = rewritten;
							session.lastGoodPlaylistUptimeMs = SystemClock.elapsedRealtime();
							session.consecutivePlaylistCushions = 0;
						}
						if (isMaster) {
							Log.i("[PHOENIX_PROXY] Served master HLS (", rewritten.length, "B, sanitized=",
									session.sanitizeManifest, ") for ", open.finalUrl);
						}
						writeBufferedResponse(out, rewritten, "application/vnd.apple.mpegurl", rangeHeader, headOnly);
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
						boolean shouldCache = !isMaster && session.enablePrefetch
								&& code == 200 && rangeHeader == null
								&& contentLen > 0 && contentLen <= MAX_PREFETCH_SEGMENT_BYTES;
						ByteArrayOutputStream cacheBuf = shouldCache
								? new ByteArrayOutputStream((int) contentLen) : null;
						byte[] buf = new byte[32768];
						try (InputStream in = bin) {
							int n;
							while ((n = in.read(buf)) > 0) {
								out.write(buf, 0, n);
								if (cacheBuf != null) cacheBuf.write(buf, 0, n);
							}
							out.flush();
						}
						if (cacheBuf != null && cacheBuf.size() == contentLen) {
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
				if (healAttempt == 0 && (code == 401 || code == 403 || code == 406 || code == 451
						|| code == 404 || code == 410 || code >= 500)) {
					if (isMaster || code == 401 || code == 403) {
						if (tryHealSession(session, code, "HTTP " + code)) {
							targetUrl = (isMaster || looksLikePlaylistUrl(upstreamUrl))
									? session.activeMasterUrl : upstreamUrl;
							continue;
						}
					} else {
						// Transient segment glitch: brief pause and single retry
						try { Thread.sleep(200L); } catch (InterruptedException ignored) {
							Thread.currentThread().interrupt();
						}
						continue;
					}
				}

				// Cushion transient mid-stream live playlist glitches so LibVLC doesn't hit EndReached
				if (!isMaster && looksLikePlaylistUrl(upstreamUrl) && code >= 500
						&& tryServeCachedPlaylistCushion(session, out, rangeHeader, headOnly, "HTTP " + code)) {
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
				if (healAttempt == 0 && !session.closed) {
					// Step 1: Try DoH alternate IPv4/IPv6 bypass (defeats ISP DNS poisoning & dead single edges)
					if (isMaster && tryPinAlternateIpViaDoH(session, targetUrl, ioe)) {
						continue;
					}
					// Step 2: Try full mirror healing (siblings + multi-ISP + CloudFront alternates + global iptv-org)
					if (isMaster && tryHealSession(session, -1, ioe.getClass().getSimpleName())) {
						targetUrl = session.activeMasterUrl;
						continue;
					}
					// Step 3: If HTTPS timed out/TLS failed, try cleartext HTTP fallback before marking dead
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
					if (!isMaster) {
						try { Thread.sleep(200L); } catch (InterruptedException ignored) {
							Thread.currentThread().interrupt();
						}
						continue;
					}
				}
				if (!isMaster && looksLikePlaylistUrl(upstreamUrl)
						&& tryServeCachedPlaylistCushion(session, out, rangeHeader, headOnly, ioe.getClass().getSimpleName())) {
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

	private static boolean tryServeCachedPlaylistCushion(
			@NonNull ProxySession session,
			@NonNull OutputStream out,
			@Nullable String rangeHeader,
			boolean headOnly,
			@NonNull String glitchReason) throws IOException {
		byte[] cached = session.lastGoodMediaPlaylist;
		long ageMs = SystemClock.elapsedRealtime() - session.lastGoodPlaylistUptimeMs;
		if (cached != null && ageMs >= 0L && ageMs <= 14_000L && session.consecutivePlaylistCushions < 2) {
			session.consecutivePlaylistCushions++;
			Log.w("[PHOENIX_PROXY] Cushioned transient live playlist glitch (", glitchReason,
					") with last-good playlist #", session.consecutivePlaylistCushions);
			writeBufferedResponse(out, cached, "application/vnd.apple.mpegurl", rangeHeader, headOnly);
			return true;
		}
		return false;
	}

	private boolean tryPinAlternateIpViaDoH(@NonNull ProxySession session,
											@NonNull String targetUrl,
											@NonNull IOException ioe) {
		try {
			URL u = new URL(targetUrl);
			String host = u.getHost();
			if (host == null || GlobalMirrorResolver.isIpLiteral(host)) return false;
			String failedIp = GlobalMirrorResolver.extractFailedIpFromError(ioe);
			List<String> altIps = GlobalMirrorResolver.resolveAlternateIpsViaDoH(host, failedIp);
			if (altIps.isEmpty()) return false;
			for (String altIp : altIps) {
				if (session.closed) return false;
				Log.i("[PHOENIX_DOH] Testing DoH alternate IP ", altIp, " for ", host);
				session.hostPinnedIp.put(host.toLowerCase(Locale.ROOT), altIp);
				return true;
			}
		} catch (Throwable ignored) {
		}
		return false;
	}

	private boolean tryHealSession(@NonNull ProxySession session, int httpCode, @NonNull String reason) {
		synchronized (session) {
			long now = SystemClock.elapsedRealtime();
			if (session.closed || (session.lastHealUptimeMs > 0L && (now - session.lastHealUptimeMs) < 15_000L)) {
				return false;
			}
			session.lastHealUptimeMs = now;
		}
		Log.i("[PHOENIX_PROXY] Healing ", session.originalUrl, " after ", reason);
		IptvStreamProfile.ParsedRequest req = IptvStreamProfile.parse(session.originalUrl);

		IptvStreamProfile.NegotiationResult res = null;
		if ((httpCode == 401 || httpCode == 403 || httpCode == 406 || httpCode == 451)
				&& !IptvStreamProfile.hasVerifiedHostProfile(req.cleanUri)) {
			res = IptvStreamProfile.negotiate(req, session.itemUserAgent, session.activeProfileIndex);
		}
		if (res == null || !res.success) {
			// Merge local sibling mirrors + cross-playlist catalog + multi-CDN + global iptv-org directory
			List<String> combinedMirrors = new ArrayList<>(session.siblingMirrors);
			List<String> discovered = GlobalMirrorResolver.discoverExternalMirrors(
					req.cleanUrl, session.channelName, true);
			if (!discovered.isEmpty()) {
				Log.i("[PHOENIX_DIR] Discovered ", discovered.size(),
						" global/CDN mirror candidates for ", session.channelName, ": ", discovered);
				combinedMirrors.addAll(discovered);
			}
			if (!combinedMirrors.isEmpty() || IptvStreamProfile.hasMultiNodeHint(req.cleanUrl)) {
				res = IptvStreamProfile.negotiateMirrors(req, session.itemUserAgent, combinedMirrors);
			}
		}
		if (res != null && res.success) {
			session.upstreamDead = false;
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

	@NonNull
	private byte[] rewriteAndSanitizeHls(@NonNull ProxySession session,
										 @NonNull String baseUrl,
										 @NonNull String m3u8Text) {
		String[] lines = m3u8Text.split("\\r?\\n");
		StringBuilder sb = new StringBuilder(m3u8Text.length() + 512);
		boolean isMediaPlaylist = m3u8Text.contains("#EXTINF");
		List<String> segmentUpstreamUrls = isMediaPlaylist ? new ArrayList<>() : null;

		for (String rawLine : lines) {
			String line = rawLine.trim();
			if (line.isEmpty()) continue;

			if (line.startsWith("#")) {
				// Sanitize #EXT-X-STREAM-INF to eliminate SampleQueueMappingException on lying CODECS
				if (session.sanitizeManifest && line.startsWith("#EXT-X-STREAM-INF:")) {
					line = sanitizeStreamInf(line);
				}
				// Rewrite quoted URI="..." attributes (#EXT-X-KEY, #EXT-X-MAP, #EXT-X-MEDIA, etc.)
				if (line.contains("URI=\"")) {
					line = rewriteQuotedUriAttributes(session, baseUrl, line);
				}
				sb.append(line).append('\n');
			} else {
				String absUrl = resolveUrl(baseUrl, line);
				if (absUrl == null) {
					sb.append(line).append('\n');
					continue;
				}
				String uid = session.registerUrl(absUrl);
				String ext = inferCleanExtension(absUrl);
				if (isMediaPlaylist && ext.equals(".m3u8")) {
					ext = ".ts";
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
		Matcher m = QUOTED_URI_ATTR.matcher(line);
		StringBuffer out = new StringBuffer(line.length() + 64);
		while (m.find()) {
			String rel = m.group(1);
			String abs = resolveUrl(baseUrl, rel);
			if (abs != null && abs.toLowerCase(Locale.ROOT).startsWith("http")) {
				String uid = session.registerUrl(abs);
				String ext = inferCleanExtension(abs);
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
