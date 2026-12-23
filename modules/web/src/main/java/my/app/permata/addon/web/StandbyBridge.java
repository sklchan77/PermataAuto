package my.app.permata.addon.web;
// [PERMATA_VER] SB-v2.12 | 2026-12-23 | Add shared-WebView background media load yield hook (notifyBgMediaLoadYieldIfCockpitVisible) to eliminate TikTok/web clip-start audio stutter while Cockpit is foreground

import android.Manifest;
import android.content.BroadcastReceiver;
import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.os.BatteryManager;
import android.content.pm.PackageManager;
import android.content.res.AssetManager;
import android.graphics.Color;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.provider.MediaStore;
import android.view.View;
import android.webkit.JavascriptInterface;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;

import androidx.annotation.ColorInt;
import androidx.annotation.Keep;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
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
import java.io.OutputStream;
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
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import my.app.permata.PermataApplication;
import my.app.permata.ui.activity.CarSmartRenderEngine;
import my.app.permata.ui.activity.MainActivityDelegate;
import my.app.permata.ui.theme.CustomThemeManager;
import my.app.utils.log.Log;

/**
 * Origin-locked bridge, virtual-host asset server, lifecycle-aware 1 Hz GPS
 * telemetry streamer, and safe local index.html hot-updater for the Permata Auto
 * Cockpit Standby Homepage (https://permata.local/index.html).
 */
public final class StandbyBridge implements CockpitTelemetryEngine.TelemetryListener {
	public static final String MODULE_VER = "SB-v2.12";
	// -1 = unset, 0 = AA Host Light Mode, 1 = AA Host Dark Mode
	private static volatile int carHostNightMode = -1;
	@Nullable private static volatile WeakReference<StandbyBridge> activeCarBridgeRef;
	@Nullable private static volatile WeakReference<StandbyBridge> activeAnyBridgeRef;
	private static final long BG_MEDIA_YIELD_MIN_INTERVAL_MS = 250L;
	public static final String JS_NAME = "PermataStandbyBridge";
	public static final String STANDBY_HOST = "permata.local";
	public static final String STANDBY_ORIGIN = "https://" + STANDBY_HOST;
	public static final String STANDBY_URL = STANDBY_ORIGIN + "/index.html";

	/**
	 * Increment this integer whenever Java bridge APIs change in a way that newer
	 * index.html files depend on. Hot-updates declaring bridgeApi > BRIDGE_API_VERSION
	 * are automatically blocked with an APK-upgrade notice.
	 */
	public static final int BRIDGE_API_VERSION = 8;

	private static final String ASSET_PREFIX = "standby/";
	private static final String PREFS_NAME = "permata_standby_dashboard";
	private static final String KEY_STATE_JSON = "state_json";
	private static final String KEY_COCKPIT_FULLSCREEN = "cockpit_fullscreen_enabled";
	private static final String KEY_OVERRIDE_VERSION = "override_html_version";
	private static final String KEY_OVERRIDE_BRIDGE_API = "override_bridge_api";
	private static final String KEY_OVERRIDE_NOTES = "override_notes";
	private static final String KEY_OVERRIDE_UPDATED_MS = "override_updated_ms";
	private static final String KEY_OVERRIDE_SOURCE_NAME = "override_source_name";

	private static final String OVERRIDE_DIR_NAME = "standby_override";
	private static final String OVERRIDE_FILE_NAME = "index.html";
	private static final String APP_UPDATES_SUBDIR = "standby_updates";
	private static final String APP_PRESETS_SUBDIR = "cockpit_presets";
	private static final String PUBLIC_PRESETS_SUBDIR = "PermataCockpitPresets";

	private static final int MAX_STATE_BYTES = 256 * 1024;
	private static final int MAX_PRESET_JSON_BYTES = 512 * 1024; // 512 KB cap
	private static final int MAX_HTML_BYTES = 2 * 1024 * 1024; // 2 MB cap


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
	private static final String COCKPIT_VISIBILITY_JS_PREFIX =
			"(function(v,c){" +
			"try{" +
			"var id='permata-cockpit-pause-css';" +
			"var st=document.getElementById(id);" +
			"if(!st){" +
			"st=document.createElement('style');" +
			"st.id=id;" +
			"st.textContent='html.permata-cockpit-paused *,html.permata-cockpit-paused *::before,html.permata-cockpit-paused *::after{" +
			"animation-play-state:paused !important;transition:none !important;backdrop-filter:none !important;-webkit-backdrop-filter:none !important;}';" +
			"(document.head||document.documentElement).appendChild(st);" +
			"}" +
			"document.documentElement.classList.toggle('permata-cockpit-paused',!v);" +
			"if(window.PermataCockpit&&window.PermataCockpit.onVisibility){window.PermataCockpit.onVisibility(v);}" +
			"if(v&&c&&document.documentElement){" +
			"var r=document.documentElement;" +
			"r.style.opacity='0.999';" +
			"void r.offsetHeight;" +
			"if(window.requestAnimationFrame){window.requestAnimationFrame(function(){try{r.style.opacity='';window.dispatchEvent(new Event('resize'));}catch(ex){}});}" +
			"else{r.style.opacity='';}" +
			"}" +
			"return 'OK';" +
			"}catch(e){return 'ERR:'+String(e);}" +
			"})(";

	private static volatile boolean bundledReconciled;
	@Nullable
	private static volatile ManifestInfo cachedBundledManifest;

	private final Context appCtx;
	private final WeakReference<PermataWebView> webViewRef;
	private final WeakReference<WebBrowserFragment> fragmentRef;
	private final SharedPreferences prefs;
	private final Handler mainHandler = new Handler(Looper.getMainLooper());

	private final CockpitTelemetryEngine telemetryEngine;
	private final boolean carWebView;
	private volatile boolean standbyOriginActive;
	private volatile boolean pendingStandbyReload;
	private volatile Boolean sessionFullScreenOverride;
	private volatile boolean carAutoStartActive;
	private volatile boolean cockpitVisible;
	private int visibilitySeq;
	private int jsErrorLogCount;
	private int stutterLogCount;
	private long lastStutterLogMs;
	private long lastBgMediaYieldDispatchMs;
	private boolean bootTelemetryLogged;
	private static final long FAST_SENSOR_CAR_MIN_INTERVAL_MS = 100L; // 10 Hz max on Car VirtualDisplay
	private static final long FAST_SENSOR_PHONE_MIN_INTERVAL_MS = 66L; // 15 Hz max on Phone Mirror
	private static final long FAST_SENSOR_INFLIGHT_WATCHDOG_MS = 350L;
	private final Object fastSensorLock = new Object();
	@Nullable private String pendingFastSensorArgs;
	private boolean fastSensorInFlight;
	private boolean fastSensorDispatchScheduled;
	private long lastFastSensorDispatchMs;
	private final Runnable fastSensorDispatchRunnable = this::dispatchPendingFastSensors;
	private final Runnable fastSensorWatchdogRunnable = () -> {
		boolean hasMore;
		synchronized (fastSensorLock) {
			fastSensorInFlight = false;
			hasMore = (pendingFastSensorArgs != null);
		}
		if (hasMore && standbyOriginActive && cockpitVisible) {
			scheduleFastSensorDispatchLockedCheck();
		}
	};
	private boolean batteryReceiverRegistered;
	private final BroadcastReceiver batteryReceiver = new BroadcastReceiver() {
		@Override
		public void onReceive(Context context, Intent intent) {
			if (!standbyOriginActive || !cockpitVisible || intent == null) return;
			pushBatteryToWebView(buildBatteryJson(intent));
		}
	};

