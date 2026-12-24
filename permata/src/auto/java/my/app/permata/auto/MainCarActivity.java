package my.app.permata.auto;
// [PERMATA_VER] MCA-v3.7 | 2026-12-24 | Support Coolwalk Media Panel Tap handoff: expose requestRouteToActiveMedia/consumePendingRouteToActiveMedia + tryBringLiveCarActivityToFront and deep-route MainCarActivity.onResume directly into active Web/YouTube/IPTV/Audio playback

import static android.view.KeyEvent.KEYCODE_BACK;
import static android.view.KeyEvent.KEYCODE_DPAD_CENTER;
import static android.view.KeyEvent.KEYCODE_DPAD_DOWN;
import static android.view.KeyEvent.KEYCODE_DPAD_DOWN_LEFT;
import static android.view.KeyEvent.KEYCODE_DPAD_DOWN_RIGHT;
import static android.view.KeyEvent.KEYCODE_DPAD_LEFT;
import static android.view.KeyEvent.KEYCODE_DPAD_RIGHT;
import static android.view.KeyEvent.KEYCODE_DPAD_UP;
import static android.view.KeyEvent.KEYCODE_DPAD_UP_LEFT;
import static android.view.KeyEvent.KEYCODE_DPAD_UP_RIGHT;
import static my.app.utils.async.Completed.completed;
import static my.app.utils.async.Completed.failed;
import static my.app.utils.ui.UiUtils.showAlert;

import android.app.Activity;
import android.content.Context;
import android.content.ContextWrapper;
import android.content.ComponentName;
import android.content.Intent;
import android.content.res.Configuration;
import android.content.res.Resources;
import android.content.res.TypedArray;
import android.graphics.Color;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.StateListDrawable;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.LocaleList;
import android.os.Looper;
import android.os.OperationCanceledException;
import android.os.SystemClock;
import android.text.TextWatcher;
import android.view.ContextThemeWrapper;
import android.view.KeyEvent;
import android.view.LayoutInflater;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.webkit.WebView;
import android.widget.EditText;
import android.widget.TextView.OnEditorActionListener;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.appcompat.content.res.AppCompatResources;
import androidx.appcompat.widget.AppCompatImageView;
import androidx.constraintlayout.widget.ConstraintLayout;
import androidx.fragment.app.FragmentManager;
import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.recyclerview.widget.RecyclerView;

import com.google.android.apps.auto.sdk.CarActivity;
import com.google.android.apps.auto.sdk.CarUiController;

import java.util.Locale;

import my.app.permata.PermataApplication;
import my.app.permata.R;
import my.app.permata.media.service.PermataMediaServiceConnection;
import my.app.permata.ui.activity.CarSmartRenderEngine;
import my.app.permata.ui.activity.MainActivity;
import my.app.permata.ui.activity.MainActivityDelegate;
import my.app.permata.ui.activity.MainActivityPrefs;
import my.app.permata.ui.activity.PermataActivity;
import my.app.permata.ui.theme.CustomThemeManager;
import my.app.permata.ui.view.MediaItemListView;
import my.app.permata.ui.view.VideoView;
import my.app.utils.async.FutureSupplier;
import my.app.utils.function.Cancellable;
import my.app.utils.function.Supplier;
import my.app.utils.log.Log;
import my.app.utils.pref.PreferenceStore;
import my.app.utils.ui.activity.ActivityDelegate;
import my.app.utils.ui.fragment.ActivityFragment;
import my.app.utils.ui.menu.OverlayMenu;

/**
 * @author sklchan77
 */
public class MainCarActivity extends CarActivity implements PermataActivity {
	public static final String MODULE_VER = "MCA-v3.7";
	private static final long AA_NIGHT_MODE_DEBOUNCE_MS = 1200L;
	private static final long MEDIA_PANEL_ROUTE_TTL_MS = 12_000L;
	public static MainCarActivity activeInstance;
	public static volatile MainCarActivity liveInstance;
	private static volatile long pendingRouteToActiveMediaUptimeMs = 0L;
	@Nullable private static volatile String pendingRouteToActiveMediaReason = null;

