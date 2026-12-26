package my.app.permata.auto;
// [PERMATA_VER] MPRS-v1.4 | 2026-12-26 | Ensure Coolwalk standby startup card hydrated when MediaPanelRouterService binds PermataMediaService + preserve Cockpit default on idle Permata Auto icon launch

import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.graphics.Color;
import android.os.IBinder;
import android.support.v4.media.session.MediaSessionCompat;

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

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;

import my.app.permata.PermataApplication;
import my.app.permata.media.service.PermataMediaService;
import my.app.utils.concurrent.HandlerExecutor;
import my.app.utils.function.Cancellable;
import my.app.utils.log.Log;

/**
 * Lightweight non-navigation {@link CarAppService} registered ahead of {@link MirrorServiceFS}
 * so Android Auto delivers Coolwalk Left Media Panel taps ({@code SHOW_MEDIA_PLAYBACK} /
 * {@code MEDIA_SHOW_PLAYBACK_VIEW}) into the split-screen App slot instead of the full-screen
 * Navigation/Map slot.
 *
 * <p>Registers {@link PermataMediaService}'s live {@link MediaSessionCompat.Token} with Android Auto's
 * CAL API 8 {@code MediaPlaybackManager} during {@link Session} {@code ON_CREATE}, and hands off
 * cleanly to {@link CarService} ({@link MainCarActivity}) while keeping Google Maps / Waze untouched.
 */
public class MediaPanelRouterService extends CarAppService {
	public static final String MODULE_VER = "MPRS-v1.4";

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
			@Nullable private MediaTokenRegistrar tokenRegistrar;

			{
				getLifecycle().addObserver(new DefaultLifecycleObserver() {
					@Override
					public void onCreate(@NonNull LifecycleOwner owner) {
						tokenRegistrar = new MediaTokenRegistrar(getCarContext());
						tokenRegistrar.bindAndRegister("session_onCreate");
					}

					@Override
					public void onDestroy(@NonNull LifecycleOwner owner) {
						if (tokenRegistrar != null) {
							tokenRegistrar.release();
							tokenRegistrar = null;
						}
					}
				});
			}

			@NonNull
			@Override
			public Screen onCreateScreen(@NonNull Intent intent) {
				int hostApi = getHostApiSafe(getCarContext());
				Log.i("[MEDIA_ROUTER][HANDOFF][" + MODULE_VER + "] onCreateScreen | displayType=" + displayType
						+ ", hostApi=" + hostApi
						+ ", action=" + (intent != null ? intent.getAction() : "null"));
				if (tokenRegistrar != null) {
					tokenRegistrar.ensureRegistered("onCreateScreen");
				}
				screen = new RouterScreen(getCarContext(), intent);
				return screen;
			}

