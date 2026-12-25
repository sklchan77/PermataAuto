package my.app.permata.auto;
// [PERMATA_VER] MSFS-v2.10 | 2026-12-25 | Fix MSFS-v2.9 bounce regression: never call finishCarApp() on CATEGORY_NAVIGATION MirrorServiceFS after MEDIA_SHOW_PLAYBACK_VIEW handoff (calling finishCarApp() causes AA CarAppHost to evict MainCarActivity and respawn MirrorServiceFS blank in the big Right pane); keep clean 220ms/450ms Tier-1 handoff pacing and log MediaPanelRouterService/minCarApiLevel manifest state on media tap

import static android.os.SystemClock.uptimeMillis;
import static android.view.MotionEvent.ACTION_DOWN;
import static android.view.MotionEvent.ACTION_MOVE;
import static android.view.MotionEvent.ACTION_UP;
import static androidx.core.graphics.drawable.IconCompat.createWithResource;

import android.content.ComponentName;
import android.content.Intent;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.os.Bundle;
import android.graphics.Rect;
import android.net.Uri;
import android.os.Looper;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.car.app.AppManager;
import androidx.car.app.CarAppService;
import androidx.car.app.CarContext;
import androidx.car.app.Screen;
import androidx.car.app.Session;
import androidx.car.app.SessionInfo;
import androidx.car.app.SurfaceCallback;
import androidx.car.app.SurfaceContainer;
import androidx.car.app.model.Action;
import androidx.car.app.model.ActionStrip;
import androidx.car.app.model.CarColor;
import androidx.car.app.model.CarIcon;
import androidx.car.app.model.Template;
import androidx.car.app.navigation.model.NavigationTemplate;
import androidx.car.app.validation.HostValidator;
import androidx.lifecycle.DefaultLifecycleObserver;
import androidx.lifecycle.LifecycleOwner;

import java.util.Locale;

import my.app.permata.PermataApplication;
import my.app.permata.action.KeyEventHandler;
import my.app.permata.R;
import my.app.permata.media.service.PermataMediaService;
import my.app.permata.ui.activity.CarSmartRenderEngine;
import my.app.utils.concurrent.HandlerExecutor;
import my.app.utils.function.Cancellable;
import my.app.utils.log.Log;

public class MirrorServiceFS extends CarAppService {
	public static final String MODULE_VER = "MSFS-v2.10";
	private static final long RESUME_REBIND_DELAY_MS = 150L;
	private static final long SHUTDOWN_REARM_TOUCH_MS = 1500L;
	private static final long MANUAL_SHUTDOWN_COOLDOWN_MS = 8000L;
	private static final long MEDIA_KEY_BLOCK_WINDOW_MS = 2000L;
	private static final long DEFERRED_FINISH_AFTER_TEMPLATE_MS = 300L;
	private static final long DEFERRED_FINISH_FALLBACK_MS = 500L;
	private static final long MANUAL_FINISH_SETTLE_MS = 120L;
	private static final long RECREATE_LOOP_BREAK_WINDOW_MS = 4500L;

	private MirrorDisplay md;
	static SurfaceContainer sc;
	static volatile boolean isScreenResumed = false;
	@Nullable private static volatile MirrorScreen activeScreen;

	private static volatile boolean manualShutdownActive = false;
	private static volatile boolean pausedAfterManualShutdown = false;
	private static volatile long manualShutdownUptime = 0L;
	private static volatile long lastAutoFinishUptime = 0L;

	static void onMirrorClosed() {
		MirrorScreen screen = activeScreen;
		if (screen != null) {
			screen.handleMirrorClosed();
		}
	}

	static void onManualShutdown() {
		manualShutdownActive = true;
		pausedAfterManualShutdown = false;
		manualShutdownUptime = uptimeMillis();
		isScreenResumed = false;
		MirrorScreen screen = activeScreen;
		if (screen != null) {
			screen.handleManualShutdown();
		}
	}

	private static boolean isOtherCarActivityForeground() {
		return MainCarActivity.activeInstance != null || MirrorActivity.isForeground;
	}

	private static boolean isMediaPlaybackViewIntent(@Nullable Intent intent) {
		if (intent == null) return false;
		String action = intent.getAction();
		if (action == null) return false;
		String upper = action.toUpperCase(Locale.US);
		return upper.contains("MEDIA_SHOW_PLAYBACK_VIEW")
				|| (upper.contains("MEDIA") && upper.contains("PLAYBACK"));
	}

	private static boolean isUnsolicitedNavigationIntent(@Nullable Intent intent) {
		if (intent == null) return false;
		if (isMediaPlaybackViewIntent(intent)) return false;
		String action = intent.getAction();
		if (action != null) {
			String upper = action.toUpperCase(Locale.US);
			if (upper.contains("NAVIGATE") || upper.contains("SEARCH") || upper.contains("VOICE")
					|| upper.contains("MEDIA") || upper.contains("PLAYBACK")) {
				return true;
			}
		}
		Uri data = intent.getData();
		if (data != null) {
			String scheme = data.getScheme();
			if (scheme != null) {
				String lower = scheme.toLowerCase(Locale.US);
				if ("geo".equals(lower) || "google.navigation".equals(lower)
						|| "http".equals(lower) || "https".equals(lower)) {
					return true;
				}
			}
		}
		return false;
	}

	private String describeRouterManifestState() {
		boolean mprsRegistered = false;
		int minCarApi = -1;
		try {
			PackageManager pm = getPackageManager();
			String pkg = getPackageName();
			try {
				pm.getServiceInfo(new ComponentName(pkg, "my.app.permata.auto.MediaPanelRouterService"), 0);
				mprsRegistered = true;
			} catch (Throwable ignored) {}
			ApplicationInfo ai = pm.getApplicationInfo(pkg, PackageManager.GET_META_DATA);
			Bundle meta = (ai != null) ? ai.metaData : null;
			if (meta != null && meta.containsKey("androidx.car.app.minCarApiLevel")) {
				minCarApi = meta.getInt("androidx.car.app.minCarApiLevel", -1);
			}
		} catch (Throwable ignored) {}
		return "mprsRegistered=" + mprsRegistered + ", minCarApi=" + minCarApi;
	}

	private static String describeIntent(@Nullable Intent intent) {
		if (intent == null) return "null";
		return "action=" + intent.getAction() + ", data=" + intent.getDataString();
	}

	@Override
	public void onCreate() {
		super.onCreate();
		// Never auto-clear manualShutdownActive inside onCreate(): Android Auto immediately re-creates
		// CATEGORY_NAVIGATION services after finishCarApp(), so clearing here would re-trigger mirroring.
		Log.i("[MIRROR_FS][LIFECYCLE][" + MODULE_VER + "] MirrorServiceFS.onCreate | type=FULLSCREEN_CAR_APP_SERVICE, manualShutdown="
				+ manualShutdownActive);
	}

	@Override
	public void onDestroy() {
		Log.i("[MIRROR_FS][LIFECYCLE] MirrorServiceFS.onDestroy");
		isScreenResumed = false;
		onMirrorClosed();
		activeScreen = null;
		AccessibilityEventDispatcherService.abortActiveGesture();
		SurfaceContainer oldSc = sc;
		sc = null;
		if (md != null) {
			if (oldSc != null) {
				md.releaseSurface(oldSc);
			}
			if (!MirrorActivity.isForeground) {
				MirrorDisplay.close();
			} else {
				md.release();
			}
			md = null;
		} else if (!MirrorActivity.isForeground && MirrorDisplay.getActiveInstance() != null) {
			MirrorDisplay.close();
		}
		super.onDestroy();
	}

