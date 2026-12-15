package my.app.permata.ui.activity;
// [PERMATA_VER] CSRE-v3.4 | 2026-12-16 | Lock fixed-width monospace columns (| xx fps | xxxx ms | xxx % | xxx MB | xx °C | +/-xxxx mA |) with exact paint-measured width & normalize appCpu% across all CPU cores (0..100%) using elapsedRealtime with pause/detach baseline reset

import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.BatteryManager;
import android.os.Build;
import android.os.Handler;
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
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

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
	public static final String MODULE_VER = "CSRE-v3.4";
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
	private static final long TOUCH_LAG_SPIKE_LOG_MS = 100L;
	private static final long BURDEN_SPIKE_LOG_COOLDOWN_MS = 5_000L;
	private static final long BURDEN_HUD_MIN_REDRAW_MS = 500L;
	private static final long HUD_POLL_INTERVAL_MS = 3_000L;
	private static final long THERMAL_HEADROOM_INTERVAL_MS = 15_000L;
	private static final long TOUCH_PEAK_HOLD_MS = 3_000L;
	private static final String HUD_WIDTH_SAMPLE =
			"● | 88 fps | 8888 ms | 888 % | 888 MB | 88 °C | -8888 mA |";

	private volatile boolean burdenHudPrefLoaded;
	private volatile boolean burdenHudEnabled;
	@Nullable private WeakReference<TextView> burdenHudRef;
	@Nullable private GradientDrawable burdenHudBg;
	private String lastBurdenHudText = "";
	private int lastBurdenHudSeverity = -1;
	private long lastBurdenHudDrawMs;
	private boolean burdenHudRefreshPending;

	private long lastTouchLagMs;
	private long recentPeakTouchLagMs;
	private long recentPeakTouchLagAtMs;
	private long lastBurdenSpikeLogMs;
	private float thermalHeadroom = Float.NaN;
	private long lastHeadroomCheckMs;
	private float lastBatteryTempC = Float.NaN;
	private int lastBatteryCurrentMa = Integer.MIN_VALUE;
	private final int cpuCoreCount = Math.max(1, Runtime.getRuntime().availableProcessors());
	private long lastProcCpuMs = -1L;
	private long lastProcWallMs = -1L;
	private int lastAppCpuCorePct = -1;
	private int lastAppCpuTotalPct = -1;
	private int lastAppHeapMb = -1;

	// Thermal & Jank Shield state
	private int thermalLevel; // 0=normal, 1=elevated(moderate), 2=critical(severe+)
	private long lastThermalCheckMs;
	public static final float TARGET_CAR_FPS = 60.0f;
	private static final int SAMPLES_TO_ADAPT_30HZ = 6;
	private static final int SAMPLES_TO_PROMOTE_60HZ = 12;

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

	private final Runnable touchBoostExpiryRunnable = this::recomputeProfileAndSchedule;
	private final Runnable idleTransitionRunnable = this::recomputeProfileAndSchedule;
	private final Runnable burdenHudRefreshRunnable = () -> {
		burdenHudRefreshPending = false;
		updateBurdenHudView(SystemClock.uptimeMillis());
	};
	private final Runnable thermalPollRunnable = new Runnable() {
		@Override
		public void run() {
			if (!attached || !resumed) return;
			sampleThermalStatus();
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
					// - Adapt cleanly to 30Hz after 6 consecutive ~33.3ms frames without tripping Jank Shield
					// - Require 12 consecutive <22ms frames before promoting back to 60Hz to stop ping-pong
					boolean isClean30HzVSync = (displayRefreshHz > 40.0 && dtMs >= 31.0 && dtMs <= 36.5);
					if (isClean30HzVSync) {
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
		if (stallConfirmFrames == 1) {
			scheduleStallCheck();
			return;
		}
		if (stallConfirmFrames == 2) {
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
		return attached && (thermalLevel >= 1 || isJankShieldActive());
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

	public void attach(@NonNull Context ctx, @Nullable View decorView) {
		appCtxRef = new WeakReference<>(ctx.getApplicationContext());
		loadBurdenHudPrefIfNeeded(ctx);
		attached = true;
		adaptive30HzActive = false;
		pacing30HzSamples = 0;
		pacing60HzSamples = 0;
		lastActivityMs = SystemClock.uptimeMillis();
		attachDecorView(decorView);
		detectDisplayRefreshRate(decorView);
		sampleThermalStatus();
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
		loggedCurrentStall = false;
		lastPreDrawDeepScanMs = 0L;
		loadBurdenHudPrefIfNeeded(ctx);
		attachDecorView(decorView);
		detectDisplayRefreshRate(decorView);
		notifyUserInteraction("car_resume");
		sampleThermalStatus();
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
		lastProcCpuMs = -1L;
		lastProcWallMs = -1L;
		stopCallbacks();
		TextView hud = (burdenHudRef != null) ? burdenHudRef.get() : null;
		if (hud != null) hud.setVisibility(View.GONE);
	}

	public void detach() {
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
		lastProcCpuMs = -1L;
		lastProcWallMs = -1L;
		stopCallbacks();
		detachBurdenHudView();
		removePreDrawGuard();
		decorRef = null;
		deferredQueue.clear();
		Log.i("[CAR][SMART_RENDER][" + MODULE_VER + "] Engine detached");
	}

	private void loadBurdenHudPrefIfNeeded(@Nullable Context ctx) {
		if (burdenHudPrefLoaded || ctx == null) return;
		try {
			SharedPreferences sp = ctx.getApplicationContext()
					.getSharedPreferences(BURDEN_PREFS_NAME, Context.MODE_PRIVATE);
			burdenHudEnabled = sp.getBoolean(KEY_BURDEN_HUD_ENABLED, false);
			burdenHudPrefLoaded = true;
		} catch (Throwable ignored) {}
	}

	public boolean isBurdenHudEnabled(@Nullable Context ctx) {
		loadBurdenHudPrefIfNeeded(ctx);
		return burdenHudEnabled;
	}

	public void setBurdenHudEnabled(@Nullable Context ctx, boolean enabled) {
		burdenHudEnabled = enabled;
		burdenHudPrefLoaded = true;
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
			if (enabled && attached && resumed) {
				lastThermalCheckMs = 0L;
				sampleThermalStatus();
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
			updateBurdenHudView(SystemClock.uptimeMillis());
			return;
		}
		detachBurdenHudView();

		Context ctx = host.getContext();
		float density = ctx.getResources().getDisplayMetrics().density;
		int hPx = Math.round(24f * density);
		int padHPx = Math.round(7f * density);
		int marginTop = Math.round(8f * density);
		int marginEnd = Math.round(10f * density);

		GradientDrawable bg = new GradientDrawable();
		bg.setShape(GradientDrawable.RECTANGLE);
		bg.setCornerRadius(12f * density);
		bg.setColor(0xCC0B111E);
		bg.setStroke(Math.max(1, Math.round(1.2f * density)), 0x9910B981);
		burdenHudBg = bg;

		TextView tv = new TextView(ctx);
		tv.setBackground(bg);
		tv.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
		tv.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 8.8f);
		tv.setTextColor(0xFFF1F5F9);
		tv.setGravity(Gravity.CENTER);
		tv.setSingleLine(true);
		tv.setIncludeFontPadding(false);
		tv.setPadding(padHPx, 0, padHPx, 0);
		tv.setClickable(false);
		tv.setFocusable(false);
		tv.setLongClickable(false);
		tv.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
		if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
			tv.setElevation(24f * density);
		}

		// Measure locked worst-case template ONCE so pill hugs content tightly and
		// fixed EXACTLY dimensions ensure TextView.setText() NEVER triggers requestLayout()!
		int measuredW = Math.round(tv.getPaint().measureText(HUD_WIDTH_SAMPLE))
				+ (padHPx * 2) + Math.round(6f * density);
		int minW = Math.round(290f * density);
		int wPx = Math.max(minW, measuredW);
		if (host.getWidth() > 0) {
			wPx = Math.min(wPx, Math.round(host.getWidth() * 0.78f));
		}
		FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(wPx, hPx, Gravity.TOP | Gravity.END);
		lp.topMargin = marginTop;
		lp.rightMargin = marginEnd;
		host.addView(tv, lp);
		tv.bringToFront();
		burdenHudRef = new WeakReference<>(tv);
		lastBurdenHudText = "";
		lastBurdenHudSeverity = -1;
		updateBurdenHudView(SystemClock.uptimeMillis());
	}

	private void detachBurdenHudView() {
		burdenHudRefreshPending = false;
		mainHandler.removeCallbacks(burdenHudRefreshRunnable);
		TextView hud = (burdenHudRef != null) ? burdenHudRef.get() : null;
		burdenHudRef = null;
		burdenHudBg = null;
		lastBurdenHudText = "";
		lastBurdenHudSeverity = -1;
		if (hud != null) {
			try {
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

		String fpsNum = String.format(java.util.Locale.US, "%2d", clampedFps);
		String msNum = String.format(java.util.Locale.US, "%4d", clampedMs);
		String cpuNum = (lastAppCpuTotalPct >= 0)
				? String.format(java.util.Locale.US, "%3d", Math.max(0, Math.min(100, lastAppCpuTotalPct)))
				: " --";
		String heapNum = (clampedHeap >= 0)
				? String.format(java.util.Locale.US, "%3d", clampedHeap)
				: " --";
		String tempNum = Float.isNaN(lastBatteryTempC)
				? "--"
				: String.format(java.util.Locale.US, "%2d", Math.max(0, Math.min(99, Math.round(lastBatteryTempC))));
		String currNum;
		if (lastBatteryCurrentMa == Integer.MIN_VALUE) {
			currNum = "   --";
		} else {
			int clampedCurr = Math.max(-9999, Math.min(9999, lastBatteryCurrentMa));
			currNum = (clampedCurr == 0)
					? "    0"
					: String.format(java.util.Locale.US, "%+5d", clampedCurr);
		}

		// Strictly locked 58-char monospace template:
		// "● | xx fps | xxxx ms | xxx % | xxx MB | xx °C | +/-xxxx mA |"
		String tempSlot = tempNum + " °C";
		String currSlot = currNum + " mA";
		String prefixBeforeTemp = "● | " + fpsNum + " fps | " + msNum + " ms | "
				+ cpuNum + " % | " + heapNum + " MB | ";
		int tempStart = prefixBeforeTemp.length();
		int tempEnd = tempStart + tempSlot.length();
		int currStart = tempEnd + 3; // skips " | "
		int currEnd = currStart + currSlot.length();
		String text = prefixBeforeTemp + tempSlot + " | " + currSlot + " |";
		int dotCol = (severity == 2) ? 0xFFF43F5E : (severity == 1 ? 0xFFF59E0B : 0xFF10B981);

		if (!text.equals(lastBurdenHudText) || severity != lastBurdenHudSeverity) {
			lastBurdenHudText = text;
			SpannableString span = new SpannableString(text);
			span.setSpan(new ForegroundColorSpan(dotCol), 0, 1, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
			for (int p = text.indexOf('|'); p >= 0; p = text.indexOf('|', p + 1)) {
				span.setSpan(new ForegroundColorSpan(0x7794A3B8), p, p + 1, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
			}
			if (hot) {
				span.setSpan(new ForegroundColorSpan(0xFFF43F5E), tempStart, tempEnd,
						Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
			} else if (warm) {
				span.setSpan(new ForegroundColorSpan(0xFFF59E0B), tempStart, tempEnd,
						Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
			}
			if (lastBatteryCurrentMa != Integer.MIN_VALUE && lastBatteryCurrentMa > 0) {
				span.setSpan(new ForegroundColorSpan(0xFF34D399), currStart, currEnd,
						Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
			}
			hud.setText(span);
		}
		if (severity != lastBurdenHudSeverity && burdenHudBg != null) {
			lastBurdenHudSeverity = severity;
			float density = hud.getResources().getDisplayMetrics().density;
			int strokeCol = (severity == 2) ? 0xCCF43F5E : (severity == 1 ? 0xCCF59E0B : 0x9910B981);
			burdenHudBg.setStroke(Math.max(1, Math.round(1.2f * density)), strokeCol);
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
		} else if (videoPlaybackActive) {
			target = RenderProfile.VIDEO_PLAYBACK;
		} else if (cockpitVisible) {
			target = RenderProfile.COCKPIT_LIVE;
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

	private void sampleThermalStatus() {
		long now = SystemClock.uptimeMillis();
		long minGapMs = burdenHudEnabled ? 1_500L : 5_000L;
		if ((now - lastThermalCheckMs) < minGapMs) return;
		lastThermalCheckMs = now;
		Context ctx = (appCtxRef != null) ? appCtxRef.get() : null;
		if (ctx == null) return;

		// 1) App process CPU% normalized to total device CPU capacity (0..100% across all cores) & JVM Heap (MB)
		try {
			long cpuMs = Process.getElapsedCpuTime();
			long wallNow = SystemClock.elapsedRealtime();
			if (lastProcCpuMs >= 0L && lastProcWallMs > 0L) {
				long dWall = wallNow - lastProcWallMs;
				long dCpu = cpuMs - lastProcCpuMs;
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

		// 2) Battery temperature (sticky intent) & live current draw/charge (mA, OEM-normalized)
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

		// 3) OS Thermal Status (API 29+) & rate-limited Thermal Headroom forecast (API 30+)
		if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return;
		try {
			PowerManager pm = (PowerManager) ctx.getSystemService(Context.POWER_SERVICE);
			if (pm == null) return;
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
				if (nextLevel >= 1) {
					maybeLogBurdenSpike(now, "thermal_throttle", getEffectiveTouchLagMs(now));
				}
			}
		} catch (Throwable ignored) {}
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
		try {
			Method m = vp.getClass().getDeclaredMethod("setWindowStopped", boolean.class);
			m.setAccessible(true);
			m.invoke(vp, false);
			unstopped = true;
		} catch (Throwable ignored) {}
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
