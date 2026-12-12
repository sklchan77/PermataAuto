package my.app.permata.addon.web.yt;

import static my.app.permata.addon.web.yt.YoutubeJsInterface.JS_ERR;
import static my.app.permata.addon.web.yt.YoutubeJsInterface.JS_EVENT;
import static my.app.permata.addon.web.yt.YoutubeJsInterface.JS_FULL_SCREEN;
import static my.app.permata.addon.web.yt.YoutubeJsInterface.JS_VIDEO_ENDED;
import static my.app.permata.addon.web.yt.YoutubeJsInterface.JS_VIDEO_FOUND;
import static my.app.permata.addon.web.yt.YoutubeJsInterface.JS_VIDEO_PAUSED;
import static my.app.permata.addon.web.yt.YoutubeJsInterface.JS_VIDEO_PLAYING;
import static my.app.permata.addon.web.yt.YoutubeJsInterface.JS_VIDEO_PROGRESS;
import static my.app.permata.addon.web.yt.YoutubeJsInterface.JS_AD_LOG;
import static my.app.permata.addon.web.yt.YoutubeJsInterface.JS_SB_FETCH;
import static my.app.permata.addon.web.yt.YoutubeJsInterface.JS_VIDEO_QUALITIES;
import static androidx.webkit.WebViewFeature.DOCUMENT_START_SCRIPT;

import android.content.Context;
import android.os.SystemClock;
import android.support.v4.media.session.PlaybackStateCompat;
import android.util.AttributeSet;
import android.view.ViewGroup;
import android.webkit.CookieManager;
import android.webkit.WebBackForwardList;
import android.webkit.WebHistoryItem;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.webkit.ScriptHandler;
import androidx.webkit.WebViewCompat;
import androidx.webkit.WebViewFeature;

import org.json.JSONException;
import org.json.JSONObject;
import org.json.JSONTokener;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Pattern;

import my.app.permata.BuildConfig;
import my.app.permata.addon.web.PermataChromeClient;
import my.app.permata.addon.web.PermataJsInterface;
import my.app.permata.addon.web.PermataWebClient;
import my.app.permata.addon.web.PermataWebView;
import my.app.permata.addon.web.WebBrowserAddon;
import my.app.permata.media.service.MediaSessionCallback;
import my.app.permata.ui.activity.MainActivityDelegate;
import my.app.utils.async.FutureSupplier;
import my.app.utils.async.Promise;
import my.app.utils.log.Log;
import my.app.utils.pref.PreferenceStore;

/**
 * @author sklchan77
 */
public class YoutubeWebView extends PermataWebView {
	private static final long SKIP_VERIFY_DELAY_MS = 650L;
	private static final long HISTORY_NAV_COALESCE_MS = 180L;
	private static final long HISTORY_NAV_VERIFY_DELAY_MS = 1800L;
	private static final long SKIP_SETTLE_DELAY_MS = 1200L;
	private static final long AUTO_UNMUTE_WINDOW_MS = 8000L;
	private static final int MAX_VIDEO_HISTORY = 30;
	private static final Pattern WATCH_VID_PATTERN = Pattern.compile("^[A-Za-z0-9_-]{6,20}$");
	private static final String CLEAR_HIGHEST_VIDEO_QUALITY_JS =
			"function clearPermataQ() {\n" +
					"  if (!window.__permataQ) return;\n" +
					"  if (window.__permataQ.timeout) clearTimeout(window.__permataQ.timeout);\n" +
					"  if (window.__permataQ.player && window.__permataQ.handler) {\n" +
					"    try { window.__permataQ.player.removeEventListener('onStateChange', window.__permataQ.handler); } catch(e) {}\n" +
					"  }\n" +
					"  window.__permataQ = null;\n" +
					"}\n";
	private YoutubeJsInterface js;
	private YoutubeMediaEngine engine;
	@Nullable private ScriptHandler adBlockScriptHandler;
	private final AtomicInteger skipSeq = new AtomicInteger(0);
	@Nullable private Runnable pendingHistoryCoalesceRunnable;
	@Nullable private Runnable pendingSkipVerifyRunnable;
	@Nullable private Runnable pendingSkipSettleRunnable;
	@Nullable private String lastObservedVideoId;
	private final List<HistoryEntry> videoHistory = new ArrayList<>();
	private int historyIndex = -1;
	private int pendingHistoryTargetIndex = -1;
	private int spaDocGen = 0;
	private long autoUnmuteUntilMs = 0L;

	private record HistoryEntry(String videoId, int docGen) {
	}
	// Reported by the page: the bare video, which has no YouTube controls, is what's in full screen
	boolean videoFullScreen;
	// The video of a page that went with its screen, for the next car screen to open again
	private static Video closedVideo;
	// The video this page is reopening, set as it was once it starts playing
	@Nullable
	private Video reopening;

	// left: when it stopped playing, as SystemClock.elapsedRealtime(), or now if it's playing
	record Video(String url, long position, boolean playing, long left) {
		Video(String url, long position, boolean playing) {
			this(url, position, playing, SystemClock.elapsedRealtime());
		}
	}

	public YoutubeWebView(Context context) {
		super(context);
	}

	public YoutubeWebView(Context context, AttributeSet attrs) {
		super(context, attrs);
	}

	public YoutubeWebView(Context context, AttributeSet attrs, int defStyle) {
		super(context, attrs, defStyle);
	}

	@Override
	public void init(WebBrowserAddon addon, PermataWebClient webClient, PermataChromeClient chromeClient) {
		super.init(addon, webClient, chromeClient);
		syncDocumentStartAdBlock();
	}

	private void removeAdBlockDocumentStartScript() {
		if (adBlockScriptHandler != null) {
			if (WebViewFeature.isFeatureSupported(DOCUMENT_START_SCRIPT)) {
				try {
					adBlockScriptHandler.remove();
				} catch (Throwable ex) {
					Log.w(ex, "[YT][ADBLOCK] Failed to remove document-start script");
				}
			}
			adBlockScriptHandler = null;
		}
	}

	private void syncDocumentStartAdBlock() {
		removeAdBlockDocumentStartScript();
		YoutubeAddon a = getAddon();
		if (a == null || !a.skipAd()) return;
		if (WebViewFeature.isFeatureSupported(DOCUMENT_START_SCRIPT)) {
			try {
				adBlockScriptHandler = WebViewCompat.addDocumentStartJavaScript(
						this,
						YoutubeAdBlock.getDocumentStartScript(true),
						Collections.singleton("*"));
				Log.i("[YT][ADBLOCK] Document-start player/feed ad stripper armed");
			} catch (Throwable ex) {
				Log.w(ex, "[YT][ADBLOCK] Failed to register document-start script");
			}
		}
	}

	private void injectAdBlocker() {
		YoutubeAddon a = getAddon();
		boolean enabled = (a != null) && a.skipAd();
		evaluateJavascript(YoutubeAdBlock.getActiveSkipperScript(enabled), null);
	}

	void triggerAdSkipCheck() {
		if (!isAttachedToWindow()) return;
		evaluateJavascript("if (window.PermataAdSkip) window.PermataAdSkip.checkNow();", null);
	}

	void setHiddenSuspended(boolean suspended) {
		if (engine != null) engine.setHiddenSuspended(suspended);
	}

	void fetchSponsorBlockSegments(@Nullable String videoId) {
		if (videoId == null || videoId.isEmpty() || !isAttachedToWindow()) return;
		YoutubeAddon a = getAddon();
		if (a == null) return;
		final String vid = videoId.trim();
		YoutubeSponsorBlock.fetchSegmentsAsync(vid, a.getPreferenceStore(), json -> post(() -> {
			if (!isAttachedToWindow()) return;
			String safeJson = (json != null && !json.isEmpty()) ? json : "[]";
			evaluateJavascript(
					"if (window.PermataSponsorBlock && window.PermataSponsorBlock.onSegmentsLoaded) "
							+ "window.PermataSponsorBlock.onSegmentsLoaded("
							+ JSONObject.quote(vid) + ", " + safeJson + ");",
					null);
		}));
	}

