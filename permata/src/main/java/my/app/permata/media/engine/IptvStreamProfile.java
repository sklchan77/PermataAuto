package my.app.permata.media.engine;

import android.net.Uri;
import android.os.SystemClock;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import my.app.utils.function.Supplier;
import my.app.utils.log.Log;
import my.app.utils.net.http.HttpFileDownloader;

/**
 * World-class adaptive IPTV protocol, header, redirect, and payload negotiator
 * shared across {@code ExoPlayerEngine} and {@code VlcEngine}.
 *
 * Capabilities:
 * - Parses Kodi/VLC inline pipe headers ({@code url|User-Agent=...&Referer=...&Origin=...&Cookie=...})
 *   and explicit per-URL {@code #EXTVLCOPT} / {@code #KODIPROP} headers.
 * - Routes non-ExoPlayer protocols (RTMP/RTMPS/UDP/RTP/MMS/MMSH/SMB/FTP) cleanly to LibVLC.
 * - Detects plain-HTTP custom-port IPTV relays that benefit from HTTP/1.1 + Cookie persistence.
 * - On HTTP 401/403/406/451 or HTTP/2 protocol failures, negotiates off-main-thread across
 *   6 battle-tested IPTV client profiles (Browser Chrome, VLC+Referer, Lavf/FFmpeg+SelfRef,
 *   ExoMedia/Android STB+Origin, IPTVSmarters Minimal, Dalvik Android) with cross-protocol
 *   redirect tracking, Set-Cookie capture, HTML false-200 rejection, and container sniffing.
 * - Caches the winning profile, HTTP/1.1 preference, tolerant-HLS flag, and cookies per
 *   {@code host:port} so subsequent channels on the same server start on try #1.
 */
public final class IptvStreamProfile {

	public static final int PROFILE_BROWSER_CHROME = 0;
	public static final int PROFILE_VLC_REFERER = 1;
	public static final int PROFILE_LAVF_SELF_REFERER = 2;
	public static final int PROFILE_EXOMEDIA_STB = 3;
	public static final int PROFILE_IPTV_SMARTERS = 4;
	public static final int PROFILE_DALVIK_ANDROID = 5;
	public static final int PROFILE_COUNT = 6;

	public static final String MIME_HLS = "application/x-mpegURL";
	public static final String MIME_DASH = "application/dash+xml";
	public static final String MIME_SS = "application/vnd.ms-sstr+xml";
	public static final String MIME_MP2T = "video/mp2t";

	private static final String FALLBACK_BROWSER_UA =
			"Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Mobile Safari/537.36";
	private static final String UA_VLC = "VLC/3.0.21 LibVLC/3.0.21";
	private static final String UA_LAVF = "Lavf/60.16.100";
	private static final String UA_EXOMEDIA = "ExoMedia 4.3.0 (43000) / Android 14";
	private static final String UA_SMARTERS = "IPTVSmartersPlayer";
	private static final String UA_DALVIK = "Dalvik/2.1.0 (Linux; U; Android 14)";

	private static final long HOST_CACHE_TTL_MS = 2L * 60L * 60L * 1000L; // 2 hours
	private static final int MAX_HOST_CACHE_ENTRIES = 256;
	private static final int MAX_EXPLICIT_URL_ENTRIES = 512;
	private static final int PROBE_CONNECT_TIMEOUT_MS = 2500;
	private static final int PROBE_READ_TIMEOUT_MS = 3500;
	private static final int MAX_REDIRECTS = 6;

	private static final ConcurrentHashMap<String, HostPolicy> HOST_CACHE = new ConcurrentHashMap<>();
	private static final ConcurrentHashMap<String, Map<String, String>> EXPLICIT_URL_HEADERS = new ConcurrentHashMap<>();

	private IptvStreamProfile() {
	}

	public static final class ParsedRequest {
		@NonNull public final Uri cleanUri;
		@NonNull public final String cleanUrl;
		@NonNull public final Map<String, String> explicitHeaders;

		ParsedRequest(@NonNull Uri cleanUri, @NonNull String cleanUrl,
					  @NonNull Map<String, String> explicitHeaders) {
			this.cleanUri = cleanUri;
			this.cleanUrl = cleanUrl;
			this.explicitHeaders = explicitHeaders;
		}
	}

