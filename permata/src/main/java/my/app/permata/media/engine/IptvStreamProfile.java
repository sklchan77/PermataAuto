package my.app.permata.media.engine;

import android.content.Context;
import android.content.SharedPreferences;
import android.net.Uri;
import android.os.SystemClock;
import android.util.Base64;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Pattern;

import my.app.permata.PermataApplication;
import my.app.permata.media.lib.MediaLib.BrowsableItem;
import my.app.permata.media.lib.MediaLib.Item;
import my.app.permata.media.lib.MediaLib.PlayableItem;
import my.app.permata.media.lib.StreamHealthChecker;
import my.app.utils.function.Supplier;
import my.app.utils.log.Log;
import my.app.utils.net.http.HttpFileDownloader;

/**
 * Adaptive IPTV protocol, header, redirect, deep-HLS verification, and multi-ISP /
 * multi-mirror failover engine shared across {@code ExoPlayerEngine} and {@code VlcEngine}.
 *
 * Capabilities:
 * - Separates clean User-Agent-only profiles from Referer/Origin profiles across 8 battle-tested
 *   IPTV client signatures.
 * - Deeply verifies HLS chains (master playlist -> child media playlist -> first segment) so
 *   false-200 manifests whose segments 403 are immediately rejected.
 * - Smart Multi-ISP & Multi-Mirror Fallback:
 *   1. Discovers sibling mirrors in the same TV group / Favorites / Playlist using strict
 *      normalized channel-name matching or identical {@code host+path+cid} matching.
 *   2. Automatically rotates multi-ISP / multi-node query parameters ({@code isp}, {@code line},
 *      {@code cdn}, {@code server}, {@code node}, {@code mirror}, {@code route}, {@code edge},
 *      {@code srv}) plus the bare parameter-stripped URL (e.g. {@code ?cid=bs25}).
 *   3. Probes candidate mirrors concurrently (4 workers, strict 6s wall-clock budget) with
 *      early-exit as soon as the first mirror passes full deep HLS/segment verification.
 *   4. Caches both per-URL working mirrors (30 min) and per-host winning ISP/profile rules
 *      (2 hours) so subsequent channels on the same server start on try #1.
 */
public final class IptvStreamProfile {

	public static final int PROFILE_BROWSER_CHROME = 0;
	public static final int PROFILE_VLC_CLEAN = 1;
	public static final int PROFILE_LAVF_CLEAN = 2;
	public static final int PROFILE_VLC_REFERER = 3;
	public static final int PROFILE_EXOMEDIA_STB = 4;
	public static final int PROFILE_IPTV_SMARTERS = 5;
	public static final int PROFILE_DALVIK_ANDROID = 6;
	public static final int PROFILE_BROWSER_REFERER = 7;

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
	private static final long MIRROR_CACHE_TTL_MS = 30L * 60L * 1000L; // 30 minutes
	private static final long RECENT_EXHAUSTED_TTL_MS = 6_000L; // prevent duplicate Exo+VLC probe storms
	private static final int MAX_HOST_CACHE_ENTRIES = 256;
	private static final int MAX_MIRROR_CACHE_ENTRIES = 256;
	private static final int MAX_EXPLICIT_URL_ENTRIES = 512;
	private static final String PREFS_NAME = "iptv_host_policy_v1";
	private static final String EDGE_POOL_PREFS_NAME = "iptv_edge_pool_v1";
	private static final long PERSISTED_POLICY_TTL_MS = 24L * 60L * 60L * 1000L; // 24 hours
	private static final int MAX_EDGE_POOL_PER_HOST = 6;
	private static final int PROBE_CONNECT_TIMEOUT_MS = 2500;
	private static final int PROBE_READ_TIMEOUT_MS = 3200;
	private static final int MIRROR_PROBE_CONNECT_MS = 2500;
	private static final int MIRROR_PROBE_READ_MS = 3200;
	private static final long MIRROR_PROBE_BUDGET_MS = 8500L;
	private static final long MIRROR_STAGGER_MS = 100L;
	private static final int MAX_MIRROR_CANDIDATES = 16;
	private static final int MAX_REDIRECTS = 6;
	private static final int MAX_PLAYLIST_SNIFF_BYTES = 8192;

	private static final String[] MULTI_NODE_QUERY_KEYS = new String[]{
			"isp", "line", "cdn", "server", "node", "mirror", "route", "edge", "srv"
	};

	private static final String[] CHANNEL_ID_QUERY_KEYS = new String[]{
			"cid", "id", "ch", "channel", "stream", "tv", "live", "vid"
	};

	private static final Pattern MIRROR_NAME_NOISE = Pattern.compile(
			"(?i)(?:"
					+ "\\b(?:isp|line|server|srv|mirror|backup|bak|alt|cdn|node|route|edge|src|link)\\s*[=:#\\-]?\\s*\\d*\\b"
					+ "|\\b(?:fhd|uhd|hd|sd|4k|1080p|720p|480p|hls|dash|mpd|m3u8|hevc|h265|h264)\\b"
					+ "|[\\(\\[]\\s*(?:\\d+|backup|mirror|alt|hd|fhd|sd|hls|dash|isp\\s*=\\s*\\d+)\\s*[\\)\\]]"
					+ "|#\\s*\\d+\\b"
					+ ")"
	);
	private static final Pattern NON_WORD_SPACES = Pattern.compile("[\\p{Punct}\\s]+");

	// Cap mirror probe concurrency to 2 workers so IPTV load-balancers never IP-ban us for request bursts
	private static final ExecutorService MIRROR_PROBE_EXECUTOR = Executors.newFixedThreadPool(2, r -> {
		Thread t = new Thread(r, "Permata-MirrorProbe");
		t.setDaemon(true);
		return t;
	});

	private static final ConcurrentHashMap<String, HostPolicy> HOST_CACHE = new ConcurrentHashMap<>();
	private static final ConcurrentHashMap<String, List<String>> RELAY_EDGE_POOL = new ConcurrentHashMap<>();
	private static volatile boolean persistedLoaded = false;
	private static volatile boolean edgePoolLoaded = false;
	private static final ConcurrentHashMap<String, MirrorResolution> MIRROR_CACHE = new ConcurrentHashMap<>();
	private static final long UNREACHABLE_HOST_COOLDOWN_MS = 12_000L;
	private static final ConcurrentHashMap<String, Long> RECENT_EXHAUSTED_PROBES = new ConcurrentHashMap<>();
	private static final ConcurrentHashMap<String, Long> RECENT_UNREACHABLE_HOSTS = new ConcurrentHashMap<>();
	private static final ConcurrentHashMap<String, Map<String, String>> EXPLICIT_URL_HEADERS = new ConcurrentHashMap<>();
	private static final ConcurrentHashMap<String, DrmConfig> EXPLICIT_URL_DRM = new ConcurrentHashMap<>();

	private IptvStreamProfile() {
	}

	public enum DrmScheme {
		CLEARKEY,
		WIDEVINE,
		PLAYREADY
	}

	/**
	 * Normalized DRM configuration extracted from M3U {@code #KODIPROP} tags or inline
	 * pipe parameters ({@code |license_type=clearkey&license_key=KID:KEY} or Widevine license URL).
	 */
	public static final class DrmConfig {
		@NonNull public final DrmScheme scheme;
		@Nullable public final String licenseUrl;
		@Nullable public final String clearKeyJson;
		@NonNull public final Map<String, String> licenseHeaders;

		public DrmConfig(@NonNull DrmScheme scheme,
						 @Nullable String licenseUrl,
						 @Nullable String clearKeyJson,
						 @NonNull Map<String, String> licenseHeaders) {
			this.scheme = scheme;
			this.licenseUrl = licenseUrl;
			this.clearKeyJson = clearKeyJson;
			this.licenseHeaders = licenseHeaders;
		}

		public boolean isInlineClearKey() {
			return scheme == DrmScheme.CLEARKEY && clearKeyJson != null && !clearKeyJson.isEmpty();
		}
	}

	public static final class ParsedRequest {
		@NonNull public final Uri cleanUri;
		@NonNull public final String cleanUrl;
		@NonNull public final Map<String, String> explicitHeaders;
		@Nullable public final DrmConfig drmConfig;

		ParsedRequest(@NonNull Uri cleanUri, @NonNull String cleanUrl,
					  @NonNull Map<String, String> explicitHeaders,
					  @Nullable DrmConfig drmConfig) {
			this.cleanUri = cleanUri;
			this.cleanUrl = cleanUrl;
			this.explicitHeaders = explicitHeaders;
			this.drmConfig = drmConfig;
		}
	}

	public static final class HostPolicy {
		public final int profileIndex;
		public final boolean profileVerified;
		public final boolean preferHttp11;
		public final boolean needsTolerantHls;
		public final boolean preferVlc;
		@Nullable public final String cookie;
		@Nullable public final String preferredParamKey;
		@Nullable public final String preferredParamValue; // "" means strip param
		public final long updatedAtMs;

		HostPolicy(int profileIndex, boolean profileVerified, boolean preferHttp11,
				   boolean needsTolerantHls, boolean preferVlc, @Nullable String cookie,
				   @Nullable String preferredParamKey, @Nullable String preferredParamValue,
				   long updatedAtMs) {
			this.profileIndex = profileIndex;
			this.profileVerified = profileVerified;
			this.preferHttp11 = preferHttp11;
			this.needsTolerantHls = needsTolerantHls;
			this.preferVlc = preferVlc;
			this.cookie = cookie;
			this.preferredParamKey = preferredParamKey;
			this.preferredParamValue = preferredParamValue;
			this.updatedAtMs = updatedAtMs;
		}
	}

	public static final class MirrorResolution {
		@NonNull public final Uri mirrorUri;
		@NonNull public final String mirrorUrl;
		public final int profileIndex;
		@Nullable public final String detectedMimeType;
		@NonNull public final Map<String, String> headers;
		public final boolean preferVlc;
		public final long updatedAtMs;

