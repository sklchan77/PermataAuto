package my.app.permata.addon.web;

import android.Manifest;
import android.annotation.SuppressLint;
import android.content.Context;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.content.res.AssetManager;
import android.graphics.Color;
import android.location.Address;
import android.location.Geocoder;
import android.location.Location;
import android.location.LocationListener;
import android.location.LocationManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.os.Looper;
import android.webkit.JavascriptInterface;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;

import androidx.annotation.ColorInt;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.RequiresApi;
import androidx.core.content.ContextCompat;
import androidx.core.graphics.ColorUtils;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.lang.ref.WeakReference;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Date;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TimeZone;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import my.app.permata.PermataApplication;
import my.app.permata.ui.activity.MainActivityDelegate;
import my.app.permata.ui.theme.CustomThemeManager;
import my.app.utils.log.Log;

/**
 * Origin-locked bridge, virtual-host asset server, lifecycle-aware 1 Hz GPS
 * telemetry streamer, and safe local index.html hot-updater for the Permata Auto
 * Cockpit Standby Homepage (https://permata.local/index.html).
 */
public final class StandbyBridge {
	public static final String JS_NAME = "PermataStandbyBridge";
	public static final String STANDBY_HOST = "permata.local";
	public static final String STANDBY_ORIGIN = "https://" + STANDBY_HOST;
	public static final String STANDBY_URL = STANDBY_ORIGIN + "/index.html";

	/**
	 * Increment this integer whenever Java bridge APIs change in a way that newer
	 * index.html files depend on. Hot-updates declaring bridgeApi > BRIDGE_API_VERSION
	 * are automatically blocked with an APK-upgrade notice.
	 */
	public static final int BRIDGE_API_VERSION = 2;

	private static final String ASSET_PREFIX = "standby/";
	private static final String PREFS_NAME = "permata_standby_dashboard";
	private static final String KEY_STATE_JSON = "state_json";
	private static final String KEY_OVERRIDE_VERSION = "override_html_version";
	private static final String KEY_OVERRIDE_BRIDGE_API = "override_bridge_api";
	private static final String KEY_OVERRIDE_NOTES = "override_notes";
	private static final String KEY_OVERRIDE_UPDATED_MS = "override_updated_ms";
	private static final String KEY_OVERRIDE_SOURCE_NAME = "override_source_name";

	private static final String OVERRIDE_DIR_NAME = "standby_override";
	private static final String OVERRIDE_FILE_NAME = "index.html";
	private static final String APP_UPDATES_SUBDIR = "standby_updates";

	private static final int MAX_STATE_BYTES = 256 * 1024;
	private static final int MAX_HTML_BYTES = 2 * 1024 * 1024; // 2 MB cap

	private static final long GPS_UPDATE_INTERVAL_MS = 1000L;
	private static final float GPS_MIN_DISTANCE_M = 0f;
	private static final long GEOCODE_MIN_INTERVAL_MS = 60_000L;
	private static final float GEOCODE_MIN_DISTANCE_M = 3_000f;

	private static final Pattern META_TAG_PATTERN = Pattern.compile(
			"<meta\\b[^>]*\\bname\\s*=\\s*[\"\']permata-cockpit-manifest[\"\'][^>]*>",
			Pattern.CASE_INSENSITIVE | Pattern.DOTALL
	);
	private static final Pattern CONTENT_SINGLE_Q = Pattern.compile(
			"\\bcontent\\s*=\\s*'([^']*)'",
			Pattern.CASE_INSENSITIVE | Pattern.DOTALL
	);
	private static final Pattern CONTENT_DOUBLE_Q = Pattern.compile(
			"\\bcontent\\s*=\\s*\"([^\"]*)\"",
			Pattern.CASE_INSENSITIVE | Pattern.DOTALL
	);
	private static final Pattern HTML_COMMENT_PATTERN = Pattern.compile("<!--[\\s\\S]*?-->");
	private static final Pattern SCRIPT_BLOCK_PATTERN = Pattern.compile("<script\\b[^>]*>[\\s\\S]*?</script>", Pattern.CASE_INSENSITIVE);
	private static final Pattern STYLE_BLOCK_PATTERN = Pattern.compile("<style\\b[^>]*>[\\s\\S]*?</style>", Pattern.CASE_INSENSITIVE);
	private static final Pattern FORBIDDEN_MEDIA_TAG = Pattern.compile(
			"<(?:audio|video)(?:\\s|>|/)",
			Pattern.CASE_INSENSITIVE
	);

	private static final ExecutorService GEOCODE_EXECUTOR = Executors.newSingleThreadExecutor(r -> {
		Thread t = new Thread(r, "PermataStandbyGeocode");
		t.setDaemon(true);
		return t;
	});

	private static volatile boolean bundledReconciled;
	@Nullable
	private static volatile ManifestInfo cachedBundledManifest;

	private final Context appCtx;
	private final WeakReference<PermataWebView> webViewRef;
	private final WeakReference<WebBrowserFragment> fragmentRef;
	private final SharedPreferences prefs;

	private volatile boolean standbyOriginActive;
	private volatile boolean pendingStandbyReload;
	private boolean locationUpdatesActive;
	@Nullable
	private Location lastLocation;
	@Nullable
	private Location lastGeocodedLocation;
	private long lastGeocodeAttemptMs;
	@Nullable
	private volatile String cachedPlaceName;
	@Nullable
	private volatile String cachedCountryCode;

	private final LocationListener locationListener = new LocationListener() {
		@Override
		public void onLocationChanged(@NonNull Location location) {
			handleLocationFix(location);
		}

		@Override
		public void onProviderEnabled(@NonNull String provider) {
		}

		@Override
		public void onProviderDisabled(@NonNull String provider) {
		}

		@Deprecated
		@Override
		public void onStatusChanged(String provider, int status, Bundle extras) {
		}
	};

	public StandbyBridge(@NonNull Context ctx,
						 @NonNull PermataWebView webView,
						 @NonNull WebBrowserFragment fragment) {
		this.appCtx = ctx.getApplicationContext();
		this.webViewRef = new WeakReference<>(webView);
		this.fragmentRef = new WeakReference<>(fragment);
		this.prefs = appCtx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
	}

	public static boolean isStandbyUri(@Nullable Uri uri) {
		if (uri == null) return false;
		return "https".equalsIgnoreCase(uri.getScheme())
				&& STANDBY_HOST.equalsIgnoreCase(uri.getHost());
	}

	public static boolean isStandbyUrl(@Nullable String url) {
		if (url == null || url.isEmpty()) return false;
		try {
			return isStandbyUri(Uri.parse(url));
		} catch (Exception ignored) {
			return false;
		}
	}

	/**
	 * Must be called on the main thread whenever the WebView navigates so
	 * @JavascriptInterface calls remain strictly origin-locked to https://permata.local/.
	 */
	void onUrlUpdated(@Nullable String url) {
		boolean active = isStandbyUrl(url);
		this.standbyOriginActive = active;
		if (!active) {
			stopLocationUpdates();
		}
	}

