package my.app.permata.addon.web;
// [PERMATA_VER] PCC-v3.2 | 2026-12-13 | Wake status/control bar alongside FloatingButton on HTML5 fullscreen tap

import static android.content.pm.PackageManager.PERMISSION_GRANTED;
import static android.view.MotionEvent.ACTION_DOWN;
import static android.view.View.GONE;
import static android.view.View.VISIBLE;
import static android.view.ViewGroup.LayoutParams.MATCH_PARENT;
import static my.app.utils.async.Completed.completedVoid;
import static my.app.utils.ui.activity.ActivityListener.FRAGMENT_CONTENT_CHANGED;

import android.Manifest;
import android.content.Context;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewParent;
import android.webkit.ConsoleMessage;
import android.webkit.GeolocationPermissions;
import android.webkit.JsPromptResult;
import android.webkit.JsResult;
import android.webkit.PermissionRequest;
import android.webkit.WebChromeClient;
import android.webkit.WebView;
import android.widget.EditText;
import android.widget.FrameLayout;

import androidx.annotation.Nullable;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import my.app.permata.BuildConfig;
import my.app.permata.ui.activity.CarSmartRenderEngine;
import my.app.permata.ui.activity.MainActivityDelegate;
import my.app.permata.ui.view.BodyLayout;
import my.app.utils.app.App;
import my.app.utils.async.FutureSupplier;
import my.app.utils.async.Promise;
import my.app.utils.log.Log;
import my.app.utils.ui.activity.ActivityDelegate;
import my.app.utils.ui.view.FloatingButton;

/**
 * @author sklchan77
 */
public class PermataChromeClient extends WebChromeClient {
	public static final String MODULE_VER = "PCC-v3.2";
	private final PermataWebView web;
	private final ViewGroup fullScreenView;
	private View customView;
	private CustomViewCallback customViewCallback;
	private Promise<Void> fullScreenReq;
	private long touchStamp;

	public PermataChromeClient(PermataWebView web, ViewGroup fullScreenView) {
		this.web = web;
		this.fullScreenView = fullScreenView;
	}

	public PermataWebView getWebView() {
		return web;
	}

	@Nullable
	private MainActivityDelegate peekDelegate(@Nullable Context ctx) {
		if (ctx == null) return null;
		FutureSupplier<MainActivityDelegate> f = MainActivityDelegate.getActivityDelegate(ctx);
		return (f.isDone() && !f.isFailed()) ? f.peek() : null;
	}

	@Override
	public boolean onJsAlert(WebView view, String url, String message, JsResult result) {
		Context ctx = view.getContext();
		ActivityDelegate.get(ctx).createDialogBuilder(ctx)
				.setTitle(android.R.drawable.ic_dialog_alert, android.R.string.dialog_alert_title)
				.setMessage(message)
				.setPositiveButton(android.R.string.ok, (d, w) -> result.confirm())
				.show();
		return true;
	}

	@Override
	public boolean onJsConfirm(WebView view, String url, String message, JsResult result) {
		Context ctx = view.getContext();
		ActivityDelegate.get(ctx).createDialogBuilder(ctx)
				.setMessage(message)
				.setNegativeButton(android.R.string.cancel, (d, w) -> result.cancel())
				.setPositiveButton(android.R.string.ok, (d, w) -> result.confirm())
				.show();
		return true;
	}

	@Override
	public boolean onJsPrompt(WebView view, String url, String message, String defaultValue, JsPromptResult result) {
		Context ctx = view.getContext();
		ActivityDelegate a = ActivityDelegate.get(ctx);
		EditText text = a.createEditText(ctx);
		text.setSingleLine();
		text.setText(defaultValue);
		a.createDialogBuilder(ctx)
				.setTitle(message).setView(text)
				.setNegativeButton(android.R.string.cancel, (d, i) -> result.cancel())
				.setPositiveButton(android.R.string.ok, (d, i) -> result.confirm(text.getText().toString())).show();
		return true;
	}

	@Override
	public boolean onJsBeforeUnload(WebView view, String url, String message, JsResult result) {
		return onJsConfirm(view, url, message, result);
	}

	@Override
	public void onShowCustomView(View view, CustomViewCallback callback) {
		// Reject late fullscreen callbacks if the hosting WebView/fragment is already hidden or detached
		if (!web.isAttachedToWindow() || !web.isShown()) {
			Log.w("[WEB][DECISION][" + MODULE_VER + "] Ignored onShowCustomView while WebView hidden/detached");
			if (fullScreenReq != null) {
				Promise<Void> req = fullScreenReq;
				fullScreenReq = null;
				req.cancel();
			}
			try {
				callback.onCustomViewHidden();
			} catch (Exception ignored) {}
			return;
		}

		if (customView != null) {
			onHideCustomView();
		}

		if (view instanceof ViewGroup g) {
			View focus = g.getFocusedChild();

			if (focus != null) {
				focus.setOnTouchListener(this::onTouchEvent);
			} else {
				for (int i = 0, n = g.getChildCount(); i < n; i++) {
					g.getChildAt(i).setOnTouchListener(this::onTouchEvent);
				}
			}
		}

		customView = view;
		customViewCallback = callback;
		web.setWebRendererPriority(true);
		CarSmartRenderEngine.get().notifyUserInteraction("web_fs_enter");
		CarSmartRenderEngine.get().setVideoPlaybackActive(true, "web_fullscreen");
		addCustomView(view);
		MainActivityDelegate a = peekDelegate(view.getContext());
		if (a == null) a = peekDelegate(web.getContext());
		if (a != null) setFullScreen(a, true);

		if (fullScreenReq != null) {
			Promise<Void> req = fullScreenReq;
			fullScreenReq = null;
			req.complete(null);
		}

		if (a != null) a.fireBroadcastEvent(FRAGMENT_CONTENT_CHANGED);
	}

