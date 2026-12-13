package my.app.permata.addon.web.yt;
// [PERMATA_VER] YTSB-v2.1 | 2026-12-13 | SponsorBlock native segment fetcher, proxy bridge & cache

import static java.nio.charset.StandardCharsets.UTF_8;

import android.content.Context;
import android.content.res.Resources;
import android.net.Uri;
import android.webkit.WebResourceResponse;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.StringRes;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.security.MessageDigest;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Consumer;
import java.util.regex.Pattern;
import java.util.zip.GZIPInputStream;

import my.app.permata.addon.web.R;
import my.app.utils.function.BooleanSupplier;
import my.app.utils.log.Log;
import my.app.utils.misc.ChangeableCondition;
import my.app.utils.pref.PrefCondition;
import my.app.utils.pref.PreferenceSet;
import my.app.utils.pref.PreferenceStore;
import my.app.utils.pref.PreferenceStore.Pref;

final class YoutubeSponsorBlock {
	public static final String MODULE_VER = "YTSB-v2.1";
	static final String PROXY_PATH = "/__permata_sb";
	private static final String API_BASE = "https://sponsor.ajay.app/api/skipSegments/";
	private static final String ACTION_TYPES_JSON = "[\"skip\",\"mute\"]";
	private static final Pattern VIDEO_ID_PATTERN = Pattern.compile("^[A-Za-z0-9_-]{6,20}$");
	private static final int CACHE_MAX_ENTRIES = 80;
	private static final long CACHE_TTL_HIT_MS = 30L * 60_000L;
	private static final long CACHE_TTL_MISS_MS = 15L * 60_000L;
	private static final int CONNECT_TIMEOUT_MS = 1800;
	private static final int READ_TIMEOUT_MS = 2000;
	private static final long FAILURE_BACKOFF_MS = 20_000L;
	private static volatile int consecutiveFailures = 0;
	private static volatile long backoffUntilMs = 0L;
	private static final ExecutorService SB_EXECUTOR = Executors.newFixedThreadPool(2, r -> {
		Thread t = new Thread(r, "Permata-SponsorBlock");
		t.setDaemon(true);
		return t;
	});

	private static final Pref<BooleanSupplier> ENABLED = Pref.b("YT_SPONSOR_BLOCK", true);
	private static final Category[] CATEGORIES = {
			new Category("sponsor", Pref.b("YT_SB_SPONSOR", true), R.string.sponsorblock_cat_sponsor),
			new Category("selfpromo", Pref.b("YT_SB_SELFPROMO", true), R.string.sponsorblock_cat_selfpromo),
			new Category("interaction", Pref.b("YT_SB_INTERACTION", true), R.string.sponsorblock_cat_interaction),
			new Category("intro", Pref.b("YT_SB_INTRO", true), R.string.sponsorblock_cat_intro),
			new Category("outro", Pref.b("YT_SB_OUTRO", true), R.string.sponsorblock_cat_outro),
			new Category("preview", Pref.b("YT_SB_PREVIEW", true), R.string.sponsorblock_cat_preview),
			new Category("hook", Pref.b("YT_SB_HOOK", true), R.string.sponsorblock_cat_hook),
			new Category("music_offtopic", Pref.b("YT_SB_MUSIC_OFFTOPIC", true),
					R.string.sponsorblock_cat_music_offtopic),
			new Category("filler", Pref.b("YT_SB_FILLER", false), R.string.sponsorblock_cat_filler,
					R.string.sponsorblock_cat_filler_sub)
	};

	private static final class CacheEntry {
		final String segmentsJson;
		final long expiresAtMs;

		CacheEntry(String segmentsJson, long expiresAtMs) {
			this.segmentsJson = segmentsJson;
			this.expiresAtMs = expiresAtMs;
		}
	}

	private static final LinkedHashMap<String, CacheEntry> SEGMENT_CACHE =
			new LinkedHashMap<>(32, 0.75f, true) {
				@Override
				protected boolean removeEldestEntry(Map.Entry<String, CacheEntry> eldest) {
					return size() > CACHE_MAX_ENTRIES;
				}
			};

	private static String script;

	private YoutubeSponsorBlock() {
	}

	static void contributeSettings(PreferenceStore ps, PreferenceSet set, ChangeableCondition visibility) {
		PreferenceSet sponsorBlock = set.subSet(o -> {
			o.title = R.string.sponsorblock;
			o.subtitle = R.string.sponsorblock_sub;
			o.visibility = visibility.copy();
		});

		sponsorBlock.addBooleanPref(o -> {
			o.store = ps;
			o.pref = ENABLED;
			o.title = R.string.sponsorblock_enable;
			o.subtitle = R.string.sponsorblock_enable_sub;
			o.visibility = visibility.copy();
		});

		for (Category c : CATEGORIES) {
			sponsorBlock.addBooleanPref(o -> {
				o.store = ps;
				o.pref = c.pref;
				o.title = c.title;
				o.subtitle = c.subtitle;
				o.visibility = sponsorBlockVisibility(visibility, ps);
			});
		}
	}

	static boolean isEnabled(PreferenceStore ps) {
		return ps.getBooleanPref(ENABLED);
	}