	public StandbyBridge(@NonNull Context ctx,
						 @NonNull PermataWebView webView,
						 @NonNull WebBrowserFragment fragment) {
		this.appCtx = ctx.getApplicationContext();
		this.webViewRef = new WeakReference<>(webView);
		this.fragmentRef = new WeakReference<>(fragment);
		this.prefs = appCtx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
		this.carWebView = webView.isCar();
		this.telemetryEngine = CockpitTelemetryEngine.getInstance(appCtx);
		this.telemetryEngine.attachListener(this, this.carWebView);
		WeakReference<StandbyBridge> selfRef = new WeakReference<>(this);
		activeAnyBridgeRef = selfRef;
		if (this.carWebView) {
			activeCarBridgeRef = selfRef;
		}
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
		if (active) {
			bootTelemetryLogged = false;
			jsErrorLogCount = 0;
			stutterLogCount = 0;
			lastStutterLogMs = 0L;
		}
		this.standbyOriginActive = active;
		// Option #3 Hybrid: Never stop app-scoped native GPS on navigation.
		// Only pause JS pushing when the Cockpit origin is not active.
		if (!active) {
			this.cockpitVisible = false;
			unregisterBatteryReceiver();
			telemetryEngine.setCockpitVisible(this, false, carWebView);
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
	// Option #3 Hybrid: Cockpit Visibility & Native Telemetry Synchronization
	// =========================================================================

	public void onCockpitVisibilityChanged(boolean visible) {
		onCockpitVisibilityChanged(visible, null);
	}

	public void onCockpitVisibilityChanged(boolean visible, @Nullable Runnable onHiddenComplete) {
		boolean prevVis = this.cockpitVisible;
		this.cockpitVisible = visible && standbyOriginActive;
		final int seq = ++this.visibilitySeq;
		telemetryEngine.setCockpitVisible(this, this.cockpitVisible, carWebView);

		final boolean isVis = this.cockpitVisible;
		if (isVis) {
			registerBatteryReceiver();
		} else {
			unregisterBatteryReceiver();
			clearPendingFastSensors();
		}
		if (prevVis != isVis) {
			Log.i("[" + MODULE_VER + "] StandbyBridge: Cockpit visibility -> " + isVis + " (car=" + carWebView + ")");
		}
		final PermataWebView wv = webViewRef.get();
		if (wv == null) {
			if (!isVis && onHiddenComplete != null) {
				mainHandler.post(onHiddenComplete);
			}
			return;
		}

		Runnable dispatch = () -> {
			if (this.visibilitySeq != seq) {
				if (!isVis && onHiddenComplete != null) onHiddenComplete.run();
				return;
			}
			PermataWebView view = webViewRef.get();
			if (view == null || (!standbyOriginActive && !isStandbyUrl(view.getUrl()))) {
				if (!isVis && onHiddenComplete != null) onHiddenComplete.run();
				return;
			}
			String js = COCKPIT_VISIBILITY_JS_PREFIX + (isVis ? "true" : "false") + "," + (carWebView ? "true" : "false") + ");";
			if (!isVis && onHiddenComplete != null) {
				final AtomicBoolean done = new AtomicBoolean(false);
				final Runnable finish = () -> {
					if (done.compareAndSet(false, true)) {
						onHiddenComplete.run();
					}
				};
				mainHandler.postDelayed(finish, 150L);
				view.evaluateJavascript(js, value -> {
					if (value != null && value.contains("ERR:")) {
						Log.w("[" + MODULE_VER + "] StandbyBridge: onVisibility(false) JS error: " + value);
					}
					mainHandler.removeCallbacks(finish);
					finish.run();
				});
			} else {
				view.evaluateJavascript(js, value -> {
					if (value != null && value.contains("ERR:")) {
						Log.w("[" + MODULE_VER + "] StandbyBridge: onVisibility(" + isVis + ") JS error: " + value);
					}
					if (isVis && this.visibilitySeq == seq) {
						PermataWebView cur = webViewRef.get();
						if (cur != null && cur.isAttachedToWindow()) {
							cur.invalidate();
							cur.postInvalidateOnAnimation();
						}
					}
				});
				if (isVis) {
					pushResumeHydrationBatch(view);
					if (carWebView) {
						// Light native surface repaint tick only (zero duplicate JSON snapshot / JS re-hydration)
						mainHandler.postDelayed(() -> {
							if (this.visibilitySeq == seq && this.cockpitVisible && this.standbyOriginActive) {
								PermataWebView cur = webViewRef.get();
								if (cur != null && cur.isAttachedToWindow()) {
									cur.invalidate();
									cur.postInvalidateOnAnimation();
								}
							}
						}, 180L);
					}
				}
			}
		};

		if (Looper.myLooper() == Looper.getMainLooper()) {
			dispatch.run();
		} else {
			mainHandler.post(dispatch);
		}
	}

	@NonNull
	private static String sanitizeJsonForJs(@Nullable String json) {
		if (json == null || json.isEmpty()) return "";
		return json.replace("\u2028", "\\u2028").replace("\u2029", "\\u2029");
	}

	private void pushResumeHydrationBatch(@NonNull PermataWebView view) {
		if (!standbyOriginActive || !cockpitVisible || !view.isAttachedToWindow()) return;
		String snap = sanitizeJsonForJs(telemetryEngine.buildTelemetrySnapshotJson());
		String fast = telemetryEngine.buildFastSensorArgs();
		String bat = sanitizeJsonForJs(buildBatteryJson(null));
		String sess = sanitizeJsonForJs(buildAppSessionStatusJson());
		StringBuilder sb = new StringBuilder(snap.length() + fast.length() + bat.length() + sess.length() + 260);
		sb.append("(function(){var c=window.PermataCockpit;if(!c)return;");
		if (!snap.isEmpty()) sb.append("if(c.onNativeSync)c.onNativeSync(").append(snap).append(");");
		if (!fast.isEmpty()) sb.append("if(c.onFastSensors)c.onFastSensors(").append(fast).append(");");
		if (!bat.isEmpty()) sb.append("if(c.onBatteryUpdate)c.onBatteryUpdate(").append(bat).append(");");
		if (!sess.isEmpty()) sb.append("if(c.onAppSessionStatus)c.onAppSessionStatus(").append(sess).append(");");
		sb.append("})();");
		view.evaluateJavascript(sb.toString(), null);
	}

	public void flushActiveTripOnly() {
		this.cockpitVisible = false;
		unregisterBatteryReceiver();
		telemetryEngine.setCockpitVisible(this, false, carWebView);
		telemetryEngine.flushActiveTripNow();
	}

	public void detachFromEngine() {
		this.cockpitVisible = false;
		WeakReference<StandbyBridge> cRef = activeCarBridgeRef;
		if (cRef != null && cRef.get() == this) activeCarBridgeRef = null;
		WeakReference<StandbyBridge> aRef = activeAnyBridgeRef;
		if (aRef != null && aRef.get() == this) activeAnyBridgeRef = null;
		unregisterBatteryReceiver();
		telemetryEngine.flushActiveTripNow();
		telemetryEngine.detachListener(this);
	}

	private synchronized void registerBatteryReceiver() {
		if (batteryReceiverRegistered) return;
		try {
			IntentFilter filter = new IntentFilter(Intent.ACTION_BATTERY_CHANGED);
			Intent sticky;
			if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
				sticky = appCtx.registerReceiver(batteryReceiver, filter, Context.RECEIVER_NOT_EXPORTED);
			} else {
				sticky = appCtx.registerReceiver(batteryReceiver, filter);
			}
			batteryReceiverRegistered = true;
			if (sticky != null && standbyOriginActive && cockpitVisible) {
				pushBatteryToWebView(buildBatteryJson(sticky));
			}
		} catch (Exception ex) {
			Log.d(ex, "StandbyBridge: registerBatteryReceiver skipped");
		}
	}

	private synchronized void unregisterBatteryReceiver() {
		if (!batteryReceiverRegistered) return;
		batteryReceiverRegistered = false;
		try {
			appCtx.unregisterReceiver(batteryReceiver);
		} catch (Exception ignored) {}
	}

	@NonNull
	private String buildBatteryJson(@Nullable Intent batteryIntent) {
		try {
			Intent bi = batteryIntent;
			if (bi == null) {
				bi = appCtx.registerReceiver(null, new IntentFilter(Intent.ACTION_BATTERY_CHANGED));
			}
			int levelRaw = (bi != null) ? bi.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) : -1;
			int scaleRaw = (bi != null) ? bi.getIntExtra(BatteryManager.EXTRA_SCALE, 100) : 100;
			int pct = (levelRaw >= 0 && scaleRaw > 0)
					? Math.max(0, Math.min(100, Math.round((levelRaw * 100f) / scaleRaw)))
					: -1;

			int statusCode = (bi != null)
					? bi.getIntExtra(BatteryManager.EXTRA_STATUS, BatteryManager.BATTERY_STATUS_UNKNOWN)
					: BatteryManager.BATTERY_STATUS_UNKNOWN;
			boolean isFull = (statusCode == BatteryManager.BATTERY_STATUS_FULL);
			boolean isCharging = (statusCode == BatteryManager.BATTERY_STATUS_CHARGING) || isFull;
			String statusStr;
			if (statusCode == BatteryManager.BATTERY_STATUS_CHARGING) statusStr = "charging";
			else if (statusCode == BatteryManager.BATTERY_STATUS_FULL) statusStr = "full";
			else if (statusCode == BatteryManager.BATTERY_STATUS_DISCHARGING) statusStr = "discharging";
			else if (statusCode == BatteryManager.BATTERY_STATUS_NOT_CHARGING) statusStr = "not_charging";
			else statusStr = "unknown";

			int pluggedCode = (bi != null) ? bi.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) : 0;
			String plugType;
			if ((pluggedCode & BatteryManager.BATTERY_PLUGGED_WIRELESS) != 0) plugType = "wireless";
			else if ((pluggedCode & BatteryManager.BATTERY_PLUGGED_USB) != 0) plugType = "usb";
			else if ((pluggedCode & BatteryManager.BATTERY_PLUGGED_AC) != 0) plugType = "ac";
			else if ((pluggedCode & 8) != 0) plugType = "dock";
			else plugType = "none";

			int tempTenths = (bi != null) ? bi.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, Integer.MIN_VALUE) : Integer.MIN_VALUE;
			double tempC = (tempTenths != Integer.MIN_VALUE && tempTenths > -500 && tempTenths < 1200)
					? Math.round(tempTenths) / 10.0
					: Double.NaN;

