package my.app.permata.addon.web;
// [PERMATA_VER] WBF-v5.44 | 2026-12-27 | Add TikTok standalone /video/ steering PREV/NEXT fail-safe return to /foryou + keep exact-resume alive across TikTok @handle URL resolution

import static android.os.Build.*;
import static my.app.permata.addon.web.PermataWebClient.isYoutubeUri;
import static my.app.permata.util.Utils.dynCtx;
import static my.app.utils.ui.activity.ActivityListener.FRAGMENT_CONTENT_CHANGED;

import android.content.Context;
import android.content.res.Configuration;
import android.content.res.Resources;
import android.media.AudioAttributes;
import android.media.AudioFocusRequest;
import android.media.AudioManager;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.LocaleList;
import android.os.Looper;
import android.os.SystemClock;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.webkit.JavascriptInterface;
import android.webkit.WebView;
import android.widget.EditText;
import android.widget.ImageView;
import android.widget.LinearLayout;

import androidx.annotation.Keep;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import android.content.res.ColorStateList;

import androidx.appcompat.widget.AppCompatImageView;
import androidx.appcompat.widget.LinearLayoutCompat;
import androidx.constraintlayout.widget.ConstraintLayout;
import androidx.core.content.res.ResourcesCompat;

import java.io.UnsupportedEncodingException;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import org.json.JSONObject;
import java.util.Map;
import java.lang.ref.WeakReference;
import java.util.concurrent.atomic.AtomicBoolean;

import my.app.permata.BuildConfig;
import my.app.permata.PermataApplication;
import my.app.permata.addon.AddonManager;
import my.app.permata.media.service.PermataMediaService;
import my.app.permata.addon.web.yt.YoutubeFragment;
import my.app.permata.ui.activity.CarSmartRenderEngine;
import my.app.permata.ui.activity.MainActivityDelegate;
import my.app.permata.ui.activity.MainActivityListener;
import my.app.permata.ui.activity.MainActivityPrefs;
import my.app.permata.ui.activity.VoiceCommand;
import my.app.permata.ui.fragment.MainActivityFragment;
import my.app.permata.ui.view.BodyLayout;
import my.app.utils.function.BooleanConsumer;
import my.app.utils.function.Supplier;
import my.app.utils.log.Log;
import my.app.utils.pref.BasicPreferenceStore;
import my.app.utils.pref.PreferenceSet;
import my.app.utils.pref.PreferenceStore;
import my.app.utils.ui.UiUtils;
import my.app.utils.ui.fragment.ActivityFragment;
import my.app.utils.ui.menu.OverlayMenu;
import my.app.utils.ui.menu.OverlayMenuItem;
import my.app.utils.ui.view.ToolBarView;

/**
 * Option #3 Hybrid Dual-WebView Browser Fragment:
 * - Dedicated cockpitWebView permanently locked to https://permata.local/index.html
 *   stays resident in RAM (0 ms instant resume, zero reload) while external websites
 *   (Douyin, TikTok, Google, bookmarks) load in browserWebView.
 * - App-scoped CockpitTelemetryEngine keeps 1 Hz GPS & 3-stage Trip Logging active
 *   across Web, YouTube, IPTV, Favorites, Folders, and Playlists.
 *
 * @author sklchan77
 */