	private void recordWatchVideoUrl(@Nullable String url) {
		if (url == null || url.contains("/shorts/")) return;
		if (!YoutubeUrls.isVideoUrl(url)) return;
		String vid = YoutubeUrls.videoId(url);
		if (vid == null || !WATCH_VID_PATTERN.matcher(vid).matches()) return;

		if (pendingHistoryTargetIndex >= 0 && pendingHistoryTargetIndex < videoHistory.size()) {
			HistoryEntry target = videoHistory.get(pendingHistoryTargetIndex);
			if (vid.equals(target.videoId())) {
				videoHistory.set(pendingHistoryTargetIndex, new HistoryEntry(vid, spaDocGen));
				historyIndex = pendingHistoryTargetIndex;
				pendingHistoryTargetIndex = -1;
				return;
			}
			// Ignore stale URL callbacks belonging to the video we are currently navigating away from
			if (historyIndex >= 0 && historyIndex < videoHistory.size()
					&& vid.equals(videoHistory.get(historyIndex).videoId())) {
				return;
			}
			pendingHistoryTargetIndex = -1;
		}

		if (historyIndex >= 0 && historyIndex < videoHistory.size()
				&& vid.equals(videoHistory.get(historyIndex).videoId())) {
			videoHistory.set(historyIndex, new HistoryEntry(vid, spaDocGen));
			return;
		}

		while (videoHistory.size() > historyIndex + 1) {
			videoHistory.remove(videoHistory.size() - 1);
		}
		videoHistory.add(new HistoryEntry(vid, spaDocGen));
		while (videoHistory.size() > MAX_VIDEO_HISTORY) {
			videoHistory.remove(0);
		}
		historyIndex = videoHistory.size() - 1;
	}

	@Override
	public void destroy() {
		removeAdBlockDocumentStartScript();
		cancelPendingSkipTimers();
		videoHistory.clear();
		historyIndex = -1;
		pendingHistoryTargetIndex = -1;
		super.destroy();
	}

	@Override
	protected PermataJsInterface createJsInterface() {
		MainActivityDelegate a = MainActivityDelegate.get(getContext());
		engine = new YoutubeMediaEngine(this, a);
		return js = new YoutubeJsInterface(this, engine);
	}

	@Override
	public YoutubeAddon getAddon() {
		return (YoutubeAddon) super.getAddon();
	}

	@Override
	public void onPreferenceChanged(PreferenceStore store, List<PreferenceStore.Pref<?>> prefs) {
		super.onPreferenceChanged(store, prefs);

		if (getAddon().preferredQualityChanged(prefs)) {
			applyPreferredVideoQuality();
		}

		if (getAddon().displayPrefsChanged(prefs)) {
			applyDisplayPreferences();
		}

		if (getAddon().skipAdChanged(prefs)) {
			boolean skipOn = getAddon().skipAd();
			syncDocumentStartAdBlock();
			evaluateJavascript("window.__permataAdSkipEnabled=" + skipOn
					+ "; if (window.PermataAdSkip) window.PermataAdSkip.setEnabled(" + skipOn + ");", null);
		}

		if (YoutubeSponsorBlock.isPreferenceChanged(prefs)) injectSponsorBlock();
	}

	@Override
	public void loadUrl(@NonNull String url) {
		Log.d("Loading URL: " + url);
		super.loadUrl(url);
	}

	@Override
	public void goBack() {
		cancelPendingSkipTimers();
		MediaSessionCallback cb = MainActivityDelegate.get(getContext()).getMediaSessionCallback();
		if (cb.getEngine() instanceof YoutubeMediaEngine) cb.onStop();
		super.goBack();
	}

	@Override
	protected void onDetachedFromWindow() {
		cancelPendingSkipTimers();
		super.onDetachedFromWindow();
	}

	@Override
	public void onActivityEvent(MainActivityDelegate a, long e) {
		// The page is gone with its activity (e.g. Permata Auto exited from Android Auto), and nothing
		// can continue its playback. Switching to another section only detaches it until it's shown again.
		if ((e == ACTIVITY_DESTROY) && (js != null)) {
			cancelPendingSkipTimers();
			// Only a car screen's video: a phone screen restores its own from its saved state.
			// Its playback stops here, so it reopens paused rather than start playing out of the blue.
			Video v = a.isCarActivity() ? getVideo(a.getMediaSessionCallback()) : null;
			if (v != null) closedVideo = new Video(v.url(), v.position(), false, v.left());
			js.pageRemoved();
		}
		super.onActivityEvent(a, e);
	}

	public boolean isOnVideoPage() {
		String url = getUrl();
		return videoFullScreen || YoutubeUrls.isVideoUrl(url);
	}

	public boolean isVideoUiVisible() {
		if (isShown() || videoFullScreen) return true;
		PermataChromeClient chrome = getWebChromeClient();
		ViewGroup fs = (chrome != null) ? chrome.getFullScreenView() : null;
		return (fs != null) && fs.isShown();
	}

	public void skipNext() {
		next();
	}

	public void skipPrev() {
		prev();
	}

	/**
	 * A car screen has no saved state to restore its page from, as a phone screen does. When a new one
	 * opens, take over the video of the previous one: its page may still be there, as a car that's
	 * switched off doesn't always close it, or it may be gone with its video, which then reopens paused.
	 * Only if it was left within the minutes set in the settings.
	 */
	@Nullable
	static Video takeOverVideo(MediaSessionCallback cb, YoutubeWebView page) {
		Video v;

		if ((cb.getEngine() instanceof YoutubeMediaEngine eng) && (eng.getWebView() != page)) {
			v = eng.getWebView().getVideo(cb);
			if (v == null) return null;
			closedVideo = null;
			cb.onStop();
		} else {
			v = closedVideo;
			closedVideo = null;
			if (v == null) return null;
		}

		// Only a video left recently: an older one would be unexpected, and the car screen opens on
		// YouTube's home instead
		long limit = page.getAddon().reopenVideoMinutes() * 60000L;
		return ((limit > 0) && (SystemClock.elapsedRealtime() - v.left() <= limit)) ? v : null;
	}

	// The video playing or paused on this page
	@Nullable
	private Video getVideo(MediaSessionCallback cb) {
		if (!(cb.getEngine() instanceof YoutubeMediaEngine eng) || (eng.getWebView() != this)) return null;
		String url = getUrl();
		if (!YoutubeUrls.isVideoUrl(url)) return null;
		PlaybackStateCompat st = cb.getPlaybackState();
		int state = st.getState();
		boolean playing = (state == PlaybackStateCompat.STATE_PLAYING);
		if (!playing && (state != PlaybackStateCompat.STATE_PAUSED)) return null;
		long now = SystemClock.elapsedRealtime();
		long pos = st.getPosition();
		if (!playing) return new Video(url, pos, false, st.getLastPositionUpdateTime());
		pos += (long) ((now - st.getLastPositionUpdateTime()) * st.getPlaybackSpeed());
		return new Video(url, pos, true, now);
	}

	/**
	 * Open a video at its position, playing or paused. It's set as it was when it starts playing rather
	 * than after a delay, as the page may take a while to load, e.g. in a car that's just been started.
	 */
	void reopen(Video v) {
		String url = v.url();
		if (YoutubeUrls.isVideoUrl(url)) {
			reopening = v;
			url = YoutubeUrls.withStartTime(url, v.position());
		}
		loadUrl(url);
	}

	private void armAutoUnmute() {
		autoUnmuteUntilMs = SystemClock.elapsedRealtime() + AUTO_UNMUTE_WINDOW_MS;
	}

	private void enforceUnmuteIfPending() {
		if (!isAttachedToWindow()) return;
		if (SystemClock.elapsedRealtime() > autoUnmuteUntilMs) return;
		evaluateJavascript("""
				(function() {
				  if (!/^\\/(watch|shorts|live|embed)/.test(location.pathname)) return;
				  function unmuteOnce() {
				    var p = document.getElementById('movie_player') || document.querySelector('.html5-video-player');
				    var v = document.querySelector('video');
				    try { if (p && typeof p.unMute === 'function' && (!p.isMuted || p.isMuted())) p.unMute(); } catch (e) {}
				    try { if (p && typeof p.setVolume === 'function' && typeof p.getVolume === 'function' && p.getVolume() === 0) p.setVolume(100); } catch (e) {}
				    if (v) {
				      if (v.muted) v.muted = false;
				      if (v.volume === 0) v.volume = 1;
				    }
				    var btn = document.querySelector('button.ytp-unmute, .ytp-unmute-inner, button.ytm-unmute-button');
				    if (btn && btn.offsetParent !== null) {
				      try { btn.click(); } catch (e) {}
				    }
				  }
				  unmuteOnce();
				  if (window.__permataUnmuteRetry) clearTimeout(window.__permataUnmuteRetry);
				  window.__permataUnmuteRetry = setTimeout(unmuteOnce, 350);
				})();
				""", null);
	}

	// Called when this page's video starts playing
	void videoPlaying() {
		recordWatchVideoUrl(getUrl());
		Video v = reopening;
		if (v == null) {
			enforceUnmuteIfPending();
			return;
		}
		reopening = null;
		// Pausing from the page, its pause event then updates the session as any other pause does.
		// YouTube may also start a video that the page opens by itself muted: unmute it, or it would
		// play muted, without taking the audio focus, as soon as it's resumed.
		loadUrl("javascript:var v = document.querySelector('video');\n" +
				(v.playing() ? "" : "if (v != null) v.pause();\n") +
				"var p = document.getElementById('movie_player');\n" +
				"try { if ((p != null) && p.unMute) p.unMute(); } catch (e) {}\n" +
				"if (v != null) v.muted = false;");
	}