	@Override
	public void onTaskRemoved(Intent rootIntent) {
		super.onTaskRemoved(rootIntent);
		boolean hasActiveSurface = !manualShutdownActive
				&& (MirrorDisplay.hasActiveSurface() || isScreenResumed || MirrorActivity.isForeground);
		boolean autoConnected = PermataApplication.get().isConnectedToAuto();
		Log.i("[MIRROR_FS][LIFECYCLE] MirrorServiceFS.onTaskRemoved | hasActiveSurface=" + hasActiveSurface
				+ ", autoConnected=" + autoConnected);

		if (hasActiveSurface || autoConnected) {
			Log.i("[MIRROR_FS][DECISION] Preserving MirrorServiceFS | reason=ACTIVE_CAR_SESSION");
			return;
		}

		AccessibilityEventDispatcherService.abortActiveGesture();
		onMirrorClosed();
		MirrorDisplay.close();
		isScreenResumed = false;
		md = null;
		sc = null;
		stopSelf();
	}

	@NonNull
	@Override
	public Session onCreateSession(@NonNull SessionInfo sessionInfo) {
		final int displayType = sessionInfo.getDisplayType();
		Log.i("[MIRROR_FS][LIFECYCLE][" + MODULE_VER + "] Full-Screen Mirror Session Created | displayType=" + displayType);
		return new Session() {
			private MirrorScreen screen;

			@NonNull
			@Override
			public Screen onCreateScreen(@NonNull Intent intent) {
				Log.i("[MIRROR_FS][LIFECYCLE][" + MODULE_VER + "] onCreateScreen | displayType=" + displayType
						+ ", " + describeIntent(intent));
				boolean mediaTap = (displayType == SessionInfo.DISPLAY_TYPE_MAIN && isMediaPlaybackViewIntent(intent));
				boolean unsolicited = !mediaTap && (displayType != SessionInfo.DISPLAY_TYPE_MAIN || isUnsolicitedNavigationIntent(intent));
				screen = new MirrorScreen(getCarContext(), displayType, intent, unsolicited, mediaTap);
				if (mediaTap) {
					Log.i("[MIRROR_FS][HANDOFF][" + MODULE_VER + "] Coolwalk Media Panel Tap intercepted in onCreateScreen -> Routing to Permata Auto | "
							+ describeIntent(intent) + ", " + describeRouterManifestState());
				} else if (unsolicited) {
					Log.w("[MIRROR_FS][DECISION][" + MODULE_VER + "] Deferring auto-finish for unsolicited CarAppService launch until after initial getTemplate | "
							+ describeIntent(intent));
				}
				return screen;
			}

			@Override
			public void onNewIntent(@NonNull Intent intent) {
				super.onNewIntent(intent);
				Log.i("[MIRROR_FS][LIFECYCLE][" + MODULE_VER + "] onNewIntent | displayType=" + displayType
						+ ", " + describeIntent(intent));
				if (screen != null) {
					screen.onHostNewIntent(intent);
				}
			}
		};
	}

	@NonNull
	@Override
	public HostValidator createHostValidator() {
		return HostValidator.ALLOW_ALL_HOSTS_VALIDATOR;
	}

	private final class MirrorScreen extends Screen implements SurfaceCallback {
		// Keep tap / drag-end coordinate armed for 2.5s for floating window handles
		private static final long RECENT_ANCHOR_TTL_MS = 2500L;
		// Keep Double-Tap / QuickScale coordinate armed for 3.0s without clicking or zooming
		private static final long SCALE_ANCHOR_TTL_MS = 3000L;
		private static final long SCALE_SETTLE_MS = 240L;
		private static final float MIN_PINCH_DELTA = 0.12f;
		private static final float MIN_TWO_FINGER_FOCUS_DRIFT_PX = 0.5f;

		private static final long SCROLL_LIFT_CENTER_MS = 340L;
		private static final long SCROLL_LIFT_ANCHORED_MS = 480L;
		private static final long SURFACE_TOOLBAR_REFRESH_DELAY_MS = 350L;
		private static final long RESUME_TOOLBAR_REFRESH_DELAY_MS = 250L;
		private static final long TOOLBAR_WAKE_COOLDOWN_MS = 1200L;
		private static final long TOOLBAR_TAP_REFRESH_INTERVAL_MS = 3000L;
		private static final int TOOLBAR_HIDE_INSET_DELTA_PX = 24;

		private final HandlerExecutor handler = PermataApplication.get().getHandler();
		private float scrollStartX;
		private float scrollStartY;
		private float scrollX;
		private float scrollY;
		private long scrollDownTime;
		private long scrollMoveTime;
		private Cancellable scrollUp;
		private Cancellable pendingResumeRebind;
		private Cancellable pendingToolbarRefresh;
		private Cancellable pendingFinishTask;
		private Cancellable pendingMediaHandoffTask;
		@Nullable private Rect lastVisibleArea;
		@Nullable private Rect lastStableArea;
		private long lastToolbarInvalidateUptime = 0L;

		// Persistent post-tap / Double-Tap / QuickScale / chained-drag anchor state
		private float anchorX = -1f;
		private float anchorY = -1f;
		private long anchorExpiryTime = 0L;
		private String anchorKind = "CENTER";

		// Double-Tap / QuickScale vs Two-Finger Pinch discriminator state
		private Cancellable pendingScale;
		private float scaleBurstStartX;
		private float scaleBurstStartY;
		private float scaleBurstFirstFactor = 1.0f;
		private float scaleBurstCumulative = 1.0f;
		private float scaleBurstMaxDrift = 0f;
		private int scaleBurstCount = 0;

		private boolean isAnchoredDrag = false;
		private final int sessionDisplayType;
		@Nullable private Intent launchIntent;
		private volatile boolean userConfirmedStart = false;
		private volatile boolean awaitingExplicitTapToStart = false;
		private volatile boolean pendingAutoFinish = false;
		private volatile boolean autoFinishScheduled = false;
		private volatile boolean initialTemplateServed = false;
		private volatile boolean screenDestroyed = false;
		private volatile boolean mediaHandoffActive = false;
		private volatile boolean mediaHandoffScheduled = false;
		@NonNull private volatile String pendingAutoFinishReason = "";