	public static final class HostPolicy {
		public final int profileIndex;
		public final boolean preferHttp11;
		public final boolean needsTolerantHls;
		@Nullable public final String cookie;
		public final long updatedAtMs;

		HostPolicy(int profileIndex, boolean preferHttp11, boolean needsTolerantHls,
				   @Nullable String cookie, long updatedAtMs) {
			this.profileIndex = profileIndex;
			this.preferHttp11 = preferHttp11;
			this.needsTolerantHls = needsTolerantHls;
			this.cookie = cookie;
			this.updatedAtMs = updatedAtMs;
		}
	}

	public static final class NegotiationResult {
		public final boolean success;
		public final int profileIndex;
		@NonNull public final Uri resolvedUri;
		@Nullable public final String detectedMimeType;
		@NonNull public final Map<String, String> headers;
		public final boolean useHttp11;
		public final boolean preferVlc;
		@NonNull public final String summary;

		NegotiationResult(boolean success, int profileIndex, @NonNull Uri resolvedUri,
						  @Nullable String detectedMimeType, @NonNull Map<String, String> headers,
						  boolean useHttp11, boolean preferVlc, @NonNull String summary) {
			this.success = success;
			this.profileIndex = profileIndex;
			this.resolvedUri = resolvedUri;
			this.detectedMimeType = detectedMimeType;
			this.headers = headers;
			this.useHttp11 = useHttp11;
			this.preferVlc = preferVlc;
			this.summary = summary;
		}
	}

	@NonNull
	public static String resolveBrowserUserAgent() {
		Supplier<String> def = HttpFileDownloader.AGENT.getDefaultValue();
		String ua = (def != null) ? def.get() : null;
		return (ua != null && !(ua = ua.trim()).isEmpty()) ? ua : FALLBACK_BROWSER_UA;
	}

	/**
	 * Strips any Kodi/VLC {@code |Header=Value&...} suffix so the returned URL is RFC-valid
	 * for {@code URI}/{@code Rid} storage and VFS resolution.
	 */
	@NonNull
	public static String stripPipeHeaders(@NonNull String rawUrl) {
		int pipe = rawUrl.indexOf('|');
		return (pipe > 0) ? rawUrl.substring(0, pipe).trim() : rawUrl.trim();
	}

	/**
	 * Registers explicit headers (e.g., from {@code #EXTVLCOPT}, {@code #KODIPROP}, or pipe syntax)
	 * for a stream URL so both ExoPlayer and LibVLC automatically apply them during playback.
	 */
	public static void registerExplicitHeaders(@NonNull String rawOrCleanUrl,
											   @Nullable Map<String, String> headers) {
		if (headers == null || headers.isEmpty()) return;
		String clean = stripPipeHeaders(rawOrCleanUrl);
		if (clean.isEmpty()) return;
		if (EXPLICIT_URL_HEADERS.size() >= MAX_EXPLICIT_URL_ENTRIES) {
			EXPLICIT_URL_HEADERS.clear();
		}
		Map<String, String> normalized = new LinkedHashMap<>();
		Map<String, String> existing = EXPLICIT_URL_HEADERS.get(clean);
		if (existing != null) normalized.putAll(existing);
		for (Map.Entry<String, String> e : headers.entrySet()) {
			String k = canonicalHeaderName(e.getKey());
			String v = (e.getValue() != null) ? e.getValue().trim() : "";
			if (!k.isEmpty() && !v.isEmpty()) {
				normalized.put(k, v);
			}
		}
		if (!normalized.isEmpty()) {
			EXPLICIT_URL_HEADERS.put(clean, Collections.unmodifiableMap(normalized));
		}
	}

	@NonNull
	public static ParsedRequest parse(@NonNull Uri rawUri) {
		return parse(rawUri.toString());
	}

