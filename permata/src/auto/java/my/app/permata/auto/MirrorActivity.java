package my.app.permata.auto;
// [PERMATA_VER] MA_MIRROR-v2.3 | 2026-12-22 | Fix floating ToolBar disappearing in full-screen on Android Auto Beta: track WindowInsets (systemBars+displayCutout), re-clamp safe bounds on Split<->FS resize, elevate ToolBar Z-order, and auto-show on resume/surfaceChanged

import static android.content.Intent.FLAG_ACTIVITY_CLEAR_TASK;
import static android.content.Intent.FLAG_ACTIVITY_CLEAR_TOP;
import static android.content.Intent.FLAG_ACTIVITY_NEW_TASK;
import static android.content.Intent.FLAG_ACTIVITY_SINGLE_TOP;
import static android.os.SystemClock.uptimeMillis;
import static android.view.ViewGroup.LayoutParams.MATCH_PARENT;
import static android.view.ViewGroup.LayoutParams.WRAP_CONTENT;
import static my.app.permata.auto.MirrorDisplay.disableAccelRotation;
import static my.app.utils.ui.UiUtils.toPx;

import android.annotation.SuppressLint;
import android.content.Context;
import android.content.Intent;
import android.graphics.Color;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.view.View;
import android.view.ViewGroup;
import android.view.animation.Animation;
import android.view.animation.AnimationUtils;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.appcompat.widget.AppCompatImageView;
import androidx.car.app.SurfaceContainer;
import androidx.core.view.ViewCompat;
import androidx.core.view.WindowInsetsCompat;

import com.google.android.apps.auto.sdk.CarActivity;

import my.app.permata.PermataApplication;
import my.app.permata.action.KeyEventHandler;
import my.app.permata.R;
import my.app.permata.media.service.PermataMediaService;
import my.app.permata.ui.activity.CarSmartRenderEngine;
import my.app.permata.ui.activity.MainActivityDelegate;
import my.app.utils.concurrent.ReschedulableTask;
import my.app.utils.log.Log;

public class MirrorActivity extends CarActivity implements SurfaceHolder.Callback {
	public static final String MODULE_VER = "MA_MIRROR-v2.3";
	private static final long FS_HANDOFF_DELAY_MS = 150L;
	private static final long SHUTDOWN_REARM_TOUCH_MS = 1500L;
	private static final long MANUAL_SHUTDOWN_COOLDOWN_MS = 8000L;
	private static final long MEDIA_KEY_BLOCK_WINDOW_MS = 4500L;
	static volatile boolean isForeground = false;
	@Nullable
	private static volatile MirrorActivity activeInstance;
	private static volatile boolean manualShutdownActive = false;
	private static volatile boolean pausedAfterManualShutdown = false;
	private static volatile long manualShutdownUptime = 0L;

	private final Handler mainHandler = new Handler(Looper.getMainLooper());
	private MirrorDisplay md;
	private SurfaceContainer sc;
	private ToolBar tb;
	@Nullable private FrameLayout rootContainer;
	@Nullable private TextView standbyBanner;
	private int safeInsetLeft = 0;
	private int safeInsetTop = 0;
	private int safeInsetRight = 0;
	private int safeInsetBottom = 0;
	private volatile boolean userConfirmedStart = false;
	private volatile boolean awaitingExplicitTapToStart = false;

	static void onManualShutdown() {
		manualShutdownActive = true;
		pausedAfterManualShutdown = false;
		manualShutdownUptime = uptimeMillis();
		isForeground = false;
		MirrorActivity a = activeInstance;
		if (a != null) {
			a.mainHandler.removeCallbacks(a.handoffToFsRunnable);
			a.md = null;
		}
	}

	static void clearManualShutdown() {
		manualShutdownActive = false;
		pausedAfterManualShutdown = false;
	}