	public static void requestRouteToActiveMedia(@Nullable String reason) {
		pendingRouteToActiveMediaReason = (reason != null && !reason.isEmpty()) ? reason : "MEDIA_PANEL_TAP";
		pendingRouteToActiveMediaUptimeMs = SystemClock.uptimeMillis();
		Log.i("[CAR][NAV][" + MODULE_VER + "] Armed deep-route to active media | reason=" + pendingRouteToActiveMediaReason);
	}

	public static boolean hasPendingRouteToActiveMedia() {
		long ts = pendingRouteToActiveMediaUptimeMs;
		return ts > 0L && (SystemClock.uptimeMillis() - ts) <= MEDIA_PANEL_ROUTE_TTL_MS;
	}

	@Nullable
	public static String consumePendingRouteToActiveMedia() {
		long ts = pendingRouteToActiveMediaUptimeMs;
		String reason = pendingRouteToActiveMediaReason;
		pendingRouteToActiveMediaUptimeMs = 0L;
		pendingRouteToActiveMediaReason = null;
		if (ts > 0L && (SystemClock.uptimeMillis() - ts) <= MEDIA_PANEL_ROUTE_TTL_MS) {
			return (reason != null && !reason.isEmpty()) ? reason : "MEDIA_PANEL_TAP";
		}
		return null;
	}

	public static boolean tryBringLiveCarActivityToFront(@NonNull String reason) {
		MainCarActivity inst = liveInstance;
		if (inst == null) return false;
		Intent carIntent = new Intent(Intent.ACTION_MAIN);
		carIntent.addCategory("com.google.android.gms.car.category.CATEGORY_PROJECTION");
		carIntent.setComponent(new ComponentName(inst.getPackageName(), CarService.class.getName()));
		try {
			java.lang.reflect.Method exact = inst.getClass().getMethod("startCarActivity", Intent.class);
			exact.invoke(inst, carIntent);
			Log.i("[CAR][NAV][" + MODULE_VER + "] Invoked CarActivity.startCarActivity(CarService) | reason=" + reason);
			return true;
		} catch (Throwable ignored) {}
		try {
			Class<?> superCls = inst.getClass().getSuperclass();
			while (superCls != null && superCls != Object.class) {
				for (java.lang.reflect.Method m : superCls.getDeclaredMethods()) {
					Class<?>[] pts = m.getParameterTypes();
					if (pts.length == 1 && pts[0] == Intent.class && m.getReturnType() == void.class) {
						String mn = m.getName();
						if ("startCarActivity".equals(mn) || "startActivity".equals(mn)) {
							m.setAccessible(true);
							m.invoke(inst, carIntent);
							Log.i("[CAR][NAV][" + MODULE_VER + "] Invoked " + superCls.getSimpleName() + "." + mn
									+ "(CarService) | reason=" + reason);
							return true;
						}
					}
				}
				superCls = superCls.getSuperclass();
			}
		} catch (Throwable t) {
			Log.w("[CAR][NAV][" + MODULE_VER + "] tryBringLiveCarActivityToFront failed | err="
					+ t.getClass().getSimpleName() + ": " + t.getMessage());
		}
		return false;
	}

	static PermataMediaServiceConnection service;
	@SuppressWarnings("unchecked")
	@NonNull
	private FutureSupplier<MainActivityDelegate> delegate =
			(FutureSupplier<MainActivityDelegate>) NO_DELEGATE;
	private CarEditText editText;
	private TextWatcher textWatcher;

	private final CarSmartRenderEngine renderEngine = CarSmartRenderEngine.get();
	private final Handler uiModeHandler = new Handler(Looper.getMainLooper());
	private int lastAppliedCarNightMode = -1;
	private int pendingCarNightMode = -1;
	private final Runnable applyDebouncedCarNightModeRunnable = () -> {
		int target = pendingCarNightMode;
		if (target == -1 || target == lastAppliedCarNightMode) return;
		lastAppliedCarNightMode = target;
		boolean isDark = (target == 1);
		Log.i("[CAR][THEME][" + MODULE_VER + "] AA Host UI Mode Synced | mode="
				+ (isDark ? "DARK" : "LIGHT") + " (debounced " + AA_NIGHT_MODE_DEBOUNCE_MS + "ms)");
		applyCarThemeAndWindowBg();
		notifyCarNightModeChangedReflective(isDark);
	};

