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

import org.json.JSONObject;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.lang.ref.WeakReference;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TimeZone;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import my.app.permata.PermataApplication;
import my.app.permata.ui.activity.MainActivityDelegate;
import my.app.permata.ui.theme.CustomThemeManager;
import my.app.utils.log.Log;

/**
 * Origin-locked bridge, virtual-host asset server, and lifecycle-aware 1 Hz GPS
 * telemetry streamer for the Permata Auto Cockpit Standby Homepage
 * (https://permata.local/index.html).
 */
public final class StandbyBridge {
	public static final String JS_NAME = "PermataStandbyBridge";
	public static final String STANDBY_HOST = "permata.local";
	public static final String STANDBY_ORIGIN = "https://" + STANDBY_HOST;
	public static final String STANDBY_URL = STANDBY_ORIGIN + "/index.html";

	private static final String ASSET_PREFIX = "standby/";
	private static final String PREFS_NAME = "permata_standby_dashboard";
	private static final String KEY_STATE_JSON = "state_json";
	private static final int MAX_STATE_BYTES = 256 * 1024;

	private static final long GPS_UPDATE_INTERVAL_MS = 1000L;
	private static final float GPS_MIN_DISTANCE_M = 0f;
	private static final long GEOCODE_MIN_INTERVAL_MS = 60_000L;
	private static final float GEOCODE_MIN_DISTANCE_M = 3_000f;

	private static final ExecutorService GEOCODE_EXECUTOR = Executors.newSingleThreadExecutor(r -> {
		Thread t = new Thread(r, "PermataStandbyGeocode");
		t.setDaemon(true);
		return t;
	});

	private final Context appCtx;
	private final WeakReference<PermataWebView> webViewRef;
	private final WeakReference<WebBrowserFragment> fragmentRef;
	private final SharedPreferences prefs;

	private volatile boolean standbyOriginActive;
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
		// Prefer recent GPS fix over noisier network fix within 4 seconds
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

	/**
	 * Isolated helper class so API 28-32 runtimes never load Geocoder.GeocodeListener.
	 */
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
	// Virtual HTTPS Asset Interceptor (https://permata.local/* -> assets/standby/*)
	// =========================================================================

	@NonNull
	public static WebResourceResponse interceptRequest(@NonNull Context ctx,
													   @NonNull WebResourceRequest request) {
		Uri uri = request.getUrl();
		String path = (uri != null) ? uri.getPath() : null;
		if (path == null || path.isEmpty() || "/".equals(path)) {
			path = "index.html";
		} else {
			while (path.startsWith("/")) path = path.substring(1);
			if (path.isEmpty()) path = "index.html";
		}

		// Block path traversal
		if (path.contains("..") || path.contains("\\")) {
			return makeTextResponse(403, "Forbidden", "text/plain", "Forbidden");
		}

		String assetPath = ASSET_PREFIX + path;
		InputStream in = openStandbyAsset(ctx, assetPath);
		if (in == null && "index.html".equals(path)) {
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
		// Prefer base application AssetManager first (avoids SplitCompat dynamic module asset quirks)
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
				if (p != null && p.toLowerCase(Locale.US).startsWith("/iptv")) {
					openNativeTabFallback(view.getContext(), "tv_fragment", "favorites_fragment");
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
}
