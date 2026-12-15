package my.app.permata.ui.activity;
// [PERMATA_VER] CSRE-v3.1 | 2026-12-15 | Eliminate false 30Hz Coolwalk Jank Shield bursts with 60Hz promotion hysteresis and O(1) top-container pre-draw/watchdog dirty checks when unstalled

import android.content.Context;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.os.SystemClock;
import android.view.Choreographer;
import android.view.Display;
import android.view.Surface;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewParent;
import android.view.ViewTreeObserver;
import android.view.Window;
import android.view.WindowManager;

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
	public static final String MODULE_VER = "CSRE-v3.1";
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
	private final Runnable thermalPollRunnable = new Runnable() {
		@Override
		public void run() {
			if (!attached || !resumed) return;
			sampleThermalStatus();
			mainHandler.postDelayed(this, THERMAL_POLL_INTERVAL_MS);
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
		}
	}

	public void attach(@NonNull Context ctx, @Nullable View decorView) {
		appCtxRef = new WeakReference<>(ctx.getApplicationContext());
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
		attachDecorView(decorView);
		detectDisplayRefreshRate(decorView);
		notifyUserInteraction("car_resume");
		sampleThermalStatus();

		mainHandler.removeCallbacks(watchdogPollRunnable);
		mainHandler.postDelayed(watchdogPollRunnable, WATCHDOG_TOUCH_MS);
		mainHandler.removeCallbacks(thermalPollRunnable);
		mainHandler.postDelayed(thermalPollRunnable, THERMAL_POLL_INTERVAL_MS);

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
		stopCallbacks();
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
		stopCallbacks();
		removePreDrawGuard();
		decorRef = null;
		deferredQueue.clear();
		Log.i("[CAR][SMART_RENDER][" + MODULE_VER + "] Engine detached");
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
		if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return;
		long now = SystemClock.uptimeMillis();
		if ((now - lastThermalCheckMs) < 5_000L) return;
		lastThermalCheckMs = now;
		Context ctx = (appCtxRef != null) ? appCtxRef.get() : null;
		if (ctx == null) return;
		try {
			PowerManager pm = (PowerManager) ctx.getSystemService(Context.POWER_SERVICE);
			if (pm == null) return;
			int status = pm.getCurrentThermalStatus();
			int nextLevel = (status >= PowerManager.THERMAL_STATUS_SEVERE) ? 2
					: (status >= PowerManager.THERMAL_STATUS_MODERATE ? 1 : 0);
			if (nextLevel != thermalLevel) {
				Log.i("[CAR][SMART_RENDER] Thermal Governor | level=" + thermalLevel + " -> " + nextLevel
						+ " (osStatus=" + status + ")");
				thermalLevel = nextLevel;
			}
		} catch (Throwable ignored) {}
	}

	private void stopCallbacks() {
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
	private static View findFirstDirtyVisibleView(@NonNull View v) {
		if (v.getVisibility() != View.VISIBLE) return null;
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
