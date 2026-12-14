package my.app.permata.addon.web.yt;
// [PERMATA_VER] YTF-v3.4 | 2026-12-14 | Override getUrl() via getWebView() so Smart Resume, onSaveInstanceState, and onPlayableChanged read live YoutubeWebView URL

import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.support.v4.media.session.PlaybackStateCompat;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;

import androidx.annotation.Keep;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import java.util.Arrays;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;

import my.app.permata.PermataApplication;
import my.app.permata.addon.AddonManager;
import my.app.permata.addon.web.PermataChromeClient;
import my.app.permata.addon.web.PermataWebView;
import my.app.permata.addon.web.R;
import my.app.permata.addon.web.WebBrowserAddon;
import my.app.permata.addon.web.WebBrowserFragment;
import my.app.permata.media.engine.MediaEngine;
import my.app.permata.media.lib.MediaLib;
import my.app.permata.media.service.MediaSessionCallback;
import my.app.permata.media.service.PermataServiceUiBinder;
import my.app.permata.ui.activity.CarSmartRenderEngine;
import my.app.permata.ui.activity.MainActivityDelegate;
import my.app.permata.ui.view.BodyLayout;
import my.app.permata.ui.view.VideoView;
import my.app.utils.async.FutureSupplier;
import my.app.utils.function.LongSupplier;
import my.app.utils.log.Log;
import my.app.utils.pref.PreferenceStore;
import my.app.utils.pref.PreferenceStore.Pref;
import my.app.utils.pref.SharedPreferenceStore;
import my.app.utils.ui.fragment.ActivityFragment;
import my.app.utils.ui.view.ToolBarView;

/**
 * @author sklchan77
 */
@Keep
@SuppressWarnings("unused")
public class YoutubeFragment extends WebBrowserFragment implements PermataServiceUiBinder.Listener {
	public static final String MODULE_VER = "YTF-v3.4";
	private static final String DEFAULT_URL = "https://m.youtube.com";
	private static final String PROFILE_URL = "https://m.youtube.com/feed/you";
	private static final Set<String> DEFAULT_URLS = new HashSet<>(Arrays.asList(DEFAULT_URL, DEFAULT_URL + '/'));
	private static final Pref<LongSupplier> RESUME_POS = Pref.l("YT_RESUME_POS", 0L);
	private static final long YT_HEARTBEAT_TIMEOUT_MS = 1500L;
	private static final long YT_HEAL_COOLDOWN_MS = 15_000L;
	private static final String SUSPEND_YT_UI_ONLY_JS =
			"(function() { " +
			"  try { " +
			"    var id = 'permata-yt-pause-css'; " +
			"    var st = document.getElementById(id); " +
			"    if (!st) { " +
			"      st = document.createElement('style'); " +
			"      st.id = id; " +
			"      (document.head || document.documentElement).appendChild(st); " +
			"    } " +
			"    st.textContent = 'html.permata-yt-suspended *, html.permata-yt-suspended *::before, html.permata-yt-suspended *::after { animation-play-state: paused !important; transition: none !important; backdrop-filter: none !important; -webkit-backdrop-filter: none !important; }'; " +
			"    document.documentElement.classList.add('permata-yt-suspended'); " +
			"  } catch(e) {} " +
			"})();";
	private static final String SUSPEND_YT_JS =
			"(function() { " +
			"  try { " +
			"    var id = 'permata-yt-pause-css'; " +
			"    var st = document.getElementById(id); " +
			"    if (!st) { " +
			"      st = document.createElement('style'); " +
			"      st.id = id; " +
			"      (document.head || document.documentElement).appendChild(st); " +
			"    } " +
			"    st.textContent = 'html.permata-yt-suspended *, html.permata-yt-suspended *::before, html.permata-yt-suspended *::after { animation-play-state: paused !important; transition: none !important; backdrop-filter: none !important; -webkit-backdrop-filter: none !important; }'; " +
			"    document.documentElement.classList.add('permata-yt-suspended'); " +
			"    var p = document.getElementById('movie_player') || document.querySelector('.html5-video-player'); " +
			"    if (p && typeof p.pauseVideo === 'function') { try { p.pauseVideo(); } catch(e) {} } " +
			"    document.querySelectorAll('video, audio').forEach(function(media) { " +
			"      if (!media.paused) media.pause(); " +
			"    }); " +
			"  } catch(e) {} " +
			"})();";
	private static final String RESUME_YT_JS =
			"(function() { " +
			"  try { document.documentElement.classList.remove('permata-yt-suspended'); } catch(e) {} " +
			"  return 'ALIVE'; " +
			"})();";
	private final Handler ytHandler = new Handler(Looper.getMainLooper());
	private boolean playOnResume;
	private boolean ytWebViewPaused;
	private int ytStateGen;
	private long lastYtHealMs;