		MirrorScreen(@NonNull CarContext ctx, int displayType, @Nullable Intent initialIntent,
				boolean unsolicitedLaunch, boolean mediaPanelTapLaunch) {
			super(ctx);
			this.sessionDisplayType = displayType;
			this.launchIntent = initialIntent;
			if (mediaPanelTapLaunch) {
				this.mediaHandoffActive = true;
				MainCarActivity.requestRouteToActiveMedia("COOLWALK_MEDIA_PANEL_TAP");
			} else if (unsolicitedLaunch) {
				this.pendingAutoFinish = true;
				this.pendingAutoFinishReason = (displayType != SessionInfo.DISPLAY_TYPE_MAIN)
						? "NON_MAIN_DISPLAY" : "UNSOLICITED_NAV_INTENT";
			}
			activeScreen = this;
			ctx.getCarService(AppManager.class).setSurfaceCallback(this);
			getLifecycle().addObserver(new DefaultLifecycleObserver() {
				@Override
				public void onResume(@NonNull LifecycleOwner owner) {
					activeScreen = MirrorScreen.this;
					isScreenResumed = true;
					if (mediaHandoffActive) {
						handleMediaPanelHandoff("onResume");
						return;
					}
					if (pendingAutoFinish) {
						handleBlockedStart("onResume", pendingAutoFinishReason.isEmpty() ? "UNSOLICITED_NAV_INTENT" : pendingAutoFinishReason);
						return;
					}
					if (manualShutdownActive) {
						long elapsed = uptimeMillis() - manualShutdownUptime;
						boolean recentMediaKey = KeyEventHandler.isRecentNonMirrorMediaKey(MEDIA_KEY_BLOCK_WINDOW_MS);
						boolean activeMedia = MainCarActivity.liveInstance != null
								&& PermataMediaService.isActiveCarMediaPlaying();
						if (pausedAfterManualShutdown
								&& elapsed >= MANUAL_SHUTDOWN_COOLDOWN_MS
								&& !isOtherCarActivityForeground()
								&& !recentMediaKey
								&& !activeMedia
								&& sessionDisplayType == SessionInfo.DISPLAY_TYPE_MAIN
								&& !isUnsolicitedNavigationIntent(launchIntent)) {
							manualShutdownActive = false;
							pausedAfterManualShutdown = false;
							Log.i("[MIRROR_FS][LIFECYCLE][" + MODULE_VER + "] MirrorScreen.onResume | clearing manual shutdown after deliberate re-entry");
						} else {
							awaitingExplicitTapToStart = true;
							Log.i("[MIRROR_FS][DECISION][" + MODULE_VER + "] MirrorScreen.onResume held in standby | reason=MANUAL_SHUTDOWN_ACTIVE");
							if (initialTemplateServed) safeInvalidate("manual_shutdown_standby");
							return;
						}
					}
					String blockReason = evaluateStartBlockReason();
					if (blockReason != null) {
						handleBlockedStart("onResume", blockReason);
						return;
					}
					if (awaitingExplicitTapToStart) {
						awaitingExplicitTapToStart = false;
						invalidate();
					}
					Log.i("[MIRROR_FS][LIFECYCLE][" + MODULE_VER + "] MirrorScreen.onResume | scPresent=" + (MirrorServiceFS.sc != null));
					scheduleResumeRebind();
				}

				@Override
				public void onPause(@NonNull LifecycleOwner owner) {
					isScreenResumed = false;
					cancelPendingResumeRebind();
					cancelPendingToolbarRefresh();
					PermataApplication app = PermataApplication.get();
					if (app == null || !app.isMirroringMode()) {
						userConfirmedStart = false;
						awaitingExplicitTapToStart = false;
					}
					if (manualShutdownActive
							&& (uptimeMillis() - manualShutdownUptime) >= SHUTDOWN_REARM_TOUCH_MS) {
						pausedAfterManualShutdown = true;
					}
					Log.i("[MIRROR_FS][LIFECYCLE] MirrorScreen.onPause");
				}

				@Override
				public void onDestroy(@NonNull LifecycleOwner owner) {
					screenDestroyed = true;
					isScreenResumed = false;
					userConfirmedStart = false;
					awaitingExplicitTapToStart = false;
					pendingAutoFinish = false;
					autoFinishScheduled = false;
					mediaHandoffActive = false;
					mediaHandoffScheduled = false;
					cancelPendingFinish();
					cancelPendingMediaHandoff();
					lastVisibleArea = null;
					lastStableArea = null;
					cancelPendingInteractionsOnClose();
					if (activeScreen == MirrorScreen.this) activeScreen = null;
				}
			});
		}

		void onHostNewIntent(@Nullable Intent intent) {
			this.launchIntent = intent;
			if (sessionDisplayType == SessionInfo.DISPLAY_TYPE_MAIN && isMediaPlaybackViewIntent(intent)) {
				MainCarActivity.requestRouteToActiveMedia("COOLWALK_MEDIA_PANEL_TAP");
				mediaHandoffActive = true;
				mediaHandoffScheduled = false;
				pendingAutoFinish = false;
				autoFinishScheduled = false;
				awaitingExplicitTapToStart = false;
				userConfirmedStart = false;
				cancelPendingFinish();
				handleMediaPanelHandoff("onNewIntent");
				return;
			}
			mediaHandoffActive = false;
			mediaHandoffScheduled = false;
			cancelPendingMediaHandoff();
			if (sessionDisplayType != SessionInfo.DISPLAY_TYPE_MAIN || isUnsolicitedNavigationIntent(intent)) {
				handleBlockedStart("onNewIntent", "UNSOLICITED_NAV_INTENT");
				return;
			}
			if (KeyEventHandler.isRecentNonMirrorMediaKey(MEDIA_KEY_BLOCK_WINDOW_MS)) {
				handleBlockedStart("onNewIntent", "RECENT_COOLWALK_MEDIA_KEY");
				return;
			}
			if (manualShutdownActive
					&& (uptimeMillis() - manualShutdownUptime) >= SHUTDOWN_REARM_TOUCH_MS
					&& !isOtherCarActivityForeground()) {
				manualShutdownActive = false;
				pausedAfterManualShutdown = false;
				Log.i("[MIRROR_FS][LIFECYCLE][" + MODULE_VER + "] onNewIntent cleared manualShutdown (explicit shortcut launch)");
			}
			String blockReason = evaluateStartBlockReason();
			if (blockReason != null) {
				handleBlockedStart("onNewIntent", blockReason);
			} else if (isScreenResumed && MirrorServiceFS.sc != null) {
				awaitingExplicitTapToStart = false;
				invalidate();
				scheduleResumeRebind();
			}
		}

		private boolean isRecentAutoFinishRecreate() {
			long lastFin = lastAutoFinishUptime;
			return lastFin > 0L && (uptimeMillis() - lastFin) < RECREATE_LOOP_BREAK_WINDOW_MS;
		}

		@Nullable
		private String evaluateStartBlockReason() {
			if (sessionDisplayType != SessionInfo.DISPLAY_TYPE_MAIN) {
				return "NON_MAIN_DISPLAY";
			}
			if (mediaHandoffActive || isMediaPlaybackViewIntent(launchIntent)) {
				return "MEDIA_HANDOFF_TO_PERMATA";
			}
			if (isUnsolicitedNavigationIntent(launchIntent)) {
				return "UNSOLICITED_NAV_INTENT";
			}
			if (manualShutdownActive) {
				return "MANUAL_SHUTDOWN_ACTIVE";
			}
			if (isOtherCarActivityForeground()) {
				return "OTHER_CAR_ACTIVITY_FOREGROUND";
			}
			PermataApplication app = PermataApplication.get();
			boolean alreadyMirroring = (app != null && app.isMirroringMode());
			if (!alreadyMirroring && !userConfirmedStart) {
				if (isRecentAutoFinishRecreate()) {
					return "POST_AUTO_FINISH_STANDBY";
				}
				if (KeyEventHandler.isRecentNonMirrorMediaKey(MEDIA_KEY_BLOCK_WINDOW_MS)) {
					return "RECENT_COOLWALK_MEDIA_KEY";
				}
				if (MainCarActivity.liveInstance != null && PermataMediaService.isActiveCarMediaPlaying()) {
					return "ACTIVE_CAR_MEDIA_CONFIRM_REQUIRED";
				}
			}
			return null;
		}