		MirrorResolution(@NonNull Uri mirrorUri, @NonNull String mirrorUrl, int profileIndex,
						 @Nullable String detectedMimeType, @NonNull Map<String, String> headers,
						 boolean preferVlc, long updatedAtMs) {
			this.mirrorUri = mirrorUri;
			this.mirrorUrl = mirrorUrl;
			this.profileIndex = profileIndex;
			this.detectedMimeType = detectedMimeType;
			this.headers = headers;
			this.preferVlc = preferVlc;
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

	private static final class MirrorCandidate {
		@NonNull final String url;
		@NonNull final String sourceTag;
		@Nullable final String mutatedParamKey;
		@Nullable final String mutatedParamValue; // "" means stripped

		MirrorCandidate(@NonNull String url, @NonNull String sourceTag,
						@Nullable String mutatedParamKey, @Nullable String mutatedParamValue) {
			this.url = url;
			this.sourceTag = sourceTag;
			this.mutatedParamKey = mutatedParamKey;
			this.mutatedParamValue = mutatedParamValue;
		}
	}

	@NonNull
	public static String resolveBrowserUserAgent() {
		Supplier<String> def = HttpFileDownloader.AGENT.getDefaultValue();
		String ua = (def != null) ? def.get() : null;
		return (ua != null && !(ua = ua.trim()).isEmpty()) ? ua : FALLBACK_BROWSER_UA;
	}

	@NonNull
	public static String stripPipeHeaders(@NonNull String rawUrl) {
		int pipe = rawUrl.indexOf('|');
		return (pipe > 0) ? rawUrl.substring(0, pipe).trim() : rawUrl.trim();
	}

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

	public static void registerDrmConfig(@NonNull String rawOrCleanUrl, @Nullable DrmConfig drm) {
		if (drm == null) return;
		String clean = stripPipeHeaders(rawOrCleanUrl);
		if (clean.isEmpty()) return;
		if (EXPLICIT_URL_DRM.size() >= MAX_EXPLICIT_URL_ENTRIES) {
			EXPLICIT_URL_DRM.clear();
		}
		EXPLICIT_URL_DRM.put(clean, drm);
	}

	/**
	 * Parses a {@code #KODIPROP:key=value} directive line from an M3U playlist into a property map.
	 * Call {@link #buildDrmConfigFromProps(Map, Map)} and {@link #registerDrmConfig(String, DrmConfig)}
	 * when the channel URL line is reached.
	 */
	public static void parseKodiPropLine(@Nullable String line, @NonNull Map<String, String> propsOut) {
		if (line == null) return;
		String t = line.trim();
		if (!t.regionMatches(true, 0, "#KODIPROP:", 0, 10)) return;
		String body = t.substring(10).trim();
		int eq = body.indexOf('=');
		if (eq <= 0) return;
		String k = body.substring(0, eq).trim().toLowerCase(Locale.ROOT);
		String v = body.substring(eq + 1).trim();
		if (!k.isEmpty() && !v.isEmpty()) {
			propsOut.put(k, v);
		}
	}

	@Nullable
	public static DrmConfig buildDrmConfigFromProps(@Nullable Map<String, String> kodiProps,
													@Nullable Map<String, String> extraHeaders) {
		if (kodiProps == null || kodiProps.isEmpty()) return null;
		String rawScheme = firstNonEmpty(kodiProps,
				"inputstream.adaptive.license_type", "license_type", "drm_scheme", "drmscheme");
		String rawKey = firstNonEmpty(kodiProps,
				"inputstream.adaptive.license_key", "license_key", "drm_license_url", "drm_license_key", "clearkey");
		if (rawKey == null || rawKey.isEmpty()) return null;

		DrmScheme scheme = parseDrmScheme(rawScheme, rawKey);
		if (scheme == null) return null;

		Map<String, String> licHeaders = new LinkedHashMap<>();
		if (extraHeaders != null && !extraHeaders.isEmpty()) {
			licHeaders.putAll(extraHeaders);
		}
		String licSpec = rawKey.trim();
		if (scheme == DrmScheme.CLEARKEY) {
			if (licSpec.toLowerCase(Locale.ROOT).startsWith("http://")
					|| licSpec.toLowerCase(Locale.ROOT).startsWith("https://")) {
				String[] split = splitLicenseUrlAndHeaders(licSpec, licHeaders);
				return new DrmConfig(DrmScheme.CLEARKEY, split[0], null, Collections.unmodifiableMap(licHeaders));
			}
			String jwk = buildClearKeyJwkJson(licSpec);
			if (jwk != null) {
				return new DrmConfig(DrmScheme.CLEARKEY, null, jwk, Collections.unmodifiableMap(licHeaders));
			}
			return null;
		}
		String[] split = splitLicenseUrlAndHeaders(licSpec, licHeaders);
		if (split[0].isEmpty()) return null;
		return new DrmConfig(scheme, split[0], null, Collections.unmodifiableMap(licHeaders));
	}

	@Nullable
	private static DrmScheme parseDrmScheme(@Nullable String rawScheme, @NonNull String rawKey) {
		if (rawScheme != null) {
			String s = rawScheme.toLowerCase(Locale.ROOT).trim();
			if (s.contains("clearkey") || s.equals("ck") || s.contains("e2719d58")) return DrmScheme.CLEARKEY;
			if (s.contains("widevine") || s.equals("wv") || s.contains("edef8ba9")) return DrmScheme.WIDEVINE;
			if (s.contains("playready") || s.equals("pr") || s.contains("9a04f079")) return DrmScheme.PLAYREADY;
		}
		// Auto-detect ClearKey from inline hex KID:KEY or JWK JSON
		String trimmedKey = rawKey.trim();
		if (trimmedKey.startsWith("{") || (trimmedKey.contains(":") && !trimmedKey.contains("://"))) {
			return DrmScheme.CLEARKEY;
		}
		return null;
	}

	@NonNull
	private static String[] splitLicenseUrlAndHeaders(@NonNull String spec, @NonNull Map<String, String> outHeaders) {
		// Kodi format: https://license.url|Header1=Val1&Header2=Val2|R{SSM}|
		int pipe = spec.indexOf('|');
		if (pipe < 0) return new String[]{spec.trim()};
		String url = spec.substring(0, pipe).trim();
		String rest = spec.substring(pipe + 1);
		int nextPipe = rest.indexOf('|');
		String hdrPart = (nextPipe >= 0) ? rest.substring(0, nextPipe).trim() : rest.trim();
		if (!hdrPart.isEmpty()) {
			parseHeaderQueryString(hdrPart, outHeaders);
		}
		return new String[]{url};
	}

	@Nullable
	private static String buildClearKeyJwkJson(@NonNull String keySpec) {
		String t = keySpec.trim();
		if (t.startsWith("{") && t.contains("\"keys\"")) {
			return t;
		}
		// Support "hexKid:hexKey" or comma-separated "kid1:key1,kid2:key2"
		StringBuilder sb = new StringBuilder(128);
		sb.append("{\"keys\":[");
		int count = 0;
		for (String pair : t.split(",")) {
			int colon = pair.indexOf(':');
			if (colon <= 0) continue;
			String kidStr = pair.substring(0, colon).trim().replace("-", "");
			String keyStr = pair.substring(colon + 1).trim().replace("-", "");
			byte[] kidBytes = hexToBytes(kidStr);
			byte[] keyBytes = hexToBytes(keyStr);
			if (kidBytes == null || keyBytes == null || kidBytes.length == 0 || keyBytes.length == 0) continue;
			String kidB64 = Base64.encodeToString(kidBytes, Base64.URL_SAFE | Base64.NO_PADDING | Base64.NO_WRAP);
			String keyB64 = Base64.encodeToString(keyBytes, Base64.URL_SAFE | Base64.NO_PADDING | Base64.NO_WRAP);
			if (count > 0) sb.append(',');
			sb.append("{\"kty\":\"oct\",\"k\":\"").append(keyB64)
					.append("\",\"kid\":\"").append(kidB64).append("\"}");
			count++;
		}
		sb.append("],\"type\":\"temporary\"}");
		return (count > 0) ? sb.toString() : null;
	}

	@Nullable
	private static byte[] hexToBytes(@NonNull String hex) {
		int len = hex.length();
		if (len == 0 || (len & 1) != 0) return null;
		byte[] out = new byte[len / 2];
		for (int i = 0; i < len; i += 2) {
			int hi = Character.digit(hex.charAt(i), 16);
			int lo = Character.digit(hex.charAt(i + 1), 16);
			if (hi < 0 || lo < 0) return null;
			out[i / 2] = (byte) ((hi << 4) + lo);
		}
		return out;
	}

	@Nullable
	private static String firstNonEmpty(@NonNull Map<String, String> map, @NonNull String... keys) {
		for (String k : keys) {
			String v = map.get(k);
			if (v != null && !v.trim().isEmpty()) return v.trim();
		}
		return null;
	}

	@NonNull
	public static ParsedRequest parse(@NonNull String rawUrl) {
		String trimmed = rawUrl.trim();
		Map<String, String> headers = new LinkedHashMap<>();
		Map<String, String> drmProps = new LinkedHashMap<>();
		String clean = trimmed;

		int pipe = trimmed.indexOf('|');
		if (pipe > 0) {
			clean = trimmed.substring(0, pipe).trim();
			String headerPart = trimmed.substring(pipe + 1).trim();
			parsePipeParams(headerPart, headers, drmProps);
		}

		Map<String, String> registered = EXPLICIT_URL_HEADERS.get(clean);
		if (registered != null && !registered.isEmpty()) {
			for (Map.Entry<String, String> e : registered.entrySet()) {
				if (!headers.containsKey(e.getKey())) {
					headers.put(e.getKey(), e.getValue());
				}
			}
		}

		DrmConfig drm = !drmProps.isEmpty()
				? buildDrmConfigFromProps(drmProps, headers)
				: EXPLICIT_URL_DRM.get(clean);

		return new ParsedRequest(Uri.parse(clean), clean, headers, drm);
	}

	private static void parsePipeParams(@Nullable String headerStr,
										@NonNull Map<String, String> headersOut,
										@NonNull Map<String, String> drmOut) {
		if (headerStr == null || headerStr.isEmpty()) return;
		String[] pairs = headerStr.split("&");
		for (String pair : pairs) {
			int eq = pair.indexOf('=');
			if (eq <= 0) continue;
			String rawKey = urlDecodeSafe(pair.substring(0, eq).trim());
			String rawVal = urlDecodeSafe(pair.substring(eq + 1).trim());
			String lowKey = rawKey.toLowerCase(Locale.ROOT);
			if (lowKey.equals("license_type") || lowKey.equals("license_key")
					|| lowKey.equals("drm_scheme") || lowKey.equals("drmscheme")
					|| lowKey.equals("drm_license_url") || lowKey.equals("drm_license_key")
					|| lowKey.equals("clearkey")
					|| lowKey.startsWith("inputstream.adaptive.license_")) {
				if (!rawVal.isEmpty()) drmOut.put(lowKey, rawVal);
				continue;
			}
			String key = canonicalHeaderName(rawKey);
			if (!key.isEmpty() && !rawVal.isEmpty()) {
				headersOut.put(key, rawVal);
			}
		}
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

	public static boolean hostPrefersVlc(@Nullable Uri uri) {
		HostPolicy policy = getHostPolicy(uri);
		return policy != null && policy.preferVlc;
	}

	public static boolean hasVerifiedHostProfile(@Nullable Uri uri) {
		HostPolicy policy = getHostPolicy(uri);
		return policy != null && policy.profileVerified;
	}

	public static boolean isRecentlyExhausted(@Nullable String cleanUrl) {
		if (cleanUrl == null || cleanUrl.isEmpty()) return false;
		Long ts = RECENT_EXHAUSTED_PROBES.get(cleanUrl);
		if (ts == null) return false;
		if ((SystemClock.elapsedRealtime() - ts) > RECENT_EXHAUSTED_TTL_MS) {
			RECENT_EXHAUSTED_PROBES.remove(cleanUrl);
			return false;
		}
		return true;
	}

	private static void markRecentlyExhausted(@NonNull String cleanUrl) {
		if (RECENT_EXHAUSTED_PROBES.size() >= 128) RECENT_EXHAUSTED_PROBES.clear();
		RECENT_EXHAUSTED_PROBES.put(cleanUrl, SystemClock.elapsedRealtime());
	}

	public static void clearRecentlyExhausted(@Nullable String cleanUrl) {
		if (cleanUrl != null && !cleanUrl.isEmpty()) {
			RECENT_EXHAUSTED_PROBES.remove(cleanUrl);
		}
	}

	/**
	 * Clears the stale profileVerified lock on a host if its previously cached User-Agent
	 * starts receiving 401/403/406/451, allowing all 8 profiles to re-negotiate cleanly.
	 */
	public static void invalidateVerifiedHostProfile(@Nullable Uri uri) {
		String key = hostKey(uri);
		if (key == null) return;
		HostPolicy old = getHostPolicy(uri);
		if (old == null || !old.profileVerified) return;
		putHostPolicy(key, new HostPolicy(
				old.profileIndex, false, old.preferHttp11, old.needsTolerantHls,
				old.preferVlc, null, old.preferredParamKey, old.preferredParamValue,
				SystemClock.elapsedRealtime()));
	}

	public static void markHostUnreachableBriefly(@Nullable Uri uri) {
		String key = hostKey(uri);
		if (key == null) return;
		if (RECENT_UNREACHABLE_HOSTS.size() >= 128) RECENT_UNREACHABLE_HOSTS.clear();
		RECENT_UNREACHABLE_HOSTS.put(key, SystemClock.elapsedRealtime());
	}

	public static boolean isHostRecentlyUnreachable(@Nullable Uri uri) {
		String key = hostKey(uri);
		if (key == null) return false;
		Long ts = RECENT_UNREACHABLE_HOSTS.get(key);
		if (ts == null) return false;
		if ((SystemClock.elapsedRealtime() - ts) > UNREACHABLE_HOST_COOLDOWN_MS) {
			RECENT_UNREACHABLE_HOSTS.remove(key);
			return false;
		}
		return true;
	}

	public static boolean hasMultiNodeHint(@NonNull String cleanUrl) {
		return findMultiNodeQueryParam(cleanUrl) != null || isKnownMultiIspRelay(Uri.parse(cleanUrl));
	}

	private static void ensurePersistedLoaded() {
		if (persistedLoaded) return;
		synchronized (HOST_CACHE) {
			if (persistedLoaded) return;
			persistedLoaded = true;
			try {
				Context app = PermataApplication.get();
				if (app == null) return;
				SharedPreferences sp = app.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
				long nowWall = System.currentTimeMillis();
				long nowMono = SystemClock.elapsedRealtime();
				Map<String, ?> all = sp.getAll();
				for (Map.Entry<String, ?> e : all.entrySet()) {
					if (!(e.getValue() instanceof String val)) continue;
					String[] parts = val.split("\\|", -1);
					if (parts.length < 8) continue;
					long savedAt = Long.parseLong(parts[7]);
					if ((nowWall - savedAt) > PERSISTED_POLICY_TTL_MS || savedAt > nowWall + 60_000L) {
						continue;
					}
					int profIdx = Integer.parseInt(parts[0]);
					boolean verified = "1".equals(parts[1]);
					boolean http11 = "1".equals(parts[2]);
					boolean tolHls = "1".equals(parts[3]);
					boolean prefVlc = "1".equals(parts[4]);
					String pKey = parts[5].isEmpty() ? null : parts[5];
					String pVal = (pKey != null) ? parts[6] : null;
					HOST_CACHE.putIfAbsent(e.getKey(), new HostPolicy(
							profIdx, verified, http11, tolHls, prefVlc, null, pKey, pVal, nowMono));
				}
			} catch (Throwable ignored) {
			}
		}
	}

	private static void persistHostPolicy(@NonNull String key, @NonNull HostPolicy p) {
		try {
			Context app = PermataApplication.get();
			if (app == null) return;
			SharedPreferences sp = app.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
			String encoded = p.profileIndex
					+ "|" + (p.profileVerified ? "1" : "0")
					+ "|" + (p.preferHttp11 ? "1" : "0")
					+ "|" + (p.needsTolerantHls ? "1" : "0")
					+ "|" + (p.preferVlc ? "1" : "0")
					+ "|" + (p.preferredParamKey != null ? p.preferredParamKey : "")
					+ "|" + (p.preferredParamValue != null ? p.preferredParamValue : "")
					+ "|" + System.currentTimeMillis();
			sp.edit().putString(key, encoded).apply();
		} catch (Throwable ignored) {
		}
	}

	@Nullable
	public static HostPolicy getHostPolicy(@Nullable Uri uri) {
		ensurePersistedLoaded();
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

	@Nullable
	public static MirrorResolution getLearnedMirror(@Nullable String cleanUrl) {
		if (cleanUrl == null || cleanUrl.isEmpty()) return null;
		MirrorResolution mr = MIRROR_CACHE.get(cleanUrl);
		if (mr == null) {
			String sig = extractHostPathChannelSig(Uri.parse(cleanUrl));
			if (sig != null) mr = MIRROR_CACHE.get("sig:" + sig);
		}
		if (mr == null) return null;
		if ((SystemClock.elapsedRealtime() - mr.updatedAtMs) > MIRROR_CACHE_TTL_MS) {
			invalidateLearnedMirror(cleanUrl);
			return null;
		}
		return mr;
	}

	public static void invalidateLearnedMirror(@Nullable String cleanUrl) {
		if (cleanUrl == null || cleanUrl.isEmpty()) return;
		MIRROR_CACHE.remove(cleanUrl);
		String sig = extractHostPathChannelSig(Uri.parse(cleanUrl));
		if (sig != null) MIRROR_CACHE.remove("sig:" + sig);
	}

	private static void cacheLearnedMirror(@NonNull String origCleanUrl, @NonNull MirrorResolution res) {
		if (MIRROR_CACHE.size() >= MAX_MIRROR_CACHE_ENTRIES) {
			MIRROR_CACHE.clear();
		}
		MIRROR_CACHE.put(origCleanUrl, res);
		String sig = extractHostPathChannelSig(Uri.parse(origCleanUrl));
		if (sig != null) {
			MIRROR_CACHE.put("sig:" + sig, res);
		}
	}

	public static void markHostPrefersHttp11(@Nullable Uri uri) {
		String key = hostKey(uri);
		if (key == null) return;
		HostPolicy old = getHostPolicy(uri);
		putHostPolicy(key, new HostPolicy(
				(old != null) ? old.profileIndex : PROFILE_BROWSER_CHROME,
				(old != null) && old.profileVerified,
				true,
				(old != null) && old.needsTolerantHls,
				(old != null) && old.preferVlc,
				(old != null) ? old.cookie : null,
				(old != null) ? old.preferredParamKey : null,
				(old != null) ? old.preferredParamValue : null,
				SystemClock.elapsedRealtime()));
	}

	public static void markHostNeedsTolerantHls(@Nullable Uri uri) {
		String key = hostKey(uri);
		if (key == null) return;
		HostPolicy old = getHostPolicy(uri);
		putHostPolicy(key, new HostPolicy(
				(old != null) ? old.profileIndex : PROFILE_BROWSER_CHROME,
				(old != null) && old.profileVerified,
				(old != null) && old.preferHttp11,
				true,
				(old != null) && old.preferVlc,
				(old != null) ? old.cookie : null,
				(old != null) ? old.preferredParamKey : null,
				(old != null) ? old.preferredParamValue : null,
				SystemClock.elapsedRealtime()));
	}

	public static void markHostPrefersVlc(@Nullable Uri uri) {
		String key = hostKey(uri);
		if (key == null) return;
		HostPolicy old = getHostPolicy(uri);
		putHostPolicy(key, new HostPolicy(
				(old != null) ? old.profileIndex : PROFILE_BROWSER_CHROME,
				(old != null) && old.profileVerified,
				(old != null) && old.preferHttp11,
				(old != null) && old.needsTolerantHls,
				true,
				(old != null) ? old.cookie : null,
				(old != null) ? old.preferredParamKey : null,
				(old != null) ? old.preferredParamValue : null,
				SystemClock.elapsedRealtime()));
		Log.i("[IPTV_PROBE] Cached preferVlc=true for host: ", key);
	}

	public static void cacheWinningProfile(@Nullable Uri uri, int profileIndex,
										   boolean preferHttp11, @Nullable String cookie) {
		cacheWinningProfileAndParam(uri, profileIndex, preferHttp11, cookie, null, null);
	}

	private static void cacheWinningProfileAndParam(@Nullable Uri uri, int profileIndex,
													boolean preferHttp11, @Nullable String cookie,
													@Nullable String paramKey, @Nullable String paramVal) {
		String key = hostKey(uri);
		if (key == null) return;
		HostPolicy old = getHostPolicy(uri);
		String mergedCookie = (cookie != null && !cookie.isEmpty())
				? cookie : ((old != null) ? old.cookie : null);
		String mergedParamKey = (paramKey != null)
				? paramKey : ((old != null) ? old.preferredParamKey : null);
		String mergedParamVal = (paramKey != null)
				? paramVal : ((old != null) ? old.preferredParamValue : null);
		putHostPolicy(key, new HostPolicy(
				profileIndex,
				true,
				preferHttp11,
				(old != null) && old.needsTolerantHls,
				(old != null) && old.preferVlc,
				mergedCookie,
				mergedParamKey,
				mergedParamVal,
				SystemClock.elapsedRealtime()));
	}

	private static void ensureEdgePoolLoaded() {
		if (edgePoolLoaded) return;
		synchronized (RELAY_EDGE_POOL) {
			if (edgePoolLoaded) return;
			edgePoolLoaded = true;
			try {
				Context app = PermataApplication.get();
				if (app == null) return;
				SharedPreferences sp = app.getSharedPreferences(EDGE_POOL_PREFS_NAME, Context.MODE_PRIVATE);
				for (Map.Entry<String, ?> e : sp.getAll().entrySet()) {
					if (!(e.getValue() instanceof String raw) || raw.isEmpty()) continue;
					List<String> list = new ArrayList<>();
					for (String origin : raw.split("\\|")) {
						String t = origin.trim();
						if (!t.isEmpty() && !list.contains(t)) list.add(t);
					}
					if (!list.isEmpty()) RELAY_EDGE_POOL.putIfAbsent(e.getKey(), list);
				}
			} catch (Throwable ignored) {
			}
		}
	}

	private static void recordHealthyRelayEdge(@Nullable Uri relayUri, @Nullable Uri edgeUri) {
		String relayKey = hostKey(relayUri);
		String edgeOrigin = (edgeUri != null) ? extractOrigin(edgeUri.toString()) : null;
		if (relayKey == null || edgeOrigin == null) return;
		String edgeKey = hostKey(edgeUri);
		if (relayKey.equals(edgeKey)) return;
		ensureEdgePoolLoaded();
		synchronized (RELAY_EDGE_POOL) {
			List<String> cur = RELAY_EDGE_POOL.get(relayKey);
			List<String> next = new ArrayList<>();
			next.add(edgeOrigin);
			if (cur != null) {
				for (String o : cur) {
					if (!o.equals(edgeOrigin) && next.size() < MAX_EDGE_POOL_PER_HOST) next.add(o);
				}
			}
			RELAY_EDGE_POOL.put(relayKey, next);
			try {
				Context app = PermataApplication.get();
				if (app != null) {
					StringBuilder sb = new StringBuilder();
					for (String o : next) {
						if (sb.length() > 0) sb.append('|');
						sb.append(o);
					}
					app.getSharedPreferences(EDGE_POOL_PREFS_NAME, Context.MODE_PRIVATE)
							.edit().putString(relayKey, sb.toString()).apply();
				}
			} catch (Throwable ignored) {
			}
		}
	}

	private static void demoteFailedRelayEdge(@Nullable Uri relayUri, @Nullable Uri failedEdgeUri) {
		String relayKey = hostKey(relayUri);
		String edgeOrigin = (failedEdgeUri != null) ? extractOrigin(failedEdgeUri.toString()) : null;
		if (relayKey == null || edgeOrigin == null) return;
		ensureEdgePoolLoaded();
		synchronized (RELAY_EDGE_POOL) {
			List<String> cur = RELAY_EDGE_POOL.get(relayKey);
			if (cur == null || !cur.contains(edgeOrigin)) return;
			List<String> next = new ArrayList<>(cur);
			next.remove(edgeOrigin);
			next.add(edgeOrigin);
			RELAY_EDGE_POOL.put(relayKey, next);
		}
	}

	@NonNull
	private static List<String> getHealthyRelayEdges(@Nullable Uri relayUri) {
		ensureEdgePoolLoaded();
		String relayKey = hostKey(relayUri);
		if (relayKey == null) return Collections.emptyList();
		List<String> out = new ArrayList<>();
		synchronized (RELAY_EDGE_POOL) {
			List<String> cur = RELAY_EDGE_POOL.get(relayKey);
			if (cur != null) out.addAll(cur);
		}
		// Cold-install bootstrap fallback edges for known jp-primehome / zhongying round-robin relays
		// (dynamically learned edges always take priority at index 0; failed edges auto-demote).
		if (relayUri != null && isKnownMultiIspRelay(relayUri)) {
			String[] seeds = new String[]{
					"http://203.156.125.132:5002",
					"http://67.215.237.218:5002"
			};
			for (String seed : seeds) {
				if (!out.contains(seed) && out.size() < MAX_EDGE_POOL_PER_HOST) {
					out.add(seed);
				}
			}
		}
		return out;
	}

	private static void putHostPolicy(@NonNull String key, @NonNull HostPolicy policy) {
		if (HOST_CACHE.size() >= MAX_HOST_CACHE_ENTRIES) {
			HOST_CACHE.clear();
		}
		HOST_CACHE.put(key, policy);
		persistHostPolicy(key, policy);
	}

	/**
	 * Non-blocking snapshot of sibling mirror stream URLs from {@code sourceItem.getParent()}
	 * (TV group, Favorites, or Playlist). Strictly matches only channels with the same normalized
	 * base name (ignoring ISP/mirror/quality tags) or the same {@code host+path+channelId}.
	 */
	@NonNull
	public static List<String> collectSiblingMirrors(@Nullable PlayableItem sourceItem) {
		if (sourceItem == null || !sourceItem.isStream()) return Collections.emptyList();
		try {
			BrowsableItem parent = sourceItem.getParent();
			if (parent == null) return Collections.emptyList();
			List<Item> siblings = parent.getChildren().peek();
			if (siblings == null || siblings.size() <= 1) return Collections.emptyList();

			String srcClean = parse(sourceItem.getLocation()).cleanUrl;
			Uri srcUri = Uri.parse(srcClean);
			String srcBaseName = normalizeChannelName(sourceItem.getName());
			String srcChannelSig = extractHostPathChannelSig(srcUri);
			boolean srcVideo = sourceItem.isVideo();

			Set<String> out = new LinkedHashSet<>();
			for (Item it : siblings) {
				if (!(it instanceof PlayableItem pi) || pi == sourceItem) continue;
				if (!pi.isStream() || pi.isVideo() != srcVideo) continue;
				Uri u = pi.getLocation();
				if (u == null) continue;
				String candClean = parse(u).cleanUrl;
				GlobalMirrorResolver.indexLocalChannel(pi.getName(), candClean);
				if (candClean.equals(srcClean) || !isHttpScheme(Uri.parse(candClean))) continue;

				boolean matched = false;
				if (srcChannelSig != null) {
					String otherSig = extractHostPathChannelSig(Uri.parse(candClean));
					if (srcChannelSig.equals(otherSig)) matched = true;
				}
				if (!matched && srcBaseName.length() >= 3) {
					String otherName = normalizeChannelName(pi.getName());
					if (srcBaseName.equals(otherName)) matched = true;
				}
				if (matched) {
					out.add(candClean);
					if (out.size() >= 8) break;
				}
			}
			return out.isEmpty() ? Collections.emptyList() : new ArrayList<>(out);
		} catch (Throwable ignored) {
			return Collections.emptyList();
		}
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
			case PROFILE_VLC_CLEAN:
				h.put("User-Agent", UA_VLC);
				h.put("Accept", "*/*");
				break;
			case PROFILE_LAVF_CLEAN:
				h.put("User-Agent", UA_LAVF);
				h.put("Accept", "*/*");
				break;
			case PROFILE_VLC_REFERER:
				h.put("User-Agent", UA_VLC);
				h.put("Accept", "*/*");
				if (origin != null) h.put("Referer", origin + "/");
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
			case PROFILE_BROWSER_REFERER:
				h.put("User-Agent", FALLBACK_BROWSER_UA);
				h.put("Accept", "*/*");
				h.put("Accept-Language", "en-US,en;q=0.9");
				if (origin != null) {
					h.put("Referer", origin + "/");
					h.put("Origin", origin);
				}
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
					if (profileIndex == PROFILE_BROWSER_CHROME || !"User-Agent".equalsIgnoreCase(k)) {
						h.put(k, v);
					}
				}
			}
		}

		return h;
	}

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
	 * Runs off-main-thread adaptive HTTP/1.1 negotiation across 8 IPTV profiles with
	 * deep HLS child-playlist & segment verification on the original URL.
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
				PROFILE_VLC_CLEAN,
				PROFILE_LAVF_CLEAN,
				PROFILE_VLC_REFERER,
				PROFILE_EXOMEDIA_STB,
				PROFILE_IPTV_SMARTERS,
				PROFILE_DALVIK_ANDROID,
				PROFILE_BROWSER_REFERER,
				PROFILE_BROWSER_CHROME
		};

