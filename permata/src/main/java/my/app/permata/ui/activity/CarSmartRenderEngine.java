package my.app.permata.ui.activity;
// [PERMATA_VER] CSRE-v3.9 | 2026-12-20 | Raise ViewRootImpl layout-stall confirmation from 3 to 5 frames during the first 1500ms after onCarResume()/attach() so benign Coolwalk resume frames that self-clear natively no longer emit false stall warnings

import android.app.ActivityManager;
import android.content.ComponentCallbacks2;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.content.res.Configuration;
import android.os.Debug;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.BatteryManager;
import android.os.Build;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Looper;
import android.os.PowerManager;
import android.os.Process;
import android.os.SystemClock;
import android.text.SpannableString;
import android.text.Spanned;
import android.text.style.ForegroundColorSpan;
import android.util.TypedValue;
import android.view.Choreographer;
import android.view.Display;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.Surface;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewParent;
import android.view.ViewTreeObserver;
import android.view.Window;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.widget.TextView;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import java.lang.ref.WeakReference;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;

import my.app.permata.R;
import my.app.utils.log.Log;

/**
 * Dedicated Android Auto Smart Rendering Engine for Permata Auto.
 *
 * Governs Car IHU projection responsiveness through 5 coordinated subsystems:
 * 1. Adaptive 4-State Render Profile (TOUCH_BOOST, VIDEO_PLAYBACK, COCKPIT_LIVE, IDLE_STATIC)
 * 2. On-demand Choreographer Frame-Pacer & Jank Shield (0% CPU when idle)
 * 3. Frame-Budgeted Deferred UI Work Queue (deduplicated, 8ms VSync budget)
 * 4. Predictive Subtree-Targeted Layout & Auto-Healing ViewRootImpl Unstick Engine
 * 5. API 29+ Thermal Governor protecting video framerate & touch latency on long drives
 */
public final class CarSmartRenderEngine {
	public static final String MODULE_VER = "CSRE-v3.9";

	public interface MemoryPressureListener {
		void onCarMemoryPressure(int level, long availMemMb, @NonNull String source);
	}
	public enum RenderProfile {
		TOUCH_BOOST,
		VIDEO_PLAYBACK,
		COCKPIT_LIVE,
		IDLE_STATIC
	}

	private static final long TOUCH_BOOST_DURATION_MS = 650L;
	private static final long TOUCH_REARM_MIN_MS = 110L;
	private static final long IDLE_TRANSITION_MS = 4_000L;
	private static final long THERMAL_POLL_INTERVAL_MS = 15_000L;

	private static final long WATCHDOG_TOUCH_MS = 250L;
	private static final long WATCHDOG_COCKPIT_MS = 1_000L;
	private static final long WATCHDOG_VIDEO_MS = 3_000L;
	private static final long WATCHDOG_IDLE_MS = 4_000L;

	private static final long PREDRAW_DEEP_SCAN_NORMAL_MS = 250L;
	private static final long PREDRAW_DEEP_SCAN_VIDEO_MS = 420L;
	private static final int PUMP_IDLE_CLEAN_FRAMES = 6;
	private static final int STALL_RECOVERY_CLEAN_FRAMES = 12;

	private static final long FRAME_BUDGET_DEFERRED_NS = 8_000_000L;
	private static final double MIN_JANK_FRAME_MS = 25.0;
	private static final int JANK_SHIELD_TRIGGER_COUNT = 4;
	private static final long JANK_SHIELD_DURATION_MS = 6_000L;
	private static final int PACER_IDLE_STOP_FRAMES = 22;

	private static final CarSmartRenderEngine INSTANCE = new CarSmartRenderEngine();

	private final Handler mainHandler = new Handler(Looper.getMainLooper());
	private final LinkedHashMap<String, Runnable> deferredQueue = new LinkedHashMap<>();

	@Nullable private WeakReference<Context> appCtxRef;
	@Nullable private WeakReference<View> decorRef;
	@Nullable private ViewTreeObserver.OnPreDrawListener preDrawListener;

	private final Set<String> activeVideoSources = new HashSet<>();
	private boolean attached;
	private boolean resumed;
	private boolean videoPlaybackActive;
	private boolean cockpitVisible;
	private RenderProfile profile = RenderProfile.IDLE_STATIC;

	// Touch boost & idle tracking
	private long touchBoostUntilMs;
	private long lastTouchNotifyMs;
	private long lastActivityMs;

	// Burden & Touch-Lag HUD + Auto-Spike Telemetry (Option 3)
	private static final String BURDEN_PREFS_NAME = "permata_standby_dashboard";
	private static final String KEY_BURDEN_HUD_ENABLED = "car_burden_hud_enabled";
	private static final String KEY_BURDEN_HUD_CONFIG = "car_burden_hud_config_json";
	private static final long TOUCH_LAG_SPIKE_LOG_MS = 100L;
	private static final long BURDEN_SPIKE_LOG_COOLDOWN_MS = 5_000L;
	private static final long BURDEN_HUD_MIN_REDRAW_MS = 500L;
	private static final long HUD_POLL_INTERVAL_MS = 3_000L;
	private static final long THERMAL_HEADROOM_INTERVAL_MS = 15_000L;
	private static final long TOUCH_PEAK_HOLD_MS = 3_000L;
	private static final long HUD_MOVE_AUTOLOCK_MS = 10_000L;

	public static final class BurdenHudConfig {
		public String layoutMode = "row1"; // row1 | row2 | stack
		public String sepStyle = "pipe";   // pipe | dot | space
		public boolean showDot = true;
		public boolean showFps = true;
		public boolean showMs = true;
		public boolean showCpu = true;
		public boolean showHeap = true;
		public boolean showTemp = true;
		public boolean showCurr = true;

		public String fontFamily = "monospace"; // monospace | sans | sans_condensed | serif
		public String fontStyle = "bold";       // normal | bold | italic | bold_italic
		public float fontSizeDp = 8.8f;         // 7.0..15.0
		public float letterSpacing = 0.0f;      // -0.04..0.15
		public String textColor = "#F1F5F9";
		public boolean textShadow = false;

		public String bgColor = "#0B111E";
		public String bgColor2 = "";
		public int bgAlpha = 80;                // 0..100
		public float cornerRadiusDp = 12.0f;    // 0..24
		public float borderWidthDp = 1.2f;      // 0..3.0
		public String borderMode = "auto";      // auto | custom
		public String borderColor = "#38BDF8";
		public String dividerColor = "#94A3B8";
		public int padHDp = 7;                  // 2..18
		public int padVDp = 4;                  // 2..12

		public String posPreset = "top_right";  // top_left | top_center | top_right | bottom_left | bottom_center | bottom_right | custom
		public float posX = 1.0f;               // 0..1 normalized travel
		public float posY = 0.0f;               // 0..1 normalized travel
		public int marginX = 10;                // 0..48 dp
		public int marginY = 8;                 // 0..48 dp

		@NonNull
		public BurdenHudConfig copy() {
			BurdenHudConfig c = new BurdenHudConfig();
			c.layoutMode = layoutMode;
			c.sepStyle = sepStyle;
			c.showDot = showDot;
			c.showFps = showFps;
			c.showMs = showMs;
			c.showCpu = showCpu;
			c.showHeap = showHeap;
			c.showTemp = showTemp;
			c.showCurr = showCurr;
			c.fontFamily = fontFamily;
			c.fontStyle = fontStyle;
			c.fontSizeDp = fontSizeDp;
			c.letterSpacing = letterSpacing;
			c.textColor = textColor;
			c.textShadow = textShadow;
			c.bgColor = bgColor;
			c.bgColor2 = bgColor2;
			c.bgAlpha = bgAlpha;
			c.cornerRadiusDp = cornerRadiusDp;
			c.borderWidthDp = borderWidthDp;
			c.borderMode = borderMode;
			c.borderColor = borderColor;
			c.dividerColor = dividerColor;
			c.padHDp = padHDp;
			c.padVDp = padVDp;
			c.posPreset = posPreset;
			c.posX = posX;
			c.posY = posY;
			c.marginX = marginX;
			c.marginY = marginY;
			return c;
		}

		@NonNull
		public JSONObject toJsonObject(boolean includeRuntime, boolean enabled, boolean moveMode) {
			JSONObject o = new JSONObject();
			try {
				if (includeRuntime) {
					o.put("enabled", enabled);
					o.put("moveMode", moveMode);
				}
				o.put("layoutMode", layoutMode);
				o.put("sepStyle", sepStyle);
				o.put("showDot", showDot);
				o.put("showFps", showFps);
				o.put("showMs", showMs);
				o.put("showCpu", showCpu);
				o.put("showHeap", showHeap);
				o.put("showTemp", showTemp);
				o.put("showCurr", showCurr);
				o.put("fontFamily", fontFamily);
				o.put("fontStyle", fontStyle);
				o.put("fontSizeDp", Math.round(fontSizeDp * 10f) / 10.0);
				o.put("letterSpacing", Math.round(letterSpacing * 100f) / 100.0);
				o.put("textColor", textColor);
				o.put("textShadow", textShadow);
				o.put("bgColor", bgColor);
				o.put("bgColor2", bgColor2);
				o.put("bgAlpha", bgAlpha);
				o.put("cornerRadiusDp", Math.round(cornerRadiusDp * 10f) / 10.0);
				o.put("borderWidthDp", Math.round(borderWidthDp * 10f) / 10.0);
				o.put("borderMode", borderMode);
				o.put("borderColor", borderColor);
				o.put("dividerColor", dividerColor);
				o.put("padHDp", padHDp);
				o.put("padVDp", padVDp);
				o.put("posPreset", posPreset);
				o.put("posX", Math.round(posX * 1000f) / 1000.0);
				o.put("posY", Math.round(posY * 1000f) / 1000.0);
				o.put("marginX", marginX);
				o.put("marginY", marginY);
			} catch (Throwable ignored) {}
			return o;
		}

		@NonNull
		public static BurdenHudConfig mergeFromJson(@Nullable BurdenHudConfig base, @Nullable String raw) {
			BurdenHudConfig c = (base != null) ? base.copy() : new BurdenHudConfig();
			if (raw == null || raw.trim().isEmpty()) return c;
			try {
				JSONObject o = new JSONObject(raw);
				if (o.has("layoutMode")) {
					String lm = o.optString("layoutMode", c.layoutMode);
					if ("row1".equals(lm) || "row2".equals(lm) || "stack".equals(lm)) c.layoutMode = lm;
				}
				if (o.has("sepStyle")) {
					String sp = o.optString("sepStyle", c.sepStyle);
					if ("pipe".equals(sp) || "dot".equals(sp) || "space".equals(sp)) c.sepStyle = sp;
				}
				if (o.has("showDot")) c.showDot = o.optBoolean("showDot", c.showDot);
				if (o.has("showFps")) c.showFps = o.optBoolean("showFps", c.showFps);
				if (o.has("showMs")) c.showMs = o.optBoolean("showMs", c.showMs);
				if (o.has("showCpu")) c.showCpu = o.optBoolean("showCpu", c.showCpu);
				if (o.has("showHeap")) c.showHeap = o.optBoolean("showHeap", c.showHeap);
				if (o.has("showTemp")) c.showTemp = o.optBoolean("showTemp", c.showTemp);
				if (o.has("showCurr")) c.showCurr = o.optBoolean("showCurr", c.showCurr);
				if (!c.showFps && !c.showMs && !c.showCpu && !c.showHeap && !c.showTemp && !c.showCurr) {
					c.showFps = true;
				}
				if (o.has("fontFamily")) {
					String ff = o.optString("fontFamily", c.fontFamily);
					if ("monospace".equals(ff) || "sans".equals(ff) || "sans_condensed".equals(ff) || "serif".equals(ff)) {
						c.fontFamily = ff;
					}
				}
				if (o.has("fontStyle")) {
					String fs = o.optString("fontStyle", c.fontStyle);
					if ("normal".equals(fs) || "bold".equals(fs) || "italic".equals(fs) || "bold_italic".equals(fs)) {
						c.fontStyle = fs;
					}
				}
				if (o.has("fontSizeDp")) {
					c.fontSizeDp = Math.max(7.0f, Math.min(15.0f, (float) o.optDouble("fontSizeDp", c.fontSizeDp)));
				}
				if (o.has("letterSpacing")) {
					c.letterSpacing = Math.max(-0.04f, Math.min(0.15f, (float) o.optDouble("letterSpacing", c.letterSpacing)));
				}
				if (o.has("textColor")) c.textColor = sanitizeHexColor(o.optString("textColor", c.textColor), c.textColor);
				if (o.has("textShadow")) c.textShadow = o.optBoolean("textShadow", c.textShadow);
				if (o.has("bgColor")) c.bgColor = sanitizeHexColor(o.optString("bgColor", c.bgColor), c.bgColor);
				if (o.has("bgColor2")) {
					String g2 = o.optString("bgColor2", "").trim();
					c.bgColor2 = g2.isEmpty() ? "" : sanitizeHexColor(g2, "");
				}
				if (o.has("bgAlpha")) c.bgAlpha = Math.max(0, Math.min(100, o.optInt("bgAlpha", c.bgAlpha)));
				if (o.has("cornerRadiusDp")) {
					c.cornerRadiusDp = Math.max(0f, Math.min(24f, (float) o.optDouble("cornerRadiusDp", c.cornerRadiusDp)));
				}
				if (o.has("borderWidthDp")) {
					c.borderWidthDp = Math.max(0f, Math.min(3.0f, (float) o.optDouble("borderWidthDp", c.borderWidthDp)));
				}
				if (o.has("borderMode")) {
					String bm = o.optString("borderMode", c.borderMode);
					if ("auto".equals(bm) || "custom".equals(bm)) c.borderMode = bm;
				}
				if (o.has("borderColor")) c.borderColor = sanitizeHexColor(o.optString("borderColor", c.borderColor), c.borderColor);
				if (o.has("dividerColor")) c.dividerColor = sanitizeHexColor(o.optString("dividerColor", c.dividerColor), c.dividerColor);
				if (o.has("padHDp")) c.padHDp = Math.max(2, Math.min(18, o.optInt("padHDp", c.padHDp)));
				if (o.has("padVDp")) c.padVDp = Math.max(2, Math.min(12, o.optInt("padVDp", c.padVDp)));
				if (o.has("posPreset")) {
					String pp = o.optString("posPreset", c.posPreset);
					if ("top_left".equals(pp) || "top_center".equals(pp) || "top_right".equals(pp)
							|| "bottom_left".equals(pp) || "bottom_center".equals(pp) || "bottom_right".equals(pp)
							|| "custom".equals(pp)) {
						c.posPreset = pp;
					}
				}
				if (o.has("posX")) c.posX = Math.max(0f, Math.min(1f, (float) o.optDouble("posX", c.posX)));
				if (o.has("posY")) c.posY = Math.max(0f, Math.min(1f, (float) o.optDouble("posY", c.posY)));
				if (o.has("marginX")) c.marginX = Math.max(0, Math.min(48, o.optInt("marginX", c.marginX)));
				if (o.has("marginY")) c.marginY = Math.max(0, Math.min(48, o.optInt("marginY", c.marginY)));
			} catch (Throwable ignored) {}
			return c;
		}
	}