		private void handleBlockedStart(@NonNull String caller, @NonNull String reason) {
			if ("MEDIA_HANDOFF_TO_PERMATA".equals(reason)) {
				handleMediaPanelHandoff(caller);
				return;
			}
			cancelPendingResumeRebind();
			cancelPendingToolbarRefresh();
			Log.w("[MIRROR_FS][DECISION][" + MODULE_VER + "] " + caller + " BLOCKED | reason=" + reason);
			if ("UNSOLICITED_NAV_INTENT".equals(reason) || "NON_MAIN_DISPLAY".equals(reason)) {
				awaitingExplicitTapToStart = false;
				userConfirmedStart = false;
				pendingAutoFinish = true;
				pendingAutoFinishReason = reason;
				if ("UNSOLICITED_NAV_INTENT".equals(reason)) {
					// Never call finishCarApp() synchronously in onCreateScreen/onResume/onNewIntent:
					// wait until after the initial onGetTemplate() Binder callback completes cleanly.
					scheduleDeferredFinishCarApp(reason,
							initialTemplateServed ? DEFERRED_FINISH_AFTER_TEMPLATE_MS : DEFERRED_FINISH_FALLBACK_MS, true);
				}
				return;
			}
			if ("RECENT_COOLWALK_MEDIA_KEY".equals(reason)) {
				userConfirmedStart = false;
				if (isRecentAutoFinishRecreate()) {
					// Android Auto immediately recreated MirrorServiceFS after an unsolicited auto-finish:
					// hold quietly in standby confirmation instead of looping finishCarApp().
					pendingAutoFinish = false;
					if (!awaitingExplicitTapToStart) {
						awaitingExplicitTapToStart = true;
						if (initialTemplateServed) safeInvalidate("recreate_loop_standby");
					}
					return;
				}
				awaitingExplicitTapToStart = false;
				pendingAutoFinish = true;
				pendingAutoFinishReason = reason;
				scheduleDeferredFinishCarApp(reason,
						initialTemplateServed ? DEFERRED_FINISH_AFTER_TEMPLATE_MS : DEFERRED_FINISH_FALLBACK_MS, true);
				return;
			}
			if ("ACTIVE_CAR_MEDIA_CONFIRM_REQUIRED".equals(reason)
					|| "POST_AUTO_FINISH_STANDBY".equals(reason)
					|| "MANUAL_SHUTDOWN_ACTIVE".equals(reason)) {
				pendingAutoFinish = false;
				if (!awaitingExplicitTapToStart) {
					awaitingExplicitTapToStart = true;
					if (initialTemplateServed) safeInvalidate("standby_confirm_banner");
				}
			}
		}

		private void cancelPendingFinish() {
			if (pendingFinishTask != null) {
				pendingFinishTask.cancel();
				pendingFinishTask = null;
			}
		}

		private void cancelPendingMediaHandoff() {
			if (pendingMediaHandoffTask != null) {
				pendingMediaHandoffTask.cancel();
				pendingMediaHandoffTask = null;
			}
		}

		private void handleMediaPanelHandoff(@NonNull String caller) {
			cancelPendingResumeRebind();
			cancelPendingToolbarRefresh();
			userConfirmedStart = false;
			awaitingExplicitTapToStart = false;
			mediaHandoffActive = true;
			if (!MainCarActivity.hasPendingRouteToActiveMedia()) {
				MainCarActivity.requestRouteToActiveMedia("COOLWALK_MEDIA_PANEL_TAP");
			}
			Log.i("[MIRROR_FS][HANDOFF][" + MODULE_VER + "] " + caller + " -> Routing Coolwalk Media Panel Tap to Permata Auto (never mirroring)");
			if (initialTemplateServed && !mediaHandoffScheduled) {
				safeInvalidate("media_handoff_banner");
				scheduleMediaPanelHandoff(60L);
			}
		}

		private void scheduleMediaPanelHandoff(long delayMs) {
			if (screenDestroyed || mediaHandoffScheduled) return;
			mediaHandoffScheduled = true;
			cancelPendingMediaHandoff();
			pendingMediaHandoffTask = handler.schedule(() -> {
				pendingMediaHandoffTask = null;
				if (screenDestroyed || !mediaHandoffActive) return;
				executeMediaPanelHandoffStep(1);
			}, Math.max(60L, delayMs));
		}

		private void finishAfterMediaPanelHandoff(int succeededTier) {
			// NEVER call finishCarApp() here: MirrorServiceFS is CATEGORY_NAVIGATION, so calling finishCarApp()
			// causes Android Auto CarAppHost to evict MainCarActivity and immediately respawn MirrorServiceFS
			// blank in the primary (bigger) pane. Keeping MirrorServiceFS quietly parked preserves MainCarActivity
			// in the primary pane with zero bounce.
			Log.i("[MIRROR_FS][HANDOFF][" + MODULE_VER + "] Permata Auto MainCarActivity is now FOREGROUND (tier="
					+ succeededTier + " succeeded; holding nav standby without finishCarApp to prevent AA respawn bounce)");
			mediaHandoffActive = false;
			mediaHandoffScheduled = false;
		}

		private void executeMediaPanelHandoffStep(final int tier) {
			if (screenDestroyed || !mediaHandoffActive) return;
			if (MainCarActivity.activeInstance != null) {
				int succeededTier = (tier == 11) ? 1 : Math.max(0, tier - 1);
				finishAfterMediaPanelHandoff(succeededTier);
				return;
			}
			String pkg = getCarContext().getPackageName();
			if (tier == 1) {
				try {
					Intent carIntent = new Intent(Intent.ACTION_MAIN);
					carIntent.addCategory("com.google.android.gms.car.category.CATEGORY_PROJECTION");
					carIntent.setComponent(new ComponentName(pkg, CarService.class.getName()));
					Log.i("[MIRROR_FS][HANDOFF][" + MODULE_VER + "] Tier-1 startCarApp(CarService + CATEGORY_PROJECTION)");
					getCarContext().startCarApp(carIntent);
				} catch (Throwable t) {
					Log.w("[MIRROR_FS][HANDOFF][" + MODULE_VER + "] Tier-1 startCarApp rejected | err="
							+ t.getClass().getSimpleName() + ": " + t.getMessage());
				}
				// Fast poll at 220ms to release Navigation slot immediately if Tier-1 already succeeded,
				// while giving cold MainCarActivity.onCreate a full 450ms before attempting Tier-2.
				pendingMediaHandoffTask = handler.schedule(() -> executeMediaPanelHandoffStep(11), 220L);
			} else if (tier == 11) {
				pendingMediaHandoffTask = handler.schedule(() -> executeMediaPanelHandoffStep(2), 230L);
			} else if (tier == 2) {
				try {
					Intent bareIntent = new Intent();
					bareIntent.setComponent(new ComponentName(pkg, CarService.class.getName()));
					Log.i("[MIRROR_FS][HANDOFF][" + MODULE_VER + "] Tier-2 startCarApp(CarService explicit component)");
					getCarContext().startCarApp(bareIntent);
				} catch (Throwable t) {
					Log.w("[MIRROR_FS][HANDOFF][" + MODULE_VER + "] Tier-2 startCarApp rejected | err="
							+ t.getClass().getSimpleName() + ": " + t.getMessage());
				}
				pendingMediaHandoffTask = handler.schedule(() -> executeMediaPanelHandoffStep(3), 260L);
			} else if (tier == 3) {
				boolean invoked = MainCarActivity.tryBringLiveCarActivityToFront("COOLWALK_MEDIA_PANEL_TAP");
				Log.i("[MIRROR_FS][HANDOFF][" + MODULE_VER + "] Tier-3 live CarActivity relaunch | invoked=" + invoked);
				pendingMediaHandoffTask = handler.schedule(() -> executeMediaPanelHandoffStep(4), 300L);
			} else {
				mediaHandoffScheduled = false;
				if (MainCarActivity.activeInstance != null) {
					finishAfterMediaPanelHandoff(3);
				} else {
					Log.i("[MIRROR_FS][HANDOFF][" + MODULE_VER + "] Handoff settle complete | mainCarFg=false (holding safe non-mirror standby strip)");
				}
			}
		}