		int downstreamRejectCount = 0;
		for (int prof : order) {
			if (prof == failedProfileIndex) continue;
			Map<String, String> headers = buildHeadersForProfile(
					prof, req.cleanUrl, itemUserAgent, req.explicitHeaders, null);
			ProbeOutcome out = probeSingleProfileDeep(
					req.cleanUrl, headers, PROBE_CONNECT_TIMEOUT_MS, PROBE_READ_TIMEOUT_MS);

			if (!firstStatus) summary.append(", ");
			firstStatus = false;
			summary.append("P").append(prof).append(':').append(out.statusLabel);

			if (out.accepted) {
				if (out.capturedCookie != null && !out.capturedCookie.isEmpty()) {
					headers = new LinkedHashMap<>(headers);
					headers.put("Cookie", out.capturedCookie);
				}
				Uri finalUri = Uri.parse(out.finalUrl);
				Uri playUri = (out.pinnedChildUrl != null)
						? Uri.parse(out.pinnedChildUrl)
						: (looksLikeTokenizedRedirect(req.cleanUrl, out.finalUrl) ? req.cleanUri : finalUri);
				clearRecentlyExhausted(req.cleanUrl);
				cacheWinningProfile(req.cleanUri, prof, true, out.capturedCookie);
				cacheWinningProfile(finalUri, prof, true, out.capturedCookie);
				summary.append("] -> WIN=P").append(prof)
						.append(", ua=").append(headers.get("User-Agent"))
						.append(", mime=").append(out.detectedMime != null ? out.detectedMime : "auto");
				Log.i("[IPTV_PROBE] Negotiated ", req.cleanUrl, " | ", summary.toString());
				return new NegotiationResult(true, prof, playUri, out.detectedMime,
						headers, true, out.preferVlc, summary.toString());
			}

			// Anti-flood early abort: if the master playlist returned 200 but the downstream
			// child/segment rejected 2 distinct profiles, the node itself is blocked/broken
			// (not the User-Agent). Stop immediately so we don't trip IP rate limits.
			if (out.statusLabel.contains("->child:403") || out.statusLabel.contains("->child:404")
					|| out.statusLabel.contains("->seg:500") || out.statusLabel.contains("->seg:404")) {
				if (++downstreamRejectCount >= 2) {
					summary.append(", early-abort(node-reject)");
					break;
				}
			}
		}