	@Override
	protected void urlChanged(String url) {
		if (url != null) {
			String qUrl = JSONObject.quote(url);
			evaluateJavascript(
					"if (window.__permataScanVideos) window.__permataScanVideos();" +
					"if (window.PermataSponsorBlock) window.PermataSponsorBlock.onUrlChanged(" + qUrl + ");" +
					"if (window.PermataAdSkip) window.PermataAdSkip.checkNow();" +
					"if (window.PermataYtDisplay) window.PermataYtDisplay.refresh();", null);
		}
		if (YoutubeUrls.isVideoUrl(url)) {
			recordWatchVideoUrl(url);
			String vid = YoutubeUrls.videoId(url);
			if (vid != null && !vid.isEmpty() && !vid.equals(lastObservedVideoId)) {
				lastObservedVideoId = vid;
				if (pendingHistoryCoalesceRunnable == null) {
					cancelPendingSkipTimers();
				}
			}
			enforceUnmuteIfPending();
			// Another video opened before the reopened one started
			if ((reopening != null) &&
					!YoutubeUrls.videoId(url).equals(YoutubeUrls.videoId(reopening.url()))) reopening = null;
			return;
		}
		lastObservedVideoId = null;
		cancelPendingSkipTimers();
		// Leaving the video within the page (e.g. YouTube's own back button) leaves it like goBack(),
		// even though YouTube keeps playing it as a muted preview
		MediaSessionCallback cb = MainActivityDelegate.get(getContext()).getMediaSessionCallback();
		if ((cb.getEngine() instanceof YoutubeMediaEngine eng) && (eng.getWebView() == this)) cb.onStop();
	}

	@Override
	protected void pageLoaded(String uri) {
		spaDocGen++;
		attachListeners();
		applyDisplayPreferences();
		applyPreferredVideoQuality();
		injectAdBlocker();
		injectSponsorBlock();
		addFocusHighlight();
		if (YoutubeUrls.isVideoUrl(uri)) {
			recordWatchVideoUrl(uri);
			enforceUnmuteIfPending();
		}
		CookieManager.getInstance().flush();
	}

	protected void submitForm() {
		if (!my.app.permata.BuildConfig.AUTO) return;
		loadUrl("javascript:\n" +
				"var e = new KeyboardEvent('keydown',\n" +
				"{ code: 'Enter', key: 'Enter', keyCode: 13, view: window, bubbles: true });\n" +
				"document.activeElement.dispatchEvent(e);\n" +
				"e = new KeyboardEvent('keyup',\n" +
				"{ code: 'Enter', key: 'Enter', keyCode: 13, view: window, bubbles: true });\n" +
				"document.activeElement.dispatchEvent(e);");
	}

	private void attachListeners() {
		String debug = BuildConfig.D ? JS_EVENT + "(" + JS_VIDEO_FOUND + ", null);\n" : "";
		String scale = getAddon().getScale().prefName();
		evaluateJavascript(
				"window.__permataYtLog = function(m) { " + JS_EVENT + "(" + JS_AD_LOG + ", String(m || '')); };\n" +
				"window.__permataFetchSb = function(vid) { " + JS_EVENT + "(" + JS_SB_FETCH + ", String(vid || '')); };\n" +
				"if (Array.isArray(window.__permataPendingLogs) && window.__permataPendingLogs.length) {\n" +
				"  var __pl = window.__permataPendingLogs.splice(0);\n" +
				"  for (var __i = 0; __i < __pl.length; __i++) window.__permataYtLog(__pl[__i]);\n" +
				"}\n" +
				"function isPermataAdPlaying() {\n" +
				"  if (window.PermataAdSkip && window.PermataAdSkip.isAdActive && window.PermataAdSkip.isAdActive()) return true;\n" +
				"  var p = document.getElementById('movie_player') || document.querySelector('.html5-video-player');\n" +
				"  return !!(p && (p.classList.contains('ad-showing') || p.classList.contains('ad-interrupting')));\n" +
				"}\n" +
				// Muted autoplay previews in the feeds reuse the player, they are not user playback.
				// The video pages are the same as in isVideoUrl(): keep the two in sync.
				"function isPreview(v) {\n" +
				"  return v.muted && !/^\\/(watch|shorts|live|embed)/.test(location.pathname);\n" +
				"}\n" +
				"function videoEvent(v, e) {\n" +
				"  if (isPreview(v)) {\n" +
				"    if (!v.permataPlaying) return;\n" +
				"    e = " + JS_VIDEO_PAUSED + ";\n" +
				"  }\n" +
				"  if ((e === " + JS_VIDEO_ENDED + ") && isPermataAdPlaying()) return;\n" +
				"  v.permataPlaying = (e === " + JS_VIDEO_PLAYING + ");\n" +
				"  " + JS_EVENT + "(e, (e === " + JS_VIDEO_ENDED + ") ? permataVideoUrl() : v.currentSrc);\n" +
				"}\n" +
				"function attachVideoListeners(v) {\n" +
				"  if (v.getAttribute('PermataAttached') === 'true') return;\n" +
				"  v.setAttribute('PermataAttached', 'true');\n" +
				"  v.style.objectFit = '" + scale + "';\n" + debug +
				"  if ((v.currentTime > 0) && !v.paused && !v.ended) videoEvent(v, " + JS_VIDEO_PLAYING + ");\n" +
				"  v.addEventListener('playing', function(e) {\n" +
				"    if (window.PermataAdSkip) window.PermataAdSkip.checkNow();\n" +
				"    videoEvent(v, " + JS_VIDEO_PLAYING + ");\n" +
				"  });\n" +
				"  v.addEventListener('pause', function(e) {\n" +
				"    if (!v.muted && !isPreview(v) && !isPermataAdPlaying()) " + JS_EVENT + "(" + JS_VIDEO_PROGRESS +
				", Math.floor(v.currentTime) + '|' + permataVideoUrl());\n" +
				"    videoEvent(v, " + JS_VIDEO_PAUSED + ");\n" +
				"  });\n" +
				"  v.addEventListener('timeupdate', function(e) {\n" +
				"    if (v.muted) return;\n" +
				"    var t = Math.floor(v.currentTime);\n" +
				"    if ((t % 5 !== 0) || (t === v.permataProgress)) return;\n" +
				"    if (isPreview(v) || isPermataAdPlaying()) return;\n" +
				"    v.permataProgress = t;\n" +
				"    " + JS_EVENT + "(" + JS_VIDEO_PROGRESS + ", t + '|' + permataVideoUrl());\n" +
				"  });\n" +
				"  v.addEventListener('ended', function(e) { videoEvent(v, " + JS_VIDEO_ENDED + "); });\n" +
				// A muted preview unmuted in place becomes the user's playback
				"  v.addEventListener('volumechange', function(e) {\n" +
				"    if (!v.paused && !v.permataPlaying && !isPreview(v)) videoEvent(v, " + JS_VIDEO_PLAYING + ");\n" +
				"  });\n" +
				"}\n" +
				// Search results and the home feed play videos inline, so the page URL is not
				// always the video URL. The player element knows the video id.
				"function permataVideoUrl() {\n" +
				"  var h = location.href;\n" +
				"  if ((h.indexOf('/watch?') >= 0) || (h.indexOf('/shorts/') >= 0)) return h;\n" +
				"  var p = document.getElementById('movie_player') ||" +
				" document.querySelector('.html5-video-player');\n" +
				"  try {\n" +
				"    var d = p && p.getVideoData && p.getVideoData();\n" +
				"    if (d && d.video_id) return location.origin + '/watch?v=' + d.video_id;\n" +
				"  } catch (e) {}\n" +
				"  try {\n" +
				"    var u = p && p.getVideoUrl && p.getVideoUrl();\n" +
				"    if (u) return u;\n" +
				"  } catch (e) {}\n" +
				"  return '';\n" +
				"}\n" +
				"function scanVideosOnce() {\n" +
				"  window.__permataVidScanTimer = null;\n" +
				"  if (document.hidden) return;\n" +
				"  var vids = document.getElementsByTagName('video');\n" +
				"  for (var i = 0; i < vids.length; i++) attachVideoListeners(vids[i]);\n" +
				"}\n" +
				"window.__permataScanVideos = function() {\n" +
				"  if (document.hidden || window.__permataVidScanTimer) return;\n" +
				"  window.__permataVidScanTimer = setTimeout(scanVideosOnce, 250);\n" +
				"};\n" +
				"if (!window.__permataFullScreen) {\n" +
				"  window.__permataFullScreen = true;\n" +
				"  document.addEventListener('fullscreenchange', function() {\n" +
				"    var e = document.fullscreenElement;\n" +
				"    " + JS_EVENT + "(" + JS_FULL_SCREEN + ", e ? e.tagName : null);\n" +
				"  });\n" +
				"}\n" +
				"if (!window.__permataFindVideoStarted) {\n" +
				"  window.__permataFindVideoStarted = true;\n" +
				"  scanVideosOnce();\n" +
				"  document.addEventListener('yt-navigate-finish', window.__permataScanVideos);\n" +
				"  document.addEventListener('visibilitychange', function() { if (!document.hidden) window.__permataScanVideos(); });\n" +
				"  if (document.body && typeof MutationObserver === 'function') {\n" +
				"    new MutationObserver(function(muts) {\n" +
				"      if (document.hidden || window.__permataVidScanTimer) return;\n" +
				"      for (var i = 0; i < muts.length; i++) {\n" +
				"        var added = muts[i].addedNodes;\n" +
				"        for (var j = 0; added && j < added.length; j++) {\n" +
				"          var n = added[j];\n" +
				"          if (n.nodeType === 1 && (n.tagName === 'VIDEO' || n.childElementCount > 0)) {\n" +
				"            window.__permataScanVideos();\n" +
				"            return;\n" +
				"          }\n" +
				"        }\n" +
				"      }\n" +
				"    }).observe(document.body, { childList: true, subtree: true });\n" +
				"  }\n" +
				"} else { scanVideosOnce(); }", null);
	}