			@Override
			public void onNewIntent(@NonNull Intent intent) {
				super.onNewIntent(intent);
				Log.i("[MEDIA_ROUTER][HANDOFF][" + MODULE_VER + "] onNewIntent | displayType=" + displayType
						+ ", action=" + (intent != null ? intent.getAction() : "null"));
				if (tokenRegistrar != null) {
					tokenRegistrar.ensureRegistered("onNewIntent");
				}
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

	private static int getHostApiSafe(@NonNull CarContext carContext) {
		try {
			return carContext.getCarAppApiLevel();
		} catch (Throwable ignored) {
			return -1;
		}
	}

	/**
	 * Session-scoped helper that binds directly to {@link PermataMediaService} using its public
	 * {@link PermataMediaService.ServiceBinder} (100% R8-safe) to obtain the live
	 * {@link MediaSessionCompat.Token} and register it with CAL API 8's
	 * {@code androidx.car.app.media.MediaPlaybackManager}.
	 */
	private static final class MediaTokenRegistrar {
		private final CarContext carContext;
		private final Context appContext;
		private boolean bound = false;
		private boolean released = false;
		@Nullable private PermataMediaService boundService;
		@Nullable private MediaSessionCompat.Token lastRegisteredToken;

		private final ServiceConnection conn = new ServiceConnection() {
			@Override
			public void onServiceConnected(ComponentName name, IBinder service) {
				if (released) {
					unbindSafe();
					return;
				}
				if (service instanceof PermataMediaService.ServiceBinder binder) {
					boundService = binder.getService();
					registerFromBoundService("onServiceConnected");
				} else {
					Log.w("[MEDIA_ROUTER][TOKEN][" + MODULE_VER + "] Unexpected binder from PermataMediaService");
				}
			}

			@Override
			public void onServiceDisconnected(ComponentName name) {
				boundService = null;
			}
		};

		MediaTokenRegistrar(@NonNull CarContext carContext) {
			this.carContext = carContext;
			this.appContext = carContext.getApplicationContext();
		}

		void bindAndRegister(@NonNull String trigger) {
			if (released) return;
			if (boundService != null) {
				registerFromBoundService(trigger);
				return;
			}
			if (bound) return;
			try {
				Intent intent = new Intent(appContext, PermataMediaService.class);
				intent.setAction(PermataMediaService.ACTION_MEDIA_SERVICE);
				intent.putExtra(PermataMediaService.INTENT_ATTR_NOTIF_COLOR,
						Color.parseColor(PermataMediaService.DEFAULT_NOTIF_COLOR));
				bound = appContext.bindService(intent, conn, Context.BIND_AUTO_CREATE);
				if (!bound) {
					Log.w("[MEDIA_ROUTER][TOKEN][" + MODULE_VER + "] bindService(PermataMediaService) returned false | trigger=" + trigger);
				}
			} catch (Throwable t) {
				Log.w("[MEDIA_ROUTER][TOKEN][" + MODULE_VER + "] bindService failed | trigger=" + trigger
						+ ", err=" + t.getClass().getSimpleName() + ": " + t.getMessage());
			}
		}

		void ensureRegistered(@NonNull String trigger) {
			if (released) return;
			if (boundService != null) {
				registerFromBoundService(trigger);
			} else if (!bound) {
				bindAndRegister(trigger);
			}
		}

		private void registerFromBoundService(@NonNull String trigger) {
			if (released || boundService == null) return;
			MediaSessionCompat.Token token = boundService.getSessionToken();
			if (token == null) {
				Log.w("[MEDIA_ROUTER][TOKEN][" + MODULE_VER + "] MediaPlaybackManager skipped | status=token_null, trigger=" + trigger);
				return;
			}
			if (token.equals(lastRegisteredToken)) {
				return;
			}
			String status = registerMediaPlaybackTokenReflective(carContext, token);
			if ("registered".equals(status)) {
				lastRegisteredToken = token;
			}
			boundService.restoreStartupStandbyCardIfIdle("media_router_bound");
			Log.i("[MEDIA_ROUTER][TOKEN][" + MODULE_VER + "] MediaPlaybackManager.registerMediaPlaybackToken -> "
					+ status + " | trigger=" + trigger + ", hostApi=" + getHostApiSafe(carContext));
		}

		void release() {
			released = true;
			boundService = null;
			unbindSafe();
		}

		private void unbindSafe() {
			if (!bound) return;
			bound = false;
			try {
				appContext.unbindService(conn);
			} catch (Throwable ignored) {
			}
		}
	}

	@NonNull
	private static String registerMediaPlaybackTokenReflective(@NonNull CarContext carContext,
															   @NonNull MediaSessionCompat.Token token) {
		try {
			Class<?> mgrCls = Class.forName("androidx.car.app.media.MediaPlaybackManager");
			Object mgr = null;
			try {
				mgr = carContext.getCarService(mgrCls);
			} catch (Throwable ignored) {
			}
			if (mgr == null) {
				try {
					mgr = carContext.getCarService("media_playback");
				} catch (Throwable ignored) {
				}
			}
			if (mgr == null) {
				return "mgr_null";
			}
			Method regMethod = mgrCls.getMethod("registerMediaPlaybackToken", MediaSessionCompat.Token.class);
			regMethod.invoke(mgr, token);
			return "registered";
		} catch (ClassNotFoundException e) {
			return "no_cal8_mgr";
		} catch (InvocationTargetException e) {
			Throwable cause = (e.getCause() != null) ? e.getCause() : e;
			return "err:" + cause.getClass().getSimpleName() + "(" + cause.getMessage() + ")";
		} catch (Throwable t) {
			return "err:" + t.getClass().getSimpleName() + "(" + t.getMessage() + ")";
		}
	}

	private static final class RouterScreen extends Screen {
		private final HandlerExecutor handler = PermataApplication.get().getHandler();
		@Nullable private Cancellable pendingHandoffTask;
		@Nullable private Cancellable pendingFinishTask;
		@NonNull private String lastReason;
		private volatile boolean initialTemplateServed = false;
		private volatile boolean handoffInFlight = false;
		private volatile boolean destroyed = false;

		RouterScreen(@NonNull CarContext ctx, @Nullable Intent initialIntent) {
			super(ctx);
			lastReason = resolveReason(initialIntent);
			armDeepRouteIfNeeded(lastReason);
			getLifecycle().addObserver(new DefaultLifecycleObserver() {
				@Override
				public void onResume(@NonNull LifecycleOwner owner) {
					if (initialTemplateServed && !handoffInFlight) {
						armDeepRouteIfNeeded(lastReason);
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

		private void armDeepRouteIfNeeded(@NonNull String reason) {
			if ("MEDIA_ROUTER_LAUNCH".equals(reason)
					&& MainCarActivity.liveInstance == null
					&& !PermataMediaService.isActiveCarMediaPlaying()) {
				Log.i("[MEDIA_ROUTER][HANDOFF][" + MODULE_VER + "] Cold idle Permata Player launch -> Preserving default Cockpit auto-start");
				return;
			}
			MainCarActivity.requestRouteToActiveMedia(reason);
		}

		void onHostNewIntent(@Nullable Intent intent) {
			if (destroyed) return;
			cancelPendingTasks();
			handoffInFlight = false;
			lastReason = resolveReason(intent);
			armDeepRouteIfNeeded(lastReason);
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
				scheduleCleanFinish(220L);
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
				boolean invoked = MainCarActivity.tryBringLiveCarActivityToFront(lastReason);
				Log.i("[MEDIA_ROUTER][HANDOFF][" + MODULE_VER + "] Tier-3 live CarActivity relaunch | invoked=" + invoked);
				pendingHandoffTask = handler.schedule(() -> executeHandoffTier(4), 260L);
			} else {
				handoffInFlight = false;
				if (MainCarActivity.activeInstance != null) {
					scheduleCleanFinish(160L);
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
						lastReason = "OPEN_PERMATA_BUTTON";
						armDeepRouteIfNeeded(lastReason);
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