	static boolean isPreferenceChanged(List<Pref<?>> prefs) {
		if (prefs.contains(ENABLED)) return true;
		for (Category c : CATEGORIES) {
			if (prefs.contains(c.pref)) return true;
		}
		return false;
	}

	static String getConfigJson(PreferenceStore ps) {
		return "{\"enabled\":" + ps.getBooleanPref(ENABLED) + ",\"categories\":" +
				getCategoriesJson(ps) + ",\"actionTypes\":" + ACTION_TYPES_JSON + "}";
	}

	static String getScript(Context ctx, PreferenceStore ps) {
		if (!ps.getBooleanPref(ENABLED)) return "";

		String s = script;
		if (s != null) return s;

		try (InputStream in = ctx.getResources().openRawResource(R.raw.youtube_sponsorblock);
				 ByteArrayOutputStream out = new ByteArrayOutputStream(16 * 1024)) {
			byte[] buf = new byte[4096];
			for (int n = in.read(buf); n != -1; n = in.read(buf)) {
				out.write(buf, 0, n);
			}
			return script = new String(out.toByteArray(), UTF_8);
		} catch (Resources.NotFoundException | IOException ex) {
			Log.e(ex, "Failed to load SponsorBlock script");
			return script = "";
		}
	}

	static boolean isProxyUri(@Nullable Uri uri) {
		return (uri != null) && PROXY_PATH.equals(uri.getPath());
	}

	/**
	 * Direct async lookup invoked via YoutubeJsInterface (completely bypasses m.youtube.com
	 * Service Workers, CSP connect-src, and Chromium's IO thread pool).
	 */
	static void fetchSegmentsAsync(@Nullable String videoId,
								   @NonNull PreferenceStore ps,
								   @NonNull Consumer<String> callback) {
		if (!ps.getBooleanPref(ENABLED) || videoId == null || !VIDEO_ID_PATTERN.matcher(videoId).matches()) {
			callback.accept("[]");
			return;
		}
		String categoriesJson = getCategoriesJson(ps);
		if ("[]".equals(categoriesJson)) {
			callback.accept("[]");
			return;
		}

		String cacheKey = videoId + "|" + categoriesJson;
		long now = System.currentTimeMillis();
		synchronized (SEGMENT_CACHE) {
			CacheEntry cached = SEGMENT_CACHE.get(cacheKey);
			if (cached != null && now < cached.expiresAtMs) {
				callback.accept(cached.segmentsJson);
				return;
			}
		}
		if (now < backoffUntilMs) {
			callback.accept("[]");
			return;
		}

		SB_EXECUTOR.execute(() -> {
			String json = fetchSegmentsFromApi(videoId, categoriesJson, cacheKey);
			callback.accept(json);
		});
	}

	/**
	 * Same-origin native proxy for SponsorBlock segments invoked from YoutubeWebClient.shouldInterceptRequest
	 * on Chromium's background IO thread. Completely bypasses YouTube CSP/CORS restrictions, uses the
	 * privacy-preserving 4-char SHA-256 hash-prefix API, and caches results in an 80-video LRU cache.
	 */
	@NonNull
	static WebResourceResponse handleProxyRequest(@NonNull Uri uri, @NonNull PreferenceStore ps) {
		if (!ps.getBooleanPref(ENABLED)) {
			return jsonResponse("[]");
		}
		String videoId = uri.getQueryParameter("vid");
		if (videoId == null || !VIDEO_ID_PATTERN.matcher(videoId).matches()) {
			return jsonResponse("[]");
		}

		String categoriesJson = getCategoriesJson(ps);
		if ("[]".equals(categoriesJson)) {
			return jsonResponse("[]");
		}

		String cacheKey = videoId + "|" + categoriesJson;
		long now = System.currentTimeMillis();
		synchronized (SEGMENT_CACHE) {
			CacheEntry cached = SEGMENT_CACHE.get(cacheKey);
			if (cached != null && now < cached.expiresAtMs) {
				return jsonResponse(cached.segmentsJson);
			}
		}

		if (now < backoffUntilMs) {
			return jsonResponse("[]");
		}

		String segmentsJson = fetchSegmentsFromApi(videoId, categoriesJson, cacheKey);
		return jsonResponse(segmentsJson);
	}