	private void injectSponsorBlock() {
		PreferenceStore ps = getAddon().getPreferenceStore();
		String script = YoutubeSponsorBlock.getScript(getContext(), ps);
		if (!script.isEmpty()) {
			evaluateJavascript(script, result -> configureSponsorBlock());
		} else {
			if (YoutubeSponsorBlock.isEnabled(ps)) {
				Log.w("[YT][SB] SponsorBlock is enabled, but res/raw/youtube_sponsorblock.js is missing or empty");
			}
			configureSponsorBlock();
		}
	}

	private void configureSponsorBlock() {
		evaluateJavascript("if (window.PermataSponsorBlock) window.PermataSponsorBlock.configure(" +
				YoutubeSponsorBlock.getConfigJson(getAddon().getPreferenceStore()) + ");", null);
	}

	protected boolean requestFullScreen() {
		if (!isAttachedToWindow()) return true;
		// With YouTube's controls, its own button lets YouTube switch to its full screen layout.
		// Without transient user activation (e.g. auto-resumed video), defer cleanly until the
		// first tap on the video surface instead of triggering Chromium's Permissions check error.
		evaluateJavascript("""
				(function() {
				  var v = document.querySelector('video');
				  if (!v || document.fullscreenElement) return;
				  var useControls = %s;

				  function clearPending() {
				    if (window.__permataFsTap) {
				      document.removeEventListener('click', window.__permataFsTap, true);
				      window.__permataFsTap = null;
				    }
				  }

				  function isGestureErr(err) {
				    var msg = String(err || '');
				    return /Permissions check failed|not granted|user gesture|NotAllowedError/i.test(msg);
				  }

				  function fs(el) {
				    if (!el) return Promise.reject('Missing element');
				    if ('requestFullscreen' in el) return el.requestFullscreen();
				    if ('webkitRequestFullscreen' in el) return Promise.resolve(el.webkitRequestFullscreen());
				    return Promise.reject('Method requestFullscreen not found in ' + el);
				  }

				  function runFs() {
				    clearPending();
				    if (document.fullscreenElement) return;
				    var curV = document.querySelector('video');
				    if (!curV) return;
				    var p = useControls && curV.closest('#player-container-id');
				    var b = p && p.querySelector('button.fullscreen-icon');

				    function video() {
				      fs(curV).catch(function(err) {
				        if (!isGestureErr(err)) %s(%s, '' + err);
				      });
				    }

				    function player() {
				      fs(p).catch(function(err) {
				        if (isGestureErr(err)) return;
				        video();
				      });
				    }

				    if (!p) video();
				    else if (!b) player();
				    else {
				      b.click();
				      setTimeout(function() {
				        if (!document.fullscreenElement
				            && (!navigator.userActivation || navigator.userActivation.isActive)) {
				          player();
				        }
				      }, 1500);
				    }
				  }

				  if (!navigator.userActivation || navigator.userActivation.isActive) {
				    runFs();
				    return;
				  }

				  clearPending();
				  window.__permataFsTap = function(e) {
				    if (document.fullscreenElement) { clearPending(); return; }
				    if (document.hidden) return;
				    if (!/^\\/(watch|shorts|live|embed)/.test(location.pathname)) return;
				    var t = e && e.target;
				    var isUnmuteOrPlay = t && t.closest && t.closest('button.ytp-unmute, .ytp-unmute-inner, button.ytm-unmute-button, .ytp-large-play-button');
				    if (!isUnmuteOrPlay && t && t.closest && t.closest('button, a[href], input, textarea, ytm-search-box, header')) {
				      return;
				    }
				    var curV = document.querySelector('video');
				    if (!curV || curV.ended) return;
				    clearPending();
				    runFs();
				  };
				  document.addEventListener('click', window.__permataFsTap, true);
				})();
				""".formatted(getAddon().youtubePlayerControls(), JS_EVENT, JS_ERR), null);
		return true;
	}

	void play() {
		armAutoUnmute();
		loadUrl("javascript:var v = document.querySelector('video'); " +
				"var p = document.getElementById('movie_player'); " +
				"try { if (p && p.unMute) p.unMute(); } catch (e) {} " +
				"if (v != null) { v.muted = false; v.play(); }");
	}

	void pause() {
		loadUrl("javascript:var v = document.querySelector('video'); if (v != null) v.pause();");
	}

	void stop() {
		cancelPendingSkipTimers();
		loadUrl("javascript:var v = document.querySelector('video');\n" +
				"if (v != null) { v.currentTime = 0; v.pause(); }");
	}

	void prev() {
		prevNext(false);
	}

	void next() {
		prevNext(true);
	}

	private void cancelPendingSkipTimers() {
		skipSeq.incrementAndGet();
		if (pendingHistoryCoalesceRunnable != null) {
			removeCallbacks(pendingHistoryCoalesceRunnable);
			pendingHistoryCoalesceRunnable = null;
		}
		if (pendingSkipVerifyRunnable != null) {
			removeCallbacks(pendingSkipVerifyRunnable);
			pendingSkipVerifyRunnable = null;
		}
		if (pendingSkipSettleRunnable != null) {
			removeCallbacks(pendingSkipSettleRunnable);
			pendingSkipSettleRunnable = null;
		}
	}

	private void scheduleSkipSettle(int seq, long delayMs) {
		if (pendingSkipSettleRunnable != null) {
			removeCallbacks(pendingSkipSettleRunnable);
		}
		Runnable r = () -> {
			pendingSkipSettleRunnable = null;
			if (!isAttachedToWindow() || seq != skipSeq.get()) return;
			restorePlayingStateIfStillSkipping();
		};
		pendingSkipSettleRunnable = r;
		postDelayed(r, delayMs);
	}

	private void restorePlayingStateIfStillSkipping() {
		if (engine == null) return;
		MainActivityDelegate a = MainActivityDelegate.getActivityDelegate(getContext()).peek();
		if (a != null) {
			a.getMediaSessionCallback().restorePlayingStateIfSkipping(engine);
		}
	}

	private static String unquoteJs(@Nullable String raw) {
		if (raw == null) return "";
		String s = raw.trim();
		if (s.length() >= 2 && s.startsWith("\"") && s.endsWith("\"")) {
			return s.substring(1, s.length() - 1);
		}
		return s;
	}