		summary.append(']');
		Log.w("[IPTV_PROBE] All profiles rejected ", req.cleanUrl, " | ", summary.toString());
		return new NegotiationResult(false, failedProfileIndex, req.cleanUri, null,
				Collections.emptyMap(), true, false, summary.toString());
	}

	/**
	 * Smart Multi-ISP & Multi-Mirror parallel fallback negotiator.
	 * Probes sibling mirrors + learned host ISP + rotated multi-node query variants
	 * concurrently with deep HLS segment verification and early exit.
	 */
	/**
	 * Unified 4-tier mirror negotiation combining local siblings, cross-playlist catalog,
	 * multi-CDN alternates, global iptv-org directory, edge pool, and multi-ISP rotation.
	 */
	@NonNull
	public static NegotiationResult negotiateMirrorsWithGlobal(
			@NonNull ParsedRequest req,
			@Nullable String channelName,
			@Nullable String itemUserAgent,
			@Nullable List<String> siblingMirrorUrls) {
		List<String> combined = new ArrayList<>();
		if (siblingMirrorUrls != null && !siblingMirrorUrls.isEmpty()) {
			combined.addAll(siblingMirrorUrls);
		}
		List<String> discovered = GlobalMirrorResolver.discoverExternalMirrors(
				req.cleanUrl, channelName, true);
		if (!discovered.isEmpty()) {
			Log.i("[PHOENIX_DIR] Discovered ", discovered.size(),
					" global/CDN mirror candidates for ", channelName, ": ", discovered);
			combined.addAll(discovered);
		}
		return negotiateMirrors(req, itemUserAgent, combined);
	}

	@NonNull
	public static NegotiationResult negotiateMirrors(
			@NonNull ParsedRequest req,
			@Nullable String itemUserAgent,
			@Nullable List<String> siblingMirrorUrls) {
		List<MirrorCandidate> candidates = buildMirrorCandidates(req, siblingMirrorUrls);
		if (candidates.isEmpty()) {
			markRecentlyExhausted(req.cleanUrl);
			return new NegotiationResult(false, PROFILE_BROWSER_CHROME, req.cleanUri, null,
					Collections.emptyMap(), true, false, "no-mirror-candidates");
		}

		final long startMs = SystemClock.elapsedRealtime();
		final long deadlineMs = startMs + MIRROR_PROBE_BUDGET_MS;
		final HostPolicy hostPolicy = getHostPolicy(req.cleanUri);
		final int primaryProfile = (hostPolicy != null && hostPolicy.profileVerified)
				? hostPolicy.profileIndex : PROFILE_VLC_CLEAN;

		final List<String> failureLog = Collections.synchronizedList(new ArrayList<>());
		final boolean isRoundRobinRelay = isKnownMultiIspRelay(req.cleanUri);

		// Phase 1 (Zero-Flood Priority):
		// 1a. First test any direct persisted healthy edge-pool OR Link-Checker verified LIVE mirrors!
		int startIdx = 0;
		while (startIdx < candidates.size()
				&& (candidates.get(startIdx).sourceTag.startsWith("edge-pool:")
						|| "health-live".equals(candidates.get(startIdx).sourceTag))
				&& SystemClock.elapsedRealtime() < deadlineMs) {
			MirrorCandidate edgeCand = candidates.get(startIdx);
			startIdx++;
			int[] edgeProfiles = (primaryProfile == PROFILE_BROWSER_CHROME)
					? new int[]{PROFILE_BROWSER_CHROME, PROFILE_VLC_CLEAN}
					: new int[]{primaryProfile, PROFILE_BROWSER_CHROME};
			NegotiationResult edgeWin = probeMirrorCandidate(
					req, edgeCand, itemUserAgent, edgeProfiles,
					startMs, startIdx, candidates.size(), failureLog);
			if (edgeWin != null) return edgeWin;
			demoteFailedRelayEdge(req.cleanUri, Uri.parse(edgeCand.url));
		}

		// 1b. Next test the top priority round-robin relay node (redraw:orig, learned:isp=X, or isp=10)
		// with up to 3 spaced draws to bypass single bad round-robin edge IPs!
		if (startIdx < candidates.size()) {
			MirrorCandidate firstCand = candidates.get(startIdx);
			boolean prioritizeFirst = firstCand.sourceTag.startsWith("redraw:")
					|| firstCand.sourceTag.startsWith("learned:")
					|| (isRoundRobinRelay && "isp=10".equals(firstCand.sourceTag));
			if (prioritizeFirst) {
				startIdx++;
				int maxAttempts = isRoundRobinRelay ? 3 : 2;
				for (int attempt = 0; attempt < maxAttempts && SystemClock.elapsedRealtime() < deadlineMs; attempt++) {
					NegotiationResult fastWin = probeMirrorCandidate(
							req, firstCand, itemUserAgent, new int[]{primaryProfile},
							startMs, startIdx, candidates.size(), failureLog);
					if (fastWin != null) return fastWin;
					if (attempt + 1 < maxAttempts) {
						try { Thread.sleep(160L); } catch (InterruptedException ie) {
							Thread.currentThread().interrupt();
							break;
						}
					}
				}
			}
		}

		int remainingCount = candidates.size() - startIdx;
		if (remainingCount <= 0) {
			markRecentlyExhausted(req.cleanUrl);
			return new NegotiationResult(false, primaryProfile, req.cleanUri, null,
					Collections.emptyMap(), true, false, "learned-mirror-failed");
		}

		// Phase 2 (Polite Throttled Search): probe remaining mirrors at concurrency=2 using
		// 1 profile for same-host node rotations (or 2 profiles for cross-host siblings).
		final String reqHost = hostKey(req.cleanUri);
		final AtomicReference<NegotiationResult> winner = new AtomicReference<>(null);
		final AtomicInteger checkedCount = new AtomicInteger(startIdx);
		final CountDownLatch latch = new CountDownLatch(remainingCount);

		for (int idx = startIdx; idx < candidates.size(); idx++) {
			final MirrorCandidate cand = candidates.get(idx);
			final int orderInBatch = idx - startIdx;
			MIRROR_PROBE_EXECUTOR.execute(() -> {
				try {
					if (winner.get() != null || SystemClock.elapsedRealtime() >= deadlineMs) return;
					if (orderInBatch >= 2) {
						try { Thread.sleep(MIRROR_STAGGER_MS); } catch (InterruptedException ie) {
							Thread.currentThread().interrupt();
							return;
						}
					}
					if (winner.get() != null || SystemClock.elapsedRealtime() >= deadlineMs) return;
					int num = checkedCount.incrementAndGet();

					String candHost = hostKey(Uri.parse(cand.url));
					boolean sameHost = (reqHost != null) && reqHost.equals(candHost);
					int[] profiles = sameHost
							? new int[]{primaryProfile}
							: new int[]{PROFILE_BROWSER_CHROME, PROFILE_VLC_CLEAN};

					NegotiationResult res = probeMirrorCandidate(
							req, cand, itemUserAgent, profiles, startMs, num, candidates.size(), failureLog);
					if (res != null) {
						winner.compareAndSet(null, res);
					}
				} catch (Throwable ignored) {
				} finally {
					latch.countDown();
				}
			});
		}

		long waitSliceMs = 60L;
		while (winner.get() == null) {
			long rem = deadlineMs - SystemClock.elapsedRealtime();
			if (rem <= 0) break;
			try {
				if (latch.await(Math.min(waitSliceMs, rem), TimeUnit.MILLISECONDS)) {
					break;
				}
			} catch (InterruptedException ie) {
				Thread.currentThread().interrupt();
				break;
			}
		}

		NegotiationResult win = winner.get();
		if (win != null) return win;

		markRecentlyExhausted(req.cleanUrl);
		long elapsed = SystemClock.elapsedRealtime() - startMs;
		Log.w("[IPTV_MIRROR] No working mirror for ", req.cleanUrl,
				" | checked=", checkedCount.get(), "/", candidates.size(),
				", elapsed=", elapsed, "ms, results=", failureLog);
		return new NegotiationResult(false, primaryProfile, req.cleanUri, null,
				Collections.emptyMap(), true, false,
				"mirrors-exhausted(" + checkedCount.get() + "/" + candidates.size() + ")");
	}

	@Nullable
	private static NegotiationResult probeMirrorCandidate(
			@NonNull ParsedRequest origReq,
			@NonNull MirrorCandidate cand,
			@Nullable String itemUserAgent,
			@NonNull int[] profiles,
			long startMs,
			int checkedNum,
			int totalCandidates,
			@NonNull List<String> failureLog) {
		ParsedRequest candReq = parse(cand.url);
		for (int prof : profiles) {
			Map<String, String> headers = buildHeadersForProfile(
					prof, candReq.cleanUrl, itemUserAgent, candReq.explicitHeaders, null);
			ProbeOutcome out = probeSingleProfileDeep(
					candReq.cleanUrl, headers, MIRROR_PROBE_CONNECT_MS, MIRROR_PROBE_READ_MS);
			if (out.accepted) {
				if (out.capturedCookie != null && !out.capturedCookie.isEmpty()) {
					headers = new LinkedHashMap<>(headers);
					headers.put("Cookie", out.capturedCookie);
				}
				Uri finalUri = Uri.parse(out.finalUrl);
				// Pin verified cross-host single-variant edge URL directly so ExoPlayer does not
				// re-hit a round-robin load balancer and draw a broken 403 edge IP!
				Uri playUri = (out.pinnedChildUrl != null)
						? Uri.parse(out.pinnedChildUrl)
						: (looksLikeTokenizedRedirect(candReq.cleanUrl, out.finalUrl) ? candReq.cleanUri : finalUri);
				NegotiationResult res = new NegotiationResult(
						true, prof, playUri, out.detectedMime,
						headers, true, out.preferVlc,
						"mirror=" + cand.sourceTag + ",P" + prof + ":" + out.statusLabel
								+ (out.pinnedChildUrl != null ? "(pinned-edge)" : ""));
				clearRecentlyExhausted(origReq.cleanUrl);
				cacheWinningProfileAndParam(origReq.cleanUri, prof, true, out.capturedCookie,
						cand.mutatedParamKey, cand.mutatedParamValue);
				cacheWinningProfile(playUri, prof, true, out.capturedCookie);
				if (out.pinnedChildUrl != null) {
					recordHealthyRelayEdge(origReq.cleanUri, playUri);
				} else if (cand.sourceTag.startsWith("edge-pool:")) {
					recordHealthyRelayEdge(origReq.cleanUri, playUri);
				}
				cacheLearnedMirror(origReq.cleanUrl, new MirrorResolution(
						playUri, playUri.toString(), prof, out.detectedMime,
						headers, out.preferVlc, SystemClock.elapsedRealtime()));
				long elapsed = SystemClock.elapsedRealtime() - startMs;
				Log.i("[IPTV_MIRROR] Fallback WIN for ", origReq.cleanUrl,
						" -> ", playUri, " | ", res.summary,
						", checked=", checkedNum, "/", totalCandidates,
						", elapsed=", elapsed, "ms");
				return res;
			} else {
				if (failureLog.size() < 16) {
					failureLog.add(cand.sourceTag + ":" + out.statusLabel);
				}
			}
		}
		return null;
	}

	@NonNull
	private static List<MirrorCandidate> buildMirrorCandidates(
			@NonNull ParsedRequest req,
			@Nullable List<String> siblingMirrorUrls) {
		List<MirrorCandidate> out = new ArrayList<>();
		Set<String> seen = new LinkedHashSet<>();
		boolean isRelayHost = isKnownMultiIspRelay(req.cleanUri);

		// 0. For round-robin multi-ISP relays (e.g. jp-primehome / zhongying):
		//    a) Synthesize direct URLs against our persisted healthy edge-IP pool FIRST
		//       (instant bypass of 403 edge roulette for ANY channel on that relay!).
		//    b) Allow round-robin re-draws of req.cleanUrl itself (so isp=10 isn't skipped
		//       just because draw #1 landed on a single bad edge IP!).
		if (isRelayHost) {
			String cid = req.cleanUri.getQueryParameter("cid");
			if (cid != null && !cid.isEmpty()) {
				List<String> edges = getHealthyRelayEdges(req.cleanUri);
				int edgeIdx = 0;
				for (String edgeOrigin : edges) {
					String synth = edgeOrigin + "/" + cid
							+ ".m3u8?token=guoziyun&gid=" + cid + "&channel=zhongying&uin=0&ts=0&sign=";
					if (seen.add(synth)) {
						out.add(new MirrorCandidate(synth, "edge-pool:" + (edgeIdx++), null, null));
					}
				}
			}
			seen.add(req.cleanUrl);
			out.add(new MirrorCandidate(req.cleanUrl, "redraw:orig", null, null));
		} else {
			seen.add(req.cleanUrl);
		}

		// 1. Prioritize learned winning multi-ISP parameter for this host
		HostPolicy policy = getHostPolicy(req.cleanUri);
		if (policy != null && policy.preferredParamKey != null) {
			String learnedUrl = (policy.preferredParamValue == null || policy.preferredParamValue.isEmpty())
					? removeQueryParam(req.cleanUrl, policy.preferredParamKey)
					: replaceOrAddQueryParam(req.cleanUrl, policy.preferredParamKey, policy.preferredParamValue);
			if (seen.add(learnedUrl)) {
				out.add(new MirrorCandidate(learnedUrl,
						"learned:" + policy.preferredParamKey + "=" + policy.preferredParamValue,
						policy.preferredParamKey, policy.preferredParamValue));
			}
		}

		// 2. Phoenix v7 Link-Checker-Guided Mirror Intelligence:
		//    Consult StreamHealthChecker's O(1) RAM cache to rank verified LIVE mirrors first,
		//    then cross-host unknown mirrors, then same-host siblings, and demote DEAD_CONFIRMED!
		if (siblingMirrorUrls != null && !siblingMirrorUrls.isEmpty()) {
			String origHost = hostKey(req.cleanUri);
			StreamHealthChecker checker = StreamHealthChecker.getInstance();
			List<String> rankedSibs = new ArrayList<>(siblingMirrorUrls.size());
			for (String sib : siblingMirrorUrls) {
				if (sib != null && !sib.isEmpty()) rankedSibs.add(parse(sib).cleanUrl);
			}
			rankedSibs.sort((a, b) -> Integer.compare(
					computeMirrorPriorityScore(a, origHost, checker),
					computeMirrorPriorityScore(b, origHost, checker)));
			for (String cleanSib : rankedSibs) {
				if (!seen.add(cleanSib)) continue;
				String sibHost = hostKey(Uri.parse(cleanSib));
				boolean crossHost = (origHost == null || !origHost.equals(sibHost));
				StreamHealthChecker.ProbeResult pr = checker.getCached(cleanSib);
				boolean verifiedLive = (pr != null && checker.isCacheFresh(pr)
						&& (pr.status == StreamHealthChecker.Status.LIVE || pr.status == StreamHealthChecker.Status.CONGESTED));
				String tag = verifiedLive ? "health-live" : (crossHost ? "cross-host" : "sibling");
				String[] kv = findMultiNodeQueryParam(cleanSib);
				out.add(new MirrorCandidate(cleanSib, tag,
						(kv != null) ? kv[0] : null,
						(kv != null) ? kv[1] : null));
				if (out.size() >= MAX_MIRROR_CANDIDATES) return out;
			}
		}

		// 3. Multi-ISP / multi-node numeric query parameter rotation
		String[] paramKv = findMultiNodeQueryParam(req.cleanUrl);
		if (paramKv != null) {
			String key = paramKv[0];
			String curVal = paramKv[1];
			boolean isRelay = isKnownMultiIspRelay(req.cleanUri) && "isp".equalsIgnoreCase(key);

			if (isRelay) {
				// On jp-primehome / zhongying relays, high ISP IDs (especially isp=10) are
				// global routes while low IDs are regional; test descending (10 -> 1) first!
				for (int n = 10; n >= 1 && out.size() < MAX_MIRROR_CANDIDATES; n--) {
					String val = String.valueOf(n);
					if (val.equals(curVal)) continue;
					String mutated = replaceOrAddQueryParam(req.cleanUrl, key, val);
					if (seen.add(mutated)) {
						out.add(new MirrorCandidate(mutated, key + "=" + val, key, val));
					}
				}
				String stripped = removeQueryParam(req.cleanUrl, key);
				if (out.size() < MAX_MIRROR_CANDIDATES && seen.add(stripped)) {
					out.add(new MirrorCandidate(stripped, "strip:" + key, key, ""));
				}
			} else {
				String stripped = removeQueryParam(req.cleanUrl, key);
				if (seen.add(stripped)) {
					out.add(new MirrorCandidate(stripped, "strip:" + key, key, ""));
				}
				int maxVal = "isp".equalsIgnoreCase(key) ? 10 : 6;
				for (int n = 1; n <= maxVal && out.size() < MAX_MIRROR_CANDIDATES; n++) {
					String val = String.valueOf(n);
					if (val.equals(curVal)) continue;
					String mutated = replaceOrAddQueryParam(req.cleanUrl, key, val);
					if (seen.add(mutated)) {
						out.add(new MirrorCandidate(mutated, key + "=" + val, key, val));
					}
				}
			}
		} else if (isKnownMultiIspRelay(req.cleanUri)) {
			// Bare jp-primehome / zhongying URL without isp= -> try isp=10 down to 1
			for (int n = 10; n >= 1 && out.size() < MAX_MIRROR_CANDIDATES; n--) {
				String val = String.valueOf(n);
				String mutated = replaceOrAddQueryParam(req.cleanUrl, "isp", val);
				if (seen.add(mutated)) {
					out.add(new MirrorCandidate(mutated, "isp=" + val, "isp", val));
				}
			}
		}

		return out;
	}

	private static int computeMirrorPriorityScore(@NonNull String cleanUrl,
												  @Nullable String origHost,
												  @NonNull StreamHealthChecker checker) {
		String candHost = hostKey(Uri.parse(cleanUrl));
		boolean crossHost = (origHost == null || !origHost.equals(candHost));
		StreamHealthChecker.ProbeResult pr = checker.getCached(cleanUrl);
		if (pr != null && checker.isCacheFresh(pr)) {
			if (pr.status == StreamHealthChecker.Status.LIVE) {
				return Math.min(900, Math.max(0, pr.latencyMs)); // Tier 0: 0..900 (lowest latency wins)
			}
			if (pr.status == StreamHealthChecker.Status.CONGESTED) {
				return 1000 + Math.min(900, Math.max(0, pr.latencyMs)); // Tier 1: playable slow
			}
			if (pr.status == StreamHealthChecker.Status.DEAD_CONFIRMED
					|| pr.status == StreamHealthChecker.Status.GEO_BLOCKED) {
				return 5000 + (crossHost ? 0 : 500); // Tier 4: demote known-dead/blocked mirrors
			}
		}
		return crossHost ? 2000 : 3000; // Tier 2: cross-host unknown, Tier 3: same-host unknown
	}

	private static boolean isKnownMultiIspRelay(@NonNull Uri uri) {
		String host = (uri.getHost() != null) ? uri.getHost().toLowerCase(Locale.ROOT) : "";
		String path = (uri.getPath() != null) ? uri.getPath().toLowerCase(Locale.ROOT) : "";
		return host.contains("jp-primehome") || path.contains("/zhongying/live/");
	}

	@Nullable
	private static String[] findMultiNodeQueryParam(@NonNull String url) {
		int q = url.indexOf('?');
		if (q < 0) return null;
		int hash = url.indexOf('#', q);
		String query = (hash > q) ? url.substring(q + 1, hash) : url.substring(q + 1);
		String[] parts = query.split("&");
		for (String part : parts) {
			int eq = part.indexOf('=');
			if (eq <= 0) continue;
			String k = part.substring(0, eq).trim();
			String v = part.substring(eq + 1).trim();
			if (v.isEmpty() || !isSmallPositiveInt(v)) continue;
			for (String known : MULTI_NODE_QUERY_KEYS) {
				if (known.equalsIgnoreCase(k)) {
					return new String[]{k, v};
				}
			}
		}
		return null;
	}

	private static boolean isSmallPositiveInt(@NonNull String s) {
		if (s.length() > 2) return false;
		for (int i = 0; i < s.length(); i++) {
			char c = s.charAt(i);
			if (c < '0' || c > '9') return false;
		}
		try {
			int n = Integer.parseInt(s);
			return n >= 0 && n <= 32;
		} catch (NumberFormatException ex) {
			return false;
		}
	}

	@NonNull
	static String replaceOrAddQueryParam(@NonNull String url, @NonNull String key, @NonNull String newVal) {
		int hash = url.indexOf('#');
		String fragment = (hash >= 0) ? url.substring(hash) : "";
		String baseAndQuery = (hash >= 0) ? url.substring(0, hash) : url;

		int q = baseAndQuery.indexOf('?');
		if (q < 0) {
			return baseAndQuery + "?" + key + "=" + newVal + fragment;
		}
		String base = baseAndQuery.substring(0, q);
		String query = baseAndQuery.substring(q + 1);
		if (query.isEmpty()) {
			return base + "?" + key + "=" + newVal + fragment;
		}

		String[] parts = query.split("&");
		StringBuilder sb = new StringBuilder(base.length() + query.length() + key.length() + newVal.length() + 4);
		sb.append(base).append('?');
		boolean replaced = false;
		boolean first = true;
		for (String part : parts) {
			if (part.isEmpty()) continue;
			int eq = part.indexOf('=');
			String k = (eq > 0) ? part.substring(0, eq) : part;
			if (k.equalsIgnoreCase(key)) {
				if (!replaced) {
					if (!first) sb.append('&');
					sb.append(k).append('=').append(newVal);
					first = false;
					replaced = true;
				}
			} else {
				if (!first) sb.append('&');
				sb.append(part);
				first = false;
			}
		}
		if (!replaced) {
			if (!first) sb.append('&');
			sb.append(key).append('=').append(newVal);
		}
		sb.append(fragment);
		return sb.toString();
	}

	@NonNull
	static String removeQueryParam(@NonNull String url, @NonNull String key) {
		int hash = url.indexOf('#');
		String fragment = (hash >= 0) ? url.substring(hash) : "";
		String baseAndQuery = (hash >= 0) ? url.substring(0, hash) : url;

		int q = baseAndQuery.indexOf('?');
		if (q < 0) return url;
		String base = baseAndQuery.substring(0, q);
		String query = baseAndQuery.substring(q + 1);
		if (query.isEmpty()) return base + fragment;

		String[] parts = query.split("&");
		StringBuilder qsb = new StringBuilder(query.length());
		for (String part : parts) {
			if (part.isEmpty()) continue;
			int eq = part.indexOf('=');
			String k = (eq > 0) ? part.substring(0, eq) : part;
			if (k.equalsIgnoreCase(key)) continue;
			if (qsb.length() > 0) qsb.append('&');
			qsb.append(part);
		}
		return (qsb.length() > 0) ? (base + "?" + qsb + fragment) : (base + fragment);
	}

	@NonNull
	static String normalizeChannelName(@Nullable String name) {
		if (name == null) return "";
		String stripped = MIRROR_NAME_NOISE.matcher(name).replaceAll(" ");
		return NON_WORD_SPACES.matcher(stripped).replaceAll(" ").trim().toLowerCase(Locale.ROOT);
	}

	@Nullable
	private static String extractHostPathChannelSig(@NonNull Uri uri) {
		String hk = hostKey(uri);
		if (hk == null) return null;
		String path = (uri.getPath() != null) ? uri.getPath() : "";
		String query = uri.getQuery();
		if (query == null || query.isEmpty()) return null;
		String[] parts = query.split("&");
		for (String p : parts) {
			int eq = p.indexOf('=');
			if (eq <= 0) continue;
			String k = p.substring(0, eq).trim();
			String v = p.substring(eq + 1).trim();
			if (v.isEmpty()) continue;
			for (String cidKey : CHANNEL_ID_QUERY_KEYS) {
				if (cidKey.equalsIgnoreCase(k)) {
					return hk + path + "?" + cidKey + "=" + v;
				}
			}
		}
		return null;
	}

	@NonNull
	public static NegotiationResult sniffFormat(
			@NonNull ParsedRequest req,
			@Nullable String itemUserAgent) {
		HostPolicy policy = getHostPolicy(req.cleanUri);
		int prof = (policy != null) ? policy.profileIndex : PROFILE_BROWSER_CHROME;
		String cookie = (policy != null) ? policy.cookie : null;
		Map<String, String> headers = buildHeadersForProfile(
				prof, req.cleanUrl, itemUserAgent, req.explicitHeaders, cookie);
		ProbeOutcome out = probeSingleProfileDeep(
				req.cleanUrl, headers, PROBE_CONNECT_TIMEOUT_MS, PROBE_READ_TIMEOUT_MS);
		if (out.accepted) {
			if (out.capturedCookie != null && !out.capturedCookie.isEmpty()) {
				headers = new LinkedHashMap<>(headers);
				headers.put("Cookie", out.capturedCookie);
			}
			Uri finalUri = Uri.parse(out.finalUrl);
			Uri playUri = looksLikeTokenizedRedirect(req.cleanUrl, out.finalUrl) ? req.cleanUri : finalUri;
			return new NegotiationResult(true, prof, playUri, out.detectedMime,
					headers, true, out.preferVlc, "sniff=" + out.statusLabel + ",mime=" + out.detectedMime);
		}
		return new NegotiationResult(false, prof, req.cleanUri, null,
				headers, true, false, "sniff_fail=" + out.statusLabel);
	}

	private static boolean looksLikeTokenizedRedirect(@NonNull String originalUrl, @NonNull String finalUrl) {
		if (originalUrl.equals(finalUrl)) return false;
		String low = finalUrl.toLowerCase(Locale.ROOT);
		return low.contains("token=") || low.contains("sig=") || low.contains("auth=")
				|| low.contains("exp=") || low.contains("expires=") || low.contains("key=")
				|| low.contains("hash=") || low.contains("hdnts=") || low.contains("session=")
				|| low.contains("md5=") || low.contains("st=");
	}

	private static final class FetchResult {
		final int statusCode;
		@NonNull final String statusLabel;
		@NonNull final String finalUrl;
		@Nullable final String contentType;
		@NonNull final byte[] body;
		final int bodyLen;

		FetchResult(int statusCode, @NonNull String statusLabel, @NonNull String finalUrl,
					@Nullable String contentType, @NonNull byte[] body, int bodyLen) {
			this.statusCode = statusCode;
			this.statusLabel = statusLabel;
			this.finalUrl = finalUrl;
			this.contentType = contentType;
			this.body = body;
			this.bodyLen = bodyLen;
		}
	}

	private static final class ProbeOutcome {
		final boolean accepted;
		@NonNull final String statusLabel;
		@NonNull final String finalUrl;
		@Nullable final String pinnedChildUrl;
		@Nullable final String detectedMime;
		@Nullable final String capturedCookie;
		final boolean preferVlc;

		ProbeOutcome(boolean accepted, @NonNull String statusLabel, @NonNull String finalUrl,
					 @Nullable String pinnedChildUrl, @Nullable String detectedMime,
					 @Nullable String capturedCookie, boolean preferVlc) {
			this.accepted = accepted;
			this.statusLabel = statusLabel;
			this.finalUrl = finalUrl;
			this.pinnedChildUrl = pinnedChildUrl;
			this.detectedMime = detectedMime;
			this.capturedCookie = capturedCookie;
			this.preferVlc = preferVlc;
		}
	}

	private static int countOccurrences(@NonNull String text, @NonNull String needle) {
		int count = 0, idx = 0;
		while ((idx = text.indexOf(needle, idx)) >= 0) {
			count++;
			idx += needle.length();
		}
		return count;
	}

	@NonNull
	private static ProbeOutcome probeSingleProfileDeep(@NonNull String startUrl,
													   @NonNull Map<String, String> headers,
													   int connectTimeoutMs,
													   int readTimeoutMs) {
		Map<String, String> cookies = new LinkedHashMap<>();
		String existingCookie = headers.get("Cookie");
		if (existingCookie != null && !existingCookie.isEmpty()) {
			mergeCookieString(existingCookie, cookies);
		}

		FetchResult top = fetchHead(startUrl, headers, cookies, MAX_PLAYLIST_SNIFF_BYTES,
				connectTimeoutMs, readTimeoutMs);
		if (top.statusCode < 200 || top.statusCode >= 300) {
			return new ProbeOutcome(false, top.statusLabel, top.finalUrl, null, null, null, false);
		}

		String headText = (top.bodyLen > 0) ? new String(top.body, 0, top.bodyLen, StandardCharsets.UTF_8) : "";
		if (isHtmlErrorBody(headText)) {
			return new ProbeOutcome(false, top.statusCode + "(html)", top.finalUrl, null, null, null, false);
		}

		String sniffedMime = sniffMimeType(top.finalUrl, top.contentType, top.body, top.bodyLen, headText);
		boolean preferVlc = isFlvPayload(top.contentType, top.body, top.bodyLen);

		// Deep HLS verification: ensure child media playlist AND first segment do not 403/404
		if (MIME_HLS.equals(sniffedMime) && headText.trim().startsWith("#EXTM3U")) {
			String label = String.valueOf(top.statusCode);
			String playlistText = headText;
			String playlistBaseUrl = top.finalUrl;
			String pinnedChildUrl = null;

			if (playlistText.contains("#EXT-X-STREAM-INF")) {
				int variantCount = countOccurrences(playlistText, "#EXT-X-STREAM-INF");
				String childRel = extractFirstPlaylistUri(playlistText);
				if (childRel != null) {
					String childUrl = resolveRelativeUrl(playlistBaseUrl, childRel);
					if (childUrl != null) {
						FetchResult child = fetchHead(childUrl, headers, cookies, MAX_PLAYLIST_SNIFF_BYTES,
								connectTimeoutMs, readTimeoutMs);
						label += "->child:" + child.statusLabel;
						if (child.statusCode < 200 || child.statusCode >= 300) {
							return new ProbeOutcome(false, label, top.finalUrl, null, sniffedMime, null, false);
						}
						String childText = (child.bodyLen > 0)
								? new String(child.body, 0, child.bodyLen, StandardCharsets.UTF_8) : "";
						if (isHtmlErrorBody(childText)) {
							return new ProbeOutcome(false, label + "(html)", top.finalUrl, null, sniffedMime, null, false);
						}
						// Pin single-variant cross-host edge URL (classic IPTV round-robin dispatcher)
						// once it proves to be a live media playlist (#EXTM3U + #EXTINF/#EXT-X-TARGETDURATION).
						if (variantCount == 1 && childText.trim().startsWith("#EXTM3U")
								&& (childText.contains("#EXTINF") || childText.contains("#EXT-X-TARGETDURATION"))) {
							String topHost = hostKey(Uri.parse(top.finalUrl));
							String childHost = hostKey(Uri.parse(child.finalUrl));
							if (topHost != null && childHost != null && !topHost.equals(childHost)) {
								pinnedChildUrl = child.finalUrl;
							}
						}
						playlistText = childText;
						playlistBaseUrl = child.finalUrl;
					}
				}
			}

			// Reject empty 0-segment HLS playlists and pick the live-edge segment (n-2) instead of
			// the oldest evicted segment[0] to prevent false 404s on sliding-window live HLS!
			String segRel = extractPreferredSegmentUri(playlistText);
			if (segRel == null) {
				return new ProbeOutcome(false, label + "->empty-hls", top.finalUrl, null, sniffedMime, null, false);
			}
			String segUrl = resolveRelativeUrl(playlistBaseUrl, segRel);
			if (segUrl != null) {
				FetchResult seg = fetchHead(segUrl, headers, cookies, 64,
						connectTimeoutMs, readTimeoutMs);
				label += "->seg:" + seg.statusLabel;
				if (seg.statusCode < 200 || seg.statusCode >= 300) {
					return new ProbeOutcome(false, label, top.finalUrl, null, sniffedMime, null, false);
				}
			}

			String cookieStr = cookies.isEmpty() ? null : buildCookieHeader(cookies);
			return new ProbeOutcome(true, label, top.finalUrl, pinnedChildUrl, sniffedMime, cookieStr, preferVlc);
		}

		String cookieStr = cookies.isEmpty() ? null : buildCookieHeader(cookies);
		return new ProbeOutcome(true, String.valueOf(top.statusCode), top.finalUrl,
				null, sniffedMime, cookieStr, preferVlc);
	}

	@NonNull
	private static FetchResult fetchHead(@NonNull String startUrl,
										 @NonNull Map<String, String> headers,
										 @NonNull Map<String, String> cookies,
										 int maxBytes,
										 int connectTimeoutMs,
										 int readTimeoutMs) {
		String currentUrl = startUrl;
		for (int hop = 0; hop <= MAX_REDIRECTS; hop++) {
			HttpURLConnection conn = null;
			try {
				URL url = new URL(currentUrl);
				conn = (HttpURLConnection) url.openConnection();
				conn.setInstanceFollowRedirects(false);
				conn.setConnectTimeout(connectTimeoutMs);
				conn.setReadTimeout(readTimeoutMs);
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
						return new FetchResult(code, code + "(no-loc)", currentUrl, null, new byte[0], 0);
					}
					currentUrl = new URL(url, loc.trim()).toString();
					continue;
				}

				if (code >= 200 && code < 300) {
					String contentType = conn.getContentType();
					boolean likelyBinary = isLikelyBinaryMedia(currentUrl, contentType);
					int targetRead = likelyBinary ? Math.min(maxBytes, 188) : maxBytes;
					ByteArrayOutputStream baos = new ByteArrayOutputStream(Math.min(targetRead, 2048));
					byte[] tmp = new byte[Math.min(targetRead, 1024)];
					try (InputStream in = conn.getInputStream()) {
						int total = 0;
						while (total < targetRead) {
							int want = Math.min(tmp.length, targetRead - total);
							int n = in.read(tmp, 0, want);
							if (n <= 0) break;
							baos.write(tmp, 0, n);
							total += n;
							if (total >= 16 && (tmp[0] == 0x47 || likelyBinary)) {
								break;
							}
						}
					} catch (Exception ignored) {
					} finally {
						conn.disconnect();
					}
					byte[] data = baos.toByteArray();
					return new FetchResult(code, String.valueOf(code), currentUrl, contentType, data, data.length);
				}

				conn.disconnect();
				return new FetchResult(code, String.valueOf(code), currentUrl, null, new byte[0], 0);
			} catch (Exception ex) {
				if (conn != null) {
					try { conn.disconnect(); } catch (Exception ignored) {}
				}
				return new FetchResult(-1, ex.getClass().getSimpleName(), currentUrl, null, new byte[0], 0);
			}
		}
		return new FetchResult(-1, "redirect-loop", currentUrl, null, new byte[0], 0);
	}

	private static boolean isLikelyBinaryMedia(@NonNull String url, @Nullable String contentType) {
		String ct = (contentType != null) ? contentType.toLowerCase(Locale.ROOT) : "";
		if (ct.startsWith("video/") || ct.startsWith("audio/") || ct.contains("octet-stream")) {
			return !ct.contains("mpegurl");
		}
		String low = url.toLowerCase(Locale.ROOT);
		int q = low.indexOf('?');
		String path = (q > 0) ? low.substring(0, q) : low;
		return path.endsWith(".ts") || path.endsWith(".m4s") || path.endsWith(".mp4")
				|| path.endsWith(".aac") || path.endsWith(".mp3") || path.endsWith(".flv");
	}

	private static boolean isHtmlErrorBody(@NonNull String headText) {
		String headLower = headText.trim().toLowerCase(Locale.ROOT);
		return headLower.startsWith("<!doctype html") || headLower.startsWith("<html")
				|| headLower.startsWith("<head") || headLower.contains("<title>403")
				|| headLower.contains("<title>404") || headLower.contains("access denied");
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
	private static String extractPreferredSegmentUri(@NonNull String m3u8Text) {
		List<String> uris = new ArrayList<>();
		for (String raw : m3u8Text.split("\\r?\\n")) {
			String line = raw.trim();
			if (line.isEmpty() || line.startsWith("#")) continue;
			uris.add(line);
		}
		if (uris.isEmpty()) return null;
		if (m3u8Text.contains("#EXT-X-ENDLIST") || uris.size() == 1) return uris.get(0);
		return uris.get(Math.max(0, uris.size() - 2));
	}

	@Nullable
	private static String resolveRelativeUrl(@NonNull String baseUrl, @NonNull String rel) {
		try {
			return new URL(new URL(baseUrl), rel).toString();
		} catch (Exception ex) {
			return null;
		}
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