	@NonNull
	public static ParsedRequest parse(@NonNull String rawUrl) {
		String trimmed = rawUrl.trim();
		Map<String, String> headers = new LinkedHashMap<>();
		String clean = trimmed;

		int pipe = trimmed.indexOf('|');
		if (pipe > 0) {
			clean = trimmed.substring(0, pipe).trim();
			String headerPart = trimmed.substring(pipe + 1).trim();
			parseHeaderQueryString(headerPart, headers);
		}

		Map<String, String> registered = EXPLICIT_URL_HEADERS.get(clean);
		if (registered != null && !registered.isEmpty()) {
			for (Map.Entry<String, String> e : registered.entrySet()) {
				if (!headers.containsKey(e.getKey())) {
					headers.put(e.getKey(), e.getValue());
				}
			}
		}

		return new ParsedRequest(Uri.parse(clean), clean, headers);
	}

	public static void parseHeaderQueryString(@Nullable String headerStr,
											  @NonNull Map<String, String> out) {
		if (headerStr == null || headerStr.isEmpty()) return;
		String[] pairs = headerStr.split("&");
		for (String pair : pairs) {
			int eq = pair.indexOf('=');
			if (eq <= 0) continue;
			String rawKey = urlDecodeSafe(pair.substring(0, eq).trim());
			String rawVal = urlDecodeSafe(pair.substring(eq + 1).trim());
			String key = canonicalHeaderName(rawKey);
			if (!key.isEmpty() && !rawVal.isEmpty()) {
				out.put(key, rawVal);
			}
		}
	}

	/**
	 * Returns true for protocols that LibVLC handles natively and ExoPlayer does not.
	 */
	public static boolean isVlcPreferredProtocol(@Nullable Uri uri) {
		if (uri == null) return false;
		String s = uri.getScheme();
		if (s == null) return false;
		switch (s.toLowerCase(Locale.ROOT)) {
			case "rtmp":
			case "rtmps":
			case "udp":
			case "rtp":
			case "mms":
			case "mmsh":
			case "smb":
			case "ftp":
				return true;
			default:
				return false;
		}
	}

	public static boolean isHttpScheme(@Nullable Uri uri) {
		if (uri == null) return false;
		String s = uri.getScheme();
		return s != null && ("http".equalsIgnoreCase(s) || "https".equalsIgnoreCase(s));
	}

	/**
	 * Plain-HTTP custom-port relays (e.g. :8000, :8080, :25461, :8880, :98) frequently rely on
	 * HTTP/1.1 connection semantics, session cookies, and cross-protocol redirects where
	 * DefaultHttpDataSource + CookieManager is far more compatible than Cronet.
	 */
	public static boolean shouldPreferHttp11(@Nullable Uri uri) {
		if (uri == null) return false;
		HostPolicy policy = getHostPolicy(uri);
		if (policy != null && policy.preferHttp11) return true;
		String scheme = uri.getScheme();
		if ("http".equalsIgnoreCase(scheme)) {
			int port = uri.getPort();
			if (port > 0 && port != 80 && port != 443) return true;
		}
		return false;
	}

	public static boolean hostNeedsTolerantHls(@Nullable Uri uri) {
		HostPolicy policy = getHostPolicy(uri);
		return policy != null && policy.needsTolerantHls;
	}

	@Nullable
	public static HostPolicy getHostPolicy(@Nullable Uri uri) {
		String key = hostKey(uri);
		if (key == null) return null;
		HostPolicy p = HOST_CACHE.get(key);
		if (p == null) return null;
		if ((SystemClock.elapsedRealtime() - p.updatedAtMs) > HOST_CACHE_TTL_MS) {
			HOST_CACHE.remove(key);
			return null;
		}
		return p;
	}

	public static void markHostPrefersHttp11(@Nullable Uri uri) {
		String key = hostKey(uri);
		if (key == null) return;
		HostPolicy old = getHostPolicy(uri);
		int prof = (old != null) ? old.profileIndex : PROFILE_BROWSER_CHROME;
		boolean tolHls = (old != null) && old.needsTolerantHls;
		String cookie = (old != null) ? old.cookie : null;
		putHostPolicy(key, new HostPolicy(prof, true, tolHls, cookie, SystemClock.elapsedRealtime()));
	}

	public static void markHostNeedsTolerantHls(@Nullable Uri uri) {
		String key = hostKey(uri);
		if (key == null) return;
		HostPolicy old = getHostPolicy(uri);
		int prof = (old != null) ? old.profileIndex : PROFILE_BROWSER_CHROME;
		boolean http11 = (old != null) && old.preferHttp11;
		String cookie = (old != null) ? old.cookie : null;
		putHostPolicy(key, new HostPolicy(prof, http11, true, cookie, SystemClock.elapsedRealtime()));
	}