	@Override
	public void onHideCustomView() {
		if (customViewCallback == null && customView == null) return;
		touchStamp = 0;
		View cv = customView;
		CustomViewCallback cb = customViewCallback;
		customView = null;
		customViewCallback = null;

		MainActivityDelegate a = peekDelegate(cv != null ? cv.getContext() : web.getContext());
		if (a == null) a = peekDelegate(web.getContext());
		if (cv != null) removeCustomView(cv);
		else if (fullScreenView != null) fullScreenView.setVisibility(GONE);
		getWebView().setVisibility(VISIBLE);
		getWebView().requestLayout();
		getWebView().invalidate();
		CarSmartRenderEngine.get().setVideoPlaybackActive(false, "web_fullscreen");
		if (a != null) setFullScreen(a, false);
		if (cb != null) {
			try {
				cb.onCustomViewHidden();
			} catch (Exception ignored) {}
		}

		if (fullScreenReq != null) {
			Promise<Void> req = fullScreenReq;
			fullScreenReq = null;
			req.complete(null);
		}

		if (a != null) a.fireBroadcastEvent(FRAGMENT_CONTENT_CHANGED);
	}

	/**
	 * Synchronously tears down any HTML5 fullscreen overlay and restores non-video UI state,
	 * even if a subclass overrides exitFullScreen() with an asynchronous JS call.
	 */
	public void forceExitFullScreen() {
		if (fullScreenReq != null) {
			Promise<Void> req = fullScreenReq;
			fullScreenReq = null;
			req.cancel();
		}
		if (customViewCallback != null || customView != null) {
			onHideCustomView();
		}
		ViewGroup fs = getFullScreenView();
		if (fs != null) {
			if (customView != null) {
				fs.removeView(customView);
				customView = null;
			}
			if (fs.getVisibility() != GONE) {
				fs.setVisibility(GONE);
			}
		}
		if (web.getVisibility() != VISIBLE) {
			web.setVisibility(VISIBLE);
		}
		MainActivityDelegate a = peekDelegate(web.getContext());
		if (a != null && a.isVideoMode()) {
			BodyLayout body = a.getBody();
			if (body == null || (!body.isVideoMode() && !body.isBothMode())) {
				setFullScreen(a, false);
			}
		}
	}

	public boolean isFullScreen() {
		return customView != null;
	}

	public ViewGroup getFullScreenView() {
		return fullScreenView;
	}

	protected void addCustomView(View view) {
		ViewGroup fs = getFullScreenView();
		if (fs == null) return;
		if (view.getParent() instanceof ViewGroup oldParent) {
			oldParent.removeView(view);
		}
		fs.addView(view, new ViewGroup.LayoutParams(MATCH_PARENT, MATCH_PARENT));
		fs.setVisibility(VISIBLE);
		fs.bringToFront();
		fs.requestLayout();
		fs.post(() -> {
			if (customView != view || !fs.isAttachedToWindow()) return;
			if (view.getWidth() > 0 && view.getHeight() > 0) return;
			ViewParent parent = fs.getParent();
			if (parent instanceof View pv && pv.getWidth() > 0 && pv.getHeight() > 0) {
				Log.w("[WEB][UI_DIAG][" + MODULE_VER + "] Fullscreen customView stayed 0x0 -> forcing direct measure/layout ("
						+ pv.getWidth() + "x" + pv.getHeight() + ")");
				int wSpec = View.MeasureSpec.makeMeasureSpec(pv.getWidth(), View.MeasureSpec.EXACTLY);
				int hSpec = View.MeasureSpec.makeMeasureSpec(pv.getHeight(), View.MeasureSpec.EXACTLY);
				fs.forceLayout();
				fs.measure(wSpec, hSpec);
				fs.layout(0, 0, pv.getWidth(), pv.getHeight());
				fs.invalidate();
			}
		});
	}

	protected void removeCustomView(View view) {
		ViewGroup fs = getFullScreenView();
		if (fs == null) return;
		if (view != null) fs.removeView(view);
		fs.setVisibility(GONE);
	}

	protected void setFullScreen(MainActivityDelegate a, boolean fullScreen) {
		a.setVideoMode(fullScreen, null);
		FloatingButton fb = a.getFloatingButton();
		if (fb != null) fb.setVisibility(fullScreen ? GONE : VISIBLE);
	}