	private final Runnable handoffToFsRunnable = () -> {
		SurfaceContainer fsSc = MirrorServiceFS.sc;
		boolean handoffToFs = !manualShutdownActive
				&& !isForeground
				&& MainCarActivity.activeInstance == null
				&& MirrorServiceFS.isScreenResumed
				&& fsSc != null
				&& md != null
				&& !md.isDestroyed();
		Log.i("[MIRROR][LIFECYCLE] MirrorActivity.onPause (150ms check) | handoffToFullScreen=" + handoffToFs);
		if (handoffToFs) md.setSurface(fsSc);
	};

	@Nullable
	private String evaluateStartBlockReason() {
		PermataApplication app = PermataApplication.get();
		boolean alreadyMirroring = (app != null && app.isMirroringMode());
		if (manualShutdownActive && !alreadyMirroring) {
			return "MANUAL_SHUTDOWN_ACTIVE";
		}
		if (!alreadyMirroring && !userConfirmedStart) {
			if (KeyEventHandler.isRecentNonMirrorMediaKey(MEDIA_KEY_BLOCK_WINDOW_MS)) {
				return "RECENT_COOLWALK_MEDIA_KEY";
			}
			if (MainCarActivity.liveInstance != null && PermataMediaService.isActiveCarMediaPlaying()) {
				return "ACTIVE_CAR_MEDIA_CONFIRM_REQUIRED";
			}
		}
		return null;
	}

	private void updateStandbyBanner(boolean visible) {
		awaitingExplicitTapToStart = visible;
		if (standbyBanner != null) {
			standbyBanner.setVisibility(visible ? View.VISIBLE : View.GONE);
		}
	}

	private void startMirrorFromExplicitTap(@NonNull String source) {
		clearManualShutdown();
		userConfirmedStart = true;
		isForeground = true;
		updateStandbyBanner(false);
		Log.i("[MIRROR][DECISION][" + MODULE_VER + "] Starting Split-Screen Mirror on Explicit User Tap | source=" + source);
		PermataApplication app = PermataApplication.get();
		if (app == null || !app.isMirroringMode()) {
			PermataMediaService.requestFocusAndAnchor(this);
		}
		if (md == null || md.isDestroyed()) md = MirrorDisplay.get();
		if (sc != null && md != null) md.setSurface(sc);
		if (tb != null) tb.show();
	}