	public static void cacheWinningProfile(@Nullable Uri uri, int profileIndex,
										   boolean preferHttp11, @Nullable String cookie) {
		String key = hostKey(uri);
		if (key == null) return;
		HostPolicy old = getHostPolicy(uri);
		boolean tolHls = (old != null) && old.needsTolerantHls;
		String mergedCookie = (cookie != null && !cookie.isEmpty())
				? cookie : ((old != null) ? old.cookie : null);
		putHostPolicy(key, new HostPolicy(profileIndex, preferHttp11, tolHls,
				mergedCookie, SystemClock.elapsedRealtime()));
	}

	private static void putHostPolicy(@NonNull String key, @NonNull HostPolicy policy) {
		if (HOST_CACHE.size() >= MAX_HOST_CACHE_ENTRIES) {
			HOST_CACHE.clear();
		}
		HOST_CACHE.put(key, policy);
	}

	@NonNull
	public static Map<String, String> buildHeadersForProfile(
			int profileIndex,
			@NonNull String cleanUrl,
			@Nullable String itemUserAgent,
			@Nullable Map<String, String> explicitHeaders,
			@Nullable String cachedCookie) {
		Map<String, String> h = new LinkedHashMap<>();
		String origin = extractOrigin(cleanUrl);

		switch (profileIndex) {
			case PROFILE_VLC_REFERER:
				h.put("User-Agent", UA_VLC);
				h.put("Accept", "*/*");
				if (origin != null) h.put("Referer", origin + "/");
				break;
			case PROFILE_LAVF_SELF_REFERER:
				h.put("User-Agent", UA_LAVF);
				h.put("Accept", "*/*");
				h.put("Referer", cleanUrl);
				if (origin != null) h.put("Origin", origin);
				break;
			case PROFILE_EXOMEDIA_STB:
				h.put("User-Agent", UA_EXOMEDIA);
				h.put("Accept", "*/*");
				if (origin != null) {
					h.put("Referer", origin + "/");
					h.put("Origin", origin);
				}
				break;
			case PROFILE_IPTV_SMARTERS:
				h.put("User-Agent", UA_SMARTERS);
				h.put("Accept", "*/*");
				break;
			case PROFILE_DALVIK_ANDROID:
				h.put("User-Agent", UA_DALVIK);
				h.put("Accept", "*/*");
				break;
			case PROFILE_BROWSER_CHROME:
			default:
				String ua = (itemUserAgent != null && !itemUserAgent.trim().isEmpty())
						? itemUserAgent.trim() : resolveBrowserUserAgent();
				h.put("User-Agent", ua);
				h.put("Accept", "*/*");
				h.put("Accept-Language", "en-US,en;q=0.9");
				break;
		}

		if (cachedCookie != null && !cachedCookie.trim().isEmpty()) {
			h.put("Cookie", cachedCookie.trim());
		}

		if (explicitHeaders != null && !explicitHeaders.isEmpty()) {
			for (Map.Entry<String, String> e : explicitHeaders.entrySet()) {
				String k = canonicalHeaderName(e.getKey());
				String v = (e.getValue() != null) ? e.getValue().trim() : "";
				if (!k.isEmpty() && !v.isEmpty()) {
					// Explicit M3U headers override defaults on Profile 0, and non-UA headers always apply
					if (profileIndex == PROFILE_BROWSER_CHROME || !"User-Agent".equalsIgnoreCase(k)) {
						h.put(k, v);
					}
				}
			}
		}

		return h;
	}

	/**
	 * Builds the initial header set for a stream using any learned host policy + explicit M3U headers.
	 */
	@NonNull
	public static Map<String, String> resolveInitialHeaders(
			@NonNull ParsedRequest req,
			@Nullable String itemUserAgent) {
		HostPolicy policy = getHostPolicy(req.cleanUri);
		int prof = (policy != null) ? policy.profileIndex : PROFILE_BROWSER_CHROME;
		String cookie = (policy != null) ? policy.cookie : null;
		return buildHeadersForProfile(prof, req.cleanUrl, itemUserAgent, req.explicitHeaders, cookie);
	}