	/**
	 * Called by WebBrowserFragment onResume() / onHiddenChanged(false) so a deferred
	 * hot-update automatically reloads when the user switches back from IPTV/Folders.
	 */
	public boolean consumePendingReload() {
		if (!pendingStandbyReload) return false;
		pendingStandbyReload = false;
		return true;
	}

	private boolean isTrustedOrigin() {
		return standbyOriginActive;
	}

	// =========================================================================
	// Lifecycle-Aware 1 Hz Native GPS Push & Reverse Geocoding
	// =========================================================================

	@SuppressLint("MissingPermission")
	public void startLocationUpdates() {
		if (!standbyOriginActive || locationUpdatesActive) return;
		boolean fine = hasPermission(Manifest.permission.ACCESS_FINE_LOCATION);
		boolean coarse = hasPermission(Manifest.permission.ACCESS_COARSE_LOCATION);
		if (!fine && !coarse) return;

		LocationManager lm = (LocationManager) appCtx.getSystemService(Context.LOCATION_SERVICE);
		if (lm == null) return;

		boolean registered = false;
		if (fine) {
			registered |= registerProviderSafe(lm, LocationManager.GPS_PROVIDER);
		}
		registered |= registerProviderSafe(lm, LocationManager.NETWORK_PROVIDER);
		if (!registered) {
			registered = registerProviderSafe(lm, LocationManager.PASSIVE_PROVIDER);
		}
		locationUpdatesActive = registered;

		Location seed = getBestLastKnownLocation(lm, fine);
		if (seed != null) {
			handleLocationFix(seed);
		}
	}

	public void stopLocationUpdates() {
		if (!locationUpdatesActive) return;
		locationUpdatesActive = false;
		try {
			LocationManager lm = (LocationManager) appCtx.getSystemService(Context.LOCATION_SERVICE);
			if (lm != null) {
				lm.removeUpdates(locationListener);
			}
		} catch (Exception ex) {
			Log.d(ex, "StandbyBridge: failed removing location updates");
		}
	}

	@SuppressLint("MissingPermission")
	private boolean registerProviderSafe(@NonNull LocationManager lm, @NonNull String provider) {
		try {
			if (lm.getProvider(provider) == null) return false;
			lm.requestLocationUpdates(
					provider,
					GPS_UPDATE_INTERVAL_MS,
					GPS_MIN_DISTANCE_M,
					locationListener,
					Looper.getMainLooper());
			return true;
		} catch (SecurityException | IllegalArgumentException ex) {
			Log.d(ex, "StandbyBridge: provider unavailable: ", provider);
			return false;
		}
	}

	private boolean hasPermission(@NonNull String perm) {
		return ContextCompat.checkSelfPermission(appCtx, perm) == PackageManager.PERMISSION_GRANTED;
	}

	private void handleLocationFix(@NonNull Location loc) {
		if (!standbyOriginActive) {
			stopLocationUpdates();
			return;
		}
		Location prev = this.lastLocation;
		if (prev != null
				&& LocationManager.GPS_PROVIDER.equals(prev.getProvider())
				&& !LocationManager.GPS_PROVIDER.equals(loc.getProvider())
				&& (loc.getTime() - prev.getTime()) < 4000L) {
			return;
		}
		this.lastLocation = loc;
		maybeReverseGeocode(loc);
		pushLocationToWebView(loc);
	}

	private void pushLocationToWebView(@NonNull Location loc) {
		PermataWebView wv = webViewRef.get();
		if (wv == null || !standbyOriginActive) return;
		String json = buildLocationJson(loc);
		if (json.isEmpty()) return;
		String safeJson = json.replace("\u2028", "\\u2028").replace("\u2029", "\\u2029");
		wv.post(() -> {
			PermataWebView view = webViewRef.get();
			if (view == null || !standbyOriginActive || !isStandbyUrl(view.getUrl())) return;
			view.evaluateJavascript(
					"if(window.PermataLocation&&window.PermataLocation.onUpdate){window.PermataLocation.onUpdate(" +
							safeJson + ");}",
					null);
		});
	}