	@Override
	public int getFragmentId() {
		return my.app.permata.R.id.youtube_fragment;
	}

	@Nullable
	@Override
	public View onCreateView(@NonNull LayoutInflater inflater, @Nullable ViewGroup container, @Nullable Bundle savedInstanceState) {
		return inflater.inflate(R.layout.youtube, container, false);
	}

	@Override
	public void onViewCreated(@NonNull View view, @Nullable Bundle state) {
		YoutubeAddon addon = AddonManager.get().getAddon(YoutubeAddon.class);
		if (addon == null) return;
		Log.i("[YT][VER] YoutubeFragment=" + MODULE_VER);

		String url = (state != null) ? state.getString("url", DEFAULT_URL) : DEFAULT_URL;
		boolean pause = (state != null) && state.getBoolean("pause", false);
		PreferenceStore ps = addon.getPreferenceStore();
		long pos = ps.getLongPref(RESUME_POS);
		ps.removePref(RESUME_POS);
		MainActivityDelegate.getActivityDelegate(view.getContext()).onSuccess(a -> {
			YoutubeWebView webView = view.findViewById(R.id.ytWebView);
			VideoView videoView = view.findViewById(R.id.ytVideoView);
			if (webView == null) webView = a.findViewById(R.id.ytWebView);
			if (videoView == null) videoView = a.findViewById(R.id.ytVideoView);
			if (webView == null) return;
			YoutubeWebClient webClient = new YoutubeWebClient();
			YoutubeChromeClient chromeClient = new YoutubeChromeClient(webView, videoView);
			webView.init(addon, webClient, chromeClient);
			registerListeners(a);
			YoutubeWebView.Video v = (state != null) ? new YoutubeWebView.Video(url, pos, !pause) :
					a.isCarActivity() ? YoutubeWebView.takeOverVideo(a.getMediaSessionCallback(), webView) : null;
			if ((v == null) && (state == null)) {
				// Fresh start, e.g. the process was killed after Android Auto disconnected
				v = addon.getLastVideo();
				if (v != null) Log.i("Resuming the last video: ", v.url());
			}
			if (v != null) webView.reopen(v);
			else webView.loadUrl(DEFAULT_URL);
		});
	}

	@Nullable
	private MainActivityDelegate peekActivityDelegate() {
		if (getContext() == null) return null;
		FutureSupplier<MainActivityDelegate> f = MainActivityDelegate.getActivityDelegate(getContext());
		return (f.isDone() && !f.isFailed()) ? f.peek() : null;
	}

	@Override
	public void onSaveInstanceState(@NonNull Bundle state) {
		super.onSaveInstanceState(state);
		String url = getUrl();
		if (url != null) state.putString("url", url);
		WebBrowserAddon addon = getAddon();
		if (addon == null) return;
		MainActivityDelegate a = peekActivityDelegate();
		if (a == null) return;

		SharedPreferenceStore ps = addon.getPreferenceStore();
		MediaSessionCallback cb = a.getMediaSessionCallback();
		MediaEngine eng = cb.getEngine();

		if (eng instanceof YoutubeMediaEngine) {
			state.putBoolean("pause", !cb.isPlaying());
			eng.getPosition().onSuccess(pos -> ps.applyLongPref(RESUME_POS, pos));
		} else {
			ps.removePref(RESUME_POS);
		}
	}

	@Override
	public void onDestroyView() {
		ytStateGen++;
		ytWebViewPaused = false;
		ytHandler.removeCallbacksAndMessages(null);
		exitFullScreenIfNeeded();
		MainActivityDelegate a = peekActivityDelegate();
		if (a != null) {
			PermataServiceUiBinder b = a.getMediaServiceBinder();
			if (b != null && YoutubeMediaEngine.isYoutubeItem(b.getCurrentItem())) {
				b.getMediaSessionCallback().onStop();
			}
			unregisterListeners(a);
		}
		super.onDestroyView();
	}