			int voltageMv = (bi != null) ? bi.getIntExtra(BatteryManager.EXTRA_VOLTAGE, -1) : -1;

			int healthCode = (bi != null)
					? bi.getIntExtra(BatteryManager.EXTRA_HEALTH, BatteryManager.BATTERY_HEALTH_UNKNOWN)
					: BatteryManager.BATTERY_HEALTH_UNKNOWN;
			String healthStr;
			if (healthCode == BatteryManager.BATTERY_HEALTH_GOOD) healthStr = "good";
			else if (healthCode == BatteryManager.BATTERY_HEALTH_OVERHEAT) healthStr = "overheat";
			else if (healthCode == BatteryManager.BATTERY_HEALTH_COLD) healthStr = "cold";
			else if (healthCode == BatteryManager.BATTERY_HEALTH_DEAD) healthStr = "dead";
			else if (healthCode == BatteryManager.BATTERY_HEALTH_OVER_VOLTAGE) healthStr = "over_voltage";
			else healthStr = "unknown";

			int currentMa = Integer.MIN_VALUE;
			try {
				BatteryManager bm = (BatteryManager) appCtx.getSystemService(Context.BATTERY_SERVICE);
				if (bm != null) {
					if (pct < 0) {
						int cap = bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY);
						if (cap >= 0 && cap <= 100) pct = cap;
					}
					int rawCurr = bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CURRENT_NOW);
					if (rawCurr != Integer.MIN_VALUE && rawCurr != 0) {
						// Normalize microamps vs milliamps across Android OEMs
						currentMa = (Math.abs(rawCurr) > 10_000) ? Math.round(rawCurr / 1000f) : rawCurr;
					}
				}
			} catch (Throwable ignored) {}

			JSONObject o = new JSONObject();
			o.put("isNative", true);
			o.put("level", pct);
			o.put("charging", isCharging);
			o.put("full", isFull);
			o.put("status", statusStr);
			o.put("plugType", plugType);
			if (!Double.isNaN(tempC)) o.put("tempC", tempC);
			if (voltageMv > 0) o.put("voltageMv", voltageMv);
			if (currentMa != Integer.MIN_VALUE) o.put("currentMa", currentMa);
			o.put("health", healthStr);
			o.put("ts", System.currentTimeMillis());
			return o.toString();
		} catch (Exception ex) {
			return "";
		}
	}

	private void pushBatteryToWebView(@NonNull String batteryJson) {
		if (batteryJson.isEmpty()) return;
		PermataWebView wv = webViewRef.get();
		if (wv == null || !standbyOriginActive || !cockpitVisible) return;
		final String safeJson = batteryJson.replace("\u2028", "\\u2028").replace("\u2029", "\\u2029");
		mainHandler.post(() -> {
			PermataWebView view = webViewRef.get();
			if (view == null || !standbyOriginActive || !cockpitVisible || !isStandbyUrl(view.getUrl())) return;
			view.evaluateJavascript(
					"if(window.PermataCockpit&&window.PermataCockpit.onBatteryUpdate){window.PermataCockpit.onBatteryUpdate("
							+ safeJson + ");}",
					null);
		});
	}

	@NonNull
	private String buildAppSessionStatusJson() {
		try {
			WebBrowserFragment frag = fragmentRef.get();
			boolean hasBgWeb = (frag != null) && frag.hasBackgroundWebPage();
			String webUrl = hasBgWeb ? WebBrowserFragment.getActiveBrowserUrl() : null;
			String webHost = WebBrowserFragment.normalizeHostFamily(webUrl);

			int crownCode = PermataApplication.getMediaCrown();
			String crownName = (crownCode == PermataApplication.CROWN_WEB) ? "WEB"
					: (crownCode == PermataApplication.CROWN_NATIVE ? "NATIVE" : "IPTV");

			boolean youtubeActive = false;
			boolean iptvActive = false;
			try {
				PermataWebView wvForCtx = webViewRef.get();
				Context actCtx = (wvForCtx != null) ? wvForCtx.getContext() : appCtx;
				MainActivityDelegate del = MainActivityDelegate.getActivityDelegate(actCtx).peek();
				if (del != null) {
					my.app.permata.media.service.MediaSessionCallback cb = del.getMediaSessionCallback();
					if (cb != null) {
						my.app.permata.media.engine.MediaEngine eng = cb.getEngine();
						if (eng != null && eng.getSource() != null) {
							String engCls = eng.getClass().getSimpleName();
							if (engCls.contains("Youtube")) {
								youtubeActive = true;
							} else if (cb.isPlaying()) {
								iptvActive = true;
							}
						}
					}
				}
			} catch (Throwable ignored) {}

			JSONObject o = new JSONObject();
			o.put("hasBackgroundWeb", hasBgWeb);
			o.put("webUrl", webUrl != null ? webUrl : "");
			o.put("webHost", webHost);
			o.put("mediaCrown", crownName);
			o.put("youtubeActive", youtubeActive);
			o.put("iptvActive", iptvActive);
			o.put("ts", System.currentTimeMillis());
			return o.toString();
		} catch (Exception ex) {
			return "";
		}
	}

	private void pushAppSessionStatusToWebView(@NonNull String statusJson) {
		if (statusJson.isEmpty()) return;
		PermataWebView wv = webViewRef.get();
		if (wv == null || !standbyOriginActive || !cockpitVisible) return;
		final String safeJson = statusJson.replace("\u2028", "\\u2028").replace("\u2029", "\\u2029");
		mainHandler.post(() -> {
			PermataWebView view = webViewRef.get();
			if (view == null || !standbyOriginActive || !cockpitVisible || !isStandbyUrl(view.getUrl())) return;
			view.evaluateJavascript(
					"if(window.PermataCockpit&&window.PermataCockpit.onAppSessionStatus){window.PermataCockpit.onAppSessionStatus("
							+ safeJson + ");}",
					null);
		});
	}

	public void startLocationUpdates() {
		if (!standbyOriginActive) return;
		onCockpitVisibilityChanged(true);
	}

	public void stopLocationUpdates() {
		stopLocationUpdates(null);
	}

	public void stopLocationUpdates(@Nullable Runnable onHiddenComplete) {
		// Option #3 Hybrid: Never stop native GPS when switching tabs or web pages;
		// flush active trip checkpoint and pause Cockpit JS/canvas pushing only.
		telemetryEngine.flushActiveTripNow();
		onCockpitVisibilityChanged(false, onHiddenComplete);
	}

	@Override
	public void onTelemetryUpdated(@NonNull String telemetryJson, boolean hasCompletedQueue) {
		if (!standbyOriginActive || !cockpitVisible) return;
		pushTelemetrySnapshotToWebView(telemetryJson);
	}

	@Override
	public void onFastSensorFrame(@NonNull String fastSensorArgs) {
		if (!standbyOriginActive || !cockpitVisible) return;
		pushFastSensorsToWebView(fastSensorArgs);
	}

	private void clearPendingFastSensors() {
		synchronized (fastSensorLock) {
			pendingFastSensorArgs = null;
			fastSensorInFlight = false;
			fastSensorDispatchScheduled = false;
		}
		mainHandler.removeCallbacks(fastSensorDispatchRunnable);
		mainHandler.removeCallbacks(fastSensorWatchdogRunnable);
	}

	private void scheduleFastSensorDispatchLockedCheck() {
		long delayMs;
		synchronized (fastSensorLock) {
			if (fastSensorInFlight || fastSensorDispatchScheduled || pendingFastSensorArgs == null) return;
			long minGap = carWebView ? FAST_SENSOR_CAR_MIN_INTERVAL_MS : FAST_SENSOR_PHONE_MIN_INTERVAL_MS;
			long elapsed = SystemClock.uptimeMillis() - lastFastSensorDispatchMs;
			delayMs = (lastFastSensorDispatchMs > 0L && elapsed < minGap) ? (minGap - elapsed) : 0L;
			fastSensorDispatchScheduled = true;
		}
		if (delayMs > 0L) {
			mainHandler.postDelayed(fastSensorDispatchRunnable, delayMs);
		} else {
			mainHandler.post(fastSensorDispatchRunnable);
		}
	}

	private void pushFastSensorsToWebView(@NonNull String fastSensorArgs) {
		PermataWebView wv = webViewRef.get();
		if (wv == null || !standbyOriginActive || !cockpitVisible) return;
		synchronized (fastSensorLock) {
			pendingFastSensorArgs = fastSensorArgs;
		}
		scheduleFastSensorDispatchLockedCheck();
	}

	private void dispatchPendingFastSensors() {
		final String args;
		synchronized (fastSensorLock) {
			fastSensorDispatchScheduled = false;
			if (fastSensorInFlight || pendingFastSensorArgs == null) return;
			if (!standbyOriginActive || !cockpitVisible) {
				pendingFastSensorArgs = null;
				return;
			}
			args = pendingFastSensorArgs;
			pendingFastSensorArgs = null;
			fastSensorInFlight = true;
			lastFastSensorDispatchMs = SystemClock.uptimeMillis();
		}
		PermataWebView view = webViewRef.get();
		if (view == null || !standbyOriginActive || !cockpitVisible || !isStandbyUrl(view.getUrl())) {
			clearPendingFastSensors();
			return;
		}
		mainHandler.removeCallbacks(fastSensorWatchdogRunnable);
		mainHandler.postDelayed(fastSensorWatchdogRunnable, FAST_SENSOR_INFLIGHT_WATCHDOG_MS);
		view.evaluateJavascript(
				"if(window.PermataCockpit&&window.PermataCockpit.onFastSensors){window.PermataCockpit.onFastSensors("
						+ args + ");}",
				value -> {
					mainHandler.removeCallbacks(fastSensorWatchdogRunnable);
					boolean hasMore;
					synchronized (fastSensorLock) {
						fastSensorInFlight = false;
						hasMore = (pendingFastSensorArgs != null);
					}
					if (hasMore && standbyOriginActive && cockpitVisible) {
						scheduleFastSensorDispatchLockedCheck();
					}
				});
	}

	private void pushTelemetrySnapshotToWebView(@NonNull String telemetryJson) {
		PermataWebView wv = webViewRef.get();
		if (wv == null || !standbyOriginActive) return;
		final String safeJson = telemetryJson.replace("\u2028", "\\u2028").replace("\u2029", "\\u2029");
		mainHandler.post(() -> {
			PermataWebView view = webViewRef.get();
			if (view == null || !standbyOriginActive || !isStandbyUrl(view.getUrl())) return;
			view.evaluateJavascript(
					"if(window.PermataCockpit&&window.PermataCockpit.onNativeSync){window.PermataCockpit.onNativeSync("
							+ safeJson + ");}else if(window.PermataLocation&&window.PermataLocation.onUpdate){window.PermataLocation.onUpdate("
							+ safeJson + ");}",
					null);
		});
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

	private boolean hasPermission(@NonNull String perm) {
		return ContextCompat.checkSelfPermission(appCtx, perm) == PackageManager.PERMISSION_GRANTED;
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

	@Keep
	public static void notifyBgMediaLoadYieldIfCockpitVisible(long durationMs) {
		WeakReference<StandbyBridge> cRef = activeCarBridgeRef;
		StandbyBridge bridge = (cRef != null) ? cRef.get() : null;
		if (bridge == null || !bridge.cockpitVisible || !bridge.standbyOriginActive) {
			WeakReference<StandbyBridge> aRef = activeAnyBridgeRef;
			bridge = (aRef != null) ? aRef.get() : null;
		}
		if (bridge != null && bridge.cockpitVisible && bridge.standbyOriginActive) {
			bridge.notifyBgMediaLoadYield(durationMs);
		}
	}

	@Keep
	public void notifyBgMediaLoadYield(long durationMs) {
		if (!standbyOriginActive || !cockpitVisible) return;
		final long clampedMs = Math.max(800L, Math.min(4000L, durationMs));
		final long nowUp = SystemClock.uptimeMillis();
		if (nowUp - lastBgMediaYieldDispatchMs < BG_MEDIA_YIELD_MIN_INTERVAL_MS) {
			return;
		}
		lastBgMediaYieldDispatchMs = nowUp;
		Runnable dispatch = () -> {
			if (!standbyOriginActive || !cockpitVisible) return;
			PermataWebView view = webViewRef.get();
			if (view == null || !view.isAttachedToWindow()) return;
			try {
				view.evaluateJavascript(
						"if(window.PermataCockpit&&window.PermataCockpit.onBgMediaLoadYield){" +
						"window.PermataCockpit.onBgMediaLoadYield(" + clampedMs + ");}",
						null);
			} catch (Exception ignored) {}
		};
		if (Looper.myLooper() == Looper.getMainLooper()) {
			dispatch.run();
		} else {
			mainHandler.post(dispatch);
		}
	}

	@Keep
	public static void setCarHostNightMode(boolean isDark) {
		carHostNightMode = isDark ? 1 : 0;
	}

	@Keep
	public static int getCarHostNightMode() {
		return carHostNightMode;
	}

	@Keep
	public static void applyCarNightMode(@Nullable PermataWebView webView, boolean isDark) {
		carHostNightMode = isDark ? 1 : 0;
		if (webView == null || !webView.isAttachedToWindow()) return;
		if (!isStandbyUrl(webView.getUrl())) return;
		boolean isLight = !isDark;
		webView.evaluateJavascript(
				"if(window.PermataTheme&&window.PermataTheme.applyCarHostUiMode){window.PermataTheme.applyCarHostUiMode("
						+ isLight + ");}",
				null);
	}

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
			if (auto && carHostNightMode != -1) {
				o.put("carHostIsLight", carHostNightMode == 0);
			}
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
				if (p != null) {
					String lp = p.toLowerCase(Locale.US);
					if (lp.startsWith("/iptv")) {
						openNativeTabFallback(view.getContext(), "tv_fragment", "favorites_fragment");
						return;
					}
					if (lp.startsWith("/favorites")) {
						openNativeTabFallback(view.getContext(), "favorites_fragment");
						return;
					}
					if (lp.startsWith("/folder")) {
						openNativeTabFallback(view.getContext(), "folders_fragment");
						return;
					}
					if (lp.startsWith("/playlist")) {
						openNativeTabFallback(view.getContext(), "playlists_fragment");
						return;
					}
				}
			}
			frag.openUrlSmart(trimmed);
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
	public String getCarHostUiMode() {
		if (!isTrustedOrigin()) return "unset";
		int mode = carHostNightMode;
		if (mode == 0) return "light";
		if (mode == 1) return "dark";
		return "unset";
	}

	@JavascriptInterface
	@NonNull
	public String getLocationJson() {
		if (!isTrustedOrigin()) return "";
		return telemetryEngine.buildTelemetrySnapshotJson();
	}

	@JavascriptInterface
	@NonNull
	public String getNativeTelemetryJson() {
		if (!isTrustedOrigin()) return "";
		return telemetryEngine.buildTelemetrySnapshotJson();
	}

	@JavascriptInterface
	@NonNull
	public String getBatteryJson() {
		if (!isTrustedOrigin()) return "";
		return buildBatteryJson(null);
	}

	@JavascriptInterface
	@NonNull
	public String consumeNativeCompletedTripsJson() {
		if (!isTrustedOrigin()) return "[]";
		return telemetryEngine.consumeCompletedTripsJson();
	}

	@JavascriptInterface
	@NonNull
	public String saveNativeTripNow() {
		if (!isTrustedOrigin()) return "";
		return telemetryEngine.saveTripManuallyNow();
	}

	@JavascriptInterface
	public void resetNativeTrip() {
		if (!isTrustedOrigin()) return;
		telemetryEngine.resetActiveTripNow();
	}

	@JavascriptInterface
	public boolean hasBackgroundWebPage() {
		if (!isTrustedOrigin()) return false;
		WebBrowserFragment frag = fragmentRef.get();
		return frag != null && frag.hasBackgroundWebPage();
	}

	@JavascriptInterface
	@NonNull
	public String getAppSessionStatusJson() {
		if (!isTrustedOrigin()) return "";
		return buildAppSessionStatusJson();
	}

	@JavascriptInterface
	public void resumeBackgroundWebPage() {
		if (!isTrustedOrigin()) return;
		PermataWebView wv = webViewRef.get();
		if (wv == null) return;
		wv.post(() -> {
			WebBrowserFragment frag = fragmentRef.get();
			if (frag != null) frag.resumeBackgroundWebPage();
		});
	}

	/**
	 * Cold-boot handshake called by index.html as soon as window.PermataCockpit is ready.
	 * Eliminates missed initial GPS/IMU packets during Android Auto cold startup.
	 */
	@JavascriptInterface
	public void logCockpitBoot(@Nullable String htmlVersion, int bootMs) {
		if (!isTrustedOrigin()) return;
		if (bootTelemetryLogged) return;
		bootTelemetryLogged = true;
		String ver = (htmlVersion != null && !htmlVersion.trim().isEmpty()) ? htmlVersion.trim() : "unknown";
		if (ver.length() > 24) ver = ver.substring(0, 24);
		boolean hasOv = getOverrideFile(appCtx).isFile();
		int safeBootMs = Math.max(0, Math.min(bootMs, 600_000));
		Log.i("[" + MODULE_VER + "] StandbyBridge: Cockpit Ready | htmlVer=" + ver
				+ ", src=" + (hasOv ? "override" : "bundled")
				+ ", bootMs=" + safeBootMs + ", car=" + carWebView);
	}

	@JavascriptInterface
	public void logJsError(@Nullable String message, @Nullable String source) {
		if (!isTrustedOrigin()) return;
		if (jsErrorLogCount >= 5) return;
		jsErrorLogCount++;
		String msg = (message != null) ? message.replace('\n', ' ').replace('\r', ' ').trim() : "unknown";
		if (msg.length() > 220) msg = msg.substring(0, 220);
		String src = (source != null) ? source.replace('\n', ' ').replace('\r', ' ').trim() : "";
		if (src.length() > 140) src = src.substring(0, 140);
		Log.w("[" + MODULE_VER + "] [COCKPIT_JS_ERR] " + msg + " | src=" + src + ", car=" + carWebView);
	}

	@JavascriptInterface
	public void logCockpitHealth(int activeSec, int parkedRaf, int driveRaf, int saveWrites) {
		if (!isTrustedOrigin()) return;
		if (activeSec < 30) return;
		Log.i("[" + MODULE_VER + "] [COCKPIT_HEALTH] active=" + activeSec
				+ "s, parkedRaf=" + Math.max(0, parkedRaf)
				+ ", driveRaf=" + Math.max(0, driveRaf)
				+ ", saveWrites=" + Math.max(0, saveWrites)
				+ ", car=" + carWebView);
	}

	@JavascriptInterface
	public void logCockpitHealthV2(int activeSec, int parkedRaf, int driveRaf, int saveWrites,
								   int jankFrames, int stalls, int maxFrameMs, int driveFps) {
		if (!isTrustedOrigin()) return;
		if (activeSec < 30) return;
		Log.i("[" + MODULE_VER + "] [COCKPIT_HEALTH] active=" + activeSec
				+ "s, parkedRaf=" + Math.max(0, parkedRaf)
				+ ", driveRaf=" + Math.max(0, driveRaf)
				+ ", driveFps=" + Math.max(0, Math.min(driveFps, 240))
				+ ", jank=" + Math.max(0, jankFrames)
				+ ", stalls=" + Math.max(0, stalls)
				+ ", maxFrameMs=" + Math.max(0, Math.min(maxFrameMs, 60_000))
				+ ", saveWrites=" + Math.max(0, saveWrites)
				+ ", car=" + carWebView);
	}

	@JavascriptInterface
	public void logCockpitStutter(int gapMs, int prevWorkMs, int speedKmh,
								  @Nullable String mode, @Nullable String modal, @Nullable String phase) {
		if (!isTrustedOrigin()) return;
		if (gapMs < 120 || stutterLogCount >= 20) return;
		long nowUp = SystemClock.uptimeMillis();
		if (lastStutterLogMs > 0L && (nowUp - lastStutterLogMs) < 12_000L) return;
		lastStutterLogMs = nowUp;
		stutterLogCount++;
		String safeMode = sanitizeLogToken(mode, "none", 24);
		String safeModal = sanitizeLogToken(modal, "none", 24);
		String safePhase = sanitizeLogToken(phase, "unknown", 36);
		Log.w("[" + MODULE_VER + "] [COCKPIT_STUTTER] gapMs=" + Math.min(gapMs, 60_000)
				+ ", prevWorkMs=" + Math.max(0, Math.min(prevWorkMs, 60_000))
				+ ", speed=" + Math.max(0, Math.min(speedKmh, 400))
				+ ", mode=" + safeMode
				+ ", modal=" + safeModal
				+ ", phase=" + safePhase
				+ ", car=" + carWebView);
	}

	@NonNull
	private static String sanitizeLogToken(@Nullable String raw, @NonNull String fallback, int maxLen) {
		if (raw == null) return fallback;
		String s = raw.replace('\n', ' ').replace('\r', ' ').trim();
		if (s.isEmpty()) return fallback;
		return (s.length() > maxLen) ? s.substring(0, maxLen) : s;
	}

	@JavascriptInterface
	public void onCockpitReady() {
		if (!isTrustedOrigin()) return;
		PermataWebView wv = webViewRef.get();
		if (wv == null) return;
		mainHandler.post(() -> {
			WebBrowserFragment frag = fragmentRef.get();
			PermataWebView view = webViewRef.get();
			boolean vis = (view != null && view.getVisibility() == View.VISIBLE)
					&& (frag == null || (frag.isShowingCockpit() && !frag.isHidden() && frag.isResumed()));
			if (vis) {
				onCockpitVisibilityChanged(true);
			} else if (frag != null) {
				frag.suspendCockpitWebViewIfHidden();
			} else {
				onCockpitVisibilityChanged(false);
			}
		});
	}

	@JavascriptInterface
	public void recalibrateImu() {
		if (!isTrustedOrigin()) return;
		telemetryEngine.recalibrateImu();
	}

	@JavascriptInterface
	public void setImuEnabled(boolean enabled) {
		if (!isTrustedOrigin()) return;
		telemetryEngine.setImuEnabled(enabled);
	}

	@JavascriptInterface
	public boolean isImuEnabled() {
		if (!isTrustedOrigin()) return false;
		return telemetryEngine.isImuEnabled();
	}

	@JavascriptInterface
	public void resetPerfTimer() {
		if (!isTrustedOrigin()) return;
		telemetryEngine.resetPerfTimer();
	}

	@JavascriptInterface
	public boolean isBurdenHudEnabled() {
		if (!isTrustedOrigin()) return false;
		return CarSmartRenderEngine.get().isBurdenHudEnabled(appCtx);
	}

	@JavascriptInterface
	public void setBurdenHudEnabled(boolean enabled) {
		if (!isTrustedOrigin()) return;
		CarSmartRenderEngine.get().setBurdenHudEnabled(appCtx, enabled);
	}

	@JavascriptInterface
	public String getBurdenHudConfig() {
		if (!isTrustedOrigin()) return "{}";
		return CarSmartRenderEngine.get().getBurdenHudConfigJson(appCtx);
	}

	@JavascriptInterface
	public void setBurdenHudConfig(String json) {
		if (!isTrustedOrigin()) return;
		CarSmartRenderEngine.get().setBurdenHudConfigJson(appCtx, json);
	}

	@JavascriptInterface
	public String resetBurdenHudConfig() {
		if (!isTrustedOrigin()) return "{}";
		return CarSmartRenderEngine.get().resetBurdenHudConfig(appCtx);
	}

	@JavascriptInterface
	public boolean isBurdenHudMoveMode() {
		if (!isTrustedOrigin()) return false;
		return CarSmartRenderEngine.get().isBurdenHudMoveMode();
	}

	@JavascriptInterface
	public void setBurdenHudMoveMode(boolean moveMode) {
		if (!isTrustedOrigin()) return;
		CarSmartRenderEngine.get().setBurdenHudMoveMode(appCtx, moveMode);
	}

	public boolean isCockpitFullScreenPref() {
		return prefs.getBoolean(KEY_COCKPIT_FULLSCREEN, false);
	}

	public void activateCarAutoStartFullScreen() {
		this.carAutoStartActive = true;
		this.sessionFullScreenOverride = Boolean.TRUE;
	}

	public boolean isEffectiveCockpitFullScreen() {
		Boolean ov = this.sessionFullScreenOverride;
		return (ov != null) ? ov : isCockpitFullScreenPref();
	}

	public void syncCockpitFullScreenToActivity(boolean cockpitInFront) {
		PermataWebView wv = webViewRef.get();
		if (wv == null) return;
		final boolean target = cockpitInFront && isEffectiveCockpitFullScreen();
		wv.post(() -> {
			PermataWebView view = webViewRef.get();
			if (view == null) return;
			MainActivityDelegate.getActivityDelegate(view.getContext())
					.onSuccess(a -> a.setCockpitFullScreen(target));
		});
	}

	@JavascriptInterface
	public void setCockpitFullScreen(boolean enabled) {
		if (!isTrustedOrigin()) return;
		this.sessionFullScreenOverride = Boolean.valueOf(enabled);
		if (!this.carAutoStartActive) {
			prefs.edit().putBoolean(KEY_COCKPIT_FULLSCREEN, enabled).apply();
		}
		PermataWebView wv = webViewRef.get();
		if (wv == null) return;
		wv.post(() -> {
			PermataWebView view = webViewRef.get();
			WebBrowserFragment frag = fragmentRef.get();
			if (view == null) return;
			boolean active = enabled && (frag == null || (frag.isShowingCockpit() && !frag.isHidden() && frag.isResumed()));
			MainActivityDelegate.getActivityDelegate(view.getContext())
					.onSuccess(a -> a.setCockpitFullScreen(active));
		});
	}

	@JavascriptInterface
	public boolean isCarAutoStartFullScreenActive() {
		if (!isTrustedOrigin()) return false;
		return carAutoStartActive && isEffectiveCockpitFullScreen();
	}

	@JavascriptInterface
	public boolean isCockpitFullScreen() {
		if (!isTrustedOrigin()) return false;
		return isEffectiveCockpitFullScreen();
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

	// =========================================================================
	// JavaScript Bridge: Physical File Save / Load for Master Cockpit Presets (.json)
	// =========================================================================

	@Nullable
	private static File getAppPresetsDir(@NonNull Context ctx) {
		Context app = ctx.getApplicationContext();
		File dir = app.getExternalFilesDir(APP_PRESETS_SUBDIR);
		if (dir != null && !dir.exists()) {
			//noinspection ResultOfMethodCallIgnored
			dir.mkdirs();
		}
		return dir;
	}

	@Nullable
	private static File getPublicPresetsDir() {
		try {
			File dl = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS);
			if (dl != null) return new File(dl, PUBLIC_PRESETS_SUBDIR);
		} catch (Exception ignored) {
		}
		return null;
	}

	@NonNull
	private static String sanitizePresetFileName(@Nullable String rawName) {
		String base = (rawName == null) ? "" : rawName.trim();
		if (base.isEmpty()) {
			SimpleDateFormat sdf = new SimpleDateFormat("yyyyMMdd_HHmm", Locale.US);
			base = "permata_master_presets_" + sdf.format(new Date());
		}
		base = base.replaceAll("[/\\\\:*?\"<>|]+", "_").replaceAll("\\s+", "_");
		while (base.startsWith(".")) base = base.substring(1);
		if (base.isEmpty()) base = "permata_master_presets";
		if (base.length() > 64) base = base.substring(0, 64);
		if (!base.toLowerCase(Locale.US).endsWith(".json")) {
			base = base + ".json";
		}
		return base;
	}

	private static boolean writeUtf8FileAtomically(@NonNull File target, @NonNull byte[] bytes) {
		File parent = target.getParentFile();
		if (parent != null && !parent.exists() && !parent.mkdirs()) {
			return false;
		}
		File tmp = new File(parent, target.getName() + ".tmp");
		try (FileOutputStream fos = new FileOutputStream(tmp)) {
			fos.write(bytes);
			fos.getFD().sync();
		} catch (Exception ex) {
			//noinspection ResultOfMethodCallIgnored
			tmp.delete();
			return false;
		}
		if (target.exists()) {
			//noinspection ResultOfMethodCallIgnored
			target.delete();
		}
		if (!tmp.renameTo(target)) {
			try (FileOutputStream fos = new FileOutputStream(target)) {
				fos.write(bytes);
				fos.getFD().sync();
			} catch (Exception ex2) {
				//noinspection ResultOfMethodCallIgnored
				tmp.delete();
				return false;
			}
			//noinspection ResultOfMethodCallIgnored
			tmp.delete();
		}
		return target.isFile() && target.length() > 0;
	}

	@Nullable
	private String savePresetViaMediaStoreDownloads(@NonNull String fileName, @NonNull byte[] bytes) {
		if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return null;
		try {
			ContentResolver resolver = appCtx.getContentResolver();
			ContentValues values = new ContentValues();
			values.put(MediaStore.Downloads.DISPLAY_NAME, fileName);
			values.put(MediaStore.Downloads.MIME_TYPE, "application/json");
			values.put(MediaStore.Downloads.RELATIVE_PATH,
					Environment.DIRECTORY_DOWNLOADS + "/" + PUBLIC_PRESETS_SUBDIR + "/");
			values.put(MediaStore.Downloads.IS_PENDING, 1);

			Uri uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values);
			if (uri == null) return null;
			try (OutputStream os = resolver.openOutputStream(uri, "w")) {
				if (os == null) {
					resolver.delete(uri, null, null);
					return null;
				}
				os.write(bytes);
				os.flush();
			}
			ContentValues done = new ContentValues();
			done.put(MediaStore.Downloads.IS_PENDING, 0);
			resolver.update(uri, done, null, null);
			return "Download/" + PUBLIC_PRESETS_SUBDIR + "/" + fileName;
		} catch (Exception ex) {
			Log.w(ex, "StandbyBridge: MediaStore Downloads preset save failed");
			return null;
		}
	}

	@JavascriptInterface
	@NonNull
	public String getPresetStorageInfoJson() {
		if (!isTrustedOrigin()) return "";
		try {
			File pubDir = getPublicPresetsDir();
			if (pubDir != null && !pubDir.exists()) {
				//noinspection ResultOfMethodCallIgnored
				pubDir.mkdirs();
			}
			File dl = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS);
			File docs = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOCUMENTS);
			File extRoot = Environment.getExternalStorageDirectory();
			File appPresets = getAppPresetsDir(appCtx);

			boolean pubReadable = (pubDir != null && pubDir.isDirectory() && pubDir.listFiles() != null);
			boolean dlReadable = (dl != null && dl.isDirectory() && dl.listFiles() != null);

			JSONObject o = new JSONObject();
			o.put("bridgeApi", BRIDGE_API_VERSION);
			o.put("hasAllFilesAccess", hasAllFilesAccess());
			o.put("publicDirPath", pubDir != null ? pubDir.getAbsolutePath() : "");
			o.put("publicReadable", pubReadable);
			o.put("appPresetsPath", appPresets != null ? appPresets.getAbsolutePath() : "");

			JSONArray quickPaths = new JSONArray();
			if (pubDir != null) addQuickPath(quickPaths, "★ Presets Folder", pubDir.getAbsolutePath());
			if (dl != null) addQuickPath(quickPaths, "📥 Download", dl.getAbsolutePath());
			if (appPresets != null) addQuickPath(quickPaths, "📂 App Presets", appPresets.getAbsolutePath());
			if (docs != null) addQuickPath(quickPaths, "📄 Documents", docs.getAbsolutePath());
			if (extRoot != null) addQuickPath(quickPaths, "📱 Internal Storage", extRoot.getAbsolutePath());
			o.put("quickPaths", quickPaths);

			String defPath;
			if (pubReadable) {
				defPath = pubDir.getAbsolutePath();
			} else if (dlReadable) {
				defPath = dl.getAbsolutePath();
			} else if (appPresets != null) {
				defPath = appPresets.getAbsolutePath();
			} else {
				defPath = "";
			}
			o.put("defaultPath", defPath);
			return o.toString();
		} catch (Exception ex) {
			Log.w(ex, "StandbyBridge: getPresetStorageInfoJson failed");
			return "";
		}
	}

	@JavascriptInterface
	@NonNull
	public String listPresetDirectory(@Nullable String dirPath) {
		if (!isTrustedOrigin()) return "";
		try {
			File dir;
			if (dirPath == null || dirPath.trim().isEmpty()) {
				File pubDir = getPublicPresetsDir();
				File dl = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS);
				if (pubDir != null && pubDir.isDirectory() && pubDir.listFiles() != null) {
					dir = pubDir;
				} else if (dl != null && dl.isDirectory() && dl.listFiles() != null) {
					dir = dl;
				} else {
					dir = getAppPresetsDir(appCtx);
				}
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
				res.put("error", "Folder does not exist yet: " + canonDir.getAbsolutePath());
				res.put("items", new JSONArray());
				return res.toString();
			}

			File[] children = canonDir.listFiles();
			if (children == null) {
				res.put("ok", false);
				res.put("error", "Cannot read folder (Android storage permission restricted). Use '📂 App Presets' or grant All Files Access.");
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
				} else if (name.toLowerCase(Locale.US).endsWith(".json")) {
					JSONObject it = new JSONObject();
					it.put("name", name);
					it.put("path", f.getAbsolutePath());
					it.put("isDir", false);
					it.put("size", f.length());
					it.put("modified", sdf.format(new Date(f.lastModified())));
					items.put(it);
				}
			}

			res.put("ok", true);
			res.put("items", items);
			return res.toString();
		} catch (Exception ex) {
			Log.w(ex, "StandbyBridge: listPresetDirectory failed");
			return "{\"ok\":false,\"error\":\"Unable to browse directory.\",\"items\":[]}";
		}
	}

	@JavascriptInterface
	@NonNull
	public String saveMasterPresetFile(@Nullable String dirPath,
									   @Nullable String fileName,
									   @Nullable String jsonContent) {
		if (!isTrustedOrigin()) return "";
		try {
			if (jsonContent == null || jsonContent.trim().isEmpty()) {
				return "{\"ok\":false,\"error\":\"Preset JSON content is empty.\"}";
			}
			byte[] bytes = jsonContent.getBytes(StandardCharsets.UTF_8);
			if (bytes.length > MAX_PRESET_JSON_BYTES) {
				return "{\"ok\":false,\"error\":\"Preset file exceeds the 512 KB limit.\"}";
			}
			new JSONObject(jsonContent);

			String safeName = sanitizePresetFileName(fileName);
			String primarySavedPath = "";
			String publicDisplayPath = "";
			String appMirrorPath = "";
			boolean usedMediaStore = false;

			File targetDir = null;
			if (dirPath != null && !dirPath.trim().isEmpty()) {
				File req = new File(dirPath.trim());
				if (isAllowedLocalFile(req)) targetDir = req;
			}
			if (targetDir == null) {
				targetDir = getPublicPresetsDir();
			}
			if (targetDir != null) {
				File directFile = new File(targetDir, safeName);
				if (isAllowedLocalFile(directFile) && writeUtf8FileAtomically(directFile, bytes)) {
					primarySavedPath = directFile.getCanonicalPath();
					publicDisplayPath = primarySavedPath;
				}
			}

			if (primarySavedPath.isEmpty()) {
				String msPath = savePresetViaMediaStoreDownloads(safeName, bytes);
				if (msPath != null) {
					usedMediaStore = true;
					publicDisplayPath = msPath;
					primarySavedPath = msPath;
				}
			}

			File appDir = getAppPresetsDir(appCtx);
			boolean needAppCopy = primarySavedPath.isEmpty() || usedMediaStore;
			if (appDir != null && needAppCopy) {
				File appFile = new File(appDir, safeName);
				if (writeUtf8FileAtomically(appFile, bytes)) {
					appMirrorPath = appFile.getCanonicalPath();
					if (primarySavedPath.isEmpty()) {
						primarySavedPath = appMirrorPath;
					}
				}
			}

			if (primarySavedPath.isEmpty()) {
				return "{\"ok\":false,\"error\":\"Could not write preset file to phone storage.\"}";
			}

			JSONObject res = new JSONObject();
			res.put("ok", true);
			res.put("fileName", safeName);
			res.put("savedPath", primarySavedPath);
			res.put("publicPath", publicDisplayPath);
			res.put("appMirrorPath", appMirrorPath);
			res.put("sizeBytes", bytes.length);
			res.put("usedMediaStore", usedMediaStore);
			Log.i("StandbyBridge: saved Master Cockpit Preset JSON -> " + primarySavedPath + " (" + bytes.length + " bytes)");
			return res.toString();
		} catch (Exception ex) {
			Log.e(ex, "StandbyBridge: saveMasterPresetFile failed");
			return "{\"ok\":false,\"error\":\"Failed to save preset file: " +
					String.valueOf(ex.getMessage()).replace("\"", "'") + "\"}";
		}
	}

	@JavascriptInterface
	@NonNull
	public String readMasterPresetFile(@Nullable String filePath) {
		if (!isTrustedOrigin()) return "";
		try {
			if (filePath == null || filePath.trim().isEmpty()) {
				return "{\"ok\":false,\"error\":\"No file selected.\"}";
			}
			File file = new File(filePath.trim());
			if (!isAllowedLocalFile(file)) {
				return "{\"ok\":false,\"error\":\"File path is outside allowed storage folders.\"}";
			}
			File canon = file.getCanonicalFile();
			if (!canon.isFile() || !canon.canRead()) {
				return "{\"ok\":false,\"error\":\"File cannot be read.\"}";
			}
			if (!canon.getName().toLowerCase(Locale.US).endsWith(".json")) {
				return "{\"ok\":false,\"error\":\"Only .json preset files can be loaded.\"}";
			}
			long len = canon.length();
			if (len <= 0 || len > MAX_PRESET_JSON_BYTES) {
				return "{\"ok\":false,\"error\":\"Preset file is empty or exceeds the 512 KB limit.\"}";
			}
			String content;
			try (InputStream in = new FileInputStream(canon)) {
				content = readStreamUtf8(in, MAX_PRESET_JSON_BYTES);
			}
			if (content == null || content.trim().isEmpty()) {
				return "{\"ok\":false,\"error\":\"Failed reading preset file.\"}";
			}
			JSONObject res = new JSONObject();
			res.put("ok", true);
			res.put("fileName", canon.getName());
			res.put("path", canon.getAbsolutePath());
			res.put("sizeBytes", len);
			res.put("content", content);
			return res.toString();
		} catch (Exception ex) {
			Log.w(ex, "StandbyBridge: readMasterPresetFile failed");
			return "{\"ok\":false,\"error\":\"Failed to load preset file.\"}";
		}
	}

	@JavascriptInterface
	@NonNull
	public String deleteMasterPresetFile(@Nullable String filePath) {
		if (!isTrustedOrigin()) return "";
		try {
			if (filePath == null || filePath.trim().isEmpty()) {
				return "{\"ok\":false,\"error\":\"No file specified.\"}";
			}
			File file = new File(filePath.trim());
			if (!isAllowedLocalFile(file)) {
				return "{\"ok\":false,\"error\":\"File path is outside allowed storage folders.\"}";
			}
			File canon = file.getCanonicalFile();
			if (!canon.isFile() || !canon.getName().toLowerCase(Locale.US).endsWith(".json")) {
				return "{\"ok\":false,\"error\":\"Only .json preset files can be deleted here.\"}";
			}
			boolean deleted = canon.delete();
			JSONObject res = new JSONObject();
			res.put("ok", deleted);
			res.put("fileName", canon.getName());
			if (!deleted) res.put("error", "Android denied deleting this file.");
			return res.toString();
		} catch (Exception ex) {
			Log.w(ex, "StandbyBridge: deleteMasterPresetFile failed");
			return "{\"ok\":false,\"error\":\"Failed to delete preset file.\"}";
		}
	}
}