		private void scheduleDeferredFinishCarApp(@NonNull String reason, long delayMs, boolean recordAutoFinish) {
			if (screenDestroyed || autoFinishScheduled) return;
			autoFinishScheduled = true;
			cancelPendingResumeRebind();
			cancelPendingToolbarRefresh();
			cancelPendingFinish();
			pendingFinishTask = handler.schedule(() -> {
				pendingFinishTask = null;
				if (screenDestroyed) return;
				if (recordAutoFinish) {
					lastAutoFinishUptime = uptimeMillis();
				}
				Log.i("[MIRROR_FS][LIFECYCLE][" + MODULE_VER + "] Executing deferred finishCarApp | reason=" + reason
						+ ", initialTemplateServed=" + initialTemplateServed);
				try {
					getCarContext().finishCarApp();
				} catch (Throwable t) {
					Log.w(t, "[MIRROR_FS][LIFECYCLE][" + MODULE_VER + "] Deferred finishCarApp failed");
				}
			}, Math.max(80L, delayMs));
		}

		private void safeInvalidate(@NonNull String reason) {
			if (screenDestroyed || pendingAutoFinish || autoFinishScheduled) return;
			try {
				invalidate();
			} catch (Throwable t) {
				Log.w(t, "[MIRROR_FS][UI][" + MODULE_VER + "] invalidate failed | reason=" + reason);
			}
		}

		private void startMirrorFromExplicitConfirmation(@NonNull String source) {
			if (isOtherCarActivityForeground() || MirrorServiceFS.sc == null) return;
			manualShutdownActive = false;
			pausedAfterManualShutdown = false;
			awaitingExplicitTapToStart = false;
			pendingAutoFinish = false;
			autoFinishScheduled = false;
			cancelPendingFinish();
			userConfirmedStart = true;
			isScreenResumed = true;
			Log.i("[MIRROR_FS][DECISION][" + MODULE_VER + "] Starting FS Mirror on Explicit User Confirmation | source=" + source);
			triggerToolbarInvalidate("explicit_confirm_now", true);
			md();
			PermataMediaService.requestFocusAndAnchor(MirrorServiceFS.this);
			scheduleToolbarRefresh("explicit_confirm_settle", SURFACE_TOOLBAR_REFRESH_DELAY_MS);
		}

		void handleMirrorClosed() {
			userConfirmedStart = false;
			Runnable task = () -> {
				cancelPendingResumeRebind();
				cancelPendingToolbarRefresh();
				cancelPendingScale();
				clearAnchor();
				if (scrollUp != null) {
					scrollUp.cancel();
					scrollUp = null;
				}
				isAnchoredDrag = false;
				md = null;
				if (!manualShutdownActive && isScreenResumed
						&& MainCarActivity.liveInstance != null
						&& PermataMediaService.isActiveCarMediaPlaying()) {
					if (!awaitingExplicitTapToStart) {
						awaitingExplicitTapToStart = true;
						Log.i("[MIRROR_FS][DECISION][" + MODULE_VER + "] Mirror Closed While Car Media Active -> Re-arming Standby Confirmation");
						invalidate();
					}
				} else {
					awaitingExplicitTapToStart = false;
				}
			};
			if (Looper.myLooper() == Looper.getMainLooper()) {
				task.run();
			} else {
				handler.post(task);
			}
		}

		void cancelPendingInteractionsOnClose() {
			Runnable task = () -> {
				cancelPendingResumeRebind();
				cancelPendingToolbarRefresh();
				cancelPendingScale();
				clearAnchor();
				if (scrollUp != null) {
					scrollUp.cancel();
					scrollUp = null;
				}
				isAnchoredDrag = false;
			};
			if (Looper.myLooper() == Looper.getMainLooper()) {
				task.run();
			} else {
				handler.post(task);
			}
		}

		void handleManualShutdown() {
			Runnable task = () -> {
				cancelPendingResumeRebind();
				cancelPendingToolbarRefresh();
				cancelPendingScale();
				clearAnchor();
				if (scrollUp != null) {
					scrollUp.cancel();
					scrollUp = null;
				}
				isAnchoredDrag = false;
				pendingAutoFinish = true;
				pendingAutoFinishReason = "MANUAL_SHUTDOWN";
				AccessibilityEventDispatcherService.abortActiveGesture();
				md = null;
				scheduleDeferredFinishCarApp("MANUAL_SHUTDOWN", MANUAL_FINISH_SETTLE_MS, false);
			};
			if (Looper.myLooper() == Looper.getMainLooper()) {
				task.run();
			} else {
				handler.post(task);
			}
		}

		private void scheduleResumeRebind() {
			cancelPendingResumeRebind();
			pendingResumeRebind = handler.schedule(() -> {
				pendingResumeRebind = null;
				SurfaceContainer curSc = MirrorServiceFS.sc;
				if (!isScreenResumed || curSc == null) return;
				String blockReason = evaluateStartBlockReason();
				if (blockReason != null) {
					handleBlockedStart("scheduleResumeRebind", blockReason);
					return;
				}
				Log.i("[MIRROR_FS][LIFECYCLE][" + MODULE_VER + "] MirrorScreen.onResume (" + RESUME_REBIND_DELAY_MS
						+ "ms rebind) | action=REATTACH_AND_ANCHOR");
				md();
				PermataMediaService.requestFocusAndAnchor(MirrorServiceFS.this);
				scheduleToolbarRefresh("resume_rebind", RESUME_TOOLBAR_REFRESH_DELAY_MS);
			}, RESUME_REBIND_DELAY_MS);
		}

		private void cancelPendingResumeRebind() {
			if (pendingResumeRebind != null) {
				pendingResumeRebind.cancel();
				pendingResumeRebind = null;
			}
		}

		private void cancelPendingToolbarRefresh() {
			if (pendingToolbarRefresh != null) {
				pendingToolbarRefresh.cancel();
				pendingToolbarRefresh = null;
			}
		}

		private void scheduleToolbarRefresh(@NonNull String reason, long delayMs) {
			cancelPendingToolbarRefresh();
			pendingToolbarRefresh = handler.schedule(() -> {
				pendingToolbarRefresh = null;
				if (!isScreenResumed || manualShutdownActive || MirrorServiceFS.sc == null) return;
				triggerToolbarInvalidate(reason, true);
			}, delayMs);
		}