	/**
	 * Runs off-main-thread adaptive HTTP/1.1 negotiation across all IPTV client profiles.
	 * Follows cross-protocol redirects, captures Set-Cookie session tokens, rejects HTML error
	 * pages, and sniffs the true stream container/playlist format.
	 */
	@NonNull
	public static NegotiationResult negotiate(
			@NonNull ParsedRequest req,
			@Nullable String itemUserAgent,
			int failedProfileIndex) {
		StringBuilder summary = new StringBuilder();
		summary.append("statuses=[");
		boolean firstStatus = true;

		int[] order = new int[]{
				PROFILE_VLC_REFERER,
				PROFILE_EXOMEDIA_STB,
				PROFILE_LAVF_SELF_REFERER,
				PROFILE_IPTV_SMARTERS,
				PROFILE_DALVIK_ANDROID,
				PROFILE_BROWSER_CHROME
		};

		for (int prof : order) {
			if (prof == failedProfileIndex) continue;
			Map<String, String> headers = buildHeadersForProfile(
					prof, req.cleanUrl, itemUserAgent, req.explicitHeaders, null);
			ProbeOutcome out = probeSingleProfile(req.cleanUrl, headers);

			if (!firstStatus) summary.append(", ");
			firstStatus = false;
			summary.append("P").append(prof).append(':').append(out.statusLabel);

			if (out.accepted) {
				if (out.capturedCookie != null && !out.capturedCookie.isEmpty()) {
					headers = new LinkedHashMap<>(headers);
					headers.put("Cookie", out.capturedCookie);
				}
				Uri resolvedUri = Uri.parse(out.finalUrl);
				cacheWinningProfile(req.cleanUri, prof, true, out.capturedCookie);
				cacheWinningProfile(resolvedUri, prof, true, out.capturedCookie);
				if (MIME_HLS.equals(out.detectedMime)) {
					markHostNeedsTolerantHls(resolvedUri);
				}
				summary.append("] -> WIN=P").append(prof)
						.append(", mime=").append(out.detectedMime != null ? out.detectedMime : "auto");
				Log.i("[IPTV_PROBE] Negotiated ", req.cleanUrl, " | ", summary.toString());
				return new NegotiationResult(true, prof, resolvedUri, out.detectedMime,
						headers, true, out.preferVlc, summary.toString());
			}
		}

		summary.append(']');
		Log.w("[IPTV_PROBE] All profiles rejected ", req.cleanUrl, " | ", summary.toString());
		return new NegotiationResult(false, failedProfileIndex, req.cleanUri, null,
				Collections.emptyMap(), true, false, summary.toString());
	}

	/**
	 * Lightweight single-request payload sniffer for extensionless streams (e.g. Xtream/shorteners)
	 * when ExoPlayer throws {@code UnrecognizedInputFormatException}.
	 */
	@NonNull
	public static NegotiationResult sniffFormat(
			@NonNull ParsedRequest req,
			@Nullable String itemUserAgent) {
		HostPolicy policy = getHostPolicy(req.cleanUri);
		int prof = (policy != null) ? policy.profileIndex : PROFILE_BROWSER_CHROME;
		String cookie = (policy != null) ? policy.cookie : null;
		Map<String, String> headers = buildHeadersForProfile(
				prof, req.cleanUrl, itemUserAgent, req.explicitHeaders, cookie);
		ProbeOutcome out = probeSingleProfile(req.cleanUrl, headers);
		if (out.accepted) {
			if (out.capturedCookie != null && !out.capturedCookie.isEmpty()) {
				headers = new LinkedHashMap<>(headers);
				headers.put("Cookie", out.capturedCookie);
			}
			Uri resolvedUri = Uri.parse(out.finalUrl);
			return new NegotiationResult(true, prof, resolvedUri, out.detectedMime,
					headers, true, out.preferVlc, "sniff=" + out.statusLabel + ",mime=" + out.detectedMime);
		}
		return new NegotiationResult(false, prof, req.cleanUri, null,
				headers, true, false, "sniff_fail=" + out.statusLabel);
	}

	private static final class ProbeOutcome {
		final boolean accepted;
		@NonNull final String statusLabel;
		@NonNull final String finalUrl;
		@Nullable final String detectedMime;
		@Nullable final String capturedCookie;
		final boolean preferVlc;

