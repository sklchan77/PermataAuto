package my.app.permata.ui.activity;
// [PERMATA_VER] MAD-v4.15 | 2026-12-26 | Route restored Coolwalk Web standby tap to exact canonical video URL + saved timestamp with transparent return-to-main-feed armed

import static android.app.PendingIntent.FLAG_IMMUTABLE;
import static android.content.pm.ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE;
import static android.content.pm.ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT;
import static android.content.pm.PackageManager.PERMISSION_GRANTED;
import static android.provider.Settings.System.SCREEN_BRIGHTNESS;
import static android.util.Base64.URL_SAFE;
import static android.view.View.GONE;
import static android.view.View.VISIBLE;
import static android.view.ViewGroup.LayoutParams.MATCH_PARENT;
import static android.view.ViewGroup.LayoutParams.WRAP_CONTENT;
import static android.view.WindowManager.LayoutParams.FLAG_DISMISS_KEYGUARD;
import static android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON;
import static android.view.WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED;
import static android.view.WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON;
import static java.nio.charset.StandardCharsets.US_ASCII;
import static my.app.permata.BuildConfig.AUTO;
import static my.app.permata.action.KeyEventHandler.handleKeyEvent;
import static my.app.permata.ui.activity.MainActivityPrefs.BRIGHTNESS;
import static my.app.permata.ui.activity.MainActivityPrefs.CHANGE_BRIGHTNESS;
import static my.app.permata.ui.activity.MainActivityPrefs.CLOCK_POS;
import static my.app.permata.ui.activity.MainActivityPrefs.CUSTOM_THEME_ACTIVE;
import static my.app.permata.ui.activity.MainActivityPrefs.CUSTOM_THEME_ACTIVE_AA;
import static my.app.permata.ui.activity.MainActivityPrefs.LOCALE;
import static my.app.permata.ui.activity.MainActivityPrefs.THEME_AA;
import static my.app.permata.ui.activity.MainActivityPrefs.THEME_MAIN;
import static my.app.permata.ui.activity.MainActivityPrefs.THEME_RANDOM;
import static my.app.permata.ui.activity.MainActivityPrefs.VOICE_CONTROL_SUBST;
import static my.app.permata.ui.activity.MainActivityPrefs.VOICE_CONTROl_ENABLED;
import static my.app.permata.ui.activity.MainActivityPrefs.VOICE_CONTROl_FB;
import static my.app.utils.async.Completed.completed;
import static my.app.utils.async.Completed.completedVoid;
import static my.app.utils.async.Completed.failed;
import static my.app.utils.function.ResultConsumer.Cancel.isCancellation;
import static my.app.utils.ui.UiUtils.ID_NULL;
import static my.app.utils.ui.UiUtils.showAlert;
import static my.app.utils.ui.UiUtils.toIntPx;
import static my.app.utils.ui.activity.ActivityListener.FRAGMENT_CONTENT_CHANGED;

import android.Manifest;
import android.Manifest.permission;
import android.app.Activity;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.ActivityInfo;
import android.content.res.ColorStateList;
import android.content.res.Configuration;
import android.content.res.TypedArray;
import android.net.Uri;
import android.os.Build.VERSION;
import android.os.Build.VERSION_CODES;
import android.os.Bundle;
import android.os.OperationCanceledException;
import android.provider.Settings;
import android.speech.RecognitionListener;
import android.speech.RecognizerIntent;
import android.speech.SpeechRecognizer;
import android.support.v4.media.session.PlaybackStateCompat;
import android.text.TextUtils;
import android.util.Base64;
import android.util.DisplayMetrics;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowManager;
import android.widget.EditText;

import androidx.annotation.LayoutRes;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.StyleRes;
import androidx.appcompat.widget.AppCompatImageView;
import androidx.appcompat.widget.LinearLayoutCompat;
import androidx.constraintlayout.widget.ConstraintLayout;
import androidx.core.view.ViewCompat;
import androidx.core.view.WindowCompat;
import androidx.core.view.WindowInsetsCompat;
import androidx.core.view.WindowInsetsControllerCompat;
import androidx.core.widget.ContentLoadingProgressBar;
import androidx.fragment.app.Fragment;
import androidx.recyclerview.widget.RecyclerView;

import com.google.android.material.textview.MaterialTextView;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.LinkedList;
import java.util.List;
import java.util.Locale;

import my.app.permata.PermataApplication;
import my.app.permata.R;
import my.app.permata.action.Action;
import my.app.permata.action.Key;
import my.app.permata.addon.AddonManager;
import my.app.permata.addon.MediaLibAddon;
import my.app.permata.addon.PermataActivityAddon;
import my.app.permata.addon.PermataAddon;
import my.app.permata.addon.PermataFragmentAddon;
import my.app.permata.media.engine.MediaEngine;
import my.app.permata.media.engine.MediaEngineManager;
import my.app.permata.media.lib.AtvInterface;
import my.app.permata.media.lib.DefaultMediaLib;
import my.app.permata.media.lib.ExportedItem;
import my.app.permata.media.lib.ExtRoot;
import my.app.permata.media.lib.IntentPlayable;
import my.app.permata.media.lib.MediaLib;
import my.app.permata.media.lib.MediaLib.BrowsableItem;
import my.app.permata.media.lib.MediaLib.Item;
import my.app.permata.media.lib.MediaLib.PlayableItem;
import my.app.permata.media.lib.MediaLib.Playlist;
import my.app.permata.media.lib.SearchFolder;
import my.app.permata.media.pref.PlaybackControlPrefs;
import my.app.permata.media.service.MediaSessionCallback;
import my.app.permata.media.service.MediaSessionCallbackAssistant;
import my.app.permata.media.service.PermataMediaService;
import my.app.permata.media.service.PermataMediaService.LastPlayedCardInfo;
import my.app.permata.media.service.PermataServiceUiBinder;
import my.app.permata.ui.fragment.AudioEffectsFragment;
import my.app.permata.ui.fragment.FavoritesFragment;
import my.app.permata.ui.fragment.FoldersFragment;
import my.app.permata.ui.fragment.MainActivityFragment;
import my.app.permata.ui.fragment.MediaLibFragment;
import my.app.permata.ui.fragment.NavBarMediator;
import my.app.permata.ui.fragment.PlaylistsFragment;
import my.app.permata.ui.fragment.SettingsFragment;
import my.app.permata.ui.fragment.SubtitlesFragment;
import my.app.permata.ui.theme.CustomThemeManager;
import my.app.permata.ui.view.BodyLayout;
import my.app.permata.ui.view.ControlPanelView;
import my.app.permata.ui.view.VideoView;
import my.app.utils.app.App;
import my.app.utils.async.FutureSupplier;
import my.app.utils.async.Promise;
import my.app.utils.concurrent.HandlerExecutor;
import my.app.utils.event.ListenerLeakDetector;
import my.app.utils.function.Cancellable;
import my.app.utils.function.Function;
import my.app.utils.function.IntObjectFunction;
import my.app.utils.function.Supplier;
import my.app.utils.log.Log;
import my.app.utils.misc.MiscUtils;
import my.app.utils.pref.PreferenceStore;
import my.app.utils.ui.UiUtils;
import my.app.utils.ui.activity.ActivityDelegate;
import my.app.utils.ui.activity.AppActivity;
import my.app.utils.ui.fragment.ActivityFragment;
import my.app.utils.ui.menu.OverlayMenu;
import my.app.utils.ui.view.DialogBuilder;
import my.app.utils.ui.view.FloatingButton;
import my.app.utils.ui.view.NavBarView;
import my.app.utils.ui.view.ToolBarView;

/**
 * @author sklchan77
 */
