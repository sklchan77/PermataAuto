package my.app.permata.auto;
// [PERMATA_VER] MPRS-v1.1 | 2026-12-24 | Non-navigation CATEGORY_MEDIA Split-Screen router for Coolwalk Media Left Panel taps (MEDIA_SHOW_PLAYBACK_VIEW / SHOW_MEDIA_PLAYBACK): opens Permata Auto directly in Right 2/3 pane while preserving Google Maps/Waze in Left 1/3 pane

import android.content.ComponentName;
import android.content.Intent;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.car.app.CarAppService;
import androidx.car.app.CarContext;
import androidx.car.app.Screen;
import androidx.car.app.Session;
import androidx.car.app.SessionInfo;
import androidx.car.app.model.Action;
import androidx.car.app.model.MessageTemplate;
import androidx.car.app.model.Template;
import androidx.car.app.validation.HostValidator;
import androidx.lifecycle.DefaultLifecycleObserver;
import androidx.lifecycle.LifecycleOwner;

import my.app.permata.PermataApplication;
import my.app.utils.concurrent.HandlerExecutor;
import my.app.utils.function.Cancellable;
import my.app.utils.log.Log;

/**
 * Lightweight non-navigation {@link CarAppService} registered ahead of {@link MirrorServiceFS}
 * so Android Auto delivers Coolwalk Left Media Panel taps ({@code MEDIA_SHOW_PLAYBACK_VIEW})
 * into the split-screen App slot instead of the full-screen Navigation/Map slot.
 * Keeps Google Maps / Waze completely untouched while launching {@link CarService}
 * ({@link MainCarActivity}) straight into the exact playing media.
 */
public class MediaPanelRouterService extends CarAppService {
	public static final String MODULE_VER = "MPRS-v1.1";

	@Override
	public void onCreate() {
		super.onCreate();
		Log.i("[MEDIA_ROUTER][LIFECYCLE][" + MODULE_VER + "] MediaPanelRouterService.onCreate (NON_NAV_MEDIA_SPLIT_SCREEN)");
	}

	@Override
	public void onDestroy() {
		Log.i("[MEDIA_ROUTER][LIFECYCLE][" + MODULE_VER + "] MediaPanelRouterService.onDestroy");
		super.onDestroy();
	}