		ProbeOutcome(boolean accepted, @NonNull String statusLabel, @NonNull String finalUrl,
					 @Nullable String detectedMime, @Nullable String capturedCookie, boolean preferVlc) {
			this.accepted = accepted;
			this.statusLabel = statusLabel;
			this.finalUrl = finalUrl;
			this.detectedMime = detectedMime;
			this.capturedCookie = capturedCookie;
			this.preferVlc = preferVlc;
		}
	}

	@NonNull
	private static ProbeOutcome probeSingleProfile(@NonNull String startUrl,
												   @NonNull Map<String, String> headers) {
		String currentUrl = startUrl;
		Map<String, String> cookies = new LinkedHashMap<>();
		String existingCookie = headers.get("Cookie");
		if (existingCookie != null && !existingCookie.isEmpty()) {
			mergeCookieString(existingCookie, cookies);
		}

		for (int hop = 0; hop <= MAX_REDIRECTS; hop++) {
			HttpURLConnection conn = null;
			try {
				URL url = new URL(currentUrl);
				conn = (HttpURLConnection) url.openConnection();
				conn.setInstanceFollowRedirects(false);
				conn.setConnectTimeout(PROBE_CONNECT_TIMEOUT_MS);
				conn.setReadTimeout(PROBE_READ_TIMEOUT_MS);
				conn.setRequestMethod("GET");
				conn.setUseCaches(false);

				for (Map.Entry<String, String> e : headers.entrySet()) {
					if (!"Cookie".equalsIgnoreCase(e.getKey())) {
						conn.setRequestProperty(e.getKey(), e.getValue());
					}
				}
				if (!cookies.isEmpty()) {
					conn.setRequestProperty("Cookie", buildCookieHeader(cookies));
				}

				int code = conn.getResponseCode();
				captureSetCookies(conn, cookies);

				if (code == 301 || code == 302 || code == 303 || code == 307 || code == 308) {
					String loc = conn.getHeaderField("Location");
					conn.disconnect();
					if (loc == null || loc.trim().isEmpty()) {
						return new ProbeOutcome(false, code + "(no-loc)", currentUrl, null, null, false);
					}
					currentUrl = new URL(url, loc.trim()).toString();
					continue;
				}

				if (code >= 200 && code < 300) {
					String contentType = conn.getContentType();
					byte[] buf = new byte[512];
					int read = 0;
					try (InputStream in = conn.getInputStream()) {
						int n;
						while (read < buf.length && (n = in.read(buf, read, buf.length - read)) > 0) {
							read += n;
							// Stop immediately once we have enough to classify live pipe
							if (read >= 188) break;
						}
					} catch (Exception ignored) {
					} finally {
						conn.disconnect();
					}

					String headText = (read > 0) ? new String(buf, 0, read, StandardCharsets.UTF_8) : "";
					String headLower = headText.trim().toLowerCase(Locale.ROOT);
					if (headLower.startsWith("<!doctype html") || headLower.startsWith("<html")
							|| headLower.startsWith("<head") || headLower.contains("<title>403")
							|| headLower.contains("<title>404") || headLower.contains("access denied")) {
						return new ProbeOutcome(false, code + "(html)", currentUrl, null, null, false);
					}

					String sniffedMime = sniffMimeType(currentUrl, contentType, buf, read, headText);
					boolean preferVlc = isFlvPayload(contentType, buf, read);
					String cookieStr = cookies.isEmpty() ? null : buildCookieHeader(cookies);
					return new ProbeOutcome(true, String.valueOf(code), currentUrl,
							sniffedMime, cookieStr, preferVlc);
				}

				conn.disconnect();
				return new ProbeOutcome(false, String.valueOf(code), currentUrl, null, null, false);
			} catch (Exception ex) {
				if (conn != null) {
					try { conn.disconnect(); } catch (Exception ignored) {}
				}
				return new ProbeOutcome(false, ex.getClass().getSimpleName(), currentUrl, null, null, false);
			}
		}

		return new ProbeOutcome(false, "redirect-loop", currentUrl, null, null, false);
	}