@Keep
@SuppressWarnings("unused")
public class WebBrowserFragment extends MainActivityFragment
		implements OverlayMenu.SelectionHandler, MainActivityListener, CarSmartRenderEngine.MemoryPressureListener {
	public static final String MODULE_VER = "WBF-v5.44";
	private static final int MENU_ID_STANDBY_HOME = View.generateViewId();
	private static final int MENU_ID_RESUME_WEB = View.generateViewId();
	private static final int MENU_ID_EXIT_CINEMA_FS = View.generateViewId();
	private static final int URL_BAR_HOME_BTN_ID = View.generateViewId();
	private boolean fullScreenOnResume;
	@Nullable
	private String pendingUrl;

	private static volatile WeakReference<PermataWebView> activeBrowserWebViewRef;
	private static volatile WeakReference<WebBrowserFragment> activeBrowserFragmentRef;
	private static volatile WeakReference<PermataWebView> activeYoutubeWebViewRef;
	private static volatile String activeBrowserUrl;
	@Nullable private static volatile String pendingColdExternalUrl;
	@Nullable private static volatile ExactResumeSession activeExactResumeSession;
	private static volatile long justReturnedToMainFeedUptimeMs = 0L;

	private static final class ExactResumeSession {
		@NonNull final String canonicalUrl;
		@NonNull final String mainFeedUrl;
		@NonNull final String platform;
		final long seekMs;
		final long durationMs;
		final boolean standaloneReturnToFeed;
		final long armedUptimeMs;
		volatile boolean seekConsumed;

		ExactResumeSession(@NonNull String canonicalUrl, @NonNull String mainFeedUrl,
						   @NonNull String platform, long seekMs, long durationMs,
						   boolean standaloneReturnToFeed) {
			this.canonicalUrl = canonicalUrl;
			this.mainFeedUrl = mainFeedUrl;
			this.platform = platform;
			this.seekMs = Math.max(0L, seekMs);
			this.durationMs = durationMs;
			this.standaloneReturnToFeed = standaloneReturnToFeed;
			this.armedUptimeMs = SystemClock.uptimeMillis();
		}
	}
	@Nullable private Runnable bgWakeSleepRunnable;

	@Nullable
	private PermataWebView cockpitWebView;
	@Nullable
	private StandbyBridge cockpitBridge;
	private static final long COCKPIT_HEARTBEAT_TIMEOUT_MS = 1500L;
	private static final long COCKPIT_HEAL_COOLDOWN_MS = 15_000L;
	private static final long BG_BROWSER_IDLE_DEMOTE_MS = 60_000L;
	private static final long MEM_HYGIENE_L1_COOLDOWN_MS = 15_000L;
	private static final long MEM_HYGIENE_L2_COOLDOWN_MS = 8_000L;
	@Nullable private Runnable bgBrowserIdleDemoteRunnable;
	private long lastMemHygieneL1Ms;
	private long lastMemHygieneL2Ms;
	private boolean memListenerRegistered;
	private final Handler mainHandler = new Handler(Looper.getMainLooper());
	private boolean showingCockpit;
	private boolean cockpitWebViewPaused;
	private int cockpitStateGen;
	private int browserResumeGen;
	private int browserUrlLoadGen;
	private volatile boolean pendingDeferredUrlLoad;
	private long lastCockpitHealMs;
	private boolean browserHasLoadedUrl;
	private boolean webCinemaBarsHidden;
	private long lastWebCinemaExitMs;
	@Nullable private AudioFocusRequest gestureAudioFlushRequest;
	@Nullable private AudioManager.OnAudioFocusChangeListener gestureLegacyFlushListener;
	@Nullable private Runnable gestureAudioFlushAbandonRunnable;
	private int gestureAudioFlushSeq;

	// State for restoring URL bar constraints & watching ToolBarView rebuilds
	private boolean urlBarHomeSavedConstraints;
	private int savedUrlAnchorId = View.NO_ID;
	private int savedUrlWidth = ViewGroup.LayoutParams.WRAP_CONTENT;
	private int savedUrlStartToStart = ConstraintLayout.LayoutParams.UNSET;
	private int savedUrlStartToEnd = ConstraintLayout.LayoutParams.UNSET;
	private int savedUrlLeftToLeft = ConstraintLayout.LayoutParams.UNSET;
	private int savedUrlLeftToRight = ConstraintLayout.LayoutParams.UNSET;
	@Nullable
	private ToolBarView watchedToolBar;
	private final View.OnLayoutChangeListener toolBarLayoutListener =
			(v, left, top, right, bottom, oldLeft, oldTop, oldRight, oldBottom) -> {
				if (this instanceof YoutubeFragment) return;
				if (showingCockpit && !isHidden() && isAdded() && v instanceof ToolBarView tb) {
					MainActivityDelegate del = MainActivityDelegate.getActivityDelegate(v.getContext()).peek();
					if (del != null && del.isCockpitFullScreen() && tb.getVisibility() != View.GONE) {
						tb.setVisibility(View.GONE);
					}
					return;
				}
				if (!showingCockpit && !isHidden() && isAdded() && v instanceof ToolBarView tb) {
					if (webCinemaBarsHidden) {
						MainActivityDelegate del = MainActivityDelegate.getActivityDelegate(v.getContext()).peek();
						if (del != null && del.isWebCinemaFullScreen() && tb.getVisibility() != View.GONE) {
							tb.setVisibility(View.GONE);
						}
						return;
					}
					if (tb.findViewById(URL_BAR_HOME_BTN_ID) == null && tb.getChildCount() > 0) {
						tb.post(() -> {
							if (!showingCockpit && !isHidden() && isAdded()
									&& tb.findViewById(URL_BAR_HOME_BTN_ID) == null) {
								attachUrlBarHomeButton(tb);
							}
						});
					}
				}
			};

	@Override
	public int getFragmentId() {
		return my.app.permata.R.id.web_browser_fragment;
	}

	@Nullable
	@Override
	public View onCreateView(@NonNull LayoutInflater inflater, @Nullable ViewGroup container,
													 @Nullable Bundle savedInstanceState) {
		dynCtx(requireContext());
		View v = inflater.inflate(R.layout.browser, container, false);
		reapplySavedLocaleAfterWebView(requireContext());
		return v;
	}

	@SuppressWarnings("deprecation")
	private static void reapplySavedLocaleAfterWebView(@NonNull Context ctx) {
		try {
			PreferenceStore ps = PermataApplication.get().getPreferenceStore();
			if (!ps.hasPref(MainActivityPrefs.LOCALE)) return;
			Locale loc = MainActivityPrefs.Lang.get(ps.getIntPref(MainActivityPrefs.LOCALE)).locale;
			if (loc == null) return;
			applyLocaleToResources(PermataApplication.get().getResources(), loc);
			applyLocaleToResources(ctx.getResources(), loc);
		} catch (Exception ex) {
			Log.w(ex, "Failed to re-apply locale after WebView initialization");
		}
	}

	@SuppressWarnings("deprecation")
	private static void applyLocaleToResources(@NonNull Resources res, @NonNull Locale loc) {
		Locale.setDefault(loc);
		Configuration cfg = new Configuration(res.getConfiguration());
		if (VERSION.SDK_INT >= VERSION_CODES.N) {
			LocaleList list = new LocaleList(loc);
			LocaleList.setDefault(list);
			cfg.setLocales(list);
		} else {
			cfg.setLocale(loc);
		}
		cfg.setLayoutDirection(loc);
		res.updateConfiguration(cfg, res.getDisplayMetrics());
	}

	@Override
	public void onViewCreated(@NonNull View view, @Nullable Bundle savedInstanceState) {
		WebBrowserAddon addon = getAddon();
		if (addon == null) return;

		Context ctx = view.getContext();
		PermataWebView browserWv = view.findViewById(R.id.browserWebView);
		ViewGroup fullScreenView = view.findViewById(R.id.browserFullScreenView);

		browserWv.addJavascriptInterface(new UniversalMediaBridge(ctx, browserWv), "AndroidMediaBridge");
		browserWv.addJavascriptInterface(new WebResumeBridge(ctx.getApplicationContext(), browserWv), "PermataResumeBridge");

		boolean isYoutube = (this instanceof YoutubeFragment);
		if (!isYoutube) {
			PermataWebClient.attachDocumentStartCarCodecGuard(browserWv);
		}
		PermataWebClient browserClient = new PermataWebClient();
		PermataChromeClient browserChrome = new PermataChromeClient(browserWv, fullScreenView);
		browserWv.init(addon, browserClient, browserChrome);

		if (!isYoutube) {
			activeBrowserWebViewRef = new WeakReference<>(browserWv);
			activeBrowserFragmentRef = new WeakReference<>(this);
			// Dual-WebView Layer: create dedicated live Cockpit WebView beside browserWebView
			PermataWebView cWv = new PermataWebView(ctx, null);
			ViewGroup parent = (browserWv.getParent() instanceof ViewGroup vg) ? vg : null;
			if (parent != null) {
				int idx = parent.indexOfChild(browserWv);
				ViewGroup.LayoutParams lp = browserWv.getLayoutParams();
				ViewGroup.LayoutParams copyLp = (lp != null)
						? new ViewGroup.LayoutParams(lp)
						: new ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT);
				parent.addView(cWv, Math.max(0, idx), copyLp);
			}

			StandbyBridge bridge = new StandbyBridge(ctx, cWv, this);
			cWv.setStandbyBridge(bridge);
			cWv.addJavascriptInterface(bridge, StandbyBridge.JS_NAME);
			cWv.init(addon, new PermataWebClient(), new PermataChromeClient(cWv, fullScreenView));

			this.cockpitWebView = cWv;
			this.cockpitBridge = bridge;
			this.cockpitWebViewPaused = false;

			String queuedExternal = pendingColdExternalUrl;
			if (queuedExternal != null && !queuedExternal.trim().isEmpty()) {
				pendingColdExternalUrl = null;
				pendingUrl = queuedExternal;
			}

			boolean carAutoStartCockpit = false;
			if (pendingUrl == null && cWv.isCar() && MainActivityPrefs.get().getCockpitAutoStartAaPref()) {
				MainActivityDelegate del = MainActivityDelegate.getActivityDelegate(ctx).peek();
				if (del == null || del.consumePendingCockpitAutoStart()) {
					carAutoStartCockpit = true;
					bridge.activateCarAutoStartFullScreen();
					if (del == null) {
						MainActivityDelegate.getActivityDelegate(ctx)
								.onSuccess(MainActivityDelegate::consumePendingCockpitAutoStart);
					}
				}
			}

			bridge.onUrlUpdated(StandbyBridge.STANDBY_URL);
			cWv.loadUrl(StandbyBridge.STANDBY_URL);

			String initialExternalUrl = null;
			if (pendingUrl != null) {
				if (!StandbyBridge.isStandbyUrl(pendingUrl)) {
					initialExternalUrl = pendingUrl;
				}
				pendingUrl = null;
			} else if (!carAutoStartCockpit && addon.isStartLastUrl()) {
				String last = addon.getLastUrl();
				if (last != null && !last.trim().isEmpty() && !StandbyBridge.isStandbyUrl(last)) {
					initialExternalUrl = last;
				}
			}

			if (initialExternalUrl != null) {
				showBrowserLayer(initialExternalUrl);
			} else {
				showCockpitLayer();
			}
		} else {
			activeYoutubeWebViewRef = new WeakReference<>(browserWv);
			showingCockpit = false;
			browserHasLoadedUrl = true;
			browserWv.loadUrl(addon.getLastUrl());
		}

		if (!(this instanceof YoutubeFragment) && browserWv.isCar()) {
			CarSmartRenderEngine.get().addMemoryPressureListener(this);
			memListenerRegistered = true;
		}

		MainActivityDelegate.getActivityDelegate(ctx).onSuccess(this::registerListeners);
	}

	private void verifyCockpitResponsive(@NonNull PermataWebView cWv, int expectedGen) {
		if (!cWv.isAttachedToWindow()) return;
		final AtomicBoolean responded = new AtomicBoolean(false);
		Runnable timeout = () -> {
			if (!responded.compareAndSet(false, true)) return;
			if (cockpitStateGen != expectedGen || this.cockpitWebView != cWv
					|| !showingCockpit || isHidden() || !cWv.isAttachedToWindow()) {
				return;
			}
			long now = SystemClock.uptimeMillis();
			if ((now - lastCockpitHealMs) < COCKPIT_HEAL_COOLDOWN_MS) return;
			lastCockpitHealMs = now;
			Log.w("WebBrowserFragment: Cockpit PermataWebView unresponsive (>1.5s) -> auto-recovering via reload");
			cWv.stopLoading();
			cWv.loadUrl(StandbyBridge.STANDBY_URL);
		};
		mainHandler.postDelayed(timeout, COCKPIT_HEARTBEAT_TIMEOUT_MS);
		try {
			cWv.evaluateJavascript("'ALIVE'", value -> {
				if (responded.compareAndSet(false, true)) {
					mainHandler.removeCallbacks(timeout);
				}
			});
		} catch (Exception ex) {
			if (responded.compareAndSet(false, true)) {
				mainHandler.removeCallbacks(timeout);
			}
		}
	}

	private void kickCockpitSurfaceRepaint(@NonNull PermataWebView cWv, int expectedGen, boolean nudgeDom) {
		if (cockpitStateGen != expectedGen || this.cockpitWebView != cWv
				|| !showingCockpit || isHidden() || !cWv.isAttachedToWindow()) {
			return;
		}
		if (cWv.getVisibility() != View.VISIBLE) cWv.setVisibility(View.VISIBLE);
		cWv.invalidate();
		cWv.postInvalidateOnAnimation();
		if (cWv.getParent() instanceof View parentView) {
			parentView.invalidate();
		}
		if (nudgeDom) {
			try {
				cWv.evaluateJavascript(
						"(function(){try{var r=document.documentElement;if(r){r.style.contentVisibility='';if(document.body)document.body.style.contentVisibility='';r.style.opacity='0.999';void r.offsetHeight;requestAnimationFrame(function(){r.style.opacity='';});}}catch(e){}})();",
						null);
			} catch (Exception ignored) {}
		}
	}

	private void resumeCockpitWebView(@NonNull PermataWebView cWv) {
		final int gen = ++cockpitStateGen;
		if (cWv.getVisibility() != View.VISIBLE) cWv.setVisibility(View.VISIBLE);
		boolean wasSuspended = cockpitWebViewPaused;
		cockpitWebViewPaused = false;
		cWv.invalidate();
		cWv.postInvalidateOnAnimation();
		cWv.requestLayout();
		if (wasSuspended) {
			Log.i("[" + MODULE_VER + "] WebBrowserFragment: Cockpit PermataWebView RESUMED");
			verifyCockpitResponsive(cWv, gen);
			if (cWv.isCar()) {
				// Lightweight native surface invalidate only (StandbyBridge owns the single Car DOM repaint nudge)
				mainHandler.postDelayed(() -> kickCockpitSurfaceRepaint(cWv, gen, false), 60L);
			}
		}
	}

	private void suspendCockpitWebView(boolean flushTrip) {
		if (this instanceof YoutubeFragment) return;
		PermataWebView cWv = this.cockpitWebView;
		StandbyBridge sb = this.cockpitBridge;
		if (cWv == null) return;

		// Never invoke mid-session cWv.onPause() on Android Auto CarActivity (prevents Chromium
		// compositor/input freeze). Instead pause JS loops, CSS animations, content-visibility,
		// and 20 Hz telemetry IPC immediately while keeping the WebView warm & freeze-proof.
		if (cockpitWebViewPaused) {
			if (flushTrip && sb != null) sb.flushActiveTripOnly();
			return;
		}

		cockpitStateGen++;
		cockpitWebViewPaused = true;
		// StandbyBridge.onCockpitVisibilityChanged(false) applies permata-cockpit-paused
		// cleanly on <body> without discarding root <html> canvas/WebGL layout dimensions.
		if (sb != null) {
			if (flushTrip) {
				sb.stopLocationUpdates();
			} else {
				sb.onCockpitVisibilityChanged(false);
			}
		}
		Log.i("[" + MODULE_VER + "] WebBrowserFragment: Cockpit PermataWebView SUSPENDED (DOM/CSS/telemetry paused, WebView warm)");
	}

	void suspendCockpitWebViewIfHidden() {
		if (!showingCockpit || isHidden() || !isResumed()) {
			PermataWebView cWv = this.cockpitWebView;
			if (cWv != null && cWv.getVisibility() != View.GONE) {
				cWv.setVisibility(View.GONE);
			}
			suspendCockpitWebView(false);
		}
	}

	private void forceCockpitFullScreen(boolean enable) {
		StandbyBridge sb = this.cockpitBridge;
		if (sb != null) {
			if (enable) {
				sb.setCockpitFullScreen(true);
			}
			sb.syncCockpitFullScreenToActivity(enable);
		}
		Context ctx = getContext();
		if (ctx != null) {
			MainActivityDelegate del = MainActivityDelegate.getActivityDelegate(ctx).peek();
			if (del != null) {
				del.setCockpitFullScreen(enable);
				if (enable) del.enforceCockpitFullScreenBars();
			} else {
				MainActivityDelegate.getActivityDelegate(ctx).onSuccess(a -> {
					if (!enable || (showingCockpit && !isHidden() && a.getActiveFragment() == this)) {
						a.setCockpitFullScreen(enable);
						if (enable) a.enforceCockpitFullScreenBars();
					}
				});
			}
		}
	}

	private void cancelBgBrowserIdleDemote() {
		if (bgBrowserIdleDemoteRunnable != null) {
			mainHandler.removeCallbacks(bgBrowserIdleDemoteRunnable);
			bgBrowserIdleDemoteRunnable = null;
		}
	}

	private void cancelBgWakeSleep() {
		if (bgWakeSleepRunnable != null) {
			mainHandler.removeCallbacks(bgWakeSleepRunnable);
			bgWakeSleepRunnable = null;
		}
	}

	/**
	 * Temporarily wakes the hidden browserWebView behind the opaque Cockpit WebView
	 * (alpha=0.01f, strictly underneath cockpitWebView) so Chromium pumps compositor frames,
	 * IntersectionObserver, and touch-fling physics during a background steering Prev/Next skip.
	 * Zero visual flicker and zero touch interception on the Cockpit Homepage.
	 */
	/**
	 * Lightweight background skip preparation for pure-JS skips (TikTok BTN / Douyin KEY_ONLY):
	 * keeps browserWebView strictly View.INVISIBLE (zero dual-WebView GPU compositing, zero
	 * Chromium WasShown/WasHidden MediaCodec decoder thrash) while elevating renderer priority
	 * and yielding Cockpit's shared Chromium renderer for 1400ms during MSE/AudioTrack startup.
	 */
	@Keep
	public static void notifyBgBrowserSkipPrepare(@Nullable WebView bgWv) {
		if (bgWv == null || !bgWv.isAttachedToWindow() || Looper.myLooper() != Looper.getMainLooper()) {
			return;
		}
		WeakReference<WebBrowserFragment> fRef = activeBrowserFragmentRef;
		WebBrowserFragment frag = (fRef != null) ? fRef.get() : null;
		if (frag == null || (frag instanceof YoutubeFragment)) {
			return;
		}
		PermataWebView bWv = frag.getBrowserWebView();
		if (bWv == null || bWv != bgWv) {
			return;
		}
		frag.cancelBgBrowserIdleDemote();
		bWv.setWebRendererPriority(true);
		if (frag.showingCockpit && !frag.isHidden()) {
			if (frag.cockpitBridge != null) {
				frag.cockpitBridge.notifyBgMediaLoadYield(1400L);
			}
			// Never promote to View.VISIBLE; only recover from View.GONE -> View.INVISIBLE if previously idle-demoted.
			if (bWv.getVisibility() == View.GONE) {
				bWv.setVisibility(View.INVISIBLE);
				bWv.onResume();
			}
			frag.scheduleBgBrowserIdleDemote(bWv, frag.browserResumeGen);
		} else if (bWv.getVisibility() == View.GONE) {
			bWv.setVisibility(View.INVISIBLE);
			bWv.onResume();
		}
	}

	@Keep
	public static boolean beginBgBrowserCompositorWake(@Nullable WebView bgWv) {
		if (bgWv == null || !bgWv.isAttachedToWindow() || Looper.myLooper() != Looper.getMainLooper()) {
			return false;
		}
		WeakReference<WebBrowserFragment> fRef = activeBrowserFragmentRef;
		WebBrowserFragment frag = (fRef != null) ? fRef.get() : null;
		if (frag == null || (frag instanceof YoutubeFragment)) {
			return false;
		}
		PermataWebView bWv = frag.getBrowserWebView();
		if (bWv == null || bWv != bgWv) {
			return false;
		}
		// Coolwalk Split-Screen / off-activity path: browserWebView is the active tab (not behind Cockpit),
		// but Android Auto paused MainCarActivity. Wake its renderer priority & compositor cleanly without
		// touching visibility or alpha so PREV/NEXT behaves identically to Cockpit Homepage background playback.
		if (!frag.showingCockpit || frag.isHidden()) {
			frag.cancelBgBrowserIdleDemote();
			bWv.setWebRendererPriority(true);
			if (bWv.getVisibility() == View.GONE) {
				bWv.setVisibility(View.INVISIBLE);
				bWv.onResume();
			}
			return false;
		}
		PermataWebView cWv = frag.cockpitWebView;
		if (cWv == null || !cWv.isAttachedToWindow() || cWv.getVisibility() != View.VISIBLE) {
			return false;
		}
		frag.cancelBgBrowserIdleDemote();
		frag.cancelBgWakeSleep();
		if (frag.cockpitBridge != null) {
			frag.cockpitBridge.notifyBgMediaLoadYield(1400L);
		}
		// Guarantee opaque Cockpit stays strictly on top BEFORE waking hidden browserWebView
		// (skip redundant bringToFront() when already topmost to avoid parent ViewGroup relayout stutter)
		if (cWv.getParent() instanceof ViewGroup parent
				&& parent.getChildCount() > 0
				&& parent.getChildAt(parent.getChildCount() - 1) != cWv) {
			cWv.bringToFront();
		}
		int prevVis = bWv.getVisibility();
		boolean wasNotVisible = (prevVis != View.VISIBLE);
		bWv.setAlpha(0.01f);
		if (wasNotVisible) {
			bWv.setVisibility(View.VISIBLE);
		}
		bWv.setWebRendererPriority(true);
		if (wasNotVisible) {
			bWv.onResume();
		}
		bWv.invalidate();
		return true;
	}

	@Keep
	public static void scheduleEndBgBrowserCompositorWake(@Nullable WebView bgWv, long delayMs) {
		if (bgWv == null || Looper.myLooper() != Looper.getMainLooper()) return;
		WeakReference<WebBrowserFragment> fRef = activeBrowserFragmentRef;
		WebBrowserFragment frag = (fRef != null) ? fRef.get() : null;
		if (frag == null || (frag instanceof YoutubeFragment)) return;
		frag.cancelBgWakeSleep();
		final int expectedGen = frag.browserResumeGen;
		Runnable sleepTask = () -> {
			frag.bgWakeSleepRunnable = null;
			if (!frag.showingCockpit || frag.isHidden() || frag.browserResumeGen != expectedGen) {
				return;
			}
			PermataWebView cur = frag.getBrowserWebView();
			if (cur == null || cur != bgWv || !cur.isAttachedToWindow()) return;
			if (cur.getVisibility() != View.INVISIBLE) {
				cur.setVisibility(View.INVISIBLE);
			}
			boolean webAudioActive = (PermataApplication.getMediaCrown() == PermataApplication.CROWN_WEB);
			cur.setWebRendererPriority(webAudioActive);
			CarSmartRenderEngine.get().setVideoPlaybackActive(false, "web_video");
			frag.scheduleBgBrowserIdleDemote(cur, expectedGen);
		};
		frag.bgWakeSleepRunnable = sleepTask;
		// Return hidden browserWebView to View.INVISIBLE promptly (>=550ms after verify) so audio starts
		// cleanly on Step-1 without leaving two full-screen WebViews compositing for 3.5s.
		frag.mainHandler.postDelayed(sleepTask, Math.max(550L, delayMs));
	}

	/**
	 * Layer-1 Native Web Cinema Mode: hides or restores Permata's native URL/nav bars on
	 * TikTok, Instagram Reels, and Facebook Reels so the WebView expands edge-to-edge (100vh)
	 * while keeping the virtualized feed scroll container active in-flow.
	 */
	@Keep
	public static boolean setWebCinemaMode(@Nullable WebView targetWv, boolean enable) {
		if (targetWv == null || !targetWv.isAttachedToWindow() || Looper.myLooper() != Looper.getMainLooper()) {
			return false;
		}
		WeakReference<WebBrowserFragment> fRef = activeBrowserFragmentRef;
		WebBrowserFragment frag = (fRef != null) ? fRef.get() : null;
		if (frag == null || (frag instanceof YoutubeFragment) || frag.showingCockpit
				|| frag.isHidden() || !frag.isAdded()) {
			return false;
		}
		PermataWebView bWv = frag.getBrowserWebView();
		if (bWv == null || bWv != targetWv) {
			return false;
		}
		if (frag.webCinemaBarsHidden == enable) {
			return false;
		}
		frag.webCinemaBarsHidden = enable;
		PermataMediaService.refreshMediaCardActions();
		if (!enable) {
			frag.lastWebCinemaExitMs = SystemClock.uptimeMillis();
			try {
				bWv.evaluateJavascript(
						"(function(){var e=window.__permataMediaEngineV65;if(e&&e.disarmCinemaFullScreen)e.disarmCinemaFullScreen();})();",
						null);
			} catch (Throwable ignored) {}
		}
		Context ctx = frag.getContext();
		if (ctx != null) {
			Runnable applyTask = () -> {
				try {
					if (frag.isHidden() || frag.showingCockpit || !frag.isAdded()) return;
					MainActivityDelegate a = MainActivityDelegate.getActivityDelegate(ctx).peek();
					if (a == null || a.getActiveFragment() != frag) return;
					a.setWebCinemaFullScreen(enable);
					if (!enable) {
						frag.updateUrlBarHomeButton(true);
					}
					PermataWebView cur = frag.getBrowserWebView();
					if (cur != null && cur.isAttachedToWindow()) {
						cur.post(() -> {
							if (cur.isAttachedToWindow()) {
								cur.invalidate();
								cur.postInvalidateOnAnimation();
								cur.requestLayout();
							}
						});
						if (enable) {
							// Re-assert Cinema CSS after native bars collapse & WebView finishes resizing to 100vh
							// (fixes TikTok/Reels Cinema CSS failing to re-engage cleanly after Back-button exit).
							frag.mainHandler.postDelayed(() -> {
								PermataWebView live = frag.getBrowserWebView();
								if (frag.webCinemaBarsHidden && !frag.showingCockpit && !frag.isHidden()
										&& live != null && live.isAttachedToWindow()) {
									try {
										live.evaluateJavascript(
												"(function(){var e=window.__permataMediaEngineV65;if(e&&e.armCinemaFullScreen)e.armCinemaFullScreen(false);})();",
												null);
									} catch (Throwable ignored) {}
								}
							}, 220L);
						}
					}
				} catch (Throwable t) {
					Log.e(t, "[" + MODULE_VER + "] WebBrowserFragment: setWebCinemaMode apply failed");
				}
			};
			MainActivityDelegate peekDel = MainActivityDelegate.getActivityDelegate(ctx).peek();
			if (peekDel != null) {
				frag.mainHandler.post(applyTask);
			} else {
				MainActivityDelegate.getActivityDelegate(ctx).onSuccess(a -> frag.mainHandler.post(applyTask));
			}
		}
		Log.i("[" + MODULE_VER + "] WebBrowserFragment: Web Cinema Full-Screen -> "
				+ (enable ? "ARMED (bars/status/progress hidden, floating button active)" : "EXITED (all bars restored)"));
		return true;
	}

	/**
	 * Gesture-only 5,000ms Staged Native Audio Pipeline Flush (invoked ONLY on explicit steering
	 * PREV -> NEXT <= 2000ms; normal playback & single skips never call this):
	 * - phase="start" (t=0ms): Yields PermataMediaService Silent AudioTrack, then fires a 350ms
	 *   AUDIOFOCUS_GAIN_TRANSIENT kick so Chromium's AudioFocusDelegateAndroid immediately suspends
	 *   and flushes its native AudioTrack, then abandons transient focus at t=350ms so the remaining
	 *   ~4,500ms runs in pure zero-PCM, zero-focus silence (crossing AOSP AudioFlinger 3.0s standby
	 *   and Android Auto MEDIA_AUDIO_STOP FIFO purge).
	 * - phase="pre_resume" (t=4850ms): Ensures transient focus is abandoned and sweeps any stray
	 *   PermataMediaService Silent AudioTrack right before JS paused MediaCodec seek flush & resume.
	 */
	@Keep
	public static boolean isWebCinemaModeActive() {
		WeakReference<WebBrowserFragment> fRef = activeBrowserFragmentRef;
		WebBrowserFragment frag = (fRef != null) ? fRef.get() : null;
		return frag != null && !(frag instanceof YoutubeFragment) && !frag.showingCockpit
				&& frag.isAdded() && !frag.isHidden() && frag.webCinemaBarsHidden;
	}

	@Keep
	public static void triggerManualDeepAudioFlushFromMediaCard() {
		triggerManualDeepAudioFlushAttempt(0);
	}

	private static void triggerManualDeepAudioFlushAttempt(int attempt) {
		Runnable task = () -> {
			WeakReference<WebBrowserFragment> fRef = activeBrowserFragmentRef;
			WebBrowserFragment frag = (fRef != null) ? fRef.get() : null;
			PermataWebView bWv = (frag != null && !(frag instanceof YoutubeFragment)) ? frag.getBrowserWebView() : getActiveBrowserWebView();
			if (bWv == null || !bWv.isAttachedToWindow()) {
				Log.i("[" + MODULE_VER + "] [AA_MEDIA_CARD] Audio Sync Flush skipped (no active WebBrowser media)");
				return;
			}
			if (attempt == 0) {
				Log.i("[" + MODULE_VER + "] [AA_MEDIA_CARD] Triggering 5000ms Deep Audio Pipeline Flush from AA Media Card");
			}
			try {
				bWv.evaluateJavascript(
						"(function(){var e=window.__permataMediaEngineV65;" +
								"if(e&&typeof e.triggerDeepAudioPipelineFlush==='function'){" +
								"return e.triggerDeepAudioPipelineFlush('aa_media_card',true);}return 'NO_ENGINE';})();",
						res -> {
							if (res != null && res.contains("NO_VIDEO") && attempt < 2) {
								Log.i("[" + MODULE_VER + "] [AA_MEDIA_CARD] Audio Sync Flush -> NO_VIDEO (retrying "
										+ (attempt + 2) + "/3 in 350ms)");
								new Handler(Looper.getMainLooper()).postDelayed(
										() -> triggerManualDeepAudioFlushAttempt(attempt + 1), 350L);
							} else {
								Log.i("[" + MODULE_VER + "] [AA_MEDIA_CARD] Audio Sync Flush -> " + res);
							}
						});
			} catch (Throwable ex) {
				Log.w(ex, "[" + MODULE_VER + "] [AA_MEDIA_CARD] Audio Sync Flush eval failed");
			}
		};
		if (Looper.myLooper() == Looper.getMainLooper()) task.run();
		else new Handler(Looper.getMainLooper()).post(task);
	}

	@Keep
	public static void toggleWebCinemaModeFromMediaCard() {
		Runnable task = () -> {
			WeakReference<WebBrowserFragment> fRef = activeBrowserFragmentRef;
			WebBrowserFragment frag = (fRef != null) ? fRef.get() : null;
			if (frag == null || (frag instanceof YoutubeFragment) || frag.showingCockpit
					|| frag.isHidden() || !frag.isAdded()) {
				Log.i("[" + MODULE_VER + "] [AA_MEDIA_CARD] Cinema Mode toggle skipped (WebBrowser not foreground)");
				PermataMediaService.refreshMediaCardActions();
				return;
			}
			PermataWebView bWv = frag.getBrowserWebView();
			if (bWv == null || !bWv.isAttachedToWindow()) {
				PermataMediaService.refreshMediaCardActions();
				return;
			}
			boolean nextEnable = !frag.webCinemaBarsHidden;
			boolean changed = setWebCinemaMode(bWv, nextEnable);
			if (changed && nextEnable) {
				try {
					bWv.evaluateJavascript(
							"(function(){var e=window.__permataMediaEngineV65;" +
									"if(e&&typeof e.armCinemaFullScreen==='function')e.armCinemaFullScreen(false);})();",
							null);
				} catch (Throwable ignored) {}
			}
			Log.i("[" + MODULE_VER + "] [AA_MEDIA_CARD] Web Cinema Mode -> " + (nextEnable ? "ARMED" : "EXITED")
					+ " (changed=" + changed + ")");
			PermataMediaService.refreshMediaCardActions();
		};
		if (Looper.myLooper() == Looper.getMainLooper()) task.run();
		else new Handler(Looper.getMainLooper()).post(task);
	}

	@Keep
	public static void notifyCarNightModeChanged(boolean isDark) {
		StandbyBridge.setCarHostNightMode(isDark);
		Runnable task = () -> {
			WeakReference<WebBrowserFragment> fRef = activeBrowserFragmentRef;
			WebBrowserFragment frag = (fRef != null) ? fRef.get() : null;
			if (frag == null || !frag.isAdded()) return;
			PermataWebView cWv = frag.cockpitWebView;
			if (cWv != null && cWv.isAttachedToWindow()) {
				StandbyBridge.applyCarNightMode(cWv, isDark);
			}
		};
		if (Looper.myLooper() == Looper.getMainLooper()) task.run();
		else new Handler(Looper.getMainLooper()).post(task);
	}

	@Keep
	public static boolean prepareDeepAudioPipelineFlush(@Nullable WebView targetWv, long holdMs,
														@Nullable String phase, @Nullable String reason) {
		if (targetWv == null || !targetWv.isAttachedToWindow()) return false;
		WeakReference<WebBrowserFragment> fRef = activeBrowserFragmentRef;
		WebBrowserFragment frag = (fRef != null) ? fRef.get() : null;
		if (frag == null || (frag instanceof YoutubeFragment)) return false;
		PermataWebView bWv = frag.getBrowserWebView();
		if (bWv == null || bWv != targetWv) return false;
		final String safePhase = (phase != null && !phase.trim().isEmpty()) ? phase.trim() : "start";
		final String safeReason = (reason != null && !reason.trim().isEmpty()) ? reason.trim() : "steering_prev_next";
		final long safeHoldMs = Math.max(2000L, Math.min(8000L, holdMs));
		Runnable task = () -> frag.handleDeepAudioPipelineFlushPhaseOnMain(bWv, safeHoldMs, safePhase, safeReason);
		if (Looper.myLooper() == Looper.getMainLooper()) {
			task.run();
		} else {
			frag.mainHandler.post(task);
		}
		return true;
	}

	@Keep
	public static void cancelDeepAudioPipelineFlushNative(@Nullable WebView targetWv, @Nullable String reason) {
		if (targetWv == null) return;
		WeakReference<WebBrowserFragment> fRef = activeBrowserFragmentRef;
		WebBrowserFragment frag = (fRef != null) ? fRef.get() : null;
		if (frag == null || (frag instanceof YoutubeFragment)) return;
		PermataWebView bWv = frag.getBrowserWebView();
		if (bWv == null || bWv != targetWv) return;
		final String safeReason = (reason != null && !reason.trim().isEmpty()) ? reason.trim() : "cancelled";
		Runnable task = () -> {
			boolean hadPending = (frag.gestureAudioFlushRequest != null
					|| frag.gestureLegacyFlushListener != null
					|| frag.gestureAudioFlushAbandonRunnable != null);
			frag.releasePendingGestureAudioFlush();
			if (hadPending) {
				Log.i("[" + MODULE_VER + "] [AUDIO_FLUSH] Native Deep Audio Flush CANCELLED | reason=" + safeReason);
			}
		};
		if (Looper.myLooper() == Looper.getMainLooper()) {
			task.run();
		} else {
			frag.mainHandler.post(task);
		}
	}

	@Keep
	public static void onDeepAudioPipelineFlushCompleted(@Nullable WebView targetWv, @Nullable String reason) {
		if (targetWv == null) return;
		WeakReference<WebBrowserFragment> fRef = activeBrowserFragmentRef;
		WebBrowserFragment frag = (fRef != null) ? fRef.get() : null;
		if (frag == null || (frag instanceof YoutubeFragment)) return;
		PermataWebView bWv = frag.getBrowserWebView();
		if (bWv == null || bWv != targetWv) return;
		final String safeReason = (reason != null && !reason.trim().isEmpty()) ? reason.trim() : "steering_prev_next";
		Runnable task = () -> {
			frag.releasePendingGestureAudioFlush();
			Log.i("[" + MODULE_VER + "] [AUDIO_FLUSH] 5000ms Deep Audio Pipeline Flush DONE -> Resuming Synchronized Playback | reason="
					+ safeReason + ", car=" + bWv.isCar());
		};
		if (Looper.myLooper() == Looper.getMainLooper()) {
			task.run();
		} else {
			frag.mainHandler.post(task);
		}
	}

	@SuppressWarnings("deprecation")
	private void releasePendingGestureAudioFlush() {
		gestureAudioFlushSeq++;
		if (gestureAudioFlushAbandonRunnable != null) {
			mainHandler.removeCallbacks(gestureAudioFlushAbandonRunnable);
			gestureAudioFlushAbandonRunnable = null;
		}
		Context ctx = getContext();
		AudioManager am = (ctx != null)
				? (AudioManager) ctx.getApplicationContext().getSystemService(Context.AUDIO_SERVICE) : null;
		if (VERSION.SDK_INT >= VERSION_CODES.O) {
			AudioFocusRequest req = gestureAudioFlushRequest;
			gestureAudioFlushRequest = null;
			if (am != null && req != null) {
				try { am.abandonAudioFocusRequest(req); } catch (Throwable ignored) {}
			}
		} else {
			AudioManager.OnAudioFocusChangeListener l = gestureLegacyFlushListener;
			gestureLegacyFlushListener = null;
			if (am != null && l != null) {
				try { am.abandonAudioFocus(l); } catch (Throwable ignored) {}
			}
		}
	}

	@SuppressWarnings("deprecation")
	private void handleDeepAudioPipelineFlushPhaseOnMain(@NonNull PermataWebView bWv, long totalHoldMs,
														 @NonNull String phase, @NonNull String reason) {
		if (!bWv.isAttachedToWindow()) return;
		Context ctx = bWv.getContext();
		if (ctx == null) return;

		if ("pre_resume".equals(phase)) {
			releasePendingGestureAudioFlush();
			if (bWv.isCar()) {
				PermataMediaService.prepareWebMediaAudio(ctx);
			}
			Log.i("[" + MODULE_VER + "] [AUDIO_FLUSH] Phase-3 Pre-Resume Clean Sink Sweep | reason="
					+ reason + ", car=" + bWv.isCar());
			return;
		}

		// Phase-1 (t=0..350ms): yield service Silent AudioTrack, then fire 350ms transient focus kick
		// to immediately suspend Chromium's native AudioTrack before the 4,500ms hardware standby drain.
		releasePendingGestureAudioFlush();
		if (bWv.isCar()) {
			PermataMediaService.prepareWebMediaAudio(ctx);
		}
		final int mySeq = ++gestureAudioFlushSeq;
		final long kickHoldMs = 350L;
		int grantResult = AudioManager.AUDIOFOCUS_REQUEST_FAILED;
		AudioManager am = (AudioManager) ctx.getApplicationContext().getSystemService(Context.AUDIO_SERVICE);
		if (am != null) {
			try {
				AudioManager.OnAudioFocusChangeListener noopListener = focusChange -> {};
				if (VERSION.SDK_INT >= VERSION_CODES.O) {
					AudioAttributes attrs = new AudioAttributes.Builder()
							.setUsage(AudioAttributes.USAGE_MEDIA)
							.setContentType(AudioAttributes.CONTENT_TYPE_MOVIE)
							.build();
					// Use permanent AUDIOFOCUS_GAIN (abandoned at 350ms) instead of GAIN_TRANSIENT so
					// Chromium's AudioFocusDelegateAndroid receives permanent AUDIOFOCUS_LOSS, destroys its
					// stalled AudioTrack, and requests fresh AUDIOFOCUS_GAIN + AA MEDIA_AUDIO_START at t=5000ms.
					AudioFocusRequest req = new AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
							.setAudioAttributes(attrs)
							.setAcceptsDelayedFocusGain(false)
							.setWillPauseWhenDucked(false)
							.setOnAudioFocusChangeListener(noopListener, mainHandler)
							.build();
					gestureAudioFlushRequest = req;
					grantResult = am.requestAudioFocus(req);
				} else {
					gestureLegacyFlushListener = noopListener;
					grantResult = am.requestAudioFocus(noopListener, AudioManager.STREAM_MUSIC,
							AudioManager.AUDIOFOCUS_GAIN);
				}
			} catch (Throwable t) {
				Log.w(t, "[" + MODULE_VER + "] [AUDIO_FLUSH] Transient focus kick failed");
				releasePendingGestureAudioFlush();
			}
		}

		Log.i("[" + MODULE_VER + "] [AUDIO_FLUSH] 5000ms Deep Audio Pipeline Flush START | phase=1_chromium_suspend_kick, kickMs="
				+ kickHoldMs + ", totalMs=" + totalHoldMs + ", grant=" + grantResult + ", reason=" + reason + ", car=" + bWv.isCar());

		Runnable abandonTask = () -> {
			if (gestureAudioFlushSeq != mySeq) return;
			gestureAudioFlushAbandonRunnable = null;
			releasePendingGestureAudioFlush();
			if (bWv.isAttachedToWindow() && bWv.isCar()) {
				PermataMediaService.prepareWebMediaAudio(bWv.getContext());
			}
			Log.i("[" + MODULE_VER + "] [AUDIO_FLUSH] Phase-2 Pure Zero-PCM Hardware Standby Drain ACTIVE (~"
					+ Math.max(0L, totalHoldMs - kickHoldMs) + "ms remaining) | reason=" + reason + ", car=" + bWv.isCar());
		};
		gestureAudioFlushAbandonRunnable = abandonTask;
		mainHandler.postDelayed(abandonTask, kickHoldMs);
	}

	private void scheduleBgBrowserIdleDemote(@NonNull PermataWebView bWv, int expectedGen) {
		cancelBgBrowserIdleDemote();
		if (!browserHasLoadedUrl) return;
		Runnable task = () -> {
			bgBrowserIdleDemoteRunnable = null;
			if (!showingCockpit || isHidden() || !browserHasLoadedUrl || browserResumeGen != expectedGen) {
				return;
			}
			PermataWebView cur = getBrowserWebView();
			if (cur == null || cur != bWv || !cur.isAttachedToWindow() || cur.getVisibility() != View.INVISIBLE) {
				return;
			}
			// Never demote hidden browserWebView to View.GONE while Web holds Media Crown
			// (brief pauses between TikTok/Douyin clips or photo posts must not kill background skip layout).
			if (PermataApplication.getMediaCrown() == PermataApplication.CROWN_WEB) {
				scheduleBgBrowserIdleDemote(cur, expectedGen);
				return;
			}
			try {
				cur.evaluateJavascript(
						"(function(){var m=document.querySelectorAll('video,audio');" +
						"for(var i=0;i<m.length;i++){if(!m[i].paused&&!m[i].ended)return 'PLAYING';}" +
						"return 'IDLE';})();",
						val -> {
							if (!showingCockpit || isHidden() || browserResumeGen != expectedGen
									|| !cur.isAttachedToWindow() || cur.getVisibility() != View.INVISIBLE) {
								return;
							}
							if (PermataApplication.getMediaCrown() == PermataApplication.CROWN_WEB
									|| (val != null && val.contains("PLAYING"))) {
								scheduleBgBrowserIdleDemote(cur, expectedGen);
							} else {
								cur.setWebRendererPriority(false);
								cur.setVisibility(View.GONE);
								Log.i("[" + MODULE_VER + "] WebBrowserFragment: Hidden browserWebView idle >60s -> demoted INVISIBLE -> GONE");
							}
						});
			} catch (Exception ignored) {}
		};
		bgBrowserIdleDemoteRunnable = task;
		mainHandler.postDelayed(task, BG_BROWSER_IDLE_DEMOTE_MS);
	}

	private void showCockpitLayer() {
		if (this instanceof YoutubeFragment) return;
		PermataWebView cWv = this.cockpitWebView;
		PermataWebView bWv = getBrowserWebView();
		if (cWv == null) return;

		cancelBgWakeSleep();
		releasePendingGestureAudioFlush();
		boolean hadCinemaBarsHidden = webCinemaBarsHidden;
		webCinemaBarsHidden = false;
		showingCockpit = true;
		if (hadCinemaBarsHidden && bWv != null && bWv.isAttachedToWindow()) {
			try {
				bWv.evaluateJavascript(
						"(function(){var e=window.__permataMediaEngineV65;if(e&&e.disarmCinemaFullScreen)e.disarmCinemaFullScreen();})();",
						null);
			} catch (Throwable ignored) {}
		}
		CarSmartRenderEngine.get().setVideoPlaybackActive(false, "web_video");
		CarSmartRenderEngine.get().setCockpitVisible(!isHidden() && isResumed());

		if (bWv != null) {
			// Preserve playing WebBrowser media (Douyin/TikTok/Reels/HTML5) when navigating to Cockpit;
			// keep loaded browserWebView at View.INVISIBLE (zero draw, zero touch interception, isShown()==false)
			// so Chromium preserves full car-screen dimensions for background steering-wheel Prev/Next swipes.
			String liveUrl = bWv.getUrl();
			if (liveUrl != null && !liveUrl.trim().isEmpty() && !StandbyBridge.isStandbyUrl(liveUrl)) {
				activeBrowserUrl = liveUrl;
			}
			exitWebFullScreenOnly(bWv, false);
			boolean webAudioActive = (PermataApplication.getMediaCrown() == PermataApplication.CROWN_WEB);
			bWv.setWebRendererPriority(webAudioActive);
			int hiddenVis = browserHasLoadedUrl ? View.INVISIBLE : View.GONE;
			if (bWv.getAlpha() < 1.0f) bWv.setAlpha(1.0f);
			if (bWv.getVisibility() != hiddenVis) bWv.setVisibility(hiddenVis);
			if (browserHasLoadedUrl) {
				notifyBrowserMediaLayerHidden(bWv, true);
			}
		}

		browserUrlLoadGen++;
		pendingDeferredUrlLoad = false;
		final int bgDemoteGen = ++browserResumeGen;
		if (bWv != null && browserHasLoadedUrl && bWv.getVisibility() == View.INVISIBLE) {
			scheduleBgBrowserIdleDemote(bWv, bgDemoteGen);
		}
		exitWebFullScreenOnly(cWv, false);
		cWv.setWebRendererPriority(true);
		resumeCockpitWebView(cWv);
		cWv.bringToFront();

		StandbyBridge sb = this.cockpitBridge;
		if (sb != null) {
			boolean cockpitLiveNow = !isHidden() && isResumed();
			if (sb.consumePendingReload()) {
				cWv.clearCache(false);
				cWv.loadUrl(StandbyBridge.STANDBY_URL);
			} else if (cockpitLiveNow) {
				MainActivityDelegate.getActivityDelegate(getContext())
						.onSuccess(a -> StandbyBridge.applyCurrentPermataTheme(cWv, a));
			}
			// Skip duplicate cold-boot onCockpitVisibilityChanged(false) before onResume() runs
			if (cockpitLiveNow) {
				sb.onCockpitVisibilityChanged(true);
			}
		}
		if (!isHidden()) {
			boolean wantFs = (sb != null) ? sb.isEffectiveCockpitFullScreen() : cWv.isCar();
			if (wantFs) {
				forceCockpitFullScreen(true);
			} else if (sb != null) {
				sb.syncCockpitFullScreenToActivity(true);
			}
		}

		updateUrlBarHomeButton(false);
		notifyContentChanged();
	}

	private void showBrowserLayer(@Nullable String urlToLoad) {
		if (this instanceof YoutubeFragment) return;
		PermataWebView bWv = getBrowserWebView();
		PermataWebView cWv = this.cockpitWebView;
		if (bWv == null) return;

		MainActivityDelegate del = MainActivityDelegate.getActivityDelegate(bWv.getContext()).peek();
		boolean wasCockpitFullScreen = (del != null && del.isCockpitFullScreen())
				|| (cockpitBridge != null && cockpitBridge.isEffectiveCockpitFullScreen());

		cancelBgBrowserIdleDemote();
		cancelBgWakeSleep();
		if (urlToLoad != null && !urlToLoad.trim().isEmpty()) {
			if (webCinemaBarsHidden) {
				webCinemaBarsHidden = false;
				if (del != null && del.isWebCinemaFullScreen()) {
					del.setWebCinemaFullScreen(false);
				}
			}
		}
		showingCockpit = false;
		CarSmartRenderEngine.get().setCockpitVisible(false);
		CarSmartRenderEngine.get().notifyUserInteraction("web_layer");

		forceCockpitFullScreen(false);
		if (cWv != null) {
			exitWebFullScreenOnly(cWv, false);
			cWv.setWebRendererPriority(false);
			if (cWv.getVisibility() != View.GONE) {
				cWv.setVisibility(View.GONE);
			}
		}
		ensureBrowserBarsVisibleIfNotFullScreen(bWv);
		// Fully suspend Cockpit telemetry/compositor (matching fragment switch depth)
		// and yield any pre-Web Cockpit Silent AudioTrack & AUDIOFOCUS_GAIN BEFORE Douyin opens its audio sink.
		suspendCockpitWebView(true);
		if (bWv.isCar()) {
			PermataMediaService.prepareWebMediaAudio(bWv.getContext());
		}

		boolean wasGone = (bWv.getVisibility() == View.GONE);
		if (bWv.getAlpha() < 1.0f) bWv.setAlpha(1.0f);
		if (bWv.getVisibility() != View.VISIBLE) bWv.setVisibility(View.VISIBLE);
		bWv.bringToFront();
		bWv.setWebRendererPriority(true);
		if (wasGone || (urlToLoad != null && !urlToLoad.trim().isEmpty())) {
			bWv.onResume();
		}
		notifyBrowserMediaLayerHidden(bWv, false);
		bWv.invalidate();
		bWv.postInvalidateOnAnimation();
		bWv.requestLayout();
		if (bWv.getParent() instanceof View parentView) {
			parentView.invalidate();
		}

		notifyContentChanged();
		updateUrlBarHomeButton(true);

		if (urlToLoad != null && !urlToLoad.trim().isEmpty()) {
			browserHasLoadedUrl = true;
			activeBrowserUrl = urlToLoad;
			final int loadGen = ++browserUrlLoadGen;
			boolean needsLayoutSettle = bWv.isCar()
					&& (wasCockpitFullScreen || bWv.getWidth() == 0 || bWv.getHeight() == 0);
			if (needsLayoutSettle) {
				pendingDeferredUrlLoad = true;
				mainHandler.postDelayed(() -> {
					PermataWebView cur = getBrowserWebView();
					if (browserUrlLoadGen == loadGen && !showingCockpit && !isHidden()
							&& cur != null && cur.isAttachedToWindow()) {
						pendingDeferredUrlLoad = false;
						Log.i("[" + MODULE_VER + "] WebBrowserFragment: Executing deferred cold URL load -> " + urlToLoad);
						cur.loadUrl(urlToLoad);
						notifyContentChanged();
					} else if (browserUrlLoadGen == loadGen) {
						pendingDeferredUrlLoad = false;
					}
				}, 180L);
			} else {
				pendingDeferredUrlLoad = false;
				bWv.loadUrl(urlToLoad);
				notifyContentChanged();
			}
		} else {
			String liveUrl = bWv.getUrl();
			if (liveUrl != null && !liveUrl.trim().isEmpty() && !StandbyBridge.isStandbyUrl(liveUrl)) {
				activeBrowserUrl = liveUrl;
			}
			// Mirror onResume()'s Car Coolwalk VirtualDisplay surface-resume kick when returning
			// from Cockpit Homepage to a live WebBrowser session (Instagram Reels / Douyin / TikTok / Facebook)
			// so Chromium never stays stuck on a stale hardware surface frame.
			final int resumeGen = ++browserResumeGen;
			if (bWv.isCar()) {
				mainHandler.postDelayed(() -> {
					PermataWebView cur = getBrowserWebView();
					if (browserResumeGen == resumeGen && !showingCockpit && !isHidden()
							&& cur != null && cur.isAttachedToWindow()) {
						cur.invalidate();
						cur.postInvalidateOnAnimation();
						if (cur.getParent() instanceof View pv) {
							pv.invalidate();
						}
						notifyBrowserSurfaceResumed(cur);
					}
				}, 160L);
			}
		}
	}

	static void handleRenderProcessGone(@NonNull PermataWebView deadWv, boolean didCrash) {
		final boolean isStandby = (deadWv.getStandbyBridge() != null);
		final String retryUrl = isStandby
				? StandbyBridge.STANDBY_URL
				: ((activeBrowserUrl != null && !activeBrowserUrl.trim().isEmpty()) ? activeBrowserUrl : deadWv.getUrl());
		Log.e("[" + MODULE_VER + "] WebView render process gone | didCrash=" + didCrash
				+ ", standby=" + isStandby + ", retryUrl=" + retryUrl);

		deadWv.post(() -> {
			View rootView = deadWv.getRootView();
			ViewGroup parent = (deadWv.getParent() instanceof ViewGroup vg) ? vg : null;
			Context ctx = deadWv.getContext();
			WebBrowserAddon addon = AddonManager.get().getAddon(WebBrowserAddon.class);
			if (parent == null || addon == null) {
				destroyWebViewSafely(deadWv);
				return;
			}

			int childIndex = parent.indexOfChild(deadWv);
			int origId = deadWv.getId();
			int origVis = deadWv.getVisibility();
			ViewGroup.LayoutParams lp = deadWv.getLayoutParams();
			ViewGroup.LayoutParams copyLp = (lp != null)
					? new ViewGroup.LayoutParams(lp)
					: new ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT);

			ViewGroup fsView = (rootView != null) ? rootView.findViewById(R.id.browserFullScreenView) : null;
			if (fsView == null) fsView = parent;

			WebBrowserFragment hostFrag = null;
			MainActivityDelegate del = MainActivityDelegate.getActivityDelegate(ctx).peek();
			if (del != null && del.getActiveFragment() instanceof WebBrowserFragment wbf) {
				hostFrag = wbf;
			}

			if (isStandby) {
				deadWv.removeJavascriptInterface(StandbyBridge.JS_NAME);
				deadWv.setStandbyBridge(null);
			}
			destroyWebViewSafely(deadWv);

			PermataWebView freshWv = new PermataWebView(ctx, null);
			if (origId != View.NO_ID) {
				freshWv.setId(origId);
			}
			freshWv.setVisibility(origVis);
			parent.addView(freshWv, Math.max(0, Math.min(childIndex, parent.getChildCount())), copyLp);

			if (isStandby) {
				WebBrowserFragment targetFrag = (hostFrag != null && !(hostFrag instanceof YoutubeFragment))
						? hostFrag : new WebBrowserFragment();
				StandbyBridge bridge = new StandbyBridge(ctx, freshWv, targetFrag);
				freshWv.setStandbyBridge(bridge);
				freshWv.addJavascriptInterface(bridge, StandbyBridge.JS_NAME);
				freshWv.init(addon, new PermataWebClient(), new PermataChromeClient(freshWv, fsView));
				if (hostFrag != null && !(hostFrag instanceof YoutubeFragment)) {
					hostFrag.cockpitWebView = freshWv;
					hostFrag.cockpitBridge = bridge;
					hostFrag.cockpitWebViewPaused = false;
				}
				bridge.onUrlUpdated(StandbyBridge.STANDBY_URL);
				freshWv.loadUrl(StandbyBridge.STANDBY_URL);
			} else {
				activeBrowserWebViewRef = new WeakReference<>(freshWv);
				freshWv.addJavascriptInterface(new UniversalMediaBridge(ctx, freshWv), "AndroidMediaBridge");
				freshWv.addJavascriptInterface(new WebResumeBridge(ctx.getApplicationContext(), freshWv), "PermataResumeBridge");
				PermataWebClient.attachDocumentStartCarCodecGuard(freshWv);
				freshWv.init(addon, new PermataWebClient(), new PermataChromeClient(freshWv, fsView));
				if (retryUrl != null && retryUrl.startsWith("http")) {
					freshWv.loadUrl(retryUrl);
				}
			}
		});
	}

	public boolean isShowingCockpit() {
		return showingCockpit;
	}

	public boolean hasBackgroundWebPage() {
		return !(this instanceof YoutubeFragment) && showingCockpit && browserHasLoadedUrl && getBrowserWebView() != null;
	}

	public void resumeBackgroundWebPage() {
		if (hasBackgroundWebPage()) {
			showBrowserLayer(null);
		}
	}

	@Keep
	@Nullable
	public static String getActiveYoutubeUrl() {
		WeakReference<PermataWebView> ref = activeYoutubeWebViewRef;
		PermataWebView ytWv = (ref != null) ? ref.get() : null;
		if (ytWv == null || !ytWv.isAttachedToWindow()) return null;
		try {
			return ytWv.getUrl();
		} catch (Throwable ignored) {
			return null;
		}
	}

	@Keep
	@Nullable
	public static PermataWebView getActiveYoutubeWebView() {
		WeakReference<PermataWebView> ref = activeYoutubeWebViewRef;
		PermataWebView ytWv = (ref != null) ? ref.get() : null;
		return (ytWv != null && ytWv.isAttachedToWindow()) ? ytWv : null;
	}

	@Nullable
	public static String getActiveBrowserUrl() {
		PermataWebView wv = getActiveBrowserWebView();
		if (wv == null) return null;
		if (Looper.myLooper() == Looper.getMainLooper()) {
			String live = wv.getUrl();
			if (live != null && !live.trim().isEmpty() && !StandbyBridge.isStandbyUrl(live)) {
				activeBrowserUrl = live;
			}
		}
		return activeBrowserUrl;
	}

	public static void onBrowserWebViewUrlChanged(@Nullable PermataWebView wv, @Nullable String url) {
		if (wv == null || url == null || url.trim().isEmpty() || StandbyBridge.isStandbyUrl(url)) return;
		WeakReference<PermataWebView> ref = activeBrowserWebViewRef;
		if (ref != null && ref.get() == wv) {
			activeBrowserUrl = url;
		}
	}

	@NonNull
	public static String normalizeHostFamily(@Nullable String url) {
		if (url == null || url.trim().isEmpty()) return "";
		try {
			Uri uri = Uri.parse(url.trim());
			String host = uri.getHost();
			if (host == null || host.trim().isEmpty()) return "";
			String h = host.toLowerCase(Locale.US);
			if (h.startsWith("www.")) h = h.substring(4);
			if (h.startsWith("m.")) h = h.substring(2);
			if (h.equals("tiktok.com") || h.endsWith(".tiktok.com")) return "tiktok";
			if (h.equals("douyin.com") || h.endsWith(".douyin.com")
					|| h.equals("iesdouyin.com") || h.endsWith(".iesdouyin.com")) return "douyin";
			if (h.equals("instagram.com") || h.endsWith(".instagram.com")) return "instagram";
			if (h.equals("facebook.com") || h.endsWith(".facebook.com")
					|| h.equals("fb.watch") || h.endsWith(".fb.watch")
					|| h.equals("fb.com") || h.endsWith(".fb.com")) return "facebook";
			if (isYoutubeUri(uri)) return "youtube";
			if (h.equals("maps.google.com") || ((h.equals("google.com") || h.endsWith(".google.com"))
					&& uri.getPath() != null && uri.getPath().toLowerCase(Locale.US).startsWith("/maps"))) {
				return "google_maps";
			}
			if (h.equals("waze.com") || h.endsWith(".waze.com")) return "waze";
			return h;
		} catch (Exception ignored) {
			return "";
		}
	}

	private static boolean isYoutubeRootShortcut(@NonNull Uri uri) {
		if (!isYoutubeUri(uri)) return false;
		String path = uri.getPath();
		String query = uri.getQuery();
		return (path == null || path.isEmpty() || "/".equals(path))
				&& (query == null || query.isEmpty());
	}

	/**
	 * Self-aware Cockpit Quick Launch shortcut router:
	 * - YouTube shortcut: switches to YoutubeFragment and resumes the live YouTube page/video
	 *   without reloading the homepage when YouTube is already loaded.
	 * - Webpage shortcuts (TikTok, Douyin, Instagram Reels, Facebook Reels, Google Maps, Waze, etc.):
	 *   if the hidden background browserWebView is already on the same host family, jumps straight
	 *   back and resumes the live session with zero reload.
	 */
	public void openUrlSmart(@NonNull String url) {
		String trimmed = url.trim();
		if (trimmed.isEmpty()) return;
		Uri targetUri;
		try {
			targetUri = Uri.parse(trimmed);
		} catch (Exception ignored) {
			loadUrl(trimmed);
			return;
		}

		// 1. YouTube shortcut -> resume live YoutubeFragment without wiping active/paused video
		if (!(this instanceof YoutubeFragment) && isYoutubeUri(targetUri)
				&& AddonManager.get().hasAddon(my.app.permata.R.id.youtube_fragment)) {
			final boolean rootShortcut = isYoutubeRootShortcut(targetUri);
			MainActivityDelegate.getActivityDelegate(requireContext()).onSuccess(a -> {
				ActivityFragment shown = a.showFragment(my.app.permata.R.id.youtube_fragment);
				if (shown instanceof YoutubeFragment f) {
					String existingYtUrl = f.getUrl();
					if (rootShortcut) {
						// Never overwrite YoutubeFragment on a root YouTube shortcut (m.youtube.com):
						// preserves active/paused video when warm and lastVideo reopen on cold start.
						Log.i("[" + MODULE_VER + "] WebBrowserFragment: Smart Resume YouTube | preserving live page="
								+ (existingYtUrl != null ? existingYtUrl : "initializing"));
						return;
					}
					boolean alreadyLoaded = f.getWebView() != null
							&& existingYtUrl != null
							&& existingYtUrl.startsWith("http")
							&& isYoutubeUri(Uri.parse(existingYtUrl));
					if (alreadyLoaded && existingYtUrl.equalsIgnoreCase(trimmed)) {
						Log.i("[" + MODULE_VER + "] WebBrowserFragment: Smart Resume YouTube | preserving live page=" + existingYtUrl);
						return;
					}
					f.loadUrl(trimmed);
				}
			});
			return;
		}

		// 2. Same-host WebBrowser shortcut -> resume live background WebView with zero reload
		if (hasBackgroundWebPage()) {
			PermataWebView bWv = getBrowserWebView();
			String currentUrl = (bWv != null) ? bWv.getUrl() : null;
			if (currentUrl != null && (currentUrl.startsWith("http://") || currentUrl.startsWith("https://"))) {
				String currentFamily = normalizeHostFamily(currentUrl);
				String targetFamily = normalizeHostFamily(trimmed);
				if (!currentFamily.isEmpty() && currentFamily.equals(targetFamily)) {
					Log.i("[" + MODULE_VER + "] WebBrowserFragment: Smart Resume WebBrowser | family="
							+ targetFamily + ", liveUrl=" + currentUrl);
					showBrowserLayer(null);
					return;
				}
			}
		}

		loadUrl(trimmed);
	}

	private void notifyContentChanged() {
		Context ctx = getContext();
		if (ctx == null) return;
		MainActivityDelegate.getActivityDelegate(ctx)
				.onSuccess(a -> a.fireBroadcastEvent(FRAGMENT_CONTENT_CHANGED));
	}

	@Keep
	@Nullable
	public static PermataWebView getActiveBrowserWebView() {
		WeakReference<PermataWebView> ref = activeBrowserWebViewRef;
		PermataWebView wv = (ref != null) ? ref.get() : null;
		return (wv != null && wv.isAttachedToWindow()) ? wv : null;
	}

	@Keep
	public static boolean revealActiveBrowserLayerForMediaTap() {
		WeakReference<WebBrowserFragment> ref = activeBrowserFragmentRef;
		WebBrowserFragment frag = (ref != null) ? ref.get() : null;
		if (frag == null || (frag instanceof YoutubeFragment)) return false;
		PermataWebView bWv = frag.getBrowserWebView();
		if (bWv == null || !frag.browserHasLoadedUrl) return false;
		Runnable revealTask = () -> {
			PermataWebView wv = frag.getBrowserWebView();
			if (wv == null || !frag.browserHasLoadedUrl) return;
			boolean wasCockpit = frag.showingCockpit;
			if (wasCockpit) {
				frag.showBrowserLayer(null);
			} else {
				frag.cancelBgBrowserIdleDemote();
				frag.cancelBgWakeSleep();
				if (wv.getAlpha() < 1.0f) wv.setAlpha(1.0f);
				if (wv.getVisibility() != View.VISIBLE) wv.setVisibility(View.VISIBLE);
				wv.setWebRendererPriority(true);
				frag.notifyBrowserMediaLayerHidden(wv, false);
				String liveNow = wv.getUrl();
				if (!frag.pendingDeferredUrlLoad
						&& (liveNow == null || liveNow.trim().isEmpty() || "about:blank".equalsIgnoreCase(liveNow))
						&& activeBrowserUrl != null && activeBrowserUrl.startsWith("http")) {
					Log.i("[" + MODULE_VER + "] WebBrowserFragment: Reloading unloaded WebView on reveal -> " + activeBrowserUrl);
					wv.loadUrl(activeBrowserUrl);
					frag.notifyContentChanged();
				}
				wv.invalidate();
			}
			Log.i("[" + MODULE_VER + "] WebBrowserFragment: Media Panel Tap -> Revealed live WebBrowser layer | wasCockpit="
					+ wasCockpit + ", url=" + wv.getUrl());
		};
		if (Looper.myLooper() == Looper.getMainLooper()) {
			revealTask.run();
		} else {
			frag.mainHandler.post(revealTask);
		}
		return true;
	}

	@Keep
	public static boolean openOrResumeExternalUrl(@Nullable String url) {
		String trimmed = (url != null) ? url.trim() : "";
		if (trimmed.isEmpty() || !trimmed.startsWith("http") || StandbyBridge.isStandbyUrl(trimmed)) {
			return revealActiveBrowserLayerForMediaTap();
		}
		WeakReference<WebBrowserFragment> ref = activeBrowserFragmentRef;
		WebBrowserFragment frag = (ref != null) ? ref.get() : null;
		if (frag == null || (frag instanceof YoutubeFragment)) {
			pendingColdExternalUrl = trimmed;
			return false;
		}
		Runnable task = () -> {
			PermataWebView wv = frag.getBrowserWebView();
			if (wv == null) {
				frag.pendingUrl = trimmed;
				return;
			}
			if (frag.browserHasLoadedUrl) {
				String live = wv.getUrl();
				if (live != null && (live.startsWith("http://") || live.startsWith("https://"))) {
					String liveFam = normalizeHostFamily(live);
					String targetFam = normalizeHostFamily(trimmed);
					if (!liveFam.isEmpty() && liveFam.equals(targetFam)) {
						revealActiveBrowserLayerForMediaTap();
						return;
					}
				}
			}
			frag.showBrowserLayer(trimmed);
			Log.i("[" + MODULE_VER + "] WebBrowserFragment: Restored last Web URL -> " + trimmed);
		};
		if (Looper.myLooper() == Looper.getMainLooper()) {
			task.run();
		} else {
			frag.mainHandler.post(task);
		}
		return true;
	}

	@Keep
	public static boolean openOrResumeExactWebVideo(@Nullable String exactUrl,
													@Nullable String feedUrl,
													@Nullable String platform,
													long seekMs,
													long durationMs,
													boolean standaloneReturnToFeed) {
		String cleanExact = (exactUrl != null) ? exactUrl.trim() : "";
		String cleanFeed = (feedUrl != null) ? feedUrl.trim() : "";
		if (cleanExact.isEmpty() || !cleanExact.startsWith("http") || StandbyBridge.isStandbyUrl(cleanExact)) {
			cleanExact = cleanFeed;
		}
		if (cleanFeed.isEmpty() || !cleanFeed.startsWith("http") || StandbyBridge.isStandbyUrl(cleanFeed)) {
			cleanFeed = cleanExact;
		}
		if (cleanExact.isEmpty() || !cleanExact.startsWith("http")) {
			return revealActiveBrowserLayerForMediaTap();
		}
		boolean isStandalone = standaloneReturnToFeed && !cleanFeed.isEmpty() && !cleanExact.equals(cleanFeed);
		activeExactResumeSession = new ExactResumeSession(
				cleanExact, cleanFeed, (platform != null) ? platform.trim() : "",
				seekMs, durationMs, isStandalone);
		Log.i("[" + MODULE_VER + "] WebBrowserFragment: Armed Exact-Video Resume | exact=" + cleanExact
				+ ", feed=" + cleanFeed + ", seekMs=" + seekMs + ", standalone=" + isStandalone);

		WeakReference<WebBrowserFragment> ref = activeBrowserFragmentRef;
		WebBrowserFragment frag = (ref != null) ? ref.get() : null;
		if (frag == null || (frag instanceof YoutubeFragment)) {
			pendingColdExternalUrl = cleanExact;
			return false;
		}
		final String urlToOpen = cleanExact;
		Runnable task = () -> {
			PermataWebView wv = frag.getBrowserWebView();
			if (wv == null) {
				frag.pendingUrl = urlToOpen;
				return;
			}
			frag.showBrowserLayer(urlToOpen);
		};
		if (Looper.myLooper() == Looper.getMainLooper()) {
			task.run();
		} else {
			frag.mainHandler.post(task);
		}
		return true;
	}

	private static boolean isStandaloneTikTokDetailUrl(@Nullable String url) {
		if (url == null || url.isEmpty()) return false;
		String lower = url.toLowerCase(Locale.US);
		return lower.contains("tiktok.com/") && (lower.contains("/video/") || lower.contains("/photo/"));
	}

	@Keep
	public static boolean consumeExactResumeReturnToMainFeed(@Nullable WebView targetWv, @Nullable String trigger) {
		PermataWebView activeWv = getActiveBrowserWebView();
		if (targetWv != null && activeWv != null && targetWv != activeWv) {
			return false;
		}
		WebView wvToNav = (targetWv != null) ? targetWv : activeWv;
		if (wvToNav == null || !wvToNav.isAttachedToWindow()) {
			activeExactResumeSession = null;
			return false;
		}
		String liveUrl = wvToNav.getUrl();
		String effectiveUrl = (liveUrl != null && !liveUrl.isEmpty()) ? liveUrl : activeBrowserUrl;
		ExactResumeSession sess = activeExactResumeSession;
		String feedUrl = "";
		if (sess != null && sess.standaloneReturnToFeed
				&& !sess.mainFeedUrl.isEmpty() && sess.mainFeedUrl.startsWith("http")) {
			String liveFam = normalizeHostFamily(effectiveUrl);
			String sessFam = normalizeHostFamily(sess.canonicalUrl);
			if (!liveFam.isEmpty() && !sessFam.isEmpty() && !liveFam.equals(sessFam)) {
				activeExactResumeSession = null;
			} else if (liveUrl != null && liveUrl.equals(sess.mainFeedUrl)) {
				activeExactResumeSession = null;
			} else {
				feedUrl = sess.mainFeedUrl;
			}
		}
		// Fail-safe: TikTok standalone /@user/video/<id> pages cannot scroll to next clip;
		// always return to /foryou on steering PREV/NEXT even if TikTok SPA rewrote the URL.
		if (feedUrl.isEmpty() && isStandaloneTikTokDetailUrl(effectiveUrl)) {
			feedUrl = "https://www.tiktok.com/foryou";
		}
		if (feedUrl.isEmpty()) {
			return false;
		}
		activeExactResumeSession = null;
		justReturnedToMainFeedUptimeMs = SystemClock.uptimeMillis();
		activeBrowserUrl = feedUrl;
		PermataMediaService.resetWebExactResumeToFeed(wvToNav.getContext(), feedUrl);
		Log.i("[" + MODULE_VER + "] WebBrowserFragment: Exact-Resume Steering " + trigger
				+ " -> Returning to normal main page: " + feedUrl);
		wvToNav.loadUrl(feedUrl);
		WeakReference<WebBrowserFragment> fragRef = activeBrowserFragmentRef;
		WebBrowserFragment frag = (fragRef != null) ? fragRef.get() : null;
		if (frag != null) {
			frag.notifyContentChanged();
		}
		return true;
	}

	@Keep
	private static final class WebResumeBridge {
		private final Context appCtx;
		private final WeakReference<PermataWebView> wvRef;

		WebResumeBridge(@NonNull Context appCtx, @NonNull PermataWebView wv) {
			this.appCtx = appCtx;
			this.wvRef = new WeakReference<>(wv);
		}

		@JavascriptInterface
		public String getPendingResumeJson() {
			ExactResumeSession sess = activeExactResumeSession;
			if (sess == null) return "";
			try {
				JSONObject obj = new JSONObject();
				obj.put("canonicalUrl", sess.canonicalUrl);
				obj.put("mainFeedUrl", sess.mainFeedUrl);
				obj.put("platform", sess.platform);
				obj.put("seekSec", sess.seekConsumed ? 0.0 : (sess.seekMs / 1000.0));
				obj.put("durationSec", (sess.durationMs > 0L) ? (sess.durationMs / 1000.0) : -1.0);
				obj.put("standaloneReturnToFeed", sess.standaloneReturnToFeed);
				return obj.toString();
			} catch (Throwable ignored) {
				return "";
			}
		}

		@JavascriptInterface
		public boolean consumeJustReturnedToFeed() {
			long ts = justReturnedToMainFeedUptimeMs;
			if (ts <= 0L) return false;
			long dt = SystemClock.uptimeMillis() - ts;
			if (dt >= 0L && dt <= 12_000L) {
				justReturnedToMainFeedUptimeMs = 0L;
				return true;
			}
			justReturnedToMainFeedUptimeMs = 0L;
			return false;
		}

		@JavascriptInterface
		public void onExactSeekApplied(long appliedPositionMs) {
			ExactResumeSession sess = activeExactResumeSession;
			if (sess != null) {
				sess.seekConsumed = true;
				Log.i("[" + MODULE_VER + "] WebBrowserFragment: Exact-Resume seek applied -> "
						+ appliedPositionMs + "ms (standaloneReturn=" + sess.standaloneReturnToFeed + ")");
			}
		}

		@JavascriptInterface
		public void onExactVideoState(String canonicalUrl, String feedUrl, String platform,
									  long positionMs, long durationMs, boolean flushNow) {
			PermataMediaService.updateWebExactResumeState(
					appCtx, canonicalUrl, feedUrl, platform, positionMs, durationMs, flushNow);
		}

		@JavascriptInterface
		public void onExactResumeCleared(String reason) {
			if (activeExactResumeSession != null) {
				activeExactResumeSession = null;
				Log.i("[" + MODULE_VER + "] WebBrowserFragment: Exact-Resume session cleared | reason=" + reason);
			}
		}

		@JavascriptInterface
		public void onResumedClipFinished(String mainFeedUrl, String platform, String reason) {
			ExactResumeSession sess = activeExactResumeSession;
			String targetFeed = (mainFeedUrl != null && mainFeedUrl.startsWith("http"))
					? mainFeedUrl.trim()
					: ((sess != null && sess.mainFeedUrl.startsWith("http")) ? sess.mainFeedUrl : "");
			if (sess == null || !sess.standaloneReturnToFeed || targetFeed.isEmpty()) {
				return;
			}
			activeExactResumeSession = null;
			justReturnedToMainFeedUptimeMs = SystemClock.uptimeMillis();
			PermataMediaService.resetWebExactResumeToFeed(appCtx, targetFeed);
			final String feedToLoad = targetFeed;
			final String platLabel = (platform != null) ? platform : "";
			final String why = (reason != null) ? reason : "finished";
			new Handler(Looper.getMainLooper()).post(() -> {
				PermataWebView wv = wvRef.get();
				if (wv == null || !wv.isAttachedToWindow()) {
					wv = getActiveBrowserWebView();
				}
				if (wv == null || !wv.isAttachedToWindow()) return;
				activeBrowserUrl = feedToLoad;
				Log.i("[" + MODULE_VER + "] WebBrowserFragment: Exact-Resume clip finished (" + why
						+ ", platform=" + platLabel + ") -> Auto-returning to normal main page: " + feedToLoad);
				if (wv.isCar()) {
					PermataMediaService.prepareWebMediaAudio(wv.getContext());
				}
				wv.loadUrl(feedToLoad);
				WeakReference<WebBrowserFragment> fragRef = activeBrowserFragmentRef;
				WebBrowserFragment frag = (fragRef != null) ? fragRef.get() : null;
				if (frag != null) {
					frag.notifyContentChanged();
				}
			});
		}
	}

	@Keep
	public static boolean hasLiveBrowserWebPage() {
		return getActiveBrowserWebView() != null
				&& activeBrowserUrl != null
				&& !activeBrowserUrl.trim().isEmpty();
	}

	private static void notifyBrowserMediaLayerHidden(@NonNull PermataWebView bWv, boolean hidden) {
		try {
			bWv.evaluateJavascript(
					"window.__permataLayerHidden=" + hidden + ";" +
					"if(window.__permataMediaEngineV65&&window.__permataMediaEngineV65.setLayerHidden){" +
					"window.__permataMediaEngineV65.setLayerHidden(" + hidden + ");}",
					null);
		} catch (Exception ignored) {}
	}

	private static void notifyBrowserSurfaceResumed(@NonNull PermataWebView bWv) {
		try {
			bWv.evaluateJavascript(
					"if(window.__permataMediaEngineV65&&window.__permataMediaEngineV65.onSurfaceResumed){" +
					"window.__permataMediaEngineV65.onSurfaceResumed();}",
					null);
		} catch (Exception ignored) {}
	}

	private static void triggerOffscreenMediaPrune(@NonNull PermataWebView bWv,
												   boolean aggressive,
												   @NonNull String reason) {
		if (!bWv.isAttachedToWindow()) return;
		try {
			bWv.evaluateJavascript(
					"(function(){if(window.__permataMediaEngineV65&&window.__permataMediaEngineV65.pruneOffscreenMedia){" +
					"return window.__permataMediaEngineV65.pruneOffscreenMedia(" + aggressive + ");}return 'NO_ENGINE';})();",
					val -> {
						if (val != null && val.contains("PRUNED:") && !val.contains("PRUNED:0/")) {
							Log.i("[" + MODULE_VER + "] [MEM_HYGIENE] Offscreen media prune | reason=" + reason
									+ ", aggressive=" + aggressive + ", result=" + val);
						}
					});
		} catch (Exception ignored) {}
	}

	@Override
	public void onCarMemoryPressure(int level, long availMemMb, @NonNull String source) {
		if (this instanceof YoutubeFragment) return;
		Runnable task = () -> handleCarMemoryPressureOnMain(level, availMemMb, source);
		if (Looper.myLooper() == Looper.getMainLooper()) {
			task.run();
		} else {
			mainHandler.post(task);
		}
	}

	private void handleCarMemoryPressureOnMain(int level, long availMemMb, @NonNull String source) {
		if (!isAdded() || getView() == null) return;
		long now = SystemClock.uptimeMillis();
		PermataWebView cWv = this.cockpitWebView;
		PermataWebView bWv = getBrowserWebView();
		boolean webAudioActive = (PermataApplication.getMediaCrown() == PermataApplication.CROWN_WEB);

		if (level >= 2) {
			if ((now - lastMemHygieneL2Ms) < MEM_HYGIENE_L2_COOLDOWN_MS) return;
			lastMemHygieneL2Ms = now;
			lastMemHygieneL1Ms = now;
			boolean unloadedBgWeb = false;

			// Trim in-memory (RAM-only) Chromium caches on both WebViews without touching disk cache
			if (cWv != null && cWv.isAttachedToWindow()) {
				try { cWv.clearCache(false); } catch (Throwable ignored) {}
				if (!showingCockpit || isHidden()) {
					cWv.setWebRendererPriority(false);
				}
			}
			if (bWv != null && bWv.isAttachedToWindow()) {
				try { bWv.clearCache(false); } catch (Throwable ignored) {}
				if (showingCockpit && browserHasLoadedUrl) {
					if (!webAudioActive) {
						// Idle hidden browserWebView under critical RAM pressure: unload to about:blank to protect AA projection
						cancelBgBrowserIdleDemote();
						cancelBgWakeSleep();
						bWv.stopLoading();
						bWv.onPause();
						bWv.loadUrl("about:blank");
						bWv.clearHistory();
						bWv.setWebRendererPriority(false);
						bWv.setVisibility(View.GONE);
						browserHasLoadedUrl = false;
						activeBrowserUrl = null;
						unloadedBgWeb = true;
					} else {
						// Active background audio playing: preserve playback while aggressively pruning all non-active video buffers
						triggerOffscreenMediaPrune(bWv, true, "mem_L2:" + source);
					}
				} else if (!showingCockpit && browserHasLoadedUrl) {
					triggerOffscreenMediaPrune(bWv, false, "mem_L2_fg:" + source);
				}
			}
			Log.w("[" + MODULE_VER + "] [MEM_HYGIENE] Level-2 CRITICAL defense | src=" + source
					+ ", availMb=" + availMemMb
					+ ", showingCockpit=" + showingCockpit
					+ ", webAudio=" + webAudioActive
					+ ", unloadedBgWeb=" + unloadedBgWeb);
		} else if (level == 1) {
			if ((now - lastMemHygieneL1Ms) < MEM_HYGIENE_L1_COOLDOWN_MS) return;
			lastMemHygieneL1Ms = now;
			boolean demotedGone = false;

			if (showingCockpit) {
				if (bWv != null && bWv.isAttachedToWindow() && browserHasLoadedUrl) {
					try { bWv.clearCache(false); } catch (Throwable ignored) {}
					triggerOffscreenMediaPrune(bWv, false, "mem_L1:" + source);
					if (!webAudioActive && bWv.getVisibility() == View.INVISIBLE) {
						bWv.setWebRendererPriority(false);
						bWv.setVisibility(View.GONE);
						demotedGone = true;
					}
				}
			} else if (cWv != null && cWv.isAttachedToWindow()) {
				try { cWv.clearCache(false); } catch (Throwable ignored) {}
				cWv.setWebRendererPriority(false);
			}
			Log.i("[" + MODULE_VER + "] [MEM_HYGIENE] Level-1 trim | src=" + source
					+ ", availMb=" + availMemMb
					+ ", showingCockpit=" + showingCockpit
					+ ", webAudio=" + webAudioActive
					+ ", demotedGone=" + demotedGone);
		}
	}

	private void ensureBrowserBarsVisibleIfNotFullScreen(@NonNull PermataWebView bWv) {
		Context ctx = getContext();
		if (ctx == null) return;
		MainActivityDelegate.getActivityDelegate(ctx).onSuccess(a -> a.post(() -> {
			if (isHidden() || showingCockpit || a.getActiveFragment() != this) return;
			if (webCinemaBarsHidden) return;
			PermataChromeClient chrome = bWv.getWebChromeClient();
			if (chrome != null && chrome.isFullScreen()) return;
			BodyLayout body = a.getBody();
			boolean nativeVideo = (body != null) && (body.isVideoMode() || body.isBothMode());
			if (!nativeVideo && a.isVideoMode()) {
				a.setVideoMode(false, null);
			}
			if (a.isBarsHidden()) {
				a.setBarsHidden(false);
			}
		}));
	}

	@Keep
	public static void pauseActiveBrowserWebMedia(@Nullable String reason) {
		final PermataWebView wv = getActiveBrowserWebView();
		if (wv == null) return;
		Runnable task = () -> {
			PermataWebView cur = getActiveBrowserWebView();
			if (cur == null) return;
			try {
				cur.evaluateJavascript(
						"(function() { " +
						"  window.__permataUserPausedMs = Date.now(); " +
						"  var pausedAny = false; " +
						"  document.querySelectorAll('video, audio').forEach(function(media) { " +
						"    if (!media.paused) { media.pause(); pausedAny = true; } " +
						"  }); " +
						"  return pausedAny; " +
						"})();",
						val -> {
							if ("true".equals(val)) {
								Log.i("[" + MODULE_VER + "] WebBrowserFragment: Background WebBrowser media paused | reason=" + reason);
							}
						});
			} catch (Exception ignored) {}
		};
		if (Looper.myLooper() == Looper.getMainLooper()) {
			task.run();
		} else {
			wv.post(task);
		}
	}

	private void exitWebFullScreenOnly(@NonNull PermataWebView v, boolean rememberFullScreen) {
		PermataChromeClient chrome = v.getWebChromeClient();
		if (chrome != null) {
			if (chrome.isFullScreen()) {
				chrome.forceExitFullScreen();
				if (rememberFullScreen) fullScreenOnResume = BuildConfig.AUTO;
			} else if (rememberFullScreen) {
				fullScreenOnResume = false;
			}
		}
	}

	private static void destroyWebViewSafely(@Nullable PermataWebView v) {
		if (v == null) return;
		PermataChromeClient chrome = v.getWebChromeClient();
		if (chrome != null) chrome.forceExitFullScreen();

		v.stopLoading();
		v.onPause();
		v.loadUrl("about:blank");
		v.clearHistory();

		if (v.getParent() instanceof ViewGroup parent) {
			parent.removeView(v);
		}
		v.removeAllViews();
		v.destroy();
	}

	@Override
	public void onDestroyView() {
		if (memListenerRegistered) {
			CarSmartRenderEngine.get().removeMemoryPressureListener(this);
			memListenerRegistered = false;
		}
		MainActivityDelegate.getActivityDelegate(requireContext()).onSuccess(this::unregisterListeners);
		cancelBgBrowserIdleDemote();
		cancelBgWakeSleep();
		releasePendingGestureAudioFlush();
		cockpitStateGen++;
		browserResumeGen++;
		browserUrlLoadGen++;
		pendingDeferredUrlLoad = false;
		activeExactResumeSession = null;
		try {
			Context ctxNow = getContext();
			if (ctxNow != null) PermataMediaService.flushWebExactResumePosition(ctxNow);
		} catch (Throwable ignored) {}
		cockpitWebViewPaused = false;
		mainHandler.removeCallbacksAndMessages(null);

		if (!(this instanceof YoutubeFragment)) {
			updateUrlBarHomeButton(false);
			if (cockpitBridge != null) {
				cockpitBridge.syncCockpitFullScreenToActivity(false);
				cockpitBridge.detachFromEngine();
				cockpitBridge = null;
			}
			if (cockpitWebView != null) {
				Log.i("Safely detaching and destroying dedicated Cockpit PermataWebView.");
				cockpitWebView.removeJavascriptInterface(StandbyBridge.JS_NAME);
				cockpitWebView.setStandbyBridge(null);
				destroyWebViewSafely(cockpitWebView);
				cockpitWebView = null;
			}
		}

		PermataWebView bWv = getBrowserWebView();
		if (bWv != null) {
			WeakReference<WebBrowserFragment> fragRef = activeBrowserFragmentRef;
			if (fragRef != null && fragRef.get() == this) {
				activeBrowserFragmentRef = null;
			}
			WeakReference<PermataWebView> ytRef = activeYoutubeWebViewRef;
			if (ytRef != null && ytRef.get() == bWv) {
				activeYoutubeWebViewRef = null;
			}
			WeakReference<PermataWebView> curRef = activeBrowserWebViewRef;
			if (curRef != null && curRef.get() == bWv) {
				activeBrowserWebViewRef = null;
				activeBrowserUrl = null;
				if (PermataApplication.getMediaCrown() == PermataApplication.CROWN_WEB) {
					PermataApplication.setMediaCrown(PermataApplication.CROWN_IPTV);
				}
				PermataMediaService.clearWebMediaStateOnDestroy();
			}
			Log.i("Safely detaching and destroying PermataWebView to prevent render thread freeze.");
			destroyWebViewSafely(bWv);
		}

		browserHasLoadedUrl = false;
		webCinemaBarsHidden = false;
		showingCockpit = false;
		super.onDestroyView();
	}

	@Override
	public void onRefresh(BooleanConsumer refreshing) {
		PermataWebView v = getWebView();
		if (v != null) {
			PermataWebClient c = v.getWebViewClient();
			if (c != null) {
				c.startRefresh(v, refreshing);
				return;
			}
		}
		if (refreshing != null) refreshing.accept(false);
	}

	@Override
	public void switchingTo(ActivityFragment to) {
		super.switchingTo(to);
		if (this instanceof YoutubeFragment) return;

		if (webCinemaBarsHidden) {
			webCinemaBarsHidden = false;
			PermataWebView cinemaWv = getBrowserWebView();
			if (cinemaWv != null && cinemaWv.isAttachedToWindow()) {
				try {
					cinemaWv.evaluateJavascript(
							"(function(){var e=window.__permataMediaEngineV65;if(e&&e.disarmCinemaFullScreen)e.disarmCinemaFullScreen();})();",
							null);
				} catch (Throwable ignored) {}
			}
			Context ctx = getContext();
			if (ctx != null) {
				MainActivityDelegate.getActivityDelegate(ctx).onSuccess(a -> a.post(() -> {
					if (a.isWebCinemaFullScreen()) a.setWebCinemaFullScreen(false);
				}));
			}
		}
		updateUrlBarHomeButton(false);
		if (cockpitBridge != null) {
			cockpitBridge.syncCockpitFullScreenToActivity(false);
		}

		PermataWebView bWv = getBrowserWebView();
		if (bWv != null) {
			PermataChromeClient chrome = bWv.getWebChromeClient();
			if (chrome != null && chrome.isFullScreen()) {
				fullScreenOnResume = BuildConfig.AUTO;
				chrome.forceExitFullScreen();
			}
		}
	}

	@Override
	public void onPause() {
		super.onPause();
		if (isHidden()) return;

		if (!(this instanceof YoutubeFragment)) {
			// Option #3: Never stop native GPS; flush active trip & suspend Cockpit WebView cleanly.
			suspendCockpitWebView(true);
		}

		browserResumeGen++;
		PermataWebView bWv = getBrowserWebView();
		if (bWv != null && (!showingCockpit || (this instanceof YoutubeFragment))) {
			// Never pause active HTML5/YouTube media on Coolwalk/Activity onPause; only exit fullscreen overlay
			// and inform PermataWebClient that the surface is hidden so frame-drop checks pause cleanly.
			exitWebFullScreenOnly(bWv, true);
			if (!(this instanceof YoutubeFragment) && browserHasLoadedUrl) {
				notifyBrowserMediaLayerHidden(bWv, true);
			}
		}
	}

	@Override
	public void onResume() {
		super.onResume();
		if (isHidden()) return;

		if (this instanceof YoutubeFragment) {
			PermataWebView v = getBrowserWebView();
			if (v != null) v.onResume();
			return;
		}

		if (showingCockpit && cockpitWebView != null) {
			CarSmartRenderEngine.get().setCockpitVisible(true);
			PermataWebView bWvHidden = getBrowserWebView();
			int hiddenVis = browserHasLoadedUrl ? View.INVISIBLE : View.GONE;
			if (bWvHidden != null) {
				boolean alreadyDemotedGone = browserHasLoadedUrl && bWvHidden.getVisibility() == View.GONE
						&& PermataApplication.getMediaCrown() != PermataApplication.CROWN_WEB;
				if (!alreadyDemotedGone && bWvHidden.getVisibility() != hiddenVis) {
					bWvHidden.setVisibility(hiddenVis);
				}
				if (browserHasLoadedUrl) {
					notifyBrowserMediaLayerHidden(bWvHidden, true);
					if (bWvHidden.getVisibility() == View.INVISIBLE) {
						scheduleBgBrowserIdleDemote(bWvHidden, browserResumeGen);
					}
				}
			}
			cockpitWebView.setWebRendererPriority(true);
			resumeCockpitWebView(cockpitWebView);
			cockpitWebView.bringToFront();
			if (cockpitBridge != null) {
				if (cockpitBridge.consumePendingReload()) {
					cockpitWebView.clearCache(false);
					cockpitWebView.loadUrl(StandbyBridge.STANDBY_URL);
				} else {
					MainActivityDelegate.getActivityDelegate(getContext())
							.onSuccess(a -> StandbyBridge.applyCurrentPermataTheme(cockpitWebView, a));
				}
				cockpitBridge.onCockpitVisibilityChanged(true);
			}
			boolean wantFs = (cockpitBridge != null)
					? cockpitBridge.isEffectiveCockpitFullScreen()
					: cockpitWebView.isCar();
			if (wantFs) {
				forceCockpitFullScreen(true);
			} else if (cockpitBridge != null) {
				cockpitBridge.syncCockpitFullScreenToActivity(true);
			}
			updateUrlBarHomeButton(false);
			return;
		}

		if (cockpitBridge != null) {
			cockpitBridge.syncCockpitFullScreenToActivity(false);
		}
		if (cockpitWebView != null && cockpitWebView.getVisibility() != View.GONE) {
			cockpitWebView.setVisibility(View.GONE);
		}
		suspendCockpitWebView(false);
		updateUrlBarHomeButton(true);

		cancelBgWakeSleep();
		PermataWebView bWv = getBrowserWebView();
		if (bWv == null) return;
		if (bWv.getAlpha() < 1.0f) bWv.setAlpha(1.0f);
		if (bWv.getVisibility() != View.VISIBLE) bWv.setVisibility(View.VISIBLE);
		bWv.setWebRendererPriority(true);
		bWv.onResume();
		if (bWv.isCar() && browserHasLoadedUrl) {
			PermataMediaService.prepareWebMediaAudio(bWv.getContext());
		}
		bWv.invalidate();
		bWv.postInvalidateOnAnimation();
		bWv.requestLayout();
		notifyBrowserMediaLayerHidden(bWv, false);
		final int resumeGen = ++browserResumeGen;
		if (bWv.isCar()) {
			mainHandler.postDelayed(() -> {
				if (browserResumeGen == resumeGen && !showingCockpit && !isHidden()
						&& isResumed() && bWv.isAttachedToWindow()) {
					if (browserHasLoadedUrl) {
						PermataMediaService.prepareWebMediaAudio(bWv.getContext());
					}
					if (!pendingDeferredUrlLoad && browserHasLoadedUrl
							&& activeBrowserUrl != null && activeBrowserUrl.startsWith("http")) {
						String curLive = bWv.getUrl();
						if (curLive == null || curLive.trim().isEmpty() || "about:blank".equalsIgnoreCase(curLive)) {
							Log.i("[" + MODULE_VER + "] WebBrowserFragment: Self-healing blank WebView on resume -> " + activeBrowserUrl);
							bWv.loadUrl(activeBrowserUrl);
							notifyContentChanged();
						}
					}
					bWv.invalidate();
					bWv.postInvalidateOnAnimation();
					notifyBrowserSurfaceResumed(bWv);
				}
			}, 160L);
		}
		if (!fullScreenOnResume) {
			ensureBrowserBarsVisibleIfNotFullScreen(bWv);
		}

		if (!BuildConfig.AUTO || !fullScreenOnResume) return;
		fullScreenOnResume = false;
		MainActivityDelegate.getActivityDelegate(getContext()).onSuccess(a -> a.post(() -> {
			if (isHidden() || !isResumed() || showingCockpit || !bWv.isShown()) return;
			PermataChromeClient chrome = bWv.getWebChromeClient();
			if (chrome != null) chrome.enterFullScreen();
		}));
	}

	@Override
	public void onHiddenChanged(boolean hidden) {
		super.onHiddenChanged(hidden);
		if (this instanceof YoutubeFragment) return;

		PermataWebView bWv = getBrowserWebView();
		PermataWebView cWv = this.cockpitWebView;

		if (hidden) {
			cancelBgBrowserIdleDemote();
			cancelBgWakeSleep();
			releasePendingGestureAudioFlush();
			browserResumeGen++;
			// Option #3: Keep CockpitTelemetryEngine running in background & cockpitWebView alive in RAM;
			// flush active trip checkpoint and suspend Cockpit WebView cleanly.
			CarSmartRenderEngine.get().setCockpitVisible(false);
			CarSmartRenderEngine.get().setVideoPlaybackActive(false, "web_video");
			if (webCinemaBarsHidden) {
				webCinemaBarsHidden = false;
				if (bWv != null && bWv.isAttachedToWindow()) {
					try {
						bWv.evaluateJavascript(
								"(function(){var e=window.__permataMediaEngineV65;if(e&&e.disarmCinemaFullScreen)e.disarmCinemaFullScreen();})();",
								null);
					} catch (Throwable ignored) {}
				}
				Context ctx = getContext();
				if (ctx != null) {
					MainActivityDelegate.getActivityDelegate(ctx).onSuccess(a -> a.post(() -> {
						if (a.isWebCinemaFullScreen()) a.setWebCinemaFullScreen(false);
					}));
				}
			}
			updateUrlBarHomeButton(false);
			forceCockpitFullScreen(false);
			if (cWv != null) {
				cWv.setWebRendererPriority(false);
				if (cWv.getVisibility() != View.GONE) {
					cWv.setVisibility(View.GONE);
				}
			}
			suspendCockpitWebView(true);
			if (bWv != null) {
				// Keep playing WebBrowser media alive across tab switches (to YouTube/IPTV/Local/Favorites);
				// playback only stops when the user intentionally starts another media producer.
				exitWebFullScreenOnly(bWv, !showingCockpit);
				boolean webAudioActive = (PermataApplication.getMediaCrown() == PermataApplication.CROWN_WEB);
				bWv.setWebRendererPriority(webAudioActive);
				if (bWv.getVisibility() != View.GONE) {
					bWv.setVisibility(View.GONE);
				}
				notifyBrowserMediaLayerHidden(bWv, true);
			}
		} else {
			if (showingCockpit && cWv != null) {
				showCockpitLayer();
				return;
			}
			CarSmartRenderEngine.get().setCockpitVisible(false);
			if (cWv != null) {
				cWv.setWebRendererPriority(false);
				if (cWv.getVisibility() != View.GONE) {
					cWv.setVisibility(View.GONE);
				}
			}
			suspendCockpitWebView(false);
			cancelBgWakeSleep();
			if (bWv == null) return;
			if (bWv.getAlpha() < 1.0f) bWv.setAlpha(1.0f);
			if (bWv.getVisibility() != View.VISIBLE) {
				bWv.setVisibility(View.VISIBLE);
			}
			bWv.setWebRendererPriority(true);
			bWv.onResume();
			notifyBrowserMediaLayerHidden(bWv, false);
			bWv.invalidate();
			bWv.requestLayout();
			updateUrlBarHomeButton(true);
			if (BuildConfig.AUTO && fullScreenOnResume) {
				fullScreenOnResume = false;
				MainActivityDelegate.getActivityDelegate(getContext()).onSuccess(a -> a.post(() -> {
					if (isHidden() || !isResumed() || showingCockpit || !bWv.isShown()) return;
					PermataChromeClient chrome = bWv.getWebChromeClient();
					if (chrome != null) chrome.enterFullScreen();
				}));
			}
		}
	}

	protected void registerListeners(MainActivityDelegate a) {
		a.addBroadcastListener(this,
				MainActivityListener.ACTIVITY_DESTROY
						| MainActivityListener.FRAGMENT_CONTENT_CHANGED
						| MainActivityListener.FRAGMENT_CHANGED);
		if (!(this instanceof YoutubeFragment)) {
			ToolBarView tb = a.getToolBar();
			if (tb != null && watchedToolBar != tb) {
				if (watchedToolBar != null) {
					watchedToolBar.removeOnLayoutChangeListener(toolBarLayoutListener);
				}
				watchedToolBar = tb;
				tb.addOnLayoutChangeListener(toolBarLayoutListener);
			}
			if (!showingCockpit && !isHidden() && isAdded()) {
				updateUrlBarHomeButton(true);
			}
		}
	}

	protected void unregisterListeners(MainActivityDelegate a) {
		if (watchedToolBar != null) {
			watchedToolBar.removeOnLayoutChangeListener(toolBarLayoutListener);
			removeUrlBarHomeButton(watchedToolBar);
			watchedToolBar = null;
		}
		PermataWebView bWv = (this instanceof YoutubeFragment) ? getWebView() : getBrowserWebView();
		PermataWebView cWv = this.cockpitWebView;
		WebBrowserAddon addon = getAddon();
		a.removeBroadcastListener(this);
		if (addon != null) {
			if (bWv != null) addon.getPreferenceStore().removeBroadcastListener(bWv);
			if (cWv != null) addon.getPreferenceStore().removeBroadcastListener(cWv);
		}
	}

	@Override
	public void onActivityEvent(MainActivityDelegate a, long e) {
		if (e == ACTIVITY_DESTROY) {
			unregisterListeners(a);
		} else if (!(this instanceof YoutubeFragment)
				&& (e == FRAGMENT_CONTENT_CHANGED || e == FRAGMENT_CHANGED)) {
			if (showingCockpit && a.isCockpitFullScreen()) {
				a.enforceCockpitFullScreenBars();
			} else if (!showingCockpit && webCinemaBarsHidden && a.isWebCinemaFullScreen()) {
				a.enforceWebCinemaFullScreenBars();
				return;
			}
			boolean showHome = (a.getActiveFragment() == this) && !showingCockpit && !isHidden() && isAdded();
			updateUrlBarHomeButton(showHome);
		}
	}

	@Override
	public void setInput(Object input) {
		loadUrl(input.toString());
	}

	public void loadUrl(String url) {
		if (Uri.parse(url).getScheme() == null) {
			url = getSearchUrl() + url;
		}

		if (!(this instanceof YoutubeFragment) && StandbyBridge.isStandbyUrl(url)) {
			if (cockpitWebView != null) {
				showCockpitLayer();
			} else {
				pendingUrl = StandbyBridge.STANDBY_URL;
			}
			return;
		}

		PermataWebView bWv = getBrowserWebView();

		if (bWv != null) {
			if (!(this instanceof YoutubeFragment) && isYoutubeUri(Uri.parse(url)) &&
					AddonManager.get().hasAddon(my.app.permata.R.id.youtube_fragment)) {
				String u = url;
				MainActivityDelegate.getActivityDelegate(requireContext()).onSuccess(a -> {
					if (a.showFragment(my.app.permata.R.id.youtube_fragment) instanceof YoutubeFragment f)
						f.loadUrl(u);
				});
			} else if (this instanceof YoutubeFragment) {
				bWv.loadUrl(url);
			} else {
				activeExactResumeSession = null;
				showBrowserLayer(url);
			}
		} else {
			if (!(this instanceof YoutubeFragment)) {
				pendingUrl = url;
			}
			WebBrowserAddon addon = AddonManager.get().getAddon(WebBrowserAddon.class);
			if (addon != null && !StandbyBridge.isStandbyUrl(url)) addon.setLastUrl(url);
		}
	}

	@Nullable
	public String getUrl() {
		if (!(this instanceof YoutubeFragment) && showingCockpit) {
			return StandbyBridge.STANDBY_URL;
		}
		WebView v = (this instanceof YoutubeFragment) ? getWebView() : getBrowserWebView();
		return (v == null) ? null : v.getUrl();
	}

	@Override
	public boolean isRootPage() {
		if (!(this instanceof YoutubeFragment)) {
			if (showingCockpit) {
				return cockpitBridge == null || !cockpitBridge.isEffectiveCockpitFullScreen();
			}
			return false;
		}
		PermataWebView v = getBrowserWebView();
		if ((v == null) || (v.getWebChromeClient() == null)) return true;
		return !v.getWebChromeClient().isFullScreen() && !v.canGoBack();
	}

	@Override
	public boolean onBackPressed() {
		if (!(this instanceof YoutubeFragment)) {
			if (showingCockpit) {
				if (cockpitBridge != null && cockpitBridge.isEffectiveCockpitFullScreen()) {
					Context ctx = getContext();
					if (ctx != null) {
						MainActivityDelegate.getActivityDelegate(ctx).onSuccess(a -> {
							if (a.isCockpitFullScreen()) {
								cockpitBridge.setCockpitFullScreen(false);
								if (cockpitWebView != null) {
									cockpitWebView.evaluateJavascript(
											"if(window.PermataCockpit&&window.PermataCockpit.onFullScreenChanged){window.PermataCockpit.onFullScreenChanged(false);}",
											null);
								}
							}
						});
						return true;
					}
				}
				return false;
			}
			PermataWebView bWv = getBrowserWebView();
			if (bWv != null) {
				PermataChromeClient chrome = bWv.getWebChromeClient();
				if (chrome != null && chrome.isFullScreen()) {
					chrome.forceExitFullScreen();
					return true;
				}
				if (webCinemaBarsHidden) {
					try {
						setWebCinemaMode(bWv, false);
					} catch (Throwable t) {
						Log.e(t, "[" + MODULE_VER + "] WebBrowserFragment: onBackPressed exit cinema failed");
					}
					return true;
				}
				if ((SystemClock.uptimeMillis() - lastWebCinemaExitMs) < 350L) {
					return true;
				}
				if (bWv.canGoBack()) {
					bWv.goBack();
					return true;
				}
			}
			if (cockpitWebView != null) {
				showCockpitLayer();
				return true;
			}
			return false;
		}

		PermataWebView v = getWebView();
		if (v == null) return false;
		PermataChromeClient chrome = v.getWebChromeClient();

		if ((chrome != null) && chrome.isFullScreen()) {
			chrome.forceExitFullScreen();
			return true;
		}

		if (v.canGoBack()) {
			v.goBack();
			return true;
		}

		return false;
	}

	@Override
	public ToolBarView.Mediator getToolBarMediator() {
		return WebToolBarMediator.getInstance();
	}

	@Nullable
	protected WebBrowserAddon getAddon() {
		return AddonManager.get().getAddon(WebBrowserAddon.class);
	}

	@Nullable
	private PermataWebView getBrowserWebView() {
		View v = getView();
		return (v != null) ? v.findViewById(R.id.browserWebView) : null;
	}

	@Nullable
	public PermataWebView getWebView() {
		if (!(this instanceof YoutubeFragment) && showingCockpit && cockpitWebView != null) {
			return cockpitWebView;
		}
		return getBrowserWebView();
	}

	@Override
	public void contributeToNavBarMenu(OverlayMenu.Builder b) {
		WebBrowserAddon a = getAddon();
		PermataWebView v = getWebView();
		if ((a == null) || (v == null)) return;

		Context ctx = dynCtx(requireContext());
		Resources res = ctx.getResources();
		Resources.Theme theme = ctx.getTheme();
		if (!(this instanceof YoutubeFragment)) {
			if (!showingCockpit) {
				if (webCinemaBarsHidden) {
					b.addItem(MENU_ID_EXIT_CINEMA_FS,
							ResourcesCompat.getDrawable(res, R.drawable.fullscreen_exit, theme),
							"Show Bars (Exit Full Screen)").setHandler(this);
				}
				b.addItem(MENU_ID_STANDBY_HOME,
						ResourcesCompat.getDrawable(res, R.drawable.standby_home, theme),
						"Standby Home").setHandler(this);
			} else if (browserHasLoadedUrl) {
				b.addItem(MENU_ID_RESUME_WEB,
						ResourcesCompat.getDrawable(res, R.drawable.desktop, theme),
						"Resume Web Page").setHandler(this);
			}
		}

		b.addItem(my.app.permata.R.id.refresh,
				ResourcesCompat.getDrawable(res, my.app.permata.R.drawable.refresh, theme),
				res.getString(my.app.permata.R.string.refresh)).setHandler(this);

		if (isDesktopVersionSupported()) {
			b.addItem(R.id.desktop_version,
							ResourcesCompat.getDrawable(res, R.drawable.desktop, theme),
							res.getString(R.string.desktop_version)).setChecked(a.isDesktopVersion())
					.setHandler(this);
		}

		PermataChromeClient chrome = v.getWebChromeClient();
		if (chrome == null) return;

		if ((this instanceof YoutubeFragment) || !showingCockpit) {
			if (!chrome.isFullScreen()) {
				if (chrome.canEnterFullScreen()) {
					b.addItem(R.id.fullscreen,
							ResourcesCompat.getDrawable(res, R.drawable.fullscreen, theme),
							res.getString(R.string.full_screen)).setHandler(this);
				}
			} else {
				b.addItem(R.id.fullscreen_exit,
						ResourcesCompat.getDrawable(res, R.drawable.fullscreen_exit, theme),
						res.getString(R.string.full_screen_exit)).setHandler(this);
			}
		}

		b.addItem(my.app.permata.R.id.bookmarks,
				ResourcesCompat.getDrawable(res, my.app.permata.R.drawable.bookmark_filled, theme),
				res.getText(my.app.permata.R.string.bookmarks)).setSubmenu(this::bookmarksMenu);
	}

	protected boolean isDesktopVersionSupported() {
		return true;
	}

	@Override
	public boolean menuItemSelected(OverlayMenuItem item) {
		PermataWebView v = getWebView();
		if (v == null) return false;

		int id = item.getItemId();

		if (id == MENU_ID_EXIT_CINEMA_FS) {
			PermataWebView bWv = getBrowserWebView();
			if (bWv != null) setWebCinemaMode(bWv, false);
			return true;
		} else if (id == MENU_ID_STANDBY_HOME) {
			showCockpitLayer();
			return true;
		} else if (id == MENU_ID_RESUME_WEB) {
			resumeBackgroundWebPage();
			return true;
		} else if (id == my.app.permata.R.id.refresh) {
			v.reload();
			return true;
		} else if (id == R.id.desktop_version) {
			WebBrowserAddon addon = getAddon();
			if (addon != null) addon.setDesktopVersion(!addon.isDesktopVersion());
			return true;
		} else if (id == R.id.fullscreen || id == R.id.fullscreen_exit) {
			PermataChromeClient chrome = v.getWebChromeClient();
			if (chrome == null) return false;
			if (id == R.id.fullscreen) chrome.enterFullScreen();
			else chrome.forceExitFullScreen();
			return true;
		}

		return false;
	}

	public void bookmarksMenu(OverlayMenu.Builder b) {
		WebBrowserAddon a = getAddon();
		if (a == null) return;

		b.addItem(my.app.permata.R.id.bookmark_create, my.app.permata.R.string.create_bookmark)
				.setSubmenu(this::createBookmark);
		int i = 0;

		for (Map.Entry<String, String> e : a.getBookmarks().entrySet()) {
			b.addItem(UiUtils.getArrayItemId(i++), e.getValue()).setData(e.getKey())
					.setHandler(this::bookmarkSelected);
		}
	}

	private void createBookmark(OverlayMenu.Builder b) {
		PermataWebView v = getWebView();
		if (v == null) return;
		PreferenceStore store = new BasicPreferenceStore();
		PreferenceStore.Pref<Supplier<String>> name = PreferenceStore.Pref.s("name", v.getTitle());
		PreferenceStore.Pref<Supplier<String>> url = PreferenceStore.Pref.s("url", v.getUrl());

		PreferenceSet set = new PreferenceSet();
		set.addStringPref(o -> {
			o.store = store;
			o.pref = name;
			o.title = my.app.permata.R.string.bookmark_name;
		});
		set.addStringPref(o -> {
			o.store = store;
			o.pref = url;
			o.title = R.string.url;
		});

		set.addToMenu(b, true);
		b.setCloseHandlerHandler(m -> {
			WebBrowserAddon a = getAddon();
			if (a != null) a.addBookmark(store.getStringPref(name), store.getStringPref(url));
		});
	}

	private boolean bookmarkSelected(OverlayMenuItem item) {
		if (item.isLongClick()) {
			String url = item.getData();
			item.getMenu().show(b ->
					b.addItem(my.app.permata.R.id.bookmark_remove, my.app.permata.R.string.remove_bookmark)
							.setHandler(i -> {
								WebBrowserAddon a = getAddon();
								if (a != null) a.removeBookmark(url);
								return true;
							})
			);
		} else {
			loadUrl(item.getData());
		}

		return true;
	}

	@Override
	public boolean isVoiceCommandsSupported() {
		return true;
	}

	@Override
	public void voiceCommand(VoiceCommand cmd) {
		String q = cmd.getQuery();

		if (cmd.isOpen()) {
			WebBrowserAddon a = getAddon();
			if (a != null) {
				for (Map.Entry<String, String> e : a.getBookmarks().entrySet()) {
					if (q.equalsIgnoreCase(e.getValue())) {
						loadUrl(e.getKey());
						return;
					}
				}
			}
		}

		try {
			var encoded =
					(VERSION.SDK_INT >= VERSION_CODES.TIRAMISU) ? URLEncoder.encode(q,
							StandardCharsets.UTF_8) :
							URLEncoder.encode(q, "UTF-8");
			var u = getSearchUrl() + encoded;
			loadUrl(u);
		} catch (UnsupportedEncodingException ex) {
			Log.e(ex, "Failed to encode query ", q);
		}
	}


	/**
	 * Injects or removes a 1-tap Cockpit Home button (R.drawable.standby_home) directly
	 * inside the Web Browser URL bar (ToolBarView) on the left of the URL input whenever
	 * browsing an external webpage. Automatically survives ToolBarView rebuilds from
	 * WebToolBarMediator / FRAGMENT_CONTENT_CHANGED / page redirects.
	 */
	private void updateUrlBarHomeButton(boolean show) {
		if (this instanceof YoutubeFragment) return;
		Context ctx = getContext();
		if (ctx == null) return;
		MainActivityDelegate.getActivityDelegate(ctx).onSuccess(a -> a.post(() -> {
			ToolBarView tb = a.getToolBar();
			if (tb == null) return;
			if (watchedToolBar != tb) {
				if (watchedToolBar != null) {
					watchedToolBar.removeOnLayoutChangeListener(toolBarLayoutListener);
				}
				watchedToolBar = tb;
				tb.addOnLayoutChangeListener(toolBarLayoutListener);
			}
			if (!show || showingCockpit || isHidden() || !isAdded() || a.getActiveFragment() != this) {
				removeUrlBarHomeButton(tb);
				return;
			}
			attachUrlBarHomeButton(tb);
		}));
	}

	private void attachUrlBarHomeButton(@NonNull ToolBarView tb) {
		View existing = tb.findViewById(URL_BAR_HOME_BTN_ID);
		if (existing != null) {
			if (existing.getVisibility() != View.VISIBLE) existing.setVisibility(View.VISIBLE);
			syncHomeButtonTintAndStyle(tb, existing, findFirstEditText(tb));
			return;
		}
		EditText urlBox = findFirstEditText(tb);
		if (urlBox == null) {
			// WebToolBarMediator may populate ToolBarView asynchronously on the next frame
			tb.postDelayed(() -> {
				if (!showingCockpit && !isHidden() && isAdded() && tb.findViewById(URL_BAR_HOME_BTN_ID) == null) {
					EditText retryUrl = findFirstEditText(tb);
					if (retryUrl != null) {
						insertHomeButtonBesideUrl(tb, retryUrl);
					}
				}
			}, 120L);
			return;
		}
		insertHomeButtonBesideUrl(tb, urlBox);
	}

	private void insertHomeButtonBesideUrl(@NonNull ToolBarView tb, @NonNull EditText urlBox) {
		if (tb.findViewById(URL_BAR_HOME_BTN_ID) != null) return;

		// Walk up past any 1-child input wrapper (e.g. TextInputLayout/FrameLayout) to the bar row container
		View urlAnchor = urlBox;
		while (urlAnchor.getParent() instanceof ViewGroup p && p != tb) {
			if (p.getChildCount() > 1
					&& (p instanceof ConstraintLayout || p instanceof LinearLayoutCompat || p instanceof LinearLayout)) {
				break;
			}
			urlAnchor = p;
		}
		if (!(urlAnchor.getParent() instanceof ViewGroup parent)) return;

		Context ctx = dynCtx(tb.getContext());
		AppCompatImageView btn = new AppCompatImageView(ctx);
		btn.setId(URL_BAR_HOME_BTN_ID);
		btn.setContentDescription("Cockpit Home");
		btn.setClickable(true);
		btn.setFocusable(true);
		btn.setScaleType(ImageView.ScaleType.FIT_CENTER);
		btn.setImageDrawable(ResourcesCompat.getDrawable(ctx.getResources(), R.drawable.standby_home, ctx.getTheme()));
		btn.setOnClickListener(v -> showCockpitLayer());

		int btnSize = UiUtils.toIntPx(ctx, 40);
		int pad = UiUtils.toIntPx(ctx, 7);
		ImageView refIcon = findSiblingImageView(parent, tb);
		if (refIcon != null) {
			ViewGroup.LayoutParams rlp = refIcon.getLayoutParams();
			if (rlp != null && rlp.width > 0 && rlp.height > 0) {
				btnSize = Math.max(UiUtils.toIntPx(ctx, 32), Math.min(rlp.width, rlp.height));
			} else if (refIcon.getHeight() > 0) {
				btnSize = Math.max(UiUtils.toIntPx(ctx, 32), refIcon.getHeight());
			} else if (tb.getHeight() > 0) {
				btnSize = Math.max(UiUtils.toIntPx(ctx, 32), Math.min(tb.getHeight(), UiUtils.toIntPx(ctx, 48)));
			}
			btn.setPadding(refIcon.getPaddingLeft(), refIcon.getPaddingTop(),
					refIcon.getPaddingRight(), refIcon.getPaddingBottom());
			if (refIcon.getBackground() != null && refIcon.getBackground().getConstantState() != null) {
				btn.setBackground(refIcon.getBackground().getConstantState().newDrawable(ctx.getResources(), ctx.getTheme()));
			}
		} else {
			btn.setPadding(pad, pad, pad, pad);
		}
		syncHomeButtonTintAndStyle(tb, btn, urlBox);

		if (parent instanceof ConstraintLayout && urlAnchor.getLayoutParams() instanceof ConstraintLayout.LayoutParams ulp) {
			if (urlAnchor.getId() == View.NO_ID) {
				urlAnchor.setId(View.generateViewId());
			}
			savedUrlAnchorId = urlAnchor.getId();
			savedUrlWidth = ulp.width;
			savedUrlStartToStart = ulp.startToStart;
			savedUrlStartToEnd = ulp.startToEnd;
			savedUrlLeftToLeft = ulp.leftToLeft;
			savedUrlLeftToRight = ulp.leftToRight;
			urlBarHomeSavedConstraints = true;

			ConstraintLayout.LayoutParams hlp = new ConstraintLayout.LayoutParams(btnSize, btnSize);
			hlp.topToTop = ConstraintLayout.LayoutParams.PARENT_ID;
			hlp.bottomToBottom = ConstraintLayout.LayoutParams.PARENT_ID;
			if (savedUrlStartToEnd != ConstraintLayout.LayoutParams.UNSET) {
				hlp.startToEnd = savedUrlStartToEnd;
			} else if (savedUrlStartToStart != ConstraintLayout.LayoutParams.UNSET) {
				hlp.startToStart = savedUrlStartToStart;
			} else if (savedUrlLeftToRight != ConstraintLayout.LayoutParams.UNSET) {
				hlp.leftToRight = savedUrlLeftToRight;
			} else {
				hlp.startToStart = ConstraintLayout.LayoutParams.PARENT_ID;
			}
			hlp.setMarginStart(UiUtils.toIntPx(ctx, 6));
			hlp.setMarginEnd(UiUtils.toIntPx(ctx, 4));

			ulp.startToStart = ConstraintLayout.LayoutParams.UNSET;
			ulp.startToEnd = URL_BAR_HOME_BTN_ID;
			ulp.leftToLeft = ConstraintLayout.LayoutParams.UNSET;
			ulp.leftToRight = ConstraintLayout.LayoutParams.UNSET;
			boolean hasEndAnchor = ulp.endToStart != ConstraintLayout.LayoutParams.UNSET
					|| ulp.endToEnd != ConstraintLayout.LayoutParams.UNSET
					|| ulp.rightToLeft != ConstraintLayout.LayoutParams.UNSET
					|| ulp.rightToRight != ConstraintLayout.LayoutParams.UNSET;
			if (hasEndAnchor && ulp.width == ViewGroup.LayoutParams.MATCH_PARENT) {
				ulp.width = 0;
			}

			parent.addView(btn, hlp);
			urlAnchor.setLayoutParams(ulp);
		} else if (parent instanceof LinearLayoutCompat) {
			int idx = Math.max(0, parent.indexOfChild(urlAnchor));
			LinearLayoutCompat.LayoutParams hlp = new LinearLayoutCompat.LayoutParams(btnSize, btnSize);
			hlp.gravity = android.view.Gravity.CENTER_VERTICAL;
			hlp.setMarginStart(UiUtils.toIntPx(ctx, 6));
			hlp.setMarginEnd(UiUtils.toIntPx(ctx, 4));
			parent.addView(btn, idx, hlp);
		} else if (parent instanceof LinearLayout) {
			int idx = Math.max(0, parent.indexOfChild(urlAnchor));
			LinearLayout.LayoutParams hlp = new LinearLayout.LayoutParams(btnSize, btnSize);
			hlp.gravity = android.view.Gravity.CENTER_VERTICAL;
			hlp.setMarginStart(UiUtils.toIntPx(ctx, 6));
			hlp.setMarginEnd(UiUtils.toIntPx(ctx, 4));
			parent.addView(btn, idx, hlp);
		} else {
			int idx = Math.max(0, parent.indexOfChild(urlAnchor));
			ViewGroup.LayoutParams hlp = new ViewGroup.LayoutParams(btnSize, btnSize);
			parent.addView(btn, idx, hlp);
		}

		parent.requestLayout();
		Log.i("[" + MODULE_VER + "] WebBrowserFragment: URL bar Cockpit Home button attached | parent="
				+ parent.getClass().getSimpleName() + ", anchor=" + urlAnchor.getClass().getSimpleName()
				+ ", btnSize=" + btnSize);
	}

	private void removeUrlBarHomeButton(@NonNull ToolBarView tb) {
		View btn = tb.findViewById(URL_BAR_HOME_BTN_ID);
		if (btn == null) {
			urlBarHomeSavedConstraints = false;
			savedUrlAnchorId = View.NO_ID;
			return;
		}
		if (btn.getParent() instanceof ViewGroup parent) {
			if (urlBarHomeSavedConstraints) {
				View anchor = (savedUrlAnchorId != View.NO_ID) ? parent.findViewById(savedUrlAnchorId) : findFirstEditText(parent);
				if (anchor != null && anchor.getLayoutParams() instanceof ConstraintLayout.LayoutParams ulp) {
					ulp.width = savedUrlWidth;
					ulp.startToStart = savedUrlStartToStart;
					ulp.startToEnd = savedUrlStartToEnd;
					ulp.leftToLeft = savedUrlLeftToLeft;
					ulp.leftToRight = savedUrlLeftToRight;
					anchor.setLayoutParams(ulp);
				}
				urlBarHomeSavedConstraints = false;
				savedUrlAnchorId = View.NO_ID;
			}
			parent.removeView(btn);
			parent.requestLayout();
		}
	}

	private void syncHomeButtonTintAndStyle(@NonNull ToolBarView tb, @NonNull View btn, @Nullable EditText urlBox) {
		if (!(btn instanceof ImageView iv)) return;
		ImageView refIcon = findSiblingImageView(tb, tb);
		if (refIcon != null) {
			if (refIcon.getImageTintList() != null) {
				iv.setImageTintList(refIcon.getImageTintList());
				return;
			}
			if (refIcon.getColorFilter() != null) {
				iv.setColorFilter(refIcon.getColorFilter());
				return;
			}
		}
		if (urlBox != null) {
			iv.setImageTintList(ColorStateList.valueOf(urlBox.getCurrentTextColor()));
		}
	}

	@Nullable
	private static EditText findFirstEditText(@Nullable View root) {
		if (root instanceof EditText et) return et;
		if (root instanceof ViewGroup vg) {
			for (int i = 0; i < vg.getChildCount(); i++) {
				EditText found = findFirstEditText(vg.getChildAt(i));
				if (found != null) return found;
			}
		}
		return null;
	}

	@Nullable
	private static ImageView findSiblingImageView(@NonNull ViewGroup primary, @NonNull ViewGroup fallback) {
		ImageView found = findImageViewExcluding(primary, URL_BAR_HOME_BTN_ID);
		if (found != null) return found;
		return (primary == fallback) ? null : findImageViewExcluding(fallback, URL_BAR_HOME_BTN_ID);
	}

	@Nullable
	private static ImageView findImageViewExcluding(@Nullable View root, int excludeId) {
		if (root instanceof ImageView iv && iv.getId() != excludeId) return iv;
		if (root instanceof ViewGroup vg) {
			for (int i = 0; i < vg.getChildCount(); i++) {
				ImageView found = findImageViewExcluding(vg.getChildAt(i), excludeId);
				if (found != null) return found;
			}
		}
		return null;
	}

	protected String getSearchUrl() {
		return "https://www.google.com/search?q=";
	}
}