	@NonNull
	private static String sanitizeHexColor(@Nullable String raw, @NonNull String fallback) {
		if (raw == null) return fallback;
		String s = raw.trim();
		if (s.matches("^#[0-9a-fA-F]{6}$")) return s.toUpperCase(java.util.Locale.US);
		if (s.matches("^#[0-9a-fA-F]{8}$")) return s.toUpperCase(java.util.Locale.US);
		return fallback;
	}

	private static int parseColorSafe(@Nullable String hex, int fallback) {
		if (hex == null || hex.isEmpty()) return fallback;
		try {
			return Color.parseColor(hex);
		} catch (Throwable ignored) {
			return fallback;
		}
	}

	private static int withAlphaPct(int color, int alphaPct) {
		int a = Math.max(0, Math.min(255, Math.round((Math.max(0, Math.min(100, alphaPct)) * 255f) / 100f)));
		return (color & 0x00FFFFFF) | (a << 24);
	}

	@NonNull
	private static Typeface resolveBurdenTypeface(@NonNull String family, @NonNull String style) {
		int st;
		if ("normal".equals(style)) st = Typeface.NORMAL;
		else if ("italic".equals(style)) st = Typeface.ITALIC;
		else if ("bold_italic".equals(style)) st = Typeface.BOLD_ITALIC;
		else st = Typeface.BOLD;
		if ("sans".equals(family)) return Typeface.create(Typeface.SANS_SERIF, st);
		if ("sans_condensed".equals(family)) return Typeface.create("sans-serif-condensed", st);
		if ("serif".equals(family)) return Typeface.create(Typeface.SERIF, st);
		return Typeface.create(Typeface.MONOSPACE, st);
	}

	private volatile boolean burdenHudPrefLoaded;
	private volatile boolean burdenHudEnabled;
	private volatile boolean burdenHudMoveMode;
	@NonNull private volatile BurdenHudConfig burdenHudConfig = new BurdenHudConfig();
	@Nullable private WeakReference<TextView> burdenHudRef;
	@Nullable private WeakReference<FrameLayout> burdenHudHostRef;
	@Nullable private View.OnLayoutChangeListener burdenHudHostLayoutListener;
	@Nullable private GradientDrawable burdenHudBg;
	private String lastBurdenHudText = "";
	private int lastBurdenHudSeverity = -1;
	private long lastBurdenHudDrawMs;
	private boolean burdenHudRefreshPending;

	private long lastTouchLagMs;
	private long recentPeakTouchLagMs;
	private long recentPeakTouchLagAtMs;
	private long lastBurdenSpikeLogMs;
	private volatile float thermalHeadroom = Float.NaN;
	private volatile long lastHeadroomCheckMs;
	private volatile float lastBatteryTempC = Float.NaN;
	private volatile int lastBatteryCurrentMa = Integer.MIN_VALUE;
	private final int cpuCoreCount = Math.max(1, Runtime.getRuntime().availableProcessors());
	private volatile long lastProcCpuMs = -1L;
	private volatile long lastProcWallMs = -1L;
	private volatile int lastAppCpuCorePct = -1;
	private volatile int lastAppCpuTotalPct = -1;
	private volatile int lastAppHeapMb = -1;

	// Dedicated low-priority background thread for HAL/Binder IPC metrics polling (zero main-thread stalls)
	private final Object metricsThreadLock = new Object();
	@Nullable private HandlerThread metricsThread;
	@Nullable private Handler metricsHandler;
	private volatile boolean metricsSampleQueued;

	// Thermal, Memory Pressure & Disconnect Forensics state
	private volatile int thermalLevel; // 0=normal, 1=elevated(moderate), 2=critical(severe+)
	private volatile long lastThermalCheckMs;
	private volatile long sessionAttachUptimeMs;
	private volatile int memoryPressureLevel; // 0=normal, 1=low, 2=critical
	private volatile long lastAvailMemMb = -1L;
	private volatile long lastTotalMemMb = -1L;
	private volatile long lastMemThresholdMb = -1L;
	private volatile long minAvailMemMbSession = Long.MAX_VALUE;
	private volatile boolean lastLowMemoryFlag;
	private volatile int lastNativeHeapMb;
	private volatile int lastTrimLevel;
	private volatile long lastTrimUptimeMs;
	private volatile long lastMemPressureNotifyMs;
	private volatile boolean memoryCallbacksRegistered;
	private final CopyOnWriteArrayList<MemoryPressureListener> memoryPressureListeners = new CopyOnWriteArrayList<>();
	private final ComponentCallbacks2 appComponentCallbacks = new ComponentCallbacks2() {
		@Override
		public void onTrimMemory(int level) {
			handleOsTrimMemory(level, "os_onTrimMemory");
		}

		@Override
		public void onConfigurationChanged(@NonNull Configuration newConfig) {
		}

		@Override
		public void onLowMemory() {
			handleOsTrimMemory(TRIM_MEMORY_BACKGROUND, "os_onLowMemory");
		}
	};
	public static final float TARGET_CAR_FPS = 60.0f;
	private static final int SAMPLES_TO_ADAPT_30HZ = 6;
	private static final int SAMPLES_TO_PROMOTE_60HZ = 6;

	private double displayRefreshHz = 60.0;
	private double targetFrameMs = 16.67;
	private double jankThresholdMs = 25.0;
	private int pacing30HzSamples;
	private int pacing60HzSamples;
	private boolean adaptive30HzActive;
	private double ewmaFrameMs = 16.6;
	private long lastPacerFrameNs;
	private int pacerCleanFrames;
	private int recentJankBurst;
	private long jankShieldUntilMs;
	private boolean pacerActive;

	// Deferred queue scheduling
	private boolean deferredDrainScheduled;

	// Predictive layout & ViewRootImpl stall recovery
	private boolean viewRootLayoutStalled;
	private boolean forcingLayout;
	private boolean stallCheckScheduled;
	private boolean layoutPumpScheduled;
	private boolean loggedCurrentStall;
	private boolean loggedPumpIdle;
	private int stallConfirmFrames;
	private int pumpCleanFrames;
	private int nativeCleanFrames;
	private long lastPreDrawDeepScanMs;
	private long lastCarResumeUptimeMs;
	private static final long RESUME_STALL_GRACE_MS = 1500L;

	private final Runnable touchBoostExpiryRunnable = this::recomputeProfileAndSchedule;
	private final Runnable idleTransitionRunnable = this::recomputeProfileAndSchedule;
	private final Runnable burdenHudRefreshRunnable = () -> {
		burdenHudRefreshPending = false;
		updateBurdenHudView(SystemClock.uptimeMillis());
	};
	private final Runnable burdenHudMoveAutoLockRunnable = () -> {
		if (!burdenHudMoveMode) return;
		Context ctx = (appCtxRef != null) ? appCtxRef.get() : null;
		setBurdenHudMoveMode(ctx, false);
	};
	private final Runnable thermalPollRunnable = new Runnable() {
		@Override
		public void run() {
			if (!attached || !resumed) return;
			requestAsyncThermalSample(false);
			if (burdenHudEnabled) {
				updateBurdenHudView(SystemClock.uptimeMillis());
			}
			long nextMs = burdenHudEnabled ? HUD_POLL_INTERVAL_MS : THERMAL_POLL_INTERVAL_MS;
			mainHandler.postDelayed(this, nextMs);
		}
	};

	private final Runnable watchdogPollRunnable = new Runnable() {
		@Override
		public void run() {
			if (!attached || !resumed) return;
			View decor = getDecorView();
			if (decor != null && decor.isAttachedToWindow()
					&& decor.getWidth() > 0 && decor.getHeight() > 0) {
				boolean isDirty = viewRootLayoutStalled
						? (decor.isLayoutRequested() || findFirstDirtyVisibleView(decor) != null)
						: hasTopContainerLayoutRequest(decor);
				if (isDirty) {
					if (viewRootLayoutStalled) {
						startLayoutPump();
					} else {
						scheduleStallCheck();
					}
				} else if (viewRootLayoutStalled) {
					nativeCleanFrames++;
					if (nativeCleanFrames >= STALL_RECOVERY_CLEAN_FRAMES) {
						viewRootLayoutStalled = false;
						nativeCleanFrames = 0;
						Log.i("[CAR][SMART_RENDER][" + MODULE_VER + "] ViewRootImpl native layout cadence recovered");
					}
				}
			}
			mainHandler.postDelayed(this, getWatchdogIntervalMs());
		}
	};

	private final Choreographer.FrameCallback framePacerCallback = new Choreographer.FrameCallback() {
		@Override
		public void doFrame(long frameTimeNanos) {
			pacerActive = false;
			if (!attached || !resumed) {
				lastPacerFrameNs = 0L;
				return;
			}
			long nowMs = SystemClock.uptimeMillis();
			if (lastPacerFrameNs > 0L) {
				double dtMs = (frameTimeNanos - lastPacerFrameNs) / 1_000_000.0;
				if (dtMs > 4.0 && dtMs < 250.0) {
					// Bidirectional 60Hz-first VSync cadence tracker with 30Hz Coolwalk hysteresis:
					// - Adapt cleanly to 30Hz after 6 consecutive ~33.3ms frames only outside VIDEO_PLAYBACK
					//   (30fps TikTok/Douyin clips naturally present every 33.3ms without the IHU being 30Hz)
					// - Promote back to 60Hz after 6 consecutive <22ms frames
					boolean isClean30HzVSync = (displayRefreshHz > 40.0 && dtMs >= 31.0 && dtMs <= 36.5);
					if (isClean30HzVSync && !videoPlaybackActive) {
						pacing30HzSamples++;
						pacing60HzSamples = 0;
						if (pacing30HzSamples >= SAMPLES_TO_ADAPT_30HZ) {
							applyDisplayRefreshHz(30.0, "auto_30hz_vsync");
							pacing30HzSamples = 0;
						}
					} else if (dtMs < 22.0) {
						pacing30HzSamples = 0;
						if (displayRefreshHz <= 40.0) {
							pacing60HzSamples++;
							if (pacing60HzSamples >= SAMPLES_TO_PROMOTE_60HZ) {
								applyDisplayRefreshHz(60.0, "auto_60hz_vsync");
								pacing60HzSamples = 0;
							}
						}
					} else {
						pacing30HzSamples = 0;
						pacing60HzSamples = 0;
					}
					ewmaFrameMs = (ewmaFrameMs * 0.82) + (dtMs * 0.18);
					if (dtMs >= jankThresholdMs && !isClean30HzVSync) {
						recentJankBurst++;
						pacerCleanFrames = 0;
						if (recentJankBurst >= JANK_SHIELD_TRIGGER_COUNT) {
							boolean newlyArmed = nowMs >= jankShieldUntilMs;
							jankShieldUntilMs = nowMs + JANK_SHIELD_DURATION_MS;
							recentJankBurst = 0;
							if (newlyArmed) {
								Log.w("[CAR][SMART_RENDER] Jank Shield engaged | ewma="
										+ String.format(java.util.Locale.US, "%.1f", ewmaFrameMs)
										+ "ms, last=" + String.format(java.util.Locale.US, "%.1f", dtMs)
										+ "ms, thresh=" + String.format(java.util.Locale.US, "%.1f", jankThresholdMs)
										+ "ms, profile=" + profile);
								maybeLogBurdenSpike(nowMs, "jank_shield", getEffectiveTouchLagMs(nowMs));
								scheduleBurdenHudRefresh(nowMs);
							}
						}
					} else {
						if (recentJankBurst > 0) recentJankBurst--;
						pacerCleanFrames++;
					}
				}
			}
			lastPacerFrameNs = frameTimeNanos;

			boolean needMore = (nowMs < touchBoostUntilMs) || (pacerCleanFrames < PACER_IDLE_STOP_FRAMES);
			if (needMore) {
				scheduleFramePacer();
			} else {
				lastPacerFrameNs = 0L;
			}
		}
	};