	@Override
	protected void registerListeners(MainActivityDelegate a) {
		super.registerListeners(a);
		a.getMediaServiceBinder().addBroadcastListener(this);
	}

	protected void unregisterListeners(MainActivityDelegate a) {
		super.unregisterListeners(a);
		a.getMediaServiceBinder().removeBroadcastListener(this);
	}

	private void exitFullScreenIfNeeded() {
		YoutubeWebView v = getWebView();
		if (v != null) {
			v.exitCarImmersiveFullScreen();
			PermataChromeClient chrome = v.getWebChromeClient();
			if (chrome != null) {
				chrome.forceExitFullScreen();
			}
			if (!isHidden() && !ytWebViewPaused) {
				v.setVisibility(View.VISIBLE);
			}
		}
		View root = getView();
		if (root != null) {
			View videoView = root.findViewById(R.id.ytVideoView);
			if (videoView != null && videoView.getVisibility() != View.GONE) {
				videoView.setVisibility(View.GONE);
			}
		}
		MainActivityDelegate a = peekActivityDelegate();
		if (a != null) {
			BodyLayout body = a.getBody();
			boolean nativeVideoActive = (body != null) && (body.isVideoMode() || body.isBothMode());
			if (!nativeVideoActive) {
				if (a.isVideoMode()) {
					a.setVideoMode(false, null);
				}
				a.setBarsHidden(false);
			}
		}
	}

	private boolean isYoutubeActivelyPlayingOrBuffering() {
		if (PermataApplication.getMediaCrown() == PermataApplication.CROWN_WEB) return false;
		MainActivityDelegate a = peekActivityDelegate();
		if (a == null) return false;
		PermataServiceUiBinder b = a.getMediaServiceBinder();
		if (b == null) return false;
		MediaSessionCallback cb = b.getMediaSessionCallback();
		if (cb == null) return false;
		MediaEngine eng = cb.getEngine();
		boolean ytEngine = (eng instanceof YoutubeMediaEngine) || YoutubeMediaEngine.isYoutubeItem(b.getCurrentItem());
		if (!ytEngine) return false;
		if (b.isPlaying() || cb.isPlaying()) return true;
		PlaybackStateCompat st = cb.getPlaybackState();
		if (st == null) return false;
		int s = st.getState();
		return s == PlaybackStateCompat.STATE_PLAYING
				|| s == PlaybackStateCompat.STATE_BUFFERING
				|| s == PlaybackStateCompat.STATE_CONNECTING;
	}

	private void suspendYoutubeUiOnly() {
		YoutubeWebView v = getWebView();
		if (v == null) return;
		if (isHidden() && v.getVisibility() != View.GONE) {
			v.setVisibility(View.GONE);
		}
		ytStateGen++;
		ytWebViewPaused = false;
		v.setHiddenSuspended(false);
		v.setWebRendererPriority(true);
		CarSmartRenderEngine.get().setVideoPlaybackActive(false, "yt_suspend");
		try {
			v.evaluateJavascript(SUSPEND_YT_UI_ONLY_JS, null);
		} catch (Exception ignored) {}
		Log.i("[" + MODULE_VER + "] YoutubeFragment: Background YouTube playback preserved across navigation/Coolwalk");
	}

	private void suspendYoutubeWebView() {
		YoutubeWebView v = getWebView();
		if (v == null) return;
		// Never invoke mid-session v.onPause() on Android Auto CarActivity (prevents Chromium
		// compositor/input freeze). Pause idle player + media tags + CSS animations while keeping
		// the WebView responsive across long multi-tab car sessions.
		if (isHidden() && v.getVisibility() != View.GONE) {
			v.setVisibility(View.GONE);
		}
		boolean wasAlreadySuspended = ytWebViewPaused;
		ytStateGen++;
		ytWebViewPaused = true;
		v.setHiddenSuspended(true);
		CarSmartRenderEngine.get().setVideoPlaybackActive(false, "yt_suspend");
		try {
			v.evaluateJavascript(SUSPEND_YT_JS, null);
		} catch (Exception ignored) {}
		if (!wasAlreadySuspended) {
			Log.i("[" + MODULE_VER + "] YoutubeFragment: YoutubeWebView SUSPENDED (media/CSS paused, WebView warm)");
		}
	}