	private void maybeReverseGeocode(@NonNull Location loc) {
		if (!Geocoder.isPresent()) return;
		long now = System.currentTimeMillis();
		boolean movedEnough = (lastGeocodedLocation == null)
				|| (loc.distanceTo(lastGeocodedLocation) >= GEOCODE_MIN_DISTANCE_M);
		if (!movedEnough) return;
		if ((lastGeocodeAttemptMs != 0L) && (now - lastGeocodeAttemptMs) < GEOCODE_MIN_INTERVAL_MS) {
			return;
		}
		lastGeocodeAttemptMs = now;
		final Location snapshot = new Location(loc);

		if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
			Api33GeocoderHelper.reverseGeocode(appCtx, snapshot.getLatitude(), snapshot.getLongitude(),
					address -> onGeocodeResolved(snapshot, address));
		} else {
			GEOCODE_EXECUTOR.execute(() -> {
				try {
					Geocoder geocoder = new Geocoder(appCtx, Locale.getDefault());
					@SuppressWarnings("deprecation")
					List<Address> list = geocoder.getFromLocation(snapshot.getLatitude(), snapshot.getLongitude(), 1);
					Address addr = (list != null && !list.isEmpty()) ? list.get(0) : null;
					onGeocodeResolved(snapshot, addr);
				} catch (Exception ignored) {
				}
			});
		}
	}

	private void onGeocodeResolved(@NonNull Location loc, @Nullable Address address) {
		if (address == null) return;
		String place = formatPlaceName(address);
		String country = address.getCountryCode();
		boolean changed = false;
		if (place != null && !place.isEmpty() && !place.equals(cachedPlaceName)) {
			cachedPlaceName = place;
			changed = true;
		}
		if (country != null && !country.isEmpty() && !country.equalsIgnoreCase(cachedCountryCode)) {
			cachedCountryCode = country.toUpperCase(Locale.US);
			changed = true;
		}
		lastGeocodedLocation = loc;
		if (changed) {
			Location latest = (this.lastLocation != null) ? this.lastLocation : loc;
			pushLocationToWebView(latest);
		}
	}

	@Nullable
	private static String formatPlaceName(@NonNull Address a) {
		String primary = firstNonEmpty(a.getLocality(), a.getSubLocality(), a.getSubAdminArea());
		String secondary = firstNonEmpty(a.getAdminArea(), a.getCountryName());
		if (primary != null && secondary != null && !primary.equalsIgnoreCase(secondary)) {
			return primary + ", " + secondary;
		}
		return (primary != null) ? primary : secondary;
	}

	@Nullable
	private static String firstNonEmpty(@Nullable String... vals) {
		for (String v : vals) {
			if (v != null) {
				String t = v.trim();
				if (!t.isEmpty()) return t;
			}
		}
		return null;
	}

	private interface AddressCallback {
		void onAddress(@Nullable Address address);
	}

	@RequiresApi(Build.VERSION_CODES.TIRAMISU)
	private static final class Api33GeocoderHelper {
		static void reverseGeocode(@NonNull Context ctx, double lat, double lon,
								   @NonNull AddressCallback cb) {
			try {
				Geocoder geocoder = new Geocoder(ctx, Locale.getDefault());
				geocoder.getFromLocation(lat, lon, 1, new Geocoder.GeocodeListener() {
					@Override
					public void onGeocode(@NonNull List<Address> addresses) {
						cb.onAddress(addresses.isEmpty() ? null : addresses.get(0));
					}

					@Override
					public void onError(@Nullable String errorMessage) {
					}
				});
			} catch (Exception ignored) {
			}
		}
	}

	@Nullable
	@SuppressLint("MissingPermission")
	private static Location getBestLastKnownLocation(@NonNull LocationManager lm, boolean fine) {
		Location best = null;
		String[] providers = fine
				? new String[]{LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER, LocationManager.PASSIVE_PROVIDER}
				: new String[]{LocationManager.NETWORK_PROVIDER, LocationManager.PASSIVE_PROVIDER};

		for (String provider : providers) {
			try {
				Location loc = lm.getLastKnownLocation(provider);
				if (loc != null && (best == null || loc.getTime() > best.getTime())) {
					best = loc;
				}
			} catch (SecurityException | IllegalArgumentException ignored) {
			}
		}
		return best;
	}

	@NonNull
	private String buildLocationJson(@NonNull Location loc) {
		try {
			JSONObject o = new JSONObject();
			o.put("lat", loc.getLatitude());
			o.put("lon", loc.getLongitude());
			if (loc.hasAltitude()) o.put("alt", loc.getAltitude());
			if (loc.hasSpeed()) o.put("speedKmh", loc.getSpeed() * 3.6f);
			if (loc.hasBearing()) o.put("heading", loc.getBearing());
			if (loc.hasAccuracy()) o.put("accuracy", loc.getAccuracy());
			o.put("provider", loc.getProvider() != null ? loc.getProvider() : "unknown");
			o.put("timeMs", System.currentTimeMillis());
			if (cachedPlaceName != null) o.put("placeName", cachedPlaceName);
			if (cachedCountryCode != null) o.put("countryCode", cachedCountryCode);
			o.put("deviceTz", TimeZone.getDefault().getID());
			return o.toString();
		} catch (Exception ex) {
			Log.d(ex, "StandbyBridge: failed building location JSON");
			return "";
		}
	}

	// =========================================================================
	// Local index.html Hot-Updater, Manifest Validator & Override Resolution
	// =========================================================================

	private static final class ManifestInfo {
		boolean ok;
		boolean upgradable;
		String reason = "";
		String htmlVersion = "";
		int bridgeApi = 0;
		boolean hotUpdatable;
		boolean requiresApkUpdate;
		String notes = "";
	}

	@NonNull
	private static File getOverrideFile(@NonNull Context ctx) {
		Context app = ctx.getApplicationContext();
		File dir = new File(app.getFilesDir(), OVERRIDE_DIR_NAME);
		return new File(dir, OVERRIDE_FILE_NAME);
	}

	@Nullable
	private static File getAppUpdatesDir(@NonNull Context ctx) {
		Context app = ctx.getApplicationContext();
		File dir = app.getExternalFilesDir(APP_UPDATES_SUBDIR);
		if (dir != null && !dir.exists()) {
			// Best-effort creation so user sees the folder immediately on MTP/file manager
			//noinspection ResultOfMethodCallIgnored
			dir.mkdirs();
		}
		return dir;
	}

	@Nullable
	private static ManifestInfo getBundledManifest(@NonNull Context ctx) {
		if (cachedBundledManifest != null) return cachedBundledManifest;
		try (InputStream in = openStandbyAsset(ctx, ASSET_PREFIX + OVERRIDE_FILE_NAME)) {
			if (in == null) return null;
			String html = readStreamUtf8(in, MAX_HTML_BYTES);
			if (html == null) return null;
			ManifestInfo info = parseAndValidateManifest(html);
			cachedBundledManifest = info;
			return info;
		} catch (Exception ex) {
			Log.w(ex, "StandbyBridge: failed inspecting bundled standby index.html");
			return null;
		}
	}

	/**
	 * Ensures that if a user compiles & installs a newer APK whose bundled
	 * assets/standby/index.html is newer than an old local hot-update override,
	 * the stale override is automatically retired so the newer APK asset wins.
	 */
	private static synchronized void reconcileOverrideAgainstBundled(@NonNull Context ctx) {
		if (bundledReconciled) return;
		bundledReconciled = true;
		File ov = getOverrideFile(ctx);
		if (!ov.isFile()) return;
		try {
			ManifestInfo bundled = getBundledManifest(ctx);
			if (bundled == null || !bundled.ok) return;
			SharedPreferences sp = ctx.getApplicationContext().getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
			String ovVer = sp.getString(KEY_OVERRIDE_VERSION, "");
			int ovApi = sp.getInt(KEY_OVERRIDE_BRIDGE_API, 0);
			if (bundled.bridgeApi > ovApi || compareSemVer(bundled.htmlVersion, ovVer) > 0) {
				Log.i("StandbyBridge: bundled APK index.html (" + bundled.htmlVersion +
						") is newer than local override (" + ovVer + "); retiring stale override.");
				clearOverrideFiles(ctx);
			}
		} catch (Exception ex) {
			Log.w(ex, "StandbyBridge: failed reconciling standby override");
		}
	}

	private static void clearOverrideFiles(@NonNull Context ctx) {
		File ov = getOverrideFile(ctx);
		if (ov.exists()) {
			//noinspection ResultOfMethodCallIgnored
			ov.delete();
		}
		File bak = new File(ov.getParentFile(), OVERRIDE_FILE_NAME + ".bak");
		if (bak.exists()) {
			//noinspection ResultOfMethodCallIgnored
			bak.delete();
		}
		ctx.getApplicationContext().getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
				.edit()
				.remove(KEY_OVERRIDE_VERSION)
				.remove(KEY_OVERRIDE_BRIDGE_API)
				.remove(KEY_OVERRIDE_NOTES)
				.remove(KEY_OVERRIDE_UPDATED_MS)
				.remove(KEY_OVERRIDE_SOURCE_NAME)
				.apply();
	}

	@NonNull
	private static ManifestInfo parseAndValidateManifest(@NonNull String html) {
		ManifestInfo res = new ManifestInfo();
		if (html.isEmpty()) {
			res.reason = "Selected file is empty.";
			return res;
		}
		if (html.length() > MAX_HTML_BYTES) {
			res.reason = "File exceeds the 2 MB single-file HTML limit.";
			return res;
		}
		String lowerHead = html.substring(0, Math.min(html.length(), 1024)).toLowerCase(Locale.US);
		String lowerTail = html.substring(Math.max(0, html.length() - 512)).toLowerCase(Locale.US);
		if (!lowerHead.contains("<!doctype html") || !lowerTail.contains("</html>")) {
			res.reason = "File does not appear to be a complete HTML document (missing <!DOCTYPE html> or </html>).";
			return res;
		}

		// Strip comments, <script>, and <style> blocks before verifying zero DOM <audio>/<video> tags
		String stripped = HTML_COMMENT_PATTERN.matcher(html).replaceAll("");
		stripped = SCRIPT_BLOCK_PATTERN.matcher(stripped).replaceAll("");
		stripped = STYLE_BLOCK_PATTERN.matcher(stripped).replaceAll("");
		if (FORBIDDEN_MEDIA_TAG.matcher(stripped).find()) {
			res.reason = "Rejected for Android Auto safety: Cockpit HTML must not contain <audio> or <video> tags (protects Media Crown).";
			return res;
		}
		if (!html.contains(JS_NAME)) {
			res.reason = "Rejected: HTML is missing PermataStandbyBridge integration and would disable cockpit settings/updater.";
			return res;
		}

		Matcher tagMatcher = META_TAG_PATTERN.matcher(html);
		if (!tagMatcher.find()) {
			res.reason = "No Permata Cockpit update manifest (<meta name=\"permata-cockpit-manifest\">) found. Only verified Permata Cockpit index.html releases can be hot-updated.";
			return res;
		}
		String metaTag = tagMatcher.group();
		String jsonRaw = null;
		Matcher mSingle = CONTENT_SINGLE_Q.matcher(metaTag);
		if (mSingle.find()) {
			jsonRaw = mSingle.group(1);
		} else {
			Matcher mDouble = CONTENT_DOUBLE_Q.matcher(metaTag);
			if (mDouble.find()) {
				jsonRaw = mDouble.group(1).replace("&quot;", "\"").replace("&#34;", "\"");
			}
		}
		if (jsonRaw == null || jsonRaw.trim().isEmpty()) {
			res.reason = "Cockpit update manifest tag is empty or unreadable.";
			return res;
		}

		try {
			JSONObject obj = new JSONObject(jsonRaw);
			String app = obj.optString("app", "");
			if (!"permata_cockpit".equals(app)) {
				res.reason = "Manifest app identifier mismatch (expected \"permata_cockpit\", found \"" + app + "\").";
				return res;
			}
			res.htmlVersion = obj.optString("htmlVersion", "").trim();
			res.bridgeApi = obj.optInt("bridgeApi", 0);
			res.hotUpdatable = obj.optBoolean("hotUpdatable", false);
			res.requiresApkUpdate = obj.optBoolean("requiresApkUpdate", false);
			res.notes = obj.optString("notes", "").trim();
			if (res.htmlVersion.isEmpty() || res.bridgeApi <= 0) {
				res.reason = "Manifest is missing required htmlVersion or bridgeApi fields.";
				return res;
			}
			res.ok = true;

			if (!res.hotUpdatable || res.requiresApkUpdate) {
				res.upgradable = false;
				res.reason = "This release is NOT a single index.html hot-update — it requires Java/APK source file changes. Please recompile and install the updated Permata Auto APK.";
				return res;
			}
			if (res.bridgeApi > BRIDGE_API_VERSION) {
				res.upgradable = false;
				res.reason = "Incompatible Bridge API: This index.html requires Bridge API v" + res.bridgeApi +
						", but your installed Permata Auto APK only supports Bridge API v" + BRIDGE_API_VERSION +
						". Please compile & install the updated APK first.";
				return res;
			}

			res.upgradable = true;
			res.reason = "Verified pure index.html hot-update (compatible with Bridge API v" + BRIDGE_API_VERSION + ").";
			return res;
		} catch (Exception ex) {
			res.reason = "Malformed JSON inside permata-cockpit-manifest: " + ex.getMessage();
			return res;
		}
	}

	private static int compareSemVer(@Nullable String a, @Nullable String b) {
		if (a == null) a = "";
		if (b == null) b = "";
		String[] pa = a.split("[^0-9]+");
		String[] pb = b.split("[^0-9]+");
		int len = Math.max(pa.length, pb.length);
		for (int i = 0; i < len; i++) {
			int va = (i < pa.length && !pa[i].isEmpty()) ? safeParseInt(pa[i]) : 0;
			int vb = (i < pb.length && !pb[i].isEmpty()) ? safeParseInt(pb[i]) : 0;
			if (va != vb) return Integer.compare(va, vb);
		}
		return 0;
	}

	private static int safeParseInt(@NonNull String s) {
		try {
			return Integer.parseInt(s);
		} catch (NumberFormatException ignored) {
			return 0;
		}
	}

	@Nullable
	private static String readStreamUtf8(@NonNull InputStream in, int maxBytes) throws IOException {
		ByteArrayOutputStream out = new ByteArrayOutputStream(32 * 1024);
		byte[] buf = new byte[16 * 1024];
		int total = 0;
		int n;
		while ((n = in.read(buf)) != -1) {
			total += n;
			if (total > maxBytes) return null;
			out.write(buf, 0, n);
		}
		return out.toString(StandardCharsets.UTF_8.name());
	}

	private boolean isAllowedLocalFile(@NonNull File target) {
		try {
			String canonTarget = target.getCanonicalPath();
			List<File> allowedRoots = getAllowedBrowseRoots();
			for (File root : allowedRoots) {
				if (root == null) continue;
				String canonRoot = root.getCanonicalPath();
				if (canonTarget.equals(canonRoot) || canonTarget.startsWith(canonRoot + File.separator)) {
					return true;
				}
			}
		} catch (Exception ignored) {
		}
		return false;
	}

	@NonNull
	private List<File> getAllowedBrowseRoots() {
		List<File> roots = new ArrayList<>(3);
		try {
			File ext = Environment.getExternalStorageDirectory();
			if (ext != null) roots.add(ext);
		} catch (Exception ignored) {
		}
		try {
			File appExt = appCtx.getExternalFilesDir(null);
			if (appExt != null) roots.add(appExt);
		} catch (Exception ignored) {
		}
		return roots;
	}

	private boolean hasAllFilesAccess() {
		if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
			try {
				return Environment.isExternalStorageManager();
			} catch (Exception ignored) {
				return false;
			}
		}
		return hasPermission(Manifest.permission.READ_EXTERNAL_STORAGE);
	}

	private boolean writeOverrideAtomically(@NonNull String htmlContent,
											@NonNull ManifestInfo manifest,
											@NonNull String sourceName) {
		File target = getOverrideFile(appCtx);
		File parent = target.getParentFile();
		if (parent != null && !parent.exists() && !parent.mkdirs()) {
			return false;
		}
		File tmp = new File(parent, OVERRIDE_FILE_NAME + ".tmp");
		File bak = new File(parent, OVERRIDE_FILE_NAME + ".bak");
		byte[] bytes = htmlContent.getBytes(StandardCharsets.UTF_8);

		try (FileOutputStream fos = new FileOutputStream(tmp)) {
			fos.write(bytes);
			fos.getFD().sync();
		} catch (Exception ex) {
			Log.e(ex, "StandbyBridge: failed writing standby override temp file");
			//noinspection ResultOfMethodCallIgnored
			tmp.delete();
			return false;
		}

		if (bak.exists()) {
			//noinspection ResultOfMethodCallIgnored
			bak.delete();
		}
		if (target.exists() && !target.renameTo(bak)) {
			//noinspection ResultOfMethodCallIgnored
			target.delete();
		}
		if (!tmp.renameTo(target)) {
			// Roll back backup if rename failed
			if (bak.exists()) {
				//noinspection ResultOfMethodCallIgnored
				bak.renameTo(target);
			}
			//noinspection ResultOfMethodCallIgnored
			tmp.delete();
			return false;
		}

		prefs.edit()
				.putString(KEY_OVERRIDE_VERSION, manifest.htmlVersion)
				.putInt(KEY_OVERRIDE_BRIDGE_API, manifest.bridgeApi)
				.putString(KEY_OVERRIDE_NOTES, manifest.notes)
				.putLong(KEY_OVERRIDE_UPDATED_MS, System.currentTimeMillis())
				.putString(KEY_OVERRIDE_SOURCE_NAME, sourceName)
				.apply();
		return true;
	}

	private void scheduleOrApplyReload(boolean reloadImmediately) {
		if (reloadImmediately) {
			pendingStandbyReload = false;
			PermataWebView wv = webViewRef.get();
			if (wv != null) {
				wv.post(() -> {
					PermataWebView view = webViewRef.get();
					if (view == null) return;
					view.clearCache(false);
					view.loadUrl(STANDBY_URL);
				});
			}
		} else {
			pendingStandbyReload = true;
		}
	}

	@NonNull
	private JSONObject buildValidationJson(@NonNull ManifestInfo info,
										   @NonNull String fileName,
										   long sizeBytes) throws Exception {
		JSONObject o = new JSONObject();
		o.put("ok", info.ok);
		o.put("upgradable", info.upgradable);
		o.put("reason", info.reason);
		o.put("htmlVersion", info.htmlVersion);
		o.put("bridgeApi", info.bridgeApi);
		o.put("installedBridgeApi", BRIDGE_API_VERSION);
		o.put("hotUpdatable", info.hotUpdatable);
		o.put("requiresApkUpdate", info.requiresApkUpdate);
		o.put("notes", info.notes);
		o.put("fileName", fileName);
		o.put("sizeBytes", sizeBytes);
		return o;
	}

	// =========================================================================
	// Virtual HTTPS Asset Interceptor (https://permata.local/* -> override or assets/standby/*)
	// =========================================================================

	@NonNull
	public static WebResourceResponse interceptRequest(@NonNull Context ctx,
													   @NonNull WebResourceRequest request) {
		Uri uri = request.getUrl();
		String path = (uri != null) ? uri.getPath() : null;
		if (path == null || path.isEmpty() || "/".equals(path)) {
			path = OVERRIDE_FILE_NAME;
		} else {
			while (path.startsWith("/")) path = path.substring(1);
			if (path.isEmpty()) path = OVERRIDE_FILE_NAME;
		}

		if (path.contains("..") || path.contains("\\")) {
			return makeTextResponse(403, "Forbidden", "text/plain", "Forbidden");
		}
		if ("favicon.ico".equalsIgnoreCase(path)) {
			return makeTextResponse(204, "No Content", "image/x-icon", "");
		}

		InputStream in = null;
		if (OVERRIDE_FILE_NAME.equals(path)) {
			reconcileOverrideAgainstBundled(ctx);
			File overrideFile = getOverrideFile(ctx);
			if (overrideFile.isFile() && overrideFile.length() > 0 && overrideFile.length() <= MAX_HTML_BYTES) {
				try {
					in = new FileInputStream(overrideFile);
				} catch (IOException ex) {
					Log.w(ex, "StandbyBridge: failed opening local override, falling back to bundled asset");
				}
			}
		}

		if (in == null) {
			String assetPath = ASSET_PREFIX + path;
			in = openStandbyAsset(ctx, assetPath);
		}

		if (in == null && OVERRIDE_FILE_NAME.equals(path)) {
			String fallbackHtml = "<!DOCTYPE html><html><body style='background:#060911;color:#f4f7fc;" +
					"font-family:sans-serif;display:flex;align-items:center;justify-content:center;" +
					"height:100vh;margin:0;text-align:center;padding:24px;'>" +
					"<div><h2>Permata Standby Homepage</h2>" +
					"<p style='color:#9aa9c1;'>Missing asset: <code>permata/src/main/assets/standby/index.html</code></p>" +
					"</div></body></html>";
			return makeTextResponse(200, "OK", "text/html", fallbackHtml);
		}
		if (in == null) {
			return makeTextResponse(404, "Not Found", "text/plain", "Not Found");
		}

		Map<String, String> headers = new HashMap<>();
		headers.put("Cache-Control", "no-store");
		headers.put("Access-Control-Allow-Origin", STANDBY_ORIGIN);
		return new WebResourceResponse(guessMimeType(path), "UTF-8", 200, "OK", headers, in);
	}

	@Nullable
	private static InputStream openStandbyAsset(@NonNull Context ctx, @NonNull String assetPath) {
		Context base = PermataApplication.get();
		if (base != null) {
			try {
				AssetManager am = base.getAssets();
				if (am != null) return am.open(assetPath);
			} catch (IOException ignored) {
			}
		}
		try {
			AssetManager am = ctx.getAssets();
			if (am != null) return am.open(assetPath);
		} catch (IOException ex) {
			Log.w(ex, "StandbyBridge: asset not found: ", assetPath);
		}
		return null;
	}

	@NonNull
	private static WebResourceResponse makeTextResponse(int statusCode,
														@NonNull String reason,
														@NonNull String mimeType,
														@NonNull String body) {
		Map<String, String> headers = new HashMap<>();
		headers.put("Cache-Control", "no-store");
		return new WebResourceResponse(
				mimeType,
				"UTF-8",
				statusCode,
				reason,
				headers,
				new ByteArrayInputStream(body.getBytes(StandardCharsets.UTF_8))
		);
	}

	@NonNull
	private static String guessMimeType(@NonNull String path) {
		String p = path.toLowerCase(Locale.US);
		if (p.endsWith(".html") || p.endsWith(".htm")) return "text/html";
		if (p.endsWith(".css")) return "text/css";
		if (p.endsWith(".js") || p.endsWith(".mjs")) return "application/javascript";
		if (p.endsWith(".json")) return "application/json";
		if (p.endsWith(".svg")) return "image/svg+xml";
		if (p.endsWith(".png")) return "image/png";
		if (p.endsWith(".jpg") || p.endsWith(".jpeg")) return "image/jpeg";
		if (p.endsWith(".webp")) return "image/webp";
		if (p.endsWith(".woff2")) return "font/woff2";
		return "application/octet-stream";
	}

	// =========================================================================
	// CustomThemeManager -> Cockpit CSS Palette Synchronization
	// =========================================================================

	public static void applyCurrentPermataTheme(@NonNull PermataWebView webView,
												@Nullable MainActivityDelegate delegate) {
		if (!isStandbyUrl(webView.getUrl())) return;
		boolean auto = (delegate != null) ? delegate.isCarActivity() : webView.isCar();
		String json = buildPaletteJson(webView.getContext(), auto);
		if (json == null) return;
		String safeJson = json.replace("\u2028", "\\u2028").replace("\u2029", "\\u2029");
		webView.evaluateJavascript(
				"if(window.PermataTheme&&window.PermataTheme.applyAppTheme){window.PermataTheme.applyAppTheme(" +
						safeJson + ");}",
				null);
	}

	@Nullable
	public static String buildPaletteJson(@NonNull Context ctx, boolean auto) {
		try {
			CustomThemeManager.Palette p = CustomThemeManager.resolveEffectiveCustomPalette(auto);
			if (p == null) {
				int themeId = CustomThemeManager.resolveEffectiveThemeId(auto);
				p = CustomThemeManager.extractBuiltInPalette(ctx, themeId);
			}
			boolean isLight = p.isLightBackground();
			int cardBase = ColorUtils.blendARGB(p.surfaceMenu, p.windowBg, isLight ? 0.12f : 0.28f);
			int cardHover = ColorUtils.blendARGB(cardBase, p.accent, 0.10f);
			int accent2 = ColorUtils.blendARGB(p.accent, isLight ? p.primaryBars : p.barsIcons, 0.35f);
			int textMuted = ColorUtils.blendARGB(p.listSubtitle, p.windowBg, 0.35f);

			JSONObject o = new JSONObject();
			o.put("id", "permata_app");
			o.put("name", p.name);
			o.put("short", p.name);
			o.put("isLight", isLight);
			o.put("bg", CustomThemeManager.toHex(p.windowBg));
			o.put("card", toRgba(cardBase, isLight ? 0.88f : 0.84f));
			o.put("cardHover", toRgba(cardHover, 0.92f));
			o.put("elevated", toRgba(p.surfaceMenu, 0.95f));
			o.put("textPrimary", CustomThemeManager.toHex(p.listText));
			o.put("textSecondary", CustomThemeManager.toHex(p.listSubtitle));
			o.put("textMuted", CustomThemeManager.toHex(textMuted));
			o.put("accent", CustomThemeManager.toHex(p.accent));
			o.put("accent2", CustomThemeManager.toHex(accent2));
			o.put("g1", toRgba(p.accent, isLight ? 0.14f : 0.18f));
			o.put("g2", toRgba(p.primaryBars, isLight ? 0.16f : 0.22f));
			o.put("g3", toRgba(p.accent, 0.09f));
			o.put("soft", toRgba(p.accent, isLight ? 0.16f : 0.20f));
			o.put("border", toRgba(p.accent, 0.46f));
			o.put("glow", toRgba(p.accent, 0.28f));
			return o.toString();
		} catch (Exception ex) {
			Log.w(ex, "StandbyBridge: failed building theme palette JSON");
			return null;
		}
	}

	@NonNull
	private static String toRgba(@ColorInt int color, float alpha) {
		return String.format(Locale.US, "rgba(%d,%d,%d,%.2f)",
				Color.red(color), Color.green(color), Color.blue(color), alpha);
	}

	// =========================================================================
	// JavaScript Bridge Methods (Exposed as window.PermataStandbyBridge)
	// =========================================================================

	@JavascriptInterface
	public boolean isCarMode() {
		if (!isTrustedOrigin()) return false;
		PermataWebView wv = webViewRef.get();
		return wv != null && wv.isCar();
	}

	@JavascriptInterface
	public void openUrl(@Nullable String url) {
		if (!isTrustedOrigin() || url == null) return;
		final String trimmed = url.trim();
		if (trimmed.isEmpty()) return;

		Uri parsed;
		try {
			parsed = Uri.parse(trimmed);
		} catch (Exception ignored) {
			return;
		}
		String scheme = parsed.getScheme();
		if (!"http".equalsIgnoreCase(scheme) && !"https".equalsIgnoreCase(scheme)) {
			return;
		}

		PermataWebView wv = webViewRef.get();
		if (wv == null) return;
		wv.post(() -> {
			PermataWebView view = webViewRef.get();
			WebBrowserFragment frag = fragmentRef.get();
			if (view == null || frag == null || !isStandbyUrl(view.getUrl())) return;

			if (isStandbyUri(parsed)) {
				String p = parsed.getPath();
				String lowerPath = (p != null) ? p.toLowerCase(Locale.US) : "";
				if (lowerPath.startsWith("/iptv") || lowerPath.equals("/tv") || lowerPath.startsWith("/tv/")) {
					openNativeTabFallback(view.getContext(), "tv_fragment", "tv", "favorites", "favorites_fragment");
					return;
				}
				if (lowerPath.startsWith("/favorite") || lowerPath.startsWith("/favourite") || lowerPath.equals("/fav")) {
					openNativeTabFallback(view.getContext(), "favorites", "favorites_fragment", "favourites", "favourites_fragment");
					return;
				}
				if (lowerPath.startsWith("/folder")) {
					openNativeTabFallback(view.getContext(), "folders", "folders_fragment", "folder", "folder_fragment");
					return;
				}
				if (lowerPath.startsWith("/playlist")) {
					openNativeTabFallback(view.getContext(), "playlists", "playlists_fragment", "playlist", "playlist_fragment");
					return;
				}
				if (lowerPath.startsWith("/youtube") || lowerPath.equals("/yt")) {
					openNativeTabFallback(view.getContext(), "youtube", "youtube_fragment");
					return;
				}
				if (lowerPath.startsWith("/settings")) {
					openNativeTabFallback(view.getContext(), "settings", "settings_fragment");
					return;
				}
			}
			frag.loadUrl(trimmed);
		});
	}

	private static void openNativeTabFallback(@NonNull Context ctx, @NonNull String... idNames) {
		MainActivityDelegate.getActivityDelegate(ctx).onSuccess(a -> {
			String pkg = ctx.getPackageName();
			for (String name : idNames) {
				int resId = ctx.getResources().getIdentifier(name, "id", pkg);
				if (resId != 0) {
					try {
						a.showFragment(resId);
						return;
					} catch (Exception ignored) {
					}
				}
			}
			Log.w("StandbyBridge: no matching native fragment ID found for " + Arrays.toString(idNames));
		});
	}

	@JavascriptInterface
	@NonNull
	public String loadStateJson() {
		if (!isTrustedOrigin()) return "";
		String val = prefs.getString(KEY_STATE_JSON, "");
		return (val != null) ? val : "";
	}

	@JavascriptInterface
	public void saveStateJson(@Nullable String json) {
		if (!isTrustedOrigin() || json == null) return;
		if (json.length() > MAX_STATE_BYTES) return;
		prefs.edit().putString(KEY_STATE_JSON, json).apply();
	}

	@JavascriptInterface
	@NonNull
	public String getThemePaletteJson() {
		if (!isTrustedOrigin()) return "";
		PermataWebView wv = webViewRef.get();
		boolean auto = (wv != null) && wv.isCar();
		String json = buildPaletteJson(appCtx, auto);
		return (json != null) ? json : "";
	}

	@JavascriptInterface
	@NonNull
	public String getLocationJson() {
		if (!isTrustedOrigin()) return "";
		try {
			Location current = this.lastLocation;
			if (current == null) {
				boolean fine = hasPermission(Manifest.permission.ACCESS_FINE_LOCATION);
				boolean coarse = hasPermission(Manifest.permission.ACCESS_COARSE_LOCATION);
				if (!fine && !coarse) return "";
				LocationManager lm = (LocationManager) appCtx.getSystemService(Context.LOCATION_SERVICE);
				if (lm == null) return "";
				current = getBestLastKnownLocation(lm, fine);
			}
			if (current == null) return "";
			maybeReverseGeocode(current);
			return buildLocationJson(current);
		} catch (Exception ex) {
			Log.d(ex, "StandbyBridge: unable to read last-known location");
			return "";
		}
	}

	// =========================================================================
	// JavaScript Bridge: Local index.html Hot-Updater & Internal File Browser
	// =========================================================================

	@JavascriptInterface
	@NonNull
	public String getUpdaterInfoJson() {
		if (!isTrustedOrigin()) return "";
		try {
			reconcileOverrideAgainstBundled(appCtx);
			File ov = getOverrideFile(appCtx);
			boolean hasOverride = ov.isFile() && ov.length() > 0;
			ManifestInfo bundled = getBundledManifest(appCtx);

			JSONObject o = new JSONObject();
			o.put("bridgeApi", BRIDGE_API_VERSION);
			o.put("hasOverride", hasOverride);
			o.put("pendingReload", pendingStandbyReload);
			o.put("bundledVersion", (bundled != null && !bundled.htmlVersion.isEmpty()) ? bundled.htmlVersion : "built-in");
			o.put("overrideVersion", hasOverride ? prefs.getString(KEY_OVERRIDE_VERSION, "") : "");
			o.put("overrideNotes", hasOverride ? prefs.getString(KEY_OVERRIDE_NOTES, "") : "");
			o.put("overrideSourceName", hasOverride ? prefs.getString(KEY_OVERRIDE_SOURCE_NAME, "index.html") : "");
			o.put("overrideUpdatedMs", hasOverride ? prefs.getLong(KEY_OVERRIDE_UPDATED_MS, 0L) : 0L);
			o.put("overrideSizeBytes", hasOverride ? ov.length() : 0L);
			o.put("hasAllFilesAccess", hasAllFilesAccess());

			JSONArray quickPaths = new JSONArray();
			File dl = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS);
			if (dl != null) addQuickPath(quickPaths, "📥 Download", dl.getAbsolutePath());
			File docs = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOCUMENTS);
			if (docs != null) addQuickPath(quickPaths, "📄 Documents", docs.getAbsolutePath());
			File extRoot = Environment.getExternalStorageDirectory();
			if (extRoot != null) addQuickPath(quickPaths, "📱 Internal Storage", extRoot.getAbsolutePath());
			File appUpd = getAppUpdatesDir(appCtx);
			if (appUpd != null) addQuickPath(quickPaths, "📂 App Updates", appUpd.getAbsolutePath());

			o.put("quickPaths", quickPaths);
			o.put("appUpdatesPath", appUpd != null ? appUpd.getAbsolutePath() : "");
			o.put("defaultPath", dl != null && dl.exists() ? dl.getAbsolutePath()
					: (appUpd != null ? appUpd.getAbsolutePath() : ""));
			return o.toString();
		} catch (Exception ex) {
			Log.w(ex, "StandbyBridge: getUpdaterInfoJson failed");
			return "";
		}
	}

	private static void addQuickPath(@NonNull JSONArray arr, @NonNull String label, @NonNull String path) throws Exception {
		JSONObject item = new JSONObject();
		item.put("label", label);
		item.put("path", path);
		arr.put(item);
	}

	@JavascriptInterface
	@NonNull
	public String listLocalDirectory(@Nullable String dirPath) {
		if (!isTrustedOrigin()) return "";
		try {
			File dir;
			if (dirPath == null || dirPath.trim().isEmpty()) {
				File dl = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS);
				dir = (dl != null && dl.exists()) ? dl : getAppUpdatesDir(appCtx);
			} else {
				dir = new File(dirPath.trim());
			}
			JSONObject res = new JSONObject();
			if (dir == null || !isAllowedLocalFile(dir)) {
				res.put("ok", false);
				res.put("error", "Path is outside allowed local storage folders.");
				res.put("items", new JSONArray());
				return res.toString();
			}

			File canonDir = dir.getCanonicalFile();
			res.put("path", canonDir.getAbsolutePath());
			File parent = canonDir.getParentFile();
			res.put("parentPath", (parent != null && isAllowedLocalFile(parent)) ? parent.getAbsolutePath() : "");
			res.put("hasAllFilesAccess", hasAllFilesAccess());

			if (!canonDir.exists() || !canonDir.isDirectory()) {
				res.put("ok", false);
				res.put("error", "Folder does not exist: " + canonDir.getAbsolutePath());
				res.put("items", new JSONArray());
				return res.toString();
			}

			File[] children = canonDir.listFiles();
			if (children == null) {
				res.put("ok", false);
				res.put("error", "Cannot read folder (Android storage permission restricted). Try 'App Updates' folder or System Picker.");
				res.put("items", new JSONArray());
				return res.toString();
			}

			Arrays.sort(children, (a, b) -> {
				if (a.isDirectory() != b.isDirectory()) return a.isDirectory() ? -1 : 1;
				if (!a.isDirectory()) {
					int cmpTime = Long.compare(b.lastModified(), a.lastModified());
					if (cmpTime != 0) return cmpTime;
				}
				return a.getName().compareToIgnoreCase(b.getName());
			});

			SimpleDateFormat sdf = new SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US);
			JSONArray items = new JSONArray();
			for (File f : children) {
				String name = f.getName();
				if (name.startsWith(".")) continue;
				if (f.isDirectory()) {
					JSONObject it = new JSONObject();
					it.put("name", name);
					it.put("path", f.getAbsolutePath());
					it.put("isDir", true);
					it.put("size", 0);
					it.put("modified", sdf.format(new Date(f.lastModified())));
					items.put(it);
				} else {
					String lower = name.toLowerCase(Locale.US);
					if (lower.endsWith(".html") || lower.endsWith(".htm")) {
						JSONObject it = new JSONObject();
						it.put("name", name);
						it.put("path", f.getAbsolutePath());
						it.put("isDir", false);
						it.put("size", f.length());
						it.put("modified", sdf.format(new Date(f.lastModified())));
						items.put(it);
					}
				}
			}

			res.put("ok", true);
			res.put("items", items);
			return res.toString();
		} catch (Exception ex) {
			Log.w(ex, "StandbyBridge: listLocalDirectory failed");
			return "{\"ok\":false,\"error\":\"Unable to browse directory.\",\"items\":[]}";
		}
	}

	@JavascriptInterface
	@NonNull
	public String inspectUpdateFile(@Nullable String filePath) {
		if (!isTrustedOrigin()) return "";
		try {
			if (filePath == null || filePath.trim().isEmpty()) {
				return "{\"ok\":false,\"upgradable\":false,\"reason\":\"No file selected.\"}";
			}
			File file = new File(filePath.trim());
			if (!isAllowedLocalFile(file)) {
				return "{\"ok\":false,\"upgradable\":false,\"reason\":\"File path is outside allowed storage folders.\"}";
			}
			File canon = file.getCanonicalFile();
			if (!canon.isFile() || !canon.canRead()) {
				return "{\"ok\":false,\"upgradable\":false,\"reason\":\"File cannot be read.\"}";
			}
			String lower = canon.getName().toLowerCase(Locale.US);
			if (!lower.endsWith(".html") && !lower.endsWith(".htm")) {
				return "{\"ok\":false,\"upgradable\":false,\"reason\":\"Only .html files can be installed as Cockpit Standby updates.\"}";
			}
			long len = canon.length();
			if (len <= 0 || len > MAX_HTML_BYTES) {
				return "{\"ok\":false,\"upgradable\":false,\"reason\":\"HTML file is empty or exceeds the 2 MB size limit.\"}";
			}
			String html;
			try (InputStream in = new FileInputStream(canon)) {
				html = readStreamUtf8(in, MAX_HTML_BYTES);
			}
			if (html == null) {
				return "{\"ok\":false,\"upgradable\":false,\"reason\":\"Failed reading HTML file.\"}";
			}
			ManifestInfo info = parseAndValidateManifest(html);
			JSONObject res = buildValidationJson(info, canon.getName(), len);
			res.put("path", canon.getAbsolutePath());
			return res.toString();
		} catch (Exception ex) {
			Log.w(ex, "StandbyBridge: inspectUpdateFile failed");
			return "{\"ok\":false,\"upgradable\":false,\"reason\":\"Failed to inspect selected file.\"}";
		}
	}

	@JavascriptInterface
	@NonNull
	public String installUpdateFromPath(@Nullable String filePath, boolean reloadImmediately) {
		if (!isTrustedOrigin()) return "";
		try {
			if (filePath == null || filePath.trim().isEmpty()) {
				return "{\"installed\":false,\"reason\":\"No file path provided.\"}";
			}
			File file = new File(filePath.trim());
			if (!isAllowedLocalFile(file)) {
				return "{\"installed\":false,\"reason\":\"File path is outside allowed storage folders.\"}";
			}
			File canon = file.getCanonicalFile();
			if (!canon.isFile() || !canon.canRead()) {
				return "{\"installed\":false,\"reason\":\"File cannot be read.\"}";
			}
			long len = canon.length();
			if (len <= 0 || len > MAX_HTML_BYTES) {
				return "{\"installed\":false,\"reason\":\"HTML file is empty or exceeds 2 MB.\"}";
			}
			String html;
			try (InputStream in = new FileInputStream(canon)) {
				html = readStreamUtf8(in, MAX_HTML_BYTES);
			}
			if (html == null) {
				return "{\"installed\":false,\"reason\":\"Failed reading HTML file.\"}";
			}
			return validateAndInstallHtml(html, canon.getName(), reloadImmediately);
		} catch (Exception ex) {
			Log.e(ex, "StandbyBridge: installUpdateFromPath failed");
			return "{\"installed\":false,\"reason\":\"Unexpected error installing update.\"}";
		}
	}

	@JavascriptInterface
	@NonNull
	public String installUpdateFromContent(@Nullable String htmlContent,
										   @Nullable String sourceName,
										   boolean reloadImmediately) {
		if (!isTrustedOrigin()) return "";
		try {
			if (htmlContent == null || htmlContent.isEmpty()) {
				return "{\"installed\":false,\"reason\":\"Empty HTML content.\"}";
			}
			String name = (sourceName != null && !sourceName.trim().isEmpty()) ? sourceName.trim() : "index.html";
			return validateAndInstallHtml(htmlContent, name, reloadImmediately);
		} catch (Exception ex) {
			Log.e(ex, "StandbyBridge: installUpdateFromContent failed");
			return "{\"installed\":false,\"reason\":\"Unexpected error installing update.\"}";
		}
	}

	@NonNull
	private String validateAndInstallHtml(@NonNull String html,
										  @NonNull String sourceName,
										  boolean reloadImmediately) throws Exception {
		ManifestInfo info = parseAndValidateManifest(html);
		JSONObject res = buildValidationJson(info, sourceName, html.getBytes(StandardCharsets.UTF_8).length);
		if (!info.upgradable) {
			res.put("installed", false);
			return res.toString();
		}
		boolean written = writeOverrideAtomically(html, info, sourceName);
		if (!written) {
			res.put("installed", false);
			res.put("reason", "Could not save index.html into internal app storage.");
			return res.toString();
		}
		scheduleOrApplyReload(reloadImmediately);
		res.put("installed", true);
		res.put("reloadedImmediately", reloadImmediately);
		res.put("pendingReload", !reloadImmediately);
		return res.toString();
	}

	@JavascriptInterface
	@NonNull
	public String restoreBundledStandby(boolean reloadImmediately) {
		if (!isTrustedOrigin()) return "";
		try {
			clearOverrideFiles(appCtx);
			scheduleOrApplyReload(reloadImmediately);
			JSONObject o = new JSONObject();
			o.put("restored", true);
			o.put("reloadedImmediately", reloadImmediately);
			return o.toString();
		} catch (Exception ex) {
			Log.w(ex, "StandbyBridge: restoreBundledStandby failed");
			return "{\"restored\":false}";
		}
	}
}