	@NonNull
	private static String fetchSegmentsFromApi(@NonNull String videoId,
											   @NonNull String categoriesJson,
											   @NonNull String cacheKey) {
		HttpURLConnection conn = null;
		try {
			String hashPrefix = sha256Prefix4(videoId);
			String reqUrl = API_BASE + hashPrefix
					+ "?categories=" + URLEncoder.encode(categoriesJson, "UTF-8")
					+ "&actionTypes=" + URLEncoder.encode(ACTION_TYPES_JSON, "UTF-8");

			conn = (HttpURLConnection) new URL(reqUrl).openConnection();
			conn.setRequestMethod("GET");
			conn.setConnectTimeout(CONNECT_TIMEOUT_MS);
			conn.setReadTimeout(READ_TIMEOUT_MS);
			conn.setRequestProperty("Accept", "application/json");
			conn.setRequestProperty("Accept-Encoding", "gzip");
			conn.setRequestProperty("User-Agent", "PermataAuto-SponsorBlock/2.0");

			int code = conn.getResponseCode();
			if (code == HttpURLConnection.HTTP_NOT_FOUND) {
				consecutiveFailures = 0;
				putCache(cacheKey, "[]", CACHE_TTL_MISS_MS);
				return "[]";
			}
			if (code != HttpURLConnection.HTTP_OK) {
				recordNetworkFailure();
				Log.d("[YT][SB] API returned HTTP " + code + " for " + videoId);
				return "[]";
			}
			consecutiveFailures = 0;

			String body = readResponseBody(conn);
			JSONArray bucket = new JSONArray(body);
			String matchedSegments = "[]";
			for (int i = 0; i < bucket.length(); i++) {
				JSONObject entry = bucket.optJSONObject(i);
				if (entry != null && videoId.equals(entry.optString("videoID"))) {
					JSONArray segs = entry.optJSONArray("segments");
					if (segs != null) matchedSegments = segs.toString();
					break;
				}
			}

			long ttl = "[]".equals(matchedSegments) ? CACHE_TTL_MISS_MS : CACHE_TTL_HIT_MS;
			putCache(cacheKey, matchedSegments, ttl);
			if (!"[]".equals(matchedSegments)) {
				Log.i("[YT][SB][" + MODULE_VER + "] Loaded segments for " + videoId);
			} else {
				Log.d("[YT][SB][" + MODULE_VER + "] Checked " + videoId + " -> 0 matching segments");
			}
			return matchedSegments;
		} catch (Exception ex) {
			recordNetworkFailure();
			Log.d(ex, "[YT][SB] Segment lookup failed for " + videoId);
			return "[]";
		} finally {
			if (conn != null) {
				try { conn.disconnect(); } catch (Exception ignored) {}
			}
		}
	}

	private static void recordNetworkFailure() {
		if (++consecutiveFailures >= 2) {
			backoffUntilMs = System.currentTimeMillis() + FAILURE_BACKOFF_MS;
			consecutiveFailures = 0;
		}
	}

	private static void putCache(@NonNull String key, @NonNull String json, long ttlMs) {
		synchronized (SEGMENT_CACHE) {
			SEGMENT_CACHE.put(key, new CacheEntry(json, System.currentTimeMillis() + ttlMs));
		}
	}

	@NonNull
	private static String readResponseBody(@NonNull HttpURLConnection conn) throws IOException {
		String encoding = conn.getContentEncoding();
		InputStream raw = conn.getInputStream();
		try (InputStream in = (encoding != null && encoding.equalsIgnoreCase("gzip"))
				? new GZIPInputStream(raw) : raw;
				 ByteArrayOutputStream out = new ByteArrayOutputStream(4096)) {
			byte[] buf = new byte[4096];
			int total = 0;
			for (int n = in.read(buf); n != -1; n = in.read(buf)) {
				total += n;
				if (total > 512 * 1024) break;
				out.write(buf, 0, n);
			}
			return new String(out.toByteArray(), UTF_8);
		}
	}

	@NonNull
	private static String sha256Prefix4(@NonNull String input) throws Exception {
		MessageDigest md = MessageDigest.getInstance("SHA-256");
		byte[] digest = md.digest(input.getBytes(UTF_8));
		final char[] hex = "0123456789abcdef".toCharArray();
		return new String(new char[]{
				hex[(digest[0] >>> 4) & 0x0F],
				hex[digest[0] & 0x0F],
				hex[(digest[1] >>> 4) & 0x0F],
				hex[digest[1] & 0x0F]
		});
	}

	@NonNull
	private static WebResourceResponse jsonResponse(@NonNull String json) {
		Map<String, String> headers = new HashMap<>(2);
		headers.put("Cache-Control", "no-store");
		headers.put("Access-Control-Allow-Origin", "*");
		return new WebResourceResponse(
				"application/json",
				"UTF-8",
				200,
				"OK",
				headers,
				new ByteArrayInputStream(json.getBytes(UTF_8)));
	}

	private static String getCategoriesJson(PreferenceStore ps) {
		StringBuilder sb = new StringBuilder("[");
		for (Category c : CATEGORIES) {
			if (!ps.getBooleanPref(c.pref)) continue;
			if (sb.length() > 1) sb.append(',');
			sb.append('\"').append(c.name).append('\"');
		}
		return sb.append(']').toString();
	}

	private static ChangeableCondition sponsorBlockVisibility(ChangeableCondition visibility, PreferenceStore ps) {
		return visibility.copy().and(PrefCondition.create(ps, ENABLED));
	}

	private static final class Category {
		final String name;
		final Pref<BooleanSupplier> pref;
		@StringRes
		final int title;
		@StringRes
		final int subtitle;

		Category(String name, Pref<BooleanSupplier> pref, int title) {
			this(name, pref, title, 0);
		}

		Category(String name, Pref<BooleanSupplier> pref, int title, int subtitle) {
			this.name = name;
			this.pref = pref;
			this.title = title;
			this.subtitle = subtitle;
		}
	}
}