	private void verifyYoutubeResponsive(@NonNull YoutubeWebView v, int expectedGen) {
		if (!v.isAttachedToWindow()) return;
		final AtomicBoolean responded = new AtomicBoolean(false);
		Runnable timeout = () -> {
			if (!responded.compareAndSet(false, true)) return;
			if (ytStateGen != expectedGen || getWebView() != v || isHidden() || !v.isAttachedToWindow()) {
				return;
			}
			long now = SystemClock.uptimeMillis();
			if ((now - lastYtHealMs) < YT_HEAL_COOLDOWN_MS) return;
			lastYtHealMs = now;
			String curUrl = v.getUrl();
			String target = (curUrl != null && curUrl.startsWith("http")) ? curUrl : DEFAULT_URL;
			Log.w("YoutubeFragment: YoutubeWebView unresponsive (>1.5s) -> auto-recovering: " + target);
			v.stopLoading();
			v.loadUrl(target);
		};
		ytHandler.postDelayed(timeout, YT_HEARTBEAT_TIMEOUT_MS);
		try {
			v.evaluateJavascript(RESUME_YT_JS, value -> {
				if (responded.compareAndSet(false, true)) {
					ytHandler.removeCallbacks(timeout);
				}
			});
		} catch (Exception ignored) {
			if (responded.compareAndSet(false, true)) {
				ytHandler.removeCallbacks(timeout);
			}
		}
	}

	private void restoreWebViewSurface() {
		final int gen = ++ytStateGen;
		YoutubeWebView v = getWebView();
		if (v == null) return;
		boolean wasSuspended = ytWebViewPaused;
		ytWebViewPaused = false;
		v.setHiddenSuspended(false);

		PermataChromeClient chrome = v.getWebChromeClient();
		if (chrome == null || !chrome.isFullScreen()) {
			if (v.getVisibility() != View.VISIBLE) v.setVisibility(View.VISIBLE);
			View root = getView();
			if (root != null) {
				View videoView = root.findViewById(R.id.ytVideoView);
				if (videoView != null && videoView.getVisibility() != View.GONE) {
					videoView.setVisibility(View.GONE);
				}
			}
			v.invalidate();
			v.postInvalidateOnAnimation();
			v.requestLayout();
		}
		if (wasSuspended) {
			Log.i("[" + MODULE_VER + "] YoutubeFragment: YoutubeWebView RESUMED");
		}
		verifyYoutubeResponsive(v, gen);
		if (isYoutubeActivelyPlayingOrBuffering() && v.isOnVideoPage() && !isHidden() && isResumed()) {
			v.post(() -> {
				if (!isHidden() && isResumed() && isYoutubeActivelyPlayingOrBuffering()) {
					v.enterCarImmersiveFullScreen();
				}
			});
		}
	}

	@Override
	public void switchingTo(ActivityFragment to) {
		super.switchingTo(to);
		// Synchronously tear down fullscreen BEFORE FragmentTransaction.hide() hides the WebView
		exitFullScreenIfNeeded();
	}

	@Override
	public void onPause() {
		if (isHidden()) {
			exitFullScreenIfNeeded();
			super.onPause();
			return;
		}

		playOnResume = false;
		exitFullScreenIfNeeded();
		// Never pause active YouTube playback on Coolwalk/layout/Activity onPause;
		// playback only stops when the user intentionally starts another media producer.
		if (isYoutubeActivelyPlayingOrBuffering()) {
			suspendYoutubeUiOnly();
		} else {
			suspendYoutubeWebView();
		}
		super.onPause();
	}

	@Override
	public void onResume() {
		super.onResume();
		if (isHidden()) return;
		restoreWebViewSurface();
		if (!playOnResume) return;
		playOnResume = false;
		MainActivityDelegate.getActivityDelegate(getContext()).onSuccess(a -> {
			if (isHidden() || !isResumed()) return;
			PermataServiceUiBinder b = a.getMediaServiceBinder();
			if (YoutubeMediaEngine.isYoutubeItem(b.getCurrentItem())) {
				b.getMediaSessionCallback().onPlay();
			}
		});
	}