		private void triggerToolbarInvalidate(@NonNull String reason, boolean force) {
			if (!isScreenResumed || manualShutdownActive || screenDestroyed || pendingAutoFinish || autoFinishScheduled) return;
			long now = uptimeMillis();
			if (!force && (now - lastToolbarInvalidateUptime) < TOOLBAR_WAKE_COOLDOWN_MS) {
				return;
			}
			lastToolbarInvalidateUptime = now;
			try {
				invalidate();
				Log.i("[MIRROR_FS][UI][" + MODULE_VER + "] Toolbar Refresh Invalidate | reason=" + reason);
			} catch (Throwable ignored) {}
		}

		private boolean isToolbarLikelyHidden() {
			SurfaceContainer curSc = MirrorServiceFS.sc;
			Rect vis = lastVisibleArea;
			if (curSc == null || vis == null || vis.isEmpty()) return false;
			Rect stable = lastStableArea;
			if (stable != null && !stable.isEmpty()) {
				// Ignore transient collapse into a smaller Coolwalk dashboard card before stableArea updates
				if (vis.width() < (stable.width() - TOOLBAR_HIDE_INSET_DELTA_PX)
						|| vis.height() < (stable.height() - TOOLBAR_HIDE_INSET_DELTA_PX)) {
					return false;
				}
				return vis.top < (stable.top - TOOLBAR_HIDE_INSET_DELTA_PX)
						|| vis.right > (stable.right + TOOLBAR_HIDE_INSET_DELTA_PX)
						|| vis.left < (stable.left - TOOLBAR_HIDE_INSET_DELTA_PX)
						|| vis.bottom > (stable.bottom + TOOLBAR_HIDE_INSET_DELTA_PX);
			}
			// Fallback before first stableArea arrives: full-height visible area with minimal top margin
			return vis.top <= 32 && vis.height() >= (curSc.getHeight() - 48);
		}

		@Override
		public void onSurfaceAvailable(@NonNull SurfaceContainer localSc) {
			if (localSc.getSurface() == null) return;
			CarSmartRenderEngine.apply60FpsSurfaceHint(localSc.getSurface());
			Log.i("[MIRROR_FS][SURFACE][" + MODULE_VER + "] onSurfaceAvailable (60fps) | size=" + localSc.getWidth() + "x" + localSc.getHeight()
					+ ", dpi=" + localSc.getDpi());
			MirrorServiceFS.sc = localSc;
			scrollStartX = localSc.getWidth() / 2f;
			scrollStartY = localSc.getHeight() / 2f;
			clearAnchor();

			if (pendingAutoFinish) {
				handleBlockedStart("onSurfaceAvailable", pendingAutoFinishReason.isEmpty() ? "UNSOLICITED_NAV_INTENT" : pendingAutoFinishReason);
				return;
			}
			String blockReason = evaluateStartBlockReason();
			if (blockReason != null) {
				handleBlockedStart("onSurfaceAvailable", blockReason);
				return;
			}
			if (awaitingExplicitTapToStart) {
				awaitingExplicitTapToStart = false;
			}
			safeInvalidate("surface_available");

			if (md == null || md.isDestroyed()) {
				if (md != null) md.release();
				md = MirrorDisplay.get();
			}

			if (md != null) md.setSurface(localSc);
			scheduleToolbarRefresh("surface_available", SURFACE_TOOLBAR_REFRESH_DELAY_MS);
		}

		@Override
		public void onVisibleAreaChanged(@NonNull Rect visibleArea) {
			if (visibleArea.equals(lastVisibleArea)) return;
			lastVisibleArea = new Rect(visibleArea);
			SurfaceContainer curSc = MirrorServiceFS.sc;
			String surfaceDesc = (curSc != null) ? (curSc.getWidth() + "x" + curSc.getHeight()) : "null";
			Log.i("[MIRROR_FS][SURFACE][" + MODULE_VER + "] onVisibleAreaChanged | rect=" + visibleArea
					+ ", surface=" + surfaceDesc + ", likelyHidden=" + isToolbarLikelyHidden());
			// If Mirror was auto-closed by CAR_MEDIA_STARTED while this Screen stayed hosted in the background,
			// re-arm the Start Mirror confirmation banner as soon as the Mirror pane becomes active again.
			if (curSc != null && visibleArea.width() > (curSc.getWidth() / 2)
					&& !awaitingExplicitTapToStart && !manualShutdownActive) {
				String blockReason = evaluateStartBlockReason();
				if ("ACTIVE_CAR_MEDIA_CONFIRM_REQUIRED".equals(blockReason)) {
					handleBlockedStart("onVisibleAreaChanged", blockReason);
				}
			}
		}

		@Override
		public void onStableAreaChanged(@NonNull Rect stableArea) {
			if (stableArea.equals(lastStableArea)) return;
			lastStableArea = new Rect(stableArea);
			Log.i("[MIRROR_FS][SURFACE][" + MODULE_VER + "] onStableAreaChanged | rect=" + stableArea
					+ ", likelyHidden=" + isToolbarLikelyHidden());
		}

		@Override
		public void onSurfaceDestroyed(@NonNull SurfaceContainer localSc) {
			Log.i("[MIRROR_FS][SURFACE] onSurfaceDestroyed | size=" + localSc.getWidth() + "x" + localSc.getHeight());
			cancelPendingInteractionsOnClose();
			AccessibilityEventDispatcherService.abortActiveGesture();
			lastVisibleArea = null;
			lastStableArea = null;
			if (md != null) {
				md.releaseSurface(localSc);
			}
			MirrorServiceFS.sc = null;
		}

		@Override
		public void onClick(float x, float y) {
			if (mediaHandoffActive) {
				mediaHandoffActive = true;
				mediaHandoffScheduled = false;
				MainCarActivity.requestRouteToActiveMedia("COOLWALK_MEDIA_PANEL_TAP");
				scheduleMediaPanelHandoff(40L);
				return;
			}
			if (manualShutdownActive) {
				if ((uptimeMillis() - manualShutdownUptime) >= SHUTDOWN_REARM_TOUCH_MS
						&& !MirrorActivity.isForeground
						&& MirrorServiceFS.sc != null) {
					startMirrorFromExplicitConfirmation("POST_SHUTDOWN_TAP");
				}
				return;
			}
			if (awaitingExplicitTapToStart) {
				startMirrorFromExplicitConfirmation("SCREEN_TAP");
				return;
			}

			String blockReason = evaluateStartBlockReason();
			if (blockReason != null) {
				handleBlockedStart("onClick", blockReason);
				return;
			}

			cancelPendingScale();
			if (scrollUp != null) {
				scrollUp.cancel();
				scrollUp = null;
				isAnchoredDrag = false;
				AccessibilityEventDispatcherService.abortActiveGesture();
			}

			armAnchor(x, y, RECENT_ANCHOR_TTL_MS, "RECENT_TAP");
			Log.i("[MIRROR_FS][INPUT] Full-Screen Tap | x=" + (int) x + ", y=" + (int) y
					+ " (anchor armed " + RECENT_ANCHOR_TTL_MS + "ms)");
			var mDisp = md();
			if (mDisp != null) mDisp.tapFS(x, y);

			// Wake auto-hidden NavigationTemplate ActionStrip/MapActionStrip on Android Auto Beta
			// without spamming template invalidations while the toolbar is already visible.
			SurfaceContainer curSc = MirrorServiceFS.sc;
			boolean hidden = isToolbarLikelyHidden();
			boolean edgeTap = (curSc != null) && (y <= 160f || x <= 140f || x >= (curSc.getWidth() - 160f));
			boolean noAreaMetrics = (lastVisibleArea == null || lastStableArea == null);
			boolean fallbackStale = noAreaMetrics
					&& (uptimeMillis() - lastToolbarInvalidateUptime) >= TOOLBAR_TAP_REFRESH_INTERVAL_MS;
			if (hidden || edgeTap || fallbackStale) {
				String reason = hidden ? "hidden_tap_wake" : (edgeTap ? "edge_tap_wake" : "fallback_tap_wake");
				triggerToolbarInvalidate(reason, false);
			}
		}