	@NonNull
	@Override
	public Session onCreateSession(@NonNull SessionInfo sessionInfo) {
		final int displayType = sessionInfo.getDisplayType();
		Log.i("[MEDIA_ROUTER][LIFECYCLE][" + MODULE_VER + "] Session Created | displayType=" + displayType);
		return new Session() {
			@Nullable private RouterScreen screen;

			@NonNull
			@Override
			public Screen onCreateScreen(@NonNull Intent intent) {
				int hostApi = -1;
				try { hostApi = getCarContext().getCarAppApiLevel(); } catch (Throwable ignored) {}
				Log.i("[MEDIA_ROUTER][HANDOFF][" + MODULE_VER + "] onCreateScreen | displayType=" + displayType
						+ ", hostApi=" + hostApi
						+ ", action=" + (intent != null ? intent.getAction() : "null"));
				screen = new RouterScreen(getCarContext(), intent);
				return screen;
			}

			@Override
			public void onNewIntent(@NonNull Intent intent) {
				super.onNewIntent(intent);
				Log.i("[MEDIA_ROUTER][HANDOFF][" + MODULE_VER + "] onNewIntent | displayType=" + displayType
						+ ", action=" + (intent != null ? intent.getAction() : "null"));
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

	private static final class RouterScreen extends Screen {
		private final HandlerExecutor handler = PermataApplication.get().getHandler();
		@Nullable private Cancellable pendingHandoffTask;
		@Nullable private Cancellable pendingFinishTask;
		private volatile boolean initialTemplateServed = false;
		private volatile boolean handoffInFlight = false;
		private volatile boolean destroyed = false;

		RouterScreen(@NonNull CarContext ctx, @Nullable Intent initialIntent) {
			super(ctx);
			armDeepRoute(resolveReason(initialIntent));
			getLifecycle().addObserver(new DefaultLifecycleObserver() {
				@Override
				public void onResume(@NonNull LifecycleOwner owner) {
					if (initialTemplateServed && !handoffInFlight) {
						armDeepRoute("COOLWALK_MEDIA_PANEL_TAP");
						scheduleHandoff(40L);
					}
				}

				@Override
				public void onDestroy(@NonNull LifecycleOwner owner) {
					destroyed = true;
					handoffInFlight = false;
					cancelPendingTasks();
				}
			});
		}

		@NonNull
		private static String resolveReason(@Nullable Intent intent) {
			String action = (intent != null) ? intent.getAction() : null;
			if (action != null) {
				String upper = action.toUpperCase(java.util.Locale.US);
				if (upper.contains("MEDIA") || upper.contains("PLAYBACK")) {
					return "COOLWALK_MEDIA_PANEL_TAP";
				}
			}
			return "MEDIA_ROUTER_LAUNCH";
		}

		private void armDeepRoute(@NonNull String reason) {
			MainCarActivity.requestRouteToActiveMedia(reason);
		}

		void onHostNewIntent(@Nullable Intent intent) {
			if (destroyed) return;
			cancelPendingTasks();
			handoffInFlight = false;
			armDeepRoute(resolveReason(intent));
			if (initialTemplateServed) {
				scheduleHandoff(40L);
			}
		}

		private void cancelPendingTasks() {
			if (pendingHandoffTask != null) {
				pendingHandoffTask.cancel();
				pendingHandoffTask = null;
			}
			if (pendingFinishTask != null) {
				pendingFinishTask.cancel();
				pendingFinishTask = null;
			}
		}

		private void scheduleHandoff(long delayMs) {
			if (destroyed || handoffInFlight) return;
			handoffInFlight = true;
			cancelPendingTasks();
			pendingHandoffTask = handler.schedule(() -> {
				pendingHandoffTask = null;
				if (!destroyed) {
					executeHandoffTier(1);
				}
			}, Math.max(40L, delayMs));
		}

		private void executeHandoffTier(final int tier) {
			if (destroyed) return;
			if (MainCarActivity.activeInstance != null) {
				Log.i("[MEDIA_ROUTER][HANDOFF][" + MODULE_VER + "] Permata Auto MainCarActivity is FOREGROUND (tier="
						+ (tier - 1) + " succeeded, Maps/Waze preserved)");
				handoffInFlight = false;
				scheduleCleanFinish(180L);
				return;
			}

			String pkg = getCarContext().getPackageName();
			if (tier == 1) {
				try {
					Intent carIntent = new Intent(Intent.ACTION_MAIN);
					carIntent.addCategory("com.google.android.gms.car.category.CATEGORY_PROJECTION");
					carIntent.setComponent(new ComponentName(pkg, CarService.class.getName()));
					Log.i("[MEDIA_ROUTER][HANDOFF][" + MODULE_VER + "] Tier-1 startCarApp(CarService + CATEGORY_PROJECTION)");
					getCarContext().startCarApp(carIntent);
				} catch (Throwable t) {
					Log.w("[MEDIA_ROUTER][HANDOFF][" + MODULE_VER + "] Tier-1 rejected | err="
							+ t.getClass().getSimpleName() + ": " + t.getMessage());
				}
				pendingHandoffTask = handler.schedule(() -> executeHandoffTier(2), 450L);
			} else if (tier == 2) {
				try {
					Intent bareIntent = new Intent();
					bareIntent.setComponent(new ComponentName(pkg, CarService.class.getName()));
					Log.i("[MEDIA_ROUTER][HANDOFF][" + MODULE_VER + "] Tier-2 startCarApp(CarService explicit component)");
					getCarContext().startCarApp(bareIntent);
				} catch (Throwable t) {
					Log.w("[MEDIA_ROUTER][HANDOFF][" + MODULE_VER + "] Tier-2 rejected | err="
							+ t.getClass().getSimpleName() + ": " + t.getMessage());
				}
				pendingHandoffTask = handler.schedule(() -> executeHandoffTier(3), 220L);
			} else if (tier == 3) {
				boolean invoked = MainCarActivity.tryBringLiveCarActivityToFront("COOLWALK_MEDIA_PANEL_TAP");
				Log.i("[MEDIA_ROUTER][HANDOFF][" + MODULE_VER + "] Tier-3 live CarActivity relaunch | invoked=" + invoked);
				pendingHandoffTask = handler.schedule(() -> executeHandoffTier(4), 260L);
			} else {
				handoffInFlight = false;
				if (MainCarActivity.activeInstance != null) {
					scheduleCleanFinish(120L);
				} else {
					Log.w("[MEDIA_ROUTER][HANDOFF][" + MODULE_VER + "] Handoff settled without foreground CarActivity; button ready");
				}
			}
		}

		private void scheduleCleanFinish(long delayMs) {
			if (destroyed) return;
			if (pendingFinishTask != null) {
				pendingFinishTask.cancel();
				pendingFinishTask = null;
			}
			pendingFinishTask = handler.schedule(() -> {
				pendingFinishTask = null;
				if (destroyed || !initialTemplateServed) return;
				try {
					Log.i("[MEDIA_ROUTER][LIFECYCLE][" + MODULE_VER + "] Finishing non-nav router cleanly (leaving MainCarActivity + Maps/Waze intact)");
					getCarContext().finishCarApp();
				} catch (Throwable t) {
					Log.w("[MEDIA_ROUTER][LIFECYCLE][" + MODULE_VER + "] finishCarApp failed | err=" + t.getMessage());
				}
			}, Math.max(80L, delayMs));
		}

		@NonNull
		@Override
		public Template onGetTemplate() {
			initialTemplateServed = true;
			if (!handoffInFlight && MainCarActivity.activeInstance == null) {
				scheduleHandoff(40L);
			}
			Action openAction = new Action.Builder()
					.setTitle("Open Permata Auto")
					.setOnClickListener(() -> {
						handoffInFlight = false;
						armDeepRoute("OPEN_PERMATA_BUTTON");
						scheduleHandoff(40L);
					})
					.build();
			return new MessageTemplate.Builder("Opening Permata Auto player...")
					.setTitle("Permata Auto")
					.setHeaderAction(Action.APP_ICON)
					.addAction(openAction)
					.build();
		}
	}
}