	@Override
	public void onHiddenChanged(boolean hidden) {
		super.onHiddenChanged(hidden);
		if (hidden) {
			playOnResume = false;
			exitFullScreenIfNeeded();
			// Preserve active YouTube playback when navigating to Cockpit/Web/IPTV/Local;
			// only suspend when YouTube is idle or another media producer has taken over.
			if (isYoutubeActivelyPlayingOrBuffering()) {
				suspendYoutubeUiOnly();
			} else {
				suspendYoutubeWebView();
			}
		} else {
			restoreWebViewSurface();
			if (playOnResume) {
				playOnResume = false;
				MainActivityDelegate.getActivityDelegate(getContext()).onSuccess(a -> {
					PermataServiceUiBinder b = a.getMediaServiceBinder();
					if (YoutubeMediaEngine.isYoutubeItem(b.getCurrentItem())) {
						b.getMediaSessionCallback().onPlay();
					}
				});
			}
		}
	}

	private boolean isProfileUrl(@Nullable String url) {
		return url != null && url.startsWith(PROFILE_URL);
	}

	@Override
	public boolean isRootPage() {
		YoutubeWebView v = getWebView();
		if ((v == null) || (v.getWebChromeClient() == null)) return true;
		if (v.isCarImmersiveFullScreen() || v.getWebChromeClient().isFullScreen() || v.canGoBack()) return false;
		return isProfileUrl(v.getUrl());
	}

	@Override
	public boolean onBackPressed() {
		YoutubeWebView yv = getWebView();
		if (yv != null && yv.isCarImmersiveFullScreen()) {
			yv.exitCarImmersiveFullScreen();
			return true;
		}
		if (super.onBackPressed()) return true;
		if (yv != null && !isProfileUrl(yv.getUrl())) {
			yv.loadUrl(PROFILE_URL);
			return true;
		}
		return false;
	}

	public void loadUrl(String url) {
		PermataWebView v = getWebView();
		if (v != null) v.loadUrl(url);
	}

	@Nullable
	@Override
	public String getUrl() {
		YoutubeWebView v = getWebView();
		return (v == null) ? null : v.getUrl();
	}

	@Override
	public void onPlayableChanged(MediaLib.PlayableItem oldItem, MediaLib.PlayableItem newItem) {
		if (YoutubeMediaEngine.isYoutubeItem(oldItem) && !YoutubeMediaEngine.isYoutubeItem(newItem)) {
			exitFullScreenIfNeeded();
			if (isHidden()) {
				suspendYoutubeWebView();
			}
			return;
		}
		if (isHidden()) {
			if (!YoutubeMediaEngine.isYoutubeItem(newItem)) {
				suspendYoutubeWebView();
			}
			return;
		}

		if (YoutubeMediaEngine.isYoutubeItem(newItem)) {
			PermataWebView v = getWebView();
			if (v == null || !v.isShown()) return;

			PermataChromeClient chrome = v.getWebChromeClient();
			if (chrome == null) return;

			// Only while visibly on screen: off screen, full screen would hide the page and pause the video
			if (isResumed() && !DEFAULT_URLS.contains(getUrl())) chrome.enterFullScreen();
		}
	}

	@Override
	public ToolBarView.Mediator getToolBarMediator() {
		return ToolBarView.Mediator.Invisible.instance;
	}

	@Override
	public boolean canScrollUp() {
		PermataWebView v = getWebView();
		if (v == null) return false;
		PermataChromeClient chrome = v.getWebChromeClient();
		return (chrome != null) && (chrome.isFullScreen() || (v.getScrollY() > 0));
	}

	@Nullable
	protected WebBrowserAddon getAddon() {
		return AddonManager.get().getAddon(YoutubeAddon.class);
	}

	@Nullable
	public YoutubeWebView getWebView() {
		View v = getView();
		return (v != null) ? v.findViewById(R.id.ytWebView) : null;
	}

	protected boolean isDesktopVersionSupported() {
		return false;
	}

	@Override
	protected String getSearchUrl() {
		return "https://www.youtube.com/results?search_query=";
	}
}