	@Override
	public void onCreate(Bundle savedInstanceState) {
		super.onCreate(savedInstanceState);
		if (manualShutdownActive
				&& (uptimeMillis() - manualShutdownUptime) >= MANUAL_SHUTDOWN_COOLDOWN_MS
				&& !KeyEventHandler.isRecentNonMirrorMediaKey(MEDIA_KEY_BLOCK_WINDOW_MS)) {
			clearManualShutdown();
		}
		activeInstance = this;
		userConfirmedStart = false;
		awaitingExplicitTapToStart = false;
		Log.i("[MIRROR][LIFECYCLE][" + MODULE_VER + "] MirrorActivity.onCreate | type=SPLIT_SCREEN_CAR_ACTIVITY, manualShutdown="
				+ manualShutdownActive);
		CarSmartRenderEngine.apply60FpsWindowPreference(c());
		MainActivityDelegate.setTheme(this, true);
		var s = new SurfaceView(this);
		tb = new ToolBar(this);
		standbyBanner = new TextView(this);
		standbyBanner.setText("Permata Auto Media Active\nTap Screen to Start Permata Mirror");
		standbyBanner.setTextColor(Color.WHITE);
		standbyBanner.setTextSize(20f);
		standbyBanner.setGravity(Gravity.CENTER);
		standbyBanner.setBackgroundColor(0xD90A0F1A);
		standbyBanner.setLayoutParams(new FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT));
		standbyBanner.setVisibility(View.GONE);
		var v = new FrameLayout(this) {
			@SuppressLint("ClickableViewAccessibility")
			@Override
			public boolean onTouchEvent(MotionEvent e) {
				int action = e.getActionMasked();
				if (awaitingExplicitTapToStart) {
					if (action == MotionEvent.ACTION_DOWN) {
						startMirrorFromExplicitTap("STANDBY_TAP");
						return true;
					}
					return false;
				}
				if (manualShutdownActive) {
					if (action == MotionEvent.ACTION_DOWN
							&& (uptimeMillis() - manualShutdownUptime) >= SHUTDOWN_REARM_TOUCH_MS) {
						startMirrorFromExplicitTap("POST_SHUTDOWN_TAP");
						return true;
					} else {
						return false;
					}
				}
				if (action == MotionEvent.ACTION_DOWN) {
					Log.i("[MIRROR][INPUT] Mirror Screen Touched | x=" + (int) e.getX() + ", y=" + (int) e.getY());
				}

				if (md == null || md.isDestroyed()) md = MirrorDisplay.get();
				if (sc != null && md != null) md.setSurface(sc);
				tb.show();

				boolean handled = md != null && md.motionEvent(e);
				if (action == MotionEvent.ACTION_DOWN) {
					return true;
				}
				return handled;
			}
		};
		s.setLayoutParams(new FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT));
		s.getHolder().addCallback(this);
		v.addView(s);
		v.addView(standbyBanner);
		v.addView(tb);
		v.setLayoutParams(new ViewGroup.LayoutParams(MATCH_PARENT, MATCH_PARENT));
		rootContainer = v;

		ViewCompat.setOnApplyWindowInsetsListener(v, (view, insets) -> {
			var bars = insets.getInsets(
					WindowInsetsCompat.Type.systemBars() | WindowInsetsCompat.Type.displayCutout());
			boolean changed = (bars.left != safeInsetLeft || bars.top != safeInsetTop
					|| bars.right != safeInsetRight || bars.bottom != safeInsetBottom);
			safeInsetLeft = bars.left;
			safeInsetTop = bars.top;
			safeInsetRight = bars.right;
			safeInsetBottom = bars.bottom;
			if (changed) {
				Log.i("[MIRROR][SURFACE][" + MODULE_VER + "] WindowInsets updated | L=" + safeInsetLeft
						+ ", T=" + safeInsetTop + ", R=" + safeInsetRight + ", B=" + safeInsetBottom);
				if (tb != null) {
					tb.reclampToSafeBounds();
				}
			}
			return insets;
		});

		v.addOnLayoutChangeListener((view, left, top, right, bottom, oldLeft, oldTop, oldRight, oldBottom) -> {
			int newW = right - left;
			int newH = bottom - top;
			int oldW = oldRight - oldLeft;
			int oldH = oldBottom - oldTop;
			if ((newW != oldW || newH != oldH) && newW > 0 && newH > 0 && tb != null) {
				tb.post(() -> {
					if (tb != null) {
						tb.reclampToSafeBounds();
						if (!awaitingExplicitTapToStart && !manualShutdownActive && isForeground) {
							tb.show();
						}
					}
				});
			}
		});

		setContentView(v);
		try {
			ViewCompat.requestApplyInsets(v);
		} catch (Throwable ignored) {}
	}

	@Override
	public void onDestroy() {
		Log.i("[MIRROR][LIFECYCLE] MirrorActivity.onDestroy");
		isForeground = false;
		if (activeInstance == this) activeInstance = null;
		mainHandler.removeCallbacks(handoffToFsRunnable);
		if (tb != null) tb.cancelAutoHide();
		SurfaceContainer oldSc = sc;
		sc = null;
		if (md != null) {
			if (oldSc != null) {
				md.releaseSurface(oldSc);
			}
			if (!MirrorServiceFS.isScreenResumed && MirrorServiceFS.sc == null) {
				MirrorDisplay.close();
			} else {
				md.release();
			}
			md = null;
		} else if (!MirrorServiceFS.isScreenResumed && MirrorServiceFS.sc == null
				&& MirrorDisplay.getActiveInstance() != null) {
			MirrorDisplay.close();
		}
		super.onDestroy();
	}

	@Override
	public void onResume() {
		super.onResume();
		mainHandler.removeCallbacks(handoffToFsRunnable);
		PermataApplication app = PermataApplication.get();
		boolean alreadyMirroring = (app != null) && app.isMirroringMode();

		if (manualShutdownActive) {
			long elapsed = uptimeMillis() - manualShutdownUptime;
			boolean recentMediaKey = KeyEventHandler.isRecentNonMirrorMediaKey(MEDIA_KEY_BLOCK_WINDOW_MS);
			if (alreadyMirroring || (pausedAfterManualShutdown && elapsed >= MANUAL_SHUTDOWN_COOLDOWN_MS && !recentMediaKey)) {
				clearManualShutdown();
				Log.i("[MIRROR][LIFECYCLE][" + MODULE_VER + "] MirrorActivity.onResume | clearing manual shutdown (alreadyMirroring="
						+ alreadyMirroring + ")");
			} else {
				Log.i("[MIRROR][DECISION][" + MODULE_VER + "] MirrorActivity.onResume skipped | reason=MANUAL_SHUTDOWN_ACTIVE");
				return;
			}
		}
		String blockReason = evaluateStartBlockReason();
		if (blockReason != null) {
			Log.w("[MIRROR][DECISION][" + MODULE_VER + "] MirrorActivity.onResume BLOCKED | reason=" + blockReason);
			updateStandbyBanner("ACTIVE_CAR_MEDIA_CONFIRM_REQUIRED".equals(blockReason));
			return;
		}
		updateStandbyBanner(false);
		isForeground = true;
		CarSmartRenderEngine.apply60FpsWindowPreference(c());
		Log.i("[MIRROR][LIFECYCLE][" + MODULE_VER + "] MirrorActivity.onResume | alreadyMirroring=" + alreadyMirroring);

		// Never re-hijack AUDIOFOCUS_GAIN during an active FS -> Split handoff; stealing focus
		// mid-playback causes Android to permanently duck the active mirrored app until next video.
		if (!alreadyMirroring) {
			PermataMediaService.requestFocusAndAnchor(this);
		}

		if (tb != null) {
			tb.updateFitFillIcon();
			tb.reclampToSafeBounds();
			tb.show();
		}
		if (md == null || md.isDestroyed()) md = MirrorDisplay.get();
		if (sc != null && md != null) md.setSurface(sc);
	}

	@Override
	public void onPause() {
		super.onPause();
		isForeground = false;
		PermataApplication app = PermataApplication.get();
		if (app == null || !app.isMirroringMode()) {
			userConfirmedStart = false;
			updateStandbyBanner(false);
		}
		if (manualShutdownActive) {
			pausedAfterManualShutdown = true;
		}
		Log.i("[MIRROR][LIFECYCLE] MirrorActivity.onPause | deferring FS handoff check (" + FS_HANDOFF_DELAY_MS + "ms)");
		mainHandler.removeCallbacks(handoffToFsRunnable);
		mainHandler.postDelayed(handoffToFsRunnable, FS_HANDOFF_DELAY_MS);
	}

	@Override
	public void surfaceCreated(@NonNull SurfaceHolder h) {
		var r = h.getSurfaceFrame();
		int dpi = getResources().getDisplayMetrics().densityDpi;
		CarSmartRenderEngine.apply60FpsSurfaceHint(h.getSurface());
		Log.i("[MIRROR][SURFACE][" + MODULE_VER + "] MirrorActivity.surfaceCreated (60fps) | size=" + r.width() + "x" + r.height() + ", dpi=" + dpi);
		sc = new SurfaceContainer(h.getSurface(), r.width(), r.height(), dpi);
		String blockReason = evaluateStartBlockReason();
		if (blockReason != null) {
			Log.w("[MIRROR][DECISION][" + MODULE_VER + "] MirrorActivity.surfaceCreated BLOCKED | reason=" + blockReason);
			updateStandbyBanner("ACTIVE_CAR_MEDIA_CONFIRM_REQUIRED".equals(blockReason));
			return;
		}
		updateStandbyBanner(false);

		if (md == null || md.isDestroyed()) md = MirrorDisplay.get();
		if (md != null) {
			md.setSurface(sc);
		}
	}

	@Override
	public void surfaceChanged(@NonNull SurfaceHolder h, int format, int width, int height) {
		int dpi = getResources().getDisplayMetrics().densityDpi;
		CarSmartRenderEngine.apply60FpsSurfaceHint(h.getSurface());
		Log.i("[MIRROR][SURFACE][" + MODULE_VER + "] MirrorActivity.surfaceChanged (60fps) | size=" + width + "x" + height + ", dpi=" + dpi);
		sc = new SurfaceContainer(h.getSurface(), width, height, dpi);
		String blockReason = evaluateStartBlockReason();
		if (blockReason != null) {
			updateStandbyBanner("ACTIVE_CAR_MEDIA_CONFIRM_REQUIRED".equals(blockReason));
			return;
		}
		updateStandbyBanner(false);

		if (md == null || md.isDestroyed()) md = MirrorDisplay.get();
		if (md != null) md.setSurface(sc);
		FrameLayout root = rootContainer;
		if (root != null) {
			try { ViewCompat.requestApplyInsets(root); } catch (Throwable ignored) {}
		}
		if (tb != null && !awaitingExplicitTapToStart) {
			tb.post(() -> {
				if (tb != null && !awaitingExplicitTapToStart) {
					tb.reclampToSafeBounds();
					tb.show();
				}
			});
		}
	}

	@Override
	public void surfaceDestroyed(@NonNull SurfaceHolder holder) {
		Log.i("[MIRROR][SURFACE] MirrorActivity.surfaceDestroyed");
		if (sc != null) {
			if (md != null) {
				md.releaseSurface(sc);
			}
			sc = null;
		}

		mainHandler.postDelayed(() -> {
			if (!isForeground && !PermataApplication.get().isConnectedToAuto()
					&& !MirrorServiceFS.isScreenResumed && MirrorServiceFS.sc == null) {
				Log.i("[MIRROR][DECISION] 5s Post-Destroy Check | autoConnected=false, fsSurface=null -> action=CLOSE_MIRROR");
				MirrorDisplay.close();
			}
		}, 5000);
	}

	static void onHomeButtonClick() {
		Log.i("[MIRROR][INPUT] Toolbar Button Pressed | button=HOME");
		var ctx = PermataApplication.get();
		if (ctx != null) {
			Intent intent = new Intent(ctx, LauncherActivity.class);
			intent.setFlags(FLAG_ACTIVITY_NEW_TASK | FLAG_ACTIVITY_CLEAR_TOP | FLAG_ACTIVITY_SINGLE_TOP);
			ctx.startActivity(intent);
		}
		disableAccelRotation();
	}

	static void onRecentButtonClick() {
		Log.i("[MIRROR][INPUT] Toolbar Button Pressed | button=RECENT");
		var d = EventDispatcher.get();
		if (d != null) {
			d.directRecent();
		}
		disableAccelRotation();
	}

	static void onBackButtonClick() {
		Log.i("[MIRROR][INPUT] Toolbar Button Pressed | button=BACK");
		if (!AccessibilityEventDispatcherService.dispatchUniversalBack()) {
			var d = EventDispatcher.get();
			if (d != null) d.directBack();
		}
		disableAccelRotation();
	}

	static void onExitButtonClick() {
		Log.i("[MIRROR][INPUT] Toolbar Button Pressed | button=SHUTDOWN");
		MirrorActivity.onManualShutdown();
		MirrorServiceFS.onManualShutdown();
		MirrorDisplay.close();

		var ctx = PermataApplication.get();
		if (ctx != null) {
			Intent shutdownIntent = new Intent(ctx, PermataMediaService.class);
			shutdownIntent.setAction(PermataMediaService.ACTION_FORCE_SHUTDOWN);
			ctx.startService(shutdownIntent);

			Intent goHome = new Intent(Intent.ACTION_MAIN);
			goHome.addCategory(Intent.CATEGORY_HOME);
			goHome.setFlags(FLAG_ACTIVITY_NEW_TASK | FLAG_ACTIVITY_CLEAR_TASK);
			ctx.startActivity(goHome);
		}
	}

	private final class ToolBar extends LinearLayout {
		private final ReschedulableTask delayedHide = new ReschedulableTask() {
			@Override
			protected void perform() {
				setVisibility(GONE);
			}
		};
		private final float moveTolerance;
		private final Animation animation;
		private int iconSize;
		private final int pad;

		private AppCompatImageView fitFillButton;

		private long downTime;
		private float downX, downY;
		private float initialX, initialY;
		private View downButton;
		private boolean moving;
		private boolean isPositioned = false;
		private boolean userDragged = false;

		public ToolBar(Context ctx) {
			super(ctx);
			pad = (int) toPx(ctx, 8);
			moveTolerance = toPx(ctx, 10);
			animation = AnimationUtils.loadAnimation(ctx, my.app.utils.R.anim.button_press);

			iconSize = (int) toPx(ctx, 48);

			setOrientation(HORIZONTAL);
			setLayoutParams(new FrameLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT));
			setElevation(toPx(ctx, 16));
			setTranslationZ(toPx(ctx, 16));

			var iconPad = iconSize / 4;

			var icons = new int[]{
					R.drawable.home,
					R.drawable.recent,
					R.drawable.back,
					R.drawable.fullscreen,
					R.drawable.shutdown
			};
			for (int i = 0; i < icons.length; i++) {
				var v = new AppCompatImageView(ctx);
				v.setId(icons[i]);
				if (icons[i] == R.drawable.fullscreen) {
					fitFillButton = v;
					v.setImageResource(MirrorDisplay.isFillMode(false) ? R.drawable.fullscreen_exit : R.drawable.fullscreen);
					v.setColorFilter(Color.WHITE);
				} else {
					v.setImageResource(icons[i]);
					if (icons[i] == R.drawable.recent || icons[i] == R.drawable.shutdown) {
						v.setColorFilter(Color.WHITE);
					}
				}

				v.setBackgroundResource(R.drawable.oval_bg);
				v.setPadding(iconPad, iconPad, iconPad, iconPad);
				var lp = new LinearLayout.LayoutParams(iconSize, iconSize);
				if (i > 0) lp.setMarginStart(pad);
				v.setLayoutParams(lp);
				v.setAdjustViewBounds(true);
				v.setScaleType(ImageView.ScaleType.FIT_CENTER);
				addView(v);
			}

			addOnLayoutChangeListener((v, left, top, right, bottom, oldLeft, oldTop, oldRight, oldBottom) ->
					reclampToSafeBounds());

			delayedHide.schedule(5000);
		}

		void cancelAutoHide() {
			delayedHide.cancel();
		}

		void reclampToSafeBounds() {
			if (!(getParent() instanceof View parent)) return;
			int pw = parent.getWidth();
			int ph = parent.getHeight();
			int w = getWidth() > 0 ? getWidth() : getMeasuredWidth();
			int h = getHeight() > 0 ? getHeight() : getMeasuredHeight();
			if (pw <= 0 || ph <= 0 || w <= 0 || h <= 0) return;

			float minX = safeInsetLeft + pad;
			float maxX = Math.max(minX, pw - safeInsetRight - pad - w);
			float minY = safeInsetTop + pad;
			float maxY = Math.max(minY, ph - safeInsetBottom - pad - h);

			if (!isPositioned || !userDragged) {
				setX(maxX);
				setY(minY);
				isPositioned = true;
			} else {
				setX(Math.max(minX, Math.min(maxX, getX())));
				setY(Math.max(minY, Math.min(maxY, getY())));
			}
		}

		void updateFitFillIcon() {
			if (fitFillButton != null) {
				fitFillButton.setImageResource(
						MirrorDisplay.isFillMode(false) ? R.drawable.fullscreen_exit : R.drawable.fullscreen
				);
			}
		}

		void show() {
			setAlpha(1f);
			setVisibility(VISIBLE);
			reclampToSafeBounds();
			invalidate();
			delayedHide.schedule(5000);
		}

		@SuppressLint("ClickableViewAccessibility")
		@Override
		public boolean onTouchEvent(MotionEvent e) {
			show();
			switch (e.getActionMasked()) {
				case MotionEvent.ACTION_DOWN -> {
					downTime = uptimeMillis();
					downX = e.getRawX();
					downY = e.getRawY();
					initialX = getX();
					initialY = getY();
					moving = false;

					int btnIndex = getButtonAt(e.getX(), e.getY());
					if (btnIndex >= 0 && btnIndex < getChildCount()) {
						downButton = getChildAt(btnIndex);
						downButton.startAnimation(animation);
					} else {
						downButton = null;
					}
					return true;
				}
				case MotionEvent.ACTION_MOVE -> {
					float deltaX = e.getRawX() - downX;
					float deltaY = e.getRawY() - downY;

					if (!moving && (Math.abs(deltaX) >= moveTolerance || Math.abs(deltaY) >= moveTolerance)) {
						moving = true;
						userDragged = true;
						Log.i("[MIRROR][INPUT] Toolbar Drag Started | startX=" + (int) initialX + ", startY=" + (int) initialY);
						if (downButton != null) {
							downButton.clearAnimation();
							downButton = null;
						}
					}

					if (moving && getParent() instanceof View parent) {
						int w = getWidth();
						int h = getHeight();
						int pw = parent.getWidth();
						int ph = parent.getHeight();

						float minX = safeInsetLeft + pad;
						float maxX = Math.max(minX, pw - safeInsetRight - pad - w);
						float minY = safeInsetTop + pad;
						float maxY = Math.max(minY, ph - safeInsetBottom - pad - h);
						var newX = Math.max(minX, Math.min(maxX, initialX + deltaX));
						var newY = Math.max(minY, Math.min(maxY, initialY + deltaY));
						setX(newX);
						setY(newY);
					}
					return true;
				}
				case MotionEvent.ACTION_UP -> {
					if (moving) {
						moving = false;
						Log.i("[MIRROR][INPUT] Toolbar Drag Ended | endX=" + (int) getX() + ", endY=" + (int) getY());
						return true;
					}

					if (downButton != null) {
						downButton.clearAnimation();
						if ((uptimeMillis() - downTime) < 500) {
							handleClick(downButton.getId());
						}
					}
					return true;
				}
				case MotionEvent.ACTION_CANCEL -> {
					moving = false;
					if (downButton != null) {
						downButton.clearAnimation();
						downButton = null;
					}
					return true;
				}
				default -> {
					return super.onTouchEvent(e);
				}
			}
		}

		private int getButtonAt(float localX, float localY) {
			for (int i = 0; i < getChildCount(); i++) {
				View child = getChildAt(i);
				if (localX >= child.getLeft() && localX <= child.getRight() &&
						localY >= child.getTop() && localY <= child.getBottom()) {
					return i;
				}
			}
			return -1;
		}

		private void handleClick(int viewId) {
			if (viewId == R.drawable.home) onHomeButtonClick();
			else if (viewId == R.drawable.recent) onRecentButtonClick();
			else if (viewId == R.drawable.back) onBackButtonClick();
			else if (viewId == R.drawable.fullscreen) {
				boolean nowFill = MirrorDisplay.toggleFillMode(false);
				Log.i("[MIRROR][INPUT] Toolbar Button Pressed | button=FIT_FILL, fillMode=" + nowFill);
				updateFitFillIcon();
			} else if (viewId == R.drawable.shutdown) onExitButtonClick();
		}
	}
}