	public boolean canEnterFullScreen() {
		return true;
	}

	@SuppressWarnings("UnusedReturnValue")
	public FutureSupplier<Void> enterFullScreen() {
		if (isFullScreen() || !web.isAttachedToWindow() || !web.isShown()) return completedVoid();

		Promise<Void> req;

		if (fullScreenReq != null) {
			req = fullScreenReq;
			fullScreenReq = null;
			req.cancel();
		}

		fullScreenReq = req = new Promise<>();

		if (!web.requestFullScreen()) {
			onShowCustomView(new FrameLayout(web.getContext()), () -> {
			});
		}

		return req;
	}

	public FutureSupplier<Void> exitFullScreen() {
		if (!isFullScreen()) return completedVoid();
		Promise<Void> req;

		if (fullScreenReq != null) {
			req = fullScreenReq;
			fullScreenReq = null;
			req.cancel();
		}

		fullScreenReq = req = new Promise<>();
		onHideCustomView();
		return req;
	}

	protected boolean onTouchEvent(View v, MotionEvent event) {
		if (!isFullScreen() || (event.getAction() != ACTION_DOWN)) return false;

		CarSmartRenderEngine.get().notifyUserInteraction("web_fs_touch");
		MainActivityDelegate a = peekDelegate(v.getContext());
		if (a == null) return false;
		FloatingButton fb = a.getFloatingButton();
		long st = touchStamp = System.currentTimeMillis();

		if (fb != null) fb.setVisibility(VISIBLE);
		a.setBarsHidden(false);
		if (a.getControlPanel() != null) {
			a.getControlPanel().onTouch(v);
		}
		App.get().getHandler().postDelayed(() -> {
			if (st == touchStamp && isFullScreen()) {
				if (fb != null) fb.setVisibility(GONE);
				a.setBarsHidden(true);
			}
		}, 3500);

		return false;
	}

	@Override
	public void onGeolocationPermissionsHidePrompt() {
		onGeolocationPermissionsShowPrompt(null, null);
	}

	@Override
	public void onGeolocationPermissionsShowPrompt(String origin, GeolocationPermissions.Callback cb) {
		FutureSupplier<int[]> perm = ActivityDelegate.get(getWebView().getContext()).getAppActivity()
				.checkPermissions(Manifest.permission.ACCESS_COARSE_LOCATION, Manifest.permission.ACCESS_FINE_LOCATION);
		if (cb != null) {
			perm.onCompletion((p, f) -> {
				if (f != null) {
					Log.e(f);
					cb.invoke(origin, false, false);
					return;
				}

				boolean ok = (p.length == 2) && ((p[0] == PERMISSION_GRANTED) || (p[1] == PERMISSION_GRANTED));
				cb.invoke(origin, ok, true);
			});
		}
	}

	@Override
	public void onPermissionRequest(PermissionRequest request) {
		Log.d("Permissions requested: ", Arrays.toString(request.getResources()));
		Map<String, String> perms = new HashMap<>();
		String[] resources = request.getResources();

		for (String p : resources) {
			switch (p) {
				case PermissionRequest.RESOURCE_AUDIO_CAPTURE ->
						perms.put(Manifest.permission.RECORD_AUDIO, p);
				case PermissionRequest.RESOURCE_VIDEO_CAPTURE -> perms.put(Manifest.permission.CAMERA, p);
				case PermissionRequest.RESOURCE_PROTECTED_MEDIA_ID -> {
					request.grant(resources);
					return;
				}
			}
		}

		if (perms.isEmpty()) {
			Log.d("No permissions granted");
			request.deny();
			return;
		}

		MainActivityDelegate a = peekDelegate(getWebView().getContext());
		if (a == null) {
			request.deny();
			return;
		}

		if (BuildConfig.AUTO && a.isCarActivityNotMirror()) {
			// Activity.checkPermissions() is not supported by AA
			Log.d("Granted permissions: ", perms.values());
			request.grant(perms.values().toArray(new String[0]));
			return;
		}

		String[] keys = perms.keySet().toArray(new String[0]);
		FutureSupplier<int[]> perm = a.getAppActivity().checkPermissions(keys);
		perm.onCompletion((r, err) -> {
			if (err != null) {
				Log.e(err, "Permission request failed");
				request.deny();
			} else {
				List<String> granted = new ArrayList<>(r.length);

				for (int i = 0; i < r.length; i++) {
					if (r[i] == PERMISSION_GRANTED) granted.add(perms.get(keys[i]));
				}

				if (granted.isEmpty()) {
					Log.d("No permissions granted");
					request.deny();
				} else {
					Log.d("Granted permissions: ", granted);
					request.grant(granted.toArray(new String[0]));
				}
			}
		});
	}

	@Override
	public boolean onConsoleMessage(ConsoleMessage m) {
		Log.d("[JS:", m.lineNumber(), "] ", m.message());
		return true;
	}
}