		@Override
		public void onScroll(float distanceX, float distanceY) {
			SurfaceContainer curSc = MirrorServiceFS.sc;
			if (mediaHandoffActive || manualShutdownActive || awaitingExplicitTapToStart || !isScreenResumed || curSc == null) return;

			// Continuing an active drag must never resurrect a closed MirrorDisplay
			var mDisp = (scrollUp == null) ? md() : MirrorDisplay.getActiveInstance();
			if (mDisp == null) {
				if (scrollUp != null) {
					scrollUp.cancel();
					scrollUp = null;
				}
				isAnchoredDrag = false;
				return;
			}

			long time = uptimeMillis();
			scrollMoveTime = time;

			if (scrollUp == null) {
				String anchorSource;
				if (pendingScale != null) {
					cancelPendingScale();
					scrollStartX = scaleBurstStartX;
					scrollStartY = scaleBurstStartY;
					isAnchoredDrag = true;
					anchorSource = "SCALE_IMMEDIATE";
				} else if (time <= anchorExpiryTime && anchorX >= 0f && anchorY >= 0f) {
					scrollStartX = anchorX;
					scrollStartY = anchorY;
					isAnchoredDrag = true;
					anchorSource = anchorKind;
				} else {
					scrollStartX = curSc.getWidth() / 2f;
					scrollStartY = curSc.getHeight() / 2f;
					isAnchoredDrag = false;
					anchorSource = "CENTER";
				}

				clearAnchor();
				scrollX = clamp(scrollStartX, 0f, curSc.getWidth());
				scrollY = clamp(scrollStartY, 0f, curSc.getHeight());
				Log.i("[MIRROR_FS][INPUT] Full-Screen Drag Started | anchored=" + isAnchoredDrag
						+ ", source=" + anchorSource
						+ ", startX=" + (int) scrollX + ", startY=" + (int) scrollY);

				if (!mDisp.motionEventFS(time, time, ACTION_DOWN, scrollX, scrollY, isAnchoredDrag)) {
					isAnchoredDrag = false;
					return;
				}
				scrollDownTime = time;
				scheduleScrollUp(isAnchoredDrag ? SCROLL_LIFT_ANCHORED_MS : SCROLL_LIFT_CENTER_MS);
			}

			scrollX = clamp(scrollX - distanceX, 0f, curSc.getWidth());
			scrollY = clamp(scrollY - distanceY, 0f, curSc.getHeight());
			mDisp.motionEventFS(scrollDownTime, time, ACTION_MOVE, scrollX, scrollY, isAnchoredDrag);

			if (scrollUp != null) {
				scrollUp.cancel();
				scheduleScrollUp(isAnchoredDrag ? SCROLL_LIFT_ANCHORED_MS : SCROLL_LIFT_CENTER_MS);
			}
		}

		private void scheduleScrollUp(long delay) {
			scrollUp = handler.schedule(() -> {
				if (scrollUp == null) return;
				var mDisp = MirrorDisplay.getActiveInstance();
				if (mDisp == null) {
					scrollUp = null;
					isAnchoredDrag = false;
					return;
				}

				long time = uptimeMillis();
				long end = scrollMoveTime + delay;
				if (end > time) {
					scheduleScrollUp(end - time);
				} else {
					scrollUp = null;
					boolean wasAnchored = isAnchoredDrag;
					isAnchoredDrag = false;
					mDisp.motionEventFS(scrollDownTime, time, ACTION_UP, scrollX, scrollY, wasAnchored);
					if (wasAnchored) {
						armAnchor(scrollX, scrollY, RECENT_ANCHOR_TTL_MS, "CHAINED_DRAG");
					}
					Log.i("[MIRROR_FS][INPUT] Full-Screen Drag Ended | anchored=" + wasAnchored
							+ ", endX=" + (int) scrollX + ", endY=" + (int) scrollY);
				}
			}, delay);
		}

		@Override
		public void onScale(float focusX, float focusY, float scaleFactor) {
			if (manualShutdownActive || awaitingExplicitTapToStart || scrollUp != null || !isScreenResumed) return;

			if (pendingScale == null) {
				scaleBurstStartX = focusX;
				scaleBurstStartY = focusY;
				scaleBurstFirstFactor = scaleFactor;
				scaleBurstCumulative = scaleFactor;
				scaleBurstMaxDrift = 0f;
				scaleBurstCount = 1;
			} else {
				pendingScale.cancel();
				scaleBurstCumulative *= scaleFactor;
				float drift = (float) Math.hypot(focusX - scaleBurstStartX, focusY - scaleBurstStartY);
				if (drift > scaleBurstMaxDrift) scaleBurstMaxDrift = drift;
				scaleBurstCount++;
			}

			// Pre-arm silent anchor immediately so an instant swipe grabs the bubble without opening it
			armAnchor(scaleBurstStartX, scaleBurstStartY, SCALE_ANCHOR_TTL_MS, "SCALE_ANCHOR");

			pendingScale = handler.schedule(() -> {
				if (pendingScale == null) return;
				pendingScale = null;
				if (manualShutdownActive) return;
				float delta = Math.abs(scaleBurstCumulative - 1.0f);
				boolean isHostDoubleTap = (scaleBurstCount == 1) || (Math.abs(scaleBurstFirstFactor - 2.0f) < 0.05f);
				boolean isTwoFingerPinch = !isHostDoubleTap
						&& scaleBurstCount >= 3
						&& scaleBurstMaxDrift >= MIN_TWO_FINGER_FOCUS_DRIFT_PX
						&& delta >= MIN_PINCH_DELTA;

				if (isTwoFingerPinch) {
					clearAnchor();
					boolean zoomIn = scaleBurstCumulative > 1.0f;
					Log.i(String.format(Locale.US,
							"[MIRROR_FS][INPUT] Full-Screen Pinch Scale | focusX=%d, focusY=%d, factor=%.2f, zoomIn=%b",
							(int) scaleBurstStartX, (int) scaleBurstStartY, scaleBurstCumulative, zoomIn));
					var mDisp = MirrorDisplay.getActiveInstance();
					if (mDisp != null) mDisp.scaleFS(scaleBurstStartX, scaleBurstStartY, zoomIn);
				} else {
					armAnchor(scaleBurstStartX, scaleBurstStartY, SCALE_ANCHOR_TTL_MS, "SCALE_ANCHOR");
					Log.i(String.format(Locale.US,
							"[MIRROR_FS][INPUT] Silent Drag-Anchor Armed | x=%d, y=%d, count=%d, firstFactor=%.2f, drift=%.2f",
							(int) scaleBurstStartX, (int) scaleBurstStartY, scaleBurstCount, scaleBurstFirstFactor, scaleBurstMaxDrift));
				}
			}, SCALE_SETTLE_MS);
		}