	private void navigateInPageToVideo(int seq, @NonNull String targetVid, @NonNull String label, int targetIdx) {
		if (!isAttachedToWindow() || seq != skipSeq.get()) return;
		armAutoUnmute();
		evaluateJavascript("""
				(function() {
				  var targetVid = %s;
				  var p = document.querySelector('#movie_player') || document.querySelector('.html5-video-player');
				  var v = document.querySelector('video');
				  var links = document.querySelectorAll('a[href*="/watch?v="]');
				  for (var i = 0; i < links.length; i++) {
				    var href = links[i].getAttribute('href') || '';
				    var m = href.match(/[?&]v=([^&]+)/);
				    if (m && m[1] === targetVid) {
				      links[i].click();
				      return 'DOM_SPA_LINK';
				    }
				  }
				  if (p && typeof p.loadVideoById === 'function') {
				    try {
				      p.loadVideoById(targetVid);
				      try { if (typeof p.unMute === 'function') p.unMute(); } catch (e) {}
				      if (v) { v.muted = false; if (v.volume === 0) v.volume = 1; }
				      try { window.history.replaceState(window.history.state, '', '/watch?v=' + targetVid); } catch (e) {}
				      if (window.PermataSponsorBlock) window.PermataSponsorBlock.onUrlChanged(location.href);
				      return 'LOAD_BY_ID';
				    } catch (e) {}
				  }
				  return 'NO_INPAGE';
				})();
				""".formatted(JSONObject.quote(targetVid)), r -> {
			if (!isAttachedToWindow() || seq != skipSeq.get()) return;
			String mode = unquoteJs(r);
			if ("DOM_SPA_LINK".equals(mode) || "LOAD_BY_ID".equals(mode)) {
				Log.i("[YT][SKIP] " + label + " -> history[" + targetIdx + "] (" + targetVid + ") via in-page " + mode);
				if (targetIdx >= 0 && targetIdx < videoHistory.size()) {
					videoHistory.set(targetIdx, new HistoryEntry(targetVid, spaDocGen));
					historyIndex = targetIdx;
					pendingHistoryTargetIndex = -1;
				}
				enforceUnmuteIfPending();
				scheduleSkipSettle(seq, SKIP_SETTLE_DELAY_MS);
			} else {
				Log.i("[YT][SKIP] " + label + " -> history[" + targetIdx + "] (" + targetVid + ") fallback loadUrl");
				loadUrl("https://m.youtube.com/watch?v=" + targetVid);
				scheduleSkipSettle(seq, SKIP_SETTLE_DELAY_MS);
			}
		});
	}

	private void scheduleDirectNavVerify(int seq, @NonNull String targetVid, @NonNull String label, int targetIdx) {
		Runnable verify = () -> {
			pendingSkipVerifyRunnable = null;
			if (!isAttachedToWindow() || seq != skipSeq.get()) return;
			String curVid = YoutubeUrls.videoId(getUrl());
			if (targetVid.equals(curVid)) {
				enforceUnmuteIfPending();
				scheduleSkipSettle(seq, SKIP_SETTLE_DELAY_MS);
				return;
			}
			evaluateJavascript("""
					(function() {
					  var p = document.querySelector('#movie_player') || document.querySelector('.html5-video-player');
					  try {
					    var d = p && p.getVideoData && p.getVideoData();
					    if (d && d.video_id) return d.video_id;
					  } catch (e) {}
					  try { return new URL(location.href).searchParams.get('v') || ''; } catch (e) { return ''; }
					})();
					""", vr -> {
				if (!isAttachedToWindow() || seq != skipSeq.get()) return;
				if (targetVid.equals(unquoteJs(vr))) {
					enforceUnmuteIfPending();
					scheduleSkipSettle(seq, SKIP_SETTLE_DELAY_MS);
				} else {
					Log.i("[YT][SKIP] " + label + " SPA verify unchanged -> in-page recovery for " + targetVid);
					navigateInPageToVideo(seq, targetVid, label, targetIdx);
				}
			});
		};
		pendingSkipVerifyRunnable = verify;
		postDelayed(verify, HISTORY_NAV_VERIFY_DELAY_MS);
	}

	private void commitHistoryNavigation(int seq, int targetIdx, boolean next) {
		if (!isAttachedToWindow() || seq != skipSeq.get()) return;
		if (targetIdx < 0 || targetIdx >= videoHistory.size()) {
			restorePlayingStateIfStillSkipping();
			return;
		}
		HistoryEntry entry = videoHistory.get(targetIdx);
		String targetVid = entry.videoId();
		String label = next ? "NEXT" : "PREV";

		// Only use WebView goBackOrForward when the target lives on the SAME live SPA document.
		// Crossing a full-page loadUrl() boundary reloads the document, drops fullscreen, and mutes audio.
		if (entry.docGen() == spaDocGen) {
			WebBackForwardList bf = copyBackForwardList();
			if (bf != null) {
				int curIdx = bf.getCurrentIndex();
				int matchIdx = -1;
				if (!next) {
					for (int i = curIdx - 1; i >= Math.max(0, curIdx - 15); i--) {
						WebHistoryItem item = bf.getItemAtIndex(i);
						if (item != null && targetVid.equals(YoutubeUrls.videoId(item.getUrl()))) {
							matchIdx = i;
							break;
						}
					}
				} else {
					for (int i = curIdx + 1; i <= Math.min(bf.getSize() - 1, curIdx + 15); i++) {
						WebHistoryItem item = bf.getItemAtIndex(i);
						if (item != null && targetVid.equals(YoutubeUrls.videoId(item.getUrl()))) {
							matchIdx = i;
							break;
						}
					}
				}
				if (matchIdx >= 0) {
					int delta = matchIdx - curIdx;
					if (delta != 0 && canGoBackOrForward(delta)) {
						Log.i("[YT][SKIP] " + label + " -> history[" + targetIdx + "] (" + targetVid
								+ ") via SPA goBackOrForward(" + delta + ")");
						super.goBackOrForward(delta);
						scheduleDirectNavVerify(seq, targetVid, label, targetIdx);
						return;
					}
				}
			}
		}

		// Target is not a reachable same-document SPA history entry -> load cleanly in-page (zero reload!)
		navigateInPageToVideo(seq, targetVid, label, targetIdx);
	}

	private void prevNext(boolean next) {
		if (!isAttachedToWindow()) {
			restorePlayingStateIfStillSkipping();
			return;
		}
		cancelPendingSkipTimers();
		armAutoUnmute();
		final int seq = skipSeq.get();

		String curUrl = getUrl();
		boolean isShortsUrl = (curUrl != null && curUrl.contains("/shorts/"));
		if (!isShortsUrl) {
			if (pendingHistoryTargetIndex < 0) {
				recordWatchVideoUrl(curUrl);
			}
			int baseIdx = (pendingHistoryTargetIndex >= 0 && pendingHistoryTargetIndex < videoHistory.size())
					? pendingHistoryTargetIndex : historyIndex;

			// HARD PREV BOUNDARY CLAMP at Video #1: never call previousVideo() or DOM Prev
			// past index 0, which corrupts m.youtube.com's internal watchNext queue and
			// breaks both steering NEXT and YouTube's own on-screen Next button.
			if (!next && baseIdx <= 0) {
				pendingHistoryTargetIndex = -1;
				evaluateJavascript("""
						(function() {
						  const p = document.querySelector('#movie_player') || document.querySelector('.html5-video-player');
						  const v = document.querySelector('video');
						  if (v && v.currentTime > 3) {
						    if (p && typeof p.seekTo === 'function') p.seekTo(0, true);
						    else v.currentTime = 0;
						    return 'RESTARTED';
						  }
						  return 'CLAMPED';
						})();
						""", res -> {
					if (!isAttachedToWindow() || seq != skipSeq.get()) return;
					Log.i("[YT][SKIP] PREV at first video -> " + unquoteJs(res) + " (queue protected)");
					restorePlayingStateIfStillSkipping();
				});
				return;
			}

			// Coalesce rapid PREV / NEXT presses inside session watch history into ONE clean SPA jump
			if ((!next && baseIdx > 0) || (next && baseIdx >= 0 && baseIdx < videoHistory.size() - 1)) {
				final int targetIdx = next ? (baseIdx + 1) : (baseIdx - 1);
				pendingHistoryTargetIndex = targetIdx;
				Runnable navTask = () -> {
					pendingHistoryCoalesceRunnable = null;
					commitHistoryNavigation(seq, targetIdx, next);
				};
				pendingHistoryCoalesceRunnable = navTask;
				postDelayed(navTask, HISTORY_NAV_COALESCE_MS);
				return;
			}
			pendingHistoryTargetIndex = -1;
		}

		evaluateJavascript("""
				(function() {
				  window.__permataSkipSeq = %d;
				  const isNext = %s;
				  const isShorts = /^\\/shorts\\//.test(location.pathname);
				  const p = document.querySelector('#movie_player') || document.querySelector('.html5-video-player');
				  const v = document.querySelector('video');
				  function getVid() {
				    try {
				      const d = p && p.getVideoData && p.getVideoData();
				      if (d && d.video_id) return d.video_id;
				    } catch (e) {}
				    try {
				      const u = new URL(location.href);
				      return u.searchParams.get('v') || location.pathname;
				    } catch (e) { return location.pathname || ''; }
				  }
				  window.__permataSkipBeforeVid = getVid();
				  window.__permataSkipBeforeSnap = window.__permataSkipBeforeVid + '|' + (v && v.currentSrc ? v.currentSrc : '');
				  if (isShorts) {
				    const sel = isNext
				      ? '#navigation-button-down button, button[aria-label*="Next"], [aria-label*="Next video"]'
				      : '#navigation-button-up button, button[aria-label*="Previous"], [aria-label*="Previous video"]';
				    const btn = document.querySelector(sel);
				    if (btn && !btn.disabled) { btn.click(); return 'SHORTS_BTN'; }
				    const key = isNext ? 'ArrowDown' : 'ArrowUp';
				    const kc = isNext ? 40 : 38;
				    document.dispatchEvent(new KeyboardEvent('keydown', { key: key, code: key, keyCode: kc, which: kc, bubbles: true }));
				    return 'SHORTS_KEY';
				  }
				  const fn = isNext ? 'nextVideo' : 'previousVideo';
				  if (p && (typeof p[fn] === 'function')) {
				    try { p[fn](); return 'API_CALLED'; } catch (e) {}
				  }
				  return 'NO_API';
				})();
				""".formatted(seq, next ? "true" : "false"), r -> {
			if (!isAttachedToWindow() || seq != skipSeq.get()) return;
			String res = unquoteJs(r);
			if ("NO_API".equals(res)) {
				runSkipFallback(next, seq);
				return;
			}

			Runnable verify = () -> {
				pendingSkipVerifyRunnable = null;
				if (!isAttachedToWindow() || seq != skipSeq.get()) return;
				evaluateJavascript("""
						(function() {
						  if (window.__permataSkipSeq !== %d) return 'STALE';
						  const p = document.querySelector('#movie_player') || document.querySelector('.html5-video-player');
						  const v = document.querySelector('video');
						  let vid = '';
						  try {
						    const d = p && p.getVideoData && p.getVideoData();
						    if (d && d.video_id) vid = d.video_id;
						  } catch (e) {}
						  if (!vid) {
						    try {
						      const u = new URL(location.href);
						      vid = u.searchParams.get('v') || location.pathname;
						    } catch (e) { vid = location.pathname || ''; }
						  }
						  const snap = vid + '|' + (v && v.currentSrc ? v.currentSrc : '');
						  return (snap && snap !== window.__permataSkipBeforeSnap) ? 'CHANGED' : 'UNCHANGED';
						})();
						""".formatted(seq), vr -> {
					if (!isAttachedToWindow() || seq != skipSeq.get()) return;
					String vRes = unquoteJs(vr);
					if ("CHANGED".equals(vRes)) {
						scheduleSkipSettle(seq, SKIP_SETTLE_DELAY_MS);
					} else if ("UNCHANGED".equals(vRes)) {
						Log.i("[YT][SKIP] Player API no-op (" + (next ? "NEXT" : "PREV") + ") -> running fallback");
						runSkipFallback(next, seq);
					}
				});
			};
			pendingSkipVerifyRunnable = verify;
			postDelayed(verify, SKIP_VERIFY_DELAY_MS);
		});
	}