	@Nullable
	private static String sniffMimeType(@NonNull String url, @Nullable String contentType,
										@NonNull byte[] buf, int len, @NonNull String headText) {
		String ct = (contentType != null) ? contentType.toLowerCase(Locale.ROOT) : "";
		String trimmed = headText.trim();
		if (trimmed.startsWith("#EXTM3U") || ct.contains("mpegurl") || ct.contains("vnd.apple.mpegurl")) {
			return MIME_HLS;
		}
		if (trimmed.contains("<MPD") || ct.contains("dash+xml")) {
			return MIME_DASH;
		}
		if (trimmed.contains("<SmoothStreamingMedia") || ct.contains("ms-sstr+xml")) {
			return MIME_SS;
		}
		if ((len >= 1 && buf[0] == 0x47) || ct.contains("video/mp2t")) {
			return MIME_MP2T;
		}
		String lowUrl = url.toLowerCase(Locale.ROOT);
		int q = lowUrl.indexOf('?');
		String path = (q > 0) ? lowUrl.substring(0, q) : lowUrl;
		if (path.endsWith(".m3u8")) return MIME_HLS;
		if (path.endsWith(".mpd")) return MIME_DASH;
		if (path.endsWith(".ts")) return MIME_MP2T;
		return null;
	}

	private static boolean isFlvPayload(@Nullable String contentType, @NonNull byte[] buf, int len) {
		if (contentType != null && contentType.toLowerCase(Locale.ROOT).contains("x-flv")) return true;
		return len >= 3 && buf[0] == 'F' && buf[1] == 'L' && buf[2] == 'V';
	}

	private static void captureSetCookies(@NonNull HttpURLConnection conn,
										  @NonNull Map<String, String> cookies) {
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
				if (eq > 0) {
					cookies.put(kv.substring(0, eq).trim(), kv.substring(eq + 1).trim());
				}
			}
		}
	}

	private static void mergeCookieString(@NonNull String cookieStr,
										  @NonNull Map<String, String> cookies) {
		String[] parts = cookieStr.split(";");
		for (String p : parts) {
			int eq = p.indexOf('=');
			if (eq > 0) {
				cookies.put(p.substring(0, eq).trim(), p.substring(eq + 1).trim());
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

	@Nullable
	public static String extractOrigin(@Nullable String urlStr) {
		if (urlStr == null) return null;
		try {
			Uri u = Uri.parse(urlStr);
			String scheme = u.getScheme();
			String host = u.getHost();
			if (scheme == null || host == null || host.isEmpty()) return null;
			int port = u.getPort();
			if (port > 0 && !((port == 80 && "http".equalsIgnoreCase(scheme))
					|| (port == 443 && "https".equalsIgnoreCase(scheme)))) {
				return scheme + "://" + host + ":" + port;
			}
			return scheme + "://" + host;
		} catch (Exception ignored) {
			return null;
		}
	}

	@Nullable
	public static String hostKey(@Nullable Uri uri) {
		if (uri == null) return null;
		String host = uri.getHost();
		if (host == null || host.isEmpty()) return null;
		int port = uri.getPort();
		String low = host.toLowerCase(Locale.ROOT);
		return (port > 0) ? (low + ":" + port) : low;
	}

	@NonNull
	private static String canonicalHeaderName(@Nullable String raw) {
		if (raw == null) return "";
		String k = raw.trim();
		if (k.equalsIgnoreCase("user-agent") || k.equalsIgnoreCase("http-user-agent")) return "User-Agent";
		if (k.equalsIgnoreCase("referer") || k.equalsIgnoreCase("referrer") || k.equalsIgnoreCase("http-referrer")) return "Referer";
		if (k.equalsIgnoreCase("origin") || k.equalsIgnoreCase("http-origin")) return "Origin";
		if (k.equalsIgnoreCase("cookie") || k.equalsIgnoreCase("http-cookie")) return "Cookie";
		if (k.equalsIgnoreCase("authorization")) return "Authorization";
		if (k.equalsIgnoreCase("x-forwarded-for")) return "X-Forwarded-For";
		return k;
	}

	@NonNull
	private static String urlDecodeSafe(@NonNull String s) {
		try {
			return URLDecoder.decode(s.replace("+", "%2B"), "UTF-8");
		} catch (Exception ex) {
			return s;
		}
	}
}