		private void armAnchor(float x, float y, long ttlMs, @NonNull String kind) {
			anchorX = x;
			anchorY = y;
			anchorExpiryTime = uptimeMillis() + ttlMs;
			anchorKind = kind;
		}

		private void clearAnchor() {
			anchorX = -1f;
			anchorY = -1f;
			anchorExpiryTime = 0L;
			anchorKind = "CENTER";
		}

		private float clamp(float val, float min, float max) {
			return Math.max(min, Math.min(max, val));
		}

		private void cancelPendingScale() {
			if (pendingScale != null) {
				pendingScale.cancel();
				pendingScale = null;
			}
		}

		@NonNull
		@Override
		public Template onGetTemplate() {
			initialTemplateServed = true;
			if (mediaHandoffActive) {
				if (!mediaHandoffScheduled) {
					scheduleMediaPanelHandoff(60L);
				}
				var openPermataAction = new Action.Builder()
						.setTitle("Open Permata")
						.setOnClickListener(() -> {
							mediaHandoffActive = true;
							mediaHandoffScheduled = false;
							MainCarActivity.requestRouteToActiveMedia("OPEN_PERMATA_BUTTON");
							scheduleMediaPanelHandoff(40L);
						})
						.build();
				var dismissAction = new Action.Builder().setIcon(
								new CarIcon.Builder(createWithResource(getCarContext(), R.drawable.shutdown)).setTint(CarColor.DEFAULT).build())
						.setOnClickListener(() -> {
							mediaHandoffActive = false;
							mediaHandoffScheduled = false;
							cancelPendingMediaHandoff();
							manualShutdownActive = true;
							pausedAfterManualShutdown = false;
							manualShutdownUptime = uptimeMillis();
							pendingAutoFinish = true;
							pendingAutoFinishReason = "MEDIA_HANDOFF_DISMISS";
							scheduleDeferredFinishCarApp("MEDIA_HANDOFF_DISMISS", MANUAL_FINISH_SETTLE_MS, false);
						})
						.build();
				return new NavigationTemplate.Builder()
						.setActionStrip(new ActionStrip.Builder()
								.addAction(openPermataAction)
								.addAction(dismissAction)
								.build())
						.build();
			}
			if (pendingAutoFinish) {
				if ("UNSOLICITED_NAV_INTENT".equals(pendingAutoFinishReason)
						|| "RECENT_COOLWALK_MEDIA_KEY".equals(pendingAutoFinishReason)) {
					// Reschedule finish cleanly AFTER this initial template response is returned to Android Auto host
					cancelPendingFinish();
					autoFinishScheduled = false;
					scheduleDeferredFinishCarApp(pendingAutoFinishReason, DEFERRED_FINISH_AFTER_TEMPLATE_MS, true);
				}
				var dismissAction = new Action.Builder().setIcon(
								new CarIcon.Builder(createWithResource(getCarContext(), R.drawable.shutdown)).setTint(CarColor.DEFAULT).build())
						.setOnClickListener(() -> scheduleDeferredFinishCarApp("AUTO_FINISH_TAP", MANUAL_FINISH_SETTLE_MS, false))
						.build();
				return new NavigationTemplate.Builder()
						.setActionStrip(new ActionStrip.Builder().addAction(dismissAction).build())
						.build();
			}
			if (awaitingExplicitTapToStart || manualShutdownActive) {
				var startButton = new Action.Builder()
						.setTitle("Start Mirror")
						.setOnClickListener(() -> startMirrorFromExplicitConfirmation("ACTION_STRIP_BUTTON"))
						.build();
				var dismissButton = new Action.Builder().setIcon(
								new CarIcon.Builder(createWithResource(getCarContext(), R.drawable.shutdown)).setTint(CarColor.DEFAULT).build())
						.setOnClickListener(() -> {
							Log.i("[MIRROR_FS][INPUT][" + MODULE_VER + "] Standby Dismissed (Preserving Active Car Media)");
							awaitingExplicitTapToStart = false;
							userConfirmedStart = false;
							manualShutdownActive = true;
							pausedAfterManualShutdown = false;
							manualShutdownUptime = uptimeMillis();
							pendingAutoFinish = true;
							pendingAutoFinishReason = "STANDBY_DISMISS";
							scheduleDeferredFinishCarApp("STANDBY_DISMISS", MANUAL_FINISH_SETTLE_MS, false);
						}).build();
				return new NavigationTemplate.Builder()
						.setActionStrip(new ActionStrip.Builder()
								.addAction(startButton)
								.addAction(dismissButton)
								.build())
						.build();
			}

			var homeButton = new Action.Builder().setIcon(
							new CarIcon.Builder(createWithResource(getCarContext(), R.drawable.home)).build())
					.setOnClickListener(MirrorActivity::onHomeButtonClick).build();

			var recentButton = new Action.Builder().setIcon(
							new CarIcon.Builder(createWithResource(getCarContext(), R.drawable.recent)).setTint(CarColor.DEFAULT).build())
					.setOnClickListener(MirrorActivity::onRecentButtonClick).build();

			var backButton = new Action.Builder().setIcon(
							new CarIcon.Builder(createWithResource(getCarContext(), R.drawable.back)).build())
					.setOnClickListener(MirrorActivity::onBackButtonClick).build();

			var exitButton = new Action.Builder().setIcon(
							new CarIcon.Builder(createWithResource(getCarContext(), R.drawable.shutdown)).setTint(CarColor.DEFAULT).build())
					.setOnClickListener(MirrorActivity::onExitButtonClick).build();

			int fitFillIconRes = MirrorDisplay.isFillMode(true) ? R.drawable.fullscreen_exit : R.drawable.fullscreen;
			var fitFillButton = new Action.Builder().setIcon(
							new CarIcon.Builder(createWithResource(getCarContext(), fitFillIconRes))
									.setTint(CarColor.DEFAULT).build())
					.setOnClickListener(() -> {
						boolean nowFill = MirrorDisplay.toggleFillMode(true);
						Log.i("[MIRROR_FS][INPUT] Toolbar Button Pressed | button=FIT_FILL, fillMode=" + nowFill);
						invalidate();
					}).build();

			return new NavigationTemplate.Builder()
					.setPanModeListener(isPanningMode ->
							Log.i("[MIRROR_FS][INPUT] Pan Mode Toggled | isPanningMode=" + isPanningMode))
					.setMapActionStrip(new ActionStrip.Builder()
							.addAction(fitFillButton)
							.addAction(Action.PAN)
							.build())
					.setActionStrip(new ActionStrip.Builder()
							.addAction(homeButton)
							.addAction(recentButton)
							.addAction(backButton)
							.addAction(exitButton)
							.build())
					.build();
		}

		private MirrorDisplay md() {
			if (evaluateStartBlockReason() != null) return null;
			if (md == null || md.isDestroyed()) md = MirrorDisplay.get();
			if (md != null && sc != null) md.setSurface(sc);
			return md;
		}
	}
}