	private void forceUpNextRecovery(int seq) {
		if (!isAttachedToWindow() || seq != skipSeq.get()) return;
		evaluateJavascript("""
				(function() {
				  if (window.__permataSkipSeq !== %d) return 'STALE';
				  const curVid = window.__permataSkipBeforeVid || '';
				  const selectors = [
				    'ytm-compact-video-renderer a[href*="/watch?v="]',
				    'ytm-video-with-context-renderer a[href*="/watch?v="]',
				    '.compact-media-item a[href*="/watch?v="]',
				    'a[href*="/watch?v="]'
				  ];
				  for (let s = 0; s < selectors.length; s++) {
				    const links = document.querySelectorAll(selectors[s]);
				    for (let i = 0; i < links.length; i++) {
				      const a = links[i];
				      const href = a.getAttribute('href') || '';
				      const m = href.match(/[?&]v=([^&]+)/);
				      if (m && m[1] && m[1] !== curVid) {
				        return 'NAV:' + m[1];
				      }
				    }
				  }
				  return 'NONE';
				})();
				""".formatted(seq), r -> {
			if (!isAttachedToWindow() || seq != skipSeq.get()) return;
			String res = unquoteJs(r);
			if (res.startsWith("NAV:")) {
				String nextVid = res.substring(4);
				Log.i("[YT][SKIP] NEXT DOM button stuck -> in-page recovery via Up-Next " + nextVid);
				navigateInPageToVideo(seq, nextVid, "NEXT-UPNEXT", -1);
			} else {
				restorePlayingStateIfStillSkipping();
			}
		});
	}

	private void runSkipFallback(boolean next, int seq) {
		if (!isAttachedToWindow() || seq != skipSeq.get()) return;

		evaluateJavascript("""
				(function() {
				  if (window.__permataSkipSeq !== %d) return 'STALE';
				  const isNext = %s;
				  const isShorts = /^\\/shorts\\//.test(location.pathname);
				  if (isShorts) {
				    const scroller = document.querySelector('ytd-shorts, #shorts-container, ytm-shorts-lockup-view-model') || window;
				    try {
				      if (scroller === window) window.scrollBy(0, isNext ? window.innerHeight : -window.innerHeight);
				      else scroller.scrollBy(0, isNext ? scroller.clientHeight : -scroller.clientHeight);
				      return 'SHORTS_SCROLL';
				    } catch (e) {}
				  }
				  const midBtns = document.querySelectorAll('button.player-middle-controls-prev-next-button');
				  const midIdx = isNext ? 1 : 0;
				  if (midBtns.length > midIdx && !midBtns[midIdx].disabled && midBtns[midIdx].getAttribute('aria-disabled') !== 'true') {
				    midBtns[midIdx].click();
				    return 'DOM_BTN';
				  }
				  const directBtn = document.querySelector(isNext
				    ? '.ytp-next-button[href], a.ytp-next-button, button[aria-label="Next video"], button[aria-label="Next"]'
				    : '.ytp-prev-button[href], a.ytp-prev-button, button[aria-label="Previous video"], button[aria-label="Previous"]');
				  if (directBtn && !directBtn.disabled && directBtn.getAttribute('aria-disabled') !== 'true') {
				    directBtn.click();
				    return 'DIRECT_BTN';
				  }
				  if (isNext) {
				    const curVid = window.__permataSkipBeforeVid || '';
				    const selectors = [
				      'ytm-compact-video-renderer a[href*="/watch?v="]',
				      'ytm-video-with-context-renderer a[href*="/watch?v="]',
				      '.compact-media-item a[href*="/watch?v="]',
				      'a[href*="/watch?v="]'
				    ];
				    for (let s = 0; s < selectors.length; s++) {
				      const links = document.querySelectorAll(selectors[s]);
				      for (let i = 0; i < links.length; i++) {
				        const a = links[i];
				        const href = a.getAttribute('href') || '';
				        const m = href.match(/[?&]v=([^&]+)/);
				        if (m && m[1] && m[1] !== curVid) {
				          a.click();
				          return 'UP_NEXT_LINK';
				        }
				      }
				    }
				  } else {
				    const p = document.querySelector('#movie_player') || document.querySelector('.html5-video-player');
				    const v = document.querySelector('video');
				    if (v && v.currentTime > 3) {
				      if (p && typeof p.seekTo === 'function') p.seekTo(0, true);
				      else v.currentTime = 0;
				      return 'RESTARTED';
				    }
				  }
				  return 'NONE';
				})();
				""".formatted(seq, next ? "true" : "false"), fr -> {
			if (!isAttachedToWindow() || seq != skipSeq.get()) return;
			String fRes = unquoteJs(fr);
			if (next && ("DOM_BTN".equals(fRes) || "DIRECT_BTN".equals(fRes) || "UP_NEXT_LINK".equals(fRes))) {
				// Verify that clicking YouTube's button actually changed the video;
				// if YouTube's internal queue is stuck, force-load an Up-Next video directly.
				Runnable verifyDom = () -> {
					pendingSkipVerifyRunnable = null;
					if (!isAttachedToWindow() || seq != skipSeq.get()) return;
					evaluateJavascript("""
							(function() {
							  if (window.__permataSkipSeq !== %d) return 'STALE';
							  const p = document.querySelector('#movie_player') || document.querySelector('.html5-video-player');
							  const v = document.querySelector('video');
							  let vid = '';
							  try { const d = p && p.getVideoData && p.getVideoData(); if (d && d.video_id) vid = d.video_id; } catch (e) {}
							  if (!vid) { try { vid = new URL(location.href).searchParams.get('v') || location.pathname; } catch (e) { vid = ''; } }
							  const snap = vid + '|' + (v && v.currentSrc ? v.currentSrc : '');
							  return (snap && snap !== window.__permataSkipBeforeSnap) ? 'CHANGED' : 'UNCHANGED';
							})();
							""".formatted(seq), vr -> {
						if (!isAttachedToWindow() || seq != skipSeq.get()) return;
						if ("UNCHANGED".equals(unquoteJs(vr))) {
							forceUpNextRecovery(seq);
						} else {
							scheduleSkipSettle(seq, SKIP_SETTLE_DELAY_MS);
						}
					});
				};
				pendingSkipVerifyRunnable = verifyDom;
				postDelayed(verifyDom, SKIP_VERIFY_DELAY_MS);
				return;
			}

			if ("NONE".equals(fRes)) {
				if (next) {
					forceUpNextRecovery(seq);
					return;
				}
				restorePlayingStateIfStillSkipping();
			} else if ("RESTARTED".equals(fRes)) {
				restorePlayingStateIfStillSkipping();
			} else {
				scheduleSkipSettle(seq, SKIP_SETTLE_DELAY_MS);
			}
		});
	}