	@NonNull
	@Override
	public FutureSupplier<MainActivityDelegate> getActivityDelegate() {
		return delegate;
	}

	@Override
	protected void attachBaseContext(Context base) {
		super.attachBaseContext(MainActivityDelegate.attachBaseContext(base));
	}

	@SuppressWarnings("deprecation")
	private static void applySavedLocaleToResources(@NonNull Context ctx) {
		try {
			PreferenceStore ps = PermataApplication.get().getPreferenceStore();
			if (!ps.hasPref(MainActivityPrefs.LOCALE)) return;
			Locale loc = MainActivityPrefs.Lang.get(ps.getIntPref(MainActivityPrefs.LOCALE)).locale;
			if (loc == null) return;
			Locale.setDefault(loc);
			for (Resources res : new Resources[]{PermataApplication.get().getResources(), ctx.getResources()}) {
				Configuration cfg = new Configuration(res.getConfiguration());
				if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
					LocaleList list = new LocaleList(loc);
					LocaleList.setDefault(list);
					cfg.setLocales(list);
				} else {
					cfg.setLocale(loc);
				}
				cfg.setLayoutDirection(loc);
				res.updateConfiguration(cfg, res.getDisplayMetrics());
			}
		} catch (Exception ex) {
			Log.w(ex, "MainCarActivity: Failed to apply saved locale to resources");
		}
	}

	private void applyCarThemeAndWindowBg() {
		applySavedLocaleToResources(this);
		MainActivityDelegate.setTheme(this, true);
		try {
			Window w = getWindow();
			if (w != null) {
				CustomThemeManager.Palette custom = CustomThemeManager.resolveEffectiveCustomPalette(true);
				int bgColor;
				if (custom != null) {
					bgColor = custom.windowBg;
				} else {
					TypedArray ta = getTheme().obtainStyledAttributes(new int[]{android.R.attr.colorBackground});
					bgColor = ta.getColor(0, Color.BLACK);
					ta.recycle();
				}
				w.setBackgroundDrawable(new ColorDrawable(bgColor));
				CarSmartRenderEngine.apply60FpsWindowPreference(w);
			}
		} catch (Exception ex) {
			Log.w(ex, "MainCarActivity: Failed to apply theme background to CarWindow");
		}
	}

	@Override
	public void onCreate(Bundle savedInstanceState) {
		PermataMediaServiceConnection s = service;
		boolean serviceReused = (s != null) && s.isConnected();
		Log.i("[CAR][LIFECYCLE][" + MODULE_VER + "] MainCarActivity.onCreate | state="
				+ (savedInstanceState == null ? "FRESH" : "RESTORED")
				+ ", serviceReused=" + serviceReused);

		applySavedLocaleToResources(this);
		seedInitialCarNightMode(getResources().getConfiguration());
		MainActivityDelegate.setTheme(this, true);
		super.onCreate(savedInstanceState);
		liveInstance = this;
		applyCarThemeAndWindowBg();
		initCarActivity(this);

		try {
			Intent focusIntent = new Intent(this, my.app.permata.media.service.PermataMediaService.class);
			focusIntent.setAction(my.app.permata.media.service.PermataMediaService.ACTION_HIJACK_FOCUS);
			startService(focusIntent);
			Log.i("[CAR][AUDIO] Hijack Focus Intent Fired | trigger=onCreate");
		} catch (Exception e) {
			Log.e(e, "MainCarActivity: Failed to fire focus reclaim intent on creation.");
		}

		if (serviceReused) {
			onCreate(savedInstanceState, s);
		} else {
			Log.i("[CAR][LIFECYCLE] Connecting to PermataMediaService");
			delegate = PermataMediaServiceConnection.connect(this).main()
					.onFailure(err -> showAlert(getContext(), String.valueOf(err))).map(c -> {
						service = c;
						return onCreate(savedInstanceState, c);
					});
		}
	}

	static void initCarActivity(CarActivity a) {
		a.setIgnoreConfigChanges(0xFFFFFFFF);
		CarUiController ctrl = a.getCarUiController();
		ctrl.getStatusBarController().hideAppHeader();
		ctrl.getMenuController().hideMenuButton();
	}

	private MainActivityDelegate onCreate(Bundle state, PermataMediaServiceConnection s) {
		applyCarThemeAndWindowBg();
		MainActivityDelegate d = new MainActivityDelegate(this, s.createBinder());
		ActivityDelegate.setContextToDelegate(ctx -> {
			Context c = ctx;
			while (c instanceof ContextWrapper && !(c instanceof Activity)) {
				c = ((ContextWrapper) c).getBaseContext();
			}
			if (c instanceof MainActivity) return null;
			return d;
		});
		Log.i("[CAR][DECISION] Scoped ContextToDelegate Hook Installed | phoneActivityBypass=true");
		delegate = completed(d);
		d.onActivityCreate(state);
		return d;
	}

	@Override
	public void onResume() {
		super.onResume();
		activeInstance = this;
		liveInstance = this;
		Log.i("[CAR][LIFECYCLE][" + MODULE_VER + "] MainCarActivity.onResume");
		CarSmartRenderEngine.apply60FpsWindowPreference(getWindow());
		getActivityDelegate().onSuccess(d -> {
			d.onActivityResume();
			String routeReason = consumePendingRouteToActiveMedia();
			if (routeReason != null) {
				d.routeToActiveMediaPlayback(routeReason);
			}
		});
		renderEngine.onCarResume(this, getDecorViewSafe());

		try {
			boolean visibleExternalWeb = isExternalWebPageVisible();
			Intent focusIntent = new Intent(this, my.app.permata.media.service.PermataMediaService.class);
			focusIntent.setAction(visibleExternalWeb
					? my.app.permata.media.service.PermataMediaService.ACTION_PREPARE_WEB_MEDIA_AUDIO
					: my.app.permata.media.service.PermataMediaService.ACTION_HIJACK_FOCUS);
			startService(focusIntent);
		} catch (Exception e) {}
	}

	private boolean isExternalWebPageVisible() {
		try {
			MainActivityDelegate d = delegate.peek();
			if (d == null) return false;
			ActivityFragment active = d.getActiveFragment();
			if (active == null || active.getFragmentId() != R.id.web_browser_fragment) return false;
			if ("my.app.permata.addon.web.WebBrowserFragment".equals(active.getClass().getName())) {
				Object showingCockpit = active.getClass().getMethod("isShowingCockpit").invoke(active);
				return Boolean.FALSE.equals(showingCockpit);
			}
		} catch (Throwable ignored) {}
		return false;
	}

	@Override
	public void onPause() {
		super.onPause();
		renderEngine.onCarPause();
		Log.i("[CAR][LIFECYCLE] MainCarActivity.onPause");
		if (activeInstance == this) activeInstance = null;
	}

	@Override
	@SuppressWarnings("unchecked")
	public void onDestroy() {
		Log.i("[CAR][LIFECYCLE][" + MODULE_VER + "] MainCarActivity.onDestroy");
		my.app.permata.media.service.PermataMediaService.markCarActivityDestroyed();
		uiModeHandler.removeCallbacks(applyDebouncedCarNightModeRunnable);
		renderEngine.detach();
		super.onDestroy();
		if (activeInstance == this) activeInstance = null;
		if (liveInstance == this) liveInstance = null;
		getActivityDelegate().onSuccess(MainActivityDelegate::onActivityDestroy)
				.thenRun(() -> {
					ActivityDelegate.setContextToDelegate(null);
					Log.i("[CAR][DECISION] Scoped ContextToDelegate Hook Cleared");
				});
		delegate = (FutureSupplier<MainActivityDelegate>) NO_DELEGATE;
	}

	@Nullable
	private View getDecorViewSafe() {
		try {
			Window w = getWindow();
			return (w != null) ? w.getDecorView() : null;
		} catch (Throwable ignored) {
			return null;
		}
	}

	private static void setCarHostNightModeReflective(boolean isDark) {
		try {
			Class<?> cls = Class.forName("my.app.permata.addon.web.StandbyBridge");
			cls.getMethod("setCarHostNightMode", boolean.class).invoke(null, isDark);
		} catch (Throwable ignored) {}
	}

	private static void notifyCarNightModeChangedReflective(boolean isDark) {
		try {
			Class<?> cls = Class.forName("my.app.permata.addon.web.WebBrowserFragment");
			cls.getMethod("notifyCarNightModeChanged", boolean.class).invoke(null, isDark);
		} catch (Throwable ignored) {}
	}

	private void seedInitialCarNightMode(@Nullable Configuration cfg) {
		if (cfg == null) return;
		int nightMask = cfg.uiMode & Configuration.UI_MODE_NIGHT_MASK;
		if (nightMask == Configuration.UI_MODE_NIGHT_UNDEFINED) return;
		boolean isDark = (nightMask != Configuration.UI_MODE_NIGHT_NO);
		lastAppliedCarNightMode = isDark ? 1 : 0;
		pendingCarNightMode = lastAppliedCarNightMode;
		setCarHostNightModeReflective(isDark);
		Log.i("[CAR][THEME][" + MODULE_VER + "] Initial AA Host UI Mode | mode=" + (isDark ? "DARK" : "LIGHT"));
	}

	@Override
	public void onConfigurationChanged(Configuration configuration) {
		super.onConfigurationChanged(configuration);
		int nightMask = (configuration != null) ? (configuration.uiMode & Configuration.UI_MODE_NIGHT_MASK) : Configuration.UI_MODE_NIGHT_UNDEFINED;
		if (nightMask != Configuration.UI_MODE_NIGHT_UNDEFINED) {
			int nextMode = (nightMask != Configuration.UI_MODE_NIGHT_NO) ? 1 : 0;
			if (nextMode != lastAppliedCarNightMode) {
				pendingCarNightMode = nextMode;
				uiModeHandler.removeCallbacks(applyDebouncedCarNightModeRunnable);
				uiModeHandler.postDelayed(applyDebouncedCarNightModeRunnable, AA_NIGHT_MODE_DEBOUNCE_MS);
				renderEngine.notifyUserInteraction("config_change");
				return;
			}
		}
		applyCarThemeAndWindowBg();
		renderEngine.notifyUserInteraction("config_change");
	}

	@Override
	public void setContentView(int layoutResID) {
		Context themedCtx = new ContextThemeWrapper(this, MainActivityDelegate.getThemeRes(this, true));
		View view = LayoutInflater.from(themedCtx).inflate(layoutResID, null);
		super.setContentView(view);
		renderEngine.attach(this, getDecorViewSafe());
	}

	@Override
	@SuppressWarnings("unchecked")
	public View findViewById(int i) {
		return super.findViewById(i);
	}

	@NonNull
	@Override
	public FragmentManager getSupportFragmentManager() {
		return super.getSupportFragmentManager();
	}

	@Override
	public View getCurrentFocus() {
		return null;
	}

	public boolean isCarActivity() {
		return true;
	}

	@Override
	public void setRequestedOrientation(int requestedOrientation) {
	}

	public void recreate() {
	}

	public void finish() {
		Log.i("[CAR][LIFECYCLE] MainCarActivity.finish");
		getActivityDelegate().onSuccess(MainActivityDelegate::onActivityFinish);
	}

	@Override
	public FutureSupplier<Intent> startActivityForResult(Supplier<Intent> intent) {
		return failed(new UnsupportedOperationException());
	}

	public FutureSupplier<int[]> checkPermissions(String... perms) {
		return failed(new UnsupportedOperationException());
	}

	@Override
	public Window getWindow() {
		return c();
	}

	@Override
	public EditText startInput(TextWatcher w) {
		if (editText == null) editText = new CarEditText(this);
		if (textWatcher != null) editText.removeTextChangedListener(textWatcher);
		editText.addTextChangedListener(w);
		textWatcher = w;
		getActivityDelegate().onSuccess(a -> {
			if (a.getPrefs().getVoiceControlEnabledPref()) {
				a.startSpeechRecognizer(null, true).onCompletion((q, err) -> {
					stopInput();
					if (err instanceof OperationCanceledException) {
						textWatcher = w;
						editText.removeTextChangedListener(w);
						editText.addTextChangedListener(w);
						if (w instanceof OnEditorActionListener)
							editText.setOnEditorActionListener((OnEditorActionListener) w);
						a().startInput(editText);
					} else if ((q != null) && !q.isEmpty()) {
						editText.setText(q.get(0));
						w.afterTextChanged(editText.getText());
					} else {
						stopInput();
					}
				});
			} else {
				a().startInput(editText);
			}
		});
		return editText;
	}

	public void stopInput() {
		if (editText != null) {
			if (textWatcher != null) editText.removeTextChangedListener(textWatcher);
			editText.setOnEditorActionListener(null);
		}

		a().stopInput();
	}

	public boolean isInputActive() {
		return a().isInputActive();
	}

	public EditText createEditText(Context ctx) {
		CarEditText et = new CarEditText(ctx);
		et.setOnClickListener(v -> {
			if (!a().isInputActive()) a().startInput(et);
		});
		return et;
	}

	@Override
	public boolean setTextInput(String text) {
		if ((editText == null) || !isInputActive()) return false;
		editText.setText(text);
		stopInput();
		return true;
	}

	@Override
	public boolean onKeyUp(int keyCode, KeyEvent keyEvent) {
		renderEngine.notifyUserInteraction("key_up");
		MainActivityDelegate d = delegate.peek();
		if (d == null) return super.onKeyUp(keyCode, keyEvent);

		if (d.getPrefs().useDpadCursor(d)) {
			switch (keyCode) {
				case KEYCODE_DPAD_UP, KEYCODE_DPAD_DOWN, KEYCODE_DPAD_RIGHT, KEYCODE_DPAD_LEFT,
						KEYCODE_DPAD_UP_RIGHT, KEYCODE_DPAD_DOWN_LEFT, KEYCODE_DPAD_DOWN_RIGHT -> {
					Cursor c = (Cursor) findViewById(R.id.cursor);
					if (c != null) c.delayedHide();
					return true;
				}
				case KEYCODE_BACK -> {
					Cursor c = (Cursor) findViewById(R.id.cursor);
					if ((c != null) && c.ignoreBack) {
						c.ignoreBack = false;
						return true;
					}
				}
				case KEYCODE_DPAD_CENTER -> {
					Cursor c = (Cursor) findViewById(R.id.cursor);
					if ((c != null) && c.isFocused()) return c.click();
				}
			}
		}

		return d.onKeyUp(keyCode, keyEvent, super::onKeyDown);
	}

	@Override
	public boolean onKeyDown(int keyCode, KeyEvent keyEvent) {
		renderEngine.notifyUserInteraction("key_down");
		MainActivityDelegate d = delegate.peek();
		if (d == null) return super.onKeyDown(keyCode, keyEvent);
		if (!d.getPrefs().useDpadCursor(d)) return d.onKeyDown(keyCode, keyEvent, super::onKeyDown);

		float x = 0;
		float y = 0;
		View screen = null;
		Cursor cursor = null;

		switch (keyCode) {
			case KEYCODE_DPAD_UP -> {
				OverlayMenu m = d.getActiveMenu();
				if (m instanceof View v) {
					View f = v.focusSearch(View.FOCUS_UP);
					if (f != null) {
						f.requestFocus();
						return true;
					}
				}
				y = -1;
			}
			case KEYCODE_DPAD_DOWN -> {
				OverlayMenu m = d.getActiveMenu();
				if (m instanceof View v) {
					View f = v.focusSearch(View.FOCUS_DOWN);
					if (f != null) {
						f.requestFocus();
						return true;
					}
				}
				y = 1;
			}
			case KEYCODE_DPAD_LEFT -> x = -1;
			case KEYCODE_DPAD_RIGHT -> x = 1;
			case KEYCODE_DPAD_UP_LEFT -> {
				y = -1;
				x = -1;
			}
			case KEYCODE_DPAD_UP_RIGHT -> {
				y = -1;
				x = 1;
			}
			case KEYCODE_DPAD_DOWN_LEFT -> {
				y = 1;
				x = -1;
			}
			case KEYCODE_DPAD_DOWN_RIGHT -> {
				y = 1;
				x = 1;
			}
			case KEYCODE_BACK -> {
				screen = findViewById(R.id.main_activity);
				cursor = screen.findViewById(R.id.cursor);
				if ((cursor == null) || cursor.isFocused())
					return d.onKeyDown(keyCode, keyEvent, super::onKeyDown);
				cursor.ignoreBack = true;
			}
			case KEYCODE_DPAD_CENTER -> {
				screen = findViewById(R.id.main_activity);
				cursor = screen.findViewById(R.id.cursor);
				if (cursor == null) return d.onKeyDown(keyCode, keyEvent, super::onKeyDown);
			}
			default -> {return d.onKeyDown(keyCode, keyEvent, super::onKeyDown);}
		}

		if (screen == null) {
			screen = findViewById(R.id.main_activity);
			cursor = screen.findViewById(R.id.cursor);
		}

		int w = screen.getWidth();
		int h = screen.getHeight();

		if (cursor == null) {
			cursor = new Cursor(d, (int) (Math.min(w, h) * 0.05f));
			((ViewGroup) screen).addView(cursor);
			cursor.show(w / 2f, h / 2f);
		} else if (!cursor.isVisible()) {
			cursor.show(cursor.getX(), cursor.getY());
		} else {
			int cursorSize = (int) (Math.min(w, h) * 0.05f);
			cursor.move(w, h, x, y, cursorSize / 3f, keyCode);
		}

		return true;
	}

	@Override
	public boolean onKeyLongPress(int keyCode, KeyEvent keyEvent) {
		MainActivityDelegate d = delegate.peek();
		return (d != null) ? d.onKeyLongPress(keyCode, keyEvent, super::onKeyLongPress) :
				super.onKeyLongPress(keyCode, keyEvent);
	}

	private static final class Cursor extends AppCompatImageView
			implements View.OnClickListener, View.OnLongClickListener {
		private final MainActivityDelegate activity;
		private Cancellable move = Cancellable.CANCELED;
		private Cancellable hide = Cancellable.CANCELED;
		private Cancellable resetAccel = Cancellable.CANCELED;
		boolean ignoreBack;
		int accel = 1;

		Cursor(MainActivityDelegate d, int size) {
			super(d.getContext());
			activity = d;
			setId(R.id.cursor);
			setLayoutParams(new ConstraintLayout.LayoutParams(size, size));
			setImageDrawable(AppCompatResources.getDrawable(d.getContext(), R.drawable.cursor));
			setOnClickListener(this);
			setOnLongClickListener(this);

			Drawable transparent = new ColorDrawable(Color.TRANSPARENT);
			StateListDrawable bg = new StateListDrawable();
			bg.addState(new int[]{android.R.attr.state_focused}, transparent);
			bg.addState(new int[]{}, transparent);
			setBackground(bg);
		}

		boolean isVisible() {
			return getVisibility() == VISIBLE;
		}

		@Override
		public void onClick(View v) {
			click();
		}

		boolean click() {
			delayedHide();
			float x = getX();
			float y = getY();
			OverlayMenu m = activity.getActiveMenu();
			if ((m instanceof ViewGroup v) && click(v, x - v.getX(), y - v.getY())) return true;
			click(screen(), x, y);
			return true;
		}

		private boolean click(ViewGroup parent, float cursorX, float cursorY) {
			for (int i = 0, n = parent.getChildCount(); i < n; i++) {
				View v = parent.getChildAt(i);
				if (v.getVisibility() != VISIBLE) continue;
				float x = cursorX - v.getX();
				if ((x > 0) && (x < v.getWidth())) {
					float y = cursorY - v.getY();
					if ((y >= 0) && (y < v.getHeight())) {
						if (v instanceof WebView) {
							touch(v, x, y, true);
							return true;
						}
						if (v instanceof VideoView) {
							touch(v, x, y, false);
							return true;
						}
						if (v.isClickable()) {
							v.performClick();
							v.requestFocus();
							activity.post(this::requestFocus);
							return true;
						}

						if ((v instanceof ViewGroup vg) && click(vg, x, y)) return true;
						touch(v, x, y, false);
						return true;
					}
				}
			}
			return false;
		}

		private void touch(View v, float x, float y, boolean clearFocus) {
			long time = SystemClock.uptimeMillis();
			MotionEvent down = MotionEvent.obtain(time, time, MotionEvent.ACTION_DOWN, x, y, 0);
			if (clearFocus) {
				clearFocus();
				setVisibility(GONE);
			}
			v.dispatchTouchEvent(down);
			down.recycle();
			activity.postDelayed(() -> {
				MotionEvent up = MotionEvent.obtain(time, time + 100, MotionEvent.ACTION_UP, x, y, 0);
				v.dispatchTouchEvent(up);
				up.recycle();
				if (!clearFocus) activity.post(this::requestFocus);
			}, 100);
		}

		@Override
		public boolean onLongClick(View v) {
			delayedHide();
			longClick(screen(), getX(), getY());
			return true;
		}

		private void longClick(ViewGroup parent, float cursorX, float cursorY) {
			for (int i = 0, n = parent.getChildCount(); i < n; i++) {
				View v = parent.getChildAt(i);
				if (v.getVisibility() != VISIBLE) continue;
				float x = cursorX - v.getX();
				if ((x > 0) && (x < v.getWidth())) {
					float y = cursorY - v.getY();
					if ((y >= 0) && (y < v.getHeight())) {
						if (v.isLongClickable()) {
							v.performLongClick();
							activity.post(this::requestFocus);
							return;
						}
						if (v instanceof ViewGroup vg) longClick(vg, x, y);
						return;
					}
				}
			}
		}

		void delayedHide() {
			move.cancel();
			move = Cancellable.CANCELED;
			hide.cancel();
			hide = activity.postDelayed(() -> {
				hide = Cancellable.CANCELED;
				clearFocus();
				setVisibility(GONE);
				MediaItemListView.focusActive(activity.getContext(), null);
			}, 5000);
		}

		void show(float cursorX, float cursorY) {
			setVisibility(VISIBLE);
			animate().x(cursorX).y(cursorY).setDuration(0).start();
		}

		void move(int w, int h, float dx, float dy, float step, int keyCode) {
			move.cancel();
			move = activity.postDelayed(() -> move(w, h, dx, dy, step, keyCode), 50);

			float cursorX = getX() + (step * dx * accel);
			float cursorY = getY() + (step * dy * accel);
			cursorX = Math.max(0, Math.min(w - step, cursorX));
			cursorY = Math.max(0, Math.min(h - step, cursorY));

			if (resetAccel.cancel()) accel += 1;
			resetAccel = activity.postDelayed(() -> {
				resetAccel = Cancellable.CANCELED;
				accel = 1;
			}, 200);

			if ((keyCode == KEYCODE_DPAD_UP) && (getY() == 0)) {
				scroll(true);
			} else if ((keyCode == KEYCODE_DPAD_DOWN) && (getY() >= screen().getHeight() - getHeight())) {
				scroll(false);
			}

			if (!focusFb(screen(), cursorX, cursorY)) requestFocus();
			animate().x(cursorX).y(cursorY).setDuration(40).start();
		}

		private boolean focusFb(ViewGroup screen, float cursorX, float cursorY) {
			View fb = screen.findViewById(R.id.floating_button);
			float fbX = fb.getX();
			float fbY = fb.getY();
			if ((cursorX >= fbX) && (cursorX < fbX + fb.getWidth()) && (cursorY >= fbY) &&
					(cursorY < fbY + fb.getHeight())) {
				fb.requestFocus();
				return true;
			}
			return false;
		}

		private void scroll(boolean up) {
			ActivityFragment f = activity.getActiveFragment();
			if (f == null) return;
			View root = f.getView();
			if (root instanceof ViewGroup vg) scroll(up, vg);
		}

		private boolean scroll(boolean up, View v) {
			if (v instanceof RecyclerView rv) {
				LinearLayoutManager lm = (LinearLayoutManager) rv.getLayoutManager();
				if (lm == null) return false;
				int pos = lm.findFirstVisibleItemPosition();
				if (up) {
					if (pos > 0) lm.scrollToPositionWithOffset(pos - 1, 0);
				} else {
					if (pos < lm.getItemCount() - 1) lm.scrollToPositionWithOffset(pos + 1, 0);
				}
				return true;
			} else if (v instanceof WebView wv) {
				if (up) wv.pageUp(false);
				else wv.pageDown(false);
				return true;
			} else if (v instanceof ViewGroup vg) {
				for (int i = 0, n = vg.getChildCount(); i < n; i++) {
					if (scroll(up, vg.getChildAt(i))) return true;
				}
			}
			return false;
		}

		private ViewGroup screen() {
			return (ViewGroup) getParent();
		}
	}
}