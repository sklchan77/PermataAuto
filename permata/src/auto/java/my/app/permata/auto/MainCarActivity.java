package my.app.permata.auto;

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
import android.view.Choreographer;
import android.view.ContextThemeWrapper;
import android.view.KeyEvent;
import android.view.LayoutInflater;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewParent;
import android.view.ViewTreeObserver;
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

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.Locale;

import my.app.permata.PermataApplication;
import my.app.permata.R;
import my.app.permata.media.service.PermataMediaServiceConnection;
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
	public static MainCarActivity activeInstance;

	static PermataMediaServiceConnection service;
	@SuppressWarnings("unchecked")
	@NonNull
	private FutureSupplier<MainActivityDelegate> delegate =
			(FutureSupplier<MainActivityDelegate>) NO_DELEGATE;
	private CarEditText editText;
	private TextWatcher textWatcher;

	// CarActivity ViewRootImpl layout-stall watchdog & fallback DecorView layout pump
	// Adaptive power-saving cadence: 0 ms reaction via O(1) PreDraw fast-path +
	// exponential idle backoff (300ms -> 1000ms -> 3000ms) when UI tree stays clean.
	private static final long WATCHDOG_ACTIVE_MS = 300L;
	private static final long WATCHDOG_WARM_MS = 1000L;
	private static final long WATCHDOG_IDLE_MS = 3000L;
	private static final long PREDRAW_DEEP_SCAN_MIN_MS = 250L;
	private static final int PUMP_IDLE_CLEAN_FRAMES = 6;
	private final Handler layoutGuardHandler = new Handler(Looper.getMainLooper());
	private boolean resumed = false;
	private boolean viewRootLayoutStalled = false;
	private boolean forcingLayout = false;
	private boolean stallCheckScheduled = false;
	private boolean layoutPumpScheduled = false;
	private boolean loggedCurrentStall = false;
	private boolean loggedPumpIdle = false;
	private int stallConfirmFrames = 0;
	private int pumpCleanFrames = 0;
	private int watchdogCleanPolls = 0;
	private long lastPreDrawDeepScanMs = 0L;
	@Nullable private View hookedDecorView;
	@Nullable private ViewTreeObserver.OnPreDrawListener preDrawLayoutGuard;

	private final Runnable watchdogPollRunnable = new Runnable() {
		@Override
		public void run() {
			if (!resumed) return;
			boolean dirty = false;
			View decor = getDecorViewSafe();
			if (decor != null && decor.isAttachedToWindow()
					&& decor.getWidth() > 0 && decor.getHeight() > 0) {
				if (decor.isLayoutRequested() || findFirstDirtyVisibleView(decor) != null) {
					dirty = true;
					watchdogCleanPolls = 0;
					if (viewRootLayoutStalled) {
						startLayoutPump();
					} else {
						scheduleStallCheck();
					}
				}
			}
			if (!dirty && watchdogCleanPolls < 10) {
				watchdogCleanPolls++;
			}
			long nextDelay = (watchdogCleanPolls < 3) ? WATCHDOG_ACTIVE_MS
					: (watchdogCleanPolls < 8 ? WATCHDOG_WARM_MS : WATCHDOG_IDLE_MS);
			layoutGuardHandler.postDelayed(this, nextDelay);
		}
	};

	private final Choreographer.FrameCallback stallCheckCallback = frameTimeNanos -> {
		stallCheckScheduled = false;
		if (!resumed) return;
		View decor = getDecorViewSafe();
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
				Log.w("[CAR][UI_DIAG] ViewRootImpl layout stalled | unstickCalled="
						+ unstickCalled + ", firstDirty=" + dirty.getClass().getSimpleName()
						+ ", " + describeViewRootState(decor));
			}
			scheduleStallCheck();
			return;
		}
		// Still dirty after native unstick attempt -> engage fallback DecorView layout pump
		viewRootLayoutStalled = true;
		loggedPumpIdle = false;
		stallConfirmFrames = 0;
		forceFullWindowLayout(decor);
		View afterDirty = findFirstDirtyVisibleView(decor);
		Log.w("[CAR][UI_DIAG] Fallback DecorView layout pump engaged | before="
				+ dirty.getClass().getSimpleName()
				+ ", after=" + (afterDirty != null ? afterDirty.getClass().getSimpleName() : "CLEAN")
				+ ", " + describeViewRootState(decor));
		startLayoutPump();
	};

	private final Choreographer.FrameCallback layoutPumpCallback = frameTimeNanos -> {
		layoutPumpScheduled = false;
		if (!resumed || !viewRootLayoutStalled) return;
		View decor = getDecorViewSafe();
		if (decor == null || !decor.isAttachedToWindow() || decor.getWidth() <= 0 || decor.getHeight() <= 0) {
			pumpCleanFrames = 0;
			return;
		}
		if (findFirstDirtyVisibleView(decor) != null) {
			pumpCleanFrames = 0;
			forceFullWindowLayout(decor);
			scheduleNextLayoutPumpFrame();
		} else {
			pumpCleanFrames++;
			if (pumpCleanFrames < PUMP_IDLE_CLEAN_FRAMES) {
				scheduleNextLayoutPumpFrame();
			} else {
				pumpCleanFrames = 0;
				if (!loggedPumpIdle) {
					loggedPumpIdle = true;
					Log.i("[CAR][UI_DIAG] Fallback DecorView layout pump idled (tree CLEAN)");
				} else {
					Log.d("[CAR][UI_DIAG] Fallback DecorView layout pump idled (tree CLEAN)");
				}
			}
		}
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
			}
		} catch (Exception ex) {
			Log.w(ex, "MainCarActivity: Failed to apply theme background to CarWindow");
		}
	}

	@Override
	public void onCreate(Bundle savedInstanceState) {
		PermataMediaServiceConnection s = service;
		boolean serviceReused = (s != null) && s.isConnected();
		Log.i("[CAR][LIFECYCLE] MainCarActivity.onCreate | state="
				+ (savedInstanceState == null ? "FRESH" : "RESTORED")
				+ ", serviceReused=" + serviceReused);

		applySavedLocaleToResources(this);
		MainActivityDelegate.setTheme(this, true);
		super.onCreate(savedInstanceState);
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
		resumed = true;
		loggedCurrentStall = false;
		Log.i("[CAR][LIFECYCLE] MainCarActivity.onResume");
		getActivityDelegate().onSuccess(MainActivityDelegate::onActivityResume);
		ensurePreDrawLayoutGuard();
		watchdogCleanPolls = 0;
		lastPreDrawDeepScanMs = 0L;
		layoutGuardHandler.removeCallbacks(watchdogPollRunnable);
		layoutGuardHandler.postDelayed(watchdogPollRunnable, WATCHDOG_ACTIVE_MS);
		if (viewRootLayoutStalled) {
			View decor = getDecorViewSafe();
			if (decor != null && findFirstDirtyVisibleView(decor) != null) {
				startLayoutPump();
			}
		} else {
			stallConfirmFrames = 0;
			scheduleStallCheck();
		}

		try {
			Intent focusIntent = new Intent(this, my.app.permata.media.service.PermataMediaService.class);
			focusIntent.setAction(my.app.permata.media.service.PermataMediaService.ACTION_HIJACK_FOCUS);
			startService(focusIntent);
		} catch (Exception e) {}
	}

	@Override
	public void onPause() {
		super.onPause();
		resumed = false;
		stopLayoutWatchdogs();
		Log.i("[CAR][LIFECYCLE] MainCarActivity.onPause");
		if (activeInstance == this) activeInstance = null;
	}

	@Override
	@SuppressWarnings("unchecked")
	public void onDestroy() {
		Log.i("[CAR][LIFECYCLE] MainCarActivity.onDestroy");
		resumed = false;
		viewRootLayoutStalled = false;
		stopLayoutWatchdogs();
		removePreDrawLayoutGuard();
		super.onDestroy();
		if (activeInstance == this) activeInstance = null;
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

	private void ensurePreDrawLayoutGuard() {
		View decor = getDecorViewSafe();
		if (decor == null || decor == hookedDecorView) return;
		removePreDrawLayoutGuard();
		hookedDecorView = decor;
		preDrawLayoutGuard = () -> {
			if (!resumed || forcingLayout || layoutPumpScheduled || stallCheckScheduled) return true;
			// O(1) instant fast-path: any real View.requestLayout() marks DecorView dirty immediately.
			// Skip expensive 60 Hz recursive tree walks during steady video playback when DecorView is clean.
			boolean dirty = decor.isLayoutRequested();
			if (!dirty) {
				long now = SystemClock.uptimeMillis();
				if ((now - lastPreDrawDeepScanMs) < PREDRAW_DEEP_SCAN_MIN_MS) return true;
				lastPreDrawDeepScanMs = now;
				dirty = (findFirstDirtyVisibleView(decor) != null);
			}
			if (!dirty) return true;
			watchdogCleanPolls = 0;
			if (viewRootLayoutStalled) {
				startLayoutPump();
			} else {
				scheduleStallCheck();
			}
			return true;
		};
		decor.getViewTreeObserver().addOnPreDrawListener(preDrawLayoutGuard);
	}

	private void removePreDrawLayoutGuard() {
		if (hookedDecorView != null && preDrawLayoutGuard != null) {
			try {
				ViewTreeObserver vto = hookedDecorView.getViewTreeObserver();
				if (vto.isAlive()) vto.removeOnPreDrawListener(preDrawLayoutGuard);
			} catch (Throwable ignored) {}
		}
		hookedDecorView = null;
		preDrawLayoutGuard = null;
	}

	private void scheduleStallCheck() {
		if (!resumed || stallCheckScheduled) return;
		stallCheckScheduled = true;
		Choreographer.getInstance().postFrameCallback(stallCheckCallback);
	}

	private void startLayoutPump() {
		if (!resumed || !viewRootLayoutStalled) return;
		pumpCleanFrames = 0;
		scheduleNextLayoutPumpFrame();
	}

	private void scheduleNextLayoutPumpFrame() {
		if (!resumed || !viewRootLayoutStalled || layoutPumpScheduled) return;
		layoutPumpScheduled = true;
		Choreographer.getInstance().postFrameCallback(layoutPumpCallback);
	}

	private void stopLayoutWatchdogs() {
		layoutGuardHandler.removeCallbacksAndMessages(null);
		if (stallCheckScheduled) {
			Choreographer.getInstance().removeFrameCallback(stallCheckCallback);
			stallCheckScheduled = false;
		}
		if (layoutPumpScheduled) {
			Choreographer.getInstance().removeFrameCallback(layoutPumpCallback);
			layoutPumpScheduled = false;
		}
		stallConfirmFrames = 0;
		pumpCleanFrames = 0;
		watchdogCleanPolls = 0;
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
		View root = findViewById(R.id.main_activity);
		return "decor=" + decor.getWidth() + "x" + decor.getHeight()
				+ "(vis=" + decor.getVisibility()
				+ ",req=" + decor.isLayoutRequested()
				+ ",inLayout=" + decor.isInLayout() + ")"
				+ ", rootReq=" + (root != null && root.isLayoutRequested())
				+ ", vp=" + (vp != null ? vp.getClass().getSimpleName() : "null")
				+ "(req=" + (vp != null && vp.isLayoutRequested())
				+ ",mStopped=" + mStopped + ")";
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
			Log.w(t, "[CAR][UI_DIAG] forceFullWindowLayout failed");
		} finally {
			forcingLayout = false;
		}
	}

	@Override
	public void onConfigurationChanged(Configuration configuration) {
		super.onConfigurationChanged(configuration);
		applyCarThemeAndWindowBg();
	}

	@Override
	public void setContentView(int layoutResID) {
		Context themedCtx = new ContextThemeWrapper(this, MainActivityDelegate.getThemeRes(this, true));
		View view = LayoutInflater.from(themedCtx).inflate(layoutResID, null);
		super.setContentView(view);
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