	FutureSupplier<Long> getDuration() {
		return getMilliseconds("duration");
	}

	FutureSupplier<Long> getPosition() {
		return getMilliseconds("currentTime");
	}

	FutureSupplier<String> getVideoQualities() {
		Promise<String> p = js.getResultPromise();
		loadUrl("javascript:\n" +
				"function retryGetVideoQualities(attempt, openMenu) {\n" +
				"  if (attempt < 10) setTimeout(getVideoQualities, 100, attempt + 1, openMenu);\n" +
				"  else " + JS_EVENT + '(' + JS_VIDEO_QUALITIES + ", null);\n" +
				"  return null;\n" +
				"}\n" +
				"function getVideoQualities(attempt, openMenu) {\n" +
				"  if (openMenu) {\n" +
				"    var b = document.querySelector('.player-settings-icon');\n" +
				"    if (b == null) return retryGetVideoQualities(attempt, true);\n" +
				"    b.click();\n" +
				"  }\n" +
				"  var settings = document.querySelector('.player-quality-settings');\n" +
				"  if (settings == null) return retryGetVideoQualities(attempt, false);\n" +
				"  var select = settings.querySelector('.select');\n" +
				"  if (select == null) return retryGetVideoQualities(attempt, false);\n" +
				"  var options = select.querySelectorAll('.option');\n" +
				"  var result = '';\n" +
				"  for (let i = 0; i < options.length; i++) {\n" +
				"    if (i != 0) result += ';';\n" +
				"    if (i == select.selectedIndex) result += '*';\n" +
				"    result += options[i].innerText;\n" +
				"  }\n" +
				"  " + JS_EVENT + '(' + JS_VIDEO_QUALITIES + ", result);\n" +
				"  setTimeout(()=> {settings.parentNode.parentNode.querySelector('" +
				".c3-material-button-button').click();}, 100);\n" +
				"  return result;\n" +
				"}\n" +
				"getVideoQualities(0, true);");
		return p;
	}

	void setVideoQuality(int idx) {
		loadUrl("javascript:\n" +
				"function retrySetVideoQuality(idx, attempt, openMenu) {\n" +
				"  if (attempt < 10) setTimeout(setVideoQuality, 100, idx, attempt + 1, openMenu);\n" +
				"  return false;\n" +
				"}\n" +
				"function setVideoQuality(idx, attempt, openMenu) {\n" +
				"  if (openMenu) {\n" +
				"    var b = document.querySelector('.player-settings-icon');\n" +
				"    if (b == null) return retrySetVideoQuality(idx, attempt, true);\n" +
				"    b.click();\n" +
				"  }\n" +
				"  var settings = document.querySelector('.player-quality-settings');\n" +
				"  if (settings == null) return retrySetVideoQuality(idx, attempt, false);\n" +
				"  var select = settings.querySelector('.select');\n" +
				"  if (select == null) return retrySetVideoQuality(idx, attempt, false);\n" +
				"  var options = select.querySelectorAll('.option');\n" +
				"  var evt = document.createEvent(\"HTMLEvents\");\n" +
				"  evt.initEvent(\"change\", true, true);\n" +
				"  select.selectedIndex = idx;\n" +
				"  options[idx].selected = true;\n" +
				"  select.dispatchEvent(evt);\n" +
				"  setTimeout(()=> {settings.parentNode.parentNode.querySelector('" +
				".c3-material-button-button').click();}, 100);\n" +
				"  return true;\n" +
				"}\n" +
				"setVideoQuality(" + idx + ", 0, true);");
	}

	void applyPreferredVideoQuality() {
		YoutubeAddon a = getAddon();
		String targetQuality = (a != null) ? a.getPreferredQualityId() : null;
		if (targetQuality == null) {
			clearHighestVideoQuality();
			return;
		}
		evaluateJavascript("""
				(function() {
				  %s
				  clearPermataQ();
				  var TARGET = %s;
				  var QUALITY_ORDER = ['highres', 'hd2160', 'hd1440', 'hd1080', 'hd720', 'large', 'medium', 'small', 'tiny'];
				  var state = window.__permataQ = { player: null, handler: null, timeout: null, attempts: 0 };

				  function getPlayer() {
				    return document.querySelector('#movie_player') || document.querySelector('.html5-video-player');
				  }

				  function isAdNow(p) {
				    if (window.PermataAdSkip && window.PermataAdSkip.isAdActive && window.PermataAdSkip.isAdActive()) return true;
				    return !!(p && (p.classList.contains('ad-showing') || p.classList.contains('ad-interrupting')));
				  }

				  function resolveTarget(levels) {
				    var avail = [];
				    for (var i = 0; i < levels.length; i++) {
				      var lv = levels[i];
				      if (lv && lv !== 'auto' && avail.indexOf(lv) === -1) avail.push(lv);
				    }
				    if (!avail.length) return null;
				    if (TARGET === 'highest') return avail[0];
				    if (avail.indexOf(TARGET) !== -1) return TARGET;

				    var reqRank = QUALITY_ORDER.indexOf(TARGET);
				    if (reqRank === -1) return avail[0];

				    var bestLower = null;
				    var bestLowerRank = 999;
				    var lowestHigher = null;
				    var lowestHigherRank = -1;
				    for (var j = 0; j < avail.length; j++) {
				      var r = QUALITY_ORDER.indexOf(avail[j]);
				      if (r === -1) continue;
				      if (r >= reqRank && r < bestLowerRank) {
				        bestLowerRank = r;
				        bestLower = avail[j];
				      } else if (r < reqRank && r > lowestHigherRank) {
				        lowestHigherRank = r;
				        lowestHigher = avail[j];
				      }
				    }
				    return bestLower || lowestHigher || avail[0];
				  }

				  function applyQuality(p) {
				    if (!p || isAdNow(p)) return false;
				    var levels = null;
				    try {
				      if (typeof p.getAvailableQualityData === 'function') {
				        var qd = p.getAvailableQualityData();
				        if (Array.isArray(qd) && qd.length) {
				          levels = [];
				          for (var i = 0; i < qd.length; i++) {
				            if (qd[i] && qd[i].quality && qd[i].isPlayable !== false) {
				              levels.push(qd[i].quality);
				            }
				          }
				        }
				      }
				    } catch (e) {}
				    if ((!levels || !levels.length) && typeof p.getAvailableQualityLevels === 'function') {
				      levels = p.getAvailableQualityLevels();
				    }
				    if (!levels || !levels.length) return false;

				    var chosen = resolveTarget(levels);
				    if (!chosen) return false;

				    var curQ = (typeof p.getPlaybackQuality === 'function') ? p.getPlaybackQuality() : '';
				    if (curQ !== chosen) {
				      try {
				        if (typeof p.setPlaybackQualityRange === 'function') p.setPlaybackQualityRange(chosen, chosen);
				      } catch (e) {}
				      try {
				        if (typeof p.setPlaybackQuality === 'function') p.setPlaybackQuality(chosen);
				      } catch (e) {}
				    }

				    var vid = '';
				    try { var d = p.getVideoData && p.getVideoData(); vid = (d && d.video_id) || ''; } catch (e) {}
				    var logKey = vid + '|' + TARGET + '|' + chosen;
				    if (window.__permataLastQualityLogKey !== logKey) {
				      window.__permataLastQualityLogKey = logKey;
				      if (typeof window.__permataYtLog === 'function') {
				        window.__permataYtLog('[YT][QUALITY] Preferred=' + TARGET + ' -> applied=' + chosen + ' (avail=' + levels.join(',') + ')');
				      }
				    }
				    return true;
				  }

				  function install() {
				    if (window.__permataQ !== state) return;
				    var p = getPlayer();
				    if (!p || typeof p.addEventListener !== 'function') {
				      if (++state.attempts < 50) state.timeout = setTimeout(install, 200);
				      return;
				    }
				    state.player = p;
				    state.handler = function(s) {
				      if (s === 1 || s === 3 || s === 5) applyQuality(getPlayer() || p);
				    };
				    p.addEventListener('onStateChange', state.handler);
				    applyQuality(p);
				  }
				  install();
				})();
				""".formatted(CLEAR_HIGHEST_VIDEO_QUALITY_JS, JSONObject.quote(targetQuality)), null);
	}

	void setHighestVideoQuality() {
		applyPreferredVideoQuality();
	}