	private final Choreographer.FrameCallback deferredDrainCallback = new Choreographer.FrameCallback() {
		@Override
		public void doFrame(long frameTimeNanos) {
			deferredDrainScheduled = false;
			if (deferredQueue.isEmpty()) return;

			long nowMs = SystemClock.uptimeMillis();
			if (attached && resumed && nowMs < touchBoostUntilMs) {
				long delay = Math.min(220L, Math.max(32L, touchBoostUntilMs - nowMs));
				mainHandler.postDelayed(CarSmartRenderEngine.this::scheduleDeferredDrain, delay);
				return;
			}

			long startNs = System.nanoTime();
			int executed = 0;
			Iterator<Map.Entry<String, Runnable>> it = deferredQueue.entrySet().iterator();
			while (it.hasNext()) {
				Map.Entry<String, Runnable> entry = it.next();
				it.remove();
				try {
					entry.getValue().run();
				} catch (Throwable t) {
					Log.w(t, "[CAR][SMART_RENDER] Deferred UI task failed: ", entry.getKey());
				}
				executed++;
				if ((System.nanoTime() - startNs) >= FRAME_BUDGET_DEFERRED_NS || executed >= 2) {
					break;
				}
			}
			if (!deferredQueue.isEmpty()) {
				scheduleDeferredDrain();
			}
		}
	};

	private final Choreographer.FrameCallback stallCheckCallback = frameTimeNanos -> {
		stallCheckScheduled = false;
		if (!attached || !resumed) return;
		View decor = getDecorView();
		if (decor == null || !decor.isAttachedToWindow() || decor.getWidth() <= 0 || decor.getHeight() <= 0) {
			return;
		}
		View dirty = findFirstDirtyVisibleView(decor);
		if (dirty == null) {
			stallConfirmFrames = 0;
			loggedCurrentStall = false;
			return;
		}
		stallConfirmFrames++;
		boolean inResumeGrace = (SystemClock.uptimeMillis() - lastCarResumeUptimeMs) < RESUME_STALL_GRACE_MS;
		int unstickFrame = inResumeGrace ? 5 : 3;
		if (stallConfirmFrames < unstickFrame) {
			scheduleStallCheck();
			return;
		}
		if (stallConfirmFrames == unstickFrame) {
			boolean unstickCalled = tryUnstickViewRoot(decor);
			if (!loggedCurrentStall) {
				loggedCurrentStall = true;
				Log.w("[CAR][SMART_RENDER][" + MODULE_VER + "] ViewRootImpl layout stalled | unstickCalled="
						+ unstickCalled + ", firstDirty=" + dirty.getClass().getSimpleName()
						+ ", profile=" + profile + ", " + describeViewRootState(decor));
			}
			scheduleStallCheck();
			return;
		}
		// Still dirty after native unstick attempt -> try targeted subtree layout first, then full fallback
		viewRootLayoutStalled = true;
		loggedPumpIdle = false;
		stallConfirmFrames = 0;
		nativeCleanFrames = 0;
		boolean targetedOnly = performSmartLayoutPass(decor);
		View afterDirty = findFirstDirtyVisibleView(decor);
		Log.w("[CAR][SMART_RENDER][" + MODULE_VER + "] Smart layout pump engaged | targeted=" + targetedOnly
				+ ", before=" + dirty.getClass().getSimpleName()
				+ ", after=" + (afterDirty != null ? afterDirty.getClass().getSimpleName() : "CLEAN")
				+ ", " + describeViewRootState(decor));
		startLayoutPump();
	};

	private final Choreographer.FrameCallback layoutPumpCallback = frameTimeNanos -> {
		layoutPumpScheduled = false;
		if (!attached || !resumed || !viewRootLayoutStalled) return;
		View decor = getDecorView();
		if (decor == null || !decor.isAttachedToWindow() || decor.getWidth() <= 0 || decor.getHeight() <= 0) {
			pumpCleanFrames = 0;
			return;
		}
		if (findFirstDirtyVisibleView(decor) != null) {
			pumpCleanFrames = 0;
			nativeCleanFrames = 0;
			performSmartLayoutPass(decor);
			scheduleNextLayoutPumpFrame();
		} else {
			pumpCleanFrames++;
			if (pumpCleanFrames < PUMP_IDLE_CLEAN_FRAMES) {
				scheduleNextLayoutPumpFrame();
			} else {
				pumpCleanFrames = 0;
				if (!loggedPumpIdle) {
					loggedPumpIdle = true;
					Log.i("[CAR][SMART_RENDER] Smart layout pump idled (tree CLEAN)");
				}
			}
		}
	};

	private CarSmartRenderEngine() {
	}

	@NonNull
	public static CarSmartRenderEngine get() {
		return INSTANCE;
	}

	public boolean isCarSessionActive() {
		return attached && resumed;
	}

	@NonNull
	public RenderProfile getProfile() {
		return profile;
	}

	public int getThermalLevel() {
		return thermalLevel;
	}

	public boolean isJankShieldActive() {
		return SystemClock.uptimeMillis() < jankShieldUntilMs;
	}

	public boolean shouldSuppressNonEssentialAnimations() {
		return attached && (thermalLevel >= 1 || isJankShieldActive() || profile == RenderProfile.VIDEO_PLAYBACK);
	}

	public boolean isUltraSmoothRecommended() {
		return attached && (thermalLevel >= 1 || isJankShieldActive() || (adaptive30HzActive && !videoPlaybackActive));
	}

	public boolean isAuto30HzLocked() {
		return attached && (adaptive30HzActive || displayRefreshHz <= 35.0);
	}

	public double getDisplayRefreshHz() {
		return displayRefreshHz;
	}