public class MainActivityDelegate extends ActivityDelegate
		implements MediaSessionCallbackAssistant, PreferenceStore.Listener {
    public static final String MODULE_VER = "MAD-v4.15";
	private static volatile boolean carCrashHandlerInstalled;
	private static volatile boolean cteMethodsResolved;
	@Nullable private static java.lang.reflect.Method cteOnActiveMethod;
	@Nullable private static java.lang.reflect.Method cteOnPausedMethod;
	@Nullable private static java.lang.reflect.Method cteOnDestroyedMethod;
	public static final String INTENT_ACTION_OPEN = "open";
	public static final String INTENT_ACTION_PLAY = "play";
	public static final String INTENT_ACTION_UPDATE = "update";
	public static final String INTENT_ACTION_FINISH = "finish";
	private static final String INTENT_SCHEME = "permata";
	private final HandlerExecutor handler = new HandlerExecutor(App.get().getHandler().getLooper());
	private final NavBarMediator navBarMediator = new NavBarMediator();
	private final PermataServiceUiBinder mediaServiceBinder;
	private ToolBarView toolBar;
	private NavBarView navBar;
	private BodyLayout body;
	private ControlPanelView controlPanel;
	private FloatingButton floatingButton;
	private ContentLoadingProgressBar progressBar;
	private FutureSupplier<?> contentLoading;
	@Nullable private Runnable progressHideGuard;
	private boolean barsHidden;
	private boolean cockpitFullScreen;
	private boolean webCinemaFullScreen;
	private boolean floatingButtonHiddenByCockpit;
	private int savedCutoutMode = -1;
	private boolean pendingCockpitAutoStart;
	private boolean coldStandbyRouteInFlight;
	private boolean videoMode;
	private int brightness = 255;
	private SpeechListener speechListener;
	private VoiceCommandHandler voiceCommandHandler;

	public MainActivityDelegate(AppActivity activity, PermataServiceUiBinder binder) {
		super(activity);
		mediaServiceBinder = binder;
	}

	private String sessionTag() {
		return isCarActivity() ? "[CAR]" : "[PHONE]";
	}

	private String resolveFragmentName(int id) {
		if (id == ID_NULL) return "NONE";
		if (id == R.id.folders_fragment) return "FOLDERS";
		if (id == R.id.favorites_fragment) return "FAVORITES";
		if (id == R.id.playlists_fragment) return "PLAYLISTS";
		if (id == R.id.settings_fragment) return "SETTINGS";
		if (id == R.id.audio_effects_fragment) return "AUDIO_EFFECTS";
		if (id == R.id.subtitles_fragment) return "SUBTITLES";
		if (id == R.id.youtube_fragment) return "YOUTUBE";
		try {
			String entry = getContext().getResources().getResourceEntryName(id);
			if (entry != null) return entry.toUpperCase(Locale.US);
		} catch (Exception ignored) {}
		return "ID_0x" + Integer.toHexString(id);
	}

	private boolean isMediaLibFragmentId(int id) {
		if (id == R.id.folders_fragment || id == R.id.favorites_fragment || id == R.id.playlists_fragment) {
			return true;
		}
		if (getMediaLibFragment(id) != null) {
			return true;
		}
		for (PermataAddon a : AddonManager.get().getAddons()) {
			if ((a instanceof MediaLibAddon mla) && (mla.getFragmentId() == id)) {
				return true;
			}
		}
		return false;
	}

	@NonNull
	public static MainActivityDelegate get(Context ctx) {
		return (MainActivityDelegate) ActivityDelegate.get(ctx);
	}

	@NonNull
	@SuppressWarnings("unchecked")
	public static FutureSupplier<MainActivityDelegate> getActivityDelegate(Context ctx) {
		return (FutureSupplier<MainActivityDelegate>) ActivityDelegate.getActivityDelegate(ctx);
	}

	public static Context attachBaseContext(Context ctx) {
		MainActivityPrefs prefs = Prefs.instance;
		if (!prefs.hasPref(LOCALE)) return ctx;
		return PermataApplication.applyLocale(ctx, prefs.getLocalePref());
	}

	public static Uri toIntentUri(String action, String itemId) {
		String id = Base64.encodeToString(itemId.getBytes(US_ASCII), URL_SAFE);
		return new Uri.Builder().scheme(INTENT_SCHEME).authority(action).path(id).build();
	}

	@Nullable
	public static String intentUriToId(Uri u) {
		if ((u == null) || !INTENT_SCHEME.equals(u.getScheme())) return null;
		String id = u.getPath();
		return (id == null) ? null : new String(Base64.decode(id.substring(1), URL_SAFE), US_ASCII);
	}

	@Nullable
	public static String intentUriToAction(Uri u) {
		return (u != null) && INTENT_SCHEME.equals(u.getScheme()) ? u.getHost() : null;
	}

	@Override
	public void onActivityCreate(@Nullable Bundle state) {
		super.onActivityCreate(state);
		Intent intent = getIntent();
		if ((intent != null) && INTENT_ACTION_FINISH.equals(intent.getAction())) {
			Log.i(sessionTag() + "[LIFECYCLE] Delegate.onActivityCreate | action=INTENT_ACTION_FINISH -> finishing");
			finish();
			return;
		}

		Log.i(sessionTag() + "[LIFECYCLE][" + MODULE_VER + "] Delegate.onActivityCreate | state=" + (state == null ? "FRESH" : "RESTORED")
				+ ", intentAction=" + (intent != null ? intent.getAction() : "null"));

		getPrefs().addBroadcastListener(this);
		int navId;
		int fragmentId;

		if (state != null) {
			navId = state.getInt("navId", ID_NULL);
			fragmentId = state.getInt("fragmentId", ID_NULL);
		} else {
			navId = ID_NULL;
			fragmentId = ID_NULL;
		}

		AppActivity a = getAppActivity();
		PermataServiceUiBinder b = getMediaServiceBinder();
		Context ctx = a.getContext();
		b.getMediaSessionCallback().getSession().setSessionActivity(
				PendingIntent.getActivity(ctx, 0, new Intent(ctx, a.getClass()), FLAG_IMMUTABLE));
		b.getMediaSessionCallback().addAssistant(this, isCarActivityNotMirror() ? 0 : 1);
		boolean isCarMediaTap = isCarActivityNotMirror() && hasPendingCarMediaRouteReflective();
		LastPlayedCardInfo savedCard = isCarActivityNotMirror()
				? PermataMediaService.getLastPlayedCardInfo(ctx) : null;
		boolean tapTargetsNonNative = isCarMediaTap && savedCard != null
				&& ("WEB".equals(savedCard.sourceType) || "YOUTUBE".equals(savedCard.sourceType));
		boolean isNormalStart = (fragmentId == ID_NULL)
				&& ((intent == null) || (intent.getAction() == null) || Intent.ACTION_MAIN.equals(intent.getAction()));
		pendingCockpitAutoStart = isNormalStart
				&& !isCarMediaTap
				&& shouldAutoStartCockpitFullScreen()
				&& AddonManager.get().hasAddon(R.id.web_browser_fragment);
		if (tapTargetsNonNative) {
			PermataMediaService.prepareStandbyRouteForNonNative(ctx, savedCard.sourceType);
		} else if (!pendingCockpitAutoStart && !isCarMediaTap && b.getCurrentItem() == null) {
			b.getMediaSessionCallback().onPrepare();
		}
		init();

		for (PermataAddon addon : AddonManager.get().getAddons()) {
			if (addon instanceof PermataActivityAddon)
				((PermataActivityAddon) addon).onActivityCreate(this);
		}
		notifyCockpitTelemetry("onAppActivityActive", isCarActivity());

		String[] perms = getRequiredPermissions();
		a.checkPermissions(perms).onCompletion((result, fail) -> {
			if (fail != null) {
				if (!isCarActivityNotMirror()) Log.e(fail);
			} else {
				Log.d("Requested permissions: ", Arrays.toString(perms),
						". Result: " + Arrays.toString(result));
			}

			if (fragmentId != ID_NULL) {
				setActiveNavItemId(navId);
				showFragment(fragmentId);
				return;
			}

			if ((intent != null) && !Intent.ACTION_MAIN.equals(intent.getAction())) {
				handleIntent(intent).onCompletion((r, err) -> {
					if (err != null) Log.e(err, "Failed to handle intent ", intent);
					if ((r == null) || !r) defaultIntent();
				});
			} else {
				defaultIntent();
			}
		});
	}

	@Override
	protected void onActivityNewIntent(Intent intent) {
		super.onActivityNewIntent(intent);
		handleIntent(intent);
	}

	private FutureSupplier<Boolean> handleIntent(Intent intent) {
		if (INTENT_ACTION_FINISH.equals(intent.getAction())) {
			finish();
			return completed(true);
		}

		for (PermataAddon a : AddonManager.get().getAddons()) {
			if (a.handleIntent(this, intent)) return completed(true);
		}

		Uri u = intent.getData();

		if (u != null) {
			if (INTENT_SCHEME.equals(u.getScheme())) {
				String action = u.getHost();
				if (action == null) return completed(false);
				String id = u.getPath();
				if (id == null) return completed(false);
				id = new String(Base64.decode(id.substring(1), URL_SAFE), US_ASCII);

				if (INTENT_ACTION_OPEN.equals(action)) {
					goToItem(id).map(MiscUtils::nonNull);
					return completed(true);
				} else if (INTENT_ACTION_PLAY.equals(action)) {
					goToItem(id).map(i -> {
						if (!(i instanceof PlayableItem)) return false;
						getMediaServiceBinder().playItem((PlayableItem) i);
						return true;
					});
					return completed(true);
				}
			} else if (Intent.ACTION_VIEW.equals(intent.getAction())) {
				PlayableItem i = new IntentPlayable(this, u);
				getMediaServiceBinder().stop();
				post(() -> {
					if (!(getActiveFragment() instanceof MediaLibFragment))
						goToCurrent().onSuccess(v -> getMediaServiceBinder().playItem(i));
					else getMediaServiceBinder().playItem(i);
				});
			}
		}

		return completed(false);
	}

	private void defaultIntent() {
		if (getActiveFragment() != null || coldStandbyRouteInFlight) {
			checkUpdates();
			return;
		}

		String pendingMediaRoute = consumePendingCarMediaRouteReflective();
		if (pendingMediaRoute != null && routeToActiveMediaPlayback(pendingMediaRoute)) {
			checkUpdates();
			return;
		}

		if (shouldAutoStartCockpitFullScreen() && AddonManager.get().hasAddon(R.id.web_browser_fragment)) {
			if (!cockpitFullScreen) {
				pendingCockpitAutoStart = true;
				applyCockpitFullScreenImmediate(true, false);
			}
			Log.i(sessionTag() + "[DECISION] Cockpit Auto-Start Full-Screen (Car IHU) -> WEB_BROWSER_FRAGMENT");
			showFragment(R.id.web_browser_fragment);
			checkUpdates();
			return;
		}

		String showAddon = getPrefs().getShowAddonOnStartPref();
		if (showAddon != null) {
			PermataAddon addon = AddonManager.get().getAddon(showAddon);

			if (addon instanceof PermataFragmentAddon) {
				showFragment(((PermataFragmentAddon) addon).getFragmentId());
				checkUpdates();
				return;
			}
		}

		FutureSupplier<Boolean> f = goToCurrent().onCompletion((ok, fail1) -> {
			if ((fail1 != null) && !isCancellation(fail1)) {
				Log.e(fail1, "Last played track not found");
			}
			if ((ok == null) || !ok) showFragment(R.id.folders_fragment);
			checkUpdates();
		});

		if (!f.isDone() || f.isFailed() || !Boolean.TRUE.equals(f.peek())) {
			showFragment(R.id.folders_fragment);
			setContentLoading(f);
		}
	}

	private void checkUpdates() {
		if (!AUTO) return;
		if (getAppActivity() instanceof MainActivity a) a.uninstallControl().thenRun(() -> {
			if (getPrefs().getCheckUpdatesPref()) a.checkUpdates();
		});
	}

	@Override
	protected void setUncaughtExceptionHandler() {
		if (!AUTO) return;
		if (getAppActivity().isCarActivity()) {
			if (!carCrashHandlerInstalled) {
				carCrashHandlerInstalled = true;
				Thread.UncaughtExceptionHandler prev = Thread.getDefaultUncaughtExceptionHandler();
				Thread.setDefaultUncaughtExceptionHandler((t, ex) -> {
					try {
						Log.e(ex, "[CAR][FATAL_CRASH][" + MODULE_VER + "] Uncaught exception on thread=" + t.getName());
					} catch (Throwable ignored) {}
					if (prev != null) prev.uncaughtException(t, ex);
				});
			}
			return;
		}
		super.setUncaughtExceptionHandler();
	}

	@Override
	protected void onActivitySaveInstanceState(@NonNull Bundle outState) {
		super.onActivitySaveInstanceState(outState);
		Activity a = (getAppActivity() instanceof Activity act) ? act : null;
		if (isRecreating() || (a != null && a.isChangingConfigurations())) {
			outState.putInt("navId", getActiveNavItemId());
			outState.putInt("fragmentId", getActiveFragmentId());
		}
	}

	public void recreate() {
		if (AUTO && isCarActivityNotMirror()) showAlert(getContext(), R.string.please_restart_app);
		else getHandler().post(super::recreate);
	}

	@Override
	public void onActivityResume() {
		super.onActivityResume();
		checkMirroringMode(true);
		CustomThemeManager.applyIfCustom(this);
		if (cockpitFullScreen) {
			enforceCockpitFullScreenBars();
			applyCockpitSystemBars(true);
			setSystemUiVisibility();
		} else if (webCinemaFullScreen) {
			enforceWebCinemaFullScreenBars();
			if (!getAppActivity().isCarActivity()) applyCockpitSystemBars(true);
			setSystemUiVisibility();
		}
		for (PermataAddon addon : AddonManager.get().getAddons()) {
			if (addon instanceof PermataActivityAddon)
				((PermataActivityAddon) addon).onActivityResume(this);
		}
		notifyCockpitTelemetry("onAppActivityActive", isCarActivity());
	}

	@Override
	protected void onActivityPause() {
		super.onActivityPause();
		notifyCockpitTelemetry("onAppActivityPaused", null);
		for (PermataAddon addon : AddonManager.get().getAddons()) {
			if (addon instanceof PermataActivityAddon)
				((PermataActivityAddon) addon).onActivityPause(this);
		}
	}

	@Override
	public void onActivityDestroy() {
		Log.i(sessionTag() + "[LIFECYCLE] Delegate.onActivityDestroy");
		super.onActivityDestroy();
		handler.close();
		getMediaServiceBinder().getMediaSessionCallback().removeAssistant(this);
		getPrefs().removeBroadcastListener(this);
		if (speechListener != null) speechListener.destroy();

		notifyCockpitTelemetry("onAppActivityDestroyed", null);
		for (PermataAddon addon : AddonManager.get().getAddons()) {
			if (addon instanceof PermataActivityAddon)
				((PermataActivityAddon) addon).onActivityDestroy(this);
		}

		if (my.app.utils.BuildConfig.D) {
			boolean leaks = ListenerLeakDetector.hasLeaks((b, l) -> {
				if (l instanceof ExportedItem.ListenerWrapper)
					l = ((ExportedItem.ListenerWrapper) l).getListener();
				if (l instanceof Key.PrefsListener) return false;
				if (l instanceof PermataAddon) return false;
				if (l instanceof AtvInterface) return false;
				if ((l instanceof DefaultMediaLib) && (b instanceof DefaultMediaLib)) return false;
				if ((l instanceof MediaEngineManager) && (b instanceof DefaultMediaLib)) return false;
				return (!(l instanceof AddonManager)) ||
						(b != PermataApplication.get().getPreferenceStore());
			});
			if (leaks) Log.e(new IllegalStateException("Listener leaks detected!"));
		}
	}

	private static void resolveCockpitTelemetryMethods() {
		if (cteMethodsResolved) return;
		synchronized (MainActivityDelegate.class) {
			if (cteMethodsResolved) return;
			try {
				Class<?> cls = Class.forName("my.app.permata.addon.web.CockpitTelemetryEngine");
				cteOnActiveMethod = cls.getMethod("onAppActivityActive", Context.class, int.class, boolean.class);
				cteOnPausedMethod = cls.getMethod("onAppActivityPaused", Context.class);
				cteOnDestroyedMethod = cls.getMethod("onAppActivityDestroyed", Context.class, int.class);
			} catch (Throwable ignored) {
				// Web addon not present or telemetry engine unavailable
			} finally {
				cteMethodsResolved = true;
			}
		}
	}

	private void notifyCockpitTelemetry(@NonNull String methodName, @Nullable Boolean isCarMode) {
		try {
			resolveCockpitTelemetryMethods();
			Context appCtx = getContext().getApplicationContext();
			int token = System.identityHashCode(this);
			if ("onAppActivityActive".equals(methodName)) {
				if (cteOnActiveMethod != null) {
					cteOnActiveMethod.invoke(null, appCtx, token, Boolean.TRUE.equals(isCarMode));
				}
			} else if ("onAppActivityDestroyed".equals(methodName)) {
				if (cteOnDestroyedMethod != null) {
					cteOnDestroyedMethod.invoke(null, appCtx, token);
				}
			} else if (cteOnPausedMethod != null) {
				cteOnPausedMethod.invoke(null, appCtx);
			}
		} catch (Throwable ignored) {
			// Web addon not present or telemetry engine unavailable
		}
	}

	public void onActivityFinish() {
		super.onActivityFinish();
	}

	@NonNull
	@Override
	public PermataActivity getAppActivity() {
		return (PermataActivity) super.getAppActivity();
	}

	@Override
	protected boolean animateFragmentTransitions() {
		return !getAppActivity().isCarActivity();
	}

	public boolean isCarActivity() {
		return AUTO && getAppActivity().isCarActivity() || PermataApplication.get().isMirroringMode();
	}

	public boolean isCarActivityNotMirror() {
		return isCarActivity();
	}

	@NonNull
	public MainActivityPrefs getPrefs() {
		return Prefs.instance;
	}

	@NonNull
	public PlaybackControlPrefs getPlaybackControlPrefs() {
		return getMediaServiceBinder().getMediaSessionCallback().getPlaybackControlPrefs();
	}

	@StyleRes
	public static int getThemeRes(Context ctx, boolean auto) {
		int effectiveTheme = CustomThemeManager.resolveEffectiveThemeId(auto);
		return switch (effectiveTheme) {
			case MainActivityPrefs.THEME_LIGHT -> R.style.AppTheme_Light;
			case MainActivityPrefs.THEME_SYSTEM -> {
				if ((ctx.getResources().getConfiguration().uiMode & Configuration.UI_MODE_NIGHT_MASK) ==
						Configuration.UI_MODE_NIGHT_YES)
					yield R.style.AppTheme_Dark;
				else yield R.style.AppTheme_Light;
			}
			case MainActivityPrefs.THEME_BLACK -> R.style.AppTheme_Black;
			case MainActivityPrefs.THEME_STAR_WARS -> R.style.AppTheme_BlackStarWars;
			case MainActivityPrefs.THEME_PURPLE -> R.style.AppTheme_Purple;
			case MainActivityPrefs.THEME_CLASSIC -> R.style.AppTheme_Classic;
			case MainActivityPrefs.THEME_CUSTOM -> {
				CustomThemeManager.Palette p = CustomThemeManager.resolveEffectiveCustomPalette(auto);
				yield (p != null) ? CustomThemeManager.getBaseStyleForCustom(p) : R.style.AppTheme_Dark;
			}
			default -> R.style.AppTheme_Dark;
		};
	}

	public static void setTheme(Context ctx, boolean auto) {
		@StyleRes int theme = getThemeRes(ctx, auto);
		ctx.setTheme(theme);
		if ((VERSION.SDK_INT >= VERSION_CODES.S) && (ctx instanceof Activity a)) {
			a.getSplashScreen().setSplashScreenTheme(theme);
		}
	}

	@Override
	public boolean interceptTouchEvent(MotionEvent e, Function<MotionEvent, Boolean> view) {
		if (isCarActivity() && e != null) {
			int act = e.getActionMasked();
			if (act == MotionEvent.ACTION_DOWN || act == MotionEvent.ACTION_MOVE) {
				CarSmartRenderEngine.get().recordTouchEvent(e.getEventTime(), "car_touch");
			}
		}
		if (AUTO && (e.getAction() == MotionEvent.ACTION_DOWN)) {
			PermataActivity a = getAppActivity();

			if (a.isInputActive()) {
				a.stopInput();
				return true;
			}
		}

		return super.interceptTouchEvent(e, view);
	}

	@Override
	public boolean isFullScreen() {
		if (cockpitFullScreen || webCinemaFullScreen) return true;
		if (videoMode || getPrefs().getFullscreenPref(this)) {
			if (isCarActivityNotMirror()) {
				PermataServiceUiBinder b = getMediaServiceBinder();
				return !b.getMediaSessionCallback().getPlaybackControlPrefs().getVideoAaShowStatusPref();
			} else {
				return true;
			}
		} else {
			return false;
		}
	}

	@Override
	public void setFullScreen(boolean fullScreen) {
		if (getAppActivity().isCarActivity()) {
			return;
		}
		super.setFullScreen(fullScreen);
	}

	public boolean isGridView() {
		ActivityFragment f = getActiveFragment();

		if ((f instanceof MediaLibFragment) && ((MediaLibFragment) f).isGridSupported()) {
			return getPrefs().getGridViewPref(this);
		} else {
			return false;
		}
	}

	@NonNull
	public PermataServiceUiBinder getMediaServiceBinder() {
		return mediaServiceBinder;
	}

	public MediaSessionCallback getMediaSessionCallback() {
		return getMediaServiceBinder().getMediaSessionCallback();
	}

	@NonNull
	public MediaLib getLib() {
		return getMediaServiceBinder().getLib();
	}

	@Nullable
	public PlayableItem getCurrentPlayable() {
		return getMediaServiceBinder().getCurrentItem();
	}

	public ToolBarView getToolBar() {
		return toolBar;
	}

	@Override
	public float getToolBarSize() {
		return getPrefs().getToolBarSizePref(this);
	}

	public NavBarView getNavBar() {
		return navBar;
	}

	@Override
	public float getNavBarSize() {
		return getPrefs().getNavBarSizePref(this);
	}

	public BodyLayout getBody() {
		return body;
	}

	public NavBarMediator getNavBarMediator() {
		return navBarMediator;
	}

	public ControlPanelView getControlPanel() {
		return controlPanel;
	}

	public FloatingButton getFloatingButton() {
		return floatingButton;
	}

	@Override
	public float getTextIconSize() {
		return getPrefs().getTextIconSizePref(this);
	}

	public boolean isBarsHidden() {
		return barsHidden || cockpitFullScreen || webCinemaFullScreen;
	}

	public boolean isCockpitFullScreen() {
		return cockpitFullScreen;
	}

	public boolean isWebCinemaFullScreen() {
		return webCinemaFullScreen;
	}

	public boolean shouldAutoStartCockpitFullScreen() {
		return getPrefs().shouldAutoStartCockpitFullScreen(this);
	}

	public boolean consumePendingCockpitAutoStart() {
		if (!pendingCockpitAutoStart) return false;
		pendingCockpitAutoStart = false;
		return true;
	}

	public void enforceCockpitFullScreenBars() {
		if (!this.cockpitFullScreen) return;
		ControlPanelView cp = getControlPanel();
		if (cp != null) {
			cp.setCockpitFullScreenHidden(true);
			if (cp.getVisibility() != GONE) cp.setVisibility(GONE);
		}
		ToolBarView tb = getToolBar();
		if (tb != null) {
			tb.animate().withEndAction(null).cancel();
			tb.setAlpha(1f);
			if (tb.getVisibility() != GONE) tb.setVisibility(GONE);
		}
		NavBarView nb = getNavBar();
		if (nb != null) {
			nb.animate().withEndAction(null).cancel();
			nb.setAlpha(1f);
			if (nb.getVisibility() != GONE) nb.setVisibility(GONE);
		}
		FloatingButton fb = getFloatingButton();
		if (fb != null && fb.getVisibility() != GONE) {
			if (fb.getVisibility() == VISIBLE) floatingButtonHiddenByCockpit = true;
			fb.setVisibility(GONE);
		}
		if (progressBar != null && progressBar.getVisibility() != GONE) {
			progressBar.setVisibility(GONE);
		}
		View root = findViewById(R.id.main_activity);
		if (root != null && (root.getPaddingLeft() != 0 || root.getPaddingTop() != 0
				|| root.getPaddingRight() != 0 || root.getPaddingBottom() != 0)) {
			root.setPadding(0, 0, 0, 0);
		}
	}

	private void applyCockpitSystemBars(boolean fullScreen) {
		try {
			Window w = getWindow();
			if (w == null) return;
			View decor = w.getDecorView();
			if (VERSION.SDK_INT >= VERSION_CODES.P && !getAppActivity().isCarActivity()) {
				WindowManager.LayoutParams lp = w.getAttributes();
				if (fullScreen) {
					if (savedCutoutMode < 0) savedCutoutMode = lp.layoutInDisplayCutoutMode;
					lp.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES;
					w.setAttributes(lp);
				} else if (savedCutoutMode >= 0) {
					lp.layoutInDisplayCutoutMode = savedCutoutMode;
					savedCutoutMode = -1;
					w.setAttributes(lp);
				}
			}
			WindowInsetsControllerCompat controller = WindowCompat.getInsetsController(w, decor);
			if (controller != null) {
				if (fullScreen) {
					controller.setSystemBarsBehavior(
							WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
					controller.hide(WindowInsetsCompat.Type.systemBars());
				} else if (!isFullScreen()) {
					controller.show(WindowInsetsCompat.Type.systemBars());
				}
			}
		} catch (Throwable ignored) {}
	}

	private void applyCockpitFullScreenImmediate(boolean fullScreen, boolean broadcast) {
		if (this.cockpitFullScreen == fullScreen) {
			if (fullScreen) {
				enforceCockpitFullScreenBars();
				applyCockpitSystemBars(true);
			}
			return;
		}
		if (fullScreen) this.webCinemaFullScreen = false;
		this.cockpitFullScreen = fullScreen;
		if (isCarActivity()) {
			CarSmartRenderEngine.get().setCockpitVisible(fullScreen);
		}
		Log.i(sessionTag() + "[DECISION][" + MODULE_VER + "] CockpitFullScreen Changed | enabled=" + fullScreen);

		ControlPanelView cp = getControlPanel();
		if (cp != null) {
			cp.setCockpitFullScreenHidden(fullScreen);
		}

		ToolBarView tb = getToolBar();
		NavBarView nb = getNavBar();
		if (tb != null) {
			tb.animate().withEndAction(null).cancel();
			tb.setAlpha(1f);
			if (fullScreen) {
				tb.setVisibility(GONE);
			} else if (!barsHidden && tb.getMediator() != ToolBarView.Mediator.Invisible.instance) {
				tb.setVisibility(VISIBLE);
			}
		}
		if (nb != null) {
			nb.animate().withEndAction(null).cancel();
			nb.setAlpha(1f);
			if (fullScreen) {
				nb.setVisibility(GONE);
			} else if (!barsHidden) {
				nb.setVisibility(VISIBLE);
			}
		}
		FloatingButton fb = getFloatingButton();
		if (fb != null) {
			if (fullScreen) {
				if (fb.getVisibility() == VISIBLE) {
					floatingButtonHiddenByCockpit = true;
					fb.setVisibility(GONE);
				}
			} else if (floatingButtonHiddenByCockpit) {
				floatingButtonHiddenByCockpit = false;
				fb.setVisibility(VISIBLE);
			}
		}

		View root = findViewById(R.id.main_activity);
		if (root != null) {
			if (fullScreen) {
				root.setPadding(0, 0, 0, 0);
			} else if (VERSION.SDK_INT >= VERSION_CODES.VANILLA_ICE_CREAM && !getAppActivity().isCarActivity()) {
				ViewCompat.requestApplyInsets(root);
			}
		}

		applyCockpitSystemBars(fullScreen);
		setSystemUiVisibility();
		if (broadcast) fireBroadcastEvent(FRAGMENT_CONTENT_CHANGED);
		if (fullScreen) enforceCockpitFullScreenBars();
	}

	/**
	 * Master True Full-Screen toggle for Cockpit Homepage:
	 * Hides Web Browser URL bar (ToolBarView), Status Bar / System Insets,
	 * Navigation Bar (bottom/left/right), and Media Playing Bar (ControlPanelView).
	 * Automatically restores all bars to user's Permata Auto settings when disabled
	 * or when navigating away from Cockpit Homepage.
	 */
	public void setCockpitFullScreen(boolean fullScreen) {
		if (android.os.Looper.myLooper() == App.get().getHandler().getLooper()) {
			applyCockpitFullScreenImmediate(fullScreen, true);
		} else {
			App.get().getHandler().post(() -> applyCockpitFullScreenImmediate(fullScreen, true));
		}
	}

	public void enforceWebCinemaFullScreenBars() {
		if (!this.webCinemaFullScreen || this.cockpitFullScreen) return;
		try {
			ControlPanelView cp = getControlPanel();
			if (cp != null) {
				cp.setCockpitFullScreenHidden(true);
				if (cp.getVisibility() != GONE) cp.setVisibility(GONE);
			}
			ToolBarView tb = getToolBar();
			if (tb != null) {
				tb.animate().withEndAction(null).cancel();
				tb.setAlpha(1f);
				if (tb.getVisibility() != GONE) tb.setVisibility(GONE);
			}
			NavBarView nb = getNavBar();
			if (nb != null) {
				nb.animate().withEndAction(null).cancel();
				nb.setAlpha(1f);
				if (nb.getVisibility() != GONE) nb.setVisibility(GONE);
			}
			if (progressBar != null && progressBar.getVisibility() != GONE) {
				progressBar.setVisibility(GONE);
			}
			// Keep FloatingButton visible without mutating ConstraintLayout child order (never call bringToFront)
			FloatingButton fb = getFloatingButton();
			if (fb != null && floatingButtonHiddenByCockpit) {
				floatingButtonHiddenByCockpit = false;
				fb.setVisibility(VISIBLE);
			}
			View root = findViewById(R.id.main_activity);
			if (root != null && (root.getPaddingLeft() != 0 || root.getPaddingTop() != 0
					|| root.getPaddingRight() != 0 || root.getPaddingBottom() != 0)) {
				root.setPadding(0, 0, 0, 0);
			}
		} catch (Throwable t) {
			Log.e(t, sessionTag() + "[" + MODULE_VER + "] enforceWebCinemaFullScreenBars failed");
		}
	}

	private void applyWebCinemaFullScreenImmediate(boolean fullScreen, boolean broadcast) {
		if (fullScreen && this.cockpitFullScreen) return;
		try {
			if (this.webCinemaFullScreen == fullScreen) {
				if (fullScreen) {
					enforceWebCinemaFullScreenBars();
					if (!getAppActivity().isCarActivity()) applyCockpitSystemBars(true);
				}
				return;
			}
			this.webCinemaFullScreen = fullScreen;
			Log.i(sessionTag() + "[DECISION][" + MODULE_VER + "] WebCinemaFullScreen Changed | enabled=" + fullScreen);

			ControlPanelView cp = getControlPanel();
			if (cp != null && !this.cockpitFullScreen) {
				cp.setCockpitFullScreenHidden(fullScreen);
			}

			ToolBarView tb = getToolBar();
			NavBarView nb = getNavBar();
			if (tb != null && !this.cockpitFullScreen) {
				tb.animate().withEndAction(null).cancel();
				tb.setAlpha(1f);
				if (fullScreen) {
					tb.setVisibility(GONE);
				} else if (!barsHidden && tb.getMediator() != ToolBarView.Mediator.Invisible.instance) {
					tb.setVisibility(VISIBLE);
				}
			}
			if (nb != null && !this.cockpitFullScreen) {
				nb.animate().withEndAction(null).cancel();
				nb.setAlpha(1f);
				if (fullScreen) {
					nb.setVisibility(GONE);
				} else if (!barsHidden) {
					nb.setVisibility(VISIBLE);
				}
			}
			FloatingButton fb = getFloatingButton();
			if (fb != null && !this.cockpitFullScreen && floatingButtonHiddenByCockpit) {
				floatingButtonHiddenByCockpit = false;
				fb.setVisibility(VISIBLE);
			}

			View root = findViewById(R.id.main_activity);
			if (root != null && !this.cockpitFullScreen) {
				if (fullScreen) {
					root.setPadding(0, 0, 0, 0);
				} else if (VERSION.SDK_INT >= VERSION_CODES.VANILLA_ICE_CREAM && !getAppActivity().isCarActivity()) {
					ViewCompat.requestApplyInsets(root);
				}
			}

			if (!this.cockpitFullScreen) {
				if (!getAppActivity().isCarActivity()) {
					applyCockpitSystemBars(fullScreen);
				}
				setSystemUiVisibility();
			}
			if (broadcast) fireBroadcastEvent(FRAGMENT_CONTENT_CHANGED);
			if (fullScreen) enforceWebCinemaFullScreenBars();
		} catch (Throwable t) {
			Log.e(t, sessionTag() + "[" + MODULE_VER + "] applyWebCinemaFullScreenImmediate failed | enabled=" + fullScreen);
		}
	}

	/**
	 * True Full-Screen toggle for Web Reels Cinema Mode (TikTok / Instagram Reels / Facebook Reels):
	 * Hides URL bar (ToolBarView), Navigation Bar (NavBarView), Media Control/Progress Bar
	 * (ControlPanelView), Loading ProgressBar, and System Status Bar while keeping the main
	 * floating BACK/Menu circle button visible so all bars can be restored with 1 tap.
	 */
	public void setWebCinemaFullScreen(boolean fullScreen) {
		if (android.os.Looper.myLooper() == App.get().getHandler().getLooper()) {
			applyWebCinemaFullScreenImmediate(fullScreen, true);
		} else {
			App.get().getHandler().post(() -> applyWebCinemaFullScreenImmediate(fullScreen, true));
		}
	}

	public void setBarsHidden(boolean barsHidden) {
		App.get().getHandler().post(() -> {
			if (this.barsHidden == barsHidden) return;
			this.barsHidden = barsHidden;
			if (this.cockpitFullScreen) {
				enforceCockpitFullScreenBars();
				return;
			}
			if (this.webCinemaFullScreen) {
				enforceWebCinemaFullScreenBars();
				return;
			}
			ToolBarView tb = getToolBar();
			NavBarView nb = getNavBar();
			boolean animateTb = (tb != null) && (tb.getMediator() != ToolBarView.Mediator.Invisible.instance);

			if (tb != null) tb.animate().withEndAction(null).cancel();
			if (nb != null) nb.animate().withEndAction(null).cancel();

			if (!animateFragmentTransitions()) {
				if (tb != null) {
					tb.setAlpha(1f);
					if (animateTb) tb.setVisibility(barsHidden ? GONE : VISIBLE);
				}
				if (nb != null) {
					nb.setAlpha(1f);
					nb.setVisibility(barsHidden ? GONE : VISIBLE);
				}
				return;
			}

			if (barsHidden) {
				if (animateTb) {
					tb.animate().alpha(0f).setDuration(150).withEndAction(() -> {
						if (this.barsHidden) tb.setVisibility(GONE);
						tb.setAlpha(1f);
					}).start();
				} else if (tb != null) {
					tb.setAlpha(1f);
				}
				if (nb != null) {
					nb.animate().alpha(0f).setDuration(150).withEndAction(() -> {
						if (this.barsHidden) nb.setVisibility(GONE);
						nb.setAlpha(1f);
					}).start();
				}
			} else {
				if (animateTb) {
					tb.setAlpha(0f);
					tb.setVisibility(VISIBLE);
					tb.animate().alpha(1f).setDuration(150).withEndAction(null).start();
				} else if (tb != null) {
					tb.setAlpha(1f);
				}
				if (nb != null) {
					nb.setAlpha(0f);
					nb.setVisibility(VISIBLE);
					nb.animate().alpha(1f).setDuration(150).withEndAction(null).start();
				}
			}
		});
	}

	public void setVideoMode(boolean videoMode, @Nullable VideoView v) {
		if (videoMode == this.videoMode) return;
		Log.i(sessionTag() + "[DECISION][" + MODULE_VER + "] VideoMode Changed | enabled=" + videoMode);
		if (isCarActivity()) {
			CarSmartRenderEngine.get().setVideoPlaybackActive(videoMode, "video_mode");
		}
		ControlPanelView cp = getControlPanel();

		if (videoMode) {
			this.videoMode = true;
			setSystemUiVisibility();
			keepScreenOn(true);
			if (cp != null) cp.enableVideoMode(v);
		} else {
			this.videoMode = false;
			setSystemUiVisibility();
			keepScreenOn(false);
			if (cp != null) cp.disableVideoMode();
			setBarsHidden(false);
		}

		if (!checkMirroringMode(false)) {
			MainActivityPrefs p = getPrefs();

			if (p.getChangeBrightnessPref()) {
				if (videoMode) {
					brightness = getBrightness();
					setBrightness(p.getBrightnessPref());
				} else {
					setBrightness(brightness);
				}
			}
			if (p.getLandscapeVideoPref()) {
				if (videoMode) {
					getAppActivity().setRequestedOrientation(SCREEN_ORIENTATION_SENSOR_LANDSCAPE);
				} else {
					getAppActivity().setRequestedOrientation(ActivityInfo.SCREEN_ORIENTATION_SENSOR);
				}
			}
		}

		fireBroadcastEvent(FRAGMENT_CONTENT_CHANGED);
	}

	private boolean checkMirroringMode(boolean clearFlags) {
		if (!AUTO) return false;
		var app = PermataApplication.get();
		if (getAppActivity().isCarActivity()) return app.isMirroringMode();
		var screenOnFlags =
				FLAG_KEEP_SCREEN_ON | FLAG_TURN_SCREEN_ON | FLAG_DISMISS_KEYGUARD | FLAG_SHOW_WHEN_LOCKED;
		if (!app.isMirroringMode()) {
			if (clearFlags) getWindow().clearFlags(screenOnFlags);
			return false;
		}
		setFullScreen(true);
		getWindow().addFlags(screenOnFlags);
		getAppActivity().setRequestedOrientation(
				app.isMirroringLandscape() ? SCREEN_ORIENTATION_SENSOR_LANDSCAPE :
						SCREEN_ORIENTATION_SENSOR_PORTRAIT);
		return true;
	}

	public void keepScreenOn(boolean on) {
		if (on) getWindow().addFlags(FLAG_KEEP_SCREEN_ON);
		else getWindow().clearFlags(FLAG_KEEP_SCREEN_ON);
	}

	public int getBrightness() {
		return Settings.System.getInt(getContext().getContentResolver(), SCREEN_BRIGHTNESS, 255);
	}

	public void setBrightness(int br) {
		try {
			Settings.System.putInt(getContext().getContentResolver(), SCREEN_BRIGHTNESS, br);
		} catch (SecurityException ex) {
			Log.e(ex, "Failed to change brightness");
		}
	}

	public boolean isVideoMode() {
		return videoMode;
	}

	private void hideContentLoadingBar() {
		if (progressBar == null) return;
		if (progressHideGuard != null) {
			progressBar.removeCallbacks(progressHideGuard);
			progressHideGuard = null;
		}
		progressBar.hide();
		// Guard against AndroidX ContentLoadingProgressBar's delayed show/hide race leaving the spinner visible
		Runnable guard = () -> {
			progressHideGuard = null;
			if (this.contentLoading == null && progressBar != null && progressBar.getVisibility() != GONE) {
				progressBar.setVisibility(GONE);
			}
		};
		progressHideGuard = guard;
		progressBar.postDelayed(guard, 600L);
	}

	public void setContentLoading(FutureSupplier<?> contentLoading) {
		if (this.contentLoading != null) {
			this.contentLoading.cancel();
			this.contentLoading = null;
		}

		if (progressHideGuard != null && progressBar != null) {
			progressBar.removeCallbacks(progressHideGuard);
			progressHideGuard = null;
		}
		if (contentLoading == null || contentLoading.isDone()) {
			hideContentLoadingBar();
			return;
		}
		if (progressBar != null && !cockpitFullScreen && !webCinemaFullScreen) {
			progressBar.show();
		}

		var cl = this.contentLoading = contentLoading.main();
		cl.onCompletion((r, f) -> {
			if ((f != null) && !isCancellation(f)) Log.d(f);
			if (this.contentLoading == cl) {
				this.contentLoading = null;
				hideContentLoadingBar();
			}
		});
	}

	public void backToNavFragment() {
		int id = getActiveNavItemId();
		showFragment((id == ID_NULL) ? R.id.folders_fragment : id);
	}

	@Override
	protected int getFrameContainerId() {
		return R.id.frame_layout;
	}

	@Nullable
	@Override
	public ActivityFragment showFragment(int id, Object input) {
		String from = resolveFragmentName(getActiveFragmentId());
		String to = resolveFragmentName(id);
		Log.i(sessionTag() + "[NAV][" + MODULE_VER + "] Page Switch | from=" + from + " -> to=" + to);

		BodyLayout b = getBody();
		if (b != null && b.isVideoMode()) {
			MediaSessionCallback cb = getMediaSessionCallback();
			MediaEngine eng = (cb != null) ? cb.getEngine() : null;
			boolean canSplit = isMediaLibFragmentId(id)
					&& (eng != null)
					&& eng.isSplitModeSupported()
					&& (cb.getVideoView() == b.getVideoView());
			BodyLayout.Mode targetMode = canSplit ? BodyLayout.Mode.BOTH : BodyLayout.Mode.FRAME;
			Log.i(sessionTag() + "[DECISION] Page Switch from Fullscreen Video | action="
					+ (canSplit ? "SWITCH_BODY_TO_BOTH" : "SWITCH_BODY_TO_FRAME"));
			b.setMode(targetMode);
		}
		if (id != R.id.web_browser_fragment && cockpitFullScreen) {
			setCockpitFullScreen(false);
		}
		if (id != R.id.web_browser_fragment && webCinemaFullScreen) {
			setWebCinemaFullScreen(false);
		}
		if (b != null && !b.isVideoMode() && !b.isBothMode()) {
			if (isVideoMode()) setVideoMode(false, null);
			setBarsHidden(false);
		}
		if (isCarActivity()) {
			CarSmartRenderEngine.get().notifyUserInteraction("tab_switch");
		}
		ActivityFragment frag = super.showFragment(id, input);
		if (id == R.id.web_browser_fragment && cockpitFullScreen) {
			enforceCockpitFullScreenBars();
			post(this::enforceCockpitFullScreenBars);
		} else if (id == R.id.web_browser_fragment && webCinemaFullScreen) {
			enforceWebCinemaFullScreenBars();
			post(this::enforceWebCinemaFullScreenBars);
		}
		if (frag != null) {
			final int targetId = id;
			if (isCarActivity()) {
				CarSmartRenderEngine.get().postDeferredUiWork("theme_apply", () -> CustomThemeManager.applyIfCustom(this));
				postDelayed(() -> CarSmartRenderEngine.get().postDeferredUiWork("tab_diag", () -> logTabRenderSnapshot(targetId)), 280L);
			} else {
				post(() -> CustomThemeManager.applyIfCustom(this));
				postDelayed(() -> logTabRenderSnapshot(targetId), 250L);
			}
		}
		return frag;
	}

	private void logTabRenderSnapshot(int expectedFragId) {
		try {
			if (getActiveFragmentId() != expectedFragId) return;
			View srl = findViewById(R.id.swiperefresh);
			View frame = findViewById(R.id.frame_layout);
			ActivityFragment active = getActiveFragment();
			View fv = (active != null) ? active.getView() : null;
			BodyLayout b = getBody();
			VideoView vv = (b != null) ? b.getVideoView() : null;

			StringBuilder sb = new StringBuilder();
			sb.append(sessionTag()).append("[UI_DIAG] tab=").append(resolveFragmentName(expectedFragId))
					.append(" | fmSaved=").append(getSupportFragmentManager().isStateSaved())
					.append(", videoMode=").append(videoMode)
					.append(", barsHidden=").append(barsHidden)
					.append(", body=").append(b != null ? (b.isVideoMode() ? "VIDEO" : b.isBothMode() ? "BOTH" : "FRAME") : "null")
					.append(", vvVis=").append(vv != null ? vv.getVisibility() : -1);

			if (srl != null) {
				sb.append(" | srl=").append(srl.getWidth()).append("x").append(srl.getHeight())
						.append("(vis=").append(srl.getVisibility())
						.append(",req=").append(srl.isLayoutRequested()).append(")");
			}

			if (frame instanceof ViewGroup fg) {
				sb.append(" | frame=").append(fg.getWidth()).append("x").append(fg.getHeight())
						.append("(vis=").append(fg.getVisibility())
						.append(",a=").append(fg.getAlpha())
						.append(",req=").append(fg.isLayoutRequested())
						.append(",n=").append(fg.getChildCount()).append(") children=[");
				for (int i = 0; i < fg.getChildCount(); i++) {
					View c = fg.getChildAt(i);
					if (i > 0) sb.append("; ");
					sb.append(c.getClass().getSimpleName())
							.append("(vis=").append(c.getVisibility())
							.append(",sz=").append(c.getWidth()).append("x").append(c.getHeight())
							.append(",a=").append(c.getAlpha())
							.append(",z=").append(c.getZ()).append(")");
				}
				sb.append("]");
			}

			if (fv != null) {
				sb.append(" | activeView=").append(fv.getWidth()).append("x").append(fv.getHeight())
						.append("(vis=").append(fv.getVisibility())
						.append(",shown=").append(fv.isShown())
						.append(",a=").append(fv.getAlpha())
						.append(",req=").append(fv.isLayoutRequested())
						.append(",hidden=").append(active.isHidden()).append(")");
				RecyclerView rv = findFirstRecyclerView(fv);
				if (rv != null) {
					int adapterCnt = (rv.getAdapter() != null) ? rv.getAdapter().getItemCount() : -1;
					sb.append(" | rv=").append(rv.getWidth()).append("x").append(rv.getHeight())
							.append("(vis=").append(rv.getVisibility())
							.append(",rows=").append(rv.getChildCount())
							.append(",items=").append(adapterCnt)
							.append(",suppressed=").append(rv.isLayoutSuppressed()).append(")");
				}
			} else {
				sb.append(" | activeView=null");
			}
			Log.i(sb.toString());

			// Self-heal if active fragment view was added to a sized frame_layout but stayed 0x0 or hidden
			if (fv != null && active != null && !active.isHidden()
					&& frame instanceof ViewGroup fg
					&& fg.getWidth() > 0 && fg.getHeight() > 0
					&& (fv.getWidth() == 0 || fv.getHeight() == 0 || fv.getVisibility() != VISIBLE || fv.getAlpha() < 0.99f)) {
				Log.w(sessionTag() + "[UI_DIAG] SELF_HEAL triggered for " + resolveFragmentName(expectedFragId)
						+ " | fv=" + fv.getWidth() + "x" + fv.getHeight()
						+ ", vis=" + fv.getVisibility() + ", a=" + fv.getAlpha());
				fv.animate().cancel();
				fv.setAlpha(1f);
				if (fv.getVisibility() != VISIBLE) fv.setVisibility(VISIBLE);
				int wSpec = View.MeasureSpec.makeMeasureSpec(fg.getWidth(), View.MeasureSpec.EXACTLY);
				int hSpec = View.MeasureSpec.makeMeasureSpec(fg.getHeight(), View.MeasureSpec.EXACTLY);
				fv.measure(wSpec, hSpec);
				fv.layout(0, 0, fg.getWidth(), fg.getHeight());
				fv.invalidate();
				fg.invalidate();
				if (srl != null) {
					srl.forceLayout();
					srl.requestLayout();
				}
			}
		} catch (Exception e) {
			Log.w(e, "[UI_DIAG] snapshot failed");
		}
	}

	@Nullable
	private static RecyclerView findFirstRecyclerView(@Nullable View root) {
		if (root instanceof RecyclerView rv) return rv;
		if (root instanceof ViewGroup vg) {
			for (int i = 0; i < vg.getChildCount(); i++) {
				RecyclerView res = findFirstRecyclerView(vg.getChildAt(i));
				if (res != null) return res;
			}
		}
		return null;
	}

	protected ActivityFragment createFragment(int id) {
		if (id == R.id.folders_fragment) {
			return new FoldersFragment();
		} else if (id == R.id.favorites_fragment) {
			return new FavoritesFragment();
		} else if (id == R.id.playlists_fragment) {
			return new PlaylistsFragment();
		} else if (id == R.id.settings_fragment) {
			return new SettingsFragment();
		} else if (id == R.id.audio_effects_fragment) {
			return new AudioEffectsFragment();
		} else if (id == R.id.subtitles_fragment) {
			return new SubtitlesFragment();
		}
		ActivityFragment f = PermataApplication.get().getAddonManager().createFragment(id);
		return (f != null) ? f : super.createFragment(id);
	}

	@Nullable
	public MediaLibFragment getActiveMediaLibFragment() {
		ActivityFragment f = getActiveFragment();
		return (f instanceof MediaLibFragment) ? (MediaLibFragment) f : null;
	}

	@Nullable
	public MainActivityFragment getActiveMainActivityFragment() {
		ActivityFragment f = getActiveFragment();
		return (f instanceof MainActivityFragment) ? (MainActivityFragment) f : null;
	}

	@Nullable
	public MediaLibFragment getMediaLibFragment(int id) {
		for (Fragment f : getSupportFragmentManager().getFragments()) {
			if (!(f instanceof MediaLibFragment m)) continue;
			if (m.getFragmentId() == id) return m;
		}

		return null;
	}

	private static boolean hasPendingCarMediaRouteReflective() {
		if (!AUTO) return false;
		try {
			Class<?> cls = Class.forName("my.app.permata.auto.MainCarActivity");
			Object r = cls.getMethod("hasPendingRouteToActiveMedia").invoke(null);
			return Boolean.TRUE.equals(r);
		} catch (Throwable ignored) {
			return false;
		}
	}

	@Nullable
	private static String consumePendingCarMediaRouteReflective() {
		if (!AUTO) return null;
		try {
			Class<?> cls = Class.forName("my.app.permata.auto.MainCarActivity");
			Object r = cls.getMethod("consumePendingRouteToActiveMedia").invoke(null);
			return (r instanceof String s) ? s : null;
		} catch (Throwable ignored) {
			return null;
		}
	}

	private static boolean hasLiveBrowserWebPageReflective() {
		try {
			Class<?> cls = Class.forName("my.app.permata.addon.web.WebBrowserFragment");
			Object r = cls.getMethod("hasLiveBrowserWebPage").invoke(null);
			return Boolean.TRUE.equals(r);
		} catch (Throwable ignored) {
			return false;
		}
	}

	private static boolean revealActiveBrowserLayerForMediaTapReflective() {
		try {
			Class<?> cls = Class.forName("my.app.permata.addon.web.WebBrowserFragment");
			Object r = cls.getMethod("revealActiveBrowserLayerForMediaTap").invoke(null);
			return Boolean.TRUE.equals(r);
		} catch (Throwable ignored) {
			return false;
		}
	}

	private static void openRestoredWebExactReflective(@Nullable String exactUrl,
													   @Nullable String feedUrl,
													   @Nullable String platform,
													   long seekMs,
													   long durationMs,
													   boolean standaloneReturnToFeed) {
		try {
			Class<?> cls = Class.forName("my.app.permata.addon.web.WebBrowserFragment");
			cls.getMethod("openOrResumeExactWebVideo",
					String.class, String.class, String.class, long.class, long.class, boolean.class)
					.invoke(null, exactUrl, feedUrl, platform, seekMs, durationMs, standaloneReturnToFeed);
		} catch (Throwable t) {
			try {
				Class<?> cls = Class.forName("my.app.permata.addon.web.WebBrowserFragment");
				cls.getMethod("openOrResumeExternalUrl", String.class)
						.invoke(null, (exactUrl != null && !exactUrl.isEmpty()) ? exactUrl : feedUrl);
			} catch (Throwable ignored) {}
		}
	}

	@NonNull
	private static String resolveFallbackWebUrl(@NonNull LastPlayedCardInfo saved) {
		if (saved.targetUrl.startsWith("http://") || saved.targetUrl.startsWith("https://")) {
			return saved.targetUrl;
		}
		String p = saved.platform.toLowerCase(Locale.US);
		if (p.contains("tiktok")) return "https://www.tiktok.com/foryou";
		if (p.contains("douyin")) return "https://www.douyin.com/?recommend=1";
		if (p.contains("instagram")) return "https://www.instagram.com/reels/";
		if (p.contains("facebook")) return "https://www.facebook.com/watch/";
		if (p.contains("bilibili")) return "https://m.bilibili.com/";
		return "";
	}

	/**
	 * Deep-routes Permata Auto directly into whichever media source is actively playing on
	 * Android Auto's Coolwalk Media Left Panel:
	 *  - Live WebBrowser video (TikTok / Douyin / IG / FB / Web) -> WebBrowserFragment (exiting Cockpit)
	 *  - YouTube -> YoutubeFragment
	 *  - IPTV / Local Video -> BodyLayout.Mode.VIDEO fullscreen player
	 *  - Audio / Radio -> reveal playing item with ControlPanel visible
	 */
	public boolean routeToActiveMediaPlayback(@NonNull String reason) {
		try {
			MediaSessionCallback cb = getMediaSessionCallback();
			MediaEngine eng = (cb != null) ? cb.getEngine() : null;
			PlayableItem currentItem = (cb != null) ? cb.getCurrentItem() : null;
			boolean nativePlaying = (cb != null && cb.isPlaying() && eng != null);
			int crown = PermataApplication.getMediaCrown();
			boolean hasLiveWeb = hasLiveBrowserWebPageReflective();

			// 1. WebBrowser media active (TikTok / Douyin / IG / FB / Bilibili / Web)
			if (!nativePlaying && (crown == PermataApplication.CROWN_WEB) && hasLiveWeb
					&& AddonManager.get().hasAddon(R.id.web_browser_fragment)) {
				Log.i(sessionTag() + "[NAV][" + MODULE_VER + "] Media Panel Deep-Route -> WEB_BROWSER | reason=" + reason);
				if (getActiveFragmentId() != R.id.web_browser_fragment) {
					showFragment(R.id.web_browser_fragment);
				}
				if (!revealActiveBrowserLayerForMediaTapReflective()) {
					post(MainActivityDelegate::revealActiveBrowserLayerForMediaTapReflective);
				}
				return true;
			}

			// 2. Native / YouTube engine active (playing or attached with non-WEB crown)
			if (eng != null && (nativePlaying || crown != PermataApplication.CROWN_WEB)) {
				String engName = eng.getClass().getSimpleName().toLowerCase(Locale.US);
				boolean isYoutube = engName.contains("youtube")
						|| (currentItem != null && currentItem.getRoot() instanceof ExtRoot
						&& "youtube".equals(currentItem.getRoot().getId()));
				if (isYoutube && AddonManager.get().hasAddon(R.id.youtube_fragment)) {
					Log.i(sessionTag() + "[NAV][" + MODULE_VER + "] Media Panel Deep-Route -> YOUTUBE | reason=" + reason);
					if (cockpitFullScreen) setCockpitFullScreen(false);
					if (webCinemaFullScreen) setWebCinemaFullScreen(false);
					if (getActiveFragmentId() != R.id.youtube_fragment) {
						showFragment(R.id.youtube_fragment);
					}
					return true;
				}
				if (currentItem != null && currentItem.isVideo()) {
					Log.i(sessionTag() + "[NAV][" + MODULE_VER + "] Media Panel Deep-Route -> IPTV_VIDEO | item="
							+ currentItem.getName() + ", reason=" + reason);
					if (cockpitFullScreen) setCockpitFullScreen(false);
					if (webCinemaFullScreen) setWebCinemaFullScreen(false);
					if (!isMediaLibFragmentId(getActiveFragmentId())) {
						goToItem(currentItem);
					}
					BodyLayout b = getBody();
					if (b != null) {
						b.setMode(BodyLayout.Mode.VIDEO);
						setVideoMode(true, b.getVideoView());
						final PlayableItem targetVideo = currentItem;
						post(() -> {
							BodyLayout bodyNow = getBody();
							if (bodyNow != null && getCurrentPlayable() == targetVideo && !bodyNow.isVideoMode()) {
								bodyNow.setMode(BodyLayout.Mode.VIDEO);
								setVideoMode(true, bodyNow.getVideoView());
							}
						});
					}
					return true;
				}
				if (currentItem != null) {
					Log.i(sessionTag() + "[NAV][" + MODULE_VER + "] Media Panel Deep-Route -> AUDIO_ITEM | item="
							+ currentItem.getName() + ", reason=" + reason);
					if (cockpitFullScreen) setCockpitFullScreen(false);
					if (webCinemaFullScreen) setWebCinemaFullScreen(false);
					return goToItem(currentItem);
				}
			}

			// 3. Fallback: live WebBrowser page (even if paused) or last played native item
			if (hasLiveWeb && AddonManager.get().hasAddon(R.id.web_browser_fragment)) {
				Log.i(sessionTag() + "[NAV][" + MODULE_VER + "] Media Panel Deep-Route -> WEB_BROWSER(fallback) | reason=" + reason);
				if (getActiveFragmentId() != R.id.web_browser_fragment) {
					showFragment(R.id.web_browser_fragment);
				}
				if (!revealActiveBrowserLayerForMediaTapReflective()) {
					post(MainActivityDelegate::revealActiveBrowserLayerForMediaTapReflective);
				}
				return true;
			}
			if ("MEDIA_ROUTER_LAUNCH".equals(reason)) {
				Log.i(sessionTag() + "[NAV][" + MODULE_VER + "] Idle Media Router Launch -> Yielding to Default Cockpit/Start | reason=" + reason);
				return false;
			}

			// 3a. Cold-start direct tap on restored Coolwalk standby card (WEB / YOUTUBE / IPTV / AUDIO)
			Context appCtx = getAppActivity().getContext();
			LastPlayedCardInfo saved = PermataMediaService.getLastPlayedCardInfo(appCtx);
			if (saved != null) {
				if ("WEB".equals(saved.sourceType) && AddonManager.get().hasAddon(R.id.web_browser_fragment)) {
					String feedUrl = (saved.feedUrl.startsWith("http://") || saved.feedUrl.startsWith("https://"))
							? saved.feedUrl : resolveFallbackWebUrl(saved);
					String exactUrl = (saved.exactUrl.startsWith("http://") || saved.exactUrl.startsWith("https://"))
							? saved.exactUrl : feedUrl;
					boolean standaloneReturn = !exactUrl.isEmpty() && !feedUrl.isEmpty() && !exactUrl.equals(feedUrl);
					long seekMs = (saved.positionMs >= 3000L
							&& (saved.durationMs <= 0L || (saved.durationMs >= 12000L && saved.positionMs < saved.durationMs - 2000L)))
							? saved.positionMs : 0L;
					Log.i(sessionTag() + "[NAV][" + MODULE_VER + "] Restored Standby Tap -> WEB_BROWSER_EXACT | exact="
							+ exactUrl + ", feed=" + feedUrl + ", seekMs=" + seekMs
							+ ", standalone=" + standaloneReturn + ", reason=" + reason);
					PermataMediaService.prepareStandbyRouteForNonNative(appCtx, "WEB");
					if (cockpitFullScreen) setCockpitFullScreen(false);
					if (webCinemaFullScreen) setWebCinemaFullScreen(false);
					openRestoredWebExactReflective(exactUrl, feedUrl, saved.platform,
							seekMs, saved.durationMs, standaloneReturn);
					if (getActiveFragmentId() != R.id.web_browser_fragment) {
						showFragment(R.id.web_browser_fragment);
					}
					return true;
				}
				if ("YOUTUBE".equals(saved.sourceType) && AddonManager.get().hasAddon(R.id.youtube_fragment)) {
					Log.i(sessionTag() + "[NAV][" + MODULE_VER + "] Restored Standby Tap -> YOUTUBE | url="
							+ saved.targetUrl + ", reason=" + reason);
					PermataMediaService.prepareStandbyRouteForNonNative(appCtx, "YOUTUBE");
					if (cockpitFullScreen) setCockpitFullScreen(false);
					if (webCinemaFullScreen) setWebCinemaFullScreen(false);
					ActivityFragment ytFrag = showFragment(R.id.youtube_fragment);
					if (saved.targetUrl.startsWith("http") && ytFrag != null) {
						final String ytUrl = saved.targetUrl;
						final String ytVid = saved.mediaId.startsWith("yt:") ? saved.mediaId.substring(3) : "";
						post(() -> {
							try {
								Object loaded = ytFrag.getClass().getMethod("getUrl").invoke(ytFrag);
								String loadedStr = (loaded != null) ? loaded.toString() : "";
								boolean sameVid = !ytVid.isEmpty() && loadedStr.contains(ytVid);
								if (!sameVid && !ytUrl.equals(loadedStr)) {
									ytFrag.getClass().getMethod("loadUrl", String.class).invoke(ytFrag, ytUrl);
								}
							} catch (Throwable ignored) {}
						});
					}
					return true;
				}
				if (("IPTV".equals(saved.sourceType) || "AUDIO".equals(saved.sourceType)) && hasCurrent()) {
					final boolean expectVideo = "IPTV".equals(saved.sourceType);
					Log.i(sessionTag() + "[NAV][" + MODULE_VER + "] Restored Standby Tap -> "
							+ saved.sourceType + " | item=" + saved.title + ", reason=" + reason);
					if (cockpitFullScreen) setCockpitFullScreen(false);
					if (webCinemaFullScreen) setWebCinemaFullScreen(false);
					coldStandbyRouteInFlight = true;
					PlayableItem immediate = getMediaServiceBinder().getCurrentItem();
					FutureSupplier<PlayableItem> itemFuture = (immediate != null && !immediate.isExternal())
							? completed(immediate)
							: getLib().getLastPlayedItem().main();
					itemFuture.onCompletion((pi, err) -> {
						coldStandbyRouteInFlight = false;
						if (pi == null) {
							if (getActiveFragment() == null) defaultIntent();
							return;
						}
						PermataMediaService.clearStartupStandbyFlag();
						goToItem(pi);
						getMediaServiceBinder().playItem(pi);
						if (expectVideo || pi.isVideo()) {
							BodyLayout b = getBody();
							if (b != null) {
								b.setMode(BodyLayout.Mode.VIDEO);
								setVideoMode(true, b.getVideoView());
								final PlayableItem targetVideo = pi;
								post(() -> {
									BodyLayout bodyNow = getBody();
									if (bodyNow != null && getCurrentPlayable() == targetVideo && !bodyNow.isVideoMode()) {
										bodyNow.setMode(BodyLayout.Mode.VIDEO);
										setVideoMode(true, bodyNow.getVideoView());
									}
								});
							}
						}
					});
					return true;
				}
			}

			if (hasCurrent()) {
				Log.i(sessionTag() + "[NAV][" + MODULE_VER + "] Media Panel Deep-Route -> GO_TO_CURRENT | reason=" + reason);
				if (cockpitFullScreen) setCockpitFullScreen(false);
				if (webCinemaFullScreen) setWebCinemaFullScreen(false);
				goToCurrent();
				return true;
			}
		} catch (Throwable t) {
			Log.w(t, sessionTag() + "[NAV][" + MODULE_VER + "] routeToActiveMediaPlayback failed | reason=" + reason);
		}
		return false;
	}

	public boolean hasCurrent() {
		PlayableItem pi = getMediaServiceBinder().getCurrentItem();
		return (pi != null) || (getLib().getPrefs().getLastPlayedItemPref() != null);
	}

	public FutureSupplier<Boolean> goToCurrent() {
		PlayableItem pi = getMediaServiceBinder().getCurrentItem();
		return ((pi == null) || (pi.isExternal())) ?
				getLib().getLastPlayedItem().main().map(this::goToItem) : completed(goToItem(pi));
	}

	public FutureSupplier<Item> goToItem(String id) {
		return getLib().getItem(id).main(getHandler()).map(i -> goToItem(i) ? i : null);
	}

	public boolean goToItem(Item i) {
		if (i == null) return false;
		BrowsableItem root = i.getRoot();

		if (root instanceof MediaLib.Folders) {
			showFragment(R.id.folders_fragment);
		} else if (root instanceof MediaLib.Favorites) {
			showFragment(R.id.favorites_fragment);
		} else if (root instanceof MediaLib.Playlists) {
			showFragment(R.id.playlists_fragment);
		} else if (root instanceof ExtRoot) {
			if ("youtube".equals(root.getId())) {
				showFragment(R.id.youtube_fragment);
				return true;
			}
		} else {
			MediaLibAddon a = AddonManager.get().getMediaLibAddon(root);
			if (a != null) {
				showFragment(a.getFragmentId());
			} else {
				Log.d("Unsupported item: ", i);
				return false;
			}
		}

		PermataApplication.get().getHandler().post(() -> {
			ActivityFragment f = getActiveFragment();
			if (!(f instanceof MediaLibFragment)) return;
			if (i instanceof PlayableItem) ((MediaLibFragment) f).revealItem(i);
			else if (i instanceof BrowsableItem) ((MediaLibFragment) f).openItem((BrowsableItem) i);
		});

		return true;
	}

	@Override
	protected boolean exitOnBackPressed() {
		return !isCarActivityNotMirror();
	}

	@Override
	public OverlayMenu createMenu(View anchor) {
		return findViewById(R.id.context_menu);
	}

	public OverlayMenu getContextMenu() {
		return findViewById(R.id.context_menu);
	}

	public OverlayMenu getToolBarMenu() {
		return findViewById(R.id.tool_menu);
	}

	public void startVoiceAssistant() {
		ActivityFragment f = getActiveFragment();
		if (!(f instanceof MainActivityFragment) || !((MainActivityFragment) f).startVoiceAssistant())
			voiceSearch(getCurrentFocus());
	}

	private void voiceSearch(View focus) {
		startSpeechRecognizer().onSuccess(q -> {
			if (focus instanceof EditText) {
				((EditText) focus).setText(q.get(0));
				focus.requestFocus();
			} else if (getAppActivity().isInputActive()) {
				getAppActivity().setTextInput(q.get(0));
			} else {
				VoiceCommandHandler h = voiceCommandHandler;
				if (h == null) h = voiceCommandHandler = new VoiceCommandHandler(this);
				h.handle(q);
			}
		});
	}

	public FutureSupplier<List<String>> startSpeechRecognizer() {
		return startSpeechRecognizer(null, false);
	}

	public FutureSupplier<List<String>> startSpeechRecognizer(String locale, boolean textInput) {
		FutureSupplier<int[]> check =
				isCarActivityNotMirror() ? completed(new int[]{PERMISSION_GRANTED}) :
						getAppActivity().checkPermissions(Manifest.permission.RECORD_AUDIO);
		return check.then(r -> {
			if (r[0] == PERMISSION_GRANTED) return completedVoid();
			else return failed(new IllegalStateException("Audio recording permission is not granted"));
		}).onFailure(err -> {
			Log.e(err, "Failed to request RECORD_AUDIO permission");
			showAlert(getContext(), R.string.err_no_audio_record_perm);
		}).then(v -> {
			if (speechListener != null) speechListener.destroy();
			Promise<List<String>> p = new Promise<>();
			String lang = (locale == null) ? getPrefs().getVoiceControlLang(this) : locale;
			Intent i = new Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH);
			i.putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true);
			i.putExtra(RecognizerIntent.EXTRA_LANGUAGE, lang);
			i.putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM);
			speechListener = new SpeechListener(p, textInput);
			speechListener.start(i);
			return p;
		});
	}

	@NonNull
	@Override
	public FutureSupplier<PlayableItem> getPrevPlayable(Item i) {
		MediaLibFragment f = getActiveMediaLibFragment();
		if (f == null) return MediaSessionCallbackAssistant.super.getPrevPlayable(i);
		BrowsableItem p = f.getAdapter().getParent();
		return (p instanceof SearchFolder) ? ((SearchFolder) p).getPrevPlayable(i) :
				MediaSessionCallbackAssistant.super.getPrevPlayable(i);
	}

	@NonNull
	@Override
	public FutureSupplier<PlayableItem> getNextPlayable(Item i) {
		MediaLibFragment f = getActiveMediaLibFragment();
		if (f == null) return MediaSessionCallbackAssistant.super.getNextPlayable(i);
		BrowsableItem p = f.getAdapter().getParent();
		return (p instanceof SearchFolder) ? ((SearchFolder) p).getNextPlayable(i) :
				MediaSessionCallbackAssistant.super.getNextPlayable(i);
	}

	@Override
	public EditText createEditText(Context ctx) {
		EditText t = getAppActivity().createEditText(ctx);
		if (isCarActivity() && getPrefs().getVoiceControlEnabledPref()) {
			t.setOnLongClickListener(v -> {
				startSpeechRecognizer().onSuccess(q -> t.setText(q.get(0)));
				return true;
			});
		}
		return t;
	}

	@Override
	public DialogBuilder createDialogBuilder(Context ctx) {
		return DialogBuilder.create(getContextMenu());
	}

	public void addPlaylistMenu(OverlayMenu.Builder builder,
															FutureSupplier<List<PlayableItem>> selection) {
		addPlaylistMenu(builder, () -> selection, () -> "");
	}

	public void addPlaylistMenu(OverlayMenu.Builder builder,
															Supplier<FutureSupplier<List<PlayableItem>>> selection,
															Supplier<? extends CharSequence> initName) {
		builder.addItem(R.id.playlist_add, R.drawable.playlist_add, R.string.playlist_add)
				.setSubmenu(b -> createPlaylistMenu(b, selection, initName));
	}

	private void createPlaylistMenu(OverlayMenu.Builder b,
																	Supplier<FutureSupplier<List<PlayableItem>>> selection,
																	Supplier<? extends CharSequence> initName) {
		getLib().getPlaylists().getUnsortedChildren().main().onSuccess(playlists -> {
			b.addItem(R.id.playlist_create, R.drawable.playlist_add, R.string.playlist_create)
					.setHandler(i -> createPlaylist(selection.get(), initName));

			for (int i = 0; i < playlists.size(); i++) {
				Playlist pl = (Playlist) playlists.get(i);
				String name = pl.getName();
				b.addItem(UiUtils.getArrayItemId(i), R.drawable.playlist, name)
						.setHandler(item -> addToPlaylist(name, selection.get()));
			}
		});
	}

	private boolean createPlaylist(FutureSupplier<List<PlayableItem>> selection,
																 Supplier<? extends CharSequence> initName) {
		UiUtils.queryText(getContext(), R.string.playlist_name, R.drawable.playlist, initName.get())
				.onSuccess(name -> {
					discardSelection();
					if (name == null) return;

					getLib().getPlaylists().addItem(name)
							.onFailure(err -> showAlert(getContext(), err.getMessage())).then(
									pl -> selection.main().then(items -> pl.addItems(items)
											.onFailure(err -> showAlert(getContext(), err.getMessage())).thenRun(() -> {
												MediaLibFragment f = getMediaLibFragment(R.id.playlists_fragment);
												if (f != null) f.getAdapter().reload();
											})));
				});
		return true;
	}

	private boolean addToPlaylist(String name, FutureSupplier<List<PlayableItem>> selection) {
		discardSelection();
		getLib().getPlaylists().getUnsortedChildren().main().onSuccess(playlists -> {
			for (Item i : getLib().getPlaylists().getUnsortedChildren().getOrThrow()) {
				Playlist pl = (Playlist) i;

				if (name.equals(pl.getName())) {
					selection.main().onSuccess(items -> {
						pl.addItems(items);
						MediaLibFragment f = getMediaLibFragment(R.id.playlists_fragment);
						if (f != null) f.getAdapter().reload();
					});
					break;
				}
			}
		});
		return true;
	}

	public void removeFromPlaylist(Playlist pl, List<PlayableItem> selection) {
		discardSelection();
		pl.removeItems(selection).onFailure(err -> showAlert(getContext(), err.getMessage()))
				.thenRun(() -> {
					MediaLibFragment f = getMediaLibFragment(R.id.playlists_fragment);
					if (f != null) f.getAdapter().reload();
				});
	}

	private void discardSelection() {
		ActivityFragment f = getActiveFragment();
		if (f instanceof MainActivityFragment) ((MainActivityFragment) f).discardSelection();
	}

	@Override
	protected int getExitMsg() {
		return R.string.press_back_again;
	}

	private void init() {
		PermataActivity a = getAppActivity();
		a.setContentView(getLayout());
		toolBar = a.findViewById(R.id.tool_bar);
		progressBar = a.findViewById(R.id.content_loading_progress);
		navBar = a.findViewById(R.id.nav_bar);
		body = a.findViewById(R.id.body_layout);
		controlPanel = a.findViewById(R.id.control_panel);
		floatingButton = a.findViewById(R.id.floating_button);
		floatingButton.setScale(getPrefs().getTextIconSizePref(this));
		controlPanel.bind(getMediaServiceBinder());
		CustomThemeManager.applyIfCustom(this);
		if (pendingCockpitAutoStart) {
			applyCockpitFullScreenImmediate(true, false);
		}

		if (VERSION.SDK_INT >= VERSION_CODES.VANILLA_ICE_CREAM && !a.isCarActivity()) {
			View root = a.findViewById(R.id.main_activity);
			if (root != null) {
				ViewCompat.setOnApplyWindowInsetsListener(root, (v, insets) -> {
					var bars = insets.getInsets(
							WindowInsetsCompat.Type.systemBars()
					);
					if (cockpitFullScreen || webCinemaFullScreen) {
						v.setPadding(0, 0, 0, 0);
					} else {
						v.setPadding(bars.left, bars.top, bars.right, bars.bottom);
					}
					return WindowInsetsCompat.CONSUMED;
				});
			}
		}
	}

	@LayoutRes
	private int getLayout() {
		MainActivityPrefs prefs = getPrefs();
		return switch (prefs.getNavBarPosPref(this)) {
			case NavBarView.POSITION_LEFT -> R.layout.main_activity_left;
			case NavBarView.POSITION_RIGHT -> R.layout.main_activity_right;
			default -> R.layout.main_activity;
		};
	}

	private static String[] getRequiredPermissions() {
		List<String> perms = new ArrayList<>();
		perms.add(permission.READ_EXTERNAL_STORAGE);
		if (VERSION.SDK_INT >= VERSION_CODES.P) {
			perms.add(permission.FOREGROUND_SERVICE);
		}
		if (VERSION.SDK_INT >= VERSION_CODES.Q) {
			perms.add(permission.ACCESS_MEDIA_LOCATION);
			perms.add(permission.USE_FULL_SCREEN_INTENT);
		}
		if (VERSION.SDK_INT >= VERSION_CODES.TIRAMISU) {
			perms.add(permission.USE_FULL_SCREEN_INTENT);
			perms.add(permission.POST_NOTIFICATIONS);
		}
		if (VERSION.SDK_INT >= VERSION_CODES.UPSIDE_DOWN_CAKE) {
			perms.add(permission.FOREGROUND_SERVICE_MEDIA_PLAYBACK);
		}
		return perms.toArray(new String[0]);
	}

	@Override
	public void onPreferenceChanged(PreferenceStore store, List<PreferenceStore.Pref<?>> prefs) {
		if (MainActivityPrefs.hasThemePref(this, prefs)) {
			boolean auto = isCarActivity();
			if (prefs.contains(THEME_MAIN) && getPrefs().getIntPref(THEME_MAIN) == THEME_RANDOM) {
				CustomThemeManager.rerollRandomTheme(false);
			}
			if (AUTO && prefs.contains(THEME_AA) && getPrefs().getIntPref(THEME_AA) == THEME_RANDOM) {
				CustomThemeManager.rerollRandomTheme(true);
			}

			boolean currentDeviceThemeChanged = auto
					? (AUTO && prefs.contains(THEME_AA))
					: prefs.contains(THEME_MAIN);
			boolean currentDevicePaletteChanged = auto
					? (CUSTOM_THEME_ACTIVE_AA != null && prefs.contains(CUSTOM_THEME_ACTIVE_AA))
					: prefs.contains(CUSTOM_THEME_ACTIVE);
			boolean isCustomNow = getPrefs().getThemePref(auto) == MainActivityPrefs.THEME_CUSTOM;

			if (isCustomNow && (currentDevicePaletteChanged || currentDeviceThemeChanged)) {
				CustomThemeManager.applyIfCustom(this);
			} else if (currentDeviceThemeChanged) {
				recreate();
			}
		} else if (MainActivityPrefs.hasNavBarPosPref(this, prefs)) {
			recreate();
		} else if (MainActivityPrefs.hasTextIconSizePref(this, prefs)) {
			if (floatingButton != null) floatingButton.setScale(getPrefs().getTextIconSizePref(this));
		} else if (MainActivityPrefs.hasNavBarSizePref(this, prefs)) {
			if (navBar != null) navBar.setSize(getPrefs().getNavBarSizePref(this));
		} else if (MainActivityPrefs.hasToolBarSizePref(this, prefs)) {
			if (toolBar != null) toolBar.setSize(getPrefs().getToolBarSizePref(this));
		} else if (MainActivityPrefs.hasFullscreenPref(this, prefs)) {
			setSystemUiVisibility();
		} else if (prefs.contains(CHANGE_BRIGHTNESS)) {
			if (getPrefs().getChangeBrightnessPref()) {
				if (!Settings.System.canWrite(getContext())) {
					Intent i = new Intent(Settings.ACTION_MANAGE_WRITE_SETTINGS);
					i.setData(Uri.parse("package:" + getContext().getPackageName()));
					startActivity(i);
				}
			}
		} else if (prefs.contains(BRIGHTNESS)) {
			if (isVideoMode()) setBrightness(getPrefs().getBrightnessPref());
		} else if (prefs.contains(VOICE_CONTROl_ENABLED)) {
			if (!getPrefs().getVoiceControlEnabledPref()) {
				getPrefs().applyBooleanPref(VOICE_CONTROl_FB, false);
				return;
			}
			getAppActivity().checkPermissions(permission.RECORD_AUDIO).onCompletion((r, err) -> {
				if ((err == null) && (r[0] == PERMISSION_GRANTED)) return;
				if (err != null) Log.e(err, "Failed to request RECORD_AUDIO permission");
				showAlert(getContext(), R.string.err_no_audio_record_perm);
				getPrefs().applyBooleanPref(VOICE_CONTROl_FB, false);
			});
		} else if (prefs.contains(VOICE_CONTROL_SUBST)) {
			if (voiceCommandHandler != null) voiceCommandHandler.updateWordSubst();
		} else if (prefs.contains(CLOCK_POS)) {
			getBody().getVideoView().setClockPos(getPrefs().getClockPosPref());
		} else if (prefs.contains(LOCALE)) {
			PermataApplication.get().updateAppLocale(getPrefs().getLocalePref());
			if (isCarActivityNotMirror()) recreate();
		}
	}

	@Override
	public boolean onKeyDown(int code, KeyEvent event, IntObjectFunction<KeyEvent, Boolean> next) {
		return handleKeyEvent(this, event, next);
	}

	@Override
	public boolean onKeyUp(int code, KeyEvent event, IntObjectFunction<KeyEvent, Boolean> next) {
		return handleKeyEvent(this, event, next);
	}

	@Override
	public boolean onKeyLongPress(int code, KeyEvent event,
																IntObjectFunction<KeyEvent, Boolean> next) {
		return handleKeyEvent(this, event, next);
	}

	public HandlerExecutor getHandler() {
		return handler;
	}

	public Cancellable post(Runnable task) {
		return getHandler().submit(task);
	}

	public Cancellable postDelayed(Runnable task, long delay) {
		return getHandler().schedule(task, delay);
	}

	public Cancellable interruptPlayback() {
		MediaSessionCallback cb = getMediaSessionCallback();
		if (!cb.isPlaying()) return Cancellable.CANCELED;
		PlaybackStateCompat playbackState = cb.getPlaybackState();
		cb.onPause();
		return () -> {
			PlaybackStateCompat state = cb.getPlaybackState();
			if ((state.getState() == PlaybackStateCompat.STATE_PAUSED) &&
					((state == playbackState) || (state.getPosition() != playbackState.getPosition()))) {
				cb.onPlay();
			}
			return true;
		};
	}

	@Override
	protected FutureSupplier<Void> sendCrashReport(Throwable err) {
		return completedVoid();
	}

	static final class Prefs implements MainActivityPrefs {
		static final Prefs instance = new Prefs();
		private final List<ListenerRef<PreferenceStore.Listener>> listeners = new LinkedList<>();
		private final SharedPreferences prefs = PermataApplication.get().getDefaultSharedPreferences();

		private Prefs() {
			App.get().getHandler().post(this::migratePrefs);
		}

		private void migratePrefs() {
			// Rename old prefs
			var oldTheme = Pref.i("THEME", THEME_DARK);
			var oldScale = Pref.f("MEDIA_ITEM_SCALE", 1f);
			var fbLongPress = Pref.i("FB_LONG_PRESS", 0);
			var fbLongPressAA = Pref.i("FB_LONG_PRESS_AA", 0);
			var showClock = Pref.b("SHOW_CLOCK", false);
			var voiceCtrlM = Pref.b("VOICE_CONTROl_M", false);
			var theme = getIntPref(oldTheme);
			var scale = getFloatPref(oldScale);

			if ((theme != THEME_DARK) || (scale != 1f)) {
				try (PreferenceStore.Edit e = editPreferenceStore()) {
					if (theme != THEME_DARK) {
						e.setIntPref(THEME_MAIN, theme);
						if (AUTO) e.setIntPref(THEME_AA, theme);
						e.removePref(oldTheme);
					}
					if (scale != 1f) {
						e.setFloatPref(TEXT_ICON_SIZE, scale);
						if (AUTO) e.setFloatPref(TEXT_ICON_SIZE_AA, scale);
						e.removePref(oldScale);
					}
				}
			}

			if ((getIntPref(fbLongPress) == 1) || (getIntPref(fbLongPressAA) == 1)) {
				try (PreferenceStore.Edit e = editPreferenceStore()) {
					e.setBooleanPref(VOICE_CONTROl_ENABLED, true);
					e.setBooleanPref(VOICE_CONTROl_FB, true);
				}
			}

			if (getBooleanPref(showClock)) {
				try (PreferenceStore.Edit e = editPreferenceStore()) {
					e.removePref(showClock);
					e.setIntPref(CLOCK_POS, CLOCK_POS_RIGHT);
				}
			}

			if (getBooleanPref(voiceCtrlM)) {
				removePref(voiceCtrlM);
				var kp = Key.getPrefs();
				var o = Action.ACTIVATE_VOICE_CTRL.ordinal();
				kp.applyIntPref(Key.M.getLongActionPref(), o);
				kp.applyIntPref(Key.MENU.getLongActionPref(), o);
			}
		}

		@NonNull
		@Override
		public SharedPreferences getSharedPreferences() {
			return prefs;
		}

		@Override
		public Collection<ListenerRef<Listener>> getBroadcastEventListeners() {
			return listeners;
		}
	}

	private final class SpeechListener implements RecognitionListener {
		private final Promise<List<String>> promise;
		private final boolean textInput;
		private final SpeechRecognizer recognizer;
		private final MaterialTextView text;
		private AppCompatImageView micIcon;
		private PlaybackStateCompat playbackState;

		private SpeechListener(Promise<List<String>> promise, boolean textInput) {
			this.promise = promise;
			this.textInput = textInput;
			recognizer = SpeechRecognizer.createSpeechRecognizer(getContext());
			recognizer.setRecognitionListener(this);
			text = new MaterialTextView(getContext());
		}

		void start(Intent i) {
			var cb = getMediaSessionCallback();
			if (cb.isPlaying()) {
				var eng = cb.getEngine();
				if ((eng != null) && eng.canPause()) {
					cb.onPause();
					playbackState = cb.getPlaybackState();
				} else {
					playbackState = null;
				}
			} else {
				playbackState = null;
			}
			recognizer.startListening(i);
		}

		void destroy() {
			MediaSessionCallback cb = getMediaSessionCallback();
			PlaybackStateCompat state = cb.getPlaybackState();
			if ((playbackState != null) && (state.getState() == PlaybackStateCompat.STATE_PAUSED)) {
				if ((state == playbackState) || (state.getPosition() != playbackState.getPosition())) {
					cb.onPlay();
				}
			}
			playbackState = null;
			recognizer.destroy();
			promise.cancel();
			if (speechListener == this) speechListener = null;
		}

		@Override
		public void onReadyForSpeech(Bundle params) {
			getContextMenu().show(b -> {
				Context ctx = getContext();
				DisplayMetrics dm = getResources().getDisplayMetrics();
				int size = Math.min(dm.heightPixels, dm.widthPixels) / 3;
				LinearLayoutCompat layout = new LinearLayoutCompat(ctx);
				layout.setOrientation(LinearLayoutCompat.VERTICAL);
				AppCompatImageView img = new AppCompatImageView(ctx);
				micIcon = img;
				TypedArray ta = ctx.getTheme()
						.obtainStyledAttributes(new int[]{com.google.android.material.R.attr.colorOnSecondary});
				int imgColor = ta.getColor(0, 0);
				ta.recycle();
				img.setMinimumWidth(size);
				img.setMinimumHeight(size);
				img.setImageResource(R.drawable.record_voice);
				img.setImageTintList(ColorStateList.valueOf(imgColor));
				text.setMaxLines(5);
				text.setGravity(Gravity.CENTER);
				text.setEllipsize(TextUtils.TruncateAt.MARQUEE);
				ta = ctx.getTheme().obtainStyledAttributes(new int[]{android.R.attr.textColorSecondary});
				text.setTextColor(ColorStateList.valueOf(ta.getColor(0, 0)));
				ta.recycle();
				text.setLayoutParams(new LinearLayoutCompat.LayoutParams(MATCH_PARENT, WRAP_CONTENT));
				layout.setLayoutParams(new ConstraintLayout.LayoutParams(size, WRAP_CONTENT));
				b.setView(layout);
				b.setCloseHandlerHandler(m -> destroy());
				layout.addView(img);
				layout.addView(text);

				if (textInput) {
					int kbSize = size / 5;
					int margin = toIntPx(getContext(), 1);
					LinearLayoutCompat.LayoutParams lp = new LinearLayoutCompat.LayoutParams(kbSize, kbSize);
					AppCompatImageView kb = new AppCompatImageView(ctx);
					lp.gravity = Gravity.CENTER;
					lp.setMargins(0, margin, 0, margin);
					kb.setLayoutParams(lp);
					kb.setImageResource(R.drawable.keyboard);
					kb.setImageTintList(ColorStateList.valueOf(imgColor));
					layout.setOnClickListener(v -> {
						promise.completeExceptionally(new OperationCanceledException());
						hideActiveMenu();
					});
					layout.addView(kb);
				}
			});
		}

		@Override
		public void onResults(Bundle b) {
			List<String> r = b.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION);
			if ((r != null) && !r.isEmpty()) text.setText(r.get(0));
			postDelayed(MainActivityDelegate.this::hideActiveMenu, 1000);
			promise.complete(r);
		}

		@Override
		public void onPartialResults(Bundle b) {
			List<String> r = b.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION);
			if ((r != null) && !r.isEmpty()) text.setText(r.get(0));
		}

		@Override
		public void onError(int error) {
			String msg = "Speech recognition failed with error code " + error;
			Log.e(msg);
			promise.completeExceptionally(new IOException(msg));
			hideActiveMenu();

			if (error == SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS) {
				showAlert(getContext(), R.string.err_no_audio_record_perm);
			}
		}

		@Override
		public void onBeginningOfSpeech() {
		}

		@Override
		public void onRmsChanged(float rmsdB) {
			if (micIcon == null) return;
			float norm = Math.max(0f, Math.min(1f, (rmsdB + 2f) / 12f));
			float scale = 1.0f + (norm * 0.25f);
			micIcon.animate().scaleX(scale).scaleY(scale).setDuration(60).start();
		}

		@Override
		public void onBufferReceived(byte[] buffer) {
		}

		@Override
		public void onEndOfSpeech() {
		}

		@Override
		public void onEvent(int eventType, Bundle params) {
		}
	}
}