	void clearHighestVideoQuality() {
		evaluateJavascript("""
				(function() {
				  %s
				  clearPermataQ();
				  var p = document.querySelector('#movie_player') || document.querySelector('.html5-video-player');
				  try {
				    if (p && typeof p.setPlaybackQualityRange === 'function') p.setPlaybackQualityRange('tiny', 'highres');
				  } catch (e) {}
				})();
				""".formatted(CLEAR_HIGHEST_VIDEO_QUALITY_JS), null);
	}

	private FutureSupplier<Long> getMilliseconds(String value) {
		Promise<Long> p = new Promise<>();
		evaluateJavascript(
				"(function(){var v = document.querySelector('video'); return (v != null) ? v." + value +
						" : 0})();",
				v -> {
					try {
						p.complete((long) (Double.parseDouble(v) * 1000));
					} catch (NumberFormatException ex) {
						Log.d(ex);
						p.complete(0L);
					}
				});
		return p;
	}

	void setPosition(long position) {
		double pos = position / 1000d;
		// Seek through YouTube's player API when available: setting currentTime on the media
		// element directly may be ignored or reverted by the player.
		evaluateJavascript("""
				(function() {
				  const s = %s;
				  const p = document.querySelector('#movie_player') || document.querySelector('.html5-video-player');
				  if (p && (typeof p.seekTo === 'function')) { p.seekTo(s, true); return; }
				  const v = document.querySelector('video');
				  if (v != null) v.currentTime = s;
				})();
				""".formatted(Double.toString(pos)), null);
	}

	FutureSupplier<Float> getSpeed() {
		Promise<Float> p = new Promise<>();
		evaluateJavascript(
				"(function(){var v = document.querySelector('video'); return (v != null) ? v" +
						".playbackRate" +
						" " +
						": 0})();",
				v -> {
					try {
						p.complete(Float.parseFloat(v));
					} catch (NumberFormatException ex) {
						Log.d(ex);
						p.complete(1f);
					}
				});
		return p;
	}

	void setSpeed(float speed) {
		loadUrl("javascript:var v = document.querySelector('video'); if (v != null) v.playbackRate =" +
				" " +
				speed + ";");
	}

	FutureSupplier<String> getVideoTitle() {
		Promise<String> p = new Promise<>();
		// The page title is updated only some time after a video is opened, the player knows it already
		evaluateJavascript("""
				(function() {
				  var v = document.querySelector('video');
				  var p = v && v.closest('#movie_player');
				  var d = p && p.getVideoData && p.getVideoData();
				  return (d && d.title) || document.title;
				})()""", json -> {
			// evaluateJavascript() returns its result as JSON, so a string comes quoted and escaped
			try {
				Object v = new JSONTokener(json).nextValue();
				p.complete((v instanceof String) ? (String) v : null);
			} catch (JSONException ex) {
				p.complete(json);
			}
		});
		return p;
	}

	void applyDisplayPreferences() {
		YoutubeAddon a = getAddon();
		if (a == null) return;
		String ratio = a.getPreferredRatioCode();
		String scale = a.getScale().prefName();
		evaluateJavascript("""
				(function() {
				  var RATIO = %s;
				  var SCALE = %s;
				  var STYLE_ID = 'permata-yt-display-css';

				  if (!window.PermataYtDisplay) {
				    var state = {
				      ratio: 'auto',
				      scale: 'contain',
				      observedEl: null,
				      resizeObs: null,
				      rafId: 0,
				      lastRule: ''
				    };

				    function scheduleApply() {
				      if (document.hidden || state.rafId) return;
				      state.rafId = requestAnimationFrame(function() {
				        state.rafId = 0;
				        applyNow();
				      });
				    }

				    function parseRatio(code) {
				      if (code === '16:9') return 16 / 9;
				      if (code === '4:3') return 4 / 3;
				      if (code === '1:1') return 1;
				      return 0;
				    }

				    function getPlayerBox() {
				      var fsEl = document.fullscreenElement || document.webkitFullscreenElement;
				      if (fsEl && fsEl.tagName === 'VIDEO') {
				        return { el: fsEl, w: window.innerWidth || fsEl.clientWidth, h: window.innerHeight || fsEl.clientHeight, isVideoFs: true };
				      }
				      var p = document.getElementById('movie_player') || document.querySelector('.html5-video-player');
				      if (p) {
				        var r = p.getBoundingClientRect();
				        if (r.width > 0 && r.height > 0) {
				          return { el: p, w: r.width, h: r.height, isVideoFs: false };
				        }
				      }
				      return null;
				    }

				    function ensureObserver(el) {
				      if (!el || el === state.observedEl || typeof ResizeObserver !== 'function') return;
				      if (state.resizeObs) {
				        try { state.resizeObs.disconnect(); } catch (e) {}
				      }
				      state.observedEl = el;
				      state.resizeObs = new ResizeObserver(scheduleApply);
				      try { state.resizeObs.observe(el); } catch (e) {}
				    }

				    function setStyleText(cssText) {
				      if (cssText === state.lastRule) return;
				      state.lastRule = cssText;
				      var st = document.getElementById(STYLE_ID);
				      if (!st) {
				        st = document.createElement('style');
				        st.id = STYLE_ID;
				        (document.head || document.documentElement).appendChild(st);
				      }
				      st.textContent = cssText;
				    }

				    function applyNow() {
				      var isShorts = /^\\/shorts\\//.test(location.pathname);
				      var ratioNum = isShorts ? 0 : parseRatio(state.ratio);
				      var fit = state.scale || 'contain';

				      if (!ratioNum) {
				        var cssAuto =
				            '#movie_player .html5-video-container, .html5-video-player .html5-video-container {' +
				            '  width: 100%% !important; height: 100%% !important; overflow: hidden !important; background: #000 !important;' +
				            '}' +
				            '#movie_player video, .html5-video-player video, video:fullscreen {' +
				            '  width: 100%% !important; height: 100%% !important; left: 0 !important; top: 0 !important;' +
				            '  max-width: none !important; max-height: none !important; transform: none !important;' +
				            '  object-fit: ' + fit + ' !important; object-position: center center !important;' +
				            '}';
				        setStyleText(cssAuto);
				        return;
				      }

				      var box = getPlayerBox();
				      if (!box) {
				        var cssFallback =
				            '#movie_player video, .html5-video-player video {' +
				            '  object-fit: ' + fit + ' !important; object-position: center center !important;' +
				            '}';
				        setStyleText(cssFallback);
				        return;
				      }
				      if (!box.isVideoFs) ensureObserver(box.el);

				      var cw = box.w;
				      var ch = box.h;
				      var boxRatio = cw / Math.max(1, ch);
				      var w, h;
				      var zoomFactor = 1;

				      if (fit === 'cover') {
				        if (boxRatio > ratioNum) { w = cw; h = cw / ratioNum; }
				        else { h = ch; w = ch * ratioNum; }
				      } else if (fit === 'fill') {
				        if (boxRatio > ratioNum) { w = cw; h = cw / ratioNum; }
				        else { h = ch; w = ch * ratioNum; }
				        zoomFactor = 1.12;
				      } else {
				        if (boxRatio > ratioNum) { h = ch; w = ch * ratioNum; }
				        else { w = cw; h = cw / ratioNum; }
				      }

				      var tf = (zoomFactor > 1)
				          ? 'translate(-50%%, -50%%) scale(' + zoomFactor + ')'
				          : 'translate(-50%%, -50%%)';

				      var cssRatio =
				          '#movie_player .html5-video-container, .html5-video-player .html5-video-container {' +
				          '  position: relative !important; width: 100%% !important; height: 100%% !important;' +
				          '  overflow: hidden !important; background: #000 !important;' +
				          '}' +
				          '#movie_player video, .html5-video-player video, video:fullscreen {' +
				          '  position: absolute !important; left: 50%% !important; top: 50%% !important;' +
				          '  width: ' + Math.round(w) + 'px !important; height: ' + Math.round(h) + 'px !important;' +
				          '  max-width: none !important; max-height: none !important; margin: 0 !important;' +
				          '  transform: ' + tf + ' !important; object-fit: fill !important; object-position: center center !important;' +
				          '}';
				      setStyleText(cssRatio);
				    }

				    document.addEventListener('fullscreenchange', function() { setTimeout(applyNow, 60); });
				    document.addEventListener('yt-navigate-finish', function() { setTimeout(applyNow, 80); });
				    window.addEventListener('resize', scheduleApply, { passive: true });

				    window.PermataYtDisplay = {
				      configure: function(r, s) {
				        state.ratio = r || 'auto';
				        state.scale = s || 'contain';
				        applyNow();
				      },
				      refresh: function() { applyNow(); }
				    };
				  }

				  window.PermataYtDisplay.configure(RATIO, SCALE);
				})();
				""".formatted(JSONObject.quote(ratio), JSONObject.quote(scale)), null);
	}

	void setScale(YoutubeAddon.VideoScale scale) {
		getAddon().setScale(scale);
		applyDisplayPreferences();
	}
}