	/**
	 * Requests a native 60Hz refresh rate on Car/Mirror/Launcher windows so Android Auto
	 * virtual displays and LTPO OLED phones never drop down to 10-30Hz power-save modes.
	 */
	public static void apply60FpsWindowPreference(@Nullable Window window) {
		if (window == null) return;
		try {
			WindowManager.LayoutParams lp = window.getAttributes();
			if (lp == null) return;
			boolean changed = false;
			if (Math.abs(lp.preferredRefreshRate - TARGET_CAR_FPS) > 0.5f) {
				lp.preferredRefreshRate = TARGET_CAR_FPS;
				changed = true;
			}
			if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
				View decor = window.getDecorView();
				Display d = (decor != null) ? decor.getDisplay() : null;
				if (d != null) {
					Display.Mode current = d.getMode();
					Display.Mode[] modes = d.getSupportedModes();
					if (current != null && modes != null && modes.length > 1) {
						Display.Mode best60 = null;
						float bestDelta = Float.MAX_VALUE;
						for (Display.Mode m : modes) {
							if (m.getPhysicalWidth() == current.getPhysicalWidth()
									&& m.getPhysicalHeight() == current.getPhysicalHeight()) {
								float delta = Math.abs(m.getRefreshRate() - TARGET_CAR_FPS);
								if (delta <= 2.5f && delta < bestDelta) {
									bestDelta = delta;
									best60 = m;
								}
							}
						}
						if (best60 != null && lp.preferredDisplayModeId != best60.getModeId()) {
							lp.preferredDisplayModeId = best60.getModeId();
							changed = true;
						}
					}
				}
			}
			if (changed) {
				window.setAttributes(lp);
			}
		} catch (Throwable ignored) {}
	}

	/**
	 * Declares a 60fps surface frame rate hint on API 30+ / API 31+ surfaces (VideoView,
	 * MirrorActivity SurfaceView, MirrorServiceFS SurfaceContainer, GlMirrorRenderer output).
	 */
	public static void apply60FpsSurfaceHint(@Nullable Surface surface) {
		if (surface == null || !surface.isValid()) return;
		try {
			if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
				surface.setFrameRate(
						TARGET_CAR_FPS,
						Surface.FRAME_RATE_COMPATIBILITY_FIXED_SOURCE,
						Surface.CHANGE_FRAME_RATE_ALWAYS
				);
			} else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
				surface.setFrameRate(
						TARGET_CAR_FPS,
						Surface.FRAME_RATE_COMPATIBILITY_FIXED_SOURCE
				);
			}
		} catch (Throwable ignored) {}
	}

	private void detectDisplayRefreshRate(@Nullable View decorView) {
		if (decorView == null) return;
		try {
			Display d = decorView.getDisplay();
			if (d != null) {
				float hz = d.getRefreshRate();
				if (hz >= 24f && hz <= 144f) {
					// On 60Hz+ displays, clear stale 30Hz adaptation immediately on resume/reattach
					if (hz >= 55f) {
						adaptive30HzActive = false;
						applyDisplayRefreshHz(Math.min(60.0, hz), "display_60hz");
					} else if (!adaptive30HzActive) {
						applyDisplayRefreshHz(hz, "display");
					}
				}
			}
		} catch (Throwable ignored) {}
	}

	private void applyDisplayRefreshHz(double hz, @NonNull String src) {
		if ("auto_30hz_vsync".equals(src)) {
			adaptive30HzActive = true;
		} else if ("auto_60hz_vsync".equals(src) || "display_60hz".equals(src)) {
			adaptive30HzActive = false;
		}
		double clamped = Math.max(24.0, Math.min(120.0, hz));
		double prev = this.displayRefreshHz;
		this.displayRefreshHz = clamped;
		this.targetFrameMs = 1000.0 / clamped;
		this.jankThresholdMs = Math.max(MIN_JANK_FRAME_MS, this.targetFrameMs * 1.48);
		if (Math.abs(prev - clamped) >= 5.0) {
			this.ewmaFrameMs = this.targetFrameMs;
			this.recentJankBurst = 0;
			Log.i("[CAR][SMART_RENDER][" + MODULE_VER + "] Display cadence synced | hz="
					+ Math.round(clamped) + ", jankThresh="
					+ String.format(java.util.Locale.US, "%.1f", jankThresholdMs) + "ms (" + src + ")");
			if (burdenHudEnabled) {
				scheduleBurdenHudRefresh(SystemClock.uptimeMillis());
			}
		}
	}

	public void addMemoryPressureListener(@NonNull MemoryPressureListener listener) {
		memoryPressureListeners.addIfAbsent(listener);
	}

	public void removeMemoryPressureListener(@NonNull MemoryPressureListener listener) {
		memoryPressureListeners.remove(listener);
	}

	private void registerAppMemoryCallbacks(@NonNull Context appCtx) {
		if (memoryCallbacksRegistered) return;
		try {
			appCtx.registerComponentCallbacks(appComponentCallbacks);
			memoryCallbacksRegistered = true;
		} catch (Throwable ignored) {}
	}

	private void unregisterAppMemoryCallbacks(@Nullable Context appCtx) {
		if (!memoryCallbacksRegistered || appCtx == null) return;
		memoryCallbacksRegistered = false;
		try {
			appCtx.unregisterComponentCallbacks(appComponentCallbacks);
		} catch (Throwable ignored) {}
	}

	@SuppressWarnings("deprecation")
	@NonNull
	private static String trimLevelName(int level) {
		switch (level) {
			case ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN: return "UI_HIDDEN";
			case ComponentCallbacks2.TRIM_MEMORY_BACKGROUND: return "BACKGROUND";
			case ComponentCallbacks2.TRIM_MEMORY_MODERATE: return "MODERATE";
			case ComponentCallbacks2.TRIM_MEMORY_COMPLETE: return "COMPLETE";
			case ComponentCallbacks2.TRIM_MEMORY_RUNNING_MODERATE: return "RUNNING_MODERATE";
			case ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW: return "RUNNING_LOW";
			case ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL: return "RUNNING_CRITICAL";
			default: return "LVL_" + level;
		}
	}

	@SuppressWarnings("deprecation")
	private void handleOsTrimMemory(int level, @NonNull String src) {
		long now = SystemClock.uptimeMillis();
		lastTrimLevel = level;
		lastTrimUptimeMs = now;
		Context ctx = (appCtxRef != null) ? appCtxRef.get() : null;
		sampleMemoryInfoSnapshot(ctx);
		long availMb = lastAvailMemMb;
		boolean lowMem = lastLowMemoryFlag;
		String levelName = trimLevelName(level);
		Log.w("[CAR][MEM_GUARD][" + MODULE_VER + "] OS Trim | src=" + src
				+ ", level=" + levelName + "(" + level + ")"
				+ ", availMb=" + availMb + "/" + lastTotalMemMb
				+ ", lowMem=" + lowMem
				+ ", javaMb=" + lastAppHeapMb
				+ ", nativeMb=" + lastNativeHeapMb
				+ ", thermal=" + thermalLevel);

		int severity = 0;
		if ("os_onLowMemory".equals(src)
				|| level == ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL
				|| level == ComponentCallbacks2.TRIM_MEMORY_COMPLETE
				|| lowMem
				|| (availMb > 0L && availMb <= Math.max(lastMemThresholdMb + 48L, 260L))) {
			severity = 2;
		} else if (level == ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW
				|| level == ComponentCallbacks2.TRIM_MEMORY_MODERATE
				|| level == ComponentCallbacks2.TRIM_MEMORY_BACKGROUND
				|| (level == ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN && availMb > 0L && availMb <= 480L)) {
			severity = 1;
		}
		if (severity >= 1) {
			memoryPressureLevel = Math.max(memoryPressureLevel, severity);
			dispatchMemoryPressure(severity, availMb, src + ":" + levelName);
		}
	}

	private void sampleMemoryInfoSnapshot(@Nullable Context ctx) {
		try {
			Runtime rt = Runtime.getRuntime();
			lastAppHeapMb = (int) Math.max(0L, (rt.totalMemory() - rt.freeMemory()) >> 20);
			lastNativeHeapMb = (int) Math.max(0L, Debug.getNativeHeapAllocatedSize() >> 20);
		} catch (Throwable ignored) {}
		if (ctx == null) return;
		try {
			ActivityManager am = (ActivityManager) ctx.getSystemService(Context.ACTIVITY_SERVICE);
			if (am != null) {
				ActivityManager.MemoryInfo mi = new ActivityManager.MemoryInfo();
				am.getMemoryInfo(mi);
				long availMb = Math.max(0L, mi.availMem >> 20);
				long totalMb = Math.max(0L, mi.totalMem >> 20);
				long threshMb = Math.max(0L, mi.threshold >> 20);
				lastAvailMemMb = availMb;
				lastTotalMemMb = totalMb;
				lastMemThresholdMb = threshMb;
				lastLowMemoryFlag = mi.lowMemory;
				if (availMb > 0L && availMb < minAvailMemMbSession) {
					minAvailMemMbSession = availMb;
				}
			}
		} catch (Throwable ignored) {}
	}

	private void dispatchMemoryPressure(int level, long availMemMb, @NonNull String source) {
		if (memoryPressureListeners.isEmpty()) return;
		lastMemPressureNotifyMs = SystemClock.uptimeMillis();
		Runnable notify = () -> {
			for (MemoryPressureListener l : memoryPressureListeners) {
				try {
					l.onCarMemoryPressure(level, availMemMb, source);
				} catch (Throwable ignored) {}
			}
		};
		if (Looper.myLooper() == Looper.getMainLooper()) {
			notify.run();
		} else {
			mainHandler.post(notify);
		}
	}

	public void attach(@NonNull Context ctx, @Nullable View decorView) {
		Context appCtx = ctx.getApplicationContext();
		appCtxRef = new WeakReference<>(appCtx);
		loadBurdenHudPrefIfNeeded(ctx);
		attached = true;
		adaptive30HzActive = false;
		pacing30HzSamples = 0;
		pacing60HzSamples = 0;
		memoryPressureLevel = 0;
		minAvailMemMbSession = Long.MAX_VALUE;
		lastTrimLevel = 0;
		lastTrimUptimeMs = 0L;
		lastActivityMs = SystemClock.uptimeMillis();
		sessionAttachUptimeMs = lastActivityMs;
		lastCarResumeUptimeMs = lastActivityMs;
		registerAppMemoryCallbacks(appCtx);
		attachDecorView(decorView);
		detectDisplayRefreshRate(decorView);
		requestAsyncThermalSample(true);
		Log.i("[CAR][SMART_RENDER][" + MODULE_VER + "] Engine attached | hz=" + Math.round(displayRefreshHz)
				+ ", jankThresh=" + String.format(java.util.Locale.US, "%.1f", jankThresholdMs)
				+ "ms, thermal=" + thermalLevel);
	}

	public void attachDecorView(@Nullable View decorView) {
		View prev = getDecorView();
		if (prev == decorView && preDrawListener != null) return;
		removePreDrawGuard();
		if (decorView == null) {
			decorRef = null;
			return;
		}
		decorRef = new WeakReference<>(decorView);
		preDrawListener = () -> {
			if (!attached || !resumed || forcingLayout || layoutPumpScheduled || stallCheckScheduled) {
				return true;
			}
			boolean dirty = decorView.isLayoutRequested();
			if (!dirty) {
				long now = SystemClock.uptimeMillis();
				long minScanMs = (profile == RenderProfile.VIDEO_PLAYBACK)
						? PREDRAW_DEEP_SCAN_VIDEO_MS : PREDRAW_DEEP_SCAN_NORMAL_MS;
				if ((now - lastPreDrawDeepScanMs) < minScanMs) return true;
				lastPreDrawDeepScanMs = now;
				dirty = viewRootLayoutStalled
						? (findFirstDirtyVisibleView(decorView) != null)
						: hasTopContainerLayoutRequest(decorView);
			}
			if (!dirty) return true;
			if (viewRootLayoutStalled) {
				startLayoutPump();
			} else {
				scheduleStallCheck();
			}
			return true;
		};
		decorView.getViewTreeObserver().addOnPreDrawListener(preDrawListener);
	}

	public void onCarResume(@NonNull Context ctx, @Nullable View decorView) {
		appCtxRef = new WeakReference<>(ctx.getApplicationContext());
		attached = true;
		resumed = true;
		lastCarResumeUptimeMs = SystemClock.uptimeMillis();
		loggedCurrentStall = false;
		lastPreDrawDeepScanMs = 0L;
		loadBurdenHudPrefIfNeeded(ctx);
		attachDecorView(decorView);
		detectDisplayRefreshRate(decorView);
		notifyUserInteraction("car_resume");
		requestAsyncThermalSample(true);
		syncBurdenHudAttachment();

		mainHandler.removeCallbacks(watchdogPollRunnable);
		mainHandler.postDelayed(watchdogPollRunnable, WATCHDOG_TOUCH_MS);
		mainHandler.removeCallbacks(thermalPollRunnable);
		mainHandler.postDelayed(thermalPollRunnable,
				burdenHudEnabled ? HUD_POLL_INTERVAL_MS : THERMAL_POLL_INTERVAL_MS);

		if (viewRootLayoutStalled) {
			View decor = getDecorView();
			if (decor != null && findFirstDirtyVisibleView(decor) != null) {
				startLayoutPump();
			}
		} else {
			stallConfirmFrames = 0;
			scheduleStallCheck();
		}
	}

	public void onCarPause() {
		resumed = false;
		burdenHudMoveMode = false;
		lastProcCpuMs = -1L;
		lastProcWallMs = -1L;
		stopCallbacks();
		TextView hud = (burdenHudRef != null) ? burdenHudRef.get() : null;
		if (hud != null) {
			hud.setOnTouchListener(null);
			hud.setClickable(false);
			hud.setVisibility(View.GONE);
		}
	}

	public void detach() {
		Context appCtx = (appCtxRef != null) ? appCtxRef.get() : null;
		long now = SystemClock.uptimeMillis();
		long sessionSec = (sessionAttachUptimeMs > 0L && now >= sessionAttachUptimeMs)
				? ((now - sessionAttachUptimeMs) / 1000L) : 0L;
		boolean wasVideo = videoPlaybackActive;
		boolean wasCockpit = cockpitVisible;
		sampleMemoryInfoSnapshot(appCtx);
		long minAvail = (minAvailMemMbSession == Long.MAX_VALUE) ? lastAvailMemMb : minAvailMemMbSession;
		String lastTrimDesc = (lastTrimUptimeMs > 0L)
				? (trimLevelName(lastTrimLevel) + "(" + ((now - lastTrimUptimeMs) / 1000L) + "s_ago)")
				: "none";
		String battDesc = Float.isNaN(lastBatteryTempC)
				? "na"
				: String.format(java.util.Locale.US, "%.1fC", lastBatteryTempC);

		unregisterAppMemoryCallbacks(appCtx);
		attached = false;
		resumed = false;
		activeVideoSources.clear();
		videoPlaybackActive = false;
		cockpitVisible = false;
		viewRootLayoutStalled = false;
		adaptive30HzActive = false;
		pacing30HzSamples = 0;
		pacing60HzSamples = 0;
		profile = RenderProfile.IDLE_STATIC;
		burdenHudMoveMode = false;
		lastProcCpuMs = -1L;
		lastProcWallMs = -1L;
		stopCallbacks();
		stopMetricsThread();
		detachBurdenHudView();
		removePreDrawGuard();
		decorRef = null;
		deferredQueue.clear();
		Log.i("[CAR][SMART_RENDER][" + MODULE_VER + "] Engine detached | sessionSec=" + sessionSec
				+ ", availMb=" + lastAvailMemMb + "/" + lastTotalMemMb
				+ ", minAvailMb=" + minAvail
				+ ", lowMem=" + lastLowMemoryFlag
				+ ", memLvl=" + memoryPressureLevel
				+ ", lastTrim=" + lastTrimDesc
				+ ", javaMb=" + lastAppHeapMb
				+ ", nativeMb=" + lastNativeHeapMb
				+ ", thermal=" + thermalLevel
				+ ", batt=" + battDesc
				+ ", videoActive=" + wasVideo
				+ ", cockpitVis=" + wasCockpit);
	}

	private void loadBurdenHudPrefIfNeeded(@Nullable Context ctx) {
		if (burdenHudPrefLoaded || ctx == null) return;
		try {
			SharedPreferences sp = ctx.getApplicationContext()
					.getSharedPreferences(BURDEN_PREFS_NAME, Context.MODE_PRIVATE);
			burdenHudEnabled = sp.getBoolean(KEY_BURDEN_HUD_ENABLED, false);
			String cfgRaw = sp.getString(KEY_BURDEN_HUD_CONFIG, null);
			if (cfgRaw != null && !cfgRaw.isEmpty()) {
				burdenHudConfig = BurdenHudConfig.mergeFromJson(null, cfgRaw);
			}
			burdenHudPrefLoaded = true;
		} catch (Throwable ignored) {}
	}

	private void persistBurdenHudConfig(@Nullable Context ctx, @NonNull BurdenHudConfig cfg) {
		if (ctx == null) return;
		try {
			ctx.getApplicationContext()
					.getSharedPreferences(BURDEN_PREFS_NAME, Context.MODE_PRIVATE)
					.edit()
					.putString(KEY_BURDEN_HUD_CONFIG, cfg.toJsonObject(false, false, false).toString())
					.apply();
		} catch (Throwable ignored) {}
	}

	public boolean isBurdenHudEnabled(@Nullable Context ctx) {
		loadBurdenHudPrefIfNeeded(ctx);
		return burdenHudEnabled;
	}

	public boolean isBurdenHudMoveMode() {
		return burdenHudMoveMode;
	}

	@NonNull
	public String getBurdenHudConfigJson(@Nullable Context ctx) {
		loadBurdenHudPrefIfNeeded(ctx);
		return burdenHudConfig.toJsonObject(true, burdenHudEnabled, burdenHudMoveMode).toString();
	}

	public void setBurdenHudConfigJson(@Nullable Context ctx, @Nullable String json) {
		loadBurdenHudPrefIfNeeded(ctx);
		BurdenHudConfig next = BurdenHudConfig.mergeFromJson(burdenHudConfig, json);
		burdenHudConfig = next;
		persistBurdenHudConfig(ctx, next);
		Runnable apply = () -> {
			if (!burdenHudEnabled || !attached || !resumed) return;
			TextView hud = (burdenHudRef != null) ? burdenHudRef.get() : null;
			FrameLayout host = (burdenHudHostRef != null) ? burdenHudHostRef.get() : null;
			if (hud == null || host == null || hud.getParent() != host) {
				syncBurdenHudAttachment();
				return;
			}
			applyBurdenHudStyleAndBounds(hud, host);
			lastBurdenHudText = "";
			lastBurdenHudSeverity = -1;
			updateBurdenHudView(SystemClock.uptimeMillis());
		};
		if (Looper.myLooper() == Looper.getMainLooper()) {
			apply.run();
		} else {
			mainHandler.post(apply);
		}
	}

	@NonNull
	public String resetBurdenHudConfig(@Nullable Context ctx) {
		loadBurdenHudPrefIfNeeded(ctx);
		BurdenHudConfig fresh = new BurdenHudConfig();
		burdenHudConfig = fresh;
		persistBurdenHudConfig(ctx, fresh);
		Log.i("[CAR][BURDEN][" + MODULE_VER + "] Native Burden HUD config reset to defaults");
		setBurdenHudConfigJson(ctx, null);
		return fresh.toJsonObject(true, burdenHudEnabled, burdenHudMoveMode).toString();
	}

	public void setBurdenHudMoveMode(@Nullable Context ctx, boolean moveMode) {
		loadBurdenHudPrefIfNeeded(ctx);
		if (moveMode && !burdenHudEnabled) {
			setBurdenHudEnabled(ctx, true);
		}
		burdenHudMoveMode = moveMode && burdenHudEnabled;
		Log.i("[CAR][BURDEN][" + MODULE_VER + "] Native Burden HUD Move Mode -> " + (burdenHudMoveMode ? "UNLOCKED" : "LOCKED"));
		Runnable apply = () -> {
			mainHandler.removeCallbacks(burdenHudMoveAutoLockRunnable);
			if (burdenHudMoveMode && attached && resumed) {
				syncBurdenHudAttachment();
				TextView hud = (burdenHudRef != null) ? burdenHudRef.get() : null;
				FrameLayout host = (burdenHudHostRef != null) ? burdenHudHostRef.get() : null;
				if (hud != null && host != null) {
					applyBurdenHudTouchMode(hud, host);
					applyBurdenHudBorder(hud, lastBurdenHudSeverity >= 0 ? lastBurdenHudSeverity : 0);
				}
				mainHandler.postDelayed(burdenHudMoveAutoLockRunnable, HUD_MOVE_AUTOLOCK_MS);
			} else {
				TextView hud = (burdenHudRef != null) ? burdenHudRef.get() : null;
				FrameLayout host = (burdenHudHostRef != null) ? burdenHudHostRef.get() : null;
				if (hud != null && host != null) {
					applyBurdenHudTouchMode(hud, host);
					applyBurdenHudBorder(hud, lastBurdenHudSeverity >= 0 ? lastBurdenHudSeverity : 0);
				}
			}
		};
		if (Looper.myLooper() == Looper.getMainLooper()) {
			apply.run();
		} else {
			mainHandler.post(apply);
		}
	}

	public void setBurdenHudEnabled(@Nullable Context ctx, boolean enabled) {
		burdenHudEnabled = enabled;
		burdenHudPrefLoaded = true;
		if (!enabled) {
			burdenHudMoveMode = false;
		}
		if (ctx != null) {
			try {
				ctx.getApplicationContext()
						.getSharedPreferences(BURDEN_PREFS_NAME, Context.MODE_PRIVATE)
						.edit()
						.putBoolean(KEY_BURDEN_HUD_ENABLED, enabled)
						.apply();
			} catch (Throwable ignored) {}
		}
		Log.i("[CAR][BURDEN][" + MODULE_VER + "] Native Burden HUD -> " + (enabled ? "ON" : "OFF"));
		Runnable apply = () -> {
			mainHandler.removeCallbacks(burdenHudMoveAutoLockRunnable);
			if (enabled && attached && resumed) {
				lastThermalCheckMs = 0L;
				requestAsyncThermalSample(true);
				syncBurdenHudAttachment();
				updateBurdenHudView(SystemClock.uptimeMillis());
				mainHandler.removeCallbacks(thermalPollRunnable);
				mainHandler.postDelayed(thermalPollRunnable, HUD_POLL_INTERVAL_MS);
			} else {
				detachBurdenHudView();
				if (attached && resumed) {
					mainHandler.removeCallbacks(thermalPollRunnable);
					mainHandler.postDelayed(thermalPollRunnable, THERMAL_POLL_INTERVAL_MS);
				}
			}
		};
		if (Looper.myLooper() == Looper.getMainLooper()) {
			apply.run();
		} else {
			mainHandler.post(apply);
		}
	}

	/**
	 * Records touch-to-app delivery latency (SystemClock.uptimeMillis() - eventTime)
	 * on Car sessions. Runs O(1) with zero allocations, auto-logs spikes >= 100ms
	 * to Permata.log (rate-limited), and refreshes the optional Native Burden Pill.
	 */
	public void recordTouchEvent(long eventTimeMs, @NonNull String source) {
		if (!attached || !resumed) return;
		long now = SystemClock.uptimeMillis();
		if (eventTimeMs > 0L && now >= eventTimeMs) {
			long lagMs = Math.min(5_000L, now - eventTimeMs);
			lastTouchLagMs = lagMs;
			if ((now - recentPeakTouchLagAtMs) > TOUCH_PEAK_HOLD_MS || lagMs >= recentPeakTouchLagMs) {
				recentPeakTouchLagMs = lagMs;
				recentPeakTouchLagAtMs = now;
			}
			if (lagMs >= TOUCH_LAG_SPIKE_LOG_MS) {
				maybeLogBurdenSpike(now, source, lagMs);
			}
			if (burdenHudEnabled) {
				scheduleBurdenHudRefresh(now);
			}
		}
		notifyUserInteraction(source);
	}

	private long getEffectiveTouchLagMs(long nowMs) {
		if ((nowMs - recentPeakTouchLagAtMs) <= TOUCH_PEAK_HOLD_MS) {
			return recentPeakTouchLagMs;
		}
		return lastTouchLagMs;
	}

	private void maybeLogBurdenSpike(long nowMs, @NonNull String source, long touchLagMs) {
		if (!attached || !resumed) return;
		if ((nowMs - lastBurdenSpikeLogMs) < BURDEN_SPIKE_LOG_COOLDOWN_MS) return;
		lastBurdenSpikeLogMs = nowMs;
		String hrStr = Float.isNaN(thermalHeadroom)
				? "n/a" : String.format(java.util.Locale.US, "%.2f", thermalHeadroom);
		String batStr = Float.isNaN(lastBatteryTempC)
				? "n/a" : String.format(java.util.Locale.US, "%.1fC", lastBatteryTempC);
		String cpuStr = (lastAppCpuTotalPct >= 0)
				? (lastAppCpuTotalPct + "%(" + lastAppCpuCorePct + "%/" + cpuCoreCount + "c)")
				: "n/a";
		String heapStr = (lastAppHeapMb >= 0) ? (lastAppHeapMb + "M") : "n/a";
		String currStr = (lastBatteryCurrentMa == Integer.MIN_VALUE)
				? "n/a" : ((lastBatteryCurrentMa > 0 ? "+" : "") + lastBatteryCurrentMa + "mA");
		Log.w("[CAR][BURDEN][" + MODULE_VER + "] Spike | touchLag=" + touchLagMs
				+ "ms, frame=" + String.format(java.util.Locale.US, "%.1f", ewmaFrameMs)
				+ "ms(" + Math.round(displayRefreshHz) + "Hz), thermal=" + thermalLevel
				+ "(hr=" + hrStr + "), bat=" + batStr
				+ ", curr=" + currStr
				+ ", appCpu=" + cpuStr
				+ ", heap=" + heapStr
				+ ", profile=" + profile
				+ ", jankShield=" + isJankShieldActive()
				+ ", src=" + source);
	}

	private void scheduleBurdenHudRefresh(long nowMs) {
		if (!burdenHudEnabled || !attached || !resumed) return;
		long elapsed = nowMs - lastBurdenHudDrawMs;
		if (elapsed >= BURDEN_HUD_MIN_REDRAW_MS) {
			burdenHudRefreshPending = false;
			mainHandler.removeCallbacks(burdenHudRefreshRunnable);
			updateBurdenHudView(nowMs);
		} else if (!burdenHudRefreshPending) {
			burdenHudRefreshPending = true;
			mainHandler.postDelayed(burdenHudRefreshRunnable, BURDEN_HUD_MIN_REDRAW_MS - elapsed);
		}
	}

	private static final class FormattedHudText {
		final String text;
		final int tempStart;
		final int tempEnd;
		final int currStart;
		final int currEnd;
		final int lineCount;

		FormattedHudText(String text, int tempStart, int tempEnd, int currStart, int currEnd, int lineCount) {
			this.text = text;
			this.tempStart = tempStart;
			this.tempEnd = tempEnd;
			this.currStart = currStart;
			this.currEnd = currEnd;
			this.lineCount = lineCount;
		}
	}

	@NonNull
	private static FormattedHudText formatHudText(@NonNull BurdenHudConfig c,
			@NonNull String fpsSlot, @NonNull String msSlot, @NonNull String cpuSlot,
			@NonNull String heapSlot, @NonNull String tempSlot, @NonNull String currSlot) {
		List<String> slots = new ArrayList<>(6);
		List<Integer> kinds = new ArrayList<>(6); // 0=other, 1=temp, 2=curr
		if (c.showFps)  { slots.add(fpsSlot);  kinds.add(0); }
		if (c.showMs)   { slots.add(msSlot);   kinds.add(0); }
		if (c.showCpu)  { slots.add(cpuSlot);  kinds.add(0); }
		if (c.showHeap) { slots.add(heapSlot); kinds.add(0); }
		if (c.showTemp) { slots.add(tempSlot); kinds.add(1); }
		if (c.showCurr) { slots.add(currSlot); kinds.add(2); }
		if (slots.isEmpty()) { slots.add(fpsSlot); kinds.add(0); }

		boolean isPipe = "pipe".equals(c.sepStyle);
		String sep = isPipe ? " | " : ("dot".equals(c.sepStyle) ? " \u2022 " : "  ");
		StringBuilder sb = new StringBuilder(96);
		int tempStart = -1, tempEnd = -1, currStart = -1, currEnd = -1;
		int lineCount = 1;

		if ("stack".equals(c.layoutMode)) {
			lineCount = slots.size();
			for (int i = 0; i < slots.size(); i++) {
				if (i > 0) sb.append('\n');
				if (c.showDot) sb.append(i == 0 ? "\u25CF " : "  ");
				if (isPipe) sb.append("| ");
				String val = slots.get(i);
				// Right-align every stack row to 8 chars ("-8888 mA") so pipes line up vertically
				int pad = Math.max(0, 8 - val.length());
				for (int p = 0; p < pad; p++) sb.append(' ');
				int st = sb.length();
				sb.append(val);
				int en = sb.length();
				if (kinds.get(i) == 1) { tempStart = st; tempEnd = en; }
				else if (kinds.get(i) == 2) { currStart = st; currEnd = en; }
				if (isPipe) sb.append(" |");
			}
		} else if ("row2".equals(c.layoutMode) && slots.size() > 1) {
			lineCount = 2;
			int split = (slots.size() + 1) / 2;
			for (int row = 0; row < 2; row++) {
				int from = (row == 0) ? 0 : split;
				int to = (row == 0) ? split : slots.size();
				if (row > 0) sb.append('\n');
				if (c.showDot) sb.append(row == 0 ? "\u25CF " : "  ");
				if (isPipe) sb.append("| ");
				for (int i = from; i < to; i++) {
					if (i > from) sb.append(sep);
					int st = sb.length();
					sb.append(slots.get(i));
					int en = sb.length();
					if (kinds.get(i) == 1) { tempStart = st; tempEnd = en; }
					else if (kinds.get(i) == 2) { currStart = st; currEnd = en; }
				}
				if (isPipe) sb.append(" |");
			}
		} else {
			lineCount = 1;
			if (c.showDot) sb.append("\u25CF ");
			if (isPipe) sb.append("| ");
			for (int i = 0; i < slots.size(); i++) {
				if (i > 0) sb.append(sep);
				int st = sb.length();
				sb.append(slots.get(i));
				int en = sb.length();
				if (kinds.get(i) == 1) { tempStart = st; tempEnd = en; }
				else if (kinds.get(i) == 2) { currStart = st; currEnd = en; }
			}
			if (isPipe) sb.append(" |");
		}
		return new FormattedHudText(sb.toString(), tempStart, tempEnd, currStart, currEnd, lineCount);
	}

	private void applyBurdenHudBorder(@NonNull TextView tv, int severity) {
		if (burdenHudBg == null) return;
		BurdenHudConfig c = burdenHudConfig;
		float density = tv.getResources().getDisplayMetrics().density;
		if (burdenHudMoveMode) {
			burdenHudBg.setStroke(Math.max(2, Math.round(2.0f * density)), 0xFF38BDF8);
			return;
		}
		if (c.borderWidthDp <= 0.05f) {
			burdenHudBg.setStroke(0, Color.TRANSPARENT);
			return;
		}
		int strokePx = Math.max(1, Math.round(c.borderWidthDp * density));
		int strokeCol;
		if ("custom".equals(c.borderMode)) {
			strokeCol = withAlphaPct(parseColorSafe(c.borderColor, 0xFF38BDF8), 85);
		} else {
			strokeCol = (severity == 2) ? 0xCCF43F5E : (severity == 1 ? 0xCCF59E0B : 0x9910B981);
		}
		burdenHudBg.setStroke(strokePx, strokeCol);
	}

	private void applyBurdenHudPosition(@NonNull TextView tv, @NonNull FrameLayout host) {
		BurdenHudConfig c = burdenHudConfig;
		float density = tv.getResources().getDisplayMetrics().density;
		ViewGroup.LayoutParams rawLp = tv.getLayoutParams();
		int pillW = (rawLp != null && rawLp.width > 0) ? rawLp.width : tv.getWidth();
		int pillH = (rawLp != null && rawLp.height > 0) ? rawLp.height : tv.getHeight();
		int hostW = host.getWidth();
		int hostH = host.getHeight();
		if (hostW <= 0 || hostH <= 0 || pillW <= 0 || pillH <= 0) return;

		float mX = c.marginX * density;
		float mY = c.marginY * density;
		float minX = Math.min(mX, Math.max(0f, (hostW - pillW) * 0.5f));
		float maxX = Math.max(minX, hostW - pillW - mX);
		float minY = Math.min(mY, Math.max(0f, (hostH - pillH) * 0.5f));
		float maxY = Math.max(minY, hostH - pillH - mY);

		float fx;
		float fy;
		switch (c.posPreset) {
			case "top_left"      -> { fx = 0.0f; fy = 0.0f; }
			case "top_center"    -> { fx = 0.5f; fy = 0.0f; }
			case "top_right"     -> { fx = 1.0f; fy = 0.0f; }
			case "bottom_left"   -> { fx = 0.0f; fy = 1.0f; }
			case "bottom_center" -> { fx = 0.5f; fy = 1.0f; }
			case "bottom_right"  -> { fx = 1.0f; fy = 1.0f; }
			default              -> { fx = c.posX; fy = c.posY; }
		}
		float tx = minX + (maxX - minX) * Math.max(0f, Math.min(1f, fx));
		float ty = minY + (maxY - minY) * Math.max(0f, Math.min(1f, fy));
		tv.setTranslationX(tx);
		tv.setTranslationY(ty);
	}

	private void applyBurdenHudTouchMode(@NonNull TextView tv, @NonNull FrameLayout host) {
		if (!burdenHudMoveMode) {
			tv.setOnTouchListener(null);
			tv.setClickable(false);
			tv.setFocusable(false);
			tv.setLongClickable(false);
			return;
		}
		tv.setClickable(true);
		tv.setFocusable(false);
		tv.setLongClickable(false);
		tv.setOnTouchListener(new View.OnTouchListener() {
			private float downRawX;
			private float downRawY;
			private float startTx;
			private float startTy;

			@Override
			public boolean onTouch(View v, MotionEvent ev) {
				if (!burdenHudMoveMode) return false;
				int hostW = host.getWidth();
				int hostH = host.getHeight();
				int pillW = v.getWidth();
				int pillH = v.getHeight();
				float density = v.getResources().getDisplayMetrics().density;
				BurdenHudConfig c = burdenHudConfig;
				float mX = c.marginX * density;
				float mY = c.marginY * density;
				float minX = Math.min(mX, Math.max(0f, (hostW - pillW) * 0.5f));
				float maxX = Math.max(minX, hostW - pillW - mX);
				float minY = Math.min(mY, Math.max(0f, (hostH - pillH) * 0.5f));
				float maxY = Math.max(minY, hostH - pillH - mY);

				switch (ev.getActionMasked()) {
					case MotionEvent.ACTION_DOWN -> {
						mainHandler.removeCallbacks(burdenHudMoveAutoLockRunnable);
						downRawX = ev.getRawX();
						downRawY = ev.getRawY();
						startTx = v.getTranslationX();
						startTy = v.getTranslationY();
						return true;
					}
					case MotionEvent.ACTION_MOVE -> {
						float nx = Math.max(minX, Math.min(maxX, startTx + (ev.getRawX() - downRawX)));
						float ny = Math.max(minY, Math.min(maxY, startTy + (ev.getRawY() - downRawY)));
						v.setTranslationX(nx);
						v.setTranslationY(ny);
						return true;
					}
					case MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
						float curX = v.getTranslationX();
						float curY = v.getTranslationY();
						BurdenHudConfig updated = burdenHudConfig.copy();
						updated.posPreset = "custom";
						updated.posX = (maxX > minX) ? Math.max(0f, Math.min(1f, (curX - minX) / (maxX - minX))) : 0.5f;
						updated.posY = (maxY > minY) ? Math.max(0f, Math.min(1f, (curY - minY) / (maxY - minY))) : 0.0f;
						burdenHudConfig = updated;
						Context ctx = (appCtxRef != null) ? appCtxRef.get() : v.getContext();
						persistBurdenHudConfig(ctx, updated);
						mainHandler.removeCallbacks(burdenHudMoveAutoLockRunnable);
						mainHandler.postDelayed(burdenHudMoveAutoLockRunnable, HUD_MOVE_AUTOLOCK_MS);
						return true;
					}
				}
				return true;
			}
		});
	}

	private void applyBurdenHudStyleAndBounds(@NonNull TextView tv, @NonNull FrameLayout host) {
		BurdenHudConfig c = burdenHudConfig;
		float density = tv.getResources().getDisplayMetrics().density;
		int padHPx = Math.round(c.padHDp * density);
		int padVPx = Math.round(c.padVDp * density);

		GradientDrawable bg = new GradientDrawable();
		bg.setShape(GradientDrawable.RECTANGLE);
		bg.setCornerRadius(c.cornerRadiusDp * density);
		int bg1 = withAlphaPct(parseColorSafe(c.bgColor, 0xFF0B111E), c.bgAlpha);
		if (c.bgColor2 != null && !c.bgColor2.isEmpty() && !c.bgColor2.equalsIgnoreCase(c.bgColor)) {
			int bg2 = withAlphaPct(parseColorSafe(c.bgColor2, 0xFF0B111E), c.bgAlpha);
			bg.setOrientation(GradientDrawable.Orientation.TL_BR);
			bg.setColors(new int[]{bg1, bg2});
		} else {
			bg.setColor(bg1);
		}
		burdenHudBg = bg;
		tv.setBackground(bg);
		applyBurdenHudBorder(tv, lastBurdenHudSeverity >= 0 ? lastBurdenHudSeverity : 0);

		tv.setTypeface(resolveBurdenTypeface(c.fontFamily, c.fontStyle));
		tv.setTextSize(TypedValue.COMPLEX_UNIT_DIP, c.fontSizeDp);
		tv.setTextColor(parseColorSafe(c.textColor, 0xFFF1F5F9));
		if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
			tv.setLetterSpacing(c.letterSpacing);
			// Zero elevation/Z shadow pass on Car VirtualDisplay DecorView (bringToFront keeps pill on top with zero HWUI shadow overdraw)
			tv.setElevation(0f);
			tv.setTranslationZ(0f);
		}
		// Never allocate a software/GPU blur shadow layer on Car VirtualDisplay; crisp solid/alpha pill renders in 1 fast draw op
		tv.setShadowLayer(0f, 0f, 0f, Color.TRANSPARENT);
		tv.setLayerType(View.LAYER_TYPE_NONE, null);

		boolean multiLine = !"row1".equals(c.layoutMode);
		tv.setSingleLine(!multiLine);
		tv.setMaxLines(multiLine ? 6 : 1);
		tv.setLineSpacing(Math.round(2f * density), 1.0f);
		tv.setGravity("stack".equals(c.layoutMode) ? (Gravity.CENTER_VERTICAL | Gravity.START) : Gravity.CENTER);
		tv.setIncludeFontPadding(false);
		tv.setPadding(padHPx, padVPx, padHPx, padVPx);

		// Measure locked worst-case template ONCE so fixed EXACTLY dimensions ensure
		// live TextView.setText() NEVER triggers requestLayout()!
		FormattedHudText sample = formatHudText(c, "88 fps", "8888 ms", "888 %", "888 MB", "88 \u00B0C", "-8888 mA");
		String[] lines = sample.text.split("\n");
		Paint paint = tv.getPaint();
		float maxLineW = 0f;
		for (String line : lines) {
			float lw = paint.measureText(line);
			if (lw > maxLineW) maxLineW = lw;
		}
		Paint.FontMetrics fm = paint.getFontMetrics();
		float singleLineH = Math.max(10f * density, (float) Math.ceil(fm.descent - fm.ascent));
		float extraLineGap = (lines.length > 1) ? ((lines.length - 1) * Math.round(2f * density)) : 0f;
		int wPx = Math.round(maxLineW) + (padHPx * 2) + Math.round(6f * density);
		int hPx = Math.max(Math.round(22f * density), Math.round(singleLineH * lines.length + extraLineGap) + (padVPx * 2));
		if (host.getWidth() > 0) {
			wPx = Math.min(wPx, Math.round(host.getWidth() * 0.92f));
		}

		FrameLayout.LayoutParams lp = (tv.getLayoutParams() instanceof FrameLayout.LayoutParams cur)
				? cur : new FrameLayout.LayoutParams(wPx, hPx, Gravity.TOP | Gravity.START);
		if (lp.width != wPx || lp.height != hPx || lp.gravity != (Gravity.TOP | Gravity.START)) {
			lp.width = wPx;
			lp.height = hPx;
			lp.gravity = Gravity.TOP | Gravity.START;
			lp.setMargins(0, 0, 0, 0);
			tv.setLayoutParams(lp);
		}
		applyBurdenHudTouchMode(tv, host);
		applyBurdenHudPosition(tv, host);
	}

	private void syncBurdenHudAttachment() {
		if (!burdenHudEnabled || !attached || !resumed) {
			detachBurdenHudView();
			return;
		}
		View decor = getDecorView();
		if (decor == null) return;
		FrameLayout host = (decor instanceof FrameLayout fl)
				? fl
				: (decor.findViewById(android.R.id.content) instanceof FrameLayout fl2 ? fl2 : null);
		if (host == null) return;

		TextView existing = (burdenHudRef != null) ? burdenHudRef.get() : null;
		if (existing != null && existing.getParent() == host) {
			if (existing.getVisibility() != View.VISIBLE) existing.setVisibility(View.VISIBLE);
			existing.bringToFront();
			applyBurdenHudStyleAndBounds(existing, host);
			updateBurdenHudView(SystemClock.uptimeMillis());
			return;
		}
		detachBurdenHudView();

		Context ctx = host.getContext();
		TextView tv = new TextView(ctx);
		tv.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);

		FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(
				FrameLayout.LayoutParams.WRAP_CONTENT,
				FrameLayout.LayoutParams.WRAP_CONTENT,
				Gravity.TOP | Gravity.START);
		host.addView(tv, lp);
		tv.bringToFront();

		burdenHudRef = new WeakReference<>(tv);
		burdenHudHostRef = new WeakReference<>(host);
		burdenHudHostLayoutListener = (v, l, t, r, b, ol, ot, or_, ob) -> {
			if ((r - l) != (or_ - ol) || (b - t) != (ob - ot)) {
				TextView curHud = (burdenHudRef != null) ? burdenHudRef.get() : null;
				if (curHud != null && curHud.getParent() == host) {
					applyBurdenHudPosition(curHud, host);
				}
			}
		};
		host.addOnLayoutChangeListener(burdenHudHostLayoutListener);

		lastBurdenHudText = "";
		lastBurdenHudSeverity = -1;
		applyBurdenHudStyleAndBounds(tv, host);
		host.post(() -> {
			TextView curHud = (burdenHudRef != null) ? burdenHudRef.get() : null;
			if (curHud != null && curHud.getParent() == host) {
				applyBurdenHudPosition(curHud, host);
			}
		});
		updateBurdenHudView(SystemClock.uptimeMillis());
	}

	private void detachBurdenHudView() {
		burdenHudRefreshPending = false;
		burdenHudMoveMode = false;
		mainHandler.removeCallbacks(burdenHudRefreshRunnable);
		mainHandler.removeCallbacks(burdenHudMoveAutoLockRunnable);
		FrameLayout host = (burdenHudHostRef != null) ? burdenHudHostRef.get() : null;
		if (host != null && burdenHudHostLayoutListener != null) {
			try { host.removeOnLayoutChangeListener(burdenHudHostLayoutListener); } catch (Throwable ignored) {}
		}
		burdenHudHostLayoutListener = null;
		burdenHudHostRef = null;
		TextView hud = (burdenHudRef != null) ? burdenHudRef.get() : null;
		burdenHudRef = null;
		burdenHudBg = null;
		lastBurdenHudText = "";
		lastBurdenHudSeverity = -1;
		if (hud != null) {
			try {
				hud.setOnTouchListener(null);
				if (hud.getParent() instanceof ViewGroup p) {
					p.removeView(hud);
				}
			} catch (Throwable ignored) {}
		}
	}

	private void updateBurdenHudView(long nowMs) {
		if (!burdenHudEnabled || !attached || !resumed) return;
		TextView hud = (burdenHudRef != null) ? burdenHudRef.get() : null;
		if (hud == null || !hud.isAttachedToWindow()) return;

		lastBurdenHudDrawMs = nowMs;
		long touchLag = getEffectiveTouchLagMs(nowMs);
		int hz = (int) Math.round(displayRefreshHz);
		int fps = (ewmaFrameMs > 4.0)
				? Math.max(1, Math.min(hz, (int) Math.round(1000.0 / ewmaFrameMs)))
				: hz;
		if (lastAppHeapMb < 0) {
			Runtime rt = Runtime.getRuntime();
			lastAppHeapMb = (int) Math.max(0L, (rt.totalMemory() - rt.freeMemory()) >> 20);
		}
		boolean jank = isJankShieldActive();
		boolean hot = thermalLevel >= 1 || (!Float.isNaN(thermalHeadroom) && thermalHeadroom >= 0.95f)
				|| (!Float.isNaN(lastBatteryTempC) && lastBatteryTempC >= 42.0f);
		boolean warm = (!hot) && ((!Float.isNaN(thermalHeadroom) && thermalHeadroom >= 0.80f)
				|| (!Float.isNaN(lastBatteryTempC) && lastBatteryTempC >= 40.0f));

		int severity;
		if (touchLag >= 110L || jank || hot) {
			severity = 2; // Red
		} else if (touchLag >= 45L || warm || (ewmaFrameMs > targetFrameMs * 1.35)) {
			severity = 1; // Amber
		} else {
			severity = 0; // Green
		}

		int clampedFps = Math.max(0, Math.min(99, fps));
		long clampedMs = Math.max(0L, Math.min(9999L, touchLag));
		int clampedHeap = (lastAppHeapMb >= 0) ? Math.max(0, Math.min(999, lastAppHeapMb)) : -1;

		String fpsSlot = String.format(java.util.Locale.US, "%2d fps", clampedFps);
		String msSlot = String.format(java.util.Locale.US, "%4d ms", clampedMs);
		String cpuSlot = (lastAppCpuTotalPct >= 0)
				? String.format(java.util.Locale.US, "%3d %%", Math.max(0, Math.min(100, lastAppCpuTotalPct)))
				: " -- %";
		String heapSlot = (clampedHeap >= 0)
				? String.format(java.util.Locale.US, "%3d MB", clampedHeap)
				: " -- MB";
		String tempSlot = Float.isNaN(lastBatteryTempC)
				? "-- \u00B0C"
				: String.format(java.util.Locale.US, "%2d \u00B0C", Math.max(0, Math.min(99, Math.round(lastBatteryTempC))));
		String currSlot;
		if (lastBatteryCurrentMa == Integer.MIN_VALUE) {
			currSlot = "   -- mA";
		} else {
			int clampedCurr = Math.max(-9999, Math.min(9999, lastBatteryCurrentMa));
			currSlot = (clampedCurr == 0)
					? "    0 mA"
					: String.format(java.util.Locale.US, "%+5d mA", clampedCurr);
		}

		BurdenHudConfig c = burdenHudConfig;
		FormattedHudText fmt = formatHudText(c, fpsSlot, msSlot, cpuSlot, heapSlot, tempSlot, currSlot);
		String text = fmt.text;
		int dotCol = (severity == 2) ? 0xFFF43F5E : (severity == 1 ? 0xFFF59E0B : 0xFF10B981);

		if (!text.equals(lastBurdenHudText) || severity != lastBurdenHudSeverity) {
			lastBurdenHudText = text;
			SpannableString span = new SpannableString(text);
			if (c.showDot && text.length() > 0 && text.charAt(0) == '\u25CF') {
				span.setSpan(new ForegroundColorSpan(dotCol), 0, 1, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
			}
			int divCol = withAlphaPct(parseColorSafe(c.dividerColor, 0xFF94A3B8), 55);
			char sepChar = "pipe".equals(c.sepStyle) ? '|' : ("dot".equals(c.sepStyle) ? '\u2022' : '\0');
			if (sepChar != '\0') {
				for (int p = text.indexOf(sepChar); p >= 0; p = text.indexOf(sepChar, p + 1)) {
					span.setSpan(new ForegroundColorSpan(divCol), p, p + 1, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
				}
			}
			if (fmt.tempStart >= 0 && fmt.tempEnd <= text.length()) {
				if (hot) {
					span.setSpan(new ForegroundColorSpan(0xFFF43F5E), fmt.tempStart, fmt.tempEnd,
							Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
				} else if (warm) {
					span.setSpan(new ForegroundColorSpan(0xFFF59E0B), fmt.tempStart, fmt.tempEnd,
							Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
				}
			}
			if (fmt.currStart >= 0 && fmt.currEnd <= text.length()
					&& lastBatteryCurrentMa != Integer.MIN_VALUE && lastBatteryCurrentMa > 0) {
				span.setSpan(new ForegroundColorSpan(0xFF34D399), fmt.currStart, fmt.currEnd,
						Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
			}
			hud.setText(span);
		}
		if (severity != lastBurdenHudSeverity && burdenHudBg != null) {
			lastBurdenHudSeverity = severity;
			applyBurdenHudBorder(hud, severity);
		}
	}

	public void notifyUserInteraction(@NonNull String source) {
		if (!attached || !resumed) return;
		long now = SystemClock.uptimeMillis();
		lastActivityMs = now;
		if ((now - lastTouchNotifyMs) < TOUCH_REARM_MIN_MS && profile == RenderProfile.TOUCH_BOOST) {
			touchBoostUntilMs = now + TOUCH_BOOST_DURATION_MS;
			return;
		}
		lastTouchNotifyMs = now;
		touchBoostUntilMs = now + TOUCH_BOOST_DURATION_MS;
		pacerCleanFrames = 0;
		updateProfile(RenderProfile.TOUCH_BOOST, source);
		scheduleFramePacer();

		mainHandler.removeCallbacks(touchBoostExpiryRunnable);
		mainHandler.postDelayed(touchBoostExpiryRunnable, TOUCH_BOOST_DURATION_MS + 20L);
		mainHandler.removeCallbacks(idleTransitionRunnable);
		mainHandler.postDelayed(idleTransitionRunnable, IDLE_TRANSITION_MS);
	}

	public void setVideoPlaybackActive(boolean active, @NonNull String source) {
		if (active && cockpitVisible && "web_video".equals(source)) {
			return;
		}
		if (active) {
			activeVideoSources.add(source);
		} else {
			if ("yt_suspend".equals(source)) {
				activeVideoSources.remove("yt_car_fs");
				activeVideoSources.remove("yt_video");
			} else if ("video_surface".equals(source)) {
				activeVideoSources.remove("video_mode");
				activeVideoSources.remove("exo_video");
				activeVideoSources.remove("vlc_video");
			} else {
				activeVideoSources.remove(source);
			}
		}
		boolean nextActive = !activeVideoSources.isEmpty();
		if (this.videoPlaybackActive == nextActive) return;
		this.videoPlaybackActive = nextActive;
		if (attached && resumed) {
			Log.i("[CAR][SMART_RENDER][" + MODULE_VER + "] Video state -> " + nextActive + " (src=" + source + ")");
			recomputeProfileAndSchedule();
		}
	}

	public void setCockpitVisible(boolean visible) {
		if (this.cockpitVisible == visible) return;
		this.cockpitVisible = visible;
		if (attached && resumed) {
			recomputeProfileAndSchedule();
		}
	}

	/**
	 * Schedules non-critical UI work (theme polish, diagnostic snapshots, toolbar tweaks)
	 * into the frame-budgeted VSync queue during Car sessions so touch/tab frames stay 60fps.
	 * On Phone-only sessions, posts directly on the main handler with zero extra latency.
	 */
	public void postDeferredUiWork(@NonNull String key, @NonNull Runnable task) {
		if (!attached || !resumed) {
			mainHandler.post(task);
			return;
		}
		deferredQueue.put(key, task);
		scheduleDeferredDrain();
	}

	private void scheduleDeferredDrain() {
		if (deferredDrainScheduled || deferredQueue.isEmpty()) return;
		deferredDrainScheduled = true;
		Choreographer.getInstance().postFrameCallback(deferredDrainCallback);
	}

	private void scheduleFramePacer() {
		if (!attached || !resumed || pacerActive) return;
		pacerActive = true;
		Choreographer.getInstance().postFrameCallback(framePacerCallback);
	}

	private void recomputeProfileAndSchedule() {
		if (!attached || !resumed) return;
		long now = SystemClock.uptimeMillis();
		RenderProfile target;
		if (now < touchBoostUntilMs) {
			target = RenderProfile.TOUCH_BOOST;
		} else if (cockpitVisible) {
			target = RenderProfile.COCKPIT_LIVE;
		} else if (videoPlaybackActive) {
			target = RenderProfile.VIDEO_PLAYBACK;
		} else if ((now - lastActivityMs) >= IDLE_TRANSITION_MS) {
			target = RenderProfile.IDLE_STATIC;
		} else {
			target = RenderProfile.COCKPIT_LIVE;
		}
		updateProfile(target, "auto");
		if (target != RenderProfile.TOUCH_BOOST && !deferredQueue.isEmpty()) {
			scheduleDeferredDrain();
		}
	}

	private void updateProfile(@NonNull RenderProfile target, @NonNull String reason) {
		if (this.profile == target) return;
		RenderProfile prev = this.profile;
		this.profile = target;
		Log.d("[CAR][SMART_RENDER] Profile | " + prev + " -> " + target + " (" + reason + ")");
	}

	private long getWatchdogIntervalMs() {
		return switch (profile) {
			case TOUCH_BOOST -> WATCHDOG_TOUCH_MS;
			case COCKPIT_LIVE -> WATCHDOG_COCKPIT_MS;
			case VIDEO_PLAYBACK -> WATCHDOG_VIDEO_MS;
			case IDLE_STATIC -> WATCHDOG_IDLE_MS;
		};
	}

	@Nullable
	private Handler ensureMetricsHandler() {
		synchronized (metricsThreadLock) {
			if (metricsHandler != null && metricsThread != null && metricsThread.isAlive()) {
				return metricsHandler;
			}
			try {
				HandlerThread ht = new HandlerThread("PermataRenderMetrics", Process.THREAD_PRIORITY_BACKGROUND);
				ht.start();
				Looper looper = ht.getLooper();
				if (looper != null) {
					metricsThread = ht;
					metricsHandler = new Handler(looper);
					return metricsHandler;
				}
			} catch (Throwable ignored) {}
			return null;
		}
	}

	private void stopMetricsThread() {
		synchronized (metricsThreadLock) {
			metricsSampleQueued = false;
			if (metricsHandler != null) {
				try { metricsHandler.removeCallbacksAndMessages(null); } catch (Throwable ignored) {}
				metricsHandler = null;
			}
			if (metricsThread != null) {
				try {
					if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.JELLY_BEAN_MR2) {
						metricsThread.quitSafely();
					} else {
						metricsThread.quit();
					}
				} catch (Throwable ignored) {}
				metricsThread = null;
			}
		}
	}

	private void requestAsyncThermalSample(boolean force) {
		long now = SystemClock.uptimeMillis();
		long minGapMs = burdenHudEnabled ? 2_500L : 5_000L;
		if (!force && (now - lastThermalCheckMs) < minGapMs) return;
		if (metricsSampleQueued) return;
		final Context ctx = (appCtxRef != null) ? appCtxRef.get() : null;
		if (ctx == null) return;
		Handler mh = ensureMetricsHandler();
		if (mh == null) return;
		lastThermalCheckMs = now;
		metricsSampleQueued = true;
		final boolean hudOn = burdenHudEnabled;
		mh.post(() -> sampleThermalStatusWorker(ctx, hudOn));
	}

	private void sampleThermalStatusWorker(@NonNull Context ctx, boolean hudOn) {
		try {
			if (!attached) return;
			long now = SystemClock.uptimeMillis();

			// 1) App process CPU% normalized to total device CPU capacity (0..100% across all cores) & JVM Heap (MB)
			try {
				long cpuMs = Process.getElapsedCpuTime();
				long wallNow = SystemClock.elapsedRealtime();
				long prevCpu = lastProcCpuMs;
				long prevWall = lastProcWallMs;
				if (prevCpu >= 0L && prevWall > 0L) {
					long dWall = wallNow - prevWall;
					long dCpu = cpuMs - prevCpu;
					if (dWall >= 1_000L && dCpu >= 0L) {
						lastAppCpuCorePct = (int) Math.min(999L, Math.round((dCpu * 100.0) / dWall));
						lastAppCpuTotalPct = (int) Math.min(100L,
								Math.round((dCpu * 100.0) / (dWall * (double) cpuCoreCount)));
					}
				}
				lastProcCpuMs = cpuMs;
				lastProcWallMs = wallNow;
				Runtime rt = Runtime.getRuntime();
				lastAppHeapMb = (int) Math.max(0L, (rt.totalMemory() - rt.freeMemory()) >> 20);
			} catch (Throwable ignored) {}

			// 2) Battery temperature (sticky intent) & live current draw/charge (mA) - off UI thread (zero Binder stalls)
			if (hudOn) {
				int battStatus = BatteryManager.BATTERY_STATUS_UNKNOWN;
				try {
					Intent bi = ctx.registerReceiver(null, new IntentFilter(Intent.ACTION_BATTERY_CHANGED));
					if (bi != null) {
						battStatus = bi.getIntExtra(BatteryManager.EXTRA_STATUS, BatteryManager.BATTERY_STATUS_UNKNOWN);
						int tempTenths = bi.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, Integer.MIN_VALUE);
						if (tempTenths != Integer.MIN_VALUE && tempTenths > -500 && tempTenths < 1200) {
							lastBatteryTempC = tempTenths / 10.0f;
						}
					}
				} catch (Throwable ignored) {}
				try {
					BatteryManager bm = (BatteryManager) ctx.getSystemService(Context.BATTERY_SERVICE);
					if (bm != null) {
						int rawCurr = bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CURRENT_NOW);
						if (rawCurr != Integer.MIN_VALUE && rawCurr != Integer.MAX_VALUE && rawCurr != 0) {
							int ma = (Math.abs(rawCurr) > 10_000) ? Math.round(rawCurr / 1000f) : rawCurr;
							if (battStatus == BatteryManager.BATTERY_STATUS_DISCHARGING && ma > 0) {
								ma = -ma;
							} else if (battStatus == BatteryManager.BATTERY_STATUS_CHARGING && ma < 0) {
								ma = -ma;
							}
							lastBatteryCurrentMa = ma;
						}
					}
				} catch (Throwable ignored) {}
			}

			// 3) OS Thermal Status (API 29+) & rate-limited Thermal Headroom forecast (API 30+)
			boolean thermalEscalated = false;
			if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
				try {
					PowerManager pm = (PowerManager) ctx.getSystemService(Context.POWER_SERVICE);
					if (pm != null) {
						if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R
								&& (lastHeadroomCheckMs == 0L || (now - lastHeadroomCheckMs) >= THERMAL_HEADROOM_INTERVAL_MS)) {
							lastHeadroomCheckMs = now;
							try {
								float hr = pm.getThermalHeadroom(10);
								if (!Float.isNaN(hr) && hr >= 0f) {
									thermalHeadroom = hr;
								}
							} catch (Throwable ignored) {}
						}
						int status = pm.getCurrentThermalStatus();
						int nextLevel = (status >= PowerManager.THERMAL_STATUS_SEVERE) ? 2
								: (status >= PowerManager.THERMAL_STATUS_MODERATE ? 1 : 0);
						if (nextLevel != thermalLevel) {
							int prevLevel = thermalLevel;
							thermalLevel = nextLevel;
							Log.i("[CAR][SMART_RENDER] Thermal Governor | level=" + prevLevel + " -> " + nextLevel
									+ " (osStatus=" + status + ")");
							thermalEscalated = (nextLevel >= 1);
						}
					}
				} catch (Throwable ignored) {}
			}

			// 4) Proactive OS Memory Guard (Android 14/15/16+ compatible ��� runs off UI thread)
			sampleMemoryInfoSnapshot(ctx);
			long availMb = lastAvailMemMb;
			long threshMb = lastMemThresholdMb;
			boolean lowMem = lastLowMemoryFlag;
			int nextMemLevel = 0;
			if (lowMem || (availMb > 0L && availMb <= Math.max(threshMb + 48L, 260L))) {
				nextMemLevel = 2;
			} else if (availMb > 0L && availMb <= Math.max(threshMb + 160L, 450L)) {
				nextMemLevel = 1;
			}
			int prevMemLevel = memoryPressureLevel;
			boolean shouldNotifyMem = (nextMemLevel >= 1)
					&& (nextMemLevel > prevMemLevel || (now - lastMemPressureNotifyMs) >= 20_000L);
			if (nextMemLevel != prevMemLevel) {
				memoryPressureLevel = nextMemLevel;
				if (nextMemLevel >= 1) {
					Log.w("[CAR][MEM_GUARD][" + MODULE_VER + "] Memory pressure | level="
							+ prevMemLevel + " -> " + nextMemLevel
							+ ", availMb=" + availMb + "/" + lastTotalMemMb
							+ ", threshMb=" + threshMb
							+ ", lowMem=" + lowMem
							+ ", javaMb=" + lastAppHeapMb
							+ ", nativeMb=" + lastNativeHeapMb
							+ ", thermal=" + thermalLevel);
				} else {
					Log.i("[CAR][MEM_GUARD][" + MODULE_VER + "] Memory pressure recovered | availMb="
							+ availMb + "/" + lastTotalMemMb);
				}
			}
			if (shouldNotifyMem) {
				dispatchMemoryPressure(nextMemLevel, availMb, "am_meminfo");
			}

			final boolean logThermalSpike = thermalEscalated;
			if (logThermalSpike || (hudOn && attached && resumed)) {
				mainHandler.post(() -> {
					if (!attached || !resumed) return;
					long uiNow = SystemClock.uptimeMillis();
					if (logThermalSpike) {
						maybeLogBurdenSpike(uiNow, "thermal_throttle", getEffectiveTouchLagMs(uiNow));
					}
					if (burdenHudEnabled) {
						scheduleBurdenHudRefresh(uiNow);
					}
				});
			}
		} finally {
			metricsSampleQueued = false;
		}
	}

	private void stopCallbacks() {
		burdenHudRefreshPending = false;
		mainHandler.removeCallbacksAndMessages(null);
		if (stallCheckScheduled) {
			Choreographer.getInstance().removeFrameCallback(stallCheckCallback);
			stallCheckScheduled = false;
		}
		if (layoutPumpScheduled) {
			Choreographer.getInstance().removeFrameCallback(layoutPumpCallback);
			layoutPumpScheduled = false;
		}
		if (pacerActive) {
			Choreographer.getInstance().removeFrameCallback(framePacerCallback);
			pacerActive = false;
		}
		if (deferredDrainScheduled) {
			Choreographer.getInstance().removeFrameCallback(deferredDrainCallback);
			deferredDrainScheduled = false;
		}
		stallConfirmFrames = 0;
		pumpCleanFrames = 0;
		lastPacerFrameNs = 0L;
	}

	private void removePreDrawGuard() {
		View prev = getDecorView();
		if (prev != null && preDrawListener != null) {
			try {
				ViewTreeObserver vto = prev.getViewTreeObserver();
				if (vto.isAlive()) vto.removeOnPreDrawListener(preDrawListener);
			} catch (Throwable ignored) {}
		}
		preDrawListener = null;
	}

	@Nullable
	private View getDecorView() {
		return (decorRef != null) ? decorRef.get() : null;
	}

	private void scheduleStallCheck() {
		if (!attached || !resumed || stallCheckScheduled) return;
		stallCheckScheduled = true;
		Choreographer.getInstance().postFrameCallback(stallCheckCallback);
	}

	private void startLayoutPump() {
		if (!attached || !resumed || !viewRootLayoutStalled) return;
		pumpCleanFrames = 0;
		scheduleNextLayoutPumpFrame();
	}

	private void scheduleNextLayoutPumpFrame() {
		if (!attached || !resumed || !viewRootLayoutStalled || layoutPumpScheduled) return;
		layoutPumpScheduled = true;
		Choreographer.getInstance().postFrameCallback(layoutPumpCallback);
	}

	/**
	 * Attempts fast subtree-only layout on fixed-bounds containers (frame_layout, tool_bar,
	 * nav_bar, control_panel) before falling back to a full DecorView measure/layout pass.
	 * Returns true if targeted layout resolved all dirty views without full-window reflow.
	 */
	private boolean performSmartLayoutPass(@NonNull View decor) {
		if (forcingLayout) return false;
		if (!decor.isLayoutRequested()) {
			int[] candidateIds = new int[]{R.id.frame_layout, R.id.tool_bar, R.id.nav_bar, R.id.control_panel};
			boolean touchedAny = false;
			forcingLayout = true;
			try {
				for (int id : candidateIds) {
					View sub = decor.findViewById(id);
					if (sub == null || sub.getVisibility() != View.VISIBLE
							|| sub.getWidth() <= 0 || sub.getHeight() <= 0) {
						continue;
					}
					if (!markDirtyPathsForForceLayout(sub)) continue;
					int wSpec = View.MeasureSpec.makeMeasureSpec(sub.getWidth(), View.MeasureSpec.EXACTLY);
					int hSpec = View.MeasureSpec.makeMeasureSpec(sub.getHeight(), View.MeasureSpec.EXACTLY);
					sub.measure(wSpec, hSpec);
					sub.layout(sub.getLeft(), sub.getTop(), sub.getRight(), sub.getBottom());
					sub.invalidate();
					touchedAny = true;
				}
			} catch (Throwable t) {
				Log.w(t, "[CAR][SMART_RENDER] Targeted subtree layout failed");
			} finally {
				forcingLayout = false;
			}
			if (touchedAny && findFirstDirtyVisibleView(decor) == null) {
				return true;
			}
		}
		forceFullWindowLayout(decor);
		return false;
	}

	private void forceFullWindowLayout(@NonNull View decor) {
		if (forcingLayout) return;
		int w = decor.getWidth();
		int h = decor.getHeight();
		if (w <= 0 || h <= 0) return;
		if (!markDirtyPathsForForceLayout(decor)) return;
		forcingLayout = true;
		try {
			int wSpec = View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.EXACTLY);
			int hSpec = View.MeasureSpec.makeMeasureSpec(h, View.MeasureSpec.EXACTLY);
			decor.measure(wSpec, hSpec);
			decor.layout(decor.getLeft(), decor.getTop(), decor.getRight(), decor.getBottom());
			decor.invalidate();
		} catch (Throwable t) {
			Log.w(t, "[CAR][SMART_RENDER] forceFullWindowLayout failed");
		} finally {
			forcingLayout = false;
		}
	}

	private static final int[] TOP_CONTAINER_IDS = new int[]{
			R.id.frame_layout, R.id.tool_bar, R.id.nav_bar, R.id.control_panel
	};

	private static boolean hasTopContainerLayoutRequest(@NonNull View decor) {
		if (decor.isLayoutRequested()) return true;
		for (int id : TOP_CONTAINER_IDS) {
			View sub = decor.findViewById(id);
			if (sub != null && sub.getVisibility() == View.VISIBLE && sub.isLayoutRequested()) {
				return true;
			}
		}
		return false;
	}

	@Nullable
	private View findFirstDirtyVisibleView(@NonNull View v) {
		if (v.getVisibility() != View.VISIBLE) return null;
		TextView hud = (burdenHudRef != null) ? burdenHudRef.get() : null;
		if (v == hud) return null;
		if (v.isLayoutRequested()) return v;
		if (v instanceof ViewGroup vg) {
			for (int i = 0, n = vg.getChildCount(); i < n; i++) {
				View dirty = findFirstDirtyVisibleView(vg.getChildAt(i));
				if (dirty != null) return dirty;
			}
		}
		return null;
	}

	private static boolean markDirtyPathsForForceLayout(@NonNull View v) {
		if (v.getVisibility() != View.VISIBLE) return false;
		boolean dirty = v.isLayoutRequested();
		if (v instanceof ViewGroup vg) {
			for (int i = 0, n = vg.getChildCount(); i < n; i++) {
				if (markDirtyPathsForForceLayout(vg.getChildAt(i))) {
					dirty = true;
				}
			}
		}
		if (dirty) {
			v.forceLayout();
		}
		return dirty;
	}

	private boolean tryUnstickViewRoot(@NonNull View decor) {
		ViewParent vp = decor.getParent();
		if (vp == null) return false;
		boolean unstopped = false;
		boolean needUnstop = true;
		try {
			Field f = vp.getClass().getDeclaredField("mStopped");
			f.setAccessible(true);
			needUnstop = Boolean.TRUE.equals(f.get(vp));
		} catch (Throwable ignored) {}
		if (needUnstop) {
			try {
				Method m = vp.getClass().getDeclaredMethod("setWindowStopped", boolean.class);
				m.setAccessible(true);
				m.invoke(vp, false);
				unstopped = true;
			} catch (Throwable ignored) {}
		}
		try {
			vp.requestLayout();
		} catch (Throwable ignored) {}
		return unstopped;
	}

	private String describeViewRootState(@NonNull View decor) {
		ViewParent vp = decor.getParent();
		String mStopped = "n/a";
		if (vp != null) {
			try {
				Field f = vp.getClass().getDeclaredField("mStopped");
				f.setAccessible(true);
				mStopped = String.valueOf(f.get(vp));
			} catch (Throwable t) {
				mStopped = "blocked";
			}
		}
		View root = decor.findViewById(R.id.main_activity);
		return "decor=" + decor.getWidth() + "x" + decor.getHeight()
				+ "(vis=" + decor.getVisibility()
				+ ",req=" + decor.isLayoutRequested()
				+ ",inLayout=" + decor.isInLayout() + ")"
				+ ", rootReq=" + (root != null && root.isLayoutRequested())
				+ ", vp=" + (vp != null ? vp.getClass().getSimpleName() : "null")
				+ "(req=" + (vp != null && vp.isLayoutRequested())
				+ ",mStopped=" + mStopped + ")";
	}
}
